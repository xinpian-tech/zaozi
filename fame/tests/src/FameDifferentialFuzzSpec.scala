// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.zaozi.fame.ir.*
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*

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
import utest.*

import java.lang.foreign.Arena
import scala.collection.mutable
import scala.util.Random

/** Pure-Scala differential & metamorphic fuzz suite for FAME passes (`LtlSynthesisPass`, `ProbeWiringHelper`,
  * `SignalExtractPass`, `StateSnapshotPass`, `GoldenGatePipeline`) with zero external tool dependencies.
  *
  *   1. Bounded SERE/LTL AST differential fuzzer vs an independent IEEE 1800-2017 finite-trace reference evaluator +
  *      `cse,canonicalize` pass-order invariance.
  *   2. Unbounded SERE/LTL metamorphic + `cse,canonicalize` + Verilog compilation fuzzer.
  *   3. Multi-level hierarchical IR topology fuzzer (hostile dotted/escaped/empty/duplicate sibling instance names,
  *      `when`/`else` branches, `layerblock`, multi-clock, module reuse) vs flat ground-truth reference circuits.
  *   4. Preflight zero-mutation fuzzer across mixed-ownership, derived clocks, and malformed LTL IR.
  */
object FameDifferentialFuzzSpec extends TestSuite:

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
      throw new IllegalStateException(s"MLIR parse failed for:\n$src")
    mod

  private def printIr(
    op: Operation
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    op.print(s => sb.append(s))
    sb.toString()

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
    mod:         MlirModule,
    modName:     String,
    lowerProbes: Boolean = true
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    if lowerProbes then GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation))
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "fuzz.fir").succeeded, "firtool lowFIRRTLToHW failed")
      if pm.runOnOp(mod.getOperation).failed then
        throw new IllegalStateException("lowerToTs FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, modName)

  /** Exposes every output of every `FameLtlMonitor_*` instantiated in `topName` as a top-level port `out_<tag>`,
    * returning the list of `(outPortName, LtlMonitorOutputDesc)`.
    */
  private def exposeAllMonitorOutputs(
    circuit: Operation,
    topName: String
  )(
    using Arena,
    Context
  ): Vector[(String, LtlSynthesisPass.LtlMonitorOutputDesc)] =
    val graph   = InstanceGraph.build(circuit)
    val topMod  = graph.moduleByName(topName)
    val topBody = FirrtlIrUtils.moduleBody(topMod)
    val out     = mutable.ArrayBuffer.empty[(String, LtlSynthesisPass.LtlMonitorOutputDesc)]
    var idx     = 0
    for inst <- graph.instancesIn(topMod) do
      val descAttr = inst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !descAttr.isNull && descAttr.isString then
        val descs  = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](descAttr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(inst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val portName = s"out_mon_$idx"
          idx += 1
          val pOut     = FirrtlIrUtils.appendPortToModule(
            topMod,
            portName,
            1.getUInt,
            FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(topBody, pOut, inst.getResult(iPorts(d.portName).toLong), FirrtlIrUtils.unknownLoc)
          out += ((portName, d))
    out.toVector

  // ==========================================================================
  // Independent IEEE 1800-2017 Finite-Trace Reference Engine (ZERO shared code with LtlSynthesisPass!)
  // ==========================================================================
  private enum AtomExpr:
    case Var(idx: Int) // 0=a, 1=b, 2=c
    case NotVar(idx: Int)
    case Const(v: Boolean)
    case AndVars(i: Int, j: Int)
    case OrVars(i: Int, j: Int)

  private enum FuzzSeq:
    case SAtom(atom: AtomExpr)
    case SDelay(inner: FuzzSeq, delay: Int, extraOpt: Option[Int]) // leading ##[delay : delay+extra] inner
    case SConcat(lhs: FuzzSeq, rhs: FuzzSeq) // IEEE ##0 fusion (firrtl.int.ltl.concat)
    case SSeqDelay(lhs: FuzzSeq, delay: Int, extra: Int, rhs: FuzzSeq) // IEEE lhs ##[delay : delay+extra] rhs
    case SRepeat(inner: FuzzSeq, base: Int, moreOpt: Option[Int])
    case SAnd(lhs: FuzzSeq, rhs: FuzzSeq)
    case SOr(lhs: FuzzSeq, rhs: FuzzSeq)
    case SIntersect(lhs: FuzzSeq, rhs: FuzzSeq)
    case SGoto(atom: AtomExpr, base: Int, more: Int)
    case SNonConsec(atom: AtomExpr, base: Int, more: Int)

  private enum FuzzProp:
    case PSeq(seq: FuzzSeq)
    case PNot(inner: FuzzProp)
    case PAnd(lhs: FuzzProp, rhs: FuzzProp)
    case POr(lhs: FuzzProp, rhs: FuzzProp)
    case PImp(ante: FuzzSeq, cons: FuzzProp) // ante |-> cons
    case PNonOverlapImp(ante: FuzzSeq, cons: FuzzProp) // ante |=> cons
    case PImplies(lhs: FuzzProp, rhs: FuzzProp) // prop-level `implies` (supports sequence-LHS!)
    case PAlways(inner: FuzzProp)
    case PEventually(inner: FuzzProp)
    case PUntil(lhs: FuzzProp, rhs: FuzzProp)

  private enum WhenGuardMode:
    case Unconditional
    case WhenThen       // firrtl.when %g
    case WhenElse       // firrtl.when %g {} else { ... }
    case NestedWhenThen // firrtl.when %g { firrtl.when %c { ... } }

  private final case class FuzzVerifCase(
    label:      String,
    kind:       String, // "Assert" | "Cover" | "Assume"
    prop:       FuzzProp,
    guardMode:  WhenGuardMode,
    hasVerifEn: Boolean)

  private def evalAtom(atom: AtomExpr, a: Boolean, b: Boolean, c: Boolean): Boolean =
    def v(i: Int): Boolean = i match
      case 0 => a
      case 1 => b
      case _ => c
    atom match
      case AtomExpr.Var(i)        => v(i)
      case AtomExpr.NotVar(i)     => !v(i)
      case AtomExpr.Const(k)      => k
      case AtomExpr.AndVars(i, j) => v(i) && v(j)
      case AtomExpr.OrVars(i, j)  => v(i) || v(j)

  /** Independent IEEE 1800-2017 §16.9 finite-trace sequence matcher.
    *
    * Given a finite trace of length `len` (`0 .. len - 1`), computes the exact set of match endpoints `e` (where
    * `e = start - 1` denotes an empty match starting at `start`, and `e <= len - 1`).
    */
  private def refEvalSeqEndpoints(
    seq:     FuzzSeq,
    a:       Int => Boolean,
    b:       Int => Boolean,
    c:       Int => Boolean,
    start:   Int,
    len:     Int,
    wildGtT: Int = Int.MaxValue
  ): Set[Int] =
    if start > len then Set.empty
    else
      seq match
        case FuzzSeq.SAtom(atom) =>
          // Causal SVA clock sampling: any atom (including `1'b0`) at tick `start > wildGtT` has NOT been sampled yet
          // at observation tick `wildGtT`, so it remains potentially satisfiable until its clock edge arrives!
          if start < len && (start > wildGtT || evalAtom(atom, a(start), b(start), c(start))) then Set(start)
          else Set.empty

        case FuzzSeq.SDelay(inner, delay, extraOpt) =>
          // IEEE 1800-2017 §16.9.2: leading `##[delay : hi] inner`
          // If `inner` matches non-empty at `e >= start + step`, endpoint is `e`.
          // If `inner` matches empty at `start + step` (i.e. `e = start + step - 1`),
          //   when `step == 0` it stays empty (`start - 1`); when `step >= 1` it ends at `start + step - 1`.
          // Notice `start + step - 1` naturally unifies both cases!
          val hi  = extraOpt.map(ex => delay + ex).getOrElse(len - start)
          val out = mutable.HashSet.empty[Int]
          var d   = delay
          while d <= hi && start + d <= len do
            out ++= refEvalSeqEndpoints(inner, a, b, c, start + d, len, wildGtT)
            d += 1
          out.toSet

        case FuzzSeq.SConcat(lhs, rhs) =>
          // IEEE 1800-2017 §16.9.2.1 `lhs ##0 rhs` (fusion): requires 1 overlapping tick (`e1 >= start`, `e2 >= e1`).
          val lEnds = refEvalSeqEndpoints(lhs, a, b, c, start, len, wildGtT)
          val out   = mutable.HashSet.empty[Int]
          for e1 <- lEnds if e1 >= start do
            for e2 <- refEvalSeqEndpoints(rhs, a, b, c, e1, len, wildGtT) if e2 >= e1 do out += e2
          out.toSet

        case FuzzSeq.SSeqDelay(lhs, delay, extra, rhs) =>
          // IEEE 1800-2017 §16.9.2 `lhs ##[delay : delay+extra] rhs` (encoded via clocked_repeat(concat(lhs, clocked_delay(rhs, d, ex)), 1, 0)):
          val lEnds = refEvalSeqEndpoints(lhs, a, b, c, start, len, wildGtT)
          val out   = mutable.HashSet.empty[Int]
          for e1 <- lEnds do
            val lEmpty = e1 == start - 1
            var step   = delay
            while step <= delay + extra do
              if !lEmpty then
                // Non-empty lhs ending at `e1`: rhs starts at `e1 + step`
                if step == 0 then
                  // `##0` fusion requires non-empty rhs (`e2 >= e1`)
                  for e2 <- refEvalSeqEndpoints(rhs, a, b, c, e1, len, wildGtT) if e2 >= e1 do out += e2
                else
                  // `step >= 1`: if rhs matches empty (`e2 = e1 + step - 1 >= e1`), it ends at `e1 + step - 1`!
                  if e1 + step <= len then out ++= refEvalSeqEndpoints(rhs, a, b, c, e1 + step, len, wildGtT)
              else
                // Empty lhs (`e1 = start - 1`): IEEE §16.9.2 `empty ##0 rhs` has NO match; `empty ##step rhs` (step >= 1)
                // shifts `rhs` by `step - 1` cycles (`rhs` starts at `start + step - 1`)!
                if step >= 1 && start + step - 1 <= len then
                  for e2 <- refEvalSeqEndpoints(rhs, a, b, c, start + step - 1, len, wildGtT) do
                    if e2 >= start + step - 1 then out += e2
                    else if step == 1 then out += (start - 1) // empty ##1 empty = empty!
                    else out += (start + step - 2)            // empty ##step empty (step >= 2) ends at start + step - 2
              step += 1
          out.toSet

        case FuzzSeq.SRepeat(inner, base, moreOpt) =>
          // Bounded repetition `s[*base : base+more]` (or unbounded up to `len`)
          val maxReps = moreOpt.map(m => base + m).getOrElse(len - start + 1)
          var curEnds = Set(start - 1) // 0 repetitions = empty match ending at start - 1
          val out     = mutable.HashSet.empty[Int]
          if base == 0 then out ++= curEnds
          var rep     = 1
          while rep <= maxReps && curEnds.nonEmpty do
            val nextEnds = mutable.HashSet.empty[Int]
            for e <- curEnds do nextEnds ++= refEvalSeqEndpoints(inner, a, b, c, e + 1, len, wildGtT)
            curEnds = nextEnds.toSet
            if rep >= base then out ++= curEnds
            rep += 1
          out.toSet

        case FuzzSeq.SAnd(lhs, rhs) =>
          // IEEE 1800-2017 §16.9.5: both match from `start`, endpoint is `max(e1, e2)`
          val lEnds = refEvalSeqEndpoints(lhs, a, b, c, start, len, wildGtT)
          val rEnds = refEvalSeqEndpoints(rhs, a, b, c, start, len, wildGtT)
          for e1 <- lEnds; e2 <- rEnds yield math.max(e1, e2)

        case FuzzSeq.SOr(lhs, rhs) =>
          refEvalSeqEndpoints(lhs, a, b, c, start, len, wildGtT) ++
            refEvalSeqEndpoints(rhs, a, b, c, start, len, wildGtT)

        case FuzzSeq.SIntersect(lhs, rhs) =>
          refEvalSeqEndpoints(lhs, a, b, c, start, len, wildGtT)
            .intersect(refEvalSeqEndpoints(rhs, a, b, c, start, len, wildGtT))

        case FuzzSeq.SGoto(atom, base, more) =>
          // `atom[->base:base+more]`: ends on the k-th occurrence of `atom` (`base <= k <= base+more`)
          val hi  = base + more
          val out = mutable.HashSet.empty[Int]
          var cnt = 0
          var t   = start
          while t < len && cnt <= hi do
            if evalAtom(atom, a(t), b(t), c(t)) then
              cnt += 1
              if cnt >= base && cnt <= hi then out += t
            t += 1
          out.toSet

        case FuzzSeq.SNonConsec(atom, base, more) =>
          // `atom[=base:base+more]`: matches at any t >= start with `base <= count(atom in start..t) <= base+more`
          val hi  = base + more
          val out = mutable.HashSet.empty[Int]
          var cnt = 0
          var t   = start
          while t < len && cnt <= hi do
            if evalAtom(atom, a(t), b(t), c(t)) then cnt += 1
            if cnt >= base && cnt <= hi then out += t
            t += 1
          out.toSet

  /** Maximum finite horizon (offset from start tick) of a bounded `FuzzSeq`, or `None` if unbounded. */
  private def seqHorizon(seq: FuzzSeq): Option[Int] = seq match
    case FuzzSeq.SAtom(_)                => Some(0)
    case FuzzSeq.SDelay(in, d, Some(ex)) => seqHorizon(in).map(h => d + ex + h)
    case FuzzSeq.SDelay(_, _, None)      => None
    case FuzzSeq.SConcat(l, r)           =>
      for hl <- seqHorizon(l); hr <- seqHorizon(r) yield hl + hr
    case FuzzSeq.SSeqDelay(l, d, ex, r)  =>
      for hl <- seqHorizon(l); hr <- seqHorizon(r) yield hl + d + ex + hr
    case FuzzSeq.SRepeat(in, b, Some(m)) =>
      if b + m == 0 then Some(0)
      else seqHorizon(in).map(h => math.max(0, (b + m) * (h + 1) - 1))
    case FuzzSeq.SRepeat(_, _, None)     => None
    case FuzzSeq.SAnd(l, r)              => for hl <- seqHorizon(l); hr <- seqHorizon(r) yield math.max(hl, hr)
    case FuzzSeq.SOr(l, r)               => for hl <- seqHorizon(l); hr <- seqHorizon(r) yield math.max(hl, hr)
    case FuzzSeq.SIntersect(l, r)        => for hl <- seqHorizon(l); hr <- seqHorizon(r) yield math.min(hl, hr)
    case FuzzSeq.SGoto(_, _, _)          => None
    case FuzzSeq.SNonConsec(_, _, _)     => None

  private def propHorizon(prop: FuzzProp): Option[Int] = prop match
    case FuzzProp.PSeq(s)              => seqHorizon(s)
    case FuzzProp.PNot(p)              => propHorizon(p)
    case FuzzProp.PAnd(l, r)           => for hl <- propHorizon(l); hr <- propHorizon(r) yield math.max(hl, hr)
    case FuzzProp.POr(l, r)            => for hl <- propHorizon(l); hr <- propHorizon(r) yield math.max(hl, hr)
    case FuzzProp.PImp(a, c)           => for ha <- seqHorizon(a); hc <- propHorizon(c) yield ha + hc
    case FuzzProp.PNonOverlapImp(a, c) => for ha <- seqHorizon(a); hc <- propHorizon(c) yield ha + 1 + hc
    case FuzzProp.PImplies(l, r)       => for hl <- propHorizon(l); hr <- propHorizon(r) yield math.max(hl, hr)
    case FuzzProp.PAlways(_)           => None
    case FuzzProp.PEventually(_)       => None
    case FuzzProp.PUntil(_, _)         => None

  /** Independent IEEE 1800-2017 operational 3-valued (Kleene) online evaluator at observation tick `obsT`.
    *
    * Causal time invariant: a sequence endpoint `e` CANNOT be reached before tick `e` (`e <= obsT`), even for
    * data-independent sequences like `##2 c[*0]` or `##1 1`. A sequence is definitely `TFalse` at `obsT` iff no
    * continuation on ticks `(obsT + 1) .. endTick` can ever produce a match; it is `TTrue` iff an endpoint `e <= obsT`
    * has ALREADY matched; otherwise `TUnknown` (still in flight).
    */
  private enum RefTri:
    case TFalse, TTrue, TUnknown

  private def rtNot(x: RefTri): RefTri = x match
    case RefTri.TTrue    => RefTri.TFalse
    case RefTri.TFalse   => RefTri.TTrue
    case RefTri.TUnknown => RefTri.TUnknown

  private def rtAnd(x: RefTri, y: RefTri): RefTri = (x, y) match
    case (RefTri.TFalse, _) | (_, RefTri.TFalse) => RefTri.TFalse
    case (RefTri.TTrue, RefTri.TTrue)            => RefTri.TTrue
    case _                                       => RefTri.TUnknown

  private def rtOr(x: RefTri, y: RefTri): RefTri = (x, y) match
    case (RefTri.TTrue, _) | (_, RefTri.TTrue) => RefTri.TTrue
    case (RefTri.TFalse, RefTri.TFalse)        => RefTri.TFalse
    case _                                     => RefTri.TUnknown

  private def refEvalBoundedPropAt(
    prop:   FuzzProp,
    aM:     Int,
    bM:     Int,
    cM:     Int,
    start:  Int,
    obsT:   Int,
    maxEnd: Int
  ): (RefTri, RefTri) = // (truth, nonVacuous)
    def bit(m: Int, k: Int): Boolean = ((m >> k) & 1) != 0

    def evalSeqAt(seq: FuzzSeq, s: Int): (Set[Int], Set[Int]) =
      // Returns `(alreadyMatchedEndsAtObsT, maybeFutureEndsGtObsT)` using universal enumeration over future ticks.
      val h          = seqHorizon(seq).get
      val endTick    = math.min(maxEnd, s + h)
      val matchedNow =
        refEvalSeqEndpoints(seq, k => bit(aM, k), k => bit(bM, k), k => bit(cM, k), s, math.min(obsT + 1, endTick + 1))
          .filter(_ <= obsT)
      val futureEnds = mutable.HashSet.empty[Int]
      if obsT < endTick then
        // Causal upper-bound reachability: all future ticks `k > obsT` are unsampled (`wildGtT = obsT`), so any
        // structurally reachable future endpoint (including `Const(false)` at `k > obsT`) remains in flight until `k`!
        for
          e <-
            refEvalSeqEndpoints(seq, k => bit(aM, k), k => bit(bM, k), k => bit(cM, k), s, endTick + 1, wildGtT = obsT)
          if e > obsT
        do futureEnds += e
      (matchedNow, futureEnds.toSet)

    prop match
      case FuzzProp.PSeq(s) =>
        val (nowEnds, futEnds) = evalSeqAt(s, start)
        if nowEnds.nonEmpty then (RefTri.TTrue, RefTri.TTrue)
        else if futEnds.isEmpty then (RefTri.TFalse, RefTri.TTrue)
        else (RefTri.TUnknown, RefTri.TTrue)

      case FuzzProp.PNot(inner) =>
        val (t, nv) = refEvalBoundedPropAt(inner, aM, bM, cM, start, obsT, maxEnd)
        (rtNot(t), nv)

      case FuzzProp.PAnd(l, r) =>
        val (tl, nvl) = refEvalBoundedPropAt(l, aM, bM, cM, start, obsT, maxEnd)
        val (tr, nvr) = refEvalBoundedPropAt(r, aM, bM, cM, start, obsT, maxEnd)
        (rtAnd(tl, tr), rtOr(nvl, nvr))

      case FuzzProp.POr(l, r) =>
        val (tl, nvl) = refEvalBoundedPropAt(l, aM, bM, cM, start, obsT, maxEnd)
        val (tr, nvr) = refEvalBoundedPropAt(r, aM, bM, cM, start, obsT, maxEnd)
        (rtOr(tl, tr), rtOr(nvl, nvr))

      case FuzzProp.PImp(ante, cons) =>
        val (nowEnds, futEnds) = evalSeqAt(ante, start)
        var truth: RefTri = if futEnds.isEmpty then RefTri.TTrue else RefTri.TUnknown
        var nv:    RefTri = if futEnds.isEmpty then RefTri.TFalse else RefTri.TUnknown
        for e <- nowEnds do
          val cStart    = math.max(start, e)
          val (ct, cnv) = refEvalBoundedPropAt(cons, aM, bM, cM, cStart, obsT, maxEnd)
          truth = rtAnd(truth, ct)
          nv = rtOr(nv, cnv)
        (truth, nv)

      case FuzzProp.PNonOverlapImp(ante, cons) =>
        val shiftSeq           = FuzzSeq.SSeqDelay(ante, 1, 0, FuzzSeq.SAtom(AtomExpr.Const(true)))
        val (nowEnds, futEnds) = evalSeqAt(shiftSeq, start)
        var truth: RefTri = if futEnds.isEmpty then RefTri.TTrue else RefTri.TUnknown
        var nv:    RefTri = if futEnds.isEmpty then RefTri.TFalse else RefTri.TUnknown
        for e <- nowEnds do
          val cStart    = math.max(start, e)
          val (ct, cnv) = refEvalBoundedPropAt(cons, aM, bM, cM, cStart, obsT, maxEnd)
          truth = rtAnd(truth, ct)
          nv = rtOr(nv, cnv)
        (truth, nv)

      case FuzzProp.PImplies(lhs, rhs) =>
        val (t1, nv1) = refEvalBoundedPropAt(lhs, aM, bM, cM, start, obsT, maxEnd)
        val (t2, nv2) = refEvalBoundedPropAt(rhs, aM, bM, cM, start, obsT, maxEnd)
        val truth     = rtOr(rtNot(t1), t2)
        val nv        = rtAnd(t1, rtAnd(nv1, nv2))
        (truth, nv)

      case _ => throw new IllegalStateException(s"Unexpected unbounded prop in bounded oracle: $prop")

  /** Computes the exact bitmask of ticks `t in 0 until simTicks` where `verifCase` fires (`Assert`/`Assume` fail or
    * `Cover` hit) using the causal 3-valued operational evaluator above.
    */
  private def refBoundedPulseMask(
    vc:       FuzzVerifCase,
    aM:       Int,
    bM:       Int,
    cM:       Int,
    gM:       Int,
    eM:       Int,
    simTicks: Int
  ): Int =
    val h = propHorizon(vc.prop).get
    val isCover = vc.kind == "Cover"
    val guarded = vc.guardMode != WhenGuardMode.Unconditional
    def bit(m: Int, t: Int): Boolean = ((m >> t) & 1) != 0
    def startActive(s: Int): Boolean = vc.guardMode match
      case WhenGuardMode.Unconditional  => true
      case WhenGuardMode.WhenThen       => bit(gM, s)
      case WhenGuardMode.WhenElse       => !bit(gM, s)
      case WhenGuardMode.NestedWhenThen => bit(gM, s) && bit(cM, s)

    var pulseMask = 0
    var s         = 0
    while s < simTicks do
      if startActive(s) && (!vc.hasVerifEn || bit(eM, s)) then
        val maxEnd = s + h
        var t      = s
        var fired  = false
        var active = true
        while t < simTicks && !fired && active do
          if vc.hasVerifEn && !bit(eM, t) then active = false // disable iff aborts attempt cleanly!
          else
            val (tr, nv) = refEvalBoundedPropAt(vc.prop, aM, bM, cM, s, t, maxEnd)
            val hitNow   =
              if isCover then
                // Guarded `when` Cover behaves as `(@(clk) guard) and P` -> IEEE §16.14.8(a,f) non-vacuous whenever P holds!
                if guarded then tr == RefTri.TTrue
                else tr == RefTri.TTrue && nv == RefTri.TTrue
              else tr == RefTri.TFalse
            if hitNow then
              pulseMask |= (1 << t)
              fired = true
          t += 1
      s += 1
    pulseMask

  // ==========================================================================
  // FIRRTL MLIR Emitter for FuzzSeq / FuzzProp (matching Zaozi SVAApi lowering)
  // ==========================================================================
  private final class MlirEmitter(clkVar: String = "%clock"):
    private val lines = mutable.ArrayBuffer.empty[String]
    private var next  = 0
    private def fresh(pfx: String): String =
      val s = s"%${pfx}_$next"
      next += 1
      s

    def resultLines: String = lines.mkString("\n")

    def emitAtom(atom: AtomExpr): String = atom match
      case AtomExpr.Var(0)        => "%a"
      case AtomExpr.Var(1)        => "%b"
      case AtomExpr.Var(_)        => "%c"
      case AtomExpr.NotVar(i)     =>
        val v = emitAtom(AtomExpr.Var(i))
        val r = fresh("notv")
        lines += s"    $r = firrtl.not $v : (!firrtl.uint<1>) -> !firrtl.uint<1>"
        r
      case AtomExpr.Const(k)      =>
        val r = fresh("cst")
        lines += s"    $r = firrtl.constant ${if k then 1 else 0} : !firrtl.uint<1>"
        r
      case AtomExpr.AndVars(i, j) =>
        val vi = emitAtom(AtomExpr.Var(i))
        val vj = emitAtom(AtomExpr.Var(j))
        val r  = fresh("andv")
        lines += s"    $r = firrtl.and $vi, $vj : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        r
      case AtomExpr.OrVars(i, j)  =>
        val vi = emitAtom(AtomExpr.Var(i))
        val vj = emitAtom(AtomExpr.Var(j))
        val r  = fresh("orv")
        lines += s"    $r = firrtl.or $vi, $vj : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        r

    def emitSeq(seq: FuzzSeq): String = seq match
      case FuzzSeq.SAtom(atom) =>
        val v = emitAtom(atom)
        val r = fresh("atm")
        lines += s"""    $r = "firrtl.int.ltl.clocked_atom"($v, $clkVar) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

      case FuzzSeq.SDelay(in, d, exOpt) =>
        val iv = emitSeq(in)
        val r  = fresh("dly")
        val la = exOpt.map(ex => s", length = $ex : i64").getOrElse("")
        lines += s"""    $r = "firrtl.int.ltl.clocked_delay"($iv, $clkVar) <{delay = $d : i64, edge = 0 : i32$la}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

      case FuzzSeq.SConcat(l, r) =>
        val lv  = emitSeq(l)
        val rv  = emitSeq(r)
        val res = fresh("cat")
        lines += s"    $res = firrtl.int.ltl.concat $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzSeq.SSeqDelay(l, d, ex, r) =>
        // Same encoding as `SVAApi`: `clocked_repeat(concat(l, clocked_delay(r, d, ex)), base=1, more=0)`
        val lv  = emitSeq(l)
        val rv  = emitSeq(r)
        val dr  = fresh("sdly")
        lines += s"""    $dr = "firrtl.int.ltl.clocked_delay"($rv, $clkVar) <{delay = $d : i64, edge = 0 : i32, length = $ex : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        val cat = fresh("scat")
        lines += s"    $cat = firrtl.int.ltl.concat $lv, $dr : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        val wrp = fresh("swrp")
        lines += s"""    $wrp = "firrtl.int.ltl.clocked_repeat"($cat, $clkVar) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        wrp

      case FuzzSeq.SRepeat(in, b, mOpt) =>
        val iv = emitSeq(in)
        val r  = fresh("rep")
        val ma = mOpt.map(m => s", more = $m : i64").getOrElse("")
        lines += s"""    $r = "firrtl.int.ltl.clocked_repeat"($iv, $clkVar) <{base = $b : i64, edge = 0 : i32$ma}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

      case FuzzSeq.SAnd(l, r) =>
        val lv  = emitSeq(l)
        val rv  = emitSeq(r)
        val res = fresh("sand")
        lines += s"    $res = firrtl.int.ltl.and $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzSeq.SOr(l, r) =>
        val lv  = emitSeq(l)
        val rv  = emitSeq(r)
        val res = fresh("sor")
        lines += s"    $res = firrtl.int.ltl.or $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzSeq.SIntersect(l, r) =>
        val lv  = emitSeq(l)
        val rv  = emitSeq(r)
        val res = fresh("sisc")
        lines += s"    $res = firrtl.int.ltl.intersect $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzSeq.SGoto(atom, b, m) =>
        val av = emitAtom(atom)
        val r  = fresh("goto")
        lines += s"""    $r = "firrtl.int.ltl.clocked_goto_repeat"($av, $clkVar) <{base = $b : i64, edge = 0 : i32, more = $m : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

      case FuzzSeq.SNonConsec(atom, b, m) =>
        val av = emitAtom(atom)
        val r  = fresh("nonc")
        lines += s"""    $r = "firrtl.int.ltl.clocked_non_consecutive_repeat"($av, $clkVar) <{base = $b : i64, edge = 0 : i32, more = $m : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

    def emitProp(prop: FuzzProp): String = prop match
      case FuzzProp.PSeq(s) => emitSeq(s)

      case FuzzProp.PNot(in) =>
        val iv = emitProp(in)
        val r  = fresh("pnot")
        lines += s"    $r = firrtl.int.ltl.not $iv : (!firrtl.uint<1>) -> !firrtl.uint<1>"
        r

      case FuzzProp.PAnd(l, r) =>
        val lv  = emitProp(l)
        val rv  = emitProp(r)
        val res = fresh("pand")
        lines += s"    $res = firrtl.int.ltl.and $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzProp.POr(l, r) =>
        val lv  = emitProp(l)
        val rv  = emitProp(r)
        val res = fresh("por")
        lines += s"    $res = firrtl.int.ltl.or $lv, $rv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzProp.PImp(ante, cons) =>
        val av  = emitSeq(ante)
        val cv  = emitProp(cons)
        val res = fresh("pimp")
        lines += s"    $res = firrtl.int.ltl.implication $av, $cv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzProp.PNonOverlapImp(ante, cons) =>
        // Same encoding as `SVAApi.scala` `|=>`: `clocked_repeat(concat(ante, clocked_delay(1, delay=1, length=0)), 1, 0) |-> cons`
        val av  = emitSeq(ante)
        val c1  = emitSeq(FuzzSeq.SAtom(AtomExpr.Const(true)))
        val d1  = fresh("d1")
        lines += s"""    $d1 = "firrtl.int.ltl.clocked_delay"($c1, $clkVar) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        val cat = fresh("ncat")
        lines += s"    $cat = firrtl.int.ltl.concat $av, $d1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        val wrp = fresh("nwrp")
        lines += s"""    $wrp = "firrtl.int.ltl.clocked_repeat"($cat, $clkVar) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        val cv  = emitProp(cons)
        val res = fresh("nimp")
        lines += s"    $res = firrtl.int.ltl.implication $wrp, $cv : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzProp.PImplies(lhs, rhs) =>
        val lv  = emitProp(lhs)
        val rv  = emitProp(rhs)
        val res = fresh("imp")
        lines += s"""    $res = "firrtl.int.ltl.implies"($lv, $rv) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        res

      case FuzzProp.PAlways(in) =>
        val iv  = emitProp(in)
        val n1  = fresh("alwn1")
        lines += s"    $n1 = firrtl.int.ltl.not $iv : (!firrtl.uint<1>) -> !firrtl.uint<1>"
        val ev  = fresh("alwev")
        lines += s"""    $ev = "firrtl.int.ltl.clocked_eventually"($n1, $clkVar) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        val res = fresh("alw")
        lines += s"    $res = firrtl.int.ltl.not $ev : (!firrtl.uint<1>) -> !firrtl.uint<1>"
        res

      case FuzzProp.PEventually(in) =>
        val iv = emitProp(in)
        val r  = fresh("evt")
        lines += s"""    $r = "firrtl.int.ltl.clocked_eventually"($iv, $clkVar) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>"""
        r

      case FuzzProp.PUntil(l, r) =>
        val lv  = emitProp(l)
        val rv  = emitProp(r)
        val res = fresh("unt")
        lines += s"""    $res = "firrtl.int.ltl.clocked_until"($lv, $clkVar, $rv) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>"""
        res

    def emitVerif(vc: FuzzVerifCase): Unit =
      val opName = vc.kind match
        case "Assert" => "firrtl.int.verif.assert"
        case "Cover"  => "firrtl.int.verif.cover"
        case _        => "firrtl.int.verif.assume"
      def emitBody(indent: String): Unit =
        val pv = emitProp(vc.prop)
        if vc.hasVerifEn then
          lines += s"""$indent$opName $pv, %en {label = "${vc.label}"} : !firrtl.uint<1>, !firrtl.uint<1>"""
        else lines += s"""$indent$opName $pv {label = "${vc.label}"} : !firrtl.uint<1>"""

      vc.guardMode match
        case WhenGuardMode.Unconditional  =>
          emitBody("    ")
        case WhenGuardMode.WhenThen       =>
          lines += "    firrtl.when %g : !firrtl.uint<1> {"
          emitBody("      ")
          lines += "    }"
        case WhenGuardMode.WhenElse       =>
          lines += "    firrtl.when %g : !firrtl.uint<1> {"
          lines += "    } else {"
          emitBody("      ")
          lines += "    }"
        case WhenGuardMode.NestedWhenThen =>
          lines += "    firrtl.when %g : !firrtl.uint<1> {"
          lines += "      firrtl.when %c : !firrtl.uint<1> {"
          emitBody("        ")
          lines += "      }"
          lines += "    }"

  // ==========================================================================
  // Random AST Generators
  // ==========================================================================
  private def randAtom(rng: Random): AtomExpr =
    rng.nextInt(10) match
      case 0 | 1 => AtomExpr.Var(0)
      case 2 | 3 => AtomExpr.Var(1)
      case 4     => AtomExpr.Var(2)
      case 5     => AtomExpr.NotVar(rng.nextInt(3))
      case 6     => AtomExpr.AndVars(rng.nextInt(2), 1 + rng.nextInt(2))
      case 7     => AtomExpr.OrVars(rng.nextInt(2), 1 + rng.nextInt(2))
      case 8     => AtomExpr.Const(true)
      case _     => AtomExpr.Const(false)

  private def randBoundedSeq(rng: Random, depth: Int): FuzzSeq =
    if depth <= 0 then FuzzSeq.SAtom(randAtom(rng))
    else
      rng.nextInt(9) match
        case 0 => FuzzSeq.SAtom(randAtom(rng))
        case 1 =>
          val d  = rng.nextInt(3)
          val ex = rng.nextInt(2)
          FuzzSeq.SDelay(randBoundedSeq(rng, depth - 1), d, Some(ex))
        case 2 =>
          FuzzSeq.SConcat(randBoundedSeq(rng, depth - 1), randBoundedSeq(rng, depth - 1))
        case 3 =>
          val base = rng.nextInt(2)
          val more = rng.nextInt(2)
          FuzzSeq.SRepeat(randBoundedSeq(rng, depth - 1), base, Some(more))
        case 4 =>
          FuzzSeq.SAnd(randBoundedSeq(rng, depth - 1), randBoundedSeq(rng, depth - 1))
        case 5 =>
          FuzzSeq.SOr(randBoundedSeq(rng, depth - 1), randBoundedSeq(rng, depth - 1))
        case 6 =>
          FuzzSeq.SIntersect(randBoundedSeq(rng, depth - 1), randBoundedSeq(rng, depth - 1))
        case 7 =>
          FuzzSeq.SSeqDelay(
            randBoundedSeq(rng, depth - 1),
            rng.nextInt(3),
            rng.nextInt(2),
            randBoundedSeq(rng, depth - 1)
          )
        case _ =>
          // Specifically stress empty-matchable leading delay & repeat combos!
          val sub = FuzzSeq.SRepeat(FuzzSeq.SAtom(randAtom(rng)), 0, Some(rng.nextInt(2)))
          FuzzSeq.SDelay(sub, 1 + rng.nextInt(2), Some(0))

  private def randBoundedProp(rng: Random, depth: Int): FuzzProp =
    if depth <= 0 then FuzzProp.PSeq(randBoundedSeq(rng, 1))
    else
      rng.nextInt(7) match
        case 0 => FuzzProp.PSeq(randBoundedSeq(rng, depth))
        case 1 => FuzzProp.PNot(randBoundedProp(rng, depth - 1))
        case 2 => FuzzProp.PAnd(randBoundedProp(rng, depth - 1), randBoundedProp(rng, depth - 1))
        case 3 => FuzzProp.POr(randBoundedProp(rng, depth - 1), randBoundedProp(rng, depth - 1))
        case 4 => FuzzProp.PImp(randBoundedSeq(rng, depth - 1), randBoundedProp(rng, depth - 1))
        case 5 => FuzzProp.PNonOverlapImp(randBoundedSeq(rng, depth - 1), randBoundedProp(rng, depth - 1))
        case _ =>
          // Mix both sequence-LHS implies and prop-LHS implies
          val lhs =
            if rng.nextBoolean() then FuzzProp.PSeq(randBoundedSeq(rng, depth - 1))
            else randBoundedProp(rng, depth - 1)
          FuzzProp.PImplies(lhs, randBoundedProp(rng, depth - 1))

  private def randUnboundedSeq(rng: Random, depth: Int): FuzzSeq =
    if depth <= 0 then FuzzSeq.SAtom(randAtom(rng))
    else
      rng.nextInt(8) match
        case 0 => FuzzSeq.SAtom(randAtom(rng))
        case 1 => FuzzSeq.SRepeat(FuzzSeq.SAtom(randAtom(rng)), rng.nextInt(2), None) // [*0:$] or [*1:$]
        case 2 => FuzzSeq.SGoto(randAtom(rng), 1 + rng.nextInt(2), rng.nextInt(2))
        case 3 => FuzzSeq.SNonConsec(randAtom(rng), 1 + rng.nextInt(2), rng.nextInt(2))
        case 4 =>
          val d = rng.nextInt(3)
          FuzzSeq.SDelay(randUnboundedSeq(rng, depth - 1), d, if rng.nextBoolean() then Some(rng.nextInt(2)) else None)
        case 5 => FuzzSeq.SConcat(randUnboundedSeq(rng, depth - 1), randUnboundedSeq(rng, depth - 1))
        case 6 => FuzzSeq.SAnd(randUnboundedSeq(rng, depth - 1), randUnboundedSeq(rng, depth - 1))
        case _ => FuzzSeq.SOr(randUnboundedSeq(rng, depth - 1), randUnboundedSeq(rng, depth - 1))

  private def randUnboundedProp(rng: Random, depth: Int): FuzzProp =
    if depth <= 0 then FuzzProp.PSeq(randUnboundedSeq(rng, 1))
    else
      rng.nextInt(8) match
        case 0 => FuzzProp.PAlways(randBoundedProp(rng, 1))
        case 1 => FuzzProp.PEventually(randBoundedProp(rng, 1))
        case 2 => FuzzProp.PUntil(randBoundedProp(rng, 1), randBoundedProp(rng, 1))
        case 3 => FuzzProp.PImp(randUnboundedSeq(rng, depth - 1), randUnboundedProp(rng, depth - 1))
        case 4 => FuzzProp.PNot(randUnboundedProp(rng, depth - 1))
        case 5 => FuzzProp.PAnd(randUnboundedProp(rng, depth - 1), randUnboundedProp(rng, depth - 1))
        case 6 => FuzzProp.POr(randUnboundedProp(rng, depth - 1), randUnboundedProp(rng, depth - 1))
        case _ => FuzzProp.PSeq(randUnboundedSeq(rng, depth))

  val tests: Tests = Tests:

    test("F1. Bounded SERE/LTL AST Differential Fuzzer vs Independent IEEE 1800-2017 Oracle & cse+canonicalize"):
      val rng        = new Random(0xfa3e1001L)
      val numBatches = 32
      val batchSize  = 12
      val simTicks   = 4
      var accepted   = 0
      var rejected   = 0

      for batchIdx <- 0 until numBatches do
        // Pick bounded cases whose total horizon fits comfortably in exhaustive 3-var future extension (H <= 3)
        val cases = mutable.ArrayBuffer.empty[FuzzVerifCase]
        var tries = 0
        while cases.size < batchSize && tries < 200 do
          tries += 1
          val prop = randBoundedProp(rng, 1 + rng.nextInt(2))
          if propHorizon(prop).exists(_ <= 3) then
            val kind  = rng.nextInt(3) match
              case 0 => "Assert"
              case 1 => "Cover"
              case _ => "Assume"
            val gMode = rng.nextInt(4) match
              case 0 => WhenGuardMode.Unconditional
              case 1 => WhenGuardMode.WhenThen
              case 2 => WhenGuardMode.WhenElse
              case _ => WhenGuardMode.NestedWhenThen
            val hasEn = rng.nextBoolean()
            cases += FuzzVerifCase(s"p_${batchIdx}_${cases.size}", kind, prop, gMode, hasEn)

        // Probe each candidate individually so valid preflight rejections are checked for ZERO IR mutation
        val validCases = mutable.ArrayBuffer.empty[FuzzVerifCase]
        for vc <- cases do
          val em  = new MlirEmitter("%clock")
          em.emitVerif(vc)
          val src =
            s"""module { firrtl.circuit "FuzzTop" {
               |  firrtl.module @FuzzTop(
               |    in %clock: !firrtl.clock,
               |    in %a: !firrtl.uint<1>,
               |    in %b: !firrtl.uint<1>,
               |    in %c: !firrtl.uint<1>,
               |    in %g: !firrtl.uint<1>,
               |    in %en: !firrtl.uint<1>
               |  ) attributes {convention = #firrtl<convention scalarized>} {
               |${em.resultLines}
               |  }
               |} }""".stripMargin
          withContext:
            val mod   = parseOrThrow(src)
            val preIr = printIr(mod.getOperation)
            try
              new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
              validCases += vc
              accepted += 1
            catch
              case _: Throwable =>
                // Preflight rejection MUST leave IR 100% byte-identical!
                assert(printIr(mod.getOperation) == preIr)
                rejected += 1

        if validCases.nonEmpty then
          val em       = new MlirEmitter("%clock")
          validCases.foreach(em.emitVerif)
          val batchSrc =
            s"""module { firrtl.circuit "FuzzTop" {
               |  firrtl.module @FuzzTop(
               |    in %clock: !firrtl.clock,
               |    in %a: !firrtl.uint<1>,
               |    in %b: !firrtl.uint<1>,
               |    in %c: !firrtl.uint<1>,
               |    in %g: !firrtl.uint<1>,
               |    in %en: !firrtl.uint<1>
               |  ) attributes {convention = #firrtl<convention scalarized>} {
               |${em.resultLines}
               |  }
               |} }""".stripMargin

          def buildBatch(runOpt: Boolean): (BooleanTransitionSystem, Map[String, String]) = withContext:
            val mod      = summon[MlirModuleApi].moduleCreateParse(batchSrc)
            if runOpt then runCseCanonicalize(mod)
            new LtlSynthesisPass(assumeMode = LtlAssumeMode.SynthesizeAsAssert).runStandalone(mod.getOperation)
            val circuit  = FirrtlIrUtils.findCircuit(mod.getOperation)
            val exposed  = exposeAllMonitorOutputs(circuit, "FuzzTop")
            val lblToOut = exposed.map { case (p, d) => d.label -> p }.toMap
            (lowerToTs(mod, "FuzzTop"), lblToOut)

          val (tsRaw, lblRaw) = buildBatch(runOpt = false)
          val (tsOpt, lblOpt) = buildBatch(runOpt = true)
          val simRaw          = new BitSimEvaluator(tsRaw)
          val simOpt          = new BitSimEvaluator(tsOpt)
          val outRawIdx       = tsRaw.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
          val outOptIdx       = tsOpt.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
          val inRawMap        = tsRaw.inputs.zipWithIndex.toMap
          val inOptMap        = tsOpt.inputs.zipWithIndex.toMap
          val inRawArr        = new Array[Long](tsRaw.inputs.size)
          val inOptArr        = new Array[Long](tsOpt.inputs.size)

          // Run 8 x 64 = 512 diverse 4-tick 5-signal traces per batch (covering corner masks 0x0, 0xf + random!)
          val traceRng = new Random(0xbeef0000L + batchIdx)
          for tb <- 0 until 8 do
            val aMs = Array.tabulate(64)(lane => if tb == 0 && lane < 16 then lane else traceRng.nextInt(16))
            val bMs = Array.tabulate(64)(lane => if tb == 0 && lane < 16 then (lane ^ 5) & 15 else traceRng.nextInt(16))
            val cMs =
              Array.tabulate(64)(lane => if tb == 0 && lane < 16 then (lane >> 1) & 15 else traceRng.nextInt(16))
            val gMs = Array.tabulate(64)(lane => if tb == 0 && lane < 8 then 15 else traceRng.nextInt(16))
            val eMs = Array.tabulate(64)(lane => if tb == 0 && lane < 8 then 15 else traceRng.nextInt(16))

            var stRaw  = new Array[Long](tsRaw.states.size)
            var stOpt  = new Array[Long](tsOpt.states.size)
            val gotRaw = Array.fill(validCases.size)(new Array[Long](simTicks))
            val gotOpt = Array.fill(validCases.size)(new Array[Long](simTicks))

            for t <- 0 until simTicks do
              var aL   = 0L; var bL = 0L; var cL = 0L; var gL = 0L; var eL = 0L
              var lane = 0
              while lane < 64 do
                if ((aMs(lane) >> t) & 1) != 0 then aL |= (1L << lane)
                if ((bMs(lane) >> t) & 1) != 0 then bL |= (1L << lane)
                if ((cMs(lane) >> t) & 1) != 0 then cL |= (1L << lane)
                if ((gMs(lane) >> t) & 1) != 0 then gL |= (1L << lane)
                if ((eMs(lane) >> t) & 1) != 0 then eL |= (1L << lane)
                lane += 1

              java.util.Arrays.fill(inRawArr, 0L)
              inRawMap.get("a[0]").foreach(inRawArr(_) = aL)
              inRawMap.get("b[0]").foreach(inRawArr(_) = bL)
              inRawMap.get("c[0]").foreach(inRawArr(_) = cL)
              inRawMap.get("g[0]").foreach(inRawArr(_) = gL)
              inRawMap.get("en[0]").foreach(inRawArr(_) = eL)
              val (nsR, oR) = simRaw.step64(inRawArr, stRaw)
              stRaw = nsR

              java.util.Arrays.fill(inOptArr, 0L)
              inOptMap.get("a[0]").foreach(inOptArr(_) = aL)
              inOptMap.get("b[0]").foreach(inOptArr(_) = bL)
              inOptMap.get("c[0]").foreach(inOptArr(_) = cL)
              inOptMap.get("g[0]").foreach(inOptArr(_) = gL)
              inOptMap.get("en[0]").foreach(inOptArr(_) = eL)
              val (nsO, oO) = simOpt.step64(inOptArr, stOpt)
              stOpt = nsO

              var ci = 0
              while ci < validCases.size do
                val lbl = validCases(ci).label
                gotRaw(ci)(t) = oR(outRawIdx(lblRaw(lbl)))
                gotOpt(ci)(t) = oO(outOptIdx(lblOpt(lbl)))
                ci += 1

            var ci = 0
            while ci < validCases.size do
              val vc   = validCases(ci)
              var lane = 0
              while lane < 64 do
                var rawMask = 0
                var optMask = 0
                for t <- 0 until simTicks do
                  if ((gotRaw(ci)(t) >>> lane) & 1L) != 0L then rawMask |= (1 << t)
                  if ((gotOpt(ci)(t) >>> lane) & 1L) != 0L then optMask |= (1 << t)
                val refMask = refBoundedPulseMask(vc, aMs(lane), bMs(lane), cMs(lane), gMs(lane), eMs(lane), simTicks)
                if rawMask != optMask || rawMask != refMask then
                  throw new java.lang.AssertionError(
                    s"F1 MISMATCH on ${vc.label} (${vc.kind}, guard=${vc.guardMode}, en=${vc.hasVerifEn}, prop=${vc.prop}): " +
                      s"a=${aMs(lane)}, b=${bMs(lane)}, c=${cMs(lane)}, g=${gMs(lane)}, en=${eMs(lane)} => " +
                      s"raw=0x${rawMask.toHexString}, opt=0x${optMask.toHexString}, ref=0x${refMask.toHexString}"
                  )
                lane += 1
              ci += 1

      assert(accepted >= 60)

    test("F2. Unbounded SERE/LTL Metamorphic, Pass-Order (cse+canonicalize) & Zero-Mutation Preflight Fuzzer"):
      val rng       = new Random(0xfa3e2002L)
      var accepted  = 0
      var rejected  = 0
      val totalRuns = 60

      for idx <- 0 until totalRuns do
        val prop  = randUnboundedProp(rng, 1 + rng.nextInt(2))
        val kind  = rng.nextInt(3) match
          case 0 => "Assert"
          case 1 => "Cover"
          case _ => "Assume"
        val gMode = rng.nextInt(3) match
          case 0 => WhenGuardMode.Unconditional
          case 1 => WhenGuardMode.WhenThen
          case _ => WhenGuardMode.WhenElse
        val hasEn = rng.nextBoolean()
        val vc    = FuzzVerifCase(s"ub_$idx", kind, prop, gMode, hasEn)
        val em    = new MlirEmitter("%clock")
        em.emitVerif(vc)
        val src   =
          s"""module { firrtl.circuit "UbTop" {
             |  firrtl.module @UbTop(
             |    in %clock: !firrtl.clock,
             |    in %a: !firrtl.uint<1>,
             |    in %b: !firrtl.uint<1>,
             |    in %c: !firrtl.uint<1>,
             |    in %g: !firrtl.uint<1>,
             |    in %en: !firrtl.uint<1>
             |  ) attributes {convention = #firrtl<convention scalarized>} {
             |${em.resultLines}
             |  }
             |} }""".stripMargin

        val ok = withContext:
          val mod   = parseOrThrow(src)
          val preIr = printIr(mod.getOperation)
          try
            new LtlSynthesisPass(
              assumeMode = LtlAssumeMode.SynthesizeAsAssert,
              boundedLivenessCycles = Some(6)
            ).runStandalone(mod.getOperation)
            true
          catch
            case _: Throwable =>
              assert(printIr(mod.getOperation) == preIr)
              false

        if !ok then rejected += 1
        else
          accepted += 1
          def buildUb(runOpt: Boolean): BooleanTransitionSystem = withContext:
            val mod     = summon[MlirModuleApi].moduleCreateParse(src)
            if runOpt then runCseCanonicalize(mod)
            new LtlSynthesisPass(
              assumeMode = LtlAssumeMode.SynthesizeAsAssert,
              boundedLivenessCycles = Some(6)
            ).runStandalone(mod.getOperation)
            val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
            exposeAllMonitorOutputs(circuit, "UbTop")
            lowerToTs(mod, "UbTop")

          val tsRaw  = buildUb(runOpt = false)
          val tsOpt  = buildUb(runOpt = true)
          val simRaw = new BitSimEvaluator(tsRaw)
          val simOpt = new BitSimEvaluator(tsOpt)
          val inRaw  = tsRaw.inputs.zipWithIndex.toMap
          val inOpt  = tsOpt.inputs.zipWithIndex.toMap
          val oRaw   = tsRaw.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap.apply("out_mon_0")
          val oOpt   = tsOpt.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap.apply("out_mon_0")
          val arrRaw = new Array[Long](tsRaw.inputs.size)
          val arrOpt = new Array[Long](tsOpt.inputs.size)
          var stRaw  = new Array[Long](tsRaw.states.size)
          var stOpt  = new Array[Long](tsOpt.states.size)
          val tRng   = new Random(0x55aa0000L + idx)
          for tick <- 0 until 12 do
            val aL          = tRng.nextLong(); val bL = tRng.nextLong(); val cL = tRng.nextLong()
            val gL          = tRng.nextLong(); val eL = tRng.nextLong()
            java.util.Arrays.fill(arrRaw, 0L)
            inRaw.get("a[0]").foreach(arrRaw(_) = aL)
            inRaw.get("b[0]").foreach(arrRaw(_) = bL)
            inRaw.get("c[0]").foreach(arrRaw(_) = cL)
            inRaw.get("g[0]").foreach(arrRaw(_) = gL)
            inRaw.get("en[0]").foreach(arrRaw(_) = eL)
            val (nsR, resR) = simRaw.step64(arrRaw, stRaw)
            stRaw = nsR

            java.util.Arrays.fill(arrOpt, 0L)
            inOpt.get("a[0]").foreach(arrOpt(_) = aL)
            inOpt.get("b[0]").foreach(arrOpt(_) = bL)
            inOpt.get("c[0]").foreach(arrOpt(_) = cL)
            inOpt.get("g[0]").foreach(arrOpt(_) = gL)
            inOpt.get("en[0]").foreach(arrOpt(_) = eL)
            val (nsO, resO) = simOpt.step64(arrOpt, stOpt)
            stOpt = nsO

            if resR(oRaw) != resO(oOpt) then
              throw new java.lang.AssertionError(
                s"F2 cse+canonicalize mismatch on ub_$idx ($kind, guard=$gMode, en=$hasEn, prop=$prop) at tick $tick: " +
                  s"raw=0x${resR(oRaw).toHexString} vs opt=0x${resO(oOpt).toHexString}"
              )

          // Periodically verify full Verilog compilation via GoldenGatePipeline
          if accepted % 5 == 0 then
            withContext:
              val mod = parseOrThrow(src)
              val res = GoldenGatePipeline.compileToVerilog(
                mod,
                GoldenGateConfig(
                  fame1Transform = false,
                  ltlAssumeMode = LtlAssumeMode.SynthesizeAsAssert,
                  ltlBoundedLivenessCycles = Some(6)
                )
              )
              assert(res.verilog.contains("FameLtlMonitor_clock"))

      // Metamorphic identities on unbounded / nested-when / goto-repeat / double-negation
      val metamorphicPairs: Seq[(String, String, String)] = Seq(
        (
          "nested_when_vs_and",
          """firrtl.when %g : !firrtl.uint<1> {
            |  firrtl.when %c : !firrtl.uint<1> {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %imp {label = "m"} : !firrtl.uint<1>
            |  }
            |}""".stripMargin,
          """%gc = firrtl.and %g, %c : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |firrtl.when %gc : !firrtl.uint<1> {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.assert %imp {label = "m"} : !firrtl.uint<1>
            |}""".stripMargin
        ),
        (
          "when_else_vs_not_when",
          """firrtl.when %g : !firrtl.uint<1> {
            |} else {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %aa, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %cat {label = "m"} : !firrtl.uint<1>
            |}""".stripMargin,
          """%ng = firrtl.not %g : (!firrtl.uint<1>) -> !firrtl.uint<1>
            |firrtl.when %ng : !firrtl.uint<1> {
            |  %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |  %cat = firrtl.int.ltl.concat %aa, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |  firrtl.int.verif.cover %cat {label = "m"} : !firrtl.uint<1>
            |}""".stripMargin
        ),
        (
          "cover_nonconsec_vs_goto_first_match",
          """%nc = "firrtl.int.ltl.clocked_non_consecutive_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 2 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |firrtl.int.verif.cover %nc {label = "m"} : !firrtl.uint<1>""".stripMargin,
          """%gt = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |firrtl.int.verif.cover %gt {label = "m"} : !firrtl.uint<1>""".stripMargin
        ),
        (
          "cover_unbounded_delay_vs_goto1",
          """%aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |%ud = "firrtl.int.ltl.clocked_delay"(%aa, %clock) <{delay = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |firrtl.int.verif.cover %ud {label = "m"} : !firrtl.uint<1>""".stripMargin,
          """%gt = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |firrtl.int.verif.cover %gt {label = "m"} : !firrtl.uint<1>""".stripMargin
        )
      )
      for (name, lhsBody, rhsBody) <- metamorphicPairs do
        def buildMeta(body: String): BooleanTransitionSystem = withContext:
          val src =
            s"""module { firrtl.circuit "MetaTop" {
               |  firrtl.module @MetaTop(
               |    in %clock: !firrtl.clock,
               |    in %a: !firrtl.uint<1>,
               |    in %b: !firrtl.uint<1>,
               |    in %c: !firrtl.uint<1>,
               |    in %g: !firrtl.uint<1>
               |  ) attributes {convention = #firrtl<convention scalarized>} {
               |$body
               |  }
               |} }""".stripMargin
          val mod = parseOrThrow(src)
          new LtlSynthesisPass(boundedLivenessCycles = Some(6)).runStandalone(mod.getOperation)
          exposeAllMonitorOutputs(FirrtlIrUtils.findCircuit(mod.getOperation), "MetaTop")
          lowerToTs(mod, "MetaTop")

        val ts1  = buildMeta(lhsBody)
        val ts2  = buildMeta(rhsBody)
        val sim1 = new BitSimEvaluator(ts1)
        val sim2 = new BitSimEvaluator(ts2)
        val i1   = ts1.inputs.zipWithIndex.toMap
        val i2   = ts2.inputs.zipWithIndex.toMap
        val o1   = ts1.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap.apply("out_mon_0")
        val o2   = ts2.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap.apply("out_mon_0")
        val a1   = new Array[Long](ts1.inputs.size)
        val a2   = new Array[Long](ts2.inputs.size)
        var s1   = new Array[Long](ts1.states.size)
        var s2   = new Array[Long](ts2.states.size)
        val mRng = new Random(0x12345678L ^ name.hashCode.toLong)
        for tick <- 0 until 16 do
          val vA        = mRng.nextLong(); val vB = mRng.nextLong(); val vC = mRng.nextLong(); val vG = mRng.nextLong()
          java.util.Arrays.fill(a1, 0L)
          i1.get("a[0]").foreach(a1(_) = vA)
          i1.get("b[0]").foreach(a1(_) = vB)
          i1.get("c[0]").foreach(a1(_) = vC)
          i1.get("g[0]").foreach(a1(_) = vG)
          val (ns1, r1) = sim1.step64(a1, s1); s1 = ns1
          java.util.Arrays.fill(a2, 0L)
          i2.get("a[0]").foreach(a2(_) = vA)
          i2.get("b[0]").foreach(a2(_) = vB)
          i2.get("c[0]").foreach(a2(_) = vC)
          i2.get("g[0]").foreach(a2(_) = vG)
          val (ns2, r2) = sim2.step64(a2, s2); s2 = ns2
          assert(r1(o1) == r2(o2))

      assert(accepted >= 10)
      assert(rejected >= 1)

    test(
      "F3. Hierarchical IR Topology Fuzzer (hostile names, dup siblings, when/else, layerblock, multi-clock) vs Flat"
    ):
      val rng         = new Random(0xfa3e3003L)
      val hostilePool = Vector("u", "dut", "dut.u", "a.b", "a.b.c", "u#0", "u\\v", "sub")

      // Represents a concrete leaf driving spec: `(clkPort, aExpr, bExpr, edge)`
      final case class FlatLeafSpec(clkPort: String, aSrc: String, bSrc: String, isAssert: Boolean)

      for iter <- 0 until 20 do
        val useDualClock = rng.nextBoolean()
        val leafIsAssert = rng.nextBoolean()
        val leafVerif    =
          if leafIsAssert then
            """%db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
              |%imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
              |firrtl.int.verif.assert %imp {label = "leaf_p"} : !firrtl.uint<1>""".stripMargin
          else """%cat = firrtl.int.ltl.concat %aa, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
                |firrtl.int.verif.cover %cat {label = "leaf_p"} : !firrtl.uint<1>""".stripMargin

        // Build a 3-level hierarchy: Leaf -> Mid (2 Leaf instances) -> Top (mix of Mid + direct Leaf instances)
        // Deliberately inject:
        //   - dotted collision names (`dut` -> `u` alongside `"dut.u"`),
        //   - duplicate sibling names (`u` twice in one module),
        //   - `when %g` then-branch AND `when %g {} else { ... }` else-branch instances!
        val midLeaf1Name = if iter % 3 == 0 then "u" else hostilePool(rng.nextInt(hostilePool.size))
        val midLeaf2Name = if iter % 4 == 0 then midLeaf1Name else hostilePool(rng.nextInt(hostilePool.size))
        val midWrapMode  = iter % 3 // 0=plain, 1=when-then, 2=when-else

        val topMidName  = if iter % 3 == 0 then "dut" else hostilePool(rng.nextInt(hostilePool.size))
        val topDir1Name =
          if iter % 3 == 0 then s"$topMidName.$midLeaf1Name"
          else hostilePool(rng.nextInt(hostilePool.size))
        val topDir2Name =
          if iter % 5 == 0 then topDir1Name
          else hostilePool(rng.nextInt(hostilePool.size))

        def mlirName(n: String): String =
          val esc = n.replace("\\", "\\\\").replace("\"", "\\\"")
          s""""$esc" interesting_name"""

        val midBodyLines     = new StringBuilder
        midBodyLines.append(
          s"""    %m1_c, %m1_a, %m1_b, %m1_y = firrtl.instance ${mlirName(
              midLeaf1Name
            )} @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %m1_c, %clock : !firrtl.clock
             |    firrtl.matchingconnect %m1_a, %a : !firrtl.uint<1>
             |    firrtl.matchingconnect %m1_b, %b : !firrtl.uint<1>
             |""".stripMargin
        )
        val leaf2InstSnippet =
          s"""      %m2_c, %m2_a, %m2_b, %m2_y = firrtl.instance ${mlirName(
              midLeaf2Name
            )} @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |      firrtl.matchingconnect %m2_c, %clock : !firrtl.clock
             |      firrtl.matchingconnect %m2_a, %b : !firrtl.uint<1>
             |      firrtl.matchingconnect %m2_b, %a : !firrtl.uint<1>
             |      firrtl.matchingconnect %y2, %m2_y : !firrtl.uint<1>""".stripMargin
        midBodyLines.append("    %c0 = firrtl.constant 0 : !firrtl.uint<1>\n")
        midBodyLines.append("    %y2 = firrtl.wire : !firrtl.uint<1>\n")
        midBodyLines.append("    firrtl.matchingconnect %y2, %c0 : !firrtl.uint<1>\n")
        midWrapMode match
          case 0 => midBodyLines.append(leaf2InstSnippet + "\n")
          case 1 =>
            midBodyLines.append("    firrtl.when %g : !firrtl.uint<1> {\n")
            midBodyLines.append(leaf2InstSnippet + "\n")
            midBodyLines.append("    }\n")
          case _ =>
            midBodyLines.append("    firrtl.when %g : !firrtl.uint<1> {\n")
            midBodyLines.append("    } else {\n")
            midBodyLines.append(leaf2InstSnippet + "\n")
            midBodyLines.append("    }\n")
        midBodyLines.append("    %yo = firrtl.xor %m1_y, %y2 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>\n")
        midBodyLines.append("    firrtl.matchingconnect %y, %yo : !firrtl.uint<1>\n")

        val dir1Clk = if useDualClock then "%clock2" else "%clock"
        val dir2Clk = "%clock"
        val topWrap = (iter / 3) % 3 // 0=plain, 1=when-then, 2=when-else

        val topBodyLines = new StringBuilder
        topBodyLines.append("    %c0 = firrtl.constant 0 : !firrtl.uint<1>\n")
        topBodyLines.append("    %yd1 = firrtl.wire : !firrtl.uint<1>\n")
        topBodyLines.append("    firrtl.matchingconnect %yd1, %c0 : !firrtl.uint<1>\n")
        topBodyLines.append("    %na = firrtl.not %a : (!firrtl.uint<1>) -> !firrtl.uint<1>\n")
        topBodyLines.append("    %nb = firrtl.not %b : (!firrtl.uint<1>) -> !firrtl.uint<1>\n")
        topBodyLines.append(
          s"""    %md_c, %md_g, %md_a, %md_b, %md_y = firrtl.instance ${mlirName(
              topMidName
            )} @Mid(in clock: !firrtl.clock, in g: !firrtl.uint<1>, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %md_c, %clock : !firrtl.clock
             |    firrtl.matchingconnect %md_g, %g : !firrtl.uint<1>
             |    firrtl.matchingconnect %md_a, %a : !firrtl.uint<1>
             |    firrtl.matchingconnect %md_b, %b : !firrtl.uint<1>
             |""".stripMargin
        )
        val dir1Snippet  =
          s"""      %d1_c, %d1_a, %d1_b, %d1_y = firrtl.instance ${mlirName(
              topDir1Name
            )} @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |      firrtl.matchingconnect %d1_c, $dir1Clk : !firrtl.clock
             |      firrtl.matchingconnect %d1_a, %na : !firrtl.uint<1>
             |      firrtl.matchingconnect %d1_b, %c : !firrtl.uint<1>
             |      firrtl.matchingconnect %yd1, %d1_y : !firrtl.uint<1>""".stripMargin
        topWrap match
          case 0 => topBodyLines.append(dir1Snippet + "\n")
          case 1 =>
            topBodyLines.append("    firrtl.when %g : !firrtl.uint<1> {\n")
            topBodyLines.append(dir1Snippet + "\n")
            topBodyLines.append("    }\n")
          case _ =>
            topBodyLines.append("    firrtl.when %g : !firrtl.uint<1> {\n")
            topBodyLines.append("    } else {\n")
            topBodyLines.append(dir1Snippet + "\n")
            topBodyLines.append("    }\n")
        topBodyLines.append(
          s"""    %d2_c, %d2_a, %d2_b, %d2_y = firrtl.instance ${mlirName(
              topDir2Name
            )} @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, in b: !firrtl.uint<1>, out y: !firrtl.uint<1>)
             |    firrtl.matchingconnect %d2_c, $dir2Clk : !firrtl.clock
             |    firrtl.matchingconnect %d2_a, %c : !firrtl.uint<1>
             |    firrtl.matchingconnect %d2_b, %nb : !firrtl.uint<1>
             |    %yt1 = firrtl.xor %md_y, %yd1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
             |    %yt2 = firrtl.xor %yt1, %d2_y : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
             |    firrtl.matchingconnect %y, %yt2 : !firrtl.uint<1>
             |""".stripMargin
        )

        val topPorts =
          if useDualClock then
            "in %clock: !firrtl.clock, in %clock2: !firrtl.clock, in %g: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %c: !firrtl.uint<1>, out %y: !firrtl.uint<1>"
          else
            "in %clock: !firrtl.clock, in %g: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %c: !firrtl.uint<1>, out %y: !firrtl.uint<1>"

        val hierSrc =
          s"""module { firrtl.circuit "HierTop" {
             |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
             |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<1>
             |    %x = firrtl.xor %a, %b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
             |    firrtl.matchingconnect %r, %x : !firrtl.uint<1>
             |    firrtl.matchingconnect %y, %r : !firrtl.uint<1>
             |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
             |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
             |$leafVerif
             |  }
             |  firrtl.module @Mid(in %clock: !firrtl.clock, in %g: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
             |${midBodyLines.toString}
             |  }
             |  firrtl.module @HierTop($topPorts) attributes {convention = #firrtl<convention scalarized>} {
             |${topBodyLines.toString}
             |  }
             |} }""".stripMargin

        // Build equivalent FLAT ground-truth circuit with 4 clean distinct leaves (in the exact same concrete traversal order!)
        val flatSpecs = Vector(
          FlatLeafSpec("%clock", "%a", "%b", leafIsAssert), // Mid -> leaf1
          FlatLeafSpec("%clock", "%b", "%a", leafIsAssert), // Mid -> leaf2 (even inside when/else!)
          FlatLeafSpec(dir1Clk, "%na", "%c", leafIsAssert), // Top -> dir1 (even inside when/else!)
          FlatLeafSpec(dir2Clk, "%c", "%nb", leafIsAssert) // Top -> dir2
        )
        val flatBody  = new StringBuilder
        flatBody.append("    %na = firrtl.not %a : (!firrtl.uint<1>) -> !firrtl.uint<1>\n")
        flatBody.append("    %nb = firrtl.not %b : (!firrtl.uint<1>) -> !firrtl.uint<1>\n")
        flatBody.append("    %c0 = firrtl.constant 0 : !firrtl.uint<1>\n")
        flatBody.append("    firrtl.matchingconnect %y, %c0 : !firrtl.uint<1>\n")
        for (fs, idx) <- flatSpecs.zipWithIndex do
          flatBody.append(
            s"""    %aa_$idx = "firrtl.int.ltl.clocked_atom"(${fs.aSrc}, ${fs.clkPort}) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
               |    %bb_$idx = "firrtl.int.ltl.clocked_atom"(${fs.bSrc}, ${fs.clkPort}) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
               |""".stripMargin
          )
          if fs.isAssert then
            flatBody.append(
              s"""    %db_$idx = "firrtl.int.ltl.clocked_delay"(%bb_$idx, ${fs.clkPort}) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
                 |    %imp_$idx = firrtl.int.ltl.implication %aa_$idx, %db_$idx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
                 |    firrtl.int.verif.assert %imp_$idx {label = "flat_$idx"} : !firrtl.uint<1>
                 |""".stripMargin
            )
          else
            flatBody.append(
              s"""    %cat_$idx = firrtl.int.ltl.concat %aa_$idx, %bb_$idx : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
                 |    firrtl.int.verif.cover %cat_$idx {label = "flat_$idx"} : !firrtl.uint<1>
                 |""".stripMargin
            )

        val flatSrc =
          s"""module { firrtl.circuit "FlatTop" {
             |  firrtl.module @FlatTop($topPorts) attributes {convention = #firrtl<convention scalarized>} {
             |${flatBody.toString}
             |  }
             |} }""".stripMargin

        // Run LtlSynthesisPass on H and F and verify:
        //  (1) H has 4 concrete monitors with 4 pairwise-distinct OM instancePaths!
        //  (2) Every concrete leaf output in H matches its flat counterpart in F bit-for-bit across 64 x 8 ticks!
        val (tsH, hOutPorts) = withContext:
          val mod     = summon[MlirModuleApi].moduleCreateParse(hierSrc)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          assert(om.ltlMonitors.size == 4)
          assert(om.ltlMonitors.map(_.instancePath).distinct.size == 4)
          val exposed = exposeAllMonitorOutputs(circuit, "HierTop")
          assert(exposed.size == 4)
          // Group by clockDomain preserving concrete traversal order (`clock` has [0,1,(2),3], `clock2` has [2])
          (lowerToTs(mod, "HierTop"), exposed)

        val (tsF, fOutPorts) = withContext:
          val mod     = summon[MlirModuleApi].moduleCreateParse(flatSrc)
          new LtlSynthesisPass().runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val exposed = exposeAllMonitorOutputs(circuit, "FlatTop")
          assert(exposed.size == 4)
          (lowerToTs(mod, "FlatTop"), exposed)

        // Match each monitor output in H to F by `(clockDomain, ordinal-within-clockDomain)`
        val hByClk = hOutPorts.groupBy(_._2.clockDomain).view.mapValues(_.map(_._1)).toMap
        val fByClk = fOutPorts.groupBy(_._2.clockDomain).view.mapValues(_.map(_._1)).toMap
        assert(hByClk.keySet == fByClk.keySet)
        val pairs  = hByClk.toVector.flatMap { case (clk, hps) =>
          val fps = fByClk(clk)
          assert(hps.size == fps.size)
          hps.zip(fps)
        }

        val simH = new BitSimEvaluator(tsH)
        val simF = new BitSimEvaluator(tsF)
        val iH   = tsH.inputs.zipWithIndex.toMap
        val iF   = tsF.inputs.zipWithIndex.toMap
        val oH   = tsH.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val oF   = tsF.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
        val aH   = new Array[Long](tsH.inputs.size)
        val aF   = new Array[Long](tsF.inputs.size)
        var sH   = new Array[Long](tsH.states.size)
        var sF   = new Array[Long](tsF.states.size)
        val tRng = new Random(0x77770000L + iter)
        for tick <- 0 until 8 do
          val vA        = tRng.nextLong(); val vB = tRng.nextLong(); val vC = tRng.nextLong(); val vG = tRng.nextLong()
          java.util.Arrays.fill(aH, 0L)
          iH.get("a[0]").foreach(aH(_) = vA)
          iH.get("b[0]").foreach(aH(_) = vB)
          iH.get("c[0]").foreach(aH(_) = vC)
          iH.get("g[0]").foreach(aH(_) = vG)
          val (nsH, rH) = simH.step64(aH, sH); sH = nsH

          java.util.Arrays.fill(aF, 0L)
          iF.get("a[0]").foreach(aF(_) = vA)
          iF.get("b[0]").foreach(aF(_) = vB)
          iF.get("c[0]").foreach(aF(_) = vC)
          iF.get("g[0]").foreach(aF(_) = vG)
          val (nsF, rF) = simF.step64(aF, sF); sF = nsF

          for (hp, fp) <- pairs do
            if rH(oH(hp)) != rF(oF(fp)) then
              throw new java.lang.AssertionError(
                s"F3 HIERARCHY MISMATCH iter=$iter (midWrap=$midWrapMode, topWrap=$topWrap, " +
                  s"names=[$topMidName/$midLeaf1Name, $topMidName/$midLeaf2Name, $topDir1Name, $topDir2Name]) " +
                  s"tick=$tick port $hp vs $fp: H=0x${rH(oH(hp)).toHexString} != F=0x${rF(oF(fp)).toHexString}"
              )

        // Also check StateSnapshotPass distinct state element paths + full GoldenGatePipeline Verilog compilation!
        withContext:
          val mod = parseOrThrow(hierSrc)
          new StateSnapshotPass().runStandalone(mod.getOperation)
          val om  = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
          assert(om.stateElements.size == 4)
          assert(om.stateElements.map(_.instancePath).distinct.size == 4)

        if iter % 4 == 0 then
          withContext:
            val mod = parseOrThrow(hierSrc)
            val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(fame1Transform = false))
            assert(res.verilog.contains("FameLtlMonitor_clock"))

    test("F4. Preflight Zero-Mutation Negative Fuzzer (mixed ownership, derived clock, malformed LTL)"):
      val negCases = Seq(
        (
          "derived_clock_leaf",
          """module { firrtl.circuit "Top" {
            |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %aa {label = "p"} : !firrtl.uint<1>
            |  }
            |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %dc = firrtl.asClock %a : (!firrtl.uint<1>) -> !firrtl.clock
            |    %u_c, %u_a = firrtl.instance "dut.u" interesting_name @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>)
            |    firrtl.matchingconnect %u_c, %dc : !firrtl.clock
            |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
            |  }
            |} }""".stripMargin
        ),
        (
          "mixed_ownership_dotted_outside",
          """module { firrtl.circuit "Top" attributes {fame.dut = "Dut"} {
            |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.cover %aa {label = "p"} : !firrtl.uint<1>
            |  }
            |  firrtl.module @Dut(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %u_c, %u_a = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>)
            |    firrtl.matchingconnect %u_c, %clock : !firrtl.clock
            |    firrtl.matchingconnect %u_a, %a : !firrtl.uint<1>
            |  }
            |  firrtl.module @Top(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
            |    %d_c, %d_a = firrtl.instance dut @Dut(in clock: !firrtl.clock, in a: !firrtl.uint<1>)
            |    firrtl.matchingconnect %d_c, %clock : !firrtl.clock
            |    firrtl.matchingconnect %d_a, %a : !firrtl.uint<1>
            |    %o_c, %o_a = firrtl.instance "dut.u" interesting_name @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>)
            |    firrtl.matchingconnect %o_c, %clock : !firrtl.clock
            |    firrtl.matchingconnect %o_a, %a : !firrtl.uint<1>
            |  }
            |} }""".stripMargin
        )
      )
      for (tag, src) <- negCases do
        withContext:
          val mod   = parseOrThrow(src)
          val preIr = printIr(mod.getOperation)
          val threw =
            try
              new LtlSynthesisPass().runStandalone(mod.getOperation)
              false
            catch case _: Throwable => true
          assert(threw)
          assert(printIr(mod.getOperation) == preIr)

    test(
      "F5. Adversarial Layer+When Interleaving, inner_sym Node Inside When, SignalExtractPass & StateSnapshotPass Mem-In-When"
    ):
      // 1. `when %g { layerblock @Verif { verif.assert / verif.cover } }` and
      //    `when %g {} else { layerblock @Verif { when %c { verif.assert } } }`
      //    Verify BOTH:
      //      (a) Direct simulation lowering (`lowerProbes = false`, preserving Layers + Probes!) succeeds in firtool,
      //      (b) FPGA GoldenGatePipeline.compileToVerilog succeeds, and
      //      (c) Exhaustive 64-lane simulation matches exact `g` / `!g & c` guarded semantics!
      val layerWhenSrc =
        """module { firrtl.circuit "LwTop" {
          |  firrtl.layer @Verif bind {}
          |  firrtl.module @LwTop(
          |    in %clock: !firrtl.clock,
          |    in %g: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.when %g : !firrtl.uint<1> {
          |      firrtl.layerblock @Verif {
          |        %n = firrtl.node sym @n_in_when %a : !firrtl.uint<1>
          |        %aa = "firrtl.int.ltl.clocked_atom"(%n, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |        %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |        %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |        %imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |        firrtl.int.verif.assert %imp {label = "lw_then"} : !firrtl.uint<1>
          |      }
          |    } else {
          |      firrtl.layerblock @Verif {
          |        firrtl.when %c : !firrtl.uint<1> {
          |          %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |          firrtl.int.verif.assert %aa {label = "lw_else_c"} : !firrtl.uint<1>
          |        }
          |      }
          |    }
          |  }
          |} }""".stripMargin

      // (a) Verify direct firtool lowering WITH layers & probes preserved (lowerProbes = false) does NOT violate layerblock rules!
      withContext:
        val mod  = parseOrThrow(layerWhenSrc)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        exposeAllMonitorOutputs(FirrtlIrUtils.findCircuit(mod.getOperation), "LwTop")
        val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm   = summon[PassManagerApi].passManagerCreate
        try
          pm.enableVerifier(true)
          require(pm.preprocessTransforms(opts).succeeded)
          require(pm.chirrtlToLowFIRRTL(opts).succeeded)
          require(pm.lowFIRRTLToHW(opts, "lw.fir").succeeded)
          assert(pm.runOnOp(mod.getOperation).succeeded)
        finally
          pm.destroy()
          opts.destroy

      // (b) Verify FPGA Verilog compilation + exact 4-tick pulse equivalence
      withContext:
        val mod = parseOrThrow(layerWhenSrc)
        val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(fame1Transform = false))
        assert(res.verilog.contains("FameLtlMonitor_clock"))

      val (tsLw, lblLw) = withContext:
        val mod     = parseOrThrow(layerWhenSrc)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val exposed = exposeAllMonitorOutputs(FirrtlIrUtils.findCircuit(mod.getOperation), "LwTop")
        (lowerToTs(mod, "LwTop"), exposed.map { case (p, d) => d.label -> p }.toMap)

      val simLw = new BitSimEvaluator(tsLw)
      val iLw   = tsLw.inputs.zipWithIndex.toMap
      val oLw   = tsLw.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val arrLw = new Array[Long](tsLw.inputs.size)
      val rngLw = new Random(0xfa3e5005L)
      for batch <- 0 until 8 do
        val gMs  = Array.fill(64)(rngLw.nextInt(16))
        val cMs  = Array.fill(64)(rngLw.nextInt(16))
        val aMs  = Array.fill(64)(rngLw.nextInt(16))
        val bMs  = Array.fill(64)(rngLw.nextInt(16))
        var st   = new Array[Long](tsLw.states.size)
        val gotT = new Array[Long](4)
        val gotE = new Array[Long](4)
        for t <- 0 until 4 do
          var gL         = 0L; var cL = 0L; var aL = 0L; var bL = 0L
          for lane <- 0 until 64 do
            if ((gMs(lane) >> t) & 1) != 0 then gL |= (1L << lane)
            if ((cMs(lane) >> t) & 1) != 0 then cL |= (1L << lane)
            if ((aMs(lane) >> t) & 1) != 0 then aL |= (1L << lane)
            if ((bMs(lane) >> t) & 1) != 0 then bL |= (1L << lane)
          java.util.Arrays.fill(arrLw, 0L)
          iLw.get("g[0]").foreach(arrLw(_) = gL)
          iLw.get("c[0]").foreach(arrLw(_) = cL)
          iLw.get("a[0]").foreach(arrLw(_) = aL)
          iLw.get("b[0]").foreach(arrLw(_) = bL)
          val (ns, outs) = simLw.step64(arrLw, st); st = ns
          gotT(t) = outs(oLw(lblLw("lw_then")))
          gotE(t) = outs(oLw(lblLw("lw_else_c")))
        for lane <- 0 until 64 do
          def bit(m: Int, k: Int) = ((m >> k) & 1) != 0
          for t <- 0 until 4 do
            val expT = t >= 1 && bit(gMs(lane), t - 1) && bit(aMs(lane), t - 1) && !bit(bMs(lane), t)
            val expE = !bit(gMs(lane), t) && bit(cMs(lane), t) && !bit(aMs(lane), t)
            assert((((gotT(t) >>> lane) & 1L) != 0L) == expT)
            assert((((gotE(t) >>> lane) & 1L) != 0L) == expE)

      // 2. SignalExtractPass on `when %g { layerblock @Verif { firrtl.assert ... } }` preserves layers cleanly!
      val sigLayerWhenSrc =
        """module { firrtl.circuit "SigLwTop" {
          |  firrtl.layer @Verif bind {}
          |  firrtl.module @SigLwTop(
          |    in %clock: !firrtl.clock,
          |    in %g: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.when %g : !firrtl.uint<1> {
          |      firrtl.layerblock @Verif {
          |        %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |        "firrtl.assert"(%clock, %a, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "m", name = "sa_lw"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |      }
          |    }
          |  }
          |} }""".stripMargin
      withContext:
        val mod  = parseOrThrow(sigLayerWhenSrc)
        new SignalExtractPass().runStandalone(mod.getOperation)
        val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm   = summon[PassManagerApi].passManagerCreate
        try
          pm.enableVerifier(true)
          require(pm.preprocessTransforms(opts).succeeded)
          require(pm.chirrtlToLowFIRRTL(opts).succeeded)
          require(pm.lowFIRRTLToHW(opts, "siglw.fir").succeeded)
          assert(pm.runOnOp(mod.getOperation).succeeded)
        finally
          pm.destroy()
          opts.destroy

      // 3. StateSnapshotPass on a child module containing `firrtl.mem` instantiated inside `firrtl.when`!
      val memInWhenSrc =
        """module { firrtl.circuit "MemWhenTop" {
          |  firrtl.module @MemLeaf(
          |    in %clock: !firrtl.clock,
          |    in %raddr: !firrtl.uint<4>,
          |    out %rdata: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r = firrtl.mem Undefined {depth = 16 : i64, name = "sram", portNames = ["r"], readLatency = 1 : i32, writeLatency = 1 : i32} : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %p_addr = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %p_en   = firrtl.subfield %r[en]   : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %p_clk  = firrtl.subfield %r[clk]  : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %p_data = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<4>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    firrtl.matchingconnect %p_addr, %raddr : !firrtl.uint<4>
          |    firrtl.matchingconnect %p_en, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %p_clk, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rdata, %p_data : !firrtl.uint<8>
          |  }
          |  firrtl.module @MemWhenTop(
          |    in %clock: !firrtl.clock,
          |    in %g: !firrtl.uint<1>,
          |    in %raddr: !firrtl.uint<4>,
          |    out %rdata: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z = firrtl.constant 0 : !firrtl.uint<8>
          |    firrtl.matchingconnect %rdata, %z : !firrtl.uint<8>
          |    firrtl.when %g : !firrtl.uint<1> {
          |      %m_clk, %m_a, %m_d = firrtl.instance "dut.m" interesting_name @MemLeaf(in clock: !firrtl.clock, in raddr: !firrtl.uint<4>, out rdata: !firrtl.uint<8>)
          |      firrtl.matchingconnect %m_clk, %clock : !firrtl.clock
          |      firrtl.matchingconnect %m_a, %raddr : !firrtl.uint<4>
          |      firrtl.matchingconnect %rdata, %m_d : !firrtl.uint<8>
          |    }
          |  }
          |} }""".stripMargin
      withContext:
        val mod  = parseOrThrow(memInWhenSrc)
        new StateSnapshotPass().runStandalone(mod.getOperation)
        val om   = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        assert(om.memDrains.size == 1)
        assert(om.memDrains.head.instancePath == "MemWhenTop.dut\\.m")
        // Verify MLIR verifier + full firtool HW lowering succeeds cleanly!
        val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm   = summon[PassManagerApi].passManagerCreate
        try
          pm.enableVerifier(true)
          require(pm.preprocessTransforms(opts).succeeded)
          require(pm.chirrtlToLowFIRRTL(opts).succeeded)
          require(pm.lowFIRRTLToHW(opts, "memwhen.fir").succeeded)
          assert(pm.runOnOp(mod.getOperation).succeeded)
        finally
          pm.destroy()
          opts.destroy

    test("F6. LtlIff, 3-ary LtlAnd/LtlOr & Negedge Clock Differential Fuzzer vs Independent IEEE 1800-2017 Oracle"):
      // Test `iff` (both Assert and Cover, guarded & unguarded) and 3-ary `and`/`or` + `negedge` clock edge!
      val iffSrc =
        """module { firrtl.circuit "IffTop" {
          |  firrtl.module @IffTop(
          |    in %clock: !firrtl.clock,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %cc = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p1 = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %p2 = firrtl.int.ltl.implication %cc, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %iff = "firrtl.int.ltl.iff"(%p1, %p2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %iff {label = "a_iff"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %iff {label = "c_iff"} : !firrtl.uint<1>
          |    %and12 = firrtl.int.ltl.and %aa, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %and3 = firrtl.int.ltl.and %and12, %cc : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %or12 = firrtl.int.ltl.or %aa, %bb : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %or3  = firrtl.int.ltl.or %or12, %cc : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %and3 {label = "a_and3"} : !firrtl.uint<1>
          |    firrtl.int.verif.cover %or3 {label = "c_or3"} : !firrtl.uint<1>
          |    %neg_a = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 1 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %neg_a {label = "a_neg"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      def runIff(runOpt: Boolean): (BooleanTransitionSystem, Map[String, String]) = withContext:
        val mod     = parseOrThrow(iffSrc)
        if runOpt then runCseCanonicalize(mod)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.ltlMonitors.size == 5)
        assert(om.ltlMonitors.exists(m => m.label == "a_neg"))
        val exposed = exposeAllMonitorOutputs(circuit, "IffTop")
        (lowerToTs(mod, "IffTop"), exposed.map { case (p, d) => d.label -> p }.toMap)

      val (tsR, lR) = runIff(false)
      val (tsO, lO) = runIff(true)
      val simR      = new BitSimEvaluator(tsR)
      val simO      = new BitSimEvaluator(tsO)
      val iR        = tsR.inputs.zipWithIndex.toMap
      val iO        = tsO.inputs.zipWithIndex.toMap
      val oR        = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val oO        = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val aR        = new Array[Long](tsR.inputs.size)
      val aO        = new Array[Long](tsO.inputs.size)
      // Exhaustive across all 4,096 4-tick traces of (a, b, c)
      for batch <- 0 until 64 do
        val baseId = batch * 64
        var stR    = new Array[Long](tsR.states.size)
        var stO    = new Array[Long](tsO.states.size)
        val gotA   = new Array[Long](4)
        val gotC   = new Array[Long](4)
        val gotA3  = new Array[Long](4)
        val gotO3  = new Array[Long](4)
        for t <- 0 until 4 do
          var aL          = 0L; var bL = 0L; var cL = 0L
          var lane        = 0
          while lane < 64 do
            val id = baseId + lane
            if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
            if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
            if ((id >> (8 + t)) & 1) != 0 then cL |= (1L << lane)
            lane += 1
          java.util.Arrays.fill(aR, 0L)
          iR.get("a[0]").foreach(aR(_) = aL)
          iR.get("b[0]").foreach(aR(_) = bL)
          iR.get("c[0]").foreach(aR(_) = cL)
          val (nsR, resR) = simR.step64(aR, stR); stR = nsR

          java.util.Arrays.fill(aO, 0L)
          iO.get("a[0]").foreach(aO(_) = aL)
          iO.get("b[0]").foreach(aO(_) = bL)
          iO.get("c[0]").foreach(aO(_) = cL)
          val (nsO, resO) = simO.step64(aO, stO); stO = nsO

          for lbl <- Seq("a_iff", "c_iff", "a_and3", "c_or3", "a_neg") do assert(resR(oR(lR(lbl))) == resO(oO(lO(lbl))))
          gotA(t) = resR(oR(lR("a_iff")))
          gotC(t) = resR(oR(lR("c_iff")))
          gotA3(t) = resR(oR(lR("a_and3")))
          gotO3(t) = resR(oR(lR("c_or3")))

        for lane <- 0 until 64 do
          val id        = baseId + lane
          def a(k: Int) = ((id >> (0 + k)) & 1) != 0
          def b(k: Int) = ((id >> (4 + k)) & 1) != 0
          def c(k: Int) = ((id >> (8 + k)) & 1) != 0
          var expA      = 0; var expC = 0
          for s <- 0 until 4 do
            // p1 = a |-> ##1 b; p2 = c |-> b; iff = (p1 == p2), nonvacuous iff p1 nonvacuous OR p2 nonvacuous!
            val p2H  = !c(s) || b(s)
            val p2Nv = c(s)
            if !a(s) then
              // p1 = (true, vacuous) immediately at s!
              if !p2H then expA |= (1 << s)
              else if p2Nv then expC |= (1 << s)
            else if s + 1 < 4 then
              // p1 resolved at s + 1: (b(s+1), nonvacuous)
              val p1H = b(s + 1)
              if p1H != p2H then expA |= (1 << (s + 1))
              else expC |= (1 << (s + 1))
          var actA      = 0; var actC = 0
          for t <- 0 until 4 do
            if ((gotA(t) >>> lane) & 1L) != 0L then actA |= (1 << t)
            if ((gotC(t) >>> lane) & 1L) != 0L then actC |= (1 << t)
            assert((((gotA3(t) >>> lane) & 1L) != 0L) == !(a(t) && b(t) && c(t)))
            assert((((gotO3(t) >>> lane) & 1L) != 0L) == (a(t) || b(t) || c(t)))
          assert(actA == expA)
          assert(actC == expC)
end FameDifferentialFuzzSpec
