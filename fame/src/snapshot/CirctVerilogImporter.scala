// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, ModuleApi as MlirModuleApi, given}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}

import java.lang.foreign.Arena

/** Imports any Vivado `write_verilog -mode funcsim` post-implementation netlist via CIRCT's native Slang-based Verilog
  * importer (`circt-verilog --ir-hw`) paired with lightweight behavioral FPGA primitive models (`GND`, `VCC`,
  * `LUT1..6`, `MUXF7`, `MUXF8`, `CARRY8`, `FDRE`, `FDSE`, `FDCE`, `FDPE`, `SRL16E`, `SRLC32E`, `RAMB18E2`, `RAMB36E2`),
  * then extracts a [[BooleanTransitionSystem]] using the exact same [[CirctHwIrExtractor]] used for Zaozi RTL!
  */
object CirctVerilogImporter:
  /** Behavioral Verilog models for UltraScale+ primitives consumed by `circt-verilog --ir-hw`. */
  val circtBehavioralPrimsVerilog: String =
    """`timescale 1 ps / 1 ps
      |module GND (output G); assign G = 1'b0; endmodule
      |module VCC (output P); assign P = 1'b1; endmodule
      |module LUT1 #(parameter [1:0] INIT = 2'h0) (output O, input I0); assign O = INIT[I0]; endmodule
      |module LUT2 #(parameter [3:0] INIT = 4'h0) (output O, input I0, input I1); assign O = INIT[{I1, I0}]; endmodule
      |module LUT3 #(parameter [7:0] INIT = 8'h0) (output O, input I0, input I1, input I2); assign O = INIT[{I2, I1, I0}]; endmodule
      |module LUT4 #(parameter [15:0] INIT = 16'h0) (output O, input I0, input I1, input I2, input I3); assign O = INIT[{I3, I2, I1, I0}]; endmodule
      |module LUT5 #(parameter [31:0] INIT = 32'h0) (output O, input I0, input I1, input I2, input I3, input I4); assign O = INIT[{I4, I3, I2, I1, I0}]; endmodule
      |module LUT6 #(parameter [63:0] INIT = 64'h0) (output O, input I0, input I1, input I2, input I3, input I4, input I5); assign O = INIT[{I5, I4, I3, I2, I1, I0}]; endmodule
      |module MUXF7 (output O, input I0, input I1, input S); assign O = S ? I1 : I0; endmodule
      |module MUXF8 (output O, input I0, input I1, input S); assign O = S ? I1 : I0; endmodule
      |module CARRY8 #(parameter CARRY_TYPE = "SINGLE_CY8") (
      |  output [7:0] CO, output [7:0] O, input CI, input CI_TOP, input [7:0] DI, input [7:0] S
      |);
      |  wire c0 = CI;
      |  assign O[0] = S[0] ^ c0;    assign CO[0] = S[0] ? c0 : DI[0];
      |  assign O[1] = S[1] ^ CO[0]; assign CO[1] = S[1] ? CO[0] : DI[1];
      |  assign O[2] = S[2] ^ CO[1]; assign CO[2] = S[2] ? CO[1] : DI[2];
      |  assign O[3] = S[3] ^ CO[2]; assign CO[3] = S[3] ? CO[2] : DI[3];
      |  wire c4 = (CARRY_TYPE == "DUAL_CY4") ? CI_TOP : CO[3];
      |  assign O[4] = S[4] ^ c4;    assign CO[4] = S[4] ? c4 : DI[4];
      |  assign O[5] = S[5] ^ CO[4]; assign CO[5] = S[5] ? CO[4] : DI[5];
      |  assign O[6] = S[6] ^ CO[5]; assign CO[6] = S[6] ? CO[5] : DI[6];
      |  assign O[7] = S[7] ^ CO[6]; assign CO[7] = S[7] ? CO[6] : DI[7];
      |endmodule
      |module FDRE #(
      |  parameter [0:0] INIT = 1'b0, parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0, parameter [0:0] IS_R_INVERTED = 1'b0
      |) (output reg Q, input C, input CE, input D, input R);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire r_i   = R ^ IS_R_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (r_i) Q <= 1'b0;
      |    else if (CE) Q <= d_i;
      |  end
      |endmodule
      |module FDSE #(
      |  parameter [0:0] INIT = 1'b1, parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0, parameter [0:0] IS_S_INVERTED = 1'b0
      |) (output reg Q, input C, input CE, input D, input S);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire s_i   = S ^ IS_S_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (s_i) Q <= 1'b1;
      |    else if (CE) Q <= d_i;
      |  end
      |endmodule
      |module FDCE #(
      |  parameter [0:0] INIT = 1'b0, parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0, parameter [0:0] IS_CLR_INVERTED = 1'b0
      |) (output reg Q, input C, input CE, input CLR, input D);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire clr_i = CLR ^ IS_CLR_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (clr_i) Q <= 1'b0;
      |    else if (CE) Q <= d_i;
      |  end
      |endmodule
      |module FDPE #(
      |  parameter [0:0] INIT = 1'b1, parameter [0:0] IS_C_INVERTED = 1'b0,
      |  parameter [0:0] IS_D_INVERTED = 1'b0, parameter [0:0] IS_PRE_INVERTED = 1'b0
      |) (output reg Q, input C, input CE, input D, input PRE);
      |  wire clk_i = C ^ IS_C_INVERTED;
      |  wire d_i   = D ^ IS_D_INVERTED;
      |  wire pre_i = PRE ^ IS_PRE_INVERTED;
      |  always @(posedge clk_i) begin
      |    if (pre_i) Q <= 1'b1;
      |    else if (CE) Q <= d_i;
      |  end
      |endmodule
      |module SRL16E #(parameter [15:0] INIT = 16'h0, parameter [0:0] IS_CLK_INVERTED = 1'b0) (
      |  output Q, input A0, input A1, input A2, input A3, input CE, input CLK, input D
      |);
      |  reg [15:0] sr;
      |  wire clk_i = CLK ^ IS_CLK_INVERTED;
      |  always @(posedge clk_i) if (CE) sr <= {sr[14:0], D};
      |  assign Q = sr[{A3, A2, A1, A0}];
      |endmodule
      |module SRLC32E #(parameter [31:0] INIT = 32'h0, parameter [0:0] IS_CLK_INVERTED = 1'b0) (
      |  output Q, output Q31, input [4:0] A, input CE, input CLK, input D
      |);
      |  reg [31:0] sr;
      |  wire clk_i = CLK ^ IS_CLK_INVERTED;
      |  always @(posedge clk_i) if (CE) sr <= {sr[30:0], D};
      |  assign Q   = sr[A];
      |  assign Q31 = sr[31];
      |endmodule
      |module RAMB18E2 #(
      |  parameter CASCADE_ORDER_A = "NONE", parameter CASCADE_ORDER_B = "NONE", parameter CLOCK_DOMAINS = "INDEPENDENT",
      |  parameter integer DOA_REG = 0, parameter integer DOB_REG = 0, parameter ENADDRENA = "FALSE", parameter ENADDRENB = "FALSE",
      |  parameter [255:0] INITP_00 = 0, parameter [255:0] INITP_01 = 0, parameter [255:0] INITP_02 = 0, parameter [255:0] INITP_03 = 0,
      |  parameter [255:0] INITP_04 = 0, parameter [255:0] INITP_05 = 0, parameter [255:0] INITP_06 = 0, parameter [255:0] INITP_07 = 0,
      |  parameter [255:0] INIT_00 = 0, parameter [255:0] INIT_01 = 0, parameter [255:0] INIT_02 = 0, parameter [255:0] INIT_03 = 0,
      |  parameter [255:0] INIT_04 = 0, parameter [255:0] INIT_05 = 0, parameter [255:0] INIT_06 = 0, parameter [255:0] INIT_07 = 0,
      |  parameter [255:0] INIT_08 = 0, parameter [255:0] INIT_09 = 0, parameter [255:0] INIT_0A = 0, parameter [255:0] INIT_0B = 0,
      |  parameter [255:0] INIT_0C = 0, parameter [255:0] INIT_0D = 0, parameter [255:0] INIT_0E = 0, parameter [255:0] INIT_0F = 0,
      |  parameter [255:0] INIT_10 = 0, parameter [255:0] INIT_11 = 0, parameter [255:0] INIT_12 = 0, parameter [255:0] INIT_13 = 0,
      |  parameter [255:0] INIT_14 = 0, parameter [255:0] INIT_15 = 0, parameter [255:0] INIT_16 = 0, parameter [255:0] INIT_17 = 0,
      |  parameter [255:0] INIT_18 = 0, parameter [255:0] INIT_19 = 0, parameter [255:0] INIT_1A = 0, parameter [255:0] INIT_1B = 0,
      |  parameter [255:0] INIT_1C = 0, parameter [255:0] INIT_1D = 0, parameter [255:0] INIT_1E = 0, parameter [255:0] INIT_1F = 0,
      |  parameter [255:0] INIT_20 = 0, parameter [255:0] INIT_21 = 0, parameter [255:0] INIT_22 = 0, parameter [255:0] INIT_23 = 0,
      |  parameter [255:0] INIT_24 = 0, parameter [255:0] INIT_25 = 0, parameter [255:0] INIT_26 = 0, parameter [255:0] INIT_27 = 0,
      |  parameter [255:0] INIT_28 = 0, parameter [255:0] INIT_29 = 0, parameter [255:0] INIT_2A = 0, parameter [255:0] INIT_2B = 0,
      |  parameter [255:0] INIT_2C = 0, parameter [255:0] INIT_2D = 0, parameter [255:0] INIT_2E = 0, parameter [255:0] INIT_2F = 0,
      |  parameter [255:0] INIT_30 = 0, parameter [255:0] INIT_31 = 0, parameter [255:0] INIT_32 = 0, parameter [255:0] INIT_33 = 0,
      |  parameter [255:0] INIT_34 = 0, parameter [255:0] INIT_35 = 0, parameter [255:0] INIT_36 = 0, parameter [255:0] INIT_37 = 0,
      |  parameter [255:0] INIT_38 = 0, parameter [255:0] INIT_39 = 0, parameter [255:0] INIT_3A = 0, parameter [255:0] INIT_3B = 0,
      |  parameter [255:0] INIT_3C = 0, parameter [255:0] INIT_3D = 0, parameter [255:0] INIT_3E = 0, parameter [255:0] INIT_3F = 0,
      |  parameter [17:0] INIT_A = 0, parameter [17:0] INIT_B = 0, parameter INIT_FILE = "NONE",
      |  parameter RDADDRCHANGEA = "FALSE", parameter RDADDRCHANGEB = "FALSE",
      |  parameter integer READ_WIDTH_A = 36, parameter integer READ_WIDTH_B = 0,
      |  parameter RSTREG_PRIORITY_A = "RSTREG", parameter RSTREG_PRIORITY_B = "RSTREG",
      |  parameter SIM_COLLISION_CHECK = "ALL", parameter SLEEP_ASYNC = "FALSE",
      |  parameter [17:0] SRVAL_A = 0, parameter [17:0] SRVAL_B = 0,
      |  parameter WRITE_MODE_A = "READ_FIRST", parameter WRITE_MODE_B = "READ_FIRST",
      |  parameter integer WRITE_WIDTH_A = 0, parameter integer WRITE_WIDTH_B = 36
      |) (
      |  output [15:0] CASDOUTA, output [15:0] CASDOUTB, output [1:0] CASDOUTPA, output [1:0] CASDOUTPB,
      |  output [15:0] DOUTADOUT, output [15:0] DOUTBDOUT, output [1:0] DOUTPADOUTP, output [1:0] DOUTPBDOUTP,
      |  input [13:0] ADDRARDADDR, input [13:0] ADDRBWRADDR, input ADDRENA, input ADDRENB,
      |  input CASDIMUXA, input CASDIMUXB, input [15:0] CASDINA, input [15:0] CASDINB,
      |  input [1:0] CASDINPA, input [1:0] CASDINPB, input CASDOMUXA, input CASDOMUXB,
      |  input CASDOMUXEN_A, input CASDOMUXEN_B, input CASOREGIMUXA, input CASOREGIMUXB,
      |  input CASOREGIMUXEN_A, input CASOREGIMUXEN_B, input CLKARDCLK, input CLKBWRCLK,
      |  input [15:0] DINADIN, input [15:0] DINBDIN, input [1:0] DINPADINP, input [1:0] DINPBDINP,
      |  input ENARDEN, input ENBWREN, input REGCEAREGCE, input REGCEB,
      |  input RSTRAMARSTRAM, input RSTRAMB, input RSTREGARSTREG, input RSTREGB,
      |  input SLEEP, input [1:0] WEA, input [3:0] WEBWE
      |);
      |endmodule
      |""".stripMargin

  private val TopModRe = """(?m)^\s*module\s+([A-Za-z_][A-Za-z0-9_$]*)\b""".r

  private def detectFirstNonGlblModule(verilogText: String): String =
    TopModRe
      .findAllMatchIn(verilogText)
      .map(_.group(1))
      .find(_ != "glbl")
      .getOrElse(throw new IllegalArgumentException("CirctVerilogImporter: no non-glbl Verilog module found"))

  /** Imports `funcsimVerilog` via `circt-verilog --ir-hw` + behavioral FPGA primitives and extracts a
    * [[BooleanTransitionSystem]] using [[CirctHwIrExtractor]].
    */
  def importToTransitionSystem(
    funcsimVerilog:   String,
    topModuleOpt:     Option[String] = None,
    circtVerilogPath: Option[String] = None
  ): BooleanTransitionSystem =
    val topMod = topModuleOpt.getOrElse(detectFirstNonGlblModule(funcsimVerilog))
    val tmpDir = os.temp.dir(prefix = "zaozi-circt-import-")
    try
      val primsFile = tmpDir / "xilinx_prims.v"
      val netFile   = tmpDir / "target_funcsim.v"
      val mlirFile  = tmpDir / "target_funcsim.hw.mlir"
      os.write.over(primsFile, circtBehavioralPrimsVerilog)
      os.write.over(netFile, funcsimVerilog)

      val bin  = circtVerilogPath.filter(_.nonEmpty).getOrElse("circt-verilog")
      val proc = os
        .proc(bin, "--ir-hw", "--top", topMod, "-o", mlirFile.toString, primsFile.toString, netFile.toString)
        .call(check = false, mergeErrIntoOut = true)
      if proc.exitCode != 0 then
        throw new IllegalStateException(
          s"circt-verilog failed (exit ${proc.exitCode}) on top '$topMod':\n${proc.out.text()}"
        )

      val mlirText = os.read(mlirFile)
      val arena    = Arena.ofConfined()
      try
        given Arena   = arena
        given Context = summon[ContextApi].contextCreate
        firrtlDialectApi.loadDialect
        hwDialectApi.loadDialect
        svDialectApi.loadDialect
        // Populate CIRCT `comb` & `seq` dialects into this Context via Firtool's `lowFIRRTLToHW` pass execution
        val pmInit    = summon[PassManagerApi].passManagerCreate
        val optsInit  = summon[FirtoolApi].firtoolOptionsCreateDefault
        val emptyMod  = summon[MlirModuleApi].moduleCreateEmpty(me.jiuyang.zaozi.fame.ir.FirrtlIrUtils.unknownLoc)
        try
          pmInit.lowFIRRTLToHW(optsInit, "init.fir")
          pmInit.runOnOp(emptyMod.getOperation)
        finally
          emptyMod.destroy()
          pmInit.destroy()
          optsInit.destroy
        try
          val mlirMod = summon[MlirModuleApi].moduleCreateParse(mlirText)
          require(!mlirMod.getOperation.isNull, s"Failed to parse circt-verilog HW MLIR output for top '$topMod'")
          CirctHwIrExtractor.extract(mlirMod, topMod, fpgaCellStyle = true)
        finally summon[Context].destroy()
      finally arena.close()
    finally os.remove.all(tmpDir)
end CirctVerilogImporter
