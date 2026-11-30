// SPDX-License-Identifier: Apache-2.0
package org.llvm.circt.scalalib.formal

import java.lang.foreign.Arena
import org.llvm.circt.{CAPI as Circt, HWModulePort}
import org.llvm.mlir.{CAPI, MlirAttribute, MlirModule, MlirOperation, MlirValue}
import org.llvm.mlir.scalalib.capi.ir.{*, given}
import org.llvm.mlir.scalalib.capi.support.given

/** Structural access to a single CIRCT HW module. Native values stay inside the callback's arena. */
private[formal] object HardwareModule:
  case class Port(name: String, typ: Type)
  def key(v: Value):  Long = MlirValue.ptr(v.segment).address()
  def name(
    op: Operation
  )(
    using Arena
  ): String = op.getName.str
  def ops(
    block: Block
  )(
    using Arena
  ): Vector[Operation] =
    Iterator
      .iterate(block.getFirstOperation)(_.getNextInBlock)
      .takeWhile(o => MlirOperation.ptr(o.segment).address() != 0)
      .toVector
  def operands(
    op: Operation
  )(
    using Arena
  ): Vector[Value] =
    Vector.tabulate(CAPI.mlirOperationGetNumOperands(op.segment).toInt)(i => op.getOperand(i))
  def attr(
    op:    Operation,
    field: String
  )(
    using Arena
  ): Option[Attribute] =
    Option(op.getAttributeByName(field)).filter(a => MlirAttribute.ptr(a.segment).address() != 0)
  def width(t: Type): Int  =
    val n = Circt.hwGetBitWidth(t.segment)
    require(n > 0 && n <= Int.MaxValue, "expected a fixed-width hardware port")
    n.toInt
  def bits(
    n: Int
  )(
    using Arena,
    Context
  ): Type = n.integerTypeGet
  def number(
    n: Long,
    w: Int
  )(
    using Arena,
    Context
  ): Attribute = n.integerAttrGet(bits(w))

  class View(
    val op: Operation
  )(
    using Arena):
    val body         = op.getRegion(0).getFirstBlock
    private val typ  = op.getAttributeByName("module_type").typeAttrGetValue.segment
    val inputs       = Vector.tabulate(Circt.hwModuleTypeGetNumInputs(typ).toInt) { i =>
      Port(
        org.llvm.mlir.scalalib.capi.support
          .StringRef(Circt.hwModuleTypeGetInputName(summon[Arena], typ, i))
          .toScalaString,
        Type(Circt.hwModuleTypeGetInputType(summon[Arena], typ, i))
      )
    }
    val outputs      = Vector.tabulate(Circt.hwModuleTypeGetNumOutputs(typ).toInt) { i =>
      Port(
        org.llvm.mlir.scalalib.capi.support
          .StringRef(Circt.hwModuleTypeGetOutputName(summon[Arena], typ, i))
          .toScalaString,
        Type(Circt.hwModuleTypeGetOutputType(summon[Arena], typ, i))
      )
    }
    val instructions = ops(body)
    def input(port: String): Value =
      val index = inputs.indexWhere(_.name == port)
      require(index >= 0, s"missing input $port")
      body.getArgument(index)

  /** Replace a module's combinational/sequential body and port signature in place. */
  class Builder(
    val src:     View
  )(
    using arena: Arena,
    context: Context):
    private val block      = src.body
    private val loc        = src.op.getLocation
    private val terminator = block.getTerminator
    def value(op: String, args: Seq[Value], typ: Type, attrs: (String, Attribute)*): Value =
      val named   = attrs.map((n, a) => summon[NamedAttributeApi].namedAttributeGet(n.identifierGet, a))
      val created = summon[OperationApi].operationCreate(
        op,
        loc,
        namedAttributes = named,
        operands = args,
        resultsTypes = Some(Seq(typ))
      )
      block.insertOwnedOperationBefore(terminator, created)
      created.getResult(0)
    def appendArgument(t: Type):                                                     Value = Value(CAPI.mlirBlockAddArgument(arena, block.segment, t.segment, loc.segment))
    def remove(op: Operation):                                                       Unit  =
      op.removeFromParent()
      op.destroy()
    def finish(inputs: Seq[Port], outputs: Seq[(Port, Value)]):                      Unit  =
      val ports = inputs.map(_ -> 0) ++ outputs.map(_._1 -> 1)
      val data  = HWModulePort.allocateArray(ports.size, arena)
      for ((port, direction), i) <- ports.zipWithIndex do
        val slot = HWModulePort.asSlice(data, i)
        HWModulePort.name(slot, port.name.stringAttrGet.segment)
        HWModulePort.`type`(slot, port.typ.segment)
        HWModulePort.dir(slot, direction)
      val typ   = Type(Circt.hwModuleTypeGet(arena, context.segment, ports.size, data))
      src.op.setAttributeByName("module_type", typ.typeAttrGet)
      // Port metadata from imported SV has the old arity.
      for a <- Seq("result_locs", "arg_locs", "argAttrs", "resAttrs") do
        CAPI.mlirOperationRemoveAttributeByName(src.op.segment, a.toStringRef.segment)
      terminator.setOperands(outputs.map(_._2))

  def transform[A](
    file: java.nio.file.Path,
    out:  java.nio.file.Path,
    top:  String
  )(f:    (Arena, Context) ?=> (View, Builder) => A
  ): A =
    given arena: Arena = Arena.ofConfined()
    try
      given ctx: Context = summon[ContextApi].contextCreateWithThreading(false)
      try
        Seq(
          Circt.mlirGetDialectHandle__hw__(arena),
          Circt.mlirGetDialectHandle__ltl__(arena),
          Circt.mlirGetDialectHandle__seq__(arena),
          Circt.mlirGetDialectHandle__comb__(arena),
          Circt.mlirGetDialectHandle__sv__(arena),
          Circt.mlirGetDialectHandle__verif__(arena),
          Circt.mlirGetDialectHandle__om__(arena),
          Circt.mlirGetDialectHandle__emit__(arena)
        ).foreach(h => DialectHandle(h).loadDialect)
        val mod = summon[ModuleApi].moduleCreateParse(java.nio.file.Files.readAllBytes(file))
        require(MlirModule.ptr(mod.segment).address() != 0, s"could not parse $file")
        try
          val op      = ops(mod.getBody)
            .find(o => name(o) == "hw.module" && o.getAttributeByName("sym_name").stringAttrGetValue == top)
            .getOrElse(throw new IllegalArgumentException(s"missing hardware module $top"))
          val view    = new View(op)
          val result  = f(view, new Builder(view))
          require(op.verify, s"invalid transformed module $top")
          val lowered = summon[ModuleApi].moduleCreateEmpty(op.getLocation)
          try
            op.removeFromParent()
            lowered.getBody.appendOwnedOperation(op)
            val printed = new StringBuilder
            lowered.getOperation.print(s => { printed ++= s; () })
            java.nio.file.Files.writeString(out, printed.result())
          finally lowered.destroy()
          result
        finally mod.destroy()
      finally ctx.destroy()
    finally arena.close()
