# From a discovered node to a remote agent

[Configuration](../CONFIG.md#p2p-network-adaptersp2p) covers participation
and forwarding. [Embedding](../EMBEDDING.md#watching-p2p-peers) describes
the snapshot and change events used by hosts such as
[Tau](https://github.com/covia-ai/tau).

## What a peer entry establishes

| Observation in `v/ops/p2p/peers` | Evidence | Limits |
|---|---|---|
| `connected: true` | A route authenticated the node key. | A route may precede the node advertisement or close after the read. |
| `transports` present, even `[]` | The venue holds a signed node advertisement for that key. | A hub can pass it on. No live connection or Covia service is implied. |
| `updated` | The node record's publication timestamp. | Neither last contact nor an expiry. |
| `name`, `alsoKnownAs` | Claims from an independent identity publication under that key. | A name may disappear or change without a new node record. An alias cannot authenticate a venue. |
| `relay: true` | This node offers to forward point messages. | The offer can be stale. |
| `reach: "relay"` | The node lists a point of presence and has no direct route here. | A declared relay may be unavailable. Conversely, two nodes can use a shared relay without declaring one. |

The signed record itself stays inside the venue. A host relies on its local
venue's validation. A successful `v/ops/p2p/connect` additionally exercises
the key challenge and lattice bootstrap exchange with that peer. The snapshot
exposes neither advertised region names nor a probe of what a peer will serve.
Even a region declaration would leave service availability and access open.
An identity can name several nodes, and multiple principals can name one
node. The peer list makes no attempt to enumerate them.

The venue key determines the local node key. Keep that key and supply the
bootstrap settings again to rejoin. Two outbound-only nodes with no listener
to reach cannot bootstrap each other. A listening seed may be any compatible
Convex P2P node. It need not run Covia or offer message forwarding. The
venue sends its node record and pulls the peer and identity regions. Convex
can try newly learned addresses and redials explicitly selected peers.
Allow for a pending connection while a seed is down. Losing the only route
can leave old entries visible. Restart or reconfiguration discards the
private P2P memory store, including manually added peers and learned records.

Convex 0.8.20 retains up to 1,024 unpinned node records by default, plus
pinned records such as explicitly selected peers and active routes. Its
identity map has no equivalent bound. A display limit changes neither
replication nor memory use. Later signed identity publications can replace
earlier claims. Disconnection does not withdraw them, and a fresh reader
cannot tell whether a newer publication exists elsewhere.

## Local acceptance tests

Run `mvn -pl venue -am test -Dtest=P2PAdapterTest -Dsurefire.failIfNoSpecifiedTests=false -Dcovia.tests.integration=true`
with [a supported JDK](../../../BUILD.md). The tests dial only loopback.

| [P2PAdapterTest](../../src/test/java/covia/adapter/P2PAdapterTest.java) | What it exercises |
|---|---|
| `restartAndLoseOneSeed` | Two configured routes, stable key across restart, loss of one seed, restart with that seed down and an empty list after restarting without seeds. |
| `discoverNonCoviaNodeAndObserveIdentityReplacement` | A plain Convex peer publishes through a hub. The observing venue uses only connect, snapshots and events to see an unnamed node, a late name and its withdrawal. |
| `discoverThroughHubWithoutDirectRoute` | Two outbound-only venues discover each other through a hub with forwarding disabled. |
| `privateMessageThroughRelay` | The hub reports both return routes. A private message reaches its destination without creating a hub job. Sending and receiving use the test-only node accessor. |

## Proposed next test

The following steps are proposals. The adapter has no service publication
or remote request operation. No service binding or wire format is specified.

1. **Convex** supplies validated node and identity views and transport.
   Check that a route without a record, an advertised region and a successful
   exchange remain distinguishable. Test retention limits and rejection of
   stale publications after withdrawal.
2. **Covia service discovery** verifies an opt-in publication binding a
   venue, a node key and one offered agent or operation. Include a plain node,
   a namesake, an unlisted agent, an expired offer and an older copy replayed
   after withdrawal. Only the current verified offer should enable a request.
3. **Covia request handling** carries one request through the hub. Reuse
   destination authentication, caller grants, agent admission and job
   handling. Check the expected responder and request identifier before
   accepting a reply. Refuse a missing grant before starting the target
   operation. Drop the route before sending, then after acceptance. Report
   the latter outcome as unknown and never automatically resubmit it.
4. **Tau** drives the scenario through public Covia operations alone.
   Keep unverified nodes visible as peers and private links local. Show an
   action only for a verified service, and let the destination decide access.

For a first experiment with a separately trusted hub, the existing
[request relay](../RELAY.md) already carries correlated requests to an
outbound-only venue. Its MCP handler authenticates the caller. See
[RelayedMcpTest](../../src/test/java/covia/venue/relay/RelayedMcpTest.java)
for link admission and tool restrictions, and
[RemoteAgentAdapterTest](../../src/test/java/covia/adapter/RemoteAgentAdapterTest.java)
for private agent access over HTTP with an explicit caller credential. The relay
operator can read the traffic. Carrying the request privately over Convex
point messages would instead need request correlation, limits, deadlines
and destination dispatch. A first-hop send alone cannot confirm execution.
