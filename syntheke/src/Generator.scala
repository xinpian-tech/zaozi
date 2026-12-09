package me.jiuyang.syntheke

import upickle.default.Writer

abstract class GeneratorDefinition[FP] private[syntheke] (
  val name: String
)(
  using protected[syntheke] val fullParamWriter: Writer[FP]):
  private[syntheke] def owner: AnyRef = this

  /** The public probe ports this generator declares for the full parameter. */
  def probeDeclaration(fullParam: FP): ProbeDeclaration = ProbeDeclaration(Vector.empty)

  /** The physical probe ports this generator observes, in declaration order. */
  def observedPorts(fullParam: FP): Vector[ResolvedPublicPort] = Vector.empty
