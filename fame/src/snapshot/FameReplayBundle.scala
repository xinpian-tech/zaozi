// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import scala.collection.mutable

import me.jiuyang.zaozi.fame.om.{FameMemDrainRecord, FameOmSnapshot, FameStateElementRecord}

import upickle.default.{write, ReadWriter}

/** Parsed entry from a Xilinx Vivado Logic Allocation (`.ll`) file (`write_bitstream -logic_location_file`). */
final case class LlBitEntry(
  bitOffset:   Long,
  slr:         Int,
  frameAddr:   Long,
  frameOffset: Int,
  blockSite:   String,
  latchBel:    String,
  rawNetPath:  String,
  inverted:    Boolean = false)
    derives ReadWriter:
  /** 32-bit word index inside a 93-word UltraScale+ configuration frame (`0 .. 92`). */
  def wordIndex: Int = frameOffset / 32

  /** Bit position within the 32-bit configuration frame word (`0 .. 31`). */
  def bitInWord: Int = frameOffset % 32

final case class SlrFrameAddr(slr: Int, frameAddr: Long) derives ReadWriter

final case class RegisterBitBinding(
  elementId:    Int,
  instancePath: String,
  signalName:   String,
  bitIndex:     Int,
  slr:          Int,
  frameAddr:    Long,
  frameOffset:  Int,
  inverted:     Boolean)
    derives ReadWriter

final case class CoverageReport(
  totalBits:   Int,
  matchedBits: Int,
  missingBits: Vector[String])
    derives ReadWriter:
  def isComplete:  Boolean = matchedBits == totalBits && missingBits.isEmpty
  def coveragePct: Double  = if totalBits == 0 then 100.0 else (matchedBits.toDouble * 100.0) / totalBits.toDouble

final case class SnapshotPlan(
  farFrames:   Vector[SlrFrameAddr],
  bitBindings: Vector[RegisterBitBinding],
  coverage:    CoverageReport)
    derives ReadWriter

/** Decoded register value at snapshot cycle `T0`. */
final case class DecodedRegisterValue(
  elementId:    Int,
  instancePath: String,
  signalName:   String,
  width:        Int,
  hexValue:     String)
    derives ReadWriter

/** Decoded `firrtl.mem` (BRAM / URAM) contents drained during Freeze Mode at snapshot cycle `T0`. */
final case class DecodedMemoryContents(
  memId:        Int,
  instancePath: String,
  memName:      String,
  depth:        Int,
  width:        Int,
  hexEntries:   Vector[String])
    derives ReadWriter

/** Complete decoded FPGA hardware state snapshot at exact target cycle `targetCycle`. */
final case class DecodedSnapshot(
  targetCycle: Long,
  registers:   Vector[DecodedRegisterValue],
  memories:    Vector[DecodedMemoryContents])
    derives ReadWriter

/** Single cycle-indexed boundary input event recorded on a Syntheke Sink Bridge by the Host driver. */
final case class BoundaryStimulusRecord(
  targetCycle: Long,
  channelName: String,
  portName:    String,
  width:       Int,
  hexValue:    String)
    derives ReadWriter

final case class ReplayManifest(
  topName:       String,
  dutName:       String,
  snapshotCycle: Long,
  windowCycles:  Long,
  registerCount: Int,
  memoryCount:   Int,
  stimulusCount: Int,
  farFrameCount: Int,
  coverage:      CoverageReport,
  memHexFiles:   Map[String, String])
    derives ReadWriter

/** Parser & FAME OM reconciler for Xilinx Vivado `.ll` (Logic Allocation) files. */
object LogicAllocationParser:
  // Supports both Vivado Revision 4 multi-SLR format (`SLR1 0`) and legacy `SLR=1` format
  private val KeyValLine  =
    """(?i)^Bit\s+(\d+)\s+0x([0-9a-f]+)\s+(\d+)(?:\s+(?:SLR=(\d+)|SLR(\d+)\s+\d+))?\s+Block=(\S+)\s+Latch=(\S+)\s+(?:Ram=\S+\s+)?Net=(\S+)(.*)$""".r
  private val BracketLine =
    """(?i)^Bit\s+(\d+)\s+(?:0x)?([0-9a-f]+)\s+(\d+)\s+\[\s*([^\]]+?)\s*\](.*)$""".r
  private val BitSuffixRe = """^(.+?)(?:_reg(?:_n_\d+_?|\[\d+\]_\d+)?)?(?:\[(\d+)\])?(?:_Q|_i_1)?$""".r

  /** Parses Vivado `.ll` text into typed [[LlBitEntry]] records (ignores header/comment lines). */
  def parse(llText: String): Vector[LlBitEntry] =
    val out = Vector.newBuilder[LlBitEntry]
    for raw <- llText.linesIterator do
      val line = raw.trim
      if line.nonEmpty && !line.startsWith(";") && !line.startsWith("#") && !line.startsWith("Revision") &&
        !line.startsWith("Info")
      then
        line match
          case KeyValLine(bitOff, frameHex, frameOff, slrEqOpt, slrSpaceOpt, block, latch, net, tail) =>
            val slr = Option(slrEqOpt).orElse(Option(slrSpaceOpt)).map(_.toInt).getOrElse(0)
            val inv = tail.toLowerCase.contains("invert=1") || tail.toLowerCase.contains("inverted")
            out += LlBitEntry(
              bitOffset = bitOff.toLong,
              slr = slr,
              frameAddr = java.lang.Long.parseUnsignedLong(frameHex, 16),
              frameOffset = frameOff.toInt,
              blockSite = block,
              latchBel = latch,
              rawNetPath = net,
              inverted = inv
            )
          case BracketLine(bitOff, frameHex, frameOff, net, tail)                                     =>
            val inv = tail.toLowerCase.contains("invert=1") || tail.toLowerCase.contains("inverted")
            out += LlBitEntry(
              bitOffset = bitOff.toLong,
              slr = 0,
              frameAddr = java.lang.Long.parseUnsignedLong(frameHex, 16),
              frameOffset = frameOff.toInt,
              blockSite = "",
              latchBel = "",
              rawNetPath = net.trim,
              inverted = inv
            )
          case _                                                                                      => ()
    out.result()

  /** Normalizes a Vivado `.ll` net path (e.g. `target/dut/pipe_reg[7]`) into `(suffixSegments, baseRegName, bitIdx)`.
    */
  private[snapshot] def normalizeNetPath(rawNet: String): (Vector[String], String, Int) =
    val parts    = rawNet.replace('.', '/').split('/').filter(_.nonEmpty).toVector
    val leafRaw  = parts.lastOption.getOrElse(rawNet)
    val (sig, b) = leafRaw match
      case BitSuffixRe(base, idxStr) => (base, Option(idxStr).map(_.toInt).getOrElse(0))
      case other                     => (other, 0)
    (parts.dropRight(1), sig, b)

  /** Reconciles `om.stateElements` against parsed `.ll` entries, producing a minimal UltraScale+ selective `FAR` read
    * plan, per-bit bindings, and an explicit coverage report.
    */
  def reconcile(
    om:         FameOmSnapshot,
    llEntries:  Vector[LlBitEntry],
    strictMode: Boolean = false
  ): SnapshotPlan =
    // Index `.ll` entries by `(signalName, bitIndex)` with their normalized parent path segments
    val bySigBit = mutable.HashMap.empty[(String, Int), mutable.ArrayBuffer[(Vector[String], LlBitEntry)]]
    for e <- llEntries do
      val (parentSegs, sig, bitIdx) = normalizeNetPath(e.rawNetPath)
      bySigBit.getOrElseUpdate((sig, bitIdx), mutable.ArrayBuffer.empty) += ((parentSegs, e))

    val bindings  = mutable.ArrayBuffer.empty[RegisterBitBinding]
    val missing   = mutable.ArrayBuffer.empty[String]
    var totalBits = 0

    for st <- om.stateElements do
      // Drop top module name from instancePath (e.g. `Top.dut.core` -> Vector("dut", "core"))
      val omPathSegs = st.instancePath.split('.').filter(_.nonEmpty).drop(1).toVector
      for bitIdx <- 0 until st.width do
        totalBits += 1
        val candidates = bySigBit.getOrElse((st.signalName, bitIdx), mutable.ArrayBuffer.empty)
        // Prefer exact suffix match on instance hierarchy segments; fallback to unique signal match
        val matched    =
          candidates.find { case (llParent, _) =>
            omPathSegs.isEmpty || llParent.endsWith(omPathSegs)
          }
            .orElse(if omPathSegs.isEmpty && candidates.size == 1 then candidates.headOption else None)

        matched match
          case Some((_, entry)) =>
            bindings += RegisterBitBinding(
              elementId = st.id,
              instancePath = st.instancePath,
              signalName = st.signalName,
              bitIndex = bitIdx,
              slr = entry.slr,
              frameAddr = entry.frameAddr,
              frameOffset = entry.frameOffset,
              inverted = entry.inverted
            )
          case None             =>
            missing += s"${st.instancePath}.${st.signalName}[$bitIdx]"

    val uniqueFrames = bindings
      .map(b => SlrFrameAddr(b.slr, b.frameAddr))
      .distinct
      .sortBy(f => (f.slr, f.frameAddr))
      .toVector
    val report       = CoverageReport(totalBits = totalBits, matchedBits = bindings.size, missingBits = missing.toVector)

    if strictMode && !report.isComplete then
      throw new IllegalStateException(
        s"LogicAllocationParser: incomplete .ll coverage (${report.matchedBits}/${report.totalBits} bits); missing: ${report.missingBits.take(8).mkString(", ")}"
      )

    SnapshotPlan(uniqueFrames, bindings.toVector, report)
end LogicAllocationParser

/** Xilinx UltraScale+ (VU13P) `ICAPE3` Readback Capture command generator & 93-word frame / `FameMemDrain` decoder. */
object IcapFrameDecoder:
  /** UltraScale+ configuration frame length per UG570: 93 × 32-bit words (2,976 bits / 372 bytes). */
  val UltraScalePlusFrameWords: Int = 93

  /** UltraScale+ `ICAPE3` random-FAR `FDRO` readback lead-in words (1 dummy frame of 93 words + 27 pad/pipeline words,
    * verified on `xcvu13p-fhgb2104-2-e` silicon).
    */
  val UltraScalePlusDummyPadWords: Int = 120

  /** Total words to read per random-FAR `FDRO` command (`120` dummy/pad + `93` data + `7` margin = `220`). */
  val UltraScalePlusRandomReadWords: Int = 220

  // UG570 UltraScale+ configuration packet constants (pre-SelectMAP bit-swap)
  val WordDummy:      Int = 0xffffffff
  val WordSync:       Int = 0xaa995566
  val WordNoop:       Int = 0x20000000
  val WordWriteMsk:   Int = 0x3000c001 // Type 1 write 1 word to MSK (reg 0x06)
  val WordWriteCtl1:  Int = 0x30030001 // Type 1 write 1 word to CTL1 (reg 0x18)
  val WordCaptureBit: Int = 0x00800000 // CTL1[23] = CAPTURE (UltraScale+ replacement for GCAPTURE)
  val WordWriteFar:   Int = 0x30002001 // Type 1 write 1 word to FAR (reg 0x01)
  val WordWriteCmd:   Int = 0x30008001 // Type 1 write 1 word to CMD (reg 0x04)
  val CmdRcfg:        Int = 0x00000004 // CMD = RCFG (Read Configuration Data)
  val CmdDesync:      Int = 0x0000000d // CMD = DESYNC
  val WordReadFdro0:  Int = 0x28006000 // Type 1 read 0 words from FDRO (reg 0x03), followed by Type 2 length

  /** Reverses bit order within each byte of a 32-bit word (SelectMAP / `ICAPE3` bit ordering per UG570). */
  def selectMapBitSwap(word: Int): Int =
    def swapByte(b: Int): Int =
      var v   = b & 0xff
      var res = 0
      var i   = 0
      while i < 8 do
        res = (res << 1) | (v & 1)
        v >>>= 1
        i += 1
      res
    (swapByte(word >>> 24) << 24) |
      (swapByte(word >>> 16) << 16) |
      (swapByte(word >>> 8) << 8) |
      swapByte(word)

  /** Generates the UltraScale+ `ICAPE3` command word stream (already SelectMAP bit-swapped) to assert `CTL1[23]`
    * capture and selectively read every 93-word frame in `plan.farFrames`.
    */
  def buildCaptureCommandWords(plan: SnapshotPlan): Vector[Int] =
    val raw = Vector.newBuilder[Int]
    raw += WordDummy
    raw += WordSync
    raw += WordNoop
    // Enable UltraScale+ Capture via MSK + CTL1[23]=1 (clock must already be frozen via FAME-1 BUFGCE!)
    raw += WordWriteMsk
    raw += WordCaptureBit
    raw += WordWriteCtl1
    raw += WordCaptureBit
    raw += WordNoop
    raw += WordNoop

    // Read each target FAR frame (1 dummy pipeline frame + 27 UltraScale+ pad words + 1 data frame = 220 words)
    val wordsPerRandomRead = UltraScalePlusRandomReadWords
    val type2ReadHeader    = 0x48000000 | (wordsPerRandomRead & 0x07ffffff)
    for frame <- plan.farFrames do
      raw += WordWriteFar
      raw += frame.frameAddr.toInt
      raw += WordWriteCmd
      raw += CmdRcfg
      raw += WordNoop
      raw += WordReadFdro0
      raw += type2ReadHeader
      raw += WordNoop

    // Clear CTL1[23] and DESYNC
    raw += WordWriteMsk
    raw += WordCaptureBit
    raw += WordWriteCtl1
    raw += 0x00000000
    raw += WordWriteCmd
    raw += CmdDesync
    raw += WordNoop
    raw += WordNoop
    raw.result().map(selectMapBitSwap)

  /** Extracts the 93-word payload configuration frame from a raw UltraScale+ `ICAPE3` random-FAR `FDRO` capture burst
    * (skipping leading ICAP status words and the 120-word dummy+pad lead-in verified on VU13P silicon).
    */
  def extractFrameFromRawRead(
    rawWords:        Array[Int],
    statusLeadWords: Int = 2
  ): Array[Int] =
    val start = statusLeadWords + UltraScalePlusDummyPadWords
    require(
      rawWords.length >= start + UltraScalePlusFrameWords,
      s"Raw ICAPE3 capture too short: got ${rawWords.length} words, need >= ${start + UltraScalePlusFrameWords}"
    )
    rawWords.slice(start, start + UltraScalePlusFrameWords)

  /** Decodes raw `ICAPE3` 93-word frames (either already unswapped or raw SelectMAP-swapped) and Freeze-Mode
    * `FameMemDrain` 64-bit chunks into a complete [[DecodedSnapshot]].
    *
    * @param activeLowClbReadback
    *   Xilinx UltraScale+ CLB FF readback cells store active-low (`~Q`) in configuration memory (verified on VU13P
    *   silicon). Set to `true` when decoding real UltraScale+ `ICAPE3` captures, or `false` for active-high fixtures.
    */
  def decodeSnapshot(
    om:                   FameOmSnapshot,
    plan:                 SnapshotPlan,
    capturedFrames:       Map[SlrFrameAddr, Array[Int]],
    drainedMemChunks:     Map[Int, Vector[BigInt]],
    targetCycle:          Long,
    framesAreBitSwapped:  Boolean = true,
    activeLowClbReadback: Boolean = true
  ): DecodedSnapshot =
    // 1. Decode all FF / LUTRAM registers from captured 93-word ICAPE3 frames
    val regAccum = mutable.HashMap.empty[Int, BigInt]
    for st <- om.stateElements do regAccum(st.id) = BigInt(0)

    for b <- plan.bitBindings do
      val frameWords = capturedFrames.getOrElse(
        SlrFrameAddr(b.slr, b.frameAddr),
        throw new IllegalArgumentException(
          f"Missing ICAPE3 frame data for SLR=${b.slr} FAR=0x${b.frameAddr}%08x"
        )
      )
      require(
        frameWords.length >= UltraScalePlusFrameWords,
        s"Expected $UltraScalePlusFrameWords words per UltraScale+ frame, got ${frameWords.length}"
      )
      val wordIdx    = b.frameOffset / 32
      val bitIdx     = b.frameOffset % 32
      val rawWord    = frameWords(wordIdx)
      val word       = if framesAreBitSwapped then selectMapBitSwap(rawWord) else rawWord
      val rawBit     = (word >>> bitIdx) & 1
      val polBit     = if activeLowClbReadback then rawBit ^ 1 else rawBit
      val bitVal     = if b.inverted then polBit ^ 1 else polBit
      if bitVal != 0 then regAccum(b.elementId) = regAccum(b.elementId).setBit(b.bitIndex)

    val decodedRegs = om.stateElements.map { st =>
      val hexDigits = math.max(1, (st.width + 3) / 4)
      val v         = regAccum.getOrElse(st.id, BigInt(0))
      val hex       = v.toString(16).reverse.padTo(hexDigits, '0').reverse
      DecodedRegisterValue(st.id, st.instancePath, st.signalName, st.width, hex)
    }

    // 2. Reassemble all `firrtl.mem` (BRAM + URAM) arrays from Freeze-Mode chunk streams
    val decodedMems = om.memDrains.map { m =>
      val chunks     = drainedMemChunks.getOrElse(m.id, Vector.empty)
      val hexDigits  = math.max(1, (m.width + 3) / 4)
      val entryMask  = (BigInt(1) << m.width) - 1
      val chunkMask  = (BigInt(1) << m.chunkBits) - 1
      val hexEntries = (0 until m.depth).map { addr =>
        var acc = BigInt(0)
        for wIdx <- 0 until m.wordsPerEntry do
          val flatIdx = addr * m.wordsPerEntry + wIdx
          if flatIdx < chunks.size then acc |= (chunks(flatIdx) & chunkMask) << (wIdx * m.chunkBits)
        (acc & entryMask).toString(16).reverse.padTo(hexDigits, '0').reverse
      }.toVector
      DecodedMemoryContents(m.id, m.instancePath, m.memName, m.depth, m.width, hexEntries)
    }

    DecodedSnapshot(targetCycle, decodedRegs, decodedMems)
end IcapFrameDecoder

/** Emits a simulator-agnostic standard replay bundle (`manifest.json`, `state.json`, `mem/<id>.hex`, `init_state.sv`,
  * `boundary_stimulus.jsonl`, `replay_tb.sv`) usable directly by Cadence ncsim/Xcelium, VCS, Verilator, or Arcilator.
  */
object ReplayBundleEmitter:
  private def sanitizeFileName(s: String): String =
    s.replaceAll("[^A-Za-z0-9_.-]", "_")

  /** Strips the top module name prefix from `instancePath` and prepends `dutInstName` for SV hierarchy access. */
  private def svHierPath(dutInstName: String, instancePath: String, leafName: String): String =
    val segs = instancePath.split('.').filter(_.nonEmpty).drop(1)
    if segs.isEmpty then s"$dutInstName.$leafName"
    else s"$dutInstName.${segs.mkString(".")}.$leafName"

  /** Writes the complete simulator-agnostic replay bundle into `outputDir`. */
  def emit(
    outputDir:    os.Path,
    om:           FameOmSnapshot,
    plan:         SnapshotPlan,
    snapshot:     DecodedSnapshot,
    stimulus:     Vector[BoundaryStimulusRecord],
    windowCycles: Long,
    dutInstName:  String = "u_dut"
  ): ReplayManifest =
    val memDir = outputDir / "mem"
    os.makeDir.all(memDir)

    // 1. Write standard `$readmemh` hex files for every drained BRAM/URAM (`firrtl.mem`)
    val memFileMap = mutable.LinkedHashMap.empty[String, String]
    for m <- snapshot.memories do
      val relPath = s"mem/mem_${m.memId}_${sanitizeFileName(m.memName)}.hex"
      os.write.over(outputDir / os.RelPath(relPath), m.hexEntries.mkString("\n") + "\n")
      memFileMap(s"${m.instancePath}.${m.memName}") = relPath

    // 2. Write machine-readable `state.json`
    os.write.over(outputDir / "state.json", write(snapshot, indent = 2) + "\n")

    // 3. Write standard `boundary_stimulus.jsonl` (1 JSON object per Syntheke Sink Bridge beat)
    val stimLines = stimulus.sortBy(s => (s.targetCycle, s.channelName, s.portName)).map(s => write(s))
    os.write.over(
      outputDir / "boundary_stimulus.jsonl",
      if stimLines.isEmpty then "" else stimLines.mkString("\n") + "\n"
    )

    // 4. Write simulator-agnostic `init_state.sv` (`initial` block with hierarchical reg init + `$readmemh`)
    val initSb = new StringBuilder
    initSb.append("// Auto-generated by Zaozi FAME ReplayBundleEmitter (simulator-agnostic SV)\n")
    initSb.append(s"// Snapshot target_cycle = ${snapshot.targetCycle}, DUT = ${om.dutName}\n")
    initSb.append("initial begin : fame_snapshot_state_init\n")
    for r <- snapshot.registers do
      val hier = svHierPath(dutInstName, r.instancePath, r.signalName)
      initSb.append(s"  $hier = ${r.width}'h${r.hexValue};\n")
    for m <- snapshot.memories do
      val relPath = memFileMap(s"${m.instancePath}.${m.memName}")
      val hier    = svHierPath(dutInstName, m.instancePath, m.memName)
      initSb.append(s"  $$readmemh(\"$relPath\", $hier);\n")
    initSb.append("end\n")
    os.write.over(outputDir / "init_state.sv", initSb.toString())

    // 5. Write self-contained `replay_tb.sv` (works in ncsim/Verdi with +define+FSDB or Verilator/VCS with VCD/FST)
    val tbSb = new StringBuilder
    tbSb.append("// Auto-generated by Zaozi FAME ReplayBundleEmitter\n")
    tbSb.append("`timescale 1ns/1ps\n")
    tbSb.append(s"module fame_replay_tb;\n")
    tbSb.append("  reg clock = 1'b0;\n")
    tbSb.append("  always #5 clock = ~clock;\n\n")
    tbSb.append("  initial begin : fame_wave_dump\n")
    tbSb.append("`ifdef FSDB\n")
    tbSb.append(s"    $$fsdbDumpfile(\"${sanitizeFileName(om.dutName)}_replay.fsdb\");\n")
    tbSb.append("    $$fsdbDumpvars(0, fame_replay_tb);\n")
    tbSb.append("`else\n")
    tbSb.append(s"    $$dumpfile(\"${sanitizeFileName(om.dutName)}_replay.vcd\");\n")
    tbSb.append("    $$dumpvars(0, fame_replay_tb);\n")
    tbSb.append("`endif\n")
    tbSb.append("  end\n\n")
    tbSb.append("  // Include captured hardware FF/LUTRAM + BRAM/URAM initial state at t=0\n")
    tbSb.append("  `include \"init_state.sv\"\n\n")
    tbSb.append(s"  // Replay window: target_cycle [${snapshot.targetCycle}, ${snapshot.targetCycle + windowCycles}]\n")
    tbSb.append(s"  // Boundary stimulus file: boundary_stimulus.jsonl (${stimulus.size} records)\n")
    tbSb.append("  initial begin : fame_replay_run\n")
    tbSb.append(s"    repeat (${math.max(1L, windowCycles)}) @(posedge clock);\n")
    tbSb.append("    $$finish;\n")
    tbSb.append("  end\n")
    tbSb.append("endmodule\n")
    os.write.over(outputDir / "replay_tb.sv", tbSb.toString())

    // 6. Write `manifest.json`
    val manifest = ReplayManifest(
      topName = om.topName,
      dutName = om.dutName,
      snapshotCycle = snapshot.targetCycle,
      windowCycles = windowCycles,
      registerCount = snapshot.registers.size,
      memoryCount = snapshot.memories.size,
      stimulusCount = stimulus.size,
      farFrameCount = plan.farFrames.size,
      coverage = plan.coverage,
      memHexFiles = memFileMap.toMap
    )
    os.write.over(outputDir / "manifest.json", write(manifest, indent = 2) + "\n")
    manifest
end ReplayBundleEmitter
