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
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, ModuleApi, given}
import org.llvm.mlir.MlirValue
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type, Value, given}
import upickle.default.{write, ReadWriter}

import java.lang.foreign.Arena

enum LtlAssumeMode:
  case Strip, SynthesizeAsAssert

/** Pure FAME-dedicated LTL / SVA External Hardware Monitor Synthesis Pass (`--fame-ltl-synthesis`).
  *
  * Modern CIRCT / Syntheke architecture:
  *   1. Does NOT strip or modify FIRRTL Layers (`firrtl.layerblock`s remain intact).
  *   2. Extracts all `firrtl.int.verif.{assert, cover, assume}` + `firrtl.int.ltl.*` properties OUT of the DUT into an
  *      external sibling monitor module (`FameLtlMonitor_<clk>`), accessing DUT internal signals strictly via
  *      layer-colored FIRRTL Probes (`!firrtl.probe<T, @Layer>`) resolved in the enclosing `Top` wrapper (Syntheke
  *      Observer pattern). DUT RTL remains 100% pure with zero LTL state registers inside DUT.
  *   3. Implements DAG memoization (shared sub-sequences deduplicated), SVA `disable iff` reset semantics, fixed-length
  *      `intersect` consistency checking, and configurable `assume` synthesis.
  *   4. Outputs raw 1-bit `fail` / `hit` monitor signals on `FameLtlMonitor_<clk>` and persists all semantic metadata
  *      (`@FameLtlMonitor` + `@FameEvent`) directly into FAME OM.
  */
final class LtlSynthesisPass(
  maxEventuallyCycles: Int = 64,
  assumeMode:          LtlAssumeMode = LtlAssumeMode.Strip,
  dutModuleName:       Option[String] = None)
    extends ZaoziFirrtlPass:
  val passName:        String = "FameLtlSynthesis"
  val passArgument:    String = "fame-ltl-synthesis"
  val passDescription: String =
    "Extract LTL/verif properties outside DUT via FIRRTL Probes into external hardware monitors and FAME OM"

  import LtlSynthesisPass.*

  /** Immutable snapshot of an LTL expression tree captured from DUT before erasing DUT ops. */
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
  private final case class ClockedUntil(lhs: LtlExpr, rhs: LtlExpr, edge: FirrtlEventControl) extends LtlExpr
  private final case class ClockedEventually(goal: LtlExpr, edge: FirrtlEventControl)         extends LtlExpr

  private final case class CapturedProp(
    moduleName:     String,
    kind:           String, // "LtlAssert" | "Cover" | "Assume"
    label:          String,
    localClockPort: String,
    localResetPort: Option[String],
    layerPath:      Vector[String],
    expr:           LtlExpr,
    enableLeafKey:  Option[Int],
    propIdx:        Int)

  private final case class LeafTag(
    propModule: String,
    leafKey:    Int)

  private final case class ClockCtx(clock: Value, edge: FirrtlEventControl, disableIff: Option[Value])

  private def readEdge(
    op: Operation
  )(
    using Arena
  ): FirrtlEventControl =
    FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("edge")) match
      case Some(1L) => FirrtlEventControl.AtNegEdge
      case _        => FirrtlEventControl.AtPosEdge

  private def readLongAttr(
    op:   Operation,
    name: String
  )(
    using Arena
  ): Option[Long] =
    FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName(name))

  private def bitWidthFor(maxVal: Long): Int =
    math.max(1, 64 - java.lang.Long.numberOfLeadingZeros(math.max(1L, maxVal)))

  /** Returns `Some(len)` if `e` has a known fixed cycle duration, or `None` if variable/unbounded. */
  private def fixedCycleLength(e: LtlExpr): Option[Int] = e match
    case LeafRef(_) | ConstBit(_) | LtlNot(_)               => Some(0)
    case ClockedAtom(inner, _)                              => fixedCycleLength(inner)
    case ClockedDelay(inner, d, Some(0), _)                 => fixedCycleLength(inner).map(_ + d)
    case ClockedDelay(_, _, _, _)                           => None
    case LtlConcat(args)                                    =>
      args.foldLeft(Option(0))((acc, a) => for x <- acc; y <- fixedCycleLength(a) yield x + y)
    case ClockedRepeat(inner, base, Some(0), _) if base > 0 =>
      fixedCycleLength(inner).map(l => l * base + (base - 1))
    case LtlAnd(args)                                       =>
      val lens = args.map(fixedCycleLength)
      if lens.forall(_.isDefined) && lens.distinct.size == 1 then lens.head else None
    case LtlIntersect(args)                                 =>
      val lens = args.map(fixedCycleLength)
      if lens.forall(_.isDefined) && lens.distinct.size == 1 then lens.head else None
    case _                                                  => None

  /** Ensures the DUT sits strictly below an enclosing `Top` wrapper so external sibling monitors can live outside DUT.
    */
  private def ensureEnclosingTop(
    circuit: Operation,
    dutName: String
  )(
    using Arena,
    Context
  ): (Operation, String) =
    val graph = InstanceGraph.build(circuit)
    if dutName != graph.topName then (graph.moduleByName(graph.topName), dutName)
    else
      val origTop  = graph.moduleByName(graph.topName)
      val origName = graph.topName
      val innerDut = s"${origName}_dut"
      val loc      = FirrtlIrUtils.unknownLoc
      val ports    = FirrtlIrUtils.readPorts(origTop)
      val origLay  = origTop.getInherentAttributeByName("layers")

      origTop.setInherentAttributeByName("sym_name", innerDut.stringAttrGet)

      val bfApi  = summon[FirrtlBundleFieldApi]
      val fields =
        ports.map(p => (bfApi.createFirrtlBundleField(p.name, p.direction == FirrtlDirection.In, p.tpe), loc))
      val newTop = summon[ModuleApi].op(
        name = origName,
        location = loc,
        firrtlConvention = FirrtlConvention.Scalarized,
        interface = fields,
        layers = Seq.empty
      )
      if !origLay.isNull then newTop.operation.setInherentAttributeByName("layers", origLay)
      circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(newTop.operation)

      val body    = newTop.block
      val dutInst = summon[InstanceApi].op(
        moduleName = innerDut,
        instanceName = "dut",
        nameKind = FirrtlNameKind.Interesting,
        location = loc,
        interface = fields.map(_._1),
        layers = Seq.empty
      )
      if !origLay.isNull then dutInst.operation.setInherentAttributeByName("layers", origLay)
      body.appendOwnedOperation(dutInst.operation)

      for p <- ports do
        val topArg  = body.getArgument(p.index.toLong)
        val instRes = dutInst.operation.getResult(p.index.toLong)
        if p.direction == FirrtlDirection.In then FirrtlIrUtils.emitConnect(body, instRes, topArg, loc)
        else FirrtlIrUtils.emitConnect(body, topArg, instRes, loc)

      FameOm.updateCircuit(circuit)(_.copy(topName = origName, dutName = innerDut))
      (newTop.operation, innerDut)

  /** Emits a 1-bit register initialized to `initBit` (reset on `disableIff` when present). */
  private def emitBitReg(
    block:   Block,
    ns:      ModuleNamespace,
    hint:    String,
    clk:     ClockCtx,
    initBit: Int,
    loc:     Location
  )(
    using Arena,
    Context
  ): Value =
    val u1 = 1.getUInt
    clk.disableIff match
      case Some(rst) =>
        val initV = FirrtlIrUtils.emitConstUInt(block, 1, initBit, loc)
        FirrtlIrUtils.emitRegReset(block, ns.newName(hint), u1, clk.clock, rst, initV, clk.edge, loc)
      case None      =>
        FirrtlIrUtils.emitReg(block, ns.newName(hint), u1, clk.clock, clk.edge, loc)

  private def emitCounterReg(
    block: Block,
    ns:    ModuleNamespace,
    hint:  String,
    width: Int,
    clk:   ClockCtx,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val wt = width.getUInt
    clk.disableIff match
      case Some(rst) =>
        val z = FirrtlIrUtils.emitConstUInt(block, width, 0, loc)
        FirrtlIrUtils.emitRegReset(block, ns.newName(hint), wt, clk.clock, rst, z, clk.edge, loc)
      case None      =>
        FirrtlIrUtils.emitReg(block, ns.newName(hint), wt, clk.clock, clk.edge, loc)

  private def emitShiftChain(
    block:  Block,
    ns:     ModuleNamespace,
    hint:   String,
    in:     Value,
    cycles: Int,
    clk:    ClockCtx,
    loc:    Location
  )(
    using Arena,
    Context
  ): Vector[Value] =
    val taps = mutable.ArrayBuffer(in)
    var cur  = in
    for i <- 1 to cycles do
      val r = emitBitReg(block, ns, s"${hint}_d$i", clk, 0, loc)
      FirrtlIrUtils.emitConnect(block, r, cur, loc)
      taps += r
      cur = r
    taps.toVector

  private def synthMatch(
    block:    Block,
    ns:       ModuleNamespace,
    expr:     LtlExpr,
    leafVals: Map[Int, Value],
    clk:      ClockCtx,
    loc:      Location,
    memo:     mutable.HashMap[(LtlExpr, FirrtlEventControl), Value],
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    memo.getOrElseUpdate(
      (expr, clk.edge),
      expr match
        case LeafRef(k)  => leafVals(k)
        case ConstBit(b) => FirrtlIrUtils.emitConstUInt(block, 1, b, loc)

        case ClockedAtom(inner, edge) =>
          summary += "atom"
          synthMatch(block, ns, inner, leafVals, clk.copy(edge = edge), loc, memo, summary)

        case LtlAnd(args) =>
          summary += "and"
          val ts = args.map(synthMatch(block, ns, _, leafVals, clk, loc, memo, summary))
          FirrtlIrUtils.emitAndAll(block, ts, loc)

        case LtlIntersect(args) =>
          // Validate equal fixed duration for multi-cycle intersect to prevent silent mis-synthesis
          val fixedLens = args.map(fixedCycleLength)
          if fixedLens.forall(_.isDefined) && fixedLens.distinct.size > 1 then
            throw new IllegalStateException(
              s"LtlSynthesisPass: ltl.intersect operands have unequal fixed cycle durations (${fixedLens.flatten.mkString(", ")})"
            )
          summary += "intersect"
          val ts        = args.map(synthMatch(block, ns, _, leafVals, clk, loc, memo, summary))
          FirrtlIrUtils.emitAndAll(block, ts, loc)

        case LtlOr(args) =>
          summary += "or"
          val ts = args.map(synthMatch(block, ns, _, leafVals, clk, loc, memo, summary))
          FirrtlIrUtils.emitOrAll(block, ts, loc)

        case LtlNot(inner) =>
          summary += "not"
          FirrtlIrUtils.emitNot(block, synthMatch(block, ns, inner, leafVals, clk, loc, memo, summary), loc)

        case ClockedDelay(inner, delay, length, edge) =>
          val subClk = clk.copy(edge = edge)
          summary += s"delay($delay,${length.getOrElse("$")})"
          val x      = synthMatch(block, ns, inner, leafVals, subClk, loc, memo, summary)
          length match
            case Some(0) => emitShiftChain(block, ns, "ltl_del", x, delay, subClk, loc).last
            case Some(l) =>
              val taps = emitShiftChain(block, ns, "ltl_delw", x, delay + l, subClk, loc)
              FirrtlIrUtils.emitOrAll(block, taps.slice(delay, delay + l + 1), loc)
            case None    =>
              val delayed = emitShiftChain(block, ns, "ltl_delu", x, delay, subClk, loc).last
              val seen    = emitBitReg(block, ns, "ltl_del_seen", subClk, 0, loc)
              val next    = FirrtlIrUtils.emitOr(block, seen, delayed, loc)
              FirrtlIrUtils.emitConnect(block, seen, next, loc)
              next

        case LtlConcat(args) =>
          summary += "concat"
          if args.isEmpty then FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
          else
            var acc = synthMatch(block, ns, args.head, leafVals, clk, loc, memo, summary)
            for rhs <- args.tail do
              rhs match
                case ClockedDelay(inner, d, lOpt, edge) =>
                  val subClk     = clk.copy(edge = edge)
                  val bodyV      = synthMatch(block, ns, inner, leafVals, subClk, loc, memo, summary)
                  val shiftedAcc = lOpt match
                    case Some(0) => emitShiftChain(block, ns, "ltl_cat", acc, d, subClk, loc).last
                    case Some(l) =>
                      val taps = emitShiftChain(block, ns, "ltl_catw", acc, d + l, subClk, loc)
                      FirrtlIrUtils.emitOrAll(block, taps.slice(d, d + l + 1), loc)
                    case None    =>
                      val del  = emitShiftChain(block, ns, "ltl_catu", acc, d, subClk, loc).last
                      val seen = emitBitReg(block, ns, "ltl_cat_seen", subClk, 0, loc)
                      val nxt  = FirrtlIrUtils.emitOr(block, seen, del, loc)
                      FirrtlIrUtils.emitConnect(block, seen, nxt, loc)
                      nxt
                  acc = FirrtlIrUtils.emitAnd(block, shiftedAcc, bodyV, loc)
                case other                              =>
                  val bodyV = synthMatch(block, ns, other, leafVals, clk, loc, memo, summary)
                  acc = FirrtlIrUtils.emitAnd(block, acc, bodyV, loc)
            acc

        case ClockedRepeat(inner, base, more, edge) =>
          val subClk = clk.copy(edge = edge)
          summary += s"repeat($base,${more.getOrElse("$")})"
          val x      = synthMatch(block, ns, inner, leafVals, subClk, loc, memo, summary)
          if base == 0 && more.isEmpty then FirrtlIrUtils.emitConstUInt(block, 1, 1, loc)
          else if base == 1 && more.contains(0) then x
          else
            val maxCnt = math.max(1, base + more.getOrElse(0))
            val w      = bitWidthFor(maxCnt.toLong + 1L)
            val cnt    = emitCounterReg(block, ns, "ltl_rep_cnt", w, subClk, loc)
            val zero   = FirrtlIrUtils.emitConstUInt(block, w, 0, loc)
            val one    = FirrtlIrUtils.emitConstUInt(block, w, 1, loc)
            val satLim = FirrtlIrUtils.emitConstUInt(block, w, maxCnt, loc)
            val incRaw = FirrtlIrUtils.emitAdd(block, cnt, one, loc)
            val incW   = FirrtlIrUtils.emitBits(block, incRaw, w - 1, 0, loc)
            val atSat  = FirrtlIrUtils.emitGeq(block, cnt, satLim, loc)
            val satInc = FirrtlIrUtils.emitMux(block, atSat, satLim, incW, loc)
            val nextC  = FirrtlIrUtils.emitMux(block, x, satInc, zero, loc)
            FirrtlIrUtils.emitConnect(block, cnt, nextC, loc)
            val geBase =
              if base <= 1 then x
              else
                val bm1 = FirrtlIrUtils.emitConstUInt(block, w, base - 1, loc)
                FirrtlIrUtils.emitAnd(block, x, FirrtlIrUtils.emitGeq(block, cnt, bm1, loc), loc)
            more match
              case Some(m) =>
                val hiC = FirrtlIrUtils.emitConstUInt(block, w, base + m, loc)
                FirrtlIrUtils.emitAnd(block, geBase, FirrtlIrUtils.emitLt(block, cnt, hiC, loc), loc)
              case None    => geBase

        case ClockedGotoRepeat(inner, base, more, edge) =>
          synthOccurrenceRepeat(
            block,
            ns,
            inner,
            base,
            more,
            isGoto = true,
            leafVals,
            clk.copy(edge = edge),
            loc,
            memo,
            summary
          )

        case ClockedNonConsecRepeat(inner, base, more, edge) =>
          synthOccurrenceRepeat(
            block,
            ns,
            inner,
            base,
            more,
            isGoto = false,
            leafVals,
            clk.copy(edge = edge),
            loc,
            memo,
            summary
          )

        case other =>
          throw new IllegalStateException(s"LtlSynthesisPass: unsupported sequence expression in match context: $other")
    )

  private def synthOccurrenceRepeat(
    block:    Block,
    ns:       ModuleNamespace,
    inner:    LtlExpr,
    base:     Int,
    more:     Option[Int],
    isGoto:   Boolean,
    leafVals: Map[Int, Value],
    subClk:   ClockCtx,
    loc:      Location,
    memo:     mutable.HashMap[(LtlExpr, FirrtlEventControl), Value],
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    summary += s"${if isGoto then "goto" else "nonconsec"}($base,${more.getOrElse("$")})"
    val x      = synthMatch(block, ns, inner, leafVals, subClk, loc, memo, summary)
    val maxCnt = math.max(1, base + more.getOrElse(0))
    val w      = bitWidthFor(maxCnt.toLong + 1L)
    val cnt    = emitCounterReg(block, ns, "ltl_occ_cnt", w, subClk, loc)
    val one    = FirrtlIrUtils.emitConstUInt(block, w, 1, loc)
    val satLim = FirrtlIrUtils.emitConstUInt(block, w, maxCnt + 1, loc)
    val incRaw = FirrtlIrUtils.emitAdd(block, cnt, one, loc)
    val incW   = FirrtlIrUtils.emitBits(block, incRaw, w - 1, 0, loc)
    val atSat  = FirrtlIrUtils.emitGeq(block, cnt, satLim, loc)
    val satInc = FirrtlIrUtils.emitMux(block, atSat, satLim, incW, loc)
    val nextC  = FirrtlIrUtils.emitMux(block, x, satInc, cnt, loc)
    FirrtlIrUtils.emitConnect(block, cnt, nextC, loc)
    val loC    = FirrtlIrUtils.emitConstUInt(block, w, base, loc)
    val geLo   = FirrtlIrUtils.emitGeq(block, nextC, loC, loc)
    val inRng  = more match
      case Some(m) =>
        val hiC = FirrtlIrUtils.emitConstUInt(block, w, base + m + 1, loc)
        FirrtlIrUtils.emitAnd(block, geLo, FirrtlIrUtils.emitLt(block, nextC, hiC, loc), loc)
      case None    => geLo
    if isGoto then FirrtlIrUtils.emitAnd(block, x, inRng, loc) else inRng

  private def synthPropertyFail(
    block:    Block,
    ns:       ModuleNamespace,
    trigger:  Value,
    prop:     LtlExpr,
    leafVals: Map[Int, Value],
    clk:      ClockCtx,
    loc:      Location,
    memo:     mutable.HashMap[(LtlExpr, FirrtlEventControl), Value],
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    prop match
      case ClockedUntil(lhs, ConstBit(0), edge) =>
        summary += "always"
        val subClk = clk.copy(edge = edge)
        val active = emitBitReg(block, ns, "ltl_always_act", subClk, 0, loc)
        val effTrg = FirrtlIrUtils.emitOr(block, active, trigger, loc)
        FirrtlIrUtils.emitConnect(block, active, effTrg, loc)
        synthPropertyFail(block, ns, effTrg, lhs, leafVals, subClk, loc, memo, summary)

      case ClockedUntil(lhs, rhs, edge) =>
        summary += "until"
        val subClk  = clk.copy(edge = edge)
        val rhsM    = synthMatch(block, ns, rhs, leafVals, subClk, loc, memo, summary)
        val pending = emitBitReg(block, ns, "ltl_until_pend", subClk, 0, loc)
        val armed   = FirrtlIrUtils.emitOr(block, pending, trigger, loc)
        val notDone = FirrtlIrUtils.emitNot(block, rhsM, loc)
        val checkEn = FirrtlIrUtils.emitAnd(block, armed, notDone, loc)
        FirrtlIrUtils.emitConnect(block, pending, checkEn, loc)
        synthPropertyFail(block, ns, checkEn, lhs, leafVals, subClk, loc, memo, summary)

      case LtlImplication(ante, cons) =>
        summary += "implication"
        val antM  = synthMatch(block, ns, ante, leafVals, clk, loc, memo, summary)
        val subTr = FirrtlIrUtils.emitAnd(block, trigger, antM, loc)
        synthPropertyFail(block, ns, subTr, cons, leafVals, clk, loc, memo, summary)

      case ClockedDelay(bodyP, d, lOpt, edge) =>
        val subClk = clk.copy(edge = edge)
        lOpt match
          case Some(0) =>
            summary += s"prop_delay($d)"
            val delayedTrg = emitShiftChain(block, ns, "ltl_pdel", trigger, d, subClk, loc).last
            synthPropertyFail(block, ns, delayedTrg, bodyP, leafVals, subClk, loc, memo, summary)
          case Some(l) =>
            summary += s"prop_window($d,${d + l})"
            val bodyOk = synthMatch(block, ns, bodyP, leafVals, subClk, loc, memo, summary)
            val notOk  = FirrtlIrUtils.emitNot(block, bodyOk, loc)
            val pre    = emitShiftChain(block, ns, "ltl_pwin_pre", trigger, d, subClk, loc).last
            var curObl = pre
            for step <- 1 to l do
              val survived = FirrtlIrUtils.emitAnd(block, curObl, notOk, loc)
              val r        = emitBitReg(block, ns, s"ltl_pwin_o$step", subClk, 0, loc)
              FirrtlIrUtils.emitConnect(block, r, survived, loc)
              curObl = r
            FirrtlIrUtils.emitAnd(block, curObl, notOk, loc)
          case None    =>
            summary += s"prop_delay_unbounded($d)"
            val delayedTrg = emitShiftChain(block, ns, "ltl_pdelu", trigger, d, subClk, loc).last
            emitBoundedEventuallyFail(block, ns, delayedTrg, bodyP, leafVals, subClk, loc, memo, summary)

      case LtlConcat(args) =>
        summary += "prop_concat"
        if args.isEmpty then FirrtlIrUtils.emitConstUInt(block, 1, 0, loc)
        else
          val fails  = mutable.ArrayBuffer.empty[Value]
          var curTrg = trigger
          for (elem, idx) <- args.zipWithIndex do
            elem match
              case ClockedDelay(bodyP, d, Some(0), edge) =>
                val subClk = clk.copy(edge = edge)
                curTrg = emitShiftChain(block, ns, "ltl_pcat", curTrg, d, subClk, loc).last
                fails += synthPropertyFail(block, ns, curTrg, bodyP, leafVals, subClk, loc, memo, summary)
              case ClockedDelay(bodyP, d, Some(l), edge) =>
                val subClk = clk.copy(edge = edge)
                fails += synthPropertyFail(block, ns, curTrg, elem, leafVals, subClk, loc, memo, summary)
                if idx + 1 < args.size then
                  val taps   = emitShiftChain(block, ns, "ltl_pcatw", curTrg, d + l, subClk, loc)
                  val winTrg = FirrtlIrUtils.emitOrAll(block, taps.slice(d, d + l + 1), loc)
                  curTrg = FirrtlIrUtils.emitAnd(
                    block,
                    winTrg,
                    synthMatch(block, ns, bodyP, leafVals, subClk, loc, memo, summary),
                    loc
                  )
              case ClockedDelay(bodyP, d, None, edge)    =>
                val subClk = clk.copy(edge = edge)
                fails += synthPropertyFail(block, ns, curTrg, elem, leafVals, subClk, loc, memo, summary)
                if idx + 1 < args.size then
                  val del  = emitShiftChain(block, ns, "ltl_pcatu", curTrg, d, subClk, loc).last
                  val seen = emitBitReg(block, ns, "ltl_pcat_seen", subClk, 0, loc)
                  val nxt  = FirrtlIrUtils.emitOr(block, seen, del, loc)
                  FirrtlIrUtils.emitConnect(block, seen, nxt, loc)
                  curTrg = FirrtlIrUtils.emitAnd(
                    block,
                    nxt,
                    synthMatch(block, ns, bodyP, leafVals, subClk, loc, memo, summary),
                    loc
                  )
              case other                                 =>
                fails += synthPropertyFail(block, ns, curTrg, other, leafVals, clk, loc, memo, summary)
          FirrtlIrUtils.emitOrAll(block, fails.toSeq, loc)

      case ClockedEventually(goal, edge) =>
        emitBoundedEventuallyFail(block, ns, trigger, goal, leafVals, clk.copy(edge = edge), loc, memo, summary)

      case LtlAnd(args) =>
        summary += "prop_and"
        val fs = args.map(synthPropertyFail(block, ns, trigger, _, leafVals, clk, loc, memo, summary))
        FirrtlIrUtils.emitOrAll(block, fs, loc)

      case LtlOr(args) =>
        summary += "prop_or"
        val oks = args.map(synthMatch(block, ns, _, leafVals, clk, loc, memo, summary))
        FirrtlIrUtils.emitAnd(
          block,
          trigger,
          FirrtlIrUtils.emitNot(block, FirrtlIrUtils.emitOrAll(block, oks, loc), loc),
          loc
        )

      case LtlNot(inner) =>
        summary += "prop_not"
        FirrtlIrUtils.emitAnd(block, trigger, synthMatch(block, ns, inner, leafVals, clk, loc, memo, summary), loc)

      case ClockedAtom(inner, edge) =>
        synthPropertyFail(block, ns, trigger, inner, leafVals, clk.copy(edge = edge), loc, memo, summary)

      case other =>
        val ok = synthMatch(block, ns, other, leafVals, clk, loc, memo, summary)
        FirrtlIrUtils.emitAnd(block, trigger, FirrtlIrUtils.emitNot(block, ok, loc), loc)

  private def emitBoundedEventuallyFail(
    block:    Block,
    ns:       ModuleNamespace,
    trigger:  Value,
    goal:     LtlExpr,
    leafVals: Map[Int, Value],
    clk:      ClockCtx,
    loc:      Location,
    memo:     mutable.HashMap[(LtlExpr, FirrtlEventControl), Value],
    summary:  mutable.ArrayBuffer[String]
  )(
    using Arena,
    Context
  ): Value =
    summary += s"eventually(<=$maxEventuallyCycles)"
    val goalOk  = synthMatch(block, ns, goal, leafVals, clk, loc, memo, summary)
    val notGoal = FirrtlIrUtils.emitNot(block, goalOk, loc)
    val w       = bitWidthFor(maxEventuallyCycles.toLong + 1L)
    val wdCnt   = emitCounterReg(block, ns, "ltl_ev_wd", w, clk, loc)
    val active  = emitBitReg(block, ns, "ltl_ev_act", clk, 0, loc)
    val zeroW   = FirrtlIrUtils.emitConstUInt(block, w, 0, loc)
    val oneW    = FirrtlIrUtils.emitConstUInt(block, w, 1, loc)
    val maxW    = FirrtlIrUtils.emitConstUInt(block, w, maxEventuallyCycles, loc)
    val armed   = FirrtlIrUtils.emitAnd(block, FirrtlIrUtils.emitOr(block, active, trigger, loc), notGoal, loc)
    val incRaw  = FirrtlIrUtils.emitAdd(block, wdCnt, oneW, loc)
    val incW    = FirrtlIrUtils.emitBits(block, incRaw, w - 1, 0, loc)
    val expired = FirrtlIrUtils.emitAnd(block, armed, FirrtlIrUtils.emitGeq(block, wdCnt, maxW, loc), loc)
    val nextAct = FirrtlIrUtils.emitMux(block, expired, FirrtlIrUtils.emitConstUInt(block, 1, 0, loc), armed, loc)
    val nextCnt = FirrtlIrUtils.emitMux(block, nextAct, incW, zeroW, loc)
    FirrtlIrUtils.emitConnect(block, active, nextAct, loc)
    FirrtlIrUtils.emitConnect(block, wdCnt, nextCnt, loc)
    expired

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

    // Quick scan: skip wrapping if no firrtl.int.verif.* ops exist in the DUT subtree
    val hasAnyVerif = initGraph.subtreePostorderModules(initDut).exists { m =>
      FirrtlIrUtils.walkPreOrder(m).exists { op =>
        op.getName.str match
          case "firrtl.int.verif.assert" | "firrtl.int.verif.cover" | "firrtl.int.verif.assume" => true
          case _                                                                                => false
      }
    }
    if !hasAnyVerif then return

    // 1. Ensure DUT sits beneath an enclosing Top wrapper so monitors live strictly OUTSIDE DUT
    val (topOp, dutRoot) = ensureEnclosingTop(circuit, initDut)
    val graph            = InstanceGraph.build(circuit)
    val dutMods          = graph.subtreePostorderModules(dutRoot)

    // 2. Capture all LTL/verif properties & collect their leaf hardware signals inside DUT (without modifying Layers)
    val capturedProps = mutable.ArrayBuffer.empty[CapturedProp]
    val probeSources  = mutable.ArrayBuffer.empty[ProbeSource[LeafTag]]
    val opsToErase    = mutable.ArrayBuffer.empty[(Operation, Vector[Operation])]
    var nextLeafKey   = 0
    var nextPropIdx   = 0

    for modOp <- dutMods do
      val mName    = FirrtlIrUtils.moduleName(modOp)
      val ports    = FirrtlIrUtils.readPorts(modOp)
      val defClk   = ports.find(_.tpe.isClock).map(_.name).getOrElse("clock")
      val defRst   = ports
        .find(p =>
          p.tpe.isReset || p.tpe.isAsyncReset || (p.tpe.isUInt && p.tpe.getBitWidth(true) == 1L && p.name.toLowerCase
            .contains("reset"))
        )
        .map(_.name)
      val verifOps = mutable.ArrayBuffer.empty[Operation]
      val ltlOps   = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPostOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.int.verif.assert" | "firrtl.int.verif.cover" | "firrtl.int.verif.assume" => verifOps += op
          case n if n.startsWith("firrtl.int.ltl.")                                             => ltlOps += op
          case _                                                                                => ()
      }

      if verifOps.nonEmpty then
        // Deduplicate probed leaf values per (ValuePtr, layerPath) inside this module
        val leafKeyByPtr = mutable.HashMap.empty[(Long, Vector[String]), Int]

        def registerLeaf(v: Value, blk: Block, lPath: Vector[String], clkName: String): LtlExpr =
          if v.isOpResult && v.opResultGetOwner.getName.str == "firrtl.constant" then
            val iv = FirrtlIrUtils.readIntegerAttr(v.opResultGetOwner.getInherentAttributeByName("value")).getOrElse(0L)
            ConstBit(if iv == 0L then 0 else 1)
          else
            val ptr = MlirValue.ptr(v.segment).address
            val k   = leafKeyByPtr.getOrElseUpdate(
              (ptr, lPath), {
                val id = nextLeafKey
                nextLeafKey += 1
                probeSources += ProbeSource(
                  moduleName = mName,
                  signal = v,
                  defineBlock = blk,
                  layerPath = lPath,
                  localClockPort = clkName,
                  suggestedName = s"ltl_leaf_$id",
                  tag = LeafTag(mName, id)
                )
                id
              }
            )
            LeafRef(k)

        def captureExpr(v: Value, blk: Block, lPath: Vector[String], clkRef: mutable.ArrayBuffer[String]): LtlExpr =
          if !v.isOpResult then registerLeaf(v, blk, lPath, clkRef.headOption.getOrElse(defClk))
          else
            val op = v.opResultGetOwner
            op.getName.str match
              case "firrtl.constant"                               =>
                val iv = FirrtlIrUtils.readIntegerAttr(op.getInherentAttributeByName("value")).getOrElse(0L)
                ConstBit(if iv == 0L then 0 else 1)
              case "firrtl.int.ltl.clocked_atom"                   =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedAtom(captureExpr(op.getOperand(0), blk, lPath, clkRef), readEdge(op))
              case "firrtl.int.ltl.and"                            =>
                LtlAnd(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), blk, lPath, clkRef)
                  )
                )
              case "firrtl.int.ltl.intersect"                      =>
                LtlIntersect(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), blk, lPath, clkRef)
                  )
                )
              case "firrtl.int.ltl.or"                             =>
                LtlOr(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), blk, lPath, clkRef)
                  )
                )
              case "firrtl.int.ltl.not"                            =>
                LtlNot(captureExpr(op.getOperand(0), blk, lPath, clkRef))
              case "firrtl.int.ltl.clocked_delay"                  =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedDelay(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  readLongAttr(op, "delay").getOrElse(0L).toInt,
                  readLongAttr(op, "length").map(_.toInt),
                  readEdge(op)
                )
              case "firrtl.int.ltl.concat"                         =>
                LtlConcat(
                  Vector.tabulate(op.getNumOperands.toInt)(i =>
                    captureExpr(op.getOperand(i.toLong), blk, lPath, clkRef)
                  )
                )
              case "firrtl.int.ltl.clocked_repeat"                 =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedRepeat(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  readLongAttr(op, "base").getOrElse(1L).toInt,
                  readLongAttr(op, "more").map(_.toInt),
                  readEdge(op)
                )
              case "firrtl.int.ltl.clocked_goto_repeat"            =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedGotoRepeat(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  readLongAttr(op, "base").getOrElse(1L).toInt,
                  readLongAttr(op, "more").map(_.toInt),
                  readEdge(op)
                )
              case "firrtl.int.ltl.clocked_non_consecutive_repeat" =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedNonConsecRepeat(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  readLongAttr(op, "base").getOrElse(1L).toInt,
                  readLongAttr(op, "more").map(_.toInt),
                  readEdge(op)
                )
              case "firrtl.int.ltl.implication"                    =>
                LtlImplication(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  captureExpr(op.getOperand(1), blk, lPath, clkRef)
                )
              case "firrtl.int.ltl.clocked_until"                  =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedUntil(
                  captureExpr(op.getOperand(0), blk, lPath, clkRef),
                  captureExpr(op.getOperand(2), blk, lPath, clkRef),
                  readEdge(op)
                )
              case "firrtl.int.ltl.clocked_eventually"             =>
                FirrtlIrUtils
                  .traceLocalClockPortName(modOp, op.getOperand(1))
                  .foreach(c => if clkRef.isEmpty then clkRef += c)
                ClockedEventually(captureExpr(op.getOperand(0), blk, lPath, clkRef), readEdge(op))
              case _                                               =>
                registerLeaf(v, blk, lPath, clkRef.headOption.getOrElse(defClk))

        for vop <- verifOps do
          val opName  = vop.getName.str
          val kindOpt = opName match
            case "firrtl.int.verif.assert" => Some("LtlAssert")
            case "firrtl.int.verif.cover"  => Some("Cover")
            case "firrtl.int.verif.assume" =>
              if assumeMode == LtlAssumeMode.SynthesizeAsAssert then Some("Assume") else None
            case _                         => None

          kindOpt.foreach { kind =>
            val lPath   = FirrtlIrUtils.enclosingLayerPath(vop)
            val defBlk  = vop.getBlock
            val lblAttr = vop.getInherentAttributeByName("label")
            val label   =
              if !lblAttr.isNull && lblAttr.isString && lblAttr.stringAttrGetValue.nonEmpty then
                lblAttr.stringAttrGetValue
              else s"ltl_prop_$nextPropIdx"
            val clkBuf  = mutable.ArrayBuffer.empty[String]
            val expr    = captureExpr(vop.getOperand(0), defBlk, lPath, clkBuf)
            val clkName = clkBuf.headOption.getOrElse(defClk)
            val enKey   =
              if vop.getNumOperands >= 2 then
                registerLeaf(vop.getOperand(1), defBlk, lPath, clkName) match
                  case LeafRef(k) => Some(k)
                  case _          => None
              else None
            capturedProps += CapturedProp(mName, kind, label, clkName, defRst, lPath, expr, enKey, nextPropIdx)
            nextPropIdx += 1
          }

        opsToErase += ((modOp, (verifOps ++ ltlOps.reverse).toVector))

    // 3. Expose all leaf signals strictly via FIRRTL Probes up to Top and resolve them in Top (Syntheke Observer pattern)
    val resolvedLeaves = ProbeWiringHelper.exposeAndResolveInTop(circuit, probeSources.toSeq, "_fame_ltl_p_")

    // Remove verif/ltl ops from DUT (leaving layerblocks intact!)
    for (_, ops) <- opsToErase do
      for op <- ops do
        if !op.isNull then
          op.removeFromParent()
          op.destroy()

    if capturedProps.isEmpty then return

    // Group resolved leaf signals by (instancePath, rootClockPort) so multi-instance DUTs each get exact monitors
    val leavesByInst = resolvedLeaves.groupBy(r => (r.sourceModule, r.instancePath, r.rootClockPort))
    val topBody      = FirrtlIrUtils.moduleBody(topOp)
    val topPorts     = FirrtlIrUtils.readPorts(topOp)
    val topPortMap   = topPorts.map(p => p.name -> topBody.getArgument(p.index.toLong)).toMap
    val topNs        = ModuleNamespace.fromModule(topOp)
    val loc          = FirrtlIrUtils.unknownLoc
    val clkType      = summon[FirrtlTypeApi].getClock
    val u1Type       = 1.getUInt

    // Find Top's disable_iff reset port (explicit fame.disable_iff_port attr, or first 1-bit reset port)
    val disableIffPortVal: Option[Value] =
      val attr = circuit.getDiscardableAttributeByName(FameOm.AttrDisableIffPort)
      if !attr.isNull && attr.isString then topPortMap.get(attr.stringAttrGetValue)
      else
        topPorts
          .find(p =>
            p.tpe.isReset || p.tpe.isAsyncReset || (p.tpe.isUInt && p.tpe.getBitWidth(true) == 1L && p.name.toLowerCase
              .contains("reset"))
          )
          .map(p => topBody.getArgument(p.index.toLong))

    // Group concrete properties by rootClockPort
    final case class ConcreteProp(
      prop:         CapturedProp,
      instancePath: String,
      rootClock:    String,
      leafValByKey: Map[Int, Value])
    val concreteByClock = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[ConcreteProp]]
    val propsByMod      = capturedProps.groupBy(_.moduleName)

    for ((srcMod, instPath, rootClk), leaves) <- leavesByInst.toVector.sortBy(_._1) do
      val leafMap = leaves.map(r => r.tag.leafKey -> r.resolvedValue).toMap
      for prop <- propsByMod.getOrElse(srcMod, Vector.empty) do
        concreteByClock
          .getOrElseUpdate(rootClk, mutable.ArrayBuffer.empty) += ConcreteProp(prop, instPath, rootClk, leafMap)

    // Also include constant-only properties (zero leaf signals) on the top default clock
    val defTopClk = topPorts.find(_.tpe.isClock).map(_.name).getOrElse("clock")
    for prop <- capturedProps if !concreteByClock.values.exists(_.exists(_.prop.propIdx == prop.propIdx)) do
      concreteByClock.getOrElseUpdate(defTopClk, mutable.ArrayBuffer.empty) += ConcreteProp(
        prop,
        prop.moduleName,
        defTopClk,
        Map.empty
      )

    val existingOm  = FameOm.readFromCircuit(circuit)
    var nextMonId   = existingOm.ltlMonitors.size
    var nextEventId = existingOm.events.size
    val newMonitors = mutable.ArrayBuffer.empty[FameLtlMonitorRecord]
    val newEvents   = mutable.ArrayBuffer.empty[FameEventRecord]
    val bfApi       = summon[FirrtlBundleFieldApi]

    // 4. For each target clock domain, create ONE external sibling module `FameLtlMonitor_<clk>` outside DUT!
    for (rootClk, cProps) <- concreteByClock do
      val monModName    = s"FameLtlMonitor_$rootClk"
      // Deduplicate all Top-level resolved SSA values feeding this monitor module
      val uniqueTopVals = mutable.ArrayBuffer.empty[(String, Value)]
      val ptrToPortIdx  = mutable.HashMap.empty[Long, Int]
      val hasReset      = disableIffPortVal.isDefined

      for cp <- cProps; (_, v) <- cp.leafValByKey.toVector.sortBy(_._1) do
        val ptr = MlirValue.ptr(v.segment).address
        if !ptrToPortIdx.contains(ptr) then
          val idx = (if hasReset then 2 else 1) + uniqueTopVals.size
          ptrToPortIdx(ptr) = idx
          uniqueTopVals += ((s"in_${uniqueTopVals.size}", v))

      val monFields = mutable.ArrayBuffer[(org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlBundleField, Location)](
        (bfApi.createFirrtlBundleField("clock", isFlip = true, clkType), loc)
      )
      if hasReset then monFields += ((bfApi.createFirrtlBundleField("disable_iff", isFlip = true, u1Type), loc))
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
          clockDomain = rootClk
        )

      val monMod = summon[ModuleApi].op(
        name = monModName,
        location = loc,
        firrtlConvention = FirrtlConvention.Scalarized,
        interface = monFields.toSeq,
        layers = Seq.empty
      )
      circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(monMod.operation)

      val mBody   = monMod.block
      val mNs     = ModuleNamespace.fromModule(monMod.operation)
      val mClk    = mBody.getArgument(0)
      val mDisIff = if hasReset then Some(mBody.getArgument(1)) else None
      val notDis  = mDisIff.map(r => FirrtlIrUtils.emitNot(mBody, r, loc))
      val one1    = FirrtlIrUtils.emitConstUInt(mBody, 1, 1, loc)
      val clkCtx  = ClockCtx(mClk, FirrtlEventControl.AtPosEdge, mDisIff)

      for ((cp, desc), localIdx) <- cProps.zip(outDescs).zipWithIndex do
        val localLeafMap = cp.leafValByKey.map { case (k, topV) =>
          val argIdx = ptrToPortIdx(MlirValue.ptr(topV.segment).address)
          k -> mBody.getArgument(argIdx.toLong)
        }
        val memo         = mutable.HashMap.empty[(LtlExpr, FirrtlEventControl), Value]
        val summary      = mutable.ArrayBuffer.empty[String]
        val rawEn        = cp.prop.enableLeafKey.flatMap(localLeafMap.get).getOrElse(one1)
        // SVA `disable iff` semantics: gate active trigger/output when disable_iff is asserted
        val effEn        = notDis.map(nd => FirrtlIrUtils.emitAnd(mBody, rawEn, nd, loc)).getOrElse(rawEn)

        val outBit =
          if cp.prop.kind == "Cover" then
            val hit = synthMatch(mBody, mNs, cp.prop.expr, localLeafMap, clkCtx, loc, memo, summary)
            FirrtlIrUtils.emitAnd(mBody, effEn, hit, loc)
          else
            val fail = synthPropertyFail(mBody, mNs, effEn, cp.prop.expr, localLeafMap, clkCtx, loc, memo, summary)
            notDis.map(nd => FirrtlIrUtils.emitAnd(mBody, fail, nd, loc)).getOrElse(fail)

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

      // Instantiate the external monitor in Top and connect clock, disable_iff, and resolved DUT probes
      val instName = topNs.newName(s"fame_ltl_mon_$rootClk")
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

      val topClkVal =
        topPortMap.getOrElse(rootClk, topPorts.find(_.tpe.isClock).map(p => topBody.getArgument(p.index.toLong)).get)
      FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(0), topClkVal, loc)
      disableIffPortVal.foreach(r => FirrtlIrUtils.emitConnect(topBody, monInst.operation.getResult(1), r, loc))
      for ((_, topV), i) <- uniqueTopVals.zipWithIndex do
        val pIdx = (if hasReset then 2 else 1) + i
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
  val AttrLtlMonitorOutputs: String = "fame.ltl_monitor_outputs"

  final case class LtlMonitorOutputDesc(
    eventId:      Int,
    portName:     String,
    kind:         String,
    label:        String,
    moduleName:   String,
    instancePath: String,
    clockDomain:  String)
      derives ReadWriter
end LtlSynthesisPass
