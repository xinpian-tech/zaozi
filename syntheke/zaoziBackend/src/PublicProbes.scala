package me.jiuyang.zaozi.syntheke

import me.jiuyang.syntheke.{ProbePort, ProtocolInterface}
import me.jiuyang.zaozi.{nameHierarchy, DVInterface, TypeImpl}
import me.jiuyang.zaozi.reftpe.Node
import me.jiuyang.zaozi.valuetpe.*
import org.llvm.mlir.scalalib.capi.ir.{Context, Value, given}

import java.lang.foreign.Arena

private[jiuyang] object PublicProbes:
  def dataType[T <: Data & CanProbe](probe: RProbe[T]): T = probe._baseType

  def node[T <: Data](
    tpe:   T,
    value: Value
  )(
    using Arena,
    Context,
    TypeImpl
  ): Node[T] =
    require(tpe.toMlirType.equal(value.getType), "Node declaration must match the native value type")
    new Node[T]:
      val _tpe:   T     = tpe
      val _refer: Value = value

  def owns(declaration: DVInterface[?, ?], field: BundleField[?]): Boolean =
    declaration._elements.exists(_ eq field)

  def ports(declaration: DVInterface[?, ?], generatorName: String): Vector[ProbePort] =
    declaration._elements.toVector.map { field =>
      require(!field.isFlipped, s"generator $generatorName public Probe '${field.name}' must be an output")
      field.dataType match
        case ref: RProbe[?] =>
          val layer = ref._color.nameHierarchy.toVector
          ProbePort(field.name, ProtocolInterface.Probe(translate(ref._baseType), layer))
        case _ =>
          throw new IllegalArgumentException(
            s"generator $generatorName public Probe '${field.name}' must be a read-only probe"
          )
    }

  private def translate(data: Data): ProtocolInterface.BaseType = data match
    case ref: UInt      => ProtocolInterface.UInt(ref._width)
    case ref: SInt      => ProtocolInterface.SInt(ref._width)
    case ref: Bits      => ProtocolInterface.Bits(ref._width)
    case ref: Analog    => ProtocolInterface.Analog(ref._width)
    case _:   Bool      => ProtocolInterface.Bool
    case _:   Reset     => ProtocolInterface.Reset
    case _:   Clock     => ProtocolInterface.Clock
    case ref: Vec[?]    => ProtocolInterface.Vec(ref._count, translate(ref.elementType))
    case ref: Aggregate =>
      ProtocolInterface.Bundle(ref._elements.toVector.map { field =>
        ProtocolInterface.Field(field.name, translate(field.dataType), flipped = field.isFlipped)
      })
    case unsupported =>
      throw new IllegalArgumentException(s"Unsupported probe payload type: ${unsupported.getClass.getName}")
