package me.jiuyang.syntheke

/** A boundary of a design: a port of its root, which `terminal`, a node of the root's boundary module, binds to. */
sealed abstract class Boundary[P <: Protocol] private[syntheke] (private[syntheke] val terminal: Port[P]):
  export terminal.protocol

  /** The boundary's name on the design root. */
  def id: ModuleNodeId = ModuleNodeId(ModuleId(terminal.id.module.path.init), terminal.id.name)

final class InwardBoundary[P <: Protocol] private[syntheke] (terminal: OutwardPort[P]) extends Boundary[P](terminal)

final class OutwardBoundary[P <: Protocol] private[syntheke] (terminal: InwardPort[P]) extends Boundary[P](terminal)
