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
