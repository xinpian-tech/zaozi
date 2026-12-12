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
  private final case class AssertPredTag(uid: Int, label: String, message: String)                 extends ExtractTag
  private final case class AssertEnTag(uid: Int)                                                   extends ExtractTag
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
    val graph = InstanceGraph.build(circuit)
    if dutName != graph.topName then (graph.moduleByName(graph.topName), dutName)
    else
      val origTop  = graph.moduleByName(graph.topName)
      val origName = graph.topName
      val innerDut = s"${origName}_dut"
      val loc      = FirrtlIrUtils.unknownLoc
      val ports    = FirrtlIrUtils.readPorts(origTop)
      val origLay  = origTop.getInherentAttributeByName("layers")

      origTop.setInherentAttributeByName("sym_name", innerDut.stringAttrGet)

      val bfApi  = summon[FirrtlBundleFieldApi]
      val fields =
        ports.map(p => (bfApi.createFirrtlBundleField(p.name, p.direction == FirrtlDirection.In, p.tpe), loc))
      val newTop = summon[ModuleApi].op(
        name = origName,
        location = loc,
        firrtlConvention = FirrtlConvention.Scalarized,
        interface = fields,
        layers = Seq.empty
      )
      if !origLay.isNull then newTop.operation.setInherentAttributeByName("layers", origLay)
      circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(newTop.operation)

      val body    = newTop.block
      val dutInst = summon[InstanceApi].op(
        moduleName = innerDut,
        instanceName = "dut",
        nameKind = FirrtlNameKind.Interesting,
        location = loc,
        interface = fields.map(_._1),
        layers = Seq.empty
      )
      if !origLay.isNull then dutInst.operation.setInherentAttributeByName("layers", origLay)
      body.appendOwnedOperation(dutInst.operation)

      for p <- ports do
        val topArg  = body.getArgument(p.index.toLong)
        val instRes = dutInst.operation.getResult(p.index.toLong)
        if p.direction == FirrtlDirection.In then FirrtlIrUtils.emitConnect(body, instRes, topArg, loc)
        else FirrtlIrUtils.emitConnect(body, topArg, instRes, loc)

      FameOm.updateCircuit(circuit)(_.copy(topName = origName, dutName = innerDut))
      (newTop.operation, innerDut)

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
    val existingSlotInst = graph.instancesIn(topOp).find { instOp =>
      val cMod = instOp.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
      graph.moduleByName.get(cMod).exists { modOp =>
        val slotA = modOp.getDiscardableAttributeByName(FameOm.AttrTelemetrySlot)
        val clkA  = modOp.getDiscardableAttributeByName(FameOm.AttrClockDomain)
        !slotA.isNull && !clkA.isNull && clkA.isString && clkA.stringAttrGetValue == clockDomain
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
        (slotOp, instOp, fw)

      case None =>
        // Standalone circuit without Syntheke wrapper: create sibling `FameTelemetrySlot_<clk>` + expose Token/RV/Flit ports on Top
        val loc       = FirrtlIrUtils.unknownLoc
        val clkType   = summon[FirrtlTypeApi].getClock
        val u1Type    = 1.getUInt
        val flitType  = defaultFlitWidth.getUInt
        val bfApi     = summon[FirrtlBundleFieldApi]
        val slotMName = s"FameTelemetrySlot_$clockDomain"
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

    // Check if there is anything to extract (assert/stop/printf in DUT or LTL monitor outputs in Top)
    val hasDutObs = initGraph.subtreePostorderModules(initDut).exists { m =>
      FirrtlIrUtils.walkPreOrder(m).exists { op =>
        op.getName.str match
          case "firrtl.assert" | "firrtl.stop" | "firrtl.printf" => true
          case _                                                 => false
      }
    }
    val hasLtlObs = initGraph.instancesIn(initGraph.moduleByName(initGraph.topName)).exists { inst =>
      !inst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).isNull
    }
    if !hasDutObs && !hasLtlObs then return

    val (topOp, dutRoot) = ensureEnclosingTop(circuit, initDut)
    val graph            = InstanceGraph.build(circuit)
    val dutMods          = graph.subtreePostorderModules(dutRoot)

    // 1. Collect raw probe sources from assert, stop, printf inside DUT (without modifying Layers)
    val probeSources = mutable.ArrayBuffer.empty[ProbeSource[ExtractTag]]
    val opsToDelete  = mutable.ArrayBuffer.empty[Operation]
    var nextUid      = 0

    for modOp <- dutMods do
      val mName  = FirrtlIrUtils.moduleName(modOp)
      val assrts = mutable.ArrayBuffer.empty[Operation]
      val stops  = mutable.ArrayBuffer.empty[Operation]
      val prints = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.assert" => assrts += op
          case "firrtl.stop"   => stops += op
          case "firrtl.printf" => prints += op
          case _               => ()
      }

      for aOp <- assrts if aOp.getNumOperands >= 3 do
        val clkVal  = aOp.getOperand(0)
        val predVal = aOp.getOperand(1)
        val enVal   = aOp.getOperand(2)
        if !isConstZero(enVal) then
          val uid     = nextUid
          nextUid += 1
          val lPath   = FirrtlIrUtils.enclosingLayerPath(aOp)
          val clkName = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val label   = readStrAttr(aOp, "name", s"assert_$uid")
          val msg     = readStrAttr(aOp, "message", s"Assertion '$label' failed")
          probeSources += ProbeSource(
            mName,
            predVal,
            aOp.getBlock,
            lPath,
            clkName,
            s"a_${uid}_pred",
            AssertPredTag(uid, label, msg)
          )
          probeSources += ProbeSource(mName, enVal, aOp.getBlock, lPath, clkName, s"a_${uid}_en", AssertEnTag(uid))
        opsToDelete += aOp

      for sOp <- stops if sOp.getNumOperands >= 2 do
        val exitCode = FirrtlIrUtils.readIntegerAttr(sOp.getInherentAttributeByName("exitCode")).getOrElse(1L)
        val clkVal   = sOp.getOperand(0)
        val enVal    = sOp.getOperand(1)
        if exitCode != 0L && !isConstZero(enVal) then
          val uid     = nextUid
          nextUid += 1
          val lPath   = FirrtlIrUtils.enclosingLayerPath(sOp)
          val clkName = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val label   = readStrAttr(sOp, "name", s"stop_$uid")
          val msg     = s"Stop(exit=$exitCode) '$label'"
          probeSources += ProbeSource(
            mName,
            enVal,
            sOp.getBlock,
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
          val uid       = nextUid
          nextUid += 1
          val lPath     = FirrtlIrUtils.enclosingLayerPath(pOp)
          val clkName   = FirrtlIrUtils.traceLocalClockPortName(modOp, clkVal).getOrElse("clock")
          val name      = readStrAttr(pOp, "name", s"print_$uid")
          val fmt       = readStrAttr(pOp, "formatString", "")
          val numArgs   = pOp.getNumOperands.toInt - 2
          val argWidths =
            Vector.tabulate(numArgs)(i => math.max(1, pOp.getOperand((2 + i).toLong).getType.getBitWidth(true).toInt))
          probeSources += ProbeSource(
            mName,
            enVal,
            pOp.getBlock,
            lPath,
            clkName,
            s"p_${uid}_en",
            PrintEnTag(uid, name, fmt, argWidths)
          )
          for i <- 0 until numArgs do
            probeSources += ProbeSource(
              mName,
              pOp.getOperand((2 + i).toLong),
              pOp.getBlock,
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

    // 3a. Harvest LTL Monitor outputs already sitting in Top
    for instOp <- InstanceGraph.build(circuit).instancesIn(topOp) do
      val descAttr = instOp.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !descAttr.isNull && descAttr.isString then
        val descs  = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](descAttr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(instOp).map(p => p.name -> p.index).toMap
        for d <- descs do
          iPorts.get(d.portName).foreach { pIdx =>
            val sigVal = instOp.getResult(pIdx.toLong)
            eventsByClk.getOrElseUpdate(d.clockDomain, mutable.ArrayBuffer.empty) +=
              ((SlotEventInput(d.eventId, d.kind, s"ev_${d.eventId}"), sigVal))
          }

    // 3b. Reconstruct resolved DUT assert / stop / print signals grouped by (instancePath, uid)
    val byInstUid = resolved.groupBy { r =>
      val uid = r.tag match
        case AssertPredTag(u, _, _) => u
        case AssertEnTag(u)         => u
        case StopEnTag(u, _, _)     => u
        case PrintEnTag(u, _, _, _) => u
        case PrintArgTag(u, _)      => u
      (r.instancePath, uid)
    }

    for ((instPath, _), grp) <- byInstUid.toVector.sortBy(_._1) do
      val rootClk = grp.head.rootClockPort
      val srcMod  = grp.head.sourceModule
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
        newEvents += FameEventRecord(eid, "Assert", srcMod, instPath, pt.label, pt.message, rootClk)
        eventsByClk
          .getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ((SlotEventInput(eid, "Assert", s"ev_$eid"), fail))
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
    val allClks   = (eventsByClk.keys ++ printsByClk.keys).toVector.distinct.sorted
    val topRstVal = topPorts
      .find(p =>
        p.tpe.isReset || p.tpe.isAsyncReset || (p.tpe.isUInt && p.tpe.getBitWidth(true) == 1L && p.name.toLowerCase
          .contains("reset"))
      )
      .map(p => topBody.getArgument(p.index.toLong))

    for clkName <- allClks do
      val topClkVal                  =
        topPMap.getOrElse(clkName, topPorts.find(_.tpe.isClock).map(p => topBody.getArgument(p.index.toLong)).get)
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
