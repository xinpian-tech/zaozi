// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozitest

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.ClockEvent
import me.jiuyang.zaozi.reftpe.Interface
import me.jiuyang.zaozi.sir.*
import utest.*

object SIRSpec extends TestSuite:
  private def elaborate(out: os.Path, count: Int, duplicate: Boolean = false): Unit =
    Gen.elaborate(out, SVASpecParameter(1)) {
      @generator
      object Goals extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]:
        override def moduleName(p: SVASpecParameter): String = "Goals"
        def architecture(p: SVASpecParameter) =
          val io           = summon[Interface[SVASpecIO]]
          given ClockEvent = posedge(io.clock)
          Gen(past(io.ib0), "seen", count = count)
          if duplicate then Gen(io.ib1, "seen")
      Goals
    }

  val tests = Tests:
    test("each elaboration records its own named covers and request counts"):
      val root = os.temp.dir()
      try
        for count <- Seq(1, 3) do
          val out      = root / count.toString
          elaborate(out, count)
          val requests = ujson.read(os.read(out / "report.json"))("requests").obj
          assert(requests.keySet == Set("seen"), requests("seen")("count").num == count)
          assert("""seen:\s*cover property""".r.findFirstIn(os.read(out / "Goals.sv")).isDefined)
      finally os.remove.all(root)

    test("past samples the previous valid transaction and clears its history on reset"):
      val out = os.temp.dir()
      try
        elaborate(out, 1)
        val timing             =
          MonitorTiming(clock = "clock", reset = "reset", resetActiveLow = false, valid = "ib1", maxCycles = 8)
        val ports              = Set("clock", "reset", "ib0", "ib1")
        StimulusGenerator.open(out, out).prepare(ports, timing)
        val rtl                = out / "top.sv"
        os.write(
          rtl,
          """module top(input logic clk, rst, input logic [31:0] data, output logic hit, legal);
            |  assign legal = 1;
            |  Goals goals(.clock(clk), .reset(rst), .ib0(data == 17 || data == 18),
            |    .ib1(data != 18), .seen(hit));
            |endmodule""".stripMargin
        )
        val generator          = StimulusGenerator.open(out, out)
        def solve(reset: Long) =
          generator.generate("seen", Nil, 1) { _ =>
            val driver = TraceDriver("data", Seq(Map("rst" -> 1L, "data" -> 0L)), Map("rst" -> reset), "legal")
            BoundDesign("top", "clk", "hit", Seq(rtl), driver)
          }
        assert(solve(0)("stimuli") == ujson.Arr(ujson.Arr(17)))
        assert(solve(1)("stop").str == "exhausted_within_bound")
      finally os.remove.all(out)

    test("two goal declarations cannot publish the same label in one elaboration"):
      val out = os.temp.dir()
      try
        val error = intercept[IllegalArgumentException] { elaborate(out, 1, duplicate = true) }
        assert(error.getMessage.contains("duplicate Gen label: seen"), !os.exists(out / "report.json"))
      finally os.remove.all(out)

    test("CIRCT step relation preserves asynchronous reset, clocked samples and witness projections"):
      val dir = os.temp.dir()
      try
        val rtl        = dir / "goal.sv"
        os.write(
          rtl,
          """module goal(input logic clk, rst_n, input logic [31:0] data,
            |  output logic hit, legal, output logic [31:0] sample);
            |  logic [31:0] q, remembered;
            |  always_ff @(posedge clk or negedge rst_n)
            |    if (!rst_n) q <= 7; else q <= data;
            |  always_ff @(posedge clk) begin
            |    if (!rst_n) remembered <= q;
            |    sample <= data;
            |  end
            |  assign legal = 1;
            |  Goals monitor(.clock(clk), .reset(!rst_n), .ib1(1'b1),
            |    .ib0(remembered == 7 && (data == 19 || data == 21)), .seen(hit));
            |endmodule""".stripMargin
        )
        val driver     = TraceDriver(
          "data",
          Seq(Map("rst_n" -> 1L, "data" -> 13L), Map("rst_n" -> 0L, "data" -> 42L)),
          Map("rst_n" -> 1L),
          "legal"
        )
        val elaborated = Gen.elaborate(dir, SVASpecParameter(1)) {
          @generator
          object Goals extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]:
            override def moduleName(p: SVASpecParameter): String = "Goals"
            def architecture(p: SVASpecParameter) =
              val io           = summon[Interface[SVASpecIO]]
              given ClockEvent = posedge(io.clock)
              Gen(io.ib0, "seen", count = 3, distinctBy = Seq("sample"))
          Goals
        }
        val generator  =
          elaborated.prepare(Set("clock", "reset", "ib0", "ib1"), MonitorTiming("clock", "reset", false, "ib1", 8))
        for packed <- Seq(false, true) do
          val result = generator.generate("seen", Nil, 1, SearchSettings(bitBlast = packed, packed = packed)) { goal =>
            BoundDesign("goal", "clk", "hit", Seq(rtl), driver)
          }
          assert(
            result("stop").str == "exhausted_within_bound",
            result("goal").str == "seen",
            result("projectionBits").arr.distinct.size == 2
          )
          assert(result("stimuli").arr.map(_.arr.map(_.num.toInt).toList).toSet == Set(List(19), List(21)))
          assert(ujson.read(os.read(dir / "seen/stimulus.json")) == result)
      finally os.remove.all(dir)
