package me.jiuyang.syntheke

import scala.collection.immutable.VectorMap

/** A frozen design's boundaries and public probes at an instance path; the design itself stays definition-local. */
private[syntheke] final class DesignPlacement(definition: ResolvedDesign[?], val root: ModuleId):
  private def node(id: ModuleNodeId): ModuleNodeId = id.copy(module = ModuleId(root.path ++ id.module.path))

  private def place[P <: Protocol](boundary: Boundary[P]): Boundary[P] =
    val id = node(boundary.terminal.id)
    boundary match
      case _: InwardBoundary[P]  => new InwardBoundary(new OutwardPort(boundary.protocol, id))
      case _: OutwardBoundary[P] => new OutwardBoundary(new InwardPort(boundary.protocol, id))

  /** Each boundary of the frozen design, with the boundary standing for it at the instance. */
  val boundaries: VectorMap[Boundary[?], Boundary[?]] =
    VectorMap.from(definition.spec.boundaries.map(b => b -> place(b)))

  /** The frozen design's public probes, read at the instance. */
  val probeCatalog: ProbeCatalog = new ProbeCatalog(definition.probeCatalog.nodes.map { probe =>
    probe.at(node(probe.id), probe.port.copy(id = node(probe.port.id)))
  })
