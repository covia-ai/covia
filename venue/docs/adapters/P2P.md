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
| `agents` | The node signs an explicit list of agent addresses. | A claim by this key, with no independent agent identity, live route or grant implied. |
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
| `askAdvertisedAgentThroughHub` | Public operations and change events only. A scoped agent asks an offered agent. Tests an unlisted target, an unregistered caller, denied admission, task output, revocation and withdrawal. |
| `privateMessageThroughRelay` | The test-only node accessor inspects encrypted delivery and injects stale and duplicate requests, then invalid and late replies. The sender times out or shuts down without retrying. No hub job runs. |

## Private agent requests

This experimental path supports one new A2A text task and one terminal
reply. It uses the Convex lattice for discovery and encrypted Convex point
messages for both directions. The hub needs only a listener and forwarding
enabled. It never invokes an operation for a forwarded packet. There is no
HTTP fallback, remote tool catalogue, streaming, continuation or remote
cancellation.

### Offer and admission

1. On the serving venue set `adapters.p2p.join` to `true`, configure a
   reachable peer and set `adapters.p2p.agents` to an array such as
   `["did:web:venue.example/g/Desk"]`. Use at most 16 distinct full
   addresses, each at most 512 UTF-8 bytes, with canonical owner DIDs
   and [agent IDs](../AGENT_LOOP.md#agent-references) valid for new agents.
   The list is public and independent of agent lifecycle. Omission or
   `[]` offers nothing. No other agents, private links, grants, or user
   records are published. Configuring an offer does not create an agent.
2. Create the local agent with `acceptTasks: true`. Set its `accepts` to
   the sending node's key DID in an array, for example
   `{"accepts":["did:key:…"]}`. Use the **node** DID even if the other
   venue declares a web DID. Provision that key at the serving venue
   with `v/ops/user/create` and `{"did":"did:key:…"}` unless already
   registered or `users.autoCreate` is enabled. The destination checks
   the exact offer, current agent, explicit admission, account policy
   and ordinary `agent/request` authority on every new request. Owner-only
   and omitted admission refuse the request. `"anyone"` admits every
   node the venue accepts as a user. Use a named list for private access.
3. On the sending venue read `v/ops/p2p/peers` with `p2p/read` on
   `<local venue DID>/p2p`. The optional `agents` array is shown only
   alongside a node advertisement and a well-formed offer signed under
   the same key. The node vouches for the address. Independent proof of
   ownership of the venue, agent or alias is outside this experiment.
   Pin the destination key independently when it matters. A matching
   display name or agent address on another key is insufficient.
4. Grant the local sending agent permission to invoke `v/ops/p2p/send`
   and `p2p/send` on `<local venue DID>/p2p`. This lets it speak as the
   venue node to **any** offered address. The receiver authenticates
   the node and records its key DID as the caller. It learns no
   authenticated individual user or agent identity behind that node.
   The receiving agent runs with its own capabilities. No caller
   credentials or delegated capabilities travel in the request.

### Calling the operation

Call `v/ops/p2p/send` (tool `p2p_send`) with the destination node's
`did`, one complete `agentId` from its `agents` list, and a nonempty
`text` string. A successful result has this shape, with illustrative
keys and output.

```json
{
  "did": "did:key:…",
  "agentId": "did:web:venue.example/g/Desk",
  "messageId": "97b39dc5-6139-4174-bb59-ca6f28e6e669",
  "taskId": "019b4ef0645e00009374d0f326ea4072",
  "output": {"answer": "Ready"}
}
```

The sender matches the reply's authenticated key, address and generated
message ID. The destination uses the same initial task submission and
message history as per-agent A2A SendMessage. The task ID is its job ID
in hex and `output` is the agent's task result. Relays see routing
metadata. The endpoint venues can store requests and results as ordinary
jobs.

- Invalid input, a disabled node, missing local authority, an absent
  offer, a full local queue or no accepting first hop prevents a send.
- A refusal from the destination fails authorization. Removing a caller
  from `accepts` takes effect without changing the offer. A failed
  task returns a generic failure, without its exception details.
- Each side waits up to 15 seconds. Missing or invalid replies, lost
  routes, overload or a shutdown may leave the result unknown. A task
  may already be running or complete. There is no automatic retry.
  Calling the operation again creates a new message and may repeat work.
- Each launch allows 32 outstanding sends and 32 simultaneous inbound
  handlers. The receiver retains up to 4,096 admitted sender-key and
  message-ID pairs for six minutes and refuses overflow. A duplicate
  cannot start a second task in that window. The launch identifier in
  the offer changes on restart and reconfiguration, so the new handler
  rejects a previous launch's request. These limits do not bound the
  lifetime of jobs already started.
- Text input is limited to 8,192 UTF-8 bytes. **Keep both request and
  result short on Convex 0.8.20.** A private ciphertext crossing the
  4 KiB blob boundary can fail to arrive, including framing and
  encryption overhead. The input limit does not guarantee delivery.
- Removing an address and republishing replaces the offer when the
  newer signed identity reaches peers. Going offline leaves old copies
  visible. There is no global expiry, reachability guarantee or durable
  exactly-once delivery. Disabling forwarding affects transit only.

The offer and message encodings are experimental implementation details.
A future signed directory would need explicit sharing, verification,
expiry and withdrawal rules. Private saved links can retain a trusted
key locally without publishing it or dialling it as a bootstrap peer.
