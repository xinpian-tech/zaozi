// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.stdlib.dwbb

import me.jiuyang.stdlib.*
import me.jiuyang.stdlib.queue.*
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.magic.macros.generator
import me.jiuyang.zaozi.reftpe.Interface
import me.jiuyang.zaozi.valuetpe.*
import utest.*

case class MixedQueueParameter(width: Int, entries: Int) extends Parameter
given upickle.default.ReadWriter[MixedQueueParameter] = upickle.default.macroRW

class MixedQueueLayers(parameter: MixedQueueParameter) extends LayerInterface(parameter):
  def layers = Seq.empty

class MixedQueueIO(parameter: MixedQueueParameter) extends HWBundle(parameter):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val enq0  = Flipped(Decoupled(Bits(parameter.width)))
  val deq0  = Aligned(Decoupled(Bits(parameter.width)))
  val enq1  = Flipped(Decoupled(Bits(parameter.width)))
  val deq1  = Aligned(Decoupled(Bits(parameter.width)))

class MixedQueueProbe(parameter: MixedQueueParameter) extends DVBundle[MixedQueueParameter, MixedQueueLayers](parameter)

object DwbbFifoSpec extends TestSuite:
  private def withDirectory[A](body: os.Path => A): A =
    val directory = os.temp.dir(deleteOnExit = false)
    try body(directory)
    finally os.remove.all(directory)

  val tests = Tests:
    test("DwbbFifo instances differing only in pipe/flow share one extmodule without conflict"):
      @generator
      object MixedQueues extends Generator[MixedQueueParameter, MixedQueueLayers, MixedQueueIO, MixedQueueProbe]:
        def architecture(parameter: MixedQueueParameter) =
          val io = summon[Interface[MixedQueueIO]]
          val q0 = Queue(QueueParameter(io.enq0.bits.getType, parameter.entries, pipe = false, flow = false))
          val q1 = Queue(QueueParameter(io.enq1.bits.getType, parameter.entries, pipe = true, flow = true))
          q0.clock      := io.clock
          q0.reset      := io.reset
          q0.enq.bits   := io.enq0.bits
          q0.enq.valid  := io.enq0.valid
          io.enq0.ready := q0.enq.ready
          io.deq0.bits  := q0.deq.bits
          io.deq0.valid := q0.deq.valid
          q0.deq.ready  := io.deq0.ready
          q1.clock      := io.clock
          q1.reset      := io.reset
          q1.enq.bits   := io.enq1.bits
          q1.enq.valid  := io.enq1.valid
          io.enq1.ready := q1.enq.ready
          io.deq1.bits  := q1.deq.bits
          io.deq1.valid := q1.deq.valid
          q1.deq.ready  := io.deq1.ready

      val p         = MixedQueueParameter(8, 4)
      val fifoParam = DwbbFifoParameter(width = 8, entries = 4)
      assert(
        DwbbFifo.moduleParameter(fifoParam.copy(pipe = false, flow = false)) ==
          DwbbFifo.moduleParameter(fifoParam.copy(pipe = true, flow = true)),
        DwbbFifo.moduleName(fifoParam.copy(pipe = false, flow = false)) ==
          DwbbFifo.moduleName(fifoParam.copy(pipe = true, flow = true))
      )

      withDirectory { directory =>
        val result = Elaborate(MixedQueues, p, directory)
        assert(result.modules.keySet == Set(MixedQueues.moduleName(p), DwbbFifo.moduleName(fifoParam)))
      }
