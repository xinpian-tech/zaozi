// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.example

import com.vowstar.ditdah32.{DitDah32Gpr, DitDah32Module, DitDah32Parameter}
import me.jiuyang.syntheke.*
import me.jiuyang.syntheke.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.*
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.example.periph.*
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
import me.jiuyang.zaozi.fame.om.FameOmSnapshot
import me.jiuyang.zaozi.fame.passes.{Fame1TransformPass, ZeroSkipRleCodec}
import me.jiuyang.zaozi.fame.snapshot.{IcapFrameDecoder, LogicAllocationParser, ReplayBundleEmitter, SlrFrameAddr}

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, given}
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.dialect.firrtl.operation.{CircuitApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, Module as MlirModule, ModuleApi as MlirModuleApi, given}

import java.lang.foreign.Arena

/** CLI entrypoint for the migrated `DitDah32` standalone RISC-V FireSim/FAME-1 example:
  *   - `emit <sim|fpga> <outDir>`: negotiates Syntheke bridges, elaborates `DitDah32FameTop`, runs
  *     `GoldenGatePipeline`, and writes SystemVerilog + `fame_om.json` + `fame_readback.xdc` (+ sim stubs for `sim`).
  *   - `plan <fame_om.json> <vivado.ll> <out_plan.json>`: reconciles Vivado `.ll` against FAME OM for `ICAPE3` capture.
  *   - `decode <fame_om.json> <vivado.ll> <hw_snapshot.json> <out_bundle_dir>`: decodes real VU13P `ICAPE3` +
  *     `FameMemDrain` captures into a standard simulator-agnostic `FameReplayBundle`.
  */
object Main:
  def main(args: Array[String]): Unit =
    args.headOption match
      case Some("emit") if args.length >= 3 =>
        val platform  = args(1).toLowerCase match
          case "sim" | "simulation" => TargetPlatform.Simulation
          case "fpga" | "xilinx"    => TargetPlatform.XilinxFpga
          case other                => throw new IllegalArgumentException(s"Unknown platform '$other' (use sim|fpga)")
        val outDir    = os.Path(args(2), os.pwd)
        val pcieOpt   = args.indexOf("--pcie") match
          case idx if idx >= 0 && idx + 1 < args.length => PcieLinkWidth.parse(args(idx + 1))
          case _                                        => PcieLinkWidth.X16
        val transport = FamePcieTransportConfig(linkWidth = pcieOpt)
        os.makeDir.all(outDir)
        emitDesign(platform, outDir, transport)

      case Some("plan") if args.length >= 4 =>
        val omPath  = os.Path(args(1), os.pwd)
        val llPath  = os.Path(args(2), os.pwd)
        val outPath = os.Path(args(3), os.pwd)
        val om      = upickle.default.read[FameOmSnapshot](os.read(omPath))
        val entries = LogicAllocationParser.parse(os.read(llPath))
        val plan    = LogicAllocationParser.reconcile(om, entries, strictMode = false)
        val pkts    = IcapFrameDecoder.buildCapturePackets(plan)
        val desync  = IcapFrameDecoder.buildCaptureDesyncWords()
        val payload = ujson.Obj(
          "llEntryCount"    -> entries.size,
          "coverageTotal"   -> plan.coverage.totalBits,
          "coverageMatched" -> plan.coverage.matchedBits,
          "coveragePct"     -> plan.coverage.coveragePct,
          "farFrames"       -> plan.farFrames.map(f =>
            ujson.Obj("slr" -> f.slr, "far" -> f"0x${f.frameAddr}%08x", "farInt" -> f.frameAddr)
          ),
          "capturePackets"  -> pkts.map(pkt =>
            ujson.Obj(
              "slr"           -> pkt.slr,
              "far"           -> f"0x${pkt.frameAddr}%08x",
              "readWordCount" -> pkt.readWordCount,
              "cmdWordsHex"   -> pkt.cmdWords.map(w => f"0x$w%08x")
            )
          ),
          "desyncWordsHex"  -> desync.map(w => f"0x$w%08x"),
          "plan"            -> upickle.default.writeJs(plan)
        )
        os.write.over(outPath, ujson.write(payload, indent = 2))
        println(
          s"PLAN_OK: llEntries=${entries.size} matched=${plan.coverage.matchedBits}/${plan.coverage.totalBits} (${f"${plan.coverage.coveragePct}%.1f"}%%) farFrames=${plan.farFrames.size}"
        )

      case Some("decode") if args.length >= 5 =>
        val omPath   = os.Path(args(1), os.pwd)
        val llPath   = os.Path(args(2), os.pwd)
        val snapPath = os.Path(args(3), os.pwd)
        val outDir   = os.Path(args(4), os.pwd)
        val om       = upickle.default.read[FameOmSnapshot](os.read(omPath))
        val entries  = LogicAllocationParser.parse(os.read(llPath))
        val plan     = LogicAllocationParser.reconcile(om, entries, strictMode = false)
        val snapJs   = ujson.read(os.read(snapPath))
        val cyc      = snapJs("targetCycle").num.toLong
        val frames   = snapJs("rawIcapCaptures").arr.map { obj =>
          val slr = obj("slr").num.toInt
          val far = java.lang.Long.parseUnsignedLong(obj("far").str.stripPrefix("0x"), 16)
          val raw = obj("words").arr.map(v => java.lang.Integer.parseUnsignedInt(v.str.stripPrefix("0x"), 16)).toArray
          SlrFrameAddr(slr, far) -> IcapFrameDecoder.extractFrameFromRawRead(raw)
        }.toMap
        val mems     = snapJs("memories").obj.map { case (k, v) =>
          k.toInt -> v.arr.map(x => BigInt(x.str.stripPrefix("0x"), 16)).toVector
        }.toMap
        val decoded  = IcapFrameDecoder.decodeSnapshot(
          om = om,
          plan = plan,
          capturedFrames = frames,
          drainedMemChunks = mems,
          targetCycle = cyc,
          framesAreBitSwapped = true,
          activeLowClbReadback = true
        )
        ReplayBundleEmitter.emit(outDir, om, plan, decoded, Vector.empty, windowCycles = 100L)
        println(s"DECODE_OK: regs=${decoded.registers.size} mems=${decoded.memories.size} out=$outDir")
        decoded.registers.filterNot(_.hexValue.forall(_ == '0')).take(24).foreach { r =>
          println(s"  REG ${r.instancePath}.${r.signalName} (${r.width}b) = 0x${r.hexValue}")
        }
        decoded.memories.foreach { m =>
          val nz = m.hexEntries.zipWithIndex.filterNot(_._1.forall(_ == '0'))
          println(
            s"  MEM ${m.instancePath}.${m.memName} (${m.depth}x${m.width}b) nonZero=${nz.size}: ${nz.take(8).map((v, i) => s"[$i]=0x$v").mkString(", ")}"
          )
        }

      case _ =>
        System.err.println(
          "Usage:\n" +
            "  Main emit <sim|fpga> <outDir>\n" +
            "  Main plan <fame_om.json> <vivado.ll> <out_plan.json>\n" +
            "  Main decode <fame_om.json> <vivado.ll> <hw_snapshot.json> <out_bundle_dir>"
        )
        sys.exit(1)

  private def emitDesign(
    platform:  TargetPlatform,
    outDir:    os.Path,
    transport: FamePcieTransportConfig = FamePcieTransportConfig()
  ): Unit =
    val dramProto = FameTokenFlitProtocol("Axi4LiteMem")
    val uartProto = FameTokenFlitProtocol("UartSerial")
    val p         = DitDah32FameParam(resetVector = 0x00000000, uartDivisor = 16, flitWidth = 64)
    val slotP     = FameTelemetrySlotParam("telemetry_clock", "clock", p.flitWidth)

    // 1. Negotiate Syntheke Wrapper with strictly separated Functional Bridges (DRAM + UART) & Telemetry Slot
    val emuDesign = wrapper("DitDah32FameEmu") {
      val clkDom = FameClockDomain.Properties(freqRatioNum = 1, freqRatioDen = 1, mfmr = 1).declare
      val rstDom = FameResetDomain.Properties(clock = clkDom, activeHigh = true).declare

      val dut = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(DitDah32FameDut)) {
        val clk  = inward(FameClockProtocol).fixed(())
        val rst  = inward(FameResetProtocol).fixed(())
        val dram = outward(dramProto).fixed(FameTokenFlitEndpoint("Axi4LiteMem", clkDom, p.flitWidth, tokenCredits = 4))
        val uart = outward(uartProto).fixed(FameTokenFlitEndpoint("UartSerial", clkDom, p.flitWidth, tokenCredits = 4))
        parameters(_ => Right(p))
        (clk, rst, dram, uart)
      }

      val telSlot = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameTelemetrySlot)) {
        val clk       = inward(FameClockProtocol).fixed(())
        val rst       = inward(FameResetProtocol).fixed(())
        val telemetry = outward(FameTelemetryProtocol).fixed(FameTelemetryEndpoint(clkDom, p.flitWidth))
        parameters(_ => Right(slotP))
        (clk, rst, telemetry)
      }

      val dutClk  = dut._1.boundary(clkDom)
      val dutRst  = dut._2.boundary(rstDom)
      val telClk  = telSlot._1.boundary(clkDom)
      val telRst  = telSlot._2.boundary(rstDom)
      val dramOut = dut._3.boundary(FameTokenFlitEndpoint("Axi4LiteMem", clkDom, p.flitWidth, tokenCredits = 4))
      val uartOut = dut._4.boundary(FameTokenFlitEndpoint("UartSerial", clkDom, p.flitWidth, tokenCredits = 4))
      val telOut  = telSlot._3.boundary(FameTelemetryEndpoint(clkDom, p.flitWidth))
      (dutClk, dutRst, telClk, telRst, dramOut, uartOut, telOut)
    }

    val resolved = emuDesign.negotiate
    require(resolved.edges.exists(_.protocol eq dramProto))
    require(resolved.edges.exists(_.protocol eq uartProto))
    require(resolved.edges.exists(_.protocol eq FameTelemetryProtocol))

    // 2. Elaborate Target Island and compile through full GoldenGatePipeline
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      given Context = summon[ContextApi].contextCreate
      firrtlDialectApi.loadDialect
      hwDialectApi.loadDialect
      omDialectApi.loadDialect
      svDialectApi.loadDialect
      emitDialectApi.loadDialect
      ltlDialectApi.loadDialect
      verifDialectApi.loadDialect
      try
        val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
        val circuit                                                    = summon[CircuitApi].op(DitDah32FameTop.moduleName(p))
        mod.getBody.appendOwnedOperation(circuit.operation)
        given org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit = circuit
        val noopDefs                                                   = new org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions:
          def define(
            name:              String,
            owner:             AnyRef,
            hardwareParameter: ujson.Value
          )(module:            => MlirModule
          )(
            using Arena
          ): Unit = ()
        val coreP                                                      = DitDah32Parameter(resetVector = p.resetVector, enableTrace = true, enableDebug = false)
        val cgP                                                        = ClockGateParameter(positive = true, clockDuringReset = false)
        val uartP                                                      = UartP(divisor = p.uartDivisor, base = 0x10000000L, addrBits = 32, dataBits = 32, idBits = 1)
        val dramBrP                                                    = FameAxi4LiteMemBridgeParam(p.flitWidth)
        val uartBrP                                                    = FameUartBridgeParam(divisor = p.uartDivisor, flitWidth = p.flitWidth)
        val sramP                                                      = ScratchpadSramParam(256)
        me.jiuyang.zaozi.default.Elaborate.withDefinitions(noopDefs):
          ClockGate.appendModule(cgP)
          DitDah32Gpr.appendModule(coreP)
          DitDah32Module.appendModule(coreP)
          UartGen.appendModule(uartP)
          ScratchpadSram.appendModule(sramP)
          FameAxi4LiteMemBridge.appendModule(dramBrP)
          FameUartBridge.appendModule(uartBrP)
          FameTelemetrySlot.appendModule(slotP)
          DitDah32FameDut.appendModule(p)
          DitDah32FameTop.appendModule(p)
        circuit.declareInstantiatedModules()
        circuit.declareLayers()

        val cOp = FirrtlIrUtils.findCircuit(mod.getOperation)
        FameSynthekeBridgeExporter.exportToCircuit(
          circuit = cOp,
          resolved = resolved,
          dutModuleName = DitDah32FameDut.moduleName(p),
          slotTagByMod = Map(FameTelemetrySlot.moduleName(slotP) -> slotP)
        )

        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = platform,
            codecCase = ZeroSkipRleCodec.caseName,
            enableStateSnapshot = true,
            preserveStateDontTouch = true,
            enableMemFreezeDrain = true,
            enableIcapBridge = true,
            memDrainChunkBits = 64,
            dutModuleName = Some(DitDah32FameDut.moduleName(p))
          )
        )

        os.write.over(outDir / "DitDah32FameTop.sv", res.verilog)
        os.write.over(outDir / "fame_om.json", upickle.default.write(res.om, indent = 2))
        os.write.over(outDir / "fame_readback.xdc", res.xdc)
        os.write.over(outDir / "fame_transport.json", upickle.default.write(transport, indent = 2) + "\n")
        os.write.over(outDir / "fame_transport.tcl", transport.toVivadoTcl)
        res.rtlTs.foreach(ts => os.write.over(outDir / "fame_rtl_ts.json", upickle.default.write(ts)))
        if platform == TargetPlatform.Simulation then
          os.write.over(outDir / "AbstractClockGate.sv", Fame1TransformPass.abstractClockGateVerilog)
          os.write.over(outDir / "AbstractIcapStub.sv", Fame1TransformPass.abstractIcapStubVerilog)
          os.write.over(outDir / "AbstractStartupStub.sv", Fame1TransformPass.abstractStartupStubVerilog)

        println(s"EMIT_OK ($platform): topName=${res.om.topName} dutName=${res.om.dutName}")
        println(
          s"  bridges=${res.om.bridges.map(b => s"${b.name}:${b.protocolKind}(tel=${b.isTelemetry})").mkString(", ")}"
        )
        println(s"  channels=${res.om.channels.map(c => s"${c.name}:${c.kind}").mkString(", ")}")
        println(s"  coercedResets=${res.om.coercedResets.size}")
        println(s"  events=${res.om.events.map(e => s"${e.label}:${e.kind}").mkString(", ")}")
        println(s"  prints=${res.om.prints.map(_.formatString.trim).mkString(", ")}")
        println(s"  stateElements=${res.om.stateElements.size} (totalBits=${res.om.stateElements.map(_.width).sum})")
        println(
          s"  memDrains=${res.om.memDrains.map(m => s"${m.instancePath}.${m.memName}(${m.depth}x${m.width}b)").mkString(", ")}"
        )
      finally summon[Context].destroy()
    finally arena.close()
end Main
