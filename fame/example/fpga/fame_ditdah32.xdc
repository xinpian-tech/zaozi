# SPDX-License-Identifier: Apache-2.0
# Candelabra XCVU13P-FHGB2104-2-E Constraints (chipsalliance/rocket-pcb fpga_candelabra/firmware/board/io.xdc)

# Global clock & reset (SLR2 Bank 71)
set_property PACKAGE_PIN A30 [get_ports {sys_rst_n}]
set_property IOSTANDARD LVCMOS18 [get_ports {sys_rst_n}]
set_false_path -from [get_ports {sys_rst_n}]

set_property PACKAGE_PIN J28 [get_ports {sys_clk100m_p}]
set_property IOSTANDARD LVDS [get_ports {sys_clk100m_p}]
set_property DIFF_TERM_ADV TERM_100 [get_ports {sys_clk100m_p}]
set_property PACKAGE_PIN J29 [get_ports {sys_clk100m_n}]
create_clock -period 10.000 -name sys_clk100m [get_ports sys_clk100m_p]

# PCIe Gen3 x16 (SLR1 Banks 224-227, PCIE40E4_X0Y1; MGT pins locked by xdma_0_pcie4_ip_gt.xdc)
set_property PACKAGE_PIN AR26 [get_ports {pcie_perstn}]
set_property IOSTANDARD LVCMOS18 [get_ports {pcie_perstn}]
set_property PULLUP true [get_ports {pcie_perstn}]
set_false_path -from [get_ports {pcie_perstn}]

set_property PACKAGE_PIN AP10 [get_ports {pcie_refclk_clk_n}]
set_property PACKAGE_PIN AP11 [get_ports {pcie_refclk_clk_p}]
create_clock -period 10.000 -name pcie_refclk [get_ports pcie_refclk_clk_p]
set_false_path -to [get_cells -quiet lnk_up_sync_r_reg[0]]

# Pin Zaozi FAME-1 Target Island (DitDah32 SoC) + ICAPE3 + STARTUPE3 to Master SLR1 (keep BUFG/BUFGCE in SLR2 next to J28/J29)
create_pblock pblock_fame_slr1
add_cells_to_pblock [get_pblocks pblock_fame_slr1] [get_cells {u_bridge/u_fame_wrap/target u_bridge/u_fame_wrap/fame_icap u_bridge/u_fame_wrap/fame_startup}]
resize_pblock [get_pblocks pblock_fame_slr1] -add {SLR1}

# Zoomie Zero-PPA-Overhead Isolation: preserve ONLY the outer FAME-1 target island boundary
# (zero DONT_TOUCH on internal FFs/LUTs — Vivado applies full unconstrained optimization inside `target`!)
set_property KEEP_HIERARCHY true [get_cells u_bridge/u_fame_wrap/target]

# Align host_clk BUFG and FAME-1 target BUFGCTRL/BUFGCEs for clean 0-cycle synchronous handoff
set_property CLOCK_DELAY_GROUP fame1_sync_grp [get_nets -of [get_pins -quiet {u_sysclk_bufg/O u_bridge/u_fame_wrap/clock_buffer/u_bufgctrl/O u_bridge/u_fame_wrap/clock_buffer/O u_bridge/u_fame_wrap/fame_mem_drain_clk_buffer/O}]]

# UltraScale+ ICAPE3 Readback Capture & Logic Allocation (.ll) settings (UG570 / Vivado 2026.2)
set_property BITSTREAM.READBACK.ICAP_SELECT TOP [current_design]
set_property BITSTREAM.READBACK.SECURITY NONE [current_design]
set_property BITSTREAM.GENERAL.COMPRESS FALSE [current_design]
