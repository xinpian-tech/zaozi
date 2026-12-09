package me.jiuyang.syntheke.circt

import java.lang.foreign.Arena
import _root_.examples.probes.{Emitter, EmitterDV, EmitterIO, EmitterLayers, EmitterP}
import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.zaozi.zaozi
import me.jiuyang.zaozi.{Generator, Layer}
import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlNameKind, given}
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, InstanceChoiceApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, LocationApi, Operation, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

object GeneratorLayersSpec extends ElaborationTestSuite:
  private def designs[FP](definition: GeneratorDefinition[FP], parameter: FP) =
    val leaf = wrapper("Leaf") {
      val emitter = generator(definition) { parameters(_ => Right(parameter)) }
      EmptyTuple
    }.negotiate
    val top  = wrapper("Top") {
      val child = leaf.instantiate()
      EmptyTuple
    }.negotiate
    (leaf, top)

  private final class LayeredEmitter(declared: Seq[Layer])
      extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
    export Emitter.{architecture, interface, main, parseParameter, probe}
    def layers(p: EmitterP) = new EmitterLayers(p):
      override def layers = declared

  private object TraceCell extends CirctGenerator[Boolean]("TraceCell"):
    def instantiate(
      selectable:   Boolean,
      instanceName: String,
      loc:          SourceLoc,
      definitions:  ModuleDefinitions
    )(
      using Arena,
      Context,
      Block
    ): Operation =
      val layers   = Seq(Seq("Debug", "Trace"))
      val kind     = FirrtlNameKind.Interesting
      val location = summon[LocationApi].locationUnknownGet
      val op       =
        if selectable then
          summon[InstanceChoiceApi]
            .op(
              Seq(name, "AlternateTrace"),
              "TraceMode",
              Seq("Alternate"),
              instanceName,
              kind,
              location,
              Seq.empty,
              layers
            )
            .operation
        else summon[InstanceApi].op(name, instanceName, kind, location, Seq.empty, layers).operation
      op.appendToBlock()
      op

  val tests = Tests {
    test("wrappers inherit generator layers without a published probe") {
      val (leaf, top)        = designs(zaozi(Emitter), EmitterP(8, delayed = false))
      assert(leaf.portPlans.isEmpty, top.portPlans.isEmpty)
      val (directory, units) = elaborateDesigns(Seq(top))
      assert(units.map(_("circuit").str) == Vector("Leaf", "Top"))
      units.foreach { unit =>
        val rootFile = unitFiles(directory, unit).head
        val ir       = os.proc("circt-opt", rootFile).call().out.text()
        val layers   = ir.linesIterator.map(_.trim).collect { case s"firrtl.layer @$name bind {" => name }.toVector
        assert(layers == Vector("Debug"))
      }
    }

    test("layers on native instances and instance choices reach enclosing wrappers") {
      for selectable <- Seq(false, true) do
        val (_, top)           = designs(TraceCell, selectable)
        val (directory, units) = elaborateDesigns(Seq(top))
        val files              = units.map(unit => unitFiles(directory, unit).head)
        val ir                 = os
          .proc("firld", "--no-mangle", "--base-circuit=Top", files)
          .call()
          .out
          .text()
        for name <- Seq("Leaf", "Top") do
          val header = ir.linesIterator.find(_.contains(s"firrtl.module @$name(")).get
          assert(header.contains("layers = [@Debug::@Trace]"))
    }

    test("layer declaration order and shared short names produce reproducible bytecode") {
      val layers                          = Seq(Layer("Verify", Seq(Layer("Trace"))), Layer("Debug", Seq(Layer("Trace"), Layer("Checks"))))
      def elaborate(declared: Seq[Layer]) =
        val (_, top) = designs(zaozi(new LayeredEmitter(declared)), EmitterP(8, delayed = false))
        elaborateDesigns(Seq(top))

      val (firstDir, first)   = elaborate(layers)
      val (secondDir, second) = elaborate(layers.reverse.map(layer => layer.copy(children = layer.children.reverse)))
      assert(first == second)
      for unit <- first; file <- unitFiles(firstDir, unit) do
        val other        = secondDir / unit("circuit").str / file.last
        assert(java.nio.file.Files.mismatch(file.toNIO, other.toNIO) == -1L)
        val ir           = os.proc("circt-opt", file).call().out.text()
        val declarations =
          ir.linesIterator.map(_.trim).collect { case s"firrtl.layer @$layer bind {" => layer }.toVector
        assert(declarations == Vector("Debug", "Checks", "Trace", "Verify", "Trace"))
        assert(ir.contains("layers = [@Debug::@Checks, @Debug::@Trace, @Verify::@Trace]"))
    }
  }
