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
  FirrtlEventControl,
  FirrtlNameKind,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, ModuleApi, SubfieldApi, SubindexApi, given}
import org.llvm.mlir.{MlirAttribute, MlirValue}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type, Value, given}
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

  private enum PathElem:
    case Field(index: Int)
    case Index(index: Int)
    case AnyElem

  private final case class ValKey(rootPtr: Long, path: Vector[PathElem])

  private def pathsOverlap(a: Vector[PathElem], b: Vector[PathElem]): Boolean =
    val n = math.min(a.size, b.size)
    var i = 0
    while i < n do
      val x = a(i)
      val y = b(i)
      if x != y && x != PathElem.AnyElem && y != PathElem.AnyElem then return false
      i += 1
    true

  /** Enumerates `(effectiveInLeafPaths, effectiveOutLeafPaths)` for any FIRRTL port type `tpe` (handling flipped
    * subfields inside bidirectional `Bundle` / `Vector` ports such as Syntheke Token+Flit and Telemetry bundles).
    */
  private def collectLeafDirections(
    tpe:      Type,
    baseIsIn: Boolean
  )(
    using Arena
  ): (Vector[Vector[PathElem]], Vector[Vector[PathElem]]) =
    if tpe.isClock then (Vector.empty, Vector.empty)
    else if tpe.isBundle then
      val ins  = mutable.ArrayBuffer.empty[Vector[PathElem]]
      val outs = mutable.ArrayBuffer.empty[Vector[PathElem]]
      val n    = tpe.getBundleNumFields.toInt
      var i    = 0
      while i < n do
        val f          = tpe.getBundleFieldByIndex(i)
        val (sIn, sOt) = collectLeafDirections(f.getType, baseIsIn ^ f.getIsFlip)
        val pfx        = PathElem.Field(i)
        sIn.foreach(p => ins += (pfx +: p))
        sOt.foreach(p => outs += (pfx +: p))
        i += 1
      (ins.toVector, outs.toVector)
    else if tpe.isVector then
      val (sIn, sOt) = collectLeafDirections(tpe.getVectorElementType, baseIsIn)
      val n          = tpe.getVectorElementNum.toInt
      val ins        = mutable.ArrayBuffer.empty[Vector[PathElem]]
      val outs       = mutable.ArrayBuffer.empty[Vector[PathElem]]
      var i          = 0
      while i < n do
        val pfx = PathElem.Index(i)
        sIn.foreach(p => ins += (pfx +: p))
        sOt.foreach(p => outs += (pfx +: p))
        i += 1
      (ins.toVector, outs.toVector)
    else if baseIsIn then (Vector(Vector.empty), Vector.empty)
    else (Vector.empty, Vector(Vector.empty))

  /** Bottom-up cross-hierarchy combinational dependency analysis across `InstanceGraph` at exact leaf-subfield
    * granularity (capturing reverse/flipped `In` subfields inside bidirectional `Out` bundle ports!).
    */
  private def analyzeCrossHierarchyCombDeps(
    graph:     InstanceGraph,
    targetMod: Operation
  )(
    using Arena,
    Context
  ): Map[Int, Set[Int]] =
    type PortLeaf = (Int, Vector[PathElem])
    val summaryByMod = mutable.HashMap.empty[String, Map[PortLeaf, Set[PortLeaf]]]

    for modOp <- graph.postorderModules do
      val mName = FirrtlIrUtils.moduleName(modOp)
      val body  = FirrtlIrUtils.moduleBody(modOp)
      val ports = FirrtlIrUtils.readPorts(modOp)

      def ptrOf(v: Value): Long = MlirValue.ptr(v.segment).address

      val inLeavesByArgPtr = mutable.HashMap.empty[Long, (Int, Vector[Vector[PathElem]])]
      val outPortLeaves    = mutable.ArrayBuffer.empty[PortLeaf]
      for p <- ports if !p.tpe.isClock do
        val (inPaths, outPaths) = collectLeafDirections(p.tpe, p.direction == FirrtlDirection.In)
        if inPaths.nonEmpty then inLeavesByArgPtr(ptrOf(body.getArgument(p.index.toLong))) = (p.index, inPaths)
        for opath <- outPaths do outPortLeaves += ((p.index, opath))

      val directEdges        = mutable.HashMap.empty[ValKey, mutable.ArrayBuffer[ValKey]]
      val writtenPathsByRoot = mutable.HashMap.empty[Long, mutable.LinkedHashSet[Vector[PathElem]]]

      def addKeyEdge(dst: ValKey, src: ValKey): Unit =
        writtenPathsByRoot.getOrElseUpdate(dst.rootPtr, mutable.LinkedHashSet.empty) += dst.path
        directEdges.getOrElseUpdate(dst, mutable.ArrayBuffer.empty) += src

      /** Decomposes projection chains (`subfield`/`subindex`/`subaccess`) into `(rootVal, path, dynamicIndexVals)`. */
      def decompose(v: Value): (Value, Vector[PathElem], Vector[Value]) =
        val pathRev = mutable.ArrayBuffer.empty[PathElem]
        val dynIdxs = mutable.ArrayBuffer.empty[Value]
        var cur     = v
        var done    = false
        while !done && !cur.isNull && cur.isOpResult do
          val owner = cur.opResultGetOwner
          owner.getName.str match
            case "firrtl.subfield" if owner.getNumOperands >= 1  =>
              val fIdx =
                FirrtlIrUtils.readIntegerAttr(owner.getInherentAttributeByName("fieldIndex")).getOrElse(0L).toInt
              pathRev += PathElem.Field(fIdx)
              cur = owner.getOperand(0)
            case "firrtl.subindex" if owner.getNumOperands >= 1  =>
              val idx = FirrtlIrUtils.readIntegerAttr(owner.getInherentAttributeByName("index")).getOrElse(0L).toInt
              pathRev += PathElem.Index(idx)
              cur = owner.getOperand(0)
            case "firrtl.subaccess" if owner.getNumOperands >= 2 =>
              pathRev += PathElem.AnyElem
              dynIdxs += owner.getOperand(1)
              cur = owner.getOperand(0)
            case _                                               =>
              done = true
        (cur, pathRev.reverse.toVector, dynIdxs.toVector)

      def addValueDep(dstKey: ValKey, srcVal: Value): Unit =
        if !srcVal.isNull && !srcVal.getType.isClock then
          val (sRoot, sPath, sIdxs) = decompose(srcVal)
          addKeyEdge(dstKey, ValKey(ptrOf(sRoot), sPath))
          for idxV <- sIdxs do addValueDep(dstKey, idxV)

      def isSequentialDest(rootVal: Value): Boolean =
        if rootVal.isNull || !rootVal.isOpResult then false
        else
          val owner = rootVal.opResultGetOwner
          owner.getName.str match
            case "firrtl.reg" | "firrtl.regreset" | "chirrtl.seqmem" => true
            case "firrtl.mem"                                        =>
              // Synchronous memories (readLatency >= 1) break combinational paths; readLatency == 0 is combinational
              FirrtlIrUtils.readIntegerAttr(owner.getInherentAttributeByName("readLatency")).getOrElse(1L) >= 1L
            case _                                                   => false

      def instancePortLeaves(op: Operation): (Vector[PortLeaf], Vector[PortLeaf]) =
        val ins  = mutable.ArrayBuffer.empty[PortLeaf]
        val outs = mutable.ArrayBuffer.empty[PortLeaf]
        for p <- FirrtlIrUtils.readInstancePorts(op) if !p.tpe.isClock do
          val (inP, outP) = collectLeafDirections(p.tpe, p.direction == FirrtlDirection.In)
          inP.foreach(lp => ins += ((p.index, lp)))
          outP.foreach(lp => outs += ((p.index, lp)))
        (ins.toVector, outs.toVector)

      def walkBlock(blk: Block, whenConds: Vector[Value]): Unit =
        var curOp = blk.getFirstOperation
        while !curOp.isNull do
          val op = curOp
          val n  = op.getName.str
          if n == "firrtl.when" then
            val cond       = if op.getNumOperands >= 1 then Seq(op.getOperand(0)) else Seq.empty
            val childConds = whenConds ++ cond
            val nReg       = op.getNumRegions.toInt
            var r          = 0
            while r < nReg do
              var b = op.getRegion(r.toLong).getFirstBlock
              while org.llvm.mlir.MlirBlock.ptr(b.segment).address != 0L do
                walkBlock(b, childConds)
                b = b.getNextInRegion
              r += 1
          else if n == "firrtl.mem" then
            // Combinational-read memories (`readLatency == 0`) propagate combinational dependencies from each
            // read / readwrite port's `addr`, `en` (and `wmode`) to its `data` / `rdata` output subfield!
            val rLat = FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("readLatency")).getOrElse(1L)
            if rLat == 0L then
              for pIdx <- 0 until op.getNumResults.toInt do
                val pVal = op.getResult(pIdx.toLong)
                val pTpe = pVal.getType
                if pTpe.isBundle then
                  val dataIdxOpt =
                    FirrtlIrUtils
                      .bundleFieldIndexOpt(pTpe, "data")
                      .filter(_ =>
                        FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "mask").isEmpty &&
                          FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "wmask").isEmpty
                      )
                      .orElse(FirrtlIrUtils.bundleFieldIndexOpt(pTpe, "rdata"))
                  dataIdxOpt.foreach { dIdx =>
                    val dKey = ValKey(ptrOf(pVal), Vector(PathElem.Field(dIdx)))
                    for inField <- Seq("addr", "en", "wmode") do
                      FirrtlIrUtils.bundleFieldIndexOpt(pTpe, inField).foreach { fIdx =>
                        addKeyEdge(dKey, ValKey(ptrOf(pVal), Vector(PathElem.Field(fIdx))))
                      }
                  }
          else if n == "firrtl.reg" || n == "firrtl.regreset" || n == "chirrtl.seqmem" || n == "chirrtl.combmem" ||
            n == "firrtl.subfield" || n == "firrtl.subindex" || n == "firrtl.subaccess"
          then ()
          else if n == "firrtl.instance" then
            val cMod  = op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
            val cSumm = summaryByMod.get(cMod)
            cSumm match
              case Some(childDeps) =>
                for ((outIdx, outPath), inSet) <- childDeps do
                  val outKey = ValKey(ptrOf(op.getResult(outIdx.toLong)), outPath)
                  for (inIdx, inPath) <- inSet do addKeyEdge(outKey, ValKey(ptrOf(op.getResult(inIdx.toLong)), inPath))
              case None            =>
                val (cIns, cOuts) = instancePortLeaves(op)
                for (outIdx, outPath) <- cOuts; (inIdx, inPath) <- cIns do
                  addKeyEdge(
                    ValKey(ptrOf(op.getResult(outIdx.toLong)), outPath),
                    ValKey(ptrOf(op.getResult(inIdx.toLong)), inPath)
                  )
          else if n == "firrtl.instance_choice" then
            val modNamesA     = op.getInherentAttributeByName("moduleNames")
            val altMods       = FirrtlIrUtils.readArrayElements(modNamesA).map(_.flatSymbolRefAttrGetValue)
            val (cIns, cOuts) = instancePortLeaves(op)
            for cMod <- altMods do
              summaryByMod.get(cMod) match
                case Some(childDeps) =>
                  for ((outIdx, outPath), inSet) <- childDeps do
                    val outKey = ValKey(ptrOf(op.getResult(outIdx.toLong)), outPath)
                    for (inIdx, inPath) <- inSet do
                      addKeyEdge(outKey, ValKey(ptrOf(op.getResult(inIdx.toLong)), inPath))
                case None            =>
                  for (outIdx, outPath) <- cOuts; (inIdx, inPath) <- cIns do
                    addKeyEdge(
                      ValKey(ptrOf(op.getResult(outIdx.toLong)), outPath),
                      ValKey(ptrOf(op.getResult(inIdx.toLong)), inPath)
                    )
          else if (n == "firrtl.connect" || n == "firrtl.matchingconnect" || n == "firrtl.ref.define") &&
            op.getNumOperands >= 2
          then
            val dstVal                 = op.getOperand(0)
            val srcVal                 = op.getOperand(1)
            val (dRoot, dPath, dIdx)   = decompose(dstVal)
            val (sRoot, sPath, sIdx)   =
              if !srcVal.isNull then decompose(srcVal) else (srcVal, Vector.empty, Vector.empty)
            // Expand aggregate Bundle/Vector connects into leaf paths, reversing edge direction on flipped leaves
            // so wrapper connects (`top.q <> dut.q`) preserve reverse dependencies (`dut.q.r -> top.q.r`)!
            val (revLeaves, fwdLeaves) = collectLeafDirections(dstVal.getType, baseIsIn = false)
            if !isSequentialDest(dRoot) then
              for rel <- fwdLeaves do
                val dstKey = ValKey(ptrOf(dRoot), dPath ++ rel)
                if !srcVal.isNull && !srcVal.getType.isClock then
                  addKeyEdge(dstKey, ValKey(ptrOf(sRoot), sPath ++ rel))
                  for idxV <- sIdx do addValueDep(dstKey, idxV)
                for idxV <- dIdx do addValueDep(dstKey, idxV)
                for wc <- whenConds do addValueDep(dstKey, wc)
            if !srcVal.isNull && !srcVal.getType.isClock && !isSequentialDest(sRoot) then
              for rel <- revLeaves do
                val revDstKey = ValKey(ptrOf(sRoot), sPath ++ rel)
                addKeyEdge(revDstKey, ValKey(ptrOf(dRoot), dPath ++ rel))
                for idxV <- sIdx do addValueDep(revDstKey, idxV)
                for idxV <- dIdx do addValueDep(revDstKey, idxV)
                for wc <- whenConds do addValueDep(revDstKey, wc)
          else
            if op.getNumResults >= 1 then
              for r <- 0 until op.getNumResults.toInt do
                val resKey = ValKey(ptrOf(op.getResult(r.toLong)), Vector.empty)
                for i <- 0 until op.getNumOperands.toInt do addValueDep(resKey, op.getOperand(i.toLong))
            val nReg = op.getNumRegions.toInt
            var r    = 0
            while r < nReg do
              var b = op.getRegion(r.toLong).getFirstBlock
              while org.llvm.mlir.MlirBlock.ptr(b.segment).address != 0L do
                walkBlock(b, whenConds)
                b = b.getNextInRegion
              r += 1
          curOp = op.getNextInBlock

      walkBlock(body, Vector.empty)

      val modDeps = outPortLeaves.map { case (outIdx, outPath) =>
        val deps    = mutable.HashSet.empty[PortLeaf]
        val visited = mutable.HashSet.empty[ValKey]
        val stack   = mutable.Stack[ValKey](ValKey(ptrOf(body.getArgument(outIdx.toLong)), outPath))
        while stack.nonEmpty do
          val cur = stack.pop()
          if visited.add(cur) then
            inLeavesByArgPtr.get(cur.rootPtr).foreach { case (inPortIdx, inPaths) =>
              for ip <- inPaths if pathsOverlap(cur.path, ip) do deps += ((inPortIdx, ip))
            }
            writtenPathsByRoot.get(cur.rootPtr).foreach { wPaths =>
              for wp <- wPaths if pathsOverlap(cur.path, wp) do
                directEdges.get(ValKey(cur.rootPtr, wp)).foreach(_.foreach(stack.push))
            }
        (outIdx, outPath) -> deps.toSet
      }.toMap
      summaryByMod(mName) = modDeps

    val topLeafDeps = summaryByMod.getOrElse(FirrtlIrUtils.moduleName(targetMod), Map.empty)
    val agg         = mutable.HashMap.empty[Int, mutable.HashSet[Int]]
    for ((outIdx, _), inSet) <- topLeafDeps; (inIdx, _) <- inSet do
      agg.getOrElseUpdate(outIdx, mutable.HashSet.empty) += inIdx
    agg.view.mapValues(_.toSet).toMap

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

    // Also auto-detect standalone telemetry_<clk>_{valid,ready,flit,token} ports added by SignalExtractPass.
    // Match exact slot field names (never `startsWith("telemetry_<clk>_")` alone, which collides when one clock name
    // is a prefix of another, e.g. `clk` vs `clk_aux`!) and resolve group / ungrouped port prefixes by longest match.
    val autoTelGrps     = clockNames.collect {
      case ck if outPorts.exists(p => p.name == s"telemetry_${ck}_valid") =>
        FameSynthekeBridgeExporter.ChannelGroupAttr(
          name = s"telemetry_$ck",
          clockDomain = ck,
          isTelemetry = true,
          isReadyValid = true,
          bidirectional = false,
          portPrefixes = Vector("valid", "ready", "flit", "token").map(sfx => s"telemetry_${ck}_$sfx")
        )
    }
    val allGrps         = (synthGrps ++ autoTelGrps).distinctBy(_.name)
    val clocksByLongest = clockNames.sortBy(-_.length)

    def assignGroup(p: PortInfo): Option[FameSynthekeBridgeExporter.ChannelGroupAttr] =
      allGrps.flatMap { g =>
        g.portPrefixes.collect {
          case pref if p.name == pref || p.name.startsWith(s"${pref}_") => (pref.length, g)
        }
      }
        .maxByOption(_._1)
        .map(_._2)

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
        // Match longest clock domain name prefix if present on port name, else default clock
        val clk = clocksByLongest.find(c => p.name.startsWith(s"${c}_")).getOrElse(defaultClk)
        buf += LogicalChannel(p.name, isSink, "WireChannel", clk, Vector(p))

      buf.toVector

    (buildSide(inPorts, isSink = true), buildSide(outPorts, isSink = false))

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val graph           = InstanceGraph.build(circuit)
    val origTop         = graph.moduleByName(graph.topName)
    val topName         = graph.topName
    val existingModSyms = FirrtlIrUtils.allModules(circuit).map(FirrtlIrUtils.moduleName).toSet
    var innerSym        = s"${topName}_fame1_target"
    var innerIdx        = 0
    while existingModSyms.contains(innerSym) do
      innerSym = s"${topName}_fame1_target_$innerIdx"
      innerIdx += 1
    val loc             = FirrtlIrUtils.unknownLoc
    val clkType         = summon[FirrtlTypeApi].getClock
    val u1Type          = 1.getUInt

    // 0. Read-only pre-flight check (ZERO IR mutation!):
    //    Single-cycle BUFGCE FAME-1 clock gating drives `targetClock` high for half a `hostClock` cycle on
    //    `targetCycleFinishing == 1`, so any falling-edge (`negedge`) target FF/monitor samples mid-cycle after
    //    host-side inputs have already advanced to the next cycle. Explicitly reject falling-edge targets here!
    val negEdgeAttrPtr = MlirAttribute.ptr(FirrtlEventControl.AtNegEdge.attrGetEventControl.segment).address
    for modOp <- graph.postorderModules do
      val mName = FirrtlIrUtils.moduleName(modOp)
      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        op.getName.str match
          case "chirrtl.seqmem" | "chirrtl.combmem" | "chirrtl.memoryport" =>
            throw new IllegalStateException(
              s"Fame1TransformPass: unlowered CHIRRTL op '${op.getName.str}' in module '$mName'; lower CHIRRTL memories (LowerCHIRRTL) before running FAME-1 transform"
            )
          case "firrtl.reg" | "firrtl.regreset"                            =>
            val ceAttr = op.getInherentAttributeByName("clockEdge")
            if !ceAttr.isNull &&
              (MlirAttribute.ptr(ceAttr.segment).address == negEdgeAttrPtr ||
                FirrtlIrUtils.readIntegerAttr(ceAttr).contains(1L))
            then
              throw new IllegalStateException(
                s"Fame1TransformPass: falling-edge (negedge) target register in module '$mName' is unsupported under 1-cycle BUFGCE FAME-1 clock gating"
              )
          case "firrtl.int.clock_inv"                                      =>
            throw new IllegalStateException(
              s"Fame1TransformPass: inverted target clock ('firrtl.int.clock_inv') in module '$mName' is unsupported under 1-cycle BUFGCE FAME-1 clock gating"
            )
          case "firrtl.instance"                                           =>
            val monAttr = op.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
            if !monAttr.isNull && monAttr.isString then
              val descs = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](monAttr.stringAttrGetValue)
              if descs.exists(_.edge == "negedge") then
                throw new IllegalStateException(
                  s"Fame1TransformPass: falling-edge (negedge) LTL monitor in module '$mName' is unsupported under 1-cycle BUFGCE FAME-1 clock gating"
                )
          case n if n.startsWith("firrtl.int.ltl.")                        =>
            val eAttr = op.getInherentAttributeByName("edge")
            if !eAttr.isNull &&
              (MlirAttribute.ptr(eAttr.segment).address == negEdgeAttrPtr ||
                FirrtlIrUtils.readIntegerAttr(eAttr).contains(1L))
            then
              throw new IllegalStateException(
                s"Fame1TransformPass: falling-edge (negedge) LTL op '$n' in module '$mName' is unsupported under 1-cycle BUFGCE FAME-1 clock gating"
              )
          case _                                                           => ()
      }

    // 1. Read optional StateSnapshot manifest & inspect Target Island ports BEFORE renaming
    //    Use provenance-recorded `drainPortNames` from `StateSnapshotPass` so user ports named `fame_mem_drain_*`
    //    are NEVER dropped when `enableStateSnapshot = false` (or when colliding with snapshot drain ports)!
    val snapAttr          = circuit.getDiscardableAttributeByName(FameOm.AttrSnapshotCfgJson)
    val snapManifestOpt   =
      if !snapAttr.isNull && snapAttr.isString then
        Some(read[StateSnapshotPass.SnapshotIrManifest](snapAttr.stringAttrGetValue)).filter(_.enabled)
      else None
    val origPorts         = FirrtlIrUtils.readPorts(origTop)
    val activeDrainRoles  = snapManifestOpt
      .filter(_.hasMemDrain)
      .map { m =>
        if m.drainPortNames.nonEmpty then m.drainPortNames
        else
          Map(
            "clk"   -> StateSnapshotPass.PortMemDrainClk,
            "en"    -> StateSnapshotPass.PortMemDrainEn,
            "sel"   -> StateSnapshotPass.PortMemDrainSel,
            "addr"  -> StateSnapshotPass.PortMemDrainAddr,
            "word"  -> StateSnapshotPass.PortMemDrainWord,
            "we"    -> StateSnapshotPass.PortMemDrainWe,
            "wdata" -> StateSnapshotPass.PortMemDrainWdata,
            "data"  -> StateSnapshotPass.PortMemDrainData
          )
      }
      .getOrElse(Map.empty)
    val drainPortByRole   = activeDrainRoles.flatMap { case (role, pName) =>
      origPorts.find(_.name == pName).map(role -> _)
    }
    val drainClkDomainMap = snapManifestOpt
      .filter(_.hasMemDrain)
      .map { m =>
        if m.drainClkDomains.nonEmpty then
          m.drainClkDomains.flatMap { case (clkDom, pName) =>
            origPorts.find(_.name == pName).map(clkDom -> _)
          }
        else drainPortByRole.get("clk").map(p => "" -> p).toMap
      }
      .getOrElse(Map.empty)
    val drainPortNameSet  =
      drainPortByRole.values.map(_.name).toSet ++ drainClkDomainMap.values.map(_.name).toSet
    val hasMemDrain       =
      snapManifestOpt.exists(_.hasMemDrain) && drainClkDomainMap.nonEmpty && drainPortByRole.contains("en")
    val enableIcap        = snapManifestOpt.exists(_.enableIcapBridge)
    // Only bind a port to `hostReset` when explicitly marked with provenance by `LtlSynthesisPass`!
    // Never hijack a colliding user port merely because it happens to be named `fame_monitor_init_reset`.
    val monInitAttr       = circuit.getDiscardableAttributeByName(LtlSynthesisPass.AttrMonitorInitResetPort)
    val monInitPortName   =
      if !monInitAttr.isNull && monInitAttr.isString && monInitAttr.stringAttrGetValue.nonEmpty then
        Some(monInitAttr.stringAttrGetValue)
      else None
    val monitorInitPort   = monInitPortName.flatMap(pn => origPorts.find(_.name == pn))
    val targetPorts       =
      origPorts.filterNot(p => drainPortNameSet.contains(p.name) || monInitPortName.contains(p.name))
    val clockPorts        = targetPorts.filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
    require(clockPorts.nonEmpty, s"Fame1TransformPass requires at least one input Clock port on top module '$topName'")
    val clockNames        = clockPorts.map(_.name)
    def containsRefType(tpe: Type):   Boolean =
      if tpe.isRef then true
      else if tpe.isOpenBundle || tpe.isBundle then
        val n = tpe.getBundleNumFields.toInt
        (0 until n).exists(i => containsRefType(tpe.getBundleFieldByIndex(i).getType))
      else if tpe.isVector then containsRefType(tpe.getVectorElementType)
      else false
    def isPureRefType(tpe: Type):     Boolean =
      if tpe.isRef then true
      else if tpe.isOpenBundle || tpe.isBundle then
        val n = tpe.getBundleNumFields.toInt
        n > 0 && (0 until n).forall(i => isPureRefType(tpe.getBundleFieldByIndex(i).getType))
      else if tpe.isVector then isPureRefType(tpe.getVectorElementType)
      else false
    def containsClockType(tpe: Type): Boolean =
      if tpe.isClock then true
      else if tpe.isOpenBundle || tpe.isBundle then
        val n = tpe.getBundleNumFields.toInt
        (0 until n).exists(i => containsClockType(tpe.getBundleFieldByIndex(i).getType))
      else if tpe.isVector then containsClockType(tpe.getVectorElementType)
      else false

    // Read-only pre-flight checks on top-level target ports (ZERO IR mutation!)
    for p <- targetPorts do
      if p.tpe.isClock && p.direction == FirrtlDirection.Out then
        throw new IllegalStateException(
          s"Fame1TransformPass: output Clock port '${p.name}' on top module '$topName' cannot be silently dropped under FAME-1 clock gating"
        )
      if !p.tpe.isClock && containsClockType(p.tpe) then
        throw new IllegalStateException(
          s"Fame1TransformPass: aggregate port '${p.name}' on top module '$topName' contains a nested Clock leaf; scalarize top-level clocks before FAME-1 transform"
        )
      if !p.tpe.isClock && containsRefType(p.tpe) && !isPureRefType(p.tpe) then
        throw new IllegalStateException(
          s"Fame1TransformPass: mixed OpenBundle port '${p.name}' on top module '$topName' mixes probe (Ref) and data leaves; split probe ports from data ports before FAME-1 transform"
        )

    val probePorts = targetPorts.filter(p => !p.tpe.isClock && containsRefType(p.tpe))
    val inPorts    =
      targetPorts.filter(p => !p.tpe.isClock && !containsRefType(p.tpe) && p.direction == FirrtlDirection.In)
    val outPorts   =
      targetPorts.filter(p => !p.tpe.isClock && !containsRefType(p.tpe) && p.direction == FirrtlDirection.Out)
    val portCcDeps = analyzeCrossHierarchyCombDeps(graph, origTop)

    // 2. Group ports into Syntheke-aware logical Sink / Source channels
    val (sinkChannels, sourceChannels) = groupPortsIntoChannels(circuit, inPorts, outPorts, clockNames)

    // Map every original input port index -> its owning SinkChannel index for channel-level ccDeps,
    // and every bidirectional output port carrying reverse `In` subfields -> its owning SourceChannel index!
    val inPortToSinkIdx      = mutable.HashMap.empty[Int, Int]
    for (sc, sIdx) <- sinkChannels.zipWithIndex; p <- sc.ports do inPortToSinkIdx(p.index) = sIdx
    val inPortToSourceRevIdx = mutable.HashMap.empty[Int, Int]
    for (oc, oIdx) <- sourceChannels.zipWithIndex; p <- oc.ports do
      val (inLeaves, _) = collectLeafDirections(p.tpe, p.direction == FirrtlDirection.In)
      if inLeaves.nonEmpty then inPortToSourceRevIdx(p.index) = oIdx

    // Pre-flight check (ZERO IR mutation!): build cross-source combinational dependency graph (`oc` -> `depOc` whose
    // reverse `In` subfields combinationally feed `oc`'s forward `Out` subfields) and reject cyclic mutual dependencies
    // across distinct decoupled Ready-Valid source channels!
    val rawSrcDeps = sourceChannels.indices.map { oIdx =>
      oIdx -> sourceChannels(oIdx).ports
        .flatMap(p => portCcDeps.getOrElse(p.index, Set.empty))
        .flatMap(inPortToSourceRevIdx.get)
        .filter(_ != oIdx)
        .toSet
    }.toMap
    val visitState = Array.fill(sourceChannels.size)(0) // 0 = unvisited, 1 = visiting, 2 = done
    def checkNoSrcCycle(u: Int, trail: Vector[Int]): Unit =
      visitState(u) = 1
      for v <- rawSrcDeps(u).toVector.sorted do
        if visitState(v) == 1 then
          val cycNames = (trail.dropWhile(_ != v) :+ v).map(i => s"${sourceChannels(i).name}_source").mkString(" -> ")
          throw new IllegalStateException(
            s"Fame1TransformPass: cyclic combinational dependency across bidirectional source channels ($cycNames) in '$topName' is unsupported under decoupled Ready-Valid handshaking"
          )
        else if visitState(v) == 0 then checkNoSrcCycle(v, trail :+ v)
      visitState(u) = 2
    for oIdx <- sourceChannels.indices if visitState(oIdx) == 0 do checkNoSrcCycle(oIdx, Vector(oIdx))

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

    val u32Type      = 32.getUInt
    val u4Type       = 4.getUInt
    val icapPorts    = Seq(
      ("CLK", clkType, FirrtlDirection.In),
      ("CSIB", u1Type, FirrtlDirection.In),
      ("I", u32Type, FirrtlDirection.In),
      ("RDWRB", u1Type, FirrtlDirection.In),
      ("AVAIL", u1Type, FirrtlDirection.Out),
      ("O", u32Type, FirrtlDirection.Out),
      ("PRDONE", u1Type, FirrtlDirection.Out),
      ("PRERROR", u1Type, FirrtlDirection.Out)
    )
    val startupPorts = Seq(
      ("GSR", u1Type, FirrtlDirection.In),
      ("GTS", u1Type, FirrtlDirection.In),
      ("KEYCLEARB", u1Type, FirrtlDirection.In),
      ("PACK", u1Type, FirrtlDirection.In),
      ("USRCCLKO", u1Type, FirrtlDirection.In),
      ("USRCCLKTS", u1Type, FirrtlDirection.In),
      ("USRDONEO", u1Type, FirrtlDirection.In),
      ("USRDONETS", u1Type, FirrtlDirection.In),
      ("DO", u4Type, FirrtlDirection.In),
      ("DTS", u4Type, FirrtlDirection.In),
      ("FCSBO", u1Type, FirrtlDirection.In),
      ("FCSBTS", u1Type, FirrtlDirection.In),
      ("CFGCLK", u1Type, FirrtlDirection.Out),
      ("CFGMCLK", u1Type, FirrtlDirection.Out),
      ("EOS", u1Type, FirrtlDirection.Out),
      ("PREQ", u1Type, FirrtlDirection.Out),
      ("DI", u4Type, FirrtlDirection.Out)
    )
    if enableIcap then
      FirrtlIrUtils.ensureExtModule(circuit, AbstractIcapStubName, AbstractIcapStubName, icapPorts)
      FirrtlIrUtils.ensureExtModule(circuit, XilinxIcape3Name, XilinxIcape3Name, icapPorts)
      FirrtlIrUtils.ensureExtModule(circuit, AbstractStartupStubName, AbstractStartupStubName, startupPorts)
      FirrtlIrUtils.ensureExtModule(circuit, XilinxStartupe3Name, XilinxStartupe3Name, startupPorts)
      // On UltraScale+ silicon, `BUFGCE(CE_TYPE="SYNC")` passes 1 spurious clock edge on user `STARTUPE3.GSR`
      // deassertion because its internal CE latch resets to enabled. Use `BUFGCTRL(INIT_OUT=0, PRESELECT_I0="FALSE")`
      // as the target clock gate whenever snapshot GSR restore is enabled so target FFs stay 100% frozen across GSR.
      val bufgctrlPorts = Seq(
        ("I0", clkType, FirrtlDirection.In),
        ("I1", u1Type, FirrtlDirection.In),
        ("CE0", u1Type, FirrtlDirection.In),
        ("CE1", u1Type, FirrtlDirection.In),
        ("S0", u1Type, FirrtlDirection.In),
        ("S1", u1Type, FirrtlDirection.In),
        ("IGNORE0", u1Type, FirrtlDirection.In),
        ("IGNORE1", u1Type, FirrtlDirection.In),
        ("O", clkType, FirrtlDirection.Out)
      )
      FirrtlIrUtils.ensureExtModule(
        circuit = circuit,
        symName = XilinxBufgctrlName,
        defName = XilinxBufgctrlName,
        ports = bufgctrlPorts,
        parameters = Seq(
          ("INIT_OUT", BigInt(0)),
          ("PRESELECT_I0", "FALSE"),
          ("PRESELECT_I1", "FALSE")
        )
      )
      if !FirrtlIrUtils.allModules(circuit).exists(m => FirrtlIrUtils.moduleName(m) == XilinxBufgctrlGateName) then
        val bfApiLocal = summon[FirrtlBundleFieldApi]
        val gateMod    = summon[ModuleApi].op(
          name = XilinxBufgctrlGateName,
          location = loc,
          firrtlConvention = FirrtlConvention.Scalarized,
          interface = Seq(
            (bfApiLocal.createFirrtlBundleField("I", isFlip = true, clkType), loc),
            (bfApiLocal.createFirrtlBundleField("CE", isFlip = true, u1Type), loc),
            (bfApiLocal.createFirrtlBundleField("O", isFlip = false, clkType), loc)
          ),
          layers = Seq.empty
        )
        circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(gateMod.operation)
        val gBody      = gateMod.block
        val gZero      = FirrtlIrUtils.emitConstUInt(gBody, 1, 0, loc)
        val gOne       = FirrtlIrUtils.emitConstUInt(gBody, 1, 1, loc)
        val ctrlFields = bufgctrlPorts.map { case (n, tpe, dir) =>
          bfApiLocal.createFirrtlBundleField(n, isFlip = dir == FirrtlDirection.In, tpe)
        }
        val ctrlInst   = summon[InstanceApi].op(
          moduleName = XilinxBufgctrlName,
          instanceName = "u_bufgctrl",
          nameKind = FirrtlNameKind.Interesting,
          location = loc,
          interface = ctrlFields,
          layers = Seq.empty
        )
        gBody.appendOwnedOperation(ctrlInst.operation)
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(0), gBody.getArgument(0), loc) // I0 = I
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(1), gZero, loc)                // I1 = 0
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(2), gBody.getArgument(1), loc) // CE0 = CE
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(3), gZero, loc)                // CE1 = 0
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(4), gOne, loc)                 // S0 = 1
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(5), gZero, loc)                // S1 = 0
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(6), gZero, loc)                // IGNORE0 = 0
        FirrtlIrUtils.emitConnect(gBody, ctrlInst.operation.getResult(7), gOne, loc)                 // IGNORE1 = 1
        FirrtlIrUtils.emitConnect(gBody, gBody.getArgument(2), ctrlInst.operation.getResult(8), loc) // O = O

    // 4. Rename Target Island top module to `<Top>_fame1_target` and record exact target symbol on circuit
    val origLayersAttr = origTop.getInherentAttributeByName("layers")
    origTop.setInherentAttributeByName("sym_name", innerSym.stringAttrGet)
    circuit.setDiscardableAttributeByName(FameOm.AttrTargetMod, innerSym.stringAttrGet)

    // 5. Build FAME-1 Host-Decoupled top wrapper `@<Top>` with collision-free reserved transport port names
    val bfApi      = summon[FirrtlBundleFieldApi]
    val multiClock = clockPorts.size > 1

    def payloadPortName(ch: LogicalChannel, p: PortInfo): String =
      val suffix = if ch.isSink then "sink_bits" else "source_bits"
      if ch.ports.size == 1 && p.name == ch.name then s"${ch.name}_$suffix"
      else s"${ch.name}_${suffix}_${p.name}"

    val usedWrapPorts = mutable.HashSet.empty[String]
    val usedChanNames = mutable.HashSet.empty[String]
    def registerWrapPort(name: String, what: String): Unit =
      if !usedWrapPorts.add(name) then
        throw new IllegalStateException(
          s"Fame1TransformPass: duplicate wrapper port name '$name' ($what) on top module '$topName'"
        )
    for sc <- sinkChannels do
      usedChanNames += s"${sc.name}_sink"
      registerWrapPort(s"${sc.name}_sink_valid", s"sink channel '${sc.name}'")
      registerWrapPort(s"${sc.name}_sink_ready", s"sink channel '${sc.name}'")
      sc.ports.foreach(p => registerWrapPort(payloadPortName(sc, p), s"sink channel '${sc.name}'"))
    for oc <- sourceChannels do
      usedChanNames += s"${oc.name}_source"
      registerWrapPort(s"${oc.name}_source_valid", s"source channel '${oc.name}'")
      registerWrapPort(s"${oc.name}_source_ready", s"source channel '${oc.name}'")
      oc.ports.foreach(p => registerWrapPort(payloadPortName(oc, p), s"source channel '${oc.name}'"))
    for pp <- probePorts do registerWrapPort(pp.name, s"probe port '${pp.name}'")
    if hasMemDrain then
      for role <- Seq("en", "sel", "addr", "word", "we", "wdata", "data") do
        drainPortByRole.get(role).foreach(dp => registerWrapPort(dp.name, s"memory drain role '$role'"))

    def reserveFreshPort(base: String): String =
      var cand = base
      var idx  = 0
      while usedWrapPorts.contains(cand) do
        cand = s"${base}_$idx"
        idx += 1
      usedWrapPorts += cand
      cand

    val effHostClockName = reserveFreshPort(hostClockName)
    val effHostResetName = reserveFreshPort(hostResetName)

    def clkPortsForPrefix(pfx: String): Vector[String] =
      Vector(s"${pfx}_sink_valid", s"${pfx}_sink_ready") ++
        (if multiClock then clockPorts.map(cp => s"${pfx}_sink_bits_${cp.name}") else Vector.empty)
    var effClockChPrefix = clockChPrefix
    var clkPfxIdx        = 0
    while usedChanNames.contains(s"${effClockChPrefix}_sink") ||
      clkPortsForPrefix(effClockChPrefix).exists(usedWrapPorts.contains)
    do
      effClockChPrefix = s"${clockChPrefix}_$clkPfxIdx"
      clkPfxIdx += 1
    usedChanNames += s"${effClockChPrefix}_sink"
    clkPortsForPrefix(effClockChPrefix).foreach(usedWrapPorts += _)

    def icapPortsForPrefix(pfx: String): Map[String, String] = Map(
      "csib"        -> s"${pfx}_icap_csib",
      "i"           -> s"${pfx}_icap_i",
      "rdwrb"       -> s"${pfx}_icap_rdwrb",
      "avail"       -> s"${pfx}_icap_avail",
      "o"           -> s"${pfx}_icap_o",
      "prdone"      -> s"${pfx}_icap_prdone",
      "prerror"     -> s"${pfx}_icap_prerror",
      "gsr"         -> s"${pfx}_gsr",
      "startup_eos" -> s"${pfx}_startup_eos"
    )
    var effIcapPrefix = "fame"
    var icapPfxIdx    = 0
    if enableIcap then
      while usedChanNames.contains(s"${effIcapPrefix}_icap") ||
        icapPortsForPrefix(effIcapPrefix).values.exists(usedWrapPorts.contains)
      do
        effIcapPrefix = s"fame_$icapPfxIdx"
        icapPfxIdx += 1
      usedChanNames += s"${effIcapPrefix}_icap"
      icapPortsForPrefix(effIcapPrefix).values.foreach(usedWrapPorts += _)
    val icapPortNames = icapPortsForPrefix(effIcapPrefix)

    val wrapFields = mutable.ArrayBuffer[
      (org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlBundleField, org.llvm.mlir.scalalib.capi.ir.Location)
    ](
      (bfApi.createFirrtlBundleField(effHostClockName, isFlip = true, clkType), loc),
      (bfApi.createFirrtlBundleField(effHostResetName, isFlip = true, u1Type), loc),
      (bfApi.createFirrtlBundleField(s"${effClockChPrefix}_sink_valid", isFlip = true, u1Type), loc),
      (bfApi.createFirrtlBundleField(s"${effClockChPrefix}_sink_ready", isFlip = false, u1Type), loc)
    )

    if multiClock then
      for cp <- clockPorts do
        wrapFields += ((
          bfApi.createFirrtlBundleField(s"${effClockChPrefix}_sink_bits_${cp.name}", isFlip = true, u1Type),
          loc
        ))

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

    // Pass through observation probe / open-bundle ports directly (forwarded via `firrtl.ref.define`)
    for pp <- probePorts do
      wrapFields += ((bfApi.createFirrtlBundleField(pp.name, isFlip = pp.direction == FirrtlDirection.In, pp.tpe), loc))

    // Optional Host-domain Freeze-Mode Bidirectional Memory Drain/Restore ports
    if hasMemDrain then
      for role <- Seq("en", "sel", "addr", "word", "we", "wdata", "data") do
        drainPortByRole.get(role).foreach { dp =>
          wrapFields += ((
            bfApi.createFirrtlBundleField(dp.name, isFlip = dp.direction == FirrtlDirection.In, dp.tpe),
            loc
          ))
        }

    // Optional Host-domain ICAPE3 Readback/Writeback + STARTUPE3 GSR Snapshot Restore ports
    if enableIcap then
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("csib"), isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("i"), isFlip = true, u32Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("rdwrb"), isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("avail"), isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("o"), isFlip = false, u32Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("prdone"), isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("prerror"), isFlip = false, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("gsr"), isFlip = true, u1Type), loc))
      wrapFields += ((bfApi.createFirrtlBundleField(icapPortNames("startup_eos"), isFlip = false, u1Type), loc))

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

    val hostClock = portVal(effHostClockName)
    val hostReset = portVal(effHostResetName)
    val clkValid  = portVal(s"${effClockChPrefix}_sink_valid")
    val clkReady  = portVal(s"${effClockChPrefix}_sink_ready")

    val zero1     = FirrtlIrUtils.emitConstUInt(body, 1, 0, loc)
    val one1      = FirrtlIrUtils.emitConstUInt(body, 1, 1, loc)
    val nHostRst  = FirrtlIrUtils.emitNot(body, hostReset, loc)
    val finishing = FirrtlIrUtils.emitWire(body, ns.newName("targetCycleFinishing"), u1Type, loc)

    // 6. Instantiate Target Island `<Top>_fame1_target`
    val innerFields =
      origPorts.map(p => bfApi.createFirrtlBundleField(p.name, isFlip = p.direction == FirrtlDirection.In, p.tpe))
    val innerInst   = summon[InstanceApi].op(
      moduleName = innerSym,
      instanceName = ns.newName("target"),
      nameKind = FirrtlNameKind.Interesting,
      location = loc,
      interface = innerFields,
      layers = Seq.empty
    )
    if !origLayersAttr.isNull then innerInst.operation.setInherentAttributeByName("layers", origLayersAttr)
    body.appendOwnedOperation(innerInst.operation)

    // Bind dedicated LTL monitor startup initialization reset directly to hostReset (independent of target reset/disable)
    monitorInitPort.foreach { p =>
      FirrtlIrUtils.emitConnect(body, innerInst.operation.getResult(p.index.toLong), hostReset, loc)
    }

    // Forward top-level observation probe / open-bundle ports directly via `firrtl.ref.define` / `firrtl.connect`
    def forwardProbeValue(outerVal: Value, innerVal: Value, tpe: Type, effIsIn: Boolean): Unit =
      if tpe.isRef then
        if effIsIn then FirrtlIrUtils.emitRefDefine(body, innerVal, outerVal, loc)
        else FirrtlIrUtils.emitRefDefine(body, outerVal, innerVal, loc)
      else if tpe.isOpenBundle || tpe.isBundle then
        val opApi    = summon[org.llvm.mlir.scalalib.capi.ir.OperationApi]
        val naApi    = summon[org.llvm.mlir.scalalib.capi.ir.NamedAttributeApi]
        val sfOpName = if tpe.isOpenBundle then "firrtl.opensubfield" else "firrtl.subfield"
        val n        = tpe.getBundleNumFields.toInt
        var i        = 0
        while i < n do
          val f    = tpe.getBundleFieldByIndex(i)
          val fIdx = i.toLong.integerAttrGet(32.integerTypeGet)
          val oSub = FirrtlIrUtils
            .insertOp(
              body,
              opApi.operationCreate(
                name = sfOpName,
                location = loc,
                namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, fIdx)),
                operands = Seq(outerVal),
                resultsTypes = Some(Seq(f.getType))
              ),
              None
            )
            .getResult(0)
          val iSub = FirrtlIrUtils
            .insertOp(
              body,
              opApi.operationCreate(
                name = sfOpName,
                location = loc,
                namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, fIdx)),
                operands = Seq(innerVal),
                resultsTypes = Some(Seq(f.getType))
              ),
              None
            )
            .getResult(0)
          forwardProbeValue(oSub, iSub, f.getType, effIsIn ^ f.getIsFlip)
          i += 1
      else if tpe.isVector then
        val elemT = tpe.getVectorElementType
        val n     = tpe.getVectorElementNum.toInt
        var i     = 0
        while i < n do
          val oSub =
            FirrtlIrUtils.insertOp(body, summon[SubindexApi].op(outerVal, BigInt(i), loc).operation, None).getResult(0)
          val iSub =
            FirrtlIrUtils.insertOp(body, summon[SubindexApi].op(innerVal, BigInt(i), loc).operation, None).getResult(0)
          forwardProbeValue(oSub, iSub, elemT, effIsIn)
          i += 1
      else if effIsIn then FirrtlIrUtils.emitConnect(body, innerVal, outerVal, loc)
      else FirrtlIrUtils.emitConnect(body, outerVal, innerVal, loc)

    for pp <- probePorts do
      forwardProbeValue(
        portVal(pp.name),
        innerInst.operation.getResult(pp.index.toLong),
        pp.tpe,
        pp.direction == FirrtlDirection.In
      )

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
      val tokBit = if multiClock then portVal(s"${effClockChPrefix}_sink_bits_${cp.name}") else one1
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

      val fpgaClkGateMod = if enableIcap then XilinxBufgctrlGateName else XilinxBufgceName
      val cgInstName     = ns.newName(s"${cp.name}_buffer")
      val cgInst         = FirrtlIrUtils.emitInstanceChoice(
        block = body,
        instanceName = cgInstName,
        optionName = PlatformOptionName,
        defaultModule = AbstractClockGateName,
        caseTargets = Seq(CaseXilinxFpga -> fpgaClkGateMod, CaseSimulation -> AbstractClockGateName),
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
      // In single-clock mode, `enReg` resets to `1` (target cycle 0 is immediately active), so `firedReg` MUST reset
      // to `0` so target cycle 0 waits for valid sink tokens and asserts `sink_ready` before ticking the target clock!
      // In multi-clock mode, `enReg` resets to `0` for the cycle-0 bootstrap clock-token fetch (`ceVal == 0`), so
      // `firedReg` resets to `1` and transitions to `!clkTokEn` once the first clock token arrives.
      val firedReg = FirrtlIrUtils.emitRegReset(
        body,
        ns.newName(s"${sc.name}_in_fired"),
        u1Type,
        hostClock,
        hostReset,
        if multiClock then one1 else zero1,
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

      def emitHeldScalarLeaf(
        tag:      String,
        liveLeaf: Value,
        holdEn:   Value,
        useHeld:  Value
      ): Value =
        val tpe = liveLeaf.getType
        if tpe.isAsyncReset then
          val liveU1  = FirrtlIrUtils.emitAsUInt(body, liveLeaf, loc)
          val holdReg =
            FirrtlIrUtils.emitRegReset(body, ns.newName(tag), u1Type, hostClock, hostReset, zero1, loc = loc)
          FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveU1, holdReg, loc), loc)
          FirrtlIrUtils.emitAsAsyncReset(body, FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveU1, loc), loc)
        else if tpe.isReset then
          val liveU1  = FirrtlIrUtils.emitAsUInt(body, liveLeaf, loc)
          val holdReg =
            FirrtlIrUtils.emitRegReset(body, ns.newName(tag), u1Type, hostClock, hostReset, zero1, loc = loc)
          FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveU1, holdReg, loc), loc)
          FirrtlIrUtils.emitResetCast(body, FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveU1, loc), loc)
        else
          val bitW = tpe.getBitWidth(ignoreFlip = true).toInt
          if bitW <= 0 then liveLeaf
          else if tpe.isUInt then
            val zeroW   = FirrtlIrUtils.emitConstUInt(body, bitW, 0, loc)
            val holdReg = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), tpe, hostClock, hostReset, zeroW, loc = loc)
            FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveLeaf, holdReg, loc), loc)
            FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveLeaf, loc)
          else
            val uW       = bitW.getUInt
            val zeroW    = FirrtlIrUtils.emitConstUInt(body, bitW, 0, loc)
            val liveBits = FirrtlIrUtils.emitBitCast(body, liveLeaf, uW, loc)
            val holdReg  = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), uW, hostClock, hostReset, zeroW, loc = loc)
            FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveBits, holdReg, loc), loc)
            val heldVal  = FirrtlIrUtils.emitBitCast(body, holdReg, tpe, loc)
            FirrtlIrUtils.emitMux(body, useHeld, heldVal, liveLeaf, loc)

      /** Recursively wires `outerVal <-> innerVal`, capturing every host->target (`effIsIn`) leaf on `holdEn` and
        * retaining the captured value whenever `useHeld == 1` (e.g. inactive sink domain OR already-fired bidirectional
        * source channel!), while connecting target->host (`!effIsIn`) leaves directly.
        */
      def connectChannelPortLeaves(
        tagPrefix: String,
        outerVal:  Value,
        innerVal:  Value,
        tpe:       Type,
        effIsIn:   Boolean,
        holdEn:    Value,
        useHeld:   Value
      ): Unit =
        if tpe.isBundle then
          val n = tpe.getBundleNumFields.toInt
          var i = 0
          while i < n do
            val f    = tpe.getBundleFieldByIndex(i)
            val oSub = FirrtlIrUtils
              .insertOp(body, summon[SubfieldApi].op(outerVal, BigInt(i), loc).operation, None)
              .getResult(0)
            val iSub = FirrtlIrUtils
              .insertOp(body, summon[SubfieldApi].op(innerVal, BigInt(i), loc).operation, None)
              .getResult(0)
            connectChannelPortLeaves(
              s"${tagPrefix}_${f.getName}",
              oSub,
              iSub,
              f.getType,
              effIsIn ^ f.getIsFlip,
              holdEn,
              useHeld
            )
            i += 1
        else if tpe.isVector then
          val elemT = tpe.getVectorElementType
          val n     = tpe.getVectorElementNum.toInt
          var i     = 0
          while i < n do
            val oSub = FirrtlIrUtils
              .insertOp(body, summon[SubindexApi].op(outerVal, BigInt(i), loc).operation, None)
              .getResult(0)
            val iSub = FirrtlIrUtils
              .insertOp(body, summon[SubindexApi].op(innerVal, BigInt(i), loc).operation, None)
              .getResult(0)
            connectChannelPortLeaves(s"${tagPrefix}_$i", oSub, iSub, elemT, effIsIn, holdEn, useHeld)
            i += 1
        else if effIsIn then
          val held = emitHeldScalarLeaf(s"${tagPrefix}_hold", outerVal, holdEn, useHeld)
          FirrtlIrUtils.emitConnect(body, innerVal, held, loc)
        else FirrtlIrUtils.emitConnect(body, outerVal, innerVal, loc)

      for p <- sc.ports do
        connectChannelPortLeaves(
          tagPrefix = s"${sc.name}_${p.name}",
          outerVal = portVal(payloadPortName(sc, p)),
          innerVal = innerInst.operation.getResult(p.index.toLong),
          tpe = p.tpe,
          effIsIn = p.direction == FirrtlDirection.In,
          holdEn = fire,
          useHeld = firedReg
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

    // 9. Wire FAME-1 Source Channels with cross-hierarchy channel-level `ccDeps` gating & reverse-subfield capture!
    val srcFiredRegs   = sourceChannels.map { oc =>
      FirrtlIrUtils.emitRegReset(
        body,
        ns.newName(s"${oc.name}_out_fired"),
        u1Type,
        hostClock,
        hostReset,
        zero1,
        loc = loc
      )
    }
    val srcValidWires  = sourceChannels.map { oc =>
      FirrtlIrUtils.emitWire(body, ns.newName(s"${oc.name}_out_valid_w"), u1Type, loc)
    }
    val srcFires       = sourceChannels.indices.toVector.map { oIdx =>
      FirrtlIrUtils.emitAnd(body, srcValidWires(oIdx), portVal(s"${sourceChannels(oIdx).name}_source_ready"), loc)
    }
    val srcFiredOrFire = sourceChannels.indices.toVector.map { oIdx =>
      FirrtlIrUtils.emitOr(body, srcFiredRegs(oIdx), srcFires(oIdx), loc)
    }

    def emitHeldRevLeaf(
      tag:      String,
      liveLeaf: Value,
      holdEn:   Value,
      useHeld:  Value
    ): Value =
      val tpe = liveLeaf.getType
      if tpe.isAsyncReset then
        val liveU1  = FirrtlIrUtils.emitAsUInt(body, liveLeaf, loc)
        val holdReg = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), u1Type, hostClock, hostReset, zero1, loc = loc)
        FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveU1, holdReg, loc), loc)
        FirrtlIrUtils.emitAsAsyncReset(body, FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveU1, loc), loc)
      else if tpe.isReset then
        val liveU1  = FirrtlIrUtils.emitAsUInt(body, liveLeaf, loc)
        val holdReg = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), u1Type, hostClock, hostReset, zero1, loc = loc)
        FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveU1, holdReg, loc), loc)
        FirrtlIrUtils.emitResetCast(body, FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveU1, loc), loc)
      else
        val bitW = tpe.getBitWidth(ignoreFlip = true).toInt
        if bitW <= 0 then liveLeaf
        else if tpe.isUInt then
          val zeroW   = FirrtlIrUtils.emitConstUInt(body, bitW, 0, loc)
          val holdReg = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), tpe, hostClock, hostReset, zeroW, loc = loc)
          FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveLeaf, holdReg, loc), loc)
          FirrtlIrUtils.emitMux(body, useHeld, holdReg, liveLeaf, loc)
        else
          val uW       = bitW.getUInt
          val zeroW    = FirrtlIrUtils.emitConstUInt(body, bitW, 0, loc)
          val liveBits = FirrtlIrUtils.emitBitCast(body, liveLeaf, uW, loc)
          val holdReg  = FirrtlIrUtils.emitRegReset(body, ns.newName(tag), uW, hostClock, hostReset, zeroW, loc = loc)
          FirrtlIrUtils.emitConnect(body, holdReg, FirrtlIrUtils.emitMux(body, holdEn, liveBits, holdReg, loc), loc)
          val heldVal  = FirrtlIrUtils.emitBitCast(body, holdReg, tpe, loc)
          FirrtlIrUtils.emitMux(body, useHeld, heldVal, liveLeaf, loc)

    def connectSourcePortLeaves(
      tagPrefix: String,
      outerVal:  Value,
      innerVal:  Value,
      tpe:       Type,
      effIsIn:   Boolean,
      holdEn:    Value,
      useHeld:   Value
    ): Unit =
      if tpe.isBundle then
        val n = tpe.getBundleNumFields.toInt
        var i = 0
        while i < n do
          val f    = tpe.getBundleFieldByIndex(i)
          val oSub = FirrtlIrUtils
            .insertOp(body, summon[SubfieldApi].op(outerVal, BigInt(i), loc).operation, None)
            .getResult(0)
          val iSub = FirrtlIrUtils
            .insertOp(body, summon[SubfieldApi].op(innerVal, BigInt(i), loc).operation, None)
            .getResult(0)
          connectSourcePortLeaves(
            s"${tagPrefix}_${f.getName}",
            oSub,
            iSub,
            f.getType,
            effIsIn ^ f.getIsFlip,
            holdEn,
            useHeld
          )
          i += 1
      else if tpe.isVector then
        val elemT = tpe.getVectorElementType
        val n     = tpe.getVectorElementNum.toInt
        var i     = 0
        while i < n do
          val oSub = FirrtlIrUtils
            .insertOp(body, summon[SubindexApi].op(outerVal, BigInt(i), loc).operation, None)
            .getResult(0)
          val iSub = FirrtlIrUtils
            .insertOp(body, summon[SubindexApi].op(innerVal, BigInt(i), loc).operation, None)
            .getResult(0)
          connectSourcePortLeaves(s"${tagPrefix}_$i", oSub, iSub, elemT, effIsIn, holdEn, useHeld)
          i += 1
      else if effIsIn then
        val held = emitHeldRevLeaf(s"${tagPrefix}_rev_hold", outerVal, holdEn, useHeld)
        FirrtlIrUtils.emitConnect(body, innerVal, held, loc)
      else FirrtlIrUtils.emitConnect(body, outerVal, innerVal, loc)

    for (oc, oIdx) <- sourceChannels.zipWithIndex do
      val vPort       = portVal(s"${oc.name}_source_valid")
      val rPort       = portVal(s"${oc.name}_source_ready")
      val clkDomEn    = clockEnableMap(oc.clockDomain)
      val notClkDomEn = FirrtlIrUtils.emitNot(body, clkDomEn, loc)
      val firedReg    = srcFiredRegs(oIdx)
      val notFired    = FirrtlIrUtils.emitNot(body, firedReg, loc)
      val useRevHeld  = FirrtlIrUtils.emitOr(body, firedReg, notClkDomEn, loc)

      val depSinkIdxs   =
        oc.ports.flatMap(p => portCcDeps.getOrElse(p.index, Set.empty)).flatMap(inPortToSinkIdx.get).distinct.sorted
      val depSrcIdxs    = rawSrcDeps(oIdx).toVector.sorted
      val depSrcTerms   = depSrcIdxs.map { depIdx =>
        val depClk = sourceChannels(depIdx).clockDomain
        if depClk == oc.clockDomain then srcFiredOrFire(depIdx)
        else
          FirrtlIrUtils.emitOr(
            body,
            FirrtlIrUtils.emitNot(body, clockEnableMap(depClk), loc),
            srcFiredOrFire(depIdx),
            loc
          )
      }
      val depTerms      = depSinkIdxs.flatMap(sinkValidByIdx.get) ++ depSrcTerms
      val notDrainTerms =
        if hasMemDrain then Seq(FirrtlIrUtils.emitNot(body, portVal(drainPortByRole("en").name), loc))
        else Seq.empty
      val validVal      =
        FirrtlIrUtils.emitAndAll(body, Seq(nHostRst, clkDomEn, notFired) ++ notDrainTerms ++ depTerms, loc)
      FirrtlIrUtils.emitConnect(body, srcValidWires(oIdx), validVal, loc)
      FirrtlIrUtils.emitConnect(body, vPort, srcValidWires(oIdx), loc)

      val fire     = srcFires(oIdx)
      val nextFire = FirrtlIrUtils.emitMux(body, finishing, zero1, FirrtlIrUtils.emitOr(body, firedReg, fire, loc), loc)
      FirrtlIrUtils.emitConnect(body, firedReg, nextFire, loc)

      for p <- oc.ports do
        connectSourcePortLeaves(
          tagPrefix = s"${oc.name}_${p.name}",
          outerVal = portVal(payloadPortName(oc, p)),
          innerVal = innerInst.operation.getResult(p.index.toLong),
          tpe = p.tpe,
          effIsIn = p.direction == FirrtlDirection.In,
          holdEn = fire,
          useHeld = useRevHeld
        )

      // Completion requires an actual transfer (`firedReg || (valid && ready)`), never `ready` alone while `valid == 0`!
      val chOk = FirrtlIrUtils.emitOr(body, notClkDomEn, srcFiredOrFire(oIdx), loc)
      readyCheckTerms += chOk

      newChannels += FameChannelRecord(
        name = s"${oc.name}_source",
        direction = "Source",
        kind = oc.kind,
        clockDomain = oc.clockDomain,
        portsJson =
          write(Vector(s"${oc.name}_source_valid", s"${oc.name}_source_ready") ++ oc.ports.map(payloadPortName(oc, _)))
      )

    // 10. Drive `targetCycleFinishing` & `clockChannel_sink_ready` (gated by `!hostReset` and `!fame_mem_drain_en`)
    val freezeGateTerms =
      if hasMemDrain then Seq(FirrtlIrUtils.emitNot(body, portVal(drainPortByRole("en").name), loc))
      else Seq.empty
    val allTerms        = (Seq(nHostRst, clkValid) ++ readyCheckTerms.toSeq) ++ freezeGateTerms
    val finExpr         = FirrtlIrUtils.emitAndAll(body, allTerms, loc)
    FirrtlIrUtils.emitConnect(body, finishing, finExpr, loc)
    FirrtlIrUtils.emitConnect(body, clkReady, finishing, loc)

    // 10b. Wire optional Freeze-Mode Memory Drain (one per-domain `BUFGCE`/`BUFGCTRL` synced to its target clock OR
    //      Freeze-Mode drain, so multi-clock memories remain 100% clock-isolated during normal execution and GSR-safe
    //      under `enableIcap`!)
    if hasMemDrain then
      val drainEnVal     = portVal(drainPortByRole("en").name)
      val fpgaClkGateMod = if enableIcap then XilinxBufgctrlGateName else XilinxBufgceName
      val drainGateTerm  = FirrtlIrUtils.emitAnd(body, drainEnVal, nHostRst, loc)
      val sortedClkDoms  = drainClkDomainMap.toVector.sortBy { case (dom, p) => (p.name, dom) }
      for (domName, clkPort) <- sortedClkDoms do
        val domClkCe      =
          if domName.nonEmpty && clockCeMap.contains(domName) then clockCeMap(domName)
          else clockCeMap(clockNames.head)
        val drainClkCe    = FirrtlIrUtils.emitOr(body, domClkCe, drainGateTerm, loc)
        val memCgBase     =
          if sortedClkDoms.size == 1 then "fame_mem_drain_clk_buffer"
          else
            s"fame_mem_drain_clk_buffer_${FirrtlIrUtils.sanitizeIdentFragment(
                if domName.nonEmpty then domName else clockNames.head
              )}"
        val memCgInstName = ns.newName(memCgBase)
        val memCgInst     = FirrtlIrUtils.emitInstanceChoice(
          block = body,
          instanceName = memCgInstName,
          optionName = PlatformOptionName,
          defaultModule = AbstractClockGateName,
          caseTargets = Seq(CaseXilinxFpga -> fpgaClkGateMod, CaseSimulation -> AbstractClockGateName),
          ports = cgPorts,
          loc = loc
        )
        FirrtlIrUtils.emitConnect(body, memCgInst.getResult(0), hostClock, loc)
        FirrtlIrUtils.emitConnect(body, memCgInst.getResult(1), drainClkCe, loc)
        FirrtlIrUtils.emitConnect(
          body,
          innerInst.operation.getResult(clkPort.index.toLong),
          memCgInst.getResult(2),
          loc
        )

      drainPortByRole.get("rst").foreach { rp =>
        FirrtlIrUtils.emitConnect(body, innerInst.operation.getResult(rp.index.toLong), hostReset, loc)
      }

      val drainChPorts = mutable.ArrayBuffer.empty[String]
      for role <- Seq("en", "sel", "addr", "word", "we", "wdata", "data") do
        drainPortByRole.get(role).foreach { dp =>
          val wVal = portVal(dp.name)
          val iVal = innerInst.operation.getResult(dp.index.toLong)
          if dp.direction == FirrtlDirection.In then FirrtlIrUtils.emitConnect(body, iVal, wVal, loc)
          else FirrtlIrUtils.emitConnect(body, wVal, iVal, loc)
          drainChPorts += dp.name
        }

      var drainChanName = "fame_mem_drain"
      var drainChanIdx  = 0
      while usedChanNames.contains(drainChanName) do
        drainChanName = s"fame_mem_drain_$drainChanIdx"
        drainChanIdx += 1
      usedChanNames += drainChanName

      newChannels += FameChannelRecord(
        name = drainChanName,
        direction = "Bidirectional",
        kind = "MemDrainChannel",
        clockDomain = "host_clock",
        portsJson = write(drainChPorts.toVector)
      )

    // 10c. Instantiate optional UltraScale+ `ICAPE3` + `STARTUPE3` (`GSR` snapshot restore) via `firrtl.instance_choice`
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
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(1), portVal(icapPortNames("csib")), loc)
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(2), portVal(icapPortNames("i")), loc)
      FirrtlIrUtils.emitConnect(body, icapInst.getResult(3), portVal(icapPortNames("rdwrb")), loc)
      FirrtlIrUtils.emitConnect(body, portVal(icapPortNames("avail")), icapInst.getResult(4), loc)
      FirrtlIrUtils.emitConnect(body, portVal(icapPortNames("o")), icapInst.getResult(5), loc)
      FirrtlIrUtils.emitConnect(body, portVal(icapPortNames("prdone")), icapInst.getResult(6), loc)
      FirrtlIrUtils.emitConnect(body, portVal(icapPortNames("prerror")), icapInst.getResult(7), loc)

      val startupInst = FirrtlIrUtils.emitInstanceChoice(
        block = body,
        instanceName = ns.newName("fame_startup"),
        optionName = PlatformOptionName,
        defaultModule = AbstractStartupStubName,
        caseTargets = Seq(CaseXilinxFpga -> XilinxStartupe3Name, CaseSimulation -> AbstractStartupStubName),
        ports = startupPorts,
        loc = loc
      )
      val zero4       = FirrtlIrUtils.emitConstUInt(body, 4, 0, loc)
      val ones4       = FirrtlIrUtils.emitConstUInt(body, 4, 0xf, loc)
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(0), portVal(icapPortNames("gsr")), loc) // GSR
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(1), zero1, loc)                         // GTS = 0 (IOs active)
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(2), one1, loc)                          // KEYCLEARB = 1
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(3), zero1, loc)                         // PACK = 0
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(4), zero1, loc)                         // USRCCLKO = 0
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(5), one1, loc)                          // USRCCLKTS = 1
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(6), one1, loc)                          // USRDONEO = 1
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(7), one1, loc)                          // USRDONETS = 1
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(8), zero4, loc)                         // DO = 4'h0
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(9), ones4, loc)                         // DTS = 4'hF
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(10), one1, loc)                         // FCSBO = 1
      FirrtlIrUtils.emitConnect(body, startupInst.getResult(11), one1, loc)                         // FCSBTS = 1
      FirrtlIrUtils.emitConnect(body, portVal(icapPortNames("startup_eos")), startupInst.getResult(14), loc)

      newChannels += FameChannelRecord(
        name = s"${effIcapPrefix}_icap",
        direction = "Bidirectional",
        kind = "IcapReadbackChannel",
        clockDomain = "host_clock",
        portsJson = write(
          Vector(
            icapPortNames("csib"),
            icapPortNames("i"),
            icapPortNames("rdwrb"),
            icapPortNames("avail"),
            icapPortNames("o"),
            icapPortNames("prdone"),
            icapPortNames("prerror"),
            icapPortNames("gsr"),
            icapPortNames("startup_eos")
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
      name = s"${effClockChPrefix}_sink",
      direction = "Sink",
      kind = "ClockChannel",
      clockDomain = clockNames.mkString(","),
      portsJson = write(clkPortsForPrefix(effClockChPrefix))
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
  val PlatformOptionName:      String = "FamePlatform"
  val CaseXilinxFpga:          String = "XilinxFpga"
  val CaseSimulation:          String = "Simulation"
  val AbstractClockGateName:   String = "AbstractClockGate"
  val XilinxBufgceName:        String = "BUFGCE"
  val XilinxBufgctrlName:      String = "BUFGCTRL"
  val XilinxBufgctrlGateName:  String = "FameXilinxBufgctrlGate"
  val AbstractIcapStubName:    String = "AbstractIcapStub"
  val XilinxIcape3Name:        String = "ICAPE3"
  val AbstractStartupStubName: String = "AbstractStartupStub"
  val XilinxStartupe3Name:     String = "STARTUPE3"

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

  /** Behavioral RTL simulation stub for `AbstractStartupStub` (`@Simulation` case of `@FamePlatform`). */
  val abstractStartupStubVerilog: String =
    """// SPDX-License-Identifier: Apache-2.0
      |`ifndef ABSTRACTSTARTUPSTUB
      |`define ABSTRACTSTARTUPSTUB
      |module AbstractStartupStub (
      |  input  wire       GSR,
      |  input  wire       GTS,
      |  input  wire       KEYCLEARB,
      |  input  wire       PACK,
      |  input  wire       USRCCLKO,
      |  input  wire       USRCCLKTS,
      |  input  wire       USRDONEO,
      |  input  wire       USRDONETS,
      |  input  wire [3:0] DO,
      |  input  wire [3:0] DTS,
      |  input  wire       FCSBO,
      |  input  wire       FCSBTS,
      |  output wire       CFGCLK,
      |  output wire       CFGMCLK,
      |  output wire       EOS,
      |  output wire       PREQ,
      |  output wire [3:0] DI
      |);
      |  assign CFGCLK  = 1'b0;
      |  assign CFGMCLK = 1'b0;
      |  assign EOS     = 1'b1;
      |  assign PREQ    = 1'b0;
      |  assign DI      = 4'h0;
      |endmodule
      |`endif
      |""".stripMargin
end Fame1TransformPass
