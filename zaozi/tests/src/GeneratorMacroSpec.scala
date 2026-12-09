// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozitest

import me.jiuyang.zaozi.{Generator as AliasedGenerator, VerilogParameter, VerilogWrapper as AliasedVerilogWrapper}
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.magic.macros.generator
import me.jiuyang.zaozi.reftpe.Interface
import utest.*

case class MacroTestVerilogParams(WIDTH: Int) extends VerilogParameter

trait IndirectBaseGenerator
    extends me.jiuyang.zaozi.Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]

trait IndirectBaseVerilogWrapper
    extends me.jiuyang.zaozi.VerilogWrapper[
      WidthSpecParameter,
      WidthSpecLayers,
      ParallelIO,
      WidthSpecProbe,
      MacroTestVerilogParams
    ]

object GeneratorMacroSpec extends TestSuite:
  private def withDirectory[A](body: os.Path => A): A =
    val directory = os.temp.dir(deleteOnExit = false)
    try body(directory)
    finally os.remove.all(directory)

  val tests = Tests:
    test("@generator resolves qualified, renamed, and indirect Generator and VerilogWrapper bases"):
      @generator
      object QualifiedGen
          extends me.jiuyang.zaozi.Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          io.o := io.i

      @generator
      object AliasedGen extends AliasedGenerator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          io.o := io.i

      @generator
      object IndirectGen extends IndirectBaseGenerator:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          io.o := io.i

      @generator
      object QualifiedWrapper
          extends me.jiuyang.zaozi.VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            MacroTestVerilogParams
          ]:
        def verilogModuleName(parameter: WidthSpecParameter): String                 = "QualifiedExt"
        def verilogParameter(parameter: WidthSpecParameter):  MacroTestVerilogParams =
          MacroTestVerilogParams(parameter.width)

      @generator
      object AliasedWrapper
          extends AliasedVerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            MacroTestVerilogParams
          ]:
        def verilogModuleName(parameter: WidthSpecParameter): String                 = "AliasedExt"
        def verilogParameter(parameter: WidthSpecParameter):  MacroTestVerilogParams =
          MacroTestVerilogParams(parameter.width)

      @generator
      object IndirectWrapper extends IndirectBaseVerilogWrapper:
        def verilogModuleName(parameter: WidthSpecParameter): String                 = "IndirectExt"
        def verilogParameter(parameter: WidthSpecParameter):  MacroTestVerilogParams =
          MacroTestVerilogParams(parameter.width)

      val p = WidthSpecParameter(8)
      assert(
        QualifiedGen.parseParameter(Seq("--width", "8")) == p,
        AliasedGen.parseParameter(Seq("--width", "8")) == p,
        IndirectGen.parseParameter(Seq("--width", "8")) == p,
        QualifiedWrapper.parseParameter(Seq("--width", "8")) == p,
        AliasedWrapper.parseParameter(Seq("--width", "8")) == p,
        IndirectWrapper.parseParameter(Seq("--width", "8")) == p
      )
      val _: WidthSpecLayers = IndirectGen.layers(p)
      val _: ParallelIO      = IndirectGen.interface(p)
      val _: WidthSpecProbe  = IndirectGen.probe(p)
      val _: WidthSpecLayers = IndirectWrapper.layers(p)
      val _: ParallelIO      = IndirectWrapper.interface(p)
      val _: WidthSpecProbe  = IndirectWrapper.probe(p)

      @generator
      object Top extends IndirectBaseGenerator:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          val g0 = QualifiedGen.instantiate(parameter)
          val g1 = AliasedGen.instantiate(parameter)
          val g2 = IndirectGen.instantiate(parameter)
          val w0 = QualifiedWrapper.instantiate(parameter)
          val w1 = AliasedWrapper.instantiate(parameter)
          val w2 = IndirectWrapper.instantiate(parameter)
          g0.io.i := io.i
          g1.io.i := g0.io.o
          g2.io.i := g1.io.o
          w0.io.i := g2.io.o
          w1.io.i := w0.io.o
          w2.io.i := w1.io.o
          io.o    := w2.io.o

      withDirectory { directory =>
        val result = Elaborate(Top, p, directory)
        assert(result.top == Top.moduleName(p))
        assert(
          Set(
            Top.moduleName(p),
            QualifiedGen.moduleName(p),
            AliasedGen.moduleName(p),
            IndirectGen.moduleName(p),
            QualifiedWrapper.moduleName(p),
            AliasedWrapper.moduleName(p),
            IndirectWrapper.moduleName(p)
          ).subsetOf(result.modules.keySet)
        )
      }
