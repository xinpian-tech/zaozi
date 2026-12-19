// SPDX-License-Identifier: Apache-2.0
#pragma once

#include "simif.hpp"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace zaozi::fame {

/** FireSim-style Host DRAM Bridge speaking Syntheke `FameTokenFlitProtocol("Axi4LiteMem")`.
  *
  * Models configurable DRAM response latency (`latency_cycles`) and holds host-backed RAM loaded with the RISC-V binary.
  * Protocol matches `FameAxi4LiteMemBridge`:
  *   - TX `[63:62] == 00`: READ_REQ (`[31:0] = addr`)
  *   - TX `[63:62] == 01`: WRITE_ADDR (`[35:32] = strb`, `[31:0] = addr`)
  *   - TX `[63:62] == 10`: WRITE_DATA (`[31:0] = wdata`)
  *   - RX `[63:62] == 00`: READ_RESP (`[33:32] = rresp`, `[31:0] = rdata`)
  *   - RX `[63:62] == 01`: WRITE_RESP (`[33:32] = bresp`)
  */
class DramBridge {
public:
  explicit DramBridge(size_t mem_bytes = 1024 * 1024, uint64_t latency_cycles = 8)
      : mem_(mem_bytes, 0), latency_(latency_cycles) {}

  void load_binary(const std::string& path, uint32_t base_addr = 0) {
    std::ifstream ifs(path, std::ios::binary);
    if (!ifs) {
      throw std::runtime_error("DramBridge: failed to open binary: " + path);
    }
    ifs.seekg(0, std::ios::end);
    const auto sz = static_cast<size_t>(ifs.tellg());
    ifs.seekg(0, std::ios::beg);
    if (base_addr + sz > mem_.size()) {
      throw std::runtime_error("DramBridge: binary exceeds backing memory size");
    }
    ifs.read(reinterpret_cast<char*>(mem_.data() + base_addr), static_cast<std::streamsize>(sz));
    std::fprintf(stderr, "[DramBridge] Loaded %zu bytes from %s at 0x%08x (latency=%llu cycles)\n",
                 sz, path.c_str(), base_addr, static_cast<unsigned long long>(latency_));
  }

  FlitBeat next_rx(uint64_t target_cycle) {
    if (!resp_q_.empty() && resp_q_.front().ready_cycle <= target_cycle) {
      FlitBeat b{true, resp_q_.front().flit};
      resp_q_.pop_front();
      return b;
    }
    return FlitBeat{false, 0};
  }

  void on_tx(uint64_t target_cycle, const FlitBeat& tx) {
    if (!tx.valid) return;
    const uint32_t tag = static_cast<uint32_t>((tx.flit >> 62) & 0x3ULL);
    if (tag == 0) {
      // READ_REQ
      const uint32_t addr = static_cast<uint32_t>(tx.flit & 0xFFFFFFFFULL);
      uint32_t data = 0;
      uint32_t resp = 0;
      if (addr + 4 <= mem_.size()) {
        const uint32_t aligned = addr & ~0x3U;
        std::memcpy(&data, mem_.data() + aligned, 4);
      } else {
        resp = 2; // SLVERR
      }
      reads_++;
      const uint64_t flit = (0ULL << 62) | (static_cast<uint64_t>(resp & 3U) << 32) | data;
      resp_q_.push_back(PendingResp{target_cycle + latency_, flit});
    } else if (tag == 1) {
      // WRITE_ADDR
      pending_wr_addr_  = static_cast<uint32_t>(tx.flit & 0xFFFFFFFFULL);
      pending_wr_strb_  = static_cast<uint32_t>((tx.flit >> 32) & 0xFULL);
      pending_wr_valid_ = true;
    } else if (tag == 2) {
      // WRITE_DATA
      const uint32_t wdata = static_cast<uint32_t>(tx.flit & 0xFFFFFFFFULL);
      uint32_t resp = 0;
      if (pending_wr_valid_ && pending_wr_addr_ + 4 <= mem_.size()) {
        const uint32_t aligned = pending_wr_addr_ & ~0x3U;
        for (int i = 0; i < 4; ++i) {
          if ((pending_wr_strb_ >> i) & 1U) {
            mem_[aligned + i] = static_cast<uint8_t>((wdata >> (i * 8)) & 0xFFU);
          }
        }
      } else {
        resp = 2; // SLVERR
      }
      pending_wr_valid_ = false;
      writes_++;
      const uint64_t flit = (1ULL << 62) | (static_cast<uint64_t>(resp & 3U) << 32);
      resp_q_.push_back(PendingResp{target_cycle + latency_, flit});
    }
  }

  uint64_t read_count() const { return reads_; }
  uint64_t write_count() const { return writes_; }

private:
  struct PendingResp {
    uint64_t ready_cycle;
    uint64_t flit;
  };

  std::vector<uint8_t>    mem_;
  uint64_t                latency_;
  std::deque<PendingResp> resp_q_;
  bool                    pending_wr_valid_ = false;
  uint32_t                pending_wr_addr_  = 0;
  uint32_t                pending_wr_strb_  = 0;
  uint64_t                reads_            = 0;
  uint64_t                writes_           = 0;
};

} // namespace zaozi::fame
