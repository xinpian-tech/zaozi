// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.smtlib

import org.llvm.circt.scalalib.formal.ClockedTransition
import me.jiuyang.smtlib.NativeSession.Word

/** A hardware transition relation that can be asserted repeatedly in one solver session. */
final class ClockedModel private (symbol: String, relation: String, layout: ClockedTransition.Layout, packed: Boolean):
  private val ports = (layout.inputs ++ layout.outputs).map(s => s.name -> s.width).toMap
  def width(port: String): Int =
    ports.getOrElse(port, throw new IllegalArgumentException(s"unknown hardware port $port"))

  final class Frame private[ClockedModel] (signals: Map[String, Word]):
    def apply(port: String): Word = signals(port)

  def frames(session: NativeSession): Iterator[Frame] =
    session(relation)
    var previous: Option[Frame] = None
    Iterator.continually {
      def bind(group: Vector[ClockedTransition.Signal]): (Word, Map[String, Word]) =
        if packed then
          val bus     = session.word(group.map(_.width).sum)
          val offsets = group.scanLeft(0)((off, p) => off + p.width)
          bus -> group.zip(offsets).map((p, off) => p.name -> bus.slice(off, p.width)).toMap
        else
          val signals = group.map(p => p.name -> session.word(p.width))
          Word.concat(signals.reverse.map(_._2)) -> signals.toMap
      val (input, ins) = bind(layout.inputs)
      val (output, outs) = bind(layout.outputs)
      session(s"(assert ($symbol ${input.term} ${output.term}))")
      val frame          = new Frame(ins ++ outs)
      previous.foreach { prev =>
        for i <- 0 until layout.registers do session.equal(frame(s"sir_reg${i}_state"), prev(s"sir_reg${i}_next"))
      }
      previous = Some(frame)
      frame
    }

object ClockedModel:
  def compile(dir: os.Path, sources: Seq[os.Path], top: String, clock: String, packed: Boolean): ClockedModel =
    require(Seq(top, clock).forall(_.matches("[a-zA-Z_][a-zA-Z_0-9]*")) && sources.nonEmpty)
    val step     = ClockedTransition.compile(dir, sources, top, clock)
    val relation = BitVectorRelation.fromFunction(
      step.function.toNIO,
      top,
      step.layout.inputs.map(_.width).sum,
      step.layout.outputs.map(_.width).sum
    )
    os.write.over(dir / "model.smt2", relation)
    new ClockedModel(top, relation, step.layout, packed)
