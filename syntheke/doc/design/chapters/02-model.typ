#import "../lib.typ": *
#import "../figures/structures.typ": structures, structures-legend
#import "../figures/lifecycle.typ": lifecycle

= Concept model <ch-model>

To negotiate as a separate stage, the design must be explicit data, fixed before negotiation starts. This chapter
defines what that data is.

== Three structures <sec-structures>

A Syntheke design is described by three structures (@fig-structures):

- The *hierarchy tree*: modules and which module instantiates which. It records ownership, namespaces and physical
  module boundaries, and becomes the module hierarchy of the generated hardware down to the generator modules; what
  is inside a generator module is up to its generator. Interconnects with an RTL implementation are modules in this
  tree like any other.
- The *connection structure*: generator modules declare named inward and outward *nodes*, each a protocol port of
  the module; a *bind* joins an outward node to an inward node; and the parameter rules of a module's nodes read
  other nodes of the same module, which are its *internal dependencies*.
- The *domain structure*: the domains named by protocol parameters and their definitions. A reset can name the clock
  on which it is released, and several endpoints can refer to the same power island.

Each wrapper owns a negotiation graph. A bind in that graph can join local generator nodes and the published
boundaries of direct child wrappers. Connecting across several wrappers uses a public boundary at each level (@ch-hierarchy).

#fig([The three structures of one design. Boxes are the hierarchy tree; circles are nodes, filled with the clock
  domain their parameter names; green arrows are binds; dotted arrows are the internal
  dependencies of `x`. The domains are declared at the root, and `slow` names `clk` in its definition.])[
  #structures
  #structures-legend
] <fig-structures>

== Modules <sec-modules>

Every module is built from a *user parameter*: values its builder chooses before anything else is known.
Everything the module declares may depend on it. There are two kinds:

- A *wrapper module*, `wrapper(moduleName) { ... }`, owns a negotiation graph. It declares generator children and
  instantiates independently negotiated wrappers. Syntheke emits its instances, boundary ports and connecting wires.
- A *generator module*, `generator(definition) { ... }`, has no children and stands for one generator, which produces all of
  its hardware. It declares nodes, their parameter rules, probes, and the function
  that computes its full parameter `FP`.

A wrapper body supplies `WrapperScope` to helpers that instantiate children or connect ports. A generator
body supplies `GeneratorScope[FP]` to helpers that declare nodes or compute its full parameter. In the DMA
example, `wirePorts` takes `(using GeneratorScope[DmaParam])`. Each `generator(wireDef) { wirePorts }` call
declares the ports on that generator instance.

== Nodes and binds <sec-nodes>

`inward(p)` and `outward(p)` declare nodes of protocol `p` and return `p.InwardDraft` and `p.OutwardDraft`
respectively (@ch-protocol). The enclosing wrapper connects two
endpoints of the same protocol object with `target <-- source`. The target has type `InwardPort[P] | InwardBoundary[P]`
and the source has type `OutwardPort[P] | OutwardBoundary[P]`. Each side can independently use a local generator's
port or a public boundary of a direct child instance. The child negotiates that boundary before the parent connects it.

The source sends `Down` to the target, and the target sends `Up` back. Either value can carry facts about its
endpoint and requirements on its peer. Each node participates in exactly one bind in its wrapper's graph.

Each draft takes exactly one parameter rule. Both forms return a port of the corresponding type, `p.Inward` or `p.Outward`.

- `node.fixed(value)`: a constant.
- `node.derive(sources)(f)`: a function of opposite nodes of the same module, given as a node or as sequences and
  tuples of nodes. An outward node computes its `Down` from inward nodes' `Down`; an inward node computes its `Up`
  from outward nodes' `Up`. The wrong direction is a compile error.

The sources of `derive` define both the values its function can read and the module's internal dependencies.
During the build, Syntheke checks each source draft or port against the target's generator instance before
recording its node ID. A handle from another instance with the same local path raises a build error.
A rule may read nodes of any protocol. Ports
that affect each other's parameters are modeled as named nodes whose rules read each other. Binds and internal
dependencies together form the *parameter dependency graph*, which must be acyclic (@ch-negotiation). The graph,
not the source, decides when a rule runs, so rules must have no side effects.

== Domains <sec-domains>

A design library supplies the category name to `DomainKind(name)` and defines its own `Properties` type extending that kind's
`DomainProperties`. A case class gives names to individual fields. An enum gives names to alternatives.
Each concrete kind uses the `upickle.default.Writer` of its property type. The type can derive a writer
or define one in its companion for a custom JSON representation (@sec-export).
Inside a wrapper, calling `properties.declare` on a property value creates a domain named after its `val`.
Each call creates a fresh domain identity, even when it uses the same property value. The kind's `Properties` type is
also the type read through `ref.properties`. For example, the property case class and its kind can
be companions.

```scala
import upickle.default.Writer

final case class Security(level: Int) extends Security.DomainProperties derives Writer
object Security extends DomainKind("security"):
  type Properties = Security
```

The wrapper can then write `val zone = Security(level = 2).declare`, giving `zone` the type
`DomainRef[Security.type]`. Its domain entry has `kind = "security"`, `id.name = "zone"` and
`properties = {"level":2}`. A property field can itself be a domain
reference. For example, a reset can name its release clock. Such kinds override `mapDomains` to substitute those references.

A reusable IP declares a parent-supplied input with `val dmaSupply = PowerIsland.input`. Domain inputs
and declared domains of kind `K` can both be used as `DomainRef[K]`. An instance supplies each input
once, for example `dmaSupply.bind(peripheral)` (@sec-instance-domains).
A reference's `properties` returns `Some` once the domain and its dependencies have been bound.
Each declaration has its own identity, so two bound references `a` and `b` denote the same domain when `a == b`.

The protocol's ordinary `Down` and `Up` fields associate an endpoint with its domains. A parameter may mention
several clocks, carry an isolation guarantee, or ask its peer for a powered receiver. `fixed` supplies such
values and `derive` propagates or transforms them. A physical clock or reset connection still requires a bind.

== Designs <sec-designs>

`val top = wrapper(moduleName) { ... }` returns a `Wrapper[A]` whose body describes the module and returns
boundaries of type `A`.
A description can be declared inside a parent or outside it. To place it, use
`val child = childWrapper.negotiate.instantiate()` in the parent body.
Calling `top.negotiate` on the root wrapper runs its body and negotiates its connections. The resulting `ResolvedDesign[A]`
exposes the boundaries as `ports: A` and the probes selected by each contract through `probes(contract)` (@ch-frozen).
Each `Wrapper[A]` instance caches its successful result. Concurrent callers share the same attempt.
If the attempt fails, a later call can retry.

`ResolvedDesign[A]` uses reference equality. Elaborating several DUTs that share this result emits one unit
for the wrapper. Independently negotiated wrappers must have distinct module names within the same elaboration.

== Building <sec-build>

By default, `sourcecode.Name` supplies the nearest enclosing Scala definition's name at the declaration call site.
`val tx = generator(sinkDef) { ... }` names the instance `tx`. With `def rx() = generator(sinkDef) { ... }`,
`val alias = rx()` creates an instance named `rx`. A loop can give each instance an explicit name with
`generator(sinkDef)(using name = s"lane$i") { ... }`. Inside that body, `val cmd = inward(Bus)` declares
`lane0#cmd` when `i` is zero. To name an individual port, write `inward(Bus)(using name = s"cmd$i")`.
Names match `[A-Za-z_][A-Za-z0-9_]*`. A `ModuleId` is the path of instance names from the root.
A `ModuleNodeId` pairs a module ID with a node name, a `BindId` identifies the source and target nodes, and
a `DomainId` pairs a module ID with a domain name. Every declaration records its source location for diagnostics.

Ordinary Scala functions can group declarations in the enclosing scope. In `val sink = generator(sinkDef) { ... }`,
`sinkDef: GeneratorDefinition[FP]` selects the hardware generator even when several generators share the same
full parameter type. Scala infers `FP` from `sinkDef` and uses it to type-check the rule passed to `parameters`.
The body's result becomes `sink`, often a node or a group of nodes that the wrapper can connect.

== Lifecycle <sec-lifecycle>

Every value in a design becomes known at one point in time, and every piece of user code is written at one point
and runs at one point. Syntheke keeps three times apart (@fig-lifecycle): *build* decides what exists, *negotiation* decides what the
parameters are, *elaboration* decides what the hardware is. Code at one time never reads a value of a later time.
That is what lets each stage run, and be checked, on its own.

+ *Before the build.* User parameters, protocol objects, domain kinds and generator definitions are ordinary Scala
  values, written by the designer and by libraries.

+ *Build.* When `design.negotiate` starts a new attempt, the wrapper body runs, including each generator declaration as it is reached. Bodies declare what exists: modules, concrete domains, nodes and their parameter rules,
  binds, boundaries (@ch-frozen) and probes (@ch-verification). A body also *writes* rules it cannot run yet, because their inputs do not exist: the
  value of `fixed` is known, but a `derive` function waits for the parameters of the nodes it reads, `parameters`
  waits for the module's edges, and a probe selector waits for the full parameter. Since what exists depends only on
  values already known, the structure is complete before any parameter is computed. When the body returns, the
  `DesignSpec` is fixed and the scopes of its bodies are closed.

+ *Frozen designs, inside the build.* A parent can capture `val tile = tileDesign.negotiate` before building,
  or call it inside its own body. Once the call returns, the parent can read `tile.ports`, `tile.edge(_.mem)`
  and `tile.probes(contract)`, and use `tile.instantiate()` to place the child (@ch-frozen).
  Placement substitutes its typed domain arguments in the frozen contract. A cycle of nested `negotiate` calls reports the designs involved.

+ *Negotiation.* Right after its build, the design is negotiated (@ch-negotiation), and the written rules run in the
  order the dependency graph decides: `derive` functions while `Down` and `Up` propagate, `negotiate` and `portType`
  per bind, then `parameters` on the module's `EdgeView`. With the full parameter, Syntheke calls `probeDeclaration`,
  runs the probe selectors, and calls `observedPorts` to plan the observer inputs (@ch-verification).
  A rule reads only what it is given and what was known when it was written. The result is the frozen `ResolvedDesign[A]`.

+ *Elaboration.* `Elaborator.elaborate` runs the generators (@ch-hardware). Only now does a generator's own code run,
  and it receives nothing but its full parameter. That is why the full parameter must determine a generator's whole
  module, and why the same parameter, written as JSON, elaborates the IP alone (@sec-generator-contract).
  Elaboration writes each unit's bytecode under `ZAOZI_OUTDIR`. It returns the link metadata for all units
  and writes the same entries to `metadata.json` in that directory.

+ *Linking and lowering.* The build system uses the metadata to link each unit with `firld` and lower it with `firtool`.

#fig([Code against time. A hollow mark is where code is written, a filled mark where it runs. Here the parent calls
  `D.negotiate` during its build. Grey marks the child's build and blue marks its negotiation. Diamonds are what each
  stage leaves.])[
  #lifecycle
] <fig-lifecycle>

