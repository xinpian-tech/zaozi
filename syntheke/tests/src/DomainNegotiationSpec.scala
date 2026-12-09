package me.jiuyang.syntheke

import scala.compiletime.testing.typeChecks
import upickle.default.{write, writeJs, writer, Writer}
import utest.*

object DomainNegotiationSpec extends TestSuite:
  private object Clock extends DomainKind("clock"):
    final case class Properties(frequencyHz: Int) extends DomainProperties derives Writer

  private object Reset extends DomainKind("reset"):
    final case class Properties(releaseClock: DomainRef[Clock.type]) extends DomainProperties derives Writer
    override def mapDomains(p: Properties)(f: DomainMap) = p.copy(releaseClock = f(p.releaseClock))

  private object Timed extends Protocol:
    case class Receiver(clock: DomainRef[Clock.type], reset: DomainRef[Reset.type], separate: Boolean) derives Writer
    type Down = DomainRef[Clock.type]
    type Up   = Receiver
    type Edge = DomainRef[Clock.type]

    def negotiate(d: Down, u: Up, check: Protocol.Check): Edge =
      val same = if d == u.clock then Some(true) else for _ <- d.properties; _ <- u.clock.properties yield false
      if u.separate then check(same.map(!_), "domains must be distinct")
      else check(same, "domains must be the same")
      check(
        for r <- u.reset.properties; _ <- u.clock.properties yield r.releaseClock == u.clock,
        "reset must release on sink clock"
      )
      d
    override def mapDomains(d: Down, u: Up, edge: Edge)(f: DomainMap) =
      (f(d), u.copy(clock = f(u.clock), reset = f(u.reset)), f(edge))
    def portType(edge: Edge) =
      ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("clock", ProtocolInterface.Clock)))

  private final case class Security(level: Int) extends Security.DomainProperties derives Writer
  private object Security                       extends DomainKind("security"):
    type Properties = Security

  private object Privilege extends DomainKind("privilege"):
    enum Properties(val code: String) extends DomainProperties:
      case User       extends Properties("U")
      case Supervisor extends Properties("S")
    object Properties:
      given Writer[Properties] = writer[String].comap(_.code)

  private object ClassifiedData extends Protocol:
    case class Sender(zone: DomainRef[Security.type], requiresAudit: Boolean = false) derives Writer
    case class Receiver(zone: DomainRef[Security.type], audits: Boolean = false) derives Writer
    type Down = Endpoint[Int, Sender]
    type Up   = Endpoint[Int, Receiver]
    type Edge = Int

    def negotiate(source: Down, sink: Up, check: Protocol.Check): Edge =
      check(source.params == sink.params, "security port widths differ")
      if source.facts.exists(_.requiresAudit) then check(sink.facts.map(_.audits), "accesses must be audited")
      sink.facts.foreach { receiver =>
        val cleared = for
          sender     <- source.facts
          sourceZone <- sender.zone.properties
          targetZone <- receiver.zone.properties
        yield sourceZone.level <= targetZone.level
        check(cleared, "receiver clearance is below the data classification")
      }
      source.params
    override def mapDomains(source: Down, sink: Up, width: Edge)(f: DomainMap) =
      (source.map(identity, s => s.copy(zone = f(s.zone))), sink.map(identity, s => s.copy(zone = f(s.zone))), width)
    def portType(bits: Int) =
      ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("data", ProtocolInterface.UInt(bits))))

  private object endpoint extends GeneratorDefinition[Int]("Endpoint")

  private val txClock = Clock.input
  private val rxClock = Clock.input

  private object Rate extends Protocol:
    type Down = DomainRef[Clock.type]
    type Up   = Option[Int]
    type Edge = Int
    def negotiate(clock: Down, limit: Up, check: Protocol.Check): Edge =
      check(limit.map(_ > 0), "rate limit must be supplied")
      val hz = clock.properties.map(_.frequencyHz)
      check(hz.map(_ > 0), "clock rate must be positive")
      hz.getOrElse(100)
    override def mapDomains(d: Down, u: Up, e: Edge)(f: DomainMap) = (f(d), u, e)
    def portType(rate:         Edge) = ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("clk", ProtocolInterface.Clock)))

  private def clockSystem(limit: Option[Int], hz: Int) =
    val ip = wrapper("ClockPair") {
      val tx = generator(endpoint) {
        val out = outward(Rate).fixed(txClock)
        parameters(edge => Right(edge(out)))
        out
      }
      val rx = generator(endpoint) {
        val in = inward(Rate).fixed(limit)
        parameters(edge => Right(edge(in)))
        in
      }
      rx <-- tx
      EmptyTuple
    }.negotiate
    wrapper("ClockSystem") {
      val clock = Clock.Properties(frequencyHz = hz).declare
      val pair  = ip.instantiate(txClock.bind(clock))
      EmptyTuple
    }.negotiate

  private def leaf(separate: Boolean, releaseOnTx: Boolean = false) = wrapper("Leaf") {
    val reset = Reset.Properties(releaseClock = if releaseOnTx then txClock else rxClock).declare
    val tx    = generator(endpoint) {
      val out = outward(Timed).fixed(txClock)
      parameters(_ => Right(1))
      out
    }
    val rx    = generator(endpoint) {
      val in = inward(Timed).fixed(Timed.Receiver(rxClock, reset, separate))
      parameters(_ => Right(1))
      in
    }
    rx <-- tx
    EmptyTuple
  }.negotiate

  val tests = Tests {
    test("each domain kind owns its property type") {
      assert(
        typeChecks("def make(k: DomainKind)(p: k.Properties)(using WrapperScope): DomainRef[k.type] = p.declare")
      )
      assert(typeChecks("def formal(k: DomainKind): DomainInput[k.type] = k.input"))
      assert(!typeChecks("def make(using WrapperScope) = 100.declare"))
      assert(!typeChecks("def make = Security(level = 2).declare"))
      assert(!typeChecks("def make(using WrapperScope): DomainRef[Clock.type] = Security(level = 2).declare"))
      assert(!typeChecks("def make(using WrapperScope) = Security.declare(Security(level = 2))"))
      assert(!typeChecks("def make(using WrapperScope) = declare(Security)(Security(level = 2))"))
      assert(!typeChecks("def make(using WrapperScope) = Security(level = 2).declare[DomainKind]"))
      assert(!typeChecks("input(Security)"))
      assert(!typeChecks("final case class Extra(rate: Int) extends Clock.DomainProperties"))
      assert(!typeChecks("trait ScalarKind extends DomainKind { type Properties = Boolean }"))
      assert(!typeChecks("trait ForeignKind extends DomainKind { type Properties = Clock.Properties }"))
    }

    test("domain properties can supply their own JSON writer") {
      val design = wrapper("Modes") {
        val mode = Privilege.Properties.Supervisor.declare
        EmptyTuple
      }.negotiate
      assert(Export.domains(design)("domains")(0)("properties") == ujson.Str("S"))
    }

    test("each declaration of the same property value has its own name and identity") {
      val policy = Security(level = 2)
      val design = wrapper("Domains") {
        val data = policy.declare
        val ctrl = policy.declare
        assert(data != ctrl, data.properties.contains(policy), ctrl.properties.contains(policy))
        EmptyTuple
      }.negotiate
      assert(design.spec.domains.map(_.id.name) == Vector("data", "ctrl"))
      assert(Export.domains(design)("domains")(0)("properties") == ujson.Obj("level" -> 2))
    }

    test("parameters read distinct protocol types and preserve the caller's port order") {
      val readerDef = new GeneratorDefinition[(Option[Int], Vector[Int])]("ClockReader") {}
      val design    = wrapper("Clocks") {
        val fast  = Clock.Properties(200).declare
        val slow  = Clock.Properties(50).declare
        val reset = Reset.Properties(fast).declare
        val ip    = generator(readerDef) {
          val sync  = inward(Timed).fixed(Timed.Receiver(fast, reset, separate = false))
          val rates = Vector.tabulate(2)(i =>
            inward(Rate)(
              using name = s"rate$i"
            ).fixed(Some(200))
          )
          parameters { edge =>
            val clock: DomainRef[Clock.type] = edge(sync)
            val hz:    Vector[Int]           = rates.reverse.map(p => edge(p))
            Right((clock.properties.map(_.frequencyHz), hz))
          }
          (sync, rates)
        }
        val sync  = ip._1.boundary(fast)
        val a     = ip._2(0).boundary(fast)
        val b     = ip._2(1).boundary(slow)
        (sync, a, b)
      }.negotiate
      assert(design.generatorModules.map(_.fullParam) == Vector((Some(200), Vector(50, 200))))
    }

    test("a pending private connection must keep the frozen edge even with an identical hardware port") {
      val system  = clockSystem(Some(125), 100)
      assert(system.pendingConnections.isEmpty)
      val top     = wrapper("Top") {
        val inst = system.instantiate()
        EmptyTuple
      }.negotiate
      assert(top.spec.domains.map(_.id.toString) == Vector("inst@clock"))
      val changed = intercept[NegotiationException](clockSystem(Some(125), 125)).getMessage
      assert(changed.contains("pair.tx#out"), changed.contains("changes the frozen edge"))
    }

    test("an unknown check on a fully connected and bound private link is an error") {
      val error = intercept[NegotiationException](clockSystem(None, 100)).getMessage
      assert(error.contains("pair.rx#in"), error.contains("rate limit must be supplied"), error.contains("all inputs"))
    }

    test("negotiation evaluates only the messages it reports") {
      var evaluations = 0
      def message: String =
        evaluations += 1
        s"diagnostic $evaluations"

      object Bus extends Protocol:
        type Down = Endpoint[Int, Boolean]
        type Up   = Int
        type Edge = Int
        def negotiate(source: Down, limit: Up, check: Protocol.Check): Edge =
          check(source.params <= limit, message)
          check(source.facts, message)
          source.params
        def portType(width: Edge) =
          ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("data", ProtocolInterface.UInt(width))))

      def connect(source: Bus.Down) = wrapper("Checked") {
        val sink = generator(endpoint) {
          val in = inward(Bus).fixed(8)
          parameters(edge => Right(edge(in)))
          in
        }
        val data = sink.boundary(source)
        data
      }.negotiate

      assert(connect(Endpoint(8, true)).pendingConnections.isEmpty, evaluations == 0)
      val pending = connect(Endpoint.open(8)).pendingConnections.flatMap(_.checks)
      assert(pending == Vector("diagnostic 1"), evaluations == 1)
      val width   = intercept[NegotiationException](connect(Endpoint(9, true))).getMessage
      val ready   = intercept[NegotiationException](connect(Endpoint(8, false))).getMessage
      assert(width.contains("diagnostic 2"), ready.contains("diagnostic 3"), evaluations == 3)
    }

    test("structural domain references can be remapped before the peer supplies its facts") {
      type Port = Endpoint[DomainRef[Clock.type], Int]
      def place(p: Port): Port = p.map(c => if c eq txClock then rxClock else c, identity)
      assert(place(Endpoint(txClock, 3)) == Endpoint(rxClock, 3))
      assert(place(Endpoint.open(txClock)) == Endpoint.open(rxClock))
      val optional = Endpoint(8, Option.empty[Int])
      assert(optional.facts.contains(None), Endpoint.open(8).facts.isEmpty)
    }

    test("forwarded domain inputs follow the child's input order") {
      import ClassifiedData.{Receiver, Sender}
      val source = Security.input
      val sink   = Security.input
      val child  = wrapper("PrivateLink") {
        val ports = generator(endpoint) {
          val out = outward(ClassifiedData).fixed(Endpoint(8, Sender(source)))
          val in  = inward(ClassifiedData).fixed(Endpoint(8, Receiver(sink)))
          parameters(_ => Right(8))
          (out, in)
        }
        ports._2 <-- ports._1
        EmptyTuple
      }.negotiate

      def parent(bindings: DomainBinding*) = wrapper("Parent") {
        val link = child.instantiate(bindings*)
        EmptyTuple
      }.negotiate

      val txZone   = Security.input
      val rxZone   = Security.input
      val forward  = parent(source.bind(txZone), sink.bind(rxZone))
      val reversed = parent(sink.bind(rxZone), source.bind(txZone))
      assert(forward.domainInputs == Vector(txZone, rxZone), reversed.domainInputs == forward.domainInputs)
      assert(Export.domains(forward)("inputs") == Export.domains(reversed)("inputs"))
    }

    test("private obligations survive two placements and distinct formals can alias") {
      val ip       = leaf(separate = false)
      val busClock = Clock.input
      val mid      = wrapper("Middle") {
        val a = ip.instantiate(txClock.bind(busClock), rxClock.bind(busClock))
        EmptyTuple
      }.negotiate
      assert(ip.pendingConnections.flatMap(_.checks).size == 2, mid.pendingConnections.size == 1)
      val original = ip.spec.binds.head
      val placed   = mid.pendingConnections.head.bind
      assert(ip.edges.head.bind eq original, ip.pendingConnections.head.bind eq original)
      assert(mid.domainInputs == Vector(busClock), placed.id.toString == "bind a.tx#out -> a.rx#in")
      assert(placed.loc == original.loc)
      val topology = writeJs(ip.spec)
      val bind     = topology("binds")(0)
      assert(bind.obj.keySet == Set("id", "loc"), mid.spec.binds.isEmpty)
      val edge     = writeJs(ip.edges.head)
      assert(edge("down") == writeJs(txClock), edge("up")("clock") == writeJs(rxClock), edge("edge") == edge("down"))
      assert(
        writeJs(original.id) == bind("id"),
        bind("id")("source") == ujson.Obj("module" -> ujson.Arr("tx"), "name" -> "out"),
        bind("id")("target") == ujson.Obj("module" -> ujson.Arr("rx"), "name" -> "in")
      )
      val meta     = Export.domains(mid)
      val input    = meta("inputs")(0)
      assert(input.obj.keySet == Set("id", "kind", "loc"), input("kind").str == "clock")
      assert(input("id") == ujson.Obj("module" -> ujson.Arr(), "name" -> "busClock"))
      assert(writeJs(busClock.id) == input("id"), writeJs(placed.id) == meta("pendingConnections")(0)("bind"))
      assert(meta("pendingConnections")(0)("checks")(0).str == "reset must release on sink clock")
      assert(meta("pendingConnections")(0)("loc") == bind("loc"))
      assert(meta("domains")(0)("references") == ujson.Arr(input("id")))
      val top      = wrapper("Top") {
        val clk = Clock.Properties(frequencyHz = 100).declare
        val a   = mid.instantiate(busClock.bind(clk))
        val b   = mid.instantiate(busClock.bind(clk))
        EmptyTuple
      }.negotiate
      assert(top.pendingConnections.isEmpty, top.domainInputs.isEmpty, top.dependencies.forall(_._2 eq mid))
      val resets   = top.spec.domains.filter(_.kind eq Reset)
      assert(resets.map(_.id.toString) == Vector("a.a@reset", "b.a@reset"), resets(0) ne resets(1))
      assert(resets.forall(_.references == Vector(top.spec.domains.head)))
      assert(ip.pendingConnections.flatMap(_.checks).size == 2, mid.pendingConnections.size == 1)
    }

    test("independent clocks and reset relationships are checked with the actual operands") {
      val ip                                                      = leaf(separate = true)
      val wrongReset                                              = leaf(separate = true, releaseOnTx = true)
      def soc(device: ResolvedDesign[EmptyTuple], alias: Boolean) = wrapper("Top") {
        val clk  = Clock.Properties(frequencyHz = 100).declare
        val aux  = Clock.Properties(frequencyHz = 100).declare
        val inst = device.instantiate(txClock.bind(clk), rxClock.bind(if alias then clk else aux))
        EmptyTuple
      }.negotiate
      assert(soc(ip, false).pendingConnections.isEmpty)
      val alias                                                   = intercept[NegotiationException](soc(ip, true)).getMessage
      val reset                                                   = intercept[NegotiationException](soc(wrongReset, false)).getMessage
      assert(alias.contains("domains must be distinct"), reset.contains("reset must release on sink clock"))
      assert(
        reset.contains("inst.rx#in"),
        reset.contains(write(DomainId(ModuleId.root / "inst", "reset"))),
        reset.contains(write(DomainId(ModuleId.root, "aux")))
      )
    }

    test("an outward boundary maps domain references in Down, Up, Edge and copied definitions") {
      val ip   = wrapper("Public") {
        val reset = Reset.Properties(releaseClock = txClock).declare
        val tx    = generator(endpoint) {
          val out = outward(Timed).fixed(txClock)
          parameters(_ => Right(1))
          out
        }
        val bus   = tx.boundary(Timed.Receiver(txClock, reset, separate = false))
        bus
      }.negotiate
      val top  = wrapper("Top") {
        val clk = Clock.Properties(frequencyHz = 50).declare
        val dev = ip.instantiate(txClock.bind(clk))
        val bus = dev.ports.boundary
        bus
      }.negotiate
      val edge = top.edge(identity)
      assert(
        edge.down eq edge.value,
        edge.value eq edge.up.clock,
        edge.up.reset.properties.exists(_.releaseClock eq edge.down)
      )
      assert(edge.value.properties.exists(_.frequencyHz == 50), edge.up.reset.id.toString == "dev@reset")
      assert(top.pendingConnections.isEmpty, ip.edge(identity).value eq txClock)

      assert(!Export.domains(ip)("domains")(0).obj.contains("properties"))
      val encoded = writeJs(edge)
      val domains = Export.domains(top)("domains").arr
      val clock   = domains.find(_("id") == encoded("down")).get
      val reset   = domains.find(_("id") == encoded("up")("reset")).get
      assert(encoded("down") == writeJs(edge.down.id), encoded("edge") == encoded("down"))
      assert(clock("properties") == ujson.Obj("frequencyHz" -> 50))
      assert(reset("properties") == ujson.Obj("releaseClock" -> encoded("down")))
    }

    test("security requirements use the connected receiver's auditing guarantee and clearance") {
      import ClassifiedData.{Receiver, Sender}
      val producer                               = Security.input
      val ip                                     = wrapper("Classified") {
        val tx   = generator(endpoint) {
          val out = outward(ClassifiedData).fixed(Endpoint(8, Sender(producer, requiresAudit = true)))
          parameters(edge => Right(edge(out)))
          out
        }
        val data = tx.boundary(Endpoint.open(8))
        data
      }.negotiate
      def place(clearance: Int, audits: Boolean) = wrapper("System") {
        val source = Security(level = 2).declare
        val sink   = Security(level = clearance).declare
        val dev    = ip.instantiate(producer.bind(source))
        val rx     = generator(endpoint) {
          val in = inward(ClassifiedData).fixed(Endpoint(8, Receiver(sink, audits)))
          parameters(edge => Right(edge(in)))
          in
        }
        rx <-- dev.ports
        EmptyTuple
      }.negotiate
      assert(ip.domainInputs == Vector(producer), ip.edge(identity).value == 8)
      assert(ip.pendingConnections.flatMap(_.checks) == Vector("accesses must be audited"))
      assert(place(3, true).pendingConnections.isEmpty)
      val denied                                 = intercept[NegotiationException](place(1, true)).getMessage
      val unaudited                              = intercept[NegotiationException](place(3, false)).getMessage
      assert(
        denied.contains("receiver clearance"),
        denied.contains(write(DomainId(ModuleId.root, "source"))),
        denied.contains(write(DomainId(ModuleId.root, "sink")))
      )
      assert(unaudited.contains("accesses must be audited"), unaudited.contains("rx#in"))
    }

    test("derive propagates both domain parameters through independently placed relays") {
      val dataClass = Security.input
      val clearance = Security.input
      val sender    = Endpoint(8, ClassifiedData.Sender(dataClass))
      val receiver  = Endpoint(8, ClassifiedData.Receiver(clearance))
      val relay     = wrapper("Relay") {
        val ports = generator(endpoint) {
          val input  = inward(ClassifiedData)
          val output = outward(ClassifiedData)
          val rx     = input.derive(output)(zone => Right(zone))
          val tx     = output.derive(input)(zone => Right(zone))
          parameters(edge => Right(edge(rx)))
          (rx, tx)
        }
        val rx    = ports._1.boundary(sender)
        val tx    = ports._2.boundary(receiver)
        (rx, tx)
      }.negotiate
      assert(relay.edge(_._1).up == receiver, relay.edge(_._2).down == sender)
      val top       = wrapper("Top") {
        val data = Security(level = 1).declare
        val sink = Security(level = 2).declare
        val a    = relay.instantiate(dataClass.bind(data), clearance.bind(sink))
        val b    = relay.instantiate(dataClass.bind(data), clearance.bind(sink))
        b.ports._1 <-- a.ports._2
        val rx   = a.ports._1.boundary
        val tx   = b.ports._2.boundary
        (rx, tx)
      }.negotiate
      val sink      = writeJs(top.edge(_._1).up)
      val source    = writeJs(top.edge(_._2).down)
      assert(
        top.pendingConnections.isEmpty,
        sink("facts")("zone") == writeJs(DomainId(ModuleId.root, "sink")),
        source("facts")("zone") == writeJs(DomainId(ModuleId.root, "data"))
      )
    }

    test("missing, duplicate, unknown and foreign bindings are diagnosed") {
      val ip        = leaf(separate = false)
      val other     = Clock.input
      val missing   = intercept[NegotiationException](wrapper("Missing") {
        val dev = ip.instantiate()
        EmptyTuple
      }.negotiate)
      val duplicate = intercept[NegotiationException](wrapper("Duplicate") {
        val clk = Clock.Properties(frequencyHz = 100).declare
        val dev = ip.instantiate(txClock.bind(clk), txClock.bind(clk), rxClock.bind(clk))
        EmptyTuple
      }.negotiate)
      val unknown   = intercept[NegotiationException](wrapper("Unknown") {
        val clk = Clock.Properties(frequencyHz = 100).declare
        val dev = ip.instantiate(txClock.bind(clk), other.bind(clk))
        EmptyTuple
      }.negotiate)
      var foreign   = Option.empty[DomainRef[Clock.type]]
      wrapper("Owner") {
        val clk = Clock.Properties(frequencyHz = 100).declare
        foreign = Some(clk)
        EmptyTuple
      }.negotiate
      val stolen    = intercept[NegotiationException](wrapper("Foreign") {
        val clk = Clock.Properties(frequencyHz = 100).declare
        val dev = ip.instantiate(txClock.bind(foreign.get), rxClock.bind(clk))
        EmptyTuple
      }.negotiate)
      assert(missing.getMessage.contains("missing binding"), duplicate.getMessage.contains("bound more than once"))
      assert(unknown.getMessage.contains("not a domain input"), stolen.getMessage.contains("another wrapper"))
      assert(!typeChecks("txClock.bind(Reset.input)"))
      assert(
        !typeChecks("txClock.definition"),
        !typeChecks("(txClock: DomainRef[Clock.type]).definition"),
        txClock.properties.isEmpty
      )
    }
  }
