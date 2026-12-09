package me.jiuyang.syntheke

import java.util.concurrent.{CyclicBarrier, ExecutionException, Executors}
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import scala.compiletime.testing.typeChecks
import utest.*

object WrapperLifecycleSpec extends TestSuite:
  private case class Link(width: Int) derives upickle.default.Writer

  private object Bus extends Protocol:
    type Down = Int
    type Up   = Boolean
    type Edge = Link
    def negotiate(down: Int, up: Boolean, check: Protocol.Check) = Link(if up then down * 2 else down)
    def portType(edge: Link) =
      ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("data", ProtocolInterface.UInt(edge.width))))

  private case class TilePorts(mem: InwardBoundary[Bus.type])

  private object sinkDef   extends GeneratorDefinition[Int]("Sink")
  private object sourceDef extends GeneratorDefinition[Int]("Source")

  val tests = Tests {
    test("only a negotiated design exposes its typed interface") {
      var builds = 0
      val design = wrapper("Tile") {
        builds += 1
        val sink = generator(sinkDef) {
          val bus = inward(Bus).fixed(true)
          parameters(edge => Right(edge(bus).width))
          bus
        }
        val mem  = sink.boundary(7)
        TilePorts(mem)
      }
      assert(builds == 0)
      assert(!typeChecks("""Wrapper("Tile") { EmptyTuple }"""))
      val tile: ResolvedDesign[TilePorts] = design.negotiate
      assert(
        !typeChecks("design.ports"),
        !typeChecks("design.probes(ProbeContract())"),
        !typeChecks("design.edge(_.mem)")
      )
      assert(!typeChecks("""wrapper("Parent") { val child = design.instantiate(); EmptyTuple }"""))
      val mem    = tile.edge(_.mem)
      val down:     Bus.Down                 = mem.down
      val up:       Bus.Up                   = mem.up
      val value:    Bus.Edge                 = mem.value
      val portType: ProtocolInterface.Bundle = mem.portType
      assert(
        down == 7,
        up,
        value == Link(14),
        portType.fields == Vector(ProtocolInterface.Field("data", ProtocolInterface.UInt(14)))
      )
      assert(
        tile.ports.mem.id.toString == "<root>#mem",
        mem eq tile.edge(_.mem),
        tile.portPlans.exists(_.portType eq portType)
      )

      def portJson[T <: ProtocolInterface](port: T): ujson.Value = upickle.default.writeJs(port)

      val exported = upickle.default.writeJs(mem)
      val target   = exported("id")("target")
      assert(upickle.default.writeJs(tile.edges) == ujson.Arr(exported))
      assert(target == ujson.Obj("module" -> ujson.Arr("sink"), "name" -> "bus"))
      assert(
        upickle.default.writeJs(mem.bind.target) == target,
        upickle.default.read[ModuleNodeId](target) == mem.bind.target
      )
      assert(exported("down").num == down, exported("up").bool == up, exported("edge")("width").num == value.width)
      assert(
        exported.obj.keySet == Set("id", "down", "up", "edge", "portType"),
        exported("portType") == portJson(portType),
        Export.plan(tile)("ports")(0)("portType") == exported("portType")
      )
      val parent   = wrapper("Parent") {
        assert(!typeChecks("val child = tile.instantiate"))
        val child   = tile.instantiate()
        assert(child.ports.mem.id.toString == "child#mem")
        val request = child.ports.mem.boundary
        request
      }.negotiate
      val forwarded: ResolvedEdge[Bus.type] = parent.edge(identity)
      assert(parent.ports.id.name == "request", tile.ports.mem.id.name == "mem")
      assert(forwarded.value == value, forwarded.portType == portType)
      intercept[NegotiationException](parent.edge(_ => tile.ports.mem))
      assert(design.negotiate eq tile, builds == 1)
    }

    test("explicit generator names preserve local port names in either declaration order") {
      def connections(order: Seq[Int]) = wrapper("Top") {
        for i <- order do
          val (in, out) = generator(sourceDef)(
            using name = s"lane$i"
          ) {
            val cmd = inward(Bus).fixed(false)
            val irq = outward(Bus).fixed(8)
            parameters(edge => Right(edge(cmd).width))
            (cmd, irq)
          }
          in <-- out
        EmptyTuple
      }.negotiate.spec.binds.map(b => b.source.toString -> b.target.toString).toSet

      val expected = Set("lane0#irq" -> "lane0#cmd", "lane1#irq" -> "lane1#cmd")
      assert(connections(Seq(0, 1)) == expected, connections(Seq(1, 0)) == expected)
    }

    test("forwarding a whole interface preserves its shape and declared port names") {
      val leaf = wrapper("Leaf") {
        val sink = generator(sinkDef) {
          val a = inward(Bus).fixed(true)
          val b = inward(Bus).fixed(false)
          parameters(edge => Right(edge(a).width))
          (a, b)
        }
        val cmd  = sink._1.boundary(7)
        val aux  = sink._2.boundary(3)(
          using name = "aux_in"
        )
        (TilePorts(cmd), Vector(aux, cmd))
      }.negotiate

      val middle        = wrapper("Middle") {
        val dev = leaf.instantiate()
        val io: (TilePorts, Vector[InwardBoundary[Bus.type]]) = dev.ports.boundary
        io
      }.negotiate
      val (tile, lanes) = middle.ports
      assert(!typeChecks("summon[BoundaryShape[tile.mem.type]]"))
      assert(lanes.map(_.id.name) == Vector("aux_in", "cmd"), tile.mem eq lanes(1), tile.mem ne leaf.ports._1.mem)
      assert(middle.edge(_._1.mem).value == Link(14), middle.edge(_._2.head).value == Link(3))
      assert(middle.portPlans.map(_.name) == Vector("cmd", "aux_in"))
    }

    test("cache belongs to the design instance") {
      def description = wrapper("SameName") { EmptyTuple }
      val first       = description
      val second      = description
      val frozen      = first.negotiate
      assert(first.negotiate eq frozen, frozen != second.negotiate)
      assert(!typeChecks("frozen.copy()(using frozen.boundaryShape)"))
    }

    test("a wrapper can select different generators with the same full parameter type") {
      val top       = wrapper("Top") {
        val tx = generator(sourceDef) { parameters(_ => Right(8)) }
        val rx = generator(sinkDef) { parameters(_ => Right(16)) }
        EmptyTuple
      }.negotiate
      val instances = top.generatorModules.map(g => (g.spec.id.path, g.spec.definition, g.fullParam))
      assert(instances == Vector((Vector("tx"), sourceDef, 8), (Vector("rx"), sinkDef, 16)))
      val topology  = upickle.default.writeJs(top.spec)
      val modules   = topology("modules").arr
      assert(top.spec.root.id == ModuleId.root, top.spec.modules(ModuleId.root) == top.spec.root)
      assert(topology.obj.keySet == Set("modules", "binds", "domains"))
      assert(modules.head("id") == ujson.Arr(), modules.head("moduleName").str == top.spec.root.moduleName)
      assert(upickle.default.read[ModuleId](modules.head("id")) == ModuleId.root)
      assert(
        top.spec.childNames == Vector("tx", "rx"),
        modules.head("children") == upickle.default.writeJs(top.spec.childNames)
      )
      assert(modules.tail.map(_("generator").str) == Seq("Source", "Sink"))

      val WrapperModuleSpec(name, _) = top.spec.root
      assert(name == "Top")
    }

    test("each negotiated instance pairs its definition with its own parameter type") {
      val linkDef = new GeneratorDefinition[Link]("Link") {}
      val design  = wrapper("Mixed") {
        val tx   = generator(sourceDef) { parameters(_ => Right(8)) }
        val link = generator(linkDef) { parameters(_ => Right(Link(3))) }
        EmptyTuple
      }.negotiate

      def pair[FP](m: ResolvedGeneratorModule[FP]): (GeneratorDefinition[FP], FP) = m.spec.definition -> m.fullParam
      assert(design.generatorModules.map(m => pair(m)) == Vector(sourceDef -> 8, linkDef -> Link(3)))

      def encode[FP](module: ResolvedGeneratorModule[FP]): ujson.Value = upickle.default.writeJs(module)

      val records = upickle.default.writeJs(design.generatorModules).arr.toVector
      assert(records == design.generatorModules.map(m => encode(m)))
      assert(records.map(_("fullParam")) == Vector(ujson.Num(8), ujson.Obj("width" -> 3)))
      assert(!typeChecks("def wrong(m: ResolvedGeneratorModule[Int]) = m.copy(fullParam = Link(3))"))
    }

    test("negotiation checks generator names by owner identity") {
      final case class Cell() extends GeneratorDefinition[Int]("Cell")

      val shared            = Cell()
      def top(second: Cell) = wrapper("Top") {
        val a = generator(shared) { parameters(_ => Right(8)) }
        val b = generator(second) { parameters(_ => Right(16)) }
        EmptyTuple
      }.negotiate

      val resolved  = top(shared)
      val instances = resolved.generatorModules
      assert(instances.map(g => g.spec.id.toString -> g.fullParam) == Vector("a" -> 8, "b" -> 16))
      assert(instances.forall(g => (g.spec eq resolved.spec.modules(g.spec.id)) && (g.spec.definition eq shared)))
      val error     = intercept[NegotiationException](top(Cell()))
      assert(error.getMessage.contains("generator name 'Cell' is used by 2 distinct definitions"))
    }

    test("declaring a wrapper inside another wrapper defers its build and placement") {
      var builds = 0
      val top: Wrapper[EmptyTuple] = wrapper("Top") {
        val group    = wrapper("Group") {
          builds += 1
          EmptyTuple
        }
        assert(builds == 0)
        val resolved = group.negotiate
        assert(resolved.spec.childNames.isEmpty)
        val a        = resolved.instantiate()
        val b        = resolved.instantiate()
        EmptyTuple
      }
      val result = top.negotiate
      assert(builds == 1, result.dependencies.map(_._1.path) == Vector(Vector("a"), Vector("b")))
      assert(result.spec.childNames == Vector("a", "b"))
      assert(result.dependencies.head._2 eq result.dependencies.last._2)
    }

    test("a bind accepts port or boundary operands and checks their direction and protocol") {
      assert(typeChecks("""
        def sourceFor[FP](sink: InwardBoundary[?])(using GeneratorScope[FP]): sink.protocol.OutwardDraft =
          outward(sink.protocol)
      """))
      assert(typeChecks("""
        def wire[P <: Protocol](
          target: InwardPort[P] | InwardBoundary[P],
          source: OutwardPort[P] | OutwardBoundary[P]
        )(using WrapperScope): Unit = target <-- source
      """))
      assert(!typeChecks("""
        def reversed(p: Protocol)(in: p.Inward, out: p.Outward)(using WrapperScope): Unit = out <-- in
      """))
      assert(!typeChecks("""
        def bothIn(p: Protocol)(left: InwardBoundary[p.type], right: p.Inward)(using WrapperScope): Unit = left <-- right
      """))
      assert(!typeChecks("""
        def different(a: Protocol, b: Protocol)(in: InwardBoundary[a.type], out: b.Outward)(using WrapperScope): Unit =
          in <-- out
      """))
    }

    test("child wrappers negotiate before their public boundaries are connected") {
      def source(width: Int)                                         = wrapper("Source") {
        val gen = generator(sourceDef) {
          val bus = outward(Bus).fixed(width)
          parameters(edge => Right(edge(bus).width))
          bus
        }
        assert(!typeChecks("gen.boundary(7)"))
        val tx  = gen.boundary(true)
        tx
      }.negotiate
      val sink                                                       = wrapper("SinkWrapper") {
        val gen = generator(sinkDef) {
          val bus = inward(Bus).fixed(true)
          parameters(edge => Right(edge(bus).width))
          bus
        }
        assert(!typeChecks("gen.boundary(true)"))
        val rx  = gen.boundary(7)
        rx
      }.negotiate
      def connect(sender: ResolvedDesign[OutwardBoundary[Bus.type]]) = wrapper("Top") {
        val a = sender.instantiate()
        val b = sink.instantiate()
        b.ports <-- a.ports
        EmptyTuple
      }.negotiate
      val top                                                        = connect(source(7))
      assert(
        top.wirePlans.map(w => w.from -> w.to) ==
          Vector(LocalEndpoint.ChildPort("a", "tx") -> LocalEndpoint.ChildPort("b", "rx"))
      )
      assert(top.dependencies.map(_._1.path) == Vector(Vector("a"), Vector("b")))
      val mismatch                                                   = intercept[NegotiationException](connect(source(9)))
      assert(mismatch.getMessage.contains("changes the frozen contract"))
    }

    test("matching local names cannot bind a private node of another wrapper") {
      var captured                      = Option.empty[Bus.Inward]
      def wrapperWithSink(name: String) = wrapper(name) {
        val sink = generator(sinkDef) {
          val bus = inward(Bus).fixed(true)
          parameters(edge => Right(edge(bus).width))
          bus
        }
        val mem  = captured.getOrElse(sink).boundary(7)
        captured = Some(sink)
        mem
      }
      wrapperWithSink("First").negotiate
      val failure                       = intercept[NegotiationException](wrapperWithSink("Second").negotiate)
      assert(failure.getMessage.contains("belongs to another wrapper"))
    }

    test("parameters reject another generator's port even at the same instance path") {
      var captured                         = Option.empty[Bus.Inward]
      def reader(name: String, width: Int) = wrapper(name) {
        val ip  = generator(sinkDef) {
          val cmd      = inward(Bus).fixed(false)
          val selected = captured.getOrElse(cmd)
          captured = Some(cmd)
          parameters(edge => Right(edge(selected).width))
          cmd
        }
        val bus = ip.boundary(width)
        bus
      }

      val first  = reader("First", 3).negotiate
      assert(first.generatorModules.map(_.fullParam) == Vector(3))
      val second = reader("Second", 5)
      val error  = intercept[NegotiationException](second.negotiate)
      assert(error.getMessage.contains("ip#cmd"), error.getMessage.contains("declared by this generator"))
      captured = None
      assert(second.negotiate.generatorModules.map(_.fullParam) == Vector(5))
    }

    test("parameters reject a sibling generator's port on the same connection") {
      val design = wrapper("Top") {
        val source = generator(sourceDef) {
          val bus = outward(Bus).fixed(8)
          parameters(edge => Right(edge(bus).width))
          bus
        }
        val sink   = generator(sinkDef) {
          val bus = inward(Bus).fixed(false)
          parameters(edge => Right(edge(source).width))
          bus
        }
        sink <-- source
        EmptyTuple
      }
      val error  = intercept[NegotiationException](design.negotiate)
      assert(error.getMessage.contains("port source#bus was not declared by this generator instance (sink)"))
    }

    test("derive resolves each source handle in its own generator instance") {
      var capturedDraft                   = Option.empty[Bus.OutwardDraft]
      var capturedPort                    = Option.empty[Bus.Inward]
      def relay(name: String, width: Int) = wrapper(name) {
        val ip  = generator(sinkDef) {
          val cmd = inward(Bus)
          val irq = outward(Bus)
          val in  = cmd.derive(capturedDraft.getOrElse(irq))(Right(_))
          val out = irq.derive((in, Vector(capturedPort.getOrElse(in)))) { case (_, widths) => Right(widths.head) }
          capturedDraft = Some(irq)
          capturedPort = Some(in)
          parameters(edge => Right(edge(out).width))
          (in, out)
        }
        val cmd = ip._1.boundary(width)
        val irq = ip._2.boundary(false)
        (cmd, irq)
      }

      assert(relay("First", 3).negotiate.edge(_._2).value == Link(3))
      val second     = relay("Second", 5)
      val draftError = intercept[NegotiationException](second.negotiate)
      assert(draftError.getMessage.contains("ip#cmd reads ip#irq"))

      capturedDraft = None
      val portError = intercept[NegotiationException](second.negotiate)
      assert(portError.getMessage.contains("ip#irq reads ip#cmd"))

      capturedPort = None
      assert(second.negotiate.edge(_._2).value == Link(5))
    }

    test("derive rejects a port from a sibling generator in the same wrapper") {
      val design = wrapper("Top") {
        val sink  = generator(sinkDef) {
          val cmd = inward(Bus).fixed(false)
          parameters(_ => Right(0))
          cmd
        }
        val relay = generator(sourceDef) {
          val irq = outward(Bus).derive(sink)(Right(_))
          parameters(_ => Right(0))
          irq
        }
        val cmd   = sink.boundary(3)
        val irq   = relay.boundary(false)
        (cmd, irq)
      }
      val error  = intercept[NegotiationException](design.negotiate)
      assert(error.getMessage.contains("relay#irq reads sink#cmd"))
    }

    test("rule failures report the reason and the failing declaration") {
      def failure(width: Int, ready: Boolean = true): String =
        val design = wrapper("Relay") {
          val relay = generator(sinkDef) {
            val input  = inward(Bus)
            val output = outward(Bus)
            val in     = input.derive(output)(ok => Either.cond(ok, ok, "receiver disabled"))
            val out    = output.derive(input)(w => Either.cond(w > 0, w, "empty input"))
            parameters { edge =>
              val bits = edge(in).width
              Either.cond(bits <= 16, bits, "relay supports at most 16 bits")
            }
            probe(
              "trace",
              ProbeContract().from[Int]((bits, _) => Either.cond(bits == 8, None, "trace requires 8 bits"))
            )
            (in, out)
          }
          val in    = relay._1.boundary(width)
          val out   = relay._2.boundary(ready)
          (in, out)
        }
        intercept[NegotiationException](design.negotiate).getMessage

      val failures = Seq(
        failure(0)                -> "relay#output (Outward): empty input; inputs [relay#input=0]",
        failure(4, ready = false) -> "relay#input (Inward): receiver disabled; inputs [relay#output=false]",
        failure(9)                -> "relay cannot take its parameters: relay supports at most 16 bits",
        failure(2)                -> "probe relay#trace selects nothing: trace requires 8 bits"
      )
      failures.foreach { (message, expected) =>
        assert(message.contains(expected), message.contains("WrapperLifecycleSpec.scala:"))
      }
    }

    test("protocol fields and probe targets take hardware base types") {
      import ProtocolInterface.*
      val lanes:   Vector[BaseType] = Vector(UInt(8), SInt(8))
      val payload: BaseType         = Bundle(lanes.zipWithIndex.map((lane, i) => Field(s"lane$i", Vec(2, lane))))
      val debug = Vector("Debug")
      val trace = Probe(payload, debug)
      assert(upickle.default.writeJs(trace).obj("inner") == upickle.default.writeJs(payload))
      assert(
        !typeChecks("""Field("trace", trace)"""),
        !typeChecks("Vec(2, trace)"),
        !typeChecks("Probe(trace, debug)")
      )
    }

    test("negotiation reports invalid names even for unselected probe ports") {
      val reference = ProtocolInterface.Probe(ProtocolInterface.UInt(8), Vector("Debug"))
      val ports     = Vector(ProbePort("", reference), ProbePort("bad.name", reference))
      val emitter   = new GeneratorDefinition[Int]("Emitter"):
        override def probeDeclaration(width: Int) = ProbeDeclaration(ports)
      val top       = wrapper("Top") {
        val source = generator(emitter) { parameters(_ => Right(8)) }
        EmptyTuple
      }
      val message   = intercept[NegotiationException](top.negotiate).getMessage
      assert(
        message.contains("public probe source# is not a legal name"),
        message.contains("public probe source#bad.name is not a legal name"),
        message.contains("WrapperLifecycleSpec.scala:")
      )
    }

    test("published probes retain their declared layer paths") {
      var declarations = 0
      assert(!typeChecks("ProtocolInterface.Probe(ProtocolInterface.Bool)"))
      assert(!typeChecks("ProtocolInterface.Probe(ProtocolInterface.Bool, None)"))

      val paths    = Vector(Vector("Verify"), Vector("Debug", "Trace"), Vector("Debug", "Checks"), Vector("Debug"))
      val ports    = paths.zipWithIndex.map { (path, index) =>
        ProbePort(s"p$index", ProtocolInterface.Probe(ProtocolInterface.UInt(1), path))
      }
      val emitter  = new GeneratorDefinition[Int]("Emitter"):
        override def probeDeclaration(n: Int) =
          declarations += 1
          ProbeDeclaration(ports)
      val contract = ProbeContract()
      val design   = wrapper("Layers") {
        val source = generator(emitter) {
          parameters(_ => Right(1))
          ports.foreach(p => probe(p.name, contract.from[Int]((_, _) => Right(Some(p.name)))))
        }
        EmptyTuple
      }.negotiate
      assert(design.generatorModules.head.probePorts == ports, declarations == 1)
      assert(design.probes(contract).map(_.port.reference.layer) == paths)
    }

    test("each instance freezes its observed ports once after probe selection") {
      var calls    = Vector.empty[String]
      val cell     = new GeneratorDefinition[Int]("Cell"):
        override def observedPorts(width: Int): Vector[ResolvedPublicPort] =
          calls :+= s"observe $width"
          Vector.empty
      val selector = ProbeContract().from[Int] { (width, _) =>
        calls :+= s"select $width"
        Right(None)
      }
      val top      = wrapper("Top") {
        for width <- Seq(8, 16) do
          generator(cell)(
            using name = s"cell$width"
          ) {
            parameters(_ => Right(width))
            probe("trace", selector)
          }
        EmptyTuple
      }.negotiate

      val expected = Vector("select 8", "select 16", "observe 8", "observe 16")
      assert(calls == expected)
      assert(top.generatorModules.map(_.observedPorts) == Vector(Vector.empty, Vector.empty))
      assert(Export.plan(top)("probeInputsByObserver").obj.isEmpty)
      assert(calls == expected)
    }

    test("a parent reads an explicitly forwarded probe at its direct child's port") {
      val trace    = ProbeContract()
      val layer    = Vector("Debug", "Trace")
      val selector = trace.from((_, _) => Right(Some("trace_word")))
      val leaf     = wrapper("Leaf") {
        val emitterDef = new GeneratorDefinition[Int]("Emitter"):
          override def probeDeclaration(width: Int): ProbeDeclaration =
            val reference = ProtocolInterface.Probe(ProtocolInterface.UInt(width), layer)
            ProbeDeclaration(Vector(ProbePort("trace_word", reference)))
        val emitter    = generator(emitterDef) {
          parameters(_ => Right(8))
          probe("signal", selector)
        }
        EmptyTuple
      }.negotiate
      val middle   = wrapper("Middle") {
        val child = leaf.instantiate()(
          using name = "child_0"
        )
        child.probes(trace).head.boundary
        EmptyTuple
      }.negotiate
      val top      = wrapper("Top") {
        val mid         = middle.instantiate()
        val signal      = mid.probes(trace).head
        val observerDef = new GeneratorDefinition[Int]("Observer"):
          override def observedPorts(width: Int) = Vector(signal.port, signal.port)
        val observer    = generator(observerDef) {
          parameters { _ =>
            signal.port.reference.inner match
              case ProtocolInterface.UInt(width) => Right(width)
              case _                             => Left("expected an unsigned trace")
          }
        }
        EmptyTuple
      }.negotiate
      val port     = middle.portPlans.head.name
      val signal   = middle.probes(trace).head
      val observer = top.generatorModules.head
      assert(
        signal.contract eq trace,
        signal.id.toString == "child_0.emitter#signal",
        observer.fullParam == 8,
        observer.probePorts.isEmpty
      )
      val plan     = Export.plan(middle)
      assert(plan.obj.keySet == Set("publishedProbes", "probeInputsByObserver", "ports", "wires"))
      assert(plan("publishedProbes")(0).obj.keySet == Set("id", "source", "reference"))
      assert(
        plan("publishedProbes")(0)("reference") == ujson.Obj(
          "type"  -> "probe",
          "inner" -> ujson.Obj("type" -> "uint", "width" -> 8),
          "layer" -> ujson.Arr("Debug", "Trace")
        )
      )
      assert(
        plan("ports")(0).obj.keySet == Set("name", "direction", "portType", "loc"),
        plan("ports")(0)("portType") == plan("publishedProbes")(0)("reference")
      )
      assert(plan("wires")(0).obj.keySet == Set("from", "to", "kind", "loc"))
      val input    = Export.plan(top)("probeInputsByObserver")("observer")(0)
      assert(input("reference") == plan("publishedProbes")(0)("reference"))
      assert(
        leaf.generatorModules.head.observedPorts.isEmpty,
        observer.observedPorts.map(_.id.toString) == Vector("mid.child_0.emitter#trace_word")
      )
      assert(port == "inst_child$u0_inst_emitter_probe_trace$uword_out", plan("ports")(0)("name").str == port)
      val read     = top.wirePlans.head
      assert(top.wirePlans.size == 1, top.portPlans.isEmpty, read.kind == WireKind.ReadReference)
      assert(
        read.from == LocalEndpoint.ChildPort("mid", port),
        read.to == LocalEndpoint.ChildPort("observer", "inst_mid_inst_child$u0_inst_emitter_probe_trace$uword_out")
      )
    }

    test("two concurrent DUTs share a child") {
      val builds            = new AtomicInteger
      val tile              = wrapper("Tile") {
        builds.incrementAndGet()
        EmptyTuple
      }
      val bothParents       = new CyclicBarrier(2)
      def dut(name: String) = wrapper(name) {
        bothParents.await(5, SECONDS)
        val child = tile.negotiate.instantiate()
        EmptyTuple
      }
      val pool              = Executors.newVirtualThreadPerTaskExecutor()
      try
        val a      = pool.submit(() => dut("DutA").negotiate)
        val b      = pool.submit(() => dut("DutB").negotiate)
        val childA = a.get(5, SECONDS).dependencies.head._2
        val childB = b.get(5, SECONDS).dependencies.head._2
        assert(childA eq childB, builds.get() == 1)
      finally pool.shutdownNow()
    }

    test("a failed negotiation can be retried") {
      val failure = new IllegalStateException("build failed")
      var builds  = 0
      val design  = wrapper("Retry") {
        builds += 1
        if builds == 1 then throw failure
        EmptyTuple
      }
      assert(intercept[IllegalStateException](design.negotiate) eq failure)
      val success = design.negotiate
      assert(design.negotiate eq success, builds == 2)
    }

    test("recursive negotiation reports the cycle") {
      lazy val loop: Wrapper[EmptyTuple] = wrapper("Loop") { loop.negotiate; EmptyTuple }
      val pool = Executors.newVirtualThreadPerTaskExecutor()
      try
        val call    = pool.submit(() => loop.negotiate)
        val failure = intercept[ExecutionException](call.get(5, SECONDS)).getCause
        assert(failure.isInstanceOf[NegotiationException], failure.getMessage.contains("Loop -> Loop"))
      finally pool.shutdownNow()
    }

    test("a cycle across negotiating threads releases both callers") {
      val building = new CyclicBarrier(2)
      lazy val a: Wrapper[EmptyTuple] = wrapper("A") {
        building.await(5, SECONDS)
        b.negotiate
        EmptyTuple
      }
      lazy val b: Wrapper[EmptyTuple] = wrapper("B") {
        building.await(5, SECONDS)
        a.negotiate
        EmptyTuple
      }
      val pool = Executors.newVirtualThreadPerTaskExecutor()
      try
        val calls    = Seq(pool.submit(() => a.negotiate), pool.submit(() => b.negotiate))
        val failures = calls.map(call => intercept[ExecutionException](call.get(5, SECONDS)).getCause)
        val failure  = failures.head
        assert(failure.isInstanceOf[NegotiationException], failures.last eq failure)
        assert(Seq("A -> B -> A", "B -> A -> B").exists(failure.getMessage.contains))
      finally pool.shutdownNow()
    }
  }
