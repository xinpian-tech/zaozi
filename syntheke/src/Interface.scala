package me.jiuyang.syntheke

/** The hardware port types Syntheke uses during negotiation and elaboration. */
sealed trait ProtocolInterface derives CanEqual

object ProtocolInterface:
  /** Scalar and aggregate data used in protocol fields, vector elements and probe targets. */
  sealed trait BaseType extends ProtocolInterface

  final case class Bundle(fields: Vector[Field])     extends BaseType:
    require(fields.map(_.name).distinct.sizeIs == fields.size, "Bundle field names must be unique")
  final case class Vec(size: Int, element: BaseType) extends BaseType:
    require(size >= 0, "Vec size must be nonnegative")

  final case class Bits(width: Int)   extends BaseType:
    require(width >= 0, "Bits width must be nonnegative")
  final case class UInt(width: Int)   extends BaseType:
    require(width >= 0, "UInt width must be nonnegative")
  final case class SInt(width: Int)   extends BaseType:
    require(width >= 0, "SInt width must be nonnegative")
  final case class Analog(width: Int) extends BaseType:
    require(width >= 0, "Analog width must be nonnegative")
  case object Bool                    extends BaseType
  case object Clock                   extends BaseType
  case object Reset                   extends BaseType

  final case class Probe(inner: BaseType, layer: Vector[String]) extends ProtocolInterface:
    require(layer.nonEmpty, "Probe layer path must be non-empty")
    require(layer.forall(DeclaredName.legal), s"Probe layer path segments must be legal names: ${layer.mkString("/")}")
    require(!containsFlipped(inner), "a Probe's referenced data cannot contain flipped fields")

  final case class Field(name: String, tpe: BaseType, flipped: Boolean = false):
    require(DeclaredName.legal(name), s"interface field name '$name' is not a legal name")

  given [T <: ProtocolInterface]: upickle.default.Writer[T] = upickle.default.writer[ujson.Value].comap(encode)

  private def encode(t: ProtocolInterface): ujson.Value = t match
    case Bundle(fields) =>
      ujson.Obj(
        "type"   -> ujson.Str("bundle"),
        "fields" -> ujson.Arr.from(fields.map { f =>
          ujson.Obj("name" -> ujson.Str(f.name), "tpe" -> encode(f.tpe), "flipped" -> ujson.Bool(f.flipped))
        })
      )
    case Vec(n, e)      => ujson.Obj("type" -> ujson.Str("vec"), "size" -> ujson.Num(n), "element" -> encode(e))
    case Bits(w)        => ujson.Obj("type" -> ujson.Str("bits"), "width" -> ujson.Num(w))
    case UInt(w)        => ujson.Obj("type" -> ujson.Str("uint"), "width" -> ujson.Num(w))
    case SInt(w)        => ujson.Obj("type" -> ujson.Str("sint"), "width" -> ujson.Num(w))
    case Analog(w)      => ujson.Obj("type" -> ujson.Str("analog"), "width" -> ujson.Num(w))
    case Bool           => ujson.Obj("type" -> ujson.Str("bool"))
    case Clock          => ujson.Obj("type" -> ujson.Str("clock"))
    case Reset          => ujson.Obj("type" -> ujson.Str("reset"))
    case ref: Probe =>
      ujson.Obj(
        "type"  -> ujson.Str("probe"),
        "inner" -> encode(ref.inner),
        "layer" -> upickle.default.writeJs(ref.layer)
      )

  private def containsFlipped(t: BaseType): Boolean = t match
    case Bundle(fields) => fields.exists(f => f.flipped || containsFlipped(f.tpe))
    case Vec(_, e)      => containsFlipped(e)
    case _              => false
