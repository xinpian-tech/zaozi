// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.syntheke.{wrapper, Protocol}
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.*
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
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, Module as MlirModule, ModuleApi as MlirModuleApi, given}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

import java.lang.foreign.Arena

/** Round-6 pure-Scala hardware-simulation differential & roundtrip fuzz suite targeting:
  *   - T1: Bit-exact hardware-to-software telemetry codec roundtrip (`ZeroSkipRleCodec` multi-chunk >46 events +
  *     `SparseChunkCodec` 8-bit chunks) under always-ready AND 10 hostile Ready-Valid backpressure stall schedules
  *     (verifying Ready-Valid flit immutability, zero event loss, print payload packing, delta_cycles sum, overflow);
  *   - T2: 4-level diamond-DAG multi-clock hierarchy + `when`/`else`/`layerblock` `SignalExtractPass` (`assert`,
  *     `assume`, `cover`, `stop`, `printf`) + `ProbeWiringHelper` differential simulation + mixed-ownership
  *     zero-mutation rejection;
  *   - T3: Pre-placed Syntheke `FameTelemetrySlot` with `!firrtl.asyncreset` + `Fame1TransformPass` stall-invariance
  *     fuzzer (verifying telemetry backpressure freezes DUT clock cleanly with zero lost events);
  *   - T4: `FameProtocols` negotiation (valid & rejection checks) + `FameOm` MLIR/omlib evaluation roundtrip fuzzer.
  */
object FameRound6FuzzSpec extends TestSuite:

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
      require(pm.lowFIRRTLToHW(opts, "r6fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(!pm.runOnOp(mod.getOperation).failed, "FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, topName)

  private def setB(arr: Array[Long], m: Map[String, Int], n: String, w: Int, v: Long): Unit =
    for b <- 0 until w do m.get(s"$n[$b]").foreach(i => arr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)

  private def getB(res: Array[Long], m: Map[String, Int], n: String, w: Int): Long =
    var acc = 0L
    for b <- 0 until w do m.get(s"$n[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
    acc

  val tests = Tests:

    // ========================================================================
    // T1: Bit-Exact Hardware-to-Software Telemetry Codec Roundtrip Fuzzer (ZeroSkipRle & SparseChunk)
    // ========================================================================
    test(
      "T1. TelemetryEncoderPass Bit-Exact Multi-Chunk Hardware->Software Roundtrip & Ready-Valid Stall Stability Fuzzer (ZeroSkipRle + SparseChunk)"
    ):
      // Build a DUT with 50 asserts (> 46 payloadW -> triggers ZeroSkipRle multi-chunk `assertIdxMode = true` AND
      // 7+ chunks in SparseChunk!), 4 covers, 2 assumes, 1 stop, and 2 printfs (0-arg + mixed SInt<8>/UInt<12>).
      val nAsserts = 50
      val nCovers  = 4
      val sb       = new StringBuilder
      sb.append("""module { firrtl.circuit "TelCodecFuzz" {
                  |  firrtl.module @TelCodecFuzz(
                  |    in %clock: !firrtl.clock,
                  |    in %a_fail: !firrtl.uint<50>,
                  |    in %c_hit: !firrtl.uint<4>,
                  |    in %asm_fail: !firrtl.uint<2>,
                  |    in %stop_en: !firrtl.uint<1>,
                  |    in %p0_en: !firrtl.uint<1>,
                  |    in %p1_en: !firrtl.uint<1>,
                  |    in %p1_s8: !firrtl.sint<8>,
                  |    in %p1_u12: !firrtl.uint<12>
                  |  ) attributes {convention = #firrtl<convention scalarized>} {
                  |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
                  |""".stripMargin)
      for i <- 0 until nAsserts do
        sb.append(
          s"""    %af_$i = firrtl.bits %a_fail $i to $i : (!firrtl.uint<50>) -> !firrtl.uint<1>
             |    %ap_$i = firrtl.not %af_$i : (!firrtl.uint<1>) -> !firrtl.uint<1>
             |    "firrtl.assert"(%clock, %ap_$i, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "a$i", name = "a$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
             |""".stripMargin
        )
      for i <- 0 until 2 do
        sb.append(
          s"""    %mf_$i = firrtl.bits %asm_fail $i to $i : (!firrtl.uint<2>) -> !firrtl.uint<1>
             |    %mp_$i = firrtl.not %mf_$i : (!firrtl.uint<1>) -> !firrtl.uint<1>
             |    "firrtl.assume"(%clock, %mp_$i, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m$i", name = "m$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
             |""".stripMargin
        )
      for i <- 0 until nCovers do
        sb.append(
          s"""    %ch_$i = firrtl.bits %c_hit $i to $i : (!firrtl.uint<4>) -> !firrtl.uint<1>
             |    "firrtl.cover"(%clock, %ch_$i, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "c$i", name = "c$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
             |""".stripMargin
        )
      sb.append(
        """    "firrtl.stop"(%clock, %stop_en) <{exitCode = 1 : i32, name = "s0"}> : (!firrtl.clock, !firrtl.uint<1>) -> ()
          |    "firrtl.printf"(%clock, %p0_en) <{formatString = "p0\n", name = "p0"}> : (!firrtl.clock, !firrtl.uint<1>) -> ()
          |    "firrtl.printf"(%clock, %p1_en, %p1_s8, %p1_u12) <{formatString = "p1=%d,%d\n", name = "p1"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.sint<8>, !firrtl.uint<12>) -> ()
          |  }
          |} }""".stripMargin
      )
      val dutSrc   = sb.toString()

      for codec <- Seq(ZeroSkipRleCodec, SparseChunkCodec) do
        val (ts, om) = withContext:
          val mod     = parseOrThrow(dutSrc)
          new SignalExtractPass().runStandalone(mod.getOperation)
          new TelemetryEncoderPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(s"${FameCompressionCodec.OptionName}=${codec.caseName}".stringAttrGet).arrayAttrGet
          )
          val snap    = FameOm.readFromCircuit(circuit)
          (lowerToTs(mod, "TelCodecFuzz"), snap)

        // OM must have exact 50 asserts + 2 assumes + 4 covers + 1 stop = 57 events, and 2 prints!
        assert(om.events.size == 57)
        assert(om.events.count(_.kind == "Assert") == 50)
        assert(om.events.count(_.kind == "Assume") == 2)
        assert(om.events.count(_.kind == "Cover") == 4)
        assert(om.events.count(_.kind == "Stop") == 1)
        assert(om.prints.size == 2)

        val sim   = new BitSimEvaluator(ts)
        val inM   = ts.inputs.zipWithIndex.toMap
        val outM  = ts.outputs.map(_._1).zipWithIndex.toMap
        val inArr = new Array[Long](ts.inputs.size)

        // Helper: simulate a stimulus sequence under an arbitrary ready schedule and decode every emitted 64-bit flit!
        // Event order in SignalExtractPass follows uid order: 0..49 asserts, 50..51 assumes, 52..55 covers, 56 stop.
        // ZeroSkipRle partitions into assertEvs (53 signals: 50 asserts + 2 assumes + 1 stop -> 2 chunks of 38 bits)
        // and coverEvs (4 signals -> 1 direct chunk); SparseChunk puts all 57 events into 8-bit chunks (8 chunks).
        val assertBankIds: Vector[Int] = om.events.filterNot(_.kind == "Cover").map(_.id)
        val coverBankIds:  Vector[Int] = om.events.filter(_.kind == "Cover").map(_.id)
        val allEventIds:   Vector[Int] = om.events.map(_.id)

        final case class StimCycle(
          aFail:   Long,
          asmFail: Int,
          cHit:    Int,
          stopEn:  Boolean,
          p0:      Boolean,
          p1:      Boolean,
          s8:      Int,
          u12:     Int)

        def runSim(stim: Vector[StimCycle], readyFn: Int => Boolean): (Vector[(Int, Int, Long)], Boolean) =
          var st = new Array[Long](ts.states.size)
          // Reset pulse for 2 cycles on `fame_monitor_init_reset`
          for _ <- 0 until 2 do
            java.util.Arrays.fill(inArr, 0L)
            setB(inArr, inM, "fame_monitor_init_reset", 1, 1)
            st = sim.step64(inArr, st)._1

          val flits    = mutable.ArrayBuffer.empty[(Int, Int, Long)] // (kind, delta, payload)
          var prevHold = false
          var prevFlit = 0L
          val totalCyc = stim.size + 40                              // extra drain cycles at end
          for t <- 0 until totalCyc do
            java.util.Arrays.fill(inArr, 0L)
            val rdy       = if t < stim.size then readyFn(t) else true
            setB(inArr, inM, "telemetry_clock_ready", 1, if rdy then 1 else 0)
            if t < stim.size then
              val s = stim(t)
              setB(inArr, inM, "a_fail", 50, s.aFail)
              setB(inArr, inM, "asm_fail", 2, s.asmFail)
              setB(inArr, inM, "c_hit", 4, s.cHit)
              setB(inArr, inM, "stop_en", 1, if s.stopEn then 1 else 0)
              setB(inArr, inM, "p0_en", 1, if s.p0 then 1 else 0)
              setB(inArr, inM, "p1_en", 1, if s.p1 then 1 else 0)
              setB(inArr, inM, "p1_s8", 8, s.s8 & 0xff)
              setB(inArr, inM, "p1_u12", 12, s.u12 & 0xfff)
            val (ns, res) = sim.step64(inArr, st)
            val vld       = getB(res, outM, "telemetry_clock_valid", 1) != 0L
            val flit      = getB(res, outM, "telemetry_clock_flit", 64)
            // Strict Ready-Valid stability invariant!
            if prevHold then
              assert(vld)
              assert(flit == prevFlit)
            if vld && rdy then
              val kind  = ((flit >>> 62) & 0x3L).toInt
              val delta = ((flit >>> 46) & 0xffffL).toInt
              val pay   = flit & ((1L << 46) - 1L)
              flits += ((kind, delta, pay))
              prevHold = false
            else if vld && !rdy then
              prevHold = true
              prevFlit = flit
            else prevHold = false
            st = ns

          // Check sticky overflow register bit directly in state vector!
          val ovfIdx = ts.states.indexWhere(_.name.contains("overflow"))
          val ovfSet = ovfIdx >= 0 && (st(ovfIdx) & 1L) != 0L
          (flits.toVector, ovfSet)

        def decodeFlits(flits: Vector[(Int, Int, Long)]): (Map[Int, Int], Vector[(Int, Long)]) =
          val evCounts = mutable.HashMap.empty[Int, Int].withDefaultValue(0)
          val prints   = mutable.ArrayBuffer.empty[(Int, Long)]
          for (kind, _, pay) <- flits do
            if codec == ZeroSkipRleCodec then
              kind match
                case 1 =>
                  // Multi-chunk assert bank: upper 8 bits of 46-bit payload = chunkIdx, lower 38 bits = chunkMask!
                  val cIdx = ((pay >>> 38) & 0xffL).toInt
                  val mask = pay & ((1L << 38) - 1L)
                  for b <- 0 until 38 if ((mask >>> b) & 1L) != 0L do
                    val pos = cIdx * 38 + b
                    assert(pos < assertBankIds.size)
                    val eid = assertBankIds(pos)
                    evCounts(eid) = evCounts(eid) + 1
                case 2 =>
                  // Direct cover bank (4 signals <= 46)
                  for b <- coverBankIds.indices if ((pay >>> b) & 1L) != 0L do
                    val eid = coverBankIds(b)
                    evCounts(eid) = evCounts(eid) + 1
                case 3 =>
                  // Print bank: payloadW = 46, idW = 11, argSpace = 35
                  val pid  = ((pay >>> 35) & ((1L << 11) - 1L)).toInt
                  val args = pay & ((1L << 35) - 1L)
                  prints += ((pid, args))
                case _ => ()
            else
              kind match
                case 1 =>
                  // SparseChunk: chunkIdx = pay[15:8], chunkData = pay[7:0]
                  val cIdx = ((pay >>> 8) & 0xffL).toInt
                  val mask = (pay & 0xffL).toInt
                  for b <- 0 until 8 if ((mask >>> b) & 1) != 0 do
                    val pos = cIdx * 8 + b
                    assert(pos < allEventIds.size)
                    val eid = allEventIds(pos)
                    evCounts(eid) = evCounts(eid) + 1
                case 3 =>
                  val pid  = ((pay >>> 35) & ((1L << 11) - 1L)).toInt
                  val args = pay & ((1L << 35) - 1L)
                  prints += ((pid, args))
                case _ => ()
          (evCounts.toMap, prints.toVector)

        // Generate 160-cycle stimulus with burst spacing (so every multi-chunk burst drains before same bit re-fires!)
        val rng      = new Random(0x61c0dec0L)
        val stimBuf  = mutable.ArrayBuffer.empty[StimCycle]
        val expEvCnt = mutable.HashMap.empty[Int, Int].withDefaultValue(0)
        val expPr    = mutable.ArrayBuffer.empty[(Int, Long)]
        for burst <- 0 until 16 do
          // 1 active burst cycle firing multiple asserts across BOTH chunk 0 & chunk 1 + assume + cover + stop + prints!
          val af0   = rng.nextLong() & 0x3L // low bits (chunk 0)
          val afHi  = (rng.nextLong() & 0x7L) << 40 // high bits (chunk 1 in ZeroSkipRle, chunk 5 in SparseChunk!)
          val aFail = af0 | afHi | (1L << (burst % nAsserts))
          val asmF  = rng.nextInt(4)
          val cHit  = rng.nextInt(16)
          val stp   = (burst % 3 == 0)
          val p0    = (burst % 2 == 0)
          val p1    = true
          val s8    = rng.nextInt(256) - 128 // full signed -128..127!
          val u12   = rng.nextInt(4096)
          stimBuf += StimCycle(aFail, asmF, cHit, stp, p0, p1, s8, u12)
          for i <- 0 until 50 if ((aFail >>> i) & 1L) != 0L do expEvCnt(i) = expEvCnt(i) + 1
          for i <- 0 until 2 if ((asmF >>> i) & 1) != 0 do expEvCnt(50 + i) = expEvCnt(50 + i) + 1
          for i <- 0 until 4 if ((cHit >>> i) & 1) != 0 do expEvCnt(52 + i) = expEvCnt(52 + i) + 1
          if stp then expEvCnt(56) = expEvCnt(56) + 1
          if p0 then expPr += ((0, 0L))
          if p1 then
            // arg0 = s8 (LSBs [7:0]), arg1 = u12 ([19:8])
            val packedArgs = (s8 & 0xffL) | ((u12 & 0xfffL) << 8)
            expPr += ((1, packedArgs))
          // 12 idle spacing cycles (enough to drain up to 10 multi-chunk flits even under moderate stalls!)
          for _ <- 0 until 12 do stimBuf += StimCycle(0L, 0, 0, false, false, false, 0, 0)

        val stimVec = stimBuf.toVector

        // 1) Always-ready exact bit-for-bit verification!
        val (flits0, ovf0) = runSim(stimVec, _ => true)
        assert(!ovf0)
        val (ev0, pr0)     = decodeFlits(flits0)
        assert(ev0 == expEvCnt.toMap)
        assert(pr0 == expPr.toVector)

        // 2) 10 random hostile Ready-Valid stall schedules (verifying flit immutability & lossless drain when non-overflowing!)
        for s <- 0 until 10 do
          val srng        = new Random(0x6157a110L + s)
          val rdyMap      = Array.tabulate(stimVec.size)(_ => srng.nextInt(100) < 75)
          val (flS, ovfS) = runSim(stimVec, t => rdyMap(t))
          val (evS, prS)  = decodeFlits(flS)
          if !ovfS then
            assert(evS == expEvCnt.toMap)
            assert(prS == expPr.toVector)

        // 3) Deliberate backpressure overflow trigger: hold ready=0 and fire bit 0 three consecutive cycles -> ovf MUST latch!
        val ovfStim     = Vector.fill(5)(StimCycle(1L, 0, 0, false, false, false, 0, 0))
        val (_, ovfHit) = runSim(ovfStim, _ => false)
        assert(ovfHit)

    // ========================================================================
    // T2: 4-Level Diamond-DAG Multi-Clock Hierarchy + when/else/layerblock SignalExtractPass Fuzzer
    // ========================================================================
    test(
      "T2. 4-Level Diamond-DAG Multi-Clock SignalExtractPass (assert/assume/cover/stop/printf + when/else/layerblock) & Mixed-Ownership Preflight"
    ):
      val hierSrc =
        """module { firrtl.circuit "HierObsTop" {
          |  firrtl.layer @Verification bind {}
          |  firrtl.module @LeafObs(
          |    in %clk: !firrtl.clock,
          |    in %g: !firrtl.uint<1>,
          |    in %p: !firrtl.uint<1>,
          |    in %x: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    firrtl.when %g : !firrtl.uint<1> {
          |      firrtl.layerblock @Verification {
          |        "firrtl.assert"(%clk, %p, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "leaf_a", name = "leaf_a"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |      }
          |    } else {
          |      "firrtl.cover"(%clk, %p, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "leaf_c", name = "leaf_c"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |      "firrtl.printf"(%clk, %p, %x) <{formatString = "x=%d\n", name = "leaf_p"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>) -> ()
          |    }
          |  }
          |  firrtl.module @MidA(
          |    in %ca: !firrtl.clock, in %g: !firrtl.uint<1>, in %p: !firrtl.uint<1>, in %x: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %lc, %lg, %lp, %lx = firrtl.instance u_leaf @LeafObs(in clk: !firrtl.clock, in g: !firrtl.uint<1>, in p: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %lc, %ca : !firrtl.clock
          |    firrtl.matchingconnect %lg, %g : !firrtl.uint<1>
          |    firrtl.matchingconnect %lp, %p : !firrtl.uint<1>
          |    firrtl.matchingconnect %lx, %x : !firrtl.uint<8>
          |  }
          |  firrtl.module @MidB(
          |    in %cb: !firrtl.clock, in %g: !firrtl.uint<1>, in %p: !firrtl.uint<1>, in %x: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %lc, %lg, %lp, %lx = firrtl.instance u_leaf @LeafObs(in clk: !firrtl.clock, in g: !firrtl.uint<1>, in p: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %lc, %cb : !firrtl.clock
          |    firrtl.matchingconnect %lg, %g : !firrtl.uint<1>
          |    firrtl.matchingconnect %lp, %p : !firrtl.uint<1>
          |    firrtl.matchingconnect %lx, %x : !firrtl.uint<8>
          |  }
          |  firrtl.module @HierObsTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %gateB: !firrtl.uint<1>,
          |    in %gA: !firrtl.uint<1>, in %pA: !firrtl.uint<1>, in %xA: !firrtl.uint<8>,
          |    in %gB: !firrtl.uint<1>, in %pB: !firrtl.uint<1>, in %xB: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %ac, %ag, %ap, %ax = firrtl.instance u_midA @MidA(in ca: !firrtl.clock, in g: !firrtl.uint<1>, in p: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %ac, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %ag, %gA : !firrtl.uint<1>
          |    firrtl.matchingconnect %ap, %pA : !firrtl.uint<1>
          |    firrtl.matchingconnect %ax, %xA : !firrtl.uint<8>
          |    // Instantiate MidB inside a `when` block to stress ProbeWiringHelper unconditional ref.define!
          |    firrtl.when %gateB : !firrtl.uint<1> {
          |      %bc, %bg, %bp, %bx = firrtl.instance u_midB @MidB(in cb: !firrtl.clock, in g: !firrtl.uint<1>, in p: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |      firrtl.matchingconnect %bc, %clkB : !firrtl.clock
          |      firrtl.matchingconnect %bg, %gB : !firrtl.uint<1>
          |      firrtl.matchingconnect %bp, %pB : !firrtl.uint<1>
          |      firrtl.matchingconnect %bx, %xB : !firrtl.uint<8>
          |    }
          |  }
          |} }""".stripMargin

      val (tsHier, omHier) = withContext:
        val mod     = parseOrThrow(hierSrc)
        new SignalExtractPass().runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet).arrayAttrGet
        )
        val snap    = FameOm.readFromCircuit(circuit)
        (lowerToTs(mod, "HierObsTop"), snap)

      // Two clock domains (clkA & clkB), each getting 1 Assert + 1 Cover + 1 Print from shared LeafObs!
      assert(omHier.telemetrySlots.map(_.clockDomain).toSet == Set("clkA", "clkB"))
      assert(omHier.events.size == 4)
      assert(omHier.events.count(_.clockDomain == "clkA") == 2)
      assert(omHier.events.count(_.clockDomain == "clkB") == 2)
      assert(omHier.prints.size == 2)

      // Differential 64-cycle simulation verifying BOTH clkA & clkB telemetry outputs respect `LeafObs` `when`/`else`!
      val hSim  = new BitSimEvaluator(tsHier)
      val hInM  = tsHier.inputs.zipWithIndex.toMap
      val hOutM = tsHier.outputs.map(_._1).zipWithIndex.toMap
      val hIn   = new Array[Long](tsHier.inputs.size)
      var hSt   = new Array[Long](tsHier.states.size)
      for _ <- 0 until 2 do
        java.util.Arrays.fill(hIn, 0L); setB(hIn, hInM, "fame_monitor_init_reset", 1, 1); hSt = hSim.step64(hIn, hSt)._1

      val rng = new Random(0x62d1a000L)
      for cyc <- 0 until 32 do
        // Active cycle followed by 2 idle drain cycles so Cover + Print on the same cycle both drain cleanly
        val active    = (cyc % 3 == 0)
        val gA        = if active then rng.nextBoolean() else false
        val pA        = if active then rng.nextBoolean() else false
        val xA        = rng.nextInt(256)
        val gB        = if active then rng.nextBoolean() else false
        val pB        = if active then rng.nextBoolean() else false
        val xB        = rng.nextInt(256)
        // Drive `gateB = 1` on active cycles so MidB's inputs are connected (unconditional ref.define keeps probe live)
        java.util.Arrays.fill(hIn, 0L)
        setB(hIn, hInM, "telemetry_clkA_ready", 1, 1)
        setB(hIn, hInM, "telemetry_clkB_ready", 1, 1)
        setB(hIn, hInM, "gateB", 1, 1)
        setB(hIn, hInM, "gA", 1, if gA then 1 else 0)
        setB(hIn, hInM, "pA", 1, if pA then 1 else 0)
        setB(hIn, hInM, "xA", 8, xA)
        setB(hIn, hInM, "gB", 1, if gB then 1 else 0)
        setB(hIn, hInM, "pB", 1, if pB then 1 else 0)
        setB(hIn, hInM, "xB", 8, xB)
        val (ns, res) = hSim.step64(hIn, hSt)
        hSt = ns
        if active then
          // On active cycle: if `gA && !pA` -> Assert fires immediately (kind=1); else if `!gA && pA` -> Cover fires immediately (kind=2, higher priority than Print)!
          val vA = getB(res, hOutM, "telemetry_clkA_valid", 1) != 0L
          val fA = getB(res, hOutM, "telemetry_clkA_flit", 64)
          val kA = ((fA >>> 62) & 3L).toInt
          if gA && !pA then assert(vA && kA == 1)
          else if !gA && pA then assert(vA && kA == 2)
          else assert(!vA)

          val vB = getB(res, hOutM, "telemetry_clkB_valid", 1) != 0L
          val fB = getB(res, hOutM, "telemetry_clkB_flit", 64)
          val kB = ((fB >>> 62) & 3L).toInt
          if gB && !pB then assert(vB && kB == 1)
          else if !gB && pB then assert(vB && kB == 2)
          else assert(!vB)

      // Mixed-ownership DUT + outside-DUT module containing `firrtl.cover` MUST fail with ZERO IR mutation!
      val mixedCovSrc =
        """module { firrtl.circuit "MixedCovTop" {
          |  firrtl.module @SharedCov(in %clock: !firrtl.clock, in %p: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    "firrtl.cover"(%clock, %p, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "c", name = "c"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |  }
          |  firrtl.module @DutMod(in %clock: !firrtl.clock, in %p: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c, %pp = firrtl.instance u @SharedCov(in clock: !firrtl.clock, in p: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %pp, %p : !firrtl.uint<1>
          |  }
          |  firrtl.module @MixedCovTop(in %clock: !firrtl.clock, in %p: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %dc, %dp = firrtl.instance dut @DutMod(in clock: !firrtl.clock, in p: !firrtl.uint<1>)
          |    firrtl.matchingconnect %dc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %dp, %p : !firrtl.uint<1>
          |    %oc, %op = firrtl.instance outside @SharedCov(in clock: !firrtl.clock, in p: !firrtl.uint<1>)
          |    firrtl.matchingconnect %oc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %op, %p : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(mixedCovSrc)
        val sb1   = new StringBuilder; mod.getOperation.print(s => sb1.append(s)); val pre = sb1.toString
        val threw =
          try { new SignalExtractPass(dutModuleName = Some("DutMod")).runStandalone(mod.getOperation); false }
          catch case _: Throwable => true
        assert(threw)
        val sb2   = new StringBuilder; mod.getOperation.print(s => sb2.append(s))
        assert(sb2.toString == pre)

    // ========================================================================
    // T3: Pre-Placed Syntheke Slot with AsyncReset + FAME-1 Backpressure Stall Invariance Fuzzer
    // ========================================================================
    test(
      "T3. Pre-Placed Syntheke Slot (AsyncReset) + Fame1TransformPass Telemetry Backpressure Stall Invariance Fuzzer"
    ):
      val synthSlotSrc =
        """module { firrtl.circuit "SynthSlotTop" {
          |  firrtl.module @MyDut(in %clock: !firrtl.clock, in %a: !firrtl.uint<4>, out %y: !firrtl.uint<4>) attributes {convention = #firrtl<convention scalarized>} {
          |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<4>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %c5 = firrtl.constant 5 : !firrtl.uint<4>
          |    %nx = firrtl.xor %r, %a : (!firrtl.uint<4>, !firrtl.uint<4>) -> !firrtl.uint<4>
          |    firrtl.matchingconnect %r, %nx : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %r : !firrtl.uint<4>
          |    %lt = firrtl.lt %r, %c5 : (!firrtl.uint<4>, !firrtl.uint<4>) -> !firrtl.uint<1>
          |    "firrtl.assert"(%clock, %lt, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "r_lt_5", name = "r_lt_5"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |  }
          |  firrtl.module @PrePlacedSlot(
          |    in %clock: !firrtl.clock,
          |    in %reset: !firrtl.asyncreset,
          |    out %telemetry: !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>
          |  ) attributes {convention = #firrtl<convention scalarized>, fame.clock_domain = "clock", fame.flit_width = 64 : i32, fame.telemetry_slot = "telemetry_clock"} {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
          |    %z64 = firrtl.constant 0 : !firrtl.uint<64>
          |    %tv = firrtl.subfield %telemetry[valid] : !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>
          |    %tf = firrtl.subfield %telemetry[flit] : !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>
          |    firrtl.matchingconnect %tv, %c0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %tf, %z64 : !firrtl.uint<64>
          |  }
          |  firrtl.module @SynthSlotTop(
          |    in %clock: !firrtl.clock,
          |    in %a: !firrtl.uint<4>,
          |    out %y: !firrtl.uint<4>,
          |    out %telemetry: !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
          |    %ar0 = firrtl.asAsyncReset %c0 : (!firrtl.uint<1>) -> !firrtl.asyncreset
          |    %dc, %da, %dy = firrtl.instance dut @MyDut(in clock: !firrtl.clock, in a: !firrtl.uint<4>, out y: !firrtl.uint<4>)
          |    firrtl.matchingconnect %dc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %da, %a : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %dy : !firrtl.uint<4>
          |    %sc, %sr, %st = firrtl.instance u_slot @PrePlacedSlot(in clock: !firrtl.clock, in reset: !firrtl.asyncreset, out telemetry: !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>)
          |    firrtl.matchingconnect %sc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %sr, %ar0 : !firrtl.asyncreset
          |    firrtl.connect %telemetry, %st : !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>, !firrtl.bundle<valid: uint<1>, ready flip: uint<1>, flit: uint<64>, token flip: uint<1>>
          |  }
          |} }""".stripMargin

      val tsF1 = withContext:
        val mod     = parseOrThrow(synthSlotSrc)
        new SignalExtractPass(dutModuleName = Some("MyDut")).runStandalone(mod.getOperation)
        new TelemetryEncoderPass().runStandalone(mod.getOperation)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        lowerToTs(mod, "SynthSlotTop")

      val sim  = new BitSimEvaluator(tsF1)
      val inM  = tsF1.inputs.zipWithIndex.toMap
      val outM = tsF1.outputs.map(_._1).zipWithIndex.toMap
      val nCyc = 16
      val aSeq = Vector.tabulate(nCyc)(k => (k * 3 + 1) & 0xf)

      def runF1Tel(stallRng: Option[Random]): (Vector[Long], Vector[Long]) =
        var st    = new Array[Long](tsF1.states.size)
        val inArr = new Array[Long](tsF1.inputs.size)
        for _ <- 0 until 2 do
          java.util.Arrays.fill(inArr, 0L); setB(inArr, inM, "hostReset", 1, 1); st = sim.step64(inArr, st)._1

        var cClk = 0; var cA = 0
        val yOut = mutable.ArrayBuffer.empty[Long]
        val tOut = mutable.ArrayBuffer.empty[Long]
        val stk  = mutable.HashMap.empty[String, Boolean].withDefaultValue(false)
        def gate(ch: String, has: Boolean): Boolean =
          if !has then { stk(ch) = false; false }
          else
            stallRng match
              case None      => true
              case Some(rng) => { if !stk(ch) && rng.nextInt(100) < 55 then stk(ch) = true; stk(ch) }

        var host = 0
        while (yOut.size < nCyc || tOut.size < nCyc) && host < 2500 do
          java.util.Arrays.fill(inArr, 0L)
          val vClk = gate("clk", cClk < nCyc); setB(inArr, inM, "clockChannel_sink_valid", 1, if vClk then 1 else 0)
          val vA   = gate("a", cA < nCyc); setB(inArr, inM, "a_sink_valid", 1, if vA then 1 else 0)
          if cA < nCyc then setB(inArr, inM, "a_sink_bits", 4, aSeq(cA))
          val rY   = stallRng.forall(_.nextInt(100) < 60)
          val rT   = stallRng.forall(_.nextInt(100) < 60)
          setB(inArr, inM, "y_source_ready", 1, if rY then 1 else 0)
          setB(inArr, inM, "telemetry_source_ready", 1, if rT then 1 else 0)
          // Note: keep inner telemetry Ready = 1 so every FAME-1 target cycle commits cleanly!
          setB(inArr, inM, "telemetry_source_bits_ready", 1, 1)

          val (ns, res) = sim.step64(inArr, st)
          st = ns
          if vClk && getB(res, outM, "clockChannel_sink_ready", 1) != 0L then { cClk += 1; stk("clk") = false }
          if vA && getB(res, outM, "a_sink_ready", 1) != 0L then { cA += 1; stk("a") = false }
          if rY && getB(res, outM, "y_source_valid", 1) != 0L then yOut += getB(res, outM, "y_source_bits", 4)
          if rT && getB(res, outM, "telemetry_source_valid", 1) != 0L then
            val tv = getB(res, outM, "telemetry_source_bits_valid", 1)
            val tf = getB(res, outM, "telemetry_source_bits_flit", 64)
            tOut += (if tv != 0L then tf else -1L)
          host += 1
        assert(yOut.size == nCyc && tOut.size == nCyc)
        (yOut.toVector, tOut.toVector)

      val base = runF1Tel(None)
      assert(base._2.exists(_ != -1L)) // At least one real assertion failure flit fired!
      for s <- 0 until 10 do
        val stalled = runF1Tel(Some(new Random(0x63f10000L + s)))
        assert(stalled == base)

    // ========================================================================
    // T4: FameProtocols Negotiation & FameOm MLIR/omlib Roundtrip Fuzzer
    // ========================================================================
    test(
      "T4. FameProtocols Negotiation Checks & FameOm MLIR/omlib Evaluation Roundtrip Fuzzer"
    ):
      val errs = mutable.ArrayBuffer.empty[String]
      val chk: Protocol.Check = (cond, msg) =>
        cond match
          case false | Some(false) => errs += msg
          case _                   => ()

      val _ = wrapper("ProtTest") {
        val clkA = FameClockDomain.Properties(1, 1, 1).declare
        val clkB = FameClockDomain.Properties(1, 2, 2).declare
        val ddrP = FameTokenFlitProtocol("DDR4")

        // Valid negotiation
        val eOk = ddrP.negotiate(
          FameTokenFlitEndpoint("DDR4", clkA, 64, 4, true),
          FameTokenFlitEndpoint("DDR4", clkA, 64, 2, true),
          chk
        )
        assert(errs.isEmpty && eOk.tokenCredits == 2 && ddrP.portType(eOk).fields.size == 8)

        // Mismatch checks: clock mismatch, width mismatch, direction mismatch
        ddrP.negotiate(
          FameTokenFlitEndpoint("DDR4", clkA, 64, 4, true),
          FameTokenFlitEndpoint("DDR4", clkB, 128, 4, false),
          chk
        )
        assert(errs.size == 3)
        errs.clear()

        // Telemetry protocol width >= 32 check
        FameTelemetryProtocol.negotiate(FameTelemetryEndpoint(clkA, 16), FameTelemetryEndpoint(clkA, 16), chk)
        assert(errs.nonEmpty)
        errs.clear()

        // Snapshot protocol negotiation
        val sEdge = FameSnapshotProtocol.negotiate(
          FameSnapshotEndpoint(64, true, true),
          FameSnapshotEndpoint(64, true, false),
          chk
        )
        assert(
          errs.isEmpty && sEdge.hasIcap && !sEdge.hasMemDrain && FameSnapshotProtocol.portType(sEdge).fields.size == 6
        )
        EmptyTuple
      }

      // FameOm full MLIR circuit -> omlib evaluation roundtrip across randomized rich snapshot metadata!
      val rng        = new Random(0x640a0001L)
      val richOm     = FameOmSnapshot(
        topName = "OmTop",
        dutName = "OmDut",
        coercedResets = Vector(FameCoercedResetRecord("OmDut", "arst", "AsyncReset")),
        clockDomains = Vector(FameClockDomainRecord("clkA", 2, 1, 3), FameClockDomainRecord("clkB", 1, 1, 1)),
        bridges = Vector(FameBridgeRecord("ddr", "DDR4", "Bidirectional", "clkA", 64, 4, false, """{"k":1}""")),
        ltlMonitors = Vector(FameLtlMonitorRecord(0, "OmDut", "OmTop.dut", "p0", "clkA", "a |-> b", "Assert")),
        events = Vector.tabulate(5)(i =>
          FameEventRecord(
            i,
            if i == 4 then "Cover" else "Assert",
            "OmDut",
            s"OmTop.dut.u$i",
            s"ev_$i",
            s"msg_$i",
            "clkA"
          )
        ),
        prints = Vector(FamePrintRecord(0, "OmDut", "OmTop.dut", "pr0", "val=%d\n", "[8,12]", "clkA")),
        telemetrySlots = Vector(FameTelemetrySlotRecord("telemetry_clkA", "clkA", 64, "FameCodec:ZeroSkipRle", 5, 1)),
        channels = Vector(FameChannelRecord("ddr_tx", "Source", "ReadyValid", "clkA", """["tx_flit"]""")),
        xdcs = Vector(FameXdcRecord("clkA", 3, "set_multicycle_path 3")),
        stateElements = Vector(FameStateElementRecord(0, "FF", "OmDut", "OmTop.dut", "r0", 16, "clkA", false)),
        memDrains = Vector(FameMemDrainRecord(0, "OmDut", "OmTop.dut", "ram", 32, 64, 64, 1, 1, "clkA"))
      )
      val minimalSrc =
        """module { firrtl.circuit "OmTop" {
          |  firrtl.module @OmTop(in %clock: !firrtl.clock) attributes {convention = #firrtl<convention scalarized>} {}
          |} }""".stripMargin
      withContext:
        val mod     = parseOrThrow(minimalSrc)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        FameOm.writeToCircuit(circuit, richOm)
        assert(FameOm.readFromCircuit(circuit) == richOm)
        val res     = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.Simulation,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            fame1Transform = false
          )
        )
        assert(res.om == richOm)
end FameRound6FuzzSpec
