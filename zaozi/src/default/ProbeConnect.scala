// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025 Jiuyang Liu <liu@jiuyang.me>
package me.jiuyang.zaozi.default

import scala.annotation.targetName

import me.jiuyang.zaozi.reftpe.Referable
import me.jiuyang.zaozi.valuetpe.{Bool, CanProbe, Clock, Data, RProbe, RWProbe}
import me.jiuyang.zaozi.{nameHierarchy, LayerTree, ProbeConnect, RWProbeApi}

import org.llvm.circt.scalalib.dialect.firrtl.operation.{
  ConnectApi,
  RefCastApi,
  RefDefineApi,
  RefForceApi,
  RefForceInitialApi,
  RefReleaseApi,
  RefReleaseInitialApi,
  RefResolveApi,
  RefSendApi,
  given
}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, given}

import java.lang.foreign.Arena

given [D <: Data & CanProbe, P <: RWProbe[D] | RProbe[D], DATA <: Referable[D], PROBE <: Referable[P]]
  : ProbeConnect[D, P, DATA, PROBE] with
  extension (ref: PROBE)
    @targetName("send")
    def <==(
      that: DATA
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      val refSendOp   = summon[RefSendApi]
        .op(
          that.refer,
          locate
        )
      val refCastOp   = summon[RefCastApi]
        .op(refSendOp.result, ref.refer.getType, locate)
      val refDefineOp = summon[RefDefineApi]
        .op(
          ref.refer,
          refCastOp.result,
          locate
        )
      refSendOp.operation.appendToBlock()
      refCastOp.operation.appendToBlock()
      refDefineOp.operation.appendToBlock()

    @targetName("define")
    def <==(
      that: PROBE
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      val src         =
        if that.refer.getType.equal(ref.refer.getType) then that.refer
        else
          val refCastOp = summon[RefCastApi].op(that.refer, ref.refer.getType, locate)
          refCastOp.operation.appendToBlock()
          refCastOp.result
      val refDefineOp = summon[RefDefineApi]
        .op(
          ref.refer,
          src,
          locate
        )
      refDefineOp.operation.appendToBlock()

  extension (ref: DATA)
    @targetName("resolve")
    def <==(
      that: PROBE
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      val refResolveOp = summon[RefResolveApi]
        .op(
          that.refer,
          locate
        )
      refResolveOp.operation.appendToBlock()
      summon[ConnectApi]
        .op(
          refResolveOp.result,
          ref.refer,
          locate
        )
        .operation
        .appendToBlock()

given [D <: Data & CanProbe, PROBE <: Referable[RWProbe[D]]]: RWProbeApi[D, PROBE] with
  extension (ref: PROBE)
    def force(
      clock:  Referable[Clock],
      enable: Referable[Bool],
      value:  Referable[D]
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      summon[RefForceApi]
        .op(clock.refer, enable.refer, ref.refer, value.refer, locate)
        .operation
        .appendToBlock()

    def release(
      clock:  Referable[Clock],
      enable: Referable[Bool]
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      summon[RefReleaseApi]
        .op(clock.refer, enable.refer, ref.refer, locate)
        .operation
        .appendToBlock()

    def forceInitial(
      enable: Referable[Bool],
      value:  Referable[D]
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      summon[RefForceInitialApi]
        .op(enable.refer, ref.refer, value.refer, locate)
        .operation
        .appendToBlock()

    def releaseInitial(
      enable: Referable[Bool]
    )(
      using Arena,
      Context,
      Block,
      LayerTree,
      sourcecode.File,
      sourcecode.Line
    ): Unit =
      summon[RefReleaseInitialApi]
        .op(enable.refer, ref.refer, locate)
        .operation
        .appendToBlock()
