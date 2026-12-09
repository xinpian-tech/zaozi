#import "../lib.typ": *
#import "../figures/probes.typ": probes

= Observation for verification <ch-verification>

Verification reads signals inside the design. Wiring them out by hand breaks encapsulation and breaks again with every topology
change; naming them by hierarchical path strings is fragile. Syntheke splits observation into three parts: which
references a generator publishes, what kind of probe each reference is, and who reads them. Signals leave as FIRRTL
probes, read-only references, and Syntheke plans their ports and wires through the hierarchy. Probes do not travel
through binds and decide no parameter. Each probe port has a FIRRTL layer, so release builds can remove the
verification logic.

A standalone IP proof may assume the abstract domain contract of its wrapper. Reusing the proof requires the
same hardware and verification configuration, with the proof's assumptions satisfied in each placement.
For example, a proof assuming defined command inputs applies to a source that stays powered or one that
clamps those inputs while off. Each SoC checks its actual endpoint guarantees and domain bindings.
`Export.domains` reports the pending connections and their check messages. A verification tool owns its proof cache.

== Publishing <sec-publishing>

A generator declares its *public probe ports* from its full parameter. Each port is a named output.
Its type, `ProtocolInterface.Probe(inner, layer)`, takes a passive `ProtocolInterface.BaseType` and a non-empty FIRRTL
layer path `Vector[String]`. All bundle fields in the referenced data, including nested fields, must be aligned.
During negotiation, Syntheke calls `GeneratorDefinition.probeDeclaration(fullParam)` once per generator instance.
The default is `ProbeDeclaration(Vector.empty)`. Before selecting probes, Syntheke reports all illegal port names
(including empty names), duplicate names, and conflicts with node names. Each diagnostic identifies the instance
and its declaration site. A backend can declare a `trace` port using the configured width.

```scala
override def probeDeclaration(width: Int): ProbeDeclaration =
  val debug = Vector("Debug")
  val trace = ProtocolInterface.Probe(ProtocolInterface.UInt(width), debug)
  ProbeDeclaration(Vector(ProbePort("trace", trace)))
```

A *probe contract* identifies the probes a consumer wants. The core library's `ProbeContract()` selects
ports by name. This example publishes a generator's public port named `trace` under the logical name `signal`.

```scala
val trace = ProbeContract()
val selectTrace = trace.from((_, _) => Right(Some("trace")))
// In the generator body
probe("signal", selectTrace)
```

`probe(name, selector)` registers a logical probe on the generator. During negotiation, the selector
receives the instance's full parameter and its public probe port declaration. `ProbeSelector` is contravariant in the
full parameter type. Here `selectTrace` ignores the parameter, so generators with different parameter types can share it
if they declare a port named `trace`. When inlining this callback into `probe`, supply the parameter type with
`trace.from[Int]` for the width example above.

A core selector returns `Right(Some(portName))` to publish a port, `Right(None)` to omit the probe for this
configuration, or `Left(message)` to fail negotiation.
`ResolvedGeneratorModule.probePorts` lists all physical probe ports declared for this configuration.

== Published probes <sec-catalog>

Given `val device = design.negotiate`, `device.probes(trace)` returns a `Vector[ResolvedProbe]` for the core contract
above. It matches the exact contract object and returns an empty vector when no published probe matches.
Each handle carries its logical `id`, its `contract` and its physical `port` with the reference type.
Given handles from several contracts, `sources.filter(p => p.contract eq trace)` selects those published under `trace`.
Local probes appear in declaration order, followed by the probes explicitly forwarded with `probe.boundary` in
forwarding order. Distinct declarations for the same physical port retain their own handles.
On a placed child, `instance.probes(trace)` returns handles with the instance path prefixed to both the logical and
physical IDs. Their hardware types are preserved.
A zaozi contract returns handles the observer can read directly (@sec-zaozi).

== Observers <sec-observers>

A generator that reads probes is an *observer*. It is an ordinary generator module of the enclosing design that takes
the probes it queried as user parameters and records them in its full parameter.
`GeneratorDefinition.observedPorts(fullParam)` returns the physical source ports as a `Vector[ResolvedPublicPort]`.
The default is `Vector.empty`. After probe selection, negotiation calls this method once per local generator
instance and stores the distinct ports in `ResolvedGeneratorModule.observedPorts` in order of first occurrence.
The planner connects one input for each of these ports.
Each input has the referenced data type and is named after the probe's port at the root (@sec-port-names).
Every observed probe must be published by a generator of the design or by an instance, and an input's name must not
be the name of one of the observer's nodes or public probe ports. An observer's full parameter identifies its
physical inputs and any operating mode that changes how the circuit uses them (@sec-zaozi).

== Routing <sec-probe-routing>

Probes reuse the planning of @ch-hierarchy along two kinds of path (@fig-probes):

- *Publication.* The wrapper publishes a reference from a generator or a child wrapper on a root port using `ref.define`.
  An enclosing wrapper can publish that reference again with `probe.boundary`.
- *Observation.* The observer’s wrapper reads a direct child’s reference with `ref.resolve` and connects the resulting data to the observer input.

Both paths run only through wrappers and change no generator's ports. A design has no collector of its own: its own selected probes and the instance probes it explicitly forwards reach the root.

#fig([Child wrapper `m` publishes its generator’s reference. The parent reads it at the instance’s public port, forwards it to its own boundary, and feeds its value to observer `o`.])[
  #probes
] <fig-probes>

== Layers <sec-layers>

Each resolved probe carries its full layer path in `probe.port.reference.layer`. During elaboration, a wrapper
combines the paths of its published probes with the `layers` attributes of its direct FIRRTL instances. These
include generator instances and child wrapper instances. The wrapper enables the resulting leaf paths and passes
them to its parent. A child can require a layer even when it publishes no probe.
The generated FIRRTL declares each path once, with parents before their children and siblings in name order.
For example, `Debug/Checks` and `Debug/Trace` share one `Debug` declaration, while `A/Trace` and `B/Trace` each
belong to their own parent. When a build disables a layer, FIRRTL's compiler removes the logic in it.

Syntheke does not insert monitors automatically. A monitor is assembled from the three parts above: the
generator's public probe ports are what can be seen, an observer in the enclosing design is the checker, and layers
make it removable. An edge whose
generators publish no probes cannot be observed.
