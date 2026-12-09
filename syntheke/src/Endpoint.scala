package me.jiuyang.syntheke

import upickle.default.{writeJs, writer, Writer}

/** A directional parameter with a fixed shape and facts supplied by the connected endpoint. */
final case class Endpoint[+P, +F] private (params: P, facts: Option[F]):
  def map[Q, G](mapParams: P => Q, mapFacts: F => G): Endpoint[Q, G] =
    new Endpoint(mapParams(params), facts.map(mapFacts))

object Endpoint:
  def apply[P, F](params: P, facts: F): Endpoint[P, F] = new Endpoint(params, Some(facts))

  /** The exterior of an independently frozen boundary. The parent supplies the facts. */
  def open[P](params: P): Endpoint[P, Nothing] = new Endpoint(params, None)

  private[syntheke] def isOpen(value: Any): Boolean = value match
    case e: Endpoint[?, ?] => e.facts.isEmpty
    case _ => false

  private[syntheke] def accepts(expected: Any, actual: Any): Boolean = (expected, actual) match
    case (e: Endpoint[?, ?], a: Endpoint[?, ?]) if e.facts.isEmpty => e.params == a.params
    case _                                                         => expected == actual

  given [P: Writer, F: Writer]: Writer[Endpoint[P, F]] =
    writer[ujson.Value].comap(e =>
      ujson.Obj("params" -> writeJs(e.params), "facts" -> e.facts.fold[ujson.Value](ujson.Null)(f => writeJs(f)))
    )
