// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.ir

import org.llvm.circt.CAPI.mlirGetDialectHandle__firrtl__
import org.llvm.mlir.CAPI.mlirTypeIDCreate
import org.llvm.mlir.scalalib.capi.ir.{Context, DialectHandle, Operation, given}
import org.llvm.mlir.scalalib.capi.pass.{ExternalPass, Pass, PassApi, PassManagerApi, given}
import org.llvm.mlir.scalalib.capi.support.{TypeID, given}

import java.lang.foreign.Arena

/** Base abstraction for every independent FireSim / Golden Gate MLIR ExternalPass in Zaozi.
  *
  * Each pass wraps itself as a true MLIR `ExternalPass` (`mlirCreateExternalPass`), so it can be:
  *   - executed standalone on any `builtin.module` or `firrtl.circuit` via [[runStandalone]];
  *   - composed arbitrarily inside an MLIR `PassManager` alongside CIRCT's built-in `firtool` passes via
  *     [[addToPassManager]] or [[toMlirPass]].
  */
trait ZaoziFirrtlPass:
  def passName:        String
  def passArgument:    String
  def passDescription: String

  /** MLIR anchor operation name (defaults to `"firrtl.circuit"`). */
  def targetOpName: String = "firrtl.circuit"

  /** Transforms the anchored MLIR operation in place. */
  def runOnOperation(
    op: Operation
  )(
    using Arena,
    Context
  ): Unit

  /** Materializes this pass as an MLIR `Pass` owned by the caller or transferred to a `PassManager`. */
  final def toMlirPass(
    using arena: Arena,
    context:     Context
  ): Pass =
    // Allocate a unique 8-byte aligned token in an auto-managed Arena so MLIR's multi-threaded pass cloning &
    // destruction can never double-close the TypeID memory segment.
    val idToken       = Arena.ofAuto().allocate(8L, 8L)
    val passId        = TypeID(mlirTypeIDCreate(arena, idToken))
    val firrtlDialect = DialectHandle(mlirGetDialectHandle__firrtl__(arena))
    summon[PassApi].createExternalPass(
      passId = passId,
      name = passName,
      argument = passArgument,
      description = passDescription,
      opName = targetOpName,
      dependentDialects = Seq(firrtlDialect),
      constructCallback = () => (),
      destructCallback = () => (),
      initializeCallback = None,
      cloneCallback = () => (),
      runCallback = (op: Operation, _: ExternalPass) =>
        val scoped = Arena.ofConfined()
        try
          given Arena   = scoped
          given Context = op.getContext
          runOnOperation(op)
        finally scoped.close()
    )

  /** Appends this pass to `pm`, nesting automatically under [[targetOpName]] when targeting a circuit/module op. */
  final def addToPassManager(
    pm: org.llvm.mlir.scalalib.capi.pass.PassManager
  )(
    using Arena,
    Context
  ): Unit =
    if targetOpName == "builtin.module" || targetOpName.isEmpty then pm.addOwnedPass(toMlirPass)
    else pm.getNestedUnder(targetOpName).addOwnedPass(toMlirPass)

  /** Runs this pass standalone on `rootOp` (typically `builtin.module` or `firrtl.circuit`) with MLIR verifier enabled.
    */
  final def runStandalone(
    rootOp: Operation
  )(
    using Arena,
    Context
  ): Unit =
    require(!rootOp.isNull, s"Cannot run pass '$passName' ($passArgument) on null MLIR Operation (parse failed?)")
    val pm = summon[PassManagerApi].passManagerCreate
    try
      pm.enableVerifier(true)
      val rootName = rootOp.getName.str
      if rootName == targetOpName || targetOpName.isEmpty then pm.addOwnedPass(toMlirPass)
      else pm.getNestedUnder(targetOpName).addOwnedPass(toMlirPass)
      val res      = pm.runOnOp(rootOp)
      if res.failed then
        throw new IllegalStateException(s"Pass '$passName' ($passArgument) failed MLIR execution or verification")
    finally pm.destroy()
end ZaoziFirrtlPass
