// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, InstanceGraph}
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.{BitSimEvaluator, BooleanTransitionSystem, CirctHwIrExtractor}

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, FirrtlDirection, given}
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
import upickle.default.read
import utest.*

import java.lang.foreign.Arena

/** Round-7 pure-Scala differential & combinatorial matrix fuzz suite targeting:
  *   - U1: Advanced IEEE 1800-2017 LTL/SERE temporal properties (`not`, `implies`, `iff`, multi-sequence `intersect`,
  *     sequence `and`, first-match unbounded `Cover` (`a[=1:3]`, `a[->1:3]`, `a[*1:$]`, `c throughout (a ##[1:$] b)`,
  *     `a ##[0:$] b`), `when`-guarded `Cover` vacuity) + `disable iff` vs independent Scala 3-valued Kleene &
  *     first-match reference oracle across 512 traces + `cse,canonicalize` invariance;
  *   - U2: Multi-clock + `AtNegEdge` (`edge = 1`) + shared multi-instance child module LTL + `disable iff` end-to-end
  *     through `LtlSynthesisPass` -> `SignalExtractPass` -> `TelemetryEncoderPass` -> `GoldenGatePipeline`;
  *   - U3: Full `GoldenGatePipeline.compileToVerilog` combinatorial config matrix (12 configs sweeping FPGA/Sim,
  *     ZeroSkipRle/SparseChunk, async-reset coercion, LTL, SignalExtract, Telemetry, StateSnapshot, FAME-1) on a
  *     kitchen-sink multi-module multi-clock DUT.
  */
object FameRound7FuzzSpec extends TestSuite:

  private lazy val registerPassesOnce: Unit =
    org.llvm.mlir.CAPI.mlirRegisterAllPasses()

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

  private def runCseCanonicalize(
    mod: MlirModule
  )(
    using Arena,
    Context
  ): Unit =
    registerPassesOnce
    val pm      = summon[PassManagerApi].passManagerCreate
    val pipeErr = new StringBuilder
    try
      pm.getAsOpPassManager.addPipeline("cse,canonicalize", err => pipeErr.append(err))
      if pipeErr.nonEmpty then throw new IllegalStateException(s"cse,canonicalize error: $pipeErr")
      if pm.runOnOp(mod.getOperation).failed then throw new IllegalStateException("cse,canonicalize failed")
    finally pm.destroy()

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
      require(pm.lowFIRRTLToHW(opts, "r7fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(!pm.runOnOp(mod.getOperation).failed, "FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, topName)

  private def exposeAllMonitorOutputs(
    circuit: Operation,
    topName: String
  )(
    using Arena,
    Context
  ): Vector[(String, LtlSynthesisPass.LtlMonitorOutputDesc)] =
    val graph   = InstanceGraph.build(circuit)
    val topOp   = graph.moduleByName(topName)
    val topBody = FirrtlIrUtils.moduleBody(topOp)
    val loc     = FirrtlIrUtils.unknownLoc
    val exposed = mutable.ArrayBuffer.empty[(String, LtlSynthesisPass.LtlMonitorOutputDesc)]
    for instOp <- graph.instancesIn(topOp) do
      val attr = instOp.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !attr.isNull && attr.isString then
        val descs  = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](attr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(instOp).map(p => p.name -> p.index).toMap
        for d <- descs do
          iPorts.get(d.portName).foreach { idx =>
            val pName = s"obs_${d.eventId}"
            val arg   = FirrtlIrUtils.appendPortToModule(topOp, pName, 1.getUInt, FirrtlDirection.Out, loc)
            FirrtlIrUtils.emitConnect(topBody, arg, instOp.getResult(idx.toLong), loc)
            exposed += ((pName, d))
          }
    exposed.toVector

  // Independent 3-valued Kleene logic for exact IEEE 1800-2017 §16.14.8 vacuity & early-decision oracle
  private enum K3:
    case T, F, U
    def not:           K3 = this match { case T => F; case F => T; case U => U }
    def &(other: K3):  K3 = (this, other) match
      case (F, _) | (_, F) => F
      case (T, T)          => T
      case _               => U
    def |(other: K3):  K3 = (this, other) match
      case (T, _) | (_, T) => T
      case (F, F)          => F
      case _               => U
    def ->(other: K3): K3 = this.not | other

  val tests = Tests:

    // ========================================================================
    // U1: Advanced IEEE 1800-2017 LTL/SERE Temporal Properties + First-Match Covers + disable iff Fuzzer
    // ========================================================================
    test(
      "U1. Advanced LTL/SERE (not/implies/iff/multi-seq intersect/seq-and/first-match Covers/when vacuity) + disable iff 512-Trace Differential Fuzzer"
    ):
      val advLtlSrc =
        """module { firrtl.circuit "AdvLtlTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @AdvLtlTop(
          |    in %clock: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %en: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>,
          |    in %d: !firrtl.uint<1>,
          |    in %e: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ad = "firrtl.int.ltl.clocked_atom"(%d, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ae = "firrtl.int.ltl.clocked_atom"(%e, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    %db1  = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db12 = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dd1  = "firrtl.int.ltl.clocked_delay"(%ad, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dd12 = "firrtl.int.ltl.clocked_delay"(%ad, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    // 1. Assert & Cover: `not(a |-> ##[1:2] b)`
          |    %imp_a_b12 = "firrtl.int.ltl.implication"(%aa, %db12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %not_imp   = "firrtl.int.ltl.not"(%imp_a_b12) : (!firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %not_imp {label = "a_not_imp"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %not_imp {label = "c_not_imp"} : !firrtl.uint<1>
          |
          |    // 2. Assert & Cover: `(a |-> ##1 b) implies (c |-> ##[1:2] d)`
          |    %p_ab = "firrtl.int.ltl.implication"(%aa, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_cd = "firrtl.int.ltl.implication"(%ac, %dd12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_implies = "firrtl.int.ltl.implies"(%p_ab, %p_cd) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_implies {label = "a_implies"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p_implies {label = "c_implies"} : !firrtl.uint<1>
          |
          |    // 3. Guarded Cover vacuity override: `when(en) { Cover((a |-> ##1 b) implies (c |-> ##[1:2] d)) }`
          |    firrtl.when %en : !firrtl.uint<1> {
          |      firrtl.int.verif.cover %p_implies {label = "c_en_implies"} : !firrtl.uint<1>
          |    }
          |
          |    // 4. Assert & Cover: `(a |-> ##1 b) iff (c |-> ##1 d)`
          |    %p_cd1 = "firrtl.int.ltl.implication"(%ac, %dd1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_iff = "firrtl.int.ltl.iff"(%p_ab, %p_cd1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_iff {label = "a_iff"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p_iff {label = "c_iff"} : !firrtl.uint<1>
          |
          |    // 5. True multi-sequence bounded `intersect`: `((a ##[1:2] b) intersect (c ##[1:2] d)) |-> e`
          |    %s_ab = "firrtl.int.ltl.concat"(%aa, %db12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s_cd = "firrtl.int.ltl.concat"(%ac, %dd12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s_int = "firrtl.int.ltl.intersect"(%s_ab, %s_cd) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_int = "firrtl.int.ltl.implication"(%s_int, %ae) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_int {label = "a_intersect"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %s_int {label = "c_intersect"} : !firrtl.uint<1>
          |
          |    // 6. First-match unbounded Covers:
          |    //    6a. `Cover(c throughout (a ##[1:$] b))` == first_match `c throughout (a ##1 b[->1])`
          |    %c_star = "firrtl.int.ltl.clocked_repeat"(%c, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db_unb = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %a_dbu  = "firrtl.int.ltl.concat"(%aa, %db_unb) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %thr_du = "firrtl.int.ltl.intersect"(%c_star, %a_dbu) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %thr_du {label = "c_fm_thr_delu"} : !firrtl.uint<1>
          |
          |    //    6b. `Cover(a[=2:4])` == first_match `a[->2]`
          |    %nc24 = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%a, %clock) <{base = 2 : i64, edge = 0 : i32, more = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %nc24 {label = "c_fm_nc24"} : !firrtl.uint<1>
          |
          |    //    6c. `Cover(a[->2:4])` == first_match `a[->2]`
          |    %gt24 = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 2 : i64, edge = 0 : i32, more = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %gt24 {label = "c_fm_gt24"} : !firrtl.uint<1>
          |
          |    //    6d. `Cover(a[*2:$])` == first_match `a[*2]`
          |    %rp2u = "firrtl.int.ltl.clocked_repeat"(%a, %clock) <{base = 2 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %rp2u {label = "c_fm_rp2u"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      def compileAdv(opt: Boolean) = withContext:
        val mod     = parseOrThrow(advLtlSrc)
        if opt then runCseCanonicalize(mod)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val exposed = exposeAllMonitorOutputs(circuit, "AdvLtlTop")
        (lowerToTs(mod, "AdvLtlTop"), exposed.map { case (pn, d) => d.label -> pn }.toMap)

      val (tsR, lR) = compileAdv(false)
      val (tsO, lO) = compileAdv(true)
      val simR      = new BitSimEvaluator(tsR)
      val simO      = new BitSimEvaluator(tsO)
      val iR        = tsR.inputs.zipWithIndex.toMap
      val iO        = tsO.inputs.zipWithIndex.toMap
      val oR        = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val oO        = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val aR        = new Array[Long](tsR.inputs.size)
      val aO        = new Array[Long](tsO.inputs.size)
      val labels    = lR.keys.toVector.sorted

      val ticks = 12
      val rng   = new Random(0x71ad0171L)

      for pack <- 0 until 8 do
        val disV = Array.fill(ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong())
        val enV  = Array.fill(ticks)(rng.nextLong())
        val aV   = Array.fill(ticks)(rng.nextLong())
        val bV   = Array.fill(ticks)(rng.nextLong())
        val cV   = Array.fill(ticks)(rng.nextLong())
        val dV   = Array.fill(ticks)(rng.nextLong())
        val eV   = Array.fill(ticks)(rng.nextLong())

        var stR = new Array[Long](tsR.states.size)
        var stO = new Array[Long](tsO.states.size)
        val got = Array.fill(labels.size)(new Array[Long](ticks))

        for t <- 0 until ticks do
          java.util.Arrays.fill(aR, 0L); java.util.Arrays.fill(aO, 0L)
          for (nm, v) <- Seq(
                           "dis" -> disV(t),
                           "en"  -> enV(t),
                           "a"   -> aV(t),
                           "b"   -> bV(t),
                           "c"   -> cV(t),
                           "d"   -> dV(t),
                           "e"   -> eV(t)
                         )
          do
            iR.get(s"$nm[0]").foreach(aR(_) = v)
            iO.get(s"$nm[0]").foreach(aO(_) = v)
          val (nsR, resR) = simR.step64(aR, stR); stR = nsR
          val (nsO, resO) = simO.step64(aO, stO); stO = nsO
          for li <- labels.indices do
            val lbl = labels(li)
            val vR  = resR(oR(lR(lbl)))
            val vO  = resO(oO(lO(lbl)))
            if vR != vO then throw new java.lang.AssertionError(s"U1 cse/canon mismatch on $lbl pack=$pack t=$t")
            got(li)(t) = vR

        for lane <- 0 until 64 do
          def bit(arr:     Array[Long], t: Int):               Boolean = ((arr(t) >>> lane) & 1L) != 0L
          def dis(t:       Int) = bit(disV, t)
          def en(t:        Int) = bit(enV, t)
          def a(t:         Int) = bit(aV, t)
          def b(t:         Int) = bit(bV, t)
          def c(t:         Int) = bit(cV, t)
          def d(t:         Int) = bit(dV, t)
          def e(t:         Int) = bit(eV, t)
          def k3(fn: Int => Boolean, idx: Int, obsT: Int):     K3      =
            if idx <= obsT then if fn(idx) then K3.T else K3.F else K3.U
          def aliveSpan(s: Int, t:         Int):               Boolean = (s to t).forall(k => !dis(k))

          // Exact per-attempt Kleene evaluator returning `(truth, nonVac)` at start `s` given observations up to `obsT`!
          def evImp1(xFn: Int => Boolean, yFn: Int => Boolean, s: Int, obsT: Int):  (K3, K3) =
            val xa = k3(xFn, s, obsT)
            val yb = k3(yFn, s + 1, obsT)
            (xa -> yb, xa) // sequence consequent is always NV = T -> NV(x |-> ##1 y) = xa & T = xa
          def evImp12(xFn: Int => Boolean, yFn: Int => Boolean, s: Int, obsT: Int): (K3, K3) =
            val xa = k3(xFn, s, obsT)
            val y1 = k3(yFn, s + 1, obsT)
            val y2 = k3(yFn, s + 2, obsT)
            (xa -> (y1 | y2), xa)

          // Generic bounded per-attempt early-decision oracle (`isCover=false` -> assert fail, `isCover=true` -> cover hit)
          def boundedOracle(
            hor:     Int,
            isCover: Boolean,
            forceNV: Boolean,
            guardFn: Int => Boolean,
            evalAt:  (Int, Int) => (K3, K3)
          ): Array[Boolean] =
            val out = new Array[Boolean](ticks)
            for s <- 0 until ticks if guardFn(s) && !dis(s) do
              var done = false
              var t    = s
              while t <= math.min(ticks - 1, s + hor) && !done do
                if dis(t) then done = true
                else
                  val (tr, nv0) = evalAt(s, t)
                  val nv        = if forceNV then K3.T else nv0
                  if isCover then
                    if tr == K3.T && nv == K3.T then { out(t) = true; done = true }
                    else if tr == K3.F || nv == K3.F then done = true
                  else if tr == K3.F then { out(t) = true; done = true }
                  else if tr == K3.T then done = true
                  t += 1
            out

          def checkArr(lbl: String, exp: Int => Boolean): Unit =
            val li = labels.indexOf(lbl)
            for t <- 0 until ticks do
              val g = ((got(li)(t) >>> lane) & 1L) != 0L
              val x = exp(t)
              if g != x then
                throw new java.lang.AssertionError(s"U1 MISMATCH lbl=$lbl pack=$pack lane=$lane t=$t got=$g exp=$x")

          // 1. `not(a |-> ##[1:2] b)`
          def evNotImp(s: Int, t: Int) = { val (tr, nv) = evImp12(a, b, s, t); (tr.not, nv) }
          val expANotImp               = boundedOracle(2, isCover = false, forceNV = false, _ => true, evNotImp)
          val expCNotImp               = boundedOracle(2, isCover = true, forceNV = false, _ => true, evNotImp)
          checkArr("a_not_imp", expANotImp)
          checkArr("c_not_imp", expCNotImp)

          // 2 & 3. `(a |-> ##1 b) implies (c |-> ##[1:2] d)` + `when(en) Cover(...)`
          def evImplies(s: Int, t: Int) =
            val (t1, nv1) = evImp1(a, b, s, t)
            val (t2, nv2) = evImp12(c, d, s, t)
            (t1 -> t2, t1 & nv1 & nv2)
          checkArr("a_implies", boundedOracle(2, isCover = false, forceNV = false, _ => true, evImplies))
          checkArr("c_implies", boundedOracle(2, isCover = true, forceNV = false, _ => true, evImplies))
          checkArr("c_en_implies", boundedOracle(2, isCover = true, forceNV = true, en, evImplies))

          // 4. `(a |-> ##1 b) iff (c |-> ##1 d)`
          def evIff(s: Int, t: Int) =
            val (t1, nv1) = evImp1(a, b, s, t)
            val (t2, nv2) = evImp1(c, d, s, t)
            ((t1 & t2) | (t1.not & t2.not), nv1 | nv2)
          checkArr("a_iff", boundedOracle(1, isCover = false, forceNV = false, _ => true, evIff))
          checkArr("c_iff", boundedOracle(1, isCover = true, forceNV = false, _ => true, evIff))

          // 5. `((a ##[1:2] b) intersect (c ##[1:2] d)) |-> e` + Cover
          def evIntSeq(s: Int, t: Int): (K3, K3) =
            val e1 = k3(a, s, t) & k3(c, s, t) & k3(b, s + 1, t) & k3(d, s + 1, t)
            val e2 = k3(a, s, t) & k3(c, s, t) & k3(b, s + 2, t) & k3(d, s + 2, t)
            (e1 | e2, K3.T)
          def evIntImp(s: Int, t: Int): (K3, K3) =
            val e1 = k3(a, s, t) & k3(c, s, t) & k3(b, s + 1, t) & k3(d, s + 1, t)
            val e2 = k3(a, s, t) & k3(c, s, t) & k3(b, s + 2, t) & k3(d, s + 2, t)
            val tr = (e1 -> k3(e, s + 1, t)) & (e2 -> k3(e, s + 2, t))
            (tr, e1 | e2)
          checkArr("a_intersect", boundedOracle(2, isCover = false, forceNV = false, _ => true, evIntImp))
          checkArr("c_intersect", boundedOracle(2, isCover = true, forceNV = false, _ => true, evIntSeq))

          // 6a. `Cover(c throughout (a ##[1:$] b))` == first_match `c throughout (a ##1 b[->1])`
          checkArr(
            "c_fm_thr_delu",
            t =>
              !dis(t) && (0 until t).exists(s =>
                aliveSpan(s, t) && (s to t).forall(c(_)) && a(s) && b(t) && ((s + 1) until t).forall(!b(_))
              )
          )
          // 6b & 6c. `Cover(a[=2:4])` == `Cover(a[->2:4])` == `a[->2]`
          def goto2End(t: Int): Boolean =
            !dis(t) && (0 to t).exists(s => aliveSpan(s, t) && a(t) && (s to t).count(a(_)) == 2)
          checkArr("c_fm_nc24", goto2End)
          checkArr("c_fm_gt24", goto2End)
          // 6d. `Cover(a[*2:$])` == `a[*2]`
          checkArr("c_fm_rp2u", t => t >= 1 && aliveSpan(t - 1, t) && a(t - 1) && a(t))

    // ========================================================================
    // U2: Multi-Clock + AtNegEdge + Shared Multi-Instance Child LTL + disable iff End-to-End
    // ========================================================================
    test(
      "U2. Multi-Clock + AtNegEdge + Shared Multi-Instance Child LTL + disable iff Full Pipeline"
    ):
      val multiClkLtlSrc =
        """module { firrtl.circuit "MultiClkLtlTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @LeafLtl(
          |    in %clk: !firrtl.clock,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    // Posedge property: `a |-> ##1 b`
          |    %ap = "firrtl.int.ltl.clocked_atom"(%a, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bp = "firrtl.int.ltl.clocked_atom"(%b, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dbp = "firrtl.int.ltl.clocked_delay"(%bp, %clk) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp_p = "firrtl.int.ltl.implication"(%ap, %dbp) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_p {label = "pos_imp"} : !firrtl.uint<1>
          |    // Negedge property: `a |-> ##1 b` on falling edge (`edge = 1`)
          |    %an = "firrtl.int.ltl.clocked_atom"(%a, %clk) <{edge = 1 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bn = "firrtl.int.ltl.clocked_atom"(%b, %clk) <{edge = 1 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dbn = "firrtl.int.ltl.clocked_delay"(%bn, %clk) <{delay = 1 : i64, edge = 1 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp_n = "firrtl.int.ltl.implication"(%an, %dbn) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_n {label = "neg_imp"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %imp_n {label = "neg_cov"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @MultiClkLtlTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %a0: !firrtl.uint<1>, in %b0: !firrtl.uint<1>,
          |    in %a1: !firrtl.uint<1>, in %b1: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c0, %x0, %y0 = firrtl.instance u0 @LeafLtl(in clk: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c0, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %x0, %a0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y0, %b0 : !firrtl.uint<1>
          |    %c1, %x1, %y1 = firrtl.instance u1 @LeafLtl(in clk: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c1, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %x1, %a1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y1, %b1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      // 2a. With `fame1Transform = false`, posedge + negedge monitors across clkA & clkB compile end-to-end!
      withContext:
        val mod = parseOrThrow(multiClkLtlSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = false
          )
        )
        // 2 instances x 3 LTL props = 6 LTL monitors split cleanly across clkA & clkB!
        assert(res.om.ltlMonitors.size == 6)
        assert(res.om.events.size == 6)
        assert(res.om.events.count(_.clockDomain == "clkA") == 3)
        assert(res.om.events.count(_.clockDomain == "clkB") == 3)
        assert(res.om.telemetrySlots.map(_.clockDomain).toSet == Set("clkA", "clkB"))
        assert(!res.verilog.contains("bind "))
        // Negedge capture registers MUST appear in lowered SV (`negedge`)!
        assert(res.verilog.contains("negedge"))

      // 2b. With `fame1Transform = true`, Fame1TransformPass MUST reject negedge monitors with ZERO IR mutation!
      withContext:
        val mod   = parseOrThrow(multiClkLtlSrc)
        GoldenGatePipeline.runPasses(
          mod.getOperation,
          GoldenGateConfig(
            coerceAsyncReset = false,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = false
          )
        )
        val preIr = printIr(mod.getOperation)
        val ex    = intercept[Throwable]:
          new Fame1TransformPass().runStandalone(mod.getOperation)
        assert(ex.getMessage.contains("negedge"))
        assert(printIr(mod.getOperation) == preIr)

      // 2c. Multi-clock posedge + shared multi-instance child LTL + disable iff WITH `fame1Transform = true`!
      val multiClkPosSrc =
        """module { firrtl.circuit "MultiClkPosTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @LeafPosLtl(
          |    in %clk: !firrtl.clock,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %ap = "firrtl.int.ltl.clocked_atom"(%a, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bp = "firrtl.int.ltl.clocked_atom"(%b, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dbp = "firrtl.int.ltl.clocked_delay"(%bp, %clk) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp_p = "firrtl.int.ltl.implication"(%ap, %dbp) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_p {label = "pos_imp"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %imp_p {label = "pos_cov"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @MultiClkPosTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %a0: !firrtl.uint<1>, in %b0: !firrtl.uint<1>,
          |    in %a1: !firrtl.uint<1>, in %b1: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c0, %x0, %y0 = firrtl.instance u0 @LeafPosLtl(in clk: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c0, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %x0, %a0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y0, %b0 : !firrtl.uint<1>
          |    %c1, %x1, %y1 = firrtl.instance u1 @LeafPosLtl(in clk: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c1, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %x1, %a1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %y1, %b1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod = parseOrThrow(multiClkPosSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = false,
            fame1Transform = true
          )
        )
        assert(res.om.ltlMonitors.size == 4)
        assert(res.om.events.size == 4)
        assert(res.om.events.count(_.clockDomain == "clkA") == 2)
        assert(res.om.events.count(_.clockDomain == "clkB") == 2)
        assert(res.om.telemetrySlots.map(_.clockDomain).toSet == Set("clkA", "clkB"))
        assert(!res.verilog.contains("bind "))

    // ========================================================================
    // U3: Full GoldenGatePipeline Combinatorial Config Matrix Fuzzer (12 Configs on Kitchen-Sink DUT)
    // ========================================================================
    test(
      "U3. GoldenGatePipeline Combinatorial Config Matrix Fuzzer (12 configs on multi-clock async-reset + mem + LTL + print + probe DUT)"
    ):
      val kitchenSinkSrc =
        """module { firrtl.circuit "KitchenSinkTop" attributes {fame.disable_iff_port = "rst"} {
          |  firrtl.layer @Verification bind {}
          |  firrtl.module @MemSub(
          |    in %clk: !firrtl.clock,
          |    in %arst: !firrtl.asyncreset,
          |    in %wen: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %din: !firrtl.uint<8>,
          |    out %dout: !firrtl.uint<8>,
          |    out %p_info: !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %r_acc = firrtl.regreset %clk, %arst, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |    %nx = firrtl.xor %r_acc, %din : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %r_acc, %nx : !firrtl.uint<8>
          |
          |    %rp, %wp = firrtl.mem Undefined {depth = 4 : i64, name = "sram", portNames = ["R0", "W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %rc = firrtl.subfield %rp[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %re = firrtl.subfield %rp[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %ra = firrtl.subfield %rp[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %rd = firrtl.subfield %rp[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %wc = firrtl.subfield %wp[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %we = firrtl.subfield %wp[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wa = firrtl.subfield %wp[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wd = firrtl.subfield %wp[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wm = firrtl.subfield %wp[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %rc, %clk : !firrtl.clock
          |    firrtl.matchingconnect %re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %ra, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wc, %clk : !firrtl.clock
          |    firrtl.matchingconnect %we, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wd, %din : !firrtl.uint<8>
          |    firrtl.matchingconnect %wm, %c1 : !firrtl.uint<1>
          |
          |    %outV = firrtl.xor %rd, %r_acc : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %dout, %outV : !firrtl.uint<8>
          |
          |    %s4 = firrtl.asSInt %din : (!firrtl.uint<8>) -> !firrtl.sint<8>
          |    %s4t = firrtl.bits %din 3 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |    %s4s = firrtl.asSInt %s4t : (!firrtl.uint<4>) -> !firrtl.sint<4>
          |    %bw = firrtl.wire : !firrtl.bundle<v: uint<8>, s: sint<4>>
          |    %bwv = firrtl.subfield %bw[v] : !firrtl.bundle<v: uint<8>, s: sint<4>>
          |    %bws = firrtl.subfield %bw[s] : !firrtl.bundle<v: uint<8>, s: sint<4>>
          |    firrtl.matchingconnect %bwv, %r_acc : !firrtl.uint<8>
          |    firrtl.matchingconnect %bws, %s4s : !firrtl.sint<4>
          |
          |    firrtl.layerblock @Verification {
          |      %rs = firrtl.ref.send %bw : !firrtl.bundle<v: uint<8>, s: sint<4>>
          |      %rcst = firrtl.ref.cast %rs : (!firrtl.probe<bundle<v: uint<8>, s: sint<4>>>) -> !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>
          |      firrtl.ref.define %p_info, %rcst : !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>
          |      "firrtl.printf"(%clk, %wen, %s4, %din) <{formatString = "wr=%d,%d\n", name = "p_wr"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.sint<8>, !firrtl.uint<8>) -> ()
          |      "firrtl.cover"(%clk, %wen, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "c_wr", name = "c_wr"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |    }
          |    // Temporal LTL property
          |    %a0 = "firrtl.int.ltl.clocked_atom"(%wen, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %b0 = "firrtl.int.ltl.clocked_atom"(%c1, %clk) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db = "firrtl.int.ltl.clocked_delay"(%b0, %clk) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %im = "firrtl.int.ltl.implication"(%a0, %db) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %im {label = "ltl_wr"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @KitchenSinkTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %rst: !firrtl.uint<1>,
          |    in %arst: !firrtl.asyncreset,
          |    in %wen: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %din: !firrtl.uint<8>,
          |    out %doutA: !firrtl.uint<8>,
          |    out %doutB: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %ac, %ar, %aw, %aa, %ad, %ao, %ap = firrtl.instance uA @MemSub(in clk: !firrtl.clock, in arst: !firrtl.asyncreset, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in din: !firrtl.uint<8>, out dout: !firrtl.uint<8>, out p_info: !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>)
          |    firrtl.matchingconnect %ac, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %ar, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %aw, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %aa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %ad, %din : !firrtl.uint<8>
          |    firrtl.matchingconnect %doutA, %ao : !firrtl.uint<8>
          |    %bc, %br, %bw, %ba, %bd, %bo, %bp = firrtl.instance uB @MemSub(in clk: !firrtl.clock, in arst: !firrtl.asyncreset, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in din: !firrtl.uint<8>, out dout: !firrtl.uint<8>, out p_info: !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>)
          |    firrtl.matchingconnect %bc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %br, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %bw, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %ba, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %bd, %din : !firrtl.uint<8>
          |    firrtl.matchingconnect %doutB, %bo : !firrtl.uint<8>
          |    firrtl.layerblock @Verification {
          |      %pv = firrtl.ref.sub %ap[0] : !firrtl.probe<bundle<v: uint<8>, s: sint<4>>, @Verification>
          |      %rv = firrtl.ref.resolve %pv : !firrtl.probe<uint<8>, @Verification>
          |      %nz = firrtl.eq %rv, %rv : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<1>
          |      "firrtl.assert"(%clkA, %nz, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "taut", name = "taut"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |    }
          |  }
          |} }""".stripMargin

      val matrix = Seq(
        // Full FPGA configs (both codecs, snapshot on/off, async-reset coerce on/off)
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = SparseChunkCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = false
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = SparseChunkCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = false,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = false,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = false,
          enableStateSnapshot = false,
          fame1Transform = false
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = false,
          encodeTelemetry = false,
          enableStateSnapshot = false,
          fame1Transform = false
        ),
        GoldenGateConfig(
          platform = TargetPlatform.XilinxFpga,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = false,
          fame1Transform = false
        ),
        // Simulation configs (both codecs, snapshot on/off, FAME-1 on/off)
        GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = SparseChunkCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = true
        ),
        GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = false,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = true,
          fame1Transform = false
        ),
        GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = SparseChunkCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          enableStateSnapshot = false,
          fame1Transform = true
        )
      )

      for (cfg, idx) <- matrix.zipWithIndex do
        withContext:
          val mod = parseOrThrow(kitchenSinkSrc)
          val res = GoldenGatePipeline.compileToVerilog(mod, cfg)
          assert(res.verilog.nonEmpty)
          if cfg.platform == TargetPlatform.XilinxFpga then assert(!res.verilog.contains("bind "))
          if cfg.coerceAsyncReset then assert(res.om.coercedResets.nonEmpty)
          if cfg.synthLtl then assert(res.om.ltlMonitors.size == 2)
          if cfg.extractSignals then
            // 2 LTL asserts + 2 covers + 1 top assert = 5 events; 2 prints
            assert(res.om.events.size == 5)
            assert(res.om.prints.size == 2)
          if cfg.encodeTelemetry && cfg.extractSignals then
            assert(res.om.telemetrySlots.map(_.clockDomain).toSet == Set("clkA", "clkB"))
          if cfg.enableStateSnapshot then
            assert(res.om.memDrains.size == 2)
            assert(res.rtlTs.isDefined)
          if cfg.platform == TargetPlatform.XilinxFpga && cfg.fame1Transform && cfg.enableStateSnapshot then
            assert(res.verilog.contains("FameXilinxBufgctrlGate"))

    // ========================================================================
    // U4: Zero-Base Cover First-Match Guard & Zero-Mutation Preflight Regression
    // ========================================================================
    test("U4. Cover(a ##1 b[=0:2]) zero-base non-consecutive repeat does not synthesize illegal goto_repeat(base=0)"):
      val zeroBaseSrc =
        """module { firrtl.circuit "ZeroBaseCoverTop" {
          |  firrtl.module @ZeroBaseCoverTop(
          |    in %clock: !firrtl.clock,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %nc02 = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%b, %clock) <{base = 0 : i64, edge = 0 : i32, more = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %seq = "firrtl.int.ltl.concat"(%aa, %nc02) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %seq {label = "c_nc02"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(zeroBaseSrc)
        val preIr = printIr(mod.getOperation)
        try
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          // If accepted, it must lower cleanly to HW/TS and match oracle: `a` alone already matches `a ##0 b[=0]`!
          val circuit     = FirrtlIrUtils.findCircuit(mod.getOperation)
          val exposed     = exposeAllMonitorOutputs(circuit, "ZeroBaseCoverTop")
          assert(exposed.nonEmpty)
          val ts          = lowerToTs(mod, "ZeroBaseCoverTop")
          val sim         = new BitSimEvaluator(ts)
          val inMap       = ts.inputs.zipWithIndex.toMap
          val outMap      = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
          val outIdx      = outMap(exposed.head._1)
          var st          = new Array[Long](ts.states.size)
          val inVec       = new Array[Long](ts.inputs.size)
          // Cycle 0: a=1, b=0 -> first-match of `a ##0 b[=0:2]` is immediate hit!
          inMap.get("a[0]").foreach(inVec(_) = 1L)
          inMap.get("b[0]").foreach(inVec(_) = 0L)
          val (st1, out0) = sim.step64(inVec, st)
          st = st1
          assert((out0(outIdx) & 1L) == 1L)
          // Cycle 1: a=0, b=1 -> must NOT re-fire!
          inMap.get("a[0]").foreach(inVec(_) = 0L)
          inMap.get("b[0]").foreach(inVec(_) = 1L)
          val (_, out1)   = sim.step64(inVec, st)
          assert((out1(outIdx) & 1L) == 0L)
        catch
          case _: Throwable =>
            // If rejected by preflight (e.g., empty-match / zero-base guard), IR MUST remain byte-identical!
            assert(printIr(mod.getOperation) == preIr)
end FameRound7FuzzSpec
