// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.om

import scala.collection.mutable

import me.jiuyang.omlib.{*, given}
import me.jiuyang.zaozi.fame.ir.FirrtlIrUtils

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlClassElementApi,
  FirrtlDirection,
  TypeApi as FirrtlTypeApi,
  given
}
import org.llvm.circt.scalalib.capi.dialect.om.{EvaluatorApi, given}
import org.llvm.mlir.CAPI.mlirIntegerTypeSignedGet
import org.llvm.mlir.scalalib.capi.ir.{
  Attribute,
  Block,
  Context,
  Location,
  Module as MlirModule,
  NamedAttributeApi,
  Operation,
  OperationApi,
  Type,
  Value,
  given
}
import upickle.default.{read, write, ReadWriter}

import java.lang.foreign.Arena

final case class FameCoercedResetRecord(
  moduleName:   String,
  portPath:     String,
  originalKind: String)
    derives ReadWriter

final case class FameBridgeRecord(
  name:         String,
  protocolKind: String,
  direction:    String,
  clockDomain:  String,
  flitWidth:    Int,
  tokenCount:   Int,
  isTelemetry:  Boolean,
  paramsJson:   String = "{}")
    derives ReadWriter

final case class FameLtlMonitorRecord(
  id:           Int,
  moduleName:   String,
  instancePath: String,
  label:        String,
  clockDomain:  String,
  opSummary:    String,
  kind:         String)
    derives ReadWriter

final case class FameEventRecord(
  id:           Int,
  kind:         String,
  moduleName:   String,
  instancePath: String,
  label:        String,
  message:      String,
  clockDomain:  String)
    derives ReadWriter

final case class FamePrintRecord(
  id:            Int,
  moduleName:    String,
  instancePath:  String,
  name:          String,
  formatString:  String,
  argWidthsJson: String,
  clockDomain:   String)
    derives ReadWriter

final case class FameTelemetrySlotRecord(
  slotName:    String,
  clockDomain: String,
  flitWidth:   Int,
  codecOption: String,
  eventCount:  Int,
  printCount:  Int)
    derives ReadWriter

final case class FameChannelRecord(
  name:        String,
  direction:   String,
  kind:        String,
  clockDomain: String,
  portsJson:   String)
    derives ReadWriter

final case class FameXdcRecord(
  clockDomain: String,
  mfmr:        Int,
  constraint:  String)
    derives ReadWriter

final case class FameClockDomainRecord(
  name:         String,
  freqRatioNum: Int,
  freqRatioDen: Int,
  mfmr:         Int)
    derives ReadWriter

/** Register / LUTRAM state element tracked for `ICAPE3` + `.ll` readback capture. */
final case class FameStateElementRecord(
  id:           Int,
  kind:         String,
  moduleName:   String,
  instancePath: String,
  signalName:   String,
  width:        Int,
  clockDomain:  String,
  dontTouch:    Boolean)
    derives ReadWriter

/** `firrtl.mem` (BRAM / URAM) tracked for Freeze-Mode readout drain (`FameMemDrain`). */
final case class FameMemDrainRecord(
  id:            Int,
  moduleName:    String,
  instancePath:  String,
  memName:       String,
  depth:         Int,
  width:         Int,
  chunkBits:     Int,
  wordsPerEntry: Int,
  readLatency:   Int,
  clockDomain:   String)
    derives ReadWriter

/** Complete FAME Object Model snapshot persisted inside MLIR (`firrtl.class @FameMetadata` + circuit attributes) and
  * readable after CIRCT lowering via `omlib` (`FameOm.evaluate`).
  */
final case class FameOmSnapshot(
  topName:        String = "",
  dutName:        String = "",
  clockDomains:   Vector[FameClockDomainRecord] = Vector.empty,
  coercedResets:  Vector[FameCoercedResetRecord] = Vector.empty,
  bridges:        Vector[FameBridgeRecord] = Vector.empty,
  ltlMonitors:    Vector[FameLtlMonitorRecord] = Vector.empty,
  events:         Vector[FameEventRecord] = Vector.empty,
  prints:         Vector[FamePrintRecord] = Vector.empty,
  telemetrySlots: Vector[FameTelemetrySlotRecord] = Vector.empty,
  channels:       Vector[FameChannelRecord] = Vector.empty,
  xdcs:           Vector[FameXdcRecord] = Vector.empty,
  stateElements:  Vector[FameStateElementRecord] = Vector.empty,
  memDrains:      Vector[FameMemDrainRecord] = Vector.empty)
    derives ReadWriter:
  def toJson: String = write(this, indent = 2)

/** Dedicated FAME Object Model (`firrtl.class` / `firrtl.object` / `om.class`) and pure MLIR attribute registry.
  *
  * Eliminates mutable Scala side-channels: every independent FAME pass reads and updates metadata directly on the
  * `firrtl.circuit` IR and materializes the full CIRCT FIRRTL OM class hierarchy (`@FameMetadata`), so metadata
  * survives `.mlirbc` serialization, `firld` linking, and `firtool` lowering to `om` dialect.
  */
object FameOm:
  val RootClassName:          String = "FameMetadata"
  val ClockDomainClassName:   String = "FameClockDomain"
  val CoercedResetClassName:  String = "FameCoercedReset"
  val BridgeClassName:        String = "FameBridge"
  val LtlMonitorClassName:    String = "FameLtlMonitor"
  val EventClassName:         String = "FameEvent"
  val PrintClassName:         String = "FamePrint"
  val TelemetrySlotClassName: String = "FameTelemetrySlot"
  val ChannelClassName:       String = "FameChannel"
  val XdcClassName:           String = "FameXdc"
  val StateElementClassName:  String = "FameStateElement"
  val MemDrainClassName:      String = "FameMemDrain"

  // Standard MLIR discardable attributes used for pure IR-to-IR handoff across passes
  val AttrOmJson:            String = "fame.om_json"
  val AttrDutName:           String = "fame.dut"
  val AttrTelemetrySlot:     String = "fame.telemetry_slot"
  val AttrClockDomain:       String = "fame.clock_domain"
  val AttrFlitWidth:         String = "fame.flit_width"
  val AttrChannelGroupsJson: String = "fame.channel_groups_json"
  val AttrDisableIffPort:    String = "fame.disable_iff_port"
  val AttrSnapshotCfgJson:   String = "fame.snapshot_cfg_json"

  private val managedClassNames: Set[String] = Set(
    RootClassName,
    ClockDomainClassName,
    CoercedResetClassName,
    BridgeClassName,
    LtlMonitorClassName,
    EventClassName,
    PrintClassName,
    TelemetrySlotClassName,
    ChannelClassName,
    XdcClassName,
    StateElementClassName,
    MemDrainClassName
  )

  private enum PropFieldKind:
    case Str, IntVal, BoolVal

  private sealed trait PropValue
  private final case class StrProp(v: String)   extends PropValue
  private final case class IntProp(v: Long)     extends PropValue
  private final case class BoolProp(v: Boolean) extends PropValue

  /** Reads the current FAME OM snapshot persisted on `circuit` (pure MLIR, no external Scala state). */
  def readFromCircuit(
    circuit: Operation
  )(
    using Arena
  ): FameOmSnapshot =
    val attr = circuit.getDiscardableAttributeByName(AttrOmJson)
    val base =
      if !attr.isNull && attr.isString then read[FameOmSnapshot](attr.stringAttrGetValue)
      else FameOmSnapshot()
    val top  = FirrtlIrUtils.circuitName(circuit)
    val dutA = circuit.getDiscardableAttributeByName(AttrDutName)
    val dut  =
      if base.dutName.nonEmpty then base.dutName
      else if !dutA.isNull && dutA.isString then dutA.stringAttrGetValue
      else top
    base.copy(topName = if base.topName.nonEmpty then base.topName else top, dutName = dut)

  /** Updates the FAME OM snapshot on `circuit` and rematerializes all `firrtl.class` OM definitions in place. */
  def updateCircuit(
    circuit: Operation
  )(f:       FameOmSnapshot => FameOmSnapshot
  )(
    using Arena,
    Context
  ): FameOmSnapshot =
    val updated = f(readFromCircuit(circuit))
    writeToCircuit(circuit, updated)
    updated

  /** Persists `snapshot` onto `circuit` as both `fame.om_json` attribute and native `firrtl.class @FameMetadata` OM. */
  def writeToCircuit(
    circuit:  Operation,
    snapshot: FameOmSnapshot
  )(
    using Arena,
    Context
  ): Unit =
    circuit.setDiscardableAttributeByName(AttrOmJson, write(snapshot).stringAttrGet)
    if snapshot.dutName.nonEmpty then circuit.setDiscardableAttributeByName(AttrDutName, snapshot.dutName.stringAttrGet)
    materializeFirrtlClasses(circuit, snapshot)

  private def propType(
    kind: PropFieldKind
  )(
    using Arena,
    Context
  ): Type =
    val ft = summon[FirrtlTypeApi]
    kind match
      case PropFieldKind.Str     => ft.getString
      case PropFieldKind.IntVal  => ft.getInteger
      case PropFieldKind.BoolVal => ft.getBoolean

  private def emitPropConstant(
    block: Block,
    value: PropValue,
    loc:   Location
  )(
    using Arena,
    Context
  ): Value =
    val na = summon[NamedAttributeApi]
    val ft = summon[FirrtlTypeApi]
    val op = value match
      case StrProp(s)  =>
        summon[OperationApi].operationCreate(
          name = "firrtl.string",
          location = loc,
          namedAttributes = Seq(na.namedAttributeGet("value".identifierGet, s.stringAttrGet)),
          resultsTypes = Some(Seq(ft.getString))
        )
      case IntProp(i)  =>
        val si64 = Type(mlirIntegerTypeSignedGet(summon[Arena], summon[Context].segment, 64))
        summon[OperationApi].operationCreate(
          name = "firrtl.integer",
          location = loc,
          namedAttributes = Seq(na.namedAttributeGet("value".identifierGet, i.integerAttrGet(si64))),
          resultsTypes = Some(Seq(ft.getInteger))
        )
      case BoolProp(b) =>
        summon[OperationApi].operationCreate(
          name = "firrtl.bool",
          location = loc,
          namedAttributes = Seq(na.namedAttributeGet("value".identifierGet, b.boolAttrGet)),
          resultsTypes = Some(Seq(ft.getBoolean))
        )
    block.appendOwnedOperation(op)
    op.getResult(0)

  private def emitPropAssign(
    block: Block,
    dst:   Value,
    src:   Value,
    loc:   Location
  )(
    using Arena,
    Context
  ): Unit =
    val op = summon[OperationApi].operationCreate(
      name = "firrtl.propassign",
      location = loc,
      operands = Seq(dst, src)
    )
    block.appendOwnedOperation(op)

  /** Emits a parameterized `firrtl.class @<className>(in in_<f>, ..., out <f>, ...)` forwarding each input to output.
    */
  private def emitRecordClass(
    circuitBody: Block,
    className:   String,
    schema:      Seq[(String, PropFieldKind)],
    loc:         Location
  )(
    using Arena,
    Context
  ): Type =
    val na   = summon[NamedAttributeApi]
    val ce   = summon[FirrtlClassElementApi]
    val ft   = summon[FirrtlTypeApi]
    val ins  = schema.map { case (n, k) => (s"in_$n", FirrtlDirection.In, propType(k)) }
    val outs = schema.map { case (n, k) => (n, FirrtlDirection.Out, propType(k)) }
    val all  = ins ++ outs

    val clsOp = summon[OperationApi].operationCreate(
      name = "firrtl.class",
      location = loc,
      regionBlockTypeLocations = Seq(Seq((all.map(_._3), Seq.fill(all.size)(loc)))),
      namedAttributes = Seq(
        na.namedAttributeGet("sym_name".identifierGet, className.stringAttrGet),
        na.namedAttributeGet("portNames".identifierGet, all.map(_._1.stringAttrGet).arrayAttrGet),
        na.namedAttributeGet("portTypes".identifierGet, all.map(_._3.typeAttrGet).arrayAttrGet),
        na.namedAttributeGet("portDirections".identifierGet, all.map(_._2).attrGetPortDirs),
        na.namedAttributeGet("portLocations".identifierGet, Seq.fill(all.size)(loc.getAttribute).arrayAttrGet),
        na.namedAttributeGet("portAnnotations".identifierGet, Seq.fill(all.size)(Seq.empty.arrayAttrGet).arrayAttrGet),
        na.namedAttributeGet("domainInfo".identifierGet, Seq.fill(all.size)(Seq.empty.arrayAttrGet).arrayAttrGet),
        na.namedAttributeGet("portSymbols".identifierGet, Seq.empty.arrayAttrGet)
      )
    )
    val body  = clsOp.getFirstRegion.getFirstBlock
    val n     = schema.size
    for i <- 0 until n do emitPropAssign(body, body.getArgument((n + i).toLong), body.getArgument(i.toLong), loc)
    circuitBody.appendOwnedOperation(clsOp)

    val elems = all.map { case (nm, dir, tpe) => ce.createFirrtlClassElement(nm, dir, tpe) }
    ft.getClassTpe(className, elems)

  /** Emits a `firrtl.list.create` of instantiated `firrtl.object`s for `records` inside `rootBody`. */
  private def emitRecordList(
    rootBody:  Block,
    prefix:    String,
    classType: Type,
    schema:    Seq[(String, PropFieldKind)],
    records:   Seq[Seq[PropValue]],
    loc:       Location
  )(
    using Arena,
    Context
  ): Value =
    val na       = summon[NamedAttributeApi]
    val ft       = summon[FirrtlTypeApi]
    val listType = ft.getList(classType)
    val objs     = records.zipWithIndex.map { case (vals, rIdx) =>
      val objOp = summon[OperationApi].operationCreate(
        name = "firrtl.object",
        location = loc,
        namedAttributes = Seq(na.namedAttributeGet("name".identifierGet, s"${prefix}_$rIdx".stringAttrGet)),
        resultsTypes = Some(Seq(classType))
      )
      rootBody.appendOwnedOperation(objOp)
      val objV  = objOp.getResult(0)
      for ((_, kind), fIdx) <- schema.zipWithIndex do
        val sfOp = summon[OperationApi].operationCreate(
          name = "firrtl.object.subfield",
          location = loc,
          operands = Seq(objV),
          namedAttributes =
            Seq(na.namedAttributeGet("index".identifierGet, fIdx.toLong.integerAttrGet(32.integerTypeGet))),
          resultsTypes = Some(Seq(propType(kind)))
        )
        rootBody.appendOwnedOperation(sfOp)
        val cVal = emitPropConstant(rootBody, vals(fIdx), loc)
        emitPropAssign(rootBody, sfOp.getResult(0), cVal, loc)
      objV
    }
    val listOp   = summon[OperationApi].operationCreate(
      name = "firrtl.list.create",
      location = loc,
      operands = objs,
      resultsTypes = Some(Seq(listType))
    )
    rootBody.appendOwnedOperation(listOp)
    listOp.getResult(0)

  /** Materializes the complete FAME FIRRTL OM class hierarchy inside `circuit`. */
  def materializeFirrtlClasses(
    circuit:  Operation,
    snapshot: FameOmSnapshot
  )(
    using Arena,
    Context
  ): Unit =
    val cBody = circuit.getFirstRegion.getFirstBlock
    val loc   = FirrtlIrUtils.unknownLoc

    // Remove previously materialized FAME OM classes before rebuilding cleanly
    val toRemove = mutable.ArrayBuffer.empty[Operation]
    var cur      = cBody.getFirstOperation
    while !cur.isNull do
      val next = cur.getNextInBlock
      if cur.getName.str == "firrtl.class" then
        val sym = cur.getInherentAttributeByName("sym_name")
        if !sym.isNull && sym.isString && managedClassNames.contains(sym.stringAttrGetValue) then toRemove += cur
      cur = next
    toRemove.foreach { op =>
      op.removeFromParent()
      op.destroy()
    }

    val clkSchema   = Seq(
      "name"         -> PropFieldKind.Str,
      "freqRatioNum" -> PropFieldKind.IntVal,
      "freqRatioDen" -> PropFieldKind.IntVal,
      "mfmr"         -> PropFieldKind.IntVal
    )
    val rstSchema   =
      Seq("moduleName" -> PropFieldKind.Str, "portPath" -> PropFieldKind.Str, "originalKind" -> PropFieldKind.Str)
    val brgSchema   = Seq(
      "name"         -> PropFieldKind.Str,
      "protocolKind" -> PropFieldKind.Str,
      "direction"    -> PropFieldKind.Str,
      "clockDomain"  -> PropFieldKind.Str,
      "flitWidth"    -> PropFieldKind.IntVal,
      "tokenCount"   -> PropFieldKind.IntVal,
      "isTelemetry"  -> PropFieldKind.BoolVal,
      "paramsJson"   -> PropFieldKind.Str
    )
    val ltlSchema   = Seq(
      "id"           -> PropFieldKind.IntVal,
      "moduleName"   -> PropFieldKind.Str,
      "instancePath" -> PropFieldKind.Str,
      "label"        -> PropFieldKind.Str,
      "clockDomain"  -> PropFieldKind.Str,
      "opSummary"    -> PropFieldKind.Str,
      "kind"         -> PropFieldKind.Str
    )
    val evtSchema   = Seq(
      "id"           -> PropFieldKind.IntVal,
      "kind"         -> PropFieldKind.Str,
      "moduleName"   -> PropFieldKind.Str,
      "instancePath" -> PropFieldKind.Str,
      "label"        -> PropFieldKind.Str,
      "message"      -> PropFieldKind.Str,
      "clockDomain"  -> PropFieldKind.Str
    )
    val prtSchema   = Seq(
      "id"            -> PropFieldKind.IntVal,
      "moduleName"    -> PropFieldKind.Str,
      "instancePath"  -> PropFieldKind.Str,
      "name"          -> PropFieldKind.Str,
      "formatString"  -> PropFieldKind.Str,
      "argWidthsJson" -> PropFieldKind.Str,
      "clockDomain"   -> PropFieldKind.Str
    )
    val slotSchema  = Seq(
      "slotName"    -> PropFieldKind.Str,
      "clockDomain" -> PropFieldKind.Str,
      "flitWidth"   -> PropFieldKind.IntVal,
      "codecOption" -> PropFieldKind.Str,
      "eventCount"  -> PropFieldKind.IntVal,
      "printCount"  -> PropFieldKind.IntVal
    )
    val chSchema    = Seq(
      "name"        -> PropFieldKind.Str,
      "direction"   -> PropFieldKind.Str,
      "kind"        -> PropFieldKind.Str,
      "clockDomain" -> PropFieldKind.Str,
      "portsJson"   -> PropFieldKind.Str
    )
    val xdcSchema   =
      Seq("clockDomain" -> PropFieldKind.Str, "mfmr" -> PropFieldKind.IntVal, "constraint" -> PropFieldKind.Str)
    val stateSchema = Seq(
      "id"           -> PropFieldKind.IntVal,
      "kind"         -> PropFieldKind.Str,
      "moduleName"   -> PropFieldKind.Str,
      "instancePath" -> PropFieldKind.Str,
      "signalName"   -> PropFieldKind.Str,
      "width"        -> PropFieldKind.IntVal,
      "clockDomain"  -> PropFieldKind.Str,
      "dontTouch"    -> PropFieldKind.BoolVal
    )
    val memSchema   = Seq(
      "id"            -> PropFieldKind.IntVal,
      "moduleName"    -> PropFieldKind.Str,
      "instancePath"  -> PropFieldKind.Str,
      "memName"       -> PropFieldKind.Str,
      "depth"         -> PropFieldKind.IntVal,
      "width"         -> PropFieldKind.IntVal,
      "chunkBits"     -> PropFieldKind.IntVal,
      "wordsPerEntry" -> PropFieldKind.IntVal,
      "readLatency"   -> PropFieldKind.IntVal,
      "clockDomain"   -> PropFieldKind.Str
    )

    val clkTpe   = emitRecordClass(cBody, ClockDomainClassName, clkSchema, loc)
    val rstTpe   = emitRecordClass(cBody, CoercedResetClassName, rstSchema, loc)
    val brgTpe   = emitRecordClass(cBody, BridgeClassName, brgSchema, loc)
    val ltlTpe   = emitRecordClass(cBody, LtlMonitorClassName, ltlSchema, loc)
    val evtTpe   = emitRecordClass(cBody, EventClassName, evtSchema, loc)
    val prtTpe   = emitRecordClass(cBody, PrintClassName, prtSchema, loc)
    val slotTpe  = emitRecordClass(cBody, TelemetrySlotClassName, slotSchema, loc)
    val chTpe    = emitRecordClass(cBody, ChannelClassName, chSchema, loc)
    val xdcTpe   = emitRecordClass(cBody, XdcClassName, xdcSchema, loc)
    val stateTpe = emitRecordClass(cBody, StateElementClassName, stateSchema, loc)
    val memTpe   = emitRecordClass(cBody, MemDrainClassName, memSchema, loc)

    val ft       = summon[FirrtlTypeApi]
    val na       = summon[NamedAttributeApi]
    val rootOuts = Seq(
      ("topName", ft.getString),
      ("dutName", ft.getString),
      ("clockDomains", ft.getList(clkTpe)),
      ("coercedResets", ft.getList(rstTpe)),
      ("bridges", ft.getList(brgTpe)),
      ("ltlMonitors", ft.getList(ltlTpe)),
      ("events", ft.getList(evtTpe)),
      ("prints", ft.getList(prtTpe)),
      ("telemetrySlots", ft.getList(slotTpe)),
      ("channels", ft.getList(chTpe)),
      ("xdcs", ft.getList(xdcTpe)),
      ("stateElements", ft.getList(stateTpe)),
      ("memDrains", ft.getList(memTpe))
    )

    val rootCls = summon[OperationApi].operationCreate(
      name = "firrtl.class",
      location = loc,
      regionBlockTypeLocations = Seq(Seq((rootOuts.map(_._2), Seq.fill(rootOuts.size)(loc)))),
      namedAttributes = Seq(
        na.namedAttributeGet("sym_name".identifierGet, RootClassName.stringAttrGet),
        na.namedAttributeGet("portNames".identifierGet, rootOuts.map(_._1.stringAttrGet).arrayAttrGet),
        na.namedAttributeGet("portTypes".identifierGet, rootOuts.map(_._2.typeAttrGet).arrayAttrGet),
        na.namedAttributeGet(
          "portDirections".identifierGet,
          Seq.fill(rootOuts.size)(FirrtlDirection.Out).attrGetPortDirs
        ),
        na.namedAttributeGet("portLocations".identifierGet, Seq.fill(rootOuts.size)(loc.getAttribute).arrayAttrGet),
        na.namedAttributeGet(
          "portAnnotations".identifierGet,
          Seq.fill(rootOuts.size)(Seq.empty.arrayAttrGet).arrayAttrGet
        ),
        na.namedAttributeGet("domainInfo".identifierGet, Seq.fill(rootOuts.size)(Seq.empty.arrayAttrGet).arrayAttrGet),
        na.namedAttributeGet("portSymbols".identifierGet, Seq.empty.arrayAttrGet)
      )
    )
    val rBody   = rootCls.getFirstRegion.getFirstBlock
    emitPropAssign(rBody, rBody.getArgument(0), emitPropConstant(rBody, StrProp(snapshot.topName), loc), loc)
    emitPropAssign(rBody, rBody.getArgument(1), emitPropConstant(rBody, StrProp(snapshot.dutName), loc), loc)
    emitPropAssign(
      rBody,
      rBody.getArgument(2),
      emitRecordList(
        rBody,
        "clk",
        clkTpe,
        clkSchema,
        snapshot.clockDomains.map(c =>
          Seq(StrProp(c.name), IntProp(c.freqRatioNum), IntProp(c.freqRatioDen), IntProp(c.mfmr))
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(3),
      emitRecordList(
        rBody,
        "rst",
        rstTpe,
        rstSchema,
        snapshot.coercedResets.map(r => Seq(StrProp(r.moduleName), StrProp(r.portPath), StrProp(r.originalKind))),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(4),
      emitRecordList(
        rBody,
        "brg",
        brgTpe,
        brgSchema,
        snapshot.bridges.map(b =>
          Seq(
            StrProp(b.name),
            StrProp(b.protocolKind),
            StrProp(b.direction),
            StrProp(b.clockDomain),
            IntProp(b.flitWidth),
            IntProp(b.tokenCount),
            BoolProp(b.isTelemetry),
            StrProp(b.paramsJson)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(5),
      emitRecordList(
        rBody,
        "ltl",
        ltlTpe,
        ltlSchema,
        snapshot.ltlMonitors.map(m =>
          Seq(
            IntProp(m.id),
            StrProp(m.moduleName),
            StrProp(m.instancePath),
            StrProp(m.label),
            StrProp(m.clockDomain),
            StrProp(m.opSummary),
            StrProp(m.kind)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(6),
      emitRecordList(
        rBody,
        "evt",
        evtTpe,
        evtSchema,
        snapshot.events.map(e =>
          Seq(
            IntProp(e.id),
            StrProp(e.kind),
            StrProp(e.moduleName),
            StrProp(e.instancePath),
            StrProp(e.label),
            StrProp(e.message),
            StrProp(e.clockDomain)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(7),
      emitRecordList(
        rBody,
        "prt",
        prtTpe,
        prtSchema,
        snapshot.prints.map(p =>
          Seq(
            IntProp(p.id),
            StrProp(p.moduleName),
            StrProp(p.instancePath),
            StrProp(p.name),
            StrProp(p.formatString),
            StrProp(p.argWidthsJson),
            StrProp(p.clockDomain)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(8),
      emitRecordList(
        rBody,
        "slot",
        slotTpe,
        slotSchema,
        snapshot.telemetrySlots.map(s =>
          Seq(
            StrProp(s.slotName),
            StrProp(s.clockDomain),
            IntProp(s.flitWidth),
            StrProp(s.codecOption),
            IntProp(s.eventCount),
            IntProp(s.printCount)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(9),
      emitRecordList(
        rBody,
        "ch",
        chTpe,
        chSchema,
        snapshot.channels.map(c =>
          Seq(StrProp(c.name), StrProp(c.direction), StrProp(c.kind), StrProp(c.clockDomain), StrProp(c.portsJson))
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(10),
      emitRecordList(
        rBody,
        "xdc",
        xdcTpe,
        xdcSchema,
        snapshot.xdcs.map(x => Seq(StrProp(x.clockDomain), IntProp(x.mfmr), StrProp(x.constraint))),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(11),
      emitRecordList(
        rBody,
        "st",
        stateTpe,
        stateSchema,
        snapshot.stateElements.map(s =>
          Seq(
            IntProp(s.id),
            StrProp(s.kind),
            StrProp(s.moduleName),
            StrProp(s.instancePath),
            StrProp(s.signalName),
            IntProp(s.width),
            StrProp(s.clockDomain),
            BoolProp(s.dontTouch)
          )
        ),
        loc
      ),
      loc
    )
    emitPropAssign(
      rBody,
      rBody.getArgument(12),
      emitRecordList(
        rBody,
        "mem",
        memTpe,
        memSchema,
        snapshot.memDrains.map(m =>
          Seq(
            IntProp(m.id),
            StrProp(m.moduleName),
            StrProp(m.instancePath),
            StrProp(m.memName),
            IntProp(m.depth),
            IntProp(m.width),
            IntProp(m.chunkBits),
            IntProp(m.wordsPerEntry),
            IntProp(m.readLatency),
            StrProp(m.clockDomain)
          )
        ),
        loc
      ),
      loc
    )
    cBody.appendOwnedOperation(rootCls)

  /** Evaluates the lowered CIRCT `om.class @FameMetadata` directly from `loweredModule` via `omlib`. */
  def evaluate(
    loweredModule: MlirModule
  )(
    using Arena,
    Context
  ): FameOmSnapshot =
    val evalApi   = summon[EvaluatorApi]
    val evaluator = evalApi.evaluatorNew(loweredModule)
    val rootVal   = evaluator.instantiate(RootClassName, evalApi.basePathGetEmpty)
    if rootVal.isNull then
      throw new IllegalStateException(
        s"FameOm.evaluate: failed to instantiate OM class '@$RootClassName' (ensure firtool finalizeIR has run)"
      )
    val rootObj   = rootVal.toScala.obj

    def listObjs(field: String): Vector[mutable.LinkedHashMap[String, OMValue]] =
      rootObj(field).list.toVector.map(_.obj)

    FameOmSnapshot(
      topName = rootObj("topName").str,
      dutName = rootObj("dutName").str,
      clockDomains = listObjs("clockDomains").map(m =>
        FameClockDomainRecord(
          m("name").str,
          m("freqRatioNum").int.toInt,
          m("freqRatioDen").int.toInt,
          m("mfmr").int.toInt
        )
      ),
      coercedResets = listObjs("coercedResets").map(m =>
        FameCoercedResetRecord(m("moduleName").str, m("portPath").str, m("originalKind").str)
      ),
      bridges = listObjs("bridges").map(m =>
        FameBridgeRecord(
          name = m("name").str,
          protocolKind = m("protocolKind").str,
          direction = m("direction").str,
          clockDomain = m("clockDomain").str,
          flitWidth = m("flitWidth").int.toInt,
          tokenCount = m("tokenCount").int.toInt,
          isTelemetry = m("isTelemetry").bool,
          paramsJson = m("paramsJson").str
        )
      ),
      ltlMonitors = listObjs("ltlMonitors").map(m =>
        FameLtlMonitorRecord(
          id = m("id").int.toInt,
          moduleName = m("moduleName").str,
          instancePath = m("instancePath").str,
          label = m("label").str,
          clockDomain = m("clockDomain").str,
          opSummary = m("opSummary").str,
          kind = m("kind").str
        )
      ),
      events = listObjs("events").map(m =>
        FameEventRecord(
          id = m("id").int.toInt,
          kind = m("kind").str,
          moduleName = m("moduleName").str,
          instancePath = m("instancePath").str,
          label = m("label").str,
          message = m("message").str,
          clockDomain = m("clockDomain").str
        )
      ),
      prints = listObjs("prints").map(m =>
        FamePrintRecord(
          id = m("id").int.toInt,
          moduleName = m("moduleName").str,
          instancePath = m("instancePath").str,
          name = m("name").str,
          formatString = m("formatString").str,
          argWidthsJson = m("argWidthsJson").str,
          clockDomain = m("clockDomain").str
        )
      ),
      telemetrySlots = listObjs("telemetrySlots").map(m =>
        FameTelemetrySlotRecord(
          slotName = m("slotName").str,
          clockDomain = m("clockDomain").str,
          flitWidth = m("flitWidth").int.toInt,
          codecOption = m("codecOption").str,
          eventCount = m("eventCount").int.toInt,
          printCount = m("printCount").int.toInt
        )
      ),
      channels = listObjs("channels").map(m =>
        FameChannelRecord(
          name = m("name").str,
          direction = m("direction").str,
          kind = m("kind").str,
          clockDomain = m("clockDomain").str,
          portsJson = m("portsJson").str
        )
      ),
      xdcs = listObjs("xdcs").map(m => FameXdcRecord(m("clockDomain").str, m("mfmr").int.toInt, m("constraint").str)),
      stateElements = listObjs("stateElements").map(m =>
        FameStateElementRecord(
          id = m("id").int.toInt,
          kind = m("kind").str,
          moduleName = m("moduleName").str,
          instancePath = m("instancePath").str,
          signalName = m("signalName").str,
          width = m("width").int.toInt,
          clockDomain = m("clockDomain").str,
          dontTouch = m("dontTouch").bool
        )
      ),
      memDrains = listObjs("memDrains").map(m =>
        FameMemDrainRecord(
          id = m("id").int.toInt,
          moduleName = m("moduleName").str,
          instancePath = m("instancePath").str,
          memName = m("memName").str,
          depth = m("depth").int.toInt,
          width = m("width").int.toInt,
          chunkBits = m("chunkBits").int.toInt,
          wordsPerEntry = m("wordsPerEntry").int.toInt,
          readLatency = m("readLatency").int.toInt,
          clockDomain = m("clockDomain").str
        )
      )
    )
end FameOm
