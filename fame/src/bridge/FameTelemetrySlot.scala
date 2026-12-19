// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.bridge

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

/** Hardware parameter for a Syntheke-placed [[FameTelemetrySlot]] placeholder generator (1 per target clock domain). */
final case class FameTelemetrySlotParam(
  slotName:    String,
  clockDomain: String,
  flitWidth:   Int = 64)
    extends Parameter derives ReadWriter

class FameTelemetrySlotLayers(p: FameTelemetrySlotParam) extends LayerInterface(p):
  def layers = Seq.empty

/** Reusable Zaozi hardware bundle for a dedicated `Token + ReadyValid + Flit<W>` Telemetry Slot port. */
class FameTelemetryBundle(flitWidth: Int) extends Bundle:
  val valid = Aligned(Bool())
  val ready = Flipped(Bool())
  val flit  = Aligned(UInt(flitWidth))
  val token = Flipped(Bool())

class FameTelemetrySlotIO(p: FameTelemetrySlotParam) extends HWBundle(p):
  val clock     = Flipped(Clock())
  val reset     = Flipped(Bool())
  val telemetry = Aligned(new FameTelemetryBundle(p.flitWidth))

class FameTelemetrySlotProbe(p: FameTelemetrySlotParam)
    extends DVBundle[FameTelemetrySlotParam, FameTelemetrySlotLayers](p)

/** Syntheke placeholder generator for a per-clock-domain external Telemetry Encoder Slot.
  *
  * At Syntheke elaboration time it emits a minimal valid stub (`valid := false`, `flit := 0`) with a fixed
  * `Token + ReadyValid + Flit<W>` boundary. Downstream `SignalExtractPass` and `TelemetryEncoderPass` route DUT probes
  * through the enclosing wrapper into this module and populate its internal hardware compressor without ever changing
  * its outward Syntheke Bridge interface.
  */
@generator
object FameTelemetrySlot
    extends Generator[FameTelemetrySlotParam, FameTelemetrySlotLayers, FameTelemetrySlotIO, FameTelemetrySlotProbe]:
  def architecture(p: FameTelemetrySlotParam) =
    val io = summon[Interface[FameTelemetrySlotIO]]
    io.telemetry.valid := false.B
    io.telemetry.flit  := 0.U(p.flitWidth)
end FameTelemetrySlot

/** Syntheke-elaboratable IO for [[FameTelemetrySlotSyntheke]] matching [[FameClockProtocol]], [[FameResetProtocol]],
  * and [[FameTelemetryProtocol]] port-for-port in `syntheke.circt.Elaborator`.
  */
class FameTelemetrySlotSynthekeIO(p: FameTelemetrySlotParam) extends HWBundle(p):
  val clock     = Flipped(new FameClockBundle)
  val reset     = Flipped(new FameResetBundle)
  val telemetry = Aligned(new FameTelemetryBundle(p.flitWidth))

@generator
object FameTelemetrySlotSyntheke
    extends Generator[
      FameTelemetrySlotParam,
      FameTelemetrySlotLayers,
      FameTelemetrySlotSynthekeIO,
      FameTelemetrySlotProbe
    ]:
  def architecture(p: FameTelemetrySlotParam) =
    val io   = summon[Interface[FameTelemetrySlotSynthekeIO]]
    val slot = FameTelemetrySlot.instantiate(p)
    slot.io.clock           := io.clock.clock
    slot.io.reset           := io.reset.reset.asBool
    io.telemetry.valid      := slot.io.telemetry.valid
    slot.io.telemetry.ready := io.telemetry.ready
    io.telemetry.flit       := slot.io.telemetry.flit
    slot.io.telemetry.token := io.telemetry.token
end FameTelemetrySlotSyntheke
