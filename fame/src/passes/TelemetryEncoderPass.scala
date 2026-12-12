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
import org.llvm.circt.scalalib.dialect.firrtl.operation.{ModuleApi, given}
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

  /** Fits `v` (width `srcW`) into exact `dstW` bits via zero-extension (cat with 0) or LSB slicing. */
  private[passes] def fitWidth(
    block: Block,
    v:     Value,
    dstW:  Int,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val srcW = math.max(1, v.getType.getBitWidth(ignoreFlip = true).toInt)
    if srcW == dstW then v
    else if srcW > dstW then FirrtlIrUtils.emitBits(block, v, dstW - 1, 0, loc)
    else
      val pad = FirrtlIrUtils.emitConstUInt(block, dstW - srcW, 0, loc)
      FirrtlIrUtils.emitCat(block, pad, v, loc)

/** Built-in Codec #1: Zero-Skip Delta-Cycle RLE + Priority-Arbitrated Unified Flit Stream.
  *
  *   - Skips all idle cycles (`!anyAssert && !anyCover && !anyPrint`) while incrementing a 16-bit `idle_cycles` counter
  *     (emitting an `IdleSync` heartbeat Flit on saturation `0xFFFF` for exact multi-billion-cycle timestamps).
  *   - Strict priority arbitration: `Assert/LtlAssert/Stop/Assume (2'b01)` > `Cover (2'b10)` > `Print (2'b11)` >
  *     `IdleSync (2'b00)`.
  *   - Applies SVA `disable iff` reset gating (`!reset`) across all event and print enables.
  *   - Flit layout (`flitWidth >= 32`): `[W-1 : W-2] = kind`, `[W-3 : W-18] = delta_cycles`, `[W-19 : 0] = payload`.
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
    val (modOp, body, portMap) = FameCompressionCodec.buildCodecModuleShell(circuit, modName, spec)
    val ns                     = ModuleNamespace.fromModule(modOp)
    val loc                    = FirrtlIrUtils.unknownLoc
    val clk                    = portMap("clock")
    val rst                    = portMap("reset")
    val notRst                 = FirrtlIrUtils.emitNot(body, rst, loc)
    val outValid               = portMap("telemetry_valid")
    val outReady               = portMap("telemetry_ready")
    val outFlit                = portMap("telemetry_flit")
    val payloadW               = math.max(1, spec.flitWidth - 18)

    // 1. Partition events into Assert-class (highest priority) vs Cover-class, gated by !reset (disable iff)
    val assertEvs = spec.events.filterNot(_.kind == "Cover")
    val coverEvs  = spec.events.filter(_.kind == "Cover")

    def packBits(evs: Vector[SignalExtractPass.SlotEventInput]): (Value, Value) =
      if evs.isEmpty then
        (FirrtlIrUtils.emitConstUInt(body, 1, 0, loc), FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc))
      else
        val gated = evs.map(e => FirrtlIrUtils.emitAnd(body, notRst, portMap(e.portName), loc))
        val any   = FirrtlIrUtils.emitOrAll(body, gated, loc)
        // Pack LSB = first event, MSB = last event
        val vec   = gated.tail.foldLeft(gated.head)((acc, b) => FirrtlIrUtils.emitCat(body, b, acc, loc))
        (any, FameCompressionCodec.fitWidth(body, vec, payloadW, loc))

    val (anyAssert, assertPayload) = packBits(assertEvs)
    val (anyCover, coverPayload)   = packBits(coverEvs)

    // 2. Priority-select active printf (gated by !reset) and pack (print_id, args...)
    val (anyPrint, printPayload) =
      if spec.prints.isEmpty then
        (FirrtlIrUtils.emitConstUInt(body, 1, 0, loc), FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc))
      else
        val gatedEns = spec.prints.map(p => FirrtlIrUtils.emitAnd(body, notRst, portMap(p.enPortName), loc))
        val anyP     = FirrtlIrUtils.emitOrAll(body, gatedEns, loc)
        val idW      = math.min(16, math.max(1, payloadW / 4))
        val argSpace = math.max(1, payloadW - idW)
        val payloads = spec.prints.map { p =>
          val idConst = FirrtlIrUtils.emitConstUInt(body, idW, p.printId, loc)
          val argPack =
            if p.argPortNames.isEmpty then FirrtlIrUtils.emitConstUInt(body, argSpace, 0, loc)
            else
              val rawCat = p.argPortNames.tail.foldLeft(portMap(p.argPortNames.head)) { (acc, pn) =>
                FirrtlIrUtils.emitCat(body, portMap(pn), acc, loc)
              }
              FameCompressionCodec.fitWidth(body, rawCat, argSpace, loc)
          FameCompressionCodec.fitWidth(body, FirrtlIrUtils.emitCat(body, idConst, argPack, loc), payloadW, loc)
        }
        val selPay   = gatedEns.zip(payloads).init.foldRight(payloads.last) { case ((en, pay), fallback) =>
          FirrtlIrUtils.emitMux(body, en, pay, fallback, loc)
        }
        (anyP, selPay)

    // 3. 16-bit zero-skip delta_cycles counter (reset to 0 on reset or whenever a Flit fires)
    val zero16   = FirrtlIrUtils.emitConstUInt(body, 16, 0, loc)
    val one16    = FirrtlIrUtils.emitConstUInt(body, 16, 1, loc)
    val max16    = FirrtlIrUtils.emitConstUInt(body, 16, 0xffff, loc)
    val idleCnt  =
      FirrtlIrUtils.emitRegReset(body, ns.newName("rle_idle_cycles"), 16.getUInt, clk, rst, zero16, loc = loc)
    val idleSat  = FirrtlIrUtils.emitEq(body, idleCnt, max16, loc)
    val anyEvent = FirrtlIrUtils.emitOrAll(body, Seq(anyAssert, anyCover, anyPrint), loc)
    val emitNow  = FirrtlIrUtils.emitAnd(body, notRst, FirrtlIrUtils.emitOr(body, anyEvent, idleSat, loc), loc)
    val fired    = FirrtlIrUtils.emitAnd(body, emitNow, outReady, loc)
    val incRaw   = FirrtlIrUtils.emitAdd(body, idleCnt, one16, loc)
    val inc16    = FirrtlIrUtils.emitBits(body, incRaw, 15, 0, loc)
    val nextIdle =
      FirrtlIrUtils.emitMux(body, fired, zero16, FirrtlIrUtils.emitMux(body, idleSat, max16, inc16, loc), loc)
    FirrtlIrUtils.emitConnect(body, idleCnt, nextIdle, loc)

    // 4. Priority-arbitrated packet kind + payload -> fixed-width Flit
    val kIdle   = FirrtlIrUtils.emitConstUInt(body, 2, 0, loc)
    val kAssert = FirrtlIrUtils.emitConstUInt(body, 2, 1, loc)
    val kCover  = FirrtlIrUtils.emitConstUInt(body, 2, 2, loc)
    val kPrint  = FirrtlIrUtils.emitConstUInt(body, 2, 3, loc)
    val zeroPay = FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc)

    val kind1 = FirrtlIrUtils.emitMux(body, anyPrint, kPrint, kIdle, loc)
    val kind2 = FirrtlIrUtils.emitMux(body, anyCover, kCover, kind1, loc)
    val kind  = FirrtlIrUtils.emitMux(body, anyAssert, kAssert, kind2, loc)

    val pay1 = FirrtlIrUtils.emitMux(body, anyPrint, printPayload, zeroPay, loc)
    val pay2 = FirrtlIrUtils.emitMux(body, anyCover, coverPayload, pay1, loc)
    val pay  = FirrtlIrUtils.emitMux(body, anyAssert, assertPayload, pay2, loc)

    val hdr  = FirrtlIrUtils.emitCat(body, kind, idleCnt, loc)
    val flit = FameCompressionCodec.fitWidth(body, FirrtlIrUtils.emitCat(body, hdr, pay, loc), spec.flitWidth, loc)

    FirrtlIrUtils.emitConnect(body, outValid, emitNow, loc)
    FirrtlIrUtils.emitConnect(body, outFlit, flit, loc)

/** Built-in Codec #2: Sparse-Chunk + Zero-Skip Multi-Cycle Compressor.
  *
  * Compresses wide sparse event vectors by emitting a non-zero 8-bit chunk index + active 8-bit chunk payload along
  * with the 16-bit zero-skip delta timestamp, reducing bandwidth on wide sparse `Cover` / `Assert` arrays while sharing
  * the exact same `firrtl.instance_choice` interface as [[ZeroSkipRleCodec]].
  */
object SparseChunkCodec extends FameCompressionCodec:
  val caseName: String = "SparseChunk"

  def emitCodecModule(
    circuit: Operation,
    modName: String,
    spec:    TelemetryCodecSpec
  )(
    using Arena,
    Context
  ): Unit =
    val (modOp, body, portMap) = FameCompressionCodec.buildCodecModuleShell(circuit, modName, spec)
    val ns                     = ModuleNamespace.fromModule(modOp)
    val loc                    = FirrtlIrUtils.unknownLoc
    val clk                    = portMap("clock")
    val rst                    = portMap("reset")
    val notRst                 = FirrtlIrUtils.emitNot(body, rst, loc)
    val outValid               = portMap("telemetry_valid")
    val outReady               = portMap("telemetry_ready")
    val outFlit                = portMap("telemetry_flit")
    val payloadW               = math.max(1, spec.flitWidth - 18)

    // Group events into 8-bit chunks and priority-encode the lowest active non-zero chunk: (chunkIdx[7:0], chunkData[7:0])
    val gatedEvs  = spec.events.map(e => FirrtlIrUtils.emitAnd(body, notRst, portMap(e.portName), loc))
    val anyEv     =
      if gatedEvs.isEmpty then FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
      else FirrtlIrUtils.emitOrAll(body, gatedEvs, loc)
    val evPayload =
      if gatedEvs.isEmpty then FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc)
      else
        val chunks = gatedEvs.grouped(8).zipWithIndex.toVector.map { case (bits, cIdx) =>
          val chunkAny = FirrtlIrUtils.emitOrAll(body, bits, loc)
          val rawVec   = bits.tail.foldLeft(bits.head)((acc, b) => FirrtlIrUtils.emitCat(body, b, acc, loc))
          val chunk8   = FameCompressionCodec.fitWidth(body, rawVec, 8, loc)
          val idx8     = FirrtlIrUtils.emitConstUInt(body, 8, cIdx, loc)
          val packed   =
            FameCompressionCodec.fitWidth(body, FirrtlIrUtils.emitCat(body, idx8, chunk8, loc), payloadW, loc)
          (chunkAny, packed)
        }
        chunks.init.foldRight(chunks.last._2) { case ((en, pk), fb) => FirrtlIrUtils.emitMux(body, en, pk, fb, loc) }

    val gatedPrs  = spec.prints.map(p => FirrtlIrUtils.emitAnd(body, notRst, portMap(p.enPortName), loc))
    val anyPr     =
      if gatedPrs.isEmpty then FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
      else FirrtlIrUtils.emitOrAll(body, gatedPrs, loc)
    val prPayload =
      if spec.prints.isEmpty then FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc)
      else
        val idW  = math.min(16, math.max(1, payloadW / 4))
        val argW = math.max(1, payloadW - idW)
        val pays = spec.prints.map { p =>
          val idC  = FirrtlIrUtils.emitConstUInt(body, idW, p.printId, loc)
          val argV =
            if p.argPortNames.isEmpty then FirrtlIrUtils.emitConstUInt(body, argW, 0, loc)
            else
              val c = p.argPortNames.tail.foldLeft(portMap(p.argPortNames.head))((a, n) =>
                FirrtlIrUtils.emitCat(body, portMap(n), a, loc)
              )
              FameCompressionCodec.fitWidth(body, c, argW, loc)
          FameCompressionCodec.fitWidth(body, FirrtlIrUtils.emitCat(body, idC, argV, loc), payloadW, loc)
        }
        gatedPrs.zip(pays).init.foldRight(pays.last) { case ((en, pay), fb) =>
          FirrtlIrUtils.emitMux(body, en, pay, fb, loc)
        }

    val zero16   = FirrtlIrUtils.emitConstUInt(body, 16, 0, loc)
    val one16    = FirrtlIrUtils.emitConstUInt(body, 16, 1, loc)
    val max16    = FirrtlIrUtils.emitConstUInt(body, 16, 0xffff, loc)
    val idleCnt  =
      FirrtlIrUtils.emitRegReset(body, ns.newName("sparse_idle_cycles"), 16.getUInt, clk, rst, zero16, loc = loc)
    val idleSat  = FirrtlIrUtils.emitEq(body, idleCnt, max16, loc)
    val emitNow  =
      FirrtlIrUtils.emitAnd(body, notRst, FirrtlIrUtils.emitOrAll(body, Seq(anyEv, anyPr, idleSat), loc), loc)
    val fired    = FirrtlIrUtils.emitAnd(body, emitNow, outReady, loc)
    val inc16    = FirrtlIrUtils.emitBits(body, FirrtlIrUtils.emitAdd(body, idleCnt, one16, loc), 15, 0, loc)
    val nextIdle =
      FirrtlIrUtils.emitMux(body, fired, zero16, FirrtlIrUtils.emitMux(body, idleSat, max16, inc16, loc), loc)
    FirrtlIrUtils.emitConnect(body, idleCnt, nextIdle, loc)

    val kind = FirrtlIrUtils.emitMux(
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
    val pay  = FirrtlIrUtils.emitMux(
      body,
      anyEv,
      evPayload,
      FirrtlIrUtils.emitMux(body, anyPr, prPayload, FirrtlIrUtils.emitConstUInt(body, payloadW, 0, loc), loc),
      loc
    )
    val flit = FameCompressionCodec.fitWidth(
      body,
      FirrtlIrUtils.emitCat(body, FirrtlIrUtils.emitCat(body, kind, idleCnt, loc), pay, loc),
      spec.flitWidth,
      loc
    )

    FirrtlIrUtils.emitConnect(body, outValid, emitNow, loc)
    FirrtlIrUtils.emitConnect(body, outFlit, flit, loc)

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

      val fixedSet   =
        Set("clock", "reset", "telemetry", "telemetry_valid", "telemetry_ready", "telemetry_flit", "telemetry_token")
      val inputPorts = slotPorts.filterNot(p => fixedSet.contains(p.name)).map(p => (p.name, p.tpe))
      val spec       =
        TelemetryCodecSpec(manifest.clockDomain, manifest.flitWidth, manifest.events, manifest.prints, inputPorts)

      // 1. Emit one concrete hardware codec module per registered FameCompressionCodec
      val caseTargets = codecs.map { codec =>
        val modName = s"${FirrtlIrUtils.moduleName(slotMod)}_${codec.caseName}"
        codec.emitCodecModule(circuit, modName, spec)
        (codec.caseName, modName)
      }
      val defModName  = s"${FirrtlIrUtils.moduleName(slotMod)}_${defCodec.caseName}"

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
      val allCodecPorts = Seq(
        ("clock", resolvedPorts("clock").getType, FirrtlDirection.In),
        ("reset", resolvedPorts("reset").getType, FirrtlDirection.In),
        ("telemetry_valid", resolvedPorts("telemetry_valid").getType, FirrtlDirection.Out),
        ("telemetry_ready", resolvedPorts("telemetry_ready").getType, FirrtlDirection.In),
        ("telemetry_flit", resolvedPorts("telemetry_flit").getType, FirrtlDirection.Out),
        ("telemetry_token", resolvedPorts("telemetry_token").getType, FirrtlDirection.In)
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
        val slotArg = resolvedPorts(pName)
        val instRes = choiceInst.getResult(idx.toLong)
        if dir == FirrtlDirection.In then FirrtlIrUtils.emitConnect(slotBody, instRes, slotArg, loc)
        else FirrtlIrUtils.emitConnect(slotBody, slotArg, instRes, loc)

      slotRecords += FameTelemetrySlotRecord(
        slotName = slotName,
        clockDomain = manifest.clockDomain,
        flitWidth = manifest.flitWidth,
        codecOption = s"${FameCompressionCodec.OptionName}:${defCodec.caseName}",
        eventCount = manifest.events.size,
        printCount = manifest.prints.size
      )

    // 4. Persist Telemetry Slot specs into FAME OM
    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(telemetrySlots = (snap.telemetrySlots ++ slotRecords.toVector).distinctBy(_.slotName))
    }
end TelemetryEncoderPass
