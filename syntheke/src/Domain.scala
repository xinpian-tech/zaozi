package me.jiuyang.syntheke

import scala.compiletime.deferred
import upickle.default.{writeJs, Writer}

/** A domain category whose name is exported as `kind`. */
trait DomainKind(val name: String):
  type Properties <: DomainProperties
  protected given propertiesWriter: Writer[Properties] = deferred

  /** Implement this kind's properties with a named type, such as a case class or enum. */
  trait DomainProperties:
    this: Properties =>

    /** Declare a fresh domain in the current wrapper, named after its `val`. */
    final def declare(
      using context: WrapperScope,
      name:          sourcecode.Name,
      file:          sourcecode.File,
      line:          sourcecode.Line
    ): DomainRef[DomainKind.this.type] = context.declareDomain(DomainKind.this, name.value, this, (file, line))

  def mapDomains(properties: Properties)(f: DomainMap): Properties = properties

  private[syntheke] final def encodeProperties(properties: Properties): ujson.Value = writeJs(properties)

  /** A domain input named after its `val`. Each instance binds the inputs used by its wrapper. */
  final def input(
    using name: sourcecode.Name,
    file:       sourcecode.File,
    line:       sourcecode.Line
  ): DomainInput[this.type] =
    val loc = (file, line)
    DeclaredName.check(name.value, "domain input", loc)
    new DomainInput(this, DomainId(ModuleId.root, name.value), loc)

type DomainMap = [K <: DomainKind] => DomainRef[K] => DomainRef[K]

sealed abstract class DomainRef[K <: DomainKind] private[syntheke] (
  val id: DomainId,
  private[syntheke] val loc: SourceLoc):
  val kind: K

  /** Available after this reference and any domains in its properties have been bound. */
  def properties: Option[kind.Properties]

  private[syntheke] def references: Vector[DomainRef[?]]
  override def toString:            String = id.toString

object DomainRef:
  given [R <: DomainRef[?]]: Writer[R] = upickle.default.writer[DomainId].comap(_.id)

  private[syntheke] def referencedBy(visit: DomainMap => Any): Vector[DomainRef[?]] =
    val named = Vector.newBuilder[DomainRef[?]]
    visit([K <: DomainKind] => (domain: DomainRef[K]) => { named += domain; domain })
    named.result().distinct

private[syntheke] final class DeclaredDomain[K <: DomainKind](
  val kind: K,
  id0:      DomainId,
  loc0:     SourceLoc
)(val declaration: kind.Properties)
    extends DomainRef[K](id0, loc0):
  final lazy val references = DomainRef.referencedBy(kind.mapDomains(declaration))
  final lazy val properties: Option[kind.Properties] =
    Option.when(references.forall(_.properties.isDefined))(declaration)

/** A domain supplied by the parent of each instance. */
final class DomainInput[K <: DomainKind] private[syntheke] (val kind: K, id0: DomainId, loc0: SourceLoc)
    extends DomainRef[K](id0, loc0):
  def bind(actual: DomainRef[K]): DomainBinding = new DomainBinding(this, actual)
  def properties = None
  private[syntheke] def references = Vector.empty

final class DomainBinding private[syntheke] (
  private[syntheke] val input:  DomainInput[?],
  private[syntheke] val actual: DomainRef[?])
