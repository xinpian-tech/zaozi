// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.bridge.FameSynthekeBridgeExporter
import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, InstanceGraph, ModuleNamespace, PortInfo, ZaoziFirrtlPass}
import me.jiuyang.zaozi.fame.om.{FameChannelRecord, FameClockDomainRecord, FameOm, FameXdcRecord}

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
import org.llvm.mlir.scalalib.capi.ir.{Context, Operation, Value, given}
import upickle.default.{read, write}

import java.lang.foreign.Arena

/** Modern CIRCT / Syntheke Host-Decoupled FAME-1 Transform Pass (`--fame-transform`).
  *
  * Wraps the entire Target Island (`DUT + External LTL Monitors + Telemetry Encoders`) as `<Top>_fame1_target`:
  *   1. Groups boundary ports by Syntheke Bridge / Telemetry Channel (`fame.channel_groups_json`, falling back cleanly
  *      to per-port channels for standalone circuits), separating Sink (target inputs) and Source (target outputs) so
  *      `ReadyValid[Flit]` forward/reverse directions never form cross-boundary combinational loops.
  *   2. Performs **bottom-up cross-hierarchy `ccDeps` combinational dependency analysis** across the entire
  *      `InstanceGraph` (propagating through `firrtl.instance` / `firrtl.instance_choice` and breaking only at
  *      sequential elements `firrtl.reg` / `firrtl.regreset` / `firrtl.mem`).
  *   3. Emits per-clock-domain root clock gates via CIRCT native `firrtl.option @FamePlatform { @XilinxFpga,
  * @Simulation
  *   }` + `firrtl.instance_choice` (`@BUFGCE<CE_TYPE="SYNC">` vs `@AbstractClockGate`), leaving any DUT-internal leaf
  *   ASIC `firrtl.int.clock_gate` untouched and eliminating the legacy `HostSpecializationPass`.
  *   4. Records all channels and multi-clock Vivado XDC constraints (`mfmr > 1`, `CLOCK_DELAY_GROUP`) directly in FAME
  *      OM (`@FameChannel`, `@FameXdc`).
  */
final class Fame1TransformPass(
  hostClockName: String = "hostClock",
  hostResetName: String = "hostReset",
  clockChPrefix: String = "clockChannel")
    extends ZaoziFirrtlPass:
  val passName:        String = "Fame1Transform"
  val passArgument:    String = "fame-transform"
  val passDescription: String =
    "Transform Target Island into a Host-Decoupled FAME-1 model with cross-hierarchy ccDeps, firrtl.instance_choice clock gating, and FAME OM"

  import Fame1TransformPass.*

  private final case class LogicalChannel(
    name:        String,
    isSink:      Boolean,
    kind:        String, // "WireChannel" | "TokenFlitChannel" | "TelemetryChannel"
    clockDomain: String,
    ports:       Vector[PortInfo])

  /** Bottom-up cross-hierarchy combinational dependency analysis across `InstanceGraph`.
    *
    * For every module `M` (children before parents), computes `outPortIdx -> Set[inPortIdx]` reachable purely through
    * combinational ops and child module summaries, stopping strictly at sequential boundaries (`firrtl.reg`,
    * `firrtl.regreset`, `firrtl.mem`).
    */
  private def analyzeCrossHierarchyCombDeps(
    graph:     InstanceGraph,
    targetMod: Operation
  )(
    using Arena,
    Context
  ): Map[Int, Set[Int]] =
    val summaryByMod = mutable.HashMap.empty[String, Map[Int, Set[Int]]]

    for modOp <- graph.postorderModules do
      val mName     = FirrtlIrUtils.moduleName(modOp)
      val body      = FirrtlIrUtils.moduleBody(modOp)
      val ports     = FirrtlIrUtils.readPorts(modOp)
      val inPorts   = ports.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.In)
      val outPorts  = ports.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.Out)
      val inPtrToId = inPorts.map(p => MlirValue.ptr(body.getArgument(p.index.toLong).segment).address -> p.index).toMap
      val revEdges  = mutable.HashMap.empty[Long, mutable.ArrayBuffer[Value]]

      def addEdge(dst: Value, src: Value): Unit =
        if !dst.isNull && !src.isNull then
          revEdges.getOrElseUpdate(MlirValue.ptr(dst.segment).address, mutable.ArrayBuffer.empty) += src

      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        val n = op.getName.str
        if n == "firrtl.reg" || n == "firrtl.regreset" || n == "firrtl.mem" then ()
        else if n == "firrtl.instance" then
          val cMod   = op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
          val cSumm  = summaryByMod.get(cMod)
          val iPorts = FirrtlIrUtils.readInstancePorts(op)
          val cIns   = iPorts.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.In)
          val cOuts  = iPorts.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.Out)
          cSumm match
            case Some(childDeps) =>
              for outP <- cOuts do
                val outVal = op.getResult(outP.index.toLong)
                for inIdx <- childDeps.getOrElse(outP.index, Set.empty) do addEdge(outVal, op.getResult(inIdx.toLong))
            case None            =>
              // Unknown extmodule: assume conservative combinational dependency unless sequential
              for outP <- cOuts; inP <- cIns do addEdge(op.getResult(outP.index.toLong), op.getResult(inP.index.toLong))
        else if n == "firrtl.instance_choice" then
          // Union summaries across all alternative modules of the instance_choice
          val modNamesA = op.getInherentAttributeByName("moduleNames")
          val altMods   = FirrtlIrUtils.readArrayElements(modNamesA).map(_.flatSymbolRefAttrGetValue)
          val iPorts    = FirrtlIrUtils.readInstancePorts(op)
          val cOuts     = iPorts.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.Out)
          for outP <- cOuts do
            val outVal = op.getResult(outP.index.toLong)
            for
              cMod <- altMods; childDeps <- summaryByMod.get(cMod); inIdx <- childDeps.getOrElse(outP.index, Set.empty)
            do addEdge(outVal, op.getResult(inIdx.toLong))
        else if (n == "firrtl.connect" || n == "firrtl.matchingconnect") && op.getNumOperands >= 2 then
          addEdge(op.getOperand(0), op.getOperand(1))
        else if op.getNumResults >= 1 then
          for r <- 0 until op.getNumResults.toInt do
            val res = op.getResult(r.toLong)
            for i <- 0 until op.getNumOperands.toInt do addEdge(res, op.getOperand(i.toLong))
      }

      val modDeps = outPorts.map { outP =>
        val deps    = mutable.HashSet.empty[Int]
        val visited = mutable.HashSet.empty[Long]
        val stack   = mutable.Stack[Value](body.getArgument(outP.index.toLong))
        while stack.nonEmpty do
          val cur = stack.pop()
          val ptr = MlirValue.ptr(cur.segment).address
          if visited.add(ptr) then
            inPtrToId.get(ptr).foreach(deps += _)
            revEdges.get(ptr).foreach(_.foreach(stack.push))
        outP.index -> deps.toSet
      }.toMap
      summaryByMod(mName) = modDeps

    summaryByMod.getOrElse(FirrtlIrUtils.moduleName(targetMod), Map.empty)

  /** Groups non-clock target ports into logical FAME-1 channels using Syntheke Bridge / Telemetry metadata. */
  private def groupPortsIntoChannels(
    circuit:    Operation,
    inPorts:    Vector[PortInfo],
    outPorts:   Vector[PortInfo],
    clockNames: Vector[String]
  )(
    using Arena
  ): (Vector[LogicalChannel], Vector[LogicalChannel]) =
    val defaultClk = clockNames.head
    val groupAttr  = circuit.getDiscardableAttributeByName(FameOm.AttrChannelGroupsJson)
    val synthGrps  =
      if !groupAttr.isNull && groupAttr.isString then
        read[Vector[FameSynthekeBridgeExporter.ChannelGroupAttr]](groupAttr.stringAttrGetValue)
      else Vector.empty

    // Also auto-detect standalone telemetry_<clk>_{valid,ready,flit,token} ports added by SignalExtractPass
    val autoTelGrps = clockNames.collect {
      case ck if outPorts.exists(_.name.startsWith(s"telemetry_${ck}_")) =>
        FameSynthekeBridgeExporter.ChannelGroupAttr(
          name = s"telemetry_$ck",
          clockDomain = ck,
          isTelemetry = true,
          isReadyValid = true,
          bidirectional = false,
          portPrefixes = Vector(s"telemetry_${ck}_")
        )
    }
    val allGrps     = (synthGrps ++ autoTelGrps).distinctBy(_.name)

    def assignGroup(p: PortInfo): Option[FameSynthekeBridgeExporter.ChannelGroupAttr] =
      allGrps.find(g => g.portPrefixes.exists(pref => p.name == pref || p.name.startsWith(pref)))

    def buildSide(ports: Vector[PortInfo], isSink: Boolean): Vector[LogicalChannel] =
      val grouped   = mutable.LinkedHashMap
        .empty[String, (FameSynthekeBridgeExporter.ChannelGroupAttr, mutable.ArrayBuffer[PortInfo])]
      val ungrouped = mutable.ArrayBuffer.empty[PortInfo]

      for p <- ports do
        assignGroup(p) match
          case Some(g) => grouped.getOrElseUpdate(g.name, (g, mutable.ArrayBuffer.empty))._2 += p
          case None    => ungrouped += p

      val buf = mutable.ArrayBuffer.empty[LogicalChannel]
      for (gName, (g, ps)) <- grouped do
        val clk  = if clockNames.contains(g.clockDomain) then g.clockDomain else defaultClk
        val kind =
          if g.isTelemetry then "TelemetryChannel"
          else if g.isReadyValid then "TokenFlitChannel"
          else "WireChannel"
        buf += LogicalChannel(gName, isSink, kind, clk, ps.toVector)

      for p <- ungrouped do
        // Match clock domain name prefix if present on port name, else default clock
        val clk = clockNames.find(c => p.name.startsWith(s"${c}_")).getOrElse(defaultClk)
        buf += LogicalChannel(p.name, isSink, "WireChannel", clk, Vector(p))

      buf.toVector

    (buildSide(inPorts, isSink = true), buildSide(outPorts, isSink = false))

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val graph    = InstanceGraph.build(circuit)
    val origTop  = graph.moduleByName(graph.topName)
    val topName  = graph.topName
    val innerSym = s"${topName}_fame1_target"
    val loc      = FirrtlIrUtils.unknownLoc
    val clkType  = summon[FirrtlTypeApi].getClock
    val u1Type   = 1.getUInt

    // 1. Read optional StateSnapshot manifest & inspect Target Island ports BEFORE renaming
    val snapAttr        = circuit.getDiscardableAttributeByName(FameOm.AttrSnapshotCfgJson)
    val snapManifestOpt =
      if !snapAttr.isNull && snapAttr.isString then
        Some(read[StateSnapshotPass.SnapshotIrManifest](snapAttr.stringAttrGetValue)).filter(_.enabled)
      else None
    val origPorts       = FirrtlIrUtils.readPorts(origTop)
    val drainPortMap    =
      origPorts.filter(p => StateSnapshotPass.DrainPortNames.contains(p.name)).map(p => p.name -> p).toMap
    val hasMemDrain     = snapManifestOpt.exists(_.hasMemDrain) && drainPortMap.nonEmpty
    val enableIcap      = snapManifestOpt.exists(_.enableIcapBridge)
    val targetPorts     = origPorts.filterNot(p => StateSnapshotPass.DrainPortNames.contains(p.name))
    val clockPorts      = targetPorts.filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
    require(clockPorts.nonEmpty, s"Fame1TransformPass requires at least one input Clock port on top module '$topName'")
    val clockNames      = clockPorts.map(_.name)
    val inPorts         = targetPorts.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.In)
    val outPorts        = targetPorts.filter(p => !p.tpe.isClock && p.direction == FirrtlDirection.Out)
    val portCcDeps      = analyzeCrossHierarchyCombDeps(graph, origTop)

    // 2. Group ports into Syntheke-aware logical Sink / Source channels
    val (sinkChannels, sourceChannels) = groupPortsIntoChannels(circuit, inPorts, outPorts, clockNames)

    // Map every original input port index -> its owning SinkChannel index for channel-level ccDeps
    val inPortToSinkIdx = mutable.HashMap.empty[Int, Int]
    for (sc, sIdx) <- sinkChannels.zipWithIndex; p <- sc.ports do inPortToSinkIdx(p.index) = sIdx

    // 3. Declare CIRCT `firrtl.option @FamePlatform { @XilinxFpga, @Simulation }` + root clock gate extmodules
    FirrtlIrUtils.ensureOption(circuit, PlatformOptionName, Seq(CaseXilinxFpga, CaseSimulation))
    FirrtlIrUtils.ensureExtModule(
      circuit = circuit,
      symName = AbstractClockGateName,
      defName = AbstractClockGateName,
      ports =
        Seq(("I", clkType, FirrtlDirection.In), ("CE", u1Type, FirrtlDirection.In), ("O", clkType, FirrtlDirection.Out))
    )
    FirrtlIrUtils.ensureExtModule(
      circuit = circuit,
      symName = XilinxBufgceName,
      defName = XilinxBufgceName,
      ports = Seq(
        ("I", clkType, FirrtlDirection.In),
        ("CE", u1Type, FirrtlDirection.In),
        ("O", clkType, FirrtlDirection.Out)
      ),
      parameters = Seq(("CE_TYPE", "SYNC"))
    )

    val u32Type   = 32.getUInt
    val icapPorts = Seq(
      ("CLK", clkType, FirrtlDirection.In),
      ("CSIB", u1Type, FirrtlDirection.In),
      ("I", u32Type, FirrtlDirection.In),
      ("RDWRB", u1Type, FirrtlDirection.In),
      ("AVAIL", u1Type, FirrtlDirection.Out),
      ("O", u32Type, FirrtlDirection.Out),
      ("PRDONE", u1Type, FirrtlDirection.Out),
      ("PRERROR", u1Type, FirrtlDirection.Out)
    )
    if enableIcap then
      FirrtlIrUtils.ensureExtModule(circuit, AbstractIcapStubName, AbstractIcapStubName, icapPorts)
      FirrtlIrUtils.ensureExtModule(circuit, XilinxIcape3Name, XilinxIcape3Name, icapPorts)

    // 4. Rename Target Island top module to `<Top>_fame1_target`
    val origLayersAttr = origTop.getInherentAttributeByName("layers")
    origTop.setInherentAttributeByName("sym_name", innerSym.stringAttrGet)

    // 5. Build FAME-1 Host-Decoupled top wrapper `@<Top>`
    val bfApi      = summon[FirrtlBundleFieldApi]
    val wrapFields = mutable.ArrayBuffer[
      (org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlBundleField, org.llvm.mlir.scalalib.capi.ir.Location)
    ](
      (bfApi.createFirrtlBundleField(hostClockName, isFlip = true, clkType), loc),
      (bfApi.createFirrtlBundleField(hostResetName, isFlip = true, u1Type), loc),
      (bfApi.createFirrtlBundleField(s"${clockChPrefix}_sink_valid", isFlip = true, u1Type), loc),
      (bfApi.createFirrtlBundleField(s"${clockChPrefix}_sink_ready", isFlip = false, u1Type), loc)
    )

    val multiClock = clockPorts.size > 1
    if multiClock then
      for cp <- clockPorts do
        wrapFields += ((
          bfApi.createFirrtlBundleField(s"${clockChPrefix}_sink_bits_${cp.name}", isFlip = true, u1Type),
          loc
        ))

    def payloadPortName(ch: LogicalChannel, p: PortInfo): String =
      val suffix = if ch.isSink then "sink_bits" else "source_bits"
      if ch.ports.size == 1 && p.name == ch.name then s"${ch.name}_$suffix"
      else s"${ch.name}_${suffix}_${p.name}"

    for sc <- sinkChannels do
      wrapFields += ((bfApi.createFirrtlBundleField(s"${sc.name}_sink_valid", isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(s"${sc.name}_sink_ready", isFlip = false, u1Type), loc))
      for p <- sc.ports do
        wrapFields += ((bfApi.createFirrtlBundleField(payloadPortName(sc, p), isFlip = true, p.tpe), loc))

    for oc <- sourceChannels do
      wrapFields += ((bfApi.createFirrtlBundleField(s"${oc.name}_source_valid", isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(s"${oc.name}_source_ready", isFlip = true, u1Type), loc))
      for p <- oc.ports do
        wrapFields += ((bfApi.createFirrtlBundleField(payloadPortName(oc, p), isFlip = false, p.tpe), loc))

    // Optional Host-domain Freeze-Mode Memory Drain ports (when StateSnapshotPass instrumented firrtl.mem)
    if hasMemDrain then
      for pName <- Seq(
                     StateSnapshotPass.PortMemDrainEn,
                     StateSnapshotPass.PortMemDrainSel,
                     StateSnapshotPass.PortMemDrainAddr,
                     StateSnapshotPass.PortMemDrainWord,
                     StateSnapshotPass.PortMemDrainData
                   )
      do
        drainPortMap.get(pName).foreach { dp =>
          wrapFields += ((
            bfApi.createFirrtlBundleField(dp.name, isFlip = dp.direction == FirrtlDirection.In, dp.tpe),
            loc
          ))
        }

    // Optional Host-domain ICAPE3 Readback ports (when enableIcapBridge = true)
    if enableIcap then
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_csib", isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_i", isFlip = true, u32Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_rdwrb", isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_avail", isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_o", isFlip = false, u32Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_prdone", isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField("fame_icap_prerror", isFlip = false, u1Type), loc))

    val wrapMod = summon[ModuleApi].op(
      name = topName,
      location = loc,
      firrtlConvention = FirrtlConvention.Scalarized,
      interface = wrapFields.toSeq,
      layers = Seq.empty
    )
    if !origLayersAttr.isNull then wrapMod.operation.setInherentAttributeByName("layers", origLayersAttr)
    circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(wrapMod.operation)

    val body = wrapMod.block
    val ns = ModuleNamespace.fromModule(wrapMod.operation)
    val portIdx = FirrtlIrUtils.readPorts(wrapMod.operation).map(p => p.name -> p.index).toMap
    def portVal(name: String): Value = body.getArgument(portIdx(name).toLong)

    val hostClock = portVal(hostClockName)
    val hostReset = portVal(hostResetName)
    val clkValid  = portVal(s"${clockChPrefix}_sink_valid")
    val clkReady  = portVal(s"${clockChPrefix}_sink_ready")

    val zero1     = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
    val one1      = FirrtlIrUtils.emitConstUInt(body, 1, 1, loc)
    val nHostRst  = FirrtlIrUtils.emitNot(body, hostReset, loc)
    val finishing = FirrtlIrUtils.emitWire(body, ns.newName("targetCycleFinishing"), u1Type, loc)

    // 6. Instantiate Target Island `<Top>_fame1_target`
    val innerFields =
      origPorts.map(p => bfApi.createFirrtlBundleField(p.name, isFlip = p.direction == FirrtlDirection.In, p.tpe))
    val innerInst   = summon[InstanceApi].op(
      moduleName = innerSym,
      instanceName = "target",
      nameKind = FirrtlNameKind.Interesting,
      location = loc,
      interface = innerFields,
      layers = Seq.empty
    )
    if !origLayersAttr.isNull then innerInst.operation.setInherentAttributeByName("layers", origLayersAttr)
    body.appendOwnedOperation(innerInst.operation)

    // 7. Instantiate per-clock root clock gates via CIRCT `firrtl.instance_choice` (`@FamePlatform`)
    val omSnap       = FameOm.readFromCircuit(circuit)
    val clockSpecMap = omSnap.clockDomains.map(c => c.name -> c).toMap
    val cgPorts      =
      Seq(("I", clkType, FirrtlDirection.In), ("CE", u1Type, FirrtlDirection.In), ("O", clkType, FirrtlDirection.Out))

    val clockEnableMap = mutable.HashMap.empty[String, Value]
    val clockTokenMap  = mutable.HashMap.empty[String, Value]
    val clockCeMap     = mutable.HashMap.empty[String, Value]
    val newXdcs        = mutable.ArrayBuffer.empty[FameXdcRecord]

    for cp <- clockPorts do
      val tokBit = if multiClock then portVal(s"${clockChPrefix}_sink_bits_${cp.name}") else one1
      val enReg  = FirrtlIrUtils.emitRegReset(
        body,
        ns.newName(s"${cp.name}_enabled"),
        u1Type,
        hostClock,
        hostReset,
        if multiClock then zero1 else one1,
        loc = loc
      )
      val nextEn = FirrtlIrUtils.emitMux(body, finishing, tokBit, enReg, loc)
      FirrtlIrUtils.emitConnect(body, enReg, nextEn, loc)

      val cgInstName = ns.newName(s"${cp.name}_buffer")
      val cgInst     = FirrtlIrUtils.emitInstanceChoice(
        block = body,
        instanceName = cgInstName,
        optionName = PlatformOptionName,
        defaultModule = AbstractClockGateName,
        caseTargets = Seq(CaseXilinxFpga -> XilinxBufgceName, CaseSimulation -> AbstractClockGateName),
        ports = cgPorts,
        loc = loc
      )

      val ceVal = FirrtlIrUtils.emitAndAll(body, Seq(enReg, finishing, nHostRst), loc)
      FirrtlIrUtils.emitConnect(body, cgInst.getResult(0), hostClock, loc)
      FirrtlIrUtils.emitConnect(body, cgInst.getResult(1), ceVal, loc)
      FirrtlIrUtils.emitConnect(body, innerInst.operation.getResult(cp.index.toLong), cgInst.getResult(2), loc)

      clockEnableMap(cp.name) = enReg
      clockTokenMap(cp.name) = tokBit
      clockCeMap(cp.name) = ceVal

      val cSpec = clockSpecMap.getOrElse(cp.name, FameClockDomainRecord(cp.name, 1, 1, 1))
      if cSpec.mfmr > 1 then
        newXdcs += FameXdcRecord(
          clockDomain = cp.name,
          mfmr = cSpec.mfmr,
          constraint =
            s"""create_generated_clock -name ${cp.name} -source [get_pins -of [get_clocks host_clock]] [get_pins -hierarchical -regexp .*$cgInstName/O.*] -divide_by 1
               |set_multicycle_path ${cSpec.mfmr} -setup -from [get_clocks ${cp.name}] -to [get_clocks ${cp.name}]
               |set_multicycle_path ${cSpec.mfmr - 1} -hold -from [get_clocks ${cp.name}] -to [get_clocks ${cp.name}]""".stripMargin
        )

    newXdcs += FameXdcRecord(
      clockDomain = "host_clock",
      mfmr = 1,
      constraint =
        "# Align hostClock (BUFG) and FAME-1 gated target clocks (BUFGCE) across SLRs for 0-cycle synchronous handoff\n" +
          "# set_property CLOCK_DELAY_GROUP fame1_sync_grp [get_nets -of [get_pins -hierarchical -regexp .*(hostClock_buf|buffer)/O]]"
    )

    // 8. Wire FAME-1 Sink Channels (each bound to its exact ClockDomain!)
    val sinkValidByIdx  = mutable.HashMap.empty[Int, Value]
    val readyCheckTerms = mutable.ArrayBuffer.empty[Value]
    val newChannels     = mutable.ArrayBuffer.empty[FameChannelRecord]

    for (sc, sIdx) <- sinkChannels.zipWithIndex do
      val vPort    = portVal(s"${sc.name}_sink_valid")
      val rPort    = portVal(s"${sc.name}_sink_ready")
      val clkTokEn = clockTokenMap(sc.clockDomain)
      val firedReg = FirrtlIrUtils.emitRegReset(
        body,
        ns.newName(s"${sc.name}_in_fired"),
        u1Type,
        hostClock,
        hostReset,
        one1,
        loc = loc
      )
      val notFired = FirrtlIrUtils.emitNot(body, firedReg, loc)
      val readyVal = FirrtlIrUtils.emitAnd(body, finishing, notFired, loc)
      FirrtlIrUtils.emitConnect(body, rPort, readyVal, loc)

      val fire     = FirrtlIrUtils.emitAnd(body, vPort, readyVal, loc)
      val nextFire = FirrtlIrUtils.emitMux(
        body,
        finishing,
        FirrtlIrUtils.emitNot(body, clkTokEn, loc),
        FirrtlIrUtils.emitOr(body, firedReg, fire, loc),
        loc
      )
      FirrtlIrUtils.emitConnect(body, firedReg, nextFire, loc)

      for p <- sc.ports do
        FirrtlIrUtils.emitConnect(
          body,
          innerInst.operation.getResult(p.index.toLong),
          portVal(payloadPortName(sc, p)),
          loc
        )

      val chOk = FirrtlIrUtils.emitOr(body, firedReg, vPort, loc)
      sinkValidByIdx(sIdx) = chOk
      readyCheckTerms += chOk

      newChannels += FameChannelRecord(
        name = s"${sc.name}_sink",
        direction = "Sink",
        kind = sc.kind,
        clockDomain = sc.clockDomain,
        portsJson =
          write(Vector(s"${sc.name}_sink_valid", s"${sc.name}_sink_ready") ++ sc.ports.map(payloadPortName(sc, _)))
      )

    // 9. Wire FAME-1 Source Channels with cross-hierarchy channel-level `ccDeps` gating!
    for oc <- sourceChannels do
      val vPort    = portVal(s"${oc.name}_source_valid")
      val rPort    = portVal(s"${oc.name}_source_ready")
      val clkDomEn = clockEnableMap(oc.clockDomain)
      val firedReg = FirrtlIrUtils.emitRegReset(
        body,
        ns.newName(s"${oc.name}_out_fired"),
        u1Type,
        hostClock,
        hostReset,
        zero1,
        loc = loc
      )
      val notFired = FirrtlIrUtils.emitNot(body, firedReg, loc)

      val depSinkIdxs =
        oc.ports.flatMap(p => portCcDeps.getOrElse(p.index, Set.empty)).flatMap(inPortToSinkIdx.get).distinct.sorted
      val depTerms    = depSinkIdxs.flatMap(sinkValidByIdx.get)
      val validVal    = FirrtlIrUtils.emitAndAll(body, Seq(clkDomEn, notFired) ++ depTerms, loc)
      FirrtlIrUtils.emitConnect(body, vPort, validVal, loc)

      val fire     = FirrtlIrUtils.emitAnd(body, validVal, rPort, loc)
      val nextFire = FirrtlIrUtils.emitMux(body, finishing, zero1, FirrtlIrUtils.emitOr(body, firedReg, fire, loc), loc)
      FirrtlIrUtils.emitConnect(body, firedReg, nextFire, loc)

      for p <- oc.ports do
        FirrtlIrUtils.emitConnect(
          body,
          portVal(payloadPortName(oc, p)),
          innerInst.operation.getResult(p.index.toLong),
          loc
        )

      val chOk = FirrtlIrUtils.emitOrAll(body, Seq(FirrtlIrUtils.emitNot(body, clkDomEn, loc), firedReg, rPort), loc)
      readyCheckTerms += chOk

      newChannels += FameChannelRecord(
        name = s"${oc.name}_source",
        direction = "Source",
        kind = oc.kind,
        clockDomain = oc.clockDomain,
        portsJson =
          write(Vector(s"${oc.name}_source_valid", s"${oc.name}_source_ready") ++ oc.ports.map(payloadPortName(oc, _)))
      )

    // 10. Drive `targetCycleFinishing` & `clockChannel_sink_ready` (frozen whenever `fame_mem_drain_en == 1`)
    val freezeGateTerms =
      if hasMemDrain then Seq(FirrtlIrUtils.emitNot(body, portVal(StateSnapshotPass.PortMemDrainEn), loc))
      else Seq.empty
    val allTerms        = (clkValid +: readyCheckTerms.toSeq) ++ freezeGateTerms
    val finExpr         = FirrtlIrUtils.emitAndAll(body, allTerms, loc)
    FirrtlIrUtils.emitConnect(body, finishing, finExpr, loc)
    FirrtlIrUtils.emitConnect(body, clkReady, finishing, loc)

    // 10b. Wire optional Freeze-Mode Memory Drain (`BUFGCE` synced to primary target clock OR Freeze-Mode drain)
    if hasMemDrain then
      val drainEnVal    = portVal(StateSnapshotPass.PortMemDrainEn)
      val primaryClkCe  = clockCeMap(clockNames.head)
      val drainClkCe    =
        FirrtlIrUtils.emitOr(body, primaryClkCe, FirrtlIrUtils.emitAnd(body, drainEnVal, nHostRst, loc), loc)
      val memCgInstName = ns.newName("fame_mem_drain_clk_buffer")
      val memCgInst     = FirrtlIrUtils.emitInstanceChoice(
        block = body,
        instanceName = memCgInstName,
        optionName = PlatformOptionName,
        defaultModule = AbstractClockGateName,
        caseTargets = Seq(CaseXilinxFpga -> XilinxBufgceName, CaseSimulation -> AbstractClockGateName),
        ports = cgPorts,
        loc = loc
      )
      FirrtlIrUtils.emitConnect(body, memCgInst.getResult(0), hostClock, loc)
      FirrtlIrUtils.emitConnect(body, memCgInst.getResult(1), drainClkCe, loc)
      FirrtlIrUtils.emitConnect(
        body,
        innerInst.operation.getResult(drainPortMap(StateSnapshotPass.PortMemDrainClk).index.toLong),
        memCgInst.getResult(2),
        loc
      )

      val drainChPorts = mutable.ArrayBuffer.empty[String]
      for pName <- Seq(
                     StateSnapshotPass.PortMemDrainEn,
                     StateSnapshotPass.PortMemDrainSel,
                     StateSnapshotPass.PortMemDrainAddr,
                     StateSnapshotPass.PortMemDrainWord,
                     StateSnapshotPass.PortMemDrainData
                   )
      do
        drainPortMap.get(pName).foreach { dp =>
          val wVal = portVal(dp.name)
          val iVal = innerInst.operation.getResult(dp.index.toLong)
          if dp.direction == FirrtlDirection.In then FirrtlIrUtils.emitConnect(body, iVal, wVal, loc)
          else FirrtlIrUtils.emitConnect(body, wVal, iVal, loc)
          drainChPorts += dp.name
        }

      newChannels += FameChannelRecord(
        name = "fame_mem_drain",
        direction = "Bidirectional",
        kind = "MemDrainChannel",
        clockDomain = "host_clock",
        portsJson = write(drainChPorts.toVector)
      )

    // 10c. Instantiate optional UltraScale+ `ICAPE3` / `AbstractIcapStub` via CIRCT `firrtl.instance_choice`
    if enableIcap then
      val icapInst = FirrtlIrUtils.emitInstanceChoice(
        block = body,
        instanceName = ns.newName("fame_icap"),
        optionName = PlatformOptionName,
        defaultModule = AbstractIcapStubName,
        caseTargets = Seq(CaseXilinxFpga -> XilinxIcape3Name, CaseSimulation -> AbstractIcapStubName),
        ports = icapPorts,
        loc = loc
      )
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(0), hostClock, loc)
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(1), portVal("fame_icap_csib"), loc)
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(2), portVal("fame_icap_i"), loc)
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(3), portVal("fame_icap_rdwrb"), loc)
      FirrtlIrUtils.emitConnect(body, portVal("fame_icap_avail"), icapInst.getResult(4), loc)
      FirrtlIrUtils.emitConnect(body, portVal("fame_icap_o"), icapInst.getResult(5), loc)
      FirrtlIrUtils.emitConnect(body, portVal("fame_icap_prdone"), icapInst.getResult(6), loc)
      FirrtlIrUtils.emitConnect(body, portVal("fame_icap_prerror"), icapInst.getResult(7), loc)

      newChannels += FameChannelRecord(
        name = "fame_icap",
        direction = "Bidirectional",
        kind = "IcapReadbackChannel",
        clockDomain = "host_clock",
        portsJson = write(
          Vector(
            "fame_icap_csib",
            "fame_icap_i",
            "fame_icap_rdwrb",
            "fame_icap_avail",
            "fame_icap_o",
            "fame_icap_prdone",
            "fame_icap_prerror"
          )
        )
      )
      newXdcs += FameXdcRecord(
        clockDomain = "host_clock",
        mfmr = 1,
        constraint =
          s"""# UltraScale+ ICAPE3 Readback Capture & Logic Allocation (.ll) settings (UG570 / Vivado 2026.2)
             |set_property BITSTREAM.READBACK.ICAP_SELECT TOP [current_design]
             |set_property BITSTREAM.READBACK.SECURITY NONE [current_design]
             |# Zoomie zero-PPA-overhead boundary isolation (no DONT_TOUCH needed on internal FFs)
             |set_property KEEP_HIERARCHY true [get_cells -quiet -hier -filter {ORIG_REF_NAME == "$innerSym" || REF_NAME == "$innerSym"}]
             |# Invoke: write_bitstream -logic_location_file <design>.bit
             |#         write_verilog -force -mode funcsim -cell <path>/target target_funcsim.v""".stripMargin
      )

    newChannels += FameChannelRecord(
      name = s"${clockChPrefix}_sink",
      direction = "Sink",
      kind = "ClockChannel",
      clockDomain = clockNames.mkString(","),
      portsJson = write(
        Vector(s"${clockChPrefix}_sink_valid", s"${clockChPrefix}_sink_ready") ++
          (if multiClock then clockPorts.map(cp => s"${clockChPrefix}_sink_bits_${cp.name}") else Vector.empty)
      )
    )

    // 11. Persist channels & XDC into FAME OM
    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        topName = topName,
        channels = (snap.channels ++ newChannels.toVector).distinctBy(_.name),
        xdcs = (snap.xdcs ++ newXdcs.toVector).distinct
      )
    }
end Fame1TransformPass

object Fame1TransformPass:
  val PlatformOptionName:    String = "FamePlatform"
  val CaseXilinxFpga:        String = "XilinxFpga"
  val CaseSimulation:        String = "Simulation"
  val AbstractClockGateName: String = "AbstractClockGate"
  val XilinxBufgceName:      String = "BUFGCE"
  val AbstractIcapStubName:  String = "AbstractIcapStub"
  val XilinxIcape3Name:      String = "ICAPE3"

  /** Behavioral RTL simulation model for `AbstractClockGate` (`@Simulation` case of `@FamePlatform`). */
  val abstractClockGateVerilog: String =
    """// SPDX-License-Identifier: Apache-2.0
      |`ifndef ABSTRACTCLOCKGATE
      |`define ABSTRACTCLOCKGATE
      |module AbstractClockGate (
      |  input  wire I,
      |  input  wire CE,
      |  output wire O
      |);
      |  reg enable_latched;
      |  always @(I or CE) begin
      |    if (!I) enable_latched <= CE;
      |  end
      |  assign O = I & enable_latched;
      |endmodule
      |`endif
      |""".stripMargin

  /** Behavioral RTL simulation stub for `AbstractIcapStub` (`@Simulation` case of `@FamePlatform`). */
  val abstractIcapStubVerilog: String =
    """// SPDX-License-Identifier: Apache-2.0
      |`ifndef ABSTRACTICAPSTUB
      |`define ABSTRACTICAPSTUB
      |module AbstractIcapStub (
      |  input  wire        CLK,
      |  input  wire        CSIB,
      |  input  wire [31:0] I,
      |  input  wire        RDWRB,
      |  output wire        AVAIL,
      |  output wire [31:0] O,
      |  output wire        PRDONE,
      |  output wire        PRERROR
      |);
      |  assign AVAIL   = 1'b1;
      |  assign O       = 32'h0000_0000;
      |  assign PRDONE  = 1'b1;
      |  assign PRERROR = 1'b0;
      |endmodule
      |`endif
      |""".stripMargin
end Fame1TransformPass
