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
  slotName:         String,
  clockDomain:      String,
  flitWidth:        Int,
  codecOption:      String,
  eventCount:       Int,
  printCount:       Int,
  printIdWidth:     Int = 0,
  printMultiBeat:   Boolean = false,
  printHeadArgBits: Int = 0,
  printContArgBits: Int = 0)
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
  val AttrTargetMod:         String = "fame.target_mod"
  val AttrManagedOm:         String = "fame.managed_om"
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

  /** Validates that a string contains no NUL (`\u0000`) bytes before passing to `mlirStringRefCreateFromCString`. */
  private def safeStringAttr(
    s:    String,
    what: String
  )(
    using Arena,
    Context
  ): org.llvm.mlir.scalalib.capi.ir.Attribute =
    if s.indexOf('\u0000') >= 0 then
      throw new IllegalArgumentException(
        s"FameOm: string value for '$what' contains embedded NUL (\\u0000), which MLIR C-string attributes cannot represent losslessly"
      )
    s.stringAttrGet

  private val expectedClassPorts: Map[String, Vector[String]] = Map(
    RootClassName          -> Vector(
      "topName",
      "dutName",
      "clockDomains",
      "coercedResets",
      "bridges",
      "ltlMonitors",
      "events",
      "prints",
      "telemetrySlots",
      "channels",
      "xdcs",
      "stateElements",
      "memDrains"
    ),
    ClockDomainClassName   -> Vector(
      "in_name",
      "in_freqRatioNum",
      "in_freqRatioDen",
      "in_mfmr",
      "name",
      "freqRatioNum",
      "freqRatioDen",
      "mfmr"
    ),
    CoercedResetClassName  -> Vector(
      "in_moduleName",
      "in_portPath",
      "in_originalKind",
      "moduleName",
      "portPath",
      "originalKind"
    ),
    BridgeClassName        -> Vector(
      "in_name",
      "in_protocolKind",
      "in_direction",
      "in_clockDomain",
      "in_flitWidth",
      "in_tokenCount",
      "in_isTelemetry",
      "in_paramsJson",
      "name",
      "protocolKind",
      "direction",
      "clockDomain",
      "flitWidth",
      "tokenCount",
      "isTelemetry",
      "paramsJson"
    ),
    LtlMonitorClassName    -> Vector(
      "in_id",
      "in_moduleName",
      "in_instancePath",
      "in_label",
      "in_clockDomain",
      "in_opSummary",
      "in_kind",
      "id",
      "moduleName",
      "instancePath",
      "label",
      "clockDomain",
      "opSummary",
      "kind"
    ),
    EventClassName         -> Vector(
      "in_id",
      "in_kind",
      "in_moduleName",
      "in_instancePath",
      "in_label",
      "in_message",
      "in_clockDomain",
      "id",
      "kind",
      "moduleName",
      "instancePath",
      "label",
      "message",
      "clockDomain"
    ),
    PrintClassName         -> Vector(
      "in_id",
      "in_moduleName",
      "in_instancePath",
      "in_name",
      "in_formatString",
      "in_argWidthsJson",
      "in_clockDomain",
      "id",
      "moduleName",
      "instancePath",
      "name",
      "formatString",
      "argWidthsJson",
      "clockDomain"
    ),
    TelemetrySlotClassName -> Vector(
      "in_slotName",
      "in_clockDomain",
      "in_flitWidth",
      "in_codecOption",
      "in_eventCount",
      "in_printCount",
      "in_printIdWidth",
      "in_printMultiBeat",
      "in_printHeadArgBits",
      "in_printContArgBits",
      "slotName",
      "clockDomain",
      "flitWidth",
      "codecOption",
      "eventCount",
      "printCount",
      "printIdWidth",
      "printMultiBeat",
      "printHeadArgBits",
      "printContArgBits"
    ),
    ChannelClassName       -> Vector(
      "in_name",
      "in_direction",
      "in_kind",
      "in_clockDomain",
      "in_portsJson",
      "name",
      "direction",
      "kind",
      "clockDomain",
      "portsJson"
    ),
    XdcClassName           -> Vector("in_clockDomain", "in_mfmr", "in_constraint", "clockDomain", "mfmr", "constraint"),
    StateElementClassName  -> Vector(
      "in_id",
      "in_kind",
      "in_moduleName",
      "in_instancePath",
      "in_signalName",
      "in_width",
      "in_clockDomain",
      "in_dontTouch",
      "id",
      "kind",
      "moduleName",
      "instancePath",
      "signalName",
      "width",
      "clockDomain",
      "dontTouch"
    ),
    MemDrainClassName      -> Vector(
      "in_id",
      "in_moduleName",
      "in_instancePath",
      "in_memName",
      "in_depth",
      "in_width",
      "in_chunkBits",
      "in_wordsPerEntry",
      "in_readLatency",
      "in_clockDomain",
      "id",
      "moduleName",
      "instancePath",
      "memName",
      "depth",
      "width",
      "chunkBits",
      "wordsPerEntry",
      "readLatency",
      "clockDomain"
    )
  )

  private def isFameManagedClass(
    clsOp:   Operation,
    symName: String
  )(
    using Arena
  ): Boolean =
    val mark = clsOp.getDiscardableAttributeByName(AttrManagedOm)
    if !mark.isNull && mark.isBool && mark.boolAttrGetValue then true
    else
      // If discardable attributes were stripped by an external pass, verify exact FAME OM port signature
      expectedClassPorts.get(symName).exists { wantPorts =>
        val actualPorts =
          FirrtlIrUtils.readArrayElements(clsOp.getInherentAttributeByName("portNames")).map(_.stringAttrGetValue)
        actualPorts == wantPorts
      }

  /** Reconstructs [[FameOmSnapshot]] directly from `firrtl.class @FameMetadata` IR (survives discardable-attr
    * stripping).
    */
  private def readFromFirrtlClass(
    circuit: Operation
  )(
    using Arena
  ): Option[FameOmSnapshot] =
    val cBody   = circuit.getFirstRegion.getFirstBlock
    val rootOpt = FirrtlIrUtils.opsIn(cBody).find { op =>
      op.getName.str == "firrtl.class" && {
        val sym = op.getInherentAttributeByName("sym_name")
        !sym.isNull && sym.isString && sym.stringAttrGetValue == RootClassName && isFameManagedClass(op, RootClassName)
      }
    }
    rootOpt.map { rootCls =>
      val rBody = rootCls.getFirstRegion.getFirstBlock
      val portNms =
        FirrtlIrUtils.readArrayElements(rootCls.getInherentAttributeByName("portNames")).map(_.stringAttrGetValue)
      def vKey(v: Value): Long = org.llvm.mlir.MlirValue.ptr(v.segment).address

      val argByPtr = portNms.zipWithIndex.map { case (nm, idx) => vKey(rBody.getArgument(idx.toLong)) -> nm }.toMap
      val ops      = FirrtlIrUtils.opsIn(rBody)
      val defByPtr = ops.collect { case op if op.getNumResults > 0 => vKey(op.getResult(0)) -> op }.toMap

      def evalConst(v: Value): PropValue =
        defByPtr.get(vKey(v)) match
          case Some(op) if op.getName.str == "firrtl.string"  =>
            StrProp(op.getInherentAttributeByName("value").stringAttrGetValue)
          case Some(op) if op.getName.str == "firrtl.integer" =>
            IntProp(op.getInherentAttributeByName("value").integerAttrGetValueSInt)
          case Some(op) if op.getName.str == "firrtl.bool"    =>
            BoolProp(op.getInherentAttributeByName("value").boolAttrGetValue)
          case other                                          =>
            throw new IllegalStateException(
              s"FameOm.readFromFirrtlClass: unexpected property producer ${other.map(_.getName.str)}"
            )

      // Collect per-object field assignments: objPtr -> Map(fieldIdx -> PropValue)
      val objFields = mutable.HashMap.empty[Long, mutable.HashMap[Int, PropValue]]
      val rootVals  = mutable.HashMap.empty[String, Value]
      for op <- ops if op.getName.str == "firrtl.propassign" && op.getNumOperands >= 2 do
        val dst = op.getOperand(0)
        val src = op.getOperand(1)
        argByPtr.get(vKey(dst)) match
          case Some(portName) => rootVals(portName) = src
          case None           =>
            defByPtr.get(vKey(dst)).foreach { sfOp =>
              if sfOp.getName.str == "firrtl.object.subfield" && sfOp.getNumOperands >= 1 then
                val objPtr = vKey(sfOp.getOperand(0))
                val fIdx   = sfOp.getInherentAttributeByName("index").integerAttrGetValueInt.toInt
                objFields.getOrElseUpdate(objPtr, mutable.HashMap.empty)(fIdx) = evalConst(src)
            }

      def getStr(p:  PropValue): String  = p.asInstanceOf[StrProp].v
      def getInt(p:  PropValue): Int     = p.asInstanceOf[IntProp].v.toInt
      def getBool(p: PropValue): Boolean = p.asInstanceOf[BoolProp].v

      def decodeList[A](portName: String)(f: Map[Int, PropValue] => A): Vector[A] =
        rootVals.get(portName).flatMap(v => defByPtr.get(vKey(v))) match
          case Some(listOp) if listOp.getName.str == "firrtl.list.create" =>
            Vector.tabulate(listOp.getNumOperands.toInt) { i =>
              val objPtr = vKey(listOp.getOperand(i.toLong))
              f(objFields.getOrElse(objPtr, mutable.HashMap.empty).toMap)
            }
          case _                                                          => Vector.empty

      FameOmSnapshot(
        topName = rootVals.get("topName").map(v => getStr(evalConst(v))).getOrElse(""),
        dutName = rootVals.get("dutName").map(v => getStr(evalConst(v))).getOrElse(""),
        clockDomains = decodeList("clockDomains")(m =>
          FameClockDomainRecord(getStr(m(0)), getInt(m(1)), getInt(m(2)), getInt(m(3)))
        ),
        coercedResets =
          decodeList("coercedResets")(m => FameCoercedResetRecord(getStr(m(0)), getStr(m(1)), getStr(m(2)))),
        bridges = decodeList("bridges")(m =>
          FameBridgeRecord(
            name = getStr(m(0)),
            protocolKind = getStr(m(1)),
            direction = getStr(m(2)),
            clockDomain = getStr(m(3)),
            flitWidth = getInt(m(4)),
            tokenCount = getInt(m(5)),
            isTelemetry = getBool(m(6)),
            paramsJson = getStr(m(7))
          )
        ),
        ltlMonitors = decodeList("ltlMonitors")(m =>
          FameLtlMonitorRecord(
            id = getInt(m(0)),
            moduleName = getStr(m(1)),
            instancePath = getStr(m(2)),
            label = getStr(m(3)),
            clockDomain = getStr(m(4)),
            opSummary = getStr(m(5)),
            kind = getStr(m(6))
          )
        ),
        events = decodeList("events")(m =>
          FameEventRecord(
            id = getInt(m(0)),
            kind = getStr(m(1)),
            moduleName = getStr(m(2)),
            instancePath = getStr(m(3)),
            label = getStr(m(4)),
            message = getStr(m(5)),
            clockDomain = getStr(m(6))
          )
        ),
        prints = decodeList("prints")(m =>
          FamePrintRecord(
            id = getInt(m(0)),
            moduleName = getStr(m(1)),
            instancePath = getStr(m(2)),
            name = getStr(m(3)),
            formatString = getStr(m(4)),
            argWidthsJson = getStr(m(5)),
            clockDomain = getStr(m(6))
          )
        ),
        telemetrySlots = decodeList("telemetrySlots")(m =>
          FameTelemetrySlotRecord(
            slotName = getStr(m(0)),
            clockDomain = getStr(m(1)),
            flitWidth = getInt(m(2)),
            codecOption = getStr(m(3)),
            eventCount = getInt(m(4)),
            printCount = getInt(m(5)),
            printIdWidth = m.get(6).map(getInt).getOrElse(0),
            printMultiBeat = m.get(7).exists(getBool),
            printHeadArgBits = m.get(8).map(getInt).getOrElse(0),
            printContArgBits = m.get(9).map(getInt).getOrElse(0)
          )
        ),
        channels = decodeList("channels")(m =>
          FameChannelRecord(
            name = getStr(m(0)),
            direction = getStr(m(1)),
            kind = getStr(m(2)),
            clockDomain = getStr(m(3)),
            portsJson = getStr(m(4))
          )
        ),
        xdcs = decodeList("xdcs")(m => FameXdcRecord(getStr(m(0)), getInt(m(1)), getStr(m(2)))),
        stateElements = decodeList("stateElements")(m =>
          FameStateElementRecord(
            id = getInt(m(0)),
            kind = getStr(m(1)),
            moduleName = getStr(m(2)),
            instancePath = getStr(m(3)),
            signalName = getStr(m(4)),
            width = getInt(m(5)),
            clockDomain = getStr(m(6)),
            dontTouch = getBool(m(7))
          )
        ),
        memDrains = decodeList("memDrains")(m =>
          FameMemDrainRecord(
            id = getInt(m(0)),
            moduleName = getStr(m(1)),
            instancePath = getStr(m(2)),
            memName = getStr(m(3)),
            depth = getInt(m(4)),
            width = getInt(m(5)),
            chunkBits = getInt(m(6)),
            wordsPerEntry = getInt(m(7)),
            readLatency = getInt(m(8)),
            clockDomain = getStr(m(9))
          )
        )
      )
    }

  /** Validates every string field in `snapshot` for NUL (`\u0000`) bytes BEFORE any IR mutation occurs. */
  private def validateSnapshotStrings(snapshot: FameOmSnapshot): Unit =
    def check(s: String, field: String): Unit =
      require(!s.contains('\u0000'), s"FameOm: string for '$field' contains an illegal NUL (\\u0000) byte")
    check(snapshot.topName, "topName")
    check(snapshot.dutName, "dutName")
    snapshot.clockDomains.foreach(r => check(r.name, "clockDomains.name"))
    snapshot.coercedResets.foreach { r =>
      check(r.moduleName, "coercedResets.moduleName")
      check(r.portPath, "coercedResets.portPath")
      check(r.originalKind, "coercedResets.originalKind")
    }
    snapshot.bridges.foreach { r =>
      check(r.name, "bridges.name")
      check(r.protocolKind, "bridges.protocolKind")
      check(r.direction, "bridges.direction")
      check(r.clockDomain, "bridges.clockDomain")
      check(r.paramsJson, "bridges.paramsJson")
    }
    snapshot.ltlMonitors.foreach { r =>
      check(r.moduleName, "ltlMonitors.moduleName")
      check(r.instancePath, "ltlMonitors.instancePath")
      check(r.label, "ltlMonitors.label")
      check(r.clockDomain, "ltlMonitors.clockDomain")
      check(r.opSummary, "ltlMonitors.opSummary")
      check(r.kind, "ltlMonitors.kind")
    }
    snapshot.events.foreach { r =>
      check(r.kind, "events.kind")
      check(r.moduleName, "events.moduleName")
      check(r.instancePath, "events.instancePath")
      check(r.label, "events.label")
      check(r.message, "events.message")
      check(r.clockDomain, "events.clockDomain")
    }
    snapshot.prints.foreach { r =>
      check(r.moduleName, "prints.moduleName")
      check(r.instancePath, "prints.instancePath")
      check(r.name, "prints.name")
      check(r.formatString, "prints.formatString")
      check(r.argWidthsJson, "prints.argWidthsJson")
      check(r.clockDomain, "prints.clockDomain")
    }
    snapshot.telemetrySlots.foreach { r =>
      check(r.slotName, "telemetrySlots.slotName")
      check(r.clockDomain, "telemetrySlots.clockDomain")
      check(r.codecOption, "telemetrySlots.codecOption")
    }
    snapshot.channels.foreach { r =>
      check(r.name, "channels.name")
      check(r.direction, "channels.direction")
      check(r.kind, "channels.kind")
      check(r.clockDomain, "channels.clockDomain")
      check(r.portsJson, "channels.portsJson")
    }
    snapshot.xdcs.foreach { r =>
      check(r.clockDomain, "xdcs.clockDomain")
      check(r.constraint, "xdcs.constraint")
    }
    snapshot.stateElements.foreach { r =>
      check(r.kind, "stateElements.kind")
      check(r.moduleName, "stateElements.moduleName")
      check(r.instancePath, "stateElements.instancePath")
      check(r.signalName, "stateElements.signalName")
      check(r.clockDomain, "stateElements.clockDomain")
    }
    snapshot.memDrains.foreach { r =>
      check(r.moduleName, "memDrains.moduleName")
      check(r.instancePath, "memDrains.instancePath")
      check(r.memName, "memDrains.memName")
      check(r.clockDomain, "memDrains.clockDomain")
    }

  /** Reads the current FAME OM snapshot persisted on `circuit` (prefers native `firrtl.class @FameMetadata` IR as the
    * source of truth, falling back to discardable `fame.om_json` only if `@FameMetadata` is absent).
    */
  def readFromCircuit(
    circuit: Operation
  )(
    using Arena
  ): FameOmSnapshot =
    val attr = circuit.getDiscardableAttributeByName(AttrOmJson)
    val base = readFromFirrtlClass(circuit).getOrElse {
      if !attr.isNull && attr.isString then read[FameOmSnapshot](attr.stringAttrGetValue)
      else FameOmSnapshot()
    }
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
    // Zero-mutation preflight: validate every string field for NUL bytes BEFORE mutating attributes or classes.
    validateSnapshotStrings(snapshot)
    val jsonAttr = safeStringAttr(write(snapshot), AttrOmJson)
    val dutAttr  = if snapshot.dutName.nonEmpty then Some(safeStringAttr(snapshot.dutName, AttrDutName)) else None
    circuit.setDiscardableAttributeByName(AttrOmJson, jsonAttr)
    dutAttr.foreach(circuit.setDiscardableAttributeByName(AttrDutName, _))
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
          namedAttributes = Seq(na.namedAttributeGet("value".identifierGet, safeStringAttr(s, "firrtl.string"))),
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
    clsOp.setDiscardableAttributeByName(AttrManagedOm, true.boolAttrGet)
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

    // Remove previously materialized FAME-managed OM classes; refuse to overwrite unrelated user classes!
    val toRemove = mutable.ArrayBuffer.empty[Operation]
    var cur      = cBody.getFirstOperation
    while !cur.isNull do
      val next = cur.getNextInBlock
      if cur.getName.str == "firrtl.class" then
        val sym = cur.getInherentAttributeByName("sym_name")
        if !sym.isNull && sym.isString then
          val sName = sym.stringAttrGetValue
          if managedClassNames.contains(sName) then
            if isFameManagedClass(cur, sName) then toRemove += cur
            else
              throw new IllegalStateException(
                s"FameOm.materializeFirrtlClasses: pre-existing user firrtl.class '@$sName' collides with FAME OM schema (refusing to overwrite without FAME provenance)"
              )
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
      "slotName"         -> PropFieldKind.Str,
      "clockDomain"      -> PropFieldKind.Str,
      "flitWidth"        -> PropFieldKind.IntVal,
      "codecOption"      -> PropFieldKind.Str,
      "eventCount"       -> PropFieldKind.IntVal,
      "printCount"       -> PropFieldKind.IntVal,
      "printIdWidth"     -> PropFieldKind.IntVal,
      "printMultiBeat"   -> PropFieldKind.BoolVal,
      "printHeadArgBits" -> PropFieldKind.IntVal,
      "printContArgBits" -> PropFieldKind.IntVal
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
            IntProp(s.printCount),
            IntProp(s.printIdWidth),
            BoolProp(s.printMultiBeat),
            IntProp(s.printHeadArgBits),
            IntProp(s.printContArgBits)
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
    rootCls.setDiscardableAttributeByName(AttrManagedOm, true.boolAttrGet)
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
          printCount = m("printCount").int.toInt,
          printIdWidth = m.get("printIdWidth").map(_.int.toInt).getOrElse(0),
          printMultiBeat = m.get("printMultiBeat").exists(_.bool),
          printHeadArgBits = m.get("printHeadArgBits").map(_.int.toInt).getOrElse(0),
          printContArgBits = m.get("printContArgBits").map(_.int.toInt).getOrElse(0)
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
