// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.bridge

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import upickle.default.ReadWriter

final case class FameUartBridgeParam(
  divisor:   Int = 16,
  flitWidth: Int = 64)
    extends Parameter derives ReadWriter:
  require(divisor >= 4, s"FameUartBridge divisor must be >= 4, got $divisor")
  require(flitWidth >= 32, s"FameUartBridge flitWidth must be >= 32, got $flitWidth")

class FameUartBridgeLayers(p: FameUartBridgeParam) extends LayerInterface(p):
  def layers = Seq.empty

class FameUartBridgeIO(p: FameUartBridgeParam) extends HWBundle(p):
  val clock    = Flipped(Clock())
  val reset    = Flipped(Reset())
  val serialTx = Flipped(Bool()) // From DUT UART TX pin
  val serialRx = Aligned(Bool()) // To DUT UART RX pin
  val tx       = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val rx       = Flipped(new FameFlitStreamBundle(p.flitWidth))

class FameUartBridgeProbe(p: FameUartBridgeParam) extends DVBundle[FameUartBridgeParam, FameUartBridgeLayers](p)

/** Standard FireSim/Syntheke Target-Side 8N1 UART Console Bridge (split [[FameFlitStreamProtocol]] `tx`/`rx` streams).
  *
  * Samples a real 8N1 `serialTx` bitstream from the DUT UART at `divisor` target cycles/bit and emits 1 ASCII byte flit
  * (`tx.flit[7:0]`) per completed character to the Host Console Bridge; serializes Host->Target `rx.flit[7:0]` bytes
  * onto `serialRx`. Zero idle bit-polling traffic on the FAME-1 host link!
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
    val half   = (p.divisor / 2 - 1).U(divW)

    // 1. Deserialize DUT `serialTx` (8N1) -> Host `tx` byte Flit (with stop-bit framing check and `tx.ready` backpressure)
    val rxBusy    = RegInit(false.B)
    val rxBreak   = RegInit(false.B) // Suppresses repeated 0x00 emissions during a sustained line break
    val rxBaud    = RegInit(0.U(divW))
    val rxBitIdx  = RegInit(0.U(4))
    val rxShift   = RegInit(0.B(8))
    val txOutV    = RegInit(false.B)
    val txOutByte = RegInit(0.B(8))

    when(txOutV & io.tx.ready) {
      txOutV := false.B
    }

    when(rxBreak) {
      when(io.serialTx) {
        rxBreak := false.B
      }
    }.otherwise {
      when(!rxBusy) {
        when(!io.serialTx) {
          rxBusy   := true.B
          rxBitIdx := 0.U(4)
          rxBaud   := half
        }
      }.otherwise {
        when(rxBaud === 0.U(divW)) {
          rxBaud := reload
          when(rxBitIdx === 0.U(4)) {
            // Verify start bit is still low at center
            when(io.serialTx) {
              rxBusy := false.B
            }.otherwise {
              rxBitIdx := 1.U(4)
            }
          }.otherwise {
            when(rxBitIdx <= 8.U(4)) {
              rxShift  := io.serialTx.asBits ## rxShift.bits(7, 1)
              rxBitIdx := (rxBitIdx + 1.U(4)).asBits.bits(3, 0).asUInt
            }.otherwise {
              // Stop bit center: emit byte ONLY when stop bit is high (valid 8N1 frame);
              // if stop bit is low (line break / framing error), wait until line returns high!
              rxBusy := false.B
              when(io.serialTx) {
                txOutV    := true.B
                txOutByte := rxShift
              }.otherwise {
                rxBreak := true.B
              }
            }
          }
        }.otherwise {
          rxBaud := (rxBaud - 1.U(divW)).asBits.bits(divW - 1, 0).asUInt
        }
      }
    }

    io.tx.valid := txOutV
    io.tx.flit  := (0.U(p.flitWidth - 8).asBits ## txOutByte).asUInt

    // 2. Serialize Host `rx` byte Flit -> DUT `serialRx` (8N1) with explicit `rx.ready` backpressure
    val stShift = RegInit(1023.B(10))
    val stCnt   = RegInit(0.U(4))
    val stBaud  = RegInit(0.U(divW))
    val stBusy  = stCnt =/= 0.U(4)

    io.serialRx := stShift.bits(0, 0).asBool
    io.rx.ready := !stBusy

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

/** Syntheke-elaboratable IO for [[FameUartBridgeSyntheke]] matching [[FameClockProtocol]], [[FameResetProtocol]],
  * [[FameUartSerialProtocol]], and split [[FameFlitStreamProtocol]] (`tx`/`rx`) port-for-port in
  * `syntheke.circt.Elaborator`.
  */
class FameUartBridgeSynthekeIO(p: FameUartBridgeParam) extends HWBundle(p):
  val clock  = Flipped(new FameClockBundle)
  val reset  = Flipped(new FameResetBundle)
  val serial = Flipped(new FameUartSerialBundle)
  val tx     = Aligned(new FameFlitStreamBundle(p.flitWidth))
  val rx     = Flipped(new FameFlitStreamBundle(p.flitWidth))

@generator
object FameUartBridgeSyntheke
    extends Generator[
      FameUartBridgeParam,
      FameUartBridgeLayers,
      FameUartBridgeSynthekeIO,
      FameUartBridgeProbe
    ]:
  def architecture(p: FameUartBridgeParam) =
    val io   = summon[Interface[FameUartBridgeSynthekeIO]]
    val uart = FameUartBridge.instantiate(p)
    uart.io.clock    := io.clock.clock
    uart.io.reset    := io.reset.reset
    uart.io.serialTx := io.serial.tx
    io.serial.rx     := uart.io.serialRx
    io.tx.valid      := uart.io.tx.valid
    uart.io.tx.ready := io.tx.ready
    io.tx.flit       := uart.io.tx.flit
    uart.io.rx.valid := io.rx.valid
    io.rx.ready      := uart.io.rx.ready
    uart.io.rx.flit  := io.rx.flit
end FameUartBridgeSyntheke
