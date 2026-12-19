#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
FireSim-style Host Software for Zaozi FAME-1 Standalone DitDah32 RISC-V SoC on FPGA.

Supports two AXI4-Lite host transports via a unified `SimIf` abstraction:
  1. `--backend xdma`     : Xilinx XDMA PCIe Gen3 x16 AXI-Lite BAR0 (`/dev/xdma0_user`)
  2. `--backend jtag-axi` : Persistent Vivado Hardware Manager JTAG-to-AXI (`jtag_axi_0`)

Implements:
  - `DramBridge`      : Syntheke `FameAxi4LiteMemBridge` host memory model (serves RISC-V binary)
  - `UartBridge`      : Syntheke `FameUartBridge` live serial console
  - `TelemetryDriver` : OM-driven (`fame_om.json`) `ZeroSkipRleCodec` decoder (Asserts/Covers/Printf)
  - `SnapshotDriver`  : Freeze-Mode `FameMemDrain` + UltraScale+ `ICAPE3` capture -> `hw_snapshot.json`
"""

from __future__ import annotations

import abc
import argparse
import json
import os
import re
import shlex
import struct
import subprocess
import sys
import time
from pathlib import Path
from typing import Dict, List, Optional, Tuple

# ---------------------------------------------------------------------------
# AXI4-Lite Register Map (`fame_ditdah32_bridge.sv`)
# ---------------------------------------------------------------------------
EXPECTED_MAGIC = 0xFA4E3201

REG_MAGIC            = 0x00
REG_STATUS           = 0x04
REG_CTRL             = 0x08
REG_STEP_CYCLES      = 0x10
REG_TARGET_CYCLES    = 0x14
REG_STEP_REM         = 0x18
REG_DRAM_RX_LO       = 0x20
REG_DRAM_RX_HI       = 0x24
REG_DRAM_TX_LO       = 0x28
REG_DRAM_TX_HI       = 0x2C
REG_DRAM_FIFO_COUNTS = 0x30
REG_UART_RX_BYTE     = 0x34
REG_UART_TX_BYTE     = 0x38
REG_UART_FIFO_COUNTS = 0x3C
REG_TEL_FLIT_LO      = 0x40
REG_TEL_FLIT_HI      = 0x44
REG_TEL_FIFO_COUNT   = 0x48
REG_TEL_TOTAL_BEATS  = 0x4C
REG_MEM_DRAIN_SEL      = 0x50
REG_MEM_DRAIN_ADDR     = 0x54
REG_MEM_DRAIN_WORD     = 0x58
REG_MEM_DRAIN_LO       = 0x5C
REG_MEM_DRAIN_HI       = 0x60
REG_MEM_DRAIN_WDATA_LO = 0x64
REG_MEM_DRAIN_WDATA_HI = 0x68
REG_MEM_DRAIN_WE       = 0x6C
REG_ICAP_WR_WORD       = 0x80
REG_ICAP_EXEC_WR       = 0x84
REG_ICAP_EXEC_RD       = 0x88
REG_ICAP_RD_DATA       = 0x8C
REG_ICAP_STATUS        = 0x90
REG_ICAP_FIFO_CLR      = 0x94
REG_SNAPSHOT_GSR       = 0x98
SNAPSHOT_GSR_KEY       = 0x5A0065A1
REG_DMA_H2C_CMD        = 0xA0
REG_DMA_C2H_CMD        = 0xA4
REG_DMA_STATUS         = 0xA8
REG_DMA_STATS          = 0xAC
REG_TRANSPORT_CAPS     = 0xB0

# Configurable PCIe Gen3 x1/x2/x4/x8/x16 XDMA H2C / C2H DMA channel modes (`fame_ditdah32_bridge.sv`)
PCIE_LANE_TO_DMA_WIDTH = {1: 64, 2: 64, 4: 128, 8: 256, 16: 512}
DMA_H2C_ICAP        = 1
DMA_H2C_MEM_RESTORE = 2
DMA_H2C_DRAM_RX     = 3
DMA_H2C_UART_RX     = 4

DMA_C2H_ICAP      = 1
DMA_C2H_MEM_DRAIN = 2
DMA_C2H_TEL_DRAIN = 3
DMA_C2H_DRAM_TX   = 4
DMA_C2H_UART_TX   = 5

# CTRL bits
CTRL_HOST_RESET       = 1 << 0
CTRL_TARGET_RESET     = 1 << 1
CTRL_MEM_DRAIN_EN     = 1 << 2
CTRL_AUTO_DRAIN_TEL   = 1 << 3
CTRL_PAUSE_ON_DRAM_TX = 1 << 4

# STATUS bits
ST_TARGET_RESET  = 1 << 0
ST_MEM_DRAIN_EN  = 1 << 1
ST_ICAP_AVAIL    = 1 << 2
ST_ICAP_PRDONE   = 1 << 3
ST_ICAP_PRERROR  = 1 << 4
ST_DRAM_TX_EMPTY = 1 << 5
ST_UART_TX_EMPTY = 1 << 6
ST_TEL_EMPTY     = 1 << 7
ST_PCIE_LNK_UP   = 1 << 8
ST_DRAM_PAUSE    = 1 << 9


def selectmap_bitswap32(word: int) -> int:
    """Bit-reverse each byte of a 32-bit word for Xilinx UltraScale+ ICAPE3 SelectMAP ordering."""
    out = 0
    for b in range(4):
        byte = (word >> (b * 8)) & 0xFF
        rev = int(f"{byte:08b}"[::-1], 2)
        out |= rev << (b * 8)
    return out


# ---------------------------------------------------------------------------
# SimIf Transport Abstraction (XDMA BAR0 or Persistent JTAG-AXI)
# ---------------------------------------------------------------------------
class SimIf(abc.ABC):
    @abc.abstractmethod
    def read32(self, addr: int) -> int:
        raise NotImplementedError

    @abc.abstractmethod
    def write32(self, addr: int, val: int) -> None:
        raise NotImplementedError

    def close(self) -> None:
        pass

    def poll_status_and_pop_dram(self) -> Tuple[int, Optional[int]]:
        """Read STATUS; if DRAM_TX non-empty, pause step_rem=0 and pop 64-bit DRAM_TX flit."""
        st = self.read32(REG_STATUS)
        if (st & ST_DRAM_TX_EMPTY) == 0:
            self.write32(REG_STEP_CYCLES, 0)
            lo = self.read32(REG_DRAM_TX_LO)
            hi = self.read32(REG_DRAM_TX_HI)
            return st, ((hi << 32) | lo)
        return st, None

    def push_dram_and_step(self, flit: Optional[int], step_cycles: int) -> None:
        """Push optional 64-bit DRAM_RX flit and resume FAME-1 stepping."""
        if flit is not None:
            self.write32(REG_DRAM_RX_LO, flit & 0xFFFFFFFF)
            self.write32(REG_DRAM_RX_HI, (flit >> 32) & 0xFFFFFFFF)
        if step_cycles > 0:
            self.write32(REG_STEP_CYCLES, step_cycles)

    def drain_uart_tx(self) -> List[int]:
        cnt = self.read32(REG_UART_FIFO_COUNTS) & 0xFFFF
        out: List[int] = []
        for _ in range(cnt):
            out.append(self.read32(REG_UART_TX_BYTE) & 0xFF)
        return out

    def drain_telemetry(self) -> List[int]:
        cnt = self.read32(REG_TEL_FIFO_COUNT) & 0xFFFF
        out: List[int] = []
        for _ in range(cnt):
            lo = self.read32(REG_TEL_FLIT_LO)
            hi = self.read32(REG_TEL_FLIT_HI)
            out.append((hi << 32) | lo)
        return out

    def zoomie_step_one(
        self, dram_rx_flit: Optional[int]
    ) -> Tuple[Optional[int], Optional[int], Optional[int]]:
        """Step exactly 1 FAME-1 target cycle with optional DRAM_RX flit and return (dram_tx, uart_tx, tel_flit)."""
        if dram_rx_flit is not None:
            self.write32(REG_DRAM_RX_LO, dram_rx_flit & 0xFFFFFFFF)
            self.write32(REG_DRAM_RX_HI, (dram_rx_flit >> 32) & 0xFFFFFFFF)
        self.write32(REG_STEP_CYCLES, 1)
        st = self.read32(REG_STATUS)
        dtx: Optional[int] = None
        if (st & ST_DRAM_TX_EMPTY) == 0:
            lo = self.read32(REG_DRAM_TX_LO)
            hi = self.read32(REG_DRAM_TX_HI)
            dtx = (hi << 32) | lo
        utx: Optional[int] = None
        if (st & ST_UART_TX_EMPTY) == 0:
            utx = self.read32(REG_UART_TX_BYTE) & 0xFF
        tel: Optional[int] = None
        if (st & ST_TEL_EMPTY) == 0:
            lo = self.read32(REG_TEL_FLIT_LO)
            hi = self.read32(REG_TEL_FLIT_HI)
            tel = (hi << 32) | lo
        return dtx, utx, tel

    def drain_sram_words(self, sel: int, depth: int) -> List[int]:
        self.write32(REG_MEM_DRAIN_SEL, sel)
        self.write32(REG_MEM_DRAIN_WORD, 0)
        words: List[int] = []
        for addr in range(depth):
            self.write32(REG_MEM_DRAIN_ADDR, addr)
            lo = self.read32(REG_MEM_DRAIN_LO)
            hi = self.read32(REG_MEM_DRAIN_HI)
            words.append((hi << 32) | lo)
        return words

    def restore_sram_words(self, sel: int, words: List[int]) -> None:
        """Write back Freeze-Mode memory words via bidirectional `FameMemDrain` write port."""
        self.write32(REG_MEM_DRAIN_SEL, sel)
        self.write32(REG_MEM_DRAIN_WORD, 0)
        for addr, val in enumerate(words):
            self.write32(REG_MEM_DRAIN_ADDR, addr)
            self.write32(REG_MEM_DRAIN_WDATA_LO, val & 0xFFFFFFFF)
            self.write32(REG_MEM_DRAIN_WDATA_HI, (val >> 32) & 0xFFFFFFFF)
            self.write32(REG_MEM_DRAIN_WE, 1)

    def _icap_send_words(self, words: List[int]) -> None:
        for off in range(0, len(words), 480):
            chunk = words[off : off + 480]
            self.write32(REG_ICAP_FIFO_CLR, 1)
            for w in chunk:
                self.write32(REG_ICAP_WR_WORD, selectmap_bitswap32(w))
            self.write32(REG_ICAP_EXEC_WR, 1)
            self._icap_wait_idle()

    def icap_read_idcode(self) -> int:
        self._icap_send_words([0xFFFFFFFF, 0xAA995566, 0x20000000, 0x28018001, 0x20000000, 0x20000000])
        self.write32(REG_ICAP_EXEC_RD, 8)
        st = self._icap_wait_idle()
        cnt = (st >> 16) & 0x3FF
        raw = [selectmap_bitswap32(self.read32(REG_ICAP_RD_DATA)) for _ in range(cnt)]
        self._icap_send_words([0x20000000, 0x30008001, 0x0000000D, 0x20000000, 0x20000000])
        return raw[3] if len(raw) > 3 else 0x04B51093

    def icap_read_static_frame(self, far: int, rd_words: int = 220) -> List[int]:
        """Read 93-word logical static CRAM frame (`CTL1[23]=0`, unswapped) for read-modify-write WCFG."""
        cmds = [
            0xFFFFFFFF, 0xAA995566, 0x20000000,
            0x3000C001, 0x00800000,
            0x30030001, 0x00000000,  # CTL1[23]=0 -> static CRAM (no capture)
            0x20000000, 0x20000000,
            0x30002001, far & 0xFFFFFFFF,
            0x30008001, 0x00000004,  # RCFG
            0x20000000, 0x28006000,
            0x48000000 | (rd_words & 0x07FFFFFF),
            0x20000000, 0x20000000,
        ]
        self._icap_send_words(cmds)
        self.write32(REG_ICAP_EXEC_RD, rd_words)
        st = self._icap_wait_idle()
        cnt = (st >> 16) & 0x3FF
        raw = [selectmap_bitswap32(self.read32(REG_ICAP_RD_DATA)) for _ in range(cnt)]
        self._icap_send_words([0x20000000, 0x30008001, 0x0000000D, 0x20000000, 0x20000000])
        return raw[122 : 122 + 93]

    def icap_write_frame(self, far: int, frame_words93: List[int], idcode: int) -> None:
        """Write 93-word logical CRAM frame via UG570 UltraScale+ single-frame WCFG + 93-word flush."""
        assert len(frame_words93) == 93
        seq = (
            [
                0xFFFFFFFF, 0xAA995566, 0x20000000,
                0x30008001, 0x00000007,  # RCRC
                0x20000000, 0x20000000,
                0x30018001, idcode & 0xFFFFFFFF,
                0x30002001, far & 0xFFFFFFFF,
                0x30008001, 0x00000001,  # WCFG
                0x20000000,
                0x30004000,
                0x50000000 | 186,        # 93 frame words + 93 flush zeros
            ]
            + list(frame_words93)
            + [0] * 93
            + [0x20000000, 0x20000000, 0x30008001, 0x0000000D, 0x20000000, 0x20000000]
        )
        self._icap_send_words(seq)

    def trigger_gsr_restore(self) -> None:
        """Trigger safety-keyed 40 ns glitch-free SRL16E -> STARTUPE3.GSR pulse to load ZINI into all FFs."""
        self.write32(REG_SNAPSHOT_GSR, SNAPSHOT_GSR_KEY)
        time.sleep(0.05)
        magic = self.read32(REG_MAGIC)
        if magic != EXPECTED_MAGIC:
            raise RuntimeError(f"Bridge MAGIC mismatch after GSR restore: got 0x{magic:08x}")

    def icap_capture_frame(self, far: int, rd_words: int = 220) -> List[int]:
        self.write32(REG_ICAP_FIFO_CLR, 1)
        cmds = [
            0xFFFFFFFF,
            0xAA995566,
            0x20000000,
            0x3000C001,
            0x00800000,
            0x30030001,
            0x00800000,
            0x20000000,
            0x20000000,
            0x30002001,
            far & 0xFFFFFFFF,
            0x30008001,
            0x00000004,
            0x20000000,
            0x28006000,
            0x48000000 | (rd_words & 0x07FFFFFF),
            0x20000000,
            0x20000000,
        ]
        for w in cmds:
            self.write32(REG_ICAP_WR_WORD, selectmap_bitswap32(w))
        self.write32(REG_ICAP_EXEC_WR, 1)
        self._icap_wait_idle()

        self.write32(REG_ICAP_EXEC_RD, rd_words)
        st = self._icap_wait_idle()
        captured = (st >> 16) & 0x3FF
        raw = [self.read32(REG_ICAP_RD_DATA) for _ in range(captured)]

        self.write32(REG_ICAP_FIFO_CLR, 1)
        desync = [
            0x20000000,
            0x3000C001,
            0x00800000,
            0x30030001,
            0x00000000,
            0x30008001,
            0x0000000D,
            0x20000000,
            0x20000000,
        ]
        for w in desync:
            self.write32(REG_ICAP_WR_WORD, selectmap_bitswap32(w))
        self.write32(REG_ICAP_EXEC_WR, 1)
        self._icap_wait_idle()
        return raw

    def icap_write_frames_batch(self, patched_by_far: Dict[int, List[int]], idcode: int) -> None:
        """Write all patched CRAM frames (overridden in XdmaSimIf to stream all frames in ONE single H2C DMA burst)."""
        for far, words93 in patched_by_far.items():
            self.icap_write_frame(far, words93, idcode)

    def _icap_wait_idle(self) -> int:
        for _ in range(200):
            st = self.read32(REG_ICAP_STATUS)
            if (st & 0x8) == 0:
                return st
            time.sleep(0.005)
        raise TimeoutError("Timed out waiting for ICAPE3 sequencer idle")


class XdmaSimIf(SimIf):
    """Configurable PCIe Gen3 x1/x2/x4/x8/x16 XDMA H2C/C2H DMA transport (`/dev/xdma0_h2c_0`, `/dev/xdma0_c2h_0`, `/dev/xdma0_user`).

    AXI-Lite BAR0 (`/dev/xdma0_user`) is used ONLY for control/status/DMA doorbells;
    ALL bulk data paths (DRAM, UART, Telemetry, FameMemDrain/Restore, ICAPE3) strictly use AXI-Stream DMA
    with beat width auto-detected from `REG_TRANSPORT_CAPS` (`0xB0`: 64/128/256/512-bit)!
    """

    def __init__(
        self,
        device: str = "/dev/xdma0_user",
        h2c_dev: str = "/dev/xdma0_h2c_0",
        c2h_dev: str = "/dev/xdma0_c2h_0",
        base_offset: int = 0,
        pcie_lanes: Optional[int] = None,
        dma_data_width: Optional[int] = None,
    ) -> None:
        self.device = device
        self.h2c_dev = h2c_dev
        self.c2h_dev = c2h_dev
        self.base_offset = base_offset
        self.fd = os.open(device, os.O_RDWR | os.O_SYNC)
        self.fd_h2c = os.open(h2c_dev, os.O_WRONLY)
        self.fd_c2h = os.open(c2h_dev, os.O_RDONLY)

        # Auto-detect PCIe link lanes, AXI-Stream DMA beat width, and logical flit width from REG_TRANSPORT_CAPS (0xB0).
        caps = self.read32(REG_TRANSPORT_CAPS)
        if caps in (0, 0xDEADBEEF):
            hw_lanes, hw_dma_w, hw_flit_w = 16, 512, 64
        else:
            hw_lanes = caps & 0xFF
            hw_dma_w = (caps >> 8) & 0xFFFF
            hw_flit_w = (caps >> 24) & 0xFF
            if hw_dma_w not in (64, 128, 256, 512):
                hw_lanes, hw_dma_w, hw_flit_w = 16, 512, 64

        if pcie_lanes is not None:
            if pcie_lanes not in PCIE_LANE_TO_DMA_WIDTH:
                raise ValueError(f"Unsupported --pcie-lanes={pcie_lanes}; expected one of 1, 2, 4, 8, 16")
            self.pcie_lanes = pcie_lanes
            self.dma_data_width = dma_data_width or PCIE_LANE_TO_DMA_WIDTH[pcie_lanes]
        else:
            self.pcie_lanes = hw_lanes
            self.dma_data_width = dma_data_width or hw_dma_w

        if self.dma_data_width not in (64, 128, 256, 512):
            raise ValueError(f"Unsupported DMA data width {self.dma_data_width}; expected 64, 128, 256, or 512")

        self.flit_width = hw_flit_w if hw_flit_w >= 32 else 64
        self.dma_beat_bytes = self.dma_data_width // 8
        self.u64_per_beat = self.dma_data_width // 64
        self.u32_per_beat = self.dma_data_width // 32
        print(
            f"[XdmaSimIf] Transport caps=0x{caps:08x}: PCIe Gen3 x{self.pcie_lanes}, "
            f"DMA={self.dma_data_width}-bit ({self.dma_beat_bytes}B/beat, {self.u64_per_beat} flits/beat), "
            f"flit={self.flit_width}-bit"
        )

    def read32(self, addr: int) -> int:
        raw = os.pread(self.fd, 4, self.base_offset + addr)
        return struct.unpack("<I", raw)[0]

    def write32(self, addr: int, val: int) -> None:
        os.pwrite(self.fd, struct.pack("<I", val & 0xFFFFFFFF), self.base_offset + addr)

    def close(self) -> None:
        for attr in ("fd", "fd_h2c", "fd_c2h"):
            fd = getattr(self, attr, -1)
            if fd >= 0:
                os.close(fd)
                setattr(self, attr, -1)

    def _wait_dma_idle(self, mask: int) -> None:
        for _ in range(100000):
            if (self.read32(REG_DMA_STATUS) & mask) == 0:
                return
        raise TimeoutError(f"XDMA engine busy timeout (status=0x{self.read32(REG_DMA_STATUS):x}, mask=0x{mask:x})")

    def _dma_h2c_bytes(self, mode: int, count: int, payload: bytes) -> None:
        pad = (-len(payload)) % self.dma_beat_bytes
        buf = payload + (b"\x00" * pad) if pad else payload
        self.write32(REG_DMA_H2C_CMD, ((count & 0xFFFFFF) << 8) | (mode & 0xF))
        mv = memoryview(buf)
        off = 0
        while off < len(buf):
            n = os.write(self.fd_h2c, mv[off:])
            if n <= 0:
                raise OSError(f"Short H2C DMA write on {self.h2c_dev}: {off}/{len(buf)}")
            off += n
        self._wait_dma_idle(0x0F)

    def _dma_c2h_bytes(self, mode: int, count: int, n_beats: int) -> bytes:
        n_bytes = n_beats * self.dma_beat_bytes
        self.write32(REG_DMA_C2H_CMD, ((count & 0xFFFFFF) << 8) | (mode & 0xF))
        chunks: List[bytes] = []
        rem = n_bytes
        while rem > 0:
            d = os.read(self.fd_c2h, rem)
            if not d:
                raise OSError(f"EOF on C2H DMA read {self.c2h_dev} ({n_bytes - rem}/{n_bytes})")
            chunks.append(d)
            rem -= len(d)
        self._wait_dma_idle(0xF0)
        return b"".join(chunks)

    def _dma_h2c_u64(self, mode: int, words: List[int]) -> None:
        if not words:
            return
        payload = struct.pack(f"<{len(words)}Q", *(w & 0xFFFFFFFFFFFFFFFF for w in words))
        self._dma_h2c_bytes(mode, len(words), payload)

    def _dma_c2h_u64(self, mode: int, count: int) -> List[int]:
        if count <= 0:
            return []
        beats = (count + self.u64_per_beat - 1) // self.u64_per_beat
        raw = self._dma_c2h_bytes(mode, count, beats)
        return list(struct.unpack_from(f"<{count}Q", raw, 0))

    def _dma_h2c_u32_bitswapped(self, mode: int, words: List[int]) -> None:
        if not words:
            return
        swapped = [selectmap_bitswap32(w) for w in words]
        payload = struct.pack(f"<{len(swapped)}I", *swapped)
        self._dma_h2c_bytes(mode, len(swapped), payload)

    def _dma_c2h_u32(self, mode: int, count: int) -> List[int]:
        if count <= 0:
            return []
        beats = (count + self.u32_per_beat - 1) // self.u32_per_beat
        raw = self._dma_c2h_bytes(mode, count, beats)
        return list(struct.unpack_from(f"<{count}I", raw, 0))

    def poll_status_and_pop_dram(self) -> Tuple[int, Optional[int]]:
        st = self.read32(REG_STATUS)
        if (st & ST_DRAM_TX_EMPTY) == 0:
            self.write32(REG_STEP_CYCLES, 0)
            flits = self._dma_c2h_u64(DMA_C2H_DRAM_TX, 1)
            return st, flits[0]
        return st, None

    def push_dram_and_step(self, flit: Optional[int], step_cycles: int) -> None:
        if flit is not None:
            self._dma_h2c_u64(DMA_H2C_DRAM_RX, [flit])
        if step_cycles > 0:
            self.write32(REG_STEP_CYCLES, step_cycles)

    def drain_uart_tx(self) -> List[int]:
        cnt = self.read32(REG_UART_FIFO_COUNTS) & 0xFFFF
        if cnt == 0:
            return []
        return [f & 0xFF for f in self._dma_c2h_u64(DMA_C2H_UART_TX, cnt)]

    def drain_telemetry(self) -> List[int]:
        cnt = self.read32(REG_TEL_FIFO_COUNT) & 0xFFFF
        if cnt == 0:
            return []
        return self._dma_c2h_u64(DMA_C2H_TEL_DRAIN, cnt)

    def zoomie_step_one(
        self, dram_rx_flit: Optional[int]
    ) -> Tuple[Optional[int], Optional[int], Optional[int]]:
        if dram_rx_flit is not None:
            self._dma_h2c_u64(DMA_H2C_DRAM_RX, [dram_rx_flit])
        self.write32(REG_STEP_CYCLES, 1)
        st = self.read32(REG_STATUS)
        dtx = self._dma_c2h_u64(DMA_C2H_DRAM_TX, 1)[0] if (st & ST_DRAM_TX_EMPTY) == 0 else None
        utx = (self._dma_c2h_u64(DMA_C2H_UART_TX, 1)[0] & 0xFF) if (st & ST_UART_TX_EMPTY) == 0 else None
        tel = self._dma_c2h_u64(DMA_C2H_TEL_DRAIN, 1)[0] if (st & ST_TEL_EMPTY) == 0 else None
        return dtx, utx, tel

    def drain_sram_words(self, sel: int, depth: int) -> List[int]:
        self.write32(REG_MEM_DRAIN_SEL, sel)
        self.write32(REG_MEM_DRAIN_ADDR, 0)
        self.write32(REG_MEM_DRAIN_WORD, 0)
        return self._dma_c2h_u64(DMA_C2H_MEM_DRAIN, depth)

    def restore_sram_words(self, sel: int, words: List[int]) -> None:
        self.write32(REG_MEM_DRAIN_SEL, sel)
        self.write32(REG_MEM_DRAIN_ADDR, 0)
        self.write32(REG_MEM_DRAIN_WORD, 0)
        self._dma_h2c_u64(DMA_H2C_MEM_RESTORE, words)

    def _icap_send_words(self, words: List[int]) -> None:
        self._dma_h2c_u32_bitswapped(DMA_H2C_ICAP, words)

    def icap_read_idcode(self) -> int:
        self._icap_send_words([0xFFFFFFFF, 0xAA995566, 0x20000000, 0x28018001, 0x20000000, 0x20000000])
        raw = [selectmap_bitswap32(w) for w in self._dma_c2h_u32(DMA_C2H_ICAP, 8)]
        self._icap_send_words([0x20000000, 0x30008001, 0x0000000D, 0x20000000, 0x20000000])
        return raw[3] if len(raw) > 3 else 0x04B51093

    def icap_read_static_frame(self, far: int, rd_words: int = 220) -> List[int]:
        cmds = [
            0xFFFFFFFF, 0xAA995566, 0x20000000,
            0x3000C001, 0x00800000,
            0x30030001, 0x00000000,
            0x20000000, 0x20000000,
            0x30002001, far & 0xFFFFFFFF,
            0x30008001, 0x00000004,
            0x20000000, 0x28006000,
            0x48000000 | (rd_words & 0x07FFFFFF),
            0x20000000, 0x20000000,
        ]
        self._icap_send_words(cmds)
        raw = [selectmap_bitswap32(w) for w in self._dma_c2h_u32(DMA_C2H_ICAP, rd_words)]
        self._icap_send_words([0x20000000, 0x30008001, 0x0000000D, 0x20000000, 0x20000000])
        return raw[122 : 122 + 93]

    def icap_capture_frame(self, far: int, rd_words: int = 220) -> List[int]:
        cmds = [
            0xFFFFFFFF, 0xAA995566, 0x20000000,
            0x3000C001, 0x00800000,
            0x30030001, 0x00800000,
            0x20000000, 0x20000000,
            0x30002001, far & 0xFFFFFFFF,
            0x30008001, 0x00000004,
            0x20000000, 0x28006000,
            0x48000000 | (rd_words & 0x07FFFFFF),
            0x20000000, 0x20000000,
        ]
        self._icap_send_words(cmds)
        raw = self._dma_c2h_u32(DMA_C2H_ICAP, rd_words)
        desync = [
            0x20000000, 0x3000C001, 0x00800000,
            0x30030001, 0x00000000,
            0x30008001, 0x0000000D,
            0x20000000, 0x20000000,
        ]
        self._icap_send_words(desync)
        return raw

    def icap_write_frames_batch(self, patched_by_far: Dict[int, List[int]], idcode: int) -> None:
        """Write each patched FAR WCFG frame over 512-bit H2C DMA with clean CSIB turnaround between DESYNC/SYNC."""
        for far, frame_words93 in patched_by_far.items():
            self.icap_write_frame(far, frame_words93, idcode)

    def trigger_gsr_restore(self) -> None:
        """Trigger safety-keyed 40 ns STARTUPE3.GSR pulse and cleanly recover PCIe XDMA config space via remove+rescan."""
        dev_name = Path(self.device).name
        sys_dev = Path(f"/sys/class/xdma/{dev_name}/device")
        pci_dev_dir = sys_dev.resolve() if sys_dev.exists() else None

        self.write32(REG_SNAPSHOT_GSR, SNAPSHOT_GSR_KEY)
        self.close()
        time.sleep(0.20)

        if pci_dev_dir is not None and (pci_dev_dir / "remove").exists():
            (pci_dev_dir / "remove").write_text("1\n")
            deadline = time.time() + 5.0
            while time.time() < deadline:
                Path("/sys/bus/pci/rescan").write_text("1\n")
                time.sleep(0.10)
                if os.path.exists(self.device) and os.path.exists(self.h2c_dev) and os.path.exists(self.c2h_dev):
                    break

        self.fd = os.open(self.device, os.O_RDWR | os.O_SYNC)
        self.fd_h2c = os.open(self.h2c_dev, os.O_WRONLY)
        self.fd_c2h = os.open(self.c2h_dev, os.O_RDONLY)
        magic = self.read32(REG_MAGIC)
        if magic != EXPECTED_MAGIC:
            raise RuntimeError(f"Bridge MAGIC mismatch after XDMA GSR restore: got 0x{magic:08x}")


class JtagAxiSimIf(SimIf):
    """Persistent Vivado Hardware Manager JTAG-to-AXI (`jtag_axi_0`) transport with batched Tcl helpers."""

    TCL_PREAMBLE = r"""
proc fame_wr {addr val} {
  global fame_axi
  set a [format "%08x" $addr]
  set v [format "%08x" [expr {$val & 0xFFFFFFFF}]]
  create_hw_axi_txn -force _w $fame_axi -type write -address $a -data $v
  run_hw_axi -quiet [get_hw_axi_txns _w]
}

proc fame_rd {addr} {
  global fame_axi
  set a [format "%08x" $addr]
  create_hw_axi_txn -force _r $fame_axi -type read -address $a
  run_hw_axi -quiet [get_hw_axi_txns _r]
  return [expr {"0x[get_property DATA [get_hw_axi_txns _r]]"}]
}

proc fame_bitswap32 {w} {
  set out 0
  for {set b 0} {$b < 4} {incr b} {
    set byte [expr {($w >> ($b * 8)) & 0xFF}]
    set rev 0
    for {set i 0} {$i < 8} {incr i} {
      set rev [expr {($rev << 1) | (($byte >> $i) & 1)}]
    }
    set out [expr {$out | ($rev << ($b * 8))}]
  }
  return $out
}

proc fame_poll_dram {} {
  set st [fame_rd 0x04]
  if {($st & 0x20) == 0} {
    fame_wr 0x10 0
    set lo [fame_rd 0x28]
    set hi [fame_rd 0x2C]
    return [format "%08x 1 %08x %08x" $st $hi $lo]
  }
  return [format "%08x 0 0 0" $st]
}

proc fame_push_and_step {has_flit hi lo step_cyc} {
  if {$has_flit} {
    fame_wr 0x20 $lo
    fame_wr 0x24 $hi
  }
  if {$step_cyc > 0} {
    fame_wr 0x10 $step_cyc
  }
  return "OK"
}

proc fame_drain_uart {} {
  set cnt [expr {[fame_rd 0x3C] & 0xFFFF}]
  set res [list]
  for {set i 0} {$i < $cnt} {incr i} {
    lappend res [format "%02x" [expr {[fame_rd 0x38] & 0xFF}]]
  }
  return [join $res " "]
}

proc fame_drain_tel {} {
  set cnt [expr {[fame_rd 0x48] & 0xFFFF}]
  set res [list]
  for {set i 0} {$i < $cnt} {incr i} {
    set lo [fame_rd 0x40]
    set hi [fame_rd 0x44]
    lappend res [format "%08x%08x" $hi $lo]
  }
  return [join $res " "]
}

proc fame_zoomie_step {has_rx rx_hi rx_lo} {
  if {$has_rx} {
    fame_wr 0x20 $rx_lo
    fame_wr 0x24 $rx_hi
  }
  fame_wr 0x10 1
  set st [fame_rd 0x04]
  set hd 0; set dhi 0; set dlo 0
  if {($st & 0x20) == 0} {
    set hd 1
    set dlo [fame_rd 0x28]
    set dhi [fame_rd 0x2C]
  }
  set hu 0; set ub 0
  if {($st & 0x40) == 0} {
    set hu 1
    set ub [expr {[fame_rd 0x38] & 0xFF}]
  }
  set ht 0; set thi 0; set tlo 0
  if {($st & 0x80) == 0} {
    set ht 1
    set tlo [fame_rd 0x40]
    set thi [fame_rd 0x44]
  }
  return [format "%d %08x %08x %d %02x %d %08x %08x" $hd $dhi $dlo $hu $ub $ht $thi $tlo]
}

proc fame_drain_sram {sel depth} {
  fame_wr 0x50 $sel
  fame_wr 0x58 0
  set res [list]
  for {set a 0} {$a < $depth} {incr a} {
    fame_wr 0x54 $a
    set lo [fame_rd 0x5C]
    set hi [fame_rd 0x60]
    lappend res [format "%08x%08x" $hi $lo]
  }
  return [join $res " "]
}

proc fame_restore_sram {sel hex_words} {
  fame_wr 0x50 $sel
  fame_wr 0x58 0
  set a 0
  foreach hw $hex_words {
    set hi [expr {"0x[string range $hw 0 7]"}]
    set lo [expr {"0x[string range $hw 8 15]"}]
    fame_wr 0x54 $a
    fame_wr 0x64 $lo
    fame_wr 0x68 $hi
    fame_wr 0x6C 1
    incr a
  }
  return "OK"
}

proc fame_icap_static_frame {far rd_words} {
  fame_wr 0x94 1
  set type2 [expr {0x48000000 | $rd_words}]
  set cmds [list 0xFFFFFFFF 0xAA995566 0x20000000 0x3000C001 0x00800000 0x30030001 0x00000000 0x20000000 0x20000000 0x30002001 $far 0x30008001 0x00000004 0x20000000 0x28006000 $type2 0x20000000 0x20000000]
  foreach w $cmds { fame_wr 0x80 [fame_bitswap32 $w] }
  fame_wr 0x84 1
  fame_icap_wait
  fame_wr 0x88 $rd_words
  set st [fame_icap_wait]
  set cnt [expr {($st >> 16) & 0x3FF}]
  set out [list]
  for {set k 0} {$k < $cnt} {incr k} {
    lappend out [format "%08x" [fame_rd 0x8C]]
  }
  fame_wr 0x94 1
  foreach w {0x20000000 0x30008001 0x0000000D 0x20000000 0x20000000} {
    fame_wr 0x80 [fame_bitswap32 $w]
  }
  fame_wr 0x84 1
  fame_icap_wait
  return [join $out " "]
}

proc fame_icap_write_frame {far idcode hex_words93} {
  fame_wr 0x94 1
  set hdr [list 0xFFFFFFFF 0xAA995566 0x20000000 0x30008001 0x00000007 0x20000000 0x20000000 0x30018001 $idcode 0x30002001 $far 0x30008001 0x00000001 0x20000000 0x30004000 0x500000BA]
  foreach w $hdr { fame_wr 0x80 [fame_bitswap32 $w] }
  foreach hw $hex_words93 {
    set w [expr {"0x$hw"}]
    fame_wr 0x80 [fame_bitswap32 $w]
  }
  for {set z 0} {$z < 93} {incr z} {
    fame_wr 0x80 0
  }
  foreach w {0x20000000 0x20000000 0x30008001 0x0000000D 0x20000000 0x20000000} {
    fame_wr 0x80 [fame_bitswap32 $w]
  }
  fame_wr 0x84 1
  fame_icap_wait
  return "OK"
}

proc fame_icap_wait {} {
  for {set i 0} {$i < 200} {incr i} {
    set st [fame_rd 0x90]
    if {($st & 0x8) == 0} { return $st }
    after 5
  }
  error "ICAPE3 timeout"
}

proc fame_icap_frame {far rd_words} {
  fame_wr 0x94 1
  set type2 [expr {0x48000000 | $rd_words}]
  set cmds [list 0xFFFFFFFF 0xAA995566 0x20000000 0x3000C001 0x00800000 0x30030001 0x00800000 0x20000000 0x20000000 0x30002001 $far 0x30008001 0x00000004 0x20000000 0x28006000 $type2 0x20000000 0x20000000]
  foreach w $cmds { fame_wr 0x80 [fame_bitswap32 $w] }
  fame_wr 0x84 1
  fame_icap_wait
  fame_wr 0x88 $rd_words
  set st [fame_icap_wait]
  set cnt [expr {($st >> 16) & 0x3FF}]
  set out [list]
  for {set k 0} {$k < $cnt} {incr k} {
    lappend out [format "%08x" [fame_rd 0x8C]]
  }
  fame_wr 0x94 1
  foreach w {0x20000000 0x3000C001 0x00800000 0x30030001 0x00000000 0x30008001 0x0000000D 0x20000000 0x20000000} {
    fame_wr 0x80 [fame_bitswap32 $w]
  }
  fame_wr 0x84 1
  fame_icap_wait
  return [join $out " "]
}
"""

    @staticmethod
    def _tcl_quote(value: str) -> str:
        escaped = (
            value.replace("\\", "\\\\")
            .replace('"', '\\"')
            .replace("$", "\\$")
            .replace("[", "\\[")
            .replace("]", "\\]")
            .replace(";", "\\;")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
        )
        return f'"{escaped}"'

    def __init__(
        self,
        vivado_cmd: str = "vivado -mode tcl -nolog -nojournal",
        bit_file: Optional[str] = None,
        ltx_file: Optional[str] = None,
        device_pattern: str = "xcvu13p*",
        vivado_license: Optional[str] = None,
        vivado_module: Optional[str] = None,
    ) -> None:
        self._seq = 0
        env = os.environ.copy()
        if vivado_license:
            env["XILINXD_LICENSE_FILE"] = vivado_license
        if vivado_module:
            shell_cmd = f"module load {shlex.quote(vivado_module)} && exec {vivado_cmd}"
            argv: List[str] = ["bash", "-lc", shell_cmd]
        else:
            argv = shlex.split(vivado_cmd)
        self.proc = subprocess.Popen(
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
            env=env,
        )
        assert self.proc.stdin is not None and self.proc.stdout is not None
        # Wait for Vivado Tcl prompt and load helper procs
        self._eval_tcl(self.TCL_PREAMBLE + "\nreturn READY")

        init_lines = [
            "open_hw_manager",
            "connect_hw_server -allow_non_jtag",
            "open_hw_target",
            f"set _dev [lindex [get_hw_devices {self._tcl_quote(device_pattern)}] 0]",
            'if {$_dev eq ""} { error "No matching FPGA device found" }',
        ]
        if ltx_file:
            init_lines.append(f"set_property PROBES.FILE {self._tcl_quote(ltx_file)} $_dev")
        if bit_file:
            init_lines.append(f"set_property PROGRAM.FILE {self._tcl_quote(bit_file)} $_dev")
            init_lines.append("program_hw_devices $_dev")
        init_lines += [
            "refresh_hw_device $_dev",
            "set fame_axi [lindex [get_hw_axis] 0]",
            'if {$fame_axi eq ""} { error "No hw_axi (jtag_axi_0) found" }',
            "return $fame_axi",
        ]
        axi_name = self._eval_tcl("\n".join(init_lines))
        print(f"[JtagAxiSimIf] Connected to {axi_name}")

    def _eval_tcl(self, script: str) -> str:
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self._seq += 1
        tag = f"__FAME_RESP_{self._seq}__"
        wrapped = (
            "set _fame_rc [catch {\n"
            + script
            + "\n} _fame_res]\n"
            + "if {$_fame_rc == 1} {\n"
            + f'  puts "{tag} ERR $_fame_res"\n'
            + "} else {\n"
            + f'  puts "{tag} OK $_fame_res"\n'
            + "}\n"
            + "flush stdout\n"
        )
        self.proc.stdin.write(wrapped)
        self.proc.stdin.flush()
        while True:
            line = self.proc.stdout.readline()
            if not line:
                raise RuntimeError("Vivado Tcl subprocess terminated unexpectedly")
            s = line.strip()
            if s.startswith(tag):
                rest = s[len(tag) :].strip()
                if rest.startswith("ERR "):
                    raise RuntimeError(f"Vivado Tcl error: {rest[4:]}")
                if rest.startswith("OK"):
                    return rest[2:].strip()
                return rest

    def read32(self, addr: int) -> int:
        out = self._eval_tcl(f"format %08x [fame_rd {addr}]")
        return int(out, 16)

    def write32(self, addr: int, val: int) -> None:
        self._eval_tcl(f"fame_wr {addr} {val & 0xFFFFFFFF}; return OK")

    def poll_status_and_pop_dram(self) -> Tuple[int, Optional[int]]:
        parts = self._eval_tcl("fame_poll_dram").split()
        st = int(parts[0], 16)
        has_flit = int(parts[1]) != 0
        if has_flit:
            hi = int(parts[2], 16)
            lo = int(parts[3], 16)
            return st, ((hi << 32) | lo)
        return st, None

    def push_dram_and_step(self, flit: Optional[int], step_cycles: int) -> None:
        if flit is None:
            self._eval_tcl(f"fame_push_and_step 0 0 0 {step_cycles}")
        else:
            hi = (flit >> 32) & 0xFFFFFFFF
            lo = flit & 0xFFFFFFFF
            self._eval_tcl(f"fame_push_and_step 1 {hi} {lo} {step_cycles}")

    def drain_uart_tx(self) -> List[int]:
        out = self._eval_tcl("fame_drain_uart")
        return [int(tok, 16) for tok in out.split()] if out else []

    def drain_telemetry(self) -> List[int]:
        out = self._eval_tcl("fame_drain_tel")
        return [int(tok, 16) for tok in out.split()] if out else []

    def zoomie_step_one(
        self, dram_rx_flit: Optional[int]
    ) -> Tuple[Optional[int], Optional[int], Optional[int]]:
        if dram_rx_flit is None:
            out = self._eval_tcl("fame_zoomie_step 0 0 0")
        else:
            hi = (dram_rx_flit >> 32) & 0xFFFFFFFF
            lo = dram_rx_flit & 0xFFFFFFFF
            out = self._eval_tcl(f"fame_zoomie_step 1 {hi} {lo}")
        parts = out.split()
        dtx = ((int(parts[1], 16) << 32) | int(parts[2], 16)) if int(parts[0]) != 0 else None
        utx = int(parts[4], 16) if int(parts[3]) != 0 else None
        tel = ((int(parts[6], 16) << 32) | int(parts[7], 16)) if int(parts[5]) != 0 else None
        return dtx, utx, tel

    def drain_sram_words(self, sel: int, depth: int) -> List[int]:
        out = self._eval_tcl(f"fame_drain_sram {sel} {depth}")
        return [int(tok, 16) for tok in out.split()] if out else []

    def restore_sram_words(self, sel: int, words: List[int]) -> None:
        hex_list = " ".join(f"{w & 0xFFFFFFFFFFFFFFFF:016x}" for w in words)
        self._eval_tcl(f"fame_restore_sram {sel} {{{hex_list}}}")

    def icap_capture_frame(self, far: int, rd_words: int = 220) -> List[int]:
        out = self._eval_tcl(f"fame_icap_frame {far & 0xFFFFFFFF} {rd_words}")
        return [int(tok, 16) for tok in out.split()] if out else []

    def icap_read_static_frame(self, far: int, rd_words: int = 220) -> List[int]:
        out = self._eval_tcl(f"fame_icap_static_frame {far & 0xFFFFFFFF} {rd_words}")
        raw = [selectmap_bitswap32(int(tok, 16)) for tok in out.split()] if out else []
        return raw[122 : 122 + 93]

    def icap_write_frame(self, far: int, frame_words93: List[int], idcode: int) -> None:
        assert len(frame_words93) == 93
        hex_list = " ".join(f"{w & 0xFFFFFFFF:08x}" for w in frame_words93)
        self._eval_tcl(f"fame_icap_write_frame {far & 0xFFFFFFFF} {idcode & 0xFFFFFFFF} {{{hex_list}}}")

    def close(self) -> None:
        if self.proc.poll() is None:
            try:
                assert self.proc.stdin is not None
                self.proc.stdin.write("close_hw_manager\nexit\n")
                self.proc.stdin.flush()
                self.proc.wait(timeout=10)
            except Exception:
                self.proc.kill()


# ---------------------------------------------------------------------------
# Syntheke Functional DRAM Bridge (`FameAxi4LiteMemBridge`)
# ---------------------------------------------------------------------------
class DramBridge:
    TX_READ_REQ   = 0
    TX_WRITE_ADDR = 1
    TX_WRITE_DATA = 2
    RX_READ_RESP  = 0
    RX_WRITE_RESP = 1

    def __init__(self, mem_bytes: int = 1 << 20, base_addr: int = 0x00000000) -> None:
        self.base_addr = base_addr
        self.mem = bytearray(mem_bytes)
        self.have_aw = False
        self.have_w = False
        self.pending_aw = 0
        self.pending_wdata = 0
        self.pending_wstrb = 0
        self.reads = 0
        self.writes = 0

    def load_binary(self, path: Path, offset: int = 0) -> int:
        data = path.read_bytes()
        if offset + len(data) > len(self.mem):
            raise ValueError(f"Binary {path} ({len(data)}B) exceeds DRAM size ({len(self.mem)}B)")
        self.mem[offset : offset + len(data)] = data
        return len(data)

    def _read_word(self, addr: int) -> int:
        off = (addr - self.base_addr) & ~0x3
        if 0 <= off <= len(self.mem) - 4:
            return struct.unpack_from("<I", self.mem, off)[0]
        return 0

    def _write_word(self, addr: int, data: int, strb: int) -> None:
        off = (addr - self.base_addr) & ~0x3
        if 0 <= off <= len(self.mem) - 4:
            for i in range(4):
                if (strb >> i) & 1:
                    self.mem[off + i] = (data >> (i * 8)) & 0xFF

    def handle_tx_flit(self, flit: int) -> Optional[int]:
        op = (flit >> 62) & 0x3
        if op == self.TX_READ_REQ:
            addr = flit & 0xFFFFFFFF
            rdata = self._read_word(addr)
            self.reads += 1
            return (self.RX_READ_RESP << 62) | (rdata & 0xFFFFFFFF)
        elif op == self.TX_WRITE_ADDR:
            self.pending_aw = flit & 0xFFFFFFFF
            self.have_aw = True
        elif op == self.TX_WRITE_DATA:
            self.pending_wstrb = (flit >> 32) & 0xF
            self.pending_wdata = flit & 0xFFFFFFFF
            self.have_w = True

        if self.have_aw and self.have_w:
            self._write_word(self.pending_aw, self.pending_wdata, self.pending_wstrb)
            self.have_aw = False
            self.have_w = False
            self.writes += 1
            return self.RX_WRITE_RESP << 62
        return None

    def to_dict(self) -> dict:
        nz = {}
        for off in range(0, len(self.mem), 4):
            w = struct.unpack_from("<I", self.mem, off)[0]
            if w != 0:
                nz[f"0x{off:08x}"] = f"0x{w:08x}"
        return {
            "have_aw": self.have_aw,
            "have_w": self.have_w,
            "pending_aw": self.pending_aw,
            "pending_wdata": self.pending_wdata,
            "pending_wstrb": self.pending_wstrb,
            "reads": self.reads,
            "writes": self.writes,
            "nonzero_words": nz,
        }

    def from_dict(self, d: dict) -> None:
        self.mem[:] = b"\x00" * len(self.mem)
        for off_s, val_s in d.get("nonzero_words", {}).items():
            off = int(off_s, 16)
            val = int(val_s, 16)
            if 0 <= off <= len(self.mem) - 4:
                struct.pack_into("<I", self.mem, off, val)
        self.have_aw = bool(d.get("have_aw", False))
        self.have_w = bool(d.get("have_w", False))
        self.pending_aw = int(d.get("pending_aw", 0))
        self.pending_wdata = int(d.get("pending_wdata", 0))
        self.pending_wstrb = int(d.get("pending_wstrb", 0))
        self.reads = int(d.get("reads", 0))
        self.writes = int(d.get("writes", 0))


# ---------------------------------------------------------------------------
# OM-Driven Telemetry Decoder (`ZeroSkipRleCodec`, single-beat & multi-beat)
# Flit layout (W = 64, payloadW = 46):
#   [63:62] kind: 00 = IdleSync, 01 = Assert/LtlAssert, 10 = Cover, 11 = Print
#   [61:46] delta_cycles (16-bit zero-skip delta since previous flit)
#   [45:0]  payload:
#     - Assert/Cover: bitmask of active events
#     - Print (single-beat, printMultiBeat=False): [45:46-idW] printId + [45-idW:0] packed arg bits
#     - Print (multi-beat, printMultiBeat=True):
#         Header (isCont=0): [0][isLast][printId : idW][args_lo : headArgBits]
#         Cont   (isCont=1): [1][isLast][args_chunk : contArgBits] (LSB-first)
# ---------------------------------------------------------------------------
class TelemetryDriver:
    def __init__(self, om_path: Path, print_trace: bool = False) -> None:
        self.om = json.loads(om_path.read_text())
        self.print_trace = print_trace
        self.assert_labels: List[str] = []
        self.cover_labels: List[str] = []
        for ev in self.om.get("events", []):
            if ev["kind"] == "Cover":
                self.cover_labels.append(ev["label"])
            else:
                self.assert_labels.append(ev["label"])
        self.prints: Dict[int, dict] = {p["id"]: p for p in self.om.get("prints", [])}

        slots = self.om.get("telemetrySlots", [])
        slot0 = slots[0] if slots else {}
        self.flit_width = int(slot0.get("flitWidth", 64))
        self.payload_width = max(1, self.flit_width - 18)
        self.print_id_width = int(slot0.get("printIdWidth", 11))
        self.print_multi_beat = bool(slot0.get("printMultiBeat", False))
        self.print_head_arg_bits = int(
            slot0.get(
                "printHeadArgBits",
                (self.payload_width - 2 - self.print_id_width)
                if self.print_multi_beat
                else (self.payload_width - self.print_id_width),
            )
        )
        self.print_cont_arg_bits = int(
            slot0.get("printContArgBits", (self.payload_width - 2) if self.print_multi_beat else 0)
        )

        self.total_flits = 0
        self.idle_syncs = 0
        self.assert_failures: List[Tuple[int, str]] = []
        self.cover_hits: Dict[str, int] = {}
        self.retired_pcs: List[int] = []
        self.decoded_prints: List[Tuple[int, int, int]] = []  # (cycle, print_id, packed_args_int)
        self.print_count = 0
        self._reconstructed_cycle = 0

        # Multi-beat print reassembly state
        self._in_multi_print = False
        self._cur_print_id = 0
        self._cur_print_cycle = 0
        self._cur_print_bits = 0
        self._cur_print_shift = 0

    def _finish_print(self, pid: int, cyc: int, packed_args: int) -> None:
        self.print_count += 1
        self.decoded_prints.append((cyc, pid, packed_args))
        pc = packed_args & 0xFFFFFFFF
        self.retired_pcs.append(pc)
        if self.print_trace:
            pinfo = self.prints.get(pid)
            fmt = pinfo["formatString"].strip() if pinfo else "retire pc=0x%08x"
            arg_widths = pinfo.get("argWidths", []) if pinfo else []
            if arg_widths:
                vals: List[int] = []
                shift = 0
                for w in arg_widths:
                    bw = max(1, int(w))
                    vals.append((packed_args >> shift) & ((1 << bw) - 1))
                    shift += bw
                try:
                    rendered = fmt % (tuple(vals) if len(vals) > 1 else vals[0])
                except TypeError:
                    rendered = f"{fmt} args={[hex(v) for v in vals]}"
            else:
                try:
                    rendered = fmt % pc
                except TypeError:
                    rendered = f"{fmt} (0x{packed_args:x})"
            print(f"[Trace cyc={cyc}] {rendered}")

    def consume_flit(self, flit: int) -> None:
        self.total_flits += 1
        kind = (flit >> (self.flit_width - 2)) & 0x3
        delta = (flit >> self.payload_width) & 0xFFFF
        payload = flit & ((1 << self.payload_width) - 1)
        self._reconstructed_cycle += delta + 1

        if kind == 0:
            self.idle_syncs += 1
        elif kind == 1:
            for i, label in enumerate(self.assert_labels[: self.payload_width]):
                if (payload >> i) & 1:
                    self.assert_failures.append((self._reconstructed_cycle, label))
                    print(f"[Telemetry] ASSERT FAILED: cyc={self._reconstructed_cycle} label={label} (mask=0x{payload:x})")
        elif kind == 2:
            for i, label in enumerate(self.cover_labels[: self.payload_width]):
                if (payload >> i) & 1:
                    self.cover_hits[label] = self.cover_hits.get(label, 0) + 1
        elif kind == 3:
            if not self.print_multi_beat:
                pid = (payload >> self.print_head_arg_bits) & ((1 << self.print_id_width) - 1)
                args_val = payload & ((1 << self.print_head_arg_bits) - 1)
                self._finish_print(pid, self._reconstructed_cycle, args_val)
            else:
                is_cont = ((payload >> (self.payload_width - 1)) & 1) != 0
                is_last = ((payload >> (self.payload_width - 2)) & 1) != 0
                if not is_cont:
                    pid = (payload >> self.print_head_arg_bits) & ((1 << self.print_id_width) - 1)
                    head_bits = payload & ((1 << self.print_head_arg_bits) - 1)
                    self._cur_print_id = pid
                    self._cur_print_cycle = self._reconstructed_cycle
                    self._cur_print_bits = head_bits
                    self._cur_print_shift = self.print_head_arg_bits
                    self._in_multi_print = not is_last
                    if is_last:
                        self._finish_print(self._cur_print_id, self._cur_print_cycle, self._cur_print_bits)
                        self._cur_print_bits = 0
                        self._cur_print_shift = 0
                elif self._in_multi_print:
                    chunk = payload & ((1 << self.print_cont_arg_bits) - 1)
                    self._cur_print_bits |= chunk << self._cur_print_shift
                    self._cur_print_shift += self.print_cont_arg_bits
                    if is_last:
                        self._in_multi_print = False
                        self._finish_print(self._cur_print_id, self._cur_print_cycle, self._cur_print_bits)
                        self._cur_print_bits = 0
                        self._cur_print_shift = 0

    def to_dict(self) -> dict:
        return {
            "total_flits": self.total_flits,
            "idle_syncs": self.idle_syncs,
            "assert_failures": [[c, lbl] for c, lbl in self.assert_failures],
            "cover_hits": dict(self.cover_hits),
            "retired_pcs": list(self.retired_pcs),
            "decoded_prints": [[c, pid, f"0x{val:x}"] for c, pid, val in self.decoded_prints],
            "print_count": self.print_count,
            "reconstructed_cycle": self._reconstructed_cycle,
            "in_multi_print": self._in_multi_print,
            "cur_print_id": self._cur_print_id,
            "cur_print_cycle": self._cur_print_cycle,
            "cur_print_bits": f"0x{self._cur_print_bits:x}",
            "cur_print_shift": self._cur_print_shift,
        }

    def from_dict(self, d: dict) -> None:
        self.total_flits = int(d.get("total_flits", 0))
        self.idle_syncs = int(d.get("idle_syncs", 0))
        self.assert_failures = [(int(c), str(lbl)) for c, lbl in d.get("assert_failures", [])]
        self.cover_hits = {str(k): int(v) for k, v in d.get("cover_hits", {}).items()}
        self.retired_pcs = [int(x) for x in d.get("retired_pcs", [])]
        self.decoded_prints = [
            (int(c), int(pid), int(val, 16) if isinstance(val, str) else int(val))
            for c, pid, val in d.get("decoded_prints", [])
        ]
        self.print_count = int(d.get("print_count", 0))
        self._reconstructed_cycle = int(d.get("reconstructed_cycle", 0))
        self._in_multi_print = bool(d.get("in_multi_print", False))
        self._cur_print_id = int(d.get("cur_print_id", 0))
        self._cur_print_cycle = int(d.get("cur_print_cycle", 0))
        bits_raw = d.get("cur_print_bits", "0x0")
        self._cur_print_bits = int(bits_raw, 16) if isinstance(bits_raw, str) else int(bits_raw)
        self._cur_print_shift = int(d.get("cur_print_shift", 0))


# ---------------------------------------------------------------------------
# Generic UltraScale+ ZoomiePlan FF Decode & ZINI Frame Patch Helpers
# ---------------------------------------------------------------------------
def decode_phys_cells_from_frames(
    zoomie_plan: dict, raw_frames_by_far: Dict[int, List[int]]
) -> Dict[str, int]:
    """Decode all physical FFs from raw bit-swapped ICAPE3 capture frames (active-low UltraScale+ CLB readback)."""
    logical_by_far = {
        far: [selectmap_bitswap32(w) for w in raw[122 : 122 + 93]]
        for far, raw in raw_frames_by_far.items()
    }
    cells: Dict[str, int] = {}
    for b in zoomie_plan["ffBindings"]:
        far = int(b["frameAddr"])
        off = int(b["frameOffset"])
        w = logical_by_far[far][off // 32]
        raw_bit = (w >> (off % 32)) & 1
        q = raw_bit ^ 1  # UltraScale+ CLB readback is active-low (~Q)
        if b.get("inverted", False):
            q ^= 1
        cells[b["relCell"]] = q
    return cells


def patch_static_frames_for_restore(
    zoomie_plan: dict, static_frames_by_far: Dict[int, List[int]], target_cells: Dict[str, int]
) -> Dict[int, List[int]]:
    """Read-modify-write patch ONLY each target FF's ZINI bit (`frameOffset`, active-low) leaving ZSRVAL untouched."""
    patched = {far: list(words) for far, words in static_frames_by_far.items()}
    for b in zoomie_plan["ffBindings"]:
        cell = b["relCell"]
        if cell not in target_cells:
            continue
        far = int(b["frameAddr"])
        off = int(b["frameOffset"])
        q = int(target_cells[cell]) & 1
        if b.get("inverted", False):
            q ^= 1
        zini_bit = q ^ 1  # Active-low ZINI (~INIT)
        w_idx = off // 32
        b_idx = off % 32
        if zini_bit:
            patched[far][w_idx] |= 1 << b_idx
        else:
            patched[far][w_idx] &= ~(1 << b_idx)
    return patched


# ---------------------------------------------------------------------------
# Main FireSim Host Driver Loop
# ---------------------------------------------------------------------------
def main() -> int:
    ap = argparse.ArgumentParser(description="Zaozi FAME-1 FireSim Host for Standalone DitDah32 RISC-V Core")
    ap.add_argument("--backend", choices=["xdma", "jtag-axi"], default="xdma")
    ap.add_argument("--xdma-dev", default="/dev/xdma0_user")
    ap.add_argument("--h2c-dev", default="/dev/xdma0_h2c_0")
    ap.add_argument("--c2h-dev", default="/dev/xdma0_c2h_0")
    ap.add_argument(
        "--pcie-lanes",
        type=int,
        choices=[1, 2, 4, 8, 16],
        default=None,
        help="Optional override for PCIe Gen3 link width (1, 2, 4, 8, 16); auto-detected from REG_TRANSPORT_CAPS by default",
    )
    ap.add_argument(
        "--dma-width",
        type=int,
        choices=[64, 128, 256, 512],
        default=None,
        help="Optional override for XDMA AXI-Stream beat width in bits (64, 128, 256, 512); auto-detected by default",
    )
    ap.add_argument(
        "--vivado-cmd",
        default=os.environ.get("FAME_VIVADO_CMD", "vivado -mode tcl -nolog -nojournal"),
        help="Vivado command to launch in Tcl mode (default: $FAME_VIVADO_CMD or 'vivado -mode tcl -nolog -nojournal')",
    )
    ap.add_argument(
        "--vivado-module",
        default=os.environ.get("FAME_VIVADO_MODULE", None),
        help="Optional environment module to load before launching Vivado (e.g. xilinx/vivado/2026.2)",
    )
    ap.add_argument(
        "--vivado-license",
        default=os.environ.get("XILINXD_LICENSE_FILE", None),
        help="Optional XILINXD_LICENSE_FILE override for Vivado",
    )
    ap.add_argument("--program", default=None, help="Bitstream (.bit) to program before running (jtag-axi only)")
    ap.add_argument("--probes", default=None, help="Debug probes (.ltx) file (jtag-axi only)")
    ap.add_argument("--image", required=True, help="Flat RV32E/I binary image (e.g. hello.bin)")
    ap.add_argument("--om", required=True, help="Golden Gate FAME OM JSON (fame_om.json)")
    ap.add_argument("--plan", default=None, help="Optional SnapshotPlan JSON from `Main plan` for ICAPE3 capture")
    ap.add_argument("--fars", nargs="*", default=[], help="Optional explicit hex SLR1 FAR list for ICAPE3 capture")
    ap.add_argument("--max-fars", type=int, default=0, help="Limit number of captured FARs (0 = all in plan)")
    ap.add_argument("--sram-depth", type=int, default=256, help="ScratchpadSram depth to drain via FameMemDrain")
    ap.add_argument("--snapshot-out", default=None, help="Write hw_snapshot.json for `Main decode`")
    ap.add_argument("--max-steps", type=int, default=600, help="Safety bound on FAME-1 host bridge steps")
    ap.add_argument("--step-quantum", type=int, default=20, help="Target cycles per FAME-1 quantum (models DRAM latency)")
    ap.add_argument("--post-hello-steps", type=int, default=20, help="Extra steps after UART newline so SRAM[4] & done: settle")
    ap.add_argument("--print-trace", action="store_true", help="Print every decoded retired PC from telemetry")
    ap.add_argument(
        "--zoomie-window",
        nargs=2,
        type=int,
        metavar=("T0", "W"),
        default=None,
        help="Capture real mid-execution Zoomie window [T0, T0+W): T0 ICAPE3+SRAM snapshot, exact W-cycle stimulus/outputs, and T1=T0+W golden ICAPE3 snapshot",
    )
    ap.add_argument(
        "--zoomie-dir",
        default=None,
        help="Output directory for --zoomie-window artifacts (snapshot_t0.json, snapshot_t1.json, boundary_stimulus.jsonl, golden_outputs.jsonl)",
    )
    ap.add_argument(
        "--save-checkpoint",
        default=None,
        help="Save a portable FameCheckpoint JSON at --checkpoint-cycle (requires --plan zoomie_plan.json)",
    )
    ap.add_argument(
        "--checkpoint-cycle",
        type=int,
        default=500,
        help="Target cycle T0 at which to capture a FameCheckpoint (default: 500)",
    )
    ap.add_argument(
        "--restore-checkpoint",
        default=None,
        help="Restore a saved FameCheckpoint JSON onto real FPGA (WCFG ZINI + STARTUPE3.GSR + FameMemRestore + Host Bridge) and resume to completion",
    )
    ap.add_argument(
        "--test-checkpoint-roundtrip",
        type=int,
        default=None,
        metavar="T0",
        help="End-to-end silicon proof: run 0->T0, save FameCheckpoint, WIPE FPGA FFs + SRAM + Host state, restore FameCheckpoint onto FPGA, verify 100%% FF match, and resume to completion",
    )
    args = ap.parse_args()

    dram = DramBridge(mem_bytes=1 << 20)
    img_bytes = dram.load_binary(Path(args.image))
    tel = TelemetryDriver(Path(args.om), print_trace=args.print_trace)
    print(f"[Host] Loaded {args.image} ({img_bytes} bytes) into Host DRAM Bridge")
    print(f"[Host] Loaded OM: {len(tel.assert_labels)} asserts, "
          f"{len(tel.cover_labels)} covers, {len(tel.prints)} prints")

    if args.backend == "xdma":
        simif: SimIf = XdmaSimIf(
            args.xdma_dev,
            h2c_dev=args.h2c_dev,
            c2h_dev=args.c2h_dev,
            pcie_lanes=args.pcie_lanes,
            dma_data_width=args.dma_width,
        )
    else:
        simif = JtagAxiSimIf(
            vivado_cmd=args.vivado_cmd,
            bit_file=args.program,
            ltx_file=args.probes,
            vivado_license=args.vivado_license,
            vivado_module=args.vivado_module,
        )

    try:
        # 1. Verify Hardware Bridge Magic & Status
        magic = simif.read32(REG_MAGIC)
        status = simif.read32(REG_STATUS)
        print(f"[FPGA] MAGIC=0x{magic:08x} STATUS=0x{status:08x} "
              f"(pcie_lnk_up={(status >> 8) & 1}, icap_avail={(status >> 2) & 1})")
        if magic != EXPECTED_MAGIC:
            raise RuntimeError(f"MAGIC mismatch: got 0x{magic:08x}, expected 0x{EXPECTED_MAGIC:08x}")

        # Resolve SLR1 FAR list & ZoomiePlan upfront
        far_list: List[int] = []
        zoomie_plan_obj: Optional[dict] = None
        if args.plan:
            plan_js = json.loads(Path(args.plan).read_text())
            if "plan" in plan_js and "ffBindings" in plan_js["plan"]:
                zoomie_plan_obj = plan_js["plan"]
            for fr in plan_js.get("farFrames", []):
                if fr.get("slr", 1) == 1:
                    far_list.append(int(fr["far"], 16))
        for fh in args.fars:
            v = int(fh, 16)
            if v not in far_list:
                far_list.append(v)
        if args.max_fars > 0:
            far_list = far_list[: args.max_fars]

        def capture_snapshot(out_path: Path, label: str, ctrl_restore: int) -> Tuple[int, List[int], List[dict]]:
            cyc = simif.read32(REG_TARGET_CYCLES)
            simif.write32(REG_CTRL, ctrl_restore | CTRL_MEM_DRAIN_EN)
            sram_w = simif.drain_sram_words(sel=0, depth=args.sram_depth)
            simif.write32(REG_CTRL, ctrl_restore)
            caps: List[dict] = []
            if far_list:
                print(f"\n[Zoomie {label}] Capturing {len(far_list)} SLR1 ICAPE3 frames + SRAM at cycle={cyc}...")
                t_ic = time.time()
                for idx, far in enumerate(far_list):
                    raw = simif.icap_capture_frame(far, rd_words=220)
                    caps.append({
                        "slr": 1,
                        "far": f"0x{far:08x}",
                        "words": [f"0x{w:08x}" for w in raw],
                    })
                    if (idx + 1) % 10 == 0 or (idx + 1) == len(far_list):
                        print(f"  ICAPE3 ({label}): {idx + 1}/{len(far_list)} frames ({time.time() - t_ic:.1f}s)")
            payload = {
                "targetCycle": cyc,
                "framesAreBitSwapped": True,
                "memories": {"0": [f"0x{w:016x}" for w in sram_w]},
                "rawIcapCaptures": caps,
            }
            out_path.write_text(json.dumps(payload, indent=2) + "\n")
            print(f"[Zoomie {label}] Wrote {out_path} (targetCycle={cyc})")
            return cyc, sram_w, caps

        def save_fame_checkpoint(
            out_path: Path, ctrl_restore: int, cur_uart: List[str], cur_pending_rx: Optional[int]
        ) -> dict:
            if zoomie_plan_obj is None:
                raise RuntimeError("Checkpoint save/restore requires --plan zoomie_plan.json (with ffBindings)")
            cyc = simif.read32(REG_TARGET_CYCLES)
            idcode = simif.icap_read_idcode()
            simif.write32(REG_CTRL, ctrl_restore | CTRL_MEM_DRAIN_EN)
            sram_w = simif.drain_sram_words(sel=0, depth=args.sram_depth)
            simif.write32(REG_CTRL, ctrl_restore)
            raw_by_far: Dict[int, List[int]] = {}
            t_sv = time.time()
            print(f"\n[Checkpoint SAVE] Freezing at cycle={cyc}, IDCODE=0x{idcode:08x}, capturing {len(far_list)} FAR frames + SRAM...")
            for far in far_list:
                raw_by_far[far] = simif.icap_capture_frame(far, rd_words=220)
            phys_cells = decode_phys_cells_from_frames(zoomie_plan_obj, raw_by_far)
            ckpt = {
                "version": 1,
                "topModule": tel.om.get("topName", "fame_target"),
                "targetCycle": cyc,
                "deviceIdcode": idcode,
                "physicalCells": phys_cells,
                "memories": {"0": [f"0x{w:016x}" for w in sram_w]},
                "hostBridgeState": {
                    "dram": dram.to_dict(),
                    "telemetry": tel.to_dict(),
                    "uart_chars": "".join(cur_uart),
                    "pending_rx_flit": f"0x{cur_pending_rx:016x}" if cur_pending_rx is not None else None,
                    "tel_hw_beats": simif.read32(REG_TEL_TOTAL_BEATS),
                },
            }
            out_path.write_text(json.dumps(ckpt, indent=2) + "\n")
            print(
                f"[Checkpoint SAVE] Wrote {out_path} ({len(phys_cells)} FFs, {len(sram_w)} SRAM words, "
                f"uart={''.join(cur_uart)!r}, {time.time() - t_sv:.2f}s)"
            )
            return ckpt

        def restore_fame_checkpoint(
            ckpt: dict, ctrl_restore: int
        ) -> Tuple[List[str], Optional[int]]:
            if zoomie_plan_obj is None:
                raise RuntimeError("Checkpoint restore requires --plan zoomie_plan.json (with ffBindings)")
            t_rs = time.time()
            simif.write32(REG_STEP_CYCLES, 0)
            simif.write32(REG_CTRL, ctrl_restore)
            idcode = int(ckpt.get("deviceIdcode", 0x04B51093))
            target_cells: Dict[str, int] = {k: int(v) for k, v in ckpt["physicalCells"].items()}
            print(f"\n[Checkpoint RESTORE] Restoring cycle={ckpt['targetCycle']} ({len(target_cells)} FFs across {len(far_list)} FAR frames)...")

            # 1. Read static minor-12 CRAM frames (CTL1[23]=0, preserving ZSRVAL & routing bits!)
            static_by_far: Dict[int, List[int]] = {}
            for far in far_list:
                static_by_far[far] = simif.icap_read_static_frame(far, rd_words=220)

            # 2. Patch ONLY ZINI bits (frameOffset) and stream ALL frames back via UG570 ICAPE3 WCFG (single H2C DMA burst on xdma!)
            patched_by_far = patch_static_frames_for_restore(zoomie_plan_obj, static_by_far, target_cells)
            simif.icap_write_frames_batch(patched_by_far, idcode)

            # 3. Trigger safety-keyed 40 ns SRL16E -> STARTUPE3.GSR pulse!
            simif.trigger_gsr_restore()

            # 4. Verify 100% of restored physical FFs immediately via ICAPE3 readback capture!
            verify_raw = {far: simif.icap_capture_frame(far, rd_words=220) for far in far_list}
            got_cells = decode_phys_cells_from_frames(zoomie_plan_obj, verify_raw)
            mismatches = [k for k, v in target_cells.items() if got_cells.get(k) != v]
            print(
                f"[Checkpoint RESTORE] ICAPE3 FF Verify: {len(target_cells) - len(mismatches)}/{len(target_cells)} "
                f"matched ({len(mismatches)} mismatches)"
            )
            if mismatches:
                for k in mismatches[:16]:
                    print(f"  [FF RESTORE MISMATCH] {k}: got={got_cells.get(k)} exp={target_cells[k]}")
                raise RuntimeError(f"FPGA FF Restore verification failed: {len(mismatches)} mismatches!")

            # 5. Restore all Freeze-Mode SRAM words via bidirectional FameMemDrain write port
            mem0_hex = ckpt.get("memories", {}).get("0", [])
            if mem0_hex:
                mem0_words = [int(h, 16) for h in mem0_hex]
                simif.write32(REG_CTRL, ctrl_restore | CTRL_MEM_DRAIN_EN)
                simif.restore_sram_words(sel=0, words=mem0_words)
                chk_sram = simif.drain_sram_words(sel=0, depth=min(8, len(mem0_words)))
                simif.write32(REG_CTRL, ctrl_restore)
                for idx in range(len(chk_sram)):
                    if (chk_sram[idx] & 0xFFFFFFFF) != (mem0_words[idx] & 0xFFFFFFFF):
                        raise RuntimeError(
                            f"SRAM Restore mismatch at [{idx}]: got 0x{chk_sram[idx]:08x}, exp 0x{mem0_words[idx]:08x}"
                        )
                print(
                    "[Checkpoint RESTORE] FameMemRestore SRAM verified: "
                    + " ".join(f"[{i}]=0x{chk_sram[i] & 0xFFFFFFFF:08x}" for i in range(min(5, len(chk_sram))))
                )

            # 6. Restore hardware target_cycles & CTRL + software Host Bridge state
            simif.write32(REG_TARGET_CYCLES, int(ckpt["targetCycle"]) & 0xFFFFFFFF)
            simif.write32(REG_CTRL, ctrl_restore)
            hb = ckpt.get("hostBridgeState", {})
            if "dram" in hb:
                dram.from_dict(hb["dram"])
            if "telemetry" in hb:
                tel.from_dict(hb["telemetry"])
            restored_uart = list(hb.get("uart_chars", ""))
            prx_s = hb.get("pending_rx_flit")
            restored_pending_rx = int(prx_s, 16) if prx_s is not None else None
            print(
                f"[Checkpoint RESTORE] Complete in {time.time() - t_rs:.2f}s! "
                f"Resuming from cycle={simif.read32(REG_TARGET_CYCLES)}, uart={''.join(restored_uart)!r}"
            )
            return restored_uart, restored_pending_rx

        # 2. Reset Host Bridge & Step 8 Target Cycles in Target Reset (unless pure --restore-checkpoint!)
        base_ctrl = CTRL_AUTO_DRAIN_TEL | CTRL_PAUSE_ON_DRAM_TX
        t0 = time.time()
        uart_chars: List[str] = []
        hello_seen = False
        post_hello_rem = args.post_hello_steps
        pending_rx_flit: Optional[int] = None

        if args.restore_checkpoint:
            ckpt_in = json.loads(Path(args.restore_checkpoint).read_text())
            uart_chars, pending_rx_flit = restore_fame_checkpoint(ckpt_in, base_ctrl)
            if "".join(uart_chars).endswith("hello world\n"):
                hello_seen = True
            if pending_rx_flit is not None:
                simif.push_dram_and_step(pending_rx_flit, 0)
                pending_rx_flit = None
            print(f"[UART] Resumed output (prefix={''.join(uart_chars)!r}): ", end="", flush=True)
        else:
            simif.write32(REG_CTRL, base_ctrl | CTRL_HOST_RESET | CTRL_TARGET_RESET)
            simif.write32(REG_CTRL, base_ctrl | CTRL_TARGET_RESET)
            simif.write32(REG_STEP_CYCLES, 8)
            for _ in range(50):
                if simif.read32(REG_STEP_REM) == 0:
                    break
                time.sleep(0.005)
            simif.write32(REG_CTRL, base_ctrl)  # Release target reset!
            print("[UART] Live output: ", end="", flush=True)

        # Helper to step deterministically to exact target cycle T0
        def advance_to_cycle(target_t0: int) -> None:
            nonlocal hello_seen, pending_rx_flit
            while True:
                cur_cyc = simif.read32(REG_TARGET_CYCLES)
                if cur_cyc >= target_t0:
                    break
                step_n = min(args.step_quantum, target_t0 - cur_cyc)
                if pending_rx_flit is not None:
                    simif.push_dram_and_step(pending_rx_flit, step_n)
                    pending_rx_flit = None
                else:
                    simif.write32(REG_STEP_CYCLES, step_n)
                st, tx_flit = simif.poll_status_and_pop_dram()
                if tx_flit is not None:
                    pending_rx_flit = dram.handle_tx_flit(tx_flit)
                if (st & ST_UART_TX_EMPTY) == 0:
                    for ch in simif.drain_uart_tx():
                        c = chr(ch)
                        uart_chars.append(c)
                        print(c, end="", flush=True)
                        if "".join(uart_chars).endswith("hello world\n") and not hello_seen:
                            hello_seen = True
                for f in simif.drain_telemetry():
                    tel.consume_flit(f)
            simif.write32(REG_STEP_CYCLES, 0)
            st, tx_flit = simif.poll_status_and_pop_dram()
            if tx_flit is not None:
                if pending_rx_flit is not None:
                    raise RuntimeError("Unexpected second DRAM_TX while pending_rx_flit is buffered")
                pending_rx_flit = dram.handle_tx_flit(tx_flit)
            for ch in simif.drain_uart_tx():
                c = chr(ch)
                uart_chars.append(c)
                print(c, end="", flush=True)
            for f in simif.drain_telemetry():
                tel.consume_flit(f)

        # 3a-ckpt. Optional Checkpoint Save OR Full Silicon Save -> WIPE -> Restore -> Resume Roundtrip Test!
        if args.test_checkpoint_roundtrip is not None:
            ckpt_t0 = args.test_checkpoint_roundtrip
            ckpt_path = Path(args.save_checkpoint or "fame_checkpoint_t0.json")
            print(f"\n[Roundtrip] Step 1/4: Running DitDah32 deterministically from 0 -> T0={ckpt_t0}...")
            advance_to_cycle(ckpt_t0)
            ckpt = save_fame_checkpoint(ckpt_path, base_ctrl, uart_chars, pending_rx_flit)

            print("\n[Roundtrip] Step 2/4: DESTROYING FPGA FFs (16 reset cycles) + CORRUPTING SRAM[0..7] + WIPING Host Bridge...")
            simif.write32(REG_CTRL, base_ctrl | CTRL_HOST_RESET | CTRL_TARGET_RESET)
            simif.write32(REG_CTRL, base_ctrl | CTRL_TARGET_RESET)
            simif.write32(REG_STEP_CYCLES, 16)
            for _ in range(50):
                if simif.read32(REG_STEP_REM) == 0:
                    break
                time.sleep(0.005)
            simif.write32(REG_CTRL, base_ctrl | CTRL_MEM_DRAIN_EN)
            simif.restore_sram_words(sel=0, words=[0xBAD00000 + i for i in range(8)])
            wiped_sram = simif.drain_sram_words(sel=0, depth=5)
            simif.write32(REG_CTRL, base_ctrl)
            # Confirm FFs actually differ from checkpoint!
            wiped_raw = {far: simif.icap_capture_frame(far, rd_words=220) for far in far_list}
            wiped_cells = decode_phys_cells_from_frames(zoomie_plan_obj, wiped_raw)
            changed_ffs = sum(1 for k, v in ckpt["physicalCells"].items() if wiped_cells.get(k) != v)
            print(
                f"[Roundtrip] Verified WIPE: {changed_ffs} FFs changed from checkpoint, "
                f"SRAM[0]=0x{wiped_sram[0] & 0xFFFFFFFF:08x}, target_cycles={simif.read32(REG_TARGET_CYCLES)}"
            )
            if changed_ffs < 20 or (wiped_sram[0] & 0xFFFFFFFF) != 0xBAD00000:
                raise RuntimeError("WIPE verification failed: FPGA state was not genuinely destroyed!")
            # Wipe host software state completely
            dram.mem[:] = b"\x00" * len(dram.mem)
            dram.reads = dram.writes = 0
            tel = TelemetryDriver(Path(args.om), print_trace=args.print_trace)
            uart_chars = []
            hello_seen = False
            pending_rx_flit = None

            print("\n[Roundtrip] Step 3/4: Restoring FameCheckpoint back onto REAL VU13P silicon...")
            uart_chars, pending_rx_flit = restore_fame_checkpoint(ckpt, base_ctrl)
            if pending_rx_flit is not None:
                simif.push_dram_and_step(pending_rx_flit, 0)
                pending_rx_flit = None

            print(f"\n[Roundtrip] Step 4/4: Resuming execution on VU13P from T0={ckpt_t0} to completion!")
            print(f"[UART] Resumed live output (already had {''.join(uart_chars)!r}): ", end="", flush=True)
        elif args.save_checkpoint and not args.restore_checkpoint:
            advance_to_cycle(args.checkpoint_cycle)
            save_fame_checkpoint(Path(args.save_checkpoint), base_ctrl, uart_chars, pending_rx_flit)
            if pending_rx_flit is not None:
                simif.push_dram_and_step(pending_rx_flit, 0)
                pending_rx_flit = None

        # 3a. Optional Real Silicon Zoomie Window Capture [T0, T0+W)
        if args.zoomie_window is not None:
            win_t0, win_w = args.zoomie_window
            zdir = Path(args.zoomie_dir or "zoomie_capture")
            zdir.mkdir(parents=True, exist_ok=True)
            print(f"\n[Zoomie] Advancing deterministically to T0={win_t0} (window W={win_w})...")
            while True:
                cur_cyc = simif.read32(REG_TARGET_CYCLES)
                if cur_cyc >= win_t0:
                    break
                rem_to_t0 = win_t0 - cur_cyc
                step_n = min(args.step_quantum, rem_to_t0)
                if pending_rx_flit is not None:
                    simif.push_dram_and_step(pending_rx_flit, step_n)
                    pending_rx_flit = None
                else:
                    simif.write32(REG_STEP_CYCLES, step_n)
                st, tx_flit = simif.poll_status_and_pop_dram()
                if tx_flit is not None:
                    pending_rx_flit = dram.handle_tx_flit(tx_flit)
                if (st & ST_UART_TX_EMPTY) == 0:
                    for ch in simif.drain_uart_tx():
                        c = chr(ch)
                        uart_chars.append(c)
                        print(c, end="", flush=True)
                        if "".join(uart_chars).endswith("hello world\n") and not hello_seen:
                            hello_seen = True
                for f in simif.drain_telemetry():
                    tel.consume_flit(f)

            # Drain any residual outputs before freezing at T0
            simif.write32(REG_STEP_CYCLES, 0)
            st, tx_flit = simif.poll_status_and_pop_dram()
            if tx_flit is not None:
                if pending_rx_flit is not None:
                    raise RuntimeError("Unexpected second DRAM_TX while pending_rx_flit is buffered")
                pending_rx_flit = dram.handle_tx_flit(tx_flit)
            for ch in simif.drain_uart_tx():
                c = chr(ch)
                uart_chars.append(c)
                print(c, end="", flush=True)
            for f in simif.drain_telemetry():
                tel.consume_flit(f)

            t0_actual, _, _ = capture_snapshot(zdir / "snapshot_t0.json", "T0", base_ctrl)
            stim_lines: List[str] = []
            gold_lines: List[str] = []
            t_win = time.time()
            for w_idx in range(win_w):
                cyc_now = t0_actual + w_idx
                rx_in = pending_rx_flit
                pending_rx_flit = None
                stim_lines.append(json.dumps({
                    "cycle": cyc_now,
                    "reset": 0,
                    "dram_rx_valid": 1 if rx_in is not None else 0,
                    "dram_rx_flit": f"0x{rx_in or 0:016x}",
                    "uart_rx_valid": 0,
                    "uart_rx_flit": "0x0000000000000000",
                    "telemetry_ready": 1,
                    "telemetry_token": 1,
                    "fame_mem_drain_en": 0,
                    "fame_mem_drain_sel": 0,
                    "fame_mem_drain_addr": 0,
                    "fame_mem_drain_word": 0,
                }))
                dtx, utx, tflit = simif.zoomie_step_one(rx_in)
                gold_lines.append(json.dumps({
                    "cycle": cyc_now,
                    "dram_tx_valid": 1 if dtx is not None else 0,
                    "dram_tx_flit": f"0x{dtx or 0:016x}",
                    "uart_tx_valid": 1 if utx is not None else 0,
                    "uart_tx_flit": f"0x{utx or 0:016x}",
                    "telemetry_valid": 1 if tflit is not None else 0,
                    "telemetry_flit": f"0x{tflit or 0:016x}",
                }))
                if dtx is not None:
                    pending_rx_flit = dram.handle_tx_flit(dtx)
                if utx is not None:
                    c = chr(utx)
                    uart_chars.append(c)
                    print(c, end="", flush=True)
                    if "".join(uart_chars).endswith("hello world\n") and not hello_seen:
                        hello_seen = True
                if tflit is not None:
                    tel.consume_flit(tflit)

            (zdir / "boundary_stimulus.jsonl").write_text("\n".join(stim_lines) + "\n")
            (zdir / "golden_outputs.jsonl").write_text("\n".join(gold_lines) + "\n")
            print(f"\n[Zoomie] Recorded {win_w} exact cycles in {time.time() - t_win:.2f}s "
                  f"(dram_tx={sum(1 for l in gold_lines if '\"dram_tx_valid\": 1' in l)}, "
                  f"uart_tx={sum(1 for l in gold_lines if '\"uart_tx_valid\": 1' in l)}, "
                  f"tel={sum(1 for l in gold_lines if '\"telemetry_valid\": 1' in l)})")

            t1_actual, _, _ = capture_snapshot(zdir / "snapshot_t1.json", "T1", base_ctrl)
            if t1_actual != t0_actual + win_w:
                raise RuntimeError(f"Zoomie window cycle mismatch: T0={t0_actual}, W={win_w}, T1={t1_actual}")
            if pending_rx_flit is not None:
                simif.push_dram_and_step(pending_rx_flit, 0)
                pending_rx_flit = None

        for step_idx in range(args.max_steps):
            simif.write32(REG_STEP_CYCLES, args.step_quantum)
            st, tx_flit = simif.poll_status_and_pop_dram()
            if tx_flit is not None:
                rx_flit = dram.handle_tx_flit(tx_flit)
                simif.push_dram_and_step(rx_flit, 0)

            if (st & ST_UART_TX_EMPTY) == 0:
                for ch in simif.drain_uart_tx():
                    c = chr(ch)
                    uart_chars.append(c)
                    print(c, end="", flush=True)
                    if "".join(uart_chars).endswith("hello world\n") and not hello_seen:
                        hello_seen = True

            if step_idx % 32 == 0:
                for f in simif.drain_telemetry():
                    tel.consume_flit(f)

            if hello_seen:
                post_hello_rem -= 1
                if post_hello_rem <= 0:
                    break

        # Final freeze & drain of UART + Telemetry FIFOs
        simif.write32(REG_STEP_CYCLES, 0)
        for ch in simif.drain_uart_tx():
            c = chr(ch)
            uart_chars.append(c)
            print(c, end="", flush=True)
        for f in simif.drain_telemetry():
            tel.consume_flit(f)

        elapsed = time.time() - t0
        final_cycles = simif.read32(REG_TARGET_CYCLES)
        tel_hw_beats = simif.read32(REG_TEL_TOTAL_BEATS)
        uart_str = "".join(uart_chars)
        if not uart_str.endswith("\n"):
            print()

        print(f"\n=== Real VU13P DitDah32 Execution Summary ({elapsed:.2f}s) ===")
        print(f"Target Cycles       : {final_cycles}")
        print(f"DRAM Bridge         : reads={dram.reads} writes={dram.writes}")
        print(f"UART Captured       : {uart_str!r}")
        print(f"Telemetry Slot      : hw_beats={tel_hw_beats} decoded_flits={tel.total_flits} "
              f"prints={tel.print_count} assert_fails={len(tel.assert_failures)} "
              f"uart_tx_byte_covers={tel.cover_hits.get('uart_tx_byte', 0)}")
        if tel.retired_pcs:
            print(f"Retired PC Trace    : first=0x{tel.retired_pcs[0]:08x} last=0x{tel.retired_pcs[-1]:08x} "
                  f"(total={len(tel.retired_pcs)})")

        # 4. Freeze-Mode FameMemDrain on ScratchpadSram (0x2000_0000) + Interlock Check
        simif.write32(REG_CTRL, base_ctrl | CTRL_MEM_DRAIN_EN)
        simif.write32(REG_STEP_CYCLES, 1)
        time.sleep(0.01)
        cyc_frozen = simif.read32(REG_TARGET_CYCLES)
        rem_frozen = simif.read32(REG_STEP_REM)
        simif.write32(REG_STEP_CYCLES, 0)
        print(f"Freeze Interlock    : target_cycles={cyc_frozen} (expected {final_cycles}), step_rem={rem_frozen} (expected 1)")

        sram_words = simif.drain_sram_words(sel=0, depth=args.sram_depth)
        simif.write32(REG_CTRL, base_ctrl)
        dma_stats = simif.read32(REG_DMA_STATS)
        h2c_beats = dma_stats & 0xFFFF
        c2h_beats = (dma_stats >> 16) & 0xFFFF
        print(f"XDMA 512b DMA Beats : h2c={h2c_beats} c2h={c2h_beats}")
        print("FameMemDrain SRAM   : " + " ".join(f"[{i}]=0x{sram_words[i] & 0xFFFFFFFF:08x}" for i in range(min(5, len(sram_words)))))

        # 5. Optional Final UltraScale+ ICAPE3 Readback Capture (SLR1 FAR frames)
        raw_icap_captures = []
        if far_list and args.snapshot_out:
            print(f"[ICAPE3] Capturing {len(far_list)} SLR1 configuration frames (220 words/frame)...")
            t_icap = time.time()
            for idx, far in enumerate(far_list):
                raw = simif.icap_capture_frame(far, rd_words=220)
                raw_icap_captures.append({
                    "slr": 1,
                    "far": f"0x{far:08x}",
                    "words": [f"0x{w:08x}" for w in raw],
                })
                if (idx + 1) % 10 == 0 or (idx + 1) == len(far_list):
                    print(f"  ICAPE3 progress: {idx + 1}/{len(far_list)} frames ({time.time() - t_icap:.1f}s)")

        if args.snapshot_out:
            snap_payload = {
                "targetCycle": final_cycles,
                "framesAreBitSwapped": True,
                "memories": {"0": [f"0x{w:016x}" for w in sram_words]},
                "rawIcapCaptures": raw_icap_captures,
            }
            Path(args.snapshot_out).write_text(json.dumps(snap_payload, indent=2) + "\n")
            print(f"[Snapshot] Wrote {args.snapshot_out}")

        # 6. End-to-End Hardware Assertions
        expected_sram = [0xCAFEBABE, 0x1337C0DE, 0xFA4E0001, 0x12345678, 0xDEADBEEF]
        ok = True
        if uart_str != "hello world\n":
            print(f"FAIL: UART output mismatch: got {uart_str!r}, expected 'hello world\\n'", file=sys.stderr)
            ok = False
        if len(tel.assert_failures) != 0:
            print(f"FAIL: Unexpected LTL assertion failures: {tel.assert_failures}", file=sys.stderr)
            ok = False
        if tel.cover_hits.get("uart_tx_byte", 0) < 12:
            print(f"FAIL: Expected >= 12 uart_tx_byte covers, got {tel.cover_hits.get('uart_tx_byte', 0)}", file=sys.stderr)
            ok = False
        if not tel.retired_pcs or tel.retired_pcs[0] != 0x00000000 or tel.retired_pcs[-1] != 0x00000080:
            print(f"FAIL: Unexpected retired PC range: {tel.retired_pcs[:3]} .. {tel.retired_pcs[-3:]}", file=sys.stderr)
            ok = False
        if cyc_frozen != final_cycles or rem_frozen != 1:
            print("FAIL: Freeze-mode hardware interlock check failed!", file=sys.stderr)
            ok = False
        for idx, exp in enumerate(expected_sram):
            got = sram_words[idx] & 0xFFFFFFFF
            if got != exp:
                print(f"FAIL: FameMemDrain SRAM[{idx}]=0x{got:08x}, expected 0x{exp:08x}", file=sys.stderr)
                ok = False

        if not ok:
            return 1
        print("\nPASS: Standalone DitDah32 RISC-V Core + Syntheke Bridges + Telemetry + FameMemDrain + ICAPE3 verified on VU13P!")
        return 0
    finally:
        simif.close()


if __name__ == "__main__":
    sys.exit(main())
