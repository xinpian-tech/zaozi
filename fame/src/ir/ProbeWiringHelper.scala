// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.ir

import scala.collection.mutable

import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlDirection, TypeApi as FirrtlTypeApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type, Value, given}

import java.lang.foreign.Arena

/** One DUT-internal signal to be exposed outward via FIRRTL Probes (preserving its enclosing FIRRTL Layer). */
final case class ProbeSource[T](
  moduleName:     String,
  signal:         Value,
  defineBlock:    Block,
  layerPath:      Vector[String],
  localClockPort: String,
  suggestedName:  String,
  tag:            T)

/** A probed DUT signal resolved at the enclosing wrapper (`resolveRoot`) into a normal data value ready to feed an
  * external sibling Monitor or Telemetry Encoder module (exact Syntheke Observer pattern).
  */
final case class ResolvedProbe[T](
  tag:               T,
  sourceModule:      String,
  topName:           String,
  instancePathSteps: Vector[FirrtlIrUtils.InstancePathStep],
  resolvedValue:     Value,
  layerPath:         Vector[String],
  rootClockPort:     String,
  innerType:         Type,
  alternativeTags: Vector[(String, T)] = Vector.empty):
  def instancePath: String = FirrtlIrUtils.formatInstancePath(topName, instancePathSteps)

/** Modern CIRCT FIRRTL-Probe hierarchical observation utility (replaces legacy FireSim `BridgeTopWiring`).
  *
  * Propagates signals bottom-up strictly via output `!firrtl.probe<T>` / `!firrtl.probe<T, @Layer>` ports (`ref.send` +
  * `ref.cast` + `ref.define`) without adding any non-probe hardware ports to DUT modules and without stripping FIRRTL
  * Layers. At the common ancestor `Top` wrapper, enables the required layers on `Top` and emits `firrtl.ref.resolve` so
  * sibling external Monitor / Telemetry Encoder modules receive ordinary hardware inputs.
  *
  * Down-stream lowering:
  *   - Simulation: default `firtool` lowers probes to zero-port SV XMR (`bind` + hierarchical ref).
  *   - Vivado FPGA: `enable_layers` + CIRCT `--firrtl-specialize-layers` + `--firrtl-probes-to-signals` converts probes
  *     cleanly into pure synthesizable ports with zero XMR.
  */
object ProbeWiringHelper:

  private final case class PropagatedProbe[T](
    tag:             T,
    sourceModule:    String,
    relInstPath:     Vector[FirrtlIrUtils.InstancePathStep],
    portName:        String,
    localClockPort:  String,
    layerPath:       Vector[String],
    innerType:       Type,
    probeType:       Type,
    alternativeTags: Vector[(String, T)] = Vector.empty)

  private final case class PlannedPort(
    portName:       String,
    localClockPort: String,
    layerPath:      Vector[String],
    innerType:      Type,
    probeType:      Type)

  private def mergeLayersOrThrow(
    instLayers: Vector[String],
    childLayer: Vector[String],
    iName:      String,
    mName:      String,
    portName:   String,
    sourceMod:  String
  ): Vector[String] =
    if instLayers.isEmpty then childLayer
    else if childLayer.isEmpty then instLayers
    else if childLayer.startsWith(instLayers) then childLayer
    else if instLayers.startsWith(childLayer) then instLayers
    else
      throw new IllegalStateException(
        s"ProbeWiringHelper: incompatible sibling layers @${instLayers.mkString("::@")} (enclosing instance '$iName' in '$mName') and @${childLayer
            .mkString("::@")} (probe '$portName' from '$sourceMod')"
      )

  private def probeTypeFor(
    innerType: Type,
    layerPath: Vector[String]
  )(
    using Arena,
    Context
  ): Type =
    if layerPath.isEmpty then innerType.getRef(forceable = false)
    else innerType.getRef(forceable = false, layers = layerPath)

  /** Read-only zero-mutation preflight verifying `firrtl.instance_choice` symmetry (including `localClockPort`), strict
    * clock traceability, and layer compatibility across all modules before mutating any IR.
    */
  private def preflightCheck[T](
    graph:      InstanceGraph,
    srcByMod:   Map[String, Seq[ProbeSource[T]]],
    portPrefix: String
  )(
    using Arena,
    Context
  ): Unit =
    val planned = mutable.HashMap.empty[String, Vector[PlannedPort]]
    for modOp <- graph.postorderModules do
      val mName  = FirrtlIrUtils.moduleName(modOp)
      val isTop  = mName == graph.topName
      val ns     = ModuleNamespace.fromModule(modOp)
      val outBuf = mutable.ArrayBuffer.empty[PlannedPort]

      for src <- srcByMod.getOrElse(mName, Seq.empty) do
        val innerTpe = src.signal.getType
        val pTpe     = probeTypeFor(innerTpe, src.layerPath)
        if !isTop then
          val pName = ns.newName(s"$portPrefix${FirrtlIrUtils.sanitizeIdentFragment(src.suggestedName)}")
          outBuf += PlannedPort(pName, src.localClockPort, src.layerPath, innerTpe, pTpe)

      for (instOp, step) <- graph.indexedInstancesIn(modOp) do
        val iName       = step.name
        val targetMods  = FirrtlIrUtils.instanceTargetModules(instOp).distinct
        val targetPlans = targetMods.map(tm => tm -> planned.getOrElse(tm, Vector.empty))
        val childPlans  =
          if instOp.getName.str == "firrtl.instance_choice" then
            val nonEmpty = targetPlans.filter(_._2.nonEmpty)
            if nonEmpty.isEmpty then Vector.empty
            else
              val refPlans = nonEmpty.head._2
              val allMatch = targetPlans.forall { case (_, ps) =>
                ps.size == refPlans.size && ps.zip(refPlans).forall { case (a, b) =>
                  a.portName == b.portName &&
                  a.layerPath == b.layerPath &&
                  a.localClockPort == b.localClockPort &&
                  a.probeType.equal(b.probeType)
                }
              }
              if !allMatch then
                throw new IllegalStateException(
                  s"ProbeWiringHelper: firrtl.instance_choice '$iName' in module '$mName' has asymmetric probe ports across target modules ${targetMods
                      .mkString(", ")} (all alternatives must expose matching portName, layerPath, localClockPort, and probeType)"
                )
              refPlans
          else targetPlans.headOption.map(_._2).getOrElse(Vector.empty)

        if childPlans.nonEmpty then
          val instLayers = FirrtlIrUtils.enclosingLayerPath(instOp)
          val safeIName  = FirrtlIrUtils.sanitizeIdentFragment(iName)
          for cp <- childPlans do
            val parentClk = graph
              .traceClockThroughInstanceStrict(modOp, instOp, cp.localClockPort)
              .getOrElse(
                throw new IllegalStateException(
                  s"ProbeWiringHelper: unable to strictly trace clock port '${cp.localClockPort}' on instance '$iName' in module '$mName' to a parent clock port"
                )
              )
            val outLayer  = mergeLayersOrThrow(instLayers, cp.layerPath, iName, mName, cp.portName, targetMods.head)
            val outPTpe   = probeTypeFor(cp.innerType, outLayer)
            if !isTop then
              val pName = ns.newName(s"${portPrefix}${safeIName}_${cp.portName.stripPrefix(portPrefix)}")
              outBuf += PlannedPort(pName, parentClk, outLayer, cp.innerType, outPTpe)

      if !isTop && outBuf.nonEmpty then planned(mName) = outBuf.toVector

  /** Routes every `ProbeSource` up to `Top` via FIRRTL Probes and resolves them into normal SSA values inside `Top`. */
  def exposeAndResolveInTop[T](
    circuit:    Operation,
    sources:    Seq[ProbeSource[T]],
    portPrefix: String
  )(
    using Arena,
    Context
  ): Vector[ResolvedProbe[T]] =
    if sources.isEmpty then return Vector.empty

    val graph       = InstanceGraph.build(circuit)
    val srcByMod    = sources.groupBy(_.moduleName)
    preflightCheck(graph, srcByMod, portPrefix)
    val modProbes   = mutable.HashMap.empty[String, Vector[PropagatedProbe[T]]]
    val resolvedTop = mutable.ArrayBuffer.empty[ResolvedProbe[T]]
    val loc         = FirrtlIrUtils.unknownLoc

    for modOp <- graph.postorderModules do
      val mName  = FirrtlIrUtils.moduleName(modOp)
      val isTop  = mName == graph.topName
      val body   = FirrtlIrUtils.moduleBody(modOp)
      val ns     = ModuleNamespace.fromModule(modOp)
      val outBuf = mutable.ArrayBuffer.empty[PropagatedProbe[T]]

      // 1. Local probe sources in this module
      for src <- srcByMod.getOrElse(mName, Seq.empty) do
        val innerTpe = src.signal.getType
        val pTpe     = probeTypeFor(innerTpe, src.layerPath)
        if isTop then
          // Source is already in Top itself: if inside a layerblock or `when`, route via a top-level probe wire so
          // the resolved value dominates Top's body block without SSA dominance violations.
          if src.layerPath.nonEmpty then FirrtlIrUtils.addLayerToModule(modOp, src.layerPath)
          val topBodyPtr = org.llvm.mlir.MlirBlock.ptr(body.segment).address
          val defBlkPtr  = org.llvm.mlir.MlirBlock.ptr(src.defineBlock.segment).address
          val resVal     =
            if defBlkPtr == topBodyPtr then src.signal
            else
              var anc    = src.defineBlock.getParentOperation
              while !anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address != topBodyPtr do
                anc = anc.getParentOperation
              val probeW = FirrtlIrUtils.emitWire(
                body,
                ns.newName(s"_fame_top_${FirrtlIrUtils.sanitizeIdentFragment(src.suggestedName)}"),
                pTpe,
                loc,
                before = Option.when(
                  !anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address == topBodyPtr
                )(anc)
              )
              val sent   = FirrtlIrUtils.emitRefSend(src.defineBlock, src.signal, loc)
              val typed  =
                if src.layerPath.nonEmpty then FirrtlIrUtils.emitRefCast(src.defineBlock, sent, pTpe, loc)
                else sent
              FirrtlIrUtils.emitRefDefine(src.defineBlock, probeW, typed, loc)
              FirrtlIrUtils.emitRefResolve(body, probeW, loc)
          resolvedTop += ResolvedProbe(
            tag = src.tag,
            sourceModule = src.moduleName,
            topName = graph.topName,
            instancePathSteps = Vector.empty,
            resolvedValue = resVal,
            layerPath = src.layerPath,
            rootClockPort = src.localClockPort,
            innerType = innerTpe
          )
        else
          val pName = ns.newName(s"$portPrefix${FirrtlIrUtils.sanitizeIdentFragment(src.suggestedName)}")
          val pPort = FirrtlIrUtils.appendPortToModule(modOp, pName, pTpe, FirrtlDirection.Out, loc)
          val sent  = FirrtlIrUtils.emitRefSend(src.defineBlock, src.signal, loc)
          val typed =
            if src.layerPath.nonEmpty then FirrtlIrUtils.emitRefCast(src.defineBlock, sent, pTpe, loc)
            else sent
          FirrtlIrUtils.emitRefDefine(src.defineBlock, pPort, typed, loc)
          outBuf += PropagatedProbe(
            tag = src.tag,
            sourceModule = src.moduleName,
            relInstPath = Vector.empty,
            portName = pName,
            localClockPort = src.localClockPort,
            layerPath = src.layerPath,
            innerType = innerTpe,
            probeType = pTpe
          )

      // 2. Child instance propagated probes (including child instances inside `firrtl.layerblock` or `firrtl.when`,
      //    and `firrtl.instance_choice` targets)
      val indexedInsts = graph.indexedInstancesIn(modOp)
      for (instOp, step) <- indexedInsts do
        val iName       = step.name
        val targetMods  = FirrtlIrUtils.instanceTargetModules(instOp).distinct
        val targetProps = targetMods.map(tm => tm -> modProbes.getOrElse(tm, Vector.empty))
        val childProps  =
          if instOp.getName.str == "firrtl.instance_choice" then
            val nonEmpty = targetProps.filter(_._2.nonEmpty)
            if nonEmpty.isEmpty then Vector.empty
            else
              val refProps = nonEmpty.head._2
              val allMatch = targetProps.forall { case (_, ps) =>
                ps.size == refProps.size && ps.zip(refProps).forall { case (a, b) =>
                  a.portName == b.portName &&
                  a.layerPath == b.layerPath &&
                  a.localClockPort == b.localClockPort &&
                  a.probeType.equal(b.probeType)
                }
              }
              if !allMatch then
                throw new IllegalStateException(
                  s"ProbeWiringHelper: firrtl.instance_choice '$iName' in module '$mName' has asymmetric probe ports across target modules ${targetMods
                      .mkString(", ")} (all alternatives must expose matching portName, layerPath, localClockPort, and probeType)"
                )
              // Preserve `(sourceModule, tag)` metadata for all non-head alternatives alongside the primary probe
              refProps.zipWithIndex.map { case (rp, idx) =>
                val extraAlts = nonEmpty.tail.flatMap { case (_, altPs) =>
                  val ap = altPs(idx)
                  (ap.sourceModule, ap.tag) +: ap.alternativeTags
                }
                rp.copy(alternativeTags = rp.alternativeTags ++ extraAlts)
              }
          else targetProps.headOption.map(_._2).getOrElse(Vector.empty)
        if childProps.nonEmpty then
          val instBlock      = instOp.getBlock
          val instLayers     = FirrtlIrUtils.enclosingLayerPath(instOp)
          val outerWhenOpt   = FirrtlIrUtils.outermostEnclosingWhen(instOp)
          val resolvedClocks = childProps.map { cp =>
            graph
              .traceClockThroughInstanceStrict(modOp, instOp, cp.localClockPort)
              .getOrElse(
                throw new IllegalStateException(
                  s"ProbeWiringHelper: unable to strictly trace clock port '${cp.localClockPort}' on instance '$iName' in module '$mName' to a parent clock port"
                )
              )
          }
          val oldResCount    = instOp.getNumResults.toInt
          val extraPorts     = childProps.map(cp => (cp.portName, cp.probeType, FirrtlDirection.Out))
          val newInst        = FirrtlIrUtils.rebuildInstanceWithAppendedPorts(instOp, extraPorts)
          val safeIName      = FirrtlIrUtils.sanitizeIdentFragment(iName)
          for (cp, idx) <- childProps.zipWithIndex do
            val childProbeVal = newInst.getResult((oldResCount + idx).toLong)
            val parentClk     = resolvedClocks(idx)
            val newPath       = step +: cp.relInstPath
            val outLayer      = mergeLayersOrThrow(instLayers, cp.layerPath, iName, mName, cp.portName, cp.sourceModule)
            val outPTpe       = probeTypeFor(cp.innerType, outLayer)
            val srcRef        =
              if outLayer != cp.layerPath then FirrtlIrUtils.emitRefCast(instBlock, childProbeVal, outPTpe, loc)
              else childProbeVal

            if isTop then
              // Common ancestor Top enables the layer (Syntheke Observer pattern) and resolves the probe.
              // When the child instance sits inside `firrtl.when` or `firrtl.layerblock`, forward the probe
              // unconditionally through a top-level probe wire (`firrtl.ref.define` is unconditional in FIRRTL even
              // inside `when`, preserving the child's live signal without zero-gating by the parent `when` condition!).
              if outLayer.nonEmpty then FirrtlIrUtils.addLayerToModule(modOp, outLayer)
              val resVal =
                if outerWhenOpt.isDefined || instLayers.nonEmpty then
                  val topBody    = FirrtlIrUtils.moduleBody(modOp)
                  val topBodyPtr = org.llvm.mlir.MlirBlock.ptr(topBody.segment).address
                  var anc        = newInst
                  while !anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address != topBodyPtr do
                    anc = anc.getParentOperation
                  val probeW     = FirrtlIrUtils.emitWire(
                    topBody,
                    ns.newName(s"_fame_wi_${safeIName}_${cp.portName.stripPrefix(portPrefix)}"),
                    outPTpe,
                    loc,
                    before = Option.when(
                      !anc.isNull && org.llvm.mlir.MlirBlock.ptr(anc.getBlock.segment).address == topBodyPtr
                    )(anc)
                  )
                  FirrtlIrUtils.emitRefDefine(instBlock, probeW, srcRef, loc)
                  FirrtlIrUtils.emitRefResolve(topBody, probeW, loc)
                else FirrtlIrUtils.emitRefResolve(instBlock, srcRef, loc)
              resolvedTop += ResolvedProbe(
                tag = cp.tag,
                sourceModule = cp.sourceModule,
                topName = graph.topName,
                instancePathSteps = newPath,
                resolvedValue = resVal,
                layerPath = outLayer,
                rootClockPort = parentClk,
                innerType = cp.innerType,
                alternativeTags = cp.alternativeTags
              )
            else
              // Non-top module: `firrtl.ref.define` directly onto the module's probe output port preserves the child's
              // unconditional live probe value even when the child instance sits inside `firrtl.when`.
              val pName = ns.newName(s"${portPrefix}${safeIName}_${cp.portName.stripPrefix(portPrefix)}")
              val pPort = FirrtlIrUtils.appendPortToModule(modOp, pName, outPTpe, FirrtlDirection.Out, loc)
              FirrtlIrUtils.emitRefDefine(instBlock, pPort, srcRef, loc)
              outBuf += PropagatedProbe(
                tag = cp.tag,
                sourceModule = cp.sourceModule,
                relInstPath = newPath,
                portName = pName,
                localClockPort = parentClk,
                layerPath = outLayer,
                innerType = cp.innerType,
                probeType = outPTpe,
                alternativeTags = cp.alternativeTags
              )

      if !isTop && outBuf.nonEmpty then modProbes(mName) = outBuf.toVector

    resolvedTop.toVector
end ProbeWiringHelper
