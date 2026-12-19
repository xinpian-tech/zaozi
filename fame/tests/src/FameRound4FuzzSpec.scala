// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame

import scala.collection.mutable
import scala.util.Random

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, InstanceGraph}
import me.jiuyang.zaozi.fame.passes.*
import me.jiuyang.zaozi.fame.snapshot.*

import org.llvm.circt.scalalib.capi.dialect.emit.given_DialectApi as emitDialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{given_DialectApi as firrtlDialectApi, FirrtlDirection, given}
import org.llvm.circt.scalalib.capi.dialect.hw.given_DialectApi as hwDialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi as ltlDialectApi
import org.llvm.circt.scalalib.capi.dialect.om.given_DialectApi as omDialectApi
import org.llvm.circt.scalalib.capi.dialect.sv.given_DialectApi as svDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi as verifDialectApi
import org.llvm.circt.scalalib.capi.firtool.{FirtoolApi, given}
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
import upickle.default.read
import utest.{eventually as _, *}

import java.lang.foreign.Arena

/** Round-4 pure-Scala adversarial differential & invariant fuzz suite targeting:
  *   - R1: Unbounded LTL/SERE + `disable iff` 16-tick differential fuzzer (weak `until`, guarded/unguarded `always`,
  *     unbounded NFA antecedents `##[d:$]`, `[*1:$]`, `[->base]`, `[=base]`, `throughout`, `Cover(eventually)`, and
  *     opt-in `boundedLivenessCycles` watchdogs) vs independent Scala reference oracle + `cse,canonicalize` invariance;
  *   - R2: `Fame1TransformPass` combinational-read `firrtl.mem` (`readLatency = 0`) + bidirectional `Bundle`
  *     cross-source `ccDeps` + `subaccess` stall-invariance fuzzer + cyclic cross-source zero-mutation preflight;
  *   - R3: `TelemetryEncoderPass` exotic `printf` argument types (`SInt`, mixed `SInt`/`UInt`, 0-arg, `Bundle`) +
  *     `GoldenGatePipeline.lowerProbesForFpga` aggregate probes (`!firrtl.probe<bundle<...>>`,
  *     `!firrtl.probe<vector<...>>`);
  *   - R4: `ZoomieRtlAligner` random synthesized netlist fuzzer (30 random multi-FF circuits with random polarity
  *     inversion, constant folding, fanout replication, and 1-hot FSM re-encoding -> Z3 LEC + bit-exact state
  *     recovery).
  */
object FameRound4FuzzSpec extends TestSuite:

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
      throw new IllegalArgumentException(s"Failed to parse MLIR FIRRTL:\n$src")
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
      require(pm.preprocessTransforms(opts).succeeded, "firtool preprocessTransforms failed")
      require(pm.chirrtlToLowFIRRTL(opts).succeeded, "firtool chirrtlToLowFIRRTL failed")
      require(pm.lowFIRRTLToHW(opts, "r4fuzz.fir").succeeded, "firtool lowFIRRTLToHW failed")
      if pm.runOnOp(mod.getOperation).failed then
        throw new IllegalStateException("lowerToTs FIRRTL->HW lowering failed")
    finally
      pm.destroy()
      opts.destroy
    CirctHwIrExtractor.extract(mod, topName)

  private def exposeAllMonitorOutputs(
    circuit: Operation,
    topName: String
  )(
    using Arena,
    Context
  ): Vector[(String, LtlSynthesisPass.LtlMonitorOutputDesc)] =
    val graph   = InstanceGraph.build(circuit)
    val topOp   = graph.moduleByName(topName)
    val topBody = FirrtlIrUtils.moduleBody(topOp)
    val loc     = FirrtlIrUtils.unknownLoc
    val exposed = mutable.ArrayBuffer.empty[(String, LtlSynthesisPass.LtlMonitorOutputDesc)]
    for instOp <- graph.instancesIn(topOp) do
      val attr = instOp.getDiscardableAttributeByName(LtlSynthesisPass.AttrLtlMonitorOutputs)
      if !attr.isNull && attr.isString then
        val descs  = read[Vector[LtlSynthesisPass.LtlMonitorOutputDesc]](attr.stringAttrGetValue)
        val iPorts = FirrtlIrUtils.readInstancePorts(instOp).map(p => p.name -> p.index).toMap
        for d <- descs do
          iPorts.get(d.portName).foreach { idx =>
            val pName = s"obs_${d.eventId}"
            val arg   = FirrtlIrUtils.appendPortToModule(topOp, pName, 1.getUInt, FirrtlDirection.Out, loc)
            FirrtlIrUtils.emitConnect(topBody, arg, instOp.getResult(idx.toLong), loc)
            exposed += ((pName, d))
          }
    exposed.toVector

  val tests = Tests:

    // ========================================================================
    // R1: Unbounded LTL/SERE + disable iff 16-Tick Differential Fuzzer
    // ========================================================================
    test(
      "R1. Unbounded LTL/SERE + disable iff 16-Tick Differential Fuzzer (until/always/NFA/throughout/Cover(eventually)/watchdogs)"
    ):
      // Part 1: Exact unbounded safety & cover monitors with `disable iff (dis)` (via `fame.disable_iff_port`)
      val unbSrc =
        """module { firrtl.circuit "UnbFuzzTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @UnbFuzzTop(
          |    in %clock: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %en: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>,
          |    in %d: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ad = "firrtl.int.ltl.clocked_atom"(%d, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %a0 = "firrtl.int.ltl.clocked_atom"(%c0, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |
          |    // 1. Weak until: `a until b`
          |    %u1 = "firrtl.int.ltl.clocked_until"(%aa, %clock, %ab) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %u1 {label = "u_weak"} : !firrtl.uint<1>
          |
          |    // 2. Guarded `a |-> always(b)` (`always(b)` == `b until 0`)
          |    %alw_b = "firrtl.int.ltl.clocked_until"(%ab, %clock, %a0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %imp_alw = "firrtl.int.ltl.implication"(%aa, %alw_b) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_alw {label = "a_imp_alw_b"} : !firrtl.uint<1>
          |
          |    // 3. Unguarded `always(a ##[1:2] b)` (killOlderOnEvent = true)
          |    %db12 = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 1 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %seq_ab = "firrtl.int.ltl.concat"(%aa, %db12) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %wrap_ab = "firrtl.int.ltl.clocked_repeat"(%seq_ab, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %alw_ab = "firrtl.int.ltl.clocked_until"(%wrap_ab, %clock, %a0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %alw_ab {label = "alw_seq_ab"} : !firrtl.uint<1>
          |
          |    // 4. Unbounded goto antecedent: `a[->2] |-> b`
          |    %g2 = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %imp_g2 = "firrtl.int.ltl.implication"(%g2, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_g2 {label = "goto2_imp_b"} : !firrtl.uint<1>
          |
          |    // 5. Unbounded throughout + goto antecedent: `(c throughout a[->2]) |-> b`
          |    %c_star = "firrtl.int.ltl.clocked_repeat"(%c, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %thr_g2 = "firrtl.int.ltl.intersect"(%c_star, %g2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %imp_tg2 = "firrtl.int.ltl.implication"(%thr_g2, %ab) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_tg2 {label = "thr_goto2_imp_b"} : !firrtl.uint<1>
          |
          |    // 6. Unbounded single-endpoint concat+delay+goto antecedent with throughout: `(c throughout (a ##1 b[->2])) |-> d`
          |    %bg2_u = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %d1_bg2 = "firrtl.int.ltl.clocked_delay"(%bg2_u, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %a_bg2 = "firrtl.int.ltl.concat"(%aa, %d1_bg2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %thr_abg2 = "firrtl.int.ltl.intersect"(%c_star, %a_bg2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %imp_tabg2 = "firrtl.int.ltl.implication"(%thr_abg2, %ad) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_tabg2 {label = "thr_abg2_imp_d"} : !firrtl.uint<1>
          |
          |    // 7. Unbounded consecutive repeat antecedent: `(a[*1:$] ##1 b) |-> c` (single-endpoint? No, a[*1:$] ##1 b is multi-endpoint -> use single-endpoint `a[->1] ##1 b |-> c`)
          |    %g1 = "firrtl.int.ltl.clocked_goto_repeat"(%a, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %db1 = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %g1_b = "firrtl.int.ltl.concat"(%g1, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %imp_g1b = "firrtl.int.ltl.implication"(%g1_b, %ac) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %imp_g1b {label = "g1_d1_b_imp_c"} : !firrtl.uint<1>
          |
          |    // 8. Unguarded `Cover(eventually(a ##1 b))`
          |    %ab1 = "firrtl.int.ltl.concat"(%aa, %db1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %wab1 = "firrtl.int.ltl.clocked_repeat"(%ab1, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ev_ab1 = "firrtl.int.ltl.clocked_eventually"(%wab1, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.int.verif.cover %ev_ab1 {label = "cov_ev_ab1"} : !firrtl.uint<1>
          |
          |    // 9. Guarded `when(en) { Cover(eventually(a)) }`
          |    %ev_a = "firrtl.int.ltl.clocked_eventually"(%aa, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    firrtl.when %en : !firrtl.uint<1> {
          |      firrtl.int.verif.cover %ev_a {label = "cov_en_ev_a"} : !firrtl.uint<1>
          |    }
          |
          |    // 10. Unbounded single-endpoint NFA Cover: `Cover(c throughout a[->2])`
          |    firrtl.int.verif.cover %thr_g2 {label = "cov_thr_g2"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      // Part 2: Opt-in `boundedLivenessCycles = Some(4)` watchdogs with `disable iff (dis)`
      val wdSrc =
        """module { firrtl.circuit "WdFuzzTop" attributes {fame.disable_iff_port = "dis"} {
          |  firrtl.module @WdFuzzTop(
          |    in %clock: !firrtl.clock,
          |    in %dis: !firrtl.uint<1>,
          |    in %a: !firrtl.uint<1>,
          |    in %b: !firrtl.uint<1>,
          |    in %c: !firrtl.uint<1>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    // 1. `a |-> eventually(b ##1 c)` with bound = 4
          |    %dc1 = "firrtl.int.ltl.clocked_delay"(%ac, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bc1 = "firrtl.int.ltl.concat"(%ab, %dc1) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %wbc1 = "firrtl.int.ltl.clocked_repeat"(%bc1, %clock) <{base = 1 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ev_bc = "firrtl.int.ltl.clocked_eventually"(%wbc1, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p1 = "firrtl.int.ltl.implication"(%aa, %ev_bc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p1 {label = "wd_ev_bc"} : !firrtl.uint<1>
          |    // 2. `a |-> ##[1:$] b` with bound = 4
          |    %dbu = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p2 = "firrtl.int.ltl.implication"(%aa, %dbu) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p2 {label = "wd_delu_b"} : !firrtl.uint<1>
          |    // 3. `a |-> b[->2]` with bound = 4
          |    %bg2 = "firrtl.int.ltl.clocked_goto_repeat"(%b, %clock) <{base = 2 : i64, edge = 0 : i32, more = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %p3 = "firrtl.int.ltl.implication"(%aa, %bg2) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %p3 {label = "wd_goto2_b"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      def compileUnb(src: String, top: String, opt: Boolean, bound: Option[Int]) = withContext:
        val mod     = parseOrThrow(src)
        if opt then runCseCanonicalize(mod)
        new LtlSynthesisPass(boundedLivenessCycles = bound).runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        val exposed = exposeAllMonitorOutputs(circuit, top)
        (lowerToTs(mod, top), exposed.map { case (pn, d) => d.label -> pn }.toMap)

      val (tsUR, lUR) = compileUnb(unbSrc, "UnbFuzzTop", false, None)
      val (tsUO, lUO) = compileUnb(unbSrc, "UnbFuzzTop", true, None)
      val simUR       = new BitSimEvaluator(tsUR)
      val simUO       = new BitSimEvaluator(tsUO)
      val iUR         = tsUR.inputs.zipWithIndex.toMap
      val iUO         = tsUO.inputs.zipWithIndex.toMap
      val oUR         = tsUR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val oUO         = tsUO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val aUR         = new Array[Long](tsUR.inputs.size)
      val aUO         = new Array[Long](tsUO.inputs.size)
      val uLabels     = lUR.keys.toVector.sorted

      val ticks = 16
      val rng   = new Random(0x011b011dL)

      // 8 packs x 64 lanes = 512 random 16-tick traces with sparse `disable iff` (~12% probability per tick)
      for pack <- 0 until 8 do
        // Make `dis` sparse (~12.5%) so multi-cycle unbounded sequences actually run across many cycles AND get aborted!
        val disVec = Array.fill(ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong())
        val enVec  = Array.fill(ticks)(rng.nextLong())
        val aVec   = Array.fill(ticks)(rng.nextLong())
        val bVec   = Array.fill(ticks)(rng.nextLong())
        val cVec   = Array.fill(ticks)(rng.nextLong())
        val dVec   = Array.fill(ticks)(rng.nextLong())

        var stR = new Array[Long](tsUR.states.size)
        var stO = new Array[Long](tsUO.states.size)
        val got = Array.fill(uLabels.size)(new Array[Long](ticks))

        for t <- 0 until ticks do
          java.util.Arrays.fill(aUR, 0L); java.util.Arrays.fill(aUO, 0L)
          for (nm, v) <-
              Seq("dis" -> disVec(t), "en" -> enVec(t), "a" -> aVec(t), "b" -> bVec(t), "c" -> cVec(t), "d" -> dVec(t))
          do
            iUR.get(s"$nm[0]").foreach(aUR(_) = v)
            iUO.get(s"$nm[0]").foreach(aUO(_) = v)
          val (nsR, resR) = simUR.step64(aUR, stR); stR = nsR
          val (nsO, resO) = simUO.step64(aUO, stO); stO = nsO
          for li <- uLabels.indices do
            val lbl = uLabels(li)
            val vR  = resR(oUR(lUR(lbl)))
            val vO  = resO(oUO(lUO(lbl)))
            if vR != vO then throw new java.lang.AssertionError(s"R1 cse/canon mismatch on $lbl pack=$pack t=$t")
            got(li)(t) = vR

        // Independent 16-tick reference oracle per lane!
        for lane <- 0 until 64 do
          def bit(arr:     Array[Long], t: Int): Boolean = ((arr(t) >>> lane) & 1L) != 0L
          def dis(t:       Int) = bit(disVec, t)
          def en(t:        Int) = bit(enVec, t)
          def a(t:         Int) = bit(aVec, t)
          def b(t:         Int) = bit(bVec, t)
          def c(t:         Int) = bit(cVec, t)
          def d(t:         Int) = bit(dVec, t)
          // Segment helper: no `dis(k)` for k in s..t
          def aliveSpan(s: Int, t:         Int): Boolean = (s to t).forall(k => !dis(k))

          def checkLbl(lbl: String, expFn: Int => Boolean): Unit =
            val li = uLabels.indexOf(lbl)
            for t <- 0 until ticks do
              val g = ((got(li)(t) >>> lane) & 1L) != 0L
              val e = expFn(t)
              if g != e then
                val traceStr = (0 until ticks)
                  .map(k =>
                    s"$k:${if dis(k) then "D" else ""}${if a(k) then "a" else ""}${
                        if b(k) then "b" else ""
                      }${if c(k) then "c" else ""}${if d(k) then "d" else ""}${if en(k) then "e" else ""}"
                  )
                  .mkString(" ")
                throw new java.lang.AssertionError(
                  s"R1 UNBOUNDED ORACLE MISMATCH lbl=$lbl pack=$pack lane=$lane t=$t got=$g exp=$e trace=[$traceStr]"
                )

          // 1. `u_weak`: `a until b` — fails at `t` iff some start `s <= t` stays alive in `s..t`, has `b == 0` in `s..t`,
          //    `a == 1` in `s..(t-1)`, and `a == 0` at `t`!
          checkLbl(
            "u_weak",
            t => (0 to t).exists(s => aliveSpan(s, t) && (s to t).forall(!b(_)) && (s until t).forall(a(_)) && !a(t))
          )

          // 2. `a_imp_alw_b`: `a |-> always(b)` — guarded 1-bit active FSM fails at `t` iff some `s <= t` has `a(s)`,
          //    alive in `s..t`, `b == 1` in `s..(t-1)`, and `b == 0` at `t`!
          checkLbl(
            "a_imp_alw_b",
            t => (0 to t).exists(s => a(s) && aliveSpan(s, t) && (s until t).forall(b(_)) && !b(t))
          )

          // 3. `alw_seq_ab`: unguarded `always(a ##[1:2] b)` with `killOlderOnEvent = true`!
          //    Under concurrent assertion semantics, top-level attempt `A_k` starts at every cycle `k` and checks
          //    `P(s)` for all `s >= k`: `A_t` fails at `t` iff `!a(t)`, and `A_{t-2}` fails at `t` iff alive in
          //    `(t-2)..t`, `a(t-2)` (didn't fail at t-2), `a(t-1)` (no younger fail at t-1), `!b(t-1)`, and `!b(t)`!
          checkLbl(
            "alw_seq_ab",
            t => !dis(t) && (!a(t) || (t >= 2 && aliveSpan(t - 2, t) && a(t - 2) && a(t - 1) && !b(t - 1) && !b(t)))
          )

          // 4. `goto2_imp_b`: `a[->2] |-> b` — antecedent matches at `t` iff aliveSpan(s,t), a(t), and exactly 2 `a`s in s..t
          def goto2End(t: Int): Boolean =
            (0 to t).exists(s => aliveSpan(s, t) && a(t) && (s to t).count(a(_)) == 2)
          checkLbl("goto2_imp_b", t => !dis(t) && goto2End(t) && !b(t))

          // 5. `thr_goto2_imp_b`: `(c throughout a[->2]) |-> b`
          def thrGoto2End(t: Int): Boolean =
            (0 to t).exists(s => aliveSpan(s, t) && (s to t).forall(c(_)) && a(t) && (s to t).count(a(_)) == 2)
          checkLbl("thr_goto2_imp_b", t => !dis(t) && thrGoto2End(t) && !b(t))

          // 6. `thr_abg2_imp_d`: `(c throughout (a ##1 b[->2])) |-> d`
          def thrAbg2End(t: Int): Boolean =
            (0 until t).exists(s =>
              aliveSpan(s, t) && (s to t).forall(c(_)) && a(s) && b(t) && ((s + 1) to t).count(b(_)) == 2
            )
          checkLbl("thr_abg2_imp_d", t => !dis(t) && thrAbg2End(t) && !d(t))

          // 7. `g1_d1_b_imp_c`: `(a[->1] ##1 b) |-> c`
          def g1d1bEnd(t: Int): Boolean =
            t >= 1 && (0 until t).exists(s => aliveSpan(s, t) && a(t - 1) && (s to (t - 1)).count(a(_)) == 1 && b(t))
          checkLbl("g1_d1_b_imp_c", t => !dis(t) && g1d1bEnd(t) && !c(t))

          // 8. `cov_ev_ab1`: unguarded `Cover(eventually(a ##1 b))` -> hits at `t >= 1` iff aliveSpan(t-1,t) && a(t-1) && b(t)
          checkLbl("cov_ev_ab1", t => t >= 1 && aliveSpan(t - 1, t) && a(t - 1) && b(t))

          // 9. `cov_en_ev_a`: guarded `when(en) Cover(eventually(a))` -> hits at `t` iff a(t) && exists s<=t with en(s), aliveSpan(s,t), and !a(k) for s<=k<t
          checkLbl(
            "cov_en_ev_a",
            t => !dis(t) && a(t) && (0 to t).exists(s => en(s) && aliveSpan(s, t) && (s until t).forall(!a(_)))
          )

          // 10. `cov_thr_g2`: `Cover(c throughout a[->2])`
          checkLbl("cov_thr_g2", t => !dis(t) && thrGoto2End(t))

      // Part 2: Verify opt-in bounded liveness watchdogs (`bound = 4`) against independent reference!
      val (tsWR, lWR) = compileUnb(wdSrc, "WdFuzzTop", false, Some(4))
      val (tsWO, lWO) = compileUnb(wdSrc, "WdFuzzTop", true, Some(4))
      val simWR       = new BitSimEvaluator(tsWR)
      val simWO       = new BitSimEvaluator(tsWO)
      val iWR         = tsWR.inputs.zipWithIndex.toMap
      val iWO         = tsWO.inputs.zipWithIndex.toMap
      val oWR         = tsWR.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val oWO         = tsWO.outputs.map(_._1.stripSuffix("[0]")).zipWithIndex.toMap
      val aWR         = new Array[Long](tsWR.inputs.size)
      val aWO         = new Array[Long](tsWO.inputs.size)
      val wLabels     = lWR.keys.toVector.sorted

      for pack <- 0 until 4 do
        val disVec = Array.fill(ticks)(rng.nextLong() & rng.nextLong() & rng.nextLong())
        val aVec   = Array.fill(ticks)(rng.nextLong())
        val bVec   = Array.fill(ticks)(rng.nextLong())
        val cVec   = Array.fill(ticks)(rng.nextLong())

        var stR = new Array[Long](tsWR.states.size)
        var stO = new Array[Long](tsWO.states.size)
        val got = Array.fill(wLabels.size)(new Array[Long](ticks))

        for t <- 0 until ticks do
          java.util.Arrays.fill(aWR, 0L); java.util.Arrays.fill(aWO, 0L)
          for (nm, v) <- Seq("dis" -> disVec(t), "a" -> aVec(t), "b" -> bVec(t), "c" -> cVec(t)) do
            iWR.get(s"$nm[0]").foreach(aWR(_) = v)
            iWO.get(s"$nm[0]").foreach(aWO(_) = v)
          val (nsR, resR) = simWR.step64(aWR, stR); stR = nsR
          val (nsO, resO) = simWO.step64(aWO, stO); stO = nsO
          for li <- wLabels.indices do
            val lbl = wLabels(li)
            val vR  = resR(oWR(lWR(lbl)))
            val vO  = resO(oWO(lWO(lbl)))
            if vR != vO then throw new java.lang.AssertionError(s"R1 watchdog cse/canon mismatch on $lbl")
            got(li)(t) = vR

        for lane <- 0 until 64 do
          def bit(arr:     Array[Long], t: Int): Boolean = ((arr(t) >>> lane) & 1L) != 0L
          def dis(t:       Int) = bit(disVec, t)
          def a(t:         Int) = bit(aVec, t)
          def b(t:         Int) = bit(bVec, t)
          def c(t:         Int) = bit(cVec, t)
          def aliveSpan(s: Int, t:         Int): Boolean = (s to t).forall(k => !dis(k))

          def checkWd(lbl: String, expFn: Int => Boolean): Unit =
            val li = wLabels.indexOf(lbl)
            for t <- 0 until ticks do
              val g = ((got(li)(t) >>> lane) & 1L) != 0L
              val e = expFn(t)
              if g != e then
                throw new java.lang.AssertionError(
                  s"R1 WATCHDOG MISMATCH lbl=$lbl pack=$pack lane=$lane t=$t got=$g exp=$e"
                )

          // 1. `wd_ev_bc`: `a |-> eventually(b ##1 c)` with boundN=4: fails at `t >= 4` iff `a(t-4)`, aliveSpan(t-4,t),
          //    and NO `k in (t-4)..(t-1)` has `b(k) && c(k+1)`!
          checkWd(
            "wd_ev_bc",
            t => t >= 4 && a(t - 4) && aliveSpan(t - 4, t) && !(t - 4 until t).exists(k => b(k) && c(k + 1))
          )
          // 2. `wd_delu_b`: `a |-> ##[1:$] b` with delay=1, boundN=4 -> delayed trigger at `t-4`, original trigger `a(t-5)`,
          //    fails at `t >= 5` iff `a(t-5)`, aliveSpan(t-5, t), and NO `k in (t-4)..t` has `b(k)`!
          checkWd(
            "wd_delu_b",
            t => t >= 5 && a(t - 5) && aliveSpan(t - 5, t) && !(t - 4 to t).exists(b(_))
          )
          // 3. `wd_goto2_b`: `a |-> b[->2]` with boundN=4: fails at `t >= 4` iff `a(t-4)`, aliveSpan(t-4,t),
          //    and count of `b(k)` for `k in (t-4)..t` is < 2!
          checkWd(
            "wd_goto2_b",
            t => t >= 4 && a(t - 4) && aliveSpan(t - 4, t) && (t - 4 to t).count(b(_)) < 2
          )

      // Part 3: Unbounded multi-endpoint / guarded-always / multi-endpoint Cover zero-mutation preflight rejections!
      val badUnbCases = Seq(
        // Multi-endpoint unbounded antecedent `(c throughout (a ##[1:$] b)) |-> d`
        """module { firrtl.circuit "BadUnb1" {
          |  firrtl.module @BadUnb1(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %c: !firrtl.uint<1>, in %d: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ad = "firrtl.int.ltl.clocked_atom"(%d, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %cs = "firrtl.int.ltl.clocked_repeat"(%c, %clock) <{base = 0 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %du = "firrtl.int.ltl.clocked_delay"(%ab, %clock) <{delay = 1 : i64, edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %cc = "firrtl.int.ltl.concat"(%aa, %du) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %ti = "firrtl.int.ltl.intersect"(%cs, %cc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %im = "firrtl.int.ltl.implication"(%ti, %ad) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %im {label = "bad_multi_ep"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin,
        // Guarded `a |-> always(b ##1 c)`
        """module { firrtl.circuit "BadUnb2" {
          |  firrtl.module @BadUnb2(in %clock: !firrtl.clock, in %a: !firrtl.uint<1>, in %b: !firrtl.uint<1>, in %c: !firrtl.uint<1>) attributes {convention = #firrtl<convention scalarized>} {
          |    %c0 = firrtl.constant 0 : !firrtl.uint<1>
          |    %aa = "firrtl.int.ltl.clocked_atom"(%a, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ab = "firrtl.int.ltl.clocked_atom"(%b, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %ac = "firrtl.int.ltl.clocked_atom"(%c, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %a0 = "firrtl.int.ltl.clocked_atom"(%c0, %clock) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %dc = "firrtl.int.ltl.clocked_delay"(%ac, %clock) <{delay = 1 : i64, edge = 0 : i32, length = 0 : i64}> : (!firrtl.uint<1>, !firrtl.clock) -> !firrtl.uint<1>
          |    %bc = "firrtl.int.ltl.concat"(%ab, %dc) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %al = "firrtl.int.ltl.clocked_until"(%bc, %clock, %a0) <{edge = 0 : i32}> : (!firrtl.uint<1>, !firrtl.clock, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    %im = "firrtl.int.ltl.implication"(%aa, %al) : (!firrtl.uint<1>, !firrtl.uint<1>) -> !firrtl.uint<1>
          |    firrtl.int.verif.assert %im {label = "bad_guarded_alw"} : !firrtl.uint<1>
          |  }
          |} }""".stripMargin
      )
      for badSrc <- badUnbCases do
        withContext:
          val mod   = parseOrThrow(badSrc)
          val sb1   = new StringBuilder; mod.getOperation.print(s => sb1.append(s)); val pre = sb1.toString
          val threw =
            try { new LtlSynthesisPass().runStandalone(mod.getOperation); false }
            catch case _: Throwable => true
          assert(threw)
          val sb2   = new StringBuilder; mod.getOperation.print(s => sb2.append(s))
          assert(sb2.toString == pre)

    // ========================================================================
    // R2: Fame1TransformPass Combinational-Read Mem + Bidirectional Bundle Cross-Source ccDeps
    // ========================================================================
    test(
      "R2. Fame1TransformPass Combinational-Read Mem (readLatency=0) + Bidirectional Cross-Source ccDeps + Cycle Rejection"
    ):
      // --- R2a: Combinational-read firrtl.mem (readLatency = 0) under 20 random stall schedules ---
      val combMemSrc =
        """module { firrtl.circuit "CombMemFame1" {
          |  firrtl.module @CombMemFame1(
          |    in %clock: !firrtl.clock,
          |    in %wen: !firrtl.uint<1>,
          |    in %waddr: !firrtl.uint<2>,
          |    in %wdata: !firrtl.uint<8>,
          |    in %raddr: !firrtl.uint<2>,
          |    out %rdata: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |    %r, %w = firrtl.mem Undefined {depth = 4 : i64, name = "rf", portNames = ["R0", "W0"], readLatency = 0 : i32, writeLatency = 1 : i32} :
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>,
          |      !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %rc = firrtl.subfield %r[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %re = firrtl.subfield %r[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %ra = firrtl.subfield %r[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %rd = firrtl.subfield %r[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data flip: uint<8>>
          |    %wc = firrtl.subfield %w[clk] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %we = firrtl.subfield %w[en] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wa = firrtl.subfield %w[addr] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wd = firrtl.subfield %w[data] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    %wm = firrtl.subfield %w[mask] : !firrtl.bundle<addr: uint<2>, en: uint<1>, clk: clock, data: uint<8>, mask: uint<1>>
          |    firrtl.matchingconnect %rc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %re, %o1 : !firrtl.uint<1>
          |    firrtl.matchingconnect %ra, %raddr : !firrtl.uint<2>
          |    firrtl.matchingconnect %rdata, %rd : !firrtl.uint<8>
          |    firrtl.matchingconnect %wc, %clock : !firrtl.clock
          |    firrtl.matchingconnect %we, %wen : !firrtl.uint<1>
          |    firrtl.matchingconnect %wa, %waddr : !firrtl.uint<2>
          |    firrtl.matchingconnect %wd, %wdata : !firrtl.uint<8>
          |    firrtl.matchingconnect %wm, %o1 : !firrtl.uint<1>
          |  }
          |} }""".stripMargin

      val (tsCombMem, verilogCombMem) = withContext:
        val mod     = parseOrThrow(combMemSrc)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        val sb      = new StringBuilder
        mod.getOperation.print(s => sb.append(s))
        (lowerToTs(mod, "CombMemFame1"), sb.toString)

      // Structural + functional proof: `rdata_source_valid` MUST wait for `raddr_sink_valid`!
      val simCM  = new BitSimEvaluator(tsCombMem)
      val inCM   = tsCombMem.inputs.zipWithIndex.toMap
      val outCM  = tsCombMem.outputs.map(_._1).zipWithIndex.toMap
      val memPfx = tsCombMem.outputs
        .map(_._1)
        .collectFirst { case s if s.contains("rf.R0_addr[0]") => s.stripSuffix(".R0_addr[0]") }
        .get

      def setB(arr: Array[Long], m: Map[String, Int], n: String, w: Int, v: Long): Unit =
        for b <- 0 until w do m.get(s"$n[$b]").foreach(i => arr(i) = if ((v >>> b) & 1L) != 0L then 1L else 0L)
      def getB(res: Array[Long], m: Map[String, Int], n: String, w: Int):          Long =
        var acc = 0L
        for b <- 0 until w do m.get(s"$n[$b]").foreach(i => if (res(i) & 1L) != 0L then acc |= (1L << b))
        acc

      val nCycCM = 16
      val cmStim = Vector.tabulate(nCycCM)(k => (k < 4, k & 3, (0x41 + k * 19) & 0xff, (k * 3) & 3))

      def runCombMem(stallRng: Option[Random]): Vector[Long] =
        val ram   = Array(0x10L, 0x20L, 0x30L, 0x40L)
        var st    = new Array[Long](tsCombMem.states.size)
        val inArr = new Array[Long](tsCombMem.inputs.size)
        for _ <- 0 until 2 do
          java.util.Arrays.fill(inArr, 0L); setB(inArr, inCM, "hostReset", 1, 1); st = simCM.step64(inArr, st)._1

        var cClk  = 0; var cWen = 0; var cWa = 0; var cWd = 0; var cRa = 0
        val outRd = mutable.ArrayBuffer.empty[Long]
        val stk   = mutable.HashMap.empty[String, Boolean].withDefaultValue(false)
        def gate(ch: String, has: Boolean): Boolean =
          if !has then { stk(ch) = false; false }
          else
            stallRng match
              case None      => true
              case Some(rng) => { if !stk(ch) && rng.nextInt(100) < 55 then stk(ch) = true; stk(ch) }

        var host = 0
        while outRd.size < nCycCM && host < 2500 do
          java.util.Arrays.fill(inArr, 0L)
          val vClk   = gate("clk", cClk < nCycCM); setB(inArr, inCM, "clockChannel_sink_valid", 1, if vClk then 1 else 0)
          val vWen   = gate("wen", cWen < nCycCM); setB(inArr, inCM, "wen_sink_valid", 1, if vWen then 1 else 0)
          if cWen < nCycCM then setB(inArr, inCM, "wen_sink_bits", 1, if cmStim(cWen)._1 then 1 else 0)
          val vWa    = gate("wa", cWa < nCycCM); setB(inArr, inCM, "waddr_sink_valid", 1, if vWa then 1 else 0)
          if cWa < nCycCM then setB(inArr, inCM, "waddr_sink_bits", 2, cmStim(cWa)._2)
          val vWd    = gate("wd", cWd < nCycCM); setB(inArr, inCM, "wdata_sink_valid", 1, if vWd then 1 else 0)
          if cWd < nCycCM then setB(inArr, inCM, "wdata_sink_bits", 8, cmStim(cWd)._3)
          val vRa    = gate("ra", cRa < nCycCM); setB(inArr, inCM, "raddr_sink_valid", 1, if vRa then 1 else 0)
          // Hostile garbage address when `!vRa`! If `rdata_source_valid` forgets `ccDeps` on `raddr`, it reads wrong slot!
          val raBits = if vRa && cRa < nCycCM then cmStim(cRa)._4 else 3
          setB(inArr, inCM, "raddr_sink_bits", 2, raBits)
          val rRdy   = stallRng.forall(_.nextInt(100) < 65)
          setB(inArr, inCM, "rdata_source_ready", 1, if rRdy then 1 else 0)

          // Two-pass combinational-read evaluation: resolve R0_addr first, then feed ram(R0_addr) into R0_data!
          val (_, preRes) = simCM.step64(inArr, st)
          val rAddrNow    = getB(preRes, outCM, s"$memPfx.R0_addr", 2).toInt
          setB(inArr, inCM, s"$memPfx.R0_data", 8, ram(rAddrNow))
          val (ns, res)   = simCM.step64(inArr, st)
          st = ns

          val wClkCe  = getB(res, outCM, s"$memPfx.W0_clkCe", 1) != 0L
          val op3Data = outCM.contains(s"$memPfx.W0_op3[1]")
          val wEn     =
            if op3Data then getB(res, outCM, s"$memPfx.W0_op4", 1) != 0L
            else getB(res, outCM, s"$memPfx.W0_op3", 1) != 0L
          val wD      = if op3Data then getB(res, outCM, s"$memPfx.W0_op3", 8) else getB(res, outCM, s"$memPfx.W0_op4", 8)
          val wA      = getB(res, outCM, s"$memPfx.W0_addr", 2).toInt
          if wClkCe && wEn then ram(wA) = wD

          if vClk && getB(res, outCM, "clockChannel_sink_ready", 1) != 0L then { cClk += 1; stk("clk") = false }
          if vWen && getB(res, outCM, "wen_sink_ready", 1) != 0L then { cWen += 1; stk("wen") = false }
          if vWa && getB(res, outCM, "waddr_sink_ready", 1) != 0L then { cWa += 1; stk("wa") = false }
          if vWd && getB(res, outCM, "wdata_sink_ready", 1) != 0L then { cWd += 1; stk("wd") = false }
          if vRa && getB(res, outCM, "raddr_sink_ready", 1) != 0L then { cRa += 1; stk("ra") = false }
          if rRdy && getB(res, outCM, "rdata_source_valid", 1) != 0L then
            outRd += getB(res, outCM, "rdata_source_bits", 8)
          host += 1
        assert(outRd.size == nCycCM)
        outRd.toVector

      val cmBase = runCombMem(None)
      assert(cmBase.distinct.size >= 4)
      for s <- 0 until 20 do
        val stalled = runCombMem(Some(new Random(0x2a000000L + s)))
        if stalled != cmBase then
          throw new java.lang.AssertionError(s"R2a CombMem stall mismatch sched=$s base=$cmBase got=$stalled")

      // --- R2b: Bidirectional Bundle Cross-Source ccDeps + subaccess under 20 random stall schedules ---
      val bidirSrc =
        """module { firrtl.circuit "BidirFame1" {
          |  firrtl.module @BidirFame1(
          |    in %clock: !firrtl.clock,
          |    in %din: !firrtl.uint<8>,
          |    in %idx: !firrtl.uint<2>,
          |    out %ch1: !firrtl.bundle<req: uint<8>, resp flip: uint<8>>,
          |    out %ch2: !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<8>
          |    %ch1_req = firrtl.subfield %ch1[req] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %ch1_resp = firrtl.subfield %ch1[resp] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %ch2_req = firrtl.subfield %ch2[req] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %ch2_resp = firrtl.subfield %ch2[resp] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    // ch1.req depends ONLY on r (no sink dep!)
          |    firrtl.matchingconnect %ch1_req, %r : !firrtl.uint<8>
          |    // ch2.req depends on ch1.resp (cross-source reverse dep!), din, AND subaccess(vec, idx)!
          |    %vec = firrtl.wire : !firrtl.vector<uint<8>, 4>
          |    %v0 = firrtl.subindex %vec[0] : !firrtl.vector<uint<8>, 4>
          |    %v1 = firrtl.subindex %vec[1] : !firrtl.vector<uint<8>, 4>
          |    %v2 = firrtl.subindex %vec[2] : !firrtl.vector<uint<8>, 4>
          |    %v3 = firrtl.subindex %vec[3] : !firrtl.vector<uint<8>, 4>
          |    %c11 = firrtl.constant 17 : !firrtl.uint<8>
          |    %c22 = firrtl.constant 34 : !firrtl.uint<8>
          |    %c33 = firrtl.constant 51 : !firrtl.uint<8>
          |    firrtl.matchingconnect %v0, %din : !firrtl.uint<8>
          |    firrtl.matchingconnect %v1, %c11 : !firrtl.uint<8>
          |    firrtl.matchingconnect %v2, %c22 : !firrtl.uint<8>
          |    firrtl.matchingconnect %v3, %c33 : !firrtl.uint<8>
          |    %sel = firrtl.subaccess %vec[%idx] : !firrtl.vector<uint<8>, 4>, !firrtl.uint<2>
          |    %x1 = firrtl.xor %ch1_resp, %sel : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %ch2_req, %x1 : !firrtl.uint<8>
          |    %nxt = firrtl.xor %r, %ch2_resp : (!firrtl.uint<8>, !firrtl.uint<8>) -> !firrtl.uint<8>
          |    firrtl.matchingconnect %r, %nxt : !firrtl.uint<8>
          |  }
          |} }""".stripMargin

      val tsBidir = withContext:
        val mod     = parseOrThrow(bidirSrc)
        new Fame1TransformPass().runStandalone(mod.getOperation)
        val circuit = FirrtlIrUtils.findCircuit(mod.getOperation)
        circuit.setInherentAttributeByName(
          "select_inst_choice",
          Seq(
            s"${Fame1TransformPass.PlatformOptionName}=${Fame1TransformPass.CaseSimulation}".stringAttrGet
          ).arrayAttrGet
        )
        lowerToTs(mod, "BidirFame1")

      val simBD = new BitSimEvaluator(tsBidir)
      val inBD  = tsBidir.inputs.zipWithIndex.toMap
      val outBD = tsBidir.outputs.map(_._1).zipWithIndex.toMap
      val nBD   = 16
      val bdDin = Vector.tabulate(nBD)(k => (k * 29 + 5) & 0xff)
      val bdIdx = Vector.tabulate(nBD)(k => k & 3)
      val bdR1  = Vector.tabulate(nBD)(k => (k * 43 + 9) & 0xff)
      val bdR2  = Vector.tabulate(nBD)(k => (k * 61 + 3) & 0xff)

      def runBidir(stallRng: Option[Random]): (Vector[Long], Vector[Long]) =
        var st    = new Array[Long](tsBidir.states.size)
        val inArr = new Array[Long](tsBidir.inputs.size)
        for _ <- 0 until 2 do
          java.util.Arrays.fill(inArr, 0L); setB(inArr, inBD, "hostReset", 1, 1); st = simBD.step64(inArr, st)._1

        var cClk = 0; var cDin = 0; var cIdx = 0
        val o1   = mutable.ArrayBuffer.empty[Long]
        val o2   = mutable.ArrayBuffer.empty[Long]
        val stk  = mutable.HashMap.empty[String, Boolean].withDefaultValue(false)
        def gate(ch: String, has: Boolean): Boolean =
          if !has then { stk(ch) = false; false }
          else
            stallRng match
              case None      => true
              case Some(rng) => { if !stk(ch) && rng.nextInt(100) < 55 then stk(ch) = true; stk(ch) }

        var host = 0
        while (o1.size < nBD || o2.size < nBD) && host < 2500 do
          java.util.Arrays.fill(inArr, 0L)
          val vClk = gate("clk", cClk < nBD); setB(inArr, inBD, "clockChannel_sink_valid", 1, if vClk then 1 else 0)
          val vDin = gate("din", cDin < nBD); setB(inArr, inBD, "din_sink_valid", 1, if vDin then 1 else 0)
          setB(inArr, inBD, "din_sink_bits", 8, if vDin then bdDin(cDin) else 0xaa)
          val vIdx = gate("idx", cIdx < nBD); setB(inArr, inBD, "idx_sink_valid", 1, if vIdx then 1 else 0)
          setB(inArr, inBD, "idx_sink_bits", 2, if vIdx then bdIdx(cIdx) else 3)

          val r1    = stallRng.forall(_.nextInt(100) < 55)
          val r2    = stallRng.forall(_.nextInt(100) < 55)
          setB(inArr, inBD, "ch1_source_ready", 1, if r1 then 1 else 0)
          setB(inArr, inBD, "ch2_source_ready", 1, if r2 then 1 else 0)
          // Drive hostile garbage on ch1_source_bits_resp whenever `!r1` to test reverse-subfield hold latching!
          val r1Val = if r1 && o1.size < nBD then bdR1(o1.size) else 0xff
          val r2Val = if r2 && o2.size < nBD then bdR2(o2.size) else 0xff
          setB(inArr, inBD, "ch1_source_bits_resp", 8, r1Val)
          setB(inArr, inBD, "ch2_source_bits_resp", 8, r2Val)

          val (ns, res) = simBD.step64(inArr, st)
          st = ns
          if vClk && getB(res, outBD, "clockChannel_sink_ready", 1) != 0L then { cClk += 1; stk("clk") = false }
          if vDin && getB(res, outBD, "din_sink_ready", 1) != 0L then { cDin += 1; stk("din") = false }
          if vIdx && getB(res, outBD, "idx_sink_ready", 1) != 0L then { cIdx += 1; stk("idx") = false }
          if r1 && getB(res, outBD, "ch1_source_valid", 1) != 0L then o1 += getB(res, outBD, "ch1_source_bits_req", 8)
          if r2 && getB(res, outBD, "ch2_source_valid", 1) != 0L then o2 += getB(res, outBD, "ch2_source_bits_req", 8)
          host += 1
        assert(o1.size == nBD && o2.size == nBD)
        (o1.toVector, o2.toVector)

      val bdBase = runBidir(None)
      assert(bdBase._1.distinct.size > 4 && bdBase._2.distinct.size > 4)
      for s <- 0 until 20 do
        val stRes = runBidir(Some(new Random(0x2b000000L + s)))
        if stRes != bdBase then
          throw new java.lang.AssertionError(s"R2b Bidir cross-source stall mismatch sched=$s base=$bdBase got=$stRes")

      // --- R2c: Cyclic bidirectional cross-source ccDeps MUST fail with ZERO IR mutation ---
      val cycSrc =
        """module { firrtl.circuit "CycBidir" {
          |  firrtl.module @CycBidir(
          |    in %clock: !firrtl.clock,
          |    out %ch1: !firrtl.bundle<req: uint<8>, resp flip: uint<8>>,
          |    out %ch2: !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %c1q = firrtl.subfield %ch1[req] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %c1r = firrtl.subfield %ch1[resp] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %c2q = firrtl.subfield %ch2[req] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    %c2r = firrtl.subfield %ch2[resp] : !firrtl.bundle<req: uint<8>, resp flip: uint<8>>
          |    firrtl.matchingconnect %c1q, %c2r : !firrtl.uint<8>
          |    firrtl.matchingconnect %c2q, %c1r : !firrtl.uint<8>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(cycSrc)
        val sb1   = new StringBuilder; mod.getOperation.print(s => sb1.append(s)); val pre = sb1.toString
        val threw =
          try { new Fame1TransformPass().runStandalone(mod.getOperation); false }
          catch case _: Throwable => true
        assert(threw)
        val sb2   = new StringBuilder; mod.getOperation.print(s => sb2.append(s))
        assert(sb2.toString == pre)

    // ========================================================================
    // R3: Exotic Printf Types (SInt / Mixed / 0-Arg) + Aggregate Probes in lowerProbesForFpga
    // ========================================================================
    test(
      "R3. TelemetryEncoderPass Exotic Printf Types (SInt/Mixed/0-Arg) & GoldenGatePipeline Aggregate Probes (Bundle/Vector)"
    ):
      // --- R3a: SInt, mixed SInt+UInt, and 0-arg firrtl.printf through BOTH ZeroSkipRleCodec & SparseChunkCodec ---
      val exoticPrintSrc =
        """module { firrtl.circuit "ExoticPrintTop" {
          |  firrtl.module @ExoticPrintTop(
          |    in %clock: !firrtl.clock,
          |    in %en0: !firrtl.uint<1>,
          |    in %en1: !firrtl.uint<1>,
          |    in %en2: !firrtl.uint<1>,
          |    in %s16: !firrtl.sint<16>,
          |    in %s8: !firrtl.sint<8>,
          |    in %u8: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    "firrtl.printf"(%clock, %en0) <{formatString = "hello\n", name = "p_zero"}> : (!firrtl.clock, !firrtl.uint<1>) -> ()
          |    "firrtl.printf"(%clock, %en1, %s16) <{formatString = "s=%d\n", name = "p_sint"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.sint<16>) -> ()
          |    "firrtl.printf"(%clock, %en2, %s8, %u8) <{formatString = "mix=%d,%d\n", name = "p_mix"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.sint<8>, !firrtl.uint<8>) -> ()
          |  }
          |} }""".stripMargin

      for codec <- Seq(ZeroSkipRleCodec, SparseChunkCodec) do
        withContext:
          val mod = parseOrThrow(exoticPrintSrc)
          val res = GoldenGatePipeline.compileToVerilog(
            mod,
            GoldenGateConfig(
              platform = TargetPlatform.XilinxFpga,
              codecCase = codec.caseName,
              coerceAsyncReset = false,
              synthLtl = false,
              extractSignals = true,
              encodeTelemetry = true,
              fame1Transform = true
            )
          )
          assert(res.om.prints.size == 3)
          assert(res.verilog.contains("telemetry_clock_source_bits_telemetry_clock_flit"))

      // --- R3b: Aggregate probes `!firrtl.probe<bundle<...>>` and `!firrtl.probe<vector<...>>` in lowerProbesForFpga ---
      val aggProbeSrc =
        """module { firrtl.circuit "AggProbeTop" {
          |  firrtl.layer @Verification bind {}
          |  firrtl.module @ChildP(
          |    in %x: !firrtl.uint<8>,
          |    in %s: !firrtl.sint<4>,
          |    out %pb: !firrtl.probe<bundle<x: uint<8>, s: sint<4>>, @Verification>,
          |    out %pv: !firrtl.probe<vector<uint<4>, 2>, @Verification>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %b = firrtl.wire : !firrtl.bundle<x: uint<8>, s: sint<4>>
          |    %bx = firrtl.subfield %b[x] : !firrtl.bundle<x: uint<8>, s: sint<4>>
          |    %bs = firrtl.subfield %b[s] : !firrtl.bundle<x: uint<8>, s: sint<4>>
          |    firrtl.matchingconnect %bx, %x : !firrtl.uint<8>
          |    firrtl.matchingconnect %bs, %s : !firrtl.sint<4>
          |    %v = firrtl.wire : !firrtl.vector<uint<4>, 2>
          |    %v0 = firrtl.subindex %v[0] : !firrtl.vector<uint<4>, 2>
          |    %v1 = firrtl.subindex %v[1] : !firrtl.vector<uint<4>, 2>
          |    %lo = firrtl.bits %x 3 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |    %hi = firrtl.bits %x 7 to 4 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |    firrtl.matchingconnect %v0, %lo : !firrtl.uint<4>
          |    firrtl.matchingconnect %v1, %hi : !firrtl.uint<4>
          |    firrtl.layerblock @Verification {
          |      %sb = firrtl.ref.send %b : !firrtl.bundle<x: uint<8>, s: sint<4>>
          |      %sbc = firrtl.ref.cast %sb : (!firrtl.probe<bundle<x: uint<8>, s: sint<4>>>) -> !firrtl.probe<bundle<x: uint<8>, s: sint<4>>, @Verification>
          |      firrtl.ref.define %pb, %sbc : !firrtl.probe<bundle<x: uint<8>, s: sint<4>>, @Verification>
          |      %sv = firrtl.ref.send %v : !firrtl.vector<uint<4>, 2>
          |      %svc = firrtl.ref.cast %sv : (!firrtl.probe<vector<uint<4>, 2>>) -> !firrtl.probe<vector<uint<4>, 2>, @Verification>
          |      firrtl.ref.define %pv, %svc : !firrtl.probe<vector<uint<4>, 2>, @Verification>
          |    }
          |  }
          |  firrtl.module @AggProbeTop(
          |    in %clock: !firrtl.clock,
          |    in %x: !firrtl.uint<8>,
          |    in %s: !firrtl.sint<4>,
          |    out %y: !firrtl.uint<8>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %cx, %cs, %cpb, %cpv = firrtl.instance u @ChildP(in x: !firrtl.uint<8>, in s: !firrtl.sint<4>, out pb: !firrtl.probe<bundle<x: uint<8>, s: sint<4>>, @Verification>, out pv: !firrtl.probe<vector<uint<4>, 2>, @Verification>)
          |    firrtl.matchingconnect %cx, %x : !firrtl.uint<8>
          |    firrtl.matchingconnect %cs, %s : !firrtl.sint<4>
          |    %r = firrtl.reg %clock : !firrtl.clock, !firrtl.uint<8>
          |    firrtl.matchingconnect %r, %x : !firrtl.uint<8>
          |    firrtl.matchingconnect %y, %r : !firrtl.uint<8>
          |    firrtl.layerblock @Verification {
          |      %pbx = firrtl.ref.sub %cpb[0] : !firrtl.probe<bundle<x: uint<8>, s: sint<4>>, @Verification>
          |      %pv0 = firrtl.ref.sub %cpv[0] : !firrtl.probe<vector<uint<4>, 2>, @Verification>
          |      %rbx = firrtl.ref.resolve %pbx : !firrtl.probe<uint<8>, @Verification>
          |      %rv0 = firrtl.ref.resolve %pv0 : !firrtl.probe<uint<4>, @Verification>
          |      %lo = firrtl.bits %rbx 3 to 0 : (!firrtl.uint<8>) -> !firrtl.uint<4>
          |      %eq = firrtl.eq %lo, %rv0 : (!firrtl.uint<4>, !firrtl.uint<4>) -> !firrtl.uint<1>
          |      %o1 = firrtl.constant 1 : !firrtl.uint<1>
          |      "firrtl.assert"(%clock, %eq, %o1) <{eventControl = 0 : i32, isConcurrent = false, message = "agg_eq", name = "agg_eq"}> : (!firrtl.clock, !firrtl.uint<1>, !firrtl.uint<1>) -> ()
          |    }
          |  }
          |} }""".stripMargin

      withContext:
        val mod = parseOrThrow(aggProbeSrc)
        val res = GoldenGatePipeline.compileToVerilog(
          mod,
          GoldenGateConfig(
            platform = TargetPlatform.XilinxFpga,
            coerceAsyncReset = false,
            synthLtl = false,
            extractSignals = true,
            encodeTelemetry = true,
            fame1Transform = true
          )
        )
        assert(!res.verilog.contains("bind "))
        assert(res.om.events.exists(_.label == "agg_eq"))

      // --- R3c: lowerProbesForFpga rejects forceable RWProbe with ZERO IR mutation ---
      val rwProbeSrc =
        """module { firrtl.circuit "RwProbeTop" {
          |  firrtl.module @RwProbeTop(
          |    in %clock: !firrtl.clock,
          |    in %x: !firrtl.uint<8>,
          |    out %p: !firrtl.rwprobe<uint<8>>
          |  ) attributes {convention = #firrtl<convention scalarized>} {
          |    %w = firrtl.wire sym @wsym : !firrtl.uint<8>
          |    firrtl.matchingconnect %w, %x : !firrtl.uint<8>
          |    %rwp = firrtl.ref.rwprobe <@RwProbeTop::@wsym> : !firrtl.rwprobe<uint<8>>
          |    firrtl.ref.define %p, %rwp : !firrtl.rwprobe<uint<8>>
          |  }
          |} }""".stripMargin
      withContext:
        val mod   = parseOrThrow(rwProbeSrc)
        val sb1   = new StringBuilder; mod.getOperation.print(s => sb1.append(s)); val pre = sb1.toString
        val threw =
          try { GoldenGatePipeline.lowerProbesForFpga(FirrtlIrUtils.findCircuit(mod.getOperation)); false }
          catch case _: IllegalStateException => true
        assert(threw)
        val sb2   = new StringBuilder; mod.getOperation.print(s => sb2.append(s))
        assert(sb2.toString == pre)

    // ========================================================================
    // R4: ZoomieRtlAligner Random Synthesized Netlist Adversarial Fuzzer (30 random circuits)
    // ========================================================================
    test(
      "R4. ZoomieRtlAligner Random Synthesized Netlist Fuzzer (30 random circuits: polarity inv + const-fold + replication + 1-hot FSM)"
    ):
      val rng = new Random(0x2001e444L)
      for cIdx <- 0 until 30 do
        val nDataRegs = 3 + rng.nextInt(4) // 3..6 random data FF bits + 2-bit FSM + 1 const-folded reg
        val nInputs   = 3 + rng.nextInt(3) // 3..5 inputs (index 0 = rst)

        // Random next-state combinational wiring for each data register (linear + nonlinear AND/XOR/MUX)
        val srcA     = Vector.tabulate(nDataRegs)(_ => rng.nextInt(nDataRegs + nInputs))
        val srcB     = Vector.tabulate(nDataRegs)(_ => rng.nextInt(nDataRegs + nInputs))
        val opSel    = Vector.tabulate(nDataRegs)(_ => rng.nextInt(3)) // 0=xor, 1=and, 2=mux
        val invM     = Vector.tabulate(nDataRegs)(_ => rng.nextBoolean())
        val repM     = Vector.tabulate(nDataRegs)(_ => rng.nextInt(3) == 0)
        val constVal = rng.nextBoolean()

        // Build Pre-Opt RTL TransitionSystem (`nDataRegs` data FFs + 2-bit binary FSM + 1 constant-folded FF)
        val rtlDag     = new BoolDagBuilder
        val rtlInNids  = Vector.tabulate(nInputs)(i => rtlDag.input(i))
        val rtlInNames = "rst[0]" +: Vector.tabulate(nInputs - 1)(i => s"in_$i[0]")
        val rtlRst     = rtlInNids(0)

        val rtlStates = mutable.ArrayBuffer.empty[TsBitSignal]
        val rtlQ      = Vector.tabulate(nDataRegs + 3) { i =>
          val nm =
            if i < nDataRegs then s"r_$i[0]"
            else if i == nDataRegs then "fsm[0]"
            else if i == nDataRegs + 1 then "fsm[1]"
            else "k_reg[0]"
          rtlStates += TsBitSignal(nm, "dut", nm.stripSuffix("[0]"), 0, initVal = false)
          rtlDag.state(i)
        }
        val rtlAll    = rtlQ.take(nDataRegs) ++ rtlInNids
        val rtlNext   = Array.fill(nDataRegs + 3)(rtlDag.False)
        for i <- 0 until nDataRegs do
          val a   = rtlAll(srcA(i))
          val b   = rtlAll(srcB(i))
          val raw = opSel(i) match
            case 0 => rtlDag.xor(a, b)
            case 1 => rtlDag.and(a, b)
            case _ => rtlDag.mux(rtlInNids(1), a, b)
          rtlNext(i) = rtlDag.mux(rtlRst, rtlDag.False, raw)
        // 2-bit binary FSM: 0 -> 1 -> 2 -> 3 -> 0 when in_0 == 1
        val f0        = rtlQ(nDataRegs); val f1 = rtlQ(nDataRegs + 1)
        val en        = rtlInNids(1)
        rtlNext(nDataRegs) = rtlDag.mux(rtlRst, rtlDag.False, rtlDag.xor(f0, en))
        rtlNext(nDataRegs + 1) = rtlDag.mux(rtlRst, rtlDag.False, rtlDag.xor(f1, rtlDag.and(f0, en)))
        // Constant-folded register (always driven to `constVal`, even on reset!)
        val cBit      = if constVal then rtlDag.True else rtlDag.False
        rtlStates(nDataRegs + 2) = rtlStates(nDataRegs + 2).copy(initVal = constVal)
        rtlNext(nDataRegs + 2) = cBit

        val rtlOuts = Vector.tabulate(nDataRegs)(i => s"out_$i[0]" -> rtlDag.xor(rtlQ(i), rtlQ(nDataRegs + 2))) ++
          Vector("fsm_out[0]" -> f0, "fsm_out[1]" -> f1)

        val rtlTs = BooleanTransitionSystem(
          name = s"Rtl_$cIdx",
          inputs = rtlInNames,
          outputs = rtlOuts,
          states = rtlStates.toVector,
          nextStates = rtlNext.toVector,
          nodes = rtlDag.result
        )

        // Build Adversarially Transformed Post-Opt FPGA TransitionSystem:
        //  - Inverted FFs (`q' = ~q`), fanout replicas, pruned const FF, AND 4-bit one-hot FSM!
        val fpgaDag    = new BoolDagBuilder
        val fpgaInNids = Vector.tabulate(nInputs)(i => fpgaDag.input(i))
        val fpgaRst    = fpgaInNids(0)
        val fpgaStates = mutable.ArrayBuffer.empty[TsBitSignal]
        val fpgaNext   = mutable.ArrayBuffer.empty[Int]

        val dataFpgaIdx = new Array[Int](nDataRegs)
        val repFpgaIdx  = Array.fill(nDataRegs)(-1)
        for i <- 0 until nDataRegs do
          dataFpgaIdx(i) = fpgaStates.size
          fpgaStates += TsBitSignal(s"ff_d_$i", "dut", s"ff_d_$i", 0, initVal = invM(i))
          fpgaNext += fpgaDag.False
          if repM(i) then
            repFpgaIdx(i) = fpgaStates.size
            fpgaStates += TsBitSignal(s"ff_d_${i}_rep", "dut", s"ff_d_${i}_rep", 0, initVal = invM(i))
            fpgaNext += fpgaDag.False

        // 4-bit one-hot FSM: oh0=1 at reset, oh1/2/3=0
        val ohBase = fpgaStates.size
        for k <- 0 until 4 do
          fpgaStates += TsBitSignal(s"fsm_oh_$k", "dut", s"fsm_oh_$k", 0, initVal = (k == 0))
          fpgaNext += fpgaDag.False

        val fpgaLogicQ = Vector.tabulate(nDataRegs) { i =>
          val qRaw = fpgaDag.state(dataFpgaIdx(i))
          if invM(i) then fpgaDag.not(qRaw) else qRaw
        }
        val fpgaAll    = fpgaLogicQ ++ fpgaInNids
        for i <- 0 until nDataRegs do
          val a      = fpgaAll(srcA(i))
          val b      = fpgaAll(srcB(i))
          val raw    = opSel(i) match
            case 0 => fpgaDag.xor(a, b)
            case 1 => fpgaDag.and(a, b)
            case _ => fpgaDag.mux(fpgaInNids(1), a, b)
          val dLogic = fpgaDag.mux(fpgaRst, fpgaDag.False, raw)
          val dPhys  = if invM(i) then fpgaDag.not(dLogic) else dLogic
          fpgaNext(dataFpgaIdx(i)) = dPhys
          if repFpgaIdx(i) >= 0 then fpgaNext(repFpgaIdx(i)) = dPhys

        val oh  = Vector.tabulate(4)(k => fpgaDag.state(ohBase + k))
        val fEn = fpgaInNids(1)
        for k <- 0 until 4 do
          val prev = oh((k + 3) & 3)
          val nxt  = fpgaDag.mux(fpgaRst, if k == 0 then fpgaDag.True else fpgaDag.False, fpgaDag.mux(fEn, prev, oh(k)))
          fpgaNext(ohBase + k) = nxt

        val fCBit    = if constVal then fpgaDag.True else fpgaDag.False
        val fpgaOuts = Vector.tabulate(nDataRegs) { i =>
          val srcQ =
            if repFpgaIdx(i) >= 0 then
              val rq = fpgaDag.state(repFpgaIdx(i))
              if invM(i) then fpgaDag.not(rq) else rq
            else fpgaLogicQ(i)
          s"out_$i[0]" -> fpgaDag.xor(srcQ, fCBit)
        } ++ Vector(
          "fsm_out[0]" -> fpgaDag.or(oh(1), oh(3)),
          "fsm_out[1]" -> fpgaDag.or(oh(2), oh(3))
        )

        val fpgaTs = BooleanTransitionSystem(
          name = s"Fpga_$cIdx",
          inputs = rtlInNames,
          outputs = fpgaOuts,
          states = fpgaStates.toVector,
          nextStates = fpgaNext.toVector,
          nodes = fpgaDag.result
        )

        val mapRes = ZoomieRtlAligner.align(
          rtlTs,
          fpgaTs,
          ZoomieRtlAligner.Config(simBatches = 4, simCycles = 20, seed = 0x2001e000L + cIdx)
        )
        assert(mapRes.lecProvenOutputs == rtlOuts.size)
        assert(mapRes.retimedStates == 0)
        assert(mapRes.deadStates == 0)

        // Differential simulation check: step BOTH rtlTs and fpgaTs for 30 random cycles and verify `evalMappingBit`
        // recovers EVERY SINGLE RTL FF bit with 100% accuracy!
        val rtlSim  = new BitSimEvaluator(rtlTs)
        val fpgaSim = new BitSimEvaluator(fpgaTs)
        var rSt     = rtlTs.states.map(s => if s.initVal then 1L else 0L).toArray
        var fSt     = fpgaTs.states.map(s => if s.initVal then 1L else 0L).toArray
        val inV     = new Array[Long](nInputs)
        for cyc <- 0 until 30 do
          inV(0) = if cyc == 0 then 1L else 0L
          for j <- 1 until nInputs do inV(j) = if rng.nextBoolean() then 1L else 0L
          val (nr, ro) = rtlSim.step64(inV, rSt); rSt = nr
          val (nf, fo) = fpgaSim.step64(inV, fSt); fSt = nf
          assert(ro.toVector.map(_ & 1L) == fo.toVector.map(_ & 1L))
          val fBool    = fSt.map(v => (v & 1L) != 0L)
          for bit <- rtlTs.states.indices do
            val recovered = ZoomieRtlAligner.evalMappingBit(mapRes.mappings(bit), fBool)
            val truth     = (rSt(bit) & 1L) != 0L
            assert(recovered == truth)
end FameRound4FuzzSpec
