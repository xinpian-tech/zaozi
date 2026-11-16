// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 Jiuyang Liu <liu@jiuyang.me>
package me.jiuyang.tblib

import me.jiuyang.stdlib.ClockGenerator
import me.jiuyang.tblib.macros.testbenchIOSelectDynamic
import me.jiuyang.zaozi.{
  ClockScope,
  ConstructorApi,
  DVInterface,
  DpiArg,
  DpiCallResult,
  DpiFunction,
  Generator,
  HWInterface,
  HWRecord,
  InstanceContext,
  LayerInterface,
  Parameter,
  SVApi,
  TypeImpl
}
import me.jiuyang.zaozi.default.{locate, given}
import me.jiuyang.zaozi.reftpe.{Interface, ProbeInterface, Referable}
import me.jiuyang.zaozi.valuetpe.{Connectable, Data}
import me.jiuyang.tblib.default.TestbenchConnections
import org.llvm.circt.scalalib.capi.dialect.firrtl.{FirrtlBundleField, FirrtlEventControl, given}
import org.llvm.circt.scalalib.dialect.firrtl.operation.{OpenSubfieldApi, PrintfApi, given}
import org.llvm.mlir.scalalib.capi.ir.{Block, Context, Module, Type, Value, given}

import java.lang.foreign.Arena
import scala.language.dynamics

export org.llvm.circt.scalalib.capi.dialect.sim.DPIDirection

/** A DUT input awaiting a module-scope connection during simulation construction. */
final class TestbenchPort[T <: Data] private[tblib] (
  private[tblib] val name: String,
  private[tblib] val argument: Value):
  private[tblib] var connected: Boolean = false

  /** Binds a DUT input directly to a value at module scope. */
  infix def :=(
    value: Value
  )(
    using Arena,
    Context,
    Block,
    TestbenchGeneratorApi
  ): Unit =
    summon[TestbenchGeneratorApi].connect(this)(value)

/** Typed access to the stimulus input ports of `I`. */
final class TestbenchIO[I <: HWInterface[?]] private[tblib] (private val testbench: TestbenchContext[I])
    extends Dynamic:
  private[tblib] def port[T <: Data](name: String): TestbenchPort[T] =
    portOption[T](name).getOrElse(throw new IllegalArgumentException(s"$name is not a testbench port"))

  private[tblib] def portOption[T <: Data](name: String): Option[TestbenchPort[T]] =
    testbench.inputPorts.get(name).map(_.asInstanceOf[TestbenchPort[T]])

  transparent inline def selectDynamic(name: String): Any = ${ testbenchIOSelectDynamic[I]('this, 'name) }

/** State belonging to one testbench module during simulation construction. */
final class TestbenchContext[I <: HWInterface[?]] private[tblib] (
  val clock:        Value,
  val fallingClock: Value,
  private[tblib] val orderedInputPorts: Seq[TestbenchPort[Data]]):
  private[tblib] val inputPorts = orderedInputPorts.map(port => port.name -> port).toMap
  val io: TestbenchIO[I] = new TestbenchIO[I](this)

/** Internal FIRRTL input ports derived from the DUT, excluding its automatically connected clock. */
final class TestbenchInputs[PARAM <: Parameter] private[tblib] (
  parameter: PARAM,
  source:    HWInterface[PARAM])
    extends HWRecord(parameter):
  private var populated = false

  override def toMlirType(
    using Arena,
    Context,
    TypeImpl
  ): Type =
    if !populated then
      val tpe    = source.toMlirType
      val fields = Seq.tabulate(tpe.getBundleNumFields.toInt)(tpe.getBundleFieldByIndex)
      val inputs = TestbenchConnections.exposed(fields).map(i => fields(i).getName).toSet
      source.elements
        .filter(field => field.isFlipped && inputs.contains(field.name))
        .foreach: field =>
          Flipped(field.name, field.dataType)
      populated = true
    super.toMlirType

/** Instantiates the clock and DUT, and connects stimulus inputs by port name. DUT observation uses Probe. */
trait TestbenchGenerator[
  PARAM <: Parameter,
  L <: LayerInterface[PARAM],
  I <: HWInterface[PARAM],
  P <: DVInterface[PARAM, L]]
    extends Generator[PARAM, L, TestbenchInputs[PARAM], P]:
  def dut:   Generator[PARAM, L, I, P]
  def clock: ClockGenerator

  override def moduleName(parameter: PARAM): String = s"${dut.moduleName(parameter)}TestBench"

  final override def interface(parameter: PARAM): TestbenchInputs[PARAM] =
    new TestbenchInputs(parameter, dut.interface(parameter))

  /** The forwarded DUT Probe interface in the current FIRRTL elaboration. */
  def probe(
    using current: ProbeInterface[P]
  ): ProbeInterface[P] = current

  /** Print FIRRTL observation values on each rising edge of the observation clock. */
  protected final def printf(
    format: String,
    values: Referable[?]*
  )(
    using Arena,
    Context,
    Block,
    ClockScope
  ): Unit =
    val clock = summon[ClockScope]
    require(clock.clockEdge == FirrtlEventControl.AtPosEdge, "printf requires a rising-edge ClockScope")
    summon[PrintfApi]
      .op(
        clock = clock.clock.refer,
        enable = summon[ConstructorApi].B(true).refer,
        formatString = format,
        substitutions = values.map(_.refer),
        location = locate
      )
      .operation
      .appendToBlock()

  /** Print FIRRTL observation values followed by a newline. */
  protected final def println(
    format: String,
    values: Referable[?]*
  )(
    using Arena,
    Context,
    Block,
    ClockScope
  ): Unit =
    printf(format + "\n", values*)

  protected final def risingClock(
    using TestbenchContext[I]
  ): Value = summon[TestbenchContext[I]].clock
  protected final def fallingClock(
    using TestbenchContext[I]
  ): Value = summon[TestbenchContext[I]].fallingClock

  protected final def initial(
    body: Block ?=> Unit
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): Unit =
    summon[TestbenchGeneratorApi].initial(summon[TestbenchContext[I]])(body)

  protected final def onClock(
    clock:   Value,
    enabled: Option[Value] = None
  )(body:    Block ?=> Unit
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): Unit =
    summon[TestbenchGeneratorApi].onClock(summon[TestbenchContext[I]])(clock, enabled)(body)

  protected final def dpiFunction(
    symbol:    String,
    cName:     Option[String],
    arguments: Seq[DpiArg]
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): DpiFunction =
    summon[TestbenchGeneratorApi].dpiFunction(summon[TestbenchContext[I]])(symbol, cName, arguments)

  protected final def dpiCall(
    function: DpiFunction,
    inputs:   Seq[Value] = Seq.empty,
    enabled:  Option[Value] = None
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): DpiCallResult =
    summon[TestbenchGeneratorApi].dpiCall(summon[TestbenchContext[I]])(function, inputs, enabled)

  protected final def dpiCallProcedural(
    function: DpiFunction,
    inputs:   Seq[Value] = Seq.empty
  )(
    using Arena,
    Context,
    Block,
    SVApi
  ): DpiCallResult =
    summon[SVApi].dpiCallProcedural(function, inputs)

  protected final def finish(
    condition: Value,
    success:   Boolean = true
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): Unit =
    summon[TestbenchGeneratorApi].finish(summon[TestbenchContext[I]])(condition, success)

  /** Instantiates the clock and DUT, connects stimulus inputs, and forwards the DUT Probe interface in FIRRTL.
    * Consumers access the forwarded interface through the testbench instance's `probe`.
    */
  override def architecture(parameter: PARAM): (
    Arena,
    Context,
    Block,
    Interface[TestbenchInputs[PARAM]],
    ProbeInterface[P],
    L,
    InstanceContext
  ) ?=> Unit =
    val clock = this.clock.generator.instantiate(this.clock.parameter)
    val dut   = this.dut.instantiate(parameter)
    val io    = summon[Interface[TestbenchInputs[PARAM]]]

    def ioPorts[T <: HWInterface[?]](interface: Interface[T]): Seq[(FirrtlBundleField, Value)] =
      val tpe = interface.getType.toMlirType
      Seq.tabulate(tpe.getBundleNumFields.toInt): i =>
        val field = tpe.getBundleFieldByIndex(i)
        (field, interface.field[Connectable](field.getName).refer)

    def probePorts(tpe: Type, refer: Value): Seq[(FirrtlBundleField, Value)] =
      Seq.tabulate(tpe.getBundleNumFields.toInt): i =>
        val field    = tpe.getBundleFieldByIndex(i)
        val subfield = summon[OpenSubfieldApi].op(refer, i, locate)
        subfield.operation.appendToBlock()
        (field, subfield.result)

    TestbenchConnections.connect(
      ioPorts(dut.io) ++ probePorts(dut.probe.getType.toMlirType, dut.probe.refer),
      ioPorts(clock.io),
      (ioPorts(io) ++ probePorts(probe.getType.toMlirType, probe.refer))
        .map((field, value) => field.getName -> value)
        .toMap
    )

    given ClockScope = ClockScope.posedge(clock.io.clock)
    observe(parameter)

  /** Runs after the default FIRRTL wiring and before lowering. Override this to observe DUT Probes. */
  def observe(
    parameter: PARAM
  )(
    using Arena,
    Context,
    Block,
    ProbeInterface[P],
    L,
    ClockScope,
    InstanceContext
  ): Unit = ()

  /** Drives all non-clock DUT inputs using a DPI step inferred from the lowered IR. */
  protected final def step(
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I],
    TestbenchGeneratorApi
  ): Unit =
    summon[TestbenchGeneratorApi].step(summon[TestbenchContext[I]])()

  def simulation(
    parameter: PARAM
  )(
    using Arena,
    Context,
    Block,
    TestbenchContext[I]
  ): Unit =
    import me.jiuyang.tblib.default.given
    step()

/** Builds a unit testbench and exports its IR, DPI interface, or SystemVerilog. */
trait TestbenchGeneratorApi:
  extension [T <: Data](port: TestbenchPort[T])
    def connect(
      value: Value
    )(
      using Arena,
      Context,
      Block
    ): Unit

  extension [I <: HWInterface[?]](testbench: TestbenchContext[I])
    /** Infers stimulus arguments from HW input types, connects them, and finishes on `done`. `done` and `status` are
      * reserved control names. Signless HW inputs use unsigned DPI arguments.
      */
    def step(
    )(
      using Arena,
      Context,
      Block
    ): Unit

    /** Runs once at simulation startup. */
    def initial(
      body: Block ?=> Unit
    )(
      using Arena,
      Context,
      Block
    ): Unit

    /** Builds one ordered procedure on the rising edge of `clock`; use `fallingClock` for the falling edge. */
    def onClock(
      clock:   Value,
      enabled: Option[Value] = None
    )(body:    Block ?=> Unit
    )(
      using Arena,
      Context,
      Block
    ): Unit

    /** Declares a DPI function at the builtin module scope. */
    def dpiFunction(
      symbol:    String,
      cName:     Option[String],
      arguments: Seq[DpiArg]
    )(
      using Arena,
      Context,
      Block
    ): DpiFunction

    /** Creates an independent DPI call on the falling edge. Use `dpiCallProcedural` inside `onClock` for ordering. */
    def dpiCall(
      function: DpiFunction,
      inputs:   Seq[Value] = Seq.empty,
      enabled:  Option[Value] = None
    )(
      using Arena,
      Context,
      Block
    ): DpiCallResult

    /** Finishes immediately inside a procedure, or on the generated clock when called at module scope. */
    def finish(
      condition: Value,
      success:   Boolean = true
    )(
      using Arena,
      Context,
      Block
    ): Unit

  extension [PARAM <: Parameter, L <: LayerInterface[PARAM], I <: HWInterface[PARAM], P <: DVInterface[PARAM, L]](
    dut: Generator[PARAM, L, I, P]
  )
    /** The DUT stimulus inputs in the current simulation construction. */
    def io(
      using TestbenchContext[I]
    ): TestbenchIO[I]

  extension [PARAM <: Parameter, L <: LayerInterface[PARAM], I <: HWInterface[PARAM], P <: DVInterface[PARAM, L]](
    generator: TestbenchGenerator[PARAM, L, I, P]
  )
    /** Handles `config` and `design`. Design writes complete testbench `.mlirbc`, DPI `.json`, and SystemVerilog `.sv`
      * files to `ZAOZI_OUTDIR` or the current working directory.
      */
    def mainImpl(
      args: Array[String]
    )(
      using upickle.default.ReadWriter[PARAM]
    ): Unit

  extension (module: Module)
    /** Takes ownership of a linked FIRRTL testbench, lowers it and installs simulation logic. */
    def buildTestbench[I <: HWInterface[?]](
      buildSimulation: (Block, TestbenchContext[I]) ?=> Unit
    )(
      using Arena,
      Context
    ): Module

    /** Returns the complete testbench as MLIR bytecode. */
    def toMlirBytecode(
      using Arena
    ): Array[Byte]

    /** Exports the DPI interface through CIRCT's C API and parses its JSON output. */
    def toDpiJson(
      using Arena
    ): ujson.Value

    /** Returns SystemVerilog text by lowering a copy, preserving the original module for further conversions. */
    def toVerilog(
      using Arena
    ): String
