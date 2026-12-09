package me.jiuyang.syntheke

final case class ResolvedEdge[+P <: Protocol] private[syntheke] (
  bind:     BindDecl,
  protocol: P,
  down:     protocol.Down,
  up:       protocol.Up,
  value:    protocol.Edge,
  portType: ProtocolInterface.Bundle):
  private[syntheke] def awaitsPeer: Boolean = Endpoint.isOpen(down) || Endpoint.isOpen(up)

  private[syntheke] def mapDomains(f: DomainMap, placedBind: BindDecl = bind): ResolvedEdge[P] =
    val (d, u, e) = protocol.mapDomains(down, up, value)(f)
    ResolvedEdge(placedBind, protocol, d, u, e, portType)

  private[syntheke] lazy val domainRefs: Vector[DomainRef[?]] = DomainRef.referencedBy(f => mapDomains(f))

  private[syntheke] def forProtocol(p: Protocol): ResolvedEdge[p.type] =
    require(p eq protocol, s"${bind.id}: read with a protocol object other than the edge's own")
    this.asInstanceOf[ResolvedEdge[p.type]]

object ResolvedEdge:
  given [P <: Protocol]: upickle.default.Writer[ResolvedEdge[P]] =
    upickle.default.writer[ujson.Value].comap(Export.encodeEdge)

  private[syntheke] def byNode(edges: Vector[ResolvedEdge[?]]): Map[ModuleNodeId, ResolvedEdge[?]] =
    edges.iterator.flatMap(edge => Iterator(edge.bind.source -> edge, edge.bind.target -> edge)).toMap

  /** The edge of the bind `node` is in. */
  private[syntheke] def at(edges: Vector[ResolvedEdge[?]], node: ModuleNodeId): ResolvedEdge[?] =
    edges
      .find(e => e.bind.source == node || e.bind.target == node)
      .getOrElse(
        throw IllegalArgumentException(s"$node has no settled edge")
      )

/** A connection whose protocol needs an outside peer or a parent domain binding to finish its checks. */
final class PendingConnection private[syntheke] (
  private[syntheke] val edge: ResolvedEdge[?],
  val checks: Vector[String]):
  def bind: BindDecl = edge.bind

/** Reads the negotiated protocol value for a port declared by this generator instance. */
type EdgeView = (port: Port[?]) => port.protocol.Edge

/** A negotiated generator instance. Its probe outputs are in declaration order and its distinct observed sources are in
  * order of first use.
  */
final case class ResolvedGeneratorModule[FP] private[syntheke] (
  spec:          GeneratorModuleSpec[FP],
  fullParam:     FP,
  probePorts:    Vector[ProbePort],
  observedPorts: Vector[ResolvedPublicPort])

object ResolvedGeneratorModule:
  import upickle.default.{writeJs, writer, Writer}

  given [M <: ResolvedGeneratorModule[?]]: Writer[M] = writer[ujson.Value].comap { module =>
    val definition = module.spec.definition
    ujson.Obj(
      "instancePath" -> writeJs(module.spec.id),
      "generator"    -> definition.name,
      "fullParam"    -> writeJs(module.fullParam)(
        using definition.fullParamWriter
      )
    )
  }

enum PortDirection derives CanEqual:
  case Input, Output

/** How a planned wire is emitted: a data connection, a probe reference passed up a level, or a probe read into data. */
private[syntheke] enum WireKind derives CanEqual:
  case Connect, DefineReference, ReadReference

final case class PortPlan private[syntheke] (
  direction: PortDirection,
  name:      String,
  portType:  ProtocolInterface,
  loc:       SourceLoc)

private[syntheke] enum LocalEndpoint derives CanEqual:
  case ThisPort(name: String)
  case ChildPort(instance: String, port: String)

private[syntheke] final case class WirePlan(
  from: LocalEndpoint,
  to:   LocalEndpoint,
  kind: WireKind,
  loc:  SourceLoc)

final class ResolvedDesign[A] private[syntheke] (
  val ports:                          A,
  val spec:                           DesignSpec,
  val edges:                          Vector[ResolvedEdge[?]],
  val domainInputs:                   Vector[DomainInput[?]],
  val pendingConnections:             Vector[PendingConnection],
  val generatorModules:               Vector[ResolvedGeneratorModule[?]],
  val portPlans:                      Vector[PortPlan],
  private[syntheke] val wirePlans:    Vector[WirePlan],
  private[syntheke] val probeCatalog: ProbeCatalog,
  private[syntheke] val dependencies: Vector[(ModuleId, ResolvedDesign[?])]
)(
  using private[syntheke] val boundaryShape: BoundaryShape[A]):
  export probeCatalog.probes

  private[syntheke] def boundaryEdge[P <: Protocol](boundary: Boundary[P], loc: SourceLoc): ResolvedEdge[P] =
    check(spec.boundaries.exists(_.terminal eq boundary.terminal), loc)(
      s"boundary ${boundary.id} is not a boundary of ${spec.root.moduleName}"
    )
    ResolvedEdge.at(edges, boundary.terminal.id).forProtocol(boundary.protocol)
