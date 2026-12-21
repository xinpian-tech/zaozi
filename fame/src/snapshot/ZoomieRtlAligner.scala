// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import upickle.default.*

import java.io.{BufferedReader, IOException, InputStreamReader, OutputStreamWriter}
import java.util.concurrent.TimeUnit
import scala.collection.mutable
import scala.util.Random

/** Proven or classified state inversion mapping for a single pre-optimization RTL FF bit `r_i`. */
enum RtlBitMapping derives ReadWriter:
  /** RTL bit was constant-folded to a static `0` or `1`. */
  case Const(value: Boolean)

  /** RTL bit equals physical FPGA FF bit `fpgaStateIdx` (with optional high-fanout replicas). */
  case Direct(fpgaStateIdx: Int, fpgaCellName: String, replicas: Vector[String] = Vector.empty)

  /** RTL bit equals logical negation `~q` of physical FPGA FF bit `fpgaStateIdx`. */
  case Inverted(fpgaStateIdx: Int, fpgaCellName: String, replicas: Vector[String] = Vector.empty)

  /** Multi-bit Boolean decoding function (e.g. FSM one-hot / Gray -> binary): `r = OR_{m in minterms} (q_vec == m)`. */
  case BoolDecode(fpgaStateIndices: Vector[Int], fpgaCellNames: Vector[String], minterms: Vector[Int])

  /** Unobservable / pruned dead RTL bit (cannot affect any output or live next-state). */
  case Dead(reason: String)

  /** Cross-cycle retimed RTL bit belonging to local retiming island `islandId` (inverted via Z3 $k$-cycle BMC). */
  case Retimed(islandId: Int)

/** Automatically isolated local retiming island for localized $k$-cycle Z3 BMC state inversion. */
final case class RetimingIsland(
  islandId:             Int,
  rtlStateIndices:      Vector[Int],
  rtlStateNames:        Vector[String],
  observedOutputs:      Vector[String],
  observedMappedStates: Vector[Int])
    derives ReadWriter

/** Z3-proven inductive reachable-code invariant over a closed physical FPGA FSM state group (e.g. one-hot / Gray). */
final case class FsmCodeInvariant(
  fpgaStateIndices: Vector[Int],
  fpgaCellNames:    Vector[String],
  validCodes:       Vector[Int])
    derives ReadWriter

/** Complete offline alignment artifact mapping Vivado post-impl physical FFs back to pre-opt Zaozi RTL FFs. */
final case class ZoomieRtlMap(
  rtlModule:         String,
  fpgaModule:        String,
  rtlStateNames:     Vector[String],
  fpgaStateNames:    Vector[String],
  sharedInputs:      Vector[(Int, Int, String)], // (rtlInIdx, fpgaInIdx, name)
  sharedOutputs:     Vector[(Int, Int, String)], // (rtlOutIdx, fpgaOutIdx, name)
  mappings:          Vector[RtlBitMapping],
  retimingIslands:   Vector[RetimingIsland],
  cegarIterations:   Int,
  lecProvenOutputs:  Int,
  lecTotalOutputs:   Int,
  lecProvenStates:   Int,
  deadStates:        Int,
  retimedStates:     Int,
  fsmInvariants:     Vector[FsmCodeInvariant] = Vector.empty,
  foldedShellInputs: Map[Int, Boolean] = Map.empty)
    derives ReadWriter:
  def summary: String =
    val direct = mappings.count(_.isInstanceOf[RtlBitMapping.Direct])
    val inv    = mappings.count(_.isInstanceOf[RtlBitMapping.Inverted])
    val const  = mappings.count(_.isInstanceOf[RtlBitMapping.Const])
    val dec    = mappings.count(_.isInstanceOf[RtlBitMapping.BoolDecode])
    s"ZoomieRtlMap(${rtlStateNames.size} RTL bits <-> ${fpgaStateNames.size} FPGA FFs: " +
      s"direct=$direct inv=$inv const=$const fsmDecode=$dec dead=$deadStates retimed=$retimedStates " +
      s"islands=${retimingIslands.size} cegarIters=$cegarIterations lecOutputs=$lecProvenOutputs/$lecTotalOutputs lecStates=$lecProvenStates)"

/** Report from localized Z3 $k$-cycle BMC inversion on one [[RetimingIsland]]. */
final case class IslandBmcReport(
  islandId:      Int,
  rtlStateCount: Int,
  kCyclesUsed:   Int,
  satisfiable:   Boolean,
  uniqueModel:   Boolean,
  invertedBits:  Map[String, Boolean])
    derives ReadWriter

/** Full inverted pre-optimization RTL initial state at $T_0$ (combining 1-cycle $\Phi$ + $k$-cycle BMC islands). */
final case class ZoomieInvertedRtlState(
  rtlBits:       Array[Boolean],
  islandReports: Vector[IslandBmcReport])

/** Minimal subprocess interface to `z3 -smt2 -in` (zero external Scala dependencies). */
object Z3SmtRunner:
  final case class SmtResult(status: String, model: Map[String, Boolean])

  def findZ3(overridePath: Option[String] = None): String =
    overridePath.filter(_.nonEmpty).getOrElse("z3")

  def run(smtScript: String, z3Path: Option[String] = None, timeoutMs: Int = 30000): SmtResult =
    val effTimeoutMs = math.max(1000, timeoutMs)
    val cmd          = Seq(findZ3(z3Path), s"-T:${math.max(1, effTimeoutMs / 1000)}", "-smt2", "-in")
    val pb           = new ProcessBuilder(cmd*)
    pb.redirectErrorStream(true)
    val proc         = pb.start()
    try
      // Drain stdout/stderr concurrently while writing stdin so >64 KB Z3 diagnostics never deadlock pipes.
      val lines      = mutable.ArrayBuffer.empty[String]
      val readerTask = new Thread(
        () =>
          val r = new BufferedReader(new InputStreamReader(proc.getInputStream, "UTF-8"))
          try
            var line = r.readLine()
            while line != null do
              lines += line.trim
              line = r.readLine()
          catch case _: IOException => ()
          finally
            try r.close()
            catch case _: IOException => ()
        ,
        "z3-stdout-reader"
      )
      readerTask.setDaemon(true)
      readerTask.start()

      val writerTask = new Thread(
        () =>
          val w = new OutputStreamWriter(proc.getOutputStream, "UTF-8")
          try
            w.write(smtScript)
            w.flush()
          catch case _: IOException => ()
          finally
            try w.close()
            catch case _: IOException => ()
        ,
        "z3-stdin-writer"
      )
      writerTask.setDaemon(true)
      writerTask.start()

      val finished = proc.waitFor(effTimeoutMs.toLong + 5000L, TimeUnit.MILLISECONDS)
      if !finished then
        proc.destroyForcibly()
        readerTask.join(1000L)
        writerTask.join(1000L)
        SmtResult("timeout", Map.empty)
      else
        readerTask.join(5000L)
        writerTask.join(1000L)
        parseOutput(lines.toVector)
    finally proc.destroyForcibly()

  /** Structured SMT-LIB2 `(get-value ...)` S-expression parser (zero regexes; handles arbitrary symbol & `|quoted|`
    * identifiers). Checks for solver/query errors BEFORE accepting `sat` or `unknown`.
    */
  private[fame] def parseOutput(lines: Vector[String]): SmtResult =
    val isUnsat  = lines.exists(_ == "unsat")
    val errLines = lines.filter { l =>
      val isErr = l.startsWith("(error") || l.toLowerCase.startsWith("error")
      // Batch scripts send `(check-sat)\n(get-value ...)`; when `unsat`, Z3 emits `(error "...: model is not available")`
      isErr && !(isUnsat && l.contains("model is not available"))
    }
    if errLines.nonEmpty then return SmtResult(s"error: ${errLines.mkString("; ")}", Map.empty)

    val status =
      if lines.exists(_ == "unsat") then "unsat"
      else if lines.exists(_ == "sat") then "sat"
      else if lines.exists(_ == "unknown") || lines.exists(_.contains("unknown")) then "unknown"
      else if lines.exists(_.toLowerCase.contains("error")) then
        s"error: ${lines.filter(_.toLowerCase.contains("error")).mkString("; ")}"
      else "unknown"
    val model  = mutable.HashMap.empty[String, Boolean]
    if status == "sat" then
      val joined = lines.mkString(" ")
      val tokens = mutable.ArrayBuffer.empty[String]
      var i      = 0
      val n      = joined.length
      while i < n do
        val c = joined.charAt(i)
        if c == '(' || c == ')' then
          tokens += c.toString
          i += 1
        else if c <= ' ' then i += 1
        else if c == '|' then
          val start = i + 1
          i += 1
          while i < n && joined.charAt(i) != '|' do i += 1
          tokens += joined.substring(start, i)
          if i < n then i += 1
        else
          val start = i
          while i < n && joined.charAt(i) > ' ' && joined.charAt(i) != '(' && joined.charAt(i) != ')' do i += 1
          tokens += joined.substring(start, i)
      // Extract every leaf pair `( <sym> true|false )`
      var t      = 0
      while t + 3 < tokens.size do
        if tokens(t) == "(" && tokens(t + 3) == ")" && (tokens(t + 2) == "true" || tokens(t + 2) == "false") then
          model(tokens(t + 1)) = (tokens(t + 2) == "true")
          t += 4
        else t += 1
    SmtResult(status, model.toMap)
end Z3SmtRunner

/** Generic automated alignment engine (`Simulation Signature CEGAR` + `Z3 1-Cycle Inductive LEC` + `Automatic Local
  * Retiming Island Partitioning`). Works on ANY Zaozi circuit without example specialization.
  */
object ZoomieRtlAligner:
  final case class Config(
    simBatches:     Int = 8,
    simCycles:      Int = 24,
    maxCegarRounds: Int = 6,
    maxFsmConeBits: Int = 10,
    z3Path:         Option[String] = None,
    z3TimeoutMs:    Int = 30000,
    seed:           Long = 0x5a00a11eL)

  /** Computes the set of shared output indices reachable within 1 combinational or 1 sequential cycle from input
    * `inIdx`.
    */
  private def inputReachableOutputs(
    ts:      BooleanTransitionSystem,
    inIdx:   Int,
    outIdxs: Vector[Int]
  ): Set[Int] =
    val inDirect  = mutable.HashSet.empty[Int]
    val nNodes    = ts.nodes.size
    val depends   = new Array[Boolean](nNodes)
    for id <- 0 until nNodes do
      depends(id) = ts.nodes(id) match
        case BoolOp.Input(i)     => i == inIdx
        case BoolOp.Not(a)       => depends(a)
        case BoolOp.And(a, b)    => depends(a) || depends(b)
        case BoolOp.Or(a, b)     => depends(a) || depends(b)
        case BoolOp.Xor(a, b)    => depends(a) || depends(b)
        case BoolOp.Mux(s, t, f) => depends(s) || depends(t) || depends(f)
        case _                   => false
    val depStates = (0 until ts.states.size).filter(s => depends(ts.nextStates(s))).toSet
    val depends2  = new Array[Boolean](nNodes)
    for id <- 0 until nNodes do
      depends2(id) = depends(id) || (ts.nodes(id) match
        case BoolOp.State(s)     => depStates.contains(s)
        case BoolOp.Not(a)       => depends2(a)
        case BoolOp.And(a, b)    => depends2(a) || depends2(b)
        case BoolOp.Or(a, b)     => depends2(a) || depends2(b)
        case BoolOp.Xor(a, b)    => depends2(a) || depends2(b)
        case BoolOp.Mux(s, t, f) => depends2(s) || depends2(t) || depends2(f)
        case _                   => false)
    for (oIdx, k) <- outIdxs.zipWithIndex do if depends2(ts.outputs(oIdx)._2) then inDirect += k
    inDirect.toSet

  /** Computes the 2-step 64-lane differential output-sensitivity signature for flipping input `inIdx` in isolation. */
  private def inputDiffSensitivity(
    ts:       BooleanTransitionSystem,
    sim:      BitSimEvaluator,
    inIdx:    Int,
    baseIn:   Array[Long],
    baseSt:   Array[Long],
    baseOut1: Array[Long],
    baseOut2: Array[Long],
    outIdxs:  Vector[Int]
  ): Vector[(Long, Long)] =
    val flipIn    = baseIn.clone()
    flipIn(inIdx) = ~flipIn(inIdx)
    val (ns1, o1) = sim.step64(flipIn, baseSt)
    val (_, o2)   = sim.step64(baseIn, ns1)
    outIdxs.map(oi => (o1(oi) ^ baseOut1(oi), o2(oi) ^ baseOut2(oi)))

  /** Aligns shared boundary inputs and outputs between pre-opt `rtlTs` and post-opt `fpgaTs` using:
    *   1. Exact top-level port name matching,
    *   2. Formal semantic input-alias discovery (for ANY Vivado-replicated input port, zero hardcoded port names), and
    *   3. Formal 2-step Boolean differential output-sensitivity pairing for BRAM/blackbox cutpoints (immune to Vivado
    *      instance renaming and bit swizzling), with structural `(bitIdx, parentHier)` fallback for deep gated paths.
    */
  private[snapshot] def pairBoundaryPorts(
    rtlTs:  BooleanTransitionSystem,
    fpgaTs: BooleanTransitionSystem
  ): (Vector[(Int, Int, String)], Vector[(Int, Int, String)]) =
    val inPairs  = mutable.ArrayBuffer.empty[(Int, Int, String)]
    val outPairs = mutable.ArrayBuffer.empty[(Int, Int, String)]

    // 1. Direct name match on top-level outputs
    val fpgaOutIdx = fpgaTs.outputs.map(_._1).zipWithIndex.toMap
    for ((rName, _), rIdx) <- rtlTs.outputs.zipWithIndex do
      fpgaOutIdx.get(rName).foreach { fIdx =>
        outPairs += ((rIdx, fIdx, rName))
      }

    // 2. Direct name match on top-level inputs
    val pairedFpgaIns = mutable.HashSet.empty[Int]
    for (rName, rIdx) <- rtlTs.inputs.zipWithIndex do
      fpgaTs.inputIndex.get(rName).foreach { fIdx =>
        inPairs += ((rIdx, fIdx, rName))
        pairedFpgaIns += fIdx
      }

    val rtlOutIdxs  = outPairs.map(_._1).toVector
    val fpgaOutIdxs = outPairs.map(_._2).toVector
    val usedFpgaIns = reachableInputsOf(fpgaTs)
    val usedRtlIns  = reachableInputsOf(rtlTs)

    // 3. Formal Semantic Input-Alias Discovery for ANY unmatched reachable non-blackbox FPGA input
    //    (generalizes Vivado high-fanout replication `*_repN_alias` across arbitrary port names without hardcoding!).
    val unmatchedFpgaPrim = fpgaTs.inputs.indices.filter { fi =>
      !pairedFpgaIns.contains(fi) && usedFpgaIns.contains(fi) && !fpgaTs.inputs(fi).startsWith("bb:")
    }
    if unmatchedFpgaPrim.nonEmpty && outPairs.nonEmpty then
      val rtlSim   = new BitSimEvaluator(rtlTs)
      val fpgaSim  = new BitSimEvaluator(fpgaTs)
      val candRtls = rtlTs.inputs.indices.filter(ri => usedRtlIns.contains(ri) && !rtlTs.inputs(ri).startsWith("bb:"))
      val rtlCoi   = candRtls.map(ri => ri -> inputReachableOutputs(rtlTs, ri, rtlOutIdxs)).toMap
      val fpgaCoi  = unmatchedFpgaPrim.map(fi => fi -> inputReachableOutputs(fpgaTs, fi, fpgaOutIdxs)).toMap

      // Deterministic 64-lane × 16-cycle probe trajectory (keeping folded/unused RTL inputs tied at 0)
      val probeRng    = new Random(0x51a1_0001L)
      val probeCycles = 16
      val unusedInF   = inPairs.collect { case (ri, fi, _) if !usedFpgaIns.contains(fi) => ri }.toSet
      val traj        = Vector.tabulate(probeCycles) { cyc =>
        Array.tabulate(rtlTs.inputs.size) { ri =>
          if unusedInF.contains(ri) then 0L
          else if cyc < 2 && (rtlTs.inputs(ri) == "reset[0]" || rtlTs.inputs(ri) == "rst[0]") then -1L
          else probeRng.nextLong()
        }
      }
      val rtlOutSeq   = Array.ofDim[Array[Long]](probeCycles)
      var rSt         = Array.tabulate(rtlTs.states.size)(i => if rtlTs.states(i).initVal then -1L else 0L)
      for cyc <- 0 until probeCycles do
        val (rn, ro) = rtlSim.step64(traj(cyc), rSt)
        rSt = rn
        rtlOutSeq(cyc) = ro

      def scoreAliasMap(aliasMap: Map[Int, Int]): Int =
        var fSt  = Array.tabulate(fpgaTs.states.size)(i => if fpgaTs.states(i).initVal then -1L else 0L)
        val fIn  = new Array[Long](fpgaTs.inputs.size)
        var diff = 0
        for cyc <- 0 until probeCycles do
          java.util.Arrays.fill(fIn, 0L)
          val vec      = traj(cyc)
          for (ri, fi, _) <- inPairs do fIn(fi) = vec(ri)
          for (fi, ri) <- aliasMap do fIn(fi) = vec(ri)
          val (fn, fo) = fpgaSim.step64(fIn, fSt)
          fSt = fn
          val ro       = rtlOutSeq(cyc)
          for (rOutIdx, fOutIdx, _) <- outPairs do diff += java.lang.Long.bitCount(ro(rOutIdx) ^ fo(fOutIdx))
        diff

      def bitOf(name: String): Int = BitSignalName.baseAndBit(name)._2

      // Seed each unmatched FPGA input by structural COI compatibility, then refine by coordinate descent on sim diff!
      val curAlias = mutable.HashMap.empty[Int, Int]
      for fi <- unmatchedFpgaPrim do
        val fCoi  = fpgaCoi(fi)
        val fBit  = bitOf(fpgaTs.inputs(fi))
        val pool  = candRtls.filter(ri => bitOf(rtlTs.inputs(ri)) == fBit)
        val cands = if pool.nonEmpty then pool else candRtls
        if cands.nonEmpty then
          val bestRi = cands.minBy { ri =>
            val rCoi    = rtlCoi(ri)
            val subPen  = if fCoi.subsetOf(rCoi) then 0 else 1
            val symDiff = (fCoi diff rCoi).size + (rCoi diff fCoi).size
            val simDiff = scoreAliasMap(curAlias.toMap + (fi -> ri))
            (simDiff, subPen, symDiff, ri)
          }
          curAlias(fi) = bestRi

      // One refinement pass when multiple unmatched FPGA aliases exist simultaneously
      if unmatchedFpgaPrim.size > 1 then
        var bestTotal = scoreAliasMap(curAlias.toMap)
        for fi <- unmatchedFpgaPrim do
          val fBit  = bitOf(fpgaTs.inputs(fi))
          val pool  = candRtls.filter(ri => bitOf(rtlTs.inputs(ri)) == fBit)
          val cands = if pool.nonEmpty then pool else candRtls
          for ri <- cands do
            val trial = curAlias.toMap + (fi -> ri)
            val sc    = scoreAliasMap(trial)
            if sc < bestTotal then
              bestTotal = sc
              curAlias(fi) = ri

      for (fi, ri) <- curAlias do
        inPairs += ((ri, fi, fpgaTs.inputs(fi)))
        pairedFpgaIns += fi

    // 4. Formal BRAM / BlackBox Cutpoint Pairing via 2-step Boolean Differential Output-Sensitivity
    //    (100% immune to Vivado BRAM renaming and bit reordering; structural `(bitIdx, parentHier)` fallback only for
    //    deep >2-cycle gated paths with zero immediate sensitivity).
    val unmatchedRtlBb  =
      rtlTs.inputs.indices.filter(ri => rtlTs.inputs(ri).startsWith("bb:") && !inPairs.exists(_._1 == ri))
    val unmatchedFpgaBb =
      fpgaTs.inputs.indices.filter(fi => fpgaTs.inputs(fi).startsWith("bb:") && !pairedFpgaIns.contains(fi))

    if unmatchedRtlBb.nonEmpty && unmatchedFpgaBb.nonEmpty then
      val claimedFpgaBb = mutable.HashSet.empty[Int]

      if outPairs.nonEmpty then
        val rtlSim         = new BitSimEvaluator(rtlTs)
        val fpgaSim        = new BitSimEvaluator(fpgaTs)
        val rng            = new Random(0xbb00_1234L)
        val baseRIn        = new Array[Long](rtlTs.inputs.size)
        val baseFIn        = new Array[Long](fpgaTs.inputs.size)
        for (ri, fi, _) <- inPairs do
          val w = if rtlTs.inputs(ri) == "reset[0]" || rtlTs.inputs(ri) == "rst[0]" then 0L else rng.nextLong()
          baseRIn(ri) = w
          baseFIn(fi) = w
        val baseRSt        = Array.tabulate(rtlTs.states.size)(i => if rtlTs.states(i).initVal then -1L else 0L)
        val baseFSt        = Array.tabulate(fpgaTs.states.size)(i => if fpgaTs.states(i).initVal then -1L else 0L)
        val (rN1, baseRO1) = rtlSim.step64(baseRIn, baseRSt)
        val (_, baseRO2)   = rtlSim.step64(baseRIn, rN1)
        val (fN1, baseFO1) = fpgaSim.step64(baseFIn, baseFSt)
        val (_, baseFO2)   = fpgaSim.step64(baseFIn, fN1)

        val zeroSens   = Vector.fill(outPairs.size)((0L, 0L))
        val fpgaBySens = mutable.HashMap.empty[Vector[(Long, Long)], mutable.ArrayBuffer[Int]]
        for fi <- unmatchedFpgaBb do
          val sens = inputDiffSensitivity(fpgaTs, fpgaSim, fi, baseFIn, baseFSt, baseFO1, baseFO2, fpgaOutIdxs)
          if sens != zeroSens then fpgaBySens.getOrElseUpdate(sens, mutable.ArrayBuffer.empty) += fi

        for ri <- unmatchedRtlBb do
          val sens = inputDiffSensitivity(rtlTs, rtlSim, ri, baseRIn, baseRSt, baseRO1, baseRO2, rtlOutIdxs)
          if sens != zeroSens then
            fpgaBySens.get(sens).flatMap(_.find(fi => !claimedFpgaBb.contains(fi))).foreach { fi =>
              claimedFpgaBb += fi
              inPairs += ((ri, fi, rtlTs.inputs(ri)))
            }

      // Structural fallback ONLY for deep sequential BRAM cutpoints whose 2-step differential sensitivity was zero
      val fpgaBramMeta = unmatchedFpgaBb.filterNot(claimedFpgaBb.contains).flatMap { fi =>
        BitSignalName.parse(fpgaTs.inputs(fi)).flatMap { case (base, b) =>
          if base.endsWith(".DOUTADOUT") then Some((base.stripPrefix("bb:").stripSuffix(".DOUTADOUT"), b, fi))
          else if base.endsWith(".DOUTBDOUT") then Some((base.stripPrefix("bb:").stripSuffix(".DOUTBDOUT"), 16 + b, fi))
          else None
        }
      }
      for ri <- unmatchedRtlBb if !inPairs.exists(_._1 == ri) do
        BitSignalName.parse(rtlTs.inputs(ri)).foreach { case (base, b) =>
          val rParts  = base.stripPrefix("bb:").split('.')
          val rParent = rParts.dropRight(2).mkString(".")
          val matched = fpgaBramMeta.find { case (fHier, fb, fi) =>
            fb == b && !claimedFpgaBb.contains(fi) &&
            (rParent.isEmpty || fHier.startsWith(rParent + ".") || fHier == rParent)
          }
          matched.foreach { case (_, _, fi) =>
            claimedFpgaBb += fi
            inPairs += ((ri, fi, rtlTs.inputs(ri)))
          }
        }

    (inPairs.toVector, outPairs.toVector)

  /** Evaluates a [[RtlBitMapping]] on a concrete physical FPGA state array. */
  def evalMappingBit(mapping: RtlBitMapping, fpgaState: Array[Boolean]): Boolean = mapping match
    case RtlBitMapping.Const(v)               => v
    case RtlBitMapping.Direct(idx, _, _)      => fpgaState(idx)
    case RtlBitMapping.Inverted(idx, _, _)    => !fpgaState(idx)
    case RtlBitMapping.BoolDecode(idxs, _, m) =>
      var code = 0
      for (fIdx, pos) <- idxs.zipWithIndex do if fpgaState(fIdx) then code |= (1 << pos)
      m.contains(code)
    case RtlBitMapping.Dead(_)                => false
    case RtlBitMapping.Retimed(_)             => false

  /** Computes the set of input indices reaching `rootNodeIds` in `ts`. */
  private[snapshot] def inputConeOf(ts: BooleanTransitionSystem, rootNodeIds: Iterable[Int]): Set[Int] =
    val visited = mutable.HashSet.empty[Int]
    val ins     = mutable.HashSet.empty[Int]
    val stack   = mutable.ArrayStack.empty[Int]
    rootNodeIds.foreach(id => if visited.add(id) then stack.push(id))
    while stack.nonEmpty do
      ts.nodes(stack.pop()) match
        case BoolOp.Input(idx)   => ins += idx
        case BoolOp.Not(a)       => if visited.add(a) then stack.push(a)
        case BoolOp.And(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Or(a, b)     =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Xor(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Mux(s, t, f) =>
          if visited.add(s) then stack.push(s)
          if visited.add(t) then stack.push(t)
          if visited.add(f) then stack.push(f)
        case _                   => ()
    ins.toSet

  /** Computes cone-of-influence (all state bits that can reach `rootNodeIds`) in `ts`. */
  private def stateConeOf(ts: BooleanTransitionSystem, rootNodeIds: Iterable[Int]): Set[Int] =
    val visited = mutable.HashSet.empty[Int]
    val states  = mutable.HashSet.empty[Int]
    val stack   = mutable.ArrayStack.empty[Int]
    rootNodeIds.foreach(id => if visited.add(id) then stack.push(id))
    while stack.nonEmpty do
      val id = stack.pop()
      ts.nodes(id) match
        case BoolOp.State(sIdx)  => states += sIdx
        case BoolOp.Not(a)       => if visited.add(a) then stack.push(a)
        case BoolOp.And(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Or(a, b)     =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Xor(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Mux(s, t, f) =>
          if visited.add(s) then stack.push(s)
          if visited.add(t) then stack.push(t)
          if visited.add(f) then stack.push(f)
        case _                   => ()
    states.toSet

  /** Computes the exact set of structurally live RTL state bits (those in the transitive COI of any shared output OR
    * any internal memory/blackbox cutpoint output such as SRAM write addr/data/enable).
    */
  private def computeLiveRtlStates(
    rtlTs:         BooleanTransitionSystem,
    sharedOutputs: Vector[(Int, Int, String)]
  ): Set[Int] =
    val live       = mutable.HashSet.empty[Int]
    val work       = mutable.ArrayStack.empty[Int]
    val bbOutRoots = rtlTs.outputs.collect { case (name, nid) if name.startsWith("bb:") => nid }
    val seedRoots  = sharedOutputs.map { case (rOutIdx, _, _) => rtlTs.outputs(rOutIdx)._2 } ++ bbOutRoots
    for s <- stateConeOf(rtlTs, seedRoots) do if live.add(s) then work.push(s)
    while work.nonEmpty do
      val s = work.pop()
      for dep <- stateConeOf(rtlTs, Seq(rtlTs.nextStates(s))) do if live.add(dep) then work.push(dep)
    live.toSet

  /** Checks whether two FPGA FFs `a` and `b` have structurally identical next-state Boolean DAGs when their own
    * self-feedback state references (`State(a)` vs `State(b)`) are identified (e.g. `FDRE`/`FDSE` high-fanout replicas
    * sharing the same `D`/`CE`/`R`/`S` pins, whose `CE=0` hold branch references each FF's own `Q`).
    */
  private def sameNextStateUpToSelf(ts: BooleanTransitionSystem, a: Int, b: Int): Boolean =
    val memo = mutable.HashMap.empty[(Int, Int), Boolean]
    def eqNode(na: Int, nb: Int): Boolean =
      if na == nb then true
      else
        memo.getOrElseUpdate(
          (na, nb),
          (ts.nodes(na), ts.nodes(nb)) match
            case (BoolOp.State(sa), BoolOp.State(sb))             => (sa == a && sb == b) || sa == sb
            case (BoolOp.Not(x1), BoolOp.Not(x2))                 => eqNode(x1, x2)
            case (BoolOp.And(x1, y1), BoolOp.And(x2, y2))         => eqNode(x1, x2) && eqNode(y1, y2)
            case (BoolOp.Or(x1, y1), BoolOp.Or(x2, y2))           => eqNode(x1, x2) && eqNode(y1, y2)
            case (BoolOp.Xor(x1, y1), BoolOp.Xor(x2, y2))         => eqNode(x1, x2) && eqNode(y1, y2)
            case (BoolOp.Mux(s1, t1, f1), BoolOp.Mux(s2, t2, f2)) =>
              eqNode(s1, s2) && eqNode(t1, t2) && eqNode(f1, f2)
            case (op1, op2)                                       => op1 == op2
        )
    eqNode(ts.nextStates(a), ts.nextStates(b))

  private def reachableInputsOf(ts: BooleanTransitionSystem): Set[Int] =
    val visited = mutable.HashSet.empty[Int]
    val ins     = mutable.HashSet.empty[Int]
    val stack   = mutable.ArrayStack.empty[Int]
    for (_, oid) <- ts.outputs do if visited.add(oid) then stack.push(oid)
    for nid <- ts.nextStates do if visited.add(nid) then stack.push(nid)
    while stack.nonEmpty do
      ts.nodes(stack.pop()) match
        case BoolOp.Input(idx)   => ins += idx
        case BoolOp.Not(a)       => if visited.add(a) then stack.push(a)
        case BoolOp.And(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Or(a, b)     =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Xor(a, b)    =>
          if visited.add(a) then stack.push(a)
          if visited.add(b) then stack.push(b)
        case BoolOp.Mux(s, t, f) =>
          if visited.add(s) then stack.push(s)
          if visited.add(t) then stack.push(t)
          if visited.add(f) then stack.push(f)
        case _                   => ()
    ins.toSet

  /** Automatically detects any top-level input bit `ri` that Vivado constant-propagated from the surrounding FPGA shell
    * (so its paired `fi` is unreachable from all outputs & next-states in `fpgaTs`), and determines whether the FPGA
    * shell tied it to `false` or `true` by minimizing shared-output mismatch against `fpgaTs` (100% generic, zero
    * port-name hardcoding).
    */
  private def detectFoldedShellInputs(
    rtlTs:        BooleanTransitionSystem,
    fpgaTs:       BooleanTransitionSystem,
    sharedIn:     Vector[(Int, Int, String)],
    sharedOut:    Vector[(Int, Int, String)],
    uniqueRtlIns: Vector[Int],
    rtlSim:       BitSimEvaluator,
    fpgaSim:      BitSimEvaluator
  ): Map[Int, Boolean] =
    val usedFpgaIns  = reachableInputsOf(fpgaTs)
    val rtlToFpgaIns = sharedIn.groupBy(_._1).view.mapValues(_.map(_._2)).toMap
    val unusedRtlIns = uniqueRtlIns.filter { ri =>
      val fis = rtlToFpgaIns.getOrElse(ri, Vector.empty)
      fis.nonEmpty && fis.forall(fi => !usedFpgaIns.contains(fi)) && !rtlTs.inputs(ri).startsWith("bb:")
    }
    if unusedRtlIns.isEmpty then return Map.empty

    val usedRtlIns   = reachableInputsOf(rtlTs)
    val activeUnused = unusedRtlIns.filter(usedRtlIns.contains)
    if activeUnused.isEmpty then return Map.empty

    // Generate 1 deterministic 24-cycle stimulus batch to score candidate constant assignments
    val rng             = new Random(0x12345678L)
    val rtlInToGroupIdx = uniqueRtlIns.zipWithIndex.toMap
    val probeCycles     = 24
    val traj            = Vector.tabulate(probeCycles) { cyc =>
      Array.tabulate(uniqueRtlIns.size) { gIdx =>
        val name = rtlTs.inputs(uniqueRtlIns(gIdx))
        if name == "reset[0]" || name == "rst[0]" then if cyc < 2 then -1L else 0L
        else rng.nextLong()
      }
    }

    // Run fpgaTs once on the probe trajectory (independent of unused inputs!)
    val fpgaOutSeq = Array.ofDim[Array[Long]](probeCycles)
    var fSt        = Array.tabulate(fpgaTs.states.size)(i => if fpgaTs.states(i).initVal then -1L else 0L)
    val fIn        = new Array[Long](fpgaTs.inputs.size)
    for cyc <- 0 until probeCycles do
      java.util.Arrays.fill(fIn, 0L)
      val vec      = traj(cyc)
      for (ri, fi, _) <- sharedIn do fIn(fi) = vec(rtlInToGroupIdx(ri))
      val (fn, fo) = fpgaSim.step64(fIn, fSt)
      fSt = fn
      fpgaOutSeq(cyc) = fo

    def scoreAssignment(assign: Map[Int, Boolean]): Int =
      var rSt  = Array.tabulate(rtlTs.states.size)(i => if rtlTs.states(i).initVal then -1L else 0L)
      val rIn  = new Array[Long](rtlTs.inputs.size)
      var diff = 0
      for cyc <- 0 until probeCycles do
        java.util.Arrays.fill(rIn, 0L)
        val vec      = traj(cyc)
        for (ri, _, _) <- sharedIn do
          rIn(ri) = assign.get(ri) match
            case Some(v) => if v then -1L else 0L
            case None    => vec(rtlInToGroupIdx(ri))
        val (rn, ro) = rtlSim.step64(rIn, rSt)
        rSt = rn
        val fo       = fpgaOutSeq(cyc)
        for (rOutIdx, fOutIdx, _) <- sharedOut do diff += java.lang.Long.bitCount(ro(rOutIdx) ^ fo(fOutIdx))
      diff

    val cur           = mutable.HashMap.from(activeUnused.map(_ -> false))
    val allFalseScore = scoreAssignment(cur.toMap)
    val allTrueMap    = activeUnused.map(_ -> true).toMap
    val allTrueScore  = scoreAssignment(allTrueMap)
    if allTrueScore < allFalseScore then for (k, v) <- allTrueMap do cur(k) = v

    var bestScore = math.min(allFalseScore, allTrueScore)
    // Coordinate descent (up to 2 passes) to resolve mixed 0/1 shell tie-offs
    for _ <- 0 until 2 do
      for ri <- activeUnused do
        val oldV = cur(ri)
        cur(ri) = !oldV
        val sc   = scoreAssignment(cur.toMap)
        if sc < bestScore then bestScore = sc
        else cur(ri) = oldV

    cur.toMap

  /** Runs the full automated CEGAR Signature + Z3 Formal 1-Cycle LEC + Local Retiming Island partitioning pipeline. */
  def align(
    rtlTs:  BooleanTransitionSystem,
    fpgaTs: BooleanTransitionSystem,
    cfg:    Config = Config()
  ): ZoomieRtlMap =
    val (sharedIn, sharedOut) = pairBoundaryPorts(rtlTs, fpgaTs)
    val liveRtlStates         = computeLiveRtlStates(rtlTs, sharedOut)
    val rtlSim                = new BitSimEvaluator(rtlTs)
    val fpgaSim               = new BitSimEvaluator(fpgaTs)
    val rng                   = new Random(cfg.seed)

    // Deduplicate shared inputs by canonical RTL input index so Vivado replicated alias ports
    // (e.g. `target_reset_val_repN_alias[0]` aliased to `reset[0]`) ALWAYS receive identical values in sim AND Z3!
    val uniqueRtlIns    = sharedIn.map(_._1).distinct
    val rtlInToGroupIdx = uniqueRtlIns.zipWithIndex.toMap
    val foldedShellIns  = detectFoldedShellInputs(rtlTs, fpgaTs, sharedIn, sharedOut, uniqueRtlIns, rtlSim, fpgaSim)
    val rtlResetIdx     = rtlTs.inputs.indexWhere(n => n == "reset[0]" || n == "rst[0]")
    val fpgaResetIdx    = fpgaTs.inputs.indexWhere(n => n == "reset[0]" || n == "rst[0]")

    // Pre-generate base random simulation trajectories (64-way word-parallel, keyed by unique RTL input!)
    val baseTrajs = Vector.tabulate(cfg.simBatches) { batch =>
      Vector.tabulate(cfg.simCycles) { cyc =>
        Array.tabulate(uniqueRtlIns.size) { gIdx =>
          val rInIdx = uniqueRtlIns(gIdx)
          foldedShellIns.get(rInIdx) match
            case Some(constV) => if constV then -1L else 0L
            case None         =>
              val name = rtlTs.inputs(rInIdx)
              if name == "reset[0]" || name == "rst[0]" then if cyc < 2 then -1L else 0L
              else if batch == 0 && cyc < 4 then 0L
              else rng.nextLong()
        }
      }
    }

    // Extra counterexample single-cycle transitions added by CEGAR (`(fpgaStateBits, uniqueRtlInBits)`)
    val cegarSamples    = mutable.ArrayBuffer.empty[(Array[Boolean], Array[Boolean])]
    // Precompute shared-output COI membership for every RTL and FPGA state bit (used to disambiguate
    // rarely-toggling FFs and prioritize BoolDecode candidates without relying on cell names).
    val rtlStateOutCoi  = Array.fill(rtlTs.states.size)(mutable.HashSet.empty[Int])
    val fpgaStateOutCoi = Array.fill(fpgaTs.states.size)(mutable.HashSet.empty[Int])
    for ((rOutIdx, fOutIdx, _), k) <- sharedOut.zipWithIndex do
      for rs <- stateConeOf(rtlTs, Seq(rtlTs.outputs(rOutIdx)._2)) do rtlStateOutCoi(rs) += k
      for fs <- stateConeOf(fpgaTs, Seq(fpgaTs.outputs(fOutIdx)._2)) do fpgaStateOutCoi(fs) += k
    val rtlOutCoiSet    = rtlStateOutCoi.map(_.toSet)
    val fpgaOutCoiSet   = fpgaStateOutCoi.map(_.toSet)

    // Precompute next-state shared-input-group COI and 1-step state-flip output sensitivity for every RTL & FPGA FF
    // (purely semantic/structural disambiguation for constant/rarely-toggling FFs — zero name regexes!).
    val fpgaInToGrp   = sharedIn.map { case (ri, fi, _) => fi -> rtlInToGroupIdx(ri) }.toMap
    val rtlNextInCoi  = Array.tabulate(rtlTs.states.size) { r =>
      inputConeOf(rtlTs, Seq(rtlTs.nextStates(r))).flatMap(rtlInToGroupIdx.get)
    }
    val fpgaNextInCoi = Array.tabulate(fpgaTs.states.size) { f =>
      inputConeOf(fpgaTs, Seq(fpgaTs.nextStates(f))).flatMap(fpgaInToGrp.get)
    }
    val (rtlStateSens, fpgaStateSens): (Array[Vector[Long]], Array[Vector[Long]]) =
      if sharedOut.isEmpty then
        (Array.fill(rtlTs.states.size)(Vector.empty), Array.fill(fpgaTs.states.size)(Vector.empty))
      else
        val sRng        = new Random(cfg.seed ^ 0x57a7e_123L)
        val baseRI      = new Array[Long](rtlTs.inputs.size)
        val baseFI      = new Array[Long](fpgaTs.inputs.size)
        for (ri, fi, _) <- sharedIn do
          val w = foldedShellIns.get(ri) match
            case Some(cv) => if cv then -1L else 0L
            case None     => if rtlTs.inputs(ri) == "reset[0]" || rtlTs.inputs(ri) == "rst[0]" then 0L else sRng.nextLong()
          baseRI(ri) = w
          baseFI(fi) = w
        val baseRS      = Array.tabulate(rtlTs.states.size)(i => if rtlTs.states(i).initVal then -1L else 0L)
        val baseFS      = Array.tabulate(fpgaTs.states.size)(i => if fpgaTs.states(i).initVal then -1L else 0L)
        val (_, baseRO) = rtlSim.step64(baseRI, baseRS)
        val (_, baseFO) = fpgaSim.step64(baseFI, baseFS)
        val rOutIdxs    = sharedOut.map(_._1)
        val fOutIdxs    = sharedOut.map(_._2)
        val rSens       = Array.tabulate(rtlTs.states.size) { r =>
          val st     = baseRS.clone()
          st(r) = ~st(r)
          val (_, o) = rtlSim.step64(baseRI, st)
          rOutIdxs.map(oi => o(oi) ^ baseRO(oi))
        }
        val fSens       = Array.tabulate(fpgaTs.states.size) { f =>
          val st     = baseFS.clone()
          st(f) = ~st(f)
          val (_, o) = fpgaSim.step64(baseFI, st)
          fOutIdxs.map(oi => o(oi) ^ baseFO(oi))
        }
        (rSens, fSens)

    def isStructurallyConstRtl(rIdx: Int): Option[Boolean] =
      rtlTs.nodes(rtlTs.nextStates(rIdx)) match
        case BoolOp.Const(v) if rtlTs.states(rIdx).initVal == v => Some(v)
        case _                                                  => None

    // Persistent set of RTL state indices proven to be retimed / not single-cycle combinational functions
    val confirmedRetimed = mutable.HashSet.empty[Int]

    var curMappings      = Vector.fill[RtlBitMapping](rtlTs.states.size)(RtlBitMapping.Dead("uninitialized"))
    var curFsmInvariants = Vector.empty[FsmCodeInvariant]
    var cegarIter        = 0
    var converged        = false
    var lecProvenOutCnt  = 0
    var lecProvenStCnt   = 0

    while !converged && cegarIter < cfg.maxCegarRounds do
      cegarIter += 1

      // ---- Step 1: Collect dynamic signatures for every RTL state bit & FPGA state bit ----
      val numRtlS     = rtlTs.states.size
      val numFpgaS    = fpgaTs.states.size
      val wordsPerSig = cfg.simBatches * cfg.simCycles + ((cegarSamples.size + 63) / 64)
      val rtlSigs     = Array.ofDim[Long](numRtlS, wordsPerSig)
      val fpgaSigs    = Array.ofDim[Long](numFpgaS, wordsPerSig)

      var wPos = 0
      for traj <- baseTrajs do
        var rSt = Array.tabulate(numRtlS)(i => if rtlTs.states(i).initVal then -1L else 0L)
        var fSt = Array.tabulate(numFpgaS)(i => if fpgaTs.states(i).initVal then -1L else 0L)
        val rIn = new Array[Long](rtlTs.inputs.size)
        val fIn = new Array[Long](fpgaTs.inputs.size)
        for cyc <- 0 until cfg.simCycles do
          java.util.Arrays.fill(rIn, 0L)
          java.util.Arrays.fill(fIn, 0L)
          val vec        = traj(cyc)
          for (ri, fi, _) <- sharedIn do
            val w = vec(rtlInToGroupIdx(ri))
            rIn(ri) = w
            fIn(fi) = w
          if rtlResetIdx >= 0 && cyc < 2 then rIn(rtlResetIdx) = -1L
          if fpgaResetIdx >= 0 && cyc < 2 then fIn(fpgaResetIdx) = -1L
          val (rNext, _) = rtlSim.step64(rIn, rSt)
          val (fNext, _) = fpgaSim.step64(fIn, fSt)
          rSt = rNext
          fSt = fNext
          var i          = 0
          while i < numRtlS do { rtlSigs(i)(wPos) = rSt(i); i += 1 }
          i = 0
          while i < numFpgaS do { fpgaSigs(i)(wPos) = fSt(i); i += 1 }
          wPos += 1

      // Append any CEGAR counterexample samples (one-step from counterexample state)
      if cegarSamples.nonEmpty then
        for ((fStCE, inCE), ceIdx) <- cegarSamples.zipWithIndex do
          val wordSlot = cfg.simBatches * cfg.simCycles + (ceIdx / 64)
          val bitMask  = 1L << (ceIdx % 64)
          val rStCE    = Array.tabulate(numRtlS)(i => evalMappingBit(curMappings(i), fStCE))
          val rInCE    = new Array[Boolean](rtlTs.inputs.size)
          val fInCE    = new Array[Boolean](fpgaTs.inputs.size)
          for (ri, fi, _) <- sharedIn do
            val b = inCE(rtlInToGroupIdx(ri))
            rInCE(ri) = b
            fInCE(fi) = b
          val (rN, _)  = rtlSim.stepSingle(rInCE, rStCE)
          val (fN, _)  = fpgaSim.stepSingle(fInCE, fStCE)
          for i <- 0 until numRtlS do if rN(i) then rtlSigs(i)(wordSlot) |= bitMask
          for i <- 0 until numFpgaS do if fN(i) then fpgaSigs(i)(wordSlot) |= bitMask

      // Build valid-bit mask for the final partial CEGAR word
      val lastWordMask: Long =
        if cegarSamples.isEmpty then -1L
        else
          val rem = cegarSamples.size % 64
          if rem == 0 then -1L else (1L << rem) - 1L

      def maskSig(sig: Array[Long]): Vector[Long] =
        val v = sig.clone()
        if cegarSamples.nonEmpty then v(v.length - 1) &= lastWordMask
        v.toVector

      def invSig(sig: Vector[Long]): Vector[Long] =
        val arr = sig.toArray
        var i   = 0
        while i < arr.length do { arr(i) = ~arr(i); i += 1 }
        if cegarSamples.nonEmpty then arr(arr.length - 1) &= lastWordMask
        arr.toVector

      val zeroSig = Vector.fill(wordsPerSig)(0L)
      val onesSig = invSig(zeroSig)

      val fpgaBySig = mutable.HashMap.empty[Vector[Long], mutable.ArrayBuffer[Int]]
      val fpgaNorm  = Array.tabulate(numFpgaS)(i => maskSig(fpgaSigs(i)))
      for i <- 0 until numFpgaS do fpgaBySig.getOrElseUpdate(fpgaNorm(i), mutable.ArrayBuffer.empty) += i

      // ---- Step 2: Pure Semantic Candidate Classification (Signature + Sensitivity + COI + Structural Replicas) ----
      val nextMappings        = Array.ofDim[RtlBitMapping](numRtlS)
      val matchedFpga         = mutable.HashSet.empty[Int]
      val unmatchedRtl        = mutable.ArrayBuffer.empty[Int]
      val fallbackDirectMatch = mutable.HashMap.empty[Int, RtlBitMapping]
      val constSigRtl         = mutable.ArrayBuffer.empty[Int]

      def coiOverlap(rIdx: Int, fIdx: Int): Int =
        (rtlOutCoiSet(rIdx) intersect fpgaOutCoiSet(fIdx)).size

      def inCoiOverlap(rIdx: Int, fIdx: Int): Int =
        (rtlNextInCoi(rIdx) intersect fpgaNextInCoi(fIdx)).size

      def isStructuralReplica(fi: Int, best: Int): Boolean =
        fi != best && !matchedFpga.contains(fi) &&
          !fpgaTs.nodes(fpgaTs.nextStates(best)).isInstanceOf[BoolOp.Const] &&
          sameNextStateUpToSelf(fpgaTs, fi, best) &&
          fpgaTs.states(fi).initVal == fpgaTs.states(best).initVal

      for rIdx <- 0 until numRtlS do
        val rInfo = rtlTs.states(rIdx)
        if !liveRtlStates.contains(rIdx) then nextMappings(rIdx) = RtlBitMapping.Dead("structurally outside output COI")
        else if confirmedRetimed.contains(rIdx) then nextMappings(rIdx) = RtlBitMapping.Retimed(-1)
        else
          val rs = maskSig(rtlSigs(rIdx))
          if rs == zeroSig || rs == onesSig then constSigRtl += rIdx
          else
            val dirCands = fpgaBySig.getOrElse(rs, mutable.ArrayBuffer.empty).map(fi => (fi, false)).toVector
            val invCands = fpgaBySig.getOrElse(invSig(rs), mutable.ArrayBuffer.empty).map(fi => (fi, true)).toVector
            val allCands = dirCands ++ invCands
            if allCands.nonEmpty then
              val sorted        = allCands.sortBy { case (fi, isInv) =>
                val sensEq = rtlStateSens(rIdx).nonEmpty && rtlStateSens(rIdx) == fpgaStateSens(fi)
                (
                  if sensEq then 0 else 1,
                  if coiOverlap(rIdx, fi) > 0 then 0 else 1,
                  if !matchedFpga.contains(fi) then 0 else 1,
                  if fpgaOutCoiSet(fi) == rtlOutCoiSet(rIdx) then 0 else 1,
                  -coiOverlap(rIdx, fi),
                  -inCoiOverlap(rIdx, fi),
                  if fpgaTs.states(fi).module == rInfo.module then 0 else 1,
                  if isInv then 1 else 0
                )
              }
              val (best, isInv) = sorted.head
              val samePolCands  = if isInv then invCands.map(_._1) else dirCands.map(_._1)
              val repIds        = samePolCands.filter(fi => isStructuralReplica(fi, best))
              val reps          = repIds.map(fpgaTs.states(_).name)
              val m             =
                if isInv then RtlBitMapping.Inverted(best, fpgaTs.states(best).name, reps)
                else RtlBitMapping.Direct(best, fpgaTs.states(best).name, reps)
              // If this RTL FF directly feeds shared outputs, yet EVERY signature-matching FPGA FF is already claimed
              // by another RTL FF and has zero overlap with this RTL FF's output COI, defer to BoolDecode first
              // (handles an FSM bit whose trace coincidentally equals an unrelated data FF) with `m` as fallback.
              if rtlOutCoiSet(rIdx).nonEmpty && matchedFpga.contains(best) && coiOverlap(rIdx, best) == 0 then
                fallbackDirectMatch(rIdx) = m
                unmatchedRtl += rIdx
              else
                matchedFpga += best
                repIds.foreach(matchedFpga += _)
                nextMappings(rIdx) = m
            else unmatchedRtl += rIdx

      // Resolve constant-signature RTL FFs (either truly pruned -> Const, or unpruned rarely-toggling / non-folded
      // physical FFs still present in `fpgaTs`). Disambiguate purely by 1-step output sensitivity + output COI +
      // next-state input COI (smallest output-COI first so exact 1-to-1 FFs claim their physical FF before Const).
      val sortedConstRtl = constSigRtl.sortBy(rIdx =>
        (if isStructurallyConstRtl(rIdx).isDefined then 1 else 0, rtlOutCoiSet(rIdx).size, rIdx)
      )
      for rIdx <- sortedConstRtl do
        val rInfo       = rtlTs.states(rIdx)
        val rs          = maskSig(rtlSigs(rIdx))
        val structConst = isStructurallyConstRtl(rIdx).isDefined
        def eligibleCoi(fi: Int): Boolean =
          if structConst then fpgaOutCoiSet(fi).nonEmpty && fpgaOutCoiSet(fi) == rtlOutCoiSet(rIdx)
          else coiOverlap(rIdx, fi) > 0
        val dirCands      = fpgaBySig
          .getOrElse(rs, mutable.ArrayBuffer.empty)
          .filter(fi => !matchedFpga.contains(fi) && eligibleCoi(fi))
          .toVector
        val invCands      = fpgaBySig
          .getOrElse(invSig(rs), mutable.ArrayBuffer.empty)
          .filter(fi => !matchedFpga.contains(fi) && eligibleCoi(fi))
          .toVector
        val allConstCands = dirCands.map(fi => (fi, false)) ++ invCands.map(fi => (fi, true))
        if allConstCands.nonEmpty then
          val (best, isInv) = allConstCands.maxBy { case (fi, isInv) =>
            (
              rtlStateSens(rIdx).nonEmpty && rtlStateSens(rIdx) == fpgaStateSens(fi),
              fpgaOutCoiSet(fi) == rtlOutCoiSet(rIdx),
              coiOverlap(rIdx, fi),
              rtlNextInCoi(rIdx) == fpgaNextInCoi(fi),
              inCoiOverlap(rIdx, fi),
              fpgaTs.states(fi).module == rInfo.module,
              !isInv
            )
          }
          matchedFpga += best
          val samePolSig    = if isInv then invSig(rs) else rs
          val reps          = fpgaBySig
            .getOrElse(samePolSig, mutable.ArrayBuffer.empty)
            .filter(fi => isStructuralReplica(fi, best))
            .toVector
          reps.foreach(matchedFpga += _)
          val repNames      = reps.map(fpgaTs.states(_).name)
          nextMappings(rIdx) =
            if isInv then RtlBitMapping.Inverted(best, fpgaTs.states(best).name, repNames)
            else RtlBitMapping.Direct(best, fpgaTs.states(best).name, repNames)
        else nextMappings(rIdx) = RtlBitMapping.Const(rs == onesSig)

      // Unified multi-bit Boolean support minimization (handles one-hot, Gray, Johnson, and arbitrary shared-bit
      // re-encodings uniformly in ONE pass over COI-prioritized active FPGA signature classes!).
      val allActiveFpga =
        (0 until numFpgaS)
          .filter(fi => fpgaNorm(fi) != zeroSig && fpgaNorm(fi) != onesSig)
          .toVector

      for rIdx <- unmatchedRtl do
        val rInfo          = rtlTs.states(rIdx)
        val ranked         = allActiveFpga.sortBy { fi =>
          val ov = coiOverlap(rIdx, fi)
          (
            if ov > 0 then 0 else 1,
            if !matchedFpga.contains(fi) then 0 else 1,
            -ov,
            -inCoiOverlap(rIdx, fi),
            if fpgaTs.states(fi).module == rInfo.module then 0 else 1
          )
        }
        val seenSigClasses = mutable.HashSet.empty[Vector[Long]]
        val pool           = mutable.ArrayBuffer.empty[Int]
        for fi <- ranked if pool.size < cfg.maxFsmConeBits do
          val s    = fpgaNorm(fi)
          val invS = invSig(s)
          if !seenSigClasses.contains(s) && !seenSigClasses.contains(invS) then
            seenSigClasses += s
            pool += fi
        val decoded        = synthesizeBoolDecode(rtlSigs(rIdx), fpgaSigs, pool.toVector, wordsPerSig, lastWordMask)
        decoded match
          case Some((usedIdxs, minterms)) =>
            nextMappings(rIdx) = RtlBitMapping.BoolDecode(
              fpgaStateIndices = usedIdxs,
              fpgaCellNames = usedIdxs.map(fpgaTs.states(_).name),
              minterms = minterms
            )
          case None                       =>
            fallbackDirectMatch.get(rIdx) match
              case Some(fb) => nextMappings(rIdx) = fb
              case None     =>
                confirmedRetimed += rIdx
                nextMappings(rIdx) = RtlBitMapping.Retimed(-1)

      curMappings = nextMappings.toVector

      // ---- Step 3: Formal 1-Cycle Inductive LEC in Z3 ----
      val (outOk, stOk, failingStates, ceOpt, invGroups) =
        verifyOneCycleLecZ3(
          rtlTs,
          fpgaTs,
          sharedIn,
          sharedOut,
          curMappings,
          foldedShellIns,
          fpgaSigs,
          wordsPerSig,
          lastWordMask,
          cfg
        )
      lecProvenOutCnt = outOk
      lecProvenStCnt = stOk
      curFsmInvariants = invGroups.map { case (grp, codes) =>
        FsmCodeInvariant(grp, grp.map(fpgaTs.states(_).name), codes)
      }

      if failingStates.isEmpty && outOk == sharedOut.size then converged = true
      else
        ceOpt match
          case Some((fStCE, inCE)) if cegarIter < cfg.maxCegarRounds =>
            // Check whether CE splits any currently mapped bit or confirms true cross-cycle retiming
            val alreadySeen = cegarSamples.exists { case (s, in) =>
              java.util.Arrays.equals(s, fStCE) && java.util.Arrays.equals(in, inCE)
            }
            if alreadySeen then
              failingStates.foreach(confirmedRetimed += _)
              if failingStates.isEmpty then converged = true
            else cegarSamples += ((fStCE, inCE))
          case _                                                     =>
            failingStates.foreach(confirmedRetimed += _)
            converged = true

      // Never leave refuted mappings in `curMappings` when exiting the CEGAR loop!
      if converged && confirmedRetimed.exists(i => !curMappings(i).isInstanceOf[RtlBitMapping.Retimed]) then
        curMappings = curMappings.zipWithIndex.map { case (m, i) =>
          if confirmedRetimed.contains(i) then RtlBitMapping.Retimed(-1) else m
        }
        val (reOutOk, reStOk, reFail, _, reInvGroups) = verifyOneCycleLecZ3(
          rtlTs,
          fpgaTs,
          sharedIn,
          sharedOut,
          curMappings,
          foldedShellIns,
          fpgaSigs,
          wordsPerSig,
          lastWordMask,
          cfg
        )
        if reFail.nonEmpty then
          reFail.foreach(confirmedRetimed += _)
          curMappings = curMappings.zipWithIndex.map { case (m, i) =>
            if confirmedRetimed.contains(i) then RtlBitMapping.Retimed(-1) else m
          }
          lecProvenOutCnt = reOutOk
          lecProvenStCnt = reStOk
          curFsmInvariants = Vector.empty
        else
          lecProvenOutCnt = reOutOk
          lecProvenStCnt = reStOk
          curFsmInvariants = reInvGroups.map { case (grp, codes) =>
            FsmCodeInvariant(grp, grp.map(fpgaTs.states(_).name), codes)
          }

    // ---- Step 4: Partition any confirmed retimed RTL states into minimal Local Retiming Islands ----
    val retimedList              =
      (0 until rtlTs.states.size).filter(i => curMappings(i).isInstanceOf[RtlBitMapping.Retimed]).toVector
    val (finalMappings, islands) = buildRetimingIslands(rtlTs, sharedOut, curMappings, retimedList)

    ZoomieRtlMap(
      rtlModule = rtlTs.name,
      fpgaModule = fpgaTs.name,
      rtlStateNames = rtlTs.states.map(_.name),
      fpgaStateNames = fpgaTs.states.map(_.name),
      sharedInputs = sharedIn,
      sharedOutputs = sharedOut,
      mappings = finalMappings,
      retimingIslands = islands,
      cegarIterations = cegarIter,
      lecProvenOutputs = lecProvenOutCnt,
      lecTotalOutputs = sharedOut.size,
      lecProvenStates = lecProvenStCnt,
      deadStates = finalMappings.count(_.isInstanceOf[RtlBitMapping.Dead]),
      retimedStates = finalMappings.count(_.isInstanceOf[RtlBitMapping.Retimed]),
      fsmInvariants = curFsmInvariants,
      foldedShellInputs = foldedShellIns
    )

  /** Checks if an unmatched RTL bit is a deterministic Boolean function of `pool` physical FF bits across all samples,
    * greedily pruning redundant support bits and returning `(minimalUsedFpgaIndices, minterms)` if exact (handles FSM
    * one-hot / Gray / arbitrary re-encoding!).
    */
  private def synthesizeBoolDecode(
    rSig:         Array[Long],
    fpgaSigs:     Array[Array[Long]],
    pool:         Vector[Int],
    wordsPerSig:  Int,
    lastWordMask: Long
  ): Option[(Vector[Int], Vector[Int])] =
    def buildTable(cands: Vector[Int]): Option[Vector[Int]] =
      if cands.isEmpty || cands.size > 12 then None
      else
        val table = mutable.HashMap.empty[Int, Boolean]
        var ok    = true
        var w     = 0
        while w < wordsPerSig && ok do
          val validBits = if w == wordsPerSig - 1 then lastWordMask else -1L
          val rWord     = rSig(w)
          var bit       = 0
          while bit < 64 && ok do
            val m = 1L << bit
            if (validBits & m) != 0L then
              var code = 0
              var k    = 0
              while k < cands.size do
                if (fpgaSigs(cands(k))(w) & m) != 0L then code |= (1 << k)
                k += 1
              val rVal = (rWord & m) != 0L
              table.get(code) match
                case Some(prev) if prev != rVal => ok = false
                case None                       => table(code) = rVal
                case _                          => ()
            bit += 1
          w += 1
        if !ok || table.isEmpty then None
        else Some(table.collect { case (code, true) => code }.toVector.sorted)

    buildTable(pool).map { initMinterms =>
      // Greedily drop redundant support bits (lowest-priority first) while preserving a conflict-free truth table.
      var curPool = pool
      var curMins = initMinterms
      var idx     = curPool.size - 1
      while idx >= 0 && curPool.size > 1 do
        val reduced = curPool.patch(idx, Nil, 1)
        buildTable(reduced) match
          case Some(mins) =>
            curPool = reduced
            curMins = mins
          case None       => ()
        idx -= 1
      (curPool, curMins)
    }

  /** Emits a Z3 SMT-LIB2 1-cycle inductive LEC query checking:
    *   1. All mapped RTL states satisfy `Next_RTL(r_i) == Phi_i(Next_FPGA(s, in))`
    *   2. All shared outputs satisfy `Out_RTL(Phi(s), in) == Out_FPGA(s, in)` (when no retimed states are in COI)
    *   3. Every observed reachable-code invariant on a `BoolDecode` cone's unmatched next-state closure holds
    *      inductively (`init in C` AND `C(fs) => C(fns)`), with zero cell-name hardcoding!
    * Returns `(provenOutputCount, provenStateCount, failingRtlStateIndices, counterexampleOpt)`.
    */
  private def verifyOneCycleLecZ3(
    rtlTs:          BooleanTransitionSystem,
    fpgaTs:         BooleanTransitionSystem,
    sharedIn:       Vector[(Int, Int, String)],
    sharedOut:      Vector[(Int, Int, String)],
    mappings:       Vector[RtlBitMapping],
    foldedShellIns: Map[Int, Boolean],
    fpgaSigs:       Array[Array[Long]],
    wordsPerSig:    Int,
    lastWordMask:   Long,
    cfg:            Config
  ): (Int, Int, Vector[Int], Option[(Array[Boolean], Array[Boolean])], Vector[(Vector[Int], Vector[Int])]) =
    val retimedSet = mappings.zipWithIndex.collect { case (RtlBitMapping.Retimed(_), idx) => idx }.toSet
    val mappedIdx  = mappings.zipWithIndex.collect {
      case (m, idx) if !m.isInstanceOf[RtlBitMapping.Dead] && !m.isInstanceOf[RtlBitMapping.Retimed] => idx
    }

    // Filter outputs & mapped states whose RTL COI does NOT depend on any retimed state
    val checkableStates = mappedIdx.filter { rIdx =>
      (stateConeOf(rtlTs, Seq(rtlTs.nextStates(rIdx))) intersect retimedSet).isEmpty
    }
    val checkableOuts   = sharedOut.filter { case (rOutIdx, _, _) =>
      (stateConeOf(rtlTs, Seq(rtlTs.outputs(rOutIdx)._2)) intersect retimedSet).isEmpty
    }

    if checkableStates.isEmpty && checkableOuts.isEmpty then return (0, 0, Vector.empty, None, Vector.empty)

    val sb = new StringBuilder
    sb.append("(set-logic QF_UF)\n")

    // Deduplicate shared inputs by canonical RTL input index so Vivado replicated alias ports share ONE Z3 variable!
    val uniqueRtlIns    = sharedIn.map(_._1).distinct
    val rtlInToGroupIdx = uniqueRtlIns.zipWithIndex.toMap
    val fpgaInToGroup   = sharedIn.map { case (ri, fi, _) => fi -> rtlInToGroupIdx(ri) }.toMap

    // Declare free variables for FPGA present states and unique shared inputs
    for i <- fpgaTs.states.indices do sb.append(s"(declare-const fs_$i Bool)\n")
    for g <- uniqueRtlIns.indices do
      sb.append(s"(declare-const in_$g Bool)\n")
      foldedShellIns.get(uniqueRtlIns(g)).foreach { constV =>
        sb.append(s"(assert (= in_$g ${if constV then "true" else "false"}))\n")
      }

    // Helper: SMT expression for `Phi(s)` of mapping `m` using state var prefix `p`
    def mappingExpr(m: RtlBitMapping, varPrefix: String): String = m match
      case RtlBitMapping.Const(v)                           => if v then "true" else "false"
      case RtlBitMapping.Direct(fi, _, _)                   => s"${varPrefix}_$fi"
      case RtlBitMapping.Inverted(fi, _, _)                 => s"(not ${varPrefix}_$fi)"
      case RtlBitMapping.BoolDecode(fis, _, ms)             =>
        if ms.isEmpty then "false"
        else
          val terms = ms.map { code =>
            val lits = fis.zipWithIndex.map { case (fi, pos) =>
              if ((code >>> pos) & 1) != 0 then s"${varPrefix}_$fi" else s"(not ${varPrefix}_$fi)"
            }
            if lits.size == 1 then lits.head else s"(and ${lits.mkString(" ")})"
          }
          if terms.size == 1 then terms.head else s"(or ${terms.mkString(" ")})"
      case RtlBitMapping.Dead(_) | RtlBitMapping.Retimed(_) => "false"

    def codeSetExpr(fis: Vector[Int], codes: Vector[Int], varPrefix: String): String =
      if codes.isEmpty then "false"
      else
        val clauses = codes.map { code =>
          val lits = fis.zipWithIndex.map { case (fi, pos) =>
            if ((code >>> pos) & 1) != 0 then s"${varPrefix}_$fi" else s"(not ${varPrefix}_$fi)"
          }
          if lits.size == 1 then lits.head else s"(and ${lits.mkString(" ")})"
        }
        if clauses.size == 1 then clauses.head else s"(or ${clauses.mkString(" ")})"

    // Generic, formally-proven inductive reachable-code invariants for BoolDecode FSM cones (1-hot, Gray, custom):
    // Close each BoolDecode cone over unmatched FPGA next-state dependencies, collect all observed codes (including
    // initial reset/power-on state so induction base case holds), assert C(fs), and inductively verify C(fns)!
    val directMappedFpga = mappings.flatMap {
      case RtlBitMapping.Direct(fi, _, reps)   => fi +: reps.flatMap(fpgaTs.stateIndex.get)
      case RtlBitMapping.Inverted(fi, _, reps) => fi +: reps.flatMap(fpgaTs.stateIndex.get)
      case _                                   => Vector.empty
    }.toSet
    val rawDecodeCones   = mappings.collect { case RtlBitMapping.BoolDecode(fis, _, _) => fis }.distinct
    val closedInvGroups  = mutable.ArrayBuffer.empty[Vector[Int]]
    for seed <- rawDecodeCones if seed.nonEmpty do
      val grp   = mutable.LinkedHashSet.from(seed)
      val queue = mutable.Queue.from(seed)
      var ok    = grp.size <= 12
      while queue.nonEmpty && ok do
        val u = queue.dequeue()
        for dep <- stateConeOf(fpgaTs, Seq(fpgaTs.nextStates(u))) do
          if !directMappedFpga.contains(dep) && !grp.contains(dep) then
            if grp.size < 12 then
              grp += dep
              queue.enqueue(dep)
            else ok = false
      if ok && grp.size >= 2 then
        val sorted = grp.toVector.sorted
        if !closedInvGroups.contains(sorted) then closedInvGroups += sorted

    val inductiveInvGroups = mutable.ArrayBuffer.empty[(Vector[Int], Vector[Int])]
    for grp <- closedInvGroups do
      val obs      = mutable.HashSet.empty[Int]
      // Base case: include power-on initial state code
      var initCode = 0
      for (fi, pos) <- grp.zipWithIndex do if fpgaTs.states(fi).initVal then initCode |= (1 << pos)
      obs += initCode
      var w        = 0
      while w < wordsPerSig && obs.size <= 64 do
        val validBits = if w == wordsPerSig - 1 then lastWordMask else -1L
        var bit       = 0
        while bit < 64 && obs.size <= 64 do
          val m = 1L << bit
          if (validBits & m) != 0L then
            var code = 0
            var k    = 0
            while k < grp.size do
              if (fpgaSigs(grp(k))(w) & m) != 0L then code |= (1 << k)
              k += 1
            obs += code
          bit += 1
        w += 1
      if obs.nonEmpty && obs.size < (1 << grp.size) && obs.size <= 64 then
        val codes = obs.toVector.sorted
        sb.append(s"(assert ${codeSetExpr(grp, codes, "fs")})\n")
        inductiveInvGroups += ((grp, codes))

    // Add trivially inductive structural constant-FF invariants of `fpgaTs`:
    // If `nextStates(fi) == Const(v)` and `initVal(fi) == v`, then `Q_fi(t) == v` holds on every reachable state!
    for fi <- fpgaTs.states.indices do
      fpgaTs.nodes(fpgaTs.nextStates(fi)) match
        case BoolOp.Const(v) if fpgaTs.states(fi).initVal == v =>
          sb.append(s"(assert (= fs_$fi ${if v then "true" else "false"}))\n")
        case _                                                 => ()

    // Add high-fanout replica equality invariants (`fs_rep == fs_primary`), also checked inductively below!
    val replicaPairs     = mutable.ArrayBuffer.empty[(Int, Int)] // (repFpgaIdx, primaryFpgaIdx)
    for m <- mappings do
      m match
        case RtlBitMapping.Direct(prim, _, reps)   =>
          for rn <- reps do fpgaTs.stateIndex.get(rn).foreach(ri => replicaPairs += ((ri, prim)))
        case RtlBitMapping.Inverted(prim, _, reps) =>
          for rn <- reps do fpgaTs.stateIndex.get(rn).foreach(ri => replicaPairs += ((ri, prim)))
        case _                                     => ()
    val distinctReplicas = replicaPairs.distinct.toVector
    for (repIdx, primIdx) <- distinctReplicas do sb.append(s"(assert (= fs_$repIdx fs_$primIdx))\n")

    // Emit needed FPGA DAG nodes
    val neededFpgaRoots = mutable.ArrayBuffer.empty[Int]
    for (_, fOutIdx, _) <- checkableOuts do neededFpgaRoots += fpgaTs.outputs(fOutIdx)._2
    for (repIdx, primIdx) <- distinctReplicas do
      neededFpgaRoots += fpgaTs.nextStates(repIdx)
      neededFpgaRoots += fpgaTs.nextStates(primIdx)
    for (grp, _) <- inductiveInvGroups do grp.foreach(fi => neededFpgaRoots += fpgaTs.nextStates(fi))
    for rIdx <- checkableStates do
      mappings(rIdx) match
        case RtlBitMapping.Direct(fi, _, _)      => neededFpgaRoots += fpgaTs.nextStates(fi)
        case RtlBitMapping.Inverted(fi, _, _)    => neededFpgaRoots += fpgaTs.nextStates(fi)
        case RtlBitMapping.BoolDecode(fis, _, _) => fis.foreach(fi => neededFpgaRoots += fpgaTs.nextStates(fi))
        case _                                   => ()

    emitDagSmt(
      sb = sb,
      ts = fpgaTs,
      roots = neededFpgaRoots,
      prefix = "fn",
      inputExpr = fi => fpgaInToGroup.get(fi).map(g => s"in_$g").getOrElse("false"),
      stateExpr = fi => s"fs_$fi"
    )
    // Define `fns_i` aliases for FPGA next-states referenced by mappings & inductive invariants
    val referencedNextF = mutable.HashSet.empty[Int]
    for (grp, _) <- inductiveInvGroups do referencedNextF ++= grp
    for rIdx <- checkableStates do
      mappings(rIdx) match
        case RtlBitMapping.Direct(fi, _, _)      => referencedNextF += fi
        case RtlBitMapping.Inverted(fi, _, _)    => referencedNextF += fi
        case RtlBitMapping.BoolDecode(fis, _, _) => referencedNextF ++= fis
        case _                                   => ()
    for fi <- referencedNextF.toVector.sorted do
      sb.append(s"(define-fun fns_$fi () Bool fn_${fpgaTs.nextStates(fi)})\n")

    // Emit needed RTL DAG nodes (substituting `rs_i = Phi_i(fs)`)
    val neededRtlRoots = mutable.ArrayBuffer.empty[Int]
    for (rOutIdx, _, _) <- checkableOuts do neededRtlRoots += rtlTs.outputs(rOutIdx)._2
    for rIdx <- checkableStates do neededRtlRoots += rtlTs.nextStates(rIdx)

    emitDagSmt(
      sb = sb,
      ts = rtlTs,
      roots = neededRtlRoots,
      prefix = "rn",
      inputExpr = ri => rtlInToGroupIdx.get(ri).map(g => s"in_$g").getOrElse("false"),
      stateExpr = ri => mappingExpr(mappings(ri), "fs")
    )

    // Mismatch flags for every checked output, mapped state, replica, and inductive code-set invariant
    val diffNames = mutable.ArrayBuffer.empty[String]
    for ((rOutIdx, fOutIdx, _), k) <- checkableOuts.zipWithIndex do
      val dName = s"diff_o_$k"
      sb.append(s"(define-fun $dName () Bool (xor rn_${rtlTs.outputs(rOutIdx)._2} fn_${fpgaTs.outputs(fOutIdx)._2}))\n")
      diffNames += dName

    for rIdx <- checkableStates do
      val dName = s"diff_s_$rIdx"
      val rhs   = mappingExpr(mappings(rIdx), "fns")
      sb.append(s"(define-fun $dName () Bool (xor rn_${rtlTs.nextStates(rIdx)} $rhs))\n")
      diffNames += dName

    for ((repIdx, primIdx), k) <- distinctReplicas.zipWithIndex do
      val dName = s"diff_rep_$k"
      sb.append(s"(define-fun $dName () Bool (xor fn_${fpgaTs.nextStates(repIdx)} fn_${fpgaTs.nextStates(primIdx)}))\n")
      diffNames += dName

    for ((grp, codes), k) <- inductiveInvGroups.zipWithIndex do
      val dName = s"diff_inv_$k"
      sb.append(s"(define-fun $dName () Bool (not ${codeSetExpr(grp, codes, "fns")}))\n")
      diffNames += dName

    // Induction base-case check: `rtl.initVal == Phi(fpga.initVal)` at power-on, OR (for synchronous-reset RTL
    // whose uninitialized `reg` starts at 0 while FPGA `FDSE`/`FDRE` INIT matches the synchronous reset value)
    // `rtlNext(reset=1) == Phi(fpgaNext(reset=1))` on the canonical synchronous reset cycle!
    val fpgaInitBits   = Array.tabulate(fpgaTs.states.size)(i => fpgaTs.states(i).initVal)
    val rtlResetInIdx  = rtlTs.inputs.indexWhere(n => n == "reset[0]" || n == "rst[0]")
    val fpgaResetInIdx = fpgaTs.inputs.indexWhere(n => n == "reset[0]" || n == "rst[0]")
    val resetStepPair  =
      if rtlResetInIdx >= 0 && fpgaResetInIdx >= 0 then
        val rSim           = new BitSimEvaluator(rtlTs)
        val fSim           = new BitSimEvaluator(fpgaTs)
        val rIn            = new Array[Boolean](rtlTs.inputs.size)
        val fIn            = new Array[Boolean](fpgaTs.inputs.size)
        for (ri, v) <- foldedShellIns do rIn(ri) = v
        for (ri, fi, _) <- sharedIn do foldedShellIns.get(ri).foreach(v => fIn(fi) = v)
        rIn(rtlResetInIdx) = true
        fIn(fpgaResetInIdx) = true
        val rInit          = Array.tabulate(rtlTs.states.size)(i => rtlTs.states(i).initVal)
        val (rAfterRst, _) = rSim.stepSingle(rIn, rInit)
        val (fAfterRst, _) = fSim.stepSingle(fIn, fpgaInitBits)
        Some((rAfterRst, fAfterRst))
      else None

    val baseBadStates    = checkableStates.filter { rIdx =>
      val powOk = rtlTs.states(rIdx).initVal == evalMappingBit(mappings(rIdx), fpgaInitBits)
      val rstOk = resetStepPair.exists { case (rAfterRst, fAfterRst) =>
        rAfterRst(rIdx) == evalMappingBit(mappings(rIdx), fAfterRst)
      }
      !powOk && !rstOk
    }
    val badReplicaPairs  = distinctReplicas.filter { case (repIdx, primIdx) =>
      val powOk = fpgaTs.states(repIdx).initVal == fpgaTs.states(primIdx).initVal
      val rstOk = resetStepPair.exists { case (_, fAfterRst) => fAfterRst(repIdx) == fAfterRst(primIdx) }
      !powOk && !rstOk
    }
    val baseBadReplicas  = badReplicaPairs.nonEmpty
    val badRepIdxSet     = badReplicaPairs.map(_._1).toSet
    val baseBadRepStates = checkableStates.filter { rIdx =>
      mappings(rIdx) match
        case RtlBitMapping.Direct(_, _, reps)   =>
          reps.exists(rn => fpgaTs.stateIndex.get(rn).exists(badRepIdxSet.contains))
        case RtlBitMapping.Inverted(_, _, reps) =>
          reps.exists(rn => fpgaTs.stateIndex.get(rn).exists(badRepIdxSet.contains))
        case _                                  => false
    }
    val allBaseBad       =
      if baseBadReplicas && baseBadRepStates.isEmpty && baseBadStates.isEmpty then checkableStates
      else (baseBadStates ++ baseBadRepStates).distinct

    val invVec = inductiveInvGroups.toVector
    if diffNames.isEmpty then
      val provenInvs = if allBaseBad.isEmpty then invVec else Vector.empty
      return (checkableOuts.size, checkableStates.size - allBaseBad.size, allBaseBad, None, provenInvs)

    val anyDiff = if diffNames.size == 1 then diffNames.head else s"(or ${diffNames.mkString(" ")})"
    sb.append(s"(assert $anyDiff)\n")
    sb.append("(check-sat)\n")
    val getVars =
      (fpgaTs.states.indices.map(i => s"fs_$i") ++ uniqueRtlIns.indices.map(g => s"in_$g") ++ diffNames).mkString(" ")
    sb.append(s"(get-value ($getVars))\n")

    val res = Z3SmtRunner.run(sb.toString(), cfg.z3Path, cfg.z3TimeoutMs)
    res.status match
      case "unsat"                        =>
        if allBaseBad.isEmpty then (checkableOuts.size, checkableStates.size, Vector.empty, None, invVec)
        else
          // Inductive step held, but power-on base case failed on `baseBadStates` / mismatched-init replicas!
          (checkableOuts.size, checkableStates.size - allBaseBad.size, allBaseBad, None, Vector.empty)
      case "sat"                          =>
        val fStCE     = Array.tabulate(fpgaTs.states.size)(i => res.model.getOrElse(s"fs_$i", false))
        val inCE      = Array.tabulate(uniqueRtlIns.size)(g => res.model.getOrElse(s"in_$g", false))
        val stepBadSt = checkableStates.filter(rIdx => res.model.getOrElse(s"diff_s_$rIdx", false))
        val badSt     = (stepBadSt ++ allBaseBad).distinct
        val badO      = checkableOuts.indices.count(k => res.model.getOrElse(s"diff_o_$k", false))
        // Never emit unproven invariants when the inductive query returned `sat`!
        (checkableOuts.size - badO, checkableStates.size - badSt.size, badSt, Some((fStCE, inCE)), Vector.empty)
      case err if err.startsWith("error") =>
        throw new IllegalStateException(s"ZoomieRtlAligner: Z3 1-cycle LEC query failed: $err")
      case _                              =>
        // `unknown` / `timeout`: conservatively reject all unchecked states and invariants (never report proven!)
        (0, 0, checkableStates, None, Vector.empty)

  /** Emits reachable DAG nodes in topological order as SMT-LIB2 `define-fun`s. */
  private[snapshot] def emitDagSmt(
    sb:        StringBuilder,
    ts:        BooleanTransitionSystem,
    roots:     Iterable[Int],
    prefix:    String,
    inputExpr: Int => String,
    stateExpr: Int => String
  ): Unit =
    val needed = mutable.HashSet.empty[Int]
    val stack  = mutable.ArrayStack.empty[Int]
    roots.foreach(id => if needed.add(id) then stack.push(id))
    while stack.nonEmpty do
      val id = stack.pop()
      ts.nodes(id) match
        case BoolOp.Not(a)       => if needed.add(a) then stack.push(a)
        case BoolOp.And(a, b)    =>
          if needed.add(a) then stack.push(a)
          if needed.add(b) then stack.push(b)
        case BoolOp.Or(a, b)     =>
          if needed.add(a) then stack.push(a)
          if needed.add(b) then stack.push(b)
        case BoolOp.Xor(a, b)    =>
          if needed.add(a) then stack.push(a)
          if needed.add(b) then stack.push(b)
        case BoolOp.Mux(s, t, f) =>
          if needed.add(s) then stack.push(s)
          if needed.add(t) then stack.push(t)
          if needed.add(f) then stack.push(f)
        case _                   => ()

    for id <- needed.toVector.sorted do
      val expr = ts.nodes(id) match
        case BoolOp.Const(v)     => if v then "true" else "false"
        case BoolOp.Input(idx)   => inputExpr(idx)
        case BoolOp.State(idx)   => stateExpr(idx)
        case BoolOp.Not(a)       => s"(not ${prefix}_$a)"
        case BoolOp.And(a, b)    => s"(and ${prefix}_$a ${prefix}_$b)"
        case BoolOp.Or(a, b)     => s"(or ${prefix}_$a ${prefix}_$b)"
        case BoolOp.Xor(a, b)    => s"(xor ${prefix}_$a ${prefix}_$b)"
        case BoolOp.Mux(s, t, f) => s"(ite ${prefix}_$s ${prefix}_$t ${prefix}_$f)"
      sb.append(s"(define-fun ${prefix}_$id () Bool $expr)\n")

  /** Groups retimed RTL state bits into connected components (local retiming islands) based on shared next-state /
    * output observation cones so $k$-cycle BMC solves each small island independently in milliseconds!
    */
  private def buildRetimingIslands(
    rtlTs:       BooleanTransitionSystem,
    sharedOut:   Vector[(Int, Int, String)],
    mappings:    Vector[RtlBitMapping],
    retimedList: Vector[Int]
  ): (Vector[RtlBitMapping], Vector[RetimingIsland]) =
    if retimedList.isEmpty then (mappings, Vector.empty)
    else
      val retimedSet = retimedList.toSet
      val parent     = mutable.HashMap(retimedList.map(i => i -> i)*)
      def find(x: Int):          Int  =
        var cur = x
        while parent(cur) != cur do cur = parent(cur)
        parent(x) = cur
        cur
      def union(a: Int, b: Int): Unit =
        val ra = find(a)
        val rb = find(b)
        if ra != rb then parent(ra) = rb

      // Connect two retimed states if one feeds the other or they share an observed output / mapped next-state
      for r <- retimedList do
        val deps = stateConeOf(rtlTs, Seq(rtlTs.nextStates(r))) intersect retimedSet
        for d <- deps do union(r, d)

      val mappedNextCones = mappings.zipWithIndex.collect {
        case (m, idx) if !m.isInstanceOf[RtlBitMapping.Dead] && !m.isInstanceOf[RtlBitMapping.Retimed] =>
          val cone = stateConeOf(rtlTs, Seq(rtlTs.nextStates(idx))) intersect retimedSet
          (idx, cone)
      }.filter(_._2.nonEmpty)

      for (_, cone) <- mappedNextCones do
        val h = cone.head
        cone.foreach(x => union(h, x))

      val outCones = sharedOut.map { case (rOutIdx, _, name) =>
        val cone = stateConeOf(rtlTs, Seq(rtlTs.outputs(rOutIdx)._2)) intersect retimedSet
        (name, cone)
      }.filter(_._2.nonEmpty)

      for (_, cone) <- outCones do
        val h = cone.head
        cone.foreach(x => union(h, x))

      val groups  = retimedList.groupBy(find).values.toVector.sortBy(_.min)
      val outMap  = mappings.toArray
      val islands = groups.zipWithIndex.map { case (idxs, islId) =>
        val idxSet  = idxs.toSet
        idxs.foreach(i => outMap(i) = RtlBitMapping.Retimed(islId))
        val obsOuts = outCones.filter(x => (x._2 intersect idxSet).nonEmpty).map(_._1)
        val obsMap  = mappedNextCones.filter(x => (x._2 intersect idxSet).nonEmpty).map(_._1)
        RetimingIsland(
          islandId = islId,
          rtlStateIndices = idxs.sorted,
          rtlStateNames = idxs.sorted.map(rtlTs.states(_).name),
          observedOutputs = obsOuts,
          observedMappedStates = obsMap
        )
      }
      (outMap.toVector, islands)
end ZoomieRtlAligner

/** Automatic $k$-cycle Z3 BMC state inverter for local retiming islands.
  *
  * Uses the exact forward trace of the physical `fpgaTs` over `[T0, T0+k)` (from real `ICAPE3` + recorded boundary
  * stimulus) to pin all mapped RTL registers and observed outputs, then solves ONLY the minimal retimed island's
  * symbolic initial state $R_{\text{island}}(T_0)$ with adaptive $k$-widening and uniqueness verification.
  */
object ZoomieBmcInverter:
  def invert(
    rtlTs:        BooleanTransitionSystem,
    fpgaTs:       BooleanTransitionSystem,
    rtlMap:       ZoomieRtlMap,
    t0FpgaState:  Array[Boolean],
    windowInputs: Vector[Array[Boolean]], // indexed by cycle t=0..W-1; each array aligns with `rtlMap.sharedInputs`
    z3Path:       Option[String] = None,
    maxK:         Int = 16,
    z3TimeoutMs:  Int = 30000,
    fpgaBbInputs: Vector[Map[String, Boolean]] = Vector.empty
  ): ZoomieInvertedRtlState =
    val numRtlS = rtlTs.states.size
    val t0Rtl   = Array.tabulate(numRtlS)(i => ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(i), t0FpgaState))

    if rtlMap.retimingIslands.isEmpty then return ZoomieInvertedRtlState(t0Rtl, Vector.empty)
    if windowInputs.isEmpty || maxK <= 0 then
      val emptyReports = rtlMap.retimingIslands.map { island =>
        IslandBmcReport(
          island.islandId,
          island.rtlStateIndices.size,
          0,
          satisfiable = false,
          uniqueModel = false,
          Map.empty
        )
      }
      return ZoomieInvertedRtlState(t0Rtl, emptyReports)

    // 1. Check whether `fpgaTs` has any unmapped `bb:` BRAM cutpoints absent from `windowInputs`/`fpgaBbInputs`.
    val simW               = math.min(windowInputs.size, math.max(maxK, 2))
    val mappedFpgaInSet    = rtlMap.sharedInputs.map(_._2).toSet
    val unmappedFpgaBbIdxs = fpgaTs.inputs.indices.filter { fi =>
      !mappedFpgaInSet.contains(fi) && fpgaTs.inputs(fi).startsWith("bb:") &&
      (0 until simW).exists(t => t >= fpgaBbInputs.size || !fpgaBbInputs(t).contains(fpgaTs.inputs(fi)))
    }.toSet

    // Forward-simulate physical `fpgaTs` over `[0 .. simW-1]` (exact when no unmapped `bb:` cutpoints are missing;
    // when unmapped `bb:` cutpoints exist, `invertIsland` unrolls `fpgaTs` symbolically alongside `rtlTs`!).
    val fpgaSim   = new BitSimEvaluator(fpgaTs)
    val fpgaTrace = Array.ofDim[Array[Boolean]](simW + 1)
    val outTrace  = Array.ofDim[Array[Boolean]](simW)
    fpgaTrace(0) = t0FpgaState.clone()
    for t <- 0 until simW do
      val fIn           = new Array[Boolean](fpgaTs.inputs.size)
      for sIdx <- rtlMap.sharedInputs.indices do
        val (ri, fi, _) = rtlMap.sharedInputs(sIdx)
        val v           =
          rtlMap.foldedShellInputs.get(ri) match
            case Some(foldedV) => foldedV
            case None          => if sIdx < windowInputs(t).length then windowInputs(t)(sIdx) else false
        fIn(fi) = v
      if t < fpgaBbInputs.size then
        for (bbName, bbVal) <- fpgaBbInputs(t) do
          val fi = fpgaTs.inputs.indexOf(bbName)
          if fi >= 0 then fIn(fi) = bbVal
      val (fNext, fOut) = fpgaSim.stepSingle(fIn, fpgaTrace(t))
      fpgaTrace(t + 1) = fNext
      outTrace(t) = fOut

    // 2. Independently invert each local retiming island via adaptive k-cycle Z3 BMC
    val reports = rtlMap.retimingIslands.map { island =>
      invertIsland(
        rtlTs = rtlTs,
        fpgaTs = fpgaTs,
        rtlMap = rtlMap,
        island = island,
        t0FpgaState = t0FpgaState,
        fpgaTrace = fpgaTrace,
        outTrace = outTrace,
        windowInputs = windowInputs,
        fpgaBbInputs = fpgaBbInputs,
        symbolicFpgaBb = unmappedFpgaBbIdxs.nonEmpty,
        maxK = math.min(maxK, simW),
        z3Path = z3Path,
        z3TimeoutMs = z3TimeoutMs
      )
    }

    for rep <- reports; (rName, bitVal) <- rep.invertedBits do
      rtlTs.stateIndex.get(rName).foreach(idx => t0Rtl(idx) = bitVal)

    ZoomieInvertedRtlState(t0Rtl, reports)

  private def invertIsland(
    rtlTs:          BooleanTransitionSystem,
    fpgaTs:         BooleanTransitionSystem,
    rtlMap:         ZoomieRtlMap,
    island:         RetimingIsland,
    t0FpgaState:    Array[Boolean],
    fpgaTrace:      Array[Array[Boolean]],
    outTrace:       Array[Array[Boolean]],
    windowInputs:   Vector[Array[Boolean]],
    fpgaBbInputs:   Vector[Map[String, Boolean]],
    symbolicFpgaBb: Boolean,
    maxK:           Int,
    z3Path:         Option[String],
    z3TimeoutMs:    Int
  ): IslandBmcReport =
    if maxK <= 0 || windowInputs.isEmpty then
      return IslandBmcReport(
        island.islandId,
        island.rtlStateIndices.size,
        0,
        satisfiable = false,
        uniqueModel = false,
        Map.empty
      )

    val islandSet      = island.rtlStateIndices.toSet
    val rtlInToShared  = rtlMap.sharedInputs.zipWithIndex.map { case ((ri, _, _), sIdx) => ri -> sIdx }.toMap
    val fpgaInToShared = rtlMap.sharedInputs.zipWithIndex.map { case ((ri, fi, _), sIdx) => fi -> (ri, sIdx) }.toMap
    val outNameToPair  = rtlMap.sharedOutputs.map { case (rO, fO, name) => name -> (rO, fO) }.toMap
    val obsOutPairs    = island.observedOutputs.flatMap(outNameToPair.get)

    // Adaptive k-widening: k = 2, 4, 8, ... until unique model (or maxK reached)
    val kSchedule =
      val buf = mutable.ArrayBuffer.empty[Int]
      var k   = math.min(2, math.max(1, maxK))
      while k < maxK do
        buf += k
        k = math.min(maxK, k * 2)
      if buf.isEmpty || buf.last != maxK then buf += math.max(1, maxK)
      buf.toVector

    var bestReport = IslandBmcReport(island.islandId, island.rtlStateIndices.size, 0, false, false, Map.empty)

    def mappingSymExpr(m: RtlBitMapping, t: Int): String =
      if !symbolicFpgaBb then if ZoomieRtlAligner.evalMappingBit(m, fpgaTrace(t)) then "true" else "false"
      else
        def fBit(fi: Int): String =
          if t == 0 then if t0FpgaState(fi) then "true" else "false" else s"fs_t${t}_$fi"
        m match
          case RtlBitMapping.Direct(fi, _, _)             => fBit(fi)
          case RtlBitMapping.Inverted(fi, _, _)           => s"(not ${fBit(fi)})"
          case RtlBitMapping.Const(v)                     => if v then "true" else "false"
          case RtlBitMapping.BoolDecode(fis, _, minterms) =>
            if minterms.isEmpty then "false"
            else
              val clauses = minterms.map { m =>
                val lits = fis.zipWithIndex.map { case (fi, bi) =>
                  if ((m >>> bi) & 1) != 0 then fBit(fi) else s"(not ${fBit(fi)})"
                }
                if lits.size == 1 then lits.head else s"(and ${lits.mkString(" ")})"
              }
              if clauses.size == 1 then clauses.head else s"(or ${clauses.mkString(" ")})"
          case _                                          => "false"

    for k <- kSchedule if !bestReport.uniqueModel do
      val sb = new StringBuilder
      sb.append("(set-logic QF_UF)\n")
      // Declare symbolic initial RTL state bits ONLY for this local retiming island
      for rIdx <- island.rtlStateIndices do sb.append(s"(declare-const r_t0_$rIdx Bool)\n")

      // Unroll island RTL logic (and symbolic `fpgaTs` when unmapped `bb:` BRAM cutpoints exist) for t = 0 .. k-1
      for t <- 0 until k do
        if symbolicFpgaBb then
          val fRoots = mutable.ArrayBuffer.empty[Int]
          for (_, fOutIdx) <- obsOutPairs do fRoots += fpgaTs.outputs(fOutIdx)._2
          for fi <- fpgaTs.states.indices do fRoots += fpgaTs.nextStates(fi)
          val fBbIns = ZoomieRtlAligner
            .inputConeOf(fpgaTs, fRoots)
            .filter(fi => !fpgaInToShared.contains(fi) && fpgaTs.inputs(fi).startsWith("bb:"))
          for fi <- fBbIns.toVector.sorted do
            if t >= fpgaBbInputs.size || !fpgaBbInputs(t).contains(fpgaTs.inputs(fi)) then
              sb.append(s"(declare-const fpga_bb_in_t${t}_$fi Bool)\n")
          ZoomieRtlAligner.emitDagSmt(
            sb = sb,
            ts = fpgaTs,
            roots = fRoots,
            prefix = s"fn_t$t",
            inputExpr = fi =>
              fpgaInToShared.get(fi) match
                case Some((ri, sIdx))            =>
                  val v = rtlMap.foldedShellInputs.getOrElse(
                    ri,
                    if sIdx < windowInputs(t).length then windowInputs(t)(sIdx) else false
                  )
                  if v then "true" else "false"
                case None if fBbIns.contains(fi) =>
                  if t < fpgaBbInputs.size && fpgaBbInputs(t).contains(fpgaTs.inputs(fi)) then
                    if fpgaBbInputs(t)(fpgaTs.inputs(fi)) then "true" else "false"
                  else s"fpga_bb_in_t${t}_$fi"
                case None                        => "false",
            stateExpr = fi => if t == 0 then (if t0FpgaState(fi) then "true" else "false") else s"fs_t${t}_$fi"
          )
          for fi <- fpgaTs.states.indices do
            sb.append(s"(define-fun fs_t${t + 1}_$fi () Bool fn_t${t}_${fpgaTs.nextStates(fi)})\n")

        val roots = mutable.ArrayBuffer.empty[Int]
        for rIdx <- island.rtlStateIndices do roots += rtlTs.nextStates(rIdx)
        for mIdx <- island.observedMappedStates do roots += rtlTs.nextStates(mIdx)
        for (rOutIdx, _) <- obsOutPairs do roots += rtlTs.outputs(rOutIdx)._2

        // Check for any unmapped `bb:` BRAM cutpoint inputs referenced in this island's COI
        val unmappedBbIns = ZoomieRtlAligner
          .inputConeOf(rtlTs, roots)
          .filter(ri =>
            !rtlInToShared.contains(ri) && !rtlMap.foldedShellInputs.contains(ri) && rtlTs.inputs(ri).startsWith("bb:")
          )
        for ri <- unmappedBbIns.toVector.sorted do sb.append(s"(declare-const bb_in_t${t}_$ri Bool)\n")

        ZoomieRtlAligner.emitDagSmt(
          sb = sb,
          ts = rtlTs,
          roots = roots,
          prefix = s"n_t$t",
          inputExpr = ri =>
            rtlMap.foldedShellInputs.get(ri) match
              case Some(foldedV) => if foldedV then "true" else "false"
              case None          =>
                rtlInToShared.get(ri) match
                  case Some(sIdx) if sIdx < windowInputs(t).length => if windowInputs(t)(sIdx) then "true" else "false"
                  case _ if unmappedBbIns.contains(ri)             => s"bb_in_t${t}_$ri"
                  case _                                           => "false",
          stateExpr = ri =>
            if islandSet.contains(ri) then s"r_t${t}_$ri"
            else mappingSymExpr(rtlMap.mappings(ri), t)
        )

        // Constrain observed outputs at cycle t to match hardware trace (exact or symbolic under unmapped `bb:`)
        for (rOutIdx, fOutIdx) <- obsOutPairs do
          val gold =
            if symbolicFpgaBb then s"fn_t${t}_${fpgaTs.outputs(fOutIdx)._2}"
            else if outTrace(t)(fOutIdx) then "true"
            else "false"
          sb.append(s"(assert (= n_t${t}_${rtlTs.outputs(rOutIdx)._2} $gold))\n")

        // Constrain observed mapped RTL next-states at cycle t+1 to match hardware trace via Phi
        for mIdx <- island.observedMappedStates do
          val goldNext = mappingSymExpr(rtlMap.mappings(mIdx), t + 1)
          sb.append(s"(assert (= n_t${t}_${rtlTs.nextStates(mIdx)} $goldNext))\n")

        // Bind island states for t + 1
        if t + 1 < k then
          for rIdx <- island.rtlStateIndices do
            sb.append(s"(define-fun r_t${t + 1}_$rIdx () Bool n_t${t}_${rtlTs.nextStates(rIdx)})\n")

      val queryBase = sb.toString()
      val varsStr   = island.rtlStateIndices.map(i => s"r_t0_$i").mkString(" ")
      val res1      = Z3SmtRunner.run(queryBase + s"(check-sat)\n(get-value ($varsStr))\n", z3Path, z3TimeoutMs)
      if res1.status == "sat" then
        val inverted    = island.rtlStateIndices.map { rIdx =>
          rtlTs.states(rIdx).name -> res1.model.getOrElse(s"r_t0_$rIdx", false)
        }.toMap
        // Uniqueness check: negate found model and re-check
        val blockLits   = island.rtlStateIndices.map { rIdx =>
          val v = res1.model.getOrElse(s"r_t0_$rIdx", false)
          if v then s"r_t0_$rIdx" else s"(not r_t0_$rIdx)"
        }
        val blockClause = if blockLits.size == 1 then blockLits.head else s"(and ${blockLits.mkString(" ")})"
        val res2        = Z3SmtRunner.run(queryBase + s"(assert (not $blockClause))\n(check-sat)\n", z3Path, z3TimeoutMs)
        val isUnique    = res2.status == "unsat"
        bestReport = IslandBmcReport(
          islandId = island.islandId,
          rtlStateCount = island.rtlStateIndices.size,
          kCyclesUsed = k,
          satisfiable = true,
          uniqueModel = isUnique,
          invertedBits = inverted
        )

    bestReport
end ZoomieBmcInverter
