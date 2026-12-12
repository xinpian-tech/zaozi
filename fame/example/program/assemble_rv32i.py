#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Zero-dependency RV32I assembler for the standalone DitDah32 FAME-1 `hello.S` bring-up program."""

import pathlib
import struct
import sys

# RV32I ABI register numbers (DitDah32 implements RV32E x0..x15; t3 mapped to x11/a1)
X0, T0, T1, T2, S0, S1, A0, A1 = 0, 5, 6, 7, 8, 9, 10, 11


def u_type(imm20: int, rd: int, opcode: int) -> int:
    return ((imm20 & 0xFFFFF) << 12) | ((rd & 0x1F) << 7) | (opcode & 0x7F)


def i_type(imm12: int, rs1: int, funct3: int, rd: int, opcode: int) -> int:
    return ((imm12 & 0xFFF) << 20) | ((rs1 & 0x1F) << 15) | ((funct3 & 0x7) << 12) | ((rd & 0x1F) << 7) | opcode


def s_type(imm12: int, rs2: int, rs1: int, funct3: int, opcode: int) -> int:
    imm = imm12 & 0xFFF
    return (((imm >> 5) & 0x7F) << 25) | ((rs2 & 0x1F) << 20) | ((rs1 & 0x1F) << 15) | ((funct3 & 0x7) << 12) | ((imm & 0x1F) << 7) | opcode


def b_type(offset: int, rs2: int, rs1: int, funct3: int, opcode: int) -> int:
    imm = offset & 0x1FFF
    b12 = (imm >> 12) & 1
    b11 = (imm >> 11) & 1
    b10_5 = (imm >> 5) & 0x3F
    b4_1 = (imm >> 1) & 0xF
    return (b12 << 31) | (b10_5 << 25) | ((rs2 & 0x1F) << 20) | ((rs1 & 0x1F) << 15) | ((funct3 & 0x7) << 12) | (b4_1 << 8) | (b11 << 7) | opcode


def j_type(offset: int, rd: int, opcode: int) -> int:
    imm = offset & 0x1FFFFF
    b20 = (imm >> 20) & 1
    b10_1 = (imm >> 1) & 0x3FF
    b11 = (imm >> 11) & 1
    b19_12 = (imm >> 12) & 0xFF
    return (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | ((rd & 0x1F) << 7) | opcode


def lui(rd: int, imm20: int) -> int:
    return u_type(imm20, rd, 0x37)


def addi(rd: int, rs1: int, imm12: int) -> int:
    return i_type(imm12, rs1, 0x0, rd, 0x13)


def andi(rd: int, rs1: int, imm12: int) -> int:
    return i_type(imm12, rs1, 0x7, rd, 0x13)


def lb(rd: int, offset: int, rs1: int) -> int:
    return i_type(offset, rs1, 0x0, rd, 0x03)


def lw(rd: int, offset: int, rs1: int) -> int:
    return i_type(offset, rs1, 0x2, rd, 0x03)


def sw(rs2: int, offset: int, rs1: int) -> int:
    return s_type(offset, rs2, rs1, 0x2, 0x23)


def beq(rs1: int, rs2: int, offset: int) -> int:
    return b_type(offset, rs2, rs1, 0x0, 0x63)


def bne(rs1: int, rs2: int, offset: int) -> int:
    return b_type(offset, rs2, rs1, 0x1, 0x63)


def jal(rd: int, offset: int) -> int:
    return j_type(offset, rd, 0x6F)


def load_imm32(rd: int, val: int) -> list[int]:
    val &= 0xFFFFFFFF
    lo = val & 0xFFF
    hi = (val >> 12) & 0xFFFFF
    if lo >= 0x800:
        lo -= 0x1000
        hi = (hi + 1) & 0xFFFFF
    return [lui(rd, hi), addi(rd, rd, lo)]


def build_hello_image() -> tuple[bytes, dict[str, int]]:
    insns: list[int] = []
    labels: dict[str, int] = {}

    def pc() -> int:
        return len(insns) * 4

    labels["_start"] = pc()
    # 1. Scratchpad SRAM signature writes (0x2000_0000)
    insns.append(lui(S0, 0x20000))
    for idx, word in enumerate([0xCAFEBABE, 0x1337C0DE, 0xFA4E0001, 0x12345678]):
        insns.extend(load_imm32(T0, word))
        insns.append(sw(T0, idx * 4, S0))
    # Read back SRAM[0] into s1 (x9) = 0xCAFEBABE
    insns.append(lw(S1, 0, S0))

    # 2. UART print loop ("hello world\n" at 0x90 -> UART_BASE 0x1000_0000)
    insns.append(lui(T0, 0x10000))
    insns.append(addi(T1, X0, 0x90))
    insns.append(addi(A0, X0, 0))

    labels["next"] = pc()
    insns.append(lb(T2, 0, T1))
    beq_idx = len(insns)
    insns.append(0)  # placeholder beq t2, x0, finish

    labels["wait"] = pc()
    insns.append(lw(A1, 8, T0))
    insns.append(andi(A1, A1, 1))
    insns.append(bne(A1, X0, labels["wait"] - pc()))
    insns.append(sw(T2, 0, T0))
    insns.append(addi(T1, T1, 1))
    insns.append(addi(A0, A0, 1))
    insns.append(jal(X0, labels["next"] - pc()))

    labels["finish"] = pc()
    insns[beq_idx] = beq(T2, X0, labels["finish"] - (beq_idx * 4))
    insns.append(lw(A1, 8, T0))
    insns.append(andi(A1, A1, 1))
    insns.append(bne(A1, X0, labels["finish"] - pc()))
    # Write completion marker 0xDEAD_BEEF to SRAM[4] (0x2000_0010)
    insns.extend(load_imm32(T2, 0xDEADBEEF))
    insns.append(sw(T2, 16, S0))

    labels["done"] = pc()
    insns.append(jal(X0, 0))  # j done

    assert pc() <= 0x90, f"Code overflowed 0x90: pc=0x{pc():x}"
    buf = bytearray(0xB0)
    for i, w in enumerate(insns):
        struct.pack_into("<I", buf, i * 4, w)
    msg = b"hello world\n\x00"
    buf[0x90 : 0x90 + len(msg)] = msg
    labels["message"] = 0x90
    return bytes(buf), labels


def main() -> None:
    out_dir = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else pathlib.Path(".")
    out_dir.mkdir(parents=True, exist_ok=True)
    img, labels = build_hello_image()
    (out_dir / "hello.bin").write_bytes(img)
    with (out_dir / "hello.hex").open("w") as f:
        for off in range(0, len(img), 4):
            w = struct.unpack_from("<I", img, off)[0]
            f.write(f"{w:08x}\n")
    print(
        f"ASSEMBLE_OK: {len(img)} bytes -> {out_dir / 'hello.bin'} "
        + " ".join(f"{k}=0x{v:02x}" for k, v in labels.items())
    )


if __name__ == "__main__":
    main()
