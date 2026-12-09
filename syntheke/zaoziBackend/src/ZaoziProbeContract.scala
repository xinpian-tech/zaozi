package me.jiuyang.syntheke.zaozi

import me.jiuyang.syntheke.*
import me.jiuyang.zaozi.Generator
import me.jiuyang.zaozi.syntheke.PublicProbes
import me.jiuyang.zaozi.valuetpe.*

/** A Syntheke contract for Zaozi probe fields that read as `T`. */
final class ZaoziProbeContract[T <: Data & CanProbe] extends ProbeContract[Probe[T]]:
  /** Select the public field to publish for each negotiated instance of this generator. */
  def from(
    generator: Generator[?, ?, ?, ?]
  )(select:    (generator.TPARAM, generator.TPROBE) => Option[BundleField[RProbe[T]]]
  ): ProbeSelector[generator.TPARAM] =
    new ProbeSelector((fp, declaration) =>
      declaration match
        case source: ZaoziProbeDeclaration if source.generator eq generator =>
          select(fp, source.declaration.asInstanceOf[generator.TPROBE]) match
            case None                                                        => Right(None)
            case Some(field) if PublicProbes.owns(source.declaration, field) =>
              val dataType = PublicProbes.dataType(field.dataType)
              Right(Some(selected(field.name)((id, port) => new Probe(id, this, port, dataType))))
            case Some(field)                                                 =>
              Left(s"'${field.name}' is not a field of this generator's public Probe declaration")
        case _ => Left("Probe selector belongs to a different generator implementation")
    )
