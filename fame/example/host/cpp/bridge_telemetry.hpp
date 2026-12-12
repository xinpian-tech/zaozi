// SPDX-License-Identifier: Apache-2.0
#pragma once

#include "simif.hpp"

#include <cstdint>
#include <cstdio>
#include <fstream>
#include <map>
#include <regex>
#include <string>
#include <vector>

namespace zaozi::fame {

/** FAME OM-driven Host Telemetry Decompressor for the strictly separated `FameTelemetrySlot` (`ZeroSkipRleCodec`).
  *
  * Flit layout (`W = 64`):
  *   - `[63:62]` kind: `00` = IdleSync, `01` = Assert/LtlAssert, `10` = Cover, `11` = Print
  *   - `[61:46]` delta_cycles (16-bit zero-skip delta since previous flit)
  *   - `[45:0]`  payload (`Assert`/`Cover` bitmask, or `Print`: `[45:35]` printId + `[34:0]` packed arg bits)
  */
class TelemetryDriver {
public:
  void load_om_json(const std::string& om_path) {
    std::ifstream ifs(om_path);
    if (!ifs) return;
    std::string content((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());

    // Lightweight parser for `events` (Assert vs Cover) and `prints` from CIRCT-evaluated `fame_om.json`
    const std::regex ev_re(
      R"re("id"\s*:\s*(\d+)\s*,\s*"kind"\s*:\s*"([^"]+)"\s*,\s*"moduleName"\s*:\s*"[^"]+"\s*,\s*"instancePath"\s*:\s*"[^"]+"\s*,\s*"label"\s*:\s*"([^"]+)")re");
    for (auto it = std::sregex_iterator(content.begin(), content.end(), ev_re); it != std::sregex_iterator(); ++it) {
      const std::string kind  = (*it)[2].str();
      const std::string label = (*it)[3].str();
      if (kind == "Cover") {
        cover_labels_.push_back(label);
      } else {
        assert_labels_.push_back(label);
      }
    }

    const std::regex pr_re(
      R"re("id"\s*:\s*(\d+)\s*,\s*"moduleName"\s*:\s*"[^"]+"\s*,\s*"instancePath"\s*:\s*"[^"]+"\s*,\s*"name"\s*:\s*"[^"]+"\s*,\s*"formatString"\s*:\s*"([^"]+)")re");
    for (auto it = std::sregex_iterator(content.begin(), content.end(), pr_re); it != std::sregex_iterator(); ++it) {
      const int id = std::stoi((*it)[1].str());
      print_formats_[id] = (*it)[2].str();
    }
    std::fprintf(stderr, "[TelemetryDriver] Loaded OM: %zu asserts, %zu covers, %zu prints\n",
                 assert_labels_.size(), cover_labels_.size(), print_formats_.size());
  }

  void on_flit(const FlitBeat& beat, bool verbose_trace = false) {
    if (!beat.valid) return;
    total_flits_++;
    const uint64_t f     = beat.flit;
    const uint32_t kind  = static_cast<uint32_t>((f >> 62) & 0x3ULL);
    const uint32_t delta = static_cast<uint32_t>((f >> 46) & 0xFFFFULL);
    const uint64_t pay   = f & ((1ULL << 46) - 1ULL);
    reconstructed_cycle_ += static_cast<uint64_t>(delta) + 1ULL;

    if (kind == 0) {
      idle_syncs_++;
    } else if (kind == 1) {
      assert_failures_++;
      for (size_t i = 0; i < assert_labels_.size() && i < 46; ++i) {
        if ((pay >> i) & 1ULL) {
          std::fprintf(stderr, "[TelemetryDriver][ASSERT FAIL] cycle=%llu label=%s (mask=0x%llx)\n",
                       static_cast<unsigned long long>(reconstructed_cycle_),
                       assert_labels_[i].c_str(), static_cast<unsigned long long>(pay));
        }
      }
    } else if (kind == 2) {
      cover_flits_++;
      for (size_t i = 0; i < cover_labels_.size() && i < 46; ++i) {
        if ((pay >> i) & 1ULL) {
          cover_hits_[cover_labels_[i]]++;
        }
      }
    } else if (kind == 3) {
      print_flits_++;
      const int      pid = static_cast<int>((pay >> 35) & 0x7FFULL);
      const uint32_t pc  = static_cast<uint32_t>(pay & 0xFFFFFFFFULL);
      retired_pcs_.push_back(pc);
      if (verbose_trace && retired_pcs_.size() <= 32) {
        std::fprintf(stderr, "[TelemetryDriver][PRINT id=%d] cyc=%llu retire pc=0x%08x\n",
                     pid, static_cast<unsigned long long>(reconstructed_cycle_), pc);
      }
    }
  }

  uint64_t total_flits() const { return total_flits_; }
  uint64_t assert_failures() const { return assert_failures_; }
  uint64_t print_flits() const { return print_flits_; }
  uint64_t cover_hits(const std::string& label) const {
    auto it = cover_hits_.find(label);
    return it == cover_hits_.end() ? 0 : it->second;
  }
  const std::vector<uint32_t>& retired_pcs() const { return retired_pcs_; }
  const std::map<std::string, uint64_t>& all_cover_hits() const { return cover_hits_; }

private:
  std::vector<std::string>        assert_labels_;
  std::vector<std::string>        cover_labels_;
  std::map<int, std::string>      print_formats_;
  std::map<std::string, uint64_t> cover_hits_;
  std::vector<uint32_t>           retired_pcs_;
  uint64_t                        reconstructed_cycle_ = 0;
  uint64_t                        total_flits_         = 0;
  uint64_t                        idle_syncs_          = 0;
  uint64_t                        assert_failures_     = 0;
  uint64_t                        cover_flits_         = 0;
  uint64_t                        print_flits_         = 0;
};

} // namespace zaozi::fame
