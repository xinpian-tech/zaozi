// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.smtlib.Projection

/** A signed bit-vector input to the goal module. The solver chooses one value for the entire trace, including its
  * prefix. The LTL expression reads that port.
  */
case class TraceParameter(port: String, width: Int, min: Int, max: Int):
  require(GenerationRequest.identifier(port) && width >= 2 && width <= 32, "invalid parameter port or width")
  require(min <= max && min >= -(1L << (width - 1)) && max < (1L << (width - 1)), "invalid signed parameter range")

  /** Observe the value chosen for this parameter when enumerating traces. */
  def projection: Projection = Projection.port(port)

case class GenerationRequest(
  count:      Int = 1,
  maxCycles:  Option[Int] = None,
  parameters: Seq[TraceParameter] = Nil,
  distinctBy: Seq[Projection] = Nil):
  require(count > 0 && maxCycles.forall(_ > 0), "count and maxCycles must be positive")
  require(parameters.map(_.port).distinct.size == parameters.size, "duplicate parameter")
  require(distinctBy.distinct == distinctBy, "invalid projection")
  def json: ujson.Obj =
    val value = ujson.Obj("count" -> count)
    maxCycles.foreach(n => value("maxCycles") = n)
    if parameters.nonEmpty then
      value("parameters") = ujson.Arr.from(
        parameters.map(p => ujson.Obj("port" -> p.port, "width" -> p.width, "min" -> p.min, "max" -> p.max))
      )
    if distinctBy.nonEmpty then value("distinctBy") = ujson.Arr.from(distinctBy.map(_.json))
    value

object GenerationRequest:
  private[sir] def identifier(s: String): Boolean           = s.matches("[a-zA-Z_][a-zA-Z0-9_]*")
  def read(value: ujson.Value):           GenerationRequest =
    val fields = value.obj
    val params = fields
      .get("parameters")
      .toSeq
      .flatMap(_.arr)
      .map(p => TraceParameter(p("port").str, p("width").num.toInt, p("min").num.toInt, p("max").num.toInt))
    GenerationRequest(
      value("count").num.toInt,
      fields.get("maxCycles").map(_.num.toInt),
      params,
      fields.get("distinctBy").toSeq.flatMap(_.arr).map(Projection.read)
    )
