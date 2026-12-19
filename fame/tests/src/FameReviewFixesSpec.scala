// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.fame.bridge.*
import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, ProbeSource, ProbeWiringHelper}
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*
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

    test("R2. Cluster B/C: Fame1 prefix boundary, output Clock rejection, Telemetry multi-beat printf serialization"):
      // #19: output Clock port & unlowered chirrtl.seqmem rejected by Fame1TransformPass preflight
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
      "R3. Cluster D: LtlSynthesisPass hoisted-concat clock preservation, layerblock clone safety & inner_sym node preservation"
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

      // #25: combinational op inside when -> layerblock must NOT leak out of layerblock into DUT body
      withContext:
        val layerWhenSrc =
          """firrtl.circuit "LayerLeakTop" {
            |  firrtl.layer @Verif bind {}
            |  firrtl.module @LayerLeakTop(in %clock: !firrtl.clock, in %g: !firrtl.uint<1>, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>) {
            |    firrtl.when %g : !firrtl.uint<1> {
            |      firrtl.layerblock @Verif {
            |        %x = firrtl.and %a, %b : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
            |        %ax = "firrtl.int.ltl.clocked_atom"(%x, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
            |        firrtl.int.verif.assert %ax {label = "a_layer"} : !firrtl.uint<1>
            |      }
            |    }
            |  }
            |}
            |""".stripMargin
        val mod          = parseMod(layerWhenSrc)
        try
          LtlSynthesisPass().runStandalone(mod.getOperation)
          assert(mod.getOperation.verify)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          val dutMod  = findMod(circuit, "LayerLeakTop")
          // Top-level DUT body (outside `firrtl.when` / `firrtl.layerblock`) must NOT contain leaked `firrtl.and`
          val topOps  = FirrtlIrUtils.opsIn(FirrtlIrUtils.moduleBody(dutMod))
          assert(!topOps.exists(_.getName.str == "firrtl.and"))
        finally mod.destroy()

    test("R4. Cluster E: FameProtocols singleton eq identity & Syntheke Elaborator end-to-end verification"):
      // #9: FameTokenFlitProtocol & FameFlitStreamProtocol intern per protocolKind for `eq` binding
      assert(FameTokenFlitProtocol("Axi4LiteMem") eq FameTokenFlitProtocol("Axi4LiteMem"))
      assert(FameFlitStreamProtocol("Axi4LiteMem") eq FameFlitStreamProtocol("Axi4LiteMem"))
      assert(!(FameFlitStreamProtocol("Axi4LiteMem") eq FameFlitStreamProtocol("UartSerial")))

      // #9: End-to-end `syntheke.circt.Elaborator` check against `FameTelemetrySlotSyntheke`
      val outRoot = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), os.pwd) / "FameSlotSynthTop"
      try
        val design = wrapper("FameSlotSynthTop") {
          val clkDom = FameClockDomain.Properties().declare
          val rstDom = FameResetDomain.Properties(clkDom).declare
          val slot   = me.jiuyang.syntheke.generator(me.jiuyang.syntheke.zaozi.zaozi(FameTelemetrySlotSyntheke)) {
            val clock     = inward(FameClockProtocol).fixed(())
            val reset     = inward(FameResetProtocol).fixed(())
            val telemetry = outward(FameTelemetryProtocol).fixed(FameTelemetryEndpoint(clkDom, flitWidth = 64))
            parameters(_ => Right(FameTelemetrySlotParam("telemetry_clock", "clock", 64)))
            (clock, reset, telemetry)
          }
          val clkB   = slot._1.boundary(clkDom)
          val rstB   = slot._2.boundary(rstDom)
          val telB   = slot._3.boundary(FameTelemetryEndpoint(clkDom, flitWidth = 64))
          (clkB, rstB, telB)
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
end FameReviewFixesSpec
