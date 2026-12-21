// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.passes

import scala.collection.mutable

import me.jiuyang.zaozi.fame.ir.{FirrtlIrUtils, FirrtlTypeAlgebra, InstanceGraph, ZaoziFirrtlPass}
import me.jiuyang.zaozi.fame.om.{FameCoercedResetRecord, FameOm}

import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlDirection, TypeApi as FirrtlTypeApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Context, Operation, OperationApi, Type, Value, given}
import org.llvm.mlir.scalalib.capi.support.given

import java.lang.foreign.Arena

/** Modern CIRCT / FAME Async-to-Sync Reset Coercion Pass (`--fame-coerce-async-reset`).
  *
  * Strictly scoped to the DUT root and its descendant subtree (never mutating host/wrapper modules above DUT):
  *   1. Recursively rewrites `!firrtl.asyncreset` and abstract `!firrtl.reset` inside scalars, `Bundle`, `OpenBundle`,
  *      `Vector`, and `Ref` types via [[FirrtlTypeAlgebra]] across DUT module ports, instances, wires, nodes,
  *      `subfield`/`opensubfield`/`subindex`/`subaccess`, and `firrtl.regreset` (stripping `resetType = AsyncReset`).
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
    "Recursively convert asyncreset/reset types (including Bundle/OpenBundle/Vector/Ref) to sync uint<1> inside DUT subtree and record FAME OM"

  private def containsAsyncOrAbstractReset(
    tpe: Type
  )(
    using Arena,
    Context
  ): Boolean =
    FirrtlTypeAlgebra.existsInType(tpe)(t => t.isAsyncReset || t.isReset)

  private def coerceType(
    tpe:    Type,
    u1Type: Type
  )(
    using Arena,
    Context
  ): Type =
    FirrtlTypeAlgebra.transformType(tpe) { t =>
      if t.isAsyncReset || t.isReset then Some(FirrtlTypeAlgebra.preserveConst(t, u1Type)) else None
    }

  private def collectResetLeafPaths(
    prefix: String,
    tpe:    Type,
    out:    mutable.ArrayBuffer[(String, String)]
  )(
    using Arena,
    Context
  ): Unit =
    for (path, leafT) <- FirrtlTypeAlgebra.collectLeaves(prefix, tpe) do
      if leafT.isAsyncReset then out += ((path, "AsyncReset"))
      else if leafT.isReset then out += ((path, "AbstractReset"))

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

    // 1. Pre-flight validation (ZERO IR mutation on rejection!)
    // 1a. Verify NO Verilog BlackBox (`firrtl.extmodule`) inside the DUT subtree exposes an asyncreset or abstract reset port!
    val dutExts = graph.subtreeExtModules(dutRoot)
    for extOp <- dutExts do
      val extName = FirrtlIrUtils.moduleName(extOp)
      for p <- FirrtlIrUtils.readPorts(extOp) do
        if containsAsyncOrAbstractReset(p.tpe) then
          throw new IllegalStateException(
            s"CoerceAsyncToSyncResetPass: Verilog BlackBox '$extName' inside DUT '$dutRoot' has asyncreset/abstract-reset port '${p.name}', which is forbidden under FAME-1 clock gating"
          )

    // 1b. Collect all firrtl.modules in the DUT subtree & reject mixed-ownership modules with async/abstract resets
    val dutMods        = graph.subtreePostorderModules(dutRoot)
    val dutModSet      = dutMods.map(FirrtlIrUtils.moduleName).toSet
    val outsideDutMods = graph.modulesInstantiatedOutside(dutRoot)
    for modOp <- dutMods do
      val mName = FirrtlIrUtils.moduleName(modOp)
      if mName != dutRoot && outsideDutMods.contains(mName) then
        val hasResetPort = FirrtlIrUtils.readPorts(modOp).exists(p => containsAsyncOrAbstractReset(p.tpe))
        val hasAsyncOp   = FirrtlIrUtils.walkPreOrder(modOp).exists { op =>
          val k = op.getName.str
          if k == "firrtl.regreset" then
            val rt = op.getAttributeByName("resetType")
            (!rt.isNull && FirrtlIrUtils.readIntegerAttr(rt).contains(1L)) ||
            (op.getNumOperands >= 2 && containsAsyncOrAbstractReset(op.getOperand(1).getType))
          else if k == "firrtl.asAsyncReset" || k == "firrtl.resetCast" then true
          else
            (0 until op.getNumResults.toInt).exists(i => containsAsyncOrAbstractReset(op.getResult(i.toLong).getType))
        }
        if hasResetPort || hasAsyncOp then
          throw new IllegalStateException(
            s"CoerceAsyncToSyncResetPass ($mName): module '$mName' is instantiated both inside DUT subtree '$dutRoot' and outside it; " +
              s"coercing its async/abstract reset ports/ops would break outside-DUT instances (specialize the module definition)"
          )

    // 1c. Reject instance_choice mixing DUT and non-DUT targets with async/abstract resets, and reject parent wrappers
    //     that touch composite Bundle/Vector/Probe async/abstract reset ports of `dutRoot` before mutating IR.
    for modOp <- FirrtlIrUtils.firrtlModules(circuit) do
      val inDut = dutModSet.contains(FirrtlIrUtils.moduleName(modOp))
      for
        op <- FirrtlIrUtils.walkPreOrder(modOp)
        if op.getName.str == "firrtl.instance" || op.getName.str == "firrtl.instance_choice"
      do
        val targets   = FirrtlIrUtils.instanceTargetModules(op)
        val anyInDut  = targets.exists(dutModSet.contains)
        val anyOutDut = targets.exists(t => !dutModSet.contains(t))
        val hasAnyRst =
          (0 until op.getNumResults.toInt).exists(i => containsAsyncOrAbstractReset(op.getResult(i.toLong).getType))
        if op.getName.str == "firrtl.instance_choice" && anyInDut && anyOutDut && hasAnyRst then
          throw new IllegalStateException(
            s"CoerceAsyncToSyncResetPass (${FirrtlIrUtils.moduleName(modOp)}): instance_choice '${op
                .getInherentAttributeByName("name")
                .stringAttrGetValue}' mixes DUT and outside-DUT target modules with async/abstract reset ports"
          )
        if !inDut && anyInDut then
          for i <- 0 until op.getNumResults.toInt do
            val res = op.getResult(i.toLong)
            val tpe = res.getType
            if containsAsyncOrAbstractReset(tpe) && !tpe.isAsyncReset && !tpe.isReset then
              throw new IllegalStateException(
                s"CoerceAsyncToSyncResetPass (${FirrtlIrUtils.moduleName(modOp)}): wrapper instantiates DUT port $i with composite Bundle/Vector/Probe async/abstract reset type; scalarize wrapper boundary before coercion"
              )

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
      val instsToRebuild   = mutable.ArrayBuffer.empty[(Operation, Vector[Type])]
      val regsToRebuild    = mutable.ArrayBuffer.empty[Operation]
      val specialToConvert = mutable.ArrayBuffer.empty[Operation]
      val castsToElide     = mutable.ArrayBuffer.empty[Operation]

      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        op.getName.str match
          case "firrtl.instance" | "firrtl.instance_choice" =>
            val targets = FirrtlIrUtils.instanceTargetModules(op)
            if targets.exists(dutModSet.contains) then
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

          case "firrtl.specialconstant" if op.getNumResults == 1 =>
            if containsAsyncOrAbstractReset(op.getResult(0).getType) then specialToConvert += op

          case "firrtl.asAsyncReset" | "firrtl.resetCast" if op.getNumOperands == 1 && op.getNumResults == 1 =>
            castsToElide += op

          case "firrtl.asUInt" if op.getNumOperands == 1 && op.getNumResults == 1 =>
            if op.getOperand(0).getType.isAsyncReset || op.getOperand(0).getType.isReset then castsToElide += op

          case _ =>
            for i <- 0 until op.getNumResults.toInt do
              val res = op.getResult(i.toLong)
              if containsAsyncOrAbstractReset(res.getType) then res.setType(coerceType(res.getType, u1Type))
      }

      // Convert `firrtl.specialconstant` (valid only for clock/reset/asyncreset) into `firrtl.constant` of coerced UInt<1>
      for spOp <- specialToConvert do
        val oldRes  = spOp.getResult(0)
        val newTpe  = coerceType(oldRes.getType, u1Type)
        val valAttr = spOp.getInherentAttributeByName("value")
        val bitVal  = if !valAttr.isNull && valAttr.isBool && valAttr.boolAttrGetValue then BigInt(1) else BigInt(0)
        val naApi   = summon[org.llvm.mlir.scalalib.capi.ir.NamedAttributeApi]
        val constOp = summon[OperationApi].operationCreate(
          name = "firrtl.constant",
          location = spOp.getLocation,
          namedAttributes = Seq(
            naApi.namedAttributeGet("value".identifierGet, bitVal.toLong.integerAttrGet(1.integerTypeUnsignedGet))
          ),
          resultsTypes = Some(Seq(newTpe))
        )
        spOp.getBlock.insertOwnedOperationBefore(spOp, constOp)
        oldRes.replaceAllUsesOfWith(constOp.getResult(0))
        spOp.removeFromParent()
        spOp.destroy()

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
        else if !src.isNull && !res.isNull &&
          (castOp.getName.str == "firrtl.asAsyncReset" || castOp.getName.str == "firrtl.resetCast")
        then
          // Operand is a non-UInt 1-bit type (e.g. `!firrtl.sint<1>` or `!firrtl.clock`): replace with `firrtl.asUInt`
          // rather than mutating `asAsyncReset`'s result type to `!firrtl.uint<1>` (which is illegal MLIR)!
          val dstTpe = FirrtlTypeAlgebra.preserveConst(src.getType, u1Type)
          val asUInt = summon[OperationApi].operationCreate(
            name = "firrtl.asUInt",
            location = castOp.getLocation,
            resultsTypes = Some(Seq(dstTpe)),
            operands = Seq(src)
          )
          castOp.getBlock.insertOwnedOperationBefore(castOp, asUInt)
          res.replaceAllUsesOfWith(asUInt.getResult(0))
          castOp.removeFromParent()
          castOp.destroy()
        else if !res.isNull && containsAsyncOrAbstractReset(res.getType) then
          res.setType(coerceType(res.getType, u1Type))

    // 5. If DUT is nested below a wrapper (dutRoot != top), keep parent's `firrtl.instance` / `firrtl.instance_choice`
    //    of DUT type-consistent and bridge ALL wrapper boundary consumers (`connect`, `matchingconnect`, `node`,
    //    `regreset`, `mux`, `ref.send`, etc.) cleanly!
    for modOp <- FirrtlIrUtils.firrtlModules(circuit) if !dutModSet.contains(FirrtlIrUtils.moduleName(modOp)) do
      val parentInsts = mutable.ArrayBuffer.empty[(Operation, Vector[Type], Vector[Type], Vector[Int])]
      FirrtlIrUtils.walkPreOrder(modOp).foreach { op =>
        val opKind = op.getName.str
        if opKind == "firrtl.instance" || opKind == "firrtl.instance_choice" then
          val targets = FirrtlIrUtils.instanceTargetModules(op)
          if targets.exists(dutModSet.contains) then
            val n        = op.getNumResults.toInt
            val oldTypes = Vector.tabulate(n)(i => op.getResult(i.toLong).getType)
            val changed  = oldTypes.zipWithIndex.collect { case (t, idx) if containsAsyncOrAbstractReset(t) => idx }
            if changed.nonEmpty then parentInsts += ((op, oldTypes, oldTypes.map(coerceType(_, u1Type)), changed))
      }
      for (instOp, oldTypes, newTypes, changedIdxs) <- parentInsts do
        val portDirs     = FirrtlIrUtils.readPortDirections(instOp)
        val blk          = instOp.getBlock
        val loc          = instOp.getLocation
        val opKind       = instOp.getName.str
        val namedAttrApi = summon[org.llvm.mlir.scalalib.capi.ir.NamedAttributeApi]
        val attrs        = mutable.ArrayBuffer.empty[org.llvm.mlir.scalalib.capi.ir.NamedAttribute]
        for k <- Seq(
                   "moduleName",
                   "moduleNames",
                   "caseNames",
                   "name",
                   "nameKind",
                   "portDirections",
                   "portNames",
                   "annotations",
                   "portAnnotations",
                   "domainInfo",
                   "layers",
                   "inner_sym",
                   "lowerToBind"
                 )
        do
          val a = instOp.getInherentAttributeByName(k)
          if !a.isNull then attrs += namedAttrApi.namedAttributeGet(k.identifierGet, a)

        val newInst = summon[OperationApi].operationCreate(
          name = opKind,
          location = loc,
          namedAttributes = attrs.toSeq,
          resultsTypes = Some(newTypes)
        )
        blk.insertOwnedOperationBefore(instOp, newInst)

        val changedSet     = changedIdxs.toSet
        val changedInByPtr = mutable.HashMap.empty[Long, (Value, Type)]
        for i <- 0 until oldTypes.size do
          val oldRes = instOp.getResult(i.toLong)
          val newRes = newInst.getResult(i.toLong)
          if changedSet.contains(i) && portDirs(i) == FirrtlDirection.Out then
            // Bridge output reset port once right after `newInst` so every consumer (connect, node, regreset, mux,
            // ref.send, etc.) keeps seeing the original `asyncreset`/`reset` type!
            val oldT     = oldTypes(i)
            val castName = if oldT.isAsyncReset then "firrtl.asAsyncReset" else "firrtl.resetCast"
            val castOp   = summon[OperationApi].operationCreate(
              name = castName,
              location = loc,
              resultsTypes = Some(Seq(oldT)),
              operands = Seq(newRes)
            )
            blk.insertOwnedOperationBefore(instOp, castOp)
            oldRes.replaceAllUsesOfWith(castOp.getResult(0))
          else
            oldRes.replaceAllUsesOfWith(newRes)
            if changedSet.contains(i) then changedInByPtr(FirrtlIrUtils.valueKey(newRes)) = (newRes, oldTypes(i))

        instOp.removeFromParent()
        instOp.destroy()

        // Bridge all connects driving changed input reset ports (asyncreset/reset -> UInt<1>) AND any wrapper
        // read-backs consuming the coerced input port (UInt<1> -> original asyncreset/reset)!
        if changedInByPtr.nonEmpty then
          val allWrapperOps = FirrtlIrUtils.walkPreOrder(modOp)
          val readBackCasts = mutable.HashMap.empty[Long, Value]
          val afterNewInst  =
            val nxt = newInst.getNextInBlock
            if nxt.isNull then None else Some(nxt)
          def readBackCastFor(ptr: Long): Value =
            readBackCasts.getOrElseUpdate(
              ptr, {
                val (newRes, oldT) = changedInByPtr(ptr)
                val castName       = if oldT.isAsyncReset then "firrtl.asAsyncReset" else "firrtl.resetCast"
                val castOp         = summon[OperationApi].operationCreate(
                  name = castName,
                  location = loc,
                  resultsTypes = Some(Seq(oldT)),
                  operands = Seq(newRes)
                )
                afterNewInst match
                  case Some(nxt) => blk.insertOwnedOperationBefore(nxt, castOp)
                  case None      => blk.appendOwnedOperation(castOp)
                castOp.getResult(0)
              }
            )

          val connOps = mutable.ArrayBuffer.empty[Operation]
          for op <- allWrapperOps do
            val nm       = op.getName.str
            val isConn   = (nm == "firrtl.matchingconnect" || nm == "firrtl.connect") && op.getNumOperands >= 2
            if isConn && changedInByPtr.contains(FirrtlIrUtils.valueKey(op.getOperand(0))) then connOps += op
            // Check every operand that is NOT an LHS connect destination for read-backs of a coerced input port
            val startIdx = if isConn && changedInByPtr.contains(FirrtlIrUtils.valueKey(op.getOperand(0))) then 1 else 0
            for opIdx <- startIdx until op.getNumOperands.toInt do
              val key = FirrtlIrUtils.valueKey(op.getOperand(opIdx.toLong))
              if changedInByPtr.contains(key) then op.setOperand(opIdx.toLong, readBackCastFor(key))

          for cOp <- connOps do
            val lhs  = cOp.getOperand(0)
            val rhs  = cOp.getOperand(1)
            val lhsT = lhs.getType
            val rhsT = rhs.getType
            if !lhsT.equal(rhsT) && (rhsT.isAsyncReset || rhsT.isReset) then
              val cBlk   = cOp.getBlock
              val cLoc   = cOp.getLocation
              val castOp = summon[OperationApi].operationCreate(
                name = "firrtl.asUInt",
                location = cLoc,
                resultsTypes = Some(Seq(FirrtlTypeAlgebra.preserveConst(rhsT, u1Type))),
                operands = Seq(rhs)
              )
              cBlk.insertOwnedOperationBefore(cOp, castOp)
              FirrtlIrUtils.emitConnect(cBlk, lhs, castOp.getResult(0), cLoc, before = Some(cOp))
              cOp.removeFromParent()
              cOp.destroy()

    // 6. Align FAME OM with all coerced resets
    if omRecords.nonEmpty then
      FameOm.updateCircuit(circuit) { snap =>
        snap.copy(
          dutName = dutRoot,
          coercedResets = (snap.coercedResets ++ omRecords.toVector).distinct
        )
      }
end CoerceAsyncToSyncResetPass
