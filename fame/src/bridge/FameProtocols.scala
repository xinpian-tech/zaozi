// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.bridge

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.fame.om.{FameBridgeRecord, FameClockDomainRecord, FameOm}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

import org.llvm.mlir.scalalib.capi.ir.{Context, Operation, given}
import upickle.default.{write, ReadWriter, Writer}

import java.lang.foreign.Arena

/** Typed Syntheke clock domain carrying FAME-1 multi-clock ratio and minimum FPGA multicycle ratio (`mfmr`). */
object FameClockDomain extends DomainKind("fame_clock"):
  final case class Properties(
    freqRatioNum: Int = 1,
    freqRatioDen: Int = 1,
    mfmr:         Int = 1)
      extends DomainProperties derives Writer

/** Typed Syntheke reset domain bound to its release clock domain (`disable iff` semantics). */
object FameResetDomain extends DomainKind("fame_reset"):
  final case class Properties(
    clock:      DomainRef[FameClockDomain.type],
    activeHigh: Boolean = true)
      extends DomainProperties derives Writer

  override def mapDomains(properties: Properties)(f: DomainMap): Properties =
    properties.copy(clock = f(properties.clock))

/** Syntheke clock carrier protocol (`outward` from clock source -> `inward` into DUT / Telemetry Slot). */
object FameClockProtocol extends Protocol:
  type Down = DomainRef[FameClockDomain.type]
  type Up   = Unit
  type Edge = DomainRef[FameClockDomain.type]

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge = down

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (f(down), up, f(edge))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("clock", ProtocolInterface.Clock)))

/** Syntheke reset carrier protocol (`outward` from reset source -> `inward` into DUT / Telemetry Slot). */
object FameResetProtocol extends Protocol:
  type Down = DomainRef[FameResetDomain.type]
  type Up   = Unit
  type Edge = DomainRef[FameResetDomain.type]

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge = down

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (f(down), up, f(edge))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("reset", ProtocolInterface.Reset)))

/** Endpoint parameters for a functional I/O Bridge speaking **Token + ReadyValid + Flit**.
  *
  * Every functional FPGA Bridge (DDR, PCIe, UART, HDMI, NoC) is modeled as an independent Syntheke Protocol built on
  * this unified Token/ReadyValid/Flit transport abstraction, cleanly separated from the dedicated Telemetry Slot.
  */
final case class FameTokenFlitEndpoint(
  protocolKind:  String,
  clock:         DomainRef[FameClockDomain.type],
  flitWidth:     Int,
  tokenCredits:  Int = 1,
  bidirectional: Boolean = true)
    derives Writer

final case class FameTokenFlitEdge(
  protocolKind:  String,
  clock:         DomainRef[FameClockDomain.type],
  flitWidth:     Int,
  tokenCredits:  Int,
  bidirectional: Boolean)
    derives Writer

/** Independent Syntheke Protocol for functional I/O Bridges (DDR / PCIe / UART / HDMI / NoC) using Token + ReadyValid
  * flow control and Flit payloads.
  *
  * Prefer `FameTokenFlitProtocol(kind)` so instances with the same `protocolKind` share reference identity (`eq`) as
  * required by `syntheke.Negotiator`.
  */
final class FameTokenFlitProtocol private[bridge] (val protocolKind: String) extends Protocol:
  type Down = FameTokenFlitEndpoint
  type Up   = FameTokenFlitEndpoint
  type Edge = FameTokenFlitEdge

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.protocolKind == protocolKind, s"source protocol kind '${down.protocolKind}' != '$protocolKind'")
    check(up.protocolKind == protocolKind, s"sink protocol kind '${up.protocolKind}' != '$protocolKind'")
    check(down.clock == up.clock, s"Bridge '$protocolKind' clock domain mismatch: ${down.clock} != ${up.clock}")
    check(
      down.flitWidth == up.flitWidth,
      s"Bridge '$protocolKind' flitWidth mismatch: ${down.flitWidth} != ${up.flitWidth}"
    )
    check(down.bidirectional == up.bidirectional, s"Bridge '$protocolKind' directionality mismatch")
    FameTokenFlitEdge(
      protocolKind = protocolKind,
      clock = down.clock,
      flitWidth = down.flitWidth,
      tokenCredits = math.min(down.tokenCredits, up.tokenCredits),
      bidirectional = down.bidirectional
    )

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (down.copy(clock = f(down.clock)), up.copy(clock = f(up.clock)), edge.copy(clock = f(edge.clock)))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    val txFields = Vector(
      ProtocolInterface.Field("txValid", ProtocolInterface.Bool, flipped = false),
      ProtocolInterface.Field("txReady", ProtocolInterface.Bool, flipped = true),
      ProtocolInterface.Field("txFlit", ProtocolInterface.UInt(edge.flitWidth), flipped = false),
      ProtocolInterface.Field("txToken", ProtocolInterface.Bool, flipped = true)
    )
    val rxFields =
      if edge.bidirectional then
        Vector(
          ProtocolInterface.Field("rxValid", ProtocolInterface.Bool, flipped = true),
          ProtocolInterface.Field("rxReady", ProtocolInterface.Bool, flipped = false),
          ProtocolInterface.Field("rxFlit", ProtocolInterface.UInt(edge.flitWidth), flipped = true),
          ProtocolInterface.Field("rxToken", ProtocolInterface.Bool, flipped = false)
        )
      else Vector.empty
    ProtocolInterface.Bundle(txFields ++ rxFields)

object FameTokenFlitProtocol:
  private val cache = new java.util.concurrent.ConcurrentHashMap[String, FameTokenFlitProtocol]()

  /** Returns the canonical singleton [[FameTokenFlitProtocol]] for `protocolKind` (reference-equal for `syntheke`). */
  def apply(protocolKind: String): FameTokenFlitProtocol =
    cache.computeIfAbsent(protocolKind, k => new FameTokenFlitProtocol(k))

/** Unidirectional Ready-Valid Flit Stream Syntheke Protocol matching [[FameFlitStreamBundle]] (`valid`, `ready`,
  * `flit`) on split-stream target-side bridges (`FameAxi4LiteMemBridge`, `FameUartBridge`).
  *
  * Cached per `protocolKind` so `FameFlitStreamProtocol(k) eq FameFlitStreamProtocol(k)` always holds in `syntheke`.
  */
final case class FameFlitStreamEndpoint(
  protocolKind: String,
  clock:        DomainRef[FameClockDomain.type],
  flitWidth:    Int)
    derives Writer

final case class FameFlitStreamEdge(
  protocolKind: String,
  clock:        DomainRef[FameClockDomain.type],
  flitWidth:    Int)
    derives Writer

final class FameFlitStreamProtocol private (val protocolKind: String) extends Protocol:
  type Down = FameFlitStreamEndpoint
  type Up   = FameFlitStreamEndpoint
  type Edge = FameFlitStreamEdge

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.protocolKind == protocolKind, s"source stream kind '${down.protocolKind}' != '$protocolKind'")
    check(up.protocolKind == protocolKind, s"sink stream kind '${up.protocolKind}' != '$protocolKind'")
    check(down.clock == up.clock, s"FlitStream '$protocolKind' clock domain mismatch: ${down.clock} != ${up.clock}")
    check(
      down.flitWidth == up.flitWidth,
      s"FlitStream '$protocolKind' flitWidth mismatch: ${down.flitWidth} != ${up.flitWidth}"
    )
    FameFlitStreamEdge(protocolKind, down.clock, down.flitWidth)

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (down.copy(clock = f(down.clock)), up.copy(clock = f(up.clock)), edge.copy(clock = f(edge.clock)))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(
      Vector(
        ProtocolInterface.Field("valid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("ready", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("flit", ProtocolInterface.UInt(edge.flitWidth), flipped = false)
      )
    )

object FameFlitStreamProtocol:
  private val cache = new java.util.concurrent.ConcurrentHashMap[String, FameFlitStreamProtocol]()

  def apply(protocolKind: String): FameFlitStreamProtocol =
    cache.computeIfAbsent(protocolKind, k => new FameFlitStreamProtocol(k))

/** Dedicated Syntheke Protocol for the auto-generated Telemetry Slot (`Assert` / `Cover` / `Print` / `LTL`).
  *
  * Strictly separated from functional I/O Bridges (DDR / PCIe / UART / HDMI / NoC), while sharing the exact same
  * fixed-width `Token + ReadyValid + Flit<W>` transport contract so MLIR passes can fill its internal probes and
  * hardware compressor without altering the negotiated Syntheke boundary.
  */
final case class FameTelemetryEndpoint(
  clock:     DomainRef[FameClockDomain.type],
  flitWidth: Int = 64)
    derives Writer

final case class FameTelemetryEdge(
  clock:     DomainRef[FameClockDomain.type],
  flitWidth: Int)
    derives Writer

object FameTelemetryProtocol extends Protocol:
  type Down = FameTelemetryEndpoint
  type Up   = FameTelemetryEndpoint
  type Edge = FameTelemetryEdge

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.clock == up.clock, s"Telemetry clock domain mismatch: ${down.clock} != ${up.clock}")
    check(down.flitWidth == up.flitWidth, s"Telemetry flitWidth mismatch: ${down.flitWidth} != ${up.flitWidth}")
    check(down.flitWidth >= 32, s"Telemetry flitWidth must be >= 32, got ${down.flitWidth}")
    FameTelemetryEdge(down.clock, down.flitWidth)

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (down.copy(clock = f(down.clock)), up.copy(clock = f(up.clock)), edge.copy(clock = f(edge.clock)))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(
      Vector(
        ProtocolInterface.Field("valid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("ready", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("flit", ProtocolInterface.UInt(edge.flitWidth), flipped = false),
        ProtocolInterface.Field("token", ProtocolInterface.Bool, flipped = true)
      )
    )

/** Dedicated Syntheke Protocol for Host-domain Freeze-Mode State Snapshot (`ICAPE3` + `FameMemDrain`).
  *
  * Strictly separated from functional I/O Bridges and target-clock Telemetry Slots: operates in `hostClock` domain
  * while `BUFGCE` holds DUT FFs frozen.
  */
final case class FameSnapshotEndpoint(
  flitWidth:   Int = 64,
  hasIcap:     Boolean = true,
  hasMemDrain: Boolean = true)
    derives Writer

final case class FameSnapshotEdge(
  flitWidth:   Int,
  hasIcap:     Boolean,
  hasMemDrain: Boolean)
    derives Writer

object FameSnapshotProtocol extends Protocol:
  type Down = FameSnapshotEndpoint
  type Up   = FameSnapshotEndpoint
  type Edge = FameSnapshotEdge

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.flitWidth == up.flitWidth, s"Snapshot flitWidth mismatch: ${down.flitWidth} != ${up.flitWidth}")
    check(down.flitWidth >= 32, s"Snapshot flitWidth must be >= 32, got ${down.flitWidth}")
    FameSnapshotEdge(
      flitWidth = down.flitWidth,
      hasIcap = down.hasIcap && up.hasIcap,
      hasMemDrain = down.hasMemDrain && up.hasMemDrain
    )

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(
      Vector(
        ProtocolInterface.Field("cmdValid", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("cmdReady", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("cmdFlit", ProtocolInterface.UInt(edge.flitWidth), flipped = true),
        ProtocolInterface.Field("respValid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("respReady", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("respFlit", ProtocolInterface.UInt(edge.flitWidth), flipped = false)
      )
    )

/** Single-field clock bundle matching [[FameClockProtocol]] for Syntheke `Elaborator` port verification. */
class FameClockBundle extends Bundle:
  val clock = Aligned(Clock())

/** Single-field reset bundle matching [[FameResetProtocol]] for Syntheke `Elaborator` port verification. */
class FameResetBundle extends Bundle:
  val reset = Aligned(Reset())

/** Syntheke target-side AXI4-Lite 32-bit protocol (`outward` from DUT master -> `inward` into
  * [[FameAxi4LiteMemBridgeSyntheke]]).
  */
final case class FameAxi4LiteEndpoint(clock: DomainRef[FameClockDomain.type]) derives Writer

object FameAxi4LiteProtocol extends Protocol:
  type Down = FameAxi4LiteEndpoint
  type Up   = FameAxi4LiteEndpoint
  type Edge = FameAxi4LiteEndpoint

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.clock == up.clock, s"AXI4-Lite clock domain mismatch: ${down.clock} != ${up.clock}")
    down

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (down.copy(clock = f(down.clock)), up.copy(clock = f(up.clock)), edge.copy(clock = f(edge.clock)))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(
      Vector(
        ProtocolInterface.Field("awValid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("awReady", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("awAddr", ProtocolInterface.UInt(32), flipped = false),
        ProtocolInterface.Field("wValid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("wReady", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("wData", ProtocolInterface.UInt(32), flipped = false),
        ProtocolInterface.Field("wStrb", ProtocolInterface.UInt(4), flipped = false),
        ProtocolInterface.Field("bValid", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("bReady", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("bResp", ProtocolInterface.UInt(2), flipped = true),
        ProtocolInterface.Field("arValid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("arReady", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("arAddr", ProtocolInterface.UInt(32), flipped = false),
        ProtocolInterface.Field("rValid", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("rReady", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("rData", ProtocolInterface.UInt(32), flipped = true),
        ProtocolInterface.Field("rResp", ProtocolInterface.UInt(2), flipped = true)
      )
    )

/** Syntheke target-side 8N1 UART serial pin protocol (`outward` from DUT UART -> `inward` into
  * [[FameUartBridgeSyntheke]]).
  */
final case class FameUartSerialEndpoint(
  clock:   DomainRef[FameClockDomain.type],
  divisor: Int = 16)
    derives Writer

object FameUartSerialProtocol extends Protocol:
  type Down = FameUartSerialEndpoint
  type Up   = FameUartSerialEndpoint
  type Edge = FameUartSerialEndpoint

  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge =
    check(down.clock == up.clock, s"UART serial clock domain mismatch: ${down.clock} != ${up.clock}")
    check(down.divisor == up.divisor, s"UART serial baud divisor mismatch: ${down.divisor} != ${up.divisor}")
    down

  override def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) =
    (down.copy(clock = f(down.clock)), up.copy(clock = f(up.clock)), edge.copy(clock = f(edge.clock)))

  def portType(edge: Edge): ProtocolInterface.Bundle =
    ProtocolInterface.Bundle(
      Vector(
        ProtocolInterface.Field("tx", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("rx", ProtocolInterface.Bool, flipped = true)
      )
    )

/** Master-oriented AXI4-Lite 32-bit bundle matching [[FameAxi4LiteProtocol]] (`Aligned` on master `outward`, `Flipped`
  * on bridge slave `inward` so Syntheke `Elaborator` verifies exact port direction & leaf flips).
  */
class FameAxi4LiteMasterBundle extends Bundle:
  val awValid = Aligned(Bool())
  val awReady = Flipped(Bool())
  val awAddr  = Aligned(UInt(32))
  val wValid  = Aligned(Bool())
  val wReady  = Flipped(Bool())
  val wData   = Aligned(UInt(32))
  val wStrb   = Aligned(UInt(4))
  val bValid  = Flipped(Bool())
  val bReady  = Aligned(Bool())
  val bResp   = Flipped(UInt(2))
  val arValid = Aligned(Bool())
  val arReady = Flipped(Bool())
  val arAddr  = Aligned(UInt(32))
  val rValid  = Flipped(Bool())
  val rReady  = Aligned(Bool())
  val rData   = Flipped(UInt(32))
  val rResp   = Flipped(UInt(2))

/** Two-pin UART serial bundle matching [[FameUartSerialProtocol]] (`tx` outward from DUT, `rx` inward to DUT). */
class FameUartSerialBundle extends Bundle:
  val tx = Aligned(Bool())
  val rx = Flipped(Bool())

/** Reusable Zaozi hardware bundle for a functional `Token + ReadyValid + Flit<W>` Bridge port. */
class FameTokenFlitBundle(flitWidth: Int) extends Bundle:
  val txValid = Aligned(Bool())
  val txReady = Flipped(Bool())
  val txFlit  = Aligned(UInt(flitWidth))
  val txToken = Flipped(Bool())
  val rxValid = Flipped(Bool())
  val rxReady = Aligned(Bool())
  val rxFlit  = Flipped(UInt(flitWidth))
  val rxToken = Aligned(Bool())

/** Unidirectional Ready-Valid flit stream bundle (`valid + ready + flit`) matching [[FameFlitStreamProtocol]] for split
  * Sink (`Flipped`) / Source (`Aligned`) bridge ports.
  */
class FameFlitStreamBundle(flitWidth: Int) extends Bundle:
  val valid = Aligned(Bool())
  val ready = Flipped(Bool())
  val flit  = Aligned(UInt(flitWidth))

/** Bridges a negotiated Syntheke `ResolvedDesign` into pure MLIR attributes + FAME OM on an elaborated
  * `firrtl.circuit`.
  */
object FameSynthekeBridgeExporter:

  /** Channel group descriptor written to `fame.channel_groups_json` for `Fame1TransformPass`. */
  final case class ChannelGroupAttr(
    name:          String,
    clockDomain:   String,
    isTelemetry:   Boolean,
    isReadyValid:  Boolean,
    bidirectional: Boolean,
    portPrefixes:  Vector[String])
      derives ReadWriter

  private def qualifiedDomainName(id: DomainId): String =
    if id.module.path.isEmpty then id.name
    else s"${id.module.path.mkString("_")}_${id.name}"

  private def qualifiedPortName(port: ModuleNodeId): String =
    if port.module.path.isEmpty then port.name
    else s"${port.module.path.mkString("_")}_${port.name}"

  /** Records negotiated Syntheke clock domains, functional Bridges, Telemetry Slots, and Snapshot Bridges onto
    * `circuit` as FAME OM, merging with any pre-existing `fame.channel_groups_json`.
    */
  def exportToCircuit(
    circuit:       Operation,
    resolved:      ResolvedDesign[?],
    dutModuleName: String,
    slotTagByMod:  Map[String, FameTelemetrySlotParam] = Map.empty
  )(
    using Arena,
    Context
  ): Unit =
    // Preserve clean local names (`clock`, `noc`, `telemetry`) whenever unique across the resolved design,
    // and automatically qualify with hierarchical `module.path` whenever two nested instances collide on local name.
    val domainLocalCounts = resolved.spec.domains.collect { case d if d.kind eq FameClockDomain => d.id.name }
      .groupBy(identity)
      .view
      .mapValues(_.size)
      .toMap
    def domainName(id: DomainId): String =
      if domainLocalCounts.getOrElse(id.name, 0) <= 1 then id.name else qualifiedDomainName(id)

    val edgeLocalCounts = resolved.edges.map(_.bind.source.name).groupBy(identity).view.mapValues(_.size).toMap
    def bridgeName(port: ModuleNodeId): String =
      if edgeLocalCounts.getOrElse(port.name, 0) <= 1 then port.name else qualifiedPortName(port)

    val clkRecords = resolved.spec.domains.collect {
      case d if d.kind eq FameClockDomain =>
        val props = d.properties.map(_.asInstanceOf[FameClockDomain.Properties]).getOrElse(FameClockDomain.Properties())
        FameClockDomainRecord(domainName(d.id), props.freqRatioNum, props.freqRatioDen, props.mfmr)
    }

    val bridgeRecs = scala.collection.mutable.ArrayBuffer.empty[FameBridgeRecord]
    val chGroups   = scala.collection.mutable.ArrayBuffer.empty[ChannelGroupAttr]

    for edge <- resolved.edges do
      edge.protocol match
        case tp: FameTokenFlitProtocol  =>
          val e     = edge.value.asInstanceOf[FameTokenFlitEdge]
          val bName = bridgeName(edge.bind.source)
          val clkN  = domainName(e.clock.id)
          bridgeRecs += FameBridgeRecord(
            name = bName,
            protocolKind = tp.protocolKind,
            direction = if e.bidirectional then "Bidirectional" else "Unidirectional",
            clockDomain = clkN,
            flitWidth = e.flitWidth,
            tokenCount = e.tokenCredits,
            isTelemetry = false,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = bName,
            clockDomain = clkN,
            isTelemetry = false,
            isReadyValid = true,
            bidirectional = e.bidirectional,
            portPrefixes = Vector(bName, qualifiedPortName(edge.bind.source)).distinct
          )
        case sp: FameFlitStreamProtocol =>
          val e     = edge.value.asInstanceOf[FameFlitStreamEdge]
          val bName = bridgeName(edge.bind.source)
          val clkN  = domainName(e.clock.id)
          bridgeRecs += FameBridgeRecord(
            name = bName,
            protocolKind = sp.protocolKind,
            direction = "Unidirectional",
            clockDomain = clkN,
            flitWidth = e.flitWidth,
            tokenCount = 1,
            isTelemetry = false,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = bName,
            clockDomain = clkN,
            isTelemetry = false,
            isReadyValid = true,
            bidirectional = false,
            portPrefixes = Vector(bName, qualifiedPortName(edge.bind.source)).distinct
          )
        case p if p eq FameTelemetryProtocol =>
          val e     = edge.value.asInstanceOf[FameTelemetryEdge]
          val sName = bridgeName(edge.bind.source)
          val clkN  = domainName(e.clock.id)
          bridgeRecs += FameBridgeRecord(
            name = sName,
            protocolKind = "FameTelemetry",
            direction = "Source",
            clockDomain = clkN,
            flitWidth = e.flitWidth,
            tokenCount = 1,
            isTelemetry = true,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = sName,
            clockDomain = clkN,
            isTelemetry = true,
            isReadyValid = true,
            bidirectional = false,
            portPrefixes = Vector(sName, qualifiedPortName(edge.bind.source)).distinct
          )
        case p if p eq FameSnapshotProtocol =>
          val e     = edge.value.asInstanceOf[FameSnapshotEdge]
          val sName = bridgeName(edge.bind.source)
          bridgeRecs += FameBridgeRecord(
            name = sName,
            protocolKind = "FameSnapshot",
            direction = "Bidirectional",
            clockDomain = "hostClock",
            flitWidth = e.flitWidth,
            tokenCount = 1,
            isTelemetry = false,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = sName,
            clockDomain = "hostClock",
            isTelemetry = false,
            isReadyValid = true,
            bidirectional = true,
            portPrefixes = Vector(sName, qualifiedPortName(edge.bind.source)).distinct
          )
        case _ => ()

    // Tag Telemetry Slot modules in the circuit so SignalExtractPass & TelemetryEncoderPass locate them purely via IR
    for (modName, slotP) <- slotTagByMod do
      me.jiuyang.zaozi.fame.ir.FirrtlIrUtils
        .firrtlModules(circuit)
        .find(m => me.jiuyang.zaozi.fame.ir.FirrtlIrUtils.moduleName(m) == modName)
        .foreach { slotMod =>
          slotMod.setDiscardableAttributeByName(FameOm.AttrTelemetrySlot, slotP.slotName.stringAttrGet)
          slotMod.setDiscardableAttributeByName(FameOm.AttrClockDomain, slotP.clockDomain.stringAttrGet)
          slotMod.setDiscardableAttributeByName(
            FameOm.AttrFlitWidth,
            slotP.flitWidth.toLong.integerAttrGet(32.integerTypeGet)
          )
        }

    if chGroups.nonEmpty then
      val existingAttr   = circuit.getDiscardableAttributeByName(FameOm.AttrChannelGroupsJson)
      val existingGroups =
        if !existingAttr.isNull && existingAttr.isString then
          upickle.default.read[Vector[ChannelGroupAttr]](existingAttr.stringAttrGetValue)
        else Vector.empty
      val mergedGroups   = (existingGroups ++ chGroups.toVector).distinctBy(_.name)
      circuit.setDiscardableAttributeByName(FameOm.AttrChannelGroupsJson, write(mergedGroups).stringAttrGet)

    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        dutName = dutModuleName,
        clockDomains = (snap.clockDomains ++ clkRecords).distinctBy(_.name),
        bridges = (snap.bridges ++ bridgeRecs.toVector).distinctBy(_.name)
      )
    }
end FameSynthekeBridgeExporter
