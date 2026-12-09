package me.jiuyang.syntheke.circt

import java.lang.foreign.Arena
import scala.util.Using
import _root_.examples.probes.{EmitterDV, EmitterLayers, EmitterP}
import me.jiuyang.syntheke.ProtocolInterface
import me.jiuyang.zaozi.syntheke.PublicProbes
import org.llvm.circt.scalalib.capi.dialect.firrtl.{DialectApi as FirrtlDialectApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, ContextApi, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import upickle.default.writeJs
import utest.*

object FieldDirectionSpec extends TestSuite:
  val tests = Tests {
    test("a field carries its flip through JSON and FIRRTL at each bundle level") {
      import ProtocolInterface.*
      val channel = Bundle(Vector(Field("valid", Bool), Field("ready", Bool, flipped = true)))
      val lanes   = Vec(2, channel)
      val bus     = Bundle(Vector(Field("lanes", lanes), Field("credits", Vec(2, UInt(3)), flipped = true)))

      val fields = writeJs(bus).obj("fields")
      val pins   = fields(0)("tpe")("element")("fields")
      assert(
        !fields(0)("flipped").bool,
        pins(0) == ujson.Obj("name" -> "valid", "tpe" -> ujson.Obj("type" -> "bool"), "flipped" -> false),
        pins(1) == ujson.Obj("name" -> "ready", "tpe" -> ujson.Obj("type" -> "bool"), "flipped" -> true),
        fields(1)("flipped").bool,
        fields(1)("tpe")("type").str == "vec"
      )
      intercept[IllegalArgumentException](Probe(lanes, Vector("Debug")))

      Using.resource(Arena.ofConfined()) { arena =>
        given Arena   = arena
        given Context = summon[ContextApi].contextCreate
        try
          summon[FirrtlDialectApi].loadDialect
          val native = Translate.tpe(bus)
          val vector = native.getBundleFieldByIndex(0)
          val lane   = vector.getType.getVectorElementType
          assert(
            !vector.getIsFlip,
            !lane.getBundleFieldByIndex(0).getIsFlip,
            lane.getBundleFieldByIndex(1).getIsFlip,
            native.getBundleFieldByIndex(1).getIsFlip
          )
        finally summon[Context].destroy()
      }
    }

    test("Zaozi probe declarations preserve the direction of aggregate fields") {
      import me.jiuyang.zaozi.default.{*, given}
      import me.jiuyang.zaozi.valuetpe.{Bundle, CanProbe}
      class Payload extends Bundle with CanProbe:
        val flags = Flipped(Vec(2, Bool()))
      val p = EmitterP(8, delayed = false)
      val ports = new EmitterDV(p):
        val mixed = ProbeRead(new Payload, new EmitterLayers(p)("Debug"))
      val error = intercept[IllegalArgumentException](PublicProbes.ports(ports, "Emitter"))
      assert(error.getMessage.contains("flipped fields"))
    }

    test("Translate.tpe translates all ProtocolInterface base types to their expected FIRRTL types") {
      import ProtocolInterface.*
      val all = Bundle(
        Vector(
          Field("bits", Bits(4)),
          Field("uint", UInt(8)),
          Field("sint", SInt(12)),
          Field("analog", Analog(2)),
          Field("bool", Bool),
          Field("clock", Clock),
          Field("reset", Reset)
        )
      )
      Using.resource(Arena.ofConfined()) { arena =>
        given Arena   = arena
        given Context = summon[ContextApi].contextCreate
        try
          summon[FirrtlDialectApi].loadDialect
          val native = Translate.tpe(all)
          val types  = Vector.tabulate(native.getBundleNumFields.toInt) { i =>
            val field = native.getBundleFieldByIndex(i)
            val sb    = new StringBuilder
            field.getType.print(sb ++= _)
            field.getName -> sb.result()
          }
          assert(
            types == Vector(
              "bits"   -> "!firrtl.uint<4>",
              "uint"   -> "!firrtl.uint<8>",
              "sint"   -> "!firrtl.sint<12>",
              "analog" -> "!firrtl.analog<2>",
              "bool"   -> "!firrtl.uint<1>",
              "clock"  -> "!firrtl.clock",
              "reset"  -> "!firrtl.uint<1>"
            )
          )
        finally summon[Context].destroy()
      }
    }
  }
