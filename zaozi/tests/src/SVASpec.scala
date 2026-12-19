// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 Jianhao Ye <clo91eaf@qq.com>
package me.jiuyang.zaozitest

import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import me.jiuyang.testlib.*

import org.llvm.mlir.scalalib.capi.ir.{given_ContextApi, Block, Context, ContextApi}
import org.llvm.mlir.scalalib.capi.pass.{given_PassManagerApi, PassManager, PassManagerApi}
import utest.{eventually as _, *}

import java.lang.foreign.Arena
import scala.annotation.meta.param

case class SVASpecParameter(width: Int) extends Parameter
given upickle.default.ReadWriter[SVASpecParameter] = upickle.default.macroRW

class SVASpecLayers(parameter: SVASpecParameter) extends LayerInterface(parameter):
  def layers = Seq(
    Layer(
      "Assertion"
    )
  )

class SVASpecIO(parameter: SVASpecParameter) extends HWBundle(parameter):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val ib0   = Flipped(Bool())
  val ib1   = Flipped(Bool())

class SVASpecProbe(parameter: SVASpecParameter) extends DVBundle[SVASpecParameter, SVASpecLayers](parameter)

case class MultiClockParameter(width: Int) extends Parameter
given upickle.default.ReadWriter[MultiClockParameter] = upickle.default.macroRW

class MultiClockLayers(parameter: MultiClockParameter) extends LayerInterface(parameter):
  def layers = Seq(
    Layer(
      "Assertion"
    )
  )

class MultiClockIO(parameter: MultiClockParameter) extends HWBundle(parameter):
  val clock0 = Flipped(Clock())
  val clock1 = Flipped(Clock())
  val ib0    = Flipped(Bool())
  val ib1    = Flipped(Bool())

class MultiClockProbe(parameter: MultiClockParameter) extends DVBundle[MultiClockParameter, MultiClockLayers](parameter)

object SVASpec extends TestSuite:
  val tests = Tests:
    test("Simple SVA"):
      @generator
      object SimpleSVA extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe] with HasVerilogTest:
        def architecture(parameter: SVASpecParameter) =
          val io    = summon[Interface[SVASpecIO]]
          val probe = summon[ProbeInterface[SVASpecProbe]]
          val a:         Referable[Bool] = io.ib0
          val immediate: Immediate       = a.I

          Assert(immediate, "Simple SVA")

      val moduleName = SimpleSVA.moduleName(SVASpecParameter(32))
      SimpleSVA.verilogTest(SVASpecParameter(32))(
        s"Simple_SVA: assert property (ib0);"
      )

    test("api"):
      test("assert"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io = summon[Interface[SVASpecIO]]
            val a:         Referable[Bool] = io.ib0
            val immediate: Immediate       = a.I
            val sequence:  Sequence        = posedge(io.clock)(a.S)
            val property:  Property        = a.I implies a.I

            Assert(immediate, "assert_0")
            Assert(sequence, "assert_1")
            Assert(property, "assert_2")

        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"assert_0: assert property (ib0);",
          s"assert_1: assert property (@(posedge clock) ib0);",
          s"assert_2: assert property (ib0 implies ib0);"
        )

      test("assume"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:         Referable[Bool] = io.ib0
            val immediate: Immediate       = a.I
            val sequence:  Sequence        = posedge(io.clock)(a.S)
            val property:  Property        = a.I implies a.I

            Assume(immediate, "assume_0")
            Assume(sequence, "assume_1")
            Assume(property, "assume_2")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"assume_0: assume property (ib0);",
          s"assume_1: assume property (@(posedge clock) ib0);",
          s"assume_2: assume property (ib0 implies ib0);"
        )

      test("cover"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:         Referable[Bool] = io.ib0
            val immediate: Immediate       = a.I
            val sequence:  Sequence        = posedge(io.clock)(a.S)
            val property:  Property        = a.I implies a.I

            Cover(immediate, "cover_0")
            Cover(sequence, "cover_1")
            Cover(property, "cover_2")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"cover_0: cover property (ib0);",
          s"cover_1: cover property (@(posedge clock) ib0);",
          s"cover_2: cover property (ib0 implies ib0);"
        )

      test("reset enable"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io       = summon[Interface[SVASpecIO]]
            val property = posedge(io.clock)(io.ib0.S)

            Assert(property, !io.reset.asBool, "assert_enable")
            Assume(property, !io.reset.asBool, "assume_enable")
            Cover(property, !io.reset.asBool, "cover_enable")

        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "assert_enable: assert property (disable iff (reset) @(posedge clock) ib0);",
          "assume_enable: assume property (disable iff (reset) @(posedge clock) ib0);",
          "cover_enable: cover property (disable iff (reset) @(posedge clock) ib0);"
        )

      test("enable"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io       = summon[Interface[SVASpecIO]]
            val property = posedge(io.clock)(io.ib0.S)

            Assert(property, io.ib1, "assert_enabled")

        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "wire _GEN = ~ib1;",
          "assert_enabled: assert property (disable iff (_GEN) @(posedge clock) ib0);"
        )

    test("Sequence"):
      test("##"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasMlirTest
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:      Referable[Bool] = io.ib0
            val b:      Referable[Bool] = io.ib1
            val concat: Sequence        = a.S ## b.S

            Assert(concat)
        SimpleSVA.mlirTest(SVASpecParameter(32))(out =>
          out.contains("ltl.concat") && !out.contains("ltl.clocked_delay")
        )
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 ##0 ib1"
        )

      test("###"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:       Referable[Bool] = io.ib0
            val b:       Referable[Bool] = io.ib1
            val delayed: Sequence        = a.S ### b.S

            Assert(delayed)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 ##1 ib1"
        )

      test("### nested in [*n] peels unit clock wrapper"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val s:   Sequence = io.ib0.S.*(0, Some(1)) ### io.ib1.S
            val rep: Sequence = s.*(2)

            Assert(rep)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) (ib0[*0:1] ##1 ib1)[*2]"
        )

      test("##n"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasMlirTest
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io = summon[Interface[SVASpecIO]]
            val a:       Referable[Bool] = io.ib0
            val b:       Referable[Bool] = io.ib1
            val delayed: Sequence        = posedge(io.clock)(a.S.##(5)(b.S))

            Assert(delayed)
        SimpleSVA.mlirTest(SVASpecParameter(32))(
          "firrtl.int.ltl.clocked_atom",
          "firrtl.int.ltl.clocked_delay",
          "firrtl.int.ltl.concat",
          "firrtl.int.verif.assert"
        )
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 ##5 ib1"
        )

      test("##[n:m]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:       Referable[Bool] = io.ib0
            val b:       Referable[Bool] = io.ib1
            val as:      Sequence        = a.S
            val bs:      Sequence        = b.S
            val delayed: Sequence        = as.##(1, Some(2))(bs)

            Assert(delayed)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 ##[1:2] ib1"
        )

      test("reject invalid ## ranges"):
        @generator
        object InvalidDelay
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasCompileErrorTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val as: Sequence = io.ib0.S
            val bs: Sequence = io.ib1.S

            val negativeDelay = intercept[IllegalArgumentException]:
              as.##(-1)(bs)
            assert(negativeDelay.getMessage.contains("delay (-1)"))

            val negativeMin = intercept[IllegalArgumentException]:
              as.##(-1, Some(2))(bs)
            assert(negativeMin.getMessage.contains("min (-1)"))

            val invertedRange = intercept[IllegalArgumentException]:
              as.##(2, Some(1))(bs)
            assert(invertedRange.getMessage.contains("max (1)"))
        InvalidDelay.compileErrorTest(SVASpecParameter(32))

      test("##[+]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S
            val bs:       Sequence        = b.S
            val delayed0: Sequence        = as.##(1, None)(bs)
            val delayed1: Sequence        = as ##+ bs

            Assert(delayed0, "assert0")
            Assert(delayed1, "assert1")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "assert0:",
          "assert1:",
          "@(posedge clock) ib0 ##[+] ib1"
        )

      test("##[*]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S
            val bs:       Sequence        = b.S
            val delayed0: Sequence        = as.##(0, None)(bs)
            val delayed1: Sequence        = as ##* bs

            Assert(delayed0, "assert0")
            Assert(delayed1, "assert1")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "assert0:",
          "assert1:",
          "@(posedge clock) ib0 ##[*] ib1"
        )

      test("[*n]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:       Referable[Bool] = io.ib0
            val seq:     Sequence        = a.S
            val delayed: Sequence        = seq * 1

            Assert(delayed)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0[*1]"
        )

      test("[*n:m]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:   Referable[Bool] = io.ib0
            val seq: Sequence        = a.S
            val rep: Sequence        = seq.*(1, Some(2))

            Assert(rep)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0[*1:2]"
        )

      test("[*n:$]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val seq:  Sequence        = a.S
            val rep0: Sequence        = seq.*(0, None) // [*0:$] -> [*]
            val rep1: Sequence        = seq.*(1, None) // [*1:$] -> [+]
            val rep2: Sequence        = seq.*(2, None) // [*2:$] -> [*2:$]

            Assert(rep0, "assert0")
            Assert(rep1, "assert1")
            Assert(rep2, "assert2")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"assert0: assert property (@(posedge clock) ib0[*]);",
          s"assert1: assert property (@(posedge clock) ib0[+]);",
          s"assert2: assert property (@(posedge clock) ib0[*2:$$]);"
        )

      test("[->n:m]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val seq:      Sequence        = a.S
            val sequence: Sequence        = seq.*->(1, 2)

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0[->1:2]"
        )

      test("[=n:m]"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val seq:      Sequence        = a.S
            val sequence: Sequence        = seq.*=(1, 2)

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0[=1:2]"
        )

      test("boolean occurrence operands and rejection"):
        @generator
        object BoolOccSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a            = io.ib0.S
            val b            = io.ib1.S
            Cover((a & b).*->(1, 1), "meet_g")
            Cover((a | b).*=(1, 2), "join_n")
            Cover((a intersect b).*->(1, 1), "both_g")
        BoolOccSVA.verilogTest(SVASpecParameter(32))(
          "meet_g: cover property (@(posedge clock) ib0 & ib1[->1]);",
          "join_n: cover property (@(posedge clock) ib0 | ib1[=1:2]);",
          "both_g: cover property (@(posedge clock) ib0 & ib1[->1]);"
        )

        @generator
        object BadMultiCycleOcc
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            Cover((io.ib0.S ### io.ib1.S).*->(1, 1))
        intercept[IllegalArgumentException] {
          BadMultiCycleOcc.verilogString(SVASpecParameter(32))
        }

        @generator
        object BadChainedOcc
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            Cover((io.ib0.S.*(1)).*->(1, 1))
        intercept[IllegalArgumentException] {
          BadChainedOcc.verilogString(SVASpecParameter(32))
        }

        @generator
        object BadCrossClockOcc
            extends Generator[MultiClockParameter, MultiClockLayers, MultiClockIO, MultiClockProbe]
            with HasVerilogTest:
          def architecture(parameter: MultiClockParameter) =
            val io           = summon[Interface[MultiClockIO]]
            given ClockEvent = posedge(io.clock0)
            val bClk1        = posedge(io.clock1)(io.ib1.S)
            Cover((io.ib0.S | bClk1).*=(1, 2))
        intercept[IllegalArgumentException] {
          BadCrossClockOcc.verilogString(MultiClockParameter(32))
        }

        @generator
        object BadCrossEdgeOcc
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val negA         = negedge(io.clock)(io.ib0.S)
            Cover(negA.*->(1, 1))
        intercept[IllegalArgumentException] {
          BadCrossEdgeOcc.verilogString(SVASpecParameter(32))
        }

      test("and"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S
            val bs:       Sequence        = b.S
            val sequence: Sequence        = as & bs

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0) and (@(posedge clock) ib1)"
        )

      test("intersect"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S * 3
            val bs:       Sequence        = b.S * 2
            val sequence: Sequence        = as intersect bs

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0[*3]) intersect (@(posedge clock) ib1[*2])"
        )

      test("or"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S
            val bs:       Sequence        = b.S
            val sequence: Sequence        = as | bs

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0) or (@(posedge clock) ib1)"
        )

      test("not"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val property: Property        = !a.S

            Assert(property)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"not (@(posedge clock) ib0)"
        )

      test("not immediate"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io = summon[Interface[SVASpecIO]]
            val a:    Referable[Bool] = io.ib0
            val prop: Property        = !a.I

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"not ib0"
        )

      test("throughout"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val bs:       Sequence        = b.S
            val sequence: Sequence        = a throughout bs

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0[*]) intersect (@(posedge clock) ib1)"
        )

      test("within"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:        Referable[Bool] = io.ib0
            val b:        Referable[Bool] = io.ib1
            val as:       Sequence        = a.S
            val bs:       Sequence        = b.S
            val sequence: Sequence        = as within bs

            Assert(sequence)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "(@(posedge clock) 1'h1 ##[*] ib0 ##[*] 1'h1)",
          "intersect (@(posedge clock) ib1)"
        )

    test("Property"):
      test("immediate implies"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io = summon[Interface[SVASpecIO]]
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val prop: Property        = a.I implies b.I

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"ib0 implies ib1"
        )

      test("|->"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as |-> bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0) |-> (@(posedge clock) ib1)"
        )
      test("|=>"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as |=> bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "(@(posedge clock) ib0 ##1 1'h1) |-> (@(posedge clock) ib1)"
        )
      test("|=> nullable antecedent"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val prop: Property        = a.S.*(0, Some(1)) |=> b.S

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "(@(posedge clock) ib0[*0:1] ##1 1'h1)",
          "|-> (@(posedge clock) ib1)"
        )
      test("concat hoists aliased clocks via CIRCT CanonicalizeLTLClocks"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io       = summon[Interface[SVASpecIO]]
            val clkAlias = Wire(Clock())
            clkAlias := io.clock
            val lhs  =
              given ClockEvent = posedge(clkAlias)
              io.ib0.S.*(0, Some(1))
            val prop =
              given ClockEvent = posedge(io.clock)
              lhs.##(1)(io.ib1.S)
            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0[*0:1] ##1 ib1"
        )
      test("implies"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as implies bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(@(posedge clock) ib0) implies (@(posedge clock) ib1)"
        )
      test("implies preserves nonvacuity on export"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a: Referable[Bool] = io.ib0
            val b: Referable[Bool] = io.ib1

            Cover((!a.S) implies b.S, "cov_neg_lhs")
            Cover((a.S |-> b.S) implies b.S, "cov_vac_lhs")
            Cover((a.S ### b.S) implies (a.S |-> b.S), "cov_seq_vac_rhs")
            Cover((a.S |-> b.S) implies (a.S ### b.S), "cov_vac_lhs_seq_rhs")
            Cover((a.S ### b.S) implies (b.S ### a.S), "cov_seq_seq")
        SimpleSVA.verilogTest(SVASpecParameter(32)) { raw =>
          val sv = raw.replaceAll("\\s+", " ")
          sv.contains("cov_neg_lhs: cover property (not (@(posedge clock) ib0) implies (@(posedge clock) ib1));") &&
          sv.contains(
            "cov_vac_lhs: cover property (((@(posedge clock) ib0) |-> (@(posedge clock) ib1)) implies (@(posedge clock) ib1));"
          ) &&
          sv.contains(
            "cov_seq_vac_rhs: cover property ((@(posedge clock) ib0 ##1 ib1) implies ((@(posedge clock) ib0) |-> (@(posedge clock) ib1)));"
          ) &&
          sv.contains(
            "cov_vac_lhs_seq_rhs: cover property (((@(posedge clock) ib0) |-> (@(posedge clock) ib1)) implies (@(posedge clock) ib0 ##1 ib1));"
          ) &&
          sv.contains(
            "cov_seq_seq: cover property ((@(posedge clock) ib0 ##1 ib1) implies (@(posedge clock) ib1 ##1 ib0));"
          )
        }
      test("property and"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Property        = !a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as & bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"not (@(posedge clock) ib0) and (@(posedge clock) ib1)"
        )
      test("property or"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Property        = !a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as | bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"not (@(posedge clock) ib0) or (@(posedge clock) ib1)"
        )
      test("property intersect"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Property        = !a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as intersect bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(not (@(posedge clock) ib0)) intersect (@(posedge clock) ib1)"
        )
      test("property overload result"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:              Referable[Bool] = io.ib0
            val b:              Referable[Bool] = io.ib1
            val lhs:            Sequence        = a.S
            val rhs:            Property        = !b.S
            val erasedLhs:      Property        = lhs & rhs
            val propertyToProp: Property        = (!a.S) & rhs

            Assert(erasedLhs, "assert0")
            Assert(propertyToProp, "assert1")
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"assert0: assert property ((@(posedge clock) ib0) and not (@(posedge clock) ib1));",
          s"assert1: assert property (not (@(posedge clock) ib0) and not (@(posedge clock) ib1));"
        )
      test("immediate sequence-like implication"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io = summon[Interface[SVASpecIO]]
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val prop: Property        = a.I |-> b.I

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"ib0 |-> ib1"
        )
      test("sequence assert keeps clocked operand as property"):
        @generator
        object SimpleSVA extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe] with HasMlirTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val prop: Sequence = io.ib0.S

            Assert(prop)
        SimpleSVA.mlirTest(SVASpecParameter(32))(out => out.contains("ltl.clocked_atom") && !out.contains("ltl.repeat"))

      test("iff"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as iff bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "(@(posedge clock) ib0) iff (@(posedge clock) ib1)"
        )
      test("#-#"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as #-# bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"(not ((@(posedge clock) ib0) |-> not (@(posedge clock) ib1)))"
        )
      test("#=#"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as #=# bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "not",
          "((@(posedge clock) ib0 ##1 1'h1) |-> not",
          "(@(posedge clock) ib1))"
        )
      test("#=# property rhs"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bp:   Property        = !b.S
            val prop: Property        = as #=# bp

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "not",
          "((@(posedge clock) ib0 ##1 1'h1) |-> not not",
          "(@(posedge clock) ib1))"
        )
      test("always"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val as:   Sequence        = a.S
            val prop: Property        = always(as)

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0 until 1'h0"
        )
      test("eventually"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val as:   Sequence        = a.S
            val base: Property        = !as
            val prop: Property        = eventually(base)

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) s_eventually not ib0"
        )
      test("until"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as until bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          s"@(posedge clock) ib0 until ib1"
        )
      test("untilWith"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a:    Referable[Bool] = io.ib0
            val b:    Referable[Bool] = io.ib1
            val as:   Sequence        = a.S
            val bs:   Sequence        = b.S
            val prop: Property        = as untilWith bs

            Assert(prop)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 until ib0 and ib1"
        )

    test("Clock"):
      test("Simple"):
        @generator
        object SimpleSVA
            extends Generator[SVASpecParameter, SVASpecLayers, SVASpecIO, SVASpecProbe]
            with HasVerilogTest:
          def architecture(parameter: SVASpecParameter) =
            val io           = summon[Interface[SVASpecIO]]
            given ClockEvent = posedge(io.clock)
            val a: Referable[Bool] = io.ib0
            val b: Referable[Bool] = io.ib1

            Assert(a.S ### b.S ### a.S ### b.S ### a.S)
        SimpleSVA.verilogTest(SVASpecParameter(32))(
          "@(posedge clock) ib0 ##1 ib1 ##1 ib0 ##1 ib1 ##1 ib0"
        )
      test("Asynchronous"):
        @generator
        object MultiClock
            extends Generator[MultiClockParameter, MultiClockLayers, MultiClockIO, MultiClockProbe]
            with HasMlirTest
            with HasVerilogTest:
          def architecture(parameter: MultiClockParameter) =
            val io = summon[Interface[MultiClockIO]]
            val a: Referable[Bool] = io.ib0
            val b: Referable[Bool] = io.ib1

            Assert(posedge(io.clock0)(a.S) ## negedge(io.clock1)(b.S))

        MultiClock.verilogTest(MultiClockParameter(32))(
          "(@(posedge clock0) ib0) ##0 (@(negedge clock1) ib1)"
        )
      test("Nested"):
        @generator
        object MultiClock
            extends Generator[MultiClockParameter, MultiClockLayers, MultiClockIO, MultiClockProbe]
            with HasVerilogTest:
          def architecture(parameter: MultiClockParameter) =
            val io = summon[Interface[MultiClockIO]]
            val a: Referable[Bool] = io.ib0
            val b: Referable[Bool] = io.ib1

            given ClockEvent = posedge(io.clock0)

            Assert(a.S ### negedge(io.clock1)(b.S) ### a.S)

        MultiClock.verilogTest(MultiClockParameter(32))(
          "@(posedge clock0) ib0 ##1 (@(negedge clock1) ib1) ##1 ib0"
        )
      test("Operator uses contextual clock"):
        @generator
        object MultiClock
            extends Generator[MultiClockParameter, MultiClockLayers, MultiClockIO, MultiClockProbe]
            with HasVerilogTest:
          def architecture(parameter: MultiClockParameter) =
            val io = summon[Interface[MultiClockIO]]
            val a: Referable[Bool] = io.ib0

            val atom     = posedge(io.clock0)(a.S)
            val repeated = negedge(io.clock1)(atom * 2)

            Assert(repeated)

        MultiClock.verilogTest(MultiClockParameter(32))(
          "@(negedge clock1) (@(posedge clock0) ib0)[*2]"
        )
