// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <cstdint>
#include <optional>
#include <vector>

namespace zaozi::fame {

struct FlitBeat {
  bool     valid = false;
  uint64_t flit  = 0;
};

struct StepInputs {
  bool     target_reset = false;
  FlitBeat dram_rx{};
  FlitBeat uart_rx{};
};

struct StepOutputs {
  uint64_t target_cycle = 0;
  FlitBeat dram_tx{};
  FlitBeat uart_tx{};
  FlitBeat telemetry{};
};

/** FireSim-style Host Transport Abstraction (`SimIf`).
  *
  * Implemented identically by:
  *   - `VerilatorSimIf` (local FAME-1 meta-simulation via `AbstractClockGate`)
  *   - `FpgaSimIf` (real VU13P silicon via XDMA `/dev/xdma0_user` or JTAG-AXI)
  */
class SimIf {
public:
  virtual ~SimIf() = default;

  virtual void reset_host(int host_cycles = 4) = 0;
  virtual StepOutputs step_target_cycle(const StepInputs& in) = 0;
  virtual uint64_t target_cycles() const = 0;

  // Freeze-Mode unified firrtl.mem readout & writeback (`FameMemDrain` / `FameMemRestore`)
  virtual void set_mem_drain_enable(bool en) = 0;
  virtual uint64_t read_mem_drain_word(uint32_t mem_sel, uint32_t addr, uint32_t word_idx) = 0;
  virtual void write_mem_drain_word(uint32_t mem_sel, uint32_t addr, uint32_t word_idx, uint64_t wdata) = 0;
};

} // namespace zaozi::fame
