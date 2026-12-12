// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.example

import com.vowstar.ditdah32.{DitDah32Module, DitDah32Parameter}
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.example.periph.*
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, NamedAttributeApi, Operation, OperationApi, given}
import upickle.default.ReadWriter

import java.lang.foreign.Arena

final case class DitDah32FameParam(
  resetVector: Int = 0x00000000,
  uartDivisor: Int = 16,
  flitWidth:   Int = 64)
    extends Parameter derives ReadWriter

class DitDah32FameLayers(p: DitDah32FameParam) extends LayerInterface(p):
  def layers = Seq(Layer("Verification"), Layer("DV"))

class DitDah32FameDutIO(p: DitDah32FameParam) extends HWBundle(p):
  val clock   = Flipped(Clock())
  val reset   = Flipped(Reset())
  val dram_tx = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val dram_rx = Flipped(new FameFlitStreamBundle(p.flitWidth))
  val uart_tx = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val uart_rx = Flipped(new FameFlitStreamBundle(p.flitWidth))

class DitDah32FameDutProbe(p: DitDah32FameParam) extends DVBundle[DitDah32FameParam, DitDah32FameLayers](p)

private object ExampleFirrtlOps:
  def emitPrintf[CLK <: Referable[Clock], COND <: Referable[Bool]](
    clock:  CLK,
    cond:   COND,
    format: String,
    args:   Seq[Referable[?]] = Seq.empty,
    name:   String = ""
  )(
    using Arena,
    Context,
    Block
  ): Operation =
    val na = summon[NamedAttributeApi]
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.printf",
      location = FirrtlIrUtils.unknownLoc,
      namedAttributes = Seq(
        na.namedAttributeGet("formatString".identifierGet, format.stringAttrGet),
        na.namedAttributeGet("name".identifierGet, name.stringAttrGet)
      ),
      operands = Seq(clock.refer, cond.refer) ++ args.map(_.refer)
    )
    op.appendToBlock()
    op

/** Standalone Single-Core `DitDah32` RISC-V SoC migrated from `zaozi/syntheke` demo into a FireSim/FAME-1 Target:
  *
  * Address Map:
  *   - `0x0000_0000 .. 0x0FFF_FFFF`: Host FireSim DRAM via Syntheke [[FameAxi4LiteMemBridge]] (`Axi4LiteMem`)
  *   - `0x1000_0000 .. 0x1000_0FFF`: Migrated [[UartGen]] 8N1 UART -> Syntheke [[FameUartBridge]] (`UartSerial`)
  *   - `0x2000_0000 .. 0x2000_03FF`: On-chip [[ScratchpadSram]] (`256x32` `firrtl.mem`, Freeze-Mode `FameMemDrain`)
  */
@generator
object DitDah32FameDut
    extends Generator[DitDah32FameParam, DitDah32FameLayers, DitDah32FameDutIO, DitDah32FameDutProbe]:
  def architecture(p: DitDah32FameParam) =
    val io           = summon[Interface[DitDah32FameDutIO]]
    given ClockEvent = posedge(io.clock)
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)

    // 1. Standalone DitDah32 RISC-V Core (migrated from syntheke/demo; boots immediately from resetVector)
    val coreP = DitDah32Parameter(resetVector = p.resetVector, enableTrace = true, enableDebug = false)
    val core  = DitDah32Module.instantiate(coreP)
    core.io.clock           := io.clock
    core.io.reset           := io.reset
    core.io.retention.sleep := false.B
    core.io.retention.reset := io.reset
    core.io.irq.external    := false.B
    core.io.irq.timer       := false.B
    core.io.irq.software    := false.B

    // 2. Syntheke Functional DRAM Bridge (0x0000_0000 .. 0x0FFF_FFFF)
    val dramBrP = FameAxi4LiteMemBridgeParam(p.flitWidth)
    val dramBr  = FameAxi4LiteMemBridge.instantiate(dramBrP)
    dramBr.io.clock    := io.clock
    dramBr.io.reset    := io.reset
    io.dram_tx.valid   := dramBr.io.tx.valid
    io.dram_tx.flit    := dramBr.io.tx.flit
    dramBr.io.rx.valid := io.dram_rx.valid
    dramBr.io.rx.flit  := io.dram_rx.flit

    // 3. Migrated UartGen (0x1000_0000 .. 0x1000_0FFF) + Syntheke Functional UART Bridge
    val uartP = UartP(divisor = p.uartDivisor, base = 0x10000000L, addrBits = 32, dataBits = 32, idBits = 1)
    val uart  = UartGen.instantiate(uartP)
    uart.io.clk.clock := io.clock
    uart.io.clk.reset := io.reset

    val uartBrP = FameUartBridgeParam(divisor = p.uartDivisor, flitWidth = p.flitWidth)
    val uartBr  = FameUartBridge.instantiate(uartBrP)
    uartBr.io.clock     := io.clock
    uartBr.io.reset     := io.reset
    uartBr.io.serial_tx := uart.io.serial.tx
    uart.io.serial.rx   := uartBr.io.serial_rx
    io.uart_tx.valid    := uartBr.io.tx.valid
    io.uart_tx.flit     := uartBr.io.tx.flit
    uartBr.io.rx.valid  := io.uart_rx.valid
    uartBr.io.rx.flit   := io.uart_rx.flit

    // 4. On-chip Scratchpad SRAM (0x2000_0000 .. 0x2000_03FF, genuine firrtl.mem -> Freeze-Mode FameMemDrain)
    val sramP = ScratchpadSramParam(256)
    val sram  = ScratchpadSram.instantiate(sramP)
    sram.io.clock := io.clock
    sram.io.reset := io.reset

    // 5. Lightweight Single-Master AXI4-Lite 1-to-3 Address Decoder (0=DRAM, 1=UART, 2=SRAM)
    val rdBusy = RegInit(false.B)
    val rdSel  = RegInit(0.U(2))
    val wrBusy = RegInit(false.B)
    val wrSel  = RegInit(0.U(2))
    val awSent = RegInit(false.B)
    val wSent  = RegInit(false.B)

    val arRegion = core.io.axi.ar.bits.addr.asBits.bits(31, 28).asUInt
    val arIsUart = arRegion === 1.U(4)
    val arIsSram = arRegion === 2.U(4)
    val arIsDram = (!arIsUart) & (!arIsSram)
    val arTgt    = arIsUart ? (1.U(2), arIsSram ? (2.U(2), 0.U(2)))

    val awRegion = core.io.axi.aw.bits.addr.asBits.bits(31, 28).asUInt
    val awIsUart = awRegion === 1.U(4)
    val awIsSram = awRegion === 2.U(4)
    val awIsDram = (!awIsUart) & (!awIsSram)
    val awTgt    = awIsUart ? (1.U(2), awIsSram ? (2.U(2), 0.U(2)))

    // AR channel routing
    val canIssueAr = !rdBusy
    dramBr.io.axi.ar_valid   := canIssueAr & core.io.axi.ar.valid & arIsDram
    dramBr.io.axi.ar_addr    := core.io.axi.ar.bits.addr
    uart.io.in.ar.valid      := canIssueAr & core.io.axi.ar.valid & arIsUart
    uart.io.in.ar.bits.id    := 0.B(1)
    uart.io.in.ar.bits.addr  := core.io.axi.ar.bits.addr.asBits
    uart.io.in.ar.bits.len   := 0.B(8)
    uart.io.in.ar.bits.size  := 2.B(3)
    uart.io.in.ar.bits.burst := 1.B(2)
    sram.io.axi.ar_valid     := canIssueAr & core.io.axi.ar.valid & arIsSram
    sram.io.axi.ar_addr      := core.io.axi.ar.bits.addr

    val arSlaveReady = arIsUart ? (uart.io.in.ar.ready, arIsSram ? (sram.io.axi.ar_ready, dramBr.io.axi.ar_ready))
    core.io.axi.ar.ready := canIssueAr & arSlaveReady
    when(core.io.axi.ar.valid & core.io.axi.ar.ready) {
      rdBusy := true.B
      rdSel  := arTgt
    }

    // R channel routing
    val rdSelUart = rdSel === 1.U(2)
    val rdSelSram = rdSel === 2.U(2)
    val rdSelDram = rdSel === 0.U(2)
    core.io.axi.r.valid     := rdBusy & (rdSelUart ? (
      uart.io.in.r.valid,
      rdSelSram ? (sram.io.axi.r_valid, dramBr.io.axi.r_valid)
    ))
    core.io.axi.r.bits.data := rdSelUart ? (
      uart.io.in.r.bits.data.asUInt,
      rdSelSram ? (sram.io.axi.r_data, dramBr.io.axi.r_data)
    )
    core.io.axi.r.bits.resp := rdSelUart ? (
      uart.io.in.r.bits.resp.asUInt,
      rdSelSram ? (sram.io.axi.r_resp, dramBr.io.axi.r_resp)
    )
    dramBr.io.axi.r_ready   := rdBusy & rdSelDram & core.io.axi.r.ready
    uart.io.in.r.ready      := rdBusy & rdSelUart & core.io.axi.r.ready
    sram.io.axi.r_ready     := rdBusy & rdSelSram & core.io.axi.r.ready
    when(core.io.axi.r.valid & core.io.axi.r.ready) {
      rdBusy := false.B
    }

    // AW + W channel routing (latch target on AW; allow simultaneous AW+W)
    val effWrSel   = wrBusy ? (wrSel, awTgt)
    val effWrUart  = effWrSel === 1.U(2)
    val effWrSram  = effWrSel === 2.U(2)
    val effWrDram  = effWrSel === 0.U(2)
    val canIssueAw = (!wrBusy) | (!awSent)
    val canIssueW  = (wrBusy & (!wSent)) | ((!wrBusy) & core.io.axi.aw.valid)

    dramBr.io.axi.aw_valid   := canIssueAw & core.io.axi.aw.valid & awIsDram
    dramBr.io.axi.aw_addr    := core.io.axi.aw.bits.addr
    uart.io.in.aw.valid      := canIssueAw & core.io.axi.aw.valid & awIsUart
    uart.io.in.aw.bits.id    := 0.B(1)
    uart.io.in.aw.bits.addr  := core.io.axi.aw.bits.addr.asBits
    uart.io.in.aw.bits.len   := 0.B(8)
    uart.io.in.aw.bits.size  := 2.B(3)
    uart.io.in.aw.bits.burst := 1.B(2)
    sram.io.axi.aw_valid     := canIssueAw & core.io.axi.aw.valid & awIsSram
    sram.io.axi.aw_addr      := core.io.axi.aw.bits.addr

    val awSlaveReady = awIsUart ? (uart.io.in.aw.ready, awIsSram ? (sram.io.axi.aw_ready, dramBr.io.axi.aw_ready))
    core.io.axi.aw.ready := canIssueAw & awSlaveReady

    dramBr.io.axi.w_valid  := canIssueW & core.io.axi.w.valid & effWrDram
    dramBr.io.axi.w_data   := core.io.axi.w.bits.data
    dramBr.io.axi.w_strb   := core.io.axi.w.bits.strb
    uart.io.in.w.valid     := canIssueW & core.io.axi.w.valid & effWrUart
    uart.io.in.w.bits.data := core.io.axi.w.bits.data.asBits
    uart.io.in.w.bits.strb := core.io.axi.w.bits.strb.asBits
    uart.io.in.w.bits.last := true.B
    sram.io.axi.w_valid    := canIssueW & core.io.axi.w.valid & effWrSram
    sram.io.axi.w_data     := core.io.axi.w.bits.data
    sram.io.axi.w_strb     := core.io.axi.w.bits.strb

    val wSlaveReady = effWrUart ? (uart.io.in.w.ready, effWrSram ? (sram.io.axi.w_ready, dramBr.io.axi.w_ready))
    core.io.axi.w.ready := canIssueW & wSlaveReady

    val awHs = core.io.axi.aw.valid & core.io.axi.aw.ready
    val wHs  = core.io.axi.w.valid & core.io.axi.w.ready
    when(awHs) {
      wrBusy := true.B
      wrSel  := awTgt
      awSent := true.B
    }
    when(wHs) {
      wSent := true.B
    }

    // B channel routing
    val wrSelUart = wrSel === 1.U(2)
    val wrSelSram = wrSel === 2.U(2)
    val wrSelDram = wrSel === 0.U(2)
    val wrDone    = wrBusy & awSent & wSent
    core.io.axi.b.valid     := wrDone & (wrSelUart ? (
      uart.io.in.b.valid,
      wrSelSram ? (sram.io.axi.b_valid, dramBr.io.axi.b_valid)
    ))
    core.io.axi.b.bits.resp := wrSelUart ? (
      uart.io.in.b.bits.resp.asUInt,
      wrSelSram ? (sram.io.axi.b_resp, dramBr.io.axi.b_resp)
    )
    dramBr.io.axi.b_ready   := wrDone & wrSelDram & core.io.axi.b.ready
    uart.io.in.b.ready      := wrDone & wrSelUart & core.io.axi.b.ready
    sram.io.axi.b_ready     := wrDone & wrSelSram & core.io.axi.b.ready
    when(core.io.axi.b.valid & core.io.axi.b.ready) {
      wrBusy := false.B
      awSent := false.B
      wSent  := false.B
    }

    // 6. Real Hardware Verification & Instruction Trace Observability -> Extracted into FameTelemetrySlot!
    val axiRespErr =
      (core.io.axi.r.valid & core.io.axi.r.ready & (core.io.axi.r.bits.resp =/= 0.U(2))) |
        (core.io.axi.b.valid & core.io.axi.b.ready & (core.io.axi.b.bits.resp =/= 0.U(2)))

    layer("Verification"):
      Assert(always((!axiRespErr).S), "axi_resp_ok")
      Cover(uartBr.io.tx.valid.S, "uart_tx_byte")

    layer("DV"):
      val tv = Wire(Bool())
      val tp = Wire(UInt(32))
      tv <== core.probe.trace_valid.get
      tp <== core.probe.trace_pc.get
      ExampleFirrtlOps.emitPrintf(io.clock, tv, "retire pc=0x%08x\n", Seq(tp), "ditdah32_trace")
end DitDah32FameDut

class DitDah32FameTopIO(p: DitDah32FameParam) extends HWBundle(p):
  val clock     = Flipped(Clock())
  val reset     = Flipped(Reset())
  val dram_tx   = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val dram_rx   = Flipped(new FameFlitStreamBundle(p.flitWidth))
  val uart_tx   = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val uart_rx   = Flipped(new FameFlitStreamBundle(p.flitWidth))
  val telemetry = Aligned(new FameTelemetryBundle(p.flitWidth))

class DitDah32FameTopProbe(p: DitDah32FameParam) extends DVBundle[DitDah32FameParam, DitDah32FameLayers](p)

/** Syntheke Top-Level Wrapper assembling [[DitDah32FameDut]] and the strictly separated [[FameTelemetrySlot]]. */
@generator
object DitDah32FameTop
    extends Generator[DitDah32FameParam, DitDah32FameLayers, DitDah32FameTopIO, DitDah32FameTopProbe]:
  def architecture(p: DitDah32FameParam) =
    val io    = summon[Interface[DitDah32FameTopIO]]
    val slotP = FameTelemetrySlotParam("telemetry_clock", "clock", p.flitWidth)
    val dut   = DitDah32FameDut.instantiate(p)
    val slot  = FameTelemetrySlot.instantiate(slotP)

    dut.io.clock         := io.clock
    dut.io.reset         := io.reset
    io.dram_tx.valid     := dut.io.dram_tx.valid
    io.dram_tx.flit      := dut.io.dram_tx.flit
    dut.io.dram_rx.valid := io.dram_rx.valid
    dut.io.dram_rx.flit  := io.dram_rx.flit
    io.uart_tx.valid     := dut.io.uart_tx.valid
    io.uart_tx.flit      := dut.io.uart_tx.flit
    dut.io.uart_rx.valid := io.uart_rx.valid
    dut.io.uart_rx.flit  := io.uart_rx.flit

    slot.io.clock           := io.clock
    slot.io.reset           := io.reset.asBool
    io.telemetry.valid      := slot.io.telemetry.valid
    slot.io.telemetry.ready := io.telemetry.ready
    io.telemetry.flit       := slot.io.telemetry.flit
    slot.io.telemetry.token := io.telemetry.token
end DitDah32FameTop
