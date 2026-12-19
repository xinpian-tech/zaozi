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
  * Flit layout (`W = 64`, `payloadW = 46`):
  *   - `[63:62]` kind: `00` = IdleSync, `01` = Assert/LtlAssert, `10` = Cover, `11` = Print
  *   - `[61:46]` delta_cycles (16-bit zero-skip delta since previous flit)
  *   - `[45:0]`  payload:
  *       - `Assert`/`Cover`: bitmask of active events
  *       - `Print` (single-beat, `printMultiBeat == false`):
  *           `[45 : 46-idW]` printId + `[45-idW : 0]` packed arg bits
  *       - `Print` (multi-beat, `printMultiBeat == true`):
  *           Header (`[45]=0`):       `[45]=0, [44]=isLast, [43 : 44-idW]=printId, [headArgBits-1 : 0]=args_lo`
  *           Continuation (`[45]=1`): `[45]=1, [44]=isLast, [contArgBits-1 : 0]=args_chunk` (LSB-first)
  */
struct DecodedPrint {
  int                   print_id = 0;
  uint64_t              cycle    = 0;
  std::vector<uint64_t> arg_words; // little-endian 64-bit limbs of reassembled packed arguments
};

class TelemetryDriver {
public:
  void load_om_json(const std::string& om_path) {
    std::ifstream ifs(om_path);
    if (!ifs) return;
    std::string content((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());

    // Parse slot-level print framing metadata from `telemetrySlots`
    auto parse_int_field = [&](const char* key, int fallback) -> int {
      const std::regex re(std::string("\"") + key + R"re("\s*:\s*(\d+))re");
      std::smatch      m;
      return std::regex_search(content, m, re) ? std::stoi(m[1].str()) : fallback;
    };
    auto parse_bool_field = [&](const char* key, bool fallback) -> bool {
      const std::regex re(std::string("\"") + key + R"re("\s*:\s*(true|false))re");
      std::smatch      m;
      return std::regex_search(content, m, re) ? (m[1].str() == "true") : fallback;
    };
    flit_width_         = parse_int_field("flitWidth", 64);
    payload_width_      = flit_width_ > 18 ? (flit_width_ - 18) : 46;
    print_id_width_     = parse_int_field("printIdWidth", 11);
    print_multi_beat_   = parse_bool_field("printMultiBeat", false);
    print_head_arg_bits_ = parse_int_field(
      "printHeadArgBits",
      print_multi_beat_ ? (payload_width_ - 2 - print_id_width_) : (payload_width_ - print_id_width_));
    print_cont_arg_bits_ = parse_int_field(
      "printContArgBits",
      print_multi_beat_ ? (payload_width_ - 2) : 0);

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
    std::fprintf(stderr,
                 "[TelemetryDriver] Loaded OM: %zu asserts, %zu covers, %zu prints "
                 "(flitW=%d, printMultiBeat=%s, idW=%d, headBits=%d, contBits=%d)\n",
                 assert_labels_.size(), cover_labels_.size(), print_formats_.size(),
                 flit_width_, print_multi_beat_ ? "true" : "false",
                 print_id_width_, print_head_arg_bits_, print_cont_arg_bits_);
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
      if (!print_multi_beat_) {
        const uint64_t id_mask  = (print_id_width_ >= 64) ? ~0ULL : ((1ULL << print_id_width_) - 1ULL);
        const uint64_t arg_mask = (print_head_arg_bits_ >= 64) ? ~0ULL : ((1ULL << print_head_arg_bits_) - 1ULL);
        const int      pid      = static_cast<int>((pay >> print_head_arg_bits_) & id_mask);
        const uint64_t arg_val  = pay & arg_mask;
        finish_print(pid, reconstructed_cycle_, {arg_val}, verbose_trace);
      } else {
        const bool is_cont = ((pay >> (payload_width_ - 1)) & 1ULL) != 0;
        const bool is_last = ((pay >> (payload_width_ - 2)) & 1ULL) != 0;
        if (!is_cont) {
          const uint64_t id_mask  = (print_id_width_ >= 64) ? ~0ULL : ((1ULL << print_id_width_) - 1ULL);
          const uint64_t arg_mask = (print_head_arg_bits_ >= 64) ? ~0ULL : ((1ULL << print_head_arg_bits_) - 1ULL);
          cur_print_id_    = static_cast<int>((pay >> print_head_arg_bits_) & id_mask);
          cur_print_cycle_ = reconstructed_cycle_;
          cur_print_words_.clear();
          cur_print_shift_ = 0;
          append_chunk(pay & arg_mask, print_head_arg_bits_);
          in_multi_print_ = !is_last;
          if (is_last) {
            finish_print(cur_print_id_, cur_print_cycle_, cur_print_words_, verbose_trace);
            cur_print_words_.clear();
          }
        } else if (in_multi_print_) {
          const uint64_t chunk_mask = (print_cont_arg_bits_ >= 64) ? ~0ULL : ((1ULL << print_cont_arg_bits_) - 1ULL);
          append_chunk(pay & chunk_mask, print_cont_arg_bits_);
          if (is_last) {
            in_multi_print_ = false;
            finish_print(cur_print_id_, cur_print_cycle_, cur_print_words_, verbose_trace);
            cur_print_words_.clear();
          }
        }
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
  const std::vector<DecodedPrint>& decoded_prints() const { return decoded_prints_; }
  const std::map<std::string, uint64_t>& all_cover_hits() const { return cover_hits_; }

private:
  void append_chunk(uint64_t bits, int nbits) {
    if (nbits <= 0) return;
    const size_t word_idx = cur_print_shift_ / 64;
    const size_t bit_off  = cur_print_shift_ % 64;
    const size_t need     = (cur_print_shift_ + static_cast<size_t>(nbits) + 63) / 64;
    if (cur_print_words_.size() < need) cur_print_words_.resize(need, 0ULL);
    cur_print_words_[word_idx] |= (bits << bit_off);
    if (bit_off != 0 && bit_off + static_cast<size_t>(nbits) > 64) {
      cur_print_words_[word_idx + 1] |= (bits >> (64 - bit_off));
    }
    cur_print_shift_ += static_cast<size_t>(nbits);
  }

  void finish_print(int pid, uint64_t cyc, const std::vector<uint64_t>& words, bool verbose_trace) {
    decoded_prints_.push_back(DecodedPrint{pid, cyc, words});
    const uint32_t pc = words.empty() ? 0U : static_cast<uint32_t>(words[0] & 0xFFFFFFFFULL);
    retired_pcs_.push_back(pc);
    if (verbose_trace && retired_pcs_.size() <= 32) {
      std::fprintf(stderr, "[TelemetryDriver][PRINT id=%d] cyc=%llu retire pc=0x%08x\n",
                   pid, static_cast<unsigned long long>(cyc), pc);
    }
  }

  int                             flit_width_          = 64;
  int                             payload_width_       = 46;
  int                             print_id_width_      = 11;
  bool                            print_multi_beat_    = false;
  int                             print_head_arg_bits_ = 35;
  int                             print_cont_arg_bits_ = 0;

  bool                            in_multi_print_      = false;
  int                             cur_print_id_        = 0;
  uint64_t                        cur_print_cycle_     = 0;
  std::vector<uint64_t>           cur_print_words_;
  size_t                          cur_print_shift_     = 0;

  std::vector<std::string>        assert_labels_;
  std::vector<std::string>        cover_labels_;
  std::map<int, std::string>      print_formats_;
  std::map<std::string, uint64_t> cover_hits_;
  std::vector<uint32_t>           retired_pcs_;
  std::vector<DecodedPrint>       decoded_prints_;
  uint64_t                        reconstructed_cycle_ = 0;
  uint64_t                        total_flits_         = 0;
  uint64_t                        idle_syncs_          = 0;
  uint64_t                        assert_failures_     = 0;
  uint64_t                        cover_flits_         = 0;
  uint64_t                        print_flits_         = 0;
};

} // namespace zaozi::fame
