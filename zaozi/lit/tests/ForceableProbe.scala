// SPDX-License-Identifier: Apache-2.0

// DEFINE: %{test} = scala-cli --server=false --java-home=%JAVAHOME --extra-jars=%RUNCLASSPATH --scala-version=%SCALAVERSION -O="-experimental" %JAVAOPTS --main-class Outer %s --
// RUN: rm -rf %t && mkdir -p %t && cd %t
// RUN: %{test} config %t/config.json --width 8
// RUN: %{test} design %t/config.json
// RUN: firld %t/*.mlirbc --base-circuit $(basename %t/Outer_*.mlirbc .mlirbc) --no-mangle | firtool -format=mlir | FileCheck %s
// RUN: rm -rf %t

import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*

case class InnerParam(width: Int) extends Parameter
given upickle.default.ReadWriter[InnerParam] = upickle.default.macroRW

class InnerLayers(parameter: InnerParam) extends LayerInterface(parameter):
  def layers = Seq(Layer("Verification"))

class InnerIO(parameter: InnerParam) extends HWBundle(parameter):
  val clock       = Flipped(Clock())
  val in          = Flipped(UInt(parameter.width))
  val localEn     = Flipped(Bool())
  val initEn      = Flipped(Bool())
  val outLocal    = Aligned(UInt(parameter.width))
  val outInit     = Aligned(UInt(parameter.width))
  val outExported = Aligned(UInt(parameter.width))

class InnerProbe(parameter: InnerParam) extends DVBundle[InnerParam, InnerLayers](parameter):
  // CHECK-DAG: `define ref_Inner_{{.*}}_tap
  val tap = ProbeReadWrite(UInt(parameter.width), layers("Verification"))

@generator
object Inner extends Generator[InnerParam, InnerLayers, InnerIO, InnerProbe]:
  def architecture(parameter: InnerParam) =
    val io                  = summon[Interface[InnerIO]]
    val probe               = summon[ProbeInterface[InnerProbe]]
    val (localW, localRw)   = ForceableWire(UInt(parameter.width))
    val (initW, initRw)     = ForceableWire(UInt(parameter.width))
    val (exportW, exportRw) = ForceableWire(UInt(parameter.width))
    localW         := io.in
    initW          := io.in
    exportW        := io.in
    io.outLocal    := localW
    io.outInit     := initW
    io.outExported := exportW

    layer("Verification"):
      probe.tap <== exportRw
      // CHECK-DAG: force {{.*}} = 8'hA5;
      localRw.force(io.clock, io.localEn, 0xa5.U(parameter.width))
      // CHECK-DAG: release {{.*}};
      localRw.release(io.clock, !io.localEn)
      // CHECK-DAG: force {{.*}} = 8'h5A;
      initRw.forceInitial(io.initEn, 0x5a.U(parameter.width))
      // CHECK-DAG: release {{.*}};
      initRw.releaseInitial(!io.initEn)

case class OuterParam(width: Int) extends Parameter
given upickle.default.ReadWriter[OuterParam] = upickle.default.macroRW

class OuterLayers(parameter: OuterParam) extends LayerInterface(parameter):
  def layers = Seq(Layer("Verification"))

class OuterIO(parameter: OuterParam) extends HWBundle(parameter):
  val clock       = Flipped(Clock())
  val in          = Flipped(UInt(parameter.width))
  val localEn     = Flipped(Bool())
  val initEn      = Flipped(Bool())
  val parentEn    = Flipped(Bool())
  val outLocal    = Aligned(UInt(parameter.width))
  val outInit     = Aligned(UInt(parameter.width))
  val outExported = Aligned(UInt(parameter.width))

class EmptyOuterProbe(parameter: OuterParam) extends DVBundle[OuterParam, OuterLayers](parameter)

@generator
object Outer extends Generator[OuterParam, OuterLayers, OuterIO, EmptyOuterProbe]:
  def architecture(parameter: OuterParam) =
    val io    = summon[Interface[OuterIO]]
    val inner = Inner.instantiate(InnerParam(parameter.width))
    inner.io.clock   := io.clock
    inner.io.in      := io.in
    inner.io.localEn := io.localEn
    inner.io.initEn  := io.initEn
    io.outLocal      := inner.io.outLocal
    io.outInit       := inner.io.outInit
    io.outExported   := inner.io.outExported

    layer("Verification"):
      // CHECK-DAG: force {{.*}} = 8'h3C;
      inner.probe.tap.force(io.clock, io.parentEn, 0x3c.U(parameter.width))
      // CHECK-DAG: release {{.*}};
      inner.probe.tap.release(io.clock, !io.parentEn)
      // CHECK-DAG: bind Inner_{{[0-9a-f]+}} Inner_{{[0-9a-f]+}}_Verification
      // CHECK-DAG: bind Outer_{{[0-9a-f]+}} Outer_{{[0-9a-f]+}}_Verification
