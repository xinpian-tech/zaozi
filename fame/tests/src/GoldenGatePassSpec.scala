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
        assert(res.verilog.contains("BUFGCE"))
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

      // Verify UltraScale+ ICAPE3 capture command sequence (CTL1[23], RCFG, 220-word random read, SelectMAP bit-swap)
      val icapCmds = IcapFrameDecoder.buildCaptureCommandWords(plan)
      assert(icapCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.WordSync)))
      assert(icapCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.WordCaptureBit)))
      assert(icapCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdRcfg)))
      assert(icapCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdDesync)))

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
        assert(mlirTxt.contains("ar_valid"))
        assert(mlirTxt.contains("serial_tx"))
        assert(mlirTxt.contains("serial_rx"))
        assert(mlirTxt.contains("flit: uint<64>"))
end GoldenGatePassSpec
