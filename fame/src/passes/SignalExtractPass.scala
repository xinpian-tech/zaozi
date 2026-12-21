// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.{
  FirrtlIrUtils,
  InstanceGraph,
  ModuleNamespace,
  ProbeSource,
  ProbeWiringHelper,
  ZaoziFirrtlPass
}
import me.jiuyang.zaozi.fame.om.{FameEventRecord, FameOm, FamePrintRecord}

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleFieldApi,
  FirrtlConvention,
  FirrtlDirection,
  FirrtlNameKind,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, ModuleApi, given}
import org.llvm.mlir.MlirValue
import org.llvm.mlir.scalalib.capi.ir.{Context, Operation, Type, Value, given}
import upickle.default.{read, write, ReadWriter}

import java.lang.foreign.Arena

/** Unified Signal Extraction Pass (`--fame-signal-extract`).
  *
  * Replaces legacy FireSim `AssertionSynthesis`, `PrintSynthesis`, `AutoCounter`, `TriggerWiring`, and
  * `GlobalResetCondition`:
  *   1. Scans the DUT subtree (including inside `firrtl.layerblock`s, without stripping Layers) for `firrtl.assert`,
  *      non-zero `firrtl.stop`, and `firrtl.printf`.
  *   2. Extracts ONLY minimal raw hardware signals (`en`, `pred`, `args`) out of DUT via layer-colored FIRRTL Probes
  *      (`ProbeWiringHelper`), removing simulation-only `assert`/`stop`/`printf` from DUT. Zero strings ever enter RTL.
  *   3. Collects all `FameLtlMonitor_<clk>` outputs produced by [[LtlSynthesisPass]] in `Top`.
  *   4. Connects every clock domain's resolved raw signals into that clock domain's external sibling
  *      `FameTelemetrySlot_<clk>` (either pre-placed by Syntheke with fixed `Token + ReadyValid + Flit<W>` boundary, or
  *      auto-created for standalone circuits), tagging the slot's input manifest (`fame.slot_inputs_json`) for
  *      [[TelemetryEncoderPass]].
  *   5. Records all original semantics (`@FameEvent`, `@FamePrint`) in FAME OM for Host driver reconstruction.
  */
final class SignalExtractPass(
  defaultFlitWidth: Int = 64,
  dutModuleName:    Option[String] = None)
    extends ZaoziFirrtlPass:
  val passName:        String = "FameSignalExtract"
  val passArgument:    String = "fame-signal-extract"
  val passDescription: String =
    "Extract assert/stop/print/LTL raw signals outside DUT via FIRRTL Probes into per-clock Telemetry Slots and FAME OM"

  import SignalExtractPass.*

  private sealed trait ExtractTag
  private final case class AssertPredTag(uid: Int, kind: String, label: String, message: String)   extends ExtractTag
  private final case class AssertEnTag(uid: Int)                                                   extends ExtractTag
  private final case class CoverPredTag(uid: Int, label: String, message: String)                  extends ExtractTag
  private final case class CoverEnTag(uid: Int)                                                    extends ExtractTag
  private final case class StopEnTag(uid: Int, label: String, message: String)                     extends ExtractTag
  private final case class PrintEnTag(uid: Int, name: String, fmt: String, argWidths: Vector[Int]) extends ExtractTag
  private final case class PrintArgTag(uid: Int, argIdx: Int)                                      extends ExtractTag

  private def readStrAttr(
    op:      Operation,
    name:    String,
    default: String = ""
  )(
    using Arena
  ): String =
    val a = op.getInherentAttributeByName(name)
    if !a.isNull && a.isString && a.stringAttrGetValue.nonEmpty then a.stringAttrGetValue else default

  private def isConstZero(
    v: Value
  )(
    using Arena
  ): Boolean =
    if v.isOpResult && v.opResultGetOwner.getName.str == "firrtl.constant" then
      FirrtlIrUtils.readIntegerAttr(v.opResultGetOwner.getInherentAttributeByName("value")).contains(0L)
    else false

  /** Ensures DUT sits under an enclosing `Top` wrapper when running standalone on a single-module DUT. */
  private def ensureEnclosingTop(
    circuit: Operation,
    dutName: String
  )(
    using Arena,
    Context
  ): (Operation, String) =
    FirrtlIrUtils.ensureEnclosingTop(
      circuit,
      dutName,
      onWrapped = (topN, innerDut) => FameOm.updateCircuit(circuit)(_.copy(topName = topN, dutName = innerDut))
    )

  /** Locates an existing Syntheke-placed Telemetry Slot for `clockDomain`, or creates a standalone sibling slot + Top
    * boundary ports (`telemetry_<clk>_{valid,ready,flit,token}`) if none was pre-placed.
    */
  private def findOrCreateTelemetrySlot(
    circuit:     Operation,
    topOp:       Operation,
    clockDomain: String,
    topClkVal:   Value,
    topRstVal:   Option[Value]
  )(
    using Arena,
    Context
  ): (Operation, Operation, Int) =
    val topBody = FirrtlIrUtils.moduleBody(topOp)
    val graph   = InstanceGraph.build(circuit)

    // 1. Check for a Syntheke-placed slot module tagged with `fame.telemetry_slot` + matching `fame.clock_domain`
    //    (skip `firrtl.instance_choice` ops which do not carry a single `moduleName` attribute)
    val existingSlotInst = graph.instancesIn(topOp).find { instOp =>
      instOp.getName.str == "firrtl.instance" && {
        val cMod = instOp.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
        graph.moduleByName.get(cMod).exists { modOp =>
          val slotA = modOp.getDiscardableAttributeByName(FameOm.AttrTelemetrySlot)
          val clkA  = modOp.getDiscardableAttributeByName(FameOm.AttrClockDomain)
          !slotA.isNull && !clkA.isNull && clkA.isString && clkA.stringAttrGetValue == clockDomain
        }
      }
    }

    existingSlotInst match
      case Some(instOp) =>
        val cMod   = instOp.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
        val slotOp = graph.moduleByName(cMod)
        val fw     = FirrtlIrUtils
          .readIntegerAttr(slotOp.getDiscardableAttributeByName(FameOm.AttrFlitWidth))
          .map(_.toInt)
          .getOrElse(defaultFlitWidth)
        // Rewire pre-placed Syntheke slot's `reset` input to `topRstVal` (`fame_monitor_init_reset` -> `hostReset`)
        // so codec AsyncReset registers initialize cleanly on `hostReset` without depending on or being asynchronously
        // wiped by target `reset`!
        val loc    = FirrtlIrUtils.unknownLoc
        FirrtlIrUtils.readInstancePorts(instOp).find(_.name == "reset").foreach { rstPort =>
          val instRstVal = instOp.getResult(rstPort.index.toLong)
          val instRstPtr = MlirValue.ptr(instRstVal.segment).address
          val oldDrives  = mutable.ArrayBuffer.empty[Operation]
          FirrtlIrUtils.walkPreOrder(topOp).foreach { op =>
            val n = op.getName.str
            if (n == "firrtl.connect" || n == "firrtl.matchingconnect") && op.getNumOperands >= 2 &&
              MlirValue.ptr(op.getOperand(0).segment).address == instRstPtr
            then oldDrives += op
          }
          for op <- oldDrives do
            op.removeFromParent()
            op.destroy()
          val rawRst     = topRstVal.getOrElse(FirrtlIrUtils.emitConstUInt(topBody, 1, 0, loc))
          val rstDrive   =
            if rstPort.tpe.isAsyncReset then FirrtlIrUtils.emitAsAsyncReset(topBody, rawRst, loc)
            else rawRst
          FirrtlIrUtils.emitConnect(topBody, instRstVal, rstDrive, loc)
        }
        (slotOp, instOp, fw)

      case None =>
        // Standalone circuit without Syntheke wrapper: create sibling `FameTelemetrySlot_<clk>` + expose Token/RV/Flit ports on Top
        val loc       = FirrtlIrUtils.unknownLoc
        val clkType   = summon[FirrtlTypeApi].getClock
        val u1Type    = 1.getUInt
        val flitType  = defaultFlitWidth.getUInt
        val bfApi     = summon[FirrtlBundleFieldApi]
        val slotMName = FirrtlIrUtils.uniqueCircuitSymbol(circuit, s"FameTelemetrySlot_$clockDomain")
        val topNs     = ModuleNamespace.fromModule(topOp)

        val slotFields = Seq(
          (bfApi.createFirrtlBundleField("clock", isFlip = true, clkType), loc),
          (bfApi.createFirrtlBundleField("reset", isFlip = true, u1Type), loc),
          (bfApi.createFirrtlBundleField("telemetry_valid", isFlip = false, u1Type), loc),
          (bfApi.createFirrtlBundleField("telemetry_ready", isFlip = true, u1Type), loc),
          (bfApi.createFirrtlBundleField("telemetry_flit", isFlip = false, flitType), loc),
          (bfApi.createFirrtlBundleField("telemetry_token", isFlip = true, u1Type), loc)
        )
        val slotMod    = summon[ModuleApi].op(
          name = slotMName,
          location = loc,
          firrtlConvention = FirrtlConvention.Scalarized,
          interface = slotFields,
          layers = Seq.empty
        )
        slotMod.operation.setDiscardableAttributeByName(
          FameOm.AttrTelemetrySlot,
          s"telemetry_$clockDomain".stringAttrGet
        )
        slotMod.operation.setDiscardableAttributeByName(FameOm.AttrClockDomain, clockDomain.stringAttrGet)
        slotMod.operation.setDiscardableAttributeByName(
          FameOm.AttrFlitWidth,
          defaultFlitWidth.toLong.integerAttrGet(32.integerTypeGet)
        )
        // Drive default idle outputs until TelemetryEncoderPass populates the module body
        val sBody      = slotMod.block
        FirrtlIrUtils.emitConnect(sBody, sBody.getArgument(2), FirrtlIrUtils.emitConstUInt(sBody, 1, 0, loc), loc)
        FirrtlIrUtils.emitConnect(
          sBody,
          sBody.getArgument(4),
          FirrtlIrUtils.emitConstUInt(sBody, defaultFlitWidth, 0, loc),
          loc
        )
        circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(slotMod.operation)

        // Instantiate slot in Top and expose Top-level telemetry Token+ReadyValid+Flit ports
        val slotInst = summon[InstanceApi].op(
          moduleName = slotMName,
          instanceName = topNs.newName(s"telemetry_slot_$clockDomain"),
          nameKind = FirrtlNameKind.Interesting,
          location = loc,
          interface = slotFields.map(_._1),
          layers = Seq.empty
        )
        topBody.appendOwnedOperation(slotInst.operation)

        val pValid = FirrtlIrUtils.appendPortToModule(
          topOp,
          topNs.newName(s"telemetry_${clockDomain}_valid"),
          u1Type,
          FirrtlDirection.Out,
          loc
        )
        val pReady = FirrtlIrUtils.appendPortToModule(
          topOp,
          topNs.newName(s"telemetry_${clockDomain}_ready"),
          u1Type,
          FirrtlDirection.In,
          loc
        )
        val pFlit  = FirrtlIrUtils.appendPortToModule(
          topOp,
          topNs.newName(s"telemetry_${clockDomain}_flit"),
          flitType,
          FirrtlDirection.Out,
          loc
        )
        val pToken = FirrtlIrUtils.appendPortToModule(
          topOp,
          topNs.newName(s"telemetry_${clockDomain}_token"),
          u1Type,
          FirrtlDirection.In,
          loc
        )

        FirrtlIrUtils.emitConnect(topBody, slotInst.operation.getResult(0), topClkVal, loc)
        val rstV = topRstVal.getOrElse(FirrtlIrUtils.emitConstUInt(topBody, 1, 0, loc))
        FirrtlIrUtils.emitConnect(topBody, slotInst.operation.getResult(1), rstV, loc)
        FirrtlIrUtils.emitConnect(topBody, pValid, slotInst.operation.getResult(2), loc)
        FirrtlIrUtils.emitConnect(topBody, slotInst.operation.getResult(3), pReady, loc)
        FirrtlIrUtils.emitConnect(topBody, pFlit, slotInst.operation.getResult(4), loc)
        FirrtlIrUtils.emitConnect(topBody, slotInst.operation.getResult(5), pToken, loc)

        (slotMod.operation, slotInst.operation, defaultFlitWidth)

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val initGraph = InstanceGraph.build(circuit)
    val omSnap    = FameOm.readFromCircuit(circuit)
    val initDut   = dutModuleName
      .orElse(Option.when(omSnap.dutName.nonEmpty)(omSnap.dutName))
      .getOrElse(initGraph.topName)

    // Check if there is anything to extract (assert/assume/cover/stop/printf in DUT or LTL monitor outputs in Top)
    val hasDutObs = initGraph.subtreePostorderModules(initDut).exists { m =>
      FirrtlIrUtils.walkPreOrder(m).exists { op =>
        op.getName.str match
          case "firrtl.assert" | "firrtl.assume" | "firrtl.cover" | "firrtl.stop" | "firrtl.printf" => true
          case _                                                                                    => false
      }
    }
    val hasLtlObs = initGraph.instancesIn(initGraph.moduleByName(initGraph.topName)).exists { inst =>
      !inst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).isNull
    }
    if !hasDutObs && !hasLtlObs then return

    // Read-only preflight (ZERO IR mutation!):
    //   1) Reject mixed-ownership modules instantiated both inside `initDut` and outside `initDut` when they contain
    //   1) Reject any module instantiated both inside and outside the DUT subtree that contains
    //      simulation ops (`assert`/`assume`/`cover`/`stop`/`printf`) that would be erased from the shared definition.
    //   2) Verify every active simulation op's clock traces strictly through ALL enclosing instances to a Top input
    //      clock port (rejecting local AND parent-level derived `asClock`/conditional clocks BEFORE `ensureEnclosingTop`).
    //   3) Reject shared pre-placed telemetry slot modules instantiated more than once in the circuit!
    val outsideDutMods  = initGraph.modulesInstantiatedOutside(initDut)
    val concreteByMod   = initGraph.concreteInstancesUnder(initDut).groupBy(_._2)
    val taggedSlotInsts = mutable.HashMap.empty[String, Int]
    for m <- FirrtlIrUtils.firrtlModules(circuit) do
      for instOp <- initGraph.instancesIn(m) do
        for target <- FirrtlIrUtils.instanceTargetModules(instOp).distinct do
          initGraph.moduleByName.get(target).foreach { tm =>
            if !tm.getDiscardableAttributeByName(FameOm.AttrTelemetrySlot).isNull then
              taggedSlotInsts(target) = taggedSlotInsts.getOrElse(target, 0) + 1
          }
    for (slotModName, instCnt) <- taggedSlotInsts if instCnt > 1 do
      throw new IllegalStateException(
        s"SignalExtractPass: pre-placed telemetry slot module '$slotModName' is instantiated $instCnt times; " +
          s"each telemetry slot instance must have a dedicated module definition so port appending stays type-consistent"
      )

    for m <- initGraph.subtreePostorderModules(initDut) do
      val mName  = FirrtlIrUtils.moduleName(m)
      val simOps = FirrtlIrUtils.walkPreOrder(m).filter { op =>
        op.getName.str match
          case "firrtl.assert" | "firrtl.assume" | "firrtl.cover" | "firrtl.stop" | "firrtl.printf" => true
          case _                                                                                    => false
      }
      if outsideDutMods.contains(mName) && simOps.nonEmpty then
        throw new IllegalStateException(
          s"SignalExtractPass ($mName): module '$mName' is instantiated both inside DUT subtree '$initDut' and outside it; " +
            s"erasing simulation ops from a shared module definition would drop outside-DUT checks"
        )
      for op <- simOps do
        val nm       = op.getName.str
        val isActive = nm match
          case "firrtl.assert" | "firrtl.assume" | "firrtl.cover" =>
            op.getNumOperands >= 3 && !isConstZero(op.getOperand(2))
          case "firrtl.stop"                                      =>
            val exitCode = FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("exitCode")).getOrElse(1L)
            op.getNumOperands >= 2 && exitCode != 0L && !isConstZero(op.getOperand(1))
          case "firrtl.printf"                                    =>
            op.getNumOperands >= 2 && !isConstZero(op.getOperand(1))
          case _                                                  => false
        if isActive then
          val clkVal   = op.getOperand(0)
          val localClk = FirrtlIrUtils
            .traceLocalClockPortNameStrict(m, clkVal)
            .getOrElse(
              throw new IllegalStateException(
                s"SignalExtractPass ($mName): untraceable or derived clock on '$nm' (must trace directly to an input clock port)"
              )
            )
          for (pathSteps, _, rootResolver) <- concreteByMod.getOrElse(mName, Vector.empty) do
            if rootResolver(localClk).isEmpty then
              throw new IllegalStateException(
                s"SignalExtractPass ($mName at '${FirrtlIrUtils.formatInstancePath(initGraph.topName, pathSteps)}'): " +
                  s"clock port '$localClk' on '$nm' has a derived, gated, or conditional driver in an enclosing parent module"
              )

    val (topOp, dutRoot) = ensureEnclosingTop(circuit, initDut)
    val graph            = InstanceGraph.build(circuit)
    val dutMods          = graph.subtreePostorderModules(dutRoot)

    // 1. Collect raw probe sources from assert, assume, cover, stop, printf inside DUT (without modifying Layers)
    val probeSources = mutable.ArrayBuffer.empty[ProbeSource[ExtractTag]]
    val opsToDelete  = mutable.ArrayBuffer.empty[Operation]
    var nextUid      = 0

    for modOp <- dutMods do
      val mName  = FirrtlIrUtils.moduleName(modOp)
      val modNs  = ModuleNamespace.fromModule(modOp)
      val mLoc   = FirrtlIrUtils.unknownLoc
      val assrts = mutable.ArrayBuffer.empty[(Operation, String)]
      val covers = mutable.ArrayBuffer.empty[Operation]
      val stops  = mutable.ArrayBuffer.empty[Operation]
      val prints = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.assert" => assrts += ((op, "Assert"))
          case "firrtl.assume" => assrts += ((op, "Assume"))
          case "firrtl.cover"  => covers += op
          case "firrtl.stop"   => stops += op
          case "firrtl.printf" => prints += op
          case _               => ()
      }

      for (aOp, kind) <- assrts if aOp.getNumOperands >= 3 do
        val clkVal  = aOp.getOperand(0)
        val predVal = aOp.getOperand(1)
        val enVal   = aOp.getOperand(2)
        if !isConstZero(enVal) then
          val uid                      = nextUid
          nextUid += 1
          val lPath                    = FirrtlIrUtils.enclosingLayerPath(aOp)
          val clkName                  = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val defaultLbl               = if kind == "Assume" then s"assume_$uid" else s"assert_$uid"
          val label                    = readStrAttr(aOp, "name", defaultLbl)
          val msg                      = readStrAttr(aOp, "message", s"$kind '$label' failed")
          val (liftedPred, predDefBlk) = FirrtlIrUtils.hoistOutOfWhen(aOp, predVal, modNs, s"_fame_a_${uid}_pred", mLoc)
          val (liftedEn, enDefBlk)     = FirrtlIrUtils.hoistOutOfWhen(aOp, enVal, modNs, s"_fame_a_${uid}_en", mLoc)
          probeSources += ProbeSource(
            mName,
            liftedPred,
            predDefBlk,
            lPath,
            clkName,
            s"a_${uid}_pred",
            AssertPredTag(uid, kind, label, msg)
          )
          probeSources += ProbeSource(mName, liftedEn, enDefBlk, lPath, clkName, s"a_${uid}_en", AssertEnTag(uid))
        opsToDelete += aOp

      for cOp <- covers if cOp.getNumOperands >= 3 do
        val clkVal  = cOp.getOperand(0)
        val predVal = cOp.getOperand(1)
        val enVal   = cOp.getOperand(2)
        if !isConstZero(enVal) then
          val uid                      = nextUid
          nextUid += 1
          val lPath                    = FirrtlIrUtils.enclosingLayerPath(cOp)
          val clkName                  = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val label                    = readStrAttr(cOp, "name", s"cover_$uid")
          val msg                      = readStrAttr(cOp, "message", s"Cover '$label' hit")
          val (liftedPred, predDefBlk) = FirrtlIrUtils.hoistOutOfWhen(cOp, predVal, modNs, s"_fame_c_${uid}_pred", mLoc)
          val (liftedEn, enDefBlk)     = FirrtlIrUtils.hoistOutOfWhen(cOp, enVal, modNs, s"_fame_c_${uid}_en", mLoc)
          probeSources += ProbeSource(
            mName,
            liftedPred,
            predDefBlk,
            lPath,
            clkName,
            s"c_${uid}_pred",
            CoverPredTag(uid, label, msg)
          )
          probeSources += ProbeSource(mName, liftedEn, enDefBlk, lPath, clkName, s"c_${uid}_en", CoverEnTag(uid))
        opsToDelete += cOp

      for sOp <- stops if sOp.getNumOperands >= 2 do
        val exitCode = FirrtlIrUtils.readIntegerAttr(sOp.getInherentAttributeByName("exitCode")).getOrElse(1L)
        val clkVal   = sOp.getOperand(0)
        val enVal    = sOp.getOperand(1)
        if exitCode != 0L && !isConstZero(enVal) then
          val uid                  = nextUid
          nextUid += 1
          val lPath                = FirrtlIrUtils.enclosingLayerPath(sOp)
          val clkName              = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val label                = readStrAttr(sOp, "name", s"stop_$uid")
          val msg                  = s"Stop(exit=$exitCode) '$label'"
          val (liftedEn, enDefBlk) = FirrtlIrUtils.hoistOutOfWhen(sOp, enVal, modNs, s"_fame_s_${uid}_en", mLoc)
          probeSources += ProbeSource(
            mName,
            liftedEn,
            enDefBlk,
            lPath,
            clkName,
            s"s_${uid}_en",
            StopEnTag(uid, label, msg)
          )
        opsToDelete += sOp

      for pOp <- prints if pOp.getNumOperands >= 2 do
        val clkVal = pOp.getOperand(0)
        val enVal  = pOp.getOperand(1)
        if !isConstZero(enVal) then
          val uid                  = nextUid
          nextUid += 1
          val lPath                = FirrtlIrUtils.enclosingLayerPath(pOp)
          val clkName              = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val name                 = readStrAttr(pOp, "name", s"print_$uid")
          val fmt                  = readStrAttr(pOp, "formatString", "")
          val numArgs              = pOp.getNumOperands.toInt - 2
          val argWidths            =
            Vector.tabulate(numArgs)(i => math.max(1, pOp.getOperand((2 + i).toLong).getType.getBitWidth(true).toInt))
          val (liftedEn, enDefBlk) = FirrtlIrUtils.hoistOutOfWhen(pOp, enVal, modNs, s"_fame_p_${uid}_en", mLoc)
          probeSources += ProbeSource(
            mName,
            liftedEn,
            enDefBlk,
            lPath,
            clkName,
            s"p_${uid}_en",
            PrintEnTag(uid, name, fmt, argWidths)
          )
          for i <- 0 until numArgs do
            val (liftedArg, argDefBlk) =
              FirrtlIrUtils.hoistOutOfWhen(pOp, pOp.getOperand((2 + i).toLong), modNs, s"_fame_p_${uid}_arg$i", mLoc)
            probeSources += ProbeSource(
              mName,
              liftedArg,
              argDefBlk,
              lPath,
              clkName,
              s"p_${uid}_arg$i",
              PrintArgTag(uid, i)
            )
        opsToDelete += pOp

    // 2. Expose all raw DUT signals via FIRRTL Probes up to Top and resolve them in Top
    val resolved = ProbeWiringHelper.exposeAndResolveInTop(circuit, probeSources.toSeq, "_fame_sig_p_")

    for op <- opsToDelete do
      op.removeFromParent()
      op.destroy()

    // 3. Assemble per-clock-domain event signals (Assert / LtlAssert / Stop / Cover / Assume) and print signals in Top
    val topBody  = FirrtlIrUtils.moduleBody(topOp)
    val topPorts = FirrtlIrUtils.readPorts(topOp)
    val topPMap  = topPorts.map(p => p.name -> topBody.getArgument(p.index.toLong)).toMap
    val loc      = FirrtlIrUtils.unknownLoc

    val existingOm  = FameOm.readFromCircuit(circuit)
    var nextEventId = existingOm.events.size
    var nextPrintId = existingOm.prints.size
    val newEvents   = mutable.ArrayBuffer.empty[FameEventRecord]
    val newPrints   = mutable.ArrayBuffer.empty[FamePrintRecord]

    // Per clock domain: list of (SlotEventInput, Value) and (SlotPrintInput, enVal, argVals)
    val eventsByClk = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[(SlotEventInput, Value)]]
    val printsByClk = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[(SlotPrintInput, Value, Vector[Value])]]

    // 3a. Harvest LTL Monitor outputs already sitting in Top (preserving negedge capture if needed).
    //     Allocate or reuse the provenance-marked `fame.monitor_init_reset_port` so Telemetry Slot & negedge-capture
    //     registers are ALWAYS initialized asynchronously by `hostReset` (NEVER heuristically hijacking an unrelated
    //     user port whose name contains "reset", and NEVER tying resetless tops to constant 0!).
    val topNs                            = ModuleNamespace.fromModule(topOp)
    val existingInitAttr                 = circuit.getDiscardableAttributeByName(LtlSynthesisPass.AttrMonitorInitResetPort)
    val (initRstPortName, topInitRstVal) =
      if !existingInitAttr.isNull && existingInitAttr.isString && topPMap.contains(
          existingInitAttr.stringAttrGetValue
        )
      then
        val pn = existingInitAttr.stringAttrGetValue
        (pn, topPMap(pn))
      else
        val pn = topNs.newName(LtlSynthesisPass.PortMonitorInitReset)
        val pv = FirrtlIrUtils.appendPortToModule(topOp, pn, 1.getUInt, FirrtlDirection.In, loc)
        circuit.setDiscardableAttributeByName(LtlSynthesisPass.AttrMonitorInitResetPort, pn.stringAttrGet)
        (pn, pv)
    val monitorInitARst                  = FirrtlIrUtils.emitAsAsyncReset(topBody, topInitRstVal, loc)
    for instOp <- InstanceGraph.build(circuit).instancesIn(topOp) do
      val descAttr = instOp.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !descAttr.isNull && descAttr.isString then
        val descs  = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](descAttr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(instOp).map(p => p.name -> p.index).toMap
        for d <- descs do
          iPorts.get(d.portName).foreach { pIdx =>
            val rawSig = instOp.getResult(pIdx.toLong)
            val sigVal =
              if d.edge == "negedge" then
                // Latch negedge monitor pulse on the falling edge so a posedge Telemetry Slot never misses it
                val clkV  = topPMap.getOrElse(
                  d.clockDomain,
                  topPorts.find(_.tpe.isClock).map(p => topBody.getArgument(p.index.toLong)).get
                )
                val zero1 = FirrtlIrUtils.emitConstUInt(topBody, 1, 0, loc)
                val capR  = FirrtlIrUtils.emitRegReset(
                  topBody,
                  topNs.newName(s"ltl_negedge_cap_${d.eventId}"),
                  1.getUInt,
                  clkV,
                  monitorInitARst,
                  zero1,
                  org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlEventControl.AtNegEdge,
                  loc,
                  resetType = org.llvm.circt.scalalib.dialect.firrtl.operation.RegResetType.AsyncReset
                )
                FirrtlIrUtils.emitConnect(topBody, capR, rawSig, loc)
                capR
              else rawSig
            eventsByClk.getOrElseUpdate(d.clockDomain, mutable.ArrayBuffer.empty) +=
              ((SlotEventInput(d.eventId, d.kind, s"ev_${d.eventId}"), sigVal))
          }

    // 3b. Reconstruct resolved DUT assert / assume / cover / stop / print signals grouped by structural (instancePathSteps, uid)
    val byInstUid = resolved.groupBy { r =>
      val uid = r.tag match
        case AssertPredTag(u, _, _, _) => u
        case AssertEnTag(u)            => u
        case CoverPredTag(u, _, _)     => u
        case CoverEnTag(u)             => u
        case StopEnTag(u, _, _)        => u
        case PrintEnTag(u, _, _, _)    => u
        case PrintArgTag(u, _)         => u
      (r.instancePathSteps, uid)
    }

    for ((instPathSteps, _), grp) <- byInstUid.toVector.sortBy { case ((steps, uid), _) =>
                                       (FirrtlIrUtils.formatInstancePath(graph.topName, steps), uid)
                                     }
    do
      val instPath = grp.head.instancePath
      val rootClk  = grp.head.rootClockPort
      val srcMod   = grp.head.sourceModule
      grp.collectFirst { case r if r.tag.isInstanceOf[AssertPredTag] => r }.foreach { predR =>
        val pt   = predR.tag.asInstanceOf[AssertPredTag]
        val enR  = grp.find(_.tag.isInstanceOf[AssertEnTag]).get
        val fail = FirrtlIrUtils.emitAnd(
          topBody,
          enR.resolvedValue,
          FirrtlIrUtils.emitNot(topBody, predR.resolvedValue, loc),
          loc
        )
        val eid  = nextEventId
        nextEventId += 1
        newEvents += FameEventRecord(eid, pt.kind, srcMod, instPath, pt.label, pt.message, rootClk)
        eventsByClk
          .getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ((SlotEventInput(eid, pt.kind, s"ev_$eid"), fail))
      }

      grp.collectFirst { case r if r.tag.isInstanceOf[CoverPredTag] => r }.foreach { predR =>
        val ct  = predR.tag.asInstanceOf[CoverPredTag]
        val enR = grp.find(_.tag.isInstanceOf[CoverEnTag]).get
        val hit = FirrtlIrUtils.emitAnd(topBody, enR.resolvedValue, predR.resolvedValue, loc)
        val eid = nextEventId
        nextEventId += 1
        newEvents += FameEventRecord(eid, "Cover", srcMod, instPath, ct.label, ct.message, rootClk)
        eventsByClk
          .getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ((SlotEventInput(eid, "Cover", s"ev_$eid"), hit))
      }

      grp.collectFirst { case r if r.tag.isInstanceOf[StopEnTag] => r }.foreach { stopR =>
        val st  = stopR.tag.asInstanceOf[StopEnTag]
        val eid = nextEventId
        nextEventId += 1
        newEvents += FameEventRecord(eid, "Stop", srcMod, instPath, st.label, st.message, rootClk)
        eventsByClk.getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ((
          SlotEventInput(eid, "Stop", s"ev_$eid"),
          stopR.resolvedValue
        ))
      }

      grp.collectFirst { case r if r.tag.isInstanceOf[PrintEnTag] => r }.foreach { penR =>
        val pt      = penR.tag.asInstanceOf[PrintEnTag]
        val argVals = grp.collect {
          case r if r.tag.isInstanceOf[PrintArgTag] => (r.tag.asInstanceOf[PrintArgTag].argIdx, r.resolvedValue)
        }
          .sortBy(_._1)
          .map(_._2)
        val pid     = nextPrintId
        nextPrintId += 1
        newPrints += FamePrintRecord(pid, srcMod, instPath, pt.name, pt.fmt, write(pt.argWidths), rootClk)
        val pIn     =
          SlotPrintInput(pid, s"pr_${pid}_en", pt.argWidths.indices.map(i => s"pr_${pid}_arg$i").toVector, pt.argWidths)
        printsByClk.getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ((pIn, penR.resolvedValue, argVals))
      }

    // 4. Wire every clock domain's extracted raw signals into that domain's external Telemetry Slot!
    //    Connect `slot.reset` strictly to the provenance-marked `topInitRstVal` (bound to `hostReset` under FAME-1).
    val allClks   = (eventsByClk.keys ++ printsByClk.keys).toVector.distinct.sorted
    val topRstVal = Some(topInitRstVal)

    for clkName <- allClks do
      val topClkVal                  =
        topPMap.getOrElse(
          clkName,
          throw new IllegalStateException(
            s"SignalExtractPass: resolved root clock domain '$clkName' does not correspond to a top-level clock port on '${graph.topName}'"
          )
        )
      val (slotMod, slotInst, flitW) = findOrCreateTelemetrySlot(circuit, topOp, clkName, topClkVal, topRstVal)
      val slotNs                     = ModuleNamespace.fromModule(slotMod)
      val evList                     = eventsByClk.getOrElse(clkName, mutable.ArrayBuffer.empty)
      val prList                     = printsByClk.getOrElse(clkName, mutable.ArrayBuffer.empty)

      val extraPorts = mutable.ArrayBuffer.empty[(String, Type, FirrtlDirection, Value)]
      val manifestEv = mutable.ArrayBuffer.empty[SlotEventInput]
      val manifestPr = mutable.ArrayBuffer.empty[SlotPrintInput]

      for (ev, v) <- evList do
        val pName = slotNs.newName(ev.portName)
        FirrtlIrUtils.appendPortToModule(slotMod, pName, 1.getUInt, FirrtlDirection.In, loc)
        extraPorts += ((pName, 1.getUInt, FirrtlDirection.In, v))
        manifestEv += ev.copy(portName = pName)

      for (pr, enV, argVs) <- prList do
        val enP   = slotNs.newName(pr.enPortName)
        FirrtlIrUtils.appendPortToModule(slotMod, enP, 1.getUInt, FirrtlDirection.In, loc)
        extraPorts += ((enP, 1.getUInt, FirrtlDirection.In, enV))
        val argPs = argVs.zipWithIndex.map { case (av, i) =>
          val ap = slotNs.newName(pr.argPortNames(i))
          FirrtlIrUtils.appendPortToModule(slotMod, ap, av.getType, FirrtlDirection.In, loc)
          extraPorts += ((ap, av.getType, FirrtlDirection.In, av))
          ap
        }
        manifestPr += pr.copy(enPortName = enP, argPortNames = argPs)

      if extraPorts.nonEmpty then
        val oldCount = slotInst.getNumResults.toInt
        val newInst  =
          FirrtlIrUtils.rebuildInstanceWithAppendedPorts(slotInst, extraPorts.map(e => (e._1, e._2, e._3)).toSeq)
        for ((_, _, _, topSig), idx) <- extraPorts.zipWithIndex do
          FirrtlIrUtils.emitConnect(topBody, newInst.getResult((oldCount + idx).toLong), topSig, loc)

      val slotManifest = SlotInputsManifest(
        clockDomain = clkName,
        flitWidth = flitW,
        events = manifestEv.toVector,
        prints = manifestPr.toVector
      )
      slotMod.setDiscardableAttributeByName(AttrSlotInputsJson, write(slotManifest).stringAttrGet)

    // 5. Persist all extracted events & prints into FAME OM
    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        dutName = dutRoot,
        events = snap.events ++ newEvents.toVector,
        prints = snap.prints ++ newPrints.toVector
      )
    }
end SignalExtractPass

object SignalExtractPass:
  val AttrSlotInputsJson: String = "fame.slot_inputs_json"

  final case class SlotEventInput(
    eventId:  Int,
    kind:     String,
    portName: String)
      derives ReadWriter

  final case class SlotPrintInput(
    printId:      Int,
    enPortName:   String,
    argPortNames: Vector[String],
    argWidths:    Vector[Int])
      derives ReadWriter

  final case class SlotInputsManifest(
    clockDomain: String,
    flitWidth:   Int,
    events:      Vector[SlotEventInput],
    prints:      Vector[SlotPrintInput])
      derives ReadWriter
end SignalExtractPass
