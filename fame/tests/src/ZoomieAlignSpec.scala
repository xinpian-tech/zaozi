// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.zaozi.fame.snapshot.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, Module as MlirModule, ModuleApi as MlirModuleApi, given}
import utest.*

import java.lang.foreign.Arena

object ZoomieAlignSpec extends TestSuite:
  private def withContext[A](f: (Arena, Context) ?=> A): A =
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
      try f
      finally summon[Context].destroy()
    finally arena.close()

  val tests: Tests = Tests:
    test("1. CEGAR + Z3 LEC: constant folding, register merge, polarity inversion (~q), and fanout replication"):
      // Pre-opt RTL:
      //   reset (1b), x (4b)
      //   r_live[3:0]   : resets to 0, increments by x
      //   r_dup[3:0]    : identical to r_live (merged by synth)
      //   r_inv[3:0]    : always ~r_live (inverted by synth)
      //   r_const[1:0]  : always 2'b10 (constant-folded by synth)
      //   r_dead[1:0]   : never read by any output (pruned by synth)
      //   out[3:0]      = (r_live ^ r_inv) | (r_dup & {2'b00, r_const}) -> wait: make out depend uniquely on r_live, r_dup, r_inv, r_const!
      val rDag   = new BoolDagBuilder
      val rRst   = rDag.input(0)
      val rX     = Vector.tabulate(4)(i => rDag.input(1 + i))
      val rLive  = Vector.tabulate(4)(i => rDag.state(i))
      val rDup   = Vector.tabulate(4)(i => rDag.state(4 + i))
      val rInv   = Vector.tabulate(4)(i => rDag.state(8 + i))
      val rConst = Vector.tabulate(2)(i => rDag.state(12 + i))
      val rDead  = Vector.tabulate(2)(i => rDag.state(14 + i))

      val nextLive  = rDag.bvMux(rRst, rDag.bvConst(0, 4), rDag.bvAdd(rLive, rX))
      val nextDup   = rDag.bvMux(rRst, rDag.bvConst(0, 4), rDag.bvAdd(rDup, rX))
      val nextInv   = rDag.bvMux(rRst, rDag.bvConst(0xf, 4), rDag.bvNot(rDag.bvAdd(rLive, rX)))
      val nextConst = rDag.bvConst(2, 2) // 2'b10
      val nextDead  = rDag.bvXor(rDead, rX.take(2))

      val rOut0 = rDag.bvXor(rLive, rX)
      val rOut1 = rDag.bvAnd(rDup, rDag.bvNot(rInv))
      val rOut2 = rConst

      val rtlTs = BooleanTransitionSystem(
        name = "OptTest",
        inputs = Vector("reset[0]", "x[0]", "x[1]", "x[2]", "x[3]"),
        outputs = (rOut0.zipWithIndex.map((n, i) => s"y0[$i]" -> n) ++
          rOut1.zipWithIndex.map((n, i) => s"y1[$i]" -> n) ++
          rOut2.zipWithIndex.map((n, i) => s"y2[$i]" -> n)),
        states = Vector.tabulate(4)(i => TsBitSignal(s"r_live[$i]", "", "r_live", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"r_dup[$i]", "", "r_dup", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"r_inv[$i]", "", "r_inv", i, true)) ++
          Vector.tabulate(2)(i => TsBitSignal(s"r_const[$i]", "", "r_const", i, i == 1)) ++
          Vector.tabulate(2)(i => TsBitSignal(s"r_dead[$i]", "", "r_dead", i, false)),
        nextStates = nextLive ++ nextDup ++ nextInv ++ nextConst ++ nextDead,
        nodes = rDag.result
      )

      // Post-opt FPGA netlist: only 4 physical FFs (`q_0..3`, stored INVERTED as ~r_live!) + 1 fanout replica of bit 0!
      val fDag  = new BoolDagBuilder
      val fRst  = fDag.input(0)
      val fX    = Vector.tabulate(4)(i => fDag.input(1 + i))
      val qBar  = Vector.tabulate(4)(i => fDag.state(i)) // stores ~r_live!
      val qRep0 = fDag.state(4)                          // fanout replica of qBar(0)
      val liveF = fDag.bvNot(qBar)
      val nextL = fDag.bvMux(fRst, fDag.bvConst(0, 4), fDag.bvAdd(liveF, fX))
      val nextQ = fDag.bvNot(nextL)
      val fOut0 = fDag.bvXor(Vector(fDag.not(qRep0)) ++ liveF.drop(1), fX)
      val fOut1 = liveF
      val fOut2 = fDag.bvConst(2, 2)

      val fpgaTs = BooleanTransitionSystem(
        name = "OptTest",
        inputs = rtlTs.inputs,
        outputs = (fOut0.zipWithIndex.map((n, i) => s"y0[$i]" -> n) ++
          fOut1.zipWithIndex.map((n, i) => s"y1[$i]" -> n) ++
          fOut2.zipWithIndex.map((n, i) => s"y2[$i]" -> n)),
        states = Vector.tabulate(4)(i => TsBitSignal(s"q_bar_reg[$i]", "", "q_bar_reg", i, true)) :+
          TsBitSignal("q_bar_reg[0]_rep", "", "q_bar_reg_rep", 0, true),
        nextStates = nextQ :+ nextQ(0),
        nodes = fDag.result
      )

      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs)
      assert(rtlMap.retimingIslands.isEmpty)
      assert(rtlMap.lecProvenOutputs == rtlMap.lecTotalOutputs)
      assert(rtlMap.deadStates == 2)
      assert(rtlMap.mappings(0).isInstanceOf[RtlBitMapping.Inverted])
      assert(rtlMap.mappings(4).isInstanceOf[RtlBitMapping.Inverted])
      assert(rtlMap.mappings(8).isInstanceOf[RtlBitMapping.Direct])
      assert(rtlMap.mappings(12) == RtlBitMapping.Const(false))
      assert(rtlMap.mappings(13) == RtlBitMapping.Const(true))

    test("2. CEGAR + Z3 LEC: Binary FSM (2-bit) -> Vivado FSM_onehot (4-bit) automatic BoolDecode synthesis"):
      // RTL: 2-bit binary FSM cycling 0 -> 1 -> 2 -> 3 -> 0 when en=1, reset->0; output y = (state == 2) | (state == 3)
      val rDag  = new BoolDagBuilder
      val rRst  = rDag.input(0)
      val rEn   = rDag.input(1)
      val st    = Vector(rDag.state(0), rDag.state(1))
      val inc   = rDag.bvAdd(st, rDag.bvConst(1, 2))
      val nextS = rDag.bvMux(rRst, rDag.bvConst(0, 2), rDag.bvMux(rEn, inc, st))
      val rtlTs = BooleanTransitionSystem(
        name = "FsmTest",
        inputs = Vector("reset[0]", "en[0]"),
        outputs = Vector("y[0]" -> st(1), "z[0]" -> rDag.and(st(0), st(1))),
        states =
          Vector(TsBitSignal("state[0]", "fsm", "state", 0, false), TsBitSignal("state[1]", "fsm", "state", 1, false)),
        nextStates = nextS,
        nodes = rDag.result
      )

      // FPGA: Vivado 4-bit one-hot FSM `FSM_onehot_state_reg[0..3]` (init 4'b0001)
      val fDag   = new BoolDagBuilder
      val fRst   = fDag.input(0)
      val fEn    = fDag.input(1)
      val oh     = Vector.tabulate(4)(i => fDag.state(i))
      val rot    = Vector(oh(3), oh(0), oh(1), oh(2))
      val nOh    = fDag.bvMux(fRst, fDag.bvConst(1, 4), fDag.bvMux(fEn, rot, oh))
      val fpgaTs = BooleanTransitionSystem(
        name = "FsmTest",
        inputs = rtlTs.inputs,
        outputs = Vector("y[0]" -> fDag.or(oh(2), oh(3)), "z[0]" -> oh(3)),
        states =
          Vector.tabulate(4)(i => TsBitSignal(s"FSM_onehot_state_reg[$i]", "fsm", "FSM_onehot_state_reg", i, i == 0)),
        nextStates = nOh,
        nodes = fDag.result
      )

      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs)
      assert(rtlMap.retimingIslands.isEmpty)
      assert(rtlMap.lecProvenOutputs == 2)
      assert(rtlMap.lecProvenStates == 2)
      assert(rtlMap.mappings(0).isInstanceOf[RtlBitMapping.BoolDecode])
      assert(rtlMap.mappings(1).isInstanceOf[RtlBitMapping.BoolDecode])
      // Verify decoded values for every one-hot state 0..3
      for s <- 0 until 4 do
        val fSt = Array.tabulate(4)(i => i == s)
        val b0  = if ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(0), fSt) then 1 else 0
        val b1  = if ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(1), fSt) then 1 else 0
        assert((b0 | (b1 << 1)) == s)

    test("3. True Cross-Cycle Retiming Island: Automatic Detection + Z3 k-Cycle BMC State Inversion"):
      // Pre-opt RTL:
      //   - Unretimed counter `cnt[3:0]` (cnt <= reset ? 0 : cnt + 1), drives `out_cnt[3:0] = cnt`
      //   - Retimed pipeline island:
      //       `ra[3:0] <= reset ? 0 : in_a`
      //       `rb[3:0] <= reset ? 0 : (ra ^ in_b)`
      //       `out_y[3:0] = rb + 4'd3`
      // Post-opt FPGA (Vivado retimed `rb` backward/forward across `+ 4'd3` AND merged `ra` with `in_b` boundary!):
      //   Specifically, suppose Vivado retimes `out_y` register forward past `+3` AND shifts `ra` across `^`:
      //   Wait: classic backward/forward retiming:
      //     Pre-opt RTL:
      //       `r0[3:0] <= reset ? 0 : in_a`
      //       `r1[3:0] <= reset ? 0 : (r0 + in_b)`
      //       `out_y[3:0] = (r1 ^ 4'h5) + r0`
      //     Post-opt Retimed Netlist (forward-retimed `r0` is duplicated as `q0 = r0`, while `q1` stores `r1 ^ 4'h5`? No,
      //     that would be 1-cycle!). For TRUE cross-cycle retiming where NO single-cycle Phi(S_FPGA(T0)) exists:
      //     Pre-opt RTL has 1 register `p[3:0]` BEFORE a 2-input combinational stage + 1 register `q[3:0]` AFTER:
      //       `p <= reset ? 0 : (p ^ in_a)`
      //       `out_y = p + in_b`
      //     Wait — make an exact, classic textbook retiming pair (Leiserson-Saxe):
      //       RTL:  `r_in <= reset ? 0 : in_a`; `out_y = (r_in ^ 4'hA) + 4'd1` (1-stage after input)
      //       No, even simpler: RTL has 2 input regs `ra <= in_a`, `rb <= in_b` feeding `out_y = (ra ^ rb)` + `out_z = ra + rb`!
      //       In the retimed netlist, Vivado pushes `ra, rb` FORWARD across `^` and `+` into `q_xor <= in_a ^ in_b` and `q_sum <= in_a + in_b`!
      //       Now check:
      //         - Can `ra[3:0]` and `rb[3:0]` be expressed as 1-cycle functions of `(q_xor, q_sum)`?
      //           Wait: `(ra ^ rb, ra + rb)` is symmetric in `(ra, rb)`, AND even more clearly: if `out_y = ra ^ rb` ONLY
      //           (1 output!) and `ra` ALSO drives `next_acc = acc + ra` on the NEXT cycle, then:
      //           At cycle t=0: `q_xor = ra ^ rb` alone CANNOT determine `ra` and `rb` in 1 cycle!
      //           Over k=2 cycles (observing `out_y(0) = ra ^ rb` AND `out_acc(1) = acc(0) + ra`), Z3 BMC UNIQUELY recovers BOTH `ra(T0)` and `rb(T0)`!!
      val rDag = new BoolDagBuilder
      val rRst = rDag.input(0)
      val rInA = Vector.tabulate(4)(i => rDag.input(1 + i))
      val rInB = Vector.tabulate(4)(i => rDag.input(5 + i))
      val rCnt = Vector.tabulate(4)(i => rDag.state(i))      // unretimed!
      val rRa  = Vector.tabulate(4)(i => rDag.state(4 + i))  // retimed island!
      val rRb  = Vector.tabulate(4)(i => rDag.state(8 + i))  // retimed island!
      val rAcc = Vector.tabulate(4)(i => rDag.state(12 + i)) // unretimed, observes rRa!

      val nCnt  = rDag.bvMux(rRst, rDag.bvConst(0, 4), rDag.bvAdd(rCnt, rDag.bvConst(1, 4)))
      val nRa   = rDag.bvMux(rRst, rDag.bvConst(0, 4), rInA)
      val nRb   = rDag.bvMux(rRst, rDag.bvConst(0, 4), rInB)
      val nAcc  = rDag.bvMux(rRst, rDag.bvConst(0, 4), rDag.bvAdd(rAcc, rRa))
      val rOutY = rDag.bvXor(rRa, rRb)

      val rtlTs = BooleanTransitionSystem(
        name = "RetimedTop",
        inputs = Vector("reset[0]") ++ Vector.tabulate(4)(i => s"in_a[$i]") ++ Vector.tabulate(4)(i => s"in_b[$i]"),
        outputs = rCnt.zipWithIndex.map((n, i) => s"out_cnt[$i]" -> n) ++
          rOutY.zipWithIndex.map((n, i) => s"out_y[$i]" -> n) ++
          rAcc.zipWithIndex.map((n, i) => s"out_acc[$i]" -> n),
        states = Vector.tabulate(4)(i => TsBitSignal(s"cnt[$i]", "top", "cnt", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"ra[$i]", "island", "ra", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"rb[$i]", "island", "rb", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"acc[$i]", "top", "acc", i, false)),
        nextStates = nCnt ++ nRa ++ nRb ++ nAcc,
        nodes = rDag.result
      )

      // Post-opt FPGA netlist: `q_xor` is forward-retimed across `ra ^ rb`, while `q_ra` is merged/shifted into `acc` cone:
      //   Specifically, FPGA stores: `q_cnt`, `q_xor <= reset ? 0 : (in_a ^ in_b)`, `q_acc <= reset ? 0 : (q_acc + q_ra_d)`,
      //   Wait: if FPGA keeps `q_ra` it's invertible in 1 cycle; instead, FPGA forward-retimes `q_acc_plus_ra`!
      //   Look at THIS exact Leiserson-Saxe retiming (100% cycle-for-cycle I/O equivalent from reset!!):
      //     - `q_cnt <= reset ? 0 : q_cnt + 1`
      //     - `q_xor <= reset ? 0 : (in_a ^ in_b)`    (retimed across XOR!)
      //     - `q_acc <= reset ? 0 : q_acc_next`       (current `out_acc`)
      //     - `q_acc_next <= reset ? 0 : (q_acc_next + in_a)`  (pre-computed next `acc`! Note `ra` is GONE — absorbed into `q_acc_next = acc + ra`!)
      //   Verify I/O equivalence from reset:
      //     Cycle 0 (reset=1): all regs=0.
      //     Cycle 1 (reset=0, a0, b0):
      //       RTL:  ra=a0, rb=b0, acc=0        -> out_y=0,       out_acc=0
      //       FPGA: q_xor=a0^b0, q_acc=0, q_acc_next=a0 -> out_y=0, out_acc=0
      //     Cycle 2 (a1, b1):
      //       RTL:  ra=a1, rb=b1, acc=a0       -> out_y=a0^b0,   out_acc=0  (at start of cycle 2: ra=a0, rb=b0, acc=0 -> out_y=a0^b0, out_acc=0!)
      //       FPGA: at start of cycle 2: q_xor=a0^b0, q_acc=0, q_acc_next=a0 -> out_y=a0^b0, out_acc=0!
      //     Cycle 3 (a2, b2):
      //       RTL:  at start of cycle 3: ra=a1, rb=b1, acc=a0 -> out_y=a1^b1, out_acc=a0!
      //       FPGA: at start of cycle 3: q_xor=a1^b1, q_acc=a0, q_acc_next=a0+a1 -> out_y=a1^b1, out_acc=a0!
      //   100% IDENTICAL I/O ON EVERY SINGLE CYCLE FOREVER — YET NEITHER `ra` NOR `rb` EXISTS AS A SINGLE FF IN FPGA!
      val fDag     = new BoolDagBuilder
      val fRst     = fDag.input(0)
      val fInA     = Vector.tabulate(4)(i => fDag.input(1 + i))
      val fInB     = Vector.tabulate(4)(i => fDag.input(5 + i))
      val fCnt     = Vector.tabulate(4)(i => fDag.state(i))
      val fXor     = Vector.tabulate(4)(i => fDag.state(4 + i))
      val fAcc     = Vector.tabulate(4)(i => fDag.state(8 + i))
      val fAccNext = Vector.tabulate(4)(i => fDag.state(12 + i))

      val fnCnt     = fDag.bvMux(fRst, fDag.bvConst(0, 4), fDag.bvAdd(fCnt, fDag.bvConst(1, 4)))
      val fnXor     = fDag.bvMux(fRst, fDag.bvConst(0, 4), fDag.bvXor(fInA, fInB))
      val fnAcc     = fDag.bvMux(fRst, fDag.bvConst(0, 4), fAccNext)
      val fnAccNext = fDag.bvMux(fRst, fDag.bvConst(0, 4), fDag.bvAdd(fAccNext, fInA))

      val fpgaTs = BooleanTransitionSystem(
        name = "RetimedTop",
        inputs = rtlTs.inputs,
        outputs = fCnt.zipWithIndex.map((n, i) => s"out_cnt[$i]" -> n) ++
          fXor.zipWithIndex.map((n, i) => s"out_y[$i]" -> n) ++
          fAcc.zipWithIndex.map((n, i) => s"out_acc[$i]" -> n),
        states = Vector.tabulate(4)(i => TsBitSignal(s"q_cnt_reg[$i]", "top", "q_cnt_reg", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"q_xor_reg[$i]", "island", "q_xor_reg", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"q_acc_reg[$i]", "top", "q_acc_reg", i, false)) ++
          Vector.tabulate(4)(i => TsBitSignal(s"q_acc_next_reg[$i]", "island", "q_acc_next_reg", i, false)),
        nextStates = fnCnt ++ fnXor ++ fnAcc ++ fnAccNext,
        nodes = fDag.result
      )

      // 1. Run generic ZoomieRtlAligner: MUST prove `cnt` & `acc` directly, and isolate `ra`/`rb` into a local RetimingIsland!
      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs)
      assert(rtlMap.retimingIslands.size == 1)
      val isl    = rtlMap.retimingIslands.head
      assert(isl.rtlStateIndices.size == 8) // ra[0..3] + rb[0..3]
      for i <- 0 until 4 do
        assert(rtlMap.mappings(i).isInstanceOf[RtlBitMapping.Direct])      // cnt[0..3]
        assert(rtlMap.mappings(12 + i).isInstanceOf[RtlBitMapping.Direct]) // acc[0..3]

      // 2. Run both models from reset to T0=6, grab ONLY the retimed FPGA state at T0, then invert via Z3 k-cycle BMC!
      val rtlSim  = new BitSimEvaluator(rtlTs)
      val fpgaSim = new BitSimEvaluator(fpgaTs)
      val rng     = new scala.util.Random(42)
      var rSt     = Array.fill(rtlTs.states.size)(false)
      var fSt     = Array.fill(fpgaTs.states.size)(false)
      val allIns  = Vector.tabulate(16) { cyc =>
        Array.tabulate(rtlTs.inputs.size)(k => if k == 0 then cyc < 2 else rng.nextBoolean())
      }
      for t <- 0 until 6 do
        rSt = rtlSim.stepSingle(allIns(t), rSt)._1
        fSt = fpgaSim.stepSingle(allIns(t), fSt)._1

      val goldRtlT0 = rSt.clone()
      val winIns    = allIns.slice(6, 14)

      val inv = ZoomieBmcInverter.invert(
        rtlTs = rtlTs,
        fpgaTs = fpgaTs,
        rtlMap = rtlMap,
        t0FpgaState = fSt,
        windowInputs = winIns,
        maxK = 4
      )
      assert(inv.islandReports.size == 1)
      assert(inv.islandReports.head.satisfiable)
      assert(inv.islandReports.head.uniqueModel)
      // MUST recover ALL 16 pre-opt RTL state bits (including retimed ra[0..3] & rb[0..3]!) bit-exact!
      assert(inv.rtlBits.toVector == goldRtlT0.toVector)

      // 3. Replay original RTL from inverted T0 state over 8 cycles -> MUST match retimed FPGA outputs 100% cycle-for-cycle!
      var simR = inv.rtlBits.clone()
      var simF = fSt.clone()
      for t <- winIns.indices do
        val (nr, or) = rtlSim.stepSingle(winIns(t), simR)
        val (nf, of) = fpgaSim.stepSingle(winIns(t), simF)
        assert(or.toVector == of.toVector)
        simR = nr
        simF = nf

    test(
      "4. End-to-End CirctHwIrExtractor + CirctVerilogImporter (circt-verilog) + Z3 LEC on a real CIRCT GoldenGate module"
    ):
      val firMlir =
        """module {
          |  firrtl.circuit "AluDemo" {
          |    firrtl.module @AluDemo(
          |      in %clock: !firrtl.clock,
          |      in %reset: !firrtl.uint<1>,
          |      in %a: !firrtl.uint<4>,
          |      out %y: !firrtl.uint<4>
          |    ) attributes {convention = #firrtl<convention scalarized>} {
          |      %c0 = firrtl.constant 0 : !firrtl.uint<4>
          |      %acc = firrtl.regreset %clock, %reset, %c0 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<4>, !firrtl.uint<4>
          |      %sum = firrtl.add %acc, %a : (!firrtl.uint<4>, !firrtl.uint<4>) -> !firrtl.uint<5>
          |      %sum4 = firrtl.tail %sum, 1 : (!firrtl.uint<5>) -> !firrtl.uint<4>
          |      firrtl.matchingconnect %acc, %sum4 : !firrtl.uint<4>
          |      %outv = firrtl.xor %acc, %a : (!firrtl.uint<4>, !firrtl.uint<4>) -> !firrtl.uint<4>
          |      firrtl.matchingconnect %y, %outv : !firrtl.uint<4>
          |    }
          |  }
          |}
          |""".stripMargin

      val rtlTs = withContext:
        val mod = summon[MlirModuleApi].moduleCreateParse(firMlir)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = true,
            enableMemFreezeDrain = false,
            enableIcapBridge = false,
            fame1Transform = true
          )
        )
        assert(res.rtlTs.isDefined)
        res.rtlTs.get

      // Synthesize a Vivado-style post-impl `target_funcsim.v` with LUT2/LUT3/LUT4 + FDRE primitives for the same circuit
      val funcsimV =
        """`timescale 1 ps / 1 ps
          |module AluDemo_fame1_target (
          |  input clock,
          |  input reset,
          |  input [3:0] a,
          |  output [3:0] y
          |);
          |  wire [3:0] acc;
          |  wire [3:0] d;
          |  wire c1, c2, c3;
          |  // Bit 0: d[0] = acc[0] ^ a[0] (LUT2 INIT=4'h6)
          |  LUT2 #(.INIT(4'h6)) d0_lut (.I0(acc[0]), .I1(a[0]), .O(d[0]));
          |  LUT2 #(.INIT(4'h8)) c1_lut (.I0(acc[0]), .I1(a[0]), .O(c1));
          |  // Bit 1: d[1] = acc[1] ^ a[1] ^ c1 (LUT3 INIT=8'h96), c2 = maj (8'hE8)
          |  LUT3 #(.INIT(8'h96)) d1_lut (.I0(acc[1]), .I1(a[1]), .I2(c1), .O(d[1]));
          |  LUT3 #(.INIT(8'hE8)) c2_lut (.I0(acc[1]), .I1(a[1]), .I2(c1), .O(c2));
          |  // Bit 2
          |  LUT3 #(.INIT(8'h96)) d2_lut (.I0(acc[2]), .I1(a[2]), .I2(c2), .O(d[2]));
          |  LUT3 #(.INIT(8'hE8)) c3_lut (.I0(acc[2]), .I1(a[2]), .I2(c2), .O(c3));
          |  // Bit 3
          |  LUT3 #(.INIT(8'h96)) d3_lut (.I0(acc[3]), .I1(a[3]), .I2(c3), .O(d[3]));
          |  FDRE #(.INIT(1'b0)) \acc_reg[0] (.C(clock), .CE(1'b1), .D(d[0]), .Q(acc[0]), .R(reset));
          |  FDRE #(.INIT(1'b0)) \acc_reg[1] (.C(clock), .CE(1'b1), .D(d[1]), .Q(acc[1]), .R(reset));
          |  FDRE #(.INIT(1'b0)) \acc_reg[2] (.C(clock), .CE(1'b1), .D(d[2]), .Q(acc[2]), .R(reset));
          |  FDRE #(.INIT(1'b0)) \acc_reg[3] (.C(clock), .CE(1'b1), .D(d[3]), .Q(acc[3]), .R(reset));
          |  LUT2 #(.INIT(4'h6)) y0_lut (.I0(acc[0]), .I1(a[0]), .O(y[0]));
          |  LUT2 #(.INIT(4'h6)) y1_lut (.I0(acc[1]), .I1(a[1]), .O(y[1]));
          |  LUT2 #(.INIT(4'h6)) y2_lut (.I0(acc[2]), .I1(a[2]), .O(y[2]));
          |  LUT2 #(.INIT(4'h6)) y3_lut (.I0(acc[3]), .I1(a[3]), .O(y[3]));
          |endmodule
          |""".stripMargin

      val fpgaTs = CirctVerilogImporter.importToTransitionSystem(funcsimV)
      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs)
      assert(rtlMap.retimingIslands.isEmpty)
      assert(rtlMap.lecProvenOutputs == 4)
      assert(rtlMap.lecProvenStates == 4)
      assert(rtlMap.mappings.forall(_.isInstanceOf[RtlBitMapping.Direct]))

    test(
      "5. IcapFramePatcher + FameCheckpoint: bit-exact ZINI patching (ZSRVAL untouched), WCFG stream & Sim-to-FPGA encode"
    ):
      val far         = SlrFrameAddr(slr = 1, frameAddr = 0x0009330cL)
      val b0          =
        ZoomieCellBinding("dut/r0_reg", "FDRE", "SLICE_X159Y410", "SLICEL.DFF2", 1, far.frameAddr, 78 * 32 + 22, false)
      val b1          =
        ZoomieCellBinding("dut/r1_reg", "FDSE", "SLICE_X159Y408", "SLICEL.AFF2", 1, far.frameAddr, 75 * 32 + 14, false)
      val plan        = ZoomiePlan(
        farFrames = Vector(far),
        ffBindings = Vector(b0, b1),
        ramCells = Vector.empty,
        totalFfCells = 2,
        matchedFfCells = 2,
        missingFfCells = Vector.empty
      )
      // Static minor-12 frame: r0 (FDRE) has ZSRVAL(b23)=1 & ZINI(b22)=1; r1 (FDSE) has ZSRVAL=0 & ZINI(b14)=0
      val staticWords = Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(0)
      staticWords(78) = (1 << 23) | (1 << 22) | 0x000000a5 // keep unrelated routing/ZSRVAL bits!
      staticWords(75) = 0x12340000

      // Restore target: r0 -> Q=1 (ZINI=0), r1 -> Q=0 (ZINI=1)
      val ckpt     = FameCheckpoint(
        topModule = "TestTop",
        targetCycle = 500L,
        deviceIdcode = 0x04b51093L,
        physicalCells = Map("dut/r0_reg" -> 1, "dut/r1_reg" -> 0),
        memories = Map(0 -> Vector("0x00000000cafebabe", "0x000000001337c0de"))
      )
      val bundle   = IcapFramePatcher.buildRestoreBundle(plan, ckpt, Map(far -> staticWords))
      assert(bundle.totalFfRestored == 2)
      assert(bundle.frames.size == 1)
      val frPkt    = bundle.frames.head
      val w78      = java.lang.Integer.parseUnsignedInt(frPkt.frameWordsHex(78).stripPrefix("0x"), 16)
      val w75      = java.lang.Integer.parseUnsignedInt(frPkt.frameWordsHex(75).stripPrefix("0x"), 16)
      // r0 ZINI(b22) cleared to 0, ZSRVAL(b23) & 0x000000a5 preserved untouched!
      assert(w78 == ((1 << 23) | 0x000000a5))
      // r1 ZINI(b14) set to 1, 0x12340000 preserved untouched!
      assert(w75 == (0x12340000 | (1 << 14)))
      // WCFG packet structure: contains IDCODE, FAR, WCFG, Type2 186 words, and DESYNC
      val wcfgInts = frPkt.wcfgWordsHex.map(s => java.lang.Integer.parseUnsignedInt(s.stripPrefix("0x"), 16))
      assert(wcfgInts.contains(0x04b51093))
      assert(wcfgInts.contains(0x0009330c))
      assert(wcfgInts.contains(IcapFramePatcher.Type2WriteBase | 186))
      assert(wcfgInts.contains(IcapFramePatcher.CmdDesync))

      // Verify Sim-to-FPGA forward encoding for Direct, Inverted, replicas, and one-hot FSM BoolDecode
      val fakeMap = ZoomieRtlMap(
        rtlModule = "R",
        fpgaModule = "F",
        rtlStateNames = Vector("a[0]", "b[0]", "st[0]", "st[1]"),
        fpgaStateNames = Vector("a_reg", "a_reg_rep", "b_reg_inv", "oh[0]", "oh[1]", "oh[2]"),
        sharedInputs = Vector.empty,
        sharedOutputs = Vector.empty,
        mappings = Vector(
          RtlBitMapping.Direct(0, "a_reg", Vector("a_reg_rep")),
          RtlBitMapping.Inverted(2, "b_reg_inv"),
          RtlBitMapping.BoolDecode(
            Vector(3, 4, 5),
            Vector("oh[0]", "oh[1]", "oh[2]"),
            Vector(2)
          ), // st[0]=1 iff oh==010 (code 2)
          RtlBitMapping
            .BoolDecode(Vector(3, 4, 5), Vector("oh[0]", "oh[1]", "oh[2]"), Vector(4)) // st[1]=1 iff oh==100 (code 4)
        ),
        retimingIslands = Vector.empty,
        cegarIterations = 1,
        lecProvenOutputs = 0,
        lecTotalOutputs = 0,
        lecProvenStates = 4,
        deadStates = 0,
        retimedStates = 0
      )
      // Encode RTL state: a=1, b=1, st=2 (st[0]=0, st[1]=1 -> oh=100)
      val phys    = IcapFramePatcher.encodeRtlToPhysicalCells(fakeMap, Array(true, true, false, true))
      assert(phys("a_reg") == 1 && phys("a_reg_rep") == 1)
      assert(phys("b_reg_inv") == 0)
      assert(phys("oh[0]") == 0 && phys("oh[1]") == 0 && phys("oh[2]") == 1)

    test("6. Sim-to-FPGA Hot-Switch: Z3 k-cycle BMC forward encoder solves true retimed FPGA island from RTL state"):
      // Reuse the exact Leiserson-Saxe retiming circuit (pre-opt RTL has 2 FFs `r0,r1`; retimed FPGA has 1 FF `q_ret`)
      val rDag  = new BoolDagBuilder
      val rInA  = rDag.input(0)
      val rInB  = rDag.input(1)
      val rR0   = rDag.state(0)
      val rR1   = rDag.state(1)
      val rtlTs = BooleanTransitionSystem(
        name = "RetimedRtl",
        inputs = Vector("a[0]", "b[0]"),
        outputs = Vector("y[0]" -> rDag.xor(rR0, rR1)),
        states = Vector(
          TsBitSignal("r0[0]", "top", "r0", 0),
          TsBitSignal("r1[0]", "top", "r1", 0)
        ),
        nextStates = Vector(rInA, rInB),
        nodes = rDag.result
      )

      val fDag   = new BoolDagBuilder
      val fInA   = fDag.input(0)
      val fInB   = fDag.input(1)
      val fQRet  = fDag.state(0)
      val fpgaTs = BooleanTransitionSystem(
        name = "RetimedFpga",
        inputs = Vector("a[0]", "b[0]"),
        outputs = Vector("y[0]" -> fQRet),
        states = Vector(TsBitSignal("q_ret_reg", "top", "q_ret_reg", 0)),
        nextStates = Vector(fDag.xor(fInA, fInB)),
        nodes = fDag.result
      )

      val rtlMap = ZoomieRtlAligner.align(rtlTs, fpgaTs)
      assert(rtlMap.retimingIslands.nonEmpty)

      // Suppose software RTL simulation is paused at T0 with (r0=true, r1=false) -> expected q_ret_reg = (1^0) = 1!
      val rtlAtT0       = Array(true, false)
      val lookahead     = Vector(Array(false, true), Array(true, true), Array(false, false), Array(true, false))
      val (physMap, ok) = IcapFramePatcher.encodeSimToFpga(
        rtlTs = rtlTs,
        fpgaTs = fpgaTs,
        rtlMap = rtlMap,
        rtlBits = rtlAtT0,
        lookaheadInputs = lookahead
      )
      assert(ok)
      assert(physMap("q_ret_reg") == 1)

      // Prove 4-cycle output equivalence after hot-switching from RTL simulator -> retimed FPGA!
      val rtlSim  = new BitSimEvaluator(rtlTs)
      val fpgaSim = new BitSimEvaluator(fpgaTs)
      var rSt     = rtlAtT0.clone()
      var fSt     = Array(physMap("q_ret_reg") != 0)
      for cyc <- lookahead.indices do
        val (rNext, rOut) = rtlSim.stepSingle(lookahead(cyc), rSt)
        val (fNext, fOut) = fpgaSim.stepSingle(lookahead(cyc), fSt)
        assert(rOut(0) == fOut(0))
        rSt = rNext
        fSt = fNext

    test(
      "7. CirctVerilogImporter lowers Vivado funcsim CARRY8 with undriven NLW_*_UNCONNECTED and partially-driven nets"
    ):
      val funcsimVerilog =
        """`timescale 1 ps / 1 ps
          |module VivadoCarryUndrivenTop(
          |  input clock,
          |  input reset,
          |  input a,
          |  input b,
          |  output [3:0] y
          |);
          |  wire [7:1] \NLW_carry0_DI_UNCONNECTED ;
          |  wire [7:1] \NLW_carry0_S_UNCONNECTED ;
          |  wire [7:1] \NLW_carry0_CO_UNCONNECTED ;
          |  wire [7:1] \NLW_carry0_O_UNCONNECTED ;
          |  wire carrySum0;
          |  wire carryOut0;
          |  wire [3:0] partialBus;
          |  wire qReg;
          |  wire vccConst;
          |  wire gndConst;
          |
          |  VCC VCC (.P(vccConst));
          |  GND GND (.G(gndConst));
          |
          |  CARRY8 carry0 (
          |    .CI(gndConst),
          |    .CI_TOP(gndConst),
          |    .CO({\NLW_carry0_CO_UNCONNECTED [7:1], carryOut0}),
          |    .DI({\NLW_carry0_DI_UNCONNECTED [7:1], a}),
          |    .O({\NLW_carry0_O_UNCONNECTED [7:1], carrySum0}),
          |    .S({\NLW_carry0_S_UNCONNECTED [7:1], b})
          |  );
          |
          |  FDRE #(.INIT(1'b0)) q_reg (
          |    .C(clock),
          |    .CE(vccConst),
          |    .D(carrySum0),
          |    .Q(qReg),
          |    .R(reset)
          |  );
          |
          |  assign partialBus[0] = qReg;
          |  assign partialBus[1] = carryOut0;
          |  assign y = partialBus;
          |endmodule
          |`ifndef GLBL
          |`define GLBL
          |module glbl ();
          |  tri1 p_up_tmp;
          |  assign (weak1, strong0) p_up_tmp = 1'b1;
          |endmodule
          |`endif
          |""".stripMargin

      val fpgaTs = CirctVerilogImporter.importToTransitionSystem(
        funcsimVerilog = funcsimVerilog,
        topModuleOpt = Some("VivadoCarryUndrivenTop")
      )
      assert(fpgaTs.states.size == 1)
      assert(fpgaTs.outputs.size == 4)

      val simEval  = new BitSimEvaluator(fpgaTs)
      val inIdxMap = fpgaTs.inputs.zipWithIndex.toMap
      def mkIn(rst: Boolean, aVal: Boolean, bVal: Boolean): Array[Boolean] =
        val arr = new Array[Boolean](fpgaTs.inputs.size)
        inIdxMap.get("reset[0]").foreach(i => arr(i) = rst)
        inIdxMap.get("a[0]").foreach(i => arr(i) = aVal)
        inIdxMap.get("b[0]").foreach(i => arr(i) = bVal)
        arr

      val outIdxMap   = fpgaTs.outputs.zipWithIndex.map { case ((n, _), i) => n -> i }.toMap
      // Cycle 0: a=1, b=0 -> carrySum0 = b ^ 0 = 0, carryOut0 = b ? 0 : a = 1; qReg starts at 0
      val (st1, out0) = simEval.stepSingle(mkIn(rst = false, aVal = true, bVal = false), Array(false))
      assert(!out0(outIdxMap("y[0]")))
      assert(out0(outIdxMap("y[1]")))
      assert(!out0(outIdxMap("y[2]")))
      assert(!out0(outIdxMap("y[3]")))
      assert(!st1(0))

      // Cycle 1: a=1, b=1 -> carrySum0 = 1 ^ 0 = 1, carryOut0 = 1 ? 0 : 1 = 0 -> next qReg = 1
      val (st2, out1) = simEval.stepSingle(mkIn(rst = false, aVal = true, bVal = true), st1)
      assert(!out1(outIdxMap("y[0]")))
      assert(!out1(outIdxMap("y[1]")))
      assert(st2(0))

      // Cycle 2: qReg is now 1 -> y[0] == 1, undriven partialBus[3:2] == 0
      val (_, out2) = simEval.stepSingle(mkIn(rst = false, aVal = false, bVal = false), st2)
      assert(out2(outIdxMap("y[0]")))
      assert(!out2(outIdxMap("y[2]")))
      assert(!out2(outIdxMap("y[3]")))
end ZoomieAlignSpec
