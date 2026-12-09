package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap

import scala.collection.mutable

private[syntheke] sealed trait BuildMode
private[syntheke] sealed trait WrapperMode       extends BuildMode
private[syntheke] sealed trait GeneratorMode[FP] extends BuildMode

private final class WrapperDraft(val moduleName: String) extends WrapperMode:
  val generators = mutable.ArrayBuffer.empty[GeneratorModuleSpec[?]]

private final case class NodeEntry(draft: NodeDraft[?], loc: SourceLoc, computation: Option[NodeComputation])

private final class GeneratorDraft[FP](val definition: GeneratorDefinition[FP]) extends GeneratorMode[FP]:
  val nodes  = mutable.ArrayBuffer.empty[NodeEntry]
  val probes = mutable.ArrayBuffer.empty[ProbeSpec[FP]]
  var params = Option.empty[EdgeView => Either[String, FP]]

private final class BuildFrame[+R <: BuildMode](val session: BuildSession, val id: ModuleId, val draft: R):
  def wrapper: WrapperDraft = draft.asInstanceOf[WrapperDraft]

/** One design's build: the frames of its module tree, its binds in declaration order, its boundaries and the frozen
  * designs it instantiates.
  */
private[syntheke] final class BuildSession:
  private val boundaryNodes = mutable.ArrayBuffer.empty[NodeSpec]
  private val boundaries    = mutable.ArrayBuffer.empty[Boundary[?]]
  private val imported      = mutable.ArrayBuffer.empty[BoundaryImport]
  private val probeExports  = mutable.ArrayBuffer.empty[ResolvedProbe]
  private val binds         = mutable.ArrayBuffer.empty[BindDecl]
  private val ownedPorts    = mutable.HashMap.empty[ModuleNodeId, Port[?]]
  private val domains       = mutable.ArrayBuffer.empty[DeclaredDomain[?]]
  private val stack         = mutable.ArrayBuffer.empty[BuildFrame[?]]
  private var root          = Option.empty[BuildFrame[WrapperMode]]
  private var frozen        = false

  def imports: Vector[BoundaryImport] = imported.toVector

  def importOf(boundary: Boundary[?], loc: SourceLoc): BoundaryImport =
    imports
      .find(_.contains(boundary))
      .getOrElse(
        fail(s"boundary ${boundary.id} is not a public boundary of an instantiated design", loc)
      )

  def instantiate[A](
    design:   ResolvedDesign[A],
    bindings: Seq[DomainBinding],
    id:       ModuleId,
    loc:      SourceLoc
  ): DesignInstance[A] =
    bindings.foreach { b =>
      b.actual match
        case d: DeclaredDomain[?] =>
          check(domains.contains(d) || imported.exists(_.copiedDomains.contains(d)), loc)(
            s"$d belongs to another wrapper"
          )
        case _: DomainInput[?]    => ()
    }
    val placement = new DesignPlacement(design, id)
    val ports     = design.boundaryShape.mapBoundaries(design.ports)(placement.boundaries)
    val instance  = new BoundaryImport(design, placement, bindings, loc)
    placement.boundaries.values.foreach(b => registerPort(instance.port(b)))
    imported += instance
    new DesignInstance(ports, instance.probeCatalog)

  def forwardProbe[R <: ResolvedProbe](probe: R, loc: SourceLoc): R =
    check(imports.exists(_.probeCatalog.nodes.exists(_ eq probe)), loc)(
      s"probe ${probe.id} is not public in an instantiated design"
    )
    probeExports += probe
    probe

  def registerPort[P <: Port[?]](port: P): P =
    ownedPorts(port.id) = port
    port

  def owns(port: Port[?]): Boolean = ownedPorts.get(port.id).exists(_ eq port)

  def recordBind[P <: Protocol](
    frame:  BuildFrame[?],
    source: OutwardPort[P] | OutwardBoundary[P],
    target: InwardPort[P] | InwardBoundary[P],
    loc:    SourceLoc
  ): Unit =
    def localPort(endpoint: Port[P] | Boundary[P]): Port[?] = endpoint match
      case port:     Port[?]     => port
      case boundary: Boundary[?] => importOf(boundary, loc).port(boundary)

    val out = localPort(source)
    val in  = localPort(target)
    requireCurrent(frame, s"bind ${out.id} -> ${in.id}", loc)
    check(owns(out), loc)(s"bind source ${out.id} belongs to another wrapper")
    check(owns(in), loc)(s"bind target ${in.id} belongs to another wrapper")
    binds += BindDecl(out.id, in.id, loc)

  def declareDomain(domain: DeclaredDomain[?], loc: SourceLoc): Unit =
    check(!domains.exists(_.id.name == domain.id.name), loc)(s"duplicate domain '${domain.id.name}'")
    domains += domain

  def registerBoundary(
    boundary:    Boundary[?],
    direction:   NodeDirection,
    computation: NodeComputation,
    loc:         SourceLoc
  ): Unit =
    val name = boundary.terminal.id.name
    check(!boundaryNodes.exists(_.name == name), loc)(s"duplicate boundary '$name'")
    boundaryNodes += new NodeSpec(name, direction, boundary.protocol, computation, loc)
    boundaries += boundary

  def forwardedProbes: Vector[ResolvedProbe] = probeExports.toVector

  def requireCurrent(frame: BuildFrame[?], what: String, loc: SourceLoc): Unit =
    check(!frozen && stack.lastOption.contains(frame), loc)(s"$what outside module ${frame.id}'s body")

  def build[A](rootModuleName: String, loc: SourceLoc)(body: WrapperScope ?=> A): (DesignSpec, A) =
    check(root.isEmpty, loc)("a design builds once")
    DeclaredName.check(rootModuleName, "root wrapper module name", loc)
    val rootFrame = new BuildFrame(this, ModuleId.root, new WrapperDraft(rootModuleName))
    root = Some(rootFrame)
    val result    = run(rootFrame) {
      body(
        using new BuildContext[WrapperMode](rootFrame)
      )
    }
    (freeze(rootFrame, loc), result)

  def runGenerator[FP, A](
    parent:  BuildFrame[?],
    child:   BuildFrame[GeneratorMode[FP]],
    context: GeneratorScope[FP],
    loc:     SourceLoc
  )(body:    GeneratorScope[FP] ?=> A
  ): A =
    val (result, generator) = run(child) {
      val value = body(
        using context
      )
      (value, context.generatorSpec(loc))
    }
    requireCurrent(parent, s"close ${child.id}", loc)
    parent.wrapper.generators += generator
    result

  private def run[A](frame: BuildFrame[?])(body: => A): A =
    stack += frame
    try body
    finally stack.dropRightInPlace(1)

  private def freeze(rootFrame: BuildFrame[WrapperMode], loc: SourceLoc): DesignSpec =
    val wrapper  = WrapperModuleSpec(rootFrame.wrapper.moduleName, loc)
    val boundary = Option.when(boundaryNodes.nonEmpty)(
      BoundaryModuleSpec(wrapper.id, boundaryNodes.toVector, loc)
    )
    val modules  = (wrapper +: rootFrame.wrapper.generators.toVector) ++ boundary ++ imports.map(_.spec)
    frozen = true
    new DesignSpec(
      modules = VectorMap.from(modules.map(m => m.id -> m)),
      binds = binds.toVector,
      domains = domains.toVector ++ imports.flatMap(_.copiedDomains),
      root = wrapper,
      boundaries = boundaries.toVector
    )

/** The context a module body runs in. */
private[syntheke] final class BuildContext[+R <: BuildMode] private[syntheke] (private val frame: BuildFrame[R]):

  private[syntheke] val id: ModuleId = frame.id

  private def session: BuildSession = frame.session

  private def requireOpen(what: String, loc: SourceLoc): Unit = session.requireCurrent(frame, what, loc)

  private[syntheke] def declareDomain[K <: DomainKind](
    kind:       K,
    name:       String,
    properties: kind.Properties,
    loc:        SourceLoc
  ): DeclaredDomain[K] =
    requireOpen(s"domain '$name'", loc)
    check(id == ModuleId.root, loc)(
      s"domain '$name' is declared in $id; domains are declared at the design root"
    )
    DeclaredName.check(name, s"domain name in $id", loc)
    val domain = new DeclaredDomain(kind, DomainId(id, name), loc)(properties)
    session.declareDomain(domain, loc)
    domain

  private def childId(name: String, loc: SourceLoc): ModuleId =
    requireOpen(s"instance '$name'", loc)
    DeclaredName.check(name, s"instance name in $id", loc)
    check(
      !frame.wrapper.generators.exists(_.id.path.last == name) && !session.imports.exists(_.root == id / name),
      loc
    )(s"duplicate instance name '$name' in $id")
    id / name

  private[syntheke] def instantiate[A](
    design:   ResolvedDesign[A],
    bindings: Seq[DomainBinding],
    name:     String,
    loc:      SourceLoc
  ): DesignInstance[A] =
    session.instantiate(design, bindings, childId(name, loc), loc)

  private[syntheke] def generator[FP, A](
    name:       String,
    definition: GeneratorDefinition[FP],
    loc:        SourceLoc
  )(body:       GeneratorScope[FP] ?=> A
  ): A =
    val child   = new BuildFrame(session, childId(name, loc), new GeneratorDraft(definition))
    val context = new BuildContext[GeneratorMode[FP]](child)
    session.runGenerator(frame, child, context, loc)(body)

  private[syntheke] def recordBind[P <: Protocol](
    source: OutwardPort[P] | OutwardBoundary[P],
    target: InwardPort[P] | InwardBoundary[P],
    loc:    SourceLoc
  ): Unit = session.recordBind(frame, source, target, loc)

  private def boundaryId(name: String, loc: SourceLoc): ModuleNodeId =
    requireOpen("design boundary", loc)
    check(id == ModuleId.root, loc)("boundaries belong to the design root")
    DeclaredName.check(name, "boundary name", loc)
    ModuleNodeId(BoundaryModuleSpec.exteriorId, name)

  private[syntheke] def boundary[P <: Protocol](
    target: InwardPort[P],
    down:   NodeComputation,
    name:   String,
    loc:    SourceLoc
  ): InwardBoundary[P] =
    val external = session.registerPort(new OutwardPort(target.protocol, boundaryId(name, loc)))
    recordBind(external, target, loc)
    val boundary = new InwardBoundary(external)
    session.registerBoundary(boundary, NodeDirection.Outward, down, loc)
    boundary

  private[syntheke] def boundary[P <: Protocol](
    source: OutwardPort[P],
    up:     NodeComputation,
    name:   String,
    loc:    SourceLoc
  ): OutwardBoundary[P] =
    val external = session.registerPort(new InwardPort(source.protocol, boundaryId(name, loc)))
    recordBind(source, external, loc)
    val boundary = new OutwardBoundary(external)
    session.registerBoundary(boundary, NodeDirection.Inward, up, loc)
    boundary

  private[syntheke] def forwardBoundaries[A](
    ports:               A,
    name:                String,
    loc:                 SourceLoc
  )(
    using boundaryShape: BoundaryShape[A]
  ): A =
    val single    = ports.isInstanceOf[Boundary[?]]
    val forwarded = mutable.HashMap.empty[Boundary[?], Boundary[?]]
    def forward(child: Boundary[?]): Boundary[?] =
      val imported = session.importOf(child, loc)
      val edge     = imported.edge(child, loc)
      val portName = if single then name else child.id.name
      imported.port(child) match
        case target: InwardPort[?]  => boundary(target, NodeComputation.constant(edge.down), portName, loc)
        case source: OutwardPort[?] => boundary(source, NodeComputation.constant(edge.up), portName, loc)

    boundaryShape.mapBoundaries(ports)(child => forwarded.getOrElseUpdate(child, forward(child)))

  private[syntheke] def forwardProbe[R <: ResolvedProbe](probe: R, loc: SourceLoc): R =
    requireOpen("public probe boundary", loc)
    check(id == ModuleId.root, loc)("probe boundaries belong to the design root")
    session.forwardProbe(probe, loc)

private[syntheke] object BuildContext:
  private def generatorDraft[FP](mode: GeneratorMode[FP]): GeneratorDraft[FP] = mode match
    case draft: GeneratorDraft[FP] => draft

  extension [FP](context: GeneratorScope[FP])
    private def reserveName(name: String, loc: SourceLoc): GeneratorDraft[FP] =
      context.requireOpen(s"declaration '$name'", loc)
      DeclaredName.check(name, s"declaration name in ${context.id}", loc)
      val draft = generatorDraft(context.frame.draft)
      check(!draft.nodes.exists(_.draft.id.name == name) && !draft.probes.exists(_.id.name == name), loc)(
        s"duplicate declaration name '$name' in ${context.id}"
      )
      draft

    private[syntheke] def declareProbe(name: String, selector: ProbeSelector[FP], loc: SourceLoc): Unit =
      val draft = reserveName(name, loc)
      draft.probes += new ProbeSpec(ModuleNodeId(context.id, name), selector, loc)

    private[syntheke] def inward(p: Protocol, name: String, loc: SourceLoc): p.InwardDraft =
      val draft  = reserveName(name, loc)
      val nodeId = ModuleNodeId(context.id, name)
      val node   = new InwardNodeDraft[p.type](p, context, nodeId)
      draft.nodes += NodeEntry(node, loc, None)
      node

    private[syntheke] def outward(p: Protocol, name: String, loc: SourceLoc): p.OutwardDraft =
      val draft  = reserveName(name, loc)
      val nodeId = ModuleNodeId(context.id, name)
      val node   = new OutwardNodeDraft[p.type](p, context, nodeId)
      draft.nodes += NodeEntry(node, loc, None)
      node

    private[syntheke] def parameters(compute: EdgeView => Either[String, FP], loc: SourceLoc): Unit =
      context.requireOpen(s"parameters of ${context.id}", loc)
      val draft = generatorDraft(context.frame.draft)
      check(draft.params.isEmpty, loc)(s"parameters of ${context.id} are already given")
      draft.params = Some(compute)

    private[syntheke] def generatorSpec(loc: SourceLoc): GeneratorModuleSpec[FP] =
      val draft   = generatorDraft(context.frame.draft)
      val nodes   = draft.nodes.toVector.map { entry =>
        val direction   = entry.draft match
          case _: InwardNodeDraft[?]  => NodeDirection.Inward
          case _: OutwardNodeDraft[?] => NodeDirection.Outward
        val computation = entry.computation.getOrElse(
          fail(s"node ${entry.draft.id} has no parameter: call fixed or derive", entry.loc)
        )
        new NodeSpec(entry.draft.id.name, direction, entry.draft.protocol, computation, entry.loc)
      }
      val compute =
        draft.params.getOrElse(fail(s"generator module ${context.id} never calls parameters(...)", loc))
      new GeneratorModuleSpec(context.id, draft.definition, nodes, compute, loc, draft.probes.toVector)

  extension (context: BuildContext[GeneratorMode[?]])
    private[syntheke] def owns(node: NodeHandle[?]): Boolean = node match
      case draft: NodeDraft[?] => draft.scope eq context
      case port:  Port[?]      => port.id.module == context.id && context.session.owns(port)

    private[syntheke] def seal[P <: Protocol](node: InwardNodeDraft[P], computation: NodeComputation, loc: SourceLoc)
      : InwardPort[P] =
      sealDraft(node, computation, loc)
      context.session.registerPort(new InwardPort(node.protocol, node.id))

    private[syntheke] def seal[P <: Protocol](node: OutwardNodeDraft[P], computation: NodeComputation, loc: SourceLoc)
      : OutwardPort[P] =
      sealDraft(node, computation, loc)
      context.session.registerPort(new OutwardPort(node.protocol, node.id))

    private def sealDraft(node: NodeDraft[?], computation: NodeComputation, loc: SourceLoc): Unit =
      context.requireOpen(s"parameters of ${node.id}", loc)
      val draft = generatorDraft(context.frame.draft)
      val index = draft.nodes.indexWhere(_.draft eq node)
      check(index >= 0, loc)(s"node ${node.id} is not a node of ${context.id}")
      check(draft.nodes(index).computation.isEmpty, loc)(s"node ${node.id} already has its parameter")
      draft.nodes(index) = draft.nodes(index).copy(computation = Some(computation))
