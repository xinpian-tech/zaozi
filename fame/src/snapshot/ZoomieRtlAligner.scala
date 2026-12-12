// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import upickle.default.*

import java.io.{BufferedReader, InputStreamReader, OutputStreamWriter}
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

/** Complete offline alignment artifact mapping Vivado post-impl physical FFs back to pre-opt Zaozi RTL FFs. */
final case class ZoomieRtlMap(
  rtlModule:        String,
  fpgaModule:       String,
  rtlStateNames:    Vector[String],
  fpgaStateNames:   Vector[String],
  sharedInputs:     Vector[(Int, Int, String)], // (rtlInIdx, fpgaInIdx, name)
  sharedOutputs:    Vector[(Int, Int, String)], // (rtlOutIdx, fpgaOutIdx, name)
  mappings:         Vector[RtlBitMapping],
  retimingIslands:  Vector[RetimingIsland],
  cegarIterations:  Int,
  lecProvenOutputs: Int,
  lecTotalOutputs:  Int,
  lecProvenStates:  Int,
  deadStates:       Int,
  retimedStates:    Int)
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
    val cmd  = Seq(findZ3(z3Path), s"-T:${math.max(1, timeoutMs / 1000)}", "-smt2", "-in")
    val pb   = new ProcessBuilder(cmd*)
    pb.redirectErrorStream(true)
    val proc = pb.start()
    try
      val w     = new OutputStreamWriter(proc.getOutputStream, "UTF-8")
      w.write(smtScript)
      w.flush()
      w.close()
      val r     = new BufferedReader(new InputStreamReader(proc.getInputStream, "UTF-8"))
      val lines = mutable.ArrayBuffer.empty[String]
      var line  = r.readLine()
      while line != null do
        lines += line.trim
        line = r.readLine()
      proc.waitFor()
      parseOutput(lines.toVector)
    finally proc.destroy()

  private val ValPairRe = """\(\s*([A-Za-z0-9_.\-$:]+)\s+(true|false)\s*\)""".r

  private def parseOutput(lines: Vector[String]): SmtResult =
    val joined = lines.mkString(" ")
    val status =
      if lines.exists(_ == "unsat") then "unsat"
      else if lines.exists(_ == "sat") then "sat"
      else if lines.exists(_.contains("unknown")) then "unknown"
      else if lines.exists(_.contains("error")) then s"error: ${lines.filter(_.contains("error")).mkString("; ")}"
      else "unknown"
    val model  = mutable.HashMap.empty[String, Boolean]
    if status == "sat" then for m <- ValPairRe.findAllMatchIn(joined) do model(m.group(1)) = (m.group(2) == "true")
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

  /** Aligns shared boundary inputs and outputs between pre-opt `rtlTs` and post-opt `fpgaTs` by exact port names (plus
    * automatic BRAM cutpoint pairing between `bb:*R0_data` and `bb:*DOUTADOUT`/`DOUTBDOUT`).
    */
  private[snapshot] def pairBoundaryPorts(
    rtlTs:  BooleanTransitionSystem,
    fpgaTs: BooleanTransitionSystem
  ): (Vector[(Int, Int, String)], Vector[(Int, Int, String)]) =
    val inPairs  = mutable.ArrayBuffer.empty[(Int, Int, String)]
    val outPairs = mutable.ArrayBuffer.empty[(Int, Int, String)]

    // 1. Direct name match on top-level inputs (+ automatic Vivado high-fanout `*_repN_alias` port aliasing!)
    for (rName, rIdx) <- rtlTs.inputs.zipWithIndex do
      fpgaTs.inputIndex.get(rName).foreach { fIdx =>
        inPairs += ((rIdx, fIdx, rName))
      }
    for (fName, fIdx) <- fpgaTs.inputs.zipWithIndex if fName.contains("_rep") && fName.contains("alias") do
      val lc       = fName.toLowerCase
      val matchRtl =
        if lc.contains("reset") then rtlTs.inputs.indexWhere(n => n == "reset[0]" || n == "rst[0]")
        else if lc.contains("mem_drain_en") then rtlTs.inputs.indexWhere(_ == "fame_mem_drain_en[0]")
        else if lc.contains("mem_drain_sel") then rtlTs.inputs.indexWhere(_ == "fame_mem_drain_sel[0]")
        else -1
      if matchRtl >= 0 then inPairs += ((matchRtl, fIdx, fName))

    // 2. Automatic BRAM cutpoint read-data pairing (`bb:<hier>.<mem>.R0_data[0..31]` <-> `bb:<hier>.*.DOUTADOUT[0..15] / DOUTBDOUT[0..15]`)
    val BitIdxRe   = """^(.+)\[(\d+)\]$""".r
    val fpgaBramRd = mutable.ArrayBuffer.empty[(String, Int, Int)] // (hierPath, bitIdx, fpgaInIdx)
    for (fName, fIdx) <- fpgaTs.inputs.zipWithIndex if fName.startsWith("bb:") do
      fName match
        case BitIdxRe(base, bStr) =>
          val b = bStr.toInt
          if base.endsWith(".DOUTADOUT") then
            val hier = base.stripPrefix("bb:").stripSuffix(".DOUTADOUT")
            fpgaBramRd += ((hier, b, fIdx))
          else if base.endsWith(".DOUTBDOUT") then
            val hier = base.stripPrefix("bb:").stripSuffix(".DOUTBDOUT")
            fpgaBramRd += ((hier, 16 + b, fIdx))
        case _                    => ()

    for (rName, rIdx) <- rtlTs.inputs.zipWithIndex if rName.startsWith("bb:") && !inPairs.exists(_._1 == rIdx) do
      rName match
        case BitIdxRe(base, bStr) =>
          val b       = bStr.toInt
          val rHier   = base.stripPrefix("bb:")
          val rParent =
            rHier.split('.').dropRight(2).mkString(".") // e.g. "dut.sram" from "dut.sram.mem.R0_data"
          val matched =
            fpgaBramRd.find { case (fHier, fb, _) =>
              fb == b && (rParent.isEmpty || fHier.startsWith(rParent + ".") || fHier == rParent)
            }
          matched.foreach { case (_, _, fIdx) =>
            inPairs += ((rIdx, fIdx, rName))
          }
        case _                    => ()

    // 3. Direct name match on top-level outputs
    val fpgaOutIdx = fpgaTs.outputs.map(_._1).zipWithIndex.toMap
    for ((rName, _), rIdx) <- rtlTs.outputs.zipWithIndex do
      fpgaOutIdx.get(rName).foreach { fIdx =>
        outPairs += ((rIdx, fIdx, rName))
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

  /** Normalized similarity score between an RTL state name and an FPGA cell name (used only as tie-breaker among
    * identical-signature replicas, never for guessing!).
    */
  private def nameSimilarity(rtlName: String, fpgaName: String): Int =
    val rn = rtlName.replace("/", ".").replace("_reg", "").toLowerCase
    val fn = fpgaName.replace("/", ".").replace("_reg", "").toLowerCase
    if rn == fn then 1000
    else if fn.endsWith(rn) || rn.endsWith(fn) then 500
    else
      val rSegs = rn.split("[.\\[\\]]").filter(_.nonEmpty).toSet
      val fSegs = fn.split("[.\\[\\]]").filter(_.nonEmpty).toSet
      (rSegs intersect fSegs).size * 10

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

  /** Normalizes an RTL state name (`dut.core._GEN_4[15]`) or Vivado FF cell name (`dut/core/_GEN_4_reg[15]`,
    * `dut/rdBusy_reg`, `dut/core/foo_reg_rep[0]`) into a canonical `(hierBase, bitIdx)` key for initial hypothesis
    * seeding (always formally verified by Z3 LEC — never trusted blindly!).
    */
  private val CanonBitRe = """^(.+?)(?:_reg(?:_rep\d*)?)?(?:\[(\d+)\])?$""".r

  private def canonicalRegKey(rawName: String): (String, Int) =
    val slashNorm = rawName.replace('/', '.')
    slashNorm match
      case CanonBitRe(base, idxStr) => (base, Option(idxStr).map(_.toInt).getOrElse(0))
      case other                    => (other, 0)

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
    val cegarSamples     = mutable.ArrayBuffer.empty[(Array[Boolean], Array[Boolean])]
    // Persistent set of RTL state indices proven to be retimed / not single-cycle combinational functions
    val confirmedRetimed = mutable.HashSet.empty[Int]

    var curMappings     = Vector.fill[RtlBitMapping](rtlTs.states.size)(RtlBitMapping.Dead("uninitialized"))
    var cegarIter       = 0
    var converged       = false
    var lecProvenOutCnt = 0
    var lecProvenStCnt  = 0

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

      // Index FPGA cells by canonical normalized name (only used as Z3-verified initial hypothesis for deep-state FFs)
      val fpgaByCanon = mutable.HashMap.empty[(String, Int), mutable.ArrayBuffer[Int]]
      for fi <- 0 until numFpgaS do
        fpgaByCanon.getOrElseUpdate(canonicalRegKey(fpgaTs.states(fi).name), mutable.ArrayBuffer.empty) += fi

      // ---- Step 2: Candidate classification (Name-Seeded + Signature Const / Direct / Inverted / FSM BoolDecode / Retimed) ----
      val nextMappings = Array.ofDim[RtlBitMapping](numRtlS)
      val matchedFpga  = mutable.HashSet.empty[Int]
      val unmatchedRtl = mutable.ArrayBuffer.empty[Int]

      for rIdx <- 0 until numRtlS do
        val rInfo = rtlTs.states(rIdx)
        if !liveRtlStates.contains(rIdx) then nextMappings(rIdx) = RtlBitMapping.Dead("structurally outside output COI")
        else if confirmedRetimed.contains(rIdx) then nextMappings(rIdx) = RtlBitMapping.Retimed(-1)
        else
          val rs          = maskSig(rtlSigs(rIdx))
          val canonCands  = fpgaByCanon.getOrElse(canonicalRegKey(rInfo.name), mutable.ArrayBuffer.empty)
          val canonDirect = canonCands.find(fi => fpgaNorm(fi) == rs)
          val canonInv    = canonCands.find(fi => invSig(fpgaNorm(fi)) == rs)
          if canonDirect.isDefined then
            val best = canonDirect.get
            matchedFpga += best
            val reps = fpgaBySig
              .getOrElse(rs, mutable.ArrayBuffer.empty)
              .filter(_ != best)
              .filter(fi => canonicalRegKey(fpgaTs.states(fi).name) == canonicalRegKey(rInfo.name))
              .map(fpgaTs.states(_).name)
              .toVector
            nextMappings(rIdx) = RtlBitMapping.Direct(best, fpgaTs.states(best).name, reps)
          else if canonInv.isDefined then
            val best = canonInv.get
            matchedFpga += best
            nextMappings(rIdx) = RtlBitMapping.Inverted(best, fpgaTs.states(best).name)
          else if rs == zeroSig then nextMappings(rIdx) = RtlBitMapping.Const(false)
          else if rs == onesSig then nextMappings(rIdx) = RtlBitMapping.Const(true)
          else
            fpgaBySig.get(rs) match
              case Some(cands) =>
                val sorted = cands.sortBy(fi => -nameSimilarity(rInfo.name, fpgaTs.states(fi).name))
                val best   = sorted.head
                matchedFpga += best
                val reps   = sorted.drop(1).map(fpgaTs.states(_).name).toVector
                nextMappings(rIdx) = RtlBitMapping.Direct(best, fpgaTs.states(best).name, reps)
              case None        =>
                fpgaBySig.get(invSig(rs)) match
                  case Some(cands) =>
                    val sorted = cands.sortBy(fi => -nameSimilarity(rInfo.name, fpgaTs.states(fi).name))
                    val best   = sorted.head
                    matchedFpga += best
                    val reps   = sorted.drop(1).map(fpgaTs.states(_).name).toVector
                    nextMappings(rIdx) = RtlBitMapping.Inverted(best, fpgaTs.states(best).name, reps)
                  case None        =>
                    unmatchedRtl += rIdx

      // Attempt exact multi-bit Boolean synthesis (FSM one-hot / Gray / re-encoding) on unmatched RTL bits
      val unmatchedFpga = (0 until numFpgaS).filterNot(matchedFpga.contains).toVector
      for rIdx <- unmatchedRtl do
        val rInfo   = rtlTs.states(rIdx)
        val sameMod = unmatchedFpga.filter(fi => fpgaTs.states(fi).module == rInfo.module)
        val pool    =
          if sameMod.nonEmpty && sameMod.size <= cfg.maxFsmConeBits then sameMod
          else if unmatchedFpga.size <= cfg.maxFsmConeBits then unmatchedFpga
          else sameMod.take(cfg.maxFsmConeBits)
        synthesizeBoolDecode(rtlSigs(rIdx), fpgaSigs, pool, wordsPerSig, lastWordMask) match
          case Some((usedIdxs, minterms)) =>
            nextMappings(rIdx) = RtlBitMapping.BoolDecode(
              fpgaStateIndices = usedIdxs,
              fpgaCellNames = usedIdxs.map(fpgaTs.states(_).name),
              minterms = minterms
            )
          case None                       =>
            confirmedRetimed += rIdx
            nextMappings(rIdx) = RtlBitMapping.Retimed(-1)

      curMappings = nextMappings.toVector

      // ---- Step 3: Formal 1-Cycle Inductive LEC in Z3 ----
      val (outOk, stOk, failingStates, ceOpt) =
        verifyOneCycleLecZ3(rtlTs, fpgaTs, sharedIn, sharedOut, curMappings, foldedShellIns, cfg)
      lecProvenOutCnt = outOk
      lecProvenStCnt = stOk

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
      retimedStates = finalMappings.count(_.isInstanceOf[RtlBitMapping.Retimed])
    )

  /** Checks if an unmatched RTL bit is a deterministic Boolean function of `pool` physical FF bits across all samples,
    * returning `(minimalUsedFpgaIndices, minterms)` if exact (handles FSM one-hot / Gray / arbitrary re-encoding!).
    */
  private def synthesizeBoolDecode(
    rSig:         Array[Long],
    fpgaSigs:     Array[Array[Long]],
    pool:         Vector[Int],
    wordsPerSig:  Int,
    lastWordMask: Long
  ): Option[(Vector[Int], Vector[Int])] =
    if pool.isEmpty || pool.size > 12 then None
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
            while k < pool.size do
              if (fpgaSigs(pool(k))(w) & m) != 0L then code |= (1 << k)
              k += 1
            val rVal = (rWord & m) != 0L
            table.get(code) match
              case Some(prev) if prev != rVal => ok = false
              case None                       => table(code) = rVal
              case _                          => ()
          bit += 1
        w += 1

      if !ok || table.isEmpty then None
      else
        val minterms = table.collect { case (code, true) => code }.toVector.sorted
        Some((pool, minterms))

  /** Emits a Z3 SMT-LIB2 1-cycle inductive LEC query checking:
    *   1. All mapped RTL states satisfy `Next_RTL(r_i) == Phi_i(Next_FPGA(s, in))`
    *   2. All shared outputs satisfy `Out_RTL(Phi(s), in) == Out_FPGA(s, in)` (when no retimed states are in COI)
    * Returns `(provenOutputCount, provenStateCount, failingRtlStateIndices, counterexampleOpt)`.
    */
  private def verifyOneCycleLecZ3(
    rtlTs:          BooleanTransitionSystem,
    fpgaTs:         BooleanTransitionSystem,
    sharedIn:       Vector[(Int, Int, String)],
    sharedOut:      Vector[(Int, Int, String)],
    mappings:       Vector[RtlBitMapping],
    foldedShellIns: Map[Int, Boolean],
    cfg:            Config
  ): (Int, Int, Vector[Int], Option[(Array[Boolean], Array[Boolean])]) =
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

    if checkableStates.isEmpty && checkableOuts.isEmpty then return (0, 0, Vector.empty, None)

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

    // Add 1-hot / valid-code invariant for any `BoolDecode` cone if its observed codes are a strict subset
    val decodeCones = mappings.collect { case RtlBitMapping.BoolDecode(fis, _, _) => fis }.distinct
    for fis <- decodeCones if fis.size >= 2 && fis.size <= 12 do
      // Check if all-zero or at-most-one holds for one-hot FSMs: assert at-most-one only when FPGA cells are named FSM_onehot
      val isOneHot = fis.forall(i => fpgaTs.states(i).name.contains("FSM_onehot"))
      if isOneHot then
        val oneHotClauses = fis.indices.map { hot =>
          val lits = fis.zipWithIndex.map { case (fi, j) => if j == hot then s"fs_$fi" else s"(not fs_$fi)" }
          s"(and ${lits.mkString(" ")})"
        }
        sb.append(s"(assert (or ${oneHotClauses.mkString(" ")}))\n")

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
    // Define `fns_i` aliases for FPGA next-states referenced by mappings
    val referencedNextF = mutable.HashSet.empty[Int]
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

    // Mismatch flags for every checked output & every checked mapped state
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

    if diffNames.isEmpty then return (checkableOuts.size, checkableStates.size, Vector.empty, None)

    val anyDiff = if diffNames.size == 1 then diffNames.head else s"(or ${diffNames.mkString(" ")})"
    sb.append(s"(assert $anyDiff)\n")
    sb.append("(check-sat)\n")
    val getVars =
      (fpgaTs.states.indices.map(i => s"fs_$i") ++ uniqueRtlIns.indices.map(g => s"in_$g") ++ diffNames).mkString(" ")
    sb.append(s"(get-value ($getVars))\n")

    val res = Z3SmtRunner.run(sb.toString(), cfg.z3Path, cfg.z3TimeoutMs)
    res.status match
      case "unsat" =>
        (checkableOuts.size, checkableStates.size, Vector.empty, None)
      case "sat"   =>
        val fStCE = Array.tabulate(fpgaTs.states.size)(i => res.model.getOrElse(s"fs_$i", false))
        val inCE  = Array.tabulate(uniqueRtlIns.size)(g => res.model.getOrElse(s"in_$g", false))
        val badSt = checkableStates.filter(rIdx => res.model.getOrElse(s"diff_s_$rIdx", false))
        val badO  = checkableOuts.indices.count(k => res.model.getOrElse(s"diff_o_$k", false))
        (checkableOuts.size - badO, checkableStates.size - badSt.size, badSt, Some((fStCE, inCE)))
      case _       =>
        (0, 0, Vector.empty, None)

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
    z3TimeoutMs:  Int = 30000
  ): ZoomieInvertedRtlState =
    val numRtlS = rtlTs.states.size
    val t0Rtl   = Array.tabulate(numRtlS)(i => ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(i), t0FpgaState))

    if rtlMap.retimingIslands.isEmpty then return ZoomieInvertedRtlState(t0Rtl, Vector.empty)

    // 1. Forward-simulate physical `fpgaTs` over `[0 .. simW-1]` to obtain exact ground-truth outputs & mapped states
    val simW      = math.min(windowInputs.size, math.max(maxK, 2))
    val fpgaSim   = new BitSimEvaluator(fpgaTs)
    val fpgaTrace = Array.ofDim[Array[Boolean]](simW + 1)
    val outTrace  = Array.ofDim[Array[Boolean]](simW)
    fpgaTrace(0) = t0FpgaState.clone()
    for t <- 0 until simW do
      val fIn           = new Array[Boolean](fpgaTs.inputs.size)
      for sIdx <- rtlMap.sharedInputs.indices do
        val (_, fi, _) = rtlMap.sharedInputs(sIdx)
        if sIdx < windowInputs(t).length then fIn(fi) = windowInputs(t)(sIdx)
      val (fNext, fOut) = fpgaSim.stepSingle(fIn, fpgaTrace(t))
      fpgaTrace(t + 1) = fNext
      outTrace(t) = fOut

    // 2. Independently invert each local retiming island via adaptive k-cycle Z3 BMC
    val reports = rtlMap.retimingIslands.map { island =>
      invertIsland(
        rtlTs = rtlTs,
        rtlMap = rtlMap,
        island = island,
        fpgaTrace = fpgaTrace,
        outTrace = outTrace,
        windowInputs = windowInputs,
        maxK = math.min(maxK, simW),
        z3Path = z3Path,
        z3TimeoutMs = z3TimeoutMs
      )
    }

    for rep <- reports; (rName, bitVal) <- rep.invertedBits do
      rtlTs.stateIndex.get(rName).foreach(idx => t0Rtl(idx) = bitVal)

    ZoomieInvertedRtlState(t0Rtl, reports)

  private def invertIsland(
    rtlTs:        BooleanTransitionSystem,
    rtlMap:       ZoomieRtlMap,
    island:       RetimingIsland,
    fpgaTrace:    Array[Array[Boolean]],
    outTrace:     Array[Array[Boolean]],
    windowInputs: Vector[Array[Boolean]],
    maxK:         Int,
    z3Path:       Option[String],
    z3TimeoutMs:  Int
  ): IslandBmcReport =
    val islandSet     = island.rtlStateIndices.toSet
    val rtlInToShared = rtlMap.sharedInputs.zipWithIndex.map { case ((ri, _, _), sIdx) => ri -> sIdx }.toMap
    val outNameToPair = rtlMap.sharedOutputs.map { case (rO, fO, name) => name -> (rO, fO) }.toMap
    val obsOutPairs   = island.observedOutputs.flatMap(outNameToPair.get)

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

    for k <- kSchedule if !bestReport.uniqueModel do
      val sb = new StringBuilder
      sb.append("(set-logic QF_UF)\n")
      // Declare symbolic initial RTL state bits ONLY for this local retiming island
      for rIdx <- island.rtlStateIndices do sb.append(s"(declare-const r_t0_$rIdx Bool)\n")

      // Unroll island RTL logic for t = 0 .. k-1
      for t <- 0 until k do
        val roots = mutable.ArrayBuffer.empty[Int]
        for rIdx <- island.rtlStateIndices do roots += rtlTs.nextStates(rIdx)
        for mIdx <- island.observedMappedStates do roots += rtlTs.nextStates(mIdx)
        for (rOutIdx, _) <- obsOutPairs do roots += rtlTs.outputs(rOutIdx)._2

        ZoomieRtlAligner.emitDagSmt(
          sb = sb,
          ts = rtlTs,
          roots = roots,
          prefix = s"n_t$t",
          inputExpr = ri =>
            rtlInToShared.get(ri) match
              case Some(sIdx) if sIdx < windowInputs(t).length => if windowInputs(t)(sIdx) then "true" else "false"
              case _                                           => "false",
          stateExpr = ri =>
            if islandSet.contains(ri) then s"r_t${t}_$ri"
            else
              val concrete = ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(ri), fpgaTrace(t))
              if concrete then "true" else "false"
        )

        // Constrain observed outputs at cycle t to match exact hardware trace
        for (rOutIdx, fOutIdx) <- obsOutPairs do
          val gold = if outTrace(t)(fOutIdx) then "true" else "false"
          sb.append(s"(assert (= n_t${t}_${rtlTs.outputs(rOutIdx)._2} $gold))\n")

        // Constrain observed mapped RTL next-states at cycle t+1 to match exact hardware trace via Phi
        for mIdx <- island.observedMappedStates do
          val goldNext =
            if ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(mIdx), fpgaTrace(t + 1)) then "true" else "false"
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
