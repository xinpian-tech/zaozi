package examples.probes

import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.circt.ElaborationTestSuite
import me.jiuyang.syntheke.zaozi.{zaozi, Probe, ProbeIO, ZaoziProbeContract}
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{generator as hwGenerator, *, given}
import me.jiuyang.zaozi.reftpe.{Interface, Node, ProbeInterface}
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.Context
import upickle.default.{writeJs, ReadWriter, Writer}
import utest.*

import java.lang.foreign.Arena
import scala.compiletime.testing.typeChecks

class TraceWord(val width: Int) extends Bundle with CanProbe:
  val word = Aligned(UInt(width))

case class EmitterP(width: Int, delayed: Boolean) extends Parameter derives ReadWriter
class EmitterIO(p: EmitterP)                      extends HWBundle(p)
class EmitterLayers(p: EmitterP)                  extends LayerInterface(p):
  def layers = Seq(Layer("Debug"))
class EmitterDV(parameter: EmitterP)              extends DVBundle[EmitterP, EmitterLayers](parameter):
  val current = ProbeRead(new TraceWord(parameter.width), layers("Debug"))
  val delayed = Option.when(parameter.delayed)(ProbeRead(new TraceWord(parameter.width + 1), layers("Debug")))

@hwGenerator
object Emitter extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
  def architecture(p: EmitterP) =
    val dv = summon[ProbeInterface[EmitterDV]]
    layer("Debug"):
      val current = Wire(new TraceWord(p.width))
      current.word := 1.U(p.width)
      dv.current <== current
      if p.delayed then
        val delayed = Wire(new TraceWord(p.width + 1))
        delayed.word := 2.U(p.width + 1)
        dv.delayed.get <== delayed

enum ReadMode derives ReadWriter:
  case Forward, Mute

case class ObserverP(sources: Vector[Probe[TraceWord]], mode: ReadMode) extends Parameter derives Writer
class ObserverIO(p: ObserverP)                                          extends ProbeIO(p, p.sources*)
class ObserverLayers(p: ObserverP)                                      extends LayerInterface(p):
  def layers = Seq.empty
class ObserverDV(p: ObserverP)                                          extends DVBundle[ObserverP, ObserverLayers](p)

object Observer extends Generator[ObserverP, ObserverLayers, ObserverIO, ObserverDV]:
  def interface(p:         ObserverP) = new ObserverIO(p)
  def layers(p:            ObserverP) = new ObserverLayers(p)
  def probe(p:             ObserverP) = new ObserverDV(p)
  private def catalogRequired:             Nothing   = throw UnsupportedOperationException("ObserverP requires a live probe handle")
  def parseParameter(args: Seq[String]):   ObserverP = catalogRequired
  def main(args:           Array[String]): Unit      = catalogRequired

  def architecture(p: ObserverP) =
    val io = summon[Interface[ObserverIO]]
    assert(io.getType.elements.map(_.name) == p.sources.map(_.port.portName).distinct)
    p.sources.foreach { source =>
      val word = Wire(UInt(source.dataType.width))
      p.mode match
        case ReadMode.Forward =>
          val trace: Node[TraceWord] = source.read(io)
          word := trace.word
        case ReadMode.Mute    => word := 0.U(source.dataType.width)
    }

object ProbeContractSpec extends ElaborationTestSuite:
  val tests = Tests {
    test("the Zaozi adapter rejects a probe nested in a payload") {
      object NestedEmitter extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
        export Emitter.{architecture, interface, layers, main, parseParameter}
        def probe(p: EmitterP): EmitterDV =
          val debug = new EmitterLayers(p)("Debug")
          class Payload extends ProbeBundle with CanProbe:
            val word = ProbeRead(UInt(8), debug)
          new EmitterDV(p):
            val nested = ProbeRead(new Payload, debug)
      val error =
        intercept[IllegalArgumentException](zaozi(NestedEmitter).probeDeclaration(EmitterP(8, delayed = false)))
      assert(error.getMessage.contains("Unsupported probe payload type"))
    }

    test("a selector can publish a field according to each instance's full parameter") {
      val live = ZaoziProbeContract[TraceWord]()
      val wideSample: ProbeSelector[EmitterP] =
        live.from(Emitter)((p, dv) => Option.when(p.width >= 16)(dv.current))
      val definition = zaozi(Emitter)
      val top        = wrapper("Top") {
        for width <- Seq(8, 16) do
          generator(definition)(
            using name = s"emitter$width"
          ) {
            parameters(_ => Right(EmitterP(width, delayed = width == 16)))
            probe("sample", wideSample)
          }
        EmptyTuple
      }.negotiate

      val declared = top.generatorModules.map(g => g.spec.id.toString -> g.probePorts.map(_.name))
      val selected = top.probes(live).map(p => (p.id.toString, p.port.id.toString, p.dataType.width))
      assert(
        !typeChecks("top.spec.modules"),
        !typeChecks("top.spec.generatorModules"),
        !typeChecks("top.generatorModules.head.spec.probes"),
        !typeChecks("Option.empty[ProbeSpec[EmitterP]]")
      )
      assert(declared == Vector("emitter8" -> Vector("current"), "emitter16" -> Vector("current", "delayed")))
      assert(selected == Vector(("emitter16#sample", "emitter16#current", 16)))
    }

    test("an observer helper can read a probe with just an arena and a context") {
      assert(typeChecks("""
        def readTrace(source: Probe[TraceWord], io: Interface[ObserverIO])(
          using arena: Arena, ctx: Context
        ): Node[TraceWord] = source.read(io)(using arena, ctx)
      """))
    }

    test("forwarded probes preserve hardware types and share one observer input per physical port") {
      val live      = ZaoziProbeContract[TraceWord]()
      val lag       = ZaoziProbeContract[TraceWord]()
      val sourceDef = zaozi(Emitter)

      def leaf(delayed: Boolean) = wrapper("Leaf") {
        val emitter = generator(sourceDef) {
          parameters(_ => Right(EmitterP(8, delayed)))
          probe("sample", live.from(Emitter)((_, dv) => Some(dv.current)))
          val delayedPort = lag.from(Emitter)((_, dv) => dv.delayed)
          probe("previous", delayedPort)
          probe("previousAlias", delayedPort)
        }
        EmptyTuple
      }.negotiate
      assert(leaf(false).probes(lag).isEmpty)

      val device = leaf(true)
      val aliases: Vector[Probe[TraceWord]] = device.probes(lag)
      assert(aliases.map(_.id.toString) == Vector("emitter#previous", "emitter#previousAlias"))
      val middle = wrapper("Middle") {
        val dev = device.instantiate()
        val current: Probe[TraceWord] = dev.probes(live).head.boundary
        dev.probes(lag).foreach(_.boundary)
        assert((current.contract: ZaoziProbeContract[TraceWord]) eq live)
        EmptyTuple
      }.negotiate

      val published = Export.plan(middle)("publishedProbes").arr.toVector
      val names     = published.map(p => p("id")("name").str -> p("source")("name").str)
      val path      = ujson.Arr("dev", "emitter")
      assert(names == Vector("sample" -> "current", "previous" -> "delayed", "previousAlias" -> "delayed"))
      assert(published.forall(p => p("id")("module") == path && p("source")("module") == path))

      def bench(name: String) = wrapper(name) {
        val mid = middle.instantiate()
        val current: Probe[TraceWord] = mid.probes(live).head
        val delayed = mid.probes(lag)
        val previous: Probe[TraceWord] = delayed.head
        val alias  = delayed.last
        assert(current.id.toString == "mid.dev.emitter#sample", current.port.id.toString == "mid.dev.emitter#current")
        assert(previous.port.id.toString == "mid.dev.emitter#delayed")
        assert(current.dataType.width == 8, previous.dataType.width == 9)
        assert(delayed.size == 2, previous.id != alias.id, previous.port == alias.port)
        val params = ObserverP(Vector(previous, current, alias), ReadMode.Forward)
        val handles: Vector[ResolvedProbe] = params.sources
        assert(
          handles.filter(_.contract eq live) == Vector(current),
          params.sources.filter(_.contract eq lag) == Vector(previous, alias)
        )
        val observerDef = zaozi(Observer)
        assert(observerDef.observedPorts(params) == Vector(previous.port, current.port))
        val observer    = generator(observerDef) { parameters(_ => Right(params)) }
        EmptyTuple
      }.negotiate
      val top                 = bench("Top")
      val observer            = top.generatorModules.find(_.spec.id == ModuleId.root / "observer").get
      val sources             = observer.observedPorts
      assert(sources.map(_.id.name) == Vector("delayed", "current"), top.probes(lag).isEmpty)
      val plan                = Export.plan(top)
      val wires               = plan("wires").arr.toVector
      assert(
        !typeChecks("top.wirePlans"),
        wires.map(_("kind").str) == Vector.fill(2)("ReadReference"),
        wires.map(_("to")) == sources.map(p => ujson.Obj("instance" -> "observer", "port" -> p.portName))
      )
      val exported            = plan("probeInputsByObserver")("observer").arr
      assert(exported.map(_("portName").str).toVector == sources.map(_.portName))
      assert(exported.forall(_.obj.keySet == Set("source", "portName", "reference")))
      assert(exported.forall(_("source")("module") == ujson.Arr("mid", "dev", "emitter")))
      val parameterSources    = writeJs(observer).obj("fullParam")("sources").arr.map(_("source")).distinct
      assert(parameterSources == exported.map(_("source")))
      val units               = elaborateDesigns(Seq(top, bench("OtherTop"))).units
      assert(units.map(_("circuit").str) == Vector("Leaf", "Middle", "OtherTop", "Top"))
      val observers           = units.takeRight(2).map(unit => unit("files").arr.map(_.str).filter(_.startsWith("Observer_")))
      assert(observers.head.size == 1, observers.head == observers.last)
    }

    test("observer aliases share a module per read mode in either declaration order") {
      val muted     = ZaoziProbeContract[TraceWord]()
      val contracts = Vector(
        "live"      -> ZaoziProbeContract[TraceWord](),
        "liveAlias" -> ZaoziProbeContract[TraceWord](),
        "muted"     -> muted
      )
      val dut       = wrapper("Dut") {
        val emitter = generator(zaozi(Emitter)) {
          parameters(_ => Right(EmitterP(8, delayed = false)))
          contracts.foreach { (name, contract) =>
            probe(name, contract.from(Emitter)((_, dv) => Some(dv.current)))
          }
        }
        EmptyTuple
      }.negotiate

      val observer                                                   = zaozi(Observer)
      def observerModules(order: Seq[ZaoziProbeContract[TraceWord]]) =
        val top                = wrapper("Bench") {
          val chip = dut.instantiate()
          order.flatMap(contract => chip.probes(contract)).foreach { source =>
            val mode = if source.contract eq muted then ReadMode.Mute else ReadMode.Forward
            generator(observer)(
              using name = source.id.name
            ) {
              parameters(_ => Right(ObserverP(Vector(source), mode)))
            }
          }
          EmptyTuple
        }.negotiate
        assert(
          Export.plan(top)("probeInputsByObserver").obj.keysIterator.toVector == Vector("live", "liveAlias", "muted")
        )
        val (directory, units) = elaborateDesigns(Seq(top))
        val unit               = units.last
        val benchDir           = directory / unit("circuit").str
        def ir(module: String) = os.proc("circt-opt", benchDir / s"$module.mlirbc").call().out.text()
        val instance           = """firrtl\.instance (\w+) interesting_name @(Observer_\w+)\(""".r
        val targets            = instance.findAllMatchIn(ir("Bench")).map(m => m.group(1) -> m.group(2)).toMap
        assert(targets.keySet == Set("live", "liveAlias", "muted"))
        val forward            = targets("live")
        val mute               = targets("muted")
        assert(unit("files").arr.size == 3, targets("liveAlias") == forward, forward != mute)
        assert(ir(forward).contains("firrtl.subfield"), ir(mute).contains("firrtl.constant 0"))
        Vector(forward, mute).map(name => name -> os.read.bytes(benchDir / s"$name.mlirbc").toVector)

      val order        = contracts.map(_._2)
      val forwardFirst = observerModules(order)
      val muteFirst    = observerModules(order.reverse)
      assert(forwardFirst == muteFirst)
    }

    test(
      "ZaoziProbeContract, Probe.read, and probeDeclaration reject mismatched fields, generators, RWProbes, and unobserved reads"
    ) {
      val live = ZaoziProbeContract[TraceWord]()

      val foreignFieldSel = live.from(Emitter)((p, _) => Some(new EmitterDV(p).current))
      val foreignFieldErr = intercept[NegotiationException](wrapper("ForeignField") {
        generator(zaozi(Emitter)) {
          parameters(_ => Right(EmitterP(8, delayed = false)))
          probe("p", foreignFieldSel)
        }
        EmptyTuple
      }.negotiate).getMessage
      assert(foreignFieldErr.contains("is not a field of this generator's public Probe declaration"))

      object OtherEmitter extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
        export Emitter.{architecture, interface, layers, main, parseParameter, probe}
      val wrongGenErr = intercept[NegotiationException](wrapper("WrongGen") {
        generator(zaozi(OtherEmitter)) {
          parameters(_ => Right(EmitterP(8, delayed = false)))
          probe("p", live.from(Emitter)((_, dv) => Some(dv.current)))
        }
        EmptyTuple
      }.negotiate).getMessage
      assert(wrongGenErr.contains("Probe selector belongs to a different generator implementation"))

      object RwEmitter extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
        export Emitter.{architecture, interface, layers, main, parseParameter}
        def probe(p: EmitterP): EmitterDV = new EmitterDV(p):
          val writable = ProbeReadWrite(UInt(8), new EmitterLayers(p)("Debug"))
      val rwErr = intercept[IllegalArgumentException](zaozi(RwEmitter).probeDeclaration(EmitterP(8, delayed = false)))
      assert(rwErr.getMessage.contains("must be a read-only probe"))

      class VecPayload        extends Bundle with CanProbe:
        val lanes = Aligned(Vec(2, UInt(3)))
      object RichProbeEmitter extends Generator[EmitterP, EmitterLayers, EmitterIO, EmitterDV]:
        export Emitter.{architecture, interface, layers, main, parseParameter}
        def probe(p: EmitterP): EmitterDV =
          val debug = new EmitterLayers(p)("Debug")
          new EmitterDV(p):
            val s = ProbeRead(SInt(4), debug)
            val b = ProbeRead(Bits(6), debug)
            val f = ProbeRead(Bool(), debug)
            val c = ProbeRead(Clock(), debug)
            val r = ProbeRead(Reset(), debug)
            val v = ProbeRead(new VecPayload, debug)
      val richPorts = zaozi(RichProbeEmitter).probeDeclaration(EmitterP(8, delayed = false)).ports
      val byName = richPorts.map(p => p.name -> p.tpe.inner).toMap
      assert(
        byName("s") == ProtocolInterface.SInt(4),
        byName("b") == ProtocolInterface.Bits(6),
        byName("f") == ProtocolInterface.Bool,
        byName("c") == ProtocolInterface.Clock,
        byName("r") == ProtocolInterface.Reset,
        byName("v") == ProtocolInterface.Bundle(
          Vector(ProtocolInterface.Field("lanes", ProtocolInterface.Vec(2, ProtocolInterface.UInt(3))))
        )
      )

      val dut        = wrapper("Dut") {
        generator(zaozi(Emitter)) {
          parameters(_ => Right(EmitterP(8, delayed = false)))
          probe("live", live.from(Emitter)((_, dv) => Some(dv.current)))
        }
        EmptyTuple
      }.negotiate
      val unobserved = dut.probes(live).head

      object BadObserver extends Generator[ObserverP, ObserverLayers, ObserverIO, ObserverDV]:
        export Observer.{interface, layers, main, parseParameter, probe}
        def architecture(p: ObserverP) =
          val io = summon[Interface[ObserverIO]]
          unobserved.read(io)
          ()

      val badBench = wrapper("BadBench") {
        generator(zaozi(BadObserver)) {
          parameters(_ => Right(ObserverP(Vector.empty, ReadMode.Forward)))
        }
        EmptyTuple
      }.negotiate
      val readErr  = intercept[IllegalArgumentException](elaborateDesigns(Seq(badBench)))
      assert(readErr.getMessage.contains("source is not observed by this interface"))
    }
  }
