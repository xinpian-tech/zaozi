package me.jiuyang.syntheke.circt

import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.zaozi.zaozi
import me.jiuyang.zaozi.{DVBundle, Generator, HWBundle, LayerInterface, Parameter, VerilogParameter, VerilogWrapper}
import me.jiuyang.zaozi.default.{generator as _, *, given}
import upickle.default.{readwriter, writeJs, ReadWriter}
import utest.*

import java.lang.foreign.Arena
import java.nio.file.Files
import scala.util.Using

object ModuleNamesSpec extends ElaborationTestSuite:
  final class Width(val bits: Int)
  case class Config(width: Width)(val tag: Int) extends Parameter
  object Config:
    def apply(tag: Int = 0): Config = Config(new Width(8))(tag)
    given ReadWriter[Config] = readwriter[(Int, Int)].bimap(
      p => (p.width.bits, p.tag),
      (bits, tag) => Config(new Width(bits))(tag)
    )
  class Pins(p: Config) extends HWBundle(p)
  class Layers(p: Config) extends LayerInterface(p):
    def layers = Seq.empty
  class Probes(p: Config) extends DVBundle[Config, Layers](p)

  trait Cell extends Generator[Config, Layers, Pins, Probes]:
    def interface(p:         Config) = new Pins(p)
    def layers(p:            Config) = new Layers(p)
    def probe(p:             Config) = new Probes(p)
    def architecture(p:      Config) = ()
    def parseParameter(args: Seq[String]) = Config()
    def main(args:           Array[String]): Unit = ()

  object LeftLibrary:
    object Pipe extends Cell
  object RightLibrary:
    object Pipe extends Cell

  object BothPipes extends Cell:
    override def architecture(p: Config) =
      val first  = LeftLibrary.Pipe.instantiate(p)
      val second = RightLibrary.Pipe.instantiate(p)

  object WireCell extends Cell:
    override def moduleName(p: Config): String = "Core"

  object RepeatedPipe extends Cell:
    override def architecture(p: Config) =
      val first  = WireCell.instantiate(p)
      val second = WireCell.instantiate(Config(new Width(p.width.bits))(p.tag))

  object ConflictingPipe extends Cell:
    override def architecture(p: Config) =
      val first  = WireCell.instantiate(p)
      val second = WireCell.instantiate(Config(p.width)(p.tag + 1))

  case class BlackBoxParam(WIDTH: Int, MODE: String)          extends VerilogParameter
  case class ReorderedBlackBoxParam(MODE: String, WIDTH: Int) extends VerilogParameter

  object ExternalCell extends VerilogWrapper[Config, Layers, Pins, Probes, VerilogParameter]:
    def verilogModuleName(p: Config) = "ExternalCell"
    def verilogParameter(p: Config): VerilogParameter =
      if p.tag == 0 then BlackBoxParam(p.width.bits, "run") else ReorderedBlackBoxParam("run", p.width.bits)
    export WireCell.{interface, layers, main, parseParameter, probe}

  object ExternalHost extends Cell:
    override def architecture(p: Config) =
      val instance = ExternalCell.instantiate(p)

  private def design(name: String, cell: Cell, config: Config = Config()) = wrapper(name) {
    val gen = generator(zaozi(cell)) { parameters(_ => Right(config)) }
    EmptyTuple
  }.negotiate

  val tests = Tests {
    test("native module names hash the hardware parameter value") {
      val first   = Config(1)
      val again   = Config(1)
      val cell    = LeftLibrary.Pipe
      assert(cell.moduleName(first) == cell.moduleName(again), cell.moduleName(first) != cell.moduleName(Config(2)))
      val byWidth = new Cell:
        override def moduleParameter(p: Config): ujson.Value =
          val fields = Seq("width" -> ujson.Num(p.width.bits), "type" -> ujson.Str("cell"))
          ujson.Obj.from(if p.tag == 0 then fields else fields.reverse)
      assert(byWidth.moduleName(Config(0)) == byWidth.moduleName(Config(1)))
    }

    test("standalone Zaozi elaboration rejects conflicting definitions of the same name") {
      val generators = intercept[IllegalArgumentException] {
        me.jiuyang.zaozi.default.Elaborate(BothPipes, Config(), freshOutputDir())
      }
      assert(generators.getMessage.contains("LeftLibrary"), generators.getMessage.contains("RightLibrary"))
      val parameters = intercept[IllegalArgumentException] {
        me.jiuyang.zaozi.default.Elaborate(ConflictingPipe, Config(), freshOutputDir())
      }
      assert(
        parameters.getMessage.contains("Core"),
        parameters.getMessage.contains("[8,0]"),
        parameters.getMessage.contains("[8,1]")
      )
    }

    test("a nested generator cannot replace its root or an imported wrapper") {
      val moduleName = WireCell.moduleName(Config())
      val root       =
        intercept[ElaborationException](elaborateDesigns(Seq(design(moduleName, RepeatedPipe))))
      val child      = wrapper(moduleName) { EmptyTuple }.negotiate
      val parent     = wrapper("System") {
        val imported = child.instantiate()
        val local    = generator(zaozi(RepeatedPipe)) { parameters(_ => Right(Config())) }
        EmptyTuple
      }.negotiate
      val imported   = intercept[ElaborationException](elaborateDesigns(Seq(parent)))
      for error <- Seq(root, imported) do
        assert(error.getMessage.contains(s"wrapper '$moduleName'"), error.getMessage.contains("WireCell"))
      assert(imported.getMessage.contains("wrapper 'System'"))
    }

    test("a generator cannot emit a module named after another root in either root order") {
      val moduleName = WireCell.moduleName(Config())
      val root       = wrapper(moduleName) { EmptyTuple }.negotiate
      val system     = design("System", RepeatedPipe)
      for roots <- Seq(Seq(system, root), Seq(root, system)) do
        val workingDir = freshOutputDir()
        val directory  = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), workingDir)
        val error      = intercept[ElaborationException](elaborateDesigns(roots, workingDir))
        assert(error.getMessage.contains(s"wrapper '$moduleName'"), error.getMessage.contains("WireCell"))
        assert(!os.exists(directory / "System" / s"$moduleName.mlirbc"))
    }

    test("distinct frozen wrappers cannot declare the same FIRRTL symbol") {
      def top    = wrapper("Top") { EmptyTuple }.negotiate
      val first  = top
      val second = top
      assert(first != second)
      for roots <- Seq(Seq(first, second), Seq(second, first)) do
        val err = intercept[ElaborationException](elaborateDesigns(roots))
        assert(err.getMessage.contains("FIRRTL module 'Top'"), err.getMessage.contains("wrapper 'Top'"))
    }

    test("root and child instance order give byte-identical build artifacts") {
      val common                = wrapper("Common") { EmptyTuple }.negotiate
      def branch(name: String)  = wrapper(name) {
        val shared = common.instantiate()
        EmptyTuple
      }.negotiate
      val east                  = branch("East")
      val west                  = branch("West")
      val spare                 = wrapper("Spare") { EmptyTuple }.negotiate
      val placements            = Vector("eastB" -> east, "eastA" -> east, "aWest" -> west)
      def hub(reverse: Boolean) = wrapper("Hub") {
        for (name, child) <- (if reverse then placements.reverse else placements) do
          child.instantiate()(
            using name = name
          )
        EmptyTuple
      }.negotiate

      val first                = hub(reverse = false)
      val reversed             = hub(reverse = true)
      val (baseline, expected) = elaborateDesigns(Seq(first, spare))
      assert(expected.map(_("circuit").str) == Vector("Common", "Spare", "East", "West", "Hub"))
      assert(expected.last("dependencies") == ujson.Arr("East", "West"))
      for roots <- Seq(Seq(spare, first, spare), Seq(reversed, spare), Seq(west, spare, reversed, common)) do
        val (directory, units) = elaborateDesigns(roots)
        assert(
          units == expected,
          Files.mismatch((baseline / "metadata.json").toNIO, (directory / "metadata.json").toNIO) == -1L
        )
        for
          unit            <- units
          (before, after) <- unitFiles(baseline, unit).zip(unitFiles(directory, unit))
        do assert(Files.mismatch(before.toNIO, after.toNIO) == -1L)
    }

    test("one wrapper can export Zaozi definitions with the same short name") {
      val left  = ("left", LeftLibrary.Pipe, Config(0))
      val right = ("right", RightLibrary.Pipe, Config(1))
      for placements <- Seq(Seq(left, right), Seq(right, left)) do
        val top = wrapper("Top") {
          for (instance, cell, config) <- placements do
            generator(zaozi(cell))(
              using name = instance
            ) { parameters(_ => Right(config)) }
          EmptyTuple
        }.negotiate

        val names    = placements.map((_, cell, _) => cell.getClass.getName)
        val topology = writeJs(top.spec).obj("modules").arr.filter(_("kind").str == "generator")
        val records  = writeJs(top.generatorModules).arr
        assert(topology.map(_("generator").str) == names, records.map(_("generator").str) == names)

        val files = placements.map((_, cell, config) => s"${cell.moduleName(config)}.mlirbc")
        val unit  = elaborateDesigns(Seq(top)).units.head
        assert(unit("files").arr.map(_.str) == ("Top.mlirbc" +: files.sorted))
    }

    test("distinct generators claiming one name fail inside a generator and across roots") {
      val nested =
        intercept[ElaborationException](elaborateDesigns(Seq(design("Nested", BothPipes))))
      val a      = design("ChipA", LeftLibrary.Pipe)
      val b      = design("ChipB", RightLibrary.Pipe)
      val cross  = intercept[ElaborationException](elaborateDesigns(Seq(a, b)))
      for error <- Seq(nested, cross) do
        assert(error.getMessage.contains("FIRRTL module 'Pipe_"))
        assert(error.getMessage.contains("LeftLibrary"), error.getMessage.contains("RightLibrary"))
      assert(cross.getMessage.contains("ChipA"), cross.getMessage.contains("ChipB"))
      assert(elaborateDesigns(Seq(b)).units.size == 1)
    }

    test("different full parameters claiming Core fail on the second request") {
      val within =
        intercept[ElaborationException](elaborateDesigns(Seq(design("Top", ConflictingPipe))))
      val a      = design("ChipA", WireCell, Config(0))
      val b      = design("ChipB", RepeatedPipe, Config(1))
      val cross  = intercept[ElaborationException](elaborateDesigns(Seq(a, b)))
      for error <- Seq(within, cross) do
        assert(error.getMessage.contains("FIRRTL module 'Core'"), error.getMessage.contains("WireCell"))
        assert(error.getMessage.contains("[8,0]"), error.getMessage.contains("[8,1]"))
      assert(cross.getMessage.contains("ChipA"), cross.getMessage.contains("ChipB"))
    }

    test("metadata.json lists only the units of a completed call") {
      val workingDir         = freshOutputDir()
      val (directory, empty) = elaborateDesigns(Seq.empty, workingDir)
      def manifest           = ujson.read(os.read(directory / "metadata.json"))
      assert(empty.isEmpty, manifest == ujson.Arr())

      val a = design("A", WireCell)
      intercept[ElaborationException](elaborateDesigns(Seq(a, design("Broken", ConflictingPipe)), workingDir))
      assert(os.isFile(directory / "A" / "A.mlirbc"), manifest == ujson.Arr())

      val units = elaborateDesigns(Seq(a), workingDir).units
      assert(units.map(_("circuit").str) == Vector("A"), manifest == ujson.Arr.from(units))
    }

    test("a nested module's bytecode file outlives its generator arena") {
      val workingDir = freshOutputDir()
      val directory  = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), workingDir)
      object Host extends Cell:
        override def architecture(p: Config) =
          Using.resource(Arena.ofConfined()) { arena =>
            given Arena = arena
            val nested  = WireCell.instantiate(p)
            assert(os.isFile(directory / "Top" / "Core.mlirbc"))
          }

      val unit     = os.dynamicPwd.withValue(workingDir)(Elaborator.elaborate(Seq(design("Top", Host)))).head
      val files    = unitFiles(directory, unit)
      val expected =
        Vector("Top.mlirbc", "Core.mlirbc", s"${Host.moduleName(Config())}.mlirbc").map(directory / "Top" / _)
      assert(files == expected, os.list(directory / "Top").toSet == files.toSet)
      val linked   = os.proc("firld", "--no-mangle", "--base-circuit=Top", files).call().out.text()
      assert(linked.contains("firrtl.module @Core("), linked.contains("firrtl.instance nested interesting_name @Core("))
    }

    test("external module declarations check their full parameters") {
      val a                                      = design("A", ExternalHost, Config(0))
      val b                                      = design("B", ExternalHost, Config(1))
      val file                                   = s"${ExternalCell.moduleName(Config(0))}.mlirbc"
      def declaration(design: ResolvedDesign[?]) =
        val (directory, units) = elaborateDesigns(Seq(design))
        unitFiles(directory, units.head).find(_.last == file).get
      val first                                  = declaration(a)
      val again                                  = declaration(b)
      assert(Files.mismatch(first.toNIO, again.toNIO) == -1L)
      val error                                  = intercept[ElaborationException](elaborateDesigns(Seq(a, b))).getMessage
      assert(error.contains("ExternalCell"), error.contains("[8,0]"), error.contains("[8,1]"))
    }

    test("the adapter shares equal hardware parameters and exports the source configurations") {
      object WidthCell extends Cell:
        override def moduleParameter(p: Config): ujson.Value = ujson.Num(p.width.bits)
      val cell = zaozi(WidthCell)
      val top   = wrapper("Top") {
        val first = generator(cell) { parameters(_ => Right(Config(0))) }
        val alias = generator(cell) { parameters(_ => Right(Config(1))) }
        val wide  = generator(cell) { parameters(_ => Right(Config(new Width(16))(1))) }
        EmptyTuple
      }.negotiate
      val files = elaborateDesigns(Seq(top)).units.head("files").arr
      assert(files.count(_.str.startsWith("WidthCell")) == 2)
      assert(
        writeJs(top.generatorModules) == ujson.Arr(
          ujson.Obj("instancePath" -> ujson.Arr("first"), "generator" -> cell.name, "fullParam" -> ujson.Arr(8, 0)),
          ujson.Obj("instancePath" -> ujson.Arr("alias"), "generator" -> cell.name, "fullParam" -> ujson.Arr(8, 1)),
          ujson.Obj("instancePath" -> ujson.Arr("wide"), "generator"  -> cell.name, "fullParam" -> ujson.Arr(16, 1))
        )
      )
    }

    test("direct and nested instances share the native module definition in either declaration order") {
      val param = Config()

      def top(hostParam: Config, reverse: Boolean) = wrapper("Top") {
        val cells = Seq(("direct", WireCell, param), ("host", RepeatedPipe, hostParam))
        for (name, cell, config) <- (if reverse then cells.reverse else cells) do
          generator(zaozi(cell))(
            using name = name
          ) { parameters(_ => Right(config)) }
        EmptyTuple
      }.negotiate

      val hostFile = s"${RepeatedPipe.moduleName(param)}.mlirbc"
      for reverse <- Seq(false, true) do
        val (directory, units) = elaborateDesigns(Seq(top(param, reverse)))
        assert(units.head("files") == ujson.Arr("Top.mlirbc", "Core.mlirbc", hostFile))
        for (file, instances) <- Seq("Top.mlirbc" -> Seq("direct"), hostFile -> Seq("first", "second")) do
          val ir = os.proc("circt-opt", directory / "Top" / file).call().out.text()
          for instance <- instances do assert(ir.contains(s"firrtl.instance $instance interesting_name @Core("))

        val error = intercept[ElaborationException](
          elaborateDesigns(Seq(top(Config(1), reverse)))
        ).getMessage
        assert(error.contains("FIRRTL module 'Core'"), error.contains("[8,0]"), error.contains("[8,1]"))
    }

    test("direct and nested instances in different roots each emit the native module") {
      val direct = design("Direct", WireCell)
      val nested = design("Nested", RepeatedPipe)
      for roots <- Seq(Seq(direct, nested), Seq(nested, direct)) do
        val (directory, units) = elaborateDesigns(roots)
        val cores              = units.map(unit => unitFiles(directory, unit).find(_.last == "Core.mlirbc").get)
        assert(cores(0) != cores(1), Files.mismatch(cores(0).toNIO, cores(1).toNIO) == -1L)
    }

    test("repeated instances share one local definition and each unit receives its own link input") {
      val a     = wrapper("A") {
        val first  = generator(zaozi(RepeatedPipe)) { parameters(_ => Right(Config())) }
        val second = generator(zaozi(RepeatedPipe)) { parameters(_ => Right(Config())) }
        EmptyTuple
      }.negotiate
      val units = elaborateDesigns(Seq(a, design("B", RepeatedPipe), a)).units
      val files = units.map(_("files").arr.toVector.map(_.str))
      assert(files.map(_.head) == Vector("A.mlirbc", "B.mlirbc"))
      assert(files(0).tail == files(1).tail, files.forall(_.size == 3))
      assert(files(0)(1) == "Core.mlirbc")
      assert(files(0)(2).startsWith("RepeatedPipe_"))
    }
  }
