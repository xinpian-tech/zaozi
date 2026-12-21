// SPDX-License-Identifier: Apache-2.0
// Syntheke + FireSim/Golden-Gate FAME-1 Host-Bridge Transport Adapter for Standalone DitDah32 RISC-V SoC (100 MHz)
// Configurable PCIe Gen3 x1/x2/x4/x8/x16 XDMA AXI-Stream H2C/C2H DMA (`DMA_DATA_WIDTH` = 64/128/256/512):
//   - ICAPE3 full-speed DMA writeback (WCFG) & readback (capture/static frames)
//   - Freeze-Mode FameMemDrain / FameMemRestore DMA (`DMA_DATA_WIDTH/64` x 64-bit words / beat)
//   - Syntheke DRAM / UART / Telemetry Slot bulk Flit DMA (`DMA_DATA_WIDTH/64` x 64-bit flits / beat)
module fame_ditdah32_bridge #(
  parameter integer PCIE_LANES     = 16,
  parameter integer DMA_DATA_WIDTH = 512,
  parameter integer FLIT_WIDTH     = 64
) (
  input  wire                        clk,
  input  wire                        rst_n,
  input  wire                        pcie_lnk_up,

  // AXI4-Lite Slave interface (32-bit control/status/doorbell only; BAR0 or optional JTAG-AXI)
  input  wire [15:0]                 s_axil_awaddr,
  input  wire                        s_axil_awvalid,
  output reg                         s_axil_awready,
  input  wire [31:0]                 s_axil_wdata,
  input  wire [3:0]                  s_axil_wstrb,
  input  wire                        s_axil_wvalid,
  output reg                         s_axil_wready,
  output reg  [1:0]                  s_axil_bresp,
  output reg                         s_axil_bvalid,
  input  wire                        s_axil_bready,
  input  wire [15:0]                 s_axil_araddr,
  input  wire                        s_axil_arvalid,
  output reg                         s_axil_arready,
  output reg  [31:0]                 s_axil_rdata,
  output reg  [1:0]                  s_axil_rresp,
  output reg                         s_axil_rvalid,
  input  wire                        s_axil_rready,

  // Configurable XDMA AXI-Stream H2C (Host -> FPGA DMA, 100 MHz host_clk)
  input  wire [DMA_DATA_WIDTH-1:0]   s_axis_h2c_tdata,
  input  wire [DMA_DATA_WIDTH/8-1:0] s_axis_h2c_tkeep,
  input  wire                        s_axis_h2c_tlast,
  input  wire                        s_axis_h2c_tvalid,
  output wire                        s_axis_h2c_tready,

  // Configurable XDMA AXI-Stream C2H (FPGA -> Host DMA, 100 MHz host_clk)
  output reg  [DMA_DATA_WIDTH-1:0]   m_axis_c2h_tdata,
  output reg  [DMA_DATA_WIDTH/8-1:0] m_axis_c2h_tkeep,
  output reg                         m_axis_c2h_tlast,
  output reg                         m_axis_c2h_tvalid,
  input  wire                        m_axis_c2h_tready
);
  localparam integer DMA_KEEP_WIDTH   = DMA_DATA_WIDTH / 8;
  localparam integer WORDS32_PER_BEAT = DMA_DATA_WIDTH / 32;
  localparam integer WORDS64_PER_BEAT = DMA_DATA_WIDTH / 64;
  localparam [3:0]   LAST_U32_IDX     = WORDS32_PER_BEAT - 1;
  localparam [2:0]   LAST_U64_IDX     = WORDS64_PER_BEAT - 1;

  // ---------------------------------------------------------------------------
  // Control & Status Registers
  // ---------------------------------------------------------------------------
  // CTRL (0x08):
  //   [0] host_reset_sw
  //   [1] target_reset_val
  //   [2] mem_drain_en
  //   [3] auto_drain_tel
  //   [4] pause_on_dram_tx  (FAME-1 host-bridge auto-pause whenever DitDah32 emits a DRAM request!)
  reg        host_reset_sw      = 1'b0;
  reg        target_reset_val   = 1'b0;
  reg        mem_drain_en_r     = 1'b0;
  reg        auto_drain_tel_r   = 1'b1;
  reg        pause_on_dram_tx_r = 1'b1;
  reg [31:0] step_rem           = 32'd0;
  reg [31:0] target_cycles      = 32'd0;
  reg [31:0] tel_total_beats    = 32'd0;

  reg        mem_drain_sel_r    = 1'b0;
  reg [7:0]  mem_drain_addr_r   = 8'd0;
  reg        mem_drain_word_r   = 1'b0;
  reg        mem_drain_we_r     = 1'b0;
  reg [63:0] mem_drain_wdata_r  = 64'd0;
  wire [63:0] mem_drain_data_w;

  // STARTUPE3.GSR resets soft FFs globally across the entire SLR (including xdma_0 in SLR1!).
  // Keep `fame_gsr_w` tied LOW by default; snapshot/checkpoint reset uses localized `target_reset_val`
  // unless explicitly opted into with `FAME_ALLOW_UNSAFE_GLOBAL_GSR` on an isolated SLR.
  reg  [5:0] gsr_arm_cnt = 6'd0;
  wire       fame_gsr_w;
  wire       fame_startup_eos_w;

`ifdef FAME_ALLOW_UNSAFE_GLOBAL_GSR
  wire gsr_shift_in = (gsr_arm_cnt >= 6'd1) && (gsr_arm_cnt <= 6'd4);
`ifdef SYNTHESIS
  (* DONT_TOUCH = "TRUE" *)
  SRL16E #(
    .INIT(16'h0000)
  ) u_gsr_stretch (
    .Q   (fame_gsr_w),
    .A0  (1'b1),
    .A1  (1'b1),
    .A2  (1'b1),
    .A3  (1'b0),
    .CE  (1'b1),
    .CLK (clk),
    .D   (gsr_shift_in)
  );
`else
  reg [7:0] gsr_srl_sim = 8'd0;
  always @(posedge clk) gsr_srl_sim <= {gsr_srl_sim[6:0], gsr_shift_in};
  assign fame_gsr_w = gsr_srl_sim[7];
`endif
`else
  assign fame_gsr_w = 1'b0;
`endif

  // ---------------------------------------------------------------------------
  // Syntheke Functional DRAM Bridge FIFOs (64-deep x 64-bit)
  // ---------------------------------------------------------------------------
  reg [63:0] dram_rx_mem [0:63];
  reg [6:0]  dram_rx_wptr, dram_rx_rptr;
  wire [6:0] dram_rx_cnt   = dram_rx_wptr - dram_rx_rptr;
  wire       dram_rx_empty = (dram_rx_cnt == 7'd0);
  wire       dram_rx_full  = (dram_rx_cnt == 7'd64);
  reg [31:0] dram_rx_lo_staging;

  reg [63:0] dram_tx_mem [0:63];
  reg [6:0]  dram_tx_wptr, dram_tx_rptr;
  wire [6:0] dram_tx_cnt   = dram_tx_wptr - dram_tx_rptr;
  wire       dram_tx_empty = (dram_tx_cnt == 7'd0);
  wire       dram_tx_full  = (dram_tx_cnt == 7'd64);

  // ---------------------------------------------------------------------------
  // Syntheke Functional UART Bridge FIFOs (64-deep x 64-bit)
  // ---------------------------------------------------------------------------
  reg [63:0] uart_rx_mem [0:63];
  reg [6:0]  uart_rx_wptr, uart_rx_rptr;
  wire [6:0] uart_rx_cnt   = uart_rx_wptr - uart_rx_rptr;
  wire       uart_rx_empty = (uart_rx_cnt == 7'd0);
  wire       uart_rx_full  = (uart_rx_cnt == 7'd64);

  reg [63:0] uart_tx_mem [0:63];
  reg [6:0]  uart_tx_wptr, uart_tx_rptr;
  wire [6:0] uart_tx_cnt   = uart_tx_wptr - uart_tx_rptr;
  wire       uart_tx_empty = (uart_tx_cnt == 7'd0);
  wire       uart_tx_full  = (uart_tx_cnt == 7'd64);

  // ---------------------------------------------------------------------------
  // Strictly Separated Telemetry Slot FIFO (512-deep x 64-bit)
  // ---------------------------------------------------------------------------
  reg [63:0] tel_mem [0:511];
  reg [9:0]  tel_wptr, tel_rptr;
  wire [9:0] tel_cnt   = tel_wptr - tel_rptr;
  wire       tel_empty = (tel_cnt == 10'd0);
  wire       tel_full  = (tel_cnt == 10'd512);

  // ---------------------------------------------------------------------------
  // UltraScale+ ICAPE3 Burst Sequencer (legacy AXI-Lite FIFO + direct 512-bit DMA)
  // ---------------------------------------------------------------------------
  reg [31:0] icap_wr_mem [0:511];
  reg [9:0]  icap_wr_wptr, icap_wr_rptr;
  wire [9:0] icap_wr_cnt = icap_wr_wptr - icap_wr_rptr;

  reg [31:0] icap_rd_mem [0:511];
  reg [9:0]  icap_rd_wptr, icap_rd_rptr;
  wire [9:0] icap_rd_cnt = icap_rd_wptr - icap_rd_rptr;

  localparam [2:0]
    ICAP_IDLE     = 3'd0,
    ICAP_WR_SETUP = 3'd1,
    ICAP_WR_RUN   = 3'd2,
    ICAP_RD_SETUP = 3'd3,
    ICAP_RD_RUN   = 3'd4,
    ICAP_DONE_GAP = 3'd5;

  reg [2:0]  icap_state;
  reg [9:0]  icap_rd_rem;
  reg [2:0]  icap_gap_cnt;
  reg        icap_csib_r;
  reg        icap_rdwrb_r;
  reg [31:0] icap_i_r;

  wire       icap_avail_w;
  wire [31:0] icap_o_w;
  wire       icap_prdone_w;
  wire       icap_prerror_w;

  // ---------------------------------------------------------------------------
  // 512-bit XDMA AXI-Stream H2C / C2H Direct DMA Engine
  // ---------------------------------------------------------------------------
  localparam [3:0]
    H2C_IDLE        = 4'd0,
    H2C_ICAP        = 4'd1,
    H2C_MEM_RESTORE = 4'd2,
    H2C_DRAM_RX     = 4'd3,
    H2C_UART_RX     = 4'd4;

  localparam [3:0]
    C2H_IDLE      = 4'd0,
    C2H_ICAP      = 4'd1,
    C2H_MEM_DRAIN = 4'd2,
    C2H_TEL_DRAIN = 4'd3,
    C2H_DRAM_TX   = 4'd4,
    C2H_UART_TX   = 4'd5;

  reg [3:0]                h2c_mode        = H2C_IDLE;
  reg [23:0]               h2c_rem         = 24'd0;
  reg [DMA_DATA_WIDTH-1:0] h2c_buf;
  reg                      h2c_buf_valid   = 1'b0;
  reg [3:0]                h2c_idx         = 4'd0;
  reg [1:0]                h2c_icap_phase  = 2'd0;
  reg [2:0]                h2c_icap_gap    = 3'd0;
  reg [7:0]                h2c_mem_addr    = 8'd0;
  reg [15:0]               h2c_beats_total = 16'd0;

  reg [3:0]                c2h_mode        = C2H_IDLE;
  reg [23:0]               c2h_rem         = 24'd0;
  reg [DMA_DATA_WIDTH-1:0] c2h_buf;
  reg [3:0]                c2h_idx         = 4'd0;
  reg [1:0]                c2h_icap_phase  = 2'd0;
  reg [2:0]                c2h_icap_gap    = 3'd0;
  reg [1:0]                c2h_mem_phase   = 2'd0;
  reg [7:0]                c2h_mem_addr    = 8'd0;
  reg [15:0]               c2h_beats_total = 16'd0;

  wire icap_dma_active = (h2c_mode == H2C_ICAP) || (c2h_mode == C2H_ICAP);
  wire icap_busy       = (icap_state != ICAP_IDLE) || icap_dma_active;

  assign s_axis_h2c_tready = (h2c_mode != H2C_IDLE) && !h2c_buf_valid && (h2c_rem != 24'd0);
  wire c2h_out_blocked = m_axis_c2h_tvalid && !m_axis_c2h_tready;

  // Exact partial-beat byte-enable helpers for parameterized AXI-Stream C2H DMA (`tkeep`)
  function automatic [DMA_KEEP_WIDTH-1:0] c2h_keep_u32(input [3:0] last_idx);
    c2h_keep_u32 = (last_idx == LAST_U32_IDX)
      ? {DMA_KEEP_WIDTH{1'b1}}
      : (({{(DMA_KEEP_WIDTH-1){1'b0}}, 1'b1} << (({2'b00, last_idx} + 6'd1) << 2)) - {{(DMA_KEEP_WIDTH-1){1'b0}}, 1'b1});
  endfunction

  function automatic [DMA_KEEP_WIDTH-1:0] c2h_keep_u64(input [2:0] last_idx);
    c2h_keep_u64 = (last_idx == LAST_U64_IDX)
      ? {DMA_KEEP_WIDTH{1'b1}}
      : (({{(DMA_KEEP_WIDTH-1){1'b0}}, 1'b1} << (({3'b000, last_idx} + 6'd1) << 3)) - {{(DMA_KEEP_WIDTH-1){1'b0}}, 1'b1});
  endfunction

  // ---------------------------------------------------------------------------
  // FAME-1 Target Island (`DitDah32FameTop`)
  // ---------------------------------------------------------------------------
  wire dram_tx_can_accept = !dram_tx_full;
  wire uart_tx_can_accept = !uart_tx_full;
  wire tel_can_accept     = !auto_drain_tel_r || !tel_full;
  wire dram_pause         = pause_on_dram_tx_r && !dram_tx_empty;
  wire clk_ch_valid       = (step_rem != 32'd0) && !mem_drain_en_r && !host_reset_sw && !dram_pause &&
                            dram_tx_can_accept && uart_tx_can_accept && tel_can_accept;
  wire clk_ch_ready;
  wire target_fire        = clk_ch_valid && clk_ch_ready;

  wire        dram_sink_ready_w;
  wire        uart_sink_ready_w;
  wire        reset_sink_ready_w;
  wire        dram_source_valid_w;
  wire        dram_tx_valid_w;
  wire [63:0] dram_tx_flit_w;
  wire        dram_rx_ready_w;
  wire        uart_source_valid_w;
  wire        uart_tx_valid_w;
  wire [63:0] uart_tx_flit_w;
  wire        uart_rx_ready_w;
  wire        tel_source_valid_w;
  wire        tel_valid_w;
  wire [63:0] tel_flit_w;

  wire        dram_rx_v_drv = !dram_rx_empty && !target_reset_val;
  wire [63:0] dram_rx_f_drv = dram_rx_mem[dram_rx_rptr[5:0]];
  wire        uart_rx_v_drv = !uart_rx_empty && !target_reset_val;
  wire [63:0] uart_rx_f_drv = uart_rx_mem[uart_rx_rptr[5:0]];

  DitDah32FameTop u_fame_wrap (
    .hostClock                      (clk),
    .hostReset                      (host_reset_sw || !rst_n),
    .clockChannel_sink_valid        (clk_ch_valid),
    .clockChannel_sink_ready        (clk_ch_ready),
    .dramRx_sink_valid              (1'b1),
    .dramRx_sink_ready              (dram_sink_ready_w),
    .dramRx_sink_bits_valid         (dram_rx_v_drv),
    .dramRx_sink_bits_ready         (dram_rx_ready_w),
    .dramRx_sink_bits_flit          (dram_rx_f_drv),
    .uartRx_sink_valid              (1'b1),
    .uartRx_sink_ready              (uart_sink_ready_w),
    .uartRx_sink_bits_valid         (uart_rx_v_drv),
    .uartRx_sink_bits_ready         (uart_rx_ready_w),
    .uartRx_sink_bits_flit          (uart_rx_f_drv),
    .reset_sink_valid               (1'b1),
    .reset_sink_ready               (reset_sink_ready_w),
    .reset_sink_bits                (target_reset_val),
    .dramTx_source_valid            (dram_source_valid_w),
    .dramTx_source_ready            (clk_ch_valid && dram_tx_can_accept),
    .dramTx_source_bits_valid       (dram_tx_valid_w),
    .dramTx_source_bits_ready       (dram_tx_can_accept),
    .dramTx_source_bits_flit        (dram_tx_flit_w),
    .uartTx_source_valid            (uart_source_valid_w),
    .uartTx_source_ready            (clk_ch_valid && uart_tx_can_accept),
    .uartTx_source_bits_valid       (uart_tx_valid_w),
    .uartTx_source_bits_ready       (uart_tx_can_accept),
    .uartTx_source_bits_flit        (uart_tx_flit_w),
    .telemetry_source_valid         (tel_source_valid_w),
    .telemetry_source_ready         (clk_ch_valid && tel_can_accept),
    .telemetry_source_bits_valid    (tel_valid_w),
    .telemetry_source_bits_ready    (tel_can_accept),
    .telemetry_source_bits_flit     (tel_flit_w),
    .telemetry_source_bits_token    (1'b1),
    .fame_mem_drain_en              (mem_drain_en_r),
    .fame_mem_drain_sel             (mem_drain_sel_r),
    .fame_mem_drain_addr            (mem_drain_addr_r),
    .fame_mem_drain_word            (mem_drain_word_r),
    .fame_mem_drain_we              (mem_drain_we_r),
    .fame_mem_drain_wdata           (mem_drain_wdata_r),
    .fame_mem_drain_data            (mem_drain_data_w),
    .fame_icap_csib                 (icap_csib_r),
    .fame_icap_i                    (icap_i_r),
    .fame_icap_rdwrb                (icap_rdwrb_r),
    .fame_icap_avail                (icap_avail_w),
    .fame_icap_o                    (icap_o_w),
    .fame_icap_prdone               (icap_prdone_w),
    .fame_icap_prerror              (icap_prerror_w),
    .fame_gsr                       (fame_gsr_w),
    .fame_startup_eos               (fame_startup_eos_w)
  );

  // ---------------------------------------------------------------------------
  // AXI4-Lite Register Map
  //   0x00 RO: MAGIC (0xFA4E_3201)
  //   0x04 RO: STATUS {21'd0, startup_eos, dram_pause, pcie_lnk_up, tel_empty, uart_tx_empty, dram_tx_empty, icap_prerror, icap_prdone, icap_avail, mem_drain_en, target_reset}
  //   0x08 RW: CTRL   {27'd0, pause_on_dram_tx, auto_drain_tel, mem_drain_en, target_reset, host_reset_sw}
  //   0x10 WO: STEP_CYCLES
  //   0x14 RW: TARGET_CYCLES
  //   0x18 RO: STEP_REM
  //   0x20 WO: DRAM_RX_LO (legacy MMIO)
  //   0x24 WO: DRAM_RX_HI (legacy MMIO)
  //   0x28 RO: DRAM_TX_LO (legacy MMIO)
  //   0x2C RO: DRAM_TX_HI (legacy MMIO)
  //   0x30 RO: DRAM_FIFO_COUNTS {9'd0, rx_cnt[6:0], 9'd0, tx_cnt[6:0]}
  //   0x34 WO: UART_RX_BYTE (legacy MMIO)
  //   0x38 RO: UART_TX_BYTE (legacy MMIO)
  //   0x3C RO: UART_FIFO_COUNTS {9'd0, rx_cnt[6:0], 9'd0, tx_cnt[6:0]}
  //   0x40 RO: TEL_FLIT_LO (legacy MMIO)
  //   0x44 RO: TEL_FLIT_HI (legacy MMIO)
  //   0x48 RO: TEL_FIFO_COUNT
  //   0x4C RO: TEL_TOTAL_BEATS
  //   0x50 RW: MEM_DRAIN_SEL
  //   0x54 RW: MEM_DRAIN_ADDR
  //   0x58 RW: MEM_DRAIN_WORD
  //   0x5C RO: MEM_DRAIN_DATA_LO
  //   0x60 RO: MEM_DRAIN_DATA_HI
  //   0x64 WO: MEM_DRAIN_WDATA_LO
  //   0x68 WO: MEM_DRAIN_WDATA_HI
  //   0x6C WO: MEM_DRAIN_WE
  //   0x80..0x94: Legacy AXI-Lite ICAPE3 FIFO registers
  //   0x98 WO: SNAPSHOT_GSR (key = 0x5A00_65A1)
  //   0xA0 WO: DMA_H2C_CMD {count[23:0], 4'd0, mode[3:0]}
  //   0xA4 WO: DMA_C2H_CMD {count[23:0], 4'd0, mode[3:0]}
  //   0xA8 RO: DMA_STATUS  {24'd0, c2h_mode[3:0], h2c_mode[3:0]}
  //   0xAC RO: DMA_STATS   {c2h_beats_total[15:0], h2c_beats_total[15:0]}
  // ---------------------------------------------------------------------------
  reg        aw_seen, w_seen;
  reg [15:0] aw_addr_lat;
  reg [31:0] w_data_lat;

  wire do_reg_wr = aw_seen && w_seen && !s_axil_bvalid;
  wire do_reg_rd = s_axil_arvalid && !s_axil_rvalid;

  wire [63:0] dram_tx_head = dram_tx_mem[dram_tx_rptr[5:0]];
  wire [63:0] uart_tx_head = uart_tx_mem[uart_tx_rptr[5:0]];
  wire [63:0] tel_head     = tel_mem[tel_rptr[8:0]];

  reg [DMA_DATA_WIDTH-1:0] c2h_next_beat;

  always @(posedge clk) begin
    if (!rst_n) begin
      host_reset_sw      <= 1'b0;
      target_reset_val   <= 1'b0;
      mem_drain_en_r     <= 1'b0;
      auto_drain_tel_r   <= 1'b1;
      pause_on_dram_tx_r <= 1'b1;
      step_rem           <= 32'd0;
      target_cycles      <= 32'd0;
      tel_total_beats    <= 32'd0;
      mem_drain_sel_r    <= 1'b0;
      mem_drain_addr_r   <= 8'd0;
      mem_drain_word_r   <= 1'b0;
      mem_drain_we_r     <= 1'b0;
      mem_drain_wdata_r  <= 64'd0;
      gsr_arm_cnt        <= 6'd0;

      dram_rx_wptr       <= 7'd0;
      dram_rx_rptr       <= 7'd0;
      dram_rx_lo_staging <= 32'd0;
      dram_tx_wptr       <= 7'd0;
      dram_tx_rptr       <= 7'd0;
      uart_rx_wptr       <= 7'd0;
      uart_rx_rptr       <= 7'd0;
      uart_tx_wptr       <= 7'd0;
      uart_tx_rptr       <= 7'd0;
      tel_wptr           <= 10'd0;
      tel_rptr           <= 10'd0;

      icap_wr_wptr       <= 10'd0;
      icap_wr_rptr       <= 10'd0;
      icap_rd_wptr       <= 10'd0;
      icap_rd_rptr       <= 10'd0;
      icap_state         <= ICAP_IDLE;
      icap_rd_rem        <= 10'd0;
      icap_gap_cnt       <= 3'd0;
      icap_csib_r        <= 1'b1;
      icap_rdwrb_r       <= 1'b0;
      icap_i_r           <= 32'd0;

      h2c_mode           <= H2C_IDLE;
      h2c_rem            <= 24'd0;
      h2c_buf            <= {DMA_DATA_WIDTH{1'b0}};
      h2c_buf_valid      <= 1'b0;
      h2c_idx            <= 4'd0;
      h2c_icap_phase     <= 2'd0;
      h2c_icap_gap       <= 3'd0;
      h2c_mem_addr       <= 8'd0;
      h2c_beats_total    <= 16'd0;

      c2h_mode           <= C2H_IDLE;
      c2h_rem            <= 24'd0;
      c2h_buf            <= {DMA_DATA_WIDTH{1'b0}};
      c2h_idx            <= 4'd0;
      c2h_icap_phase     <= 2'd0;
      c2h_icap_gap       <= 3'd0;
      c2h_mem_phase      <= 2'd0;
      c2h_mem_addr       <= 8'd0;
      c2h_beats_total    <= 16'd0;

      m_axis_c2h_tdata   <= {DMA_DATA_WIDTH{1'b0}};
      m_axis_c2h_tkeep   <= {DMA_KEEP_WIDTH{1'b0}};
      m_axis_c2h_tlast   <= 1'b0;
      m_axis_c2h_tvalid  <= 1'b0;

      aw_seen            <= 1'b0;
      w_seen             <= 1'b0;
      aw_addr_lat        <= 16'd0;
      w_data_lat         <= 32'd0;
      s_axil_awready     <= 1'b0;
      s_axil_wready      <= 1'b0;
      s_axil_bvalid      <= 1'b0;
      s_axil_bresp       <= 2'b00;
      s_axil_arready     <= 1'b0;
      s_axil_rvalid      <= 1'b0;
      s_axil_rdata       <= 32'd0;
      s_axil_rresp       <= 2'b00;
    end else begin
      // Auto-clear single-cycle Freeze-Mode memory write pulse & advance GSR arm counter
      mem_drain_we_r <= 1'b0;
      if (gsr_arm_cnt != 6'd0) begin
        gsr_arm_cnt <= gsr_arm_cnt - 6'd1;
      end

      // Clear C2H tvalid once handshake completes
      if (m_axis_c2h_tvalid && m_axis_c2h_tready) begin
        m_axis_c2h_tvalid <= 1'b0;
        m_axis_c2h_tlast  <= 1'b0;
      end

      // 1. FAME-1 Target Stepper & Syntheke Bridge / Telemetry Capture
      if (target_fire) begin
        step_rem      <= step_rem - 32'd1;
        target_cycles <= target_cycles + 32'd1;

        if (dram_rx_v_drv && dram_sink_ready_w && dram_rx_ready_w) begin
          dram_rx_rptr <= dram_rx_rptr + 7'd1;
        end
        if (dram_source_valid_w && dram_tx_valid_w && !dram_tx_full) begin
          dram_tx_mem[dram_tx_wptr[5:0]] <= dram_tx_flit_w;
          dram_tx_wptr                   <= dram_tx_wptr + 7'd1;
        end

        if (uart_rx_v_drv && uart_sink_ready_w && uart_rx_ready_w) begin
          uart_rx_rptr <= uart_rx_rptr + 7'd1;
        end
        if (uart_source_valid_w && uart_tx_valid_w && !uart_tx_full) begin
          uart_tx_mem[uart_tx_wptr[5:0]] <= uart_tx_flit_w;
          uart_tx_wptr                   <= uart_tx_wptr + 7'd1;
        end

        if (auto_drain_tel_r && tel_source_valid_w && tel_valid_w) begin
          tel_total_beats <= tel_total_beats + 32'd1;
          if (!tel_full) begin
            tel_mem[tel_wptr[8:0]] <= tel_flit_w;
            tel_wptr               <= tel_wptr + 10'd1;
          end
        end
      end

      // 2. 512-bit XDMA H2C Direct DMA Consumer (ICAPE3 / MemRestore / DRAM RX / UART RX)
      if (s_axis_h2c_tvalid && s_axis_h2c_tready) begin
        h2c_buf         <= s_axis_h2c_tdata;
        h2c_buf_valid   <= 1'b1;
        h2c_idx         <= 4'd0;
        h2c_beats_total <= h2c_beats_total + 16'd1;
      end

      case (h2c_mode)
        H2C_ICAP: begin
          case (h2c_icap_phase)
            2'd1: begin // SETUP gap (CSIB=1, RDWRB=0)
              icap_csib_r  <= 1'b1;
              icap_rdwrb_r <= 1'b0;
              if (h2c_icap_gap == 3'd0) h2c_icap_phase <= 2'd2;
              else                      h2c_icap_gap   <= h2c_icap_gap - 3'd1;
            end
            2'd2: begin // RUN: stream 16x 32-bit words per 512-bit beat straight into ICAPE3.I (respecting icap_avail_w)!
              icap_rdwrb_r <= 1'b0;
              if (icap_avail_w && h2c_buf_valid && h2c_rem != 24'd0) begin
                icap_csib_r <= 1'b0;
                icap_i_r    <= h2c_buf[h2c_idx * 32 +: 32];
                h2c_rem     <= h2c_rem - 24'd1;
                if (h2c_rem == 24'd1) begin
                  h2c_buf_valid  <= 1'b0;
                  h2c_icap_gap   <= 3'd3;
                  h2c_icap_phase <= 2'd3;
                end else if (h2c_idx == LAST_U32_IDX) begin
                  h2c_buf_valid <= 1'b0;
                  h2c_idx       <= 4'd0;
                end else begin
                  h2c_idx <= h2c_idx + 4'd1;
                end
              end else begin
                icap_csib_r <= 1'b1; // lossless pause while waiting for next H2C DMA beat
              end
            end
            2'd3: begin // DONE_GAP
              icap_csib_r  <= 1'b1;
              icap_rdwrb_r <= 1'b0;
              if (h2c_icap_gap == 3'd0) begin
                h2c_icap_phase <= 2'd0;
                h2c_mode       <= H2C_IDLE;
              end else begin
                h2c_icap_gap <= h2c_icap_gap - 3'd1;
              end
            end
            default: h2c_mode <= H2C_IDLE;
          endcase
        end

        H2C_MEM_RESTORE: begin
          if (h2c_buf_valid && h2c_rem != 24'd0) begin
            mem_drain_addr_r  <= h2c_mem_addr;
            mem_drain_wdata_r <= h2c_buf[h2c_idx[2:0] * 64 +: 64];
            mem_drain_we_r    <= mem_drain_en_r;
            h2c_mem_addr      <= h2c_mem_addr + 8'd1;
            h2c_rem           <= h2c_rem - 24'd1;
            if (h2c_rem == 24'd1) begin
              h2c_buf_valid <= 1'b0;
              h2c_mode      <= H2C_IDLE;
            end else if (h2c_idx[2:0] == LAST_U64_IDX) begin
              h2c_buf_valid <= 1'b0;
              h2c_idx       <= 4'd0;
            end else begin
              h2c_idx <= h2c_idx + 4'd1;
            end
          end
        end

        H2C_DRAM_RX: begin
          if (h2c_buf_valid && h2c_rem != 24'd0 && !dram_rx_full) begin
            dram_rx_mem[dram_rx_wptr[5:0]] <= h2c_buf[h2c_idx[2:0] * 64 +: 64];
            dram_rx_wptr                   <= dram_rx_wptr + 7'd1;
            h2c_rem                        <= h2c_rem - 24'd1;
            if (h2c_rem == 24'd1) begin
              h2c_buf_valid <= 1'b0;
              h2c_mode      <= H2C_IDLE;
            end else if (h2c_idx[2:0] == LAST_U64_IDX) begin
              h2c_buf_valid <= 1'b0;
              h2c_idx       <= 4'd0;
            end else begin
              h2c_idx <= h2c_idx + 4'd1;
            end
          end
        end

        H2C_UART_RX: begin
          if (h2c_buf_valid && h2c_rem != 24'd0 && !uart_rx_full) begin
            uart_rx_mem[uart_rx_wptr[5:0]] <= h2c_buf[h2c_idx[2:0] * 64 +: 64];
            uart_rx_wptr                   <= uart_rx_wptr + 7'd1;
            h2c_rem                        <= h2c_rem - 24'd1;
            if (h2c_rem == 24'd1) begin
              h2c_buf_valid <= 1'b0;
              h2c_mode      <= H2C_IDLE;
            end else if (h2c_idx[2:0] == LAST_U64_IDX) begin
              h2c_buf_valid <= 1'b0;
              h2c_idx       <= 4'd0;
            end else begin
              h2c_idx <= h2c_idx + 4'd1;
            end
          end
        end

        default: ;
      endcase

      // 3. 512-bit XDMA C2H Direct DMA Producer (ICAPE3 / MemDrain / Telemetry / DRAM TX / UART TX)
      case (c2h_mode)
        C2H_ICAP: begin
          case (c2h_icap_phase)
            2'd1: begin // SETUP gap (CSIB=1, RDWRB=1) then assert CSIB=0 1 cycle before RUN
              icap_rdwrb_r <= 1'b1;
              if (c2h_icap_gap == 3'd0) begin
                icap_csib_r    <= 1'b0;
                c2h_icap_phase <= 2'd2;
              end else begin
                icap_csib_r  <= 1'b1;
                c2h_icap_gap <= c2h_icap_gap - 3'd1;
              end
            end
            2'd2: begin // RUN: capture ICAPE3.O into 512-bit C2H beats (lossless CSIB pause on backpressure / !icap_avail_w)
              icap_rdwrb_r <= 1'b1;
              if (c2h_rem != 24'd0) begin
                if (icap_avail_w && !c2h_out_blocked) begin
                  if (!icap_csib_r) begin
                    c2h_next_beat = c2h_buf;
                    c2h_next_beat[c2h_idx * 32 +: 32] = icap_o_w;
                    c2h_rem <= c2h_rem - 24'd1;
                    if (c2h_rem == 24'd1 || c2h_idx == LAST_U32_IDX) begin
                      m_axis_c2h_tdata  <= c2h_next_beat;
                      m_axis_c2h_tkeep  <= c2h_keep_u32(c2h_idx);
                      m_axis_c2h_tlast  <= (c2h_rem == 24'd1);
                      m_axis_c2h_tvalid <= 1'b1;
                      c2h_beats_total   <= c2h_beats_total + 16'd1;
                      c2h_buf           <= {DMA_DATA_WIDTH{1'b0}};
                      c2h_idx           <= 4'd0;
                    end else begin
                      c2h_buf <= c2h_next_beat;
                      c2h_idx <= c2h_idx + 4'd1;
                    end
                    if (c2h_rem == 24'd1) begin
                      icap_csib_r    <= 1'b1;
                      c2h_icap_gap   <= 3'd3;
                      c2h_icap_phase <= 2'd3;
                    end else begin
                      icap_csib_r <= 1'b0;
                    end
                  end else begin
                    // Resuming from a CSIB=1 stall: re-assert CSIB=0 1 cycle before next sample
                    icap_csib_r <= 1'b0;
                  end
                end else begin
                  icap_csib_r <= 1'b1;
                end
              end else begin
                icap_csib_r    <= 1'b1;
                c2h_icap_gap   <= 3'd3;
                c2h_icap_phase <= 2'd3;
              end
            end
            2'd3: begin // DONE_GAP
              icap_csib_r <= 1'b1;
              if (c2h_icap_gap == 3'd0) begin
                icap_rdwrb_r   <= 1'b0;
                c2h_icap_phase <= 2'd0;
                c2h_mode       <= C2H_IDLE;
              end else begin
                c2h_icap_gap <= c2h_icap_gap - 3'd1;
              end
            end
            default: c2h_mode <= C2H_IDLE;
          endcase
        end

        C2H_MEM_DRAIN: begin
          case (c2h_mem_phase)
            2'd0: begin
              mem_drain_addr_r <= c2h_mem_addr;
              c2h_mem_phase    <= 2'd1;
            end
            2'd1: begin
              // RAMB36E2 latches mem_drain_addr_r on this clock edge
              c2h_mem_phase <= 2'd2;
            end
            2'd2: begin
              // mem_drain_data_w now holds the synchronous RAM read word for c2h_mem_addr
              if (!c2h_out_blocked) begin
                c2h_next_beat = c2h_buf;
                c2h_next_beat[c2h_idx[2:0] * 64 +: 64] = mem_drain_data_w;
                c2h_mem_addr <= c2h_mem_addr + 8'd1;
                c2h_rem      <= c2h_rem - 24'd1;
                if (c2h_rem == 24'd1 || c2h_idx[2:0] == LAST_U64_IDX) begin
                  m_axis_c2h_tdata  <= c2h_next_beat;
                  m_axis_c2h_tkeep  <= c2h_keep_u64(c2h_idx[2:0]);
                  m_axis_c2h_tlast  <= (c2h_rem == 24'd1);
                  m_axis_c2h_tvalid <= 1'b1;
                  c2h_beats_total   <= c2h_beats_total + 16'd1;
                  c2h_buf           <= {DMA_DATA_WIDTH{1'b0}};
                  c2h_idx           <= 4'd0;
                end else begin
                  c2h_buf <= c2h_next_beat;
                  c2h_idx <= c2h_idx + 4'd1;
                end
                if (c2h_rem == 24'd1) begin
                  c2h_mem_phase <= 2'd0;
                  c2h_mode      <= C2H_IDLE;
                end else begin
                  c2h_mem_phase <= 2'd0;
                end
              end
            end
            default: c2h_mem_phase <= 2'd0;
          endcase
        end

        C2H_TEL_DRAIN: begin
          if (!c2h_out_blocked && !tel_empty && c2h_rem != 24'd0) begin
            c2h_next_beat = c2h_buf;
            c2h_next_beat[c2h_idx[2:0] * 64 +: 64] = tel_head;
            tel_rptr <= tel_rptr + 10'd1;
            c2h_rem  <= c2h_rem - 24'd1;
            if (c2h_rem == 24'd1 || c2h_idx[2:0] == LAST_U64_IDX) begin
              m_axis_c2h_tdata  <= c2h_next_beat;
              m_axis_c2h_tkeep  <= c2h_keep_u64(c2h_idx[2:0]);
              m_axis_c2h_tlast  <= (c2h_rem == 24'd1);
              m_axis_c2h_tvalid <= 1'b1;
              c2h_beats_total   <= c2h_beats_total + 16'd1;
              c2h_buf           <= {DMA_DATA_WIDTH{1'b0}};
              c2h_idx           <= 4'd0;
            end else begin
              c2h_buf <= c2h_next_beat;
              c2h_idx <= c2h_idx + 4'd1;
            end
            if (c2h_rem == 24'd1) c2h_mode <= C2H_IDLE;
          end
        end

        C2H_DRAM_TX: begin
          if (!c2h_out_blocked && !dram_tx_empty && c2h_rem != 24'd0) begin
            c2h_next_beat = c2h_buf;
            c2h_next_beat[c2h_idx[2:0] * 64 +: 64] = dram_tx_head;
            dram_tx_rptr <= dram_tx_rptr + 7'd1;
            c2h_rem      <= c2h_rem - 24'd1;
            if (c2h_rem == 24'd1 || c2h_idx[2:0] == LAST_U64_IDX) begin
              m_axis_c2h_tdata  <= c2h_next_beat;
              m_axis_c2h_tkeep  <= c2h_keep_u64(c2h_idx[2:0]);
              m_axis_c2h_tlast  <= (c2h_rem == 24'd1);
              m_axis_c2h_tvalid <= 1'b1;
              c2h_beats_total   <= c2h_beats_total + 16'd1;
              c2h_buf           <= {DMA_DATA_WIDTH{1'b0}};
              c2h_idx           <= 4'd0;
            end else begin
              c2h_buf <= c2h_next_beat;
              c2h_idx <= c2h_idx + 4'd1;
            end
            if (c2h_rem == 24'd1) c2h_mode <= C2H_IDLE;
          end
        end

        C2H_UART_TX: begin
          if (!c2h_out_blocked && !uart_tx_empty && c2h_rem != 24'd0) begin
            c2h_next_beat = c2h_buf;
            c2h_next_beat[c2h_idx[2:0] * 64 +: 64] = uart_tx_head;
            uart_tx_rptr <= uart_tx_rptr + 7'd1;
            c2h_rem      <= c2h_rem - 24'd1;
            if (c2h_rem == 24'd1 || c2h_idx[2:0] == LAST_U64_IDX) begin
              m_axis_c2h_tdata  <= c2h_next_beat;
              m_axis_c2h_tkeep  <= c2h_keep_u64(c2h_idx[2:0]);
              m_axis_c2h_tlast  <= (c2h_rem == 24'd1);
              m_axis_c2h_tvalid <= 1'b1;
              c2h_beats_total   <= c2h_beats_total + 16'd1;
              c2h_buf           <= {DMA_DATA_WIDTH{1'b0}};
              c2h_idx           <= 4'd0;
            end else begin
              c2h_buf <= c2h_next_beat;
              c2h_idx <= c2h_idx + 4'd1;
            end
            if (c2h_rem == 24'd1) c2h_mode <= C2H_IDLE;
          end
        end

        default: ;
      endcase

      // 4. Legacy AXI-Lite ICAPE3 Sequencer (active only when DMA ICAP engine is idle)
      if (!icap_dma_active) begin
        case (icap_state)
          ICAP_IDLE: begin
            icap_csib_r  <= 1'b1;
            icap_rdwrb_r <= 1'b0;
          end
          ICAP_WR_SETUP: begin
            icap_csib_r  <= 1'b1;
            icap_rdwrb_r <= 1'b0;
            if (icap_gap_cnt == 3'd0) icap_state <= ICAP_WR_RUN;
            else                      icap_gap_cnt <= icap_gap_cnt - 3'd1;
          end
          ICAP_WR_RUN: begin
            if (icap_wr_cnt != 10'd0) begin
              if (icap_avail_w) begin
                icap_csib_r  <= 1'b0;
                icap_rdwrb_r <= 1'b0;
                icap_i_r     <= icap_wr_mem[icap_wr_rptr[8:0]];
                icap_wr_rptr <= icap_wr_rptr + 10'd1;
              end else begin
                icap_csib_r  <= 1'b1;
                icap_rdwrb_r <= 1'b0;
              end
            end else begin
              icap_csib_r  <= 1'b1;
              icap_gap_cnt <= 3'd3;
              icap_state   <= ICAP_DONE_GAP;
            end
          end
          ICAP_RD_SETUP: begin
            icap_csib_r  <= 1'b1;
            icap_rdwrb_r <= 1'b1;
            if (icap_gap_cnt == 3'd0) begin
              icap_csib_r <= 1'b0;
              icap_state  <= ICAP_RD_RUN;
            end else begin
              icap_gap_cnt <= icap_gap_cnt - 3'd1;
            end
          end
          ICAP_RD_RUN: begin
            icap_rdwrb_r <= 1'b1;
            if (icap_rd_rem != 10'd0) begin
              if (icap_avail_w) begin
                if (!icap_csib_r) begin
                  if (icap_rd_cnt < 10'd512) begin
                    icap_rd_mem[icap_rd_wptr[8:0]] <= icap_o_w;
                    icap_rd_wptr                   <= icap_rd_wptr + 10'd1;
                  end
                  icap_rd_rem <= icap_rd_rem - 10'd1;
                  if (icap_rd_rem == 10'd1) begin
                    icap_csib_r  <= 1'b1;
                    icap_gap_cnt <= 3'd3;
                    icap_state   <= ICAP_DONE_GAP;
                  end else begin
                    icap_csib_r <= 1'b0;
                  end
                end else begin
                  // Resuming from a `!icap_avail_w` CSIB=1 stall: re-assert CSIB=0 1 cycle before sampling `icap_o_w`
                  icap_csib_r <= 1'b0;
                end
              end else begin
                icap_csib_r <= 1'b1;
              end
            end else begin
              icap_csib_r  <= 1'b1;
              icap_gap_cnt <= 3'd3;
              icap_state   <= ICAP_DONE_GAP;
            end
          end
          ICAP_DONE_GAP: begin
            icap_csib_r <= 1'b1;
            if (icap_gap_cnt == 3'd0) begin
              icap_rdwrb_r <= 1'b0;
              icap_state   <= ICAP_IDLE;
            end else begin
              icap_gap_cnt <= icap_gap_cnt - 3'd1;
            end
          end
          default: icap_state <= ICAP_IDLE;
        endcase
      end

      // 5. AXI4-Lite Write Channel (Control / Status / DMA Doorbells)
      s_axil_awready <= 1'b0;
      s_axil_wready  <= 1'b0;
      if (s_axil_awvalid && !aw_seen && !s_axil_bvalid) begin
        s_axil_awready <= 1'b1;
        aw_seen        <= 1'b1;
        aw_addr_lat    <= s_axil_awaddr;
      end
      if (s_axil_wvalid && !w_seen && !s_axil_bvalid) begin
        s_axil_wready <= 1'b1;
        w_seen        <= 1'b1;
        w_data_lat    <= s_axil_wdata;
      end

      if (do_reg_wr) begin
        aw_seen       <= 1'b0;
        w_seen        <= 1'b0;
        s_axil_bvalid <= 1'b1;
        s_axil_bresp  <= 2'b00;
        case (aw_addr_lat[7:0])
          8'h08: begin
            host_reset_sw      <= w_data_lat[0];
            target_reset_val   <= w_data_lat[1];
            mem_drain_en_r     <= w_data_lat[2];
            auto_drain_tel_r   <= w_data_lat[3];
            pause_on_dram_tx_r <= w_data_lat[4];
            if (w_data_lat[0]) begin
              step_rem        <= 32'd0;
              target_cycles   <= 32'd0;
              tel_total_beats <= 32'd0;
              dram_rx_wptr    <= 7'd0;
              dram_rx_rptr    <= 7'd0;
              dram_tx_wptr    <= 7'd0;
              dram_tx_rptr    <= 7'd0;
              uart_rx_wptr    <= 7'd0;
              uart_rx_rptr    <= 7'd0;
              uart_tx_wptr    <= 7'd0;
              uart_tx_rptr    <= 7'd0;
              tel_wptr        <= 10'd0;
              tel_rptr        <= 10'd0;
              h2c_mode        <= H2C_IDLE;
              h2c_rem         <= 24'd0;
              h2c_buf_valid   <= 1'b0;
              h2c_icap_phase  <= 2'd0;
              c2h_mode        <= C2H_IDLE;
              c2h_rem         <= 24'd0;
              c2h_icap_phase  <= 2'd0;
              c2h_mem_phase   <= 2'd0;
            end
          end
          8'h10: step_rem <= w_data_lat;
          8'h14: target_cycles <= w_data_lat;
          8'h20: dram_rx_lo_staging <= w_data_lat;
          8'h24: begin
            if (!dram_rx_full) begin
              dram_rx_mem[dram_rx_wptr[5:0]] <= {w_data_lat, dram_rx_lo_staging};
              dram_rx_wptr                   <= dram_rx_wptr + 7'd1;
            end
          end
          8'h34: begin
            if (!uart_rx_full) begin
              uart_rx_mem[uart_rx_wptr[5:0]] <= {56'd0, w_data_lat[7:0]};
              uart_rx_wptr                   <= uart_rx_wptr + 7'd1;
            end
          end
          8'h50: mem_drain_sel_r          <= w_data_lat[0];
          8'h54: mem_drain_addr_r         <= w_data_lat[7:0];
          8'h58: mem_drain_word_r         <= w_data_lat[0];
          8'h64: mem_drain_wdata_r[31:0]  <= w_data_lat;
          8'h68: mem_drain_wdata_r[63:32] <= w_data_lat;
          8'h6C: mem_drain_we_r           <= mem_drain_en_r;
          8'h80: begin
            if (icap_wr_cnt < 10'd512) begin
              icap_wr_mem[icap_wr_wptr[8:0]] <= w_data_lat;
              icap_wr_wptr                   <= icap_wr_wptr + 10'd1;
            end
          end
          8'h84: begin
            if (!icap_busy) begin
              icap_gap_cnt <= 3'd2;
              icap_state   <= ICAP_WR_SETUP;
            end
          end
          8'h88: begin
            if (!icap_busy && w_data_lat[9:0] != 10'd0) begin
              icap_rd_rem  <= (w_data_lat[9:0] > 10'd512) ? 10'd512 : w_data_lat[9:0];
              icap_gap_cnt <= 3'd3;
              icap_state   <= ICAP_RD_SETUP;
            end
          end
          8'h94: begin
            if (!icap_busy) begin
              icap_wr_wptr <= 10'd0;
              icap_wr_rptr <= 10'd0;
              icap_rd_wptr <= 10'd0;
              icap_rd_rptr <= 10'd0;
            end
          end
          8'h98: begin
            // Safety-keyed (0x5A0065A1) 40 ns glitch-free SRL16E -> STARTUPE3.GSR snapshot restore pulse!
            if (w_data_lat == 32'h5A00_65A1 && step_rem == 32'd0 && !icap_busy && h2c_mode == H2C_IDLE && c2h_mode == C2H_IDLE) begin
              gsr_arm_cnt <= 6'd36;
            end
          end
          8'hA0: begin
            // DMA_H2C_CMD: {count[23:0], 4'd0, mode[3:0]}
            if (h2c_mode == H2C_IDLE && w_data_lat[31:8] != 24'd0) begin
              case (w_data_lat[3:0])
                H2C_ICAP: begin
                  if (!icap_busy) begin
                    h2c_mode       <= H2C_ICAP;
                    h2c_rem        <= w_data_lat[31:8];
                    h2c_buf_valid  <= 1'b0;
                    h2c_idx        <= 4'd0;
                    h2c_icap_gap   <= 3'd2;
                    h2c_icap_phase <= 2'd1;
                  end
                end
                H2C_MEM_RESTORE: begin
                  h2c_mode      <= H2C_MEM_RESTORE;
                  h2c_rem       <= w_data_lat[31:8];
                  h2c_buf_valid <= 1'b0;
                  h2c_idx       <= 4'd0;
                  h2c_mem_addr  <= mem_drain_addr_r;
                end
                H2C_DRAM_RX: begin
                  h2c_mode      <= H2C_DRAM_RX;
                  h2c_rem       <= w_data_lat[31:8];
                  h2c_buf_valid <= 1'b0;
                  h2c_idx       <= 4'd0;
                end
                H2C_UART_RX: begin
                  h2c_mode      <= H2C_UART_RX;
                  h2c_rem       <= w_data_lat[31:8];
                  h2c_buf_valid <= 1'b0;
                  h2c_idx       <= 4'd0;
                end
                default: ;
              endcase
            end
          end
          8'hA4: begin
            // DMA_C2H_CMD: {count[23:0], 4'd0, mode[3:0]}
            if (c2h_mode == C2H_IDLE && w_data_lat[31:8] != 24'd0) begin
              case (w_data_lat[3:0])
                C2H_ICAP: begin
                  if (!icap_busy) begin
                    c2h_mode       <= C2H_ICAP;
                    c2h_rem        <= w_data_lat[31:8];
                    c2h_buf        <= {DMA_DATA_WIDTH{1'b0}};
                    c2h_idx        <= 4'd0;
                    c2h_icap_gap   <= 3'd3;
                    c2h_icap_phase <= 2'd1;
                  end
                end
                C2H_MEM_DRAIN: begin
                  c2h_mode      <= C2H_MEM_DRAIN;
                  c2h_rem       <= w_data_lat[31:8];
                  c2h_buf       <= {DMA_DATA_WIDTH{1'b0}};
                  c2h_idx       <= 4'd0;
                  c2h_mem_phase <= 2'd0;
                  c2h_mem_addr  <= mem_drain_addr_r;
                end
                C2H_TEL_DRAIN: begin
                  c2h_mode <= C2H_TEL_DRAIN;
                  c2h_rem  <= w_data_lat[31:8];
                  c2h_buf  <= {DMA_DATA_WIDTH{1'b0}};
                  c2h_idx  <= 4'd0;
                end
                C2H_DRAM_TX: begin
                  c2h_mode <= C2H_DRAM_TX;
                  c2h_rem  <= w_data_lat[31:8];
                  c2h_buf  <= {DMA_DATA_WIDTH{1'b0}};
                  c2h_idx  <= 4'd0;
                end
                C2H_UART_TX: begin
                  c2h_mode <= C2H_UART_TX;
                  c2h_rem  <= w_data_lat[31:8];
                  c2h_buf  <= {DMA_DATA_WIDTH{1'b0}};
                  c2h_idx  <= 4'd0;
                end
                default: ;
              endcase
            end
          end
          default: ;
        endcase
      end else if (s_axil_bvalid && s_axil_bready) begin
        s_axil_bvalid <= 1'b0;
      end

      // 6. AXI4-Lite Read Channel
      s_axil_arready <= 1'b0;
      if (do_reg_rd) begin
        s_axil_arready <= 1'b1;
        s_axil_rvalid  <= 1'b1;
        s_axil_rresp   <= 2'b00;
        case (s_axil_araddr[7:0])
          8'h00: s_axil_rdata <= 32'hFA4E_3201;
          8'h04: s_axil_rdata <= {
            21'd0,
            fame_startup_eos_w,
            dram_pause,
            pcie_lnk_up,
            tel_empty,
            uart_tx_empty,
            dram_tx_empty,
            icap_prerror_w,
            icap_prdone_w,
            icap_avail_w,
            mem_drain_en_r,
            target_reset_val
          };
          8'h08: s_axil_rdata <= {27'd0, pause_on_dram_tx_r, auto_drain_tel_r, mem_drain_en_r, target_reset_val, host_reset_sw};
          8'h14: s_axil_rdata <= target_cycles;
          8'h18: s_axil_rdata <= step_rem;
          8'h28: s_axil_rdata <= dram_tx_head[31:0];
          8'h2C: begin
            s_axil_rdata <= dram_tx_head[63:32];
            if (!dram_tx_empty) dram_tx_rptr <= dram_tx_rptr + 7'd1;
          end
          8'h30: s_axil_rdata <= {9'd0, dram_rx_cnt, 9'd0, dram_tx_cnt};
          8'h38: begin
            s_axil_rdata <= {24'd0, uart_tx_head[7:0]};
            if (!uart_tx_empty) uart_tx_rptr <= uart_tx_rptr + 7'd1;
          end
          8'h3C: s_axil_rdata <= {9'd0, uart_rx_cnt, 9'd0, uart_tx_cnt};
          8'h40: s_axil_rdata <= tel_head[31:0];
          8'h44: begin
            s_axil_rdata <= tel_head[63:32];
            if (!tel_empty) tel_rptr <= tel_rptr + 10'd1;
          end
          8'h48: s_axil_rdata <= {22'd0, tel_cnt};
          8'h4C: s_axil_rdata <= tel_total_beats;
          8'h50: s_axil_rdata <= {31'd0, mem_drain_sel_r};
          8'h54: s_axil_rdata <= {24'd0, mem_drain_addr_r};
          8'h58: s_axil_rdata <= {31'd0, mem_drain_word_r};
          8'h5C: s_axil_rdata <= mem_drain_data_w[31:0];
          8'h60: s_axil_rdata <= mem_drain_data_w[63:32];
          8'h8C: begin
            s_axil_rdata <= icap_rd_mem[icap_rd_rptr[8:0]];
            if (icap_rd_cnt != 10'd0) icap_rd_rptr <= icap_rd_rptr + 10'd1;
          end
          8'h90: s_axil_rdata <= {6'd0, icap_rd_cnt, icap_wr_cnt, 2'd0, icap_busy, icap_prerror_w, icap_prdone_w, icap_avail_w};
          8'hA8: s_axil_rdata <= {24'd0, c2h_mode, h2c_mode};
          8'hAC: s_axil_rdata <= {c2h_beats_total, h2c_beats_total};
          8'hB0: s_axil_rdata <= {FLIT_WIDTH[7:0], DMA_DATA_WIDTH[15:0], PCIE_LANES[7:0]};
          default: s_axil_rdata <= 32'hDEAD_BEEF;
        endcase
      end else if (s_axil_rvalid && s_axil_rready) begin
        s_axil_rvalid <= 1'b0;
      end
    end
  end
endmodule
