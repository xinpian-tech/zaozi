// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, InstanceGraph, ZaoziFirrtlPass}
import me.jiuyang.zaozi.fame.om.{FameCoercedResetRecord, FameOm}

import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlBundleFieldApi, TypeApi as FirrtlTypeApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, Operation, OperationApi, Type, given}

import java.lang.foreign.Arena

/** Modern CIRCT / FAME Async-to-Sync Reset Coercion Pass (`--fame-coerce-async-reset`).
  *
  * Strictly scoped to the DUT root and its descendant subtree (never mutating host/wrapper modules above DUT):
  *   1. Recursively rewrites `!firrtl.asyncreset` and abstract `!firrtl.reset` inside scalars, `Bundle`, and `Vector`
  *      types across DUT module ports, instances, wires, nodes, `subfield`/`subindex`/`subaccess`, and
  *      `firrtl.regreset` (stripping the `resetType = AsyncReset` inherent property).
  *   2. Rejects any `firrtl.extmodule` (Verilog BlackBox) inside the DUT subtree that exposes an `asyncreset` port
  *      (since blackbox async resets cannot be made synchronous under FAME-1 `BUFGCE` clock gating).
  *   3. Records all coerced reset ports/paths in FAME OM (`@FameCoercedReset`) so downstream tooling and drivers stay
  *      aligned.
  */
final class CoerceAsyncToSyncResetPass(
  dutModuleName: Option[String] = None)
    extends ZaoziFirrtlPass:
  val passName:        String = "FameCoerceAsyncToSyncReset"
  val passArgument:    String = "fame-coerce-async-reset"
  val passDescription: String =
    "Recursively convert asyncreset/reset types (including Bundle/Vector) to sync uint<1> inside DUT subtree and record FAME OM"

  private def containsAsyncReset(
    tpe: Type
  )(
    using Arena
  ): Boolean =
    if tpe.isAsyncReset then true
    else if tpe.isVector then containsAsyncReset(tpe.getVectorElementType)
    else if tpe.isBundle then
      val n = tpe.getBundleNumFields.toInt
      (0 until n).exists(i => containsAsyncReset(tpe.getBundleFieldByIndex(i).getType))
    else false

  private def containsAsyncOrAbstractReset(
    tpe: Type
  )(
    using Arena
  ): Boolean =
    if tpe.isAsyncReset || tpe.isReset then true
    else if tpe.isVector then containsAsyncOrAbstractReset(tpe.getVectorElementType)
    else if tpe.isBundle then
      val n = tpe.getBundleNumFields.toInt
      (0 until n).exists(i => containsAsyncOrAbstractReset(tpe.getBundleFieldByIndex(i).getType))
    else false

  /** Recursively rewrites `!firrtl.asyncreset` and `!firrtl.reset` inside scalar, `Bundle`, and `Vector` types. */
  private def coerceType(
    tpe:    Type,
    u1Type: Type
  )(
    using Arena,
    Context
  ): Type =
    if tpe.isAsyncReset || tpe.isReset then u1Type
    else if tpe.isVector then
      val elem = tpe.getVectorElementType
      val newE = coerceType(elem, u1Type)
      if newE.equal(elem) then tpe else newE.getVector(tpe.getVectorElementNum.toInt)
    else if tpe.isBundle then
      val bfApi = summon[FirrtlBundleFieldApi]
      val n     = tpe.getBundleNumFields.toInt
      var chg   = false
      val flds  = Seq.tabulate(n) { i =>
        val f    = tpe.getBundleFieldByIndex(i)
        val oldT = f.getType
        val newT = coerceType(oldT, u1Type)
        if !newT.equal(oldT) then chg = true
        bfApi.createFirrtlBundleField(f.getName, f.getIsFlip, newT)
      }
      if chg then flds.getBundle else tpe
    else tpe

  /** Collects every `(portPath, originalKind)` leaf that was coerced inside `tpe` for FAME OM reporting. */
  private def collectResetLeafPaths(
    prefix: String,
    tpe:    Type,
    out:    mutable.ArrayBuffer[(String, String)]
  )(
    using Arena
  ): Unit =
    if tpe.isAsyncReset then out += ((prefix, "AsyncReset"))
    else if tpe.isReset then out += ((prefix, "AbstractReset"))
    else if tpe.isVector then
      val n = tpe.getVectorElementNum.toInt
      for i <- 0 until n do collectResetLeafPaths(s"$prefix[$i]", tpe.getVectorElementType, out)
    else if tpe.isBundle then
      val n = tpe.getBundleNumFields.toInt
      for i <- 0 until n do
        val f = tpe.getBundleFieldByIndex(i)
        collectResetLeafPaths(s"$prefix.${f.getName}", f.getType, out)

  override def runOnOperation(
    circuit: Operation
  )(
    using Arena,
    Context
  ): Unit =
    val graph   = InstanceGraph.build(circuit)
    val omSnap  = FameOm.readFromCircuit(circuit)
    val dutRoot = dutModuleName
      .orElse(Option.when(omSnap.dutName.nonEmpty)(omSnap.dutName))
      .getOrElse(graph.topName)
    val u1Type  = 1.getUInt

    // 1. Verify NO Verilog BlackBox (`firrtl.extmodule`) inside the DUT subtree exposes an asyncreset port!
    val dutExts = graph.subtreeExtModules(dutRoot)
    for extOp <- dutExts do
      val extName = FirrtlIrUtils.moduleName(extOp)
      for p <- FirrtlIrUtils.readPorts(extOp) do
        if containsAsyncReset(p.tpe) then
          throw new IllegalStateException(
            s"CoerceAsyncToSyncResetPass: Verilog BlackBox '$extName' inside DUT '$dutRoot' has asyncreset port '${p.name}', which is forbidden under FAME-1 clock gating"
          )

    // 2. Collect all firrtl.modules in the DUT subtree
    val dutMods   = graph.subtreePostorderModules(dutRoot)
    val dutModSet = dutMods.map(FirrtlIrUtils.moduleName).toSet
    val omRecords = mutable.ArrayBuffer.empty[FameCoercedResetRecord]

    // 3. Rewrite ports on DUT subtree modules (recursively through Bundle/Vector) and record coerced paths in OM
    for modOp <- dutMods do
      val mName = FirrtlIrUtils.moduleName(modOp)
      for p <- FirrtlIrUtils.readPorts(modOp) do
        if containsAsyncOrAbstractReset(p.tpe) then
          val leaves = mutable.ArrayBuffer.empty[(String, String)]
          collectResetLeafPaths(p.name, p.tpe, leaves)
          for (path, origKind) <- leaves do omRecords += FameCoercedResetRecord(mName, path, origKind)
          FirrtlIrUtils.setModulePortType(modOp, p.index, coerceType(p.tpe, u1Type))

    // 4. Rewrite ops inside DUT subtree modules
    for modOp <- dutMods do
      val instsToRebuild = mutable.ArrayBuffer.empty[(Operation, Vector[Type])]
      val regsToRebuild  = mutable.ArrayBuffer.empty[Operation]
      val castsToElide   = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.instance" =>
            val n        = op.getNumResults.toInt
            val oldTypes = Vector.tabulate(n)(i => op.getResult(i.toLong).getType)
            if oldTypes.exists(containsAsyncOrAbstractReset) then
              instsToRebuild += ((op, oldTypes.map(coerceType(_, u1Type))))

          case "firrtl.regreset" =>
            val rtAttr = op.getAttributeByName("resetType")
            if !rtAttr.isNull then regsToRebuild += op
            for i <- 0 until op.getNumResults.toInt do
              val res = op.getResult(i.toLong)
              if containsAsyncOrAbstractReset(res.getType) then res.setType(coerceType(res.getType, u1Type))

          case "firrtl.asAsyncReset" | "firrtl.resetCast" if op.getNumOperands == 1 && op.getNumResults == 1 =>
            castsToElide += op

          case "firrtl.asUInt" if op.getNumOperands == 1 && op.getNumResults == 1 =>
            if op.getOperand(0).getType.isAsyncReset || op.getOperand(0).getType.isReset then castsToElide += op

          case _ =>
            for i <- 0 until op.getNumResults.toInt do
              val res = op.getResult(i.toLong)
              if containsAsyncOrAbstractReset(res.getType) then res.setType(coerceType(res.getType, u1Type))
      }

      // Rebuild firrtl.regreset without the `resetType = AsyncReset` inherent property
      for regOp <- regsToRebuild do
        val block       = regOp.getBlock
        val loc         = regOp.getLocation
        val operands    = Seq.tabulate(regOp.getNumOperands.toInt)(i => regOp.getOperand(i.toLong))
        val resultTypes = Seq.tabulate(regOp.getNumResults.toInt)(i => regOp.getResult(i.toLong).getType)
        val attrs       = mutable.ArrayBuffer.empty[org.llvm.mlir.scalalib.capi.ir.NamedAttribute]
        for i <- 0 until regOp.getNumAttributes.toInt do
          val na = regOp.getAttribute(i.toLong)
          if na.name.str != "resetType" then attrs += na
        val newReg      = summon[OperationApi].operationCreate(
          name = "firrtl.regreset",
          location = loc,
          resultsTypes = Some(resultTypes),
          operands = operands,
          namedAttributes = attrs.toSeq
        )
        block.insertOwnedOperationBefore(regOp, newReg)
        for i <- 0 until regOp.getNumResults.toInt do
          regOp.getResult(i.toLong).replaceAllUsesOfWith(newReg.getResult(i.toLong))
        regOp.removeFromParent()
        regOp.destroy()

      for (instOp, newTypes) <- instsToRebuild do FirrtlIrUtils.rebuildInstanceWithPortTypes(instOp, newTypes)

      for castOp <- castsToElide do
        val src = castOp.getOperand(0)
        val res = castOp.getResult(0)
        if !src.isNull && !res.isNull && src.getType.isEquivalentTo(u1Type, requireSameWidths = true) then
          res.replaceAllUsesOfWith(src)
          castOp.removeFromParent()
          castOp.destroy()
        else if !res.isNull && containsAsyncOrAbstractReset(res.getType) then
          res.setType(coerceType(res.getType, u1Type))

    // 5. If DUT is nested below a wrapper (dutRoot != top), keep parent's `firrtl.instance` of DUT type-consistent
    for modOp <- FirrtlIrUtils.firrtlModules(circuit) if !dutModSet.contains(FirrtlIrUtils.moduleName(modOp)) do
      val parentInsts = mutable.ArrayBuffer.empty[(Operation, Vector[Type])]
      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        if op.getName.str == "firrtl.instance" then
          val target = op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue
          if dutModSet.contains(target) then
            val n        = op.getNumResults.toInt
            val oldTypes = Vector.tabulate(n)(i => op.getResult(i.toLong).getType)
            if oldTypes.exists(containsAsyncOrAbstractReset) then
              parentInsts += ((op, oldTypes.map(coerceType(_, u1Type))))
      }
      for (instOp, newTypes) <- parentInsts do FirrtlIrUtils.rebuildInstanceWithPortTypes(instOp, newTypes)

    // 6. Align FAME OM with all coerced resets
    if omRecords.nonEmpty then
      FameOm.updateCircuit(circuit) { snap =>
        snap.copy(
          dutName = dutRoot,
          coercedResets = (snap.coercedResets ++ omRecords.toVector).distinct
        )
      }
end CoerceAsyncToSyncResetPass
