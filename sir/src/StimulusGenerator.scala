// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.Elaborate

final case class MonitorTiming(clock: String, reset: String, resetActiveLow: Boolean, valid: String, maxCycles: Int):
  require(maxCycles > 0, "monitor bound must be positive")

/** The named covers that an external formal backend can bind to a DUT. */
final class StimulusGenerator private (
  elaboration: os.Path,
  work:        os.Path,
  val top:     String,
  val labels: Vector[String]):
  def prepare(drivenPorts: Set[String], timing: MonitorTiming): StimulusGenerator =
    require(Set(timing.clock, timing.reset, timing.valid).subsetOf(drivenPorts), "timing ports must be driven")
    os.makeDir.all(work)
    val interface = SVAApi.compileMonitor(
      work,
      elaboration,
      top,
      labels,
      timing.clock,
      timing.reset,
      timing.resetActiveLow,
      timing.valid,
      timing.maxCycles
    )
    for (label, inputs) <- interface.dependencies do
      val missing = inputs -- drivenPorts
      require(missing.isEmpty, s"$label uses undriven monitor inputs: ${missing.mkString(", ")}")
    this

object StimulusGenerator:
  def elaborate[P <: Parameter, L <: LayerInterface[P], I <: HWInterface[P], D <: DVInterface[P, L]](
    out:       os.Path,
    parameter: P
  )(design:    Generator[P, L, I, D]
  ): StimulusGenerator =
    val (result, provenance) = Provenance.capture(Elaborate(design, parameter, out / "modules"))
    val labels               = SVAApi.coverLabels(result.modules(result.top), result.top)
    val sv                   = result.emitSystemVerilog(out)
    // The experiment interchange format records one witness per named cover.
    val requests             = ujson.Obj.from(labels.map(label => label -> ujson.Obj("count" -> 1)))
    // Goal families also record where each label came from, so formal feedback can name the family and parameter.
    val origins              = ujson.Obj.from(
      labels.flatMap(label =>
        provenance
          .get(label)
          .map(p =>
            label -> ujson.Obj("family" -> p.family, "index" -> p.index, "parameter" -> p.parameter, "line" -> p.line)
          )
      )
    )
    val report               = ujson.Obj("requests" -> requests, "provenance" -> origins, "top" -> result.top, "sv" -> sv.toString)
    os.write.over(out / "report.json", ujson.write(report))
    new StimulusGenerator(out, out, result.top, labels)

  def open(elaboration: os.Path, work: os.Path): StimulusGenerator =
    val report = ujson.read(os.read(elaboration / "report.json"))
    val labels = report("requests").obj.iterator.map { (label, request) =>
      require(request == ujson.Obj("count" -> 1), s"expected a single-witness cover for $label")
      label
    }.toVector
    new StimulusGenerator(elaboration, work, report("top").str, labels)
