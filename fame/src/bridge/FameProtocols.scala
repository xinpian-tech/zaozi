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
    ProtocolInterface.Bundle(Vector(ProtocolInterface.Field("reset", ProtocolInterface.Bool)))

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
  */
final class FameTokenFlitProtocol(val protocolKind: String) extends Protocol:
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
      ProtocolInterface.Field("tx_valid", ProtocolInterface.Bool, flipped = false),
      ProtocolInterface.Field("tx_ready", ProtocolInterface.Bool, flipped = true),
      ProtocolInterface.Field("tx_flit", ProtocolInterface.UInt(edge.flitWidth), flipped = false),
      ProtocolInterface.Field("tx_token", ProtocolInterface.Bool, flipped = true)
    )
    val rxFields =
      if edge.bidirectional then
        Vector(
          ProtocolInterface.Field("rx_valid", ProtocolInterface.Bool, flipped = true),
          ProtocolInterface.Field("rx_ready", ProtocolInterface.Bool, flipped = false),
          ProtocolInterface.Field("rx_flit", ProtocolInterface.UInt(edge.flitWidth), flipped = true),
          ProtocolInterface.Field("rx_token", ProtocolInterface.Bool, flipped = false)
        )
      else Vector.empty
    ProtocolInterface.Bundle(txFields ++ rxFields)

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
        ProtocolInterface.Field("cmd_valid", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("cmd_ready", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("cmd_flit", ProtocolInterface.UInt(edge.flitWidth), flipped = true),
        ProtocolInterface.Field("resp_valid", ProtocolInterface.Bool, flipped = false),
        ProtocolInterface.Field("resp_ready", ProtocolInterface.Bool, flipped = true),
        ProtocolInterface.Field("resp_flit", ProtocolInterface.UInt(edge.flitWidth), flipped = false)
      )
    )

/** Hardware parameter for a Syntheke-placed [[FameTelemetrySlot]] placeholder generator (1 per target clock domain). */
final case class FameTelemetrySlotParam(
  slotName:    String,
  clockDomain: String,
  flitWidth:   Int = 64)
    extends Parameter derives ReadWriter

class FameTelemetrySlotLayers(p: FameTelemetrySlotParam) extends LayerInterface(p):
  def layers = Seq.empty

/** Reusable Zaozi hardware bundle for a functional `Token + ReadyValid + Flit<W>` Bridge port. */
class FameTokenFlitBundle(flitWidth: Int) extends Bundle:
  val tx_valid = Aligned(Bool())
  val tx_ready = Flipped(Bool())
  val tx_flit  = Aligned(UInt(flitWidth))
  val tx_token = Flipped(Bool())
  val rx_valid = Flipped(Bool())
  val rx_ready = Aligned(Bool())
  val rx_flit  = Flipped(UInt(flitWidth))
  val rx_token = Aligned(Bool())

/** Unidirectional flit stream bundle (`valid + flit`) for split Sink (`Flipped`) / Source (`Aligned`) FAME-1 channels
  * under a Syntheke [[FameTokenFlitProtocol]] bridge, avoiding mixed-direction bundle ports on the FAME-1 boundary.
  */
class FameFlitStreamBundle(flitWidth: Int) extends Bundle:
  val valid = Aligned(Bool())
  val flit  = Aligned(UInt(flitWidth))

/** Reusable Zaozi hardware bundle for a dedicated `Token + ReadyValid + Flit<W>` Telemetry Slot port. */
class FameTelemetryBundle(flitWidth: Int) extends Bundle:
  val valid = Aligned(Bool())
  val ready = Flipped(Bool())
  val flit  = Aligned(UInt(flitWidth))
  val token = Flipped(Bool())

class FameTelemetrySlotIO(p: FameTelemetrySlotParam) extends HWBundle(p):
  val clock     = Flipped(Clock())
  val reset     = Flipped(Bool())
  val telemetry = Aligned(new FameTelemetryBundle(p.flitWidth))

class FameTelemetrySlotProbe(p: FameTelemetrySlotParam)
    extends DVBundle[FameTelemetrySlotParam, FameTelemetrySlotLayers](p)

/** Syntheke placeholder generator for a per-clock-domain external Telemetry Encoder Slot.
  *
  * At Syntheke elaboration time it emits a minimal valid stub (`valid := false`, `flit := 0`) with a fixed
  * `Token + ReadyValid + Flit<W>` boundary. Downstream `SignalExtractPass` and `TelemetryEncoderPass` route DUT probes
  * through the enclosing wrapper into this module and populate its internal hardware compressor without ever changing
  * its outward Syntheke Bridge interface.
  */
@generator
object FameTelemetrySlot
    extends Generator[FameTelemetrySlotParam, FameTelemetrySlotLayers, FameTelemetrySlotIO, FameTelemetrySlotProbe]:
  def architecture(p: FameTelemetrySlotParam) =
    val io = summon[Interface[FameTelemetrySlotIO]]
    io.telemetry.valid := false.B
    io.telemetry.flit  := 0.U(p.flitWidth)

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

  /** Records negotiated Syntheke clock domains, functional Bridges, and Telemetry Slots onto `circuit` as FAME OM. */
  def exportToCircuit(
    circuit:       Operation,
    resolved:      ResolvedDesign[?],
    dutModuleName: String,
    slotTagByMod:  Map[String, FameTelemetrySlotParam] = Map.empty
  )(
    using Arena,
    Context
  ): Unit =
    val clkRecords = resolved.spec.domains.collect {
      case d if d.kind eq FameClockDomain =>
        val props = d.properties.map(_.asInstanceOf[FameClockDomain.Properties]).getOrElse(FameClockDomain.Properties())
        FameClockDomainRecord(d.id.name, props.freqRatioNum, props.freqRatioDen, props.mfmr)
    }

    val bridgeRecs = scala.collection.mutable.ArrayBuffer.empty[FameBridgeRecord]
    val chGroups   = scala.collection.mutable.ArrayBuffer.empty[ChannelGroupAttr]

    for edge <- resolved.edges do
      edge.protocol match
        case tp: FameTokenFlitProtocol =>
          val e     = edge.value.asInstanceOf[FameTokenFlitEdge]
          val bName = edge.bind.source.name
          bridgeRecs += FameBridgeRecord(
            name = bName,
            protocolKind = tp.protocolKind,
            direction = if e.bidirectional then "Bidirectional" else "Unidirectional",
            clockDomain = e.clock.id.name,
            flitWidth = e.flitWidth,
            tokenCount = e.tokenCredits,
            isTelemetry = false,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = bName,
            clockDomain = e.clock.id.name,
            isTelemetry = false,
            isReadyValid = true,
            bidirectional = e.bidirectional,
            portPrefixes = Vector(bName)
          )
        case p if p eq FameTelemetryProtocol =>
          val e     = edge.value.asInstanceOf[FameTelemetryEdge]
          val sName = edge.bind.source.name
          bridgeRecs += FameBridgeRecord(
            name = sName,
            protocolKind = "FameTelemetry",
            direction = "Source",
            clockDomain = e.clock.id.name,
            flitWidth = e.flitWidth,
            tokenCount = 1,
            isTelemetry = true,
            paramsJson = write(e)
          )
          chGroups += ChannelGroupAttr(
            name = sName,
            clockDomain = e.clock.id.name,
            isTelemetry = true,
            isReadyValid = true,
            bidirectional = false,
            portPrefixes = Vector(sName)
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
      circuit.setDiscardableAttributeByName(FameOm.AttrChannelGroupsJson, write(chGroups.toVector).stringAttrGet)

    FameOm.updateCircuit(circuit) { snap =>
      snap.copy(
        dutName = dutModuleName,
        clockDomains = (snap.clockDomains ++ clkRecords).distinctBy(_.name),
        bridges = (snap.bridges ++ bridgeRecs.toVector).distinctBy(_.name)
      )
    }
end FameSynthekeBridgeExporter
