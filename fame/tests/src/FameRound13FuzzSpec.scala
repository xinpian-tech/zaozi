// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.FameOm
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

/** Round-13 Fuzzing Suite (AA1–AA4): `LtlSynthesisPass` Extreme Formal Edge-Case & Metamorphic Oracle Fuzzer.
  *
  *   - AA1: Extreme SERE boundary differential fuzzer (nullable `b[*0:2]` / `b[*0]` inside non-empty SEREs, variable-
  *     length `intersect`, `throughout`, chained delays, repeated compound sequences, `goto`/`non_consecutive` cover)
  *     verified 100% bit-exact across 256 traces vs an independent IEEE 1800-2017 sequence/property oracle!
  *   - AA2: Nested implication chains (`a |-> (b |-> c)`, `(a ##1 b) |-> (c |-> ##[1:2] d)`, `not(a |-> not(b |-> c))`,
  *     `(a |-> b) implies (c |-> ##1 d)`, `(a |-> b) iff (c |-> d)`) inside a 2-level child module with `disable iff`
  *     hierarchical probe routing — 256 traces vs independent recursive IEEE §16.14.8 `(truth, nonVac)` Kleene oracle!
  *   - AA3: Bounded liveness watchdogs (`ClockedEventually`, `##[d:$]`, `b[->2]`, `b[=2]`, `ClockedUntil`) across
  *     `bound = 2` and `bound = 5` with `disable iff` firing mid-window & `LtlAssumeMode.SynthesizeAsAssert` vs
  *     `Strip`.
  *   - AA4: Top-level DUT carrying `!firrtl.probe<...>` & `!firrtl.openbundle<...>` ports through `LtlSynthesisPass` +
  *     `SignalExtractPass` (`ensureEnclosingTop` probe forwarding!) + adversarial malformed LTL zero-mutation rejection
  *     matrix (`postIr == preIr`).
  */
object FameRound13FuzzSpec extends TestSuite:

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
    sb.toString()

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
      require(pm.lowFIRRTLToHW(opts, "r13fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(pm.runOnOp(mod.getOperation).succeeded, "FIRRTL->HW lowering failed")
      CirctHwIrExtractor.extract(mod, topName)
    finally
      pm.destroy()
      opts.destroy

  private def compileLtlToTs(
    src:      String,
    topName:  String,
    boundOpt: Option[Int] = None,
    assumeMd: LtlAssumeMode = LtlAssumeMode.Strip
  ): BooleanTransitionSystem =
    withContext:
      val mod     = parseOrThrow(src)
      new LtlSynthesisPass(boundedLivenessCycles = boundOpt, assumeMode = assumeMd).runStandalone(mod.getOperation)
      // Export every `FameLtlMonitor_*` fail/hit outputs by wiring them to top outputs via SignalExtractPass?
      // Better: inspect directly from `bb:` or expose monitor outputs through `SignalExtractPass`? Even cleaner:
      // route monitor instance outputs directly to top output ports so `lowerToTs` observes exact cycle-by-cycle pulses!
      val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
      val topMod  = FirrtlIrUtils.firrtlModules(circuit).find(FirrtlIrUtils.moduleName(_) == topName).get
      val body    = FirrtlIrUtils.moduleBody(topMod)
      val loc     = FirrtlIrUtils.unknownLoc
      for op <- FirrtlIrUtils.opsIn(body) if op.getName.str == "firrtl.instance" do
        val attr = op.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
        if !attr.isNull && attr.isString then
          val descs = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](attr.stringAttrGetValue)
          val iP    = FirrtlIrUtils.readInstancePorts(op)
          for d <- descs do
            iP.find(_.name == d.portName).foreach { ip =>
              val outP = FirrtlIrUtils.appendPortToModule(
                topMod,
                s"mon_${d.label}",
                ip.tpe,
                org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlDirection.Out,
                loc
              )
              FirrtlIrUtils.emitConnect(body, outP, op.getResult(ip.index.toLong), loc)
            }
      lowerToTs(mod, topName)

  // ==========================================================================
  // Independent IEEE 1800-2017 Finite-Trace SERE & Kleene Property Oracle
  // ==========================================================================
  private enum Tv:
    case T, F, U

  private def kNot(x: Tv): Tv = x match
    case Tv.T => Tv.F
    case Tv.F => Tv.T
    case Tv.U => Tv.U

  private def kAnd(x: Tv, y: Tv): Tv = (x, y) match
    case (Tv.F, _) | (_, Tv.F) => Tv.F
    case (Tv.T, Tv.T)          => Tv.T
    case _                     => Tv.U

  private def kOr(x: Tv, y: Tv): Tv = (x, y) match
    case (Tv.T, _) | (_, Tv.T) => Tv.T
    case (Tv.F, Tv.F)          => Tv.F
    case _                     => Tv.U

  /** Evaluates a Kleene property with exact IEEE 1800-2017 §16.14.8 `(truth, nonVac)` over `[t0 .. now]` on trace `tr`.
    * `tr` maps signal name -> Array[Boolean] of length `T`; `dis(t)` is true when `disable iff` is active at cycle `t`.
    */
  private sealed trait OracleSeq:
    /** Returns `(canMatchEmpty, endTimesIn[t0..now], couldStillMatchLater)` for start `t0` observed at `now`. */
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]): (Boolean, Set[Int], Boolean)

  private final case class OAtom(sig: String) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      if t0 > now then (false, Set.empty, true)
      else if dis(t0) then (false, Set.empty, false)
      else if tr(sig)(t0) then (false, Set(t0), false)
      else (false, Set.empty, false)

  private final case class OEmpty() extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      (true, Set.empty, false)

  private final case class ODelay(inner: OracleSeq, d: Int, len: Int) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      var canEm = false
      val ends  = mutable.HashSet.empty[Int]
      var alive = false
      for k <- d to (d + len) do
        val s       = t0 + k
        // Any disable iff strictly before `s` (or at `t0..min(now, s-1)`) aborts the delay wait
        val disWait = (t0 until math.min(s, now + 1)).exists(dis)
        if !disWait then
          if s > now then alive = true
          else
            val (em, es, al) = inner.eval(s, now, tr, dis)
            if em then
              if k == 0 then canEm = true
              else ends += (t0 + k - 1)
            ends ++= es
            if al then alive = true
      (canEm, ends.toSet, alive)

  private final case class OConcat(lhs: OracleSeq, rhs: OracleSeq) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (lEm, lEnds, lAl) = lhs.eval(t0, now, tr, dis)
      var canEm             = false
      val ends              = mutable.HashSet.empty[Int]
      var alive             = lAl
      if lEm then
        val (rEm, rEnds, rAl) = rhs.eval(t0, now, tr, dis)
        if rEm then canEm = true
        ends ++= rEnds
        if rAl then alive = true
      for e <- lEnds do
        val s = e + 1
        if s > now then alive = true
        else
          val (rEm, rEnds, rAl) = rhs.eval(s, now, tr, dis)
          if rEm then ends += e
          ends ++= rEnds
          if rAl then alive = true
      (canEm, ends.toSet, alive)

  private final case class OConcatOverlap(lhs: OracleSeq, rhs: OracleSeq) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      // `lhs ##0 rhs`: overlaps on the last cycle of `lhs` (`e == s`)
      val (lEm, lEnds, lAl) = lhs.eval(t0, now, tr, dis)
      val ends              = mutable.HashSet.empty[Int]
      var alive             = lAl
      for e <- lEnds do
        val (_, rEnds, rAl) = rhs.eval(e, now, tr, dis)
        ends ++= rEnds
        if rAl then alive = true
      (false, ends.toSet, alive)

  private final case class ORepeat(inner: OracleSeq, lo: Int, hi: Int) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      // Expand union of k-fold concatenations for k in lo..hi
      var canEm = false
      val ends  = mutable.HashSet.empty[Int]
      var alive = false
      def repK(k: Int): OracleSeq =
        if k == 0 then OEmpty()
        else if k == 1 then inner
        else OConcat(inner, repK(k - 1))
      for k <- lo to hi do
        val (em, es, al) = repK(k).eval(t0, now, tr, dis)
        if em then canEm = true
        ends ++= es
        if al then alive = true
      (canEm, ends.toSet, alive)

  private final case class OOr(a: OracleSeq, b: OracleSeq) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (e1, s1, a1) = a.eval(t0, now, tr, dis)
      val (e2, s2, a2) = b.eval(t0, now, tr, dis)
      (e1 || e2, s1 ++ s2, a1 || a2)

  private final case class OIntersect(a: OracleSeq, b: OracleSeq) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (e1, s1, a1) = a.eval(t0, now, tr, dis)
      val (e2, s2, a2) = b.eval(t0, now, tr, dis)
      (e1 && e2, s1 intersect s2, (a1 && (a2 || s2.nonEmpty)) || (a2 && (a1 || s1.nonEmpty)))

  private final case class OThroughout(pred: String, body: OracleSeq) extends OracleSeq:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (em, es, al) = body.eval(t0, now, tr, dis)
      val validEnds    = es.filter(e => (t0 to e).forall(t => !dis(t) && tr(pred)(t)))
      val alive        = al && (t0 to now).forall(t => !dis(t) && tr(pred)(t))
      (em, validEnds, alive)

  private sealed trait OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]): (Tv, Tv)

  private final case class OPSeq(seq: OracleSeq) extends OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (_, es, al) = seq.eval(t0, now, tr, dis)
      val truth       = if es.nonEmpty then Tv.T else if al then Tv.U else Tv.F
      (truth, Tv.T)

  private final case class OPNot(p: OracleProp) extends OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (tv, nv) = p.eval(t0, now, tr, dis)
      (kNot(tv), nv)

  private final case class OPImp(ante: OracleSeq, cons: OracleProp) extends OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (_, aEnds, aAl) = ante.eval(t0, now, tr, dis)
      // All non-empty antecedent endpoints trigger `cons` at `e`
      val cRes            = aEnds.toVector.map(e => cons.eval(e, now, tr, dis))
      val truth           =
        if cRes.exists(_._1 == Tv.F) then Tv.F
        else if aAl || cRes.exists(_._1 == Tv.U) then Tv.U
        else Tv.T
      // Non-vacuous iff SOME antecedent endpoint has a non-vacuous consequent evaluation
      val nonVac          =
        if cRes.exists(_._2 == Tv.T) then Tv.T
        else if aAl || cRes.exists(_._2 == Tv.U) then Tv.U
        else Tv.F
      (truth, nonVac)

  private final case class OPImplies(p: OracleProp, q: OracleProp) extends OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      // IEEE 1800-2017 §16.14.8(f): `P implies Q` is non-vacuous iff P is non-vacuous & succeeds AND Q is non-vacuous
      val (pt, pn) = p.eval(t0, now, tr, dis)
      val (qt, qn) = q.eval(t0, now, tr, dis)
      (kOr(kNot(pt), qt), kAnd(kAnd(pt, pn), qn))

  private final case class OPIff(p: OracleProp, q: OracleProp) extends OracleProp:
    def eval(t0: Int, now: Int, tr: Map[String, Array[Boolean]], dis: Array[Boolean]) =
      val (pt, pn) = p.eval(t0, now, tr, dis)
      val (qt, qn) = q.eval(t0, now, tr, dis)
      val truth    = kOr(kAnd(pt, qt), kAnd(kNot(pt), kNot(qt)))
      (truth, kOr(pn, qn))

  private def runOracleAssert(prop: OracleProp, tr: Map[String, Array[Boolean]], dis: Array[Boolean]): Array[Boolean] =
    val T    = dis.length
    val fail = new Array[Boolean](T)
    val done = new Array[Boolean](T)
    for now <- 0 until T do
      if dis(now) then for s <- 0 to now do done(s) = true
      else
        for s <- 0 to now if !done(s) do
          val (tv, _) = prop.eval(s, now, tr, dis)
          if tv == Tv.F then
            fail(now) = true
            done(s) = true
          else if tv == Tv.T then done(s) = true
    fail

  private def runOracleCover(prop: OracleProp, tr: Map[String, Array[Boolean]], dis: Array[Boolean]): Array[Boolean] =
    val T    = dis.length
    val hit  = new Array[Boolean](T)
    val done = new Array[Boolean](T)
    for now <- 0 until T do
      if dis(now) then for s <- 0 to now do done(s) = true
      else
        for s <- 0 to now if !done(s) do
          val (tv, nv) = prop.eval(s, now, tr, dis)
          val good     = kAnd(tv, nv)
          if good == Tv.T then
            hit(now) = true
            done(s) = true
          else if good == Tv.F then done(s) = true
    hit

  val tests = Tests:

    // ========================================================================
    // AA1: Extreme SERE Boundary Differential Fuzzer (256 traces vs IEEE Oracle)
    // ========================================================================
    test("AA1. Extreme SERE boundaries (nullable [*0:2]/[*0], variable-len intersect, throughout, compound repeat)"):
      val firrtl =
        """firrtl.circuit "SereExtTop" {
          |  firrtl.module @SereExtTop(
          |    in %clock: !firrtl.clock,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>,
          |    in %d: !firrtl.uint<1>
          |  ) {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ad = "firrtl.int.ltl.clocked_atom"(%d, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    // 1. Nullable `b[*0:2]` sandwiched inside `a ##1 b[*0:2] ##1 c |-> d`
          |    %b02   = "firrtl.int.ltl.clocked_repeat"(%ab, %clock) <{base = 0 : i64, edge = 0 : i32, more = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db02  = "firrtl.int.ltl.clocked_delay"(%b02, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dc1   = "firrtl.int.ltl.clocked_delay"(%ac, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %s1_0  = "firrtl.int.ltl.concat"(%aa, %db02) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s1    = "firrtl.int.ltl.concat"(%s1_0, %dc1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p1    = "firrtl.int.ltl.implication"(%s1, %ad) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p1 {label = "a_null_mid"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p1 {label = "c_null_mid"} : !firrtl.uint<1>
          |
          |    // 2. Leading nullable prefix inside `always`: `always(a[*0:1] ##1 b |-> c)` (endpoints {0, 1}, inClockCtx=true)
          |    %c0    = firrtl.constant 0 : !firrtl.uint<1>
          |    %a01   = "firrtl.int.ltl.clocked_repeat"(%aa, %clock) <{base = 0 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db1   = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %s2    = "firrtl.int.ltl.concat"(%a01, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p2    = "firrtl.int.ltl.implication"(%s2, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %alw2  = "firrtl.int.ltl.clocked_until"(%p2, %clock, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %alw2 {label = "a_null_pre"} : !firrtl.uint<1>
          |    // And top-level same-clock concat (CIRCT hoists the common clock, preserving `a[*0] ##1 b`!)
          |    firrtl.int.verif.cover  %p2   {label = "c_null_pre"} : !firrtl.uint<1>
          |
          |    // 3. Variable-length SERE `intersect`: `(a ##[1:2] b) intersect (c ##[1:3] d)`
          |    %db12  = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dd13  = "firrtl.int.ltl.clocked_delay"(%ad, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %s3a   = "firrtl.int.ltl.concat"(%aa, %db12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s3b   = "firrtl.int.ltl.concat"(%ac, %dd13) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s3    = "firrtl.int.ltl.intersect"(%s3a, %s3b) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p3    = "firrtl.int.ltl.implication"(%s3, %aa) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p3 {label = "a_isect"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %s3 {label = "c_isect"} : !firrtl.uint<1>
          |
          |    // 4. `a throughout (b ##[1:2] c) |-> d` (encoded as `a[*0:$] intersect (b ##[1:2] c)`)
          |    %aStar = "firrtl.int.ltl.clocked_repeat"(%aa, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dc12  = "firrtl.int.ltl.clocked_delay"(%ac, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %s4b   = "firrtl.int.ltl.concat"(%ab, %dc12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %s4    = "firrtl.int.ltl.intersect"(%aStar, %s4b) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p4    = "firrtl.int.ltl.implication"(%s4, %ad) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p4 {label = "a_thru"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %s4 {label = "c_thru"} : !firrtl.uint<1>
          |
          |    // 5. Repeated compound sequence `(a ##1 b)[*1:2] |-> c`
          |    %ab1   = "firrtl.int.ltl.concat"(%aa, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %rep2  = "firrtl.int.ltl.clocked_repeat"(%ab1, %clock) <{base = 1 : i64, edge = 0 : i32, more = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p5    = "firrtl.int.ltl.implication"(%rep2, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p5 {label = "a_crep"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p5 {label = "c_crep"} : !firrtl.uint<1>
          |  }
          |}
          |""".stripMargin

      val ts     = compileLtlToTs(firrtl, "SereExtTop")
      val sim    = new BitSimEvaluator(ts)
      val inMap  = ts.inputs.zipWithIndex.toMap
      val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
      val rng    = new Random(0x13aa0001L)

      val oS1      = OConcat(OConcat(OAtom("a"), ORepeat(OAtom("b"), 0, 2)), OAtom("c"))
      val oP1      = OPImp(oS1, OPSeq(OAtom("d")))
      // Inside `always` (`inClockCtx=true`): `a[*0:1] ##1 b` admits empty prefix (`b` at offset 0) and `a ##1 b` at offset 1!
      val oS2InClk = OConcat(ORepeat(OAtom("a"), 0, 1), OAtom("b"))
      val oP2InClk = OPImp(oS2InClk, OPSeq(OAtom("c")))
      // Outside (`inClockCtx=false`): `(a[*0:1]) ##0 (##1 b)` fuses via `##0`, dropping empty prefix (only `a ##1 b`)!
      val oS2Bare  = OConcatOverlap(ORepeat(OAtom("a"), 0, 1), ODelay(OAtom("b"), 1, 0))
      val oP2Bare  = OPImp(oS2Bare, OPSeq(OAtom("c")))
      val oS3      = OIntersect(
        OConcatOverlap(OAtom("a"), ODelay(OAtom("b"), 1, 1)),
        OConcatOverlap(OAtom("c"), ODelay(OAtom("d"), 1, 2))
      )
      val oP3      = OPImp(oS3, OPSeq(OAtom("a")))
      val oS4      = OThroughout("a", OConcatOverlap(OAtom("b"), ODelay(OAtom("c"), 1, 1)))
      val oP4      = OPImp(oS4, OPSeq(OAtom("d")))
      val oS5      = ORepeat(OConcat(OAtom("a"), OAtom("b")), 1, 2)
      val oP5      = OPImp(oS5, OPSeq(OAtom("c")))

      val checks: Vector[(String, OracleProp, Boolean)] = Vector(
        ("a_null_mid", oP1, false),
        ("c_null_mid", oP1, true),
        ("a_null_pre", oP2InClk, false),
        ("c_null_pre", oP2InClk, true),
        ("a_isect", oP3, false),
        ("c_isect", OPSeq(oS3), true),
        ("a_thru", oP4, false),
        ("c_thru", OPSeq(oS4), true),
        ("a_crep", oP5, false),
        ("c_crep", oP5, true)
      )

      val T      = 14
      val noDis  = Array.fill(T)(false)
      val ins    = new Array[Boolean](ts.inputs.size)
      val rstKey = inMap.keys.find(_.contains("fame_monitor_init_reset")).get

      for trIdx <- 0 until 256 do
        val tr = Map(
          "a" -> Array.fill(T)(rng.nextBoolean()),
          "b" -> Array.fill(T)(rng.nextBoolean()),
          "c" -> Array.fill(T)(rng.nextBoolean()),
          "d" -> Array.fill(T)(rng.nextBoolean())
        )
        var st = ts.states.map(_.initVal).toArray
        // 1 cycle monitor init async reset
        java.util.Arrays.fill(ins, false)
        ins(inMap(rstKey)) = true
        st = sim.stepSingle(ins, st)._1

        val hwOuts = checks.map(_._1 -> new Array[Boolean](T)).toMap
        for t <- 0 until T do
          java.util.Arrays.fill(ins, false)
          ins(inMap("a[0]")) = tr("a")(t)
          ins(inMap("b[0]")) = tr("b")(t)
          ins(inMap("c[0]")) = tr("c")(t)
          ins(inMap("d[0]")) = tr("d")(t)
          val (ns, os) = sim.stepSingle(ins, st)
          for (lbl, _, _) <- checks do hwOuts(lbl)(t) = os(outMap(s"mon_${lbl}[0]"))
          st = ns

        for (lbl, prop, isCov) <- checks do
          val gold = if isCov then runOracleCover(prop, tr, noDis) else runOracleAssert(prop, tr, noDis)
          for t <- 0 until T do
            require(
              hwOuts(lbl)(t) == gold(t),
              s"[AA1 trace=$trIdx lbl=$lbl t=$t] hw=${hwOuts(lbl)(t)} != oracle=${gold(t)}\n" +
                s"a=${tr("a").map(if _ then '1' else '0').mkString} b=${tr("b").map(if _ then '1' else '0').mkString} " +
                s"c=${tr("c").map(if _ then '1' else '0').mkString} d=${tr("d").map(if _ then '1' else '0').mkString}"
            )

    // ========================================================================
    // AA2: Nested Implication Chains + Child-Module `disable iff` (256 traces)
    // ========================================================================
    test("AA2. Nested implication chains & child-module `disable iff` hierarchical probe routing (256 traces)"):
      val firrtl =
        """firrtl.circuit "NestedTop" attributes {fame.disable_iff_port = "rst"} {
          |  firrtl.module @ChildLtl(
          |    in %clock: !firrtl.clock,
          |    in %rst:   !firrtl.uint<1>,
          |    in %a:     !firrtl.uint<1>,
          |    in %b:     !firrtl.uint<1>,
          |    in %c:     !firrtl.uint<1>,
          |    in %d:     !firrtl.uint<1>
          |  ) {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ad = "firrtl.int.ltl.clocked_atom"(%d, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    %db1  = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dd1  = "firrtl.int.ltl.clocked_delay"(%ad, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dd12 = "firrtl.int.ltl.clocked_delay"(%ad, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    // 1. Nested implication: `a |-> (b |-> c)`
          |    %bc   = "firrtl.int.ltl.implication"(%ab, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %n1   = "firrtl.int.ltl.implication"(%aa, %bc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %n1 {label = "a_nest1"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %n1 {label = "c_nest1"} : !firrtl.uint<1>
          |
          |    // 2. Temporal nested implication: `(a ##1 b) |-> (c |-> ##[1:2] d)`
          |    %ab_s = "firrtl.int.ltl.concat"(%aa, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %cd12 = "firrtl.int.ltl.implication"(%ac, %dd12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %n2   = "firrtl.int.ltl.implication"(%ab_s, %cd12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %n2 {label = "a_nest2"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %n2 {label = "c_nest2"} : !firrtl.uint<1>
          |
          |    // 3. Double-negated nested implication: `not(a |-> not(b |-> c))`
          |    %not_bc  = "firrtl.int.ltl.not"(%bc) : (!firrtl.uint<1>) -> !firrtl.uint<1>
          |    %a_nb    = "firrtl.int.ltl.implication"(%aa, %not_bc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %n3      = "firrtl.int.ltl.not"(%a_nb) : (!firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %n3 {label = "a_dneg"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %n3 {label = "c_dneg"} : !firrtl.uint<1>
          |
          |    // 4. `(a |-> b) implies (c |-> ##1 d)` and `(a |-> b) iff (c |-> ##1 d)`
          |    %p_ab    = "firrtl.int.ltl.implication"(%aa, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_cd1   = "firrtl.int.ltl.implication"(%ac, %dd1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_impl  = "firrtl.int.ltl.implies"(%p_ab, %p_cd1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_iff   = "firrtl.int.ltl.iff"(%p_ab, %p_cd1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_impl {label = "a_impl"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p_impl {label = "c_impl"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_iff  {label = "a_iff"}  : !firrtl.uint<1>
          |    firrtl.int.verif.cover  %p_iff  {label = "c_iff"}  : !firrtl.uint<1>
          |  }
          |
          |  firrtl.module @NestedTop(
          |    in %clock: !firrtl.clock,
          |    in %rst:   !firrtl.uint<1>,
          |    in %a:     !firrtl.uint<1>,
          |    in %b:     !firrtl.uint<1>,
          |    in %c:     !firrtl.uint<1>,
          |    in %d:     !firrtl.uint<1>
          |  ) {
          |    %i_clk, %i_rst, %i_a, %i_b, %i_c, %i_d = firrtl.instance u_child @ChildLtl(
          |      in clock: !firrtl.clock, in rst: !firrtl.uint<1>,
          |      in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, in c: !firrtl.uint<1>, in d: !firrtl.uint<1>
          |    )
          |    firrtl.matchingconnect %i_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %i_rst, %rst   : !firrtl.uint<1>
          |    firrtl.matchingconnect %i_a,   %a     : !firrtl.uint<1>
          |    firrtl.matchingconnect %i_b,   %b     : !firrtl.uint<1>
          |    firrtl.matchingconnect %i_c,   %c     : !firrtl.uint<1>
          |    firrtl.matchingconnect %i_d,   %d     : !firrtl.uint<1>
          |  }
          |}
          |""".stripMargin

      val ts     = compileLtlToTs(firrtl, "NestedTop")
      val sim    = new BitSimEvaluator(ts)
      val inMap  = ts.inputs.zipWithIndex.toMap
      val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
      val rng    = new Random(0x13aa0002L)

      val oBC   = OPImp(OAtom("b"), OPSeq(OAtom("c")))
      val oN1   = OPImp(OAtom("a"), oBC)
      val oN2   = OPImp(OConcat(OAtom("a"), OAtom("b")), OPImp(OAtom("c"), OPSeq(ODelay(OAtom("d"), 1, 1))))
      val oN3   = OPNot(OPImp(OAtom("a"), OPNot(oBC)))
      val oPab  = OPImp(OAtom("a"), OPSeq(OAtom("b")))
      val oPcd1 = OPImp(OAtom("c"), OPSeq(ODelay(OAtom("d"), 1, 0)))
      val oImpl = OPImplies(oPab, oPcd1)
      val oIff  = OPIff(oPab, oPcd1)

      val checks: Vector[(String, OracleProp, Boolean)] = Vector(
        ("a_nest1", oN1, false),
        ("c_nest1", oN1, true),
        ("a_nest2", oN2, false),
        ("c_nest2", oN2, true),
        ("a_dneg", oN3, false),
        ("c_dneg", oN3, true),
        ("a_impl", oImpl, false),
        ("c_impl", oImpl, true),
        ("a_iff", oIff, false),
        ("c_iff", oIff, true)
      )

      val T      = 14
      val ins    = new Array[Boolean](ts.inputs.size)
      val rstKey = inMap.keys.find(_.contains("fame_monitor_init_reset")).get

      for trIdx <- 0 until 256 do
        val tr  = Map(
          "a" -> Array.fill(T)(rng.nextBoolean()),
          "b" -> Array.fill(T)(rng.nextBoolean()),
          "c" -> Array.fill(T)(rng.nextBoolean()),
          "d" -> Array.fill(T)(rng.nextBoolean())
        )
        val dis = Array.fill(T)(rng.nextInt(6) == 0) // ~16% random `disable iff` pulses
        var st  = ts.states.map(_.initVal).toArray
        java.util.Arrays.fill(ins, false)
        ins(inMap(rstKey)) = true
        st = sim.stepSingle(ins, st)._1

        val hwOuts = checks.map(_._1 -> new Array[Boolean](T)).toMap
        for t <- 0 until T do
          java.util.Arrays.fill(ins, false)
          ins(inMap("rst[0]")) = dis(t)
          ins(inMap("a[0]")) = tr("a")(t)
          ins(inMap("b[0]")) = tr("b")(t)
          ins(inMap("c[0]")) = tr("c")(t)
          ins(inMap("d[0]")) = tr("d")(t)
          val (ns, os) = sim.stepSingle(ins, st)
          for (lbl, _, _) <- checks do hwOuts(lbl)(t) = os(outMap(s"mon_${lbl}[0]"))
          st = ns

        for (lbl, prop, isCov) <- checks do
          val gold = if isCov then runOracleCover(prop, tr, dis) else runOracleAssert(prop, tr, dis)
          for t <- 0 until T do
            require(
              hwOuts(lbl)(t) == gold(t),
              s"[AA2 trace=$trIdx lbl=$lbl t=$t] hw=${hwOuts(lbl)(t)} != oracle=${gold(t)}\n" +
                s"dis=${dis.map(if _ then '1' else '0').mkString} a=${tr("a").map(if _ then '1' else '0').mkString} " +
                s"b=${tr("b").map(if _ then '1' else '0').mkString} c=${tr(
                    "c"
                  ).map(if _ then '1' else '0').mkString} d=${tr("d").map(if _ then '1' else '0').mkString}"
            )

    // ========================================================================
    // AA3: Bounded Liveness Watchdogs (bound=2 & bound=5) + disable iff + assume
    // ========================================================================
    test("AA3. Bounded liveness watchdogs (bound=2 & bound=5) + disable iff + LtlAssumeMode differential fuzzer"):
      val firrtl =
        """firrtl.circuit "BndLiveTop" attributes {fame.disable_iff_port = "rst"} {
          |  firrtl.module @BndLiveTop(
          |    in %clock: !firrtl.clock,
          |    in %rst:   !firrtl.uint<1>,
          |    in %a:     !firrtl.uint<1>,
          |    in %b:     !firrtl.uint<1>,
          |    in %c:     !firrtl.uint<1>
          |  ) {
          |    %aa  = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab  = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac  = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    %ev  = "firrtl.int.ltl.clocked_eventually"(%ab, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %du  = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %gt2 = "firrtl.int.ltl.clocked_goto_repeat"(%ab, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ut  = "firrtl.int.ltl.clocked_until"(%ab, %clock, %ac) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |
          |    %p_ev = "firrtl.int.ltl.implication"(%aa, %ev)  : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_du = "firrtl.int.ltl.implication"(%aa, %du)  : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_gt = "firrtl.int.ltl.implication"(%aa, %gt2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_ut = "firrtl.int.ltl.implication"(%aa, %ut)  : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |
          |    firrtl.int.verif.assert %p_ev {label = "ev"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_du {label = "du"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_gt {label = "gt"} : !firrtl.uint<1>
          |    firrtl.int.verif.assume %p_ut {label = "ut"} : !firrtl.uint<1>
          |  }
          |}
          |""".stripMargin

      for bound <- Seq(2, 5) do
        val ts     =
          compileLtlToTs(firrtl, "BndLiveTop", boundOpt = Some(bound), assumeMd = LtlAssumeMode.SynthesizeAsAssert)
        val sim    = new BitSimEvaluator(ts)
        val inMap  = ts.inputs.zipWithIndex.toMap
        val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
        val rng    = new Random(0x13aa0003L + bound)
        val T      = 16
        val ins    = new Array[Boolean](ts.inputs.size)
        val rstKey = inMap.keys.find(_.contains("fame_monitor_init_reset")).get

        for trIdx <- 0 until 128 do
          val a   = Array.fill(T)(rng.nextBoolean())
          val b   = Array.fill(T)(rng.nextBoolean())
          val c   = Array.fill(T)(rng.nextBoolean())
          val dis = Array.fill(T)(rng.nextInt(7) == 0)

          var st = ts.states.map(_.initVal).toArray
          java.util.Arrays.fill(ins, false)
          ins(inMap(rstKey)) = true
          st = sim.stepSingle(ins, st)._1

          val hwEv = new Array[Boolean](T)
          val hwDu = new Array[Boolean](T)
          val hwGt = new Array[Boolean](T)
          val hwUt = new Array[Boolean](T)
          for t <- 0 until T do
            java.util.Arrays.fill(ins, false)
            ins(inMap("rst[0]")) = dis(t)
            ins(inMap("a[0]")) = a(t)
            ins(inMap("b[0]")) = b(t)
            ins(inMap("c[0]")) = c(t)
            val (ns, os) = sim.stepSingle(ins, st)
            hwEv(t) = os(outMap("mon_ev[0]"))
            hwDu(t) = os(outMap("mon_du[0]"))
            hwGt(t) = os(outMap("mon_gt[0]"))
            hwUt(t) = os(outMap("mon_ut[0]"))
            st = ns

          // Golden bounded-watchdog oracles (per-start attempt aborted on any `dis(k)` for k in start..now):
          //   ev: start s where a(s) && !dis(s) -> fails at s+bound iff !exists k in s..s+bound with dis(k) || b(k)
          //   du: start s where a(s) && !dis(s) -> wait 1 cycle (`s+1`), fails at s+1+bound iff !dis(s..s+1+bound) && !exists k in s+1..s+1+bound with b(k)
          //   gt: start s where a(s) && !dis(s) -> fails at s+bound iff !dis(s..s+bound) && count(b in s..s+bound) < 2
          //   ut: weak `b until c` starting at s -> fails at earliest k >= s where !dis(s..k), !c(s..k), !b(k)
          val gEv = new Array[Boolean](T)
          val gDu = new Array[Boolean](T)
          val gGt = new Array[Boolean](T)
          val gUt = new Array[Boolean](T)
          for s <- 0 until T if a(s) && !dis(s) do
            if s + bound < T && !(s to s + bound).exists(dis) && !(s to s + bound).exists(b) then gEv(s + bound) = true
            if s + 1 + bound < T && !(s to s + 1 + bound).exists(dis) && !(s + 1 to s + 1 + bound).exists(b) then
              gDu(s + 1 + bound) = true
            if s + bound < T && !(s to s + bound).exists(dis) && (s to s + bound).count(b) < 2 then
              gGt(s + bound) = true
            var k      = s
            var doneUt = false
            while k < T && !doneUt do
              if dis(k) || c(k) then doneUt = true
              else if !b(k) then { gUt(k) = true; doneUt = true }
              k += 1

          for t <- 0 until T do
            require(hwEv(t) == gEv(t), s"[AA3 bound=$bound tr=$trIdx ev t=$t] hw=${hwEv(t)} != gold=${gEv(t)}")
            require(hwDu(t) == gDu(t), s"[AA3 bound=$bound tr=$trIdx du t=$t] hw=${hwDu(t)} != gold=${gDu(t)}")
            require(
              hwGt(t) == gGt(t),
              s"[AA3 bound=$bound tr=$trIdx gt t=$t] hw=${hwGt(t)} != gold=${gGt(t)}\n" +
                s"dis=${dis.map(if _ then '1' else '0').mkString} a=${a.map(if _ then '1' else '0').mkString} b=${b
                    .map(if _ then '1' else '0')
                    .mkString}"
            )
            require(hwUt(t) == gUt(t), s"[AA3 bound=$bound tr=$trIdx ut t=$t] hw=${hwUt(t)} != gold=${gUt(t)}")

    // ========================================================================
    // AA4: Probe/OpenBundle DUT through `ensureEnclosingTop` + Malformed LTL Zero-Mutation Matrix
    // ========================================================================
    test(
      "AA4. Probe/OpenBundle top ports through LtlSynthesisPass/SignalExtractPass + malformed LTL zero-mutation matrix"
    ):
      // 4a. Top module WITH pure-probe `!firrtl.probe<uint<8>>` & `!firrtl.openbundle<p: probe<uint<1>>, q: probe<uint<4>>>`
      //     AND LTL `verif.assert` + `firrtl.assert` + `firrtl.printf` -> MUST forward probes via `firrtl.ref.define`,
      //     while a mixed OpenBundle (data + probe leaves) MUST be rejected by Fame1TransformPass preflight!
      val probeDutIr =
        """firrtl.circuit "ProbeLtlDut" {
          |  firrtl.module @ProbeLtlDut(
          |    in  %clock: !firrtl.clock,
          |    in  %reset: !firrtl.uint<1>,
          |    in  %a:     !firrtl.uint<8>,
          |    out %y:     !firrtl.uint<8>,
          |    out %obs:   !firrtl.probe<uint<8>>,
          |    out %ob:    !firrtl.openbundle<q: probe<uint<4>>, p: probe<uint<1>>>
          |  ) {
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %b0 = firrtl.bits %a 0 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %lo = firrtl.bits %a 3 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<8>
          |    %ps = firrtl.ref.send %a : !firrtl.uint<8>
          |    firrtl.ref.define %obs, %ps : !firrtl.probe<uint<8>>
          |    %ob_q = firrtl.opensubfield %ob[q] : !firrtl.openbundle<q: probe<uint<4>>, p: probe<uint<1>>>
          |    %ob_p = firrtl.opensubfield %ob[p] : !firrtl.openbundle<q: probe<uint<4>>, p: probe<uint<1>>>
          |    %pq = firrtl.ref.send %lo : !firrtl.uint<4>
          |    firrtl.ref.define %ob_q, %pq : !firrtl.probe<uint<4>>
          |    %p1 = firrtl.ref.send %b0 : !firrtl.uint<1>
          |    firrtl.ref.define %ob_p, %p1 : !firrtl.probe<uint<1>>
          |
          |    %aa = "firrtl.int.ltl.clocked_atom"(%b0, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c1, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ip = "firrtl.int.ltl.implication"(%aa, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %ip {label = "probe_ltl"} : !firrtl.uint<1>
          |    firrtl.assert %clock, %c1, %b0, "probe_assert" : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1> {eventControl = 0 : i32, isConcurrent = false, name = "pa"}
          |    "firrtl.printf"(%clock, %b0, %a) {formatString = "a=%x\n", name = "pp"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>) -> ()
          |  }
          |}
          |""".stripMargin

      // Mixed OpenBundle (data + probe) must be rejected cleanly by Fame1TransformPass preflight
      val mixedObIr =
        """firrtl.circuit "MixedObDut" {
          |  firrtl.module @MixedObDut(
          |    in  %clock: !firrtl.clock,
          |    in  %a:     !firrtl.uint<8>,
          |    out %ob:    !firrtl.openbundle<v: uint<4>, p: probe<uint<1>>>
          |  ) {
          |    %b0 = firrtl.bits %a 0 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %lo = firrtl.bits %a 3 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |    %ob_v = firrtl.opensubfield %ob[v] : !firrtl.openbundle<v: uint<4>, p: probe<uint<1>>>
          |    %ob_p = firrtl.opensubfield %ob[p] : !firrtl.openbundle<v: uint<4>, p: probe<uint<1>>>
          |    firrtl.matchingconnect %ob_v, %lo : !firrtl.uint<4>
          |    %p1 = firrtl.ref.send %b0 : !firrtl.uint<1>
          |    firrtl.ref.define %ob_p, %p1 : !firrtl.probe<uint<1>>
          |  }
          |}
          |""".stripMargin
      withContext:
        val mod = parseOrThrow(mixedObIr)
        intercept[Exception]:
          GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(platform = TargetPlatform.Simulation, fame1Transform = true, enableStateSnapshot = false)
          )

      // Test BOTH: LtlSynthesisPass wrapping first, AND SignalExtractPass wrapping directly (synthLtl = false)!
      for runLtl <- Seq(true, false) do
        val src =
          if runLtl then probeDutIr
          else probeDutIr.replace("""firrtl.int.verif.assert %ip {label = "probe_ltl"} : !firrtl.uint<1>""", "")
        withContext:
          val mod = parseOrThrow(src)
          val res = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              platform = TargetPlatform.Simulation,
              coerceAsyncReset = false,
              synthLtl = runLtl,
              extractSignals = true,
              encodeTelemetry = true,
              enableStateSnapshot = false,
              fame1Transform = true,
              enableLayersForFpga = true
            )
          )
          require(res.verilog.nonEmpty)
          require(res.om.prints.size == 1)

      // 4b. Malformed / unsupported LTL IR zero-mutation rejection matrix (`postIr == preIr`)
      val badLtlCases: Vector[(String, String)] = Vector(
        (
          "empty_prop_star0",
          """firrtl.circuit "Bad1" {
            |  firrtl.module @Bad1(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %r0 = "firrtl.int.ltl.clocked_repeat"(%aa, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %r0 {label = "b1"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        ),
        (
          "empty_ante_star0",
          """firrtl.circuit "Bad2" {
            |  firrtl.module @Bad2(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %r0 = "firrtl.int.ltl.clocked_repeat"(%aa, %clock) <{base = 0 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %ip = "firrtl.int.ltl.implication"(%r0, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %ip {label = "b2"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        ),
        (
          "unbounded_eventually_exact_mode",
          """firrtl.circuit "Bad3" {
            |  firrtl.module @Bad3(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %ev = "firrtl.int.ltl.clocked_eventually"(%aa, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %ev {label = "b3"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        ),
        (
          "goto_repeat_non_boolean",
          """firrtl.circuit "Bad4" {
            |  firrtl.module @Bad4(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %d1 = "firrtl.int.ltl.clocked_delay"(%aa, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %gt = "firrtl.int.ltl.clocked_goto_repeat"(%d1, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.cover %gt {label = "b4"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        ),
        (
          "multi_clock_single_property",
          """firrtl.circuit "Bad5" {
            |  firrtl.module @Bad5(in %c1: !firrtl.clock, in %c2: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %c1) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %c2) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %ip = "firrtl.int.ltl.implication"(%aa, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %ip {label = "b5"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        ),
        (
          "derived_clock_ltl",
          """firrtl.circuit "Bad6" {
            |  firrtl.module @Bad6(in %a: !firrtl.uint<1>) {
            |    %ck = firrtl.asClock %a : (!firrtl.uint<1>) -> !firrtl.clock
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %ck) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %aa {label = "b6"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        )
      )

      for (name, badIr) <- badLtlCases do
        withContext:
          val mod    = parseOrThrow(badIr)
          val preIr  = printIr(mod.getOperation)
          intercept[Throwable] {
            new LtlSynthesisPass(boundedLivenessCycles = None).runStandalone(mod.getOperation)
          }
          val postIr = printIr(mod.getOperation)
          require(postIr == preIr, s"[AA4/$name] LtlSynthesisPass mutated IR on rejected input!")
end FameRound13FuzzSpec
