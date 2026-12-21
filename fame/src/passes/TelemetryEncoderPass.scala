// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, ModuleNamespace, ZaoziFirrtlPass}
import me.jiuyang.zaozi.fame.om.{FameOm, FameTelemetrySlotRecord}

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleFieldApi,
  FirrtlConvention,
  FirrtlDirection,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{ModuleApi, RegResetType, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type, Value, given}
import upickle.default.read

import java.lang.foreign.Arena

/** Specification passed to a pluggable [[FameCompressionCodec]] to synthesize one hardware telemetry compressor module.
  */
final case class TelemetryCodecSpec(
  clockDomain: String,
  flitWidth:   Int,
  events:      Vector[SignalExtractPass.SlotEventInput],
  prints:      Vector[SignalExtractPass.SlotPrintInput],
  inputPorts:  Vector[(String, Type)])

/** Pluggable hardware multi-cycle telemetry compression codec selected via CIRCT `firrtl.instance_choice`. */
trait FameCompressionCodec:
  /** `firrtl.option_case` name under `@FameCodec` (e.g. `"ZeroSkipRle"`, `"SparseChunk"`). */
  def caseName: String

  /** Minimum supported flit width for this codec (checked in read-only preflight before any IR mutation). */
  def minFlitWidth: Int = 28

  /** Appends a concrete `firrtl.module @<modName>` implementing this codec into `circuit`.
    *
    * Its port list MUST exactly match `(clock, reset, telemetry_valid, telemetry_ready, telemetry_flit,
    * telemetry_token) ++ spec.inputPorts` so all codecs are drop-in alternatives inside `firrtl.instance_choice`.
    */
  def emitCodecModule(
    circuit: Operation,
    modName: String,
    spec:    TelemetryCodecSpec
  )(
    using Arena,
    Context
  ): Unit

object FameCompressionCodec:
  val OptionName: String = "FameCodec"

  /** Shared port skeleton for every codec module. */
  private[passes] def buildCodecModuleShell(
    circuit: Operation,
    modName: String,
    spec:    TelemetryCodecSpec
  )(
    using Arena,
    Context
  ): (Operation, Block, Map[String, Value]) =
    val loc     = FirrtlIrUtils.unknownLoc
    val clkType = summon[FirrtlTypeApi].getClock
    val u1Type  = 1.getUInt
    val flitTpe = spec.flitWidth.getUInt
    val bfApi   = summon[FirrtlBundleFieldApi]

    val fixedPorts = Seq(
      ("clock", clkType, true),
      ("reset", u1Type, true),
      ("telemetry_valid", u1Type, false),
      ("telemetry_ready", u1Type, true),
      ("telemetry_flit", flitTpe, false),
      ("telemetry_token", u1Type, true)
    )
    val allFields  = (fixedPorts ++ spec.inputPorts.map { case (n, t) => (n, t, true) }).map { case (n, t, flip) =>
      (bfApi.createFirrtlBundleField(n, isFlip = flip, t), loc)
    }
    val mod        = summon[ModuleApi].op(
      name = modName,
      location = loc,
      firrtlConvention = FirrtlConvention.Scalarized,
      interface = allFields,
      layers = Seq.empty
    )
    circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(mod.operation)
    val body       = mod.block
    val names      = fixedPorts.map(_._1) ++ spec.inputPorts.map(_._1)
    val portMap    = names.zipWithIndex.map { case (n, i) => n -> body.getArgument(i.toLong) }.toMap
    (mod.operation, body, portMap)

  /** Normalizes any passive FIRRTL value (`UInt`, `SInt`, `Clock`, `Reset`, `Bundle`, `Vector`, etc.) to a
    * `!firrtl.uint<W>` so `firrtl.cat` / `firrtl.bits` never fail signedness, 0-width, or non-bitcastable type checks.
    */
  private[passes] def toUInt(
    block: Block,
    v:     Value,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val tpe = v.getType
    if tpe.isUInt then
      val w = tpe.getBitWidth(ignoreFlip = true).toInt
      if w <= 0 then FirrtlIrUtils.emitConstUInt(block, 1, 0, loc) else v
    else if tpe.isSInt || tpe.isClock || tpe.isReset || tpe.isAsyncReset then
      val u = FirrtlIrUtils.emitAsUInt(block, v, loc)
      if u.getType.getBitWidth(ignoreFlip = true).toInt <= 0 then FirrtlIrUtils.emitConstUInt(block, 1, 0, loc) else u
    else
      val w = tpe.getBitWidth(ignoreFlip = true).toInt
      if w <= 0 then FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
      else FirrtlIrUtils.emitBitCast(block, v, w.getUInt, loc)

  /** Fits `v` (width `srcW`) into exact `dstW` bits of `!firrtl.uint<dstW>` via zero-extension or LSB slicing. */
  private[passes] def fitWidth(
    block: Block,
    v:     Value,
    dstW:  Int,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val u    = toUInt(block, v, loc)
    val srcW = math.max(1, u.getType.getBitWidth(ignoreFlip = true).toInt)
    if srcW == dstW then u
    else if srcW > dstW then FirrtlIrUtils.emitBits(block, u, dstW - 1, 0, loc)
    else
      val pad = FirrtlIrUtils.emitConstUInt(block, dstW - srcW, 0, loc)
      FirrtlIrUtils.emitCat(block, pad, u, loc)

  /** Emits a lossless multi-chunk latched event bank.
    *
    * Every event bit is latched in a dedicated 1-bit pending register so:
    *   - Events wider than a single flit payload drain cleanly across consecutive chunks (`chunkIdx | chunkBits`) with
    *     ZERO silent bit truncation;
    *   - Events arriving while `ready == 0` or while a higher-priority class is transmitting stay latched and drain
    *     once `ready == 1`;
    *   - If a new pulse arrives on an already-pending bit that is not being cleared on the same cycle, `overflowPulse`
    *     asserts so host telemetry can never mistake a saturated stream for a complete one.
    *
    * Returns `(anyPending, selectedPayload, overflowPulse, wireClearGrantFn)` where `wireClearGrantFn(grantBit)`
    * connects the per-bit pending register updates once arbitration chooses whether this bank drains on this cycle.
    */
  private[passes] def buildLatchedChunkBank(
    block:      Block,
    ns:         ModuleNamespace,
    prefix:     String,
    clk:        Value,
    rst:        Value,
    notRst:     Value,
    rawSignals: Vector[Value],
    payloadW:   Int,
    chunkW:     Int,
    includeIdx: Boolean,
    idxBits:    Int,
    loc:        Location
  )(
    using Arena,
    Context
  ): (Value, Value, Value, Value => Unit) =
    val zero1 = FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
    val zeroP = FirrtlIrUtils.emitConstUInt(block, payloadW, 0, loc)
    if rawSignals.isEmpty then (zero1, zeroP, zero1, (_: Value) => ())
    else
      val chunks = rawSignals.grouped(chunkW).zipWithIndex.toVector
      require(
        !includeIdx || chunks.size <= (1 << idxBits),
        s"TelemetryEncoderPass ($prefix): ${rawSignals.size} events require ${chunks.size} chunks, exceeding $idxBits-bit index capacity (${1 << idxBits})"
      )

      val pendRegs = rawSignals.indices.toVector.map { i =>
        FirrtlIrUtils.emitRegReset(
          block,
          ns.newName(s"${prefix}_pend_$i"),
          1.getUInt,
          clk,
          rst,
          zero1,
          loc = loc,
          resetType = RegResetType.AsyncReset
        )
      }
      val newBits  = rawSignals.map(s => FirrtlIrUtils.emitAnd(block, notRst, s, loc))
      val hasPend  = FirrtlIrUtils.emitOrAll(block, pendRegs, loc)
      val anyNew   = FirrtlIrUtils.emitOrAll(block, newBits, loc)
      val anyPend  = FirrtlIrUtils.emitOr(block, hasPend, anyNew, loc)
      // Serve pending generation strictly before fresh arrivals so an old pending bit and a same-tick new arrival
      // on the same event index never coalesce silently on a grant tick!
      val srcBits  = pendRegs.zip(newBits).map { case (p, n) => FirrtlIrUtils.emitMux(block, hasPend, p, n, loc) }

      // Per-chunk active flag & packed payload
      val chunkInfos = chunks.map { case (grp, cIdx) =>
        val startIdx = cIdx * chunkW
        val bitRange = (startIdx until (startIdx + grp.size)).toVector
        val cSrc     = bitRange.map(srcBits)
        val cAny     = FirrtlIrUtils.emitOrAll(block, cSrc, loc)
        val cVec     = cSrc.tail.foldLeft(cSrc.head)((acc, b) => FirrtlIrUtils.emitCat(block, b, acc, loc))
        val cData    = fitWidth(block, cVec, chunkW, loc)
        val packed   =
          if includeIdx then
            val idxC = FirrtlIrUtils.emitConstUInt(block, idxBits, cIdx, loc)
            fitWidth(block, FirrtlIrUtils.emitCat(block, idxC, cData, loc), payloadW, loc)
          else fitWidth(block, cData, payloadW, loc)
        (cIdx, bitRange, cAny, packed)
      }

      // Lowest-index active chunk wins priority arbitration
      val selPayload = chunkInfos.init.foldRight(chunkInfos.last._4) { case ((_, _, en, pk), fb) =>
        FirrtlIrUtils.emitMux(block, en, pk, fb, loc)
      }

      // Compute one-hot `chunkSelected(cIdx)` = `cAny(cIdx) & !anyEarlierChunkActive`
      val chunkSelected = mutable.ArrayBuffer.empty[Value]
      var earlierAny    = zero1
      for (_, _, cAny, _) <- chunkInfos do
        val sel = FirrtlIrUtils.emitAnd(block, cAny, FirrtlIrUtils.emitNot(block, earlierAny, loc), loc)
        chunkSelected += sel
        earlierAny = FirrtlIrUtils.emitOr(block, earlierAny, cAny, loc)

      // Deferred connect closure (called once the top-level arbiter produces `grant = bankAdvance & isThisBank`)
      val ovfWire = FirrtlIrUtils.emitWire(block, ns.newName(s"${prefix}_ovf"), 1.getUInt, loc)
      val notHasP = FirrtlIrUtils.emitNot(block, hasPend, loc)
      def wireGrant(grant: Value): Unit =
        val ovfTerms = mutable.ArrayBuffer.empty[Value]
        for ((_, bitRange, _, _), cSel) <- chunkInfos.zip(chunkSelected) do
          val chunkGranted   = FirrtlIrUtils.emitAnd(block, grant, cSel, loc)
          val servedFromPend = FirrtlIrUtils.emitAnd(block, chunkGranted, hasPend, loc)
          val servedFromNew  = FirrtlIrUtils.emitAnd(block, chunkGranted, notHasP, loc)
          val notServedPend  = FirrtlIrUtils.emitNot(block, servedFromPend, loc)
          val notServedNew   = FirrtlIrUtils.emitNot(block, servedFromNew, loc)
          for bitIdx <- bitRange do
            val p           = pendRegs(bitIdx)
            val n           = newBits(bitIdx)
            val oldSurvives = FirrtlIrUtils.emitAnd(block, p, notServedPend, loc)
            val newUnserved = FirrtlIrUtils.emitAnd(block, n, notServedNew, loc)
            // Overflow ONLY if an un-retired pending bit collides with an un-retired fresh arrival!
            // If `p == 1` is retired (`servedFromPend == 1`) while `n == 1` arrives, `oldSurvives == 0` and
            // `newUnserved == 1`, so the old event drains and the new event is retained in `p` with ZERO overflow!
            ovfTerms += FirrtlIrUtils.emitAnd(block, oldSurvives, newUnserved, loc)
            val nextBit     = FirrtlIrUtils.emitOr(block, oldSurvives, newUnserved, loc)
            FirrtlIrUtils.emitConnect(block, p, nextBit, loc)
        FirrtlIrUtils.emitConnect(block, ovfWire, FirrtlIrUtils.emitOrAll(block, ovfTerms.toSeq, loc), loc)

      (anyPend, selPayload, ovfWire, wireGrant)

  /** Print-channel flit layout shared between preflight, hardware synthesis, and OM emission.
    *
    *   - When all prints fit in a single flit (`totalArgW <= payloadW - idW`), `multiBeat = false` and each print
    *     occupies 1 beat: `[id : idW][args : headArgBits]`.
    *   - When any print exceeds `payloadW - idW`, `multiBeat = true` and EVERY print flit carries 2 framing bits in the
    *     MSBs of `payload`:
    *     - Header beat (`isCont = 0`): `[0][isLast][id : idW][args_lo : headArgBits]`
    *     - Continuation beat (`isCont = 1`): `[1][isLast][args_chunk : contArgBits]` (LSB-first chunks)
    */
  final case class PrintFlitLayout(
    idW:           Int,
    multiBeat:     Boolean,
    headArgBits:   Int,
    contArgBits:   Int,
    beatsPerPrint: Vector[Int])

  private[passes] def computePrintLayout(
    prints:   Vector[SignalExtractPass.SlotPrintInput],
    payloadW: Int
  ): PrintFlitLayout =
    if prints.isEmpty then PrintFlitLayout(0, multiBeat = false, 0, 0, Vector.empty)
    else
      val maxPrintId     = prints.map(_.printId).maxOption.getOrElse(0)
      val minIdBits      = math.max(1, 32 - Integer.numberOfLeadingZeros(math.max(1, maxPrintId)))
      val idW            = math.max(math.min(16, math.max(1, payloadW / 4)), minIdBits)
      val singleArgSpace = payloadW - idW
      val argTotals      = prints.map(p => if p.argPortNames.isEmpty then 0 else p.argWidths.map(w => math.max(1, w)).sum)
      val multiBeat      = argTotals.exists(_ > singleArgSpace)
      if !multiBeat then
        PrintFlitLayout(
          idW = idW,
          multiBeat = false,
          headArgBits = math.max(0, singleArgSpace),
          contArgBits = 0,
          beatsPerPrint = Vector.fill(prints.size)(1)
        )
      else
        val headArgBits = payloadW - 2 - idW
        val contArgBits = payloadW - 2
        val beats       = argTotals.map { tw =>
          if headArgBits <= 0 || contArgBits <= 0 then 0
          else if tw <= headArgBits then 1
          else 1 + (tw - headArgBits + contArgBits - 1) / contArgBits
        }
        PrintFlitLayout(
          idW = idW,
          multiBeat = true,
          headArgBits = headArgBits,
          contArgBits = contArgBits,
          beatsPerPrint = beats
        )

  /** Emits a lossless latched print bank (with automatic multi-beat framing for arbitrarily wide `printf` arguments) so
    * prints are never dropped or truncated by simultaneous events, wide operands, or `ready == 0`.
    */
  private[passes] def buildLatchedPrintBank(
    block:    Block,
    ns:       ModuleNamespace,
    prefix:   String,
    clk:      Value,
    rst:      Value,
    notRst:   Value,
    prints:   Vector[SignalExtractPass.SlotPrintInput],
    portMap:  Map[String, Value],
    payloadW: Int,
    loc:      Location
  )(
    using Arena,
    Context
  ): (Value, Value, Value, Value => Unit) =
    val zero1 = FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
    val one1  = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
    val zeroP = FirrtlIrUtils.emitConstUInt(block, payloadW, 0, loc)
    if prints.isEmpty then (zero1, zeroP, zero1, (_: Value) => ())
    else
      val layout = computePrintLayout(prints, payloadW)
      val idW    = layout.idW
      require(
        idW <= payloadW,
        s"TelemetryEncoderPass ($prefix): printId width $idW exceeds payload width $payloadW"
      )

      if !layout.multiBeat then
        val argSpace = layout.headArgBits
        val pendEns  = prints.indices.toVector.map { i =>
          FirrtlIrUtils.emitRegReset(
            block,
            ns.newName(s"${prefix}_pr_pend_$i"),
            1.getUInt,
            clk,
            rst,
            zero1,
            loc = loc,
            resetType = RegResetType.AsyncReset
          )
        }
        val pendPays = prints.indices.toVector.map { i =>
          FirrtlIrUtils.emitRegReset(
            block,
            ns.newName(s"${prefix}_pr_pay_$i"),
            payloadW.getUInt,
            clk,
            rst,
            zeroP,
            loc = loc,
            resetType = RegResetType.AsyncReset
          )
        }
        val newEns   = prints.map(p => FirrtlIrUtils.emitAnd(block, notRst, portMap(p.enPortName), loc))
        val newPays  = prints.map { p =>
          val idConst = FirrtlIrUtils.emitConstUInt(block, idW, p.printId, loc)
          if argSpace <= 0 then fitWidth(block, idConst, payloadW, loc)
          else
            val argPack =
              if p.argPortNames.isEmpty then FirrtlIrUtils.emitConstUInt(block, argSpace, 0, loc)
              else
                val uArgs  = p.argPortNames.map(pn => toUInt(block, portMap(pn), loc))
                val rawCat = uArgs.tail.foldLeft(uArgs.head) { (acc, u) =>
                  FirrtlIrUtils.emitCat(block, u, acc, loc)
                }
                fitWidth(block, rawCat, argSpace, loc)
            fitWidth(block, FirrtlIrUtils.emitCat(block, idConst, argPack, loc), payloadW, loc)
        }
        val hasPend  = FirrtlIrUtils.emitOrAll(block, pendEns, loc)
        val anyNew   = FirrtlIrUtils.emitOrAll(block, newEns, loc)
        val anyPrint = FirrtlIrUtils.emitOr(block, hasPend, anyNew, loc)
        val srcEns   = pendEns.zip(newEns).map { case (p, n) => FirrtlIrUtils.emitMux(block, hasPend, p, n, loc) }
        val srcPays  = prints.indices.toVector.map { i =>
          FirrtlIrUtils.emitMux(block, hasPend, pendPays(i), newPays(i), loc)
        }
        val selPay   = srcEns.zip(srcPays).init.foldRight(srcPays.last) { case ((en, pay), fb) =>
          FirrtlIrUtils.emitMux(block, en, pay, fb, loc)
        }

        val printSelected = mutable.ArrayBuffer.empty[Value]
        var earlierAny    = zero1
        for en <- srcEns do
          val sel = FirrtlIrUtils.emitAnd(block, en, FirrtlIrUtils.emitNot(block, earlierAny, loc), loc)
          printSelected += sel
          earlierAny = FirrtlIrUtils.emitOr(block, earlierAny, en, loc)

        val ovfWire = FirrtlIrUtils.emitWire(block, ns.newName(s"${prefix}_pr_ovf"), 1.getUInt, loc)
        val notHasP = FirrtlIrUtils.emitNot(block, hasPend, loc)
        def wireGrant(grant: Value): Unit =
          val ovfTerms = mutable.ArrayBuffer.empty[Value]
          for i <- prints.indices do
            val prGranted      = FirrtlIrUtils.emitAnd(block, grant, printSelected(i), loc)
            val servedFromPend = FirrtlIrUtils.emitAnd(block, prGranted, hasPend, loc)
            val servedFromNew  = FirrtlIrUtils.emitAnd(block, prGranted, notHasP, loc)
            val p              = pendEns(i)
            val n              = newEns(i)
            val oldSurvives    = FirrtlIrUtils.emitAnd(block, p, FirrtlIrUtils.emitNot(block, servedFromPend, loc), loc)
            val newUnserved    = FirrtlIrUtils.emitAnd(block, n, FirrtlIrUtils.emitNot(block, servedFromNew, loc), loc)
            ovfTerms += FirrtlIrUtils.emitAnd(block, oldSurvives, newUnserved, loc)
            val nextPend       = FirrtlIrUtils.emitOr(block, oldSurvives, newUnserved, loc)
            val loadNew        = FirrtlIrUtils.emitAnd(block, newUnserved, FirrtlIrUtils.emitNot(block, oldSurvives, loc), loc)
            val nextPay        = FirrtlIrUtils.emitMux(block, loadNew, newPays(i), pendPays(i), loc)
            FirrtlIrUtils.emitConnect(block, p, nextPend, loc)
            FirrtlIrUtils.emitConnect(block, pendPays(i), nextPay, loc)
          FirrtlIrUtils.emitConnect(block, ovfWire, FirrtlIrUtils.emitOrAll(block, ovfTerms.toSeq, loc), loc)

        (anyPrint, selPay, ovfWire, wireGrant)
      else
        // Multi-beat lossless Header + Continuation serializer:
        //   Header beat (isCont=0): [0][isLast][printId : idW][args[headArgBits-1 : 0]]
        //   Cont   beat (isCont=1): [1][isLast][remArgs[contArgBits-1 : 0]] (shifted right by contArgBits per beat)
        val headArgBits = layout.headArgBits
        val contArgBits = layout.contArgBits
        require(
          headArgBits >= 1 && contArgBits >= 1,
          s"TelemetryEncoderPass ($prefix): multi-beat print requires payloadW >= idW + 3 (payloadW=$payloadW, idW=$idW)"
        )
        val beatsPerPr  = layout.beatsPerPrint
        val maxBeats    = beatsPerPr.max
        val beatIdxW    = math.max(1, 32 - Integer.numberOfLeadingZeros(math.max(1, maxBeats - 1)))
        val zeroBeat    = FirrtlIrUtils.emitConstUInt(block, beatIdxW, 0, loc)
        val oneBeat     = FirrtlIrUtils.emitConstUInt(block, beatIdxW, 1, loc)

        val newEns     = prints.map(p => FirrtlIrUtils.emitAnd(block, notRst, portMap(p.enPortName), loc))
        val newRawArgs = prints.map { p =>
          if p.argPortNames.isEmpty then zero1
          else
            val uArgs = p.argPortNames.map(pn => toUInt(block, portMap(pn), loc))
            uArgs.tail.foldLeft(uArgs.head)((acc, u) => FirrtlIrUtils.emitCat(block, u, acc, loc))
        }
        val argWidths  = newRawArgs.map(v => math.max(1, v.getType.getBitWidth(ignoreFlip = true).toInt))
        val remMaxW    = math.max(1, argWidths.max - headArgBits)
        val zeroRem    = FirrtlIrUtils.emitConstUInt(block, remMaxW, 0, loc)

        val pendEns  = prints.indices.toVector.map { i =>
          FirrtlIrUtils.emitRegReset(
            block,
            ns.newName(s"${prefix}_pr_pend_$i"),
            1.getUInt,
            clk,
            rst,
            zero1,
            loc = loc,
            resetType = RegResetType.AsyncReset
          )
        }
        val pendArgs = prints.indices.toVector.map { i =>
          val w = argWidths(i)
          FirrtlIrUtils.emitRegReset(
            block,
            ns.newName(s"${prefix}_pr_args_$i"),
            w.getUInt,
            clk,
            rst,
            FirrtlIrUtils.emitConstUInt(block, w, 0, loc),
            loc = loc,
            resetType = RegResetType.AsyncReset
          )
        }

        // Shared multi-beat continuation shift register & beat counter
        val activeMulti  = FirrtlIrUtils.emitRegReset(
          block,
          ns.newName(s"${prefix}_pr_mb_active"),
          1.getUInt,
          clk,
          rst,
          zero1,
          loc = loc,
          resetType = RegResetType.AsyncReset
        )
        val activeBeat   = FirrtlIrUtils.emitRegReset(
          block,
          ns.newName(s"${prefix}_pr_mb_beat"),
          beatIdxW.getUInt,
          clk,
          rst,
          zeroBeat,
          loc = loc,
          resetType = RegResetType.AsyncReset
        )
        val activeLastB  = FirrtlIrUtils.emitRegReset(
          block,
          ns.newName(s"${prefix}_pr_mb_last"),
          beatIdxW.getUInt,
          clk,
          rst,
          zeroBeat,
          loc = loc,
          resetType = RegResetType.AsyncReset
        )
        val activeRemArg = FirrtlIrUtils.emitRegReset(
          block,
          ns.newName(s"${prefix}_pr_mb_rem"),
          remMaxW.getUInt,
          clk,
          rst,
          zeroRem,
          loc = loc,
          resetType = RegResetType.AsyncReset
        )

        val hasPend    = FirrtlIrUtils.emitOrAll(block, pendEns, loc)
        val anyNew     = FirrtlIrUtils.emitOrAll(block, newEns, loc)
        val anyHdrCand = FirrtlIrUtils.emitOr(block, hasPend, anyNew, loc)
        val anyPrint   = FirrtlIrUtils.emitOr(block, activeMulti, anyHdrCand, loc)

        val srcEns  = pendEns.zip(newEns).map { case (p, n) => FirrtlIrUtils.emitMux(block, hasPend, p, n, loc) }
        val srcArgs = prints.indices.toVector.map { i =>
          FirrtlIrUtils.emitMux(block, hasPend, pendArgs(i), newRawArgs(i), loc)
        }

        val headPayloads = prints.indices.toVector.map { i =>
          val isLastC   = if beatsPerPr(i) <= 1 then one1 else zero1
          val idConst   = FirrtlIrUtils.emitConstUInt(block, idW, prints(i).printId, loc)
          val headData  = fitWidth(block, srcArgs(i), headArgBits, loc)
          val hdrPrefix = FirrtlIrUtils.emitCat(block, zero1, isLastC, loc)
          fitWidth(
            block,
            FirrtlIrUtils.emitCat(block, FirrtlIrUtils.emitCat(block, hdrPrefix, idConst, loc), headData, loc),
            payloadW,
            loc
          )
        }
        val remPayloads  = prints.indices.toVector.map { i =>
          val w = argWidths(i)
          if w <= headArgBits then zeroRem
          else
            val hiSlice = FirrtlIrUtils.emitBits(block, srcArgs(i), w - 1, headArgBits, loc)
            fitWidth(block, hiSlice, remMaxW, loc)
        }
        val lastBeatVals = beatsPerPr.map(b => FirrtlIrUtils.emitConstUInt(block, beatIdxW, math.max(0, b - 1), loc))
        val isMultiVals  = beatsPerPr.map(b => if b > 1 then one1 else zero1)

        val selHeadPay  = srcEns.zip(headPayloads).init.foldRight(headPayloads.last) { case ((en, pay), fb) =>
          FirrtlIrUtils.emitMux(block, en, pay, fb, loc)
        }
        val selRemArgs  = srcEns.zip(remPayloads).init.foldRight(remPayloads.last) { case ((en, rem), fb) =>
          FirrtlIrUtils.emitMux(block, en, rem, fb, loc)
        }
        val selLastBeat = srcEns.zip(lastBeatVals).init.foldRight(lastBeatVals.last) { case ((en, lb), fb) =>
          FirrtlIrUtils.emitMux(block, en, lb, fb, loc)
        }
        val selIsMulti  = srcEns.zip(isMultiVals).init.foldRight(isMultiVals.last) { case ((en, mb), fb) =>
          FirrtlIrUtils.emitMux(block, en, mb, fb, loc)
        }

        val isContLast  = FirrtlIrUtils.emitEq(block, activeBeat, activeLastB, loc)
        val contChunk   = fitWidth(block, activeRemArg, contArgBits, loc)
        val contPayload = fitWidth(
          block,
          FirrtlIrUtils.emitCat(block, FirrtlIrUtils.emitCat(block, one1, isContLast, loc), contChunk, loc),
          payloadW,
          loc
        )
        val selPay      = FirrtlIrUtils.emitMux(block, activeMulti, contPayload, selHeadPay, loc)

        val printSelected = mutable.ArrayBuffer.empty[Value]
        var earlierAny    = zero1
        for en <- srcEns do
          val sel = FirrtlIrUtils.emitAnd(block, en, FirrtlIrUtils.emitNot(block, earlierAny, loc), loc)
          printSelected += sel
          earlierAny = FirrtlIrUtils.emitOr(block, earlierAny, en, loc)

        val ovfWire = FirrtlIrUtils.emitWire(block, ns.newName(s"${prefix}_pr_ovf"), 1.getUInt, loc)
        val notHasP = FirrtlIrUtils.emitNot(block, hasPend, loc)
        val notAct  = FirrtlIrUtils.emitNot(block, activeMulti, loc)
        def wireGrant(grant: Value): Unit =
          val hdrGrant   = FirrtlIrUtils.emitAnd(block, grant, notAct, loc)
          val contGrant  = FirrtlIrUtils.emitAnd(block, grant, activeMulti, loc)
          val startMulti = FirrtlIrUtils.emitAnd(block, hdrGrant, selIsMulti, loc)
          val finishCont = FirrtlIrUtils.emitAnd(block, contGrant, isContLast, loc)
          val stepCont   = FirrtlIrUtils.emitAnd(block, contGrant, FirrtlIrUtils.emitNot(block, isContLast, loc), loc)

          val nextActive = FirrtlIrUtils.emitMux(
            block,
            activeMulti,
            FirrtlIrUtils.emitMux(block, finishCont, zero1, one1, loc),
            startMulti,
            loc
          )
          val beatIncRaw = FirrtlIrUtils.emitAdd(block, activeBeat, oneBeat, loc)
          val beatInc    = FirrtlIrUtils.emitBits(block, beatIncRaw, beatIdxW - 1, 0, loc)
          val nextBeat   = FirrtlIrUtils.emitMux(
            block,
            startMulti,
            oneBeat,
            FirrtlIrUtils.emitMux(
              block,
              finishCont,
              zeroBeat,
              FirrtlIrUtils.emitMux(block, stepCont, beatInc, activeBeat, loc),
              loc
            ),
            loc
          )
          val nextLastB  = FirrtlIrUtils.emitMux(block, startMulti, selLastBeat, activeLastB, loc)
          val shiftedRem =
            if remMaxW <= contArgBits then zeroRem
            else
              fitWidth(block, FirrtlIrUtils.emitBits(block, activeRemArg, remMaxW - 1, contArgBits, loc), remMaxW, loc)
          val nextRemArg = FirrtlIrUtils.emitMux(
            block,
            startMulti,
            selRemArgs,
            FirrtlIrUtils.emitMux(block, stepCont, shiftedRem, activeRemArg, loc),
            loc
          )
          FirrtlIrUtils.emitConnect(block, activeMulti, nextActive, loc)
          FirrtlIrUtils.emitConnect(block, activeBeat, nextBeat, loc)
          FirrtlIrUtils.emitConnect(block, activeLastB, nextLastB, loc)
          FirrtlIrUtils.emitConnect(block, activeRemArg, nextRemArg, loc)

          val ovfTerms = mutable.ArrayBuffer.empty[Value]
          for i <- prints.indices do
            val prGranted      = FirrtlIrUtils.emitAnd(block, hdrGrant, printSelected(i), loc)
            val servedFromPend = FirrtlIrUtils.emitAnd(block, prGranted, hasPend, loc)
            val servedFromNew  = FirrtlIrUtils.emitAnd(block, prGranted, notHasP, loc)
            val p              = pendEns(i)
            val n              = newEns(i)
            val oldSurvives    = FirrtlIrUtils.emitAnd(block, p, FirrtlIrUtils.emitNot(block, servedFromPend, loc), loc)
            val newUnserved    = FirrtlIrUtils.emitAnd(block, n, FirrtlIrUtils.emitNot(block, servedFromNew, loc), loc)
            ovfTerms += FirrtlIrUtils.emitAnd(block, oldSurvives, newUnserved, loc)
            val nextPend       = FirrtlIrUtils.emitOr(block, oldSurvives, newUnserved, loc)
            val loadNew        = FirrtlIrUtils.emitAnd(block, newUnserved, FirrtlIrUtils.emitNot(block, oldSurvives, loc), loc)
            val nextArgs       = FirrtlIrUtils.emitMux(block, loadNew, newRawArgs(i), pendArgs(i), loc)
            FirrtlIrUtils.emitConnect(block, p, nextPend, loc)
            FirrtlIrUtils.emitConnect(block, pendArgs(i), nextArgs, loc)
          FirrtlIrUtils.emitConnect(block, ovfWire, FirrtlIrUtils.emitOrAll(block, ovfTerms.toSeq, loc), loc)

        (anyPrint, selPay, ovfWire, wireGrant)

  /** Emits a 0-cycle-bypass Ready-Valid stability hold stage so that once `valid == 1 && ready == 0`, the presented
    * `flit` stays 100% immutable until `ready == 1` even if higher-priority events arrive while stalled.
    *
    * Returns `bankAdvance`: high when `holdValid == 0 && candValid == 1`, signaling the winning bank to retire its
    * selected item (either directly to the output on `ready == 1`, or into `holdFlit` on `ready == 0`).
    */
  private[passes] def emitStableOutputStage(
    block:     Block,
    ns:        ModuleNamespace,
    prefix:    String,
    clk:       Value,
    rst:       Value,
    notRst:    Value,
    flitWidth: Int,
    candValid: Value,
    candFlit:  Value,
    outValid:  Value,
    outReady:  Value,
    outFlit:   Value,
    loc:       Location
  )(
    using Arena,
    Context
  ): Value =
    val zero1    = FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
    val zeroF    = FirrtlIrUtils.emitConstUInt(block, flitWidth, 0, loc)
    val holdVal  =
      FirrtlIrUtils.emitRegReset(
        block,
        ns.newName(s"${prefix}_hold_valid"),
        1.getUInt,
        clk,
        rst,
        zero1,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )
    val holdFlit =
      FirrtlIrUtils.emitRegReset(
        block,
        ns.newName(s"${prefix}_hold_flit"),
        flitWidth.getUInt,
        clk,
        rst,
        zeroF,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )

    val notHold     = FirrtlIrUtils.emitNot(block, holdVal, loc)
    val notReady    = FirrtlIrUtils.emitNot(block, outReady, loc)
    val bankAdvance = FirrtlIrUtils.emitAndAll(block, Seq(notRst, notHold, candValid), loc)
    val effValid    = FirrtlIrUtils.emitAnd(block, notRst, FirrtlIrUtils.emitOr(block, holdVal, candValid, loc), loc)
    val effFlit     = FirrtlIrUtils.emitMux(block, holdVal, holdFlit, candFlit, loc)

    val stallNew     = FirrtlIrUtils.emitAnd(block, bankAdvance, notReady, loc)
    val holdKeep     = FirrtlIrUtils.emitAnd(block, holdVal, notReady, loc)
    val nextHoldVal  = FirrtlIrUtils.emitOr(block, holdKeep, stallNew, loc)
    val nextHoldFlit = FirrtlIrUtils.emitMux(block, stallNew, candFlit, holdFlit, loc)
    FirrtlIrUtils.emitConnect(block, holdVal, nextHoldVal, loc)
    FirrtlIrUtils.emitConnect(block, holdFlit, nextHoldFlit, loc)

    FirrtlIrUtils.emitConnect(block, outValid, effValid, loc)
    FirrtlIrUtils.emitConnect(block, outFlit, effFlit, loc)
    bankAdvance

/** Built-in Codec #1: Lossless Zero-Skip Delta-Cycle RLE + Multi-Chunk Priority-Arbitrated Flit Stream.
  *
  *   - Skips all idle cycles while incrementing a 16-bit `rle_idle_cycles` counter (emitting an `IdleSync` heartbeat
  *     Flit on saturation `0xFFFF`, with bit 0 of the idle payload carrying the sticky backpressure overflow flag).
  *   - **Backpressure & `delta_cycles` semantics**: Event banks use a 1-bit-per-event pending bitmap plus a 1-entry
  *     Ready-Valid hold stage (`hold_valid`/`hold_flit`) rather than an unbounded cycle-by-cycle FIFO. While
  *     `telemetry_ready == 0`, the presented flit stays strictly immutable, distinct event bits arriving across
  *     multiple stalled cycles coalesce into the pending bitmap without triggering overflow, a repeat on the same bit
  *     sets `overflow` once capacity is exceeded, and `delta_cycles` counts target cycles between bank-advance ticks
  *     (not raw event arrival timestamps). For exact per-event target-cycle reconstruction under host stalls, either
  *     keep `telemetry_ready == 1` by backpressuring FAME-1 `targetCycleFinishing` via the telemetry source channel or
  *     plug in a timestamped FIFO [[FameCompressionCodec]] via `firrtl.instance_choice`.
  *   - Strict priority arbitration: `Assert/LtlAssert/Stop/Assume (2'b01)` > `Cover (2'b10)` > `Print (2'b11)` >
  *     `IdleSync (2'b00)`.
  *   - Flit layout (`flitWidth >= 28`): `[W-1 : W-2] = kind`, `[W-3 : W-18] = delta_cycles`, `[W-19 : 0] = payload`.
  *     When an event class has `<= payloadW` signals, `payload` is the direct bitmask; when `> payloadW`, the upper 8
  *     bits of `payload` carry `chunkIdx` and the lower `payloadW - 8` bits carry the chunk bitmask.
  */
object ZeroSkipRleCodec extends FameCompressionCodec:
  val caseName: String = "ZeroSkipRle"

  def emitCodecModule(
    circuit: Operation,
    modName: String,
    spec:    TelemetryCodecSpec
  )(
    using Arena,
    Context
  ): Unit =
    require(spec.flitWidth >= 28, s"ZeroSkipRleCodec requires flitWidth >= 28 (got ${spec.flitWidth})")
    val (modOp, body, portMap) = FameCompressionCodec.buildCodecModuleShell(circuit, modName, spec)
    val ns                     = ModuleNamespace.fromModule(modOp)
    val loc                    = FirrtlIrUtils.unknownLoc
    val clk                    = portMap("clock")
    val rstRaw                 = portMap("reset")
    val rst                    = FirrtlIrUtils.emitAsAsyncReset(body, rstRaw, loc)
    val notRst                 = FirrtlIrUtils.emitNot(body, rstRaw, loc)
    val outValid               = portMap("telemetry_valid")
    val outReady               = portMap("telemetry_ready")
    val outFlit                = portMap("telemetry_flit")
    val payloadW               = spec.flitWidth - 18

    // 1. Partition events into Assert-class (highest priority) vs Cover-class with lossless latched chunk banks
    val assertEvs     = spec.events.filterNot(_.kind == "Cover")
    val coverEvs      = spec.events.filter(_.kind == "Cover")
    val assertIdxMode = assertEvs.size > payloadW
    val coverIdxMode  = coverEvs.size > payloadW
    val assertChunkW  = if assertIdxMode then math.max(1, payloadW - 8) else payloadW
    val coverChunkW   = if coverIdxMode then math.max(1, payloadW - 8) else payloadW

    val (anyAssert, assertPayload, assertOvf, wireAssertGrant) = FameCompressionCodec.buildLatchedChunkBank(
      body,
      ns,
      "rle_assert",
      clk,
      rst,
      notRst,
      assertEvs.map(e => portMap(e.portName)),
      payloadW,
      assertChunkW,
      includeIdx = assertIdxMode,
      idxBits = 8,
      loc
    )
    val (anyCover, coverPayload, coverOvf, wireCoverGrant)     = FameCompressionCodec.buildLatchedChunkBank(
      body,
      ns,
      "rle_cover",
      clk,
      rst,
      notRst,
      coverEvs.map(e => portMap(e.portName)),
      payloadW,
      coverChunkW,
      includeIdx = coverIdxMode,
      idxBits = 8,
      loc
    )
    val (anyPrint, printPayload, printOvf, wirePrintGrant)     = FameCompressionCodec.buildLatchedPrintBank(
      body,
      ns,
      "rle",
      clk,
      rst,
      notRst,
      spec.prints,
      portMap,
      payloadW,
      loc
    )

    // 2. 16-bit zero-skip delta_cycles counter + sticky backpressure overflow flag
    val zero1     = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
    val zero16    = FirrtlIrUtils.emitConstUInt(body, 16, 0, loc)
    val one16     = FirrtlIrUtils.emitConstUInt(body, 16, 1, loc)
    val max16     = FirrtlIrUtils.emitConstUInt(body, 16, 0xffff, loc)
    val idleCnt   =
      FirrtlIrUtils.emitRegReset(
        body,
        ns.newName("rle_idle_cycles"),
        16.getUInt,
        clk,
        rst,
        zero16,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )
    val idleSat   = FirrtlIrUtils.emitEq(body, idleCnt, max16, loc)
    val anyEvent  = FirrtlIrUtils.emitOrAll(body, Seq(anyAssert, anyCover, anyPrint), loc)
    val candValid = FirrtlIrUtils.emitAnd(body, notRst, FirrtlIrUtils.emitOr(body, anyEvent, idleSat, loc), loc)

    // Sticky overflow indicator reported in IdleSync payload bit 0
    val ovfReg    = FirrtlIrUtils.emitRegReset(
      body,
      ns.newName("rle_overflow"),
      1.getUInt,
      clk,
      rst,
      zero1,
      loc = loc,
      resetType = RegResetType.AsyncReset
    )
    val anyOvfNow = FirrtlIrUtils.emitOrAll(body, Seq(assertOvf, coverOvf, printOvf), loc)
    val nextOvf   = FirrtlIrUtils.emitOr(body, ovfReg, anyOvfNow, loc)
    FirrtlIrUtils.emitConnect(body, ovfReg, nextOvf, loc)
    val idlePay   = FameCompressionCodec.fitWidth(body, ovfReg, payloadW, loc)

    // 3. Priority-arbitrated packet kind + payload -> fixed-width Flit + Ready-Valid stable output hold stage
    val kIdle   = FirrtlIrUtils.emitConstUInt(body, 2, 0, loc)
    val kAssert = FirrtlIrUtils.emitConstUInt(body, 2, 1, loc)
    val kCover  = FirrtlIrUtils.emitConstUInt(body, 2, 2, loc)
    val kPrint  = FirrtlIrUtils.emitConstUInt(body, 2, 3, loc)

    val kind1 = FirrtlIrUtils.emitMux(body, anyPrint, kPrint, kIdle, loc)
    val kind2 = FirrtlIrUtils.emitMux(body, anyCover, kCover, kind1, loc)
    val kind  = FirrtlIrUtils.emitMux(body, anyAssert, kAssert, kind2, loc)

    val pay1 = FirrtlIrUtils.emitMux(body, anyPrint, printPayload, idlePay, loc)
    val pay2 = FirrtlIrUtils.emitMux(body, anyCover, coverPayload, pay1, loc)
    val pay  = FirrtlIrUtils.emitMux(body, anyAssert, assertPayload, pay2, loc)

    val hdr      = FirrtlIrUtils.emitCat(body, kind, idleCnt, loc)
    val candFlit = FameCompressionCodec.fitWidth(body, FirrtlIrUtils.emitCat(body, hdr, pay, loc), spec.flitWidth, loc)

    val bankAdvance = FameCompressionCodec.emitStableOutputStage(
      body,
      ns,
      "rle",
      clk,
      rst,
      notRst,
      spec.flitWidth,
      candValid,
      candFlit,
      outValid,
      outReady,
      outFlit,
      loc
    )

    val incRaw   = FirrtlIrUtils.emitAdd(body, idleCnt, one16, loc)
    val inc16    = FirrtlIrUtils.emitBits(body, incRaw, 15, 0, loc)
    val nextIdle =
      FirrtlIrUtils.emitMux(body, bankAdvance, zero16, FirrtlIrUtils.emitMux(body, idleSat, max16, inc16, loc), loc)
    FirrtlIrUtils.emitConnect(body, idleCnt, nextIdle, loc)

    // Wire arbitration grants back to each latched bank
    val notAssert = FirrtlIrUtils.emitNot(body, anyAssert, loc)
    val notCover  = FirrtlIrUtils.emitNot(body, anyCover, loc)
    wireAssertGrant(FirrtlIrUtils.emitAnd(body, bankAdvance, anyAssert, loc))
    wireCoverGrant(FirrtlIrUtils.emitAndAll(body, Seq(bankAdvance, notAssert, anyCover), loc))
    wirePrintGrant(FirrtlIrUtils.emitAndAll(body, Seq(bankAdvance, notAssert, notCover, anyPrint), loc))

/** Built-in Codec #2: Lossless Sparse-Chunk + Zero-Skip Multi-Cycle Compressor.
  *
  * Compresses wide sparse event vectors by draining EVERY active 8-bit chunk `(chunkIdx[7:0], chunkData[7:0])` across
  * consecutive flits using latched per-bit pending registers plus a Ready-Valid output hold stage, while sharing the
  * exact same `firrtl.instance_choice` interface as [[ZeroSkipRleCodec]]. See [[ZeroSkipRleCodec]] for bitmap
  * coalescing and `delta_cycles` semantics under `telemetry_ready == 0` backpressure.
  */
object SparseChunkCodec extends FameCompressionCodec:
  val caseName:              String = "SparseChunk"
  override def minFlitWidth: Int    = 34

  def emitCodecModule(
    circuit: Operation,
    modName: String,
    spec:    TelemetryCodecSpec
  )(
    using Arena,
    Context
  ): Unit =
    require(spec.flitWidth >= 34, s"SparseChunkCodec requires flitWidth >= 34 (got ${spec.flitWidth})")
    val (modOp, body, portMap) = FameCompressionCodec.buildCodecModuleShell(circuit, modName, spec)
    val ns                     = ModuleNamespace.fromModule(modOp)
    val loc                    = FirrtlIrUtils.unknownLoc
    val clk                    = portMap("clock")
    val rstRaw                 = portMap("reset")
    val rst                    = FirrtlIrUtils.emitAsAsyncReset(body, rstRaw, loc)
    val notRst                 = FirrtlIrUtils.emitNot(body, rstRaw, loc)
    val outValid               = portMap("telemetry_valid")
    val outReady               = portMap("telemetry_ready")
    val outFlit                = portMap("telemetry_flit")
    val payloadW               = spec.flitWidth - 18

    val (anyEv, evPayload, evOvf, wireEvGrant) = FameCompressionCodec.buildLatchedChunkBank(
      body,
      ns,
      "sparse_ev",
      clk,
      rst,
      notRst,
      spec.events.map(e => portMap(e.portName)),
      payloadW,
      chunkW = 8,
      includeIdx = true,
      idxBits = 8,
      loc
    )
    val (anyPr, prPayload, prOvf, wirePrGrant) = FameCompressionCodec.buildLatchedPrintBank(
      body,
      ns,
      "sparse",
      clk,
      rst,
      notRst,
      spec.prints,
      portMap,
      payloadW,
      loc
    )

    val zero1     = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
    val zero16    = FirrtlIrUtils.emitConstUInt(body, 16, 0, loc)
    val one16     = FirrtlIrUtils.emitConstUInt(body, 16, 1, loc)
    val max16     = FirrtlIrUtils.emitConstUInt(body, 16, 0xffff, loc)
    val idleCnt   =
      FirrtlIrUtils.emitRegReset(
        body,
        ns.newName("sparse_idle_cycles"),
        16.getUInt,
        clk,
        rst,
        zero16,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )
    val idleSat   = FirrtlIrUtils.emitEq(body, idleCnt, max16, loc)
    val candValid =
      FirrtlIrUtils.emitAnd(body, notRst, FirrtlIrUtils.emitOrAll(body, Seq(anyEv, anyPr, idleSat), loc), loc)

    val ovfReg  = FirrtlIrUtils.emitRegReset(
      body,
      ns.newName("sparse_overflow"),
      1.getUInt,
      clk,
      rst,
      zero1,
      loc = loc,
      resetType = RegResetType.AsyncReset
    )
    val nextOvf = FirrtlIrUtils.emitOr(body, ovfReg, FirrtlIrUtils.emitOr(body, evOvf, prOvf, loc), loc)
    FirrtlIrUtils.emitConnect(body, ovfReg, nextOvf, loc)
    val idlePay = FameCompressionCodec.fitWidth(body, ovfReg, payloadW, loc)

    val kind     = FirrtlIrUtils.emitMux(
      body,
      anyEv,
      FirrtlIrUtils.emitConstUInt(body, 2, 1, loc),
      FirrtlIrUtils.emitMux(
        body,
        anyPr,
        FirrtlIrUtils.emitConstUInt(body, 2, 3, loc),
        FirrtlIrUtils.emitConstUInt(body, 2, 0, loc),
        loc
      ),
      loc
    )
    val pay      = FirrtlIrUtils.emitMux(
      body,
      anyEv,
      evPayload,
      FirrtlIrUtils.emitMux(body, anyPr, prPayload, idlePay, loc),
      loc
    )
    val candFlit = FameCompressionCodec.fitWidth(
      body,
      FirrtlIrUtils.emitCat(body, FirrtlIrUtils.emitCat(body, kind, idleCnt, loc), pay, loc),
      spec.flitWidth,
      loc
    )

    val bankAdvance = FameCompressionCodec.emitStableOutputStage(
      body,
      ns,
      "sparse",
      clk,
      rst,
      notRst,
      spec.flitWidth,
      candValid,
      candFlit,
      outValid,
      outReady,
      outFlit,
      loc
    )

    val inc16    = FirrtlIrUtils.emitBits(body, FirrtlIrUtils.emitAdd(body, idleCnt, one16, loc), 15, 0, loc)
    val nextIdle =
      FirrtlIrUtils.emitMux(body, bankAdvance, zero16, FirrtlIrUtils.emitMux(body, idleSat, max16, inc16, loc), loc)
    FirrtlIrUtils.emitConnect(body, idleCnt, nextIdle, loc)

    val notEv = FirrtlIrUtils.emitNot(body, anyEv, loc)
    wireEvGrant(FirrtlIrUtils.emitAnd(body, bankAdvance, anyEv, loc))
    wirePrGrant(FirrtlIrUtils.emitAndAll(body, Seq(bankAdvance, notEv, anyPr), loc))

/** Hardware Telemetry Compression Encoder Pass (`--fame-telemetry-encoder`).
  *
  * Populates every external `FameTelemetrySlot_<clk>` (tagged by Syntheke / [[SignalExtractPass]]) with a pluggable
  * multi-cycle hardware compressor selected via CIRCT native `firrtl.option @FameCodec` + `firrtl.instance_choice`,
  * without modifying the slot's fixed `Token + ReadyValid + Flit<W>` Syntheke Bridge boundary.
  */
final class TelemetryEncoderPass(
  codecs:       Seq[FameCompressionCodec] = Seq(ZeroSkipRleCodec, SparseChunkCodec),
  defaultCodec: Option[FameCompressionCodec] = None)
    extends ZaoziFirrtlPass:
  require(codecs.nonEmpty, "TelemetryEncoderPass requires at least one FameCompressionCodec")

  val passName:        String = "FameTelemetryEncoder"
  val passArgument:    String = "fame-telemetry-encoder"
  val passDescription: String =
    "Populate external Telemetry Slots with pluggable multi-cycle hardware compression codecs via firrtl.instance_choice"

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val slotMods = FirrtlIrUtils.firrtlModules(circuit).filter { m =>
      !m.getDiscardableAttributeByName(SignalExtractPass.AttrSlotInputsJson).isNull
    }
    if slotMods.isEmpty then return

    // Read-only zero-mutation preflight: validate codecs, defaultCodec, slot port interfaces, flit width match,
    // chunk-index capacities, and printf argument packing capacities BEFORE mutating the circuit!
    require(codecs.nonEmpty, "TelemetryEncoderPass: at least one FameCompressionCodec must be registered")
    defaultCodec.foreach { dc =>
      require(
        codecs.exists(_.caseName == dc.caseName),
        s"TelemetryEncoderPass: defaultCodec '${dc.caseName}' is not in registered codecs (${codecs.map(_.caseName).mkString(", ")})"
      )
    }

    val fixedSet =
      Set("clock", "reset", "telemetry", "telemetry_valid", "telemetry_ready", "telemetry_flit", "telemetry_token")
    for slotMod <- slotMods do
      val slotModName = FirrtlIrUtils.moduleName(slotMod)
      val manifest    = read[SignalExtractPass.SlotInputsManifest](
        slotMod.getDiscardableAttributeByName(SignalExtractPass.AttrSlotInputsJson).stringAttrGetValue
      )
      val slotPorts   = FirrtlIrUtils.readPorts(slotMod)
      val portByName  = slotPorts.map(p => p.name -> p).toMap
      require(
        portByName.get("clock").exists(p => p.direction == FirrtlDirection.In && p.tpe.isClock),
        s"TelemetryEncoderPass ($slotModName): missing input Clock port 'clock'"
      )
      require(
        portByName.get("reset").exists(_.direction == FirrtlDirection.In),
        s"TelemetryEncoderPass ($slotModName): missing input port 'reset'"
      )
      val actualFlitW = portByName.get("telemetry") match
        case Some(telP) =>
          require(telP.tpe.isBundle, s"TelemetryEncoderPass ($slotModName): port 'telemetry' must be a Bundle")
          for fn <- Seq("valid", "ready", "flit", "token") do
            require(
              FirrtlIrUtils.bundleFieldIndexOpt(telP.tpe, fn).isDefined,
              s"TelemetryEncoderPass ($slotModName): bundle port 'telemetry' is missing field '$fn'"
            )
          val fIdx = telP.tpe.getBundleFieldIndex("flit")
          telP.tpe.getBundleFieldByIndex(fIdx).getType.getBitWidth(ignoreFlip = true).toInt
        case None       =>
          val reqPorts = Seq(
            ("telemetry_valid", FirrtlDirection.Out),
            ("telemetry_ready", FirrtlDirection.In),
            ("telemetry_flit", FirrtlDirection.Out),
            ("telemetry_token", FirrtlDirection.In)
          )
          for (pn, dir) <- reqPorts do
            require(
              portByName.get(pn).exists(_.direction == dir),
              s"TelemetryEncoderPass ($slotModName): missing or wrong-direction port '$pn' (expected $dir)"
            )
          portByName("telemetry_flit").tpe.getBitWidth(ignoreFlip = true).toInt
      require(
        actualFlitW == manifest.flitWidth,
        s"TelemetryEncoderPass ($slotModName): manifest flitWidth (${manifest.flitWidth}) does not match actual telemetry_flit port width ($actualFlitW)"
      )

      for codec <- codecs do
        require(
          manifest.flitWidth >= codec.minFlitWidth,
          s"${codec.caseName} requires flitWidth >= ${codec.minFlitWidth} (got ${manifest.flitWidth})"
        )
        val payloadW  = manifest.flitWidth - 18
        val maxChunkW = math.max(1, payloadW - 8)
        codec.caseName match
          case "SparseChunk" =>
            // `SparseChunkCodec` combines ALL event kinds into one bank with fixed `chunkW = 8` (max 256 * 8 = 2048).
            val totalEvents = manifest.events.size
            val nChunks     = (totalEvents + 7) / 8
            require(
              nChunks <= 256,
              s"TelemetryEncoderPass ($slotModName, ${codec.caseName}): $totalEvents total events require $nChunks chunks (chunkW=8), exceeding 8-bit chunk-index capacity (256)"
            )
          case _             =>
            // `ZeroSkipRleCodec` splits events into two banks: `Cover` vs all non-`Cover` (`Assert`/`LtlAssert`/`Assume`).
            val coverCount  = manifest.events.count(_.kind == "Cover")
            val assertCount = manifest.events.size - coverCount
            for (bankName, cnt) <- Seq("Assert" -> assertCount, "Cover" -> coverCount) if cnt > payloadW do
              val nChunks = (cnt + maxChunkW - 1) / maxChunkW
              require(
                nChunks <= 256,
                s"TelemetryEncoderPass ($slotModName, ${codec.caseName}): $cnt '$bankName' bank events require $nChunks chunks, exceeding 8-bit chunk-index capacity (256)"
              )
        if manifest.prints.nonEmpty then
          val pLayout = FameCompressionCodec.computePrintLayout(manifest.prints, payloadW)
          if pLayout.idW > payloadW then
            throw new IllegalStateException(
              s"TelemetryEncoderPass ($slotModName, ${codec.caseName}): printId width ${pLayout.idW} exceeds payload width $payloadW"
            )
          if pLayout.multiBeat && (pLayout.headArgBits < 1 || pLayout.contArgBits < 1) then
            throw new IllegalStateException(
              s"TelemetryEncoderPass ($slotModName, ${codec.caseName}): multi-beat printf framing requires flitWidth >= ${18 + pLayout.idW + 3} " +
                s"(got flitWidth=${manifest.flitWidth}, payloadW=$payloadW, idW=${pLayout.idW})"
            )

    val defCodec = defaultCodec.getOrElse(codecs.head)
    FirrtlIrUtils.ensureOption(circuit, FameCompressionCodec.OptionName, codecs.map(_.caseName))

    val loc         = FirrtlIrUtils.unknownLoc
    val slotRecords = mutable.ArrayBuffer.empty[FameTelemetrySlotRecord]

    for slotMod <- slotMods do
      val manifest  = read[SignalExtractPass.SlotInputsManifest](
        slotMod.getDiscardableAttributeByName(SignalExtractPass.AttrSlotInputsJson).stringAttrGetValue
      )
      val slotAttr  = slotMod.getDiscardableAttributeByName(FameOm.AttrTelemetrySlot)
      val slotName  =
        if !slotAttr.isNull && slotAttr.isString then slotAttr.stringAttrGetValue else FirrtlIrUtils.moduleName(slotMod)
      val slotPorts = FirrtlIrUtils.readPorts(slotMod)
      val slotBody  = FirrtlIrUtils.moduleBody(slotMod)
      val portMap   = slotPorts.map(p => p.name -> slotBody.getArgument(p.index.toLong)).toMap

      val inputPorts = slotPorts.filterNot(p => fixedSet.contains(p.name)).map(p => (p.name, p.tpe))
      val spec       =
        TelemetryCodecSpec(manifest.clockDomain, manifest.flitWidth, manifest.events, manifest.prints, inputPorts)

      // 1. Emit one concrete hardware codec module per registered FameCompressionCodec (collision-free circuit symbols)
      val caseTargets = codecs.map { codec =>
        val modName =
          FirrtlIrUtils.uniqueCircuitSymbol(circuit, s"${FirrtlIrUtils.moduleName(slotMod)}_${codec.caseName}")
        codec.emitCodecModule(circuit, modName, spec)
        (codec.caseName, modName)
      }
      val defModName  = caseTargets.find(_._1 == defCodec.caseName).map(_._2).getOrElse(caseTargets.head._2)

      // 2. Clear placeholder stub ops inside the Telemetry Slot module body
      val oldOps = FirrtlIrUtils.opsIn(slotBody)
      for op <- oldOps.reverse do
        op.removeFromParent()
        op.destroy()

      // Resolve telemetry boundary signals from either a Syntheke/Zaozi `telemetry` bundle port or scalarized ports
      val resolvedPorts: Map[String, Value] =
        portMap.get("telemetry") match
          case Some(telBundle) =>
            val bTpe = telBundle.getType
            def sf(fieldName: String): Value =
              val fIdx = bTpe.getBundleFieldIndex(fieldName)
              val sfOp =
                summon[org.llvm.circt.scalalib.dialect.firrtl.operation.SubfieldApi].op(telBundle, BigInt(fIdx), loc)
              slotBody.appendOwnedOperation(sfOp.operation)
              sfOp.operation.getResult(0)
            portMap ++ Map(
              "telemetry_valid" -> sf("valid"),
              "telemetry_ready" -> sf("ready"),
              "telemetry_flit"  -> sf("flit"),
              "telemetry_token" -> sf("token")
            )
          case None            => portMap

      // 3. Instantiate the pluggable codec via CIRCT `firrtl.instance_choice`
      val rawSlotRst    = resolvedPorts("reset")
      val slotRstU1     =
        if rawSlotRst.getType.isUInt then rawSlotRst
        else FirrtlIrUtils.emitAsUInt(slotBody, rawSlotRst, loc)
      val finalPorts    = resolvedPorts + ("reset" -> slotRstU1)
      val allCodecPorts = Seq(
        ("clock", finalPorts("clock").getType, FirrtlDirection.In),
        ("reset", 1.getUInt, FirrtlDirection.In),
        ("telemetry_valid", finalPorts("telemetry_valid").getType, FirrtlDirection.Out),
        ("telemetry_ready", finalPorts("telemetry_ready").getType, FirrtlDirection.In),
        ("telemetry_flit", finalPorts("telemetry_flit").getType, FirrtlDirection.Out),
        ("telemetry_token", finalPorts("telemetry_token").getType, FirrtlDirection.In)
      ) ++ inputPorts.map { case (n, t) => (n, t, FirrtlDirection.In) }

      val choiceInst = FirrtlIrUtils.emitInstanceChoice(
        block = slotBody,
        instanceName = "codec",
        optionName = FameCompressionCodec.OptionName,
        defaultModule = defModName,
        caseTargets = caseTargets,
        ports = allCodecPorts,
        loc = loc
      )

      for ((pName, _, dir), idx) <- allCodecPorts.zipWithIndex do
        val slotArg = finalPorts(pName)
        val instRes = choiceInst.getResult(idx.toLong)
        if dir == FirrtlDirection.In then FirrtlIrUtils.emitConnect(slotBody, instRes, slotArg, loc)
        else FirrtlIrUtils.emitConnect(slotBody, slotArg, instRes, loc)

      val pLayout = FameCompressionCodec.computePrintLayout(manifest.prints, manifest.flitWidth - 18)

      slotRecords += FameTelemetrySlotRecord(
        slotName = slotName,
        clockDomain = manifest.clockDomain,
        flitWidth = manifest.flitWidth,
        codecOption = s"${FameCompressionCodec.OptionName}:${defCodec.caseName}",
        eventCount = manifest.events.size,
        printCount = manifest.prints.size,
        printIdWidth = pLayout.idW,
        printMultiBeat = pLayout.multiBeat,
        printHeadArgBits = pLayout.headArgBits,
        printContArgBits = pLayout.contArgBits
      )

    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(telemetrySlots = (snap.telemetrySlots ++ slotRecords.toVector).distinctBy(_.slotName))
    }
end TelemetryEncoderPass
