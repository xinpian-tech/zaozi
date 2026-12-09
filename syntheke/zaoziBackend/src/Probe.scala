package me.jiuyang.syntheke.zaozi

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.{DVInterface, HWRecord, Parameter}
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.{Interface, Node}
import me.jiuyang.zaozi.syntheke.PublicProbes
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.Context

import java.lang.foreign.Arena
import upickle.default.Writer

private[zaozi] final class ZaoziProbeDeclaration(
  val generator:   AnyRef,
  val declaration: DVInterface[?, ?],
  ports:           Vector[ProbePort])
    extends ProbeDeclaration(ports)

/** A selected public probe and the hardware type its observer reads. */
final class Probe[T <: Data & CanProbe] private[zaozi] (
  id:                    ModuleNodeId,
  override val contract: ZaoziProbeContract[T],
  publicPort:            ResolvedPublicPort,
  val dataType:          T)
    extends ResolvedProbe(id, contract, publicPort):
  /** Read this probe's input on the observer interface. */
  def read(
    io: Interface[? <: ProbeIO[?]]
  )(
    using Arena,
    Context
  ): Node[T] =
    require(io.getType.observedPorts.contains(port), s"${port.id}: source is not observed by this interface")
    PublicProbes.node(dataType, io.field[Data](port.portName).refer)

  override private[syntheke] def at(id: ModuleNodeId, port: ResolvedPublicPort): Probe[T] =
    new Probe(id, contract, port, dataType)

object Probe:
  /** Encodes the physical input. The observer parameter records any role that changes the circuit. */
  given [T <: Data & CanProbe]: Writer[Probe[T]] =
    upickle.default.writer[ResolvedPublicPort].comap(_.port)

/** The interface of an observer: its parameter's ports, and an input port for each probe it reads. */
abstract class ProbeIO[FP <: Parameter](parameter: FP, observations: Probe[?]*) extends HWRecord(parameter):
  private[zaozi] val observedPorts: Vector[ResolvedPublicPort] =
    observations.iterator
      .distinctBy(_.port)
      .map { handle =>
        Flipped(handle.port.portName, handle.dataType)
        handle.port
      }
      .toVector
