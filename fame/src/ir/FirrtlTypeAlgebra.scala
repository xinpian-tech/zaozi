// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.ir

import scala.collection.mutable

import org.llvm.circt.CAPI.firrtlTypeGetConstType
import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlBundleFieldApi, TypeApi as FirrtlTypeApi, given}
import org.llvm.mlir.CAPI.mlirTypeParseGet
import org.llvm.mlir.MlirType
import org.llvm.mlir.scalalib.capi.ir.{Context, Type, given}
import org.llvm.mlir.scalalib.capi.support.{*, given}

import java.lang.foreign.Arena

/** Structured metadata extracted from a FIRRTL reference type (`!firrtl.probe<T[, @L]>` or `!firrtl.rwprobe<T[, @L]>`).
  */
final case class FirrtlRefTypeInfo(
  inner:     Type,
  forceable: Boolean,
  layerPath: Vector[String])

/** Unified algebraic traversal & transformation over the closed FIRRTL type grammar (Ground / `Bundle` / `OpenBundle` /
  * `Vector` / `Ref`), guaranteeing that every pass handles `OpenBundle`, `Vector`, `Ref`, and `const.` uniformly
  * without per-pass string hacking.
  */
object FirrtlTypeAlgebra:

  private def printTypeRaw(
    tpe: Type
  )(
    using Arena
  ): String =
    val sb = new StringBuilder
    tpe.print(s => sb.append(s))
    sb.toString().trim

  private def parseFirrtlTypeOpt(
    text: String
  )(
    using Arena,
    Context
  ): Option[Type] =
    val seg = mlirTypeParseGet(summon[Arena], summon[Context].segment, text.toStringRef.segment)
    if MlirType.ptr(seg).address != 0L then Some(new Type(seg)) else None

  /** Single isolated bridge for upstream CIRCT's C-API gap (`FIRRTL.h` exposes `firrtlTypeIsARef` and
    * `firrtlTypeGet[Colored]Ref`, but not `firrtlTypeGetRefTarget`/`firrtlTypeIsRefForceable`/`firrtlTypeGetRefLayer`).
    * Parses the canonical `!firrtl.(rw)?probe<T[, @L1::@L2]>` grammar structurally and returns real MLIR `Type`s.
    */
  def inspectRef(
    tpe: Type
  )(
    using Arena,
    Context
  ): Option[FirrtlRefTypeInfo] =
    if !tpe.isRef then None
    else
      val printed = printTypeRaw(tpe)
      val ltIdx   = printed.indexOf('<')
      if ltIdx < 0 || !printed.endsWith(">") then None
      else
        val head      = printed.substring(0, ltIdx).trim
        val forceable = head.endsWith("rwprobe")
        val body      = printed.substring(ltIdx + 1, printed.length - 1)
        var depth     = 0
        var cut       = body.length
        var i         = 0
        while i < body.length && cut == body.length do
          body.charAt(i) match
            case '<'               => depth += 1
            case '>'               => depth -= 1
            case ',' if depth == 0 => cut = i
            case _                 => ()
          i += 1
        val innerRaw  = body.substring(0, cut).trim
        val layerRaw  = if cut < body.length then body.substring(cut + 1).trim else ""
        val layerPath =
          if layerRaw.isEmpty then Vector.empty
          else
            layerRaw
              .split("::")
              .iterator
              .map(_.trim.stripPrefix("@").stripPrefix("\"").stripSuffix("\""))
              .filter(_.nonEmpty)
              .toVector
        // Strip leading `const.` only if MLIR cannot parse `!firrtl.const.<T>` directly; if parsed, preserve `const`.
        val innerOpt  =
          parseFirrtlTypeOpt(s"!firrtl.$innerRaw").orElse {
            if innerRaw.startsWith("const.") then
              parseFirrtlTypeOpt(s"!firrtl.${innerRaw.stripPrefix("const.").trim}").map { base =>
                new Type(firrtlTypeGetConstType(summon[Arena], base.segment, true))
              }
            else None
          }
        innerOpt.map(inner => FirrtlRefTypeInfo(inner, forceable, layerPath))

  /** Constructs a FIRRTL reference type using native CIRCT C-API (`firrtlTypeGetRef` / `firrtlTypeGetColoredRef`). */
  def mkRef(
    info: FirrtlRefTypeInfo
  )(
    using Arena,
    Context
  ): Type =
    if info.layerPath.isEmpty then info.inner.getRef(info.forceable)
    else info.inner.getRef(info.forceable, info.layerPath)

  /** Preserves the `const.` qualifier of `orig` on `rebuilt` via native `firrtlTypeGetConstType`. */
  private[fame] def preserveConst(
    orig:    Type,
    rebuilt: Type
  )(
    using Arena
  ): Type =
    if orig.isConst && !rebuilt.isConst then new Type(firrtlTypeGetConstType(summon[Arena], rebuilt.segment, true))
    else rebuilt

  /** Total recursive catamorphism over FIRRTL types (`Ref`, `Vector`, `Bundle`, `OpenBundle`, and Ground types).
    *
    * Uses CIRCT's native `firrtlTypeGetBundle`, which automatically constructs an `OpenBundle` if any field is non-base
    * and a closed `Bundle` otherwise.
    */
  def transformType(
    tpe:     Type
  )(rewrite: Type => Option[Type]
  )(
    using Arena,
    Context
  ): Type =
    rewrite(tpe) match
      case Some(replaced) => replaced
      case None           =>
        if tpe.isRef then
          inspectRef(tpe) match
            case Some(info) =>
              val newInner = transformType(info.inner)(rewrite)
              if newInner.equal(info.inner) then tpe
              else mkRef(info.copy(inner = newInner))
            case None       => tpe
        else if tpe.isVector then
          val elem = tpe.getVectorElementType
          val newE = transformType(elem)(rewrite)
          if newE.equal(elem) then tpe
          else preserveConst(tpe, newE.getVector(tpe.getVectorElementNum.toInt))
        else if tpe.isBundle || tpe.isOpenBundle then
          val bfApi = summon[FirrtlBundleFieldApi]
          val n     = tpe.getBundleNumFields.toInt
          var chg   = false
          val flds  = Seq.tabulate(n) { i =>
            val f    = tpe.getBundleFieldByIndex(i)
            val oldT = f.getType
            val newT = transformType(oldT)(rewrite)
            if !newT.equal(oldT) then chg = true
            bfApi.createFirrtlBundleField(f.getName, f.getIsFlip, newT)
          }
          if chg then preserveConst(tpe, flds.getBundle) else tpe
        else tpe

  /** Recursively unwraps all non-forceable `!firrtl.probe<T[, @L]>` types into plain synthesizable `T` types and closes
    * any resulting `!firrtl.openbundle<...>` into a standard `!firrtl.bundle<...>`.
    */
  def unwrapProbes(
    tpe: Type
  )(
    using Arena,
    Context
  ): Type =
    if tpe.isRef then
      inspectRef(tpe) match
        case Some(info) if !info.forceable =>
          val innerBase =
            if info.inner.isConst then new Type(firrtlTypeGetConstType(summon[Arena], info.inner.segment, false))
            else info.inner
          unwrapProbes(innerBase)
        case _                             => tpe
    else if tpe.isVector then
      val elem = tpe.getVectorElementType
      val newE = unwrapProbes(elem)
      if newE.equal(elem) then tpe
      else preserveConst(tpe, newE.getVector(tpe.getVectorElementNum.toInt))
    else if tpe.isBundle || tpe.isOpenBundle then
      val bfApi = summon[FirrtlBundleFieldApi]
      val n     = tpe.getBundleNumFields.toInt
      var chg   = tpe.isOpenBundle
      val flds  = Seq.tabulate(n) { i =>
        val f    = tpe.getBundleFieldByIndex(i)
        val oldT = f.getType
        val newT = unwrapProbes(oldT)
        if !newT.equal(oldT) then chg = true
        bfApi.createFirrtlBundleField(f.getName, f.getIsFlip, newT)
      }
      if chg then preserveConst(tpe, flds.getBundle) else tpe
    else tpe

  /** Recursively checks whether any node in `tpe` satisfies `pred`. */
  def existsInType(
    tpe:  Type
  )(pred: Type => Boolean
  )(
    using Arena,
    Context
  ): Boolean =
    if pred(tpe) then true
    else if tpe.isRef then inspectRef(tpe).exists(info => existsInType(info.inner)(pred))
    else if tpe.isVector then existsInType(tpe.getVectorElementType)(pred)
    else if tpe.isBundle || tpe.isOpenBundle then
      val n = tpe.getBundleNumFields.toInt
      (0 until n).exists(i => existsInType(tpe.getBundleFieldByIndex(i).getType)(pred))
    else false

  /** Returns `true` iff `tpe` is or contains any forceable `!firrtl.rwprobe<...>`. */
  def containsForceableRef(
    tpe: Type
  )(
    using Arena,
    Context
  ): Boolean =
    existsInType(tpe)(t => t.isRef && inspectRef(t).exists(_.forceable))

  /** Collects every scalar/ground leaf `(hierarchicalPath, leafType)` inside `tpe` (traversing through `Ref`, `Vector`,
    * `Bundle`, and `OpenBundle`).
    */
  def collectLeaves(
    prefix: String,
    tpe:    Type
  )(
    using Arena,
    Context
  ): Vector[(String, Type)] =
    val out = mutable.ArrayBuffer.empty[(String, Type)]
    def go(p: String, t: Type): Unit =
      if t.isRef then inspectRef(t).foreach(info => go(p, info.inner))
      else if t.isVector then
        val n    = t.getVectorElementNum.toInt
        val elem = t.getVectorElementType
        for i <- 0 until n do go(s"$p[$i]", elem)
      else if t.isBundle || t.isOpenBundle then
        val n = t.getBundleNumFields.toInt
        for i <- 0 until n do
          val f = t.getBundleFieldByIndex(i)
          go(s"$p.${f.getName}", f.getType)
      else out += ((p, t))
    go(prefix, tpe)
    out.toVector
end FirrtlTypeAlgebra
