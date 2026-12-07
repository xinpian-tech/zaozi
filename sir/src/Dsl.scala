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
  *   sweep("alu_op", ops)(op => (io.opcode === op.U(2)).S.##(1)(io.valid))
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
