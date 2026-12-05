// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.{Block, Context}

import java.lang.foreign.Arena
import scala.collection.mutable

/** A temporal goal accepted by a cover: a sampled Bool, a sequence or a property. */
type Goal = Referable[Bool] | Sequence | Property

/** Hard bounds on what one goal body may register. They are checked before any hardware is built. */
final case class GoalLimits(perFamily: Int = 4096, total: Int = 8192, steps: Int = 64):
  require(perFamily > 0 && total >= perFamily && steps > 0, "goal limits must be positive")

/** Where a registered cover came from: its family, the parameter that produced it and the source line. */
final case class Provenance(family: String, index: Int, parameter: String, line: Int)

/** A goal construction failure attributed to the family that caused it. */
final class GoalError(message: String) extends IllegalArgumentException(message)

/** Registers the covers of one `goals` block.
  *
  * Every family is checked against [[GoalLimits]] before its generator runs, labels are derived from the family and its
  * parameters, and each label keeps its [[Provenance]] for formal feedback.
  */
final class GoalScope private[sir] (
  val limits:      GoalLimits
)(
  using val clock: ClockEvent
)(
  using val arena: Arena,
  val context:     Context,
  val block:       Block,
  val file:        sourcecode.File,
  val instance: InstanceContext):
  private val records = mutable.LinkedHashMap.empty[String, Provenance]

  def labels: Vector[String] = records.keys.toVector

  def provenance: Map[String, Provenance] = records.toMap

  private[sir] def family[A](
    name:   String,
    values: Iterable[A],
    line:   Int
  )(render: A => Option[String]
  )(build:  A => Goal
  ): Vector[String] =
    if !GoalScope.FamilyName.matches(name) then
      throw GoalError(
        s"line $line: family name '$name' must match [A-Za-z_][A-Za-z0-9_]* and have at most ${GoalScope.MaxFamily} characters"
      )
    if values.sizeCompare(limits.perFamily) > 0 then
      throw GoalError(s"line $line: family $name expands to more than ${limits.perFamily} goals; split its value table")
    val table                     = values.toVector
    if records.size + table.size > limits.total then
      throw GoalError(
        s"line $line: family $name would raise this answer to ${records.size + table.size} goals; the limit is ${limits.total}"
      )
    val rendered                  = table.map(render)
    val suffixes                  =
      if rendered.forall(_.exists(GoalScope.Suffix.matches)) && rendered.distinct.size == rendered.size then
        rendered.map(_.get)
      else table.indices.map(_.toString).toVector
    val labels                    = suffixes.map(suffix => if table.size == 1 && suffix.isEmpty then name else s"${name}_$suffix")
    for (label, index) <- labels.zipWithIndex do
      records.get(label).foreach { other =>
        throw GoalError(
          s"line $line: label $label of family $name repeats family ${other.family} (line ${other.line}); rename one family"
        )
      }
      records(label) = Provenance(name, index, GoalScope.describe(table(index)), line)
    given sourcecode.Line         = sourcecode.Line(line)
    given sourcecode.Name.Machine = sourcecode.Name.Machine(name)
    for (label, value) <- labels.zip(table) do Cover(GoalScope.lift(build(value)), label)
    labels

object GoalScope:
  private[sir] val MaxFamily = 40
  private val FamilyName     = s"[A-Za-z_][A-Za-z0-9_]{0,${MaxFamily - 1}}".r
  private val Suffix         = "[A-Za-z0-9_]{0,24}".r

  private[sir] def lift(
    goal: Goal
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
  ): Sequence | Property = goal match
    case b: Referable[Bool @unchecked] => b.S
    case s: Sequence                   => s
    case p: Property                   => p

  /** A label suffix for common table entries; other values are numbered by position. */
  private[sir] def suffix(value: Any): Option[String] = value match
    case n: Int                       => Some(if n < 0 then s"m${-n.toLong}" else n.toString)
    case n: Long                      => Some(if n < 0 then s"m${-BigInt(n)}" else n.toString)
    case n: BigInt                    => Some(if n < 0 then s"m${-n}" else n.toString)
    case b: Boolean                   => Some(b.toString)
    case c: Char if c.isLetterOrDigit => Some(c.toString)
    case s: String                    => Option.when(s.matches("[A-Za-z0-9_]+"))(s)
    case t: Tuple                     =>
      val parts = t.productIterator.map(suffix).toVector
      Option.when(parts.forall(_.isDefined))(parts.flatten.mkString("_"))
    case p: Product                   =>
      // A case-class row: all of its fields when they are short, otherwise its first name-like String field.
      suffix(Tuple.fromProduct(p))
        .filter(_.length <= 24)
        .orElse(p.productIterator.collectFirst {
          case s: String if s.matches("[A-Za-z0-9_]+") => s
        })
    case _ => None

  private[sir] def describe(value: Any): String =
    val text = String.valueOf(value)
    if text.length <= 80 then text else text.take(77) + "..."

  /** Run a goal block and publish its labels with their provenance. */
  def run(
    limits: GoalLimits
  )(body:   GoalScope ?=> Unit
  )(
    using ClockEvent
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    InstanceContext
  ): GoalScope =
    val scope = new GoalScope(limits)
    body(
      using scope
    )
    Provenance.publish(scope.provenance)
    scope

object Provenance:
  private val exclusive = new Object
  @volatile private var current: Option[mutable.LinkedHashMap[String, Provenance]] = None

  private[sir] def publish(records: Map[String, Provenance]): Unit =
    current.foreach(target => target.synchronized(target ++= records))

  /** Collect the provenance published while `elaborate` runs. Goal elaborations run one at a time. */
  private[sir] def capture[T](elaborate: => T): (T, Map[String, Provenance]) = exclusive.synchronized {
    val records = mutable.LinkedHashMap.empty[String, Provenance]
    current = Some(records)
    try
      val result = elaborate
      (result, records.synchronized(records.toMap))
    finally current = None
  }
