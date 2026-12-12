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
  tag:           T,
  sourceModule:  String,
  instancePath:  String,
  resolvedValue: Value,
  layerPath:     Vector[String],
  rootClockPort: String,
  innerType:     Type)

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
    tag:            T,
    sourceModule:   String,
    relInstPath:    Vector[String],
    portName:       String,
    localClockPort: String,
    layerPath:      Vector[String],
    innerType:      Type,
    probeType:      Type)

  private def probeTypeFor(
    innerType: Type,
    layerPath: Vector[String]
  )(
    using Arena,
    Context
  ): Type =
    if layerPath.isEmpty then innerType.getRef(forceable = false)
    else innerType.getRef(forceable = false, layers = layerPath)

  /** Routes every `ProbeSource` up to `Top` via FIRRTL Probes and resolves them into normal SSA values inside `Top`.
    *
    * If a source is already directly inside `Top` itself (e.g. standalone single-module test), returns its signal value
    * directly (or after hoisting if inside a layerblock? Wait: if inside a layerblock of `Top`, `Top` itself enables
    * the layer or exposes it). For normal hierarchical designs where `DUT` is instantiated inside `Top`, `Top` receives
    * `firrtl.ref.resolve` results cleanly outside `DUT`.
    */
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
          // Source is already in Top itself: if inside a layerblock, emit a local probe on a tiny wire/direct ref
          if src.layerPath.nonEmpty then FirrtlIrUtils.addLayerToModule(modOp, src.layerPath)
          resolvedTop += ResolvedProbe(
            tag = src.tag,
            sourceModule = src.moduleName,
            instancePath = mName,
            resolvedValue = src.signal,
            layerPath = src.layerPath,
            rootClockPort = src.localClockPort,
            innerType = innerTpe
          )
        else
          val pName = ns.newName(s"$portPrefix${src.suggestedName}")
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

      // 2. Child instance propagated probes
      val instOps = graph.instancesIn(modOp)
      for instOp <- instOps do
        val iName      = instOp.getInherentAttributeByName("name").stringAttrGetValue
        val cMod       = instOp.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
        val childProps = modProbes.getOrElse(cMod, Vector.empty)
        if childProps.nonEmpty then
          val resolvedClocks = childProps.map { cp =>
            graph.traceClockThroughInstance(modOp, instOp, cp.localClockPort).getOrElse(cp.localClockPort)
          }
          val oldResCount    = instOp.getNumResults.toInt
          val extraPorts     = childProps.map(cp => (cp.portName, cp.probeType, FirrtlDirection.Out))
          val newInst        = FirrtlIrUtils.rebuildInstanceWithAppendedPorts(instOp, extraPorts)
          for (cp, idx) <- childProps.zipWithIndex do
            val childProbeVal = newInst.getResult((oldResCount + idx).toLong)
            val parentClk     = resolvedClocks(idx)
            val newPath       = iName +: cp.relInstPath
            if isTop then
              // Common ancestor Top enables the layer (Syntheke Observer pattern) and resolves the probe
              if cp.layerPath.nonEmpty then FirrtlIrUtils.addLayerToModule(modOp, cp.layerPath)
              val resVal = FirrtlIrUtils.emitRefResolve(body, childProbeVal, loc)
              resolvedTop += ResolvedProbe(
                tag = cp.tag,
                sourceModule = cp.sourceModule,
                instancePath = (mName +: newPath).mkString("."),
                resolvedValue = resVal,
                layerPath = cp.layerPath,
                rootClockPort = parentClk,
                innerType = cp.innerType
              )
            else
              val pName = ns.newName(s"${portPrefix}${iName}_${cp.portName.stripPrefix(portPrefix)}")
              val pPort = FirrtlIrUtils.appendPortToModule(modOp, pName, cp.probeType, FirrtlDirection.Out, loc)
              FirrtlIrUtils.emitRefDefine(body, pPort, childProbeVal, loc)
              outBuf += PropagatedProbe(
                tag = cp.tag,
                sourceModule = cp.sourceModule,
                relInstPath = newPath,
                portName = pName,
                localClockPort = parentClk,
                layerPath = cp.layerPath,
                innerType = cp.innerType,
                probeType = cp.probeType
              )

      if !isTop && outBuf.nonEmpty then modProbes(mName) = outBuf.toVector

    resolvedTop.toVector
end ProbeWiringHelper
