package me.jiuyang.syntheke

import scala.compiletime.deferred
import upickle.default.{writeJs, Writer}

trait Protocol:
  type Down
  type Up
  type Edge

  type InwardDraft  = InwardNodeDraft[this.type]
  type OutwardDraft = OutwardNodeDraft[this.type]
  type Inward       = InwardPort[this.type]
  type Outward      = OutwardPort[this.type]

  /** Settle the edge and check its structural and domain constraints on these two endpoints. */
  def negotiate(down: Down, up: Up, check: Protocol.Check): Edge

  /** Substitute every domain reference in the three values when placing a frozen edge. Protocols with domain-free
    * values can use the identity implementation.
    */
  def mapDomains(down: Down, up: Up, edge: Edge)(f: DomainMap): (Down, Up, Edge) = (down, up, edge)

  def portType(edge: Edge): ProtocolInterface.Bundle

  // Group the evidence so the individual writers stay out of the protocol's implicit scope.
  protected given parameterWriters: Protocol.Writers[Down, Up, Edge] = deferred
  private[syntheke] final def writers = parameterWriters

object Protocol:
  private[syntheke] final class Writers[D: Writer, U: Writer, E: Writer]:
    def down(value: D): ujson.Value = writeJs(value)
    def up(value:   U): ujson.Value = writeJs(value)
    def edge(value: E): ujson.Value = writeJs(value)

  private[syntheke] object Writers:
    given [D: Writer, U: Writer, E: Writer]: Writers[D, U, E] = new Writers

  /** The negotiator evaluates the message once to reject a false condition or record `None` as pending. */
  type Check = (Boolean | Option[Boolean], => String) => Unit
