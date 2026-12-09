package me.jiuyang.syntheke.examples.dma

import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.circt.ElaborationTestSuite
import me.jiuyang.syntheke.zaozi.zaozi
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{generator as hwGenerator, *, given}
import me.jiuyang.zaozi.reftpe.Interface
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.{write, writeJs, ReadWriter, Writer}
import utest.*

case class DmaParam(channelBits: Int, irqChannel: Int) extends Parameter derives ReadWriter:
  require(channelBits > 0)
  require(irqChannel >= 0 && BigInt(irqChannel).bitLength <= channelBits)

class EventIO(bits: Int) extends Bundle:
  val valid   = Aligned(Bool())
  val channel = Aligned(UInt(bits))

class DmaIO(p: DmaParam) extends HWBundle(p):
  val cmd = Flipped(new EventIO(p.channelBits))
  val irq = Aligned(new EventIO(p.channelBits))

class DmaLayers(p: DmaParam) extends LayerInterface(p):
  def layers = Seq.empty

class DmaProbes(p: DmaParam) extends DVBundle[DmaParam, DmaLayers](p)

@hwGenerator
object DmaIrqGen extends Generator[DmaParam, DmaLayers, DmaIO, DmaProbes]:
  def architecture(p: DmaParam) =
    val io = summon[Interface[DmaIO]]
    io.irq.valid   := io.cmd.valid & (io.cmd.channel === p.irqChannel.U(p.channelBits))
    io.irq.channel := io.cmd.channel

val dmaDef: GeneratorDefinition[DmaParam] = zaozi(DmaIrqGen)

// Transparent links carry the SoC's actual command and interrupt endpoints to the DMA.
@hwGenerator
object EventWireGen extends Generator[DmaParam, DmaLayers, DmaIO, DmaProbes]:
  def architecture(p: DmaParam) =
    val io = summon[Interface[DmaIO]]
    io.irq.valid   := io.cmd.valid
    io.irq.channel := io.cmd.channel

object PowerIsland extends DomainKind("power"):
  final case class Properties(alwaysOn: Boolean) extends DomainProperties derives Writer

object Completion extends Protocol:
  type Supply = DomainRef[PowerIsland.type]
  case class Source(supply: Supply, clampsWhenOff: Boolean = false, requiresCapture: Boolean = false) derives Writer:
    def outputDefined: Option[Boolean] = if clampsWhenOff then Some(true) else supply.properties.map(_.alwaysOn)
  case class Sink(supply: Supply, capturesWhileOff: Boolean = false, requiresDefinedInput: Boolean = false)
      derives Writer:
    def capturesEvents: Option[Boolean] = if capturesWhileOff then Some(true) else supply.properties.map(_.alwaysOn)
  type Down = Endpoint[Int, Source]
  type Up   = Endpoint[Int, Sink]
  type Edge = Int

  def negotiate(d: Down, u: Up, check: Protocol.Check): Edge =
    check(d.params > 0 && d.params <= u.params, s"unsupported channel width ${d.params}")
    if d.facts.exists(_.requiresCapture) then
      check(u.facts.flatMap(_.capturesEvents), "completion events must be captured")
    if u.facts.exists(_.requiresDefinedInput) then
      check(d.facts.flatMap(_.outputDefined), "completion input must be defined")
    d.params

  override def mapDomains(d: Down, u: Up, edge: Edge)(f: DomainMap) =
    (d.map(identity, s => s.copy(supply = f(s.supply))), u.map(identity, s => s.copy(supply = f(s.supply))), edge)

  def portType(bits: Int) = ProtocolInterface.Bundle(
    Vector(
      ProtocolInterface.Field("valid", ProtocolInterface.Bool),
      ProtocolInterface.Field("channel", ProtocolInterface.UInt(bits))
    )
  )

case class DmaPorts(cmd: InwardBoundary[Completion.type], irq: OutwardBoundary[Completion.type])

object DmaDomainSpec extends ElaborationTestSuite:
  import Completion.{Sink, Source}

  val dmaSupply = PowerIsland.input
  val dma       = wrapper("Dma") {
    val ip  = generator(dmaDef) {
      val cmd = inward(Completion).fixed(Endpoint(8, Sink(dmaSupply, requiresDefinedInput = true)))
      val irq = outward(Completion).derive(cmd) { in =>
        Right(Endpoint(in.params, Source(dmaSupply, requiresCapture = true)))
      }
      parameters(edge => Right(DmaParam(edge(cmd), irqChannel = 2)))
      (cmd, irq)
    }
    val cmd = ip._1.boundary(Endpoint.open(3))
    val irq = ip._2.boundary(Endpoint.open(8))
    DmaPorts(cmd, irq)
  }

  private val wireDef = zaozi(EventWireGen)
  private case class WirePorts(in: Completion.Inward, out: Completion.Outward)
  private def wirePorts(
    using GeneratorScope[DmaParam]
  ): WirePorts =
    val cmd = inward(Completion)
    val irq = outward(Completion)
    val in  = cmd.derive(irq)(Right(_))
    val out = irq.derive(cmd)(Right(_))
    parameters(edge => Right(DmaParam(edge(in), 0)))
    WirePorts(in, out)

  case class Command(alwaysOn: Boolean, clampsWhenOff: Boolean = false, requiresCapture: Boolean = false, bits: Int = 3)
  case class Interrupt(
    alwaysOn:             Boolean,
    capturesWhileOff:     Boolean = false,
    requiresDefinedInput: Boolean = false,
    maxBits:              Int = 8)

  def soc(
    name:        String,
    dmaAlwaysOn: Boolean,
    command:     Command,
    interrupt:   Interrupt,
    device:      ResolvedDesign[DmaPorts] = dma.negotiate
  ) = wrapper(name) {
    val peripheral = PowerIsland.Properties(alwaysOn = dmaAlwaysOn).declare
    val cmdRail    = PowerIsland.Properties(alwaysOn = command.alwaysOn).declare
    val irqRail    = PowerIsland.Properties(alwaysOn = interrupt.alwaysOn).declare
    val dev        = device.instantiate(dmaSupply.bind(peripheral))
    val host       = generator(wireDef) { wirePorts }
    val irqSink    = generator(wireDef) { wirePorts }

    dev.ports.cmd <-- host.out
    irqSink.in <-- dev.ports.irq

    val cmd = host.in.boundary(Endpoint(command.bits, Source(cmdRail, command.clampsWhenOff, command.requiresCapture)))
    val irq = irqSink.out.boundary(
      Endpoint(interrupt.maxBits, Sink(irqRail, interrupt.capturesWhileOff, interrupt.requiresDefinedInput))
    )
    DmaPorts(cmd, irq)
  }

  val tests = Tests {
    test("adapting a vector of generators preserves their full parameter type") {
      val definitions: Vector[GeneratorDefinition[DmaParam]] = Vector(DmaIrqGen, EventWireGen).map(zaozi)
      assert(definitions.map(_.name) == Vector(dmaDef.name, wireDef.name))
    }

    test("one frozen DMA uses two independently supplied peers and elaborates once across DUTs") {
      val leaf                                                 = dma.negotiate
      val a                                                    = soc("SocA", false, Command(true), Interrupt(true)).negotiate
      val b                                                    =
        soc("SocB", true, Command(false, clampsWhenOff = true), Interrupt(false, capturesWhileOff = true)).negotiate
      val modules                                              = writeJs(a.spec).obj("modules").arr
      val dev                                                  = modules.find(_("id") == ujson.Arr("dev")).get
      assert(
        a.spec.childNames == Vector("host", "irqSink", "dev"),
        a.generatorModules.map(_.spec.id.toString) == Vector("host", "irqSink"),
        dev("loc")("file").str.endsWith("DmaDomainSpec.scala"),
        dev("loc")("line").num > 0,
        dev("loc") != modules.head("loc")
      )
      assert(leaf.domainInputs == Vector(dmaSupply))
      assert(
        leaf.pendingConnections.flatMap(_.checks).toSet ==
          Set("completion input must be defined", "completion events must be captured")
      )
      assert(a.pendingConnections.isEmpty, b.pendingConnections.isEmpty)
      def peerFacts(design: ResolvedDesign[DmaPorts])          =
        val cmd = writeJs(design.edge(_.cmd).down)
        val irq = writeJs(design.edge(_.irq).up)
        (cmd("facts"), irq("facts"))
      def peripheralAlwaysOn(design: ResolvedDesign[DmaPorts]) =
        Export
          .domains(design)("domains")
          .arr
          .find(_("id")("name").str == "peripheral")
          .get("properties")("alwaysOn")
          .bool
      val (cmdFacts, irqFacts)                                 = peerFacts(b)
      val supplies                                             = Export.domains(b)("domains").arr
      val supplyIds                                            = supplies.map(_("id")).map(id => id("name").str -> id).toMap
      assert(supplies.forall(_("kind").str == "power"))
      assert(cmdFacts("supply") == supplyIds("cmdRail"), irqFacts("supply") == supplyIds("irqRail"))
      val leafCmd                                              = writeJs(leaf.edge(_.cmd))
      val dmaSupplyId                                          = Export.domains(leaf)("inputs")(0)("id")
      assert(
        leafCmd("up")("facts")("supply") == dmaSupplyId,
        writeJs(dmaSupply) == dmaSupplyId,
        writeJs(leaf.domainInputs) == ujson.Arr(dmaSupplyId)
      )
      assert(!peripheralAlwaysOn(a), peripheralAlwaysOn(b), peerFacts(leaf) == (ujson.Null, ujson.Null))
      assert(
        leaf.generatorModules.map(g => (g.spec.id.path, g.spec.definition, g.fullParam)) ==
          Vector((Vector("ip"), dmaDef, DmaParam(3, 2))),
        dma.negotiate eq leaf
      )
      val (directory, units)                                   = elaborateDesigns(Seq(a, b))
      assert(ujson.read(os.read(directory / "metadata.json")) == ujson.Arr.from(units))
      assert(units.map(_("circuit").str) == Vector("Dma", "SocA", "SocB"))
      assert(
        units.head("dependencies").arr.isEmpty,
        units.tail.forall(_("dependencies") == ujson.Arr("Dma"))
      )
      units.foreach { unit =>
        val circuit = unit("circuit").str
        val files   = unitFiles(directory, unit)
        assert(files.head.last == s"$circuit.mlirbc", files.toSet == os.list(directory / circuit).toSet)
      }
      val dmaFile                                              = s"${DmaIrqGen.moduleName(DmaParam(3, 2))}.mlirbc"
      assert(os.size(directory / "Dma" / dmaFile) > 0, units.count(_("files").arr.contains(ujson.Str(dmaFile))) == 1)
    }

    test("each connection checks its own supply or guarantee") {
      val noCmd   =
        intercept[NegotiationException](soc("BadCmd", true, Command(false), Interrupt(true)).negotiate).getMessage
      val noIrq   = intercept[NegotiationException](
        soc("BadIrq", true, Command(false, clampsWhenOff = true), Interrupt(false)).negotiate
      ).getMessage
      val cmdRail = write(DomainId(ModuleId.root, "cmdRail"))
      val irqRail = write(DomainId(ModuleId.root, "irqRail"))
      assert(
        noCmd.contains(cmdRail),
        noCmd.contains("completion input must be defined"),
        !noCmd.contains(irqRail)
      )
      assert(
        noIrq.contains(irqRail),
        noIrq.contains("completion events must be captured"),
        !noIrq.contains(cmdRail)
      )
    }

    test("the actual peers can also impose new requirements on the DMA") {
      val error = intercept[NegotiationException](
        soc(
          "NewRequirements",
          false,
          Command(true, requiresCapture = true),
          Interrupt(true, requiresDefinedInput = true)
        ).negotiate
      ).getMessage
      assert(error.contains("completion events must be captured"), error.contains("completion input must be defined"))
      assert(
        error.contains(write(DomainId(ModuleId.root, "peripheral"))),
        error.contains("#cmd"),
        error.contains("#irq")
      )
    }

    test("forwarding preserves both open contracts until actual peers connect") {
      val middle  = wrapper("Middle") {
        val boundary = dma.negotiate.instantiate(dmaSupply.bind(dmaSupply))
        boundary.ports.boundary
      }.negotiate
      assert(middle.domainInputs == Vector(dmaSupply))
      assert(middle.edge(_.cmd).down == Endpoint.open(3), middle.edge(_.irq).up == Endpoint.open(8))
      assert(
        middle.portPlans.map(p => p.name -> p.direction) ==
          Vector("cmd" -> PortDirection.Input, "irq" -> PortDirection.Output)
      )
      assert(
        middle.pendingConnections.flatMap(_.checks) == dma.negotiate.pendingConnections.flatMap(
          _.checks
        )
      )
      val ok      = soc("Forwarded", false, Command(false, clampsWhenOff = true), Interrupt(true), middle).negotiate
      assert(ok.pendingConnections.isEmpty)
      val failure =
        intercept[NegotiationException](soc("BadForward", true, Command(true), Interrupt(false), middle).negotiate)
      assert(failure.getMessage.contains(write(DomainId(ModuleId.root, "irqRail"))))
    }

    test("a private connection between two open children retains its remaining domain requirement") {
      val chain = wrapper("Chain") {
        val irqIsland = PowerIsland.Properties(alwaysOn = true).declare
        val first     = dma.negotiate.instantiate(dmaSupply.bind(dmaSupply))
        val second    = dma.negotiate.instantiate(dmaSupply.bind(irqIsland))
        second.ports.cmd <-- first.ports.irq
        val cmd       = first.ports.cmd.boundary
        val irq       = second.ports.irq.boundary
        DmaPorts(cmd, irq)
      }.negotiate
      assert(chain.pendingConnections.size == 3, chain.domainInputs == Vector(dmaSupply))
      val good  = soc("GoodChain", true, Command(true), Interrupt(true), chain).negotiate
      assert(good.pendingConnections.isEmpty)
      val bad   = intercept[NegotiationException](soc("BadChain", false, Command(true), Interrupt(true), chain).negotiate)
      assert(bad.getMessage.contains("completion input must be defined"), bad.getMessage.contains("dev.first#irq"))
    }

    test("a child named boundary has its own endpoints in either declaration order") {
      for
        names           <- Seq(Seq("boundary", "next"), Seq("next", "boundary"))
        (input, output) <- Seq(("cmd", "irq"), ("entry", "exit"))
      do
        val chain = wrapper("Chain") {
          val rail  = PowerIsland.Properties(alwaysOn = true).declare
          val ports = names.map { child =>
            val instance = dma.negotiate.instantiate(dmaSupply.bind(rail))(
              using name = child
            )
            child -> instance.ports
          }.toMap
          ports("next").cmd <-- ports("boundary").irq
          val cmd   = ports("boundary").cmd.boundary(
            using name = input
          )
          val irq   = ports("next").irq.boundary(
            using name = output
          )
          DmaPorts(cmd, irq)
        }.negotiate

        val binds = chain.spec.binds.map(b => b.source.toString -> b.target.toString).toSet
        assert(
          binds == Set(
            "boundary#irq"       -> "next#cmd",
            s"$$boundary#$input" -> "boundary#cmd",
            "next#irq"           -> s"$$boundary#$output"
          )
        )
        assert(chain.portPlans.map(_.name) == Vector(input, output))
    }

    test("an explicitly specified exterior keeps all its endpoint facts") {
      val exact                   = wrapper("Exact") {
        val relay = generator(wireDef) { wirePorts }
        val cmd   = relay.in.boundary(Endpoint(3, Source(dmaSupply)))
        val irq   = relay.out.boundary(Endpoint(8, Sink(dmaSupply)))
        DmaPorts(cmd, irq)
      }.negotiate
      def connect(clamp: Boolean) = wrapper("Top") {
        val rail  = PowerIsland.Properties(alwaysOn = true).declare
        val relay = generator(wireDef) { wirePorts }
        val fixed = exact.instantiate(dmaSupply.bind(rail))
        fixed.ports.cmd <-- relay.out
        val cmd   = relay.in.boundary(Endpoint(3, Source(rail, clampsWhenOff = clamp)))
        val irq   = fixed.ports.irq.boundary
        DmaPorts(cmd, irq)
      }.negotiate
      assert(connect(false).pendingConnections.isEmpty)
      val bad                     = intercept[NegotiationException](connect(true))
      assert(bad.getMessage.contains("changes the frozen contract at fixed#cmd"))
    }

    test("both directional structural parameters stay frozen") {
      val cmd =
        intercept[NegotiationException](soc("WiderCmd", true, Command(true, bits = 4), Interrupt(true)).negotiate)
      val irq =
        intercept[NegotiationException](soc("WiderIrq", true, Command(true), Interrupt(true, maxBits = 16)).negotiate)
      assert(cmd.getMessage.contains("changes the frozen contract at dev#cmd"))
      assert(irq.getMessage.contains("changes the frozen contract at dev#irq"))
    }

    test("a generator must provide the endpoint facts it forwards as its own") {
      val failure = intercept[NegotiationException](wrapper("UnknownOutput") {
        val relay = generator(wireDef) { wirePorts }
        val cmd   = relay.in.boundary(Endpoint.open(3))
        val irq   = relay.out.boundary(Endpoint.open(8))
        DmaPorts(cmd, irq)
      }.negotiate)
      assert(failure.getMessage.contains("must supply its own endpoint facts"))
    }

    test("elaboration matches same-named ports by instance across interleaved binds") {
      def parallelWires(instanceOrder: Seq[String], reverseBinds: Boolean) = wrapper("ParallelWires") {
        val wires = instanceOrder.map { name =>
          name -> generator(wireDef)(
            using name = name
          ) { wirePorts }
        }.toMap

        lazy val wideIrq   = wires("wide").out.boundary(Endpoint(8, Sink(dmaSupply)))
        lazy val narrowCmd = wires("narrow").in.boundary(Endpoint(3, Source(dmaSupply)))
        lazy val wideCmd   = wires("wide").in.boundary(Endpoint(7, Source(dmaSupply)))
        lazy val narrowIrq = wires("narrow").out.boundary(Endpoint(8, Sink(dmaSupply)))

        val declarations = Vector(() => wideIrq, () => narrowCmd, () => wideCmd, () => narrowIrq)
        (if reverseBinds then declarations.reverse else declarations).foreach(_())
        (DmaPorts(narrowCmd, narrowIrq), DmaPorts(wideCmd, wideIrq))
      }.negotiate

      val names              = Vector("narrow", "wide")
      val design             = parallelWires(names, reverseBinds = false)
      val binds              = design.edges.map(_.bind.id)
      val (directory, units) = elaborateDesigns(Seq(design))
      val wireFiles          = Set(3, 7).map(bits => s"${EventWireGen.moduleName(DmaParam(bits, 0))}.mlirbc")
      assert(design.edge(_._1.cmd).value == 3, design.edge(_._2.cmd).value == 7)
      assert(units.head("files").arr.map(_.str).toSet == wireFiles + "ParallelWires.mlirbc")

      for (instanceOrder, reverseBinds) <- Seq((names.reverse, false), (names, true), (names.reverse, true)) do
        val reordered = parallelWires(instanceOrder, reverseBinds)
        assert(
          reordered.generatorModules.map(_.spec.id.path.last) == instanceOrder,
          reordered.edges.map(_.bind.id) == (if reverseBinds then binds.reverse else binds),
          reordered.portPlans.toSet == design.portPlans.toSet,
          reordered.wirePlans.toSet == design.wirePlans.toSet
        )

        val (otherDirectory, otherUnits) = elaborateDesigns(Seq(reordered))
        assert(otherUnits == units)
        for (a, b) <- unitFiles(directory, units.head).zip(unitFiles(otherDirectory, otherUnits.head)) do
          assert(java.nio.file.Files.mismatch(a.toNIO, b.toNIO) == -1L)
    }
  }
