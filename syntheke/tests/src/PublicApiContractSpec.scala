package me.jiuyang.syntheke

import scala.compiletime.testing.typeChecks
import upickle.default.{read, writeJs, Writer}
import utest.*

object PublicApiContractSpec extends TestSuite:
  private object ClockDomain extends DomainKind("clock"):
    final case class Properties(hz: Int) extends DomainProperties derives Writer

  private object Bus extends Protocol:
    type Down = Int
    type Up = Int
    type Edge = Int
    def negotiate(down: Int, up: Int, check: Protocol.Check): Int                      = down + up
    def portType(width: Int):                                 ProtocolInterface.Bundle =
      ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("data", ProtocolInterface.UInt(width))))

  private object Timed extends Protocol:
    type Down = DomainRef[ClockDomain.type]
    type Up = Unit
    type Edge = DomainRef[ClockDomain.type]
    def negotiate(down:        Down, up: Unit, check: Protocol.Check): Edge                     = down
    override def mapDomains(d: Down, u:  Unit, e:     Edge)(f: DomainMap) = (f(d), u, f(e))
    def portType(edge: Edge):                                          ProtocolInterface.Bundle =
      ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("clk", ProtocolInterface.Clock)))

  private object cellDef extends GeneratorDefinition[Int]("Cell")

  val tests = Tests {
    test("ProtocolInterface covers all base types, JSON writers, and constructor invariants") {
      import ProtocolInterface.*
      val allTypes: Vector[BaseType] = Vector(
        Bits(4),
        UInt(8),
        SInt(12),
        Analog(2),
        Bool,
        Clock,
        Reset,
        Vec(2, Bits(3)),
        Bundle(Vector(Field("a", UInt(4)), Field("b", Reset, flipped = true)))
      )
      val encoded = allTypes.map(t => writeJs(t).obj("type").str)
      assert(encoded == Vector("bits", "uint", "sint", "analog", "bool", "clock", "reset", "vec", "bundle"))
      assert(writeJs(Bits(4)) == ujson.Obj("type" -> "bits", "width" -> 4))
      assert(writeJs(Reset) == ujson.Obj("type" -> "reset"))

      intercept[IllegalArgumentException](Bundle(Vector(Field("dup", Bool), Field("dup", UInt(1)))))
      intercept[IllegalArgumentException](Vec(-1, Bool))
      intercept[IllegalArgumentException](Bits(-1))
      intercept[IllegalArgumentException](UInt(-1))
      intercept[IllegalArgumentException](SInt(-1))
      intercept[IllegalArgumentException](Analog(-1))
      intercept[IllegalArgumentException](Probe(Bool, Vector.empty))
      intercept[IllegalArgumentException](Probe(Bool, Vector("Debug", "bad.layer")))
      intercept[IllegalArgumentException](Field("1bad", Bool))
    }

    test("Ids support JSON round-trip and string formatting") {
      val mod  = ModuleId.root / "sub" / "leaf"
      val node = ModuleNodeId(mod, "port")
      val dom  = DomainId(mod, "clk")
      val bind = BindId(node, ModuleNodeId(ModuleId.root / "dst", "in"))
      assert(
        read[ModuleId](writeJs(mod)) == mod,
        read[ModuleNodeId](writeJs(node)) == node,
        read[DomainId](writeJs(dom)) == dom,
        read[BindId](writeJs(bind)) == bind,
        ModuleId.root.toString == "<root>",
        dom.toString == "sub.leaf@clk",
        bind.toString == "bind sub.leaf#port -> dst#in"
      )
    }

    test("GeneratorModuleSpec exposes declared NodeSpec metadata") {
      val design = wrapper("Meta") {
        val g   = generator(cellDef) {
          val rx = inward(Bus).fixed(1)
          val tx = outward(Bus).fixed(2)
          parameters(_ => Right(3))
          (rx, tx)
        }
        val in  = g._1.boundary(4)
        val out = g._2.boundary(5)
        (in, out)
      }.negotiate

      val nodes = design.generatorModules.head.spec.nodes
      assert(
        nodes.map(n => (n.name, n.direction, n.protocol)) == Vector(
          ("rx", NodeDirection.Inward, Bus),
          ("tx", NodeDirection.Outward, Bus)
        )
      )
      assert(nodes.forall(n => n.loc._1.value.endsWith("PublicApiContractSpec.scala") && n.loc._2.value > 0))
    }

    test("derive rejects same-direction and non-node sources at compile time") {
      assert(!typeChecks("""
        def bad(using GeneratorScope[Int]): Unit =
          val a = inward(Bus)
          val b = inward(Bus)
          a.derive(b)(Right(_))
      """))
      assert(!typeChecks("""
        def bad(using GeneratorScope[Int]): Unit =
          val a = outward(Bus)
          val b = outward(Bus)
          a.derive(b)(Right(_))
      """))
      assert(!typeChecks("""
        def bad(using GeneratorScope[Int]): Unit =
          val a = inward(Bus)
          a.derive(42)(Right(_))
      """))
      assert(!typeChecks("""
        def bad(using GeneratorScope[Int]): Unit =
          val in = inward(Bus)
          val out = outward(Bus)
          out.derive((in, out))(_ => Right(1))
      """))
    }

    test("boundaries and probes must be forwarded from an instantiated child of the current wrapper") {
      val trace   = ProbeContract()
      val emitter = new GeneratorDefinition[Int]("Emitter"):
        override def probeDeclaration(n: Int) =
          ProbeDeclaration(Vector(ProbePort("sig", ProtocolInterface.Probe(ProtocolInterface.Bool, Vector("Debug")))))
      val child   = wrapper("Child") {
        val g  = generator(emitter) {
          val rx = inward(Bus).fixed(1)
          parameters(_ => Right(1))
          probe("p", trace.from[Int]((_, _) => Right(Some("sig"))))
          rx
        }
        val in = g.boundary(2)
        in
      }.negotiate

      val unforwarded = intercept[NegotiationException](wrapper("Parent") {
        val c = child.instantiate()
        c.ports
      }.negotiate).getMessage
      assert(unforwarded.contains("hands out"), unforwarded.contains(".boundary"))

      val foreignProbe = intercept[NegotiationException](wrapper("Parent") {
        child.probes(trace).head.boundary
        EmptyTuple
      }.negotiate).getMessage
      assert(foreignProbe.contains("is not public in an instantiated design"))
    }

    test("scope DSL diagnoses duplicate names, illegal names, missing/repeated setup, and escaped scopes") {
      assert(
        intercept[NegotiationException](wrapper("bad-name") { EmptyTuple }.negotiate).getMessage
          .contains("is not a legal name")
      )
      assert(
        intercept[NegotiationException](
          ClockDomain.input(
            using name = "1bad"
          )
        ).getMessage
          .contains("is not a legal name")
      )
      assert(
        intercept[NegotiationException](wrapper("DupDomain") {
          ClockDomain
            .Properties(100)
            .declare(
              using name = "clk"
            )
          ClockDomain
            .Properties(200)
            .declare(
              using name = "clk"
            )
          EmptyTuple
        }.negotiate).getMessage.contains("duplicate domain 'clk'")
      )
      assert(
        intercept[NegotiationException](wrapper("DupInst") {
          generator(cellDef)(
            using name = "u"
          ) { parameters(_ => Right(1)) }
          generator(cellDef)(
            using name = "u"
          ) { parameters(_ => Right(2)) }
          EmptyTuple
        }.negotiate).getMessage.contains("duplicate instance name 'u'")
      )
      assert(
        intercept[NegotiationException](wrapper("DupDecl") {
          generator(cellDef) {
            inward(Bus)(
              using name = "p"
            ).fixed(1)
            outward(Bus)(
              using name = "p"
            ).fixed(1)
            parameters(_ => Right(1))
          }
          EmptyTuple
        }.negotiate).getMessage.contains("duplicate declaration name 'p'")
      )
      assert(
        intercept[NegotiationException](wrapper("DupBoundary") {
          val g = generator(cellDef) {
            val a = inward(Bus).fixed(1)
            val b = inward(Bus).fixed(1)
            parameters(_ => Right(1))
            (a, b)
          }
          val x = g._1.boundary(1)(
            using name = "io"
          )
          val y = g._2.boundary(1)(
            using name = "io"
          )
          (x, y)
        }.negotiate).getMessage.contains("duplicate boundary 'io'")
      )
      assert(
        intercept[NegotiationException](wrapper("Unsealed") {
          generator(cellDef) {
            val rx = inward(Bus)
            parameters(_ => Right(1))
          }
          EmptyTuple
        }.negotiate).getMessage.contains("has no parameter: call fixed or derive")
      )
      assert(
        intercept[NegotiationException](wrapper("DoubleSealed") {
          generator(cellDef) {
            val rx = inward(Bus)
            rx.fixed(1)
            rx.fixed(2)
            parameters(_ => Right(1))
          }
          EmptyTuple
        }.negotiate).getMessage.contains("already has its parameter")
      )
      assert(
        intercept[NegotiationException](wrapper("MissingParams") {
          generator(cellDef) { () }
          EmptyTuple
        }.negotiate).getMessage.contains("never calls parameters(...)")
      )
      assert(
        intercept[NegotiationException](wrapper("DoubleParams") {
          generator(cellDef) {
            parameters(_ => Right(1))
            parameters(_ => Right(2))
          }
          EmptyTuple
        }.negotiate).getMessage.contains("are already given")
      )

      var escapedWrapper:   WrapperScope        = null
      var escapedGenerator: GeneratorScope[Int] = null
      wrapper("Escape") {
        escapedWrapper = summon[WrapperScope]
        generator(cellDef) {
          escapedGenerator = summon[GeneratorScope[Int]]
          parameters(_ => Right(1))
        }
        EmptyTuple
      }.negotiate
      assert(
        intercept[NegotiationException](
          ClockDomain
            .Properties(1)
            .declare(
              using escapedWrapper
            )
        ).getMessage
          .contains("outside module")
      )
      assert(
        intercept[NegotiationException](
          inward(Bus)(
            using escapedGenerator
          )
        ).getMessage
          .contains("outside module")
      )
    }

    test("negotiator diagnoses unbound/multi-bound ports, derive cycles, and foreign domains") {
      val unbound = intercept[NegotiationException](wrapper("Unbound") {
        generator(cellDef) {
          val rx = inward(Bus).fixed(1)
          parameters(_ => Right(1))
          rx
        }
        EmptyTuple
      }.negotiate).getMessage
      assert(unbound.contains("is in 0 binds, not exactly 1"))

      val multiBound = intercept[NegotiationException](wrapper("MultiBound") {
        val src = generator(cellDef) {
          val tx = outward(Bus).fixed(1)
          parameters(_ => Right(1))
          tx
        }
        val a   = generator(cellDef) {
          val rx = inward(Bus).fixed(1)
          parameters(_ => Right(1))
          rx
        }
        val b   = generator(cellDef) {
          val rx = inward(Bus).fixed(1)
          parameters(_ => Right(1))
          rx
        }
        a <-- src
        b <-- src
        EmptyTuple
      }.negotiate).getMessage
      assert(multiBound.contains("is in 2 binds, not exactly 1"))

      val cyclic = intercept[NegotiationException](wrapper("Cycle") {
        val g = generator(cellDef) {
          val rx = inward(Bus)
          val tx = outward(Bus)
          val a  = rx.derive(tx)(Right(_))
          val b  = tx.derive(rx)(Right(_))
          parameters(_ => Right(1))
          (a, b)
        }
        g._1 <-- g._2
        EmptyTuple
      }.negotiate).getMessage
      assert(cyclic.contains("parameter dependency graph has a cycle"))

      var foreignClk = Option.empty[DomainRef[ClockDomain.type]]
      wrapper("Owner") {
        val clk = ClockDomain.Properties(100).declare
        foreignClk = Some(clk)
        EmptyTuple
      }.negotiate
      val leaked     = intercept[NegotiationException](wrapper("Borrower") {
        val g   = generator(cellDef) {
          val tx = outward(Timed).fixed(foreignClk.get)
          parameters(_ => Right(1))
          tx
        }
        val out = g.boundary(())
        out
      }.negotiate).getMessage
      assert(leaked.contains("belongs to another wrapper"))
    }

    test("negotiator diagnoses invalid public probes, missing selected ports, and bad observer ports") {
      val ref   = ProtocolInterface.Probe(ProtocolInterface.Bool, Vector("Debug"))
      val trace = ProbeContract()

      val dupProbe = new GeneratorDefinition[Int]("DupProbe"):
        override def probeDeclaration(n: Int) = ProbeDeclaration(Vector(ProbePort("p", ref), ProbePort("p", ref)))
      assert(
        intercept[NegotiationException](wrapper("DupP") {
          generator(dupProbe) { parameters(_ => Right(1)) }
          EmptyTuple
        }.negotiate).getMessage.contains("declares public probe 'p' twice")
      )

      val clashProbe = new GeneratorDefinition[Int]("ClashProbe"):
        override def probeDeclaration(n: Int) = ProbeDeclaration(Vector(ProbePort("rx", ref)))
      assert(
        intercept[NegotiationException](wrapper("ClashP") {
          val g  = generator(clashProbe) {
            val rx = inward(Bus).fixed(1)
            parameters(_ => Right(1))
            rx
          }
          val in = g.boundary(1)
          in
        }.negotiate).getMessage.contains("has the name of a node")
      )

      val emptyEmitter = new GeneratorDefinition[Int]("EmptyEmitter"):
        override def probeDeclaration(n: Int) = ProbeDeclaration(Vector.empty)
      assert(
        intercept[NegotiationException](wrapper("MissingSel") {
          generator(emptyEmitter) {
            parameters(_ => Right(1))
            probe("p", trace.from[Int]((_, _) => Right(Some("ghost"))))
          }
          EmptyTuple
        }.negotiate).getMessage.contains("which is not public")
      )

      val goodEmitter = new GeneratorDefinition[Int]("GoodEmitter"):
        override def probeDeclaration(n: Int) = ProbeDeclaration(Vector(ProbePort("sig", ref)))
      val foreign     = wrapper("Other") {
        generator(goodEmitter) {
          parameters(_ => Right(1))
          probe("p", trace.from[Int]((_, _) => Right(Some("sig"))))
        }
        EmptyTuple
      }.negotiate
      val foreignPort = foreign.probes(trace).head.port

      val badObserver = new GeneratorDefinition[Int]("BadObserver"):
        override def observedPorts(n: Int) = Vector(foreignPort)
      assert(
        intercept[NegotiationException](wrapper("MissingCatalog") {
          generator(badObserver) { parameters(_ => Right(1)) }
          EmptyTuple
        }.negotiate).getMessage.contains("which is not in its design's catalog")
      )

      val host = wrapper("Host") {
        val c    = foreign.instantiate()
        val port = c.probes(trace).head.port
        val obs  = new GeneratorDefinition[Int]("PortClashObs"):
          override def observedPorts(n: Int) = Vector(port)
        val g    = generator(obs) {
          val clash = inward(Bus)(
            using name = port.portName
          ).fixed(1)
          parameters(_ => Right(1))
          clash
        }
        val in   = g.boundary(1)
        in
      }
      assert(
        intercept[NegotiationException](host.negotiate).getMessage
          .contains("the name of one of its ports")
      )
    }
  }
