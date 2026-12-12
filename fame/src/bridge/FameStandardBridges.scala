// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.bridge

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

/** Target-side AXI4-Lite 32-bit slave bundle for [[FameAxi4LiteMemBridge]]. */
class FameAxi4LiteSlaveBundle extends Bundle:
  val aw_valid = Flipped(Bool())
  val aw_ready = Aligned(Bool())
  val aw_addr  = Flipped(UInt(32))
  val w_valid  = Flipped(Bool())
  val w_ready  = Aligned(Bool())
  val w_data   = Flipped(UInt(32))
  val w_strb   = Flipped(UInt(4))
  val b_valid  = Aligned(Bool())
  val b_ready  = Flipped(Bool())
  val b_resp   = Aligned(UInt(2))
  val ar_valid = Flipped(Bool())
  val ar_ready = Aligned(Bool())
  val ar_addr  = Flipped(UInt(32))
  val r_valid  = Aligned(Bool())
  val r_ready  = Flipped(Bool())
  val r_data   = Aligned(UInt(32))
  val r_resp   = Aligned(UInt(2))

final case class FameAxi4LiteMemBridgeParam(flitWidth: Int = 64) extends Parameter derives ReadWriter:
  require(flitWidth == 64, s"FameAxi4LiteMemBridge requires 64-bit flits, got $flitWidth")

class FameAxi4LiteMemBridgeLayers(p: FameAxi4LiteMemBridgeParam) extends LayerInterface(p):
  def layers = Seq.empty

class FameAxi4LiteMemBridgeIO(p: FameAxi4LiteMemBridgeParam) extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val axi   = Aligned(new FameAxi4LiteSlaveBundle)
  val tx    = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val rx    = Flipped(new FameFlitStreamBundle(p.flitWidth))

class FameAxi4LiteMemBridgeProbe(p: FameAxi4LiteMemBridgeParam)
    extends DVBundle[FameAxi4LiteMemBridgeParam, FameAxi4LiteMemBridgeLayers](p)

/** Standard FireSim/Syntheke Target-Side AXI4-Lite Memory Bridge (`FameTokenFlitProtocol("Axi4LiteMem")`).
  *
  * Encodes AXI4-Lite 32-bit reads/writes into fixed-width 64-bit Flits with strictly registered outputs (zero
  * combinational RX->TX dependency, deadlock-free under FAME-1 host decoupling):
  *   - TX `[63:62] == 2'b00`: READ_REQ (`[31:0] = addr`)
  *   - TX `[63:62] == 2'b01`: WRITE_ADDR (`[35:32] = strb`, `[31:0] = addr`)
  *   - TX `[63:62] == 2'b10`: WRITE_DATA (`[31:0] = wdata`)
  *   - RX `[63:62] == 2'b00`: READ_RESP (`[33:32] = rresp`, `[31:0] = rdata`)
  *   - RX `[63:62] == 2'b01`: WRITE_RESP (`[33:32] = bresp`)
  */
@generator
object FameAxi4LiteMemBridge
    extends Generator[
      FameAxi4LiteMemBridgeParam,
      FameAxi4LiteMemBridgeLayers,
      FameAxi4LiteMemBridgeIO,
      FameAxi4LiteMemBridgeProbe
    ]:
  def architecture(p: FameAxi4LiteMemBridgeParam) =
    val io           = summon[Interface[FameAxi4LiteMemBridgeIO]]
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)

    // States: 0=IDLE, 1=SEND_RD_REQ, 2=WAIT_RD_RESP, 3=DRIVE_R, 4=SEND_WR_ADDR, 5=SEND_WR_DATA, 6=WAIT_WR_RESP, 7=DRIVE_B
    val state     = RegInit(0.U(3))
    val arAddrR   = RegInit(0.U(32))
    val awLatched = RegInit(false.B)
    val awAddrR   = RegInit(0.U(32))
    val wLatched  = RegInit(false.B)
    val wDataR    = RegInit(0.U(32))
    val wStrbR    = RegInit(0.U(4))
    val rDataR    = RegInit(0.U(32))
    val rRespR    = RegInit(0.U(2))
    val bRespR    = RegInit(0.U(2))

    val isIdle = state === 0.U(3)

    // Accept AR, AW, W cleanly in IDLE (supports AW-before-W, W-before-AW, or simultaneous)
    val arReady = isIdle & (!awLatched) & (!wLatched)
    val awReady = isIdle & (!awLatched) & (!io.axi.ar_valid)
    val wReady  = isIdle & (!wLatched) & (!io.axi.ar_valid)

    io.axi.ar_ready := arReady
    io.axi.aw_ready := awReady
    io.axi.w_ready  := wReady

    val arFire = io.axi.ar_valid & arReady
    val awFire = io.axi.aw_valid & awReady
    val wFire  = io.axi.w_valid & wReady

    when(arFire) {
      arAddrR := io.axi.ar_addr
      state   := 1.U(3)
    }.otherwise {
      val nextAwLat = awLatched | awFire
      val nextWLat  = wLatched | wFire
      when(awFire) {
        awLatched := true.B
        awAddrR   := io.axi.aw_addr
      }
      when(wFire) {
        wLatched := true.B
        wDataR   := io.axi.w_data
        wStrbR   := io.axi.w_strb
      }
      when(isIdle & nextAwLat & nextWLat) {
        state := 4.U(3)
      }
    }

    // TX Flit emission (1-cycle registered beats; host consumes 1 token per target cycle under FAME-1)
    val isSendRdReq  = state === 1.U(3)
    val isWaitRdResp = state === 2.U(3)
    val isDriveR     = state === 3.U(3)
    val isSendWrAddr = state === 4.U(3)
    val isSendWrData = state === 5.U(3)
    val isWaitWrResp = state === 6.U(3)
    val isDriveB     = state === 7.U(3)

    val rdReqFlit  = (0.U(32).asBits ## arAddrR.asBits).asUInt
    val wrAddrFlit = (1.U(2).asBits ## 0.U(26).asBits ## wStrbR.asBits ## awAddrR.asBits).asUInt
    val wrDataFlit = (2.U(2).asBits ## 0.U(30).asBits ## wDataR.asBits).asUInt

    io.tx.valid := isSendRdReq | isSendWrAddr | isSendWrData
    io.tx.flit  := isSendRdReq ? (rdReqFlit, isSendWrAddr ? (wrAddrFlit, wrDataFlit))

    when(isSendRdReq) {
      state := 2.U(3)
    }

    val rxTag = io.rx.flit.asBits.bits(63, 62).asUInt
    when(isWaitRdResp & io.rx.valid & (rxTag === 0.U(2))) {
      rDataR := io.rx.flit.asBits.bits(31, 0).asUInt
      rRespR := io.rx.flit.asBits.bits(33, 32).asUInt
      state  := 3.U(3)
    }

    io.axi.r_valid := isDriveR
    io.axi.r_data  := rDataR
    io.axi.r_resp  := rRespR
    when(isDriveR & io.axi.r_ready) {
      state := 0.U(3)
    }

    when(isSendWrAddr) {
      state := 5.U(3)
    }
    when(isSendWrData) {
      awLatched := false.B
      wLatched  := false.B
      state     := 6.U(3)
    }

    when(isWaitWrResp & io.rx.valid & (rxTag === 1.U(2))) {
      bRespR := io.rx.flit.asBits.bits(33, 32).asUInt
      state  := 7.U(3)
    }

    io.axi.b_valid := isDriveB
    io.axi.b_resp  := bRespR
    when(isDriveB & io.axi.b_ready) {
      state := 0.U(3)
    }
end FameAxi4LiteMemBridge

final case class FameUartBridgeParam(
  divisor:   Int = 16,
  flitWidth: Int = 64)
    extends Parameter derives ReadWriter:
  require(divisor >= 4, s"FameUartBridge divisor must be >= 4, got $divisor")
  require(flitWidth >= 32, s"FameUartBridge flitWidth must be >= 32, got $flitWidth")

class FameUartBridgeLayers(p: FameUartBridgeParam) extends LayerInterface(p):
  def layers = Seq.empty

class FameUartBridgeIO(p: FameUartBridgeParam) extends HWBundle(p):
  val clock     = Flipped(Clock())
  val reset     = Flipped(Reset())
  val serial_tx = Flipped(Bool()) // From DUT UART TX pin
  val serial_rx = Aligned(Bool()) // To DUT UART RX pin
  val tx        = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val rx        = Flipped(new FameFlitStreamBundle(p.flitWidth))

class FameUartBridgeProbe(p: FameUartBridgeParam) extends DVBundle[FameUartBridgeParam, FameUartBridgeLayers](p)

/** Standard FireSim/Syntheke Target-Side 8N1 UART Console Bridge (`FameTokenFlitProtocol("UartSerial")`).
  *
  * Samples a real 8N1 `serial_tx` bitstream from the DUT UART at `divisor` target cycles/bit and emits 1 ASCII byte
  * flit (`tx.flit[7:0]`) per completed character to the Host Console Bridge; serializes Host->Target `rx.flit[7:0]`
  * bytes onto `serial_rx`. Zero idle bit-polling traffic on the FAME-1 host link!
  */
@generator
object FameUartBridge
    extends Generator[FameUartBridgeParam, FameUartBridgeLayers, FameUartBridgeIO, FameUartBridgeProbe]:
  def architecture(p: FameUartBridgeParam) =
    val io           = summon[Interface[FameUartBridgeIO]]
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)

    val divW   = math.max(2, 32 - Integer.numberOfLeadingZeros(p.divisor))
    val reload = (p.divisor - 1).U(divW)
    val half   = (p.divisor / 2).U(divW)

    // 1. Deserialize DUT `serial_tx` (8N1) -> Host `tx` byte Flit
    val rxBusy    = RegInit(false.B)
    val rxBaud    = RegInit(0.U(divW))
    val rxBitIdx  = RegInit(0.U(4))
    val rxShift   = RegInit(0.B(8))
    val txOutV    = RegInit(false.B)
    val txOutByte = RegInit(0.B(8))

    txOutV := false.B

    when(!rxBusy) {
      when(!io.serial_tx) {
        rxBusy   := true.B
        rxBitIdx := 0.U(4)
        rxBaud   := half
      }
    }.otherwise {
      when(rxBaud === 0.U(divW)) {
        rxBaud := reload
        when(rxBitIdx === 0.U(4)) {
          // Verify start bit is still low at center
          when(io.serial_tx) {
            rxBusy := false.B
          }.otherwise {
            rxBitIdx := 1.U(4)
          }
        }.otherwise {
          when(rxBitIdx <= 8.U(4)) {
            rxShift  := io.serial_tx.asBits ## rxShift.bits(7, 1)
            rxBitIdx := (rxBitIdx + 1.U(4)).asBits.bits(3, 0).asUInt
          }.otherwise {
            // Stop bit reached -> emit byte flit to Host UART Bridge!
            rxBusy    := false.B
            txOutV    := true.B
            txOutByte := rxShift
          }
        }
      }.otherwise {
        rxBaud := (rxBaud - 1.U(divW)).asBits.bits(divW - 1, 0).asUInt
      }
    }

    io.tx.valid := txOutV
    io.tx.flit  := (0.U(p.flitWidth - 8).asBits ## txOutByte).asUInt

    // 2. Serialize Host `rx` byte Flit -> DUT `serial_rx` (8N1)
    val stShift = RegInit(1023.B(10))
    val stCnt   = RegInit(0.U(4))
    val stBaud  = RegInit(0.U(divW))
    val stBusy  = stCnt =/= 0.U(4)

    io.serial_rx := stShift.bits(0, 0).asBool

    when(stBusy) {
      when(stBaud === 0.U(divW)) {
        stBaud  := reload
        stCnt   := (stCnt - 1.U(4)).asBits.bits(3, 0).asUInt
        stShift := 1.B(1) ## stShift.bits(9, 1)
      }.otherwise {
        stBaud := (stBaud - 1.U(divW)).asBits.bits(divW - 1, 0).asUInt
      }
    }.otherwise {
      when(io.rx.valid) {
        stShift := 1.B(1) ## io.rx.flit.asBits.bits(7, 0) ## 0.B(1)
        stCnt   := 10.U(4)
        stBaud  := reload
      }
    }
end FameUartBridge
