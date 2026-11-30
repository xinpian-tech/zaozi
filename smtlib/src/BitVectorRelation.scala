// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.smtlib

import java.lang.foreign.Arena
import java.nio.file.{Files, Path}
import me.jiuyang.smtlib.default.{*, given}
import me.jiuyang.smtlib.tpe.{BitVector as BV, Referable}
import org.llvm.mlir.{MlirModule, MlirOperation}
import org.llvm.mlir.scalalib.capi.ir.{*, given}

/** Import a pure CIRCT-lowered bit-vector function into a solver block. Values are linked by SSA identity in the same
  * MLIR context.
  */
object BitVectorRelation:
  def fromFunction(file: Path, symbol: String, inputWidth: Int, outputWidth: Int): String =
    require(symbol.matches("[a-zA-Z_][a-zA-Z_0-9]*") && inputWidth > 0 && outputWidth > 0)
    given arena: Arena = Arena.ofConfined()
    try
      given context: Context = summon[ContextApi].contextCreateWithThreading(false)
      try
        val text            = new StringBuilder
        given SolverContext = new SolverContext(Some(s => { text ++= s; () }))
        solver {
          val input  = smtValue(BitVector(false, inputWidth))
          val output = smtValue(BitVector(false, outputWidth))
          val module = summon[ModuleApi].moduleCreateParse(Files.readAllBytes(file))
          require(MlirModule.ptr(module.segment).address() != 0, "could not import SMT function")
          try
            val function = module.getBody.getFirstOperation
            require(
              function.getName.str == "func.func" && function
                .getAttributeByName("sym_name")
                .stringAttrGetValue == symbol,
              s"expected SMT function $symbol"
            )
            val block    = function.getRegion(0).getFirstBlock
            val ret      = block.getTerminator
            require(
              ret.getName.str == "func.return" && org.llvm.mlir.CAPI.mlirBlockGetNumArguments(block.segment) == 1 &&
                org.llvm.mlir.CAPI.mlirOperationGetNumOperands(ret.segment) == 1 && block
                  .getArgument(0)
                  .getType
                  .equal(input.refer.getType) &&
                ret.getOperand(0).getType.equal(output.refer.getType),
              "unexpected SMT function signature"
            )
            block.getArgument(0).replaceAllUsesOfWith(input.refer)
            val computed = ret.getOperand(0)
            val ops      = Iterator
              .iterate(block.getFirstOperation)(_.getNextInBlock)
              .takeWhile(o => MlirOperation.ptr(o.segment).address() != 0 && o.getName.str != "func.return")
              .toVector
            require(
              ops.forall(o => o.getName.str.startsWith("smt.") && o.getName.str != "smt.declare_fun"),
              "expected a deterministic SMT function"
            )
            ops.foreach { op =>
              op.removeFromParent()
              summon[Block].appendOwnedOperation(op)
            }
            val result   = new Referable[BV]:
              private[smtlib] val _tpe: BV = BitVector(false, outputWidth)
              def refer(
                using Arena,
                TypeImpl
              ): Value = computed
            smtAssert(smtEq(output, result))
          finally module.destroy()
        }
        // The SMT-LIB exporter emits a closed query; bind its two declarations
        // as formal arguments so clients can reuse the relation across frames.
        val declaration     = """\(declare-const (\w+) \(_ BitVec (\d+)\)\)""".r
        val lines           = text.result().linesIterator.filterNot(l => l.startsWith(";") || l.isBlank).toVector
        val args            = lines.collect { case declaration(n, w) => (n, w.toInt) }
        require(args.map(_._2) == Seq(inputWidth, outputWidth), "unexpected SMT relation arguments")
        val assertion       = lines.filterNot(l => declaration.matches(l) || l == "(reset)").mkString("\n")
        require(assertion.startsWith("(assert ") && assertion.endsWith(")") && !assertion.contains("\n(assert "))
        val params          = args.map((n, w) => s"($n (_ BitVec $w))").mkString(" ")
        s"(define-fun $symbol ($params) Bool ${assertion.stripPrefix("(assert ").dropRight(1)})\n"
      finally context.destroy()
    finally arena.close()
