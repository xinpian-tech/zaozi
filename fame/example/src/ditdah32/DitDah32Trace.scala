// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 DitDah32 Authors / Zaozi Contributors
package com.vowstar.ditdah32

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

class DitDah32Probe(parameter: DitDah32Parameter) extends DVBundle[DitDah32Parameter, DitDah32Layers](parameter):
  private def dv             = layers("DV")
  val traceValid             = Option.when(parameter.enableTrace)(ProbeRead(Bool(), dv))
  val tracePc                = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceNextPc            = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceInstr             = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceLen               = Option.when(parameter.enableTrace)(ProbeRead(UInt(3), dv))
  val traceRdWe              = Option.when(parameter.enableTrace)(ProbeRead(Bool(), dv))
  val traceRd                = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.registerIndexBits), dv))
  val traceRdWdata           = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceRs1Addr           = Option.when(parameter.enableTrace)(ProbeRead(UInt(5), dv))
  val traceRs1Rdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceRs2Addr           = Option.when(parameter.enableTrace)(ProbeRead(UInt(5), dv))
  val traceRs2Rdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMemAddr           = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMemRmask          = Option.when(parameter.enableTrace)(ProbeRead(UInt(4), dv))
  val traceMemWmask          = Option.when(parameter.enableTrace)(ProbeRead(UInt(4), dv))
  val traceMemRdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMemWdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMemFault          = Option.when(parameter.enableTrace)(ProbeRead(Bool(), dv))
  val traceMemFaultRmask     = Option.when(parameter.enableTrace)(ProbeRead(UInt(4), dv))
  val traceMemFaultWmask     = Option.when(parameter.enableTrace)(ProbeRead(UInt(4), dv))
  val traceCsrAddr           = Option.when(parameter.enableTrace)(ProbeRead(UInt(12), dv))
  val traceCsrRmask          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceCsrWmask          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceCsrRdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceCsrWdata          = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceTrap              = Option.when(parameter.enableTrace)(ProbeRead(Bool(), dv))
  val traceTrapCause         = Option.when(parameter.enableTrace)(ProbeRead(UInt(4), dv))
  val traceMstatus           = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMstatusPostCommit = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMstatusPreTrap    = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMie               = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMtvec             = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMepc              = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMtval             = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMip               = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceMcause            = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
  val traceIrqPendingMask    = Option.when(parameter.enableTrace)(ProbeRead(UInt(parameter.xlen), dv))
