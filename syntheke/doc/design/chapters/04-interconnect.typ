= Interconnect <ch-interconnect>

An interconnect has two topologies. The *logical* topology is which ports are connected and which inputs reach which
outputs; it decides the parameters. The *physical* topology is how the interconnect implements those paths: its
internal structure, arbitration and resources. Syntheke keeps them apart. An interconnect, including clock and reset
distribution, is a generator module that the source instantiates explicitly. Its logical topology is its nodes, the
binds to them, and the internal dependencies between them, all of which negotiation reads. Its physical topology is
its generator's user parameter: the logical topology does not depend on it, and the module's full parameter function
checks that the negotiated parameters fit it. Either can change without rewriting the other.

== Interconnect nodes <sec-interconnect-nodes>

A generator module declares any number of named inward and outward nodes; how many and which follow from its user
parameter. Port counts are declared, never inferred from connections: a port that is not used is not declared, and when a
module has one port per peer, the same list builds its ports and the binds to them.

The user parameter also maps each named node to a place in the physical topology.

== Propagation through interconnect <sec-interconnect-flow>

An interconnect's parameter rules aggregate parameters by the rules of their protocol. Each outward node derives its `Down` from the
inward nodes that can reach it; each inward node derives its `Up` from the outward nodes it can reach. Reachability
can differ per node; each rule states it by the nodes it reads. Protocol libraries provide the merges, and
an interconnect only says which inputs reach which outputs.

Binds may form physical loops through modules whose ports are independent, as long as no module ties them into a
cycle of internal dependencies. After every edge is settled, each interconnect's full parameter function reads its
nodes' edges and its user parameter, and fails if the negotiated parameters exceed its ports, interfaces, topology
or capacity.

== Same domain inside a module <sec-same-domain>

Several ports can refer to the same domain in their protocol parameters. For example, the input of a
clocked generator and its data output can both name the clock that drives the logic. A library can express
the required identity with `check(for _ <- a.properties; _ <- b.properties yield a == b, "shared clock required")`. A bridge can instead publish a different domain and
the guarantees supplied by its conversion hardware.

== Physical clocks and resets <sec-carriers>

Physical clocks and resets use ordinary protocol ports and binds. A direct clock wire can require the
two endpoints to name the same clock. A reset protocol can check that the reset is released on the receiving
clock inside its `negotiate` method (@sec-crossing). A clock divider can declare a derived clock whose
definition refers to its input, expose its output through `Down`, and project its division ratio into `FP`.

== Bridges <sec-bridges>

A bridge is a generator module with an inward node and an outward node and dependencies between them: the outward
rule maps the inward side's `Down` to the outward side's, the inward rule maps the outward side's `Up` back. The
conversion hardware is built by the bridge's generator. Each side names its own domains. Because its ports follow
from its own edges and wires are planned around it, a bridge can also be the delivery boundary of a subsystem.
