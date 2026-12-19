// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 Zaozi Contributors
// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.example.periph

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.bridge.FameAxi4LiteSlaveBundle
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleFieldApi,
  FirrtlNameKind,
  FirrtlRUW,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.mlir.scalalib.capi.ir.{Attribute, Block, Context, NamedAttributeApi, OperationApi, Value, given}
import upickle.default.ReadWriter

import java.lang.foreign.Arena

final case class ScratchpadSramParam(depth: Int = 256) extends Parameter derives ReadWriter:
  require(depth == 256, s"ScratchpadSram currently expects depth=256 (1 KB), got $depth")

class ScratchpadSramLayers(p: ScratchpadSramParam) extends LayerInterface(p):
  def layers = Seq.empty

class ScratchpadSramIO(p: ScratchpadSramParam) extends HWBundle(p):
  val clock = Flipped(Clock())
  val reset = Flipped(Reset())
  val axi   = Aligned(new FameAxi4LiteSlaveBundle)

class ScratchpadSramProbe(p: ScratchpadSramParam) extends DVBundle[ScratchpadSramParam, ScratchpadSramLayers](p)

/** On-chip 256x32-bit (1 KB) AXI4-Lite Scratchpad SRAM backed by a genuine `firrtl.mem` (`readLatency=1`,
  * `writeLatency=1`), automatically instrumented by `StateSnapshotPass` for unified Freeze-Mode `FameMemDrain`.
  */
@generator
object ScratchpadSram
    extends Generator[ScratchpadSramParam, ScratchpadSramLayers, ScratchpadSramIO, ScratchpadSramProbe]:
  def architecture(p: ScratchpadSramParam) =
    val io           = summon[Interface[ScratchpadSramIO]]
    given ClockScope = ClockScope.posedge(io.clock)
    given ResetScope = ResetScope.syncActiveHigh(io.reset)

    // States: 0=IDLE, 1=RD_WAIT (1-cycle sync mem read), 2=RD_RESP, 3=WR_RESP
    val state     = RegInit(0.U(2))
    val awLatched = RegInit(false.B)
    val awAddrR   = RegInit(0.U(8))
    val wLatched  = RegInit(false.B)
    val wDataR    = RegInit(0.U(32))
    val rDataLat  = RegInit(0.U(32))

    val isIdle   = state === 0.U(2)
    val isRdWait = state === 1.U(2)
    val isRdResp = state === 2.U(2)
    val isWrResp = state === 3.U(2)

    val arReady = isIdle & (!awLatched) & (!wLatched)
    val awReady = isIdle & (!awLatched) & (!io.axi.arValid)
    val wReady  = isIdle & (!wLatched) & (!io.axi.arValid)

    io.axi.arReady := arReady
    io.axi.awReady := awReady
    io.axi.wReady  := wReady

    val arFire = io.axi.arValid & arReady
    val awFire = io.axi.awValid & awReady
    val wFire  = io.axi.wValid & wReady

    val nextAwLat  = awLatched | awFire
    val nextWLat   = wLatched | wFire
    val effAwAddr  = awFire ? (io.axi.awAddr.asBits.bits(9, 2).asUInt, awAddrR)
    val effWData   = wFire ? (io.axi.wData, wDataR)
    val doWriteNow = isIdle & (!arFire) & nextAwLat & nextWLat

    val rAddrW = Wire(UInt(8))
    val rEnW   = Wire(Bool())
    val wAddrW = Wire(UInt(8))
    val wEnW   = Wire(Bool())
    val wDataW = Wire(UInt(32))

    rAddrW := io.axi.arAddr.asBits.bits(9, 2).asUInt
    rEnW   := arFire
    wAddrW := effAwAddr
    wEnW   := doWriteNow
    wDataW := effWData

    val memRdata = emitSyncMem256x32(
      name = "scratchpad",
      clock = io.clock,
      ren = rEnW,
      raddr = rAddrW,
      wen = wEnW,
      waddr = wAddrW,
      wdata = wDataW
    )

    when(arFire) {
      state := 1.U(2)
    }.otherwise {
      when(awFire) {
        awLatched := true.B
        awAddrR   := io.axi.awAddr.asBits.bits(9, 2).asUInt
      }
      when(wFire) {
        wLatched := true.B
        wDataR   := io.axi.wData
      }
      when(doWriteNow) {
        awLatched := false.B
        wLatched  := false.B
        state     := 3.U(2)
      }
    }

    when(isRdWait) {
      rDataLat := memRdata
      state    := 2.U(2)
    }

    io.axi.rValid := isRdResp
    io.axi.rData  := rDataLat
    io.axi.rResp  := 0.U(2)
    when(isRdResp & io.axi.rReady) {
      state := 0.U(2)
    }

    io.axi.bValid := isWrResp
    io.axi.bResp  := 0.U(2)
    when(isWrResp & io.axi.bReady) {
      state := 0.U(2)
    }

  private def emitSyncMem256x32[
    CLK <: Referable[Clock],
    REN <: Referable[Bool],
    WEN <: Referable[Bool],
    ADDR <: Referable[UInt],
    WDATA <: Referable[UInt]
  ](name:  String,
    clock: CLK,
    ren:   REN,
    raddr: ADDR,
    wen:   WEN,
    waddr: ADDR,
    wdata: WDATA
  )(
    using Arena,
    Context,
    Block,
    InstanceContext
  ): Wire[UInt] =
    val loc   = FirrtlIrUtils.unknownLoc
    val block = summon[Block]
    val na    = summon[NamedAttributeApi]
    val bfApi = summon[FirrtlBundleFieldApi]

    val clkT = summon[FirrtlTypeApi].getClock
    val u1T  = 1.getUInt
    val u8T  = 8.getUInt
    val u32T = 32.getUInt

    val rPortT = Seq(
      bfApi.createFirrtlBundleField("addr", isFlip = false, u8T),
      bfApi.createFirrtlBundleField("en", isFlip = false, u1T),
      bfApi.createFirrtlBundleField("clk", isFlip = false, clkT),
      bfApi.createFirrtlBundleField("data", isFlip = true, u32T)
    ).getBundle

    val wPortT = Seq(
      bfApi.createFirrtlBundleField("addr", isFlip = false, u8T),
      bfApi.createFirrtlBundleField("en", isFlip = false, u1T),
      bfApi.createFirrtlBundleField("clk", isFlip = false, clkT),
      bfApi.createFirrtlBundleField("data", isFlip = false, u32T),
      bfApi.createFirrtlBundleField("mask", isFlip = false, u1T)
    ).getBundle

    val memOp = summon[OperationApi].operationCreate(
      name = "firrtl.mem",
      location = loc,
      namedAttributes = Seq(
        na.namedAttributeGet("depth".identifierGet, 256L.integerAttrGet(64.integerTypeGet)),
        na.namedAttributeGet("name".identifierGet, name.stringAttrGet),
        na.namedAttributeGet("nameKind".identifierGet, FirrtlNameKind.Interesting.attrGetNameKind),
        na.namedAttributeGet("portNames".identifierGet, Seq("r".stringAttrGet, "w".stringAttrGet).arrayAttrGet),
        na.namedAttributeGet("readLatency".identifierGet, 1L.integerAttrGet(32.integerTypeGet)),
        na.namedAttributeGet("writeLatency".identifierGet, 1L.integerAttrGet(32.integerTypeGet)),
        na.namedAttributeGet("ruw".identifierGet, new Attribute(FirrtlRUW.Undefined.toAttribute)),
        na.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet),
        na.namedAttributeGet(
          "portAnnotations".identifierGet,
          Seq(Seq.empty.arrayAttrGet, Seq.empty.arrayAttrGet).arrayAttrGet
        )
      ),
      operands = Seq.empty,
      resultsTypes = Some(Seq(rPortT, wPortT))
    )
    memOp.appendToBlock()

    val rp = memOp.getResult(0)
    val wp = memOp.getResult(1)

    def subfield(bundleVal: Value, idx: Int, resT: org.llvm.mlir.scalalib.capi.ir.Type): Value =
      val sf = summon[OperationApi].operationCreate(
        name = "firrtl.subfield",
        location = loc,
        namedAttributes =
          Seq(na.namedAttributeGet("fieldIndex".identifierGet, idx.toLong.integerAttrGet(32.integerTypeGet))),
        operands = Seq(bundleVal),
        resultsTypes = Some(Seq(resT))
      )
      sf.appendToBlock()
      sf.getResult(0)

    FirrtlIrUtils.emitConnect(block, subfield(rp, 0, u8T), raddr.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(rp, 1, u1T), ren.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(rp, 2, clkT), clock.refer, loc)

    FirrtlIrUtils.emitConnect(block, subfield(wp, 0, u8T), waddr.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(wp, 1, u1T), wen.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(wp, 2, clkT), clock.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(wp, 3, u32T), wdata.refer, loc)
    FirrtlIrUtils.emitConnect(block, subfield(wp, 4, u1T), wen.refer, loc)

    val rdataWire = Wire(UInt(32))
    FirrtlIrUtils.emitConnect(block, rdataWire.refer, subfield(rp, 3, u32T), loc)
    rdataWire
end ScratchpadSram
