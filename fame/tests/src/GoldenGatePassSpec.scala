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
import org.llvm.circt.scalalib.dialect.firrtl.operation.{AssertApi, CircuitApi, PrintfApi, StopApi, given}
import org.llvm.mlir.scalalib.capi.ir.{
  Block,
  Context,
  ContextApi,
  Module as MlirModule,
  ModuleApi as MlirModuleApi,
  Operation,
  OperationApi,
  given
}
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
    val op = summon[PrintfApi].op(clock.refer, cond.refer, format, args.map(_.refer), name, FirrtlIrUtils.unknownLoc)
    op.operation.appendToBlock()
    op.operation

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
    val op = summon[StopApi].op(clock.refer, cond.refer, exitCode, name, FirrtlIrUtils.unknownLoc)
    op.operation.appendToBlock()
    op.operation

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
    val op = summon[AssertApi].op(
      clock.refer,
      predicate.refer,
      enable.refer,
      message,
      name,
      args.map(_.refer),
      false,
      0,
      FirrtlIrUtils.unknownLoc
    )
    op.operation.appendToBlock()
    op.operation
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
    pipe            := io.noc.rx_flit
    io.noc.tx_valid := io.noc.rx_valid
    io.noc.tx_flit  := pipe
    io.noc.rx_ready := io.noc.tx_ready
    io.noc.rx_token := io.noc.tx_token
    layer("Verification"):
      Assert(always(io.noc.rx_valid.S |-> io.noc.tx_valid.I), "noc_valid_fwd")
      Cover(io.noc.rx_valid.S, "noc_rx_beat")
      TestFirrtlOps.emitPrintf(io.clock, io.noc.rx_valid, "flit=%x\n", Seq(io.noc.rx_flit), "noc_trace")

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
    io.noc.tx_valid         := dut.io.noc.tx_valid
    dut.io.noc.tx_ready     := io.noc.tx_ready
    io.noc.tx_flit          := dut.io.noc.tx_flit
    dut.io.noc.tx_token     := io.noc.tx_token
    dut.io.noc.rx_valid     := io.noc.rx_valid
    io.noc.rx_ready         := dut.io.noc.rx_ready
    dut.io.noc.rx_flit      := io.noc.rx_flit
    io.noc.rx_token         := dut.io.noc.rx_token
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

  val tests = Tests:
    test(
      "1. CoerceAsyncToSyncResetPass: recursive Bundle/Vector in DUT subtree, rejects BlackBox asyncreset, emits OM"
    ):
      // 1a. HostTop (above DUT) keeps its own asyncreset untouched; DutSub (DUT root) recursively coerces Bundle + Vector + regreset
      withContext:
        val mlirText =
          """module {
            |  firrtl.circuit "HostTop" {
            |    firrtl.module @DutSub(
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
            |    firrtl.module @HostTop(
            |      in %hostClk: !firrtl.clock,
            |      in %hostArst: !firrtl.asyncreset,
            |      in %dutCtrl: !firrtl.bundle<arst: uint<1>, vecRst: vector<uint<1>, 2>>,
            |      in %d: !firrtl.uint<8>,
            |      out %q: !firrtl.uint<8>
            |    ) attributes {convention = #firrtl<convention scalarized>} {
            |      %c0 = firrtl.constant 0 : !firrtl.uint<8>
            |      %hr = firrtl.regreset %hostClk, %hostArst, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
            |      firrtl.matchingconnect %hr, %d : !firrtl.uint<8>
            |      %d_clk, %d_ctrl, %d_d, %d_q = firrtl.instance dut @DutSub(
            |        in clock: !firrtl.clock,
            |        in ctrl: !firrtl.bundle<arst: asyncreset, vecRst: vector<asyncreset, 2>>,
            |        in d: !firrtl.uint<8>,
            |        out q: !firrtl.uint<8>
            |      )
            |      firrtl.matchingconnect %d_clk, %hostClk : !firrtl.clock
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
        // DutSub's Bundle & Vector asyncreset fields are recursively coerced to uint<1>
        assert(ir.contains("in %ctrl: !firrtl.bundle<arst: uint<1>, vecRst: vector<uint<1>, 2>>"))
        // Native FAME OM @FameCoercedReset emitted inside circuit
        assert(ir.contains("firrtl.class @FameCoercedReset"))
        val om       = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(root))
        assert(om.coercedResets.map(_.portPath).toSet == Set("ctrl.arst", "ctrl.vecRst[0]", "ctrl.vecRst[1]"))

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
            Assert(always((io.a.S.*->(2, 3)) |-> io.b.I), "goto2_prop")
            Assert(always((io.a.S.*=(2, 3)) |-> io.b.I), "nonconsec2_prop")
            Assert(always(io.en.S |-> (io.a.S.until(io.b.S))), "until_prop")
            Assert(always(io.a.S |-> eventually(io.b.S)), "live_prop")
            Cover(io.en.S, "hit_en")
            Assume(io.a.I, "env_a")

      withContext:
        val mod = buildModule(LtlDut, FameTestParam(8))
        new LtlSynthesisPass(maxEventuallyCycles = 16, assumeMode = LtlAssumeMode.SynthesizeAsAssert)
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
      val nocBridgeProto = new FameTokenFlitProtocol("NoCFlit")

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
end GoldenGatePassSpec
