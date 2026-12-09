#import "../lib.typ": *
#import "../figures/frozen.typ": frozen

= Frozen designs <ch-frozen>

A subsystem is often shared by several enclosing designs. If each of them negotiated it again, its interface
would drift with its surroundings. So a design is negotiated on its own, once, and what it offers outside
is frozen: an enclosing design can only accept it.

== Boundaries <sec-boundaries>

To negotiate alone, a design states what it assumes about the outside. At the root,
`port.boundary(externalParams)` makes a generator's port a *boundary*: for an inward port,
`externalParams` is the `Down` the outside offers and the result an `InwardBoundary`; for an outward port, it is the
`Up` the outside asks for and the result an `OutwardBoundary`. Syntheke
puts a *boundary module* under the root whose constant nodes stand for the outside and binds them to the ports, so
the design negotiates like any other, and each boundary becomes a port of the root.

A fully specified external parameter fixes the complete pair of directional values. For protocols using
`Endpoint[P, F]`, `port.boundary(Endpoint.open(params))` fixes the exterior structural parameters and leaves
the exterior facts to the connected peer. Both forms fix the inside parameter, the settled `Edge` and the
hardware interface. The contract records local domain roles and outstanding requirements, including private binds.

A wrapper returns its public data boundaries in a value of type `A`. Scala derives `BoundaryShape[A]` for
a single inward or outward boundary, `EmptyTuple`, and tuples, vectors or case classes built from these shapes.
`Unit` is intentionally omitted, so a wrapper that declares boundaries cannot drop its return value silently;
a wrapper with no data boundaries returns `EmptyTuple`.
A generic helper uses `[A: BoundaryShape]` when it builds a `Wrapper[A]` with `wrapper` or forwards a value of
type `A` with `.boundary`.

== Instances <sec-instances>

Given `val tile = tileDesign.negotiate`, a parent places it with `val instance = tile.instantiate()` when the
tile has no domain inputs. For a tile with domain inputs, pass their bindings to the same call (@sec-instance-domains).
The instance is a boundary module whose constant nodes carry the frozen edges (@fig-frozen). A frozen outward boundary
becomes a node offering its frozen `Down`; a frozen inward boundary becomes a node asking for its frozen `Up`. The enclosing design binds these nodes
(`node <-- instance.ports.out`, `instance.ports.in <-- node`, or one instance to another) and negotiates. Afterwards,
the parent compares each boundary with its frozen contract after substituting that instance's domains. Its interface and negotiated hardware parameters must match.

`tile.ports` returns its typed boundaries. `tile.probes(contract)` returns the probes it publishes under that contract.
For a `mem` boundary of protocol `Bus`, both `tile.ports.mem.protocol` and `instance.ports.mem.protocol` have type
`Bus.type`. Printing the boundary's `ModuleNodeId` gives `<root>#mem` on `tile` and `instance#mem` on
`instance`. The parent uses the child's port ID directly in its binds. Forwarding an inward `mem` from a
child named `boundary` under the same port name gives `$boundary#mem -> boundary#mem`, from the parent's exterior to the child.
The parent selects the settled connection with `edge`.

```scala
val mem: ResolvedEdge[Bus.type] = tile.edge(_.mem)
val bind: BindDecl = mem.bind
val offered: Bus.Down = mem.down
val requested: Bus.Up = mem.up
val value: Bus.Edge = mem.value
val portType: ProtocolInterface.Bundle = mem.portType
```

The selector receives `tile.ports` and must return a boundary of that design. For a design that returns a single
boundary, use `tile.edge(identity)`. An enclosing design may choose its own user parameters from the result. A design
publishes its ABI through its boundaries and public probes.

An enclosing wrapper can forward a whole interface with `instance.ports.boundary`. For a case class, tuple or vector
of boundaries, this returns the same Scala type with new ports on the enclosing wrapper. Each port keeps its child's
declared name and direction and connects to the corresponding instance port. Forwarding uses the child's frozen edge
with the instance's domain bindings applied. An inward port takes its external parameter from `edge.down` and an
outward port takes it from `edge.up`. For example, forwarding a `DmaPorts` exposes `cmd` and `irq` on the enclosing
wrapper.
Forwarding a single port takes its name from the enclosing declaration, as in
`val request = instance.ports.cmd.boundary`. An enclosing wrapper publishes a child's probe with `probe.boundary`.

== Domains at an instance <sec-instance-domains>

The reusable DMA declares a single role, `val dmaSupply = PowerIsland.input`. Its command port uses that
role in the sink's facts and its interrupt port uses it in the source's facts. At the wrapper boundary,
`cmd.boundary(Endpoint.open(3))` fixes the command width and `irq.boundary(Endpoint.open(8))` fixes the
peer's maximum width. The command source and interrupt receiver each supply their domain identity and
guarantees when the parent connects the ports.

```scala
val peripheral = PowerIsland.Properties(alwaysOn = false).declare
val dev = dma.negotiate.instantiate(dmaSupply.bind(peripheral))
dev.ports.cmd <-- host.out
irqSink.in <-- dev.ports.irq
```

The two peers can occupy different power islands. A command source can meet the defined-input condition by
staying powered or clamping its output. An interrupt receiver can meet the capture condition by staying
powered or capturing events while off. A protocol requiring two domains to coincide expresses the identity
with `check(for _ <- a.properties; _ <- b.properties yield a == b, "shared domain required")`.

Each formal takes one argument of its kind. Several formals can share an actual domain when their requirements
permit it. A parent may supply a formal of its own. References to concrete child domains acquire the instance
path and the domains in their definitions are substituted recursively.

Forwarding a public boundary preserves the open peer. The enclosing design checks its requirements on the
eventual connection. A failed check reports the affected bind. Once an internal connection has actual peers,
any remaining requirements on symbolic domains retain their instance-qualified origin through later placements.
A generator publishing an endpoint supplies its own facts. A transparent generator can propagate fully
specified input facts. If a frozen output depends on an input guarantee, the wrapper must establish that
guarantee during its independent negotiation.

#fig([In this fully specified boundary, a constant node (diamond) stands for the outside of `D`, and its boundary settles to `e*`. In
  `E`, the instance `d` is only that boundary: a constant node carrying `e*`. `E` binds its `clk` to `D`'s
  formal `clk` (dashed), and `D`'s `div` is copied under the instance as `d.div`, now derived from `E`'s `clk`. After `E`'s
  negotiation, the edge at the boundary must equal the substituted `e*`.])[
  #frozen
] <fig-frozen>
