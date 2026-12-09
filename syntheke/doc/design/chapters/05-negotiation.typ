#import "../lib.typ": *
#import "../figures/propagation.typ": propagation

= Negotiation <ch-negotiation>

`design.negotiate` returns a `ResolvedDesign[A]`. After the body returns, Syntheke checks the connection graph and propagates
parameters in both directions. Each protocol settles its edges and checks their domains. Syntheke verifies frozen boundaries, then
computes generator parameters.

== Steps <sec-steps>

+ *Design boundaries.* Everything the body hands out is a boundary of the design (@ch-frozen).
+ *Structure.* Generator definitions have distinct names. The wrapper owns both ends of each bind and they use the same protocol object; every outward
  node is the source of exactly one bind and every inward node the target of exactly one.
+ *Order.* The dependency graph is sorted (@sec-order).
+ *Propagation.* `Down` in that order, `Up` in reverse (@sec-propagation).
+ *Settling.* Each bind runs its protocol's `negotiate`, which checks the available facts and returns the
  edge. The protocol's `portType` supplies its data bundle. A pending check retains its message and the connection's
  operands in `pendingConnections`. Each placement runs the same protocol on the actual boundary connection
  and on private pending connections with substituted domains. Completed private connections need no replay.
+ *Frozen contracts.* Each instance keeps its structural parameters, negotiated edge and interface.
  A fully specified boundary also keeps the frozen endpoint facts. `Endpoint.open` stands for the outside
  of a public boundary (@ch-frozen).
+ *Domain inputs.* The design records the typed inputs it uses and validates the ownership of its domain
  references. A failed protocol check reports the bind, its two parameters and its source location.
+ *Full parameters.* Each generator's `parameters(edge => ...)` rule reads its own ports with `edge(port)`.
  Syntheke checks that the build registered this port object under the current generator, then reads the
  `port.protocol.Edge` value by node ID from the wrapper's shared edge index. It uses the resulting `FP` to resolve
  public probes and observations (@ch-verification). The negotiated design records the complete connections in `ResolvedDesign.edges`.
+ *Planning.* Each wrapper plans its ports and wires (@ch-hierarchy). For each data connection, the
  planner takes the endpoints from `edge.bind` and the hardware bundle from `edge.portType`.

== Order <sec-order>

The `Down` graph has an edge from each bind's source to its target, and from each inward node to each outward node
that reads it; an inward node that reads outward nodes adds an edge from itself to them, since its `Up` is computed
from theirs on the way back. The `Up` graph is the reverse. Kahn's algorithm takes the first ready node in the
module order shown in the exported topology (@sec-export), using declaration order within each module. This also
determines which error appears first. A cycle is reported with every node on it and its source location.

== Propagation <sec-propagation>

Propagation is two passes over that order (@fig-propagation). In order, each outward node evaluates its rule on the `Down` of the inward nodes it reads, all of which have already
arrived, and its `Down` passes along its bind to the target. In reverse order, each inward node evaluates its rule on
the `Up` of the outward nodes it reads, and its `Up` passes back to the source. Fixed nodes give their constant.
Each pass reads values propagated in its own direction. When a `derive` rule returns `Left(message)`,
negotiation stops and reports the reason, the node and direction,
the inputs in rule order, and the node's source location.

#fig([The graph of @fig-structures in both passes; numbers are the order. `Down` (top) is computed in order: `d5`, the `Down` of `x.out0`, from what arrived at `x.in0` and `x.in1`. `Up` (bottom) is computed in reverse: `u3` and `u4` from what `c.in` sent back. Dotted: internal dependencies.])[
  #propagation
] <fig-propagation>

== Records <sec-records>

#table(
  columns: (auto, 1fr),
  table.header([Record], [Contents]),
  [`ResolvedEdge[P]`], [One record per bind, in declaration order. Its `bind: BindDecl` identifies the
    endpoints through `bind.id` and the declaration site through `bind.loc`. Its `protocol` has type `P`, and
    `down`, `up` and `value` have types `protocol.Down`, `protocol.Up` and `protocol.Edge`.
    `portType` holds the hardware bundle.],
  [`ResolvedGeneratorModule[FP]`], [One record per local generator instance, in declaration order. Its
    `spec: GeneratorModuleSpec[FP]` holds the instance path in `spec.id` and the generator in
    `spec.definition: GeneratorDefinition[FP]`. `fullParam: FP` holds the result of the instance's
    parameter rule. `probePorts: Vector[ProbePort]` lists every physical probe output
    declared for that value, in declaration order. `observedPorts` lists the physical probe ports this instance
    reads, in order of first use.],
  [`PendingConnection`], [A read-only record for an unresolved connection, exposing `bind: BindDecl` and
    `checks: Vector[String]`. A private pending connection keeps its operands; placement prefixes its endpoints with
    the instance path, while `bind.loc` still points to the original declaration.],
  [`ResolvedDesign[A]`], [Exposes the boundaries (`ports: A`), `spec: DesignSpec`, `edges`, `domainInputs`,
    `pendingConnections`, `generatorModules`, `portPlans`, `edge(select)`, and `probes(contract)`. Internal wires are
    exported through `Export.plan`, and instantiated frozen designs are elaborated automatically by
    `Elaborator.elaborate`.],
)

== Errors <sec-errors>

User errors are `NegotiationException`s. A failing `check` ends negotiation of its bind. Independent
bind failures are reported together with their parameter values and source locations. The diagnostic
writes `Down` and `Up` with their parameter types' writers, as in the edge export (@sec-export). The callbacks for
`derive`, `parameters`, and the core `ProbeContract.from` return `Either[String, A]`. A `Left(message)`
supplies the reason for the error. Syntheke adds the failing declaration's path and source location.
Exceptions thrown by user code propagate to the caller.

Build errors include duplicate names, a draft sealed twice, a missing parameter rule, a reference to another
module's node, or a boundary declared outside the wrapper. Placing a child checks its required domain arguments
(@ch-frozen). Negotiation checks concrete domain ownership and evaluates the conditions on the resulting binds.
