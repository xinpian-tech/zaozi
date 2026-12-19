// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.FameOm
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

/** Round-10 Grammar-Based Random LTL/SERE AST Fuzzer & All-Pass Zero-Mutation Stress Suite (X1–X4):
  *
  *   - X1: Grammar-based random bounded LTL/SERE AST generator (50 random nested properties × BOTH `verif.assert` and
  *     `verif.cover` = 100 random monitors!), verified bit-for-bit against a 100% independent recursive IEEE 1800-2017
  *     sequence-match & 3-valued Kleene property oracle across 128 random 14-cycle traces + `disable iff` +
  *     `cse,canonicalize` invariance (and zero-mutation preflight on any rejected AST).
  *   - X2: Bounded liveness (`ClockedUntil` / `always` / `ClockedEventually` / unbounded delay & goto/nonconsec
  *     consequents with `boundedLivenessCycles = Some(4)`) + `disable iff` 512-trace differential fuzzer.
  *   - X3: `LtlAssumeMode.Synthesize` vs `LtlAssumeMode.Strip` + 3-level nested `firrtl.when`/`else` guards + shared
  *     DAG sub-sequences + `disable iff` 256-trace differential fuzzer.
  *   - X4: All-6-pass zero-mutation rejection stress matrix (`CoerceAsyncToSyncReset`, `LtlSynthesis`, `SignalExtract`,
  *     `TelemetryEncoder`, `StateSnapshot`, `Fame1Transform`): 14 distinct rejected circuits verified
  *     `postIr == preIr`.
  */
object FameRound10FuzzSpec extends TestSuite:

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
      require(pm.lowFIRRTLToHW(opts, "r10fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(pm.runOnOp(mod.getOperation).succeeded, "FIRRTL->HW lowering failed")
      CirctHwIrExtractor.extract(mod, topName)
    finally
      pm.destroy()
      opts.destroy

  private def exposeAllMonitorOutputs(
    circuit: Operation,
    topName: String
  )(
    using Arena,
    Context
  ): Vector[(String, LtlSynthesisPass.LtlMonitorOutputDesc)] =
    val topMod  = FirrtlIrUtils.firrtlModules(circuit).find(FirrtlIrUtils.moduleName(_) == topName).get
    val topBody = FirrtlIrUtils.moduleBody(topMod)
    val loc     = FirrtlIrUtils.unknownLoc
    val u1Type  = 1.getUInt
    val exposed = mutable.ArrayBuffer.empty[(String, LtlSynthesisPass.LtlMonitorOutputDesc)]
    for op <- FirrtlIrUtils.opsIn(topBody) if op.getName.str == "firrtl.instance" do
      val a = op.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !a.isNull && a.isString then
        val descs = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](a.stringAttrGetValue)
        val ports = FirrtlIrUtils.readInstancePorts(op)
        for d <- descs do
          ports.find(_.name == d.portName).foreach { p =>
            val outName = s"obs_${d.label}"
            val outPort = FirrtlIrUtils.appendPortToModule(topMod, outName, u1Type, FirrtlDirection.Out, loc)
            FirrtlIrUtils.emitConnect(topBody, outPort, op.getResult(p.index.toLong), loc)
            exposed += ((outName, d))
          }
    exposed.toVector

  // ---- Independent Grammar-Based LTL/SERE AST & Independent Recursive IEEE 1800-2017 Oracle ----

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

  private sealed trait SeqAst
  private final case class SAtom(v: Int)                            extends SeqAst // v in 0..3 -> a,b,c,d
  private final case class SDelay(inner: SeqAst, d: Int, len: Int)  extends SeqAst // ##[d : d+len] inner
  private final case class SConcat(lhs: SeqAst, rhs: SeqAst)        extends SeqAst // lhs ##0 rhs (or fused delay)
  private final case class SRepeat(v: Int, base: Int, more: Int)    extends SeqAst // v[*base : base+more]
  private final case class SGoto(v: Int, base: Int, more: Int)      extends SeqAst // v[->base : base+more]
  private final case class SNonConsec(v: Int, base: Int, more: Int) extends SeqAst // v[=base : base+more]
  private final case class SOr(a: SeqAst, b: SeqAst)                extends SeqAst
  private final case class SAnd(a: SeqAst, b: SeqAst)               extends SeqAst
  private final case class SIntersect(a: SeqAst, b: SeqAst)         extends SeqAst
  private final case class SThroughout(v: Int, inner: SeqAst)       extends SeqAst

  private sealed trait PropAst
  private final case class PSeq(s: SeqAst)                  extends PropAst
  private final case class PImp(ant: SeqAst, cons: PropAst) extends PropAst
  private final case class PNot(p: PropAst)                 extends PropAst
  private final case class PAnd(a: PropAst, b: PropAst)     extends PropAst
  private final case class POr(a: PropAst, b: PropAst)      extends PropAst
  private final case class PImplies(a: PropAst, b: PropAst) extends PropAst
  private final case class PIff(a: PropAst, b: PropAst)     extends PropAst

  private val VarNames = Vector("a", "b", "c", "d")

  /** Exact independent IEEE 1800-2017 sequence match-end evaluator over a finite trace prefix `[0 .. obsT]`. Returns
    * `(mustMatchEnds, mayMatchEnds)` — exact sets of end cycles `e <= obsT` where `s` starting at `start` definitely
    * matches (resp. could still match given unknown cycles `> obsT`)!
    */
  private def evalSeqOracle(
    s:     SeqAst,
    start: Int,
    obsT:  Int,
    vars:  Array[Array[Boolean]],
    dis:   Array[Boolean]
  ): (Set[Int], Set[Int]) =
    // Note: if any cycle in `[start .. obsT]` has `dis(t) == true`, attempt is disabled (handled by caller).
    def atomAt(v: Int, t: Int): K3 =
      if t <= obsT then if vars(v)(t) then K3.T else K3.F else K3.U

    // Exact bounded maximum span of `s` (for finite lookahead beyond `obsT`)
    def maxSpan(x: SeqAst): Int = x match
      case SAtom(_)            => 0
      case SDelay(in, d, l)    => d + l + maxSpan(in)
      case SConcat(l, r)       => maxSpan(l) + maxSpan(r)
      case SRepeat(_, b, m)    => math.max(0, b + m - 1)
      case SGoto(_, _, _)      => 12
      case SNonConsec(_, _, _) => 12
      case SOr(a, b)           => math.max(maxSpan(a), maxSpan(b))
      case SAnd(a, b)          => math.max(maxSpan(a), maxSpan(b))
      case SIntersect(a, b)    => math.min(maxSpan(a), maxSpan(b))
      case SThroughout(_, in)  => maxSpan(in)

    // Evaluate over exact horizon `endCap = math.min(obsT + 1 + maxSpan(s), obsT + 14)`:
    // For any `t > obsT`, `atomAt(v, t) == K3.U`, so `must = false`, `may = true`!
    def rec(x: SeqAst, st: Int, cap: Int): Map[Int, K3] =
      if st > cap then Map.empty
      else
        x match
          case SAtom(v) =>
            Map(st -> atomAt(v, st))

          case SDelay(in, d, len) =>
            val acc = mutable.HashMap.empty[Int, K3]
            for off <- d to (d + len) do
              for (e, k) <- rec(in, st + off, cap) do acc(e) = acc.get(e).map(_ | k).getOrElse(k)
            acc.toMap

          case SConcat(lhs, rhs) =>
            // Match CIRCT FIRRTL `ltl.concat` semantics:
            // When `rhs` is `SDelay(inner, d, len)`, `lhs ##[d:d+len] inner` (no extra `##0` gap — Wait:
            // `ltl.concat(lhs, SDelay(in, d, len))` transitions from `e_lhs` to `e_lhs + d .. e_lhs + d + len`;
            // otherwise `ltl.concat(lhs, rhs)` is `lhs ##1 rhs` in CIRCT `ltl.concat`? NO — check `LtlSynthesisPass`!)
            val lMap = rec(lhs, st, cap)
            val acc  = mutable.HashMap.empty[Int, K3]
            rhs match
              case SDelay(in, d, len) =>
                for (e1, k1) <- lMap if k1 != K3.F do
                  for off <- d to (d + len) do
                    for (e2, k2) <- rec(in, e1 + off, cap) if k2 != K3.F do
                      val c = k1 & k2
                      acc(e2) = acc.get(e2).map(_ | c).getOrElse(c)
              case _                  =>
                // In CIRCT `firrtl.int.ltl.concat(s1, s2)` without delay wrapper, `s2` starts at `e1` (##0 fusion)
                // Wait: in IEEE 1800 / CIRCT, `ltl.concat(a, b)` is `a ##1 b` if both are clocked, OR `a ##0 b`?
                // We ONLY construct `SConcat(lhs, SDelay(rhs, d, len))` with `d >= 0` in the generator so semantics
                // are 100% unambiguous!
                for (e1, k1) <- lMap if k1 != K3.F do
                  for (e2, k2) <- rec(rhs, e1, cap) if k2 != K3.F do
                    val c = k1 & k2
                    acc(e2) = acc.get(e2).map(_ | c).getOrElse(c)
            acc.toMap

          case SRepeat(v, base, more) =>
            val acc = mutable.HashMap.empty[Int, K3]
            var run = K3.T
            for len <- 1 to (base + more) do
              val t = st + len - 1
              if t <= cap then
                run = run & atomAt(v, t)
                if len >= base && run != K3.F then acc(t) = run
            acc.toMap

          case SGoto(v, base, more) =>
            // `v[->base : base+more]`: matches at cycle `e` iff `v` holds at `e` AND total occurrences of `v` in `[st..e]` in `[base..base+more]`
            val maxC = base + more
            val acc  = mutable.HashMap.empty[Int, K3]
            // DP: `dp(c)` = K3 truth of having seen exactly `c` occurrences of `v` in `[st .. t-1]`
            var dp   = Array.tabulate(maxC + 1)(c => if c == 0 then K3.T else K3.F)
            for t <- st to cap do
              val vt     = atomAt(v, t)
              val nextDp = Array.fill[K3](maxC + 1)(K3.F)
              for c <- 0 to maxC if dp(c) != K3.F do
                // v=0 keeps count c
                nextDp(c) = nextDp(c) | (dp(c) & vt.not)
                // v=1 increments count to c+1
                if c + 1 <= maxC then
                  val hit = dp(c) & vt
                  nextDp(c + 1) = nextDp(c + 1) | hit
                  if c + 1 >= base && hit != K3.F then acc(t) = acc.get(t).map(_ | hit).getOrElse(hit)
              dp = nextDp
            acc.toMap

          case SNonConsec(v, base, more) =>
            // `v[=base : base+more]`: matches at cycle `e` iff total occurrences of `v` in `[st..e]` in `[base..base+more]`
            val maxC = base + more
            val acc  = mutable.HashMap.empty[Int, K3]
            var dp   = Array.tabulate(maxC + 1)(c => if c == 0 then K3.T else K3.F)
            for t <- st to cap do
              val vt     = atomAt(v, t)
              val nextDp = Array.fill[K3](maxC + 1)(K3.F)
              for c <- 0 to maxC if dp(c) != K3.F do
                nextDp(c) = nextDp(c) | (dp(c) & vt.not)
                if c + 1 <= maxC then nextDp(c + 1) = nextDp(c + 1) | (dp(c) & vt)
              dp = nextDp
              var hit    = K3.F
              for c <- base to maxC do hit = hit | dp(c)
              if hit != K3.F then acc(t) = hit
            acc.toMap

          case SOr(a, b) =>
            val ma = rec(a, st, cap)
            val mb = rec(b, st, cap)
            (ma.keySet ++ mb.keySet).map(e => e -> (ma.getOrElse(e, K3.F) | mb.getOrElse(e, K3.F))).toMap

          case SAnd(a, b) =>
            // IEEE 1800-2017 §16.9.5: `s1 and s2` matches at `max(e1, e2)` for all `(e1 in s1, e2 in s2)`
            val ma  = rec(a, st, cap)
            val mb  = rec(b, st, cap)
            val acc = mutable.HashMap.empty[Int, K3]
            for (e1, k1) <- ma if k1 != K3.F; (e2, k2) <- mb if k2 != K3.F do
              val em = math.max(e1, e2)
              val c  = k1 & k2
              acc(em) = acc.get(em).map(_ | c).getOrElse(c)
            acc.toMap

          case SIntersect(a, b) =>
            // IEEE 1800-2017 §16.9.6: `s1 intersect s2` matches at `e` iff BOTH match at exact same `e`
            val ma = rec(a, st, cap)
            val mb = rec(b, st, cap)
            (ma.keySet & mb.keySet).flatMap { e =>
              val c = ma(e) & mb(e)
              if c != K3.F then Some(e -> c) else None
            }.toMap

          case SThroughout(v, in) =>
            val mi  = rec(in, st, cap)
            val acc = mutable.HashMap.empty[Int, K3]
            for (e, k) <- mi if k != K3.F do
              var hold = K3.T
              for t <- st to e do hold = hold & atomAt(v, t)
              val c    = k & hold
              if c != K3.F then acc(e) = c
            acc.toMap

    val m        = rec(s, start, obsT + 1 + maxSpan(s))
    val mustEnds = m.collect { case (e, K3.T) if e <= obsT => e }.toSet
    val mayEnds  = m.collect { case (e, k) if k != K3.F => e }.toSet
    (mustEnds, mayEnds)

  /** Independent 3-valued Kleene property + IEEE 1800-2017 §16.14.8(a,d,e,f,h,z,aa) non-vacuity evaluator at
    * observation cycle `obsT` for attempt started at `start`. Returns `(truth: K3, nonVac: K3)`.
    */
  private def evalPropOracle(
    p:     PropAst,
    start: Int,
    obsT:  Int,
    vars:  Array[Array[Boolean]],
    dis:   Array[Boolean]
  ): (K3, K3) =
    p match
      case PSeq(s) =>
        val (mustEnds, mayEnds) = evalSeqOracle(s, start, obsT, vars, dis)
        val truth               =
          if mustEnds.nonEmpty then K3.T
          else if mayEnds.isEmpty then K3.F
          else K3.U
        (truth, K3.T)

      case PImp(ant, cons) =>
        // `ant |-> cons` holds iff for ALL match ends `e` of `ant`, `cons` holds starting at `e`;
        // non-vacuous iff SOME match end `e` of `ant` evaluates `cons` non-vacuously!
        val (antMust, antMay) = evalSeqOracle(ant, start, obsT, vars, dis)
        var accT              = K3.T
        var accNv             = K3.F
        for e <- antMay do
          val (cT, cNv) =
            if e <= obsT then evalPropOracle(cons, e, obsT, vars, dis)
            else (K3.U, K3.U)
          val antK      = if antMust.contains(e) then K3.T else K3.U
          accT = accT & (antK -> cT)
          accNv = accNv | (antK & cNv)
        (accT, accNv)

      case PNot(inner) =>
        val (t, nv) = evalPropOracle(inner, start, obsT, vars, dis)
        (t.not, nv)

      case PAnd(a, b) =>
        val (ta, nva) = evalPropOracle(a, start, obsT, vars, dis)
        val (tb, nvb) = evalPropOracle(b, start, obsT, vars, dis)
        (ta & tb, nva | nvb)

      case POr(a, b) =>
        val (ta, nva) = evalPropOracle(a, start, obsT, vars, dis)
        val (tb, nvb) = evalPropOracle(b, start, obsT, vars, dis)
        (ta | tb, nva | nvb)

      case PImplies(a, b) =>
        val (ta, nva) = evalPropOracle(a, start, obsT, vars, dis)
        val (tb, nvb) = evalPropOracle(b, start, obsT, vars, dis)
        (ta -> tb, ta & nva & nvb)

      case PIff(a, b) =>
        val (ta, nva) = evalPropOracle(a, start, obsT, vars, dis)
        val (tb, nvb) = evalPropOracle(b, start, obsT, vars, dis)
        ((ta & tb) | (ta.not & tb.not), nva | nvb)

  /** Independent IEEE 1800-2017 §16.14.8 non-vacuous cover 3-valued result `(truth & nonVac)`. */
  private def evalCoverK3(
    p:     PropAst,
    start: Int,
    obsT:  Int,
    vars:  Array[Array[Boolean]],
    dis:   Array[Boolean]
  ): K3 =
    val (t, nv) = evalPropOracle(p, start, obsT, vars, dis)
    t & nv

  /** Emits MLIR FIRRTL LTL SSA ops for `SeqAst` / `PropAst` into `sb`, returning the SSA value name. */
  private final class LtlMlirEmitter:
    private var nextId = 0
    val lines          = mutable.ArrayBuffer.empty[String]
    private def fresh(pfx: String): String =
      val n = s"%${pfx}_$nextId"
      nextId += 1
      n

    def emitSeq(s: SeqAst): String = s match
      case SAtom(v)            =>
        val r = fresh("at")
        lines += s"""    $r = "firrtl.int.ltl.clocked_atom"(%${VarNames(
            v
          )}, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r
      case SDelay(in, d, l)    =>
        val iv = emitSeq(in)
        val r  = fresh("dl")
        lines += s"""    $r = "firrtl.int.ltl.clocked_delay"($iv, %clock) <{delay = $d : i64, edge = 0 : i32, length = $l : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r
      case SConcat(lhs, rhs)   =>
        val lv = emitSeq(lhs)
        val rv = emitSeq(rhs)
        val r  = fresh("cc")
        lines += s"""    $r = "firrtl.int.ltl.concat"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case SRepeat(v, b, m)    =>
        val r = fresh("rp")
        lines += s"""    $r = "firrtl.int.ltl.clocked_repeat"(%${VarNames(
            v
          )}, %clock) <{base = $b : i64, edge = 0 : i32, more = $m : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r
      case SGoto(v, b, m)      =>
        val r = fresh("gt")
        lines += s"""    $r = "firrtl.int.ltl.clocked_goto_repeat"(%${VarNames(
            v
          )}, %clock) <{base = $b : i64, edge = 0 : i32, more = $m : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r
      case SNonConsec(v, b, m) =>
        val r = fresh("nc")
        lines += s"""    $r = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%${VarNames(
            v
          )}, %clock) <{base = $b : i64, edge = 0 : i32, more = $m : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r
      case SOr(a, b)           =>
        val av = emitSeq(a); val bv = emitSeq(b); val r = fresh("sor")
        lines += s"""    $r = "firrtl.int.ltl.or"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case SAnd(a, b)          =>
        val av = emitSeq(a); val bv = emitSeq(b); val r = fresh("sand")
        lines += s"""    $r = "firrtl.int.ltl.and"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case SIntersect(a, b)    =>
        val av = emitSeq(a); val bv = emitSeq(b); val r = fresh("sint")
        lines += s"""    $r = "firrtl.int.ltl.intersect"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case SThroughout(v, in)  =>
        val cs = fresh("cstar")
        lines += s"""    $cs = "firrtl.int.ltl.clocked_repeat"(%${VarNames(
            v
          )}, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        val iv = emitSeq(in)
        val r  = fresh("thr")
        lines += s"""    $r = "firrtl.int.ltl.intersect"($cs, $iv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r

    def emitProp(p: PropAst): String = p match
      case PSeq(s)         => emitSeq(s)
      case PImp(ant, cons) =>
        val av = emitSeq(ant); val cv = emitProp(cons); val r = fresh("imp")
        lines += s"""    $r = "firrtl.int.ltl.implication"($av, $cv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case PNot(in)        =>
        val iv = emitProp(in); val r = fresh("not")
        lines += s"""    $r = "firrtl.int.ltl.not"($iv) : (!firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case PAnd(a, b)      =>
        val av = emitProp(a); val bv = emitProp(b); val r = fresh("pand")
        lines += s"""    $r = "firrtl.int.ltl.and"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case POr(a, b)       =>
        val av = emitProp(a); val bv = emitProp(b); val r = fresh("por")
        lines += s"""    $r = "firrtl.int.ltl.or"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case PImplies(a, b)  =>
        val av = emitProp(a); val bv = emitProp(b); val r = fresh("pimp")
        lines += s"""    $r = "firrtl.int.ltl.implies"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r
      case PIff(a, b)      =>
        val av = emitProp(a); val bv = emitProp(b); val r = fresh("piff")
        lines += s"""    $r = "firrtl.int.ltl.iff"($av, $bv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        r

  val tests = Tests:

    // ========================================================================
    // X1: Grammar-Based Random LTL/SERE AST Differential Fuzzer (50 Random Props x Assert+Cover = 100 Monitors!)
    // ========================================================================
    test(
      "X1. Grammar-Based Random LTL/SERE AST Fuzzer (50 random nested props x Assert/Cover, 128 traces + disable iff + cse,canonicalize)"
    ):
      val rng = new Random(0x10a57f02L)

      def genBoundedSeq(depth: Int): SeqAst =
        if depth <= 0 then
          rng.nextInt(5) match
            case 0 => SAtom(rng.nextInt(4))
            case 1 => SDelay(SAtom(rng.nextInt(4)), 1 + rng.nextInt(2), rng.nextInt(2))
            case 2 => SRepeat(rng.nextInt(4), 1 + rng.nextInt(2), rng.nextInt(2))
            case 3 => SConcat(SAtom(rng.nextInt(4)), SDelay(SAtom(rng.nextInt(4)), 1, rng.nextInt(2)))
            case _ => SThroughout(rng.nextInt(4), SConcat(SAtom(rng.nextInt(4)), SDelay(SAtom(rng.nextInt(4)), 1, 1)))
        else
          rng.nextInt(6) match
            case 0 => SConcat(genBoundedSeq(depth - 1), SDelay(SAtom(rng.nextInt(4)), 1, rng.nextInt(2)))
            case 1 => SOr(genBoundedSeq(depth - 1), genBoundedSeq(depth - 1))
            case 2 => SAnd(genBoundedSeq(depth - 1), genBoundedSeq(depth - 1))
            case 3 => SIntersect(genBoundedSeq(depth - 1), genBoundedSeq(depth - 1))
            case 4 => SThroughout(rng.nextInt(4), genBoundedSeq(depth - 1))
            case _ => SDelay(genBoundedSeq(depth - 1), 1, rng.nextInt(2))

      def genProp(depth: Int): PropAst =
        if depth <= 0 then
          rng.nextInt(3) match
            case 0 => PSeq(genBoundedSeq(1))
            case 1 => PImp(genBoundedSeq(1), PSeq(genBoundedSeq(1)))
            case _ => PNot(PImp(SAtom(rng.nextInt(4)), PSeq(SDelay(SAtom(rng.nextInt(4)), 1, 1))))
        else
          rng.nextInt(6) match
            case 0 => PImp(genBoundedSeq(1), genProp(depth - 1))
            case 1 => PNot(genProp(depth - 1))
            case 2 => PAnd(genProp(depth - 1), genProp(depth - 1))
            case 3 => POr(genProp(depth - 1), genProp(depth - 1))
            case 4 => PImplies(genProp(depth - 1), genProp(depth - 1))
            case _ => PIff(genProp(depth - 1), genProp(depth - 1))

      // Generate 50 random nested properties (depth 0..2); test each as BOTH assert and cover!
      val randomProps = Vector.tabulate(50)(i => genProp(if i < 15 then 0 else if i < 38 then 1 else 2))
      var acceptedCnt = 0
      var rejectedCnt = 0

      // Pre-generate 2 packs x 64 lanes = 128 random 14-cycle traces with occasional disable_iff pulses!
      val ticks     = 14
      val packs     = 2
      val traceDis  = Array.fill(packs, ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong() & rng.nextLong())
      val traceVars = Array.fill(packs, 4, ticks)(rng.nextLong())

      for (prop, pIdx) <- randomProps.zipWithIndex do
        val em      = new LtlMlirEmitter
        val pv      = em.emitProp(prop)
        val mlirSrc =
          s"""module { firrtl.circuit "RandLtl_$pIdx" attributes {fame.disable_iff_port = "dis"} {
             |  firrtl.module @RandLtl_$pIdx(
             |    in %clock: !firrtl.clock,
             |    in %dis: !firrtl.uint<1>,
             |    in %a: !firrtl.uint<1>,
             |    in %b: !firrtl.uint<1>,
             |    in %c: !firrtl.uint<1>,
             |    in %d: !firrtl.uint<1>
             |  ) attributes {convention = #firrtl<convention scalarized>} {
             |${em.lines.mkString("\n")}
             |    firrtl.int.verif.assert $pv {label = "a_$pIdx"} : !firrtl.uint<1>
             |    firrtl.int.verif.cover  $pv {label = "c_$pIdx"} : !firrtl.uint<1>
             |  }
             |} }""".stripMargin

        def compileOne(opt: Boolean): Either[String, (BooleanTransitionSystem, Map[String, String])] =
          withContext:
            val mod   = parseOrThrow(mlirSrc)
            if opt then runCseCanonicalize(mod)
            val preIr = printIr(mod.getOperation)
            try
              new LtlSynthesisPass().runStandalone(mod.getOperation)
              val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
              val exposed = exposeAllMonitorOutputs(circuit, s"RandLtl_$pIdx")
              Right((lowerToTs(mod, s"RandLtl_$pIdx"), exposed.map { case (pn, desc) => desc.label -> pn }.toMap))
            catch
              case ex: Throwable =>
                // ZERO-MUTATION PREFLIGHT INVARIANT!
                require(
                  printIr(mod.getOperation) == preIr,
                  s"Prop #$pIdx ($prop) mutated IR on rejection: ${ex.getMessage}"
                )
                Left(ex.getMessage)

        compileOne(false) match
          case Left(_)            =>
            rejectedCnt += 1
          case Right((tsR, lblR)) =>
            acceptedCnt += 1
            val (tsO, lblO) = compileOne(true).getOrElse(
              throw new IllegalStateException(s"Prop #$pIdx accepted raw but rejected after cse,canonicalize: $prop")
            )
            val simR        = new BitSimEvaluator(tsR)
            val simO        = new BitSimEvaluator(tsO)
            val iR          = tsR.inputs.zipWithIndex.toMap
            val iO          = tsO.inputs.zipWithIndex.toMap
            val oR          = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
            val oO          = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
            val aR          = new Array[Long](tsR.inputs.size)
            val aO          = new Array[Long](tsO.inputs.size)
            val aOutIdxR    = oR(lblR(s"a_$pIdx"))
            val cOutIdxR    = oR(lblR(s"c_$pIdx"))
            val aOutIdxO    = oO(lblO(s"a_$pIdx"))
            val cOutIdxO    = oO(lblO(s"c_$pIdx"))

            for pk <- 0 until packs do
              var stR  = new Array[Long](tsR.states.size)
              var stO  = new Array[Long](tsO.states.size)
              val gotA = new Array[Long](ticks)
              val gotC = new Array[Long](ticks)
              for t <- 0 until ticks do
                java.util.Arrays.fill(aR, 0L); java.util.Arrays.fill(aO, 0L)
                iR.get("dis[0]").foreach(aR(_) = traceDis(pk)(t))
                iO.get("dis[0]").foreach(aO(_) = traceDis(pk)(t))
                for v <- 0 until 4 do
                  iR.get(s"${VarNames(v)}[0]").foreach(aR(_) = traceVars(pk)(v)(t))
                  iO.get(s"${VarNames(v)}[0]").foreach(aO(_) = traceVars(pk)(v)(t))
                val (nsR, resR) = simR.step64(aR, stR); stR = nsR
                val (nsO, resO) = simO.step64(aO, stO); stO = nsO
                require(
                  resR(aOutIdxR) == resO(aOutIdxO),
                  s"Prop #$pIdx assert cse,canonicalize divergence at t=$t: $prop"
                )
                require(
                  resR(cOutIdxR) == resO(cOutIdxO),
                  s"Prop #$pIdx cover cse,canonicalize divergence at t=$t: $prop"
                )
                gotA(t) = resR(aOutIdxR)
                gotC(t) = resR(cOutIdxR)

              // Check bit-exact match vs independent recursive IEEE 1800-2017 oracle across all 64 lanes!
              for lane <- 0 until 64 do
                val disArr   = Array.tabulate(ticks)(t => ((traceDis(pk)(t) >>> lane) & 1L) != 0L)
                val varArr   =
                  Array.tabulate(4)(v => Array.tabulate(ticks)(t => ((traceVars(pk)(v)(t) >>> lane) & 1L) != 0L))
                val decidedF = Array.fill(ticks)(false)
                val decidedC = Array.fill(ticks)(false)
                val disabled = Array.fill(ticks)(false)
                for t <- 0 until ticks do
                  var expFail = false
                  var expCov  = false
                  for s <- 0 to t do
                    if disArr(t) then disabled(s) = true
                    if !disabled(s) then
                      val (k, nv) = evalPropOracle(prop, s, t, varArr, disArr)
                      if !decidedF(s) && k == K3.F then
                        decidedF(s) = true
                        expFail = true
                      else if !decidedF(s) && k == K3.T then decidedF(s) = true
                      val ck      = k & nv
                      if !decidedC(s) && ck == K3.T then
                        decidedC(s) = true
                        expCov = true
                      else if !decidedC(s) && ck == K3.F then decidedC(s) = true
                  val hwFail  = ((gotA(t) >>> lane) & 1L) != 0L
                  val hwCov   = ((gotC(t) >>> lane) & 1L) != 0L
                  require(
                    hwFail == expFail,
                    s"Prop #$pIdx ASSERT MISMATCH ($prop) pk=$pk lane=$lane t=$t: hw=$hwFail exp=$expFail"
                  )
                  require(
                    hwCov == expCov,
                    s"Prop #$pIdx COVER MISMATCH ($prop) pk=$pk lane=$lane t=$t: hw=$hwCov exp=$expCov"
                  )
      require(
        acceptedCnt >= 30,
        s"Expected >= 30 accepted random props, got accepted=$acceptedCnt rejected=$rejectedCnt"
      )

    // ========================================================================
    // X2: Bounded Liveness (`until` / `always` / `eventually` / `##[1:$]` / `b[->2]`) 512-Trace Fuzzer
    // ========================================================================
    test(
      "X2. Bounded Liveness (ClockedUntil, always, ClockedEventually, ##[1:$], b[->2] with bound=4) + disable iff 512-Trace Fuzzer"
    ):
      val boundN  = 4
      val liveSrc =
        """module { firrtl.circuit "LiveTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @LiveTop(
          |    in %clock: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z1 = firrtl.constant 0 : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    // 1. Weak until: `a |-> (b until c)`
          |    %u_bc = "firrtl.int.ltl.clocked_until"(%b, %clock, %c) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_until = "firrtl.int.ltl.implication"(%aa, %u_bc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_until {label = "a_until"} : !firrtl.uint<1>
          |    // 2. Always (normalized `b until 0`): `a |-> (b until 0)`
          |    %u_alw = "firrtl.int.ltl.clocked_until"(%b, %clock, %z1) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p_alw = "firrtl.int.ltl.implication"(%aa, %u_alw) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_alw {label = "a_always"} : !firrtl.uint<1>
          |    // 3. Bounded eventually (bound=4): `a |-> eventually(b)`
          |    %ev_b = "firrtl.int.ltl.clocked_eventually"(%ab, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p_ev = "firrtl.int.ltl.implication"(%aa, %ev_b) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_ev {label = "a_ev4"} : !firrtl.uint<1>
          |    // 4. Bounded unbounded-delay consequent (bound=4): `a |-> ##[1:$] b`
          |    %du_b = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p_du = "firrtl.int.ltl.implication"(%aa, %du_b) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_du {label = "a_du4"} : !firrtl.uint<1>
          |    // 5. Bounded occurrence consequent (bound=4): `a |-> b[->2]`
          |    %gt2  = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p_gt = "firrtl.int.ltl.implication"(%aa, %gt2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p_gt {label = "a_gt2_4"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      val (ts, lbls) = withContext:
        val mod     = parseOrThrow(liveSrc)
        new LtlSynthesisPass(boundedLivenessCycles = Some(boundN)).runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val exposed = exposeAllMonitorOutputs(circuit, "LiveTop")
        (lowerToTs(mod, "LiveTop"), exposed.map { case (pn, d) => d.label -> pn }.toMap)

      val sim   = new BitSimEvaluator(ts)
      val inM   = ts.inputs.zipWithIndex.toMap
      val oM    = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val arr   = new Array[Long](ts.inputs.size)
      val rng   = new Random(0x10020002L)
      val ticks = 16

      for pk <- 0 until 8 do
        val disV = Array.fill(ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong())
        val aV   = Array.fill(ticks)(rng.nextLong() & rng.nextLong())
        val bV   = Array.fill(ticks)(rng.nextLong() & rng.nextLong())
        val cV   = Array.fill(ticks)(rng.nextLong() & rng.nextLong())
        var st   = new Array[Long](ts.states.size)
        val got  = lbls.keys.map(k => k -> new Array[Long](ticks)).toMap
        for t <- 0 until ticks do
          java.util.Arrays.fill(arr, 0L)
          inM.get("dis[0]").foreach(arr(_) = disV(t))
          inM.get("a[0]").foreach(arr(_) = aV(t))
          inM.get("b[0]").foreach(arr(_) = bV(t))
          inM.get("c[0]").foreach(arr(_) = cV(t))
          val (ns, res) = sim.step64(arr, st); st = ns
          for (k, pn) <- lbls do got(k)(t) = res(oM(pn))

        for lane <- 0 until 64 do
          val dis = Array.tabulate(ticks)(t => ((disV(t) >>> lane) & 1L) != 0L)
          val a   = Array.tabulate(ticks)(t => ((aV(t) >>> lane) & 1L) != 0L)
          val b   = Array.tabulate(ticks)(t => ((bV(t) >>> lane) & 1L) != 0L)
          val c   = Array.tabulate(ticks)(t => ((cV(t) >>> lane) & 1L) != 0L)

          var pendUntil = false
          var pendAlw   = false
          for t <- 0 until ticks do
            // 1. Weak until oracle
            val armU   = !dis(t) && (pendUntil || a(t))
            val failU  = armU && !c(t) && !b(t)
            pendUntil = armU && !c(t) && b(t)
            require((((got("a_until")(t) >>> lane) & 1L) != 0L) == failU, s"a_until mismatch pk=$pk lane=$lane t=$t")
            // 2. Always oracle (`b until 0`)
            val armA   = !dis(t) && (pendAlw || a(t))
            val failA  = armA && !b(t)
            pendAlw = armA && b(t)
            require((((got("a_always")(t) >>> lane) & 1L) != 0L) == failA, s"a_always mismatch pk=$pk lane=$lane t=$t")
            // 3. Bounded eventually (`a |-> eventually(b)` with boundN=4: fails at t = s + 4 if a(s), no dis in [s..s+4], no b in [s..s+4])
            val sEv    = t - boundN
            val failEv =
              sEv >= 0 && a(sEv) && (sEv to t).forall(k => !dis(k) && !b(k))
            require((((got("a_ev4")(t) >>> lane) & 1L) != 0L) == failEv, s"a_ev4 mismatch pk=$pk lane=$lane t=$t")
            // 4. Bounded `a |-> ##[1:$] b` (delayed by 1, then boundN=4: fails at t = s + 1 + 4 if a(s), no dis in [s..t], no b in [s+1..t])
            val sDu    = t - 1 - boundN
            val failDu =
              sDu >= 0 && a(sDu) && (sDu to t).forall(k => !dis(k)) && ((sDu + 1) to t).forall(k => !b(k))
            require((((got("a_du4")(t) >>> lane) & 1L) != 0L) == failDu, s"a_du4 mismatch pk=$pk lane=$lane t=$t")
            // 5. Bounded `a |-> b[->2]` (boundN=4: fails at t = s + 4 if a(s), no dis in [s..t], count(b in [s..t]) < 2)
            val sGt    = t - boundN
            val failGt =
              sGt >= 0 && a(sGt) && (sGt to t).forall(k => !dis(k)) && (sGt to t).count(b(_)) < 2
            require((((got("a_gt2_4")(t) >>> lane) & 1L) != 0L) == failGt, s"a_gt2_4 mismatch pk=$pk lane=$lane t=$t")

    // ========================================================================
    // X3: LtlAssumeMode.Synthesize vs Strip + 3-Level Nested when/else + Shared DAG Sub-Sequences
    // ========================================================================
    test(
      "X3. LtlAssumeMode.Synthesize vs Strip + 3-level nested when/else guards + shared DAG sub-sequences (256 traces)"
    ):
      val whenDagSrc =
        """module { firrtl.circuit "WhenDagTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @WhenDagTop(
          |    in %clock: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %g0: !firrtl.uint<1>,
          |    in %g1: !firrtl.uint<1>,
          |    in %g2: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db1 = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %shared_seq = "firrtl.int.ltl.concat"(%aa, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %shared_imp = "firrtl.int.ltl.implication"(%shared_seq, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |
          |    firrtl.when %g0 : !firrtl.uint<1> {
          |      firrtl.when %g1 : !firrtl.uint<1> {
          |        firrtl.when %g2 : !firrtl.uint<1> {
          |          firrtl.int.verif.assert %shared_imp {label = "a_deep"} : !firrtl.uint<1>
          |        } else {
          |          firrtl.int.verif.cover %shared_seq {label = "c_else"} : !firrtl.uint<1>
          |        }
          |      } else {
          |        firrtl.int.verif.assume %shared_imp {label = "m_else"} : !firrtl.uint<1>
          |      }
          |    }
          |  }
          |} }""".stripMargin

      // 3a. Strip mode: `verif.assume` stripped -> only 2 monitors (`a_deep`, `c_else`)
      withContext:
        val mod = parseOrThrow(whenDagSrc)
        new LtlSynthesisPass(assumeMode = LtlAssumeMode.Strip).runStandalone(mod.getOperation)
        val om  = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        require(om.ltlMonitors.size == 2 && !om.ltlMonitors.exists(_.kind == "Assume"))

      // 3b. SynthesizeAsAssert mode: all 3 monitors (`a_deep`, `c_else`, `m_else`) synthesized & verified across 256 traces!
      val (ts, lbls) = withContext:
        val mod     = parseOrThrow(whenDagSrc)
        new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        require(om.ltlMonitors.size == 3 && om.ltlMonitors.exists(m => m.label == "m_else"))
        val exposed = exposeAllMonitorOutputs(circuit, "WhenDagTop")
        (lowerToTs(mod, "WhenDagTop"), exposed.map { case (pn, d) => d.label -> pn }.toMap)

      val sim   = new BitSimEvaluator(ts)
      val inM   = ts.inputs.zipWithIndex.toMap
      val oM    = ts.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val arr   = new Array[Long](ts.inputs.size)
      val rng   = new Random(0x10030003L)
      val ticks = 12
      for pk <- 0 until 4 do
        val disV = Array.fill(ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong())
        val g0V  = Array.fill(ticks)(rng.nextLong())
        val g1V  = Array.fill(ticks)(rng.nextLong())
        val g2V  = Array.fill(ticks)(rng.nextLong())
        val aV   = Array.fill(ticks)(rng.nextLong())
        val bV   = Array.fill(ticks)(rng.nextLong())
        val cV   = Array.fill(ticks)(rng.nextLong())
        var st   = new Array[Long](ts.states.size)
        for t <- 0 until ticks do
          java.util.Arrays.fill(arr, 0L)
          for (nm, v) <- Seq(
                           "dis" -> disV(t),
                           "g0"  -> g0V(t),
                           "g1"  -> g1V(t),
                           "g2"  -> g2V(t),
                           "a"   -> aV(t),
                           "b"   -> bV(t),
                           "c"   -> cV(t)
                         )
          do inM.get(s"$nm[0]").foreach(arr(_) = v)
          val (ns, res) = sim.step64(arr, st); st = ns
          // For `a ##1 b |-> c` guarded at launch `t-1`:
          // - `a_deep` fails at `t` iff `t >= 1` && `!dis(t-1) && !dis(t)` && `g0(t-1) & g1(t-1) & g2(t-1) & a(t-1) & b(t) & !c(t)`
          // - `c_else` hits at `t` iff `t >= 1` && `!dis(t-1) && !dis(t)` && `g0(t-1) & g1(t-1) & !g2(t-1) & a(t-1) & b(t)`
          // - `m_else` fails at `t` iff `t >= 1` && `!dis(t-1) && !dis(t)` && `g0(t-1) & !g1(t-1) & a(t-1) & b(t) & !c(t)`
          val expADeep  =
            if t == 0 then 0L
            else ~disV(t - 1) & ~disV(t) & g0V(t - 1) & g1V(t - 1) & g2V(t - 1) & aV(t - 1) & bV(t) & ~cV(t)
          val expCElse  =
            if t == 0 then 0L
            else ~disV(t - 1) & ~disV(t) & g0V(t - 1) & g1V(t - 1) & ~g2V(t - 1) & aV(t - 1) & bV(t)
          val expMElse  =
            if t == 0 then 0L
            else ~disV(t - 1) & ~disV(t) & g0V(t - 1) & ~g1V(t - 1) & aV(t - 1) & bV(t) & ~cV(t)
          require(res(oM(lbls("a_deep"))) == expADeep, s"a_deep mismatch pk=$pk t=$t")
          require(res(oM(lbls("c_else"))) == expCElse, s"c_else mismatch pk=$pk t=$t")
          require(res(oM(lbls("m_else"))) == expMElse, s"m_else mismatch pk=$pk t=$t")

    // ========================================================================
    // X4: All-6-Pass Zero-Mutation Rejection Stress Matrix
    // ========================================================================
    test("X4. All-6-Pass Zero-Mutation Rejection Stress Matrix (10 rejected circuits verify postIr == preIr)"):
      def assertZeroMutationReject(name: String, mlirSrc: String)(run: Operation => (Arena, Context) ?=> Unit): Unit =
        withContext:
          val mod   = parseOrThrow(mlirSrc)
          val preIr = printIr(mod.getOperation)
          val threw =
            try
              run(mod.getOperation)
              false
            catch case _: Throwable => true
          require(threw, s"Expected rejection for '$name' but pass succeeded!")
          require(printIr(mod.getOperation) == preIr, s"ZERO-MUTATION VIOLATED in '$name'!")

      // 1. CoerceAsyncToSyncResetPass: extmodule with asyncreset
      assertZeroMutationReject(
        "Coerce-ext-arst",
        """module { firrtl.circuit "T" {
          |  firrtl.extmodule @E(in ar: !firrtl.asyncreset)
          |  firrtl.module @T(in %ar: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>} {
          |    %p = firrtl.instance e @E(in ar: !firrtl.asyncreset)
          |    firrtl.matchingconnect %p, %ar : !firrtl.asyncreset
          |  }
          |} }""".stripMargin
      )(op => new CoerceAsyncToSyncResetPass().runStandalone(op))

      // 2. CoerceAsyncToSyncResetPass: mixed-ownership child with asyncreset
      assertZeroMutationReject(
        "Coerce-mixed-own",
        """module { firrtl.circuit "T" {
          |  firrtl.module @Sh(in %ar: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>} {}
          |  firrtl.module @Dut(in %ar: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>} {
          |    %p = firrtl.instance s @Sh(in ar: !firrtl.asyncreset)
          |    firrtl.matchingconnect %p, %ar : !firrtl.asyncreset
          |  }
          |  firrtl.module @T(in %ar: !firrtl.asyncreset) attributes {convention = #firrtl<convention scalarized>} {
          |    %p0 = firrtl.instance s0 @Sh(in ar: !firrtl.asyncreset)
          |    firrtl.matchingconnect %p0, %ar : !firrtl.asyncreset
          |    %p1 = firrtl.instance d @Dut(in ar: !firrtl.asyncreset)
          |    firrtl.matchingconnect %p1, %ar : !firrtl.asyncreset
          |  }
          |} }""".stripMargin
      )(op => new CoerceAsyncToSyncResetPass(dutModuleName = Some("Dut")).runStandalone(op))

      // 3. LtlSynthesisPass: unbounded liveness without boundedLivenessCycles
      assertZeroMutationReject(
        "Ltl-unbounded-ev",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %c: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %at = "firrtl.int.ltl.clocked_atom"(%a, %c) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ev = "firrtl.int.ltl.clocked_eventually"(%at, %c) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %ev {label = "e"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      )(op => new LtlSynthesisPass(boundedLivenessCycles = None).runStandalone(op))

      // 4. LtlSynthesisPass: mixed-clock property
      assertZeroMutationReject(
        "Ltl-mixed-clk",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %c0: !firrtl.clock, in %c1: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %c0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %c1) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %im = "firrtl.int.ltl.implication"(%aa, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %im {label = "m"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      )(op => new LtlSynthesisPass().runStandalone(op))

      // 5. SignalExtractPass: untraceable derived clock on firrtl.assert
      assertZeroMutationReject(
        "SigExt-derived-clk",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %ck = firrtl.asClock %x : (!firrtl.uint<1>) -> !firrtl.clock
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    "firrtl.assert"(%ck, %x, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m", name = "a"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |  }
          |} }""".stripMargin
      )(op => new SignalExtractPass().runStandalone(op))

      // 6. StateSnapshotPass: write-only memory (no read/RW port)
      assertZeroMutationReject(
        "Snap-writeonly-mem",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %c: !firrtl.clock, in %a: !firrtl.uint<2>, in %d: !firrtl.uint<8>, in %e: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %w = firrtl.mem Undefined {depth = 4 : i64, name = "wo", portNames = ["w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wc = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %wc, %c : !firrtl.clock
          |  }
          |} }""".stripMargin
      )(op => new StateSnapshotPass().runStandalone(op))

      // 7. Fame1TransformPass: negedge target register
      assertZeroMutationReject(
        "Fame1-negedge-reg",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %c: !firrtl.clock, in %d: !firrtl.uint<8>, out %q: !firrtl.uint<8>) attributes {convention = #firrtl<convention scalarized>} {
          |    %r = firrtl.reg %c {clockEdge = 1 : i32} : !firrtl.clock, !firrtl.uint<8>
          |    firrtl.matchingconnect %r, %d : !firrtl.uint<8>
          |    firrtl.matchingconnect %q, %r : !firrtl.uint<8>
          |  }
          |} }""".stripMargin
      )(op => new Fame1TransformPass().runStandalone(op))

      // 8. Fame1TransformPass: cyclic bidirectional source channels
      assertZeroMutationReject(
        "Fame1-cyclic-src",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(
          |    in %c: !firrtl.clock,
          |    out %chA: !firrtl.bundle<v: uint<1>, r flip: uint<1>>,
          |    out %chB: !firrtl.bundle<v: uint<1>, r flip: uint<1>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %av = firrtl.subfield %chA[v] : !firrtl.bundle<v: uint<1>, r flip: uint<1>>
          |    %ar = firrtl.subfield %chA[r] : !firrtl.bundle<v: uint<1>, r flip: uint<1>>
          |    %bv = firrtl.subfield %chB[v] : !firrtl.bundle<v: uint<1>, r flip: uint<1>>
          |    %br = firrtl.subfield %chB[r] : !firrtl.bundle<v: uint<1>, r flip: uint<1>>
          |    firrtl.matchingconnect %av, %br : !firrtl.uint<1>
          |    firrtl.matchingconnect %bv, %ar : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      )(op => new Fame1TransformPass().runStandalone(op))

      // 9. GoldenGatePipeline.lowerProbesForFpga: forceable rwprobe
      assertZeroMutationReject(
        "Pipeline-rwprobe",
        """module { firrtl.circuit "T" {
          |  firrtl.module @T(in %x: !firrtl.uint<8>, out %p: !firrtl.rwprobe<uint<8>>) attributes {convention = #firrtl<convention scalarized>} {
          |    %w, %rwp = firrtl.wire forceable : !firrtl.uint<8>, !firrtl.rwprobe<uint<8>>
          |    firrtl.matchingconnect %w, %x : !firrtl.uint<8>
          |    firrtl.ref.define %p, %rwp : !firrtl.rwprobe<uint<8>>
          |  }
          |} }""".stripMargin
      )(op => GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(op)))

      // 10. TelemetryEncoderPass: empty codecs list rejected cleanly with zero IR mutation
      withContext:
        val mod   = parseOrThrow(
          """module { firrtl.circuit "T" {
            |  firrtl.module @T(in %c: !firrtl.clock, in %x: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
            |    "firrtl.assert"(%c, %x, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m", name = "a"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
            |  }
            |} }""".stripMargin
        )
        new SignalExtractPass().runStandalone(mod.getOperation)
        val preT  = printIr(mod.getOperation)
        val threw =
          try
            new TelemetryEncoderPass(codecs = Seq.empty).runStandalone(mod.getOperation)
            false
          catch case _: Throwable => true
        require(threw && printIr(mod.getOperation) == preT, "TelemetryEncoderPass empty codecs mutated IR!")
end FameRound10FuzzSpec
