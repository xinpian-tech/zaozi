// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils

import org.llvm.mlir.CAPI.mlirAttributePrint
import org.llvm.mlir.scalalib.capi.ir.{Attribute, Context, Module as MlirModule, Operation, Type, Value, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}

import java.lang.foreign.{Arena, MemorySegment, ValueLayout}
import scala.collection.mutable

/** Generic CIRCT `hw`/`comb`/`seq` -> [[BooleanTransitionSystem]] extractor shared by BOTH:
  *   1. Pre-optimization Zaozi RTL (right after `firtool lowFIRRTLToHW` inside `GoldenGatePipeline`), AND
  *   2. Post-optimization Vivado `funcsim` netlists imported via `circt-verilog --ir-hw` + behavioral FPGA primitives!
  *
  * Uses two-phase lazy evaluation across module boundaries so arbitrary bidirectional inter-module wires (e.g.
  * Vivado-optimized `core <-> uart <-> sram` cut-lines) and cyclic `seq.firreg` feedback loops flatten cleanly.
  */
object CirctHwIrExtractor:
  private final case class HwPort(name: String, isOutput: Boolean, isClock: Boolean, width: Int)

  private def valueKey(v: Value): Long =
    v.segment.get(ValueLayout.ADDRESS, 0).address()

  private def printType(
    t: Type
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    t.print(s => sb.append(s))
    sb.toString().trim

  private def printAttr(
    a: Attribute
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    val cb: String => Unit = s => { sb.append(s); () }
    mlirAttributePrint(a.segment, cb.stringToStringCallback.segment, MemorySegment.NULL)
    sb.toString().trim

  private val IntTypeRe   = """^i(\d+)$""".r
  private val ArrayTypeRe = """^!hw\.array<(\d+)x(.+)>$""".r

  private def bitWidthOfTypeStr(ts: String): Int =
    val s = ts.trim
    s match
      case "!seq.clock" | "clock"                              => 0
      case IntTypeRe(w)                                        => w.toInt
      case ArrayTypeRe(n, elem)                                => n.toInt * bitWidthOfTypeStr(elem)
      case _ if s.startsWith("!hw.struct<") && s.endsWith(">") =>
        val inner = s.substring("!hw.struct<".length, s.length - 1)
        splitTopLevel(inner, ',').map { field =>
          val colon = field.indexOf(':')
          if colon >= 0 then bitWidthOfTypeStr(field.substring(colon + 1)) else 0
        }.sum
      case _                                                   => 0

  private def splitTopLevel(s: String, sep: Char): Vector[String] =
    val out   = Vector.newBuilder[String]
    val cur   = new StringBuilder
    var depth = 0
    for ch <- s do
      ch match
        case '<' | '(' | '[' | '{'       =>
          depth += 1
          cur.append(ch)
        case '>' | ')' | ']' | '}'       =>
          depth -= 1
          cur.append(ch)
        case c if c == sep && depth == 0 =>
          val tok = cur.toString().trim
          if tok.nonEmpty then out += tok
          cur.clear()
        case c                           => cur.append(c)
    val last  = cur.toString().trim
    if last.nonEmpty then out += last
    out.result()

  private def parseModType(modTypeStr: String): Vector[HwPort] =
    val start = modTypeStr.indexOf('<')
    val end   = modTypeStr.lastIndexOf('>')
    if start < 0 || end <= start then Vector.empty
    else
      val inner = modTypeStr.substring(start + 1, end).trim
      if inner.isEmpty then Vector.empty
      else
        splitTopLevel(inner, ',').flatMap { item =>
          val colon = item.indexOf(':')
          if colon < 0 then None
          else
            val lhs   = item.substring(0, colon).trim
            val rhs   = item.substring(colon + 1).trim
            val sp    = lhs.indexOf(' ')
            val dir   = if sp > 0 then lhs.substring(0, sp).trim else "input"
            val pName = (if sp > 0 then lhs.substring(sp + 1).trim else lhs).stripPrefix("\"").stripSuffix("\"")
            val isClk = rhs == "!seq.clock" || rhs == "clock"
            val isOut = dir == "output"
            val width = if isClk then 0 else bitWidthOfTypeStr(rhs)
            Some(HwPort(pName, isOut, isClk, width))
        }

  private val ConstAttrRe = """^(-?\d+)\s*:\s*i(\d+)$""".r

  private def parseIntAttr(attrStr: String): (BigInt, Int) =
    attrStr.trim match
      case "true"            => (BigInt(1), 1)
      case "false"           => (BigInt(0), 1)
      case ConstAttrRe(v, w) => (BigInt(v), w.toInt)
      case other             =>
        val clean = other.split(':').head.trim
        if clean == "true" then (BigInt(1), 1)
        else if clean == "false" then (BigInt(0), 1)
        else
          val v = scala.util.Try(BigInt(clean)).getOrElse(BigInt(0))
          (v, 32)

  private def extractStringAttr(
    op:       Operation,
    attrName: String
  )(
    using Arena
  ): Option[String] =
    val a = op.getInherentAttributeByName(attrName)
    if !a.isNull then Some(a.stringAttrGetValue)
    else
      val d = op.getDiscardableAttributeByName(attrName)
      if !d.isNull then Some(d.stringAttrGetValue) else None

  private def extractSymName(
    op: Operation
  )(
    using Arena
  ): String =
    extractStringAttr(op, "sym_name").getOrElse("")

  private def extractStringArray(
    op:       Operation,
    attrName: String
  )(
    using Arena
  ): Vector[String] =
    val a = op.getInherentAttributeByName(attrName)
    if a.isNull then Vector.empty
    else
      val s = printAttr(a).trim.stripPrefix("[").stripSuffix("]")
      if s.isEmpty then Vector.empty
      else splitTopLevel(s, ',').map(_.trim.stripPrefix("\"").stripSuffix("\""))

  private def extractModSymbolRef(
    op:       Operation,
    attrName: String
  )(
    using Arena
  ): String =
    val a = op.getInherentAttributeByName(attrName)
    if a.isNull then ""
    else printAttr(a).trim.stripPrefix("@").stripPrefix("\"").stripSuffix("\"")

  private def isFpgaFfPrim(modName: String): Boolean =
    val base = modName.split('_').head
    base == "FDRE" || base == "FDSE" || base == "FDCE" || base == "FDPE"

  private def isFpgaFfInitOne(modName: String): Boolean =
    val base = modName.split('_').head
    base == "FDSE" || base == "FDPE"

  private def isBlackboxPrim(modName: String): Boolean =
    val base = modName.split('_').head
    base == "RAMB18E2" || base == "RAMB36E2"

  /** Extracts a flattened [[BooleanTransitionSystem]] rooted at `targetModuleName` from any lowered CIRCT HW MLIR
    * module (either from `firtool lowFIRRTLToHW` or `circt-verilog --ir-hw`).
    *
    * @param fpgaCellStyle
    *   When `true` (for `circt-verilog` imported Vivado `funcsim` netlists), formats physical FF names with `/`
    *   separators matching `zoomie_cell_map.tsv` (`rel_cell`, e.g. `dut/core/_GEN_4_reg[15]`) and treats
    *   `RAMB18E2`/`RAMB36E2` as BRAM cutpoints.
    */
  def extract(
    mlirModule:       MlirModule,
    targetModuleName: String,
    fpgaCellStyle:    Boolean = false
  )(
    using Arena,
    Context
  ): BooleanTransitionSystem =
    val rootBody = mlirModule.getOperation.getFirstRegion.getFirstBlock
    val hwMods   = mutable.HashMap.empty[String, Operation]
    for op <- FirrtlIrUtils.opsIn(rootBody) do if op.getName.str == "hw.module" then hwMods(extractSymName(op)) = op

    val topMod = hwMods.getOrElse(
      targetModuleName,
      throw new IllegalArgumentException(
        s"CirctHwIrExtractor: target hw.module '$targetModuleName' not found (available: ${hwMods.keys.take(16).mkString(", ")})"
      )
    )

    val dag        = new BoolDagBuilder
    val inputsBuf  = mutable.ArrayBuffer.empty[String]
    val outputsBuf = mutable.ArrayBuffer.empty[(String, Int)]
    val statesBuf  = mutable.ArrayBuffer.empty[TsBitSignal]
    val nextBuf    = mutable.ArrayBuffer.empty[Int]

    def allocInputBits(prefix: String, width: Int): Vector[Int] =
      Vector.tabulate(width) { bit =>
        val idx = inputsBuf.size
        inputsBuf += s"$prefix[$bit]"
        dag.input(idx)
      }

    def emitOutputs(prefix: String, bits: Vector[Int]): Unit =
      for (nid, bit) <- bits.zipWithIndex do outputsBuf += (s"$prefix[$bit]" -> nid)

    // Two-phase hierarchical instantiation so bidirectional inter-module combinational ports never form cycles:
    //   Phase 1 (`instantiate`): recursively create scopes, allocate ALL `seq.firreg`/`seq.compreg` State IDs &
    //                            external/BRAM cutpoint inputs, and wire lazy per-port bit thunks across `hw.instance`.
    //   Phase 2 (`finalizeAll`): resolve all register next-states, cutpoint outputs, and top-level outputs!
    final class Scope(
      val modName:    String,
      val modOp:      Operation,
      val instPrefix: String,
      val argThunks: Vector[() => Vector[Int]]):
      val body      = modOp.getFirstRegion.getFirstBlock
      val modType   = parseModType(printAttr(modOp.getInherentAttributeByName("module_type")))
      val inPorts   = modType.filter(!_.isOutput)
      val opsInBody = FirrtlIrUtils.opsIn(body)

      val argKeyToIdx = mutable.HashMap.empty[Long, Int]
      for idx <- inPorts.indices do argKeyToIdx(valueKey(body.getArgument(idx.toLong))) = idx

      val defByVal = mutable.HashMap.empty[Long, Operation]
      for op <- opsInBody do
        var r = 0
        while r < op.getNumResults.toInt do
          defByVal(valueKey(op.getResult(r.toLong))) = op
          r += 1

      val valCache     = mutable.HashMap.empty[Long, Vector[Int]]
      val inProgress   = mutable.HashSet.empty[Long]
      val regOps       = mutable.ArrayBuffer.empty[(Operation, Int, Int)]
      val subScopes    = mutable.HashMap.empty[Long, Scope] // instOp addr -> child Scope
      val outOpOpt     = opsInBody.find(_.getName.str == "hw.output")
      val regNameCount = mutable.HashMap.empty[String, Int]
      val firmemNames  = mutable.HashMap.empty[Long, String]
      val firmemRdCnt  = mutable.HashMap.empty[Long, Int]
      val firmemWrCnt  = mutable.HashMap.empty[Long, Int]
      val firmemRwCnt  = mutable.HashMap.empty[Long, Int]

      def uniqueRegName(raw: String): String =
        val sanitized = if raw.startsWith("$") then "_" + raw else raw
        val cnt       = regNameCount.getOrElse(sanitized, 0)
        regNameCount(sanitized) = cnt + 1
        if cnt == 0 then sanitized else s"${sanitized}_${cnt - 1}"

      def evalVal(v: Value): Vector[Int] =
        val k = valueKey(v)
        valCache.get(k) match
          case Some(bits) => bits
          case None       =>
            if inProgress.contains(k) then Vector.fill(bitWidthOfTypeStr(printType(v.getType)))(dag.False)
            else
              inProgress += k
              val res = argKeyToIdx.get(k) match
                case Some(idx) =>
                  if idx < argThunks.size then argThunks(idx)()
                  else Vector.fill(bitWidthOfTypeStr(printType(v.getType)))(dag.False)
                case None      =>
                  defByVal.get(k) match
                    case None     => Vector.fill(bitWidthOfTypeStr(printType(v.getType)))(dag.False)
                    case Some(op) => evalOpForResult(op, k, v)
              inProgress -= k
              valCache(k) = res
              res

      def evalOutput(outIdx: Int): Vector[Int] =
        outOpOpt match
          case Some(outOp) if outIdx < outOp.getNumOperands.toInt => evalVal(outOp.getOperand(outIdx.toLong))
          case _                                                  => Vector.empty

      private def evalOpForResult(op: Operation, resKey: Long, resVal: Value): Vector[Int] =
        val name = op.getName.str
        name match
          case "hw.constant" =>
            val (v, w) = parseIntAttr(printAttr(op.getInherentAttributeByName("value")))
            dag.bvConst(v, w)

          case "hw.wire" | "seq.from_clock" | "seq.to_clock" =>
            if op.getNumOperands.toInt >= 1 then evalVal(op.getOperand(0))
            else Vector.fill(bitWidthOfTypeStr(printType(resVal.getType)))(dag.False)

          case "hw.bitcast" =>
            val inBits = evalVal(op.getOperand(0))
            val outW   = bitWidthOfTypeStr(printType(resVal.getType))
            if inBits.size == outW then inBits
            else if inBits.size > outW then inBits.take(outW)
            else inBits ++ Vector.fill(outW - inBits.size)(dag.False)

          case "comb.and" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reduce(dag.bvAnd)

          case "comb.or" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reduce(dag.bvOr)

          case "comb.xor" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reduce(dag.bvXor)

          case "comb.add" =>
            (0 until op.getNumOperands.toInt)
              .map(i => evalVal(op.getOperand(i.toLong)))
              .reduce((a, b) => dag.bvAdd(a, b))

          case "comb.sub" =>
            dag.bvSub(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))

          case "comb.mul" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reduce(dag.bvMul)

          case "comb.shl" =>
            dag.bvShl(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))

          case "comb.shru" =>
            dag.bvShr(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)), arithmetic = false)

          case "comb.shrs" =>
            dag.bvShr(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)), arithmetic = true)

          case "comb.mux" =>
            val sel = evalVal(op.getOperand(0)).headOption.getOrElse(dag.False)
            dag.bvMux(sel, evalVal(op.getOperand(1)), evalVal(op.getOperand(2)))

          case "comb.concat" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "comb.extract" =>
            val src    = evalVal(op.getOperand(0))
            val lowBit = parseIntAttr(printAttr(op.getInherentAttributeByName("lowBit")))._1.toInt
            val outW   = bitWidthOfTypeStr(printType(resVal.getType))
            Vector.tabulate(outW)(i => if lowBit + i < src.size then src(lowBit + i) else dag.False)

          case "comb.replicate" =>
            val src  = evalVal(op.getOperand(0))
            val outW = bitWidthOfTypeStr(printType(resVal.getType))
            if src.isEmpty then Vector.fill(outW)(dag.False) else Vector.tabulate(outW)(i => src(i % src.size))

          case "comb.parity" =>
            Vector(evalVal(op.getOperand(0)).foldLeft(dag.False)(dag.xor))

          case "comb.icmp" =>
            val a    = evalVal(op.getOperand(0))
            val b    = evalVal(op.getOperand(1))
            val pred = parseIntAttr(printAttr(op.getInherentAttributeByName("predicate")))._1.toInt
            val bit  = pred match
              case 0 | 10 | 12 => dag.bvEq(a, b)
              case 1 | 11 | 13 => dag.bvNe(a, b)
              case 2           => dag.bvSlt(a, b)
              case 3           => dag.bvSle(a, b)
              case 4           => dag.bvSlt(b, a)
              case 5           => dag.bvSle(b, a)
              case 6           => dag.bvUlt(a, b)
              case 7           => dag.bvUle(a, b)
              case 8           => dag.bvUlt(b, a)
              case 9           => dag.bvUle(b, a)
              case _           => dag.False
            Vector(bit)

          case "hw.array_create" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "hw.array_get" =>
            val arrBits = evalVal(op.getOperand(0))
            val idxBits = evalVal(op.getOperand(1))
            val elemW   = bitWidthOfTypeStr(printType(resVal.getType))
            val numEl   = if elemW > 0 then arrBits.size / elemW else 0
            if numEl <= 0 then Vector.fill(elemW)(dag.False)
            else
              var res = arrBits.slice(0, elemW)
              for e <- 1 until numEl do
                val eq  = dag.bvEq(idxBits, dag.bvConst(BigInt(e), idxBits.size))
                val elV = arrBits.slice(e * elemW, (e + 1) * elemW)
                res = dag.bvMux(eq, elV, res)
              res

          case "hw.array_concat" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "hw.array_slice" =>
            val arrBits = evalVal(op.getOperand(0))
            val outW    = bitWidthOfTypeStr(printType(resVal.getType))
            if arrBits.size >= outW then arrBits.take(outW) else arrBits ++ Vector.fill(outW - arrBits.size)(dag.False)

          case "hw.instance" =>
            val opKey = op.segment.get(ValueLayout.ADDRESS, 0).address()
            subScopes.get(opKey) match
              case Some(child) =>
                var rIdx = 0
                while rIdx < op.getNumResults.toInt && valueKey(op.getResult(rIdx.toLong)) != resKey do rIdx += 1
                child.evalOutput(rIdx)
              case None        =>
                // Already populated in `valCache` for blackbox outputs during Phase 1
                valCache.getOrElse(resKey, Vector.fill(bitWidthOfTypeStr(printType(resVal.getType)))(dag.False))

          case _ =>
            Vector.fill(bitWidthOfTypeStr(printType(resVal.getType)))(dag.False)
    end Scope

    val allScopes   = mutable.ArrayBuffer.empty[Scope]
    val bbOutFixups = mutable.ArrayBuffer.empty[() => Unit]

    def buildScope(modName: String, modOp: Operation, instPrefix: String, argThunks: Vector[() => Vector[Int]]): Scope =
      val sc = new Scope(modName, modOp, instPrefix, argThunks)
      allScopes += sc

      // Allocate State bits for all `seq.firreg` / `seq.compreg` and cutpoints for `seq.firmem*` in this scope
      for op <- sc.opsInBody do
        op.getName.str match
          case "seq.firreg" | "seq.compreg" | "seq.compreg.ce" =>
            val res      = op.getResult(0)
            val width    = bitWidthOfTypeStr(printType(res.getType))
            val rawName  = extractStringAttr(op, "name").filter(_.nonEmpty).getOrElse(s"reg_${statesBuf.size}")
            val isPrimFf = fpgaCellStyle && isFpgaFfPrim(modName) && width == 1
            val rName    = if isPrimFf then rawName else sc.uniqueRegName(rawName)
            val startIdx = statesBuf.size
            val initVal  = if isPrimFf then isFpgaFfInitOne(modName) else false
            val qBits    = Vector.tabulate(width) { bit =>
              val sIdx = statesBuf.size
              if isPrimFf then
                val parentMod = instPrefix.split('/').dropRight(1).mkString(".")
                statesBuf += TsBitSignal(
                  name = instPrefix,
                  module = parentMod,
                  regBase = instPrefix,
                  bitIndex = 0,
                  initVal = initVal
                )
              else
                val fullBase = if instPrefix.isEmpty then rName else s"$instPrefix.$rName"
                statesBuf += TsBitSignal(
                  name = s"$fullBase[$bit]",
                  module = instPrefix,
                  regBase = fullBase,
                  bitIndex = bit,
                  initVal = false
                )
              nextBuf += dag.False
              dag.state(sIdx)
            }
            sc.valCache(valueKey(res)) = qBits
            sc.regOps += ((op, startIdx, width))

          case "seq.firmem" =>
            val mName = extractStringAttr(op, "name").filter(_.nonEmpty).getOrElse(s"mem_${sc.firmemNames.size}")
            sc.firmemNames(valueKey(op.getResult(0))) = mName

          case "seq.firmem.read_port" =>
            val memKey = valueKey(op.getOperand(0))
            val mName  = sc.firmemNames.getOrElse(memKey, "mem")
            val rIdx   = sc.firmemRdCnt.getOrElse(memKey, 0)
            sc.firmemRdCnt(memKey) = rIdx + 1
            val bbPref = if instPrefix.isEmpty then s"bb:$mName" else s"bb:$instPrefix.$mName"
            val resV   = op.getResult(0)
            val dataW  = bitWidthOfTypeStr(printType(resV.getType))
            sc.valCache(valueKey(resV)) = allocInputBits(s"$bbPref.R${rIdx}_data", dataW)
            bbOutFixups += (() => {
              // Operands: (0) mem, (1) addr, (2) clock, optional (3) enable
              val addrBits = sc.evalVal(op.getOperand(1))
              if addrBits.nonEmpty then emitOutputs(s"$bbPref.R${rIdx}_addr", addrBits)
              if op.getNumOperands.toInt >= 4 then
                val enBits = sc.evalVal(op.getOperand(3))
                if enBits.nonEmpty then emitOutputs(s"$bbPref.R${rIdx}_en", enBits)
            })

          case "seq.firmem.write_port" =>
            val memKey = valueKey(op.getOperand(0))
            val mName  = sc.firmemNames.getOrElse(memKey, "mem")
            val wIdx   = sc.firmemWrCnt.getOrElse(memKey, 0)
            sc.firmemWrCnt(memKey) = wIdx + 1
            val bbPref = if instPrefix.isEmpty then s"bb:$mName" else s"bb:$instPrefix.$mName"
            bbOutFixups += (() => {
              // Operands: (0) mem, (1) addr, (2) clock, (3) enable, (4) data, optional (5) mask
              val nOps = op.getNumOperands.toInt
              if nOps >= 2 then
                val addrBits = sc.evalVal(op.getOperand(1))
                if addrBits.nonEmpty then emitOutputs(s"$bbPref.W${wIdx}_addr", addrBits)
              if nOps >= 4 then
                val op3 = sc.evalVal(op.getOperand(3))
                if op3.nonEmpty then emitOutputs(s"$bbPref.W${wIdx}_op3", op3)
              if nOps >= 5 then
                val op4 = sc.evalVal(op.getOperand(4))
                if op4.nonEmpty then emitOutputs(s"$bbPref.W${wIdx}_op4", op4)
              if nOps >= 6 then
                val op5 = sc.evalVal(op.getOperand(5))
                if op5.nonEmpty then emitOutputs(s"$bbPref.W${wIdx}_op5", op5)
            })

          case "seq.firmem.read_write_port" =>
            val memKey = valueKey(op.getOperand(0))
            val mName  = sc.firmemNames.getOrElse(memKey, "mem")
            val rwIdx  = sc.firmemRwCnt.getOrElse(memKey, 0)
            sc.firmemRwCnt(memKey) = rwIdx + 1
            val bbPref = if instPrefix.isEmpty then s"bb:$mName" else s"bb:$instPrefix.$mName"
            val resV   = op.getResult(0)
            val dataW  = bitWidthOfTypeStr(printType(resV.getType))
            sc.valCache(valueKey(resV)) = allocInputBits(s"$bbPref.RW${rwIdx}_rdata", dataW)
            bbOutFixups += (() => {
              for oi <- 1 until op.getNumOperands.toInt do
                val tStr = printType(op.getOperand(oi.toLong).getType)
                if tStr != "!seq.clock" && tStr != "clock" then
                  val bits = sc.evalVal(op.getOperand(oi.toLong))
                  if bits.nonEmpty then emitOutputs(s"$bbPref.RW${rwIdx}_op$oi", bits)
            })
          case _                            => ()

      // Recursively instantiate all child `hw.instance`s (with lazy arg thunks) & blackbox cutpoints
      for op <- sc.opsInBody if op.getName.str == "hw.instance" do
        val opKey      = op.segment.get(ValueLayout.ADDRESS, 0).address()
        val instName   = extractStringAttr(op, "instanceName").getOrElse(s"inst_${allScopes.size}")
        val calleeName = extractModSymbolRef(op, "moduleName")
        val sep        = if fpgaCellStyle then "/" else "."
        val subPrefix  = if instPrefix.isEmpty then instName else s"$instPrefix$sep$instName"

        val isBb = !hwMods.contains(calleeName) || (fpgaCellStyle && isBlackboxPrim(calleeName))
        if !isBb then
          val calleeOp = hwMods(calleeName)
          val thunks   = Vector.tabulate(op.getNumOperands.toInt)(i => () => sc.evalVal(op.getOperand(i.toLong)))
          val child    = buildScope(calleeName, calleeOp, subPrefix, thunks)
          sc.subScopes(opKey) = child
        else
          val argNames = extractStringArray(op, "argNames")
          val resNames = extractStringArray(op, "resultNames")
          val bbPref   = s"bb:${subPrefix.replace('/', '.')}"
          for r <- 0 until op.getNumResults.toInt do
            val pName = if r < resNames.size then resNames(r) else s"out$r"
            val resV  = op.getResult(r.toLong)
            val w     = bitWidthOfTypeStr(printType(resV.getType))
            // For RAMB18E2/RAMB36E2 only expose DOUTADOUT/DOUTBDOUT as read-data cutpoint inputs
            val bits  =
              if fpgaCellStyle && isBlackboxPrim(calleeName) && pName != "DOUTADOUT" && pName != "DOUTBDOUT" then
                Vector.fill(w)(dag.False)
              else allocInputBits(s"$bbPref.$pName", w)
            sc.valCache(valueKey(resV)) = bits
          bbOutFixups += (() => {
            for i <- 0 until op.getNumOperands.toInt do
              val pName = if i < argNames.size then argNames(i) else s"in$i"
              val keep  =
                if fpgaCellStyle && isBlackboxPrim(calleeName) then
                  pName == "ADDRARDADDR" || pName == "ADDRBWRADDR" || pName == "DINADIN" || pName == "DINBDIN" ||
                  pName == "WEA" || pName == "WEBWE"
                else true
              if keep then
                val bits = sc.evalVal(op.getOperand(i.toLong))
                if bits.nonEmpty then emitOutputs(s"$bbPref.$pName", bits)
          })
      sc

    // Phase 1: Instantiate top-level module & entire hierarchy
    val topModType  = parseModType(printAttr(topMod.getInherentAttributeByName("module_type")))
    val topInPorts  = topModType.filter(!_.isOutput)
    val topOutPorts = topModType.filter(_.isOutput)
    val clockNames  = Set("clock", "clk", "fame_mem_drain_clk")

    val topArgBits = topInPorts.map { p =>
      if p.isClock || p.width == 0 || (fpgaCellStyle && clockNames.contains(p.name)) then Vector.empty
      else allocInputBits(p.name, p.width)
    }

    val topScope = buildScope(targetModuleName, topMod, "", topArgBits.map(v => () => v))

    // Phase 2: Bind every register's next-state DAG across all scopes
    for sc <- allScopes; (op, startIdx, width) <- sc.regOps do
      val name   = op.getName.str
      val nextIn = sc.evalVal(op.getOperand(0))
      val qBits  = sc.valCache(valueKey(op.getResult(0)))
      val dBits  = name match
        case "seq.firreg" | "seq.compreg" =>
          if op.getNumOperands.toInt >= 4 then
            val rst    = sc.evalVal(op.getOperand(2)).headOption.getOrElse(dag.False)
            val rstVal = sc.evalVal(op.getOperand(3))
            dag.bvMux(rst, rstVal, nextIn)
          else nextIn
        case "seq.compreg.ce"             =>
          val ce    = sc.evalVal(op.getOperand(2)).headOption.getOrElse(dag.True)
          val ceMux = dag.bvMux(ce, nextIn, qBits)
          if op.getNumOperands.toInt >= 5 then
            val rst    = sc.evalVal(op.getOperand(3)).headOption.getOrElse(dag.False)
            val rstVal = sc.evalVal(op.getOperand(4))
            dag.bvMux(rst, rstVal, ceMux)
          else ceMux
        case _                            => nextIn
      for b <- 0 until width do nextBuf(startIdx + b) = if b < dBits.size then dBits(b) else dag.False

    bbOutFixups.foreach(_.apply())

    for (p, idx) <- topOutPorts.zipWithIndex do
      if !p.isClock && p.width > 0 && !(fpgaCellStyle && clockNames.contains(p.name)) then
        emitOutputs(p.name, topScope.evalOutput(idx))

    BooleanTransitionSystem(
      name = targetModuleName,
      inputs = inputsBuf.toVector,
      outputs = outputsBuf.toVector,
      states = statesBuf.toVector,
      nextStates = nextBuf.toVector,
      nodes = dag.result
    )
end CirctHwIrExtractor
