package me.jiuyang.syntheke

private[syntheke] sealed abstract class NodeHandle[P <: Protocol](
  val protocol: P,
  val id:       ModuleNodeId)

private[syntheke] sealed abstract class NodeDraft[P <: Protocol](
  protocol0:                   P,
  id0:                         ModuleNodeId,
  private[syntheke] val scope: BuildContext[? <: GeneratorMode[?]])
    extends NodeHandle[P](protocol0, id0)

final class InwardNodeDraft[P <: Protocol] private[syntheke] (
  protocol0: P,
  scope0:    BuildContext[? <: GeneratorMode[?]],
  id0:       ModuleNodeId)
    extends NodeDraft[P](protocol0, id0, scope0),
      ParameterValue:
  type Value = protocol.Down

final class OutwardNodeDraft[P <: Protocol] private[syntheke] (
  protocol0: P,
  scope0:    BuildContext[? <: GeneratorMode[?]],
  id0:       ModuleNodeId)
    extends NodeDraft[P](protocol0, id0, scope0),
      ParameterValue:
  type Value = protocol.Up

sealed abstract class Port[P <: Protocol] private[syntheke] (
  protocol0: P,
  id0:       ModuleNodeId)
    extends NodeHandle[P](protocol0, id0)

final class InwardPort[P <: Protocol] private[syntheke] (
  protocol0: P,
  id0:       ModuleNodeId)
    extends Port[P](protocol0, id0),
      ParameterValue:
  type Value = protocol.Down

final class OutwardPort[P <: Protocol] private[syntheke] (
  protocol0: P,
  id0:       ModuleNodeId)
    extends Port[P](protocol0, id0),
      ParameterValue:
  type Value = protocol.Up
