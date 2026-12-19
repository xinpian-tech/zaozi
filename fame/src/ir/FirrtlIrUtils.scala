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
import org.llvm.circt.scalalib.capi.dialect.hw.given_AttributeApi as hwAttrApi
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
  InvalidValueApi,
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
import org.llvm.mlir.CAPI.{mlirIntegerTypeIsSigned, mlirIntegerTypeIsUnsigned, mlirValueGetFirstUse}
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

  /** Returns a circuit-wide collision-free symbol name by checking all existing top-level circuit symbols. */
  def uniqueCircuitSymbol(
    circuit:   Operation,
    preferred: String
  )(
    using Arena
  ): String =
    val used = mutable.HashSet.empty[String]
    for op <- opsIn(circuit.getFirstRegion.getFirstBlock) do
      val sym = op.getInherentAttributeByName("sym_name")
      if !sym.isNull && sym.isString then used += sym.stringAttrGetValue
      val nm  = op.getInherentAttributeByName("name")
      if !nm.isNull && nm.isString then used += nm.stringAttrGetValue
    val base = if preferred.isEmpty then "_fame_sym" else preferred
    if !used.contains(base) then base
    else
      var idx = 0
      var c   = s"${base}_$idx"
      while used.contains(c) do
        idx += 1
        c = s"${base}_$idx"
      c

  /** Returns `true` iff every result of `op` has zero remaining SSA uses. */
  def hasNoUses(
    op: Operation
  )(
    using Arena
  ): Boolean =
    val n = op.getNumResults.toInt
    var i = 0
    while i < n do
      val useSeg = mlirValueGetFirstUse(summon[Arena], op.getResult(i.toLong).segment)
      if useSeg.get(java.lang.foreign.ValueLayout.ADDRESS, 0).address() != 0L then return false
      i += 1
    true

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
      val emptySym = hwAttrApi.innerSymAttrGetEmpty
      val pad      = Vector.fill(math.max(0, oldN - portSyms.size))(emptySym)
      modOp.setInherentAttributeByName("portSymbols", (portSyms ++ pad :+ emptySym).arrayAttrGet)

    moduleBody(modOp).addArgumentValue(tpe, loc)

  /** Returns all target module symbol names referenced by a `firrtl.instance` or `firrtl.instance_choice`. */
  def instanceTargetModules(
    instOp: Operation
  )(
    using Arena
  ): Vector[String] =
    instOp.getName.str match
      case "firrtl.instance"        =>
        val m = instOp.getInherentAttributeByName("moduleName")
        if m.isNull then Vector.empty else Vector(m.flatSymbolRefAttrGetValue)
      case "firrtl.instance_choice" =>
        readArrayElements(instOp.getInherentAttributeByName("moduleNames")).map(_.flatSymbolRefAttrGetValue)
      case _                        => Vector.empty

  /** Updates the type of port `idx` on a `firrtl.module` or external/intrinsic/memory module (and block arg if
    * `firrtl.module`).
    */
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

  /** Replaces a `firrtl.instance` or `firrtl.instance_choice` in place with a rebuilt op that appends `extraPorts` to
    * its port list and result values. All uses of existing result values `0 .. oldN-1` are redirected to the new op.
    */
  def rebuildInstanceWithAppendedPorts(
    instOp:     Operation,
    extraPorts: Seq[(String, Type, FirrtlDirection)]
  )(
    using Arena,
    Context
  ): Operation =
    val opKind       = instOp.getName.str
    val isChoice     = opKind == "firrtl.instance_choice"
    require(
      opKind == "firrtl.instance" || isChoice,
      s"Expected firrtl.instance or firrtl.instance_choice, got '$opKind'"
    )
    val block        = instOp.getBlock
    val loc          = instOp.getLocation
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
    val attrs        = mutable.ArrayBuffer.empty[org.llvm.mlir.scalalib.capi.ir.NamedAttribute]
    if isChoice then
      attrs += namedAttrApi.namedAttributeGet(
        "moduleNames".identifierGet,
        instOp.getInherentAttributeByName("moduleNames")
      )
      attrs += namedAttrApi.namedAttributeGet("caseNames".identifierGet, instOp.getInherentAttributeByName("caseNames"))
    else
      attrs += namedAttrApi.namedAttributeGet(
        "moduleName".identifierGet,
        instOp.getInherentAttributeByName("moduleName")
      )
    attrs += namedAttrApi.namedAttributeGet("name".identifierGet, instNameAttr)
    attrs += namedAttrApi.namedAttributeGet("nameKind".identifierGet, nameKindAttr)
    attrs += namedAttrApi.namedAttributeGet("portDirections".identifierGet, newDirs.attrGetPortDirs)
    attrs += namedAttrApi.namedAttributeGet("portNames".identifierGet, newNames.arrayAttrGet)
    attrs += namedAttrApi.namedAttributeGet("annotations".identifierGet, annosAttr)
    attrs += namedAttrApi.namedAttributeGet("portAnnotations".identifierGet, newPortAnnos.arrayAttrGet)
    attrs += namedAttrApi.namedAttributeGet("layers".identifierGet, layersAttr)
    if newDomInfo.nonEmpty then
      attrs += namedAttrApi.namedAttributeGet("domainInfo".identifierGet, newDomInfo.arrayAttrGet)
    val innerSymAttr = instOp.getInherentAttributeByName("inner_sym")
    if !innerSymAttr.isNull then attrs += namedAttrApi.namedAttributeGet("inner_sym".identifierGet, innerSymAttr)
    val lowerToBind  = instOp.getInherentAttributeByName("lowerToBind")
    if !lowerToBind.isNull then attrs += namedAttrApi.namedAttributeGet("lowerToBind".identifierGet, lowerToBind)

    val newInst = summon[OperationApi].operationCreate(
      name = opKind,
      location = loc,
      namedAttributes = attrs.toSeq,
      resultsTypes = Some(newResTypes)
    )
    block.insertOwnedOperationBefore(instOp, newInst)
    for i <- 0 until oldN do instOp.getResult(i.toLong).replaceAllUsesOfWith(newInst.getResult(i.toLong))
    instOp.removeFromParent()
    instOp.destroy()
    newInst

  /** Rebuilds a `firrtl.instance` or `firrtl.instance_choice` preserving its port list while replacing result types
    * (e.g. AsyncReset -> UInt<1>).
    */
  def rebuildInstanceWithPortTypes(
    instOp:   Operation,
    newTypes: Seq[Type]
  )(
    using Arena,
    Context
  ): Operation =
    val opKind = instOp.getName.str
    require(
      opKind == "firrtl.instance" || opKind == "firrtl.instance_choice",
      s"Expected firrtl.instance or firrtl.instance_choice, got '$opKind'"
    )
    val block  = instOp.getBlock
    val loc    = instOp.getLocation
    val oldN   = instOp.getNumResults.toInt
    require(newTypes.size == oldN)

    val namedAttrApi = summon[NamedAttributeApi]
    val attrs        = mutable.ArrayBuffer.empty[org.llvm.mlir.scalalib.capi.ir.NamedAttribute]
    for k <- Seq(
               "moduleName",
               "moduleNames",
               "caseNames",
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
      name = opKind,
      location = loc,
      namedAttributes = attrs.toSeq,
      resultsTypes = Some(newTypes)
    )
    block.insertOwnedOperationBefore(instOp, newInst)
    for i <- 0 until oldN do instOp.getResult(i.toLong).replaceAllUsesOfWith(newInst.getResult(i.toLong))
    instOp.removeFromParent()
    instOp.destroy()
    newInst

  /** Declares a `firrtl.extmodule` in `circuit` if no module with `symName` already exists. If a module with `symName`
    * already exists, validates that it is a `firrtl.extmodule` with matching `defName` and port signatures; otherwise
    * throws an explicit `IllegalStateException`.
    */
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
      case Some(existing) =>
        if existing.getName.str != "firrtl.extmodule" then
          throw new IllegalStateException(
            s"ensureExtModule: symbol '@$symName' already exists as '${existing.getName.str}', expected 'firrtl.extmodule'"
          )
        val existDef   = existing.getInherentAttributeByName("defname")
        if !existDef.isNull && existDef.isString && existDef.stringAttrGetValue != defName then
          throw new IllegalStateException(
            s"ensureExtModule: existing extmodule '@$symName' has defname '${existDef.stringAttrGetValue}', expected '$defName'"
          )
        val existPorts = readPorts(existing)
        val portsMatch =
          existPorts.size == ports.size && existPorts.zip(ports).forall { case (ep, (n, t, d)) =>
            ep.name == n && ep.direction == d && ep.tpe.equal(t)
          }
        if !portsMatch then
          throw new IllegalStateException(
            s"ensureExtModule: existing extmodule '@$symName' has incompatible ports (found ${existPorts
                .map(p => s"${p.name}:${p.direction}")
                .mkString(", ")}; expected ${ports.map(p => s"${p._1}:${p._3}").mkString(", ")})"
          )
        existing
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
  def insertOp(block: Block, op: Operation, before: Option[Operation]): Operation =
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

  def emitInvalidValue(
    block:  Block,
    tpe:    Type,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val inv = summon[InvalidValueApi].op(tpe, loc)
    insertOp(block, inv.operation, before).getResult(0)

  /** Returns the outermost enclosing `firrtl.when` ancestor of `op` within its owning `firrtl.module`, or `None`. */
  def outermostEnclosingWhen(
    op: Operation
  )(
    using Arena
  ): Option[Operation] =
    var outermost: Option[Operation] = None
    var cur = op.getParentOperation
    while !cur.isNull && cur.getName.str != "firrtl.module" do
      if cur.getName.str == "firrtl.when" then outermost = Some(cur)
      cur = cur.getParentOperation
    outermost

  /** Lifts `sig` (used by `op`) out of any enclosing `firrtl.when` regions while strictly respecting
    * `firrtl.layerblock` boundaries (CIRCT forbids connecting from inside a `layerblock` to a wire declared outside
    * that `layerblock`).
    *
    *   - If no `firrtl.layerblock` sits inside an enclosing `firrtl.when`, declares a wire right before the outermost
    *     `firrtl.when` initialized to `0` (for UInt) / `invalidvalue` (otherwise) and connects `sig` right before `op`.
    *   - If `op` sits inside `firrtl.layerblock` which itself sits inside one or more outer `firrtl.when`/`else`
    *     regions, first hoists out of any `when`s strictly inside the innermost `layerblock`, then explicitly gates the
    *     signal inside that `layerblock` with the conjunction of all outer `when`/`else` conditions (whose condition
    *     SSA values dominate the `layerblock`), returning `(gatedVal, layerBlockBody)`.
    */
  def hoistOutOfWhen(
    op:       Operation,
    sig:      Value,
    ns:       ModuleNamespace,
    nameHint: String,
    loc:      Location
  )(
    using Arena,
    Context
  ): (Value, Block) =
    // Walk from `op` up to `firrtl.module`, splitting `when`s strictly inside the innermost `layerblock` from
    // `when`s outside the innermost `layerblock`.
    var innerLayerOpt:     Option[Operation] = None
    var innerOuterWhenOpt: Option[Operation] = None
    val outerWhens = mutable.ArrayBuffer.empty[(Operation, Boolean)] // (whenOp, isThenBranch)

    var prevBlk = op.getBlock
    var cur     = op.getParentOperation
    while !cur.isNull && cur.getName.str != "firrtl.module" do
      cur.getName.str match
        case "firrtl.layerblock" =>
          if innerLayerOpt.isEmpty then innerLayerOpt = Some(cur)
        case "firrtl.when"       =>
          val thenBlkPtr = org.llvm.mlir.MlirBlock.ptr(cur.getRegion(0).getFirstBlock.segment).address
          val prevBlkPtr = org.llvm.mlir.MlirBlock.ptr(prevBlk.segment).address
          val isThen     = prevBlkPtr == thenBlkPtr
          if innerLayerOpt.isEmpty then innerOuterWhenOpt = Some(cur)
          else outerWhens += ((cur, isThen))
        case _                   => ()
      prevBlk = cur.getBlock
      cur = cur.getParentOperation

    // Step 1: Hoist out of any `when`s strictly inside the innermost `layerblock` (or module if no `layerblock`).
    val (localVal, localBlk, beforeAnchorOpt) = innerOuterWhenOpt match
      case None            => (sig, op.getBlock, Some(op))
      case Some(outerWhen) =>
        val targetBlk = outerWhen.getBlock
        val tpe       = sig.getType
        val w         = emitWire(targetBlk, ns.newName(nameHint), tpe, loc, before = Some(outerWhen))
        val defaultV  =
          if tpe.isUInt then
            val bw = math.max(1, tpe.getBitWidth(true).toInt)
            emitConstUInt(targetBlk, bw, 0, loc, before = Some(outerWhen))
          else emitInvalidValue(targetBlk, tpe, loc, before = Some(outerWhen))
        emitConnect(targetBlk, w, defaultV, loc, before = Some(outerWhen))
        emitConnect(op.getBlock, w, sig, loc, before = Some(op))
        (w, targetBlk, None)

    // Step 2: If there are outer `when`/`else` blocks enclosing `innerLayer`, gate `localVal` inside `localBlk`
    // without ever driving a wire declared outside `innerLayer`.
    if outerWhens.isEmpty then (localVal, localBlk)
    else
      val terms      = outerWhens.toSeq.reverse.map { case (wOp, isThen) =>
        val cond = wOp.getOperand(0)
        if isThen then cond else emitNot(localBlk, cond, loc, before = beforeAnchorOpt)
      }
      val outerGuard = emitAndAll(localBlk, terms, loc, before = beforeAnchorOpt)
      val tpe        = localVal.getType
      val gatedVal   =
        if tpe.isUInt then
          val bw = math.max(1, tpe.getBitWidth(true).toInt)
          if bw == 1 then emitAnd(localBlk, outerGuard, localVal, loc, before = beforeAnchorOpt)
          else
            val z = emitConstUInt(localBlk, bw, 0, loc, before = beforeAnchorOpt)
            emitMux(localBlk, outerGuard, localVal, z, loc, before = beforeAnchorOpt)
        else
          val inv = emitInvalidValue(localBlk, tpe, loc, before = beforeAnchorOpt)
          emitMux(localBlk, outerGuard, localVal, inv, loc, before = beforeAnchorOpt)
      (gatedVal, localBlk)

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

  def emitAsAsyncReset(
    block:  Block,
    x:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.asAsyncReset",
      location = loc,
      resultsTypes = Some(Seq(summon[FirrtlTypeApi].getAsyncReset)),
      operands = Seq(x),
      namedAttributes = Seq.empty
    )
    insertOp(block, op, before).getResult(0)

  def emitResetCast(
    block:  Block,
    x:      Value,
    loc:    Location,
    before: Option[Operation] = None
  )(
    using Arena,
    Context
  ): Value =
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.resetCast",
      location = loc,
      resultsTypes = Some(Seq(summon[FirrtlTypeApi].getReset)),
      operands = Seq(x),
      namedAttributes = Seq.empty
    )
    insertOp(block, op, before).getResult(0)

  def emitRegReset(
    block:     Block,
    name:      String,
    tpe:       Type,
    clock:     Value,
    reset:     Value,
    init:      Value,
    edge:      FirrtlEventControl = FirrtlEventControl.AtPosEdge,
    loc:       Location,
    before:    Option[Operation] = None,
    resetType: RegResetType = RegResetType.SyncReset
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
      resetType = resetType,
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

  /** Strictly resolves a local `clockVal` inside `modOp` back to an input clock port of `modOp`.
    *
    * Follows ONLY transparent aliases (`firrtl.node` and single-driver `firrtl.wire`); does NOT trace through clock
    * gates (`firrtl.int.clock_gate`) or `firrtl.asClock`, and does NOT silently fall back to the first clock port.
    */
  def traceLocalClockPortNameStrict(
    modOp:    Operation,
    clockVal: Value
  )(
    using Arena,
    Context
  ): Option[String] =
    val ports       = readPorts(modOp)
    val modBodyPtr  = org.llvm.mlir.MlirBlock.ptr(moduleBody(modOp).segment).address
    val allOps      = walkPreOrder(modOp)
    val wireDrivers = mutable.HashMap.empty[Long, mutable.ArrayBuffer[(Value, Long)]]
    allOps.foreach { op =>
      val n = op.getName.str
      if (n == "firrtl.connect" || n == "firrtl.matchingconnect") && op.getNumOperands >= 2 then
        val dst    = op.getOperand(0)
        val src    = op.getOperand(1)
        val blkPtr = org.llvm.mlir.MlirBlock.ptr(op.getBlock.segment).address
        wireDrivers
          .getOrElseUpdate(org.llvm.mlir.MlirValue.ptr(dst.segment).address, mutable.ArrayBuffer.empty) += ((
          src,
          blkPtr
        ))
    }

    val visited = mutable.HashSet.empty[Long]
    def loop(v: Value): Option[String] =
      if v.isNull then None
      else
        val ptr = org.llvm.mlir.MlirValue.ptr(v.segment).address
        if !visited.add(ptr) then None
        else if v.isBlockArgument then
          // Ensure it is an argument of the module body block itself (a module port)
          if org.llvm.mlir.MlirBlock.ptr(v.blockArgumentGetOwner.segment).address != modBodyPtr then None
          else
            val idx = v.blockArgumentGetArgNumber.toInt
            ports.lift(idx).filter(_.tpe.isClock).flatMap { p =>
              if p.direction == FirrtlDirection.In then Some(p.name)
              else
                // Output clock port: resolve transparent unconditional alias `firrtl.connect %out_clk, %in_clk`
                // in the module top-level block, and reject derived/conditional/unconnected output clocks in preflight!
                wireDrivers.get(ptr) match
                  case Some(ds) if ds.size == 1 && ds.head._2 == modBodyPtr => loop(ds.head._1)
                  case _                                                    => None
            }
        else if v.isOpResult then
          val owner = v.opResultGetOwner
          owner.getName.str match
            case "firrtl.node" =>
              if owner.getNumOperands >= 1 then loop(owner.getOperand(0)) else None
            case "firrtl.wire" =>
              val ownerBlkPtr = org.llvm.mlir.MlirBlock.ptr(owner.getBlock.segment).address
              wireDrivers.get(ptr) match
                case Some(ds) if ds.size == 1 && ds.head._2 == ownerBlkPtr => loop(ds.head._1)
                case _                                                     => None
            case _             =>
              None
        else None

    loop(clockVal)

  /** Resolves a local `clockVal` inside `modOp` back to the name of an input clock port of `modOp`, with fallback. */
  def traceLocalClockPortName(
    modOp:    Operation,
    clockVal: Value
  )(
    using Arena,
    Context
  ): Option[String] =
    traceLocalClockPortNameStrict(modOp, clockVal).orElse(
      readPorts(modOp).find(p => p.tpe.isClock && p.direction == FirrtlDirection.In).map(_.name)
    )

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

  /** Recursively forwards a wrapper top port (`outerVal`) to/from a child instance port (`innerVal`), handling
    * `!firrtl.probe<...>` via `firrtl.ref.define`, `!firrtl.openbundle<...>` / `!firrtl.bundle<...>` (including mixed
    * passive + probe fields) via `opensubfield`/`subfield`, `!firrtl.vector<...>` via `subindex`, and passive base
    * types via `emitConnect`.
    */
  def emitForwardPort(
    block:    Block,
    outerVal: Value,
    innerVal: Value,
    tpe:      Type,
    effIsIn:  Boolean,
    loc:      Location
  )(
    using Arena,
    Context
  ): Unit =
    def hasRef(t: Type): Boolean =
      if t.isRef then true
      else if t.isOpenBundle || t.isBundle then
        val n = t.getBundleNumFields.toInt
        (0 until n).exists(i => hasRef(t.getBundleFieldByIndex(i).getType))
      else if t.isVector then hasRef(t.getVectorElementType)
      else false

    if !hasRef(tpe) then
      if effIsIn then emitConnect(block, innerVal, outerVal, loc)
      else emitConnect(block, outerVal, innerVal, loc)
    else if tpe.isRef then
      if effIsIn then emitRefDefine(block, innerVal, outerVal, loc)
      else emitRefDefine(block, outerVal, innerVal, loc)
    else if tpe.isOpenBundle || tpe.isBundle then
      val opApi    = summon[OperationApi]
      val naApi    = summon[NamedAttributeApi]
      val sfOpName = if tpe.isOpenBundle then "firrtl.opensubfield" else "firrtl.subfield"
      val n        = tpe.getBundleNumFields.toInt
      var i        = 0
      while i < n do
        val f    = tpe.getBundleFieldByIndex(i)
        val fIdx = i.toLong.integerAttrGet(32.integerTypeGet)
        val oSub = insertOp(
          block,
          opApi.operationCreate(
            name = sfOpName,
            location = loc,
            namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, fIdx)),
            operands = Seq(outerVal),
            resultsTypes = Some(Seq(f.getType))
          ),
          None
        ).getResult(0)
        val iSub = insertOp(
          block,
          opApi.operationCreate(
            name = sfOpName,
            location = loc,
            namedAttributes = Seq(naApi.namedAttributeGet("fieldIndex".identifierGet, fIdx)),
            operands = Seq(innerVal),
            resultsTypes = Some(Seq(f.getType))
          ),
          None
        ).getResult(0)
        emitForwardPort(block, oSub, iSub, f.getType, effIsIn ^ f.getIsFlip, loc)
        i += 1
    else if tpe.isVector then
      val elemT = tpe.getVectorElementType
      val n     = tpe.getVectorElementNum.toInt
      val opApi = summon[OperationApi]
      val naApi = summon[NamedAttributeApi]
      var i     = 0
      while i < n do
        val idxA = i.toLong.integerAttrGet(32.integerTypeGet)
        val oSub = insertOp(
          block,
          opApi.operationCreate(
            name = "firrtl.subindex",
            location = loc,
            namedAttributes = Seq(naApi.namedAttributeGet("index".identifierGet, idxA)),
            operands = Seq(outerVal),
            resultsTypes = Some(Seq(elemT))
          ),
          None
        ).getResult(0)
        val iSub = insertOp(
          block,
          opApi.operationCreate(
            name = "firrtl.subindex",
            location = loc,
            namedAttributes = Seq(naApi.namedAttributeGet("index".identifierGet, idxA)),
            operands = Seq(innerVal),
            resultsTypes = Some(Seq(elemT))
          ),
          None
        ).getResult(0)
        emitForwardPort(block, oSub, iSub, elemT, effIsIn, loc)
        i += 1
    else if effIsIn then emitConnect(block, innerVal, outerVal, loc)
    else emitConnect(block, outerVal, innerVal, loc)

  /** Ensures `dutName` sits strictly below an enclosing `Top` wrapper using a collision-free circuit symbol. Invokes
    * `onWrapped(topName, innerDutName)` when a new wrapper is created so callers can keep FAME OM synchronized.
    */
  def ensureEnclosingTop(
    circuit:   Operation,
    dutName:   String,
    onWrapped: (String, String) => Unit = (_, _) => ()
  )(
    using Arena,
    Context
  ): (Operation, String) =
    val graph = InstanceGraph.build(circuit)
    if dutName != graph.topName then (graph.moduleByName(graph.topName), dutName)
    else
      val origTop  = graph.moduleByName(graph.topName)
      val origName = graph.topName
      val innerDut = uniqueCircuitSymbol(circuit, s"${origName}_dut")
      val loc      = unknownLoc
      val ports    = readPorts(origTop)
      val origLay  = origTop.getInherentAttributeByName("layers")

      origTop.setInherentAttributeByName("sym_name", innerDut.stringAttrGet)

      val bfApi  = summon[FirrtlBundleFieldApi]
      val fields =
        ports.map(p => (bfApi.createFirrtlBundleField(p.name, p.direction == FirrtlDirection.In, p.tpe), loc))
      val newTop = summon[ModuleApi].op(
        name = origName,
        location = loc,
        firrtlConvention = FirrtlConvention.Scalarized,
        interface = fields,
        layers = Seq.empty
      )
      if !origLay.isNull then newTop.operation.setInherentAttributeByName("layers", origLay)
      circuit.getFirstRegion.getFirstBlock.appendOwnedOperation(newTop.operation)

      val body    = newTop.block
      val dutInst = summon[InstanceApi].op(
        moduleName = innerDut,
        instanceName = "dut",
        nameKind = FirrtlNameKind.Interesting,
        location = loc,
        interface = fields.map(_._1),
        layers = Seq.empty
      )
      if !origLay.isNull then dutInst.operation.setInherentAttributeByName("layers", origLay)
      body.appendOwnedOperation(dutInst.operation)

      for p <- ports do
        val topArg  = body.getArgument(p.index.toLong)
        val instRes = dutInst.operation.getResult(p.index.toLong)
        emitForwardPort(body, topArg, instRes, p.tpe, p.direction == FirrtlDirection.In, loc)

      onWrapped(origName, innerDut)
      (newTop.operation, innerDut)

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
    *
    * CIRCT stores the fully-qualified `SymbolRefAttr` (e.g. `@L1::@L2`) on every `firrtl.layerblock` op, so the
    * innermost enclosing `firrtl.layerblock` already carries the complete outer-to-inner path.
    */
  def enclosingLayerPath(
    op: Operation
  )(
    using Arena
  ): Vector[String] =
    var cur = op.getParentOperation
    while !cur.isNull && cur.getName.str != "firrtl.module" do
      if cur.getName.str == "firrtl.layerblock" then
        val ln = cur.getInherentAttributeByName("layerName")
        if !ln.isNull then
          val segs = symbolRefPath(ln)
          if segs.nonEmpty then return segs
      cur = cur.getParentOperation
    Vector.empty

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

  /** Structural hop along a concrete instance path from the circuit top module.
    *
    * Storing `(name, ordinal, dupIndex, hasDupName)` distinguishes both dotted instance names (`["dut", "u"]` vs
    * `["dut.u"]`) and duplicate sibling `firrtl.instance` ops sharing the same `name` attribute inside one module.
    */
  final case class InstancePathStep(
    name:       String,
    ordinal:    Int,
    dupIndex:   Int,
    hasDupName: Boolean)

  private def escapePathSegment(seg: String): String =
    seg.replace("\\", "\\\\").replace(".", "\\.").replace("#", "\\#")

  /** Formats a structural instance path unambiguously for OM/display boundaries. Ordinary unique segments yield
    * `"Top.dut.u"`; literal `\`, `.`, or `#` inside a segment are escaped (`\\`, `\.`, `\#`), and duplicate sibling
    * instance names in the same module carry `#<dupIndex>` so distinct concrete instances never collide.
    */
  def formatInstancePath(
    topName: String,
    steps:   Seq[InstancePathStep]
  ): String =
    val head = escapePathSegment(topName)
    if steps.isEmpty then head
    else
      val tail = steps.map { st =>
        val base = escapePathSegment(st.name)
        if st.hasDupName then s"$base#${st.dupIndex}" else base
      }
      (head +: tail).mkString(".")

  /** Sanitizes an arbitrary FIRRTL instance/port name into a safe Verilog identifier fragment (`[A-Za-z0-9_]`). */
  def sanitizeIdentFragment(name: String): String =
    name.map(c => if c.isLetterOrDigit || c == '_' then c else '_')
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

  /** Returns all module names reachable from `topName` along at least one concrete instance path that does NOT enter
    * `dutRoot` (stopping descent whenever a path enters `dutRoot`).
    */
  def modulesInstantiatedOutside(
    dutRoot: String
  ): Set[String] =
    if dutRoot == topName then Set.empty
    else
      val outside = mutable.HashSet.empty[String]
      def dfs(mName: String): Unit =
        if mName != dutRoot && outside.add(mName) then
          childrenOf.getOrElse(mName, Vector.empty).foreach { case (_, childMod) =>
            if childMod != dutRoot then dfs(childMod)
          }
      dfs(topName)
      outside.toSet

  /** Returns all `firrtl.extmodule`, `firrtl.intmodule`, and `firrtl.memmodule` ops reachable from `rootName`. */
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
          val k = op.getName.str
          if k == "firrtl.extmodule" || k == "firrtl.intmodule" || k == "firrtl.memmodule" then exts += op
        }
    dfs(rootName)
    exts.toVector

  /** All `firrtl.instance` and `firrtl.instance_choice` operations inside `modOp` (including inside `firrtl.layerblock`
    * and `firrtl.when`).
    */
  def instancesIn(
    modOp: Operation
  )(
    using Arena
  ): Vector[Operation] =
    FirrtlIrUtils
      .walkPreOrder(modOp)
      .filter(op =>
        val k = op.getName.str
        k == "firrtl.instance" || k == "firrtl.instance_choice"
      )

  /** Resolves the parent-module clock port name for `childClockPort` on `instOp` inside `parentMod` (strict). */
  def traceClockThroughInstanceStrict(
    parentMod:      Operation,
    instOp:         Operation,
    childClockPort: String
  )(
    using Arena,
    Context
  ): Option[String] =
    val instPorts  = FirrtlIrUtils.readInstancePorts(instOp)
    val instBlkPtr = org.llvm.mlir.MlirBlock.ptr(instOp.getBlock.segment).address
    instPorts.find(p => p.name == childClockPort && p.direction == FirrtlDirection.In).flatMap { p =>
      val portVal = instOp.getResult(p.index.toLong)
      val portPtr = org.llvm.mlir.MlirValue.ptr(portVal.segment).address
      val ops     = FirrtlIrUtils.walkPreOrder(parentMod)
      val drivers = ops.collect {
        case op
            if (op.getName.str == "firrtl.connect" || op.getName.str == "firrtl.matchingconnect") &&
              op.getNumOperands >= 2 &&
              org.llvm.mlir.MlirValue.ptr(op.getOperand(0).segment).address == portPtr =>
          (op.getOperand(1), org.llvm.mlir.MlirBlock.ptr(op.getBlock.segment).address)
      }
      if drivers.size == 1 && drivers.head._2 == instBlkPtr then
        FirrtlIrUtils.traceLocalClockPortNameStrict(parentMod, drivers.head._1)
      else None
    }

  /** Resolves the top-level root clock name for a clock port `childClockPort` on instance `instOp` inside `parentMod`.
    */
  def traceClockThroughInstance(
    parentMod:      Operation,
    instOp:         Operation,
    childClockPort: String
  )(
    using Arena,
    Context
  ): Option[String] =
    traceClockThroughInstanceStrict(parentMod, instOp, childClockPort).orElse {
      val instPorts = FirrtlIrUtils.readInstancePorts(instOp)
      instPorts.find(_.name == childClockPort).flatMap { p =>
        val portVal = instOp.getResult(p.index.toLong)
        val portPtr = org.llvm.mlir.MlirValue.ptr(portVal.segment).address
        val ops     = FirrtlIrUtils.walkPreOrder(parentMod)
        val driver  = ops.collectFirst {
          case op
              if (op.getName.str == "firrtl.connect" || op.getName.str == "firrtl.matchingconnect") &&
                op.getNumOperands >= 2 &&
                org.llvm.mlir.MlirValue.ptr(op.getOperand(0).segment).address == portPtr =>
            op.getOperand(1)
        }
        driver.flatMap(d => FirrtlIrUtils.traceLocalClockPortName(parentMod, d))
      }
    }

  /** Returns all `firrtl.instance` operations inside `modOp` paired with their deterministic structural
    * `InstancePathStep` (0-based ordinal and sibling duplicate-name index).
    */
  def indexedInstancesIn(
    modOp: Operation
  )(
    using Arena
  ): Vector[(Operation, FirrtlIrUtils.InstancePathStep)] =
    val insts  = instancesIn(modOp)
    val names  = insts.map(_.getInherentAttributeByName("name").stringAttrGetValue)
    val counts = names.groupMapReduce(identity)(_ => 1)(_ + _)
    val seen   = mutable.HashMap.empty[String, Int]
    insts.zip(names).zipWithIndex.map { case ((op, name), ord) =>
      val dIdx = seen.getOrElse(name, 0)
      seen(name) = dIdx + 1
      (op, FirrtlIrUtils.InstancePathStep(name = name, ordinal = ord, dupIndex = dIdx, hasDupName = counts(name) > 1))
    }

  /** Enumerates every concrete `(instancePathSteps, moduleName, traceClockFn)` strictly inside `rootModName`
    * (inclusive), preserving exact structural path steps so both dotted instance names (`"dut.u"` vs `["dut", "u"]`)
    * and duplicate sibling instance names (`u` twice in one module) never collide.
    *
    * `rootClockResolver(localClkPort)` traces a clock port on `modName` up along the concrete instance chain to Top.
    */
  def concreteInstancesUnder(
    rootModName: String
  )(
    using Arena,
    Context
  ): Vector[(Vector[FirrtlIrUtils.InstancePathStep], String, String => Option[String])] =
    val out = mutable.ArrayBuffer.empty[(Vector[FirrtlIrUtils.InstancePathStep], String, String => Option[String])]

    def visit(
      modName:       String,
      pathSteps:     Vector[FirrtlIrUtils.InstancePathStep],
      clockToParent: String => Option[String]
    ): Unit =
      out += ((pathSteps, modName, clockToParent))
      moduleByName.get(modName).foreach { modOp =>
        if modOp.getName.str == "firrtl.module" then
          for (instOp, step) <- indexedInstancesIn(modOp) do
            val targets = FirrtlIrUtils.instanceTargetModules(instOp).distinct
            val childClkMap: String => Option[String] =
              childClk => traceClockThroughInstanceStrict(modOp, instOp, childClk).flatMap(clockToParent)
            for cMod <- targets do visit(cMod, pathSteps :+ step, childClkMap)
      }

    val topInClocks = moduleByName
      .get(topName)
      .map(m =>
        FirrtlIrUtils.readPorts(m).filter(p => p.tpe.isClock && p.direction == FirrtlDirection.In).map(_.name).toSet
      )
      .getOrElse(Set.empty)
    val topClockId: String => Option[String] = c => Option.when(topInClocks.contains(c))(c)

    if rootModName == topName then visit(topName, Vector.empty, topClockId)
    else
      // Find all concrete paths from `topName` to `rootModName`
      def findRoot(
        modName:       String,
        pathSteps:     Vector[FirrtlIrUtils.InstancePathStep],
        clockToParent: String => Option[String]
      ): Unit =
        if modName == rootModName then visit(modName, pathSteps, clockToParent)
        else
          moduleByName.get(modName).foreach { modOp =>
            if modOp.getName.str == "firrtl.module" then
              for (instOp, step) <- indexedInstancesIn(modOp) do
                val targets = FirrtlIrUtils.instanceTargetModules(instOp).distinct
                val childClkMap: String => Option[String] =
                  childClk => traceClockThroughInstanceStrict(modOp, instOp, childClk).flatMap(clockToParent)
                for cMod <- targets do findRoot(cMod, pathSteps :+ step, childClkMap)
          }
      findRoot(topName, Vector.empty, topClockId)
    out.toVector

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
          val k = op.getName.str
          if k == "firrtl.instance" || k == "firrtl.instance_choice" then
            val iName = op.getInherentAttributeByName("name").stringAttrGetValue
            for cMod <- FirrtlIrUtils.instanceTargetModules(op) do insts += ((iName, cMod))
        }
        childM(mName) = insts.toVector
    }
    new InstanceGraph(circuit, topName, modMap, childM.toMap)
end InstanceGraph
