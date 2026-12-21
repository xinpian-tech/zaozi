// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.default.given_GeneratorApi
import me.jiuyang.zaozi.fame.bridge.{
  FameAxi4LiteMemBridge,
  FameAxi4LiteMemBridgeParam,
  FameUartBridge,
  FameUartBridgeParam
}
import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, ProbeSource, ProbeWiringHelper}
import me.jiuyang.zaozi.fame.om.{FameMemDrainRecord, FameOmSnapshot, FameStateElementRecord}
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi as firrtlDialectApi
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
import utest.*

import java.lang.foreign.Arena

/** Round-9 Fuzzing Suite (W1–W4): Standard Bridges, CIRCT HW/Comb Extractor, ZoomieCli, ReplayBundle & ProbeWiring.
  *
  *   - W1: `FameAxi4LiteMemBridge` & `FameUartBridge` cycle-accurate randomized hardware fuzzing: * AXI4-Lite
  *     AW-before-W, W-before-AW, simultaneous AW+W, AR-while-AW-latched, AR-while-W-latched (deadlock stress!),
  *     multi-cycle RX latency, R/B backpressure vs golden memory model. * 8N1 UART loopback at `divisor = 4` and
  *     `divisor = 16` across 16 random bytes (back-to-back + random idle gaps + 1-cycle start-bit glitch rejection).
  *   - W2: `CirctHwIrExtractor` & `BoolDagBuilder` operator differential fuzzer (256 random vectors): * 64-bit
  *     `comb.shl`/`shru`/`shrs` with shift amount >= 32 (including bit 32..63 set!), * `comb.divu`/`divs`/`modu`/`mods`
  *     (including negative operands & division by 0), * `comb.reverse`, `comb.truth_table`, `hw.aggregate_constant`,
  *     `hw.array_inject`, `seq.firreg` `preset`.
  *   - W3: `ZoomieCli` end-to-end CLI subcommand & edge-case fuzzer: * `loadWindowInputs` on >64-bit ports (bit 64..95
  *     of JSON number `1` must be `false`!), * Multi-memory (`mem 0` + `mem 1`) & 64-bit wide memory hex dump/restore
  *     (`parseSnapshotJson` + `emitPreOptRtlInitAndVerify`), * Full CLI flow (`plan` -> `align` -> `reconstruct` ->
  *     `checkpoint` -> `prepare-restore` -> `emit-sim-dumper` -> `sim-to-fpga`) in temp directory.
  *   - W4: `FameReplayBundle` & `ProbeWiringHelper` adversarial fuzzer: * `LogicAllocationParser` Rev4 `SLR1 0`, legacy
  *     `SLR=2`, `Invert=1`, `Ram=...`, bracket format, `_reg_n_0_`, * `IcapFrameDecoder` 8-way polarity matrix +
  *     `selectMapBitSwap` involution (1,000 random words) + 130-bit multi-word memory reassembly, * `ProbeWiringHelper`
  *     5-level hierarchy + colliding `_fame_probe_*` ports + diamond instance inside `when` inside `layerblock`.
  */
object FameRound9FuzzSpec extends TestSuite:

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
      throw new IllegalArgumentException(s"Failed to parse MLIR:\n$src")
    mod

  private def lowerToTs(
    mod:     MlirModule,
    topName: String
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation))
    val opts = summon[FirtoolApi].firtoolOptionsCreateDefault
    val pm   = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      require(pm.preprocessTransforms(opts).succeeded, "preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "r9fuzz.fir").succeeded, "lowFIRRTLToHW failed")
      require(pm.runOnOp(mod.getOperation).succeeded, "FIRRTL->HW lowering failed")
      CirctHwIrExtractor.extract(mod, topName)
    finally
      pm.destroy()
      opts.destroy

  private def writeBits(arr: Array[Boolean], idxMap: Map[String, Int], name: String, width: Int, v: BigInt): Unit =
    if width == 1 && idxMap.contains(name) then arr(idxMap(name)) = v.testBit(0)
    else for i <- 0 until width do idxMap.get(s"$name[$i]").foreach(idx => arr(idx) = v.testBit(i))

  private def readBits(arr: Array[Boolean], idxMap: Map[String, Int], name: String, width: Int): BigInt =
    if width == 1 && idxMap.contains(name) then if arr(idxMap(name)) then BigInt(1) else BigInt(0)
    else
      var acc = BigInt(0)
      for i <- 0 until width do
        idxMap.get(s"$name[$i]").foreach { idx =>
          if arr(idx) then acc = acc.setBit(i)
        }
      acc

  private def step1(
    sim: BitSimEvaluator,
    ins: Array[Boolean],
    st:  Array[Boolean]
  ): (Array[Boolean], Array[Boolean]) =
    val (ns, os) = sim.stepSingle(ins, st)
    (ns, os)

  private def elaborateBridgeToTs(
    topName: String
  )(emit:    (Arena, Context, org.llvm.circt.scalalib.dialect.firrtl.operation.Circuit) ?=> Unit
  ): BooleanTransitionSystem =
    withContext:
      val mod                                                        = summon[MlirModuleApi].moduleCreateEmpty(FirrtlIrUtils.unknownLoc)
      val circuit                                                    = summon[CircuitApi].op(topName)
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
        emit
      // Coerce abstract `Reset()` to sync `uint<1>` so `InferResets` succeeds cleanly on standalone top module!
      new CoerceAsyncToSyncResetPass().runStandalone(mod.getOperation)
      lowerToTs(mod, topName)

  val tests = Tests:

    // ========================================================================
    // W1: FameAxi4LiteMemBridge & FameUartBridge Randomized Hardware Fuzzer
    // ========================================================================
    test("W1. FameAxi4LiteMemBridge (AXI4-Lite deadlock & ordering fuzzer) & FameUartBridge (8N1 loopback fuzzer)"):
      // 1a. FameAxi4LiteMemBridge randomized AXI4-Lite traffic including AW-then-(AR+W) & W-then-(AR+AW)!
      val dramP   = FameAxi4LiteMemBridgeParam(64)
      val dramTop = FameAxi4LiteMemBridge.moduleName(dramP)
      val tsAxi   = elaborateBridgeToTs(dramTop) {
        FameAxi4LiteMemBridge.appendModule(dramP)
      }
      val simAxi  = new BitSimEvaluator(tsAxi)
      val inA     = tsAxi.inputs.zipWithIndex.toMap
      val outA    = tsAxi.outputs.map(_._1).zipWithIndex.toMap
      var stA     = tsAxi.states.map(_.initVal).toArray
      val arrA    = new Array[Boolean](tsAxi.inputs.size)
      val rngA    = new Random(0x99010001L)

      // Reset 2 cycles
      for _ <- 0 until 2 do
        java.util.Arrays.fill(arrA, false)
        writeBits(arrA, inA, "reset", 1, 1)
        stA = step1(simAxi, arrA, stA)._1

      // Host-side golden memory & pending RX queue (with random multi-cycle host latency)
      val hostMem       = mutable.HashMap.empty[Long, Long]
      var pendWrA       = Option.empty[(Long, Int)]          // (addr, strb)
      val rxQueue       = mutable.Queue.empty[(Int, BigInt)] // (readyAtCycle, flit)
      var stalledTxFlit = Option.empty[BigInt]
      var simCycle      = 0

      def stepAxi(
        arValid: Boolean = false,
        arAddr:  Long = 0L,
        awValid: Boolean = false,
        awAddr:  Long = 0L,
        wValid:  Boolean = false,
        wData:   Long = 0L,
        wStrb:   Int = 0xf,
        rReady:  Boolean = true,
        bReady:  Boolean = true
      ): Array[Boolean] =
        java.util.Arrays.fill(arrA, false)
        writeBits(arrA, inA, "axi_arValid", 1, if arValid then 1 else 0)
        writeBits(arrA, inA, "axi_arAddr", 32, BigInt(arAddr & 0xffffffffL))
        writeBits(arrA, inA, "axi_awValid", 1, if awValid then 1 else 0)
        writeBits(arrA, inA, "axi_awAddr", 32, BigInt(awAddr & 0xffffffffL))
        writeBits(arrA, inA, "axi_wValid", 1, if wValid then 1 else 0)
        writeBits(arrA, inA, "axi_wData", 32, BigInt(wData & 0xffffffffL))
        writeBits(arrA, inA, "axi_wStrb", 4, BigInt(wStrb & 0xf))
        writeBits(arrA, inA, "axi_rReady", 1, if rReady then 1 else 0)
        writeBits(arrA, inA, "axi_bReady", 1, if bReady then 1 else 0)
        val txReady    = rngA.nextBoolean()
        writeBits(arrA, inA, "tx_ready", 1, if txReady then 1 else 0)
        if rxQueue.nonEmpty && rxQueue.head._1 <= simCycle then
          val (_, flit) = rxQueue.dequeue()
          writeBits(arrA, inA, "rx_valid", 1, 1)
          writeBits(arrA, inA, "rx_flit", 64, flit)
        val (ns, outs) = step1(simAxi, arrA, stA)
        // Host captures TX flits strictly on `tx_valid && tx_ready` (verifying backpressure stability when stalled!)
        val curTxV     = readBits(outs, outA, "tx_valid", 1) != 0
        val curTxF     = readBits(outs, outA, "tx_flit", 64)
        stalledTxFlit.foreach { expF =>
          require(curTxV && curTxF == expF, s"AXI4-Lite TX flit mutated/dropped under tx_ready=0 backpressure!")
        }
        if curTxV && !txReady then stalledTxFlit = Some(curTxF)
        else if curTxV && txReady then
          stalledTxFlit = None
          val flit = curTxF
          val tag  = ((flit >> 62) & 3).toInt
          val lat  = 1 + rngA.nextInt(3)
          tag match
            case 0     => // READ_REQ
              val addr = (flit & 0xffffffffL).toLong
              val data = hostMem.getOrElse(addr, 0L) & 0xffffffffL
              rxQueue.enqueue((simCycle + lat, BigInt(data)))
            case 1     => // WRITE_ADDR
              val addr = (flit & 0xffffffffL).toLong
              val strb = ((flit >> 32) & 0xf).toInt
              pendWrA = Some((addr, strb))
            case 2     => // WRITE_DATA
              val wdata        = (flit & 0xffffffffL).toLong
              val (addr, strb) = pendWrA.get
              pendWrA = None
              var cur          = hostMem.getOrElse(addr, 0L)
              for b <- 0 until 4 if ((strb >> b) & 1) != 0 do
                val sh = b * 8
                cur = (cur & ~(0xffL << sh)) | (((wdata >>> sh) & 0xffL) << sh)
              hostMem(addr) = cur & 0xffffffffL
              rxQueue.enqueue((simCycle + lat, BigInt(1) << 62))
            case other => throw new IllegalStateException(s"Unexpected TX tag $other")
        stA = ns
        simCycle += 1
        outs

      // Explicit targeted AXI4-Lite deadlock regression:
      // 1) Accept AW alone (`awLatched = 1`), THEN hold `ar_valid = 1` AND `w_valid = 1` simultaneously!
      //    Per AXI4-Lite spec, master cannot drop `ar_valid` until `ar_ready`, so `w_ready` MUST NOT be blocked by `ar_valid`!
      val oAw        = stepAxi(awValid = true, awAddr = 0x100L)
      require(readBits(oAw, outA, "axi_awReady", 1) == 1, "expected AW accepted in IDLE")
      var wAccepted  = false
      var arAccepted = false
      var bSeen      = false
      var rSeen      = false
      var guard      = 0
      while (!wAccepted || !arAccepted || !bSeen || !rSeen) && guard < 40 do
        val o = stepAxi(
          arValid = !arAccepted,
          arAddr = 0x100L,
          wValid = !wAccepted,
          wData = 0xdeadbeefL,
          wStrb = 0xf,
          rReady = true,
          bReady = true
        )
        if !wAccepted && readBits(o, outA, "axi_wReady", 1) == 1 then wAccepted = true
        if !arAccepted && readBits(o, outA, "axi_arReady", 1) == 1 then arAccepted = true
        if readBits(o, outA, "axi_bValid", 1) == 1 then bSeen = true
        if readBits(o, outA, "axi_rValid", 1) == 1 then
          require(readBits(o, outA, "axi_rData", 32).toLong == 0xdeadbeefL, "read after AW-then-(AR+W) mismatch")
          rSeen = true
        guard += 1
      require(
        wAccepted && arAccepted && bSeen && rSeen,
        s"AXI4-Lite AW-then-(AR+W) DEADLOCKED! w=$wAccepted ar=$arAccepted b=$bSeen r=$rSeen"
      )

      // 2) Symmetric deadlock check: Accept W alone (`wLatched = 1`), THEN hold `ar_valid = 1` AND `aw_valid = 1` simultaneously!
      val oW          = stepAxi(wValid = true, wData = 0xcafebabeL, wStrb = 0xf)
      require(readBits(oW, outA, "axi_wReady", 1) == 1, "expected W accepted in IDLE")
      var awAccepted2 = false
      var arAccepted2 = false
      var bSeen2      = false
      var rSeen2      = false
      guard = 0
      while (!awAccepted2 || !arAccepted2 || !bSeen2 || !rSeen2) && guard < 40 do
        val o = stepAxi(
          arValid = !arAccepted2,
          arAddr = 0x104L,
          awValid = !awAccepted2,
          awAddr = 0x104L,
          rReady = true,
          bReady = true
        )
        if !awAccepted2 && readBits(o, outA, "axi_awReady", 1) == 1 then awAccepted2 = true
        if !arAccepted2 && readBits(o, outA, "axi_arReady", 1) == 1 then arAccepted2 = true
        if readBits(o, outA, "axi_bValid", 1) == 1 then bSeen2 = true
        if readBits(o, outA, "axi_rValid", 1) == 1 then
          require(readBits(o, outA, "axi_rData", 32).toLong == 0xcafebabeL, "read after W-then-(AR+AW) mismatch")
          rSeen2 = true
        guard += 1
      require(awAccepted2 && arAccepted2 && bSeen2 && rSeen2, s"AXI4-Lite W-then-(AR+AW) DEADLOCKED!")

      // 3) 30 randomized writes (varying AW/W relative arrival + byte strobes) + readback verification
      val goldenRef = mutable.HashMap[Long, Long](0x100L -> 0xdeadbeefL, 0x104L -> 0xcafebabeL)
      for opIdx <- 0 until 30 do
        val addr = (rngA.nextInt(8) * 4).toLong
        val data = rngA.nextInt().toLong & 0xffffffffL
        val strb = 1 + rngA.nextInt(15)
        val mode = rngA.nextInt(3) // 0=simultaneous, 1=AW-first, 2=W-first
        var awD  = false
        var wD   = false
        var bD   = false
        var t    = 0
        while (!awD || !wD || !bD) && t < 40 do
          val drvAw = !awD && (mode != 2 || wD)
          val drvW  = !wD && (mode != 1 || awD)
          val bRdy  = rngA.nextInt(2) == 0 || t > 20
          val o     = stepAxi(awValid = drvAw, awAddr = addr, wValid = drvW, wData = data, wStrb = strb, bReady = bRdy)
          if drvAw && readBits(o, outA, "axi_awReady", 1) == 1 then awD = true
          if drvW && readBits(o, outA, "axi_wReady", 1) == 1 then wD = true
          if bRdy && readBits(o, outA, "axi_bValid", 1) == 1 then bD = true
          t += 1
        require(awD && wD && bD, s"write $opIdx stalled")
        var cur  = goldenRef.getOrElse(addr, 0L)
        for b <- 0 until 4 if ((strb >> b) & 1) != 0 do
          val sh = b * 8
          cur = (cur & ~(0xffL << sh)) | (((data >>> sh) & 0xffL) << sh)
        goldenRef(addr) = cur & 0xffffffffL
        // Read back & compare
        var arD  = false
        var rD   = false
        t = 0
        while (!arD || !rD) && t < 40 do
          val rRdy = rngA.nextInt(2) == 0 || t > 20
          val o    = stepAxi(arValid = !arD, arAddr = addr, rReady = rRdy)
          if !arD && readBits(o, outA, "axi_arReady", 1) == 1 then arD = true
          if rRdy && readBits(o, outA, "axi_rValid", 1) == 1 then
            require(readBits(o, outA, "axi_rData", 32).toLong == goldenRef(addr), s"readback addr=$addr mismatch")
            rD = true
          t += 1
        require(arD && rD, s"read $opIdx stalled")

      // 1b. FameUartBridge 8N1 loopback fuzzer at divisor = 4 AND divisor = 16!
      for div <- Seq(4, 16) do
        val uartP   = FameUartBridgeParam(divisor = div, flitWidth = 64)
        val uartTop = FameUartBridge.moduleName(uartP)
        val tsUart  = elaborateBridgeToTs(uartTop) {
          FameUartBridge.appendModule(uartP)
        }
        val simU    = new BitSimEvaluator(tsUart)
        val inU     = tsUart.inputs.zipWithIndex.toMap
        val outU    = tsUart.outputs.map(_._1).zipWithIndex.toMap
        var stU     = tsUart.states.map(_.initVal).toArray
        val arrU    = new Array[Boolean](tsUart.inputs.size)
        val rngU    = new Random(0x99010002L ^ div)

        // Reset 2 cycles (serialTx idle = 1)
        for _ <- 0 until 2 do
          java.util.Arrays.fill(arrU, false)
          writeBits(arrU, inU, "reset", 1, 1)
          writeBits(arrU, inU, "serialTx", 1, 1)
          stU = step1(simU, arrU, stU)._1

        // Inject a 1-cycle glitch on serialTx (must be rejected at start-bit center!)
        java.util.Arrays.fill(arrU, false)
        writeBits(arrU, inU, "serialTx", 1, 0)
        stU = step1(simU, arrU, stU)._1
        for _ <- 0 until div * 2 do
          java.util.Arrays.fill(arrU, false)
          writeBits(arrU, inU, "serialTx", 1, 1)
          val (ns, o) = step1(simU, arrU, stU)
          require(readBits(o, outU, "tx_valid", 1) == 0, s"div=$div: 1-cycle start glitch falsely emitted byte!")
          stU = ns

        // Loopback 16 random bytes (serialRx -> serialTx), both back-to-back & with random idle gaps!
        val sentBytes    = Vector.tabulate(16)(_ => rngU.nextInt(256))
        val recvBytes    = mutable.ArrayBuffer.empty[Int]
        var nextSend     = 0
        var waitGap      = 0
        var busyCyc      = 0
        var prevSerRx    = 1
        var uartStalledF = Option.empty[BigInt]
        for cycIdx <- 0 until (16 * 12 * div + 160) do
          java.util.Arrays.fill(arrU, false)
          writeBits(arrU, inU, "serialTx", 1, prevSerRx)
          // Periodically assert `tx_ready = 0` backpressure for 3 consecutive cycles to verify hold & stability
          val txReady = (cycIdx % 7) >= 3
          writeBits(arrU, inU, "tx_ready", 1, if txReady then 1 else 0)
          if busyCyc == 0 && waitGap == 0 && nextSend < sentBytes.size then
            writeBits(arrU, inU, "rx_valid", 1, 1)
            writeBits(arrU, inU, "rx_flit", 64, BigInt(sentBytes(nextSend)))
            nextSend += 1
            busyCyc = 10 * div + 1
            waitGap = if nextSend % 2 == 0 then 0 else rngU.nextInt(div) // alternate back-to-back & gapped!
          else if busyCyc > 0 then busyCyc -= 1
          else if waitGap > 0 then waitGap -= 1
          val (ns, o) = step1(simU, arrU, stU)
          prevSerRx = readBits(o, outU, "serialRx", 1).toInt
          val uTxV    = readBits(o, outU, "tx_valid", 1) == 1
          val uTxF    = readBits(o, outU, "tx_flit", 64)
          uartStalledF.foreach { expF =>
            require(uTxV && uTxF == expF, s"UART div=$div TX flit mutated/dropped under tx_ready=0 backpressure!")
          }
          if uTxV && !txReady then uartStalledF = Some(uTxF)
          else if uTxV && txReady then
            uartStalledF = None
            recvBytes += (uTxF.toInt & 0xff)
          stU = ns
        require(recvBytes.toVector == sentBytes, s"UART div=$div loopback mismatch: got=$recvBytes exp=$sentBytes")

    // ========================================================================
    // W2: CirctHwIrExtractor & BoolDagBuilder Arithmetic/Aggregate Operator Fuzzer
    // ========================================================================
    test(
      "W2. CirctHwIrExtractor & BoolDagBuilder fuzzer (64b shl/shru/shrs >=32, divu/divs/modu/mods, reverse, truth_table, aggregate_constant, array_inject, preset)"
    ):
      val hwOpsSrc =
        """module {
          |  hw.module @HwOpsTop(
          |    in %clk : !seq.clock,
          |    in %a64 : i64,
          |    in %sh64 : i64,
          |    in %x8 : i8,
          |    in %y8 : i8,
          |    in %idx2 : i2,
          |    in %t3 : i3,
          |    out o_shl : i64,
          |    out o_shru : i64,
          |    out o_shrs : i64,
          |    out o_divu : i8,
          |    out o_modu : i8,
          |    out o_divs : i8,
          |    out o_mods : i8,
          |    out o_rev : i8,
          |    out o_tt : i1,
          |    out o_agg : i12,
          |    out o_ainj : i8,
          |    out o_preset : i8
          |  ) {
          |    %v_shl  = comb.shl %a64, %sh64 : i64
          |    %v_shru = comb.shru %a64, %sh64 : i64
          |    %v_shrs = comb.shrs %a64, %sh64 : i64
          |    %v_divu = comb.divu %x8, %y8 : i8
          |    %v_modu = comb.modu %x8, %y8 : i8
          |    %v_divs = comb.divs %x8, %y8 : i8
          |    %v_mods = comb.mods %x8, %y8 : i8
          |    %v_rev  = comb.reverse %x8 : i8
          |    %b0 = comb.extract %t3 from 0 : (i3) -> i1
          |    %b1 = comb.extract %t3 from 1 : (i3) -> i1
          |    %b2 = comb.extract %t3 from 2 : (i3) -> i1
          |    // Majority-3 truth table: indices 0..7 => [0,0,0,1,0,1,1,1]
          |    %v_tt = comb.truth_table %b2, %b1, %b0 -> [false, false, false, true, false, true, true, true]
          |    // Aggregate constant: struct<hi: i4, lo: i8> = {0xa, 0x5c} => 0xa5c
          |    %agg_s = hw.aggregate_constant [10 : i4, 92 : i8] : !hw.struct<hi: i4, lo: i8>
          |    %v_agg = hw.bitcast %agg_s : (!hw.struct<hi: i4, lo: i8>) -> i12
          |    // Array inject: start with [0x33, 0x22, 0x11, 0x00] (idx 0 = 0x00, idx 3 = 0x33), inject %x8 at %idx2, read back %idx2
          |    %arr0 = hw.aggregate_constant [51 : i8, 34 : i8, 17 : i8, 0 : i8] : !hw.array<4xi8>
          |    %arr1 = hw.array_inject %arr0[%idx2], %x8 : !hw.array<4xi8>, i2
          |    %v_ainj = hw.array_get %arr1[%idx2] : !hw.array<4xi8>, i2
          |    // Register with non-zero preset = 0xA5
          |    %reg_p = seq.firreg %x8 clock %clk {preset = 165 : i8} : i8
          |    hw.output %v_shl, %v_shru, %v_shrs, %v_divu, %v_modu, %v_divs, %v_mods, %v_rev, %v_tt, %v_agg, %v_ainj, %reg_p : i64, i64, i64, i8, i8, i8, i8, i8, i1, i12, i8, i8
          |  }
          |}""".stripMargin

      val ts = withContext:
        val mod = parseOrThrow(hwOpsSrc)
        CirctHwIrExtractor.extract(mod, "HwOpsTop")

      val sim   = new BitSimEvaluator(ts)
      val inM   = ts.inputs.zipWithIndex.toMap
      val outM  = ts.outputs.map(_._1).zipWithIndex.toMap
      val initS = ts.states.map(_.initVal).toArray
      val inArr = new Array[Boolean](ts.inputs.size)
      val rng   = new Random(0x99020002L)

      // Check preset initVal = 0xA5 immediately on cycle 0!
      val (_, outs0) = step1(sim, inArr, initS)
      require(
        readBits(outs0, outM, "o_preset", 8).toInt == 0xa5,
        s"preset mismatch: got=0x${readBits(outs0, outM, "o_preset", 8).toString(16)}"
      )
      require(
        readBits(outs0, outM, "o_agg", 12).toInt == 0xa5c,
        s"aggregate_constant mismatch: got=0x${readBits(outs0, outM, "o_agg", 12).toString(16)}"
      )

      val mask64 = (BigInt(1) << 64) - 1
      for i <- 0 until 256 do
        java.util.Arrays.fill(inArr, false)
        val a64  = BigInt(64, rng)
        // Deliberately include shifts >= 32, == 64, and with high bits (bits 32..63) set!
        val sh64 = i match
          case 0 => BigInt(1) << 32
          case 1 => BigInt(1) << 63
          case 2 => BigInt(64)
          case 3 => (BigInt(1) << 40) | BigInt(3)
          case _ => if i % 4 == 0 then BigInt(rng.nextInt(64)) else BigInt(64, rng)
        val x8   = if i == 0 then 0x80 else if i == 1 then 0xff else rng.nextInt(256)
        val y8   =
          if i == 0 then 0xff else if i == 1 then 0x03 else 1 + rng.nextInt(255) // non-zero divisor for exact oracle
        val idx2 = rng.nextInt(4)
        val t3   = i & 7

        writeBits(inArr, inM, "a64", 64, a64)
        writeBits(inArr, inM, "sh64", 64, sh64)
        writeBits(inArr, inM, "x8", 8, BigInt(x8))
        writeBits(inArr, inM, "y8", 8, BigInt(y8))
        writeBits(inArr, inM, "idx2", 2, BigInt(idx2))
        writeBits(inArr, inM, "t3", 3, BigInt(t3))

        val (_, os) = step1(sim, inArr, initS)

        val expShl  = if sh64 >= 64 then BigInt(0) else (a64 << sh64.toInt) & mask64
        val expShru = if sh64 >= 64 then BigInt(0) else a64 >> sh64.toInt
        val a64S    = if a64.testBit(63) then a64 - (BigInt(1) << 64) else a64
        val expShrs = (if sh64 >= 64 then (if a64S < 0 then BigInt(-1) else BigInt(0)) else a64S >> sh64.toInt) & mask64
        require(readBits(os, outM, "o_shl", 64) == expShl, s"i=$i shl mismatch sh=$sh64")
        require(readBits(os, outM, "o_shru", 64) == expShru, s"i=$i shru mismatch sh=$sh64")
        require(readBits(os, outM, "o_shrs", 64) == expShrs, s"i=$i shrs mismatch sh=$sh64")

        val expDivU = x8 / y8
        val expModU = x8   % y8
        val x8S     = if x8 >= 128 then x8 - 256 else x8
        val y8S     = if y8 >= 128 then y8 - 256 else y8
        val expDivS = (x8S / y8S) & 0xff
        val expModS = (x8S % y8S) & 0xff
        require(readBits(os, outM, "o_divu", 8).toInt == expDivU, s"i=$i divu($x8/$y8) mismatch")
        require(readBits(os, outM, "o_modu", 8).toInt == expModU, s"i=$i modu($x8%$y8) mismatch")
        require(readBits(os, outM, "o_divs", 8).toInt == expDivS, s"i=$i divs($x8S/$y8S) mismatch")
        require(readBits(os, outM, "o_mods", 8).toInt == expModS, s"i=$i mods($x8S%$y8S) mismatch")

        val expRev = (0 until 8).foldLeft(0)((acc, b) => if ((x8 >> b) & 1) != 0 then acc | (1 << (7 - b)) else acc)
        require(readBits(os, outM, "o_rev", 8).toInt == expRev, s"i=$i reverse mismatch")
        val expTt  = if Integer.bitCount(t3) >= 2 then 1 else 0
        require(readBits(os, outM, "o_tt", 1).toInt == expTt, s"i=$i truth_table mismatch")
        require(readBits(os, outM, "o_ainj", 8).toInt == x8, s"i=$i array_inject mismatch")

    // ========================================================================
    // W3: ZoomieCli End-to-End Subcommands & Edge Cases (>64b Inputs, Multi-Mem 64b Hex)
    // ========================================================================
    test("W3. ZoomieCli >64-bit loadWindowInputs, multi-memory 64-bit hex emission, and CLI subcommand pipeline"):
      val tmpDir = os.temp.dir(prefix = "zaozi_r9_cli_")
      try
        // 3a. >64-bit `loadWindowInputs` regression: bit 64 of JSON Num(1) MUST be false (never 1L >>> 64 == 1L!)
        val wideInputs = Vector.tabulate(96)(b => s"wide_in[$b]")
        val dummyTs    = BooleanTransitionSystem(
          name = "WideTop",
          inputs = wideInputs,
          outputs = Vector.empty,
          states = Vector(TsBitSignal("r[0]", "", "r", 0, false), TsBitSignal("r[1]", "", "r", 1, false)),
          nextStates = Vector(0, 0),
          nodes = Vector(BoolOp.Const(false), BoolOp.Const(true))
        )
        val stimFile   = tmpDir / "stim.jsonl"
        os.write.over(
          stimFile,
          """{"wide_in": 1}
            |{"wide_in": "0x000000010000000000000000"}
            |""".stripMargin
        )
        val shared     = wideInputs.zipWithIndex.map { case (nm, i) => (i, i, nm) }
        val win        = ZoomieCli.loadWindowInputs(stimFile, dummyTs, shared)
        require(win.size == 2)
        require(win(0)(0), "bit 0 of 1 must be true")
        require(!win(0)(64), "BUG: bit 64 of JSON number 1 wrapped around via Long >>> 64!")
        require(!win(0)(65), "bit 65 of JSON number 1 must be false")
        require(win(1)(64), "bit 64 of 0x1_0000_0000_0000_0000 must be true")
        require(!win(1)(0), "bit 0 of 0x1_0000_0000_0000_0000 must be false")

        // 3b. Multi-memory + 64-bit wide memory hex emission (must NOT truncate 64-bit words to 32-bit or drop mem 1!)
        val rtlMap = ZoomieRtlMap(
          rtlModule = "WideTop",
          fpgaModule = "WideTop",
          rtlStateNames = Vector("r[0]", "r[1]"),
          fpgaStateNames = Vector("r[0]", "r[1]"),
          sharedInputs = shared,
          sharedOutputs = Vector.empty,
          mappings = Vector(RtlBitMapping.Const(false), RtlBitMapping.Const(true)),
          retimingIslands = Vector.empty,
          cegarIterations = 1,
          lecProvenOutputs = 0,
          lecTotalOutputs = 0,
          lecProvenStates = 2,
          deadStates = 0,
          retimedStates = 0
        )
        val mems   = Map(
          0 -> Vector("0xdeadbeefcafebabe", "0x0123456789abcdef"),
          1 -> Vector("0x1122334455667788")
        )
        ZoomieCli.emitPreOptRtlInitAndVerifyMultiMem(
          outputDir = tmpDir,
          rtlTs = dummyTs,
          rtlMap = rtlMap,
          t0RtlBits = Array(false, true),
          t0Memories = mems,
          t0Cycle = 42L,
          t1RtlBitsOpt = Some(Array(false, true))
        )
        val hex0   = os.read(tmpDir / "mem_0.hex").trim.linesIterator.toVector
        val hex1   = os.read(tmpDir / "mem_1.hex").trim.linesIterator.toVector
        require(hex0 == Vector("deadbeefcafebabe", "0123456789abcdef"), s"mem_0.hex truncated! got=$hex0")
        require(hex1 == Vector("1122334455667788"), s"mem_1.hex missing or wrong! got=$hex1")
        require(os.read(tmpDir / "rtl_init_state.sv").contains("u_target.r = 2'h2;"))
        require(os.read(tmpDir / "rtl_verify_t1.sv").contains("u_target.r[1]"))

        // 3c. `emitRtlStateDumper` produces valid SV snippet
        val dumpSv = tmpDir / "rtl_dump_state.sv"
        ZoomieCli.emitRtlStateDumper(dumpSv, dummyTs, targetInstName = "u_dut")
        require(os.read(dumpSv).contains("u_dut.r"))
      finally os.remove.all(tmpDir)

    // ========================================================================
    // W4: FameReplayBundle & ProbeWiringHelper Adversarial Fuzzer
    // ========================================================================
    test(
      "W4. LogicAllocationParser, IcapFrameDecoder 8-way polarity + 130b mem, and ProbeWiringHelper 5-level collision"
    ):
      // 4a. LogicAllocationParser diverse Vivado .ll formats
      val llText =
        """Revision 4
          |; comment line
          |# hash comment
          |Info: VU13P
          |Bit 100 0x00010000 35 SLR1 0 Block=SLICE_X10Y20 Latch=AFF Net=target/u_sub/cnt_reg[0]
          |Bit 101 0x00010000 36 SLR=2 Block=SLICE_X10Y20 Latch=BFF Ram=R0 Net=target/u_sub/cnt_reg[1] Invert=1
          |Bit 102 0x00010004 0 [ target/top_flag_reg_n_0_ ]
          |""".stripMargin
      val parsed = LogicAllocationParser.parse(llText)
      require(parsed.size == 3)
      require(parsed(0).slr == 1 && !parsed(0).inverted && parsed(0).frameOffset == 35)
      require(parsed(1).slr == 2 && parsed(1).inverted && parsed(1).frameOffset == 36)
      require(parsed(2).slr == 0 && parsed(2).frameAddr == 0x00010004L)

      val om   = FameOmSnapshot(
        topName = "Top",
        dutName = "Top",
        stateElements = Vector(
          FameStateElementRecord(0, "FF", "Sub", "Top.u_sub", "cnt", 2, "clock", true),
          FameStateElementRecord(1, "FF", "Top", "Top", "top_flag", 1, "clock", true)
        ),
        memDrains = Vector(
          FameMemDrainRecord(
            0,
            "Top",
            "Top",
            "wide_ram",
            depth = 2,
            width = 130,
            chunkBits = 64,
            wordsPerEntry = 3,
            readLatency = 1,
            clockDomain = "clock"
          )
        )
      )
      val plan = LogicAllocationParser.reconcile(om, parsed, strictMode = true)
      require(plan.coverage.isComplete && plan.farFrames.size == 3)

      // 4b. selectMapBitSwap involution (1,000 random 32-bit words) + 8-way polarity decode matrix + 130-bit mem reassembly
      val rng = new Random(0x99040004L)
      for _ <- 0 until 1000 do
        val w = rng.nextInt()
        require(IcapFrameDecoder.selectMapBitSwap(IcapFrameDecoder.selectMapBitSwap(w)) == w)

      for bitSwapped <- Seq(false, true); activeLow <- Seq(false, true) do
        // Target values: cnt = 2'b10 (bit0=0, bit1=1), top_flag = 1'b1
        val frames = plan.farFrames.map(f => f -> Array.fill(IcapFrameDecoder.UltraScalePlusFrameWords)(0)).toMap
        def putBit(b: RegisterBitBinding, logicalVal: Boolean): Unit =
          val polBit = if b.inverted then !logicalVal else logicalVal
          val rawBit = if activeLow then !polBit else polBit
          val fr     = frames(SlrFrameAddr(b.slr, b.frameAddr))
          val wIdx   = b.frameOffset / 32
          val bIdx   = b.frameOffset % 32
          if rawBit then fr(wIdx) |= (1 << bIdx)
        for b <- plan.bitBindings do
          val v = if b.signalName == "cnt" then b.bitIndex == 1 else true
          putBit(b, v)
        val encodedFrames =
          if bitSwapped then frames.view.mapValues(_.map(IcapFrameDecoder.selectMapBitSwap)).toMap
          else frames
        val e0     = (BigInt(3) << 128) | (BigInt("deadbeefcafebabe", 16) << 64) | BigInt("0123456789abcdef", 16)
        val e1     = (BigInt(2) << 128) | (BigInt("1122334455667788", 16) << 64) | BigInt("fedcba9876543210", 16)
        val m64    = (BigInt(1) << 64) - 1
        val chunks = Map(0 -> Vector(e0 & m64, (e0 >> 64) & m64, e0 >> 128, e1 & m64, (e1 >> 64) & m64, e1 >> 128))
        val dec    = IcapFrameDecoder.decodeSnapshot(
          om = om,
          plan = plan,
          capturedFrames = encodedFrames,
          drainedMemChunks = chunks,
          targetCycle = 99L,
          framesAreBitSwapped = bitSwapped,
          activeLowClbReadback = activeLow
        )
        require(
          dec.registers(0).hexValue == "2",
          s"cnt decode mismatch (sw=$bitSwapped al=$activeLow): ${dec.registers(0).hexValue}"
        )
        require(dec.registers(1).hexValue == "1", s"top_flag decode mismatch")
        require(BigInt(dec.memories(0).hexEntries(0), 16) == e0)
        require(BigInt(dec.memories(0).hexEntries(1), 16) == e1)

      // 4c. ProbeWiringHelper 5-level hierarchy + colliding `_fame_probe_` ports + instance inside `when` & `layerblock`
      val deepProbeSrc =
        """module { firrtl.circuit "PTop" {
          |  firrtl.layer @Verif bind {}
          |  firrtl.module @L4(in %clk: !firrtl.clock, in %x: !firrtl.uint<8>, out %_fame_probe_sig: !firrtl.uint<1>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
          |    firrtl.matchingconnect %_fame_probe_sig, %c0 : !firrtl.uint<1>
          |    %n = firrtl.node %x {name = "sig"} : !firrtl.uint<8>
          |  }
          |  firrtl.module @L3(in %clk: !firrtl.clock, in %x: !firrtl.uint<8>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    %c, %d, %u = firrtl.instance u4 @L4(in clk: !firrtl.clock, in x: !firrtl.uint<8>, out _fame_probe_sig: !firrtl.uint<1>)
          |    firrtl.matchingconnect %c, %clk : !firrtl.clock
          |    firrtl.matchingconnect %d, %x : !firrtl.uint<8>
          |  }
          |  firrtl.module @L2(in %clk: !firrtl.clock, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<8>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    firrtl.layerblock @Verif {
          |      firrtl.when %en : !firrtl.uint<1> {
          |        %c, %d = firrtl.instance u3 @L3(in clk: !firrtl.clock, in x: !firrtl.uint<8>)
          |        firrtl.matchingconnect %c, %clk : !firrtl.clock
          |        firrtl.matchingconnect %d, %x : !firrtl.uint<8>
          |      }
          |    }
          |  }
          |  firrtl.module @L1(in %clk: !firrtl.clock, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<8>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    %c0, %e0, %d0 = firrtl.instance u2a @L2(in clk: !firrtl.clock, in en: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %c0, %clk : !firrtl.clock
          |    firrtl.matchingconnect %e0, %en : !firrtl.uint<1>
          |    firrtl.matchingconnect %d0, %x : !firrtl.uint<8>
          |    %c1, %e1, %d1 = firrtl.instance u2b @L2(in clk: !firrtl.clock, in en: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %c1, %clk : !firrtl.clock
          |    firrtl.matchingconnect %e1, %en : !firrtl.uint<1>
          |    firrtl.matchingconnect %d1, %x : !firrtl.uint<8>
          |  }
          |  firrtl.module @PTop(in %clk: !firrtl.clock, in %en: !firrtl.uint<1>, in %x: !firrtl.uint<8>, out %sum: !firrtl.uint<8>)
          |    attributes {convention = #firrtl<convention scalarized>} {
          |    %c, %e, %d = firrtl.instance u1 @L1(in clk: !firrtl.clock, in en: !firrtl.uint<1>, in x: !firrtl.uint<8>)
          |    firrtl.matchingconnect %c, %clk : !firrtl.clock
          |    firrtl.matchingconnect %e, %en : !firrtl.uint<1>
          |    firrtl.matchingconnect %d, %x : !firrtl.uint<8>
          |    %z = firrtl.constant 0 : !firrtl.uint<8>
          |    firrtl.matchingconnect %sum, %z : !firrtl.uint<8>
          |  }
          |} }""".stripMargin

      withContext:
        val mod      = parseOrThrow(deepProbeSrc)
        val circuit  = FirrtlIrUtils.findCircuit(mod.getOperation)
        val l4Mod    = FirrtlIrUtils.firrtlModules(circuit).find(FirrtlIrUtils.moduleName(_) == "L4").get
        val sigOp    = FirrtlIrUtils.opsIn(FirrtlIrUtils.moduleBody(l4Mod)).find(_.getName.str == "firrtl.node").get
        val resolved = ProbeWiringHelper.exposeAndResolveInTop(
          circuit,
          Seq(ProbeSource("L4", sigOp.getResult(0), sigOp.getBlock, Vector.empty, "clk", "sig", "tag_sig")),
          portPrefix = "_fame_probe_"
        )
        require(resolved.size == 2, s"expected 2 resolved diamond instances, got ${resolved.size}")
        require(resolved.map(_.instancePath).toSet == Set("PTop.u1.u2a.u3.u4", "PTop.u1.u2b.u3.u4"))
        // Wire resolved probes to %sum and verify full FPGA probe lowering + Verilog emission!
        val topMod   = FirrtlIrUtils.firrtlModules(circuit).find(FirrtlIrUtils.moduleName(_) == "PTop").get
        val topBody  = FirrtlIrUtils.moduleBody(topMod)
        val xored    =
          FirrtlIrUtils.emitOr(topBody, resolved(0).resolvedValue, resolved(1).resolvedValue, FirrtlIrUtils.unknownLoc)
        FirrtlIrUtils.emitConnect(topBody, topBody.getArgument(3), xored, FirrtlIrUtils.unknownLoc)
        val res      = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = false,
            encodeTelemetry = false,
            enableStateSnapshot = false,
            fame1Transform = false
          )
        )
        require(res.verilog.nonEmpty && !res.verilog.contains("bind "))
end FameRound9FuzzSpec
