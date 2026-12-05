// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.sirtest

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.ClockEvent
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import me.jiuyang.zaozi.sir.*
import utest.*

case class GoalParams() extends Parameter
given upickle.default.ReadWriter[GoalParams] = upickle.default.macroRW
class GoalLayers(p: GoalParams) extends LayerInterface(p):
  def layers = Seq.empty
class GoalIO(p: GoalParams)     extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val ib0   = Flipped(Bool())
  val ib1   = Flipped(Bool())
class GoalProbe(p: GoalParams)  extends DVBundle[GoalParams, GoalLayers](p)

object SIRSpec extends TestSuite:
  private def elaborate(out: os.Path, goals: Int, duplicate: Boolean = false): Unit =
    Gen.elaborate(out, GoalParams()) {
      @generator
      object Goals extends Generator[GoalParams, GoalLayers, GoalIO, GoalProbe]:
        override def moduleName(p: GoalParams): String = "Goals"
        def architecture(p: GoalParams) =
          val io           = summon[Interface[GoalIO]]
          given ClockEvent = posedge(io.clock)
          Gen(past(io.ib0), "seen")
          for i <- 1 until goals do Gen(io.ib1, s"other_$i")
          if duplicate then Cover(io.ib1.S, "seen")
      Goals
    }

  val tests = Tests:
    test("Scala iteration emits covers in declaration order"):
      val root = os.temp.dir()
      try
        for count <- Seq(1, 3) do
          val out      = root / count.toString
          elaborate(out, count)
          val requests = ujson.read(os.read(out / "report.json"))("requests").obj
          assert(requests.keys.toVector == ("seen" +: (1 until count).map(i => s"other_$i")))
          assert(requests.values.forall(_("count").num == 1))
          assert("""seen:\s*cover property""".r.findFirstIn(os.read(out / "Goals.sv")).isDefined)
      finally os.remove.all(root)

    test("past compiles to a finite monitor and its observed input must be driven"):
      val out = os.temp.dir()
      try
        elaborate(out, 1)
        val timing             =
          MonitorTiming(clock = "clock", reset = "reset", resetActiveLow = false, valid = "ib1", maxCycles = 8)
        val ports              = Set("clock", "reset", "ib0", "ib1")
        StimulusGenerator.open(out, out).prepare(ports, timing)
        assert(os.isFile(out / "monitor.sv"))
        val failure = intercept[IllegalArgumentException] {
          StimulusGenerator.open(out, out).prepare(ports - "ib0", timing)
        }
        assert(failure.getMessage.contains("undriven monitor inputs: ib0"))
      finally os.remove.all(out)

    test("two goal declarations cannot publish the same label in one elaboration"):
      val out = os.temp.dir()
      try
        val error = intercept[IllegalArgumentException] { elaborate(out, 1, duplicate = true) }
        assert(error.getMessage.contains("duplicate cover label: seen"), !os.exists(out / "report.json"))
      finally os.remove.all(out)
