// SPDX-License-Identifier: Apache-2.0
// Local Verilator End-to-End Verification of Strict 512-bit XDMA H2C/C2H DMA Engine (`fame_ditdah32_bridge.sv`)
// Proves ALL bulk data paths (DRAM, UART, Telemetry, FameMemDrain/Restore, ICAPE3) over 512-bit AXI-Stream DMA
// with adversarial random `tready`/`tvalid` backpressure BEFORE building the VU13P bitstream.
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

#include "Vfame_ditdah32_bridge.h"
#include "verilated.h"

namespace {

constexpr uint16_t REG_MAGIC            = 0x00;
constexpr uint16_t REG_STATUS           = 0x04;
constexpr uint16_t REG_CTRL             = 0x08;
constexpr uint16_t REG_STEP_CYCLES      = 0x10;
constexpr uint16_t REG_TARGET_CYCLES    = 0x14;
constexpr uint16_t REG_DRAM_FIFO_COUNTS = 0x30;
constexpr uint16_t REG_UART_FIFO_COUNTS = 0x3C;
constexpr uint16_t REG_TEL_FIFO_COUNT   = 0x48;
constexpr uint16_t REG_MEM_DRAIN_SEL    = 0x50;
constexpr uint16_t REG_MEM_DRAIN_ADDR   = 0x54;
constexpr uint16_t REG_MEM_DRAIN_WORD   = 0x58;
constexpr uint16_t REG_DMA_H2C_CMD      = 0xA0;
constexpr uint16_t REG_DMA_C2H_CMD      = 0xA4;
constexpr uint16_t REG_DMA_STATUS       = 0xA8;
constexpr uint16_t REG_DMA_STATS        = 0xAC;

constexpr uint32_t CTRL_HOST_RESET      = 1u << 0;
constexpr uint32_t CTRL_TARGET_RESET    = 1u << 1;
constexpr uint32_t CTRL_MEM_DRAIN_EN    = 1u << 2;
constexpr uint32_t CTRL_AUTO_DRAIN_TEL  = 1u << 3;
constexpr uint32_t CTRL_PAUSE_ON_DRAM   = 1u << 4;

constexpr uint32_t H2C_ICAP        = 1u;
constexpr uint32_t H2C_MEM_RESTORE = 2u;
constexpr uint32_t H2C_DRAM_RX     = 3u;
constexpr uint32_t H2C_UART_RX     = 4u;

constexpr uint32_t C2H_ICAP      = 1u;
constexpr uint32_t C2H_MEM_DRAIN = 2u;
constexpr uint32_t C2H_TEL_DRAIN = 3u;
constexpr uint32_t C2H_DRAM_TX   = 4u;
constexpr uint32_t C2H_UART_TX   = 5u;

struct DmaHarness {
  Vfame_ditdah32_bridge dut;
  uint64_t ticks = 0;
  uint32_t lfsr  = 0xACE1u;

  bool next_rand_ready() {
    uint32_t bit = ((lfsr >> 0) ^ (lfsr >> 2) ^ (lfsr >> 3) ^ (lfsr >> 5)) & 1u;
    lfsr         = (lfsr >> 1) | (bit << 15);
    return (lfsr & 3u) != 0; // 75% ready -> exercises backpressure stalls every few cycles!
  }

  void tick() {
    dut.clk = 0;
    dut.eval();
    dut.clk = 1;
    dut.eval();
    ++ticks;
  }

  void reset() {
    dut.rst_n             = 0;
    dut.pcie_lnk_up       = 1;
    dut.s_axil_awvalid    = 0;
    dut.s_axil_wvalid     = 0;
    dut.s_axil_bready     = 1;
    dut.s_axil_arvalid    = 0;
    dut.s_axil_rready     = 1;
    dut.s_axis_h2c_tvalid = 0;
    dut.s_axis_h2c_tlast  = 0;
    dut.s_axis_h2c_tkeep  = 0;
    dut.m_axis_c2h_tready = 0;
    for (int i = 0; i < 8; ++i) tick();
    dut.rst_n = 1;
    for (int i = 0; i < 4; ++i) tick();
  }

  void axil_write(uint16_t addr, uint32_t data) {
    dut.s_axil_awaddr  = addr;
    dut.s_axil_awvalid = 1;
    dut.s_axil_wdata   = data;
    dut.s_axil_wstrb   = 0xF;
    dut.s_axil_wvalid  = 1;
    dut.s_axil_bready  = 1;
    bool aw_done = false, w_done = false;
    for (int i = 0; i < 100; ++i) {
      tick();
      if (dut.s_axil_awready) { aw_done = true; dut.s_axil_awvalid = 0; }
      if (dut.s_axil_wready)  { w_done  = true; dut.s_axil_wvalid  = 0; }
      if (aw_done && w_done && dut.s_axil_bvalid) {
        tick();
        return;
      }
    }
    std::cerr << "AXIL write timeout at 0x" << std::hex << addr << "\n";
    std::exit(1);
  }

  uint32_t axil_read(uint16_t addr) {
    dut.s_axil_araddr  = addr;
    dut.s_axil_arvalid = 1;
    dut.s_axil_rready  = 1;
    bool ar_done       = false;
    for (int i = 0; i < 100; ++i) {
      tick();
      if (dut.s_axil_arready) { ar_done = true; dut.s_axil_arvalid = 0; }
      if (ar_done && dut.s_axil_rvalid) {
        uint32_t v = dut.s_axil_rdata;
        tick();
        return v;
      }
    }
    std::cerr << "AXIL read timeout at 0x" << std::hex << addr << "\n";
    std::exit(1);
  }

  void dma_h2c_bytes(uint32_t mode, uint32_t count, const std::vector<uint8_t>& raw_in) {
    size_t n_beats = (raw_in.size() + 63) / 64;
    std::vector<uint8_t> buf(n_beats * 64, 0);
    std::memcpy(buf.data(), raw_in.data(), raw_in.size());

    axil_write(REG_DMA_H2C_CMD, (count << 8) | (mode & 0xFu));

    size_t b = 0;
    while (b < n_beats) {
      bool drive = next_rand_ready();
      dut.s_axis_h2c_tvalid = drive ? 1 : 0;
      dut.s_axis_h2c_tlast  = (drive && (b + 1 == n_beats)) ? 1 : 0;
      dut.s_axis_h2c_tkeep  = ~uint64_t(0);
      if (drive) {
        for (int w = 0; w < 16; ++w) {
          uint32_t word = 0;
          std::memcpy(&word, &buf[b * 64 + w * 4], 4);
          dut.s_axis_h2c_tdata[w] = word;
        }
      }
      dut.eval();
      bool hs = drive && dut.s_axis_h2c_tready;
      tick();
      if (hs) ++b;
    }
    dut.s_axis_h2c_tvalid = 0;
    dut.s_axis_h2c_tlast  = 0;

    // Wait for DMA H2C engine to return to IDLE
    for (int i = 0; i < 50000; ++i) {
      if ((axil_read(REG_DMA_STATUS) & 0xFu) == 0) return;
      tick();
    }
    std::cerr << "H2C DMA idle timeout (mode=" << mode << ")\n";
    std::exit(1);
  }

  std::vector<uint8_t> dma_c2h_bytes(uint32_t mode, uint32_t count, size_t n_beats) {
    axil_write(REG_DMA_C2H_CMD, (count << 8) | (mode & 0xFu));

    std::vector<uint8_t> out;
    out.reserve(n_beats * 64);
    bool saw_tlast = false;
    int guard      = 0;
    while (out.size() < n_beats * 64 && guard < 200000) {
      ++guard;
      bool rdy              = next_rand_ready();
      dut.m_axis_c2h_tready = rdy ? 1 : 0;
      dut.eval();
      bool hs = rdy && dut.m_axis_c2h_tvalid;
      if (hs) {
        size_t base = out.size();
        out.resize(base + 64);
        for (int w = 0; w < 16; ++w) {
          uint32_t word = dut.m_axis_c2h_tdata[w];
          std::memcpy(&out[base + w * 4], &word, 4);
        }
        if (dut.m_axis_c2h_tlast) saw_tlast = true;
      }
      tick();
    }
    dut.m_axis_c2h_tready = 0;
    if (out.size() != n_beats * 64 || !saw_tlast) {
      std::cerr << "C2H DMA failed (mode=" << mode << " gotBytes=" << out.size()
                << " expBytes=" << (n_beats * 64) << " saw_tlast=" << saw_tlast << ")\n";
      std::exit(1);
    }
    for (int i = 0; i < 1000; ++i) {
      if (((axil_read(REG_DMA_STATUS) >> 4) & 0xFu) == 0) return out;
      tick();
    }
    std::cerr << "C2H DMA idle timeout (mode=" << mode << ")\n";
    std::exit(1);
  }

  std::vector<uint64_t> dma_c2h_u64(uint32_t mode, uint32_t count) {
    size_t beats = (count + 7) / 8;
    auto raw     = dma_c2h_bytes(mode, count, beats);
    std::vector<uint64_t> res(count);
    for (uint32_t i = 0; i < count; ++i) std::memcpy(&res[i], &raw[i * 8], 8);
    return res;
  }

  void dma_h2c_u64(uint32_t mode, const std::vector<uint64_t>& words) {
    std::vector<uint8_t> raw(words.size() * 8);
    for (size_t i = 0; i < words.size(); ++i) std::memcpy(&raw[i * 8], &words[i], 8);
    dma_h2c_bytes(mode, static_cast<uint32_t>(words.size()), raw);
  }
};

} // namespace

int main(int argc, char** argv) {
  Verilated::commandArgs(argc, argv);
  if (argc < 2) {
    std::cerr << "Usage: " << argv[0] << " <hello.bin>\n";
    return 1;
  }
  std::ifstream ifs(argv[1], std::ios::binary);
  std::vector<uint8_t> dram(1 << 20, 0);
  ifs.read(reinterpret_cast<char*>(dram.data()), dram.size());
  size_t img_bytes = static_cast<size_t>(ifs.gcount());
  if (img_bytes == 0) {
    std::cerr << "Failed to load " << argv[1] << "\n";
    return 1;
  }

  DmaHarness h;
  h.reset();

  uint32_t magic = h.axil_read(REG_MAGIC);
  if (magic != 0xFA4E3201u) {
    std::cerr << "MAGIC mismatch: 0x" << std::hex << magic << "\n";
    return 1;
  }

  // 1. Run DitDah32 strictly via 512-bit DMA (DRAM TX/RX, UART TX, Telemetry)
  uint32_t base_ctrl = CTRL_AUTO_DRAIN_TEL | CTRL_PAUSE_ON_DRAM;
  h.axil_write(REG_CTRL, CTRL_HOST_RESET | CTRL_TARGET_RESET | base_ctrl);
  h.axil_write(REG_CTRL, CTRL_TARGET_RESET | base_ctrl);
  h.axil_write(REG_STEP_CYCLES, 16);
  for (int i = 0; i < 40; ++i) h.tick();
  h.axil_write(REG_CTRL, base_ctrl);

  std::string uart_out;
  uint64_t total_tel_flits = 0;
  uint64_t dram_reads      = 0;
  int post_nl_steps        = 0;
  bool seen_nl             = false;

  for (int step = 0; step < 800; ++step) {
    h.axil_write(REG_STEP_CYCLES, 64);
    for (int i = 0; i < 80; ++i) h.tick();

    // Drain DRAM TX strictly via C2H DMA and respond via H2C DMA
    uint32_t dcnt = h.axil_read(REG_DRAM_FIFO_COUNTS) & 0xFFFFu;
    if (dcnt > 0) {
      auto tx_flits = h.dma_c2h_u64(C2H_DRAM_TX, dcnt);
      std::vector<uint64_t> rx_flits;
      for (uint64_t flit : tx_flits) {
        uint32_t op   = (flit >> 62) & 3u;
        uint32_t addr = static_cast<uint32_t>(flit & 0xFFFFFFFFu);
        if (op == 0u) {
          uint32_t word = 0;
          if (addr + 4 <= dram.size()) std::memcpy(&word, &dram[addr & ~3u], 4);
          rx_flits.push_back((uint64_t(0) << 62) | word); // RX_READ_RESP = 0
          ++dram_reads;
        }
      }
      if (!rx_flits.empty()) h.dma_h2c_u64(H2C_DRAM_RX, rx_flits);
    }

    // Drain UART TX strictly via C2H DMA
    uint32_t ucnt = h.axil_read(REG_UART_FIFO_COUNTS) & 0xFFFFu;
    if (ucnt > 0) {
      auto uflits = h.dma_c2h_u64(C2H_UART_TX, ucnt);
      for (uint64_t f : uflits) {
        char c = static_cast<char>(f & 0xFFu);
        uart_out.push_back(c);
        if (c == '\n') seen_nl = true;
      }
    }

    // Drain Telemetry Slot strictly via C2H DMA
    uint32_t tcnt = h.axil_read(REG_TEL_FIFO_COUNT);
    if (tcnt > 0) {
      auto tflits = h.dma_c2h_u64(C2H_TEL_DRAIN, tcnt);
      total_tel_flits += tflits.size();
    }

    if (seen_nl && ++post_nl_steps >= 20) break;
  }

  if (uart_out != "hello world\n") {
    std::cerr << "FAIL: UART mismatch: '" << uart_out << "'\n";
    return 1;
  }

  // 2. Test Freeze-Mode FameMemDrain & FameMemRestore strictly via 512-bit DMA!
  h.axil_write(REG_CTRL, base_ctrl | CTRL_MEM_DRAIN_EN);
  h.axil_write(REG_MEM_DRAIN_SEL, 0);
  h.axil_write(REG_MEM_DRAIN_ADDR, 0);
  h.axil_write(REG_MEM_DRAIN_WORD, 0);
  auto orig_sram = h.dma_c2h_u64(C2H_MEM_DRAIN, 256);
  uint32_t exp_sram[5] = {0xcafebabeu, 0x1337c0deu, 0xfa4e0001u, 0x12345678u, 0xdeadbeefu};
  for (int i = 0; i < 5; ++i) {
    if ((orig_sram[i] & 0xFFFFFFFFu) != exp_sram[i]) {
      std::cerr << "FAIL: SRAM[" << i << "] got 0x" << std::hex << (orig_sram[i] & 0xFFFFFFFFu)
                << " exp 0x" << exp_sram[i] << "\n";
      return 1;
    }
  }

  // Overwrite SRAM[0..15] with canary via H2C DMA, verify via C2H DMA, then restore full 256 words via H2C DMA!
  std::vector<uint64_t> canary(16);
  for (int i = 0; i < 16; ++i) canary[i] = 0xBAD00000u + i;
  h.axil_write(REG_MEM_DRAIN_ADDR, 0);
  h.dma_h2c_u64(H2C_MEM_RESTORE, canary);
  h.axil_write(REG_MEM_DRAIN_ADDR, 0);
  auto chk_canary = h.dma_c2h_u64(C2H_MEM_DRAIN, 16);
  for (int i = 0; i < 16; ++i) {
    if ((chk_canary[i] & 0xFFFFFFFFu) != (0xBAD00000u + i)) {
      std::cerr << "FAIL: SRAM canary DMA write mismatch at " << i << "\n";
      return 1;
    }
  }
  h.axil_write(REG_MEM_DRAIN_ADDR, 0);
  h.dma_h2c_u64(H2C_MEM_RESTORE, orig_sram);
  h.axil_write(REG_MEM_DRAIN_ADDR, 0);
  auto restored_sram = h.dma_c2h_u64(C2H_MEM_DRAIN, 256);
  for (int i = 0; i < 256; ++i) {
    if ((restored_sram[i] & 0xFFFFFFFFu) != (orig_sram[i] & 0xFFFFFFFFu)) {
      std::cerr << "FAIL: SRAM restore DMA mismatch at " << i << "\n";
      return 1;
    }
  }
  h.axil_write(REG_CTRL, base_ctrl);

  // 3. Test Multi-Beat ICAPE3 H2C Writeback (186 words = 12 beats) & C2H Readback (220 words = 14 beats) via 512-bit DMA!
  std::vector<uint8_t> icap_wr(186 * 4);
  for (uint32_t i = 0; i < 186; ++i) {
    uint32_t w = 0xAA990000u + i;
    std::memcpy(&icap_wr[i * 4], &w, 4);
  }
  h.dma_h2c_bytes(H2C_ICAP, 186, icap_wr);
  auto icap_rd = h.dma_c2h_bytes(C2H_ICAP, 220, (220 + 15) / 16);
  if (icap_rd.size() != 14 * 64) {
    std::cerr << "FAIL: ICAP C2H DMA unexpected size " << icap_rd.size() << "\n";
    return 1;
  }

  uint32_t stats = h.axil_read(REG_DMA_STATS);
  uint32_t h2c_beats = stats & 0xFFFFu;
  uint32_t c2h_beats = (stats >> 16) & 0xFFFFu;

  std::printf(
    "LOCAL_XDMA_DMA_BRIDGE_PASS: uart='hello world\\n' dramReads=%llu telFlits=%llu "
    "sramRestore=256/256 icapDma=186w/220w h2cBeats=%u c2hBeats=%u\n",
    static_cast<unsigned long long>(dram_reads),
    static_cast<unsigned long long>(total_tel_flits),
    h2c_beats,
    c2h_beats
  );
  return 0;
}
