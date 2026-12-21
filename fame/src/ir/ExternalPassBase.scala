// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.ir

import org.llvm.circt.CAPI.{
  mlirGetDialectHandle__firrtl__,
  mlirGetDialectHandle__hw__,
  mlirGetDialectHandle__ltl__,
  mlirGetDialectHandle__om__,
  mlirGetDialectHandle__sv__,
  mlirGetDialectHandle__verif__
}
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

  /** Materializes this pass as an MLIR `Pass` owned by the caller.
    *
    * Ownership contract: callers MUST either transfer ownership to a `PassManager` via `addOwnedPass` (whose
    * `pm.destroy()` closes the internal shared callback arena) or explicitly call `pass.destroy()` in a `finally`
    * block; prefer [[addToPassManager]] or [[withMlirPass]].
    */
  final def toMlirPass(
    using arena: Arena,
    context:     Context
  ): Pass =
    // Use an immortal per-pass-class 8-byte aligned token in Arena.global() so MLIR's TypeID pointer
    // remains uniquely valid across pass cloning, multi-threaded execution, and JVM GC cycles.
    val idToken = ZaoziFirrtlPass.typeIdTokenFor(this.getClass)
    val passId  = TypeID(mlirTypeIDCreate(arena, idToken))
    val deps    = Seq(
      DialectHandle(mlirGetDialectHandle__firrtl__(arena)),
      DialectHandle(mlirGetDialectHandle__hw__(arena)),
      DialectHandle(mlirGetDialectHandle__ltl__(arena)),
      DialectHandle(mlirGetDialectHandle__verif__(arena)),
      DialectHandle(mlirGetDialectHandle__om__(arena)),
      DialectHandle(mlirGetDialectHandle__sv__(arena))
    )
    summon[PassApi].createExternalPass(
      passId = passId,
      name = passName,
      argument = passArgument,
      description = passDescription,
      opName = targetOpName,
      dependentDialects = deps,
      constructCallback = () => (),
      destructCallback = () => (),
      initializeCallback = None,
      cloneCallback = () => (),
      runCallback = (op: Operation, _: ExternalPass) =>
        // Serialize invocation on `this` in case a multithreaded PassManager dispatches multiple circuits concurrently.
        this.synchronized {
          val scoped = Arena.ofConfined()
          try
            given Arena   = scoped
            given Context = op.getContext
            runOnOperation(op)
          finally scoped.close()
        }
    )

  /** Ownership-tracking handle for an MLIR `Pass` created inside [[withMlirPass]].
    *
    * Call [[transferOwnership]] (or [[addTo]]) to hand ownership to a `PassManager`; if ownership is never transferred
    * (including on early exception), [[withMlirPass]] automatically destroys the pass on scope exit.
    */
  final class ScopedMlirPass private[ir] (private val rawPass: Pass):
    private var transferred: Boolean = false

    def pass: Pass =
      require(!transferred, "ScopedMlirPass ownership has already been transferred to a PassManager")
      rawPass

    def transferOwnership(): Pass =
      require(!transferred, "ScopedMlirPass ownership has already been transferred")
      transferred = true
      rawPass

    def addTo(
      pm:         org.llvm.mlir.scalalib.capi.pass.PassManager,
      rootOpName: String = "builtin.module"
    )(
      using Arena,
      Context
    ): Unit =
      val owned = transferOwnership()
      if targetOpName == rootOpName || targetOpName.isEmpty then pm.addOwnedPass(owned)
      else pm.getNestedUnder(targetOpName).addOwnedPass(owned)

    private[ir] def destroyIfOwned(): Unit =
      if !transferred then rawPass.destroy()

  /** Scoped helper that creates an MLIR `Pass` and calls `pass.destroy()` ONLY if ownership was not transferred to a
    * `PassManager` via [[ScopedMlirPass.transferOwnership]] / [[ScopedMlirPass.addTo]].
    */
  final def withMlirPass[R](
    f: ScopedMlirPass => R
  )(
    using Arena,
    Context
  ): R =
    val handle = new ScopedMlirPass(toMlirPass)
    try f(handle)
    finally handle.destroyIfOwned()

  /** Appends this pass to `pm`, nesting automatically under [[targetOpName]] when `rootOpName` differs. */
  final def addToPassManager(
    pm:         org.llvm.mlir.scalalib.capi.pass.PassManager,
    rootOpName: String = "builtin.module"
  )(
    using Arena,
    Context
  ): Unit =
    withMlirPass(_.addTo(pm, rootOpName))

  /** Runs this pass standalone on `rootOp` (typically `builtin.module` or `firrtl.circuit`) with MLIR verifier enabled.
    */
  final def runStandalone(
    rootOp: Operation
  )(
    using Arena,
    Context
  ): Unit =
    require(!rootOp.isNull, s"Cannot run pass '$passName' ($passArgument) on null MLIR Operation (parse failed?)")
    val rootName = rootOp.getName.str
    val pm       = summon[PassManagerApi].passManagerCreateOnOperation(rootName)
    try
      pm.enableVerifier(true)
      addToPassManager(pm, rootName)
      val res = pm.runOnOp(rootOp)
      if res.failed then
        throw new IllegalStateException(s"Pass '$passName' ($passArgument) failed MLIR execution or verification")
    finally pm.destroy()
end ZaoziFirrtlPass

private object ZaoziFirrtlPass:
  private val classTokens =
    new java.util.concurrent.ConcurrentHashMap[Class[?], java.lang.foreign.MemorySegment]()

  def typeIdTokenFor(cls: Class[?]): java.lang.foreign.MemorySegment =
    classTokens.computeIfAbsent(cls, _ => Arena.global().allocate(8L, 8L))
