// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.*
import me.jiuyang.zaozi.fame.om.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlDirection, TypeApi as FirrtlTypeApi, given}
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

    def walkInstances(modName: String, path: String, insideDut: Boolean): Unit =
      val inSub = insideDut || modName == dut
      if inSub && !isExternalObsMod(modName) then
        dutPathsByMod.getOrElseUpdate(modName, mutable.ArrayBuffer.empty) += path
        if seenDutMod.add(modName) then dutModOrder += modName
      for (instName, calleeMod) <- graph.childrenOf.getOrElse(modName, Vector.empty) do
        if graph.moduleByName.contains(calleeMod) && !isExternalObsMod(calleeMod) then
          walkInstances(calleeMod, s"$path.$instName", inSub)

    walkInstances(graph.topName, graph.topName, insideDut = false)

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
      preserveStateDontTouch = preserveStateDontTouch
    )
    circuit.setDiscardableAttributeByName(FameOm.AttrSnapshotCfgJson, write(manifest).stringAttrGet)

    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        stateElements = (snap.stateElements ++ stateRecs.toVector).distinctBy(r => (r.instancePath, r.signalName)),
        memDrains = (snap.memDrains ++ memRecs.toVector).distinctBy(r => (r.instancePath, r.memName))
      )
    }

  private final case class MemInfo(
    op:          Operation,
    memName:     String,
    depth:       Int,
    dataWidth:   Int,
    addrBits:    Int,
    readLatency: Int,
    clockDomain: String)

  private final case class DrainBusParams(
    memCount: Int,
    selBits:  Int,
    addrBits: Int,
    wordBits: Int)

  private def inspectMemOp(
    mod:   Operation,
    memOp: Operation
  )(
    using Arena,
    Context
  ): MemInfo =
    val nameA = memOp.getInherentAttributeByName("name")
    val mName = if !nameA.isNull && nameA.isString then nameA.stringAttrGetValue else "mem"
    val depth = FirrtlIrUtils.readIntegerAttr(memOp.getInherentAttributeByName("depth")).getOrElse(1L).toInt
    val rLat  = FirrtlIrUtils.readIntegerAttr(memOp.getInherentAttributeByName("readLatency")).getOrElse(1L).toInt

    // Extract data field width from the first port's bundle type (`data` or `rdata` or `wdata`)
    val p0Type = memOp.getResult(0).getType
    val dIdx   =
      Seq("data", "rdata", "wdata").view.flatMap(FirrtlIrUtils.bundleFieldIndexOpt(p0Type, _)).headOption.getOrElse(0)
    val dType  = p0Type.getBundleFieldByIndex(dIdx).getType
    val dWidth = math.max(1, dType.getBitWidth(ignoreFlip = true).toInt)
    val aBits  = math.max(1, StateSnapshotPass.log2Ceil(math.max(2, depth)))

    // Infer clock domain by finding a connect to any port's `clk` subfield
    val body   = FirrtlIrUtils.moduleBody(mod)
    val clkDom = findPortSubfieldDriver(body, memOp.getResult(0), "clk")
      .flatMap(v => FirrtlIrUtils.traceLocalClockPortName(mod, v))
      .getOrElse("clock")

    MemInfo(memOp, mName, depth, dWidth, aBits, rLat, clkDom)

  private def findPortSubfieldDriver(
    body:      Block,
    portVal:   Value,
    fieldName: String
  )(
    using Arena
  ): Option[Value] =
    val bTpe = portVal.getType
    FirrtlIrUtils.bundleFieldIndexOpt(bTpe, fieldName).flatMap { fIdx =>
      val pKey   = FirrtlIrUtils.valueKey(portVal)
      val sfs    = FirrtlIrUtils.opsIn(body).filter { op =>
        op.getName.str == "firrtl.subfield" &&
        FirrtlIrUtils.valueKey(op.getOperand(0)) == pKey &&
        FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).contains(fIdx.toLong)
      }
      val sfKeys = sfs.map(op => FirrtlIrUtils.valueKey(op.getResult(0))).toSet
      FirrtlIrUtils
        .opsIn(body)
        .collectFirst {
          case c
              if (c.getName.str == "firrtl.matchingconnect" || c.getName.str == "firrtl.connect") &&
                sfKeys.contains(FirrtlIrUtils.valueKey(c.getOperand(0))) =>
            c.getOperand(1)
        }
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
        .opsIn(FirrtlIrUtils.moduleBody(mod))
        .filter(_.getName.str == "firrtl.mem")
        .map(inspectMemOp(mod, _))
      if mems.nonEmpty then localMemsByMod(modName) = mems

    if localMemsByMod.isEmpty then return None

    // 2. Compute subtree memory counts bottom-up from Top (so Top -> ... -> DUT -> leaves all participate)
    val postorder  = graph.subtreePostorderModules(graph.topName).map(FirrtlIrUtils.moduleName)
    val totalCount = mutable.HashMap.empty[String, Int]
    for modName <- postorder do
      val ownCnt   = localMemsByMod.getOrElse(modName, Vector.empty).size
      val childCnt = graph.childrenOf
        .getOrElse(modName, Vector.empty)
        .filter { case (_, calleeMod) => graph.moduleByName.contains(calleeMod) && !isExternalObsMod(calleeMod) }
        .map { case (_, calleeMod) => totalCount.getOrElse(calleeMod, 0) }
        .sum
      totalCount(modName) = ownCnt + childCnt

    val grandTotal = totalCount.getOrElse(graph.topName, 0)
    if grandTotal == 0 then return None

    // 3. Assign deterministic global IDs (matching the exact relative-offset scheme in hardware!) and emit OM records
    var maxAddrBits = 1
    var maxWords    = 1
    def emitRecordsRec(modName: String, instPath: String, baseId: Int): Int =
      var cursor = baseId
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
          clockDomain = m.clockDomain
        )
        cursor += 1
      for (instName, calleeMod) <- graph.childrenOf.getOrElse(modName, Vector.empty) do
        if totalCount.getOrElse(calleeMod, 0) > 0 && !isExternalObsMod(calleeMod) then
          cursor = emitRecordsRec(calleeMod, s"$instPath.$instName", cursor)
      cursor
    emitRecordsRec(graph.topName, graph.topName, 0)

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

    // 4. Bottom-up: append Freeze-Mode drain ports to every module with totalCount > 0 and wire local mems + children
    for modName <- postorder if totalCount.getOrElse(modName, 0) > 0 do
      val mod   = graph.moduleByName(modName)
      val body  = FirrtlIrUtils.moduleBody(mod)
      val isTop = modName == graph.topName

      val pClk    =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainClk, clkType, FirrtlDirection.In, loc)
      val pEn     = FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainEn, u1Type, FirrtlDirection.In, loc)
      val pActive =
        if isTop then pEn
        else
          FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainActive, u1Type, FirrtlDirection.In, loc)
      val pSel    =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainSel, selType, FirrtlDirection.In, loc)
      val pAddr   =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainAddr, addrType, FirrtlDirection.In, loc)
      val pWord   =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainWord, wordType, FirrtlDirection.In, loc)
      val pWe     =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainWe, u1Type, FirrtlDirection.In, loc)
      val pWdata  =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainWdata, dataType, FirrtlDirection.In, loc)
      val pData   =
        FirrtlIrUtils.appendPortToModule(mod, StateSnapshotPass.PortMemDrainData, dataType, FirrtlDirection.Out, loc)

      val zeroChunk = FirrtlIrUtils.emitConstUInt(body, memDrainChunkBits, 0, loc)
      val dataTerms = mutable.ArrayBuffer.empty[Value]
      var relOffset = 0

      // 4a. Instrument every local `firrtl.mem` in `mod` (bidirectional Freeze-Mode Drain + Restore!)
      for mInfo <- localMemsByMod.getOrElse(modName, Vector.empty) do
        // Emit `mySel` & `myWr` BEFORE `mInfo.op` so they dominate all in-place connect rewrites on `mInfo.op`'s subfields
        val beforeMem = Some(mInfo.op)
        val myIdConst = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset, loc, before = beforeMem)
        val eqSel     = FirrtlIrUtils.emitEq(body, pSel, myIdConst, loc, before = beforeMem)
        val mySel     = FirrtlIrUtils.emitAnd(body, pActive, eqSel, loc, before = beforeMem)
        val myWr      = FirrtlIrUtils.emitAnd(body, mySel, pWe, loc, before = beforeMem)
        val chunkVal  = rewriteSingleMemForFreezeDrain(
          body = body,
          mInfo = mInfo,
          drainClk = pClk,
          drainEn = pEn,
          mySel = mySel,
          myWr = myWr,
          drainAddr = pAddr,
          drainWord = pWord,
          drainWdata = pWdata,
          wordBits = wordBits,
          loc = loc
        )
        dataTerms += FirrtlIrUtils.emitMux(body, mySel, chunkVal, zeroChunk, loc)
        relOffset += 1

      // 4b. Rebuild child instances that have totalCount > 0 to append the 9 bidirectional drain/restore ports
      val childInsts = FirrtlIrUtils.opsIn(body).filter { op =>
        op.getName.str == "firrtl.instance" && {
          val callee = op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
          totalCount.getOrElse(callee, 0) > 0 && !isExternalObsMod(callee)
        }
      }
      for instOp <- childInsts do
        val callee   = instOp.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
        val childCnt = totalCount(callee)
        val extra    = Seq(
          (StateSnapshotPass.PortMemDrainClk, clkType, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainEn, u1Type, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainActive, u1Type, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainSel, selType, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainAddr, addrType, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainWord, wordType, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainWe, u1Type, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainWdata, dataType, FirrtlDirection.In),
          (StateSnapshotPass.PortMemDrainData, dataType, FirrtlDirection.Out)
        )
        val oldNum   = instOp.getNumResults.toInt
        val newInst  = FirrtlIrUtils.rebuildInstanceWithAppendedPorts(instOp, extra)
        val cClk     = newInst.getResult(oldNum.toLong)
        val cEn      = newInst.getResult((oldNum + 1).toLong)
        val cActive  = newInst.getResult((oldNum + 2).toLong)
        val cSel     = newInst.getResult((oldNum + 3).toLong)
        val cAddr    = newInst.getResult((oldNum + 4).toLong)
        val cWord    = newInst.getResult((oldNum + 5).toLong)
        val cWe      = newInst.getResult((oldNum + 6).toLong)
        val cWdata   = newInst.getResult((oldNum + 7).toLong)
        val cData    = newInst.getResult((oldNum + 8).toLong)

        val loConst  = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset, loc)
        val hiConst  = FirrtlIrUtils.emitConstUInt(body, selBits, relOffset + childCnt - 1, loc)
        val geLo     = FirrtlIrUtils.emitGeq(body, pSel, loConst, loc)
        val leHi     = FirrtlIrUtils.emitGeq(body, hiConst, pSel, loc)
        val inRange  = FirrtlIrUtils.emitAndAll(body, Seq(pActive, geLo, leHi), loc)
        val subRaw   = FirrtlIrUtils.emitSub(body, pSel, loConst, loc)
        val childSel = FirrtlIrUtils.emitTail(body, subRaw, 1, loc)

        FirrtlIrUtils.emitConnect(body, cClk, pClk, loc)
        FirrtlIrUtils.emitConnect(body, cEn, pEn, loc)
        FirrtlIrUtils.emitConnect(body, cActive, inRange, loc)
        FirrtlIrUtils.emitConnect(body, cSel, childSel, loc)
        FirrtlIrUtils.emitConnect(body, cAddr, pAddr, loc)
        FirrtlIrUtils.emitConnect(body, cWord, pWord, loc)
        FirrtlIrUtils.emitConnect(body, cWe, pWe, loc)
        FirrtlIrUtils.emitConnect(body, cWdata, pWdata, loc)
        dataTerms += FirrtlIrUtils.emitMux(body, inRange, cData, zeroChunk, loc)

        relOffset += childCnt

      val combinedData =
        if dataTerms.isEmpty then zeroChunk
        else FirrtlIrUtils.emitOrAll(body, dataTerms.toSeq, loc)
      FirrtlIrUtils.emitConnect(body, pData, combinedData, loc)

    Some(DrainBusParams(grandTotal, selBits, addrBits, wordBits))

  /** Rewrites a single `firrtl.mem` in place for bidirectional Freeze-Mode Snapshot (Drain + Restore):
    *   - Connects every port's `clk` to `drainClk` (`fame_mem_drain_clk` BUFGCE)
    *   - Reuses an existing read or readwrite port's `addr`/`en` during `mySel == 1` to stream out 64-bit chunks
    *   - Reuses an existing write or readwrite port during `mySel == 1 && drainWe == 1` to write back restored chunks
    *     (staging lower chunks when `dataWidth > chunkBits`), while write-protecting all normal writes when
    *     `drainEn == 1`
    */
  private def rewriteSingleMemForFreezeDrain(
    body:       Block,
    mInfo:      MemInfo,
    drainClk:   Value,
    drainEn:    Value,
    mySel:      Value,
    myWr:       Value,
    drainAddr:  Value,
    drainWord:  Value,
    drainWdata: Value,
    wordBits:   Int,
    loc:        Location
  )(
    using Arena,
    Context
  ): Value =
    val memOp    = mInfo.op
    val numPorts = memOp.getNumResults.toInt
    val numWords = math.max(1, (mInfo.dataWidth + memDrainChunkBits - 1) / memDrainChunkBits)

    // Helper: replace the RHS of every connect driving `subfield(portVal, fieldName)` using `transform(origRhs, beforeOp)`
    def rewritePortFieldConnect(
      portVal:   Value,
      fieldName: String,
      fallback:  Option[Operation] => Value
    )(transform: (Value, Operation) => Value
    ): Unit =
      val bTpe = portVal.getType
      FirrtlIrUtils.bundleFieldIndexOpt(bTpe, fieldName).foreach { fIdx =>
        val pKey     = FirrtlIrUtils.valueKey(portVal)
        val sfKeys   = FirrtlIrUtils
          .opsIn(body)
          .filter { op =>
            op.getName.str == "firrtl.subfield" &&
            FirrtlIrUtils.valueKey(op.getOperand(0)) == pKey &&
            FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("fieldIndex")).contains(fIdx.toLong)
          }
          .map(op => FirrtlIrUtils.valueKey(op.getResult(0)))
          .toSet
        val connects = FirrtlIrUtils.opsIn(body).filter { op =>
          (op.getName.str == "firrtl.matchingconnect" || op.getName.str == "firrtl.connect") &&
          sfKeys.contains(FirrtlIrUtils.valueKey(op.getOperand(0)))
        }
        if connects.nonEmpty then
          for conn <- connects do
            val dst    = conn.getOperand(0)
            val orig   = conn.getOperand(1)
            val newRhs = transform(orig, conn)
            FirrtlIrUtils.emitConnect(body, dst, newRhs, loc, before = Some(conn))
            conn.removeFromParent()
            conn.destroy()
        else
          val sf = FirrtlIrUtils.emitSubfield(body, portVal, fieldName, loc)
          FirrtlIrUtils.emitConnect(body, sf, fallback(None), loc)
      }

    def fitAddr(targetW: Int, before: Option[Operation]): Value =
      val drainW = math.max(1, drainAddr.getType.getBitWidth(ignoreFlip = true).toInt)
      if targetW <= drainW then FirrtlIrUtils.emitBits(body, drainAddr, targetW - 1, 0, loc, before = before)
      else
        val pad = FirrtlIrUtils.emitConstUInt(body, targetW - drainW, 0, loc, before = before)
        FirrtlIrUtils.emitCat(body, pad, drainAddr, loc, before = before)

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

    // Build Freeze-Mode restore commit enable & full-width write payload (staged if `numWords > 1`)
    val (commitWrVal, restoreFlatVal) =
      if chosenWriteIdx.isEmpty then (FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, before = Some(memOp)), drainWdata)
      else if numWords == 1 then
        val sliced =
          if mInfo.dataWidth == memDrainChunkBits then drainWdata
          else FirrtlIrUtils.emitBits(body, drainWdata, mInfo.dataWidth - 1, 0, loc, before = Some(memOp))
        (myWr, sliced)
      else
        val stageRegs = (0 until numWords - 1).map { wIdx =>
          val r     = FirrtlIrUtils.emitReg(
            body,
            s"fame_mem_wr_stage_${mInfo.memName}_$wIdx",
            memDrainChunkBits.getUInt,
            drainClk,
            loc = loc,
            before = Some(memOp)
          )
          val wC    = FirrtlIrUtils.emitConstUInt(body, wordBits, wIdx, loc, before = Some(memOp))
          val hitW  = FirrtlIrUtils.emitAnd(
            body,
            myWr,
            FirrtlIrUtils.emitEq(body, drainWord, wC, loc, before = Some(memOp)),
            loc,
            before = Some(memOp)
          )
          val nextR = FirrtlIrUtils.emitMux(body, hitW, drainWdata, r, loc, before = Some(memOp))
          FirrtlIrUtils.emitConnect(body, r, nextR, loc, before = Some(memOp))
          r
        }
        val lastC     = FirrtlIrUtils.emitConstUInt(body, wordBits, numWords - 1, loc, before = Some(memOp))
        val isLast    = FirrtlIrUtils.emitEq(body, drainWord, lastC, loc, before = Some(memOp))
        val commit    = FirrtlIrUtils.emitAnd(body, myWr, isLast, loc, before = Some(memOp))
        val topBits   = mInfo.dataWidth - (numWords - 1) * memDrainChunkBits
        val topSlice  =
          if topBits == memDrainChunkBits then drainWdata
          else FirrtlIrUtils.emitBits(body, drainWdata, topBits - 1, 0, loc, before = Some(memOp))
        val fullFlat  = stageRegs.reverse.foldLeft(topSlice) { (hiAcc, loChunk) =>
          FirrtlIrUtils.emitCat(body, hiAcc, loChunk, loc, before = Some(memOp))
        }
        (commit, fullFlat)

    def castRestoreData(targetTpe: Type, before: Option[Operation]): Value =
      if targetTpe.isUInt then restoreFlatVal
      else FirrtlIrUtils.emitBitCast(body, restoreFlatVal, targetTpe, loc, before = before)

    def emitAllOnesForType(tpe: Type, before: Option[Operation]): Value =
      val w     = math.max(1, tpe.getBitWidth(ignoreFlip = true).toInt)
      val onesU = FirrtlIrUtils.emitConstUInt(body, w, (BigInt(1) << w) - 1, loc, before = before)
      if tpe.isUInt then onesU else FirrtlIrUtils.emitBitCast(body, onesU, tpe, loc, before = before)

    val chosenWritePortIdx = chosenWriteIdx.map(_._1).getOrElse(-1)

    for (pIdx, pVal, _, isRW, isWrite) <- portKinds do
      // 1. Route every port's clock to `fame_mem_drain_clk`
      rewritePortFieldConnect(pVal, "clk", _ => drainClk)((_, _) => drainClk)

      // 2. Write-protect normal writes when `drainEn == 1`, and mux Freeze-Mode Restore onto the chosen write/RW port
      if pIdx == chosenWritePortIdx then
        val (_, isChosenRw, wDataField, wMaskField) = chosenWriteIdx.get
        if !isChosenRw then
          rewritePortFieldConnect(pVal, "en", _ => commitWrVal) { (orig, before) =>
            FirrtlIrUtils.emitMux(body, drainEn, commitWrVal, orig, loc, before = Some(before))
          }
          rewritePortFieldConnect(pVal, "addr", b => fitAddr(mInfo.addrBits, b)) { (orig, before) =>
            val origW = math.max(1, orig.getType.getBitWidth(ignoreFlip = true).toInt)
            FirrtlIrUtils.emitMux(body, commitWrVal, fitAddr(origW, Some(before)), orig, loc, before = Some(before))
          }
        else
          rewritePortFieldConnect(pVal, "wmode", _ => commitWrVal) { (orig, before) =>
            FirrtlIrUtils.emitMux(body, drainEn, commitWrVal, orig, loc, before = Some(before))
          }
        rewritePortFieldConnect(
          pVal,
          wDataField,
          b =>
            val fIdx = FirrtlIrUtils.bundleFieldIndexOpt(pVal.getType, wDataField).get
            castRestoreData(pVal.getType.getBundleFieldByIndex(fIdx).getType, b)
        ) { (orig, before) =>
          val rVal = castRestoreData(orig.getType, Some(before))
          FirrtlIrUtils.emitMux(body, commitWrVal, rVal, orig, loc, before = Some(before))
        }
        rewritePortFieldConnect(
          pVal,
          wMaskField,
          b =>
            val fIdx = FirrtlIrUtils.bundleFieldIndexOpt(pVal.getType, wMaskField).get
            emitAllOnesForType(pVal.getType.getBundleFieldByIndex(fIdx).getType, b)
        ) { (orig, before) =>
          val all1 = emitAllOnesForType(orig.getType, Some(before))
          FirrtlIrUtils.emitMux(body, commitWrVal, all1, orig, loc, before = Some(before))
        }
      else if isWrite then
        rewritePortFieldConnect(pVal, "en", b => FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, b)) { (orig, before) =>
          val notDrain = FirrtlIrUtils.emitNot(body, drainEn, loc, before = Some(before))
          FirrtlIrUtils.emitAnd(body, orig, notDrain, loc, before = Some(before))
        }
      else if isRW then
        rewritePortFieldConnect(pVal, "wmode", b => FirrtlIrUtils.emitConstUInt(body, 1, 0, loc, b)) { (orig, before) =>
          val notDrain = FirrtlIrUtils.emitNot(body, drainEn, loc, before = Some(before))
          FirrtlIrUtils.emitAnd(body, orig, notDrain, loc, before = Some(before))
        }

    val (readPortIdx, rdataField) = chosenReadIdx.getOrElse(
      throw new IllegalStateException(
        s"StateSnapshotPass: firrtl.mem '${mInfo.memName}' has no read or read-write port for Freeze-Mode drain"
      )
    )
    val rpVal                     = memOp.getResult(readPortIdx.toLong)

    // Mux chosen read port `en` and `addr` when `mySel == 1`
    rewritePortFieldConnect(rpVal, "en", b => mySel) { (orig, before) =>
      val one1 = FirrtlIrUtils.emitConstUInt(body, 1, 1, loc, before = Some(before))
      FirrtlIrUtils.emitMux(body, mySel, one1, orig, loc, before = Some(before))
    }
    rewritePortFieldConnect(
      rpVal,
      "addr",
      b => fitAddr(mInfo.addrBits, b)
    ) { (orig, before) =>
      val origW = math.max(1, orig.getType.getBitWidth(ignoreFlip = true).toInt)
      FirrtlIrUtils.emitMux(body, mySel, fitAddr(origW, Some(before)), orig, loc, before = Some(before))
    }

    // Tap `rdata`, flatten to UInt<dataWidth>, slice into `memDrainChunkBits`-wide words, and mux by `drainWord`
    val rawData  = FirrtlIrUtils.emitSubfield(body, rpVal, rdataField, loc)
    val rawTpe   = rawData.getType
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
    preserveStateDontTouch: Boolean = true)
      derives ReadWriter
end StateSnapshotPass
