package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap
import scala.collection.mutable

/** A placement substitutes the parent's domains into the child's frozen connections. */
private[syntheke] final class BoundaryImport(
  val definition: ResolvedDesign[?],
  placement:      DesignPlacement,
  bindings:       Seq[DomainBinding],
  val loc: SourceLoc):
  val root: ModuleId = placement.root
  private val name = definition.spec.root.moduleName

  private val arguments = bindings.groupBy(_.input)
  bindings.foreach { b =>
    check(definition.domainInputs.contains(b.input), loc)(s"${b.input} is not a domain input of $name")
  }
  val actualDomains     = definition.domainInputs.map { input =>
    val supplied =
      arguments.getOrElse(input, fail(s"missing binding for domain input $input of $name at $root", loc))
    check(supplied.size == 1, loc)(s"domain input $input of $name is bound more than once at $root")
    supplied.head.actual
  }

  private val copies = mutable.LinkedHashMap.empty[DeclaredDomain[?], DeclaredDomain[?]]
  private val substitute:                                      DomainMap    = [K <: DomainKind] => (domain: DomainRef[K]) => standing(domain)
  private def standing[K <: DomainKind](domain: DomainRef[K]): DomainRef[K] = domain match
    case p:        DomainInput[?]    => arguments(p).head.actual.asInstanceOf[DomainRef[K]]
    case declared: DeclaredDomain[K] =>
      copies
        .getOrElseUpdate(
          declared, {
            val placed = DomainId(ModuleId(root.path ++ domain.id.module.path), domain.id.name)
            new DeclaredDomain(declared.kind, placed, loc)(declared.kind.mapDomains(declared.declaration)(substitute))
          }
        )
        .asInstanceOf[DomainRef[K]]

  private val edges = VectorMap.from(placement.boundaries.map { (original, placed) =>
    placed.terminal -> definition.boundaryEdge(original, loc).mapDomains(substitute)
  })

  def contains(boundary: Boundary[?]):            Boolean         = edges.contains(boundary.terminal)
  def edge(boundary: Boundary[?], at: SourceLoc): ResolvedEdge[?] =
    edges.getOrElse(boundary.terminal, fail(s"boundary ${boundary.id} is not a boundary of $name", at))

  private def place(node: ModuleNodeId): ModuleNodeId = node.copy(module = ModuleId(root.path ++ node.module.path))

  // Public boundaries are negotiated on the parent's actual connections. Replay private pending links in place.
  private val boundaryBindIds = edges.valuesIterator.map(_.bind.id).toSet
  val pendingConnections      = definition.pendingConnections.collect {
    case pending if !boundaryBindIds(pending.bind.id) =>
      val bind       = pending.bind
      val placedBind = bind.copy(source = place(bind.source), target = place(bind.target))
      new PendingConnection(pending.edge.mapDomains(substitute, placedBind), pending.checks)
  }

  val copiedDomains: Vector[DomainRef[?]] = definition.spec.domains.map(d => substitute(d))

  private val entries = placement.boundaries.values.toVector.map { boundary =>
    val outward = boundary.isInstanceOf[OutwardBoundary[?]]
    val edge    = this.edge(boundary, loc)
    val node    = boundary.id
    val port: Port[?] =
      if outward then new OutwardPort(boundary.protocol, node) else new InwardPort(boundary.protocol, node)
    val spec = new NodeSpec(
      node.name,
      if outward then NodeDirection.Outward else NodeDirection.Inward,
      boundary.protocol,
      NodeComputation.constant(if outward then edge.down else edge.up),
      loc
    )
    (boundary.terminal, port, spec)
  }

  private val ports:               VectorMap[Port[?], Port[?]] = VectorMap.from(entries.map((terminal, port, _) => terminal -> port))
  val spec:                        BoundaryModuleSpec          = BoundaryModuleSpec(root, entries.map(_._3), loc)
  val probeCatalog:                ProbeCatalog                = placement.probeCatalog
  def port(boundary: Boundary[?]): Port[?]                     = ports(boundary.terminal)

  def violations(edges: Vector[ResolvedEdge[?]]): Vector[String] =
    placement.boundaries.values.toVector.collect {
      case boundary if {
            val (expected, actual) = (edge(boundary, loc), ResolvedEdge.at(edges, port(boundary).id))
            !Endpoint.accepts(expected.down, actual.down) || !Endpoint.accepts(expected.up, actual.up) ||
            actual.value != expected.value ||
            actual.portType != expected.portType
          } =>
        s"the instantiating design changes the frozen contract at ${boundary.id}, at ${loc.show}"
    }
