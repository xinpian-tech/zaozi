package me.jiuyang.syntheke.zaozi

import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.circt.CirctGenerator
import me.jiuyang.zaozi.{DVInterface, Generator, HWInterface, InstanceContext, LayerInterface, Parameter}
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.syntheke.PublicProbes
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Operation}

import java.lang.foreign.Arena

/** Adapts a Zaozi generator for Syntheke. Its probe declaration supplies the public probe ports and its interface
  * supplies the observed ports.
  */
private[zaozi] final class ZaoziGenerator[
  PARAM <: Parameter,
  L <: LayerInterface[PARAM],
  I <: HWInterface[PARAM],
  P <: DVInterface[PARAM, L]
](generator: Generator[PARAM, L, I, P])
    extends CirctGenerator[PARAM](generator.getClass.getName)(
      using generator.parameterWriter
    ):

  override private[syntheke] def owner: AnyRef = generator

  override def probeDeclaration(fullParam: PARAM): ProbeDeclaration =
    val declaration = generator.probe(fullParam)
    new ZaoziProbeDeclaration(generator, declaration, PublicProbes.ports(declaration, name))

  override def observedPorts(fullParam: PARAM): Vector[ResolvedPublicPort] = generator.interface(fullParam) match
    case observed: ProbeIO[?] => observed.observedPorts
    case _ => Vector.empty

  def instantiate(
    fullParam:    PARAM,
    instanceName: String,
    loc:          SourceLoc,
    definitions:  ModuleDefinitions
  )(
    using Arena,
    Context,
    Block
  ): Operation =
    given sourcecode.File         = loc._1
    given sourcecode.Line         = loc._2
    given sourcecode.Name.Machine = sourcecode.Name.Machine(instanceName)
    given InstanceContext         = new InstanceContext
    Elaborate.withDefinitions(definitions)(generator.instantiate(fullParam).operation)
