package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap
import scala.util.boundary

/** Resolves a wrapper's connections, checks its frozen instances, then computes each generator's full parameter and
  * plans the hardware ports and wires.
  */
private[syntheke] object Negotiator:

  def build[A](design: Wrapper[A]): ResolvedDesign[A] =
    val session                   = new BuildSession
    val (spec, ports)             = session.build(design.moduleName, design.loc)(design.body)
    report(
      "design boundaries",
      design.boundaryShape
        .boundaries(ports)
        .filterNot(b => spec.boundaries.exists(_ eq b))
        .map(b =>
          s"design ${design.moduleName} hands out ${b.id}, which is not one of its boundaries; forward it with " +
            s"`.boundary`, at ${at(design.loc)}"
        )
    )
    val imports                   = session.imports
    report("structure", structure(spec))
    val (down, up)                = propagate(spec, parameterOrder(spec))
    val (edges, pending)          = settle(spec, down, up, imports)
    report("integration", imports.flatMap(_.violations(edges)))
    val inputs                    = domainInputs(spec, edges, imports)
    val instanceProbes            = imports.map(_.probeCatalog).reduceOption(_.combined(_))
    val (generators, localProbes) = assemble(spec, edges, instanceProbes, session.owns)
    val published                 = localProbes.combined(new ProbeCatalog(session.forwardedProbes))
    val (plannedPorts, wires)     =
      Planner.plan(spec, edges, published, generators, VectorMap.from(imports.map(i => i.root -> i.loc)))
    ResolvedDesign(
      ports,
      spec,
      edges,
      inputs,
      pending,
      generators,
      plannedPorts,
      wires,
      published,
      imports.map(i => i.root -> i.definition)
    )(
      using design.boundaryShape
    )

  private def at(locs: SourceLoc*): String = locs.map(_.show).mkString(", ")

  private def structure(spec: DesignSpec): Vector[String] =
    val definitions = spec.generatorModules.foldLeft(Vector.empty[GeneratorDefinition[?]]) { (seen, instance) =>
      val definition = instance.definition
      if seen.exists(_.owner eq definition.owner) then seen else seen :+ definition
    }
    val nameErrors  = definitions.groupedBy(_.name).collect {
      case (name, conflicts) if conflicts.sizeIs > 1 =>
        s"generator name '$name' is used by ${conflicts.size} distinct definitions"
    }
    val binds       = spec.binds.flatMap { b =>
      (spec.nodeSpec(b.source), spec.nodeSpec(b.target)) match
        case (None, _)                    => Vector(s"bind source ${b.source} is not a node of this design, at ${at(b.loc)}")
        case (_, None)                    => Vector(s"bind target ${b.target} is not a node of this design, at ${at(b.loc)}")
        case (Some(source), Some(target)) =>
          Option
            .when(!(source.protocol eq target.protocol))(
              s"${b.id} joins different protocols, at ${at(b.loc, source.loc, target.loc)}"
            )
            .toVector
    }
    val asSource    = VectorMap.from(spec.binds.groupedBy(_.source))
    val asTarget    = VectorMap.from(spec.binds.groupedBy(_.target))
    val once        = for
      m     <- spec.nodeModules
      n     <- m.nodes
      id     = ModuleNodeId(m.id, n.name)
      joined = n.direction match
                 case NodeDirection.Outward => asSource.getOrElse(id, Vector.empty)
                 case NodeDirection.Inward  => asTarget.getOrElse(id, Vector.empty)
      if joined.size != 1
    yield s"${n.direction.toString.toLowerCase} node $id is in ${joined.size} binds, not exactly 1, at ${at((joined.map(_.loc) :+ n.loc)*)}"
    nameErrors ++ binds ++ once

  /** Kahn's algorithm, taking the least ready node first; on a cycle, the nodes on it in order. */
  private def topologicalOrder[A: Ordering](nodes: Vector[A], successors: A => Vector[A])
    : Either[Vector[A], Vector[A]] =
    val indegree =
      VectorMap.from(nodes.map(_ -> 0)) ++ nodes.flatMap(successors).groupedBy(identity).map((n, in) => n -> in.size)
    @annotation.tailrec
    def kahn(ready: Vector[A], degrees: VectorMap[A, Int], result: Vector[A]): Vector[A] = ready match
      case head +: rest =>
        val (next, opened) = successors(head).foldLeft(degrees -> Vector.empty[A]) { case ((current, opened), s) =>
          val degree = current(s) - 1
          current.updated(s, degree) -> (if degree == 0 then opened :+ s else opened)
        }
        kahn((rest ++ opened).sorted, next, result :+ head)
      case _            => result
    val sorted   = kahn(nodes.filter(indegree(_) == 0).sorted, indegree, Vector.empty)
    if sorted.size == nodes.size then Right(sorted)
    else
      val remainder = nodes.filterNot(sorted.contains)
      def cyclic(id: A): Boolean =
        @annotation.tailrec
        def visit(frontier: Vector[A], seen: Vector[A]): Boolean = frontier match
          case head +: tail =>
            if head == id then true
            else if seen.contains(head) then visit(tail, seen)
            else visit(tail ++ successors(head).filter(remainder.contains), seen :+ head)
          case _            => false
        visit(successors(id).filter(remainder.contains), Vector.empty)
      Left(remainder.filter(cyclic).sorted)

  /** Binds lead from source to target; inside a module an outward node follows the inward nodes it reads, and an inward
    * node precedes the outward nodes it reads.
    */
  private def parameterOrder(spec: DesignSpec): Vector[ModuleNodeId] =
    val nodes                    = for m <- spec.nodeModules; n <- m.nodes yield ModuleNodeId(m.id, n.name) -> n
    val nodeIds                  = nodes.map(_._1)
    val reads                    = for
      (id, n) <- nodes
      read    <- n.computation.reads
    yield if n.direction == NodeDirection.Outward then read -> id else id -> read
    val edges                    = spec.binds.map(b => b.source -> b.target) ++ reads
    given Ordering[ModuleNodeId] = Ordering.by(VectorMap.from(nodeIds.iterator.zipWithIndex))
    val successors               = VectorMap.from(edges.groupedBy(_._1).map((from, out) => from -> out.map(_._2)))
    topologicalOrder(nodeIds, successors.getOrElse(_, Vector.empty)) match
      case Right(sorted) => sorted
      case Left(cycle)   =>
        fail(
          s"parameter dependency graph has a cycle through ${cycle.mkString(", ")}",
          cycle.flatMap(spec.nodeSpec(_).map(_.loc))*
        )

  private def propagate(spec: DesignSpec, order: Vector[ModuleNodeId])
    : (VectorMap[ModuleNodeId, Any], VectorMap[ModuleNodeId, Any]) =
    val sourceOf = VectorMap.from(spec.binds.map(b => b.target -> b.source))
    val targetOf = VectorMap.from(spec.binds.map(b => b.source -> b.target))

    def show(id: ModuleNodeId, value: Any): String =
      val node = spec.nodeSpec(id).get
      val p    = node.protocol
      val json = node.direction match
        case NodeDirection.Inward  => p.writers.down(value.asInstanceOf[p.Down])
        case NodeDirection.Outward => p.writers.up(value.asInstanceOf[p.Up])
      s"$id=$json"

    def evaluate(values: VectorMap[ModuleNodeId, Any], id: ModuleNodeId): Any =
      val node   = spec.nodeSpec(id).get
      val inputs = node.computation.reads.map(read => read -> values(read))
      node.computation
        .compute(VectorMap.from(inputs))
        .fold(
          message =>
            fail(
              s"propagation failed at $id (${node.direction}): $message; inputs [${inputs.map(show).mkString(", ")}]",
              node.loc
            ),
          identity
        )

    def pass(order: Vector[ModuleNodeId], computed: NodeDirection, across: VectorMap[ModuleNodeId, ModuleNodeId]) =
      order.foldLeft(VectorMap.empty[ModuleNodeId, Any]) { (values, id) =>
        values.updated(
          id,
          if spec.nodeSpec(id).get.direction == computed then evaluate(values, id) else values(across(id))
        )
      }
    (pass(order, NodeDirection.Outward, sourceOf), pass(order.reverse, NodeDirection.Inward, targetOf))

  private def settle(
    spec:    DesignSpec,
    down:    VectorMap[ModuleNodeId, Any],
    up:      VectorMap[ModuleNodeId, Any],
    imports: Vector[BoundaryImport]
  ): (Vector[ResolvedEdge[?]], Vector[PendingConnection]) =
    val pending  = Vector.newBuilder[PendingConnection]
    val errors   = Vector.newBuilder[String]
    val exterior = spec.boundaries.map(_.terminal.id).toSet

    def settleLink(
      p:      Protocol
    )(bind:   BindDecl,
      d:      p.Down,
      u:      p.Up,
      frozen: Option[ResolvedEdge[?]] = None
    ): Option[ResolvedEdge[p.type]] =
      val waiting = Vector.newBuilder[String]
      val result  = boundary[Either[String, p.Edge]]:
        val verify: Protocol.Check = (condition, message) =>
          condition match
            case false | Some(false) => boundary.break(Left(message))
            case None                => waiting += message
            case _                   => ()
        Right(p.negotiate(d, u, verify))
      result match
        case Left(message) =>
          errors += s"${bind.id}: $message (Down=${p.writers.down(d)}, Up=${p.writers.up(u)}), at ${bind.loc.show}"
          None
        case Right(value)  =>
          val edge     = ResolvedEdge[p.type](bind, p, d, u, value, p.portType(value))
          val messages = waiting.result()
          if frozen.exists(e => e.value != value || e.portType != edge.portType) then
            errors += s"${bind.id} changes the frozen edge at ${bind.loc.show}"
          if messages.nonEmpty then
            if edge.awaitsPeer || edge.domainRefs.exists(_.properties.isEmpty) then
              pending += new PendingConnection(edge, messages)
            else
              errors += s"${bind.id}: ${messages.mkString(", ")} is still pending with all inputs connected and bound, at ${bind.loc.show}"
          Some(edge)

    val edges = spec.binds.flatMap { bind =>
      val p = spec.nodeSpec(bind.source).get.protocol
      val d = down(bind.source).asInstanceOf[p.Down]
      val u = up(bind.target).asInstanceOf[p.Up]
      check(!Endpoint.isOpen(d) || exterior(bind.source), bind.loc)(
        s"${bind.source} must supply its own endpoint facts; Endpoint.open belongs on the outside of a boundary"
      )
      check(!Endpoint.isOpen(u) || exterior(bind.target), bind.loc)(
        s"${bind.target} must supply its own endpoint facts; Endpoint.open belongs on the outside of a boundary"
      )
      settleLink(p)(bind, d, u)
    }
    imports.flatMap(_.pendingConnections).foreach { c =>
      val e = c.edge
      settleLink(e.protocol)(e.bind, e.down, e.up, Some(e))
    }
    report("negotiation", errors.result())
    (edges, pending.result())

  private def domainInputs(spec: DesignSpec, edges: Vector[ResolvedEdge[?]], imports: Vector[BoundaryImport])
    : Vector[DomainInput[?]] =
    val uses     = spec.domains.flatMap(d => d.references.map(_ -> d.loc)) ++
      edges.flatMap(e => e.domainRefs.map(_ -> e.bind.loc)) ++
      imports.flatMap(i => i.actualDomains.map(_ -> i.loc))
    val inputs   = uses.collect { case (p: DomainInput[?], _) => p }.distinct
    val declared = spec.domains.toSet
    report(
      "domain references",
      uses.collect {
        case (d: DeclaredDomain[?], loc) if !declared(d) => s"$d belongs to another wrapper, at ${loc.show}"
      }.distinct ++ (inputs ++ spec.domains).groupedBy(_.id).collect {
        case (id, ds) if ds.size > 1 =>
          s"distinct domains share the name $id, at ${ds.map(_.loc.show).mkString(", ")}"
      }
    )
    inputs

  private def assemble(
    spec:     DesignSpec,
    edges:    Vector[ResolvedEdge[?]],
    imported: Option[ProbeCatalog],
    ownsPort: Port[?] => Boolean
  ): (Vector[ResolvedGeneratorModule[?]], ProbeCatalog) =
    val edgesByNode = ResolvedEdge.byNode(edges)

    final class Configured[FP](val spec: GeneratorModuleSpec[FP], edge: EdgeView):
      val fullParam: FP = spec.parameters(edge) match
        case Right(value)  => value
        case Left(message) => fail(s"${spec.id} cannot take its parameters: $message", spec.loc)
      val probeDeclaration = spec.definition.probeDeclaration(fullParam)

      def freeze: ResolvedGeneratorModule[FP] =
        val observed = spec.definition.observedPorts(fullParam).distinct
        ResolvedGeneratorModule(spec, fullParam, probeDeclaration.ports, observed)

    val configuredModules = spec.generatorModules.map { g =>
      def edge(port: Port[?]): port.protocol.Edge =
        check(port.id.module == g.id && ownsPort(port), g.loc)(
          s"port ${port.id} was not declared by this generator instance (${g.id})"
        )
        edgesByNode(port.id).forProtocol(port.protocol).value

      new Configured(g, edge)
    }
    report(
      "public probes",
      configuredModules.flatMap { g =>
        val id    = g.spec.id
        val loc   = g.spec.loc
        val names = g.probeDeclaration.ports.map(_.name)
        names
          .diff(names.distinct)
          .distinct
          .map(name => s"$id declares public probe '$name' twice, at ${at(loc)}") ++
          names
            .filterNot(DeclaredName.legal)
            .map(name => s"public probe $id#$name is not a legal name, at ${at(loc)}") ++
          names
            .filter(name => g.spec.nodes.exists(_.name == name))
            .map(name => s"public probe $id#$name has the name of a node, at ${at(loc)}")
      }
    )

    val local          = new ProbeCatalog(
      configuredModules.flatMap { generator =>
        generator.spec.probes.flatMap { declared =>
          declared.selector.resolve(generator.fullParam, generator.probeDeclaration) match
            case Left(message)         =>
              fail(s"probe ${declared.id} selects nothing: $message", declared.loc)
            case Right(None)           => Vector.empty
            case Right(Some(selected)) =>
              val portId = ModuleNodeId(generator.spec.id, selected.portName)
              val port   = generator.probeDeclaration.ports
                .find(_.name == selected.portName)
                .map(public => ResolvedPublicPort(portId, public.tpe))
                .getOrElse(
                  fail(s"probe ${declared.id} selects $portId, which is not public", declared.loc)
                )
              Vector(selected.build(declared.id, port))
        }
      }
    )
    val availablePorts = imported.fold(local)(_.combined(local)).ports.toSet

    val generators = configuredModules.map(_.freeze)
    report(
      "observations",
      generators.withFilter(_.observedPorts.nonEmpty).flatMap { observer =>
        val id     = observer.spec.id
        val loc    = observer.spec.loc
        val taken  = observer.spec.nodes.map(_.name) ++ observer.probePorts.map(_.name)
        val inputs = observer.observedPorts
        inputs
          .filterNot(availablePorts.contains)
          .map(p => s"$id observes ${p.id}, which is not in its design's catalog, at ${at(loc)}") ++
          inputs
            .filter(p => taken.contains(p.portName))
            .map(p => s"$id observes into '${p.portName}', the name of one of its ports, at ${at(loc)}")
      }
    )
    (generators, local)
