#import "../lib.typ": *
#import "../figures/units.typ": units

= The hardware boundary <ch-hardware>

This chapter is the contract between Syntheke and the generators it calls, and how a negotiated design becomes
circuits.

== The generator contract <sec-generator-contract>

A generator takes a full parameter and produces a module:

+ Its ports, public probe ports, observation inputs, layers and body are all determined by the full parameter. For
  nodes declared from the user parameter, the full parameter function writes their names and interfaces into `FP`.
+ The writer encodes the full parameter deterministically, including every value used to generate hardware.
  Equal JSON values for the same generator identify the same module (@sec-module-identity).
+ It is called with the full parameter alone, so `FP` written as JSON elaborates the IP standalone. Observers are
  the exception: the probe handles in their full parameter are written to JSON but cannot be read back.

A generator has no implicit clock or reset. Clock and reset inputs are inward nodes of a carrier protocol, with a
port and a bind like any other node (@sec-carriers). Protocol parameters carry domain identities during negotiation.
The generator receives the hardware properties it needs through `FP`. For example, a DMA completion
generator can take `DmaParam(channelBits, irqChannel)` and reuse its RTL in two SoCs with different supplies.

A `GeneratorDefinition[FP]` provides a name and two functions of the full parameter. `probeDeclaration`
describes the generator's public probe ports, and `observedPorts` lists the physical probe ports it reads.
Syntheke and backend subclasses can access its `fullParamWriter: Writer[FP]`.
`resolved.generatorModules: Vector[ResolvedGeneratorModule[?]]` lists the generator instances declared directly in
this wrapper, in declaration order. Use `resolved.generatorModules.map(_.spec)` for their declarations.
Each declaration gives the instance path in `id`, the generator in `definition` and its protocol nodes in `nodes`.
Generators in the same wrapper can use different parameter types. Each instance pairs its own
`fullParam: FP` with its `GeneratorDefinition[FP]` for probe selection, parameter export and elaboration.
`writeJs(instance)` uses the definition's writer for the `fullParam` field of the instance record (@sec-export).
Several instances can use the same definition. Negotiation reports an error when distinct definitions in one
wrapper share a name.

A FIRRTL backend extends `CirctGenerator[FP]` and implements `instantiate`. It places a `firrtl.instance` or
`firrtl.instance_choice` in the wrapper and returns that operation. The wrapper reads the full paths of the
required layers from the instance's `layers` attribute (@sec-layers).
For each generated module the backend calls `definitions.define(name, owner, hardwareParameter) { ... }`
with the FIRRTL module name and the original generator object (@sec-module-identity).
`hardwareParameter` is the JSON describing the generated hardware. It can be derived from the fields of
`fullParam` that affect the circuit. Within each unit, the first instance runs the body and transfers the completed
MLIR module to the collector. Syntheke writes its bytecode file and releases the module before `define` returns.
Later instances with the same name, owner and hardware parameter reuse that file.

== Ports <sec-ports>

A generator module's hardware ports are the generator's own, and Syntheke expects exactly these:

- one per node, named after it: an output of the edge's interface for a bind source, an input for a target;
- one per public probe port, an output of its `Probe` type;
- one per observation, an input of the referenced data type.

These names are distinct within the module. The elaborator visits the instance's `spec.nodes` in declaration
order. It uses `ModuleNodeId(spec.id, node.name)` to find the node's edge in `resolved.edges` and reads its
`portType`. At placement the instance must have exactly the declared port names, directions and FIRRTL types.
For example, a field negotiated as `UInt(8)` requires `UInt<8>`. An unspecified width (`UInt`) or a
`const UInt<8>` on that field raises an `ElaborationException` identifying the instance, port, field path
and source location. Wires inside the generator can still use width inference.

== zaozi generators <sec-zaozi>

The top-level method `zaozi` adapts a `Generator[FP, ?, ?, ?]` to a `GeneratorDefinition[FP]`.
`val sinkDef = zaozi(SinkGen)` adapts one generator. For a vector of generators with the same full parameter
type `FP`, `generators.map(zaozi)` returns a `Vector[GeneratorDefinition[FP]]`.

Zaozi's `Generator` and `VerilogWrapper` take a contextual `Writer[FP]` at their definition.
The adapter uses this writer to export the configuration.
Zaozi uses `generator.moduleName(fp)` for the FIRRTL symbol and registers `generator.moduleParameter(fp)` as
the hardware parameter. By default this is the full parameter JSON. The default FIRRTL module name uses the
generator's simple class name with the trailing `$` removed, followed by `_` and the JSON value's hexadecimal
`hashCode`. Object field order has no effect, and array elements retain their order.
For example, `PLADecoder` supplies its name, minimized PLA and ordered output names and widths. Two truth tables
that simplify to those same values share a module. A wrapper passes `sinkDef` to `generator(sinkDef) { ... }`
for each instance.

#table(
  columns: (auto, 1fr),
  table.header([Part], [From the zaozi generator]),
  [Definition name], [The JVM binary class name from `generator.getClass.getName`, including the package
    and the trailing `$` for a Scala object.],
  [Public probe ports], [Its probe declaration for the full parameter; every field is an output reference.],
  [Observed ports], [The physical source ports listed by `ProbeIO`, in order of first occurrence.],
  [Instantiation], [The adapter selects the current unit's definitions with `Elaborate.withDefinitions`,
    private to `me.jiuyang`. In that scope, `generator.instantiate(fullParam)` registers the module definition
    before placing the instance through `createInstance`, a helper private to `zaozi.default`.
    Nested generators and Verilog wrappers register their definitions in the same unit.
    The returned instance carries the paths from `generator.layers(fullParam)`.],
)

Inside a Syntheke unit, Zaozi builds each new FIRRTL circuit in the caller's arena and MLIR context. The generator
appends its `firrtl.module` or `firrtl.extmodule` and declares its layers. The unit writes the bytecode before
the registration returns. Standalone Zaozi `Elaborate(generator, parameter)` builds independent modules on
workers with their own arenas and contexts and returns the files indexed by module name.

The Zaozi backend defines `ZaoziProbeContract[T]` as a `ProbeContract[Probe[T]]`.
For example, `val live = ZaoziProbeContract[TraceWord]()` identifies a group of probes that read `TraceWord`.
During negotiation, the adapter calls `generator.probe(fullParam)` once per generator instance and uses its
`DVInterface` to derive the public ports. `contract.from(generator)(select)` returns a
`ProbeSelector[generator.TPARAM]`. The callback receives the full parameter (`generator.TPARAM`) and that same
probe declaration (`generator.TPROBE`). Returning `Some(field)` publishes the field under the name registered by
`probe(name, selector)`. Returning `None` skips that publication for the instance. In a parent wrapper,
`instance.probes(contract)` returns a `Vector[Probe[T]]`. Each handle's `dataType` is the selected
field's hardware type, including its configured dimensions. Two contracts for the same `T` can select different fields.

An observer keeps its selected handles in its full parameter. For one source, `ProbeIO(p, p.source)`
declares its input. For a collection, `ProbeIO(p, p.sources*)` declares one input per distinct physical
port in order of first occurrence. `handle.read(io)` looks up the input on the supplied observer interface
and returns a read-only `Node[T]`. Its contextual parameters are `Arena` and `Context`.

A handle serializes as its physical port. Two contracts that publish the same port therefore give the same
probe parameter value. If the contract selects different hardware behavior, the wrapper passes that choice
as an explicit observer parameter. For example, an observer of a `TraceWord` bundle can forward the word or drive zero.

```scala
enum ReadMode derives ReadWriter:
  case Forward, Mute

case class ObserverP(sources: Vector[Probe[TraceWord]], mode: ReadMode) extends Parameter derives Writer
```

For a selected handle `source` and the contract `muted`, the wrapper computes
`val mode = if source.contract eq muted then ReadMode.Mute else ReadMode.Forward`
and passes `ObserverP(Vector(source), mode)`. The observer's `architecture` matches on `p.mode`.
Two such instances using different aliases of the port share a module in the same mode.
The two modes generate distinct modules in either declaration order.

== Elaboration <sec-elaboration>

`Elaborator.elaborate(roots)` takes negotiated roots and returns their link metadata as a `Vector[ujson.Obj]`.
Units are ordered by dependency depth, then by FIRRTL module name. A leaf has depth zero and a parent is
one level above its deepest child. Reordering roots or listing a reachable child as an additional root gives
the same manifest.
```scala
val units = Elaborator.elaborate(Seq(dutA.negotiate, dutB.negotiate))
```
The build sets `ZAOZI_OUTDIR` when launching the design JAR. Relative paths resolve against the working directory,
which is also the default when the variable is unset.
```sh
ZAOZI_OUTDIR=build/rtl java -jar design.jar
```
As in standalone Zaozi, each bytecode file atomically replaces its destination after its output stream closes.
After all units succeed, the JAR publishes the returned entries as a JSON array at `build/rtl/metadata.json`
using the same atomic replacement.
Each entry describes one *elaboration unit* (@fig-units).
Several top-level DUTs can share a frozen design. The shared design appears once, before every unit that uses it.

A unit's circuit contains:

- an extmodule for each instantiated design, with its root's planned ports;
- one root wrapper module with its planned ports, children and wires. A `Connect` emits `firrtl.attach` for
  analog leaves and `firrtl.connect` for digital signals. `DefineReference` emits `ref.define` and
  `ReadReference` emits `ref.resolve` followed by a connect.
- for every generator child, the instance its generator placed, with its ports checked;
- an extmodule declaring every module an instance references but the circuit does not define;
- the layers.

Before emitting any unit, `elaborate` initializes the FIRRTL name table with the module names and declaration sites
of all root and dependency wrappers. Within that call, each name belongs to one wrapper or to one generator with one
hardware parameter value. A conflicting definition fails immediately, including across roots. Each unit emits a generator
module once per name. If two units use it, each receives its own link input. A shared frozen wrapper has one unit
of its own and appears as an extmodule in each parent.

For a Zaozi `VerilogWrapper`, call `blackBox.instantiate(p)` to place an instance or `blackBox.dumpMlirbc(p)` to
emit its declaration alone. Both use the same registered `firrtl.extmodule` declaration in the unit.
The native Verilog wrapper uses its named Verilog parameters in name order for both the default module name
and the FIRRTL parameter declaration.
The build supplies the Verilog implementation to the simulator or synthesis tool.

In each entry, `circuit` names the root wrapper and its output subdirectory.
The `files` array contains file names relative to that subdirectory. It lists the root circuit first, followed
by the other files sorted by file name. For example, roots `SocA` and `SocB` that both list
`Core.mlirbc` use `build/rtl/SocA/Core.mlirbc` and `build/rtl/SocB/Core.mlirbc`, respectively.
The `dependencies` array lists the distinct module names of directly instantiated designs in name order.
Each has its own manifest entry.
The build passes the listed paths to `firld --base-circuit <circuit> --no-mangle`. The linker resolves modules defined
in those files and leaves instantiated designs external. The build lowers the linked circuit with `firtool`
into one Verilog file per module. A probe crossing into an instantiated design is a FIRRTL reference
to its port; firtool exports it as a `ref_*.sv` header that the enclosing unit includes.

#fig([Elaborating roots `A` and `B` returns units `S`, `A`, `B`, in that order. Both roots list `"S"` as a
  direct dependency. Linking `A` uses the files in its column and leaves `S` external.])[
  #units
] <fig-units>

== When code runs <sec-when>

#table(
  columns: (2.4fr, 1fr, 1.3fr, 1.5fr),
  table.header([Code], [Written], [Runs], [Reads]),
  [`design.negotiate`], [caller], [build and negotiation until cached], [the design description],
  [`wrapper` body, `generator`], [build], [build], [user parameters, frozen designs],
  [`properties.declare`], [wrapper body], [build, at the root], [the property value and its referenced domains],
  [`inward`, `outward`, `<--`, `.boundary`], [build], [—], [protocols, ports, boundary parameters],
  [`fixed(value)`], [build], [—], [value known at build],
  [`derive(sources)(f)`], [build], [negotiation], [the sources' parameters],
  [`parameters(f)`], [build], [negotiation], [the module's `EdgeView`],
  [`probe(name, selector)`], [build], [negotiation], [full parameter, probe declaration],
  [`tile.instantiate(bindings*)`], [parent body], [parent build], [frozen boundaries, domain bindings],
  [`ports`, `edge(select)`, `probes(contract)`], [caller], [when read], [a frozen result],
  [`Protocol.negotiate`, `portType`], [protocol], [negotiation], [`Down` and `Up`; `Edge`],
  [`Protocol.mapDomains`], [protocol], [negotiation and placement], [`Down`, `Up`, `Edge`],
  [`DomainKind.mapDomains`], [domain kind], [reference discovery and placement], [domain properties],
  [`Writer[Properties]`], [property type], [domain export], [bound domain properties],
  [`probeDeclaration`, `observedPorts`], [generator definition], [negotiation], [full parameter],
  [`generator.moduleName`], [Zaozi generator], [elaboration], [full parameter],
  [`CirctGenerator.instantiate`], [backend], [elaboration], [full parameter],
  [`firld`, `firtool`], [—], [build system], [mlirbc and metadata],
)
