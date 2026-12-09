package me.jiuyang.syntheke

/** The shape of a wrapper's public data interface, used when placing or forwarding its boundaries. */
sealed trait BoundaryShape[A]:
  private[syntheke] def boundaries(value: A): Vector[Boundary[?]]

  /** Each replacement has the same protocol and direction as the original boundary. */
  private[syntheke] def mapBoundaries(value: A)(replace: Boundary[?] => Boundary[?]): A

object BoundaryShape:
  private def single[B <: Boundary[?]]: BoundaryShape[B] = new BoundaryShape[B]:
    private[syntheke] def boundaries(value: B):                                         Vector[Boundary[?]] = Vector(value)
    private[syntheke] def mapBoundaries(value: B)(replace: Boundary[?] => Boundary[?]): B                   =
      replace(value).asInstanceOf[B]

  given inwardBoundary[P <: Protocol]:  BoundaryShape[InwardBoundary[P]]  = single
  given outwardBoundary[P <: Protocol]: BoundaryShape[OutwardBoundary[P]] = single

  given vector[A](
    using element: BoundaryShape[A]
  ): BoundaryShape[Vector[A]] with
    private[syntheke] def boundaries(value: Vector[A]):                                         Vector[Boundary[?]] = value.flatMap(element.boundaries)
    private[syntheke] def mapBoundaries(value: Vector[A])(replace: Boundary[?] => Boundary[?]): Vector[A]           =
      value.map(element.mapBoundaries(_)(replace))

  inline given product[A <: Product](
    using m: scala.deriving.Mirror.ProductOf[A]
  ): BoundaryShape[A] =
    productEvidence(m, elements[m.MirroredElemTypes])

  private def productEvidence[A <: Product](m: scala.deriving.Mirror.ProductOf[A], fields: List[BoundaryShape[?]])
    : BoundaryShape[A] =
    new BoundaryShape[A]:
      private[syntheke] def boundaries(value: A):                                         Vector[Boundary[?]] =
        fields
          .zip(value.productIterator.toList)
          .toVector
          .flatMap((field, item) => field.asInstanceOf[BoundaryShape[Any]].boundaries(item))
      private[syntheke] def mapBoundaries(value: A)(replace: Boundary[?] => Boundary[?]): A                   =
        val values = fields.zip(value.productIterator.toList).map { (field, item) =>
          field.asInstanceOf[BoundaryShape[Any]].mapBoundaries(item)(replace)
        }
        m.fromProduct(Tuple.fromArray(values.toArray))

  private inline def elements[T <: Tuple]: List[BoundaryShape[?]] =
    import scala.compiletime.{erasedValue, summonInline}
    inline erasedValue[T] match
      case _: EmptyTuple => Nil
      case _: (h *: t)   => summonInline[BoundaryShape[h]] :: elements[t]
