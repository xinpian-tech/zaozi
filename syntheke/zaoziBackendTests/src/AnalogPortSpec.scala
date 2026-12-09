package me.jiuyang.syntheke.circt

import java.lang.foreign.Arena
import me.jiuyang.syntheke.{ProtocolInterface as I, *}
import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlBundleFieldApi, FirrtlNameKind, given}
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, LocationApi, Operation, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

object AnalogPortSpec extends ElaborationTestSuite:
  private object Pads extends Protocol:
    type Down = Int
    type Up = Unit
    type Edge = Int
    def negotiate(lanes: Int, up: Unit, check: Protocol.Check): Int = lanes

    def portType(lanes: Int): I.Bundle =
      val lane = I.Bundle(
        Vector(I.Field("pad", I.Analog(2)), I.Field("sampled", I.Bool), I.Field("driveEnable", I.Bool, flipped = true))
      )
      I.Bundle(Vector(I.Field("lanes", I.Vec(lanes, lane), flipped = true), I.Field("data", I.Vec(2, I.UInt(8)))))

  private object PadCell extends CirctGenerator[Int]("PadCell"):
    def instantiate(
      lanes:        Int,
      instanceName: String,
      loc:          SourceLoc,
      definitions:  ModuleDefinitions
    )(
      using Arena,
      Context,
      Block
    ): Operation =
      val pins = summon[FirrtlBundleFieldApi].createFirrtlBundleField("pins", true, Translate.tpe(Pads.portType(lanes)))
      val op   = summon[InstanceApi]
        .op(
          name,
          instanceName,
          FirrtlNameKind.Interesting,
          summon[LocationApi].locationUnknownGet,
          Seq(pins),
          Seq.empty
        )
        .operation
      op.appendToBlock()
      op

  val tests = Tests {
    test("wrapper connections attach vector elements and preserve nested flips") {
      val leaf  = wrapper("PadLeaf") {
        val cell = generator(PadCell) {
          val pins = inward(Pads).fixed(())
          parameters(edge => Right(edge(pins)))
          pins
        }
        val pads = cell.boundary(2)
        pads
      }.negotiate
      val board = wrapper("PadBoard") {
        val device = leaf.instantiate()
        val pads   = device.ports.boundary
        pads
      }.negotiate

      val (directory, units) = elaborateDesigns(Seq(board))
      val files              = units.flatMap { unit =>
        val inputs = unitFiles(directory, unit)
        val ir     = os.proc("circt-opt", inputs.head).call().out.text()
        assert(ir.linesIterator.count(_.contains("firrtl.attach")) == 2)
        assert(ir.linesIterator.exists(line => line.contains("firrtl.connect") && line.contains("vector<uint<8>, 2>")))
        inputs
      }
      val linked             = os.proc("firld", "--no-mangle", "--base-circuit=PadBoard", files).call().out.bytes
      val rtl                = os.proc("firtool", "--format=mlir").call(stdin = linked).out.text()
      val ports              = rtl.linesIterator.map(_.takeWhile(_ != ',').trim.split("\\s+").mkString(" ")).toSet
      for i <- 0 until 2 do
        val lane = s"pads_lanes_${i}_"
        assert(
          ports.contains(s"inout [1:0] ${lane}pad"),
          ports.contains(s"output ${lane}sampled"),
          ports.contains(s"input ${lane}driveEnable")
        )
    }
  }
