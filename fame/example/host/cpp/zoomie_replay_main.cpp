// SPDX-License-Identifier: Apache-2.0
// Unified C++17 Verilator 5.050 Zoomie Waveform Replay & Golden Verification Driver.
// Supports BOTH:
//   - Pre-Optimization Original Zaozi RTL replay (`-DZOOMIE_RTL_MODE`, Vzoomie_rtl_replay_tb)
//   - Post-Implementation Vivado Physical Netlist replay (`-DZOOMIE_PHYS_MODE`, Vzoomie_phys_replay_tb)
//
// Usage:
//   ./zoomie_replay <boundary_stimulus.jsonl> <golden_outputs.jsonl> <out.vcd>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <regex>
#include <string>
#include <vector>

#include "verilated.h"
#include "verilated_vcd_c.h"

#ifdef ZOOMIE_PHYS_MODE
#include "Vzoomie_phys_replay_tb.h"
using TopMod = Vzoomie_phys_replay_tb;
static const char* kModeName = "POST-IMPL PHYSICAL NETLIST (target_funcsim.v)";
#else
#include "Vzoomie_rtl_replay_tb.h"
using TopMod = Vzoomie_rtl_replay_tb;
static const char* kModeName = "PRE-OPT ORIGINAL ZAOZI RTL (DitDah32FameTop.sv)";
#endif

namespace {

uint64_t parseJsonFieldU64(const std::string& line, const std::string& key) {
  std::string pat = "\"" + key + "\"\\s*:\\s*(?:\"0[xX]([0-9a-fA-F]+)\"|([0-9]+))";
  std::regex re(pat);
  std::smatch m;
  if (!std::regex_search(line, m, re)) return 0;
  if (m[1].matched) return std::stoull(m[1].str(), nullptr, 16);
  return std::stoull(m[2].str(), nullptr, 10);
}

struct StimCycle {
  uint64_t cycle = 0;
  uint8_t  reset = 0;
  uint8_t  dram_rx_valid = 0;
  uint64_t dram_rx_flit = 0;
  uint8_t  uart_rx_valid = 0;
  uint64_t uart_rx_flit = 0;
  uint8_t  telemetry_ready = 1;
  uint8_t  telemetry_token = 1;
  uint8_t  fame_mem_drain_en = 0;
  uint8_t  fame_mem_drain_sel = 0;
  uint8_t  fame_mem_drain_addr = 0;
  uint8_t  fame_mem_drain_word = 0;
};

struct GoldCycle {
  uint64_t cycle = 0;
  uint8_t  dram_tx_valid = 0;
  uint64_t dram_tx_flit = 0;
  uint8_t  uart_tx_valid = 0;
  uint64_t uart_tx_flit = 0;
  uint8_t  telemetry_valid = 0;
  uint64_t telemetry_flit = 0;
};

std::vector<StimCycle> loadStim(const std::string& path) {
  std::ifstream f(path);
  if (!f) {
    std::cerr << "ERROR: cannot open stimulus file: " << path << "\n";
    std::exit(1);
  }
  std::vector<StimCycle> out;
  std::string line;
  while (std::getline(f, line)) {
    if (line.find('{') == std::string::npos) continue;
    StimCycle s;
    s.cycle              = parseJsonFieldU64(line, "cycle");
    s.reset              = static_cast<uint8_t>(parseJsonFieldU64(line, "reset"));
    s.dram_rx_valid      = static_cast<uint8_t>(parseJsonFieldU64(line, "dram_rx_valid"));
    s.dram_rx_flit       = parseJsonFieldU64(line, "dram_rx_flit");
    s.uart_rx_valid      = static_cast<uint8_t>(parseJsonFieldU64(line, "uart_rx_valid"));
    s.uart_rx_flit       = parseJsonFieldU64(line, "uart_rx_flit");
    s.telemetry_ready    = static_cast<uint8_t>(parseJsonFieldU64(line, "telemetry_ready"));
    s.telemetry_token    = static_cast<uint8_t>(parseJsonFieldU64(line, "telemetry_token"));
    s.fame_mem_drain_en  = static_cast<uint8_t>(parseJsonFieldU64(line, "fame_mem_drain_en"));
    s.fame_mem_drain_sel = static_cast<uint8_t>(parseJsonFieldU64(line, "fame_mem_drain_sel"));
    s.fame_mem_drain_addr= static_cast<uint8_t>(parseJsonFieldU64(line, "fame_mem_drain_addr"));
    s.fame_mem_drain_word= static_cast<uint8_t>(parseJsonFieldU64(line, "fame_mem_drain_word"));
    out.push_back(s);
  }
  return out;
}

std::vector<GoldCycle> loadGold(const std::string& path) {
  std::ifstream f(path);
  if (!f) {
    std::cerr << "ERROR: cannot open golden outputs file: " << path << "\n";
    std::exit(1);
  }
  std::vector<GoldCycle> out;
  std::string line;
  while (std::getline(f, line)) {
    if (line.find('{') == std::string::npos) continue;
    GoldCycle g;
    g.cycle           = parseJsonFieldU64(line, "cycle");
    g.dram_tx_valid   = static_cast<uint8_t>(parseJsonFieldU64(line, "dram_tx_valid"));
    g.dram_tx_flit    = parseJsonFieldU64(line, "dram_tx_flit");
    g.uart_tx_valid   = static_cast<uint8_t>(parseJsonFieldU64(line, "uart_tx_valid"));
    g.uart_tx_flit    = parseJsonFieldU64(line, "uart_tx_flit");
    g.telemetry_valid = static_cast<uint8_t>(parseJsonFieldU64(line, "telemetry_valid"));
    g.telemetry_flit  = parseJsonFieldU64(line, "telemetry_flit");
    out.push_back(g);
  }
  return out;
}

}  // namespace

int main(int argc, char** argv) {
  if (argc < 4) {
    std::cerr << "Usage: " << argv[0] << " <boundary_stimulus.jsonl> <golden_outputs.jsonl> <out.vcd>\n";
    return 1;
  }
  const std::string stimPath = argv[1];
  const std::string goldPath = argv[2];
  const std::string vcdPath  = argv[3];

  auto stim = loadStim(stimPath);
  auto gold = loadGold(goldPath);
  if (stim.empty() || stim.size() != gold.size()) {
    std::cerr << "ERROR: stimulus/golden length mismatch: stim=" << stim.size() << " gold=" << gold.size() << "\n";
    return 1;
  }

  Verilated::commandArgs(argc, argv);
  Verilated::traceEverOn(true);
  auto* top = new TopMod;
  auto* tfp = new VerilatedVcdC;
  top->trace(tfp, 99);
  tfp->open(vcdPath.c_str());

  uint64_t simTime = 0;

  // Initialize inputs cleanly before T0 load pulse
  top->clock               = 0;
  top->fame_mem_drain_clk  = 0;
  top->reset               = 0;
  top->zoomie_load_pulse   = 0;
  top->zoomie_verify_pulse = 0;
  top->dram_rx_valid       = 0;
  top->dram_rx_flit        = 0;
  top->uart_rx_valid       = 0;
  top->uart_rx_flit        = 0;
  top->telemetry_ready     = 1;
  top->telemetry_token     = 1;
  top->fame_mem_drain_en   = 0;
  top->fame_mem_drain_sel  = 0;
  top->fame_mem_drain_addr = 0;
  top->fame_mem_drain_word = 0;
  top->eval();

  // Race-free T0 state injection (clock held LOW during posedge zoomie_load_pulse)
  top->zoomie_load_pulse = 1;
  top->eval();
  top->zoomie_load_pulse = 0;
  top->eval();
  tfp->dump(simTime++);

  uint64_t outMismatches = 0;
  uint64_t dramTxMatched = 0;
  uint64_t uartTxMatched = 0;
  uint64_t telMatched    = 0;
  std::string uartReplayStr;

  for (size_t i = 0; i < stim.size(); ++i) {
    const auto& s = stim[i];
    const auto& g = gold[i];

    // Drive exact recorded cycle-t boundary stimulus
    top->reset               = s.reset;
    top->dram_rx_valid       = s.dram_rx_valid;
    top->dram_rx_flit        = s.dram_rx_flit;
    top->uart_rx_valid       = s.uart_rx_valid;
    top->uart_rx_flit        = s.uart_rx_flit;
    top->telemetry_ready     = s.telemetry_ready;
    top->telemetry_token     = s.telemetry_token;
    top->fame_mem_drain_en   = s.fame_mem_drain_en;
    top->fame_mem_drain_sel  = s.fame_mem_drain_sel;
    top->fame_mem_drain_addr = s.fame_mem_drain_addr;
    top->fame_mem_drain_word = s.fame_mem_drain_word;
    top->eval();

    // Sample & compare combinational outputs BEFORE posedge clock (matching bridge target_fire capture!)
    const uint8_t  gotDramV = top->dram_tx_valid & 1;
    const uint64_t gotDramF = top->dram_tx_flit;
    const uint8_t  gotUartV = top->uart_tx_valid & 1;
    const uint64_t gotUartF = top->uart_tx_flit & 0xFFULL;
    const uint8_t  gotTelV  = top->telemetry_valid & 1;
    const uint64_t gotTelF  = top->telemetry_flit;

    bool okCyc = true;
    if (gotDramV != g.dram_tx_valid || (g.dram_tx_valid && gotDramF != g.dram_tx_flit)) {
      okCyc = false;
      if (outMismatches < 24) {
        std::printf("[OUT MISMATCH cyc=%lu] DRAM_TX: sim=(%u, 0x%016lx) hw=(%u, 0x%016lx)\n",
                    s.cycle, gotDramV, gotDramF, g.dram_tx_valid, g.dram_tx_flit);
      }
    } else if (g.dram_tx_valid) {
      dramTxMatched++;
    }

    if (gotUartV != g.uart_tx_valid || (g.uart_tx_valid && gotUartF != (g.uart_tx_flit & 0xFFULL))) {
      okCyc = false;
      if (outMismatches < 24) {
        std::printf("[OUT MISMATCH cyc=%lu] UART_TX: sim=(%u, 0x%02lx) hw=(%u, 0x%02lx)\n",
                    s.cycle, gotUartV, gotUartF, g.uart_tx_valid, g.uart_tx_flit & 0xFFULL);
      }
    } else if (g.uart_tx_valid) {
      uartTxMatched++;
      uartReplayStr.push_back(static_cast<char>(gotUartF & 0xFF));
    }

    if (gotTelV != g.telemetry_valid || (g.telemetry_valid && gotTelF != g.telemetry_flit)) {
      okCyc = false;
      if (outMismatches < 24) {
        std::printf("[OUT MISMATCH cyc=%lu] TEL: sim=(%u, 0x%016lx) hw=(%u, 0x%016lx)\n",
                    s.cycle, gotTelV, gotTelF, g.telemetry_valid, g.telemetry_flit);
      }
    } else if (g.telemetry_valid) {
      telMatched++;
    }

    if (!okCyc) outMismatches++;

    // Advance 1 full target clock cycle and dump VCD waveform
    tfp->dump(simTime++);
    top->clock              = 1;
    top->fame_mem_drain_clk = 1;
    top->eval();
    tfp->dump(simTime++);
    top->clock              = 0;
    top->fame_mem_drain_clk = 0;
    top->eval();
    tfp->dump(simTime++);
  }

  // Trigger T1 golden state verification against 2nd real VU13P ICAPE3 snapshot
  top->zoomie_verify_pulse = 1;
  top->eval();
  top->zoomie_verify_pulse = 0;
  top->eval();

  const uint32_t t1Checked    = top->zoomie_t1_checked;
  const uint32_t t1Mismatches = top->zoomie_t1_mismatches;

  tfp->close();
  delete tfp;
  delete top;

  std::printf("\n=== Zoomie Waveform Replay Report [%s] ===\n", kModeName);
  std::printf("Window Cycles       : %zu (T0=%lu -> T1=%lu)\n", stim.size(), stim.front().cycle, stim.back().cycle + 1);
  std::printf("Matched HW Events   : dram_tx=%lu uart_tx=%lu (%s) telemetry=%lu\n",
              dramTxMatched, uartTxMatched, uartReplayStr.c_str(), telMatched);
  std::printf("Output Mismatches   : %lu / %zu cycles\n", outMismatches, stim.size());
  std::printf("T1 State Verify     : %u / %u bits matched (%u mismatches)\n",
              t1Checked - t1Mismatches, t1Checked, t1Mismatches);
  std::printf("VCD Waveform        : %s\n", vcdPath.c_str());

  if (outMismatches != 0 || t1Mismatches != 0 || t1Checked == 0) {
    std::printf("FAIL: Zoomie replay verification failed!\n");
    return 1;
  }
  std::printf("PASS: 100%% cycle-accurate outputs AND 100%% bit-exact T1 state match against real VU13P silicon!\n");
  return 0;
}
