# SPDX-License-Identifier: Apache-2.0
# Migrated from zaozi/syntheke demo (syntheke/demo/program/hello.S) for standalone DitDah32 FAME-1 bring-up.
# Boots directly from resetVector = 0x0000_0000:
#   1. Writes 4 recognizable words to on-chip Scratchpad SRAM (0x2000_0000) & verifies readback into s1 (x9)
#   2. Prints "hello world\n" to migrated UartGen (0x1000_0000), counting chars in s2 (x10)
#   3. Writes completion marker 0xDEAD_BEEF to 0x2000_0010 and halts in `done: j done`
# Uses only RV32E registers (x0..x15) supported by DitDah32.

    .option norvc
    .section .text
    .globl _start

_start:
    # Scratchpad SRAM base = 0x2000_0000
    lui   s0, 0x20000
    # Write 0xCAFE_BABE to SRAM[0]
    lui   t0, 0xCAFEF
    addi  t0, t0, -1090       # 0xCAFEF000 - 0x442 = 0xCAFE_BABE
    sw    t0, 0(s0)
    # Write 0x1337_C0DE to SRAM[1]
    lui   t0, 0x1337C
    addi  t0, t0, 0x0DE
    sw    t0, 4(s0)
    # Write 0xFA4E_0001 to SRAM[2]
    lui   t0, 0xFA4E0
    addi  t0, t0, 1
    sw    t0, 8(s0)
    # Write 0x1234_5678 to SRAM[3]
    lui   t0, 0x12345
    addi  t0, t0, 0x678
    sw    t0, 12(s0)
    # Read back SRAM[0] into s1 (x9 = 0xCAFE_BABE) for ICAPE3 GPR verification
    lw    s1, 0(s0)

    # UART print loop (migrated verbatim from syntheke/demo/program/hello.S)
    lui   t0, 0x10000         # UART_BASE = 0x1000_0000
    addi  t1, x0, 0x90        # message at 0x0000_0090
    addi  a0, x0, 0           # char counter (x10)
next:
    lb    t2, 0(t1)
    beq   t2, x0, finish
wait:
    lw    a1, 8(t0)           # UART status register (bit 0 = txBusy)
    andi  a1, a1, 1
    bne   a1, x0, wait
    sw    t2, 0(t0)           # UART transmit register
    addi  t1, t1, 1
    addi  a0, a0, 1
    j     next

finish:
    # Wait for final character to finish shifting out of UartGen
    lw    a1, 8(t0)
    andi  a1, a1, 1
    bne   a1, x0, finish
    # Write completion marker 0xDEAD_BEEF to SRAM[4] (0x2000_0010)
    lui   t2, 0xDEADC
    addi  t2, t2, -273        # 0xDEADC000 - 0x111 = 0xDEAD_BEEF
    sw    t2, 16(s0)

    .globl done
done:
    j     done

    .org 0x90
message:
    .asciz "hello world\n"
    .balign 4
