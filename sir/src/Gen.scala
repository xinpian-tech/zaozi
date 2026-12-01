// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import me.jiuyang.smtlib.Projection

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.ltltpe.*
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.{Block, Context}

import java.lang.foreign.Arena
import scala.collection.mutable

object Gen:
  /** Captured by goal modules so elaboration workers share their caller's plan. */
  final class Plan private[Gen] ():
    private[Gen] val requests = mutable.LinkedHashMap.empty[String, GenerationRequest]

  def apply(
    goal:       Referable[Bool] | Sequence | Property,
    label:      String,
    count:      Int = 1,
    maxCycles:  Option[Int] = None,
    parameters: Seq[TraceParameter] = Nil,
    distinctBy: Seq[Projection] = Nil
  )(
    using plan: Plan
  )(
    using ClockEvent
  )(
    using Arena,
    Context,
    Block,
    sourcecode.File,
    sourcecode.Line,
    sourcecode.Name.Machine,
    InstanceContext
  ): Unit =
    require(GenerationRequest.identifier(label), "invalid goal label")
    val request = GenerationRequest(count, maxCycles, parameters, distinctBy)
    plan.requests.synchronized {
      require(!plan.requests.contains(label), s"duplicate Gen label: $label")
      plan.requests(label) = request
    }
    goal match
      case s: Sequence     => Cover(s, label)
      case p: Property     => Cover(p, label)
      case b: Referable[?] => Cover(b.asInstanceOf[Referable[Bool]].S, label)

  /** Elaborate Zaozi goals to linked FIRRTL, native SVA and a matching request manifest. */
  def elaborate[P <: Parameter, L <: LayerInterface[P], I <: HWInterface[P], D <: DVInterface[P, L]](
    out:       os.Path,
    parameter: P
  )(design:    Plan ?=> Generator[P, L, I, D]
  ): StimulusGenerator =
    given plan: Plan = new Plan
    val result   = Elaborate(design, parameter, out / "modules")
    val sv       = result.emitSystemVerilog(out)
    val requests = plan.requests.toVector
    val manifest = ujson.Obj.from(requests.map((name, r) => name -> r.json))
    os.write.over(
      out / "report.json",
      ujson.write(ujson.Obj("requests" -> manifest, "top" -> result.top, "sv" -> sv.toString))
    )
    new StimulusGenerator(out, out, result.top, requests)
