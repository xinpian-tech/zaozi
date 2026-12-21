// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, ProbeSource, ProbeWiringHelper}
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*
import org.llvm.circt.scalalib.capi.dialect.chirrtl.given_DialectApi as chirrtlDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  given_AttributeApi,
  given_DialectApi as firrtlDialectApi,
  given_TypeApi,
  FirrtlDirection
}
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, Module as MlirModule, ModuleApi as MlirModuleApi, given}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

import java.lang.foreign.Arena

/** Targeted regressions locking down every P0/P1/P2 finding fixed across PR #204 review clusters A–H. */
object FameReviewFixesSpec extends TestSuite:

  private def withContext[T](body: (Arena, Context) ?=> T): T =
    val arena = Arena.ofConfined()
    try
      given Arena   = arena
      given Context = summon[ContextApi].contextCreate
      try
        chirrtlDialectApi.loadDialect
        firrtlDialectApi.loadDialect
        hwDialectApi.loadDialect
        svDialectApi.loadDialect
        ltlDialectApi.loadDialect
        verifDialectApi.loadDialect
        omDialectApi.loadDialect
        // Ensure `comb` and `seq` dialects are loaded when parsing raw HW MLIR fixtures
        val pmInit   = summon[PassManagerApi].passManagerCreate
        val optsInit = summon[FirtoolApi].firtoolOptionsCreateDefault
        val emptyMod = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
        try
          pmInit.lowFIRRTLToHW(optsInit, "init.fir")
          pmInit.runOnOp(emptyMod.getOperation)
        finally
          emptyMod.destroy()
          pmInit.destroy()
          optsInit.destroy
        body
      finally summon[Context].destroy()
    finally arena.close()

  private def parseMod(
    src: String
  )(
    using Arena,
    Context
  ): MlirModule =
    val m = summon[MlirModuleApi].moduleCreateParse(src)
    require(!m.getOperation.isNull, s"Failed to parse MLIR fixture:\n$src")
    m

  private def findMod(
    circuit: org.llvm.mlir.scalalib.capi.ir.Operation,
    name:    String
  )(
    using Arena
  ): org.llvm.mlir.scalalib.capi.ir.Operation =
    FirrtlIrUtils.allModules(circuit).find(m => FirrtlIrUtils.moduleName(m) == name).get

  val tests = Tests:

    test(
      "R1. Cluster A: nested layerblock path, InnerSym portSymbols padding, Top-local when probe, lowerProbesForFpga & OM fallback"
    ):
      // #2: nested layerblock path must be Vector("L1", "L2"), NOT Vector("L1", "L1", "L2")
      withContext:
        val src =
          """firrtl.circuit "NestedLayerTop" {
            |  firrtl.layer @L1 bind {
            |    firrtl.layer @L2 bind {}
            |  }
            |  firrtl.module @NestedLayerTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    firrtl.layerblock @L1 {
            |      firrtl.layerblock @L1::@L2 {
            |        %n = firrtl.node %a : !firrtl.uint<1>
            |      }
            |    }
            |  }
            |}
            |""".stripMargin
        val mod = parseMod(src)
        try
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topMod  = findMod(circuit, "NestedLayerTop")
          val nodeOp  = FirrtlIrUtils.walkPreOrder(topMod).find(_.getName.str == "firrtl.node").get
          val path    = FirrtlIrUtils.enclosingLayerPath(nodeOp)
          assert(path == Vector("L1", "L2"))
        finally mod.destroy()

      // #3: appendPortToModule pads non-empty portSymbols with hw::InnerSymAttr (passes MLIR verifier)
      withContext:
        val src =
          """firrtl.circuit "PortSymTop" {
            |  firrtl.module @PortSymTop(in %clock: !firrtl.clock sym @clk_sym, in %a: !firrtl.uint<4>) {
            |  }
            |}
            |""".stripMargin
        val mod = parseMod(src)
        try
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topMod  = findMod(circuit, "PortSymTop")
          FirrtlIrUtils.appendPortToModule(topMod, "extra", 1.getUInt, FirrtlDirection.Out, FirrtlIrUtils.unknownLoc)
          assert(mod.getOperation.verify)
        finally mod.destroy()

      // #4: ProbeWiringHelper top-local probe inside firrtl.when does not violate SSA dominance
      withContext:
        val src =
          """firrtl.circuit "TopWhenProbe" {
            |  firrtl.module @TopWhenProbe(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) {
            |    %z = firrtl.constant 0 : !firrtl.uint<1>
            |    firrtl.matchingconnect %y, %z : !firrtl.uint<1>
            |    firrtl.when %en : !firrtl.uint<1> {
            |      %n = firrtl.node %a : !firrtl.uint<1>
            |    }
            |  }
            |}
            |""".stripMargin
        val mod = parseMod(src)
        try
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topMod  = findMod(circuit, "TopWhenProbe")
          val nodeOp  = FirrtlIrUtils.walkPreOrder(topMod).find(_.getName.str == "firrtl.node").get
          val loc     = FirrtlIrUtils.unknownLoc
          val wired   = ProbeWiringHelper.exposeAndResolveInTop(
            circuit,
            Vector(
              ProbeSource(
                moduleName = "TopWhenProbe",
                signal = nodeOp.getResult(0),
                defineBlock = nodeOp.getBlock,
                layerPath = Vector.empty,
                localClockPort = "clock",
                suggestedName = "wprobe",
                tag = "p0"
              )
            ),
            "fame_p"
          )
          val topBody = FirrtlIrUtils.moduleBody(topMod)
          FirrtlIrUtils.emitConnect(topBody, topBody.getArgument(3), wired.head.resolvedValue, loc)
          assert(mod.getOperation.verify)
        finally mod.destroy()

      // #5: lowerProbesForFpga strips enable_layers/disable_layers, extmodule probes, and ref.send->ref.cast uses cleanly
      withContext:
        val src =
          """firrtl.circuit "LayerExtTop" attributes {enable_layers = [@L1]} {
            |  firrtl.layer @L1 bind {}
            |  firrtl.extmodule @ExtProbe(in a: !firrtl.uint<1>, out p: !firrtl.probe<uint<1>, @L1>) attributes {defname = "ExtProbe", knownLayers = [@L1]}
            |  firrtl.module @LayerExtTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {layers = [@L1]} {
            |    %ext_a, %ext_p = firrtl.instance ext @ExtProbe(in a: !firrtl.uint<1>, out p: !firrtl.probe<uint<1>, @L1>)
            |    firrtl.matchingconnect %ext_a, %a : !firrtl.uint<1>
            |    %rs = firrtl.ref.send %a : !firrtl.uint<1>
            |    %rc = firrtl.ref.cast %rs : (!firrtl.probe<uint<1>>) -> !firrtl.probe<uint<1>, @L1>
            |    %rv = firrtl.ref.resolve %rc : !firrtl.probe<uint<1>, @L1>
            |    firrtl.matchingconnect %y, %rv : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod = parseMod(src)
        try
          val res = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              platform = TargetPlatform.Simulation,
              coerceAsyncReset = false,
              synthLtl = false,
              extractSignals = false,
              encodeTelemetry = false,
              enableStateSnapshot = false,
              fame1Transform = false,
              enableLayersForFpga = true
            )
          )
          assert(res.verilog.contains("module LayerExtTop"))
        finally mod.destroy()

      // #17: FameOm falls back to firrtl.class @FameMetadata when discardable fame.om_json is stripped, rejects NUL
      withContext:
        val src =
          """firrtl.circuit "OmTop" {
            |  firrtl.module @OmTop(in %clock: !firrtl.clock) {}
            |}
            |""".stripMargin
        val mod = parseMod(src)
        try
          val circuit   = FirrtlIrUtils.findCircuit(mod.getOperation)
          val snap      = FameOmSnapshot(
            topName = "OmTop",
            dutName = "OmTop",
            clockDomains = Vector(FameClockDomainRecord("clock", 1, 1, 1)),
            telemetrySlots = Vector(FameTelemetrySlotRecord("slot0", "clock", 64, "ZeroSkipRle", 0, 1, 4))
          )
          FameOm.writeToCircuit(circuit, snap)
          // Strip discardable `fame.om_json` to verify reconstruction from `firrtl.class @FameMetadata`
          org.llvm.mlir.CAPI.mlirOperationRemoveDiscardableAttributeByName(
            circuit.segment,
            FameOm.AttrOmJson.toStringRef.segment
          )
          val recovered = FameOm.readFromCircuit(circuit)
          assert(recovered.topName == "OmTop")
          assert(recovered.clockDomains.map(_.name) == Vector("clock"))
          assert(recovered.telemetrySlots.head.printIdWidth == 4)
          intercept[IllegalArgumentException]:
            FameOm.writeToCircuit(circuit, snap.copy(dutName = "bad\u0000name"))
        finally mod.destroy()

    test(
      "R2. Cluster B/C: Fame1 prefix boundary, output Clock & chirrtl.seqmem rejection, Telemetry multi-beat printf"
    ):
      // #19: output Clock port rejected by Fame1TransformPass preflight
      withContext:
        val outClkSrc =
          """firrtl.circuit "OutClkTop" {
            |  firrtl.module @OutClkTop(in %clock: !firrtl.clock, out %clk_out: !firrtl.clock) {
            |    firrtl.matchingconnect %clk_out, %clock : !firrtl.clock
            |  }
            |}
            |""".stripMargin
        val mod       = parseMod(outClkSrc)
        try
          intercept[Exception]:
            GoldenGatePipeline.compileToVerilog(
              mod,
              GoldenGateConfig(platform = TargetPlatform.Simulation, fame1Transform = true, enableStateSnapshot = false)
            )
        finally mod.destroy()

      // #19b: unlowered chirrtl.seqmem rejected by Fame1TransformPass / StateSnapshotPass preflight
      withContext:
        val chirrtlSrc =
          """firrtl.circuit "ChirrtlMemTop" {
            |  firrtl.module @ChirrtlMemTop(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %addr: !firrtl.uint<3>, out %out: !firrtl.uint<8>) {
            |    %mem = chirrtl.seqmem Undefined : !chirrtl.cmemory<uint<8>, 8>
            |    %data, %port = chirrtl.memoryport Read %mem {name = "r"} : (!chirrtl.cmemory<uint<8>, 8>) -> (!firrtl.uint<8>, !chirrtl.cmemoryport)
            |    chirrtl.memoryport.access %port[%addr], %clock : !chirrtl.cmemoryport, !firrtl.uint<3>, !firrtl.clock
            |    firrtl.matchingconnect %out, %data : !firrtl.uint<8>
            |  }
            |}
            |""".stripMargin
        val mod        = parseMod(chirrtlSrc)
        try
          intercept[Exception]:
            StateSnapshotPass().runStandalone(mod.getOperation)
          intercept[Exception]:
            Fame1TransformPass().runStandalone(mod.getOperation)
        finally mod.destroy()

      // #19c: Fame1 prefix boundary — channel prefix `dram` must NOT swallow unrelated port `dramatic`
      withContext:
        val prefixSrc =
          """firrtl.circuit "PrefixTop" attributes {fame.channel_groups_json = "[{\"name\":\"dram\",\"clockDomain\":\"clock\",\"isTelemetry\":false,\"isReadyValid\":true,\"bidirectional\":true,\"portPrefixes\":[\"dram\"]}]"} {
            |  firrtl.module @PrefixTop(
            |    in  %clock: !firrtl.clock,
            |    in  %dram_rx: !firrtl.uint<8>,
            |    in  %dramatic: !firrtl.uint<8>,
            |    out %dram_tx: !firrtl.uint<8>
            |  ) {
            |    %s = firrtl.xor %dram_rx, %dramatic : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
            |    firrtl.matchingconnect %dram_tx, %s : !firrtl.uint<8>
            |  }
            |}
            |""".stripMargin
        val mod       = parseMod(prefixSrc)
        try
          Fame1TransformPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          val dramCh  = om.channels.find(_.name == "dram_sink").get
          assert(dramCh.portsJson.contains("dram_rx"))
          assert(!dramCh.portsJson.contains("dramatic"))
        finally mod.destroy()

      // #8 + Multi-beat Flit Protocol: 64-bit & 128-bit printf serialize losslessly across Header + Continuation beats
      def verifyMultiBeatPrint(argWidth: Int, testVal: BigInt, expectedBeats: Int): Unit =
        withContext:
          val bigPrintSrc =
            s"""firrtl.circuit "BigPrintTop$argWidth" {
               |  firrtl.module @BigPrintTop$argWidth(in %clock: !firrtl.clock, in %reset: !firrtl.uint<1>, in %en: !firrtl.uint<1>, in %big: !firrtl.uint<$argWidth>) {
               |    "firrtl.printf"(%clock, %en, %big) {formatString = "big=%x\\n", name = "p_big"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<$argWidth>) -> ()
               |  }
               |}
               |""".stripMargin
          val mod         = parseMod(bigPrintSrc)
          try
            val res  = GoldenGatePipeline.compileToVerilog(
              mod,
              GoldenGateConfig(
                platform = TargetPlatform.Simulation,
                defaultFlitWidth = 64,
                fame1Transform = false,
                enableStateSnapshot = true,
                enableMemFreezeDrain = false,
                enableIcapBridge = false
              )
            )
            val slot = res.om.telemetrySlots.head
            assert(slot.printMultiBeat)
            assert(slot.printIdWidth == 11)
            assert(slot.printHeadArgBits == 33)
            assert(slot.printContArgBits == 44)

            // Bit-simulate the emitted HW transition system directly to prove exact lossless multi-beat reassembly!
            val ts     = res.rtlTs.get
            val sim    = new BitSimEvaluator(ts)
            val inMap  = ts.inputs.zipWithIndex.toMap
            val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
            var state  = Array.tabulate(ts.states.size)(i => ts.states(i).initVal)

            def mkInputs(rst: Boolean, en: Boolean, big: BigInt): Array[Boolean] =
              val v = new Array[Boolean](ts.inputs.size)
              inMap.get("reset[0]").foreach(i => v(i) = rst)
              inMap.get("en[0]").foreach(i => v(i) = en)
              inMap.get("telemetry_clock_ready[0]").foreach(i => v(i) = true)
              inMap.get("telemetry_clock_token[0]").foreach(i => v(i) = true)
              for b <- 0 until argWidth do inMap.get(s"big[$b]").foreach(i => v(i) = big.testBit(b))
              v

            def readFlit(out: Array[Boolean]): (Boolean, BigInt) =
              val valid = outMap.get("telemetry_clock_valid[0]").exists(out(_))
              var flit  = BigInt(0)
              for b <- 0 until 64 do
                if outMap.get(s"telemetry_clock_flit[$b]").exists(out(_)) then flit = flit.setBit(b)
              (valid, flit)

            // 1 cycle reset, then pulse en=1 with testVal for 1 cycle, then drain continuation beats
            val (sRst, _) = sim.stepSingle(mkInputs(rst = true, en = false, BigInt(0)), state)
            state = sRst
            val beats     = scala.collection.mutable.ArrayBuffer.empty[BigInt]
            for cyc <- 0 until (expectedBeats + 2) do
              val (ns, out)    = sim.stepSingle(mkInputs(rst = false, en = (cyc == 0), testVal), state)
              state = ns
              val (vld, flitW) = readFlit(out)
              if vld then beats += flitW

            assert(beats.size == expectedBeats)
            val payloadMask = (BigInt(1) << 46) - 1
            val headMask    = (BigInt(1) << slot.printHeadArgBits) - 1
            val contMask    = (BigInt(1) << slot.printContArgBits) - 1
            var assembled   = BigInt(0)
            var shift       = 0
            for (flitW, idx) <- beats.zipWithIndex do
              val kind   = ((flitW >> 62) & 0x3).toInt
              val pay    = flitW & payloadMask
              val isCont = pay.testBit(45)
              val isLast = pay.testBit(44)
              assert(kind == 3)
              assert(isCont == (idx > 0))
              assert(isLast == (idx == beats.size - 1))
              if idx == 0 then
                val pid = ((pay >> slot.printHeadArgBits) & ((1 << slot.printIdWidth) - 1)).toInt
                assert(pid == 0)
                assembled |= (pay & headMask)
                shift = slot.printHeadArgBits
              else
                assembled |= ((pay & contMask) << shift)
                shift += slot.printContArgBits
            assert(assembled == testVal)
          finally mod.destroy()

      verifyMultiBeatPrint(64, BigInt("DEADBEEFCAFEBABE", 16), expectedBeats = 2)
      verifyMultiBeatPrint(128, BigInt("0123456789ABCDEFDEADBEEFCAFEBABE", 16), expectedBeats = 4)

      // Preflight still rejects impossible flit widths where payloadW < idW + 3
      withContext:
        val tinySrc =
          """firrtl.circuit "TinyFlitPrintTop" {
            |  firrtl.module @TinyFlitPrintTop(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %big: !firrtl.uint<64>) {
            |    "firrtl.printf"(%clock, %en, %big) {formatString = "big=%x\n", name = "p_big"} : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<64>) -> ()
            |  }
            |}
            |""".stripMargin
        val mod     = parseMod(tinySrc)
        try
          intercept[Exception]:
            GoldenGatePipeline.compileToVerilog(
              mod,
              GoldenGateConfig(
                platform = TargetPlatform.Simulation,
                defaultFlitWidth = 20,
                fame1Transform = false,
                enableStateSnapshot = false
              )
            )
        finally mod.destroy()

    test(
      "R3. Cluster D: LtlSynthesisPass hoisted-concat clock, cross-layerblock cloneCache, outer-when leaf, multi-clock leaves, legacy attr rejection & inner_sym"
    ):
      // #26: firrtl.node sym @keep must survive dead-op pruning after verif.assert is lowered
      withContext:
        val symNodeSrc =
          """firrtl.circuit "SymNodeTop" {
            |  firrtl.module @SymNodeTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    %keep = firrtl.node sym @keep_sig %a : !firrtl.uint<1>
            |    %aa = "firrtl.int.ltl.clocked_atom"(%keep, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %aa {label = "a_keep"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod        = parseMod(symNodeSrc)
        try
          LtlSynthesisPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val sb = new StringBuilder
          mod.getOperation.print(sb ++= _)
          assert(sb.toString().contains("sym @keep_sig"))
        finally mod.destroy()

      // #25 + P1 #50: sibling layerblocks inside outer `when` with inner `when`s must NOT share non-dominating clones,
      // and non-pure values defined in an enclosing outer `when` dominating the layerblock must NOT be spuriously rejected
      withContext:
        val crossLayerSrc =
          """firrtl.circuit "CrossLayerCloneTop" {
            |  firrtl.layer @L1 bind {}
            |  firrtl.layer @L2 bind {}
            |  firrtl.module @CrossLayerCloneTop(
            |    in %clock: !firrtl.clock,
            |    in %g0: !firrtl.uint<1>,
            |    in %g1: !firrtl.uint<1>,
            |    in %g2: !firrtl.uint<1>,
            |    in %a: !firrtl.uint<1>,
            |    in %b: !firrtl.uint<1>
            |  ) {
            |    firrtl.when %g0 : !firrtl.uint<1> {
            |      %rOuter = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<1>
            |      firrtl.matchingconnect %rOuter, %a : !firrtl.uint<1>
            |      firrtl.layerblock @L1 {
            |        firrtl.when %g1 : !firrtl.uint<1> {
            |          %x1 = firrtl.and %rOuter, %b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |          %ax1 = "firrtl.int.ltl.clocked_atom"(%x1, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |          firrtl.int.verif.assert %ax1 {label = "a_l1"} : !firrtl.uint<1>
            |        }
            |      }
            |      firrtl.layerblock @L2 {
            |        firrtl.when %g2 : !firrtl.uint<1> {
            |          %x2 = firrtl.and %rOuter, %b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |          %ax2 = "firrtl.int.ltl.clocked_atom"(%x2, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |          firrtl.int.verif.assert %ax2 {label = "a_l2"} : !firrtl.uint<1>
            |        }
            |      }
            |    }
            |  }
            |}
            |""".stripMargin
        val mod           = parseMod(crossLayerSrc)
        try
          LtlSynthesisPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val dutMod  = findMod(circuit, "CrossLayerCloneTop")
          val topOps  = FirrtlIrUtils.opsIn(FirrtlIrUtils.moduleBody(dutMod))
          assert(!topOps.exists(_.getName.str == "firrtl.and"))
        finally mod.destroy()

      // Hoisted-concat clock preservation: `ltl.concat` combining clocked_atom + clocked_delay preserves clock domain
      withContext:
        val concatSrc =
          """firrtl.circuit "HoistedConcatTop" {
            |  firrtl.module @HoistedConcatTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    %ca = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %db = "firrtl.int.ltl.clocked_delay"(%b, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %cc = "firrtl.int.ltl.concat"(%ca, %db) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    %im = "firrtl.int.ltl.implication"(%cc, %ca) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %im {label = "a_concat"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod       = parseMod(concatSrc)
        try
          LtlSynthesisPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          assert(om.ltlMonitors.exists(m => m.label == "a_concat" && m.clockDomain == "clock"))
        finally mod.destroy()

      // Multi-clock monitor leaf filtering: clkA monitor only connects clkA leaves; clkB monitor only connects clkB leaves
      withContext:
        val multiClkSrc =
          """firrtl.circuit "MultiClkMonTop" {
            |  firrtl.module @MultiClkMonTop(in %clkA: !firrtl.clock, in %clkB: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clkA) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clkB) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %aa {label = "a_domA"} : !firrtl.uint<1>
            |    firrtl.int.verif.assert %bb {label = "a_domB"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod         = parseMod(multiClkSrc)
        try
          LtlSynthesisPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val om      = FameOm.readFromCircuit(circuit)
          assert(om.ltlMonitors.map(m => (m.label, m.clockDomain)).toSet == Set(("a_domA", "clkA"), ("a_domB", "clkB")))
          val monMods =
            FirrtlIrUtils.firrtlModules(circuit).filter(m => FirrtlIrUtils.moduleName(m).startsWith("FameLtlMonitor_"))
          assert(monMods.size == 2)
          for mon <- monMods do
            val leafPorts = FirrtlIrUtils.readPorts(mon).filter(_.name.startsWith("in_"))
            assert(leafPorts.size == 1)
        finally mod.destroy()

      // Legacy `zaozi.ltl.implies` / `zaozi.ltl.iff` discardable attributes must be strictly rejected
      withContext:
        val legacySrc =
          """firrtl.circuit "LegacyLtlAttrTop" {
            |  firrtl.module @LegacyLtlAttrTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |    %im = "firrtl.int.ltl.implication"(%aa, %bb) {zaozi.ltl.implies = true} : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    firrtl.int.verif.assert %im {label = "a_legacy"} : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod       = parseMod(legacySrc)
        try
          intercept[Exception]:
            LtlSynthesisPass().runStandalone(mod.getOperation)
        finally mod.destroy()

    test("R4. Cluster E: FameProtocols singleton eq identity & Syntheke Elaborator for ALL 3 bridges"):
      // #9: FameTokenFlitProtocol & FameFlitStreamProtocol intern per protocolKind for `eq` binding
      assert(FameTokenFlitProtocol("Axi4LiteMem") eq FameTokenFlitProtocol("Axi4LiteMem"))
      assert(FameFlitStreamProtocol("Axi4LiteMem") eq FameFlitStreamProtocol("Axi4LiteMem"))
      assert(!(FameFlitStreamProtocol("Axi4LiteMem") eq FameFlitStreamProtocol("UartSerial")))

      // P0 #44: End-to-end `syntheke.circt.Elaborator` check for ALL THREE Syntheke bridges:
      // `FameTelemetrySlotSyntheke`, `FameAxi4LiteMemBridgeSyntheke`, and `FameUartBridgeSyntheke`!
      val outRoot = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), os.pwd) / "FameAllBridgesSynthTop"
      try
        val design = wrapper("FameAllBridgesSynthTop") {
          val clkDom    = FameClockDomain.Properties().declare
          val rstDom    = FameResetDomain.Properties(clkDom).declare
          val dramProto = FameFlitStreamProtocol("Axi4LiteMem")
          val uartProto = FameFlitStreamProtocol("UartSerial")
          val slot      = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameTelemetrySlotSyntheke)) {
            val clock     = inward(FameClockProtocol).fixed(())
            val reset     = inward(FameResetProtocol).fixed(())
            val telemetry = outward(FameTelemetryProtocol).fixed(FameTelemetryEndpoint(clkDom, flitWidth = 64))
            parameters(_ => Right(FameTelemetrySlotParam("telemetry_clock", "clock", 64)))
            (clock, reset, telemetry)
          }
          val dram      = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameAxi4LiteMemBridgeSyntheke)) {
            val clock = inward(FameClockProtocol).fixed(())
            val reset = inward(FameResetProtocol).fixed(())
            val axi   = inward(FameAxi4LiteProtocol).fixed(FameAxi4LiteEndpoint(clkDom))
            val tx    = outward(dramProto).fixed(FameFlitStreamEndpoint("Axi4LiteMem", clkDom, 64))
            val rx    = inward(dramProto).fixed(FameFlitStreamEndpoint("Axi4LiteMem", clkDom, 64))
            parameters(_ => Right(FameAxi4LiteMemBridgeParam(64)))
            (clock, reset, axi, tx, rx)
          }
          val uart      = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameUartBridgeSyntheke)) {
            val clock  = inward(FameClockProtocol).fixed(())
            val reset  = inward(FameResetProtocol).fixed(())
            val serial = inward(FameUartSerialProtocol).fixed(FameUartSerialEndpoint(clkDom, divisor = 16))
            val tx     = outward(uartProto).fixed(FameFlitStreamEndpoint("UartSerial", clkDom, 64))
            val rx     = inward(uartProto).fixed(FameFlitStreamEndpoint("UartSerial", clkDom, 64))
            parameters(_ => Right(FameUartBridgeParam(divisor = 16, flitWidth = 64)))
            (clock, reset, serial, tx, rx)
          }
          val slotClkB  = slot._1.boundary(clkDom)
          val slotRstB  = slot._2.boundary(rstDom)
          val dramClkB  = dram._1.boundary(clkDom)
          val dramRstB  = dram._2.boundary(rstDom)
          val uartClkB  = uart._1.boundary(clkDom)
          val uartRstB  = uart._2.boundary(rstDom)
          val telB      = slot._3.boundary(FameTelemetryEndpoint(clkDom, flitWidth = 64))
          val axiB      = dram._3.boundary(FameAxi4LiteEndpoint(clkDom))
          val dTxB      = dram._4.boundary(FameFlitStreamEndpoint("Axi4LiteMem", clkDom, 64))
          val dRxB      = dram._5.boundary(FameFlitStreamEndpoint("Axi4LiteMem", clkDom, 64))
          val serB      = uart._3.boundary(FameUartSerialEndpoint(clkDom, divisor = 16))
          val uTxB      = uart._4.boundary(FameFlitStreamEndpoint("UartSerial", clkDom, 64))
          val uRxB      = uart._5.boundary(FameFlitStreamEndpoint("UartSerial", clkDom, 64))
          (slotClkB, slotRstB, dramClkB, dramRstB, uartClkB, uartRstB, telB, axiB, dTxB, dRxB, serB, uTxB, uRxB)
        }.negotiate
        val units  = me.jiuyang.syntheke.circt.Elaborator.elaborate(Seq(design))
        assert(units.nonEmpty)
      finally
        if os.exists(outRoot) then os.remove.all(outRoot)
        val meta = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), os.pwd) / "metadata.json"
        if os.exists(meta) then os.remove(meta)

    test(
      "R5. Cluster F: FDRE INIT, FDCE/FDPE async reset, SRL16E/SRLC32E INIT, declaration order, unique reg names, acyclic vector self-dep, clock_gate test_enable, seq.initial, BRAM parity, port named clk"
    ):
      // #12 & #32: FDRE INIT=1, FDCE/FDPE async CLR/PRE even when clkCe/CE=0
      val ffVerilog =
        """module FfInitTop(input clk, input ce, input d, input r, input clr, input pre, output q0, output q1, output q2);
          |  FDRE #(.INIT(1'b1)) u_fdre(.Q(q0), .C(clk), .CE(ce), .D(d), .R(r));
          |  FDCE #(.INIT(1'b1)) u_fdce(.Q(q1), .C(clk), .CE(ce), .CLR(clr), .D(d));
          |  FDPE #(.INIT(1'b0)) u_fdpe(.Q(q2), .C(clk), .CE(ce), .PRE(pre), .D(d));
          |endmodule
          |""".stripMargin
      val ffTs      = CirctVerilogImporter.importToTransitionSystem(ffVerilog)
      assert(ffTs.states.find(_.name == "u_fdre").get.initVal)
      assert(ffTs.states.find(_.name == "u_fdce").get.initVal)
      assert(!ffTs.states.find(_.name == "u_fdpe").get.initVal)
      // Simulate with CE=0, CLR=1, PRE=1: FDCE must clear 1->0 and FDPE must preset 0->1
      val ffSim     = new BitSimEvaluator(ffTs)
      val inIdx     = ffTs.inputs.zipWithIndex.toMap
      val st0       = Array.tabulate(ffTs.states.size)(i => ffTs.states(i).initVal)
      val inVec     = new Array[Boolean](ffTs.inputs.size)
      inVec(inIdx("clr[0]")) = true
      inVec(inIdx("pre[0]")) = true
      val (st1, _)  = ffSim.stepSingle(inVec, st0)
      assert(!st1(ffTs.stateIndex("u_fdce")))
      assert(st1(ffTs.stateIndex("u_fdpe")))

      // #33: SRL16E & SRLC32E propagate INIT into initial state before first shift (CE=0, A=0 -> 111)
      val srlVerilog   =
        """module SrlInitTop(input clk, input d, output q16, output q32, output q31);
          |  SRL16E #(.INIT(16'h0001)) u16(.Q(q16), .A0(1'b0), .A1(1'b0), .A2(1'b0), .A3(1'b0), .CE(1'b0), .CLK(clk), .D(d));
          |  SRLC32E #(.INIT(32'h80000001)) u32(.Q(q32), .Q31(q31), .A(5'd0), .CE(1'b0), .CLK(clk), .D(d));
          |endmodule
          |""".stripMargin
      val srlTs        = CirctVerilogImporter.importToTransitionSystem(srlVerilog)
      val srlSim       = new BitSimEvaluator(srlTs)
      val srlSt0       = Array.tabulate(srlTs.states.size)(i => srlTs.states(i).initVal)
      val (_, srlOut0) = srlSim.stepSingle(new Array[Boolean](srlTs.inputs.size), srlSt0)
      val outIdx       = srlTs.outputs.map(_._1).zipWithIndex.toMap
      assert(srlOut0(outIdx("q16[0]")))
      assert(srlOut0(outIdx("q32[0]")))
      assert(srlOut0(outIdx("q31[0]")))

      // #34: Leaf declared BEFORE Top -> infers Top, not Leaf; ambiguous 2-root Verilog rejected
      val leafFirstV   =
        """module Leaf(input a, output y);
          |  assign y = a;
          |endmodule
          |module Top(input a, output y);
          |  wire t;
          |  Leaf u(a, t);
          |  assign y = ~t;
          |endmodule
          |""".stripMargin
      val topTs        = CirctVerilogImporter.importToTransitionSystem(leafFirstV)
      assert(topTs.name == "Top")
      val topSim       = new BitSimEvaluator(topTs)
      val (_, topOut0) = topSim.stepSingle(Array(false), Array.empty)
      assert(topOut0(0))
      val ambigV       =
        """module RootA(input a, output y); assign y = a; endmodule
          |module RootB(input a, output y); assign y = ~a; endmodule
          |""".stripMargin
      intercept[IllegalArgumentException]:
        CirctVerilogImporter.importToTransitionSystem(ambigV)

      // #41: Data port named `clk` is preserved identically to `a`
      val clkDataV   =
        """module Top(input clk, output y);
          |  assign y = clk;
          |endmodule
          |""".stripMargin
      val clkDataTs  = CirctVerilogImporter.importToTransitionSystem(clkDataV)
      assert(clkDataTs.inputs == Vector("clk[0]"))
      val clkDataSim = new BitSimEvaluator(clkDataTs)
      assert(!clkDataSim.stepSingle(Array(false), Array.empty)._2(0))
      assert(clkDataSim.stepSingle(Array(true), Array.empty)._2(0))

      // #40: RAMB18E2 parity lane DOUTPADOUTP[0] is a live cutpoint input (not constant 0), DINPADINP emitted as output
      val bramParityV =
        """module BramParityTop(input clk, input [1:0] dinp, output doutp0);
          |  wire [1:0] dp;
          |  RAMB18E2 u_ram(
          |    .ADDRARDADDR(14'd0), .ADDRBWRADDR(14'd0), .ADDRENA(1'b0), .ADDRENB(1'b0),
          |    .CASDIMUXA(1'b0), .CASDIMUXB(1'b0), .CASDINA(16'd0), .CASDINB(16'd0),
          |    .CASDINPA(2'd0), .CASDINPB(2'd0), .CASDOMUXA(1'b0), .CASDOMUXB(1'b0),
          |    .CASDOMUXEN_A(1'b0), .CASDOMUXEN_B(1'b0), .CASOREGIMUXA(1'b0), .CASOREGIMUXB(1'b0),
          |    .CASOREGIMUXEN_A(1'b0), .CASOREGIMUXEN_B(1'b0),
          |    .CLKARDCLK(clk), .CLKBWRCLK(clk),
          |    .DINADIN(16'd0), .DINBDIN(16'd0), .DINPADINP(dinp), .DINPBDINP(2'd0),
          |    .DOUTPADOUTP(dp),
          |    .ENARDEN(1'b1), .ENBWREN(1'b1), .REGCEAREGCE(1'b0), .REGCEB(1'b0),
          |    .RSTRAMARSTRAM(1'b0), .RSTRAMB(1'b0), .RSTREGARSTREG(1'b0), .RSTREGB(1'b0),
          |    .SLEEP(1'b0), .WEA(2'd0), .WEBWE(4'd0)
          |  );
          |  assign doutp0 = dp[0];
          |endmodule
          |""".stripMargin
      val bramTs      = CirctVerilogImporter.importToTransitionSystem(bramParityV)
      assert(bramTs.inputs.contains("bb:u_ram.DOUTPADOUTP[0]"))
      assert(bramTs.outputs.map(_._1).contains("bb:u_ram.DINPADINP[0]"))

      // #36, #37, #38, #39, #12 (HW MLIR direct extractor tests)
      withContext:
        // #36: three registers named r, r, r_0 survive stateIndex round-trip without aliasing
        val regAliasMlir =
          """module {
            |  hw.module @AliasTop(in %clk : !seq.clock, in %d : i1, out y : i3) {
            |    %r1 = seq.firreg %d clock %clk {name = "r"} : i1
            |    %r2 = seq.firreg %d clock %clk {name = "r"} : i1
            |    %r3 = seq.firreg %d clock %clk {name = "r_0"} : i1
            |    %c = comb.concat %r1, %r2, %r3 : i1, i1, i1
            |    hw.output %c : i3
            |  }
            |}
            |""".stripMargin
        val aliasMod     = parseMod(regAliasMlir)
        try
          val ts = CirctHwIrExtractor.extract(aliasMod, "AliasTop")
          assert(ts.states.size == 3)
          assert(ts.stateIndex.size == 3)
        finally aliasMod.destroy()

        // #37: acyclic vector self-dep `%pair = comb.concat %lo, %a; %lo = comb.extract %pair from 0` -> 11 for a=1
        val vecDepMlir =
          """module {
            |  hw.module @VecDepTop(in %a : i1, out pair : i2) {
            |    %pair = comb.concat %lo, %a : i1, i1
            |    %lo = comb.extract %pair from 0 : (i2) -> i1
            |    hw.output %pair : i2
            |  }
            |}
            |""".stripMargin
        val vecMod     = parseMod(vecDepMlir)
        try
          val ts      = CirctHwIrExtractor.extract(vecMod, "VecDepTop")
          val sim     = new BitSimEvaluator(ts)
          val (_, o1) = sim.stepSingle(Array(true), Array.empty)
          assert(o1(0) && o1(1))
        finally vecMod.destroy()

        // #38: 3-operand seq.clock_gate %clk, %en, %test captures when en=0, test=1
        val cgTestMlir =
          """module {
            |  hw.module @CgTestTop(in %clk : !seq.clock, in %en : i1, in %test : i1, in %d : i1, out q : i1) {
            |    %gclk = seq.clock_gate %clk, %en, %test
            |    %q = seq.firreg %d clock %gclk : i1
            |    hw.output %q : i1
            |  }
            |}
            |""".stripMargin
        val cgMod      = parseMod(cgTestMlir)
        try
          val ts       = CirctHwIrExtractor.extract(cgMod, "CgTestTop")
          val sim      = new BitSimEvaluator(ts)
          val inM      = ts.inputs.zipWithIndex.toMap
          val ins      = new Array[Boolean](ts.inputs.size)
          ins(inM("en[0]")) = false
          ins(inM("test[0]")) = true
          ins(inM("d[0]")) = true
          val (st1, _) = sim.stepSingle(ins, Array(false))
          assert(st1(0))
        finally cgMod.destroy()

        // #39: seq.compreg.ce with seq.initial 0xa5 and distinct reset value 0x00 preserves initial state 0xa5
        val initMlir =
          """module {
            |  hw.module @InitTop(in %clk : !seq.clock, in %ce : i1, in %rst : i1, in %d : i8, out q : i8) {
            |    %c0_i8 = hw.constant 0 : i8
            |    %init = seq.initial() {
            |      %c = hw.constant 165 : i8
            |      seq.yield %c : i8
            |    } : () -> !seq.immutable<i8>
            |    %q = seq.compreg.ce %d, %clk, %ce reset %rst, %c0_i8 initial %init : i8
            |    hw.output %q : i8
            |  }
            |}
            |""".stripMargin
        val initMod  = parseMod(initMlir)
        try
          val ts    = CirctHwIrExtractor.extract(initMod, "InitTop")
          val initV = ts.states.zipWithIndex.foldLeft(0) { case (acc, (s, b)) =>
            if s.initVal then acc | (1 << b) else acc
          }
          assert(initV == 0xa5)
        finally initMod.destroy()

    test(
      "R6. Cluster G: Z3SmtRunner parser error precedence, empty windowInputs, missingCells & UNSAT restore rejection"
    ):
      // #29: Z3SmtRunner rejects (error ...) after sat (failed get-value) while accepting benign model-not-available after unsat
      val satErr  = Z3SmtRunner.parseOutput(Vector("sat", "(error \"line 5: unknown constant bad\")"))
      assert(satErr.status.startsWith("error:"))
      val unsatOk = Z3SmtRunner.parseOutput(Vector("unsat", "(error \"line 5: model is not available\")"))
      assert(unsatOk.status == "unsat")

      // #11: ZoomieBmcInverter.invert handles empty windowInputs without IndexOutOfBoundsException
      val dag      = new BoolDagBuilder
      val ts       = BooleanTransitionSystem(
        name = "T",
        inputs = Vector("a[0]"),
        outputs = Vector("y[0]" -> dag.state(0)),
        states = Vector(TsBitSignal("r[0]", "T", "r", 0)),
        nextStates = Vector(dag.input(0)),
        nodes = dag.result
      )
      val rMap     = ZoomieRtlMap(
        rtlModule = "T",
        fpgaModule = "T",
        rtlStateNames = Vector("r[0]"),
        fpgaStateNames = Vector("r[0]"),
        sharedInputs = Vector((0, 0, "a[0]")),
        sharedOutputs = Vector((0, 0, "y[0]")),
        mappings = Vector(RtlBitMapping.Retimed(0)),
        retimingIslands = Vector(RetimingIsland(0, Vector(0), Vector("r[0]"), Vector("y[0]"), Vector.empty)),
        cegarIterations = 1,
        lecProvenOutputs = 0,
        lecTotalOutputs = 1,
        lecProvenStates = 0,
        deadStates = 0,
        retimedStates = 1
      )
      val invEmpty = ZoomieBmcInverter.invert(ts, ts, rMap, Array(false), Vector.empty)
      assert(invEmpty.islandReports.size == 1 && !invEmpty.islandReports.head.satisfiable)

      // #30: encodeSimToFpga returns ok=false when lookaheadInputs is empty and free FFs remain (no synthetic 4 zeros)
      val (_, simOk) = IcapFramePatcher.encodeSimToFpga(ts, ts, rMap, Array(true), Vector.empty)
      assert(!simOk)

      // #30: buildRestoreBundle rejects missing physical FF cells
      val far         = SlrFrameAddr(0, 0x100L)
      val plan        = ZoomiePlan(
        farFrames = Vector(far),
        ffBindings = Vector(ZoomieCellBinding("dut/r_reg", "FDRE", "SLICE_X0Y0", "AFF", 0, 0x100L, 0, false)),
        ramCells = Vector.empty,
        totalFfCells = 1,
        matchedFfCells = 1,
        missingFfCells = Vector.empty
      )
      val ckptMissing = FameCheckpoint(
        topModule = "T",
        targetCycle = 1L,
        deviceIdcode = 0x1L,
        physicalCells = Map.empty,
        memories = Map.empty
      )
      intercept[IllegalStateException]:
        IcapFramePatcher.buildRestoreBundle(
          plan,
          ckptMissing,
          Map(far -> Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(0))
        )

    test("R7. Configurable PCIe Gen3 x1/x2/x4/x8/x16 XDMA transport layer & REG_TRANSPORT_CAPS"):
      val allPresets = Vector(
        (PcieLinkWidth.X1, 1, 64, 125),
        (PcieLinkWidth.X2, 2, 64, 250),
        (PcieLinkWidth.X4, 4, 128, 250),
        (PcieLinkWidth.X8, 8, 256, 250),
        (PcieLinkWidth.X16, 16, 512, 250)
      )
      for (preset, lanes, dmaWidth, clkMhz) <- allPresets do
        assert(preset.lanes == lanes)
        assert(preset.dmaDataWidth == dmaWidth)
        assert(preset.axiClkMhz == clkMhz)
        // Xilinx PG195 Gen3 (8 GT/s per lane) exact line-rate match: lanes * 8000 == dmaDataWidth * axiClkMhz
        assert(lanes * 8000 == dmaWidth * clkMhz)
        assert(PcieLinkWidth.fromLanes(lanes) == preset)
        assert(PcieLinkWidth.parse(s"x$lanes") == preset)
        assert(PcieLinkWidth.parse(s"X$lanes") == preset)
        assert(PcieLinkWidth.parse(lanes.toString) == preset)

        val cfg                       = FamePcieTransportConfig(linkWidth = preset, flitWidth = 64)
        val caps                      = cfg.capsRegValue
        val (decLanes, decDma, decFl) = FamePcieTransportConfig.decodeCapsReg(caps)
        assert(decLanes == lanes)
        assert(decDma == dmaWidth)
        assert(decFl == 64)

        val tcl = cfg.toVivadoTcl
        assert(tcl.contains(s"set pcie_lanes         $lanes"))
        assert(tcl.contains(s"set dma_data_width     $dmaWidth"))
        assert(tcl.contains(s"set xdma_link_width    \"${preset.xdmaWidthStr}\""))
        assert(tcl.contains(s"set xdma_axi_clk_mhz   $clkMhz"))

      intercept[IllegalArgumentException]:
        PcieLinkWidth.fromLanes(3)
      intercept[IllegalArgumentException]:
        PcieLinkWidth.parse("x32")

    test(
      "R8. Round-2 P0/P1 Fixes: StateSnapshot shadow resume/L=2/when-mem, CoerceReset, withMlirPass, disable_layers, FameOm, ProbeWiring, ICAP, RAMB36E2"
    ):
      // 1. P0 #42: StateSnapshotPass shadow-register bit-simulation (AsyncReset init, 2nd freeze without read, readLatency=2)
      def runShadowSim(readLat: Int): Unit =
        withContext:
          val memSrc =
            s"""firrtl.circuit "ShadowLat${readLat}Top" {
               |  firrtl.module @ShadowLat${readLat}Top(
               |    in  %clock: !firrtl.clock,
               |    in  %ren:   !firrtl.uint<1>,
               |    in  %raddr: !firrtl.uint<3>,
               |    in  %wen:   !firrtl.uint<1>,
               |    in  %waddr: !firrtl.uint<3>,
               |    in  %wdata: !firrtl.uint<8>,
               |    out %rdata: !firrtl.uint<8>
               |  ) {
               |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
               |    %mr, %mw = firrtl.mem Undefined {depth = 8 : i64, name = "sram", portNames = ["r", "w"], readLatency = $readLat : i32, writeLatency = 1 : i32} :
               |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<8>>,
               |      !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    %rc = firrtl.subfield %mr[clk]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<8>>
               |    %re = firrtl.subfield %mr[en]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<8>>
               |    %ra = firrtl.subfield %mr[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<8>>
               |    %rd = firrtl.subfield %mr[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data flip: uint<8>>
               |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
               |    firrtl.matchingconnect %re, %ren   : !firrtl.uint<1>
               |    firrtl.matchingconnect %ra, %raddr : !firrtl.uint<3>
               |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<8>
               |    %wc = firrtl.subfield %mw[clk]  : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    %we = firrtl.subfield %mw[en]   : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    %wa = firrtl.subfield %mw[addr] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    %wd = firrtl.subfield %mw[data] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    %wm = firrtl.subfield %mw[mask] : !firrtl.bundle<addr: uint<3>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
               |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
               |    firrtl.matchingconnect %we, %wen   : !firrtl.uint<1>
               |    firrtl.matchingconnect %wa, %waddr : !firrtl.uint<3>
               |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<8>
               |    firrtl.matchingconnect %wm, %c1    : !firrtl.uint<1>
               |  }
               |}
               |""".stripMargin
          val mod    = parseMod(memSrc)
          try
            val res    = GoldenGatePipeline.compileToVerilog(
              mod,
              GoldenGateConfig(
                platform = TargetPlatform.Simulation,
                fame1Transform = false,
                enableStateSnapshot = true,
                enableMemFreezeDrain = true,
                enableIcapBridge = false
              )
            )
            val ts     = res.rtlTs.get
            val sim    = new BitSimEvaluator(ts)
            val inMap  = ts.inputs.zipWithIndex.toMap
            val outMap = ts.outputs.map(_._1).zipWithIndex.toMap
            // Start from adversarial all-1s state to prove `fame_mem_drain_rst` cleanly resets shadow control regs!
            var state  = Array.fill(ts.states.size)(true)

            def mkIn(
              drainRst: Boolean = false,
              drainEn:  Boolean = false,
              dAddr:    Int = 0,
              ren:      Boolean = false,
              raddr:    Int = 0,
              rawData:  Int = 0
            ): Array[Boolean] =
              val v = new Array[Boolean](ts.inputs.size)
              def set1(name: String, bit: Boolean): Unit =
                inMap.get(name).orElse(inMap.get(s"$name[0]")).foreach(i => v(i) = bit)
              set1("fame_mem_drain_rst", drainRst)
              set1("fame_mem_drain_en", drainEn)
              set1("ren", ren)
              for b <- 0 until 3 do
                inMap.get(s"fame_mem_drain_addr[$b]").foreach(i => v(i) = ((dAddr >> b) & 1) != 0)
                inMap.get(s"raddr[$b]").foreach(i => v(i) = ((raddr >> b) & 1) != 0)
              for b <- 0 until 8 do inMap.get(s"bb:sram.R0_data[$b]").foreach(i => v(i) = ((rawData >> b) & 1) != 0)
              v

            def rdOut(out: Array[Boolean]): Int =
              var acc = 0
              for b <- 0 until 8 do if outMap.get(s"rdata[$b]").exists(out(_)) then acc |= (1 << b)
              acc

            // Reset shadow control regs (`restoreVReg=0`, `startedReg=0`, `readPipeRegs=0`) from adversarial all-1s state!
            state = sim.stepSingle(mkIn(drainRst = true, rawData = 0x5a), state)._1
            // Normal mode before freeze: BRAM presents 0x5A, `rdata` passes through 0x5A
            val (sPre, outPre) = sim.stepSingle(mkIn(rawData = 0x5a), state)
            state = sPre
            assert(rdOut(outPre) == 0x5a)

            // Freeze #1 cycle 0: `drainEn=1` captures pre-freeze `rawData=0x5a` into `savedRdata` and sets `restoreVReg=1`
            state = sim.stepSingle(mkIn(drainEn = true, dAddr = 2, rawData = 0x5a), state)._1
            // Freeze #1 cycle 1: BRAM output is now clobbered to drain data 0xA5
            state = sim.stepSingle(mkIn(drainEn = true, dAddr = 2, rawData = 0xa5), state)._1
            // Resume #1 with NO user read (`ren=0`): BRAM still outputs stale drain 0xA5, but `rdata` MUST return saved 0x5A!
            val (sRes1, outRes1) = sim.stepSingle(mkIn(drainEn = false, rawData = 0xa5), state)
            state = sRes1
            assert(rdOut(outRes1) == 0x5a)

            // Freeze #2 immediately (no intervening user read): `capPreFreeze` MUST be gated by `!restoreVReg`
            // so stale `rawData=0xa5` does NOT clobber `savedRdata=0x5a`!
            state = sim.stepSingle(mkIn(drainEn = true, dAddr = 3, rawData = 0xa5), state)._1
            state = sim.stepSingle(mkIn(drainEn = true, dAddr = 3, rawData = 0x3c), state)._1
            // Resume #2 with NO user read: `rdata` MUST STILL be original pre-freeze 0x5A!
            val (sRes2, outRes2) = sim.stepSingle(mkIn(drainEn = false, rawData = 0x3c), state)
            state = sRes2
            assert(rdOut(outRes2) == 0x5a)

            // Now issue a fresh user read (`ren=1`): for all `readLat` pipeline latency cycles while BRAM still
            // holds stale drain `rawData=0x3c`, `rdata` MUST hold 0x5A; once the `readLat`-cycle read completes
            // and BRAM presents fresh `0x7e`, `restoreVReg` clears and `rdata` exposes `0x7e`!
            val (sRd0, outRd0) = sim.stepSingle(mkIn(ren = true, raddr = 3, rawData = 0x3c), state)
            state = sRd0
            assert(rdOut(outRd0) == 0x5a)
            for _ <- 1 until readLat do
              val (sPipe, outPipe) = sim.stepSingle(mkIn(rawData = 0x3c), state)
              state = sPipe
              assert(rdOut(outPipe) == 0x5a)
            val (_, outFinal)  = sim.stepSingle(mkIn(rawData = 0x7e), state)
            assert(rdOut(outFinal) == 0x7e)
          finally mod.destroy()

      runShadowSim(readLat = 1)
      runShadowSim(readLat = 2)

      // 2. P1 #51: single-clock module with gated/derived clock on `firrtl.mem` must be rejected by StateSnapshotPass
      withContext:
        val gatedMemSrc =
          """firrtl.circuit "GatedMemTop" {
            |  firrtl.module @GatedMemTop(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>, in %a: !firrtl.uint<2>, out %y: !firrtl.uint<8>) {
            |    %cU = firrtl.asUInt %clock : (!firrtl.clock) -> !firrtl.uint<1>
            |    %gU = firrtl.and %cU, %en : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |    %gClk = firrtl.asClock %gU : (!firrtl.uint<1>) -> !firrtl.clock
            |    %mr = firrtl.mem Undefined {depth = 4 : i64, name = "m", portNames = ["r"], readLatency = 1 : i32, writeLatency = 1 : i32} :
            |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |    %rc = firrtl.subfield %mr[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |    %re = firrtl.subfield %mr[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |    %ra = firrtl.subfield %mr[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |    %rd = firrtl.subfield %mr[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |    firrtl.matchingconnect %rc, %gClk : !firrtl.clock
            |    firrtl.matchingconnect %re, %en   : !firrtl.uint<1>
            |    firrtl.matchingconnect %ra, %a    : !firrtl.uint<2>
            |    firrtl.matchingconnect %y, %rd    : !firrtl.uint<8>
            |  }
            |}
            |""".stripMargin
        val mod         = parseMod(gatedMemSrc)
        try
          intercept[Exception]:
            StateSnapshotPass().runStandalone(mod.getOperation)
        finally mod.destroy()

      // 3. P1 #53: CoerceAsyncToSyncResetPass: ui1 constant, unused composite output reset rejected, wrapper input read-back bridged
      withContext:
        val coerceWrapSrc =
          """firrtl.circuit "CoerceWrapTop" {
            |  firrtl.module @CoerceDut(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset, out %y: !firrtl.uint<1>) {
            |    %c0 = firrtl.specialconstant 0 : !firrtl.asyncreset
            |    %u0 = firrtl.asUInt %c0 : (!firrtl.asyncreset) -> !firrtl.uint<1>
            |    %r = firrtl.regreset %clock, %rst, %u0 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<1>, !firrtl.uint<1>
            |    firrtl.matchingconnect %r, %u0 : !firrtl.uint<1>
            |    firrtl.matchingconnect %y, %r : !firrtl.uint<1>
            |  }
            |  firrtl.module @CoerceWrapTop(in %clock: !firrtl.clock, in %rst: !firrtl.asyncreset, out %y: !firrtl.uint<1>, out %rstOut: !firrtl.asyncreset) {
            |    %d_clk, %d_rst, %d_y = firrtl.instance dut @CoerceDut(in clock: !firrtl.clock, in rst: !firrtl.asyncreset, out y: !firrtl.uint<1>)
            |    firrtl.matchingconnect %d_clk, %clock : !firrtl.clock
            |    firrtl.matchingconnect %d_rst, %rst : !firrtl.asyncreset
            |    firrtl.matchingconnect %rstOut, %d_rst : !firrtl.asyncreset
            |    firrtl.matchingconnect %y, %d_y : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod           = parseMod(coerceWrapSrc)
        try
          CoerceAsyncToSyncResetPass(dutModuleName = Some("CoerceDut")).runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val sb = new StringBuilder
          mod.getOperation.print(sb ++= _)
          assert(sb.toString().contains("firrtl.constant 0 : !firrtl.uint<1>"))
        finally mod.destroy()

      withContext:
        val unusedCompSrc =
          """firrtl.circuit "UnusedCompWrap" {
            |  firrtl.module @CompDut(in %clock: !firrtl.clock, out %rOut: !firrtl.bundle<r: asyncreset>) {
            |    %c0 = firrtl.specialconstant 0 : !firrtl.asyncreset
            |    %sf = firrtl.subfield %rOut[r] : !firrtl.bundle<r: asyncreset>
            |    firrtl.matchingconnect %sf, %c0 : !firrtl.asyncreset
            |  }
            |  firrtl.module @UnusedCompWrap(in %clock: !firrtl.clock) {
            |    %d_clk, %d_rOut = firrtl.instance dut @CompDut(in clock: !firrtl.clock, out rOut: !firrtl.bundle<r: asyncreset>)
            |    firrtl.matchingconnect %d_clk, %clock : !firrtl.clock
            |  }
            |}
            |""".stripMargin
        val mod           = parseMod(unusedCompSrc)
        try
          intercept[Exception]:
            CoerceAsyncToSyncResetPass(dutModuleName = Some("CompDut")).runStandalone(mod.getOperation)
        finally mod.destroy()

      // 4. P0 #48: ExternalPassBase.withMlirPass transfers ownership safely without premature destroy (no UAF)
      withContext:
        val tinyMod =
          parseMod("""firrtl.circuit "PassOwnTop" { firrtl.module @PassOwnTop(in %clock: !firrtl.clock) {} }""")
        val pm      = summon[PassManagerApi].passManagerCreateOnOperation("builtin.module")
        try
          CoerceAsyncToSyncResetPass().withMlirPass(_.addTo(pm, "builtin.module"))
          assert(pm.runOnOp(tinyMod.getOperation).succeeded)
        finally
          pm.destroy()
          tinyMod.destroy()

      // 5. P0 #43: SignalExtractPass does not crash when Top contains a `firrtl.instance_choice`
      withContext:
        val icTopSrc =
          """firrtl.circuit "IcSigTop" {
            |  firrtl.option @Opt { firrtl.option_case @A }
            |  firrtl.module @AltA(in %clock: !firrtl.clock) {}
            |  firrtl.module @IcSigTop(in %clock: !firrtl.clock, in %en: !firrtl.uint<1>) {
            |    %ic_clk = firrtl.instance_choice u @AltA alternatives @Opt { @A -> @AltA } (in clock: !firrtl.clock)
            |    firrtl.matchingconnect %ic_clk, %clock : !firrtl.clock
            |    "firrtl.printf"(%clock, %en) {formatString = "hi\n", name = "p0"} : (!firrtl.clock, !firrtl.uint<1>) -> ()
            |  }
            |}
            |""".stripMargin
        val mod      = parseMod(icTopSrc)
        try
          SignalExtractPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
        finally mod.destroy()

      // 6. P1 #49: GoldenGatePipeline.lowerProbesForFpga erases `disable_layers` blocks instead of inlining them
      withContext:
        val disLayerSrc =
          """firrtl.circuit "DisLayerTop" attributes {disable_layers = [@Off]} {
            |  firrtl.layer @Off bind {}
            |  firrtl.module @DisLayerTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>) {
            |    firrtl.layerblock @Off {
            |      %deadNode = firrtl.node %a {name = "should_be_erased"} : !firrtl.uint<1>
            |    }
            |  }
            |}
            |""".stripMargin
        val mod         = parseMod(disLayerSrc)
        try
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          GoldenGatePipeline.lowerProbesForFpga(circuit)
          assert(mod.getOperation.verify)
          val sb      = new StringBuilder
          mod.getOperation.print(sb ++= _)
          assert(!sb.toString().contains("should_be_erased"))
        finally mod.destroy()

      // 7. P1 #54: FameOm atomic NUL validation in nested record fields & readFromCircuit prefers native @FameMetadata
      withContext:
        val omMod = parseMod("""firrtl.circuit "OmAtomTop" { firrtl.module @OmAtomTop(in %clock: !firrtl.clock) {} }""")
        try
          val circuit   = FirrtlIrUtils.findCircuit(omMod.getOperation)
          val good      = FameOmSnapshot(
            topName = "OmAtomTop",
            dutName = "GoodDut",
            clockDomains = Vector(FameClockDomainRecord("clock", 1, 1, 1))
          )
          FameOm.writeToCircuit(circuit, good)
          // Inject stale JSON attribute and verify readFromCircuit prefers native firrtl.class @FameMetadata
          circuit.setDiscardableAttributeByName(
            FameOm.AttrOmJson,
            """{"topName":"Stale","dutName":"Stale"}""".stringAttrGet
          )
          assert(FameOm.readFromCircuit(circuit).dutName == "GoodDut")
          // Nested NUL byte must throw BEFORE mutating or deleting existing classes
          val badNested =
            good.copy(events = Vector(FameEventRecord(0, "Assert", "M", "p", "bad\u0000lbl", "", "clock")))
          intercept[IllegalArgumentException]:
            FameOm.writeToCircuit(circuit, badNested)
          assert(FameOm.readFromCircuit(circuit).dutName == "GoodDut")
        finally omMod.destroy()

      // 8. P1 #55: ProbeWiringHelper rejects mismatched localClockPort across instance_choice before mutating IR
      withContext:
        val icClkSrc =
          """firrtl.circuit "IcProbeClkTop" {
            |  firrtl.option @Choice { firrtl.option_case @B }
            |  firrtl.module @ModA(in %clk0: !firrtl.clock, in %clk1: !firrtl.clock, in %x: !firrtl.uint<1>) {
            |    %nA = firrtl.node %x : !firrtl.uint<1>
            |  }
            |  firrtl.module @ModB(in %clk0: !firrtl.clock, in %clk1: !firrtl.clock, in %x: !firrtl.uint<1>) {
            |    %nB = firrtl.node %x : !firrtl.uint<1>
            |  }
            |  firrtl.module @IcProbeClkTop(in %clk0: !firrtl.clock, in %clk1: !firrtl.clock, in %x: !firrtl.uint<1>) {
            |    %u_c0, %u_c1, %u_x = firrtl.instance_choice u @ModA alternatives @Choice { @B -> @ModB } (in clk0: !firrtl.clock, in clk1: !firrtl.clock, in x: !firrtl.uint<1>)
            |    firrtl.matchingconnect %u_c0, %clk0 : !firrtl.clock
            |    firrtl.matchingconnect %u_c1, %clk1 : !firrtl.clock
            |    firrtl.matchingconnect %u_x, %x : !firrtl.uint<1>
            |  }
            |}
            |""".stripMargin
        val mod      = parseMod(icClkSrc)
        try
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val modA    = findMod(circuit, "ModA")
          val modB    = findMod(circuit, "ModB")
          val nA      = FirrtlIrUtils.walkPreOrder(modA).find(_.getName.str == "firrtl.node").get
          val nB      = FirrtlIrUtils.walkPreOrder(modB).find(_.getName.str == "firrtl.node").get
          intercept[IllegalStateException]:
            ProbeWiringHelper.exposeAndResolveInTop(
              circuit,
              Vector(
                ProbeSource("ModA", nA.getResult(0), nA.getBlock, Vector.empty, "clk0", "sig", "A"),
                ProbeSource("ModB", nB.getResult(0), nB.getBlock, Vector.empty, "clk1", "sig", "B")
              ),
              "fame_p_"
            )
          // Verify zero mutation occurred on ModA / ModB when preflight rejected
          assert(FirrtlIrUtils.readPorts(modA).size == 3)
          assert(FirrtlIrUtils.readPorts(modB).size == 3)
        finally mod.destroy()

      // 9. P0 #45 + P1 #57: IcapFrameDecoder separated (writeCmdWords, desyncWords), RAMB36E2 INIT_*/DINBDIN, ReplayBundleEmitter
      val singlePlan           = SnapshotPlan(
        farFrames = Vector(SlrFrameAddr(0, 0x100L)),
        bitBindings = Vector.empty,
        coverage = CoverageReport(0, 0, Vector.empty)
      )
      val (wrCmds, desyncCmds) = IcapFrameDecoder.buildCaptureCommandWords(singlePlan)
      assert(!wrCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdDesync)))
      assert(desyncCmds.contains(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.CmdDesync)))

      assert(ZoomieXilinxPrims.verilog.contains("parameter [255:0] INIT_00"))
      assert(ZoomieXilinxPrims.verilog.contains("parameter [255:0] INIT_7F"))
      assert(ZoomieXilinxPrims.verilog.contains("parameter [255:0] INITP_0F"))
      assert(ZoomieXilinxPrims.verilog.contains("DINBDIN[7:0]"))
      assert(ZoomieXilinxPrims.verilog.contains("WEBWE[7]"))

      val tmpDir = os.temp.dir()
      try
        val omSnap = FameOmSnapshot(topName = "RepTop", dutName = "RepDut")
        ReplayBundleEmitter.emit(
          outputDir = tmpDir,
          om = omSnap,
          plan = singlePlan,
          snapshot = DecodedSnapshot(10L, Vector.empty, Vector.empty),
          stimulus = Vector(BoundaryStimulusRecord(12L, "in", "din", 8, "ab")),
          windowCycles = 8L
        )
        val tbTxt  = os.read(tmpDir / "replay_tb.sv")
        assert(tbTxt.contains(".clock(clock)"))
        assert(tbTxt.contains(".reset(reset)"))
        assert(tbTxt.contains("stim_din = 8'hab;"))
      finally os.remove.all(tmpDir)

      // 10. P1 #52: TelemetryEncoderPass preflight rejects SparseChunkCodec when combined Assert+Cover > 2048 BEFORE IR mutation
      withContext:
        val sbEvents = new StringBuilder
        sbEvents ++= """firrtl.circuit "TooManySparseTop" {
                       |  firrtl.module @TooManySparseTop(in %clock: !firrtl.clock, in %reset: !firrtl.uint<1>, in %a: !firrtl.uint<1>) {
                       |""".stripMargin
        for i <- 0 until 1025 do
          sbEvents ++= s"""    firrtl.assert %clock, %a, %a, "a$i" : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>
                          |    firrtl.cover %clock, %a, %a, "c$i" : !firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>
                          |""".stripMargin
        sbEvents ++= "  }\n}\n"
        val mod      = parseMod(sbEvents.toString())
        try
          SignalExtractPass().runStandalone(mod.getOperation)
          val circuit     = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topMod      = findMod(circuit, "TooManySparseTop")
          val portsBefore = FirrtlIrUtils.readPorts(topMod).size
          val sparseErr   = intercept[Exception]:
            TelemetryEncoderPass(defaultCodec = Some(SparseChunkCodec)).runStandalone(mod.getOperation)
          assert(sparseErr.getMessage.contains("2048") || sparseErr.getMessage.contains("SparseChunk"))
          assert(FirrtlIrUtils.readPorts(topMod).size == portsBefore)
        finally mod.destroy()

      // 11. P0 #42 + P1 #51: StateSnapshotPass hoists `when`-nested `firrtl.mem` & rejects `layerblock`-nested `firrtl.mem`
      withContext:
        val whenMemSrc =
          """firrtl.circuit "WhenMemTop" {
            |  firrtl.module @WhenMemTop(in %clock: !firrtl.clock, in %cond: !firrtl.uint<1>, in %addr: !firrtl.uint<2>, in %wdata: !firrtl.uint<8>, out %rdata: !firrtl.uint<8>) {
            |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
            |    firrtl.matchingconnect %rdata, %z8 : !firrtl.uint<8>
            |    firrtl.when %cond : !firrtl.uint<1> {
            |      %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "m", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>, !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      %r_clk = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_en = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_addr = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_data = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      firrtl.matchingconnect %r_clk, %clock : !firrtl.clock
            |      firrtl.matchingconnect %r_en, %cond : !firrtl.uint<1>
            |      firrtl.matchingconnect %r_addr, %addr : !firrtl.uint<2>
            |      firrtl.matchingconnect %rdata, %r_data : !firrtl.uint<8>
            |      %w_clk = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      %w_en = firrtl.subfield %w[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      %w_addr = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      %w_data = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      %w_mask = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
            |      firrtl.matchingconnect %w_clk, %clock : !firrtl.clock
            |      firrtl.matchingconnect %w_en, %cond : !firrtl.uint<1>
            |      firrtl.matchingconnect %w_addr, %addr : !firrtl.uint<2>
            |      firrtl.matchingconnect %w_data, %wdata : !firrtl.uint<8>
            |      firrtl.matchingconnect %w_mask, %cond : !firrtl.uint<1>
            |    }
            |  }
            |}
            |""".stripMargin
        val mod        = parseMod(whenMemSrc)
        try
          StateSnapshotPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val topMod  = findMod(circuit, "WhenMemTop")
          val body    = topMod.getRegion(0).getFirstBlock
          // Verify `firrtl.mem` was hoisted to module body (unconditional drain/write protection)
          assert(FirrtlIrUtils.opsIn(body).exists(_.getName.str == "firrtl.mem"))
          assert(FirrtlIrUtils.readPorts(topMod).exists(_.name == StateSnapshotPass.PortMemDrainRst))
        finally mod.destroy()

      withContext:
        val layerMemSrc =
          """firrtl.circuit "LayerMemTop" {
            |  firrtl.layer @Dbg bind {}
            |  firrtl.module @LayerMemTop(in %clock: !firrtl.clock, in %addr: !firrtl.uint<2>) {
            |    firrtl.layerblock @Dbg {
            |      %r = firrtl.mem Undefined {depth = 4 : i64, name = "m", portNames = ["r"], readLatency = 1 : i32, writeLatency = 1 : i32} : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_clk = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_en = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %r_addr = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
            |      %one = firrtl.constant 1 : !firrtl.uint<1>
            |      firrtl.matchingconnect %r_clk, %clock : !firrtl.clock
            |      firrtl.matchingconnect %r_en, %one : !firrtl.uint<1>
            |      firrtl.matchingconnect %r_addr, %addr : !firrtl.uint<2>
            |    }
            |  }
            |}
            |""".stripMargin
        val mod         = parseMod(layerMemSrc)
        try
          val layerErr = intercept[Exception]:
            StateSnapshotPass().runStandalone(mod.getOperation)
          assert(layerErr.getMessage.contains("layerblock"))
        finally mod.destroy()
end FameReviewFixesSpec
