// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 DitDah32 Authors / Zaozi Contributors
package com.vowstar.ditdah32

object CoreState:
  val RESET:    Int = 0
  val RUN:      Int = 1
  val TRAP:     Int = 2
  val DEBUG:    Int = 2
  val STRADDLE: Int = 3
  val LOAD:     Int = 4
  val STORE:    Int = 5
  val SLEEP:    Int = 6
  val IRQ:      Int = 7

object TrapCause:
  val NONE:          Int = 0
  val ILLEGAL:       Int = 1
  val EBREAK:        Int = 2
  val Rv32eRegister: Int = 3
  val ECALL:         Int = 4
  val LoadMisalign:  Int = 5
  val StoreMisalign: Int = 6
  val AxiError:      Int = 7
  val INTERRUPT:     Int = 8

object CsrAddr:
  val MSTATUS:   Int = 0x300
  val MISA:      Int = 0x301
  val MIE:       Int = 0x304
  val MTVEC:     Int = 0x305
  val MSCRATCH:  Int = 0x340
  val MEPC:      Int = 0x341
  val MCAUSE:    Int = 0x342
  val MTVAL:     Int = 0x343
  val MIP:       Int = 0x344
  val MVENDORID: Int = 0xf11
  val MARCHID:   Int = 0xf12
  val MIMPID:    Int = 0xf13
  val MHARTID:   Int = 0xf14

object CsrBits:
  val MstatusMie:     Int = 3
  val MstatusMpie:    Int = 7
  val MstatusMppLow:  Int = 11
  val MstatusMppHigh: Int = 12
  val IrqSoftware:    Int = 3
  val IrqTimer:       Int = 7
  val IrqExternal:    Int = 11

object StandardCause:
  val InstructionMisaligned: Int = 0
  val IllegalInstruction:    Int = 2
  val BREAKPOINT:            Int = 3
  val LoadMisaligned:        Int = 4
  val StoreMisaligned:       Int = 6
  val EcallM:                Int = 11
