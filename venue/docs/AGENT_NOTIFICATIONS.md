# Notifications

**Draft for review · data model.** The `notify` adapter keeps a durable
event history for people, agents and other clients. A publisher records
one event. Each target gets its own delivery, so reading or archiving a
notification affects that target alone. Events can also exist without
recipients. A source need not maintain a replay log.

## 1. What a notification looks like

A detail read for one recipient combines an immutable event with that
recipient's delivery. The same room post could also reach a person and
a second agent. Neither their identities nor their read state appear here.

```json
{
  "id": "000001a28905fa000000000000000001",
  "created": 1797595200000,
  "source": {
    "principal": "did:example:venue:x:room:design",
    "instance": "r7"
  },
  "key": "post/42",
  "type": "room.post",
  "name": "New post in Design",
  "description": "Alex proposed moving the review to Friday.",
  "actor": "did:example:alex",
  "data": { "room": "design", "post": 42, "attachments": [] },
  "delivery": {
    "target": { "principal": "did:example:mike:g:assistant" },
    "readAt": 1797595230000
  }
}
```

This notification is **read and still in the inbox**. Archiving adds
`archivedAt` to this delivery. The notification adapter retains the event
even if the room prunes post 42.

| Event field | Meaning |
|---|---|
| `id`, `created` | Venue-assigned ordered id and publication time in Unix milliseconds. Derive both from the storage key. |
| `source` | Verified publisher or adapter sub-principal. Include a stable `instance` for a resource whose name can be reused. Subscriptions match the whole source. |
| `key?` | Publisher's stable event key, unique within the source. Retrying the same publication returns its id without redelivery. Reject conflicting reuse. |
| `type` | Stable machine-readable event kind for filtering, e.g. `job.completed`. |
| `name`, `description?` | Short human-readable title and optional longer plain text. A client can display the notification without interpreting the payload. |
| `actor?` | Verified principal whose action caused the event, distinct from the publishing adapter. |
| `occurredAt?` | Source event time in Unix milliseconds when it differs from publication time. Late events still arrive at the end. |
| `data?` | Any persistable Convex value, subject to a configurable size limit. Use a reference for large objects. The event type defines its interpretation. |

Only `delivery` varies by target. List and digest results omit `data`
by default. Human-readable fields, payloads and links are untrusted data.
The venue supplies provenance from the [authenticated route](AUTHORITY.md)
and adapter identity. Text in the payload cannot set the sender.

## 2. Who is the target?

**Choose the inbox by who should share progress.** A person or agent has
a principal DID. A session selects where a digest appears. A token limits
what its holder can do. None of these choices needs to change the others.

### An envoy and a remote client

An envoy is already an agent principal. In Tau, the owner's assistant
creates both an envoy and a token for the remote client. The token lets
the client **talk to** the envoy. Requests through it act with the
assistant's authority narrowed by the token. When the envoy runs, it acts
as itself. Their matching names have no authority in [Covia](AUTHORITY.md).

For an assistant called `helper` and an envoy called `muse`, these are
three possible inboxes, shown in private storage form.

```text
Assistant   {principal: "did:example:mike:g:helper"}
Envoy       {principal: "did:example:mike:g:muse"}
Client      {principal: "did:example:mike:g:helper",
             token: {owner: "did:example:mike", name: "muse", id: "t9"}}
```

| Intended behaviour | Proposed target and access |
|---|---|
| The envoy handles the work locally | Deliver to the envoy DID. Its client needs no inbox access. |
| Either party can finish the same work | Deliver to the envoy DID. Explicitly grant the token access to that inbox. Archive by either clears it for both. |
| Both must see it independently | Deliver once to the envoy and once to the client target. Each has its own read and archive timestamps. |

For shared access, propose separate `notify/read` and `notify/update`
grants on the exact inbox. Read allows polling. Update permits marking
read and archiving. Neither permits subscription management. Require
source access too. Never infer a grant from a token name, a single
reachable agent or permission to chat. A token request must select an
authorised inbox explicitly. No fallback to the assistant's inbox.

### Token lifetime and identity

Resolve a token-specific target from the live [token reference](ACCESS_TOKENS.md).
Its principal must be the issuer. Keep the internal token id private and
never use the bearer as an address. Rotating the bearer preserves the
reference. Revoking and reissuing a token with the same name creates a
different reference. The new token can be granted access to the existing
envoy inbox, but cannot inherit the old token-specific inbox by name.

If the remote client should **act as** the envoy across Covia, a token
issued by the envoy under its own authority would do that. It changes
attribution for every request and needs a deliberate provisioning decision.
An inbox grant alone leaves attribution intact.

A venue-local DID for a token could give a client without an envoy a
uniform address. As an alias it adds a lookup and still needs a lifetime
rule. As an acting principal it changes who owns work, appears in routes
and can receive grants across Covia. Defer that change unless a client
needs an identity in its own right. A bearer alone cannot establish
which remote agent presented it.

## 3. Read, archive and poll

| Delivery fields | Default inbox | Unread digest | History |
|---|---|---|---|
| Neither timestamp | Yes | Yes | Yes |
| `readAt` only | Yes | No | Yes |
| `archivedAt` present | No | No | Yes |

A fresh delivery has no timestamps. Repeating an action preserves its
first timestamp. Permit archive without reading, for example when
dismissing a batch. Archive means done. There is no separate `closed` flag.

Default polling lists **all unarchived deliveries**, including read ones.
An agent looking for new work requests unread only. Page by id, oldest
first. `after` is an exclusive page boundary. It never marks anything
read. An agent can finish post 44 while 42 stays open. A human can
archive their copy without clearing either agent's copy.

## 4. Private adapter state

Use Convex maps for lookup and `Index` for ordered ranges under
`:adapters/notify`. The target and source maps above are canonical keys.

```text
lastId                              last assigned id, retained across cleanup
events                 Index<id, {event, targets}>
bySource[source]       Index<id, true>
byKey[source][key]     id
inboxes[target].all    Index<id, {readAt?, archivedAt?}>
inboxes[target].open   Index<id, true>
subscriptions[source][target]       {types?, sessionId?, wake?}
```

- **Ordering.** Use a 16-byte id, eight big-endian bytes of publication
  milliseconds followed by eight big-endian bytes of sequence. Follow
  the [scheduler's time prefix](GRID_SCHEDULER.md). Allocate inside the
  committing transaction. If the clock stalls or goes backwards, keep
  the last millisecond and increment the sequence. Reset it to zero when
  time advances. A later insert can never sort behind a poll cursor.
- **Publication.** In one venue transaction store the event, its private
  set of authorised targets, and all index entries. Union direct targets
  with current matching subscriptions, once per distinct target. An
  adapter can publish in the same transaction as its own change. A
  retry with a retained key uses the original audience. Unsubscribing
  stops future deliveries and leaves existing ones intact.
- **Queries.** Walk `open` for the inbox, `all` for recipient history and
  `bySource` for authorised event history. Filter unread within `open`.
  Archiving updates `all` and removes the open entry atomically. The
  payload exists once. A source history read never exposes `targets`.
- **Cleanup.** Start with explicit, bounded pruning before a time cutoff.
  Skip events with any open delivery by default. Use `targets` to remove
  delivery records, then remove source and deduplication entries and the
  event in the same transaction. Deduplication lasts through retention.
  Remove bindings and deliveries when a target is deleted. Use Covia's
  [adapter migrations](PERSISTENCE.md) to evolve the records and rebuild
  derived indexes.

## 5. Operations this shape supports

**First trial.** Publish a Tau room post to a person and an agent,
archive one copy, then verify the other's inbox and the source history
after restart. Repeat publication and fail an agent turn after staging
an archive. Neither should lose or duplicate a delivery.

| Proposed interface | Purpose |
|---|---|
| Adapter `publish(event, targets?)` and source access check | Join the publisher's venue transaction. Require authority to deliver directly. |
| `subscribe(source, target, options?)`, `unsubscribe(source, target)`, `subscriptions(target)` | Control future deliveries. Require control of the target and read access to the source. |
| `poll(target, view?, after?, limit?)`, `get(target, id)`, `digest()` | Default to open, optionally select unread or all. Digest uses the approved session target. |
| `markRead(target, ids)`, `archive(target, ids)` and cycle merge hook | Apply only to the selected deliveries. |
| `history(source, after?, limit?)`, `prune(before, limit)` | Require source history access or cleanup privileges respectively. |

Check current rights for every read, including counts. Loss of source
access hides stored content and stops wakes. An unavailable authority
check fails closed.

Use one [volatile digest](AGENT_CONTEXT.md) for an opted-in private
session. Group unread deliveries by source, cap the result at four lines
and 1 KiB, and pause after 4 KiB of changes per frame until compaction.
Preview, display and polling are read-only. Stage an agent's explicit
read or archive requests for the [successful cycle merge](AGENT_LOOP.md).
A failed turn leaves delivery state unchanged. Humans and independent
clients commit explicit actions directly.

**Later.** Add a watched [skill context](SKILLS.md) entry, scoped MCP and
A2A access to these same operations, then stream or push hints to poll.
Wake policy defaults to `never`. For `mention` or `always`, suppress
self-wakes, coalesce, rate-limit and pause after three automated wakes
until a verified human intervenes. Wake state never changes read state.

A [caller stream](https://github.com/covia-ai/covia/issues/711) can carry
hints. [Human notices](https://github.com/covia-ai/covia/issues/793) can
use the same delivery state without requiring an answer. Publish a
[remote completion](https://github.com/covia-ai/covia/issues/661) only
after verifying it against the job.

## Questions for review

1. If an envoy archives a notice, should its remote client still see it
   as outstanding? Should that client's progress survive token replacement?
2. Is archive without reading useful, or should archiving imply read?
3. Should retention ever override an open delivery, or should even one
   unarchived copy protect the event indefinitely?
