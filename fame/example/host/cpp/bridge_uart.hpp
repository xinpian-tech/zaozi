// SPDX-License-Identifier: Apache-2.0
#pragma once

#include "simif.hpp"

#include <cstdint>
#include <cstdio>
#include <deque>
#include <string>

namespace zaozi::fame {

/** FireSim-style Host UART Console Bridge speaking Syntheke `FameTokenFlitProtocol("UartSerial")`. */
class UartBridge {
public:
  void enqueue_rx_string(const std::string& s) {
    for (unsigned char c : s) {
      rx_q_.push_back(c);
    }
  }

  FlitBeat next_rx() {
    if (!rx_q_.empty()) {
      const uint8_t b = rx_q_.front();
      rx_q_.pop_front();
      return FlitBeat{true, static_cast<uint64_t>(b)};
    }
    return FlitBeat{false, 0};
  }

  void on_tx(const FlitBeat& tx) {
    if (!tx.valid) return;
    const char ch = static_cast<char>(tx.flit & 0xFFULL);
    captured_.push_back(ch);
    std::fputc(ch, stdout);
    std::fflush(stdout);
  }

  const std::string& captured() const { return captured_; }

private:
  std::deque<uint8_t> rx_q_;
  std::string         captured_;
};

} // namespace zaozi::fame
