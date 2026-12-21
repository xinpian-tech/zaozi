// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.bridge

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

/** Target-side AXI4-Lite 32-bit slave bundle for [[FameAxi4LiteMemBridge]]. */
class FameAxi4LiteSlaveBundle extends Bundle:
  val awValid = Flipped(Bool())
  val awReady = Aligned(Bool())
  val awAddr  = Flipped(UInt(32))
  val wValid  = Flipped(Bool())
  val wReady  = Aligned(Bool())
  val wData   = Flipped(UInt(32))
  val wStrb   = Flipped(UInt(4))
  val bValid  = Aligned(Bool())
  val bReady  = Flipped(Bool())
  val bResp   = Aligned(UInt(2))
  val arValid = Flipped(Bool())
  val arReady = Aligned(Bool())
  val arAddr  = Flipped(UInt(32))
  val rValid  = Aligned(Bool())
  val rReady  = Flipped(Bool())
  val rData   = Aligned(UInt(32))
  val rResp   = Aligned(UInt(2))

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

/** Standard FireSim/Syntheke Target-Side AXI4-Lite Memory Bridge (split [[FameFlitStreamProtocol]] `tx`/`rx` streams).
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

    // Accept AR, AW, W cleanly in IDLE with strictly registered ready outputs (zero combinational arValid -> awReady/wReady
    // path!). If AR fires on the same cycle as AW and/or W, all fired channels are latched simultaneously: the read
    // executes first, and the latched AW/W remain preserved in awLatched/wLatched when returning to IDLE!
    val arReady = isIdle & (!awLatched) & (!wLatched)
    val awReady = isIdle & (!awLatched)
    val wReady  = isIdle & (!wLatched)

    io.axi.arReady := arReady
    io.axi.awReady := awReady
    io.axi.wReady  := wReady

    val arFire = io.axi.arValid & arReady
    val awFire = io.axi.awValid & awReady
    val wFire  = io.axi.wValid & wReady

    val nextAwLat = awLatched | awFire
    val nextWLat  = wLatched | wFire
    when(awFire) {
      awLatched := true.B
      awAddrR   := io.axi.awAddr
    }
    when(wFire) {
      wLatched := true.B
      wDataR   := io.axi.wData
      wStrbR   := io.axi.wStrb
    }
    when(arFire) {
      arAddrR := io.axi.arAddr
      state   := 1.U(3)
    }.otherwise {
      when(isIdle & nextAwLat & nextWLat) {
        state := 4.U(3)
      }
    }

    // TX Flit emission with full Ready-Valid backpressure (`io.tx.ready`)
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
    io.rx.ready := isWaitRdResp | isWaitWrResp

    when(isSendRdReq & io.tx.ready) {
      state := 2.U(3)
    }

    // RX response handling: unexpected tags while awaiting response report AXI SLVERR (2'b10) instead of deadlocking
    val rxTag = io.rx.flit.asBits.bits(63, 62).asUInt
    when(isWaitRdResp & io.rx.valid) {
      when(rxTag === 0.U(2)) {
        rDataR := io.rx.flit.asBits.bits(31, 0).asUInt
        rRespR := io.rx.flit.asBits.bits(33, 32).asUInt
      }.otherwise {
        rDataR := 0.U(32)
        rRespR := 2.U(2)
      }
      state := 3.U(3)
    }

    io.axi.rValid := isDriveR
    io.axi.rData  := rDataR
    io.axi.rResp  := rRespR
    when(isDriveR & io.axi.rReady) {
      state := 0.U(3)
    }

    when(isSendWrAddr & io.tx.ready) {
      state := 5.U(3)
    }
    when(isSendWrData & io.tx.ready) {
      awLatched := false.B
      wLatched  := false.B
      state     := 6.U(3)
    }

    when(isWaitWrResp & io.rx.valid) {
      when(rxTag === 1.U(2)) {
        bRespR := io.rx.flit.asBits.bits(33, 32).asUInt
      }.otherwise {
        bRespR := 2.U(2)
      }
      state := 7.U(3)
    }

    io.axi.bValid := isDriveB
    io.axi.bResp  := bRespR
    when(isDriveB & io.axi.bReady) {
      state := 0.U(3)
    }
end FameAxi4LiteMemBridge

/** Syntheke-elaboratable IO for [[FameAxi4LiteMemBridgeSyntheke]] matching [[FameClockProtocol]],
  * [[FameResetProtocol]], [[FameAxi4LiteProtocol]], and split [[FameFlitStreamProtocol]] (`tx`/`rx`) port-for-port in
  * `syntheke.circt.Elaborator`.
  */
class FameAxi4LiteMemBridgeSynthekeIO(p: FameAxi4LiteMemBridgeParam) extends HWBundle(p):
  val clock = Flipped(new FameClockBundle)
  val reset = Flipped(new FameResetBundle)
  val axi   = Flipped(new FameAxi4LiteMasterBundle)
  val tx    = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val rx    = Flipped(new FameFlitStreamBundle(p.flitWidth))

@generator
object FameAxi4LiteMemBridgeSyntheke
    extends Generator[
      FameAxi4LiteMemBridgeParam,
      FameAxi4LiteMemBridgeLayers,
      FameAxi4LiteMemBridgeSynthekeIO,
      FameAxi4LiteMemBridgeProbe
    ]:
  def architecture(p: FameAxi4LiteMemBridgeParam) =
    val io  = summon[Interface[FameAxi4LiteMemBridgeSynthekeIO]]
    val mem = FameAxi4LiteMemBridge.instantiate(p)
    mem.io.clock       := io.clock.clock
    mem.io.reset       := io.reset.reset
    mem.io.axi.awValid := io.axi.awValid
    io.axi.awReady     := mem.io.axi.awReady
    mem.io.axi.awAddr  := io.axi.awAddr
    mem.io.axi.wValid  := io.axi.wValid
    io.axi.wReady      := mem.io.axi.wReady
    mem.io.axi.wData   := io.axi.wData
    mem.io.axi.wStrb   := io.axi.wStrb
    io.axi.bValid      := mem.io.axi.bValid
    mem.io.axi.bReady  := io.axi.bReady
    io.axi.bResp       := mem.io.axi.bResp
    mem.io.axi.arValid := io.axi.arValid
    io.axi.arReady     := mem.io.axi.arReady
    mem.io.axi.arAddr  := io.axi.arAddr
    io.axi.rValid      := mem.io.axi.rValid
    mem.io.axi.rReady  := io.axi.rReady
    io.axi.rData       := mem.io.axi.rData
    io.axi.rResp       := mem.io.axi.rResp
    io.tx.valid        := mem.io.tx.valid
    mem.io.tx.ready    := io.tx.ready
    io.tx.flit         := mem.io.tx.flit
    mem.io.rx.valid    := io.rx.valid
    io.rx.ready        := mem.io.rx.ready
    mem.io.rx.flit     := io.rx.flit
end FameAxi4LiteMemBridgeSyntheke
