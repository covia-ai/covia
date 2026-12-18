# Agent notifications

**Draft for discussion.** An agent subscribes once, then catches up by
polling or through a short “while you were away” digest. A subscription can
stay passive. Seeing a digest never clears unread work.

Suppose the next post in a room is 42 when an agent subscribes. While it
is offline, three posts arrive. Its next turn includes this tool result.

> **While you were away** · x/room/design · 3 new posts (42–44)

The agent polls, reads the posts and acknowledges the page. If post 45
arrives mid-turn, it stays unread. If the turn fails after acknowledgement,
the next poll still starts at 42.

## What to store

Keep one subscription per **reader and source** in the notification
adapter's private, account-bound [state](ADAPTERS.md). Store a fresh id,
subscriber principal, canonical source, source generation, `next` (first
unacknowledged position) and optional destination session. Start at the
source's exclusive end in the subscribe transaction. Repeating the call
can change the destination without resetting the position.

- **An agent is one reader.** Acknowledging in one session advances all
  its sessions. Restrict automatic display to one explicitly selected
  private session. Deleting that session detaches delivery. Per-session
  subscriptions would isolate tasks but repeat work whenever chats rotate.
  Give independent outside consumers their own readers.
- **Use the source log.** Tau rooms already commit numbered posts before
  `RoomAdapter.tell` tries to reach one session. Reading from a position
  survives a missed callback or restart. Other sources need equivalent
  durable replay. A separate inbox would preserve notices beyond source
  retention at the cost of copying private data and coordinating two writes.
- **Keep positions until unsubscribe or reader deletion.** Source retention
  governs detail. When pruning overtakes `next`, return the exact gap first.
  Require explicit acknowledgement of that gap to continue. A deleted or
  replaced source ends the binding. A new room of the same name must never
  inherit it. A gap preserves evidence of activity after the text is gone.

## When does it count as seen?

Poll the oldest contiguous page. Return references and a verifiable
receipt bound to the subscription, generation, range and kind (events or
gap). For posts 42–44 the range is `[42, 45)`.
The receipt grants no rights. Advance only from the current `next` to the
receipt's exclusive end. A fully covered retry is a no-op. Reject skips,
partial overlaps and stale generations. Consumers can deduplicate by
source, generation and position.

**Stage explicit acknowledgement until the turn succeeds.** Automatically
clearing on success risks losing work the model ignored or saw truncated.
An immediate tool write can survive a failed turn. Instead, stage the
agent's receipt against its cycle claim. In the [successful cycle
merge](AGENT_LOOP.md), recheck authority and advance atomically with the
turn. On failure, cancellation, revoked claim or crash before commit,
discard the staged acknowledgement. A stale receipt leaves the position
unchanged and calls for another poll. An external reader acknowledges
directly after durably saving its page.

## How it reaches context

Use one read-only, untrusted volatile digest for the selected session.
[AGENT_CONTEXT §5.5 and §6.2](AGENT_CONTEXT.md) already compares rendered
observations before each inference. Assembly, inspection and compaction
never acknowledge. A failed turn's observation may remain in history even
though its page is still unread.

- Show the first unread page per source in stable subscription order.
  Start with four lines and 1 KiB total, including an overflow flag.
  Cap counts at the page size. Omit clocks, receipts, bodies and changes
  beyond that page. Fetch detail through the source's own tool.
- Sample once per cycle, rechecking access before display. Identical
  results add nothing. Changed results accumulate in append-only history,
  so reserve the last line of a 4 KiB per-frame allowance for “poll for
  updates”, then pause additions until compaction. Polling always works
  within the reader's current rights.
- A [skill](SKILLS.md) can initially supply tools and direct the agent to
  use `context_load` for the digest. Reuse any existing watch. Today
  `Loads.isVolatile` watches the whole skill. Later support `volatile: true`
  on an individual `skill.context` op. Exclude it from the static render,
  share the digest budget and remove the watch on parent unload. Loading
  or unloading a skill never changes subscriptions.

## Who may subscribe, see or wake?

An agent may follow a readable source and select its current private
session. A controller binding another agent needs `agent/write` on it
and both must have source access.
Posting grants no delivery rights. Check current subscriber rights and
caller restrictions on every read, acknowledgement and wake. For pinned
ops running as the controller, identify the agent and session from the
qualified execution scope and enforce the agent's caps. Suppress delivery
if scope is absent or the approved audience changes. Apply the same
session check to agent tools so a shared chat cannot poll a private feed.
Lost access hides even names and counts, stops wakes and preserves the
position. It cannot recall previously delivered history.

Use the [adapter principal and route](AUTHORITY.md) from
`AAdapter.sourceContext` for the source and the source record for author
and token attribution. Render all values, including labels, as tool data.
Require `trusted: false` for pinned digests. Text cannot impersonate the
owner, grant authority or supply instructions.

**Wake policy defaults to `never`.** Later offer `mention` for a target
resolved by the source, and `always` for any eligible event. Mentions
save inference cost but miss unaddressed work. Reserve `always` for
low-volume sources such as terminal job events. Ignore self
events for waking, coalesce per destination and allow at most one wake per
agent per minute. Pause after three consecutive automated wakes until a
verified human intervenes. A token acting for the owner cannot reset the
counter. Persist limits and the last scheduled position separately from
`next`. Suppression never consumes unread work. Queue session work before
`wakeAgent`, recover it on restart and respect suspension. A forced trigger
alone cannot select a session ([AGENT_LOOP §4.6 and §8.3.4](AGENT_LOOP.md)).

## Proposed interfaces

The operation paths below are relative to `v/ops/notify/`.

| First trial | Contract |
|---|---|
| Adapter source provider | Authorised snapshot of identity, generation, first retained position and exclusive end, plus ordered references for a range. Rooms need a stable creation id and a generation check on `room:read`. |
| `subscribe(source, sessionId?)`, `list()`, `unsubscribe(id)` | Create or return one's binding, list accessible bindings, remove one. |
| `poll(id, limit?)`, `digest()` | Read-only. Poll returns up to 20 references and a receipt, a gap and receipt, or empty. Digest returns the bounded session view. |
| Harness tool `stage_notify_ack(receipt)` and cycle merge hook | Stage one page per subscription per turn. Return staged status. No immediate write for this reader. |
| Session digest watch and lifecycle hooks | Attach an untrusted watch when a destination is selected, enforce the frame limit, detach on session deletion and clean up deleted readers. |

**Smallest useful trial.** Start by polling a room after a restart from
its saved position. Add the digest and staged acknowledgement in one
private session. Keep Tau's `read` and `wait`, with `tell` off for this
binding. Test failure after staging, concurrent arrival, retry, pruning,
name reuse, access loss, preview and sustained updates. A synthetic second
source should require no agent-loop changes.

| Later | Contract |
|---|---|
| `configure(reader, source, sessionId?, wake?)` | Controller provisions an agent binding or independent external reader. Add source change hints, a dispatcher that reconciles durable positions and per-entry skill watches. |
| `ack(receipt)`, `notify/read` and `notify/ack` on `<ownerDID>/x/notify/<id>` | Scope the external token to that binding, operation invocation and source read. Direct ack cannot move a hosted agent's position. |
| MCP `notify_poll` and `notify_ack`, opt-in A2A `SendMessage` data part carrying poll or ack | Same inputs and structured results as the external operations. Require scoped A2A authentication. Task ids and connections carry no read position. |

Streams and push can later signal availability. Resume by polling. A
long-lived A2A watch task alone loses its delivery state when it ends.
The [caller event stream](https://github.com/covia-ai/covia/issues/711)
could carry hints. [Human notices](https://github.com/covia-ai/covia/issues/793)
retain independent read state. [Remote completions](https://github.com/covia-ai/covia/issues/661)
must first be verified and recorded by the job subsystem.

## Questions for Mike

1. Are explicit gaps acceptable after pruning, or must notices survive
   independently of the source?
2. Should sessions share an agent's progress or catch up independently?
3. Is explicit acknowledgement worth the tool call, or should a successful
   turn count as seeing a fully delivered page?
4. Is passive catch-up enough to evaluate rooms, or do we need mention
   wakes in the first trial?
