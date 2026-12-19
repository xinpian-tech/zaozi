// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.default.given_GeneratorApi
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*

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

/** Round-12 Fuzzing Suite (Z1–Z4): Bit-Accurate Hardware Simulation of Generated FAME Hardware:
  *
  *   - Z1: `StateSnapshotPass` `FameMemDrain` hardware bit-simulation & aggregate-type memory fuzzer: * Multi-memory
  *     hierarchy (top 16x32 `1R+1W` UInt, top 8x130 multi-chunk `1RW` UInt, child 8x32 byte-masked
  *     `Vector<UInt<8>, 4>`, child 8x16 `SInt<16>` `readLatency=0`), * Verifies `StateSnapshotPass` +
  *     `Fame1TransformPass` lowering, multi-word staging registers, write-protection under `fame_mem_drain_en=1`,
  *     chunk-by-chunk restore + readback, and normal-mode read/write isolation!
  *   - Z2: `TelemetryEncoderPass` hardware bit-simulation for BOTH `ZeroSkipRleCodec` AND `SparseChunkCodec`: *
  *     Multi-chunk event bank (`> payloadW` events so 8-bit `chunkIdx` mode activates!), * Simultaneous Assert + Cover
  *     + Printf firing under random `telemetry_ready` backpressure (100% Ready-Valid flit stability invariant: once
  *     `valid && !ready`, `flit` MUST NEVER change until `ready == 1`!), * Narrow `flitWidth = 32` with 10 prints
  *     (`printId = 0..9` > 3-bit `idW` overflow stress!).
  *   - Z3: `Fame1TransformPass` multi-clock & freeze-mode hardware bit-simulation fuzzer: * 2-domain multi-clock DUT
  *     (`clk_fast` + `clk_slow`) with Sink + Source + `FameMemDrain`, * Randomized host stalls (`sink_valid`,
  *     `source_ready`, `clock_sink_valid`, `fame_mem_drain_en`), * Verifies 100% stall-invariant target outputs against
  *     golden un-stalled reference AND verifies `fame_mem_drain_en=1` freezes ALL target clocks while enabling
  *     `fame_mem_drain_clk`!
  *   - Z4: `FameProtocols` (`FameTokenFlitProtocol`, `FameTelemetryProtocol`, `FameSnapshotProtocol`,
  *     `FameClockProtocol`, `FameResetProtocol`) negotiation + mismatch rejection + `FameSynthekeBridgeExporter` +
  *     `FameTelemetrySlot` end-to-end compilation!
  */
object FameRound12FuzzSpec extends TestSuite:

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
      require(pm.lowFIRRTLToHW(opts, "r12fuzz.fir").succeeded, "lowFIRRTLToHW failed")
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

  val tests = Tests:

    // ========================================================================
    // Z1: StateSnapshotPass FameMemDrain Hardware Bit-Simulation & Aggregate Mem Fuzzer
    // ========================================================================
    test(
      "Z1. StateSnapshotPass FameMemDrain hardware bit-simulation (multi-mem, 130b multi-chunk, Vec/SInt, RW & 1R+1W)"
    ):
      // 4 heterogeneous memories across 2 hierarchy levels:
      //   mem 0 (top): `mem_u32`  — 16 x UInt<32>, 1R + 1W, readLatency=1
      //   mem 1 (top): `mem_w130` — 8 x UInt<130>, 1RW, readLatency=1 (3 x 64-bit chunks!)
      //   mem 2 (sub): `mem_vec`  — 8 x Vec<4, UInt<8>>, 1R + 1W with Vec<4, UInt<1>> byte mask!
      //   mem 3 (sub): `mem_s16`  — 8 x SInt<16>, 1R + 1W, readLatency=0 (combinational read!)
      val multiMemFirrtl =
        """firrtl.circuit "MemDrainDut" {
          |  firrtl.module @MemSub(
          |    in  %clock: !firrtl.clock,
          |    in  %we:    !firrtl.uint<1>,
          |    in  %addr:  !firrtl.uint<3>,
          |    in  %wvec:  !firrtl.vector<uint<8>, 4>,
          |    in  %ws16:  !firrtl.sint<16>,
          |    out %rvec:  !firrtl.vector<uint<8>, 4>,
          |    out %rs16:  !firrtl.sint<16>
          |  ) {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %mv_r, %mv_w = firrtl.mem Undefined {depth = 8 : i64, name = "mem_vec", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: vector<uint<8>, 4>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    %mv_r_clk = firrtl.subfield %mv_r[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: vector<uint<8>, 4>>
          |    %mv_r_en  = firrtl.subfield %mv_r[en]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: vector<uint<8>, 4>>
          |    %mv_r_ad  = firrtl.subfield %mv_r[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: vector<uint<8>, 4>>
          |    %mv_r_dt  = firrtl.subfield %mv_r[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: vector<uint<8>, 4>>
          |    firrtl.matchingconnect %mv_r_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %mv_r_en,  %c1    : !firrtl.uint<1>
          |    firrtl.matchingconnect %mv_r_ad,  %addr  : !firrtl.uint<3>
          |    firrtl.matchingconnect %rvec,     %mv_r_dt : !firrtl.vector<uint<8>, 4>
          |    %mv_w_clk = firrtl.subfield %mv_w[clk]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    %mv_w_en  = firrtl.subfield %mv_w[en]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    %mv_w_ad  = firrtl.subfield %mv_w[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    %mv_w_dt  = firrtl.subfield %mv_w[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    %mv_w_mk  = firrtl.subfield %mv_w[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: vector<uint<8>, 4>, mask: vector<uint<1>, 4>>
          |    firrtl.matchingconnect %mv_w_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %mv_w_en,  %we    : !firrtl.uint<1>
          |    firrtl.matchingconnect %mv_w_ad,  %addr  : !firrtl.uint<3>
          |    firrtl.matchingconnect %mv_w_dt,  %wvec  : !firrtl.vector<uint<8>, 4>
          |    %mk4 = firrtl.constant 15 : !firrtl.uint<4>
          |    %mk_vec = firrtl.bitcast %mk4 : (!firrtl.uint<4>) -> !firrtl.vector<uint<1>, 4>
          |    firrtl.matchingconnect %mv_w_mk, %mk_vec : !firrtl.vector<uint<1>, 4>
          |
          |    %ms_r, %ms_w = firrtl.mem Undefined {depth = 8 : i64, name = "mem_s16", portNames = ["r", "w"], readLatency = 0 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: sint<16>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    %ms_r_clk = firrtl.subfield %ms_r[clk]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: sint<16>>
          |    %ms_r_en  = firrtl.subfield %ms_r[en]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: sint<16>>
          |    %ms_r_ad  = firrtl.subfield %ms_r[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: sint<16>>
          |    %ms_r_dt  = firrtl.subfield %ms_r[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: sint<16>>
          |    firrtl.matchingconnect %ms_r_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %ms_r_en,  %c1    : !firrtl.uint<1>
          |    firrtl.matchingconnect %ms_r_ad,  %addr  : !firrtl.uint<3>
          |    firrtl.matchingconnect %rs16,     %ms_r_dt : !firrtl.sint<16>
          |    %ms_w_clk = firrtl.subfield %ms_w[clk]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    %ms_w_en  = firrtl.subfield %ms_w[en]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    %ms_w_ad  = firrtl.subfield %ms_w[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    %ms_w_dt  = firrtl.subfield %ms_w[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    %ms_w_mk  = firrtl.subfield %ms_w[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: sint<16>, mask: uint<1>>
          |    firrtl.matchingconnect %ms_w_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %ms_w_en,  %we    : !firrtl.uint<1>
          |    firrtl.matchingconnect %ms_w_ad,  %addr  : !firrtl.uint<3>
          |    firrtl.matchingconnect %ms_w_dt,  %ws16  : !firrtl.sint<16>
          |    firrtl.matchingconnect %ms_w_mk,  %c1    : !firrtl.uint<1>
          |  }
          |
          |  firrtl.module @MemDrainDut(
          |    in  %clock:  !firrtl.clock,
          |    in  %we:     !firrtl.uint<1>,
          |    in  %addr:   !firrtl.uint<4>,
          |    in  %w32:    !firrtl.uint<32>,
          |    in  %w130:   !firrtl.uint<130>,
          |    in  %wvec:   !firrtl.vector<uint<8>, 4>,
          |    in  %ws16:   !firrtl.sint<16>,
          |    out %r32:    !firrtl.uint<32>,
          |    out %r130:   !firrtl.uint<130>,
          |    out %rvec:   !firrtl.vector<uint<8>, 4>,
          |    out %rs16:   !firrtl.sint<16>
          |  ) {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %a3 = firrtl.bits %addr 2 to 0 : (!firrtl.uint<4>) -> !firrtl.uint<3>
          |
          |    %m0_r, %m0_w = firrtl.mem Undefined {depth = 16 : i64, name = "mem_u32", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<32>>,
          |      !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %m0_r_clk = firrtl.subfield %m0_r[clk]  : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %m0_r_en  = firrtl.subfield %m0_r[en]   : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %m0_r_ad  = firrtl.subfield %m0_r[addr] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    %m0_r_dt  = firrtl.subfield %m0_r[data] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<32>>
          |    firrtl.matchingconnect %m0_r_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m0_r_en,  %c1    : !firrtl.uint<1>
          |    firrtl.matchingconnect %m0_r_ad,  %addr  : !firrtl.uint<4>
          |    firrtl.matchingconnect %r32,      %m0_r_dt : !firrtl.uint<32>
          |    %m0_w_clk = firrtl.subfield %m0_w[clk]  : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %m0_w_en  = firrtl.subfield %m0_w[en]   : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %m0_w_ad  = firrtl.subfield %m0_w[addr] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %m0_w_dt  = firrtl.subfield %m0_w[data] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    %m0_w_mk  = firrtl.subfield %m0_w[mask] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data: uint<32>, mask: uint<1>>
          |    firrtl.matchingconnect %m0_w_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m0_w_en,  %we    : !firrtl.uint<1>
          |    firrtl.matchingconnect %m0_w_ad,  %addr  : !firrtl.uint<4>
          |    firrtl.matchingconnect %m0_w_dt,  %w32   : !firrtl.uint<32>
          |    firrtl.matchingconnect %m0_w_mk,  %c1    : !firrtl.uint<1>
          |
          |    %m1_rw = firrtl.mem Undefined {depth = 8 : i64, name = "mem_w130", portNames = ["rw"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_clk = firrtl.subfield %m1_rw[clk]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_en  = firrtl.subfield %m1_rw[en]    : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_ad  = firrtl.subfield %m1_rw[addr]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_wm  = firrtl.subfield %m1_rw[wmode] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_rd  = firrtl.subfield %m1_rw[rdata] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_wd  = firrtl.subfield %m1_rw[wdata] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    %m1_mk  = firrtl.subfield %m1_rw[wmask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<130>, wmode: uint<1>, wdata: uint<130>, wmask: uint<1>>
          |    firrtl.matchingconnect %m1_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %m1_en,  %c1    : !firrtl.uint<1>
          |    firrtl.matchingconnect %m1_ad,  %a3    : !firrtl.uint<3>
          |    firrtl.matchingconnect %m1_wm,  %we    : !firrtl.uint<1>
          |    firrtl.matchingconnect %m1_wd,  %w130  : !firrtl.uint<130>
          |    firrtl.matchingconnect %m1_mk,  %c1    : !firrtl.uint<1>
          |    firrtl.matchingconnect %r130,   %m1_rd : !firrtl.uint<130>
          |
          |    %s_clk, %s_we, %s_addr, %s_wv, %s_ws, %s_rv, %s_rs = firrtl.instance u_sub @MemSub(
          |      in clock: !firrtl.clock, in we: !firrtl.uint<1>, in addr: !firrtl.uint<3>,
          |      in wvec: !firrtl.vector<uint<8>, 4>, in ws16: !firrtl.sint<16>,
          |      out rvec: !firrtl.vector<uint<8>, 4>, out rs16: !firrtl.sint<16>
          |    )
          |    firrtl.matchingconnect %s_clk,  %clock : !firrtl.clock
          |    firrtl.matchingconnect %s_we,   %we    : !firrtl.uint<1>
          |    firrtl.matchingconnect %s_addr, %a3    : !firrtl.uint<3>
          |    firrtl.matchingconnect %s_wv,   %wvec  : !firrtl.vector<uint<8>, 4>
          |    firrtl.matchingconnect %s_ws,   %ws16  : !firrtl.sint<16>
          |    firrtl.matchingconnect %rvec,   %s_rv  : !firrtl.vector<uint<8>, 4>
          |    firrtl.matchingconnect %rs16,   %s_rs  : !firrtl.sint<16>
          |  }
          |}
          |""".stripMargin

      // 1a. Run full StateSnapshotPass -> compileToVerilog and verify OM metadata + valid SV
      val res = withContext:
        val mod = parseOrThrow(multiMemFirrtl)
        GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = true,
            enableMemFreezeDrain = true,
            enableIcapBridge = false,
            memDrainChunkBits = 64,
            fame1Transform = false
          )
        )
      require(res.om.memDrains.size == 4, s"Expected 4 memDrains, got ${res.om.memDrains}")
      require(res.om.memDrains.map(_.memName) == Vector("mem_u32", "mem_w130", "mem_vec", "mem_s16"))
      require(res.om.memDrains(1).wordsPerEntry == 3 && res.om.memDrains(1).width == 130)
      require(res.om.memDrains(2).width == 32 && res.om.memDrains(3).width == 16)

      // 1b. Bit-accurate simulation of the generated Freeze-Mode Drain/Restore hardware on `MemDrainDut`!
      //     (Using `rtlTs` where each `seq.firmem` is cutpoint-modeled by exact behavioral SRAM arrays!)
      val ts     = res.rtlTs.get
      val sim    = new BitSimEvaluator(ts)
      val inMap  = ts.inputs.zipWithIndex.toMap
      val outMap = ts.outputs.map(_._1).zipWithIndex.toMap

      // Inspect the generated cutpoint read/write ports for `mem_w130` (130-bit 3-chunk staging!) & `mem_u32`
      var st  = ts.states.map(_.initVal).toArray
      val ins = new Array[Boolean](ts.inputs.size)

      // Test 130-bit 3-chunk Freeze-Mode Restore staging on `mem_w130` (id=1):
      // Write chunk 0 (word=0), chunk 1 (word=1), then chunk 2 (word=2) -> verify `bb:mem_w130.RW0_op*` commits
      // the EXACT reassembled 130-bit word at `addr = 5`, while `mem_u32` (id=0) write-enable stays 0!
      val gold130 = (BigInt(3) << 128) | (BigInt("deadbeefcafebabe", 16) << 64) | BigInt("0123456789abcdef", 16)
      val c0      = gold130 & ((BigInt(1) << 64) - 1)
      val c1      = (gold130 >> 64) & ((BigInt(1) << 64) - 1)
      val c2      = (gold130 >> 128) & ((BigInt(1) << 64) - 1)

      def stepDrain(en: Int, sel: Int, addr: Int, word: Int, we: Int, wdata: BigInt, userWe: Int = 1): Array[Boolean] =
        java.util.Arrays.fill(ins, false)
        writeBits(ins, inMap, "we", 1, userWe) // adversarial user write active during freeze!
        writeBits(ins, inMap, "addr", 4, 2)
        writeBits(ins, inMap, "w32", 32, 0x5555aaaaL)
        writeBits(ins, inMap, "fame_mem_drain_en", 1, en)
        writeBits(ins, inMap, "fame_mem_drain_sel", 2, sel)
        writeBits(ins, inMap, "fame_mem_drain_addr", 4, addr)
        writeBits(ins, inMap, "fame_mem_drain_word", 2, word)
        writeBits(ins, inMap, "fame_mem_drain_we", 1, we)
        writeBits(ins, inMap, "fame_mem_drain_wdata", 64, wdata)
        // Drive synthetic readback data onto `mem_w130` RW0_rdata cutpoint so we also verify 3-chunk read mux!
        writeBits(ins, inMap, "bb:mem_w130.RW0_rdata", 130, gold130)
        writeBits(ins, inMap, "bb:mem_u32.R0_data", 32, 0x89abcdefL)
        writeBits(ins, inMap, "bb:u_sub.mem_vec.R0_data", 32, 0x11223344L)
        writeBits(ins, inMap, "bb:u_sub.mem_s16.R0_data", 16, 0x8001L)
        val (ns, os) = sim.stepSingle(ins, st)
        st = ns
        os

      // Chunk 0 (sel=1, addr=5, word=0, we=1) -> must NOT write mem_u32 (userWe=1 must be write-protected!)
      val o0 = stepDrain(en = 1, sel = 1, addr = 5, word = 0, we = 1, wdata = c0)
      require(readBits(o0, outMap, "bb:mem_u32.W0_op3", 1) == 0, "mem_u32 write-enable NOT protected during freeze!")
      // Readback mux on word=0 must equal c0
      require(readBits(o0, outMap, "fame_mem_drain_data", 64) == c0, s"Chunk 0 readback mismatch")

      // Chunk 1 (sel=1, addr=5, word=1, we=1)
      val o1 = stepDrain(en = 1, sel = 1, addr = 5, word = 1, we = 1, wdata = c1)
      require(readBits(o1, outMap, "fame_mem_drain_data", 64) == c1, s"Chunk 1 readback mismatch")

      // Chunk 2 (sel=1, addr=5, word=2, we=1) -> commits full 130-bit word!
      val o2            = stepDrain(en = 1, sel = 1, addr = 5, word = 2, we = 1, wdata = c2)
      require(readBits(o2, outMap, "fame_mem_drain_data", 64) == c2, s"Chunk 2 readback mismatch")
      // Find the 130-bit wdata cutpoint output on `bb:mem_w130.RW0_op*` and verify exact 130-bit reassembly!
      val w130OutPrefix = outMap.keys
        .filter(_.startsWith("bb:mem_w130.RW0_op"))
        .map(_.takeWhile(_ != '['))
        .toSet
        .find(p => outMap.contains(s"$p[129]"))
        .getOrElse(
          throw new IllegalStateException(
            s"No 130-bit RW0 wdata output in ${outMap.keys.filter(_.contains("mem_w130"))}"
          )
        )
      val committed130  = readBits(o2, outMap, w130OutPrefix, 130)
      require(
        committed130 == gold130,
        f"130-bit Freeze-Mode restore reassembly mismatch: got 0x${committed130.toString(16)} != expected 0x${gold130.toString(16)}"
      )

      // Verify child module memories (`sel = 2` -> `u_sub.mem_vec`, `sel = 3` -> `u_sub.mem_s16`) readback cleanly!
      val oMem0 = stepDrain(en = 1, sel = 0, addr = 3, word = 0, we = 0, wdata = 0)
      require(readBits(oMem0, outMap, "fame_mem_drain_data", 64) == BigInt("89abcdef", 16))
      val oMem2 = stepDrain(en = 1, sel = 2, addr = 3, word = 0, we = 0, wdata = 0)
      require(readBits(oMem2, outMap, "fame_mem_drain_data", 64) == BigInt("11223344", 16))
      val oMem3 = stepDrain(en = 1, sel = 3, addr = 3, word = 0, we = 0, wdata = 0)
      require(readBits(oMem3, outMap, "fame_mem_drain_data", 64) == BigInt("8001", 16))

      // Verify normal mode (`en = 0`) restores user write-enable (`userWe = 1`) on `mem_u32`!
      val oNorm = stepDrain(en = 0, sel = 0, addr = 3, word = 0, we = 0, wdata = 0, userWe = 1)
      require(readBits(oNorm, outMap, "bb:mem_u32.W0_op3", 1) == 1, "Normal-mode write-enable broken when drain_en=0!")

    // ========================================================================
    // Z2: TelemetryEncoderPass Hardware Bit-Simulation (ZeroSkipRle & SparseChunk)
    // ========================================================================
    test(
      "Z2. TelemetryEncoderPass bit-sim (ZeroSkipRle + SparseChunk multi-chunk, backpressure stability & narrow-flit prints)"
    ):
      // 2a. Narrow flitWidth=32 with 10 prints (`printId = 0..9` > 3-bit `payloadW/4`!) — catches `idW` truncation bug!
      val narrowPrintsSb = new StringBuilder
      narrowPrintsSb.append(
        """firrtl.circuit "NarrowPrintTop" {
          |  firrtl.module @NarrowPrintTop(in %clock: !firrtl.clock, in %reset: !firrtl.uint<1>, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<8>) {
          |""".stripMargin
      )
      for i <- 0 until 10 do
        narrowPrintsSb.append(
          s"""    "firrtl.printf"(%clock, %en, %x) {formatString = "p$i=%d\\n", name = "p_$i"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>) -> ()
             |""".stripMargin
        )
      narrowPrintsSb.append("  }\n}\n")

      // 2a-1: Zero-mutation preflight rejects SparseChunkCodec on flitWidth=32 cleanly with `postIr == preIr`!
      withContext:
        val mod    = parseOrThrow(narrowPrintsSb.toString())
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            defaultFlitWidth = 32,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = true,
            encodeTelemetry = false,
            enableStateSnapshot = false,
            fame1Transform = false
          )
        )
        val preSb  = new StringBuilder
        mod.getOperation.print(s => preSb.append(s))
        intercept[Throwable] {
          new TelemetryEncoderPass(codecs = Seq(ZeroSkipRleCodec, SparseChunkCodec)).runStandalone(mod.getOperation)
        }
        val postSb = new StringBuilder
        mod.getOperation.print(s => postSb.append(s))
        require(postSb.toString() == preSb.toString(), "TelemetryEncoderPass mutated IR on rejected flitWidth=32!")

      // 2a-2: ZeroSkipRleCodec at flitWidth=32 (alone) & both codecs at flitWidth=34 with 10 prints (`printId=0..9`)!
      for (codec, fw, activeCodecs) <- Seq(
                                         (ZeroSkipRleCodec.caseName, 32, Seq(ZeroSkipRleCodec)),
                                         (SparseChunkCodec.caseName, 34, Seq(ZeroSkipRleCodec, SparseChunkCodec))
                                       )
      do
        withContext:
          val mod = parseOrThrow(narrowPrintsSb.toString())
          val res = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              platform = TargetPlatform.Simulation,
              codecCase = codec,
              codecs = activeCodecs,
              defaultFlitWidth = fw,
              coerceAsyncReset = false,
              synthLtl = false,
              extractSignals = true,
              encodeTelemetry = true,
              enableStateSnapshot = false,
              fame1Transform = false
            )
          )
          require(res.om.prints.size == 10, s"[$codec] Expected 10 prints, got ${res.om.prints.size}")

      // 2b. Multi-chunk (> 46 asserts -> 50 asserts + 4 covers + 2 prints) bit-accurate Ready-Valid stability & lossless
      //     drain simulation for BOTH ZeroSkipRleCodec and SparseChunkCodec!
      val nAsserts  = 50
      val nCovers   = 4
      val multiEvSb = new StringBuilder
      multiEvSb.append(
        s"""firrtl.circuit "WideTelTop" {
           |  firrtl.module @WideTelTop(
           |    in %clock: !firrtl.clock,
           |    in %reset: !firrtl.uint<1>,
           |    in %aMask: !firrtl.uint<$nAsserts>,
           |    in %cMask: !firrtl.uint<$nCovers>,
           |    in %pEn0:  !firrtl.uint<1>,
           |    in %pArg0: !firrtl.uint<16>,
           |    in %pEn1:  !firrtl.uint<1>,
           |    in %pArg1: !firrtl.uint<16>
           |  ) {
           |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
           |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
           |""".stripMargin
      )
      for i <- 0 until nAsserts do
        multiEvSb.append(
          s"""    %ab$i = firrtl.bits %aMask $i to $i : (!firrtl.uint<$nAsserts>) -> !firrtl.uint<1>
             |    %an$i = firrtl.not %ab$i : (!firrtl.uint<1>) -> !firrtl.uint<1>
             |    firrtl.assert %clock, %an$i, %c1, "asrt_$i" : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1> {eventControl = 0 : i32, isConcurrent = false, name = "asrt_$i"}
             |""".stripMargin
        )
      for i <- 0 until nCovers do
        multiEvSb.append(
          s"""    %cb$i = firrtl.bits %cMask $i to $i : (!firrtl.uint<$nCovers>) -> !firrtl.uint<1>
             |    firrtl.cover %clock, %cb$i, %c1, "cov_$i" : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1> {eventControl = 0 : i32, isConcurrent = false, name = "cov_$i"}
             |""".stripMargin
        )
      multiEvSb.append(
        """    "firrtl.printf"(%clock, %pEn0, %pArg0) {formatString = "p0=%x\n", name = "prt0"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<16>) -> ()
          |    "firrtl.printf"(%clock, %pEn1, %pArg1) {formatString = "p1=%x\n", name = "prt1"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<16>) -> ()
          |  }
          |}
          |""".stripMargin
      )

      for codec <- Seq(ZeroSkipRleCodec.caseName, SparseChunkCodec.caseName) do
        val ts = withContext:
          val mod     = parseOrThrow(multiEvSb.toString())
          val cfg     = GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            codecCase = codec,
            defaultFlitWidth = 64,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = false
          )
          GoldenGatePipeline.runPasses(mod.getOperation, cfg)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(s"${FameCompressionCodec.OptionName}=$codec".stringAttrGet).arrayAttrGet
          )
          lowerToTs(mod, "WideTelTop")

        val sim    = new BitSimEvaluator(ts)
        val inMap  = ts.inputs.zipWithIndex.toMap
        val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
        var st     = ts.states.map(_.initVal).toArray
        val ins    = new Array[Boolean](ts.inputs.size)
        val rng    = new Random(0x12020001L + codec.hashCode)

        val telValidOut =
          outMap.keys.find(k => k.contains("telemetry") && k.endsWith("_valid[0]")).get.stripSuffix("[0]")
        val telFlitOut  = outMap.keys.find(k => k.contains("telemetry") && k.endsWith("_flit[0]")).get.stripSuffix("[0]")
        val telReadyIn  = inMap.keys.find(k => k.contains("telemetry") && k.endsWith("_ready[0]")).get.stripSuffix("[0]")

        // Reset 2 cycles
        for _ <- 0 until 2 do
          java.util.Arrays.fill(ins, false)
          writeBits(ins, inMap, "reset", 1, 1)
          st = sim.stepSingle(ins, st)._1

        // Drive 80 cycles of sparse random bursts (avoiding same-bit back-to-back during stalls) + 30 drain cycles,
        // checking:
        //   (1) Strict Ready-Valid stability (`valid && !ready` => next cycle `valid == 1` & `flit` unchanged!),
        //   (2) Every fired assert bit (0..49), cover bit (0..3), and print packet is received 100% losslessly!
        val firedAsserts = mutable.HashSet.empty[Int]
        val firedCovers  = mutable.HashSet.empty[Int]
        val firedPrints  = mutable.ArrayBuffer.empty[(Int, Int)]
        val rxAsserts    = mutable.HashSet.empty[Int]
        val rxCovers     = mutable.HashSet.empty[Int]
        val rxPrints     = mutable.ArrayBuffer.empty[(Int, Int)]

        var prevStalledFlit = Option.empty[BigInt]

        for cyc <- 0 until 120 do
          java.util.Arrays.fill(ins, false)
          val ready =
            if cyc >= 80 then true
            else rng.nextInt(10) >= 3 // 30% backpressure during stimulus, 100% ready during drain
          writeBits(ins, inMap, telReadyIn, 1, if ready then 1 else 0)

          // Inject a burst every 8 cycles (plenty of time to drain across chunks without overflowing!)
          if cyc < 72 && cyc % 8 == 0 then
            val bLo  = rng.nextInt(38)      // chunk 0 in RLE, chunks 0..4 in Sparse
            val bHi  = 38 + rng.nextInt(12) // chunk 1 in RLE, chunks 4..6 in Sparse
            val aVal = (BigInt(1) << bLo) | (BigInt(1) << bHi)
            firedAsserts += bLo
            firedAsserts += bHi
            writeBits(ins, inMap, "aMask", nAsserts, aVal)

            val cBit = rng.nextInt(nCovers)
            firedCovers += cBit
            writeBits(ins, inMap, "cMask", nCovers, BigInt(1) << cBit)

            val pSel = (cyc / 8) % 2
            val pArg = rng.nextInt(0xffff)
            firedPrints += ((pSel, pArg))
            if pSel == 0 then
              writeBits(ins, inMap, "pEn0", 1, 1)
              writeBits(ins, inMap, "pArg0", 16, pArg)
            else
              writeBits(ins, inMap, "pEn1", 1, 1)
              writeBits(ins, inMap, "pArg1", 16, pArg)

          val (ns, os) = sim.stepSingle(ins, st)
          val v        = readBits(os, outMap, telValidOut, 1) != 0
          val flit     = readBits(os, outMap, telFlitOut, 64)

          prevStalledFlit.foreach { held =>
            require(v, s"[$codec] Ready-Valid stability violated at cyc=$cyc: valid dropped while stalled!")
            require(
              flit == held,
              f"[$codec] Ready-Valid stability violated at cyc=$cyc: flit mutated 0x${held.toString(16)} -> 0x${flit.toString(16)}"
            )
          }
          if v && !ready then prevStalledFlit = Some(flit)
          else prevStalledFlit = None

          if v && ready then
            val kind    = ((flit >> 62) & 3).toInt
            val payload = flit & ((BigInt(1) << 46) - 1)
            if codec == ZeroSkipRleCodec.caseName then
              kind match
                case 1 => // Assert multi-chunk: [45:38]=chunkIdx, [37:0]=chunkData (chunkW=38)
                  val cIdx = ((payload >> 38) & 0xff).toInt
                  val bits = payload & ((BigInt(1) << 38) - 1)
                  for b <- 0 until 38 if bits.testBit(b) do rxAsserts += (cIdx * 38 + b)
                case 2 => // Cover direct bitmask (4 <= 46)
                  for b <- 0 until nCovers if payload.testBit(b) do rxCovers += b
                case 3 => // Print: idW = min(16, max(1, 46/4)) = 11 -> [45:35]=id, [34:0]=arg
                  val idW  = 11
                  val pId  = ((payload >> (46 - idW)) & ((1 << idW) - 1)).toInt
                  val pArg = (payload & 0xffff).toInt
                  rxPrints += ((pId, pArg))
                case _ => ()
            else
              kind match
                case 1 => // SparseChunk event: [15:8]=chunkIdx, [7:0]=chunkData
                  val cIdx = ((payload >> 8) & 0xff).toInt
                  val bits = (payload & 0xff).toInt
                  for b <- 0 until 8 if ((bits >> b) & 1) != 0 do
                    val idx = cIdx * 8 + b
                    if idx < nAsserts then rxAsserts += idx
                    else rxCovers += (idx - nAsserts)
                case 3 => // Print
                  val idW  = 11
                  val pId  = ((payload >> (46 - idW)) & ((1 << idW) - 1)).toInt
                  val pArg = (payload & 0xffff).toInt
                  rxPrints += ((pId, pArg))
                case _ => ()
          st = ns

        require(
          rxAsserts == firedAsserts,
          s"[$codec] Lost/extra asserts: missing=${firedAsserts -- rxAsserts} extra=${rxAsserts -- firedAsserts}"
        )
        require(
          rxCovers == firedCovers,
          s"[$codec] Lost/extra covers: missing=${firedCovers -- rxCovers} extra=${rxCovers -- firedCovers}"
        )
        require(
          rxPrints == firedPrints,
          s"[$codec] Print mismatch: got ${rxPrints.size} vs expected ${firedPrints.size}\ngot=$rxPrints\nexp=$firedPrints"
        )

    // ========================================================================
    // Z3: Fame1TransformPass Multi-Clock & Freeze-Mode Hardware Bit-Simulation
    // ========================================================================
    test("Z3. Fame1TransformPass multi-clock (2:1) & Freeze-Mode hardware bit-simulation under random host stalls"):
      val mcDut =
        """firrtl.circuit "McFame1Dut" {
          |  firrtl.module @McFame1Dut(
          |    in  %clk_fast:     !firrtl.clock,
          |    in  %clk_slow:     !firrtl.clock,
          |    in  %clk_fast_rst: !firrtl.uint<1>,
          |    in  %clk_slow_rst: !firrtl.uint<1>,
          |    in  %clk_fast_in:  !firrtl.uint<8>,
          |    in  %clk_slow_in:  !firrtl.uint<8>,
          |    out %clk_fast_out: !firrtl.uint<8>,
          |    out %clk_slow_out: !firrtl.uint<8>
          |  ) {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<8>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %rf = firrtl.regreset %clk_fast, %clk_fast_rst, %c0 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>, !firrtl.uint<8>
          |    %nf_raw = firrtl.add %rf, %clk_fast_in : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %nf = firrtl.bits %nf_raw 7 to 0 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %rf, %nf : !firrtl.uint<8>
          |    firrtl.matchingconnect %clk_fast_out, %rf : !firrtl.uint<8>
          |
          |    %rs = firrtl.regreset %clk_slow, %clk_slow_rst, %c0 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>, !firrtl.uint<8>
          |    %ns_raw = firrtl.add %rs, %clk_slow_in : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %ns = firrtl.bits %ns_raw 7 to 0 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %rs, %ns : !firrtl.uint<8>
          |    firrtl.matchingconnect %clk_slow_out, %rs : !firrtl.uint<8>
          |
          |    // Include a small `firrtl.mem` so `fame_mem_drain_en` freeze gate is wired in Fame1TransformPass!
          |    %a2 = firrtl.bits %rf 1 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<2>
          |    %mr, %mw = firrtl.mem Undefined {depth = 4 : i64, name = "mc_sram", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %mr_clk = firrtl.subfield %mr[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %mr_en  = firrtl.subfield %mr[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %mr_ad  = firrtl.subfield %mr[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    firrtl.matchingconnect %mr_clk, %clk_fast : !firrtl.clock
          |    firrtl.matchingconnect %mr_en,  %c1       : !firrtl.uint<1>
          |    firrtl.matchingconnect %mr_ad,  %a2       : !firrtl.uint<2>
          |    %mw_clk = firrtl.subfield %mw[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %mw_en  = firrtl.subfield %mw[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %mw_ad  = firrtl.subfield %mw[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %mw_dt  = firrtl.subfield %mw[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %mw_mk  = firrtl.subfield %mw[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %mw_clk, %clk_fast    : !firrtl.clock
          |    firrtl.matchingconnect %mw_en,  %c1          : !firrtl.uint<1>
          |    firrtl.matchingconnect %mw_ad,  %a2          : !firrtl.uint<2>
          |    firrtl.matchingconnect %mw_dt,  %clk_fast_in : !firrtl.uint<8>
          |    firrtl.matchingconnect %mw_mk,  %c1          : !firrtl.uint<1>
          |  }
          |}
          |""".stripMargin

      val (ts, om) = withContext:
        val mod     = parseOrThrow(mcDut)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        FameOm.updateCircuit(circuit) { snap =>
          snap.copy(clockDomains =
            Vector(
              FameClockDomainRecord("clk_fast", freqRatioNum = 2, freqRatioDen = 1, mfmr = 2),
              FameClockDomainRecord("clk_slow", freqRatioNum = 1, freqRatioDen = 1, mfmr = 4)
            )
          )
        }
        val cfg     = GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          coerceAsyncReset = false,
          synthLtl = false,
          extractSignals = false,
          encodeTelemetry = false,
          enableStateSnapshot = true,
          enableMemFreezeDrain = true,
          enableIcapBridge = false,
          fame1Transform = true
        )
        GoldenGatePipeline.runPasses(mod.getOperation, cfg)
        val snap    = FameOm.readFromCircuit(circuit)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        (lowerToTs(mod, "McFame1Dut"), snap)

      require(om.xdcs.exists(_.constraint.contains("set_multicycle_path 2 -setup")))
      require(om.xdcs.exists(_.constraint.contains("set_multicycle_path 4 -setup")))

      val sim    = new BitSimEvaluator(ts)
      val inMap  = ts.inputs.zipWithIndex.toMap
      val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
      var st     = ts.states.map(_.initVal).toArray
      val ins    = new Array[Boolean](ts.inputs.size)
      val rng    = new Random(0x12030001L)

      val clkSinkV   = inMap.keys.find(k => k.contains("clock") && k.endsWith("_sink_valid[0]")).get.stripSuffix("[0]")
      val clkSinkR   = outMap.keys.find(k => k.contains("clock") && k.endsWith("_sink_ready[0]")).get.stripSuffix("[0]")
      val clkFastBit = inMap.keys.find(_.endsWith("sink_bits_clk_fast[0]")).get.stripSuffix("[0]")
      val clkSlowBit = inMap.keys.find(_.endsWith("sink_bits_clk_slow[0]")).get.stripSuffix("[0]")
      val fastCeOut  = outMap.keys.find(k => k.contains("clk_fast_buffer.CE")).get.stripSuffix("[0]")
      val slowCeOut  = outMap.keys.find(k => k.contains("clk_slow_buffer.CE")).get.stripSuffix("[0]")
      val drainCeOut = outMap.keys.find(k => k.contains("fame_mem_drain_clk_buffer.CE")).get.stripSuffix("[0]")

      val sinkValids   =
        inMap.keys
          .filter(k => k.endsWith("_sink_valid[0]") && k != s"$clkSinkV[0]")
          .map(_.stripSuffix("[0]"))
          .toVector
          .sorted
      val sinkPairs    = sinkValids.map(sv => (sv, sv.stripSuffix("_valid") + "_ready"))
      val sourceValids = outMap.keys.filter(_.endsWith("_source_valid[0]")).map(_.stripSuffix("[0]")).toVector.sorted
      val sourcePairs  = sourceValids.map(ov => (ov, ov.stripSuffix("_valid") + "_ready"))
      val sourceReadys = sourcePairs.map(_._2)

      // Host reset 2 cycles
      for _ <- 0 until 2 do
        java.util.Arrays.fill(ins, false)
        writeBits(ins, inMap, "hostReset", 1, 1)
        st = sim.stepSingle(ins, st)._1

      // Generate a 2:1 multi-clock schedule of 24 target edges:
      //   even step: clk_fast=1, clk_slow=1; odd step: clk_fast=1, clk_slow=0
      val totalSteps   = 24
      val fastInSeq    = Vector.tabulate(totalSteps)(t => if t < 2 then 0 else rng.nextInt(256))
      val slowInSeq    = Vector.tabulate(totalSteps)(t => if t < 2 then 0 else rng.nextInt(256))
      val rstSeq       = Vector.tabulate(totalSteps)(t => if t < 2 then 1 else 0)
      var goldFast     = 0
      var goldSlow     = 0
      val goldFastOuts = mutable.ArrayBuffer.empty[Int]
      val goldSlowOuts = mutable.ArrayBuffer.empty[Int]
      for t <- 0 until totalSteps do
        val fastEn = true
        val slowEn = (t % 2 == 0)
        if fastEn then
          goldFastOuts += goldFast
          goldFast = if rstSeq(t) == 1 then 0 else (goldFast + fastInSeq(t)) & 0xff
        if slowEn then
          goldSlowOuts += goldSlow
          goldSlow = if rstSeq(t) == 1 then 0 else (goldSlow + slowInSeq(t)) & 0xff

      // Drive FAME-1 wrapper with RANDOM host stalls AND RANDOM Freeze-Mode pulses (`fame_mem_drain_en = 1`)!
      var clkCursor   = 0
      var fastInCur   = 0
      var slowInCur   = 0
      val rxFastOuts  = mutable.ArrayBuffer.empty[Int]
      val rxSlowOuts  = mutable.ArrayBuffer.empty[Int]
      var freezeCount = 0
      var hostCycles  = 0

      val fastInName  = inMap.keys
        .find(k => k.contains("clk_fast_in") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      val slowInName  = inMap.keys
        .find(k => k.contains("clk_slow_in") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      val fastRstName = inMap.keys
        .find(k => k.contains("clk_fast_rst") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      val slowRstName = inMap.keys
        .find(k => k.contains("clk_slow_rst") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      val fastOutName = outMap.keys
        .find(k => k.contains("clk_fast_out") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      val slowOutName = outMap.keys
        .find(k => k.contains("clk_slow_out") && k.contains("_bits") && k.endsWith("[0]"))
        .get
        .stripSuffix("[0]")
      var fastRstCur  = 0
      var slowRstCur  = 0

      while (rxFastOuts.size < goldFastOuts.size || rxSlowOuts.size < goldSlowOuts.size) && hostCycles < 600 do
        hostCycles += 1
        java.util.Arrays.fill(ins, false)
        // Randomly assert `fame_mem_drain_en = 1` on ~15% of host cycles to test Freeze-Mode isolation!
        val freeze   = (hostCycles > 5) && (rng.nextInt(7) == 0)
        val clkV     = clkCursor <= totalSteps && rng.nextInt(10) >= 2
        val tokFast  = 1
        val tokSlow  = if clkCursor % 2 == 0 then 1 else 0
        val sinkVMap = sinkValids.map(k => k -> (rng.nextInt(10) >= 2)).toMap
        val srcRMap  = sourceReadys.map(k => k -> (rng.nextInt(10) >= 2)).toMap

        writeBits(ins, inMap, "fame_mem_drain_en", 1, if freeze then 1 else 0)
        writeBits(ins, inMap, clkSinkV, 1, if clkV then 1 else 0)
        writeBits(ins, inMap, clkFastBit, 1, tokFast)
        writeBits(ins, inMap, clkSlowBit, 1, tokSlow)
        for (k, v) <- sinkVMap do writeBits(ins, inMap, k, 1, if v then 1 else 0)
        for (k, r) <- srcRMap do writeBits(ins, inMap, k, 1, if r then 1 else 0)

        val fIdx  = math.min(fastInCur, totalSteps - 1)
        val frIdx = math.min(fastRstCur, totalSteps - 1)
        val sIdx  = math.min(slowInCur * 2, totalSteps - 1)
        val srIdx = math.min(slowRstCur * 2, totalSteps - 1)
        writeBits(ins, inMap, fastInName, 8, fastInSeq(fIdx))
        writeBits(ins, inMap, fastRstName, 1, rstSeq(frIdx))
        writeBits(ins, inMap, slowInName, 8, slowInSeq(sIdx))
        writeBits(ins, inMap, slowRstName, 1, rstSeq(srIdx))

        val (ns, os) = sim.stepSingle(ins, st)

        if freeze then
          freezeCount += 1
          // While frozen (`fame_mem_drain_en == 1`): BOTH target clocks MUST stay 0, AND drain clock MUST be 1!
          require(readBits(os, outMap, fastCeOut, 1) == 0, "clk_fast_buffer.CE != 0 during freeze!")
          require(readBits(os, outMap, slowCeOut, 1) == 0, "clk_slow_buffer.CE != 0 during freeze!")
          require(readBits(os, outMap, drainCeOut, 1) == 1, "fame_mem_drain_clk_buffer.CE != 1 during freeze!")
          require(readBits(os, outMap, clkSinkR, 1) == 0, "clock_channel_sink_ready != 0 during freeze!")

        if clkV && readBits(os, outMap, clkSinkR, 1) != 0 then clkCursor += 1

        // Advance per-channel sink cursors when each sink fires
        for (sv, sr) <- sinkPairs do
          if sinkVMap(sv) && readBits(os, outMap, sr, 1) != 0 then
            if sv.contains("clk_fast_in") then fastInCur += 1
            else if sv.contains("clk_fast_rst") then fastRstCur += 1
            else if sv.contains("clk_slow_in") then slowInCur += 1
            else if sv.contains("clk_slow_rst") then slowRstCur += 1

        // Capture outputs whenever each source channel fires
        for (ov, orName) <- sourcePairs do
          if readBits(os, outMap, ov, 1) != 0 && srcRMap(orName) then
            if ov.contains("clk_fast_out") then
              if rxFastOuts.size < goldFastOuts.size then rxFastOuts += readBits(os, outMap, fastOutName, 8).toInt
            else if ov.contains("clk_slow_out") then
              if rxSlowOuts.size < goldSlowOuts.size then rxSlowOuts += readBits(os, outMap, slowOutName, 8).toInt

        st = ns

      require(freezeCount >= 5, s"Expected >= 5 freeze pulses, got $freezeCount")
      require(
        rxFastOuts.toVector == goldFastOuts.toVector,
        s"FAME-1 multi-clock fast domain mismatch!\ngot=$rxFastOuts\nexp=$goldFastOuts"
      )
      require(
        rxSlowOuts.toVector == goldSlowOuts.toVector,
        s"FAME-1 multi-clock slow domain mismatch!\ngot=$rxSlowOuts\nexp=$goldSlowOuts"
      )

    // ========================================================================
    // Z4: FameProtocols Negotiation / Rejection & FameSynthekeBridgeExporter
    // ========================================================================
    test("Z4. FameProtocols negotiation/rejection fuzzer & FameSynthekeBridgeExporter + FameTelemetrySlot end-to-end"):
      // 4a. Direct protocol negotiation checks (valid + invalid mismatch rejections)
      val _ = wrapper("FameProtoTestTop") {
        val clkDomA = FameClockDomain.Properties(freqRatioNum = 2, freqRatioDen = 1, mfmr = 2).declare
        val clkDomB = FameClockDomain.Properties(freqRatioNum = 1, freqRatioDen = 1, mfmr = 1).declare
        val axiP    = FameTokenFlitProtocol("Axi4LiteMem")

        def runCheck(fn: Protocol.Check => Any): Vector[String] =
          val errs = mutable.ArrayBuffer.empty[String]
          val chk: Protocol.Check = (cond, msg) =>
            val ok = cond match
              case b: Boolean         => b
              case o: Option[Boolean] => o.getOrElse(false)
            if !ok then errs += msg
          fn(chk)
          errs.toVector

        val strictChk: Protocol.Check = (cond, msg) =>
          val ok = cond match
            case b: Boolean         => b
            case o: Option[Boolean] => o.getOrElse(false)
          require(ok, msg)

        // Valid negotiation: min(tokenCredits) & bidirectional port bundle
        val eOk = axiP.negotiate(
          FameTokenFlitEndpoint("Axi4LiteMem", clkDomA, 64, tokenCredits = 4, bidirectional = true),
          FameTokenFlitEndpoint("Axi4LiteMem", clkDomA, 64, tokenCredits = 2, bidirectional = true),
          strictChk
        )
        require(eOk.tokenCredits == 2)
        require(
          axiP.portType(eOk).fields.map(_.name) == Vector(
            "txValid",
            "txReady",
            "txFlit",
            "txToken",
            "rxValid",
            "rxReady",
            "rxFlit",
            "rxToken"
          )
        )

        // Unidirectional omits rx_* fields
        val eUni = axiP.negotiate(
          FameTokenFlitEndpoint("Axi4LiteMem", clkDomA, 64, tokenCredits = 1, bidirectional = false),
          FameTokenFlitEndpoint("Axi4LiteMem", clkDomA, 64, tokenCredits = 1, bidirectional = false),
          strictChk
        )
        require(axiP.portType(eUni).fields.map(_.name) == Vector("txValid", "txReady", "txFlit", "txToken"))

        // Mismatch rejections: clock domain, flitWidth, directionality, protocolKind
        val errs1 = runCheck(chk =>
          axiP.negotiate(
            FameTokenFlitEndpoint("WrongKind", clkDomA, 64, 1, true),
            FameTokenFlitEndpoint("Axi4LiteMem", clkDomB, 32, 1, false),
            chk
          )
        )
        require(errs1.size == 4, s"Expected 4 protocol mismatch errors, got ${errs1.size}: $errs1")

        // Telemetry protocol: width < 32 & clock mismatch rejected
        val errsT = runCheck(chk =>
          FameTelemetryProtocol.negotiate(FameTelemetryEndpoint(clkDomA, 16), FameTelemetryEndpoint(clkDomB, 16), chk)
        )
        require(errsT.size == 2, s"Expected 2 telemetry mismatch errors, got $errsT")

        // Snapshot protocol: `hasIcap && hasMemDrain` AND-intersection & width < 32 rejected
        val eSnap = FameSnapshotProtocol.negotiate(
          FameSnapshotEndpoint(64, hasIcap = true, hasMemDrain = false),
          FameSnapshotEndpoint(64, hasIcap = true, hasMemDrain = true),
          strictChk
        )
        require(eSnap.hasIcap && !eSnap.hasMemDrain)
        val errsS = runCheck(chk =>
          FameSnapshotProtocol.negotiate(
            FameSnapshotEndpoint(16, true, true),
            FameSnapshotEndpoint(64, true, true),
            chk
          )
        )
        require(errsS.size == 2, s"Expected 2 snapshot mismatch errors, got $errsS")
        EmptyTuple
      }

      // 4b. FameTelemetrySlot standalone elaboration + SignalExtractPass + TelemetryEncoderPass + Fame1TransformPass!
      val slotP   = FameTelemetrySlotParam(slotName = "main_slot", clockDomain = "clock", flitWidth = 64)
      val slotMod = FameTelemetrySlot.moduleName(slotP)
      withContext:
        val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
        val circuit                                                    = summon[CircuitApi].op(slotMod)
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
          FameTelemetrySlot.appendModule(slotP)

        val res = GoldenGatePipeline.compileToVerilog(
          mod,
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
        require(res.verilog.nonEmpty)
        require(res.om.channels.nonEmpty)
end FameRound12FuzzSpec
