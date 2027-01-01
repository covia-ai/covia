# Notifications

The `notify` adapter keeps a durable event history for people, agents
and other clients. A publisher records one event with its original
recipients. Each recipient has an active entry until they archive it or
the publisher withdraws it. Events can also exist without recipients.
A source need not maintain a replay log.

**A notification tells. A request asks.** Nothing waits on a notification
and it cannot be answered. A question that work waits on is a
[human request](#5-requests-for-a-person) in the person's `h/` inbox,
carried by its job. The venue uses a notification to tell the person that
the request is there. How a client shows either is the client's business:
the adapter holds records, delivery state and access, and nothing about
presentation.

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
| `key?` | Publisher's stable event key, unique within the source. Retrying the same publication returns its id without redelivery. Different content under a key in use is refused unless the publisher asks to [replace](#withdrawing-and-replacing) it. |
| `type` | Stable machine-readable event kind for filtering, e.g. `job.completed`. |
| `name`, `description?` | Short human-readable title and optional longer plain text. A client can display the notification without interpreting the payload. |
| `actor?` | Verified principal whose action caused the event, distinct from the publishing adapter. |
| `calledThrough?` | The callables' calls the publication came through and who made each, set by the venue ([CALLABLES.md](CALLABLES.md#who-called)). The source is then the callable's issuer. |
| `quiet?` | True for news that is delivered and listed like any other but ends no [wait](#waiting-for-news). Only a publishing adapter sets it. |
| `occurredAt?` | Source event time in Unix milliseconds when it differs from publication time. Late events still arrive at the end. |
| `withdrawnAt?` | When the publisher took it back, in Unix milliseconds. Set by the venue on the record beside the event, which itself never changes. |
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

The adapter supports the acting principal's own inbox and a separate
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
Rotation preserves subscriptions, read state and archives. A replacement
cannot retrieve the old token's deliveries even with their event ids.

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
| Archived or withdrawn | Absent | No | No |

`markRead` sets the first read time while the entry exists. `archive`
can dismiss even an unread item. Repeating either operation or receiving
a late read after archive never recreates an entry. Polling is read-only,
oldest first, with `after` as an exclusive page boundary.

If the history of post 42 lists Mike and his agent, and only Mike still
has an active entry, the agent has nothing outstanding for that post.
Publication committed both entries. We cannot infer who read the post or
when it was cleared. Dismissal and target deletion also remove entries.

### Waiting for news

`wait` is a poll that holds its answer until there is one to give, so a
client can follow its sources without a schedule.

1. Subscribe once. A subscription lasts until it is removed.
2. Call `wait`. Anything already outstanding answers at once. Otherwise
   the call stays open until news arrives or `timeout` passes, when it
   answers with no items.
3. Deal with the items, then archive them or pass `next` as `after`, and
   wait again. `next` is there after every answer that gave items, and
   never goes back. News that arrives between two waits ends the second.

- Access is checked again at each change and at the end. Losing the
  right to the inbox fails the wait. When all that changed is something
  the caller may not read, the wait goes on in silence: an empty answer
  before the time is up would tell that there was something.
- **Quiet** news ends no wait. It comes with the next answer that
  something else ends, and `poll` lists it at once. [Rooms](adapters/SOCIAL.md#being-told-of-posts)
  use it to stop agents answering each other without end.
- A wait does not outlive its connection or the adapter. Nothing is lost
  when one is cut short: the entries stay until archived.
- It reaches only a client that is running and waiting. Starting one that
  is not belongs to that client or its host.

### Withdrawing and replacing

A publisher that gave an event a `key` can take it back. **Withdrawing**
removes every recipient's active entry, records `withdrawnAt`, and frees
the key, so the same thing happening again is published afresh. The event
stays in history. A problem that has been fixed is withdrawn; one that
has changed is **replaced**, which withdraws what the key held and
publishes the new event in the same transaction. Its recipients have it
as unread, whatever they had done with the last one. Replacing with
identical content changes nothing and returns the same id.

## 4. Private adapter state

Use Convex maps for lookup and `Index` for ordered ranges under
`:adapters/notify`. The target and source maps above are canonical keys.

```text
lastId                         last assigned id, retained across cleanup
events                         Index<id, {event, recipients, withdrawnAt?}>
bySource[source]               Index<id, true>
byKey[source][key]             id, until withdrawn or pruned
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

- **Deletion.** A deleted agent goes with its inbox and subscriptions.
  What it told its owner stays, and its keys and subscribers are cleared,
  so a later agent of the same name starts afresh. A deleted account goes
  with everything it and its agents received and sent, and with every
  event from a source whose `instance` is the account's DID.

## 5. Requests for a person

The [`hitl` adapter](REFERENCE.md) publishes to the person a request is
for, in the same transaction as the request itself, so the two can never
disagree.

| When | Notification |
|---|---|
| A request opens | `hitl.request`, keyed by the request's id, with the request's title as its name, the requester as its actor and `data: {id, expires?}` |
| It is answered, rejected or cancelled | The `hitl.request` one is withdrawn |
| It expires unanswered | The `hitl.request` one is withdrawn, and `hitl.expired` published with the same fields |

- The source is the `hitl` adapter with the person's DID as `instance`.
  Whoever may read that person's `h/` inbox may read it, and nobody else.
- **The request is the record of what is open.** Reading or archiving the
  notification leaves the request open, and answering is always
  `hitl:respond`. A client that lists what waits on a person reads the
  `h/` inbox (`hitl:list`), and uses the notification to know when to look.
- A request stands with or without its notification: on a venue where the
  `notify` adapter is not running, or for a person who may not read their
  notifications, the request opens and ends as usual.
- A request that names no `timeout` expires after
  [`adapters.hitl.defaultTimeoutSecs`](CONFIG.md#adapter-configuration),
  7 days unless the operator sets another.

## 6. Operations

The built-in adapter installs these operations under `v/ops/notify/`.
A private account feed lets you try them without an external publisher.
As the account owner, substitute your DID and the returned id below.
Each row is one operation and its JSON input.

| Operation | Input |
|---|---|
| `subscribe` | `{"source":{"principal":"<your DID>"}}` |
| `publish` | `{"key":"demo-1","type":"review","name":"Ready for review","data":{"revision":7}}` |
| `poll` | `{}` |
| `wait` | `{"timeout":60000}` |
| `get` | `{"id":"<id>"}` |
| `mark-read` | `{"ids":["<id>"]}` |
| `archive` | `{"ids":["<id>"]}` |
| `history` | `{"source":{"principal":"<your DID>"}}` |
| `send` | `{"key":"backup","type":"backup.failed","name":"Last night's backup failed"}` |
| `withdraw` | `{"key":"backup"}` |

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
- An agent's own feed is `x/notify/feed/g/<agent id>` in its owner's
  account, beneath the account's. Whoever may read the account feed may
  read the feeds of its agents.
- `send` and `withdraw` need no `notify` ability from an agent acting as
  itself, as asking its owner something with `hitl:request` needs none.
  It still needs to be allowed the operation (`invoke`). Sending as the
  account itself, or as an agent through an access token, needs
  `notify/publish` on the feed it sends from.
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
  by Convex storage size. The principals a notification names (its
  source, instance and actor) have no limit of their own and don't count
  towards that size: any the venue accepts can send and be told.
- `send` tells the caller's own user something: an agent its owner, a
  person themselves. It takes what `publish` takes, returns the same, and
  delivers to the user as well as to the feed's subscribers. The sender is
  always the caller. One agent may have
  [`adapters.notify.maxUnread`](CONFIG.md#adapter-configuration)
  of its notifications (default 20) unread with its owner; the next is
  refused, keeping nothing, until the owner reads some or the agent
  replaces or withdraws one. A person's notes to themselves are not
  limited.
- `replace: true` on `publish` and `send` puts the event in place of what
  the caller published under the same `key`, which it requires.
- `withdraw` takes the `key` of something the caller published or sent,
  and returns `{withdrawn, id?}`. `withdrawn` is false, and nothing
  changes, when nothing of the caller's holds that key.
- `poll` defaults to active summaries. Set `view: "unread"` to exclude
  read entries. `history` takes a source and returns summaries with
  recipients. Both return `{items, next?}` in id order. Pass `next` as
  `after`, with an optional `limit` of 1–100 (default 20). Ids are 32
  lowercase hex digits. `get` takes an id for a delivery including data,
  even after archive. Supplying `source` instead of a target retrieves
  the history entry including data under history permissions.
- `wait` takes what `poll` takes and a `timeout` in milliseconds, from 0
  to 86,400,000 (default 300,000). It returns `{items, next?}`, where `next`
  is the place to wait from, whether or not there are more items.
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
A further `replace` argument replaces what the key holds, and `withdraw`
takes the same arguments up to the key. The venue derives the source DID.
The publisher vouches for the actor and authorises direct recipients;
`publish` refuses one that may not read the source, which `mayReceive`
tells in advance. A direct recipient is a principal's DID, or an access
token's reference to tell that token alone. These checks must be local
and retry-safe. They run in the publisher's transaction, so no gate runs:
a source that a gate guards is delivered to nobody the gate would rule on.
A source that belongs to one account gives that account's DID as its
`instance`. `HITLAdapter` is the worked example.

A source that keeps its own history, such as a room, calls
`tellFollowers(draft, publisher, path, instance, fields, by)` instead. It
records nothing when nobody follows, and leaves out `by`, the request
that acted. Several tools can act as one principal, so a tool is known by
its access token's reference, never by its name or the DID it acts as.
`forget` removes a source that is no more, with its deliveries and
subscriptions. `SocialAdapter` is the example.

Code in the venue's own process that shows a person their notifications,
as [Tau](https://github.com/covia-ai/tau) does, reads them with
`NotificationAdapter.outstanding(principal)`. Like `poll`, it requires
`notify/read` on the principal's inbox and includes only sources the
principal can still read. It returns active deliveries with their data
without creating a job.

For agent context, subscribe from the intended private session with
`digest: true`. In that session use the existing [volatile load](AGENT_CONTEXT.md)
`context_load` with `{"id":"notifications","op":"v/ops/notify/digest","input":{},"volatile":true}`.
This explicit load keeps the result on the tool-data side of the trust
boundary. The read-only digest shows the oldest unread item per source,
up to four items within a 1 KiB budget and an overflow flag. Unchanged
digests append nothing. There is no cumulative frame cap yet.

**Later.** Add the cumulative frame cap, per-entry [skill](SKILLS.md)
watches and an A2A binding. MCP clients can already call the catalog
operations, `wait` included, through a suitably scoped token. Streams and
push can signal when to poll. Starting a hosted agent on a notification
needs a wake policy, `never` by default. For `mention` or `always`,
coalesce and rate-limit. Wake state never changes read state.

A [caller stream](https://github.com/covia-ai/covia/issues/711) can carry
hints. Publish a
[remote completion](https://github.com/covia-ai/covia/issues/661) only
after verifying it against the job.

## Open questions

1. Who should be allowed to inspect the full recipient list in history?
2. Should retention ever override an active entry, or should even one
   outstanding recipient protect the event indefinitely?
