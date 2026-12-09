// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozitest

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.magic.macros.generator
import me.jiuyang.zaozi.reftpe.Interface
import utest.*

case class UnsortedVerilogParams(Z_WIDTH: Int, A_MODE: String, M_DEPTH: Int) extends VerilogParameter
case class SortedVerilogParams(A_MODE: String, M_DEPTH: Int, Z_WIDTH: Int)   extends VerilogParameter

object VerilogWrapperSpec extends TestSuite:
  private def withDirectory[A](body: os.Path => A): A =
    val directory = os.temp.dir(deleteOnExit = false)
    try body(directory)
    finally os.remove.all(directory)

  val tests = Tests:
    test("VerilogWrapper sorts extmodule parameters and hashes named values independent of field order"):
      @generator
      object UnsortedWrapper
          extends VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            UnsortedVerilogParams
          ]:
        def verilogModuleName(parameter: WidthSpecParameter): String                = "MultiParamExt"
        def verilogParameter(parameter: WidthSpecParameter):  UnsortedVerilogParams =
          UnsortedVerilogParams(Z_WIDTH = parameter.width, A_MODE = "fast", M_DEPTH = 16)

      @generator
      object SortedWrapper
          extends VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            SortedVerilogParams
          ]:
        def verilogModuleName(parameter: WidthSpecParameter): String              = "MultiParamExt"
        def verilogParameter(parameter: WidthSpecParameter):  SortedVerilogParams =
          SortedVerilogParams(A_MODE = "fast", M_DEPTH = 16, Z_WIDTH = parameter.width)

      @generator
      object Top extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io  = summon[Interface[ParallelIO]]
          val ext = UnsortedWrapper.instantiate(parameter)
          ext.io.i := io.i
          io.o     := ext.io.o

      val p = WidthSpecParameter(8)
      assert(UnsortedWrapper.moduleName(p) == SortedWrapper.moduleName(p))

      withDirectory { directory =>
        val result  = Elaborate(Top, p, directory)
        val extName = UnsortedWrapper.moduleName(p)
        val extFile = result.modules(extName)
        val ir      = os.proc("circt-opt", extFile).call().out.text()
        val extLine = ir.linesIterator.find(_.contains(s"firrtl.extmodule @$extName")).get
        val idxA    = extLine.indexOf("A_MODE")
        val idxM    = extLine.indexOf("M_DEPTH")
        val idxZ    = extLine.indexOf("Z_WIDTH")
        assert(idxA > 0, idxA < idxM, idxM < idxZ)
      }

    test("Elaborate deduplicates matching moduleParameter and rejects conflicting moduleName definitions"):
      @generator
      object CollidingA
          extends VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            UnsortedVerilogParams
          ]:
        override def moduleName(parameter: WidthSpecParameter): String                = "SharedExt"
        def verilogModuleName(parameter:   WidthSpecParameter): String                = "SharedExt"
        def verilogParameter(parameter: WidthSpecParameter):    UnsortedVerilogParams =
          UnsortedVerilogParams(Z_WIDTH = parameter.width, A_MODE = "fast", M_DEPTH = 16)

      @generator
      object CollidingB
          extends VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            UnsortedVerilogParams
          ]:
        override def moduleName(parameter: WidthSpecParameter): String                = "SharedExt"
        def verilogModuleName(parameter:   WidthSpecParameter): String                = "SharedExt"
        def verilogParameter(parameter: WidthSpecParameter):    UnsortedVerilogParams =
          UnsortedVerilogParams(Z_WIDTH = parameter.width, A_MODE = "fast", M_DEPTH = 16)

      @generator
      object SameNameDiffParamTop extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          val a  = CollidingA.instantiate(WidthSpecParameter(8))
          val b  = CollidingA.instantiate(WidthSpecParameter(16))
          a.io.i := io.i
          b.io.i := a.io.o
          io.o   := b.io.o

      @generator
      object SameNameDiffOwnerTop extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          val a  = CollidingA.instantiate(parameter)
          val b  = CollidingB.instantiate(parameter)
          a.io.i := io.i
          b.io.i := a.io.o
          io.o   := b.io.o

      withDirectory { directory =>
        val p  = WidthSpecParameter(8)
        val e1 = intercept[IllegalArgumentException] { Elaborate(SameNameDiffParamTop, p, directory) }
        assert(e1.getMessage.contains("SharedExt"))
        val e2 = intercept[IllegalArgumentException] { Elaborate(SameNameDiffOwnerTop, p, directory) }
        assert(e2.getMessage.contains("SharedExt"))
      }
