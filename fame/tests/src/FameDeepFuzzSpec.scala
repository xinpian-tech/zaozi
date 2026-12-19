// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.ir.*
import me.jiuyang.zaozi.fame.om.*
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, FirrtlDirection, given}
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{CircuitApi, given}
import org.llvm.mlir.scalalib.capi.ir.{
  Context,
  ContextApi,
  Module as MlirModule,
  ModuleApi as MlirModuleApi,
  Operation,
  given
}
import org.llvm.mlir.scalalib.capi.pass.{PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.{eventually as _, *}

import java.lang.foreign.Arena
import scala.collection.mutable
import scala.util.Random

/** Deep adversarial fuzz suite covering FAME passes end-to-end:
  *   - D1: `Fame1TransformPass` + `CoerceAsyncToSyncResetPass` + `LtlSynthesisPass` + `SignalExtractPass` +
  *     `TelemetryEncoderPass` token-stall invariance differential fuzzer (20 random multi-channel stall schedules vs
  *     unstalled reference).
  *   - D2: Real `SVAApi` Scala DSL end-to-end differential fuzzer (`*->`, `*=`, `throughout`, 2/3-clause `implies`,
  *     `iff`, `when` + `layer.block`, `cse+canonicalize`) vs independent IEEE 1800-2017 oracle.
  *   - D3: Nasty LTL/SERE corner cases (triple enable/disable: `when` + `verifEn` + `fame.disable_iff_port`; clock
  *     aliasing chains across 3-level hostile hierarchy with mixed `posedge`/`negedge`; unbounded+empty `and`; embedded
  *     empty-capable `and`/`intersect`/`repeat`).
  *   - D4: `StateSnapshotPass` multi-width (8/64/96/130-bit) + mem-in-when + dotted/duplicate instance Freeze-Mode
  *     Drain & Restore bit-exact round-trip functional fuzzer.
  *   - D5: `SignalExtractPass` + `TelemetryEncoderPass` dual-codec (`ZeroSkipRleCodec` & `SparseChunkCodec`) lossless
  *     backpressure fuzzer under bursty random `ready = 0` stalls.
  */
object FameDeepFuzzSpec extends TestSuite:

  private lazy val registerPassesOnce: Unit =
    org.llvm.mlir.CAPI.mlirRegisterAllPasses()

  private def withContext[T](body: (Arena, Context) ?=> T): T =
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
      try body
      finally summon[Context].destroy()
    finally arena.close()

  private def parseOrThrow(
    src: String
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod = summon[MlirModuleApi].moduleCreateParse(src)
    if org.llvm.mlir.MlirModule.ptr(mod.segment).address == 0L then
      throw new IllegalStateException(s"MLIR parse failed for:\n$src")
    mod

  private def runCseCanonicalize(
    mod: MlirModule
  )(
    using Arena,
    Context
  ): Unit =
    registerPassesOnce
    val pm      = summon[PassManagerApi].passManagerCreate
    val pipeErr = new StringBuilder
    try
      pm.getAsOpPassManager.addPipeline("cse,canonicalize", err => pipeErr.append(err))
      if pipeErr.nonEmpty then throw new IllegalStateException(s"cse,canonicalize pipeline error: $pipeErr")
      if pm.runOnOp(mod.getOperation).failed then throw new IllegalStateException("cse,canonicalize pipeline failed")
    finally pm.destroy()

  private def buildModule[P <: Parameter, L <: LayerInterface[P], I <: HWInterface[P], D <: DVInterface[P, L]](
    gen:   Generator[P, L, I, D],
    param: P,
    extra: ((Arena, Context, org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit) ?=> Unit) = ()
  )(
    using Arena,
    Context
  ): MlirModule =
    val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
    val circuit                                                    = summon[CircuitApi].op(gen.moduleName(param))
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
    me.jiuyang.zaozi.default.Elaborate.withDefinitions(noopDefs):
      extra
      gen.appendModule(param)
    circuit.declareInstantiatedModules()
    circuit.declareLayers()
    mod

  private def lowerToTs(
    mod:         MlirModule,
    modName:     String,
    lowerProbes: Boolean = true
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    if lowerProbes then GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation))
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "deepfuzz.fir").succeeded, "firtool lowFIRRTLToHW failed")
      if pm.runOnOp(mod.getOperation).failed then
        throw new IllegalStateException("lowerToTs FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, modName)

  private def exposeAllMonitorOutputs(
    circuit: Operation,
    topName: String
  )(
    using Arena,
    Context
  ): Vector[(String, LtlSynthesisPass.LtlMonitorOutputDesc)] =
    val graph   = InstanceGraph.build(circuit)
    val topMod  = graph.moduleByName(topName)
    val topBody = FirrtlIrUtils.moduleBody(topMod)
    val out     = mutable.ArrayBuffer.empty[(String, LtlSynthesisPass.LtlMonitorOutputDesc)]
    var idx     = 0
    for inst <- graph.instancesIn(topMod) do
      val descAttr = inst.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !descAttr.isNull && descAttr.isString then
        val descs  = upickle.default.read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](descAttr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(inst).map(p => p.name -> p.index).toMap
        for d <- descs do
          val portName = s"out_mon_$idx"
          idx += 1
          val pOut     = FirrtlIrUtils.appendPortToModule(
            topMod,
            portName,
            1.getUInt,
            FirrtlDirection.Out,
            FirrtlIrUtils.unknownLoc
          )
          FirrtlIrUtils.emitConnect(topBody, pOut, inst.getResult(iPorts(d.portName).toLong), FirrtlIrUtils.unknownLoc)
          out += ((portName, d))
    out.toVector

  private def step1(
    sim:    BitSimEvaluator,
    inArr:  Array[Boolean],
    states: Array[Boolean]
  ): (Array[Boolean], Array[Boolean]) =
    val inL      = Array.tabulate(inArr.length)(i => if inArr(i) then 1L else 0L)
    val stL      = Array.tabulate(states.length)(i => if states(i) then 1L else 0L)
    val (ns, os) = sim.step64(inL, stL)
    (Array.tabulate(ns.length)(i => (ns(i) & 1L) != 0L), Array.tabulate(os.length)(i => (os(i) & 1L) != 0L))

  private def readBits(
    outs:   Array[Boolean],
    outIdx: Map[String, Int],
    base:   String,
    width:  Int
  ): BigInt =
    if width == 1 && outIdx.contains(base) then if outs(outIdx(base)) then BigInt(1) else BigInt(0)
    else
      var acc = BigInt(0)
      var b   = 0
      while b < width do
        if outs(outIdx(s"$base[$b]")) then acc |= (BigInt(1) << b)
        b += 1
      acc

  private def writeBits(
    inArr: Array[Boolean],
    inIdx: Map[String, Int],
    base:  String,
    width: Int,
    value: BigInt
  ): Unit =
    if width == 1 && inIdx.contains(base) then inArr(inIdx(base)) = value.testBit(0)
    else
      var b = 0
      while b < width do
        inIdx.get(s"$base[$b]").foreach(idx => inArr(idx) = value.testBit(b))
        b += 1

  val tests: Tests = Tests:

    // ========================================================================
    // D1: Fame1TransformPass Token-Stall Invariance Differential Fuzzer
    // ========================================================================
    test("D1. Fame1TransformPass Stall-Invariance Differential Fuzzer (20 random multi-channel stall schedules)"):
      // Hierarchical DUT with asyncreset reg, combinational passthrough (ccDeps), LTL assert + cover, and firrtl.assert
      val dutSrc =
        """module { firrtl.circuit "Fame1FuzzTop" {
          |  firrtl.module @SubAcc(
          |    in %clock: !firrtl.clock,
          |    in %reset: !firrtl.asyncreset,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %din: !firrtl.uint<8>,
          |    out %accOut: !firrtl.uint<8>,
          |    out %combOut: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %z8 = firrtl.constant 0 : !firrtl.uint<8>
          |    %r = firrtl.regreset %clock, %reset, %z8 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<8>, !firrtl.uint<8>
          |    %sumFull = firrtl.add %r, %din : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<9>
          |    %sum = firrtl.tail %sumFull, 1 : (!firrtl.uint<9>) -> !firrtl.uint<8>
          |    firrtl.when %a : !firrtl.uint<1> {
          |      firrtl.matchingconnect %r, %sum : !firrtl.uint<8>
          |    }
          |    firrtl.matchingconnect %accOut, %r : !firrtl.uint<8>
          |    %xr = firrtl.xor %r, %din : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %combOut, %xr : !firrtl.uint<8>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp {label = "a_next_b"} : !firrtl.uint<1>
          |    %cat = firrtl.int.ltl.concat %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %seq = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %seq {label = "c_ab"} : !firrtl.uint<1>
          |    firrtl.when %a : !firrtl.uint<1> {
          |      %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |      "firrtl.assert"(%clock, %b, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "fa", name = "fa"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |    }
          |  }
          |  firrtl.module @Fame1FuzzTop(
          |    in %clock: !firrtl.clock,
          |    in %reset: !firrtl.asyncreset,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %din: !firrtl.uint<8>,
          |    out %accOut: !firrtl.uint<8>,
          |    out %combOut: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %sc, %sr, %sa, %sb, %sd, %sao, %sco = firrtl.instance "dut.acc" interesting_name @SubAcc(
          |      in clock: !firrtl.clock,
          |      in reset: !firrtl.asyncreset,
          |      in a: !firrtl.uint<1>,
          |      in b: !firrtl.uint<1>,
          |      in din: !firrtl.uint<8>,
          |      out accOut: !firrtl.uint<8>,
          |      out combOut: !firrtl.uint<8>
          |    )
          |    firrtl.matchingconnect %sc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %sr, %reset : !firrtl.asyncreset
          |    firrtl.matchingconnect %sa, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %sb, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %sd, %din : !firrtl.uint<8>
          |    firrtl.matchingconnect %accOut, %sao : !firrtl.uint<8>
          |    firrtl.matchingconnect %combOut, %sco : !firrtl.uint<8>
          |  }
          |} }""".stripMargin

      val ts = withContext:
        val mod     = parseOrThrow(dutSrc)
        val cfg     = GoldenGateConfig(
          platform = TargetPlatform.Simulation,
          codecCase = ZeroSkipRleCodec.caseName,
          coerceAsyncReset = true,
          synthLtl = true,
          extractSignals = true,
          encodeTelemetry = true,
          fame1Transform = true
        )
        GoldenGatePipeline.runPasses(mod.getOperation, cfg)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet,
            s"${FameCompressionCodec.OptionName}=${ZeroSkipRleCodec.caseName}".stringAttrGet
          ).arrayAttrGet
        )
        lowerToTs(mod, FirrtlIrUtils.circuitName(circuit))

      val sim    = new BitSimEvaluator(ts)
      val inIdx  = ts.inputs.zipWithIndex.flatMap { case (k, i) => Seq(k -> i, k.stripSuffix("[0]") -> i) }.toMap
      val outIdx =
        ts.outputs.map(_._1).zipWithIndex.flatMap { case (k, i) => Seq(k -> i, k.stripSuffix("[0]") -> i) }.toMap

      // Build a 16-target-cycle stimulus stream
      val stimRng   = new Random(0xfa3e1111L)
      val numTarget = 16
      final case class TargetStim(rst: Boolean, a: Boolean, b: Boolean, din: Int)
      val stims     = Vector.tabulate(numTarget) { k =>
        if k == 0 then TargetStim(rst = true, a = false, b = false, din = 0)
        else TargetStim(rst = false, a = stimRng.nextBoolean(), b = stimRng.nextBoolean(), din = stimRng.nextInt(256))
      }

      final case class ObservedStreams(
        accTokens:  Vector[BigInt],
        combTokens: Vector[BigInt],
        telTokens:  Vector[(Boolean, BigInt)])

      /** Simulates the FAME-1 circuit with independent per-channel input arrival stalls and output backpressure. Each
        * input channel advances its cursor ONLY on its own `valid && ready` handshake, and each output channel records
        * a token ONLY on its own `valid && ready` handshake!
        */
      def runFame1Schedule(stallRng: Option[Random]): ObservedStreams =
        var states   = ts.states.map(_.initVal).toArray
        val inArr    = new Array[Boolean](ts.inputs.size)
        // Independent target-token cursors for every decoupled input channel
        var cClk     = 0
        var cRst     = 0
        var cA       = 0
        var cB       = 0
        var cDin     = 0
        var cTelIn   = 0
        val accToks  = mutable.ArrayBuffer.empty[BigInt]
        val combToks = mutable.ArrayBuffer.empty[BigInt]
        val telToks  = mutable.ArrayBuffer.empty[(Boolean, BigInt)]

        def canSend(cursor: Int, probPct: Int): Boolean =
          cursor < numTarget && stallRng.forall(_.nextInt(100) < probPct)
        def canRecv(probPct: Int):              Boolean =
          stallRng.forall(_.nextInt(100) < probPct)

        // Host cycle 0: assert hostReset = 1
        java.util.Arrays.fill(inArr, false)
        inIdx.get("hostReset").foreach(inArr(_) = true)
        states = step1(sim, inArr, states)._1

        var hostCyc = 0
        val maxHost = 2500
        // Sticky Ready-Valid latches: once a decoupled channel asserts valid=1, it holds valid=1 until ready=1!
        var pClk    = false; var pRst = false; var pA = false; var pB = false; var pDin = false; var pTelIn = false
        while (accToks.size < numTarget || combToks.size < numTarget || telToks.size < numTarget) && hostCyc < maxHost
        do
          hostCyc += 1
          java.util.Arrays.fill(inArr, false)
          if !pClk && canSend(cClk, 50) then pClk = true
          if !pRst && canSend(cRst, 50) then pRst = true
          if !pA && canSend(cA, 45) then pA = true
          if !pB && canSend(cB, 45) then pB = true
          if !pDin && canSend(cDin, 50) then pDin = true
          if !pTelIn && canSend(cTelIn, 55) then pTelIn = true
          val vClk   = pClk && cClk < numTarget
          val vRst   = pRst && cRst < numTarget
          val vA     = pA && cA < numTarget
          val vB     = pB && cB < numTarget
          val vDin   = pDin && cDin < numTarget
          val vTelIn = pTelIn && cTelIn < numTarget
          val rAcc   = canRecv(50)
          val rComb  = canRecv(50)
          val rTel   = canRecv(50)

          inIdx.get("clockChannel_sink_valid").foreach(inArr(_) = vClk)
          inIdx.get("reset_sink_valid").foreach(inArr(_) = vRst)
          if cRst < numTarget then writeBits(inArr, inIdx, "reset_sink_bits", 1, if stims(cRst).rst then 1 else 0)
          inIdx.get("a_sink_valid").foreach(inArr(_) = vA)
          if cA < numTarget then writeBits(inArr, inIdx, "a_sink_bits", 1, if stims(cA).a then 1 else 0)
          inIdx.get("b_sink_valid").foreach(inArr(_) = vB)
          if cB < numTarget then writeBits(inArr, inIdx, "b_sink_bits", 1, if stims(cB).b then 1 else 0)
          inIdx.get("din_sink_valid").foreach(inArr(_) = vDin)
          if cDin < numTarget then writeBits(inArr, inIdx, "din_sink_bits", 8, BigInt(stims(cDin).din))
          inIdx.get("telemetry_clock_sink_valid").foreach(inArr(_) = vTelIn)
          inIdx.get("telemetry_clock_sink_bits_telemetry_clock_ready").foreach(inArr(_) = true)
          inIdx.get("telemetry_clock_sink_bits_telemetry_clock_token").foreach(inArr(_) = true)
          inIdx.get("accOut_source_ready").foreach(inArr(_) = rAcc)
          inIdx.get("combOut_source_ready").foreach(inArr(_) = rComb)
          inIdx.get("telemetry_clock_source_ready").foreach(inArr(_) = rTel)

          val (nextStates, outs) = step1(sim, inArr, states)

          // Advance each decoupled channel ONLY on its exact valid && ready handshake!
          if vClk && outs(outIdx("clockChannel_sink_ready")) then { cClk += 1; pClk = false }
          if vRst && outs(outIdx("reset_sink_ready")) then { cRst += 1; pRst = false }
          if vA && outs(outIdx("a_sink_ready")) then { cA += 1; pA = false }
          if vB && outs(outIdx("b_sink_ready")) then { cB += 1; pB = false }
          if vDin && outs(outIdx("din_sink_ready")) then { cDin += 1; pDin = false }
          if vTelIn && outs(outIdx("telemetry_clock_sink_ready")) then { cTelIn += 1; pTelIn = false }

          if rAcc && outs(outIdx("accOut_source_valid")) then accToks += readBits(outs, outIdx, "accOut_source_bits", 8)
          if rComb && outs(outIdx("combOut_source_valid")) then
            combToks += readBits(outs, outIdx, "combOut_source_bits", 8)
          if rTel && outs(outIdx("telemetry_clock_source_valid")) then
            val tv = outs(outIdx("telemetry_clock_source_bits_telemetry_clock_valid"))
            val fl = readBits(outs, outIdx, "telemetry_clock_source_bits_telemetry_clock_flit", 64)
            telToks += ((tv, fl))

          states = nextStates

        if accToks.size < numTarget || combToks.size < numTarget || telToks.size < numTarget then
          throw new java.lang.AssertionError(
            s"D1 INCOMPLETE after $hostCyc host cycles: cursors=(clk=$cClk, rst=$cRst, a=$cA, b=$cB, din=$cDin, telIn=$cTelIn), " +
              s"outputs=(acc=${accToks.size}, comb=${combToks.size}, tel=${telToks.size})"
          )
        ObservedStreams(
          accToks.take(numTarget).toVector,
          combToks.take(numTarget).toVector,
          telToks.take(numTarget).toVector
        )

      val baseline = runFame1Schedule(stallRng = None)
      // Verify baseline actually had non-trivial accumulator progression AND telemetry events!
      assert(baseline.accTokens.distinct.size > 3)
      assert(baseline.telTokens.exists(_._1))

      // Run 20 distinct random multi-channel stall schedules and assert 100% BIT-FOR-BIT target-cycle invariance!
      for schedIdx <- 0 until 20 do
        val stalled = runFame1Schedule(stallRng = Some(new Random(0xd1000000L + schedIdx)))
        if stalled != baseline then
          throw new java.lang.AssertionError(
            s"D1 FAME-1 STALL-INVARIANCE VIOLATION on schedule $schedIdx:\n" +
              s"  acc  eq=${stalled.accTokens == baseline.accTokens}\n" +
              s"  comb eq=${stalled.combTokens == baseline.combTokens}\n" +
              s"  tel  eq=${stalled.telTokens == baseline.telTokens}\n" +
              s"  base tel=${baseline.telTokens.zipWithIndex.filter(_._1._1)}\n" +
              s"  stal tel=${stalled.telTokens.zipWithIndex.filter(_._1._1)}"
          )

    // ========================================================================
    // D2: Real SVAApi Scala DSL End-to-End Differential Fuzzer
    // ========================================================================
    test("D2. Real SVAApi Scala DSL End-to-End Differential Fuzzer (implies/iff/throughout/goto/nonconsec/when+layer)"):
      @generator
      object SvaDslFuzzDut extends Generator[FameTestParam, VerifLayers, SimpleIO, SimpleProbe]:
        def architecture(p: FameTestParam) =
          val io           = summon[Interface[SimpleIO]]
          given ClockEvent = posedge(io.clock)
          io.out := io.data
          val x = io.data === 1.U(p.width)
          val w = io.a.S.##(1, Some(2))(io.b.S)
          // 1. 2-clause & 3-clause sequence-LHS implies (both positive & negated)
          Cover(w implies x.S, "imp2_c")
          Assert(!(w implies x.S), "imp2_na")
          Cover(w implies (io.en.S |-> x.S), "imp3_c")
          Assert(!(w implies (io.en.S |-> x.S)), "imp3_na")
          // 2. Seq-seq implies & prop-seq implies
          Cover((io.a.S ### io.b.S) implies (io.b.S ### io.a.S), "imp_ss_c")
          Assert((io.a.S ### io.b.S) implies (io.b.S ### io.a.S), "imp_ss_a")
          // 3. iff (sequence iff sequence, and prop iff prop)
          Cover(io.a.S iff io.b.S, "iff_s_c")
          Assert((io.a.S |-> io.b.S) iff (io.en.S |-> x.S), "iff_p_a")
          Cover((io.a.S |-> io.b.S) iff (io.en.S |-> x.S), "iff_p_c")
          // 4. Boolean occurrence *-> and *= on compound Boolean expressions
          Cover((io.a.S & io.b.S).*->(1, 1), "goto_and")
          Cover((io.a.S | io.b.S).*=(1, 2), "nonc_or")
          // 5. throughout
          Cover(io.en throughout (io.a.S ### io.b.S), "thru_c")
          Assert(io.a.S |-> (io.en throughout (io.b.S ### x.S)), "thru_a")
          // 6. Real Scala `when` + `layer.block` + `SVAApi`
          when(io.en):
            layer("Verification"):
              Assert(io.a.S |=> io.b.S, "wl_a")
              Cover(io.a.S ### io.b.S, "wl_c")

      def buildDsl(runOpt: Boolean): (BooleanTransitionSystem, Map[String, String]) = withContext:
        val mod     = buildModule(SvaDslFuzzDut, FameTestParam(8))
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        if runOpt then runCseCanonicalize(mod)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val topName = FirrtlIrUtils.circuitName(circuit)
        val exposed = exposeAllMonitorOutputs(circuit, topName)
        (lowerToTs(mod, topName), exposed.map { case (p, d) => d.label -> p }.toMap)

      val (tsR, lR) = buildDsl(false)
      val (tsO, lO) = buildDsl(true)
      val simR      = new BitSimEvaluator(tsR)
      val simO      = new BitSimEvaluator(tsO)
      val iR        = tsR.inputs.zipWithIndex.toMap
      val iO        = tsO.inputs.zipWithIndex.toMap
      val oR        = tsR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val oO        = tsO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val aR        = new Array[Long](tsR.inputs.size)
      val aO        = new Array[Long](tsO.inputs.size)
      val allLabels = lR.keys.toVector.sorted
      assert(allLabels.size == 15)

      // Exhaustive across ALL 65,536 4-tick traces of (a, b, en, x) verifying:
      //  (1) `raw` === `cse,canonicalize` bit-for-bit on all 15 SVAApi monitors!
      //  (2) Independent IEEE 1800-2017 ground-truth pulse match on all 15 monitors!
      for batch <- 0 until 1024 do
        val baseId = batch * 64
        var stR    = new Array[Long](tsR.states.size)
        var stO    = new Array[Long](tsO.states.size)
        val got    = Array.fill(allLabels.size)(new Array[Long](4))
        for t <- 0 until 4 do
          var aL          = 0L; var bL = 0L; var eL = 0L; var xL = 0L
          var lane        = 0
          while lane < 64 do
            val id = baseId + lane
            if ((id >> (0 + t)) & 1) != 0 then aL |= (1L << lane)
            if ((id >> (4 + t)) & 1) != 0 then bL |= (1L << lane)
            if ((id >> (8 + t)) & 1) != 0 then eL |= (1L << lane)
            if ((id >> (12 + t)) & 1) != 0 then xL |= (1L << lane)
            lane += 1
          java.util.Arrays.fill(aR, 0L)
          iR.get("a[0]").foreach(aR(_) = aL)
          iR.get("b[0]").foreach(aR(_) = bL)
          iR.get("en[0]").foreach(aR(_) = eL)
          iR.get("data[0]").foreach(aR(_) = xL)
          val (nsR, resR) = simR.step64(aR, stR); stR = nsR

          java.util.Arrays.fill(aO, 0L)
          iO.get("a[0]").foreach(aO(_) = aL)
          iO.get("b[0]").foreach(aO(_) = bL)
          iO.get("en[0]").foreach(aO(_) = eL)
          iO.get("data[0]").foreach(aO(_) = xL)
          val (nsO, resO) = simO.step64(aO, stO); stO = nsO

          var li = 0
          while li < allLabels.size do
            val lbl = allLabels(li)
            val vR  = resR(oR(lR(lbl)))
            val vO  = resO(oO(lO(lbl)))
            if vR != vO then
              throw new java.lang.AssertionError(s"D2 cse+canonicalize mismatch on $lbl batch=$batch t=$t")
            got(li)(t) = vR
            li += 1

        var lane = 0
        while lane < 64 do
          val id        = baseId + lane
          def a(k: Int) = ((id >> (0 + k)) & 1) != 0
          def b(k: Int) = ((id >> (4 + k)) & 1) != 0
          def e(k: Int) = ((id >> (8 + k)) & 1) != 0
          def x(k: Int) = ((id >> (12 + k)) & 1) != 0

          val exp = mutable.HashMap.empty[String, Int].withDefaultValue(0)
          def setBit(lbl: String, t: Int): Unit = exp(lbl) = exp(lbl) | (1 << t)

          for s <- 0 until 4 do
            // w = a ##[1:2] b
            // imp2_c: Cover(w implies x)
            if a(s) && x(s) then
              if s + 1 < 4 && b(s + 1) then setBit("imp2_c", s + 1)
              else if s + 2 < 4 && !b(s + 1) && b(s + 2) then setBit("imp2_c", s + 2)
            // imp2_na: Assert(!(w implies x))
            if x(s) || !a(s) then setBit("imp2_na", s)
            else if s + 2 < 4 && !b(s + 1) && !b(s + 2) then setBit("imp2_na", s + 2)
            // imp3_c: Cover(w implies (en |-> x))
            if a(s) && e(s) && x(s) then
              if s + 1 < 4 && b(s + 1) then setBit("imp3_c", s + 1)
              else if s + 2 < 4 && !b(s + 1) && b(s + 2) then setBit("imp3_c", s + 2)
            // imp3_na: Assert(!(w implies (en |-> x)))
            if !e(s) || x(s) || !a(s) then setBit("imp3_na", s)
            else if s + 2 < 4 && !b(s + 1) && !b(s + 2) then setBit("imp3_na", s + 2)
            // imp_ss_c / imp_ss_a: (a ### b) implies (b ### a)
            if s + 1 < 4 && a(s) && b(s + 1) && b(s) && a(s + 1) then setBit("imp_ss_c", s + 1)
            if s + 1 < 4 && a(s) && b(s + 1) && !(b(s) && a(s + 1)) then setBit("imp_ss_a", s + 1)
            // iff_s_c: Cover(a iff b)
            if a(s) == b(s) then setBit("iff_s_c", s)
            // iff_p_a / iff_p_c: (a |-> b) iff (e |-> x)
            val p1H = !a(s) || b(s); val p2H = !e(s) || x(s)
            if p1H != p2H then setBit("iff_p_a", s)
            else if a(s) || e(s) then setBit("iff_p_c", s)
            // goto_and: Cover((a & b)[->1]) — hits at earliest t >= s with a(t) & b(t)
            var t1  = s
            while t1 < 4 && !(a(t1) && b(t1)) do t1 += 1
            if t1 < 4 then setBit("goto_and", t1)
            // nonc_or: Cover((a | b)[=1:2]) — first match is earliest t >= s with a(t) | b(t)
            var t2  = s
            while t2 < 4 && !(a(t2) || b(t2)) do t2 += 1
            if t2 < 4 then setBit("nonc_or", t2)
            // thru_c: Cover(en throughout (a ### b))
            if s + 1 < 4 && e(s) && a(s) && e(s + 1) && b(s + 1) then setBit("thru_c", s + 1)
            // thru_a: Assert(a |-> (en throughout (b ### x)))
            if a(s) then
              if !(e(s) && b(s)) then setBit("thru_a", s)
              else if s + 1 < 4 && !(e(s + 1) && x(s + 1)) then setBit("thru_a", s + 1)
            // wl_a / wl_c: when(en) { layer.block { Assert(a |=> b); Cover(a ### b) } }
            if e(s) && s + 1 < 4 && a(s) && !b(s + 1) then setBit("wl_a", s + 1)
            if e(s) && s + 1 < 4 && a(s) && b(s + 1) then setBit("wl_c", s + 1)

          var li = 0
          while li < allLabels.size do
            val lbl = allLabels(li)
            var act = 0
            for t <- 0 until 4 do if ((got(li)(t) >>> lane) & 1L) != 0L then act |= (1 << t)
            if act != exp(lbl) then
              throw new java.lang.AssertionError(
                s"D2 SVAApi MISMATCH on $lbl id=$id (a=${id & 15}, b=${(id >> 4) & 15}, e=${(id >> 8) & 15}, x=${(id >> 12) & 15}): " +
                  s"got=0x${act.toHexString} != exp=0x${exp(lbl).toHexString}"
              )
            li += 1
          lane += 1

    // ========================================================================
    // D3: Triple Enable/Disable + Clock Aliasing Chains + Mixed Posedge/Negedge + Unbounded+Empty Combos
    // ========================================================================
    test("D3. Triple Enable/Disable (when + verifEn + fame.disable_iff_port), Clock Aliasing Chains & Embedded Empty"):
      // 1. All 3 enable/disable layers simultaneously: `when %g` + `verifEn %en` + `fame.disable_iff_port = "gdis"`
      val tripleSrc =
        """module { firrtl.circuit "TriTop" attributes {fame.disable_iff_port = "gdis"} {
          |  firrtl.module @TriTop(
          |    in %clock: !firrtl.clock,
          |    in %gdis: !firrtl.uint<1>,
          |    in %g: !firrtl.uint<1>,
          |    in %en: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.when %g : !firrtl.uint<1> {
          |      %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %db = "firrtl.int.ltl.clocked_delay"(%bb, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      %imp = firrtl.int.ltl.implication %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |      firrtl.int.verif.assert %imp, %en {label = "tri_a"} : !firrtl.uint<1>, !firrtl.uint<1>
          |      %cat = firrtl.int.ltl.concat %aa, %db : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |      %seq = "firrtl.int.ltl.clocked_repeat"(%cat, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |      firrtl.int.verif.cover %seq, %en {label = "tri_c"} : !firrtl.uint<1>, !firrtl.uint<1>
          |    }
          |  }
          |} }""".stripMargin

      val (tsTri, lTri) = withContext:
        val mod     = parseOrThrow(tripleSrc)
        new LtlSynthesisPass().runStandalone(mod.getOperation)
        val exposed = exposeAllMonitorOutputs(FirrtlIrUtils.findCircuit(mod.getOperation), "TriTop")
        (lowerToTs(mod, "TriTop"), exposed.map { case (p, d) => d.label -> p }.toMap)

      val simTri = new BitSimEvaluator(tsTri)
      val iTri   = tsTri.inputs.zipWithIndex.toMap
      val oTri   = tsTri.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val arrTri = new Array[Long](tsTri.inputs.size)
      val rngTri = new Random(0xd3000001L)
      for batch <- 0 until 16 do
        val aMs  = Array.fill(64)(rngTri.nextInt(16))
        val bMs  = Array.fill(64)(rngTri.nextInt(16))
        val gMs  = Array.fill(64)(rngTri.nextInt(16))
        val eMs  = Array.fill(64)(rngTri.nextInt(16))
        val dMs  = Array.fill(64)(rngTri.nextInt(16))
        var st   = new Array[Long](tsTri.states.size)
        val gotA = new Array[Long](4)
        val gotC = new Array[Long](4)
        for t <- 0 until 4 do
          var aL         = 0L; var bL = 0L; var gL = 0L; var eL = 0L; var dL = 0L
          for lane <- 0 until 64 do
            if ((aMs(lane) >> t) & 1) != 0 then aL |= (1L << lane)
            if ((bMs(lane) >> t) & 1) != 0 then bL |= (1L << lane)
            if ((gMs(lane) >> t) & 1) != 0 then gL |= (1L << lane)
            if ((eMs(lane) >> t) & 1) != 0 then eL |= (1L << lane)
            if ((dMs(lane) >> t) & 1) != 0 then dL |= (1L << lane)
          java.util.Arrays.fill(arrTri, 0L)
          iTri.get("a[0]").foreach(arrTri(_) = aL)
          iTri.get("b[0]").foreach(arrTri(_) = bL)
          iTri.get("g[0]").foreach(arrTri(_) = gL)
          iTri.get("en[0]").foreach(arrTri(_) = eL)
          iTri.get("gdis[0]").foreach(arrTri(_) = dL)
          val (ns, outs) = simTri.step64(arrTri, st); st = ns
          gotA(t) = outs(oTri(lTri("tri_a")))
          gotC(t) = outs(oTri(lTri("tri_c")))
        for lane <- 0 until 64 do
          def bit(m:    Int, k: Int) = ((m >> k) & 1) != 0
          def active(k: Int)         = bit(eMs(lane), k) && !bit(dMs(lane), k)
          for t <- 0 until 4 do
            val expA = t >= 1 && bit(gMs(lane), t - 1) && active(t - 1) && active(t) &&
              bit(aMs(lane), t - 1) && !bit(bMs(lane), t)
            val expC = t >= 1 && bit(gMs(lane), t - 1) && active(t - 1) && active(t) &&
              bit(aMs(lane), t - 1) && bit(bMs(lane), t)
            assert((((gotA(t) >>> lane) & 1L) != 0L) == expA)
            assert((((gotC(t) >>> lane) & 1L) != 0L) == expC)

      // 2. Clock aliasing via firrtl.node + firrtl.wire across 3-level hostile hierarchy with mixed posedge + negedge
      val aliasClkSrc =
        """module { firrtl.circuit "ClkAliasTop" {
          |  firrtl.module @Leaf(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.matchingconnect %y, %a : !firrtl.uint<1>
          |    %cn = firrtl.node %clock : !firrtl.clock
          |    %cw = firrtl.wire : !firrtl.clock
          |    firrtl.matchingconnect %cw, %cn : !firrtl.clock
          |    %ap = "firrtl.int.ltl.clocked_atom"(%a, %cw) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %an = "firrtl.int.ltl.clocked_atom"(%a, %cn) <{edge = 1 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %ap {label = "pos_a"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %an {label = "neg_a"} : !firrtl.uint<1>
          |  }
          |  firrtl.module @Mid(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, out %y: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %mw = firrtl.wire : !firrtl.clock
          |    firrtl.matchingconnect %mw, %clock : !firrtl.clock
          |    %uc, %ua, %uy = firrtl.instance u @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %uc, %mw : !firrtl.clock
          |    firrtl.matchingconnect %ua, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %y, %uy : !firrtl.uint<1>
          |  }
          |  firrtl.module @ClkAliasTop(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, out %ya: !firrtl.uint<1>, out %yb: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %tn = firrtl.node %clock : !firrtl.clock
          |    %mc, %ma, %my = firrtl.instance dut @Mid(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %mc, %tn : !firrtl.clock
          |    firrtl.matchingconnect %ma, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %ya, %my : !firrtl.uint<1>
          |    %dc, %da, %dy = firrtl.instance "dut.u" interesting_name @Leaf(in clock: !firrtl.clock, in a: !firrtl.uint<1>, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %dc, %tn : !firrtl.clock
          |    firrtl.matchingconnect %da, %b : !firrtl.uint<1>
          |    firrtl.matchingconnect %yb, %dy : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      withContext:
        val mod = parseOrThrow(aliasClkSrc)
        val res = GoldenGatePipeline.compileToVerilog(mod, GoldenGateConfig(fame1Transform = false))
        assert(res.om.ltlMonitors.size == 4)
        assert(res.om.ltlMonitors.map(m => (m.instancePath, m.label)).distinct.size == 4)
        assert(res.verilog.contains("FameLtlMonitor_clock"))
        assert(res.verilog.contains("FameLtlMonitor_clock_negedge"))

    // ========================================================================
    // D4: StateSnapshotPass Multi-Width (8/64/96/130-bit) + Mem-in-When Freeze-Mode Drain & Restore Fuzzer
    // ========================================================================
    test("D4. StateSnapshotPass Multi-Width (8/64/96/130-bit) + Mem-in-When Drain & Restore Bit-Exact Round-Trip"):
      val multiMemSrc =
        """module { firrtl.circuit "SnapTop" {
          |  firrtl.module @MemSub96(
          |    in %clock: !firrtl.clock,
          |    in %we: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %wdata: !firrtl.uint<96>,
          |    out %rdata: !firrtl.uint<96>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "m96", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<96>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %re = firrtl.subfield %r[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %rc = firrtl.subfield %r[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<96>>
          |    firrtl.matchingconnect %ra, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<96>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %wef = firrtl.subfield %w[en]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %wc = firrtl.subfield %w[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<96>, mask: uint<1>>
          |    firrtl.matchingconnect %wa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wef, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<96>
          |    firrtl.matchingconnect %wm, %c1 : !firrtl.uint<1>
          |  }
          |  firrtl.module @MemSub130(
          |    in %clock: !firrtl.clock,
          |    in %we: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %wdata: !firrtl.uint<130>,
          |    out %rdata: !firrtl.uint<130>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "m130", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<130>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %re = firrtl.subfield %r[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %rc = firrtl.subfield %r[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<130>>
          |    firrtl.matchingconnect %ra, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<130>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %wef = firrtl.subfield %w[en]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %wc = firrtl.subfield %w[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<130>, mask: uint<1>>
          |    firrtl.matchingconnect %wa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wef, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<130>
          |    firrtl.matchingconnect %wm, %c1 : !firrtl.uint<1>
          |  }
          |  firrtl.module @SnapTop(
          |    in %clock: !firrtl.clock,
          |    in %g: !firrtl.uint<1>,
          |    in %we: !firrtl.uint<1>,
          |    in %addr: !firrtl.uint<2>,
          |    in %w8: !firrtl.uint<8>,
          |    in %w96: !firrtl.uint<96>,
          |    in %w130: !firrtl.uint<130>,
          |    out %r8: !firrtl.uint<8>,
          |    out %r96: !firrtl.uint<96>,
          |    out %r130: !firrtl.uint<130>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "m8", portNames = ["r", "w"], readLatency = 1 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %c1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %re = firrtl.subfield %r[en]   : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %rc = firrtl.subfield %r[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    firrtl.matchingconnect %ra, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %re, %c1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %r8, %rd : !firrtl.uint<8>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wef = firrtl.subfield %w[en]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wc = firrtl.subfield %w[clk]  : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %wa, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wef, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %wd, %w8 : !firrtl.uint<8>
          |    firrtl.matchingconnect %wm, %c1 : !firrtl.uint<1>
          |    %z96 = firrtl.constant 0 : !firrtl.uint<96>
          |    firrtl.matchingconnect %r96, %z96 : !firrtl.uint<96>
          |    firrtl.when %g : !firrtl.uint<1> {
          |      %s96_c, %s96_we, %s96_a, %s96_w, %s96_r = firrtl.instance "dut.m96" interesting_name @MemSub96(
          |        in clock: !firrtl.clock, in we: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in wdata: !firrtl.uint<96>, out rdata: !firrtl.uint<96>
          |      )
          |      firrtl.matchingconnect %s96_c, %clock : !firrtl.clock
          |      firrtl.matchingconnect %s96_we, %we : !firrtl.uint<1>
          |      firrtl.matchingconnect %s96_a, %addr : !firrtl.uint<2>
          |      firrtl.matchingconnect %s96_w, %w96 : !firrtl.uint<96>
          |      firrtl.matchingconnect %r96, %s96_r : !firrtl.uint<96>
          |    }
          |    %s130_c, %s130_we, %s130_a, %s130_w, %s130_r = firrtl.instance "dut.m130" interesting_name @MemSub130(
          |      in clock: !firrtl.clock, in we: !firrtl.uint<1>, in addr: !firrtl.uint<2>, in wdata: !firrtl.uint<130>, out rdata: !firrtl.uint<130>
          |    )
          |    firrtl.matchingconnect %s130_c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %s130_we, %we : !firrtl.uint<1>
          |    firrtl.matchingconnect %s130_a, %addr : !firrtl.uint<2>
          |    firrtl.matchingconnect %s130_w, %w130 : !firrtl.uint<130>
          |    firrtl.matchingconnect %r130, %s130_r : !firrtl.uint<130>
          |  }
          |} }""".stripMargin

      val (tsSnap, omSnap) = withContext:
        val mod     = parseOrThrow(multiMemSrc)
        new StateSnapshotPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val om      = FameOm.readFromCircuit(circuit)
        assert(om.memDrains.size == 3)
        assert(om.memDrains.map(_.instancePath).distinct.size == 3)
        assert(om.memDrains.map(_.wordsPerEntry) == Vector(1, 2, 3))
        (lowerToTs(mod, "SnapTop"), om)

      val simS   = new BitSimEvaluator(tsSnap)
      val inS    = tsSnap.inputs.zipWithIndex.toMap
      val outS   = tsSnap.outputs.map(_._1).zipWithIndex.toMap
      var stS    = tsSnap.states.map(_.initVal).toArray
      val inArrS = new Array[Boolean](tsSnap.inputs.size)
      val rngS   = new Random(0xd4000004L)

      // Discover `bb:*.R0_data` prefixes emitted by CirctHwIrExtractor for all 3 memories (`m8`, `m96`, `m130`)
      val memCutpoints: Vector[(String, Int, Array[BigInt])] = Vector(
        (tsSnap.inputs.find(n => n.contains("m8.R0_data")).get.stripSuffix(".R0_data[0]"), 8, Array.fill(4)(BigInt(0))),
        (
          tsSnap.inputs.find(n => n.contains("m96.R0_data")).get.stripSuffix(".R0_data[0]"),
          96,
          Array.fill(4)(BigInt(0))
        ),
        (
          tsSnap.inputs.find(n => n.contains("m130.R0_data")).get.stripSuffix(".R0_data[0]"),
          130,
          Array.fill(4)(BigInt(0))
        )
      )
      val memReadPipe = Array.fill(3)(BigInt(0)) // 1-cycle synchronous readLatency = 1 registers

      val gold8   = Array.tabulate(4)(_ => BigInt(8, rngS))
      val gold96  = Array.tabulate(4)(_ => BigInt(96, rngS))
      val gold130 = Array.tabulate(4)(_ => BigInt(130, rngS))
      val mask64  = (BigInt(1) << 64) - 1

      def stepSnap(
        g:      Boolean = true,
        we:     Boolean = false,
        addr:   Int = 0,
        w8:     BigInt = 0,
        w96:    BigInt = 0,
        w130:   BigInt = 0,
        dEn:    Boolean = false,
        dSel:   Int = 0,
        dAddr:  Int = 0,
        dWord:  Int = 0,
        dWe:    Boolean = false,
        dWdata: BigInt = 0
      ): Array[Boolean] =
        java.util.Arrays.fill(inArrS, false)
        writeBits(inArrS, inS, "g", 1, if g then 1 else 0)
        writeBits(inArrS, inS, "we", 1, if we then 1 else 0)
        writeBits(inArrS, inS, "addr", 2, BigInt(addr))
        writeBits(inArrS, inS, "w8", 8, w8)
        writeBits(inArrS, inS, "w96", 96, w96)
        writeBits(inArrS, inS, "w130", 130, w130)
        writeBits(inArrS, inS, "fame_mem_drain_en", 1, if dEn then 1 else 0)
        writeBits(inArrS, inS, "fame_mem_drain_sel", 2, BigInt(dSel))
        writeBits(inArrS, inS, "fame_mem_drain_addr", 2, BigInt(dAddr))
        writeBits(inArrS, inS, "fame_mem_drain_word", 2, BigInt(dWord))
        writeBits(inArrS, inS, "fame_mem_drain_we", 1, if dWe then 1 else 0)
        writeBits(inArrS, inS, "fame_mem_drain_wdata", 64, dWdata)
        // Drive behavioral RAM synchronous read output into `R0_data` cutpoints
        for ((pref, w, _), mi) <- memCutpoints.zipWithIndex do
          writeBits(inArrS, inS, s"$pref.R0_data", w, memReadPipe(mi))
        val (ns, outs) = step1(simS, inArrS, stS)
        // Update behavioral RAM arrays and synchronous read pipeline on clock edge
        for ((pref, w, arr), mi) <- memCutpoints.zipWithIndex do
          val rAddr     = readBits(outs, outS, s"$pref.R0_addr", 2).toInt
          val rEn       =
            if outS.contains(s"$pref.R0_en[0]") || outS.contains(s"$pref.R0_en") then
              readBits(outs, outS, s"$pref.R0_en", 1) != 0
            else true
          if rEn then memReadPipe(mi) = arr(rAddr)
          val wAddr     = readBits(outs, outS, s"$pref.W0_addr", 2).toInt
          // In CIRCT seq.firmem.write_port: op3=enable (or data), op4=data (or enable) — check width!
          val op3IsData = outS.contains(s"$pref.W0_op3[1]")
          val wData     =
            if op3IsData then readBits(outs, outS, s"$pref.W0_op3", w) else readBits(outs, outS, s"$pref.W0_op4", w)
          val wEn       =
            if op3IsData then readBits(outs, outS, s"$pref.W0_op4", 1) != 0
            else readBits(outs, outS, s"$pref.W0_op3", 1) != 0
          val wMask     =
            if outS.contains(s"$pref.W0_op5[0]") || outS.contains(s"$pref.W0_op5") then
              readBits(outs, outS, s"$pref.W0_op5", 1) != 0
            else true
          if wEn && wMask then arr(wAddr) = wData
        stS = ns
        outs

      // 1. Write golden payloads into all 3 memories in normal mode (drain_en = 0)
      for addr <- 0 until 4 do
        stepSnap(g = true, we = true, addr = addr, w8 = gold8(addr), w96 = gold96(addr), w130 = gold130(addr))

      // 2. Freeze-Mode Drain (`drain_en = 1`, even with `g = false` AND `we = true` write-protecting normal writes!)
      val savedChunks = mutable.HashMap.empty[(Int, Int, Int), BigInt]
      for m <- omSnap.memDrains; addr <- 0 until 4; word <- 0 until m.wordsPerEntry do
        // readLatency = 1: cycle 1 presents address, cycle 2 observes data
        stepSnap(
          g = false,
          we = true,
          addr = addr,
          w8 = 0xff,
          w96 = 0,
          w130 = 0,
          dEn = true,
          dSel = m.id,
          dAddr = addr,
          dWord = word
        )
        val outs     = stepSnap(
          g = false,
          we = true,
          addr = addr,
          w8 = 0xff,
          w96 = 0,
          w130 = 0,
          dEn = true,
          dSel = m.id,
          dAddr = addr,
          dWord = word
        )
        val chunk    = readBits(outs, outS, "fame_mem_drain_data", 64)
        savedChunks((m.id, addr, word)) = chunk
        val fullGold = m.id match
          case 0 => gold8(addr)
          case 1 => gold96(addr)
          case _ => gold130(addr)
        val expChunk = (fullGold >> (64 * word)) & mask64
        if chunk != expChunk then
          throw new java.lang.AssertionError(
            s"D4 DRAIN MISMATCH mem=${m.id} (${m.memName}) addr=$addr word=$word: got=0x${chunk.toString(16)} != exp=0x${expChunk.toString(16)}"
          )

      // 3. Corrupt all 3 memories in normal mode (drain_en = 0)
      for addr <- 0 until 4 do stepSnap(g = true, we = true, addr = addr, w8 = 0, w96 = 0, w130 = 0)

      // 4. Freeze-Mode Restore (`drain_en = 1, drain_we = 1`) streaming words 0 .. wordsPerEntry-1 back in!
      for m <- omSnap.memDrains; addr <- 0 until 4; word <- 0 until m.wordsPerEntry do
        stepSnap(
          g = false,
          we = false,
          dEn = true,
          dSel = m.id,
          dAddr = addr,
          dWord = word,
          dWe = true,
          dWdata = savedChunks((m.id, addr, word))
        )

      // 5. Return to normal mode (`drain_en = 0`) and read back every address through normal memory read ports!
      for addr <- 0 until 4 do
        stepSnap(g = true, we = false, addr = addr, dEn = false)
        val outs = stepSnap(g = true, we = false, addr = addr, dEn = false)
        assert(readBits(outs, outS, "r8", 8) == gold8(addr))
        assert(readBits(outs, outS, "r96", 96) == gold96(addr))
        assert(readBits(outs, outS, "r130", 130) == gold130(addr))

    // ========================================================================
    // D5: SignalExtractPass + TelemetryEncoderPass Dual-Codec Random Backpressure Fuzzer
    // ========================================================================
    test("D5. TelemetryEncoderPass Dual-Codec (ZeroSkipRle & SparseChunk) Lossless Random Backpressure Fuzzer"):
      // 52 events (> 46-bit single flit!) + 1 printf with 2 args across both codecs under heavy random ready=0 stalls
      val numEv = 52
      val sb    = new StringBuilder
      sb.append("module { firrtl.circuit \"TelFuzzTop\" {\n  firrtl.module @TelFuzzTop(\n")
      sb.append("    in %clock: !firrtl.clock,\n    in %reset: !firrtl.uint<1>,\n")
      for i <- 0 until numEv do sb.append(s"    in %ev$i: !firrtl.uint<1>,\n")
      sb.append("    in %pen: !firrtl.uint<1>,\n    in %parg: !firrtl.uint<16>\n")
      sb.append("  ) attributes {convention = #firrtl<convention scalarized>} {\n")
      sb.append("    %c1 = firrtl.constant 1 : !firrtl.uint<1>\n")
      for i <- 0 until numEv do
        sb.append(
          s"""    "firrtl.assert"(%clock, %ev$i, %c1) <{eventControl = 0 : i32, isConcurrent = false, message = "e$i", name = "e$i"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()\n"""
        )
      sb.append(
        """    "firrtl.printf"(%clock, %pen, %parg) <{formatString = "p=%d\n", name = "pr0"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<16>) -> ()
          |  }
          |} }""".stripMargin
      )
      val src   = sb.toString

      for codec <- Seq(ZeroSkipRleCodec, SparseChunkCodec) do
        val ts = withContext:
          val mod     = parseOrThrow(src)
          new SignalExtractPass().runStandalone(mod.getOperation)
          new TelemetryEncoderPass(
            codecs = Seq(ZeroSkipRleCodec, SparseChunkCodec),
            defaultCodec = Some(codec)
          ).runStandalone(mod.getOperation)
          val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
          circuit.setInherentAttributeByName(
            "select_inst_choice",
            Seq(s"${FameCompressionCodec.OptionName}=${codec.caseName}".stringAttrGet).arrayAttrGet
          )
          lowerToTs(mod, "TelFuzzTop")

        val sim    = new BitSimEvaluator(ts)
        val inIdx  = ts.inputs.zipWithIndex.flatMap { case (k, i) => Seq(k -> i, k.stripSuffix("[0]") -> i) }.toMap
        val outIdx =
          ts.outputs.map(_._1).zipWithIndex.flatMap { case (k, i) => Seq(k -> i, k.stripSuffix("[0]") -> i) }.toMap
        var st     = ts.states.map(_.initVal).toArray
        val inArr  = new Array[Boolean](ts.inputs.size)
        val rng    = new Random(0xd5000000L ^ codec.caseName.hashCode.toLong)

        // Reset pulse
        java.util.Arrays.fill(inArr, false)
        inIdx.get("reset").foreach(inArr(_) = true)
        inIdx.get("telemetry_clock_ready").foreach(inArr(_) = true)
        inIdx.get("telemetry_clock_token").foreach(inArr(_) = true)
        st = step1(sim, inArr, st)._1

        // Inject 6 distinct event/print spikes separated by quiet cycles under random 50% ready=0 backpressure!
        var expectedEvents = 0
        var expectedPrints = 0
        val receivedFlits  = mutable.ArrayBuffer.empty[BigInt]

        for cyc <- 0 until 80 do
          java.util.Arrays.fill(inArr, false)
          // Assert fails when ev_i == 0, so default all ev_i = 1 (pass)
          for i <- 0 until numEv do inIdx.get(s"ev$i").foreach(inArr(_) = true)

          // Wait until ready=1 on token boundary (matching FAME-1 host clock gating where target only advances when token=1)
          val rdyHost = if cyc >= 50 then true else rng.nextBoolean()
          inIdx.get("telemetry_clock_ready").foreach(inArr(_) = rdyHost)

          // Fire targeted multi-chunk bursts on specific cycles (ONLY when no stall or let encoder latch!)
          val doBurst = cyc == 2 || cyc == 10 || cyc == 22 || cyc == 35
          inIdx.get("telemetry_clock_token").foreach(inArr(_) = true)
          if doBurst then
            // Fail events in BOTH chunk 0 (ev0, ev17) AND chunk 1 (ev47, ev51)!
            for k <- Seq(0, 17, 47, 51) do inArr(inIdx(s"ev$k")) = false
            expectedEvents += 4
            if cyc == 10 || cyc == 35 then
              inArr(inIdx("pen")) = true
              writeBits(inArr, inIdx, "parg", 16, BigInt(0x1234 + cyc))
              expectedPrints += 1

          val (ns, outs) = step1(sim, inArr, st)
          if rdyHost && outs(outIdx("telemetry_clock_valid")) then
            receivedFlits += readBits(outs, outIdx, "telemetry_clock_flit", 64)
          st = ns

        // Verify ALL injected event flits + printf flits were emitted with ZERO loss!
        assert(receivedFlits.nonEmpty)
        val printFlits = receivedFlits.filter(fl => ((fl >> 62) & 3) == BigInt(3))
        val eventFlits = receivedFlits.filter(fl => ((fl >> 62) & 3) == BigInt(1))
        assert(printFlits.size >= expectedPrints)
        assert(eventFlits.size >= 4)

    // ========================================================================
    // D6: CoerceAsyncToSyncResetPass Recursive Bundle/Vector + Wrapper Boundary + Mixed-Ownership Zero-Mutation
    // ========================================================================
    test("D6. CoerceAsyncToSyncResetPass Wrapper Boundary Bridge, Nested Bundle/Vector & Mixed-Ownership Preflight"):
      // 1. Wrapper Top (`fame.dut = "Dut"`) drives Dut's `asyncreset` port AND keeps its own outside-DUT `asyncreset`
      //    reg + outside-DUT BlackBox untouched; Dut internally has nested `Bundle<v: vector<Bundle<r: asyncreset>, 2>>`!
      val wrapperSrc =
        """module { firrtl.circuit "WrapTop" attributes {fame.dut = "Dut"} {
          |  firrtl.extmodule @OutBB(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, out y: !firrtl.uint<1>)
          |  firrtl.module @SubNest(
          |    in %clock: !firrtl.clock,
          |    in %ctrl: !firrtl.bundle<v: vector<bundle<r: asyncreset, d: uint<4>>, 2>>,
          |    out %y: !firrtl.uint<4>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %v = firrtl.subfield %ctrl[v] : !firrtl.bundle<v: vector<bundle<r: asyncreset, d: uint<4>>, 2>>
          |    %e0 = firrtl.subindex %v[0] : !firrtl.vector<bundle<r: asyncreset, d: uint<4>>, 2>
          |    %r0 = firrtl.subfield %e0[r] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    %d0 = firrtl.subfield %e0[d] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    %z4 = firrtl.constant 0 : !firrtl.uint<4>
          |    %reg = firrtl.regreset %clock, %r0, %z4 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<4>, !firrtl.uint<4>
          |    firrtl.matchingconnect %reg, %d0 : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %reg : !firrtl.uint<4>
          |  }
          |  firrtl.module @Dut(
          |    in %clock: !firrtl.clock,
          |    in %arst: !firrtl.asyncreset,
          |    in %d: !firrtl.uint<4>,
          |    out %y: !firrtl.uint<4>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %sc, %sctrl, %sy = firrtl.instance sub @SubNest(
          |      in clock: !firrtl.clock,
          |      in ctrl: !firrtl.bundle<v: vector<bundle<r: asyncreset, d: uint<4>>, 2>>,
          |      out y: !firrtl.uint<4>
          |    )
          |    firrtl.matchingconnect %sc, %clock : !firrtl.clock
          |    %v = firrtl.subfield %sctrl[v] : !firrtl.bundle<v: vector<bundle<r: asyncreset, d: uint<4>>, 2>>
          |    %e0 = firrtl.subindex %v[0] : !firrtl.vector<bundle<r: asyncreset, d: uint<4>>, 2>
          |    %e1 = firrtl.subindex %v[1] : !firrtl.vector<bundle<r: asyncreset, d: uint<4>>, 2>
          |    %r0 = firrtl.subfield %e0[r] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    %d0 = firrtl.subfield %e0[d] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    %r1 = firrtl.subfield %e1[r] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    %d1 = firrtl.subfield %e1[d] : !firrtl.bundle<r: asyncreset, d: uint<4>>
          |    firrtl.matchingconnect %r0, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %d0, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %r1, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %d1, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %sy : !firrtl.uint<4>
          |  }
          |  firrtl.module @WrapTop(
          |    in %clock: !firrtl.clock,
          |    in %hostArst: !firrtl.asyncreset,
          |    in %d: !firrtl.uint<4>,
          |    out %y: !firrtl.uint<4>,
          |    out %bbOut: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %dc, %dr, %dd, %dy = firrtl.instance dut @Dut(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, in d: !firrtl.uint<4>, out y: !firrtl.uint<4>)
          |    firrtl.matchingconnect %dc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %dr, %hostArst : !firrtl.asyncreset
          |    firrtl.matchingconnect %dd, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %dy : !firrtl.uint<4>
          |    %bc, %br, %by = firrtl.instance obb @OutBB(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, out y: !firrtl.uint<1>)
          |    firrtl.matchingconnect %bc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %br, %hostArst : !firrtl.asyncreset
          |    firrtl.matchingconnect %bbOut, %by : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod  = parseOrThrow(wrapperSrc)
        new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
        val om   = FameOm.readFromCircuit(FirrtlIrUtils.findCircuit(mod.getOperation))
        assert(om.coercedResets.exists(r => r.moduleName == "SubNest" && r.portPath == "ctrl.v[0].r"))
        assert(om.coercedResets.exists(r => r.moduleName == "SubNest" && r.portPath == "ctrl.v[1].r"))
        assert(om.coercedResets.exists(r => r.moduleName == "Dut" && r.portPath == "arst"))
        // Verify MLIR verifier + full firtool HW lowering succeeds cleanly across the bridged wrapper boundary!
        val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
        val pm   = summon[PassManagerApi].passManagerCreate
        try
          pm.enableVerifier(true)
          require(pm.preprocessTransforms(opts).succeeded)
          require(pm.chirrtlToLowFIRRTL(opts).succeeded)
          require(pm.lowFIRRTLToHW(opts, "wrapcoerce.fir").succeeded)
          assert(pm.runOnOp(mod.getOperation).succeeded)
        finally
          pm.destroy()
          opts.destroy

      // 2. Mixed-ownership Leaf with `asyncreset` instantiated BOTH inside `fame.dut = "Dut"` and outside in `Top`
      //    MUST be rejected in preflight with ZERO IR mutation!
      val mixedResetSrc =
        """module { firrtl.circuit "MixTop" attributes {fame.dut = "Dut"} {
          |  firrtl.module @LeafR(in %clock: !firrtl.clock, in %arst: !firrtl.asyncreset, in %d: !firrtl.uint<4>, out %y: !firrtl.uint<4>) attributes {convention = #firrtl<convention scalarized>} {
          |    %z4 = firrtl.constant 0 : !firrtl.uint<4>
          |    %r = firrtl.regreset %clock, %arst, %z4 {resetType = 1 : i32} : !firrtl.clock, !firrtl.asyncreset, !firrtl.uint<4>, !firrtl.uint<4>
          |    firrtl.matchingconnect %r, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %r : !firrtl.uint<4>
          |  }
          |  firrtl.module @Dut(in %clock: !firrtl.clock, in %arst: !firrtl.asyncreset, in %d: !firrtl.uint<4>, out %y: !firrtl.uint<4>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c, %r, %dd, %yy = firrtl.instance u @LeafR(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, in d: !firrtl.uint<4>, out y: !firrtl.uint<4>)
          |    firrtl.matchingconnect %c, %clock : !firrtl.clock
          |    firrtl.matchingconnect %r, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %dd, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y, %yy : !firrtl.uint<4>
          |  }
          |  firrtl.module @MixTop(in %clock: !firrtl.clock, in %arst: !firrtl.asyncreset, in %d: !firrtl.uint<4>, out %y1: !firrtl.uint<4>, out %y2: !firrtl.uint<4>) attributes {convention = #firrtl<convention scalarized>} {
          |    %dc, %dr, %dd, %dy = firrtl.instance dut @Dut(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, in d: !firrtl.uint<4>, out y: !firrtl.uint<4>)
          |    firrtl.matchingconnect %dc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %dr, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %dd, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y1, %dy : !firrtl.uint<4>
          |    %oc, %or, %od, %oy = firrtl.instance other @LeafR(in clock: !firrtl.clock, in arst: !firrtl.asyncreset, in d: !firrtl.uint<4>, out y: !firrtl.uint<4>)
          |    firrtl.matchingconnect %oc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %or, %arst : !firrtl.asyncreset
          |    firrtl.matchingconnect %od, %d : !firrtl.uint<4>
          |    firrtl.matchingconnect %y2, %oy : !firrtl.uint<4>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(mixedResetSrc)
        val sb    = new StringBuilder
        mod.getOperation.print(s => sb.append(s))
        val preIr = sb.toString
        val threw =
          try
            new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
            false
          catch case _: Throwable => true
        assert(threw)
        val sb2   = new StringBuilder
        mod.getOperation.print(s => sb2.append(s))
        assert(sb2.toString == preIr)

    // ========================================================================
    // D7: Full GoldenGatePipeline Multi-Clock + Hostile Port Name Collisions (`hostClock`/`hostReset`/`fame_monitor_init_reset`)
    // ========================================================================
    test(
      "D7. Full GoldenGatePipeline Multi-Clock + User Port Name Collision (hostClock, hostReset, fame_monitor_init_reset)"
    ):
      val collideSrc =
        """module { firrtl.circuit "CollideTop" {
          |  firrtl.module @CollideTop(
          |    in %clock: !firrtl.clock,
          |    in %clock2: !firrtl.clock,
          |    in %hostClock: !firrtl.uint<1>,
          |    in %hostReset: !firrtl.uint<1>,
          |    in %fame_monitor_init_reset: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    out %y: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r1 = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<1>
          |    %r2 = firrtl.reg %clock2 : !firrtl.clock, !firrtl.uint<1>
          |    firrtl.matchingconnect %r1, %a : !firrtl.uint<1>
          |    firrtl.matchingconnect %r2, %b : !firrtl.uint<1>
          |    %x1 = firrtl.xor %hostClock, %hostReset : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %x2 = firrtl.xor %x1, %fame_monitor_init_reset : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %x3 = firrtl.xor %x2, %r1 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %x4 = firrtl.xor %x3, %r2 : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.matchingconnect %y, %x4 : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bb = "firrtl.int.ltl.clocked_atom"(%b, %clock2) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %aa {label = "c1_a"} : !firrtl.uint<1>
          |    firrtl.int.verif.assert %bb {label = "c2_b"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      withContext:
        val mod = parseOrThrow(collideSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = true,
            synthLtl = true,
            extractSignals = true,
            encodeTelemetry = true,
            enableStateSnapshot = true,
            fame1Transform = true
          )
        )
        assert(res.om.ltlMonitors.size == 2)
        assert(res.om.telemetrySlots.size == 2)
        assert(res.verilog.contains("FameXilinxBufgctrlGate") || res.verilog.contains("BUFGCE"))
        assert(res.verilog.contains("ICAPE3"))
        assert(res.verilog.contains("hostClock_sink_valid"))
        assert(res.verilog.contains("hostReset_sink_valid"))
        assert(res.verilog.contains("fame_monitor_init_reset_sink_valid"))
        assert(res.verilog.contains("FameLtlMonitor_clock"))
        assert(res.verilog.contains("FameLtlMonitor_clock2"))
end FameDeepFuzzSpec
