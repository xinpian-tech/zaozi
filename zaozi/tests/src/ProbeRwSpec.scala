// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozitest

import me.jiuyang.testlib.*
import me.jiuyang.zaozi.*
import me.jiuyang.zaozi.default.{*, given}
import me.jiuyang.zaozi.reftpe.*
import me.jiuyang.zaozi.valuetpe.*
import utest.*

case class ProbeRwParam(width: Int = 8) extends Parameter
given upickle.default.ReadWriter[ProbeRwParam] = upickle.default.macroRW

class ProbeRwLayers(parameter: ProbeRwParam) extends LayerInterface(parameter):
  def layers = Seq(Layer("Verification"))

class ProbeRwLeafIO(parameter: ProbeRwParam) extends HWBundle(parameter):
  val clock       = Flipped(Clock())
  val in          = Flipped(UInt(parameter.width))
  val localEn     = Flipped(Bool())
  val initEn      = Flipped(Bool())
  val outLocal    = Aligned(UInt(parameter.width))
  val outInit     = Aligned(UInt(parameter.width))
  val outExported = Aligned(UInt(parameter.width))

class ProbeRwParentIO(parameter: ProbeRwParam) extends HWBundle(parameter):
  val clock       = Flipped(Clock())
  val in          = Flipped(UInt(parameter.width))
  val localEn     = Flipped(Bool())
  val initEn      = Flipped(Bool())
  val parentEn    = Flipped(Bool())
  val outLocal    = Aligned(UInt(parameter.width))
  val outInit     = Aligned(UInt(parameter.width))
  val outExported = Aligned(UInt(parameter.width))

class ProbeRwDV(parameter: ProbeRwParam) extends DVBundle[ProbeRwParam, ProbeRwLayers](parameter):
  val tap = ProbeReadWrite(UInt(parameter.width), layers("Verification"))

class EmptyProbeRwDV(parameter: ProbeRwParam) extends DVBundle[ProbeRwParam, ProbeRwLayers](parameter)

@generator
object ProbeRwLeaf
    extends Generator[ProbeRwParam, ProbeRwLayers, ProbeRwLeafIO, ProbeRwDV]
    with HasMlirTest
    with HasVerilogTest:
  def architecture(p: ProbeRwParam) =
    val io                  = summon[Interface[ProbeRwLeafIO]]
    val probe               = summon[ProbeInterface[ProbeRwDV]]
    val (localW, localRw)   = ForceableWire(UInt(p.width))
    val (initW, initRw)     = ForceableWire(UInt(p.width))
    val (exportW, exportRw) = ForceableWire(UInt(p.width))
    localW         := io.in
    initW          := io.in
    exportW        := io.in
    io.outLocal    := localW
    io.outInit     := initW
    io.outExported := exportW

    layer("Verification"):
      probe.tap <== exportRw
      localRw.force(io.clock, io.localEn, 0xa5.U(p.width))
      localRw.release(io.clock, !io.localEn)
      initRw.forceInitial(io.initEn, 0x5a.U(p.width))
      initRw.releaseInitial(!io.initEn)

@generator
object ProbeRwParent extends Generator[ProbeRwParam, ProbeRwLayers, ProbeRwParentIO, EmptyProbeRwDV] with HasMlirTest:
  def architecture(p: ProbeRwParam) =
    val io    = summon[Interface[ProbeRwParentIO]]
    val child = ProbeRwLeaf.instantiate(p)
    child.io.clock   := io.clock
    child.io.in      := io.in
    child.io.localEn := io.localEn
    child.io.initEn  := io.initEn
    io.outLocal      := child.io.outLocal
    io.outInit       := child.io.outInit
    io.outExported   := child.io.outExported

    layer("Verification"):
      child.probe.tap.force(io.clock, io.parentEn, 0x3c.U(p.width))
      child.probe.tap.release(io.clock, !io.parentEn)

object ProbeRwSpec extends TestSuite:
  private def circtBin(name: String): String =
    sys.env.get("CIRCT_INSTALL_PATH") match
      case Some(dir) if dir.nonEmpty => (os.Path(dir) / "bin" / name).toString
      case _                         => name

  val tests = Tests:
    val param = ProbeRwParam(8)

    test("ForceableWire emits forceable MLIR and all four ref.force/release ops"):
      ProbeRwLeaf.mlirTest(param)(
        "firrtl.wire",
        "forceable",
        "firrtl.ref.cast",
        "firrtl.ref.define",
        "firrtl.ref.force ",
        "firrtl.ref.release ",
        "firrtl.ref.force_initial",
        "firrtl.ref.release_initial"
      )

    test("End-to-end Elaborate -> firld -> firtool lowers local & cross-hierarchy force/release to SV"):
      val workDir = os.temp.dir(prefix = "zaozi-proberw-e2e-")
      try
        val elaborated = Elaborate(ProbeRwParent, param, workDir)
        val leafName   = ProbeRwLeaf.moduleName(param)
        val parentName = ProbeRwParent.moduleName(param)
        assert(elaborated.top == parentName)
        assert(elaborated.modules.keySet == Set(leafName, parentName))

        val linked = workDir / s"$parentName.mlir"
        os.proc(
          Seq(circtBin("firld"), s"--base-circuit=$parentName", "--no-mangle", "-o", linked.toString) ++
            elaborated.modules.values.map(_.toString)
        ).call(cwd = workDir)

        val sv = os.proc(circtBin("firtool"), "-format=mlir", linked.toString).call(cwd = workDir).out.text()
        // Both child and parent Verification layers bind cleanly without adding ports to RTL modules
        assert(sv.contains(s"module $leafName("))
        assert(sv.contains(s"module $parentName("))
        assert(sv.contains(s"bind $leafName ${leafName}_Verification"))
        assert(sv.contains(s"bind $parentName ${parentName}_Verification"))
        // Lowered clocked force/release (0xa5 in child, 0x3c cross-hierarchy from parent) and initial force/release (0x5a)
        assert(sv.contains("8'hA5"))
        assert(sv.contains("8'h5A"))
        assert(sv.contains("8'h3C"))
        assert(sv.contains("force "))
        assert(sv.contains("release "))
        assert(sv.contains("initial begin"))
      finally os.remove.all(workDir)
end ProbeRwSpec
