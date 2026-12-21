// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 Jianhao Ye <clo91eaf@qq.com>
package me.jiuyang.zaozi.default

import me.jiuyang.zaozi.{InstanceContext, SVAApi, TypeImpl}
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlEventControl
import org.llvm.circt.scalalib.dialect.firrtl.operation.{
  given_AndPrimApi,
  given_LTLAndIntrinsicApi,
  given_LTLClockedAtomIntrinsicApi,
  given_LTLClockedDelayIntrinsicApi,
  given_LTLClockedEventuallyIntrinsicApi,
  given_LTLClockedGoToRepeatIntrinsicApi,
  given_LTLClockedNonConsecutiveRepeatIntrinsicApi,
  given_LTLClockedRepeatIntrinsicApi,
  given_LTLClockedUntilIntrinsicApi,
  given_LTLConcatIntrinsicApi,
  given_LTLIffIntrinsicApi,
  given_LTLImplicationIntrinsicApi,
  given_LTLImpliesIntrinsicApi,
  given_LTLIntersectIntrinsicApi,
  given_LTLNotIntrinsicApi,
  given_LTLOrIntrinsicApi,
  given_OrPrimApi,
  given_VerifAssertApi,
  given_VerifAssumeApi,
  given_VerifCoverApi,
  AndPrimApi,
  LTLAndIntrinsicApi as AndApi,
  LTLClockedAtomIntrinsicApi as ClockedAtomApi,
  LTLClockedDelayIntrinsicApi as ClockedDelayApi,
  LTLClockedEventuallyIntrinsicApi as ClockedEventuallyApi,
  LTLClockedGoToRepeatIntrinsicApi as ClockedGoToRepeatApi,
  LTLClockedNonConsecutiveRepeatIntrinsicApi as ClockedNonConsecutiveRepeatApi,
  LTLClockedRepeatIntrinsicApi as ClockedRepeatApi,
  LTLClockedUntilIntrinsicApi as ClockedUntilApi,
  LTLConcatIntrinsicApi as ConcatApi,
  LTLIffIntrinsicApi as IffApi,
  LTLImplicationIntrinsicApi as ImplicationApi,
  LTLImpliesIntrinsicApi as ImpliesApi,
  LTLIntersectIntrinsicApi as IntersectApi,
  LTLNotIntrinsicApi as NotApi,
  LTLOrIntrinsicApi as OrApi,
  OrPrimApi,
  VerifAssertApi as AssertApi,
  VerifAssumeApi as AssumeApi,
  VerifCoverApi as CoverApi
}
import org.llvm.mlir.MlirValue
import org.llvm.mlir.scalalib.capi.ir.{
  given_AttributeApi,
  given_BlockApi,
  given_IdentifierApi,
  given_LocationApi,
  given_NamedAttributeApi,
  given_OperationApi,
  given_RegionApi,
  given_TypeApi,
  given_ValueApi,
  Block,
  Context,
  Location,
  Operation,
  Value
}

import java.lang.foreign.Arena

export given_SVAApi.{always, eventually, negedge, posedge, Assert, Assume, Cover}

given SVAApi with
  private def canonicalClockKey(
    v: Value
  )(
    using Arena
  ): (Long, Vector[Long]) =
    val path = scala.collection.mutable.ArrayBuffer.empty[Long]
    var cur  = v
    var stop = false
    while !stop && !cur.isNull && cur.isOpResult do
      val op = cur.opResultGetOwner
      op.getName.str match
        case "firrtl.node" if op.getNumOperands >= 1     =>
          cur = op.getOperand(0)
        case "firrtl.subfield" if op.getNumOperands >= 1 =>
          val fa = op.getInherentAttributeByName("fieldIndex")
          if !fa.isNull && fa.isInteger then
            path += -1L
            path += fa.integerAttrGetValueInt
            cur = op.getOperand(0)
          else stop = true
        case "firrtl.subindex" if op.getNumOperands >= 1 =>
          val ia = op.getInherentAttributeByName("index")
          if !ia.isNull && ia.isInteger then
            path += -2L
            path += ia.integerAttrGetValueInt
            cur = op.getOperand(0)
          else stop = true
        case _                                           =>
          stop = true
    (if cur.isNull then 0L else MlirValue.ptr(cur.segment).address, path.reverse.toVector)

  private def sameClockValue(
    c1: Value,
    c2: Value
  )(
    using Arena
  ): Boolean =
    !c1.isNull && !c2.isNull && canonicalClockKey(c1) == canonicalClockKey(c2)

  private def readLtlOpEdge(
    op: Operation
  )(
    using Arena
  ): Option[FirrtlEventControl] =
    val a = op.getInherentAttributeByName("edge")
    if a.isNull || !a.isInteger then Some(FirrtlEventControl.AtPosEdge)
    else
      a.integerAttrGetValueInt match
        case 0L => Some(FirrtlEventControl.AtPosEdge)
        case 1L => Some(FirrtlEventControl.AtNegEdge)
        case _  => None

  private def hasReachableLtlOp(
    v:    Value,
    seen: scala.collection.mutable.HashSet[Long] = scala.collection.mutable.HashSet.empty
  )(
    using Arena
  ): Boolean =
    if v.isNull || !v.isOpResult then false
    else
      val ptr = MlirValue.ptr(v.segment).address
      if !seen.add(ptr) then false
      else
        val op   = v.opResultGetOwner
        val name = op.getName.str
        if name.startsWith("firrtl.int.ltl.") then true
        else if name == "firrtl.reg" || name == "firrtl.regreset" || name == "firrtl.wire" || name == "firrtl.instance"
        then false
        else (0 until op.getNumOperands.toInt).exists(i => hasReachableLtlOp(op.getOperand(i.toLong), seen))

  /** Read-only check verifying that `v` is a 0-cycle Boolean expression on `clock` (IEEE 1800-2017 §16.9.2), rejecting
    * multi-cycle sequences, chained repetitions, property operators, and mismatched clocks or edges without emitting
    * any IR operations.
    */
  private def canMaterializeOccurrenceBool(
    v:     Value,
    clock: ClockEvent
  )(
    using Arena
  ): Boolean =
    if v.isNull then false
    else if !v.isOpResult then true
    else
      val op = v.opResultGetOwner
      op.getName.str match
        case "firrtl.int.ltl.clocked_atom"                                           =>
          op.getNumOperands >= 2 &&
          readLtlOpEdge(op).contains(clock.edge) &&
          sameClockValue(op.getOperand(1), clock.clock.refer) &&
          canMaterializeOccurrenceBool(op.getOperand(0), clock)
        case "firrtl.int.ltl.and" | "firrtl.int.ltl.intersect" | "firrtl.int.ltl.or" =>
          val n = op.getNumOperands.toInt
          n >= 1 && (0 until n).forall(i => canMaterializeOccurrenceBool(op.getOperand(i.toLong), clock))
        case n if n.startsWith("firrtl.int.ltl.")                                    => false
        case "firrtl.node" if op.getNumOperands >= 1                                 =>
          canMaterializeOccurrenceBool(op.getOperand(0), clock)
        case _                                                                       =>
          !hasReachableLtlOp(v)

  /** Materializes a verified common-clock 0-cycle Boolean sequence operand as a hardware `UInt<1>` value before
    * building `clocked_goto_repeat` / `clocked_non_consecutive_repeat` so CIRCT exports IEEE 1800-2017 §16.9.2 Boolean
    * operands (`a & b[->1]`, `a | b[=1:2]`) rather than sequence operators (`(a and b)[->1]`, Xcelium `RPTBOL`).
    */
  private def materializeOccurrenceBoolU1(
    v:      Value,
    clock:  ClockEvent,
    loc:    Location,
    opKind: String
  )(
    using Arena,
    Context,
    Block
  ): Value =
    require(
      canMaterializeOccurrenceBool(v, clock),
      s"IEEE 1800-2017 §16.9.2: $opKind requires a common-clock single-tick Boolean operand matching (${clock.edge}), not a sequence/chained-repetition or cross-clock/edge operand"
    )
    def go(cur: Value): Value =
      if !cur.isOpResult then cur
      else
        val op = cur.opResultGetOwner
        op.getName.str match
          case "firrtl.int.ltl.clocked_atom"                     =>
            go(op.getOperand(0))
          case "firrtl.int.ltl.and" | "firrtl.int.ltl.intersect" =>
            (0 until op.getNumOperands.toInt)
              .map(i => go(op.getOperand(i.toLong)))
              .reduceLeft { (a, b) =>
                val p = summon[AndPrimApi].op(a, b, loc)
                p.operation.appendToBlock()
                p.result
              }
          case "firrtl.int.ltl.or"                               =>
            (0 until op.getNumOperands.toInt)
              .map(i => go(op.getOperand(i.toLong)))
              .reduceLeft { (a, b) =>
                val p = summon[OrPrimApi].op(a, b, loc)
                p.operation.appendToBlock()
                p.result
              }
          case "firrtl.node" if hasReachableLtlOp(cur)           =>
            go(op.getOperand(0))
          case _                                                 =>
            cur
    go(v)

  def posedge(clock: Referable[Clock]): ClockEvent =
    ClockEvent(FirrtlEventControl.AtPosEdge, clock)
  def negedge(clock: Referable[Clock]): ClockEvent =
    ClockEvent(FirrtlEventControl.AtNegEdge, clock)

  def always(
    property:    Immediate | Sequence | Property
  )(
    using clock: ClockEvent
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Property =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    val rhs   = false.B.I
    val op    = summon[ClockedUntilApi].op(value, rhs.refer, clock.edge, clock.clock.refer, locate)
    op.operation.appendToBlock()
    new Property:
      private[zaozi] val _refer: Value = op.operation.getResult(0)

  def eventually(
    property:    Immediate | Sequence | Property
  )(
    using clock: ClockEvent
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Property =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    val op    = summon[ClockedEventuallyApi].op(value, clock.edge, clock.clock.refer, locate)
    op.operation.appendToBlock()
    new Property:
      private[zaozi] val _refer: Value = op.operation.getResult(0)

  extension [T <: Referable[Bool]](ref: T)
    def S(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val seq = summon[ClockedAtomApi].op(ref.refer, clock.edge, clock.clock.refer, locate)
      seq.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = seq.operation.getResult(0)

    def I(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Immediate =
      new Immediate:
        private[zaozi] val _refer: Value = ref.refer

    infix def throughout(
      that:        Sequence
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val repexpr = summon[ClockedRepeatApi]
        .op(ref.refer, clock.edge, clock.clock.refer, 0L, None, locate)
      repexpr.operation.appendToBlock()
      val res     = summon[IntersectApi].op(Seq(repexpr.result, that.refer), locate)
      res.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = res.operation.getResult(0)

  extension (ref: Immediate)
    def unary_!(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[NotApi].op(ref.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Immediate
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Immediate =
      val op = summon[AndApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Immediate:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val op = summon[AndApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[AndApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Immediate
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Immediate =
      val op = summon[OrApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Immediate:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val op = summon[OrApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[OrApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Immediate
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Immediate =
      val op = summon[IntersectApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Immediate:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val op = summon[IntersectApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[IntersectApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |->(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ImplicationApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def #-#(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val notThat   = summon[NotApi].op(thatValue, locate)
      notThat.operation.appendToBlock()
      val impl      = summon[ImplicationApi].op(ref.refer, notThat.result, locate)
      impl.operation.appendToBlock()
      val op        = summon[NotApi].op(impl.result, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def implies(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ImpliesApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def iff(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[IffApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def until(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, thatValue, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def untilWith(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val and       = summon[AndApi].op(Seq(ref.refer, thatValue), locate)
      and.operation.appendToBlock()
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, and.result, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

  extension (ref: Sequence)
    def unary_!(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[NotApi].op(ref.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def ##(
      that: Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val op = summon[ConcatApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def ###(
      that: Sequence
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence = ref.##(1)(that)

    def ##(
      n:           Int
    )(that:        Sequence
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(n >= 0, s"delay ($n) must be greater than or equal to 0 in sequence delay")
      val op    =
        summon[ClockedDelayApi].op(
          that.refer,
          clock.edge,
          clock.clock.refer,
          n.toLong,
          Some(0L),
          locate
        )
      op.operation.appendToBlock()
      val _that = new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)
      ref.##(_that)

    def ##(
      min:         Int,
      max:         Option[Int]
    )(that:        Sequence
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(min >= 0, s"min ($min) must be greater than or equal to 0 in sequence delay")
      max.foreach(value =>
        require(value >= min, s"max ($value) must be greater than or equal to min ($min) in sequence delay")
      )
      val op    = summon[ClockedDelayApi].op(
        that.refer,
        clock.edge,
        clock.clock.refer,
        min.toLong,
        max.map(value => (value - min).toLong),
        locate
      )
      op.operation.appendToBlock()
      val _that = new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)
      ref.##(_that)

    def *(
      n:           Int
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(n >= 0, s"repeat count ($n) must be greater than or equal to 0")
      val op = summon[ClockedRepeatApi]
        .op(ref.refer, clock.edge, clock.clock.refer, n.toLong, Some(0L), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def *(
      min:         Int,
      max:         Option[Int]
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(min >= 0, s"min ($min) must be greater than or equal to 0 in repeat")
      max.foreach(value => require(value >= min, s"max ($value) must be greater than or equal to min ($min) in repeat"))
      val op = summon[ClockedRepeatApi]
        .op(
          ref.refer,
          clock.edge,
          clock.clock.refer,
          min.toLong,
          max.map(value => (value - min).toLong),
          locate
        )
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def *->(
      min:         Int,
      max:         Int
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(min >= 0, s"min ($min) must be greater than or equal to 0 in goto repeat")
      require(max >= min, s"max ($max) must be greater than or equal to min ($min) in goto repeat")
      val loc   = locate
      val inner = materializeOccurrenceBoolU1(ref.refer, clock, loc, "goto repeat")
      val op    = summon[ClockedGoToRepeatApi].op(
        inner,
        clock.edge,
        clock.clock.refer,
        min.toLong,
        (max - min).toLong,
        loc
      )
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def *=(
      min:         Int,
      max:         Int
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      require(min >= 0, s"min ($min) must be greater than or equal to 0 in non-consecutive repeat")
      require(max >= min, s"max ($max) must be greater than or equal to min ($min) in non-consecutive repeat")
      val loc   = locate
      val inner = materializeOccurrenceBoolU1(ref.refer, clock, loc, "non-consecutive repeat")
      val op    = summon[ClockedNonConsecutiveRepeatApi].op(
        inner,
        clock.edge,
        clock.clock.refer,
        min.toLong,
        (max - min).toLong,
        loc
      )
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def ##+(
      that: Sequence
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence = ref.##(1, None)(that)

    def ##*(
      that: Sequence
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence = ref.##(0, None)(that)

    infix def within(
      that: Sequence
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      // within: ref occurs within the duration of 'that'
      // true ##[*] s1 ##[*] true intersect s2
      true.B.S.##*(ref).##*(true.B.S).intersect(that)

    def |=>(
      that: Immediate | Sequence | Property
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      // ref |=> that: implication property (weak implication)
      // ref ##1 true |-> that
      ref.##(1)(true.B.S) |-> that

    def #=#(
      that: Immediate | Sequence | Property
    )(
      using ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      // ref #=# that: non-overlapping followed-by property.
      // Equivalent to: !(ref |=> !that)
      // Equivalent to: (ref ### true) #-# that
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val notThat   = summon[NotApi].op(thatValue, locate)
      notThat.operation.appendToBlock()
      val followed  = ref |=> new Property:
        private[zaozi] val _refer: Value = notThat.operation.getResult(0)
      val op        = summon[NotApi].op(followed.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Immediate | Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
      val op        = summon[AndApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[AndApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Immediate | Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
      val op        = summon[OrApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[OrApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Immediate | Sequence
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Sequence =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
      val op        = summon[IntersectApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Sequence:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[IntersectApi].op(Seq(ref.refer, that.refer), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |->(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ImplicationApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def #-#(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val notThat   = summon[NotApi].op(thatValue, locate)
      notThat.operation.appendToBlock()
      val impl      = summon[ImplicationApi].op(ref.refer, notThat.result, locate)
      impl.operation.appendToBlock()
      val op        = summon[NotApi].op(impl.result, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def implies(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ImpliesApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def iff(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[IffApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def until(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, thatValue, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def untilWith(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val and       = summon[AndApi].op(Seq(ref.refer, thatValue), locate)
      and.operation.appendToBlock()
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, and.result, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

  extension (ref: Property)
    def unary_!(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val op = summon[NotApi].op(ref.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def &(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[AndApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    def |(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[OrApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def intersect(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[IntersectApi].op(Seq(ref.refer, thatValue), locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def implies(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ImpliesApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def iff(
      that: Immediate | Sequence | Property
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[IffApi].op(ref.refer, thatValue, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def until(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, thatValue, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

    infix def untilWith(
      that:        Immediate | Sequence | Property
    )(
      using clock: ClockEvent
    )(
      using Arena,
      Context,
      Block,
      sourcecode.File,
      sourcecode.Line,
      sourcecode.Name.Machine,
      InstanceContext
    ): Property =
      val thatValue = that match
        case value: Immediate => value.refer
        case value: Sequence  => value.refer
        case value: Property  => value.refer
      val and       = summon[AndApi].op(Seq(ref.refer, thatValue), locate)
      and.operation.appendToBlock()
      val op        = summon[ClockedUntilApi]
        .op(ref.refer, and.result, clock.edge, clock.clock.refer, locate)
      op.operation.appendToBlock()
      new Property:
        private[zaozi] val _refer: Value = op.operation.getResult(0)

  def Assert(
    property: Immediate | Sequence | Property
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssertApi]
      .op(value, None, Some(valName), locate)
      .operation
      .appendToBlock()

  def Assume(
    property: Immediate | Sequence | Property
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssumeApi]
      .op(value, None, Some(valName), locate)
      .operation
      .appendToBlock()

  def Cover(
    property: Immediate | Sequence | Property
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[CoverApi]
      .op(value, None, Some(valName), locate)
      .operation
      .appendToBlock()

  def Assert(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool]
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssertApi]
      .op(value, Some(enable.refer), Some(valName), locate)
      .operation
      .appendToBlock()

  def Assume(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool]
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssumeApi]
      .op(value, Some(enable.refer), Some(valName), locate)
      .operation
      .appendToBlock()

  def Cover(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool]
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[CoverApi]
      .op(value, Some(enable.refer), Some(valName), locate)
      .operation
      .appendToBlock()

  def Assert(
    property: Immediate | Sequence | Property,
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssertApi]
      .op(value, None, Some(label), locate)
      .operation
      .appendToBlock()

  def Assume(
    property: Immediate | Sequence | Property,
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssumeApi]
      .op(value, None, Some(label), locate)
      .operation
      .appendToBlock()

  def Cover(
    property: Immediate | Sequence | Property,
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[CoverApi]
      .op(value, None, Some(label), locate)
      .operation
      .appendToBlock()

  def Assert(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool],
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssertApi]
      .op(value, Some(enable.refer), Some(label), locate)
      .operation
      .appendToBlock()

  def Assume(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool],
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[AssumeApi]
      .op(value, Some(enable.refer), Some(label), locate)
      .operation
      .appendToBlock()

  def Cover(
    property: Immediate | Sequence | Property,
    enable:   Referable[Bool],
    label:    String
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    val value = property match
      case value: Immediate => value.refer
      case value: Sequence  => value.refer
      case value: Property  => value.refer
    summon[CoverApi]
      .op(value, Some(enable.refer), Some(label), locate)
      .operation
      .appendToBlock()

end given
