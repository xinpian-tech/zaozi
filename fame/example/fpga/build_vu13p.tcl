# SPDX-License-Identifier: Apache-2.0
set work_dir [lindex $argv 0]
set ip_reuse [lindex $argv 1] ;# Optional path to existing proj with pre-synthesized xdma_0/axi_clock_converter_0/axis_clock_converter_0/jtag_axi_0
set part     "xcvu13p-fhgb2104-2-e"
set_param general.maxThreads 16

create_project -force fame_ditdah32 "$work_dir/proj" -part $part

if {$ip_reuse ne "" && [file exists "$ip_reuse/fame_vu13p.srcs/sources_1/ip/xdma_0/xdma_0.xci"]} {
  puts "Reusing pre-synthesized XDMA / CDC / JTAG-AXI IPs from $ip_reuse"
  import_ip "$ip_reuse/fame_vu13p.srcs/sources_1/ip/xdma_0/xdma_0.xci"
  import_ip "$ip_reuse/fame_vu13p.srcs/sources_1/ip/axi_clock_converter_0/axi_clock_converter_0.xci"
  import_ip "$ip_reuse/fame_vu13p.srcs/sources_1/ip/axis_clock_converter_0/axis_clock_converter_0.xci"
  import_ip "$ip_reuse/fame_vu13p.srcs/sources_1/ip/jtag_axi_0/jtag_axi_0.xci"
} else {
  create_ip -name xdma -vendor xilinx.com -library ip -version 4.2 -module_name xdma_0
  set_property -dict [list \
    CONFIG.pcie_blk_locn {X0Y1} \
    CONFIG.pl_link_cap_max_link_width {X16} \
    CONFIG.pl_link_cap_max_link_speed {8.0_GT/s} \
    CONFIG.axi_data_width {512_bit} \
    CONFIG.axisten_freq {250} \
    CONFIG.xdma_axi_intf_mm {AXI_Stream} \
    CONFIG.xdma_rnum_chnl {1} \
    CONFIG.xdma_wnum_chnl {1} \
    CONFIG.axilite_master_en {true} \
    CONFIG.axilite_master_size {1} \
    CONFIG.axilite_master_scale {Megabytes} \
    CONFIG.ref_clk_freq {100_MHz} \
  ] [get_ips xdma_0]

  create_ip -name axi_clock_converter -vendor xilinx.com -library ip -version 2.1 -module_name axi_clock_converter_0
  set_property -dict [list \
    CONFIG.PROTOCOL {AXI4LITE} \
    CONFIG.ADDR_WIDTH {32} \
    CONFIG.DATA_WIDTH {32} \
    CONFIG.ACLK_ASYNC {1} \
  ] [get_ips axi_clock_converter_0]

  create_ip -name axis_clock_converter -vendor xilinx.com -library ip -module_name axis_clock_converter_0
  set_property -dict [list \
    CONFIG.TDATA_NUM_BYTES {64} \
    CONFIG.IS_ACLK_ASYNC {1} \
    CONFIG.HAS_TLAST {1} \
    CONFIG.HAS_TKEEP {1} \
  ] [get_ips axis_clock_converter_0]

  create_ip -name jtag_axi -vendor xilinx.com -library ip -version 1.2 -module_name jtag_axi_0
  set_property -dict [list \
    CONFIG.PROTOCOL {2} \
    CONFIG.M_AXI_ADDR_WIDTH {32} \
    CONFIG.M_AXI_DATA_WIDTH {32} \
  ] [get_ips jtag_axi_0]
}
generate_target all [get_ips]

add_files -fileset sources_1 [list \
  "$work_dir/DitDah32FameTop.sv" \
  "$work_dir/fame_ditdah32_bridge.sv" \
  "$work_dir/fame_ditdah32_top.sv" \
]
set_property file_type SystemVerilog [get_files *.sv]
set_property top fame_ditdah32_top [current_fileset]
add_files -fileset constrs_1 "$work_dir/fame_ditdah32.xdc"

launch_runs synth_1 -jobs 16
wait_on_run synth_1
if {[get_property PROGRESS [get_runs synth_1]] != "100%"} {
  error "Synthesis failed!"
}

launch_runs impl_1 -to_step route_design -jobs 16
wait_on_run impl_1
if {[get_property PROGRESS [get_runs impl_1]] != "100%"} {
  error "Implementation failed!"
}

open_run impl_1
report_timing_summary -file "$work_dir/impl_timing.rpt"
report_utilization    -file "$work_dir/impl_util.rpt"
write_bitstream -force -logic_location_file "$work_dir/fame_ditdah32.bit"
write_debug_probes -force "$work_dir/fame_ditdah32.ltx"

# Zoomie Post-Impl Export: functional netlist of target island + 100% physical (CellName, RefName, LOC, BEL) map
write_verilog -force -mode funcsim -cell u_bridge/u_fame_wrap/target "$work_dir/target_funcsim.v"
set seq_cells [get_cells -hierarchical -filter {IS_SEQUENTIAL && NAME =~ "u_bridge/u_fame_wrap/target/*"}]
set zfd [open "$work_dir/zoomie_cell_map.tsv" w]
puts $zfd "rel_cell\tref_name\tloc\tbel\tinit\tis_inverted"
set zpref "u_bridge/u_fame_wrap/target/"
set zplen [string length $zpref]
foreach c $seq_cells {
  set cname [get_property NAME $c]
  set ref   [get_property REF_NAME $c]
  set loc   [get_property LOC $c]
  set bel   [get_property BEL $c]
  set init  ""
  catch { set init [get_property INIT $c] }
  set rel   [string range $cname $zplen end]
  puts $zfd "$rel\t$ref\t$loc\t$bel\t$init\t0"
}
close $zfd
puts "DITDAH32_BUILD_SUCCESS: $work_dir/fame_ditdah32.bit + .ll + .ltx + target_funcsim.v + zoomie_cell_map.tsv ([llength $seq_cells] seq cells)"
exit
