# Notifications

**Local prototype.** The `notify` adapter keeps a durable
event history for people, agents and other clients. A publisher records
one event with its original recipients. Each recipient has an active
entry until they archive it. Events can also exist without recipients.
A source need not maintain a replay log.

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
    "active": true,
    "readAt": 1797595230000
  }
}
```

This notification is **read and still active**. Archiving removes the
assistant's active entry. The notification and its original recipient
list stay in history, even if the room prunes post 42.

| Event field | Meaning |
|---|---|
| `id`, `created` | Venue-assigned ordered id and publication time in Unix milliseconds. Derive both from the storage key. |
| `source` | Verified publisher or adapter sub-principal. Include a stable `instance` for a resource whose name can be reused. Subscriptions match the whole source. |
| `key?` | Publisher's stable event key, unique within the source. Retrying the same publication returns its id without redelivery. Reject conflicting reuse. |
| `type` | Stable machine-readable event kind for filtering, e.g. `job.completed`. |
| `name`, `description?` | Short human-readable title and optional longer plain text. A client can display the notification without interpreting the payload. |
| `actor?` | Verified principal whose action caused the event, distinct from the publishing adapter. |
| `occurredAt?` | Source event time in Unix milliseconds when it differs from publication time. Late events still arrive at the end. |
| `data?` | Any persistable Convex value, within the 64 KiB event limit. Use a reference for large objects. The event type defines its interpretation. |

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
| Both must see it independently | Deliver once to the envoy and once to the client target. Each can read and archive independently. |

The prototype supports the acting principal's own inbox and a separate
client inbox. Cross-principal sharing with an envoy is a future option.
Use separate `notify/read` and `notify/update` grants. Read allows polling. Update permits marking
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

**Archiving removes one active entry.** History keeps the recipients
selected at publication, even after their subscriptions change. There
is no archive index or per-recipient record of completed work.

| State for a listed recipient | Active entry | Default poll | Unread digest |
|---|---|---|---|
| Unread | `{}` | Yes | Yes |
| Read | `{readAt}` | Yes | No |
| No longer active | Absent | No | No |

`markRead` sets the first read time while the entry exists. `archive`
can dismiss even an unread item. Repeating either operation or receiving
a late read after archive never recreates an entry. Polling is read-only,
oldest first, with `after` as an exclusive page boundary.

If the history of post 42 lists Mike and his agent, and only Mike still
has an active entry, the agent has nothing outstanding for that post.
Publication committed both entries. We cannot infer who read the post or
when it was cleared. Dismissal and target deletion also remove entries.

## 4. Private adapter state

Use Convex maps for lookup and `Index` for ordered ranges under
`:adapters/notify`. The target and source maps above are canonical keys.

```text
lastId                         last assigned id, retained across cleanup
events                         Index<id, {event, recipients}>
bySource[source]               Index<id, true>
byKey[source][key]             id
active[target]                 Index<id, {readAt?}>
subscriptions[source][target]  {types?, sessionId?}
```

- **Ordering.** Use a 16-byte id, eight big-endian bytes of publication
  milliseconds followed by eight big-endian bytes of sequence. Follow
  the [scheduler's time prefix](GRID_SCHEDULER.md). Allocate inside the
  committing transaction. If the clock stalls or goes backwards, keep
  the last millisecond and increment the sequence. Reset it to zero when
  time advances. A later insert can never sort behind a poll cursor.
- **Publication.** Combine direct targets and matching subscribers into
  one set of authorised recipients. Commit the event, recipient set,
  one active entry per recipient and the lookup indexes in the same
  venue transaction as the source change. A retry with a retained key
  returns the original id without reactivating anyone. Unsubscribing
  stops future deliveries and leaves existing ones intact.
- **Queries.** Poll `active[target]` and fetch each event by id. Walk
  `bySource` for source history. Only callers authorised to inspect
  recipients get the list. Ordinary recipients see their own inclusion.
  Finding past events for one target requires filtering history, a
  trade-off for keeping only active entries per target.
- **Cleanup.** Prune in bounded batches before a time cutoff. Skip an
  event while any listed recipient still has an active entry. Remove
  the event and its source and deduplication entries atomically. Target
  deletion clears its subscriptions and active entries. For a deleted
  token this happens when pruning encounters an outstanding entry for it.
  Preserve `active` through [adapter migrations](PERSISTENCE.md). Rebuilding it from the
  original recipient lists would reopen every archived notification.

## 5. Trying the prototype

The built-in adapter installs these operations under `v/ops/notify/`.
A private account feed lets you try them without an external publisher.
As the account owner, substitute your DID and the returned id below.
Each row is one operation and its JSON input.

| Operation | Input |
|---|---|
| `subscribe` | `{"source":{"principal":"<your DID>"}}` |
| `publish` | `{"key":"demo-1","type":"review","name":"Ready for review","data":{"revision":7}}` |
| `poll` | `{}` |
| `get` | `{"id":"<id>"}` |
| `mark-read` | `{"ids":["<id>"]}` |
| `archive` | `{"ids":["<id>"]}` |
| `history` | `{"source":{"principal":"<your DID>"}}` |

Poll again after reading and after archiving. Only archive clears the
entry. Replaying the publish while its key is retained returns the same
id and leaves it cleared. A different body with that key fails.

### Target and access

A request acts on `target: "self"` by default. A token request must
explicitly select `"self"` (issuer) or `"token"` (this token only).
The venue resolves both from the caller. No operation accepts an
arbitrary target DID from a client.

- Inbox operations require `notify/read` on `x/notify/inbox` for self or
  `x/notify/client` for the token. Subscription edits also require
  `notify/subscribe`. Read and archive edits also require `notify/update`.
- The account feed requires `notify/read` on `x/notify/feed` in the
  reader's account. Publishing and inspecting its original recipients
  require the account principal with `notify/publish` on that resource.
  A published event can have no recipients. History inspection also
  requires source read access. Client input cannot set actor or source.
- For adapter sources the publisher checks live access. A reader who
  loses access sees neither content nor counts. History requires the
  additional recipient inspection right. Token references in results
  expose only the name.

### Operation contracts

- `subscribe` accepts a source, optional `types` (1–100 exact kinds)
  and optional `digest`. Repeating it replaces those options for future
  delivery. `subscriptions` lists accessible bindings. `unsubscribe` takes
  the source. Both edits return the source.
- `publish` accepts the event fields in §1 except venue-managed identity,
  actor and timestamps of publication. It returns `{id, source}`.
  The limits in UTF-8 bytes are 256 for name and key, 128 for type and
  4096 for description. Event fields together must fit 64 KiB measured
  by Convex storage size.
- `poll` defaults to active summaries. Set `view: "unread"` to exclude
  read entries. `history` takes a source and returns summaries with
  recipients. Both return `{items, next?}` in id order. Pass `next` as
  `after`, with an optional `limit` of 1–100 (default 20). Ids are 32
  lowercase hex digits. `get` takes an id for a delivery including data,
  even after archive. Supplying `source` instead of a target retrieves
  the history entry including data under history permissions.
- `mark-read` and `archive` take 1–100 ids. Unavailable entries are
  skipped. A hosted agent's changes return `{staged:true}` and take
  effect only at a [successful cycle merge](AGENT_LOOP.md) with current
  authority. A failure leaves the entries active. People and token
  clients commit immediately and receive `{staged:false}`.
- `prune` requires `admin/adapter/manage` on the venue's `adapters`.
  Give `before` in epoch milliseconds. The same pagination arguments
  bound events examined. Continue from `next` in `{removed, next?}` even
  when a batch removed nothing. Deduplication ends at pruning.

### Adapter and context integration

A publishing adapter implements `NotificationSource`, checking the exact
source instance in `mayReadNotifications` and optionally allowing history
via `mayInspectRecipients`. In its venue transaction call
`NotificationAdapter.publish(draft, publisher, path, instance, fields, direct)`.
The venue derives the source DID. The publisher vouches for the actor and
authorises direct recipients. These checks must be local and retry-safe.
The tests use a synthetic room. Tau needs a separate integration.

For agent context, subscribe from the intended private session with
`digest: true`. In that session use the existing [volatile load](AGENT_CONTEXT.md)
`context_load` with `{"id":"notifications","op":"v/ops/notify/digest","input":{},"volatile":true}`.
This explicit load keeps the result on the tool-data side of the trust
boundary. The read-only digest shows the oldest unread item per source,
up to four items within a 1 KiB budget and an overflow flag. Unchanged
digests append nothing. The prototype has no cumulative frame cap yet.

**Later.** Add the cumulative frame cap, per-entry [skill](SKILLS.md)
watches and an A2A binding. MCP clients can already call the catalog
operations through a suitably scoped token. Streams and push can signal
when to poll.
Wake policy defaults to `never`. For `mention` or `always`, suppress
self-wakes, coalesce, rate-limit and pause after three automated wakes
until a verified human intervenes. Wake state never changes read state.

A [caller stream](https://github.com/covia-ai/covia/issues/711) can carry
hints. [Human notices](https://github.com/covia-ai/covia/issues/793) can
use the same delivery state without requiring an answer. Publish a
[remote completion](https://github.com/covia-ai/covia/issues/661) only
after verifying it against the job.

## Questions for review

1. Should a remote client's independent progress survive token replacement?
2. Who should be allowed to inspect the full recipient list in history?
3. Should retention ever override an active entry, or should even one
   outstanding recipient protect the event indefinitely?
