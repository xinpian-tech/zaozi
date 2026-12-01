// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.smtlib.{ClockedModel, NativeSession}
import me.jiuyang.smtlib.NativeSession.Bits
import me.jiuyang.smtlib.parser.Z3Status
import scala.collection.mutable

/** Pins applied during reset/idle and on each input transaction. */
case class TraceDriver(input: String, setup: Seq[Map[String, Long]], fixed: Map[String, Long], legal: String)

case class SearchSettings(
  minCycles: Int = 1,
  seed:      Int = 0,
  bitBlast:  Boolean = false,
  packed:    Boolean = false,
  twoStage: Option[CandidatePlan] = None):
  require(minCycles > 0 && seed >= 0)
  require(!bitBlast || packed, "bit blasting requires packed frames")

private[sir] object StimulusSolver:
  def generate(
    model:    ClockedModel,
    endpoint: String,
    driver:   TraceDriver,
    prefix:   Seq[Int],
    request:  GenerationRequest,
    budget:   Int,
    search:   SearchSettings
  ): ujson.Obj =
    val bound = request.maxCycles.fold(budget)(_.min(budget))
    require(search.minCycles <= bound, "minimum horizon exceeds the transaction budget")
    require(model.width(driver.input) == 32, "driver expects 32-bit transactions")
    require(model.width(endpoint) == 1 && model.width(driver.legal) == 1)
    request.parameters.foreach(p => require(model.width(p.port) == p.width, s"parameter width differs for ${p.port}"))

    NativeSession.use(
      { solver =>
        solver.configure(timeoutMillis = 25000, seed = search.seed)
        val samples     = mutable.ArrayBuffer.empty[Vector[Bits]]
        val projections = mutable.ArrayBuffer.empty[Vector[Bits]]
        val bindings    = mutable.ArrayBuffer.empty[ujson.Obj]
        var unknown     = false
        val targets     = search.twoStage.toSeq.flatMap(_.endpoints)
        val planned     = request.parameters.map(_.projection) ++ targets.map(_.expression)
        val fixedKey    =
          search.twoStage.isDefined && request.distinctBy.nonEmpty && request.distinctBy.forall(planned.contains)
        def realize(assigned: Map[String, Long]): Option[String] = solver.scoped {
          val steps      = model.frames(solver)
          val parameters = request.parameters.map { p =>
            val value = solver.word(p.width)
            assigned.get(p.port) match
              case Some(v) => solver.fix(value, v)
              case None    => solver.signedRange(value, p.min, p.max)
            value
          }
          val first      = driver.setup.size + prefix.size
          val frames     = mutable.ArrayBuffer.empty[model.Frame]
          def advance(): Unit =
            val t     = frames.size
            val frame = steps.next()
            for (port, value) <- driver.setup.lift(t).getOrElse(driver.fixed) do solver.fix(frame(port), value)
            if t >= driver.setup.size then solver.fix(frame(driver.legal), 1)
            prefix.lift(t - driver.setup.size).foreach(value => solver.fix(frame(driver.input), value))
            request.parameters.zip(parameters).foreach((p, value) => solver.equal(frame(p.port), value))
            frames += frame

          (0 until first + search.minCycles).foreach(_ => advance())
          var length     = search.minCycles
          val startCount = samples.size
          def keepGoing  = !unknown && samples.size < request.count && !(fixedKey && samples.size > startCount)
          while length <= bound && keepGoing do
            advance()
            solver.scoped {
              val end       = frames.last
              // Replay observes the DUT after the last edge, with the last transaction still on its inputs.
              solver.equal(end(driver.input), frames(first + length - 1)(driver.input))
              solver.fix(end(endpoint), 1)
              for target <- targets do
                val actual = target.expression.bind(solver, end.apply)
                require(actual.width == target.width, s"planner width differs for ${target.name}")
                solver.fix(actual, assigned(target.name))
              val inputs    = frames.slice(first, first + length).map(f => solver.observe(f(driver.input))).toVector
              val keys      = request.distinctBy.map(p => solver.observe(p.bind(solver, end.apply)))
              if keys.nonEmpty then projections.foreach(solver.exclude(keys, _))
              else samples.iterator.filter(_.size == length).foreach(solver.exclude(inputs, _))
              var reachable = true
              while reachable && keepGoing do
                solver.check(search.bitBlast) match
                  case Z3Status.Unsat   => reachable = false
                  case Z3Status.Unknown => unknown = true
                  case Z3Status.Sat     =>
                    val values               = solver.values(inputs ++ keys ++ parameters)
                    val (stimulus, rest)     = values.splitAt(inputs.size)
                    val (projection, params) = rest.splitAt(keys.size)
                    samples += stimulus
                    projections += projection
                    if parameters.nonEmpty then
                      bindings += ujson.Obj.from(
                        request.parameters.zip(params).map((p, v) => p.port -> ujson.Num(v.signed.toInt))
                      )
                    if keys.nonEmpty then solver.exclude(keys, projection) else solver.exclude(inputs, stimulus)
            }
            length += 1
          if samples.size == request.count then Some("count") else if unknown then Some("unknown") else None
        }
        val (stop, tried) = search.twoStage match
          case None       => (realize(Map.empty).getOrElse("exhausted_within_bound"), 0)
          case Some(plan) => plan.enumerate(request.parameters, search.seed)(realize)
        val result = ujson.Obj(
          "prefix"         -> ujson.Arr.from(prefix.map(ujson.Num(_))),
          "maxCycles"      -> bound,
          "requested"      -> request.count,
          "stimuli"        -> ujson.Arr.from(samples.map(s => ujson.Arr.from(s.map(v => ujson.Num(v.signed.toInt))))),
          "stop"           -> stop,
          "distinctBy"     -> ujson.Arr.from(request.distinctBy.map(_.json)),
          "projectionBits" -> ujson.Arr.from(projections.map(p => ujson.Arr.from(p.map(v => ujson.Str(v.literal)))))
        )
        if search.twoStage.nonEmpty then result("candidatesTried") = tried
        if request.parameters.nonEmpty then result("bindings") = ujson.Arr.from(bindings)
        result
      },
      library = sys.env.get("SIR_LIBZ3")
    )
