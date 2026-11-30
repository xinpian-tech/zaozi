// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 Jianhao Ye <Clo91eaf@qq.com>
package org.llvm.circt.scalalib.formal

/** Resolves a CIRCT tool from `CIRCT_INSTALL_PATH` (the flake-provided install) when set, else falls back to `PATH`. A
  * forked test JVM's `PATH` can lag the devshell, but `CIRCT_INSTALL_PATH` is threaded in explicitly.
  */
object CirctTools:
  private[formal] def apply(name: String): String =
    sys.env
      .get("CIRCT_INSTALL_PATH")
      .map(p => os.Path(p) / "bin" / name)
      .filter(os.exists)
      .map(_.toString)
      .getOrElse(name)

  def emitSystemVerilog(top: String, modules: Iterable[os.Path], out: os.Path): os.Path =
    val linked = out / "linked.mlir"
    os.proc(
      Seq(apply("firld"), s"--base-circuit=$top", "--no-mangle") ++
        modules.map(_.toString) ++ Seq("-o", linked.toString)
    ).call()
    val sv     = out / s"$top.sv"
    os.proc(apply("firtool"), "--disable-opt", "--disable-all-randomization", linked, "-o", sv).call()
    sv
