// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils

import org.llvm.circt.CAPI.{
  firrtlTypeIsAClock,
  hwArrayTypeGetElementType,
  hwGetBitWidth,
  hwModuleTypeGetInputName,
  hwModuleTypeGetInputType,
  hwModuleTypeGetNumInputs,
  hwModuleTypeGetNumOutputs,
  hwModuleTypeGetOutputName,
  hwModuleTypeGetOutputType,
  hwStructTypeGetFieldIndex,
  hwStructTypeGetFieldNum,
  hwStructTypeGetNumFields,
  hwTypeAliasTypeGetCanonicalType,
  hwTypeIsAArrayType,
  hwTypeIsAModuleType,
  hwTypeIsAStructType,
  hwTypeIsATypeAliasType,
  seqTypeIsAClock
}
import org.llvm.circt.HWStructFieldInfo
import org.llvm.mlir.CAPI.{
  mlirArrayAttrGetElement,
  mlirArrayAttrGetNumElements,
  mlirAttributeIsAArray,
  mlirAttributeIsABool,
  mlirAttributeIsADenseBoolArray,
  mlirAttributeIsADenseI32Array,
  mlirAttributeIsAFlatSymbolRef,
  mlirAttributeIsAInteger,
  mlirAttributeIsAString,
  mlirAttributeIsAType,
  mlirBoolAttrGetValue,
  mlirDenseArrayGetNumElements,
  mlirDenseBoolArrayGetElement,
  mlirDenseI32ArrayGetElement,
  mlirFlatSymbolRefAttrGetValue,
  mlirIntegerAttrGetValueBitWidth,
  mlirIntegerAttrGetValueNumWords,
  mlirIntegerAttrGetValueWords,
  mlirStringAttrGetValue,
  mlirTypeAttrGetValue
}
import org.llvm.mlir.scalalib.capi.ir.{Attribute, Block, Context, Module as MlirModule, Operation, Type, Value, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}

import java.lang.foreign.{Arena, ValueLayout}
import scala.collection.mutable

/** Generic CIRCT `hw`/`comb`/`seq` -> [[BooleanTransitionSystem]] extractor shared by BOTH:
  *   1. Pre-optimization Zaozi RTL (right after `firtool lowFIRRTLToHW` inside `GoldenGatePipeline`), AND
  *   2. Post-optimization Vivado `funcsim` netlists imported via `circt-verilog --ir-hw` + behavioral FPGA primitives!
  *
  * Uses native CIRCT/MLIR C-API type and attribute introspection (`CIRCTCAPIHW`, `CIRCTCAPISeq`, `MLIR`) with zero
  * text/regex parsing, plus demand-driven per-bit evaluation across module boundaries so arbitrary bidirectional
  * inter-module wires, partial vector self-dependencies, and cyclic `seq.firreg` feedback loops flatten accurately.
  */
object CirctHwIrExtractor:
  private final case class HwPort(name: String, isOutput: Boolean, isClock: Boolean, width: Int)

  private def valueKey(v: Value): Long =
    v.segment.get(ValueLayout.ADDRESS, 0).address()

  private def canonicalHwType(
    t:           Type
  )(
    using arena: Arena
  ): Type =
    var cur = t
    while hwTypeIsATypeAliasType(cur.segment) do cur = new Type(hwTypeAliasTypeGetCanonicalType(arena, cur.segment))
    cur

  private def isClockType(
    t: Type
  )(
    using Arena
  ): Boolean =
    val ct = canonicalHwType(t)
    seqTypeIsAClock(ct.segment) || firrtlTypeIsAClock(ct.segment)

  private def hwBitWidth(
    t: Type
  )(
    using Arena
  ): Int =
    val ct = canonicalHwType(t)
    if isClockType(ct) then 0
    else
      val w = hwGetBitWidth(ct.segment)
      if w < 0L then 0 else w.toInt

  /** Computes the LSB-first `(lowBitOffset, bitWidth)` slice for field `fieldIdx` of a CIRCT `!hw.struct<...>` using
    * native `hwStructTypeGetNumFields` / `hwStructTypeGetFieldNum` / `hwGetBitWidth` (CIRCT packs field 0 into the MSBs
    * and the last field into the LSBs, matching `comb.concat` + `hw.bitcast`).
    */
  private def structFieldSlice(
    stType:      Type,
    fieldIdx:    Int
  )(
    using arena: Arena
  ): (Int, Int) =
    val ct = canonicalHwType(stType)
    if !hwTypeIsAStructType(ct.segment) then (0, 0)
    else
      val n = hwStructTypeGetNumFields(ct.segment).toInt
      if fieldIdx < 0 || fieldIdx >= n then (0, 0)
      else
        def fieldWidth(i: Int): Int =
          val fi = hwStructTypeGetFieldNum(arena, ct.segment, i)
          hwBitWidth(new Type(HWStructFieldInfo.`type`(fi)))
        val w = fieldWidth(fieldIdx)
        var lowOff = 0
        var j      = fieldIdx + 1
        while j < n do
          lowOff += fieldWidth(j)
          j += 1
        (lowOff, w)

  private def structFieldIndexByName(
    stType:      Type,
    fieldName:   String
  )(
    using arena: Arena
  ): Int =
    val ct = canonicalHwType(stType)
    if !hwTypeIsAStructType(ct.segment) then -1
    else
      val idxAttr = new Attribute(hwStructTypeGetFieldIndex(arena, ct.segment, fieldName.toStringRef.segment))
      if idxAttr.isNull then -1 else readIntAttr(idxAttr)._1.toInt

  private def arrayElemBitWidth(
    arrType:     Type
  )(
    using arena: Arena
  ): Int =
    val ct = canonicalHwType(arrType)
    if !hwTypeIsAArrayType(ct.segment) then 0
    else hwBitWidth(new Type(hwArrayTypeGetElementType(arena, ct.segment)))

  /** Reads structured input/output ports of an `hw.module` directly via `hwModuleTypeGet*` C-API. */
  private def readModulePorts(
    modOp:       Operation
  )(
    using arena: Arena
  ): (Vector[HwPort], Vector[HwPort]) =
    val mtAttr = modOp.getInherentAttributeByName("module_type")
    require(
      !mtAttr.isNull && mlirAttributeIsAType(mtAttr.segment),
      s"CirctHwIrExtractor: hw.module '${extractSymName(modOp)}' missing TypeAttr module_type"
    )
    val modT   = canonicalHwType(new Type(mlirTypeAttrGetValue(arena, mtAttr.segment)))
    require(
      hwTypeIsAModuleType(modT.segment),
      s"CirctHwIrExtractor: hw.module '${extractSymName(modOp)}' module_type is not HWModuleType"
    )
    val nIn    = hwModuleTypeGetNumInputs(modT.segment).toInt
    val inPs   = Vector.tabulate(nIn) { i =>
      val pName = StringRef(hwModuleTypeGetInputName(arena, modT.segment, i.toLong)).toScalaString
      val pType = new Type(hwModuleTypeGetInputType(arena, modT.segment, i.toLong))
      val isClk = isClockType(pType)
      HwPort(pName, isOutput = false, isClock = isClk, width = if isClk then 0 else hwBitWidth(pType))
    }
    val nOut   = hwModuleTypeGetNumOutputs(modT.segment).toInt
    val outPs  = Vector.tabulate(nOut) { i =>
      val pName = StringRef(hwModuleTypeGetOutputName(arena, modT.segment, i.toLong)).toScalaString
      val pType = new Type(hwModuleTypeGetOutputType(arena, modT.segment, i.toLong))
      val isClk = isClockType(pType)
      HwPort(pName, isOutput = true, isClock = isClk, width = if isClk then 0 else hwBitWidth(pType))
    }
    (inPs, outPs)

  /** Reads an arbitrary-precision MLIR `IntegerAttr` or `BoolAttr` directly from its APInt words via C-API (zero
    * truncation for arbitrary widths > 64-bit, zero string parsing).
    */
  private def readIntAttr(
    attr:        Attribute
  )(
    using arena: Arena
  ): (BigInt, Int) =
    if attr.isNull then
      throw new IllegalArgumentException("CirctHwIrExtractor: expected integer/bool attribute, got null")
    else if mlirAttributeIsABool(attr.segment) then
      (if mlirBoolAttrGetValue(attr.segment) then BigInt(1) else BigInt(0), 1)
    else if mlirAttributeIsAInteger(attr.segment) then
      val width    = mlirIntegerAttrGetValueBitWidth(attr.segment)
      val numWords = mlirIntegerAttrGetValueNumWords(attr.segment)
      if width <= 0 || numWords <= 0 then (BigInt(0), math.max(0, width))
      else
        val buf = arena.allocate(ValueLayout.JAVA_LONG, numWords.toLong)
        mlirIntegerAttrGetValueWords(attr.segment, buf)
        var acc = BigInt(0)
        var i   = numWords - 1
        while i >= 0 do
          val w = buf.getAtIndex(ValueLayout.JAVA_LONG, i.toLong)
          val u = if w >= 0L then BigInt(w) else BigInt(w & Long.MaxValue).setBit(63)
          acc = (acc << 64) | u
          i -= 1
        (acc, width)
    else throw new IllegalArgumentException("CirctHwIrExtractor: expected MLIR IntegerAttr or BoolAttr")

  /** Reads a `DenseBoolArrayAttr` (or `ArrayAttr` of bool/int attrs) directly via C-API. */
  private def readBoolArrayAttr(
    attr:        Attribute
  )(
    using arena: Arena
  ): Vector[Boolean] =
    if attr.isNull then Vector.empty
    else if mlirAttributeIsADenseBoolArray(attr.segment) then
      val n = mlirDenseArrayGetNumElements(attr.segment).toInt
      Vector.tabulate(n)(i => mlirDenseBoolArrayGetElement(attr.segment, i.toLong))
    else if mlirAttributeIsAArray(attr.segment) then
      val n = mlirArrayAttrGetNumElements(attr.segment).toInt
      Vector.tabulate(n) { i =>
        val elem = new Attribute(mlirArrayAttrGetElement(arena, attr.segment, i.toLong))
        readIntAttr(elem)._1 != BigInt(0)
      }
    else Vector.empty

  /** Reads a `DenseI32ArrayAttr` (e.g. `operandSegmentSizes`) directly via C-API. */
  private def readI32ArrayAttr(
    attr:        Attribute
  )(
    using arena: Arena
  ): Vector[Int] =
    if attr.isNull then Vector.empty
    else if mlirAttributeIsADenseI32Array(attr.segment) then
      val n = mlirDenseArrayGetNumElements(attr.segment).toInt
      Vector.tabulate(n)(i => mlirDenseI32ArrayGetElement(attr.segment, i.toLong))
    else if mlirAttributeIsAArray(attr.segment) then
      val n = mlirArrayAttrGetNumElements(attr.segment).toInt
      Vector.tabulate(n) { i =>
        val elem = new Attribute(mlirArrayAttrGetElement(arena, attr.segment, i.toLong))
        readIntAttr(elem)._1.toInt
      }
    else Vector.empty

  /** Flattens an `hw.aggregate_constant` `fields` `ArrayAttr` recursively via C-API (MSB-first declaration order). */
  private def flattenAggregateAttrBits(
    attr:        Attribute,
    dag:         BoolDagBuilder
  )(
    using arena: Arena
  ): Vector[Int] =
    if attr.isNull then Vector.empty
    else if mlirAttributeIsAArray(attr.segment) then
      val n = mlirArrayAttrGetNumElements(attr.segment).toInt
      (0 until n)
        .map(i => flattenAggregateAttrBits(new Attribute(mlirArrayAttrGetElement(arena, attr.segment, i.toLong)), dag))
        .reverse
        .flatten
        .toVector
    else
      val (v, w) = readIntAttr(attr)
      dag.bvConst(v, w)

  private def flattenAggregateAttrBools(
    attr:        Attribute
  )(
    using arena: Arena
  ): Vector[Boolean] =
    if attr.isNull then Vector.empty
    else if mlirAttributeIsAArray(attr.segment) then
      val n = mlirArrayAttrGetNumElements(attr.segment).toInt
      (0 until n)
        .map(i => flattenAggregateAttrBools(new Attribute(mlirArrayAttrGetElement(arena, attr.segment, i.toLong))))
        .reverse
        .flatten
        .toVector
    else
      val (v, w) = readIntAttr(attr)
      Vector.tabulate(w)(bit => v.testBit(bit))

  private def extractStringAttr(
    op:       Operation,
    attrName: String
  )(
    using Arena
  ): Option[String] =
    val a = op.getInherentAttributeByName(attrName)
    if !a.isNull && mlirAttributeIsAString(a.segment) then Some(a.stringAttrGetValue)
    else
      val d = op.getDiscardableAttributeByName(attrName)
      if !d.isNull && mlirAttributeIsAString(d.segment) then Some(d.stringAttrGetValue) else None

  private def extractSymName(
    op: Operation
  )(
    using Arena
  ): String =
    extractStringAttr(op, "sym_name").getOrElse("")

  private def extractStringArray(
    op:          Operation,
    attrName:    String
  )(
    using arena: Arena
  ): Vector[String] =
    val a = op.getInherentAttributeByName(attrName)
    if a.isNull || !mlirAttributeIsAArray(a.segment) then Vector.empty
    else
      val n = mlirArrayAttrGetNumElements(a.segment).toInt
      Vector.tabulate(n) { i =>
        val elem = mlirArrayAttrGetElement(arena, a.segment, i.toLong)
        if mlirAttributeIsAString(elem) then StringRef(mlirStringAttrGetValue(arena, elem)).toScalaString
        else ""
      }

  private def extractModSymbolRef(
    op:          Operation,
    attrName:    String
  )(
    using arena: Arena
  ): String =
    val a = op.getInherentAttributeByName(attrName)
    if a.isNull then ""
    else if mlirAttributeIsAFlatSymbolRef(a.segment) then
      StringRef(mlirFlatSymbolRefAttrGetValue(arena, a.segment)).toScalaString
    else if mlirAttributeIsAString(a.segment) then a.stringAttrGetValue
    else ""

  private def isFpgaFfPrim(modName: String): Boolean =
    val base = modName.split('_').head
    base == "FDRE" || base == "FDSE" || base == "FDCE" || base == "FDPE"

  private def isFpgaFfInitOne(modName: String): Boolean =
    val base = modName.split('_').head
    base == "FDSE" || base == "FDPE"

  private def isBlackboxPrim(modName: String): Boolean =
    val base = modName.split('_').head
    base == "RAMB18E2" || base == "RAMB36E2"

  private def isClockGateCallee(calleeName: String): Boolean =
    calleeName == "AbstractClockGate" || calleeName == "BUFGCE" || calleeName == "BUFGCTRL" ||
      calleeName == "FameXilinxBufgctrlGate"

  private final case class CompRegOperands(
    inputVal:   Value,
    clkVal:     Value,
    ceValOpt:   Option[Value],
    resetOpt:   Option[(Value, Value)],
    initialOpt: Option[Value])

  /** Decodes `seq.compreg` / `seq.compreg.ce` / `seq.firreg` operands accurately via `operandSegmentSizes`. */
  private def decodeRegOperands(
    op:      Operation,
    modName: String
  )(
    using Arena
  ): CompRegOperands =
    val name = op.getName.str
    val nOps = op.getNumOperands.toInt
    name match
      case "seq.firreg"     =>
        val rstOpt =
          if nOps >= 4 then Some((op.getOperand(2), op.getOperand(3)))
          else None
        CompRegOperands(op.getOperand(0), op.getOperand(1), None, rstOpt, None)
      case "seq.compreg"    =>
        val segs = readI32ArrayAttr(op.getInherentAttributeByName("operandSegmentSizes"))
        if segs.size == 5 then
          var idx    = 0
          val inV    = op.getOperand(idx.toLong); idx += segs(0)
          val clkV   = op.getOperand(idx.toLong); idx += segs(1)
          val rstV   = if segs(2) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          val rstVal = if segs(3) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          val initV  = if segs(4) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          CompRegOperands(inV, clkV, None, rstV.zip(rstVal), initV)
        else
          val rstOpt = if nOps >= 4 then Some((op.getOperand(2), op.getOperand(3))) else None
          CompRegOperands(op.getOperand(0), op.getOperand(1), None, rstOpt, None)
      case "seq.compreg.ce" =>
        val segs = readI32ArrayAttr(op.getInherentAttributeByName("operandSegmentSizes"))
        if segs.size == 6 then
          var idx    = 0
          val inV    = op.getOperand(idx.toLong); idx += segs(0)
          val clkV   = op.getOperand(idx.toLong); idx += segs(1)
          val ceV    = op.getOperand(idx.toLong); idx += segs(2)
          val rstV   = if segs(3) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          val rstVal = if segs(4) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          val initV  = if segs(5) == 1 then { val v = op.getOperand(idx.toLong); idx += 1; Some(v) }
          else None
          CompRegOperands(inV, clkV, Some(ceV), rstV.zip(rstVal), initV)
        else
          val rstOpt = if nOps >= 5 then Some((op.getOperand(3), op.getOperand(4))) else None
          CompRegOperands(op.getOperand(0), op.getOperand(1), Some(op.getOperand(2)), rstOpt, None)
      case other            =>
        throw new IllegalStateException(s"CirctHwIrExtractor: unexpected register op '$other' in module '$modName'")

  /** Evaluates a pure constant initializer inside a `seq.initial` region to LSB-first booleans, rejecting unsupported
    * dynamic or non-constant initializers explicitly.
    */
  private def decodeSeqInitialValue(
    initVal:  Value,
    defByVal: collection.Map[Long, Operation],
    modName:  String
  )(
    using Arena
  ): Vector[Boolean] =
    val initOp = defByVal.getOrElse(
      valueKey(initVal),
      throw new IllegalStateException(
        s"CirctHwIrExtractor: unsupported non-seq.initial power-on value in module '$modName'"
      )
    )
    if initOp.getName.str != "seq.initial" then
      throw new IllegalStateException(
        s"CirctHwIrExtractor: expected seq.initial for register initialValue, got '${initOp.getName.str}' in module '$modName'"
      )
    if initOp.getNumOperands.toInt != 0 then
      throw new IllegalStateException(
        s"CirctHwIrExtractor: unsupported parameterized seq.initial with ${initOp.getNumOperands} operands in module '$modName'"
      )
    var resIdx = 0
    val target = valueKey(initVal)
    while resIdx < initOp.getNumResults.toInt && valueKey(initOp.getResult(resIdx.toLong)) != target do resIdx += 1
    if resIdx >= initOp.getNumResults.toInt then
      throw new IllegalStateException(
        s"CirctHwIrExtractor: failed to match seq.initial result index in module '$modName'"
      )

    val block     = initOp.getFirstRegion.getFirstBlock
    val innerOps  = FirrtlIrUtils.opsIn(block)
    val innerDefs = mutable.HashMap.empty[Long, Operation]
    for op <- innerOps do
      var r = 0
      while r < op.getNumResults.toInt do
        innerDefs(valueKey(op.getResult(r.toLong))) = op
        r += 1
    val yieldOp   = innerOps.find(_.getName.str == "seq.yield").getOrElse {
      throw new IllegalStateException(s"CirctHwIrExtractor: seq.initial missing seq.yield in module '$modName'")
    }
    if resIdx >= yieldOp.getNumOperands.toInt then
      throw new IllegalStateException(s"CirctHwIrExtractor: seq.yield arity mismatch in module '$modName'")

    def evalConstBits(v: Value): Vector[Boolean] =
      val op = innerDefs.getOrElse(
        valueKey(v),
        throw new IllegalStateException(
          s"CirctHwIrExtractor: unsupported non-constant value inside seq.initial in module '$modName'"
        )
      )
      op.getName.str match
        case "hw.constant"                                                              =>
          val (c, w) = readIntAttr(op.getInherentAttributeByName("value"))
          Vector.tabulate(w)(bit => c.testBit(bit))
        case "hw.aggregate_constant"                                                    =>
          val outW = hwBitWidth(v.getType)
          val bits = flattenAggregateAttrBools(op.getInherentAttributeByName("fields"))
          if bits.size == outW then bits
          else if bits.size > outW then bits.take(outW)
          else bits ++ Vector.fill(outW - bits.size)(false)
        case "hw.wire"                                                                  =>
          evalConstBits(op.getOperand(0))
        case "hw.bitcast"                                                               =>
          val inB  = evalConstBits(op.getOperand(0))
          val outW = hwBitWidth(v.getType)
          if inB.size == outW then inB
          else if inB.size > outW then inB.take(outW)
          else inB ++ Vector.fill(outW - inB.size)(false)
        case "comb.concat" | "hw.array_create" | "hw.array_concat" | "hw.struct_create" =>
          (0 until op.getNumOperands.toInt).map(i => evalConstBits(op.getOperand(i.toLong))).reverse.flatten.toVector
        case "comb.extract"                                                             =>
          val src    = evalConstBits(op.getOperand(0))
          val lowBit = readIntAttr(op.getInherentAttributeByName("lowBit"))._1.toInt
          val outW   = hwBitWidth(v.getType)
          Vector.tabulate(outW)(i => if lowBit + i < src.size then src(lowBit + i) else false)
        case "comb.replicate"                                                           =>
          val src  = evalConstBits(op.getOperand(0))
          val outW = hwBitWidth(v.getType)
          if src.isEmpty then Vector.fill(outW)(false) else Vector.tabulate(outW)(i => src(i % src.size))
        case "comb.reverse"                                                             =>
          evalConstBits(op.getOperand(0)).reverse
        case "comb.and"                                                                 =>
          (0 until op.getNumOperands.toInt)
            .map(i => evalConstBits(op.getOperand(i.toLong)))
            .reduce((a, b) => a.zip(b).map(_ && _))
        case "comb.or"                                                                  =>
          (0 until op.getNumOperands.toInt)
            .map(i => evalConstBits(op.getOperand(i.toLong)))
            .reduce((a, b) => a.zip(b).map(_ || _))
        case "comb.xor"                                                                 =>
          (0 until op.getNumOperands.toInt)
            .map(i => evalConstBits(op.getOperand(i.toLong)))
            .reduce((a, b) => a.zip(b).map(_ ^ _))
        case "comb.mux"                                                                 =>
          val sel = evalConstBits(op.getOperand(0)).headOption.getOrElse(false)
          if sel then evalConstBits(op.getOperand(1)) else evalConstBits(op.getOperand(2))
        case "hw.struct_extract"                                                        =>
          val stBits   = evalConstBits(op.getOperand(0))
          val stType   = op.getOperand(0).getType
          val fIdxAttr = op.getInherentAttributeByName("fieldIndex")
          val fIdx     =
            if !fIdxAttr.isNull then readIntAttr(fIdxAttr)._1.toInt
            else structFieldIndexByName(stType, extractStringAttr(op, "field").getOrElse(""))
          val (lo, w)  = structFieldSlice(stType, fIdx)
          val outW     = hwBitWidth(v.getType)
          val effW     = if w > 0 then w else outW
          Vector.tabulate(effW)(i => if lo + i < stBits.size then stBits(lo + i) else false)
        case other                                                                      =>
          throw new IllegalStateException(
            s"CirctHwIrExtractor: unsupported op '$other' inside seq.initial in module '$modName'"
          )

    evalConstBits(yieldOp.getOperand(resIdx.toLong))

  /** Proves from graph connectivity (never port spelling) whether a 1-bit top-level input is used exclusively as a
    * clock source across the module hierarchy (at least one proven clock sink and zero data sinks).
    */
  private def isProvenClockOnlyInput(
    topMod: Operation,
    inIdx:  Int,
    hwMods: collection.Map[String, Operation]
  )(
    using Arena
  ): Boolean =
    val bodyOpsCache = mutable.HashMap.empty[String, Vector[Operation]]
    def opsOf(modOp: Operation): Vector[Operation] =
      val nm = extractSymName(modOp)
      bodyOpsCache.getOrElseUpdate(nm, FirrtlIrUtils.opsIn(modOp.getFirstRegion.getFirstBlock))

    val visited = mutable.HashSet.empty[(String, Long)]
    var clkSink = false
    var dataUse = false

    def isConstantOp(op: Operation): Boolean = op.getName.str == "hw.constant"

    def traceValue(modOp: Operation, v: Value): Unit =
      if dataUse then return
      val modName = extractSymName(modOp)
      val vk      = valueKey(v)
      if !visited.add((modName, vk)) then return
      val ops     = opsOf(modOp)
      val defs    = mutable.HashMap.empty[Long, Operation]
      for op <- ops do
        var r = 0
        while r < op.getNumResults.toInt do
          defs(valueKey(op.getResult(r.toLong))) = op
          r += 1

      for op <- ops if !dataUse do
        val opName = op.getName.str
        var oi     = 0
        while oi < op.getNumOperands.toInt && !dataUse do
          if valueKey(op.getOperand(oi.toLong)) == vk then
            opName match
              case "seq.firreg" | "seq.compreg" | "seq.compreg.ce" =>
                if oi == 1 then clkSink = true else dataUse = true
              case "seq.to_clock"                                  =>
                clkSink = true
                if op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
              case "seq.from_clock" | "seq.clock_inv" | "hw.wire"  =>
                if op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
              case "seq.clock_gate"                                =>
                if oi == 0 then
                  clkSink = true
                  if op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
                else dataUse = true
              case "seq.clock_mux"                                 =>
                if oi == 1 || oi == 2 then
                  clkSink = true
                  if op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
                else dataUse = true
              case "comb.xor"                                      =>
                // Allow constant polarity inversion (e.g. `C ^ IS_C_INVERTED`) strictly if all other operands are constants
                val allOthersConst = (0 until op.getNumOperands.toInt).forall { j =>
                  j == oi || defs.get(valueKey(op.getOperand(j.toLong))).exists(isConstantOp)
                }
                if allOthersConst && op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
                else dataUse = true
              case "hw.instance"                                   =>
                val calleeName = extractModSymbolRef(op, "moduleName")
                val argNames   = extractStringArray(op, "argNames")
                val pName      = if oi < argNames.size then argNames(oi) else ""
                if isClockGateCallee(calleeName) then
                  if pName == "I" || pName == "I0" || pName == "I1" then
                    clkSink = true
                    if op.getNumResults.toInt > 0 then traceValue(modOp, op.getResult(0))
                  else dataUse = true
                else if isBlackboxPrim(calleeName) then
                  if pName == "CLKARDCLK" || pName == "CLKBWRCLK" then clkSink = true
                  else dataUse = true
                else
                  hwMods.get(calleeName) match
                    case Some(childMod) =>
                      val childBody = childMod.getFirstRegion.getFirstBlock
                      val childNIn  = readModulePorts(childMod)._1.size
                      if oi < childNIn then traceValue(childMod, childBody.getArgument(oi.toLong))
                      else dataUse = true
                    case None           =>
                      dataUse = true
              case _                                               =>
                dataUse = true
          oi += 1

    val topBody = topMod.getFirstRegion.getFirstBlock
    val topNIn  = readModulePorts(topMod)._1.size
    if inIdx < topNIn then traceValue(topMod, topBody.getArgument(inIdx.toLong))
    clkSink && !dataUse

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

    // Two-phase hierarchical instantiation with demand-driven per-bit evaluation:
    //   Phase 1 (`buildScope`): allocate ALL `seq.firreg`/`seq.compreg` State IDs & external/BRAM cutpoint inputs,
    //                           and wire lazy per-bit & per-port thunks across `hw.instance`.
    //   Phase 2 (`finalize`):   resolve all register next-states, cutpoint outputs, and top-level outputs!
    final class Scope(
      val modName:    String,
      val modOp:      Operation,
      val instPrefix: String,
      val argThunks:  Vector[() => Vector[Int]],
      val argBitThunks: Vector[Int => Int]):
      val body         = modOp.getFirstRegion.getFirstBlock
      val (inPorts, _) = readModulePorts(modOp)
      val opsInBody    = FirrtlIrUtils.opsIn(body)

      val argKeyToIdx = mutable.HashMap.empty[Long, Int]
      for idx <- inPorts.indices do argKeyToIdx(valueKey(body.getArgument(idx.toLong))) = idx

      val defByVal = mutable.HashMap.empty[Long, Operation]
      for op <- opsInBody do
        var r = 0
        while r < op.getNumResults.toInt do
          defByVal(valueKey(op.getResult(r.toLong))) = op
          r += 1

      val valCache      = mutable.HashMap.empty[Long, Vector[Int]]
      val bitCache      = mutable.HashMap.empty[(Long, Int), Int]
      val valInProgress = mutable.HashSet.empty[Long]
      val bitInProgress = mutable.HashSet.empty[(Long, Int)]
      val regOps        = mutable.ArrayBuffer.empty[(Operation, Int, Int)]
      val subScopes     = mutable.HashMap.empty[Long, Scope] // instOp addr -> child Scope
      val outOpOpt      = opsInBody.find(_.getName.str == "hw.output")
      val usedRegNames  = mutable.HashSet.empty[String]
      val firmemNames   = mutable.HashMap.empty[Long, String]
      val firmemRdCnt   = mutable.HashMap.empty[Long, Int]
      val firmemWrCnt   = mutable.HashMap.empty[Long, Int]
      val firmemRwCnt   = mutable.HashMap.empty[Long, Int]

      /** Allocates a strictly collision-free register name in this scope, reserving both base names and suffixes. */
      def uniqueRegName(raw: String): String =
        val sanitized = if raw.startsWith("$") then "_" + raw else raw
        if usedRegNames.add(sanitized) then sanitized
        else
          var suffix = 0
          var cand   = s"${sanitized}_$suffix"
          while !usedRegNames.add(cand) do
            suffix += 1
            cand = s"${sanitized}_$suffix"
          cand

      private def isBitDecomposableOp(op: Operation): Boolean =
        op.getName.str match
          case "hw.constant" | "hw.wire" | "seq.from_clock" | "seq.to_clock" | "seq.clock_inv" | "hw.bitcast" |
              "comb.concat" | "comb.extract" | "comb.replicate" | "comb.reverse" | "comb.and" | "comb.or" | "comb.xor" |
              "comb.mux" | "hw.array_create" | "hw.array_concat" | "hw.struct_create" | "hw.struct_extract" |
              "hw.struct_inject" | "hw.struct_explode" =>
            true
          case "hw.instance" =>
            val opKey = op.segment.get(ValueLayout.ADDRESS, 0).address()
            subScopes.contains(opKey)
          case _             =>
            false

      def evalBit(v: Value, bitIdx: Int): Int =
        val k = valueKey(v)
        valCache.get(k) match
          case Some(bits) =>
            if bitIdx >= 0 && bitIdx < bits.size then bits(bitIdx) else dag.False
          case None       =>
            val bk = (k, bitIdx)
            bitCache.get(bk) match
              case Some(nid) => nid
              case None      =>
                if bitInProgress.contains(bk) then
                  throw new IllegalStateException(
                    s"CirctHwIrExtractor: combinational bit cycle detected at bit $bitIdx in module '$modName'"
                  )
                bitInProgress += bk
                val res =
                  try
                    argKeyToIdx.get(k) match
                      case Some(idx) =>
                        if idx < argBitThunks.size then argBitThunks(idx)(bitIdx)
                        else dag.False
                      case None      =>
                        defByVal.get(k) match
                          case None     =>
                            throw new IllegalStateException(
                              s"CirctHwIrExtractor: unresolved SSA value in module '$modName'"
                            )
                          case Some(op) =>
                            if isBitDecomposableOp(op) then evalOpBit(op, k, v, bitIdx)
                            else
                              val full = evalValWhole(v)
                              if bitIdx >= 0 && bitIdx < full.size then full(bitIdx) else dag.False
                  finally bitInProgress -= bk
                bitCache(bk) = res
                res

      private def evalOpBit(op: Operation, resKey: Long, resVal: Value, bitIdx: Int): Int =
        val name = op.getName.str
        name match
          case "hw.constant" =>
            val (c, w) = readIntAttr(op.getInherentAttributeByName("value"))
            if bitIdx >= 0 && bitIdx < w && c.testBit(bitIdx) then dag.True else dag.False

          case "hw.wire" | "seq.from_clock" | "seq.to_clock" | "seq.clock_inv" =>
            if op.getNumOperands.toInt >= 1 then evalBit(op.getOperand(0), bitIdx) else dag.False

          case "hw.bitcast" =>
            val src  = op.getOperand(0)
            val srcW = hwBitWidth(src.getType)
            if bitIdx >= 0 && bitIdx < srcW then evalBit(src, bitIdx) else dag.False

          case "comb.concat" | "hw.array_create" | "hw.array_concat" | "hw.struct_create" =>
            // CIRCT orders operands MSB-first; operand (nOps - 1) occupies LSB bit 0.
            var offset = 0
            var idx    = op.getNumOperands.toInt - 1
            var found  = -1
            while idx >= 0 && found < 0 do
              val opV = op.getOperand(idx.toLong)
              val w   = hwBitWidth(opV.getType)
              if bitIdx >= offset && bitIdx < offset + w then found = evalBit(opV, bitIdx - offset)
              offset += w
              idx -= 1
            if found >= 0 then found else dag.False

          case "comb.extract" =>
            val lowBit = readIntAttr(op.getInherentAttributeByName("lowBit"))._1.toInt
            evalBit(op.getOperand(0), lowBit + bitIdx)

          case "comb.replicate" =>
            val src  = op.getOperand(0)
            val srcW = hwBitWidth(src.getType)
            if srcW <= 0 then dag.False else evalBit(src, bitIdx % srcW)

          case "comb.reverse" =>
            val src  = op.getOperand(0)
            val srcW = hwBitWidth(src.getType)
            val rev  = srcW - 1 - bitIdx
            if rev >= 0 && rev < srcW then evalBit(src, rev) else dag.False

          case "comb.and" =>
            (0 until op.getNumOperands.toInt).map(i => evalBit(op.getOperand(i.toLong), bitIdx)).reduce(dag.and)

          case "comb.or" =>
            (0 until op.getNumOperands.toInt).map(i => evalBit(op.getOperand(i.toLong), bitIdx)).reduce(dag.or)

          case "comb.xor" =>
            (0 until op.getNumOperands.toInt).map(i => evalBit(op.getOperand(i.toLong), bitIdx)).reduce(dag.xor)

          case "comb.mux" =>
            val sel = evalBit(op.getOperand(0), 0)
            dag.mux(sel, evalBit(op.getOperand(1), bitIdx), evalBit(op.getOperand(2), bitIdx))

          case "hw.struct_extract" =>
            val stType   = op.getOperand(0).getType
            val fIdxAttr = op.getInherentAttributeByName("fieldIndex")
            val fIdx     =
              if !fIdxAttr.isNull then readIntAttr(fIdxAttr)._1.toInt
              else structFieldIndexByName(stType, extractStringAttr(op, "field").getOrElse(""))
            val (lo, _)  = structFieldSlice(stType, fIdx)
            evalBit(op.getOperand(0), lo + bitIdx)

          case "hw.struct_inject" =>
            val stType   = op.getOperand(0).getType
            val fIdxAttr = op.getInherentAttributeByName("fieldIndex")
            val fIdx     =
              if !fIdxAttr.isNull then readIntAttr(fIdxAttr)._1.toInt
              else structFieldIndexByName(stType, extractStringAttr(op, "field").getOrElse(""))
            val (lo, w)  = structFieldSlice(stType, fIdx)
            if bitIdx >= lo && bitIdx < lo + w then evalBit(op.getOperand(1), bitIdx - lo)
            else evalBit(op.getOperand(0), bitIdx)

          case "hw.struct_explode" =>
            val stType  = op.getOperand(0).getType
            var rIdx    = 0
            while rIdx < op.getNumResults.toInt && valueKey(op.getResult(rIdx.toLong)) != resKey do rIdx += 1
            val (lo, _) = structFieldSlice(stType, rIdx)
            evalBit(op.getOperand(0), lo + bitIdx)

          case "hw.instance" =>
            val opKey = op.segment.get(ValueLayout.ADDRESS, 0).address()
            val child = subScopes(opKey)
            var rIdx  = 0
            while rIdx < op.getNumResults.toInt && valueKey(op.getResult(rIdx.toLong)) != resKey do rIdx += 1
            child.evalOutputBit(rIdx, bitIdx)

          case other =>
            throw new IllegalStateException(
              s"CirctHwIrExtractor: internal error: unexpected bit-decomposable op '$other' in '$modName'"
            )

      def evalVal(v: Value): Vector[Int] =
        val k = valueKey(v)
        valCache.get(k) match
          case Some(bits) => bits
          case None       =>
            val canDecompose = argKeyToIdx.contains(k) || defByVal.get(k).exists(isBitDecomposableOp)
            val width        = if isClockType(v.getType) then 1 else hwBitWidth(v.getType)
            if canDecompose && width > 0 then
              val bits = Vector.tabulate(width)(b => evalBit(v, b))
              valCache(k) = bits
              bits
            else evalValWhole(v)

      private def evalValWhole(v: Value): Vector[Int] =
        val k = valueKey(v)
        valCache.get(k) match
          case Some(bits) => bits
          case None       =>
            if valInProgress.contains(k) then
              val opLabel = defByVal.get(k).map(_.getName.str).getOrElse("value")
              throw new IllegalStateException(
                s"CirctHwIrExtractor: combinational cycle detected while evaluating '$opLabel' in module '$modName'"
              )
            valInProgress += k
            val res =
              try
                argKeyToIdx.get(k) match
                  case Some(idx) =>
                    if idx < argThunks.size then argThunks(idx)()
                    else Vector.fill(hwBitWidth(v.getType))(dag.False)
                  case None      =>
                    defByVal.get(k) match
                      case None     =>
                        throw new IllegalStateException(
                          s"CirctHwIrExtractor: unresolved SSA value in module '$modName'"
                        )
                      case Some(op) => evalOpForResult(op, k, v)
              finally valInProgress -= k
            valCache(k) = res
            res

      def evalOutput(outIdx: Int): Vector[Int] =
        outOpOpt match
          case Some(outOp) if outIdx < outOp.getNumOperands.toInt => evalVal(outOp.getOperand(outIdx.toLong))
          case _                                                  => Vector.empty

      def evalOutputBit(outIdx: Int, bitIdx: Int): Int =
        outOpOpt match
          case Some(outOp) if outIdx < outOp.getNumOperands.toInt => evalBit(outOp.getOperand(outIdx.toLong), bitIdx)
          case _                                                  => dag.False

      private def evalOpForResult(op: Operation, resKey: Long, resVal: Value): Vector[Int] =
        val name = op.getName.str
        name match
          case "hw.constant" =>
            val (v, w) = readIntAttr(op.getInherentAttributeByName("value"))
            dag.bvConst(v, w)

          case "hw.aggregate_constant" =>
            val fieldsA = op.getInherentAttributeByName("fields")
            val outW    = hwBitWidth(resVal.getType)
            val bits    = flattenAggregateAttrBits(fieldsA, dag)
            if bits.size == outW then bits
            else if bits.size > outW then bits.take(outW)
            else bits ++ Vector.fill(outW - bits.size)(dag.False)

          case "hw.wire" | "seq.from_clock" | "seq.to_clock" | "seq.clock_inv" =>
            if op.getNumOperands.toInt >= 1 then evalVal(op.getOperand(0))
            else Vector.fill(hwBitWidth(resVal.getType))(dag.False)

          case "seq.const_clock" =>
            val vAttr = op.getInherentAttributeByName("value")
            val isHi  = !vAttr.isNull && readIntAttr(vAttr)._1 != BigInt(0)
            Vector(if isHi then dag.True else dag.False)

          case "seq.clock_gate" =>
            val inClkCe =
              if op.getNumOperands.toInt >= 1 then evalVal(op.getOperand(0)).headOption.getOrElse(dag.True)
              else dag.True
            val enBit   =
              if op.getNumOperands.toInt >= 2 then evalVal(op.getOperand(1)).headOption.getOrElse(dag.True)
              else dag.True
            val testBit =
              if op.getNumOperands.toInt >= 3 then evalVal(op.getOperand(2)).headOption.getOrElse(dag.False)
              else dag.False
            Vector(dag.and(inClkCe, dag.or(enBit, testBit)))

          case "seq.clock_mux" =>
            val cond   = evalVal(op.getOperand(0)).headOption.getOrElse(dag.False)
            val trueC  = evalVal(op.getOperand(1)).headOption.getOrElse(dag.True)
            val falseC = evalVal(op.getOperand(2)).headOption.getOrElse(dag.True)
            Vector(dag.mux(cond, trueC, falseC))

          case "hw.bitcast" =>
            val inBits = evalVal(op.getOperand(0))
            val outW   = hwBitWidth(resVal.getType)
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

          case "comb.divu" =>
            dag.bvDivRemU(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))._1

          case "comb.modu" =>
            dag.bvDivRemU(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))._2

          case "comb.divs" =>
            dag.bvDivRemS(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))._1

          case "comb.mods" =>
            dag.bvDivRemS(evalVal(op.getOperand(0)), evalVal(op.getOperand(1)))._2

          case "comb.reverse" =>
            evalVal(op.getOperand(0)).reverse

          case "comb.truth_table" =>
            // CIRCT `comb.truth_table %msb, ..., %lsb -> [t0, t1, ...]`: operand 0 is MSB of table index!
            val inBits  = (0 until op.getNumOperands.toInt)
              .map(i => evalVal(op.getOperand(i.toLong)).headOption.getOrElse(dag.False))
              .reverse
              .toVector
            val entries = readBoolArrayAttr(op.getInherentAttributeByName("lookupTable"))
            var init    = BigInt(0)
            for (b, idx) <- entries.zipWithIndex if b do init = init.setBit(idx)
            Vector(dag.lut(init, inBits))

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
            val lowBit = readIntAttr(op.getInherentAttributeByName("lowBit"))._1.toInt
            val outW   = hwBitWidth(resVal.getType)
            Vector.tabulate(outW)(i => if lowBit + i < src.size then src(lowBit + i) else dag.False)

          case "comb.replicate" =>
            val src  = evalVal(op.getOperand(0))
            val outW = hwBitWidth(resVal.getType)
            if src.isEmpty then Vector.fill(outW)(dag.False) else Vector.tabulate(outW)(i => src(i % src.size))

          case "comb.parity" =>
            Vector(evalVal(op.getOperand(0)).foldLeft(dag.False)(dag.xor))

          case "comb.icmp" =>
            val a    = evalVal(op.getOperand(0))
            val b    = evalVal(op.getOperand(1))
            val pred = readIntAttr(op.getInherentAttributeByName("predicate"))._1.toInt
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
              case other       =>
                throw new IllegalArgumentException(s"CirctHwIrExtractor: unsupported comb.icmp predicate $other")
            Vector(bit)

          case "hw.array_create" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "hw.array_get" =>
            val arrBits = evalVal(op.getOperand(0))
            val idxBits = evalVal(op.getOperand(1))
            val elemW   = hwBitWidth(resVal.getType)
            val numEl   = if elemW > 0 then arrBits.size / elemW else 0
            if numEl <= 0 then Vector.fill(elemW)(dag.False)
            else
              var res = arrBits.slice(0, elemW)
              for e <- 1 until numEl do
                val eq  = dag.bvEq(idxBits, dag.bvConst(BigInt(e), idxBits.size))
                val elV = arrBits.slice(e * elemW, (e + 1) * elemW)
                res = dag.bvMux(eq, elV, res)
              res

          case "hw.array_inject" =>
            val arrBits = evalVal(op.getOperand(0))
            val idxBits = evalVal(op.getOperand(1))
            val valBits = evalVal(op.getOperand(2))
            val elemW   = valBits.size
            val numEl   = if elemW > 0 then arrBits.size / elemW else 0
            if elemW <= 0 || numEl <= 0 then arrBits
            else
              val out = mutable.ArrayBuffer.empty[Int]
              for e <- 0 until numEl do
                val eq  = dag.bvEq(idxBits, dag.bvConst(BigInt(e), idxBits.size))
                val cur = arrBits.slice(e * elemW, (e + 1) * elemW)
                out ++= dag.bvMux(eq, valBits, cur)
              out.toVector

          case "hw.array_concat" =>
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "hw.array_slice" =>
            val arrBits = evalVal(op.getOperand(0))
            val outT    = resVal.getType
            val outW    = hwBitWidth(outT)
            val elemW   = arrayElemBitWidth(outT)
            val inEl    = if elemW > 0 then arrBits.size / elemW else 0
            val outEl   = if elemW > 0 then outW / elemW else 0
            if elemW <= 0 || inEl <= 0 || outEl <= 0 then Vector.fill(outW)(dag.False)
            else if op.getNumOperands.toInt < 2 then
              if arrBits.size >= outW then arrBits.take(outW)
              else arrBits ++ Vector.fill(outW - arrBits.size)(dag.False)
            else
              val idxBits = evalVal(op.getOperand(1))
              val maxLow  = math.max(0, inEl - outEl)
              def sliceAt(lowEl: Int): Vector[Int] =
                val start = lowEl * elemW
                Vector.tabulate(outW)(i => if start + i < arrBits.size then arrBits(start + i) else dag.False)
              var res = sliceAt(0)
              for low <- 1 to maxLow do
                val eq = dag.bvEq(idxBits, dag.bvConst(BigInt(low), idxBits.size))
                res = dag.bvMux(eq, sliceAt(low), res)
              res

          case "hw.struct_create" =>
            // CIRCT packs field 0 into MSBs and last field into LSBs (same as comb.concat)
            (0 until op.getNumOperands.toInt).map(i => evalVal(op.getOperand(i.toLong))).reverse.flatten.toVector

          case "hw.struct_extract" =>
            val stBits   = evalVal(op.getOperand(0))
            val stType   = op.getOperand(0).getType
            val fIdxAttr = op.getInherentAttributeByName("fieldIndex")
            val fIdx     =
              if !fIdxAttr.isNull then readIntAttr(fIdxAttr)._1.toInt
              else structFieldIndexByName(stType, extractStringAttr(op, "field").getOrElse(""))
            val (lo, w)  = structFieldSlice(stType, fIdx)
            val outW     = hwBitWidth(resVal.getType)
            val effW     = if w > 0 then w else outW
            Vector.tabulate(effW)(i => if lo + i < stBits.size then stBits(lo + i) else dag.False)

          case "hw.struct_inject" =>
            val stBits   = evalVal(op.getOperand(0))
            val newBits  = evalVal(op.getOperand(1))
            val stType   = op.getOperand(0).getType
            val fIdxAttr = op.getInherentAttributeByName("fieldIndex")
            val fIdx     =
              if !fIdxAttr.isNull then readIntAttr(fIdxAttr)._1.toInt
              else structFieldIndexByName(stType, extractStringAttr(op, "field").getOrElse(""))
            val (lo, w)  = structFieldSlice(stType, fIdx)
            val arr      = stBits.toArray
            for i <- 0 until math.min(w, newBits.size) if lo + i < arr.length do arr(lo + i) = newBits(i)
            arr.toVector

          case "hw.struct_explode" =>
            val stBits  = evalVal(op.getOperand(0))
            val stType  = op.getOperand(0).getType
            var rIdx    = 0
            while rIdx < op.getNumResults.toInt && valueKey(op.getResult(rIdx.toLong)) != resKey do rIdx += 1
            val (lo, w) = structFieldSlice(stType, rIdx)
            Vector.tabulate(w)(i => if lo + i < stBits.size then stBits(lo + i) else dag.False)

          case "hw.instance" =>
            val opKey      = op.segment.get(ValueLayout.ADDRESS, 0).address()
            val calleeName = extractModSymbolRef(op, "moduleName")
            if calleeName == "AbstractClockGate" || calleeName == "BUFGCE" then
              val argNames = extractStringArray(op, "argNames")
              val iIdx     = argNames.indexOf("I")
              val ceIdx    = argNames.indexOf("CE")
              val iCe      =
                if iIdx >= 0 && iIdx < op.getNumOperands.toInt then
                  evalVal(op.getOperand(iIdx.toLong)).headOption.getOrElse(dag.True)
                else dag.True
              val ceBit    =
                if ceIdx >= 0 && ceIdx < op.getNumOperands.toInt then
                  evalVal(op.getOperand(ceIdx.toLong)).headOption.getOrElse(dag.True)
                else dag.True
              Vector(dag.and(iCe, ceBit))
            else if calleeName == "BUFGCTRL" || calleeName == "FameXilinxBufgctrlGate" then
              val argNames = extractStringArray(op, "argNames")
              def portBit(nm: String, default: Int): Int =
                val idx = argNames.indexOf(nm)
                if idx >= 0 && idx < op.getNumOperands.toInt then
                  evalVal(op.getOperand(idx.toLong)).headOption.getOrElse(default)
                else default
              if calleeName == "FameXilinxBufgctrlGate" then
                Vector(dag.and(portBit("I", dag.True), portBit("CE", dag.True)))
              else
                val p0 = dag.and(portBit("I0", dag.True), dag.and(portBit("CE0", dag.True), portBit("S0", dag.True)))
                val p1 = dag.and(portBit("I1", dag.False), dag.and(portBit("CE1", dag.False), portBit("S1", dag.False)))
                Vector(dag.or(p0, p1))
            else
              subScopes.get(opKey) match
                case Some(child) =>
                  var rIdx = 0
                  while rIdx < op.getNumResults.toInt && valueKey(op.getResult(rIdx.toLong)) != resKey do rIdx += 1
                  child.evalOutput(rIdx)
                case None        =>
                  valCache.getOrElse(
                    resKey,
                    throw new IllegalStateException(
                      s"CirctHwIrExtractor: missing blackbox result cache for hw.instance '@$calleeName' in '$modName'"
                    )
                  )

          case "sv.constantX" | "sv.constantZ" =>
            Vector.fill(hwBitWidth(resVal.getType))(dag.False)

          case other =>
            throw new IllegalStateException(
              s"CirctHwIrExtractor: unsupported MLIR op '$other' in module '$modName'"
            )
    end Scope

    val allScopes   = mutable.ArrayBuffer.empty[Scope]
    val bbOutFixups = mutable.ArrayBuffer.empty[() => Unit]

    def buildScope(
      modName:      String,
      modOp:        Operation,
      instPrefix:   String,
      argThunks:    Vector[() => Vector[Int]],
      argBitThunks: Vector[Int => Int]
    ): Scope =
      val sc = new Scope(modName, modOp, instPrefix, argThunks, argBitThunks)
      allScopes += sc

      // Allocate State bits for all `seq.firreg` / `seq.compreg` / `seq.compreg.ce` and cutpoints for `seq.firmem*`
      for op <- sc.opsInBody do
        op.getName.str match
          case "seq.firreg" | "seq.compreg" | "seq.compreg.ce" =>
            val res       = op.getResult(0)
            val width     = hwBitWidth(res.getType)
            val rawName   = extractStringAttr(op, "name").filter(_.nonEmpty).getOrElse(s"reg_${statesBuf.size}")
            val isPrimFf  = fpgaCellStyle && isFpgaFfPrim(modName) && width == 1
            val rName     = if isPrimFf then rawName else sc.uniqueRegName(rawName)
            val startIdx  = statesBuf.size
            val regOpsDec = decodeRegOperands(op, modName)
            val presetA   = op.getInherentAttributeByName("preset")
            val initBits  =
              regOpsDec.initialOpt match
                case Some(initV) =>
                  val decoded = decodeSeqInitialValue(initV, sc.defByVal, modName)
                  Vector.tabulate(width)(b => if b < decoded.size then decoded(b) else false)
                case None        =>
                  if !presetA.isNull then
                    val pv = readIntAttr(presetA)._1
                    Vector.tabulate(width)(b => pv.testBit(b))
                  else if isPrimFf then Vector(isFpgaFfInitOne(modName))
                  else Vector.fill(width)(false)

            val qBits = Vector.tabulate(width) { bit =>
              val sIdx = statesBuf.size
              if isPrimFf then
                val parentMod = instPrefix.split('/').dropRight(1).mkString(".")
                statesBuf += TsBitSignal(
                  name = instPrefix,
                  module = parentMod,
                  regBase = instPrefix,
                  bitIndex = 0,
                  initVal = initBits(bit)
                )
              else
                val fullBase = if instPrefix.isEmpty then rName else s"$instPrefix.$rName"
                statesBuf += TsBitSignal(
                  name = s"$fullBase[$bit]",
                  module = instPrefix,
                  regBase = fullBase,
                  bitIndex = bit,
                  initVal = initBits(bit)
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
            val dataW  = hwBitWidth(resV.getType)
            sc.valCache(valueKey(resV)) = allocInputBits(s"$bbPref.R${rIdx}_data", dataW)
            bbOutFixups += (() => {
              // Operands: (0) mem, (1) addr, (2) clock, optional (3) enable
              val addrBits = sc.evalVal(op.getOperand(1))
              if addrBits.nonEmpty then emitOutputs(s"$bbPref.R${rIdx}_addr", addrBits)
              if op.getNumOperands.toInt >= 3 then
                val clkCeBits = sc.evalVal(op.getOperand(2))
                if clkCeBits.nonEmpty then emitOutputs(s"$bbPref.R${rIdx}_clkCe", clkCeBits)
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
              if nOps >= 3 then
                val clkCeBits = sc.evalVal(op.getOperand(2))
                if clkCeBits.nonEmpty then emitOutputs(s"$bbPref.W${wIdx}_clkCe", clkCeBits)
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
            val dataW  = hwBitWidth(resV.getType)
            sc.valCache(valueKey(resV)) = allocInputBits(s"$bbPref.RW${rwIdx}_rdata", dataW)
            bbOutFixups += (() => {
              for oi <- 1 until op.getNumOperands.toInt do
                val opV = op.getOperand(oi.toLong)
                if !isClockType(opV.getType) then
                  val bits = sc.evalVal(opV)
                  if bits.nonEmpty then emitOutputs(s"$bbPref.RW${rwIdx}_op$oi", bits)
            })
          case _                            => ()

      // Recursively instantiate all child `hw.instance`s (with lazy per-bit & vector arg thunks) & blackbox cutpoints
      for op <- sc.opsInBody if op.getName.str == "hw.instance" do
        val opKey      = op.segment.get(ValueLayout.ADDRESS, 0).address()
        val instName   = extractStringAttr(op, "instanceName").getOrElse(s"inst_${allScopes.size}")
        val calleeName = extractModSymbolRef(op, "moduleName")
        val sep        = if fpgaCellStyle then "/" else "."
        val subPrefix  = if instPrefix.isEmpty then instName else s"$instPrefix$sep$instName"

        val isClkGate = isClockGateCallee(calleeName)
        val isBb      = !hwMods.contains(calleeName) || (fpgaCellStyle && isBlackboxPrim(calleeName))
        if isClkGate then
          val argNames = extractStringArray(op, "argNames")
          val bbPref   = s"bb:${subPrefix.replace('/', '.')}"
          bbOutFixups += (() => {
            for i <- 0 until op.getNumOperands.toInt do
              val pName = if i < argNames.size then argNames(i) else s"in$i"
              val bits  = sc.evalVal(op.getOperand(i.toLong))
              if bits.nonEmpty then emitOutputs(s"$bbPref.$pName", bits)
          })
        else if !isBb then
          val calleeOp  = hwMods(calleeName)
          val thunks    = Vector.tabulate(op.getNumOperands.toInt)(i => () => sc.evalVal(op.getOperand(i.toLong)))
          val bitThunks =
            Vector.tabulate(op.getNumOperands.toInt)(i => (b: Int) => sc.evalBit(op.getOperand(i.toLong), b))
          val child     = buildScope(calleeName, calleeOp, subPrefix, thunks, bitThunks)
          sc.subScopes(opKey) = child
        else
          val argNames = extractStringArray(op, "argNames")
          val resNames = extractStringArray(op, "resultNames")
          val bbPref   = s"bb:${subPrefix.replace('/', '.')}"
          for r <- 0 until op.getNumResults.toInt do
            val pName   = if r < resNames.size then resNames(r) else s"out$r"
            val resV    = op.getResult(r.toLong)
            val w       = hwBitWidth(resV.getType)
            val keepOut =
              !fpgaCellStyle || !isBlackboxPrim(calleeName) ||
                pName == "DOUTADOUT" || pName == "DOUTBDOUT" || pName == "DOUTPADOUTP" || pName == "DOUTPBDOUTP"
            val bits    = if keepOut then allocInputBits(s"$bbPref.$pName", w) else Vector.fill(w)(dag.False)
            sc.valCache(valueKey(resV)) = bits
          bbOutFixups += (() => {
            for i <- 0 until op.getNumOperands.toInt do
              val pName = if i < argNames.size then argNames(i) else s"in$i"
              val keep  =
                if fpgaCellStyle && isBlackboxPrim(calleeName) then
                  pName == "ADDRARDADDR" || pName == "ADDRBWRADDR" ||
                  pName == "DINADIN" || pName == "DINBDIN" ||
                  pName == "DINPADINP" || pName == "DINPBDINP" ||
                  pName == "WEA" || pName == "WEBWE"
                else true
              if keep then
                val bits = sc.evalVal(op.getOperand(i.toLong))
                if bits.nonEmpty then emitOutputs(s"$bbPref.$pName", bits)
          })
      sc

    // Phase 1: Instantiate top-level module & entire hierarchy (clock classification by type or proven clock-only uses)
    val (topInPorts, topOutPorts) = readModulePorts(topMod)

    val topArgBits = topInPorts.zipWithIndex.map { case (p, idx) =>
      val isClk = p.isClock || (fpgaCellStyle && p.width == 1 && isProvenClockOnlyInput(topMod, idx, hwMods))
      if isClk then Vector(dag.True)
      else if p.width == 0 then Vector.empty
      else allocInputBits(p.name, p.width)
    }

    val topScope = buildScope(
      targetModuleName,
      topMod,
      "",
      topArgBits.map(v => () => v),
      topArgBits.map(v => (b: Int) => if b >= 0 && b < v.size then v(b) else dag.False)
    )

    // Phase 2: Bind every register's next-state DAG across all scopes
    for sc <- allScopes; (op, startIdx, width) <- sc.regOps do
      val name      = op.getName.str
      val dec       = decodeRegOperands(op, sc.modName)
      val nextIn    = sc.evalVal(dec.inputVal)
      val clkCe     = sc.evalVal(dec.clkVal).headOption.getOrElse(dag.True)
      val qBits     = sc.valCache(valueKey(op.getResult(0)))
      val resetTypA = op.getInherentAttributeByName("resetType")
      val isAsync   =
        if !resetTypA.isNull then readIntAttr(resetTypA)._1 == BigInt(1)
        else !op.getInherentAttributeByName("isAsync").isNull
      val dBits     = name match
        case "seq.firreg" | "seq.compreg" =>
          dec.resetOpt match
            case Some((rstV, rstValV)) =>
              val rst    = sc.evalVal(rstV).headOption.getOrElse(dag.False)
              val rstVal = sc.evalVal(rstValV)
              if isAsync then dag.bvMux(rst, rstVal, dag.bvMux(clkCe, nextIn, qBits))
              else dag.bvMux(clkCe, dag.bvMux(rst, rstVal, nextIn), qBits)
            case None                  =>
              dag.bvMux(clkCe, nextIn, qBits)
        case "seq.compreg.ce"             =>
          val ce    = dec.ceValOpt.flatMap(v => sc.evalVal(v).headOption).getOrElse(dag.True)
          val effCe = dag.and(clkCe, ce)
          val ceMux = dag.bvMux(effCe, nextIn, qBits)
          dec.resetOpt match
            case Some((rstV, rstValV)) =>
              val rst    = sc.evalVal(rstV).headOption.getOrElse(dag.False)
              val rstVal = sc.evalVal(rstValV)
              if isAsync then dag.bvMux(rst, rstVal, ceMux)
              else dag.bvMux(clkCe, dag.bvMux(rst, rstVal, dag.bvMux(ce, nextIn, qBits)), qBits)
            case None                  =>
              ceMux
        case _                            => dag.bvMux(clkCe, nextIn, qBits)
      for b <- 0 until width do nextBuf(startIdx + b) = if b < dBits.size then dBits(b) else dag.False

    bbOutFixups.foreach(_.apply())

    for (p, idx) <- topOutPorts.zipWithIndex do
      if !p.isClock && p.width > 0 then emitOutputs(p.name, topScope.evalOutput(idx))

    BooleanTransitionSystem(
      name = targetModuleName,
      inputs = inputsBuf.toVector,
      outputs = outputsBuf.toVector,
      states = statesBuf.toVector,
      nextStates = nextBuf.toVector,
      nodes = dag.result
    )
end CirctHwIrExtractor
