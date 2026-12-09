// SPDX-License-Identifier: Apache-2.0
package org.llvm.circt.scalalib.dialect.firrtl

import org.llvm.mlir.scalalib.capi.ir.Module as MlirModule
import java.lang.foreign.Arena

trait ModuleDefinitions:
  /** Registers `name` for `owner` with the JSON describing its hardware configuration. The first use in each unit
    * evaluates `module`, transferring ownership of the completed MLIR module to the collector.
    */
  def define(
    name:              String,
    owner:             AnyRef,
    hardwareParameter: ujson.Value
  )(module:            => MlirModule
  )(
    using Arena
  ): Unit
