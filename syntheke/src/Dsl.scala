package me.jiuyang.syntheke

type WrapperScope       = BuildContext[WrapperMode]
type GeneratorScope[FP] = BuildContext[GeneratorMode[FP]]

private def here(
  using file: sourcecode.File,
  line:       sourcecode.Line
): SourceLoc = (file, line)

final class DesignInstance[A] private[syntheke] (val ports: A, probeCatalog: ProbeCatalog):
  export probeCatalog.probes

extension [A](design: ResolvedDesign[A])
  def edge[P <: Protocol](
    select: A => Boundary[P]
  )(
    using sourcecode.File,
    sourcecode.Line
  ): ResolvedEdge[P] =
    design.boundaryEdge(select(design.ports), here)

  /** Place the child in this wrapper and bind each of its domain inputs to a parent domain reference. */
  def instantiate(
    bindings:    DomainBinding*
  )(
    using scope: WrapperScope,
    name:        sourcecode.Name,
    file:        sourcecode.File,
    line:        sourcecode.Line
  ): DesignInstance[A] = scope.instantiate(design, bindings, name.value, here)

/** Describes an independently negotiated module that connects generators and child wrappers. */
def wrapper[A: BoundaryShape](
  moduleName: String
)(body:       WrapperScope ?=> A
)(
  using sourcecode.File,
  sourcecode.Line
): Wrapper[A] = new Wrapper(moduleName, body, here)

/** Declares a generator instance and returns its body's result. `(using name = ...)` names this instance. */
def generator[FP, A](
  definition: GeneratorDefinition[FP]
)(
  using ws:   WrapperScope,
  name:       sourcecode.Name,
  file:       sourcecode.File,
  line:       sourcecode.Line
)(body:       GeneratorScope[FP] ?=> A
): A = ws.generator(name.value, definition, here)(body)

def probe[FP](
  name:     String,
  selector: ProbeSelector[FP]
)(
  using gs: GeneratorScope[FP],
  file:     sourcecode.File,
  line:     sourcecode.Line
): Unit = gs.declareProbe(name, selector, here)

def inward[FP](
  p:        Protocol
)(
  using gs: GeneratorScope[FP],
  name:     sourcecode.Name,
  file:     sourcecode.File,
  line:     sourcecode.Line
): p.InwardDraft = gs.inward(p, name.value, here)

def outward[FP](
  p:        Protocol
)(
  using gs: GeneratorScope[FP],
  name:     sourcecode.Name,
  file:     sourcecode.File,
  line:     sourcecode.Line
): p.OutwardDraft = gs.outward(p, name.value, here)

def parameters[FP](
  compute:  EdgeView => Either[String, FP]
)(
  using gs: GeneratorScope[FP],
  file:     sourcecode.File,
  line:     sourcecode.Line
): Unit = gs.parameters(compute, here)

extension [P <: Protocol](target: InwardPort[P] | InwardBoundary[P])
  infix def <--(
    source:   OutwardPort[P] | OutwardBoundary[P]
  )(
    using ws: WrapperScope,
    file:     sourcecode.File,
    line:     sourcecode.Line
  ): Unit = ws.recordBind(source, target, here)

extension [P <: Protocol](target: InwardPort[P])
  def boundary(
    externalParams: target.protocol.Down
  )(
    using ws:       WrapperScope,
    name:           sourcecode.Name,
    file:           sourcecode.File,
    line:           sourcecode.Line
  ): InwardBoundary[P] =
    ws.boundary(target, NodeComputation.constant(externalParams), name.value, here)

extension [P <: Protocol](source: OutwardPort[P])
  def boundary(
    externalParams: source.protocol.Up
  )(
    using ws:       WrapperScope,
    name:           sourcecode.Name,
    file:           sourcecode.File,
    line:           sourcecode.Line
  ): OutwardBoundary[P] =
    ws.boundary(source, NodeComputation.constant(externalParams), name.value, here)

extension [P <: Protocol](node: InwardNodeDraft[P])
  inline def derive[S](
    sources:    S
  )(compute:    ParameterInputs.Values[S] => Either[String, node.protocol.Up]
  )(
    using file: sourcecode.File,
    line:       sourcecode.Line
  ): InwardPort[P] =
    ParameterInputs.validate[S](false)
    val loc = (file, line)
    node.scope.seal(node, ParameterInputs.derived(node, sources, compute, loc), loc)

  def fixed(
    value:      node.protocol.Up
  )(
    using file: sourcecode.File,
    line:       sourcecode.Line
  ): InwardPort[P] =
    node.scope.seal(node, NodeComputation.constant(value), here)

extension [P <: Protocol](node: OutwardNodeDraft[P])
  inline def derive[S](
    sources:    S
  )(compute:    ParameterInputs.Values[S] => Either[String, node.protocol.Down]
  )(
    using file: sourcecode.File,
    line:       sourcecode.Line
  ): OutwardPort[P] =
    ParameterInputs.validate[S](true)
    val loc = (file, line)
    node.scope.seal(node, ParameterInputs.derived(node, sources, compute, loc), loc)

  def fixed(
    value:      node.protocol.Down
  )(
    using file: sourcecode.File,
    line:       sourcecode.Line
  ): OutwardPort[P] =
    node.scope.seal(node, NodeComputation.constant(value), here)

extension [A: BoundaryShape](ports: A)
  /** Forward the interface of a child instance. A group keeps its port names and a single boundary takes the caller's
    * name.
    */
  def boundary(
    using ws: WrapperScope,
    name:     sourcecode.Name,
    file:     sourcecode.File,
    line:     sourcecode.Line
  ): A = ws.forwardBoundaries(ports, name.value, here)

extension [R <: ResolvedProbe](probe: R)
  def boundary(
    using ws: WrapperScope,
    file:     sourcecode.File,
    line:     sourcecode.Line
  ): R =
    ws.forwardProbe(probe, here)
