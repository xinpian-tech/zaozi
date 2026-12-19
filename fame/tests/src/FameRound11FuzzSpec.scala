// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.bridge.{
  FameAxi4LiteMemBridge,
  FameAxi4LiteMemBridgeParam,
  FameFlitStreamBundle,
  FameUartBridge,
  FameUartBridgeParam
}
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{CircuitApi, given}
import org.llvm.mlir.scalalib.capi.ir.{
  Context,
  ContextApi,
  Module as MlirModule,
  ModuleApi as MlirModuleApi,
  Operation,
  given
}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

import java.lang.foreign.Arena

// ============================================================================
// Zaozi @generator DUT integrating BOTH FameAxi4LiteMemBridge & FameUartBridge
// ============================================================================
final case class FameRound11MiniSocParam(uartDivisor: Int = 8) extends Parameter derives ReadWriter

class FameRound11MiniSocLayers(p: FameRound11MiniSocParam) extends LayerInterface(p):
  def layers = Seq.empty

class FameRound11MiniSocIO(p: FameRound11MiniSocParam) extends HWBundle(p):
  val clock    = Flipped(Clock())
  val reset    = Flipped(Reset())
  val start    = Flipped(Bool())
  val uartRxB  = Flipped(new FameFlitStreamBundle(64))
  val uartTxB  = Aligned(new FameFlitStreamBundle(64))
  val dramRxB  = Flipped(new FameFlitStreamBundle(64))
  val dramTxB  = Aligned(new FameFlitStreamBundle(64))
  val done     = Aligned(Bool())
  val lastData = Aligned(UInt(32))

class FameRound11MiniSocProbe(p: FameRound11MiniSocParam)
    extends DVBundle[FameRound11MiniSocParam, FameRound11MiniSocLayers](p)

@generator
object FameRound11MiniSoc
    extends Generator[FameRound11MiniSocParam, FameRound11MiniSocLayers, FameRound11MiniSocIO, FameRound11MiniSocProbe]:
  def architecture(p: FameRound11MiniSocParam) =
    val io           = summon[Interface[FameRound11MiniSocIO]]
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)

    val dramP  = FameAxi4LiteMemBridgeParam(64)
    val uartP  = FameUartBridgeParam(divisor = p.uartDivisor, flitWidth = 64)
    val dramBr = FameAxi4LiteMemBridge.instantiate(dramP)
    val uartBr = FameUartBridge.instantiate(uartP)

    dramBr.io.clock    := io.clock
    dramBr.io.reset    := io.reset
    dramBr.io.rx.valid := io.dramRxB.valid
    dramBr.io.rx.flit  := io.dramRxB.flit
    io.dramRxB.ready   := dramBr.io.rx.ready
    io.dramTxB.valid   := dramBr.io.tx.valid
    io.dramTxB.flit    := dramBr.io.tx.flit
    dramBr.io.tx.ready := io.dramTxB.ready

    uartBr.io.clock    := io.clock
    uartBr.io.reset    := io.reset
    uartBr.io.rx.valid := io.uartRxB.valid
    uartBr.io.rx.flit  := io.uartRxB.flit
    io.uartRxB.ready   := uartBr.io.rx.ready
    io.uartTxB.valid   := uartBr.io.tx.valid
    io.uartTxB.flit    := uartBr.io.tx.flit
    uartBr.io.tx.ready := io.uartTxB.ready
    uartBr.io.serialTx := uartBr.io.serialRx

    // Simple AXI4-Lite master state machine issuing 1 write then 1 read when `start` pulses
    val st     = RegInit(0.U(3))
    val rdataR = RegInit(0.U(32))

    dramBr.io.axi.awValid := (st === 1.U(3))
    dramBr.io.axi.awAddr  := 0x1000.U(32)
    dramBr.io.axi.wValid  := (st === 1.U(3))
    dramBr.io.axi.wData   := 0x12345678.U(32)
    dramBr.io.axi.wStrb   := 0xf.U(4)
    dramBr.io.axi.bReady  := (st === 2.U(3))
    dramBr.io.axi.arValid := (st === 3.U(3))
    dramBr.io.axi.arAddr  := 0x1000.U(32)
    dramBr.io.axi.rReady  := (st === 4.U(3))

    when(st === 0.U(3) & io.start) {
      st := 1.U(3)
    }
    when(st === 1.U(3) & dramBr.io.axi.awReady & dramBr.io.axi.wReady) {
      st := 2.U(3)
    }
    when(st === 2.U(3) & dramBr.io.axi.bValid) {
      st := 3.U(3)
    }
    when(st === 3.U(3) & dramBr.io.axi.arReady) {
      st := 4.U(3)
    }
    when(st === 4.U(3) & dramBr.io.axi.rValid) {
      rdataR := dramBr.io.axi.rData
      st     := 5.U(3)
    }

    io.done     := (st === 5.U(3))
    io.lastData := rdataR
end FameRound11MiniSoc

/** Round-11 Fuzzing Suite (Y1–Y3): Hard Zoomie Synthesis Alignment & Sim↔FPGA Hot-Swap, FameOm Adversarial Escaping /
  * Scale, and End-to-End Standard Bridges Compilation + Real `circt-verilog` SV Verification.
  */
object FameRound11FuzzSpec extends TestSuite:

  private def withContext[T](body: (Arena, Context) ?=> T): T =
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

  private def parseOrThrow(
    src: String
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod = summon[MlirModuleApi].moduleCreateParse(src)
    if org.llvm.mlir.MlirModule.ptr(mod.segment).address == 0L then
      throw new IllegalArgumentException(s"Failed to parse MLIR:\n$src")
    mod

  /** Verifies bidirectional Sim↔FPGA hot-swap equivalence:
    *   1. Drives both `rtlTs` and `fpgaTs` from reset for `warmup` random cycles.
    *   2. Tests FPGA -> Sim (`ZoomieBmcInverter.invertToRtlState`) and checks `postCycles` bit-exact output match.
    *   3. Tests Sim -> FPGA (`IcapFramePatcher.encodeSimToFpga`) and checks `postCycles` bit-exact output match.
    */
  private def verifyBidirectionalHotSwap(
    label:      String,
    rtlTs:      BooleanTransitionSystem,
    fpgaTs:     BooleanTransitionSystem,
    rtlMap:     ZoomieRtlMap,
    seed:       Long,
    warmup:     Int = 14,
    postCycles: Int = 16,
    bmcK:       Int = 4
  ): Unit =
    val rng     = new Random(seed)
    val rtlSim  = new BitSimEvaluator(rtlTs)
    val fpgaSim = new BitSimEvaluator(fpgaTs)
    val nShared = rtlMap.sharedInputs.size

    def randInputs(cycles: Int, rstCycles: Int): Vector[Array[Boolean]] =
      Vector.tabulate(cycles) { t =>
        val arr = new Array[Boolean](nShared)
        for i <- 0 until nShared do
          val name = rtlMap.sharedInputs(i)._3
          arr(i) =
            if name.startsWith("reset") || name.startsWith("rst") then t < rstCycles
            else rng.nextBoolean()
        arr
      }

    def expandTo(tsSize: Int, shared: Array[Boolean], isRtl: Boolean): Array[Boolean] =
      val arr = new Array[Boolean](tsSize)
      for sIdx <- rtlMap.sharedInputs.indices do
        val (ri, fi, _) = rtlMap.sharedInputs(sIdx)
        arr(if isRtl then ri else fi) = shared(sIdx)
      arr

    val trace = randInputs(warmup + postCycles, rstCycles = 2)
    var rSt   = rtlTs.states.map(_.initVal).toArray
    var fSt   = fpgaTs.states.map(_.initVal).toArray

    for t <- 0 until warmup do
      val (nr, ro) = rtlSim.stepSingle(expandTo(rtlTs.inputs.size, trace(t), isRtl = true), rSt)
      val (nf, fo) = fpgaSim.stepSingle(expandTo(fpgaTs.inputs.size, trace(t), isRtl = false), fSt)
      if t >= 2 then
        for (ri, fi, oname) <- rtlMap.sharedOutputs do
          require(
            ro(ri) == fo(fi),
            s"[$label] Warmup mismatch at t=$t on output '$oname': rtl=${ro(ri)} fpga=${fo(fi)}"
          )
      rSt = nr
      fSt = nf

    val postInputs = trace.slice(warmup, warmup + postCycles)

    // --- Direction A: FPGA -> Sim (`ZoomieBmcInverter.invert`) ---
    val invRes = ZoomieBmcInverter.invert(
      rtlTs = rtlTs,
      fpgaTs = fpgaTs,
      rtlMap = rtlMap,
      t0FpgaState = fSt,
      windowInputs = postInputs.take(bmcK),
      maxK = bmcK
    )
    require(invRes.islandReports.forall(_.satisfiable), s"[$label] FPGA->Sim island BMC unsat: ${invRes.islandReports}")
    var rSwap  = invRes.rtlBits.clone()
    var fGold  = fSt.clone()
    for t <- 0 until postCycles do
      val (nr, ro) = rtlSim.stepSingle(expandTo(rtlTs.inputs.size, postInputs(t), isRtl = true), rSwap)
      val (nf, fo) = fpgaSim.stepSingle(expandTo(fpgaTs.inputs.size, postInputs(t), isRtl = false), fGold)
      for (ri, fi, oname) <- rtlMap.sharedOutputs do
        require(
          ro(ri) == fo(fi),
          s"[$label] FPGA->Sim hot-swap mismatch at post t=$t on '$oname': rtl=${ro(ri)} fpga=${fo(fi)}"
        )
      rSwap = nr
      fGold = nf

    // --- Direction B: Sim -> FPGA (`IcapFramePatcher.encodeSimToFpga`) ---
    val (physMap, ok) = IcapFramePatcher.encodeSimToFpga(
      rtlTs = rtlTs,
      fpgaTs = fpgaTs,
      rtlMap = rtlMap,
      rtlBits = rSt,
      lookaheadInputs = postInputs.take(bmcK),
      maxK = bmcK
    )
    require(ok, s"[$label] Sim->FPGA encodeSimToFpga returned ok=false")
    var fSwap         = fpgaTs.states.map(s => physMap.getOrElse(s.name, if s.initVal then 1 else 0) != 0).toArray
    var rGold         = rSt.clone()
    for t <- 0 until postCycles do
      val (nr, ro) = rtlSim.stepSingle(expandTo(rtlTs.inputs.size, postInputs(t), isRtl = true), rGold)
      val (nf, fo) = fpgaSim.stepSingle(expandTo(fpgaTs.inputs.size, postInputs(t), isRtl = false), fSwap)
      for (ri, fi, oname) <- rtlMap.sharedOutputs do
        require(
          ro(ri) == fo(fi),
          s"[$label] Sim->FPGA hot-swap mismatch at post t=$t on '$oname': rtl=${ro(ri)} fpga=${fo(fi)}"
        )
      rGold = nr
      fSwap = nf

  /** Runs real `circt-verilog --ir-hw` on generated SystemVerilog (with minimal Xilinx stubs if needed). */
  private def verifyVerilogWithCirctVerilog(verilogText: String, topMod: String, withXilinxStubs: Boolean): Unit =
    val tmpDir = os.temp.dir(prefix = "zaozi-r11-sv-")
    try
      val svFile   = tmpDir / s"$topMod.sv"
      val mlirFile = tmpDir / s"$topMod.hw.mlir"
      os.write.over(svFile, verilogText)
      val args     = mutable.ArrayBuffer("circt-verilog", "--ir-hw", "--timescale=1ps/1ps", "--top", topMod)
      val stubFile = tmpDir / "platform_stubs.sv"
      os.write.over(
        stubFile,
        if withXilinxStubs then """module BUFGCE (output O, input CE, input I);
                                  |  assign O = I & CE;
                                  |endmodule
                                  |module BUFGCTRL #(
                                  |  parameter integer INIT_OUT = 0,
                                  |  parameter PRESELECT_I0 = "FALSE",
                                  |  parameter PRESELECT_I1 = "FALSE",
                                  |  parameter [0:0] IS_CE0_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_CE1_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_I0_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_I1_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_IGNORE0_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_IGNORE1_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_S0_INVERTED = 1'b0,
                                  |  parameter [0:0] IS_S1_INVERTED = 1'b0
                                  |) (
                                  |  output O,
                                  |  input CE0, input CE1, input I0, input I1,
                                  |  input IGNORE0, input IGNORE1, input S0, input S1
                                  |);
                                  |  assign O = (I0 & CE0 & S0) | (I1 & CE1 & S1);
                                  |endmodule
                                  |module ICAPE3 #(
                                  |  parameter [31:0] DEVICE_ID = 32'h03628093,
                                  |  parameter ICAP_AUTO_SWITCH = "DISABLE",
                                  |  parameter SIM_CFG_FILE_NAME = "NONE"
                                  |) (
                                  |  output AVAIL, output [31:0] O, output PRDONE, output PRERROR,
                                  |  input CLK, input CSIB, input [31:0] I, input RDWRB
                                  |);
                                  |  assign AVAIL   = 1'b1;
                                  |  assign O       = 32'h0;
                                  |  assign PRDONE  = 1'b0;
                                  |  assign PRERROR = 1'b0;
                                  |endmodule
                                  |module STARTUPE3 (
                                  |  input GSR, input GTS, input KEYCLEARB, input PACK,
                                  |  input USRCCLKO, input USRCCLKTS, input USRDONEO, input USRDONETS,
                                  |  input [3:0] DO, input [3:0] DTS, input FCSBO, input FCSBTS,
                                  |  output CFGCLK, output CFGMCLK, output EOS, output PREQ, output [3:0] DI
                                  |);
                                  |  assign CFGCLK  = 1'b0;
                                  |  assign CFGMCLK = 1'b0;
                                  |  assign EOS     = 1'b1;
                                  |  assign PREQ    = 1'b0;
                                  |  assign DI      = 4'h0;
                                  |endmodule
                                  |""".stripMargin
        else """module AbstractClockGate (output O, input CE, input I);
              |  assign O = I & CE;
              |endmodule
              |""".stripMargin
      )
      args += stubFile.toString
      args ++= Seq("-o", mlirFile.toString, svFile.toString)
      val proc     = os.proc(args.toSeq.map(os.Shellable.StringShellable(_))*).call(check = false, mergeErrIntoOut = true)
      if proc.exitCode != 0 then
        throw new IllegalStateException(
          s"circt-verilog failed (exit ${proc.exitCode}) on generated SV '$topMod':\n${proc.out.text().take(2000)}"
        )
      assert(os.exists(mlirFile) && os.size(mlirFile) > 0L)
    finally os.remove.all(tmpDir)

  val tests = Tests:

    // ========================================================================
    // Y1: ZoomieRtlAligner Hard Synthesis Transforms & Sim↔FPGA Hot-Swap Fuzzer
    // ========================================================================
    test("Y1. ZoomieRtlAligner hard synthesis transforms (LFSR, Gray, One-Hot FSM, CARRY8+Retiming, 10-seed fuzz)"):
      // --- Y1a: 8-bit LFSR (non-zero reset 8'hA5) -> inverted FDRE/FDSE + fanout replicas + dead/const FFs ---
      val lfsrRtlV  =
        """module Lfsr8(input clock, input reset, input en, input [7:0] mask_in, output [7:0] y);
          |  reg [7:0] lfsr;
          |  reg [1:0] dead_r;
          |  reg const_r;
          |  wire fb = lfsr[7] ^ lfsr[5] ^ lfsr[4] ^ lfsr[3];
          |  always @(posedge clock) begin
          |    if (reset) begin
          |      lfsr    <= 8'hA5;
          |      dead_r  <= 2'b00;
          |      const_r <= 1'b1;
          |    end else begin
          |      const_r <= 1'b1;
          |      dead_r  <= dead_r ^ mask_in[1:0];
          |      if (en) lfsr <= {lfsr[6:0], fb};
          |    end
          |  end
          |  assign y = (lfsr ^ mask_in) & {8{const_r}};
          |endmodule
          |""".stripMargin
      // UltraScale+ netlist: bits 0,2,5,7 reset to 1 (8'hA5 = 1010_0101):
      //   - bits 0, 2 stored INVERTED in FDRE (active-high R -> Q=0 -> ~Q=1!)
      //   - bits 5, 7 stored DIRECT in FDSE (active-high S -> Q=1!)
      //   - bits 1, 3 stored INVERTED in FDSE (active-high S -> Q=1 -> ~Q=0!)
      //   - bits 4, 6 stored DIRECT in FDRE (active-high R -> Q=0!)
      //   - bit 7 also has a high-fanout replica `q7_rep`!
      val lfsrFpgaV =
        """module Lfsr8(input clock, input reset, input en, input [7:0] mask_in, output [7:0] y);
          |  wire q0n, q1n, q2n, q3n, q4, q5, q6, q7, q7_rep;
          |  wire [7:0] lfsr_rec = {q7, q6, q5, q4, ~q3n, ~q2n, ~q1n, ~q0n};
          |  wire fb;
          |  LUT4 #(.INIT(16'h6996)) u_fb(.O(fb), .I0(lfsr_rec[7]), .I1(lfsr_rec[5]), .I2(lfsr_rec[4]), .I3(lfsr_rec[3]));
          |  FDRE #(.INIT(1'b0)) q0n_reg   (.C(clock), .CE(en), .R(reset), .D(~fb),          .Q(q0n));
          |  FDSE #(.INIT(1'b1)) q1n_reg   (.C(clock), .CE(en), .S(reset), .D(~lfsr_rec[0]), .Q(q1n));
          |  FDRE #(.INIT(1'b0)) q2n_reg   (.C(clock), .CE(en), .R(reset), .D(~lfsr_rec[1]), .Q(q2n));
          |  FDSE #(.INIT(1'b1)) q3n_reg   (.C(clock), .CE(en), .S(reset), .D(~lfsr_rec[2]), .Q(q3n));
          |  FDRE #(.INIT(1'b0)) q4_reg    (.C(clock), .CE(en), .R(reset), .D(lfsr_rec[3]),  .Q(q4));
          |  FDSE #(.INIT(1'b1)) q5_reg    (.C(clock), .CE(en), .S(reset), .D(lfsr_rec[4]),  .Q(q5));
          |  FDRE #(.INIT(1'b0)) q6_reg    (.C(clock), .CE(en), .R(reset), .D(lfsr_rec[5]),  .Q(q6));
          |  FDSE #(.INIT(1'b1)) q7_reg    (.C(clock), .CE(en), .S(reset), .D(lfsr_rec[6]),  .Q(q7));
          |  FDSE #(.INIT(1'b1)) q7_rep_reg(.C(clock), .CE(en), .S(reset), .D(lfsr_rec[6]),  .Q(q7_rep));
          |  assign y = {q7_rep ^ mask_in[7], lfsr_rec[6:0] ^ mask_in[6:0]};
          |endmodule
          |""".stripMargin
      val lfsrRtl   = CirctVerilogImporter.importToTransitionSystem(lfsrRtlV, Some("Lfsr8"))
      val lfsrFpga  = CirctVerilogImporter.importToTransitionSystem(lfsrFpgaV, Some("Lfsr8"))
      val lfsrMap   = ZoomieRtlAligner.align(lfsrRtl, lfsrFpga)
      assert(lfsrMap.lecProvenOutputs == lfsrMap.lecTotalOutputs)
      assert(lfsrMap.retimingIslands.isEmpty)
      assert(lfsrMap.deadStates == 2)
      assert(lfsrMap.mappings.count(_.isInstanceOf[RtlBitMapping.Const]) == 1)
      assert(lfsrMap.mappings.count(_.isInstanceOf[RtlBitMapping.Inverted]) == 4)
      verifyBidirectionalHotSwap("Y1a-Lfsr8", lfsrRtl, lfsrFpga, lfsrMap, seed = 0x11a01L)

      // --- Y1b: 4-bit Gray-reencoded counter + 6-state One-Hot FSM (with idle bit) ---
      val fsmGrayRtlV  =
        """module GrayOneHot(input clock, input reset, input inc, input step, input [2:0] din, output [6:0] y);
          |  reg [3:0] cnt;
          |  reg [2:0] st;
          |  always @(posedge clock) begin
          |    if (reset) begin
          |      cnt <= 4'd0;
          |      st  <= 3'd0;
          |    end else begin
          |      if (inc) cnt <= cnt + 4'd1;
          |      if (step) begin
          |        case (st)
          |          3'd0: st <= 3'd1;
          |          3'd1: st <= 3'd2;
          |          3'd2: st <= 3'd3;
          |          3'd3: st <= 3'd4;
          |          3'd4: st <= 3'd5;
          |          default: st <= 3'd0;
          |        endcase
          |      end
          |    end
          |  end
          |  assign y = {st ^ din, cnt};
          |endmodule
          |""".stripMargin
      val fsmGrayFpgaV =
        """module GrayOneHot(input clock, input reset, input inc, input step, input [2:0] din, output [6:0] y);
          |  // Physical Gray-code counter `g[3:0]` encoding binary `cnt[3:0]`
          |  wire [3:0] g;
          |  wire [3:0] bin = {g[3], g[3] ^ g[2], g[3] ^ g[2] ^ g[1], g[3] ^ g[2] ^ g[1] ^ g[0]};
          |  wire [3:0] bin_next = bin + 4'd1;
          |  wire [3:0] g_next = bin_next ^ {1'b0, bin_next[3:1]};
          |  FDRE #(.INIT(1'b0)) g0_reg(.C(clock), .CE(inc), .R(reset), .D(g_next[0]), .Q(g[0]));
          |  FDRE #(.INIT(1'b0)) g1_reg(.C(clock), .CE(inc), .R(reset), .D(g_next[1]), .Q(g[1]));
          |  FDRE #(.INIT(1'b0)) g2_reg(.C(clock), .CE(inc), .R(reset), .D(g_next[2]), .Q(g[2]));
          |  FDRE #(.INIT(1'b0)) g3_reg(.C(clock), .CE(inc), .R(reset), .D(g_next[3]), .Q(g[3]));
          |  // Physical 6-bit one-hot FSM `oh[5:0]` (oh[0] = idle bit via FDSE!)
          |  wire [5:0] oh;
          |  FDSE #(.INIT(1'b1)) oh0_reg(.C(clock), .CE(step), .S(reset), .D(oh[5]), .Q(oh[0]));
          |  FDRE #(.INIT(1'b0)) oh1_reg(.C(clock), .CE(step), .R(reset), .D(oh[0]), .Q(oh[1]));
          |  FDRE #(.INIT(1'b0)) oh2_reg(.C(clock), .CE(step), .R(reset), .D(oh[1]), .Q(oh[2]));
          |  FDRE #(.INIT(1'b0)) oh3_reg(.C(clock), .CE(step), .R(reset), .D(oh[2]), .Q(oh[3]));
          |  FDRE #(.INIT(1'b0)) oh4_reg(.C(clock), .CE(step), .R(reset), .D(oh[3]), .Q(oh[4]));
          |  FDRE #(.INIT(1'b0)) oh5_reg(.C(clock), .CE(step), .R(reset), .D(oh[4]), .Q(oh[5]));
          |  wire [2:0] st_dec = {oh[4] | oh[5], oh[2] | oh[3], oh[1] | oh[3] | oh[5]};
          |  assign y = {st_dec ^ din, bin};
          |endmodule
          |""".stripMargin
      val fgRtl        = CirctVerilogImporter.importToTransitionSystem(fsmGrayRtlV, Some("GrayOneHot"))
      val fgFpga       = CirctVerilogImporter.importToTransitionSystem(fsmGrayFpgaV, Some("GrayOneHot"))
      val fgMap        = ZoomieRtlAligner.align(fgRtl, fgFpga)
      assert(fgMap.lecProvenOutputs == fgMap.lecTotalOutputs)
      assert(fgMap.retimingIslands.isEmpty)
      assert(fgMap.mappings.count(_.isInstanceOf[RtlBitMapping.BoolDecode]) >= 5)
      verifyBidirectionalHotSwap("Y1b-GrayOneHot", fgRtl, fgFpga, fgMap, seed = 0x11b02L, warmup = 18)

      // --- Y1c: 8-bit Barrel Shifter + CARRY8 Adder + Retimed Pipeline Island ---
      val retimeRtlV  =
        """module CarryRetimed(
          |  input clock, input reset,
          |  input [7:0] a, input [7:0] b, input [2:0] shamt,
          |  output [7:0] sum_out, output [3:0] pipe_out
          |);
          |  reg [7:0] acc;
          |  reg [3:0] p0;
          |  reg [3:0] p1;
          |  wire [7:0] shifted = (a << shamt) | (a >> (4'd8 - {1'b0, shamt}));
          |  always @(posedge clock) begin
          |    if (reset) begin
          |      acc <= 8'd0;
          |      p0  <= 4'd0;
          |      p1  <= 4'd0;
          |    end else begin
          |      acc <= acc + b;
          |      p0  <= a[3:0] ^ b[3:0];
          |      p1  <= p0 + 4'd3;
          |    end
          |  end
          |  assign sum_out  = acc ^ shifted;
          |  assign pipe_out = p1 ^ 4'h5;
          |endmodule
          |""".stripMargin
      // Post-opt FPGA netlist:
      //   - `acc` uses real UltraScale+ `CARRY8` primitive + `FDRE`!
      //   - `p0`/`p1` are RETIMED: `p0_ret` absorbs `+ 4'd3` BEFORE the first FF, and `p1_ret` absorbs `^ 4'h5`!
      val retimeFpgaV =
        """module CarryRetimed(
          |  input clock, input reset,
          |  input [7:0] a, input [7:0] b, input [2:0] shamt,
          |  output [7:0] sum_out, output [3:0] pipe_out
          |);
          |  wire [7:0] acc, co, s_xor, sum_next;
          |  wire gnd, vcc;
          |  GND u_gnd(.G(gnd));
          |  VCC u_vcc(.P(vcc));
          |  assign s_xor = acc ^ b;
          |  CARRY8 u_add(.CO(co), .O(sum_next), .CI(gnd), .CI_TOP(gnd), .DI(acc), .S(s_xor));
          |  genvar i;
          |  generate
          |    for (i = 0; i < 8; i = i + 1) begin : gen_acc
          |      FDRE #(.INIT(1'b0)) acc_reg(.C(clock), .CE(vcc), .R(reset), .D(sum_next[i]), .Q(acc[i]));
          |    end
          |  endgenerate
          |  wire [7:0] shifted = (a << shamt) | (a >> (4'd8 - {1'b0, shamt}));
          |  assign sum_out = acc ^ shifted;
          |
          |  // Retimed pipeline: stage-0 stores (a[3:0]^b[3:0]) + 3 directly; stage-1 stores (stage0) ^ 5!
          |  // On reset: p0=0 -> next p1=3 -> output=3^5=6; on reset p1=0 -> output=0^5=5.
          |  wire [3:0] r0, r1;
          |  wire [3:0] d0 = (a[3:0] ^ b[3:0]) + 4'd3;
          |  wire [3:0] d1 = r0 ^ 4'h5;
          |  FDSE #(.INIT(1'b1)) r0_0(.C(clock), .CE(vcc), .S(reset), .D(d0[0]), .Q(r0[0]));
          |  FDSE #(.INIT(1'b1)) r0_1(.C(clock), .CE(vcc), .S(reset), .D(d0[1]), .Q(r0[1]));
          |  FDRE #(.INIT(1'b0)) r0_2(.C(clock), .CE(vcc), .R(reset), .D(d0[2]), .Q(r0[2]));
          |  FDRE #(.INIT(1'b0)) r0_3(.C(clock), .CE(vcc), .R(reset), .D(d0[3]), .Q(r0[3]));
          |  FDSE #(.INIT(1'b1)) r1_0(.C(clock), .CE(vcc), .S(reset), .D(d1[0]), .Q(r1[0]));
          |  FDRE #(.INIT(1'b0)) r1_1(.C(clock), .CE(vcc), .R(reset), .D(d1[1]), .Q(r1[1]));
          |  FDSE #(.INIT(1'b1)) r1_2(.C(clock), .CE(vcc), .S(reset), .D(d1[2]), .Q(r1[2]));
          |  FDRE #(.INIT(1'b0)) r1_3(.C(clock), .CE(vcc), .R(reset), .D(d1[3]), .Q(r1[3]));
          |  assign pipe_out = r1;
          |endmodule
          |""".stripMargin
      val rtRtl       = CirctVerilogImporter.importToTransitionSystem(retimeRtlV, Some("CarryRetimed"))
      val rtFpga      = CirctVerilogImporter.importToTransitionSystem(retimeFpgaV, Some("CarryRetimed"))
      val rtMap       = ZoomieRtlAligner.align(rtRtl, rtFpga)
      // All 8 `acc` bits must be proven 1-cycle Direct (CARRY8 equivalence!), and `p0` retimed into an island!
      assert(rtMap.mappings.take(8).forall(_.isInstanceOf[RtlBitMapping.Direct]))
      require(rtMap.retimingIslands.nonEmpty, s"Expected retiming island for retimed pipeline, got: ${rtMap.summary}")
      verifyBidirectionalHotSwap("Y1c-CarryRetimed", rtRtl, rtFpga, rtMap, seed = 0x11c03L, warmup = 10, bmcK = 4)

      // --- Y1d: 10-seed randomized structural synthesis + UltraScale+ FDRE/FDSE/MUXF7 fuzzer ---
      val structRng = new Random(0x11d00004L)
      for sIdx <- 0 until 10 do
        val nBits    = 6
        val rstMask  = structRng.nextInt(1 << nBits)
        val invMask  = structRng.nextInt(1 << nBits)
        val repBit   = structRng.nextInt(nBits)
        val opKind   = sIdx % 3
        val nextExpr = opKind match
          case 0 => "((r ^ x) + {3'b000, sel, r[5:4]})"
          case 1 => "(sel ? ({r[4:0], r[5]} ^ x) : (r + x))"
          case _ => "((r & ~x) | ((~r) & (x ^ 6'h15)))"
        val rtlV     =
          s"""module RandSynth_$sIdx(input clock, input reset, input sel, input [5:0] x, output [5:0] y);
             |  reg [5:0] r;
             |  always @(posedge clock) begin
             |    if (reset) r <= 6'd$rstMask;
             |    else       r <= $nextExpr;
             |  end
             |  assign y = r ^ (sel ? x : ~x);
             |endmodule
             |""".stripMargin
        val fpgaSb   = new StringBuilder
        fpgaSb.append(
          s"""module RandSynth_$sIdx(input clock, input reset, input sel, input [5:0] x, output [5:0] y);
             |  wire vcc; VCC u_vcc(.P(vcc));
             |  wire [5:0] q_raw;
             |  wire q_rep;
             |  wire [5:0] r = {
             |""".stripMargin
        )
        val recExprs =
          (nBits - 1 to 0 by -1).map(b => if ((invMask >> b) & 1) != 0 then s"~q_raw[$b]" else s"q_raw[$b]")
        fpgaSb.append("    " + recExprs.mkString(", ") + "\n  };\n")
        fpgaSb.append(s"  wire [5:0] d_rtl = $nextExpr;\n")
        for b <- 0 until nBits do
          val rstBit = ((rstMask >> b) & 1) != 0
          val invBit = ((invMask >> b) & 1) != 0
          val qRst   = rstBit ^ invBit
          val prim   = if qRst then "FDSE" else "FDRE"
          val initP  = if qRst then "1'b1" else "1'b0"
          val rstPin = if qRst then "S" else "R"
          val dExpr  = if invBit then s"~d_rtl[$b]" else s"d_rtl[$b]"
          fpgaSb.append(
            s"  $prim #(.INIT($initP)) q_${b}_reg(.C(clock), .CE(vcc), .$rstPin(reset), .D($dExpr), .Q(q_raw[$b]));\n"
          )
          if b == repBit then
            fpgaSb.append(
              s"  $prim #(.INIT($initP)) q_${b}_rep_reg(.C(clock), .CE(vcc), .$rstPin(reset), .D($dExpr), .Q(q_rep));\n"
            )
        val outRecs  = (nBits - 1 to 0 by -1).map { b =>
          val src = if b == repBit then "q_rep" else s"q_raw[$b]"
          if ((invMask >> b) & 1) != 0 then s"~$src" else src
        }
        fpgaSb.append(s"  wire [5:0] r_out = {${outRecs.mkString(", ")}};\n")
        fpgaSb.append("  wire [5:0] y_w;\n")
        for b <- 0 until nBits do
          fpgaSb.append(s"  MUXF7 u_m$b(.O(y_w[$b]), .I0(r_out[$b] ^ ~x[$b]), .I1(r_out[$b] ^ x[$b]), .S(sel));\n")
        fpgaSb.append("  assign y = y_w;\nendmodule\n")

        val rTs = CirctVerilogImporter.importToTransitionSystem(rtlV, Some(s"RandSynth_$sIdx"))
        val fTs = CirctVerilogImporter.importToTransitionSystem(fpgaSb.toString(), Some(s"RandSynth_$sIdx"))
        val rMp = ZoomieRtlAligner.align(rTs, fTs, ZoomieRtlAligner.Config(seed = 0x9000L + sIdx))
        require(rMp.lecProvenOutputs == rMp.lecTotalOutputs, s"[seed=$sIdx] LEC failed: ${rMp.summary}")
        require(rMp.retimingIslands.isEmpty, s"[seed=$sIdx] Unexpected retiming island: ${rMp.summary}")
        verifyBidirectionalHotSwap(s"Y1d-seed$sIdx", rTs, fTs, rMp, seed = 0x11d00L + sIdx)

      // --- Y1e: IcapFramePatcher negative frameOffset & locked-cell BoolDecode edge cases ---
      val dummyPlan = ZoomiePlan(
        farFrames = Vector(SlrFrameAddr(0, 0x00010000L)),
        ffBindings = Vector(
          ZoomieCellBinding(
            relCell = "u/q0_reg",
            refName = "FDRE",
            loc = "SLICE_X0Y0",
            bel = "AFF",
            slr = 0,
            frameAddr = 0x00010000L,
            frameOffset = -1, // negative frameOffset: -1 / 32 == 0 in Scala! MUST be rejected!
            inverted = false
          )
        ),
        ramCells = Vector.empty,
        totalFfCells = 1,
        matchedFfCells = 1,
        missingFfCells = Vector.empty
      )
      val negEx     = intercept[IllegalArgumentException] {
        IcapFramePatcher.patchStaticFrames(
          dummyPlan,
          Map(SlrFrameAddr(0, 0x00010000L) -> new Array[Int](IcapFrameDecoder.UltraScalePlusFrameWords)),
          Map("u/q0_reg"                   -> 1)
        )
      }
      assert(negEx.getMessage.contains("Invalid frameOffset"))

      // Overlapping Direct (locked cell c0=1) + BoolDecode(c0, c1) with minterms {0 (00), 3 (11)}:
      // Because c0 is locked to 1 by Direct, solving BoolDecode=true MUST pick code 3 (c0=1, c1=1), NOT code 0 (c0=0)!
      val lockMap = ZoomieRtlMap(
        rtlModule = "LockTest",
        fpgaModule = "LockTest",
        rtlStateNames = Vector("r_dir[0]", "r_dec[0]"),
        fpgaStateNames = Vector("c0_reg", "c1_reg"),
        sharedInputs = Vector.empty,
        sharedOutputs = Vector.empty,
        mappings = Vector(
          RtlBitMapping.Direct(0, "c0_reg"),
          RtlBitMapping.BoolDecode(Vector(0, 1), Vector("c0_reg", "c1_reg"), Vector(0, 3))
        ),
        retimingIslands = Vector.empty,
        cegarIterations = 1,
        lecProvenOutputs = 0,
        lecTotalOutputs = 0,
        lecProvenStates = 2,
        deadStates = 0,
        retimedStates = 0
      )
      val encLock = IcapFramePatcher.encodeRtlToPhysicalCells(lockMap, Array(true, true))
      require(encLock("c0_reg") == 1 && encLock("c1_reg") == 1, s"Locked cell clobbered by BoolDecode: $encLock")

    // ========================================================================
    // Y2: FameOm Adversarial Escape / Special-Character / Large-Scale Stress
    // ========================================================================
    test("Y2. FameOm special-character escaping, multi-update idempotency & large-scale omlib roundtrip"):
      val trickyStrings = Vector(
        "",
        "plain_ascii",
        """quotes "double" and 'single'""",
        """backslashes \n \t \\ \r \" end""",
        "real\nnewline\tand\ttab",
        """printf fmt: cycle=%0d addr=0x%08x 100%% $time""",
        """set_multicycle_path -setup 4 -from [get_pins -hier -filter {NAME =~ "*fame_clk*"}]""",
        """{"nested": [1, 2, "a\"b\\c"], "ok": true}""",
        "unicode_测试_αβγ_Ω",
        "long_" + ("X0123456789!@#$%^&*()-_=+[]{}|;:',.<>/? " * 14)
      )

      val expectedSnap = FameOmSnapshot(
        topName = "OmStressTop",
        dutName = "OmStressDut",
        clockDomains = Vector.tabulate(8)(i => FameClockDomainRecord(s"clk_$i", i + 1, 1, math.max(1, i))),
        coercedResets = Vector.tabulate(6)(i =>
          FameCoercedResetRecord(s"Mod_$i", s"sub_$i.arst", if i % 2 == 0 then "asyncreset" else "reset")
        ),
        bridges = Vector.tabulate(20)(i =>
          FameBridgeRecord(
            name = s"brg_$i",
            protocolKind = if i % 2 == 0 then "Axi4LiteMem" else "UartSerial",
            direction = if i % 3 == 0 then "Source" else "Bidirectional",
            clockDomain = s"clk_${i % 8}",
            flitWidth = 64,
            tokenCount = (i  % 4) + 1,
            isTelemetry = (i % 5 == 0),
            paramsJson = trickyStrings(i % trickyStrings.size)
          )
        ),
        ltlMonitors = Vector.tabulate(16)(i =>
          FameLtlMonitorRecord(
            id = i,
            moduleName = s"LtlMod_$i",
            instancePath = s"OmStressTop.dut.u_$i",
            label = s"ltl_lbl_$i",
            clockDomain = s"clk_${i % 8}",
            opSummary = trickyStrings((i + 3) % trickyStrings.size),
            kind = if i % 2 == 0 then "assert" else "cover"
          )
        ),
        events = Vector.tabulate(60)(i =>
          FameEventRecord(
            id = i,
            kind = if i % 3 == 0 then "assert" else if i % 3 == 1 then "cover" else "stop",
            moduleName = s"Mod_${i % 10}",
            instancePath = s"OmStressTop.dut.e_$i",
            label = s"evt_$i",
            message = trickyStrings(i % trickyStrings.size),
            clockDomain = s"clk_${i % 8}"
          )
        ),
        prints = Vector.tabulate(50)(i =>
          FamePrintRecord(
            id = i,
            moduleName = s"PrtMod_${i % 8}",
            instancePath = s"OmStressTop.dut.p_$i",
            name = s"prt_$i",
            formatString = trickyStrings((i + 5) % trickyStrings.size),
            argWidthsJson = s"[${(i % 64) + 1},32,1]",
            clockDomain = s"clk_${i % 8}"
          )
        ),
        telemetrySlots = Vector.tabulate(8)(i =>
          FameTelemetrySlotRecord(
            slotName = s"slot_$i",
            clockDomain = s"clk_$i",
            flitWidth = 64,
            codecOption = if i % 2 == 0 then "ZeroSkipRle" else "SparseChunk",
            eventCount = 7,
            printCount = 6
          )
        ),
        channels = Vector.tabulate(12)(i =>
          FameChannelRecord(
            name = s"ch_$i",
            direction = if i % 2 == 0 then "Source" else "Sink",
            kind = "ReadyValid",
            clockDomain = s"clk_${i % 8}",
            portsJson = trickyStrings((i + 7) % trickyStrings.size)
          )
        ),
        xdcs = Vector.tabulate(10)(i =>
          FameXdcRecord(
            clockDomain = s"clk_${i % 8}",
            mfmr = (i % 4) + 1,
            constraint = trickyStrings((i + 6) % trickyStrings.size)
          )
        ),
        stateElements = Vector.tabulate(120)(i =>
          FameStateElementRecord(
            id = i,
            kind = if i % 4 == 0 then "lutram" else "reg",
            moduleName = s"Core_${i % 6}",
            instancePath = s"OmStressTop.dut.core_${i % 6}",
            signalName = s"reg_$i",
            width = (i     % 64) + 1,
            clockDomain = s"clk_${i % 8}",
            dontTouch = (i % 2 == 0)
          )
        ),
        memDrains = Vector.tabulate(15)(i =>
          FameMemDrainRecord(
            id = i,
            moduleName = s"Sram_$i",
            instancePath = s"OmStressTop.dut.sram_$i",
            memName = s"mem_$i",
            depth = 16 << (i       % 6),
            width = 32 + (i       % 3) * 32,
            chunkBits = 64,
            wordsPerEntry = 1 + (i % 2),
            readLatency = 1,
            clockDomain = s"clk_${i % 8}"
          )
        )
      )

      withContext:
        val firrtlSrc =
          """firrtl.circuit "OmStressTop" {
            |  firrtl.module @OmStressTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<8>, out %y: !firrtl.uint<8>) {
            |    firrtl.matchingconnect %y, %a : !firrtl.uint<8>
            |  }
            |}
            |""".stripMargin
        val mod       = parseOrThrow(firrtlSrc)
        val circuit   = FirrtlIrUtils.findCircuit(mod.getOperation)

        // Perform 3 consecutive updates to verify idempotent replacement of managed `@FameMetadata` classes
        FameOm.updateCircuit(circuit)(_ => expectedSnap.copy(events = expectedSnap.events.take(2)))
        FameOm.updateCircuit(circuit)(_ => expectedSnap.copy(prints = Vector.empty))
        val written = FameOm.updateCircuit(circuit)(_ => expectedSnap)
        assert(written == expectedSnap)
        assert(FameOm.readFromCircuit(circuit) == expectedSnap)

        // Lower FIRRTL -> HW -> finalizeIR via CIRCT firtool and evaluate via `omlib`
        val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm   = summon[PassManagerApi].passManagerCreate
        try
          pm.enableVerifier(true)
          require(pm.preprocessTransforms(opts).succeeded, "preprocessTransforms failed")
          require(pm.chirrtlToLowFIRRTL(opts).succeeded, "chirrtlToLowFIRRTL failed")
          require(pm.lowFIRRTLToHW(opts, "om_stress.fir").succeeded, "lowFIRRTLToHW failed")
          require(pm.hwToSV(opts).succeeded, "hwToSV failed")
          require(pm.finalizeIR(opts).succeeded, "finalizeIR failed")
          require(pm.runOnOp(mod.getOperation).succeeded, "firtool lowering failed on large FameOm circuit")
        finally
          pm.destroy()
          opts.destroy

        val evaluated = FameOm.evaluate(mod)
        assert(evaluated == expectedSnap)

    // ========================================================================
    // Y3: Full End-to-End Standard Bridges SoC -> All 6 FAME Passes -> circt-verilog
    // ========================================================================
    test("Y3. Full Zaozi DUT (Axi4LiteMem + Uart bridges + mem + assert/printf + LTL) -> 6 passes -> circt-verilog"):
      val socP   = FameRound11MiniSocParam(uartDivisor = 8)
      val socTop = FameRound11MiniSoc.moduleName(socP)

      // Elaborate Zaozi MiniSoc directly in each context (preserving exact MLIR source locations!)
      def buildMiniSoc(
      )(
        using Arena,
        Context
      ): MlirModule =
        val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
        val circuit                                                    = summon[CircuitApi].op(socTop)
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
        me.jiuyang.zaozi.default.Elaborate.withDefinitions(noopDefs):
          FameAxi4LiteMemBridge.appendModule(FameAxi4LiteMemBridgeParam(64))
          FameUartBridge.appendModule(FameUartBridgeParam(divisor = socP.uartDivisor, flitWidth = 64))
          FameRound11MiniSoc.appendModule(socP)

        // Also inject a `firrtl.assert`, `firrtl.printf`, and an LTL `implication` property into top
        val topMod = FirrtlIrUtils.firrtlModules(circuit.operation).find(FirrtlIrUtils.moduleName(_) == socTop).get
        val body   = topMod.getFirstRegion.getFirstBlock
        val loc    = FirrtlIrUtils.unknownLoc
        val clkVal = body.getArgument(0)
        val rstVal = body.getArgument(1)
        val startV = body.getArgument(2)
        val c1     = FirrtlIrUtils.emitConstUInt(body, 1, 1, loc)
        val notRst = FirrtlIrUtils.emitNot(body, FirrtlIrUtils.emitAsUInt(body, rstVal, loc), loc)
        val cond   = FirrtlIrUtils.emitAnd(body, notRst, startV, loc)

        val opApi = summon[org.llvm.mlir.scalalib.capi.ir.OperationApi]
        val naApi = summon[org.llvm.mlir.scalalib.capi.ir.NamedAttributeApi]
        // Inject `firrtl.assert`
        val asrt  = opApi.operationCreate(
          name = "firrtl.assert",
          location = loc,
          operands = Seq(clkVal, c1, cond),
          namedAttributes = Seq(
            naApi.namedAttributeGet("message".identifierGet, "mini_soc start invariant".stringAttrGet),
            naApi.namedAttributeGet("name".identifierGet, "mini_soc_assert".stringAttrGet),
            naApi.namedAttributeGet("isConcurrent".identifierGet, false.boolAttrGet),
            naApi.namedAttributeGet("eventControl".identifierGet, 0L.integerAttrGet(32.integerTypeGet))
          )
        )
        body.appendOwnedOperation(asrt)
        // Inject `firrtl.printf`
        val prt   = opApi.operationCreate(
          name = "firrtl.printf",
          location = loc,
          operands = Seq(clkVal, cond, startV),
          namedAttributes = Seq(
            naApi.namedAttributeGet("formatString".identifierGet, "mini_soc start=%d\\n".stringAttrGet),
            naApi.namedAttributeGet("name".identifierGet, "mini_soc_printf".stringAttrGet)
          )
        )
        body.appendOwnedOperation(prt)
        // Inject `firrtl.int.ltl.clocked_atom` + `clocked_delay` + `implication` + `firrtl.int.verif.assert`
        val u1Tpe = startV.getType
        val aa    = opApi.operationCreate(
          name = "firrtl.int.ltl.clocked_atom",
          location = loc,
          operands = Seq(startV, clkVal),
          namedAttributes = Seq(naApi.namedAttributeGet("edge".identifierGet, 0L.integerAttrGet(32.integerTypeGet))),
          resultsTypes = Some(Seq(u1Tpe))
        )
        body.appendOwnedOperation(aa)
        val ab    = opApi.operationCreate(
          name = "firrtl.int.ltl.clocked_atom",
          location = loc,
          operands = Seq(c1, clkVal),
          namedAttributes = Seq(naApi.namedAttributeGet("edge".identifierGet, 0L.integerAttrGet(32.integerTypeGet))),
          resultsTypes = Some(Seq(u1Tpe))
        )
        body.appendOwnedOperation(ab)
        val dly   = opApi.operationCreate(
          name = "firrtl.int.ltl.clocked_delay",
          location = loc,
          operands = Seq(ab.getResult(0), clkVal),
          namedAttributes = Seq(
            naApi.namedAttributeGet("delay".identifierGet, 1L.integerAttrGet(64.integerTypeGet)),
            naApi.namedAttributeGet("edge".identifierGet, 0L.integerAttrGet(32.integerTypeGet)),
            naApi.namedAttributeGet("length".identifierGet, 0L.integerAttrGet(64.integerTypeGet))
          ),
          resultsTypes = Some(Seq(u1Tpe))
        )
        body.appendOwnedOperation(dly)
        val imp   = opApi.operationCreate(
          name = "firrtl.int.ltl.implication",
          location = loc,
          operands = Seq(aa.getResult(0), dly.getResult(0)),
          resultsTypes = Some(Seq(u1Tpe))
        )
        body.appendOwnedOperation(imp)
        val va    = opApi.operationCreate(
          name = "firrtl.int.verif.assert",
          location = loc,
          operands = Seq(imp.getResult(0)),
          namedAttributes = Seq(
            naApi.namedAttributeGet("label".identifierGet, "mini_soc_ltl".stringAttrGet)
          )
        )
        body.appendOwnedOperation(va)
        mod

      for platform <- Seq(TargetPlatform.XilinxFpga, TargetPlatform.Simulation) do
        val res = withContext:
          val mod = buildMiniSoc()
          val cfg = GoldenGateConfig(
            platform = platform,
            coerceAsyncReset = true,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = true,
            preserveStateDontTouch = true,
            enableMemFreezeDrain = true,
            enableIcapBridge = (platform == TargetPlatform.XilinxFpga),
            fame1Transform = true,
            enableLayersForFpga = true
          )
          GoldenGatePipeline.compileToVerilog(mod, cfg)

        require(res.verilog.nonEmpty, s"[$platform] Empty Verilog")
        require(res.om.ltlMonitors.size == 1, s"[$platform] Expected 1 LTL monitor, got ${res.om.ltlMonitors.size}")
        require(res.om.events.size >= 2, s"[$platform] Expected >= 2 events (assert + LTL), got ${res.om.events.size}")
        require(res.om.prints.size == 1, s"[$platform] Expected 1 printf, got ${res.om.prints.size}")
        require(res.om.telemetrySlots.nonEmpty, s"[$platform] Expected telemetry slot")
        require(res.om.stateElements.nonEmpty, s"[$platform] Expected tracked stateElements")
        require(res.om.channels.nonEmpty, s"[$platform] Expected FAME-1 channels")
        require(res.rtlTs.isDefined, s"[$platform] Expected extracted rtlTs")
        require(res.rtlTs.get.states.nonEmpty, s"[$platform] Expected non-empty rtlTs states")

        // Verify emitted SystemVerilog actually parses and elaborates cleanly through real `circt-verilog --ir-hw`!
        verifyVerilogWithCirctVerilog(
          verilogText = res.verilog,
          topMod = res.om.topName,
          withXilinxStubs = (platform == TargetPlatform.XilinxFpga)
        )
end FameRound11FuzzSpec
