// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.smtlib.ClockedModel
import me.jiuyang.zaozi.SVAApi

/** Names of the monitor's timing inputs and the supported temporal horizon. */
final case class MonitorTiming(clock: String, reset: String, resetActiveLow: Boolean, valid: String, maxCycles: Int):
  require(Seq(clock, reset, valid).forall(GenerationRequest.identifier) && maxCycles > 0)

/** The selected monitor output and its symbolic input parameters, for binding to the DUT. */
final case class GoalBinding(label: String, parameters: Seq[TraceParameter], monitorModule: String, directory: os.Path)

/** The DUT and monitor connected in a single-clock top module. */
final case class BoundDesign(top: String, clock: String, endpoint: String, sources: Seq[os.Path], driver: TraceDriver)

/** Generate replayable input transactions for goals declared with Gen. */
final class StimulusGenerator private[sir] (
  elaboration: os.Path,
  work:        os.Path,
  top:         String,
  requests: Vector[(String, GenerationRequest)]):
  def prepare(drivenPorts: Set[String], timing: MonitorTiming): StimulusGenerator =
    os.makeDir.all(work)
    require(Set(timing.clock, timing.reset, timing.valid).subsetOf(drivenPorts), "timing ports must be driven")
    val interface = SVAApi.compileMonitor(
      work,
      elaboration,
      top,
      requests.map(_._1),
      timing.clock,
      timing.reset,
      timing.resetActiveLow,
      timing.valid,
      timing.maxCycles
    )
    val symbolic  = interface.widths.keySet -- drivenPorts
    for (label, request) <- requests do
      for p <- request.parameters do
        require(
          symbolic(p.port) && interface.widths(p.port) == p.width,
          s"invalid monitor input for parameter ${p.port}"
        )
      val missing =
        ((interface.dependencies(label) ++ request.distinctBy.flatMap(
          _.ports
        )) intersect symbolic) -- request.parameters.map(_.port)
      require(missing.isEmpty, s"$label uses undeclared trace parameters: ${missing.mkString(", ")}")
    this

  /** Bind the named goal to RTL, solve it and write the result to its stimulus.json. */
  def generate(
    label:  String,
    prefix: Seq[Int],
    budget: Int,
    search: SearchSettings = SearchSettings()
  )(bind:   GoalBinding => BoundDesign
  ): ujson.Obj =
    val request = requests.toMap.getOrElse(label, throw new IllegalArgumentException(s"unknown Gen goal $label"))
    val monitor = work / "monitor.sv"
    require(os.isFile(monitor), "prepare the goal monitor before generating stimuli")
    val dir     = work / label
    os.makeDir.all(dir)
    val dut     = bind(GoalBinding(label, request.parameters, top, dir))
    val model   = ClockedModel.compile(dir, dut.sources :+ monitor, dut.top, dut.clock, search.packed)
    val result  = StimulusSolver.generate(model, dut.endpoint, dut.driver, prefix, request, budget, search)
    result("goal") = label
    os.write.over(dir / "stimulus.json", ujson.write(result, indent = 2))
    result

object StimulusGenerator:
  /** Reopen an elaboration when authoring, preparing and solving run in separate processes. */
  def open(elaboration: os.Path, work: os.Path): StimulusGenerator =
    val report   = ujson.read(os.read(elaboration / "report.json"))
    val requests = report("requests").obj.iterator
      .map((name, r) =>
        require(GenerationRequest.identifier(name), "invalid goal label")
        name -> GenerationRequest.read(r)
      )
      .toVector
    new StimulusGenerator(elaboration, work, report("top").str, requests)
