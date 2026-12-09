package me.jiuyang.syntheke.circt

import scala.collection.immutable.VectorMap
import scala.collection.mutable
import scala.util.Using

import me.jiuyang.syntheke.*

import org.llvm.circt.scalalib.capi.dialect.firrtl.given_DialectApi
import org.llvm.circt.scalalib.capi.dialect.firrtl.{
  given_FirrtlBundleFieldApi,
  given_FirrtlDirectionApi,
  given_FirrtlNameKindApi,
  given_TypeApi,
  DialectApi as FirrtlDialectApi,
  FirrtlBundleField,
  FirrtlBundleFieldApi,
  FirrtlConvention,
  FirrtlNameKind,
  TypeApi as FirrtlTypeApi
}
import org.llvm.mlir.scalalib.capi.support.{*, given}
import org.llvm.circt.scalalib.capi.dialect.ltl.given_DialectApi
import org.llvm.circt.scalalib.capi.dialect.ltl.DialectApi as LTLDialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.given_DialectApi
import org.llvm.circt.scalalib.capi.dialect.verif.DialectApi as VerifDialectApi
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions
import org.llvm.circt.scalalib.dialect.firrtl.operation.given
import org.llvm.circt.scalalib.dialect.firrtl.operation.{
  Circuit,
  CircuitApi,
  ConnectApi,
  ExtModuleApi,
  InstanceApi,
  ModuleApi,
  RefDefineApi,
  RefResolveApi
}
import org.llvm.mlir.scalalib.capi.ir.{
  given_AttributeApi,
  given_BlockApi,
  given_ContextApi,
  given_IdentifierApi,
  given_LocationApi,
  given_ModuleApi,
  given_NamedAttributeApi,
  given_OperationApi,
  given_RegionApi,
  given_TypeApi,
  given_ValueApi,
  Block,
  Context,
  ContextApi,
  LocationApi,
  Module as MlirModule,
  ModuleApi as MlirModuleApi,
  Operation,
  Type as MlirType,
  Value
}

import java.io.OutputStream
import java.lang.foreign.Arena
import java.nio.file.Files
import java.nio.file.StandardCopyOption.{ATOMIC_MOVE, REPLACE_EXISTING}

final class ElaborationException(message: String) extends RuntimeException(message)

object Elaborator:
  private type ModuleInterface = (name: String, ports: Vector[PortPlan], layers: Vector[Vector[String]])

  private def fail(message: String): Nothing = throw ElaborationException(message)

  private def writeFile(file: os.Path)(write: OutputStream => Unit): Unit =
    val pending = Files.createTempFile(file.toNIO.getParent, ".elaborate-", ".tmp")
    try
      Using.resource(Files.newOutputStream(pending))(write)
      Files.move(pending, file.toNIO, ATOMIC_MOVE, REPLACE_EXISTING)
    finally Files.deleteIfExists(pending)

  private def writeBytecode(
    module: MlirModule,
    file:   os.Path
  )(
    using Arena
  ): Unit =
    writeFile(file)(out => module.getOperation.writeBytecode(out.write(_)))

  /** Writes each circuit's bytecode under `ZAOZI_OUTDIR` (the working directory by default). Returns the same
    * dependency-ordered entries written to `metadata.json`.
    */
  def elaborate(roots: Seq[ResolvedDesign[?]]): Vector[ujson.Obj] =
    val outputDir    = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), os.pwd)
    val designs      = Compilation.order(roots)
    val wrapperNames = designs.map { design =>
      val wrapper = design.spec.root
      wrapper.moduleName -> s"wrapper '${wrapper.moduleName}' at ${wrapper.loc.show}"
    }
    val names        = new ModuleNames(wrapperNames)
    val interfaces   = mutable.Map.empty[String, ModuleInterface]
    val units        = designs.map { resolved =>
      val dependencies            = resolved.dependencies.sortBy(_._1.toString).map { (id, child) =>
        id -> interfaces(child.spec.root.moduleName)
      }
      val directory               = outputDir / resolved.spec.root.moduleName
      os.makeDir.all(directory)
      val (files, interface)      = elaborateUnit(resolved, dependencies, names, directory)
      interfaces(interface.name) = interface
      ujson.Obj(
        "circuit"      -> interface.name,
        "files"        -> files,
        "dependencies" -> ujson.Arr.from(dependencies.map(_._2.name).distinct.sorted)
      )
    }
    os.makeDir.all(outputDir)
    writeFile(outputDir / "metadata.json")(out => ujson.writeToOutputStream(ujson.Arr.from(units), out))
    units

  private def elaborateUnit(
    resolved:     ResolvedDesign[?],
    dependencies: Vector[(ModuleId, ModuleInterface)],
    names:        ModuleNames,
    directory:    os.Path
  ): (ujson.Arr, ModuleInterface) =
    def implementation[FP](definition: GeneratorDefinition[FP]): CirctGenerator[FP] = definition match
      case generator: CirctGenerator[FP] => generator
      case _ => fail(s"generator ${definition.name} has no FIRRTL implementation")

    val arena = Arena.ofConfined()
    try
      given Arena = arena
      Using.Manager { use =>
        given Context = use(summon[ContextApi].contextCreate)(
          using _.destroy()
        )
        summon[FirrtlDialectApi].loadDialect
        summon[LTLDialectApi].loadDialect
        summon[VerifDialectApi].loadDialect

        val unknownLoc = summon[LocationApi].locationUnknownGet

        def portField(port: PortPlan): FirrtlBundleField =
          summon[FirrtlBundleFieldApi].createFirrtlBundleField(
            port.name,
            port.direction == PortDirection.Input,
            Translate.tpe(port.portType)
          )

        def typeText(t: MlirType): String =
          val sb = new StringBuilder
          t.print(sb ++= _)
          sb.result()

        def firstDiff(exp: MlirType, act: MlirType, path: String): Option[String] =
          if exp.equal(act) then None
          else if exp.isBundle && act.isBundle then
            val (ne, na) = (exp.getBundleNumFields.toInt, act.getBundleNumFields.toInt)
            if ne != na then Some(s"$path: $ne fields expected, generator has $na")
            else
              (0 until ne).view.flatMap { i =>
                val (fe, fa) = (exp.getBundleFieldByIndex(i), act.getBundleFieldByIndex(i))
                if fe.getName != fa.getName then Some(s"$path: field $i is '${fa.getName}', expected '${fe.getName}'")
                else if fe.getIsFlip != fa.getIsFlip then
                  Some(s"$path.${fe.getName}: flip is ${fa.getIsFlip}, expected ${fe.getIsFlip}")
                else firstDiff(fe.getType, fa.getType, s"$path.${fe.getName}")
              }.headOption
                .orElse(Some(s"$path: ${typeText(exp)} vs ${typeText(act)}"))
          else if exp.isVector && act.isVector then
            if exp.getVectorElementNum != act.getVectorElementNum then
              Some(
                s"$path: Vec[${exp.getVectorElementNum}] expected, generator has Vec[${act.getVectorElementNum}]"
              )
            else
              firstDiff(exp.getVectorElementType, act.getVectorElementType, s"$path[]")
                .orElse(Some(s"$path: ${typeText(exp)} vs ${typeText(act)}"))
          else Some(s"$path: expected ${typeText(exp)}, generator has ${typeText(act)}")

        def checkedPorts(
          instOp:   Operation,
          expected: Vector[(String, Boolean, ProtocolInterface)],
          subject:  String,
          at:       String
        ): VectorMap[String, Value] =
          val names  = instOp.getInherentAttributeByName("portNames")
          val byName = VectorMap.from(
            Vector.tabulate(names.arrayAttrGetNumElements)(i => names.arrayAttrGetElement(i).stringAttrGetValue -> i)
          )
          val dirs   = instOp.getInherentAttributeByName("portDirections")
          expected.foreach { (name, expectOutput, interface) =>
            byName.get(name) match
              case None    =>
                fail(s"port mismatch at $subject#$name: declaration has no matching generator port, at $at")
              case Some(i) =>
                val actualOutput = dirs.denseBoolArrayGetElement(i)
                if actualOutput != expectOutput then
                  fail(
                    s"port mismatch at $subject#$name: port direction is ${
                        if actualOutput then "output" else "input"
                      }, expected ${if expectOutput then "output" else "input"}, at $at"
                  )
                firstDiff(Translate.tpe(interface), instOp.getResult(i).getType, name).foreach { diff =>
                  fail(
                    s"port mismatch at $subject#$name: port type differs from the settled interface at $diff, at $at"
                  )
                }
          }
          byName.keys.toVector.filterNot(expected.map(_._1).contains).sorted.foreach { extra =>
            fail(s"port mismatch at $subject#$extra: generator port has no corresponding declaration, at $at")
          }
          byName.map((n, i) => n -> instOp.getResult(i))

        given MlirModule = use(summon[MlirModuleApi].moduleCreateEmpty(unknownLoc))(
          using _.destroy()
        )
        val circuitName  = resolved.spec.root.moduleName
        val rootFile     = directory / s"$circuitName.mlirbc"
        val moduleFiles  = Vector.newBuilder[String]
        val definitions  = names.collect(s"wrapper '$circuitName'") { (name, definition) =>
          val file = directory / s"$name.mlirbc"
          writeBytecode(definition, file)
          moduleFiles += file.last
        }
        given Circuit    = summon[CircuitApi].op(circuitName)
        summon[Circuit].appendToModule()

        dependencies.distinctBy(_._2.name).foreach { (_, child) =>
          summon[ExtModuleApi]
            .op(
              child.name,
              child.name,
              unknownLoc,
              FirrtlConvention.Scalarized,
              child.ports.map(p => (portField(p), unknownLoc)),
              child.layers,
              Seq.empty
            )
            .appendToCircuit()
        }

        val ports     = resolved.portPlans.sortBy(_.name)
        val portIndex = VectorMap.from(ports.zipWithIndex.map((p, i) => p.name -> i))
        val module    = summon[ModuleApi].op(
          circuitName,
          unknownLoc,
          FirrtlConvention.Scalarized,
          ports.map(p => (portField(p), unknownLoc)),
          resolved.probeCatalog.ports.map(_.reference.layer)
        )
        given Block   = module.block

        val edgesByNode     = ResolvedEdge.byNode(resolved.edges)
        val generatorValues = resolved.generatorModules.sortBy(_.spec.id.toString).iterator.flatMap { generator =>
          val spec     = generator.spec
          val name     = spec.id.path.last
          val instOp   = implementation(spec.definition).instantiate(generator.fullParam, name, spec.loc, definitions)
          val expected = spec.nodes.map { node =>
            val edge = edgesByNode(ModuleNodeId(spec.id, node.name))
            (node.name, node.direction == NodeDirection.Outward, edge.portType)
          } ++ generator.probePorts.map(p => (p.name, true, p.tpe)) ++
            generator.observedPorts.map(p => (p.portName, false, p.reference.inner))
          checkedPorts(instOp, expected, spec.id.toString, spec.loc.show).iterator.map((n, v) => (name, n) -> v)
        }
        val wrapperValues   = dependencies.iterator.flatMap { (id, child) =>
          val name   = id.path.last
          val instOp = summon[InstanceApi].op(
            child.name,
            name,
            FirrtlNameKind.Interesting,
            unknownLoc,
            child.ports.map(portField),
            child.layers
          )
          instOp.operation.appendToBlock()
          child.ports.iterator.zipWithIndex.map((p, i) => (name, p.name) -> instOp.operation.getResult(i))
        }
        val childValues     = VectorMap.from(generatorValues ++ wrapperValues)
        val layers          = module.inheritInstanceLayers()

        def baseOf(e: LocalEndpoint): Value = e match
          case LocalEndpoint.ThisPort(port)        => module.getIO(portIndex(port))
          case LocalEndpoint.ChildPort(inst, port) => childValues((inst, port))

        def targetKey(wire: WirePlan): (String, String) = wire.to match
          case LocalEndpoint.ThisPort(port)        => ("", port)
          case LocalEndpoint.ChildPort(inst, port) => (inst, port)

        resolved.wirePlans.sortBy(targetKey).foreach { wp =>
          wp.kind match
            case WireKind.Connect         =>
              Translate.connectPorts(baseOf(wp.from), baseOf(wp.to), unknownLoc)
            case WireKind.DefineReference =>
              summon[RefDefineApi].op(baseOf(wp.to), baseOf(wp.from), unknownLoc).operation.appendToBlock()
            case WireKind.ReadReference   =>
              val read = summon[RefResolveApi].op(baseOf(wp.from), unknownLoc)
              read.operation.appendToBlock()
              summon[ConnectApi].op(read.result, baseOf(wp.to), unknownLoc).operation.appendToBlock()
        }

        module.appendToCircuit()

        summon[Circuit].declareInstantiatedModules()
        summon[Circuit].declareLayers()

        writeBytecode(summon[MlirModule], rootFile)
        (
          ujson.Arr.from(rootFile.last +: moduleFiles.result().sorted),
          (name = circuitName, ports = ports, layers = layers)
        )
      }.get
    finally arena.close()

  /** Checks FIRRTL names across all roots of one elaboration. Each unit emits its own module files. */
  private final class ModuleNames(wrapperNames: Seq[(String, String)]):
    private final case class Generated(owner: AnyRef, hardwareParameter: ujson.Value, unit: String):
      override def toString: String =
        s"generator ${owner.getClass.getName.stripSuffix("$")}($hardwareParameter) in $unit"

    private val declarations = mutable.HashMap.empty[String, String | Generated]

    wrapperNames.foreach((name, origin) => register(name, origin))

    private def register(name: String, definition: String | Generated): Unit =
      (declarations.get(name), definition) match
        case (None, _)                                                                                                =>
          declarations(name) = definition
        case (Some(a: Generated), b: Generated) if (a.owner eq b.owner) && a.hardwareParameter == b.hardwareParameter =>
          ()
        case (Some(first), _)                                                                                         =>
          fail(s"FIRRTL module '$name' is defined by both $first and $definition")

    /** Emits each definition while its arena is open and destroys the module when `emit` returns. */
    def collect(unit: String)(emit: Arena ?=> (String, MlirModule) => Unit): ModuleDefinitions = new ModuleDefinitions:
      private val emitted = mutable.HashSet.empty[String]

      def define(
        name:              String,
        owner:             AnyRef,
        hardwareParameter: ujson.Value
      )(module:            => MlirModule
      )(
        using arena:       Arena
      ): Unit =
        register(name, Generated(owner, hardwareParameter, unit))
        if !emitted.contains(name) then
          val definition = module
          try emit(name, definition)
          finally definition.destroy()
          emitted += name
