package me.jiuyang.syntheke.circt

import me.jiuyang.syntheke.*
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Operation}

import java.lang.foreign.Arena

/** A generator whose hardware is a FIRRTL module. Each hardware language implements one. */
abstract class CirctGenerator[FP: upickle.default.Writer](name: String) extends GeneratorDefinition[FP](name):
  /** Places an instance of the module for `fullParam` in the current block and returns it. Its FIRRTL `layers`
    * attribute specifies the layers required by the instance. Register each module with its name, original generator
    * and hardware parameter JSON. Its body runs on first use in the unit.
    */
  def instantiate(
    fullParam:    FP,
    instanceName: String,
    loc:          SourceLoc,
    definitions:  ModuleDefinitions
  )(
    using Arena,
    Context,
    Block
  ): Operation
