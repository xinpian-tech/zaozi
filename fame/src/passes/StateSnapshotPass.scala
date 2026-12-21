// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.*
import me.jiuyang.zaozi.fame.om.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlDirection, TypeApi as FirrtlTypeApi, given}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{RegResetType, WhenApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type, Value, given}
import upickle.default.{read, write, ReadWriter}

import java.lang.foreign.Arena

/** Pure MLIR `ExternalPass` enabling Zoomie-style FPGA state capture + simulator-agnostic waveform replay:
  *
  *   1. **FF / LUTRAM / SRL (`firrtl.reg`, `firrtl.regreset`)**: Zero-area hardware footprint — inventories every state
  *      register inside the DUT subtree into FAME OM (`@FameStateElement`) for `ICAPE3` + Vivado `.ll` readback
  *      capture, and optionally marks each register with `DontTouchAnnotation` to guarantee 1:1 `.ll` alignment.
  *   2. **All `firrtl.mem` (BRAM + URAM unified)**: Inserts a non-destructive **Freeze-Mode Readout Bypass
  *      (`FameMemDrain`)** reusing an existing read/read-write port (0 extra BRAM/URAM ports, 0 extra memory blocks)
  *      clocked by a dedicated FAME-1 `BUFGCE` (`fame_mem_drain_clk`), write-protected by `!fame_mem_drain_en`, and
  *      chunked into a fixed-width (`memDrainChunkBits`, default 64-bit) cross-hierarchy drain bus routed cleanly up to
  *      `Top` for `Fame1TransformPass` to connect to the Host-domain `FameSnapshotBridge`.
  *
  * Fully toggleable via `GoldenGateConfig` (`enableStateSnapshot`, `preserveStateDontTouch`, `enableMemFreezeDrain`,
  * `enableIcapBridge`).
  */
final class StateSnapshotPass(
  preserveStateDontTouch: Boolean = true,
  enableMemFreezeDrain:   Boolean = true,
  enableIcapBridge:       Boolean = true,
  memDrainChunkBits:      Int = 64,
  dutModuleName:          Option[String] = None)
    extends ZaoziFirrtlPass:
  val passName:        String = "StateSnapshot"
  val passArgument:    String = "fame-state-snapshot"
  val passDescription: String =
    "Inventory DUT state registers for ICAPE3 + .ll readback and insert unified Freeze-Mode readout drain for all firrtl.mem"

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val graph  = InstanceGraph.build(circuit)
    val omSnap = FameOm.readFromCircuit(circuit)
    val dut    = dutModuleName
      .orElse(Option.when(omSnap.dutName.nonEmpty)(omSnap.dutName))
      .getOrElse(graph.topName)

    if !graph.moduleByName.contains(dut) then
      throw new IllegalStateException(s"StateSnapshotPass: DUT module '$dut' not found in circuit")

    // Exclude auto-generated external observation modules (LTL monitors & Telemetry slots) from DUT state inventory
    def isExternalObsMod(modName: String): Boolean =
      graph.moduleByName.get(modName).exists { m =>
        !m.getDiscardableAttributeByName(FameOm.AttrTelemetrySlot).isNull ||
        modName.startsWith("FameLtlMonitor_")
      }

    // Enumerate every hierarchical instance path under `topName` that belongs to `dut`'s subtree
    val dutPathsByMod = mutable.HashMap.empty[String, mutable.ArrayBuffer[String]]
    val dutModOrder   = mutable.ArrayBuffer.empty[String]
    val seenDutMod    = mutable.HashSet.empty[String]

    def walkInstances(modName: String, pathSteps: Vector[FirrtlIrUtils.InstancePathStep], insideDut: Boolean): Unit =
      val inSub = insideDut || modName == dut
      if inSub && !isExternalObsMod(modName) then
        dutPathsByMod.getOrElseUpdate(modName, mutable.ArrayBuffer.empty) +=
          FirrtlIrUtils.formatInstancePath(graph.topName, pathSteps)
        if seenDutMod.add(modName) then dutModOrder += modName
      graph.moduleByName.get(modName).foreach { modOp =>
        if modOp.getName.str == "firrtl.module" then
          for (instOp, step) <- graph.indexedInstancesIn(modOp) do
            for calleeMod <- FirrtlIrUtils.instanceTargetModules(instOp).distinct do
              if graph.moduleByName.contains(calleeMod) && !isExternalObsMod(calleeMod) then
                walkInstances(calleeMod, pathSteps :+ step, inSub)
      }

    walkInstances(graph.topName, Vector.empty, insideDut = false)

    // 0. Read-only pre-flight check (ZERO IR mutation!):
    //    0a. Reject shared modules instantiated both inside and outside DUT if they carry registers or memories
    //        that StateSnapshotPass would mutate (DontTouchAnnotation or memory drain ports).
    //    0b. Reject unlowered CHIRRTL memories (`chirrtl.seqmem`/`chirrtl.combmem`/`chirrtl.memoryport`).
    //    0c. Validate all DUT `firrtl.mem` ops (including nested inside `when`/`layerblock`) and strict clock tracing.
    val outsideDutMods = graph.modulesInstantiatedOutside(dut)
    val seenPreMod     = mutable.HashSet.empty[String]
    for modName <- dutModOrder if seenPreMod.add(modName) do
      val mod     = graph.moduleByName(modName)
      val allOps  = FirrtlIrUtils.walkPreOrder(mod)
      val hasRegs = allOps.exists(op => op.getName.str == "firrtl.reg" || op.getName.str == "firrtl.regreset")
      val memOps  = allOps.filter(_.getName.str == "firrtl.mem")
      val chirOps = allOps.filter { op =>
        val k = op.getName.str
        k == "chirrtl.seqmem" || k == "chirrtl.combmem" || k == "chirrtl.memoryport"
      }
      if chirOps.nonEmpty && enableMemFreezeDrain then
        throw new IllegalStateException(
          s"StateSnapshotPass ($modName): unlowered CHIRRTL op '${chirOps.head.getName.str}' inside DUT; lower CHIRRTL memories (LowerCHIRRTL) before StateSnapshotPass"
        )
      if modName != dut && outsideDutMods.contains(modName) &&
        ((preserveStateDontTouch && hasRegs) || (enableMemFreezeDrain && memOps.nonEmpty))
      then
        throw new IllegalStateException(
          s"StateSnapshotPass ($modName): module '$modName' is instantiated both inside DUT subtree '$dut' and outside it; " +
            s"mutating registers or memory drain ports on a shared module definition would corrupt outside-DUT instances (specialize the module definition)"
        )
      if enableMemFreezeDrain then
        for memOp <- memOps do
          val nameA    = memOp.getInherentAttributeByName("name")
          val mName    = if !nameA.isNull && nameA.isString then nameA.stringAttrGetValue else "mem"
          if FirrtlIrUtils.enclosingLayerPath(memOp).nonEmpty then
            throw new IllegalStateException(
              s"StateSnapshotPass: firrtl.mem '$mName' in module '$modName' sits inside a firrtl.layerblock and cannot be wired onto the outer Freeze-Mode drain bus"
            )
          val numPorts = memOp.getNumResults.toInt
          val hasRead  = (0 until numPorts).exists { pIdx =>
            val pTpe     = memOp.getResult(pIdx.toLong).getType
            val hasWmode = FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmode").isDefined
            val hasRdata = FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "rdata").isDefined
            val hasMask  =
              FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "mask").isDefined ||
                FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmask").isDefined
            (!hasWmode && !hasMask && FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "data").isDefined) ||
            (hasWmode && hasRdata)
          }
          if !hasRead then
            throw new IllegalStateException(
              s"StateSnapshotPass: firrtl.mem '$mName' in module '$modName' has no read or read-write port for Freeze-Mode drain"
            )
          // Strict clock preflight applies unconditionally (both single-clock and multi-clock modules) so gated or
          // derived clocks driving any memory port are rejected cleanly before IR mutation.
          for pIdx <- 0 until numPorts do
            val clkDrv = findPortSubfieldDriver(mod, memOp.getResult(pIdx.toLong), "clk")
            val traced = clkDrv.flatMap(v => FirrtlIrUtils.traceLocalClockPortNameStrict(mod, v))
            if traced.isEmpty then
              throw new IllegalStateException(
                s"StateSnapshotPass: firrtl.mem '$mName' port $pIdx in module '$modName' has an untraceable or derived clock driver"
              )

    // Pre-flight check memory-bearing child instances across the full module hierarchy (no layerblock-nested child
    // instances driving outer drain wires, and every memory clock traces strictly through every instance boundary).
    if enableMemFreezeDrain then
      val preHasMem = mutable.HashMap.empty[String, Boolean]
      val preClks   = mutable.HashMap.empty[String, Vector[String]]
      for modOp <- graph.postorderModules do
        val mName    = FirrtlIrUtils.moduleName(modOp)
        val inDut    = seenDutMod.contains(mName)
        val local    =
          if inDut && !isExternalObsMod(mName) then
            FirrtlIrUtils.walkPreOrder(modOp).filter(_.getName.str == "firrtl.mem").map(inspectMemOp(modOp, _))
          else Vector.empty
        val clkSet   = mutable.LinkedHashSet.empty[String]
        local.foreach(_.portLocalClks.foreach(clkSet += _))
        var anyChild = false
        for instOp <- graph.instancesIn(modOp) do
          val memTargets = FirrtlIrUtils
            .instanceTargetModules(instOp)
            .filter(c => preHasMem.getOrElse(c, false) && !isExternalObsMod(c))
          if memTargets.nonEmpty then
            anyChild = true
            if FirrtlIrUtils.enclosingLayerPath(instOp).nonEmpty then
              val iNameA = instOp.getInherentAttributeByName("name")
              val iName  = if !iNameA.isNull && iNameA.isString then iNameA.stringAttrGetValue else "inst"
              throw new IllegalStateException(
                s"StateSnapshotPass: memory-bearing instance '$iName' in module '$mName' sits inside a firrtl.layerblock and cannot drive the outer Freeze-Mode drain bus"
              )
            for callee <- memTargets; cClk <- preClks.getOrElse(callee, Vector.empty) do
              val parentClk = findInstanceClockParentPort(modOp, instOp, cClk).getOrElse(
                throw new IllegalStateException(
                  s"StateSnapshotPass: memory clock '$cClk' on child module '$callee' instantiated in '$mName' cannot be strictly traced to a parent clock port"
                )
              )
              clkSet += parentClk
        preHasMem(mName) = local.nonEmpty || anyChild
        if local.nonEmpty || anyChild then preClks(mName) = clkSet.toVector

    // 1. Inventory all FF / LUTRAM registers (`firrtl.reg` / `firrtl.regreset`) inside DUT subtree
    val stateRecs = mutable.ArrayBuffer.empty[FameStateElementRecord]
    var nextStId  = omSnap.stateElements.map(_.id).maxOption.map(_ + 1).getOrElse(0)

    for modName <- dutModOrder do
      val mod   = graph.moduleByName(modName)
      val paths = dutPathsByMod(modName).toVector
      for op <- FirrtlIrUtils.walkPreOrder(mod) do
        val opName = op.getName.str
        if opName == "firrtl.reg" || opName == "firrtl.regreset" then
          val regNameA = op.getInherentAttributeByName("name")
          val regName  = if !regNameA.isNull && regNameA.isString then regNameA.stringAttrGetValue else s"reg_$nextStId"
          val resType  = op.getResult(0).getType
          val bitWidth = math.max(1, resType.getBitWidth(ignoreFlip = true).toInt)
          val kind     = if resType.isVector then "LUTRAM" else "FF"
          val clkDom   = FirrtlIrUtils.traceLocalClockPortName(mod, op.getOperand(0)).getOrElse("clock")

          if preserveStateDontTouch then FirrtlIrUtils.addDontTouchAnnotation(op)

          for instPath <- paths do
            stateRecs += FameStateElementRecord(
              id = nextStId,
              kind = kind,
              moduleName = modName,
              instancePath = instPath,
              signalName = regName,
              width = bitWidth,
              clockDomain = clkDom,
              dontTouch = preserveStateDontTouch
            )
            nextStId += 1

    // 2. Unified Freeze-Mode readout bypass for ALL `firrtl.mem` (BRAM + URAM) in DUT subtree
    val memRecs  = mutable.ArrayBuffer.empty[FameMemDrainRecord]
    val drainCfg =
      if enableMemFreezeDrain then instrumentAllMemories(circuit, graph, dut, isExternalObsMod, memRecs)
      else None

    val manifest = StateSnapshotPass.SnapshotIrManifest(
      enabled = true,
      enableIcapBridge = enableIcapBridge,
      hasMemDrain = drainCfg.isDefined,
      memCount = drainCfg.map(_.memCount).getOrElse(0),
      selBits = drainCfg.map(_.selBits).getOrElse(1),
      addrBits = drainCfg.map(_.addrBits).getOrElse(1),
      wordBits = drainCfg.map(_.wordBits).getOrElse(1),
      chunkBits = memDrainChunkBits,
      preserveStateDontTouch = preserveStateDontTouch,
      drainPortNames = drainCfg.map(_.portNames).getOrElse(Map.empty),
      drainClkDomains = drainCfg.map(_.clkDomains).getOrElse(Map.empty)
    )
    circuit.setDiscardableAttributeByName(FameOm.AttrSnapshotCfgJson, write(manifest).stringAttrGet)

    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        stateElements = (snap.stateElements ++ stateRecs.toVector).distinctBy(r => (r.instancePath, r.signalName)),
        memDrains = (snap.memDrains ++ memRecs.toVector).distinctBy(r => (r.instancePath, r.memName))
      )
    }

  private final case class MemInfo(
    op:            Operation,
    memName:       String,
    depth:         Int,
    dataWidth:     Int,
    addrBits:      Int,
    readLatency:   Int,
    clockDomain:   String,
    portLocalClks: Vector[String])

  private final case class DrainBusParams(
    memCount:   Int,
    selBits:    Int,
    addrBits:   Int,
    wordBits:   Int,
    portNames:  Map[String, String],
    clkDomains: Map[String, String])

  private def inspectMemOp(
    mod:   Operation,
    memOp: Operation
  )(
    using Arena,
    Context
  ): MemInfo =
    val nameA      = memOp.getInherentAttributeByName("name")
    val mName      = if !nameA.isNull && nameA.isString then nameA.stringAttrGetValue else "mem"
    val depth      = FirrtlIrUtils.readIntegerAttr(memOp.getInherentAttributeByName("depth")).getOrElse(1L).toInt
    val rLat       = FirrtlIrUtils.readIntegerAttr(memOp.getInherentAttributeByName("readLatency")).getOrElse(1L).toInt
    val defaultClk = FirrtlIrUtils
      .readPorts(mod)
      .find(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
      .map(_.name)
      .getOrElse("clock")

    // Extract data field width from the first port's bundle type (`data` or `rdata` or `wdata`)
    val p0Type = memOp.getResult(0).getType
    val dIdx   =
      Seq("data", "rdata", "wdata").view.flatMap(FirrtlIrUtils.bundleFieldIndexOpt(p0Type, _)).headOption.getOrElse(0)
    val dType  = p0Type.getBundleFieldByIndex(dIdx).getType
    val dWidth = math.max(1, dType.getBitWidth(ignoreFlip = true).toInt)
    val aBits  = math.max(1, StateSnapshotPass.log2Ceil(math.max(2, depth)))

    // Trace each port's clock driver across the entire module (including nested `firrtl.when` blocks)
    val portClks = Vector.tabulate(memOp.getNumResults.toInt) { pIdx =>
      findPortSubfieldDriver(mod, memOp.getResult(pIdx.toLong), "clk")
        .flatMap(v => FirrtlIrUtils.traceLocalClockPortName(mod, v))
        .getOrElse(defaultClk)
    }
    val clkDom   = portClks.headOption.getOrElse(defaultClk)

    MemInfo(memOp, mName, depth, dWidth, aBits, rLat, clkDom, portClks)

  private def findPortSubfieldDriver(
    mod:       Operation,
    portVal:   Value,
    fieldName: String
  )(
    using Arena
  ): Option[Value] =
    val bTpe = portVal.getType
    FirrtlIrUtils.bundleFieldIndexOpt(bTpe, fieldName).flatMap { fIdx =>
      val pKey   = FirrtlIrUtils.valueKey(portVal)
      val allOps = FirrtlIrUtils.walkPreOrder(mod)
      val sfKeys = allOps.filter { op =>
        op.getName.str == "firrtl.subfield" &&
        FirrtlIrUtils.valueKey(op.getOperand(0)) == pKey &&
        FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).contains(fIdx.toLong)
      }.map(op => FirrtlIrUtils.valueKey(op.getResult(0))).toSet
      allOps.collect {
        case c
            if (c.getName.str == "firrtl.matchingconnect" || c.getName.str == "firrtl.connect") &&
              sfKeys.contains(FirrtlIrUtils.valueKey(c.getOperand(0))) =>
          c.getOperand(1)
      }.lastOption
    }

  /** Finds the parent module's local clock port driving child instance `instOp`'s input clock port `calleeClkName`. */
  private def findInstanceClockParentPort(
    parentMod:     Operation,
    instOp:        Operation,
    calleeClkName: String
  )(
    using Arena,
    Context
  ): Option[String] =
    val iPorts = FirrtlIrUtils.readInstancePorts(instOp)
    iPorts.find(_.name == calleeClkName).flatMap { p =>
      val pKey   = FirrtlIrUtils.valueKey(instOp.getResult(p.index.toLong))
      val allOps = FirrtlIrUtils.walkPreOrder(parentMod)
      allOps.collect {
        case c
            if (c.getName.str == "firrtl.matchingconnect" || c.getName.str == "firrtl.connect") &&
              FirrtlIrUtils.valueKey(c.getOperand(0)) == pKey =>
          c.getOperand(1)
      }.lastOption.flatMap(v => FirrtlIrUtils.traceLocalClockPortNameStrict(parentMod, v))
    }

  /** Rewrites all `firrtl.mem` instances in the DUT subtree to attach a unified Freeze-Mode readout bus. */
  private def instrumentAllMemories(
    circuit:          Operation,
    graph:            InstanceGraph,
    dutName:          String,
    isExternalObsMod: String => Boolean,
    outRecords:       mutable.ArrayBuffer[FameMemDrainRecord]
  )(
    using Arena,
    Context
  ): Option[DrainBusParams] =
    // 1. Scan local memories per module inside DUT subtree (postorder)
    val dutSubtreeSet = mutable.HashSet.empty[String]
    def collectDutMods(m: String, inDut: Boolean): Unit =
      val active = inDut || m == dutName
      if active && !isExternalObsMod(m) then dutSubtreeSet += m
      for (_, calleeMod) <- graph.childrenOf.getOrElse(m, Vector.empty) do
        if graph.moduleByName.contains(calleeMod) && !isExternalObsMod(calleeMod) then collectDutMods(calleeMod, active)
    collectDutMods(graph.topName, inDut = false)

    val localMemsByMod = mutable.HashMap.empty[String, Vector[MemInfo]]
    for modName <- dutSubtreeSet do
      val mod  = graph.moduleByName(modName)
      val mems = FirrtlIrUtils
        .walkPreOrder(mod)
        .filter(_.getName.str == "firrtl.mem")
        .map(inspectMemOp(mod, _))
      if mems.nonEmpty then localMemsByMod(modName) = mems

    if localMemsByMod.isEmpty then return None

    // 2. Compute subtree memory counts bottom-up from Top (handling both `firrtl.instance` and `firrtl.instance_choice`)
    val postorder  = graph.subtreePostorderModules(graph.topName).map(FirrtlIrUtils.moduleName)
    val totalCount = mutable.HashMap.empty[String, Int]
    for modName <- postorder do
      val mod      = graph.moduleByName(modName)
      val ownCnt   = localMemsByMod.getOrElse(modName, Vector.empty).size
      var childCnt = 0
      for instOp <- graph.instancesIn(mod) do
        val targets = FirrtlIrUtils
          .instanceTargetModules(instOp)
          .distinct
          .filter(c => graph.moduleByName.contains(c) && !isExternalObsMod(c))
        if instOp.getName.str == "firrtl.instance_choice" then
          val cnts = targets.map(c => totalCount.getOrElse(c, 0))
          if cnts.exists(_ > 0) then
            if cnts.distinct.size > 1 then
              throw new IllegalStateException(
                s"StateSnapshotPass ($modName): firrtl.instance_choice '${instOp
                    .getInherentAttributeByName("name")
                    .stringAttrGetValue}' has mismatched memory counts across target modules ${targets.mkString(", ")}"
              )
            childCnt += cnts.head
        else targets.headOption.foreach(c => childCnt += totalCount.getOrElse(c, 0))
      totalCount(modName) = ownCnt + childCnt

    val grandTotal = totalCount.getOrElse(graph.topName, 0)
    if grandTotal == 0 then return None

    // 2b. Bottom-up: compute the ordered set of local clock port names feeding memories in each module's subtree.
    //     This allows multi-clock designs (and shared leaf modules instantiated under different clocks!) to receive
    //     a dedicated per-domain Freeze-Mode drain clock buffer so normal-mode clocking stays 100% isolated per domain!
    val modMemClks = mutable.HashMap.empty[String, Vector[String]]
    for modName <- postorder if totalCount.getOrElse(modName, 0) > 0 do
      val mod           = graph.moduleByName(modName)
      val modClkPorts   = FirrtlIrUtils.readPorts(mod).filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
      val primaryModClk = modClkPorts.headOption.map(_.name).getOrElse("clock")
      val clks          = mutable.LinkedHashSet.empty[String]
      for m <- localMemsByMod.getOrElse(modName, Vector.empty); ck <- m.portLocalClks do clks += ck
      for instOp <- graph.instancesIn(mod) do
        for callee <- FirrtlIrUtils.instanceTargetModules(instOp).distinct do
          if totalCount.getOrElse(callee, 0) > 0 && !isExternalObsMod(callee) then
            for cClk <- modMemClks.getOrElse(callee, Vector.empty) do
              val pClk = findInstanceClockParentPort(mod, instOp, cClk).getOrElse(primaryModClk)
              clks += pClk
      if clks.isEmpty then clks += primaryModClk
      val ordered       =
        if clks.contains(primaryModClk) then primaryModClk +: clks.toVector.filterNot(_ == primaryModClk)
        else clks.toVector
      modMemClks(modName) = ordered

    // 3. Assign deterministic global IDs (matching the exact relative-offset scheme in hardware!) and emit OM records
    var maxAddrBits = 1
    var maxWords    = 1
    def emitRecordsRec(
      modName:       String,
      pathSteps:     Vector[FirrtlIrUtils.InstancePathStep],
      baseId:        Int,
      localToTopClk: Map[String, String]
    ): Int =
      var cursor   = baseId
      val instPath = FirrtlIrUtils.formatInstancePath(graph.topName, pathSteps)
      for m <- localMemsByMod.getOrElse(modName, Vector.empty) do
        val words = math.max(1, (m.dataWidth + memDrainChunkBits - 1) / memDrainChunkBits)
        maxAddrBits = math.max(maxAddrBits, m.addrBits)
        maxWords = math.max(maxWords, words)
        outRecords += FameMemDrainRecord(
          id = cursor,
          moduleName = modName,
          instancePath = instPath,
          memName = m.memName,
          depth = m.depth,
          width = m.dataWidth,
          chunkBits = memDrainChunkBits,
          wordsPerEntry = words,
          readLatency = m.readLatency,
          clockDomain = localToTopClk.getOrElse(m.clockDomain, m.clockDomain)
        )
        cursor += 1
      graph.moduleByName.get(modName).foreach { modOp =>
        if modOp.getName.str == "firrtl.module" then
          for (instOp, step) <- graph.indexedInstancesIn(modOp) do
            val targets = FirrtlIrUtils
              .instanceTargetModules(instOp)
              .distinct
              .filter(c => totalCount.getOrElse(c, 0) > 0 && !isExternalObsMod(c))
            targets.headOption.foreach { calleeMod =>
              val calleeMap = modMemClks
                .getOrElse(calleeMod, Vector.empty)
                .map { cClk =>
                  val pClk = findInstanceClockParentPort(modOp, instOp, cClk).getOrElse(cClk)
                  cClk -> localToTopClk.getOrElse(pClk, pClk)
                }
                .toMap
              cursor = emitRecordsRec(calleeMod, pathSteps :+ step, cursor, calleeMap)
            }
      }
      cursor
    val topClkIdMap = modMemClks.getOrElse(graph.topName, Vector.empty).map(c => c -> c).toMap
    emitRecordsRec(graph.topName, Vector.empty, 0, topClkIdMap)

    val selBits  = math.max(1, StateSnapshotPass.log2Ceil(math.max(2, grandTotal)))
    val addrBits = maxAddrBits
    val wordBits = math.max(1, StateSnapshotPass.log2Ceil(math.max(2, maxWords)))

    val loc      = FirrtlIrUtils.unknownLoc
    val clkType  = summon[FirrtlTypeApi].getClock
    val u1Type   = 1.getUInt
    val selType  = selBits.getUInt
    val addrType = addrBits.getUInt
    val wordType = wordBits.getUInt
    val dataType = memDrainChunkBits.getUInt

    // Reserve collision-free drain port names across all modules in the circuit and record provenance in manifest
    val existingPortNames = FirrtlIrUtils.allModules(circuit).flatMap(FirrtlIrUtils.readPorts(_).map(_.name)).toSet
    val allExtraClkSfx    = modMemClks.values.flatMap(_.tail).map(FirrtlIrUtils.sanitizeIdentFragment).toSet
    def drainNamesFor(pfx: String):                                             Map[String, String] = Map(
      "clk"    -> s"${pfx}_clk",
      "rst"    -> s"${pfx}_rst",
      "en"     -> s"${pfx}_en",
      "active" -> s"${pfx}_active",
      "sel"    -> s"${pfx}_sel",
      "addr"   -> s"${pfx}_addr",
      "word"   -> s"${pfx}_word",
      "we"     -> s"${pfx}_we",
      "wdata"  -> s"${pfx}_wdata",
      "data"   -> s"${pfx}_data"
    )
    def clkPortNameFor(pfx: String, modClks: Vector[String], localClk: String): String              =
      if modClks.headOption.contains(localClk) then s"${pfx}_clk"
      else s"${pfx}_clk_${FirrtlIrUtils.sanitizeIdentFragment(localClk)}"

    var drainPrefix = "fame_mem_drain"
    var pfxIdx      = 0
    while drainNamesFor(drainPrefix).values.exists(existingPortNames.contains) ||
      allExtraClkSfx.exists(sfx => existingPortNames.contains(s"${drainPrefix}_clk_$sfx"))
    do
      drainPrefix = s"fame_mem_drain_$pfxIdx"
      pfxIdx += 1
    val dNames      = drainNamesFor(drainPrefix)

    // 4. Bottom-up: append Freeze-Mode drain ports to every module with totalCount > 0 and wire local mems + children
    for modName <- postorder if totalCount.getOrElse(modName, 0) > 0 do
      val mod     = graph.moduleByName(modName)
      val body    = FirrtlIrUtils.moduleBody(mod)
      val isTop   = modName == graph.topName
      val modNs   = ModuleNamespace.fromModule(mod)
      val modClks = modMemClks(modName)

      val drainClkByLocalClk = mutable.LinkedHashMap.empty[String, Value]
      for ck <- modClks do
        val pName = clkPortNameFor(drainPrefix, modClks, ck)
        drainClkByLocalClk(ck) = FirrtlIrUtils.appendPortToModule(mod, pName, clkType, FirrtlDirection.In, loc)
      val pClk               = drainClkByLocalClk(modClks.head)
      val pRst               = FirrtlIrUtils.appendPortToModule(mod, dNames("rst"), u1Type, FirrtlDirection.In, loc)
      val pEn                = FirrtlIrUtils.appendPortToModule(mod, dNames("en"), u1Type, FirrtlDirection.In, loc)
      val pActive            =
        if isTop then pEn
        else FirrtlIrUtils.appendPortToModule(mod, dNames("active"), u1Type, FirrtlDirection.In, loc)
      val pSel               =
        FirrtlIrUtils.appendPortToModule(mod, dNames("sel"), selType, FirrtlDirection.In, loc)
      val pAddr              =
        FirrtlIrUtils.appendPortToModule(mod, dNames("addr"), addrType, FirrtlDirection.In, loc)
      val pWord              =
        FirrtlIrUtils.appendPortToModule(mod, dNames("word"), wordType, FirrtlDirection.In, loc)
      val pWe                =
        FirrtlIrUtils.appendPortToModule(mod, dNames("we"), u1Type, FirrtlDirection.In, loc)
      val pWdata             =
        FirrtlIrUtils.appendPortToModule(mod, dNames("wdata"), dataType, FirrtlDirection.In, loc)
      val pData              =
        FirrtlIrUtils.appendPortToModule(mod, dNames("data"), dataType, FirrtlDirection.Out, loc)

      val zeroChunk = FirrtlIrUtils.emitConstUInt(body, memDrainChunkBits, 0, loc)
      val dataTerms = mutable.ArrayBuffer.empty[Value]
      var relOffset = 0

      val bodyPtr = org.llvm.mlir.MlirBlock.ptr(body.segment).address
      def topLevelAncestorInBody(op: Operation): Option[Operation] =
        if org.llvm.mlir.MlirBlock.ptr(op.getBlock.segment).address == bodyPtr then None
        else
          var anc = op
          while !anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address != bodyPtr do
            anc = anc.getParentOperation
          Option.when(!anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address == bodyPtr)(anc)

      // 4a. Instrument every local `firrtl.mem` in `mod` (bidirectional Freeze-Mode Drain + Restore!)
      for mInfo <- localMemsByMod.getOrElse(modName, Vector.empty) do
        // Emit `mySel` & `myWr` BEFORE `mInfo.op` (or its top-level ancestor in `body` if nested inside `when`)
        val memDomAnc = topLevelAncestorInBody(mInfo.op)
        val beforeMem = Some(memDomAnc.getOrElse(mInfo.op))
        val myIdConst = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset, loc, before = beforeMem)
        val eqSel     = FirrtlIrUtils.emitEq(body, pSel, myIdConst, loc, before = beforeMem)
        val mySel     = FirrtlIrUtils.emitAnd(body, pActive, eqSel, loc, before = beforeMem)
        val myWr      = FirrtlIrUtils.emitAnd(body, mySel, pWe, loc, before = beforeMem)
        val chunkVal  = rewriteSingleMemForFreezeDrain(
          mod = mod,
          body = body,
          modNs = modNs,
          mInfo = mInfo,
          drainClkByLocalClk = drainClkByLocalClk.toMap,
          defaultDrainClk = pClk,
          drainRst = pRst,
          drainEn = pEn,
          mySel = mySel,
          myWr = myWr,
          drainAddr = pAddr,
          drainWord = pWord,
          drainWdata = pWdata,
          wordBits = wordBits,
          loc = loc,
          nestedAncOpt = memDomAnc
        )
        dataTerms += FirrtlIrUtils.emitMux(body, mySel, chunkVal, zeroChunk, loc)
        relOffset += 1

      // 4b. Rebuild child instances (including `firrtl.instance_choice` and instances nested inside `when`)
      //     that have totalCount > 0 to append the per-domain drain clock port(s) + bidirectional drain/restore ports
      val childInsts = graph.instancesIn(mod).filter { op =>
        FirrtlIrUtils
          .instanceTargetModules(op)
          .exists(callee => totalCount.getOrElse(callee, 0) > 0 && !isExternalObsMod(callee))
      }
      for instOp <- childInsts do
        val callee       = FirrtlIrUtils
          .instanceTargetModules(instOp)
          .find(c => totalCount.getOrElse(c, 0) > 0 && !isExternalObsMod(c))
          .get
        val childCnt     = totalCount(callee)
        val childClks    = modMemClks(callee)
        val instBlock    = instOp.getBlock
        val nestedAncOpt = topLevelAncestorInBody(instOp)
        val childClkInfo = childClks.map { cClk =>
          val cPortName = clkPortNameFor(drainPrefix, childClks, cClk)
          val parentClk = findInstanceClockParentPort(mod, instOp, cClk).getOrElse(modClks.head)
          val pClkVal   = drainClkByLocalClk.getOrElse(parentClk, pClk)
          (cPortName, pClkVal)
        }
        val extra        = childClkInfo.map { case (cPortName, _) => (cPortName, clkType, FirrtlDirection.In) } ++ Seq(
          (dNames("rst"), u1Type, FirrtlDirection.In),
          (dNames("en"), u1Type, FirrtlDirection.In),
          (dNames("active"), u1Type, FirrtlDirection.In),
          (dNames("sel"), selType, FirrtlDirection.In),
          (dNames("addr"), addrType, FirrtlDirection.In),
          (dNames("word"), wordType, FirrtlDirection.In),
          (dNames("we"), u1Type, FirrtlDirection.In),
          (dNames("wdata"), dataType, FirrtlDirection.In),
          (dNames("data"), dataType, FirrtlDirection.Out)
        )
        val oldNum       = instOp.getNumResults.toInt
        val newInst      = FirrtlIrUtils.rebuildInstanceWithAppendedPorts(instOp, extra)
        val nChildClks   = childClkInfo.size
        val cRst         = newInst.getResult((oldNum + nChildClks).toLong)
        val cEn          = newInst.getResult((oldNum + nChildClks + 1).toLong)
        val cActive      = newInst.getResult((oldNum + nChildClks + 2).toLong)
        val cSel         = newInst.getResult((oldNum + nChildClks + 3).toLong)
        val cAddr        = newInst.getResult((oldNum + nChildClks + 4).toLong)
        val cWord        = newInst.getResult((oldNum + nChildClks + 5).toLong)
        val cWe          = newInst.getResult((oldNum + nChildClks + 6).toLong)
        val cWdata       = newInst.getResult((oldNum + nChildClks + 7).toLong)
        val cData        = newInst.getResult((oldNum + nChildClks + 8).toLong)

        val domBefore = nestedAncOpt
        val loConst   = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset, loc, before = domBefore)
        val hiConst   = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset + childCnt - 1, loc, before = domBefore)
        val geLo      = FirrtlIrUtils.emitGeq(body, pSel, loConst, loc, before = domBefore)
        val leHi      = FirrtlIrUtils.emitGeq(body, hiConst, pSel, loc, before = domBefore)
        val inRange   = FirrtlIrUtils.emitAndAll(body, Seq(pActive, geLo, leHi), loc, before = domBefore)
        val subRaw    = FirrtlIrUtils.emitSub(body, pSel, loConst, loc, before = domBefore)
        val childSel  = FirrtlIrUtils.emitTail(body, subRaw, 1, loc, before = domBefore)

        for ((_, pClkVal), ci) <- childClkInfo.zipWithIndex do
          FirrtlIrUtils.emitConnect(instBlock, newInst.getResult((oldNum + ci).toLong), pClkVal, loc)
        FirrtlIrUtils.emitConnect(instBlock, cRst, pRst, loc)
        FirrtlIrUtils.emitConnect(instBlock, cEn, pEn, loc)
        FirrtlIrUtils.emitConnect(instBlock, cActive, inRange, loc)
        FirrtlIrUtils.emitConnect(instBlock, cSel, childSel, loc)
        FirrtlIrUtils.emitConnect(instBlock, cAddr, pAddr, loc)
        FirrtlIrUtils.emitConnect(instBlock, cWord, pWord, loc)
        FirrtlIrUtils.emitConnect(instBlock, cWe, pWe, loc)
        FirrtlIrUtils.emitConnect(instBlock, cWdata, pWdata, loc)
        val cDataInBody = nestedAncOpt match
          case None          => cData
          case Some(nestAnc) =>
            val w   = FirrtlIrUtils.emitWire(
              body,
              modNs.newName(s"_fame_md_out_$relOffset"),
              dataType,
              loc,
              before = Some(nestAnc)
            )
            val inv = FirrtlIrUtils.emitInvalidValue(body, dataType, loc, before = Some(nestAnc))
            FirrtlIrUtils.emitConnect(body, w, inv, loc, before = Some(nestAnc))
            FirrtlIrUtils.emitConnect(instBlock, w, cData, loc)
            w
        dataTerms += FirrtlIrUtils.emitMux(body, inRange, cDataInBody, zeroChunk, loc)

        relOffset += childCnt

      val combinedData =
        if dataTerms.isEmpty then zeroChunk
        else FirrtlIrUtils.emitOrAll(body, dataTerms.toSeq, loc)
      FirrtlIrUtils.emitConnect(body, pData, combinedData, loc)

    val topClks        = modMemClks(graph.topName)
    val topClkDomPorts = topClks.map(ck => ck -> clkPortNameFor(drainPrefix, topClks, ck)).toMap
    Some(DrainBusParams(grandTotal, selBits, addrBits, wordBits, dNames, topClkDomPorts))

  /** Rewrites a single `firrtl.mem` in place for bidirectional Freeze-Mode Snapshot (Drain + Restore):
    *   - Connects every port's `clk` (including connects nested inside `firrtl.when`) to its clock domain's
    *     `fame_mem_drain_clk` BUFGCE/BUFGCTRL;
    *   - Preserves all normal-mode user connects (top-level and nested `firrtl.when`) untouched, and appends trailing
    *     last-connect `firrtl.when %drainEn` & `firrtl.when %mySel` override blocks so: * All write / RW ports are 100%
    *     write-protected whenever `drainEn == 1`, even against `when`-nested writes; * The chosen write/RW port commits
    *     restored full-width words when `commitWrVal == 1` (driving `en`, `addr`, `wmode`, `data`/`wdata`,
    *     `mask`/`wmask` cleanly even for `1R+1RW` memories); * The chosen read/RW port streams out 64-bit chunks when
    *     `mySel == 1`.
    */
  private def rewriteSingleMemForFreezeDrain(
    mod:                Operation,
    body:               Block,
    modNs:              ModuleNamespace,
    mInfo:              MemInfo,
    drainClkByLocalClk: Map[String, Value],
    defaultDrainClk:    Value,
    drainRst:           Value,
    drainEn:            Value,
    mySel:              Value,
    myWr:               Value,
    drainAddr:          Value,
    drainWord:          Value,
    drainWdata:         Value,
    wordBits:           Int,
    loc:                Location,
    nestedAncOpt:       Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val memOp           = mInfo.op
    // If `firrtl.mem` is nested inside a `firrtl.when`, hoist `memOp` itself (0 operands) into module `body` right
    // before its top-level enclosing `when` ancestor. Every existing user connect inside the `when` remains dominated
    // by `memOp`, while freeze-mode `drainWhen` override and shadow-register logic live unconditionally in `body`!
    val hoistedFromWhen = nestedAncOpt.isDefined
    nestedAncOpt.foreach { nestAnc =>
      memOp.removeFromParent()
      body.insertOwnedOperationBefore(nestAnc, memOp)
    }
    val numPorts        = memOp.getNumResults.toInt
    val numWords        = math.max(1, (mInfo.dataWidth + memDrainChunkBits - 1) / memDrainChunkBits)
    val beforeOp        = Some(memOp)

    // Replace every connect driving `subfield(portVal, "clk")` across ALL blocks in `mod` (including nested `when`).
    def replaceAllClkConnects(portVal: Value, targetClk: Value): Unit =
      val bTpe = portVal.getType
      FirrtlIrUtils.bundleFieldIndexOpt(bTpe, "clk").foreach { fIdx =>
        val pKey     = FirrtlIrUtils.valueKey(portVal)
        val allOps   = FirrtlIrUtils.walkPreOrder(mod)
        val sfKeys   = allOps.filter { op =>
          op.getName.str == "firrtl.subfield" &&
          FirrtlIrUtils.valueKey(op.getOperand(0)) == pKey &&
          FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).contains(fIdx.toLong)
        }
          .map(op => FirrtlIrUtils.valueKey(op.getResult(0)))
          .toSet
        val connects = allOps.filter { op =>
          (op.getName.str == "firrtl.matchingconnect" || op.getName.str == "firrtl.connect") &&
          sfKeys.contains(FirrtlIrUtils.valueKey(op.getOperand(0)))
        }
        if connects.nonEmpty then
          for conn <- connects do
            val dst = conn.getOperand(0)
            val blk = conn.getBlock
            FirrtlIrUtils.emitConnect(blk, dst, targetClk, loc, before = Some(conn))
            conn.removeFromParent()
            conn.destroy()
        else
          val sf = FirrtlIrUtils.emitSubfield(body, portVal, "clk", loc)
          FirrtlIrUtils.emitConnect(body, sf, targetClk, loc)
      }

    def fitAddrIn(blk: Block, targetW: Int, before: Option[Operation] = None): Value =
      val drainW = math.max(1, drainAddr.getType.getBitWidth(ignoreFlip = true).toInt)
      if targetW <= drainW then FirrtlIrUtils.emitBits(blk, drainAddr, targetW - 1, 0, loc, before = before)
      else
        val pad = FirrtlIrUtils.emitConstUInt(blk, targetW - drainW, 0, loc, before = before)
        FirrtlIrUtils.emitCat(blk, pad, drainAddr, loc, before = before)

    // Classify every port of `memOp`
    var chosenReadIdx:  Option[(Int, String)]                  = None // (portIdx, rdataFieldName)
    var chosenWriteIdx: Option[(Int, Boolean, String, String)] =
      None // (portIdx, isRW, dataFieldName, maskFieldName)

    val portKinds = (0 until numPorts).map { pIdx =>
      val pVal     = memOp.getResult(pIdx.toLong)
      val pTpe     = pVal.getType
      val hasWmode = FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmode").isDefined
      val hasRdata = FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "rdata").isDefined
      val hasMask  =
        FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "mask").isDefined ||
          FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmask").isDefined
      val isRead   = !hasWmode && !hasMask && FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "data").isDefined
      val isRW     = hasWmode && hasRdata
      val isWrite  = !hasWmode && hasMask

      if isRead && chosenReadIdx.forall(_._2 != "data") then chosenReadIdx = Some((pIdx, "data"))
      else if isRW && chosenReadIdx.isEmpty then chosenReadIdx = Some((pIdx, "rdata"))

      if isWrite && chosenWriteIdx.forall(_._2) then
        val mField = if FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "mask").isDefined then "mask" else "wmask"
        chosenWriteIdx = Some((pIdx, false, "data", mField))
      else if isRW && chosenWriteIdx.isEmpty then
        val mField = if FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmask").isDefined then "wmask" else "mask"
        chosenWriteIdx = Some((pIdx, true, "wdata", mField))

      (pIdx, pVal, isRead, isRW, isWrite)
    }

    val chosenWritePortIdx = chosenWriteIdx.map(_._1).getOrElse(-1)
    val writeDrainClk      =
      if chosenWritePortIdx >= 0 && chosenWritePortIdx < mInfo.portLocalClks.size then
        drainClkByLocalClk.getOrElse(mInfo.portLocalClks(chosenWritePortIdx), defaultDrainClk)
      else defaultDrainClk

    // Build Freeze-Mode restore commit enable & full-width write payload (staged if `numWords > 1`)
    val (commitWrVal, restoreFlatVal) =
      if chosenWriteIdx.isEmpty then (FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, before = beforeOp), drainWdata)
      else if numWords == 1 then
        val sliced =
          if mInfo.dataWidth == memDrainChunkBits then drainWdata
          else FirrtlIrUtils.emitBits(body, drainWdata, mInfo.dataWidth - 1, 0, loc, before = beforeOp)
        (myWr, sliced)
      else
        val stageRegs = (0 until numWords - 1).map { wIdx =>
          val r     = FirrtlIrUtils.emitReg(
            body,
            modNs.newName(s"fame_mem_wr_stage_${mInfo.memName}_$wIdx"),
            memDrainChunkBits.getUInt,
            writeDrainClk,
            loc = loc,
            before = beforeOp
          )
          val wC    = FirrtlIrUtils.emitConstUInt(body, wordBits, wIdx, loc, before = beforeOp)
          val hitW  = FirrtlIrUtils.emitAnd(
            body,
            myWr,
            FirrtlIrUtils.emitEq(body, drainWord, wC, loc, before = beforeOp),
            loc,
            before = beforeOp
          )
          val nextR = FirrtlIrUtils.emitMux(body, hitW, drainWdata, r, loc, before = beforeOp)
          FirrtlIrUtils.emitConnect(body, r, nextR, loc, before = beforeOp)
          r
        }
        val lastC     = FirrtlIrUtils.emitConstUInt(body, wordBits, numWords - 1, loc, before = beforeOp)
        val isLast    = FirrtlIrUtils.emitEq(body, drainWord, lastC, loc, before = beforeOp)
        val commit    = FirrtlIrUtils.emitAnd(body, myWr, isLast, loc, before = beforeOp)
        val topBits   = mInfo.dataWidth - (numWords - 1) * memDrainChunkBits
        val topSlice  =
          if topBits == memDrainChunkBits then drainWdata
          else FirrtlIrUtils.emitBits(body, drainWdata, topBits - 1, 0, loc, before = beforeOp)
        val fullFlat  = stageRegs.reverse.foldLeft(topSlice) { (hiAcc, loChunk) =>
          FirrtlIrUtils.emitCat(body, hiAcc, loChunk, loc, before = beforeOp)
        }
        (commit, fullFlat)

    def castRestoreDataIn(blk: Block, targetTpe: Type): Value =
      if targetTpe.isUInt then restoreFlatVal
      else FirrtlIrUtils.emitBitCast(blk, restoreFlatVal, targetTpe, loc)

    def emitAllOnesIn(blk: Block, tpe: Type): Value =
      val w     = math.max(1, tpe.getBitWidth(ignoreFlip = true).toInt)
      val onesU = FirrtlIrUtils.emitConstUInt(blk, w, (BigInt(1) << w) - 1, loc)
      if tpe.isUInt then onesU else FirrtlIrUtils.emitBitCast(blk, onesU, tpe, loc)

    // 1. Route every port's clock to its corresponding clock domain's `fame_mem_drain_clk`
    val portDrainClks = portKinds.map { case (pIdx, pVal, _, _, _) =>
      val portClk =
        if pIdx < mInfo.portLocalClks.size then drainClkByLocalClk.getOrElse(mInfo.portLocalClks(pIdx), defaultDrainClk)
        else defaultDrainClk
      replaceAllClkConnects(pVal, portClk)
      portClk
    }

    // If `memOp` was hoisted out of a `firrtl.when`, ensure every port has valid default drives in `body` right after
    // `memOp` (before the user `when`) so FIRRTL initialization is complete on paths where the user `when` is false!
    if hoistedFromWhen then
      val afterMemInit =
        val nxt = memOp.getNextInBlock
        if nxt.isNull then None else Some(nxt)
      val defZero1     = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, before = afterMemInit)
      for ((_, pVal, _, _, _), pClk) <- portKinds.zip(portDrainClks) do
        val pTpe = pVal.getType
        val nFld = pTpe.getBundleNumFields.toInt
        for fi <- 0 until nFld do
          val fld = pTpe.getBundleFieldByIndex(fi)
          if !fld.getIsFlip then
            val fName = fld.getName
            val fTpe  = fld.getType
            val sf    = FirrtlIrUtils.emitSubfield(body, pVal, fName, loc, before = afterMemInit)
            val initV =
              if fName == "clk" then pClk
              else if fName == "en" || fName == "wmode" then defZero1
              else FirrtlIrUtils.emitInvalidValue(body, fTpe, loc, before = afterMemInit)
            FirrtlIrUtils.emitConnect(body, sf, initV, loc, before = afterMemInit)

    val (readPortIdx, rdataField) = chosenReadIdx.getOrElse(
      throw new IllegalStateException(
        s"StateSnapshotPass: firrtl.mem '${mInfo.memName}' has no read or read-write port for Freeze-Mode drain"
      )
    )
    val rpVal                     = memOp.getResult(readPortIdx.toLong)
    val isChosenReadRw            = FirrtlIrUtils.bundleFieldIndexOpt(rpVal.getType, "wmode").isDefined
    val readDrainClk              =
      if readPortIdx < mInfo.portLocalClks.size then
        drainClkByLocalClk.getOrElse(mInfo.portLocalClks(readPortIdx), defaultDrainClk)
      else defaultDrainClk

    // Before adding our own `rawData` subfield or `drainWhen` override, collect all existing user
    // `subfield(rpVal, rdataField)` readers AND mirror existing `en`/`wmode` connects so `readLatency >= 1`
    // memories can shadow-preserve pre-freeze `rdata` across drain/resume without dominance or sink-read violations!
    val rpKey           = FirrtlIrUtils.valueKey(rpVal)
    val rdataFieldIdx   = FirrtlIrUtils.bundleFieldIndexOpt(rpVal.getType, rdataField).get
    val rdataFieldTpe   = rpVal.getType.getBundleFieldByIndex(rdataFieldIdx).getType
    val existingRdataSf = FirrtlIrUtils.walkPreOrder(mod).filter { op =>
      op.getName.str == "firrtl.subfield" &&
      FirrtlIrUtils.valueKey(op.getOperand(0)) == rpKey &&
      FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).contains(rdataFieldIdx.toLong)
    }

    val shadowWiresOpt: Option[(Value, Value, Option[Value])] =
      if mInfo.readLatency >= 1 && existingRdataSf.nonEmpty then
        val afterMem =
          val nxt = memOp.getNextInBlock
          if nxt.isNull then None else Some(nxt)
        val z1Init   = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, before = afterMem)
        val rdataW   = FirrtlIrUtils.emitWire(
          body,
          modNs.newName(s"fame_mem_rdata_muxed_${mInfo.memName}"),
          rdataFieldTpe,
          loc,
          before = afterMem
        )
        val uEnW     = FirrtlIrUtils.emitWire(
          body,
          modNs.newName(s"fame_mem_user_en_${mInfo.memName}"),
          1.getUInt,
          loc,
          before = afterMem
        )
        FirrtlIrUtils.emitConnect(body, uEnW, z1Init, loc, before = afterMem)
        val uWmodeW  =
          if isChosenReadRw then
            val wm = FirrtlIrUtils.emitWire(
              body,
              modNs.newName(s"fame_mem_user_wmode_${mInfo.memName}"),
              1.getUInt,
              loc,
              before = afterMem
            )
            FirrtlIrUtils.emitConnect(body, wm, z1Init, loc, before = afterMem)
            Some(wm)
          else None

        // Mirror every user connect to `rpVal.en` (and `rpVal.wmode` if RW) into our shadow wires inside the exact
        // same block/when so last-connect semantics track user reads accurately without reading sink subfields!
        val enFieldIdx    = FirrtlIrUtils.bundleFieldIndexOpt(rpVal.getType, "en").getOrElse(-1)
        val wmodeFieldIdx = FirrtlIrUtils.bundleFieldIndexOpt(rpVal.getType, "wmode").getOrElse(-1)
        val enSfKeys      = mutable.HashSet.empty[Long]
        val wmodeSfKeys   = mutable.HashSet.empty[Long]
        for op <- FirrtlIrUtils.walkPreOrder(mod) if op.getName.str == "firrtl.subfield" do
          if FirrtlIrUtils.valueKey(op.getOperand(0)) == rpKey then
            FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).foreach { fi =>
              if fi.toInt == enFieldIdx then enSfKeys += FirrtlIrUtils.valueKey(op.getResult(0))
              if fi.toInt == wmodeFieldIdx then wmodeSfKeys += FirrtlIrUtils.valueKey(op.getResult(0))
            }
        val mirrorTargets = mutable.ArrayBuffer.empty[(Operation, Value, Value)]
        for op <- FirrtlIrUtils.walkPreOrder(mod) do
          val nm = op.getName.str
          if (nm == "firrtl.connect" || nm == "firrtl.matchingconnect") && op.getNumOperands.toInt >= 2 then
            val dstKey = FirrtlIrUtils.valueKey(op.getOperand(0))
            val srcVal = op.getOperand(1)
            if enSfKeys.contains(dstKey) then mirrorTargets += ((op, uEnW, srcVal))
            else if wmodeSfKeys.contains(dstKey) then uWmodeW.foreach(wm => mirrorTargets += ((op, wm, srcVal)))
        for (connOp, dstWire, srcVal) <- mirrorTargets do
          val blk = connOp.getBlock
          FirrtlIrUtils.emitConnect(blk, dstWire, srcVal, loc, before = Some(connOp))

        // Redirect all existing user readers of `rpVal.<rdataField>` to `rdataW` (which dominates them all!)
        for sfOp <- existingRdataSf do sfOp.getResult(0).replaceAllUsesOfWith(rdataW)
        Some((rdataW, uEnW, uWmodeW))
      else None

    // 2. Append trailing `firrtl.when %drainEn` override block (last-connect semantics) unconditionally in `body` so
    //    normal-mode connects inside arbitrary user `firrtl.when` trees are preserved untouched when `drainEn == 0`
    //    and strictly overridden when `drainEn == 1` (disabling `en := 0` on ALL non-selected read/RW/write ports!).
    val drainWhen = summon[WhenApi].op(drainEn, loc)
    body.appendOwnedOperation(drainWhen.operation)
    val dwBlk     = drainWhen.condBlock
    val dwZero1   = FirrtlIrUtils.emitConstUInt(dwBlk, 1, 0, loc)
    val dwOne1    = FirrtlIrUtils.emitConstUInt(dwBlk, 1, 1, loc)

    for ((pIdx, pVal, isRead, isRW, isWrite), pClk) <- portKinds.zip(portDrainClks) do
      val sfClk = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "clk", loc)
      FirrtlIrUtils.emitConnect(dwBlk, sfClk, pClk, loc)
      if pIdx == chosenWritePortIdx then
        val (_, isChosenRw, wDataField, wMaskField) = chosenWriteIdx.get
        val addrFieldIdx                            = FirrtlIrUtils.bundleFieldIndexOpt(pVal.getType, "addr").get
        val addrW                                   =
          math.max(1, pVal.getType.getBundleFieldByIndex(addrFieldIdx).getType.getBitWidth(ignoreFlip = true).toInt)
        if !isChosenRw then
          val sfEn = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "en", loc)
          FirrtlIrUtils.emitConnect(dwBlk, sfEn, commitWrVal, loc)
        else
          val sfWmode = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "wmode", loc)
          val sfEn    = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "en", loc)
          FirrtlIrUtils.emitConnect(dwBlk, sfWmode, commitWrVal, loc)
          FirrtlIrUtils.emitConnect(dwBlk, sfEn, commitWrVal, loc)

        val wrWhen = summon[WhenApi].op(commitWrVal, loc)
        dwBlk.appendOwnedOperation(wrWhen.operation)
        val wrBlk  = wrWhen.condBlock
        val sfAddr = FirrtlIrUtils.emitSubfield(wrBlk, pVal, "addr", loc)
        FirrtlIrUtils.emitConnect(wrBlk, sfAddr, fitAddrIn(wrBlk, addrW), loc)
        val sfData = FirrtlIrUtils.emitSubfield(wrBlk, pVal, wDataField, loc)
        FirrtlIrUtils.emitConnect(wrBlk, sfData, castRestoreDataIn(wrBlk, sfData.getType), loc)
        val sfMask = FirrtlIrUtils.emitSubfield(wrBlk, pVal, wMaskField, loc)
        FirrtlIrUtils.emitConnect(wrBlk, sfMask, emitAllOnesIn(wrBlk, sfMask.getType), loc)
      else if isWrite then
        val sfEn = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "en", loc)
        FirrtlIrUtils.emitConnect(dwBlk, sfEn, dwZero1, loc)
      else if isRW then
        val sfWmode = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "wmode", loc)
        val sfEn    = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "en", loc)
        FirrtlIrUtils.emitConnect(dwBlk, sfWmode, dwZero1, loc)
        FirrtlIrUtils.emitConnect(dwBlk, sfEn, dwZero1, loc)
      else if isRead then
        val sfEn = FirrtlIrUtils.emitSubfield(dwBlk, pVal, "en", loc)
        FirrtlIrUtils.emitConnect(dwBlk, sfEn, dwZero1, loc)

    // 3. Append trailing `firrtl.when %mySel` read override on the chosen read/RW port
    val selWhen  = summon[WhenApi].op(mySel, loc)
    dwBlk.appendOwnedOperation(selWhen.operation)
    val swBlk    = selWhen.condBlock
    val rAddrIdx = FirrtlIrUtils.bundleFieldIndexOpt(rpVal.getType, "addr").get
    val rAddrW   =
      math.max(1, rpVal.getType.getBundleFieldByIndex(rAddrIdx).getType.getBitWidth(ignoreFlip = true).toInt)
    val sfREn    = FirrtlIrUtils.emitSubfield(swBlk, rpVal, "en", loc)
    val sfRAddr  = FirrtlIrUtils.emitSubfield(swBlk, rpVal, "addr", loc)
    FirrtlIrUtils.emitConnect(swBlk, sfREn, dwOne1, loc)
    FirrtlIrUtils.emitConnect(swBlk, sfRAddr, fitAddrIn(swBlk, rAddrW), loc)

    // Tap raw `rdata` for the drain mux AND (when `readLatency >= 1`) shadow-capture pre-freeze `rdata`:
    //   - Control registers (`startedReg`, `restoreVReg`, and `(L - 1)`-stage `readPipeRegs`) are AsyncReset to 0
    //     by `drainRst` (`hostReset`) so power-on / simulation start never sees X or bogus shadow data.
    //   - `capPreFreeze` is gated by `!restoreVReg` so a second freeze before any new user read preserves `savedRdata`
    //     instead of clobbering it with stale drain `rawData` from the prior freeze.
    //   - For `readLatency = L >= 2`, `restoreVReg` stays asserted until a post-resume user read completes all `L`
    //     pipeline cycles (`readCompleting`), preventing premature exposure of stale drain `rawData`.
    val rawData = FirrtlIrUtils.emitSubfield(body, rpVal, rdataField, loc)
    val rawTpe  = rawData.getType
    shadowWiresOpt.foreach { case (rdataW, uEnW, uWmodeWOpt) =>
      val zero1        = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
      val notDrainEn   = FirrtlIrUtils.emitNot(body, drainEn, loc)
      val startedReg   = FirrtlIrUtils.emitRegReset(
        body,
        modNs.newName(s"fame_mem_drain_started_${mInfo.memName}"),
        1.getUInt,
        readDrainClk,
        drainRst,
        zero1,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )
      val restoreVReg  = FirrtlIrUtils.emitRegReset(
        body,
        modNs.newName(s"fame_mem_rdata_hold_${mInfo.memName}"),
        1.getUInt,
        readDrainClk,
        drainRst,
        zero1,
        loc = loc,
        resetType = RegResetType.AsyncReset
      )
      val savedRdata   = FirrtlIrUtils.emitReg(
        body,
        modNs.newName(s"fame_mem_rdata_shadow_${mInfo.memName}"),
        rawTpe,
        readDrainClk,
        loc = loc
      )
      val notStarted   = FirrtlIrUtils.emitNot(body, startedReg, loc)
      val notRestoreV  = FirrtlIrUtils.emitNot(body, restoreVReg, loc)
      val capPreFreeze = FirrtlIrUtils.emitAndAll(body, Seq(drainEn, mySel, notStarted, notRestoreV), loc)
      val nextStarted  = FirrtlIrUtils.emitMux(
        body,
        drainEn,
        FirrtlIrUtils.emitOr(body, startedReg, mySel, loc),
        zero1,
        loc
      )
      FirrtlIrUtils.emitConnect(body, startedReg, nextStarted, loc)
      val nextSaved    = FirrtlIrUtils.emitMux(body, capPreFreeze, rawData, savedRdata, loc)
      FirrtlIrUtils.emitConnect(body, savedRdata, nextSaved, loc)

      val userReadEn     = uWmodeWOpt match
        case Some(uWmodeW) =>
          FirrtlIrUtils.emitAndAll(body, Seq(notDrainEn, uEnW, FirrtlIrUtils.emitNot(body, uWmodeW, loc)), loc)
        case None          =>
          FirrtlIrUtils.emitAnd(body, notDrainEn, uEnW, loc)
      val readCompleting =
        if mInfo.readLatency <= 1 then userReadEn
        else
          val pipeStages = (0 until (mInfo.readLatency - 1)).map { stIdx =>
            FirrtlIrUtils.emitRegReset(
              body,
              modNs.newName(s"fame_mem_rpipe_${mInfo.memName}_$stIdx"),
              1.getUInt,
              readDrainClk,
              drainRst,
              zero1,
              loc = loc,
              resetType = RegResetType.AsyncReset
            )
          }
          var prevStage  = userReadEn
          for stReg <- pipeStages do
            val nextSt = FirrtlIrUtils.emitMux(body, drainEn, zero1, prevStage, loc)
            FirrtlIrUtils.emitConnect(body, stReg, nextSt, loc)
            prevStage = stReg
          pipeStages.last
      val nextRestoreV   = FirrtlIrUtils.emitMux(
        body,
        drainEn,
        FirrtlIrUtils.emitOr(body, restoreVReg, mySel, loc),
        FirrtlIrUtils.emitMux(body, readCompleting, zero1, restoreVReg, loc),
        loc
      )
      FirrtlIrUtils.emitConnect(body, restoreVReg, nextRestoreV, loc)

      val useShadow = FirrtlIrUtils.emitAnd(body, notDrainEn, restoreVReg, loc)
      val userRdata = FirrtlIrUtils.emitMux(body, useShadow, savedRdata, rawData, loc)
      FirrtlIrUtils.emitConnect(body, rdataW, userRdata, loc)
    }

    val flatBits =
      if rawTpe.isUInt then rawData
      else if rawTpe.isSInt then FirrtlIrUtils.emitAsUInt(body, rawData, loc)
      else FirrtlIrUtils.emitBitCast(body, rawData, mInfo.dataWidth.getUInt, loc)

    val chunks = (0 until numWords).map { wIdx =>
      val lo  = wIdx * memDrainChunkBits
      val hi  = math.min(mInfo.dataWidth - 1, lo + memDrainChunkBits - 1)
      val raw = FirrtlIrUtils.emitBits(body, flatBits, hi, lo, loc)
      val w   = hi - lo + 1
      if w == memDrainChunkBits then raw
      else
        val pad = FirrtlIrUtils.emitConstUInt(body, memDrainChunkBits - w, 0, loc)
        FirrtlIrUtils.emitCat(body, pad, raw, loc)
    }

    if chunks.size == 1 then chunks.head
    else
      chunks.zipWithIndex.tail.foldLeft(chunks.head) { case (acc, (chunk, wIdx)) =>
        val wConst = FirrtlIrUtils.emitConstUInt(body, wordBits, wIdx, loc)
        val isWord = FirrtlIrUtils.emitEq(body, drainWord, wConst, loc)
        FirrtlIrUtils.emitMux(body, isWord, chunk, acc, loc)
      }
end StateSnapshotPass

object StateSnapshotPass:
  def log2Ceil(n: Int): Int =
    if n <= 1 then 0 else 32 - Integer.numberOfLeadingZeros(n - 1)

  val PortMemDrainClk:    String = "fame_mem_drain_clk"
  val PortMemDrainRst:    String = "fame_mem_drain_rst"
  val PortMemDrainEn:     String = "fame_mem_drain_en"
  val PortMemDrainActive: String = "fame_mem_drain_active"
  val PortMemDrainSel:    String = "fame_mem_drain_sel"
  val PortMemDrainAddr:   String = "fame_mem_drain_addr"
  val PortMemDrainWord:   String = "fame_mem_drain_word"
  val PortMemDrainWe:     String = "fame_mem_drain_we"
  val PortMemDrainWdata:  String = "fame_mem_drain_wdata"
  val PortMemDrainData:   String = "fame_mem_drain_data"

  val DrainPortNames: Set[String] = Set(
    PortMemDrainClk,
    PortMemDrainRst,
    PortMemDrainEn,
    PortMemDrainActive,
    PortMemDrainSel,
    PortMemDrainAddr,
    PortMemDrainWord,
    PortMemDrainWe,
    PortMemDrainWdata,
    PortMemDrainData
  )

  /** Pure MLIR handoff descriptor written to `fame.snapshot_cfg_json` for `Fame1TransformPass`. */
  final case class SnapshotIrManifest(
    enabled:                Boolean = false,
    enableIcapBridge:       Boolean = true,
    hasMemDrain:            Boolean = false,
    memCount:               Int = 0,
    selBits:                Int = 1,
    addrBits:               Int = 1,
    wordBits:               Int = 1,
    chunkBits:              Int = 64,
    preserveStateDontTouch: Boolean = true,
    drainPortNames:         Map[String, String] = Map.empty,
    drainClkDomains:        Map[String, String] = Map.empty)
      derives ReadWriter
end StateSnapshotPass
