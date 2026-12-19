// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 DitDah32 Authors / Zaozi Contributors
package com.vowstar.ditdah32

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.valuetpe.*

object JtagInstruction:
  val BYPASS0: Int = 0x00
  val IDCODE:  Int = 0x01
  val DTMCS:   Int = 0x10
  val DMI:     Int = 0x11
  val BYPASS1: Int = 0x1f

object TapState:
  val TestLogicReset: Int = 0
  val RunTestIdle:    Int = 1
  val SelectDrScan:   Int = 2
  val CaptureDr:      Int = 3
  val ShiftDr:        Int = 4
  val Exit1Dr:        Int = 5
  val PauseDr:        Int = 6
  val Exit2Dr:        Int = 7
  val UpdateDr:       Int = 8
  val SelectIrScan:   Int = 9
  val CaptureIr:      Int = 10
  val ShiftIr:        Int = 11
  val Exit1Ir:        Int = 12
  val PauseIr:        Int = 13
  val Exit2Ir:        Int = 14
  val UpdateIr:       Int = 15

object DmiOp:
  val NOP:     Int = 0
  val READ:    Int = 1
  val WRITE:   Int = 2
  val SUCCESS: Int = 0
  val FAILED:  Int = 2
  val BUSY:    Int = 3

object DebugRegister:
  val DATA0:        Int = 0x04
  val DATA1:        Int = 0x05
  val DMCONTROL:    Int = 0x10
  val DMSTATUS:     Int = 0x11
  val HARTINFO:     Int = 0x12
  val ABSTRACTCS:   Int = 0x16
  val COMMAND:      Int = 0x17
  val ABSTRACTAUTO: Int = 0x18
  val SBCS:         Int = 0x38
  val SBADDRESS0:   Int = 0x39
  val SBDATA0:      Int = 0x3c
  val HALTSUM0:     Int = 0x40

object AbstractCommandType:
  val AccessRegister: Int = 0
  val AccessMemory:   Int = 2

object AbstractCommandError:
  val NONE:         Int = 0
  val BUSY:         Int = 1
  val NotSupported: Int = 2
  val EXCEPTION:    Int = 3
  val HaltOrResume: Int = 4
  val BUS:          Int = 5
  val OTHER:        Int = 7

object DebugCause:
  val EBREAK:      Int = 1
  val HaltRequest: Int = 3
  val STEP:        Int = 4
  val ResetHalt:   Int = 5

object DebugCsrAddr:
  val DCSR: Int = 0x7b0
  val DPC:  Int = 0x7b1

class HartDebugBundle(parameter: DitDah32Parameter) extends Bundle:
  val haltReq        = Flipped(Bool())
  val resumeReq      = Flipped(Bool())
  val resetReq       = Flipped(Bool())
  val haltOnResetReq = Flipped(Bool())

  val hartHalted    = Aligned(Bool())
  val hartRunning   = Aligned(Bool())
  val hartResumeAck = Aligned(Bool())
  val hartResetAck  = Aligned(Bool())

  val abstractValid   = Flipped(Bool())
  val abstractCmdType = Flipped(UInt(2))
  val abstractWrite   = Flipped(Bool())
  val abstractRegno   = Flipped(UInt(16))
  val abstractSize    = Flipped(UInt(3))
  val abstractData    = Flipped(UInt(parameter.xlen))
  val abstractAddress = Flipped(UInt(parameter.xlen))

  val abstractDone  = Aligned(Bool())
  val abstractError = Aligned(UInt(3))
  val abstractRdata = Aligned(UInt(parameter.xlen))
