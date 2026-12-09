package me.jiuyang.syntheke.circt

import java.lang.foreign.Arena
import me.jiuyang.syntheke.{ProtocolInterface as I, *}
import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlBundleFieldApi, FirrtlNameKind, given}
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.circt.scalalib.dialect.firrtl.operation.{InstanceApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, LocationApi, Operation, Type as MlirType, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import utest.*

object InstancePortTypeSpec extends ElaborationTestSuite:
  private object Bus extends Protocol:
    type Down = Int
    type Up = Unit
    type Edge = Int
    def negotiate(width: Int, up: Unit, check: Protocol.Check): Int = width

    def portType(width: Int): I.Bundle = I.Bundle(Vector(I.Field("data", I.Vec(2, I.UInt(width)))))

  private def elaborate(data: (Arena, Context) ?=> MlirType) =
    val cell = new CirctGenerator[Unit]("Cell"):
      def instantiate(
        fullParam:    Unit,
        instanceName: String,
        loc:          SourceLoc,
        definitions:  ModuleDefinitions
      )(
        using Arena,
        Context,
        Block
      ): Operation =
        val field     = summon[FirrtlBundleFieldApi]
        val dataField = field.createFirrtlBundleField("data", false, data)
        val pins      = field.createFirrtlBundleField("pins", false, Seq(dataField).getBundle)
        val op        = summon[InstanceApi]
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
    val top  = wrapper("Top") {
      val device = generator(cell) {
        val pins = outward(Bus).fixed(8)
        parameters(_ => Right(()))
        pins
      }
      val stream = device.boundary(())
      stream
    }.negotiate
    elaborateDesigns(Seq(top)).units

  val tests = Tests {
    test("the generator supplies the exact negotiated element type") {
      assert(elaborate(8.getUInt.getVector(2)).head("files") == ujson.Arr("Top.mlirbc"))
      val inferred = intercept[ElaborationException](elaborate((-1).getUInt.getVector(2)))
      val wider    = intercept[ElaborationException](elaborate(16.getUInt.getVector(2)))
      val constant = intercept[ElaborationException](elaborate(8.getUInt.getConstType.getVector(2)))
      for error <- Seq(inferred, wider, constant) do
        assert(error.getMessage.contains("device#pins"), error.getMessage.contains("pins.data[]:"))
    }

    test("a qualifier on the vector is reported at the vector field") {
      val error = intercept[ElaborationException](elaborate(8.getUInt.getVector(2).getConstType))
      assert(error.getMessage.contains("device#pins"), error.getMessage.contains("pins.data:"))
    }

    test("elaborator rejects non-FIRRTL generators and port count, name, direction, and bundle mismatches") {
      val abstractDef = new GeneratorDefinition[Unit]("AbstractCell") {}
      val noFirrtl    = wrapper("NoFirrtl") {
        generator(abstractDef) { parameters(_ => Right(())) }
        EmptyTuple
      }.negotiate
      assert(
        intercept[ElaborationException](elaborateDesigns(Seq(noFirrtl))).getMessage
          .contains("has no FIRRTL implementation")
      )

      def elaborateFields(
        buildFields: (Arena, Context) ?=> Seq[org.llvm.circt.scalalib.capi.dialect.firrtl.FirrtlBundleField]
      ) =
        val cell = new CirctGenerator[Unit]("Cell"):
          def instantiate(
            fullParam:    Unit,
            instanceName: String,
            loc:          SourceLoc,
            definitions:  ModuleDefinitions
          )(
            using Arena,
            Context,
            Block
          ): Operation =
            val op = summon[InstanceApi]
              .op(
                name,
                instanceName,
                FirrtlNameKind.Interesting,
                summon[LocationApi].locationUnknownGet,
                buildFields,
                Seq.empty
              )
              .operation
            op.appendToBlock()
            op
        val top  = wrapper("Top") {
          val device = generator(cell) {
            val pins = outward(Bus).fixed(8)
            parameters(_ => Right(()))
            pins
          }
          val stream = device.boundary(())
          stream
        }.negotiate
        intercept[ElaborationException](elaborateDesigns(Seq(top))).getMessage

      val missingPort = elaborateFields(Seq.empty)
      assert(missingPort.contains("device#pins"), missingPort.contains("no matching generator port"))

      val extraPort = elaborateFields {
        val f = summon[FirrtlBundleFieldApi]
        Seq(
          f.createFirrtlBundleField("pins", false, Translate.tpe(Bus.portType(8))),
          f.createFirrtlBundleField("spare", false, 1.getUInt)
        )
      }
      assert(extraPort.contains("device#spare"), extraPort.contains("no corresponding declaration"))

      val wrongDir = elaborateFields {
        val f = summon[FirrtlBundleFieldApi]
        Seq(f.createFirrtlBundleField("pins", true, Translate.tpe(Bus.portType(8))))
      }
      assert(wrongDir.contains("device#pins"), wrongDir.contains("port direction is input, expected output"))

      val wrongCount = elaborateFields {
        val f = summon[FirrtlBundleFieldApi]
        Seq(f.createFirrtlBundleField("pins", false, Seq.empty.getBundle))
      }
      assert(wrongCount.contains("1 fields expected, generator has 0"))

      val wrongFieldName = elaborateFields {
        val f = summon[FirrtlBundleFieldApi]
        val d = f.createFirrtlBundleField("other", false, 8.getUInt.getVector(2))
        Seq(f.createFirrtlBundleField("pins", false, Seq(d).getBundle))
      }
      assert(wrongFieldName.contains("field 0 is 'other', expected 'data'"))

      val wrongFieldFlip = elaborateFields {
        val f = summon[FirrtlBundleFieldApi]
        val d = f.createFirrtlBundleField("data", true, 8.getUInt.getVector(2))
        Seq(f.createFirrtlBundleField("pins", false, Seq(d).getBundle))
      }
      assert(wrongFieldFlip.contains("pins.data: flip is true, expected false"))
    }
  }
