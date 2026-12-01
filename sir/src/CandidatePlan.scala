// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.smtlib.{NativeSession, Projection}
import me.jiuyang.smtlib.parser.Z3Status

/** Plan an unsigned endpoint value and require the formal witness to realize it. */
final case class EndpointTarget(name: String, expression: Projection, width: Int):
  require(GenerationRequest.identifier(name) && width >= 1 && width <= 32)

/** Each partition fixes zero or more axes. The planner solves for the remaining values, respecting partition order and
  * excluding tuples already tried. Trace parameters are implicit axes.
  */
final case class CandidatePlan(
  endpoints:     Seq[EndpointTarget] = Nil,
  partitions:    Iterable[Map[String, Long]] = Seq(Map.empty[String, Long]),
  maxCandidates: Int = 256,
  equalities: Seq[(Projection, Long)] = Nil):
  require(maxCandidates > 0)

  private[sir] def enumerate(
    parameters: Seq[TraceParameter],
    seed:       Int
  )(cover:      Map[String, Long] => Option[String]
  ): (String, Int) =
    val names = parameters.map(_.port) ++ endpoints.map(_.name)
    require(
      names.nonEmpty && names.distinct == names,
      "two-stage planning requires distinct parameter or endpoint names"
    )
    NativeSession.use(
      { planner =>
        planner.configure(25000, seed)
        val words   = parameters.map { p =>
          val word = planner.word(p.width)
          planner.signedRange(word, p.min, p.max)
          word
        } ++ endpoints.map(e => planner.word(e.width))
        val domains =
          parameters.map(p => p.min.toLong -> p.max.toLong) ++ endpoints.map(e => 0L -> ((1L << e.width) - 1))
        val axes    = names.zip(words.zip(domains)).toMap
        for (expression, value) <- equalities do
          val term = expression.bind(
            planner,
            n => axes.getOrElse(n, throw new IllegalArgumentException(s"unknown planner axis $n"))._1
          )
          require(
            BigInt(value) >= -(BigInt(1) << (term.width - 1)) && BigInt(value) < (BigInt(1) << term.width),
            "planner constant does not fit"
          )
          planner.fix(term, if term.width == 1 then value & 1L else value)
        var tried   = 0
        var stop    = Option.empty[String]
        val rows    = partitions.iterator
        while stop.isEmpty && rows.hasNext do
          val row       = rows.next()
          val pins      = row.toVector.map { (name, value) =>
            val (word, (min, max)) =
              axes.getOrElse(name, throw new IllegalArgumentException(s"unknown planner axis $name"))
            require(min <= value && value <= max, s"$value outside planner domain for $name")
            word -> value
          }
          var exhausted = false
          while stop.isEmpty && !exhausted do
            val next = planner.scoped {
              pins.foreach((w, v) => planner.fix(w, v))
              planner.check() match
                case Z3Status.Sat     => Some(planner.values(words))
                case Z3Status.Unsat   =>
                  exhausted = true
                  None
                case Z3Status.Unknown =>
                  stop = Some("unknown")
                  None
            }
            next.foreach { bits =>
              if tried == maxCandidates then stop = Some("candidate_limit")
              else
                planner.exclude(words, bits)
                val values =
                  bits.zipWithIndex.map((b, i) => if i < parameters.size then b.signed.toLong else b.unsigned.toLong)
                tried += 1
                stop = cover(names.zip(values).toMap)
            }
        (stop.getOrElse("plan_exhausted"), tried)
      },
      library = sys.env.get("SIR_LIBZ3")
    )
