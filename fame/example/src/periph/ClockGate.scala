// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 Zaozi Contributors
// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.example.periph

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

/** FPGA/FAME-1 compatible always-on clock gate stand-in for `DitDah32` standalone bring-up.
  *
  * In a standalone FAME-1 target island, target-wide clock gating is performed cleanly by `Fame1TransformPass`'s root
  * `BUFGCE` (`@XilinxFpga`) / `AbstractClockGate` (`@Simulation`), avoiding LUT-derived clocks inside the core.
  */
final case class ClockGateParameter(positive: Boolean, clockDuringReset: Boolean) extends Parameter derives ReadWriter

class ClockGateLayers(parameter: ClockGateParameter) extends LayerInterface(parameter):
  def layers = Seq(Layer("Verification"))

class ClockGateIO(parameter: ClockGateParameter) extends HWBundle(parameter):
  val clock      = Flipped(Clock())
  val resetN     = Flipped(Reset())
  val enable     = Flipped(Bool())
  val testEnable = Flipped(Bool())
  val output     = Aligned(Clock())

class ClockGateProbe(parameter: ClockGateParameter) extends DVBundle[ClockGateParameter, ClockGateLayers](parameter)

@generator
object ClockGate extends Generator[ClockGateParameter, ClockGateLayers, ClockGateIO, ClockGateProbe]:
  override def moduleName(parameter: ClockGateParameter): String =
    s"ClockGate_positive${parameter.positive}_clockDuringReset${parameter.clockDuringReset}"

  def architecture(parameter: ClockGateParameter) =
    val io = summon[Interface[ClockGateIO]]
    io.output := io.clock
end ClockGate
