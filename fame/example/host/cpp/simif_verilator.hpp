// SPDX-License-Identifier: Apache-2.0
#pragma once

#include "simif.hpp"
#include "VDitDah32FameTop_210637cf.h"

#include <cstdint>
#include <memory>

namespace zaozi::fame {

/** Verilator FAME-1 Meta-Simulation `SimIf` backend driving `DitDah32FameTop` (`@FamePlatform = @Simulation`). */
class VerilatorSimIf final : public SimIf {
public:
  VerilatorSimIf() : top_(std::make_unique<VDitDah32FameTop_210637cf>()) {
    top_->hostClock = 0;
    top_->hostReset = 1;
    top_->clockChannel_sink_valid = 0;
    top_->dram_sink_valid = 0;
    top_->dram_sink_bits_dram_rx_valid = 0;
    top_->dram_sink_bits_dram_rx_flit = 0;
    top_->uart_sink_valid = 0;
    top_->uart_sink_bits_uart_rx_valid = 0;
    top_->uart_sink_bits_uart_rx_flit = 0;
    top_->reset_sink_valid = 1;
    top_->reset_sink_bits = 1;
    top_->dram_source_ready = 1;
    top_->uart_source_ready = 1;
    top_->telemetry_source_ready = 1;
    top_->telemetry_source_bits_ready = 1;
    top_->telemetry_source_bits_token = 1;
    top_->fame_mem_drain_en = 0;
    top_->fame_mem_drain_sel = 0;
    top_->fame_mem_drain_addr = 0;
    top_->fame_mem_drain_word = 0;
    top_->fame_mem_drain_we = 0;
    top_->fame_mem_drain_wdata = 0;
    top_->fame_icap_csib = 1;
    top_->fame_icap_i = 0;
    top_->fame_icap_rdwrb = 0;
    top_->fame_gsr = 0;
    top_->eval();
  }

  void reset_host(int host_cycles = 4) override {
    top_->hostReset = 1;
    top_->clockChannel_sink_valid = 0;
    for (int i = 0; i < host_cycles; ++i) {
      tick_host();
    }
    top_->hostReset = 0;
    top_->eval();
    target_cycles_ = 0;
  }

  StepOutputs step_target_cycle(const StepInputs& in) override {
    top_->fame_mem_drain_en = 0;
    top_->clockChannel_sink_valid = 1;
    top_->reset_sink_valid = 1;
    top_->reset_sink_bits = in.target_reset ? 1 : 0;

    top_->dram_sink_valid = 1;
    top_->dram_sink_bits_dram_rx_valid = in.dram_rx.valid ? 1 : 0;
    top_->dram_sink_bits_dram_rx_flit = in.dram_rx.flit;

    top_->uart_sink_valid = 1;
    top_->uart_sink_bits_uart_rx_valid = in.uart_rx.valid ? 1 : 0;
    top_->uart_sink_bits_uart_rx_flit = in.uart_rx.flit;

    top_->dram_source_ready = 1;
    top_->uart_source_ready = 1;
    top_->telemetry_source_ready = 1;
    top_->telemetry_source_bits_ready = 1;
    top_->telemetry_source_bits_token = 1;

    top_->eval();

    // Capture combinational/current-cycle target outputs BEFORE advancing hostClock edge
    StepOutputs out;
    out.target_cycle = target_cycles_;
    if (top_->dram_source_valid && top_->dram_source_bits_dram_tx_valid) {
      out.dram_tx = FlitBeat{true, top_->dram_source_bits_dram_tx_flit};
    }
    if (top_->uart_source_valid && top_->uart_source_bits_uart_tx_valid) {
      out.uart_tx = FlitBeat{true, top_->uart_source_bits_uart_tx_flit};
    }
    if (top_->telemetry_source_valid && top_->telemetry_source_bits_valid) {
      out.telemetry = FlitBeat{true, top_->telemetry_source_bits_flit};
    }

    tick_host();
    target_cycles_++;

    top_->clockChannel_sink_valid = 0;
    top_->eval();
    return out;
  }

  uint64_t target_cycles() const override { return target_cycles_; }

  void set_mem_drain_enable(bool en) override {
    top_->clockChannel_sink_valid = 0;
    top_->fame_mem_drain_en = en ? 1 : 0;
    top_->eval();
    tick_host();
  }

  uint64_t read_mem_drain_word(uint32_t mem_sel, uint32_t addr, uint32_t word_idx) override {
    top_->fame_mem_drain_sel  = mem_sel & 1U;
    top_->fame_mem_drain_addr = addr & 0xFFU;
    top_->fame_mem_drain_word = word_idx & 1U;
    top_->fame_mem_drain_we   = 0;
    top_->eval();
    // Synchronous firrtl.mem (readLatency=1): 1 host_clk tick on fame_mem_drain_clk_buffer registers R0_addr -> R0_data
    tick_host();
    return top_->fame_mem_drain_data;
  }

  void write_mem_drain_word(uint32_t mem_sel, uint32_t addr, uint32_t word_idx, uint64_t wdata) override {
    top_->fame_mem_drain_sel   = mem_sel & 1U;
    top_->fame_mem_drain_addr  = addr & 0xFFU;
    top_->fame_mem_drain_word  = word_idx & 1U;
    top_->fame_mem_drain_wdata = wdata;
    top_->fame_mem_drain_we    = 1;
    top_->eval();
    tick_host();
    top_->fame_mem_drain_we = 0;
    top_->eval();
  }

private:
  void tick_host() {
    top_->hostClock = 1;
    top_->eval();
    top_->hostClock = 0;
    top_->eval();
  }

  std::unique_ptr<VDitDah32FameTop_210637cf> top_;
  uint64_t                                   target_cycles_ = 0;
};

} // namespace zaozi::fame
