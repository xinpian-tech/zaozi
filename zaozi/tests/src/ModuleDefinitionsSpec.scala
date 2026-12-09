// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozitest

import java.lang.foreign.Arena
import scala.collection.mutable

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.magic.macros.generator
import me.jiuyang.zaozi.reftpe.Interface
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi, DialectApi as FirrtlDialect}
import org.llvm.circt.scalalib.capi.dialect.ltl.{given_DialectApi, DialectApi as LtlDialect}
import org.llvm.circt.scalalib.capi.dialect.verif.{given_DialectApi, DialectApi as VerifDialect}
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.mlir.scalalib.capi.ir.{
  given_ContextApi,
  given_ModuleApi,
  given_OperationApi,
  Context,
  ContextApi,
  Module as MlirModule
}
import utest.*

object ModuleDefinitionsSpec extends TestSuite:
  private final class RecordingCollector extends ModuleDefinitions:
    val seen  = mutable.ArrayBuffer.empty[(String, AnyRef, ujson.Value)]
    val built = mutable.LinkedHashMap.empty[String, Boolean]

    def define(
      name:              String,
      owner:             AnyRef,
      hardwareParameter: ujson.Value
    )(module:            => MlirModule
    )(
      using Arena
    ): Unit =
      seen += ((name, owner, hardwareParameter))
      if !built.contains(name) then
        val m = module
        try built(name) = m.getOperation.verify
        finally m.destroy()

  private def withContext[A](body: (Arena, Context) ?=> A): A =
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      given Context = summon[ContextApi].contextCreate
      try
        summon[FirrtlDialect].loadDialect
        summon[LtlDialect].loadDialect
        summon[VerifDialect].loadDialect
        body
      finally summon[Context].destroy()
    finally arena.close()

  private def withDirectory[A](body: os.Path => A): A =
    val directory = os.temp.dir(deleteOnExit = false)
    try body(directory)
    finally os.remove.all(directory)

  val tests = Tests:
    test("Elaborate.withDefinitions collects nested modules without writing bytecode files"):
      @generator
      object Leaf extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          io.o := io.i

      @generator
      object LeafExt
          extends VerilogWrapper[
            WidthSpecParameter,
            WidthSpecLayers,
            ParallelIO,
            WidthSpecProbe,
            MacroTestVerilogParams
          ]:
        def verilogModuleName(parameter: WidthSpecParameter): String                 = "CollectorExt"
        def verilogParameter(parameter: WidthSpecParameter):  MacroTestVerilogParams =
          MacroTestVerilogParams(parameter.width)

      @generator
      object Parent extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io  = summon[Interface[ParallelIO]]
          val g0  = Leaf.instantiate(parameter)
          val g1  = Leaf.instantiate(parameter)
          val ext = LeafExt.instantiate(parameter)
          g0.io.i  := io.i
          g1.io.i  := g0.io.o
          ext.io.i := g1.io.o
          io.o     := ext.io.o

      val p         = WidthSpecParameter(8)
      val collector = new RecordingCollector
      withDirectory { directory =>
        val before = os.list(directory)
        withContext {
          Elaborate.withDefinitions(collector) {
            Parent.dumpMlirbc(p)
          }
        }
        assert(
          os.list(directory) == before,
          collector.built.keySet == Set(Parent.moduleName(p), Leaf.moduleName(p), LeafExt.moduleName(p)),
          collector.built.values.forall(identity),
          collector.seen.exists { case (n, o, hp) =>
            n == Leaf.moduleName(p) && (o eq Leaf) && hp == Leaf.moduleParameter(p)
          },
          collector.seen.exists { case (n, o, hp) =>
            n == LeafExt.moduleName(p) && (o eq LeafExt) && hp == LeafExt.moduleParameter(p)
          }
        )
      }

    test("Elaborate.withDefinitions restores previous collector after an exception"):
      @generator
      object Leaf extends Generator[WidthSpecParameter, WidthSpecLayers, ParallelIO, WidthSpecProbe]:
        def architecture(parameter: WidthSpecParameter) =
          val io = summon[Interface[ParallelIO]]
          io.o := io.i

      val p      = WidthSpecParameter(8)
      val outer  = new RecordingCollector
      val inner  = new RecordingCollector
      val marker = new IllegalStateException("collector boom")

      withContext {
        Elaborate.withDefinitions(outer) {
          val caught = intercept[IllegalStateException] {
            Elaborate.withDefinitions(inner) {
              throw marker
            }
          }
          assert(caught eq marker)
          Leaf.dumpMlirbc(p)
        }
      }
      assert(inner.seen.isEmpty, outer.built.keySet == Set(Leaf.moduleName(p)))

      withDirectory { directory =>
        val result = Elaborate(Leaf, p, directory)
        assert(result.modules.keySet == Set(Leaf.moduleName(p)), os.exists(result.modules(Leaf.moduleName(p))))
      }
