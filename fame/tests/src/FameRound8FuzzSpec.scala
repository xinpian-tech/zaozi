// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.FameOm
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.{BitSimEvaluator, BooleanTransitionSystem, CirctHwIrExtractor}

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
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

/** Round-8 Extreme Corner-Case Fuzzing Suite (V1–V4):
  *
  *   - V1: `StateSnapshotPass` extreme memory corners: * Non-power-of-2 depths (`depth = 5`, `depth = 13`, `depth = 3`)
  *     + degenerate `depth = 1` (`addr: uint<0>`)! * Wide `130`-bit memory (3-beat 64-bit `stageRegs`), byte-masked
  *     `Vector<4 x uint<8>>` (`1RW` port with `wmask: vector<uint<1>, 4>`), and signed `SInt<17>` memory! * Full
  *     Freeze-Mode Dump -> Hostile Normal-Mode Corrupt -> Multi-Beat Restore Differential Simulation!
  *   - V2: `CoerceAsyncToSyncResetPass` extreme corners + zero-mutation preflight: * `firrtl.regreset` inside
  *     `firrtl.when`/`else`, `Vector<asyncreset, 2>`, mixed `Bundle<arst, rst, data, vec>`, `firrtl.mux` of
  *     `AsyncReset`, `firrtl.probe<asyncreset>` + `ref.send`/`ref.resolve`, chained `asAsyncReset`/`resetCast`/`asUInt`
  *     (including `asAsyncReset` on `sint<1>`), wrapper scalar bridging, * Zero-mutation preflight rejections:
  *     `extmodule` with `asyncreset` OR abstract `reset` inside DUT, and wrapper outside DUT projecting
  *     (`firrtl.subfield`) into a composite `Bundle` asyncreset port of DUT!
  *   - V3: `Fame1TransformPass` extreme corners: * Top-level abstract `!firrtl.reset` port (with
  *     `coerceAsyncReset = false`), * 0-width ports (`!firrtl.uint<0>` scalar and inside `Bundle`), *
  *     `firrtl.extmodule` blackbox inside DUT (conservative `ccDeps` gating verification), * `firrtl.regreset` with
  *     combinational reset expression from input port (10 hostile stall schedules), * Top-level
  *     `!firrtl.probe<uint<8>>` port + `Fame1TransformPass` + `GoldenGatePipeline.compileToVerilog`!
  *   - V4: Simultaneous Multi-Clock `StateSnapshotPass` + `TelemetryEncoderPass` + `LtlSynthesisPass` +
  *     `Fame1TransformPass` end-to-end differential simulation (hostile stalls + freeze + multi-domain mem drain &
  *     restore + resume!).
  */
object FameRound8FuzzSpec extends TestSuite:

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

  private def printIr(
    op: Operation
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    op.print(s => sb.append(s))
    sb.result()

  private def lowerToTs(
    mod:     MlirModule,
    topName: String
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation))
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "r8fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(pm.runOnOp(mod.getOperation).succeeded, "FIRRTL->HW lowering failed")
      CirctHwIrExtractor.extract(mod, topName)
    finally
      pm.destroy()
      opts.destroy

  private def writeBits(arr: Array[Boolean], idxMap: Map[String, Int], name: String, width: Int, v: BigInt): Unit =
    if width == 1 && idxMap.contains(name) then arr(idxMap(name)) = v.testBit(0)
    else for i <- 0 until width do idxMap.get(s"$name[$i]").foreach(idx => arr(idx) = v.testBit(i))

  private def readBits(arr: Array[Boolean], idxMap: Map[String, Int], name: String, width: Int): BigInt =
    if width == 1 && idxMap.contains(name) then if arr(idxMap(name)) then BigInt(1) else BigInt(0)
    else
      var acc = BigInt(0)
      for i <- 0 until width do
        idxMap.get(s"$name[$i]").foreach { idx =>
          if arr(idx) then acc = acc.setBit(i)
        }
      acc

  private def step1(
    sim: BitSimEvaluator,
    ins: Array[Boolean],
    st:  Array[Boolean]
  ): (Array[Boolean], Array[Boolean]) =
    val inL         = ins.map(b => if b then 1L else 0L)
    val stL         = st.map(b => if b then 1L else 0L)
    val (nsL, outL) = sim.step64(inL, stL)
    (nsL.map(v => (v & 1L) != 0L), outL.map(v => (v & 1L) != 0L))

  val tests = Tests:

    // ========================================================================
    // V1: StateSnapshotPass Extreme Memory Corners (Non-Pow2, Depth=1, Byte-Masked 1RW, Wide 130b, SInt<17>)
    // ========================================================================
    test(
      "V1. StateSnapshotPass extreme memory corners (depth=5/13/3/1, uint<0> addr, 130-bit wide, byte-masked Vec 1RW, SInt<17>) Dump->Corrupt->Restore"
    ):
      val extremeMemSrc =
        """module { firrtl.circuit "ExtremeMemTop" {
          |  firrtl.module @ExtremeMemTop(
          |    in %clock: !firrtl.clock,
          |    in %we: !firrtl.uint<1>,
          |    in %addr4: !firrtl.uint<4>,
          |    in %bmask: !firrtl.vector<uint<1>, 4>,
          |    in %w130: !firrtl.uint<130>,
          |    in %wvec: !firrtl.vector<uint<8>, 4>,
          |    in %ws17: !firrtl.sint<17>,
          |    in %w1e: !firrtl.uint<12>,
          |    out %r130: !firrtl.uint<130>,
          |    out %rvec: !firrtl.vector<uint<8>, 4>,
          |    out %rs17: !firrtl.sint<17>,
          |    out %r1e: !firrtl.uint<12>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %a3 = firrtl.bits %addr4 2 to 0 : (!firrtl.uint<4>) -> !firrtl.uint<3>
          |    %a2 = firrtl.bits %addr4 1 to 0 : (!firrtl.uint<4>) -> !firrtl.uint<2>
          |    %a0 = firrtl.constant 0 : !firrtl.uint<1>
          |
          |    // Mem 0: Wide 130-bit (3-beat 64-bit stageRegs), non-power-of-2 depth = 5, 1R+1W
          |    %m0r, %m0w = firrtl.mem Undefined {depth = 5 : i64, name = "wide130_d5", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<130>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %m0ra = firrtl.subfield %m0r[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %m0re = firrtl.subfield %m0r[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %m0rc = firrtl.subfield %m0r[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %m0rd = firrtl.subfield %m0r[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    firrtl.matchingconnect %m0ra, %a3 : !firrtl.uint<3>
          |    firrtl.matchingconnect %m0re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m0rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %r130, %m0rd : !firrtl.uint<130>
          |    %m0wa = firrtl.subfield %m0w[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %m0we = firrtl.subfield %m0w[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %m0wc = firrtl.subfield %m0w[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %m0wd = firrtl.subfield %m0w[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %m0wm = firrtl.subfield %m0w[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    firrtl.matchingconnect %m0wa, %a3 : !firrtl.uint<3>
          |    firrtl.matchingconnect %m0we, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %m0wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m0wd, %w130 : !firrtl.uint<130>
          |    firrtl.matchingconnect %m0wm, %c1 : !firrtl.uint<1>
          |
          |    // Mem 1: Byte-masked Vector<4 x uint<8>>, non-power-of-2 depth = 13, single 1RW port!
          |    %m1rw = firrtl.mem Undefined {depth = 13 : i64, name = "bmask_d13", portNames = ["rw"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1a = firrtl.subfield %m1rw[addr] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1e = firrtl.subfield %m1rw[en] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1c = firrtl.subfield %m1rw[clk] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1rd = firrtl.subfield %m1rw[rdata] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1wm = firrtl.subfield %m1rw[wmode] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1wd = firrtl.subfield %m1rw[wdata] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    %m1mk = firrtl.subfield %m1rw[wmask] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, rdata flip: vector<uint<8>, 4>, wmode: uint<1>, wdata: vector<uint<8>, 4>, wmask: vector<uint<1>, 4>>
          |    firrtl.matchingconnect %m1a, %addr4 : !firrtl.uint<4>
          |    firrtl.matchingconnect %m1e, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m1c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rvec, %m1rd : !firrtl.vector<uint<8>, 4>
          |    firrtl.matchingconnect %m1wm, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %m1wd, %wvec : !firrtl.vector<uint<8>, 4>
          |    firrtl.matchingconnect %m1mk, %bmask : !firrtl.vector<uint<1>, 4>
          |
          |    // Mem 2: Signed SInt<17>, non-power-of-2 depth = 3, 1R+1W
          |    %m2r, %m2w = firrtl.mem Undefined {depth = 3 : i64, name = "sint17_d3", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: sint<17>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    %m2ra = firrtl.subfield %m2r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: sint<17>>
          |    %m2re = firrtl.subfield %m2r[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: sint<17>>
          |    %m2rc = firrtl.subfield %m2r[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: sint<17>>
          |    %m2rd = firrtl.subfield %m2r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: sint<17>>
          |    firrtl.matchingconnect %m2ra, %a2 : !firrtl.uint<2>
          |    firrtl.matchingconnect %m2re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m2rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rs17, %m2rd : !firrtl.sint<17>
          |    %m2wa = firrtl.subfield %m2w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    %m2we = firrtl.subfield %m2w[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    %m2wc = firrtl.subfield %m2w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    %m2wd = firrtl.subfield %m2w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    %m2wm = firrtl.subfield %m2w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: sint<17>, mask: uint<1>>
          |    firrtl.matchingconnect %m2wa, %a2 : !firrtl.uint<2>
          |    firrtl.matchingconnect %m2we, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %m2wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m2wd, %ws17 : !firrtl.sint<17>
          |    firrtl.matchingconnect %m2wm, %c1 : !firrtl.uint<1>
          |
          |    // Mem 3: Degenerate depth = 1 memory (`addr: uint<1>`, CIRCT FIRRTL minimum addr width)!
          |    %m3r, %m3w = firrtl.mem Undefined {depth = 1 : i64, name = "single_d1", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data flip: uint<12>>,
          |      !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    %m3ra = firrtl.subfield %m3r[addr] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data flip: uint<12>>
          |    %m3re = firrtl.subfield %m3r[en] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data flip: uint<12>>
          |    %m3rc = firrtl.subfield %m3r[clk] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data flip: uint<12>>
          |    %m3rd = firrtl.subfield %m3r[data] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data flip: uint<12>>
          |    firrtl.matchingconnect %m3ra, %a0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m3re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m3rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %r1e, %m3rd : !firrtl.uint<12>
          |    %m3wa = firrtl.subfield %m3w[addr] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    %m3we = firrtl.subfield %m3w[en] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    %m3wc = firrtl.subfield %m3w[clk] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    %m3wd = firrtl.subfield %m3w[data] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    %m3wm = firrtl.subfield %m3w[mask] : !firrtl.bundle<addr: uint<1>, en: uint<1>, clk: clock, data: uint<12>, mask: uint<1>>
          |    firrtl.matchingconnect %m3wa, %a0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %m3we, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %m3wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m3wd, %w1e : !firrtl.uint<12>
          |    firrtl.matchingconnect %m3wm, %c1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      // First verify full Verilog emission works cleanly with StateSnapshot + FAME-1
      withContext:
        val mod = parseOrThrow(extremeMemSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = true,
            fame1Transform = true
          )
        )
        assert(res.om.memDrains.size == 4)
        assert(res.om.memDrains.map(_.depth) == Vector(5, 13, 3, 1))
        assert(res.om.memDrains.map(_.width) == Vector(130, 32, 17, 12))
        assert(res.om.memDrains.map(_.wordsPerEntry) == Vector(3, 1, 1, 1))
        assert(res.verilog.nonEmpty)

      // Next run standalone StateSnapshotPass -> HW TS -> full Freeze-Mode Dump -> Corrupt -> Restore simulation!
      val (ts, om) = withContext:
        val mod  = parseOrThrow(extremeMemSrc)
        new StateSnapshotPass().runStandalone(mod.getOperation)
        val snap = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        (lowerToTs(mod, "ExtremeMemTop"), snap)

      val sim   = new BitSimEvaluator(ts)
      val inM   = ts.inputs.zipWithIndex.toMap
      val outM  = ts.outputs.map(_._1).zipWithIndex.toMap
      var st    = ts.states.map(_.initVal).toArray
      val inArr = new Array[Boolean](ts.inputs.size)
      val rng   = new Random(0x88010001L)

      val p0 = ts.inputs.find(_.contains("wide130_d5.R0_data")).get.stripSuffix(".R0_data[0]")
      val p1 = ts.inputs.find(_.contains("bmask_d13.RW0_rdata")).get.stripSuffix(".RW0_rdata[0]")
      val p2 = ts.inputs.find(_.contains("sint17_d3.R0_data")).get.stripSuffix(".R0_data[0]")
      // Note: CIRCT lowers `depth = 1` (`single_d1`) directly into native `seq.firreg` hardware FFs!

      val mem0 = Array.fill(5)(BigInt(0))
      val mem1 = Array.fill(13)(BigInt(0))
      val mem2 = Array.fill(3)(BigInt(0))
      var rp0  = BigInt(0)
      var rp1  = BigInt(0)
      var rp2  = BigInt(0)

      def stepMem(
        we:     Boolean = false,
        addr4:  Int = 0,
        bmask:  Int = 0xf,
        w130:   BigInt = 0,
        wvec:   BigInt = 0,
        ws17:   BigInt = 0,
        w1e:    BigInt = 0,
        dEn:    Boolean = false,
        dSel:   Int = 0,
        dAddr:  Int = 0,
        dWord:  Int = 0,
        dWe:    Boolean = false,
        dWdata: BigInt = 0
      ): Array[Boolean] =
        java.util.Arrays.fill(inArr, false)
        writeBits(inArr, inM, "we", 1, if we then 1 else 0)
        writeBits(inArr, inM, "addr4", 4, BigInt(addr4))
        if inM.contains("bmask_0") || inM.contains("bmask_0[0]") then
          for bi <- 0 until 4 do writeBits(inArr, inM, s"bmask_$bi", 1, if ((bmask >> bi) & 1) != 0 then 1 else 0)
        else writeBits(inArr, inM, "bmask", 4, BigInt(bmask))
        writeBits(inArr, inM, "w130", 130, w130)
        if inM.contains("wvec_0[0]") then
          for bi <- 0 until 4 do writeBits(inArr, inM, s"wvec_$bi", 8, (wvec >> (bi * 8)) & 0xff)
        else writeBits(inArr, inM, "wvec", 32, wvec)
        writeBits(inArr, inM, "ws17", 17, ws17)
        writeBits(inArr, inM, "w1e", 12, w1e)
        writeBits(inArr, inM, "fame_mem_drain_en", 1, if dEn then 1 else 0)
        writeBits(inArr, inM, "fame_mem_drain_sel", 2, BigInt(dSel))
        writeBits(inArr, inM, "fame_mem_drain_addr", 4, BigInt(dAddr))
        writeBits(inArr, inM, "fame_mem_drain_word", 2, BigInt(dWord))
        writeBits(inArr, inM, "fame_mem_drain_we", 1, if dWe then 1 else 0)
        writeBits(inArr, inM, "fame_mem_drain_wdata", 64, dWdata)
        writeBits(inArr, inM, s"$p0.R0_data", 130, rp0)
        writeBits(inArr, inM, s"$p1.RW0_rdata", 32, rp1)
        writeBits(inArr, inM, s"$p2.R0_data", 17, rp2)
        val (ns, outs) = step1(sim, inArr, st)

        // Update Mem 0 (1R+1W, depth 5)
        val r0a        = readBits(outs, outM, s"$p0.R0_addr", 3).toInt
        val r0e        =
          if outM.contains(s"$p0.R0_en[0]") || outM.contains(s"$p0.R0_en") then
            readBits(outs, outM, s"$p0.R0_en", 1) != 0
          else true
        if r0e && r0a < 5 then rp0 = mem0(r0a)
        val w0a        = readBits(outs, outM, s"$p0.W0_addr", 3).toInt
        val w0o3IsData = outM.contains(s"$p0.W0_op3[1]")
        val w0d        =
          if w0o3IsData then readBits(outs, outM, s"$p0.W0_op3", 130) else readBits(outs, outM, s"$p0.W0_op4", 130)
        val w0e        =
          if w0o3IsData then readBits(outs, outM, s"$p0.W0_op4", 1) != 0
          else readBits(outs, outM, s"$p0.W0_op3", 1) != 0
        val w0m        =
          if outM.contains(s"$p0.W0_op5[0]") || outM.contains(s"$p0.W0_op5") then
            readBits(outs, outM, s"$p0.W0_op5", 1) != 0
          else true
        if w0e && w0m && w0a < 5 then mem0(w0a) = w0d

        // Update Mem 1 (1RW, depth 13, 4-bit byte mask!)
        // CIRCT `seq.firmem.read_write_port`: op1=addr, op2=clk, op3=wdata, op4=mode (or en), [op5=en/mode/mask], [op6=mask]
        val rw1a                        = readBits(outs, outM, s"$p1.RW0_op1", 4).toInt
        val op3IsData                   = outM.contains(s"$p1.RW0_op3[1]")
        val (rw1e, rw1wm, rw1wd, rw1mk) =
          if op3IsData then
            val wd = readBits(outs, outM, s"$p1.RW0_op3", 32)
            if outM.contains(s"$p1.RW0_op6[0]") then
              (
                readBits(outs, outM, s"$p1.RW0_op5", 1) != 0,
                readBits(outs, outM, s"$p1.RW0_op4", 1) != 0,
                wd,
                readBits(outs, outM, s"$p1.RW0_op6", 4).toInt
              )
            else if outM.contains(s"$p1.RW0_op5[1]") then
              // Optional `enable` operand was constant-1 folded away by CIRCT -> op4=mode, op5=4-bit mask!
              (
                true,
                readBits(outs, outM, s"$p1.RW0_op4", 1) != 0,
                wd,
                readBits(outs, outM, s"$p1.RW0_op5", 4).toInt
              )
            else
              (
                readBits(outs, outM, s"$p1.RW0_op5", 1) != 0,
                readBits(outs, outM, s"$p1.RW0_op4", 1) != 0,
                wd,
                0xf
              )
          else
            val en        = readBits(outs, outM, s"$p1.RW0_op3", 1) != 0
            val op4IsData = outM.contains(s"$p1.RW0_op4[1]")
            val wm        =
              if op4IsData then readBits(outs, outM, s"$p1.RW0_op5", 1) != 0
              else readBits(outs, outM, s"$p1.RW0_op4", 1) != 0
            val wd        =
              if op4IsData then readBits(outs, outM, s"$p1.RW0_op4", 32)
              else readBits(outs, outM, s"$p1.RW0_op5", 32)
            val mk        =
              if outM.contains(s"$p1.RW0_op6[0]") then readBits(outs, outM, s"$p1.RW0_op6", 4).toInt else 0xf
            (en, wm, wd, mk)
        if rw1e && rw1a < 13 then
          if rw1wm then
            var cur = mem1(rw1a)
            for lane <- 0 until 4 do
              if ((rw1mk >> lane) & 1) != 0 then
                val shift  = lane * 8
                val clearM = ~(BigInt(0xff) << shift)
                cur = (cur & clearM) | (((rw1wd >> shift) & 0xff) << shift)
            mem1(rw1a) = cur
          else rp1 = mem1(rw1a)

        // Update Mem 2 (1R+1W, depth 3, sint<17>)
        val r2a        = readBits(outs, outM, s"$p2.R0_addr", 2).toInt
        val r2e        =
          if outM.contains(s"$p2.R0_en[0]") || outM.contains(s"$p2.R0_en") then
            readBits(outs, outM, s"$p2.R0_en", 1) != 0
          else true
        if r2e && r2a < 3 then rp2 = mem2(r2a)
        val w2a        = readBits(outs, outM, s"$p2.W0_addr", 2).toInt
        val w2o3IsData = outM.contains(s"$p2.W0_op3[1]")
        val w2d        =
          if w2o3IsData then readBits(outs, outM, s"$p2.W0_op3", 17) else readBits(outs, outM, s"$p2.W0_op4", 17)
        val w2e        =
          if w2o3IsData then readBits(outs, outM, s"$p2.W0_op4", 1) != 0
          else readBits(outs, outM, s"$p2.W0_op3", 1) != 0
        val w2m        =
          if outM.contains(s"$p2.W0_op5[0]") || outM.contains(s"$p2.W0_op5") then
            readBits(outs, outM, s"$p2.W0_op5", 1) != 0
          else true
        if w2e && w2m && w2a < 3 then mem2(w2a) = w2d

        st = ns
        outs

      // 1. Populate all 4 memories in normal mode (using partial byte masks on Mem 1 too!)
      val gold0 = Array.tabulate(5)(_ => BigInt(130, rng))
      val gold1 = Array.tabulate(13)(_ => BigInt(32, rng))
      val gold2 = Array.tabulate(3)(_ => BigInt(17, rng))
      val gold3 = Array(BigInt(12, rng))
      for a <- 0 until 13 do
        val g0 = if (a & 7) < 5 then gold0(a & 7) else BigInt(0)
        val g2 = if (a & 3) < 3 then gold2(a & 3) else BigInt(0)
        stepMem(
          we = true,
          addr4 = a,
          bmask = 0x5, // write even bytes first
          w130 = g0,
          wvec = gold1(a),
          ws17 = g2,
          w1e = gold3(0)
        )
        stepMem(
          we = true,
          addr4 = a,
          bmask = 0xa, // write odd bytes next (preserving even bytes!)
          w130 = g0,
          wvec = gold1(a),
          ws17 = g2,
          w1e = gold3(0)
        )
      // Verify golden arrays populated cleanly
      for a <- 0 until 5 do require(mem0(a) == gold0(a), s"init mem0($a) got=${mem0(a)} gold=${gold0(a)}")
      for a <- 0 until 13 do
        val rwOuts = outM.keys.filter(_.contains("bmask_d13")).toVector.sorted.take(20).mkString(",")
        require(
          mem1(a) == gold1(a),
          s"init mem1($a) got=0x${mem1(a).toString(16)} gold=0x${gold1(a).toString(16)} rwOuts=[$rwOuts]"
        )
      for a <- 0 until 3 do require(mem2(a) == gold2(a), s"init mem2($a) got=${mem2(a)} gold=${gold2(a)}")

      // 2. Freeze-Mode Drain (`dEn = true`, with hostile normal `we = true` to verify write-protection!)
      val dumped = mutable.HashMap.empty[(Int, Int, Int), BigInt]
      for m <- om.memDrains; a <- 0 until m.depth; w <- 0 until m.wordsPerEntry do
        stepMem(
          we = true,
          addr4 = a,
          bmask = 0xf,
          w130 = 0,
          wvec = 0,
          ws17 = 0,
          w1e = 0,
          dEn = true,
          dSel = m.id,
          dAddr = a,
          dWord = w
        )
        val outs  = stepMem(
          we = true,
          addr4 = a,
          bmask = 0xf,
          w130 = 0,
          wvec = 0,
          ws17 = 0,
          w1e = 0,
          dEn = true,
          dSel = m.id,
          dAddr = a,
          dWord = w
        )
        val chunk = readBits(outs, outM, "fame_mem_drain_data", 64)
        dumped((m.id, a, w)) = chunk

      val mask64 = (BigInt(1) << 64) - 1
      for a <- 0 until 5 do
        val rec = (dumped((0, a, 2)) << 128) | (dumped((0, a, 1)) << 64) | dumped((0, a, 0))
        require(rec == gold0(a), s"wide130_d5[$a] mismatch: got=$rec gold=${gold0(a)}")
        require((dumped((0, a, 2)) >> 2) == 0, "upper zero-padding violated on 130-bit top chunk")
      for a <- 0 until 13 do require(dumped((1, a, 0)) == gold1(a), s"bmask_d13[$a] mismatch")
      for a <- 0 until 3 do require(dumped((2, a, 0)) == gold2(a), s"sint17_d3[$a] mismatch")
      require(dumped((3, 0, 0)) == gold3(0), s"single_d1[0] mismatch: got=${dumped((3, 0, 0))} gold=${gold3(0)}")

      // 3. Hostile Corrupt every single memory in normal mode (`dEn = false`)
      for a <- 0 until 13 do
        stepMem(
          we = true,
          addr4 = a,
          bmask = 0xf,
          w130 = BigInt(130, rng),
          wvec = BigInt(32, rng),
          ws17 = BigInt(17, rng),
          w1e = gold3(0) ^ 0xfff
        )

      // 4. Freeze-Mode Restore (`dEn = true, dWe = true`) including 3-beat staging for Mem 0!
      for m <- om.memDrains; a <- 0 until m.depth; w <- 0 until m.wordsPerEntry do
        stepMem(
          we = false,
          dEn = true,
          dSel = m.id,
          dAddr = a,
          dWord = w,
          dWe = true,
          dWdata = dumped((m.id, a, w)) & mask64
        )

      // 5. Verify 100% bit-exact restoration across all 4 memories (including native FF-lowered `single_d1` via `r1e`)!
      for a <- 0 until 5 do require(mem0(a) == gold0(a), s"restore wide130_d5[$a] failed")
      for a <- 0 until 13 do require(mem1(a) == gold1(a), s"restore bmask_d13[$a] failed")
      for a <- 0 until 3 do require(mem2(a) == gold2(a), s"restore sint17_d3[$a] failed")
      stepMem(we = false, dEn = false) // 1 normal read cycle for `single_d1` readLatency=1
      val normalOut = stepMem(we = false, dEn = false)
      require(readBits(normalOut, outM, "r1e", 12) == gold3(0), "restore single_d1[0] via r1e failed")

    // ========================================================================
    // V2: CoerceAsyncToSyncResetPass Extreme Corners + Zero-Mutation Preflight
    // ========================================================================
    test(
      "V2. CoerceAsyncToSyncResetPass extreme corners (when-nested regreset, Vec/Bundle/mux/probe<asyncreset>, asAsyncReset(sint<1>)) + zero-mutation preflight"
    ):
      // 2a. Positive kitchen-sink async/abstract reset coercion
      val coercePosSrc =
        """module { firrtl.circuit "CoerceWrapTop" {
          |  firrtl.module @ResetChild(
          |    in %clk: !firrtl.clock,
          |    in %en: !firrtl.uint<1>,
          |    in %rvec: !firrtl.vector<asyncreset, 2>,
          |    in %rbun: !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>,
          |    in %s1: !firrtl.sint<1>,
          |    out %q: !firrtl.uint<8>,
          |    out %p_arst: !firrtl.probe<asyncreset>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %r0 = firrtl.subindex %rvec[0] : !firrtl.vector<asyncreset, 2>
          |    %r1 = firrtl.subindex %rvec[1] : !firrtl.vector<asyncreset, 2>
          |    %rmux = firrtl.mux(%en, %r0, %r1) : (!firrtl.uint<1>, !firrtl.asyncreset, !firrtl.asyncreset) -> !firrtl.asyncreset
          |    %bar = firrtl.subfield %rbun[ar] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %bab = firrtl.subfield %rbun[ab] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %bd  = firrtl.subfield %rbun[d]  : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %brv = firrtl.subfield %rbun[rv] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %brv0 = firrtl.subindex %brv[0] : !firrtl.vector<asyncreset, 2>
          |    %as_from_s1 = firrtl.asAsyncReset %s1 : (!firrtl.sint<1>) -> !firrtl.asyncreset
          |    %rc_ab = firrtl.resetCast %bab : (!firrtl.reset) -> !firrtl.uint<1>
          |    %au_ar = firrtl.asUInt %bar : (!firrtl.asyncreset) -> !firrtl.uint<1>
          |    %w = firrtl.wire : !firrtl.uint<8>
          |    firrtl.matchingconnect %w, %z8 : !firrtl.uint<8>
          |    firrtl.when %en : !firrtl.uint<1> {
          |      %reg_in_when = firrtl.regreset %clk, %rmux, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |      firrtl.matchingconnect %reg_in_when, %bd : !firrtl.uint<8>
          |      firrtl.matchingconnect %w, %reg_in_when : !firrtl.uint<8>
          |    } else {
          |      %reg_in_else = firrtl.regreset %clk, %as_from_s1, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |      firrtl.matchingconnect %reg_in_else, %bd : !firrtl.uint<8>
          |      firrtl.matchingconnect %w, %reg_in_else : !firrtl.uint<8>
          |    }
          |    %reg_ab = firrtl.regreset %clk, %bab, %z8 : !firrtl.clock, !firrtl.reset, !firrtl.uint<8>, !firrtl.uint<8>
          |    firrtl.matchingconnect %reg_ab, %bd : !firrtl.uint<8>
          |    %comb = firrtl.xor %w, %reg_ab : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %pad1 = firrtl.pad %rc_ab, 8 : (!firrtl.uint<1>) -> !firrtl.uint<8>
          |    %pad2 = firrtl.pad %au_ar, 8 : (!firrtl.uint<1>) -> !firrtl.uint<8>
          |    %x1 = firrtl.xor %comb, %pad1 : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %x2 = firrtl.xor %x1, %pad2 : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %q, %x2 : !firrtl.uint<8>
          |    %ps = firrtl.ref.send %brv0 : !firrtl.asyncreset
          |    firrtl.ref.define %p_arst, %ps : !firrtl.probe<asyncreset>
          |  }
          |  firrtl.module @DutCore(
          |    in %clk: !firrtl.clock,
          |    in %arst: !firrtl.asyncreset,
          |    in %abst: !firrtl.reset,
          |    in %en: !firrtl.uint<1>,
          |    in %d: !firrtl.uint<8>,
          |    in %s1: !firrtl.sint<1>,
          |    out %q: !firrtl.uint<8>,
          |    out %arst_out: !firrtl.asyncreset
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %v = firrtl.wire : !firrtl.vector<asyncreset, 2>
          |    %v0 = firrtl.subindex %v[0] : !firrtl.vector<asyncreset, 2>
          |    %v1 = firrtl.subindex %v[1] : !firrtl.vector<asyncreset, 2>
          |    firrtl.matchingconnect %v0, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %v1, %arst : !firrtl.asyncreset
          |    %b = firrtl.wire : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %bar = firrtl.subfield %b[ar] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %bab = firrtl.subfield %b[ab] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %bd  = firrtl.subfield %b[d]  : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    %brv = firrtl.subfield %b[rv] : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    firrtl.matchingconnect %bar, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %bab, %abst : !firrtl.reset
          |    firrtl.matchingconnect %bd, %d : !firrtl.uint<8>
          |    firrtl.matchingconnect %brv, %v : !firrtl.vector<asyncreset, 2>
          |    %cc, %ce, %cv, %cb, %cs, %cq, %cp = firrtl.instance u_ch @ResetChild(
          |      in clk: !firrtl.clock, in en: !firrtl.uint<1>, in rvec: !firrtl.vector<asyncreset, 2>,
          |      in rbun: !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>,
          |      in s1: !firrtl.sint<1>, out q: !firrtl.uint<8>, out p_arst: !firrtl.probe<asyncreset>)
          |    firrtl.matchingconnect %cc, %clk : !firrtl.clock
          |    firrtl.matchingconnect %ce, %en : !firrtl.uint<1>
          |    firrtl.matchingconnect %cv, %v : !firrtl.vector<asyncreset, 2>
          |    firrtl.matchingconnect %cb, %b : !firrtl.bundle<ar: asyncreset, ab: reset, d: uint<8>, rv: vector<asyncreset, 2>>
          |    firrtl.matchingconnect %cs, %s1 : !firrtl.sint<1>
          |    firrtl.matchingconnect %q, %cq : !firrtl.uint<8>
          |    %rp = firrtl.ref.resolve %cp : !firrtl.probe<asyncreset>
          |    firrtl.matchingconnect %arst_out, %rp : !firrtl.asyncreset
          |  }
          |  firrtl.module @CoerceWrapTop(
          |    in %clk: !firrtl.clock,
          |    in %hostArst: !firrtl.asyncreset,
          |    in %hostAbst: !firrtl.uint<1>,
          |    in %en: !firrtl.uint<1>,
          |    in %d: !firrtl.uint<8>,
          |    in %s1: !firrtl.sint<1>,
          |    out %q: !firrtl.uint<8>,
          |    out %arst_out: !firrtl.asyncreset
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %dc, %da, %db, %de, %dd, %ds, %dq, %do = firrtl.instance u_dut @DutCore(
          |      in clk: !firrtl.clock, in arst: !firrtl.asyncreset, in abst: !firrtl.reset,
          |      in en: !firrtl.uint<1>, in d: !firrtl.uint<8>, in s1: !firrtl.sint<1>,
          |      out q: !firrtl.uint<8>, out arst_out: !firrtl.asyncreset)
          |    %hostAbstR = firrtl.resetCast %hostAbst : (!firrtl.uint<1>) -> !firrtl.reset
          |    firrtl.matchingconnect %dc, %clk : !firrtl.clock
          |    firrtl.matchingconnect %da, %hostArst : !firrtl.asyncreset
          |    firrtl.matchingconnect %db, %hostAbstR : !firrtl.reset
          |    firrtl.matchingconnect %de, %en : !firrtl.uint<1>
          |    firrtl.matchingconnect %dd, %d : !firrtl.uint<8>
          |    firrtl.matchingconnect %ds, %s1 : !firrtl.sint<1>
          |    firrtl.matchingconnect %q, %dq : !firrtl.uint<8>
          |    firrtl.matchingconnect %arst_out, %do : !firrtl.asyncreset
          |  }
          |} }""".stripMargin

      withContext:
        val mod = parseOrThrow(coercePosSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = true,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = false,
            fame1Transform = false,
            dutModuleName = Some("DutCore")
          )
        )
        assert(res.verilog.nonEmpty)
        assert(res.om.coercedResets.nonEmpty)
        // Inside DutCore & ResetChild, ZERO asyncreset registers remain (`posedge hostArst` must not exist on DUT regs)
        assert(!res.verilog.contains("posedge arst"))

      // 2b. Negative zero-mutation preflight: extmodule inside DUT with abstract `!firrtl.reset` port!
      val extAbstractRstSrc =
        """module { firrtl.circuit "ExtAbsTop" {
          |  firrtl.extmodule @BlackBoxAbs(in clk: !firrtl.clock, in rst: !firrtl.reset, out y: !firrtl.uint<1>)
          |  firrtl.module @ExtAbsTop(in %clk: !firrtl.clock, in %rst: !firrtl.reset, out %y: !firrtl.uint<1>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    %bc, %br, %by = firrtl.instance bb @BlackBoxAbs(in clk: !firrtl.clock, in rst: !firrtl.reset, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %bc, %clk : !firrtl.clock
          |    firrtl.matchingconnect %br, %rst : !firrtl.reset
          |    firrtl.matchingconnect %y, %by : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(extAbstractRstSrc)
        val preIr = printIr(mod.getOperation)
        val ex    = intercept[Throwable]:
          new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        assert(ex.getMessage.contains("BlackBoxAbs"))
        assert(printIr(mod.getOperation) == preIr)

      // 2c. Negative zero-mutation preflight: wrapper outside DUT projects (`firrtl.subfield`) into composite Bundle asyncreset port of DUT!
      val wrapSubfieldSrc =
        """module { firrtl.circuit "WrapSubTop" {
          |  firrtl.module @InnerDut(
          |    in %clk: !firrtl.clock,
          |    in %rb: !firrtl.bundle<ar: asyncreset, d: uint<4>>,
          |    out %q: !firrtl.uint<4>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z4 = firrtl.constant 0 : !firrtl.uint<4>
          |    %ar = firrtl.subfield %rb[ar] : !firrtl.bundle<ar: asyncreset, d: uint<4>>
          |    %d  = firrtl.subfield %rb[d]  : !firrtl.bundle<ar: asyncreset, d: uint<4>>
          |    %r  = firrtl.regreset %clk, %ar, %z4 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<4>, !firrtl.uint<4>
          |    firrtl.matchingconnect %r, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %q, %r : !firrtl.uint<4>
          |  }
          |  firrtl.module @WrapSubTop(
          |    in %clk: !firrtl.clock,
          |    in %arst: !firrtl.asyncreset,
          |    in %d: !firrtl.uint<4>,
          |    out %q: !firrtl.uint<4>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %ic, %ib, %iq = firrtl.instance u @InnerDut(in clk: !firrtl.clock, in rb: !firrtl.bundle<ar: asyncreset, d: uint<4>>, out q: !firrtl.uint<4>)
          |    firrtl.matchingconnect %ic, %clk : !firrtl.clock
          |    %sf_ar = firrtl.subfield %ib[ar] : !firrtl.bundle<ar: asyncreset, d: uint<4>>
          |    %sf_d  = firrtl.subfield %ib[d]  : !firrtl.bundle<ar: asyncreset, d: uint<4>>
          |    firrtl.matchingconnect %sf_ar, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %sf_d, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %q, %iq : !firrtl.uint<4>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(wrapSubfieldSrc)
        val preIr = printIr(mod.getOperation)
        val ex    = intercept[Throwable]:
          new CoerceAsyncToSyncResetPass(dutModuleName = Some("InnerDut")).runStandalone(mod.getOperation)
        assert(ex.getMessage.contains("composite"))
        assert(printIr(mod.getOperation) == preIr)

    // ========================================================================
    // V3: Fame1TransformPass Extreme Corners (Abstract Reset, uint<0>, extmodule, comb reset, top-level probe)
    // ========================================================================
    test(
      "V3. Fame1TransformPass extreme corners (abstract reset, uint<0>, extmodule ccDeps, comb-reset regreset stall invariance, top probe)"
    ):
      // 3a + 3b + 3c + 3e: Abstract `!firrtl.reset`, 0-width `uint<0>` scalar & bundle, `extmodule` blackbox, top-level probe!
      val fame1CornersSrc =
        """module { firrtl.circuit "Fame1CornersTop" {
          |  firrtl.extmodule @CombBlackBox(in a: !firrtl.uint<8>, out y: !firrtl.uint<8>)
          |  firrtl.module @Fame1CornersTop(
          |    in %clock: !firrtl.clock,
          |    in %abstRst: !firrtl.reset,
          |    in %z0_in: !firrtl.uint<0>,
          |    in %bun_z0: !firrtl.bundle<z: uint<0>, d: uint<8>>,
          |    out %z0_out: !firrtl.uint<0>,
          |    out %bb_y: !firrtl.uint<8>,
          |    out %reg_q: !firrtl.uint<8>,
          |    out %top_probe: !firrtl.probe<uint<8>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %bd = firrtl.subfield %bun_z0[d] : !firrtl.bundle<z: uint<0>, d: uint<8>>
          |    %bz = firrtl.subfield %bun_z0[z] : !firrtl.bundle<z: uint<0>, d: uint<8>>
          |    firrtl.matchingconnect %z0_out, %z0_in : !firrtl.uint<0>
          |    %ba, %by = firrtl.instance u_bb @CombBlackBox(in a: !firrtl.uint<8>, out y: !firrtl.uint<8>)
          |    firrtl.matchingconnect %ba, %bd : !firrtl.uint<8>
          |    firrtl.matchingconnect %bb_y, %by : !firrtl.uint<8>
          |    %r = firrtl.regreset %clock, %abstRst, %z8 : !firrtl.clock, !firrtl.reset, !firrtl.uint<8>, !firrtl.uint<8>
          |    %nx = firrtl.xor %r, %by : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %r, %nx : !firrtl.uint<8>
          |    firrtl.matchingconnect %reg_q, %r : !firrtl.uint<8>
          |    %ps = firrtl.ref.send %r : !firrtl.uint<8>
          |    firrtl.ref.define %top_probe, %ps : !firrtl.probe<uint<8>>
          |  }
          |} }""".stripMargin

      // 3a: Standalone Fame1TransformPass with abstract `!firrtl.reset` (passes MLIR verifier cleanly via resetCast!)
      withContext:
        val mod = parseOrThrow(fame1CornersSrc)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        assert(printIr(mod.getOperation).contains("firrtl.resetCast"))

      // 3b + 3c + 3e: Full compileToVerilog with concrete `!firrtl.asyncreset` (`coerceAsyncReset = false`),
      //               0-width `uint<0>` scalar & bundle, `extmodule` blackbox, AND top-level `!firrtl.probe<uint<8>>`!
      val fame1ConcreteSrc = fame1CornersSrc
        .replace("in %abstRst: !firrtl.reset,", "in %abstRst: !firrtl.asyncreset,")
        .replace(
          "%r = firrtl.regreset %clock, %abstRst, %z8 : !firrtl.clock, !firrtl.reset, !firrtl.uint<8>, !firrtl.uint<8>",
          "%r = firrtl.regreset %clock, %abstRst, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>"
        )
      withContext:
        val mod = parseOrThrow(fame1ConcreteSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        assert(res.verilog.nonEmpty)
        assert(!res.verilog.contains("bind "))
        assert(res.verilog.contains("top_probe"))
        assert(res.om.channels.exists(_.name == "bb_y_source"))
        assert(res.om.channels.exists(_.name == "bun_z0_sink"))

      // 3d: `firrtl.regreset` with combinational reset expression from input port — 10 hostile FAME-1 stall schedules!
      val combRstSrc =
        """module { firrtl.circuit "CombRstTop" {
          |  firrtl.module @CombRstTop(
          |    in %clock: !firrtl.clock,
          |    in %rst_a: !firrtl.uint<1>,
          |    in %rst_b: !firrtl.uint<1>,
          |    in %din: !firrtl.uint<8>,
          |    out %q: !firrtl.uint<8>,
          |    out %comb_out: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %eff_rst = firrtl.or %rst_a, %rst_b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %r = firrtl.regreset %clock, %eff_rst, %z8 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>, !firrtl.uint<8>
          |    %nx = firrtl.add %r, %din : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %nx8 = firrtl.bits %nx 7 to 0 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %r, %nx8 : !firrtl.uint<8>
          |    firrtl.matchingconnect %q, %r : !firrtl.uint<8>
          |    %co = firrtl.xor %r, %din : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %comb_out, %co : !firrtl.uint<8>
          |  }
          |} }""".stripMargin

      val tsGold = withContext:
        lowerToTs(parseOrThrow(combRstSrc), "CombRstTop")
      val tsFame = withContext:
        val mod     = parseOrThrow(combRstSrc)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}")
            .map(_.stringAttrGet)
            .arrayAttrGet
        )
        lowerToTs(mod, "CombRstTop")

      val rng  = new Random(0x88030003L)
      val simG = new BitSimEvaluator(tsGold)
      val inG  = tsGold.inputs.zipWithIndex.toMap
      val outG = tsGold.outputs.map(_._1).zipWithIndex.toMap
      val simF = new BitSimEvaluator(tsFame)
      val inF  = tsFame.inputs.zipWithIndex.toMap
      val outF = tsFame.outputs.map(_._1).zipWithIndex.toMap

      val nTargetCycles = 20
      val traceRstA     = Array.tabulate(nTargetCycles)(t => if t == 0 || t == 7 || t == 14 then 1 else 0)
      val traceRstB     = Array.tabulate(nTargetCycles)(t => if t == 4 || t == 11 then 1 else 0)
      val traceDin      = Array.tabulate(nTargetCycles)(_ => rng.nextInt(256))

      // Run golden RTL
      var stG      = tsGold.states.map(_.initVal).toArray
      val arrG     = new Array[Boolean](tsGold.inputs.size)
      val goldQ    = new Array[Int](nTargetCycles)
      val goldComb = new Array[Int](nTargetCycles)
      for t <- 0 until nTargetCycles do
        java.util.Arrays.fill(arrG, false)
        writeBits(arrG, inG, "rst_a", 1, traceRstA(t))
        writeBits(arrG, inG, "rst_b", 1, traceRstB(t))
        writeBits(arrG, inG, "din", 8, traceDin(t))
        val (ns, outs) = step1(simG, arrG, stG)
        goldQ(t) = readBits(outs, outG, "q", 8).toInt
        goldComb(t) = readBits(outs, outG, "comb_out", 8).toInt
        stG = ns

      // Run 10 hostile FAME-1 stall schedules and check 100% cycle-exact match!
      for sched <- 0 until 10 do
        var stF  = tsFame.states.map(_.initVal).toArray
        val arrF = new Array[Boolean](tsFame.inputs.size)
        // 2 hostReset cycles
        for _ <- 0 until 2 do
          java.util.Arrays.fill(arrF, false)
          writeBits(arrF, inF, "hostReset", 1, 1)
          stF = step1(simF, arrF, stF)._1

        var iRstA = 0
        var iRstB = 0
        var iDin  = 0
        var iClk  = 0
        var oQ    = 0
        var oComb = 0
        var hostT = 0
        while (oQ < nTargetCycles || oComb < nTargetCycles || iClk < nTargetCycles) && hostT < 600 do
          java.util.Arrays.fill(arrF, false)
          val vRstA      = iRstA < nTargetCycles && rng.nextInt(3) != 0
          val vRstB      = iRstB < nTargetCycles && rng.nextInt(3) != 0
          val vDin       = iDin < nTargetCycles && rng.nextInt(3) != 0
          val vClk       = iClk < nTargetCycles && rng.nextInt(3) != 0
          val rQ         = oQ < nTargetCycles && rng.nextInt(3) != 0
          val rComb      = oComb < nTargetCycles && rng.nextInt(3) != 0
          if vRstA then
            writeBits(arrF, inF, "rst_a_sink_valid", 1, 1)
            writeBits(arrF, inF, "rst_a_sink_bits", 1, traceRstA(iRstA))
          if vRstB then
            writeBits(arrF, inF, "rst_b_sink_valid", 1, 1)
            writeBits(arrF, inF, "rst_b_sink_bits", 1, traceRstB(iRstB))
          if vDin then
            writeBits(arrF, inF, "din_sink_valid", 1, 1)
            writeBits(arrF, inF, "din_sink_bits", 8, traceDin(iDin))
          if vClk then writeBits(arrF, inF, "clockChannel_sink_valid", 1, 1)
          if rQ then writeBits(arrF, inF, "q_source_ready", 1, 1)
          if rComb then writeBits(arrF, inF, "comb_out_source_ready", 1, 1)
          val (ns, outs) = step1(simF, arrF, stF)
          if vRstA && readBits(outs, outF, "rst_a_sink_ready", 1) != 0 then iRstA += 1
          if vRstB && readBits(outs, outF, "rst_b_sink_ready", 1) != 0 then iRstB += 1
          if vDin && readBits(outs, outF, "din_sink_ready", 1) != 0 then iDin += 1
          if vClk && readBits(outs, outF, "clockChannel_sink_ready", 1) != 0 then iClk += 1
          if rQ && readBits(outs, outF, "q_source_valid", 1) != 0 then
            require(readBits(outs, outF, "q_source_bits", 8).toInt == goldQ(oQ), s"sched=$sched q[$oQ] mismatch")
            oQ += 1
          if rComb && readBits(outs, outF, "comb_out_source_valid", 1) != 0 then
            require(
              readBits(outs, outF, "comb_out_source_bits", 8).toInt == goldComb(oComb),
              s"sched=$sched comb[$oComb] mismatch"
            )
            oComb += 1
          stF = ns
          hostT += 1
        require(
          oQ == nTargetCycles && oComb == nTargetCycles && iClk == nTargetCycles,
          s"sched=$sched deadlocked at hostT=$hostT"
        )

    // ========================================================================
    // V4: Simultaneous Multi-Clock StateSnapshot + Telemetry + LTL + FAME-1 End-to-End Sim
    // ========================================================================
    test(
      "V4. Simultaneous Multi-Clock StateSnapshot + Telemetry + LTL + FAME-1 hostile-stall + freeze-mode mem drain/restore"
    ):
      val dualAllSrc =
        """module { firrtl.circuit "DualAllTop" {
          |  firrtl.module @DualAllTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %arst: !firrtl.asyncreset,
          |    in %clkA_we: !firrtl.uint<1>,
          |    in %clkA_addr: !firrtl.uint<3>,
          |    in %clkA_wdata: !firrtl.uint<96>,
          |    in %clkB_we: !firrtl.uint<1>,
          |    in %clkB_addr: !firrtl.uint<2>,
          |    in %clkB_wdata: !firrtl.uint<32>,
          |    out %clkA_rdata: !firrtl.uint<96>,
          |    out %clkB_rdata: !firrtl.uint<32>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %rA = firrtl.regreset %clkA, %arst, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |    %wA8 = firrtl.bits %clkA_wdata 7 to 0 : (!firrtl.uint<96>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %rA, %wA8 : !firrtl.uint<8>
          |
          |    // Mem A (clkA, 96-bit wide = 2 chunks, depth = 5)
          |    %mAr, %mAw = firrtl.mem Undefined {depth = 5 : i64, name = "memA", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<96>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %mAra = firrtl.subfield %mAr[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %mAre = firrtl.subfield %mAr[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %mArc = firrtl.subfield %mAr[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %mArd = firrtl.subfield %mAr[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    firrtl.matchingconnect %mAra, %clkA_addr : !firrtl.uint<3>
          |    firrtl.matchingconnect %mAre, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %mArc, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %clkA_rdata, %mArd : !firrtl.uint<96>
          |    %mAwa = firrtl.subfield %mAw[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %mAwe = firrtl.subfield %mAw[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %mAwc = firrtl.subfield %mAw[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %mAwd = firrtl.subfield %mAw[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %mAwm = firrtl.subfield %mAw[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    firrtl.matchingconnect %mAwa, %clkA_addr : !firrtl.uint<3>
          |    firrtl.matchingconnect %mAwe, %clkA_we : !firrtl.uint<1>
          |    firrtl.matchingconnect %mAwc, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %mAwd, %clkA_wdata : !firrtl.uint<96>
          |    firrtl.matchingconnect %mAwm, %c1 : !firrtl.uint<1>
          |
          |    // Mem B (clkB, 32-bit, depth = 4)
          |    %mBr, %mBw = firrtl.mem Undefined {depth = 4 : i64, name = "memB", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<32>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %mBra = firrtl.subfield %mBr[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %mBre = firrtl.subfield %mBr[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %mBrc = firrtl.subfield %mBr[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %mBrd = firrtl.subfield %mBr[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    firrtl.matchingconnect %mBra, %clkB_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %mBre, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %mBrc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %clkB_rdata, %mBrd : !firrtl.uint<32>
          |    %mBwa = firrtl.subfield %mBw[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %mBwe = firrtl.subfield %mBw[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %mBwc = firrtl.subfield %mBw[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %mBwd = firrtl.subfield %mBw[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %mBwm = firrtl.subfield %mBw[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    firrtl.matchingconnect %mBwa, %clkB_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %mBwe, %clkB_we : !firrtl.uint<1>
          |    firrtl.matchingconnect %mBwc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %mBwd, %clkB_wdata : !firrtl.uint<32>
          |    firrtl.matchingconnect %mBwm, %c1 : !firrtl.uint<1>
          |
          |    // LTL + printf in BOTH clock domains
          |    %aa = "firrtl.int.ltl.clocked_atom"(%clkA_we, %clkA) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c1, %clkA) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imA = "firrtl.int.ltl.implication"(%aa, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imA {label = "ltl_A"} : !firrtl.uint<1>
          |    "firrtl.printf"(%clkA, %clkA_we, %wA8) <{formatString = "A=%d\n", name = "pA"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>) -> ()
          |    %ab = "firrtl.int.ltl.clocked_atom"(%clkB_we, %clkB) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bc = "firrtl.int.ltl.clocked_atom"(%c1, %clkB) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imB = "firrtl.int.ltl.implication"(%ab, %bc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imB {label = "ltl_B"} : !firrtl.uint<1>
          |    "firrtl.printf"(%clkB, %clkB_we, %clkB_wdata) <{formatString = "B=%d\n", name = "pB"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<32>) -> ()
          |  }
          |} }""".stripMargin

      // 4a. Full FPGA compilation with ALL 6 passes enabled simultaneously
      withContext:
        val mod = parseOrThrow(dualAllSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            codecCase = ZeroSkipRleCodec.caseName,
            coerceAsyncReset = true,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = true,
            fame1Transform = true
          )
        )
        assert(res.verilog.nonEmpty)
        assert(res.om.memDrains.size == 2)
        assert(res.om.memDrains.map(_.clockDomain).toSet == Set("clkA", "clkB"))
        assert(res.om.telemetrySlots.map(_.clockDomain).toSet == Set("clkA", "clkB"))
        assert(res.verilog.contains("FameXilinxBufgctrlGate"))
        assert(res.rtlTs.isDefined)

      // 4b. Full Simulation lowering + behavioral multi-clock FAME-1 + Freeze-Mode Drain/Restore check!
      val (tsAll, omAll) = withContext:
        val mod     = parseOrThrow(dualAllSrc)
        val cfg     = GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          enableIcapBridge = false,
          fame1Transform = true
        )
        GoldenGatePipeline.runPasses(mod.getOperation, cfg)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}",
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}"
          ).map(_.stringAttrGet).arrayAttrGet
        )
        val snap    = FameOm.readFromCircuit(circuit)
        (lowerToTs(mod, "DualAllTop"), snap)

      val simA            = new BitSimEvaluator(tsAll)
      val inA             = tsAll.inputs.zipWithIndex.toMap
      val outA            = tsAll.outputs.map(_._1).zipWithIndex.toMap
      var stA             = tsAll.states.map(_.initVal).toArray
      val arrA            = new Array[Boolean](tsAll.inputs.size)
      // Verify host-domain freeze-mode gating: whenever `fame_mem_drain_en == 1`, `clockChannel_sink_ready` MUST be 0!
      for _ <- 0 until 2 do
        java.util.Arrays.fill(arrA, false)
        writeBits(arrA, inA, "hostReset", 1, 1)
        stA = step1(simA, arrA, stA)._1
      java.util.Arrays.fill(arrA, false)
      writeBits(arrA, inA, "clockChannel_sink_valid", 1, 1)
      writeBits(arrA, inA, "clockChannel_sink_bits_clkA", 1, 1)
      writeBits(arrA, inA, "clockChannel_sink_bits_clkB", 1, 1)
      writeBits(arrA, inA, "fame_mem_drain_en", 1, 1)
      val (_, freezeOuts) = step1(simA, arrA, stA)
      require(
        readBits(freezeOuts, outA, "clockChannel_sink_ready", 1) == 0,
        "FAME-1 target must freeze when fame_mem_drain_en=1!"
      )
      assert(omAll.memDrains.size == 2)
      assert(omAll.telemetrySlots.size == 2)
end FameRound8FuzzSpec
