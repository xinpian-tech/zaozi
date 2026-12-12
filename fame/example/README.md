# Zaozi FAME-1 & FireSim Standalone RISC-V Core Example (`DitDah32`)

This example migrates the standalone RV32E/C/I RISC-V core (**`DitDah32`**), `UartGen`, and `hello.S` demo from `syntheke/demo` into a complete **Zaozi Golden Gate FAME-1 + Syntheke Bridge + FireSim-style Host Software** stack supporting both local Verilator meta-simulation and real Xilinx VU13P FPGA execution.

## Architecture

- **Target SoC (`DitDah32FameDut`)**:
  - Single standalone `DitDah32` core (`resetVector = 0x0000_0000`, `enableTrace = true`, `enableDebug = false`).
  - 1-to-3 AXI4-Lite interconnect:
    - `0x0000_0000`: Host-backed DRAM via Syntheke **`FameAxi4LiteMemBridge`** (`FameTokenFlitProtocol("Axi4LiteMem")`).
    - `0x1000_0000`: `UartGen` (`divisor = 16`, with built-in LTL assertions & covers) via Syntheke **`FameUartBridge`** (`FameTokenFlitProtocol("UartSerial")`).
    - `0x2000_0000`: `ScratchpadSram` (`256 x 32b` `firrtl.mem`) automatically instrumented by **`FameMemDrainPass`** for Freeze-Mode BRAM/URAM readback.
  - Verification & DV layers (`Assert("axi_resp_ok")`, `Cover("uart_tx_byte")`, `firrtl.printf("retire pc=0x%08x\n", core.probe.trace_pc)`).
- **Strictly Separated Telemetry Slot (`FameTelemetrySlot`)**:
  - Automatically lifts all `ltl.assert` / `ltl.cover` / `firrtl.printf` across the DUT into an isolated Syntheke **`FameTelemetryProtocol`** slot compressed by **`ZeroSkipRleCodec`**.
- **FAME-1 Clock Gating & State Snapshot (`DitDah32FameTop`)**:
  - `Fame1TransformPass` wraps the target island behind `@FamePlatform`:
    - `@Simulation`: `AbstractClockGate` + `AbstractIcapStub` (Verilator).
    - `@XilinxFpga`: `BUFGCE` + `ICAPE3` + Freeze-Mode `fame_mem_drain_clk_buffer` (VU13P).
  - `StateSnapshotPass` records all architectural FFs into `fame_om.json` for `.ll` + `ICAPE3` capture and simulator-agnostic `FameReplayBundle` emission.

## Quick Start: Local Verilator Meta-Simulation

1. **Assemble `hello.S` into `hello.bin`**:
   ```bash
   python3 fame/example/program/assemble_rv32i.py \
     fame/example/program/hello.S /tmp/ditdah32/hello.bin
   ```

2. **Emit FAME-1 Simulation RTL + `fame_om.json`**:
   ```bash
   mill fame.example.runMain me.jiuyang.zaozi.fame.example.Main emit sim /tmp/ditdah32/sim
   ```

3. **Build & Run the C++17 FireSim Host (`Verilator`)**:
   ```bash
   verilator --cc --exe --build -j 8 --Wno-fatal --top-module DitDah32FameTop_210637cf \
     -Mdir /tmp/ditdah32/obj \
     -CFLAGS "-std=c++17 -O2 -I$(pwd)/fame/example/host/cpp" \
     /tmp/ditdah32/sim/DitDah32FameTop.sv \
     /tmp/ditdah32/sim/AbstractClockGate.sv \
     /tmp/ditdah32/sim/AbstractIcapStub.sv \
     fame/example/host/cpp/main_verilator.cpp

   /tmp/ditdah32/obj/VDitDah32FameTop_210637cf \
     --image /tmp/ditdah32/hello.bin \
     --om /tmp/ditdah32/sim/fame_om.json \
     --dram-latency 4
   ```

## Real Xilinx VU13P (Candelabra) FPGA Flow

1. **Emit FPGA RTL (`BUFGCE` + `ICAPE3` + `FameMemDrain`)**:
   ```bash
   mill fame.example.runMain me.jiuyang.zaozi.fame.example.Main emit fpga /tmp/ditdah32/fpga
   ```

2. **Build VU13P Bitstream + `.ll` Logic Allocation File (Vivado 2026.2)**:
   ```bash
   vivado -mode batch -source fame/example/fpga/build_vu13p.tcl -tclargs /tmp/ditdah32/fpga
   ```

3. **Reconcile Vivado `.ll` with `fame_om.json` to Plan `ICAPE3` Capture**:
   ```bash
   mill fame.example.runMain me.jiuyang.zaozi.fame.example.Main plan \
     /tmp/ditdah32/fpga/fame_om.json \
     /tmp/ditdah32/fpga/fame_ditdah32.ll \
     /tmp/ditdah32/fpga/ditdah32_plan.json
   ```

4. **Boot `DitDah32` on Real VU13P Silicon (`firesim_host.py`)**:
   - Over JTAG-AXI (with programming):
     ```bash
     python3 fame/example/host/python/firesim_host.py \
       --backend jtag-axi \
       --program /tmp/ditdah32/fpga/fame_ditdah32.bit \
       --probes /tmp/ditdah32/fpga/fame_ditdah32.ltx \
       --image /tmp/ditdah32/hello.bin \
       --om /tmp/ditdah32/fpga/fame_om.json \
       --plan /tmp/ditdah32/fpga/ditdah32_plan.json \
       --snapshot-out /tmp/ditdah32/fpga/hw_snapshot.json
     ```
   - Over PCIe Gen3 x16 XDMA BAR0:
     ```bash
     python3 fame/example/host/python/firesim_host.py \
       --backend xdma --xdma-dev /dev/xdma0_user \
       --image /tmp/ditdah32/hello.bin \
       --om /tmp/ditdah32/fpga/fame_om.json \
       --plan /tmp/ditdah32/fpga/ditdah32_plan.json \
       --snapshot-out /tmp/ditdah32/fpga/hw_snapshot.json
     ```

5. **Decode `ICAPE3` + `FameMemDrain` into a Simulator-Agnostic `FameReplayBundle`**:
   ```bash
   mill fame.example.runMain me.jiuyang.zaozi.fame.example.Main decode \
     /tmp/ditdah32/fpga/fame_om.json \
     /tmp/ditdah32/fpga/fame_ditdah32.ll \
     /tmp/ditdah32/fpga/hw_snapshot.json \
     /tmp/ditdah32/replay_bundle
   ```

## Zero-`DONT_TOUCH` Zoomie Waveform Reconstruction (`ZoomieCli`)

`me.jiuyang.zaozi.fame.snapshot.ZoomieCli` is a generic Zaozi waveform reconstruction toolchain that requires **zero `DONT_TOUCH` constraints on internal FFs** (only `KEEP_HIERARCHY true` on the outer FAME-1 `target` boundary, preserving full FPGA synthesis/P&R QoR):

1. **Plan SLR1 `ICAPE3` FAR frames from `zoomie_cell_map.tsv` + Vivado `.ll`**:
   ```bash
   mill fame.runMain me.jiuyang.zaozi.fame.snapshot.ZoomieCli plan \
     /tmp/ditdah32/fpga/zoomie_cell_map.tsv \
     /tmp/ditdah32/fpga/target.ll \
     /tmp/ditdah32/fpga/zoomie_plan.json
   ```

2. **Align Pre-Opt Zaozi RTL (`fame_rtl_ts.json`) <-> Post-Impl Vivado Netlist (`target_funcsim.v`)**:
   Uses CIRCT `circt-verilog --ir-hw` + `CirctHwIrExtractor` + CEGAR simulation signatures + Z3 1-cycle inductive LEC + automatic local retiming island isolation:
   ```bash
   mill fame.runMain me.jiuyang.zaozi.fame.snapshot.ZoomieCli align \
     /tmp/ditdah32/fpga/fame_rtl_ts.json \
     /tmp/ditdah32/fpga/target_funcsim.v \
     /tmp/ditdah32/fpga/zoomie_rtl_map.json
   ```

3. **Capture a Real Mid-Execution Window `[T0, T0+W)` on VU13P**:
   ```bash
   python3 fame/example/host/python/firesim_host.py \
     --backend jtag-axi \
     --image /tmp/ditdah32/hello.bin \
     --om /tmp/ditdah32/fpga/fame_om.json \
     --plan /tmp/ditdah32/fpga/zoomie_plan.json \
     --zoomie-window 500 160 \
     --zoomie-dir /tmp/ditdah32/fpga/zoomie_capture
   ```

4. **Invert Pre-Opt RTL State (1-Cycle $\Phi$ + Z3 $k$-Cycle BMC for Retiming Islands) & Replay VCD Waveforms**:
   ```bash
   mill fame.runMain me.jiuyang.zaozi.fame.snapshot.ZoomieCli reconstruct \
     /tmp/ditdah32/fpga/zoomie_plan.json \
     /tmp/ditdah32/fpga/zoomie_rtl_map.json \
     /tmp/ditdah32/fpga/fame_rtl_ts.json \
     /tmp/ditdah32/fpga/target_funcsim.v \
     /tmp/ditdah32/fpga/zoomie_capture/snapshot_t0.json \
     /tmp/ditdah32/fpga/zoomie_capture/boundary_stimulus.jsonl \
     /tmp/ditdah32/fpga/zoomie_recon \
     --snapshot-t1 /tmp/ditdah32/fpga/zoomie_capture/snapshot_t1.json
   ```
   Replay on untouched original Zaozi RTL (`fame/example/host/cpp/zoomie_rtl_replay_tb.sv` + `zoomie_replay_main.cpp`) and/or post-impl physical netlist (`zoomie_phys_replay_tb.sv`) with Verilator `--trace` to dump cycle-accurate `.vcd` waveforms and verify 100% output & `T1` state match against the second real VU13P `ICAPE3` capture.

