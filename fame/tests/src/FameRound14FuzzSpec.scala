// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.FameOm
import me.jiuyang.zaozi.fame.passes.CoerceAsyncToSyncResetPass
import me.jiuyang.zaozi.fame.snapshot.*
import upickle.default.{read, write}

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

/** Round-14 Deep Fuzz Suite (BB1–BB4):
  *   - BB1: `CirctHwIrExtractor` exhaustive HW/Comb/Seq dialect differential fuzzer (256 vectors per op: all 10
  *     `comb.icmp` predicates, `comb.parity`, `comb.reverse`, `comb.replicate`, `comb.truth_table`,
  *     `comb.divu`/`modu`/`divs`/`mods`, `comb.shl`/`shru`/`shrs`, `hw.array_create`/`array_get`/`array_slice`/
  *     `array_concat`/`array_inject`/`aggregate_constant`, `hw.struct_create`/`struct_extract`/`struct_inject`/
  *     `struct_explode`/`bitcast`, `seq.compreg` sync reset & `seq.compreg.ce` clock-enable + sync reset).
  *   - BB2: `ZoomieReplay` adversarial fuzzer (`ZoomieCellMapParser`, `LogicAllocationParser`, `ZoomieStateDecoder`,
  *     `IcapFramePatcher`, `ZoomieReplayEmitter`): multi-SLR `(LOC, BEL)` matching (`AFF`/`BFF`/`CFF2`/`HFF2`/`A5FF`),
  *     `SRL16E`/`RAMB18E2`/`RAMB36E2` classification, inverted `.ll` XOR inverted cells, strict/non-strict missing
  *     BELs, 512-word BRAM injection, colliding watch alias prefixes, JSON manifest roundtrip.
  *   - BB3: `ZoomieRtlAligner` & `ZoomieBmcInverter` multi-island retiming (2 independent retiming islands in 1
  *     circuit) + dual-BRAM `RAMB18E2` cutpoint pairing + folded shell inputs (tied-0 & tied-1) + Vivado `*_rep0_alias`
  *     reset aliasing.
  *   - BB4: `CoerceAsyncToSyncResetPass` & `GoldenGatePipeline.lowerProbesForFpga` deep stress: `openbundle` with
  *     `asyncreset`/`probe<asyncreset>`, nested bundles/vectors of probes & openbundles, `firrtl.ref.sub`/`cast`/
  *     `opensubfield`, 3-level nested `firrtl.layerblock`, `firrtl.ref.define` inside `firrtl.when`, and zero-mutation
  *     rejection matrix (`postIr == preIr`) for shared mixed-ownership modules, blackbox asyncreset, and
  *     `rwprobe`/`force`/`release` (including `extmodule` `rwprobe`).
  */
object FameRound14FuzzSpec extends TestSuite:

  private def withAllDialects[T](body: (Arena, Context) ?=> T): T =
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      val ctx       = summon[ContextApi].contextCreate
      given Context = ctx
      try
        firrtlDialectApi.loadDialect
        hwDialectApi.loadDialect
        omDialectApi.loadDialect
        svDialectApi.loadDialect
        emitDialectApi.loadDialect
        ltlDialectApi.loadDialect
        verifDialectApi.loadDialect
        // Register & load `comb` and `seq` dialects via firtool's dependent-dialect registration
        val dummy = summon[MlirModuleApi].moduleCreateParse("module {}")
        val opts  = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm    = summon[PassManagerApi].passManagerCreate
        try
          pm.lowFIRRTLToHW(opts, "init.fir")
          pm.runOnOp(dummy.getOperation)
        finally
          pm.destroy()
          opts.destroy
          dummy.destroy()
        body
      finally ctx.destroy()
    finally arena.close()

  private def parseMlir(
    text: String
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod = summon[MlirModuleApi].moduleCreateParse(text)
    require(!mod.getOperation.isNull, "Failed to parse MLIR module")
    mod

  private def printOp(
    op: Operation
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    op.print(s => sb.append(s))
    sb.toString()

  private def packInputs(ts: BooleanTransitionSystem, vals: Map[String, BigInt]): Array[Boolean] =
    val arr = new Array[Boolean](ts.inputs.size)
    val re  = """^(.+)\[(\d+)\]$""".r
    for (name, idx) <- ts.inputs.zipWithIndex do
      name match
        case re(base, bStr) =>
          vals.get(base).foreach(v => arr(idx) = v.testBit(bStr.toInt))
        case _              =>
          vals.get(name).foreach(v => arr(idx) = v.testBit(0))
    arr

  private def readOut(ts: BooleanTransitionSystem, outBits: Array[Boolean], port: String, width: Int): BigInt =
    var v = BigInt(0)
    for b <- 0 until width do
      val idx = ts.outputs.indexWhere(_._1 == s"$port[$b]")
      require(idx >= 0, s"Missing output $port[$b] in ${ts.outputs.map(_._1).take(20)}")
      if outBits(idx) then v = v.setBit(b)
    v

  private def toSigned(v: Int, bits: Int): Int =
    val mask = (1 << bits) - 1
    val u    = v & mask
    if (u & (1 << (bits - 1))) != 0 then u - (1 << bits) else u

  val tests = Tests {

    test("BB1: CirctHwIrExtractor exhaustive HW/Comb/Seq differential fuzzer (256 random vectors per op)") {
      // 1a. Combinational HW + Comb exhaustive op coverage
      val combMlir =
        """module {
          |  hw.module @CombFuzzTop(
          |    in %a : i8,
          |    in %b : i8,
          |    in %sh : i8,
          |    in %idx2 : i2,
          |    in %idx1 : i1,
          |    in %e0 : i4,
          |    in %e1 : i4,
          |    in %e2 : i4,
          |    in %e3 : i4,
          |    in %inj : i4,
          |    out o_eq : i1,
          |    out o_ne : i1,
          |    out o_slt : i1,
          |    out o_sle : i1,
          |    out o_sgt : i1,
          |    out o_sge : i1,
          |    out o_ult : i1,
          |    out o_ule : i1,
          |    out o_ugt : i1,
          |    out o_uge : i1,
          |    out o_parity : i1,
          |    out o_rev : i8,
          |    out o_rep : i12,
          |    out o_tt : i1,
          |    out o_divu : i8,
          |    out o_modu : i8,
          |    out o_divs : i8,
          |    out o_mods : i8,
          |    out o_shl : i8,
          |    out o_shru : i8,
          |    out o_shrs : i8,
          |    out o_arr_get : i4,
          |    out o_arr_slice : i8,
          |    out o_arr_inj : i16,
          |    out o_arr_cat : i16,
          |    out o_agg_const : i12,
          |    out o_st_bits : i12,
          |    out o_st_ext_hi : i4,
          |    out o_st_ext_lo : i8,
          |    out o_st_inj : i12,
          |    out o_st_exp_hi : i4,
          |    out o_st_exp_lo : i8,
          |    out o_c128 : i128
          |  ) {
          |    %c1 = hw.constant 1 : i8
          |    %b_nz = comb.or %b, %c1 : i8
          |
          |    %eq  = comb.icmp eq  %a, %b : i8
          |    %ne  = comb.icmp ne  %a, %b : i8
          |    %slt = comb.icmp slt %a, %b : i8
          |    %sle = comb.icmp sle %a, %b : i8
          |    %sgt = comb.icmp sgt %a, %b : i8
          |    %sge = comb.icmp sge %a, %b : i8
          |    %ult = comb.icmp ult %a, %b : i8
          |    %ule = comb.icmp ule %a, %b : i8
          |    %ugt = comb.icmp ugt %a, %b : i8
          |    %uge = comb.icmp uge %a, %b : i8
          |
          |    %par = comb.parity %a : i8
          |    %rev = comb.reverse %a : i8
          |    %rep = comb.replicate %e0 : (i4) -> i12
          |
          |    %a0 = comb.extract %a from 0 : (i8) -> i1
          |    %a1 = comb.extract %a from 1 : (i8) -> i1
          |    %a2 = comb.extract %a from 2 : (i8) -> i1
          |    // lookupTable indexed by {a2 (MSB), a1, a0 (LSB)}: 8'b10110100 = [0,0,1,0,1,1,0,1]
          |    %tt = comb.truth_table %a2, %a1, %a0 -> [false, false, true, false, true, true, false, true]
          |
          |    %divu = comb.divu %a, %b_nz : i8
          |    %modu = comb.modu %a, %b_nz : i8
          |    // Avoid INT_MIN / -1 overflow by clamping divisor bit 7 = 0 (always positive odd divisor)
          |    %c7f  = hw.constant 127 : i8
          |    %b_pos = comb.and %b_nz, %c7f : i8
          |    %divs = comb.divs %a, %b_pos : i8
          |    %mods = comb.mods %a, %b_pos : i8
          |
          |    %shl  = comb.shl  %a, %sh : i8
          |    %shru = comb.shru %a, %sh : i8
          |    %shrs = comb.shrs %a, %sh : i8
          |
          |    // Array ops: CIRCT hw.array_create %e3, %e2, %e1, %e0 puts e0 at index 0 (LSB), e3 at index 3 (MSB)
          |    %arr4 = hw.array_create %e3, %e2, %e1, %e0 : i4
          |    %aget = hw.array_get %arr4[%idx2] : !hw.array<4xi4>, i2
          |    %aslc = hw.array_slice %arr4[%idx2] : (!hw.array<4xi4>) -> !hw.array<2xi4>
          |    %aslc_b = hw.bitcast %aslc : (!hw.array<2xi4>) -> i8
          |    %ainj = hw.array_inject %arr4[%idx2], %inj : !hw.array<4xi4>, i2
          |    %ainj_b = hw.bitcast %ainj : (!hw.array<4xi4>) -> i16
          |
          |    %arr2_hi = hw.array_create %e3, %e2 : i4
          |    %arr2_lo = hw.array_create %e1, %e0 : i4
          |    %acat    = hw.array_concat %arr2_hi, %arr2_lo : !hw.array<2xi4>, !hw.array<2xi4>
          |    %acat_b  = hw.bitcast %acat : (!hw.array<4xi4>) -> i16
          |
          |    %aggc = hw.aggregate_constant [5 : i4, 10 : i4, 3 : i4] : !hw.array<3xi4>
          |    %aggc_b = hw.bitcast %aggc : (!hw.array<3xi4>) -> i12
          |
          |    // Struct ops: !hw.struct<hi: i4, lo: i8>
          |    %st0 = hw.struct_create (%e1, %a) : !hw.struct<hi: i4, lo: i8>
          |    %st_b = hw.bitcast %st0 : (!hw.struct<hi: i4, lo: i8>) -> i12
          |    %st_hi = hw.struct_extract %st0["hi"] : !hw.struct<hi: i4, lo: i8>
          |    %st_lo = hw.struct_extract %st0["lo"] : !hw.struct<hi: i4, lo: i8>
          |    %st_inj = hw.struct_inject %st0["hi"], %inj : !hw.struct<hi: i4, lo: i8>
          |    %st_inj_b = hw.bitcast %st_inj : (!hw.struct<hi: i4, lo: i8>) -> i12
          |    %exp_hi, %exp_lo = hw.struct_explode %st0 : !hw.struct<hi: i4, lo: i8>
          |    %c128 = hw.constant 295990755076957304698161171062762229231 : i128
          |
          |    hw.output %eq, %ne, %slt, %sle, %sgt, %sge, %ult, %ule, %ugt, %uge,
          |      %par, %rev, %rep, %tt, %divu, %modu, %divs, %mods, %shl, %shru, %shrs,
          |      %aget, %aslc_b, %ainj_b, %acat_b, %aggc_b,
          |      %st_b, %st_hi, %st_lo, %st_inj_b, %exp_hi, %exp_lo, %c128 :
          |      i1, i1, i1, i1, i1, i1, i1, i1, i1, i1,
          |      i1, i8, i12, i1, i8, i8, i8, i8, i8, i8, i8,
          |      i4, i8, i16, i16, i12,
          |      i12, i4, i8, i12, i4, i8, i128
          |  }
          |}""".stripMargin

      withAllDialects {
        val mod = parseMlir(combMlir)
        try
          val ts  = CirctHwIrExtractor.extract(mod, "CombFuzzTop")
          val sim = new BitSimEvaluator(ts)
          val rng = new Random(0xbb1_0001L)
          val st0 = new Array[Boolean](ts.states.size)

          // Include corner pairs (0, 0), (0x7f, 0x80), (0x80, 0x7f), (0xff, 0x00), (0x80, 0x80) plus 251 random
          val corners = Vector(
            (0x00, 0x00, 0),
            (0x7f, 0x80, 1),
            (0x80, 0x7f, 7),
            (0xff, 0x00, 8),
            (0x80, 0x80, 15)
          )

          for t <- 0 until 256 do
            val (a, b, sh) =
              if t < corners.size then corners(t)
              else (rng.nextInt(256), rng.nextInt(256), rng.nextInt(16))
            val idx2       = rng.nextInt(4)
            val idx1       = rng.nextInt(2)
            val e0         = rng.nextInt(16)
            val e1         = rng.nextInt(16)
            val e2         = rng.nextInt(16)
            val e3         = rng.nextInt(16)
            val inj        = rng.nextInt(16)

            val inArr   = packInputs(
              ts,
              Map(
                "a"    -> BigInt(a),
                "b"    -> BigInt(b),
                "sh"   -> BigInt(sh),
                "idx2" -> BigInt(idx2),
                "idx1" -> BigInt(idx1),
                "e0"   -> BigInt(e0),
                "e1"   -> BigInt(e1),
                "e2"   -> BigInt(e2),
                "e3"   -> BigInt(e3),
                "inj"  -> BigInt(inj)
              )
            )
            val (_, ob) = sim.stepSingle(inArr, st0)

            val sa = toSigned(a, 8)
            val sb = toSigned(b, 8)
            assert(readOut(ts, ob, "o_eq", 1).toInt == (if a == b then 1 else 0))
            assert(readOut(ts, ob, "o_ne", 1).toInt == (if a != b then 1 else 0))
            assert(readOut(ts, ob, "o_slt", 1).toInt == (if sa < sb then 1 else 0))
            assert(readOut(ts, ob, "o_sle", 1).toInt == (if sa <= sb then 1 else 0))
            assert(readOut(ts, ob, "o_sgt", 1).toInt == (if sa > sb then 1 else 0))
            assert(readOut(ts, ob, "o_sge", 1).toInt == (if sa >= sb then 1 else 0))
            assert(readOut(ts, ob, "o_ult", 1).toInt == (if a < b then 1 else 0))
            assert(readOut(ts, ob, "o_ule", 1).toInt == (if a <= b then 1 else 0))
            assert(readOut(ts, ob, "o_ugt", 1).toInt == (if a > b then 1 else 0))
            assert(readOut(ts, ob, "o_uge", 1).toInt == (if a >= b then 1 else 0))

            assert(readOut(ts, ob, "o_parity", 1).toInt == (Integer.bitCount(a) & 1))
            val expRev = (0 until 8).foldLeft(0)((acc, i) => if ((a >>> i) & 1) != 0 then acc | (1 << (7 - i)) else acc)
            assert(readOut(ts, ob, "o_rev", 8).toInt == expRev)
            assert(readOut(ts, ob, "o_rep", 12).toInt == ((e0 << 8) | (e0 << 4) | e0))

            val ttLut = Vector(0, 0, 1, 0, 1, 1, 0, 1)
            val ttIdx = a & 7
            assert(readOut(ts, ob, "o_tt", 1).toInt == ttLut(ttIdx))

            val bNz    = b | 1
            assert(readOut(ts, ob, "o_divu", 8).toInt == (a / bNz))
            assert(readOut(ts, ob, "o_modu", 8).toInt == (a   % bNz))
            val bPos   = bNz & 0x7f
            assert(readOut(ts, ob, "o_divs", 8).toInt == ((sa / bPos) & 0xff))
            assert(readOut(ts, ob, "o_mods", 8).toInt == ((sa % bPos) & 0xff))

            val expShl  = if sh >= 8 then 0 else (a << sh) & 0xff
            val expShru = if sh >= 8 then 0 else (a >>> sh) & 0xff
            val expShrs = if sh >= 8 then (if sa < 0 then 0xff else 0) else (sa >> sh) & 0xff
            assert(readOut(ts, ob, "o_shl", 8).toInt == expShl)
            assert(readOut(ts, ob, "o_shru", 8).toInt == expShru)
            assert(readOut(ts, ob, "o_shrs", 8).toInt == expShrs)

            val elems = Vector(e0, e1, e2, e3)
            assert(readOut(ts, ob, "o_arr_get", 4).toInt == elems(idx2))

            // array_slice: for in-bounds low = 0,1,2 returns {elems(low+1), elems(low)}
            if idx2 <= 2 then
              val expSlc = (elems(idx2 + 1) << 4) | elems(idx2)
              assert(readOut(ts, ob, "o_arr_slice", 8).toInt == expSlc)

            val injElems = elems.updated(idx2, inj)
            val expInj   = (injElems(3) << 12) | (injElems(2) << 8) | (injElems(1) << 4) | injElems(0)
            assert(readOut(ts, ob, "o_arr_inj", 16).toInt == expInj)
            val expCat   = (e3 << 12) | (e2 << 8) | (e1 << 4) | e0
            assert(readOut(ts, ob, "o_arr_cat", 16).toInt == expCat)
            assert(readOut(ts, ob, "o_agg_const", 12).toInt == ((5 << 8) | (10 << 4) | 3))

            // Struct ops: hi=e1 in [11:8], lo=a in [7:0]
            assert(readOut(ts, ob, "o_st_bits", 12).toInt == ((e1 << 8) | a))
            assert(readOut(ts, ob, "o_st_ext_hi", 4).toInt == e1)
            assert(readOut(ts, ob, "o_st_ext_lo", 8).toInt == a)
            assert(readOut(ts, ob, "o_st_inj", 12).toInt == ((inj << 8) | a))
            assert(readOut(ts, ob, "o_st_exp_hi", 4).toInt == e1)
            assert(readOut(ts, ob, "o_st_exp_lo", 8).toInt == a)
            // Exact 128-bit two's-complement APInt constant: 0xdeadbeef_cafebabe_01234567_89abcdef
            val expC128 = BigInt("deadbeefcafebabe0123456789abcdef", 16)
            assert(readOut(ts, ob, "o_c128", 128) == expC128)
        finally mod.destroy()
      }

      // 1b. Sequential `seq.compreg` (sync reset) & `seq.compreg.ce` (CE + sync reset) + `seq.clock_gate`
      val seqMlir =
        """module {
          |  hw.module @SeqFuzzTop(
          |    in %clk : !seq.clock,
          |    in %g_en : i1,
          |    in %rst : i1,
          |    in %ce : i1,
          |    in %din : i8,
          |    out q_plain : i8,
          |    out q_ce : i8,
          |    out q_gated : i8
          |  ) {
          |    %rst_val_a = hw.constant 165 : i8
          |    %rst_val_b = hw.constant 90  : i8
          |    %r_plain = seq.compreg %din, %clk reset %rst, %rst_val_a : i8
          |    %r_ce    = seq.compreg.ce %din, %clk, %ce reset %rst, %rst_val_b : i8
          |    %gclk    = seq.clock_gate %clk, %g_en
          |    %r_gated = seq.compreg.ce %din, %gclk, %ce reset %rst, %rst_val_b : i8
          |    hw.output %r_plain, %r_ce, %r_gated : i8, i8, i8
          |  }
          |}""".stripMargin

      withAllDialects {
        val mod = parseMlir(seqMlir)
        try
          val ts   = CirctHwIrExtractor.extract(mod, "SeqFuzzTop")
          val sim  = new BitSimEvaluator(ts)
          val rng  = new Random(0xbb1_0002L)
          var st   = new Array[Boolean](ts.states.size)
          var mPln = 0
          var mCe  = 0
          var mGtd = 0

          for cyc <- 0 until 128 do
            val gEn     = rng.nextBoolean()
            val rst     = if cyc < 2 then true else rng.nextInt(5) == 0
            val ce      = rng.nextBoolean()
            val din     = rng.nextInt(256)
            val inArr   = packInputs(
              ts,
              Map(
                "g_en" -> BigInt(if gEn then 1 else 0),
                "rst"  -> BigInt(if rst then 1 else 0),
                "ce"   -> BigInt(if ce then 1 else 0),
                "din"  -> BigInt(din)
              )
            )
            val (ns, o) = sim.stepSingle(inArr, st)
            assert(readOut(ts, o, "q_plain", 8).toInt == mPln)
            assert(readOut(ts, o, "q_ce", 8).toInt == mCe)
            assert(readOut(ts, o, "q_gated", 8).toInt == mGtd)

            // Reference next-state semantics: sync reset has priority over CE, clock gate freezes all updates
            mPln = if rst then 165 else din
            mCe = if rst then 90 else if ce then din else mCe
            if gEn then mGtd = if rst then 90 else if ce then din else mGtd
            st = ns
        finally mod.destroy()
      }
    }

    test(
      "BB2: ZoomieReplay adversarial fuzzer (multi-SLR, BELs, RAMs, inverted latches, 512w BRAM & alias collisions)"
    ) {
      // Multi-SLR .ll with AFF, BFF, CFF2, HFF2, A5FF, inverted latches, and SLR0..SLR3
      val llText =
        """Revision 4
          |; Synthetic multi-SLR Vivado Logic Allocation file
          |Bit 100 0x0001000c 12  SLR0 0 Block=SLICE_X10Y10  Latch=AQ   Net=dut/a_b_reg[0]
          |Bit 101 0x0001000c 45  SLR0 0 Block=SLICE_X10Y10  Latch=BQ   Net=dut/a_b_reg[1] Invert=1
          |Bit 102 0x0001000c 78  SLR0 0 Block=SLICE_X10Y10  Latch=CQ2  Net=dut/a_b_reg[2]
          |Bit 103 0x0001000c 111 SLR0 0 Block=SLICE_X10Y10  Latch=HQ2  Net=dut/a_b_reg[3]
          |Bit 200 0x0002000c 200 SLR1 0 Block=SLICE_X20Y260 Latch=A5Q  Net=dut_a/b_reg[0]
          |Bit 201 0x0002000c 233 SLR1 0 Block=SLICE_X20Y260 Latch=AQ2  Net=dut_a/b_reg[1]
          |Bit 202 0x0003000c 500 SLR2 0 Block=SLICE_X30Y510 Latch=BQ   Net=dut_a/b_reg[2] Invert=1
          |Bit 203 0x0004000c 900 SLR3 0 Block=SLICE_X40Y760 Latch=HQ   Net=dut_a/b_reg[3]
          |""".stripMargin

      val llEntries = LogicAllocationParser.parse(llText)
      assert(llEntries.size == 8)
      assert(llEntries.map(_.slr) == Vector(0, 0, 0, 0, 1, 1, 2, 3))
      assert(llEntries(1).inverted && llEntries(6).inverted)

      // Verify belToLlLatch handles UltraScale+ AND 7-series A5FF
      assert(ZoomieCellMapParser.belToLlLatch("SLICEL.AFF") == "AQ")
      assert(ZoomieCellMapParser.belToLlLatch("SLICEL.BFF") == "BQ")
      assert(ZoomieCellMapParser.belToLlLatch("SLICEM.CFF2") == "CQ2")
      assert(ZoomieCellMapParser.belToLlLatch("SLICEM.HFF2") == "HQ2")
      assert(ZoomieCellMapParser.belToLlLatch("SLICEL.A5FF") == "A5Q")

      // TSV includes FDRE/FDSE/FDCE/FDPE, colliding bus prefixes `dut/a_b` vs `dut_a/b`, SRL16E, RAMB18E2, RAMB36E2
      val tsvText =
        """rel_cell	ref_name	loc	bel	init_val	is_inverted
          |dut/a_b_reg[0]	FDRE	SLICE_X10Y10	SLICEL.AFF	0	0
          |dut/a_b_reg[1]	FDSE	SLICE_X10Y10	SLICEL.BFF	1	1
          |dut/a_b_reg[2]	FDCE	SLICE_X10Y10	SLICEM.CFF2	0	1
          |dut/a_b_reg[3]	FDPE	SLICE_X10Y10	SLICEM.HFF2	1	0
          |dut_a/b_reg[0]	FDRE	SLICE_X20Y260	SLICEL.A5FF	0	0
          |dut_a/b_reg[1]	FDRE	SLICE_X20Y260	SLICEL.AFF2	0	0
          |dut_a/b_reg[2]	FDSE	SLICE_X30Y510	SLICEL.BFF	1	0
          |dut_a/b_reg[3]	FDRE	SLICE_X40Y760	SLICEM.HFF	0	1
          |dut/shift/srl0	SRL16E	SLICE_X50Y50	SLICEM.A6LUT	0	0
          |dut/sram/ram18	RAMB18E2	RAMB18_X0Y0	RAMB18E2_L	0	0
          |dut/sram/ram36	RAMB36E2	RAMB36_X0Y1	RAMB36E2	0	0
          |""".stripMargin

      val cells = ZoomieCellMapParser.parseTsv(tsvText)
      assert(cells.size == 11)
      val plan  = ZoomieCellMapParser.reconcileWithLl(cells, llEntries, strictMode = true)
      assert(plan.totalFfCells == 8)
      assert(plan.matchedFfCells == 8)
      assert(plan.coveragePct == 100.0)
      assert(plan.ramCells.map(_.refName).toSet == Set("RAMB18E2", "RAMB36E2"))
      assert(plan.farFrames.size == 4)

      // Check XOR inversion polarity:
      // dut/a_b_reg[1]: ll.inverted=true ^ cell.isInverted=true => false
      // dut/a_b_reg[2]: ll.inverted=false ^ cell.isInverted=true => true
      // dut_a/b_reg[2]: ll.inverted=true ^ cell.isInverted=false => true
      val invByCell = plan.ffBindings.map(b => b.relCell -> b.inverted).toMap
      assert(!invByCell("dut/a_b_reg[1]"))
      assert(invByCell("dut/a_b_reg[2]"))
      assert(invByCell("dut_a/b_reg[2]"))
      assert(invByCell("dut_a/b_reg[3]"))

      // Missing BEL must throw in strictMode and report exact coverage in non-strictMode
      val cellsWithMissing = cells :+ ZoomiePhysicalCell("dut/orphan_reg", "FDRE", "SLICE_X99Y99", "SLICEL.AFF", "0")
      val threwStrict      =
        scala.util.Try(ZoomieCellMapParser.reconcileWithLl(cellsWithMissing, llEntries, strictMode = true)).isFailure
      assert(threwStrict)
      val nonStrictPlan    = ZoomieCellMapParser.reconcileWithLl(cellsWithMissing, llEntries, strictMode = false)
      assert(nonStrictPlan.matchedFfCells == 8 && nonStrictPlan.totalFfCells == 9)
      assert(nonStrictPlan.missingFfCells.size == 1 && nonStrictPlan.missingFfCells.head.contains("dut/orphan_reg"))

      // 128-round patchStaticFrames <-> ZoomieStateDecoder roundtrip across all 4 SLRs + polarity/bitswap modes
      val rng = new Random(0xbb2_0001L)
      for round <- 0 until 128 do
        val bitSwap    = (round & 1) == 0
        val activeLow  = (round & 2) == 0
        val baseFrames = plan.farFrames.map { addr =>
          addr -> Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(rng.nextInt())
        }.toMap
        val targetMap  = plan.ffBindings.map(b => b.relCell -> rng.nextInt(2)).toMap

        val patched = IcapFramePatcher.patchStaticFrames(plan, baseFrames, targetMap, activeLowZini = activeLow)
        assert(patched.totalFfPatched == 8 && patched.missingCells.isEmpty)

        // Verify non-target bits in every frame are 100% untouched
        val touchedMasks = mutable.HashMap.empty[(SlrFrameAddr, Int), Int]
        for b <- plan.ffBindings do
          val k = (SlrFrameAddr(b.slr, b.frameAddr), b.frameOffset / 32)
          touchedMasks(k) = touchedMasks.getOrElse(k, 0) | (1 << (b.frameOffset % 32))
        for (addr, origArr) <- baseFrames do
          val newArr = patched.patchedFrames(addr)
          for w <- 0 until IcapFrameDecoder.UltraScalePlusFrameWords do
            val keepMask = ~touchedMasks.getOrElse((addr, w), 0)
            assert((origArr(w) & keepMask) == (newArr(w) & keepMask))

        val wireFrames = patched.patchedFrames.view
          .mapValues(arr => if bitSwap then arr.map(IcapFrameDecoder.selectMapBitSwap) else arr)
          .toMap
        val decoded    = ZoomieStateDecoder.decodePhysicalCells(
          plan,
          wireFrames,
          framesAreBitSwapped = bitSwap,
          activeLowClbReadback = activeLow
        )
        assert(decoded == targetMap)

      // ZoomieReplayEmitter: verify 512-word BRAM preserves high half [256..511] AND colliding watch aliases don't duplicate
      val tmpDir = os.temp.dir(prefix = "zaozi-bb2-zoomie-")
      try
        val t0Cells = plan.ffBindings.map(b => b.relCell -> 1).toMap
        val t1Cells = plan.ffBindings.map(b => b.relCell -> 0).toMap
        val mem512  = Vector.tabulate(512)(i => (0xa0000000L + i.toLong) & 0xffffffffL)
        // Multi-BRAM plans must reject single-image `t0MemWords` broadcast and accept explicit per-BRAM `t0MemImages`!
        intercept[IllegalArgumentException]:
          ZoomieReplayEmitter.emit(
            outputDir = tmpDir,
            targetModule = "Bb2Target",
            plan = plan,
            t0Cells = t0Cells,
            t0MemWords = mem512,
            t0Cycle = 42L,
            windowCycles = 16L,
            t1CellsOpt = Some(t1Cells)
          )
        val mem512Big  = mem512.map(BigInt(_))
        val mem1024Big = Vector.tabulate(512)(i => BigInt((0xb0000000L + i.toLong) & 0xffffffffL))
        val manifest   = ZoomieReplayEmitter.emit(
          outputDir = tmpDir,
          targetModule = "Bb2Target",
          plan = plan,
          t0Cells = t0Cells,
          t0MemWords = Vector.empty,
          t0Cycle = 42L,
          windowCycles = 16L,
          t1CellsOpt = Some(t1Cells),
          t0MemImages = Map(0 -> mem512Big, 1 -> mem1024Big)
        )
        val decodedMan = read[ZoomieReplayManifest](os.read(tmpDir / "zoomie_manifest.json"))
        assert(decodedMan == manifest)
        assert(manifest.hasT1Verify && manifest.matchedFfCells == 8 && manifest.ramCellCount == 2)

        // Check 512-word BRAM: mem32[0] = 0xa0000000 and mem32[256] = 0xa0000100 (NOT overwritten by word 0!)
        val initSv = os.read(tmpDir / "zoomie_init_state.sv")
        assert(initSv.contains(".mem32[0] = 32'ha0000000;"))
        assert(initSv.contains(".mem32[256] = 32'ha0000100;"))
        assert(initSv.contains(".mem32[511] = 32'ha00001ff;"))
        assert(!initSv.contains(".mem32[256] = 32'ha0000000;"))

        // Check watch aliases: BOTH `dut/a_b` and `dut_a/b` must get UNIQUE wire names (zero duplicate wire decls!)
        val aliasSv   = os.read(tmpDir / "zoomie_rtl_aliases.sv")
        val wireDecls = aliasSv.linesIterator.filter(_.trim.startsWith("wire ")).toVector
        require(wireDecls.size == 2, s"Expected 2 watch wire declarations, got: $wireDecls")
        val wireNames = wireDecls.map(l => l.trim.split("\\s+").last.stripSuffix(";"))
        require(wireNames.distinct.size == 2, s"Duplicate watch wire names emitted: $wireNames")

        val verSv = os.read(tmpDir / "zoomie_verify_t1.sv")
        assert(verSv.contains("zoomie_t1_mismatches"))
      finally os.remove.all(tmpDir)
    }

    test("BB3: ZoomieRtlAligner multi-island retiming + dual-BRAM pairing + folded shell inputs + *_rep0_alias") {
      // 3a. Single circuit with 2 COMPLETELY DISJOINT true cross-cycle Leiserson-Saxe retiming islands
      //     + normal Direct/Inverted counter + folded shell inputs (`shZ`=0, `shO`=1) + Vivado `*_rep0_alias` reset!
      //
      //     Island 0 (3-bit):
      //       RTL:  ra0 <= rst ? 0 : (inA0 ^ shO), rb0 <= rst ? 0 : (inB0 ^ shZ), acc0 <= rst ? 0 : (acc0 + ra0)
      //             outY0 = ra0 ^ rb0, outAcc0 = acc0
      //       FPGA: qXor0 <= rst_alias ? 0 : ((inA0 ^ 1) ^ inB0), qAcc0 <= rst_alias ? 0 : qAccN0,
      //             qAccN0 <= rst_alias ? 0 : (qAccN0 + (inA0 ^ 1))
      //     Island 1 (3-bit, completely disjoint inputs & outputs!):
      //       RTL:  ra1 <= rst ? 0 : inA1, rb1 <= rst ? 0 : inB1, acc1 <= rst ? 0 : (acc1 + ra1)
      //             outY1 = ra1 ^ rb1, outAcc1 = acc1
      //       FPGA: qXor1 <= rst_alias ? 0 : (inA1 ^ inB1), qAcc1 <= rst_alias ? 0 : qAccN1,
      //             qAccN1 <= rst_alias ? 0 : (qAccN1 + inA1)
      //     Unretimed counter `cnt` (2-bit, bit 1 stored inverted in FPGA) driven by `inC`.
      def buildRtlTs(): BooleanTransitionSystem =
        val d    = new BoolDagBuilder
        val rst  = d.input(0)
        val inA0 = Vector.tabulate(3)(i => d.input(1 + i))
        val inB0 = Vector.tabulate(3)(i => d.input(4 + i))
        val inA1 = Vector.tabulate(3)(i => d.input(7 + i))
        val inB1 = Vector.tabulate(3)(i => d.input(10 + i))
        val inC  = Vector.tabulate(2)(i => d.input(13 + i))
        val shZ  = d.input(15) // folded to 0 in FPGA
        val shO  = d.input(16) // folded to 1 in FPGA

        // States: 0..2=ra0, 3..5=rb0, 6..8=acc0, 9..11=ra1, 12..14=rb1, 15..17=acc1, 18..19=cnt
        val ra0  = Vector.tabulate(3)(i => d.state(i))
        val rb0  = Vector.tabulate(3)(i => d.state(3 + i))
        val acc0 = Vector.tabulate(3)(i => d.state(6 + i))
        val ra1  = Vector.tabulate(3)(i => d.state(9 + i))
        val rb1  = Vector.tabulate(3)(i => d.state(12 + i))
        val acc1 = Vector.tabulate(3)(i => d.state(15 + i))
        val cnt  = Vector.tabulate(2)(i => d.state(18 + i))

        val z3   = d.bvConst(0, 3)
        val z2   = d.bvConst(0, 2)
        val shO3 = Vector(shO, shO, shO)
        val shZ3 = Vector(shZ, shZ, shZ)

        val nRa0  = d.bvMux(rst, z3, d.bvXor(inA0, shO3))
        val nRb0  = d.bvMux(rst, z3, d.bvXor(inB0, shZ3))
        val nAcc0 = d.bvMux(rst, z3, d.bvAdd(acc0, ra0))

        val nRa1  = d.bvMux(rst, z3, inA1)
        val nRb1  = d.bvMux(rst, z3, inB1)
        val nAcc1 = d.bvMux(rst, z3, d.bvAdd(acc1, ra1))

        val nCnt = d.bvMux(rst, z2, d.bvAdd(cnt, inC))

        val outY0 = d.bvXor(ra0, rb0)
        val outY1 = d.bvXor(ra1, rb1)

        val states =
          Vector.tabulate(3)(i => TsBitSignal(s"ra0[$i]", "isl0", "ra0", i)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"rb0[$i]", "isl0", "rb0", i)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"acc0[$i]", "top", "acc0", i)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ra1[$i]", "isl1", "ra1", i)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"rb1[$i]", "isl1", "rb1", i)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"acc1[$i]", "top", "acc1", i)) ++
            Vector.tabulate(2)(i => TsBitSignal(s"cnt[$i]", "top", "cnt", i))

        BooleanTransitionSystem(
          name = "MultiIslandRtl",
          inputs = Vector("reset[0]") ++
            Vector.tabulate(3)(i => s"inA0[$i]") ++ Vector.tabulate(3)(i => s"inB0[$i]") ++
            Vector.tabulate(3)(i => s"inA1[$i]") ++ Vector.tabulate(3)(i => s"inB1[$i]") ++
            Vector.tabulate(2)(i => s"inC[$i]") ++ Vector("shZ[0]", "shO[0]"),
          outputs = outY0.zipWithIndex.map((n, i) => s"outY0[$i]" -> n) ++
            acc0.zipWithIndex.map((n, i) => s"outAcc0[$i]" -> n) ++
            outY1.zipWithIndex.map((n, i) => s"outY1[$i]" -> n) ++
            acc1.zipWithIndex.map((n, i) => s"outAcc1[$i]" -> n) ++
            cnt.zipWithIndex.map((n, i) => s"outC[$i]" -> n),
          states = states,
          nextStates = nRa0 ++ nRb0 ++ nAcc0 ++ nRa1 ++ nRb1 ++ nAcc1 ++ nCnt,
          nodes = d.result
        )

      def buildFpgaTs(): BooleanTransitionSystem =
        val d        = new BoolDagBuilder
        val rstAlias = d.input(0)
        val inA0     = Vector.tabulate(3)(i => d.input(1 + i))
        val inB0     = Vector.tabulate(3)(i => d.input(4 + i))
        val inA1     = Vector.tabulate(3)(i => d.input(7 + i))
        val inB1     = Vector.tabulate(3)(i => d.input(10 + i))
        val inC      = Vector.tabulate(2)(i => d.input(13 + i))
        // input(15) = shZ[0] (unused, folded to 0), input(16) = shO[0] (unused, folded to 1)

        val qXor0  = Vector.tabulate(3)(i => d.state(i))
        val qAcc0  = Vector.tabulate(3)(i => d.state(3 + i))
        val qAccN0 = Vector.tabulate(3)(i => d.state(6 + i))
        val qXor1  = Vector.tabulate(3)(i => d.state(9 + i))
        val qAcc1  = Vector.tabulate(3)(i => d.state(12 + i))
        val qAccN1 = Vector.tabulate(3)(i => d.state(15 + i))
        val fCnt   = Vector.tabulate(2)(i => d.state(18 + i)) // fCnt(1) stored inverted

        val z3      = d.bvConst(0, 3)
        val ones3   = d.bvConst(7, 3)
        val z2      = d.bvConst(0, 2)
        val effInA0 = d.bvXor(inA0, ones3) // shO = 1 folded!

        val nQXor0  = d.bvMux(rstAlias, z3, d.bvXor(effInA0, inB0))
        val nQAcc0  = d.bvMux(rstAlias, z3, qAccN0)
        val nQAccN0 = d.bvMux(rstAlias, z3, d.bvAdd(qAccN0, effInA0))

        val nQXor1  = d.bvMux(rstAlias, z3, d.bvXor(inA1, inB1))
        val nQAcc1  = d.bvMux(rstAlias, z3, qAccN1)
        val nQAccN1 = d.bvMux(rstAlias, z3, d.bvAdd(qAccN1, inA1))

        val realCnt = Vector(fCnt(0), d.not(fCnt(1)))
        val nextCnt = d.bvMux(rstAlias, z2, d.bvAdd(realCnt, inC))
        val nFCnt   = Vector(nextCnt(0), d.not(nextCnt(1)))

        val states =
          Vector.tabulate(3)(i => TsBitSignal(s"ff_x${i}", "obf", s"ff_x$i", 0)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ff_x${3 + i}", "obf", s"ff_x${3 + i}", 0)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ff_x${6 + i}", "obf", s"ff_x${6 + i}", 0)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ff_x${9 + i}", "obf", s"ff_x${9 + i}", 0)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ff_x${12 + i}", "obf", s"ff_x${12 + i}", 0)) ++
            Vector.tabulate(3)(i => TsBitSignal(s"ff_x${15 + i}", "obf", s"ff_x${15 + i}", 0)) ++
            Vector(
              TsBitSignal("ff_x18", "obf", "ff_x18", 0, initVal = false),
              TsBitSignal("ff_x19", "obf", "ff_x19", 0, initVal = true)
            )

        BooleanTransitionSystem(
          name = "MultiIslandFpga",
          inputs = Vector("obf_sync_clear_port_0[0]") ++
            Vector.tabulate(3)(i => s"inA0[$i]") ++ Vector.tabulate(3)(i => s"inB0[$i]") ++
            Vector.tabulate(3)(i => s"inA1[$i]") ++ Vector.tabulate(3)(i => s"inB1[$i]") ++
            Vector.tabulate(2)(i => s"inC[$i]") ++ Vector("shZ[0]", "shO[0]"),
          outputs = qXor0.zipWithIndex.map((n, i) => s"outY0[$i]" -> n) ++
            qAcc0.zipWithIndex.map((n, i) => s"outAcc0[$i]" -> n) ++
            qXor1.zipWithIndex.map((n, i) => s"outY1[$i]" -> n) ++
            qAcc1.zipWithIndex.map((n, i) => s"outAcc1[$i]" -> n) ++
            realCnt.zipWithIndex.map((n, i) => s"outC[$i]" -> n),
          states = states,
          nextStates = nQXor0 ++ nQAcc0 ++ nQAccN0 ++ nQXor1 ++ nQAcc1 ++ nQAccN1 ++ nFCnt,
          nodes = d.result
        )

      val rtlTs  = buildRtlTs()
      val fpgaTs = buildFpgaTs()
      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs, ZoomieRtlAligner.Config(simBatches = 4, simCycles = 20))

      // Verify `obf_sync_clear_port_0[0]` (zero "reset" substring!) was semantically discovered & paired with `reset[0]`!
      assert(rtlMap.sharedInputs.exists { case (ri, _, nm) => ri == 0 && nm == "obf_sync_clear_port_0[0]" })
      // Verify `cnt[0]` Direct, `cnt[1]` Inverted, `acc0`/`acc1` Direct, and 2 distinct retiming islands (`ra0/rb0`, `ra1/rb1`)!
      assert(rtlMap.mappings(18).isInstanceOf[RtlBitMapping.Direct])
      assert(rtlMap.mappings(19).isInstanceOf[RtlBitMapping.Inverted])
      for i <- 0 until 3 do
        assert(rtlMap.mappings(6 + i).isInstanceOf[RtlBitMapping.Direct])
        assert(rtlMap.mappings(15 + i).isInstanceOf[RtlBitMapping.Direct])
      require(
        rtlMap.retimingIslands.size == 2,
        s"Expected 2 disjoint retiming islands, got ${rtlMap.retimingIslands.size}: ${rtlMap.summary}"
      )
      require(
        rtlMap.retimingIslands.forall(_.rtlStateIndices.size == 6),
        s"Unexpected island sizes: ${rtlMap.retimingIslands}"
      )

      // Run ZoomieBmcInverter across 8 random T0 snapshots and verify 100% unique exact inversion on BOTH islands!
      val rtlSim  = new BitSimEvaluator(rtlTs)
      val fpgaSim = new BitSimEvaluator(fpgaTs)
      val rng     = new Random(0xbb3_0001L)
      for trial <- 0 until 8 do
        var rSt = rtlTs.states.map(_.initVal).toArray
        var fSt = fpgaTs.states.map(_.initVal).toArray
        // Warm up 10 cycles from reset (with shZ=0, shO=1)
        for cyc <- 0 until 10 do
          val rst      = cyc < 2
          val rand     = Array.tabulate(17) { k =>
            if k == 0 then rst
            else if k == 15 then false // shZ = 0
            else if k == 16 then true // shO = 1
            else rng.nextBoolean()
          }
          val (rn, ro) = rtlSim.stepSingle(rand, rSt)
          val (fn, fo) = fpgaSim.stepSingle(rand, fSt)
          require(java.util.Arrays.equals(ro, fo), s"Warmup mismatch at trial=$trial cyc=$cyc")
          rSt = rn
          fSt = fn

        // Record 6-cycle window stimulus aligned with `rtlMap.sharedInputs`
        val winStim = Vector.tabulate(6) { _ =>
          val byR = Array.tabulate(17) { k =>
            if k == 0 then false
            else if k == 15 then false
            else if k == 16 then true
            else rng.nextBoolean()
          }
          rtlMap.sharedInputs.map { case (ri, _, _) => byR(ri) }.toArray
        }

        val inv = ZoomieBmcInverter.invert(rtlTs, fpgaTs, rtlMap, fSt, winStim, maxK = 6)
        assert(inv.islandReports.size == 2)
        for rep <- inv.islandReports do
          require(rep.satisfiable && rep.uniqueModel, s"Island ${rep.islandId} not uniquely inverted: $rep")
        require(
          java.util.Arrays.equals(inv.rtlBits, rSt),
          s"Trial $trial: inverted RTL state ${inv.rtlBits.toVector} != ground truth ${rSt.toVector}"
        )

      // 3b. Dual-BRAM (`RAMB18E2`) cutpoint pairing with COMPLETELY OBFUSCATED names & swapped order
      //     (proves formal 2-step Boolean Differential Output-Sensitivity pairing requires ZERO name heuristics!)
      val dR         = new BoolDagBuilder
      val dF         = new BoolDagBuilder
      val rMem0      = Vector.tabulate(32)(b => dR.input(b))
      val rMem1      = Vector.tabulate(32)(b => dR.input(32 + b))
      val fMem1      = Vector.tabulate(32)(b => dF.input(b))      // intentionally FIRST in FPGA!
      val fMem0      = Vector.tabulate(32)(b => dF.input(32 + b)) // intentionally SECOND in FPGA!
      val rtlBramTs  = BooleanTransitionSystem(
        name = "DualBramRtl",
        inputs = Vector.tabulate(32)(b => s"bb:dut.sram.mem0.R0_data[$b]") ++
          Vector.tabulate(32)(b => s"bb:dut.sram.mem1.R0_data[$b]"),
        outputs = Vector.tabulate(32)(b => s"out0[$b]" -> rMem0(b)) ++
          Vector.tabulate(32)(b => s"out1[$b]" -> rMem1(b)),
        states = Vector.empty,
        nextStates = Vector.empty,
        nodes = dR.result
      )
      val fpgaBramTs = BooleanTransitionSystem(
        name = "DualBramFpga",
        inputs = Vector.tabulate(16)(b => s"bb:obf.ram_alpha.DOUTADOUT[$b]") ++
          Vector.tabulate(16)(b => s"bb:obf.ram_alpha.DOUTBDOUT[$b]") ++
          Vector.tabulate(16)(b => s"bb:obf.ram_beta.DOUTADOUT[$b]") ++
          Vector.tabulate(16)(b => s"bb:obf.ram_beta.DOUTBDOUT[$b]"),
        outputs = Vector.tabulate(32)(b => s"out0[$b]" -> fMem0(b)) ++
          Vector.tabulate(32)(b => s"out1[$b]" -> fMem1(b)),
        states = Vector.empty,
        nextStates = Vector.empty,
        nodes = dF.result
      )
      val bramMap    =
        ZoomieRtlAligner.align(rtlBramTs, fpgaBramTs, ZoomieRtlAligner.Config(simBatches = 2, simCycles = 8))
      require(
        bramMap.sharedInputs.size == 64 && bramMap.sharedOutputs.size == 64,
        s"Expected 64 dual-BRAM pairs, got in=${bramMap.sharedInputs.size} out=${bramMap.sharedOutputs.size}"
      )
      require(
        bramMap.sharedInputs.map(_._2).distinct.size == 64,
        s"Dual-BRAM inputs collided onto ${bramMap.sharedInputs.map(_._2).distinct.size}/64 FPGA bits!"
      )
      require(
        bramMap.lecProvenOutputs == 64 && bramMap.lecTotalOutputs == 64,
        s"Dual-BRAM LEC failed: ${bramMap.summary}"
      )

      // 3c. Global Z3 SAT encoder (`encodeRtlToPhysicalCells`) on overlapping 14-bit Gray + Direct chain
      //     (exceeds the legacy 12-bit brute-force cap and verifies global consistency!)
      val satN     = 14
      val satCells = Vector.tabulate(satN)(i => s"gray_ff_$i")
      val satMappings: Vector[RtlBitMapping] =
        Vector.tabulate(satN - 1) { k =>
          RtlBitMapping.BoolDecode(Vector(k, k + 1), Vector(satCells(k), satCells(k + 1)), Vector(1, 2))
        } :+ RtlBitMapping.Direct(satN - 1, satCells(satN - 1))
      val satMap = ZoomieRtlMap(
        rtlModule = "Gray14Rtl",
        fpgaModule = "Gray14Fpga",
        rtlStateNames = Vector.tabulate(satN)(i => s"r[$i]"),
        fpgaStateNames = satCells,
        sharedInputs = Vector.empty,
        sharedOutputs = Vector.empty,
        mappings = satMappings,
        retimingIslands = Vector.empty,
        cegarIterations = 1,
        lecProvenOutputs = 0,
        lecTotalOutputs = 0,
        lecProvenStates = satN,
        deadStates = 0,
        retimedStates = 0
      )
      val satRng = new Random(0x5a7_0014L)
      for _ <- 0 until 8 do
        val target = Array.fill(satN)(satRng.nextBoolean())
        val phys   = IcapFramePatcher.encodeRtlToPhysicalCells(satMap, target)
        val fArr   = Array.tabulate(satN)(i => phys(satCells(i)) != 0)
        for k <- 0 until satN do
          val decoded = ZoomieRtlAligner.evalMappingBit(satMappings(k), fArr)
          require(decoded == target(k), s"14-bit overlapping SAT encode mismatch at bit $k")
    }

    test("BB4: CoerceAsyncToSyncResetPass openbundle + lowerProbesForFpga 3-level layers & zero-mutation matrix") {
      // 4a. CoerceAsyncToSyncResetPass on DUT with `!firrtl.openbundle<rst: asyncreset, p: probe<asyncreset>>` +
      //     nested bundle/vector of asyncreset/reset + `firrtl.regreset {resetType = AsyncReset}` + casts
      val openBundleResetMlir =
        """module {
          |  firrtl.circuit "OpenResetTop" {
          |    firrtl.module @OpenResetTop(
          |      in %clock: !firrtl.clock,
          |      in %ob: !firrtl.openbundle<rst: asyncreset, v: uint<4>, p flip: probe<asyncreset>>,
          |      in %rv: !firrtl.vector<bundle<r: reset>, 2>,
          |      in %din: !firrtl.uint<8>,
          |      out %dout: !firrtl.uint<8>
          |    ) {
          |      %rst_a = firrtl.opensubfield %ob[rst] : !firrtl.openbundle<rst: asyncreset, v: uint<4>, p flip: probe<asyncreset>>
          |      %p_fld = firrtl.opensubfield %ob[p] : !firrtl.openbundle<rst: asyncreset, v: uint<4>, p flip: probe<asyncreset>>
          |      %send_r = firrtl.ref.send %rst_a : !firrtl.asyncreset
          |      firrtl.ref.define %p_fld, %send_r : !firrtl.probe<asyncreset>
          |
          |      %rv0 = firrtl.subindex %rv[0] : !firrtl.vector<bundle<r: reset>, 2>
          |      %rv0_r = firrtl.subfield %rv0[r] : !firrtl.bundle<r: reset>
          |      %r_u1 = firrtl.asUInt %rv0_r : (!firrtl.reset) -> !firrtl.uint<1>
          |      %r_as_async = firrtl.asAsyncReset %r_u1 : (!firrtl.uint<1>) -> !firrtl.asyncreset
          |
          |      %c0 = firrtl.constant 0 : !firrtl.uint<8>
          |      %reg1 = firrtl.regreset %clock, %rst_a, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |      %reg2 = firrtl.regreset %clock, %r_as_async, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |      firrtl.matchingconnect %reg1, %din : !firrtl.uint<8>
          |      firrtl.matchingconnect %reg2, %reg1 : !firrtl.uint<8>
          |      firrtl.matchingconnect %dout, %reg2 : !firrtl.uint<8>
          |    }
          |  }
          |}""".stripMargin

      withAllDialects {
        val mod = parseMlir(openBundleResetMlir)
        try
          val res   = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              coerceAsyncReset = true,
              synthLtl = false,
              extractSignals = false,
              encodeTelemetry = false,
              fame1Transform = false,
              enableLayersForFpga = true
            )
          )
          assert(res.verilog.contains("module OpenResetTop"))
          assert(!res.verilog.contains("posedge") || !res.verilog.contains("or posedge"))
          val paths = res.om.coercedResets.map(_.portPath).toSet
          require(paths.contains("ob.rst"), s"Missing ob.rst in coercedResets: $paths")
          require(paths.contains("ob.p"), s"Missing ob.p in coercedResets: $paths")
          assert(paths.contains("rv[0].r") && paths.contains("rv[1].r"))
        finally mod.destroy()
      }

      // 4b. 3-level nested `firrtl.layerblock` (`@L1::@L2::@L3`) + colored nested `openbundle` + `firrtl.ref.sub`
      //     (bundle & vector) + `firrtl.ref.cast` + `firrtl.ref.define` inside `firrtl.when`
      val nestedLayersProbesMlir =
        """module {
          |  firrtl.circuit "NestedProbeTop" {
          |    firrtl.layer @L1 bind {
          |      firrtl.layer @L2 bind {
          |        firrtl.layer @L3 bind {}
          |      }
          |    }
          |    firrtl.module private @Leaf(
          |      in %clock: !firrtl.clock,
          |      in %en: !firrtl.uint<1>,
          |      in %x: !firrtl.uint<4>,
          |      in %y: !firrtl.uint<8>,
          |      out %ob: !firrtl.openbundle<inner: openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>>
          |    ) {
          |      %inner = firrtl.opensubfield %ob[inner] : !firrtl.openbundle<inner: openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>>
          |      %v_f   = firrtl.opensubfield %inner[v]  : !firrtl.openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>
          |      %pb_f  = firrtl.opensubfield %inner[pb] : !firrtl.openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>
          |      %pv_f  = firrtl.opensubfield %inner[pv] : !firrtl.openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>
          |      firrtl.matchingconnect %v_f, %x : !firrtl.uint<4>
          |
          |      %bw = firrtl.wire : !firrtl.bundle<a: uint<4>, b: uint<8>>
          |      %bw_a = firrtl.subfield %bw[a] : !firrtl.bundle<a: uint<4>, b: uint<8>>
          |      %bw_b = firrtl.subfield %bw[b] : !firrtl.bundle<a: uint<4>, b: uint<8>>
          |      firrtl.matchingconnect %bw_a, %x : !firrtl.uint<4>
          |      firrtl.matchingconnect %bw_b, %y : !firrtl.uint<8>
          |
          |      %vw = firrtl.wire : !firrtl.vector<uint<4>, 2>
          |      %vw0 = firrtl.subindex %vw[0] : !firrtl.vector<uint<4>, 2>
          |      %vw1 = firrtl.subindex %vw[1] : !firrtl.vector<uint<4>, 2>
          |      firrtl.matchingconnect %vw0, %x : !firrtl.uint<4>
          |      firrtl.matchingconnect %vw1, %x : !firrtl.uint<4>
          |
          |      firrtl.layerblock @L1 {
          |        firrtl.layerblock @L1::@L2 {
          |          firrtl.layerblock @L1::@L2::@L3 {
          |            %sb = firrtl.ref.send %bw : !firrtl.bundle<a: uint<4>, b: uint<8>>
          |            %sbc = firrtl.ref.cast %sb : (!firrtl.probe<bundle<a: uint<4>, b: uint<8>>>) -> !firrtl.probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>
          |            firrtl.when %en : !firrtl.uint<1> {
          |              firrtl.ref.define %pb_f, %sbc : !firrtl.probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>
          |            }
          |            %sv = firrtl.ref.send %vw : !firrtl.vector<uint<4>, 2>
          |            %svc = firrtl.ref.cast %sv : (!firrtl.probe<vector<uint<4>, 2>>) -> !firrtl.probe<vector<uint<4>, 2>, @L1::@L2::@L3>
          |            firrtl.ref.define %pv_f, %svc : !firrtl.probe<vector<uint<4>, 2>, @L1::@L2::@L3>
          |          }
          |        }
          |      }
          |    }
          |    firrtl.module @NestedProbeTop(
          |      in %clock: !firrtl.clock,
          |      in %en: !firrtl.uint<1>,
          |      in %x: !firrtl.uint<4>,
          |      in %y: !firrtl.uint<8>,
          |      out %out_b: !firrtl.probe<uint<8>, @L1::@L2::@L3>,
          |      out %out_v: !firrtl.probe<uint<4>, @L1::@L2::@L3>
          |    ) {
          |      %l_clk, %l_en, %l_x, %l_y, %l_ob = firrtl.instance leaf @Leaf(
          |        in clock: !firrtl.clock,
          |        in en: !firrtl.uint<1>,
          |        in x: !firrtl.uint<4>,
          |        in y: !firrtl.uint<8>,
          |        out ob: !firrtl.openbundle<inner: openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>>
          |      )
          |      firrtl.matchingconnect %l_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %l_en, %en : !firrtl.uint<1>
          |      firrtl.matchingconnect %l_x, %x : !firrtl.uint<4>
          |      firrtl.matchingconnect %l_y, %y : !firrtl.uint<8>
          |
          |      %inner = firrtl.opensubfield %l_ob[inner] : !firrtl.openbundle<inner: openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>>
          |      %pb_f  = firrtl.opensubfield %inner[pb]   : !firrtl.openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>
          |      %pv_f  = firrtl.opensubfield %inner[pv]   : !firrtl.openbundle<v: uint<4>, pb: probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>, pv: probe<vector<uint<4>, 2>, @L1::@L2::@L3>>
          |
          |      firrtl.layerblock @L1 {
          |        firrtl.layerblock @L1::@L2 {
          |          firrtl.layerblock @L1::@L2::@L3 {
          |            %sub_b = firrtl.ref.sub %pb_f[1] : !firrtl.probe<bundle<a: uint<4>, b: uint<8>>, @L1::@L2::@L3>
          |            %res_b = firrtl.ref.resolve %sub_b : !firrtl.probe<uint<8>, @L1::@L2::@L3>
          |            %obs_b = firrtl.node %res_b : !firrtl.uint<8>
          |            %re_b  = firrtl.ref.send %obs_b : !firrtl.uint<8>
          |            %re_bc = firrtl.ref.cast %re_b : (!firrtl.probe<uint<8>>) -> !firrtl.probe<uint<8>, @L1::@L2::@L3>
          |            firrtl.ref.define %out_b, %re_bc : !firrtl.probe<uint<8>, @L1::@L2::@L3>
          |
          |            %sub_v = firrtl.ref.sub %pv_f[1] : !firrtl.probe<vector<uint<4>, 2>, @L1::@L2::@L3>
          |            firrtl.ref.define %out_v, %sub_v : !firrtl.probe<uint<4>, @L1::@L2::@L3>
          |          }
          |        }
          |      }
          |    }
          |  }
          |}""".stripMargin

      withAllDialects {
        val mod = parseMlir(nestedLayersProbesMlir)
        try
          val res = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              coerceAsyncReset = false,
              synthLtl = false,
              extractSignals = false,
              encodeTelemetry = false,
              fame1Transform = false,
              enableLayersForFpga = true
            )
          )
          assert(res.verilog.contains("module NestedProbeTop"))
          require(!res.verilog.contains("bind "), "No SV bind statements expected after lowerProbesForFpga")
        finally mod.destroy()
      }

      // 4c. Zero-mutation rejection matrix (`postIr == preIr`)
      val sharedAsyncChildMlir =
        """module {
          |  firrtl.circuit "SharedTop" {
          |    firrtl.module private @SharedLeaf(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset, out %q: !firrtl.uint<4>) {
          |      %c0 = firrtl.constant 0 : !firrtl.uint<4>
          |      %r  = firrtl.regreset %clock, %rst, %c0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<4>, !firrtl.uint<4>
          |      firrtl.matchingconnect %r, %c0 : !firrtl.uint<4>
          |      firrtl.matchingconnect %q, %r : !firrtl.uint<4>
          |    }
          |    firrtl.module private @Dut(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset, out %q: !firrtl.uint<4>) {
          |      %c, %r, %qo = firrtl.instance u_in @SharedLeaf(in clock: !firrtl.clock, in rst: !firrtl.asyncreset, out q: !firrtl.uint<4>)
          |      firrtl.matchingconnect %c, %clock : !firrtl.clock
          |      firrtl.matchingconnect %r, %rst : !firrtl.asyncreset
          |      firrtl.matchingconnect %q, %qo : !firrtl.uint<4>
          |    }
          |    firrtl.module @SharedTop(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset, out %q0: !firrtl.uint<4>, out %q1: !firrtl.uint<4>) {
          |      %c0, %r0, %qo0 = firrtl.instance u_dut @Dut(in clock: !firrtl.clock, in rst: !firrtl.asyncreset, out q: !firrtl.uint<4>)
          |      %c1, %r1, %qo1 = firrtl.instance u_out @SharedLeaf(in clock: !firrtl.clock, in rst: !firrtl.asyncreset, out q: !firrtl.uint<4>)
          |      firrtl.matchingconnect %c0, %clock : !firrtl.clock
          |      firrtl.matchingconnect %r0, %rst : !firrtl.asyncreset
          |      firrtl.matchingconnect %c1, %clock : !firrtl.clock
          |      firrtl.matchingconnect %r1, %rst : !firrtl.asyncreset
          |      firrtl.matchingconnect %q0, %qo0 : !firrtl.uint<4>
          |      firrtl.matchingconnect %q1, %qo1 : !firrtl.uint<4>
          |    }
          |  }
          |}""".stripMargin

      val blackboxAsyncMlir =
        """module {
          |  firrtl.circuit "BbAsyncTop" {
          |    firrtl.extmodule private @AsyncBb(in rst: !firrtl.asyncreset)
          |    firrtl.module @BbAsyncTop(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset) {
          |      %r = firrtl.instance bb @AsyncBb(in rst: !firrtl.asyncreset)
          |      firrtl.matchingconnect %r, %rst : !firrtl.asyncreset
          |    }
          |  }
          |}""".stripMargin

      val rwProbeOpMlir =
        """module {
          |  firrtl.circuit "RwProbeOpTop" {
          |    firrtl.module @RwProbeOpTop(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<4>) {
          |      %w, %rw = firrtl.wire forceable : !firrtl.uint<4>, !firrtl.rwprobe<uint<4>>
          |      firrtl.matchingconnect %w, %x : !firrtl.uint<4>
          |      firrtl.ref.force %clock, %en, %rw, %x : !firrtl.clock, !firrtl.uint<1>, !firrtl.rwprobe<uint<4>>, !firrtl.uint<4>
          |    }
          |  }
          |}""".stripMargin

      val extRwProbeMlir =
        """module {
          |  firrtl.circuit "ExtRwProbeTop" {
          |    firrtl.extmodule private @BbRw(out p: !firrtl.rwprobe<uint<4>>)
          |    firrtl.module @ExtRwProbeTop(in %clock: !firrtl.clock, in %x: !firrtl.uint<4>) {
          |      %p = firrtl.instance bb @BbRw(out p: !firrtl.rwprobe<uint<4>>)
          |    }
          |  }
          |}""".stripMargin

      def assertZeroMutation(label: String, mlirText: String)(run: Operation => (Arena, Context) ?=> Unit): Unit =
        withAllDialects {
          val mod = parseMlir(mlirText)
          try
            val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
            val preIr   = printOp(mod.getOperation)
            val threw   =
              try
                run(circuit)
                false
              catch case _: IllegalStateException | _: IllegalArgumentException => true
            require(threw, s"Expected rejection for $label")
            val postIr  = printOp(mod.getOperation)
            require(postIr == preIr, s"IR was mutated on rejected case $label!")
          finally mod.destroy()
        }

      assertZeroMutation("shared-async-child", sharedAsyncChildMlir) { c =>
        new CoerceAsyncToSyncResetPass(dutModuleName = Some("Dut")).runOnOperation(c)
      }
      assertZeroMutation("blackbox-asyncreset", blackboxAsyncMlir) { c =>
        new CoerceAsyncToSyncResetPass().runOnOperation(c)
      }
      assertZeroMutation("rwprobe-force-op", rwProbeOpMlir) { c =>
        GoldenGatePipeline.lowerProbesForFpga(c)
      }
      assertZeroMutation("extmodule-rwprobe-port", extRwProbeMlir) { c =>
        GoldenGatePipeline.lowerProbesForFpga(c)
      }
    }
  }
end FameRound14FuzzSpec
