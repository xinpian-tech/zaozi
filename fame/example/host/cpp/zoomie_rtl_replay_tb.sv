// SPDX-License-Identifier: Apache-2.0
// Pre-Optimization Original Zaozi RTL Zoomie Replay Testbench Wrapper.
// Instantiates the UNTOUCHED original Zaozi RTL (`DitDah32FameTop_fame1_target`)
// and injects the Z3-aligned + BMC-inverted pre-opt RTL state at T0 (`rtl_init_state.sv`),
// plus SRAM contents (`mem_0.hex`), and verifies all live mapped RTL registers at T1 (`rtl_verify_t1.sv`).
module zoomie_rtl_replay_tb (
  input  logic        clock,
  input  logic        reset,
  input  logic        zoomie_load_pulse,
  input  logic        zoomie_verify_pulse,
  output logic        dram_tx_valid,
  output logic [63:0] dram_tx_flit,
  input  logic        dram_rx_valid,
  input  logic [63:0] dram_rx_flit,
  output logic        uart_tx_valid,
  output logic [63:0] uart_tx_flit,
  input  logic        uart_rx_valid,
  input  logic [63:0] uart_rx_flit,
  output logic        telemetry_valid,
  input  logic        telemetry_ready,
  output logic [63:0] telemetry_flit,
  input  logic        telemetry_token,
  input  logic        fame_mem_drain_clk,
  input  logic        fame_mem_drain_en,
  input  logic        fame_mem_drain_sel,
  input  logic [7:0]  fame_mem_drain_addr,
  input  logic        fame_mem_drain_word,
  output logic [63:0] fame_mem_drain_data,
  output logic [31:0] zoomie_t1_checked,
  output logic [31:0] zoomie_t1_mismatches
);
  DitDah32FameTop_fame1_target u_target (
    .clock               (clock),
    .reset               (reset),
    .dramTx_valid       (dram_tx_valid),
    .dramTx_ready       (1'b1),
    .dramTx_flit        (dram_tx_flit),
    .dramRx_valid       (dram_rx_valid),
    .dramRx_ready       (),
    .dramRx_flit        (dram_rx_flit),
    .uartTx_valid       (uart_tx_valid),
    .uartTx_ready       (1'b1),
    .uartTx_flit        (uart_tx_flit),
    .uartRx_valid       (uart_rx_valid),
    .uartRx_ready       (),
    .uartRx_flit        (uart_rx_flit),
    .telemetry_valid     (telemetry_valid),
    .telemetry_ready     (telemetry_ready),
    .telemetry_flit      (telemetry_flit),
    .telemetry_token     (telemetry_token),
    .fame_mem_drain_clk  (fame_mem_drain_clk),
    .fame_mem_drain_rst  (reset),
    .fame_mem_drain_en   (fame_mem_drain_en),
    .fame_mem_drain_sel  (fame_mem_drain_sel),
    .fame_mem_drain_addr (fame_mem_drain_addr),
    .fame_mem_drain_word (fame_mem_drain_word),
    .fame_mem_drain_we   (1'b0),
    .fame_mem_drain_wdata(64'd0),
    .fame_mem_drain_data (fame_mem_drain_data)
  );

  // Inject T0 inverted pre-optimization RTL FF state + FameMemDrain SRAM contents
  `include "rtl_init_state.sv"

  always @(posedge zoomie_load_pulse) begin : zoomie_sram_load
    $readmemh(`ZOOMIE_MEM0_HEX, u_target.dut.sram.scratchpad_ext.Memory);
  end

  // Verify T1 = T0 + W live mapped RTL state against 2nd real VU13P ICAPE3 snapshot
  `include "rtl_verify_t1.sv"
endmodule
