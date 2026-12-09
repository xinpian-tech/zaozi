= Tooling <ch-tooling>

Every intermediate and final result of negotiation is data, so it can be exported and read by other tools. The
design source remains the single source of truth; architecture documents are generated from it.

== Export <sec-export>

Each independently negotiated wrapper has its own read-only `DesignSpec`, exposing `root`, `binds`, `domains`, and
`childNames`. Its `root` is a `WrapperModuleSpec`: matching `spec.root` with `case WrapperModuleSpec(moduleName, loc)`
gives the hardware module name and declaration location. For a negotiated generator instance with parameter type `FP`,
`instance.spec` is a read-only `GeneratorModuleSpec[FP]` whose `nodes` are read-only `NodeSpec` values.
`spec.root.id` returns `ModuleId.root`, the empty path within this design. The parent topology records
the path of each child instance.
`upickle.default.writeJs(resolved.spec)` exports the current wrapper’s topology as JSON.
`Export` provides the two remaining JSON exports, `Export.domains` and `Export.plan`, both taking `ResolvedDesign[?]`.
All four ID types (`ModuleId`, `ModuleNodeId`, `DomainId` and `BindId`) provide `upickle.default.ReadWriter`.
`ModuleId` encodes as an array of instance names, with `[]` for the root.
A `ModuleNodeId` stores that array in `module` and the port or probe name in `name`. For example,
the DMA command endpoint `ip#cmd` is `{"module":["ip"],"name":"cmd"}` both in a bind target and in
`writeJs(edge.bind.target)`. Probe plans and Zaozi observer parameters use the same representation for
physical sources. `BindId` encodes its `source` and `target` node IDs, and `DomainId` encodes its `module` path and
`name`. A `DomainRef` and its subtypes
use the same encoding as `DomainId`. For `val dmaSupply = PowerIsland.input`, `writeJs(dmaSupply)` produces
`{"module":[],"name":"dmaSupply"}`. The DMA command edge's `up.facts.supply` and the corresponding
input in the wrapper's domain table carry this ID. `writeJs(resolved.domainInputs)` writes the input IDs
in first-use order.
The four ID types use `toString` for diagnostics and string interpolation. For example, `println(dmaSupply.id)`
prints `<root>@dmaSupply`. For the DMA connection from `host` to `dev`, `println(edge.bind.id)` prints
`bind host#irq -> dev#cmd`. Source locations give a file and a line.

#table(
  columns: (auto, 1fr),
  table.header([Export], [Contents]),
  [`writeJs(spec)`], [`modules` starts with the root wrapper at `id = []`, with its `moduleName` and `children`.
    The `children` array contains the direct instance names from `spec.childNames`, with local generators first
    and child wrappers second, in declaration order within each group. Each module entry has an `id`, `kind` and
    source location `loc`. Generator entries give each node’s direction and the nodes its rule reads. Boundary
    entries identify their `target`. For a child wrapper, `loc` points to its `instantiate` call in the parent.
    For the root’s exterior, `loc` points to the wrapper declaration.
    `binds` lists connections declared in this wrapper. Each entry has an `id` with
    `source` and `target` endpoints and a source location `loc`. `domains` lists declarations and their references.],
  [`domains`], [The `domains` array lists declarations and their references. A declaration includes `properties`
    once its references are bound. The example clock exports `{"frequencyHz":100}` for 100 Hz. A reset released by
    the root clock named `clk` exports `{"releaseClock":{"module":[],"name":"clk"}}`. Each entry in
    `inputs` gives the `id`, `kind` and `loc` of a domain input supplied by the parent. Each entry of
    `pendingConnections` names its bind, the pending `checks`, the domains referenced by the connection and its
    source location.],
  [`writeJs(edge)`], [One object with the bind's `id`, the protocol values `down`, `up` and `edge`,
    and the negotiated `portType`. An `Endpoint` contains `params` and `facts`. The facts of an open exterior are JSON `null`.],
  [`writeJs(resolved.edges)`], [A JSON array of these objects in bind declaration order.],
  [`plan`], [`publishedProbes` lists each logical probe the wrapper publishes, with its `id`, physical `source`
    port and `reference` type. Probes that share a source have separate entries.
    `probeInputsByObserver` lists instances with nonempty `observedPorts`, sorted by instance path.
    Each path maps to the distinct inputs in order of first use. Each input gives the `source`, the observer's
    input `portName` and the source's `reference` type. For both published probes and observer inputs,
    `reference.layer` gives the full path as an array such as `["Debug", "Trace"]`.
    `ports` and `wires` belong to this wrapper. Each port has a `name`, `direction`, `portType` and source location `loc`.
    Each wire has `from` and `to` endpoints, a `kind` (`Connect`, `DefineReference` or `ReadReference`) and a
    source location `loc`. Each endpoint gives its `port` and, for a child port, its `instance`.],
  [`writeJs(module)`], [One negotiated generator instance. `instancePath` is an array of instance names
    relative to its wrapper. The topology and parameter records both use `generator` for the definition name,
    such as `me.jiuyang.syntheke.examples.dma.DmaIrqGen$` for the Zaozi DMA. `fullParam` holds the negotiated configuration.
    `writeJs(resolved.generatorModules)` writes the local instances in declaration order.
    Except for observers, `fullParam` can be used to elaborate the IP standalone (@sec-generator-contract).],
)

== Order <sec-order-export>

The same design yields byte-identical exports on every run. Each unit lists its root, then its generators in declaration order and the modules standing for its boundaries. Binds, edges and domains are in declaration order, a node's reads in their declared order.
Domain inputs follow first use in domain properties, then local edges, then child instances. For each instance,
the parent visits the bound domains in the child's negotiated `domainInputs` order.
Pending connections follow local bind order, then instance order. Bundle fields keep their protocol order. A
wrapper emits its ports sorted by name. It places local generators first and child wrappers second, sorting
each group by instance name. It emits connections to its own ports in port-name order, then connections to
child ports in instance-name and port-name order. FIRRTL layer declarations and map keys are sorted by name.
Source locations are the absolute paths sourcecode captured at compile time; they
serve diagnostics, and identities never depend on them.
