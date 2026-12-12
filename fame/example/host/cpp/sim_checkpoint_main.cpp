// SPDX-License-Identifier: Apache-2.0
// Software RTL Simulation -> Real FPGA Hot-Switch Checkpoint Exporter (Verilator 5.050).
// Runs untouched original Zaozi RTL (`DitDah32FameTop.sv`) from cycle 0 to `T0`, then exports a complete
// `sim_rtl_checkpoint.json` (all original RTL registers + SRAM + DRAM/UART/Telemetry host bridge state)
// ready for `ZoomieCli sim-to-fpga` -> `firesim_host.py --restore-checkpoint` on real VU13P silicon!
//
// Usage:
//   ./sim_checkpoint --image <hello.bin> --om <fame_om.json> --target-cycle <T0> --out <sim_ckpt.json>

#include "bridge_telemetry.hpp"
#include "Vsim_checkpoint_tb.h"
#include "verilated.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <optional>
#include <sstream>
#include <string>
#include <vector>

using namespace zaozi::fame;

namespace {

class LockstepDramBridge {
public:
  static constexpr uint64_t TX_READ_REQ   = 0;
  static constexpr uint64_t TX_WRITE_ADDR = 1;
  static constexpr uint64_t TX_WRITE_DATA = 2;
  static constexpr uint64_t RX_READ_RESP  = 0;
  static constexpr uint64_t RX_WRITE_RESP = 1;

  explicit LockstepDramBridge(size_t bytes = 1 << 20) : mem_(bytes, 0) {}

  void load_binary(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) {
      std::cerr << "ERROR: cannot open binary: " << path << "\n";
      std::exit(1);
    }
    f.read(reinterpret_cast<char*>(mem_.data()), static_cast<std::streamsize>(mem_.size()));
  }

  std::optional<uint64_t> handle_tx_flit(uint64_t flit) {
    const uint64_t op = (flit >> 62) & 0x3ULL;
    if (op == TX_READ_REQ) {
      const uint32_t addr = static_cast<uint32_t>(flit & 0xFFFFFFFFULL);
      const uint32_t rdata = read_word(addr);
      reads_++;
      return (RX_READ_RESP << 62) | static_cast<uint64_t>(rdata);
    } else if (op == TX_WRITE_ADDR) {
      pending_aw_ = static_cast<uint32_t>(flit & 0xFFFFFFFFULL);
      have_aw_ = true;
    } else if (op == TX_WRITE_DATA) {
      pending_wstrb_ = static_cast<uint8_t>((flit >> 32) & 0xFULL);
      pending_wdata_ = static_cast<uint32_t>(flit & 0xFFFFFFFFULL);
      have_w_ = true;
    }
    if (have_aw_ && have_w_) {
      write_word(pending_aw_, pending_wdata_, pending_wstrb_);
      have_aw_ = false;
      have_w_ = false;
      writes_++;
      return RX_WRITE_RESP << 62;
    }
    return std::nullopt;
  }

  void write_json(std::ostream& os) const {
    os << "{\n";
    os << "      \"have_aw\": " << (have_aw_ ? "true" : "false") << ",\n";
    os << "      \"have_w\": " << (have_w_ ? "true" : "false") << ",\n";
    os << "      \"pending_aw\": " << pending_aw_ << ",\n";
    os << "      \"pending_wdata\": " << pending_wdata_ << ",\n";
    os << "      \"pending_wstrb\": " << static_cast<int>(pending_wstrb_) << ",\n";
    os << "      \"reads\": " << reads_ << ",\n";
    os << "      \"writes\": " << writes_ << ",\n";
    os << "      \"nonzero_words\": {\n";
    bool first = true;
    for (size_t off = 0; off + 4 <= mem_.size(); off += 4) {
      uint32_t w = 0;
      std::memcpy(&w, mem_.data() + off, 4);
      if (w != 0) {
        if (!first) os << ",\n";
        first = false;
        char buf[64];
        std::snprintf(buf, sizeof(buf), "        \"0x%08zx\": \"0x%08x\"", off, w);
        os << buf;
      }
    }
    os << "\n      }\n    }";
  }

  uint64_t reads() const { return reads_; }
  uint64_t writes() const { return writes_; }

private:
  uint32_t read_word(uint32_t addr) const {
    const size_t off = addr & ~0x3U;
    if (off + 4 <= mem_.size()) {
      uint32_t v = 0;
      std::memcpy(&v, mem_.data() + off, 4);
      return v;
    }
    return 0;
  }

  void write_word(uint32_t addr, uint32_t data, uint8_t strb) {
    const size_t off = addr & ~0x3U;
    if (off + 4 <= mem_.size()) {
      for (int i = 0; i < 4; ++i) {
        if ((strb >> i) & 1) mem_[off + i] = static_cast<uint8_t>((data >> (i * 8)) & 0xFFU);
      }
    }
  }

  std::vector<uint8_t> mem_;
  bool                 have_aw_       = false;
  bool                 have_w_        = false;
  uint32_t             pending_aw_    = 0;
  uint32_t             pending_wdata_ = 0;
  uint8_t              pending_wstrb_ = 0;
  uint64_t             reads_         = 0;
  uint64_t             writes_        = 0;
};

std::string jsonEscape(const std::string& s) {
  std::string out;
  for (char c : s) {
    if (c == '\\') out += "\\\\";
    else if (c == '"') out += "\\\"";
    else if (c == '\n') out += "\\n";
    else if (c == '\r') out += "\\r";
    else if (c == '\t') out += "\\t";
    else out += c;
  }
  return out;
}

}  // namespace

int main(int argc, char** argv) {
  std::string binPath;
  std::string omPath;
  std::string outJsonPath;
  uint64_t    targetCycle = 500;

  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--image" && i + 1 < argc)             binPath     = argv[++i];
    else if (a == "--om" && i + 1 < argc)           omPath      = argv[++i];
    else if (a == "--out" && i + 1 < argc)          outJsonPath = argv[++i];
    else if (a == "--target-cycle" && i + 1 < argc) targetCycle = std::stoull(argv[++i]);
  }
  if (binPath.empty() || omPath.empty() || outJsonPath.empty()) {
    std::cerr << "Usage: " << argv[0]
              << " --image <hello.bin> --om <fame_om.json> --target-cycle <T0> --out <sim_ckpt.json>\n";
    return 2;
  }

  Verilated::commandArgs(argc, argv);
  auto* top = new Vsim_checkpoint_tb;
  LockstepDramBridge dram;
  dram.load_binary(binPath);
  TelemetryDriver tel;
  tel.load_om_json(omPath);

  auto tick = [&]() {
    top->clock              = 1;
    top->fame_mem_drain_clk = 1;
    top->eval();
    top->clock              = 0;
    top->fame_mem_drain_clk = 0;
    top->eval();
  };

  top->clock               = 0;
  top->fame_mem_drain_clk  = 0;
  top->reset               = 1;
  top->zoomie_dump_pulse   = 0;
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

  // 1. Step 8 target cycles in reset (matching VU13P firesim_host.py exact reset length!)
  for (int i = 0; i < 8; ++i) tick();
  top->reset = 0;
  top->eval();

  // 2. Run untouched original Zaozi RTL from cycle 8 -> targetCycle with exact 1-cycle DRAM lockstep!
  std::optional<uint64_t> pendingRx;
  std::string             uartChars;
  uint64_t                curCycle = 8;
  uint64_t                telBeats = 0;

  while (curCycle < targetCycle) {
    top->dram_rx_valid = pendingRx.has_value() ? 1 : 0;
    top->dram_rx_flit  = pendingRx.value_or(0ULL);
    pendingRx.reset();
    top->eval();

    if (top->dram_tx_valid) {
      pendingRx = dram.handle_tx_flit(top->dram_tx_flit);
    }
    if (top->uart_tx_valid) {
      uartChars.push_back(static_cast<char>(top->uart_tx_flit & 0xFFULL));
    }
    if (top->telemetry_valid) {
      telBeats++;
      tel.on_flit(FlitBeat{true, top->telemetry_flit}, false);
    }

    tick();
    curCycle++;
  }

  // 3. Freeze at exact T0 = targetCycle and dump ALL original RTL registers + SRAM!
  top->zoomie_dump_pulse = 1;
  top->eval();
  top->zoomie_dump_pulse = 0;
  top->eval();

  // Read dumped RTL registers TSV (`regBase \t width \t hexVal`)
  std::vector<std::pair<std::string, std::string>> rtlRegs;
  {
    std::ifstream rf(ZOOMIE_RTL_DUMP_FILE);
    if (!rf) {
      std::cerr << "ERROR: cannot read dumped RTL state file: " << ZOOMIE_RTL_DUMP_FILE << "\n";
      return 1;
    }
    std::string line;
    while (std::getline(rf, line)) {
      if (line.empty()) continue;
      std::istringstream iss(line);
      std::string name, widthStr, hexVal;
      if (iss >> name >> widthStr >> hexVal) {
        rtlRegs.emplace_back(name, "0x" + hexVal);
      }
    }
  }

  // Read dumped ScratchpadSram hex words (`$writememh`)
  std::vector<std::string> sramWords;
  {
    std::ifstream sf(ZOOMIE_SRAM_DUMP_FILE);
    std::string tok;
    while (sf >> tok) {
      if (!tok.empty() && tok[0] == '@') continue;
      if (tok.size() >= 2 && tok[0] == '/' && tok[1] == '/') {
        std::string rest;
        std::getline(sf, rest);
        continue;
      }
      uint64_t val = 0;
      try {
        val = std::stoull(tok, nullptr, 16);
      } catch (...) {
        val = 0;
      }
      char buf[32];
      std::snprintf(buf, sizeof(buf), "0x%016lx", val);
      sramWords.emplace_back(buf);
    }
  }

  // Write portable `sim_rtl_checkpoint.json` consumable directly by `ZoomieCli sim-to-fpga`!
  std::ofstream out(outJsonPath);
  out << "{\n";
  out << "  \"topModule\": \"DitDah32FameTop_210637cf\",\n";
  out << "  \"targetCycle\": " << curCycle << ",\n";
  out << "  \"rtlRegisters\": {\n";
  for (size_t i = 0; i < rtlRegs.size(); ++i) {
    out << "    \"" << jsonEscape(rtlRegs[i].first) << "\": \"" << rtlRegs[i].second << "\""
        << (i + 1 < rtlRegs.size() ? "," : "") << "\n";
  }
  out << "  },\n";
  out << "  \"memories\": {\n";
  out << "    \"0\": [\n";
  for (size_t i = 0; i < sramWords.size(); ++i) {
    out << "      \"" << sramWords[i] << "\"" << (i + 1 < sramWords.size() ? "," : "") << "\n";
  }
  out << "    ]\n";
  out << "  },\n";
  out << "  \"hostBridgeState\": {\n";
  out << "    \"dram\": ";
  dram.write_json(out);
  out << ",\n";
  out << "    \"telemetry\": {\n";
  out << "      \"total_flits\": " << tel.total_flits() << ",\n";
  out << "      \"idle_syncs\": 0,\n";
  out << "      \"assert_failures\": [],\n";
  out << "      \"cover_hits\": {\"uart_tx_byte\": " << tel.cover_hits("uart_tx_byte") << "},\n";
  out << "      \"retired_pcs\": [";
  const auto& pcs = tel.retired_pcs();
  for (size_t i = 0; i < pcs.size(); ++i) {
    out << pcs[i] << (i + 1 < pcs.size() ? ", " : "");
  }
  out << "],\n";
  out << "      \"print_count\": " << tel.print_flits() << ",\n";
  out << "      \"reconstructed_cycle\": " << curCycle << "\n";
  out << "    },\n";
  out << "    \"uart_chars\": \"" << jsonEscape(uartChars) << "\",\n";
  if (pendingRx.has_value()) {
    char pbuf[32];
    std::snprintf(pbuf, sizeof(pbuf), "\"0x%016lx\"", *pendingRx);
    out << "    \"pending_rx_flit\": " << pbuf << ",\n";
  } else {
    out << "    \"pending_rx_flit\": null,\n";
  }
  out << "    \"tel_hw_beats\": " << telBeats << "\n";
  out << "  }\n";
  out << "}\n";
  out.close();

  std::printf("SIM_CHECKPOINT_OK: cycle=%lu rtlRegs=%zu sramWords=%zu dramReads=%lu uart='%s' telFlits=%lu out=%s\n",
              curCycle, rtlRegs.size(), sramWords.size(), dram.reads(), uartChars.c_str(),
              tel.total_flits(), outJsonPath.c_str());
  delete top;
  return 0;
}
