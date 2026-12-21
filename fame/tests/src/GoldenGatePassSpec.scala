// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.zaozi.*
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.ir.*
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, given}
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{CircuitApi, given}
import org.llvm.mlir.scalalib.capi.ir.{
  Block,
  Context,
  ContextApi,
  Module as MlirModule,
  ModuleApi as MlirModuleApi,
  NamedAttributeApi,
  Operation,
  OperationApi,
  given
}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.{eventually as _, *}

import java.lang.foreign.Arena

private object TestFirrtlOps:
  def emitPrintf[CLK <: Referable[Clock], COND <: Referable[Bool]](
    clock:  CLK,
    cond:   COND,
    format: String,
    args:   Seq[Referable[?]] = Seq.empty,
    name:   String = ""
  )(
    using Arena,
    Context,
    Block
  ): Operation =
    val na = summon[NamedAttributeApi]
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.printf",
      location = FirrtlIrUtils.unknownLoc,
      namedAttributes = Seq(
        na.namedAttributeGet("formatString".identifierGet, format.stringAttrGet),
        na.namedAttributeGet("name".identifierGet, name.stringAttrGet)
      ),
      operands = Seq(clock.refer, cond.refer) ++ args.map(_.refer)
    )
    op.appendToBlock()
    op

  def emitStop[CLK <: Referable[Clock], COND <: Referable[Bool]](
    clock:    CLK,
    cond:     COND,
    exitCode: Int = 1,
    name:     String = ""
  )(
    using Arena,
    Context,
    Block
  ): Operation =
    val na = summon[NamedAttributeApi]
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.stop",
      location = FirrtlIrUtils.unknownLoc,
      namedAttributes = Seq(
        na.namedAttributeGet("exitCode".identifierGet, exitCode.toLong.integerAttrGet(32.integerTypeGet)),
        na.namedAttributeGet("name".identifierGet, name.stringAttrGet)
      ),
      operands = Seq(clock.refer, cond.refer)
    )
    op.appendToBlock()
    op

  def emitAssert[CLK <: Referable[Clock], PRED <: Referable[Bool], EN <: Referable[Bool]](
    clock:     CLK,
    predicate: PRED,
    enable:    EN,
    message:   String,
    name:      String = "",
    args:      Seq[Referable[?]] = Seq.empty
  )(
    using Arena,
    Context,
    Block
  ): Operation =
    val na = summon[NamedAttributeApi]
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.assert",
      location = FirrtlIrUtils.unknownLoc,
      namedAttributes = Seq(
        na.namedAttributeGet("eventControl".identifierGet, 0L.integerAttrGet(32.integerTypeGet)),
        na.namedAttributeGet("isConcurrent".identifierGet, false.boolAttrGet),
        na.namedAttributeGet("message".identifierGet, message.stringAttrGet),
        na.namedAttributeGet("name".identifierGet, name.stringAttrGet)
      ),
      operands = Seq(clock.refer, predicate.refer, enable.refer) ++ args.map(_.refer)
    )
    op.appendToBlock()
    op
end TestFirrtlOps

case class FameTestParam(width: Int = 8) extends Parameter
given upickle.default.ReadWriter[FameTestParam] = upickle.default.macroRW

class VerifLayers(p: FameTestParam) extends LayerInterface(p):
  def layers = Seq(Layer("Verification"))

class SimpleIO(p: FameTestParam) extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val en    = Flipped(Bool())
  val a     = Flipped(Bool())
  val b     = Flipped(Bool())
  val data  = Flipped(UInt(p.width))
  val out   = Aligned(UInt(p.width))

class SimpleProbe(p: FameTestParam) extends DVBundle[FameTestParam, VerifLayers](p)

class MultiClkIO(p: FameTestParam) extends HWBundle(p):
  val clkFast = Flipped(Clock())
  val clkSlow = Flipped(Clock())
  val reset   = Flipped(Reset())
  val inData  = Flipped(UInt(p.width))
  val outData = Aligned(UInt(p.width))

class MultiClkProbe(p: FameTestParam) extends DVBundle[FameTestParam, VerifLayers](p)

case class NocDutParam(flitWidth: Int = 64) extends Parameter
given upickle.default.ReadWriter[NocDutParam] = upickle.default.macroRW

class NocDutLayers(p: NocDutParam) extends LayerInterface(p):
  def layers = Seq(Layer("Verification"))

class NocDutIO(p: NocDutParam) extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val noc   = Aligned(new FameTokenFlitBundle(p.flitWidth))

class NocDutProbe(p: NocDutParam) extends DVBundle[NocDutParam, NocDutLayers](p)

@generator
object NocDut extends Generator[NocDutParam, NocDutLayers, NocDutIO, NocDutProbe]:
  def architecture(p: NocDutParam) =
    val io           = summon[Interface[NocDutIO]]
    given ClockEvent = posedge(io.clock)
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)
    val pipe         = RegInit(0.U(p.flitWidth))
    pipe           := io.noc.rxFlit
    io.noc.txValid := io.noc.rxValid
    io.noc.txFlit  := pipe
    io.noc.rxReady := io.noc.txReady
    io.noc.rxToken := io.noc.txToken
    layer("Verification"):
      Assert(always(io.noc.rxValid.S |-> io.noc.txValid.I), "noc_valid_fwd")
      Cover(io.noc.rxValid.S, "noc_rx_beat")
      val flitLo = Wire(UInt(32))
      flitLo := io.noc.rxFlit.asBits.bits(31, 0).asUInt
      TestFirrtlOps.emitPrintf(io.clock, io.noc.rxValid, "flit=%x\n", Seq(flitLo), "noc_trace")

class EmuWrapIO(p: NocDutParam) extends HWBundle(p):
  val clock     = Flipped(Clock())
  val reset     = Flipped(Reset())
  val noc       = Aligned(new FameTokenFlitBundle(p.flitWidth))
  val telemetry = Aligned(new FameTelemetryBundle(p.flitWidth))

class EmuWrapProbe(p: NocDutParam) extends DVBundle[NocDutParam, NocDutLayers](p)

@generator
object EmuWrap extends Generator[NocDutParam, NocDutLayers, EmuWrapIO, EmuWrapProbe]:
  def architecture(p: NocDutParam) =
    val io    = summon[Interface[EmuWrapIO]]
    val slotP = FameTelemetrySlotParam("telemetry_clock", "clock", p.flitWidth)
    val dut   = NocDut.instantiate(p)
    val slot  = FameTelemetrySlot.instantiate(slotP)
    dut.io.clock            := io.clock
    dut.io.reset            := io.reset
    io.noc.txValid          := dut.io.noc.txValid
    dut.io.noc.txReady      := io.noc.txReady
    io.noc.txFlit           := dut.io.noc.txFlit
    dut.io.noc.txToken      := io.noc.txToken
    dut.io.noc.rxValid      := io.noc.rxValid
    io.noc.rxReady          := dut.io.noc.rxReady
    dut.io.noc.rxFlit       := io.noc.rxFlit
    io.noc.rxToken          := dut.io.noc.rxToken
    slot.io.clock           := io.clock
    slot.io.reset           := io.reset.asBool
    io.telemetry.valid      := slot.io.telemetry.valid
    slot.io.telemetry.ready := io.telemetry.ready
    io.telemetry.flit       := slot.io.telemetry.flit
    slot.io.telemetry.token := io.telemetry.token

object GoldenGatePassSpec extends TestSuite:

  private def withContext[A](body: (Arena, Context) ?=> A): A =
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      given Context = summon[ContextApi].contextCreate
      firrtlDialectApi.loadDialect
      hwDialectApi.loadDialect
      omDialectApi.loadDialect
      svDialectApi.loadDialect
      emitDialectApi.loadDialect
      ltlDialectApi.loadDialect
      verifDialectApi.loadDialect
      try body
      finally summon[Context].destroy()
    finally arena.close()

  private def buildModule[P <: Parameter, L <: LayerInterface[P], I <: HWInterface[P], D <: DVInterface[P, L]](
    gen:   Generator[P, L, I, D],
    param: P,
    extra: ((Arena, Context, org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit) ?=> Unit) = ()
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
    val circuit                                                    = summon[CircuitApi].op(gen.moduleName(param))
    mod.getBody.appendOwnedOperation(circuit.operation)
    given org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit = circuit
    val noopDefs                                                   = new org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions:
      def define(
        name:              String,
        owner:             AnyRef,
        hardwareParameter: ujson.Value
      )(module:            => MlirModule
      )(
        using Arena
      ): Unit =
        ()
    me.jiuyang.zaozi.default.Elaborate.withDefinitions(noopDefs):
      extra
      gen.appendModule(param)
    circuit.declareInstantiatedModules()
    circuit.declareLayers()
    mod

  private def printIr(
    op: Operation
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    op.print(s => sb.append(s))
    sb.toString()

  /** Lowers a FIRRTL `MlirModule` to CIRCT HW IR and extracts a bit-accurate [[BooleanTransitionSystem]] for `modName`.
    */
  private def lowerToTs(
    mod:         MlirModule,
    modName:     String,
    lowerProbes: Boolean = true
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    if lowerProbes then GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation))
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "test.fir").succeeded, "firtool lowFIRRTLToHW failed")
      if pm.runOnOp(mod.getOperation).failed then
        throw new IllegalStateException("lowerToTs FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, modName)

  /** Runs a cycle-by-cycle boolean trace on `ts`, returning `outputName -> Vector[Boolean]` per cycle (also aliasing
    * 1-bit `foo[0]` outputs as `foo` for readability).
    */
  private def simTrace(
    ts:    BooleanTransitionSystem,
    trace: Seq[Map[String, Boolean]]
  ): Map[String, Vector[Boolean]] =
    val sim    = new BitSimEvaluator(ts)
    var states = ts.states.map(_.initVal).toArray
    val outIdx = ts.outputs.map(_._1).zipWithIndex.toMap
    val rec    =
      scala.collection.mutable.HashMap.from(outIdx.keys.map(_ -> scala.collection.mutable.ArrayBuffer.empty[Boolean]))
    for cycIn <- trace do
      val inArr      = Array.tabulate(ts.inputs.size) { i =>
        val nm = ts.inputs(i)
        cycIn.getOrElse(nm, cycIn.getOrElse(nm.stripSuffix("[0]"), false))
      }
      val (ns, outs) = sim.stepSingle(inArr, states)
      for (nm, oi) <- outIdx do rec(nm) += outs(oi)
      states = ns
    val raw    = rec.view.mapValues(_.toVector).toMap
    raw ++ raw.collect {
      case (k, v) if k.endsWith("[0]") && !raw.contains(k.stripSuffix("[0]")) => k.stripSuffix("[0]") -> v
    }

  val tests = Tests:
    test(
      "1. CoerceAsyncToSyncResetPass: recursive Bundle/Vector in DUT subtree, rejects BlackBox asyncreset, emits OM"
    ):
      // 1a. HostTop (above DUT) keeps its own asyncreset untouched; DutSub -> DutLeaf subtree recursively coerces Bundle + Vector + regreset
      withContext:
        val mlirText =
          """module {
            |  firrtl.circuit "HostTop" {
            |    firrtl.module @DutLeaf(
            |      in %clock: !firrtl.clock,
            |      in %ctrl: !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>,
            |      in %d: !firrtl.uint<8>,
            |      out %q: !firrtl.uint<8>
            |    ) attributes {convention = #firrtl<convention scalarized>} {
            |      %arst = firrtl.subfield %ctrl[arst] : !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>
            |      %c0 = firrtl.constant 0 : !firrtl.uint<8>
            |      %r = firrtl.regreset %clock, %arst, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
            |      firrtl.matchingconnect %r, %d : !firrtl.uint<8>
            |      firrtl.matchingconnect %q, %r : !firrtl.uint<8>
            |    }
            |    firrtl.module @DutSub(
            |      in %clock: !firrtl.clock,
            |      in %arst: !firrtl.asyncreset,
            |      in %d: !firrtl.uint<8>,
            |      out %q: !firrtl.uint<8>
            |    ) attributes {convention = #firrtl<convention scalarized>} {
            |      %l_clk, %l_ctrl, %l_d, %l_q = firrtl.instance leaf @DutLeaf(
            |        in clock: !firrtl.clock,
            |        in ctrl: !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>,
            |        in d: !firrtl.uint<8>,
            |        out q: !firrtl.uint<8>
            |      )
            |      firrtl.matchingconnect %l_clk, %clock : !firrtl.clock
            |      %l_arst = firrtl.subfield %l_ctrl[arst] : !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>
            |      %l_vec = firrtl.subfield %l_ctrl[vecRst] : !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>
            |      %l_v0 = firrtl.subindex %l_vec[0] : !firrtl.vector<asyncreset, 2>
            |      %l_v1 = firrtl.subindex %l_vec[1] : !firrtl.vector<asyncreset, 2>
            |      firrtl.matchingconnect %l_arst, %arst : !firrtl.asyncreset
            |      firrtl.matchingconnect %l_v0, %arst : !firrtl.asyncreset
            |      firrtl.matchingconnect %l_v1, %arst : !firrtl.asyncreset
            |      firrtl.matchingconnect %l_d, %d : !firrtl.uint<8>
            |      firrtl.matchingconnect %q, %l_q : !firrtl.uint<8>
            |    }
            |    firrtl.module @HostTop(
            |      in %hostClk: !firrtl.clock,
            |      in %hostArst: !firrtl.asyncreset,
            |      in %d: !firrtl.uint<8>,
            |      out %q: !firrtl.uint<8>
            |    ) attributes {convention = #firrtl<convention scalarized>} {
            |      %c0 = firrtl.constant 0 : !firrtl.uint<8>
            |      %hr = firrtl.regreset %hostClk, %hostArst, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
            |      firrtl.matchingconnect %hr, %d : !firrtl.uint<8>
            |      %d_clk, %d_arst, %d_d, %d_q = firrtl.instance dut @DutSub(
            |        in clock: !firrtl.clock,
            |        in arst: !firrtl.asyncreset,
            |        in d: !firrtl.uint<8>,
            |        out q: !firrtl.uint<8>
            |      )
            |      firrtl.matchingconnect %d_clk, %hostClk : !firrtl.clock
            |      firrtl.matchingconnect %d_arst, %hostArst : !firrtl.asyncreset
            |      firrtl.matchingconnect %d_d, %hr : !firrtl.uint<8>
            |      firrtl.matchingconnect %q, %d_q : !firrtl.uint<8>
            |    }
            |  }
            |}
            |""".stripMargin
        val root     = summon[OperationApi].operationCreateParse(mlirText, "recursive_async.mlir")
        new CoerceAsyncToSyncResetPass(dutModuleName = Some("DutSub")).runStandalone(root)
        val ir       = printIr(root)
        // HostTop keeps its own asyncreset untouched
        assert(ir.contains("in %hostArst: !firrtl.asyncreset"))
        // DutLeaf's Bundle & Vector asyncreset fields are recursively coerced to uint<1>
        assert(ir.contains("in %ctrl: !firrtl.bundle<arst: uint<1>, vecRst: vector<uint<1>, 2>>"))
        // Native FAME OM @FameCoercedReset emitted inside circuit
        assert(ir.contains("firrtl.class @FameCoercedReset"))
        val om       = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(root))
        assert(om.coercedResets.map(_.portPath).toSet == Set("arst", "ctrl.arst", "ctrl.vecRst[0]", "ctrl.vecRst[1]"))

      // 1b. Verilog BlackBox (`firrtl.extmodule`) inside DUT subtree with asyncreset must fail loudly
      withContext:
        val badBbMlir =
          """module {
            |  firrtl.circuit "BadDut" {
            |    firrtl.extmodule @BadBlackBox(in arst: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>, defname = "BadBlackBox"}
            |    firrtl.module @BadDut(in %arst: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>} {
            |      %bb_arst = firrtl.instance bb @BadBlackBox(in arst: !firrtl.asyncreset)
            |      firrtl.matchingconnect %bb_arst, %arst : !firrtl.asyncreset
            |    }
            |  }
            |}
            |""".stripMargin
        val root      = summon[OperationApi].operationCreateParse(badBbMlir, "bad_bb.mlir")
        val threw     =
          try
            new CoerceAsyncToSyncResetPass().runStandalone(root)
            false
          catch
            case ex: Throwable =>
              ex.getMessage != null && ex.getMessage.contains("BadBlackBox") && ex.getMessage.contains("asyncreset")
        assert(threw)

    test("2. LtlSynthesisPass: lifts layer-scoped LTL/verif outside DUT via FIRRTL Probes with disable_iff & OM"):
      @generator
      object LtlDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          layer("Verification"):
            Assert(always(io.a.S |-> (io.a.S ### io.b.S)), "req_ack_1cyc")
            Assert(always((io.a.S.*(3)) |-> io.b.I), "rep3_prop")
            Assert(always((io.a.S.*->(2, 2)) |-> io.b.I), "goto2_prop")
            Assert(always((io.a.throughout(io.b.S.*->(2, 2))) |-> io.en.I), "throughout_goto2_prop")
            Assert(always(io.en.S |-> (io.a.S.until(io.b.S))), "until_prop")
            Assert(always(io.a.S |-> eventually(io.b.S)), "live_prop")
            Cover(io.en.S, "hit_en")
            Assume(io.a.S, "env_a")

      withContext:
        val mod = buildModule(LtlDut, FameTestParam(8))
        FirrtlIrUtils
          .findCircuit(mod.getOperation)
          .setDiscardableAttributeByName(FameOm.AttrDisableIffPort, "reset".stringAttrGet)
        new LtlSynthesisPass(boundedLivenessCycles = Some(16), assumeMode = LtlAssumeMode.SynthesizeAsAssert)
          .runStandalone(mod.getOperation)
        val ir  = printIr(mod.getOperation)
        // Zero LTL/verif ops left, Layers NOT stripped, external monitor lives outside DUT!
        assert(!ir.contains("firrtl.int.verif."))
        assert(!ir.contains("firrtl.int.ltl."))
        assert(ir.contains("firrtl.layer @Verification"))
        assert(ir.contains("firrtl.module @FameLtlMonitor_clock"))
        assert(ir.contains("firrtl.ref.send"))
        assert(ir.contains("firrtl.ref.resolve"))
        assert(ir.contains("disable_iff"))
        assert(ir.contains("firrtl.class @FameMetadata"))
        val om  = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        assert(om.ltlMonitors.size == 8)
        assert(om.events.count(_.kind == "LtlAssert") == 6)
        assert(om.events.count(_.kind == "Cover") == 1)
        assert(om.events.count(_.kind == "Assume") == 1)

    test("3. SignalExtractPass + TelemetryEncoderPass: pluggable instance_choice codecs (@ZeroSkipRle / @SparseChunk)"):
      @generator
      object ObsLeaf extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io = summon[Interface[SimpleIO]]
          io.out := io.data
          layer("Verification"):
            TestFirrtlOps.emitAssert(io.clock, io.a, io.en, "leaf assert boom", "leaf_a0")
            TestFirrtlOps.emitPrintf(io.clock, io.en, "leaf data=%d\n", Seq(io.data), "leaf_p0")

      @generator
      object ObsDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io   = summon[Interface[SimpleIO]]
          val leaf = ObsLeaf.instantiate(p)
          leaf.io.clock := io.clock
          leaf.io.reset := io.reset
          leaf.io.en    := io.en
          leaf.io.a     := io.a
          leaf.io.b     := io.b
          leaf.io.data  := io.data
          io.out        := leaf.io.out
          TestFirrtlOps.emitStop(io.clock, io.b, 1, "dut_stop")

      withContext:
        val p   = FameTestParam(8)
        val mod = buildModule(ObsDut, p, extra = ObsLeaf.appendModule(p))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)

        val ir = printIr(mod.getOperation)
        // Zero simulation-only ops or format strings left inside RTL
        assert(!ir.contains("firrtl.assert"))
        assert(!ir.contains("firrtl.stop"))
        assert(!ir.contains("firrtl.printf"))
        // Pluggable codec uses CIRCT native firrtl.option @FameCodec + firrtl.instance_choice
        assert(ir.contains("firrtl.option @FameCodec"))
        assert(ir.contains("firrtl.instance_choice codec"))
        assert(ir.contains("@ZeroSkipRle"))
        assert(ir.contains("@SparseChunk"))
        // All original semantics live in FAME OM
        val om = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        assert(om.events.size == 2)
        assert(om.events.exists(_.message == "leaf assert boom"))
        assert(om.prints.size == 1)
        assert(om.prints.head.formatString == "leaf data=%d\n")
        assert(om.telemetrySlots.size == 1)

    test("4. Pure MLIR-to-MLIR .mlirbc roundtrip across independent Contexts + omlib Evaluator verification"):
      @generator
      object RoundtripDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          given ClockScope = ClockScope.posedge(io.clock)
          given ResetScope = ResetScope.syncActiveHigh(io.reset)
          val r            = RegInit(0.U(p.width))
          r      := io.data
          io.out := r
          Assert(always(io.a.S |-> (io.a.S ### io.b.S)), "rt_req_ack")
          Cover(io.en.S, "rt_en")
          TestFirrtlOps.emitPrintf(io.clock, io.en, "rt=%d\n", Seq(r), "rt_p")

      val mlirText = withContext:
        val mod = buildModule(RoundtripDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        printIr(mod.getOperation)

      // Reload into a brand-new MLIR Context (zero Scala state shared!) and finish pipeline -> omlib evaluate
      withContext:
        val reloaded = summon[MlirModuleApi].moduleCreateParse(mlirText)
        val res      = GoldenGatePipeline.compileToVerilog(
          reloaded,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            codecCase = ZeroSkipRleCodec.caseName,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = true,
            fame1Transform = true
          )
        )
        // Evaluated directly from lowered CIRCT `om.class @FameMetadata` via `omlib`!
        assert(res.om.ltlMonitors.size == 2)
        assert(res.om.events.exists(_.label == "rt_req_ack"))
        assert(res.om.events.exists(e => e.label == "rt_en" && e.kind == "Cover"))
        assert(res.om.prints.exists(_.formatString == "rt=%d\n"))
        assert(res.om.telemetrySlots.size == 1)
        assert(res.om.channels.nonEmpty)
        assert(res.verilog.contains("BUFGCE"))
        assert(res.verilog.contains("CE_TYPE(\"SYNC\")"))
        assert(!res.verilog.contains("AbstractClockGate"))
        assert(!res.verilog.contains("$fatal"))
        assert(!res.verilog.contains("$fwrite"))
        assert(!res.verilog.contains("assert property"))

    test(
      "5. Fame1TransformPass: cross-hierarchy ccDeps + multi-clock XDC OM + instance_choice (BUFGCE vs AbstractClockGate)"
    ):
      @generator
      object CombChild extends Generator[FameTestParam, VerifLayers, MultiClkIO, MultiClkProbe]:
        def architecture(p: FameTestParam) =
          val io = summon[Interface[MultiClkIO]]
          // Pure combinational path through child instance!
          io.outData := io.inData

      @generator
      object DualClkHierTop extends Generator[FameTestParam, VerifLayers, MultiClkIO, MultiClkProbe]:
        def architecture(p: FameTestParam) =
          val io = summon[Interface[MultiClkIO]]
          val ch = CombChild.instantiate(p)
          ch.io.clkFast := io.clkFast
          ch.io.clkSlow := io.clkSlow
          ch.io.reset   := io.reset
          ch.io.inData  := io.inData
          io.outData    := ch.io.outData

      // 5a. XilinxFpga specialization via CIRCT --firrtl-specialize-option -> BUFGCE #(.CE_TYPE("SYNC")) + XDC OM
      withContext:
        val p   = FameTestParam(8)
        val mod = buildModule(DualClkHierTop, p, extra = CombChild.appendModule(p))
        FameOm.updateCircuit(FirrtlIrUtils.findCircuit(mod.getOperation)) { s =>
          s.copy(clockDomains =
            Vector(FameClockDomainRecord("clkFast", 1, 1, 1), FameClockDomainRecord("clkSlow", 1, 2, 2))
          )
        }
        val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(platform = TargetPlatform.XilinxFpga))
        assert(res.verilog.contains("BUFGCE"))
        assert(res.verilog.contains("CE_TYPE(\"SYNC\")"))
        assert(!res.verilog.contains("AbstractClockGate"))
        assert(res.verilog.contains("clockChannel_sink_bits_clkSlow"))
        // Cross-hierarchy ccDeps: outData_source_valid MUST depend on inData_sink_valid through CombChild!
        assert(res.verilog.contains("outData_source_valid ="))
        assert(res.verilog.contains("inData_sink_valid"))
        assert(res.xdc.contains("set_multicycle_path 2 -setup -from [get_clocks clkSlow]"))
        assert(res.om.xdcs.exists(_.mfmr == 2))

      // 5b. Simulation specialization -> AbstractClockGate (zero custom HostSpecializationPass!)
      withContext:
        val p   = FameTestParam(8)
        val mod = buildModule(DualClkHierTop, p, extra = CombChild.appendModule(p))
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(platform = TargetPlatform.Simulation, codecCase = SparseChunkCodec.caseName)
        )
        assert(res.verilog.contains("AbstractClockGate"))
        assert(!res.verilog.contains("BUFGCE"))

    test("6. Syntheke End-to-End: Functional Token/Flit Bridge + strictly separated Telemetry Slot -> FPGA SV & OM"):
      val nocBridgeProto = FameTokenFlitProtocol("NoCFlit")

      // 6a. Negotiate a Syntheke Wrapper with separate functional NoC Bridge AND Telemetry Slot!
      val emuDesign = wrapper("FameEmuTop") {
        val clkDom = FameClockDomain.Properties(freqRatioNum = 1, freqRatioDen = 1, mfmr = 1).declare
        val rstDom = FameResetDomain.Properties(clock = clkDom, activeHigh = true).declare

        val dut = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(NocDut)) {
          val clk = inward(FameClockProtocol).fixed(())
          val rst = inward(FameResetProtocol).fixed(())
          val noc =
            outward(nocBridgeProto).fixed(FameTokenFlitEndpoint("NoCFlit", clkDom, flitWidth = 64, tokenCredits = 4))
          parameters(_ => Right(NocDutParam(64)))
          (clk, rst, noc)
        }

        val telSlot = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameTelemetrySlot)) {
          val clk       = inward(FameClockProtocol).fixed(())
          val rst       = inward(FameResetProtocol).fixed(())
          val telemetry = outward(FameTelemetryProtocol).fixed(FameTelemetryEndpoint(clkDom, flitWidth = 64))
          parameters(_ => Right(FameTelemetrySlotParam("telemetry_clock", clkDom.id.name, flitWidth = 64)))
          (clk, rst, telemetry)
        }

        val dutClk = dut._1.boundary(clkDom)
        val dutRst = dut._2.boundary(rstDom)
        val telClk = telSlot._1.boundary(clkDom)
        val telRst = telSlot._2.boundary(rstDom)
        val nocOut = dut._3.boundary(FameTokenFlitEndpoint("NoCFlit", clkDom, flitWidth = 64, tokenCredits = 4))
        val telOut = telSlot._3.boundary(FameTelemetryEndpoint(clkDom, flitWidth = 64))
        (dutClk, dutRst, telClk, telRst, nocOut, telOut)
      }

      val resolved = emuDesign.negotiate
      assert(resolved.edges.exists(_.protocol eq nocBridgeProto))
      assert(resolved.edges.exists(_.protocol eq FameTelemetryProtocol))

      // 6b. Elaborate Target Island (DUT + Syntheke Telemetry Slot) and run full FAME pipeline -> FPGA SV + OM!
      withContext:
        val dutP  = NocDutParam(64)
        val slotP = FameTelemetrySlotParam("telemetry_clock", "clock", 64)

        val mod     = buildModule(
          EmuWrap,
          dutP,
          extra = {
            NocDut.appendModule(dutP)
            FameTelemetrySlot.appendModule(slotP)
          }
        )
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        FameSynthekeBridgeExporter.exportToCircuit(
          circuit = circuit,
          resolved = resolved,
          dutModuleName = NocDut.moduleName(dutP),
          slotTagByMod = Map(FameTelemetrySlot.moduleName(slotP) -> slotP)
        )

        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            codecCase = SparseChunkCodec.caseName
          )
        )

        // Verify pure FPGA-synthesizable SV: BUFGCE, SparseChunk codec, grouped Syntheke channels, ZERO XMR/bind/sim-ops!
        assert(res.verilog.contains("BUFGCE"))
        assert(res.verilog.contains("CE_TYPE(\"SYNC\")"))
        assert(res.verilog.contains("sparse_idle_cycles"))
        assert(!res.verilog.contains("AbstractClockGate"))
        assert(!res.verilog.contains("$fatal"))
        assert(!res.verilog.contains("$fwrite"))
        assert(!res.verilog.contains("assert property"))
        assert(!res.verilog.contains("bind "))

        // Verify FAME OM evaluated via omlib has strictly separated functional NoC Bridge + Telemetry Slot!
        assert(res.om.bridges.exists(b => b.protocolKind == "NoCFlit" && !b.isTelemetry))
        assert(res.om.bridges.exists(b => b.protocolKind == "FameTelemetry" && b.isTelemetry))
        assert(res.om.telemetrySlots.size == 1)
        assert(res.om.events.exists(_.label == "noc_valid_fwd"))
        assert(res.om.events.exists(e => e.label == "noc_rx_beat" && e.kind == "Cover"))
        assert(res.om.prints.exists(_.formatString == "flit=%x\n"))
        assert(res.om.channels.exists(c => c.kind == "TokenFlitChannel"))
        assert(res.om.channels.exists(c => c.kind == "TelemetryChannel"))

    test("7. StateSnapshotPass: toggleable FF/LUTRAM ICAPE3 + unified firrtl.mem Freeze-Mode Drain (multi-instance)"):
      val multiInstMemMlir =
        """module {
          |  firrtl.circuit "SnapTop" {
          |    firrtl.module @CoreWithMem(
          |      in %clock: !firrtl.clock,
          |      in %reset: !firrtl.uint<1>,
          |      in %wen: !firrtl.uint<1>,
          |      in %addr: !firrtl.uint<3>,
          |      in %wdata: !firrtl.uint<128>,
          |      out %rdata: !firrtl.uint<128>,
          |      out %cnt: !firrtl.uint<16>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c0 = firrtl.constant 0 : !firrtl.uint<16>
          |      %c1 = firrtl.constant 1 : !firrtl.uint<16>
          |      %r = firrtl.regreset %clock, %reset, %c0 {name = "cycle_cnt"} : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<16>, !firrtl.uint<16>
          |      %add = firrtl.add %r, %c1 : (!firrtl.uint<16>, !firrtl.uint<16>) -> !firrtl.uint<17>
          |      %nxt = firrtl.tail %add, 1 : (!firrtl.uint<17>) -> !firrtl.uint<16>
          |      firrtl.matchingconnect %r, %nxt : !firrtl.uint<16>
          |      firrtl.matchingconnect %cnt, %r : !firrtl.uint<16>
          |
          |      %rp, %wp = firrtl.mem Undefined {
          |        depth = 8 : i64,
          |        name = "sram",
          |        portNames = ["r", "w"],
          |        readLatency = 1 : i32,
          |        writeLatency = 1 : i32
          |      } : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<128>>,
          |          !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      %r_clk = firrtl.subfield %rp[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<128>>
          |      %r_en = firrtl.subfield %rp[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<128>>
          |      %r_addr = firrtl.subfield %rp[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<128>>
          |      %r_data = firrtl.subfield %rp[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<128>>
          |      %c1_1 = firrtl.constant 1 : !firrtl.uint<1>
          |      firrtl.matchingconnect %r_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %r_en, %c1_1 : !firrtl.uint<1>
          |      firrtl.matchingconnect %r_addr, %addr : !firrtl.uint<3>
          |      firrtl.matchingconnect %rdata, %r_data : !firrtl.uint<128>
          |
          |      %w_clk = firrtl.subfield %wp[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      %w_en = firrtl.subfield %wp[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      %w_addr = firrtl.subfield %wp[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      %w_data = firrtl.subfield %wp[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      %w_mask = firrtl.subfield %wp[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<128>, mask: uint<1>>
          |      firrtl.matchingconnect %w_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %w_en, %wen : !firrtl.uint<1>
          |      firrtl.matchingconnect %w_addr, %addr : !firrtl.uint<3>
          |      firrtl.matchingconnect %w_data, %wdata : !firrtl.uint<128>
          |      firrtl.matchingconnect %w_mask, %wen : !firrtl.uint<1>
          |    }
          |    firrtl.module @SnapTop(
          |      in %clock: !firrtl.clock,
          |      in %reset: !firrtl.uint<1>,
          |      in %wen: !firrtl.uint<1>,
          |      in %addr: !firrtl.uint<3>,
          |      in %wdata: !firrtl.uint<128>,
          |      out %rdata: !firrtl.uint<128>,
          |      out %cnt: !firrtl.uint<16>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c0_clk, %c0_rst, %c0_wen, %c0_addr, %c0_wd, %c0_rd, %c0_cnt = firrtl.instance c0 interesting_name @CoreWithMem(
          |        in clock: !firrtl.clock, in reset: !firrtl.uint<1>, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<3>, in wdata: !firrtl.uint<128>, out rdata: !firrtl.uint<128>, out cnt: !firrtl.uint<16>
          |      )
          |      %c1_clk, %c1_rst, %c1_wen, %c1_addr, %c1_wd, %c1_rd, %c1_cnt = firrtl.instance c1 interesting_name @CoreWithMem(
          |        in clock: !firrtl.clock, in reset: !firrtl.uint<1>, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<3>, in wdata: !firrtl.uint<128>, out rdata: !firrtl.uint<128>, out cnt: !firrtl.uint<16>
          |      )
          |      firrtl.matchingconnect %c0_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %c0_rst, %reset : !firrtl.uint<1>
          |      firrtl.matchingconnect %c0_wen, %wen : !firrtl.uint<1>
          |      firrtl.matchingconnect %c0_addr, %addr : !firrtl.uint<3>
          |      firrtl.matchingconnect %c0_wd, %wdata : !firrtl.uint<128>
          |      firrtl.matchingconnect %c1_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %c1_rst, %reset : !firrtl.uint<1>
          |      firrtl.matchingconnect %c1_wen, %wen : !firrtl.uint<1>
          |      firrtl.matchingconnect %c1_addr, %addr : !firrtl.uint<3>
          |      firrtl.matchingconnect %c1_wd, %wdata : !firrtl.uint<128>
          |      %xor_rd = firrtl.xor %c0_rd, %c1_rd : (!firrtl.uint<128>, !firrtl.uint<128>) -> !firrtl.uint<128>
          |      %xor_cnt = firrtl.xor %c0_cnt, %c1_cnt : (!firrtl.uint<16>, !firrtl.uint<16>) -> !firrtl.uint<16>
          |      firrtl.matchingconnect %rdata, %xor_rd : !firrtl.uint<128>
          |      firrtl.matchingconnect %cnt, %xor_cnt : !firrtl.uint<16>
          |    }
          |  }
          |}
          |""".stripMargin

      // 7a. Disabled by default (`enableStateSnapshot = false`): zero snapshot ports/ICAPE3/OM overhead
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(multiInstMemMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(platform = TargetPlatform.XilinxFpga, enableStateSnapshot = false)
        )
        assert(!res.verilog.contains("ICAPE3"))
        assert(!res.verilog.contains("AbstractIcapStub"))
        assert(!res.verilog.contains("fame_mem_drain"))
        assert(res.om.stateElements.isEmpty)
        assert(res.om.memDrains.isEmpty)

      // 7b. Enabled on XilinxFpga: ICAPE3 + Freeze-Mode MemDrain BUFGCE + multi-instance OM + Readback XDC
      val fpgaOm = withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(multiInstMemMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            enableStateSnapshot = true,
            preserveStateDontTouch = true,
            enableMemFreezeDrain = true,
            enableIcapBridge = true,
            memDrainChunkBits = 64
          )
        )
        assert(!res.verilog.contains("BUFGCE"))
        assert(res.verilog.contains("FameXilinxBufgctrlGate"))
        assert(res.verilog.contains("BUFGCTRL"))
        assert(res.verilog.contains("PRESELECT_I0"))
        assert(res.verilog.contains("ICAPE3"))
        assert(res.verilog.contains("STARTUPE3"))
        assert(!res.verilog.contains("AbstractIcapStub"))
        assert(!res.verilog.contains("AbstractStartupStub"))
        assert(res.verilog.contains("fame_mem_drain_en"))
        assert(res.verilog.contains("fame_mem_drain_we"))
        assert(res.verilog.contains("fame_mem_drain_wdata"))
        assert(res.verilog.contains("fame_mem_drain_data"))
        assert(res.verilog.contains("fame_gsr"))
        assert(res.verilog.contains("fame_startup_eos"))
        assert(res.xdc.contains("BITSTREAM.READBACK.SECURITY NONE"))
        assert(res.xdc.contains("BITSTREAM.READBACK.ICAP_SELECT TOP"))
        // Real omlib-evaluated OM tracks BOTH c0 and c1 instances cleanly without duplicating CoreWithMem!
        assert(res.om.stateElements.size == 2)
        assert(res.om.stateElements.map(_.instancePath).toSet == Set("SnapTop.c0", "SnapTop.c1"))
        assert(res.om.stateElements.forall(s => s.signalName == "cycle_cnt" && s.width == 16 && s.dontTouch))
        assert(res.om.memDrains.size == 2)
        assert(res.om.memDrains.map(_.instancePath).toSet == Set("SnapTop.c0", "SnapTop.c1"))
        assert(
          res.om.memDrains.forall(m => m.memName == "sram" && m.depth == 8 && m.width == 128 && m.wordsPerEntry == 2)
        )
        assert(res.om.channels.exists(_.kind == "MemDrainChannel"))
        assert(res.om.channels.exists(_.kind == "IcapReadbackChannel"))
        res.om

      // 7c. Independently toggleable: Simulation platform + ICAP enabled + MemFreezeDrain disabled
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(multiInstMemMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            enableStateSnapshot = true,
            enableMemFreezeDrain = false,
            enableIcapBridge = true
          )
        )
        assert(res.verilog.contains("AbstractClockGate"))
        assert(res.verilog.contains("AbstractIcapStub"))
        assert(!res.verilog.contains("ICAPE3"))
        assert(!res.verilog.contains("fame_mem_drain"))
        assert(res.om.stateElements.size == 2)
        assert(res.om.memDrains.isEmpty)

      // 8. End-to-End .ll reconciliation (Vivado 2026.2 Revision 4 `SLR1 0` + legacy `SLR=0`) + UltraScale+ 93-word ICAPE3 decode + Replay Bundle!
      val llBuilder = new StringBuilder
      llBuilder.append("Revision 4\n; Vivado 2026.2 Logic Allocation test fixture (UltraScale+ multi-SLR)\n")
      for bit <- 0 until 16 do
        val invTag = if bit == 0 then " Invert=1" else ""
        llBuilder.append(
          f"Bit ${1000 + bit} 0x00010002 ${32 + bit} SLR=0 Block=SLICE_X10Y20 Latch=AQ Net=target/c0/cycle_cnt_reg[$bit]$invTag\n"
        )
      for bit <- 0 until 16 do
        llBuilder.append(
          f"Bit ${2000 + bit} 0x00020004 ${64 + bit} SLR1 0 Block=SLICE_X50Y80 Latch=BQ Net=target/c1/cycle_cnt[$bit]\n"
        )

      val llEntries = LogicAllocationParser.parse(llBuilder.toString())
      assert(llEntries.size == 32)
      val plan      = LogicAllocationParser.reconcile(fpgaOm, llEntries, strictMode = true)
      assert(plan.coverage.isComplete)
      assert(plan.coverage.totalBits == 32)
      assert(plan.farFrames == Vector(SlrFrameAddr(0, 0x00010002L), SlrFrameAddr(1, 0x00020004L)))

      // Verify UltraScale+ ICAPE3 per-FAR / multi-SLR capture packets (CTL1[23], RCFG, 220-word read, 2 trailing NOOPs)
      val multiErr    = intercept[IllegalArgumentException](IcapFrameDecoder.buildCaptureCommandWords(plan))
      assert(multiErr.getMessage.contains("buildCapturePackets"))
      val icapPkts    = IcapFrameDecoder.buildCapturePackets(plan)
      assert(icapPkts.size == 2)
      assert(icapPkts(0).slr == 0 && icapPkts(0).frameAddr == 0x00010002L)
      assert(icapPkts(1).slr == 1 && icapPkts(1).frameAddr == 0x00020004L)
      for pkt <- icapPkts do
        assert(pkt.cmdWords.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.WordSync)))
        assert(pkt.cmdWords.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.WordCaptureBit)))
        assert(pkt.cmdWords.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdRcfg)))
        assert(
          pkt.cmdWords.takeRight(2) == Vector.fill(2)(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.WordNoop))
        )
      val desyncWords = IcapFrameDecoder.buildCaptureDesyncWords()
      assert(desyncWords.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdDesync)))

      // Synthesize 220-word raw UltraScale+ ICAPE3 captures (active-low CLB FF readback per UG570 & VU13P silicon!)
      val rawF0 = Array.fill(IcapFrameDecoder.UltraScalePlusRandomReadWords)(0)
      val rawF1 = Array.fill(IcapFrameDecoder.UltraScalePlusRandomReadWords)(0)
      // Fill active-low 1s for 93-word frame region starting at index 122 (2 status + 120 dummy/pad)
      for i <- 0 until IcapFrameDecoder.UltraScalePlusFrameWords do
        rawF0(122 + i) = 0xffffffff
        rawF1(122 + i) = 0xffffffff
      rawF0(122 + 1) =
        IcapFrameDecoder.selectMapBitSwap((0xdead ^ 1) ^ 0xffffffff) // frameOffset 32..47, bit 0 inverted, active-low
      rawF1(122 + 2) = IcapFrameDecoder.selectMapBitSwap(0xbeef ^ 0xffffffff) // frameOffset 64..79, active-low

      val f0Words = IcapFrameDecoder.extractFrameFromRawRead(rawF0)
      val f1Words = IcapFrameDecoder.extractFrameFromRawRead(rawF1)

      val mem0Chunks = Vector.tabulate(16)(i =>
        if i == 0 then BigInt("aabbccddeeff0011", 16) else if i == 1 then BigInt("1122334455667788", 16) else BigInt(i)
      )
      val mem1Chunks = Vector.tabulate(16)(i => BigInt(0x100 + i))

      val decoded = IcapFrameDecoder.decodeSnapshot(
        om = fpgaOm,
        plan = plan,
        capturedFrames = Map(SlrFrameAddr(0, 0x00010002L) -> f0Words, SlrFrameAddr(1, 0x00020004L) -> f1Words),
        drainedMemChunks = Map(0 -> mem0Chunks, 1 -> mem1Chunks),
        targetCycle = 123456L,
        framesAreBitSwapped = true,
        activeLowClbReadback = true
      )
      assert(decoded.registers.find(_.instancePath == "SnapTop.c0").get.hexValue == "dead")
      assert(decoded.registers.find(_.instancePath == "SnapTop.c1").get.hexValue == "beef")
      assert(
        decoded.memories.find(_.instancePath == "SnapTop.c0").get.hexEntries.head == "1122334455667788aabbccddeeff0011"
      )

      // Emit simulator-agnostic standard replay bundle (`manifest.json`, `state.json`, `mem/*.hex`, `init_state.sv`, `boundary_stimulus.jsonl`, `replay_tb.sv`)
      val bundleDir = os.temp.dir(prefix = "zaozi-fame-replay-")
      try
        val stim     = Vector(
          BoundaryStimulusRecord(123456L, "wen_sink", "wen", 1, "1"),
          BoundaryStimulusRecord(123456L, "addr_sink", "addr", 3, "5"),
          BoundaryStimulusRecord(123457L, "wen_sink", "wen", 1, "0")
        )
        val manifest = ReplayBundleEmitter.emit(
          outputDir = bundleDir,
          om = fpgaOm,
          plan = plan,
          snapshot = decoded,
          stimulus = stim,
          windowCycles = 1000L
        )
        assert(manifest.snapshotCycle == 123456L)
        assert(manifest.farFrameCount == 2)
        assert(manifest.coverage.isComplete)
        assert(os.exists(bundleDir / "manifest.json"))
        assert(os.exists(bundleDir / "state.json"))
        assert(os.exists(bundleDir / "boundary_stimulus.jsonl"))
        val initSv   = os.read(bundleDir / "init_state.sv")
        assert(initSv.contains("u_dut.c0.cycle_cnt = 16'hdead;"))
        assert(initSv.contains("u_dut.c1.cycle_cnt = 16'hbeef;"))
        assert(initSv.contains("$readmemh(\"mem/mem_0_sram.hex\", u_dut.c0.sram);"))
        assert(initSv.contains("$readmemh(\"mem/mem_1_sram.hex\", u_dut.c1.sram);"))
        val mem0Hex  = os.read.lines(bundleDir / "mem" / "mem_0_sram.hex")
        assert(mem0Hex.size == 8)
        assert(mem0Hex.head == "1122334455667788aabbccddeeff0011")
        val tbSv     = os.read(bundleDir / "replay_tb.sv")
        assert(tbSv.contains("$fsdbDumpfile"))
        assert(tbSv.contains("`include \"init_state.sv\""))
      finally os.remove.all(bundleDir)

    test(
      "8. Standard Syntheke Functional Bridges (FameAxi4LiteMemBridge + FameUartBridge) & Simulation Probe Lowering"
    ):
      withContext:
        val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
        val circuit                                                    = summon[CircuitApi].op("StdBridgeTestTop")
        mod.getBody.appendOwnedOperation(circuit.operation)
        given org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit = circuit
        val noopDefs                                                   = new org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions:
          def define(
            name:              String,
            owner:             AnyRef,
            hardwareParameter: ujson.Value
          )(module:            => MlirModule
          )(
            using Arena
          ): Unit = ()
        val dramP                                                      = FameAxi4LiteMemBridgeParam(64)
        val uartP                                                      = FameUartBridgeParam(divisor = 16, flitWidth = 64)
        me.jiuyang.zaozi.default.Elaborate.withDefinitions(noopDefs):
          FameAxi4LiteMemBridge.appendModule(dramP)
          FameUartBridge.appendModule(uartP)
        val buf     = new StringBuilder
        mod.getOperation.print(s => buf.append(s))
        val mlirTxt = buf.toString
        assert(mlirTxt.contains(FameAxi4LiteMemBridge.moduleName(dramP)))
        assert(mlirTxt.contains(FameUartBridge.moduleName(uartP)))
        assert(mlirTxt.contains("arValid"))
        assert(mlirTxt.contains("serialTx"))
        assert(mlirTxt.contains("serialRx"))
        assert(mlirTxt.contains("flit: uint<64>"))

    test("9. Regression (#4892343441/#4892345155/#4892345093): direct firrtl.circuit root & immortal TypeID"):
      val circuitMlir =
        """module {
          |  firrtl.circuit "DirectCircuitRoot" {
          |    firrtl.module @DirectCircuitRoot(
          |      in %clock: !firrtl.clock,
          |      in %arst: !firrtl.asyncreset,
          |      in %d: !firrtl.uint<8>,
          |      out %q: !firrtl.uint<8>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c0 = firrtl.constant 0 : !firrtl.uint<8>
          |      %r = firrtl.regreset %clock, %arst, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |      firrtl.matchingconnect %r, %d : !firrtl.uint<8>
          |      firrtl.matchingconnect %q, %r : !firrtl.uint<8>
          |    }
          |  }
          |}
          |""".stripMargin
      // 9a. Pass `firrtl.circuit` directly to `runStandalone` (not `builtin.module`)
      withContext:
        val root    = summon[OperationApi].operationCreateParse(circuitMlir, "direct_circuit_standalone.mlir")
        val circuit = FirrtlIrUtils.findCircuit(root)
        System.gc()
        new CoerceAsyncToSyncResetPass().runStandalone(circuit)
        val ir      = printIr(circuit)
        assert(!ir.contains("!firrtl.asyncreset"))
        assert(ir.contains("in %arst: !firrtl.uint<1>"))

      // 9b. Pass `firrtl.circuit` directly to `GoldenGatePipeline.runPasses`
      withContext:
        val root    = summon[OperationApi].operationCreateParse(circuitMlir, "direct_circuit_pipeline.mlir")
        val circuit = FirrtlIrUtils.findCircuit(root)
        System.gc()
        GoldenGatePipeline.runPasses(
          circuit,
          GoldenGateConfig(
            coerceAsyncReset = true,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            fame1Transform = true
          )
        )
        val ir      = printIr(circuit)
        assert(ir.contains("DirectCircuitRoot_fame1_target"))
        assert(ir.contains("clockChannel_sink_valid"))

    test("10. Regression (#4892343804/#4892343991/#4892344073): Fame1TransformPass ccDeps precision"):
      val ccDepsMlir =
        """module {
          |  firrtl.circuit "CcDepsTop" {
          |    firrtl.module @CcDepsTop(
          |      in %clock: !firrtl.clock,
          |      in %sel: !firrtl.uint<1>,
          |      in %a: !firrtl.uint<8>,
          |      in %b: !firrtl.uint<8>,
          |      in %inReg: !firrtl.uint<8>,
          |      in %inAgg: !firrtl.bundle<f0: uint<8>, f1: uint<8>>,
          |      out %whenOut: !firrtl.uint<8>,
          |      out %regOut: !firrtl.uint<8>,
          |      out %aggRegOut: !firrtl.uint<8>,
          |      out %aggOut: !firrtl.bundle<f0: uint<8>, f1: uint<8>>,
          |      out %wireOutA: !firrtl.uint<8>,
          |      out %wireOutB: !firrtl.uint<8>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      // 1. Register destination MUST break combinational dep (no feedback deadlock!)
          |      %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<8>
          |      firrtl.matchingconnect %r, %inReg : !firrtl.uint<8>
          |      firrtl.matchingconnect %regOut, %r : !firrtl.uint<8>
          |
          |      // 2. Aggregate register projection destination MUST also break combinational dep!
          |      %ar = firrtl.reg %clock : !firrtl.clock, !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %ar_f0 = firrtl.subfield %ar[f0] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %ar_f1 = firrtl.subfield %ar[f1] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      firrtl.matchingconnect %ar_f0, %inReg : !firrtl.uint<8>
          |      firrtl.matchingconnect %ar_f1, %a : !firrtl.uint<8>
          |      firrtl.matchingconnect %aggRegOut, %ar_f0 : !firrtl.uint<8>
          |
          |      // 3. `firrtl.when` condition `sel` MUST be included in `whenOut` dependencies!
          |      firrtl.when %sel : !firrtl.uint<1> {
          |        firrtl.matchingconnect %whenOut, %a : !firrtl.uint<8>
          |      } else {
          |        firrtl.matchingconnect %whenOut, %b : !firrtl.uint<8>
          |      }
          |
          |      // 4. Aggregate output subfield writes MUST propagate dependency to `aggOut`!
          |      %in_f0 = firrtl.subfield %inAgg[f0] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %in_f1 = firrtl.subfield %inAgg[f1] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %out_f0 = firrtl.subfield %aggOut[f0] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %out_f1 = firrtl.subfield %aggOut[f1] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      firrtl.matchingconnect %out_f0, %in_f0 : !firrtl.uint<8>
          |      firrtl.matchingconnect %out_f1, %in_f1 : !firrtl.uint<8>
          |
          |      // 5. Aggregate intermediate wire fields MUST stay isolated (no cross-field bleed!)
          |      %w = firrtl.wire : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %w_f0_w = firrtl.subfield %w[f0] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %w_f1_w = firrtl.subfield %w[f1] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      firrtl.matchingconnect %w_f0_w, %a : !firrtl.uint<8>
          |      firrtl.matchingconnect %w_f1_w, %b : !firrtl.uint<8>
          |      %w_f0_r = firrtl.subfield %w[f0] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      %w_f1_r = firrtl.subfield %w[f1] : !firrtl.bundle<f0: uint<8>, f1: uint<8>>
          |      firrtl.matchingconnect %wireOutA, %w_f0_r : !firrtl.uint<8>
          |      firrtl.matchingconnect %wireOutB, %w_f1_r : !firrtl.uint<8>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod      = summon[MlirModuleApi].moduleCreateParse(ccDepsMlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            fame1Transform = true
          )
        )
        val circuit  = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq("FamePlatform=Simulation".stringAttrGet).arrayAttrGet
        )
        val ts       = lowerToTs(mod, "CcDepsTop")
        // Cycle 0: reset host; Cycle 1: ALL sink_valids = 0 (only hostReset=0, in_fired regs are 1 at reset -> wait:
        // on reset, Sink `in_fired` resets to 1; run one finishing cycle so `in_fired` becomes 0, then test gating!)
        val resetCyc = Map(
          "hostReset"               -> true,
          "clockChannel_sink_valid" -> false
        )
        // Cycle 1: finish 1 target cycle so all `in_fired` regs clear to 0 (`clockChannel_sink_valid=1`, all valids=1, all readys=1)
        val primeCyc = Map(
          "hostReset"               -> false,
          "clockChannel_sink_valid" -> true,
          "sel_sink_valid"          -> true,
          "a_sink_valid"            -> true,
          "b_sink_valid"            -> true,
          "inReg_sink_valid"        -> true,
          "inAgg_sink_valid"        -> true,
          "whenOut_source_ready"    -> true,
          "regOut_source_ready"     -> true,
          "aggRegOut_source_ready"  -> true,
          "aggOut_source_ready"     -> true,
          "wireOutA_source_ready"   -> true,
          "wireOutB_source_ready"   -> true
        )
        // Cycle 2: ALL sink valids = 0!
        //   - regOut & aggRegOut MUST still have source_valid == 1 (sequential boundary!)
        //   - whenOut, aggOut, wireOutA, wireOutB MUST have source_valid == 0!
        val allZero  = Map("hostReset" -> false, "clockChannel_sink_valid" -> false)
        // Cycle 3: a=1, b=1, sel=0!
        //   - whenOut MUST still be 0 (missing `sel_sink_valid`!)
        //   - wireOutA == 1, wireOutB == 1, aggOut == 0
        val noSel    = Map("hostReset" -> false, "a_sink_valid" -> true, "b_sink_valid" -> true, "sel_sink_valid" -> false)
        // Cycle 4: a=1, b=0, sel=1, inAgg=1!
        //   - wireOutA == 1 (isolated from b!), wireOutB == 0 (isolated from a!)
        //   - whenOut == 0 (missing b!), aggOut == 1!
        val aAndAgg  = Map(
          "hostReset"        -> false,
          "a_sink_valid"     -> true,
          "b_sink_valid"     -> false,
          "sel_sink_valid"   -> true,
          "inAgg_sink_valid" -> true
        )
        // Cycle 5: a=1, b=1, sel=1 -> whenOut == 1!
        val allWhen  =
          Map("hostReset" -> false, "a_sink_valid" -> true, "b_sink_valid" -> true, "sel_sink_valid" -> true)

        val res = simTrace(ts, Seq(resetCyc, primeCyc, allZero, noSel, aAndAgg, allWhen))
        // Cycle 2 checks:
        assert(res("regOut_source_valid")(2))
        assert(res("aggRegOut_source_valid")(2))
        assert(!res("whenOut_source_valid")(2))
        assert(!res("aggOut_source_valid")(2))
        assert(!res("wireOutA_source_valid")(2))
        assert(!res("wireOutB_source_valid")(2))
        // Cycle 3 checks (sel missing -> whenOut MUST stay 0):
        assert(!res("whenOut_source_valid")(3))
        assert(res("wireOutA_source_valid")(3))
        assert(res("wireOutB_source_valid")(3))
        assert(!res("aggOut_source_valid")(3))
        // Cycle 4 checks (field isolation + aggregate output dep):
        assert(res("wireOutA_source_valid")(4))
        assert(!res("wireOutB_source_valid")(4))
        assert(res("aggOut_source_valid")(4))
        assert(!res("whenOut_source_valid")(4))
        // Cycle 5 checks (sel + a + b all valid -> whenOut valid):
        assert(res("whenOut_source_valid")(5))

    test("11. Regression (#4892343560): SignalExtractPass & LtlSynthesisPass inside nested firrtl.when"):
      @generator
      object WhenObsDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          when(io.en):
            when(io.a):
              val localOk = io.b & io.a
              TestFirrtlOps.emitAssert(io.clock, localOk, true.B, "nested_when_fail", "a_when")
              TestFirrtlOps.emitPrintf(io.clock, true.B, "v=%d\n", Seq(io.data), "p_when")
              Assert(localOk.S, "ltl_when")

      withContext:
        val mod = buildModule(WhenObsDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        val ir  = printIr(mod.getOperation)
        assert(!ir.contains("firrtl.assert"))
        assert(!ir.contains("firrtl.printf"))
        assert(!ir.contains("firrtl.int.verif."))
        // Full FPGA SV compilation must succeed cleanly (zero ref.define inside when, zero escaped values)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = true,
            fame1Transform = false
          )
        )
        assert(!res.verilog.contains("assert property"))
        assert(res.om.events.exists(_.label == "a_when"))
        assert(res.om.events.exists(_.label == "ltl_when"))
        assert(res.om.prints.exists(_.name == "p_when"))

      // Behavioral cycle-by-cycle check on BOTH the lifted LTL monitor AND the lifted firrtl.assert!
      withContext:
        val mod     = buildModule(WhenObsDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val monOut  = FirrtlIrUtils.appendPortToModule(
          topMod,
          "mon_fail",
          1.getUInt,
          org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
          FirrtlIrUtils.unknownLoc
        )
        val evIdx   = FirrtlIrUtils.readInstancePorts(monInst).find(_.name.contains("ltl_when")).get.index
        FirrtlIrUtils.emitConnect(topBody, monOut, monInst.getResult(evIdx.toLong), FirrtlIrUtils.unknownLoc)
        val ts      = lowerToTs(mod, topName)
        val out     = simTrace(
          ts,
          Seq(
            Map("reset" -> false, "en" -> false, "a" -> true, "b"  -> false), // outer when(en)=0 -> disabled -> fail=0
            Map("reset" -> false, "en" -> true, "a"  -> false, "b" -> false), // inner when(a)=0  -> disabled -> fail=0
            Map("reset" -> false, "en" -> true, "a"  -> true, "b"  -> false), // en=1, a=1, b=0   -> fail=1!
            Map("reset" -> false, "en" -> true, "a"  -> true, "b"  -> true)   // en=1, a=1, b=1   -> fail=0
          )
        )("mon_fail")
        assert(out == Vector(false, false, true, false))

    test(
      "12. Regression (#4892344278..#4892344913): cycle-accurate LtlSynthesisPass SVA behavioral proofs"
    ):
      /** Helper: synthesizes an LTL DUT with `LtlSynthesisPass`, wires every monitor output to a Top output port
        * `out_<label>`, lowers to HW IR, and simulates `trace` cycle-by-cycle!
        */
      def runLtlSim(
        dutGen: Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe],
        trace:  Seq[Map[String, Boolean]]
      ): Map[String, Vector[Boolean]] =
        withContext:
          val mod     = buildModule(dutGen, FameTestParam(8))
          new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
          new LtlSynthesisPass(boundedLivenessCycles = Some(8)).runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topName = FirrtlIrUtils.circuitName(circuit)
          val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
          val topBody = FirrtlIrUtils.moduleBody(topMod)
          val monInst = InstanceGraph
            .build(circuit)
            .instancesIn(topMod)
            .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
            .get
          val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
            monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
          )
          val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
          for d <- descs do
            val pOut = FirrtlIrUtils.appendPortToModule(
              topMod,
              s"out_${d.label}",
              1.getUInt,
              org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
              FirrtlIrUtils.unknownLoc
            )
            FirrtlIrUtils.emitConnect(
              topBody,
              pOut,
              monInst.getResult(iPorts(d.portName).toLong),
              FirrtlIrUtils.unknownLoc
            )
          val ts      = lowerToTs(mod, topName)
          simTrace(ts, trace)

      // 12a. `throughout` (#4892344374), `intersect` (#4892344278), overlapping `a[*3]` (#4892344436),
      //      non-saturating `a[->2]` (#4892344501), `Cover(eventually(a))` & property `LtlOr` (#4892344579)
      @generator
      object LtlSeqCasesDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Cover(io.a throughout io.b.S, "th_imm")
          Cover(io.a throughout (io.b.S ### io.en.S), "th_seq")
          Cover(((io.a.S.*(3)).intersect(io.b.S.*(2))) | (io.a.S & !io.a.I), "isect_impossible")
          Cover((io.a.S.*(1, Some(3))).intersect(io.b.S.*(2)), "isect_var2")
          Assert(always((io.a.S.*(3)) |-> io.b.I), "rep3_overlap")
          Assert(always((io.a.S.*->(2, 2)) |-> io.b.I), "goto2_multi")
          Cover(eventually(io.en.S), "cov_ev")
          Assert((io.a.S implies io.b.I) | (io.en.S implies io.b.I), "prop_or")

      val simA = runLtlSim(
        LtlSeqCasesDut,
        Seq(
          // cyc 0: reset=1
          Map("reset" -> true, "a"  -> false, "b" -> false, "en" -> false),
          // cyc 1: a=0, b=1 -> `a throughout b` MUST be false!
          Map("reset" -> false, "a" -> false, "b" -> true, "en"  -> false),
          // cyc 2: a=1, b=1 -> `a throughout b` = true; starts `th_seq` (a=1,b=1); 1st `a` of rep3 & goto2
          Map("reset" -> false, "a" -> true, "b"  -> true, "en"  -> false),
          // cyc 3: a=1, b=1, en=1 -> `th_seq` hits! `isect_var2` (a>=2,b==2) hits! 2nd `a` of rep3 & goto2 (b=1 -> ok)
          Map("reset" -> false, "a" -> true, "b"  -> true, "en"  -> true),
          // cyc 4: a=1, b=1 -> 3rd `a` (rep3 hits, b=1 -> ok), `isect_impossible` MUST be false!
          Map("reset" -> false, "a" -> true, "b"  -> true, "en"  -> false),
          // cyc 5: a=1, b=0 -> 4th consecutive `a`! overlapping `rep3` MUST FAIL (`b=0`) AND `goto2` MUST FAIL!
          Map("reset" -> false, "a" -> true, "b"  -> false, "en" -> false),
          // cyc 6: a=0, b=1 -> breaks `a` run; `th_seq` starts with a=0,b=1 -> must not match at cyc 7
          Map("reset" -> false, "a" -> false, "b" -> true, "en"  -> false),
          // cyc 7: a=1, b=0, en=1 -> `a` drops in `th_seq` at cyc 6 so `th_seq` = false; `prop_or`: (1->0)||(1->0) = FAIL!
          Map("reset" -> false, "a" -> true, "b"  -> false, "en" -> true)
        )
      )
      // `a throughout b`: false at cyc 1 (a=0, b=1!), true at cyc 2,3,4
      assert(!simA("out_th_imm")(1))
      assert(simA("out_th_imm")(2))
      // `a throughout (b ##1 en)`: true at cyc 3, false at cyc 7 (a was 0 at cyc 6!)
      assert(simA("out_th_seq")(3))
      assert(!simA("out_th_seq")(7))
      // `a[*3] intersect b[*2]`: MUST NEVER match on any cycle!
      assert(simA("out_isect_impossible").forall(!_))
      // `a[*1:3] intersect b[*2]`: false at cyc 2 (a=1 cyc), true at cyc 3 (both 2 cycles!)
      assert(!simA("out_isect_var2")(2))
      assert(simA("out_isect_var2")(3))
      // `always(a[*3] |-> b)`: ok at cyc 4 (b=1), MUST FAIL at cyc 5 (overlapping 4th `a`, b=0)!
      assert(!simA("out_rep3_overlap")(4))
      assert(simA("out_rep3_overlap")(5))
      // `always(a[->2] |-> b)`: ok at cyc 3 (2nd `a`, b=1), MUST FAIL at cyc 5 (4th `a`, b=0)!
      assert(!simA("out_goto2_multi")(3))
      assert(simA("out_goto2_multi")(5))
      // `Cover(eventually(en))`: hits on cycles 3 & 7 where en=1
      assert(simA("out_cov_ev")(3) && simA("out_cov_ev")(7) && !simA("out_cov_ev")(4))
      // `(a -> b) || (en -> b)`: fails at cyc 7 (a=1,en=1,b=0), passes at cyc 5 (a=1,en=0,b=0 -> right branch holds!)
      assert(!simA("out_prop_or")(5))
      assert(simA("out_prop_or")(7))

      // 12b. Ranged concat existential (#4892344661), nested binary concat (#4892344714),
      //      trigger-relative repeat consequent (#4892344769), and per-property `enable` disable-iff (#4892344913)
      @generator
      object LtlPropCasesDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          // `en` acts as `req`, `a` as `a`, `b` as `b`, and `data === 1` as 4th boolean `d0`
          val d0 = io.data === 1.U(p.width)
          // Existential ranged concat: `req |-> (a ##[1:2] b ##1 d0)`
          Assert(always(io.en.S |-> (io.a.S.##(1, Some(2))(io.b.S).###(d0.S))), "ranged_cat")
          // Nested binary concat: `req |-> ((a ##1 b) ##1 d0)`
          Assert(always(io.en.S |-> ((io.a.S ### io.b.S) ### d0.S)), "nested_cat")
          // Trigger-relative repetition consequent: `req |-> a[*3]`
          Assert(always(io.en.S |-> (io.a.S.*(3))), "trig_rep3")
          // Per-property `enable` with `disable iff (!enable)`: `a |-> (a ##2 b)` enabled by `en`
          Assert(always(io.a.S |-> (io.a.S.##(2)(io.b.S))), io.en, "en_dis_iff")

      // Trace 1: ALL Copilot "valid trace MUST NOT fail" cases!
      val simValid    = runLtlSim(
        LtlPropCasesDut,
        Seq(
          Map("reset" -> true, "en"  -> false, "a" -> false, "b" -> false, "data[0]" -> false),
          Map("reset" -> false, "en" -> true, "a"  -> true, "b"  -> false, "data[0]" -> false), // t0: req@0, a@0
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> true,
            "b"       -> true,
            "data[0]" -> false
          ), // t1: b@1, a@1; en=0 aborts `en_dis_iff`!
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> true,
            "b"       -> true,
            "data[0]" -> true
          ), // t2: b@2, d0@2 (nested_cat ok!), 3rd a (trig_rep3 ok!)
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> true
          ), // t3: d0@3 (ranged_cat ok!)
          Map("reset" -> false, "en" -> false, "a" -> false, "b" -> false, "data[0]" -> false)
        )
      )
      // Trace 1b: Copilot's exact `ranged_cat` case: c=0@2, c=1@3 (first candidate fails, second succeeds!)
      val simRanged   = runLtlSim(
        LtlPropCasesDut,
        Seq(
          Map("reset" -> true, "en"  -> false, "a" -> false, "b" -> false, "data[0]" -> false),
          Map("reset" -> false, "en" -> true, "a"  -> true, "b"  -> false, "data[0]" -> false), // t0: req@0, a@0
          Map("reset" -> false, "en" -> false, "a" -> true, "b"  -> true, "data[0]"  -> false), // t1: b@1
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> true,
            "b"       -> true,
            "data[0]" -> false
          ), // t2: b@2, d0=0@2 (first candidate fails, second alive!)
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> true
          ), // t3: d0=1@3 (second candidate SUCCEEDS!)
          Map("reset" -> false, "en" -> false, "a" -> false, "b" -> false, "data[0]" -> false)
        )
      )
      // Trace 1c: Strict `disable iff (!enable)` abort check: `en=1, a=1` at t0, `en=0` at t1, `en=1, b=0` at t2 -> MUST NOT fail!
      val simDisAbort = runLtlSim(
        LtlPropCasesDut,
        Seq(
          Map("reset" -> true, "en"  -> false, "a" -> false, "b" -> false, "data[0]" -> false),
          Map(
            "reset"   -> false,
            "en"      -> true,
            "a"       -> true,
            "b"       -> false,
            "data[0]" -> false
          ), // t0: en=1, a=1 arms `a |-> (a ##2 b)`
          Map(
            "reset"   -> false,
            "en"      -> false,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> false
          ), // t1: en=0 MUST abort pending obligation!
          Map(
            "reset"   -> false,
            "en"      -> true,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> false
          ), // t2: en=1, b=0 -> MUST NOT fail!
          Map("reset" -> false, "en" -> true, "a"  -> false, "b" -> false, "data[0]" -> false)
        )
      )
      assert(simValid("out_nested_cat").forall(!_))
      assert(simValid("out_trig_rep3").forall(!_))
      assert(simValid("out_en_dis_iff").forall(!_))
      assert(simRanged("out_ranged_cat").forall(!_))
      assert(simDisAbort("out_en_dis_iff").forall(!_))

      // Trace 2: Verify real violations ARE caught on the exact expected cycles!
      val simFail = runLtlSim(
        LtlPropCasesDut,
        Seq(
          Map("reset" -> true, "en"  -> false, "a" -> false, "b" -> false, "data[0]" -> false),
          Map("reset" -> false, "en" -> true, "a"  -> true, "b"  -> false, "data[0]" -> false), // t0: req=1, a=1, en=1
          Map(
            "reset"   -> false,
            "en"      -> true,
            "a"       -> true,
            "b"       -> true,
            "data[0]" -> false
          ), // t1: a=1, b=1, en=1 (NOT aborted!)
          Map(
            "reset"   -> false,
            "en"      -> true,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> false
          ), // t2: a=0 (trig_rep3 fails!), d0=0 (nested_cat fails!), b=0 (en_dis_iff fails!)
          Map(
            "reset"   -> false,
            "en"      -> true,
            "a"       -> false,
            "b"       -> false,
            "data[0]" -> false
          ) // t3: d0=0 (ranged_cat fails!)
        )
      )
      assert(simFail("out_trig_rep3")(3))
      assert(simFail("out_nested_cat")(3))
      assert(simFail("out_en_dis_iff")(3))
      assert(simFail("out_ranged_cat")(4))

      // 12c. Pre-mutation validation (#4892344579): unsupported unbounded multi-sequence intersect fails cleanly
      //      WITHOUT deleting DUT verif/ltl ops!
      @generator
      object BadIntersectDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Cover((io.a.S.*->(2, 2)).intersect(io.b.S.*->(2, 2)), "bad_unbounded_isect")

      withContext:
        val mod   = buildModule(BadIntersectDut, FameTestParam(8))
        val threw =
          try
            new LtlSynthesisPass().runStandalone(mod.getOperation)
            false
          catch
            case ex: Throwable =>
              ex.getMessage != null && ex.getMessage.contains("unbounded")
        assert(threw)
        // IR MUST still be intact (not partially mutated!)
        val ir    = printIr(mod.getOperation)
        assert(ir.contains("firrtl.int.verif.cover"))

    test("13. Exhaustive 65,536-trace IEEE 1800-2017 Clause 16 differential proof (Review #6318095426)"):
      /** Runs ALL 65,536 four-tick traces of 4 independent booleans `(a, b, en, x)` in 64-lane word-parallel batches
        * (`1,024` batches x 4 ticks = ~15ms) and compares EVERY monitor output bit-for-bit against exact IEEE 1800
        * Clause 16 reference predicates!
        */
      @generator
      object Exhaustive4TickDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          val x = io.data === 1.U(p.width)
          // 1. Sequence `and` (#4902578073)
          Cover(io.a.S & (io.b.S ### io.en.S), "cov_seq_and")
          Assert((io.a.S & (io.b.S ### io.en.S)) |-> x.I, "imp_seq_and")
          // 2. Nested implication (#4902578082)
          Assert(io.en.S |-> ((io.a.S ### io.b.S) |-> x.I), "nested_imp")
          // 3. Property disjunction & nested property conjunction (#4902578085)
          Assert(((io.a.S ### io.b.S) |-> io.en.I) | x.I, "prop_or_ant")
          Assert(((io.a.S |-> io.b.I) & (io.en.S |-> (io.a.S ### io.b.S))) | x.I, "prop_and_or")
          // 4. Zero-repetition epsilon ##0 (#4902578108)
          Cover((io.a.S.*(0, Some(1))) ## io.b.S, "cov_rep0_cat0")
          // 5. Once-per-attempt cover & cover-implication all-endpoints (#4902578112)
          Cover(io.a.S.##(1, Some(2))(io.b.S), "cov_ranged_once")
          Cover((io.a.S.##(1, Some(2))(io.b.S)) |-> io.en.I, "cov_imp_all")
          // 6. Early failure before later disable & early short-branch cover hit (#4902578088)
          Assert(io.en.S |-> (io.a.S ### io.b.S), io.b, "early_fail_dis")
          Cover(io.en.S |-> (io.a.S.##(1, Some(2))(io.b.S)), "early_cov_hit")
          // 7. Weak until single-failure termination (#4902578094)
          Assert(io.en.S |-> (io.a.S.until(io.b.S)), "weak_until_term")
          // 8. Enclosing `when` is sampled start condition, NOT abort (#4902578130)
          when(io.en):
            Assert(io.a.S |=> io.b.S, "when_assert_1cyc")
            Cover(io.a.S ### io.b.S, "when_cover_1cyc")
          // 9. Exact `firtool` `##0` fusion for `(a[*0:1]) ##0 (##1 b)` & nonconsecutive `cover(a[=2])` (#7666838094)
          Cover((io.a.S.*(0, Some(1))) ### io.b.S, "cov_rep01_fuse_d1")
          Cover(io.a.S.*=(2, 2), "cov_nc2_no_reissue")
          // 10. Future constants under `disable iff`, nested clocked-repeat context, and `always`/`eventually` retirement (#7667166081)
          Assert(io.a.S |=> false.B.S, io.en, "dis_future_const0")
          Cover(io.a.S ### true.B.S, io.en, "dis_future_const1")
          Cover(((io.a.S.*(0, Some(1))) ### io.b.S).*(2), "cov_nested_rep_ctx")
          Assert(io.en.S |-> (((io.a.S.*(0, Some(1))) ### io.b.S).*(2)), "imp_nested_rep_ctx")
          Assert(io.en.S |-> always(io.a.S), "imp_always_retire")
          when(io.en):
            Cover(eventually(io.a.S), "when_cov_ev_retire")
          // 11. Empty-match horizon & `empty ##0 empty = ∅`, guarded `a[->1:2]` once-per-attempt, & IEEE §16.14.8 nonvacuity (#7667531160)
          Assert(io.en.S |-> (io.a.S.##(2)(io.b.S.*(0))), "imp_d2_rep0")
          Cover(io.a.S.##(2)(io.b.S.*(0)), "cov_d2_rep0")
          Cover((io.a.S.##(2)(io.b.S.*(0))).*(2), "cov_d2_rep0_x2")
          Cover(((io.a.S.*(0, Some(1)) ## io.b.S.*(0, Some(1))) ### x.S).*(2), "cov_empty_fuse_empty")
          when(io.en):
            Cover(io.a.S.*->(1, 2), "when_cov_goto12_once")
          Cover((io.a.S |-> io.b.I) | (io.en.S |-> x.I), "cov_ieee_nv_or")
          Cover(!(io.a.S |-> (!(io.b.S |-> x.I))), "cov_ieee_nv_not")
          // 12. Nullable antecedent `|=>`, unguarded `always(P)`, and unguarded `Cover(eventually(goal))` (#7668238717)
          Assert(io.a.S.*(0, Some(1)) |=> io.b.S, "nonov_nullable_ante")
          Assert(always(io.a.S.##(1, Some(2))(io.b.S)), "always_delay12")
          Cover(eventually(io.a.S.##(1, Some(2))(io.b.S)), "cov_ev_delay12")
          // 13. Positive-delay nullable `a[*0:1] ### b` / `a[*0] ### b` & `implies` / `iff` nonvacuity (#7668649396)
          Assert(io.en.S |-> ((io.a.S.*(0, Some(1))) ### io.b.S), "imp_to_rep01_d1")
          Assert(((io.a.S.*(0, Some(1))) ### io.b.S) |-> x.I, "rep01_d1_imp_x")
          Cover((io.a.S.*(0)) ### io.b.S, "cov_rep0_d1")
          Cover(io.a.S implies io.b.S, "cov_implies_ab")
          Cover(io.a.S implies (io.b.S |-> x.I), "cov_implies_nested")
          Cover((io.a.S |-> io.b.I) iff (io.en.S |-> x.I), "cov_iff_nested")
          // 14. Boolean `intersect` in unbounded monitors, unguarded `Cover` once-per-attempt, dead-branch `or`,
          //     `iff` OR nonvacuity (both orientations + under `not`), and nullable overlapped antecedents (#7668783851/#7668971063)
          Assert(io.en.S |-> ((io.a.S intersect io.b.S).until(x.S)), "isect_bool_until")
          Assert((io.a.S intersect io.b.S) |-> always(io.en.S), "isect_bool_always")
          Assert(((io.a.S intersect io.b.S) ### (x.S.*->(1, 1))) |-> io.en.I, "isect_bool_goto_imp")
          Cover((io.a.S intersect io.b.S) ### (x.S.*->(1, 1)), "cov_isect_bool_goto")
          Cover(io.en throughout (io.a.S ##+ io.b.S), "cov_th_unb_once")
          Cover((io.a.S.*=(1, 1)).*(1), "cov_nc1_rep1_once")
          Cover(io.a.S ##+ io.b.S, "cov_unb_del_once")
          Assert(((io.a.S.*(0)) ## io.b.S) | io.en.S, "dead_fuse_or_en")
          Cover((io.a.S |-> io.b.I) iff true.B.S, "cov_iff_true_rhs")
          Cover(true.B.S iff (io.a.S |-> io.b.I), "cov_iff_true_lhs")
          Cover((!(io.a.S |-> io.b.I)) iff false.B.S, "cov_iff_not_vac_rhs")
          Cover(false.B.S iff (!(io.a.S |-> io.b.I)), "cov_iff_not_vac_lhs")
          Assert((io.a.S.*(0, Some(1))) |-> io.b.S, "ov_nullable_r01_assert")
          Cover((io.a.S.*(0, Some(1))) |-> io.b.S, "ov_nullable_r01_cover")
          Assert((io.a.S.*(0, Some(2))) |-> io.b.S, "ov_nullable_r02_assert")
          Cover((io.a.S |-> io.b.S) implies x.S, "cov_vac_lhs_implies")
          // 15. Binary `ltl.and` & temporal `implies` nonvacuity across export and synthesis (#7669764547)
          Cover((io.a.S ### io.b.S) implies (io.en.S |-> x.S), "cov_seq_imp_vac_rhs")
          Assert((io.a.S ### io.b.S) implies (io.en.S |-> x.S), "ass_seq_imp_vac_rhs")
          Cover((io.a.S |-> io.b.S) implies (io.en.S ### x.S), "cov_vac_lhs_imp_seq")
          Assert((io.a.S |-> io.b.S) implies (io.en.S ### x.S), "ass_vac_lhs_imp_seq")
          Cover((io.a.S ### io.b.S) implies (io.en.S ### x.S), "cov_seq_imp_seq")
          Assert((io.a.S ### io.b.S) implies (io.en.S ### x.S), "ass_seq_imp_seq")
          // 16. Guarded `when` covers matching CIRCT `ExpandWhens` (`(@(clk) g) and P`, IEEE §16.14.8(f)) &
          //     materialized Boolean occurrence operands (`[->m:n]` / `[=m:n]`, IEEE §16.9.2) (#7669931437)
          when(io.en):
            Cover(io.a.S |-> io.b.S, "when_cov_ov_imp")
            Cover(io.a.S implies io.b.S, "when_cov_implies")
            Cover(io.a.S |=> io.b.S, "when_cov_nonov_imp")
            when(io.a):
              Cover(io.b.S |-> x.S, "when_then_cov_imp")
            .otherwise:
              Cover(io.b.S |=> x.S, "when_else_cov_nonov")
          Cover((io.a.S & io.b.S).*->(1, 1), "cov_meet_goto")
          Cover((io.a.S | io.b.S).*=(1, 2), "cov_join_nonconsec")
          Cover((io.a.S intersect io.b.S).*->(2, 2), "cov_both_goto2")
          // 17. Sequence `and` with unbounded repeat + empty-capable peer (preserving endpoints in longer sequences),
          //     and multi-cycle variable-endpoint sequence `implies` first-match timing (#7670106356)
          Assert((io.a.S.*(1, None)) & (io.b.S.*(0, Some(1))), "seq_and_unb_opt_ass")
          Cover((io.a.S.*(1, None)) & (io.b.S.*(0, Some(1))), "seq_and_unb_opt_cov")
          Cover((io.b.S.*(0, Some(1))) & (io.a.S.*(1, None)), "seq_and_opt_unb_cov")
          Cover((io.a.S.*(1, None)) & (io.b.S.*(0)), "seq_and_unb_rep0_cov")
          Cover(((io.a.S) & (io.b.S.*(0, Some(2)))) ### x.S, "seq_and_opt2_in_cat")
          Cover((io.a.S.##(1, Some(2))(io.b.S)) implies x.S, "cov_ranged_seq_imp_x")
          Cover((io.a.S.##(1, Some(2))(io.b.S)) implies x.S, io.en, "cov_dis_ranged_seq_imp_x")
          Cover((io.a.S.*(1, Some(2))) implies x.S, io.en, "cov_dis_rep12_imp_x")
          Assert((io.a.S.##(1, Some(2))(io.b.S)) implies x.S, io.en, "ass_dis_ranged_seq_imp_x")

      val ts = withContext:
        val mod     = buildModule(Exhaustive4TickDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        assert(!printIr(mod.getOperation).contains("firrtl.int.ltl."))
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, topName)

      val sim    = new BitSimEvaluator(ts)
      val outIdx = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val inMap  = ts.inputs.zipWithIndex.toMap
      val iA     = inMap("a[0]")
      val iB     = inMap("b[0]")
      val iE     = inMap("en[0]")
      val iD0    = inMap("data[0]")

      // Reference IEEE 1800-2017 predicates over 4-tick trace (a, b, e, x) for ticks 0..3
      def bit(mask: Int, t: Int): Boolean = ((mask >> t) & 1) != 0

      val diffCounts = scala.collection.mutable.HashMap.empty[String, Int].withDefaultValue(0)
      val checks     = Vector(
        "out_cov_seq_and",
        "out_imp_seq_and",
        "out_nested_imp",
        "out_prop_or_ant",
        "out_prop_and_or",
        "out_cov_rep0_cat0",
        "out_cov_ranged_once",
        "out_cov_imp_all",
        "out_early_fail_dis",
        "out_early_cov_hit",
        "out_weak_until_term",
        "out_when_assert_1cyc",
        "out_when_cover_1cyc",
        "out_cov_rep01_fuse_d1",
        "out_cov_nc2_no_reissue",
        "out_dis_future_const0",
        "out_dis_future_const1",
        "out_cov_nested_rep_ctx",
        "out_imp_nested_rep_ctx",
        "out_imp_always_retire",
        "out_when_cov_ev_retire",
        "out_imp_d2_rep0",
        "out_cov_d2_rep0",
        "out_cov_d2_rep0_x2",
        "out_cov_empty_fuse_empty",
        "out_when_cov_goto12_once",
        "out_cov_ieee_nv_or",
        "out_cov_ieee_nv_not",
        "out_nonov_nullable_ante",
        "out_always_delay12",
        "out_cov_ev_delay12",
        "out_imp_to_rep01_d1",
        "out_rep01_d1_imp_x",
        "out_cov_rep0_d1",
        "out_cov_implies_ab",
        "out_cov_implies_nested",
        "out_cov_iff_nested",
        "out_isect_bool_until",
        "out_isect_bool_always",
        "out_isect_bool_goto_imp",
        "out_cov_isect_bool_goto",
        "out_cov_th_unb_once",
        "out_cov_nc1_rep1_once",
        "out_cov_unb_del_once",
        "out_dead_fuse_or_en",
        "out_cov_iff_true_rhs",
        "out_cov_iff_true_lhs",
        "out_cov_iff_not_vac_rhs",
        "out_cov_iff_not_vac_lhs",
        "out_ov_nullable_r01_assert",
        "out_ov_nullable_r01_cover",
        "out_ov_nullable_r02_assert",
        "out_cov_vac_lhs_implies",
        "out_cov_seq_imp_vac_rhs",
        "out_ass_seq_imp_vac_rhs",
        "out_cov_vac_lhs_imp_seq",
        "out_ass_vac_lhs_imp_seq",
        "out_cov_seq_imp_seq",
        "out_ass_seq_imp_seq",
        "out_when_cov_ov_imp",
        "out_when_cov_implies",
        "out_when_cov_nonov_imp",
        "out_when_then_cov_imp",
        "out_when_else_cov_nonov",
        "out_cov_meet_goto",
        "out_cov_join_nonconsec",
        "out_cov_both_goto2",
        "out_seq_and_unb_opt_ass",
        "out_seq_and_unb_opt_cov",
        "out_seq_and_opt_unb_cov",
        "out_seq_and_unb_rep0_cov",
        "out_seq_and_opt2_in_cat",
        "out_cov_ranged_seq_imp_x",
        "out_cov_dis_ranged_seq_imp_x",
        "out_cov_dis_rep12_imp_x",
        "out_ass_dis_ranged_seq_imp_x"
      )

      // 65,536 traces = 1,024 batches x 64 simultaneous lanes!
      val inArr = new Array[Long](ts.inputs.size)
      for batch <- 0 until 1024 do
        val baseId = batch * 64
        var states = new Array[Long](ts.states.size) // power-on 0 (no reset pulse needed, also verifies clean init!)
        val got    = Array.fill(checks.size)(new Array[Long](4))
        for t <- 0 until 4 do
          java.util.Arrays.fill(inArr, 0L)
          var aL         = 0L; var bL = 0L; var eL = 0L; var xL = 0L
          var lane       = 0
          while lane < 64 do
            val id = baseId + lane
            if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
            if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
            if ((id >> (8 + t)) & 1) != 0 then eL |= (1L << lane)
            if ((id >> (12 + t)) & 1) != 0 then xL |= (1L << lane)
            lane += 1
          inArr(iA) = aL
          inArr(iB) = bL
          inArr(iE) = eL
          inArr(iD0) = xL
          val (ns, outs) = sim.step64(inArr, states)
          states = ns
          var ci         = 0
          while ci < checks.size do
            got(ci)(t) = outs(outIdx(checks(ci)))
            ci += 1

        // Compare every lane against exact IEEE 1800 reference across all 4 ticks!
        var lane = 0
        while lane < 64 do
          val id        = baseId + lane
          val aM        = id & 0xf
          val bM        = (id >> 4) & 0xf
          val eM        = (id >> 8) & 0xf
          val xM        = (id >> 12) & 0xf
          def a(t: Int) = bit(aM, t)
          def b(t: Int) = bit(bM, t)
          def e(t: Int) = bit(eM, t)
          def x(t: Int) = bit(xM, t)

          // Compute exact expected 4-bit output vector per check
          val exp     = Array.ofDim[Int](checks.size)
          // 0: cover(a and (b ##1 e)): attempt t0 hits at t0+1 iff a(t0) & b(t0) & e(t0+1)
          for t <- 1 until 4 do if a(t - 1) && b(t - 1) && e(t) then exp(0) |= (1 << t)
          // 1: (a and (b ##1 e)) |-> x: fails at t iff a(t-1) & b(t-1) & e(t) & !x(t)
          for t <- 1 until 4 do if a(t - 1) && b(t - 1) && e(t) && !x(t) then exp(1) |= (1 << t)
          // 2: e |-> ((a ##1 b) |-> x): fails at t iff e(t-1) & a(t-1) & b(t) & !x(t)
          for t <- 1 until 4 do if e(t - 1) && a(t - 1) && b(t) && !x(t) then exp(2) |= (1 << t)
          // 3: ((a ##1 b) |-> e) or x: attempt t0 fails at t0+1 iff !x(t0) & a(t0) & b(t0+1) & !e(t0+1)
          for t <- 1 until 4 do if !x(t - 1) && a(t - 1) && b(t) && !e(t) then exp(3) |= (1 << t)
          // 4: ((a |-> b) and (e |-> (a ##1 b))) or x:
          //    attempt t0 early-fails at t0 iff !x(t0) & ((a(t0) & !b(t0)) | (e(t0) & !a(t0)))
          //    attempt t0 fails at t0+1 iff !x(t0) & !(a(t0) & !b(t0)) & e(t0) & a(t0) & !b(t0+1)
          for t <- 0 until 4 do
            if !x(t) && ((a(t) && !b(t)) || (e(t) && !a(t))) then exp(4) |= (1 << t)
            if t >= 1 && !x(t - 1) && !(a(t - 1) && !b(t - 1)) && e(t - 1) && a(t - 1) && !b(t) then exp(4) |= (1 << t)
          // 5: cover(a[*0:1] ##0 b): hits at t iff a(t) & b(t) (empty ##0 b is impossible!)
          for t <- 0 until 4 do if a(t) && b(t) then exp(5) |= (1 << t)
          // 6: cover(a ##[1:2] b) (once per attempt!):
          //    t0 hits at t0+1 iff a(t0) & b(t0+1); else hits at t0+2 iff a(t0) & !b(t0+1) & b(t0+2)
          for t <- 0 until 4 do
            val h1 = t >= 1 && a(t - 1) && b(t)
            val h2 = t >= 2 && a(t - 2) && !b(t - 1) && b(t)
            if h1 || h2 then exp(6) |= (1 << t)
          // 7: cover((a ##[1:2] b) |-> e) (non-vacuous AND all endpoints pass!):
          //    attempt t0 passes non-vacuously at t0+2 iff a(t0) & (b(t0+1) | b(t0+2)) & (!b(t0+1) | e(t0+1)) & (!b(t0+2) | e(t0+2))
          for t <- 2 until 4 do
            val t0 = t - 2
            val ok = a(t0) && (b(t0 + 1) || b(t0 + 2)) && (!b(t0 + 1) || e(t0 + 1)) && (!b(t0 + 2) || e(t0 + 2))
            if ok then exp(7) |= (1 << t)
          // 8: disable iff (!b) e |-> (a ##1 b):
          //    t0 disabled at t0 if !b(t0); if b(t0) & e(t0) & !a(t0) -> EARLY FAIL at t0!
          //    if b(t0) & e(t0) & a(t0) -> at t0+1 if !b(t0+1) then disabled (not fail!), if b(t0+1) then passes!
          for t <- 0 until 4 do if b(t) && e(t) && !a(t) then exp(8) |= (1 << t)
          // 9: cover(e |-> (a ##[1:2] b)) (early short-branch hit, once per attempt!):
          for t <- 0 until 4 do
            val h1 = t >= 1 && e(t - 1) && a(t - 1) && b(t)
            val h2 = t >= 2 && e(t - 2) && a(t - 2) && !b(t - 1) && b(t)
            if h1 || h2 then exp(9) |= (1 << t)
          // 10: e |-> (a until b) (single-failure termination!):
          var uPend   = false
          for t <- 0 until 4 do
            val armed = uPend || e(t)
            if armed && !b(t) && !a(t) then exp(10) |= (1 << t)
            uPend = armed && !b(t) && a(t)
          // 11: when(e) { Assert(a |=> b) }: attempt t0 fails at t0+1 iff e(t0) & a(t0) & !b(t0+1)
          for t <- 1 until 4 do if e(t - 1) && a(t - 1) && !b(t) then exp(11) |= (1 << t)
          // 12: when(e) { Cover(a ##1 b) }: attempt t0 hits at t0+1 iff e(t0) & a(t0) & b(t0+1)
          for t <- 1 until 4 do if e(t - 1) && a(t - 1) && b(t) then exp(12) |= (1 << t)
          // 13: cover(a[*0:1] ##1 b): IEEE §16.9.2.1 `b or (a ##1 b)` (`2000 -> 1000`, preserves empty branch!)
          for t <- 0 until 4 do
            if b(t) then exp(13) |= (1 << t)
            else if t >= 1 && a(t - 1) && b(t) then exp(13) |= (1 << t)
          // 14: cover(a[=2]): first match on 2nd `a`, NEVER reissued on trailing `!a` ticks (`0440 -> 0010`)
          for t <- 1 until 4 do if a(t) && (0 until t).exists(a) then exp(14) |= (1 << t)
          // 15: disable iff (!e) a |=> 1'b0: NEVER fails at t0; fails at t iff e(t-1) & a(t-1) & e(t) (`c0 -> 00`, `c8 -> 01`)
          for t <- 1 until 4 do if e(t - 1) && a(t - 1) && e(t) then exp(15) |= (1 << t)
          // 16: cover (disable iff (!e) a ##1 1'b1): NEVER hits at t0; hits at t iff e(t-1) & a(t-1) & e(t)
          for t <- 1 until 4 do if e(t - 1) && a(t - 1) && e(t) then exp(16) |= (1 << t)
          // 17: cover((a[*0:1] ##1 b)[*2]) inside clocked repeat (`inClockCtx = true` -> `(b or (a ##1 b))[*2]`):
          //     for each start `t0`, first match of `s[*2]` (1-cycle `b` or 2-cycle `a ##1 b` repeated twice):
          def rep1Ends(s0: Int): Set[Int] =
            val res = scala.collection.mutable.HashSet.empty[Int]
            if s0 < 4 && b(s0) then res += s0
            if s0 + 1 < 4 && a(s0) && b(s0 + 1) then res += (s0 + 1)
            res.toSet
          def rep2Ends(s0: Int): Set[Int] =
            for m <- rep1Ends(s0); e2 <- rep1Ends(m + 1) yield e2
          for t0 <- 0 until 4 do
            val ends = rep2Ends(t0)
            if ends.nonEmpty then exp(17) |= (1 << ends.min)
          // 18: Assert(e |-> (a[*0:1] ##1 b)[*2]) (early fail when no valid continuation exists within 4 ticks!):
          //     attempt t0 fails at earliest tick `t in t0..3` where `e(t0)` holds and NO 4-tick extension can satisfy `s[*2]`!
          for t0 <- 0 until 4 if e(t0) do
            // Can attempt t0 possibly succeed at tick `k` given observations `t0 .. k` (future ticks > k unconstrained)?
            def maySuccAt(k: Int): Boolean =
              def aM(i: Int) = if i <= k then a(i) else true
              def bM(i: Int) = if i <= k then b(i) else true
              val m1         =
                (if bM(t0) then Set(t0) else Set.empty) ++ (if aM(t0) && bM(t0 + 1) then Set(t0 + 1) else Set.empty)
              m1.exists(m => bM(m + 1) || (aM(m + 1) && bM(m + 2)))
            var failed = false
            for k <- t0 until 4 if !failed do
              if !maySuccAt(k) then
                exp(18) |= (1 << k)
                failed = true
          // 19: Assert(e |-> always(a)): retires on first failure (`8000 -> 1000`, matches `e |-> (a until false)`!)
          var alwAct  = false
          for t <- 0 until 4 do
            val eff = alwAct || e(t)
            if eff && !a(t) then exp(19) |= (1 << t)
            alwAct = eff && a(t)
          // 20: when(e) Cover(eventually(a)): retires on first hit (`8044 -> 0010`!)
          var evAct   = false
          for t <- 0 until 4 do
            val eff = evAct || e(t)
            val hit = eff && a(t)
            if hit then exp(20) |= (1 << t)
            evAct = eff && !hit
          // 21: Assert(e |-> (a ##2 b[*0])): ends at +1 (`a ##1 1'b1`), so fails at t iff e(t) & !a(t) (`c000 -> 0000`)!
          for t <- 0 until 4 do if e(t) && !a(t) then exp(21) |= (1 << t)
          // 22: Cover(a ##2 b[*0]): hits at t iff a(t-1) (`4000 -> 0100`)!
          for t <- 1 until 4 do if a(t - 1) then exp(22) |= (1 << t)
          // 23: Cover((a ##2 b[*0])[*2]): hits at t iff t >= 3 && a(t-3) && a(t-1) (`4040 -> 0001`)!
          for t <- 3 until 4 do if a(t - 3) && a(t - 1) then exp(23) |= (1 << t)
          // 24: Cover(((a[*0:1] ##0 b[*0:1]) ##1 x)[*2]): `empty ##0 empty = ∅`, so ONLY `(a & b ##1 x)[*2]` (`0011 -> 0000`)!
          for t <- 3 until 4 do
            if a(t - 3) && b(t - 3) && x(t - 2) && a(t - 1) && b(t - 1) && x(t) then exp(24) |= (1 << t)
          // 25: when(e) Cover(a[->1:2]): first match is `a[->1]`, hits at most once per start (`c400 -> 1000`)!
          var g12Act  = false
          for t <- 0 until 4 do
            val eff = g12Act || e(t)
            val hit = eff && a(t)
            if hit then exp(25) |= (1 << t)
            g12Act = eff && !hit
          // 26: Cover((a |-> b) or (e |-> x)): IEEE §16.14.8(e) `(!a || b || !e || x) && (a || e)`!
          for t <- 0 until 4 do if (!a(t) || b(t) || !e(t) || x(t)) && (a(t) || e(t)) then exp(26) |= (1 << t)
          // 27: Cover(!(a |-> !(b |-> x))): IEEE §16.14.8(d,h) `a && b && x`!
          for t <- 0 until 4 do if a(t) && b(t) && x(t) then exp(27) |= (1 << t)
          // 28: Assert(a[*0:1] |=> b): IEEE §16.12.7 `b and (a |=> b)` (`0000 -> 1111`, NOT `0000`!)
          for t0 <- 0 until 4 do
            if !b(t0) then exp(28) |= (1 << t0)
            else if a(t0) && t0 + 1 < 4 && !b(t0 + 1) then exp(28) |= (1 << (t0 + 1))
          // 29: Assert(always(a ##[1:2] b)): attempt `s` fails at earliest failing `P@u` (`u >= s`, `0404 -> 1010`!)
          for s <- 0 until 4 do
            var minFail = 99
            for u <- s until 4 do
              if !a(u) then minFail = math.min(minFail, u)
              else if u + 2 < 4 && !b(u + 1) && !b(u + 2) then minFail = math.min(minFail, u + 2)
            if minFail < 4 then exp(29) |= (1 << minFail)
          // 30: Cover(eventually(a ##[1:2] b)): attempt `s` succeeds at earliest matching `goal@u` (`u >= s`, `0422 -> 0010`!)
          for s <- 0 until 4 do
            var minHit = 99
            for u <- s until 4 if a(u) do
              if u + 1 < 4 && b(u + 1) then minHit = math.min(minHit, u + 1)
              else if u + 2 < 4 && !b(u + 1) && b(u + 2) then minHit = math.min(minHit, u + 2)
            if minHit < 4 then exp(30) |= (1 << minHit)
          // 31: Assert(e |-> (a[*0:1] ##1 b)): `e |-> (b or (a ##1 b))` (`a000 -> 0000`!)
          for t0 <- 0 until 4 if e(t0) do
            if !b(t0) then
              if !a(t0) then exp(31) |= (1 << t0)
              else if t0 + 1 < 4 && !b(t0 + 1) then exp(31) |= (1 << (t0 + 1))
          // 32: Assert((a[*0:1] ##1 b) |-> x): `(b or (a ##1 b)) |-> x` (`2000 -> 1000`!)
          for t0 <- 0 until 4 do
            if b(t0) && !x(t0) then exp(32) |= (1 << t0)
            else if a(t0) && t0 + 1 < 4 && b(t0 + 1) && !x(t0 + 1) then exp(32) |= (1 << (t0 + 1))
          // 33: Cover(a[*0] ##1 b): matches `b` (`2000 -> 1000`!)
          for t <- 0 until 4 do if b(t) then exp(33) |= (1 << t)
          // 34: Cover(a implies b): IEEE §16.14.8(z) `a && b` (`0000 -> 0000`!)
          for t <- 0 until 4 do if a(t) && b(t) then exp(34) |= (1 << t)
          // 35: Cover(a implies (b |-> x)): IEEE §16.14.8(a,z) `a && b && x`!
          for t <- 0 until 4 do if a(t) && b(t) && x(t) then exp(35) |= (1 << t)
          // 36: Cover((a |-> b) iff (e |-> x)): IEEE §16.14.8(a,aa) `(a || e) && ((!a || b) == (!e || x))`!
          for t <- 0 until 4 do if (a(t) || e(t)) && ((!a(t) || b(t)) == (!e(t) || x(t))) then exp(36) |= (1 << t)
          // 37: Assert(e |-> ((a intersect b) until x)): `c100 -> 1000`
          var u37Pend = false
          for t <- 0 until 4 do
            val armed = u37Pend || e(t)
            if armed && !x(t) && !(a(t) && b(t)) then exp(37) |= (1 << t)
            u37Pend = armed && !x(t) && (a(t) && b(t))
          // 38: Assert((a intersect b) |-> always(e)): `4000 -> 0000`
          var a38Act  = false
          for t <- 0 until 4 do
            val eff = a38Act || (a(t) && b(t))
            if eff && !e(t) then exp(38) |= (1 << t)
            a38Act = eff && e(t)
          // 39: Assert(((a intersect b) ##1 x[->1]) |-> e): `4100 -> 0000`
          for s <- 0 until 4 if a(s) && b(s) do
            var done = false
            for u <- (s + 1) until 4 if !done do
              if x(u) then
                done = true
                if !e(u) then exp(39) |= (1 << u)
          // 40: Cover((a intersect b) ##1 x[->1]): `4100 -> 0000`
          for s <- 0 until 4 if a(s) && b(s) do
            var done = false
            for u <- (s + 1) until 4 if !done do
              if x(u) then
                done = true
                exp(40) |= (1 << u)
          // 41: Cover(e throughout (a ##+ b)) (once per attempt!): `0caa -> 0010`
          for s <- 0 until 4 if e(s) && a(s) do
            var done = false
            for u <- (s + 1) until 4 if !done do
              if !e(u) then done = true
              else if b(u) then
                done = true
                exp(41) |= (1 << u)
          // 42: Cover((a[=1])[*1]): first match is `a[->1]`, once per attempt (`0040 -> 0010`)
          for s <- 0 until 4 do
            var done = false
            for u <- s until 4 if !done do
              if a(u) then
                done = true
                exp(42) |= (1 << u)
          // 43: Cover(a ##+ b) (once per attempt!): `0422 -> 0010`
          for s <- 0 until 4 if a(s) do
            var done = false
            for u <- (s + 1) until 4 if !done do
              if b(u) then
                done = true
                exp(43) |= (1 << u)
          // 44: Assert(((a[*0] ##0 b) or e)): dead branch `(a[*0] ##0 b)` == `∅`, whole sequence == `e`!
          for t <- 0 until 4 do if !e(t) then exp(44) |= (1 << t)
          // 45..48: Cover((a |-> b) iff 1), Cover(1 iff (a |-> b)), Cover(!(a |-> b) iff 0), Cover(0 iff !(a |-> b)): `!a || b` (`0000 -> 1111`!)
          for t <- 0 until 4 do
            if !a(t) || b(t) then
              exp(45) |= (1 << t)
              exp(46) |= (1 << t)
              exp(47) |= (1 << t)
              exp(48) |= (1 << t)
          // 49..50: Assert/Cover(a[*0:1] |-> b): IEEE §16.12.22(b) nonempty branch `a |-> b`!
          for t <- 0 until 4 do
            if a(t) && !b(t) then exp(49) |= (1 << t)
            if a(t) && b(t) then exp(50) |= (1 << t)
          // 51: Assert(a[*0:2] |-> b): IEEE §16.12.22(b) nonempty branches `a[*1:2] |-> b`!
          for s <- 0 until 4 do
            if a(s) && !b(s) then exp(51) |= (1 << s)
            else if a(s) && b(s) && s + 1 < 4 && a(s + 1) && !b(s + 1) then exp(51) |= (1 << (s + 1))
          // 52: Cover((a |-> b) implies x): `T1 = !a || b`, `NV1 = a`, `T2 = x`, `NV2 = 1` -> `T && NV = a && b && x`!
          for t <- 0 until 4 do if a(t) && b(t) && x(t) then exp(52) |= (1 << t)
          // 53..54: Cover/Assert((a ### b) implies (e |-> x)): `T1 = a(s) && b(s+1)`, `T2 = !e(s) || x(s)`, `NV2 = e(s)`
          for s <- 0 until 3 do
            if a(s) && b(s + 1) && e(s) && x(s) then exp(53) |= (1 << (s + 1))
            if a(s) && b(s + 1) && e(s) && !x(s) then exp(54) |= (1 << (s + 1))
          // 55..56: Cover/Assert((a |-> b) implies (e ### x)): `4444 -> 0000` for Cover
          for s <- 0 until 4 do
            if s + 1 < 4 && a(s) && b(s) && e(s) && x(s + 1) then exp(55) |= (1 << (s + 1))
            if !a(s) || b(s) then
              if !e(s) then exp(56) |= (1 << s)
              else if s + 1 < 4 && !x(s + 1) then exp(56) |= (1 << (s + 1))
          // 57..58: Cover/Assert((a ### b) implies (e ### x)): `8888 -> 0000` for Cover
          for s <- 0 until 3 do
            if a(s) && e(s) && b(s + 1) && x(s + 1) then exp(57) |= (1 << (s + 1))
            if a(s) && b(s + 1) && !(e(s) && x(s + 1)) then exp(58) |= (1 << (s + 1))
          // 59..60: when(e) { Cover(a |-> b) } and when(e) { Cover(a implies b) }: `e && (!a || b)` (`1111` on `e=1,a=b=0`!)
          for t <- 0 until 4 do
            if e(t) && (!a(t) || b(t)) then
              exp(59) |= (1 << t)
              exp(60) |= (1 << t)
          // 61: when(e) { Cover(a |=> b) }: `(@(clk) e) and (a |=> b)`
          for s <- 0 until 4 do
            if e(s) then
              if !a(s) then exp(61) |= (1 << s)
              else if s + 1 < 4 && b(s + 1) then exp(61) |= (1 << (s + 1))
          // 62..63: nested when(e) { when(a) { Cover(b |-> x) } .otherwise { Cover(b |=> x) } }
          for s <- 0 until 4 do
            if e(s) && a(s) && (!b(s) || x(s)) then exp(62) |= (1 << s)
            if e(s) && !a(s) then
              if !b(s) then exp(63) |= (1 << s)
              else if s + 1 < 4 && x(s + 1) then exp(63) |= (1 << (s + 1))
          // 64..66: Boolean occurrence operands `(a & b)[->1]`, `(a | b)[=1:2]` (first match `[->1]`), `(a intersect b)[->2]`
          for t <- 0 until 4 do
            if a(t) && b(t) then exp(64) |= (1 << t)
            if a(t) || b(t) then exp(65) |= (1 << t)
            if a(t) && b(t) && (0 until t).exists(s => a(s) && b(s)) then exp(66) |= (1 << t)
          // 67..70: Sequence `and` with unbounded repeat & empty-capable peer (`a[*1:$] & b[*0:1]`, `b[*0:1] & a[*1:$]`, `a[*1:$] & b[*0]`): `4444 -> 0000 / 1111`
          for t <- 0 until 4 do
            if !a(t) then exp(67) |= (1 << t)
            if a(t) then
              exp(68) |= (1 << t)
              exp(69) |= (1 << t)
              exp(70) |= (1 << t)
          // 71: Cover(((a & b[*0:2]) ##1 x)) — preserves both `e = s` (via empty/1-tick `b`) and `e = s + 1` (via 2-tick `b[*2]`)!
          for s <- 0 until 4 do
            if a(s) then
              if s + 1 < 4 && x(s + 1) then exp(71) |= (1 << (s + 1))
              else if s + 2 < 4 && b(s) && b(s + 1) && x(s + 2) then exp(71) |= (1 << (s + 2))
          // 72..75: Multi-cycle variable-endpoint sequence `implies` immediate first-match timing (`5200 -> 0100`, `da00 -> 0100`, `d000 -> 1000`)
          for s <- 0 until 4 do
            if a(s) && x(s) then
              if s + 1 < 4 && b(s + 1) then exp(72) |= (1 << (s + 1))
              else if s + 2 < 4 && b(s + 2) then exp(72) |= (1 << (s + 2))
            if e(s) && a(s) && x(s) then
              exp(74) |= (1 << s)
              if s + 1 < 4 && e(s + 1) && b(s + 1) then exp(73) |= (1 << (s + 1))
              else if s + 2 < 4 && e(s + 1) && !b(s + 1) && e(s + 2) && b(s + 2) then exp(73) |= (1 << (s + 2))
            if e(s) && a(s) && !x(s) then
              if s + 1 < 4 && e(s + 1) && b(s + 1) then exp(75) |= (1 << (s + 1))
              else if s + 2 < 4 && e(s + 1) && !b(s + 1) && e(s + 2) && b(s + 2) then exp(75) |= (1 << (s + 2))

          var ci = 0
          while ci < checks.size do
            var actual = 0
            if ((got(ci)(0) >>> lane) & 1L) != 0L then actual |= 1
            if ((got(ci)(1) >>> lane) & 1L) != 0L then actual |= 2
            if ((got(ci)(2) >>> lane) & 1L) != 0L then actual |= 4
            if ((got(ci)(3) >>> lane) & 1L) != 0L then actual |= 8
            if actual != exp(ci) then diffCounts(checks(ci)) += 1
            ci += 1
          lane += 1

      assert(diffCounts.isEmpty)

    test("14. Regression (#4902578117/#4902578124): exact-mode liveness rejection & per-age bounded watchdog"):
      @generator
      object LivenessDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Assert(io.en.S |-> eventually(io.a.S), "ev_bool")
          Assert(io.en.S |-> eventually(io.a.S ### io.b.S), "ev_seq")
          Assert(io.en.S |-> (io.a.S.*->(2, 2)), "occ_goto2")

      // 14a. Exact mode (default `boundedLivenessCycles = None`) MUST reject unbounded liveness with IR unchanged!
      withContext:
        val mod   = buildModule(LivenessDut, FameTestParam(8))
        val preIr = printIr(mod.getOperation)
        val threw =
          try
            new LtlSynthesisPass().runStandalone(mod.getOperation)
            false
          catch case ex: Throwable => ex.getMessage != null && ex.getMessage.contains("unbounded liveness")
        assert(threw)
        assert(printIr(mod.getOperation) == preIr)

      // 14b. Opt-in `boundedLivenessCycles = Some(3)`: verify ALL 3 watchdog reproducers in #4902578124!
      val ts = withContext:
        val mod     = buildModule(LivenessDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass(boundedLivenessCycles = Some(3)).runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, topName)

      // Case 1: `e |-> s_eventually a` with e=11000, a=00000 -> MUST emit `00011` (both attempts expire!)
      val r1 = simTrace(
        ts,
        Seq(
          Map("en" -> true, "a"  -> false, "b" -> false),
          Map("en" -> true, "a"  -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false)
        )
      )("out_ev_bool")
      assert(r1 == Vector(false, false, false, true, true))

      // Case 2: `e |-> s_eventually (a ##1 b)` with a=10000, e=01000, b=01000 -> pre-trigger `a@0` MUST NOT cancel `e@1`!
      val r2 = simTrace(
        ts,
        Seq(
          Map("en" -> false, "a" -> true, "b"  -> false), // t0: pre-trigger `a`
          Map("en" -> true, "a"  -> false, "b" -> true),  // t1: `e` triggers + `b` high (from pre-trigger `a`!)
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false)  // t4: age 3 expires -> MUST fail!
        )
      )("out_ev_seq")
      assert(r2 == Vector(false, false, false, false, true))

      // Case 3: `e |-> a[->2]` with e=a=11000 -> t0 discharged at t1, t1 only saw 1 `a` -> MUST expire at t4!
      val r3 = simTrace(
        ts,
        Seq(
          Map("en" -> true, "a"  -> true, "b"  -> false), // t0: req0 + 1st a
          Map("en" -> true, "a"  -> true, "b"  -> false), // t1: req1 + 2nd a (discharges req0; req1 only has 1 a!)
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false),
          Map("en" -> false, "a" -> false, "b" -> false)  // t4: req1 expires at age 3!
        )
      )("out_occ_goto2")
      assert(r3 == Vector(false, false, false, false, true))

    test(
      "15. Regression (#4902578133/#4902578137/#4902578142/#4902578155/#4902578159/#4902578198): clocks, edges, disables, consts & region instances"
    ):
      // 15a. Literal false enable eliminated (#4902578133) + NO implicit heuristic `reset` disable (#4902578137)
      @generator
      object DisAndLitOffDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Assert(io.a.S, false.B, "lit_off")
          Assert(io.a.S, "uncond_a")

      withContext:
        val mod     = buildModule(DisAndLitOffDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.ltlMonitors.size == 1 && om.ltlMonitors.head.label == "uncond_a")
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val evIdx   = FirrtlIrUtils.readInstancePorts(monInst).find(_.name.contains("uncond_a")).get.index
        val pOut    = FirrtlIrUtils.appendPortToModule(
          topMod,
          "out_uncond",
          1.getUInt,
          org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
          FirrtlIrUtils.unknownLoc
        )
        FirrtlIrUtils.emitConnect(topBody, pOut, monInst.getResult(evIdx.toLong), FirrtlIrUtils.unknownLoc)
        val ts      = lowerToTs(mod, topName)
        // Even with `reset = true` and `a = false`, plain `Assert(a.S)` MUST fire `fail = true`!
        val out     = simTrace(ts, Seq(Map("reset" -> true, "a" -> false), Map("reset" -> true, "a" -> true)))("out_uncond")
        assert(out == Vector(true, false))

      // 15b. Single module with two independent clocks sharing signal `a` (#4902578142) + negedge (#4902578155)
      @generator
      object DualClkSameModDut extends Generator[FameTestParam, VerifLayers, MultiClkIO, MultiClkProbe]:
        def architecture(p: FameTestParam) =
          val io = summon[Interface[MultiClkIO]]
          io.outData := io.inData
          val sigA = io.inData === 1.U(p.width)
          val sigB = io.inData === 2.U(p.width)
          Assert(posedge(io.clkFast)(sigA.S), "fast_a")
          Assert(posedge(io.clkSlow)(sigA.S), "slow_a")
          Assert(posedge(io.clkSlow)(sigB.S), "slow_b")
          Assert(negedge(io.clkFast)(sigA.S ### sigB.S), "neg_ab")

      withContext:
        val mod         = buildModule(DualClkSameModDut, FameTestParam(8))
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val ir          = printIr(mod.getOperation)
        assert(ir.contains("firrtl.module @FameLtlMonitor_clkFast("))
        assert(ir.contains("firrtl.module @FameLtlMonitor_clkSlow("))
        assert(ir.contains("firrtl.module @FameLtlMonitor_clkFast_negedge("))
        val om          = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        assert(om.ltlMonitors.size == 4)
        assert(om.ltlMonitors.find(_.label == "fast_a").get.clockDomain == "clkFast")
        assert(om.ltlMonitors.find(_.label == "slow_a").get.clockDomain == "clkSlow")
        assert(om.ltlMonitors.find(_.label == "slow_b").get.clockDomain == "clkSlow")
        assert(om.ltlMonitors.find(_.label == "neg_ab").get.clockDomain == "clkFast")
        // Verify negedge monitor uses negedge on ALL its registers (no posedge/negedge mismatch!)
        val negModBlock = ir.split("firrtl.module @FameLtlMonitor_clkFast_negedge").last.split("firrtl.module @").head
        assert(
          negModBlock.contains("clockEdge = 1") || negModBlock.contains("negedge") || !negModBlock.contains(
            "clockEdge = 0"
          )
        )

      // 15c. Constant-only assertion inside 2 Child instances on `clkSlow` (#4902578159) + region child instances (#4902578198)
      val constAndRegionMlir =
        """module {
          |  firrtl.circuit "RegionConstTop" {
          |    firrtl.layer @Verif bind {}
          |    firrtl.module @ConstChild(in %c: !firrtl.clock) attributes {convention = #firrtl<convention scalarized>} {
          |      %zero = firrtl.constant 0 : !firrtl.uint<1>
          |      %atom = "firrtl.int.ltl.clocked_atom"(%zero, %c) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %atom {label = "const_boom"} : !firrtl.uint<1>
          |    }
          |    firrtl.module @LeafChild(in %c: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |      %atom = "firrtl.int.ltl.clocked_atom"(%a, %c) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %atom {label = "leaf_a"} : !firrtl.uint<1>
          |    }
          |    firrtl.module @RegionConstTop(
          |      in %clkFast: !firrtl.clock,
          |      in %clkSlow: !firrtl.clock,
          |      in %cond: !firrtl.uint<1>,
          |      in %a: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c0_c = firrtl.instance c0 @ConstChild(in c: !firrtl.clock)
          |      firrtl.matchingconnect %c0_c, %clkSlow : !firrtl.clock
          |      %c1_c = firrtl.instance c1 @ConstChild(in c: !firrtl.clock)
          |      firrtl.matchingconnect %c1_c, %clkSlow : !firrtl.clock
          |      firrtl.layerblock @Verif {
          |        %lb_c, %lb_a = firrtl.instance lb_child @LeafChild(in c: !firrtl.clock, in a: !firrtl.uint<1>)
          |        firrtl.matchingconnect %lb_c, %clkFast : !firrtl.clock
          |        firrtl.matchingconnect %lb_a, %a : !firrtl.uint<1>
          |      }
          |      firrtl.when %cond : !firrtl.uint<1> {
          |        %wh_c, %wh_a = firrtl.instance wh_child @LeafChild(in c: !firrtl.clock, in a: !firrtl.uint<1>)
          |        firrtl.matchingconnect %wh_c, %clkFast : !firrtl.clock
          |        firrtl.matchingconnect %wh_a, %a : !firrtl.uint<1>
          |      }
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod       = summon[MlirModuleApi].moduleCreateParse(constAndRegionMlir)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val om        = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        val constMons = om.ltlMonitors.filter(_.label == "const_boom")
        assert(constMons.size == 2)
        assert(constMons.forall(_.clockDomain == "clkSlow"))
        assert(constMons.map(_.instancePath).toSet == Set("RegionConstTop.dut.c0", "RegionConstTop.dut.c1"))
        val leafMons  = om.ltlMonitors.filter(_.label == "leaf_a")
        assert(leafMons.size == 2)
        assert(leafMons.map(_.instancePath).toSet == Set("RegionConstTop.dut.lb_child", "RegionConstTop.dut.wh_child"))

    test("16. Regression (#4902578165/#4902578172/#4902578182/#4902578194): IR ownership, preflight & symbol safety"):
      // 16a. `firrtl.node` alias + shared `ltl.concat` with `verif.require` (#4902578165) + symbol collision (#4902578194)
      val aliasAndCollisionMlir =
        """module {
          |  firrtl.circuit "AliasTop" {
          |    firrtl.module @FameLtlMonitor_clock(in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {}
          |    firrtl.module @AliasTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |      %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %cat = firrtl.int.ltl.concat %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |      %nd = firrtl.node %cat : !firrtl.uint<1>
          |      firrtl.int.verif.assert %nd {label = "via_node"} : !firrtl.uint<1>
          |      firrtl.int.verif.require %cat {label = "keep_req"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(aliasAndCollisionMlir)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val ir  = printIr(mod.getOperation)
        // `verif.require` and its live `ltl.concat` MUST survive; new monitor gets unique `FameLtlMonitor_clock_0`!
        assert(ir.contains("firrtl.int.verif.require"))
        assert(ir.contains("firrtl.int.ltl.concat"))
        assert(ir.contains("firrtl.module @FameLtlMonitor_clock_0("))

      // 16b. Preflight rejections MUST leave IR 100% unchanged (#4902578152/#4902578155/#4902578165/#4902578172/#4902578182)
      val rejectCases = Seq(
        // i64 delay overflow (4294967297 narrows to 1 if unchecked!)
        (
          "delay_i64_overflow",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %d = "firrtl.int.ltl.clocked_delay"(%a, %clock) <{delay = 4294967297 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %d {label = "huge"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Multi-clock property
        (
          "multi_clock_prop",
          """module { firrtl.circuit "T" { firrtl.module @T(in %c0: !firrtl.clock, in %c1: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %x = "firrtl.int.ltl.clocked_atom"(%a, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %y = "firrtl.int.ltl.clocked_atom"(%b, %c1) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %x, %y : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %cat {label = "mc"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Both-edge clock (`edge = 2`)
        (
          "both_edge",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %x = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 2 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %x {label = "be"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Clockless module unclocked verif
        (
          "clockless",
          """module { firrtl.circuit "T" { firrtl.module @T(in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  firrtl.int.verif.assert %a {label = "nc"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Mixed unbounded concat consequent (`a ##[1:2] b[->1]`)
        (
          "mixed_unbounded_conseq",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %g = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %dg = "firrtl.int.ltl.clocked_delay"(%g, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %aa, %dg : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %cat {label = "mix"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Temporal RHS of weak until (`a until (b ##1 c)`)
        (
          "temporal_until_rhs",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %c: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %dc = "firrtl.int.ltl.clocked_delay"(%c, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %rhs = firrtl.int.ltl.concat %bb, %dc : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %u = "firrtl.int.ltl.clocked_until"(%a, %clock, %rhs) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %u {label = "tu"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Purely empty / degenerate overlapped antecedent (`a[*0] |-> b`, IEEE 1800 §16.12.22(b))
        (
          "degenerate_implication_ante",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %r = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %r, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "ea"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Gated / derived clock (`firrtl.int.clock_gate`)
        (
          "gated_clock",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %gc = firrtl.int.clock_gate %clock, %en
            |  %x = "firrtl.int.ltl.clocked_atom"(%a, %gc) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %x {label = "gc"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded `within` / non-throughout multi-sequence `intersect` (`a[->1] intersect b[->1]`)
        (
          "unbounded_intersect",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %ga = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %gb = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %is = firrtl.int.ltl.intersect %ga, %gb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %is {label = "ui"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // `a throughout b[->1]` as Assert consequent
        (
          "throughout_goto_assert",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %ra = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %gb = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %th = firrtl.int.ltl.intersect %ra, %gb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %th {label = "tga"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // `en |-> (a[+] ##1 b)` unbounded repetition concat consequent (#7666838094)
        (
          "unbounded_plus_concat_conseq",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ap = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %ap, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %cat : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "apb"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Guarded `always` over temporal property (`en |-> always(a |=> b)`, #7667531160)
        (
          "guarded_always_temporal",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %z = firrtl.constant 0 : !firrtl.uint<1>
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %inner = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %alw = "firrtl.int.ltl.clocked_until"(%inner, %clock, %z) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %alw : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "gat"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Guarded `Cover(eventually(a ##1 b))` over temporal sequence (#7667531160)
        (
          "guarded_ev_cover_temporal",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  firrtl.when %en : !firrtl.uint<1> {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %seq = firrtl.int.ltl.concat %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    %ev = "firrtl.int.ltl.clocked_eventually"(%seq, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.cover %ev {label = "gec"} : !firrtl.uint<1>
            |  }
            |} } }""".stripMargin
        ),
        // Degenerate `(a[*0] ##0 b[*0]) ##1 x` (IEEE §16.12.22 ABVNDG, #7667531160)
        (
          "degenerate_empty_fuse_empty",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %a0 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %b0 = "firrtl.int.ltl.clocked_repeat"(%b, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %f0 = firrtl.int.ltl.concat %a0, %b0 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %dx = "firrtl.int.ltl.clocked_delay"(%x, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %seq = firrtl.int.ltl.concat %f0, %dx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %seq {label = "deg"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded multi-endpoint antecedent `en |-> (a[=1:2] |=> b)` (#7667531160)
        (
          "unbounded_nonconsec_imp",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %nc = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %in = firrtl.int.ltl.implication %nc, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %in : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "nci"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded delay antecedent `en |-> ((a ##[1:$] b) |=> x)` (#7667531160)
        (
          "unbounded_delay_imp",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ub = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ant = firrtl.int.ltl.concat %aa, %ub : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %dx = "firrtl.int.ltl.clocked_delay"(%x, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %in = firrtl.int.ltl.implication %ant, %dx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %in : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "udi"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded property `LtlAnd`: `en |-> ((always a) and (always b))` (#7668238717)
        (
          "unbounded_prop_and_always",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %c0 = firrtl.constant 0 : !firrtl.uint<1>
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %alwA = "firrtl.int.ltl.clocked_until"(%a, %clock, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %alwB = "firrtl.int.ltl.clocked_until"(%b, %clock, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %both = firrtl.int.ltl.and %alwA, %alwB : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %both : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "upa"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded property `LtlAnd`: `en |-> ((a[->1] |-> b) and x)` (#7668238717)
        (
          "unbounded_prop_and_goto",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %g1 = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %xx = "firrtl.int.ltl.clocked_atom"(%x, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %in = firrtl.int.ltl.implication %g1, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %both = firrtl.int.ltl.and %in, %xx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %both : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "upg"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded `Cover(eventually(a ##[1:$] b))` (#7668238717)
        (
          "unbounded_cover_eventually",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ub = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %seq = firrtl.int.ltl.concat %aa, %ub : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %ev = "firrtl.int.ltl.clocked_eventually"(%seq, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %ev {label = "uce"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Nested sequence-as-property nullability: `en |-> a[*0:1]`, `not (a[*0:1])`, `en |-> a[*0]` (#7668238717)
        (
          "nested_nullable_imp_r01",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %r = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %r : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "nn1"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "nested_nullable_not_r01",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %r = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %nr = firrtl.int.ltl.not %r : (!firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %nr {label = "nn2"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "nested_nullable_imp_r0",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %r = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %r : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "nn3"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Invalid `fame.disable_iff_port` preflight validation: missing, 8-bit, and Clock port (#7668238717)
        (
          "disable_iff_missing",
          """module { firrtl.circuit "T" attributes {fame.disable_iff_port = "no_such_port"} { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %aa {label = "d1"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "disable_iff_wide",
          """module { firrtl.circuit "T" attributes {fame.disable_iff_port = "w8"} { firrtl.module @T(in %clock: !firrtl.clock, in %w8: !firrtl.uint<8>, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %aa {label = "d2"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "disable_iff_clock",
          """module { firrtl.circuit "T" attributes {fame.disable_iff_port = "clock"} { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %aa {label = "d3"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unbounded repeat over nullable sequence `(a[*0:1] or en)[+]` & nested consequent (#7668783851)
        (
          "unbounded_rep_nullable_or",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %r01 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %or = firrtl.int.ltl.or %r01, %e : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %plus = "firrtl.int.ltl.clocked_repeat"(%or, %clock) <{base = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %plus {label = "zerpfs"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "unbounded_rep_nullable_conseq",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %e = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %r01 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %xx = "firrtl.int.ltl.clocked_atom"(%x, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %or = firrtl.int.ltl.or %r01, %xx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %plus = "firrtl.int.ltl.clocked_repeat"(%or, %clock) <{base = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %e, %plus : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "zerpfs_c"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Disjoint-endpoint degenerate intersections: `1'b1 intersect (1'b1 ##1 1'b1)` and `(a or (a ##2 x)) intersect (b ##1 en)` (#7668783851)
        (
          "degenerate_isect_1_vs_2",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock) attributes {convention = #firrtl<convention scalarized>} {
            |  %c1 = firrtl.constant 1 : !firrtl.uint<1>
            |  %s1 = "firrtl.int.ltl.clocked_atom"(%c1, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %d1 = "firrtl.int.ltl.clocked_delay"(%s1, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %s1, %d1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %s2 = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %is = firrtl.int.ltl.intersect %s1, %s2 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %is {label = "dis1"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "degenerate_isect_parity_hole",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ee = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %xx = "firrtl.int.ltl.clocked_atom"(%x, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %dx2 = "firrtl.int.ltl.clocked_delay"(%xx, %clock) <{delay = 2 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %c02 = firrtl.int.ltl.concat %aa, %dx2 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %w02 = "firrtl.int.ltl.clocked_repeat"(%c02, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %lhs = firrtl.int.ltl.or %aa, %w02 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %de1 = "firrtl.int.ltl.clocked_delay"(%ee, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %c1 = firrtl.int.ltl.concat %bb, %de1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %rhs = "firrtl.int.ltl.clocked_repeat"(%c1, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %is = firrtl.int.ltl.intersect %lhs, %rhs : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %is {label = "dis2"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Multi-endpoint unbounded `Cover((a ##+ b)[*2])` and `Cover(a[->1] or b[->1])` (#7668783851)
        (
          "multi_endpoint_unbounded_cover_rep2",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ub = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %aa, %ub : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %r2 = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %r2 {label = "muc1"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "multi_endpoint_unbounded_cover_or",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %ga = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %gb = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %or = firrtl.int.ltl.or %ga, %gb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %or {label = "muc2"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Derived/gated top output clock & unclocked concurrent properties in 1-clock module (#7668971063)
        (
          "derived_output_clock",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, out %alias: !firrtl.clock) attributes {convention = #firrtl<convention scalarized>} {
            |  %gc = firrtl.int.clock_gate %clock, %en
            |  firrtl.connect %alias, %gc : !firrtl.clock
            |  %v = "firrtl.int.ltl.clocked_atom"(%a, %alias) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %v {label = "doc"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "unclocked_one_clock_mod",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %imp = firrtl.int.ltl.implication %a, %b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "unc"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Raw-MLIR sequence operators (`ltl.and` / `ltl.or` / `ltl.intersect`) inside `[->...]` / `[=...]` (#7669931437)
        (
          "raw_seq_and_goto",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ba = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ab = firrtl.int.ltl.and %aa, %ba : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %g = "firrtl.int.ltl.clocked_goto_repeat"(%ab, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %g {label = "rsg"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "raw_seq_or_nonconsec",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ba = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ab = firrtl.int.ltl.or %aa, %ba : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %nc = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%ab, %clock) <{base = 1 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %nc {label = "rsn"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Nullable prefix multi-endpoint antecedent/cover with unbounded consequent/suffix (#7670300778)
        (
          "nullable_prefix_imp_always",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %c0 = firrtl.constant 0 : !firrtl.uint<1>
            |  %ea = "firrtl.int.ltl.clocked_atom"(%en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %a01 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %a01, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %s = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %alw = "firrtl.int.ltl.clocked_until"(%x, %clock, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %in = firrtl.int.ltl.implication %s, %alw : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %out = firrtl.int.ltl.implication %ea, %in : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %out {label = "seq"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "nullable_prefix_when_cov_goto",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %a01 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %a01, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %s = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %gx = "firrtl.int.ltl.clocked_goto_repeat"(%x, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %seq = firrtl.int.ltl.concat %s, %gx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.when %en : !firrtl.uint<1> {
            |    firrtl.int.verif.cover %seq {label = "wgo"} : !firrtl.uint<1>
            |  }
            |} } }""".stripMargin
        ),
        (
          "nullable_prefix_d1_cov_goto",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %a01 = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %gx = "firrtl.int.ltl.clocked_goto_repeat"(%x, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %dgx = "firrtl.int.ltl.clocked_delay"(%gx, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %a01, %dgx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  %s = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %s {label = "d1go"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        // Unresolved `implies_ref` or malformed `implies_seq_lhs` rejected in preflight (#7670442243)
        (
          "dangling_implies_ref",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ba = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.and %aa, %ba {zaozi.ltl.implies_ref = "999"} : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %imp {label = "dir"} : !firrtl.uint<1>
            |} } }""".stripMargin
        ),
        (
          "malformed_implies_seq_lhs",
          """module { firrtl.circuit "T" { firrtl.module @T(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %ba = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.and %aa, %ba {zaozi.ltl.implies_seq_lhs = true} : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %imp {label = "misl"} : !firrtl.uint<1>
            |} } }""".stripMargin
        )
      )
      for (tag, mlirSrc) <- rejectCases do
        withContext:
          val mod   = summon[MlirModuleApi].moduleCreateParse(mlirSrc)
          val preIr = printIr(mod.getOperation)
          val threw =
            try
              new LtlSynthesisPass(boundedLivenessCycles = Some(8)).runStandalone(mod.getOperation)
              false
            catch
              case e: Throwable =>
                def hasIse(t: Throwable): Boolean =
                  t != null && (t.isInstanceOf[IllegalStateException] ||
                    Option(t.getMessage).exists(_.contains("LtlSynthesisPass")) || hasIse(t.getCause))
                hasIse(e)
          assert(threw)
          assert(printIr(mod.getOperation) == preIr)

    test("16c. Regression (#7670235549): leading fixed delay ##d b[*0] / ##d b[*0:1] preserves empty endpoint"):
      val mlirSrc =
        """module { firrtl.circuit "LeadDelayTop" {
          |  firrtl.module @LeadDelayTop(
          |    in %clock: !firrtl.clock,
          |    in %en: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %b0 = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %z0 = "firrtl.int.ltl.clocked_repeat"(%b0, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %z01 = "firrtl.int.ltl.clocked_repeat"(%b0, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %d1z0 = "firrtl.int.ltl.clocked_delay"(%z0, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %d2z0 = "firrtl.int.ltl.clocked_delay"(%z0, %clock) <{delay = 2 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %d1z01 = "firrtl.int.ltl.clocked_delay"(%z01, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp = firrtl.int.ltl.implication %aa, %d1z0 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %d1z0 {label = "azero10"} : !firrtl.uint<1>
          |    firrtl.int.verif.assume %d1z0 {label = "qzero10"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %d1z0 {label = "czero10"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %d2z0 {label = "azero20"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %d2z0 {label = "czero20"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %d2z0, %en {label = "czero20_en"} : !firrtl.uint<1>, !firrtl.uint<1>
          |    firrtl.int.verif.assert %d1z01 {label = "azero11"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %d1z01 {label = "czero11"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp {label = "aimp10"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      val ts      = withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(mlirSrc)
        new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topMod  = InstanceGraph.build(circuit).moduleByName("LeadDelayTop")
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, "LeadDelayTop")

      val sim    = new BitSimEvaluator(ts)
      val outIdx = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val inMap  = ts.inputs.zipWithIndex.toMap
      val iA     = inMap("a[0]")
      val iB     = inMap("b[0]")
      val iE     = inMap("en[0]")
      val labels = Vector(
        "out_azero10",
        "out_qzero10",
        "out_czero10",
        "out_azero20",
        "out_czero20",
        "out_czero20_en",
        "out_azero11",
        "out_czero11",
        "out_aimp10"
      )
      val inArr  = new Array[Long](ts.inputs.size)
      // Exhaustive across all 4,096 4-tick traces of (a, b, en)
      for batch <- 0 until 64 do
        val baseId = batch * 64
        var states = new Array[Long](ts.states.size)
        val got    = Array.fill(labels.size)(new Array[Long](4))
        for t <- 0 until 4 do
          java.util.Arrays.fill(inArr, 0L)
          var aL         = 0L; var bL = 0L; var eL = 0L
          var lane       = 0
          while lane < 64 do
            val id = baseId + lane
            if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
            if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
            if ((id >> (8 + t)) & 1) != 0 then eL |= (1L << lane)
            lane += 1
          inArr(iA) = aL; inArr(iB) = bL; inArr(iE) = eL
          val (ns, outs) = sim.step64(inArr, states)
          states = ns
          var ci         = 0
          while ci < labels.size do
            got(ci)(t) = outs(outIdx(labels(ci)))
            ci += 1
        var lane   = 0
        while lane < 64 do
          val id        = baseId + lane
          val eM        = (id >> 8) & 0xf
          def e(t: Int) = ((eM >> t) & 1) != 0
          val exp       = Array(
            0x0, // azero10: 0000
            0x0, // qzero10: 0000
            0xf, // czero10: 1111
            0x0, // azero20: 0000
            0xe, // czero20: 0111 (bit0=0, bits1..3=1)
            (if e(0) && e(1) then 2 else 0) | (if e(1) && e(2) then 4 else 0) | (if e(2) && e(3) then 8 else 0),
            0x0, // azero11: 0000
            0xf, // czero11: 1111
            0x0  // aimp10: 0000
          )
          var ci        = 0
          while ci < labels.size do
            var actual = 0
            for t <- 0 until 4 do if ((got(ci)(t) >>> lane) & 1L) != 0L then actual |= (1 << t)
            assert(actual == exp(ci))
            ci += 1
          lane += 1

    test("16d. Regression (#7670442243): MLIR cse + canonicalize before LtlSynthesisPass preserves implies pulses"):
      @generator
      object PassOrderImpliesDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          val x = io.data === 1.U(p.width)
          val w = io.a.S.##(1, Some(2))(io.b.S)
          Cover(w implies x.S, io.en, "hit")
          Assert(!(w implies x.S), io.en, "bad")
          Assume(!(w implies x.S), io.en, "abad")
          Cover(w implies (io.en.S |-> x.S), "hit3")
          Assert(!(w implies (io.en.S |-> x.S)), "bad3")

      def buildTs(runCseCanon: Boolean): BooleanTransitionSystem = withContext:
        val mod     = buildModule(PassOrderImpliesDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        if runCseCanon then
          org.llvm.mlir.CAPI.mlirRegisterAllPasses()
          val pm      = summon[PassManagerApi].passManagerCreate
          val pipeErr = new StringBuilder
          pm.getAsOpPassManager.addPipeline("cse,canonicalize", err => pipeErr.append(err))
          assert(pipeErr.isEmpty)
          pm.runOnOpOrThrow(mod.getOperation, "cse,canonicalize")
        new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
        assert(!printIr(mod.getOperation).contains("firrtl.int.ltl."))
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, topName)

      val labels = Vector("out_hit", "out_bad", "out_abad", "out_hit3", "out_bad3")
      for runOpt <- Seq(false, true) do
        val ts     = buildTs(runOpt)
        val sim    = new BitSimEvaluator(ts)
        val outIdx = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val inMap  = ts.inputs.zipWithIndex.toMap
        val iA     = inMap("a[0]")
        val iB     = inMap("b[0]")
        val iE     = inMap("en[0]")
        val iX     = inMap("data[0]")
        val inArr  = new Array[Long](ts.inputs.size)

        // Directed check of exact nibbles `d000` and `da00` in `{en, a, b, x}` order
        def runNibbles(nibs: Seq[Int], lbl: String): Int =
          var st  = new Array[Long](ts.states.size)
          var out = 0
          for (nib, t) <- nibs.zipWithIndex do
            java.util.Arrays.fill(inArr, 0L)
            inArr(iE) = if (nib & 8) != 0 then 1L else 0L
            inArr(iA) = if (nib & 4) != 0 then 1L else 0L
            inArr(iB) = if (nib & 2) != 0 then 1L else 0L
            inArr(iX) = if (nib & 1) != 0 then 1L else 0L
            val (ns, outs) = sim.step64(inArr, st)
            st = ns
            if (outs(outIdx(lbl)) & 1L) != 0L then out |= (1 << t)
          out

        // d000: bad & abad fail immediately at tick 0 (bit 0 = 1 -> 0x1, earliest-first "1000")
        assert(runNibbles(Seq(0xd, 0x0, 0x0, 0x0), "out_bad") == 0x1)
        assert(runNibbles(Seq(0xd, 0x0, 0x0, 0x0), "out_abad") == 0x1)
        // da00: hit fires immediately at tick 1 (bit 1 = 1 -> 0x2, earliest-first "0100")
        assert(runNibbles(Seq(0xd, 0xa, 0x0, 0x0), "out_hit") == 0x2)
        // Exhaustive 65,536 4-tick traces for all 5 monitors
        for batch <- 0 until 1024 do
          val baseId = batch * 64
          var st     = new Array[Long](ts.states.size)
          val got    = Array.fill(labels.size)(new Array[Long](4))
          for t <- 0 until 4 do
            java.util.Arrays.fill(inArr, 0L)
            var aL         = 0L; var bL = 0L; var eL = 0L; var xL = 0L
            var lane       = 0
            while lane < 64 do
              val id = baseId + lane
              if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
              if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
              if ((id >> (8 + t)) & 1) != 0 then eL |= (1L << lane)
              if ((id >> (12 + t)) & 1) != 0 then xL |= (1L << lane)
              lane += 1
            inArr(iA) = aL; inArr(iB) = bL; inArr(iE) = eL; inArr(iX) = xL
            val (ns, outs) = sim.step64(inArr, st)
            st = ns
            var ci         = 0
            while ci < labels.size do
              got(ci)(t) = outs(outIdx(labels(ci)))
              ci += 1
          var lane   = 0
          while lane < 64 do
            val id        = baseId + lane
            def a(t: Int) = ((id >> (0 + t)) & 1) != 0
            def b(t: Int) = ((id >> (4 + t)) & 1) != 0
            def e(t: Int) = ((id >> (8 + t)) & 1) != 0
            def x(t: Int) = ((id >> (12 + t)) & 1) != 0
            val exp       = Array.ofDim[Int](labels.size)
            for s <- 0 until 4 do
              // 0: Cover(w implies x, en): hits at first match of w when en stays high and x(s)=1
              if e(s) && a(s) && x(s) then
                if s + 1 < 4 && e(s + 1) && b(s + 1) then exp(0) |= (1 << (s + 1))
                else if s + 2 < 4 && e(s + 1) && !b(s + 1) && e(s + 2) && b(s + 2) then exp(0) |= (1 << (s + 2))
              // 1..2: Assert/Assume(!(w implies x), en): fails iff w implies x holds (`!w | x`):
              //   if x(s)=1 or !a(s) -> fails IMMEDIATELY at s! Else fails at s+2 if !b(s+1) & !b(s+2) while enabled!
              if e(s) then
                if x(s) || !a(s) then
                  exp(1) |= (1 << s)
                  exp(2) |= (1 << s)
                else if s + 2 < 4 && e(s + 1) && !b(s + 1) && e(s + 2) && !b(s + 2) then
                  exp(1) |= (1 << (s + 2))
                  exp(2) |= (1 << (s + 2))
              // 3: Cover(w implies (en |-> x)): hits on first match of w when en(s) & x(s)
              if a(s) && e(s) && x(s) then
                if s + 1 < 4 && b(s + 1) then exp(3) |= (1 << (s + 1))
                else if s + 2 < 4 && !b(s + 1) && b(s + 2) then exp(3) |= (1 << (s + 2))
              // 4: Assert(!(w implies (en |-> x))): fails iff !w | (!e(s) | x(s))
              if !e(s) || x(s) || !a(s) then exp(4) |= (1 << s)
              else if s + 2 < 4 && !b(s + 1) && !b(s + 2) then exp(4) |= (1 << (s + 2))
            var ci        = 0
            while ci < labels.size do
              var actual = 0
              for t <- 0 until 4 do if ((got(ci)(t) >>> lane) & 1L) != 0L then actual |= (1 << t)
              assert(actual == exp(ci))
              ci += 1
            lane += 1

    test(
      "16e. Regression (#7670535301): child inside parent when preserves live SVA probes & mixed-ownership DUT rejected"
    ):
      // 1. Child with unconditional SVA instantiated inside parent `when(io.en)` must NOT zero-gate child probes!
      @generator
      object NodeWithSva extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Assert(io.a.S, "ap")
          Cover(io.a.S, "cp")
          Assert(io.a.S |=> io.b.S, "del")
          Cover(io.a.S ### io.b.S, "tap")

      @generator
      object ParentWhenChildDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io = summon[Interface[SimpleIO]]
          io.out := 0.U(p.width)
          when(io.en):
            val node = NodeWithSva.instantiate(p)
            node.io.clock := io.clock
            node.io.reset := io.reset
            node.io.a     := io.a
            node.io.b     := io.b
            node.io.data  := io.data
            node.io.en    := io.data === 1.U(p.width)
            io.out        := node.io.out

      val tsWhen = withContext:
        val p       = FameTestParam(8)
        val mod     = buildModule(ParentWhenChildDut, p, extra = NodeWithSva.appendModule(p))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, topName)

      val simW   = new BitSimEvaluator(tsWhen)
      val outW   = tsWhen.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val inW    = tsWhen.inputs.zipWithIndex.toMap
      val iA     = inW("a[0]")
      val iB     = inW("b[0]")
      val iE     = inW("en[0]")
      val inArrW = new Array[Long](tsWhen.inputs.size)
      def runW(nibs: Seq[Int], lbl: String): Int =
        var st  = new Array[Long](tsWhen.states.size)
        var out = 0
        for (nib, t) <- nibs.zipWithIndex do
          java.util.Arrays.fill(inArrW, 0L)
          inArrW(iE) = if (nib & 8) != 0 then 1L else 0L
          inArrW(iA) = if (nib & 4) != 0 then 1L else 0L
          inArrW(iB) = if (nib & 2) != 0 then 1L else 0L
          val (ns, outs) = simW.step64(inArrW, st)
          st = ns
          if (outs(outW(lbl)) & 1L) != 0L then out |= (1 << t)
        out

      // Exact directed checks from #7670535301 (`c200`: del=0000, tap=0100; `4444`: ap=0000, cp=1111)
      assert(runW(Seq(0xc, 0x2, 0x0, 0x0), "out_del") == 0x0)
      assert(runW(Seq(0xc, 0x2, 0x0, 0x0), "out_tap") == 0x2)
      assert(runW(Seq(0x4, 0x4, 0x4, 0x4), "out_ap") == 0x0)
      assert(runW(Seq(0x4, 0x4, 0x4, 0x4), "out_cp") == 0xf)
      // Exhaustive 4,096 traces of (a, b, en) verifying all 4 unconditional child monitors ignore parent `en`!
      val lblsW = Vector("out_ap", "out_cp", "out_del", "out_tap")
      for batch <- 0 until 64 do
        val baseId = batch * 64
        var st     = new Array[Long](tsWhen.states.size)
        val got    = Array.fill(lblsW.size)(new Array[Long](4))
        for t <- 0 until 4 do
          java.util.Arrays.fill(inArrW, 0L)
          var aL         = 0L; var bL = 0L; var eL = 0L
          var lane       = 0
          while lane < 64 do
            val id = baseId + lane
            if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
            if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
            if ((id >> (8 + t)) & 1) != 0 then eL |= (1L << lane)
            lane += 1
          inArrW(iA) = aL; inArrW(iB) = bL; inArrW(iE) = eL
          val (ns, outs) = simW.step64(inArrW, st)
          st = ns
          var ci         = 0
          while ci < lblsW.size do
            got(ci)(t) = outs(outW(lblsW(ci)))
            ci += 1
        var lane   = 0
        while lane < 64 do
          val id        = baseId + lane
          def a(t: Int) = ((id >> (0 + t)) & 1) != 0
          def b(t: Int) = ((id >> (4 + t)) & 1) != 0
          val exp       = Array.ofDim[Int](4)
          for t <- 0 until 4 do
            if !a(t) then exp(0) |= (1 << t)
            if a(t) then exp(1) |= (1 << t)
            if t >= 1 && a(t - 1) && !b(t) then exp(2) |= (1 << t)
            if t >= 1 && a(t - 1) && b(t) then exp(3) |= (1 << t)
          var ci        = 0
          while ci < 4 do
            var actual = 0
            for t <- 0 until 4 do if ((got(ci)(t) >>> lane) & 1L) != 0L then actual |= (1 << t)
            assert(actual == exp(ci))
            ci += 1
          lane += 1

      // Also verify full GoldenGatePipeline (including `stripProbesInCircuit`) compiles cleanly to Verilog!
      withContext:
        val p   = FameTestParam(8)
        val mod = buildModule(ParentWhenChildDut, p, extra = NodeWithSva.appendModule(p))
        val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(fame1Transform = false))
        assert(res.verilog.contains("FameLtlMonitor_clock"))

      // 2. Mixed-ownership shared Leaf instantiated both inside `fame.dut = "Dut"` and outside in `Top.other`
      val sharedLeafVerifCases = Seq(
        ("assert", """firrtl.int.verif.assert %aa {label = "leaf_a"} : !firrtl.uint<1>"""),
        ("cover", """firrtl.int.verif.cover %aa {label = "leaf_c"} : !firrtl.uint<1>"""),
        ("assume", """firrtl.int.verif.assume %aa {label = "leaf_q"} : !firrtl.uint<1>""")
      )
      for (tag, vLine) <- sharedLeafVerifCases do
        val sharedSrc =
          s"""module { firrtl.circuit "Top" attributes {fame.dut = "Dut"} {
             |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
             |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<1>
             |    firrtl.matchingconnect %r, %a : !firrtl.uint<1>
             |    firrtl.matchingconnect %y, %r : !firrtl.uint<1>
             |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
             |    $vLine
             |  }
             |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %good: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
             |    %u_c, %u_a, %u_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
             |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
             |    firrtl.matchingconnect %good, %u_y : !firrtl.uint<1>
             |  }
             |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %good: !firrtl.uint<1>, out %peer: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
             |    %d_c, %d_a, %d_g = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out good: !firrtl.uint<1>)
             |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
             |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
             |    firrtl.matchingconnect %good, %d_g : !firrtl.uint<1>
             |    %o_c, %o_a, %o_y = firrtl.instance other @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %o_c, %clock : !firrtl.clock
             |    firrtl.matchingconnect %o_a, %b : !firrtl.uint<1>
             |    firrtl.matchingconnect %peer, %o_y : !firrtl.uint<1>
             |  }
             |} }""".stripMargin
        for mode <- Seq(LtlAssumeMode.Strip, LtlAssumeMode.SynthesizeAsAssert) do
          withContext:
            val mod   = summon[MlirModuleApi].moduleCreateParse(sharedSrc)
            val preIr = printIr(mod.getOperation)
            val threw =
              try
                new LtlSynthesisPass(assumeMode = mode).runStandalone(mod.getOperation)
                false
              catch
                case e: Throwable =>
                  def hasMixed(t: Throwable): Boolean =
                    t != null && (Option(t.getMessage).exists(_.contains("instantiated both inside DUT subtree")) ||
                      hasMixed(t.getCause))
                  hasMixed(e)
            assert(threw)
            assert(printIr(mod.getOperation) == preIr)

      // Positive control: distinct `LeafOther` outside DUT succeeds and preserves `LeafOther`'s native assertion!
      val distinctSrc =
        """module { firrtl.circuit "Top" attributes {fame.dut = "Dut"} {
          |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %aa {label = "leaf_in"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @LeafOther(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %aa {label = "leaf_out"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %good: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %u_c, %u_a, %u_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %good, %u_y : !firrtl.uint<1>
          |  }
          |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %good: !firrtl.uint<1>, out %peer: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %d_c, %d_a, %d_g = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out good: !firrtl.uint<1>)
          |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %good, %d_g : !firrtl.uint<1>
          |    %o_c, %o_a, %o_y = firrtl.instance other @LeafOther(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %o_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %o_a, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %peer, %o_y : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(distinctSrc)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val ir  = printIr(mod.getOperation)
        assert(ir.contains("FameLtlMonitor_clock"))
        assert(ir.contains("label = \"leaf_out\""))
        assert(!ir.contains("label = \"leaf_in\""))

      // Mixed-ownership preflight in SignalExtractPass as well
      val sharedSigSrc =
        """module { firrtl.circuit "Top" attributes {fame.dut = "Dut"} {
          |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    "firrtl.assert"(%clock, %a, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m", name = "sa"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |  }
          |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %good: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %u_c, %u_a, %u_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %good, %u_y : !firrtl.uint<1>
          |  }
          |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %good: !firrtl.uint<1>, out %peer: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %d_c, %d_a, %d_g = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out good: !firrtl.uint<1>)
          |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %good, %d_g : !firrtl.uint<1>
          |    %o_c, %o_a, %o_y = firrtl.instance other @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %o_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %o_a, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %peer, %o_y : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = summon[MlirModuleApi].moduleCreateParse(sharedSigSrc)
        val preIr = printIr(mod.getOperation)
        val threw =
          try
            new SignalExtractPass().runStandalone(mod.getOperation)
            false
          catch
            case e: Throwable =>
              def hasMixed(t: Throwable): Boolean =
                t != null && (Option(t.getMessage).exists(_.contains("instantiated both inside DUT subtree")) ||
                  hasMixed(t.getCause))
              hasMixed(e)
        assert(threw)
        assert(printIr(mod.getOperation) == preIr)

    test(
      "16f. Regression (#7670935681): dotted instance names & duplicate sibling instances never collide in LTL/Signal/OM"
    ):
      // 1. Exact #7670935681 reproducer: `Top.dut.u` (nested) vs `Top."dut.u"` (direct) across both declaration orders,
      //    Assert / Cover / Assume, and both same-clock and dual-clock configurations!
      def makeDotCollisionSrc(
        verifLine:     String,
        directFirst:   Boolean,
        dualClockMode: Boolean
      ): String =
        val directClk  = if dualClockMode then "%clock2" else "%clock"
        val instNested =
          """    %d_c, %d_a, %d_y = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
            |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
            |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
            |    firrtl.matchingconnect %ya, %d_y : !firrtl.uint<1>""".stripMargin
        val instDirect =
          s"""    %u_c, %u_a, %u_y = firrtl.instance "dut.u" interesting_name @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %u_c, $directClk : !firrtl.clock
             |    firrtl.matchingconnect %u_a, %b : !firrtl.uint<1>
             |    firrtl.matchingconnect %yb, %u_y : !firrtl.uint<1>""".stripMargin
        val topInsts   = if directFirst then s"$instDirect\n$instNested" else s"$instNested\n$instDirect"
        val topPorts   =
          if dualClockMode then
            "in %clock: !firrtl.clock, in %clock2: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %ya: !firrtl.uint<1>, out %yb: !firrtl.uint<1>"
          else
            "in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %ya: !firrtl.uint<1>, out %yb: !firrtl.uint<1>"
        s"""module { firrtl.circuit "Top" {
           |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
           |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<1>
           |    firrtl.matchingconnect %r, %a : !firrtl.uint<1>
           |    firrtl.matchingconnect %y, %r : !firrtl.uint<1>
           |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
           |    $verifLine
           |  }
           |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
           |    %u_c, %u_a, %u_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
           |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
           |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
           |    firrtl.matchingconnect %y, %u_y : !firrtl.uint<1>
           |  }
           |  firrtl.module @Top($topPorts) attributes {convention = #firrtl<convention scalarized>} {
           |$topInsts
           |  }
           |} }""".stripMargin

      val verifOps = Seq(
        ("Assert", """firrtl.int.verif.assert %aa {label = "leaf_ev"} : !firrtl.uint<1>""", true),
        ("Cover", """firrtl.int.verif.cover %aa {label = "leaf_ev"} : !firrtl.uint<1>""", false),
        ("Assume", """firrtl.int.verif.assume %aa {label = "leaf_ev"} : !firrtl.uint<1>""", true)
      )

      // 1a. Same-clock: both declaration orders x Assert/Cover/Assume
      for (kind, vLine, isFailSemantics) <- verifOps; directFirst <- Seq(false, true) do
        val (ts, paths) = withContext:
          val mod     = summon[MlirModuleApi].moduleCreateParse(makeDotCollisionSrc(vLine, directFirst, false))
          new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          assert(om.ltlMonitors.size == 2)
          assert(om.events.size == 2)
          val omPaths = om.ltlMonitors.map(_.instancePath).toSet
          assert(omPaths == Set("Top.dut.dut.u", "Top.dut.dut\\.u"))
          val topMod  = InstanceGraph.build(circuit).moduleByName("Top")
          val topBody = FirrtlIrUtils.moduleBody(topMod)
          val monInst = InstanceGraph
            .build(circuit)
            .instancesIn(topMod)
            .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
            .get
          val monMod  = InstanceGraph.build(circuit).moduleByName("FameLtlMonitor_clock")
          val inPorts = FirrtlIrUtils.readPorts(monMod).filter(_.name.startsWith("in_"))
          assert(inPorts.size == 2)
          val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
            monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
          )
          assert(descs.size == 2)
          val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
          for d <- descs do
            val tag  = if d.instancePath == "Top.dut.dut.u" then "out_nested" else "out_direct"
            val pOut = FirrtlIrUtils.appendPortToModule(
              topMod,
              tag,
              1.getUInt,
              org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
              FirrtlIrUtils.unknownLoc
            )
            FirrtlIrUtils.emitConnect(
              topBody,
              pOut,
              monInst.getResult(iPorts(d.portName).toLong),
              FirrtlIrUtils.unknownLoc
            )
          (lowerToTs(mod, "Top"), omPaths)

        assert(paths == Set("Top.dut.dut.u", "Top.dut.dut\\.u"))
        val sim    = new BitSimEvaluator(ts)
        val outIdx = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val inMap  = ts.inputs.zipWithIndex.toMap
        val iA     = inMap("a[0]")
        val iB     = inMap("b[0]")
        val inArr  = new Array[Long](ts.inputs.size)
        for aBit <- 0 to 1; bBit <- 0 to 1 do
          java.util.Arrays.fill(inArr, 0L)
          inArr(iA) = aBit.toLong
          inArr(iB) = bBit.toLong
          val (_, outs) = sim.step64(inArr, new Array[Long](ts.states.size))
          val gotNested = (outs(outIdx("out_nested")) & 1L).toInt
          val gotDirect = (outs(outIdx("out_direct")) & 1L).toInt
          val expNested = if isFailSemantics then 1 - aBit else aBit
          val expDirect = if isFailSemantics then 1 - bBit else bBit
          assert(gotNested == expNested)
          assert(gotDirect == expDirect)

      // 1b. Dual-clock: `dut.u` on `clock` (driven by `a`) vs `"dut.u"` on `clock2` (driven by `b`), both orders
      for directFirst <- Seq(false, true) do
        withContext:
          val src     = makeDotCollisionSrc(
            """firrtl.int.verif.assert %aa {label = "leaf_ev"} : !firrtl.uint<1>""",
            directFirst = directFirst,
            dualClockMode = true
          )
          val mod     = summon[MlirModuleApi].moduleCreateParse(src)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          assert(om.ltlMonitors.size == 2)
          val byPath  = om.ltlMonitors.map(m => m.instancePath -> m.clockDomain).toMap
          assert(byPath == Map("Top.dut.dut.u" -> "clock", "Top.dut.dut\\.u" -> "clock2"))
          val topMod  = InstanceGraph.build(circuit).moduleByName("Top")
          val topBody = FirrtlIrUtils.moduleBody(topMod)
          val mon1    = InstanceGraph
            .build(circuit)
            .instancesIn(topMod)
            .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
            .get
          val mon2    = InstanceGraph
            .build(circuit)
            .instancesIn(topMod)
            .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock2")
            .get
          for (monInst, tag) <- Seq((mon1, "out_clk1"), (mon2, "out_clk2")) do
            val descs  = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
              monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
            )
            assert(descs.size == 1)
            val iPorts = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
            val pOut   = FirrtlIrUtils.appendPortToModule(
              topMod,
              tag,
              1.getUInt,
              org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
              FirrtlIrUtils.unknownLoc
            )
            FirrtlIrUtils.emitConnect(
              topBody,
              pOut,
              monInst.getResult(iPorts(descs.head.portName).toLong),
              FirrtlIrUtils.unknownLoc
            )
          val ts      = lowerToTs(mod, "Top")
          val sim     = new BitSimEvaluator(ts)
          val outIdx  = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
          val inMap   = ts.inputs.zipWithIndex.toMap
          val inArr   = new Array[Long](ts.inputs.size)
          for aBit <- 0 to 1; bBit <- 0 to 1 do
            java.util.Arrays.fill(inArr, 0L)
            inArr(inMap("a[0]")) = aBit.toLong
            inArr(inMap("b[0]")) = bBit.toLong
            val (_, outs) = sim.step64(inArr, new Array[Long](ts.states.size))
            assert((outs(outIdx("out_clk1")) & 1L).toInt == (1 - aBit))
            assert((outs(outIdx("out_clk2")) & 1L).toInt == (1 - bBit))

      // 1c. Full GoldenGatePipeline to Verilog on dotted instance name compiles cleanly
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(
          makeDotCollisionSrc(
            """firrtl.int.verif.assert %aa {label = "leaf_ev"} : !firrtl.uint<1>""",
            directFirst = false,
            dualClockMode = false
          )
        )
        val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(fame1Transform = false))
        assert(res.verilog.contains("FameLtlMonitor_clock"))

      // 2. Duplicate sibling `firrtl.instance u @Leaf` in the same module never collide!
      val dupSiblingSrc =
        """module { firrtl.circuit "Top" {
          |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %aa {label = "leaf_ev"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %ya: !firrtl.uint<1>, out %yb: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %u1_c, %u1_a, %u1_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u1_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u1_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %ya, %u1_y : !firrtl.uint<1>
          |    %u2_c, %u2_a, %u2_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u2_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u2_a, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %yb, %u2_y : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      val tsDup         = withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(dupSiblingSrc)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.ltlMonitors.map(_.instancePath).toSet == Set("Top.dut.u#0", "Top.dut.u#1"))
        val topMod  = InstanceGraph.build(circuit).moduleByName("Top")
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val tag  = if d.instancePath == "Top.dut.u#0" then "out_u0" else "out_u1"
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            tag,
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        lowerToTs(mod, "Top")

      val simD   = new BitSimEvaluator(tsDup)
      val outD   = tsDup.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val inD    = tsDup.inputs.zipWithIndex.toMap
      val inArrD = new Array[Long](tsDup.inputs.size)
      for aBit <- 0 to 1; bBit <- 0 to 1 do
        java.util.Arrays.fill(inArrD, 0L)
        inArrD(inD("a[0]")) = aBit.toLong
        inArrD(inD("b[0]")) = bBit.toLong
        val (_, outs) = simD.step64(inArrD, new Array[Long](tsDup.states.size))
        assert((outs(outD("out_u0")) & 1L).toInt == (1 - aBit))
        assert((outs(outD("out_u1")) & 1L).toInt == (1 - bBit))

      // 3. SignalExtractPass also preserves distinct dotted (`Top.dut.u` vs `Top.dut\.u`) paths
      val sigDotSrc =
        """module { firrtl.circuit "Top" {
          |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    "firrtl.assert"(%clock, %a, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m", name = "sa"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |  }
          |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %u_c, %u_a, %u_y = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %y, %u_y : !firrtl.uint<1>
          |  }
          |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %ya: !firrtl.uint<1>, out %yb: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %d_c, %d_a, %d_y = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %ya, %d_y : !firrtl.uint<1>
          |    %u_c, %u_a, %u_y = firrtl.instance "dut.u" interesting_name @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %u_a, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %yb, %u_y : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(sigDotSrc)
        new SignalExtractPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.events.size == 2)
        assert(om.events.map(_.instancePath).toSet == Set("Top.dut.dut.u", "Top.dut.dut\\.u"))

    test("17. Regression (#4902578206): TelemetryEncoderPass lossless 47-assert + 1-cover & ready=0 backpressure"):
      // Build a 47-assertion + 1-cover DUT (exceeds 46-bit single-flit payload!) and verify BOTH codecs!
      def build48EventCircuit(
        codecCase: String
      )(
        using Arena,
        Context
      ): BooleanTransitionSystem =
        val sb      = new StringBuilder
        sb.append("module {\n  firrtl.circuit \"Tel48Top\" {\n    firrtl.module @Tel48Top(\n")
        sb.append("      in %clock: !firrtl.clock,\n      in %reset: !firrtl.uint<1>,\n")
        for i <- 0 until 47 do sb.append(s"      in %a$i: !firrtl.uint<1>,\n")
        sb.append("      in %cov0: !firrtl.uint<1>\n")
        sb.append("    ) attributes {convention = #firrtl<convention scalarized>} {\n")
        sb.append("      %one = firrtl.constant 1 : !firrtl.uint<1>\n")
        for i <- 0 until 47 do
          sb.append(
            s"""      "firrtl.assert"(%clock, %a$i, %one) <{eventControl = 0 : i32, isConcurrent = false, message = "a$i fail", name = "a$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
               |""".stripMargin
          )
        sb.append(
          "      %catom = \"firrtl.int.ltl.clocked_atom\"(%cov0, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>\n"
        )
        sb.append("      firrtl.int.verif.cover %catom {label = \"cov0\"} : !firrtl.uint<1>\n")
        sb.append("    }\n  }\n}\n")
        val mod     = summon[MlirModuleApi].moduleCreateParse(sb.toString())
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(s"FameCodec=$codecCase".stringAttrGet).arrayAttrGet
        )
        lowerToTs(mod, "Tel48Top")

      def extractFlitU64(res: Map[String, Vector[Boolean]], cycle: Int): BigInt =
        var v = BigInt(0)
        for b <- 0 until 64 do if res(s"telemetry_clock_flit[$b]")(cycle) then v = v.setBit(b)
        v

      def quietCycle(ready: Boolean, reset: Boolean = false): Map[String, Boolean] =
        (0 until 47).map(i => s"a$i" -> true).toMap ++ Map(
          "reset"                   -> reset,
          "fame_monitor_init_reset" -> reset,
          "cov0"                    -> false,
          "telemetry_clock_ready"   -> ready
        )

      // 17a. ZeroSkipRleCodec:
      //   cyc 0: reset=1
      //   cyc 1: ONLY assert 46 (47th assertion) fails with ready=0 -> MUST latch and deliver at cyc 2 (ready=1) with non-zero payload!
      //   cyc 3: ALL 47 assertions + 1 cover fire simultaneously with ready=1 -> MUST drain chunk0 (kind=1), chunk1 (kind=1), AND cover (kind=2) across cyc 3,4,5!
      withContext:
        val ts  = build48EventCircuit(ZeroSkipRleCodec.caseName)
        val c0  = quietCycle(ready = true, reset = true)
        val c1  = quietCycle(ready = false) + ("a46" -> false) // assert 46 fails while ready=0!
        val c2  = quietCycle(ready = true) // quiet tick, ready=1 -> MUST emit latched assert 46!
        val c3  = (0 until 47).map(i => s"a$i" -> false).toMap ++ Map(
          "reset"                 -> false,
          "cov0"                  -> true,
          "telemetry_clock_ready" -> true
        )
        val c4  = quietCycle(ready = true)
        val c5  = quietCycle(ready = true)
        val c6  = quietCycle(ready = true)
        val res = simTrace(ts, Seq(c0, c1, c2, c3, c4, c5, c6))

        // Cyc 1: valid=1 (backpressured); Cyc 2: STILL valid=1 and delivers chunkIdx=1 with non-zero chunk payload!
        assert(res("telemetry_clock_valid")(1))
        assert(res("telemetry_clock_valid")(2))
        val f2     = extractFlitU64(res, 2)
        val kind2  = ((f2 >> 62) & 3).toInt
        val pay2   = f2 & ((BigInt(1) << 46) - 1)
        val cIdx2  = ((pay2 >> 38) & 0xff).toInt
        val cBits2 = pay2 & ((BigInt(1) << 38) - 1)
        assert(kind2 == 1 && cIdx2 == 1 && cBits2 != 0) // assert 46 is in chunk 1 (bit 46 - 38 = 8)!

        // Cyc 3, 4, 5: drains assert chunk 0 (kind=1, idx=0), assert chunk 1 (kind=1, idx=1), AND cover (kind=2, payload=1)!
        assert(res("telemetry_clock_valid")(3) && res("telemetry_clock_valid")(4) && res("telemetry_clock_valid")(5))
        assert(!res("telemetry_clock_valid")(6))
        val f3 = extractFlitU64(res, 3)
        val f4 = extractFlitU64(res, 4)
        val f5 = extractFlitU64(res, 5)
        assert(((f3 >> 62) & 3).toInt == 1 && (((f3 & ((BigInt(1) << 46) - 1)) >> 38) & 0xff).toInt == 0)
        assert(((f4 >> 62) & 3).toInt == 1 && (((f4 & ((BigInt(1) << 46) - 1)) >> 38) & 0xff).toInt == 1)
        assert(((f5 >> 62) & 3).toInt == 2 && (f5 & ((BigInt(1) << 46) - 1)) == BigInt(1))

      // 17b. SparseChunkCodec:
      //   cyc 1: ONLY assert 46 fails with ready=0 -> MUST deliver at cyc 2 (ready=1) with non-zero chunk!
      //   cyc 3: ALL 48 events fire simultaneously -> MUST drain ALL 6 chunks (idx 0..5, each 0xff) across cyc 3..8!
      withContext:
        val ts  = build48EventCircuit(SparseChunkCodec.caseName)
        val c0  = quietCycle(ready = true, reset = true)
        val c1  = quietCycle(ready = false) + ("a46" -> false)
        val c2  = quietCycle(ready = true)
        val c3  = (0 until 47).map(i => s"a$i" -> false).toMap ++ Map(
          "reset"                 -> false,
          "cov0"                  -> true,
          "telemetry_clock_ready" -> true
        )
        val qs  = Seq.fill(6)(quietCycle(ready = true))
        val res = simTrace(ts, Seq(c0, c1, c2, c3) ++ qs)

        assert(res("telemetry_clock_valid")(1) && res("telemetry_clock_valid")(2))
        val f2         = extractFlitU64(res, 2)
        assert(((f2 >> 62) & 3).toInt == 1 && (f2 & 0xff) != BigInt(0))
        // Cyc 3..8 MUST drain all 6 chunks (idx 0, 1, 2, 3, 4, 5), each with chunkData == 0xff!
        val seenChunks = for cyc <- 3 to 8 yield
          assert(res("telemetry_clock_valid")(cyc))
          val f = extractFlitU64(res, cyc)
          (((f >> 8) & 0xff).toInt, (f & 0xff).toInt)
        assert(seenChunks == Vector((0, 0xff), (1, 0xff), (2, 0xff), (3, 0xff), (4, 0xff), (5, 0xff)))
        assert(!res("telemetry_clock_valid")(9))

    test(
      "18. Regression (#7667166081): FAME-1 ref.define stalled-input, finite repeat of unbounded NFA, Telemetry grant-tick & hostReset init"
    ):
      // 18a. FAME-1 `firrtl.ref.define` ccDeps + stalled-input delivery + `hostReset` monitor init (ZERO uninitialized firrtl.reg!)
      @generator
      object Fame1StallLtlDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Assert(io.en.S |-> always(io.a.S), "en_imp_alw_a")
          Cover(io.en.S, "cov_en")

      withContext:
        val mod      = buildModule(Fame1StallLtlDut, FameTestParam(8))
        val cfg      = GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = ZeroSkipRleCodec.caseName,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = false,
          fame1Transform = true
        )
        GoldenGatePipeline.runPasses(mod.getOperation, cfg)
        val ir       = printIr(mod.getOperation)
        // Monitor registers MUST be async-reset via `fame_monitor_init_reset` (bound to `hostReset`), NEVER bare `firrtl.reg`!
        val monBlock = ir.substring(ir.indexOf("firrtl.module @FameLtlMonitor_clock("))
        val monEnd   = monBlock.indexOf("\n  }\n")
        assert(!monBlock.substring(0, monEnd).contains("firrtl.reg "))
        assert(monBlock.substring(0, monEnd).contains("firrtl.regreset"))
        assert(!ir.contains("fame_monitor_init_reset_sink_valid")) // bound to hostReset, NOT a target sink channel!

        // Select simulation platform + ZeroSkipRle codec and lower to BooleanTransitionSystem
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        val topName = FirrtlIrUtils.circuitName(circuit)
        val ts      = lowerToTs(mod, topName)

        def fame1Tick(
          hostReset: Boolean = false,
          rstBits:   Boolean = false,
          enValid:   Boolean = true,
          enBits:    Boolean = false,
          aValid:    Boolean = true,
          aBits:     Boolean = false,
          bValid:    Boolean = true,
          telReady:  Boolean = true
        ):                                       Map[String, Boolean] = Map(
          "hostReset"                                       -> hostReset,
          "clockChannel_sink_valid"                         -> true,
          "reset_sink_valid"                                -> true,
          "reset_sink_bits"                                 -> rstBits,
          "en_sink_valid"                                   -> enValid,
          "en_sink_bits"                                    -> enBits,
          "a_sink_valid"                                    -> aValid,
          "a_sink_bits"                                     -> aBits,
          "b_sink_valid"                                    -> bValid,
          "b_sink_bits"                                     -> false,
          "data_sink_valid"                                 -> true,
          "out_source_ready"                                -> true,
          "telemetry_clock_source_ready"                    -> telReady,
          "telemetry_clock_sink_valid"                      -> true,
          "telemetry_clock_sink_bits_telemetry_clock_ready" -> true,
          "telemetry_clock_sink_bits_telemetry_clock_token" -> true
        )

        // Delay `en_sink_valid` by 1 host tick while `a = 0`:
        //   tick 0: hostReset=1
        //   tick 1: target reset=1 (all inputs valid)
        //   tick 2: en_sink_valid=0 (STALLED!), a=0 -> telemetry_clock_source_valid MUST be 0 (cannot fire premature empty token!)
        //   tick 3: en_sink_valid=1, en=1, a=0 -> telemetry_clock_source_valid MUST be 1 AND inner valid=1 AND kind=1 (Assert)!
        val resLateEn = simTrace(
          ts,
          Seq(
            fame1Tick(hostReset = true),
            fame1Tick(rstBits = true),
            fame1Tick(enValid = false, enBits = false, aValid = true, aBits = false),
            fame1Tick(enValid = true, enBits = true, aValid = true, aBits = false)
          )
        )
        assert(!resLateEn("telemetry_clock_source_valid")(2)) // MUST wait for stalled `en`!
        assert(resLateEn("telemetry_clock_source_valid")(3))
        assert(resLateEn("telemetry_clock_source_bits_telemetry_clock_valid")(3))
        // Upper 2 bits of 64-bit flit == 2'b01 (Assert failure delivered, NOT dropped!)
        assert(!resLateEn("telemetry_clock_source_bits_telemetry_clock_flit[63]")(3))
        assert(resLateEn("telemetry_clock_source_bits_telemetry_clock_flit[62]")(3))

        // Repeat with stalled `a_sink_valid` by 1 host tick while `en = 1`:
        val resLateA = simTrace(
          ts,
          Seq(
            fame1Tick(hostReset = true),
            fame1Tick(rstBits = true),
            fame1Tick(enValid = true, enBits = true, aValid = false, aBits = false),
            fame1Tick(enValid = true, enBits = true, aValid = true, aBits = false)
          )
        )
        assert(!resLateA("telemetry_clock_source_valid")(2)) // MUST wait for stalled `a`!
        assert(resLateA("telemetry_clock_source_valid")(3))
        assert(resLateA("telemetry_clock_source_bits_telemetry_clock_valid")(3))
        assert(!resLateA("telemetry_clock_source_bits_telemetry_clock_flit[63]")(3))
        assert(resLateA("telemetry_clock_source_bits_telemetry_clock_flit[62]")(3))

      // 18b. Single-endpoint finite outer repeat of unbounded inner sequence: `Cover((a ### b[->1]).*(2))` and `Cover((a.##+(b)).*(1, Some(2)))` on `42422`!
      @generator
      object FiniteRepUnboundedDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          Cover((io.a.S ### (io.b.S.*->(1, 1))).*(2), "cov_unb_rep2")
          Cover((io.a.S.##(1, None)(io.b.S)).*(1, Some(2)), "cov_unb_rep12")

      val simUnbRep = withContext:
        val mod     = buildModule(FiniteRepUnboundedDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val topMod  = InstanceGraph.build(circuit).moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val monInst = InstanceGraph
          .build(circuit)
          .instancesIn(topMod)
          .find(i => i.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue == "FameLtlMonitor_clock")
          .get
        val descs   = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](
          monInst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs).stringAttrGetValue
        )
        val iPorts  = FirrtlIrUtils.readInstancePorts(monInst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val pOut = FirrtlIrUtils.appendPortToModule(
            topMod,
            s"out_${d.label}",
            1.getUInt,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(
            topBody,
            pOut,
            monInst.getResult(iPorts(d.portName).toLong),
            FirrtlIrUtils.unknownLoc
          )
        simTrace(
          lowerToTs(mod, topName),
          Seq(
            Map("reset" -> false, "a" -> true, "b"  -> false), // t0: 4 (a=1)
            Map("reset" -> false, "a" -> false, "b" -> true),  // t1: 2 (b=1) -> rep1 hits!
            Map("reset" -> false, "a" -> true, "b"  -> false), // t2: 4 (a=1)
            Map("reset" -> false, "a" -> false, "b" -> true),  // t3: 2 (b=1) -> rep2 hits!
            Map("reset" -> false, "a" -> false, "b" -> true)   // t4: 2 (b=1) -> MUST NOT reissue!
          )
        )
      assert(simUnbRep("out_cov_unb_rep2") == Vector(false, false, false, true, false))
      assert(simUnbRep("out_cov_unb_rep12") == Vector(false, true, false, true, false))

      // 18c. TelemetryEncoderPass grant-tick retention, stalled payload immutability, & repeating cover under ZeroSkipRle!
      def build48EventTs(
        codecCase: String
      )(
        using Arena,
        Context
      ): BooleanTransitionSystem =
        val sb      = new StringBuilder
        sb.append("module {\n  firrtl.circuit \"Tel48BTop\" {\n    firrtl.module @Tel48BTop(\n")
        sb.append("      in %clock: !firrtl.clock,\n      in %reset: !firrtl.uint<1>,\n")
        for i <- 0 until 47 do sb.append(s"      in %a$i: !firrtl.uint<1>,\n")
        sb.append("      in %cov0: !firrtl.uint<1>\n")
        sb.append("    ) attributes {convention = #firrtl<convention scalarized>} {\n")
        sb.append("      %one = firrtl.constant 1 : !firrtl.uint<1>\n")
        for i <- 0 until 47 do
          sb.append(
            s"""      "firrtl.assert"(%clock, %a$i, %one) <{eventControl = 0 : i32, isConcurrent = false, message = "a$i fail", name = "a$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
               |""".stripMargin
          )
        sb.append(
          "      %catom = \"firrtl.int.ltl.clocked_atom\"(%cov0, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>\n"
        )
        sb.append("      firrtl.int.verif.cover %catom {label = \"cov0\"} : !firrtl.uint<1>\n")
        sb.append("    }\n  }\n}\n")
        val mod     = summon[MlirModuleApi].moduleCreateParse(sb.toString())
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(s"FameCodec=$codecCase".stringAttrGet).arrayAttrGet
        )
        lowerToTs(mod, "Tel48BTop")

      def readU64(res: Map[String, Vector[Boolean]], cycle: Int): BigInt =
        var v = BigInt(0)
        for b <- 0 until 64 do if res(s"telemetry_clock_flit[$b]")(cycle) then v = v.setBit(b)
        v

      def quiet(ready: Boolean, reset: Boolean = false): Map[String, Boolean] =
        (0 until 47).map(i => s"a$i" -> true).toMap ++ Map(
          "reset"                   -> reset,
          "fame_monitor_init_reset" -> reset,
          "cov0"                    -> false,
          "telemetry_clock_ready"   -> ready
        )

      for codecName <- Seq(ZeroSkipRleCodec.caseName, SparseChunkCodec.caseName) do
        withContext:
          val ts        = build48EventTs(codecName)
          // Case 1: event 46 on cyc 1 (ready=0) AND cyc 2 (ready=1) -> MUST emit TWO transfers (cyc 2 AND cyc 3)!
          val resRepeat = simTrace(
            ts,
            Seq(
              quiet(ready = true, reset = true),
              quiet(ready = false) + ("a46" -> false),
              quiet(ready = true) + ("a46"  -> false),
              quiet(ready = true),
              quiet(ready = true)
            )
          )
          assert(resRepeat("telemetry_clock_valid")(1))
          assert(resRepeat("telemetry_clock_valid")(2))
          assert(resRepeat("telemetry_clock_valid")(3))
          assert(!resRepeat("telemetry_clock_valid")(4))

          // Case 2: stalled payload stability — lower-priority `cov0` stalls on cyc 1 (ready=0), higher-priority
          // `a0` arrives on cyc 2 (ready=0): flit on cyc 2 MUST remain byte-identical to cyc 1, then drain both!
          val resStable = simTrace(
            ts,
            Seq(
              quiet(ready = true, reset = true),
              quiet(ready = false) + ("cov0" -> true),
              quiet(ready = false) + ("a0"   -> false),
              quiet(ready = true),
              quiet(ready = true),
              quiet(ready = true)
            )
          )
          assert(resStable("telemetry_clock_valid")(1) && resStable("telemetry_clock_valid")(2))
          assert(readU64(resStable, 2) == readU64(resStable, 1)) // MUST NOT mutate while stalled!
          assert(resStable("telemetry_clock_valid")(3) && readU64(resStable, 3) == readU64(resStable, 1))
          assert(resStable("telemetry_clock_valid")(4)) // `a0` drains cleanly on cyc 4!
          assert(!resStable("telemetry_clock_valid")(5))

      // Case 3: ZeroSkipRle with ready=1 always high — assert0+cov0 on cyc 1, cov0 again on cyc 2 -> BOTH covers drain!
      withContext:
        val ts  = build48EventTs(ZeroSkipRleCodec.caseName)
        val res = simTrace(
          ts,
          Seq(
            quiet(ready = true, reset = true),
            quiet(ready = true) + ("a0"   -> false, "cov0" -> true),
            quiet(ready = true) + ("cov0" -> true),
            quiet(ready = true),
            quiet(ready = true)
          )
        )
        assert(res("telemetry_clock_valid")(1) && ((readU64(res, 1) >> 62) & 3).toInt == 1) // cyc 1: assert
        assert(res("telemetry_clock_valid")(2) && ((readU64(res, 2) >> 62) & 3).toInt == 2) // cyc 2: 1st cover
        assert(res("telemetry_clock_valid")(3) && ((readU64(res, 3) >> 62) & 3).toInt == 2) // cyc 3: 2nd cover!
        assert(!res("telemetry_clock_valid")(4))

      // 18d. Provenance-checked `fame_monitor_init_reset` port collision safety (#7667531160):
      //      1) With ZERO verif ops, a user input named `fame_monitor_init_reset` MUST remain a normal FAME-1 sink channel!
      //      2) With LTL ops, `LtlSynthesisPass` MUST allocate a fresh `fame_monitor_init_reset_0` without hijacking user port!
      val collideNoVerifMlir =
        """module {
          |  firrtl.circuit "CollideNoVerif" {
          |    firrtl.module @CollideNoVerif(
          |      in %clock: !firrtl.clock,
          |      in %fame_monitor_init_reset: !firrtl.uint<1>,
          |      out %out: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      firrtl.matchingconnect %out, %fame_monitor_init_reset : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(collideNoVerifMlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val ir      = printIr(mod.getOperation)
        assert(ir.contains("fame_monitor_init_reset_sink_valid"))
        assert(ir.contains("fame_monitor_init_reset_sink_bits"))
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        val ts      = lowerToTs(mod, "CollideNoVerif")
        val res     = simTrace(
          ts,
          Seq(
            Map(
              "hostReset"                          -> true,
              "clockChannel_sink_valid"            -> true,
              "fame_monitor_init_reset_sink_valid" -> true,
              "fame_monitor_init_reset_sink_bits"  -> false,
              "out_source_ready"                   -> true
            ),
            Map(
              "hostReset"                          -> false,
              "clockChannel_sink_valid"            -> true,
              "fame_monitor_init_reset_sink_valid" -> true,
              "fame_monitor_init_reset_sink_bits"  -> true,
              "out_source_ready"                   -> true
            ),
            Map(
              "hostReset"                          -> false,
              "clockChannel_sink_valid"            -> true,
              "fame_monitor_init_reset_sink_valid" -> true,
              "fame_monitor_init_reset_sink_bits"  -> false,
              "out_source_ready"                   -> true
            ),
            Map(
              "hostReset"                          -> false,
              "clockChannel_sink_valid"            -> true,
              "fame_monitor_init_reset_sink_valid" -> true,
              "fame_monitor_init_reset_sink_bits"  -> true,
              "out_source_ready"                   -> true
            )
          )
        )
        assert(res("out_source_bits") == Vector(false, true, false, true))

      val collideWithLtlMlir =
        """module {
          |  firrtl.circuit "CollideWithLtl" {
          |    firrtl.module @CollideWithLtl(
          |      in %clock: !firrtl.clock,
          |      in %fame_monitor_init_reset: !firrtl.uint<1>,
          |      out %out: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      firrtl.matchingconnect %out, %fame_monitor_init_reset : !firrtl.uint<1>
          |      %a = "firrtl.int.ltl.clocked_atom"(%fame_monitor_init_reset, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %a {label = "chk"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(collideWithLtlMlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val ir  = printIr(mod.getOperation)
        // User's `fame_monitor_init_reset` MUST remain a normal sink channel; pass-allocated `fame_monitor_init_reset_0` goes to hostReset!
        assert(ir.contains("fame_monitor_init_reset_sink_valid"))
        assert(!ir.contains("fame_monitor_init_reset_0_sink_valid"))

    test("19. Regression (#7668238717): FAME-1 post-reset cycle-0, negedge rejection, & Telemetry reset provenance"):
      // 19a. Single-clock FAME-1 post-reset cycle-0 MUST NOT accept/advance on `sink_valid == 0`!
      //      For `a |=> b`, driving `a_sink_valid = b_sink_valid = 0, a_sink_bits = 1` on cycle 1 after `hostReset`
      //      MUST keep `a_sink_ready = 0` and `clockChannel_sink_ready = 0` and emit ZERO spurious failures!
      val fame1Cyc0Mlir =
        """module {
          |  firrtl.circuit "Fame1Cyc0" {
          |    firrtl.module @Fame1Cyc0(
          |      in %clock: !firrtl.clock,
          |      in %a: !firrtl.uint<1>,
          |      in %b: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |      %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %d1 = "firrtl.int.ltl.clocked_delay"(%c1, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %cat = firrtl.int.ltl.concat %aa, %d1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |      %ant = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %imp = firrtl.int.ltl.implication %ant, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %imp {label = "a_nonov_b"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod    = summon[MlirModuleApi].moduleCreateParse(fame1Cyc0Mlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            codecCase = ZeroSkipRleCodec.caseName,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val ir     = printIr(mod.getOperation)
        // Resetless top MUST still async-reset ALL Telemetry codec registers via `fame_monitor_init_reset` -> `hostReset`!
        assert(!ir.contains("fame_monitor_init_reset_sink_valid"))
        val rleBlk = ir.substring(ir.indexOf("firrtl.module @FameTelemetrySlot_clock_ZeroSkipRle("))
        val rleEnd = rleBlk.indexOf("\n  }\n")
        assert(!rleBlk.substring(0, rleEnd).contains("firrtl.reg "))
        assert(rleBlk.substring(0, rleEnd).contains("firrtl.asAsyncReset"))
        assert(rleBlk.substring(0, rleEnd).contains("firrtl.regreset"))

        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        val ts      = lowerToTs(mod, "Fame1Cyc0")
        def tick(
          hostReset: Boolean = false,
          aV:        Boolean = false,
          aB:        Boolean = false,
          bV:        Boolean = false,
          bB:        Boolean = false
        ):                                       Map[String, Boolean] = Map(
          "hostReset"                                       -> hostReset,
          "clockChannel_sink_valid"                         -> true,
          "a_sink_valid"                                    -> aV,
          "a_sink_bits"                                     -> aB,
          "b_sink_valid"                                    -> bV,
          "b_sink_bits"                                     -> bB,
          "telemetry_clock_source_ready"                    -> true,
          "telemetry_clock_sink_valid"                      -> true,
          "telemetry_clock_sink_bits_telemetry_clock_ready" -> true,
          "telemetry_clock_sink_bits_telemetry_clock_token" -> true
        )
        val res     = simTrace(
          ts,
          Seq(
            tick(hostReset = true),
            // Cycle 1 after hostReset: invalid sink payloads with a=1! MUST NOT advance target or fire a_sink_ready!
            tick(aV = false, aB = true, bV = false, bB = false),
            // Cycle 2: first real token (a=0, b=0) -> accepted, NO failure!
            tick(aV = true, aB = false, bV = true, bB = false),
            // Cycle 3: second real token (a=1, b=0) -> accepted, arms a |=> b
            tick(aV = true, aB = true, bV = true, bB = false),
            // Cycle 4: third real token (a=0, b=0) -> genuine failure!
            tick(aV = true, aB = false, bV = true, bB = false)
          )
        )
        // Cycle 0 (`hostReset=1`) & Cycle 1 (`a_sink_valid=0`): target clock gate CE MUST be 0 (NO target edge!),
        // sink_ready MUST be 0, and telemetry_clock_source_valid MUST be 0!
        assert(!res("bb:clock_buffer.CE")(0) && !res("bb:clock_buffer.CE")(1))
        assert(!res("a_sink_ready")(1) && !res("b_sink_ready")(1) && !res("clockChannel_sink_ready")(1))
        assert(!res("telemetry_clock_source_valid")(1))
        // Cycles 2..4 (`a_sink_valid=1, b_sink_valid=1`): target clock gate CE == 1, sinks accepted, cyc-4 failure emitted!
        assert(res("bb:clock_buffer.CE")(2) && res("bb:clock_buffer.CE")(3) && res("bb:clock_buffer.CE")(4))
        assert(res("a_sink_ready")(2) && res("b_sink_ready")(2) && res("clockChannel_sink_ready")(2))
        assert(res("telemetry_clock_source_valid")(4) && res("telemetry_clock_source_bits_telemetry_clock_valid")(4))

      // 19b. FAME-1 preflight MUST reject falling-edge (`negedge`) target monitors & registers with ZERO IR mutation!
      val negLtlMlir =
        """module {
          |  firrtl.circuit "NegLtl" {
          |    firrtl.module @NegLtl(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |      %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 1 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %aa {label = "neg_chk"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod   = summon[MlirModuleApi].moduleCreateParse(negLtlMlir)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val preIr = printIr(mod.getOperation)
        val threw =
          try
            new Fame1TransformPass().runStandalone(mod.getOperation)
            false
          catch
            case e: Throwable =>
              def hasMsg(t: Throwable): Boolean =
                t != null && (Option(t.getMessage).exists(_.contains("Fame1TransformPass")) || hasMsg(t.getCause))
              hasMsg(e)
        assert(threw)
        assert(printIr(mod.getOperation) == preIr)

      // 19c. Telemetry MUST NEVER hijack an unrelated user input whose name contains "reset" (e.g. `reset_pending`)!
      val resetPendingMlir =
        """module {
          |  firrtl.circuit "ResetPendingTop" {
          |    firrtl.module @ResetPendingTop(
          |      in %clock: !firrtl.clock,
          |      in %reset_pending: !firrtl.uint<1>,
          |      in %reset: !firrtl.uint<1>,
          |      in %a: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %one = firrtl.constant 1 : !firrtl.uint<1>
          |      "firrtl.assert"(%clock, %a, %one) <{eventControl = 0 : i32, isConcurrent = false, message = "a fail", name = "a_chk"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(resetPendingMlir)
        new SignalExtractPass(defaultFlitWidth = 64).runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet).arrayAttrGet
        )
        val ts      = lowerToTs(mod, "ResetPendingTop")
        val res     = simTrace(
          ts,
          Seq(
            Map(
              "fame_monitor_init_reset" -> true,
              "reset_pending"           -> false,
              "reset"                   -> true,
              "a"                       -> true,
              "telemetry_clock_ready"   -> true
            ),
            // Asserting `reset_pending = 1` while `a = 0` MUST still emit the assertion telemetry flit!
            Map(
              "fame_monitor_init_reset" -> false,
              "reset_pending"           -> true,
              "reset"                   -> false,
              "a"                       -> false,
              "telemetry_clock_ready"   -> true
            )
          )
        )
        assert(!res("telemetry_clock_valid")(0))
        assert(res("telemetry_clock_valid")(1))
        assert(!res("telemetry_clock_flit[63]")(1) && res("telemetry_clock_flit[62]")(1)) // kind == 1 (Assert)!

    test("20. Regression (#7668649396): FAME-1 overlapping clock prefixes & multi-clock inactive sink hold invariance"):
      // 20a. Overlapping clock names `clk, clk_aux`: telemetry & ordinary port prefix resolution MUST use exact / longest
      //      clock domain (`clk_aux`), NEVER moving `telemetry_clk_aux` onto `clk`!
      val prefixClksMlir =
        """module {
          |  firrtl.circuit "PrefixClks" {
          |    firrtl.module @PrefixClks(
          |      in %clk: !firrtl.clock,
          |      in %clk_aux: !firrtl.clock,
          |      in %clk_aux_sig: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %zero = firrtl.constant 0 : !firrtl.uint<1>
          |      %a0 = "firrtl.int.ltl.clocked_atom"(%zero, %clk_aux) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %a0 {label = "aux_always_fail"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(prefixClksMlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            codecCase = ZeroSkipRleCodec.caseName,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.channels.exists(c => c.name == "telemetry_clk_aux_source" && c.clockDomain == "clk_aux"))
        assert(om.channels.exists(c => c.name == "telemetry_clk_aux_sink" && c.clockDomain == "clk_aux"))
        assert(om.channels.exists(c => c.name == "clk_aux_sig_sink" && c.clockDomain == "clk_aux"))
        assert(!om.channels.exists(_.name.startsWith("telemetry_clk_source")))

        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        val ts  = lowerToTs(mod, "PrefixClks")
        def pTick(
          hostReset: Boolean = false,
          tokClk:    Boolean = false,
          tokAux:    Boolean = false
        ):                                           Map[String, Boolean] = Map(
          "hostReset"                                           -> hostReset,
          "clockChannel_sink_valid"                             -> true,
          "clockChannel_sink_bits_clk"                          -> tokClk,
          "clockChannel_sink_bits_clk_aux"                      -> tokAux,
          "clk_aux_sig_sink_valid"                              -> true,
          "clk_aux_sig_sink_bits"                               -> false,
          "telemetry_clk_aux_source_ready"                      -> true,
          "telemetry_clk_aux_sink_valid"                        -> true,
          "telemetry_clk_aux_sink_bits_telemetry_clk_aux_ready" -> true,
          "telemetry_clk_aux_sink_bits_telemetry_clk_aux_token" -> true
        )
        val res = simTrace(
          ts,
          Seq(
            pTick(hostReset = true),
            // Bootstrap clock token: enable clk_aux only for step 1!
            pTick(tokClk = false, tokAux = true),
            // Step 1 (clk_aux enabled): MUST emit failure packet #1 (`source_valid = 1`), lookahead enables clk_aux for step 2!
            pTick(tokClk = false, tokAux = true),
            // Step 2 (clk_aux enabled): MUST emit failure packet #2 (`source_valid = 1`), lookahead enables clk only for step 3!
            pTick(tokClk = true, tokAux = false),
            // Step 3 (clk enabled, clk_aux disabled): MUST emit ZERO packets (`source_valid = 0`)!
            pTick(tokClk = true, tokAux = false)
          )
        )
        assert(res("telemetry_clk_aux_source_valid")(2))
        assert(res("telemetry_clk_aux_source_valid")(3))
        assert(!res("telemetry_clk_aux_source_valid")(4))

      // 20b. Disjoint clocks `clk, aux` both sampling `clk_ok0`: when `clk` is inactive (`clk_ok0_sink_ready == 0`,
      //      `clk_ok0_sink_valid == 0`), varying unaccepted invalid `clk_ok0_sink_bits` MUST NEVER alter `aux` trace!
      val crossDomMlir =
        """module {
          |  firrtl.circuit "CrossDomHold" {
          |    firrtl.module @CrossDomHold(
          |      in %clk: !firrtl.clock,
          |      in %aux: !firrtl.clock,
          |      in %clk_ok0: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %ac = "firrtl.int.ltl.clocked_atom"(%clk_ok0, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %aa = "firrtl.int.ltl.clocked_atom"(%clk_ok0, %aux) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %ac {label = "chk_clk"} : !firrtl.uint<1>
          |      firrtl.int.verif.assert %aa {label = "chk_aux"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod     = summon[MlirModuleApi].moduleCreateParse(crossDomMlir)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            codecCase = ZeroSkipRleCodec.caseName,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        val ts      = lowerToTs(mod, "CrossDomHold")
        def cTick(
          hostReset: Boolean = false,
          tokClk:    Boolean = false,
          tokAux:    Boolean = false,
          okV:       Boolean = false,
          okB:       Boolean = false
        ):                                   Map[String, Boolean] = Map(
          "hostReset"                                   -> hostReset,
          "clockChannel_sink_valid"                     -> true,
          "clockChannel_sink_bits_clk"                  -> tokClk,
          "clockChannel_sink_bits_aux"                  -> tokAux,
          "clk_ok0_sink_valid"                          -> okV,
          "clk_ok0_sink_bits"                           -> okB,
          "telemetry_clk_source_ready"                  -> true,
          "telemetry_clk_sink_valid"                    -> true,
          "telemetry_clk_sink_bits_telemetry_clk_ready" -> true,
          "telemetry_clk_sink_bits_telemetry_clk_token" -> true,
          "telemetry_aux_source_ready"                  -> true,
          "telemetry_aux_sink_valid"                    -> true,
          "telemetry_aux_sink_bits_telemetry_aux_ready" -> true,
          "telemetry_aux_sink_bits_telemetry_aux_token" -> true
        )

        def runWrapper(invStep2: Boolean, invStep3: Boolean): Map[String, Vector[Boolean]] =
          simTrace(
            ts,
            Seq(
              cTick(hostReset = true),
              // Bootstrap: enable BOTH clk and aux for step 1
              cTick(tokClk = true, tokAux = true),
              // Step 1 (both active): accept `clk_ok0 = 1`; next step enables ONLY `aux`!
              cTick(tokClk = false, tokAux = true, okV = true, okB = true),
              // Step 2 (aux-only): `clk_ok0_sink_valid = 0` with unaccepted invalid `invStep2`!
              cTick(tokClk = false, tokAux = true, okV = false, okB = invStep2),
              // Step 3 (aux-only): `clk_ok0_sink_valid = 0` with swapped invalid `invStep3`; next step enables BOTH!
              cTick(tokClk = true, tokAux = true, okV = false, okB = invStep3),
              // Step 4 (both active, `clk_ok0_sink_valid = 0`): MUST stall!
              cTick(tokClk = true, tokAux = true, okV = false, okB = false)
            )
          )

        val resA = runWrapper(invStep2 = true, invStep3 = false)
        val resB = runWrapper(invStep2 = false, invStep3 = true)

        // Step 1 accepted `clk_ok0 = 1`; Steps 2 & 3 (`aux`-only) MUST have `clk_ok0_sink_ready = 0`,
        // `telemetry_aux_source_valid = 1`, ZERO `aux` failure flit, and 100% IDENTICAL outputs on both wrappers!
        assert(resA("clk_ok0_sink_ready")(2) && !resA("clk_ok0_sink_ready")(3) && !resA("clk_ok0_sink_ready")(4))
        assert(resA("telemetry_aux_source_valid")(3) && resA("telemetry_aux_source_valid")(4))
        assert(!resA("telemetry_aux_source_bits_telemetry_aux_valid")(3))
        assert(!resA("telemetry_aux_source_bits_telemetry_aux_valid")(4))
        assert(resA == resB)
        // Step 4 (both clocks active with `clk_ok0_sink_valid = 0`) stalls cleanly!
        assert(!resA("clockChannel_sink_ready")(5) && !resA("telemetry_aux_source_valid")(5))

    test(
      "21. Regression (#7668783851/#7668971063): Syntheke EmuWrap slot init-reset & flipped-subfield hold, output-clock alias, and reserved transport names"
    ):
      // Helper: lowers a single-clock FAME-1 circuit to a bit-accurate `BooleanTransitionSystem` while honoring
      // `@AbstractClockGate.CE` on all target & codec registers across multi-host-cycle stalls (`CE == 0`)!
      def lowerSingleClockFame1WithExactGate(
        mod:     MlirModule,
        topName: String
      )(
        using Arena,
        Context
      ): BooleanTransitionSystem =
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        GoldenGatePipeline.lowerProbesForFpga(circuit)
        val opts    = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm1     = summon[PassManagerApi].passManagerCreate
        try
          pm1.enableVerifier(true)
          require(pm1.preprocessTransforms(opts).succeeded, "preprocessTransforms failed")
          require(pm1.chirrtlToLowFIRRTL(opts).succeeded, "chirrtlToLowFIRRTL failed")
          require(pm1.runOnOp(mod.getOperation).succeeded, "LowFIRRTL lowering failed")
        finally pm1.destroy()

        // At LowFIRRTL, `instance_choice` is resolved to plain `firrtl.instance`; thread `AbstractClockGate.CE`
        // down to every target/monitor/slot/codec `firrtl.module` as synchronous enable on `reg`/`regreset`!
        val loc     = FirrtlIrUtils.unknownLoc
        val u1      = 1.getUInt
        val graph   = InstanceGraph.build(circuit)
        val topMod  = graph.moduleByName(topName)
        val topBody = FirrtlIrUtils.moduleBody(topMod)
        val cgInst  = FirrtlIrUtils
          .opsIn(topBody)
          .find(op =>
            op.getName.str == "firrtl.instance" &&
              op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue ==
              Fame1TransformPass.AbstractClockGateName
          )
          .get
        val cePort  = FirrtlIrUtils.readInstancePorts(cgInst).find(_.name == "CE").get
        val cePtr   = org.llvm.mlir.MlirValue.ptr(cgInst.getResult(cePort.index.toLong).segment).address
        val rootCe  = FirrtlIrUtils
          .opsIn(topBody)
          .collectFirst {
            case op
                if (op.getName.str == "firrtl.connect" || op.getName.str == "firrtl.matchingconnect") &&
                  org.llvm.mlir.MlirValue.ptr(op.getOperand(0).segment).address == cePtr =>
              op.getOperand(1)
          }
          .get

        val cePortValByMod = scala.collection.mutable.HashMap.empty[String, org.llvm.mlir.scalalib.capi.ir.Value]
        for
          mOp <- FirrtlIrUtils.allModules(circuit)
          if mOp.getName.str == "firrtl.module" && FirrtlIrUtils.moduleName(mOp) != topName
        do
          val mName   = FirrtlIrUtils.moduleName(mOp)
          val ceArg   = FirrtlIrUtils.appendPortToModule(
            mOp,
            "_fame_sim_ce",
            u1,
            org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.In,
            loc
          )
          cePortValByMod(mName) = ceArg
          val mBody   = FirrtlIrUtils.moduleBody(mOp)
          val regPtrs = FirrtlIrUtils
            .walkPreOrder(mOp)
            .filter(op => op.getName.str == "firrtl.reg" || op.getName.str == "firrtl.regreset")
            .map(op => org.llvm.mlir.MlirValue.ptr(op.getResult(0).segment).address)
            .toSet
          val conns   = FirrtlIrUtils.walkPreOrder(mOp).filter { op =>
            (op.getName.str == "firrtl.connect" || op.getName.str == "firrtl.matchingconnect") &&
            regPtrs.contains(org.llvm.mlir.MlirValue.ptr(op.getOperand(0).segment).address)
          }
          for c <- conns do
            val dst   = c.getOperand(0)
            val src   = c.getOperand(1)
            val gated = FirrtlIrUtils.emitMux(c.getBlock, ceArg, src, dst, loc, before = Some(c))
            FirrtlIrUtils.emitConnect(c.getBlock, dst, gated, loc, before = Some(c))
            c.removeFromParent()
            c.destroy()

        for mOp <- FirrtlIrUtils.allModules(circuit) if mOp.getName.str == "firrtl.module" do
          val mName = FirrtlIrUtils.moduleName(mOp)
          val myCe  = if mName == topName then rootCe else cePortValByMod(mName)
          val mBody = FirrtlIrUtils.moduleBody(mOp)
          val insts = FirrtlIrUtils.opsIn(mBody).filter { op =>
            op.getName.str == "firrtl.instance" &&
            cePortValByMod.contains(op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue)
          }
          for iOp <- insts do
            val oldN    = iOp.getNumResults.toInt
            val rebuilt = FirrtlIrUtils.rebuildInstanceWithAppendedPorts(
              iOp,
              Seq(("_fame_sim_ce", u1, org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.In))
            )
            FirrtlIrUtils.emitConnect(mBody, rebuilt.getResult(oldN.toLong), myCe, loc)

        val pm2 = summon[PassManagerApi].passManagerCreate
        try
          pm2.enableVerifier(true)
          require(pm2.lowFIRRTLToHW(opts, "test.fir").succeeded, "lowFIRRTLToHW failed")
          require(pm2.runOnOp(mod.getOperation).succeeded, "HW lowering failed")
        finally
          pm2.destroy()
          opts.destroy
        CirctHwIrExtractor.extract(mod, topName)

      // 21a. EmuWrap + NocDut + pre-placed FameTelemetrySlot under BOTH codecs:
      //      (i) pre-placed slot reset rewired to `fame_monitor_init_reset` (immune to invalid `reset_sink_bits`!),
      //      (ii) flipped `telemetry_source_bits_ready` captured on fire (no duplicate or dropped cover flit!),
      //      (iii) flipped `noc_source_bits_rxValid` captured on fire + cross-source `ccDeps` gating!
      val nocBridgeProto21 = FameTokenFlitProtocol("NoCFlit")
      val emuResolved21    = wrapper("FameEmuTop") {
        val clkDom  = FameClockDomain.Properties(freqRatioNum = 1, freqRatioDen = 1, mfmr = 1).declare
        val rstDom  = FameResetDomain.Properties(clock = clkDom, activeHigh = true).declare
        val dut     = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(NocDut)) {
          val clk = inward(FameClockProtocol).fixed(())
          val rst = inward(FameResetProtocol).fixed(())
          val noc =
            outward(nocBridgeProto21).fixed(FameTokenFlitEndpoint("NoCFlit", clkDom, flitWidth = 64, tokenCredits = 4))
          parameters(_ => Right(NocDutParam(64)))
          (clk, rst, noc)
        }
        val telSlot = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameTelemetrySlot)) {
          val clk       = inward(FameClockProtocol).fixed(())
          val rst       = inward(FameResetProtocol).fixed(())
          val telemetry = outward(FameTelemetryProtocol).fixed(FameTelemetryEndpoint(clkDom, flitWidth = 64))
          parameters(_ => Right(FameTelemetrySlotParam("telemetry_clock", clkDom.id.name, flitWidth = 64)))
          (clk, rst, telemetry)
        }
        val dutClk  = dut._1.boundary(clkDom)
        val dutRst  = dut._2.boundary(rstDom)
        val telClk  = telSlot._1.boundary(clkDom)
        val telRst  = telSlot._2.boundary(rstDom)
        val nocOut  = dut._3.boundary(FameTokenFlitEndpoint("NoCFlit", clkDom, flitWidth = 64, tokenCredits = 4))
        val telOut  = telSlot._3.boundary(FameTelemetryEndpoint(clkDom, flitWidth = 64))
        (dutClk, dutRst, telClk, telRst, nocOut, telOut)
      }.negotiate

      for codecCase <- Seq(SparseChunkCodec.caseName, ZeroSkipRleCodec.caseName) do
        withContext:
          val dutP    = NocDutParam(64)
          val slotP   = FameTelemetrySlotParam("telemetry_clock", "clock", 64)
          val mod     = buildModule(
            EmuWrap,
            dutP,
            extra = {
              NocDut.appendModule(dutP)
              FameTelemetrySlot.appendModule(slotP)
            }
          )
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          FameSynthekeBridgeExporter.exportToCircuit(
            circuit = circuit,
            resolved = emuResolved21,
            dutModuleName = NocDut.moduleName(dutP),
            slotTagByMod = Map(FameTelemetrySlot.moduleName(slotP) -> slotP)
          )
          GoldenGatePipeline.runPasses(
            mod.getOperation,
            GoldenGateConfig(
              platform = TargetPlatform.Simulation,
              codecCase = codecCase,
              enableStateSnapshot = false,
              fame1Transform = true
            )
          )
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(
              s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
              s"${FameCompressionCodec.OptionName}=$codecCase".stringAttrGet
            ).arrayAttrGet
          )
          val ts      = lowerSingleClockFame1WithExactGate(mod, EmuWrap.moduleName(dutP))

          def readFlit64(res: Map[String, Vector[Boolean]], cyc: Int): Long =
            var v = 0L
            for b <- 0 until 64 do if res.get(s"telemetry_source_bits_flit[$b]").exists(_(cyc)) then v |= (1L << b)
            v

          def eTick(
            hostReset: Boolean = false,
            clkV:      Boolean = true,
            rstV:      Boolean = true,
            rstB:      Boolean = false,
            nocReady:  Boolean = true,
            rxValid:   Boolean = false,
            telOuterR: Boolean = true,
            telInnerR: Boolean = true
          ):                   Map[String, Boolean] = Map(
            "hostReset"                   -> hostReset,
            "clockChannel_sink_valid"     -> clkV,
            "reset_sink_valid"            -> rstV,
            "reset_sink_bits"             -> rstB,
            "noc_source_ready"            -> nocReady,
            "noc_source_bits_rxValid"     -> rxValid,
            "noc_source_bits_rxToken"     -> true,
            "telemetry_source_ready"      -> telOuterR,
            "telemetry_source_bits_ready" -> telInnerR,
            "telemetry_source_bits_token" -> true
          )

          // (i) Item 3 reproducer: hold 1 `noc_rx_beat` cover with inner ready=0; stall `reset_sink_valid=0` for 1 host
          //     cycle with `reset_sink_bits = 0` vs `1`; resume with `reset=0, innerReady=1`: BOTH emit exact cover flit!
          def runInvalidResetPulse(invRstBit: Boolean) =
            simTrace(
              ts,
              Seq(
                eTick(hostReset = true),
                eTick(rstB = true),                       // normal target reset step
                eTick(rxValid = true, telInnerR = false), // fire cover + print, hold in codec (`innerReady = 0`)
                eTick(
                  rstV = false,
                  rstB = invRstBit
                ),                                        // target stopped (`reset_sink_valid=0`), invalid `reset_sink_bits`!
                eTick(rxValid = false, telInnerR = true) // resume with valid `reset = 0` -> must emit held cover!
              )
            )
          val rstA                                     = runInvalidResetPulse(false)
          val rstB                                     = runInvalidResetPulse(true)
          val expCoverFlit                             = if codecCase == SparseChunkCodec.caseName then 0x4000000000000002L else 0x8000000000000001L
          val expCoverDelta1                           = expCoverFlit | (1L << 46) // 1 idle target step (`eTick(rstB = true)`) before cover!
          assert(!rstA("reset_sink_ready")(3) && !rstB("reset_sink_ready")(3))
          assert(rstA("telemetry_source_bits_valid")(4) && rstB("telemetry_source_bits_valid")(4))
          assert(readFlit64(rstA, 4) == expCoverDelta1 && readFlit64(rstB, 4) == expCoverDelta1)

          // (ii) Item 4 reproducer A: fire `noc` + `telemetry` with `clockChannel_sink_valid = 0` and `innerReady = 1`;
          //      on next host cycle finish target step (`clkV = 1, telOuterR = 0`) while toggling `innerReady = 1` vs `0`;
          //      on following idle step NEITHER copy may repeat `expCoverFlit`!
          def runPostFireInnerReady(postFireReady: Boolean) =
            simTrace(
              ts,
              Seq(
                eTick(hostReset = true),
                eTick(clkV = false, rxValid = true, telInnerR = true),                            // cyc 1: both sources fire (`clkV=0`)
                eTick(clkV = true, rxValid = true, telOuterR = false, telInnerR = postFireReady), // cyc 2: finish tick
                eTick(clkV = true, rxValid = false, telOuterR = true, telInnerR = true) // cyc 3: next step
              )
            )
          val rdy1                                          = runPostFireInnerReady(true)
          val rdy0                                          = runPostFireInnerReady(false)
          assert(rdy1("telemetry_source_bits_valid")(1) && readFlit64(rdy1, 1) == expCoverFlit)
          assert(!rdy1("telemetry_source_valid")(2) && !rdy0("telemetry_source_valid")(2))
          assert(readFlit64(rdy0, 3) != expCoverFlit) // MUST NOT repeat the already-accepted cover flit!
          assert(rdy1("telemetry_source_bits_valid")(3) == rdy0("telemetry_source_bits_valid")(3))
          assert(readFlit64(rdy1, 3) == readFlit64(rdy0, 3))

          // Reversed inner ready (`0` on transfer, `1` only after firing): MUST retain held cover and emit it on cyc 3!
          val rdyRev = simTrace(
            ts,
            Seq(
              eTick(hostReset = true),
              eTick(clkV = false, rxValid = true, telInnerR = false), // cyc 1: fires with `innerReady = 0`
              eTick(
                clkV = true,
                rxValid = true,
                telOuterR = false,
                telInnerR = true
              ),                                                      // cyc 2: post-fire `innerReady = 1` ignored!
              eTick(clkV = true, rxValid = false, telOuterR = true, telInnerR = true) // cyc 3: MUST deliver held cover!
            )
          )
          assert(rdyRev("telemetry_source_bits_valid")(3) && readFlit64(rdyRev, 3) == expCoverFlit)

          // (iii) Item 4 reproducer B: post-fire `noc_source_bits_rxValid` toggle while `telemetry_source_valid && !ready`
          val rxHold = simTrace(
            ts,
            Seq(
              eTick(hostReset = true),
              eTick(
                clkV = false,
                nocReady = true,
                rxValid = true,
                telOuterR = false
              ), // cyc 1: noc fires, telemetry stalled
              eTick(
                clkV = false,
                nocReady = false,
                rxValid = false,
                telOuterR = false
              ) // cyc 2: rxValid flips 1->0 post-fire!
            )
          )
          assert(rxHold("telemetry_source_valid")(1) && rxHold("telemetry_source_valid")(2))
          assert(rxHold("telemetry_source_bits_valid")(1) && rxHold("telemetry_source_bits_valid")(2))
          assert(readFlit64(rxHold, 1) == expCoverFlit && readFlit64(rxHold, 2) == expCoverFlit)

      // 21b. Transparent top output clock alias (`firrtl.connect %alias, %clock`) resolves cleanly in LTL/Telemetry,
      //      and Fame1TransformPass explicitly rejects top-level output Clock ports instead of silently dropping them!
      val outClockAliasMlir =
        """module {
          |  firrtl.circuit "OutClkAliasTop" {
          |    firrtl.module @OutClkAliasTop(
          |      in %clock: !firrtl.clock,
          |      in %a: !firrtl.uint<1>,
          |      out %alias: !firrtl.clock
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      firrtl.connect %alias, %clock : !firrtl.clock
          |      %v = "firrtl.int.ltl.clocked_atom"(%a, %alias) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %v {label = "ok"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(outClockAliasMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(platform = TargetPlatform.Simulation, enableStateSnapshot = false, fame1Transform = false)
        )
        assert(res.om.ltlMonitors.exists(m => m.label == "ok" && m.clockDomain == "clock"))
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(outClockAliasMlir)
        intercept[Exception]:
          GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(platform = TargetPlatform.Simulation, enableStateSnapshot = false, fame1Transform = true)
          )

      // 21c. Reserved transport names (`fame_mem_drain_en`, `fame_mem_drain_we`, `clockChannel`) compile cleanly
      //      without dropping user ports or colliding with generated wrapper channels!
      val reservedNamesMlir =
        """module {
          |  firrtl.circuit "ReservedNamesTop" {
          |    firrtl.module @ReservedNamesTop(
          |      in %clock: !firrtl.clock,
          |      in %fame_mem_drain_en: !firrtl.uint<1>,
          |      in %fame_mem_drain_we: !firrtl.uint<1>,
          |      in %clockChannel: !firrtl.uint<1>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %a1 = "firrtl.int.ltl.clocked_atom"(%fame_mem_drain_en, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %a2 = "firrtl.int.ltl.clocked_atom"(%fame_mem_drain_we, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %a3 = "firrtl.int.ltl.clocked_atom"(%clockChannel, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %a1 {label = "chk_drain_en"} : !firrtl.uint<1>
          |      firrtl.int.verif.assert %a2 {label = "chk_drain_we"} : !firrtl.uint<1>
          |      firrtl.int.verif.assert %a3 {label = "chk_clk_ch"} : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(reservedNamesMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(platform = TargetPlatform.Simulation, enableStateSnapshot = false, fame1Transform = true)
        )
        assert(res.verilog.contains("fame_mem_drain_en_sink_valid"))
        assert(res.verilog.contains("fame_mem_drain_we_sink_valid"))
        assert(res.verilog.contains("clockChannel_sink_bits"))
        assert(res.verilog.contains("clockChannel_0_sink_ready"))

    test(
      "22. Regression (#7669764547): aggregate wrapper flipped-input ccDeps, cyclic source rejection, and multi-clock cross-source hold & transfer completion"
    ):
      // 22a. Aggregate wrapper connect in LtlSynthesisPass preserves reverse dependency `p.f := q.r` AND `assert(q.r)`
      //      in BOTH `p, q` and `q, p` declaration orders (no premature `p` transfer or false failure on wait step)!
      for pqOrder <- Seq(true, false) do
        val portDecls =
          if pqOrder then """      out %p: !firrtl.bundle<f: uint<1>, r flip: uint<1>>,
                            |      out %q: !firrtl.bundle<f: uint<1>, r flip: uint<1>>""".stripMargin
          else """      out %q: !firrtl.bundle<f: uint<1>, r flip: uint<1>>,
                |      out %p: !firrtl.bundle<f: uint<1>, r flip: uint<1>>""".stripMargin
        val mlir22a   =
          s"""module {
             |  firrtl.circuit "AggFlipLtl" {
             |    firrtl.module @AggFlipLtl(
             |      in %clk: !firrtl.clock,
             |$portDecls
             |    ) attributes {convention = #firrtl<convention scalarized>} {
             |      %z = firrtl.constant 0 : !firrtl.uint<1>
             |      %pf = firrtl.subfield %p[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      %qf = firrtl.subfield %q[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      %qr = firrtl.subfield %q[r] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      firrtl.matchingconnect %pf, %qr : !firrtl.uint<1>
             |      firrtl.matchingconnect %qf, %z : !firrtl.uint<1>
             |      %a = "firrtl.int.ltl.clocked_atom"(%qr, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
             |      firrtl.int.verif.assert %a {label = "qr_ok"} : !firrtl.uint<1>
             |    }
             |  }
             |}
             |""".stripMargin
        withContext:
          val mod     = summon[MlirModuleApi].moduleCreateParse(mlir22a)
          GoldenGatePipeline.runPasses(
            mod.getOperation,
            GoldenGateConfig(
              platform = TargetPlatform.Simulation,
              codecCase = ZeroSkipRleCodec.caseName,
              enableStateSnapshot = false,
              fame1Transform = true
            )
          )
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(
              s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
              s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
            ).arrayAttrGet
          )
          val ts      = lowerToTs(mod, "AggFlipLtl")
          def tick(
            hostReset: Boolean = false,
            qReady:    Boolean = true,
            qrBit:     Boolean = true
          ):                                   Map[String, Boolean] = Map(
            "hostReset"                                   -> hostReset,
            "clockChannel_sink_valid"                     -> true,
            "p_source_ready"                              -> true,
            "p_source_bits_r"                             -> false,
            "q_source_ready"                              -> qReady,
            "q_source_bits_r"                             -> qrBit,
            "telemetry_clk_source_ready"                  -> true,
            "telemetry_clk_sink_valid"                    -> true,
            "telemetry_clk_sink_bits_telemetry_clk_ready" -> true,
            "telemetry_clk_sink_bits_telemetry_clk_token" -> true
          )

          // Wait step (`qReady = 0`, `qrBit = 0` vs `1`) -> Commit step (`qReady = 1`, `qrBit = 1`):
          val copyA = simTrace(
            ts,
            Seq(
              tick(hostReset = true),
              tick(qReady = true, qrBit = true),
              tick(qReady = false, qrBit = false),
              tick(qReady = true, qrBit = true)
            )
          )
          val copyB = simTrace(
            ts,
            Seq(
              tick(hostReset = true),
              tick(qReady = true, qrBit = true),
              tick(qReady = false, qrBit = true),
              tick(qReady = true, qrBit = true)
            )
          )

          // Wait step (index 2): BOTH `p_source_valid` and `telemetry_clk_source_valid` MUST stay 0!
          assert(!copyA("p_source_valid")(2) && !copyB("p_source_valid")(2))
          assert(!copyA("telemetry_clk_source_valid")(2) && !copyB("telemetry_clk_source_valid")(2))
          assert(!copyA("clockChannel_sink_ready")(2) && !copyB("clockChannel_sink_ready")(2))
          // Commit step (index 3): BOTH `p_source` (`p.f == 1`) and `telemetry_clk_source` (`valid == 0`, 0 failures!) fire!
          assert(copyA("p_source_valid")(3) && copyB("p_source_valid")(3))
          assert(copyA("p_source_bits_f")(3) && copyB("p_source_bits_f")(3))
          assert(copyA("telemetry_clk_source_valid")(3) && copyB("telemetry_clk_source_valid")(3))
          assert(!copyA("telemetry_clk_source_bits_telemetry_clk_valid")(3))
          assert(!copyB("telemetry_clk_source_bits_telemetry_clk_valid")(3))

      // 22b. Cyclic mutual cross-source dependency (`p.f := q.r`, `q.f := p.r`) is rejected in preflight with ZERO IR mutation!
      for pqOrder <- Seq(true, false) do
        val portDecls =
          if pqOrder then """      out %p: !firrtl.bundle<f: uint<1>, r flip: uint<1>>,
                            |      out %q: !firrtl.bundle<f: uint<1>, r flip: uint<1>>""".stripMargin
          else """      out %q: !firrtl.bundle<f: uint<1>, r flip: uint<1>>,
                |      out %p: !firrtl.bundle<f: uint<1>, r flip: uint<1>>""".stripMargin
        val mlir22b   =
          s"""module {
             |  firrtl.circuit "CyclicSrc" {
             |    firrtl.module @CyclicSrc(
             |      in %clk: !firrtl.clock,
             |$portDecls
             |    ) attributes {convention = #firrtl<convention scalarized>} {
             |      %pf = firrtl.subfield %p[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      %pr = firrtl.subfield %p[r] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      %qf = firrtl.subfield %q[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      %qr = firrtl.subfield %q[r] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
             |      firrtl.matchingconnect %pf, %qr : !firrtl.uint<1>
             |      firrtl.matchingconnect %qf, %pr : !firrtl.uint<1>
             |    }
             |  }
             |}
             |""".stripMargin
        withContext:
          val mod   = summon[MlirModuleApi].moduleCreateParse(mlir22b)
          val preIr = printIr(mod.getOperation)
          val threw =
            try
              new Fame1TransformPass().runStandalone(mod.getOperation)
              false
            catch
              case ex: Throwable =>
                ex.getMessage != null && ex.getMessage.contains("cyclic combinational dependency")
          assert(threw)
          assert(printIr(mod.getOperation) == preIr)

      // 22c. Multi-clock `clk_p.f := aux_q.r`, `aux_q.f := 0`: on `clk`-only steps after an active both-clocks step,
      //      `clk_p_source_valid` is 1 using the held `aux_q.r` (immune to invalid `aux_q.r` pins!), and completion
      //      stalls whenever `clk_p` has not actually transferred!
      val mlir22c =
        """module {
          |  firrtl.circuit "MultiClkRevSrc" {
          |    firrtl.module @MultiClkRevSrc(
          |      in %clk: !firrtl.clock,
          |      in %aux: !firrtl.clock,
          |      out %clk_p: !firrtl.bundle<f: uint<1>, r flip: uint<1>>,
          |      out %aux_q: !firrtl.bundle<f: uint<1>, r flip: uint<1>>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %z = firrtl.constant 0 : !firrtl.uint<1>
          |      %pf = firrtl.subfield %clk_p[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
          |      %qf = firrtl.subfield %aux_q[f] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
          |      %qr = firrtl.subfield %aux_q[r] : !firrtl.bundle<f: uint<1>, r flip: uint<1>>
          |      firrtl.matchingconnect %pf, %qr : !firrtl.uint<1>
          |      firrtl.matchingconnect %qf, %z : !firrtl.uint<1>
          |    }
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod                                    = summon[MlirModuleApi].moduleCreateParse(mlir22c)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        val circuit                                = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        val ts                                     = lowerToTs(mod, "MultiClkRevSrc")
        def mTick(
          hostReset: Boolean = false,
          tokClk:    Boolean = false,
          tokAux:    Boolean = false,
          pReady:    Boolean = true,
          qReady:    Boolean = true,
          qrBit:     Boolean = false
        ):                  Map[String, Boolean] = Map(
          "hostReset"                  -> hostReset,
          "clockChannel_sink_valid"    -> true,
          "clockChannel_sink_bits_clk" -> tokClk,
          "clockChannel_sink_bits_aux" -> tokAux,
          "clk_p_source_ready"         -> pReady,
          "clk_p_source_bits_r"        -> false,
          "aux_q_source_ready"         -> qReady,
          "aux_q_source_bits_r"        -> qrBit
        )
        def runMulti(inv1: Boolean, inv2: Boolean) =
          simTrace(
            ts,
            Seq(
              mTick(hostReset = true),
              mTick(tokClk = true, tokAux = true),                // cyc 1: bootstrap both clocks
              mTick(tokClk = true, tokAux = false, qrBit = true), // cyc 2: both active (`aux_q.r = 1`), next clk-only
              mTick(
                tokClk = true,
                tokAux = false,
                qReady = false,
                qrBit = inv1
              ),                                                  // cyc 3: clk-only step 1 (invalid `qrBit`)
              mTick(
                tokClk = true,
                tokAux = false,
                qReady = false,
                qrBit = inv2
              ),                                                  // cyc 4: clk-only step 2 (invalid `qrBit`)
              mTick(
                tokClk = true,
                tokAux = false,
                pReady = false,
                qReady = false,
                qrBit = false
              ) // cyc 5: `pReady=0` stalls!
            )
          )
        val mA                                     = runMulti(true, false)
        val mB                                     = runMulti(false, true)
        assert(mA("clk_p_source_valid")(3) && mA("clk_p_source_valid")(4))
        assert(mA("clockChannel_sink_ready")(3) && mA("clockChannel_sink_ready")(4))
        assert(mA("clk_p_source_bits_f")(3) && mA("clk_p_source_bits_f")(4))
        assert(mA == mB)
        assert(!mA("clockChannel_sink_ready")(5))
end GoldenGatePassSpec
