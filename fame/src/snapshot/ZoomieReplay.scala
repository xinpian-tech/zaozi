// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import upickle.default.*

import scala.collection.mutable

/** One physical sequential cell exported from Vivado `impl_1` (`zoomie_cell_map.tsv`). */
final case class ZoomiePhysicalCell(
  relCell:    String,
  refName:    String,
  loc:        String,
  bel:        String,
  initVal:    String,
  isInverted: Boolean = false)
    derives ReadWriter

/** Physical `(LOC, BEL) <-> (Block, Latch)` binding between a Vivado post-impl FF and its UltraScale+ `.ll` bit. */
final case class ZoomieCellBinding(
  relCell:     String,
  refName:     String,
  loc:         String,
  bel:         String,
  slr:         Int,
  frameAddr:   Long,
  frameOffset: Int,
  inverted:    Boolean)
    derives ReadWriter

/** Complete Zoomie capture plan (zero `DONT_TOUCH` required on internal FFs). */
final case class ZoomiePlan(
  farFrames:      Vector[SlrFrameAddr],
  ffBindings:     Vector[ZoomieCellBinding],
  ramCells:       Vector[ZoomiePhysicalCell],
  totalFfCells:   Int,
  matchedFfCells: Int,
  missingFfCells: Vector[String])
    derives ReadWriter:
  def coveragePct: Double =
    if totalFfCells == 0 then 100.0 else matchedFfCells.toDouble * 100.0 / totalFfCells.toDouble

/** Exact per-cycle boundary stimulus & golden hardware outputs recorded during a Zoomie replay window `[T0, T0+W)`. */
final case class ZoomieCycleRecord(
  targetCycle: Long,
  reset:       Int = 0,
  dramRxValid: Int = 0,
  dramRxFlit:  String = "0x0000000000000000",
  uartRxValid: Int = 0,
  uartRxFlit:  String = "0x0000000000000000",
  dramTxValid: Int = 0,
  dramTxFlit:  String = "0x0000000000000000",
  uartTxValid: Int = 0,
  uartTxFlit:  String = "0x0000000000000000",
  telValid:    Int = 0,
  telFlit:     String = "0x0000000000000000")
    derives ReadWriter

/** Manifest for a self-contained Zoomie zero-PPA-overhead waveform replay bundle. */
final case class ZoomieReplayManifest(
  targetModule:   String,
  t0Cycle:        Long,
  windowCycles:   Long,
  totalFfCells:   Int,
  matchedFfCells: Int,
  ramCellCount:   Int,
  farFrameCount:  Int,
  hasT1Verify:    Boolean)
    derives ReadWriter

/** Parses Vivado post-implementation `zoomie_cell_map.tsv` and reconciles 100% of physical FFs against `.ll` by exact
  * physical `(LOC, BEL) <-> (Block, Latch)` coordinates (immune to Vivado `Net=` renaming).
  */
object ZoomieCellMapParser:
  private val FfRefNames  = Set("FDRE", "FDSE", "FDCE", "FDPE")
  private val RamRefNames = Set("RAMB18E2", "RAMB36E2")

  def parseTsv(tsvText: String): Vector[ZoomiePhysicalCell] =
    val out = Vector.newBuilder[ZoomiePhysicalCell]
    for (raw, idx) <- tsvText.linesIterator.zipWithIndex do
      val line = raw.trim
      if line.nonEmpty && !(idx == 0 && line.startsWith("rel_cell")) then
        val cols = raw.split("\t", -1)
        if cols.length >= 4 then
          val init = if cols.length >= 5 then cols(4).trim else ""
          val inv  = cols.length >= 6 && (cols(5).trim == "1" || cols(5).trim.equalsIgnoreCase("true"))
          out += ZoomiePhysicalCell(
            relCell = cols(0).trim,
            refName = cols(1).trim,
            loc = cols(2).trim,
            bel = cols(3).trim,
            initVal = init,
            isInverted = inv
          )
    out.result()

  /** Converts a Vivado UltraScale+ / 7-series SLICE BEL name (`SLICEL.AFF`, `SLICEM.HFF2`, `SLICEL.A5FF`, ...) to its
    * `.ll` `Latch=` token (`AQ`, `HQ2`, `A5Q`, ...).
    */
  def belToLlLatch(bel: String): String = FpgaBelModel.belToLlLatch(bel)

  def reconcileWithLl(
    cells:      Vector[ZoomiePhysicalCell],
    llEntries:  Vector[LlBitEntry],
    strictMode: Boolean = true
  ): ZoomiePlan =
    val llBySiteBel = mutable.HashMap.empty[(String, String), LlBitEntry]
    for e <- llEntries do if e.blockSite.nonEmpty && e.latchBel.nonEmpty then llBySiteBel((e.blockSite, e.latchBel)) = e

    val ffCells  = cells.filter(c => FfRefNames.contains(c.refName))
    val ramCells = cells.filter(c => RamRefNames.contains(c.refName))
    val bindings = Vector.newBuilder[ZoomieCellBinding]
    val missing  = Vector.newBuilder[String]

    for c <- ffCells do
      val latch = belToLlLatch(c.bel)
      llBySiteBel.get((c.loc, latch)) match
        case Some(entry) =>
          bindings += ZoomieCellBinding(
            relCell = c.relCell,
            refName = c.refName,
            loc = c.loc,
            bel = c.bel,
            slr = entry.slr,
            frameAddr = entry.frameAddr,
            frameOffset = entry.frameOffset,
            inverted = entry.inverted ^ c.isInverted
          )
        case None        =>
          missing += s"${c.relCell} (${c.refName} @ ${c.loc}/${c.bel} -> $latch)"

    val ffBindings   = bindings.result()
    val missingVec   = missing.result()
    val uniqueFrames = ffBindings
      .map(b => SlrFrameAddr(b.slr, b.frameAddr))
      .distinct
      .sortBy(f => (f.slr, f.frameAddr))

    if strictMode && missingVec.nonEmpty then
      throw new IllegalStateException(
        s"ZoomieCellMapParser: incomplete physical FF .ll coverage (${ffBindings.size}/${ffCells.size}); missing: ${missingVec.take(8).mkString(", ")}"
      )

    ZoomiePlan(
      farFrames = uniqueFrames,
      ffBindings = ffBindings,
      ramCells = ramCells,
      totalFfCells = ffCells.size,
      matchedFfCells = ffBindings.size,
      missingFfCells = missingVec
    )
end ZoomieCellMapParser

/** Decodes 100% of physical FF cells from UltraScale+ `ICAPE3` 93-word configuration frames. */
object ZoomieStateDecoder:
  def decodePhysicalCells(
    plan:                 ZoomiePlan,
    capturedFrames:       Map[SlrFrameAddr, Array[Int]],
    framesAreBitSwapped:  Boolean = true,
    activeLowClbReadback: Boolean = true
  ): Map[String, Int] =
    val out = mutable.LinkedHashMap.empty[String, Int]
    for b <- plan.ffBindings do
      val frameWords = capturedFrames.getOrElse(
        SlrFrameAddr(b.slr, b.frameAddr),
        throw new IllegalArgumentException(
          f"Missing ICAPE3 frame data for SLR=${b.slr} FAR=0x${b.frameAddr}%08x (cell ${b.relCell})"
        )
      )
      require(
        frameWords.length >= IcapFrameDecoder.UltraScalePlusFrameWords,
        s"Expected ${IcapFrameDecoder.UltraScalePlusFrameWords} words per UltraScale+ frame, got ${frameWords.length}"
      )
      val wordIdx    = b.frameOffset / 32
      val bitIdx     = b.frameOffset % 32
      require(
        b.frameOffset >= 0 && wordIdx < IcapFrameDecoder.UltraScalePlusFrameWords,
        s"Invalid frameOffset ${b.frameOffset} for cell ${b.relCell}"
      )
      val rawWord    = frameWords(wordIdx)
      val word       = if framesAreBitSwapped then IcapFrameDecoder.selectMapBitSwap(rawWord) else rawWord
      val rawBit     = (word >>> bitIdx) & 1
      val polBit     = if activeLowClbReadback then rawBit ^ 1 else rawBit
      val bitVal     = if b.inverted then polBit ^ 1 else polBit
      out(b.relCell) = bitVal
    out.toMap
end ZoomieStateDecoder

/** Lightweight, UG974/UG573-compliant open-source Verilog simulation models for UltraScale+ primitives exported by
  * Vivado `write_verilog -mode funcsim`. Enables fast, license-free local waveform replay in Verilator, Icarus, VCS, or
  * Xcelium/ncsim.
  */
object ZoomieXilinxPrims:
  val verilog: String =
    """// SPDX-License-Identifier: Apache-2.0
      |// Open-source Xilinx UltraScale+ functional simulation primitives for Zaozi Zoomie waveform replay
      |`timescale 1ps/1ps
      |
      |`ifndef ZOOMIE_XILINX_PRIMS_V
      |`define ZOOMIE_XILINX_PRIMS_V
      |
      |module GND (output G);
      |  assign G = 1'b0;
      |endmodule
      |
      |module VCC (output P);
      |  assign P = 1'b1;
      |endmodule
      |
      |module LUT1 #(parameter [1:0] INIT = 2'h0) (output O, input I0);
      |  assign O = INIT[I0];
      |endmodule
      |
      |module LUT2 #(parameter [3:0] INIT = 4'h0) (output O, input I0, input I1);
      |  assign O = INIT[{I1, I0}];
      |endmodule
      |
      |module LUT3 #(parameter [7:0] INIT = 8'h0) (output O, input I0, input I1, input I2);
      |  assign O = INIT[{I2, I1, I0}];
      |endmodule
      |
      |module LUT4 #(parameter [15:0] INIT = 16'h0) (output O, input I0, input I1, input I2, input I3);
      |  assign O = INIT[{I3, I2, I1, I0}];
      |endmodule
      |
      |module LUT5 #(parameter [31:0] INIT = 32'h0) (output O, input I0, input I1, input I2, input I3, input I4);
      |  assign O = INIT[{I4, I3, I2, I1, I0}];
      |endmodule
      |
      |module LUT6 #(parameter [63:0] INIT = 64'h0) (output O, input I0, input I1, input I2, input I3, input I4, input I5);
      |  assign O = INIT[{I5, I4, I3, I2, I1, I0}];
      |endmodule
      |
      |module MUXF7 (output O, input I0, input I1, input S);
      |  assign O = S ? I1 : I0;
      |endmodule
      |
      |module MUXF8 (output O, input I0, input I1, input S);
      |  assign O = S ? I1 : I0;
      |endmodule
      |
      |module CARRY8 #(
      |  parameter CARRY_TYPE = "SINGLE_CY8"
      |) (
      |  output [7:0] CO,
      |  output [7:0] O,
      |  input        CI,
      |  input        CI_TOP,
      |  input  [7:0] DI,
      |  input  [7:0] S
      |);
      |  wire c0 = CI;
      |  assign O[0]  = S[0] ^ c0;
      |  assign CO[0] = S[0] ? c0 : DI[0];
      |  assign O[1]  = S[1] ^ CO[0];
      |  assign CO[1] = S[1] ? CO[0] : DI[1];
      |  assign O[2]  = S[2] ^ CO[1];
      |  assign CO[2] = S[2] ? CO[1] : DI[2];
      |  assign O[3]  = S[3] ^ CO[2];
      |  assign CO[3] = S[3] ? CO[2] : DI[3];
      |
      |  wire c4 = (CARRY_TYPE == "DUAL_CY4") ? CI_TOP : CO[3];
      |  assign O[4]  = S[4] ^ c4;
      |  assign CO[4] = S[4] ? c4 : DI[4];
      |  assign O[5]  = S[5] ^ CO[4];
      |  assign CO[5] = S[5] ? CO[4] : DI[5];
      |  assign O[6]  = S[6] ^ CO[5];
      |  assign CO[6] = S[6] ? CO[5] : DI[6];
      |  assign O[7]  = S[7] ^ CO[6];
      |  assign CO[7] = S[7] ? CO[6] : DI[7];
      |endmodule
      |
      |module FDRE #(
      |  parameter [0:0] INIT = 1'b0,
      |  parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0,
      |  parameter [0:0] IS_R_INVERTED = 1'b0
      |) (
      |  output reg Q = INIT,
      |  input C,
      |  input CE,
      |  input D,
      |  input R
      |);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire r_i   = R ^ IS_R_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (r_i)      Q <= 1'b0;
      |    else if (CE)  Q <= d_i;
      |  end
      |endmodule
      |
      |module FDSE #(
      |  parameter [0:0] INIT = 1'b1,
      |  parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0,
      |  parameter [0:0] IS_S_INVERTED = 1'b0
      |) (
      |  output reg Q = INIT,
      |  input C,
      |  input CE,
      |  input D,
      |  input S
      |);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire s_i   = S ^ IS_S_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (s_i)      Q <= 1'b1;
      |    else if (CE)  Q <= d_i;
      |  end
      |endmodule
      |
      |module FDCE #(
      |  parameter [0:0] INIT = 1'b0,
      |  parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0,
      |  parameter [0:0] IS_CLR_INVERTED = 1'b0
      |) (
      |  output reg Q = INIT,
      |  input C,
      |  input CE,
      |  input CLR,
      |  input D
      |);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire clr_i = CLR ^ IS_CLR_INVERTED;
      |  always @(posedge clk_i or posedge clr_i) begin
      |    if (clr_i)    Q <= 1'b0;
      |    else if (CE)  Q <= d_i;
      |  end
      |endmodule
      |
      |module FDPE #(
      |  parameter [0:0] INIT = 1'b1,
      |  parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0,
      |  parameter [0:0] IS_PRE_INVERTED = 1'b0
      |) (
      |  output reg Q = INIT,
      |  input C,
      |  input CE,
      |  input D,
      |  input PRE
      |);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire pre_i = PRE ^ IS_PRE_INVERTED;
      |  always @(posedge clk_i or posedge pre_i) begin
      |    if (pre_i)    Q <= 1'b1;
      |    else if (CE)  Q <= d_i;
      |  end
      |endmodule
      |
      |// UltraScale+ RAMB18E2 Simple-Dual-Port 36-bit functional model (UG573)
      |module RAMB18E2 #(
      |  parameter CASCADE_ORDER_A = "NONE",
      |  parameter CASCADE_ORDER_B = "NONE",
      |  parameter CLOCK_DOMAINS = "INDEPENDENT",
      |  parameter integer DOA_REG = 0,
      |  parameter integer DOB_REG = 0,
      |  parameter ENADDRENA = "FALSE",
      |  parameter ENADDRENB = "FALSE",
      |  parameter [255:0] INITP_00 = 256'h0, parameter [255:0] INITP_01 = 256'h0,
      |  parameter [255:0] INITP_02 = 256'h0, parameter [255:0] INITP_03 = 256'h0,
      |  parameter [255:0] INITP_04 = 256'h0, parameter [255:0] INITP_05 = 256'h0,
      |  parameter [255:0] INITP_06 = 256'h0, parameter [255:0] INITP_07 = 256'h0,
      |  parameter [255:0] INIT_00 = 256'h0, parameter [255:0] INIT_01 = 256'h0,
      |  parameter [255:0] INIT_02 = 256'h0, parameter [255:0] INIT_03 = 256'h0,
      |  parameter [255:0] INIT_04 = 256'h0, parameter [255:0] INIT_05 = 256'h0,
      |  parameter [255:0] INIT_06 = 256'h0, parameter [255:0] INIT_07 = 256'h0,
      |  parameter [255:0] INIT_08 = 256'h0, parameter [255:0] INIT_09 = 256'h0,
      |  parameter [255:0] INIT_0A = 256'h0, parameter [255:0] INIT_0B = 256'h0,
      |  parameter [255:0] INIT_0C = 256'h0, parameter [255:0] INIT_0D = 256'h0,
      |  parameter [255:0] INIT_0E = 256'h0, parameter [255:0] INIT_0F = 256'h0,
      |  parameter [255:0] INIT_10 = 256'h0, parameter [255:0] INIT_11 = 256'h0,
      |  parameter [255:0] INIT_12 = 256'h0, parameter [255:0] INIT_13 = 256'h0,
      |  parameter [255:0] INIT_14 = 256'h0, parameter [255:0] INIT_15 = 256'h0,
      |  parameter [255:0] INIT_16 = 256'h0, parameter [255:0] INIT_17 = 256'h0,
      |  parameter [255:0] INIT_18 = 256'h0, parameter [255:0] INIT_19 = 256'h0,
      |  parameter [255:0] INIT_1A = 256'h0, parameter [255:0] INIT_1B = 256'h0,
      |  parameter [255:0] INIT_1C = 256'h0, parameter [255:0] INIT_1D = 256'h0,
      |  parameter [255:0] INIT_1E = 256'h0, parameter [255:0] INIT_1F = 256'h0,
      |  parameter [255:0] INIT_20 = 256'h0, parameter [255:0] INIT_21 = 256'h0,
      |  parameter [255:0] INIT_22 = 256'h0, parameter [255:0] INIT_23 = 256'h0,
      |  parameter [255:0] INIT_24 = 256'h0, parameter [255:0] INIT_25 = 256'h0,
      |  parameter [255:0] INIT_26 = 256'h0, parameter [255:0] INIT_27 = 256'h0,
      |  parameter [255:0] INIT_28 = 256'h0, parameter [255:0] INIT_29 = 256'h0,
      |  parameter [255:0] INIT_2A = 256'h0, parameter [255:0] INIT_2B = 256'h0,
      |  parameter [255:0] INIT_2C = 256'h0, parameter [255:0] INIT_2D = 256'h0,
      |  parameter [255:0] INIT_2E = 256'h0, parameter [255:0] INIT_2F = 256'h0,
      |  parameter [255:0] INIT_30 = 256'h0, parameter [255:0] INIT_31 = 256'h0,
      |  parameter [255:0] INIT_32 = 256'h0, parameter [255:0] INIT_33 = 256'h0,
      |  parameter [255:0] INIT_34 = 256'h0, parameter [255:0] INIT_35 = 256'h0,
      |  parameter [255:0] INIT_36 = 256'h0, parameter [255:0] INIT_37 = 256'h0,
      |  parameter [255:0] INIT_38 = 256'h0, parameter [255:0] INIT_39 = 256'h0,
      |  parameter [255:0] INIT_3A = 256'h0, parameter [255:0] INIT_3B = 256'h0,
      |  parameter [255:0] INIT_3C = 256'h0, parameter [255:0] INIT_3D = 256'h0,
      |  parameter [255:0] INIT_3E = 256'h0, parameter [255:0] INIT_3F = 256'h0,
      |  parameter [17:0] INIT_A = 18'h0,
      |  parameter [17:0] INIT_B = 18'h0,
      |  parameter INIT_FILE = "NONE",
      |  parameter RDADDRCHANGEA = "FALSE",
      |  parameter RDADDRCHANGEB = "FALSE",
      |  parameter integer READ_WIDTH_A = 36,
      |  parameter integer READ_WIDTH_B = 0,
      |  parameter RSTREG_PRIORITY_A = "RSTREG",
      |  parameter RSTREG_PRIORITY_B = "RSTREG",
      |  parameter SIM_COLLISION_CHECK = "ALL",
      |  parameter SLEEP_ASYNC = "FALSE",
      |  parameter [17:0] SRVAL_A = 18'h0,
      |  parameter [17:0] SRVAL_B = 18'h0,
      |  parameter WRITE_MODE_A = "READ_FIRST",
      |  parameter WRITE_MODE_B = "READ_FIRST",
      |  parameter integer WRITE_WIDTH_A = 0,
      |  parameter integer WRITE_WIDTH_B = 36
      |) (
      |  output [15:0] CASDOUTA,
      |  output [15:0] CASDOUTB,
      |  output [1:0]  CASDOUTPA,
      |  output [1:0]  CASDOUTPB,
      |  output [15:0] DOUTADOUT,
      |  output [15:0] DOUTBDOUT,
      |  output [1:0]  DOUTPADOUTP,
      |  output [1:0]  DOUTPBDOUTP,
      |  input  [13:0] ADDRARDADDR,
      |  input  [13:0] ADDRBWRADDR,
      |  input         ADDRENA,
      |  input         ADDRENB,
      |  input         CASDIMUXA,
      |  input         CASDIMUXB,
      |  input  [15:0] CASDINA,
      |  input  [15:0] CASDINB,
      |  input  [1:0]  CASDINPA,
      |  input  [1:0]  CASDINPB,
      |  input         CASDOMUXA,
      |  input         CASDOMUXB,
      |  input         CASDOMUXEN_A,
      |  input         CASDOMUXEN_B,
      |  input         CASOREGIMUXA,
      |  input         CASOREGIMUXB,
      |  input         CASOREGIMUXEN_A,
      |  input         CASOREGIMUXEN_B,
      |  input         CLKARDCLK,
      |  input         CLKBWRCLK,
      |  input  [15:0] DINADIN,
      |  input  [15:0] DINBDIN,
      |  input  [1:0]  DINPADINP,
      |  input  [1:0]  DINPBDINP,
      |  input         ENARDEN,
      |  input         ENBWREN,
      |  input         REGCEAREGCE,
      |  input         REGCEB,
      |  input         RSTRAMARSTRAM,
      |  input         RSTRAMB,
      |  input         RSTREGARSTREG,
      |  input         RSTREGB,
      |  input         SLEEP,
      |  input  [1:0]  WEA,
      |  input  [3:0]  WEBWE
      |);
      |  reg [31:0] mem32 [0:511];
      |  reg [3:0]  memp4 [0:511];
      |  reg [15:0] dout_a_r  = INIT_A[15:0];
      |  reg [15:0] dout_b_r  = INIT_B[15:0];
      |  reg [1:0]  dout_pa_r = INIT_A[17:16];
      |  reg [1:0]  dout_pb_r = INIT_B[17:16];
      |  integer _i;
      |  initial begin
      |    for (_i = 0; _i < 512; _i = _i + 1) begin
      |      mem32[_i] = 32'h0;
      |      memp4[_i] = 4'h0;
      |    end
      |  end
      |
      |  wire [8:0] rd_addr = ADDRARDADDR[13:5];
      |  wire [8:0] wr_addr = ADDRBWRADDR[13:5];
      |
      |  always @(posedge CLKARDCLK) begin
      |    if (ENARDEN && !SLEEP) begin
      |      if (RSTRAMARSTRAM) begin
      |        dout_a_r  <= SRVAL_A[15:0];
      |        dout_b_r  <= SRVAL_B[15:0];
      |        dout_pa_r <= SRVAL_A[17:16];
      |        dout_pb_r <= SRVAL_B[17:16];
      |      end else begin
      |        dout_a_r  <= mem32[rd_addr][15:0];
      |        dout_b_r  <= mem32[rd_addr][31:16];
      |        dout_pa_r <= memp4[rd_addr][1:0];
      |        dout_pb_r <= memp4[rd_addr][3:2];
      |      end
      |    end
      |  end
      |
      |  always @(posedge CLKBWRCLK) begin
      |    if (ENBWREN && !SLEEP) begin
      |      if (WEBWE[0]) begin mem32[wr_addr][7:0]   <= DINADIN[7:0];   memp4[wr_addr][0] <= DINPADINP[0]; end
      |      if (WEBWE[1]) begin mem32[wr_addr][15:8]  <= DINADIN[15:8];  memp4[wr_addr][1] <= DINPADINP[1]; end
      |      if (WEBWE[2]) begin mem32[wr_addr][23:16] <= DINBDIN[7:0];   memp4[wr_addr][2] <= DINPBDINP[0]; end
      |      if (WEBWE[3]) begin mem32[wr_addr][31:24] <= DINBDIN[15:8];  memp4[wr_addr][3] <= DINPBDINP[1]; end
      |    end
      |  end
      |
      |  assign DOUTADOUT   = dout_a_r;
      |  assign DOUTBDOUT   = dout_b_r;
      |  assign DOUTPADOUTP = dout_pa_r;
      |  assign DOUTPBDOUTP = dout_pb_r;
      |  assign CASDOUTA    = dout_a_r;
      |  assign CASDOUTB    = dout_b_r;
      |  assign CASDOUTPA   = dout_pa_r;
      |  assign CASDOUTPB   = dout_pb_r;
      |endmodule
      |
      |// UltraScale+ RAMB36E2 Simple-Dual-Port 36/72-bit functional model (UG573)
      |module RAMB36E2 #(
      |  parameter CASCADE_ORDER_A = "NONE",
      |  parameter CASCADE_ORDER_B = "NONE",
      |  parameter CLOCK_DOMAINS = "INDEPENDENT",
      |  parameter integer DOA_REG = 0,
      |  parameter integer DOB_REG = 0,
      |  parameter ENADDRENA = "FALSE",
      |  parameter ENADDRENB = "FALSE",
      |  parameter EN_ECC_PIPE = "FALSE",
      |  parameter EN_ECC_READ = "FALSE",
      |  parameter EN_ECC_WRITE = "FALSE",
      |  parameter [35:0] INIT_A = 36'h0,
      |  parameter [35:0] INIT_B = 36'h0,
      |  parameter INIT_FILE = "NONE",
      |  parameter RDADDRCHANGEA = "FALSE",
      |  parameter RDADDRCHANGEB = "FALSE",
      |  parameter integer READ_WIDTH_A = 36,
      |  parameter integer READ_WIDTH_B = 0,
      |  parameter RSTREG_PRIORITY_A = "RSTREG",
      |  parameter RSTREG_PRIORITY_B = "RSTREG",
      |  parameter SIM_COLLISION_CHECK = "ALL",
      |  parameter SLEEP_ASYNC = "FALSE",
      |  parameter [35:0] SRVAL_A = 36'h0,
      |  parameter [35:0] SRVAL_B = 36'h0,
      |  parameter WRITE_MODE_A = "READ_FIRST",
      |  parameter WRITE_MODE_B = "READ_FIRST",
      |  parameter integer WRITE_WIDTH_A = 0,
      |  parameter integer WRITE_WIDTH_B = 36,
      |""".stripMargin +
      (0 until 128).map(i => f"  parameter [255:0] INIT_${i}%02X = 256'h0,\n").mkString +
      (0 until 16).map(i => f"  parameter [255:0] INITP_${i}%02X = 256'h0${if i < 15 then "," else ""}\n").mkString +
      """|) (
         |  output [31:0] CASDOUTA,
         |  output [31:0] CASDOUTB,
         |  output [3:0]  CASDOUTPA,
         |  output [3:0]  CASDOUTPB,
         |  output        CASOUTDBITERR,
         |  output        CASOUTSBITERR,
         |  output        DBITERR,
         |  output [31:0] DOUTADOUT,
         |  output [31:0] DOUTBDOUT,
         |  output [3:0]  DOUTPADOUTP,
         |  output [3:0]  DOUTPBDOUTP,
         |  output [7:0]  ECCPARITY,
         |  output [8:0]  RDADDRECC,
         |  output        SBITERR,
         |  input  [14:0] ADDRARDADDR,
         |  input  [14:0] ADDRBWRADDR,
         |  input         ADDRENA,
         |  input         ADDRENB,
         |  input         CASDIMUXA,
         |  input         CASDIMUXB,
         |  input  [31:0] CASDINA,
         |  input  [31:0] CASDINB,
         |  input  [3:0]  CASDINPA,
         |  input  [3:0]  CASDINPB,
         |  input         CASDOMUXA,
         |  input         CASDOMUXB,
         |  input         CASDOMUXEN_A,
         |  input         CASDOMUXEN_B,
         |  input         CASINDBITERR,
         |  input         CASINSBITERR,
         |  input         CASOREGIMUXA,
         |  input         CASOREGIMUXB,
         |  input         CASOREGIMUXEN_A,
         |  input         CASOREGIMUXEN_B,
         |  input         CLKARDCLK,
         |  input         CLKBWRCLK,
         |  input  [31:0] DINADIN,
         |  input  [31:0] DINBDIN,
         |  input  [3:0]  DINPADINP,
         |  input  [3:0]  DINPBDINP,
         |  input         ECCPIPECE,
         |  input         ENARDEN,
         |  input         ENBWREN,
         |  input         INJECTDBITERR,
         |  input         INJECTSBITERR,
         |  input         REGCEAREGCE,
         |  input         REGCEB,
         |  input         RSTRAMARSTRAM,
         |  input         RSTRAMB,
         |  input         RSTREGARSTREG,
         |  input         RSTREGB,
         |  input         SLEEP,
         |  input  [3:0]  WEA,
         |  input  [7:0]  WEBWE
         |);
         |  reg [31:0] mem32 [0:1023];
         |  reg [3:0]  memp4 [0:1023];
         |  reg [31:0] dout_a_r  = INIT_A[31:0];
         |  reg [31:0] dout_b_r  = INIT_B[31:0];
         |  reg [3:0]  dout_pa_r = INIT_A[35:32];
         |  reg [3:0]  dout_pb_r = INIT_B[35:32];
         |  integer _k;
         |  initial begin
         |""".stripMargin +
      (0 until 128)
        .map(i => f"    for (_k = 0; _k < 8; _k = _k + 1) mem32[${i * 8} + _k] = INIT_${i}%02X[_k*32 +: 32];\n")
        .mkString +
      (0 until 16)
        .map(i => f"    for (_k = 0; _k < 64; _k = _k + 1) memp4[${i * 64} + _k] = INITP_${i}%02X[_k*4 +: 4];\n")
        .mkString +
      """|  end
         |
         |  wire [9:0] rd_addr = ADDRARDADDR[14:5];
         |  wire [9:0] wr_addr = ADDRBWRADDR[14:5];
         |  wire [9:0] rd_addr_lo = {ADDRARDADDR[14:6], 1'b0};
         |  wire [9:0] rd_addr_hi = {ADDRARDADDR[14:6], 1'b1};
         |  wire [9:0] wr_addr_lo = {ADDRBWRADDR[14:6], 1'b0};
         |  wire [9:0] wr_addr_hi = {ADDRBWRADDR[14:6], 1'b1};
         |
         |  always @(posedge CLKARDCLK) begin
         |    if (ENARDEN && !SLEEP) begin
         |      if (RSTRAMARSTRAM) begin
         |        dout_a_r  <= SRVAL_A[31:0];
         |        dout_pa_r <= SRVAL_A[35:32];
         |        if (READ_WIDTH_A == 72) begin
         |          dout_b_r  <= SRVAL_B[31:0];
         |          dout_pb_r <= SRVAL_B[35:32];
         |        end
         |      end else if (READ_WIDTH_A == 72) begin
         |        dout_a_r  <= mem32[rd_addr_lo];
         |        dout_b_r  <= mem32[rd_addr_hi];
         |        dout_pa_r <= memp4[rd_addr_lo];
         |        dout_pb_r <= memp4[rd_addr_hi];
         |      end else begin
         |        dout_a_r  <= mem32[rd_addr];
         |        dout_pa_r <= memp4[rd_addr];
         |        if (WRITE_WIDTH_A > 0) begin
         |          if (WEA[0]) begin mem32[rd_addr][7:0]   <= DINADIN[7:0];   memp4[rd_addr][0] <= DINPADINP[0]; end
         |          if (WEA[1]) begin mem32[rd_addr][15:8]  <= DINADIN[15:8];  memp4[rd_addr][1] <= DINPADINP[1]; end
         |          if (WEA[2]) begin mem32[rd_addr][23:16] <= DINADIN[23:16]; memp4[rd_addr][2] <= DINPADINP[2]; end
         |          if (WEA[3]) begin mem32[rd_addr][31:24] <= DINADIN[31:24]; memp4[rd_addr][3] <= DINPADINP[3]; end
         |        end
         |      end
         |    end
         |  end
         |
         |  always @(posedge CLKBWRCLK) begin
         |    if (ENBWREN && !SLEEP) begin
         |      if (WRITE_WIDTH_B == 72) begin
         |        // UG573 72-bit SDP: DINADIN/DINPADINP (WEBWE[3:0]) -> low 36 bits, DINBDIN/DINPBDINP (WEBWE[7:4]) -> high 36 bits
         |        if (WEBWE[0]) begin mem32[wr_addr_lo][7:0]   <= DINADIN[7:0];   memp4[wr_addr_lo][0] <= DINPADINP[0]; end
         |        if (WEBWE[1]) begin mem32[wr_addr_lo][15:8]  <= DINADIN[15:8];  memp4[wr_addr_lo][1] <= DINPADINP[1]; end
         |        if (WEBWE[2]) begin mem32[wr_addr_lo][23:16] <= DINADIN[23:16]; memp4[wr_addr_lo][2] <= DINPADINP[2]; end
         |        if (WEBWE[3]) begin mem32[wr_addr_lo][31:24] <= DINADIN[31:24]; memp4[wr_addr_lo][3] <= DINPADINP[3]; end
         |        if (WEBWE[4]) begin mem32[wr_addr_hi][7:0]   <= DINBDIN[7:0];   memp4[wr_addr_hi][0] <= DINPBDINP[0]; end
         |        if (WEBWE[5]) begin mem32[wr_addr_hi][15:8]  <= DINBDIN[15:8];  memp4[wr_addr_hi][1] <= DINPBDINP[1]; end
         |        if (WEBWE[6]) begin mem32[wr_addr_hi][23:16] <= DINBDIN[23:16]; memp4[wr_addr_hi][2] <= DINPBDINP[2]; end
         |        if (WEBWE[7]) begin mem32[wr_addr_hi][31:24] <= DINBDIN[31:24]; memp4[wr_addr_hi][3] <= DINPBDINP[3]; end
         |      end else begin
         |        // UG573 <=36-bit SDP/TDP Port B: writes DINBDIN/DINPBDINP gated by WEBWE[3:0]
         |        if (RSTRAMB) begin
         |          dout_b_r  <= SRVAL_B[31:0];
         |          dout_pb_r <= SRVAL_B[35:32];
         |        end else if (READ_WIDTH_B > 0) begin
         |          dout_b_r  <= mem32[wr_addr];
         |          dout_pb_r <= memp4[wr_addr];
         |        end
         |        if (WEBWE[0]) begin mem32[wr_addr][7:0]   <= DINBDIN[7:0];   memp4[wr_addr][0] <= DINPBDINP[0]; end
         |        if (WEBWE[1]) begin mem32[wr_addr][15:8]  <= DINBDIN[15:8];  memp4[wr_addr][1] <= DINPBDINP[1]; end
         |        if (WEBWE[2]) begin mem32[wr_addr][23:16] <= DINBDIN[23:16]; memp4[wr_addr][2] <= DINPBDINP[2]; end
         |        if (WEBWE[3]) begin mem32[wr_addr][31:24] <= DINBDIN[31:24]; memp4[wr_addr][3] <= DINPBDINP[3]; end
         |      end
         |    end
         |  end
         |
         |  assign DOUTADOUT     = dout_a_r;
         |  assign DOUTBDOUT     = dout_b_r;
         |  assign DOUTPADOUTP   = dout_pa_r;
         |  assign DOUTPBDOUTP   = dout_pb_r;
         |  assign CASDOUTA      = dout_a_r;
         |  assign CASDOUTB      = dout_b_r;
         |  assign CASDOUTPA     = dout_pa_r;
         |  assign CASDOUTPB     = dout_pb_r;
         |  assign CASOUTDBITERR = 1'b0;
         |  assign CASOUTSBITERR = 1'b0;
         |  assign DBITERR       = 1'b0;
         |  assign ECCPARITY     = 8'h00;
         |  assign RDADDRECC     = 9'h000;
         |  assign SBITERR       = 1'b0;
         |endmodule
         |
         |`endif // ZOOMIE_XILINX_PRIMS_V
         |""".stripMargin
end ZoomieXilinxPrims

/** Emits a race-free, directly runnable Zoomie waveform replay bundle (compatible with Verilator, ncsim/Xcelium, VCS,
  * and Icarus Verilog) using the untouched Vivado `target_funcsim.v` netlist + 100% physical FF & BRAM state injection.
  */
object ZoomieReplayEmitter:
  /** Escapes each segment of a Vivado hierarchical path (e.g. `dut/core/_GEN_4_reg[15]`) into valid SystemVerilog. */
  def toSvHierPath(targetInstName: String, relCellPath: String): String =
    SvSyntax.hierPath(targetInstName, relCellPath, sep = '/')

  /** Parses an indexed physical FF cell (`dut/core/_GEN_4_reg[15]`) into `(prefix, bitIdx)` without regexes. */
  private def splitRegBusCell(relCell: String): Option[(String, Int)] =
    BitSignalName.parse(relCell).flatMap { case (base, idx) =>
      if base.endsWith("_reg") && base.length > 4 then Some((base.dropRight(4), idx)) else None
    }

  def emit(
    outputDir:      os.Path,
    targetModule:   String,
    plan:           ZoomiePlan,
    t0Cells:        Map[String, Int],
    t0MemWords:     Vector[Long],
    t0Cycle:        Long,
    windowCycles:   Long,
    t1CellsOpt:     Option[Map[String, Int]] = None,
    targetInstName: String = "u_target",
    t0MemImages:    Map[Int, Vector[BigInt]] = Map.empty,
    ramToMemId:     Map[String, Int] = Map.empty,
    omMemDrains:    Vector[me.jiuyang.zaozi.fame.om.FameMemDrainRecord] = Vector.empty
  ): ZoomieReplayManifest =
    os.makeDir.all(outputDir)

    // 1. Write open-source UltraScale+ primitive simulation library
    os.write.over(outputDir / "zoomie_xilinx_prims.v", ZoomieXilinxPrims.verilog)

    // 2. Write race-free T0 state injection snippet (invoked on `posedge zoomie_load_pulse`)
    val initSb     = new StringBuilder
    initSb.append("// Auto-generated by Zaozi ZoomieReplayEmitter (zero-PPA-overhead post-impl replay)\n")
    initSb.append(
      s"// Target = $targetModule, T0 = $t0Cycle, physical FFs = ${plan.ffBindings.size}/${plan.totalFfCells}\n"
    )
    initSb.append("always @(posedge zoomie_load_pulse) begin : zoomie_t0_inject\n")
    for b <- plan.ffBindings.sortBy(_.relCell) do
      val bit  = t0Cells.getOrElse(b.relCell, 0)
      val hier = toSvHierPath(targetInstName, b.relCell)
      initSb.append(s"  $hier.Q = 1'b$bit;\n")
    // Restore each BRAM (`RAMB18E2` / `RAMB36E2`) by explicit `FameMemDrain` ID (`ramToMemId` / `omMemDrains`),
    // never blindly broadcasting `mem_0` across distinct BRAMs!
    val sortedRams = plan.ramCells.sortBy(_.relCell)
    if sortedRams.size > 1 && t0MemImages.isEmpty && t0MemWords.nonEmpty then
      throw new IllegalArgumentException(
        s"ZoomieReplayEmitter: plan has ${sortedRams.size} BRAM cells (${sortedRams.map(_.relCell).mkString(", ")}); " +
          "pass per-memory images via t0MemImages instead of a single t0MemWords vector"
      )
    def resolveMemDrainId(ram: ZoomiePhysicalCell, fallbackIdx: Int): Int =
      ramToMemId.get(ram.relCell).getOrElse {
        if omMemDrains.nonEmpty then
          val relSegs = ram.relCell.split('/').filter(_.nonEmpty).toVector
          // Prefer exact (instancePath suffix + memName) match, then unique memName segment match
          val matches = omMemDrains.filter { m =>
            val instSegs = m.instancePath.split('.').filter(_.nonEmpty).drop(1).toVector
            val hasName  = relSegs.exists(s => s == m.memName || s.startsWith(s"${m.memName}_"))
            val hasInst  = instSegs.isEmpty || instSegs.forall(iseg => relSegs.contains(iseg))
            hasName && hasInst
          }
          if matches.size == 1 then matches.head.id
          else
            val byName = omMemDrains.filter(m => relSegs.exists(s => s == m.memName || s.startsWith(s"${m.memName}_")))
            if byName.size == 1 then byName.head.id
            else fallbackIdx
        else fallbackIdx
      }
    for (ram, ramIdx) <- sortedRams.zipWithIndex do
      val memDrainId = resolveMemDrainId(ram, ramIdx)
      val hier       = toSvHierPath(targetInstName, ram.relCell)
      val maxDepth   = if ram.refName.startsWith("RAMB36") then 1024 else 512
      val words      =
        if t0MemImages.nonEmpty then t0MemImages.getOrElse(memDrainId, Vector.empty)
        else t0MemWords.map(w => BigInt(w & 0xffffffffL))
      require(
        words.size <= maxDepth,
        s"ZoomieReplayEmitter: memory image $memDrainId (cell '${ram.relCell}') has ${words.size} words exceeding ${ram.refName} depth $maxDepth"
      )
      val mirrorHalf = maxDepth == 512 && words.size <= 256
      val mask32     = BigInt("ffffffff", 16)
      for (w, addr) <- words.zipWithIndex do
        val w32 = (w & mask32).toLong
        val p4  = ((w >> 32) & 0xf).toInt
        if w32 != 0L then
          initSb.append(f"  $hier.mem32[$addr] = 32'h$w32%08x;\n")
          if mirrorHalf && addr < 256 then initSb.append(f"  $hier.mem32[${addr + 256}] = 32'h$w32%08x;\n")
        if p4 != 0 then
          initSb.append(f"  $hier.memp4[$addr] = 4'h$p4%x;\n")
          if mirrorHalf && addr < 256 then initSb.append(f"  $hier.memp4[${addr + 256}] = 4'h$p4%x;\n")
    initSb.append("end\n")
    os.write.over(outputDir / "zoomie_init_state.sv", initSb.toString())

    // 3. Write RTL-style bus watch aliases so waveform viewers show clean multi-bit registers (PC, GPRs, etc.)
    val busGroups = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[(Int, String)]]
    for b <- plan.ffBindings do
      splitRegBusCell(b.relCell).foreach { case (prefix, idx) =>
        busGroups.getOrElseUpdate(prefix, mutable.ArrayBuffer.empty) += ((idx, b.relCell))
      }

    val aliasSb        = new StringBuilder
    aliasSb.append("// Auto-generated RTL-named waveform watch buses reconstructed from physical post-impl FFs\n")
    val usedWatchNames = mutable.HashSet.empty[String]
    for (prefix, bits) <- busGroups do
      val maxBit = bits.map(_._1).max
      if maxBit > 0 && maxBit <= 63 && bits.size >= 4 then
        val baseName = "watch_" + SvSyntax.sanitizeIdent(prefix)
        var safeName = baseName
        var suffix   = 1
        while !usedWatchNames.add(safeName) do
          safeName = s"${baseName}_$suffix"
          suffix += 1
        val byIdx    = bits.toMap
        aliasSb.append(s"wire [$maxBit:0] $safeName;\n")
        for bit <- 0 to maxBit do
          byIdx.get(bit) match
            case Some(rel) =>
              val hier = toSvHierPath(targetInstName, rel)
              aliasSb.append(s"assign $safeName[$bit] = $hier.Q;\n")
            case None      =>
              aliasSb.append(s"assign $safeName[$bit] = 1'b0;\n")
    os.write.over(outputDir / "zoomie_rtl_aliases.sv", aliasSb.toString())

    // 4. Write T1 golden verification checker (compares 100% of physical FFs at T0+W against 2nd ICAPE3 snapshot!)
    val verSb = new StringBuilder
    verSb.append(
      "// Auto-generated Zoomie T1 Golden State Checker (compares 100% of simulated FFs vs 2nd VU13P ICAPE3 snapshot)\n"
    )
    verSb.append("always @(posedge zoomie_verify_pulse) begin : zoomie_t1_verify\n")
    verSb.append("  zoomie_t1_checked    = 32'd0;\n")
    verSb.append("  zoomie_t1_mismatches = 32'd0;\n")
    t1CellsOpt.foreach { t1Cells =>
      for b <- plan.ffBindings.sortBy(_.relCell) do
        val exp  = t1Cells.getOrElse(b.relCell, 0)
        val hier = toSvHierPath(targetInstName, b.relCell)
        verSb.append("  zoomie_t1_checked = zoomie_t1_checked + 32'd1;\n")
        verSb.append(s"  if ($hier.Q !== 1'b$exp) begin\n")
        verSb.append("    zoomie_t1_mismatches = zoomie_t1_mismatches + 32'd1;\n")
        verSb.append(
          s"""    if (zoomie_t1_mismatches <= 32'd24) $$display("[ZOOMIE T1 MISMATCH] ${b.relCell} (${b.loc}/${b.bel}): sim=%b hw_icap=%b", $hier.Q, 1'b$exp);\n"""
        )
        verSb.append("  end\n")
    }
    verSb.append("end\n")
    os.write.over(outputDir / "zoomie_verify_t1.sv", verSb.toString())

    // 5. Write manifest
    val manifest = ZoomieReplayManifest(
      targetModule = targetModule,
      t0Cycle = t0Cycle,
      windowCycles = windowCycles,
      totalFfCells = plan.totalFfCells,
      matchedFfCells = plan.matchedFfCells,
      ramCellCount = plan.ramCells.size,
      farFrameCount = plan.farFrames.size,
      hasT1Verify = t1CellsOpt.isDefined
    )
    os.write.over(outputDir / "zoomie_manifest.json", write(manifest, indent = 2) + "\n")
    manifest
end ZoomieReplayEmitter
