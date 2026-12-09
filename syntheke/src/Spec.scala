package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap

enum NodeDirection derives CanEqual:
  case Inward, Outward

/** How a node's parameter is computed: a constant, or a function of the parameters of opposite nodes of its module. */
private[syntheke] final case class NodeComputation(
  reads:   Vector[ModuleNodeId],
  compute: VectorMap[ModuleNodeId, Any] => Either[String, Any])

private[syntheke] object NodeComputation:
  def constant(value: Any): NodeComputation = NodeComputation(Vector.empty, _ => Right(value))

final class NodeSpec private[syntheke] (
  val name:                          String,
  val direction:                     NodeDirection,
  val protocol:                      Protocol,
  private[syntheke] val computation: NodeComputation,
  val loc:                           SourceLoc)

private[syntheke] final class ProbeSpec[FP](val id: ModuleNodeId, val selector: ProbeSelector[FP], val loc: SourceLoc)

private[syntheke] sealed trait ModuleSpec:
  def id:  ModuleId
  def loc: SourceLoc

private[syntheke] sealed trait NodeModuleSpec extends ModuleSpec:
  def nodes: Vector[NodeSpec]

/** Constant nodes for the root's exterior or for the public ports of a frozen child instance. */
private[syntheke] final case class BoundaryModuleSpec(target: ModuleId, nodes: Vector[NodeSpec], loc: SourceLoc)
    extends NodeModuleSpec:
  val id: ModuleId = if target == ModuleId.root then BoundaryModuleSpec.exteriorId else target

private[syntheke] object BoundaryModuleSpec:
  val exteriorId: ModuleId = ModuleId.root / "$boundary"

final case class WrapperModuleSpec private[syntheke] (moduleName: String, loc: SourceLoc) extends ModuleSpec:
  def id: ModuleId = ModuleId.root

final class GeneratorModuleSpec[FP] private[syntheke] (
  val id:                           ModuleId,
  val definition:                   GeneratorDefinition[FP],
  val nodes:                        Vector[NodeSpec],
  private[syntheke] val parameters: EdgeView => Either[String, FP],
  val loc:                          SourceLoc,
  private[syntheke] val probes:     Vector[ProbeSpec[FP]])
    extends NodeModuleSpec

final case class BindDecl private[syntheke] (source: ModuleNodeId, target: ModuleNodeId, loc: SourceLoc):
  def id: BindId = BindId(source, target)

final class DesignSpec private[syntheke] (
  private[syntheke] val modules: VectorMap[ModuleId, ModuleSpec],
  val binds:                     Vector[BindDecl],
  val domains:                   Vector[DomainRef[?]],
  val root:                      WrapperModuleSpec,
  private[syntheke] val boundaries: Vector[Boundary[?]]):

  /** Direct instance names, with local generators first and child wrappers second, each in declaration order. */
  def childNames: Vector[String] =
    modules.valuesIterator.collect {
      case g: GeneratorModuleSpec[?]                    => g.id.path.last
      case b: BoundaryModuleSpec if b.target != root.id => b.target.path.last
    }.toVector

  private[syntheke] def generatorModules: Vector[GeneratorModuleSpec[?]] =
    modules.valuesIterator.collect { case g: GeneratorModuleSpec[?] => g }.toVector

  private[syntheke] def nodeModules: Vector[NodeModuleSpec] =
    modules.valuesIterator.collect { case n: NodeModuleSpec => n }.toVector

  private[syntheke] def nodeSpec(id: ModuleNodeId): Option[NodeSpec] =
    modules.get(id.module).collect { case m: NodeModuleSpec => m.nodes }.flatMap(_.find(_.name == id.name))

object DesignSpec:
  given upickle.default.Writer[DesignSpec] = upickle.default.writer[ujson.Value].comap(Export.encodeTopology)
