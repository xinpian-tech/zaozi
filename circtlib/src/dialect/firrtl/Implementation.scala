// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025 Jiuyang Liu <liu@jiuyang.me>
package org.llvm.circt.scalalib.dialect.firrtl.operation

import scala.collection.mutable
import scala.math.Ordering.Implicits.seqOrdering

import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  FirrtlBundleField,
  FirrtlConvention,
  FirrtlDirection,
  FirrtlEventControl,
  FirrtlLayerConvention,
  FirrtlNameKind,
  given
}
import org.llvm.mlir.MlirOperation
import org.llvm.mlir.scalalib.capi.ir.{
  Attribute,
  AttributeApi,
  Block,
  Context,
  Location,
  LocationApi,
  Module as MlirModule,
  NamedAttributeApi,
  Operation,
  OperationApi,
  Type,
  Value,
  WalkEnum,
  WalkResultEnum,
  given
}

import java.lang.foreign.Arena

private def opsIn(
  first: Operation
)(
  using Arena
): Seq[Operation] =
  Iterator.iterate(first)(_.getNextInBlock).takeWhile(op => MlirOperation.ptr(op.segment).address != 0).toVector

private def leafLayerPaths(paths: IterableOnce[Seq[String]]): Vector[Vector[String]] =
  val normalized = paths.iterator.map(_.toVector).filter(_.nonEmpty).toSet
  val ancestors  = normalized.iterator.flatMap(_.inits.drop(1).filter(_.nonEmpty)).toSet
  (normalized -- ancestors).toVector.sorted

private def symbolRef(
  path: Seq[String]
)(
  using Arena,
  Context
): Attribute =
  path.head.symbolRefAttrGet(path.tail.map(_.flatSymbolRefAttrGet))

private def symbolRefPath(
  attr: Attribute
)(
  using Arena
): Vector[String] =
  attr.symbolRefAttrGetRootReference +: Vector.tabulate(attr.symbolRefAttrGetNumNestedReferences.toInt)(j =>
    attr.symbolRefAttrGetNestedReference(j).flatSymbolRefAttrGetValue
  )

private def layerRefs(
  paths: Seq[Seq[String]]
)(
  using Arena,
  Context
): Attribute =
  leafLayerPaths(paths).map(symbolRef).arrayAttrGet

private val instanceKinds = Set("firrtl.instance", "firrtl.instance_choice")

private def layerPaths(
  op: Operation
)(
  using Arena
): Iterator[Vector[String]] =
  val refs = op.getInherentAttributeByName("layers")
  Iterator.tabulate(refs.arrayAttrGetNumElements)(i => symbolRefPath(refs.arrayAttrGetElement(i)))

// Structure
given CircuitApi with
  inline def op(
    circuitName: String
  )(
    using arena: Arena,
    context:     Context
  ): Circuit = Circuit(
    summon[OperationApi].operationCreate(
      name = "firrtl.circuit",
      location = summon[LocationApi].locationUnknownGet,
      regionBlockTypeLocations = Seq(
        Seq(
          (Seq.empty, Seq.empty)
        )
      ),
      namedAttributes =
        val namedAttributeApi = summon[NamedAttributeApi]
        Seq(
          // ::mlir::StringAttr
          namedAttributeApi.namedAttributeGet("name".identifierGet, circuitName.stringAttrGet)
          // ::mlir::ArrayAttr
          // namedAttributeApi.namedAttributeGet("annotations".identifierGet, ???),
          // ::mlir::ArrayAttr
          // namedAttributeApi.namedAttributeGet("enable_layers".identifierGet, ???),
          // ::mlir::ArrayAttr
          // namedAttributeApi.namedAttributeGet("disable_layers".identifierGet, ???),
          // ::circt::firrtl::LayerSpecializationAttr
          // namedAttributeApi.namedAttributeGet("default_layer_specialization".identifierGet, ???),
          // ::mlir::ArrayAttr
          // namedAttributeApi.namedAttributeGet("select_inst_choice".identifierGet, ???),
        )
    )
  )
  extension (c:   Circuit)
    inline def block(
      using Arena
    ): Block = c.operation.getFirstRegion.getFirstBlock
    inline def appendToModule(
    )(
      using arena: Arena,
      module:      MlirModule
    ): Unit =
      module.getBody.appendOwnedOperation(c.operation)
    def declareInstantiatedModules(
    )(
      using Arena,
      Context
    ): Unit =
      def symbol(op: Operation): String = op.getInherentAttributeByName("sym_name").stringAttrGetValue
      val circuitOps = opsIn(c.block.getFirstOperation)
      val moduleKinds =
        Seq("firrtl.module", "firrtl.extmodule", "firrtl.intmodule", "firrtl.memmodule")
      val declaredModules =
        scala.collection.mutable.Set.from(circuitOps.filter(op => moduleKinds.contains(op.getName.str)).map(symbol))
      val declaredOptions =
        circuitOps.filter(_.getName.str == "firrtl.option").map(op => symbol(op) -> new Option(op)).toMap
      // Cases of each option used by instance choices, in first-use order.
      val options = scala.collection.mutable.LinkedHashMap.empty[String, Seq[String]]
      circuitOps.foreach(
        _.walk(
          op =>
            op.getName.str match
              // Find all instance and create an extmodule for it, which is a placeholder for linking at circt time.
              case i if instanceKinds(i) =>
                val moduleNames: Seq[String] =
                  if i == "firrtl.instance" then
                    Seq(op.getInherentAttributeByName("moduleName").flatSymbolRefAttrGetValue)
                  else
                    val targets = op.getInherentAttributeByName("moduleNames")
                    val cases   = op.getInherentAttributeByName("caseNames")
                    Seq
                      .tabulate(cases.arrayAttrGetNumElements)(cases.arrayAttrGetElement)
                      .foreach: ref =>
                        val option = ref.symbolRefAttrGetRootReference
                        val name   = ref.symbolRefAttrGetNestedReference(0).flatSymbolRefAttrGetValue
                        options.updateWith(option)(known => Some(known.getOrElse(Seq.empty).appended(name).distinct))
                    Seq.tabulate(targets.arrayAttrGetNumElements)(
                      targets.arrayAttrGetElement(_).flatSymbolRefAttrGetValue
                    )
                for moduleName <- moduleNames if declaredModules.add(moduleName) do
                  val portTypes: Seq[Type] = Seq.tabulate(op.getNumResults.toInt)(i => op.getResult(i).getType)
                  val extmoduleOp = ExtModule(
                    summon[OperationApi].operationCreate(
                      name = "firrtl.extmodule",
                      location = op.getLocation,
                      namedAttributes =
                        val namedAttributeApi = summon[NamedAttributeApi]
                        Seq(
                          // ::mlir::StringAttr
                          namedAttributeApi.namedAttributeGet(
                            "sym_name".identifierGet,
                            moduleName.stringAttrGet
                          ),
                          // ::mlir::StringAttr
                          namedAttributeApi.namedAttributeGet(
                            "defname".identifierGet,
                            moduleName.stringAttrGet
                          ),
                          // ::mlir::StringAttr
                          namedAttributeApi.namedAttributeGet(
                            "parameters".identifierGet,
                            Seq.empty.arrayAttrGet
                          ),
                          // ::circt::firrtl::ConventionAttr
                          namedAttributeApi.namedAttributeGet(
                            "convention".identifierGet,
                            FirrtlConvention.Internal.toAttribute
                          ),
                          // ::mlir::DenseBoolArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portDirections".identifierGet,
                            op.getInherentAttributeByName("portDirections")
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portLocations".identifierGet,
                            Seq
                              .fill(op.getNumResults.toInt)(summon[LocationApi].locationUnknownGet.getAttribute)
                              .arrayAttrGet
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portAnnotations".identifierGet,
                            Seq.empty.arrayAttrGet
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portSymbols".identifierGet,
                            Seq.empty.arrayAttrGet
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portNames".identifierGet,
                            op.getInherentAttributeByName("portNames")
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "portTypes".identifierGet,
                            portTypes.map(_.typeAttrGet).arrayAttrGet
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "annotations".identifierGet,
                            Seq.empty.arrayAttrGet
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "knownLayers".identifierGet,
                            op.getInherentAttributeByName("layers")
                          ),
                          // ::mlir::ArrayAttr
                          namedAttributeApi.namedAttributeGet(
                            "layers".identifierGet,
                            op.getInherentAttributeByName("layers")
                          )
                          // Zaozi doesn't support XMR and all the probe IO should be connected internally within the module
                          // thus we don't need internalPaths
                        )
                      ,
                      regionBlockTypeLocations = Seq(Seq())
                    )
                  )
                  c.block.appendOwnedOperation(extmoduleOp.operation)
              case _                     => // Do Nothing
            WalkResultEnum.Advance
          ,
          WalkEnum.PreOrder
        )
      )
      options.foreach: (name, cases) =>
        val option        =
          declaredOptions.getOrElse(name, summon[OptionApi].op(name, summon[LocationApi].locationUnknownGet))
        val declaredCases = opsIn(option.block.getFirstOperation).map(symbol)
        cases
          .filterNot(declaredCases.contains)
          .foreach(name =>
            option.block.appendOwnedOperation(
              summon[OptionCaseApi].op(name, summon[LocationApi].locationUnknownGet).operation
            )
          )
        if !declaredOptions.contains(name) then c.block.appendOwnedOperation(option.operation)
    def declareLayers(
    )(
      using Arena,
      Context
    ): Unit =
      val blocks = mutable.Map(Vector.empty[String] -> c.block)
      def indexLayers(prefix: Vector[String], block: Block): Unit =
        opsIn(block.getFirstOperation)
          .filter(_.getName.str == "firrtl.layer")
          .foreach { op =>
            val path = prefix :+ op.getInherentAttributeByName("sym_name").stringAttrGetValue
            blocks(path) = op.getFirstRegion.getFirstBlock
            indexLayers(path, blocks(path))
          }
      indexLayers(Vector.empty, c.block)

      val moduleKinds = Set("firrtl.module", "firrtl.extmodule", "firrtl.intmodule", "firrtl.memmodule")
      val required    = mutable.Set.empty[Vector[String]]
      opsIn(c.block.getFirstOperation)
        .filter(op => moduleKinds(op.getName.str))
        .foreach { mod =>
          required ++= layerPaths(mod)
          mod.walk(
            op =>
              if op.getName.str == "firrtl.layerblock" then
                required += symbolRefPath(op.getInherentAttributeByName("layerName"))
              WalkResultEnum.Advance
            ,
            WalkEnum.PreOrder
          )
        }

      val loc = summon[LocationApi].locationUnknownGet
      required.iterator
        .flatMap(_.inits.filter(_.nonEmpty))
        .toVector
        .distinct
        .sorted
        .foreach { path =>
          if !blocks.contains(path) then
            val layer = summon[LayerApi].op(path.last, loc, FirrtlLayerConvention.Bind)
            blocks(path.init).appendOwnedOperation(layer.operation)
            blocks(path) = layer.block
        }
  extension (ref: Circuit) def operation: Operation = ref._operation
end given

given ContractApi with
  def op(
    inputs:      Seq[Value],
    resultTypes: Seq[Type],
    location:    Location
  )(
    using Arena,
    Context
  ): Contract =
    Contract(
      summon[OperationApi].operationCreate(
        name = "firrtl.contract",
        location = location,
        operands = inputs,
        resultsTypes = Some(resultTypes),
        regionBlockTypeLocations = Seq(
          Seq(
            (resultTypes, resultTypes.map(_ => location))
          )
        )
      )
    )
  extension (ref: Contract)
    def operation: Operation = ref._operation
    def block(
      using Arena
    ): Block = operation.getFirstRegion.getFirstBlock
    def result(
      using Arena
    ): Value = operation.getResult(0)
end given

given ExtModuleApi with
  inline def op(
    symbolName:       String,
    moduleName:       String,
    location:         Location,
    firrtlConvention: FirrtlConvention,
    interface:        Seq[(FirrtlBundleField, Location)],
    layers:           Seq[Seq[String]],
    verilogParameter: Seq[(String, VerilogParameterType)]
  )(
    using Arena,
    Context
  ): ExtModule =
    new ExtModule(
      summon[OperationApi].operationCreate(
        name = "firrtl.extmodule",
        location = location,
        regionBlockTypeLocations = Seq(Seq.empty),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          val layersAttr        = layerRefs(layers)
          Seq(
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet(
              "sym_name".identifierGet,
              symbolName.stringAttrGet
            ),
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet(
              "defname".identifierGet,
              moduleName.stringAttrGet
            ),
            // ::circt::firrtl::ConventionAttr
            namedAttributeApi.namedAttributeGet(
              "convention".identifierGet,
              firrtlConvention.toAttribute
            ),
            // ::mlir::DenseBoolArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portDirections".identifierGet,
              interface
                .map: (bf, _) =>
                  if (bf.getIsFlip) FirrtlDirection.In else FirrtlDirection.Out
                .attrGetPortDirs
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portLocations".identifierGet,
              interface.map(_._2.getAttribute).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portAnnotations".identifierGet,
              Seq.empty.arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portSymbols".identifierGet,
              Seq.empty.arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portNames".identifierGet,
              interface.map(_._1.getName.stringAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portTypes".identifierGet,
              interface.map(_._1.getType.typeAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "annotations".identifierGet,
              Seq.empty.arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "knownLayers".identifierGet,
              layersAttr
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "layers".identifierGet,
              layersAttr
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "parameters".identifierGet,
              verilogParameter.map {
                // TODO: Support more parameter types if needed
                case (name, str: String)   => str.getParamDeclAttribute(name)
                case (name, int: BigInt)   => int.getParamDeclAttribute(name)
                case (name, dbl: Double)   => dbl.getParamDeclAttribute(name)
                case (name, bool: Boolean) => bool.getParamDeclAttribute(name)
              }.toSeq.arrayAttrGet
            )
            // ::mlir::ArrayAttr
            // namedAttributeApi.namedAttributeGet(
            //   "internalPaths".identifierGet, ???
            // )
          )
      )
    )
  extension (ref: ExtModule)
    inline def operation: Operation = ref._operation
    inline def appendToCircuit(
    )(
      using arena: Arena,
      circuit:     Circuit
    ): Unit =
      circuit.block.appendOwnedOperation(ref.operation)
end given

given ModuleApi with
  inline def op(
    name:             String,
    location:         Location,
    firrtlConvention: FirrtlConvention,
    interface:        Seq[(FirrtlBundleField, Location)],
    layers:           Seq[Seq[String]]
  )(
    using arena:      Arena,
    context:          Context
  ): Module = new Module(
    summon[OperationApi].operationCreate(
      name = "firrtl.module",
      location = location,
      regionBlockTypeLocations = Seq(
        Seq(
          (interface.map(_._1.getType), interface.map(_._2))
        )
      ),
      namedAttributes =
        val namedAttributeApi = summon[NamedAttributeApi]
        Seq(
          // ::mlir::StringAttr
          namedAttributeApi.namedAttributeGet(
            "sym_name".identifierGet,
            name.stringAttrGet
          ),
          // ::circt::firrtl::ConventionAttr
          namedAttributeApi.namedAttributeGet("convention".identifierGet, firrtlConvention.toAttribute),
          // ::mlir::DenseBoolArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portDirections".identifierGet,
            interface
              .map: (bf, _) =>
                if (bf.getIsFlip) FirrtlDirection.In else FirrtlDirection.Out
              .attrGetPortDirs
          ),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portLocations".identifierGet,
            interface.map(_._2.getAttribute).arrayAttrGet
          ),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portAnnotations".identifierGet,
            Seq().arrayAttrGet
          ),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portSymbols".identifierGet,
            Seq().arrayAttrGet
          ),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portNames".identifierGet,
            interface.map(_._1.getName.stringAttrGet).arrayAttrGet
          ),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "portTypes".identifierGet,
            interface.map(_._1.getType.typeAttrGet).arrayAttrGet
          ),
          // ::mlir::ArrayAttr
          // namedAttributeApi.namedAttributeGet("annotations".identifierGet, ???),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet(
            "layers".identifierGet,
            layerRefs(layers)
          )
        )
    )
  )
  extension (ref: Module)
    def inheritInstanceLayers(
    )(
      using Arena,
      Context
    ): Vector[Vector[String]] =
      val moduleAddr = MlirOperation.ptr(ref.operation.segment).address
      val required   = mutable.Set.from(layerPaths(ref.operation))
      def enclosingLayers(op: Operation): Set[Vector[String]] =
        val enabled = mutable.Set.empty[Vector[String]]
        var parent  = op.getParentOperation
        while
          val addr = MlirOperation.ptr(parent.segment).address
          addr != 0 && addr != moduleAddr
        do
          if parent.getName.str == "firrtl.layerblock" then
            enabled ++= symbolRefPath(parent.getInherentAttributeByName("layerName")).inits.filter(_.nonEmpty)
          parent = parent.getParentOperation
        enabled.toSet

      ref.operation.walk(
        op =>
          if instanceKinds(op.getName.str) then
            val satisfied = enclosingLayers(op)
            required ++= layerPaths(op).filterNot(satisfied)
          WalkResultEnum.Advance
        ,
        WalkEnum.PreOrder
      )
      val leaves = leafLayerPaths(required)
      ref.operation.setInherentAttributeByName("layers", layerRefs(leaves))
      leaves

    inline def block(
      using Arena
    ): Block = operation.getFirstRegion.getFirstBlock

    inline def getIO(
      idx: Long
    )(
      using Arena
    ): Value = block.getArgument(idx)

    inline def appendToCircuit(
    )(
      using arena: Arena,
      circuit:     Circuit
    ): Unit =
      circuit.block.appendOwnedOperation(ref.operation)

    inline def operation: Operation = ref._operation
end given

given LayerApi with
  inline def op(
    name:            String,
    location:        Location,
    layerConvention: FirrtlLayerConvention
  )(
    using arena:     Arena,
    context:         Context
  ): Layer =
    Layer(
      summon[OperationApi].operationCreate(
        name = "firrtl.layer",
        location = location,
        regionBlockTypeLocations = Seq(
          Seq(
            (Seq.empty, Seq.empty)
          )
        ),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet(
              "sym_name".identifierGet,
              name.stringAttrGet
            ),
            // ::circt::firrtl::LayerConventionAttr
            namedAttributeApi.namedAttributeGet(
              "convention".identifierGet,
              layerConvention.toAttribute
            )
          )
      )
    )
  extension (ref: Layer)
    inline def block(
      using Arena
    ): Block = operation.getFirstRegion.getFirstBlock
    inline def operation: Operation = ref._operation
end given

given OptionApi with
  inline def op(
    name:        String,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Option =
    new Option(
      summon[OperationApi].operationCreate(
        name = "firrtl.option",
        location = location,
        regionBlockTypeLocations = Seq(Seq((Seq.empty, Seq.empty))),
        namedAttributes = Seq(summon[NamedAttributeApi].namedAttributeGet("sym_name".identifierGet, name.stringAttrGet))
      )
    )
  extension (ref: Option)
    inline def block(
      using Arena
    ): Block = operation.getFirstRegion.getFirstBlock
    inline def operation: Operation = ref._operation
end given

given OptionCaseApi with
  inline def op(
    name:        String,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): OptionCase =
    new OptionCase(
      summon[OperationApi].operationCreate(
        name = "firrtl.option_case",
        location = location,
        namedAttributes = Seq(summon[NamedAttributeApi].namedAttributeGet("sym_name".identifierGet, name.stringAttrGet))
      )
    )
  extension (ref: OptionCase) inline def operation: Operation = ref._operation
end given
// Declarations
given InstanceApi with
  inline def op(
    moduleName:   String,
    instanceName: String,
    nameKind:     FirrtlNameKind,
    location:     Location,
    interface:    Seq[FirrtlBundleField],
    layers:       Seq[Seq[String]]
  )(
    using arena:  Arena,
    context:      Context
  ): Instance =
    new Instance(
      summon[OperationApi].operationCreate(
        name = "firrtl.instance",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::FlatSymbolRefAttr
            namedAttributeApi.namedAttributeGet("moduleName".identifierGet, moduleName.flatSymbolRefAttrGet),
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet("name".identifierGet, instanceName.stringAttrGet),
            // ::circt::firrtl::NameKindEnumAttr
            namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
            // ::mlir::DenseBoolArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portDirections".identifierGet,
              interface
                .map: bf =>
                  if (bf.getIsFlip) FirrtlDirection.In else FirrtlDirection.Out
                .attrGetPortDirs
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portNames".identifierGet,
              interface.map(_.getName.stringAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "domainInfo".identifierGet,
              interface.map(_ => Seq.empty.arrayAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portAnnotations".identifierGet,
              interface.map(_ => Seq.empty.arrayAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "layers".identifierGet,
              layerRefs(layers)
            )
            // ::mlir::UnitAttr
            // namedAttributeApi.namedAttributeGet("lowerToBind".identifierGet, ???),
            // ::circt::hw::InnerSymAttr
            // namedAttributeApi.namedAttributeGet("inner_sym".identifierGet, ???)
          )
        ,
        resultsTypes = Some(interface.map(_.getType))
      )
    )
  extension (ref: Instance) def operation: Operation = ref._operation
end given

given InstanceChoiceApi with
  inline def op(
    moduleNames:  Seq[String],
    option:       String,
    cases:        Seq[String],
    instanceName: String,
    nameKind:     FirrtlNameKind,
    location:     Location,
    interface:    Seq[FirrtlBundleField],
    layers:       Seq[Seq[String]]
  )(
    using arena:  Arena,
    context:      Context
  ): InstanceChoice =
    new InstanceChoice(
      summon[OperationApi].operationCreate(
        name = "firrtl.instance_choice",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "moduleNames".identifierGet,
              moduleNames.map(_.flatSymbolRefAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "caseNames".identifierGet,
              cases.map(name => option.symbolRefAttrGet(Seq(name.flatSymbolRefAttrGet))).arrayAttrGet
            ),
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet("name".identifierGet, instanceName.stringAttrGet),
            // ::circt::firrtl::NameKindEnumAttr
            namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
            // ::mlir::DenseBoolArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portDirections".identifierGet,
              interface
                .map: bf =>
                  if (bf.getIsFlip) FirrtlDirection.In else FirrtlDirection.Out
                .attrGetPortDirs
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portNames".identifierGet,
              interface.map(_.getName.stringAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "domainInfo".identifierGet,
              interface.map(_ => Seq.empty.arrayAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "portAnnotations".identifierGet,
              interface.map(_ => Seq.empty.arrayAttrGet).arrayAttrGet
            ),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet(
              "layers".identifierGet,
              layerRefs(layers)
            )
          )
        ,
        resultsTypes = Some(interface.map(_.getType))
      )
    )
  extension (ref: InstanceChoice) def operation: Operation = ref._operation
end given

given NodeApi with
  inline def op(
    name:        String,
    location:    Location,
    nameKind:    FirrtlNameKind,
    input:       Value
  )(
    using arena: Arena,
    context:     Context
  ): Node =
    Node(
      summon[OperationApi].operationCreate(
        name = "firrtl.node",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet("name".identifierGet, name.stringAttrGet),
            // ::circt::firrtl::NameKindEnumAttr
            namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet)
            // ::circt::hw::InnerSymAttr
            // namedAttributeApi.namedAttributeGet("inner_sym".identifierGet, ???),
            // ::mlir::UnitAttr
            // namedAttributeApi.namedAttributeGet("forceable".identifierGet, ???)
          )
        ,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: Node) def operation: Operation = ref._operation
end given

given RegApi with
  inline def op(
    name:        String,
    location:    Location,
    nameKind:    FirrtlNameKind,
    tpe:         Type,
    clock:       Value,
    clockEdge:   FirrtlEventControl
  )(
    using arena: Arena,
    context:     Context
  ): Reg = Reg(
    summon[OperationApi].operationCreate(
      name = "firrtl.reg",
      location = location,
      namedAttributes =
        val namedAttributeApi = summon[NamedAttributeApi]
        Seq(
          // ::mlir::StringAttr
          namedAttributeApi.namedAttributeGet("name".identifierGet, name.stringAttrGet),
          // ::circt::firrtl::NameKindEnumAttr
          namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet),
          // ::circt::firrtl::EventControlAttr
          namedAttributeApi.namedAttributeGet(
            "clockEdge".identifierGet,
            clockEdge.attrGetEventControl
          )
          // ::circt::hw::InnerSymAttr
          // namedAttributeApi.namedAttributeGet("inner_sym".identifierGet, ???),
          // ::mlir::UnitAttr
          // namedAttributeApi.namedAttributeGet("forceable".identifierGet, ???)
        )
      ,
      operands = Seq(clock),
      resultsTypes = Some(Seq(tpe))
    )
  )
  extension (ref: Reg) def operation: Operation = ref._operation
end given
given RegResetApi with
  inline def op(
    name:          String,
    location:      Location,
    nameKind:      FirrtlNameKind,
    tpe:           Type,
    clock:         Value,
    reset:         Value,
    resetValue:    Value,
    clockEdge:     FirrtlEventControl,
    resetType:     RegResetType,
    resetPolarity: RegResetPolarity
  )(
    using arena:   Arena,
    context:       Context
  ): RegReset = RegReset(
    summon[OperationApi].operationCreate(
      name = "firrtl.regreset",
      location = location,
      namedAttributes =
        val namedAttributeApi = summon[NamedAttributeApi]
        Seq(
          // ::mlir::StringAttr
          namedAttributeApi.namedAttributeGet("name".identifierGet, name.stringAttrGet),
          // ::circt::firrtl::NameKindEnumAttr
          namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
          // ::mlir::ArrayAttr
          namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet),
          // ::circt::firrtl::EventControlAttr
          namedAttributeApi.namedAttributeGet(
            "clockEdge".identifierGet,
            clockEdge.attrGetEventControl
          ),
          // ::circt::firrtl::RegResetTypeAttr
          namedAttributeApi.namedAttributeGet(
            "resetType".identifierGet,
            resetType.attrValue.integerAttrGet(32.integerTypeGet)
          ),
          // ::circt::firrtl::RegResetPolarityAttr
          namedAttributeApi.namedAttributeGet(
            "resetPolarity".identifierGet,
            resetPolarity.attrValue.integerAttrGet(32.integerTypeGet)
          )
          // ::circt::hw::InnerSymAttr
          // namedAttributeApi.namedAttributeGet("inner_sym".identifierGet, ???),
          // ::mlir::UnitAttr
          // namedAttributeApi.namedAttributeGet("forceable".identifierGet, ???)
        )
      ,
      operands = Seq(clock, reset, resetValue),
      resultsTypes = Some(Seq(tpe))
    )
  )
  extension (ref: RegReset) def operation: Operation = ref._operation
end given
given WireApi with
  def op(
    name:        String,
    location:    Location,
    nameKind:    FirrtlNameKind,
    tpe:         Type,
    forceable:   Boolean = false
  )(
    using arena: Arena,
    context:     Context
  ): Wire =
    Wire(
      summon[OperationApi].operationCreate(
        name = "firrtl.wire",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          val baseAttrs         = Seq(
            // ::mlir::StringAttr
            namedAttributeApi.namedAttributeGet("name".identifierGet, name.stringAttrGet),
            // ::circt::firrtl::NameKindEnumAttr
            namedAttributeApi.namedAttributeGet("nameKind".identifierGet, nameKind.attrGetNameKind),
            // ::mlir::ArrayAttr
            namedAttributeApi.namedAttributeGet("annotations".identifierGet, Seq.empty.arrayAttrGet)
          )
          if forceable then
            baseAttrs :+ namedAttributeApi.namedAttributeGet(
              "forceable".identifierGet,
              summon[AttributeApi].unitAttrGet
            )
          else baseAttrs
        ,
        resultsTypes = Some(if forceable then Seq(tpe, tpe.getRef(true)) else Seq(tpe))
      )
    )
  extension (ref: Wire)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

// Statements
given AttachApi with
  def op(
    signals:  Seq[Value],
    location: Location
  )(
    using Arena,
    Context
  ): Attach =
    Attach(summon[OperationApi].operationCreate(name = "firrtl.attach", location = location, operands = signals))
  extension (ref: Attach) def operation: Operation = ref._operation
end given

given ConnectApi with
  inline def op(
    src:         Value,
    dst:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Connect =
    Connect(
      summon[OperationApi].operationCreate(
        name = "firrtl.connect",
        location = location,
        operands = Seq(dst, src)
      )
    )
  extension (ref: Connect) def operation: Operation = ref._operation
end given

given LayerBlockApi with
  inline def op(
    layerPath:   Seq[String],
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): LayerBlock =
    LayerBlock(
      summon[OperationApi].operationCreate(
        name = "firrtl.layerblock",
        location = location,
        regionBlockTypeLocations = Seq(
          Seq((Seq.empty, Seq.empty))
        ),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::SymbolRefAttr
            namedAttributeApi.namedAttributeGet(
              "layerName".identifierGet,
              symbolRef(layerPath)
            )
          )
      )
    )
  extension (ref: LayerBlock)
    inline def block(
      using Arena
    ): Block = operation.getFirstRegion.getFirstBlock
    def operation: Operation = ref._operation
end given

given RefDefineApi with
  inline def op(
    dest:        Value,
    src:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefDefine =
    RefDefine(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.define",
        location = location,
        operands = Seq(dest, src)
      )
    )
  extension (ref: RefDefine) def operation: Operation = ref._operation
end given

given RefForceInitialApi with
  inline def op(
    predicate:   Value,
    dest:        Value,
    src:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefForceInitial =
    RefForceInitial(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.force_initial",
        location = location,
        operands = Seq(predicate, dest, src)
      )
    )

  extension (ref: RefForceInitial) def operation: Operation = ref._operation
end given

given RefForceApi with
  inline def op(
    clock:       Value,
    predicate:   Value,
    dest:        Value,
    src:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefForce =
    RefForce(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.force",
        location = location,
        operands = Seq(clock, predicate, dest, src)
      )
    )
  extension (ref: RefForce) def operation: Operation = ref._operation
end given

given RefReleaseInitialApi with
  inline def op(
    predicate:   Value,
    dest:        Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefReleaseInitial =
    RefReleaseInitial(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.release_initial",
        location = location,
        operands = Seq(predicate, dest)
      )
    )

  extension (ref: RefReleaseInitial) def operation: Operation = ref._operation
end given

given RefReleaseApi with
  inline def op(
    clock:       Value,
    predicate:   Value,
    dest:        Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefRelease =
    RefRelease(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.release",
        location = location,
        operands = Seq(clock, predicate, dest)
      )
    )
  extension (ref: RefRelease) def operation: Operation = ref._operation
end given

given WhenApi with
  inline def op(
    cond:        Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): When =
    When(
      summon[OperationApi].operationCreate(
        name = "firrtl.when",
        location = location,
        operands = Seq(cond),
        regionBlockTypeLocations = Seq(
          // cond
          Seq((Seq.empty, Seq.empty)),
          // else
          Seq((Seq.empty, Seq.empty))
        )
      )
    )
  extension (ref: When)
    def operation: Operation = ref._operation
    def condBlock(
      using Arena
    ): Block = operation.getRegion(0).getFirstBlock
    def elseBlock(
      using Arena
    ): Block = operation.getRegion(1).getFirstBlock
end given

given VerifAssertApi with
  def op(
    property: Value,
    enable:   scala.Option[Value],
    label:    scala.Option[String],
    location: Location
  )(
    using Arena,
    Context
  ): VerifAssert =
    VerifAssert(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.verif.assert",
        location = location,
        namedAttributes = label
          .map(value => summon[NamedAttributeApi].namedAttributeGet("label".identifierGet, value.stringAttrGet))
          .toSeq,
        operands = Seq(property) ++ enable.toSeq
      )
    )
  extension (ref: VerifAssert) def operation: Operation = ref._operation
end given

given VerifAssumeApi with
  def op(
    property: Value,
    enable:   scala.Option[Value],
    label:    scala.Option[String],
    location: Location
  )(
    using Arena,
    Context
  ): VerifAssume =
    VerifAssume(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.verif.assume",
        location = location,
        namedAttributes = label
          .map(value => summon[NamedAttributeApi].namedAttributeGet("label".identifierGet, value.stringAttrGet))
          .toSeq,
        operands = Seq(property) ++ enable.toSeq
      )
    )
  extension (ref: VerifAssume) def operation: Operation = ref._operation
end given

given VerifCoverApi with
  def op(
    property: Value,
    enable:   scala.Option[Value],
    label:    scala.Option[String],
    location: Location
  )(
    using Arena,
    Context
  ): VerifCover =
    VerifCover(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.verif.cover",
        location = location,
        namedAttributes = label
          .map(value => summon[NamedAttributeApi].namedAttributeGet("label".identifierGet, value.stringAttrGet))
          .toSeq,
        operands = Seq(property) ++ enable.toSeq
      )
    )
  extension (ref: VerifCover) def operation: Operation = ref._operation
end given

given VerifRequireApi with
  def op(
    property: Value,
    label:    scala.Option[String],
    location: Location
  )(
    using Arena,
    Context
  ): VerifRequire =
    VerifRequire(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.verif.require",
        location = location,
        namedAttributes = label
          .map(value => summon[NamedAttributeApi].namedAttributeGet("label".identifierGet, value.stringAttrGet))
          .toSeq,
        operands = Seq(property)
      )
    )
  extension (ref: VerifRequire) def operation: Operation = ref._operation
end given

given VerifEnsureApi with
  def op(
    property: Value,
    label:    scala.Option[String],
    location: Location
  )(
    using Arena,
    Context
  ): VerifEnsure =
    VerifEnsure(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.verif.ensure",
        location = location,
        namedAttributes = label
          .map(value => summon[NamedAttributeApi].namedAttributeGet("label".identifierGet, value.stringAttrGet))
          .toSeq,
        operands = Seq(property)
      )
    )
  extension (ref: VerifEnsure) def operation: Operation = ref._operation
end given
// Expression

given LTLAndIntrinsicApi with
  def op(
    inputs:   Seq[Value],
    location: Location
  )(
    using Arena,
    Context
  ): LTLAndIntrinsic =
    LTLAndIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.and",
        location = location,
        operands = inputs,
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLAndIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedAtomIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedAtomIntrinsic =
    val edgeAttr = summon[NamedAttributeApi].namedAttributeGet("edge".identifierGet, edge.attrGetEventControl)
    LTLClockedAtomIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_atom",
        location = location,
        namedAttributes = Seq(edgeAttr),
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedAtomIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedDelayIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    delay:    Long,
    length:   scala.Option[Long],
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedDelayIntrinsic =
    val namedAttributeApi = summon[NamedAttributeApi]
    val attrs             =
      Seq(
        namedAttributeApi.namedAttributeGet("edge".identifierGet, edge.attrGetEventControl),
        namedAttributeApi.namedAttributeGet("delay".identifierGet, delay.integerAttrGet(64.integerTypeGet))
      ) ++ length
        .map(value =>
          namedAttributeApi.namedAttributeGet("length".identifierGet, value.integerAttrGet(64.integerTypeGet))
        )
        .toSeq
    LTLClockedDelayIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_delay",
        location = location,
        namedAttributes = attrs,
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedDelayIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedEventuallyIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedEventuallyIntrinsic =
    val edgeAttr = summon[NamedAttributeApi].namedAttributeGet("edge".identifierGet, edge.attrGetEventControl)
    LTLClockedEventuallyIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_eventually",
        location = location,
        namedAttributes = Seq(edgeAttr),
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedEventuallyIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedGoToRepeatIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    base:     Long,
    more:     Long,
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedGoToRepeatIntrinsic =
    val namedAttributeApi = summon[NamedAttributeApi]
    LTLClockedGoToRepeatIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_goto_repeat",
        location = location,
        namedAttributes = Seq(
          namedAttributeApi.namedAttributeGet("edge".identifierGet, edge.attrGetEventControl),
          namedAttributeApi.namedAttributeGet("base".identifierGet, base.integerAttrGet(64.integerTypeGet)),
          namedAttributeApi.namedAttributeGet("more".identifierGet, more.integerAttrGet(64.integerTypeGet))
        ),
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedGoToRepeatIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedNonConsecutiveRepeatIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    base:     Long,
    more:     Long,
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedNonConsecutiveRepeatIntrinsic =
    val namedAttributeApi = summon[NamedAttributeApi]
    LTLClockedNonConsecutiveRepeatIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_non_consecutive_repeat",
        location = location,
        namedAttributes = Seq(
          namedAttributeApi.namedAttributeGet("edge".identifierGet, edge.attrGetEventControl),
          namedAttributeApi.namedAttributeGet("base".identifierGet, base.integerAttrGet(64.integerTypeGet)),
          namedAttributeApi.namedAttributeGet("more".identifierGet, more.integerAttrGet(64.integerTypeGet))
        ),
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedNonConsecutiveRepeatIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedRepeatIntrinsicApi with
  def op(
    input:    Value,
    edge:     FirrtlEventControl,
    clock:    Value,
    base:     Long,
    more:     scala.Option[Long],
    location: Location
  )(
    using Arena,
    Context
  ): LTLClockedRepeatIntrinsic =
    val namedAttributeApi = summon[NamedAttributeApi]
    val attrs             =
      Seq(
        namedAttributeApi.namedAttributeGet("edge".identifierGet, edge.attrGetEventControl),
        namedAttributeApi.namedAttributeGet("base".identifierGet, base.integerAttrGet(64.integerTypeGet))
      ) ++ more
        .map(value =>
          namedAttributeApi.namedAttributeGet("more".identifierGet, value.integerAttrGet(64.integerTypeGet))
        )
        .toSeq
    LTLClockedRepeatIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_repeat",
        location = location,
        namedAttributes = attrs,
        operands = Seq(input, clock),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedRepeatIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLClockedUntilIntrinsicApi with
  def op(
    input:     Value,
    condition: Value,
    edge:      FirrtlEventControl,
    clock:     Value,
    location:  Location
  )(
    using Arena,
    Context
  ): LTLClockedUntilIntrinsic =
    val edgeAttr = summon[NamedAttributeApi].namedAttributeGet("edge".identifierGet, edge.attrGetEventControl)
    LTLClockedUntilIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.clocked_until",
        location = location,
        namedAttributes = Seq(edgeAttr),
        operands = Seq(input, clock, condition),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLClockedUntilIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLConcatIntrinsicApi with
  def op(
    inputs:   Seq[Value],
    location: Location
  )(
    using Arena,
    Context
  ): LTLConcatIntrinsic =
    LTLConcatIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.concat",
        location = location,
        operands = inputs,
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLConcatIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLImplicationIntrinsicApi with
  def op(
    antecedent: Value,
    consequent: Value,
    location:   Location
  )(
    using Arena,
    Context
  ): LTLImplicationIntrinsic =
    LTLImplicationIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.implication",
        location = location,
        operands = Seq(antecedent, consequent),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLImplicationIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLImpliesIntrinsicApi with
  def op(
    lhs:      Value,
    rhs:      Value,
    location: Location
  )(
    using Arena,
    Context
  ): LTLImpliesIntrinsic =
    LTLImpliesIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.implies",
        location = location,
        operands = Seq(lhs, rhs),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLImpliesIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLIffIntrinsicApi with
  def op(
    lhs:      Value,
    rhs:      Value,
    location: Location
  )(
    using Arena,
    Context
  ): LTLIffIntrinsic =
    LTLIffIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.iff",
        location = location,
        operands = Seq(lhs, rhs),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLIffIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLIntersectIntrinsicApi with
  def op(
    inputs:   Seq[Value],
    location: Location
  )(
    using Arena,
    Context
  ): LTLIntersectIntrinsic =
    LTLIntersectIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.intersect",
        location = location,
        operands = inputs,
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLIntersectIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLNotIntrinsicApi with
  def op(
    input:    Value,
    location: Location
  )(
    using Arena,
    Context
  ): LTLNotIntrinsic =
    LTLNotIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.not",
        location = location,
        operands = Seq(input),
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLNotIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given LTLOrIntrinsicApi with
  def op(
    inputs:   Seq[Value],
    location: Location
  )(
    using Arena,
    Context
  ): LTLOrIntrinsic =
    LTLOrIntrinsic(
      summon[OperationApi].operationCreate(
        name = "firrtl.int.ltl.or",
        location = location,
        operands = inputs,
        resultsTypes = Some(Seq(1.getUInt))
      )
    )
  extension (ref: LTLOrIntrinsic)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given AddPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AddPrim =
    AddPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.add",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AddPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given AndPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AndPrim =
    AndPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.and",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AndPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = operation.getResult(0)

end given

given AndRPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AndRPrim = AndRPrim(
    summon[OperationApi].operationCreate(
      name = "firrtl.andr",
      location = location,
      operands = Seq(input),
      inferredResultsTypes = Some(1)
    )
  )
  extension (ref: AndRPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = operation.getResult(0)

end given

given AsResetPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AsResetPrim =
    AsResetPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.asReset",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AsResetPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given AsClockPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AsClockPrim =
    AsClockPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.asClock",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AsClockPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given AsSIntPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AsSIntPrim =
    AsSIntPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.asSInt",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AsSIntPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = operation.getResult(0)
end given

given AsUIntPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): AsUIntPrim =
    AsUIntPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.asUInt",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: AsUIntPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = operation.getResult(0)
end given

given BitsPrimApi with
  def op(
    input:       Value,
    hi:          BigInt,
    lo:          BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): BitsPrim =
    BitsPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.bits",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi.namedAttributeGet(
              "hi".identifierGet,
              hi.toLong.integerAttrGet(32.integerTypeGet)
            ),
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("lo".identifierGet, lo.toLong.integerAttrGet(32.integerTypeGet))
          )
        ,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: BitsPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given BitCastApi with
  def op(
    input:       Value,
    tpe:         Type,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): BitCast =
    BitCast(
      summon[OperationApi].operationCreate(
        name = "firrtl.bitcast",
        location = location,
        operands = Seq(input),
        resultsTypes = Some(Seq(tpe))
      )
    )
  extension (ref: BitCast)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = operation.getResult(0)

end given

given CatPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): CatPrim =
    CatPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.cat",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: CatPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given ConstantApi with
  def op(
    input:       BigInt,
    width:       Int,
    signed:      Boolean,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Constant =
    if (!signed)
      require(input >= 0)

    val valLength =
      // infer the constant width with the input value width.
      if (width == -1)
        if (signed) input.bitLength + 1 else scala.math.max(input.bitLength, 1)
      else width
    val valType    = if (signed) valLength.integerTypeSignedGet else valLength.integerTypeUnsignedGet
    val resultType =
      if (signed) valLength.getSInt else valLength.getUInt
    Constant(
      summon[OperationApi].operationCreate(
        name = "firrtl.constant",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet(
                "value".identifierGet,
                input.attrGetIntegerFromString(
                  valType,
                  Some(valLength)
                )
              )
          )
        ,
        resultsTypes = Some(
          Seq(
            resultType
          )
        )
      )
    )
  extension (ref: Constant)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given CvtPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): CvtPrim =
    CvtPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.cvt",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: CvtPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given DShlPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): DShlPrim =
    DShlPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.dshl",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: DShlPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given DShrPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): DShrPrim =
    DShrPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.dshr",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: DShrPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given DivPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): DivPrim =
    DivPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.div",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: DivPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given EQPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): EQPrim =
    EQPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.eq",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: EQPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given GEQPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): GEQPrim =
    GEQPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.geq",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: GEQPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given GTPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): GTPrim =
    GTPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.gt",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: GTPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given HeadPrimApi with
  def op(
    input:       Value,
    amount:      BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): HeadPrim =
    HeadPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.head",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("amount".identifierGet, amount.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: HeadPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given InvalidValueApi with
  def op(
    tpe:         Type,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): InvalidValue = InvalidValue(
    summon[OperationApi].operationCreate(
      name = "firrtl.invalidvalue",
      location = location,
      resultsTypes = Some(Seq(tpe))
    )
  )
  extension (ref: InvalidValue)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given LEQPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): LEQPrim =
    LEQPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.leq",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: LEQPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given LTPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): LTPrim =
    LTPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.lt",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: LTPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given MulPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): MulPrim =
    MulPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.mul",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: MulPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given MuxPrimApi with
  def op(
    sel:         Value,
    high:        Value,
    low:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): MuxPrim =
    MuxPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.mux",
        location = location,
        operands = Seq(sel, high, low),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: MuxPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given NEQPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): NEQPrim =
    NEQPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.neq",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: NEQPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given NegPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): NegPrim =
    NegPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.neg",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: NegPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given NotPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): NotPrim =
    NotPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.not",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: NotPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given OpenSubfieldApi with
  def op(
    input:       Value,
    fieldIndex:  BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Subfield =
    Subfield(
      summon[OperationApi].operationCreate(
        name = "firrtl.opensubfield",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet(
                "fieldIndex".identifierGet,
                fieldIndex.attrGetIntegerFromString(32.integerTypeGet)
              )
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )

  extension (ref: OpenSubfield)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given OrPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): OrPrim =
    OrPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.or",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: OrPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given OrRPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): OrRPrim =
    OrRPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.orr",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: OrRPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given PadPrimApi with
  def op(
    input:       Value,
    amount:      BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): PadPrim =
    PadPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.pad",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("amount".identifierGet, amount.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: PadPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given RefCastApi with
  def op(
    input:       Value,
    tpe:         Type,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefCast =
    RefCast(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.cast",
        location = location,
        operands = Seq(input),
        resultsTypes = Some(Seq(tpe))
      )
    )
  extension (ref: RefCast)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given RefResolveApi with
  def op(
    ref:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefResolve =
    RefResolve(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.resolve",
        location = location,
        operands = Seq(ref),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: RefResolve)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given RefSendApi with
  def op(
    ref:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefSend =
    RefSend(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.send",
        location = location,
        operands = Seq(ref),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: RefSend)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given RefSubApi with
  def op(
    input:       Value,
    index:       BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RefSub =
    RefSub(
      summon[OperationApi].operationCreate(
        name = "firrtl.ref.sub",
        location = location,
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("index".identifierGet, index.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )

  extension (ref: RefSub)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given RemPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): RemPrim =
    RemPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.rem",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: RemPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given ShlPrimApi with
  def op(
    input:       Value,
    amount:      BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): ShlPrim =
    ShlPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.shl",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("amount".identifierGet, amount.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: ShlPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given ShrPrimApi with
  def op(
    input:       Value,
    amount:      BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): ShrPrim =
    ShrPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.shr",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("amount".identifierGet, amount.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: ShrPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given SubPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): SubPrim =
    SubPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.sub",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: SubPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given SubaccessApi with
  def op(
    input:       Value,
    index:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Subaccess =
    Subaccess(
      summon[OperationApi].operationCreate(
        name = "firrtl.subaccess",
        location = location,
        operands = Seq(input, index),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: Subaccess)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given SubfieldApi with
  def op(
    input:       Value,
    fieldIndex:  BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Subfield =
    Subfield(
      summon[OperationApi].operationCreate(
        name = "firrtl.subfield",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet(
                "fieldIndex".identifierGet,
                fieldIndex.attrGetIntegerFromString(32.integerTypeGet)
              )
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: Subfield)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)
end given

given SubindexApi with
  def op(
    input:       Value,
    index:       BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): Subindex =
    Subindex(
      summon[OperationApi].operationCreate(
        name = "firrtl.subindex",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("index".identifierGet, index.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: Subindex)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given TailPrimApi with
  def op(
    input:       Value,
    amount:      BigInt,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): TailPrim =
    TailPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.tail",
        location = location,
        operands = Seq(input),
        namedAttributes =
          val namedAttributeApi = summon[NamedAttributeApi]
          Seq(
            // ::mlir::IntegerAttr
            namedAttributeApi
              .namedAttributeGet("amount".identifierGet, amount.attrGetIntegerFromString(32.integerTypeGet))
          )
        ,
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: TailPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given XorPrimApi with
  def op(
    lhs:         Value,
    rhs:         Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): XorPrim =
    XorPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.xor",
        location = location,
        operands = Seq(lhs, rhs),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: XorPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given

given XorRPrimApi with
  def op(
    input:       Value,
    location:    Location
  )(
    using arena: Arena,
    context:     Context
  ): XorRPrim =
    XorRPrim(
      summon[OperationApi].operationCreate(
        name = "firrtl.xorr",
        location = location,
        operands = Seq(input),
        inferredResultsTypes = Some(1)
      )
    )
  extension (ref: XorRPrim)
    def operation: Operation = ref._operation
    def result(
      using Arena
    ): Value = ref.operation.getResult(0)

end given
