#import "../lib.typ": *
#import "../figures/planning.typ": planning

= Connections across the hierarchy <ch-hierarchy>

A wrapper connects its direct children and exposes its own boundaries. Its settled edges determine the types of
the public ports and wires that Syntheke emits. Each child wrapper supplies the ports from its own negotiation.

== Planning <sec-planning>

A bind between two children is a wire in their parent. A bind to the wrapper’s own boundary also creates a root
port. To connect generators in distinct wrappers, each wrapper exposes its generator through a boundary, and the
parent binds the two instances (@fig-planning).

Both ports use `edge.portType`, with an output on the source side and an input on the target side.
A connection carries the whole bundle. A negotiated wrapper exposes its hardware ports in `resolved.portPlans`.
The Scala type of `PortPlan.portType` is `ProtocolInterface`. A data port shares the edge's bundle, and a
published probe port uses the source's `ProtocolInterface.Probe`. To inspect connections inside the wrapper
and their source locations, read `Export.plan(resolved)("wires")` (@sec-export).

#fig([Three wrappers negotiate separately. Each child exposes its generator on a public boundary. Parent `w` connects the children’s frozen ports (thick wire).])[
  #planning
] <fig-planning>

== Design boundaries <sec-boundary-ports>

The root's ports come only from its boundaries and from published probes. A bind to the design's own boundary
module is planned from the direct child to a root port named after the boundary; the
boundary module itself is not hardware.

An instance of a frozen design is a leaf. A bind to one of its boundary nodes ends at the instance's root port of
the same name. Nothing inside the instance is planned: its own design planned it, and its circuit is elaborated
separately (@ch-hardware).

== Port names <sec-port-names>

`PortPlan.name` gives the hardware port name as a `String`. Exported wire endpoints use the same hardware names.
Generator ports and boundary ports use their declared names. The planner reports duplicate port names within a module.

A published probe name starts with `inst` and the instance name for each step from the wrapper to the generator.
It ends with `probe`, the generator's physical port name and `out`. Each segment is escaped (`$` as `$$`,
`_` as `$u`, `-` as `$m`) and the segments are joined with `_`. For example, `child.emitter#trace` becomes
`inst_child_inst_emitter_probe_trace_out`. An observer uses the name relative to its own wrapper for its input.

== Wrappers <sec-wrappers>

A wrapper's hardware is all generated: its planned ports, an instance per child, the wires planned in it, and the
FIRRTL layers it needs (@sec-layers). Its module name is given explicitly by `wrapper(moduleName)`. Each wrapper is
the root of its elaboration unit. One call to `Elaborator.elaborate` reserves the module names of all reachable
wrappers before running any generator. A second wrapper or a generator claiming one of these names raises an
`ElaborationException` identifying both definitions.

== Module identity <sec-module-identity>

The backend registers each module under the FIRRTL name used by its instances. A Zaozi instance uses
`generator.moduleName(fullParam)` both in a Syntheke wrapper and inside another Zaozi generator.
For example, if both placements use the same generator, the name `Core` and equal hardware parameter JSON,
their unit emits one `Core.mlirbc`. A different generator or a different hardware parameter claiming `Core`
anywhere in the same call to `elaborate` raises an `ElaborationException`.
