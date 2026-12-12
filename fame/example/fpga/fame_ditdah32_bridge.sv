// SPDX-License-Identifier: Apache-2.0
// Syntheke + FireSim/Golden-Gate FAME-1 Host-Bridge Transport Adapter for Standalone DitDah32 RISC-V SoC (100 MHz)
module fame_ditdah32_bridge (
  input  wire        clk,
  input  wire        rst_n,
  input  wire        pcie_lnk_up,

  // AXI4-Lite Slave interface (32-bit, driven by XDMA BAR0 or JTAG-AXI)
  input  wire [15:0] s_axil_awaddr,
  input  wire        s_axil_awvalid,
  output reg         s_axil_awready,
  input  wire [31:0] s_axil_wdata,
  input  wire [3:0]  s_axil_wstrb,
  input  wire        s_axil_wvalid,
  output reg         s_axil_wready,
  output reg  [1:0]  s_axil_bresp,
  output reg         s_axil_bvalid,
  input  wire        s_axil_bready,
  input  wire [15:0] s_axil_araddr,
  input  wire        s_axil_arvalid,
  output reg         s_axil_arready,
  output reg  [31:0] s_axil_rdata,
  output reg  [1:0]  s_axil_rresp,
  output reg         s_axil_rvalid,
  input  wire        s_axil_rready
);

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

  // SRL16E-based glitch-free 40 ns STARTUPE3.GSR pulse stretcher (SRL16E is immune to GSR!)
  reg  [5:0] gsr_arm_cnt = 6'd0;
  wire       gsr_shift_in = (gsr_arm_cnt >= 6'd1) && (gsr_arm_cnt <= 6'd4);
  wire       fame_gsr_w;
  wire       fame_startup_eos_w;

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

  // ---------------------------------------------------------------------------
  // Syntheke Functional DRAM Bridge FIFOs (32-deep x 64-bit)
  // ---------------------------------------------------------------------------
  reg [63:0] dram_rx_mem [0:31];
  reg [5:0]  dram_rx_wptr, dram_rx_rptr;
  wire [5:0] dram_rx_cnt   = dram_rx_wptr - dram_rx_rptr;
  wire       dram_rx_empty = (dram_rx_cnt == 6'd0);
  wire       dram_rx_full  = (dram_rx_cnt == 6'd32);
  reg [31:0] dram_rx_lo_staging;

  reg [63:0] dram_tx_mem [0:31];
  reg [5:0]  dram_tx_wptr, dram_tx_rptr;
  wire [5:0] dram_tx_cnt   = dram_tx_wptr - dram_tx_rptr;
  wire       dram_tx_empty = (dram_tx_cnt == 6'd0);
  wire       dram_tx_full  = (dram_tx_cnt == 6'd32);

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
  // UltraScale+ ICAPE3 Burst Sequencer (512-deep WR FIFO for full WCFG frames, 512-deep RD FIFO)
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
  wire       icap_busy = (icap_state != ICAP_IDLE);

  // ---------------------------------------------------------------------------
  // FAME-1 Target Island (`DitDah32FameTop_210637cf`)
  // ---------------------------------------------------------------------------
  wire dram_pause   = pause_on_dram_tx_r && !dram_tx_empty;
  wire clk_ch_valid = (step_rem != 32'd0) && !mem_drain_en_r && !host_reset_sw && !dram_pause;
  wire clk_ch_ready;
  wire target_fire  = clk_ch_valid && clk_ch_ready;

  wire        dram_sink_ready_w;
  wire        uart_sink_ready_w;
  wire        reset_sink_ready_w;
  wire        dram_source_valid_w;
  wire        dram_tx_valid_w;
  wire [63:0] dram_tx_flit_w;
  wire        uart_source_valid_w;
  wire        uart_tx_valid_w;
  wire [63:0] uart_tx_flit_w;
  wire        tel_source_valid_w;
  wire        tel_valid_w;
  wire [63:0] tel_flit_w;

  wire        dram_rx_v_drv = !dram_rx_empty && !target_reset_val;
  wire [63:0] dram_rx_f_drv = dram_rx_mem[dram_rx_rptr[4:0]];
  wire        uart_rx_v_drv = !uart_rx_empty && !target_reset_val;
  wire [63:0] uart_rx_f_drv = uart_rx_mem[uart_rx_rptr[5:0]];

  DitDah32FameTop_210637cf u_fame_wrap (
    .hostClock                      (clk),
    .hostReset                      (host_reset_sw || !rst_n),
    .clockChannel_sink_valid        (clk_ch_valid),
    .clockChannel_sink_ready        (clk_ch_ready),
    .dram_sink_valid                (1'b1),
    .dram_sink_ready                (dram_sink_ready_w),
    .dram_sink_bits_dram_rx_valid   (dram_rx_v_drv),
    .dram_sink_bits_dram_rx_flit    (dram_rx_f_drv),
    .uart_sink_valid                (1'b1),
    .uart_sink_ready                (uart_sink_ready_w),
    .uart_sink_bits_uart_rx_valid   (uart_rx_v_drv),
    .uart_sink_bits_uart_rx_flit    (uart_rx_f_drv),
    .reset_sink_valid               (1'b1),
    .reset_sink_ready               (reset_sink_ready_w),
    .reset_sink_bits                (target_reset_val),
    .dram_source_valid              (dram_source_valid_w),
    .dram_source_ready              (clk_ch_valid),
    .dram_source_bits_dram_tx_valid (dram_tx_valid_w),
    .dram_source_bits_dram_tx_flit  (dram_tx_flit_w),
    .uart_source_valid              (uart_source_valid_w),
    .uart_source_ready              (clk_ch_valid),
    .uart_source_bits_uart_tx_valid (uart_tx_valid_w),
    .uart_source_bits_uart_tx_flit  (uart_tx_flit_w),
    .telemetry_source_valid         (tel_source_valid_w),
    .telemetry_source_ready         (clk_ch_valid),
    .telemetry_source_bits_valid    (tel_valid_w),
    .telemetry_source_bits_ready    (1'b1),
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
  //   0x04 RO: STATUS {22'd0, dram_pause, pcie_lnk_up, tel_empty, uart_tx_empty, dram_tx_empty, icap_prerror, icap_prdone, icap_avail, mem_drain_en, target_reset}
  //   0x08 RW: CTRL   {27'd0, pause_on_dram_tx, auto_drain_tel, mem_drain_en, target_reset, host_reset_sw}
  //   0x10 WO: STEP_CYCLES
  //   0x14 RO: TARGET_CYCLES
  //   0x18 RO: STEP_REM
  //   0x20 WO: DRAM_RX_LO
  //   0x24 WO: DRAM_RX_HI (pushes 64-bit DRAM RX flit)
  //   0x28 RO: DRAM_TX_LO
  //   0x2C RO: DRAM_TX_HI (pops 64-bit DRAM TX flit)
  //   0x30 RO: DRAM_FIFO_COUNTS {16'd(rx_cnt), 16'd(tx_cnt)}
  //   0x34 WO: UART_RX_BYTE (pushes 8-bit UART RX byte)
  //   0x38 RO: UART_TX_BYTE (pops 8-bit UART TX byte)
  //   0x3C RO: UART_FIFO_COUNTS {16'd(rx_cnt), 16'd(tx_cnt)}
  //   0x40 RO: TEL_FLIT_LO
  //   0x44 RO: TEL_FLIT_HI (pops 64-bit compressed telemetry flit)
  //   0x48 RO: TEL_FIFO_COUNT
  //   0x4C RO: TEL_TOTAL_BEATS
  //   0x50 RW: MEM_DRAIN_SEL
  //   0x54 RW: MEM_DRAIN_ADDR
  //   0x58 RW: MEM_DRAIN_WORD
  //   0x5C RO: MEM_DRAIN_DATA_LO
  //   0x60 RO: MEM_DRAIN_DATA_HI
  //   0x80 WO: ICAP_WR_WORD
  //   0x84 WO: ICAP_EXEC_WR
  //   0x88 WO: ICAP_EXEC_RD (N words)
  //   0x8C RO: ICAP_RD_DATA
  //   0x90 RO: ICAP_STATUS
  //   0x94 WO: ICAP_FIFO_CLR
  // ---------------------------------------------------------------------------
  reg        aw_seen, w_seen;
  reg [15:0] aw_addr_lat;
  reg [31:0] w_data_lat;

  wire do_reg_wr = aw_seen && w_seen && !s_axil_bvalid;
  wire do_reg_rd = s_axil_arvalid && !s_axil_rvalid;

  wire [63:0] dram_tx_head = dram_tx_mem[dram_tx_rptr[4:0]];
  wire [63:0] uart_tx_head = uart_tx_mem[uart_tx_rptr[5:0]];
  wire [63:0] tel_head     = tel_mem[tel_rptr[8:0]];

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

      dram_rx_wptr       <= 6'd0;
      dram_rx_rptr       <= 6'd0;
      dram_rx_lo_staging <= 32'd0;
      dram_tx_wptr       <= 6'd0;
      dram_tx_rptr       <= 6'd0;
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
      // Auto-clear single-cycle Freeze-Mode memory write pulse & advance GSR pulse arm counter
      mem_drain_we_r <= 1'b0;
      if (gsr_arm_cnt != 6'd0) begin
        gsr_arm_cnt <= gsr_arm_cnt - 6'd1;
      end
      // 1. FAME-1 Target Stepper & Syntheke Bridge / Telemetry Capture
      if (target_fire) begin
        step_rem      <= step_rem - 32'd1;
        target_cycles <= target_cycles + 32'd1;

        if (dram_rx_v_drv && dram_sink_ready_w) begin
          dram_rx_rptr <= dram_rx_rptr + 6'd1;
        end
        if (dram_source_valid_w && dram_tx_valid_w && !dram_tx_full) begin
          dram_tx_mem[dram_tx_wptr[4:0]] <= dram_tx_flit_w;
          dram_tx_wptr                   <= dram_tx_wptr + 6'd1;
        end

        if (uart_rx_v_drv && uart_sink_ready_w) begin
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

      // 2. UltraScale+ ICAPE3 Burst Sequencer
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
            icap_csib_r  <= 1'b0;
            icap_rdwrb_r <= 1'b0;
            icap_i_r     <= icap_wr_mem[icap_wr_rptr[8:0]];
            icap_wr_rptr <= icap_wr_rptr + 10'd1;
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
            icap_csib_r <= 1'b0;
            if (icap_rd_cnt < 10'd512) begin
              icap_rd_mem[icap_rd_wptr[8:0]] <= icap_o_w;
              icap_rd_wptr                   <= icap_rd_wptr + 10'd1;
            end
            icap_rd_rem <= icap_rd_rem - 10'd1;
            if (icap_rd_rem == 10'd1) begin
              icap_csib_r  <= 1'b1;
              icap_gap_cnt <= 3'd3;
              icap_state   <= ICAP_DONE_GAP;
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

      // 3. AXI4-Lite Write Channel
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
              dram_rx_wptr    <= 6'd0;
              dram_rx_rptr    <= 6'd0;
              dram_tx_wptr    <= 6'd0;
              dram_tx_rptr    <= 6'd0;
              uart_rx_wptr    <= 7'd0;
              uart_rx_rptr    <= 7'd0;
              uart_tx_wptr    <= 7'd0;
              uart_tx_rptr    <= 7'd0;
              tel_wptr        <= 10'd0;
              tel_rptr        <= 10'd0;
            end
          end
          8'h10: step_rem <= w_data_lat;
          8'h14: target_cycles <= w_data_lat;
          8'h20: dram_rx_lo_staging <= w_data_lat;
          8'h24: begin
            if (!dram_rx_full) begin
              dram_rx_mem[dram_rx_wptr[4:0]] <= {w_data_lat, dram_rx_lo_staging};
              dram_rx_wptr                   <= dram_rx_wptr + 6'd1;
            end
          end
          8'h34: begin
            if (!uart_rx_full) begin
              uart_rx_mem[uart_rx_wptr[5:0]] <= {56'd0, w_data_lat[7:0]};
              uart_rx_wptr                   <= uart_rx_wptr + 7'd1;
            end
          end
          8'h50: mem_drain_sel_r        <= w_data_lat[0];
          8'h54: mem_drain_addr_r       <= w_data_lat[7:0];
          8'h58: mem_drain_word_r       <= w_data_lat[0];
          8'h64: mem_drain_wdata_r[31:0]  <= w_data_lat;
          8'h68: mem_drain_wdata_r[63:32] <= w_data_lat;
          8'h6C: mem_drain_we_r         <= mem_drain_en_r;
          8'h80: begin
            if (icap_wr_cnt < 10'd512) begin
              icap_wr_mem[icap_wr_wptr[8:0]] <= w_data_lat;
              icap_wr_wptr                   <= icap_wr_wptr + 10'd1;
            end
          end
          8'h84: begin
            if (icap_state == ICAP_IDLE) begin
              icap_gap_cnt <= 3'd2;
              icap_state   <= ICAP_WR_SETUP;
            end
          end
          8'h88: begin
            if (icap_state == ICAP_IDLE && w_data_lat[9:0] != 10'd0) begin
              icap_rd_rem  <= (w_data_lat[9:0] > 10'd512) ? 10'd512 : w_data_lat[9:0];
              icap_gap_cnt <= 3'd3;
              icap_state   <= ICAP_RD_SETUP;
            end
          end
          8'h94: begin
            if (icap_state == ICAP_IDLE) begin
              icap_wr_wptr <= 10'd0;
              icap_wr_rptr <= 10'd0;
              icap_rd_wptr <= 10'd0;
              icap_rd_rptr <= 10'd0;
            end
          end
          8'h98: begin
            // Safety-keyed (0x5A0065A1) 40 ns glitch-free SRL16E -> STARTUPE3.GSR snapshot restore pulse!
            if (w_data_lat == 32'h5A00_65A1 && step_rem == 32'd0 && icap_state == ICAP_IDLE) begin
              gsr_arm_cnt <= 6'd36;
            end
          end
          default: ;
        endcase
      end else if (s_axil_bvalid && s_axil_bready) begin
        s_axil_bvalid <= 1'b0;
      end

      // 4. AXI4-Lite Read Channel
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
            if (!dram_tx_empty) dram_tx_rptr <= dram_tx_rptr + 6'd1;
          end
          8'h30: s_axil_rdata <= {10'd0, dram_rx_cnt, 10'd0, dram_tx_cnt};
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
          8'h90: s_axil_rdata <= {6'd0, icap_rd_cnt, icap_wr_cnt[9:2], 4'd0, icap_busy, icap_prerror_w, icap_prdone_w, icap_avail_w};
          default: s_axil_rdata <= 32'hDEAD_BEEF;
        endcase
      end else if (s_axil_rvalid && s_axil_rready) begin
        s_axil_rvalid <= 1'b0;
      end
    end
  end
endmodule
