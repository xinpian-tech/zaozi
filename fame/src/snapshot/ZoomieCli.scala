// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import upickle.default.*

import scala.collection.mutable

/** Generic Zaozi FAME Zoomie CLI (`me.jiuyang.zaozi.fame.snapshot.ZoomieCli`) — works on ANY Zaozi circuit without
  * example-specific hardcoding.
  *
  * Subcommands:
  *   - `plan <zoomie_cell_map.tsv> <vivado.ll> <out_plan.json>`
  *   - `align <fame_rtl_ts.json> <target_funcsim.v> <out_rtl_map.json> [--top <mod>] [--z3 <path>]`
  *   - `reconstruct <zoomie_plan.json> <zoomie_rtl_map.json> <fame_rtl_ts.json> <target_funcsim.v> <snapshot_t0.json> <stimulus_jsonl> <out_dir> [--snapshot-t1 <snapshot_t1.json>] [--z3 <path>] [--max-k <n>]`
  */
object ZoomieCli:
  private def parseOptFlag(args: Array[String], flag: String): Option[String] =
    val idx = args.indexOf(flag)
    if idx >= 0 && idx + 1 < args.length then Some(args(idx + 1)) else None

  private def parseHexLong(s: String): Long =
    java.lang.Long.parseUnsignedLong(s.trim.stripPrefix("0x").stripPrefix("0X"), 16)

  private def parseHexInt(s: String): Int =
    java.lang.Integer.parseUnsignedInt(s.trim.stripPrefix("0x").stripPrefix("0X"), 16)

  private def parseSnapshotJson(path: os.Path): (Long, Map[SlrFrameAddr, Array[Int]], Map[Int, Vector[String]]) =
    val js     = ujson.read(os.read(path))
    val cyc    = js("targetCycle").num.toLong
    val frames = js("rawIcapCaptures").arr.map { obj =>
      val slr = obj("slr").num.toInt
      val far = parseHexLong(obj("far").str)
      val raw = obj("words").arr.map(v => parseHexInt(v.str)).toArray
      SlrFrameAddr(slr, far) -> IcapFrameDecoder.extractFrameFromRawRead(raw)
    }.toMap
    val mems   =
      js.obj
        .get("memories")
        .map(_.obj.map { case (k, v) => k.toInt -> v.arr.map(_.str).toVector }.toMap)
        .getOrElse(Map.empty)
    (cyc, frames, mems)

  /** Converts a `boundary_stimulus.jsonl` (each line is a JSON object mapping canonical RTL port names to integer/hex
    * values) into flat bit arrays aligned with `rtlMap.sharedInputs`. Automatically resolves Vivado high-fanout alias
    * ports (e.g. `target_reset_val_repN_alias`) through their paired canonical RTL input port name (`reset`).
    */
  private[fame] def loadWindowInputs(
    stimulusPath: os.Path,
    rtlTs:        BooleanTransitionSystem,
    sharedInputs: Vector[(Int, Int, String)]
  ): Vector[Array[Boolean]] =
    val lines = os.read.lines(stimulusPath).map(_.trim).filter(_.nonEmpty)
    lines.map { line =>
      val obj = ujson.read(line).obj
      Array.tabulate(sharedInputs.size) { k =>
        val (ri, _, fullName) = sharedInputs(k)
        val canonName         = if ri >= 0 && ri < rtlTs.inputs.size then rtlTs.inputs(ri) else fullName
        def lookup(name: String): Option[Boolean] =
          val (base, bitIdx) = BitSignalName.baseAndBit(name)
          obj.get(base).map {
            case ujson.Num(n)  => if bitIdx < 64 then ((n.toLong >>> bitIdx) & 1L) != 0L else false
            case ujson.Bool(b) => b && bitIdx == 0
            case ujson.Str(s)  =>
              val bi =
                if s.startsWith("0x") || s.startsWith("0X") then BigInt(s.drop(2), 16)
                else BigInt(s)
              bi.testBit(bitIdx)
            case _             => false
          }
        lookup(canonName).orElse(lookup(fullName)).getOrElse(false)
      }
    }.toVector

  /** Groups flat bit-level RTL states into multi-bit registers (`regBase -> (width, BigInt)`) and emits race-free
    * pre-optimization RTL initialization (`rtl_init_state.sv`) and T1 verification (`rtl_verify_t1.sv`).
    */
  def emitPreOptRtlInitAndVerify(
    outputDir:      os.Path,
    rtlTs:          BooleanTransitionSystem,
    rtlMap:         ZoomieRtlMap,
    t0RtlBits:      Array[Boolean],
    t0MemWords:     Vector[Long],
    t0Cycle:        Long,
    t1RtlBitsOpt:   Option[Array[Boolean]] = None,
    targetInstName: String = "u_target"
  ): Unit =
    val mems =
      if t0MemWords.isEmpty then Map.empty[Int, Vector[String]]
      else Map(0 -> t0MemWords.map(w => f"0x$w%08x"))
    emitPreOptRtlInitAndVerifyMultiMem(
      outputDir = outputDir,
      rtlTs = rtlTs,
      rtlMap = rtlMap,
      t0RtlBits = t0RtlBits,
      t0Memories = mems,
      t0Cycle = t0Cycle,
      t1RtlBitsOpt = t1RtlBitsOpt,
      targetInstName = targetInstName
    )

  /** Multi-memory & arbitrary-width hex version of [[emitPreOptRtlInitAndVerify]] (emits `mem_<id>.hex` for every
    * drained memory without truncating >32-bit entries!).
    */
  def emitPreOptRtlInitAndVerifyMultiMem(
    outputDir:      os.Path,
    rtlTs:          BooleanTransitionSystem,
    rtlMap:         ZoomieRtlMap,
    t0RtlBits:      Array[Boolean],
    t0Memories:     Map[Int, Vector[String]],
    t0Cycle:        Long,
    t1RtlBitsOpt:   Option[Array[Boolean]] = None,
    targetInstName: String = "u_target"
  ): Unit =
    val regOrder = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[(Int, Int)]] // regBase -> (bitIdx, stateIdx)
    for (st, idx) <- rtlTs.states.zipWithIndex do
      regOrder.getOrElseUpdate(st.regBase, mutable.ArrayBuffer.empty) += ((st.bitIndex, idx))

    def toRtlHier(regBase: String): String =
      SvSyntax.hierPath(targetInstName, regBase, sep = '.')

    val initSb = new StringBuilder
    initSb.append("// Auto-generated by Zaozi ZoomieCli (100% Pre-Opt Original RTL State Injection)\n")
    initSb.append(s"// Target = ${rtlTs.name}, T0 = $t0Cycle, RTL state bits = ${rtlTs.states.size}\n")
    initSb.append("always @(posedge zoomie_load_pulse) begin : zoomie_rtl_t0_inject\n")
    for (regBase, bits) <- regOrder do
      val width = bits.map(_._1).max + 1
      var acc   = BigInt(0)
      for (bitIdx, sIdx) <- bits do if t0RtlBits(sIdx) then acc = acc.setBit(bitIdx)
      val hexW  = math.max(1, (width + 3) / 4)
      val hex   = acc.toString(16).reverse.padTo(hexW, '0').reverse
      initSb.append(s"  ${toRtlHier(regBase)} = $width'h$hex;\n")
    initSb.append("end\n")
    os.write.over(outputDir / "rtl_init_state.sv", initSb.toString())

    // Emit `mem_<id>.hex` for EVERY drained memory preserving full arbitrary-width hex words (no 32-bit truncation!)
    for (memId, words) <- t0Memories.toVector.sortBy(_._1) if words.nonEmpty do
      val hexLines = words.map { raw =>
        val clean = raw.trim.stripPrefix("0x").stripPrefix("0X").toLowerCase
        if clean.length >= 8 then clean else clean.reverse.padTo(8, '0').reverse
      }
      os.write.over(outputDir / s"mem_$memId.hex", hexLines.mkString("\n") + "\n")

    // Emit T1 golden RTL verification snippet (checks all live 1-cycle-mapped RTL bits against 2nd ICAPE3 capture!)
    val verSb = new StringBuilder
    verSb.append("// Auto-generated Zoomie Pre-Opt RTL T1 Verification Checker\n")
    verSb.append("always @(posedge zoomie_verify_pulse) begin : zoomie_rtl_t1_verify\n")
    verSb.append("  zoomie_t1_checked    = 32'd0;\n")
    verSb.append("  zoomie_t1_mismatches = 32'd0;\n")
    t1RtlBitsOpt.foreach { t1Bits =>
      for (regBase, bits) <- regOrder do
        val liveBits = bits.filter { case (_, sIdx) =>
          !rtlMap.mappings(sIdx).isInstanceOf[RtlBitMapping.Dead] &&
          !rtlMap.mappings(sIdx).isInstanceOf[RtlBitMapping.Retimed]
        }
        if liveBits.nonEmpty then
          val hier  = toRtlHier(regBase)
          val width = bits.map(_._1).max + 1
          for (bitIdx, sIdx) <- liveBits do
            val exp  = if t1Bits(sIdx) then 1 else 0
            val expr = if width == 1 then hier else s"$hier[$bitIdx]"
            verSb.append("  zoomie_t1_checked = zoomie_t1_checked + 32'd1;\n")
            verSb.append(s"  if ($expr !== 1'b$exp) begin\n")
            verSb.append("    zoomie_t1_mismatches = zoomie_t1_mismatches + 32'd1;\n")
            verSb.append(
              s"""    if (zoomie_t1_mismatches <= 32'd24) $$display("[RTL T1 MISMATCH] $regBase[$bitIdx]: sim=%b hw_phi=%b", $expr, 1'b$exp);\n"""
            )
            verSb.append("  end\n")
    }
    verSb.append("end\n")
    os.write.over(outputDir / "rtl_verify_t1.sv", verSb.toString())

  /** Emits a generic SystemVerilog state dumper (`rtl_dump_state.sv`) for ANY Zaozi circuit's pre-opt RTL registers so
    * a software RTL simulator (Verilator / VCS / Xcelium) can snapshot all architectural & microarchitectural registers
    * on `posedge zoomie_dump_pulse` for hot-switching onto real FPGA hardware (`ZoomieCli sim-to-fpga`).
    */
  def emitRtlStateDumper(
    outPath:        os.Path,
    rtlTs:          BooleanTransitionSystem,
    targetInstName: String = "u_target"
  ): Unit =
    val regOrder = mutable.LinkedHashMap.empty[String, Int] // regBase -> width
    for st <- rtlTs.states do
      val prev = regOrder.getOrElse(st.regBase, 0)
      regOrder(st.regBase) = math.max(prev, st.bitIndex + 1)

    def toRtlHier(regBase: String): String =
      SvSyntax.hierPath(targetInstName, regBase, sep = '.')

    val sb = new StringBuilder
    sb.append("// Auto-generated by Zaozi ZoomieCli (Generic Pre-Opt RTL State Dumper for Sim->FPGA Hot-Switch)\n")
    sb.append(s"// Target = ${rtlTs.name}, Registers = ${regOrder.size}, Total Bits = ${rtlTs.states.size}\n")
    sb.append("integer zoomie_dump_fd;\n")
    sb.append("always @(posedge zoomie_dump_pulse) begin : zoomie_rtl_state_dump\n")
    sb.append("  zoomie_dump_fd = $fopen(`ZOOMIE_RTL_DUMP_FILE, \"w\");\n")
    sb.append("  if (zoomie_dump_fd != 0) begin\n")
    for (regBase, width) <- regOrder do
      val hier = toRtlHier(regBase)
      sb.append(s"""    $$fwrite(zoomie_dump_fd, "$regBase\\t$width\\t%0x\\n", $hier);\n""")
    sb.append("    $fclose(zoomie_dump_fd);\n")
    sb.append("  end\n")
    sb.append("end\n")
    os.write.over(outPath, sb.toString())

  def main(args: Array[String]): Unit =
    args.headOption match
      case Some("plan") if args.length >= 4 =>
        val cellMapPath = os.Path(args(1), os.pwd)
        val llPath      = os.Path(args(2), os.pwd)
        val outPath     = os.Path(args(3), os.pwd)
        val cells       = ZoomieCellMapParser.parseTsv(os.read(cellMapPath))
        val llEntries   = LogicAllocationParser.parse(os.read(llPath))
        val strict      = !args.contains("--non-strict")
        val plan        = ZoomieCellMapParser.reconcileWithLl(cells, llEntries, strictMode = strict)
        val payload     = ujson.Obj(
          "totalFfCells"   -> plan.totalFfCells,
          "matchedFfCells" -> plan.matchedFfCells,
          "coveragePct"    -> plan.coveragePct,
          "ramCellCount"   -> plan.ramCells.size,
          "farFrames"      -> plan.farFrames.map(f =>
            ujson.Obj("slr" -> f.slr, "far" -> f"0x${f.frameAddr}%08x", "farInt" -> f.frameAddr)
          ),
          "plan"           -> writeJs(plan)
        )
        os.write.over(outPath, ujson.write(payload, indent = 2) + "\n")
        println(
          s"ZOOMIE_PLAN_OK: matchedFF=${plan.matchedFfCells}/${plan.totalFfCells} (${f"${plan.coveragePct}%.2f"}%%) " +
            s"ramCells=${plan.ramCells.size} farFrames=${plan.farFrames.size}"
        )

      case Some("align") if args.length >= 4 =>
        val rtlTsPath   = os.Path(args(1), os.pwd)
        val funcsimPath = os.Path(args(2), os.pwd)
        val outMapPath  = os.Path(args(3), os.pwd)
        val topOpt      = parseOptFlag(args, "--top")
        val z3Opt       = parseOptFlag(args, "--z3")
        val rtlTs       = read[BooleanTransitionSystem](os.read(rtlTsPath))
        val fpgaTs      =
          CirctVerilogImporter.importToTransitionSystem(os.read(funcsimPath), topOpt.orElse(Some(rtlTs.name)))
        val rtlMap      = ZoomieRtlAligner.align(rtlTs, fpgaTs, ZoomieRtlAligner.Config(z3Path = z3Opt))
        os.write.over(outMapPath, write(rtlMap, indent = 2) + "\n")
        println(s"ZOOMIE_ALIGN_OK: ${rtlMap.summary}")

      case Some("reconstruct") if args.length >= 8 =>
        val planPath    = os.Path(args(1), os.pwd)
        val rtlMapPath  = os.Path(args(2), os.pwd)
        val rtlTsPath   = os.Path(args(3), os.pwd)
        val funcsimPath = os.Path(args(4), os.pwd)
        val snapT0Path  = os.Path(args(5), os.pwd)
        val stimPath    = os.Path(args(6), os.pwd)
        val outDir      = os.Path(args(7), os.pwd)
        val snapT1Opt   = parseOptFlag(args, "--snapshot-t1").map(p => os.Path(p, os.pwd))
        val z3Opt       = parseOptFlag(args, "--z3")
        val maxK        = parseOptFlag(args, "--max-k").map(_.toInt).getOrElse(16)
        val topOpt      = parseOptFlag(args, "--top")

        val planJs = ujson.read(os.read(planPath))
        val plan   = read[ZoomiePlan](planJs("plan"))
        val rtlMap = read[ZoomieRtlMap](os.read(rtlMapPath))
        val rtlTs  = read[BooleanTransitionSystem](os.read(rtlTsPath))
        val fpgaTs =
          CirctVerilogImporter.importToTransitionSystem(os.read(funcsimPath), topOpt.orElse(Some(rtlMap.fpgaModule)))

        val (t0Cycle, t0Frames, t0Mems) = parseSnapshotJson(snapT0Path)
        val t0MemImages                 = t0Mems.map { case (memId, words) =>
          memId -> words.map { s =>
            val clean = s.trim.stripPrefix("0x").stripPrefix("0X")
            if clean.isEmpty then BigInt(0) else BigInt(clean, 16)
          }
        }
        val t0Mem0                      = t0MemImages.getOrElse(0, Vector.empty).map(w => (w & BigInt("ffffffffffffffff", 16)).toLong)
        val t0CellsMap                  = ZoomieStateDecoder.decodePhysicalCells(plan, t0Frames)
        val t0FpgaBits                  = Array.tabulate(fpgaTs.states.size)(i => t0CellsMap.getOrElse(fpgaTs.states(i).name, 0) != 0)

        val t1CellsOpt   = snapT1Opt.map { p =>
          val (_, t1Frames, _) = parseSnapshotJson(p)
          ZoomieStateDecoder.decodePhysicalCells(plan, t1Frames)
        }
        val t1RtlBitsOpt = t1CellsOpt.map { t1Map =>
          val t1FpgaBits = Array.tabulate(fpgaTs.states.size)(i => t1Map.getOrElse(fpgaTs.states(i).name, 0) != 0)
          Array.tabulate(rtlTs.states.size)(i => ZoomieRtlAligner.evalMappingBit(rtlMap.mappings(i), t1FpgaBits))
        }

        val windowInputs = loadWindowInputs(stimPath, rtlTs, rtlMap.sharedInputs)
        val inverted     = ZoomieBmcInverter.invert(
          rtlTs = rtlTs,
          fpgaTs = fpgaTs,
          rtlMap = rtlMap,
          t0FpgaState = t0FpgaBits,
          windowInputs = windowInputs,
          z3Path = z3Opt,
          maxK = maxK
        )

        os.makeDir.all(outDir)
        // 1. Emit post-impl physical Zoomie bundle (for 100% physical FF T1 verification)
        val manifest      = ZoomieReplayEmitter.emit(
          outputDir = outDir,
          targetModule = fpgaTs.name,
          plan = plan,
          t0Cells = t0CellsMap,
          t0MemWords = t0Mem0,
          t0Cycle = t0Cycle,
          windowCycles = windowInputs.size.toLong,
          t1CellsOpt = t1CellsOpt,
          t0MemImages = t0MemImages
        )
        // 2. Emit 100% pre-optimization original RTL state injection & T1 verification (all memories, full width)!
        emitPreOptRtlInitAndVerifyMultiMem(
          outputDir = outDir,
          rtlTs = rtlTs,
          rtlMap = rtlMap,
          t0RtlBits = inverted.rtlBits,
          t0Memories = t0Mems,
          t0Cycle = t0Cycle,
          t1RtlBitsOpt = t1RtlBitsOpt
        )
        os.write.over(outDir / "bmc_island_reports.json", write(inverted.islandReports, indent = 2) + "\n")
        val failedIslands = inverted.islandReports.filterNot(_.satisfiable)
        for rep <- inverted.islandReports do
          println(
            s"  BMC Island #${rep.islandId}: states=${rep.rtlStateCount} k=${rep.kCyclesUsed} sat=${rep.satisfiable} unique=${rep.uniqueModel}"
          )
        if failedIslands.nonEmpty then
          System.err.println(
            s"ZOOMIE_RECONSTRUCT_FAILED: ${failedIslands.size}/${inverted.islandReports.size} BMC island(s) unsatisfiable " +
              s"(ids=${failedIslands.map(_.islandId).mkString(",")})"
          )
          sys.exit(1)
        println(
          s"ZOOMIE_RECONSTRUCT_OK: t0=$t0Cycle window=${windowInputs.size} physFF=${manifest.matchedFfCells}/${manifest.totalFfCells} " +
            s"rtlBits=${rtlTs.states.size} bmcIslands=${inverted.islandReports.size} out=$outDir"
        )

      case Some("checkpoint") if args.length >= 4 =>
        val planPath         = os.Path(args(1), os.pwd)
        val snapPath         = os.Path(args(2), os.pwd)
        val outPath          = os.Path(args(3), os.pwd)
        val idcode           = parseOptFlag(args, "--idcode").map(parseHexLong).getOrElse(0x04b51093L)
        val topName          = parseOptFlag(args, "--top").getOrElse("fame_target")
        val planJs           = ujson.read(os.read(planPath))
        val plan             = read[ZoomiePlan](planJs("plan"))
        val snapJs           = ujson.read(os.read(snapPath))
        val (cyc, frames, _) = parseSnapshotJson(snapPath)
        val physCells        = ZoomieStateDecoder.decodePhysicalCells(plan, frames)
        val memMap           = snapJs.obj
          .get("memories")
          .map(_.obj.map { case (k, v) => k.toInt -> v.arr.map(_.str).toVector }.toMap)
          .getOrElse(Map.empty)
        val hostState        = snapJs.obj.getOrElse("hostBridgeState", ujson.Obj())
        val ckpt             = FameCheckpoint(
          topModule = topName,
          targetCycle = cyc,
          deviceIdcode = idcode,
          physicalCells = physCells,
          memories = memMap,
          hostBridgeState = hostState
        )
        os.write.over(outPath, write(ckpt, indent = 2) + "\n")
        println(
          s"ZOOMIE_CHECKPOINT_OK: cycle=$cyc physFF=${physCells.size} mems=${memMap.size} idcode=0x${idcode.toHexString} out=$outPath"
        )

      case Some("prepare-restore") if args.length >= 5 =>
        val planPath   = os.Path(args(1), os.pwd)
        val ckptPath   = os.Path(args(2), os.pwd)
        val staticPath = os.Path(args(3), os.pwd)
        val outPath    = os.Path(args(4), os.pwd)
        val bitSwap    = args.contains("--bitswap")
        val planJs     = ujson.read(os.read(planPath))
        val plan       = read[ZoomiePlan](planJs("plan"))
        val ckpt       = read[FameCheckpoint](os.read(ckptPath))
        val staticJs   = ujson.read(os.read(staticPath))
        val isSwapped  = staticJs.obj.get("framesAreBitSwapped").forall(_.bool)
        val staticMap  = staticJs("rawIcapCaptures").arr.map { obj =>
          val slr       = obj("slr").num.toInt
          val far       = parseHexLong(obj("far").str)
          val raw       = obj("words").arr.map(v => parseHexInt(v.str)).toArray
          val fr        =
            if raw.length == IcapFrameDecoder.UltraScalePlusFrameWords then raw
            else IcapFrameDecoder.extractFrameFromRawRead(raw)
          val unswapped = if isSwapped then fr.map(IcapFrameDecoder.selectMapBitSwap) else fr
          SlrFrameAddr(slr, far) -> unswapped
        }.toMap
        val bundle     = IcapFramePatcher.buildRestoreBundle(plan, ckpt, staticMap, bitSwapOut = bitSwap)
        os.write.over(outPath, write(bundle, indent = 2) + "\n")
        println(
          s"ZOOMIE_RESTORE_PLAN_OK: cycle=${bundle.targetCycle} ffRestored=${bundle.totalFfRestored} frames=${bundle.frames.size} mems=${bundle.memories.size} out=$outPath"
        )

      case Some("emit-sim-dumper") if args.length >= 3 =>
        val rtlTsPath = os.Path(args(1), os.pwd)
        val outPath   = os.Path(args(2), os.pwd)
        val instName  = parseOptFlag(args, "--inst").getOrElse("u_target")
        val rtlTs     = read[BooleanTransitionSystem](os.read(rtlTsPath))
        emitRtlStateDumper(outPath, rtlTs, targetInstName = instName)
        println(
          s"ZOOMIE_SIM_DUMPER_OK: regs=${rtlTs.states.map(_.regBase).distinct.size} bits=${rtlTs.states.size} out=$outPath"
        )

      case Some("sim-to-fpga") if args.length >= 6 =>
        val rtlMapPath  = os.Path(args(1), os.pwd)
        val rtlTsPath   = os.Path(args(2), os.pwd)
        val funcsimPath = os.Path(args(3), os.pwd)
        val simCkptPath = os.Path(args(4), os.pwd)
        val outCkptPath = os.Path(args(5), os.pwd)
        val idcode      = parseOptFlag(args, "--idcode").map(parseHexLong).getOrElse(0x04b51093L)
        val topOpt      = parseOptFlag(args, "--top")
        val z3Opt       = parseOptFlag(args, "--z3")
        val lookaheadP  = parseOptFlag(args, "--lookahead-stim").map(p => os.Path(p, os.pwd))

        val rtlMap = read[ZoomieRtlMap](os.read(rtlMapPath))
        val rtlTs  = read[BooleanTransitionSystem](os.read(rtlTsPath))
        val fpgaTs =
          CirctVerilogImporter.importToTransitionSystem(os.read(funcsimPath), topOpt.orElse(Some(rtlMap.fpgaModule)))
        val simJs  = ujson.read(os.read(simCkptPath))
        val cyc    = simJs("targetCycle").num.toLong

        // Unpack `rtlRegisters` (`regBase -> hexStr`) into flat `rtlBits` matching `rtlTs.states`
        val regVals = mutable.HashMap.empty[String, BigInt]
        for (k, v) <- simJs("rtlRegisters").obj do
          val clean = v.str.trim.stripPrefix("0x").stripPrefix("0X")
          regVals(k) = if clean.isEmpty then BigInt(0) else BigInt(clean, 16)

        val rtlBits = Array.tabulate(rtlTs.states.size) { i =>
          val st = rtlTs.states(i)
          regVals.get(st.regBase).exists(_.testBit(st.bitIndex))
        }

        val lookahead          = lookaheadP.map(p => loadWindowInputs(p, rtlTs, rtlMap.sharedInputs)).getOrElse(Vector.empty)
        val (physCells, bmcOk) = IcapFramePatcher.encodeSimToFpga(
          rtlTs = rtlTs,
          fpgaTs = fpgaTs,
          rtlMap = rtlMap,
          rtlBits = rtlBits,
          lookaheadInputs = lookahead,
          z3Path = z3Opt
        )
        val memMap             = simJs.obj
          .get("memories")
          .map(_.obj.map { case (k, v) => k.toInt -> v.arr.map(_.str).toVector }.toMap)
          .getOrElse(Map.empty)
        val hostState          = simJs.obj.getOrElse("hostBridgeState", ujson.Obj())
        val rtlHexMap          = regVals.map { case (k, v) => k -> s"0x${v.toString(16)}" }.toMap
        val ckpt               = FameCheckpoint(
          topModule = simJs.obj.get("topModule").map(_.str).getOrElse(rtlMap.rtlModule),
          targetCycle = cyc,
          deviceIdcode = idcode,
          physicalCells = physCells,
          memories = memMap,
          rtlState = Some(rtlHexMap),
          hostBridgeState = hostState
        )
        if !bmcOk then
          System.err.println(
            s"ZOOMIE_SIM_TO_FPGA_FAILED: cycle=$cyc BMC forward encoding failed to solve retimed FPGA FFs (bmcOk=false)"
          )
          sys.exit(1)
        os.write.over(outCkptPath, write(ckpt, indent = 2) + "\n")
        println(
          s"ZOOMIE_SIM_TO_FPGA_OK: cycle=$cyc rtlBits=${rtlBits.length} -> physFF=${physCells.size} " +
            s"mems=${memMap.size} bmcOk=$bmcOk out=$outCkptPath"
        )

      case _ =>
        System.err.println(
          "Usage:\n" +
            "  ZoomieCli plan <zoomie_cell_map.tsv> <vivado.ll> <out_plan.json>\n" +
            "  ZoomieCli align <fame_rtl_ts.json> <target_funcsim.v> <out_rtl_map.json> [--top <mod>] [--z3 <path>]\n" +
            "  ZoomieCli reconstruct <zoomie_plan.json> <zoomie_rtl_map.json> <fame_rtl_ts.json> <target_funcsim.v> <snapshot_t0.json> <stimulus_jsonl> <out_dir> [--snapshot-t1 <snapshot_t1.json>]\n" +
            "  ZoomieCli checkpoint <zoomie_plan.json> <snapshot_raw.json> <out_checkpoint.json> [--idcode 0x04b51093]\n" +
            "  ZoomieCli prepare-restore <zoomie_plan.json> <checkpoint.json> <static_frames.json> <out_restore_bundle.json> [--bitswap]\n" +
            "  ZoomieCli emit-sim-dumper <fame_rtl_ts.json> <out_rtl_dump_state.sv> [--inst u_target]\n" +
            "  ZoomieCli sim-to-fpga <zoomie_rtl_map.json> <fame_rtl_ts.json> <target_funcsim.v> <sim_checkpoint.json> <out_fpga_checkpoint.json> [--idcode 0x04b51093] [--lookahead-stim stim.jsonl]"
        )
        sys.exit(1)
end ZoomieCli
