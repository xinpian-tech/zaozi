package me.jiuyang.syntheke

/** Identifies a kind of probe and the handle returned by `probes(contract)`. */
class ProbeContract[R <: ResolvedProbe] private[syntheke] ():
  private[syntheke] final def selected(portName: String)(build: (ModuleNodeId, ResolvedPublicPort) => R)
    : ProbeResolution =
    ProbeResolution(portName, build)

object ProbeContract:
  def apply(): ProbeContract[ResolvedProbe] = new ProbeContract()

  extension (contract: ProbeContract[ResolvedProbe])
    /** Select a public port by name once the generator's full parameter is known. */
    def from[FP](select: (FP, ProbeDeclaration) => Either[String, Option[String]]): ProbeSelector[FP] =
      def namedPort(name: String): ProbeResolution =
        contract.selected(name)((id, port) => new ResolvedProbe(id, contract, port))
      new ProbeSelector((fp, declaration) => select(fp, declaration).map(_.map(namedPort)))

private[syntheke] final case class ProbeResolution(
  portName: String,
  build:    (ModuleNodeId, ResolvedPublicPort) => ResolvedProbe)

final class ProbeSelector[-FP] private[syntheke] (
  private[syntheke] val resolve: (FP, ProbeDeclaration) => Either[String, Option[ProbeResolution]])

class ResolvedProbe private[syntheke] (
  val id:       ModuleNodeId,
  val contract: ProbeContract[?],
  val port: ResolvedPublicPort):
  private[syntheke] def at(id: ModuleNodeId, port: ResolvedPublicPort): ResolvedProbe =
    new ResolvedProbe(id, contract, port)

final case class ProbePort(name: String, tpe: ProtocolInterface.Probe)

/** The public probe ports for one generator configuration. */
open class ProbeDeclaration(val ports: Vector[ProbePort])

/** A public probe port of a generator module, where its probes are read from. */
final case class ResolvedPublicPort private[syntheke] (id: ModuleNodeId, reference: ProtocolInterface.Probe):
  /** The input port of an observer this probe arrives at. */
  def portName: String = portNameFrom(ModuleId.root)

  private[syntheke] def portNameFrom(wrapper: ModuleId): String =
    def escape(segment: String): String = segment.replace("$", "$$").replace("_", "$u").replace("-", "$m")
    val instances = id.module.path.drop(wrapper.path.length).map(name => s"inst_${escape(name)}")
    (instances :+ s"probe_${escape(id.name)}_out").mkString("_")

object ResolvedPublicPort:
  given upickle.default.Writer[ResolvedPublicPort] = upickle.default.writer[ujson.Value].comap { port =>
    ujson.Obj(
      "source"    -> upickle.default.writeJs(port.id),
      "portName"  -> port.portName,
      "reference" -> upickle.default.writeJs(port.reference)
    )
  }

/** The probes a design publishes, and the public ports they are read from. */
private[syntheke] final class ProbeCatalog(private[syntheke] val nodes: Vector[ResolvedProbe]):
  private[syntheke] def ports: Vector[ResolvedPublicPort] = nodes.map(_.port).distinct

  private[syntheke] def combined(that: ProbeCatalog): ProbeCatalog = new ProbeCatalog((nodes ++ that.nodes).distinct)

  /** The contract that selected a port also constructed its handle of type `R`. */
  private[syntheke] def probes[R <: ResolvedProbe](contract: ProbeContract[R]): Vector[R] =
    nodes.collect { case probe if probe.contract eq contract => probe.asInstanceOf[R] }
