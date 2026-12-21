// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, FirrtlTypeAlgebra, ZaoziFirrtlPass}
import me.jiuyang.zaozi.fame.om.{FameOm, FameOmSnapshot}
import me.jiuyang.zaozi.fame.passes.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, Module as MlirModule, Operation, given}
import org.llvm.mlir.scalalib.capi.pass.{PassManager, PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}

import java.lang.foreign.Arena

enum TargetPlatform:
  case XilinxFpga, Simulation

/** Configuration for the modern CIRCT / Syntheke FAME Golden Gate compilation pipeline. */
final case class GoldenGateConfig(
  platform:                 TargetPlatform = TargetPlatform.XilinxFpga,
  codecCase:                String = ZeroSkipRleCodec.caseName,
  codecs:                   Seq[FameCompressionCodec] = Seq(ZeroSkipRleCodec, SparseChunkCodec),
  defaultFlitWidth:         Int = 64,
  coerceAsyncReset:         Boolean = true,
  synthLtl:                 Boolean = true,
  ltlBoundedLivenessCycles: Option[Int] = None,
  ltlAssumeMode:            LtlAssumeMode = LtlAssumeMode.Strip,
  extractSignals:           Boolean = true,
  encodeTelemetry:          Boolean = true,
  enableStateSnapshot:      Boolean = false,
  preserveStateDontTouch:   Boolean = true,
  enableMemFreezeDrain:     Boolean = true,
  enableIcapBridge:         Boolean = true,
  memDrainChunkBits:        Int = 64,
  fame1Transform:           Boolean = true,
  dutModuleName:            Option[String] = None,
  enableLayersForFpga:      Boolean = true)

/** Output artifacts produced by [[GoldenGatePipeline.compileToVerilog]]. */
final case class GoldenGateResult(
  verilog: String,
  om:      FameOmSnapshot,
  xdc:     String,
  rtlTs:   Option[me.jiuyang.zaozi.fame.snapshot.BooleanTransitionSystem] = None)

/** Composable driver for Zaozi's modern CIRCT / Syntheke FAME ExternalPasses.
  *
  * Every pass is a pure MLIR-to-MLIR `ExternalPass` (`ZaoziFirrtlPass`) communicating solely via FIRRTL IR, probes,
  * attributes, and native CIRCT FAME OM (`firrtl.class @FameMetadata` -> `om.class @FameMetadata` evaluated via
  * `omlib`). Platform clock gating (`@FamePlatform`) and telemetry compression (`@FameCodec`) use CIRCT native
  * `firrtl.instance_choice` + `--firrtl-specialize-option`.
  */
object GoldenGatePipeline:

  /** Ordered list of enabled independent FAME MLIR ExternalPasses. */
  def passes(
    cfg: GoldenGateConfig = GoldenGateConfig()
  ): Vector[ZaoziFirrtlPass] =
    val buf = Vector.newBuilder[ZaoziFirrtlPass]
    if cfg.coerceAsyncReset then buf += new CoerceAsyncToSyncResetPass(dutModuleName = cfg.dutModuleName)
    if cfg.synthLtl then
      buf += new LtlSynthesisPass(
        boundedLivenessCycles = cfg.ltlBoundedLivenessCycles,
        assumeMode = cfg.ltlAssumeMode,
        dutModuleName = cfg.dutModuleName
      )
    if cfg.extractSignals then
      buf += new SignalExtractPass(defaultFlitWidth = cfg.defaultFlitWidth, dutModuleName = cfg.dutModuleName)
    if cfg.encodeTelemetry then
      val defCodec = cfg.codecs.find(_.caseName == cfg.codecCase).orElse(cfg.codecs.headOption)
      buf += new TelemetryEncoderPass(codecs = cfg.codecs, defaultCodec = defCodec)
    if cfg.enableStateSnapshot then
      buf += new StateSnapshotPass(
        preserveStateDontTouch = cfg.preserveStateDontTouch,
        enableMemFreezeDrain = cfg.enableMemFreezeDrain,
        enableIcapBridge = cfg.enableIcapBridge,
        memDrainChunkBits = cfg.memDrainChunkBits,
        dutModuleName = cfg.dutModuleName
      )
    if cfg.fame1Transform then buf += new Fame1TransformPass()
    buf.result()

  /** Adds all enabled FAME ExternalPasses to an existing MLIR `PassManager`. */
  def populate(
    pm:         PassManager,
    cfg:        GoldenGateConfig = GoldenGateConfig(),
    rootOpName: String = "builtin.module"
  )(
    using Arena,
    Context
  ): Unit =
    passes(cfg).foreach(_.addToPassManager(pm, rootOpName))

  /** Runs only the FAME FIRRTL passes on `rootOp` (without lowering to HW/SV), verifying MLIR validity at every step.
    */
  def runPasses(
    rootOp: Operation,
    cfg:    GoldenGateConfig = GoldenGateConfig()
  )(
    using Arena,
    Context
  ): Unit =
    val rootName = rootOp.getName.str
    val pm       = summon[PassManagerApi].passManagerCreateOnOperation(rootName)
    try
      pm.enableVerifier(true)
      populate(pm, cfg, rootName)
      val res = pm.runOnOp(rootOp)
      if res.failed then throw new IllegalStateException("GoldenGatePipeline FIRRTL pass execution failed")
    finally pm.destroy()

  /** Configures CIRCT `select_inst_choice` and (for FPGA) `enable_layers` attributes on `firrtl.circuit`. */
  private def configureCircuitSpecialization(
    rootOp: Operation,
    cfg:    GoldenGateConfig
  )(
    using Arena,
    Context
  ): (Boolean, Boolean) =
    val circuit = FirrtlIrUtils.findCircuit(rootOp)
    val cBody   = circuit.getFirstRegion.getFirstBlock
    val cOps    = FirrtlIrUtils.opsIn(cBody)

    // 1. Select `firrtl.option` cases for CIRCT native `--firrtl-specialize-option`
    val declaredOpts = cOps.collect {
      case op if op.getName.str == "firrtl.option" =>
        op.getInherentAttributeByName("sym_name").stringAttrGetValue
    }.toSet

    val choices = scala.collection.mutable.ArrayBuffer.empty[String]
    if declaredOpts.contains(Fame1TransformPass.PlatformOptionName) then
      val platCase = cfg.platform match
        case TargetPlatform.XilinxFpga => Fame1TransformPass.CaseXilinxFpga
        case TargetPlatform.Simulation => Fame1TransformPass.CaseSimulation
      choices += s"${Fame1TransformPass.PlatformOptionName}=$platCase"
    if declaredOpts.contains(FameCompressionCodec.OptionName) then
      choices += s"${FameCompressionCodec.OptionName}=${cfg.codecCase}"

    if choices.nonEmpty then
      circuit.setInherentAttributeByName(
        "select_inst_choice",
        choices.toSeq.map(_.stringAttrGet).arrayAttrGet
      )

    // 2. When `enableLayersForFpga` is set, inline enabled layers and lower read-only FIRRTL Probes into flat
    //    synthesizable output ports (zero `bind`, zero XMR) so both FPGA synthesis and FAME-1 Verilator meta-simulation
    //    execute identical self-contained RTL (differing only in `@FamePlatform` instance_choice primitives).
    val runFpgaProbesToSignals = cfg.enableLayersForFpga
    if runFpgaProbesToSignals then lowerProbesForFpga(circuit)

    (choices.nonEmpty, runFpgaProbesToSignals)

  /** Inlines `firrtl.layerblock`s and lowers non-forceable `!firrtl.probe<T, ...>` ports/ops to plain synthesizable
    * output ports + `firrtl.matchingconnect` for FPGA synthesis targets (zero `bind`, zero XMR).
    */
  private[fame] def lowerProbesForFpga(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val cBody = circuit.getFirstRegion.getFirstBlock

    // Read-only zero-mutation preflight: reject forceable RWProbes and force/release ops cleanly before any IR mutation
    val forceableRefOps = Set(
      "firrtl.ref.rwprobe",
      "firrtl.ref.force",
      "firrtl.ref.force_initial",
      "firrtl.ref.release",
      "firrtl.ref.release_initial"
    )
    for mod <- FirrtlIrUtils.allModules(circuit) do
      val modKind = mod.getName.str
      val mName   = FirrtlIrUtils.moduleName(mod)
      for p <- FirrtlIrUtils.readPorts(mod) do
        if FirrtlTypeAlgebra.containsForceableRef(p.tpe) then
          throw new IllegalStateException(
            s"GoldenGatePipeline.lowerProbesForFpga: forceable RWProbe port '${p.name}' in $modKind '$mName' cannot be lowered to synthesizable FPGA ports"
          )
      if modKind == "firrtl.module" then
        for op <- FirrtlIrUtils.walkPreOrder(mod) do
          val opName = op.getName.str
          if forceableRefOps.contains(opName) then
            throw new IllegalStateException(
              s"GoldenGatePipeline.lowerProbesForFpga: forceable probe op '$opName' in module '$mName' cannot be lowered to synthesizable FPGA hardware"
            )
          var r      = 0
          while r < op.getNumResults do
            if FirrtlTypeAlgebra.containsForceableRef(op.getResult(r.toLong).getType) then
              throw new IllegalStateException(
                s"GoldenGatePipeline.lowerProbesForFpga: forceable RWProbe value in module '$mName' cannot be lowered to synthesizable FPGA hardware"
              )
            r += 1

    def erase(op: Operation): Unit =
      op.removeFromParent()
      op.destroy()

    // 1. Erase disabled `firrtl.layerblock` regions (listed in circuit `disable_layers`) and inline all remaining
    //    enabled `firrtl.layerblock` regions (innermost-first) inside every `firrtl.module`
    val disabledLayers = FirrtlIrUtils
      .readArrayElements(circuit.getInherentAttributeByName("disable_layers"))
      .map(FirrtlIrUtils.symbolRefPath)
      .filter(_.nonEmpty)

    def isLayerDisabled(path: Vector[String]): Boolean =
      path.nonEmpty && disabledLayers.exists(dl => path.startsWith(dl))

    val emptyArr = Seq.empty.arrayAttrGet
    for mod <- FirrtlIrUtils.firrtlModules(circuit) do
      val layerBlocks = FirrtlIrUtils.walkPostOrder(mod).filter(_.getName.str == "firrtl.layerblock")
      for lb <- layerBlocks do
        val lnAttr = lb.getInherentAttributeByName("layerName")
        val lbPath = if !lnAttr.isNull then FirrtlIrUtils.symbolRefPath(lnAttr) else Vector.empty
        if isLayerDisabled(lbPath) then erase(lb)
        else
          val parentBlock = lb.getBlock
          val lbBody      = lb.getFirstRegion.getFirstBlock
          for inner <- FirrtlIrUtils.opsIn(lbBody) do
            inner.removeFromParent()
            parentBlock.insertOwnedOperationBefore(lb, inner)
          erase(lb)
      mod.setInherentAttributeByName("layers", emptyArr)
      if !mod.getInherentAttributeByName("knownLayers").isNull then
        mod.setInherentAttributeByName("knownLayers", emptyArr)
      for op <- FirrtlIrUtils.walkPreOrder(mod) do
        op.getName.str match
          case "firrtl.instance" | "firrtl.instance_choice" =>
            op.setInherentAttributeByName("layers", emptyArr)
          case _                                            => ()

    val unwrappedPorts = scala.collection.mutable.HashMap.empty[String, Map[Int, org.llvm.mlir.scalalib.capi.ir.Type]]
    // Clear layers/knownLayers and unwrap non-forceable probe port types on extmodule/intmodule/memmodule as well
    for ext <- FirrtlIrUtils.allModules(circuit) if ext.getName.str != "firrtl.module" do
      if !ext.getInherentAttributeByName("layers").isNull then ext.setInherentAttributeByName("layers", emptyArr)
      if !ext.getInherentAttributeByName("knownLayers").isNull then
        ext.setInherentAttributeByName("knownLayers", emptyArr)
      val extName    = FirrtlIrUtils.moduleName(ext)
      val ports      = FirrtlIrUtils.readPorts(ext)
      val newPortTpe = scala.collection.mutable.HashMap.empty[Int, org.llvm.mlir.scalalib.capi.ir.Type]
      for p <- ports do
        val ut = FirrtlTypeAlgebra.unwrapProbes(p.tpe)
        if !ut.equal(p.tpe) then newPortTpe(p.index) = ut
      if newPortTpe.nonEmpty then
        val updatedTypes = ports.indices.map(i => newPortTpe.getOrElse(i, ports(i).tpe).typeAttrGet)
        ext.setInherentAttributeByName("portTypes", updatedTypes.arrayAttrGet)
        unwrappedPorts(extName) = newPortTpe.toMap

    // Remove top-level `firrtl.layer` declarations and clear `enable_layers` / `disable_layers` circuit attributes
    for op <- FirrtlIrUtils.opsIn(cBody) if op.getName.str == "firrtl.layer" do erase(op)
    if !circuit.getInherentAttributeByName("enable_layers").isNull then
      circuit.setInherentAttributeByName("enable_layers", emptyArr)
    if !circuit.getInherentAttributeByName("disable_layers").isNull then
      circuit.setInherentAttributeByName("disable_layers", emptyArr)

    // 2. Bottom-up postorder across ALL modules in InstanceGraph (including unreachable and instance_choice targets):
    //    recursively unwrap `!firrtl.probe<T>` and `!firrtl.openbundle<...>` ports/wires/ops into plain synthesizable
    //    `T` / `!firrtl.bundle<...>` signals and `firrtl.matchingconnect`.
    val graph     = me.jiuyang.zaozi.fame.ir.InstanceGraph.build(circuit)
    val postorder = graph.postorderModules

    def valueKey(v: org.llvm.mlir.scalalib.capi.ir.Value): Long =
      v.segment.get(java.lang.foreign.ValueLayout.ADDRESS, 0).address()

    def isInsideOp(candidateOp: Operation, ancestorOp: Operation): Boolean =
      val ancPtr = org.llvm.mlir.MlirOperation.ptr(ancestorOp.segment).address
      var cur    = candidateOp
      while !cur.isNull do
        if org.llvm.mlir.MlirOperation.ptr(cur.segment).address == ancPtr then return true
        cur = cur.getParentOperation
      false

    import org.llvm.circt.scalalib.capi.dialect.firrtl.{TypeApi as FirrtlTypeApi, given}
    val opApi = summon[org.llvm.mlir.scalalib.capi.ir.OperationApi]
    val naApi = summon[org.llvm.mlir.scalalib.capi.ir.NamedAttributeApi]

    def hoistProjectionBeforeWhen(
      dst:       org.llvm.mlir.scalalib.capi.ir.Value,
      outerWhen: Operation
    ): Option[org.llvm.mlir.scalalib.capi.ir.Value] =
      if !dst.isOpResult then Some(dst)
      else
        val owner = dst.opResultGetOwner
        if !isInsideOp(owner, outerWhen) then Some(dst)
        else
          owner.getName.str match
            case "firrtl.subfield" =>
              hoistProjectionBeforeWhen(owner.getOperand(0), outerWhen).map { hoistedBase =>
                val cloned = opApi.operationCreate(
                  name = "firrtl.subfield",
                  location = FirrtlIrUtils.unknownLoc,
                  namedAttributes = Seq(
                    naApi.namedAttributeGet("fieldIndex".identifierGet, owner.getInherentAttributeByName("fieldIndex"))
                  ),
                  operands = Seq(hoistedBase),
                  resultsTypes = Some(Seq(dst.getType))
                )
                outerWhen.getBlock.insertOwnedOperationBefore(outerWhen, cloned)
                cloned.getResult(0)
              }
            case "firrtl.subindex" =>
              hoistProjectionBeforeWhen(owner.getOperand(0), outerWhen).map { hoistedBase =>
                val cloned = opApi.operationCreate(
                  name = "firrtl.subindex",
                  location = FirrtlIrUtils.unknownLoc,
                  namedAttributes =
                    Seq(naApi.namedAttributeGet("index".identifierGet, owner.getInherentAttributeByName("index"))),
                  operands = Seq(hoistedBase),
                  resultsTypes = Some(Seq(dst.getType))
                )
                outerWhen.getBlock.insertOwnedOperationBefore(outerWhen, cloned)
                cloned.getResult(0)
              }
            case _                 => None

    for mod <- postorder do
      val modName    = FirrtlIrUtils.moduleName(mod)
      val body       = mod.getFirstRegion.getFirstBlock
      val ports      = FirrtlIrUtils.readPorts(mod)
      val probeMap   = scala.collection.mutable.HashMap.empty[Long, org.llvm.mlir.scalalib.capi.ir.Value]
      val toErase    = scala.collection.mutable.ArrayBuffer.empty[Operation]
      val newPortTpe = scala.collection.mutable.HashMap.empty[Int, org.llvm.mlir.scalalib.capi.ir.Type]

      // 2a. Unwrap any module port whose type is a probe or openbundle/bundle containing probes
      for p <- ports do
        val ut = FirrtlTypeAlgebra.unwrapProbes(p.tpe)
        if !ut.equal(p.tpe) then
          newPortTpe(p.index) = ut
          body.getArgument(p.index.toLong).setType(ut)

      // 2b. Update callee instance / instance_choice results whose ports were unwrapped
      for op <- FirrtlIrUtils.walkPreOrder(mod) do
        val opKind = op.getName.str
        if opKind == "firrtl.instance" || opKind == "firrtl.instance_choice" then
          val callees = FirrtlIrUtils.instanceTargetModules(op)
          val updates = callees.flatMap(unwrappedPorts.get).headOption
          updates.foreach { portUpdates =>
            for (pIdx, innerTpe) <- portUpdates do
              if pIdx < op.getNumResults then
                val resVal = op.getResult(pIdx.toLong)
                resVal.setType(innerTpe)
                probeMap(valueKey(resVal)) = resVal
          }

      // 2c. Rewrite wires/nodes/opensubfield/subfield/subindex and eliminate all firrtl.ref.* ops
      for op <- FirrtlIrUtils.walkPreOrder(mod) do
        op.getName.str match
          case "firrtl.opensubfield"                                                 =>
            val resVal = op.getResult(0)
            val ut     = FirrtlTypeAlgebra.unwrapProbes(resVal.getType)
            val fIdx   = op.getInherentAttributeByName("fieldIndex")
            val sfOp   = opApi.operationCreate(
              name = "firrtl.subfield",
              location = FirrtlIrUtils.unknownLoc,
              namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, fIdx)),
              operands = Seq(op.getOperand(0)),
              resultsTypes = Some(Seq(ut))
            )
            op.getBlock.insertOwnedOperationBefore(op, sfOp)
            val sfRes  = sfOp.getResult(0)
            resVal.replaceAllUsesOfWith(sfRes)
            probeMap(valueKey(sfRes)) = sfRes
            toErase += op
          case "firrtl.wire" | "firrtl.node" | "firrtl.subfield" | "firrtl.subindex" =>
            val resVal = op.getResult(0)
            val ut     = FirrtlTypeAlgebra.unwrapProbes(resVal.getType)
            if !ut.equal(resVal.getType) then
              resVal.setType(ut)
              probeMap(valueKey(resVal)) = resVal
          case "firrtl.ref.sub"                                                      =>
            val src     = op.getOperand(0)
            val realVal = probeMap.getOrElse(valueKey(src), src)
            val resVal  = op.getResult(0)
            val ut      = FirrtlTypeAlgebra.unwrapProbes(resVal.getType)
            val idxAttr = op.getInherentAttributeByName("index")
            val subOp   =
              if realVal.getType.isBundle then
                opApi.operationCreate(
                  name = "firrtl.subfield",
                  location = FirrtlIrUtils.unknownLoc,
                  namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, idxAttr)),
                  operands = Seq(realVal),
                  resultsTypes = Some(Seq(ut))
                )
              else
                opApi.operationCreate(
                  name = "firrtl.subindex",
                  location = FirrtlIrUtils.unknownLoc,
                  namedAttributes = Seq(naApi.namedAttributeGet("index".identifierGet, idxAttr)),
                  operands = Seq(realVal),
                  resultsTypes = Some(Seq(ut))
                )
            op.getBlock.insertOwnedOperationBefore(op, subOp)
            val subRes  = subOp.getResult(0)
            resVal.replaceAllUsesOfWith(subRes)
            probeMap(valueKey(subRes)) = subRes
            toErase += op
          case "firrtl.ref.send"                                                     =>
            val realVal = op.getOperand(0)
            val resVal  = op.getResult(0)
            probeMap(valueKey(resVal)) = realVal
            resVal.replaceAllUsesOfWith(realVal)
            toErase += op
          case "firrtl.ref.cast"                                                     =>
            val src     = op.getOperand(0)
            val realVal = probeMap.getOrElse(valueKey(src), src)
            val resVal  = op.getResult(0)
            probeMap(valueKey(resVal)) = realVal
            resVal.replaceAllUsesOfWith(realVal)
            toErase += op
          case "firrtl.ref.resolve"                                                  =>
            val src     = op.getOperand(0)
            val realVal = probeMap.getOrElse(valueKey(src), src)
            op.getResult(0).replaceAllUsesOfWith(realVal)
            toErase += op
          case "firrtl.ref.define"                                                   =>
            val dst     = op.getOperand(0)
            val src     = op.getOperand(1)
            val realVal = probeMap.getOrElse(valueKey(src), src)
            FirrtlIrUtils.outermostEnclosingWhen(op).foreach { outerWhen =>
              // Emit a pre-`outerWhen` `invalidvalue` default whenever `dst` (or its root bundle/vector for
              // `subfield`/`subindex` projections created inside `outerWhen`) dominates `outerWhen`.
              hoistProjectionBeforeWhen(dst, outerWhen).foreach { hoistedDst =>
                val inv = FirrtlIrUtils.emitInvalidValue(
                  outerWhen.getBlock,
                  hoistedDst.getType,
                  FirrtlIrUtils.unknownLoc,
                  before = Some(outerWhen)
                )
                FirrtlIrUtils.emitConnect(
                  outerWhen.getBlock,
                  hoistedDst,
                  inv,
                  FirrtlIrUtils.unknownLoc,
                  before = Some(outerWhen)
                )
              }
            }
            FirrtlIrUtils.emitConnect(
              op.getBlock,
              dst,
              realVal,
              FirrtlIrUtils.unknownLoc,
              before = Some(op)
            )
            toErase += op
          case _                                                                     => ()

      // Erase in reverse order so def-use chains remain valid during erasure
      for op <- toErase.reverse do erase(op)

      if newPortTpe.nonEmpty then
        val updatedTypes = ports.indices.map(i => newPortTpe.getOrElse(i, ports(i).tpe).typeAttrGet)
        mod.setInherentAttributeByName("portTypes", updatedTypes.arrayAttrGet)
        unwrappedPorts(modName) = newPortTpe.toMap

  /** Runs the full FAME pass pipeline, lowers FIRRTL -> HW -> SV -> SystemVerilog, and evaluates OM via `omlib`. */
  def compileToVerilog(
    module: MlirModule,
    cfg:    GoldenGateConfig = GoldenGateConfig()
  )(
    using Arena,
    Context
  ): GoldenGateResult =
    firrtlDialectApi.loadDialect
    hwDialectApi.loadDialect
    omDialectApi.loadDialect
    svDialectApi.loadDialect
    emitDialectApi.loadDialect
    ltlDialectApi.loadDialect
    verifDialectApi.loadDialect

    val rootOp = module.getOperation

    // Stage 1: Run all enabled independent FAME MLIR ExternalPasses (pure MLIR -> MLIR)
    runPasses(rootOp, cfg)

    // Stage 2: Configure CIRCT `select_inst_choice` and (for FPGA) lower probes to synthesizable ports
    configureCircuitSpecialization(rootOp, cfg)

    val circuit       = FirrtlIrUtils.findCircuit(rootOp)
    val topSymName    = FirrtlIrUtils.circuitName(circuit)
    val targetAttr    = circuit.getDiscardableAttributeByName(FameOm.AttrTargetMod)
    val targetModName =
      if !targetAttr.isNull && targetAttr.isString && targetAttr.stringAttrGetValue.nonEmpty then
        targetAttr.stringAttrGetValue
      else if cfg.fame1Transform then s"${topSymName}_fame1_target"
      else topSymName

    // Ensure `@FameMetadata` OM class is always materialized even when all optional FAME passes are disabled
    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        topName = if snap.topName.nonEmpty then snap.topName else topSymName,
        dutName = if snap.dutName.nonEmpty then snap.dutName else cfg.dutModuleName.getOrElse(topSymName)
      )
    }

    // Stage 3: Lower FIRRTL -> HW (-> optional generic RTL TransitionSystem extraction) -> SV -> ExportVerilog
    // Disable MLIR multithreading so ExportVerilog's StringBuilder callback is deterministic and race-free.
    val ctx = summon[Context]
    ctx.enableMultithreading(false)
    val verilog = new StringBuilder
    def appendVerilog(s: String): Unit = verilog.synchronized { verilog.append(s) }
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    try
      val rtlTsOpt: Option[me.jiuyang.zaozi.fame.snapshot.BooleanTransitionSystem] =
        if cfg.enableStateSnapshot then
          val pmHw = summon[PassManagerApi].passManagerCreate
          try
            pmHw.enableVerifier(true)
            require(pmHw.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
            require(pmHw.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
            require(pmHw.lowFIRRTLToHW(opts, "goldengate.fir").succeeded, "firtool lowFIRRTLToHW failed")
            if pmHw.runOnOp(rootOp).failed then
              throw new IllegalStateException("GoldenGatePipeline FIRRTL->HW lowering failed")
          finally pmHw.destroy()

          val extracted = Some(
            me.jiuyang.zaozi.fame.snapshot.CirctHwIrExtractor.extract(module, targetModName)
          )

          val pmSv = summon[PassManagerApi].passManagerCreate
          try
            pmSv.enableVerifier(true)
            require(pmSv.hwToSV(opts).succeeded, "firtool hwToSV failed")
            require(pmSv.exportVerilog(opts, appendVerilog).succeeded, "firtool exportVerilog failed")
            require(pmSv.finalizeIR(opts).succeeded, "firtool finalizeIR failed")
            if pmSv.runOnOp(rootOp).failed then
              throw new IllegalStateException("GoldenGatePipeline HW->SV lowering failed")
          finally pmSv.destroy()
          extracted
        else
          val pm = summon[PassManagerApi].passManagerCreate
          try
            pm.enableVerifier(true)
            require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
            require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
            require(pm.lowFIRRTLToHW(opts, "goldengate.fir").succeeded, "firtool lowFIRRTLToHW failed")
            require(pm.hwToSV(opts).succeeded, "firtool hwToSV failed")
            require(pm.exportVerilog(opts, appendVerilog).succeeded, "firtool exportVerilog failed")
            require(pm.finalizeIR(opts).succeeded, "firtool finalizeIR failed")
            if pm.runOnOp(rootOp).failed then
              throw new IllegalStateException("GoldenGatePipeline FIRRTL->SV lowering failed")
          finally pm.destroy()
          None

      // Stage 4: Evaluate finalized CIRCT `om.class @FameMetadata(%basepath: !om.frozenbasepath)` via `omlib`!
      val omSnap = FameOm.evaluate(module)

      GoldenGateResult(
        verilog = verilog.toString(),
        om = omSnap,
        xdc = omSnap.xdcs.map(_.constraint).mkString("\n"),
        rtlTs = rtlTsOpt
      )
    finally opts.destroy
end GoldenGatePipeline
