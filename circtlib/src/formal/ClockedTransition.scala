// SPDX-License-Identifier: Apache-2.0
package org.llvm.circt.scalalib.formal

import org.llvm.mlir.scalalib.capi.ir.{*, given}

/** Expose one edge of a flattened single-clock design as a combinational HW function. */
object ClockedTransition:
  case class Signal(name: String, width: Int)
  case class Layout(inputs: Vector[Signal], outputs: Vector[Signal], registers: Int)

  case class Compiled(function: os.Path, layout: Layout)

  def compile(dir: os.Path, sources: Seq[os.Path], top: String, clock: String): Compiled =
    def opt(input: String, output: String, passes: String*): Unit =
      os.proc(Seq(CirctTools("circt-opt"), input) ++ passes ++ Seq("-o", output)).call(cwd = dir)
    os.proc(
      Seq(CirctTools("circt-verilog"), "--ir-hw", s"--top=$top") ++ sources.map(_.toString) ++
        Seq("-o", "design.mlir")
    ).call(cwd = dir)
    opt(
      "design.mlir",
      "flat.mlir",
      "--hw-flatten-modules=hw-inline-public hw-inline-with-state",
      "--canonicalize",
      "--cse"
    )
    val step = lower((dir / "flat.mlir").toNIO, (dir / "step.mlir").toNIO, top, clock)
    opt(
      "step.mlir",
      "function.mlir",
      "--hw-aggregate-to-comb",
      "--canonicalize",
      "--cse",
      "--convert-hw-to-smt",
      "--convert-comb-to-smt",
      "--reconcile-unrealized-casts"
    )
    Compiled(dir / "function.mlir", step)

  private def lower(file: java.nio.file.Path, output: java.nio.file.Path, top: String, clock: String): Layout =
    import HardwareModule.*
    transform(file, output, top) { (m, b) =>
      val clockId     = key(m.input(clock))
      val clocks      = m.instructions.filter(name(_) == "seq.to_clock")
      require(clocks.forall(op => key(op.getOperand(0)) == clockId), "expected a single rising-edge clock")
      val clockValues = clocks.map(op => key(op.getResult(0))).toSet
      val regs        = m.instructions.filter(name(_) == "seq.firreg")
      val current     = regs.zipWithIndex.map((r, i) => Port(s"sir_reg${i}_state", r.getResult(0).getType))
      val next        = regs.zipWithIndex.map((r, i) => Port(s"sir_reg${i}_next", r.getResult(0).getType))
      val ins         = m.inputs.filterNot(_.name == clock) ++ current
      val outs        = m.outputs ++ next
      require(ins.nonEmpty && outs.nonEmpty, "step requires inputs and outputs")
      require((ins ++ outs).map(_.name).distinct.size == ins.size + outs.size, "duplicate step port")
      val inputType   = bits(ins.map(p => width(p.typ)).sum)
      val arg         = b.appendArgument(inputType)
      def bitcast(v: Value, t: Type): Value =
        if v.getType.equal(t) then v else b.value("hw.bitcast", Seq(v), t)
      var offset                    = 0
      val decoded                   = ins.map { p =>
        val w     = width(p.typ)
        val slice = b.value("comb.extract", Seq(arg), bits(w), "lowBit" -> number(offset, 32))
        offset = Math.addExact(offset, w)
        bitcast(slice, p.typ)
      }
      val rawState                  = decoded.takeRight(regs.size)
      val moves                     = m.inputs.filterNot(_.name == clock).zip(decoded).map((p, v) => m.input(p.name) -> v)
      val regValues                 = regs.zip(rawState).map { (r, raw) =>
        require(
          clockValues(key(r.getOperand(1))) && attr(r, "preset").isEmpty,
          "unsupported clock or register initializer"
        )
        val vs = operands(r)
        require(vs.size == 2 || vs.size == 4, "unsupported register operands")
        def resetMux(v: Value): Value = b.value("comb.mux", Seq(vs(2), vs(3), v), v.getType)
        val async = attr(r, "resetType").exists(_.integerAttrGetValueInt == 1)
        val observed = if async then resetMux(raw) else raw
        (observed, if vs.size == 4 then resetMux(vs.head) else vs.head)
      }
      val outValues                 = operands(m.body.getTerminator) ++ regValues.map(_._2)
      val words                     = outValues.reverse.map(v => bitcast(v, bits(width(v.getType))))
      val packed                    =
        if words.size == 1 then words.head else b.value("comb.concat", words, bits(outs.map(p => width(p.typ)).sum))
      b.finish(Seq(Port("frame", inputType)), Seq(Port("result", packed.getType) -> packed))
      moves.foreach((a, v) => a.replaceAllUsesOfWith(v))
      regs.zip(regValues).foreach((r, v) => r.getResult(0).replaceAllUsesOfWith(v._1))
      regs.foreach(b.remove)
      clocks.foreach { op =>
        require(
          org.llvm.mlir.MlirOpOperand.ptr(op.getResult(0).getFirstUse.segment).address() == 0,
          "unsupported clock use"
        )
        b.remove(op)
      }
      for i <- m.inputs.indices.reverse do
        require(
          org.llvm.mlir.MlirOpOperand.ptr(m.body.getArgument(i).getFirstUse.segment).address() == 0,
          "clock used as data"
        )
        m.body.eraseArgument(i)
      for op <- ops(m.body) if name(op) == "comb.icmp" do
        val predicate = op.getAttributeByName("predicate").integerAttrGetValueInt
        if predicate == 10 || predicate == 11 then op.setAttributeByName("predicate", number(predicate - 10, 64))
      def signals(ps: Vector[Port]) = ps.map(p => Signal(p.name, width(p.typ)))
      Layout(signals(ins), signals(outs), regs.size)
    }
