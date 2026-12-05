// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.sirtest

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.ClockEvent
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import me.jiuyang.zaozi.sir.*
import me.jiuyang.zaozi.sir.Dsl.*
import scala.compiletime.testing.{typeCheckErrors, Error}
import utest.*
import org.llvm.mlir.scalalib.capi.ir.{Block, Context}
import java.lang.foreign.Arena

case class DslParams() extends Parameter
given upickle.default.ReadWriter[DslParams] = upickle.default.macroRW
class DslLayers(p: DslParams) extends LayerInterface(p):
  def layers = Seq.empty
class DslIO(p: DslParams)     extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val valid = Flipped(Bool())
  val ready = Flipped(Bool())
  val op    = Flipped(UInt(4))
class DslProbe(p: DslParams)  extends DVBundle[DslParams, DslLayers](p)

object DslSpec extends TestSuite:
  /** Elaborate one goal module whose architecture is `body`, returning the report and any elaboration error. */
  private def elaborate(
    out:  os.Path
  )(body: (
      Interface[DslIO],
      ClockEvent,
      Arena,
      Context,
      Block,
      sourcecode.File,
      InstanceContext
    ) ?=> Unit
  ): ujson.Value =
    Gen.elaborate(out, DslParams()) {
      @generator
      object DslGoals extends Generator[DslParams, DslLayers, DslIO, DslProbe]:
        override def moduleName(p: DslParams): String = "DslGoals"
        def architecture(p: DslParams) =
          val io           = summon[Interface[DslIO]]
          given ClockEvent = posedge(io.clock)
          body
      DslGoals
    }
    ujson.read(os.read(out / "report.json"))

  private def messages(errors: List[Error]): String = errors.map(_.message).mkString("\n")

  val tests = Tests:
    test("families derive labels, provenance and covers"):
      val out = os.temp.dir()
      try
        val report = elaborate(out) {
          val io = summon[Interface[DslIO]]
          goals {
            val ops = Seq(1, 3)
            sweep("op", ops)(o => io.valid & (io.op === BigInt(o).U(4)))
            forRange("delta", -1 to 0)(d => if d < 0 then io.ready else !io.ready)
            cross("pair", Seq(1, 2), Seq("a", "b"))((n, s) => chain(io.valid, repeat(n)(io.ready)))
            onlyIf(false)(goal("never")(io.valid))
            goal("handshake")(chainWithin(1, 3)(io.valid & !io.ready, io.valid & io.ready))
            goal("eventually")(chainWithin(0, Some(2))(io.valid, io.ready))
            goal("long")(chainWithin(1, 10000)(io.valid, io.ready))
          }
        }
        val labels = report("requests").obj.keys.toVector
        assert(
          labels == Vector(
            "op_1",
            "op_3",
            "delta_m1",
            "delta_0",
            "pair_1_a",
            "pair_1_b",
            "pair_2_a",
            "pair_2_b",
            "handshake",
            "eventually",
            "long"
          )
        )
        val origin = report("provenance")("delta_m1")
        assert(origin("family").str == "delta", origin("parameter").str == "-1", origin("index").num == 0)
        assert(report("provenance")("pair_2_b")("parameter").str == "(2,b)")
        assert("""pair_2_b:\s*cover property""".r.findFirstIn(os.read(out / "DslGoals.sv")).isDefined)
      finally os.remove.all(out)

    test("case-class rows are labelled by their fields or name, other values by position"):
      val out = os.temp.dir()
      try
        case class Row(op: Int, name: String)
        case class Op(name: String, funct7: Int, funct3: Int, description: String)
        case class Odd(a: Double)
        val report = elaborate(out) {
          val io = summon[Interface[DslIO]]
          goals {
            sweep("row", Seq(Row(1, "x"), Row(2, "y")))(r => io.op === BigInt(r.op).U(4))
            sweep("op", Seq(Op("ADD", 0, 0, "add registers"), Op("SUB", 32, 0, "subtract registers")))(o =>
              io.op === BigInt(o.funct3).U(4)
            )
            sweep("odd", Seq(Odd(0.5), Odd(1.5)))(_ => io.valid)
          }
        }
        assert(
          report("requests").obj.keys.toVector == Vector("row_1_x", "row_2_y", "op_ADD", "op_SUB", "odd_0", "odd_1")
        )
        assert(report("provenance")("row_2_y")("parameter").str == "Row(2,y)")
      finally os.remove.all(out)

    test("expansion limits stop a family before it builds hardware"):
      val out = os.temp.dir()
      try
        val error   = intercept[GoalError] {
          elaborate(out) {
            val io = summon[Interface[DslIO]]
            goals(forRange("huge", 0 until 1000000)(i => io.valid))
          }
        }
        assert(error.getMessage.contains("family huge expands to more than 4096 goals"))
        val chained = intercept[GoalError] {
          elaborate(out)(goals(goal("long")(repeat(65)(summon[Interface[DslIO]].valid))))
        }
        assert(chained.getMessage.contains("repeat count 65"))
        val late    = intercept[GoalError] {
          elaborate(out)(
            goals(goal("late")(chainWithin(65, 70)(summon[Interface[DslIO]].valid, summon[Interface[DslIO]].ready)))
          )
        }
        assert(late.getMessage.contains("chain delay 65..70"))
      finally os.remove.all(out)

    test("labels from two families cannot collide"):
      val out = os.temp.dir()
      try
        val error = intercept[GoalError] {
          elaborate(out) {
            val io = summon[Interface[DslIO]]
            goals {
              sweep("a", Seq(1))(_ => io.valid)
              goal("a_1")(io.ready)
            }
          }
        }
        assert(error.getMessage.contains("label a_1 of family a_1 repeats family a"))
      finally os.remove.all(out)

    test("the whitelist rejects mutation, side-effecting loops and recursion"):
      val cases = Seq(
        "var n = 0; n = 1"                                                                                            -> Seq("var is not allowed", "Reassignment is not allowed"),
        "for (i <- 0 until 4) goal(\"g\")(io.valid)"                                                                  -> Seq("foreach is not allowed", "sweep, forRange or cross"),
        "while (false) {}"                                                                                            -> Seq("while loops are not allowed"),
        "def f(n: Int): Int = if n == 0 then 0 else f(n - 1); goal(\"g\")(if f(2) == 0 then io.valid else io.ready)"  -> Seq(
          "Recursive helper f -> f"
        ),
        "def a(n: Int): Int = b(n); def b(n: Int): Int = a(n); goal(\"g\")(if a(1) == 0 then io.valid else io.ready)" -> Seq(
          "Recursive helper"
        ),
        "val b = scala.collection.mutable.ArrayBuffer(1)"                                                             -> Seq("Use immutable"),
        "val ids = Iterator.from(0).map(i => s\"g$i\")"                                                               -> Seq("Iterators are stateful"),
        "Gen(io.valid, \"g\")"                                                                                        -> Seq("Register goals with goal, sweep"),
        "println(1)"                                                                                                  -> Seq("I/O is not available"),
        "try goal(\"g\")(io.valid) catch { case _: Throwable => () }"                                                 -> Seq("Exception handling"),
        "import scala.util.Random; goal(\"g\")(if Random.nextBoolean() then io.valid else io.ready)"                  -> Seq(
          "scala.util.Random"
        )
      )
      for (body, expected) <- cases do
        val (ok, log) = GoalCompiler.compile(body)
        if ok then throw new java.lang.AssertionError(s"accepted: $body")
        for message <- expected do assert(body.nonEmpty, log.contains(message))

    test("the whitelist accepts pure tables, helpers and case classes"):
      val (ok, log) = GoalCompiler.compile("""
        case class RInfo(funct7: Int, funct3: Int)
        val table = List(RInfo(0, 0), RInfo(0x20, 0))
        def enc(r: RInfo): BigInt = (BigInt(r.funct7) << 25) | (BigInt(r.funct3) << 12) | BigInt(0x33)
        val words = for r <- table; rd <- 1 to 3 if rd != 2 yield enc(r) | (BigInt(rd) << 7)
        val total = words.foldLeft(BigInt(0))(_ + _)
        val named = Map("add" -> 0, "sub" -> 1)
        def op(w: BigInt) = io.op === (w & 0xf).U(4)
        val kind = named.get("add") match
          case Some(n) => n
          case None    => -1
        onlyIf(total > 0 && kind == 0)(sweep("word", words)(w => chain(io.valid, op(w))))
        cross("pair", 1 to 2, Seq("a", "b"))((n, _) => repeat(n)(io.ready & past(io.valid, 1)))
        goal("spelled")((io.valid && !io.ready || io.ready).S.##(1)(io.valid).S)
      """)
      assert(log.nonEmpty, ok)

/** Compile a goal body with the same compiler, plugin and classpath that the experiments use. */
object GoalCompiler:
  private lazy val toolchain = ujson.read(os.read(os.Path(sys.props("sir.goalToolchain"))))

  def compile(body: String): (Boolean, String) =
    val dir = os.temp.dir()
    try
      os.write(
        dir / "Goals.scala",
        s"""import me.jiuyang.zaozi.*
           |import me.jiuyang.zaozi.default.{*, given}
           |import me.jiuyang.zaozi.ltltpe.*
           |import me.jiuyang.zaozi.reftpe.*
           |import me.jiuyang.zaozi.valuetpe.*
           |import me.jiuyang.zaozi.sir.Gen
           |import me.jiuyang.zaozi.sir.Dsl.*
           |import me.jiuyang.sirtest.{*, given}
           |
           |@generator
           |object CheckedGoals extends Generator[DslParams, DslLayers, DslIO, DslProbe]:
           |  def architecture(p: DslParams) =
           |    val io           = summon[Interface[DslIO]]
           |    given ClockEvent = posedge(io.clock)
           |    goals {
           |${body.linesIterator.map("      " + _).mkString("\n")}
           |    }
           |""".stripMargin
      )
      val strings     = (key: String) => toolchain(key).arr.map(_.str).toSeq
      val testClasses = sys.props("java.class.path")
      val plugin      = strings("options").filter(o => o.startsWith("-Xplugin") || o == "-experimental")
      val result      = os
        .proc(
          "java",
          "-cp",
          strings("compiler").mkString(":"),
          "dotty.tools.dotc.Main",
          plugin,
          "-classpath",
          (strings("classpath") :+ testClasses).mkString(":"),
          "-d",
          dir,
          dir / "Goals.scala"
        )
        .call(cwd = dir, check = false, mergeErrIntoOut = true)
      (result.exitCode == 0, result.out.text().replaceAll("\u001b\\[[0-9;]*m", ""))
    finally os.remove.all(dir)
