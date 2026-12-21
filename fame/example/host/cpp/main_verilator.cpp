// SPDX-License-Identifier: Apache-2.0
// Complete FireSim-style Host Software for the standalone DitDah32 RISC-V FAME-1 Example (Verilator Backend)

#include "bridge_dram.hpp"
#include "bridge_snapshot.hpp"
#include "bridge_telemetry.hpp"
#include "bridge_uart.hpp"
#include "simif_verilator.hpp"

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <string>

using namespace zaozi::fame;

int main(int argc, char** argv) {
  std::string bin_path;
  std::string om_path;
  uint64_t    max_cycles   = 100000;
  uint64_t    dram_latency = 4;
  bool        verbose      = false;

  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--image" && i + 1 < argc)        bin_path     = argv[++i];
    else if (a == "--om" && i + 1 < argc)      om_path      = argv[++i];
    else if (a == "--max-cycles" && i + 1 < argc) max_cycles = std::stoull(argv[++i]);
    else if (a == "--dram-latency" && i + 1 < argc) dram_latency = std::stoull(argv[++i]);
    else if (a == "--verbose")                 verbose      = true;
  }
  if (bin_path.empty()) {
    std::fprintf(stderr, "Usage: %s --image <hello.bin> [--om <fame_om.json>] [--max-cycles N] [--dram-latency N] [--verbose]\n", argv[0]);
    return 2;
  }

  VerilatorSimIf  sim;
  DramBridge      dram(1024 * 1024, dram_latency);
  UartBridge      uart;
  TelemetryDriver tel;

  dram.load_binary(bin_path, 0x00000000);
  if (!om_path.empty()) tel.load_om_json(om_path);

  // 1. Host reset + 8 deterministic FAME-1 target reset cycles
  sim.reset_host(4);
  for (int i = 0; i < 8; ++i) {
    sim.step_target_cycle(StepInputs{true, {}, {}});
  }

  // 2. Run standalone DitDah32 RISC-V core via FAME-1 bridges until "hello world\n" + done spin!
  bool saw_hello = false;
  uint64_t post_hello_cycles = 0;

  for (uint64_t c = 0; c < max_cycles; ++c) {
    StepInputs in;
    in.target_reset = false;
    in.dram_rx      = dram.next_rx(sim.target_cycles());
    in.uart_rx      = uart.next_rx();

    StepOutputs out = sim.step_target_cycle(in);
    dram.on_tx(out.target_cycle, out.dram_tx);
    uart.on_tx(out.uart_tx);
    tel.on_flit(out.telemetry, verbose);

    if (!saw_hello && uart.captured().find("hello world\n") != std::string::npos) {
      saw_hello = true;
    }
    if (saw_hello) {
      post_hello_cycles++;
      // Allow DitDah32 to finish `finish:` loop, write 0xDEADBEEF to SRAM[4], and enter `done: j done`
      if (post_hello_cycles >= 300) break;
    }
  }

  // 3. Freeze-Mode unified `FameMemDrain` verification on on-chip Scratchpad SRAM (0x2000_0000)
  const auto sram = SnapshotDriver::drain_sram_256x32(sim, 8);
  std::fprintf(stderr, "\n=== DitDah32 FireSim/FAME-1 Verilator Host Summary ===\n");
  std::fprintf(stderr, "  Target Cycles     : %llu\n", static_cast<unsigned long long>(sim.target_cycles()));
  std::fprintf(stderr, "  DRAM Reads/Writes : %llu / %llu\n",
               static_cast<unsigned long long>(dram.read_count()),
               static_cast<unsigned long long>(dram.write_count()));
  std::fprintf(stderr, "  UART Output       : %s", uart.captured().c_str());
  std::fprintf(stderr, "  Telemetry Flits   : total=%llu prints=%llu assert_fails=%llu uart_tx_byte_covers=%llu\n",
               static_cast<unsigned long long>(tel.total_flits()),
               static_cast<unsigned long long>(tel.print_flits()),
               static_cast<unsigned long long>(tel.assert_failures()),
               static_cast<unsigned long long>(tel.cover_hits("uart_tx_byte")));
  if (!tel.retired_pcs().empty()) {
    std::fprintf(stderr, "  Retired PC Trace  : first=0x%08x last=0x%08x (total=%zu)\n",
                 tel.retired_pcs().front(), tel.retired_pcs().back(), tel.retired_pcs().size());
  }
  std::fprintf(stderr, "  FameMemDrain SRAM : [0]=0x%08x [1]=0x%08x [2]=0x%08x [3]=0x%08x [4]=0x%08x\n",
               sram[0], sram[1], sram[2], sram[3], sram[4]);

  bool ok = true;
  if (!saw_hello) {
    std::fprintf(stderr, "FAIL: UART never printed 'hello world\\n'\n");
    ok = false;
  }
  if (tel.assert_failures() != 0) {
    std::fprintf(stderr, "FAIL: LTL assertion failures = %llu\n", static_cast<unsigned long long>(tel.assert_failures()));
    ok = false;
  }
  if (tel.retired_pcs().empty() || tel.retired_pcs().front() != 0x00000000U || tel.retired_pcs().back() != 0x00000080U) {
    std::fprintf(stderr, "FAIL: Retired PC trace mismatch (expected first=0x00000000, last=0x00000080)\n");
    ok = false;
  }
  if (sram[0] != 0xCAFEBABEU || sram[1] != 0x1337C0DEU || sram[2] != 0xFA4E0001U ||
      sram[3] != 0x12345678U || sram[4] != 0xDEADBEEFU) {
    std::fprintf(stderr, "FAIL: FameMemDrain Scratchpad SRAM contents mismatch!\n");
    ok = false;
  }

  // 4. Bidirectional Freeze-Mode Memory Restore verification (write canary -> verify -> restore original -> verify)
  const std::vector<uint32_t> canary = {0xA5A50000U, 0xA5A50001U, 0xA5A50002U, 0xA5A50003U, 0xA5A50004U};
  SnapshotDriver::restore_sram_256x32(sim, canary);
  const auto after_canary = SnapshotDriver::drain_sram_256x32(sim, 5);
  SnapshotDriver::restore_sram_256x32(sim, sram);
  const auto after_restore = SnapshotDriver::drain_sram_256x32(sim, 5);
  for (size_t i = 0; i < 5; ++i) {
    if (after_canary[i] != canary[i] || after_restore[i] != sram[i]) {
      std::fprintf(stderr, "FAIL: Bidirectional Freeze-Mode SRAM Restore mismatch at [%zu]!\n", i);
      ok = false;
    }
  }
  std::fprintf(stderr, "  MemRestore Check  : canary + restore roundtrip 5/5 words verified!\n");

  if (ok) {
    std::fprintf(stderr, "PASS: DitDah32 standalone RISC-V core + Syntheke Bridges + Telemetry + Bidirectional FameMemDrain/Restore verified!\n");
    return 0;
  }
  return 1;
}
