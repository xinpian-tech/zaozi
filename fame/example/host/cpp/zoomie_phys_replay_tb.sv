// SPDX-License-Identifier: Apache-2.0
// Post-Implementation Vivado Physical Netlist (`target_funcsim.v`) Zoomie Replay Testbench Wrapper.
// Instantiates the UNTOUCHED Vivado funcsim netlist compiled with `zoomie_xilinx_prims.v`,
// injects ALL physical FFs + RAMB18E2 from real VU13P ICAPE3 + FameMemDrain (`zoomie_init_state.sv`),
// and verifies 100% of physical FFs at T1 (`zoomie_verify_t1.sv`).
module zoomie_phys_replay_tb (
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
  DitDah32FameTop_210637cf_fame1_target u_target (
    .clock                             (clock),
    .reset                             (reset),
    .dram_tx_valid                     (dram_tx_valid),
    .dram_tx_flit                      (dram_tx_flit),
    .dram_rx_valid                     (dram_rx_valid),
    .dram_rx_flit                      (dram_rx_flit),
    .uart_tx_valid                     (uart_tx_valid),
    .uart_tx_flit                      (uart_tx_flit),
    .uart_rx_valid                     (uart_rx_valid),
    .uart_rx_flit                      (uart_rx_flit),
    .telemetry_valid                   (telemetry_valid),
    .telemetry_ready                   (telemetry_ready),
    .telemetry_flit                    (telemetry_flit),
    .telemetry_token                   (telemetry_token),
    .fame_mem_drain_clk                (fame_mem_drain_clk),
    .fame_mem_drain_en                 (fame_mem_drain_en),
    .fame_mem_drain_sel                (fame_mem_drain_sel),
    .fame_mem_drain_addr               (fame_mem_drain_addr),
    .fame_mem_drain_word               (fame_mem_drain_word),
    .fame_mem_drain_we                 (1'b0),
    .fame_mem_drain_wdata              (64'd0),
    .fame_mem_drain_data               (fame_mem_drain_data),
    .target_reset_val_repN_alias       (reset),
    .mem_drain_en_r_repN_alias         (fame_mem_drain_en),
    .mem_drain_sel_r_reg_n_0_repN_alias(fame_mem_drain_sel)
  );

  // Inject T0 physical FPGA FF state + RAMB18E2 memory words from real VU13P ICAPE3 + FameMemDrain
  `include "zoomie_init_state.sv"

  // Expose RTL-friendly bus aliases in the VCD waveform
  `include "zoomie_rtl_aliases.sv"

  // Verify T1 = T0 + W against 2nd real VU13P ICAPE3 snapshot (all physical FFs)
  `include "zoomie_verify_t1.sv"
endmodule
