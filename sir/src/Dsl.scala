// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.{Block, Context}

import java.lang.foreign.Arena

/** Declarative goal families for model-authored stimulus goals.
  *
  * A goal body is checked by [[goals]] at compile time. Inside it, families register covers with derived labels:
  * {{{
  * goals {
  *   val ops = Seq(0, 1, 2, 3)
  *   sweep("alu_op", ops)(op => chain(io.opcode === op.U(2), io.valid))
  *   cross("pair", 1 to 4, 1 to 64)((i, o) => request(i, o))
  *   onlyIf(hasParity)(goal("parity_irq")(io.parityErr.S.##(1, Some(2))(io.irq)))
  * }
  * }}}
  */
object Dsl:
  /** One goal under its own label. */
  def goal(
    family:      String
  )(target:      => Goal
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): String =
    scope.family(family, Vector(()), line.value)(_ => Some(""))(_ => target).head

  /** One goal per table value, labelled `family_<value>` (or `family_<index>` when values are not label-safe). */
  def sweep[A](
    family:      String,
    values:      Iterable[A]
  )(target:      A => Goal
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Vector[String] =
    scope.family(family, values, line.value)(GoalScope.suffix)(target)

  /** One goal per index, labelled `family_<i>`; negative indices are spelled `m<abs>`. */
  def forRange(
    family:      String,
    range:       Range
  )(target:      Int => Goal
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Vector[String] =
    sweep(family, range)(target)

  /** One goal per pair of the two tables, labelled `family_<a>_<b>`. */
  def cross[A, B](
    family:      String,
    as:          Iterable[A],
    bs:          Iterable[B]
  )(target:      (A, B) => Goal
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Vector[String] =
    val size  = BigInt(as.size) * BigInt(bs.size)
    if size > scope.limits.perFamily then
      throw GoalError(
        s"line ${line.value}: family $family expands to $size goals; the limit is ${scope.limits.perFamily}"
      )
    val pairs = for a <- as.toVector; b <- bs.toVector yield (a, b)
    scope.family(family, pairs, line.value)(GoalScope.suffix)(target.tupled)

  /** Register the enclosed families only when an elaboration-time condition holds. */
  def onlyIf(
    condition: Boolean
  )(families:  => Unit
  )(
    using GoalScope
  ): Unit =
    if condition then families

  /** `steps(0) ##1 steps(1) ##1 ...`: consecutive clocks. */
  def chain(
    steps:       (Referable[Bool] | Sequence)*
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Sequence =
    chainWithin(1, 1)(steps*)

  /** Consecutive steps separated by `lo` to `hi` clocks. */
  def chainWithin(
    lo:          Int,
    hi:          Int
  )(steps:       (Referable[Bool] | Sequence)*
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Sequence = chainWithin(lo, Some(hi))(steps*)

  /** Consecutive steps separated by `lo` to `hi` clocks, with the delay arguments of Zaozi's `##(lo, Some(hi))`; `None`
    * leaves the gap unbounded within the formal search.
    */
  def chainWithin(
    lo:          Int,
    hi:          Option[Int]
  )(steps:       (Referable[Bool] | Sequence)*
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Sequence =
    import scope.given
    given sourcecode.Name.Machine = sourcecode.Name.Machine("chain")
    val bound                     = scope.limits.steps
    if steps.isEmpty then throw GoalError(s"line ${line.value}: chain needs at least one step")
    if steps.size > bound then
      throw GoalError(s"line ${line.value}: chain has ${steps.size} steps; a witness has at most $bound clocks")
    // A gap beyond the formal bound only reaches past the search horizon, as with Zaozi's ##; a first step beyond it
    // could never be witnessed.
    if lo < 0 || lo > bound || hi.exists(_ < lo) then
      throw GoalError(
        s"line ${line.value}: chain delay $lo..${hi.getOrElse("$")} must satisfy 0 <= lo <= $bound and lo <= hi"
      )
    def sequence(step: Referable[Bool] | Sequence): Sequence = step match
      case b: Referable[Bool @unchecked] => b.S
      case s: Sequence                   => s
    steps.tail.foldLeft(sequence(steps.head)) { (seq, step) =>
      if hi.contains(lo) then seq.##(lo)(sequence(step)) else seq.##(lo, hi)(sequence(step))
    }

  /** `step` on `n` consecutive clocks. */
  def repeat(
    n:           Int
  )(step:        Referable[Bool] | Sequence
  )(
    using scope: GoalScope,
    line:        sourcecode.Line
  ): Sequence =
    if n < 1 || n > scope.limits.steps then
      throw GoalError(s"line ${line.value}: repeat count $n must be between 1 and ${scope.limits.steps}")
    chain(Vector.fill(n)(step)*)

  extension (lhs: Referable[Bool])
    /** Scala's Boolean spelling of hardware `&`, accepted inside goal bodies. */
    def &&(
      rhs:         Referable[Bool]
    )(
      using scope: GoalScope,
      line:        sourcecode.Line
    ): Referable[Bool] =
      import scope.given
      given sourcecode.Name.Machine = sourcecode.Name.Machine("and")
      lhs & rhs

    /** Scala's Boolean spelling of hardware `|`, accepted inside goal bodies. */
    def ||(
      rhs:         Referable[Bool]
    )(
      using scope: GoalScope,
      line:        sourcecode.Line
    ): Referable[Bool] =
      import scope.given
      given sourcecode.Name.Machine = sourcecode.Name.Machine("or")
      lhs | rhs

  extension (sequence: Sequence)
    /** A sequence is already sampled: `.S` returns it unchanged, as it does for a sampled Bool. */
    def S(
      using GoalScope
    ): Sequence = sequence

  /** Check a goal body against the SIR whitelist at compile time, then register its families. */
  inline def goals(
    inline body: GoalScope ?=> Unit
  )(
    using ClockEvent
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    InstanceContext
  ): GoalScope =
    GoalCheck.verify(body)
    GoalScope.run(GoalLimits())(body)
