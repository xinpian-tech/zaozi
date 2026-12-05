// SPDX-License-Identifier: Apache-2.0
package org.llvm.circt.scalalib.formal

import java.lang.foreign.Arena
import java.nio.file.Path
import org.llvm.circt.CAPI as Circt
import org.llvm.mlir.MlirModule
import org.llvm.mlir.scalalib.capi.ir.{*, given}
import scala.collection.mutable

/** Lower bounded, positive clocked sequences to sampled endpoint outputs. Each output also reports which module inputs
  * its cover depends on.
  */
object FiniteCover:
  import HardwareModule.*
  private val sampledPast = """\$past\(\{\{0\}\}, (\d+), , @\(posedge \{\{1\}\}\)\)""".r
  case class Interface(widths: Map[String, Int], dependencies: Map[String, Set[String]])

  /** Read cover labels in declaration order from the elaborated top module. */
  def coverLabels(file: os.Path, top: String): Vector[String] =
    given arena: Arena = Arena.ofConfined()
    try
      given ctx: Context = summon[ContextApi].contextCreateWithThreading(false)
      try
        DialectHandle(Circt.mlirGetDialectHandle__firrtl__(arena)).loadDialect
        val module = summon[ModuleApi].moduleCreateParse(os.read.bytes(file))
        require(MlirModule.ptr(module.segment).address() != 0, s"could not parse $file")
        try
          val circuit = ops(module.getBody).find(name(_) == "firrtl.circuit")
            .getOrElse(throw new IllegalArgumentException(s"missing FIRRTL circuit in $file"))
          val design  = ops(circuit.getRegion(0).getFirstBlock).find { op =>
            name(op) == "firrtl.module" && op.getAttributeByName("sym_name").stringAttrGetValue == top
          }.getOrElse(throw new IllegalArgumentException(s"missing goal module $top"))
          val labels = Vector.newBuilder[String]
          design.walk(
            op =>
              if name(op) == "firrtl.int.verif.cover" then
                labels += attr(op, "label").map(_.stringAttrGetValue).getOrElse("")
              WalkResultEnum.Advance
            ,
            WalkEnum.PreOrder
          )
          val names = labels.result()
          val seen  = mutable.Set.empty[String]
          for label <- names do
            require(label.matches("[a-zA-Z_][a-zA-Z0-9_]*"), s"invalid cover label '$label'")
            require(seen.add(label), s"duplicate cover label: $label")
          names
        finally module.destroy()
      finally ctx.destroy()
    finally arena.close()

  def compile(
    work:        os.Path,
    elaboration: os.Path,
    top:         String,
    labels:      Seq[String],
    clock:       String,
    reset:       String,
    activeLow:   Boolean,
    valid:       String,
    bound:       Int
  ): Interface =
    val hw        = work / "goals.hw.mlir"
    val monitor   = work / "monitor.mlir"
    os.proc(
      CirctTools("firtool"),
      "--disable-opt",
      "--disable-all-randomization",
      "--ir-hw",
      elaboration / "linked.mlir",
      "-o",
      hw
    ).call()
    val interface = lower(hw.toNIO, monitor.toNIO, top, labels, clock, reset, activeLow, valid, bound)
    os.proc(
      CirctTools("firtool"),
      "--disable-all-randomization",
      "--format=mlir",
      "--lowering-options=disallowLocalVariables",
      monitor,
      "-o",
      work / "monitor.sv"
    ).call()
    interface

  private def lower(
    file:      Path,
    out:       Path,
    top:       String,
    labels:    Seq[String],
    clock:     String,
    reset:     String,
    activeLow: Boolean,
    valid:     String,
    bound:     Int
  ): Interface =
    transform(file, out, top) { (m, b) =>
      require(
        m.outputs.isEmpty && labels.nonEmpty && labels.distinct == labels,
        "expected a cover-only module and distinct labels"
      )
      val clk = m.input(clock)
      val validInput = m.input(valid)
      val widths = m.inputs.filterNot(_.name == clock).map(p => p.name -> width(p.typ)).toMap
      require(widths.get(reset).contains(1) && widths.get(valid).contains(1), "invalid reset or sample-valid input")
      val bit = bits(1)
      val zeros = mutable.Map.empty[Int, Value]
      def constant(n: Int, w: Int):           Value = b.value("hw.constant", Nil, bits(w), "value" -> number(n, w))
      val rst = if activeLow then b.value("comb.xor", Seq(m.input(reset), constant(1, 1)), bit) else m.input(reset)
      val stages = mutable.Map.empty[Long, Value]
      val matches = mutable.Map.empty[(Long, Long), Value]
      val removed = mutable.ArrayBuffer.empty[Operation]
      val history = mutable.Map.empty[Long, Int].withDefaultValue(0)
      val deps =
        mutable.Map.from(m.inputs.map(p => key(m.input(p.name)) -> Set(p.name))).withDefaultValue(Set.empty[String])
      val covers = mutable.Map.empty[String, (Value, Set[String])]
      val sizes = Seq(1, 1, 1, 1, 0).denseI32ArrayGet
      def delay(x: Value, n: Int):            Value = (0 until n).foldLeft(x) { (p, _) =>
        stages.getOrElseUpdate(
          key(p), {
            val w                = width(p.getType)
            b.value(
              "seq.compreg",
              Seq(p, clk, rst, zeros.getOrElseUpdate(w, constant(0, w))),
              p.getType,
              "name"                -> s"cover_delay_${stages.size}".stringAttrGet,
              "operandSegmentSizes" -> sizes
            )
          }
        )
      }
      def either(xs:  Seq[Value]):            Value = if xs.size == 1 then xs.head else b.value("comb.or", xs, bit)
      def endpoint(seq: Value, start: Value): Value = matches.getOrElseUpdate(
        (key(seq), key(start)), {
          require(seq.isOpResult, "expected a finite sequence")
          val op   = seq.opResultGetOwner
          val args = operands(op)
          def clocked():                         Unit            =
            require(
              args(1).isOpResult && name(args(1).opResultGetOwner) == "seq.from_clock" &&
                key(args(1).opResultGetOwner.getOperand(0)) == key(clk) &&
                op.getAttributeByName("edge").integerAttrGetValueInt == 0,
              "expected rising edge of the monitor clock"
            )
          def range(base: String, more: String): Range.Inclusive =
            val lo  = op.getAttributeByName(base).integerAttrGetValueInt
            val ext = attr(op, more)
              .getOrElse(throw new IllegalArgumentException("expected finite temporal bound"))
              .integerAttrGetValueInt
            require(lo >= 0 && ext >= 0 && lo <= bound && ext <= bound - lo, "invalid temporal bounds")
            lo.toInt to (lo + ext).toInt
          name(op) match
            case "ltl.clocked_atom"   =>
              clocked()
              val depth  = history(key(args.head))
              val values = if depth == 0 then Seq(start, args.head) else Seq(start, delay(validInput, depth), args.head)
              b.value("comb.and", values, bit)
            case "ltl.clocked_delay"  =>
              clocked()
              endpoint(args.head, either(range("delay", "length").map(n => delay(start, n))))
            case "ltl.clocked_repeat" =>
              clocked()
              val counts = range("base", "more")
              require(counts.start > 0, "expected positive repeat")
              var end    = start
              val ends   = (1 to counts.end).map { i =>
                end = endpoint(args.head, if i == 1 then start else delay(end, 1))
                end
              }
              either(ends.drop(counts.start - 1))
            case "ltl.or"             => either(args.map(endpoint(_, start)))
            case "ltl.concat"         => args.foldLeft(start)((s, x) => endpoint(x, s))
            case other                => throw new IllegalArgumentException(s"unsupported finite cover operation $other")
        }
      )
      for op <- m.instructions do
        val args    = operands(op)
        val sources = args.flatMap(v => deps(key(v))).toSet
        val depth   = args.map(v => history(key(v))).maxOption.getOrElse(0)
        if op.getNumResults == 1 then
          deps(key(op.getResult(0))) = sources
          history(key(op.getResult(0))) = depth
        name(op) match
          case "verif.cover"                                                                                          =>
            val label = op.getAttributeByName("label").stringAttrGetValue
            require(!covers.contains(label), s"duplicate cover $label")
            covers(label) = endpoint(args.head, validInput) -> sources
            removed += op
          case "sv.verbatim.expr"                                                                                     =>
            val n      = op.getAttributeByName("format_string").stringAttrGetValue match
              case sampledPast(ticks) => ticks.toInt
              case _                  => throw new IllegalArgumentException("unsupported verbatim expression in goal")
            require(n > 0 && n < bound - depth && args.size == 2 && key(args(1)) == key(clk), "invalid sampled history")
            val sample = delay(args.head, n)
            history(key(sample)) = depth + n
            deps(key(sample)) = sources
            op.getResult(0).replaceAllUsesOfWith(sample)
            removed += op
          case kind if kind.startsWith("ltl.")                                                                        => removed += op
          case kind if kind.startsWith("comb.") || Set("hw.constant", "hw.wire", "hw.output", "seq.from_clock")(kind) =>
            ()
          case other                                                                                                  => throw new IllegalArgumentException(s"unsupported goal operation $other")
      require(covers.keySet == labels.toSet, "cover labels differ from requests")
      b.finish(m.inputs, labels.map(l => Port(l, bit) -> covers(l)._1))
      removed.reverseIterator.foreach(b.remove)
      Interface(widths, covers.view.mapValues(_._2).toMap)
    }
