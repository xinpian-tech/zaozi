// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, InstanceGraph}
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.{BitSimEvaluator, BooleanTransitionSystem, CirctHwIrExtractor}
import me.jiuyang.zaozi.ltltpe.{ClockEvent, Property, Sequence}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, FirrtlDirection, given}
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
import upickle.default.read
import utest.{eventually as _, *}

import java.lang.foreign.Arena

case class DslFuzzParam(seed: Long, count: Int) extends Parameter
given upickle.default.ReadWriter[DslFuzzParam] = upickle.default.macroRW

class DslLayers(p: DslFuzzParam) extends LayerInterface(p):
  def layers = Seq(Layer("Verification"))

class DslIO(p: DslFuzzParam) extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val a     = Flipped(Bool())
  val b     = Flipped(Bool())
  val c     = Flipped(Bool())
  val d     = Flipped(Bool())
  val en    = Flipped(Bool())
  val y     = Aligned(Bool())

class DslProbe(p: DslFuzzParam) extends DVBundle[DslFuzzParam, DslLayers](p)

/** Round-3 pure-Scala adversarial differential & invariant fuzz suite targeting:
  *   - A1: Random real `SVAApi` Scala DSL AST generator -> `cse,canonicalize` -> `LtlSynthesisPass` vs independent
  *     causal 3-valued IEEE 1800-2017 oracle;
  *   - A2: Multi-clock `Fame1TransformPass` stall-invariance differential fuzzer (2 clock domains, cross-domain
  *     combinational dependencies, dual `TelemetrySlot`s, 20 random tick & stall schedules);
  *   - A3: `StateSnapshotPass` adversarial Freeze-Mode Drain & Restore fuzzer (`when`-nested mem connects, `1R+1RW`
  *     dual-port mem, multi-clock `firrtl.mem` + `Fame1TransformPass(enableIcap=true)` BUFGCTRL check, and write-only
  *     zero-mutation preflight);
  *   - A4: `TelemetryEncoderPass` bit-exact 64-bit flit decoder fuzzer (`ZeroSkipRleCodec` & `SparseChunkCodec`,
  *     Ready-Valid stability, exact event/print reconstruction, and overflow flag verification);
  *   - A5: High-volume edge-case SERE/LTL stress fuzzer (nullable repeats, `implies`/`iff` with sequence LHS,
  *     `goto`/`nonconsec` repeats, `intersect` with empty-matchable branches).
  */
object FameAdversarialFuzzSpec extends TestSuite:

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
      throw new IllegalArgumentException(s"Failed to parse MLIR FIRRTL:\n$src")
    mod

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
      if pipeErr.nonEmpty then throw new IllegalStateException(s"cse,canonicalize pipeline error: $pipeErr")
      if pm.runOnOp(mod.getOperation).failed then throw new IllegalStateException("cse,canonicalize pipeline failed")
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
      require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "advfuzz.fir").succeeded, "firtool lowFIRRTLToHW failed")
      if pm.runOnOp(mod.getOperation).failed then
        throw new IllegalStateException("lowerToTs FIRRTL->HW lowering failed")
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

  // ==========================================================================
  // Independent Causal 3-Valued IEEE 1800-2017 Oracle (shared by A1 & A5)
  // ==========================================================================
  private enum SvaSeq:
    case Atom(idx: Int) // 0=a, 1=b, 2=c, 3=d
    case Const(v: Boolean)
    case NotAtom(idx: Int)
    case Fusion(l: SvaSeq, r: SvaSeq)
    case Delay(l: SvaSeq, d: Int, extra: Int, r: SvaSeq)
    case LeadDelay(d: Int, extra: Int, s: SvaSeq)
    case Repeat(s: SvaSeq, base: Int, extra: Int)
    case Goto(idx: Int, base: Int, extra: Int)
    case NonConsec(idx: Int, base: Int, extra: Int)
    case And(l: SvaSeq, r: SvaSeq)
    case Or(l: SvaSeq, r: SvaSeq)
    case Intersect(l: SvaSeq, r: SvaSeq)
    case Throughout(idx: Int, s: SvaSeq)

  private enum SvaProp:
    case SeqP(s: SvaSeq)
    case Not(p: SvaProp)
    case And(l: SvaProp, r: SvaProp)
    case Or(l: SvaProp, r: SvaProp)
    case Implication(ant: SvaSeq, cons: SvaProp, nonOverlap: Boolean)
    case Implies(l: SvaProp, r: SvaProp)
    case Iff(l: SvaProp, r: SvaProp)

  private enum Tri:
    case T, F, U

  private def triNot(x: Tri): Tri = x match
    case Tri.T => Tri.F
    case Tri.F => Tri.T
    case Tri.U => Tri.U

  private def triAnd(a: Tri, b: Tri): Tri = (a, b) match
    case (Tri.F, _) | (_, Tri.F) => Tri.F
    case (Tri.T, Tri.T)          => Tri.T
    case _                       => Tri.U

  private def triOr(a: Tri, b: Tri): Tri = (a, b) match
    case (Tri.T, _) | (_, Tri.T) => Tri.T
    case (Tri.F, Tri.F)          => Tri.F
    case _                       => Tri.U

  private def seqAdmitsEmpty(s: SvaSeq): Boolean = s match
    case SvaSeq.Atom(_) | SvaSeq.Const(_) | SvaSeq.NotAtom(_) => false
    case SvaSeq.Fusion(l, r)                                  => seqAdmitsEmpty(l) && seqAdmitsEmpty(r)
    case SvaSeq.Delay(l, d, _, r)                             => d == 0 && seqAdmitsEmpty(l) && seqAdmitsEmpty(r)
    case SvaSeq.LeadDelay(d, _, x)                            => d == 0 && seqAdmitsEmpty(x)
    case SvaSeq.Repeat(x, b, _)                               => b == 0 || seqAdmitsEmpty(x)
    case SvaSeq.Goto(_, b, _)                                 => b == 0
    case SvaSeq.NonConsec(_, b, _)                            => b == 0
    case SvaSeq.And(l, r)                                     => seqAdmitsEmpty(l) && seqAdmitsEmpty(r)
    case SvaSeq.Or(l, r)                                      => seqAdmitsEmpty(l) || seqAdmitsEmpty(r)
    case SvaSeq.Intersect(l, r)                               => seqAdmitsEmpty(l) && seqAdmitsEmpty(r)
    case SvaSeq.Throughout(_, x)                              => seqAdmitsEmpty(x)

  private def seqMatchEnds(
    s:       SvaSeq,
    start:   Int,
    trace:   (Int, Int) => Boolean,
    horizon: Int,
    wildGtT: Int
  ): Set[Int] =
    def atomOk(idx:    Int, t: Int): Boolean = t >= 0 && t < horizon && (t > wildGtT || trace(idx, t))
    def notAtomOk(idx: Int, t: Int): Boolean = t >= 0 && t < horizon && (t > wildGtT || !trace(idx, t))
    s match
      case SvaSeq.Atom(idx)             =>
        if atomOk(idx, start) then Set(start) else Set.empty
      case SvaSeq.NotAtom(idx)          =>
        if notAtomOk(idx, start) then Set(start) else Set.empty
      case SvaSeq.Const(v)              =>
        if start >= 0 && start < horizon && (v || start > wildGtT) then Set(start) else Set.empty
      case SvaSeq.Fusion(l, r)          =>
        val out = mutable.HashSet.empty[Int]
        for el <- seqMatchEnds(l, start, trace, horizon, wildGtT) do
          val ns = if el == start - 1 then start else el
          for er <- seqMatchEnds(r, ns, trace, horizon, wildGtT) do out += (if er == ns - 1 then el else er)
        out.toSet
      case SvaSeq.Delay(l, d, ex, r)    =>
        val out = mutable.HashSet.empty[Int]
        for el <- seqMatchEnds(l, start, trace, horizon, wildGtT) do
          for k <- d to (d + ex) do
            val ns = el + k
            if el == start - 1 && k == 0 then
              if seqAdmitsEmpty(r) then out += (start - 1)
            else if ns >= start && ns <= horizon then
              for er <- seqMatchEnds(r, ns, trace, horizon, wildGtT) do
                if er == ns - 1 then
                  if k == 0 then out += el
                  else if ns - 1 >= start && ns - 1 < horizon then out += (ns - 1)
                else out += er
        out.toSet
      case SvaSeq.LeadDelay(d, ex, x)   =>
        val out = mutable.HashSet.empty[Int]
        for k <- d to (d + ex) do
          val ns = start + k
          if ns <= horizon then
            for er <- seqMatchEnds(x, ns, trace, horizon, wildGtT) do
              if er == ns - 1 then
                if k == 0 then out += (start - 1)
                else if start + k - 1 < horizon then out += (start + k - 1)
              else out += er
        out.toSet
      case SvaSeq.Repeat(x, b, ex)      =>
        val out = mutable.HashSet.empty[Int]
        var cur = Set(start - 1)
        for rep <- 0 to (b + ex) do
          if rep >= b then out ++= cur
          if rep < b + ex then
            val nxt = mutable.HashSet.empty[Int]
            for e <- cur do
              val ns = e + 1
              if ns <= horizon then
                for e2 <- seqMatchEnds(x, ns, trace, horizon, wildGtT) do nxt += (if e2 == ns - 1 then e else e2)
            cur = nxt.toSet
        out.toSet
      case SvaSeq.Goto(idx, b, ex)      =>
        val out = mutable.HashSet.empty[Int]
        if b == 0 then out += (start - 1)
        def dfs(t: Int, cnt: Int): Unit =
          if t < horizon then
            if atomOk(idx, t) then
              val nc = cnt + 1
              if nc >= b && nc <= b + ex then out += t
              if nc < b + ex then dfs(t + 1, nc)
            if t > wildGtT || !trace(idx, t) then dfs(t + 1, cnt)
        if b + ex > 0 then dfs(start, 0)
        out.toSet
      case SvaSeq.NonConsec(idx, b, ex) =>
        val out = mutable.HashSet.empty[Int]
        if b == 0 then
          out += (start - 1)
          var t = start
          while t < horizon && (t > wildGtT || !trace(idx, t)) do
            out += t
            t += 1
        def dfs(t: Int, cnt: Int): Unit =
          if t < horizon then
            if atomOk(idx, t) then
              val nc = cnt + 1
              if nc >= b && nc <= b + ex then out += t
              if nc < b + ex then dfs(t + 1, nc)
            if t > wildGtT || !trace(idx, t) then
              if cnt >= b && cnt <= b + ex && cnt > 0 then out += t
              dfs(t + 1, cnt)
        if b + ex > 0 then dfs(start, 0)
        out.toSet
      case SvaSeq.And(l, r)             =>
        val ls  = seqMatchEnds(l, start, trace, horizon, wildGtT)
        val rs  = seqMatchEnds(r, start, trace, horizon, wildGtT)
        val out = mutable.HashSet.empty[Int]
        for el <- ls; er <- rs do out += math.max(el, er)
        out.toSet
      case SvaSeq.Or(l, r)              =>
        seqMatchEnds(l, start, trace, horizon, wildGtT) ++ seqMatchEnds(r, start, trace, horizon, wildGtT)
      case SvaSeq.Intersect(l, r)       =>
        seqMatchEnds(l, start, trace, horizon, wildGtT).intersect(seqMatchEnds(r, start, trace, horizon, wildGtT))
      case SvaSeq.Throughout(idx, x)    =>
        seqMatchEnds(x, start, trace, horizon, wildGtT).filter { e =>
          if e < start then true
          else (start to e).forall(t => atomOk(idx, t))
        }

  /** Causal 3-valued evaluation WITH IEEE 1800-2017 §16.14.8 non-vacuity tracking:
    *   - `truth`: Kleene truth value (`T` = holds, `F` = fails, `U` = undecided by `obsT`)
    *   - `nonVac`: whether the evaluation is non-vacuous (`T` = definitely non-vacuous, `F` = definitely vacuous, `U` =
    *     undecided by `obsT`)
    */
  private def evalPropCausal(
    p:       SvaProp,
    start:   Int,
    obsT:    Int,
    trace:   (Int, Int) => Boolean,
    horizon: Int
  ): (Tri, Tri) = p match
    case SvaProp.SeqP(s)                            =>
      val defEnds = seqMatchEnds(s, start, trace, horizon, wildGtT = obsT).filter(_ <= obsT)
      if defEnds.nonEmpty then (Tri.T, Tri.T)
      else
        val posEnds = seqMatchEnds(s, start, trace, horizon, wildGtT = obsT)
        if posEnds.isEmpty then (Tri.F, Tri.T) else (Tri.U, Tri.T)
    case SvaProp.Not(inner)                         =>
      val (v, nv) = evalPropCausal(inner, start, obsT, trace, horizon)
      (triNot(v), nv)
    case SvaProp.And(l, r)                          =>
      val (lv, lnv) = evalPropCausal(l, start, obsT, trace, horizon)
      val (rv, rnv) = evalPropCausal(r, start, obsT, trace, horizon)
      (triAnd(lv, rv), triOr(lnv, rnv))
    case SvaProp.Or(l, r)                           =>
      val (lv, lnv) = evalPropCausal(l, start, obsT, trace, horizon)
      val (rv, rnv) = evalPropCausal(r, start, obsT, trace, horizon)
      (triOr(lv, rv), triOr(lnv, rnv))
    case SvaProp.Implication(ant, cons, nonOverlap) =>
      val defAntEnds = seqMatchEnds(ant, start, trace, horizon, wildGtT = obsT).filter(_ <= obsT)
      val posAntEnds = seqMatchEnds(ant, start, trace, horizon, wildGtT = obsT)
      var anyFail    = false
      var anyUndet   = false
      var anyNvTrue  = false
      var anyNvUndet = false
      for e <- defAntEnds do
        val cs = if nonOverlap then e + 1 else math.max(start, e)
        if cs < horizon then
          val (cv, cnv) = evalPropCausal(cons, cs, obsT, trace, horizon)
          cv match
            case Tri.F => anyFail = true
            case Tri.U => anyUndet = true
            case Tri.T => ()
          cnv match
            case Tri.T => anyNvTrue = true
            case Tri.U => anyNvUndet = true
            case Tri.F => ()
        else
          anyUndet = true
          anyNvUndet = true
      val futureAnt  = posAntEnds.exists(_ > obsT)
      val truth      =
        if anyFail then Tri.F
        else if anyUndet || futureAnt then Tri.U
        else Tri.T
      val nonVac     =
        if anyNvTrue then Tri.T
        else if anyNvUndet || futureAnt then Tri.U
        else Tri.F
      (truth, nonVac)
    case SvaProp.Implies(l, r)                      =>
      val (lv, _)   = evalPropCausal(l, start, obsT, trace, horizon)
      val (rv, rnv) = evalPropCausal(r, start, obsT, trace, horizon)
      // IEEE 1800-2017 §16.14.8(z): `p1 implies p2` is non-vacuous iff `p1` holds AND `p2` is non-vacuous
      (triOr(triNot(lv), rv), triAnd(lv, rnv))
    case SvaProp.Iff(l, r)                          =>
      val (lv, lnv) = evalPropCausal(l, start, obsT, trace, horizon)
      val (rv, rnv) = evalPropCausal(r, start, obsT, trace, horizon)
      val truth     = (lv, rv) match
        case (Tri.T, Tri.T) | (Tri.F, Tri.F) => Tri.T
        case (Tri.T, Tri.F) | (Tri.F, Tri.T) => Tri.F
        case _                               => Tri.U
      (truth, triOr(lnv, rnv))

  /** Causal pulse mask (bit `obsT` set iff at least one start `s <= obsT` newly reaches `F` for Assert or non-vacuous
    * `T` for Cover at tick `obsT`).
    */
  private def oraclePulseMask(
    p:         SvaProp,
    isAssert:  Boolean,
    trace:     (Int, Int) => Boolean,
    ticks:     Int,
    enMask:    Int = -1,
    isGuarded: Boolean = false
  ): Int =
    val horizon = ticks + 8
    var mask    = 0
    for s <- 0 until ticks if ((enMask >> s) & 1) != 0 do
      var done = false
      var t    = s
      while t < ticks && !done do
        val (v, nv) = evalPropCausal(p, s, t, trace, horizon)
        if isAssert then
          if v == Tri.F then { mask |= (1 << t); done = true }
          else if v == Tri.T then done = true
        else
          // Match CIRCT ExpandWhens: `when(g) { cover P }` lowers to `cover ((@(clk) g) and P)`, whose
          // sequence operand `g` makes the conjunction non-vacuous whenever `g` holds (IEEE 1800 §16.14.8(a,f))!
          val covOk = if isGuarded then v else triAnd(v, nv)
          if covOk == Tri.T then { mask |= (1 << t); done = true }
          else if covOk == Tri.F then done = true
        t += 1
    mask

  /** Exact structural set of possible match lengths (0 = empty, k >= 1 = k ticks) for a bounded `SvaSeq`. */
  private def seqPossibleLengths(s: SvaSeq): Set[Int] = s match
    case SvaSeq.Atom(_) | SvaSeq.Const(_) | SvaSeq.NotAtom(_) => Set(1)
    case SvaSeq.Fusion(l, r)                                  =>
      for a <- seqPossibleLengths(l) if a >= 1; b <- seqPossibleLengths(r) if b >= 1 yield a + b - 1
    case SvaSeq.Delay(l, d, ex, r)                            =>
      val out = mutable.HashSet.empty[Int]
      for a <- seqPossibleLengths(l); b <- seqPossibleLengths(r); k <- d to (d + ex) do
        if a > 0 && b > 0 then out += (a + k + b - 1)
        else if a == 0 && b > 0 && k >= 1 then out += (k - 1 + b)
        else if a > 0 && b == 0 && k >= 1 then out += (a + k - 1)
        else if a == 0 && b == 0 && k >= 1 then out += (k - 1)
      out.toSet
    case SvaSeq.LeadDelay(d, ex, x)                           =>
      val out = mutable.HashSet.empty[Int]
      for b <- seqPossibleLengths(x); k <- d to (d + ex) do
        if b > 0 then out += (k + b)
        else if k >= 1 then out += k
        else out += 0
      out.toSet
    case SvaSeq.Repeat(x, base, ex)                           =>
      val xl  = seqPossibleLengths(x)
      val out = mutable.HashSet.empty[Int]
      var cur = Set(0)
      for rep <- 0 to (base + ex) do
        if rep >= base then out ++= cur
        if rep < base + ex then cur = for a <- cur; b <- xl yield a + b
      out.toSet
    case SvaSeq.And(l, r)                                     =>
      for a <- seqPossibleLengths(l); b <- seqPossibleLengths(r) yield math.max(a, b)
    case SvaSeq.Or(l, r)                                      =>
      seqPossibleLengths(l) ++ seqPossibleLengths(r)
    case SvaSeq.Intersect(l, r)                               =>
      seqPossibleLengths(l).intersect(seqPossibleLengths(r))
    case SvaSeq.Throughout(_, x)                              =>
      seqPossibleLengths(x)
    case _                                                    => Set(1)

  private def genRandomDslSeq(rng: Random, depth: Int, allowEmpty: Boolean, allowUnbounded: Boolean = false): SvaSeq =
    if depth <= 0 then
      rng.nextInt(4) match
        case 0 | 1 | 2 => SvaSeq.Atom(rng.nextInt(4))
        case _         => SvaSeq.NotAtom(rng.nextInt(4))
    else
      val pick = rng.nextInt(if allowUnbounded then 10 else 8)
      val cand = pick match
        case 0 => SvaSeq.Atom(rng.nextInt(4))
        case 1 => SvaSeq.Fusion(genRandomDslSeq(rng, depth - 1, false), genRandomDslSeq(rng, depth - 1, false))
        case 2 =>
          val d  = rng.nextInt(2) + 1 // 1..2
          val ex = rng.nextInt(2)     // 0..1
          SvaSeq.Delay(genRandomDslSeq(rng, depth - 1, allowEmpty), d, ex, genRandomDslSeq(rng, depth - 1, false))
        case 3 =>
          val base = if allowEmpty then rng.nextInt(2) else 1
          val ex   = rng.nextInt(2)
          SvaSeq.Repeat(genRandomDslSeq(rng, depth - 1, false), base, ex)
        case 4 => SvaSeq.And(genRandomDslSeq(rng, depth - 1, false), genRandomDslSeq(rng, depth - 1, false))
        case 5 => SvaSeq.Or(genRandomDslSeq(rng, depth - 1, allowEmpty), genRandomDslSeq(rng, depth - 1, allowEmpty))
        case 6 =>
          val l = genRandomDslSeq(rng, depth - 1, false)
          val r = genRandomDslSeq(rng, depth - 1, false)
          if seqPossibleLengths(l).intersect(seqPossibleLengths(r)).exists(_ >= 1) then SvaSeq.Intersect(l, r)
          else SvaSeq.And(l, r)
        case 7 =>
          SvaSeq.Throughout(rng.nextInt(4), genRandomDslSeq(rng, depth - 1, false))
        case 8 =>
          val base = if allowEmpty then rng.nextInt(2) else 1
          val ex   = rng.nextInt(2)
          SvaSeq.Goto(rng.nextInt(4), base, ex)
        case _ =>
          val base = if allowEmpty then rng.nextInt(2) else 1
          val ex   = rng.nextInt(2)
          SvaSeq.NonConsec(rng.nextInt(4), base, ex)
      if !allowEmpty && seqAdmitsEmpty(cand) then SvaSeq.Atom(rng.nextInt(4)) else cand

  private def genRandomDslProp(rng: Random, depth: Int): SvaProp =
    if depth <= 0 then SvaProp.SeqP(genRandomDslSeq(rng, 1, allowEmpty = false))
    else
      rng.nextInt(7) match
        case 0 => SvaProp.SeqP(genRandomDslSeq(rng, depth, allowEmpty = false))
        case 1 => SvaProp.Not(genRandomDslProp(rng, depth - 1))
        case 2 => SvaProp.And(genRandomDslProp(rng, depth - 1), genRandomDslProp(rng, depth - 1))
        case 3 => SvaProp.Or(genRandomDslProp(rng, depth - 1), genRandomDslProp(rng, depth - 1))
        case 4 =>
          SvaProp.Implication(
            genRandomDslSeq(rng, 1, allowEmpty = false),
            genRandomDslProp(rng, depth - 1),
            nonOverlap = rng.nextBoolean()
          )
        case 5 =>
          rng.nextInt(3) match
            case 0 =>
              SvaProp.Implies(
                SvaProp.SeqP(genRandomDslSeq(rng, 1, allowEmpty = false)),
                SvaProp.SeqP(genRandomDslSeq(rng, 1, allowEmpty = false))
              )
            case 1 =>
              SvaProp.Implies(
                SvaProp.SeqP(genRandomDslSeq(rng, 1, allowEmpty = false)),
                SvaProp.Implication(
                  SvaSeq.Atom(rng.nextInt(4)),
                  SvaProp.SeqP(SvaSeq.Atom(rng.nextInt(4))),
                  nonOverlap = false
                )
              )
            case _ => SvaProp.Implies(SvaProp.SeqP(SvaSeq.Atom(rng.nextInt(4))), genRandomDslProp(rng, depth - 1))
        case _ => SvaProp.Iff(genRandomDslProp(rng, depth - 1), genRandomDslProp(rng, depth - 1))

  private def genBatchSpecs(seed: Long, count: Int): Vector[(String, Boolean, Boolean, SvaProp)] =
    val rng = new Random(seed)
    Vector.tabulate(count) { i =>
      val isAssert = rng.nextBoolean()
      val gated    = rng.nextInt(4) == 0
      val prop     = genRandomDslProp(rng, depth = 2)
      (s"dsl_${seed}_$i", isAssert, gated, prop)
    }

  private def emitDslSeq(
    s:     SvaSeq,
    atoms: Vector[Referable[Bool]]
  )(
    using Arena,
    Context,
    org.llvm.mlir.scalalib.capi.ir.Block,
    ClockEvent,
    InstanceContext
  ): Sequence = s match
    case SvaSeq.Atom(i)             => atoms(i).S
    case SvaSeq.NotAtom(i)          => (!atoms(i)).S
    case SvaSeq.Const(v)            => (if v then (atoms(0) | !atoms(0)) else (atoms(0) & !atoms(0))).S
    case SvaSeq.Fusion(l, r)        => emitDslSeq(l, atoms) ## emitDslSeq(r, atoms)
    case SvaSeq.Delay(l, d, ex, r)  =>
      val ls = emitDslSeq(l, atoms)
      val rs = emitDslSeq(r, atoms)
      if d == 1 && ex == 0 then ls ### rs
      else ls.##(d, Some(d + ex))(rs)
    case SvaSeq.LeadDelay(d, ex, x) =>
      val xs = emitDslSeq(x, atoms)
      (atoms(0) | !atoms(0)).S.##(d, Some(d + ex))(xs)
    case SvaSeq.Repeat(x, b, ex)    =>
      emitDslSeq(x, atoms).*(b, Some(b + ex))
    case SvaSeq.Goto(i, b, ex)      =>
      atoms(i).S.*->(b, b + ex)
    case SvaSeq.NonConsec(i, b, ex) =>
      atoms(i).S.*=(b, b + ex)
    case SvaSeq.And(l, r)           => emitDslSeq(l, atoms) & emitDslSeq(r, atoms)
    case SvaSeq.Or(l, r)            => emitDslSeq(l, atoms) | emitDslSeq(r, atoms)
    case SvaSeq.Intersect(l, r)     => emitDslSeq(l, atoms) intersect emitDslSeq(r, atoms)
    case SvaSeq.Throughout(i, x)    => atoms(i) throughout emitDslSeq(x, atoms)

  private def emitDslProp(
    p:     SvaProp,
    atoms: Vector[Referable[Bool]]
  )(
    using Arena,
    Context,
    org.llvm.mlir.scalalib.capi.ir.Block,
    ClockEvent,
    InstanceContext
  ): Sequence | Property = p match
    case SvaProp.SeqP(s)                   => emitDslSeq(s, atoms)
    case SvaProp.Not(x)                    =>
      emitDslProp(x, atoms) match
        case s:  Sequence => !s
        case pr: Property => !pr
    case SvaProp.And(l, r)                 =>
      (emitDslProp(l, atoms), emitDslProp(r, atoms)) match
        case (a: Sequence, b: Sequence) => a & b
        case (a: Sequence, b: Property) => a & b
        case (a: Property, b)           => a & b
    case SvaProp.Or(l, r)                  =>
      (emitDslProp(l, atoms), emitDslProp(r, atoms)) match
        case (a: Sequence, b: Sequence) => a | b
        case (a: Sequence, b: Property) => a | b
        case (a: Property, b)           => a | b
    case SvaProp.Implication(ant, c, nonO) =>
      val a = emitDslSeq(ant, atoms)
      val b = emitDslProp(c, atoms)
      if nonO then a |=> b else a |-> b
    case SvaProp.Implies(l, r)             =>
      emitDslProp(l, atoms) match
        case a: Sequence => a implies emitDslProp(r, atoms)
        case a: Property => a implies emitDslProp(r, atoms)
    case SvaProp.Iff(l, r)                 =>
      emitDslProp(l, atoms) match
        case a: Sequence => a iff emitDslProp(r, atoms)
        case a: Property => a iff emitDslProp(r, atoms)

  private def buildDslModule[P <: Parameter, L <: LayerInterface[P], I <: HWInterface[P], D <: DVInterface[P, L]](
    gen:   Generator[P, L, I, D],
    param: P
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
    val circuit                                                    = summon[CircuitApi].op(gen.moduleName(param))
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
      gen.appendModule(param)
    circuit.declareInstantiatedModules()
    circuit.declareLayers()
    mod

  val tests = Tests:

    // ========================================================================
    // A1: Random Real SVAApi Scala DSL End-to-End Differential Fuzzer
    // ========================================================================
    test("A1. Random SVAApi Scala DSL End-to-End Differential Fuzzer (100 random DSL ASTs x 512 traces + cse/canon)"):
      @generator
      object RandomSvaDslDut extends Generator[DslFuzzParam, DslLayers, DslIO, DslProbe]:
        def architecture(p: DslFuzzParam) =
          val io           = summon[Interface[DslIO]]
          given ClockEvent = posedge(io.clock)
          io.y := io.a ^ io.b ^ io.c ^ io.d
          val atoms = Vector(io.a, io.b, io.c, io.d)
          for (lbl, isAssert, gated, prop) <- genBatchSpecs(p.seed, p.count) do
            if gated then
              when(io.en):
                layer("Verification"):
                  if isAssert then Assert(emitDslProp(prop, atoms), lbl)
                  else Cover(emitDslProp(prop, atoms), lbl)
            else if isAssert then Assert(emitDslProp(prop, atoms), lbl)
            else Cover(emitDslProp(prop, atoms), lbl)

      val numBatches = 10
      val perBatch   = 10
      val ticks      = 4
      val numLanes64 = 8 // 8 * 64 = 512 traces per batch (51,200 differential checks!)
      val traceRng   = new Random(0xa1f00001L)

      for batch <- 0 until numBatches do
        val seed  = 0xa100L + batch
        val specs = genBatchSpecs(seed, perBatch)

        def compile(runOpt: Boolean): (BooleanTransitionSystem, Map[String, String]) = withContext:
          val mod     = buildDslModule(RandomSvaDslDut, DslFuzzParam(seed, perBatch))
          new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
          if runOpt then runCseCanonicalize(mod)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topName = FirrtlIrUtils.circuitName(circuit)
          val exposed = exposeAllMonitorOutputs(circuit, topName)
          (lowerToTs(mod, topName), exposed.map { case (pn, d) => d.label -> pn }.toMap)

        val (tsR, lR) = compile(false)
        val (tsO, lO) = compile(true)
        assert(lR.size == perBatch && lO.size == perBatch)
        val simR      = new BitSimEvaluator(tsR)
        val simO      = new BitSimEvaluator(tsO)
        val iR        = tsR.inputs.zipWithIndex.toMap
        val iO        = tsO.inputs.zipWithIndex.toMap
        val oR        = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val oO        = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val aR        = new Array[Long](tsR.inputs.size)
        val aO        = new Array[Long](tsO.inputs.size)

        for pack <- 0 until numLanes64 do
          val aVec = Array.fill(ticks)(traceRng.nextLong())
          val bVec = Array.fill(ticks)(traceRng.nextLong())
          val cVec = Array.fill(ticks)(traceRng.nextLong())
          val dVec = Array.fill(ticks)(traceRng.nextLong())
          val eVec = Array.fill(ticks)(traceRng.nextLong())

          var stR = new Array[Long](tsR.states.size)
          var stO = new Array[Long](tsO.states.size)
          val got = Array.fill(perBatch)(new Array[Long](ticks))

          for t <- 0 until ticks do
            java.util.Arrays.fill(aR, 0L)
            iR.get("a[0]").foreach(aR(_) = aVec(t))
            iR.get("b[0]").foreach(aR(_) = bVec(t))
            iR.get("c[0]").foreach(aR(_) = cVec(t))
            iR.get("d[0]").foreach(aR(_) = dVec(t))
            iR.get("en[0]").foreach(aR(_) = eVec(t))
            val (nsR, resR) = simR.step64(aR, stR); stR = nsR

            java.util.Arrays.fill(aO, 0L)
            iO.get("a[0]").foreach(aO(_) = aVec(t))
            iO.get("b[0]").foreach(aO(_) = bVec(t))
            iO.get("c[0]").foreach(aO(_) = cVec(t))
            iO.get("d[0]").foreach(aO(_) = dVec(t))
            iO.get("en[0]").foreach(aO(_) = eVec(t))
            val (nsO, resO) = simO.step64(aO, stO); stO = nsO

            for idx <- 0 until perBatch do
              val lbl = specs(idx)._1
              val vR  = resR(oR(lR(lbl)))
              val vO  = resO(oO(lO(lbl)))
              if vR != vO then
                throw new java.lang.AssertionError(
                  s"A1 cse+canonicalize mismatch batch=$batch lbl=$lbl pack=$pack t=$t prop=${specs(idx)._4}"
                )
              got(idx)(t) = vR

          for lane <- 0 until 64 do
            def tr(sig: Int, t: Int): Boolean =
              val w = sig match
                case 0 => aVec(t)
                case 1 => bVec(t)
                case 2 => cVec(t)
                case _ => dVec(t)
              ((w >>> lane) & 1L) != 0L
            var enM = 0
            for t <- 0 until ticks do if ((eVec(t) >>> lane) & 1L) != 0L then enM |= (1 << t)

            for idx <- 0 until perBatch do
              val (lbl, isAssert, gated, prop) = specs(idx)
              var gotM                         = 0
              for t <- 0 until ticks do if ((got(idx)(t) >>> lane) & 1L) != 0L then gotM |= (1 << t)
              val expM                         =
                oraclePulseMask(prop, isAssert, tr, ticks, if gated then enM else -1, isGuarded = gated)
              if gotM != expM then
                val trStr = (0 until ticks)
                  .map(t =>
                    s"t$t(a=${if tr(0, t) then 1 else 0},b=${
                        if tr(1, t) then 1 else 0
                      },c=${if tr(2, t) then 1 else 0},d=${if tr(3, t) then 1 else 0},en=${(enM >> t) & 1})"
                  )
                  .mkString(" ")
                throw new java.lang.AssertionError(
                  s"A1 ORACLE MISMATCH batch=$batch lbl=$lbl isAssert=$isAssert gated=$gated prop=$prop " +
                    s"lane=$lane trace=[$trStr] gotMask=${gotM.toBinaryString} expMask=${expM.toBinaryString}"
                )

    // ========================================================================
    // A2: Multi-Clock Fame1TransformPass Stall-Invariance Differential Fuzzer
    // ========================================================================
    test("A2. Multi-Clock Fame1TransformPass Stall-Invariance Fuzzer (2 clocks + cross-domain comb + dual Telemetry)"):
      val multiClkSrc =
        """module { firrtl.circuit "MultiClkDut" {
          |  firrtl.module @MultiClkDut(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %clkA_rst: !firrtl.uint<1>,
          |    in %clkB_rst: !firrtl.uint<1>,
          |    in %clkA_in: !firrtl.uint<8>,
          |    in %clkB_in: !firrtl.uint<8>,
          |    out %clkA_acc: !firrtl.uint<8>,
          |    out %clkB_acc: !firrtl.uint<8>,
          |    out %clkA_cross: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %rA = firrtl.regreset %clkA, %clkA_rst, %z8 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>, !firrtl.uint<8>
          |    %rB = firrtl.regreset %clkB, %clkB_rst, %z8 : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<8>, !firrtl.uint<8>
          |    %addA = firrtl.add %rA, %clkA_in : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %nxtA = firrtl.bits %addA 7 to 0 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %rA, %nxtA : !firrtl.uint<8>
          |    %addB = firrtl.add %rB, %clkB_in : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %nxtB = firrtl.bits %addB 7 to 0 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %rB, %nxtB : !firrtl.uint<8>
          |    firrtl.matchingconnect %clkA_acc, %rA : !firrtl.uint<8>
          |    firrtl.matchingconnect %clkB_acc, %rB : !firrtl.uint<8>
          |    // Cross-domain combinational output on clkA depending on BOTH clkA_in and clkB_in!
          |    %x1 = firrtl.xor %clkA_in, %clkB_in : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    %x2 = firrtl.xor %x1, %rA : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %clkA_cross, %x2 : !firrtl.uint<8>
          |    // Independent temporal LTL monitors in BOTH clkA and clkB!
          |    %a0 = firrtl.bits %clkA_in 0 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %a1 = firrtl.bits %clkA_in 1 to 1 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %aa0 = "firrtl.int.ltl.clocked_atom"(%a0, %clkA) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %aa1 = "firrtl.int.ltl.clocked_atom"(%a1, %clkA) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dA = "firrtl.int.ltl.clocked_delay"(%aa1, %clkA) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %impA = "firrtl.int.ltl.implication"(%aa0, %dA) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %impA {label = "mon_clkA"} : !firrtl.uint<1>
          |    %b0 = firrtl.bits %clkB_in 0 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %b1 = firrtl.bits %clkB_in 1 to 1 : (!firrtl.uint<8>) -> !firrtl.uint<1>
          |    %bb0 = "firrtl.int.ltl.clocked_atom"(%b0, %clkB) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bb1 = "firrtl.int.ltl.clocked_atom"(%b1, %clkB) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %impB = "firrtl.int.ltl.implication"(%bb0, %bb1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %impB {label = "mon_clkB"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      val ts = withContext:
        val mod     = parseOrThrow(multiClkSrc)
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        new SignalExtractPass().runStandalone(mod.getOperation)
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
        lowerToTs(mod, "MultiClkDut")

      val sim    = new BitSimEvaluator(ts)
      val inMap  = ts.inputs.zipWithIndex.toMap
      val outMap = ts.outputs.map(_._1).zipWithIndex.toMap

      def setBus(arr: Array[Long], base: String, w: Int, v: Long): Unit    =
        for b <- 0 until w do
          inMap.get(s"${base}[$b]").foreach(idx => arr(idx) = if ((v >>> b) & 1L) != 0L then 1L else 0L)
      def setBit(arr: Array[Long], name: String, v: Boolean):      Unit    =
        inMap.get(s"${name}[0]").foreach(idx => arr(idx) = if v then 1L else 0L)
      def getBus(res: Array[Long], base: String, w: Int):          Long    =
        var acc = 0L
        for b <- 0 until w do outMap.get(s"${base}[$b]").foreach(idx => if (res(idx) & 1L) != 0L then acc |= (1L << b))
        acc
      def getBit(res: Array[Long], name: String):                  Boolean =
        outMap.get(s"${name}[0]").exists(idx => (res(idx) & 1L) != 0L)

      // Deterministic multi-clock schedule of 24 steps: (tickA, tickB)
      val schedRng = new Random(0xa2c10c4L)
      val nSteps   = 24
      val clkTicks = Vector.tabulate(nSteps) { k =>
        if k == 0 then (true, true) // reset both domains on step 0
        else
          val a = schedRng.nextInt(100) < 65
          val b = schedRng.nextInt(100) < 65
          (a, b)
      }
      val nATicks  = clkTicks.count(_._1)
      val nBTicks  = clkTicks.count(_._2)
      val aStim    = Vector.tabulate(nATicks)(k => (k == 0, (k * 37 + 11) & 0xff))
      val bStim    = Vector.tabulate(nBTicks)(k => (k == 0, (k * 53 + 7) & 0xff))

      final case class MultiClkTrace(
        accA:   Vector[Long],
        crossA: Vector[Long],
        accB:   Vector[Long],
        telA:   Vector[(Boolean, Long)],
        telB:   Vector[(Boolean, Long)])

      def runMultiClk(stallRng: Option[Random]): MultiClkTrace =
        var st    = new Array[Long](ts.states.size)
        val inArr = new Array[Long](ts.inputs.size)
        // Host reset (2 cycles)
        for _ <- 0 until 2 do
          java.util.Arrays.fill(inArr, 0L)
          setBit(inArr, "hostReset", true)
          val (ns, _) = sim.step64(inArr, st)
          st = ns

        var clkIdx   = 0
        var aRstIdx  = 0; var aInIdx = 0; var telASnkIdx = 0
        var bRstIdx  = 0; var bInIdx = 0; var telBSnkIdx = 0
        val outAccA  = mutable.ArrayBuffer.empty[Long]
        val outCross = mutable.ArrayBuffer.empty[Long]
        val outAccB  = mutable.ArrayBuffer.empty[Long]
        val outTelA  = mutable.ArrayBuffer.empty[(Boolean, Long)]
        val outTelB  = mutable.ArrayBuffer.empty[(Boolean, Long)]

        // Sticky Ready-Valid latches so host NEVER withdraws valid before ready!
        val sticky = mutable.HashMap.empty[String, Boolean].withDefaultValue(false)
        def stickyGate(ch: String, hasData: Boolean): Boolean =
          if !hasData then
            sticky(ch) = false
            false
          else
            stallRng match
              case None      => true
              case Some(rng) =>
                if !sticky(ch) && rng.nextInt(100) < 65 then sticky(ch) = true
                sticky(ch)

        var hostCyc      = 0
        val maxHost      = 4000
        // Note: multi-clock has 1 bootstrap clock fetch (cycle 0) before the first target tick, so send `nSteps + 1`
        // clock tokens (the trailing dummy `(false, false)` drains the final target step's outputs).
        val allClkTokens = clkTicks :+ (false, false)

        while (outAccA.size < nATicks || outAccB.size < nBTicks || outCross.size < nATicks ||
            outTelA.size < nATicks || outTelB.size < nBTicks) && hostCyc < maxHost
        do
          java.util.Arrays.fill(inArr, 0L)
          setBit(inArr, "hostReset", false)

          val clkV = stickyGate("clk", clkIdx < allClkTokens.size)
          setBit(inArr, "clockChannel_sink_valid", clkV)
          if clkIdx < allClkTokens.size then
            setBit(inArr, "clockChannel_sink_bits_clkA", allClkTokens(clkIdx)._1)
            setBit(inArr, "clockChannel_sink_bits_clkB", allClkTokens(clkIdx)._2)

          val aRstV = stickyGate("aRst", aRstIdx < aStim.size)
          setBit(inArr, "clkA_rst_sink_valid", aRstV)
          if aRstIdx < aStim.size then setBit(inArr, "clkA_rst_sink_bits", aStim(aRstIdx)._1)

          val aInV = stickyGate("aIn", aInIdx < aStim.size)
          setBit(inArr, "clkA_in_sink_valid", aInV)
          if aInIdx < aStim.size then setBus(inArr, "clkA_in_sink_bits", 8, aStim(aInIdx)._2)

          val bRstV = stickyGate("bRst", bRstIdx < bStim.size)
          setBit(inArr, "clkB_rst_sink_valid", bRstV)
          if bRstIdx < bStim.size then setBit(inArr, "clkB_rst_sink_bits", bStim(bRstIdx)._1)

          val bInV = stickyGate("bIn", bInIdx < bStim.size)
          setBit(inArr, "clkB_in_sink_valid", bInV)
          if bInIdx < bStim.size then setBus(inArr, "clkB_in_sink_bits", 8, bStim(bInIdx)._2)

          val tASnkV = stickyGate("tASnk", telASnkIdx < nATicks)
          setBit(inArr, "telemetry_clkA_sink_valid", tASnkV)
          setBit(inArr, "telemetry_clkA_sink_bits_telemetry_clkA_ready", true)
          setBit(inArr, "telemetry_clkA_sink_bits_telemetry_clkA_token", true)

          val tBSnkV = stickyGate("tBSnk", telBSnkIdx < nBTicks)
          setBit(inArr, "telemetry_clkB_sink_valid", tBSnkV)
          setBit(inArr, "telemetry_clkB_sink_bits_telemetry_clkB_ready", true)
          setBit(inArr, "telemetry_clkB_sink_bits_telemetry_clkB_token", true)

          def rdyGate(ch: String): Boolean = stallRng.forall(_.nextInt(100) < 65)
          val accARdy = rdyGate("accA"); setBit(inArr, "clkA_acc_source_ready", accARdy)
          val crossRdy = rdyGate("cross"); setBit(inArr, "clkA_cross_source_ready", crossRdy)
          val accBRdy = rdyGate("accB"); setBit(inArr, "clkB_acc_source_ready", accBRdy)
          val telARdy = rdyGate("telA"); setBit(inArr, "telemetry_clkA_source_ready", telARdy)
          val telBRdy = rdyGate("telB"); setBit(inArr, "telemetry_clkB_source_ready", telBRdy)

          val (ns, res) = sim.step64(inArr, st)
          st = ns

          if clkV && getBit(res, "clockChannel_sink_ready") then { clkIdx += 1; sticky("clk") = false }
          if aRstV && getBit(res, "clkA_rst_sink_ready") then { aRstIdx += 1; sticky("aRst") = false }
          if aInV && getBit(res, "clkA_in_sink_ready") then { aInIdx += 1; sticky("aIn") = false }
          if bRstV && getBit(res, "clkB_rst_sink_ready") then { bRstIdx += 1; sticky("bRst") = false }
          if bInV && getBit(res, "clkB_in_sink_ready") then { bInIdx += 1; sticky("bIn") = false }
          if tASnkV && getBit(res, "telemetry_clkA_sink_ready") then { telASnkIdx += 1; sticky("tASnk") = false }
          if tBSnkV && getBit(res, "telemetry_clkB_sink_ready") then { telBSnkIdx += 1; sticky("tBSnk") = false }

          if accARdy && getBit(res, "clkA_acc_source_valid") then outAccA += getBus(res, "clkA_acc_source_bits", 8)
          if crossRdy && getBit(res, "clkA_cross_source_valid") then
            outCross += getBus(res, "clkA_cross_source_bits", 8)
          if accBRdy && getBit(res, "clkB_acc_source_valid") then outAccB += getBus(res, "clkB_acc_source_bits", 8)
          if telARdy && getBit(res, "telemetry_clkA_source_valid") then
            val tv = getBit(res, "telemetry_clkA_source_bits_telemetry_clkA_valid")
            val tf = getBus(res, "telemetry_clkA_source_bits_telemetry_clkA_flit", 64)
            outTelA += ((tv, if tv then tf else 0L))
          if telBRdy && getBit(res, "telemetry_clkB_source_valid") then
            val tv = getBit(res, "telemetry_clkB_source_bits_telemetry_clkB_valid")
            val tf = getBus(res, "telemetry_clkB_source_bits_telemetry_clkB_flit", 64)
            outTelB += ((tv, if tv then tf else 0L))

          hostCyc += 1

        assert(outAccA.size == nATicks)
        assert(outCross.size == nATicks)
        assert(outAccB.size == nBTicks)
        assert(outTelA.size == nATicks)
        assert(outTelB.size == nBTicks)
        MultiClkTrace(outAccA.toVector, outCross.toVector, outAccB.toVector, outTelA.toVector, outTelB.toVector)

      val baseline = runMultiClk(None)
      assert(baseline.accA.distinct.size > 4)
      assert(baseline.accB.distinct.size > 4)
      assert(baseline.telA.exists(_._1))
      assert(baseline.telB.exists(_._1))

      for sched <- 0 until 20 do
        val stalled = runMultiClk(Some(new Random(0xa2000000L + sched)))
        if stalled != baseline then
          throw new java.lang.AssertionError(
            s"A2 MULTI-CLOCK STALL-INVARIANCE VIOLATION on schedule $sched:\n" +
              s"  accA eq=${stalled.accA == baseline.accA}\n" +
              s"  crossA eq=${stalled.crossA == baseline.crossA}\n" +
              s"  accB eq=${stalled.accB == baseline.accB}\n" +
              s"  telA eq=${stalled.telA == baseline.telA}\n" +
              s"  telB eq=${stalled.telB == baseline.telB}"
          )

    // ========================================================================
    // A3: StateSnapshotPass Adversarial Freeze-Mode Drain & Restore Fuzzer
    // ========================================================================
    test(
      "A3. StateSnapshotPass Adversarial Fuzzer (when-nested mem connects, 1R+1RW, multi-clock mem + BUFGCTRL, write-only zero-mutation)"
    ):
      // --- A3a: firrtl.mem with `when`-nested write/read connects ---
      val whenMemSrc =
        """module { firrtl.circuit "WhenMemTop" {
          |  firrtl.module @WhenMemTop(
          |    in %clock: !firrtl.clock,
          |    in %wen: !firrtl.uint<1>,
          |    in %waddr: !firrtl.uint<3>,
          |    in %wdata: !firrtl.uint<16>,
          |    in %ren: !firrtl.uint<1>,
          |    in %raddr: !firrtl.uint<3>,
          |    out %rdata: !firrtl.uint<16>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z1 = firrtl.constant 0 : !firrtl.uint<1>
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %z3 = firrtl.constant 0 : !firrtl.uint<3>
          |    %z16 = firrtl.constant 0 : !firrtl.uint<16>
          |    %r, %w = firrtl.mem Undefined {depth = 8 : i64, name = "m_when", portNames = ["R0", "W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %rc = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %re = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %wc = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %we = firrtl.subfield %w[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %re, %z1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %ra, %z3 : !firrtl.uint<3>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %we, %z1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %wa, %z3 : !firrtl.uint<3>
          |    firrtl.matchingconnect %wd, %z16 : !firrtl.uint<16>
          |    firrtl.matchingconnect %wm, %z1 : !firrtl.uint<1>
          |    firrtl.when %wen : !firrtl.uint<1> {
          |      firrtl.matchingconnect %we, %o1 : !firrtl.uint<1>
          |      firrtl.matchingconnect %wa, %waddr : !firrtl.uint<3>
          |      firrtl.matchingconnect %wd, %wdata : !firrtl.uint<16>
          |      firrtl.matchingconnect %wm, %o1 : !firrtl.uint<1>
          |    }
          |    firrtl.when %ren : !firrtl.uint<1> {
          |      firrtl.matchingconnect %re, %o1 : !firrtl.uint<1>
          |      firrtl.matchingconnect %ra, %raddr : !firrtl.uint<3>
          |    }
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<16>
          |  }
          |} }""".stripMargin

      // --- A3b: 1R + 1RW dual-port firrtl.mem (distinct read & rw ports!) ---
      val rPlusRwSrc =
        """module { firrtl.circuit "RPlusRwTop" {
          |  firrtl.module @RPlusRwTop(
          |    in %clock: !firrtl.clock,
          |    in %raddr: !firrtl.uint<3>,
          |    in %rw_en: !firrtl.uint<1>,
          |    in %rw_wmode: !firrtl.uint<1>,
          |    in %rw_addr: !firrtl.uint<3>,
          |    in %rw_wdata: !firrtl.uint<16>,
          |    out %rdata: !firrtl.uint<16>,
          |    out %rw_rdata: !firrtl.uint<16>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %r, %rw = firrtl.mem Undefined {depth = 8 : i64, name = "m_1r1rw", portNames = ["R0", "RW0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>,
          |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rc = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %re = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %re, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %ra, %raddr : !firrtl.uint<3>
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<16>
          |    %rwc = firrtl.subfield %rw[clk] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rwe = firrtl.subfield %rw[en] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rwa = firrtl.subfield %rw[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rww = firrtl.subfield %rw[wmode] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rwd = firrtl.subfield %rw[wdata] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rwm = firrtl.subfield %rw[wmask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    %rwr = firrtl.subfield %rw[rdata] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, rdata flip: uint<16>, wmode: uint<1>, wdata: uint<16>, wmask: uint<1>>
          |    firrtl.matchingconnect %rwc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rwe, %rw_en : !firrtl.uint<1>
          |    firrtl.matchingconnect %rwa, %rw_addr : !firrtl.uint<3>
          |    firrtl.matchingconnect %rww, %rw_wmode : !firrtl.uint<1>
          |    firrtl.matchingconnect %rwd, %rw_wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %rwm, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rw_rdata, %rwr : !firrtl.uint<16>
          |  }
          |} }""".stripMargin

      // Helper: simulate a single-mem circuit with behavioral RAM attached to `bb:*.R0_*` / `W0_*` / `RW0_*`
      def testSingleMemDrainRestore(src: String, topName: String, isRwWrite: Boolean): Unit =
        val ts = withContext:
          val mod = parseOrThrow(src)
          new StateSnapshotPass(enableMemFreezeDrain = true, enableIcapBridge = false).runStandalone(mod.getOperation)
          lowerToTs(mod, topName)

        val sim    = new BitSimEvaluator(ts)
        val inMap  = ts.inputs.zipWithIndex.toMap
        val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
        val memPfx = ts.outputs
          .map(_._1)
          .collectFirst { case s if s.startsWith("bb:") && s.contains(".R0_addr[0]") => s.stripSuffix(".R0_addr[0]") }
          .get

        val ram    = new Array[Long](8)
        var r0Lat  = 0L
        var rw0Lat = 0L
        var st     = new Array[Long](ts.states.size)
        val inArr  = new Array[Long](ts.inputs.size)

        def setBus(base: String, w: Int, v: Long):          Unit =
          for b <- 0 until w do
            inMap.get(s"$base[$b]").foreach(i => inArr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)
        def getBus(res: Array[Long], base: String, w: Int): Long =
          var acc = 0L
          for b <- 0 until w do outMap.get(s"$base[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
          acc

        def tick(): Array[Long] =
          setBus(s"$memPfx.R0_data", 16, r0Lat)
          if isRwWrite then setBus(s"$memPfx.RW0_rdata", 16, rw0Lat)
          val (ns, res) = sim.step64(inArr, st)
          st = ns
          // Behavioral sync-read / sync-write RAM update (matching CirctHwIrExtractor cutpoint names)
          val rEn       =
            if outMap.contains(s"$memPfx.R0_en[0]") then getBus(res, s"$memPfx.R0_en", 1) != 0L
            else true
          val rA        = getBus(res, s"$memPfx.R0_addr", 3).toInt
          if rEn then r0Lat = ram(rA)
          if !isRwWrite then
            val op3IsData = outMap.contains(s"$memPfx.W0_op3[1]")
            val wEn       =
              if op3IsData then getBus(res, s"$memPfx.W0_op4", 1) != 0L
              else getBus(res, s"$memPfx.W0_op3", 1) != 0L
            val wD        =
              if op3IsData then getBus(res, s"$memPfx.W0_op3", 16)
              else getBus(res, s"$memPfx.W0_op4", 16)
            val wM        =
              if outMap.contains(s"$memPfx.W0_op5[0]") then getBus(res, s"$memPfx.W0_op5", 1) != 0L
              else true
            val wA        = getBus(res, s"$memPfx.W0_addr", 3).toInt
            if wEn && wM then ram(wA) = wD
          else
            // CIRCT seq.firmem.read_write_port operands: op1=addr, op3=en, op4=wmode, op5=wdata, op6=wmask (detect data op by width!)
            val rwA       = getBus(res, s"$memPfx.RW0_op1", 3).toInt
            val rwEn      = getBus(res, s"$memPfx.RW0_op3", 1) != 0L
            val op4IsData = outMap.contains(s"$memPfx.RW0_op4[1]")
            val rwW       =
              if op4IsData then getBus(res, s"$memPfx.RW0_op5", 1) != 0L
              else getBus(res, s"$memPfx.RW0_op4", 1) != 0L
            val rwD       =
              if op4IsData then getBus(res, s"$memPfx.RW0_op4", 16)
              else getBus(res, s"$memPfx.RW0_op5", 16)
            val rwM       =
              if outMap.contains(s"$memPfx.RW0_op6[0]") then getBus(res, s"$memPfx.RW0_op6", 1) != 0L
              else true
            if rwEn && rwW && rwM then ram(rwA) = rwD
            else if rwEn && !rwW then rw0Lat = ram(rwA)
          res

        // 1. Normal mode writes (`drainEn == 0`) — verifies `when`-nested normal writes still work!
        val initVals = Vector.tabulate(8)(a => ((0x1234L + a * 0x1111L) & 0xffffL))
        for a <- 0 until 8 do
          java.util.Arrays.fill(inArr, 0L)
          if !isRwWrite then
            setBus("wen", 1, 1); setBus("waddr", 3, a); setBus("wdata", 16, initVals(a))
          else
            setBus("rw_en", 1, 1); setBus("rw_wmode", 1, 1); setBus("rw_addr", 3, a);
            setBus("rw_wdata", 16, initVals(a))
          tick()

        // 2. Freeze-Mode Drain (`drainEn == 1`) WITH hostile user write attempt (`wen=1, wdata=0xDEAD`)!
        //    Verifies BOTH exact drain readout AND write protection against `when`-nested user writes!
        for a <- 0 until 8 do
          java.util.Arrays.fill(inArr, 0L)
          setBus("fame_mem_drain_en", 1, 1)
          setBus("fame_mem_drain_sel", 1, 0)
          setBus("fame_mem_drain_addr", 3, a)
          // Hostile concurrent user write attempt MUST be blocked by Freeze-Mode write protection!
          if !isRwWrite then
            setBus("wen", 1, 1); setBus("waddr", 3, a); setBus("wdata", 16, 0xdeadL)
          else
            setBus("rw_en", 1, 1); setBus("rw_wmode", 1, 1); setBus("rw_addr", 3, a); setBus("rw_wdata", 16, 0xdeadL)
          tick()
          // Readout appears on the next cycle (readLatency = 1)
          val res = tick()
          val got = getBus(res, "fame_mem_drain_data", 16)
          assert(got == initVals(a))

        // 3. Freeze-Mode Restore (`drainEn == 1, drainWe == 1`) WITH user write port IDLE (`wen=0 / rw_en=0`)!
        val restoredVals = Vector.tabulate(8)(a => ((0xbeefL ^ (a * 0x2345L)) & 0xffffL))
        for a <- 0 until 8 do
          java.util.Arrays.fill(inArr, 0L)
          setBus("fame_mem_drain_en", 1, 1)
          setBus("fame_mem_drain_sel", 1, 0)
          setBus("fame_mem_drain_addr", 3, a)
          setBus("fame_mem_drain_we", 1, 1)
          setBus("fame_mem_drain_wdata", 64, restoredVals(a))
          tick()

        // 4. Re-drain to verify bit-exact restore!
        for a <- 0 until 8 do
          java.util.Arrays.fill(inArr, 0L)
          setBus("fame_mem_drain_en", 1, 1)
          setBus("fame_mem_drain_sel", 1, 0)
          setBus("fame_mem_drain_addr", 3, a)
          tick()
          val res = tick()
          val got = getBus(res, "fame_mem_drain_data", 16)
          assert(got == restoredVals(a))

      testSingleMemDrainRestore(whenMemSrc, "WhenMemTop", isRwWrite = false)
      testSingleMemDrainRestore(rPlusRwSrc, "RPlusRwTop", isRwWrite = true)

      // --- A3c: Multi-clock firrtl.mem + Fame1TransformPass(enableIcap=true) -> BUFGCTRL & per-domain isolation ---
      val multiClkMemSrc =
        """module { firrtl.circuit "MultiClkMemTop" {
          |  firrtl.module @MultiClkMemTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %clkA_wen: !firrtl.uint<1>,
          |    in %clkA_addr: !firrtl.uint<2>,
          |    in %clkA_wdata: !firrtl.uint<16>,
          |    in %clkB_wen: !firrtl.uint<1>,
          |    in %clkB_addr: !firrtl.uint<2>,
          |    in %clkB_wdata: !firrtl.uint<16>,
          |    out %clkA_rdata: !firrtl.uint<16>,
          |    out %clkB_rdata: !firrtl.uint<16>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %rA, %wA = firrtl.mem Undefined {depth = 4 : i64, name = "memA", portNames = ["R0", "W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %rAc = firrtl.subfield %rA[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rAe = firrtl.subfield %rA[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rAa = firrtl.subfield %rA[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rAd = firrtl.subfield %rA[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %wAc = firrtl.subfield %wA[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wAe = firrtl.subfield %wA[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wAa = firrtl.subfield %wA[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wAd = firrtl.subfield %wA[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wAm = firrtl.subfield %wA[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    firrtl.matchingconnect %rAc, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %rAe, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rAa, %clkA_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %clkA_rdata, %rAd : !firrtl.uint<16>
          |    firrtl.matchingconnect %wAc, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %wAe, %clkA_wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wAa, %clkA_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wAd, %clkA_wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %wAm, %o1 : !firrtl.uint<1>
          |
          |    %rB, %wB = firrtl.mem Undefined {depth = 4 : i64, name = "memB", portNames = ["R0", "W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %rBc = firrtl.subfield %rB[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rBe = firrtl.subfield %rB[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rBa = firrtl.subfield %rB[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rBd = firrtl.subfield %rB[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %wBc = firrtl.subfield %wB[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wBe = firrtl.subfield %wB[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wBa = firrtl.subfield %wB[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wBd = firrtl.subfield %wB[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wBm = firrtl.subfield %wB[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    firrtl.matchingconnect %rBc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %rBe, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rBa, %clkB_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %clkB_rdata, %rBd : !firrtl.uint<16>
          |    firrtl.matchingconnect %wBc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %wBe, %clkB_wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wBa, %clkB_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wBd, %clkB_wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %wBm, %o1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      withContext:
        val mod = parseOrThrow(multiClkMemSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = true,
            enableMemFreezeDrain = true,
            enableIcapBridge = true,
            fame1Transform = true
          )
        )
        assert(res.om.memDrains.size == 2)
        // When `enableIcapBridge = true`, ALL clock gates including memory drain clock buffers MUST use
        // `FameXilinxBufgctrlGate` (BUFGCTRL), NEVER bare `BUFGCE`!
        assert(!res.verilog.contains("BUFGCE "))
        assert(res.verilog.contains("FameXilinxBufgctrlGate"))
        // Distinct per-clock-domain memory drain clock buffers for clkA and clkB!
        assert(res.verilog.contains("clkA_enabled") && res.verilog.contains("clkB_enabled"))
        assert(res.verilog.contains("fame_mem_drain_clk_buffer"))

      // --- A3d: Write-only firrtl.mem MUST fail in read-only preflight with ZERO IR mutation ---
      val writeOnlyMemSrc =
        """module { firrtl.circuit "WoMemTop" {
          |  firrtl.module @WoMemTop(
          |    in %clock: !firrtl.clock,
          |    in %wen: !firrtl.uint<1>,
          |    in %waddr: !firrtl.uint<2>,
          |    in %wdata: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %w = firrtl.mem Undefined {depth = 4 : i64, name = "wo_mem", portNames = ["W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wc = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %we = firrtl.subfield %w[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %we, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wa, %waddr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<8>
          |    firrtl.matchingconnect %wm, %o1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      withContext:
        val mod   = parseOrThrow(writeOnlyMemSrc)
        val sb1   = new StringBuilder
        mod.getOperation.print(s => sb1.append(s))
        val preIr = sb1.toString
        val threw =
          try
            new StateSnapshotPass(enableMemFreezeDrain = true, enableIcapBridge = false).runStandalone(mod.getOperation)
            false
          catch case _: Throwable => true
        assert(threw)
        val sb2   = new StringBuilder
        mod.getOperation.print(s => sb2.append(s))
        assert(sb2.toString == preIr)

    // ========================================================================
    // A4: TelemetryEncoderPass Bit-Exact 64-Bit Flit Decoder Fuzzer
    // ========================================================================
    test(
      "A4. TelemetryEncoderPass Bit-Exact Flit Decoder Fuzzer (ZeroSkipRle + SparseChunk + RV Stability + Exact Reconstruction)"
    ):
      val nAsserts =
        52 // > 46 payload bits -> forces multi-chunk indexed mode in ZeroSkipRle AND 7 chunks in SparseChunk!
      val nCovers   = 5
      val portsStr  = (0 until nAsserts).map(i => s"in %a_$i: !firrtl.uint<1>").mkString(",\n    ")
      val covStr    = (0 until nCovers).map(i => s"in %c_$i: !firrtl.uint<1>").mkString(",\n    ")
      val assertOps = (0 until nAsserts).map { i =>
        s"""    %na_$i = firrtl.not %a_$i : (!firrtl.uint<1>) -> !firrtl.uint<1>
           |    "firrtl.assert"(%clock, %na_$i, %o1) <{eventControl = 0 : i32, isConcurrent = false, message = "fail_$i", name = "fail_$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()""".stripMargin
      }.mkString("\n")
      val coverOps  = (0 until nCovers).map { i =>
        s"""    %ca_$i = "firrtl.int.ltl.clocked_atom"(%c_$i, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
           |    firrtl.int.verif.cover %ca_$i {label = "cov_$i"} : !firrtl.uint<1>""".stripMargin
      }.mkString("\n")

      val telSrc =
        s"""module { firrtl.circuit "TelDecodeTop" {
           |  firrtl.module @TelDecodeTop(
           |    in %clock: !firrtl.clock,
           |    $portsStr,
           |    $covStr,
           |    in %pr_en: !firrtl.uint<1>,
           |    in %pr_arg: !firrtl.uint<16>
           |  ) attributes {convention = #firrtl<convention scalarized>} {
           |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
           |$assertOps
           |$coverOps
           |    "firrtl.printf"(%clock, %pr_en, %pr_arg) <{formatString = "val=%d\\n", name = "p0"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<16>) -> ()
           |  }
           |} }""".stripMargin

      for (codec, isSparse) <- Seq((ZeroSkipRleCodec, false), (SparseChunkCodec, true)) do
        val ts = withContext:
          val mod     = parseOrThrow(telSrc)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          new SignalExtractPass().runStandalone(mod.getOperation)
          new TelemetryEncoderPass(codecs = Seq(codec), defaultCodec = Some(codec)).runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(s"${FameCompressionCodec.OptionName}=${codec.caseName}".stringAttrGet).arrayAttrGet
          )
          lowerToTs(mod, "TelDecodeTop")

        val sim    = new BitSimEvaluator(ts)
        val inMap  = ts.inputs.zipWithIndex.toMap
        val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
        def setBit(arr: Array[Long], n: String, v: Boolean):      Unit    =
          inMap.get(s"$n[0]").foreach(i => arr(i) = if v then 1L else 0L)
        def setBus(arr: Array[Long], n: String, w: Int, v: Long): Unit    =
          for b <- 0 until w do inMap.get(s"$n[$b]").foreach(i => arr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)
        def getBit(res: Array[Long], n: String):                  Boolean =
          outMap.get(s"$n[0]").exists(i => (res(i) & 1L) != 0L)
        def getBus(res: Array[Long], n: String, w: Int):          Long    =
          var acc = 0L
          for b <- 0 until w do outMap.get(s"$n[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
          acc

        // Run 8 random non-overlapping-burst backpressure schedules and verify 100% lossless bit-exact decode!
        for sched <- 0 until 8 do
          val rng   = new Random(0xa4000000L + (if isSparse then 1000 else 0) + sched)
          var st    = new Array[Long](ts.states.size)
          val inArr = new Array[Long](ts.inputs.size)

          // Reset
          for _ <- 0 until 2 do
            java.util.Arrays.fill(inArr, 0L)
            setBit(inArr, "fame_monitor_init_reset", true)
            st = sim.step64(inArr, st)._1

          // Fire a clean burst of random asserts (across BOTH chunks!), random covers, and a print, separated by drain gaps
          val expectedEvents = mutable.ArrayBuffer.empty[(Int, Int)] // (class: 1=assert/all, 2=cover, bitIdx)
          val expectedPrints = mutable.ArrayBuffer.empty[Long]
          val decodedEvents  = mutable.ArrayBuffer.empty[(Int, Int)]
          val decodedPrints  = mutable.ArrayBuffer.empty[Long]

          var prevStalled = false
          var prevFlit    = 0L

          for cyc <- 0 until 120 do
            java.util.Arrays.fill(inArr, 0L)
            val ready = cyc >= 90 || rng.nextInt(100) < 60
            setBit(inArr, "telemetry_clock_ready", ready)
            setBit(inArr, "telemetry_clock_token", true)

            // Inject 3 well-spaced sparse bursts (cyc 2, 30, 60) so zero overflow can occur!
            if cyc == 2 || cyc == 30 || cyc == 60 then
              val aBits = (0 until nAsserts).filter(_ => rng.nextInt(100) < 25)
              for i <- aBits do
                setBit(inArr, s"a_$i", true)
                // Note: SignalExtractPass registers LTL covers BEFORE DUT asserts (0..4 = covers, 5..56 = asserts)
                if isSparse then expectedEvents += ((1, nCovers + i))
                else expectedEvents += ((1, i))
              val cBits = (0 until nCovers).filter(_ => rng.nextInt(100) < 40)
              for i <- cBits do
                setBit(inArr, s"c_$i", true)
                if isSparse then expectedEvents += ((1, i))
                else expectedEvents += ((2, i))
              val pVal  = rng.nextInt(0xffff)
              setBit(inArr, "pr_en", true)
              setBus(inArr, "pr_arg", 16, pVal)
              expectedPrints += pVal.toLong

            val (ns, res) = sim.step64(inArr, st)
            st = ns
            val valid     = getBit(res, "telemetry_clock_valid")
            val flit      = getBus(res, "telemetry_clock_flit", 64)

            // Ready-Valid stability invariant!
            if prevStalled then
              assert(valid)
              assert(flit == prevFlit)
            prevStalled = valid && !ready
            prevFlit = flit

            if valid && ready then
              val kind    = ((flit >>> 62) & 0x3L).toInt
              val payload = flit & ((1L << 46) - 1L)
              kind match
                case 1 =>
                  if isSparse then
                    val cIdx = ((payload >>> 8) & 0xffL).toInt
                    val mask = (payload & 0xffL).toInt
                    for b <- 0 until 8 if ((mask >> b) & 1) != 0 do decodedEvents += ((1, cIdx * 8 + b))
                  else
                    // ZeroSkipRle indexed mode: upper 8 bits of 46-bit payload = chunkIdx, lower 38 bits = chunkMask
                    val cIdx = ((payload >>> 38) & 0xffL).toInt
                    val mask = payload & ((1L << 38) - 1L)
                    for b <- 0 until 38 if ((mask >>> b) & 1L) != 0L do decodedEvents += ((1, cIdx * 38 + b))
                case 2 =>
                  for b <- 0 until nCovers if ((payload >>> b) & 1L) != 0L do decodedEvents += ((2, b))
                case 3 =>
                  // Print payload: upper idW=11 bits = printId, lower 35 bits = argPack (arg0 in lower 16 bits)
                  val arg0 = payload & 0xffffL
                  decodedPrints += arg0
                case _ => ()

          assert(decodedEvents.sorted == expectedEvents.sorted)
          assert(decodedPrints == expectedPrints)

    // ========================================================================
    // A5: High-Volume Edge-Case SERE/LTL Stress Fuzzer (240 tricky ASTs x 512 traces)
    // ========================================================================
    test("A5. High-Volume Edge-Case SERE/LTL Stress Fuzzer (240 nullable/nested/implies/iff ASTs x 512 traces)"):
      def emitMlirSeq(
        s:    SvaSeq,
        body: mutable.ArrayBuffer[String],
        next: () => String
      ): String = s match
        case SvaSeq.Atom(i)             =>
          val r = next();
          body += s"""    $r = "firrtl.int.ltl.clocked_atom"(%x$i, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          r
        case SvaSeq.NotAtom(i)          =>
          val n = next(); body += s"    $n = firrtl.not %x$i : (!firrtl.uint<1>) -> !firrtl.uint<1>"
          val r = next();
          body += s"""    $r = "firrtl.int.ltl.clocked_atom"($n, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          r
        case SvaSeq.Const(v)            =>
          val c = next(); body += s"    $c = firrtl.constant ${if v then 1 else 0} : !firrtl.uint<1>"
          val r = next();
          body += s"""    $r = "firrtl.int.ltl.clocked_atom"($c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          r
        case SvaSeq.Fusion(l, r)        =>
          val lv = emitMlirSeq(l, body, next); val rv = emitMlirSeq(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.concat"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaSeq.Delay(l, d, ex, r)  =>
          val lv = emitMlirSeq(l, body, next); val rv = emitMlirSeq(r, body, next)
          val dv = next();
          body += s"""    $dv = "firrtl.int.ltl.clocked_delay"($rv, %clock) <{delay = $d : i64, edge = 0 : i32, length = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
          val cv = next();
          body += s"""    $cv = "firrtl.int.ltl.concat"($lv, $dv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
          val wv = next();
          body += s"""    $wv = "firrtl.int.ltl.clocked_repeat"($cv, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          wv
        case SvaSeq.LeadDelay(d, ex, x) =>
          val xv = emitMlirSeq(x, body, next)
          val dv = next();
          body += s"""    $dv = "firrtl.int.ltl.clocked_delay"($xv, %clock) <{delay = $d : i64, edge = 0 : i32, length = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          dv
        case SvaSeq.Repeat(x, b, ex)    =>
          val xv = emitMlirSeq(x, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.clocked_repeat"($xv, %clock) <{base = $b : i64, edge = 0 : i32, more = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          o
        case SvaSeq.Goto(i, b, ex)      =>
          val o = next();
          body += s"""    $o = "firrtl.int.ltl.clocked_goto_repeat"(%x$i, %clock) <{base = $b : i64, edge = 0 : i32, more = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          o
        case SvaSeq.NonConsec(i, b, ex) =>
          val o = next();
          body += s"""    $o = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%x$i, %clock) <{base = $b : i64, edge = 0 : i32, more = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>""";
          o
        case SvaSeq.And(l, r)           =>
          val lv = emitMlirSeq(l, body, next); val rv = emitMlirSeq(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.and"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaSeq.Or(l, r)            =>
          val lv = emitMlirSeq(l, body, next); val rv = emitMlirSeq(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.or"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaSeq.Intersect(l, r)     =>
          val lv = emitMlirSeq(l, body, next); val rv = emitMlirSeq(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.intersect"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaSeq.Throughout(i, x)    =>
          val xv = emitMlirSeq(x, body, next)
          val ri = next();
          body += s"""    $ri = "firrtl.int.ltl.clocked_repeat"(%x$i, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.intersect"($ri, $xv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o

      def emitMlirProp(
        p:    SvaProp,
        body: mutable.ArrayBuffer[String],
        next: () => String
      ): String = p match
        case SvaProp.SeqP(s)                   => emitMlirSeq(s, body, next)
        case SvaProp.Not(x)                    =>
          val xv = emitMlirProp(x, body, next)
          val o  = next(); body += s"""    $o = "firrtl.int.ltl.not"($xv) : (!firrtl.uint<1>) -> !firrtl.uint<1>"""; o
        case SvaProp.And(l, r)                 =>
          val lv = emitMlirProp(l, body, next); val rv = emitMlirProp(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.and"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaProp.Or(l, r)                  =>
          val lv = emitMlirProp(l, body, next); val rv = emitMlirProp(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.or"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaProp.Implication(ant, c, nonO) =>
          val av  = emitMlirSeq(ant, body, next)
          val cv  = emitMlirProp(c, body, next)
          val rhs =
            if nonO then
              val d = next()
              body += s"""    $d = "firrtl.int.ltl.clocked_delay"($cv, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
              d
            else cv
          val o   = next();
          body += s"""    $o = "firrtl.int.ltl.implication"($av, $rhs) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaProp.Implies(l, r)             =>
          val lv = emitMlirProp(l, body, next); val rv = emitMlirProp(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.implies"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o
        case SvaProp.Iff(l, r)                 =>
          val lv = emitMlirProp(l, body, next); val rv = emitMlirProp(r, body, next)
          val o  = next();
          body += s"""    $o = "firrtl.int.ltl.iff"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>""";
          o

      val rng        = new Random(0xa557e55L)
      val numBatches = 20
      val perBatch   = 12 // 240 tricky ASTs!
      val ticks      = 4

      for batch <- 0 until numBatches do
        val opsBuf = mutable.ArrayBuffer.empty[String]
        var idCnt  = 0
        def nextId(): String = { val s = s"%v$idCnt"; idCnt += 1; s }

        val items = Vector.tabulate(perBatch) { i =>
          // Heavy bias toward nullable sub-sequences inside Delay, Repeat, Intersect, Implication, Implies, Iff!
          val isAssert = rng.nextBoolean()
          val prop     = rng.nextInt(4) match
            case 0 =>
              val nullableLhs = SvaSeq.Repeat(SvaSeq.Atom(rng.nextInt(4)), 0, 1 + rng.nextInt(2))
              val nonEmptyRhs = genRandomDslSeq(rng, 1, allowEmpty = false)
              val combined    = SvaSeq.Delay(nullableLhs, rng.nextInt(2), rng.nextInt(2), nonEmptyRhs)
              SvaProp.Implication(combined, genRandomDslProp(rng, 1), nonOverlap = rng.nextBoolean())
            case 1 =>
              val s1 = SvaSeq.Delay(SvaSeq.Repeat(SvaSeq.Atom(rng.nextInt(4)), 0, 1), 1, 1, SvaSeq.Atom(rng.nextInt(4)))
              val s2 = SvaSeq.Repeat(SvaSeq.Atom(rng.nextInt(4)), 1, 2)
              SvaProp.SeqP(if rng.nextBoolean() then SvaSeq.Intersect(s1, s2) else SvaSeq.And(s1, s2))
            case 2 =>
              val p1 = SvaProp.SeqP(genRandomDslSeq(rng, 2, allowEmpty = false))
              val p2 = genRandomDslProp(rng, 1)
              if rng.nextBoolean() then SvaProp.Implies(p1, p2) else SvaProp.Iff(p1, p2)
            case _ =>
              genRandomDslProp(rng, 2)
          val lbl      = s"s_${batch}_$i"
          val pv       = emitMlirProp(prop, opsBuf, nextId)
          if isAssert then opsBuf += s"""    firrtl.int.verif.assert $pv {label = "$lbl"} : !firrtl.uint<1>"""
          else opsBuf += s"""    firrtl.int.verif.cover $pv {label = "$lbl"} : !firrtl.uint<1>"""
          (lbl, isAssert, prop)
        }

        val src =
          s"""module { firrtl.circuit "StressTop" {
             |  firrtl.module @StressTop(
             |    in %clock: !firrtl.clock,
             |    in %x0: !firrtl.uint<1>,
             |    in %x1: !firrtl.uint<1>,
             |    in %x2: !firrtl.uint<1>,
             |    in %x3: !firrtl.uint<1>
             |  ) attributes {convention = #firrtl<convention scalarized>} {
             |${opsBuf.mkString("\n")}
             |  }
             |} }""".stripMargin

        def runBatch(opt: Boolean): (BooleanTransitionSystem, Map[String, String]) = withContext:
          val mod     = parseOrThrow(src)
          if opt then runCseCanonicalize(mod)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val exposed = exposeAllMonitorOutputs(circuit, "StressTop")
          (lowerToTs(mod, "StressTop"), exposed.map { case (pn, d) => d.label -> pn }.toMap)

        val (tsR, lR) = runBatch(false)
        val (tsO, lO) = runBatch(true)
        val simR      = new BitSimEvaluator(tsR)
        val simO      = new BitSimEvaluator(tsO)
        val iR        = tsR.inputs.zipWithIndex.toMap
        val iO        = tsO.inputs.zipWithIndex.toMap
        val oR        = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val oO        = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val aR        = new Array[Long](tsR.inputs.size)
        val aO        = new Array[Long](tsO.inputs.size)

        for pack <- 0 until 8 do
          val xVec = Array.fill(4, ticks)(rng.nextLong())
          var stR  = new Array[Long](tsR.states.size)
          var stO  = new Array[Long](tsO.states.size)
          val got  = Array.fill(perBatch)(new Array[Long](ticks))

          for t <- 0 until ticks do
            java.util.Arrays.fill(aR, 0L)
            java.util.Arrays.fill(aO, 0L)
            for s <- 0 until 4 do
              iR.get(s"x$s[0]").foreach(aR(_) = xVec(s)(t))
              iO.get(s"x$s[0]").foreach(aO(_) = xVec(s)(t))
            val (nsR, resR) = simR.step64(aR, stR); stR = nsR
            val (nsO, resO) = simO.step64(aO, stO); stO = nsO
            for idx <- 0 until perBatch do
              val lbl = items(idx)._1
              val vR  = resR(oR(lR(lbl)))
              val vO  = resO(oO(lO(lbl)))
              if vR != vO then
                throw new java.lang.AssertionError(s"A5 cse+canon mismatch batch=$batch lbl=$lbl prop=${items(idx)._3}")
              got(idx)(t) = vR

          for lane <- 0 until 64 do
            def tr(sig: Int, t: Int): Boolean = ((xVec(sig)(t) >>> lane) & 1L) != 0L
            for idx <- 0 until perBatch do
              val (lbl, isAssert, prop) = items(idx)
              var gotM                  = 0
              for t <- 0 until ticks do if ((got(idx)(t) >>> lane) & 1L) != 0L then gotM |= (1 << t)
              val expM                  = oraclePulseMask(prop, isAssert, tr, ticks)
              if gotM != expM then
                throw new java.lang.AssertionError(
                  s"A5 ORACLE MISMATCH batch=$batch lbl=$lbl isAssert=$isAssert prop=$prop " +
                    s"lane=$lane got=${gotM.toBinaryString} exp=${expM.toBinaryString}"
                )

    // ========================================================================
    // A6: FAME-1 + StateSnapshotPass Multi-Clock Shared-LeafMem Clock Isolation & Drain/Restore Round-Trip
    // ========================================================================
    test("A6. FAME-1 + StateSnapshotPass Multi-Clock Shared-LeafMem Clock Isolation & Freeze-Mode Drain/Restore"):
      val sharedMultiClkMemSrc =
        """module { firrtl.circuit "SharedMcMemTop" {
          |  firrtl.module @LeafMem(
          |    in %clock: !firrtl.clock,
          |    in %wen: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %wdata: !firrtl.uint<16>,
          |    out %rdata: !firrtl.uint<16>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "sram", portNames = ["R0", "W0"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %rc = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %re = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<16>>
          |    %wc = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %we = firrtl.subfield %w[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<16>, mask: uint<1>>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %re, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %ra, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<16>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %we, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %wm, %o1 : !firrtl.uint<1>
          |  }
          |  firrtl.module @SharedMcMemTop(
          |    in %clkA: !firrtl.clock,
          |    in %clkB: !firrtl.clock,
          |    in %clkA_wen: !firrtl.uint<1>,
          |    in %clkA_addr: !firrtl.uint<2>,
          |    in %clkA_wdata: !firrtl.uint<16>,
          |    in %clkB_wen: !firrtl.uint<1>,
          |    in %clkB_addr: !firrtl.uint<2>,
          |    in %clkB_wdata: !firrtl.uint<16>,
          |    out %clkA_rdata: !firrtl.uint<16>,
          |    out %clkB_rdata: !firrtl.uint<16>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %ac, %aw, %aa, %ad, %ar = firrtl.instance uA @LeafMem(in clock: !firrtl.clock, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in wdata: !firrtl.uint<16>, out rdata: !firrtl.uint<16>)
          |    firrtl.matchingconnect %ac, %clkA : !firrtl.clock
          |    firrtl.matchingconnect %aw, %clkA_wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %aa, %clkA_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %ad, %clkA_wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %clkA_rdata, %ar : !firrtl.uint<16>
          |    %bc, %bw, %ba, %bd, %br = firrtl.instance uB @LeafMem(in clock: !firrtl.clock, in wen: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in wdata: !firrtl.uint<16>, out rdata: !firrtl.uint<16>)
          |    firrtl.matchingconnect %bc, %clkB : !firrtl.clock
          |    firrtl.matchingconnect %bw, %clkB_wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %ba, %clkB_addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %bd, %clkB_wdata : !firrtl.uint<16>
          |    firrtl.matchingconnect %clkB_rdata, %br : !firrtl.uint<16>
          |  }
          |} }""".stripMargin

      val (ts, om) = withContext:
        val mod     = parseOrThrow(sharedMultiClkMemSrc)
        new StateSnapshotPass(enableMemFreezeDrain = true, enableIcapBridge = false).runStandalone(mod.getOperation)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val omSnap  = me.jiuyang.zaozi.fame.om.FameOm.readFromCircuit(circuit)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        (lowerToTs(mod, "SharedMcMemTop"), omSnap)

      assert(om.memDrains.size == 2)
      assert(om.memDrains.map(_.clockDomain) == Vector("clkA", "clkB"))

      val sim     = new BitSimEvaluator(ts)
      val inMap   = ts.inputs.zipWithIndex.toMap
      val outMap  = ts.outputs.map(_._1).zipWithIndex.toMap
      val memPfxA = ts.outputs
        .map(_._1)
        .collectFirst { case s if s.contains("uA.sram.R0_addr[0]") => s.stripSuffix(".R0_addr[0]") }
        .get
      val memPfxB = ts.outputs
        .map(_._1)
        .collectFirst { case s if s.contains("uB.sram.R0_addr[0]") => s.stripSuffix(".R0_addr[0]") }
        .get

      val ramA  = new Array[Long](4); var latA = 0L
      val ramB  = new Array[Long](4); var latB = 0L
      var st    = new Array[Long](ts.states.size)
      val inArr = new Array[Long](ts.inputs.size)

      def setBit(n: String, v: Boolean):                  Unit =
        inMap.get(s"$n[0]").foreach(i => inArr(i) = if v then 1L else 0L)
      def setBus(base: String, w: Int, v: Long):          Unit =
        for b <- 0 until w do inMap.get(s"$base[$b]").foreach(i => inArr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)
      def getBus(res: Array[Long], base: String, w: Int): Long =
        var acc = 0L
        for b <- 0 until w do outMap.get(s"$base[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
        acc

      def tickMem(pfx: String, ram: Array[Long], curLat: Long, res: Array[Long]): Long =
        var nextLat = curLat
        val rClkCe  = getBus(res, s"$pfx.R0_clkCe", 1) != 0L
        val rEn     = if outMap.contains(s"$pfx.R0_en[0]") then getBus(res, s"$pfx.R0_en", 1) != 0L else true
        val rA      = getBus(res, s"$pfx.R0_addr", 2).toInt
        if rClkCe && rEn then nextLat = ram(rA)
        val wClkCe  = getBus(res, s"$pfx.W0_clkCe", 1) != 0L
        val op3Data = outMap.contains(s"$pfx.W0_op3[1]")
        val wEn     = if op3Data then getBus(res, s"$pfx.W0_op4", 1) != 0L else getBus(res, s"$pfx.W0_op3", 1) != 0L
        val wD      = if op3Data then getBus(res, s"$pfx.W0_op3", 16) else getBus(res, s"$pfx.W0_op4", 16)
        val wM      = if outMap.contains(s"$pfx.W0_op5[0]") then getBus(res, s"$pfx.W0_op5", 1) != 0L else true
        val wA      = getBus(res, s"$pfx.W0_addr", 2).toInt
        if wClkCe && wEn && wM then ram(wA) = wD
        nextLat

      def hostStep(): Array[Long] =
        setBus(s"$memPfxA.R0_data", 16, latA)
        setBus(s"$memPfxB.R0_data", 16, latB)
        val (ns, res) = sim.step64(inArr, st)
        st = ns
        latA = tickMem(memPfxA, ramA, latA, res)
        latB = tickMem(memPfxB, ramB, latB, res)
        res

      // 1. Host reset
      for _ <- 0 until 2 do
        java.util.Arrays.fill(inArr, 0L); setBit("hostReset", true); hostStep()

      // 2. Bootstrap cycle: schedule clkA = 1, clkB = 0
      java.util.Arrays.fill(inArr, 0L)
      setBit("clockChannel_sink_valid", true)
      setBit("clockChannel_sink_bits_clkA", true)
      setBit("clockChannel_sink_bits_clkB", false)
      hostStep()

      // 3. Tick ONLY clkA for 4 cycles (writing 0xA000..0xA003 to uA while driving hostile clkB_wen=1, 0xDEAD!)
      for a <- 0 until 4 do
        java.util.Arrays.fill(inArr, 0L)
        setBit("clockChannel_sink_valid", true)
        setBit("clockChannel_sink_bits_clkA", a < 3)
        setBit("clockChannel_sink_bits_clkB", a == 3) // switch to clkB on next cycle!
        setBit("clkA_wen_sink_valid", true); setBit("clkA_wen_sink_bits", true)
        setBit("clkA_addr_sink_valid", true); setBus("clkA_addr_sink_bits", 2, a)
        setBit("clkA_wdata_sink_valid", true); setBus("clkA_wdata_sink_bits", 16, 0xa000L + a)
        setBit("clkA_rdata_source_ready", true)
        // Hostile clkB inputs MUST NOT write uB while clkB is gated off!
        setBit("clkB_wen_sink_valid", true); setBit("clkB_wen_sink_bits", true)
        setBit("clkB_addr_sink_valid", true); setBus("clkB_addr_sink_bits", 2, a)
        setBit("clkB_wdata_sink_valid", true); setBus("clkB_wdata_sink_bits", 16, 0xdeadL)
        setBit("clkB_rdata_source_ready", true)
        hostStep()
      assert(ramA.toVector == Vector(0xa000L, 0xa001L, 0xa002L, 0xa003L))
      assert(ramB.toVector == Vector(0L, 0L, 0L, 0L))

      // 4. Tick ONLY clkB for 4 cycles (writing 0xB000..0xB003 to uB while driving hostile clkA_wen=1, 0xBEEF!)
      for a <- 0 until 4 do
        java.util.Arrays.fill(inArr, 0L)
        setBit("clockChannel_sink_valid", true)
        setBit("clockChannel_sink_bits_clkA", false)
        setBit("clockChannel_sink_bits_clkB", a < 3)
        setBit("clkA_wen_sink_valid", true); setBit("clkA_wen_sink_bits", true)
        setBit("clkA_addr_sink_valid", true); setBus("clkA_addr_sink_bits", 2, a)
        setBit("clkA_wdata_sink_valid", true); setBus("clkA_wdata_sink_bits", 16, 0xbeefL)
        setBit("clkA_rdata_source_ready", true)
        setBit("clkB_wen_sink_valid", true); setBit("clkB_wen_sink_bits", true)
        setBit("clkB_addr_sink_valid", true); setBus("clkB_addr_sink_bits", 2, a)
        setBit("clkB_wdata_sink_valid", true); setBus("clkB_wdata_sink_bits", 16, 0xb000L + a)
        setBit("clkB_rdata_source_ready", true)
        hostStep()
      assert(ramA.toVector == Vector(0xa000L, 0xa001L, 0xa002L, 0xa003L))
      assert(ramB.toVector == Vector(0xb000L, 0xb001L, 0xb002L, 0xb003L))

      // 5. Freeze-Mode Drain BOTH uA (sel=0) and uB (sel=1) bit-for-bit!
      for sel <- 0 to 1; a <- 0 until 4 do
        java.util.Arrays.fill(inArr, 0L)
        setBit("fame_mem_drain_en", true)
        setBus("fame_mem_drain_sel", 1, sel)
        setBus("fame_mem_drain_addr", 2, a)
        hostStep()
        val res = hostStep()
        val got = getBus(res, "fame_mem_drain_data", 16)
        val exp = (if sel == 0 then 0xa000L else 0xb000L) + a
        assert(got == exp)

      // 6. Freeze-Mode Restore BOTH uA and uB, then re-drain bit-for-bit!
      for sel <- 0 to 1; a <- 0 until 4 do
        java.util.Arrays.fill(inArr, 0L)
        setBit("fame_mem_drain_en", true)
        setBus("fame_mem_drain_sel", 1, sel)
        setBus("fame_mem_drain_addr", 2, a)
        setBit("fame_mem_drain_we", true)
        setBus("fame_mem_drain_wdata", 64, (if sel == 0 then 0x1110L else 0x2220L) + a)
        hostStep()
      for sel <- 0 to 1; a <- 0 until 4 do
        java.util.Arrays.fill(inArr, 0L)
        setBit("fame_mem_drain_en", true)
        setBus("fame_mem_drain_sel", 1, sel)
        setBus("fame_mem_drain_addr", 2, a)
        hostStep()
        val res = hostStep()
        val got = getBus(res, "fame_mem_drain_data", 16)
        val exp = (if sel == 0 then 0x1110L else 0x2220L) + a
        assert(got == exp)
end FameAdversarialFuzzSpec
