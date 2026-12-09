#import "../lib.typ": *
#import "../figures/edge.typ": edge-figure
#import "../figures/fullparam.typ": fullparam

= Protocols <ch-protocol>

A protocol says what a connection negotiates: which parameters flow along a bind, how the two ends' parameters
settle into one, what hardware interface results, and which domains the connection may cross.

== Down, Up and Edge <sec-down-up-edge>

The source sends its *downward parameter* `Down` to the target. The target sends its *upward parameter* `Up` to
the source. Either end can advertise guarantees and place requirements on its peer. The protocol chooses the
fields and types independently for the two directions. After both passes, every bind has exactly one `Down` and one `Up`, and the
protocol settles them into the bind's *edge parameter* (@fig-edge):

```scala
def negotiate(down: Down, up: Up, check: Protocol.Check): Edge
```

A bind with its settled parameters is an *edge*. The first values come from nodes whose rules read nothing; modules in between
transform them.

#fig([One edge. `Down` goes along the bind, `Up` back; `negotiate` settles them into the `Edge`, whose interface is a bundle seen from the source: the source port is an output, the target port an input, and a flipped field flows back.])[
  #edge-figure
] <fig-edge>

== Protocol objects <sec-protocol-object>

A protocol is an object implementing `Protocol`, and its identity is the object. It defines the types `Down`, `Up`
and `Edge`, the methods `negotiate` and `portType`, and any domain substitutions (@sec-crossing).
Because the types belong to the protocol value, `p.negotiate` takes `p.Down`, `p.Up` and a check callback and produces a `p.Edge` on success, and a
bind can only join two nodes of the same protocol: a connection across protocols without a converter does not
type-check.

Each parameter type needs an `upickle.default.Writer` when Scala compiles the concrete protocol.
Types such as `Int` already have one. A case class can use `derives Writer` or define a custom writer in its companion.
When two roles use the same type, their values have the same JSON representation in the edge export (@sec-export).

A protocol converter is an explicit generator module with an inward node of protocol A and an outward node of
protocol B: its outward rule maps `A.Down` to `B.Down`, its inward rule maps `B.Up` to `A.Up`, and its generator
builds the conversion hardware. Parameter conversion and hardware conversion live in one module.

== Crossing domains <sec-crossing>

A protocol can use `Endpoint[P, F]` for either directional parameter. Its `params: P` are available during
`derive` and `negotiate`. The facts `F` describe the guarantees and demands of the endpoint that supplies
them. An actual port publishes `Endpoint(params, facts)`. The outside of a reusable wrapper can use
`Endpoint.open(params)` and receive the facts through each instance's connection.

For the DMA, `Down` carries the channel width and the command or interrupt source's power facts. `Up` carries
the maximum width and the sink's power facts. Both can ask their peer for a guarantee.

```scala
import upickle.default.Writer

type Supply = DomainRef[PowerIsland.type]

case class Source(supply: Supply, clampsWhenOff: Boolean,
                  requiresCapture: Boolean) derives Writer:
  def outputDefined: Option[Boolean] =
    if clampsWhenOff then Some(true) else supply.properties.map(_.alwaysOn)

case class Sink(supply: Supply, capturesWhileOff: Boolean,
                requiresDefinedInput: Boolean) derives Writer:
  def capturesEvents: Option[Boolean] =
    if capturesWhileOff then Some(true) else supply.properties.map(_.alwaysOn)

type Down = Endpoint[Int, Source]
type Up   = Endpoint[Int, Sink]
type Edge = Int
```

One call to `negotiate` checks the width and both endpoints' guarantees, then returns the width used
by the hardware.

```scala
def negotiate(d: Down, u: Up, check: Protocol.Check): Edge =
  check(d.params > 0 && d.params <= u.params, s"unsupported channel width ${d.params}")
  if d.facts.exists(_.requiresCapture) then
    check(u.facts.flatMap(_.capturesEvents), "completion events must be captured")
  if u.facts.exists(_.requiresDefinedInput) then
    check(d.facts.flatMap(_.outputDefined), "completion input must be defined")
  d.params
```

`check(condition, message)` accepts a `Boolean` or an `Option[Boolean]` and takes its message by name (`=> String`).
For `true` or `Some(true)`, the negotiator skips the message. For `false` or `Some(false)`, it evaluates the message
once and rejects the connection. For `None`, it evaluates the message once and records it on the connection.
The protocol checks the connection again when the outside peer or a domain input is available. For example, a
command source with an output clamp already satisfies the input check even while its supply is unbound.
A complete connection must resolve every check.

Clock protocols can compare bound clocks with `for _ <- source.properties; _ <- sink.properties yield source == sink`
and pass the `Option[Boolean]` to `check`. A reset protocol reads the release clock
from the reset's properties. A security protocol compares the source's classification to the receiver's
clearance and can also check that accesses are audited.

`mapDomains` substitutes every reference in `Down`, `Up` and `Edge`. An endpoint's `map` transforms
its structural parameter and any supplied facts. The DMA keeps the width and maps the supply in the facts.

```scala
override def mapDomains(d: Down, u: Up, width: Edge)(f: DomainMap) =
  (d.map(identity, s => s.copy(supply = f(s.supply))),
   u.map(identity, s => s.copy(supply = f(s.supply))), width)
```

A value that selects hardware or fixes a published guarantee belongs in the frozen parameters. For example,
a generator choosing a synchronizer depth needs that depth during independent negotiation. Domain facts
that await a peer can be used to check its suitability once it connects.

== Interfaces <sec-interface>

After negotiating a bind, Syntheke calls `p.portType(value)` on its protocol and stores the resulting
`ProtocolInterface.Bundle` in the resolved edge. Syntheke uses this bundle to type the ports it plans through
wrappers (@ch-hierarchy) and to check the generators' actual ports (@ch-hardware).

`ProtocolInterface` describes Syntheke hardware port types as Scala values. `ProtocolInterface.BaseType` covers
the aggregates `Bundle` and `Vec` and the scalars `Bits`, `UInt`, `SInt`, `Analog`, `Bool`, `Clock` and `Reset`.
The CIRCT backend translates these types to FIRRTL during elaboration. For example, Syntheke distinguishes
`Bits(8)` and `UInt(8)` even though both lower to FIRRTL `UInt<8>`. Widths and lengths are
non-negative. A bundle field and a vector element each take a `BaseType`. Bundle fields have unique legal names,
and their order is part of the type. A probe port references a passive base type (@ch-verification).

An `Analog(width)` field is a bidirectional pin. A protocol bind joins corresponding analog pins into the same net,
including pins inside vectors and nested bundles.

The source sees the bundle as an output and the target sees it as an input. A digital field follows the direction
of its enclosing bundle by default. In this interface the source drives `valid` and `data`, and the target
drives `ready`.

```scala
import me.jiuyang.syntheke.ProtocolInterface.*

def readyValid(payload: BaseType): Bundle = Bundle(Vector(
  Field("valid", Bool),
  Field("data", payload),
  Field("ready", Bool, flipped = true)
))

val channel = readyValid(UInt(8))
```

Flipping a vector field reverses the direction of the whole vector. A bundle inside a vector keeps each
field's relative direction. For any `port: T` with `T <: ProtocolInterface`, `writeJs(port)` writes a JSON
object tagged with its interface type. Each entry in a bundle's `fields` array includes `name`, `tpe` and
`flipped`, with `false` for an aligned field. Edges and planned ports use this encoding in `portType` (@sec-export).

== Full parameters <sec-full-parameter>

A generator builds its full parameter `FP` from two inputs (@fig-full-parameter).

- The *user parameter* is chosen when the module is built. The generator body can capture it before negotiation.
- The *negotiated values* come from the generator's ports. The callback passed to `parameters` receives the lookup
  function `type EdgeView = (port: Port[?]) => port.protocol.Edge`.

For example, `parameters(edge => Right(DmaParam(edge(cmd), irqChannel = 2)))` takes the channel width from
the negotiated command port. For a vector of ports, `ports.map(p => edge(p))` reads their values in vector order.
Only ports declared by this generator instance can be queried. Reading a port from another instance fails
negotiation even when both ports have the same path and protocol. When the generator cannot implement the
negotiated values, the callback returns `Left(message)`. Syntheke reports that reason at the generator declaration.
Project properties that change the hardware into `FP`, such as
channel width or synchronizer depth. A placement's supply identity and the checks it discharges belong to the
SoC contract. Two placements with the same generator and `FP` share the hardware identity (@sec-module-identity).
An observer's full parameter also
names the probes it reads, by their paths (@sec-observers).

#fig([The full parameter. `parameters` combines the user parameter with values read through `EdgeView`.
  The generator receives the resulting `FP` during elaboration.])[
  #fullparam
] <fig-full-parameter>
