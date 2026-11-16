// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 xinpian-tech
package me.jiuyang.stdlib.tb

import java.lang.foreign.Arena

import me.jiuyang.stdlib.{ClockGen, ClockParameter}
import me.jiuyang.stdlib.queue.default.{
  SyncQueue,
  SyncQueueIO,
  SyncQueueLayers,
  SyncQueueParameter,
  SyncQueueProbe,
  given
}
import me.jiuyang.tblib.*
import me.jiuyang.tblib.default.given
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.ProbeInterface
import org.llvm.mlir.scalalib.capi.ir.{Block, Context}

@generator
object SyncQueueTestBench extends TestbenchGenerator[SyncQueueParameter, SyncQueueLayers, SyncQueueIO, SyncQueueProbe]:
  val dut   = SyncQueue
  val clock = ClockGen(ClockParameter(periodNs = 10))

  override def observe(
    parameter: SyncQueueParameter
  )(
    using Arena,
    Context,
    Block,
    ProbeInterface[SyncQueueProbe],
    SyncQueueLayers,
    ClockScope,
    InstanceContext
  ): Unit =
    layer("Verification"):
      val empty       = Wire(Bool())
      val almostEmpty = Wire(Bool())
      val halfFull    = Wire(Bool())
      val almostFull  = Wire(Bool())
      val full        = Wire(Bool())
      val error       = Wire(Bool())
      val dataOut     = Wire(UInt(parameter.width))
      empty <== probe.empty
      almostEmpty <== probe.almostEmpty
      halfFull <== probe.halfFull
      almostFull <== probe.almostFull
      full <== probe.full
      error <== probe.error
      dataOut <== probe.dataOut
      println(
        "SyncQueue: empty=%d almostEmpty=%d halfFull=%d almostFull=%d full=%d error=%d dataOut=0x%x",
        empty,
        almostEmpty,
        halfFull,
        almostFull,
        full,
        error,
        dataOut
      )
