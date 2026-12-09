package me.jiuyang.syntheke.circt

import me.jiuyang.syntheke.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  given_FirrtlBundleFieldApi,
  given_TypeApi,
  FirrtlBundleFieldApi,
  TypeApi as FirrtlTypeApi
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{AttachApi, ConnectApi, SubfieldApi, SubindexApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Location, Operation, Type as MlirType, Value, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}

import java.lang.foreign.Arena

private[circt] object Translate:

  def tpe(
    t: ProtocolInterface
  )(
    using Arena,
    Context
  ): MlirType = t match
    case ProtocolInterface.Bundle(fields) =>
      fields.map { f =>
        summon[FirrtlBundleFieldApi].createFirrtlBundleField(f.name, f.flipped, tpe(f.tpe))
      }.getBundle
    case ProtocolInterface.Vec(n, e)      => tpe(e).getVector(n)
    case ProtocolInterface.Bits(w)        => w.getUInt
    case ProtocolInterface.UInt(w)        => w.getUInt
    case ProtocolInterface.SInt(w)        => w.getSInt
    case ProtocolInterface.Analog(w)      => w.getAnalog
    case ProtocolInterface.Bool           => 1.getUInt
    case ProtocolInterface.Clock          => summon[FirrtlTypeApi].getClock
    case ProtocolInterface.Reset          => 1.getUInt
    case ref: ProtocolInterface.Probe => tpe(ref.inner).getRef(false, ref.layer)

  private def containsAnalog(
    t: MlirType
  )(
    using Arena
  ): Boolean =
    if t.isBundle then
      (0 until t.getBundleNumFields.toInt).exists(i => containsAnalog(t.getBundleFieldByIndex(i).getType))
    else if t.isVector then containsAnalog(t.getVectorElementType)
    else t.isAnalog

  /** Attach analog leaves and keep digital subtrees as FIRRTL connects. */
  def connectPorts(
    source: Value,
    sink:   Value,
    loc:    Location
  )(
    using Arena,
    Context,
    Block
  ): Unit =
    def select(op: Operation): Value =
      op.appendToBlock()
      op.getResult(0)

    val t = source.getType
    if !containsAnalog(t) then summon[ConnectApi].op(source, sink, loc).operation.appendToBlock()
    else if t.isAnalog then summon[AttachApi].op(Seq(source, sink), loc).operation.appendToBlock()
    else if t.isBundle then
      for i <- 0 until t.getBundleNumFields.toInt do
        val from = select(summon[SubfieldApi].op(source, i, loc).operation)
        val to   = select(summon[SubfieldApi].op(sink, i, loc).operation)
        if t.getBundleFieldByIndex(i).getIsFlip then connectPorts(to, from, loc)
        else connectPorts(from, to, loc)
    else
      for i <- 0 until t.getVectorElementNum.toInt do
        val from = select(summon[SubindexApi].op(source, i, loc).operation)
        val to   = select(summon[SubindexApi].op(sink, i, loc).operation)
        connectPorts(from, to, loc)
