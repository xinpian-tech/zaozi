// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.ir

import scala.collection.mutable

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleField,
  FirrtlBundleFieldApi,
  FirrtlConvention,
  FirrtlDirection,
  FirrtlEventControl,
  FirrtlNameKind,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{
  AddPrimApi,
  AndPrimApi,
  AsUIntPrimApi,
  BitCastApi,
  BitsPrimApi,
  CatPrimApi,
  ConnectApi,
  ConstantApi,
  EQPrimApi,
  ExtModuleApi,
  GEQPrimApi,
  InstanceApi,
  InstanceChoiceApi,
  LTPrimApi,
  ModuleApi,
  MuxPrimApi,
  NotPrimApi,
  OptionApi,
  OptionCaseApi,
  OrPrimApi,
  RefCastApi,
  RefDefineApi,
  RefResolveApi,
  RefSendApi,
  RegApi,
  RegResetApi,
  RegResetPolarity,
  RegResetType,
  SubPrimApi,
  SubfieldApi,
  TailPrimApi,
  WireApi,
  given
}
import org.llvm.mlir.CAPI.{mlirIntegerTypeIsSigned, mlirIntegerTypeIsUnsigned}
import org.llvm.mlir.scalalib.capi.ir.{
  Attribute,
  Block,
  Context,
  Location,
  LocationApi,
  NamedAttributeApi,
  Operation,
  OperationApi,
  Type,
  Value,
  WalkEnum,
  WalkResultEnum,
  given
}

import java.lang.foreign.Arena

/** Metadata describing one port on a `firrtl.module`, `firrtl.extmodule`, or `firrtl.instance`. */
final case class PortInfo(
  index:     Int,
  name:      String,
  tpe:       Type,
  direction: FirrtlDirection,
  location:  Location)

/** Per-module collision-free identifier generator seeded with all existing port and operation names. */
final class ModuleNamespace private (used: mutable.HashSet[String]):
  def newName(suggested: String): String =
    val base = if suggested.isEmpty then "_fame_tmp" else suggested.replaceAll("[^A-Za-z0-9_]", "_")
    if used.add(base) then base
    else
      var idx = 0
      var c   = s"${base}_$idx"
      while !used.add(c) do
        idx += 1
        c = s"${base}_$idx"
      c

object ModuleNamespace:
  def fromModule(
    modOp: Operation
  )(
    using Arena,
    Context
  ): ModuleNamespace =
    val used = mutable.HashSet.empty[String]
    FirrtlIrUtils.readPorts(modOp).foreach(p => used += p.name)
    FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
      val nameAttr = op.getInherentAttributeByName("name")
      if !nameAttr.isNull && nameAttr.isString then used += nameAttr.stringAttrGetValue
      val symAttr  = op.getInherentAttributeByName("sym_name")
      if !symAttr.isNull && symAttr.isString then used += symAttr.stringAttrGetValue
    }
    new ModuleNamespace(used)

/** Shared MLIR FIRRTL IR inspection, port/instance rewriting, instance-graph, and op-builder utilities. */
object FirrtlIrUtils:

  val moduleOpNames: Set[String] = Set("firrtl.module", "firrtl.extmodule", "firrtl.intmodule", "firrtl.memmodule")

  def opsIn(
    block: Block
  )(
    using Arena
  ): Vector[Operation] =
    val first = block.getFirstOperation
    if first.isNull then Vector.empty
    else Iterator.iterate(first)(_.getNextInBlock).takeWhile(op => !op.isNull).toVector

  /** Pure-Scala pre-order walk returning `Operation` handles allocated in the caller's `Arena` (safe to retain across
    * traversal without Panama upcall temporary-arena expiration).
    */
  def walkPreOrder(
    root: Operation
  )(
    using Arena
  ): Vector[Operation] =
    val out = mutable.ArrayBuffer.empty[Operation]
    def visit(op: Operation): Unit =
      out += op
      val nReg = op.getNumRegions.toInt
      var r    = 0
      while r < nReg do
        val reg = op.getRegion(r.toLong)
        var blk = reg.getFirstBlock
        while org.llvm.mlir.MlirBlock.ptr(blk.segment).address != 0L do
          var cur = blk.getFirstOperation
          while !cur.isNull do
            visit(cur)
            cur = cur.getNextInBlock
          blk = blk.getNextInRegion
        r += 1
    visit(root)
    out.toVector

  /** Pure-Scala post-order walk returning `Operation` handles allocated in the caller's `Arena`. */
  def walkPostOrder(
    root: Operation
  )(
    using Arena
  ): Vector[Operation] =
    val out = mutable.ArrayBuffer.empty[Operation]
    def visit(op: Operation): Unit =
      val nReg = op.getNumRegions.toInt
      var r    = 0
      while r < nReg do
        val reg = op.getRegion(r.toLong)
        var blk = reg.getFirstBlock
        while org.llvm.mlir.MlirBlock.ptr(blk.segment).address != 0L do
          var cur = blk.getFirstOperation
          while !cur.isNull do
            visit(cur)
            cur = cur.getNextInBlock
          blk = blk.getNextInRegion
        r += 1
      out += op
    visit(root)
    out.toVector

  def findCircuit(
    root: Operation
  )(
    using Arena
  ): Operation =
    if root.getName.str == "firrtl.circuit" then root
    else
      opsIn(root.getFirstRegion.getFirstBlock)
        .find(_.getName.str == "firrtl.circuit")
        .getOrElse(throw new IllegalArgumentException(s"No firrtl.circuit found under ${root.getName.str}"))

  def circuitName(
    circuit: Operation
  )(
    using Arena
  ): String =
    circuit.getInherentAttributeByName("name").stringAttrGetValue

  def moduleName(
    modOp: Operation
  )(
    using Arena
  ): String =
    modOp.getInherentAttributeByName("sym_name").stringAttrGetValue

  def allModules(
    circuit: Operation
  )(
    using Arena
  ): Vector[Operation] =
    opsIn(circuit.getFirstRegion.getFirstBlock).filter(op => moduleOpNames.contains(op.getName.str))

  def firrtlModules(
    circuit: Operation
  )(
    using Arena
  ): Vector[Operation] =
    opsIn(circuit.getFirstRegion.getFirstBlock).filter(_.getName.str == "firrtl.module")

  def moduleBody(
    modOp: Operation
  )(
    using Arena
  ): Block =
    modOp.getFirstRegion.getFirstBlock

  def unknownLoc(
    using Arena,
    Context
  ): Location = summon[LocationApi].locationUnknownGet

  def readPortDirections(
    op: Operation
  )(
    using Arena
  ): Vector[FirrtlDirection] =
    val attr = op.getInherentAttributeByName("portDirections")
    if attr.isNull then Vector.empty
    else
      val n = attr.denseArrayGetNumElements.toInt
      Vector.tabulate(n)(i =>
        if attr.denseBoolArrayGetElement(i.toLong) then FirrtlDirection.Out else FirrtlDirection.In
      )

  def readPorts(
    modOp: Operation
  )(
    using Arena,
    Context
  ): Vector[PortInfo] =
    val namesAttr = modOp.getInherentAttributeByName("portNames")
    val typesAttr = modOp.getInherentAttributeByName("portTypes")
    val locsAttr  = modOp.getInherentAttributeByName("portLocations")
    val dirs      = readPortDirections(modOp)
    val n         = if namesAttr.isNull then 0 else namesAttr.arrayAttrGetNumElements
    val uLoc      = unknownLoc
    Vector.tabulate(n) { i =>
      val name = namesAttr.arrayAttrGetElement(i).stringAttrGetValue
      val tpe  = typesAttr.arrayAttrGetElement(i).typeAttrGetValue
      val dir  = if i < dirs.size then dirs(i) else FirrtlDirection.In
      val loc: Location =
        if !locsAttr.isNull && i < locsAttr.arrayAttrGetNumElements then
          summon[LocationApi].locationFromAttribute(locsAttr.arrayAttrGetElement(i))(summon[Arena])
        else uLoc
      PortInfo(i, name, tpe, dir, loc)
    }

  /** Safely reads any MLIR `IntegerAttr` (signless, signed, or unsigned) without hitting `getInt()` signless asserts.
    */
  def readIntegerAttr(
    attr: Attribute
  )(
    using Arena
  ): Option[Long] =
    if attr.isNull || !attr.isInteger then None
    else
      val tpe = attr.getType
      if mlirIntegerTypeIsUnsigned(tpe.segment) then Some(attr.integerAttrGetValueUInt)
      else if mlirIntegerTypeIsSigned(tpe.segment) then Some(attr.integerAttrGetValueSInt)
      else Some(attr.integerAttrGetValueInt)

  def readInstancePorts(
    instOp: Operation
  )(
    using Arena,
    Context
  ): Vector[PortInfo] =
    val namesAttr = instOp.getInherentAttributeByName("portNames")
    val dirs      = readPortDirections(instOp)
    val n         = instOp.getNumResults.toInt
    val loc       = instOp.getLocation
    Vector.tabulate(n) { i =>
      val name = namesAttr.arrayAttrGetElement(i).stringAttrGetValue
      val tpe  = instOp.getResult(i.toLong).getType
      val dir  = if i < dirs.size then dirs(i) else FirrtlDirection.In
      PortInfo(i, name, tpe, dir, loc)
    }

  def readArrayElements(
    attr: Attribute
  )(
    using Arena
  ): Vector[Attribute] =
    if attr.isNull || !attr.isArray then Vector.empty
    else Vector.tabulate(attr.arrayAttrGetNumElements)(i => attr.arrayAttrGetElement(i))

  /** Appends a new port to a `firrtl.module`, updating all inherent port attributes and adding the matching block
    * argument. Returns the newly added block-argument `Value`.
    */
  def appendPortToModule(
    modOp: Operation,
    name:  String,
    tpe:   Type,
    dir:   FirrtlDirection,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val oldN     = readArrayElements(modOp.getInherentAttributeByName("portNames")).size
    val names    = readArrayElements(modOp.getInherentAttributeByName("portNames")) :+ name.stringAttrGet
    val types    = readArrayElements(modOp.getInherentAttributeByName("portTypes")) :+ tpe.typeAttrGet
    val dirs     = readPortDirections(modOp) :+ dir
    val locs     = readArrayElements(modOp.getInherentAttributeByName("portLocations")) :+ loc.getAttribute
    val oldAnn   = readArrayElements(modOp.getInherentAttributeByName("portAnnotations"))
    val domInfo  = readArrayElements(modOp.getInherentAttributeByName("domainInfo"))
    val portSyms = readArrayElements(modOp.getInherentAttributeByName("portSymbols"))

    modOp.setInherentAttributeByName("portNames", names.arrayAttrGet)
    modOp.setInherentAttributeByName("portTypes", types.arrayAttrGet)
    modOp.setInherentAttributeByName("portDirections", dirs.attrGetPortDirs)
    modOp.setInherentAttributeByName("portLocations", locs.arrayAttrGet)
    if oldAnn.nonEmpty then
      val pad = Vector.fill(math.max(0, oldN - oldAnn.size))(Seq.empty.arrayAttrGet)
      modOp.setInherentAttributeByName("portAnnotations", (oldAnn ++ pad :+ Seq.empty.arrayAttrGet).arrayAttrGet)
    if domInfo.nonEmpty then
      val pad = Vector.fill(math.max(0, oldN - domInfo.size))(Seq.empty.arrayAttrGet)
      modOp.setInherentAttributeByName("domainInfo", (domInfo ++ pad :+ Seq.empty.arrayAttrGet).arrayAttrGet)
    if portSyms.nonEmpty then
      val emptySym = "".stringAttrGet
      val pad      = Vector.fill(math.max(0, oldN - portSyms.size))(emptySym)
      modOp.setInherentAttributeByName("portSymbols", (portSyms ++ pad :+ emptySym).arrayAttrGet)

    moduleBody(modOp).addArgumentValue(tpe, loc)

  /** Updates the type of port `idx` on a `firrtl.module` or `firrtl.extmodule` (and block arg if `firrtl.module`). */
  def setModulePortType(
    modOp:   Operation,
    idx:     Int,
    newType: Type
  )(
    using Arena,
    Context
  ): Unit =
    val types = readArrayElements(modOp.getInherentAttributeByName("portTypes")).updated(idx, newType.typeAttrGet)
    modOp.setInherentAttributeByName("portTypes", types.arrayAttrGet)
    if modOp.getName.str == "firrtl.module" then moduleBody(modOp).getArgument(idx.toLong).setType(newType)

  /** Replaces a `firrtl.instance` in place with a rebuilt `firrtl.instance` that appends `extraPorts` to its port list
    * and result values. All uses of existing result values `0 .. oldN-1` are redirected to the new instance.
    */
  def rebuildInstanceWithAppendedPorts(
    instOp:     Operation,
    extraPorts: Seq[(String, Type, FirrtlDirection)]
  )(
    using Arena,
    Context
  ): Operation =
    val block        = instOp.getBlock
    val loc          = instOp.getLocation
    val modNameAttr  = instOp.getInherentAttributeByName("moduleName")
    val instNameAttr = instOp.getInherentAttributeByName("name")
    val nameKindAttr = instOp.getInherentAttributeByName("nameKind")
    val annosAttr    = instOp.getInherentAttributeByName("annotations")
    val layersAttr   = instOp.getInherentAttributeByName("layers")

    val oldN         = instOp.getNumResults.toInt
    val oldResTypes  = Vector.tabulate(oldN)(i => instOp.getResult(i.toLong).getType)
    val oldNames     = readArrayElements(instOp.getInherentAttributeByName("portNames"))
    val oldDirs      = readPortDirections(instOp)
    val oldPortAnnos = readArrayElements(instOp.getInherentAttributeByName("portAnnotations"))
    val oldDomInfo   = readArrayElements(instOp.getInherentAttributeByName("domainInfo"))

    val newResTypes  = oldResTypes ++ extraPorts.map(_._2)
    val newNames     = oldNames ++ extraPorts.map(_._1.stringAttrGet)
    val newDirs      = oldDirs ++ extraPorts.map(_._3)
    val newPortAnnos =
      if oldPortAnnos.nonEmpty then
        val pad = Vector.fill(math.max(0, oldN - oldPortAnnos.size))(Seq.empty.arrayAttrGet)
        oldPortAnnos ++ pad ++ extraPorts.map(_ => Seq.empty.arrayAttrGet)
      else Vector.empty
    val newDomInfo   =
      if oldDomInfo.nonEmpty then
        val pad = Vector.fill(math.max(0, oldN - oldDomInfo.size))(Seq.empty.arrayAttrGet)
        oldDomInfo ++ pad ++ extraPorts.map(_ => Seq.empty.arrayAttrGet)
      else Vector.empty

    val namedAttrApi = summon[NamedAttributeApi]
    val attrs        = mutable.ArrayBuffer(
      namedAttrApi.namedAttributeGet("moduleName".identifierGet, modNameAttr),
      namedAttrApi.namedAttributeGet("name".identifierGet, instNameAttr),
      namedAttrApi.namedAttributeGet("nameKind".identifierGet, nameKindAttr),
      namedAttrApi.namedAttributeGet("portDirections".identifierGet, newDirs.attrGetPortDirs),
      namedAttrApi.namedAttributeGet("portNames".identifierGet, newNames.arrayAttrGet),
      namedAttrApi.namedAttributeGet("annotations".identifierGet, annosAttr),
      namedAttrApi.namedAttributeGet("portAnnotations".identifierGet, newPortAnnos.arrayAttrGet),
      namedAttrApi.namedAttributeGet("layers".identifierGet, layersAttr)
    )
    if newDomInfo.nonEmpty then
      attrs += namedAttrApi.namedAttributeGet("domainInfo".identifierGet, newDomInfo.arrayAttrGet)
    val innerSymAttr = instOp.getInherentAttributeByName("inner_sym")
    if !innerSymAttr.isNull then attrs += namedAttrApi.namedAttributeGet("inner_sym".identifierGet, innerSymAttr)
    val lowerToBind  = instOp.getInherentAttributeByName("lowerToBind")
    if !lowerToBind.isNull then attrs += namedAttrApi.namedAttributeGet("lowerToBind".identifierGet, lowerToBind)

    val newInst = summon[OperationApi].operationCreate(
      name = "firrtl.instance",
      location = loc,
      namedAttributes = attrs.toSeq,
      resultsTypes = Some(newResTypes)
    )
    block.insertOwnedOperationBefore(instOp, newInst)
    for i <- 0 until oldN do instOp.getResult(i.toLong).replaceAllUsesOfWith(newInst.getResult(i.toLong))
    instOp.removeFromParent()
    instOp.destroy()
    newInst

  /** Rebuilds a `firrtl.instance` preserving its port list while replacing result types (e.g. AsyncReset -> UInt<1>).
    */
  def rebuildInstanceWithPortTypes(
    instOp:   Operation,
    newTypes: Seq[Type]
  )(
    using Arena,
    Context
  ): Operation =
    val block = instOp.getBlock
    val loc   = instOp.getLocation
    val oldN  = instOp.getNumResults.toInt
    require(newTypes.size == oldN)

    val namedAttrApi = summon[NamedAttributeApi]
    val attrs        = mutable.ArrayBuffer.empty[org.llvm.mlir.scalalib.capi.ir.NamedAttribute]
    for k <- Seq(
               "moduleName",
               "name",
               "nameKind",
               "portDirections",
               "portNames",
               "annotations",
               "portAnnotations",
               "domainInfo",
               "layers",
               "inner_sym",
               "lowerToBind"
             )
    do
      val a = instOp.getInherentAttributeByName(k)
      if !a.isNull then attrs += namedAttrApi.namedAttributeGet(k.identifierGet, a)

    val newInst = summon[OperationApi].operationCreate(
      name = "firrtl.instance",
      location = loc,
      namedAttributes = attrs.toSeq,
      resultsTypes = Some(newTypes)
    )
    block.insertOwnedOperationBefore(instOp, newInst)
    for i <- 0 until oldN do instOp.getResult(i.toLong).replaceAllUsesOfWith(newInst.getResult(i.toLong))
    instOp.removeFromParent()
    instOp.destroy()
    newInst

  /** Declares a `firrtl.extmodule` in `circuit` if no module with `symName` already exists. */
  def ensureExtModule(
    circuit:    Operation,
    symName:    String,
    defName:    String,
    ports:      Seq[(String, Type, FirrtlDirection)],
    parameters: Seq[(String, org.llvm.circt.scalalib.dialect.firrtl.operation.VerilogParameterType)] = Seq.empty
  )(
    using Arena,
    Context
  ): Operation =
    allModules(circuit).find(m => moduleName(m) == symName) match
      case Some(existing) => existing
      case None           =>
        val loc    = unknownLoc
        val fields = ports.map { case (n, tpe, dir) =>
          val isFlip = dir == FirrtlDirection.In
          (summon[FirrtlBundleFieldApi].createFirrtlBundleField(n, isFlip, tpe), loc)
        }
        val ext    = summon[ExtModuleApi].op(
          symbolName = symName,
          moduleName = defName,
          location = loc,
          firrtlConvention = FirrtlConvention.Scalarized,
          interface = fields,
          layers = Seq.empty,
          verilogParameter = parameters
        )
        circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(ext.operation)
        ext.operation

  // ==========================================================================
  // Low-level FIRRTL op emitters (insert into block, optionally before `refOp`)
  // ==========================================================================
  private def insertOp(block: Block, op: Operation, before: Option[Operation]): Operation =
    before match
      case Some(ref) => block.insertOwnedOperationBefore(ref, op)
      case None      => block.appendOwnedOperation(op)
    op

  def emitConstUInt(
    block:  Block,
    width:  Int,
    value:  BigInt,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val c = summon[ConstantApi].op(value, width, signed = false, loc)
    insertOp(block, c.operation, before).getResult(0)

  def emitWire(
    block:  Block,
    name:   String,
    tpe:    Type,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val w = summon[WireApi].op(name, loc, FirrtlNameKind.Interesting, tpe)
    insertOp(block, w.operation, before).getResult(0)

  def emitReg(
    block:  Block,
    name:   String,
    tpe:    Type,
    clock:  Value,
    edge:   FirrtlEventControl = FirrtlEventControl.AtPosEdge,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val r = summon[RegApi].op(name, loc, FirrtlNameKind.Interesting, tpe, clock, edge)
    insertOp(block, r.operation, before).getResult(0)

  def emitRegReset(
    block:  Block,
    name:   String,
    tpe:    Type,
    clock:  Value,
    reset:  Value,
    init:   Value,
    edge:   FirrtlEventControl = FirrtlEventControl.AtPosEdge,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val r = summon[RegResetApi].op(
      name = name,
      location = loc,
      nameKind = FirrtlNameKind.Interesting,
      tpe = tpe,
      clock = clock,
      reset = reset,
      resetValue = init,
      clockEdge = edge,
      resetType = RegResetType.SyncReset,
      resetPolarity = RegResetPolarity.PosReset
    )
    insertOp(block, r.operation, before).getResult(0)

  def emitConnect(
    block:  Block,
    dst:    Value,
    src:    Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Operation =
    val c = summon[ConnectApi].op(src, dst, loc)
    insertOp(block, c.operation, before)

  def emitNot(
    block:  Block,
    x:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[NotPrimApi].op(x, loc).operation, before).getResult(0)

  def emitAnd(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[AndPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitOr(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[OrPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitMux(
    block:  Block,
    sel:    Value,
    tVal:   Value,
    fVal:   Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[MuxPrimApi].op(sel, tVal, fVal, loc).operation, before).getResult(0)

  def emitAdd(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[AddPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitEq(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[EQPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitGeq(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[GEQPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitLt(
    block:  Block,
    a:      Value,
    b:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[LTPrimApi].op(a, b, loc).operation, before).getResult(0)

  def emitBits(
    block:  Block,
    x:      Value,
    hi:     Int,
    lo:     Int,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[BitsPrimApi].op(x, BigInt(hi), BigInt(lo), loc).operation, before).getResult(0)

  def emitCat(
    block:  Block,
    hi:     Value,
    lo:     Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[CatPrimApi].op(hi, lo, loc).operation, before).getResult(0)

  def emitAsUInt(
    block:  Block,
    x:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[AsUIntPrimApi].op(x, loc).operation, before).getResult(0)

  def emitSub(
    block:  Block,
    lhs:    Value,
    rhs:    Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[SubPrimApi].op(lhs, rhs, loc).operation, before).getResult(0)

  def emitTail(
    block:  Block,
    x:      Value,
    amount: Int,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[TailPrimApi].op(x, BigInt(amount), loc).operation, before).getResult(0)

  def emitBitCast(
    block:      Block,
    x:          Value,
    targetType: Type,
    loc:        Location,
    before:     Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    insertOp(block, summon[BitCastApi].op(x, targetType, loc).operation, before).getResult(0)

  /** Safe bundle field lookup returning `None` instead of triggering CIRCT's C++ `assert(fieldIndex.has_value())`. */
  def bundleFieldIndexOpt(
    tpe:       Type,
    fieldName: String
  )(
    using Arena
  ): Option[Int] =
    if !tpe.isBundle then None
    else
      val n = tpe.getBundleNumFields.toInt
      var i = 0
      while i < n do
        if tpe.getBundleFieldByIndex(i).getName == fieldName then return Some(i)
        i += 1
      None

  def emitSubfield(
    block:     Block,
    bundleVal: Value,
    fieldName: String,
    loc:       Location,
    before:    Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val idx = bundleFieldIndexOpt(bundleVal.getType, fieldName).getOrElse(
      throw new IllegalArgumentException(s"Bundle field '$fieldName' not found")
    )
    insertOp(block, summon[SubfieldApi].op(bundleVal, BigInt(idx), loc).operation, before).getResult(0)

  /** Stable native `mlir::Value` pointer identity (safe across Panama FFM struct copies). */
  def valueKey(v: Value): Long =
    v.segment.get(java.lang.foreign.ValueLayout.ADDRESS, 0).address()

  /** Appends `{class = "firrtl.transforms.DontTouchAnnotation"}` onto `op`'s `annotations` inherent attribute. */
  def addDontTouchAnnotation(
    op: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val existing = readArrayElements(op.getInherentAttributeByName("annotations"))
    val dtDict   = Map("class" -> "firrtl.transforms.DontTouchAnnotation".stringAttrGet).directoryAttrGet
    val already  = existing.exists(e => org.llvm.mlir.CAPI.mlirAttributeEqual(e.segment, dtDict.segment))
    if !already then op.setInherentAttributeByName("annotations", (existing :+ dtDict).arrayAttrGet)

  /** Concatenates `vals` in MSB-first order (vals.head is MSB, vals.last is LSB). */
  def emitCatAll(
    block:  Block,
    vals:   Seq[Value],
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    require(vals.nonEmpty, "emitCatAll requires at least one Value")
    vals.reduceLeft((acc, next) => emitCat(block, acc, next, loc, before))

  /** Reduces `vals` with logical AND. */
  def emitAndAll(
    block:  Block,
    vals:   Seq[Value],
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    if vals.isEmpty then emitConstUInt(block, 1, 1, loc, before)
    else vals.reduceLeft((acc, next) => emitAnd(block, acc, next, loc, before))

  /** Reduces `vals` with logical OR. */
  def emitOrAll(
    block:  Block,
    vals:   Seq[Value],
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    if vals.isEmpty then emitConstUInt(block, 1, 0, loc, before)
    else vals.reduceLeft((acc, next) => emitOr(block, acc, next, loc, before))

  /** Resolves a local `clockVal` inside `modOp` back to the name of an input clock port of `modOp`, if traceable. */
  def traceLocalClockPortName(
    modOp:    Operation,
    clockVal: Value
  )(
    using Arena,
    Context
  ): Option[String] =
    val ports      = readPorts(modOp)
    val body       = moduleBody(modOp)
    val ops        = opsIn(body)
    // Build reverse map for simple wire/connect chains: dstPtr -> srcVal
    val wireDriver = mutable.HashMap.empty[Long, Value]
    ops.foreach { op =>
      val n = op.getName.str
      if (n == "firrtl.connect" || n == "firrtl.matchingconnect") && op.getNumOperands >= 2 then
        val dst = op.getOperand(0)
        val src = op.getOperand(1)
        wireDriver(org.llvm.mlir.MlirValue.ptr(dst.segment).address) = src
    }

    val visited = mutable.HashSet.empty[Long]
    def loop(v: Value): Option[String] =
      if v.isNull then None
      else
        val ptr = org.llvm.mlir.MlirValue.ptr(v.segment).address
        if !visited.add(ptr) then None
        else if v.isBlockArgument then
          val idx = v.blockArgumentGetArgNumber.toInt
          ports.lift(idx).map(_.name)
        else if v.isOpResult then
          val owner = v.opResultGetOwner
          owner.getName.str match
            case "firrtl.node" | "firrtl.asClock" | "firrtl.int.clock_gate" =>
              if owner.getNumOperands >= 1 then loop(owner.getOperand(0)) else None
            case "firrtl.wire"                                              =>
              wireDriver.get(ptr).flatMap(loop)
            case _                                                          =>
              None
        else None

    loop(clockVal).orElse(ports.find(_.tpe.isClock).map(_.name))

  /** Emits `firrtl.ref.send` turning a hardware value into an unlayered read-only `!firrtl.probe<T>`. */
  def emitRefSend(
    block:  Block,
    value:  Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val op = summon[RefSendApi].op(value, loc)
    insertOp(block, op.operation, before)
    op.result

  /** Emits `firrtl.ref.cast` coloring an unlayered probe with `targetTpe`. */
  def emitRefCast(
    block:     Block,
    probeVal:  Value,
    targetTpe: Type,
    loc:       Location,
    before:    Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val op = summon[RefCastApi].op(probeVal, targetTpe, loc)
    insertOp(block, op.operation, before)
    op.result

  /** Emits `firrtl.ref.define` connecting a probe source to a probe output port. */
  def emitRefDefine(
    block:  Block,
    dst:    Value,
    src:    Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Unit =
    val op = summon[RefDefineApi].op(dst, src, loc)
    insertOp(block, op.operation, before)

  /** Emits `firrtl.ref.resolve` reading the underlying hardware value from a probe port result. */
  def emitRefResolve(
    block:  Block,
    probe:  Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val op = summon[RefResolveApi].op(probe, loc)
    insertOp(block, op.operation, before)
    op.result

  /** Extracts the root + nested symbol path segments from a `SymbolRefAttr` or `FlatSymbolRefAttr`. */
  def symbolRefPath(
    attr: Attribute
  )(
    using Arena
  ): Vector[String] =
    if attr.isNull || !attr.isSymbolRef then Vector.empty
    else
      val root   = attr.symbolRefAttrGetRootReference
      val nNest  = attr.symbolRefAttrGetNumNestedReferences
      val nested = (0L until nNest).map(i => attr.symbolRefAttrGetNestedReference(i).flatSymbolRefAttrGetValue)
      (root +: nested).toVector

  /** Returns the enclosing `firrtl.layerblock` layer path (outer-to-inner) for `op`, or empty if not in a layerblock.
    */
  def enclosingLayerPath(
    op: Operation
  )(
    using Arena
  ): Vector[String] =
    val parts = mutable.ArrayBuffer.empty[String]
    var cur   = op.getParentOperation
    while !cur.isNull && cur.getName.str != "firrtl.module" do
      if cur.getName.str == "firrtl.layerblock" then
        val ln = cur.getInherentAttributeByName("layerName")
        if !ln.isNull then
          val segs = symbolRefPath(ln)
          if segs.nonEmpty then parts.prependAll(segs)
      cur = cur.getParentOperation
    parts.toVector

  /** Adds `layerPath` (e.g. `Seq("Verification")`) to a `firrtl.module`'s `layers` attribute if not already present. */
  def addLayerToModule(
    modOp:     Operation,
    layerPath: Seq[String]
  )(
    using Arena,
    Context
  ): Unit =
    if layerPath.isEmpty then return
    val symAttr  = layerPath.head.symbolRefAttrGet(layerPath.tail.map(_.flatSymbolRefAttrGet))
    val existing = readArrayElements(modOp.getInherentAttributeByName("layers"))
    val wantPath = layerPath.toVector
    if !existing.exists(e => symbolRefPath(e) == wantPath) then
      modOp.setInherentAttributeByName("layers", (existing :+ symAttr).arrayAttrGet)

  /** Declares a `firrtl.option @<optionName> { firrtl.option_case @<c> ... }` in `circuit` if not already present. */
  def ensureOption(
    circuit:    Operation,
    optionName: String,
    cases:      Seq[String]
  )(
    using Arena,
    Context
  ): Unit =
    val cBody  = circuit.getFirstRegion.getFirstBlock
    val exists = opsIn(cBody).exists { op =>
      op.getName.str == "firrtl.option" && {
        val sn = op.getInherentAttributeByName("sym_name")
        !sn.isNull && sn.isString && sn.stringAttrGetValue == optionName
      }
    }
    if !exists then
      val loc   = unknownLoc
      val optOp = summon[OptionApi].op(optionName, loc)
      val oBlk  = optOp.operation.getFirstRegion.getFirstBlock
      for c <- cases do
        val caseOp = summon[OptionCaseApi].op(c, loc)
        oBlk.appendOwnedOperation(caseOp.operation)
      cBody.appendOwnedOperation(optOp.operation)

  /** Emits a `firrtl.instance_choice` selecting among `defaultModule` and `caseTargets` (`(caseName, moduleName)`). */
  def emitInstanceChoice(
    block:         Block,
    instanceName:  String,
    optionName:    String,
    defaultModule: String,
    caseTargets:   Seq[(String, String)],
    ports:         Seq[(String, Type, FirrtlDirection)],
    loc:           Location,
    before:        Option[Operation] = None
  )(
    using Arena,
    Context
  ): Operation =
    val bfApi  = summon[FirrtlBundleFieldApi]
    val fields = ports.map { case (n, tpe, dir) =>
      bfApi.createFirrtlBundleField(n, isFlip = dir == FirrtlDirection.In, tpe)
    }
    val inst   = summon[InstanceChoiceApi].op(
      moduleNames = defaultModule +: caseTargets.map(_._2),
      option = optionName,
      cases = caseTargets.map(_._1),
      instanceName = instanceName,
      nameKind = FirrtlNameKind.Interesting,
      location = loc,
      interface = fields,
      layers = Seq.empty
    )
    insertOp(block, inst.operation, before)
    inst.operation
end FirrtlIrUtils

/** Lightweight module-hierarchy graph for `firrtl.circuit` supporting bottom-up postorder traversal and root-clock
  * resolution across instances.
  */
final class InstanceGraph private (
  val circuit:      Operation,
  val topName:      String,
  val moduleByName: Map[String, Operation],
  val childrenOf:   Map[String, Vector[(String, String)]] // parentMod -> Vector((instName, childModName))
):
  /** Returns all reachable `firrtl.module` ops in bottom-up postorder (children before parents, top last). */
  def postorderModules(
    using Arena
  ): Vector[Operation] =
    val visited = mutable.HashSet.empty[String]
    val order   = mutable.ArrayBuffer.empty[Operation]
    def dfs(mName: String): Unit =
      if visited.add(mName) then
        childrenOf.getOrElse(mName, Vector.empty).foreach { case (_, childMod) => dfs(childMod) }
        moduleByName.get(mName).foreach { op =>
          if op.getName.str == "firrtl.module" then order += op
        }
    dfs(topName)
    // Also include any unreachable firrtl.modules if present
    moduleByName.values.foreach { op =>
      if op.getName.str == "firrtl.module" then
        val n = FirrtlIrUtils.moduleName(op)
        if visited.add(n) then order += op
    }
    order.toVector

  /** Returns all `firrtl.module` names reachable from `rootName` (inclusive) in bottom-up postorder. */
  def subtreePostorderModules(
    rootName: String
  )(
    using Arena
  ): Vector[Operation] =
    val visited = mutable.HashSet.empty[String]
    val order   = mutable.ArrayBuffer.empty[Operation]
    def dfs(mName: String): Unit =
      if visited.add(mName) then
        childrenOf.getOrElse(mName, Vector.empty).foreach { case (_, childMod) => dfs(childMod) }
        moduleByName.get(mName).foreach { op =>
          if op.getName.str == "firrtl.module" then order += op
        }
    dfs(rootName)
    order.toVector

  /** Returns all `firrtl.extmodule` ops reachable from `rootName`. */
  def subtreeExtModules(
    rootName: String
  )(
    using Arena
  ): Vector[Operation] =
    val visited = mutable.HashSet.empty[String]
    val exts    = mutable.ArrayBuffer.empty[Operation]
    def dfs(mName: String): Unit =
      if visited.add(mName) then
        childrenOf.getOrElse(mName, Vector.empty).foreach { case (_, childMod) => dfs(childMod) }
        moduleByName.get(mName).foreach { op =>
          if op.getName.str == "firrtl.extmodule" then exts += op
        }
    dfs(rootName)
    exts.toVector

  /** Direct `firrtl.instance` operations inside `modOp`'s top-level body block. */
  def instancesIn(
    modOp: Operation
  )(
    using Arena
  ): Vector[Operation] =
    FirrtlIrUtils.opsIn(FirrtlIrUtils.moduleBody(modOp)).filter(_.getName.str == "firrtl.instance")

  /** Resolves the top-level root clock name for a clock port `childClockPort` on instance `instName` inside
    * `parentMod`.
    */
  def traceClockThroughInstance(
    parentMod:      Operation,
    instOp:         Operation,
    childClockPort: String
  )(
    using Arena,
    Context
  ): Option[String] =
    val instPorts = FirrtlIrUtils.readInstancePorts(instOp)
    instPorts.find(_.name == childClockPort).flatMap { p =>
      val portVal = instOp.getResult(p.index.toLong)
      val portPtr = org.llvm.mlir.MlirValue.ptr(portVal.segment).address
      val ops     = FirrtlIrUtils.opsIn(FirrtlIrUtils.moduleBody(parentMod))
      val driver  = ops.collectFirst {
        case op
            if (op.getName.str == "firrtl.connect" || op.getName.str == "firrtl.matchingconnect") &&
              op.getNumOperands >= 2 &&
              org.llvm.mlir.MlirValue.ptr(op.getOperand(0).segment).address == portPtr =>
          op.getOperand(1)
      }
      driver.flatMap(d => FirrtlIrUtils.traceLocalClockPortName(parentMod, d))
    }

object InstanceGraph:
  def build(
    circuit: Operation
  )(
    using Arena
  ): InstanceGraph =
    val topName = FirrtlIrUtils.circuitName(circuit)
    val mods    = FirrtlIrUtils.allModules(circuit)
    val modMap  = mods.map(m => FirrtlIrUtils.moduleName(m) -> m).toMap
    val childM  = mutable.HashMap.empty[String, Vector[(String, String)]]
    mods.foreach { m =>
      if m.getName.str == "firrtl.module" then
        val mName = FirrtlIrUtils.moduleName(m)
        val insts = mutable.ArrayBuffer.empty[(String, String)]
        FirrtlIrUtils.walkPreOrder(m).foreach { op =>
          if op.getName.str == "firrtl.instance" then
            val iName = op.getInherentAttributeByName("name").stringAttrGetValue
            val cMod  = op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
            insts += ((iName, cMod))
        }
        childM(mName) = insts.toVector
    }
    new InstanceGraph(circuit, topName, modMap, childM.toMap)
end InstanceGraph
