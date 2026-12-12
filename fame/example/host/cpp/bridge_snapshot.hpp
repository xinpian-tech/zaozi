// SPDX-License-Identifier: Apache-2.0
#pragma once

#include "simif.hpp"

#include <cstdint>
#include <cstdio>
#include <vector>

namespace zaozi::fame {

/** Freeze-Mode unified `firrtl.mem` (`FameMemDrain`) readout driver. */
class SnapshotDriver {
public:
  static std::vector<uint32_t> drain_sram_256x32(SimIf& sim, uint32_t count = 16) {
    std::vector<uint32_t> out;
    out.reserve(count);
    sim.set_mem_drain_enable(true);
    for (uint32_t a = 0; a < count; ++a) {
      const uint64_t chunk = sim.read_mem_drain_word(0, a, 0);
      out.push_back(static_cast<uint32_t>(chunk & 0xFFFFFFFFULL));
    }
    sim.set_mem_drain_enable(false);
    return out;
  }

  static void restore_sram_256x32(SimIf& sim, const std::vector<uint32_t>& words) {
    sim.set_mem_drain_enable(true);
    for (uint32_t a = 0; a < words.size(); ++a) {
      sim.write_mem_drain_word(0, a, 0, static_cast<uint64_t>(words[a]));
    }
    sim.set_mem_drain_enable(false);
  }
};

} // namespace zaozi::fame
