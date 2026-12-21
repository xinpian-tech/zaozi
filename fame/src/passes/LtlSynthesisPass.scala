// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.{
  FirrtlIrUtils,
  InstanceGraph,
  ModuleNamespace,
  ProbeSource,
  ProbeWiringHelper,
  ZaoziFirrtlPass
}
import me.jiuyang.zaozi.fame.om.{FameEventRecord, FameLtlMonitorRecord, FameOm}

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleFieldApi,
  FirrtlConvention,
  FirrtlDirection,
  FirrtlEventControl,
  FirrtlNameKind,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, ModuleApi, RegResetType, given}
import org.llvm.mlir.{MlirOperation, MlirValue}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, OperationApi, Type, Value, given}
import upickle.default.{write, ReadWriter}

import java.lang.foreign.Arena

enum LtlAssumeMode:
  case Strip, SynthesizeAsAssert

/** Pure FAME-dedicated LTL / SVA External Hardware Monitor Synthesis Pass (`--fame-ltl-synthesis`).
  *
  * Supported exact IEEE 1800-2017 Clause 16 subset (all unsupported constructs are rejected cleanly in preflight BEFORE
  * modifying the circuit IR):
  *   - **Clocking**: Single traceable root clock port and single edge polarity (`posedge` or `negedge`) per property.
  *     Multi-clock properties, `both-edge` clocks, clock-gated/derived clocks, and unclocked ops in clockless modules
  *     are rejected in preflight.
  *   - **Enclosing `firrtl.when`**: Treated as a sampled start condition matching CIRCT `ExpandWhens` (NOT an abort);
  *     pure combinational leaf cones inside `when` are cloned outside so future samples stay live.
  *   - **Disable semantics**: Explicit `verif.*` enable operand (`disable iff (!enable)`) and optional explicit
  *     `fame.disable_iff_port` circuit attribute. Literal `false` enables are eliminated; module `reset` is NEVER
  *     heuristically hijacked as a global disable. Note: FAME-1 models clock-edge-sampled `disable iff` (intra-cycle
  *     asynchronous pulses between active edges are outside FAME-1's synchronous model).
  *   - **Bounded sequences & properties** (exact per-attempt 3-valued Kleene monitor with early fail / early hit and
  *     IEEE §16.9.2.1 $\varepsilon$ empty-match rules): atoms, `##d`, `##[d:d+l]`, `concat`, `a[*base:base+m]`
  *     (including `base = 0`), `and`, `or`, `intersect`, `throughout`, nested `|->` / `|=>`, property `and`/`or`/`not`,
  *     and per-attempt non-vacuous `cover`.
  *   - **Unbounded safety**: `always(P)`, boolean-RHS weak `until` (`lhs until rhs` with single-failure termination),
  *     consequent `a[*base:$]` (`base >= 1`), `Cover(eventually(s))`, and top-level `always(unboundedNfaAnte |-> cons)`
  *     where `unboundedNfaAnte` supports `##[d:$]`, `[*base:$]`, `[->base:m]`, `[=base:m]` (`base >= 1`), `throughout`,
  *     `concat`, and `or`.
  *   - **Unbounded liveness**: Rejected by default (`boundedLivenessCycles = None`) to preserve IEEE semantics. Passing
  *     `boundedLivenessCycles = Some(N)` explicitly opts in to a per-age `N`-cycle diagnostic watchdog for
  *     `eventually(goal)`, `##[d:$] goal`, and `a[->base]` / `a[=base]` consequents.
  */
final class LtlSynthesisPass(
  boundedLivenessCycles: Option[Int] = None,
  assumeMode:            LtlAssumeMode = LtlAssumeMode.Strip,
  dutModuleName:         Option[String] = None)
    extends ZaoziFirrtlPass:
  boundedLivenessCycles.foreach { n =>
    require(
      n >= 1 && n <= LtlSynthesisPass.MaxUnrollBound,
      s"boundedLivenessCycles must be in 1..${LtlSynthesisPass.MaxUnrollBound}"
    )
  }

  val passName:        String = "FameLtlSynthesis"
  val passArgument:    String = "fame-ltl-synthesis"
  val passDescription: String =
    "Extract LTL/verif properties outside DUT via FIRRTL Probes into exact per-attempt external hardware monitors and FAME OM"

  import LtlSynthesisPass.*

  /** Immutable AST snapshot of an LTL expression tree captured from DUT before any IR mutation. */
  private sealed trait LtlExpr
  private final case class LeafRef(leafKey: Int)                                              extends LtlExpr
  private final case class ConstBit(bit: Int)                                                 extends LtlExpr
  private final case class ClockedAtom(inner: LtlExpr, edge: FirrtlEventControl)              extends LtlExpr
  private final case class LtlAnd(args: Vector[LtlExpr])                                      extends LtlExpr
  private final case class LtlIntersect(args: Vector[LtlExpr])                                extends LtlExpr
  private final case class LtlOr(args: Vector[LtlExpr])                                       extends LtlExpr
  private final case class LtlNot(inner: LtlExpr)                                             extends LtlExpr
  private final case class ClockedDelay(inner: LtlExpr, delay: Int, length: Option[Int], edge: FirrtlEventControl)
      extends LtlExpr
  private final case class LtlConcat(args: Vector[LtlExpr])                                   extends LtlExpr
  private final case class ClockedRepeat(inner: LtlExpr, base: Int, more: Option[Int], edge: FirrtlEventControl)
      extends LtlExpr
  private final case class ClockedGotoRepeat(inner: LtlExpr, base: Int, more: Option[Int], edge: FirrtlEventControl)
      extends LtlExpr
  private final case class ClockedNonConsecRepeat(
    inner: LtlExpr,
    base:  Int,
    more:  Option[Int],
    edge:  FirrtlEventControl)
      extends LtlExpr
  private final case class LtlImplication(ante: LtlExpr, cons: LtlExpr)                       extends LtlExpr
  private final case class LtlImplies(ante: LtlExpr, cons: LtlExpr)                           extends LtlExpr
  private final case class LtlIff(lhs: LtlExpr, rhs: LtlExpr)                                 extends LtlExpr
  private final case class ClockedUntil(lhs: LtlExpr, rhs: LtlExpr, edge: FirrtlEventControl) extends LtlExpr
  private final case class ClockedEventually(goal: LtlExpr, edge: FirrtlEventControl)         extends LtlExpr

  private enum PropEnable:
    case Always
    case Never
    case Signal(leafKey: Int)

  private final case class CapturedProp(
    moduleName:     String,
    kind:           String,      // "LtlAssert" | "Cover" | "Assume"
    label:          String,
    localClockPort: String,
    edge:           FirrtlEventControl,
    layerPath:      Vector[String],
    expr:           LtlExpr,
    enable:         PropEnable,
    startGuardKey:  Option[Int], // sampled start guard from enclosing `firrtl.when` (NOT `disable iff`!)
    propIdx:        Int)

  private final case class LeafTag(
    propModule: String,
    leafKey:    Int)

  private final case class ClockCtx(
    clock:        Value,
    edge:         FirrtlEventControl,
    initAsyncRst: Value,
    disableIff:   Option[Value])

  /** Constant-folded 1-bit hardware value for compact Kleene 3-valued circuit emission. */
  private enum BitVal:
    case Zero
    case One
    case Dyn(v: Value)

  /** 3-valued Kleene truth `(mustTrue, mayTrue)` with invariant `mustTrue => mayTrue`. */
  private final case class Tri(mustTrue: BitVal, mayTrue: BitVal)

  /** Exact $\varepsilon$-aware bounded sequence evaluation result. */
  private final case class SeqTri(empty: Tri, ends: Map[Int, Tri])

  private type MemoKey = (LtlExpr, Long, Option[Long], FirrtlEventControl, Boolean)

  private val PureCombOps: Set[String] = Set(
    "firrtl.constant",
    "firrtl.node",
    "firrtl.and",
    "firrtl.or",
    "firrtl.xor",
    "firrtl.not",
    "firrtl.eq",
    "firrtl.neq",
    "firrtl.lt",
    "firrtl.leq",
    "firrtl.gt",
    "firrtl.geq",
    "firrtl.add",
    "firrtl.sub",
    "firrtl.bits",
    "firrtl.head",
    "firrtl.tail",
    "firrtl.cat",
    "firrtl.mux",
    "firrtl.asUInt",
    "firrtl.asSInt",
    "firrtl.pad",
    "firrtl.shl",
    "firrtl.shr",
    "firrtl.dshl",
    "firrtl.dshr",
    "firrtl.andr",
    "firrtl.orr",
    "firrtl.xorr",
    "firrtl.neg",
    "firrtl.cvt",
    "firrtl.subfield",
    "firrtl.subindex",
    "firrtl.subaccess",
    "firrtl.bitcast"
  )

  private def peelNode(
    v: Value
  )(
    using Arena
  ): Value =
    var cur = v
    while !cur.isNull && cur.isOpResult && cur.opResultGetOwner.getName.str == "firrtl.node" &&
      cur.opResultGetOwner.getNumOperands >= 1
    do cur = cur.opResultGetOwner.getOperand(0)
    cur

  private def readEdgeStrict(
    op:  Operation,
    ctx: String
  )(
    using Arena
  ): FirrtlEventControl =
    FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("edge")) match
      case Some(0L) | None => FirrtlEventControl.AtPosEdge
      case Some(1L)        => FirrtlEventControl.AtNegEdge
      case Some(other)     =>
        throw new IllegalStateException(
          s"LtlSynthesisPass ($ctx): unsupported clock edge control ($other) on '${op.getName.str}' (only posedge/negedge supported)"
        )

  private def readCheckedBound(
    op:   Operation,
    name: String,
    ctx:  String
  )(
    using Arena
  ): Option[Int] =
    FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName(name)).map { raw =>
      if raw < 0L || raw > MaxUnrollBound.toLong then
        throw new IllegalStateException(
          s"LtlSynthesisPass ($ctx): attribute '$name' = $raw on '${op.getName.str}' is out of supported range [0, $MaxUnrollBound]"
        )
      raw.toInt
    }

  private def addChecked(a: Long, b: Long, ctx: String): Long =
    val s = a + b
    if s < 0L || s > MaxUnrollBound.toLong then
      throw new IllegalStateException(
        s"LtlSynthesisPass ($ctx): combined temporal horizon $s exceeds max $MaxUnrollBound"
      )
    s

  private def mulChecked(a: Long, b: Long, ctx: String): Long =
    if a == 0L || b == 0L then 0L
    else if a > MaxUnrollBound.toLong / b then
      throw new IllegalStateException(s"LtlSynthesisPass ($ctx): combined temporal horizon exceeds max $MaxUnrollBound")
    else a * b

  /** Flattens nested `LtlConcat` nodes (Zaozi builds chained `##` as nested binary concats). */
  private def normalizeExpr(e: LtlExpr): LtlExpr = e match
    case ClockedAtom(inner, edge)            => ClockedAtom(normalizeExpr(inner), edge)
    case LtlNot(inner)                       => LtlNot(normalizeExpr(inner))
    case LtlAnd(args)                        => LtlAnd(args.map(normalizeExpr))
    case LtlOr(args)                         => LtlOr(args.map(normalizeExpr))
    case LtlIntersect(args)                  => LtlIntersect(args.map(normalizeExpr))
    case ClockedDelay(inner, d, len, edge)   => ClockedDelay(normalizeExpr(inner), d, len, edge)
    case LtlConcat(args)                     =>
      // Preserve hoisted-clock boundaries (ExportVerilog::getCommonLTLSequenceClock): only flatten a nested
      // LtlConcat when its common clock/edge matches the parent's, so mixing an unclocked sibling with a
      // uniformly-clocked inner concat never destroys the inner concat's hoisted clock context!
      val normArgs  = args.map(normalizeExpr)
      val parentClk = commonSeqClockEdge(LtlConcat(normArgs))
      val flat      = normArgs.flatMap {
        case sub @ LtlConcat(subArgs) if commonSeqClockEdge(sub) == parentClk => subArgs
        case other                                                            => Vector(other)
      }
      if flat.size == 1 then flat.head else LtlConcat(flat)
    case ClockedRepeat(inner, b, m, edge)    => ClockedRepeat(normalizeExpr(inner), b, m, edge)
    case ClockedGotoRepeat(inner, b, m, e)   => ClockedGotoRepeat(normalizeExpr(inner), b, m, e)
    case ClockedNonConsecRepeat(in, b, m, e) => ClockedNonConsecRepeat(normalizeExpr(in), b, m, e)
    case LtlImplication(ante, cons)          => LtlImplication(normalizeExpr(ante), normalizeExpr(cons))
    case LtlImplies(ante, cons)              => LtlImplies(normalizeExpr(ante), normalizeExpr(cons))
    case LtlIff(lhs, rhs)                    => LtlIff(normalizeExpr(lhs), normalizeExpr(rhs))
    case ClockedUntil(lhs, rhs, edge)        =>
      def peelClockedZero(x: LtlExpr): LtlExpr = x match
        case ClockedAtom(inner, _) => peelClockedZero(inner)
        case other                 => other
      val nRhs = normalizeExpr(rhs)
      val effRhs = peelClockedZero(nRhs) match
        case ConstBit(0) => ConstBit(0)
        case _           => nRhs
      ClockedUntil(normalizeExpr(lhs), effRhs, edge)
    case ClockedEventually(goal, edge)       => ClockedEventually(normalizeExpr(goal), edge)
    case other                               => other

  /** Returns `true` iff `e` is a 0-cycle boolean expression (no temporal advance). */
  private def isBoolExpr(e: LtlExpr): Boolean = e match
    case LeafRef(_) | ConstBit(_) => true
    case ClockedAtom(inner, _)    => isBoolExpr(inner)
    case LtlNot(inner)            => isBoolExpr(inner)
    case LtlAnd(args)             => args.forall(isBoolExpr)
    case LtlOr(args)              => args.forall(isBoolExpr)
    case LtlIntersect(args)       => args.forall(isBoolExpr)
    case _                        => false

  /** IEEE 1800-2017 §16.9.2: goto (`[->...]`) and non-consecutive (`[=...]`) repetition require a Boolean operand
    * (`UInt<1>` or `clocked_atom` over `UInt<1>`), rejecting sequence/property operators (`and`, `or`, `intersect`,
    * `not`, concatenation, or chained repetition) that CIRCT exports as `(a and b)[->1]` (`RPTBOL`).
    */
  private def isBooleanOccurrenceOperand(e: LtlExpr): Boolean = e match
    case LeafRef(_) | ConstBit(_) => true
    case ClockedAtom(inner, _)    => isBooleanOccurrenceOperand(inner)
    case _                        => false

  /** Separates `throughout` predicates (`repeat(boolPred, 0, None)`) from the remaining intersected sequences. */
  private def splitThroughout(args: Vector[LtlExpr]): (Vector[(LtlExpr, FirrtlEventControl)], Vector[LtlExpr]) =
    val preds = mutable.ArrayBuffer.empty[(LtlExpr, FirrtlEventControl)]
    val seqs  = mutable.ArrayBuffer.empty[LtlExpr]
    for a <- args do
      a match
        case ClockedRepeat(inner, 0, None, edge) if isBoolExpr(inner) => preds += ((inner, edge))
        case other                                                    => seqs += other
    (preds.toVector, seqs.toVector)

  /** Bounded sequence info: `(canMatchEmpty, exactNonEmptyEndpointsSet)` where `nonEmptyEnds` is the exact set of
    * structurally reachable non-empty match durations `0 .. MaxUnrollBound`. Returns `None` if `e` is NOT a bounded
    * sequence (e.g. unbounded delay/repeat, goto/nonconsec, or property op).
    */
  private final case class BoundedSeqInfo(canEmpty: Boolean, nonEmptyEnds: Set[Int]):
    def maxNonEmptyD: Option[Int] = nonEmptyEnds.reduceOption(math.max)
    def maxHorizon:   Int         = maxNonEmptyD.getOrElse(0)

  /** Mirrors CIRCT `ExportVerilog.cpp::getCommonLTLSequenceClock`: returns `Some(edge)` iff `e` has an explicit
    * single-clock event shared across all top-level sequence operands (so `ExportVerilog` hoists `@(edge clk)` outside
    * `ltl.concat` and omits `##0` before same-clock `ClockedDelay`).
    */
  private def commonSeqClockEdge(e: LtlExpr): Option[FirrtlEventControl] = e match
    case ClockedAtom(_, edge)                => Some(edge)
    case ClockedDelay(_, _, _, edge)         => Some(edge)
    case ClockedRepeat(_, _, _, edge)        => Some(edge)
    case ClockedGotoRepeat(_, _, _, edge)    => Some(edge)
    case ClockedNonConsecRepeat(_, _, _, e)  => Some(e)
    case LtlConcat(args) if args.nonEmpty    =>
      val es = args.map(commonSeqClockEdge)
      if es.forall(_.isDefined) && es.distinct.size == 1 then es.head else None
    case LtlAnd(args) if args.nonEmpty       =>
      val es = args.map(commonSeqClockEdge)
      if es.forall(_.isDefined) && es.distinct.size == 1 then es.head else None
    case LtlOr(args) if args.nonEmpty        =>
      val es = args.map(commonSeqClockEdge)
      if es.forall(_.isDefined) && es.distinct.size == 1 then es.head else None
    case LtlIntersect(args) if args.nonEmpty =>
      val es = args.map(commonSeqClockEdge)
      if es.forall(_.isDefined) && es.distinct.size == 1 then es.head else None
    case _                                   => None

  private def boundedSeqInfo(e: LtlExpr, ctx: String, inClockCtx: Boolean = false): Option[BoundedSeqInfo] = e match
    // Both `ConstBit(0)` and `ConstBit(1)` are 1-cycle atoms at offset 0 (preserving horizon for `a |=> 1'b0`!)
    case LeafRef(_) | ConstBit(0) | ConstBit(1) => Some(BoundedSeqInfo(canEmpty = false, nonEmptyEnds = Set(0)))
    case ClockedAtom(inner, _)                  => boundedSeqInfo(inner, ctx, inClockCtx)
    case LtlNot(inner) if isBoolExpr(inner)     => Some(BoundedSeqInfo(canEmpty = false, nonEmptyEnds = Set(0)))
    case LtlNot(_)                              => None
    case ClockedDelay(inner, d, Some(l), _)     =>
      val dMax     = addChecked(d.toLong, l.toLong, ctx).toInt
      val childCtx = inClockCtx || d > 0 || l > 0
      boundedSeqInfo(inner, ctx, childCtx).map { in =>
        val neFromIn =
          for h <- in.nonEmptyEnds; step <- d to dMax
          yield addChecked(h.toLong, step.toLong, ctx).toInt
        val neFromEm = if in.canEmpty then (math.max(1, d) to dMax).map(_ - 1).toSet else Set.empty[Int]
        BoundedSeqInfo(canEmpty = in.canEmpty && d == 0, nonEmptyEnds = neFromIn ++ neFromEm)
      }
    case ClockedDelay(_, _, None, _)            => None
    case LtlConcat(args)                        =>
      // Match CIRCT ExportVerilog.cpp: when inside an enclosing same-clock context OR all operands of `ltl.concat`
      // share a common explicit clock event (hoisted by ExportVerilog), `ltl.concat(lhs, clocked_delay(rhs, d, l))`
      // emits `lhs ##[d:d+l] rhs` (no `##0` separator); otherwise it emits explicit `##0` fusion.
      val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
      if args.isEmpty then Some(BoundedSeqInfo(canEmpty = true, nonEmptyEnds = Set.empty))
      else
        args.tail.foldLeft(boundedSeqInfo(args.head, ctx, effCtx)) { (accOpt, elem) =>
          accOpt.flatMap { acc =>
            if effCtx then
              elem match
                case ClockedDelay(rhs, d, Some(l), _) =>
                  val dMax = addChecked(d.toLong, l.toLong, ctx).toInt
                  boundedSeqInfo(rhs, ctx, inClockCtx = true).map { r =>
                    val ends     = mutable.HashSet.empty[Int]
                    for m1 <- acc.nonEmptyEnds do
                      for m2 <- r.nonEmptyEnds; step <- d to dMax do
                        ends += addChecked(addChecked(m1.toLong, step.toLong, ctx), m2.toLong, ctx).toInt
                      if r.canEmpty then
                        for step <- math.max(1, d) to dMax do
                          ends += addChecked(m1.toLong, (step - 1).toLong, ctx).toInt
                    if acc.canEmpty then
                      for m2 <- r.nonEmptyEnds; step <- math.max(1, d) to dMax do
                        ends += addChecked((step - 1).toLong, m2.toLong, ctx).toInt
                      if r.canEmpty then for step <- math.max(2, d) to dMax do ends += (step - 2)
                    val newEmpty = acc.canEmpty && r.canEmpty && (d <= 1 && dMax >= 1)
                    BoundedSeqInfo(newEmpty, ends.toSet)
                  }
                case other                            =>
                  boundedSeqInfo(other, ctx, inClockCtx = true).map { r =>
                    // IEEE 1800-2017 §16.9.2.1: `##0` fusion requires 1 overlapping tick, so `empty ##0 empty` has NO match!
                    val ends =
                      for m1 <- acc.nonEmptyEnds; m2 <- r.nonEmptyEnds
                      yield addChecked(m1.toLong, m2.toLong, ctx).toInt
                    BoundedSeqInfo(canEmpty = false, nonEmptyEnds = ends)
                  }
            else
              boundedSeqInfo(elem, ctx, inClockCtx = false).map { r =>
                // IEEE 1800-2017 §16.9.2.1: `##0` fusion requires 1 overlapping tick, so `empty ##0 empty` has NO match!
                val ends =
                  for m1 <- acc.nonEmptyEnds; m2 <- r.nonEmptyEnds
                  yield addChecked(m1.toLong, m2.toLong, ctx).toInt
                BoundedSeqInfo(canEmpty = false, nonEmptyEnds = ends)
              }
          }
        }
    case ClockedRepeat(inner, base, Some(m), _) =>
      val maxReps = addChecked(base.toLong, m.toLong, ctx).toInt
      boundedSeqInfo(inner, ctx, inClockCtx = true).map { in =>
        if maxReps == 0 then BoundedSeqInfo(canEmpty = true, nonEmptyEnds = Set.empty)
        else
          var curEm   = true
          var curNe   = Set.empty[Int]
          var unionEm = base == 0
          val unionNe = mutable.HashSet.empty[Int]
          for rep <- 1 to maxReps do
            val nextEm = curEm && in.canEmpty
            val nextNe =
              (if in.canEmpty then curNe else Set.empty[Int]) ++
                (if curEm then in.nonEmptyEnds else Set.empty[Int]) ++
                (for m1 <- curNe; m2 <- in.nonEmptyEnds
                yield addChecked(addChecked(m1.toLong, 1L, ctx), m2.toLong, ctx).toInt)
            curEm = nextEm
            curNe = nextNe
            if rep >= base then
              if curEm then unionEm = true
              unionNe ++= curNe
          BoundedSeqInfo(canEmpty = unionEm, nonEmptyEnds = unionNe.toSet)
      }
    case ClockedRepeat(_, _, None, _)           => None
    case LtlOr(args)                            =>
      val rs = args.map(boundedSeqInfo(_, ctx, inClockCtx))
      if rs.forall(_.isDefined) then
        val flat = rs.flatten
        Some(BoundedSeqInfo(flat.exists(_.canEmpty), flat.foldLeft(Set.empty[Int])(_ ++ _.nonEmptyEnds)))
      else None
    case LtlAnd(args)                           =>
      val rs = args.map(boundedSeqInfo(_, ctx, inClockCtx))
      if rs.forall(_.isDefined) then
        val flat = rs.flatten
        if flat.isEmpty then Some(BoundedSeqInfo(canEmpty = true, nonEmptyEnds = Set.empty))
        else
          val acc = flat.tail.foldLeft(flat.head) { (a, b) =>
            if (!a.canEmpty && a.nonEmptyEnds.isEmpty) || (!b.canEmpty && b.nonEmptyEnds.isEmpty) then
              BoundedSeqInfo(canEmpty = false, nonEmptyEnds = Set.empty)
            else
              val ends =
                (for e1 <- a.nonEmptyEnds; e2 <- b.nonEmptyEnds yield math.max(e1, e2)) ++
                  (if a.canEmpty then b.nonEmptyEnds else Set.empty[Int]) ++
                  (if b.canEmpty then a.nonEmptyEnds else Set.empty[Int])
              BoundedSeqInfo(a.canEmpty && b.canEmpty, ends)
          }
          Some(acc)
      else None
    case LtlIntersect(args)                     =>
      val (_, seqs) = splitThroughout(args)
      if seqs.isEmpty then None
      else
        val rs = seqs.map(boundedSeqInfo(_, ctx, inClockCtx))
        if rs.forall(_.isDefined) then
          val flat  = rs.flatten
          val canEm = flat.forall(_.canEmpty)
          val ends  = flat.map(_.nonEmptyEnds).reduce(_ intersect _)
          Some(BoundedSeqInfo(canEm, ends))
        else None
    case _                                      => None

  /** Returns `Some(maxHorizon)` if `e` is a bounded property directly evaluable by our exact per-attempt Kleene engine
    * (with checked `Long` horizon bounds), or `None` if `e` contains unbounded constructs.
    */
  private def boundedPropHorizon(e: LtlExpr, ctx: String, inClockCtx: Boolean = false): Option[Int] = e match
    case ClockedAtom(inner, _)                                                            => boundedPropHorizon(inner, ctx, inClockCtx)
    case LtlNot(inner)                                                                    => boundedPropHorizon(inner, ctx, inClockCtx)
    case LtlImplication(ante, cons)                                                       =>
      for
        aInfo <- boundedSeqInfo(ante, ctx, inClockCtx)
        cHor  <- boundedPropHorizon(cons, ctx, inClockCtx)
      yield aInfo.maxNonEmptyD.map(h => addChecked(h.toLong, cHor.toLong, ctx).toInt).getOrElse(0)
    case LtlImplies(ante, cons)                                                           =>
      for
        h1 <- boundedPropHorizon(ante, ctx, inClockCtx)
        h2 <- boundedPropHorizon(cons, ctx, inClockCtx)
      yield math.max(h1, h2)
    case LtlIff(lhs, rhs)                                                                 =>
      for
        h1 <- boundedPropHorizon(lhs, ctx, inClockCtx)
        h2 <- boundedPropHorizon(rhs, ctx, inClockCtx)
      yield math.max(h1, h2)
    case ClockedDelay(bodyP, d, Some(0), _) if boundedSeqInfo(e, ctx, inClockCtx).isEmpty =>
      boundedPropHorizon(bodyP, ctx, inClockCtx || d > 0).map(h => addChecked(d.toLong, h.toLong, ctx).toInt)
    case LtlAnd(args)                                                                     =>
      if seqMatchProfile(e, ctx, inClockCtx).isDefined then
        // Sequence `and` in property position: any empty-capable sequence operand (`canMatchEmpty == true`,
        // e.g. `b[*0:1]`, `b[*0]`, `b[*0:$]`) satisfies its branch at offset 0 via its empty match (IEEE 1800 §16.9.5).
        val hs = args.map { a =>
          if seqMatchProfile(a, ctx, inClockCtx).exists(_._1) then Some(0)
          else boundedPropHorizon(a, ctx, inClockCtx)
        }
        if hs.forall(_.isDefined) then Some(hs.flatten.foldLeft(0)(math.max)) else None
      else
        val hs = args.map(boundedPropHorizon(_, ctx, inClockCtx))
        if hs.forall(_.isDefined) then Some(hs.flatten.foldLeft(0)(math.max)) else None
    case LtlOr(args)                                                                      =>
      val hs = args.map(boundedPropHorizon(_, ctx, inClockCtx))
      if hs.forall(_.isDefined) then Some(hs.flatten.foldLeft(0)(math.max)) else None
    case ClockedRepeat(inner, base, None, _) if base >= 1                                 =>
      // As a property consequent, `s[*base:$]` holds iff `s[*base]` holds!
      boundedSeqInfo(ClockedRepeat(inner, base, Some(0), FirrtlEventControl.AtPosEdge), ctx, inClockCtx = true)
        .map(_.maxHorizon)
    case other                                                                            =>
      boundedSeqInfo(other, ctx, inClockCtx).map(_.maxHorizon)

  /** Returns `Some((canMatchEmpty, canMatchNonEmpty))` for ANY syntactic sequence (bounded OR unbounded), or `None` if
    * `e` contains a property-only operator (`|->`, `implies`, `iff`, `until`, `eventually`, or temporal `not`).
    */
  private def seqMatchProfile(
    e:          LtlExpr,
    ctx:        String,
    inClockCtx: Boolean = false
  ): Option[(Boolean, Boolean)] =
    boundedSeqInfo(e, ctx, inClockCtx) match
      case Some(info) => Some((info.canEmpty, info.nonEmptyEnds.nonEmpty))
      case None       =>
        e match
          case ClockedAtom(inner, _)                           => seqMatchProfile(inner, ctx, inClockCtx)
          case ClockedDelay(inner, d, lOpt, _)                 =>
            val childCtx = inClockCtx || d > 0 || !lOpt.contains(0)
            seqMatchProfile(inner, ctx, childCtx).map { case (inEm, inNe) =>
              val dMaxGe1 = lOpt.forall(l => d + l >= 1)
              (d == 0 && inEm, inNe || (inEm && dMaxGe1))
            }
          case LtlConcat(args)                                 =>
            val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
            if args.isEmpty then Some((true, false))
            else
              args.tail.foldLeft(seqMatchProfile(args.head, ctx, effCtx)) { (accOpt, elem) =>
                accOpt.flatMap { case (accEm, accNe) =>
                  if effCtx then
                    elem match
                      case ClockedDelay(rhs, d, lOpt, _) =>
                        seqMatchProfile(rhs, ctx, inClockCtx = true).map { case (rEm, rNe) =>
                          val dMaxGe1 = lOpt.forall(l => d + l >= 1)
                          val dMaxGe2 = lOpt.forall(l => d + l >= 2)
                          val newEm   = accEm && rEm && d <= 1 && dMaxGe1
                          val newNe   =
                            (accNe && rNe) || (accNe && rEm && dMaxGe1) || (accEm && rNe && dMaxGe1) ||
                              (accEm && rEm && dMaxGe2)
                          (newEm, newNe)
                        }
                      case other                         =>
                        seqMatchProfile(other, ctx, inClockCtx = true).map { case (_, rNe) =>
                          (false, accNe && rNe)
                        }
                  else
                    seqMatchProfile(elem, ctx, inClockCtx = false).map { case (_, rNe) =>
                      (false, accNe && rNe)
                    }
                }
              }
          case ClockedRepeat(inner, base, moreOpt, _)          =>
            seqMatchProfile(inner, ctx, inClockCtx = true).map { case (inEm, inNe) =>
              if base == 0 && moreOpt.contains(0) then (true, false)
              else ((base == 0) || inEm, inNe)
            }
          case ClockedGotoRepeat(inner, base, moreOpt, _)      =>
            seqMatchProfile(inner, ctx, inClockCtx = true).map { case (_, inNe) =>
              if base == 0 && moreOpt.contains(0) then (true, false)
              else (base == 0, inNe)
            }
          case ClockedNonConsecRepeat(inner, base, moreOpt, _) =>
            seqMatchProfile(inner, ctx, inClockCtx = true).map { case (_, inNe) =>
              if base == 0 && moreOpt.contains(0) then (true, false)
              else (base == 0, inNe)
            }
          case LtlOr(args)                                     =>
            val ps = args.map(seqMatchProfile(_, ctx, inClockCtx))
            if ps.forall(_.isDefined) then
              val f = ps.flatten
              Some((f.exists(_._1), f.exists(_._2)))
            else None
          case LtlAnd(args)                                    =>
            val ps = args.map(seqMatchProfile(_, ctx, inClockCtx))
            if ps.forall(_.isDefined) then
              val f       = ps.flatten
              val anyDead = f.exists(x => !x._1 && !x._2)
              if anyDead then Some((false, false))
              else Some((f.forall(_._1), f.exists(_._2)))
            else None
          case LtlIntersect(args)                              =>
            val (_, seqs) = splitThroughout(args)
            val ps        = seqs.map(seqMatchProfile(_, ctx, inClockCtx))
            if seqs.nonEmpty && ps.forall(_.isDefined) then
              val f = ps.flatten
              Some((f.forall(_._1), f.forall(_._2)))
            else None
          case _                                               => None

  /** Enforces IEEE 1800-2017 §16.12.7 & §16.12.22 non-emptiness and non-degeneracy strictly at every property-position
    * sequence boundary and every implication antecedent boundary (permitting legal nullable sub-sequences inside
    * non-empty sequences like `a ##2 b[*0]` AND dead branches inside valid disjunctions like `(a[*0] ##0 b) or en`).
    */
  private def validateSequenceBoundaries(e: LtlExpr, ctx: String, inClockCtx: Boolean = false): Unit =
    seqMatchProfile(e, ctx, inClockCtx) match
      case Some((canEm, canNe)) =>
        if canEm then
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): sequence used as property must not admit an empty match (IEEE 1800 §16.12.22): $e"
          )
        if !canNe then
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): degenerate sequence admits no match (IEEE 1800 §16.12.22): $e"
          )
      case None                 =>
        e match
          case ClockedAtom(inner, _)             =>
            validateSequenceBoundaries(inner, ctx, inClockCtx)
          case LtlNot(inner)                     =>
            validateSequenceBoundaries(inner, ctx, inClockCtx)
          case LtlImplication(ante, cons)        =>
            // IEEE 1800-2017 §16.12.22(b) & §16.12.7: an overlapped antecedent requires nondegeneracy (`canNe == true`,
            // admitting at least one nonempty match); empty matches of `ante` are ignored (`a[*0:1] |-> b` == `a |-> b`),
            // while purely empty/dead antecedents (`a[*0] |-> b`) are rejected!
            seqMatchProfile(ante, ctx, inClockCtx) match
              case Some((_, false)) =>
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): degenerate antecedent sequence admits no nonempty match (IEEE 1800 §16.12.22): $ante"
                )
              case Some((_, true))  => ()
              case None             =>
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): implication antecedent must be a sequence, got property: $ante"
                )
            validateSequenceBoundaries(cons, ctx, inClockCtx)
          case LtlImplies(ante, cons)            =>
            validateSequenceBoundaries(ante, ctx, inClockCtx)
            validateSequenceBoundaries(cons, ctx, inClockCtx)
          case LtlIff(lhs, rhs)                  =>
            validateSequenceBoundaries(lhs, ctx, inClockCtx)
            validateSequenceBoundaries(rhs, ctx, inClockCtx)
          case ClockedUntil(lhs, ConstBit(0), _) =>
            validateSequenceBoundaries(lhs, ctx, inClockCtx = true)
          case ClockedUntil(lhs, rhs, _)         =>
            validateSequenceBoundaries(lhs, ctx, inClockCtx = true)
            validateSequenceBoundaries(rhs, ctx, inClockCtx = true)
          case ClockedEventually(goal, _)        =>
            validateSequenceBoundaries(goal, ctx, inClockCtx = true)
          case ClockedDelay(bodyP, d, l, _)      =>
            validateSequenceBoundaries(bodyP, ctx, inClockCtx || d > 0 || !l.contains(0))
          case LtlAnd(args)                      =>
            args.foreach(validateSequenceBoundaries(_, ctx, inClockCtx))
          case LtlOr(args)                       =>
            args.foreach(validateSequenceBoundaries(_, ctx, inClockCtx))
          case _                                 => ()

  /** Returns `true` iff `e` admits at most ONE match endpoint per evaluation start (so a free-running NFA cannot
    * continue firing after an enclosing attempt has already failed or succeeded).
    */
  private def isSingleEndpointNfa(
    e:             LtlExpr,
    inClockCtx:    Boolean = false,
    allowTopEmpty: Boolean = false
  ): Boolean =
    if isBoolExpr(e) then true
    else
      boundedSeqInfo(e, "isSingleEndpointNfa", inClockCtx) match
        case Some(info) =>
          // Return the bounded endpoint count directly (never fall through to structural recursion, which misses
          // multi-endpoint sequences created by nullable prefixes such as `a[*0:1] ##1 b` -> endpoints `{0, 1}`).
          if allowTopEmpty then info.nonEmptyEnds.size <= 1
          else !info.canEmpty && info.nonEmptyEnds.size <= 1
        case None       =>
          e match
            case ClockedAtom(inner, _)                                   =>
              isSingleEndpointNfa(inner, inClockCtx, allowTopEmpty)
            case LtlConcat(args)                                         =>
              val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
              args.forall(isSingleEndpointNfa(_, effCtx, allowTopEmpty = false))
            case ClockedDelay(inner, d, Some(0), _)                      =>
              isSingleEndpointNfa(inner, inClockCtx || d > 0, allowTopEmpty = false)
            case ClockedRepeat(inner, base, Some(0), _) if base >= 1     =>
              isSingleEndpointNfa(inner, inClockCtx = true, allowTopEmpty = false)
            case ClockedGotoRepeat(inner, base, Some(0), _) if base >= 1 =>
              isBoolExpr(inner)
            case LtlIntersect(args)                                      =>
              val (_, seqs) = splitThroughout(args)
              (seqs.nonEmpty && seqs.forall(isBoolExpr)) ||
              (seqs.size == 1 && isSingleEndpointNfa(seqs.head, inClockCtx, allowTopEmpty))
            case _                                                       => false

  /** Validates an unbounded sequence usable as a free-running exact NFA (top-level antecedent or `Cover`). */
  private def validateUnboundedNfaSeq(e: LtlExpr, ctx: String, inClockCtx: Boolean = false): Unit =
    boundedSeqInfo(e, ctx, inClockCtx) match
      case Some(info) =>
        if info.canEmpty then
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): empty-matching bounded sequence inside unbounded NFA is unsupported: $e"
          )
      case None       =>
        e match
          case ClockedAtom(inner, _)                     => validateUnboundedNfaSeq(inner, ctx, inClockCtx)
          case LtlOr(args)                               => args.foreach(validateUnboundedNfaSeq(_, ctx, inClockCtx))
          case LtlConcat(args)                           =>
            val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
            args.foreach(validateUnboundedNfaSeq(_, ctx, effCtx))
          case ClockedDelay(inner, d, l, _)              =>
            validateUnboundedNfaSeq(inner, ctx, inClockCtx || d > 0 || !l.contains(0))
          case ClockedRepeat(inner, base, _, _)          =>
            if base == 0 || seqMatchProfile(inner, ctx, inClockCtx = true).exists(_._1) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): repetition over zero/empty-matching sequence outside `throughout` is unsupported in NFA context: $e"
              )
            validateUnboundedNfaSeq(inner, ctx, inClockCtx = true)
          case ClockedGotoRepeat(inner, base, _, _)      =>
            if base == 0 || !isBoolExpr(inner) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): goto repetition requires base >= 1 and boolean operand: $e"
              )
          case ClockedNonConsecRepeat(inner, base, _, _) =>
            if base == 0 || !isBoolExpr(inner) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): non-consecutive repetition requires base >= 1 and boolean operand: $e"
              )
          case LtlIntersect(args)                        =>
            val (_, seqs) = splitThroughout(args)
            if seqs.nonEmpty && seqs.forall(isBoolExpr) then ()
            else if seqs.size == 1 then validateUnboundedNfaSeq(seqs.head, ctx, inClockCtx)
            else
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): unbounded multi-sequence ltl.intersect (non-throughout) is unsupported: $e"
              )
          case LtlAnd(_)                                 =>
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): sequence ltl.and with unbounded operand is unsupported (cannot correlate unbounded starts): $e"
            )
          case other                                     =>
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): unsupported unbounded sequence expression: $other"
            )

  private def isWatchdogLivenessProp(e: LtlExpr): Boolean = e match
    case ClockedAtom(inner, _)                              => isWatchdogLivenessProp(inner)
    case ClockedEventually(_, _)                            => true
    case ClockedDelay(_, _, None, _)                        => true
    case ClockedGotoRepeat(_, base, _, _) if base >= 1      => true
    case ClockedNonConsecRepeat(_, base, _, _) if base >= 1 => true
    case _                                                  => false

  /** Returns `true` iff an unbounded body `P` under unguarded `always(P)` has monotone / lockstep failure times (so a
    * younger check cannot fail strictly before an older pending check and suppress it).
    */
  private def isExactUnboundedAlwaysBody(e: LtlExpr): Boolean = e match
    case ClockedAtom(inner, _)                  => isExactUnboundedAlwaysBody(inner)
    case ClockedUntil(l, r, _)                  => isBoolExpr(l) && isBoolExpr(r)
    case LtlImplication(ante, cons)             =>
      isSingleEndpointNfa(ante, inClockCtx = true, allowTopEmpty = true) && (
        isBoolExpr(cons) || isExactUnboundedAlwaysBody(cons) ||
          (boundedLivenessCycles.isDefined && isWatchdogLivenessProp(cons))
      )
    case other if isWatchdogLivenessProp(other) => boundedLivenessCycles.isDefined
    case _                                      => false

  /** Exact 1-to-1 preflight validator for Assert / Assume properties.
    *
    * Guarantees that EVERY expression accepted here is lowered cleanly without late throws after IR mutation.
    */
  private def validateAssertProperty(
    e:          LtlExpr,
    ctx:        String,
    inClockCtx: Boolean = false,
    isGuarded:  Boolean = false
  ): Unit =
    validateSequenceBoundaries(e, ctx, inClockCtx)
    if boundedPropHorizon(e, ctx, inClockCtx).isDefined then ()
    else
      e match
        case ClockedAtom(inner, _)                                  =>
          validateAssertProperty(inner, ctx, inClockCtx, isGuarded)
        case ClockedUntil(lhs, ConstBit(0), _)                      =>
          // Guarded `always(P)` with temporal `P` cannot share a 1-bit `active` register.
          // Unguarded `always(P)` with bounded `P` uses exact `emitBoundedPerAttempt(..., killOlderOnEvent = true)`;
          // unguarded `always(P)` with unbounded `P` is accepted only for monotone/lockstep shapes (`isExactUnboundedAlwaysBody`).
          if isGuarded && !isBoolExpr(lhs) then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): guarded `always` over temporal property requires per-attempt cancellation and is unsupported: $e"
            )
          if !isGuarded && boundedPropHorizon(lhs, ctx, inClockCtx = true).isEmpty && !isExactUnboundedAlwaysBody(lhs)
          then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): unguarded `always` over unbounded non-monotone property requires per-attempt cancellation and is unsupported: $e"
            )
          validateAssertProperty(lhs, ctx, inClockCtx = true, isGuarded = false)
        case ClockedUntil(lhs, rhs, _)                              =>
          if !isBoolExpr(lhs) || !isBoolExpr(rhs) then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): weak `until` with non-Boolean LHS/RHS is unsupported: $e"
            )
        case LtlImplication(ante, cons)                             =>
          // Unbounded antecedent (or bounded antecedent + unbounded consequent):
          // Require single-endpoint antecedent so a failed attempt can never re-fire on later antecedent endpoints!
          if !isSingleEndpointNfa(ante, inClockCtx, allowTopEmpty = true) then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): implication with unbounded/multi-endpoint antecedent and unbounded/nested consequent cannot cancel later endpoints after failure: $e"
            )
          if boundedSeqInfo(ante, ctx, inClockCtx).isEmpty then validateUnboundedNfaSeq(ante, ctx, inClockCtx)
          validateAssertProperty(cons, ctx, inClockCtx, isGuarded = true)
        case ClockedDelay(bodyP, d, Some(0), _)                     =>
          validateAssertProperty(bodyP, ctx, inClockCtx || d > 0, isGuarded)
        case LtlAnd(_)                                              =>
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): unbounded property conjunction (`and`) requires shared per-attempt cancellation and is unsupported: $e"
          )
        case ClockedRepeat(_, 0, None, _)                           =>
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): degenerate top-level zero-repetition property is unsupported: $e"
          )
        case ClockedEventually(goal, _)                             =>
          boundedLivenessCycles match
            case None    =>
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): unbounded liveness `eventually` is unsupported in exact mode (set boundedLivenessCycles = Some(N) for bounded diagnostic watchdog): $e"
              )
            case Some(n) =>
              boundedSeqInfo(goal, ctx, inClockCtx = true) match
                case Some(info) if !info.canEmpty && info.maxHorizon <= n => ()
                case _                                                    =>
                  throw new IllegalStateException(
                    s"LtlSynthesisPass ($ctx): bounded watchdog `eventually` requires a non-empty bounded goal with horizon <= $n: $e"
                  )
        case ClockedDelay(bodyP, _, None, _)                        =>
          boundedLivenessCycles match
            case None    =>
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): unbounded delay `##[d:$$]` consequent is unsupported in exact mode (set boundedLivenessCycles = Some(N) for bounded diagnostic watchdog): $e"
              )
            case Some(n) =>
              boundedSeqInfo(bodyP, ctx, inClockCtx = true) match
                case Some(info) if !info.canEmpty && info.maxHorizon <= n => ()
                case _                                                    =>
                  throw new IllegalStateException(
                    s"LtlSynthesisPass ($ctx): bounded watchdog `##[d:$$]` requires a non-empty bounded target with horizon <= $n: $e"
                  )
        case ClockedGotoRepeat(inner, base, _, _) if base >= 1      =>
          boundedLivenessCycles match
            case None    =>
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): unbounded goto-repeat consequent is unsupported in exact mode (set boundedLivenessCycles = Some(N) for bounded diagnostic watchdog): $e"
              )
            case Some(n) =>
              if !isBoolExpr(inner) || base > n + 1 then
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): bounded watchdog goto-repeat requires boolean operand and base <= ${n + 1}: $e"
                )
        case ClockedNonConsecRepeat(inner, base, _, _) if base >= 1 =>
          boundedLivenessCycles match
            case None    =>
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): unbounded non-consecutive-repeat consequent is unsupported in exact mode (set boundedLivenessCycles = Some(N) for bounded diagnostic watchdog): $e"
              )
            case Some(n) =>
              if !isBoolExpr(inner) || base > n + 1 then
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): bounded watchdog non-consecutive-repeat requires boolean operand and base <= ${n + 1}: $e"
                )
        case other                                                  =>
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): unsupported unbounded/composite property consequent: $other"
          )

  /** Exact 1-to-1 preflight validator for `Cover`. */
  private def validateCoverProperty(
    rawExpr:    LtlExpr,
    ctx:        String,
    inClockCtx: Boolean = false,
    isGuarded:  Boolean = false
  ): Unit =
    validateSequenceBoundaries(rawExpr, ctx, inClockCtx)
    val e = normalizeTrailingCoverFirstMatch(rawExpr)
    if boundedPropHorizon(e, ctx, inClockCtx).isDefined then ()
    else
      e match
        case ClockedAtom(inner, _)      => validateCoverProperty(inner, ctx, inClockCtx, isGuarded)
        case ClockedEventually(goal, _) =>
          // Guarded `Cover(eventually(goal))` over temporal goal cannot share a 1-bit `active` register.
          // Unguarded `Cover(eventually(goal))` with bounded non-empty `goal` uses exact
          // `emitBoundedPerAttempt(..., isCover = true, killOlderOnEvent = true)`; unbounded goals are rejected.
          if isGuarded then
            if !isBoolExpr(goal) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): guarded `Cover(eventually(...))` over temporal sequence is unsupported: $e"
              )
          else
            boundedSeqInfo(goal, ctx, inClockCtx = true) match
              case Some(info) if !info.canEmpty => ()
              case Some(_)                      =>
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): `Cover(eventually(...))` over empty-matching sequence is unsupported: $e"
                )
              case None                         =>
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): `Cover(eventually(...))` over unbounded sequence requires per-attempt start retirement and is unsupported: $e"
                )
        case LtlImplication(_, _)       =>
          throw new IllegalStateException(
            s"LtlSynthesisPass ($ctx): cover over implication with unbounded antecedent/consequent is unsupported: $e"
          )
        case other                      =>
          if !isSingleEndpointNfa(other, inClockCtx) then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): unbounded multi-endpoint `Cover` cannot guarantee once-per-attempt semantics (IEEE §16.14.3): $other"
            )
          validateUnboundedNfaSeq(other, ctx, inClockCtx)

  /** Ensures the DUT sits strictly below an enclosing `Top` wrapper using a collision-free circuit symbol. */
  private def ensureEnclosingTop(
    circuit: Operation,
    dutName: String
  )(
    using Arena,
    Context
  ): (Operation, String) =
    FirrtlIrUtils.ensureEnclosingTop(
      circuit,
      dutName,
      onWrapped = (topN, innerDut) => FameOm.updateCircuit(circuit)(_.copy(topName = topN, dutName = innerDut))
    )

  /** Emits a 1-bit register asynchronously initialized to `0` on `fame_monitor_init_reset` (independent of user `reset`
    * / `disable iff`), ensuring X-free startup in 4-state RTL/FAME-1 simulation.
    */
  private def emitBitReg0(
    block: Block,
    ns:    ModuleNamespace,
    hint:  String,
    clk:   ClockCtx,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val zero1 = FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
    FirrtlIrUtils.emitRegReset(
      block = block,
      name = ns.newName(hint),
      tpe = 1.getUInt,
      clock = clk.clock,
      reset = clk.initAsyncRst,
      init = zero1,
      edge = clk.edge,
      loc = loc,
      resetType = RegResetType.AsyncReset
    )

  /** Connects `reg` with synchronous `disableIff` clearing (when `disableIff` is present). */
  private def connectBitReg(
    block:   Block,
    reg:     Value,
    nextVal: Value,
    clk:     ClockCtx,
    loc:     Location
  )(
    using Arena,
    Context
  ): Unit =
    val effNext = clk.disableIff match
      case Some(dis) =>
        val zero1 = FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
        FirrtlIrUtils.emitMux(block, dis, zero1, nextVal, loc)
      case None      => nextVal
    FirrtlIrUtils.emitConnect(block, reg, effNext, loc)

  private def emitShiftChain(
    block:     Block,
    ns:        ModuleNamespace,
    hint:      String,
    in:        Value,
    cycles:    Int,
    clk:       ClockCtx,
    loc:       Location,
    invariant: Option[Value] = None
  )(
    using Arena,
    Context
  ): Vector[Value] =
    val taps = mutable.ArrayBuffer(in)
    var cur  = in
    for i <- 1 to cycles do
      val r     = emitBitReg0(block, ns, s"${hint}_d$i", clk, loc)
      connectBitReg(block, r, cur, clk, loc)
      val gated = invariant.map(inv => FirrtlIrUtils.emitAnd(block, r, inv, loc)).getOrElse(r)
      taps += gated
      cur = gated
    taps.toVector

  private def gateOpt(
    block: Block,
    v:     Value,
    guard: Option[Value],
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    guard.map(g => FirrtlIrUtils.emitAnd(block, v, g, loc)).getOrElse(v)

  // ============================================================================
  // Constant-folding BitVal / 3-valued Kleene Tri algebra
  // ============================================================================

  private def bvNot(
    block: Block,
    x:     BitVal,
    loc:   Location
  )(
    using Arena,
    Context
  ): BitVal = x match
    case BitVal.Zero   => BitVal.One
    case BitVal.One    => BitVal.Zero
    case BitVal.Dyn(v) => BitVal.Dyn(FirrtlIrUtils.emitNot(block, v, loc))

  private def bvAnd(
    block: Block,
    a:     BitVal,
    b:     BitVal,
    loc:   Location
  )(
    using Arena,
    Context
  ): BitVal = (a, b) match
    case (BitVal.Zero, _) | (_, BitVal.Zero) => BitVal.Zero
    case (BitVal.One, x)                     => x
    case (x, BitVal.One)                     => x
    case (BitVal.Dyn(x), BitVal.Dyn(y))      =>
      if MlirValue.ptr(x.segment).address == MlirValue.ptr(y.segment).address then a
      else BitVal.Dyn(FirrtlIrUtils.emitAnd(block, x, y, loc))

  private def bvOr(
    block: Block,
    a:     BitVal,
    b:     BitVal,
    loc:   Location
  )(
    using Arena,
    Context
  ): BitVal = (a, b) match
    case (BitVal.One, _) | (_, BitVal.One) => BitVal.One
    case (BitVal.Zero, x)                  => x
    case (x, BitVal.Zero)                  => x
    case (BitVal.Dyn(x), BitVal.Dyn(y))    =>
      if MlirValue.ptr(x.segment).address == MlirValue.ptr(y.segment).address then a
      else BitVal.Dyn(FirrtlIrUtils.emitOr(block, x, y, loc))

  private def bvToValue(
    block: Block,
    x:     BitVal,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value = x match
    case BitVal.Zero   => FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
    case BitVal.One    => FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
    case BitVal.Dyn(v) => v

  private val triTrue:  Tri = Tri(BitVal.One, BitVal.One)
  private val triFalse: Tri = Tri(BitVal.Zero, BitVal.Zero)
  private val triUnk:   Tri = Tri(BitVal.Zero, BitVal.One)

  private def triKnown(b: BitVal): Tri = Tri(b, b)

  private def triNot(
    block: Block,
    x:     Tri,
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    Tri(bvNot(block, x.mayTrue, loc), bvNot(block, x.mustTrue, loc))

  private def triAnd(
    block: Block,
    a:     Tri,
    b:     Tri,
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    Tri(bvAnd(block, a.mustTrue, b.mustTrue, loc), bvAnd(block, a.mayTrue, b.mayTrue, loc))

  private def triOr(
    block: Block,
    a:     Tri,
    b:     Tri,
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    Tri(bvOr(block, a.mustTrue, b.mustTrue, loc), bvOr(block, a.mayTrue, b.mayTrue, loc))

  private def triImplies(
    block: Block,
    a:     Tri,
    b:     Tri,
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    triOr(block, triNot(block, a, loc), b, loc)

  private def triFoldAnd(
    block: Block,
    xs:    Iterable[Tri],
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    xs.foldLeft(triTrue)((acc, x) => triAnd(block, acc, x, loc))

  private def triFoldOr(
    block: Block,
    xs:    Iterable[Tri],
    loc:   Location
  )(
    using Arena,
    Context
  ): Tri =
    xs.foldLeft(triFalse)((acc, x) => triOr(block, acc, x, loc))

  private def isDefinitelyFalse(t: Tri): Boolean = t.mayTrue == BitVal.Zero

  /** Exact per-age bounded 3-valued Kleene sequence & property evaluator.
    *
    * Evaluates `prop` for an attempt that started at cycle `t0` (`offset = 0`), given observations of cycles
    * `t0 .. t0 + obsK` (with future offsets `> obsK` represented as Kleene Unknown `triUnk`).
    */
  private final class BoundedKleeneEvaluator(
    block:      Block,
    ns:         ModuleNamespace,
    leafVals:   Map[Int, Value],
    clk:        ClockCtx,
    loc:        Location,
    maxHorizon: Int,
    shiftCache: mutable.HashMap[Int, Vector[Value]],
    summary:    mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context):
    /** Returns `leafKey` sampled at offset `off` when current attempt age is `obsK`. */
    private def sampleLeaf(leafKey: Int, off: Int, obsK: Int): Tri =
      if off > obsK then triUnk
      else
        val delay = obsK - off
        val taps  = shiftCache.getOrElseUpdate(
          leafKey,
          emitShiftChain(block, ns, s"ltl_sh_k$leafKey", leafVals(leafKey), maxHorizon, clk, loc)
        )
        triKnown(BitVal.Dyn(taps(delay)))

    private def evalBoolTri(e: LtlExpr, off: Int, obsK: Int): Tri = e match
      case LeafRef(k)            => sampleLeaf(k, off, obsK)
      // Future constants at `off > obsK` have NOT reached their clock tick yet (may still be disabled before `off`)!
      case ConstBit(0)           => if off > obsK then triUnk else triFalse
      case ConstBit(1)           => if off > obsK then triUnk else triTrue
      case ClockedAtom(inner, _) => evalBoolTri(inner, off, obsK)
      case LtlNot(inner)         => triNot(block, evalBoolTri(inner, off, obsK), loc)
      case LtlAnd(args)          => triFoldAnd(block, args.map(evalBoolTri(_, off, obsK)), loc)
      case LtlIntersect(args)    => triFoldAnd(block, args.map(evalBoolTri(_, off, obsK)), loc)
      case LtlOr(args)           => triFoldOr(block, args.map(evalBoolTri(_, off, obsK)), loc)
      case other                 =>
        throw new IllegalStateException(s"LtlSynthesisPass: expected 0-cycle boolean expression, got $other")

    /** Ensures an endpoint at `eOff` cannot resolve as definitely true before its tick `obsK >= eOff` is reached. */
    private def gateReached(eOff: Int, v: Tri, obsK: Int): Tri =
      if eOff <= obsK then v else triAnd(block, v, triUnk, loc)

    private def mergeSeqOr(parts: Seq[SeqTri]): SeqTri =
      val emptyRes = triFoldOr(block, parts.map(_.empty), loc)
      val grouped  = mutable.LinkedHashMap.empty[Int, mutable.ArrayBuffer[Tri]]
      for p <- parts; (k, v) <- p.ends if !isDefinitelyFalse(v) do
        grouped.getOrElseUpdate(k, mutable.ArrayBuffer.empty) += v
      val endsMap  = grouped.map { case (k, vs) => k -> triFoldOr(block, vs, loc) }.toMap
      SeqTri(emptyRes, endsMap)

    /** Pure structural nullability (whether `e` matches the empty word $\varepsilon$ independently of
      * `sOff`/`maxHorizon`).
      */
    private def evalSeqEmpty(e: LtlExpr, inClockCtx: Boolean): Tri =
      if boundedSeqInfo(e, "evalSeqEmpty", inClockCtx).exists(_.canEmpty) then triTrue else triFalse

    /** Exact IEEE 1800 §16.9.2.1 concatenation `lhs ##[dMin : dMax] rhs` with separate $\varepsilon$ empty handling. */
    private def concatWithDelay(
      lhs:        SeqTri,
      rhs:        LtlExpr,
      dMin:       Int,
      dMax:       Int,
      sOff:       Int,
      obsK:       Int,
      inClockCtx: Boolean
    ): SeqTri =
      val parts  = mutable.ArrayBuffer.empty[SeqTri]
      val rEmpty = evalSeqEmpty(rhs, inClockCtx)
      for k <- dMin to dMax do
        val emBuf  = mutable.ArrayBuffer.empty[Tri]
        val endMap = mutable.LinkedHashMap.empty[Int, mutable.ArrayBuffer[Tri]]
        def addEnd(eOff: Int, v: Tri): Unit =
          if !isDefinitelyFalse(v) then endMap.getOrElseUpdate(eOff, mutable.ArrayBuffer.empty) += v

        // 1. From non-empty endpoints of `lhs`
        for (midOff, v1) <- lhs.ends if !isDefinitelyFalse(v1) do
          if midOff + k <= maxHorizon then
            val r = evalSeq(rhs, midOff + k, obsK, inClockCtx)
            for (eOff, v2) <- r.ends do addEnd(eOff, triAnd(block, v1, v2, loc))
          // Evaluate empty suffix independently of `midOff + k <= maxHorizon` (e.g. `a ##2 b[*0]` ends at `midOff + 1`!)
          if k >= 1 && midOff + k - 1 <= maxHorizon && !isDefinitelyFalse(rEmpty) then
            // IEEE §16.9.2.1: `nonEmpty ##1 empty ≡ nonEmpty`; `nonEmpty ##k empty` ends at `midOff + k - 1`
            val eOff = midOff + k - 1
            addEnd(eOff, gateReached(eOff, triAnd(block, v1, rEmpty, loc), obsK))

        // 2. From empty match `lhs.empty`
        // IEEE 1800-2017 §16.9.2.1: `k == 0` (`##0` fusion) NEVER matches when either side is empty (`empty ##0 empty = ∅`)!
        if !isDefinitelyFalse(lhs.empty) && k >= 1 then
          // IEEE §16.9.2.1: `empty ##k rhs ≡ ##(k-1) rhs` starting at `sOff`!
          if sOff + k - 1 <= maxHorizon then
            val r = evalSeq(rhs, sOff + k - 1, obsK, inClockCtx)
            for (eOff, v2) <- r.ends do addEnd(eOff, triAnd(block, lhs.empty, v2, loc))
          if !isDefinitelyFalse(rEmpty) then
            if k == 1 then emBuf += triAnd(block, lhs.empty, rEmpty, loc)
            else if sOff + k - 2 <= maxHorizon then
              val eOff = sOff + k - 2
              addEnd(eOff, gateReached(eOff, triAnd(block, lhs.empty, rEmpty, loc), obsK))

        parts += SeqTri(
          empty = triFoldOr(block, emBuf, loc),
          ends = endMap.map { case (eOff, vs) => eOff -> triFoldOr(block, vs, loc) }.toMap
        )
      mergeSeqOr(parts.toSeq)

    def evalSeq(e: LtlExpr, sOff: Int, obsK: Int, inClockCtx: Boolean = false): SeqTri =
      if sOff > maxHorizon then SeqTri(evalSeqEmpty(e, inClockCtx), Map.empty)
      else
        e match
          case LeafRef(k)                             => SeqTri(triFalse, Map(sOff -> sampleLeaf(k, sOff, obsK)))
          case ConstBit(0)                            =>
            // A future `1'b0` at `sOff > obsK` is Unknown until tick `sOff` is reached (e.g. `disable iff (!en) a |=> 0`)!
            if sOff > obsK then SeqTri(triFalse, Map(sOff -> triUnk)) else SeqTri(triFalse, Map.empty)
          case ConstBit(1)                            =>
            // A future `1'b1` at `sOff > obsK` is Unknown until tick `sOff` is reached (e.g. `cover (disable iff (!en) a ##1 1)`)!
            SeqTri(triFalse, Map(sOff -> (if sOff > obsK then triUnk else triTrue)))
          case ClockedAtom(inner, _)                  =>
            summary += "atom"
            evalSeq(inner, sOff, obsK, inClockCtx)
          case LtlNot(inner)                          =>
            summary += "not"
            SeqTri(triFalse, Map(sOff -> triNot(block, evalBoolTri(inner, sOff, obsK), loc)))
          case ClockedDelay(inner, d, Some(l), _)     =>
            summary += s"delay($d,$l)"
            val childCtx = inClockCtx || d > 0 || l > 0
            val inEmpty  = evalSeqEmpty(inner, childCtx)
            val parts    = for k <- d to (d + l) yield
              val nonEmptyPart =
                if sOff + k <= maxHorizon then
                  val r = evalSeq(inner, sOff + k, obsK, childCtx)
                  if k == 0 then r else SeqTri(triFalse, r.ends)
                else SeqTri(triFalse, Map.empty)
              val emptyEndPart =
                if k >= 1 && sOff + k - 1 <= maxHorizon && !isDefinitelyFalse(inEmpty) then
                  val eOff = sOff + k - 1
                  SeqTri(triFalse, Map(eOff -> gateReached(eOff, inEmpty, obsK)))
                else SeqTri(triFalse, Map.empty)
              mergeSeqOr(Seq(nonEmptyPart, emptyEndPart))
            mergeSeqOr(parts)
          case LtlConcat(args)                        =>
            summary += "concat"
            // Match CIRCT ExportVerilog.cpp: when inside an enclosing same-clock context OR all operands of
            // `ltl.concat` share a common explicit clock event (hoisted by ExportVerilog), emit `lhs ##[d:d+l] rhs`.
            val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
            if args.isEmpty then SeqTri(triTrue, Map.empty)
            else
              args.tail.foldLeft(evalSeq(args.head, sOff, obsK, effCtx)) { (cur, elem) =>
                if effCtx then
                  elem match
                    case ClockedDelay(rhs, d, Some(l), _) =>
                      concatWithDelay(cur, rhs, d, d + l, sOff, obsK, inClockCtx = true)
                    case other                            =>
                      concatWithDelay(cur, other, 0, 0, sOff, obsK, inClockCtx = true)
                else concatWithDelay(cur, elem, 0, 0, sOff, obsK, inClockCtx = false)
              }
          case ClockedRepeat(inner, base, Some(m), _) =>
            summary += s"repeat($base,$m)"
            val maxReps = base + m
            val acc     = mutable.ArrayBuffer.empty[SeqTri]
            var cur     = SeqTri(triTrue, Map.empty)
            if base == 0 then acc += cur
            for rep <- 1 to maxReps do
              cur =
                if rep == 1 then evalSeq(inner, sOff, obsK, inClockCtx = true)
                else concatWithDelay(cur, inner, 1, 1, sOff, obsK, inClockCtx = true)
              if rep >= base then acc += cur
            mergeSeqOr(acc.toSeq)
          case LtlOr(args)                            =>
            summary += "or"
            mergeSeqOr(args.map(evalSeq(_, sOff, obsK, inClockCtx)))
          case LtlAnd(args)                           =>
            summary += "and"
            if args.isEmpty then SeqTri(triTrue, Map.empty)
            else
              args.tail.foldLeft(evalSeq(args.head, sOff, obsK, inClockCtx)) { (s1, a) =>
                val s2      = evalSeq(a, sOff, obsK, inClockCtx)
                val em      = triAnd(block, s1.empty, s2.empty, loc)
                val grouped = mutable.LinkedHashMap.empty[Int, mutable.ArrayBuffer[Tri]]
                def addE(k: Int, v: Tri): Unit =
                  if !isDefinitelyFalse(v) then grouped.getOrElseUpdate(k, mutable.ArrayBuffer.empty) += v
                for (e1, v1) <- s1.ends; (e2, v2) <- s2.ends do addE(math.max(e1, e2), triAnd(block, v1, v2, loc))
                if !isDefinitelyFalse(s2.empty) then
                  for (e1, v1) <- s1.ends do addE(e1, triAnd(block, v1, s2.empty, loc))
                if !isDefinitelyFalse(s1.empty) then
                  for (e2, v2) <- s2.ends do addE(e2, triAnd(block, s1.empty, v2, loc))
                SeqTri(em, grouped.map { case (k, vs) => k -> triFoldOr(block, vs, loc) }.toMap)
              }
          case LtlIntersect(args)                     =>
            val (preds, seqArgs) = splitThroughout(args)
            if preds.nonEmpty then summary += "throughout"
            if seqArgs.size >= 2 then summary += "intersect"
            val baseSeq          = seqArgs.tail.foldLeft(evalSeq(seqArgs.head, sOff, obsK, inClockCtx)) { (s1, a) =>
              val s2    = evalSeq(a, sOff, obsK, inClockCtx)
              val em    = triAnd(block, s1.empty, s2.empty, loc)
              val endsM = (for eOff <- (s1.ends.keySet intersect s2.ends.keySet).toVector.sorted
              yield eOff -> triAnd(block, s1.ends(eOff), s2.ends(eOff), loc))
                .filterNot(kv => isDefinitelyFalse(kv._2))
                .toMap
              SeqTri(em, endsM)
            }
            if preds.isEmpty then baseSeq
            else
              val gatedEnds = baseSeq.ends.map { case (eOff, v) =>
                val invs = for (pExpr, _) <- preds; j <- sOff to eOff yield evalBoolTri(pExpr, j, obsK)
                eOff -> triFoldAnd(block, v +: invs, loc)
              }.filterNot(kv => isDefinitelyFalse(kv._2))
              SeqTri(baseSeq.empty, gatedEnds)
          case other                                  =>
            throw new IllegalStateException(
              s"LtlSynthesisPass: unexpected unbounded expression inside bounded Kleene sequence evaluation: $other"
            )

    /** Returns `(truth, nonVacuousEvaluation)` for bounded property `p` starting at `sOff` given observations up to
      * `obsK`, tracking nonvacuity independently of truth per IEEE 1800-2017 §16.14.8(a,d,e,f,h).
      */
    def evalProp(p: LtlExpr, sOff: Int, obsK: Int, inClockCtx: Boolean = false): (Tri, Tri) = p match
      case ClockedAtom(inner, _)                                                                   => evalProp(inner, sOff, obsK, inClockCtx)
      case LtlNot(inner)                                                                           =>
        // IEEE 1800-2017 §16.14.8(d): `not P` is nonvacuous iff `P` is nonvacuous!
        summary += "prop_not"
        val (t, nv) = evalProp(inner, sOff, obsK, inClockCtx)
        (triNot(block, t, loc), nv)
      case LtlImplication(ante, cons)                                                              =>
        // IEEE 1800-2017 §16.14.8(h): `ante |-> cons` is nonvacuous iff some match of `ante` evaluates `cons` nonvacuously!
        summary += "implication"
        val antRes    = evalSeq(ante, sOff, obsK, inClockCtx)
        val truthBuf  = mutable.ArrayBuffer.empty[Tri]
        val nonVacBuf = mutable.ArrayBuffer.empty[Tri]
        for (eOff, antV) <- antRes.ends.toVector.sortBy(_._1) if !isDefinitelyFalse(antV) do
          val (cTruth, cNonVac) = evalProp(cons, eOff, obsK, inClockCtx)
          truthBuf += triImplies(block, antV, cTruth, loc)
          nonVacBuf += triAnd(block, antV, cNonVac, loc)
        val allTruth  = triFoldAnd(block, truthBuf, loc)
        val anyNonVac = triFoldOr(block, nonVacBuf, loc)
        (allTruth, anyNonVac)
      case LtlImplies(p1, p2)                                                                      =>
        // IEEE 1800-2017 §16.14.8(z): `P1 implies P2` is nonvacuous iff `P1` holds, `P1` is nonvacuous, AND `P2` is nonvacuous!
        summary += "prop_implies"
        val (t1, nv1) = evalProp(p1, sOff, obsK, inClockCtx)
        val (t2, nv2) = evalProp(p2, sOff, obsK, inClockCtx)
        val truth     = triOr(block, triNot(block, t1, loc), t2, loc)
        val nonVac    = triAnd(block, t1, triAnd(block, nv1, nv2, loc), loc)
        (truth, nonVac)
      case LtlIff(p1, p2)                                                                          =>
        // IEEE 1800-2017 §16.14.8(aa): `P1 iff P2` is nonvacuous iff EITHER `P1` OR `P2` is nonvacuous!
        summary += "prop_iff"
        val (t1, nv1) = evalProp(p1, sOff, obsK, inClockCtx)
        val (t2, nv2) = evalProp(p2, sOff, obsK, inClockCtx)
        val bothT     = triAnd(block, t1, t2, loc)
        val bothF     = triAnd(block, triNot(block, t1, loc), triNot(block, t2, loc), loc)
        val truth     = triOr(block, bothT, bothF, loc)
        val nonVac    = triOr(block, nv1, nv2, loc)
        (truth, nonVac)
      case ClockedDelay(bodyP, d, Some(0), _) if boundedSeqInfo(p, "evalProp", inClockCtx).isEmpty =>
        summary += s"prop_delay($d)"
        evalProp(bodyP, sOff + d, obsK, inClockCtx || d > 0)
      case LtlAnd(args) if boundedSeqInfo(p, "evalProp", inClockCtx).isEmpty                       =>
        if seqMatchProfile(p, "evalProp", inClockCtx).isDefined then
          // Sequence `and` in property position with >= 1 unbounded operand (e.g. `a[*1:$] and b[*0:1]`):
          // Under IEEE 1800-2017 §16.9.5 & §16.14.8(a), an empty-capable sequence operand satisfies its branch via `ε`
          // while sequence evaluation is always nonvacuous (`triTrue`). Bounded sequence `and` still uses `evalSeq`,
          // preserving all endpoints when embedded inside longer sequences.
          summary += "and"
          val truths = args.map { a =>
            if seqMatchProfile(a, "evalProp", inClockCtx).exists(_._1) then triTrue
            else evalProp(a, sOff, obsK, inClockCtx)._1
          }
          (triFoldAnd(block, truths, loc), triTrue)
        else
          // IEEE 1800-2017 §16.14.8(f): `P1 and P2` is nonvacuous iff either operand is nonvacuous!
          summary += "prop_and"
          val rs     = args.map(evalProp(_, sOff, obsK, inClockCtx))
          val truth  = triFoldAnd(block, rs.map(_._1), loc)
          val nonVac = triFoldOr(block, rs.map(_._2), loc)
          (truth, nonVac)
      case LtlOr(args) if boundedSeqInfo(p, "evalProp", inClockCtx).isEmpty                        =>
        // IEEE 1800-2017 §16.14.8(e): `P1 or P2` is nonvacuous iff either operand is nonvacuous!
        summary += "prop_or"
        val rs     = args.map(evalProp(_, sOff, obsK, inClockCtx))
        val truth  = triFoldOr(block, rs.map(_._1), loc)
        val nonVac = triFoldOr(block, rs.map(_._2), loc)
        (truth, nonVac)
      case ClockedRepeat(inner, base, None, edge) if base >= 1                                     =>
        evalProp(ClockedRepeat(inner, base, Some(0), edge), sOff, obsK, inClockCtx = true)
      case seqExpr                                                                                 =>
        // IEEE 1800-2017 §16.14.8(a): sequence evaluation is always nonvacuous!
        val seqRes = evalSeq(seqExpr, sOff, obsK, inClockCtx)
        val ok     = triFoldOr(block, seqRes.ends.values, loc)
        (ok, triTrue)
  end BoundedKleeneEvaluator

  /** Emits an exact per-attempt bounded monitor with early fail / early hit and per-age `alive(k)` retirement. */
  private def emitBoundedPerAttempt(
    block:            Block,
    ns:               ModuleNamespace,
    prop:             LtlExpr,
    horizon:          Int,
    startTrigger:     Value,
    leafVals:         Map[Int, Value],
    clk:              ClockCtx,
    isCover:          Boolean,
    loc:              Location,
    summary:          mutable.ArrayBuffer[String],
    inClockCtx:       Boolean = false,
    killOlderOnEvent: Boolean = false,
    forceNonVacuous:  Boolean = false
  )(
    using Arena,
    Context
  ): Value =
    val notDisOpt  = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
    val shiftCache = mutable.HashMap.empty[Int, Vector[Value]]
    val eval       = new BoundedKleeneEvaluator(block, ns, leafVals, clk, loc, horizon, shiftCache, summary)

    val emitTerms = mutable.ArrayBuffer.empty[Value]
    var curAlive  = gateOpt(block, startTrigger, notDisOpt, loc)
    var youngerEvent: BitVal = BitVal.Zero

    for k <- 0 to horizon do
      val (truthK, nonVacK)  = eval.evalProp(prop, sOff = 0, obsK = k, inClockCtx = inClockCtx)
      val (failAtK, passAtK) =
        if isCover then
          val nvSucc = if forceNonVacuous then truthK else triAnd(block, truthK, nonVacK, loc)
          (bvNot(block, nvSucc.mayTrue, loc), nvSucc.mustTrue)
        else (bvNot(block, truthK.mayTrue, loc), truthK.mustTrue)
      val decideAtK          = bvOr(block, failAtK, passAtK, loc)
      val targetBit          = if isCover then passAtK else failAtK

      val emitK =
        if targetBit != BitVal.Zero then bvAnd(block, BitVal.Dyn(curAlive), targetBit, loc)
        else BitVal.Zero
      if emitK != BitVal.Zero then emitTerms += bvToValue(block, emitK, loc)

      if k < horizon then
        val stayBit   =
          if killOlderOnEvent then bvAnd(block, bvNot(block, decideAtK, loc), bvNot(block, youngerEvent, loc), loc)
          else bvNot(block, decideAtK, loc)
        val keepAlive = bvToValue(block, bvAnd(block, BitVal.Dyn(curAlive), stayBit, loc), loc)
        val rNext     = emitBitReg0(block, ns, s"ltl_alive_$k", clk, loc)
        connectBitReg(block, rNext, keepAlive, clk, loc)
        curAlive = gateOpt(block, rNext, notDisOpt, loc)

      if killOlderOnEvent then youngerEvent = bvOr(block, youngerEvent, emitK, loc)

    FirrtlIrUtils.emitOrAll(block, emitTerms.toSeq, loc)

  /** Exact NFA synthesizer for unbounded sequence antecedents and `Cover` (validated in preflight). */
  private def synthUnboundedNfa(
    block:      Block,
    ns:         ModuleNamespace,
    expr:       LtlExpr,
    start:      Value,
    invariant:  Option[Value],
    leafVals:   Map[Int, Value],
    clk:        ClockCtx,
    loc:        Location,
    memo:       mutable.HashMap[MemoKey, Value],
    summary:    mutable.ArrayBuffer[String],
    inClockCtx: Boolean = false
  )(
    using Arena,
    Context
  ): Value =
    val key: MemoKey = (
      expr,
      MlirValue.ptr(start.segment).address,
      invariant.map(v => MlirValue.ptr(v.segment).address),
      clk.edge,
      inClockCtx
    )
    memo.getOrElseUpdate(
      key,
      // If this sub-expression is bounded (e.g. `a and (b ##1 e)` or `a[*1:3] intersect b[*2]` inside a larger
      // unbounded NFA!), evaluate it with exact start-to-end bounded Kleene correlation!
      boundedSeqInfo(expr, "synthUnboundedNfa", inClockCtx) match
        case Some(info) if !isBoolExpr(expr) =>
          val h          = info.maxHorizon
          val startTaps  = emitShiftChain(block, ns, "ltl_nfa_bst", start, h, clk, loc)
          val invTapsOpt = invariant.map(inv => emitShiftChain(block, ns, "ltl_nfa_binv", inv, h, clk, loc))
          val shiftCache = mutable.HashMap.empty[Int, Vector[Value]]
          val eval       = new BoundedKleeneEvaluator(block, ns, leafVals, clk, loc, h, shiftCache, summary)
          // Match ending at current cycle with duration `d in 0 .. h` started `d` cycles ago:
          // evaluate `evalSeq(expr, sOff = 0, obsK = d, inClockCtx)` at `ends.get(d)`!
          val endTerms   = for d <- 0 to h yield
            val r = eval.evalSeq(expr, sOff = 0, obsK = d, inClockCtx = inClockCtx)
            r.ends.get(d) match
              case Some(tri) if tri.mustTrue != BitVal.Zero =>
                val mVal   = bvToValue(block, tri.mustTrue, loc)
                val invAll = invTapsOpt.map(ts => FirrtlIrUtils.emitAndAll(block, ts.take(d + 1), loc))
                gateOpt(block, FirrtlIrUtils.emitAnd(block, startTaps(d), mVal, loc), invAll, loc)
              case _                                        =>
                FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
          FirrtlIrUtils.emitOrAll(block, endTerms, loc)
        case _                               =>
          expr match
            case LeafRef(k)                                          =>
              gateOpt(block, FirrtlIrUtils.emitAnd(block, start, leafVals(k), loc), invariant, loc)
            case ConstBit(0)                                         =>
              FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
            case ConstBit(1)                                         =>
              gateOpt(block, start, invariant, loc)
            case ClockedAtom(inner, _)                               =>
              summary += "atom"
              synthUnboundedNfa(block, ns, inner, start, invariant, leafVals, clk, loc, memo, summary, inClockCtx)
            case LtlNot(inner)                                       =>
              summary += "not"
              val one1 = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
              val raw  = synthUnboundedNfa(block, ns, inner, one1, None, leafVals, clk, loc, memo, summary, inClockCtx)
              gateOpt(
                block,
                FirrtlIrUtils.emitAnd(block, start, FirrtlIrUtils.emitNot(block, raw, loc), loc),
                invariant,
                loc
              )
            case LtlAnd(args) if args.forall(isBoolExpr)             =>
              summary += "and"
              val one1 = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
              val bs   =
                args.map(synthUnboundedNfa(block, ns, _, one1, None, leafVals, clk, loc, memo, summary, inClockCtx))
              gateOpt(block, FirrtlIrUtils.emitAndAll(block, start +: bs, loc), invariant, loc)
            case LtlIntersect(args) if args.forall(isBoolExpr)       =>
              // IEEE 1800-2017 §16.9.6: for 0-cycle boolean operands, `a intersect b` is `a && b`!
              summary += "intersect"
              val one1 = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
              val bs   =
                args.map(synthUnboundedNfa(block, ns, _, one1, None, leafVals, clk, loc, memo, summary, inClockCtx))
              gateOpt(block, FirrtlIrUtils.emitAndAll(block, start +: bs, loc), invariant, loc)
            case LtlOr(args)                                         =>
              summary += "or"
              val ts =
                args.map(
                  synthUnboundedNfa(block, ns, _, start, invariant, leafVals, clk, loc, memo, summary, inClockCtx)
                )
              FirrtlIrUtils.emitOrAll(block, ts, loc)
            case LtlIntersect(args)                                  =>
              val (preds, seqArgs) = splitThroughout(args)
              if preds.nonEmpty then summary += "throughout"
              val one1             = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
              val predVals         = preds.map { case (pExpr, _) =>
                synthUnboundedNfa(block, ns, pExpr, one1, None, leafVals, clk, loc, memo, summary, inClockCtx)
              }
              val combinedInv      =
                val allInvs = invariant.toSeq ++ predVals
                if allInvs.isEmpty then None else Some(FirrtlIrUtils.emitAndAll(block, allInvs, loc))
              if seqArgs.size > 1 && seqArgs.forall(isBoolExpr) then
                summary += "intersect"
                val bs =
                  seqArgs.map(
                    synthUnboundedNfa(block, ns, _, one1, None, leafVals, clk, loc, memo, summary, inClockCtx)
                  )
                gateOpt(block, FirrtlIrUtils.emitAndAll(block, start +: bs, loc), combinedInv, loc)
              else
                synthUnboundedNfa(
                  block,
                  ns,
                  seqArgs.head,
                  start,
                  combinedInv,
                  leafVals,
                  clk,
                  loc,
                  memo,
                  summary,
                  inClockCtx
                )
            case ClockedDelay(inner, delay, length, _)               =>
              summary += s"delay($delay,${length.getOrElse("$")})"
              val gatedStart   = gateOpt(block, start, invariant, loc)
              val delayedStart = length match
                case Some(0) =>
                  emitShiftChain(block, ns, "ltl_del", gatedStart, delay, clk, loc, invariant).last
                case Some(l) =>
                  val taps = emitShiftChain(block, ns, "ltl_delw", gatedStart, delay + l, clk, loc, invariant)
                  FirrtlIrUtils.emitOrAll(block, taps.slice(delay, delay + l + 1), loc)
                case None    =>
                  val del  = emitShiftChain(block, ns, "ltl_delu", gatedStart, delay, clk, loc, invariant).last
                  val seen = emitBitReg0(block, ns, "ltl_del_seen", clk, loc)
                  val cur  = FirrtlIrUtils.emitOr(block, gateOpt(block, seen, invariant, loc), del, loc)
                  connectBitReg(block, seen, cur, clk, loc)
                  cur
              val childCtx     = inClockCtx || delay > 0 || !length.contains(0)
              synthUnboundedNfa(block, ns, inner, delayedStart, invariant, leafVals, clk, loc, memo, summary, childCtx)
            case LtlConcat(args)                                     =>
              summary += "concat"
              val effCtx = inClockCtx || commonSeqClockEdge(LtlConcat(args)).isDefined
              if args.isEmpty then gateOpt(block, start, invariant, loc)
              else
                args.foldLeft(start) { (curStart, elem) =>
                  synthUnboundedNfa(block, ns, elem, curStart, invariant, leafVals, clk, loc, memo, summary, effCtx)
                }
            case ClockedRepeat(inner, base, Some(m), _) if base >= 1 =>
              // Finite outer repeat of an unbounded inner NFA sequence (e.g. `(a ##[1:$] b)[*2]` or `[*1:2]`)!
              summary += s"repeat($base,$m)"
              val maxReps    = base + m
              val gatedStart = gateOpt(block, start, invariant, loc)
              val hits       = mutable.ArrayBuffer.empty[Value]
              var prevOpt: Option[Value] = None
              for rep <- 1 to maxReps do
                val stIn = prevOpt match
                  case None    => gatedStart
                  case Some(p) =>
                    val r = emitBitReg0(block, ns, s"ltl_rep_f$rep", clk, loc)
                    connectBitReg(block, r, p, clk, loc)
                    gateOpt(block, r, invariant, loc)
                val mRep =
                  synthUnboundedNfa(
                    block,
                    ns,
                    inner,
                    stIn,
                    invariant,
                    leafVals,
                    clk,
                    loc,
                    memo,
                    summary,
                    inClockCtx = true
                  )
                if rep >= base then hits += mRep
                prevOpt = Some(mRep)
              FirrtlIrUtils.emitOrAll(block, hits.toSeq, loc)
            case ClockedRepeat(inner, base, None, _) if base >= 1    =>
              summary += s"repeat($base,$$)"
              val gatedStart = gateOpt(block, start, invariant, loc)
              var prevOpt: Option[Value] = None
              for rep <- 1 until base do
                val stIn = prevOpt match
                  case None    => gatedStart
                  case Some(p) =>
                    val r = emitBitReg0(block, ns, s"ltl_rep_u$rep", clk, loc)
                    connectBitReg(block, r, p, clk, loc)
                    gateOpt(block, r, invariant, loc)
                prevOpt = Some(
                  synthUnboundedNfa(
                    block,
                    ns,
                    inner,
                    stIn,
                    invariant,
                    leafVals,
                    clk,
                    loc,
                    memo,
                    summary,
                    inClockCtx = true
                  )
                )
              val loopReg = emitBitReg0(block, ns, s"ltl_rep_u${base}_loop", clk, loc)
              val enterBit = prevOpt match
                case None    => gatedStart
                case Some(p) =>
                  val r = emitBitReg0(block, ns, s"ltl_rep_u${base}_in", clk, loc)
                  connectBitReg(block, r, p, clk, loc)
                  gateOpt(block, r, invariant, loc)
              val stageIn  = FirrtlIrUtils.emitOr(block, enterBit, gateOpt(block, loopReg, invariant, loc), loc)
              val mBase    =
                synthUnboundedNfa(
                  block,
                  ns,
                  inner,
                  stageIn,
                  invariant,
                  leafVals,
                  clk,
                  loc,
                  memo,
                  summary,
                  inClockCtx = true
                )
              connectBitReg(block, loopReg, mBase, clk, loc)
              mBase
            case ClockedGotoRepeat(inner, base, more, _)             =>
              synthOccurrenceNfa(
                block,
                ns,
                inner,
                base,
                more,
                isGoto = true,
                start,
                invariant,
                leafVals,
                clk,
                loc,
                memo,
                summary
              )
            case ClockedNonConsecRepeat(inner, base, more, _)        =>
              synthOccurrenceNfa(
                block,
                ns,
                inner,
                base,
                more,
                isGoto = false,
                start,
                invariant,
                leafVals,
                clk,
                loc,
                memo,
                summary
              )
            case other                                               =>
              throw new IllegalStateException(
                s"LtlSynthesisPass: unexpected expression in unbounded NFA context: $other"
              )
    )

  /** Exact per-stage NFA for `a[->base:base+more]` and `a[=base:base+more]` (`base >= 1`). */
  private def synthOccurrenceNfa(
    block:     Block,
    ns:        ModuleNamespace,
    inner:     LtlExpr,
    base:      Int,
    more:      Option[Int],
    isGoto:    Boolean,
    start:     Value,
    invariant: Option[Value],
    leafVals:  Map[Int, Value],
    clk:       ClockCtx,
    loc:       Location,
    memo:      mutable.HashMap[MemoKey, Value],
    summary:   mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    summary += s"${if isGoto then "goto" else "nonconsec"}($base,${more.getOrElse("$")})"
    val one1       = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
    val gatedStart = gateOpt(block, start, invariant, loc)
    val x          = synthUnboundedNfa(block, ns, inner, one1, None, leafVals, clk, loc, memo, summary)
    val notX       = FirrtlIrUtils.emitNot(block, x, loc)
    val maxReps    = base + more.getOrElse(0)
    val hits       = mutable.ArrayBuffer.empty[Value]
    var prevHit: Option[Value] = None
    for stage <- 1 to maxReps do
      val wReg     = emitBitReg0(block, ns, s"ltl_occ_w$stage", clk, loc)
      val enterSrc = prevHit match
        case None    => gatedStart
        case Some(p) =>
          val pReg = emitBitReg0(block, ns, s"ltl_occ_p$stage", clk, loc)
          connectBitReg(block, pReg, p, clk, loc)
          gateOpt(block, pReg, invariant, loc)
      val loopTerm =
        if more.isEmpty && stage == maxReps then Some(emitBitReg0(block, ns, s"ltl_occ_loop$stage", clk, loc))
        else None
      val wInputs  = Seq(enterSrc, gateOpt(block, wReg, invariant, loc)) ++
        loopTerm.map(r => gateOpt(block, r, invariant, loc))
      val wCur     = FirrtlIrUtils.emitOrAll(block, wInputs, loc)
      val hit      = FirrtlIrUtils.emitAnd(block, wCur, x, loc)
      val nextW    = FirrtlIrUtils.emitAnd(block, wCur, notX, loc)
      connectBitReg(block, wReg, nextW, clk, loc)
      loopTerm.foreach(r => connectBitReg(block, r, hit, clk, loc))
      hits += hit
      prevHit = Some(hit)

    val loIdx = base - 1
    if isGoto then FirrtlIrUtils.emitOrAll(block, hits.slice(loIdx, hits.size).toSeq, loc)
    else
      val holds = for i <- loIdx until hits.size yield
        val hReg = emitBitReg0(block, ns, s"ltl_nc_h${i + 1}", clk, loc)
        val hold = FirrtlIrUtils.emitOr(
          block,
          hits(i),
          FirrtlIrUtils.emitAnd(block, gateOpt(block, hReg, invariant, loc), notX, loc),
          loc
        )
        connectBitReg(block, hReg, hold, clk, loc)
        hold
      FirrtlIrUtils.emitOrAll(block, holds, loc)

  /** Opt-in per-age `N`-stage diagnostic watchdog (fixes `#4902578124`: never loses overlapping attempts and never lets
    * pre-trigger matches cancel a newer obligation!).
    */
  private def emitPerAgeBoundedGoalWatchdog(
    block:    Block,
    ns:       ModuleNamespace,
    trigger:  Value,
    goal:     LtlExpr,
    boundN:   Int,
    leafVals: Map[Int, Value],
    clk:      ClockCtx,
    loc:      Location,
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    summary += s"bounded_liveness(<=$boundN)"
    val notDisOpt  = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
    val shiftCache = mutable.HashMap.empty[Int, Vector[Value]]
    val eval       = new BoundedKleeneEvaluator(block, ns, leafVals, clk, loc, boundN, shiftCache, summary)

    // At attempt age `k`, `goal` can discharge this attempt ONLY if a complete match of `goal` started at some
    // `sOff in 0 .. k` (i.e. at or after this attempt's trigger!) and ended at `k`!
    def goalDischargesAtAge(k: Int): BitVal =
      val hits =
        for sOff <- 0 to k
        yield eval.evalSeq(goal, sOff, obsK = k, inClockCtx = true).ends.get(k).map(_.mustTrue).getOrElse(BitVal.Zero)
      hits.foldLeft[BitVal](BitVal.Zero)((a, b) => bvOr(block, a, b, loc))

    var curPend = bvToValue(
      block,
      bvAnd(block, BitVal.Dyn(gateOpt(block, trigger, notDisOpt, loc)), bvNot(block, goalDischargesAtAge(0), loc), loc),
      loc
    )
    for k <- 1 to boundN do
      val r    = emitBitReg0(block, ns, s"ltl_wd_age_$k", clk, loc)
      connectBitReg(block, r, curPend, clk, loc)
      val live = gateOpt(block, r, notDisOpt, loc)
      curPend = bvToValue(block, bvAnd(block, BitVal.Dyn(live), bvNot(block, goalDischargesAtAge(k), loc), loc), loc)
    curPend

  /** Opt-in per-age `N`-stage watchdog for `a[->base]` / `a[=base]` consequents (zero cross-attempt interference!). */
  private def emitPerAgeOccurrenceWatchdog(
    block:    Block,
    ns:       ModuleNamespace,
    trigger:  Value,
    boolExpr: LtlExpr,
    base:     Int,
    boundN:   Int,
    leafVals: Map[Int, Value],
    clk:      ClockCtx,
    loc:      Location,
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    summary += s"bounded_occ_liveness(base=$base,<=$boundN)"
    val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
    val one1      = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
    val memo      = mutable.HashMap.empty[MemoKey, Value]
    val xVal      = synthUnboundedNfa(block, ns, boolExpr, one1, None, leafVals, clk, loc, memo, summary)
    val xTaps     = emitShiftChain(block, ns, "ltl_wd_occ_x", xVal, boundN, clk, loc)

    // At attempt age `k`, has `x` occurred at least `base` times within offsets `0 .. k` (`xTaps(0 .. k)`)?
    // DP over `j = 0 .. k`: `atLeast(c)` = `x` occurred >= `c` times in the first `j+1` taps!
    def metBaseWithinAge(k: Int): BitVal =
      if k + 1 < base then BitVal.Zero
      else
        val dp = Array.fill[BitVal](base + 1)(BitVal.Zero)
        dp(0) = BitVal.One
        for j <- 0 to k do
          val xj = BitVal.Dyn(xTaps(j))
          for c <- math.min(base, j + 1) to 1 by -1 do dp(c) = bvOr(block, dp(c), bvAnd(block, dp(c - 1), xj, loc), loc)
        dp(base)

    var curPend = bvToValue(
      block,
      bvAnd(block, BitVal.Dyn(gateOpt(block, trigger, notDisOpt, loc)), bvNot(block, metBaseWithinAge(0), loc), loc),
      loc
    )
    for k <- 1 to boundN do
      val r    = emitBitReg0(block, ns, s"ltl_wd_occ_age_$k", clk, loc)
      connectBitReg(block, r, curPend, clk, loc)
      val live = gateOpt(block, r, notDisOpt, loc)
      curPend = bvToValue(block, bvAnd(block, BitVal.Dyn(live), bvNot(block, metBaseWithinAge(k), loc), loc), loc)
    curPend

  private def synthAssertFail(
    block:      Block,
    ns:         ModuleNamespace,
    trigger:    Value,
    prop:       LtlExpr,
    leafVals:   Map[Int, Value],
    clk:        ClockCtx,
    loc:        Location,
    memo:       mutable.HashMap[MemoKey, Value],
    summary:    mutable.ArrayBuffer[String],
    inClockCtx: Boolean = false,
    isGuarded:  Boolean = false
  )(
    using Arena,
    Context
  ): Value =
    boundedPropHorizon(prop, "synthAssertFail", inClockCtx) match
      case Some(h) =>
        emitBoundedPerAttempt(block, ns, prop, h, trigger, leafVals, clk, isCover = false, loc, summary, inClockCtx)
      case None    =>
        prop match
          case ClockedAtom(inner, _) =>
            synthAssertFail(block, ns, trigger, inner, leafVals, clk, loc, memo, summary, inClockCtx, isGuarded)

          case ClockedUntil(lhs, ConstBit(0), _) =>
            // Unguarded `always(boundedP)`: use `emitBoundedPerAttempt(..., killOlderOnEvent = true)` so any younger
            // failure at `t` immediately kills all older still-pending `always` checks whose owner already failed at `t`
            // (e.g. `always(a ##[1:2] b)` on `0404` -> `1010`).
            // Guarded `en |-> always(bool)`: 1-bit retiring `active` FSM fails once (`8000` -> `1000`).
            summary += "always"
            if !isGuarded then
              boundedPropHorizon(lhs, "synthAssertFail", inClockCtx = true) match
                case Some(h) =>
                  emitBoundedPerAttempt(
                    block,
                    ns,
                    lhs,
                    h,
                    trigger,
                    leafVals,
                    clk,
                    isCover = false,
                    loc,
                    summary,
                    inClockCtx = true,
                    killOlderOnEvent = true
                  )
                case None    =>
                  val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
                  val effTrg    = gateOpt(block, trigger, notDisOpt, loc)
                  synthAssertFail(
                    block,
                    ns,
                    effTrg,
                    lhs,
                    leafVals,
                    clk,
                    loc,
                    memo,
                    summary,
                    inClockCtx = true,
                    isGuarded = false
                  )
            else
              val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
              val active    = emitBitReg0(block, ns, "ltl_always_act", clk, loc)
              val effTrg    = gateOpt(block, FirrtlIrUtils.emitOr(block, active, trigger, loc), notDisOpt, loc)
              val failNow   = synthAssertFail(
                block,
                ns,
                effTrg,
                lhs,
                leafVals,
                clk,
                loc,
                memo,
                summary,
                inClockCtx = true,
                isGuarded = false
              )
              val nextAct   = FirrtlIrUtils.emitAnd(block, effTrg, FirrtlIrUtils.emitNot(block, failNow, loc), loc)
              connectBitReg(block, active, nextAct, clk, loc)
              failNow

          case ClockedUntil(lhs, rhs, _) =>
            // Validated in preflight: BOTH `lhs` and `rhs` are 0-cycle booleans!
            // Terminates on EITHER `rhs == 1` (discharged) OR `lhs == 0` (failed once — never repeats `111`)!
            summary += "until"
            val one1      = FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
            val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
            val lhsV      = synthUnboundedNfa(block, ns, lhs, one1, None, leafVals, clk, loc, memo, summary)
            val rhsV      = synthUnboundedNfa(block, ns, rhs, one1, None, leafVals, clk, loc, memo, summary)
            val pending   = emitBitReg0(block, ns, "ltl_until_pend", clk, loc)
            val armed     = gateOpt(block, FirrtlIrUtils.emitOr(block, pending, trigger, loc), notDisOpt, loc)
            val notRhs    = FirrtlIrUtils.emitNot(block, rhsV, loc)
            val notLhs    = FirrtlIrUtils.emitNot(block, lhsV, loc)
            val failNow   = FirrtlIrUtils.emitAndAll(block, Seq(armed, notRhs, notLhs), loc)
            val nextPend  = FirrtlIrUtils.emitAndAll(block, Seq(armed, notRhs, lhsV), loc)
            connectBitReg(block, pending, nextPend, clk, loc)
            failNow

          case LtlImplication(ante, cons) =>
            summary += "implication"
            val antEnd =
              synthUnboundedNfa(block, ns, ante, trigger, None, leafVals, clk, loc, memo, summary, inClockCtx)
            synthAssertFail(block, ns, antEnd, cons, leafVals, clk, loc, memo, summary, inClockCtx, isGuarded = true)

          case ClockedDelay(bodyP, d, Some(0), _) =>
            summary += s"prop_delay($d)"
            val notDisOpt  = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
            val delayedTrg =
              emitShiftChain(block, ns, "ltl_pdel", gateOpt(block, trigger, notDisOpt, loc), d, clk, loc).last
            synthAssertFail(
              block,
              ns,
              gateOpt(block, delayedTrg, notDisOpt, loc),
              bodyP,
              leafVals,
              clk,
              loc,
              memo,
              summary,
              inClockCtx || d > 0,
              isGuarded
            )

          case ClockedEventually(goal, _) =>
            val boundN = boundedLivenessCycles.getOrElse(
              throw new IllegalStateException("LtlSynthesisPass: unbounded eventually reached without bound")
            )
            emitPerAgeBoundedGoalWatchdog(block, ns, trigger, goal, boundN, leafVals, clk, loc, summary)

          case ClockedDelay(bodyP, d, None, _) =>
            val boundN     = boundedLivenessCycles.getOrElse(
              throw new IllegalStateException("LtlSynthesisPass: unbounded delay reached without bound")
            )
            val notDisOpt  = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
            val delayedTrg =
              emitShiftChain(block, ns, "ltl_pdelu", gateOpt(block, trigger, notDisOpt, loc), d, clk, loc).last
            emitPerAgeBoundedGoalWatchdog(
              block,
              ns,
              gateOpt(block, delayedTrg, notDisOpt, loc),
              bodyP,
              boundN,
              leafVals,
              clk,
              loc,
              summary
            )

          case ClockedGotoRepeat(inner, base, _, _) =>
            val boundN = boundedLivenessCycles.getOrElse(
              throw new IllegalStateException("LtlSynthesisPass: unbounded goto consequent reached without bound")
            )
            emitPerAgeOccurrenceWatchdog(block, ns, trigger, inner, base, boundN, leafVals, clk, loc, summary)

          case ClockedNonConsecRepeat(inner, base, _, _) =>
            val boundN = boundedLivenessCycles.getOrElse(
              throw new IllegalStateException("LtlSynthesisPass: unbounded nonconsec consequent reached without bound")
            )
            emitPerAgeOccurrenceWatchdog(block, ns, trigger, inner, base, boundN, leafVals, clk, loc, summary)

          case other =>
            throw new IllegalStateException(s"LtlSynthesisPass: unsupported property consequent: $other")

  /** In `cover property`, trailing variable-count repetitions (`a[=base:max]`, `a[->base:max]`, `s[*base:$]`) achieve
    * their first match on the `base`-th repetition (IEEE 1800-2017 §16.14.3); normalizing them to exact `base` prevents
    * a single attempt from reissuing cover hits on later cycles (`0440 -> 0010`, `c400 -> 1000`).
    */
  private def normalizeTrailingCoverFirstMatch(e: LtlExpr): LtlExpr = e match
    case ClockedAtom(inner, edge)                                     => ClockedAtom(normalizeTrailingCoverFirstMatch(inner), edge)
    case ClockedNonConsecRepeat(inner, base, _, e) if base >= 1       => ClockedGotoRepeat(inner, base, Some(0), e)
    case ClockedGotoRepeat(inner, base, _, e) if base >= 1            => ClockedGotoRepeat(inner, base, Some(0), e)
    case ClockedRepeat(inner, 1, Some(0), e)                          =>
      ClockedRepeat(normalizeTrailingCoverFirstMatch(inner), 1, Some(0), e)
    case ClockedRepeat(inner, base, Some(m), e) if base >= 1 && m > 0 =>
      ClockedRepeat(if base == 1 then normalizeTrailingCoverFirstMatch(inner) else inner, base, Some(0), e)
    case ClockedRepeat(inner, 1, None, e)                             =>
      ClockedRepeat(normalizeTrailingCoverFirstMatch(inner), 1, Some(0), e)
    case ClockedRepeat(inner, base, None, e) if base >= 1             =>
      ClockedRepeat(inner, base, Some(0), e)
    case ClockedEventually(goal, edge)                                => ClockedEventually(normalizeTrailingCoverFirstMatch(goal), edge)
    case LtlOr(args)                                                  => LtlOr(args.map(normalizeTrailingCoverFirstMatch))
    case LtlConcat(args) if args.nonEmpty                             =>
      LtlConcat(args.init :+ normalizeTrailingCoverFirstMatch(args.last))
    case ClockedDelay(inner, d, None, edge) if isBoolExpr(inner)      =>
      // First match of `##[d:$] bool` is `##d (bool[->1])` (`##[0:$] bool` == `bool[->1]`), ensuring a single
      // evaluation start never reissues multiple hits on later cycles (`0caa -> 0010`, `0422 -> 0010`).
      val goto1 = ClockedGotoRepeat(inner, 1, Some(0), edge)
      if d == 0 then goto1 else ClockedDelay(goto1, d, Some(0), edge)
    case ClockedDelay(inner, d, len, edge)                            =>
      ClockedDelay(normalizeTrailingCoverFirstMatch(inner), d, len, edge)
    case LtlIntersect(args)                                           =>
      val (preds, seqs) = splitThroughout(args)
      if seqs.size == 1 then
        LtlIntersect(
          preds.map { case (p, e) => ClockedRepeat(p, 0, None, e) } :+ normalizeTrailingCoverFirstMatch(seqs.head)
        )
      else e
    case other                                                        => other

  private def synthCoverHit(
    block:      Block,
    ns:         ModuleNamespace,
    trigger:    Value,
    rawExpr:    LtlExpr,
    leafVals:   Map[Int, Value],
    clk:        ClockCtx,
    loc:        Location,
    memo:       mutable.HashMap[MemoKey, Value],
    summary:    mutable.ArrayBuffer[String],
    inClockCtx: Boolean = false,
    isGuarded:  Boolean = false
  )(
    using Arena,
    Context
  ): Value =
    val expr = normalizeTrailingCoverFirstMatch(rawExpr)
    boundedPropHorizon(expr, "synthCoverHit", inClockCtx) match
      case Some(h) =>
        // CIRCT `ExpandWhens` lowers `when (g) { cover P }` via `ltlAndWithCondition` to `(@(clk) g) and P`.
        // Under IEEE 1800-2017 §16.14.8(a,f), `NV((@(clk) g) and P) = 1 || NV(P) = 1`, so when `g` holds (`isGuarded`),
        // `(@(clk) g) and P` succeeds nonvacuously iff `T(P)` holds (`forceNonVacuous = isGuarded`).
        emitBoundedPerAttempt(
          block,
          ns,
          expr,
          h,
          trigger,
          leafVals,
          clk,
          isCover = true,
          loc,
          summary,
          inClockCtx = inClockCtx,
          forceNonVacuous = isGuarded
        )
      case None    =>
        expr match
          case ClockedAtom(inner, _)      =>
            synthCoverHit(block, ns, trigger, inner, leafVals, clk, loc, memo, summary, inClockCtx, isGuarded)
          case ClockedEventually(goal, _) =>
            // Unguarded `Cover(eventually(boundedGoal))`: use `emitBoundedPerAttempt(..., isCover = true, killOlderOnEvent = true)`
            // so a hit at `t` immediately retires all older still-pending starts (`0422 -> 0010`).
            // Guarded `when(en) Cover(eventually(bool))`: 1-bit retiring `active` FSM (`8044 -> 0010`).
            summary += "cover_eventually"
            if !isGuarded then
              val h = boundedSeqInfo(goal, "synthCoverHit", inClockCtx = true)
                .getOrElse(
                  throw new IllegalStateException(
                    s"LtlSynthesisPass: unbounded `Cover(eventually(...))` reached synthesis: $goal"
                  )
                )
                .maxHorizon
              emitBoundedPerAttempt(
                block,
                ns,
                goal,
                h,
                trigger,
                leafVals,
                clk,
                isCover = true,
                loc,
                summary,
                inClockCtx = true,
                killOlderOnEvent = true
              )
            else
              val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
              val active    = emitBitReg0(block, ns, "ltl_cov_ev_act", clk, loc)
              val effTrg    = gateOpt(block, FirrtlIrUtils.emitOr(block, active, trigger, loc), notDisOpt, loc)
              val hit       =
                synthUnboundedNfa(block, ns, goal, effTrg, None, leafVals, clk, loc, memo, summary, inClockCtx = true)
              val gatedHit  = gateOpt(block, hit, notDisOpt, loc)
              val nextAct   = FirrtlIrUtils.emitAnd(block, effTrg, FirrtlIrUtils.emitNot(block, gatedHit, loc), loc)
              connectBitReg(block, active, nextAct, clk, loc)
              gatedHit
          case other                      =>
            val notDisOpt = clk.disableIff.map(d => FirrtlIrUtils.emitNot(block, d, loc))
            val hit       = synthUnboundedNfa(
              block,
              ns,
              other,
              gateOpt(block, trigger, notDisOpt, loc),
              None,
              leafVals,
              clk,
              loc,
              memo,
              summary,
              inClockCtx
            )
            gateOpt(block, hit, notDisOpt, loc)

  /** Returns the outermost enclosing `firrtl.when` inside the same `firrtl.layerblock` (or module body) as `op`,
    * stopping at `firrtl.layerblock` boundaries so cloning never leaks layer-scoped ops into the non-layer DUT body.
    */
  private def outermostEnclosingWhenInScope(
    op: Operation
  )(
    using Arena
  ): Option[Operation] =
    var cur:   Operation         = op.getParentOperation
    var outer: Option[Operation] = None
    while !cur.isNull && cur.getName.str != "firrtl.module" && cur.getName.str != "firrtl.layerblock" do
      if cur.getName.str == "firrtl.when" then outer = Some(cur)
      cur = cur.getParentOperation
    outer

  private def isInsideOp(
    candidateOp: Operation,
    ancestorOp:  Operation
  )(
    using Arena
  ): Boolean =
    val ancPtr = MlirOperation.ptr(ancestorOp.segment).address
    var cur    = candidateOp
    while !cur.isNull do
      if MlirOperation.ptr(cur.segment).address == ancPtr then return true
      cur = cur.getParentOperation
    false

  /** Clones a pure combinational DAG of `v` out of `outerWhen` into `targetBlk` right before `outerWhen`, strictly
    * respecting `firrtl.layerblock` boundaries and keying `cloneCache` by `(valPtr, targetBlkPtr)` so sibling
    * `layerblock`s never reuse clones from non-dominating blocks.
    */
  private def clonePureValueOutOfWhen(
    v:          Value,
    outerWhen:  Operation,
    targetBlk:  Block,
    cloneCache: mutable.HashMap[(Long, Long), Value],
    ctx:        String
  )(
    using Arena,
    Context
  ): Value =
    if !v.isOpResult then v
    else
      val owner = v.opResultGetOwner
      if !isInsideOp(owner, outerWhen) then v
      else
        val ptr    = MlirValue.ptr(v.segment).address
        val blkPtr = org.llvm.mlir.MlirBlock.ptr(targetBlk.segment).address
        cloneCache.getOrElseUpdate(
          (ptr, blkPtr), {
            val opName = owner.getName.str
            if opName == "firrtl.node" && owner.getNumOperands >= 1 then
              clonePureValueOutOfWhen(owner.getOperand(0), outerWhen, targetBlk, cloneCache, ctx)
            else
              if !PureCombOps.contains(opName) then
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): LTL leaf depends on non-combinational when-local op '$opName' which cannot be safely sampled across cycles"
                )
              val newOperands = Seq.tabulate(owner.getNumOperands.toInt)(i =>
                clonePureValueOutOfWhen(owner.getOperand(i.toLong), outerWhen, targetBlk, cloneCache, ctx)
              )
              val resTypes    = Seq.tabulate(owner.getNumResults.toInt)(i => owner.getResult(i.toLong).getType)
              val attrs       = Seq
                .tabulate(owner.getNumAttributes.toInt)(i => owner.getAttribute(i.toLong))
                .filterNot { na =>
                  val k = na.name.str
                  k == "inner_sym" || k == "annotations"
                }
              val cloned      = summon[OperationApi].operationCreate(
                name = opName,
                location = owner.getLocation,
                resultsTypes = Some(resTypes),
                operands = newOperands,
                namedAttributes = attrs
              )
              targetBlk.insertOwnedOperationBefore(outerWhen, cloned)
              var resIdx      = 0
              var found       = 0
              while resIdx < owner.getNumResults.toInt do
                if MlirValue.ptr(owner.getResult(resIdx.toLong).segment).address == ptr then found = resIdx
                resIdx += 1
              cloned.getResult(found.toLong)
          }
        )

  /** Read-only check verifying `v` can be safely lifted out of `outerWhenOpt` (within the same `layerblock` scope)
    * BEFORE mutating the IR; values defined outside `outerWhenOpt` already dominate the probe site and are allowed.
    */
  private def validateWhenLeaf(
    v:            Value,
    outerWhenOpt: Option[Operation],
    ctx:          String,
    visited:      mutable.HashSet[Long]
  )(
    using Arena
  ): Unit =
    outerWhenOpt.foreach { outerWhen =>
      if !v.isNull && v.isOpResult then
        val ptr = MlirValue.ptr(v.segment).address
        if visited.add(ptr) then
          val owner = v.opResultGetOwner
          if isInsideOp(owner, outerWhen) then
            val opName = owner.getName.str
            if !PureCombOps.contains(opName) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): LTL leaf depends on non-combinational when-local op '$opName' which cannot be safely sampled across cycles"
              )
            for i <- 0 until owner.getNumOperands.toInt do
              validateWhenLeaf(owner.getOperand(i.toLong), outerWhenOpt, ctx, visited)
    }

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val initGraph = InstanceGraph.build(circuit)
    val omSnap    = FameOm.readFromCircuit(circuit)
    val initDut   = dutModuleName
      .orElse(Option.when(omSnap.dutName.nonEmpty)(omSnap.dutName))
      .getOrElse(initGraph.topName)

    // Pre-flight check for explicit `fame.disable_iff_port` BEFORE any IR mutation!
    val disIffAttr = circuit.getDiscardableAttributeByName(FameOm.AttrDisableIffPort)
    if !disIffAttr.isNull then
      if !disIffAttr.isString || disIffAttr.stringAttrGetValue.isEmpty then
        throw new IllegalStateException(
          s"LtlSynthesisPass: '${FameOm.AttrDisableIffPort}' must be a non-empty string naming a 1-bit UInt input port on '${initGraph.topName}'"
        )
      val disName   = disIffAttr.stringAttrGetValue
      val initTopOp = initGraph.moduleByName(initGraph.topName)
      val disPort   = FirrtlIrUtils
        .readPorts(initTopOp)
        .find(_.name == disName)
        .getOrElse(
          throw new IllegalStateException(
            s"LtlSynthesisPass: '${FameOm.AttrDisableIffPort}' references missing port '$disName' on top module '${initGraph.topName}'"
          )
        )
      if disPort.direction != FirrtlDirection.In || !disPort.tpe.isUInt || disPort.tpe.getBitWidth(true) != 1L then
        throw new IllegalStateException(
          s"LtlSynthesisPass: '${FameOm.AttrDisableIffPort}' port '$disName' on '${initGraph.topName}' must be a 1-bit UInt input (found dir=${disPort.direction}, width=${disPort.tpe.getBitWidth(true)})"
        )

    // Quick scan: skip wrapping if no firrtl.int.verif.{assert, cover, assume} ops exist in the DUT subtree
    val preDutMods  = initGraph.subtreePostorderModules(initDut)
    val hasAnyVerif = preDutMods.exists { m =>
      FirrtlIrUtils.walkPreOrder(m).exists { op =>
        op.getName.str match
          case "firrtl.int.verif.assert" | "firrtl.int.verif.cover" | "firrtl.int.verif.assume" => true
          case _                                                                                => false
      }
    }
    if !hasAnyVerif then return

    // ========================================================================
    // Phase 1: Complete Read-Only Pre-Flight Validation (ZERO IR Mutation!)
    // ========================================================================
    val preConcreteInsts = initGraph.concreteInstancesUnder(initDut)
    val outsideDutMods   = initGraph.modulesInstantiatedOutside(initDut)

    // Reject mixed-ownership modules instantiated BOTH inside `initDut` and outside `initDut` when they contain
    // verification ops that would be erased from the shared definition (#7670535301).
    def resolveImmediateSingleClock(
      modOp: Operation,
      expr:  LtlExpr,
      ctx:   String
    ): (String, FirrtlEventControl) =
      val isPureImmediate = expr match
        case _: LeafRef | _: ConstBit => true
        case _                        => false
      if !isPureImmediate then
        throw new IllegalStateException(
          s"LtlSynthesisPass ($ctx): unclocked concurrent verification op has no clocking event (IEEE 1800 §16.16)"
        )
      val inClks          = FirrtlIrUtils.readPorts(modOp).filter(p => p.direction == FirrtlDirection.In && p.tpe.isClock)
      if inClks.size != 1 then
        throw new IllegalStateException(
          s"LtlSynthesisPass ($ctx): unclocked immediate verification op requires exactly 1 input clock port in '${FirrtlIrUtils
              .moduleName(modOp)}' (found ${inClks.size})"
        )
      (inClks.head.name, FirrtlEventControl.AtPosEdge)

    for modOp <- preDutMods do
      val mName = FirrtlIrUtils.moduleName(modOp)
      if outsideDutMods.contains(mName) then
        val hasModVerif = FirrtlIrUtils.walkPreOrder(modOp).exists { op =>
          op.getName.str match
            case "firrtl.int.verif.assert" | "firrtl.int.verif.cover" | "firrtl.int.verif.assume" => true
            case _                                                                                => false
        }
        if hasModVerif then
          throw new IllegalStateException(
            s"LtlSynthesisPass ($mName): module '$mName' is instantiated both inside DUT subtree '$initDut' and outside it; " +
              s"erasing verification ops from a shared module definition would drop outside-DUT checks (specialize the module definition for in-DUT vs outside-DUT paths)"
          )

    def previewAndValidate(
      modOp:        Operation,
      v:            Value,
      outerWhenOpt: Option[Operation],
      ctx:          String,
      clocks:       mutable.LinkedHashSet[(String, FirrtlEventControl)]
    ): LtlExpr =
      val pv = peelNode(v)
      if !pv.isOpResult then
        validateWhenLeaf(pv, outerWhenOpt, ctx, mutable.HashSet.empty)
        LeafRef(0)
      else
        val op = pv.opResultGetOwner
        for legacyAttr <-
            Seq("zaozi.ltl.implies_ref", "zaozi.ltl.implies_seq_lhs", "zaozi.ltl.implies", "zaozi.ltl.iff")
        do
          if !op.getDiscardableAttributeByName(legacyAttr).isNull then
            throw new IllegalStateException(
              s"LtlSynthesisPass ($ctx): legacy discardable attribute '$legacyAttr' is removed; emit native firrtl.int.ltl.implies / firrtl.int.ltl.iff"
            )
        op.getName.str match
          case "firrtl.constant"                               =>
            val iv = FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("value")).getOrElse(0L)
            ConstBit(if iv == 0L then 0 else 1)
          case "firrtl.int.ltl.clocked_atom"                   =>
            val edge = readEdgeStrict(op, ctx)
            val clk  = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            ClockedAtom(previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks), edge)
          case "firrtl.int.ltl.and"                            =>
            LtlAnd(
              Vector.tabulate(op.getNumOperands.toInt)(i =>
                previewAndValidate(modOp, op.getOperand(i.toLong), outerWhenOpt, ctx, clocks)
              )
            )
          case "firrtl.int.ltl.intersect"                      =>
            LtlIntersect(
              Vector.tabulate(op.getNumOperands.toInt)(i =>
                previewAndValidate(modOp, op.getOperand(i.toLong), outerWhenOpt, ctx, clocks)
              )
            )
          case "firrtl.int.ltl.or"                             =>
            LtlOr(
              Vector.tabulate(op.getNumOperands.toInt)(i =>
                previewAndValidate(modOp, op.getOperand(i.toLong), outerWhenOpt, ctx, clocks)
              )
            )
          case "firrtl.int.ltl.not"                            =>
            LtlNot(previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks))
          case "firrtl.int.ltl.clocked_delay"                  =>
            val edge = readEdgeStrict(op, ctx)
            val clk  = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            val d    = readCheckedBound(op, "delay", ctx).getOrElse(0)
            val len  = readCheckedBound(op, "length", ctx)
            len.foreach(l => addChecked(d.toLong, l.toLong, ctx))
            ClockedDelay(previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks), d, len, edge)
          case "firrtl.int.ltl.concat"                         =>
            LtlConcat(
              Vector.tabulate(op.getNumOperands.toInt)(i =>
                previewAndValidate(modOp, op.getOperand(i.toLong), outerWhenOpt, ctx, clocks)
              )
            )
          case "firrtl.int.ltl.clocked_repeat"                 =>
            val edge = readEdgeStrict(op, ctx)
            val clk  = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            val b    = readCheckedBound(op, "base", ctx).getOrElse(1)
            val m    = readCheckedBound(op, "more", ctx)
            m.foreach(mv => addChecked(b.toLong, mv.toLong, ctx))
            ClockedRepeat(previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks), b, m, edge)
          case "firrtl.int.ltl.clocked_goto_repeat"            =>
            val edge  = readEdgeStrict(op, ctx)
            val clk   = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            val b     = readCheckedBound(op, "base", ctx).getOrElse(1)
            val m     = readCheckedBound(op, "more", ctx)
            m.foreach(mv => addChecked(b.toLong, mv.toLong, ctx))
            val inner = previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks)
            if b < 1 || !isBooleanOccurrenceOperand(inner) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): goto repetition requires base >= 1 and a Boolean operand (IEEE 1800-2017 §16.9.2), got: $inner"
              )
            ClockedGotoRepeat(inner, b, m, edge)
          case "firrtl.int.ltl.clocked_non_consecutive_repeat" =>
            val edge  = readEdgeStrict(op, ctx)
            val clk   = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            val b     = readCheckedBound(op, "base", ctx).getOrElse(1)
            val m     = readCheckedBound(op, "more", ctx)
            m.foreach(mv => addChecked(b.toLong, mv.toLong, ctx))
            val inner = previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks)
            if b < 1 || !isBooleanOccurrenceOperand(inner) then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): non-consecutive repetition requires base >= 1 and a Boolean operand (IEEE 1800-2017 §16.9.2), got: $inner"
              )
            ClockedNonConsecRepeat(inner, b, m, edge)
          case "firrtl.int.ltl.implication"                    =>
            LtlImplication(
              previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks),
              previewAndValidate(modOp, op.getOperand(1), outerWhenOpt, ctx, clocks)
            )
          case "firrtl.int.ltl.implies"                        =>
            LtlImplies(
              previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks),
              previewAndValidate(modOp, op.getOperand(1), outerWhenOpt, ctx, clocks)
            )
          case "firrtl.int.ltl.iff"                            =>
            LtlIff(
              previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks),
              previewAndValidate(modOp, op.getOperand(1), outerWhenOpt, ctx, clocks)
            )
          case "firrtl.int.ltl.clocked_until"                  =>
            val edge = readEdgeStrict(op, ctx)
            val clk  = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            ClockedUntil(
              previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks),
              previewAndValidate(modOp, op.getOperand(2), outerWhenOpt, ctx, clocks),
              edge
            )
          case "firrtl.int.ltl.clocked_eventually"             =>
            val edge = readEdgeStrict(op, ctx)
            val clk  = FirrtlIrUtils
              .traceLocalClockPortNameStrict(modOp, op.getOperand(1))
              .getOrElse(
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): untraceable or gated/derived clock on '${op.getName.str}'"
                )
              )
            clocks += ((clk, edge))
            ClockedEventually(previewAndValidate(modOp, op.getOperand(0), outerWhenOpt, ctx, clocks), edge)
          case n if n.startsWith("firrtl.int.ltl.")            =>
            throw new IllegalStateException(s"LtlSynthesisPass ($ctx): unsupported LTL operation '$n'")
          case _                                               =>
            validateWhenLeaf(pv, outerWhenOpt, ctx, mutable.HashSet.empty)
            LeafRef(0)

    for modOp <- preDutMods do
      val mName    = FirrtlIrUtils.moduleName(modOp)
      val clkPorts = FirrtlIrUtils.readPorts(modOp).filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
      FirrtlIrUtils.walkPostOrder(modOp).foreach { op =>
        val kindOpt = op.getName.str match
          case "firrtl.int.verif.assert" => Some("LtlAssert")
          case "firrtl.int.verif.cover"  => Some("Cover")
          case "firrtl.int.verif.assume" =>
            if assumeMode == LtlAssumeMode.SynthesizeAsAssert then Some("Assume") else None
          case _                         => None
        kindOpt.foreach { kind =>
          val lblA     = op.getInherentAttributeByName("label")
          val lbl      =
            if !lblA.isNull && lblA.isString && lblA.stringAttrGetValue.nonEmpty then lblA.stringAttrGetValue else kind
          val ctx      = s"$mName:$lbl"
          // Literal false enable -> permanently disabled (no monitor synthesized, skip temporal validation)
          val isLitOff = op.getNumOperands >= 2 && {
            val ev = peelNode(op.getOperand(1))
            ev.isOpResult && ev.opResultGetOwner.getName.str == "firrtl.constant" &&
            FirrtlIrUtils.readIntegerAttr(ev.opResultGetOwner.getInherentAttributeByName("value")).contains(0L)
          }
          if !isLitOff then
            val opOuterWhen      = outermostEnclosingWhenInScope(op)
            if op.getNumOperands >= 2 then
              validateWhenLeaf(peelNode(op.getOperand(1)), opOuterWhen, ctx, mutable.HashSet.empty)
            val clocks           = mutable.LinkedHashSet.empty[(String, FirrtlEventControl)]
            val expr             = normalizeExpr(previewAndValidate(modOp, op.getOperand(0), opOuterWhen, ctx, clocks))
            if clocks.size > 1 then
              throw new IllegalStateException(
                s"LtlSynthesisPass ($ctx): multi-clock or mixed-edge property is unsupported (${clocks.mkString(", ")})"
              )
            val localClk         =
              if clocks.nonEmpty then clocks.head._1
              else resolveImmediateSingleClock(modOp, expr, ctx)._1
            // Verify concrete clock traceability for every DUT instance of this module
            for (instPathSteps, instMod, clkResolver) <- preConcreteInsts if instMod == mName do
              if clkResolver(localClk).isEmpty then
                throw new IllegalStateException(
                  s"LtlSynthesisPass ($ctx): cannot strictly trace clock '$localClk' at instance '${FirrtlIrUtils.formatInstancePath(initGraph.topName, instPathSteps)}' up to Top (gated/derived or unconnected clock)"
                )
            val hasEnclosingWhen = FirrtlIrUtils.outermostEnclosingWhen(op).isDefined
            if kind == "Cover" then validateCoverProperty(expr, ctx, isGuarded = hasEnclosingWhen)
            else validateAssertProperty(expr, ctx, isGuarded = hasEnclosingWhen)
        }
      }

    // ========================================================================
    // Phase 2: Wrap DUT below Top & Capture Properties / Leaves
    // ========================================================================
    val (topOp, dutRoot) = ensureEnclosingTop(circuit, initDut)
    val graph            = InstanceGraph.build(circuit)
    val dutMods          = graph.subtreePostorderModules(dutRoot)

    val capturedProps = mutable.ArrayBuffer.empty[CapturedProp]
    val probeSources  = mutable.ArrayBuffer.empty[ProbeSource[LeafTag]]
    val erasePlan     = mutable.ArrayBuffer.empty[(Vector[Operation], Vector[Operation])]
    var nextLeafKey   = 0
    var nextPropIdx   = 0

    for modOp <- dutMods do
      val mName        = FirrtlIrUtils.moduleName(modOp)
      val modNs        = ModuleNamespace.fromModule(modOp)
      val mLoc         = FirrtlIrUtils.unknownLoc
      val clkPorts     = FirrtlIrUtils.readPorts(modOp).filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In)
      val verifOps     = mutable.ArrayBuffer.empty[Operation]
      val moduleLtlOps = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPostOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.int.verif.assert" | "firrtl.int.verif.cover" | "firrtl.int.verif.assume" => verifOps += op
          case n if n.startsWith("firrtl.int.ltl.")                                             => moduleLtlOps += op
          case _                                                                                => ()
      }

      if verifOps.nonEmpty then
        // Clock-independent leaf deduplication per (unconditional ValuePtr, layerPath)!
        val leafKeyByPtr = mutable.HashMap.empty[(Long, Vector[String]), Int]
        val cloneCache   = mutable.HashMap.empty[(Long, Long), Value]
        // Deduplicate touched MLIR operations strictly by native C++ `MlirOperation*` pointer address
        // (distinct FFM `MemorySegment` wrappers can point to the same underlying `mlir::Operation*`!)
        val touchedOps   = mutable.LinkedHashMap.empty[Long, Operation]
        def markTouched(op: Operation): Boolean =
          val ptr = MlirOperation.ptr(op.segment).address
          if touchedOps.contains(ptr) then false
          else
            touchedOps.put(ptr, op)
            true
        moduleLtlOps.foreach(markTouched)

        def registerDataLeaf(v: Value, anchorOp: Operation, lPath: Vector[String], ctx: String): LtlExpr =
          val pv = peelNode(v)
          if pv.isOpResult && pv.opResultGetOwner.getName.str == "firrtl.constant" then
            val iv =
              FirrtlIrUtils.readIntegerAttr(pv.opResultGetOwner.getInherentAttributeByName("value")).getOrElse(0L)
            ConstBit(if iv == 0L then 0 else 1)
          else
            val (targetVal, targetBlk) = outermostEnclosingWhenInScope(anchorOp) match
              case None            => (pv, anchorOp.getBlock)
              case Some(outerWhen) =>
                val tb = outerWhen.getBlock
                (clonePureValueOutOfWhen(pv, outerWhen, tb, cloneCache, ctx), tb)
            val ptr                    = MlirValue.ptr(targetVal.segment).address
            val k                      = leafKeyByPtr.getOrElseUpdate(
              (ptr, lPath), {
                val id = nextLeafKey
                nextLeafKey += 1
                probeSources += ProbeSource(
                  moduleName = mName,
                  signal = targetVal,
                  defineBlock = targetBlk,
                  layerPath = lPath,
                  localClockPort = clkPorts.headOption.map(_.name).getOrElse("clock"),
                  suggestedName = s"ltl_leaf_$id",
                  tag = LeafTag(mName, id)
                )
                id
              }
            )
            LeafRef(k)

        def registerWhenStartGuard(vop: Operation, lPath: Vector[String]): Option[Int] =
          FirrtlIrUtils.outermostEnclosingWhen(vop).map { _ =>
            // `when` guard = wire initialized to 0 before outermost `when`, driven to 1 right before `vop`
            val c1                   = FirrtlIrUtils.emitConstUInt(vop.getBlock, 1, 1, mLoc, before = Some(vop))
            val (guardVal, guardBlk) =
              FirrtlIrUtils.hoistOutOfWhen(vop, c1, modNs, s"_fame_when_guard_$nextPropIdx", mLoc)
            val ptr                  = MlirValue.ptr(guardVal.segment).address
            leafKeyByPtr.getOrElseUpdate(
              (ptr, lPath), {
                val id = nextLeafKey
                nextLeafKey += 1
                probeSources += ProbeSource(
                  moduleName = mName,
                  signal = guardVal,
                  defineBlock = guardBlk,
                  layerPath = lPath,
                  localClockPort = clkPorts.headOption.map(_.name).getOrElse("clock"),
                  suggestedName = s"ltl_wguard_$id",
                  tag = LeafTag(mName, id)
                )
                id
              }
            )
          }

        def nodeHasPreservedMetadata(nodeOp: Operation): Boolean =
          import org.llvm.circt.scalalib.capi.dialect.hw.given_AttributeApi
          val sym      = nodeOp.getInherentAttributeByName("inner_sym")
          val hasSym   = !sym.isNull && {
            if sym.isInnerSymAttr then
              val sn = sym.innerSymAttrGetSymName
              !sn.isNull && sn.isString && sn.stringAttrGetValue.nonEmpty
            else if sym.isString then sym.stringAttrGetValue.nonEmpty
            else true
          }
          val annos    = nodeOp.getInherentAttributeByName("annotations")
          val hasAnnos = !annos.isNull && FirrtlIrUtils.readArrayElements(annos).nonEmpty
          hasSym || hasAnnos

        def recordNodesBetween(v: Value): Value =
          var cur = v
          while !cur.isNull && cur.isOpResult && cur.opResultGetOwner.getName.str == "firrtl.node" &&
            cur.opResultGetOwner.getNumOperands >= 1
          do
            val nodeOp = cur.opResultGetOwner
            if !nodeHasPreservedMetadata(nodeOp) then markTouched(nodeOp)
            cur = nodeOp.getOperand(0)
          cur

        def captureExpr(
          v:        Value,
          anchorOp: Operation,
          lPath:    Vector[String],
          ctx:      String,
          clkOut:   mutable.ArrayBuffer[(String, FirrtlEventControl)]
        ): LtlExpr =
          val pv = recordNodesBetween(v)
          if !pv.isOpResult then registerDataLeaf(pv, anchorOp, lPath, ctx)
          else
            val op = pv.opResultGetOwner
            op.getName.str match
              case "firrtl.constant"                               =>
                val iv = FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("value")).getOrElse(0L)
                ConstBit(if iv == 0L then 0 else 1)
              case "firrtl.int.ltl.clocked_atom"                   =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedAtom(captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut), edge)
              case "firrtl.int.ltl.and"                            =>
                markTouched(op)
                LtlAnd(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), anchorOp, lPath, ctx, clkOut)
                  )
                )
              case "firrtl.int.ltl.intersect"                      =>
                markTouched(op)
                LtlIntersect(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), anchorOp, lPath, ctx, clkOut)
                  )
                )
              case "firrtl.int.ltl.or"                             =>
                markTouched(op)
                LtlOr(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), anchorOp, lPath, ctx, clkOut)
                  )
                )
              case "firrtl.int.ltl.not"                            =>
                markTouched(op)
                LtlNot(captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut))
              case "firrtl.int.ltl.clocked_delay"                  =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedDelay(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  readCheckedBound(op, "delay", ctx).getOrElse(0),
                  readCheckedBound(op, "length", ctx),
                  edge
                )
              case "firrtl.int.ltl.concat"                         =>
                markTouched(op)
                LtlConcat(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), anchorOp, lPath, ctx, clkOut)
                  )
                )
              case "firrtl.int.ltl.clocked_repeat"                 =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedRepeat(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  readCheckedBound(op, "base", ctx).getOrElse(1),
                  readCheckedBound(op, "more", ctx),
                  edge
                )
              case "firrtl.int.ltl.clocked_goto_repeat"            =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedGotoRepeat(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  readCheckedBound(op, "base", ctx).getOrElse(1),
                  readCheckedBound(op, "more", ctx),
                  edge
                )
              case "firrtl.int.ltl.clocked_non_consecutive_repeat" =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedNonConsecRepeat(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  readCheckedBound(op, "base", ctx).getOrElse(1),
                  readCheckedBound(op, "more", ctx),
                  edge
                )
              case "firrtl.int.ltl.implication"                    =>
                markTouched(op)
                LtlImplication(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  captureExpr(op.getOperand(1), anchorOp, lPath, ctx, clkOut)
                )
              case "firrtl.int.ltl.implies"                        =>
                markTouched(op)
                LtlImplies(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  captureExpr(op.getOperand(1), anchorOp, lPath, ctx, clkOut)
                )
              case "firrtl.int.ltl.iff"                            =>
                markTouched(op)
                LtlIff(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  captureExpr(op.getOperand(1), anchorOp, lPath, ctx, clkOut)
                )
              case "firrtl.int.ltl.clocked_until"                  =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedUntil(
                  captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut),
                  captureExpr(op.getOperand(2), anchorOp, lPath, ctx, clkOut),
                  edge
                )
              case "firrtl.int.ltl.clocked_eventually"             =>
                markTouched(op)
                val edge = readEdgeStrict(op, ctx)
                FirrtlIrUtils.traceLocalClockPortNameStrict(modOp, op.getOperand(1)).foreach(c => clkOut += ((c, edge)))
                ClockedEventually(captureExpr(op.getOperand(0), anchorOp, lPath, ctx, clkOut), edge)
              case _                                               =>
                registerDataLeaf(pv, anchorOp, lPath, ctx)

        for vop <- verifOps do
          val opName  = vop.getName.str
          val kindOpt = opName match
            case "firrtl.int.verif.assert" => Some("LtlAssert")
            case "firrtl.int.verif.cover"  => Some("Cover")
            case "firrtl.int.verif.assume" =>
              if assumeMode == LtlAssumeMode.SynthesizeAsAssert then Some("Assume") else None
            case _                         => None

          // Always record reachable LTL ops for safe dead-use-checked cleanup (including stripped assumes!)
          def markReachableLtl(v: Value): Unit =
            val pv = recordNodesBetween(v)
            if !pv.isNull && pv.isOpResult then
              val o = pv.opResultGetOwner
              if o.getName.str.startsWith("firrtl.int.ltl.") && markTouched(o) then
                for i <- 0 until o.getNumOperands.toInt do markReachableLtl(o.getOperand(i.toLong))

          kindOpt match
            case None       =>
              markReachableLtl(vop.getOperand(0))
            case Some(kind) =>
              val lPath   = FirrtlIrUtils.enclosingLayerPath(vop)
              val lblAttr = vop.getInherentAttributeByName("label")
              val label   =
                if !lblAttr.isNull && lblAttr.isString && lblAttr.stringAttrGetValue.nonEmpty then
                  lblAttr.stringAttrGetValue
                else s"ltl_prop_$nextPropIdx"
              val ctx     = s"$mName:$label"

              val propEn: PropEnable =
                if vop.getNumOperands >= 2 then
                  registerDataLeaf(vop.getOperand(1), vop, lPath, ctx) match
                    case ConstBit(0) => PropEnable.Never
                    case ConstBit(1) => PropEnable.Always
                    case LeafRef(k)  => PropEnable.Signal(k)
                    case _           => PropEnable.Always
                else PropEnable.Always

              if propEn == PropEnable.Never then
                // Permanently disabled property (`false.B` enable): eliminate cleanly just like native `firtool`!
                markReachableLtl(vop.getOperand(0))
              else
                val clkBuf           = mutable.ArrayBuffer.empty[(String, FirrtlEventControl)]
                val expr             = normalizeExpr(captureExpr(vop.getOperand(0), vop, lPath, ctx, clkBuf))
                val (clkName, edge)  = clkBuf.headOption.getOrElse(resolveImmediateSingleClock(modOp, expr, ctx))
                val startGuardKeyOpt = registerWhenStartGuard(vop, lPath)
                capturedProps += CapturedProp(
                  moduleName = mName,
                  kind = kind,
                  label = label,
                  localClockPort = clkName,
                  edge = edge,
                  layerPath = lPath,
                  expr = expr,
                  enable = propEn,
                  startGuardKey = startGuardKeyOpt,
                  propIdx = nextPropIdx
                )
                nextPropIdx += 1

        erasePlan += ((verifOps.toVector, touchedOps.values.toVector))

    // ========================================================================
    // Phase 3: Expose Leaves via FIRRTL Probes & Safe Dead-Op Erasure
    // ========================================================================
    val resolvedLeaves = ProbeWiringHelper.exposeAndResolveInTop(circuit, probeSources.toSeq, "_fame_ltl_p_")

    // First erase ONLY the converted `verif.{assert, cover, assume}` ops, then iteratively erase ONLY dead `ltl.*` /
    // alias `firrtl.node` ops that have ZERO remaining SSA uses (preserving shared ops used by `verif.require`, etc.!)
    val erasedPtrs = mutable.HashSet.empty[Long]
    for (vOps, candidateOps) <- erasePlan do
      for op <- vOps if !op.isNull do
        val ptr = MlirOperation.ptr(op.segment).address
        if erasedPtrs.add(ptr) then
          op.removeFromParent()
          op.destroy()
      val remaining = mutable.ArrayBuffer.from(candidateOps.reverse)
      var progress  = true
      while progress do
        progress = false
        var i = 0
        while i < remaining.size do
          val op  = remaining(i)
          val ptr = if op.isNull then 0L else MlirOperation.ptr(op.segment).address
          if op.isNull || erasedPtrs.contains(ptr) then remaining.remove(i)
          else if FirrtlIrUtils.hasNoUses(op) then
            erasedPtrs.add(ptr)
            op.removeFromParent()
            op.destroy()
            remaining.remove(i)
            progress = true
          else i += 1

    if capturedProps.isEmpty then return

    // ========================================================================
    // Phase 4: Enumerate Concrete DUT Instances & Emit External Monitors
    // ========================================================================
    // Group resolved leaves strictly by structural `instancePathSteps` (clock-independent & collision-free!)
    val leavesByInstPath: Map[Vector[FirrtlIrUtils.InstancePathStep], Map[Int, Value]] =
      resolvedLeaves
        .groupBy(_.instancePathSteps)
        .view
        .mapValues(rs => rs.map(r => r.tag.leafKey -> r.resolvedValue).toMap)
        .toMap

    val postGraph  = InstanceGraph.build(circuit)
    val topBody    = FirrtlIrUtils.moduleBody(topOp)
    val topPorts   = FirrtlIrUtils.readPorts(topOp)
    val topPortMap = topPorts.map(p => p.name -> topBody.getArgument(p.index.toLong)).toMap
    val topNs      = ModuleNamespace.fromModule(topOp)
    val loc        = FirrtlIrUtils.unknownLoc
    val clkType    = summon[FirrtlTypeApi].getClock
    val u1Type     = 1.getUInt

    // Explicit global disable port ONLY if `fame.disable_iff_port` is explicitly set on the circuit!
    // NEVER heuristically treat Top's `reset` (or `reset_n`) as an implicit `disable iff`!
    val explicitGlobalDisableOpt: Option[Value] =
      val attr = circuit.getDiscardableAttributeByName(FameOm.AttrDisableIffPort)
      if !attr.isNull && attr.isString then topPortMap.get(attr.stringAttrGetValue) else None

    final case class ConcreteProp(
      prop:              CapturedProp,
      instancePathSteps: Vector[FirrtlIrUtils.InstancePathStep],
      rootClock:         String,
      leafValByKey: Map[Int, Value]):
      def instancePath: String = FirrtlIrUtils.formatInstancePath(postGraph.topName, instancePathSteps)

    // Enumerate EVERY concrete instance strictly under `dutRoot` (handles constant-only & multi-clock properties!)
    val concreteByClockEdge =
      mutable.LinkedHashMap.empty[(String, FirrtlEventControl), mutable.ArrayBuffer[ConcreteProp]]
    val propsByMod          = capturedProps.groupBy(_.moduleName)
    val dutConcreteInsts    = postGraph.concreteInstancesUnder(dutRoot)

    def collectExprLeafKeys(e: LtlExpr, out: mutable.HashSet[Int]): Unit = e match
      case LeafRef(k)                          => out += k
      case ConstBit(_)                         => ()
      case ClockedAtom(inner, _)               => collectExprLeafKeys(inner, out)
      case LtlNot(inner)                       => collectExprLeafKeys(inner, out)
      case LtlAnd(args)                        => args.foreach(collectExprLeafKeys(_, out))
      case LtlIntersect(args)                  => args.foreach(collectExprLeafKeys(_, out))
      case LtlOr(args)                         => args.foreach(collectExprLeafKeys(_, out))
      case ClockedDelay(inner, _, _, _)        => collectExprLeafKeys(inner, out)
      case LtlConcat(args)                     => args.foreach(collectExprLeafKeys(_, out))
      case ClockedRepeat(inner, _, _, _)       => collectExprLeafKeys(inner, out)
      case ClockedGotoRepeat(inner, _, _, _)   => collectExprLeafKeys(inner, out)
      case ClockedNonConsecRepeat(in, _, _, _) => collectExprLeafKeys(in, out)
      case LtlImplication(a, c)                => collectExprLeafKeys(a, out); collectExprLeafKeys(c, out)
      case LtlImplies(a, c)                    => collectExprLeafKeys(a, out); collectExprLeafKeys(c, out)
      case LtlIff(l, r)                        => collectExprLeafKeys(l, out); collectExprLeafKeys(r, out)
      case ClockedUntil(l, r, _)               => collectExprLeafKeys(l, out); collectExprLeafKeys(r, out)
      case ClockedEventually(g, _)             => collectExprLeafKeys(g, out)

    def referencedLeafKeys(prop: CapturedProp): Set[Int] =
      val ks = mutable.HashSet.empty[Int]
      collectExprLeafKeys(prop.expr, ks)
      prop.enable match
        case PropEnable.Signal(k) => ks += k
        case _                    => ()
      prop.startGuardKey.foreach(ks += _)
      ks.toSet

    for (instPathSteps, modName, clkResolver) <- dutConcreteInsts do
      val instLeaves = leavesByInstPath.getOrElse(instPathSteps, Map.empty)
      for prop <- propsByMod.getOrElse(modName, Vector.empty) do
        val rootClk    = clkResolver(prop.localClockPort).getOrElse(
          throw new IllegalStateException(
            s"LtlSynthesisPass: failed to resolve clock '${prop.localClockPort}' at instance '${FirrtlIrUtils.formatInstancePath(postGraph.topName, instPathSteps)}'"
          )
        )
        val usedKeys   = referencedLeafKeys(prop)
        val propLeaves = instLeaves.view.filterKeys(usedKeys.contains).toMap
        concreteByClockEdge
          .getOrElseUpdate((rootClk, prop.edge), mutable.ArrayBuffer.empty) +=
          ConcreteProp(prop, instPathSteps, rootClk, propLeaves)

    val existingOm  = FameOm.readFromCircuit(circuit)
    var nextMonId   = existingOm.ltlMonitors.size
    var nextEventId = existingOm.events.size
    val newMonitors = mutable.ArrayBuffer.empty[FameLtlMonitorRecord]
    val newEvents   = mutable.ArrayBuffer.empty[FameEventRecord]
    val bfApi       = summon[FirrtlBundleFieldApi]

    // Dedicated startup initialization reset port on Top (independent of user `reset` and `disable iff`!).
    // ALWAYS allocate a distinct fresh port name (never hijacking a colliding user port!) and record its provenance
    // via `AttrMonitorInitResetPort` so `Fame1TransformPass` binds ONLY the pass-allocated port to `hostReset`.
    val existingInitAttr                 = circuit.getDiscardableAttributeByName(LtlSynthesisPass.AttrMonitorInitResetPort)
    val (initRstPortName, topInitRstVal) =
      if !existingInitAttr.isNull && existingInitAttr.isString && topPortMap.contains(
          existingInitAttr.stringAttrGetValue
        )
      then
        val pn = existingInitAttr.stringAttrGetValue
        (pn, topPortMap(pn))
      else
        val pn = topNs.newName(LtlSynthesisPass.PortMonitorInitReset)
        val pv = FirrtlIrUtils.appendPortToModule(topOp, pn, u1Type, FirrtlDirection.In, loc)
        circuit.setDiscardableAttributeByName(LtlSynthesisPass.AttrMonitorInitResetPort, pn.stringAttrGet)
        (pn, pv)

    for ((rootClk, edge), cProps) <- concreteByClockEdge do
      val edgeTag       = if edge == FirrtlEventControl.AtNegEdge then "negedge" else "posedge"
      val preferredName =
        if edge == FirrtlEventControl.AtPosEdge then s"FameLtlMonitor_$rootClk"
        else s"FameLtlMonitor_${rootClk}_negedge"
      val monModName    = FirrtlIrUtils.uniqueCircuitSymbol(circuit, preferredName)

      // Deduplicate all Top-level resolved SSA values feeding this monitor module
      // Port layout: 0 = clock, 1 = fame_monitor_init_reset, [2 = disable_iff], leaf inputs..., outputs...
      val uniqueTopVals = mutable.ArrayBuffer.empty[(String, Value)]
      val ptrToPortIdx  = mutable.HashMap.empty[Long, Int]
      val hasGlobalDis  = explicitGlobalDisableOpt.isDefined
      val leafBaseIdx   = if hasGlobalDis then 3 else 2

      for cp <- cProps; (_, v) <- cp.leafValByKey.toVector.sortBy(_._1) do
        val ptr = MlirValue.ptr(v.segment).address
        if !ptrToPortIdx.contains(ptr) then
          val idx = leafBaseIdx + uniqueTopVals.size
          ptrToPortIdx(ptr) = idx
          uniqueTopVals += ((s"in_${uniqueTopVals.size}", v))

      val monFields = mutable.ArrayBuffer[(org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlBundleField, Location)](
        (bfApi.createFirrtlBundleField("clock", isFlip = true, clkType), loc),
        (bfApi.createFirrtlBundleField(LtlSynthesisPass.PortMonitorInitReset, isFlip = true, u1Type), loc)
      )
      if hasGlobalDis then monFields += ((bfApi.createFirrtlBundleField("disable_iff", isFlip = true, u1Type), loc))
      for (inName, inVal) <- uniqueTopVals do
        monFields += ((bfApi.createFirrtlBundleField(inName, isFlip = true, inVal.getType), loc))

      val outStartIdx = monFields.size
      val outDescs    = mutable.ArrayBuffer.empty[LtlMonitorOutputDesc]

      for (cp, localIdx) <- cProps.zipWithIndex do
        val outName = s"ev_${localIdx}_${cp.prop.label.replaceAll("[^A-Za-z0-9_]", "_")}"
        monFields += ((bfApi.createFirrtlBundleField(outName, isFlip = false, u1Type), loc))
        val eid     = nextEventId
        nextEventId += 1
        outDescs += LtlMonitorOutputDesc(
          eventId = eid,
          portName = outName,
          kind = cp.prop.kind,
          label = cp.prop.label,
          moduleName = cp.prop.moduleName,
          instancePath = cp.instancePath,
          clockDomain = rootClk,
          edge = edgeTag
        )

      val monMod = summon[ModuleApi].op(
        name = monModName,
        location = loc,
        firrtlConvention = FirrtlConvention.Scalarized,
        interface = monFields.toSeq,
        layers = Seq.empty
      )
      circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(monMod.operation)

      val mBody       = monMod.block
      val mNs         = ModuleNamespace.fromModule(monMod.operation)
      val mClk        = mBody.getArgument(0)
      val mInitAsyncR = FirrtlIrUtils.emitAsAsyncReset(mBody, mBody.getArgument(1), loc)
      val mGlobalDis  = if hasGlobalDis then Some(mBody.getArgument(2)) else None
      val one1        = FirrtlIrUtils.emitConstUInt(mBody, 1, 1, loc)

      for ((cp, desc), localIdx) <- cProps.zip(outDescs).zipWithIndex do
        val localLeafMap = cp.leafValByKey.map { case (k, topV) =>
          val argIdx = ptrToPortIdx(MlirValue.ptr(topV.segment).address)
          k -> mBody.getArgument(argIdx.toLong)
        }
        val memo         = mutable.HashMap.empty[MemoKey, Value]
        val summary      = mutable.ArrayBuffer.empty[String]
        val rawEnOpt     = cp.prop.enable match
          case PropEnable.Signal(k) => Some(localLeafMap(k))
          case PropEnable.Always    => None
          case PropEnable.Never     => None

        // Property-specific `disable iff`: ONLY from explicit `verif` enable operand (`!rawEn`) + optional explicit
        // `fame.disable_iff_port` (NEVER from enclosing `when` or heuristic module `reset`!)
        val propDisIff: Option[Value] = (mGlobalDis, rawEnOpt) match
          case (Some(g), Some(en)) =>
            Some(FirrtlIrUtils.emitOr(mBody, g, FirrtlIrUtils.emitNot(mBody, en, loc), loc))
          case (Some(g), None)     => Some(g)
          case (None, Some(en))    => Some(FirrtlIrUtils.emitNot(mBody, en, loc))
          case (None, None)        => None

        // Enclosing `when` start guard is a SAMPLED START CONDITION (matching CIRCT `ExpandWhens`), NOT `disable iff`!
        val hasWhenGuard = cp.prop.startGuardKey.isDefined
        val startGuard: Value = cp.prop.startGuardKey.map(localLeafMap).getOrElse(one1)
        val propClkCtx = ClockCtx(mClk, edge, mInitAsyncR, propDisIff)

        val outBit =
          if cp.prop.kind == "Cover" then
            synthCoverHit(
              mBody,
              mNs,
              startGuard,
              cp.prop.expr,
              localLeafMap,
              propClkCtx,
              loc,
              memo,
              summary,
              isGuarded = hasWhenGuard
            )
          else
            synthAssertFail(
              mBody,
              mNs,
              startGuard,
              cp.prop.expr,
              localLeafMap,
              propClkCtx,
              loc,
              memo,
              summary,
              isGuarded = hasWhenGuard
            )

        val outPort = mBody.getArgument((outStartIdx + localIdx).toLong)
        FirrtlIrUtils.emitConnect(mBody, outPort, outBit, loc)

        val mid = nextMonId
        nextMonId += 1
        newMonitors += FameLtlMonitorRecord(
          id = mid,
          moduleName = cp.prop.moduleName,
          instancePath = cp.instancePath,
          label = cp.prop.label,
          clockDomain = rootClk,
          opSummary = summary.distinct.mkString(","),
          kind = cp.prop.kind
        )
        newEvents += FameEventRecord(
          id = desc.eventId,
          kind = cp.prop.kind,
          moduleName = cp.prop.moduleName,
          instancePath = cp.instancePath,
          label = cp.prop.label,
          message = s"[${cp.prop.kind}:${cp.prop.label}] ${summary.distinct.mkString(",")}",
          clockDomain = rootClk
        )

      // Instantiate the external monitor in Top and connect clock, init reset, optional global disable, and probes
      val instName = topNs.newName(s"fame_ltl_mon_${rootClk}_$edgeTag")
      val monInst  = summon[InstanceApi].op(
        moduleName = monModName,
        instanceName = instName,
        nameKind = FirrtlNameKind.Interesting,
        location = loc,
        interface = monFields.map(_._1).toSeq,
        layers = Seq.empty
      )
      monInst.operation.setDiscardableAttributeByName(AttrLtlMonitorOutputs, write(outDescs.toVector).stringAttrGet)
      monInst.operation.setDiscardableAttributeByName(FameOm.AttrClockDomain, rootClk.stringAttrGet)
      topBody.appendOwnedOperation(monInst.operation)

      val topClkVal = topPortMap(rootClk)
      FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(0), topClkVal, loc)
      FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(1), topInitRstVal, loc)
      explicitGlobalDisableOpt.foreach(r => FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(2), r, loc))
      for ((_, topV), i) <- uniqueTopVals.zipWithIndex do
        val pIdx = leafBaseIdx + i
        FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(pIdx.toLong), topV, loc)

    // 5. Persist all LTL monitors & events into FAME OM
    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        dutName = dutRoot,
        ltlMonitors = snap.ltlMonitors ++ newMonitors.toVector,
        events = snap.events ++ newEvents.toVector
      )
    }
end LtlSynthesisPass

object LtlSynthesisPass:
  val AttrLtlMonitorOutputs:    String = "fame.ltl_monitor_outputs"
  val AttrMonitorInitResetPort: String = "fame.monitor_init_reset_port"
  val PortMonitorInitReset:     String = "fame_monitor_init_reset"
  val MaxUnrollBound:           Int    = 256

  final case class LtlMonitorOutputDesc(
    eventId:      Int,
    portName:     String,
    kind:         String,
    label:        String,
    moduleName:   String,
    instancePath: String,
    clockDomain:  String,
    edge:         String = "posedge")
      derives ReadWriter
end LtlSynthesisPass
