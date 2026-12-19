// SPDX-License-Identifier: Apache-2.0
// Candelabra XCVU13P-FHGB2104-2-E Top-Level for Standalone DitDah32 RISC-V Core
// Configurable PCIe Gen3 x1/x2/x4/x8/x16 XDMA AXI-Stream Transport + JTAG-AXI
module fame_ditdah32_top #(
  parameter integer PCIE_LANES     = 16,
  parameter integer DMA_DATA_WIDTH = 512
) (
  input  wire                  sys_clk100m_p,
  input  wire                  sys_clk100m_n,
  input  wire                  sys_rst_n,

  input  wire                  pcie_perstn,
  input  wire                  pcie_refclk_clk_p,
  input  wire                  pcie_refclk_clk_n,
  input  wire [PCIE_LANES-1:0] pcie_mgt_rxp,
  input  wire [PCIE_LANES-1:0] pcie_mgt_rxn,
  output wire [PCIE_LANES-1:0] pcie_mgt_txp,
  output wire [PCIE_LANES-1:0] pcie_mgt_txn
);
  localparam integer DMA_KEEP_WIDTH = DMA_DATA_WIDTH / 8;

  // 100 MHz Host Clock & Synchronized Reset (LMK03328 -> J28/J29, A30)
  wire sys_clk100m_ibuf;
  wire host_clk;

  IBUFDS u_sysclk_ibuf (.I(sys_clk100m_p), .IB(sys_clk100m_n), .O(sys_clk100m_ibuf));
  BUFG   u_sysclk_bufg (.I(sys_clk100m_ibuf), .O(host_clk));

  reg [3:0] rst_sync_r = 4'h0;
  always @(posedge host_clk or negedge sys_rst_n) begin
    if (!sys_rst_n) rst_sync_r <= 4'h0;
    else            rst_sync_r <= {rst_sync_r[2:0], 1'b1};
  end
  wire host_rst_n = rst_sync_r[3];

  // PCIe Reference Clock & PERSTN Buffer (SLR1: AP11/AP10, AR26)
  wire pcie_refclk_gt, pcie_refclk_div2, pcie_perstn_ibuf;

  IBUFDS_GTE4 #(
    .REFCLK_EN_TX_PATH  (1'b0),
    .REFCLK_HROW_CK_SEL (2'b00),
    .REFCLK_ICNTL_RX    (2'b00)
  ) u_pcie_refclk_ibuf (
    .I(pcie_refclk_clk_p), .IB(pcie_refclk_clk_n), .CEB(1'b0),
    .O(pcie_refclk_gt), .ODIV2(pcie_refclk_div2)
  );
  IBUF u_pcie_perstn_ibuf (.I(pcie_perstn), .O(pcie_perstn_ibuf));

  // Xilinx XDMA IP (PCIe Gen3 x16, PCIE40E4_X0Y1, AXI-Lite BAR0 + AXI-Stream loopback)
  wire        xdma_aclk, xdma_aresetn, xdma_lnk_up;
  wire [31:0] xdma_axil_awaddr, xdma_axil_wdata, xdma_axil_araddr, xdma_axil_rdata;
  wire [2:0]  xdma_axil_awprot, xdma_axil_arprot;
  wire [3:0]  xdma_axil_wstrb;
  wire [1:0]  xdma_axil_bresp, xdma_axil_rresp;
  wire        xdma_axil_awvalid, xdma_axil_awready, xdma_axil_wvalid, xdma_axil_wready;
  wire        xdma_axil_bvalid, xdma_axil_bready, xdma_axil_arvalid, xdma_axil_arready;
  wire        xdma_axil_rvalid, xdma_axil_rready;

  // Configurable XDMA H2C & C2H AXI-Stream Channels (DMA_DATA_WIDTH = 64/128/256/512 via async AXIS CDC)
  wire [DMA_DATA_WIDTH-1:0] xdma_h2c_tdata, xdma_c2h_tdata;
  wire [DMA_KEEP_WIDTH-1:0] xdma_h2c_tkeep, xdma_c2h_tkeep;
  wire                      xdma_h2c_tlast, xdma_h2c_tvalid, xdma_h2c_tready;
  wire                      xdma_c2h_tlast, xdma_c2h_tvalid, xdma_c2h_tready;

  wire [DMA_DATA_WIDTH-1:0] h_h2c_tdata, h_c2h_tdata;
  wire [DMA_KEEP_WIDTH-1:0] h_h2c_tkeep, h_c2h_tkeep;
  wire                      h_h2c_tlast, h_h2c_tvalid, h_h2c_tready;
  wire                      h_c2h_tlast, h_c2h_tvalid, h_c2h_tready;

  xdma_0 u_xdma (
    .sys_clk                  (pcie_refclk_div2),
    .sys_clk_gt               (pcie_refclk_gt),
    .sys_rst_n                (pcie_perstn_ibuf),
    .user_lnk_up              (xdma_lnk_up),
    .pci_exp_txp              (pcie_mgt_txp),
    .pci_exp_txn              (pcie_mgt_txn),
    .pci_exp_rxp              (pcie_mgt_rxp),
    .pci_exp_rxn              (pcie_mgt_rxn),
    .axi_aclk                 (xdma_aclk),
    .axi_aresetn              (xdma_aresetn),
    .usr_irq_req              (1'b0),
    .usr_irq_ack              (),
    .msi_enable               (),
    .msi_vector_width         (),
    .m_axil_awaddr            (xdma_axil_awaddr),
    .m_axil_awprot            (xdma_axil_awprot),
    .m_axil_awvalid           (xdma_axil_awvalid),
    .m_axil_awready           (xdma_axil_awready),
    .m_axil_wdata             (xdma_axil_wdata),
    .m_axil_wstrb             (xdma_axil_wstrb),
    .m_axil_wvalid            (xdma_axil_wvalid),
    .m_axil_wready            (xdma_axil_wready),
    .m_axil_bvalid            (xdma_axil_bvalid),
    .m_axil_bresp             (xdma_axil_bresp),
    .m_axil_bready            (xdma_axil_bready),
    .m_axil_araddr            (xdma_axil_araddr),
    .m_axil_arprot            (xdma_axil_arprot),
    .m_axil_arvalid           (xdma_axil_arvalid),
    .m_axil_arready           (xdma_axil_arready),
    .m_axil_rdata             (xdma_axil_rdata),
    .m_axil_rresp             (xdma_axil_rresp),
    .m_axil_rvalid            (xdma_axil_rvalid),
    .m_axil_rready            (xdma_axil_rready),
    .cfg_mgmt_addr            (19'd0),
    .cfg_mgmt_write           (1'b0),
    .cfg_mgmt_write_data      (32'd0),
    .cfg_mgmt_byte_enable     (4'd0),
    .cfg_mgmt_read            (1'b0),
    .cfg_mgmt_read_data       (),
    .cfg_mgmt_read_write_done (),
    .s_axis_c2h_tdata_0       (xdma_c2h_tdata),
    .s_axis_c2h_tlast_0       (xdma_c2h_tlast),
    .s_axis_c2h_tvalid_0      (xdma_c2h_tvalid),
    .s_axis_c2h_tready_0      (xdma_c2h_tready),
    .s_axis_c2h_tkeep_0       (xdma_c2h_tkeep),
    .m_axis_h2c_tdata_0       (xdma_h2c_tdata),
    .m_axis_h2c_tlast_0       (xdma_h2c_tlast),
    .m_axis_h2c_tvalid_0      (xdma_h2c_tvalid),
    .m_axis_h2c_tready_0      (xdma_h2c_tready),
    .m_axis_h2c_tkeep_0       (xdma_h2c_tkeep)
  );

  // Async 512-bit AXI-Stream CDC: XDMA H2C (250 MHz -> 100 MHz) & C2H (100 MHz -> 250 MHz)
  axis_clock_converter_0 u_h2c_cdc (
    .s_axis_aclk    (xdma_aclk),       .s_axis_aresetn (xdma_aresetn),
    .s_axis_tdata   (xdma_h2c_tdata),  .s_axis_tkeep   (xdma_h2c_tkeep),
    .s_axis_tlast   (xdma_h2c_tlast),  .s_axis_tvalid  (xdma_h2c_tvalid), .s_axis_tready (xdma_h2c_tready),
    .m_axis_aclk    (host_clk),        .m_axis_aresetn (host_rst_n),
    .m_axis_tdata   (h_h2c_tdata),     .m_axis_tkeep   (h_h2c_tkeep),
    .m_axis_tlast   (h_h2c_tlast),     .m_axis_tvalid  (h_h2c_tvalid),    .m_axis_tready (h_h2c_tready)
  );

  axis_clock_converter_0 u_c2h_cdc (
    .s_axis_aclk    (host_clk),        .s_axis_aresetn (host_rst_n),
    .s_axis_tdata   (h_c2h_tdata),     .s_axis_tkeep   (h_c2h_tkeep),
    .s_axis_tlast   (h_c2h_tlast),     .s_axis_tvalid  (h_c2h_tvalid),    .s_axis_tready (h_c2h_tready),
    .m_axis_aclk    (xdma_aclk),       .m_axis_aresetn (xdma_aresetn),
    .m_axis_tdata   (xdma_c2h_tdata),  .m_axis_tkeep   (xdma_c2h_tkeep),
    .m_axis_tlast   (xdma_c2h_tlast),  .m_axis_tvalid  (xdma_c2h_tvalid), .m_axis_tready (xdma_c2h_tready)
  );

  (* ASYNC_REG = "TRUE" *) reg [1:0] lnk_up_sync_r = 2'b00;
  always @(posedge host_clk) lnk_up_sync_r <= {lnk_up_sync_r[0], xdma_lnk_up};

  // CDC: XDMA M_AXI_LITE (250MHz) -> host_clk (100MHz)
  wire [31:0] pcie_h_awaddr, pcie_h_wdata, pcie_h_araddr, pcie_h_rdata;
  wire [2:0]  pcie_h_awprot, pcie_h_arprot;
  wire [3:0]  pcie_h_wstrb;
  wire [1:0]  pcie_h_bresp, pcie_h_rresp;
  wire        pcie_h_awvalid, pcie_h_awready, pcie_h_wvalid, pcie_h_wready;
  wire        pcie_h_bvalid, pcie_h_bready, pcie_h_arvalid, pcie_h_arready;
  wire        pcie_h_rvalid, pcie_h_rready;

  axi_clock_converter_0 u_xdma_cdc (
    .s_axi_aclk    (xdma_aclk),     .s_axi_aresetn (xdma_aresetn),
    .s_axi_awaddr  (xdma_axil_awaddr), .s_axi_awprot (xdma_axil_awprot),
    .s_axi_awvalid (xdma_axil_awvalid), .s_axi_awready (xdma_axil_awready),
    .s_axi_wdata   (xdma_axil_wdata),  .s_axi_wstrb (xdma_axil_wstrb),
    .s_axi_wvalid  (xdma_axil_wvalid), .s_axi_wready (xdma_axil_wready),
    .s_axi_bresp   (xdma_axil_bresp),  .s_axi_bvalid (xdma_axil_bvalid), .s_axi_bready (xdma_axil_bready),
    .s_axi_araddr  (xdma_axil_araddr), .s_axi_arprot (xdma_axil_arprot),
    .s_axi_arvalid (xdma_axil_arvalid), .s_axi_arready (xdma_axil_arready),
    .s_axi_rdata   (xdma_axil_rdata),  .s_axi_rresp (xdma_axil_rresp),
    .s_axi_rvalid  (xdma_axil_rvalid), .s_axi_rready (xdma_axil_rready),
    .m_axi_aclk    (host_clk),      .m_axi_aresetn (host_rst_n),
    .m_axi_awaddr  (pcie_h_awaddr), .m_axi_awprot  (pcie_h_awprot),
    .m_axi_awvalid (pcie_h_awvalid), .m_axi_awready (pcie_h_awready),
    .m_axi_wdata   (pcie_h_wdata),  .m_axi_wstrb   (pcie_h_wstrb),
    .m_axi_wvalid  (pcie_h_wvalid), .m_axi_wready  (pcie_h_wready),
    .m_axi_bresp   (pcie_h_bresp),  .m_axi_bvalid  (pcie_h_bvalid),  .m_axi_bready (pcie_h_bready),
    .m_axi_araddr  (pcie_h_araddr), .m_axi_arprot  (pcie_h_arprot),
    .m_axi_arvalid (pcie_h_arvalid), .m_axi_arready (pcie_h_arready),
    .m_axi_rdata   (pcie_h_rdata),  .m_axi_rresp   (pcie_h_rresp),
    .m_axi_rvalid  (pcie_h_rvalid), .m_axi_rready  (pcie_h_rready)
  );

  // JTAG-to-AXI Master (100 MHz host_clk)
  wire [31:0] jtag_awaddr, jtag_wdata, jtag_araddr, jtag_rdata;
  wire [2:0]  jtag_awprot, jtag_arprot;
  wire [3:0]  jtag_wstrb;
  wire [1:0]  jtag_bresp, jtag_rresp;
  wire        jtag_awvalid, jtag_awready, jtag_wvalid, jtag_wready;
  wire        jtag_bvalid, jtag_bready, jtag_arvalid, jtag_arready;
  wire        jtag_rvalid, jtag_rready;

  jtag_axi_0 u_jtag_axi (
    .aclk          (host_clk),    .aresetn       (host_rst_n),
    .m_axi_awaddr  (jtag_awaddr), .m_axi_awprot  (jtag_awprot),
    .m_axi_awvalid (jtag_awvalid), .m_axi_awready (jtag_awready),
    .m_axi_wdata   (jtag_wdata),  .m_axi_wstrb   (jtag_wstrb),
    .m_axi_wvalid  (jtag_wvalid), .m_axi_wready  (jtag_wready),
    .m_axi_bresp   (jtag_bresp),  .m_axi_bvalid  (jtag_bvalid),  .m_axi_bready (jtag_bready),
    .m_axi_araddr  (jtag_araddr), .m_axi_arprot  (jtag_arprot),
    .m_axi_arvalid (jtag_arvalid), .m_axi_arready (jtag_arready),
    .m_axi_rdata   (jtag_rdata),  .m_axi_rresp   (jtag_rresp),
    .m_axi_rvalid  (jtag_rvalid), .m_axi_rready  (jtag_rready)
  );

  // 2-to-1 AXI4-Lite Arbiter (0 = XDMA PCIe, 1 = JTAG-AXI -> fame_ditdah32_bridge)
  wire [15:0] br_awaddr, br_araddr;
  wire [31:0] br_wdata, br_rdata;
  wire [3:0]  br_wstrb;
  wire [1:0]  br_bresp, br_rresp;
  wire        br_awvalid, br_awready, br_wvalid, br_wready, br_bvalid, br_bready;
  wire        br_arvalid, br_arready, br_rvalid, br_rready;

  reg wr_busy, wr_sel, rd_busy, rd_sel;
  always @(posedge host_clk) begin
    if (!host_rst_n) begin
      wr_busy <= 1'b0; wr_sel <= 1'b0;
      rd_busy <= 1'b0; rd_sel <= 1'b0;
    end else begin
      if (!wr_busy) begin
        if (pcie_h_awvalid || pcie_h_wvalid)      begin wr_busy <= 1'b1; wr_sel <= 1'b0; end
        else if (jtag_awvalid || jtag_wvalid)     begin wr_busy <= 1'b1; wr_sel <= 1'b1; end
      end else if (br_bvalid && br_bready)        wr_busy <= 1'b0;

      if (!rd_busy) begin
        if (pcie_h_arvalid)                       begin rd_busy <= 1'b1; rd_sel <= 1'b0; end
        else if (jtag_arvalid)                    begin rd_busy <= 1'b1; rd_sel <= 1'b1; end
      end else if (br_rvalid && br_rready)        rd_busy <= 1'b0;
    end
  end

  assign br_awaddr      = wr_sel ? jtag_awaddr[15:0] : pcie_h_awaddr[15:0];
  assign br_awvalid     = wr_busy && (wr_sel ? jtag_awvalid : pcie_h_awvalid);
  assign pcie_h_awready = wr_busy && !wr_sel && br_awready;
  assign jtag_awready   = wr_busy &&  wr_sel && br_awready;
  assign br_wdata       = wr_sel ? jtag_wdata : pcie_h_wdata;
  assign br_wstrb       = wr_sel ? jtag_wstrb : pcie_h_wstrb;
  assign br_wvalid      = wr_busy && (wr_sel ? jtag_wvalid : pcie_h_wvalid);
  assign pcie_h_wready  = wr_busy && !wr_sel && br_wready;
  assign jtag_wready    = wr_busy &&  wr_sel && br_wready;
  assign pcie_h_bresp   = br_bresp;
  assign pcie_h_bvalid  = wr_busy && !wr_sel && br_bvalid;
  assign jtag_bresp     = br_bresp;
  assign jtag_bvalid    = wr_busy &&  wr_sel && br_bvalid;
  assign br_bready      = wr_busy && (wr_sel ? jtag_bready : pcie_h_bready);

  assign br_araddr      = rd_sel ? jtag_araddr[15:0] : pcie_h_araddr[15:0];
  assign br_arvalid     = rd_busy && (rd_sel ? jtag_arvalid : pcie_h_arvalid);
  assign pcie_h_arready = rd_busy && !rd_sel && br_arready;
  assign jtag_arready   = rd_busy &&  rd_sel && br_arready;
  assign pcie_h_rdata   = br_rdata;
  assign pcie_h_rresp   = br_rresp;
  assign pcie_h_rvalid  = rd_busy && !rd_sel && br_rvalid;
  assign jtag_rdata     = br_rdata;
  assign jtag_rresp     = br_rresp;
  assign jtag_rvalid    = rd_busy &&  rd_sel && br_rvalid;
  assign br_rready      = rd_busy && (rd_sel ? jtag_rready : pcie_h_rready);

  fame_ditdah32_bridge #(
    .PCIE_LANES     (PCIE_LANES),
    .DMA_DATA_WIDTH (DMA_DATA_WIDTH)
  ) u_bridge (
    .clk               (host_clk),
    .rst_n             (host_rst_n),
    .pcie_lnk_up       (lnk_up_sync_r[1]),
    .s_axil_awaddr     (br_awaddr),  .s_axil_awvalid (br_awvalid), .s_axil_awready (br_awready),
    .s_axil_wdata      (br_wdata),   .s_axil_wstrb   (br_wstrb),   .s_axil_wvalid  (br_wvalid), .s_axil_wready (br_wready),
    .s_axil_bresp      (br_bresp),   .s_axil_bvalid  (br_bvalid),  .s_axil_bready  (br_bready),
    .s_axil_araddr     (br_araddr),  .s_axil_arvalid (br_arvalid), .s_axil_arready (br_arready),
    .s_axil_rdata      (br_rdata),   .s_axil_rresp   (br_rresp),   .s_axil_rvalid  (br_rvalid), .s_axil_rready (br_rready),
    .s_axis_h2c_tdata  (h_h2c_tdata),  .s_axis_h2c_tkeep  (h_h2c_tkeep),
    .s_axis_h2c_tlast  (h_h2c_tlast),  .s_axis_h2c_tvalid (h_h2c_tvalid), .s_axis_h2c_tready (h_h2c_tready),
    .m_axis_c2h_tdata  (h_c2h_tdata),  .m_axis_c2h_tkeep  (h_c2h_tkeep),
    .m_axis_c2h_tlast  (h_c2h_tlast),  .m_axis_c2h_tvalid (h_c2h_tvalid), .m_axis_c2h_tready (h_c2h_tready)
  );
endmodule
