// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.{FameMemDrainRecord, FameOmSnapshot, FameStateElementRecord}
import me.jiuyang.zaozi.fame.snapshot.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, Module as MlirModule, ModuleApi as MlirModuleApi, given}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

import java.lang.foreign.Arena

/** Round-5 pure-Scala differential & roundtrip fuzz suite covering the entire Zoomie/Snapshot/Importer stack:
  *   - S1: `CirctHwIrExtractor` + `BitSimEvaluator` arithmetic, signed/unsigned compare, shift, dynamic
  *     `hw.array_slice`, `hw.struct_create/extract/inject/explode`, and `BUFGCTRL` clock-gating differential fuzzer;
  *   - S2: Bidirectional FPGA <-> Sim hot-swap (`ZoomieRtlAligner` + `IcapFramePatcher.encodeRtlToPhysicalCells` +
  *     ICAPE3 CRAM read-modify-write + `ZoomieStateDecoder`) AND multi-island local retiming $k$-cycle Z3 BMC
  *     (`ZoomieBmcInverter.invert` + `IcapFramePatcher.encodeSimToFpga`);
  *   - S3: Randomized multi-SLR `.ll` / `ZoomieCellMapParser` / `IcapFrameDecoder` / `ReplayBundleEmitter` roundtrip
  *     fuzzer (shadowed top vs child reg names, inverted bits, wide 130-bit memories, CRAM non-target preservation);
  *   - S4: Real `CirctVerilogImporter` (`circt-verilog --ir-hw`) Vivado `funcsim` UltraScale+ primitive fuzzer
  *     (`LUT1..6`, `MUXF7`, `MUXF8`, `CARRY8` `SINGLE_CY8` + `DUAL_CY4`, `FDRE`, `FDSE`, `GND`, `VCC`) ->
  *     `ZoomieRtlAligner` Z3 LEC + bit-exact recovery.
  */
object FameRound5FuzzSpec extends TestSuite:

  private def withContext[T](body: (Arena, Context) ?=> T): T =
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      given Context = summon[ContextApi].contextCreate
      firrtlDialectApi.loadDialect
      hwDialectApi.loadDialect
      omDialectApi.loadDialect
      svDialectApi.loadDialect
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

  private def initCombSeqDialects(
  )(
    using Arena,
    Context
  ): Unit =
    val pm   = summon[PassManagerApi].passManagerCreate
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val emp  = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
    try
      pm.lowFIRRTLToHW(opts, "init.fir")
      pm.runOnOp(emp.getOperation)
    finally
      emp.destroy()
      pm.destroy()
      opts.destroy

  private def lowerFirrtlToTs(src: String, topName: String): BooleanTransitionSystem = withContext:
    val mod  = parseOrThrow(src)
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "r5fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(!pm.runOnOp(mod.getOperation).failed, "FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, topName)

  private def setBits(arr: Array[Long], idxMap: Map[String, Int], name: String, width: Int, v: Long): Unit =
    for b <- 0 until width do idxMap.get(s"$name[$b]").foreach(i => arr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)

  private def getBits(res: Array[Long], idxMap: Map[String, Int], name: String, width: Int): Long =
    var acc = 0L
    for b <- 0 until width do idxMap.get(s"$name[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
    acc

  val tests = Tests:

    // ========================================================================
    // S1: CirctHwIrExtractor + BitSimEvaluator Arithmetic/Compare/Shift/Struct/Slice/BUFGCTRL Fuzzer
    // ========================================================================
    test(
      "S1. CirctHwIrExtractor Arithmetic, Signed/Unsigned Compare, Shift, Dynamic Array Slice, Struct & BUFGCTRL Differential Fuzzer"
    ):
      // --- S1a: Full FIRRTL -> HW arithmetic, shifts, signed/unsigned comparisons & subaccess ---
      val aluFirSrc =
        """module { firrtl.circuit "AluFuzz" {
          |  firrtl.module @AluFuzz(
          |    in %ua: !firrtl.uint<8>,
          |    in %ub: !firrtl.uint<8>,
          |    in %sa: !firrtl.sint<8>,
          |    in %sb: !firrtl.sint<8>,
          |    in %sh: !firrtl.uint<3>,
          |    in %idx: !firrtl.uint<2>,
          |    out %o_add: !firrtl.uint<9>,
          |    out %o_sub: !firrtl.uint<9>,
          |    out %o_mul: !firrtl.uint<16>,
          |    out %o_and: !firrtl.uint<8>,
          |    out %o_or:  !firrtl.uint<8>,
          |    out %o_xor: !firrtl.uint<8>,
          |    out %o_dshl: !firrtl.uint<15>,
          |    out %o_dshru: !firrtl.uint<8>,
          |    out %o_dshrs: !firrtl.sint<8>,
          |    out %o_ueq: !firrtl.uint<1>,
          |    out %o_une: !firrtl.uint<1>,
          |    out %o_ult: !firrtl.uint<1>,
          |    out %o_ule: !firrtl.uint<1>,
          |    out %o_ugt: !firrtl.uint<1>,
          |    out %o_uge: !firrtl.uint<1>,
          |    out %o_slt: !firrtl.uint<1>,
          |    out %o_sle: !firrtl.uint<1>,
          |    out %o_sgt: !firrtl.uint<1>,
          |    out %o_sge: !firrtl.uint<1>,
          |    out %o_xorr: !firrtl.uint<1>,
          |    out %o_subacc: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %add = firrtl.add %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %sub = firrtl.sub %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %mul = firrtl.mul %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<16>
          |    %and = firrtl.and %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %or  = firrtl.or  %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %xor = firrtl.xor %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %dshl  = firrtl.dshl %ua, %sh : (!firrtl.uint<8>, !firrtl.uint<3>) -> !firrtl.uint<15>
          |    %dshru = firrtl.dshr %ua, %sh : (!firrtl.uint<8>, !firrtl.uint<3>) -> !firrtl.uint<8>
          |    %dshrs = firrtl.dshr %sa, %sh : (!firrtl.sint<8>, !firrtl.uint<3>) -> !firrtl.sint<8>
          |    %ueq = firrtl.eq  %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %une = firrtl.neq %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %ult = firrtl.lt  %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %ule = firrtl.leq %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %ugt = firrtl.gt  %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %uge = firrtl.geq %ua, %ub : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |    %slt = firrtl.lt  %sa, %sb : (!firrtl.sint<8>, !firrtl.sint<8>) -> !firrtl.uint<1>
          |    %sle = firrtl.leq %sa, %sb : (!firrtl.sint<8>, !firrtl.sint<8>) -> !firrtl.uint<1>
          |    %sgt = firrtl.gt  %sa, %sb : (!firrtl.sint<8>, !firrtl.sint<8>) -> !firrtl.uint<1>
          |    %sge = firrtl.geq %sa, %sb : (!firrtl.sint<8>, !firrtl.sint<8>) -> !firrtl.uint<1>
          |    %xr  = firrtl.xorr %ua : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %vec = firrtl.wire : !firrtl.vector<uint<8>, 4>
          |    %v0 = firrtl.subindex %vec[0] : !firrtl.vector<uint<8>, 4>
          |    %v1 = firrtl.subindex %vec[1] : !firrtl.vector<uint<8>, 4>
          |    %v2 = firrtl.subindex %vec[2] : !firrtl.vector<uint<8>, 4>
          |    %v3 = firrtl.subindex %vec[3] : !firrtl.vector<uint<8>, 4>
          |    firrtl.matchingconnect %v0, %ua : !firrtl.uint<8>
          |    firrtl.matchingconnect %v1, %ub : !firrtl.uint<8>
          |    firrtl.matchingconnect %v2, %xor : !firrtl.uint<8>
          |    firrtl.matchingconnect %v3, %and : !firrtl.uint<8>
          |    %sel = firrtl.subaccess %vec[%idx] : !firrtl.vector<uint<8>, 4>, !firrtl.uint<2>
          |    firrtl.matchingconnect %o_add, %add : !firrtl.uint<9>
          |    firrtl.matchingconnect %o_sub, %sub : !firrtl.uint<9>
          |    firrtl.matchingconnect %o_mul, %mul : !firrtl.uint<16>
          |    firrtl.matchingconnect %o_and, %and : !firrtl.uint<8>
          |    firrtl.matchingconnect %o_or, %or : !firrtl.uint<8>
          |    firrtl.matchingconnect %o_xor, %xor : !firrtl.uint<8>
          |    firrtl.matchingconnect %o_dshl, %dshl : !firrtl.uint<15>
          |    firrtl.matchingconnect %o_dshru, %dshru : !firrtl.uint<8>
          |    firrtl.matchingconnect %o_dshrs, %dshrs : !firrtl.sint<8>
          |    firrtl.matchingconnect %o_ueq, %ueq : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_une, %une : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_ult, %ult : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_ule, %ule : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_ugt, %ugt : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_uge, %uge : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_slt, %slt : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_sle, %sle : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_sgt, %sgt : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_sge, %sge : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_xorr, %xr : !firrtl.uint<1>
          |    firrtl.matchingconnect %o_subacc, %sel : !firrtl.uint<8>
          |  }
          |} }""".stripMargin

      val aluTs  = lowerFirrtlToTs(aluFirSrc, "AluFuzz")
      val aluSim = new BitSimEvaluator(aluTs)
      val aInM   = aluTs.inputs.zipWithIndex.toMap
      val aOutM  = aluTs.outputs.map(_._1).zipWithIndex.toMap
      val aInArr = new Array[Long](aluTs.inputs.size)
      val aSt    = new Array[Long](aluTs.states.size)
      val rng    = new Random(0x51a10001L)

      for trial <- 0 until 512 do
        // Include corner cases on first 16 trials (-128, -1, 0, 1, 127, 255)
        val ua  = if trial < 8 then Seq(0, 1, 127, 128, 255, 0xaa, 0x55, 0x0f)(trial) else rng.nextInt(256)
        val ub  = if trial < 8 then Seq(0, 255, 128, 127, 1, 0x55, 0xaa, 0xf0)(trial) else rng.nextInt(256)
        val saU = if trial < 8 then Seq(0, 128, 127, 255, 1, 128, 255, 0)(trial) else rng.nextInt(256)
        val sbU = if trial < 8 then Seq(0, 127, 128, 0, 255, 128, 255, 1)(trial) else rng.nextInt(256)
        val sa  = saU.toByte.toInt
        val sb  = sbU.toByte.toInt
        val sh  = trial & 7
        val idx = (trial >>> 3) & 3

        java.util.Arrays.fill(aInArr, 0L)
        setBits(aInArr, aInM, "ua", 8, ua)
        setBits(aInArr, aInM, "ub", 8, ub)
        setBits(aInArr, aInM, "sa", 8, saU)
        setBits(aInArr, aInM, "sb", 8, sbU)
        setBits(aInArr, aInM, "sh", 3, sh)
        setBits(aInArr, aInM, "idx", 2, idx)
        val (_, res) = aluSim.step64(aInArr, aSt)

        assert(getBits(res, aOutM, "o_add", 9) == ((ua + ub) & 0x1ff))
        assert(getBits(res, aOutM, "o_sub", 9) == ((ua - ub) & 0x1ff))
        assert(getBits(res, aOutM, "o_mul", 16) == ((ua * ub) & 0xffff))
        assert(getBits(res, aOutM, "o_and", 8) == (ua & ub))
        assert(getBits(res, aOutM, "o_or", 8) == (ua | ub))
        assert(getBits(res, aOutM, "o_xor", 8) == (ua ^ ub))
        assert(getBits(res, aOutM, "o_dshl", 15) == ((ua << sh) & 0x7fff))
        assert(getBits(res, aOutM, "o_dshru", 8) == ((ua >>> sh) & 0xff))
        assert(getBits(res, aOutM, "o_dshrs", 8) == ((sa >> sh) & 0xff))
        assert((getBits(res, aOutM, "o_ueq", 1) != 0L) == (ua == ub))
        assert((getBits(res, aOutM, "o_une", 1) != 0L) == (ua != ub))
        assert((getBits(res, aOutM, "o_ult", 1) != 0L) == (ua < ub))
        assert((getBits(res, aOutM, "o_ule", 1) != 0L) == (ua <= ub))
        assert((getBits(res, aOutM, "o_ugt", 1) != 0L) == (ua > ub))
        assert((getBits(res, aOutM, "o_uge", 1) != 0L) == (ua >= ub))
        assert((getBits(res, aOutM, "o_slt", 1) != 0L) == (sa < sb))
        assert((getBits(res, aOutM, "o_sle", 1) != 0L) == (sa <= sb))
        assert((getBits(res, aOutM, "o_sgt", 1) != 0L) == (sa > sb))
        assert((getBits(res, aOutM, "o_sge", 1) != 0L) == (sa >= sb))
        assert((getBits(res, aOutM, "o_xorr", 1) != 0L) == ((Integer.bitCount(ua) & 1) == 1))
        val expSub = idx match
          case 0 => ua
          case 1 => ub
          case 2 => ua ^ ub
          case _ => ua & ub
        assert(getBits(res, aOutM, "o_subacc", 8) == expSub)

      // --- S1b: Direct HW MLIR `hw.array_slice` (dynamic index!), `hw.struct_*`, and `BUFGCTRL` clock gating ---
      val hwAdvSrc =
        """module {
          |  hw.module.extern @BUFGCTRL(in %I0 : !seq.clock, in %CE0 : i1, in %S0 : i1, out O : !seq.clock)
          |  hw.module @HwAdvFuzz(
          |    in %clk : !seq.clock,
          |    in %ce : i1,
          |    in %a : i4,
          |    in %b : i8,
          |    in %c : i4,
          |    in %idx : i2,
          |    in %e0 : i4, in %e1 : i4, in %e2 : i4, in %e3 : i4,
          |    out o_hi : i4,
          |    out o_lo : i8,
          |    out o_inj_hi : i4,
          |    out o_inj_lo : i8,
          |    out o_sl0 : i4,
          |    out o_sl1 : i4,
          |    out o_reg : i4
          |  ) {
          |    %c1 = hw.constant true
          |    %gclk = hw.instance "u_cg" @BUFGCTRL(I0: %clk: !seq.clock, CE0: %ce: i1, S0: %c1: i1) -> (O: !seq.clock)
          |    %r = seq.firreg %a clock %gclk : i4
          |    %st = hw.struct_create (%a, %b) : !hw.struct<hi: i4, lo: i8>
          |    %ex_hi = hw.struct_extract %st["hi"] : !hw.struct<hi: i4, lo: i8>
          |    %ex_lo = hw.struct_extract %st["lo"] : !hw.struct<hi: i4, lo: i8>
          |    %st2 = hw.struct_inject %st["hi"], %c : !hw.struct<hi: i4, lo: i8>
          |    %inj_hi, %inj_lo = hw.struct_explode %st2 : !hw.struct<hi: i4, lo: i8>
          |    %arr = hw.array_create %e3, %e2, %e1, %e0 : i4
          |    %sl = hw.array_slice %arr[%idx] : (!hw.array<4xi4>) -> !hw.array<2xi4>
          |    %z0 = hw.constant 0 : i1
          |    %z1 = hw.constant 1 : i1
          |    %sl0 = hw.array_get %sl[%z0] : !hw.array<2xi4>, i1
          |    %sl1 = hw.array_get %sl[%z1] : !hw.array<2xi4>, i1
          |    hw.output %ex_hi, %ex_lo, %inj_hi, %inj_lo, %sl0, %sl1, %r : i4, i8, i4, i8, i4, i4, i4
          |  }
          |}""".stripMargin

      val hwAdvTs = withContext:
        initCombSeqDialects()
        val mod = parseOrThrow(hwAdvSrc)
        CirctHwIrExtractor.extract(mod, "HwAdvFuzz")

      val advSim = new BitSimEvaluator(hwAdvTs)
      val hInM   = hwAdvTs.inputs.zipWithIndex.toMap
      val hOutM  = hwAdvTs.outputs.map(_._1).zipWithIndex.toMap
      val hInArr = new Array[Long](hwAdvTs.inputs.size)
      var hSt    = new Array[Long](hwAdvTs.states.size)
      var expReg = 0L

      for t <- 0 until 64 do
        val ce        = if rng.nextBoolean() then 1L else 0L
        val a         = rng.nextInt(16).toLong
        val b         = rng.nextInt(256).toLong
        val c         = rng.nextInt(16).toLong
        val idx       = (t % 3).toLong // valid slice offsets 0, 1, 2 for 2-elem slice of 4-elem array
        val es        = Array.fill(4)(rng.nextInt(16).toLong)
        java.util.Arrays.fill(hInArr, 0L)
        setBits(hInArr, hInM, "ce", 1, ce)
        setBits(hInArr, hInM, "a", 4, a)
        setBits(hInArr, hInM, "b", 8, b)
        setBits(hInArr, hInM, "c", 4, c)
        setBits(hInArr, hInM, "idx", 2, idx)
        for k <- 0 until 4 do setBits(hInArr, hInM, s"e$k", 4, es(k))
        val (ns, res) = advSim.step64(hInArr, hSt)
        assert(getBits(res, hOutM, "o_hi", 4) == a)
        assert(getBits(res, hOutM, "o_lo", 8) == b)
        assert(getBits(res, hOutM, "o_inj_hi", 4) == c)
        assert(getBits(res, hOutM, "o_inj_lo", 8) == b)
        assert(getBits(res, hOutM, "o_sl0", 4) == es(idx.toInt))
        assert(getBits(res, hOutM, "o_sl1", 4) == es(idx.toInt + 1))
        assert(getBits(res, hOutM, "o_reg", 4) == expReg)
        if ce != 0L then expReg = a
        hSt = ns

    // ========================================================================
    // S2: Bidirectional FPGA <-> Sim Hot-Swap + Multi-Island Local Retiming Z3 BMC Fuzzer
    // ========================================================================
    test(
      "S2. Bidirectional Sim<->FPGA Hot-Swap (1-Hot FSM + ICAPE3 Frame Patching) & Multi-Island Local Retiming k-Cycle Z3 BMC Fuzzer"
    ):
      val rng = new Random(0x52b0c123L)

      // --- S2a: 10 random circuits with 1-hot FSM + polarity inv + replicas -> Sim->FPGA->ICAPE3->Sim roundtrip ---
      for cIdx <- 0 until 10 do
        val nData   = 3 + rng.nextInt(3)
        val nIn     = 3
        val invM    = Vector.tabulate(nData)(_ => rng.nextBoolean())
        val repM    = Vector.tabulate(nData)(_ => rng.nextBoolean())
        val srcA    = Vector.tabulate(nData)(_ => rng.nextInt(nData + nIn))
        val srcB    = Vector.tabulate(nData)(_ => rng.nextInt(nData + nIn))
        val inNames = Vector("rst[0]", "in_0[0]", "in_1[0]")

        // Pre-opt RTL
        val rDag  = new BoolDagBuilder
        val rIns  = Vector.tabulate(nIn)(rDag.input)
        val rSts  = Vector.tabulate(nData)(i => TsBitSignal(s"r_$i[0]", "dut", s"r_$i", 0, false)) ++
          Vector(TsBitSignal("fsm[0]", "dut", "fsm", 0, false), TsBitSignal("fsm[1]", "dut", "fsm", 1, false))
        val rQ    = Vector.tabulate(nData + 2)(rDag.state)
        val rAll  = rQ.take(nData) ++ rIns
        val rNext = Array.fill(nData + 2)(rDag.False)
        for i <- 0 until nData do rNext(i) = rDag.mux(rIns(0), rDag.False, rDag.xor(rAll(srcA(i)), rAll(srcB(i))))
        val f0    = rQ(nData); val f1 = rQ(nData + 1); val en = rIns(1)
        rNext(nData) = rDag.mux(rIns(0), rDag.False, rDag.xor(f0, en))
        rNext(nData + 1) = rDag.mux(rIns(0), rDag.False, rDag.xor(f1, rDag.and(f0, en)))
        val rOuts = Vector.tabulate(nData)(i => s"out_$i[0]" -> rQ(i)) ++
          Vector("fsm_out[0]" -> f0, "fsm_out[1]" -> f1)
        val rtlTs = BooleanTransitionSystem(s"S2aRtl_$cIdx", inNames, rOuts, rSts, rNext.toVector, rDag.result)

        // Post-opt FPGA (polarity inv + replicas + 4-bit 1-hot FSM)
        val fDag   = new BoolDagBuilder
        val fIns   = Vector.tabulate(nIn)(fDag.input)
        val fSts   = mutable.ArrayBuffer.empty[TsBitSignal]
        val fNext  = mutable.ArrayBuffer.empty[Int]
        val dIdx   = new Array[Int](nData)
        val rpIdx  = Array.fill(nData)(-1)
        for i <- 0 until nData do
          dIdx(i) = fSts.size; fSts += TsBitSignal(s"ff_$i", "dut", s"ff_$i", 0, invM(i)); fNext += fDag.False
          if repM(i) then
            rpIdx(i) = fSts.size; fSts += TsBitSignal(s"ff_${i}_rep", "dut", s"ff_${i}_rep", 0, invM(i));
            fNext += fDag.False
        val ohBase = fSts.size
        for k <- 0 until 4 do
          fSts += TsBitSignal(s"oh_$k", "dut", s"oh_$k", 0, k == 0); fNext += fDag.False
        val fLogQ  = Vector.tabulate(nData)(i => if invM(i) then fDag.not(fDag.state(dIdx(i))) else fDag.state(dIdx(i)))
        val fAll   = fLogQ ++ fIns
        for i <- 0 until nData do
          val dl = fDag.mux(fIns(0), fDag.False, fDag.xor(fAll(srcA(i)), fAll(srcB(i))))
          val dp = if invM(i) then fDag.not(dl) else dl
          fNext(dIdx(i)) = dp
          if rpIdx(i) >= 0 then fNext(rpIdx(i)) = dp
        val oh     = Vector.tabulate(4)(k => fDag.state(ohBase + k))
        for k <- 0 until 4 do
          fNext(ohBase + k) =
            fDag.mux(fIns(0), if k == 0 then fDag.True else fDag.False, fDag.mux(fIns(1), oh((k + 3) & 3), oh(k)))
        val fOuts  = Vector.tabulate(nData)(i =>
          s"out_$i[0]" -> (if rpIdx(i) >= 0 then { val rq = fDag.state(rpIdx(i)); if invM(i) then fDag.not(rq) else rq }
                           else fLogQ(i))
        ) ++ Vector("fsm_out[0]" -> fDag.or(oh(1), oh(3)), "fsm_out[1]" -> fDag.or(oh(2), oh(3)))
        val fpgaTs =
          BooleanTransitionSystem(s"S2aFpga_$cIdx", inNames, fOuts, fSts.toVector, fNext.toVector, fDag.result)

        val rtlMap = ZoomieRtlAligner.align(
          rtlTs,
          fpgaTs,
          ZoomieRtlAligner.Config(simBatches = 4, simCycles = 20, seed = 0x52a000L + cIdx)
        )
        assert(rtlMap.lecProvenOutputs == rOuts.size)
        assert(rtlMap.retimedStates == 0)
        assert(rtlMap.fsmInvariants.nonEmpty)

        // Advance RTL alone for 11 random cycles to reach an arbitrary mid-execution state (covering all 4 FSM states!)
        val rSim = new BitSimEvaluator(rtlTs)
        val fSim = new BitSimEvaluator(fpgaTs)
        var rCur = rtlTs.states.map(_.initVal).toArray
        for t <- 0 until 11 do
          val inB = Array(t == 0, t == 1 || t == 2 || t == 3 || rng.nextBoolean(), rng.nextBoolean())
          rCur = rSim.stepSingle(inB, rCur)._1

        // Forward-encode RTL -> Physical FPGA cells -> Patch random 93-word CRAM frame -> ICAPE3 WCFG bit-swap -> Readback decode!
        val initPhys = fpgaTs.states.map(s => s.name -> (if s.initVal then 1 else 0)).toMap
        val physMap  = IcapFramePatcher.encodeRtlToPhysicalCells(rtlMap, rCur, initPhys)
        val farAddr  = SlrFrameAddr(cIdx & 3, 0x00400100L + cIdx)
        val bindings = fpgaTs.states.zipWithIndex.map { case (st, idx) =>
          val off = (idx * 73 + cIdx * 17) % (IcapFrameDecoder.UltraScalePlusFrameWords * 32)
          ZoomieCellBinding(
            st.name,
            "FDRE",
            s"SLICE_X0Y$idx",
            "AFF",
            farAddr.slr,
            farAddr.frameAddr,
            off,
            inverted = (idx % 3 == 0)
          )
        }
        val plan     = ZoomiePlan(Vector(farAddr), bindings, Vector.empty, bindings.size, bindings.size, Vector.empty)
        val bgFrame  = Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(rng.nextInt())
        val patchRes = IcapFramePatcher.patchStaticFrames(plan, Map(farAddr -> bgFrame), physMap, activeLowZini = true)
        assert(patchRes.missingCells.isEmpty && patchRes.totalFfPatched == bindings.size)

        // Verify non-target CRAM bits are 100% preserved bit-for-bit!
        val targetMask = new Array[Int](IcapFrameDecoder.UltraScalePlusFrameWords)
        for b <- bindings do targetMask(b.frameOffset / 32) |= (1 << (b.frameOffset % 32))
        val patchedArr = patchRes.patchedFrames(farAddr)
        for w <- 0 until IcapFrameDecoder.UltraScalePlusFrameWords do
          assert((patchedArr(w) & ~targetMask(w)) == (bgFrame(w) & ~targetMask(w)))

        // Roundtrip through SelectMAP bit-swapped WCFG packet and ZoomieStateDecoder readback!
        val wcfgSwapped =
          IcapFramePatcher.buildWcfgPacketWords(farAddr.frameAddr, patchedArr, 0x04b31093L, bitSwapOut = true)
        // Payload frame words sit right after the 16-word UG570 header!
        val rxSwapped   = wcfgSwapped.slice(16, 16 + IcapFrameDecoder.UltraScalePlusFrameWords).toArray
        val decodedPhys = ZoomieStateDecoder.decodePhysicalCells(
          plan,
          Map(farAddr -> rxSwapped),
          framesAreBitSwapped = true,
          activeLowClbReadback = true
        )
        assert(decodedPhys == physMap)

        // Hot-swap into FPGA simulator from `decodedPhys` and verify 25 cycles of 100% identical outputs & recovered RTL bits!
        var fCur = fpgaTs.states.map(s => decodedPhys(s.name) != 0).toArray
        for _ <- 0 until 25 do
          val inB      = Array(false, rng.nextBoolean(), rng.nextBoolean())
          val (rn, ro) = rSim.stepSingle(inB, rCur)
          val (fn, fo) = fSim.stepSingle(inB, fCur)
          assert(ro.toVector == fo.toVector)
          rCur = rn; fCur = fn
          for bit <- rtlTs.states.indices do
            assert(ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(bit), fCur) == rCur(bit))

      // --- S2b: 10 random retimed circuits (dual-island forward-retimed pipelines + 1-hot FSM) -> Z3 BMC invert & encodeSimToFpga ---
      for cIdx <- 0 until 10 do
        val inNames = Vector("rst[0]", "a[0]", "b[0]", "c[0]", "d[0]")
        val op1     = cIdx       % 3 // 0=xor, 1=and, 2=or
        val op2     = (cIdx / 3) % 2 // 0=xor, 1=or

        def combOp(dag: BoolDagBuilder, sel: Int, x: Int, y: Int): Int = sel match
          case 0 => dag.xor(x, y)
          case 1 => dag.and(x, y)
          case _ => dag.or(x, y)

        // Pre-opt RTL: TWO independent retimed pipelines:
        //   Island 0: `p0 <= a; p1 <= b; out0 = op1(p0, p1)` (2 RTL FFs before gate)
        //   Island 1: `q0 <= c; q1 <= d; out1 = op2(q0, q1)` (2 RTL FFs before gate)
        //   Plus a non-retimed direct FF `m <= a ^ d` and a 2-bit binary FSM `fsm[0..1]`!
        val rDag  = new BoolDagBuilder
        val rIn   = Vector.tabulate(5)(rDag.input)
        val rSt   = Vector(
          TsBitSignal("p0[0]", "dut", "p0", 0, false),
          TsBitSignal("p1[0]", "dut", "p1", 0, false),
          TsBitSignal("q0[0]", "dut", "q0", 0, false),
          TsBitSignal("q1[0]", "dut", "q1", 0, false),
          TsBitSignal("m[0]", "dut", "m", 0, false),
          TsBitSignal("fsm[0]", "dut", "fsm", 0, false),
          TsBitSignal("fsm[1]", "dut", "fsm", 1, false)
        )
        val rq    = Vector.tabulate(7)(rDag.state)
        val rNext = Vector(
          rDag.mux(rIn(0), rDag.False, rIn(1)),
          rDag.mux(rIn(0), rDag.False, rIn(2)),
          rDag.mux(rIn(0), rDag.False, rIn(3)),
          rDag.mux(rIn(0), rDag.False, rIn(4)),
          rDag.mux(rIn(0), rDag.False, rDag.xor(rIn(1), rIn(4))),
          rDag.mux(rIn(0), rDag.False, rDag.xor(rq(5), rIn(1))),
          rDag.mux(rIn(0), rDag.False, rDag.xor(rq(6), rDag.and(rq(5), rIn(1))))
        )
        val rOuts = Vector(
          "out0[0]"    -> combOp(rDag, op1, rq(0), rq(1)),
          "out1[0]"    -> combOp(rDag, op2, rq(2), rq(3)),
          "m_out[0]"   -> rq(4),
          "fsm_out[0]" -> rq(5),
          "fsm_out[1]" -> rq(6)
        )
        val rtlTs = BooleanTransitionSystem(s"S2bRtl_$cIdx", inNames, rOuts, rSt, rNext, rDag.result)

        // Post-opt FPGA: BOTH pipelines forward-retimed across gates into single FFs `p_ret`, `q_ret` + inverted `m_inv` + 4-bit 1-hot FSM!
        val fDag   = new BoolDagBuilder
        val fIn    = Vector.tabulate(5)(fDag.input)
        val fSt    = Vector(
          TsBitSignal("p_ret", "dut", "p_ret", 0, false),
          TsBitSignal("q_ret", "dut", "q_ret", 0, false),
          TsBitSignal("m_inv", "dut", "m_inv", 0, true),
          TsBitSignal("oh_0", "dut", "oh_0", 0, true),
          TsBitSignal("oh_1", "dut", "oh_1", 0, false),
          TsBitSignal("oh_2", "dut", "oh_2", 0, false),
          TsBitSignal("oh_3", "dut", "oh_3", 0, false)
        )
        val fq     = Vector.tabulate(7)(fDag.state)
        val fNext  = Vector(
          fDag.mux(fIn(0), fDag.False, combOp(fDag, op1, fIn(1), fIn(2))),
          fDag.mux(fIn(0), fDag.False, combOp(fDag, op2, fIn(3), fIn(4))),
          fDag.not(fDag.mux(fIn(0), fDag.False, fDag.xor(fIn(1), fIn(4)))),
          fDag.mux(fIn(0), fDag.True, fDag.mux(fIn(1), fq(6), fq(3))),
          fDag.mux(fIn(0), fDag.False, fDag.mux(fIn(1), fq(3), fq(4))),
          fDag.mux(fIn(0), fDag.False, fDag.mux(fIn(1), fq(4), fq(5))),
          fDag.mux(fIn(0), fDag.False, fDag.mux(fIn(1), fq(5), fq(6)))
        )
        val fOuts  = Vector(
          "out0[0]"    -> fq(0),
          "out1[0]"    -> fq(1),
          "m_out[0]"   -> fDag.not(fq(2)),
          "fsm_out[0]" -> fDag.or(fq(4), fq(6)),
          "fsm_out[1]" -> fDag.or(fq(5), fq(6))
        )
        val fpgaTs = BooleanTransitionSystem(s"S2bFpga_$cIdx", inNames, fOuts, fSt, fNext, fDag.result)

        val rtlMap = ZoomieRtlAligner.align(
          rtlTs,
          fpgaTs,
          ZoomieRtlAligner.Config(simBatches = 4, simCycles = 20, seed = 0x52b000L + cIdx)
        )
        // Both retiming islands MUST be isolated cleanly while `m` and `fsm` are 1-cycle proven!
        assert(rtlMap.retimingIslands.size == 2)
        assert(rtlMap.retimedStates == 4)

        // Run both circuits for 8 random cycles to reach a non-trivial state at T0
        val rSim = new BitSimEvaluator(rtlTs)
        val fSim = new BitSimEvaluator(fpgaTs)
        var rT0  = rtlTs.states.map(_.initVal).toArray
        var fT0  = fpgaTs.states.map(_.initVal).toArray
        for t <- 0 until 8 do
          val inB = Array(t == 0, rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean())
          rT0 = rSim.stepSingle(inB, rT0)._1
          fT0 = fSim.stepSingle(inB, fT0)._1

        // 1) FPGA -> Sim: invert physical FPGA state at T0 using ZoomieBmcInverter and verify 16 cycles of future output equivalence!
        val window  =
          Vector.fill(16)(Array(false, rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean(), rng.nextBoolean()))
        val invRes  = ZoomieBmcInverter.invert(rtlTs, fpgaTs, rtlMap, fT0, window, maxK = 6)
        assert(invRes.islandReports.forall(_.satisfiable))
        var rInvCur = invRes.rtlBits.clone()
        var fCur    = fT0.clone()
        for t <- 0 until 16 do
          val (rn, ro) = rSim.stepSingle(window(t), rInvCur)
          val (fn, fo) = fSim.stepSingle(window(t), fCur)
          assert(ro.toVector == fo.toVector)
          rInvCur = rn; fCur = fn

        // 2) Sim -> FPGA: forward-encode RTL state at T0 via `IcapFramePatcher.encodeSimToFpga` and verify 16 cycles of future output equivalence!
        val (encPhys, encOk) = IcapFramePatcher.encodeSimToFpga(rtlTs, fpgaTs, rtlMap, rT0, window, maxK = 4)
        assert(encOk)
        var rOrigCur         = rT0.clone()
        var fEncCur          = fpgaTs.states.map(s => encPhys(s.name) != 0).toArray
        for t <- 0 until 16 do
          val (rn, ro) = rSim.stepSingle(window(t), rOrigCur)
          val (fn, fo) = fSim.stepSingle(window(t), fEncCur)
          assert(ro.toVector == fo.toVector)
          rOrigCur = rn; fEncCur = fn

    // ========================================================================
    // S3: Randomized Multi-SLR .ll / ICAPE3 / Wide-Mem / ReplayBundle Roundtrip Fuzzer
    // ========================================================================
    test(
      "S3. Multi-SLR .ll Shadowed-Reg Reconciler, ICAPE3 Bit-Swap/Active-Low & Wide 130-bit Mem ReplayBundle Fuzzer"
    ):
      val rng = new Random(0x53110001L)
      // Verify `selectMapBitSwap` involution across 1,000 random 32-bit words
      for _ <- 0 until 1000 do
        val w = rng.nextInt()
        assert(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.selectMapBitSwap(w)) == w)

      // Test shadowed top-level vs child register names (`Top.cnt` vs `Top.sub.cnt`), mixed Rev4/legacy multi-SLR `.ll`,
      // inverted bits, and wide 130-bit multi-beat memories across 5 randomized snapshots!
      for trial <- 0 until 5 do
        val om      = FameOmSnapshot(
          topName = "Top",
          dutName = "Top",
          stateElements = Vector(
            FameStateElementRecord(0, "FF", "Top", "Top", "cnt", 8, "clock", dontTouch = false),
            FameStateElementRecord(1, "FF", "Sub", "Top.sub", "cnt", 8, "clock", dontTouch = false),
            FameStateElementRecord(2, "FF", "Leaf", "Top.sub.leaf", "wide", 12, "clock", dontTouch = false)
          ),
          memDrains = Vector(
            FameMemDrainRecord(
              id = 0,
              moduleName = "Sub",
              instancePath = "Top.sub",
              memName = "sram130",
              depth = 6,
              width = 130,
              chunkBits = 64,
              wordsPerEntry = 3,
              readLatency = 1,
              clockDomain = "clock"
            )
          )
        )
        // Intentionally list `sub/cnt` BEFORE top-level `cnt` in `.ll` to test shadowed top-level resolution!
        val llLines = mutable.ArrayBuffer.empty[String]
        val frames  = mutable.HashMap.empty[SlrFrameAddr, Array[Int]]
        val truthR  = Array(BigInt(rng.nextInt(256)), BigInt(rng.nextInt(256)), BigInt(rng.nextInt(4096)))
        var bitSeq  = 100L

        def emitRegToLl(regIdx: Int, slr: Int, far: Long, netPrefix: String, sigName: String, width: Int, rev4: Boolean)
          : Unit =
          val addr = SlrFrameAddr(slr, far)
          val arr  = frames.getOrElseUpdate(addr, Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(rng.nextInt()))
          for b <- 0 until width do
            val fOff   = (regIdx * 300 + b * 29 + trial * 11) % (IcapFrameDecoder.UltraScalePlusFrameWords * 32)
            val inv    = ((b + trial)                         % 3 == 0)
            val qBit   = if truthR(regIdx).testBit(b) then 1 else 0
            val cBit   = (qBit ^ (if inv then 1 else 0)) ^ 1 // active-low ZINI
            val wIdx   = fOff / 32
            val bIdx   = fOff                                 % 32
            if cBit != 0 then arr(wIdx) |= (1 << bIdx) else arr(wIdx) &= ~(1 << bIdx)
            val slrTok = if rev4 then s"SLR$slr 0" else s"SLR=$slr"
            val net    = if netPrefix.isEmpty then s"${sigName}_reg[$b]" else s"$netPrefix/${sigName}_reg[$b]"
            val invStr = if inv then " Invert=1" else ""
            llLines += f"Bit $bitSeq 0x$far%08x $fOff $slrTok Block=SLICE_X${regIdx}Y$b Latch=AQ Net=$net$invStr"
            bitSeq += 1

        emitRegToLl(1, 1, 0x00010200L + trial, "sub", "cnt", 8, rev4 = true)
        emitRegToLl(0, 0, 0x00010100L + trial, "", "cnt", 8, rev4 = false)
        emitRegToLl(2, 2, 0x00010300L + trial, "sub/leaf", "wide", 12, rev4 = true)

        val entries = LogicAllocationParser.parse(llLines.mkString("\n"))
        assert(entries.size == 28)
        val plan    = LogicAllocationParser.reconcile(om, entries, strictMode = true)
        assert(plan.coverage.isComplete)
        assert(plan.farFrames.size == 3)

        // Wrap frames through SelectMAP bit-swap + raw FDRO lead-in extraction!
        val swappedFrames = frames.map { case (addr, arr) =>
          val raw = Array.fill(2 + IcapFrameDecoder.UltraScalePlusDummyPadWords)(0) ++
            arr.map(IcapFrameDecoder.selectMapBitSwap) ++ Array.fill(7)(0)
          addr -> IcapFrameDecoder.extractFrameFromRawRead(raw, statusLeadWords = 2)
        }.toMap

        // Wide 130-bit memory entries (3 x 64-bit chunks per entry, top 2 bits in chunk 2)
        val memTruth  = Vector.tabulate(6)(_ => BigInt(130, rng))
        val memChunks = memTruth.flatMap { v =>
          val m64 = (BigInt(1) << 64) - 1
          Vector(v & m64, (v >> 64) & m64, (v >> 128) & BigInt(3))
        }
        val snap      = IcapFrameDecoder.decodeSnapshot(
          om = om,
          plan = plan,
          capturedFrames = swappedFrames,
          drainedMemChunks = Map(0 -> memChunks),
          targetCycle = 42L + trial,
          framesAreBitSwapped = true,
          activeLowClbReadback = true
        )
        for i <- 0 until 3 do assert(BigInt(snap.registers(i).hexValue, 16) == truthR(i))
        for a <- 0 until 6 do assert(BigInt(snap.memories.head.hexEntries(a), 16) == memTruth(a))

        val tmpOut = os.temp.dir(prefix = "zaozi-r5-replay-")
        try
          val man    = ReplayBundleEmitter.emit(tmpOut, om, plan, snap, Vector.empty, windowCycles = 10)
          assert(man.coverage.isComplete && man.memoryCount == 1 && man.registerCount == 3)
          val initSv = os.read(tmpOut / "init_state.sv")
          assert(initSv.contains("u_dut.cnt = 8'h") && initSv.contains("u_dut.sub.cnt = 8'h"))
          assert(initSv.contains("$readmemh(\"mem/mem_0_sram130.hex\", u_dut.sub.sram130);"))
        finally os.remove.all(tmpOut)

    // ========================================================================
    // S4: Real CirctVerilogImporter (`circt-verilog --ir-hw`) Vivado funcsim UltraScale+ Netlist Fuzzer
    // ========================================================================
    test(
      "S4. Real CirctVerilogImporter (circt-verilog --ir-hw) Vivado funcsim Primitive Fuzzer (LUT1..6/MUXF7/CARRY8/FDRE/FDSE)"
    ):
      val rng = new Random(0x54f00c01L)
      for cIdx <- 0 until 5 do
        // Build an 8-bit arithmetic + LUT + MUXF7 + CARRY8 + FDRE/FDSE circuit in BOTH:
        //   (1) Pre-opt RTL BooleanTransitionSystem (4-bit adder + 2-bit inverted reg + 2-bit normal reg), and
        //   (2) Real Vivado `funcsim` gate-level Verilog using `CARRY8`, `LUT2..6`, `MUXF7`, `FDRE`, `FDSE`, `GND`, `VCC`!
        val carryMode = if cIdx % 2 == 0 then "SINGLE_CY8" else "DUAL_CY4"
        val lutInit4  = rng.nextInt(1 << 16) & 0xffff
        val lutInit6  = rng.nextLong()
        val inNames   = Vector("rst[0]") ++ (0 until 8).map(i => s"a[$i]") ++ (0 until 8).map(i => s"b[$i]")

        // 1) Pre-opt RTL TS
        val rDag = new BoolDagBuilder
        val rRst = rDag.input(0)
        val rA   = Vector.tabulate(8)(i => rDag.input(1 + i))
        val rB   = Vector.tabulate(8)(i => rDag.input(9 + i))
        val rSts = Vector.tabulate(8)(i => TsBitSignal(s"acc[$i]", "dut", "acc", i, false)) ++
          Vector(
            TsBitSignal("l4[0]", "dut", "l4", 0, false),
            TsBitSignal("l6[0]", "dut", "l6", 0, false)
          )
        val rQ   = Vector.tabulate(10)(rDag.state)

        // Exact CARRY8 sum semantics for SINGLE_CY8 (full 8-bit add `a + b`) vs DUAL_CY4 (two independent 4-bit adds!)
        val sumBits =
          if carryMode == "SINGLE_CY8" then rDag.bvAdd(rA, rB)
          else rDag.bvAdd(rA.take(4), rB.take(4)) ++ rDag.bvAdd(rA.drop(4), rB.drop(4))
        val l4Val   = rDag.lut(BigInt(lutInit4), Vector(rA(0), rA(1), rB(0), rB(1)))
        val l6Val   = rDag.lut(
          BigInt(java.lang.Long.toUnsignedString(lutInit6)),
          Vector(rA(0), rA(1), rA(2), rB(0), rB(1), rB(2))
        )
        val rNext   = Vector.tabulate(8)(i => rDag.mux(rRst, rDag.False, rDag.xor(rQ(i), sumBits(i)))) ++
          Vector(
            rDag.mux(rRst, rDag.False, l4Val),
            rDag.mux(rRst, rDag.False, rDag.mux(rA(3), l6Val, l4Val))
          )
        val rOuts   = Vector.tabulate(8)(i => s"y[$i]" -> rQ(i)) ++
          Vector("z0[0]" -> rQ(8), "z1[0]" -> rQ(9))
        val rtlTs   = BooleanTransitionSystem(s"S4Rtl_$cIdx", inNames, rOuts, rSts, rNext, rDag.result)

        // 2) Post-opt Vivado funcsim gate-level Verilog (using real CARRY8, LUT2/LUT4/LUT6, MUXF7, FDRE, FDSE!)
        val lut6Hex  = f"$lutInit6%016x"
        val lut4Hex  = f"$lutInit4%04x"
        val funcsimV =
          s"""module S4Fpga_$cIdx (
             |  input        clock,
             |  input        rst,
             |  input  [7:0] a,
             |  input  [7:0] b,
             |  output [7:0] y,
             |  output       z0,
             |  output       z1
             |);
             |  wire gnd_w, vcc_w;
             |  GND u_gnd (.G(gnd_w));
             |  VCC u_vcc (.P(vcc_w));
             |
             |  wire [7:0] s_prop, sum_o, carry_co;
             |  genvar gi;
             |  generate
             |    for (gi = 0; gi < 8; gi = gi + 1) begin : g_prop
             |      LUT2 #(.INIT(4'h6)) u_xor (.O(s_prop[gi]), .I0(a[gi]), .I1(b[gi]));
             |    end
             |  endgenerate
             |  CARRY8 #(.CARRY_TYPE("$carryMode")) u_cy8 (
             |    .CO(carry_co), .O(sum_o), .CI(gnd_w), .CI_TOP(gnd_w), .DI(a), .S(s_prop)
             |  );
             |
             |  wire [7:0] acc_q, acc_d;
             |  // Flip polarity on odd bits using FDSE (~acc)!
             |  generate
             |    for (gi = 0; gi < 8; gi = gi + 1) begin : g_acc
             |      if (gi % 2 == 0) begin : g_pos
             |        LUT2 #(.INIT(4'h6)) u_nx (.O(acc_d[gi]), .I0(acc_q[gi]), .I1(sum_o[gi]));
             |        FDRE #(.INIT(1'b0)) u_ff (.Q(acc_q[gi]), .C(clock), .CE(vcc_w), .D(acc_d[gi]), .R(rst));
             |        assign y[gi] = acc_q[gi];
             |      end else begin : g_neg
             |        // q_bar' = ~( (~q_bar) ^ sum ) = q_bar ^ sum! Reset sets q_bar = 1 (FDSE)
             |        LUT2 #(.INIT(4'h6)) u_nx (.O(acc_d[gi]), .I0(acc_q[gi]), .I1(sum_o[gi]));
             |        FDSE #(.INIT(1'b1)) u_ff (.Q(acc_q[gi]), .C(clock), .CE(vcc_w), .D(acc_d[gi]), .S(rst));
             |        LUT1 #(.INIT(2'h1)) u_inv (.O(y[gi]), .I0(acc_q[gi]));
             |      end
             |    end
             |  endgenerate
             |
             |  wire w_l4, w_l6, w_m7;
             |  LUT4 #(.INIT(16'h$lut4Hex)) u_l4 (.O(w_l4), .I0(a[0]), .I1(a[1]), .I2(b[0]), .I3(b[1]));
             |  LUT6 #(.INIT(64'h$lut6Hex)) u_l6 (.O(w_l6), .I0(a[0]), .I1(a[1]), .I2(a[2]), .I3(b[0]), .I4(b[1]), .I5(b[2]));
             |  MUXF7 u_m7 (.O(w_m7), .I0(w_l4), .I1(w_l6), .S(a[3]));
             |  FDRE #(.INIT(1'b0)) u_ff_l4 (.Q(z0), .C(clock), .CE(vcc_w), .D(w_l4), .R(rst));
             |  FDRE #(.INIT(1'b0)) u_ff_l6 (.Q(z1), .C(clock), .CE(vcc_w), .D(w_m7), .R(rst));
             |endmodule
             |""".stripMargin

        val fpgaTs = CirctVerilogImporter.importToTransitionSystem(funcsimV, topModuleOpt = Some(s"S4Fpga_$cIdx"))
        assert(fpgaTs.states.size == 10)
        val mapRes = ZoomieRtlAligner.align(
          rtlTs,
          fpgaTs,
          ZoomieRtlAligner.Config(simBatches = 4, simCycles = 20, seed = 0x540000L + cIdx)
        )
        assert(mapRes.lecProvenOutputs == rOuts.size)
        assert(mapRes.retimedStates == 0)
        assert(mapRes.deadStates == 0)
        // Verify odd `acc` bits were proven `Inverted` (FDSE) and even `acc` bits `Direct` (FDRE)!
        for i <- 0 until 8 do
          if i % 2 == 1 then assert(mapRes.mappings(i).isInstanceOf[RtlBitMapping.Inverted])
          else assert(mapRes.mappings(i).isInstanceOf[RtlBitMapping.Direct])
end FameRound5FuzzSpec
