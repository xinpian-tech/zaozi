package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap

private[syntheke] object Planner:
  def plan(
    spec:       DesignSpec,
    edges:      Vector[ResolvedEdge[?]],
    probes:     ProbeCatalog,
    generators: Vector[ResolvedGeneratorModule[?]],
    instances:  VectorMap[ModuleId, SourceLoc]
  ): (Vector[PortPlan], Vector[WirePlan]) =
    val root = spec.root.id
    def endpoint(node: ModuleNodeId): LocalEndpoint =
      if node.module == BoundaryModuleSpec.exteriorId then LocalEndpoint.ThisPort(node.name)
      else LocalEndpoint.ChildPort(node.module.path.last, node.name)

    val data = edges.map { edge =>
      val bind = edge.bind
      val from = endpoint(bind.source)
      val to   = endpoint(bind.target)
      val port = (from, to) match
        case (LocalEndpoint.ThisPort(name), _) =>
          Some(PortPlan(PortDirection.Input, name, edge.portType, bind.loc))
        case (_, LocalEndpoint.ThisPort(name)) =>
          Some(PortPlan(PortDirection.Output, name, edge.portType, bind.loc))
        case _                                 => None
      (port, WirePlan(from, to, WireKind.Connect, bind.loc))
    }

    // An imported probe is visible at the direct child's published port, including when that child forwards it.
    def probeEndpoint(source: ResolvedPublicPort): (LocalEndpoint, SourceLoc) =
      val module  = source.id.module
      val child   = module.path.head
      val childId = root / child
      instances.get(childId) match
        case Some(loc) => (LocalEndpoint.ChildPort(child, source.portNameFrom(childId)), loc)
        case None      => (LocalEndpoint.ChildPort(child, source.id.name), spec.modules(module).loc)

    val reads        = generators.flatMap { observer =>
      observer.observedPorts.map { source =>
        val (from, loc) = probeEndpoint(source)
        val to          = LocalEndpoint.ChildPort(observer.spec.id.path.last, source.portName)
        WirePlan(from, to, WireKind.ReadReference, loc)
      }
    }
    val publications = probes.ports.map { source =>
      val (from, loc) = probeEndpoint(source)
      val port        = PortPlan(PortDirection.Output, source.portName, source.reference, loc)
      (port, WirePlan(from, LocalEndpoint.ThisPort(port.name), WireKind.DefineReference, loc))
    }
    val ports        = (data.flatMap(_._1) ++ publications.map(_._1)).distinct
    report(
      "port names",
      ports.groupedBy(_.name).collect {
        case (name, clashing) if clashing.sizeIs > 1 =>
          s"${clashing.size} ports of $root are named $name, at ${clashing.map(_.loc.show).distinct.mkString(", ")}"
      }
    )
    val wires        = (data.map(_._2) ++ reads ++ publications.map(_._2)).distinct
    (ports, wires)
