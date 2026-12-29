# Agent Context — Durable State and Assembly

The canonical contract for the durable cells from which an agent's model context
is assembled, and for the assembly itself. Every runtime uses this
representation and pipeline. Runtime-specific documents describe only their
additional lifecycle behaviour and refer back here; they do not redefine the
context state.

**Status:** Versioned append-only frame history, format-aware accessors and atomic legacy migration are implemented. §1.3 also records the wider history-navigation design for [#597](https://github.com/covia-ai/covia/issues/597); remaining work is listed in §9.1.

See [AGENT_LOOP.md](./AGENT_LOOP.md) §3.2 for the surrounding level-2 architecture, [SKILLS.md](./SKILLS.md) for skills, [AGENT_TEMPLATES.md](./AGENT_TEMPLATES.md) for how configuration is composed, [GOAL_TREE.md](./GOAL_TREE.md) for the goal-tree harness, and [OPERATIONS.md](./OPERATIONS.md) (*The `model` facet*) for what a model declares about itself.

---

## 1. Overview

Three words are used precisely throughout:

- **Inference** — one call to an LLM operation.
- **Cycle** — one transition: from an input (or a wake-up with none) through the tool loop to the final reply. One or more inferences.
- **Turn** — one message in the conversation.

Every inference is one call with one input:

```json
{
  "model": "claude-sonnet-5-6",
  "messages": [ {"role": "system", "content": "..."}, ... ],
  "tools": [ ... ]
}
```

`messages` is a **flat array of messages** in four roles — `system`, `user`, `assistant`, `tool`. Most carry text in `content`; a tool result may instead carry its typed map/vector in `structuredContent`. An assistant message may carry `toolCalls`, a `tool` message carries its matching call id and result, and a user message may carry an array of content blocks, for images and PDFs ([MODELS.md §5.6](MODELS.md)).

`tools` is part of the prompt too — section 0 of the sequence (§3.2.3): every provider serialises the definitions ahead of the messages, so they are the first bytes of the cached prefix.

So assembly is: *compute each element, in order, and concatenate*. The value of the design is not in the data structure — it is in **which elements, in what order, produced by whom**.

**The unit of submission is one inference.** Durable context is the active
frame's canonical append-only conversation plus, when caching is useful, an
immutable rendered prefix. Cached inference reuses that prefix; uncached
inference renders the current config-owned sources directly. Both
deterministically project stored conversation and append the working turn. The
runtime also retains small ambient notices and the outstanding task as
observations before submission. Explicit loads are resolved when appended; volatile loads
use the observation protocol below.

**Assembly never mutates state.** Before assembly, declarations marked
`volatile` and runtime guidance are resolved outside the lattice update and canonically rendered.
One pure atomic frame transform compares them with the frame's latest
observations, appending only changed values (or removals). Assembly receives all
state mutation as completed immutable cells; the clock is an explicit input and
never participates in observation equality. `agent:context` previews the same transform on a local
frame, keeping inspection exact without mutating the session.

This document covers that. The grammar of what an individual context entry may be lives in §6; the scope chain that decides which entries are in play lives in §7.

### 1.1 Durable context-state contract

This subsection is **normative**. It is the single definition of the
context-bearing cells stored under a session. [AGENT_SESSIONS.md](./AGENT_SESSIONS.md)
owns the surrounding session record (`meta`, `pending`, `c`, cycle and scheduling
state), while [GOAL_TREE.md](./GOAL_TREE.md) owns frame lifecycle. Those documents
refer here for context persistence instead of repeating these shapes.

The context-bearing projection of a session is:

```text
sessions[sessionId]
└─ frames                         Vector<Frame>
   └─ Frame
      ├─ description              String
      ├─ historyVersion           Long (= 1)
      ├─ history                  Vector<ConversationEntry>
      ├─ contextStart             Long (active suffix start)
      ├─ loads?                   Loads
      ├─ observations?            Map<String, Observation>
      ├─ declined?                Vector<{entries, provider?, model?, category?, ts}>  (§1.4)
      └─ renderedContext?         RenderedContext
```

`frames[0]` is the root frame and the last frame is active. A flat `llmagent`
session has only the root. Goal-tree lifecycle fields such as `status` and
`callId` may coexist on a frame; context assembly must preserve fields it does
not own.

`RenderedContext` is an optional cache projection. It exists only while the
effective model/call policy uses prefix caching, and has this exact CVM map
shape:

```text
{
  renderVersion: Long,                   // required; renderer/schema compatibility version
  tools:        Vector<ToolDefinition>,  // required; exact fixed manifest, never the task tools
  toolIndex:    Map<String, ToolInfo>,   // required; direct lookup by provider name
  baseToolStart: Long,                   // required; start of reusable operation/skill slice
  baseToolEnd:   Long,                   // required; exclusive end of that slice
  messages:     Vector<Message>,         // required; exact config-owned prefix
  head:         Long,                    // end index of the head band
  live:         Long,                    // end index of the initial live band
  labels:       String?,                 // selected label dialect
  pinnedSkills: Map<String, Hash>?,      // the version of each pinned skill in it, by load key (SKILLS.md §5.3)
  entryTexts:   Map<Long, {of: Hash, text: String}>?,  // a design for 0.14, not built: what renderers said (§1.1, Rendering an entry)
  sourceConfig: Map                      // required; declarative rebuild key
}

ToolInfo := {
  operation?:    String,                 // fixed dispatch route
  activityLabel?: String,                // omitted when equal to the tool name
  source?:       "default" | "skill" | "load", // omitted for configured operations
  ref?:          String                  // declaring skill/source when useful
}
```

`tools` is passed to the provider as-is, after the task tools the cycle offers
(§3.2.3). `toolIndex` has one key for every named
definition in that vector. Its values contain no schema: configured operations
omit `source`, activity labels equal to the provider name are omitted, and a
route-free value reserves a harness or agent-managed load name whose dispatch
lives in its unloadable load entry; load values retain `source`/`ref` so the
same owner remains active without allowing another load to reuse the frozen
name. Pinned load routes live in the lookup because a config change is their
invalidation boundary. The base range is an index into `tools`, not another tool copy; it
lets a goal-tree child reuse the common configured definitions without
scanning or resolving the parent's rendered context. Loads use their own
materialised binding grammar from §7.1 because unloadable routes belong to load
state, not to this fixed lookup.

`0 <= baseToolStart <= baseToolEnd <= tools.count` and
`0 <= head <= live <= messages.count`. Models cache by default. An explicit
`model.options.cachePrefix: false` or call-level `cache: false` makes assembly
ephemeral: the runtime ignores and removes any old `renderedContext`, resolves
and renders the current config/frame snapshot for the inference, and emits no
`cacheMarks`. The computed vectors are passed directly to L3 and discarded;
they are not application state.

When the projection exists, `sourceConfig` is not another
configuration layer and is never sent to the model from this map. It is the
exact immutable declarative config cell from which this prefix was
materialised. Both `llmagent` and `goaltree` stamp the same declarative agent
config; effective model defaults, configured-output projections and request
data are not added to it. The next inference compares its current declarative
cell with this one using structural CVM equality. Equality reuses the rendering;
inequality replaces it atomically.

The stamp lives on each frame because applicability is frame-local: a future
frame-specific declarative overlay can replace that frame's rendering without
invalidating an ancestor's prefix. Current frames normally share the same
immutable config cell, so this is structural sharing rather than independently
maintained configuration state.

`sourceConfig` deliberately precedes ambient resolution. For example, a
workspace-backed `systemPrompt` may resolve to text and a model operation may
supply a default model in the rendered output, but those resolved values are
not copied into the stamp. Ambient workspace, registry or clock changes
therefore do not reinterpret history. The clock belongs only to retained runtime
notices and audit metadata. Inbox messages, tasks and their response schemas, pending results,
conversation turns, tool results and load events likewise never enter the
stamp; they use the append-only surfaces defined below.

A `ConversationEntry`, an entry of a frame's `history`, is one of these kinds.
The field that marks the kind decides what the model gets by default, whatever
else the entry holds:

| Kind | Marked by | What the model gets by default |
|------|-----------|--------------------------------|
| `Turn` | `role` | The message (*What the model gets of a turn*, below) |
| `CompactedSegment` | `summary`, with `historyRange` | The summary, in place of the entries it covers |
| `CustomContent` (a design for 0.14, not built) | `custom`, with neither of the above | The line "Custom content shown to user" |

Two more things are designed for 0.14 and not built. A turn may carry `custom`
too: it is still a turn, and the model gets its message. And an application may give
an entry of any kind a `renderer`, an operation that says how it reads to the model
in place of the default (*Rendering an entry*, below).

```text
Turn := {
  role: "system" | "user" | "assistant" | "tool",

  // what was said or done
  content?:           Any,             // text, or any value; absent from a reply of tool calls alone
  toolCalls?:         Vector<{id, name, arguments}>,  // assistant
  id?:                String,          // tool: the call this answers
  name?:              String,          // tool: the tool called
  structuredContent?: Map | Vector,    // tool: a typed result, in place of content
  isError?:           true,            // tool: the call failed
  toolAddition?:      Vector<ToolDefinition>,  // system: tools now available
  toolRemoval?:       Vector<String>,  // system: names of tools no longer available
  providerState?:     ProviderState,   // assistant

  // where it came from
  ts?:                Long,            // milliseconds, when it was recorded
  source?:            "chat" | "request" | "toolOutcome" | "transition" | "tool",
  caller?:            String,          // user: DID of the principal that asked
  route?:             Vector,          // user: how the request came (AUTHORITY.md, Provenance)
  authentication?:    Map,             // user: in records stored before routes, in place of route
  jobId?:             Blob,            // user: the chat or request job it came from

  // about the entry
  tokens?:            {input?, output?, total?},  // assistant: usage of the call that produced it
  finishReason?:      String,          // assistant: why the model stopped, when it said
  providerFinishReason?: String,       // assistant: the provider's own word for that
  interrupted?:       true,            // assistant: the reply broke off (§1.5)
  repeatOf?:          Long,            // position of the entry a compaction repeated (§5.6)

  // a design for 0.14, not built
  custom?:            Custom,          // application content that goes with this message
  renderer?:          String           // on an entry of any kind: the operation that renders it
}

ProviderState := {
  provider: String,
  model: String,
  blocks: Vector<Map>       // opaque provider continuation blocks
}

CompactedSegment := {
  summary: String,
  turns: Long,                            // turns it stands for, through earlier summaries too
  historyRange: [start: Long, end: Long], // backward half-open range in the same frame
  created?: Long, caller?: String, jobId?: Blob   // an owner's compaction: when, by whom, in which job
}

Loads := Map<String, LoadSpec>

Observation := {
  value:    Vector<Message>,       // canonical provider value; comparison key
  messages: Vector<Turn>,          // exact copy appended to conversation
  order:    Long                   // current declaration order for compaction
}
```

**Every kind.** An entry never changes once appended (in the 0.14 design an
application can change an entry's `custom` and `renderer`, and nothing else: §1.3,
*Lattice components*). What is learnt of one later is kept beside
the history, as `declined` is (§1.4). A reader keeps fields
it does not know. Appending checks a summary's `historyRange` and no other part
of an entry's shape, so whatever writes an entry must keep to this definition. Of
the turns a runtime operation returns, those with no `role` are dropped.

**Where a turn came from.** `source` says what put it there:

| `source` | The turn |
|----------|----------|
| `chat` | A message to the session. In a session with an external agent, that agent's reply too |
| `request` | A task's input |
| `toolOutcome` | The late outcome of a tool call (§5.7) |
| `transition` | What the runtime wrote in a cycle: the agent's replies, watched values, diagnostics |
| `tool` | A tool's result |

A child frame's turns may have no `source`. A model reply is stored with
whatever other fields its model operation returned.

**What the model gets of a turn** is its `role`, `content`, `toolCalls`, `id`,
`name`, `structuredContent`, `isError`, `toolAddition` and `toolRemoval`, and
`providerState` as below. A `content` that is not text is given as JSON, except
that a user message holding a `content` list of text and image blocks gives
those blocks. A long tool failure is cut. Three other things affect what is
sent, and are never sent as they are: `caller` and `route` (or `authentication`)
make the `From` element (§1.2), `source` marks a late outcome (§5.7), and
`interrupted` adds its notice (§1.5). A declined entry is shown as its notice
(§1.4).

**Older frames.** One not yet migrated holds the same entries in `conversation`,
and its summaries hold the entries they replaced under `items`, in place of
`historyRange` (§1.3).

**Rendering an entry (a design for 0.14, not built).** The history holds what
happened, and how an entry reads to the model is decided when the context is
rendered. An entry with a `renderer`, the path of a Covia operation, reads as that
operation says. Any other entry reads as the default for its kind, in the table
above.

- **Who sets it.** Only an application that runs the venue, from Java, through the
  entry's component (§1.3, *Lattice components*): in the transaction that appends
  the entry, or later. Appending stores none, so a `renderer` in a message, a
  tool's result or what a model operation returned has no effect, and no
  operation, agent config or tool definition sets one.
- **What it should be.** A pure function of the entry: the same entry always gives
  the same text, and it reads, changes and calls nothing else. This is advice.
  Covia has no way to check it, so an application names only an operation it knows.
  It is called with no capabilities, since a pure function needs none, which limits
  what another kind of operation could reach.
- **The text** takes the place of the entry's own text: a turn's `content` or
  `structuredContent`, or a `summary`. Custom content standing alone gives a user
  message. The role, tool calls and ids stay, so a call keeps its result. The
  labels Covia adds stay too, such as who a message came from (§1.2). A declined
  entry gives its notice (§1.4) and is not passed to the operation. A reply with a
  rendered text is sent without its `providerState`, as after a change of model,
  since some providers' state holds the original text. When the operation returns
  null or fails, the default is used, and a failure is logged.
- **The text is kept** with the frame's cached rendering, never in the history:
  `renderedContext.entryTexts` maps the position of the entry the operation was
  given to `{of, text}`, the text with the hash of that entry. The operation is
  asked once for an entry, when it is first rendered, and again when that rendering
  is replaced or the entry's hash is no longer the one kept, as after a change to
  its `custom` or `renderer`. So nothing is cleared when an entry changes, as
  equality with `sourceConfig` decides for the prefix. A changed text loses the
  provider's cached prefix from that entry on: an application that wants the model
  told of a change when it happens adds an entry instead. With prefix caching off
  nothing is kept, and each request asks again.
- **A repeat.** An entry a compaction repeats (`repeatOf`, §5.6) carries neither
  `custom` nor `renderer`. It reads as its original does, found by following
  `repeatOf`, as it is declined where its original is (§1.4): the operation is
  given the original, and the text is kept at the original's position. A change to
  the original therefore shows wherever the entry is repeated.

**Custom content (a design for 0.14, not built).** An application that runs a
venue can put content of its own in a conversation, for its users to see. It goes
on a message, or stands alone:

```text
Custom := {
  type:  String,            // the application's name for what this is
  data?: Any                // the application's own; Covia never reads it
}

CustomContent := {          // standing alone, with no message
  custom:    Custom,
  ts:        Long,
  renderer?: String
}
```

- The application draws it from the entry, which `agent:history` returns whole.
  Covia's default never gives `custom` to a model, in the entry's own rendering or
  in a goal tree's ancestor context: an application that wants the model to know
  more sets a `renderer`, or says it in the message.
- The application adds either form, and may change an entry's `custom` later, as
  when a card goes from waiting to saved, through the components of §1.3.
- A message with `custom` is a turn in every way. A compaction repeats the message
  without its `custom`, which stays with the original (*Rendering an entry*, above),
  and an application showing the history passes over entries with `repeatOf`, as it
  does for any message. Content standing alone is
  not a turn: it counts as none and is no part of an exchange, and a compaction
  leaves it where it is and does not repeat it.
- Appending an entry with both `role` and `summary`, or with none of `role`,
  `summary` and `custom`, is refused.

An observation's map key is its stable declaration identity:
`config.context:<index>` or `loads:<effective-load-key>`. `value` excludes
timestamps and other ambient audit fields. `messages` contains those fields and
is the exact immutable vector whose entries were appended. Compaction removes
the index from the frame, and the entries it appended stay in the history; the ordinary pre-inference observation pass then resolves current
values and establishes a new baseline. This index is application state in the
frame lattice cell, not a Java-side cache or a second transcript.

The provider projection retains the provider fields on `Turn` and removes its
framework/audit fields. `providerState` is optional and absent from legacy
records and replies that need no continuation. Agent/session code preserves it
without interpretation. A provider edge may restore it only when both
`provider` and `model` match the current inference; other providers, model
changes, malformed state and unknown block types ignore it. Which providers
use it, and for what, is in [MODELS.md §5.4](MODELS.md): for Anthropic, signed
and redacted thinking blocks on all assistant turns, including final answers and
signed blocks with empty text, however many a reply opens with, each as it
came. It is not assistant content and is not duplicated in `renderedContext`;
`agent:history` returns it with the rest of the stored entry and the legacy
`agent:sessionRead` leaves it out. Compaction leaves the original entry, with it,
where it is in the history; neither the summary nor a repeated answer carries it.

The entry grammar for `LoadSpec` is §6; §7 defines the runtime ownership stamps
and scope-chain semantics. This document deliberately defines each of those
once rather than copying their field tables here.

The representation has these invariants:

1. Provider input is always
   `taskTools ++ initial.tools` plus
   `initial.messages ++ render(active conversation) ++ workingTurn ++ inferenceTail`,
   where `taskTools` are the task tools the cycle offers (§3.2.3), if any.
   With caching, `initial` is the applicable `renderedContext`; without it,
   `initialise(spec)` produces the same shape ephemerally. The active conversation
   is the history from `contextStart` on (§1.3). History remains
   the sole durable transcript; there is no hidden cache object or second transcript.
2. With caching, equal `sourceConfig` reuses the exact persisted `tools`, `toolIndex` and
   `messages` cells. A missing or unequal stamp causes the next inference to
   replace `renderedContext`; a config-driven replacement leaves conversation
   and both loads tiers unchanged. Without caching, no stamp is consulted or stored.
3. Ambient mutation never invalidates a cached rendering. An explicit
   same-config reload clears `renderedContext`; a declarative config change makes
   it inapplicable by equality. Ephemeral assembly has no invalidation concept:
   it simply resolves the current snapshot on each inference.
4. History changes only by appending entries (and, in the 0.14 design, by an
   application changing the `custom` or `renderer` of one: §1.3, *Lattice
   components*). Compaction appends too: a summary
   that names the range it replaces, then the exchanges it keeps (§5.6). It also
   moves `contextStart` to the summary, clears
   `renderedContext` and the old observation baseline, and invalidates the
   derived fields of active agent-managed loads. The next inference then uses
   the ordinary initial-load path to materialise a new prefix from current sources.
5. A volatile declaration persists in its owning config/loads tier. Before each
   inference it is resolved and compared with `frame.observations`. Equality is
   a no-op. A change atomically updates the observation and appends its exact
   messages; absence, error, recovery and removal are values/transitions rather
   than reasons to leave a stale observation current.
6. Readers preserve unknown map fields. A changed `renderVersion`, or a legacy
   `renderedContext` without the current version and required `sourceConfig`,
   `tools`, `toolIndex`, tool-range fields or `messages`, is treated as absent and upgraded by
   the next cached materialisation; an uncached inference removes it.
7. Resolution and rendering happen before a lattice mutation. Persistence
   associates all completed immutable observations and their conversation
   messages in one non-blocking atomic frame update; lattice state remains the
   only application state.

### 1.2 Instruction labels and data boundaries

Labels are for **instruction and diagnostic blocks**, not for untrusted loaded data. Operator-trusted context and skill bodies use them in `system` messages. Data has a stronger interface: an injected assistant tool call followed by a provider-native `tool` result whose `structuredContent` carries source, label and content/error/absence. Adding textual wrappers around the same data duplicates metadata, costs tokens and blurs the security boundary.

The label renderer therefore handles only blocks that genuinely travel as instructions or requests, in one of three dialects chosen by the model's declared `labels` option: `bracket` (the default), `xml` or `header`:

| Element | `bracket` (default) | `xml` | `header` |
|---------|---------------------|-------|----------|
| Skills index — one line per skill, `(loaded)` against those in context | `[Skills]` | `<skills>` | `## Skills` |
| Pinned skill — no unload handle | `[Pinned skill: <name> — <source>]` | `<pinned-skill name="…" source="…">` | `## Pinned skill: <name> — <source>` |
| Agent-loaded skill — the path is its unload key | `[Loaded skill: <name> — unload key: <path>]` | `<loaded-skill name="…" unload-key="…">` | `## Loaded skill: <name> — unload key: <path>` |
| Trusted operator context | `[Pinned context: <label>]` | `<pinned-context label="…">` | `## Pinned context: <label>` |
| Late system message (§3.2.1) | `[system: …]` | `<system>` | `## System` |
| Compacted conversation segment (assistant memory): the first and last turn it stands for, by position in the frame's history, so `agent:history` can read exactly those back | `[Compacted: turns <from>–<to>] <summary>` | `<compacted from="…" to="…">` | `## Compacted: turns <from>–<to>` |
| In place of an entry a model provider declined (§1.4): always this text. A tool result and a summary hold the text without the label | `[Declined] A message here was declined by the model provider and is not shown.` | `<declined>…</declined>` | `## Declined` |
| After a reply that broke off (§1.5): always this text | `[Interrupted] The reply above broke off before it was finished. The user may have seen it as it stands.` | `<interrupted>…</interrupted>` | `## Interrupted` |
| Ancestor context (goal tree) | `[Ancestor Context]` | `<ancestors>` | `## Ancestor context` |
| Tool-failure diagnostic | `[Tool failure: <name>] <reason>` | `<tool-failure name="…">` | `## Tool failure: <name>` |
| Who a turn comes from (COG-20 §4): before every incoming user turn with a recorded caller except the owner's when where it came from has not changed (When it appears, below); its provenance text, worded for the agent | `[From <who> via <adapter> (<text>); acting as <who> via <adapter> (<text>) …]` | `<from>…</from>` | `## From …` |
| The same, for a turn recorded before routes named where they started | `[From: <relationship> <principal> — <adapter> <name> of <owner>: caller <did>, sender <id> @<handle>, <kind> chat <id>, thread <id>, space <id> — …]` | `<from principal="…" relationship="…"><via adapter="…" name="…" owner="…" caller="…" sender="…" handle="…" chat="…" chat-kind="…" thread="…" space="…"/>…</from>` | `## From: …` |
| Outstanding task | `[Tasks assigned to you]` | `<tasks>` | `## Tasks assigned to you` |
| Empty-state signal | `[No pending tasks, messages, or job results. …]` | `<no-input>` | `## No input` |
| Budget warning | `[Context budget] <pct>% …` | `<context-budget>` | `## Context budget` |
| Unavailable tools | `[Configured tools unavailable in this session. …]` | `<unavailable-tools>` | `## Unavailable tools` |
| Current date | `Current date: <date> (<zone>).` | `Current date: <date> (<zone>).` | `Current date: <date> (<zone>).` |

A block is its label followed by its body; in `xml` the body is followed by the closing tag. A one-line element — the date — is a line in every dialect. Fields interpolated into an instruction label come only from operator configuration or validated runtime metadata and are escaped for the chosen dialect. Labels on untrusted declarations remain data fields in tool results.

**What the agent sees.** The element is the turn's provenance text worded for
the agent ([AUTHORITY.md](AUTHORITY.md#provenance-text)): where the request
started and each handover that carried it, each principal named as the agent
would refer to it, rendered from the stored turn, the agent's identity and
the wording of the adapters that wrote its records, which depends on the
record and the reader alone, so a turn reads the same every time; loading or
unloading an adapter that words its records changes how they read, once:

```
[From user did:key:…bob via auth (signed in, transport http); acting as your owner via user (admin/sudo)]
[From sibling agent g/planner via agent]
```

How far to trust each source is for the agent's instructions to say, not the
element (#405); the standard templates' instructions say it
(AGENT_TEMPLATES.md §6). A sibling agent is named as one so that its message
is not taken for owner approval, and a token's principal is its issuer, not
the unknown holder presenting it.

**When it appears.** An element precedes every incoming user turn with a
recorded caller, except the owner's when where it came from has not changed:
a turn whose route names the owner and no one else, and is the previous
incoming turn's route or, at the start of the conversation, one direct start.
So the owner chatting directly carries no element; a conversation the owner
holds over one HTTP login or access token carries one, before its first
message; and the owner's turn after any change of route carries one,
returning after another source included. Assistant replies and tool messages
do not change the previous incoming source.

Every other source repeats its element on every turn, even when its caller
and route are identical to the preceding turn: sibling agents, other users,
anonymous callers, a route that passed through anyone else on its way to the
owner, such as `admin/sudo`, and the agent's own late results. Each fire of a
scheduled event records when it was due, so no two share a route. Resumption
keeps the original route and adds no ingress record. A route recorded before
routes named where they started establishes no continuity. A legacy turn
without a recorded caller has no source label and breaks continuity;
generated notices and tool results have their own labels or roles, not an
implied owner source. An agent on Claude Code receives the same line at the
front of its prompt ([AGENT_SESSIONS.md §2.2](./AGENT_SESSIONS.md#22-external-agent-sessions)).

**Turns recorded before.** A turn whose route does not name where it started
keeps its earlier label wording: its
caller's relationship and DID, then one segment per step, with the step's
adapter, its name, whose it is when not the owner's, a callable's caller, and
a binding's sender id and handle, chat, thread and space. A turn stored before
routes carries its channel's `authentication` record, and renders as that
binding's step would; a route that cannot be read shows as an `unreadable
route step`.

The `From` principal is omitted for `self`, `owner` and `anonymous-owner`:
the relationship already identifies them. Other callers retain their principal,
and channel fields remain available when present. This affects only what the
model sees, never the recorded caller or whether the element appears.

`bracket` is cheap in tokens, reads naturally in logs, and is plain text. `xml` marks where an instruction block ends as well as where it begins. `header` suits models whose guidance favours markdown sections, at the cost of competing with headings inside an instruction body. A model that benefits from either alternative opts in on its asset. The dialect is fixed for a persisted context; changing it rebuilds the prefix deliberately.

**Prompt-injection boundary.** Trust and lifetime are independent: `pinned` says who owns/removes an entry; `trusted` says whether its resolved bytes have instruction authority. Untrusted values stay under `content` in `structuredContent`, alongside sibling provenance fields, and the edge preserves the native call/result boundary. A provider that accepts only textual tool content receives canonical JSON in the `tool` role; it is never flattened into instruction text. Only an operator declaration can admit ordinary context as trusted. A skill body is also instruction because `skill_load` explicitly selects a trusted skill asset; data bundled by the skill still travels as a tool result. This is defence in depth, not a security decision delegated to the model: capabilities and dispatch checks remain authoritative even if the model follows malicious text.

---

### 1.3 Append-only history and active context (#597)

**History is append-only; context is a selection; rendering is pure.** This
section says how the history of §1.1 is kept, selected and read. The shapes are
those of §1.1. It does not require full execution replay.

**History.** Retained history consists of ordered, append-only sequences of
immutable entries (in the 0.14 design, immutable but for an application's `custom`
and `renderer`: *Lattice components*, below). Original messages, tool
calls/results, recorded context inputs and summaries remain accessible after
compaction. Summaries are
distinct entries with explicit references to the history they cover; a reader
never has to infer summary provenance from rendered text. Positions are scoped
to a history/branch and remain stable through append and compaction. Neither a
timestamp nor an entry's content hash alone identifies its occurrence.

**Frame ownership.** Each frame owns its scoped history and active context
selection. A child frame's sequence is separate from its parent's sequence:
the parent records the invocation and result, with a reference through which
the child's history can be inspected. Removing a completed child from the
active execution stack must not remove its retained history. A sub-agent with
its own session remains a separately owned conversation; following a reference
does not bypass the target's access policy. A session-wide history registry is
not required by this logical model.

```text
root frame
  append-only history
    user message
    child invocation -> retained child frame
                          its own history and active selection
    child result
    assistant reply
  active selection
  loads / observations / renderedContext
```

The live selection extends from a starting position to that frame's current
history end; an immutable read/render snapshot fixes the end and any child
ranges it reads. Summary coverage stores fixed ranges. Resolved current inputs
and existing rendered prefixes remain attached to their context as before.
History appends and selection updates must share the existing session update
and execution-epoch fence.

The agreed selection fields are:

```text
Frame
  historyVersion: Long (= 1)      // storage format; independent of renderVersion
  history: Vector<ConversationEntry>   // complete append-only sequence (§1.1)
  contextStart: Long              // first entry included in current model context
  description, loads?, observations?, renderedContext?, ...
```

`0 <= contextStart <= history.count()`. The active conversation is the suffix
`[contextStart, history.count())`; equality with the history end selects an empty
conversation. "Included" is a rendering selection, not execution status,
relevance or user visibility. Completed tool exchanges can remain selected.
The boundary must preserve valid native exchanges, including tool-call/result
pairing. Selection validates numeric bounds. Compaction selects the summary
appended after the previous selection, with the repeated kept exchanges that
follow it; migration retains that exact selection, including native tool
exchanges.

The selection reader supports this shape and legacy `conversation` frames.
`history` and `contextStart` must appear together and cannot coexist with a
legacy `conversation` field. Invalid or ambiguous selections fail rather than
silently selecting another range. New frames use `historyVersion: 1`.
Legacy frames remain readable and writable through the same accessors until
conversion. Unversioned prototype history frames are accepted and stamped with
version 1 on migration; unknown explicit versions are rejected.

A summary at position `p` stores `historyRange: [start, end]` with
`0 <= start <= end <= p`, its original summary, logical turn count and provenance.
Only backward references are valid, so summaries cannot form cycles. Legacy
segments instead store an exact nested vector under `items`. Migration emits
those archives first and then their referencing entries, preserving each
selected range's order. There is no second canonical transcript. Retained-child
references and the broader navigation contract below remain future work.

**Conversation and internal activity.** User messages and user-facing replies
form the main conversation, with references to internal activity in their
chronological positions. Ordinary tool loops, subgoals and sub-agent work have
child history sequences. Grouping an ordinary tool loop as internal activity
does not by itself create an execution frame with independent context or
lifecycle; that grouping's storage shape remains to be specified. Each child
retains its relationship to the parent
activity/call and remains discoverable after execution finishes. A running
child appends to its own sequence through a stable reference; it does not
require rewriting a growing embedded vector in an earlier parent entry.
Existing cycle records already retain child activity; the implementation should
connect retained records rather than introduce an independent duplicate
transcript. Append-only describes ordinary session evolution, including
compaction and context reset; it does not override explicit deletion or access
policy.

Audience/provenance classification is mandatory independently of rendering:
user-facing replies, internal assistant text, tool output and child-agent
activity must remain distinguishable. An `assistant` protocol role does not
prove that text was communicated to the user, and a tool result carried by a
provider's `user` role is not a human message. Expanding activity in an inspector
does not reclassify it as a conversational reply; user-facing classification
does not claim that the user actually read it. This distinction is separate
from access policy and must survive history projection and summarisation.

**Active context.** A frame selects the history it currently presents to the
model and holds the immutable resolved configuration/context inputs needed to
render it. Conceptually:

```text
active context = history reference + selection + resolved inputs + rendering profile
```

Selection is initially contiguous within each sequence: a history reference
and a half-open range `[start, end)`. Child histories have their own positions
and ranges; nesting does not require disjoint selection in the parent.
Public history references must not expose legacy nested archive paths. Reading
an immutable snapshot fixes the end position of each selected sequence,
including children resolved for that view, even while live execution appends.
Coverage/reference encoding and nested-activity storage remain to be decided.

A mutable source reference such as `w/prompt` is a declaration, not a resolved
rendering input. Resolution captures the actual prompt text, tool definitions,
loaded values and effective rendering options before rendering. Source reads,
capability checks and volatile observation resolution remain outside the pure
renderer. A source change affects rendering only through new explicit inputs.

**Pure rendering and prefix stability.** For a fixed renderer/profile, equal
selected history and equal resolved inputs produce exactly equal tool and
message vectors. Rendering performs no source reads, state writes, clock reads
or random ID generation. Working turns and runtime notices are explicit
inputs; changed notices extend the committed prefix instead of replacing its tail.
`renderedContext` may memoise the result, but recomputing from the same inputs
must give the same result. Disabling provider caching does not relax purity;
resolving fresh sources produces new inputs rather than changing the rendering
of existing inputs.

Purity alone is insufficient for caching. While the selection's starting point,
resolved initial inputs and rendering profile remain unchanged, extending the
selected history must preserve the previous committed message vector as an exact prefix and
leave the initial tool vector unchanged. Rendering must not re-budget, reorder,
renumber or re-summarise earlier entries. Compaction, explicit reload and
configuration/profile changes are deliberate context replacement boundaries.
Provider adaptation must preserve these guarantees at the reusable wire prefix;
this does not guarantee that a provider will retain or hit its cache.

**Native continuation rendering.** Nested storage is rendered into the
provider's native ordered message/tool stream by default. The current agent's
tool-loop activity expands in place, preserving call/result pairing, IDs,
order and applicable opaque provider continuation data. A sub-agent's private
execution history is not automatically expanded into its parent's prompt;
the parent ordinarily sees the invocation and result. Internal activity must
not be flattened into ordinary assistant prose or an arbitrary JSON transcript
in place of native tool events.

The model also needs an explicit delivery rule: internal working text has not
been communicated to the user. The existing final-reply notice (§3.2) supplies
that distinction for conversational turns. Nesting alone cannot convey it
after native rendering. Historical activity may instead be rendered as
explicitly identified memory at a compaction/context replacement boundary, or
as classified reference data returned by an inspection tool. Rendering choice
belongs to the context's fixed rendering profile; completing a tool loop must
not silently collapse or remove its earlier messages on the next inference.
Any change to delivery instructions is separate from storage migration.

**Compaction.** Append a summary referencing the covered history, then repeat
the kept exchanges after it (§5.6), and select that summary and subsequent
entries for the active context. Original entries remain at their original
positions, rather than moving into nested `items`; each repeat names its
original's position (`repeatOf`). For example, compacting a frame's active
selection of exchanges A, B, C and D while keeping one:

```text
history before:  A B C D
context before:  initial inputs + A B C D
history after:   A B C D S D'    (S summarises A..C; D' repeats D's messages and answer)
context after:   initial inputs + S D'
next append:     A B C D S D' E
next context:    initial inputs + S D' E
```

The summary append and selection change are published atomically against the
covered snapshot. Concurrently appended entries must not be lost or silently
treated as covered by the summary. Initial inputs may also be refreshed at this
explicit boundary, as they are today. Repeated compaction appends another
summary with coverage references; it does not nest or rewrite previous history.
Summaries remain assistant memory, without acquiring instruction authority.

Coverage names the fixed range of the active sequence replaced by the summary.
That range may contain earlier summaries or child-history references; originals
remain reachable transitively. It describes what was summarised rather than
enumerating every original turn again. The represented turn count includes
original turns covered through earlier summaries, not just the number of
entries in the immediate range. Summary text must distinguish internal findings
from information communicated to the user. Coverage metadata and audience
classification do not implicitly change the existing rendered summary message.

**Discovery and branching.** One policy-aware reader navigates the retained
sequences, summaries and child histories, including archives of the caller's
current session. Views may select different authorised fields, but share entry
identity, ordering and provenance. Bounded navigation must reach every visible
entry and every part of an oversized entry. History inspection does not change
the active selection; recalled material enters an agent's context as a new tool
result. Reader output is a versioned contract independent of storage layout.

The current compatibility work supports existing callers through the existing
format-aware accessors; see the replacement table in
[AGENT_SESSIONS.md §5.2.1](./AGENT_SESSIONS.md#521-embedded-callers-and-storage-compatibility).
Existing callers do not need a new REST operation or adoption of the preview
reader below. Oversized-entry navigation and broader policy-aware projections remain proposed work in
[#597](https://github.com/covia-ai/covia/issues/597) and
[#461](https://github.com/covia-ai/covia/issues/461), not prerequisites for this
storage migration. An embedder may use Java accessors directly; not every
accessor needs an HTTP counterpart.

**Preview Java API.** `ConversationHistory.open(frame)` captures an immutable,
validated frame-history snapshot. Legacy archives are normalised in memory;
no migration is published and cached context is untouched. `size()` includes
retained history outside the active selection; `contextStart()` captures that
selection's start. `read(start, end, limit)` returns complete entries within
`[start, end)`, limited by entry count. The page's `next` is its exclusive end;
continue with `read(page.next(), page.end(), limit)` on the same snapshot until
`hasMore()` is false. `coverage(position)` returns a summary's half-open range
or null for an ordinary entry. Following coverage is explicit, not automatic
expansion. Live appends and compaction do not change an existing snapshot.

This preview may change before stabilisation. It does not replace the existing
compatibility accessors. It returns raw entries, including tool activity,
unfinished turns and provider continuation data; hosts retain their
authorisation. `agent:history` is its authorised tool surface.
Entry counts do not bound bytes or tokens. Opening may inspect the entire frame
history; subsequent page reads use immutable vector slices. There is no external
cursor registry, child-history navigation or REST endpoint in this preview.

**Lattice components (a design for 0.14, not built).** Covia's lattice components
stop at `Session` today. Below it a frame is a plain value: the functions of
`GoalTreeContext` take and return whole frames, each caller builds its entries as
maps, and a cycle puts back a whole frame it holds. So nothing checks an entry's
shape, an application has only `Session.appendRootTurn`, and an entry changed while
a tool runs makes the reply fail as a rewrite of history.

An entity is a collection and its entries
([GRID_LATTICE_DESIGN.md §4.6](GRID_LATTICE_DESIGN.md)), so a frame and the
entries of its history become two components. Each is made on its parent's cursor
and holds nothing else, so it works alike on a live session, in a transaction and
on a frame held as a local value, as a run with no session holds one:

| Component | Reached by | Reads | Changes |
|-----------|------------|-------|---------|
| `Frame` | `Session.frame(depth)`; the root frame, at depth 0, holds the conversation | `size`, `contextStart`, and a snapshot to page through (`ConversationHistory`) | `append(entry)`, which gives the entry's position; `compact`; the runtime's changes to the frame's other fields |
| `HistoryEntry` | `Frame.entry(position)` | its kind and the fields of §1.1 | `setCustom`, `setRenderer` |

- **The frame holds its history.** The history is the frame's own vector, and
  `append` is one update of the frame. Compacting changes `contextStart`, the
  loads, the observations and `renderedContext` with the history (§1.1, invariant
  4), so the frame is the smallest component that holds all that its operations
  change. The vector may move to a Convex component for a list or vector, once
  Convex has one; the operations here stay as they are.
- **One place for the definition.** `HistoryEntry` builds each kind of entry and
  says what is wrong with one that §1.1 does not allow, and `append` refuses that
  one. The rules now in `GoalTreeContext` for appending, compacting and migrating a
  history move into `Frame`.
- **One way to write.** The runtime makes its own changes through these operations
  too, each on the frame as it then is. No caller puts back a frame it read
  earlier, which would refuse or lose a change made meanwhile, so the check that a
  frame put back keeps its retained history (*Storage migration*, below) goes.
- **What happened never changes.** `custom` and `renderer` are the application's
  and can be set later. Nothing else of an entry can, and none is removed or moved.
  `HistoryEntry` is bound to the entry's own place in the history, and each setter
  is one update of that entry alone: a text kept for it stops being used because
  the entry no longer equals the one it was made from (§1.1, *Rendering an entry*).
  An entry a compaction repeats carries neither, so setting one on it is refused:
  they are set on its original.
- **Only `setRenderer` sets a renderer.** `append` stores none, whoever calls it
  (§1.1, *Rendering an entry*).
- **The session's part.** `Session` makes its frames. An entry added to the root
  frame is counted in the session's `meta` in the same update, and a cycle makes its
  changes under its claim on the session.
- **Depth.** A goal tree's child frames come and go, so a `Frame` at a depth other
  than 0 is whichever frame is then at that depth. Only the runtime, which adds and
  removes them, uses one.
- **Transactions.** Both work inside a transaction, so an application saves an entry
  and its own record together (`User.transact`).
- **While a cycle runs,** an application's entry is added at once, as at any other
  time, and `append` gives its position: content that a tool call is waiting on is
  in the history while the call waits. It is not input for the agent, so it does
  not wait in the session's `pending`, which holds what a later cycle is woken for.
  The history keeps the order of arrival. An entry that lies between a tool call
  and its results is given to the model after those results, since a provider
  takes a call's results directly after the call. A frame's own model is not called
  between the two, as a cycle closes a call left open before it calls the model
  again, so nothing the model was already given is reordered (*Pure rendering and
  prefix stability*, above). `setCustom` and `setRenderer` take effect at once.
- **No new paths.** A read by path gives the stored values as it does now, and no
  path operation changes a history.

Immutable sequence prefixes and active context inputs can be shared by future
forks, with independent appends after the branch point. History access or a
branch reference does not grant execution authority. This foundation does not
define how to copy running jobs, pending tool exchanges or other execution
state; the existing `agent:fork` continues to create fresh sessions.

**Storage migration.** `GoalTreeContext.migrateFrame/migrateFrames` are pure,
idempotent transforms. The normal cycle claim converts all frames in the same
session CAS that fences the old executor; pending input is drained only after
successful conversion. `Session.migrateHistory` also supports an idle
session with an exact expected frame snapshot. Busy/stale snapshots do not
publish, and malformed data or unknown versions leave the entire session,
pending input and epoch unchanged. Completed cycle snapshots need no eager
rewrite: readers accept both formats. Frame publication rejects replacing an
already-retained prefix or downgrading its format.

**Rollout:** deploy a compatible SDK transcript reader and frontend first, then
the venue. Clients must consume the SDK's `AgentSession.conversation`, not
inspect `frames[].conversation`. Back up the venue store before upgrading.
An old venue binary cannot write migrated history; rollback requires restoring
that backup or retaining the new reader/writer. Never run old and new writers
against the same store. Migration is local to the venue's existing single-writer
session authority; it introduces no new cross-venue merge protocol.

Migration changes history storage and translates selection references only.
It must preserve the current selected context, resolved inputs, rendered
messages and tool definitions exactly. It must not refresh sources, clear
`renderedContext`, increment the renderer version or force a prefix rebuild.
This applies to ancestor context as well as the active frame: the current
ancestor renderer exposes the selected conversation through `CellExplorer`,
so changing its structure can change prompt bytes even when its active-frame
rendering is equivalent. Equality of model input before and after conversion
is a migration requirement, not a best-effort optimisation.

**No full replay requirement.** Deterministic rendering applies to supplied
inputs. It does not require retaining every historical configuration, initial
tool manifest, inference tail or context selection, reproducing every past
model request, replaying external side effects, or resuming at arbitrary past
execution points. Retained conversation and compaction history must remain
complete without becoming a sequence of full execution checkpoints.

### 1.4 Entries a model provider declined

A provider that declines a call declines it again for as long as the content
that caused it is sent. The previous call was answered, so the cause is among
what the conversation has gained since. When a call fails as declined
([MODELS.md §5.3](MODELS.md#53-inference-options-and-upstream-support)), the
runtime marks those entries: the cycle's input when its first call is declined,
the tool results when a later one is, and with them any context the venue
appended or summary a compaction wrote in between. An assistant entry is never
marked, so every tool call keeps its result. The declined call is not retried;
its task or chat fails ([AGENT_LOOP.md §3.4](AGENT_LOOP.md)).

History is append-only, so the entries are unchanged and the frame records the
mark:

```text
Frame
  declined?: [{entries: [position, …], provider?, model?, category?, ts}, …]
```

Each position is an entry's in the frame's history, and an entry a compaction
repeats is declined where its original is. The mark lasts as long as the
session, whichever model it runs on later.

**What a model is shown.** Every rendering of history for a model shows the
fixed notice of §1.2 in place of a marked entry: a cycle's calls, `agent:query`
and `agent:summarise`, a subgoal's ancestor context, and `agent:history`,
`agent:sessionRead` and `agent:sessions` when an agent reads. A message keeps
its sender's `From` element, a tool result its call, and a summary the turns it
names. Entries the venue wrote next to a declined message do not repeat the
notice.

**What a person is shown.** Anyone else reading the history gets each entry as it
was sent, with `declined: {provider?, model?, category?, ts}` on the marked ones.

**Loads and watched context.** A load the agent made in marked entries
(`skill_load`, `context_load`, `more_tools`) is undone: the tools it added go,
no later rendering or compaction loads its content again, and the agent may load
it again itself. Runtime notices, and watched values declared by the config or
with the session, are observed afresh by the next call, so the agent does not
lose them. A value the agent was already watching stays hidden until it changes.
Pinned context that is not watched is in the frame's rendered prefix, not its
history, so it is never marked; a provider that declines that declines every
call until the operator changes it.

### 1.5 Replies that broke off

A reply is shown while it is written ([AGENT_LOOP.md §2.6](AGENT_LOOP.md#26-live-events)),
so when its model call fails part-way, or its turn is stopped
([AGENT_LOOP.md §2.5.2](AGENT_LOOP.md#252-stopping-one-turn-or-one-call)), someone
may have read the beginning. That text is kept as an assistant entry with
`interrupted: true`, and the task or chat fails with the reason, or ends as the
stop says. Only text is kept: a tool call that had not arrived whole
is dropped and never runs. A failure before any text leaves no entry.

A model is shown the text as its own reply, followed by the fixed notice of §1.2
as a user message, so that it stays beside the reply on every provider. A person
reading the history gets the entry with its `interrupted` mark. The entry does
not count as an answer when a later call is declined (§1.4).

---

## 2. Design goals

1. **One assembly, every runtime.** The order is defined once. A runtime chooses *what it puts in*, never *where it lands*. Divergence should be impossible to express, not merely discouraged.

2. **Cache-efficient by construction.** When enabled, the materialised prefix
   is reused byte-for-byte and only a small set of explicit operations may
   rebuild it (§3.1). The canonical conversation is append-only in every mode.
   When caching is disabled there is no projection to maintain: initial context
   is rendered for the request and discarded.

3. **Maintainable: sections are functions.** Each section is a function of the Spec returning messages. It can be read, tested and changed alone. Assembly is a mutable accumulator that knows only *append*, *mark* and *bytes so far* — it holds no subsystem knowledge.

4. **Different agent setups supported by input, not by forking the pipeline.**
   goaltree renders a frame stack and records a frame's goal as its opening user
   turn; llmagent renders a single session frame. Both use the same outstanding
   root-task slot and hand the assembler a `Spec`.

5. **Flexible over providers**, to support the quirks of different LLMs. Sections never know which provider they are writing for. The facts about a provider that change how a prompt must be shaped or sized — whether it has a system role, whether a prefix is cached, how much context is appropriate — are declared as data on the model's operation asset (the `model` facet) and applied at the edge (§3.5) — or, for the label dialect, by the one renderer (§1.2). The assembler emits output legal for every declared provider; adding a provider means declaring its facts, not branching in a section.

---

## 3. The section sequence

### 3.1 Stable prefix and cache boundaries

There is no separate cache lifecycle object. When prefix caching is enabled,
the active frame owns the `RenderedContext` defined in §1.1: a declarative
source-config cell, fixed tool vector and config-owned message vector. The
config cell is provenance, not a cache epoch: ordinary CVM equality decides
whether the rendering still applies. When caching is disabled, the same render
is computed from the current `Spec` for each inference and discarded. In both
cases the frame's separate conversation vector records later events in the
order the model sees them:

```
taskTools + initial.tools + initial.messages + render(conversation) + workingTurn + inferenceTail
```

All components are immutable CVM cells. Committing a cycle appends its canonical
turns to `frame.conversation`; it never copies them into an initial render.
Cached assembly reuses equal-config vectors exactly and does not revisit their
ambient sources. Ephemeral assembly resolves the current sources and tool
catalog for the call because there is deliberately no retained projection.
Both modes project stored conversation deterministically.

No parallel cache-key system is needed. Compare successive tool vectors with ordinary Convex equality; when they are equal, locate the reusable message prefix with the vectors' common-prefix operation. Both are hash-accelerated by the CVM representation. If the tool vectors differ, the reusable provider prefix starts at zero and the change must have been an explicit rebuild. Tool-call ids required by a provider are persisted transport references pairing a call with its result; they are not cache identities and are never regenerated while replaying a call.

Determinism applies when the venue renders a cell: tool and entry order comes from canonical declared/load order, structured data uses the canonical renderer, and inference-local clocks, registry iteration order, random synthetic ids and byte counts never enter that rendering. Provider-returned call ids are conversation data and are persisted verbatim rather than regenerated. Given equal starting vectors and an equal appended change, rendering produces equal result vectors.

**Cache boundaries** are indices into this representation. `cachePrefix`
defaults to true. When enabled, the edge may mark the end of the initial head,
`messages` as it stood when the cycle began, and `workingTurn` as it grows. Each
mark is the band's last message, a system message such as a loaded skill's body
or a runtime notice included, so that message is cached when it is first sent;
the leading system messages and the inference tail are never marked. A provider
that cannot mark a system message carries the mark as near as it can
([MODELS.md](MODELS.md) §5.3). An explicit model-level
`cachePrefix: false` or call-level `cache: false` omits the marks and the durable
projection together. A provider may ignore canonical marks or impose a smaller
breakpoint limit, but it must not change logical order to accommodate them.

Equivalent new sessions share the instruction prefix when their tools,
configuration and initial instruction sources are equal. Internal owner DIDs
are not rendered for `self`, `owner` or `anonymous-owner` relationships; the
recorded caller and all authority checks are unchanged. The session handle
appears in retained runtime guidance, never the initial head. Personal context values
remain in their own context exchanges and are not made equal to obtain a hit.
A materialisation from an older renderer version is rebuilt once, preserving
canonical conversation and loads; the current version, 3, keeps session
handles out of the head and the task tools out of the tools.

The Anthropic edge marks the final leading system block. With equal tools and
equal leading instructions this is an identical cacheable prefix across sessions
and owner accounts; changed instructions or tools legitimately invalidate it.
Wire equality establishes eligibility, not a provider cache hit: retention,
minimum size, cache scope and simultaneous cold starts still matter. Measure
sequential cold/warm requests separately from parallel cold starts.

Only an intentional prefix rebuild invalidates earlier cells:

- explicit compaction or conversation reset;
- a hard security removal that must make old content absent rather than merely inactive;
- any change to the composed declarative agent config. The rebuild renders from that config, its configured sources as they now read and the loads the conversation does not already hold (§3.2.3), so while those sources are unchanged a change the prompt does not read, such as a sampling field, rebuilds an identical prefix and the provider's cache still applies. The exception is a prefix built by `agent:reloadContext` after loads, which also holds the loads the conversation holds;
- an explicitly requested renderer/schema migration.

**Reloading a value is not rebuilding the prefix.** Reloading agent-managed context, a skill or an operation result appends another load event, even for the same key. The newer result is closer to the reply and becomes the current value; the older one remains honest stale history. This is how models already experience repeated tool reads, and it preserves the full cached prefix in the usual case. Source mutation alone does nothing to a non-volatile snapshot. A declarative config change makes the config-owned rendering inapplicable on the next inference. `agent:reloadContext` is deliberately different: it clears the prefix when config is equal, and the next inference builds it as a frame's first build does, from current configured sources and every load, preserving conversation/loads exactly.

**Test contract.** In cached mode, equal declarative config reuses the exact
materialised tool/message cells despite ambient changes. In uncached mode no
`renderedContext` or `cacheMarks` exists and the next inference sees the current
ambient source value. In either mode, an unchanged watched value leaves
the whole frame cell identical; a changed value appends after the existing
conversation without changing any prior cell; and changed config or an explicit
rebuild is required for an earlier config-owned prefix to change. Tests do not pin content merely to exercise
rendering. When fixed rendered content is unavoidable, they use a production
constant or the same production helper that creates it, never a hand-copied
duplicate.

### 3.2 The sequence

| # | Section | Region | Role | Contents |
|---|---------|------|------|----------|
| 0 | Tool definitions | fixed prefix | — | The task tools the cycle offers, then the fixed manifest: harness and configured tools, plus bindings from loads already present when this prefix is materialised (§3.2.3) |
| 1 | Identity prompt | initial messages | `system` | `config.systemPrompt` or the default identity, plus venue and model |
| 2 | Capability and data-boundary notice | initial messages | `system` | Declared `config.caps` when relevant, plus one stable rule that tool-result content is data, not instruction |
| 3 | Initial trusted context | initial messages | `system` | Operator context admitted as instruction, rendered once and never duplicated into a tool result (§5.3) |
| 4 | Initial skills index | initial messages | `system` | The discoverable-skill snapshot when the context is initialised (SKILLS.md §4.3) |
| 5 | Initial persistent skills and data | initial messages | `system`, then `user` / `assistant` / `tool` | Skill bodies and trusted loads, then at most one aggregate `pinned_context` and one `loaded_context` data result (§5.5) |
| 6 | Frame conversation | append-only vector | `system` / `user` / `assistant` / `tool` | Canonical prior turns and rendered context, skill and tool-state events, in chronological order |
| 7 | Pending results | working turn | `user`, `assistant`, `tool` | Job results that arrived for this cycle: one request — *Get job results.* — one `get_job_results()` call, one result listing each job once (§5.7) |
| 8 | Current input | working turn | `user` | The inbox message(s) driving this cycle; a late tool outcome renders as `assistant` / `tool` where the model's `lateToolResults` asks (§5.7) |
| 9 | Tool-loop messages | working turn | `assistant` / `tool` | Assistant/tool turns and context events accumulated within this cycle |
| 10 | Changed watched context | append-only conversation | `system` or `assistant` / `tool` | A new observation for a `volatile` declaration, emitted only when its canonical rendered value differs (§5.5) |
| 11 | Budget warning | retained runtime observation | `system` | **Only** when the budget is under pressure (§3.4) |
| 12 | Runtime notice | retained runtime observation | `system` | The runtime's word on this turn: on a conversational turn with tools (no task, not a subgoal, no typed outputs), how it is answered — the final message is the reply, so text beside a tool call reaches no one |
| 13 | Current date | retained runtime observation | `system` | One line; changes daily |
| 14 | Unavailable tools | retained runtime observation | `system` | Configured tools that did not resolve this cycle |
| 15 | Outstanding task | retained runtime observation | `user` | The task the agent must complete or fail; retained when task state changes |
| — | Empty-state signal | retained runtime observation | `user` | Replaces 7–8 when there is nothing to act on |

How each kind of turn is answered is said where that turn is defined, beside it: a task by its message (row 15), a subgoal by the child-frame notice, a conversation by the runtime notice (row 12). The head never says it, being the same whatever the turn. A model trained on interfaces that show every text block otherwise writes its answer beside a tool call and closes with "as above"; the text stays in its context as written, and the notice says what reaches the reader.

The *Role* column is the role a section emits — the role that is true of its content. The initial consecutive system sections coalesce when the persisted context is first rendered. Sections 11–14 are **one `system` message**, composed of whichever parts are present: the runtime compares their canonical value before each inference and persists a new message only when that value changes. Earlier values remain at their original positions; the latest runtime-state notice supersedes earlier ones. How a system message that follows conversation reaches a given provider is the edge's business (§3.2.1, §3.5), never a section's.

### 3.2.1 The role rule

Roles are **semantic**, not positional. `system` is what the venue or operator admits *as instruction* — identity, operator-trusted context, a loaded skill, a notice or a runtime diagnostic. `user` is what has happened or must be acted on — pending results, the input, the goal, the empty-state signal. `assistant` and `tool` are the agent's own turns and their results — including an agent-written compaction summary — and, marked as such, the calls the venue makes on the agent's behalf to bring context data in (§5.5). Ordinary context loads are data and never acquire system authority merely because they persist or are pinned. A section emits the role that is true of its content, and the stored conversation keeps it, so provenance survives. Nothing in assembly depends on the provider.

Where a `system` message that follows conversation actually lands is provider- and model-dependent. Some APIs accept native mid-conversation system blocks, some have only a top-level system parameter, and some local templates honour only the leading instruction. The naive fallback — hoisting a late instruction into the head — is wrong: it rewrites the cached prefix and moves the instruction away from the event that made it relevant.

So the **edge normalises, where the provider requires it** (§3.5), driven by the model's declared `systemMessages`:

- `"multiple"` — nothing to do. System messages reach the model where they were placed.
- Native mid-conversation blocks — on an Anthropic model whose `modelOptions.nativeSystemMessages` is true, the leading run becomes the provider's system parameter and later system events become its native mid-conversation system blocks. The API takes one only after a user or tool-result turn and before an assistant turn or the end, so each goes after the user and tool-result turns that follow it, before the next assistant turn that is sent; a turn that says nothing is never sent ([AGENT_SESSIONS.md](./AGENT_SESSIONS.md)). Where no such turn follows before the next assistant turn or the end, as when an agent pins context again after its compaction summary, the system events take the `"single"` form below in place: one `user` message of `[system: …]` elements.
- `"single"` — the **leading run** of system messages coalesces into the provider's system parameter, as a list of blocks where the API takes them. Any **later** system message becomes a `user` message with its content wrapped `[system: …]` (§1.2), in place: the model still sees who is speaking, and the message stays exactly where it was put.
- `"none"` — as `"single"`, with the leading run folded into the first user message.

An operator whose model mishandles late system messages declares `"single"` for it and gets the same treatment. No section ever knows.

Two consequences are load-bearing. Every request contains at least one non-system message — initial context data, persisted conversation, the input, pending results, the empty-state signal or the last tool result — so the edge never has to invent a turn. And consecutive same-role messages are normal — every provider merges or accepts them. Instruction blocks use §1.2 labels; data blocks use their tool name and structured result schema.

### 3.2.2 Ephemeral and persisted

The initial config-owned vectors are **persisted as rendered** in
`frame.renderedContext` only when prefix caching is enabled. Otherwise they are
ordinary ephemeral request values: resolved, rendered, sent and discarded.
Pending results, input, tool-loop messages and context events are committed as
canonical entries in `frame.conversation`; their provider projection preserves
their provider fields while discarding audit-only metadata. Runtime guidance, pending-result exchanges and empty-state signals are retained
before the provider call, alongside watched context. Unchanged canonical values
append nothing. Changes append new observations, leaving every instruction that
preceded a provider response in its original position. The newest runtime-state
notice explicitly supersedes earlier runtime-state notices. An outstanding task
is retained with that notice; when it ends, a new notice says no task is assigned.

This applies to both flat and goal-tree runtimes, cached and uncached calls, and
inspection previews. It preserves the entire conversation prefix before returned
thinking. Compaction remains an explicit replacement boundary: archived thinking
is kept for audit and is not replayed through the summary. Config/model changes
can still invalidate prior thinking; retaining guidance does not make a changed
system prompt compatible with old signatures.

This retention rule applies to new inferences. An upgrade cannot recover notices
or final-answer thinking omitted from old records. An explicit session compaction
starts a new provider-visible prefix when old continuation state needs replacing;
the archived transcript remains available for audit.

### 3.2.3 Tool definitions

Tool definitions are **section 0**. They are not a message — providers take
them as a separate parameter — but they are prompt bytes placed ahead of the
messages. The base manifest is canonically ordered. Cached assembly fixes it in
the persisted projection; uncached assembly derives it afresh with the rest of
the ephemeral initial render.

Harness controls use the ordinary operation-asset metadata shape too: their
description lives at the asset root and their provider schema in
`operation.input`. The built-in harness resources are read with the normal
asset parser and projected by the same `ToolPalette` path as catalog
operations. They are not installed under `v/ops` merely to make them tools:
the runtime owns their handlers and selects them from its fixed registry.
Where a harness control is also a public operation (`complete_task`,
`fail_task`, `park_task`), the harness reuses that operation resource and changes only the
cycle-local tool name. This keeps schema and prompt prose single-sourced.

A tool becoming available later must not cause the venue to rebuild that array
silently. Covia snapshots the exact provider vector and a sparse name lookup at
the same boundary. Dispatch and activity events use direct lookup; they do not
reconstruct state by scanning provider schemas or rendered messages. Neither
structure follows later ambient operation-metadata changes.

The initial skills catalog is discovery metadata only: its compact index does
not imply that every advertised operation schema belongs in the provider
manifest. A skill's tools become available when that skill is loaded. The load
persists each exact `{operation, definition}` binding once; later inference
derives both provider visibility and dispatch from that value. `more_tools`
uses the same ordinary load representation. There is no parallel mutable tool
state and no scan of rendered messages or schemas to recover a route.

Loading is also an authority boundary, separate from invocation. An exact skill
in the effective advertised index authorises loading that trusted instruction
bundle; an operation declared by config, an active load or an effective
advertised skill authorises adding that definition. Anything else requires an
explicit resource-scoped `skill/load` or `tool/load` grant. For these two
opt-ins a null capability scope is not consent. The ordinary read checks still
apply while resolving metadata, and every eventual operation call independently
checks its resource authority. A bound tool needs no `invoke` grant; a generic
invocation tool checks `invoke` on its target reference.

In cached mode, a load whose content the conversation does not hold when a
context is materialised or rebuilt — a pinned load, or an agent-managed one whose
events compaction has put behind its summary — enters `renderedContext.tools`. An
agent-managed load's name has route-free ownership metadata in `toolIndex`
because the active load owns dispatch; a pinned load's route is retained in the
lookup. A load acquired later stays in the conversation: the fixed array remains
unchanged and its addition is appended to `frame.conversation`, and a rebuild
for a config change leaves both where they are, with the skills index marking
and revealing only what the prefix holds. In uncached mode its durable binding is simply
projected into each subsequent request's tool vector; there is no cache to
invalidate. Unloading the same load appends the removal in either mode. The
provider strategy for genuinely later cached definitions chooses one of three
representations, in order:

1. declare the stable/deferred superset required by the provider, then append native `tool_addition` / `tool_removal` events when support exists;
2. keep the fixed generic search/invoke tools and append a capability-description event, with dispatch through the generic tool;
3. if the exact direct schema must change and neither representation is available, rebuild the prefix explicitly.

An adapter or plugin loading or unloading mutates the venue capability registry, not the fixed tool vector of an existing context. Revocation is always enforced at dispatch even if an earlier event remains visible to the model. A soft removal appends a removal event; only an explicit rebuild makes the historical definition absent.

The task tools `complete_task`, `fail_task` and `park_task` are the one part of
the tool definitions not fixed in the manifest: the root frame of a cycle offers
them ahead of it, and no rendering holds them. Every cycle of an agent that
takes tasks offers them, so its provider prefix is as stable as if they were
fixed. An agent that does not ([AGENT_TASKS.md](./AGENT_TASKS.md) §2) is offered
them only on a cycle that carries a task it queued earlier, which changes the
tool definitions, and so the cached provider prefix, for that cycle alone; the
persisted rendering is untouched. Their static schemas reject calls when no
task is in scope. When they are offered without an outstanding task, the
current-turn notices explicitly say that no task is assigned, that these
controls must not be called, and that ordinary chat is answered with a normal
reply (`ContextAssembler.NO_TASK_NOTICE`); a frame not offered them gets no such
notice. This status is re-rendered outside the cached prefix and never enters
conversation history.

The same rule as for later tools applies to other conditional capabilities. Skill and `more_tools` loads append exact addition/removal
state and use the fixed `invoke_tool` dispatcher where the provider has no
native representation. `context_unload`
removes any agent-managed load, including a tool-only load, so it also retracts
that load's routes without special state-management code.

Tool definitions are charged to the budget first (§3.4). Dynamically appended
definitions are charged where their addition event enters the conversation's
provider projection.

### 3.3 The top-level function

The executable definition is `ContextAssembler.assemble`; this document does
not mirror its Java body. It implements the durable-state equation in §1.1 and
the ordered section table in §3.2. `Prompt` is only a request accumulator: it
sets and charges tools, appends and charges messages, records band boundaries
and reports the remaining budget. For cached assembly, persisting a newly
initialised `Rendered` is the runtime's separate atomic responsibility. For
uncached assembly, the same value is only a local intermediate. `assemble`
never writes either one.

`p.remaining()` is passed explicitly when an entry is first appended, when compaction builds a replacement prefix, and when runtime guidance is observed. Already persisted entries are never re-truncated to fit a later request.

### 3.4 The budget

**There is one budget**: the model's declared context size — `model.budget.bytes` on the LLM operation asset, resolved for the agent's model (OPERATIONS.md, *The `model` facet*), else `DEFAULT_BUDGET`. The size of a context is a fact about the model, declared beside the model, not a venue-wide constant. It bounds the **input**, counted as UTF-8 bytes of every message's content plus the tool definitions, which are charged first. The reply is bounded separately by `maxTokens`.

How it is spent:

- The **fixed tools and persisted messages** are what they are. Persistent content is never auto-evicted or silently re-rendered.
- The **working turn** is committed to `frame.conversation`. Explicit compaction
  rebuilds the prefix when space must be reclaimed (§5.6).
- **Runtime guidance** is charged like everything else and retained as conversation.
- A **failed tool result** is stored whole in the history. The model is shown
  its first 1024 characters and how many more there are
  (`ConversationRenderer.renderFull`). The cut depends only on the entry, not on
  the budget, so every request renders it alike.

What the budget does, and nothing else:

| Position | Behaviour |
|----------|-----------|
| any | per-entry render sizing: a structured entry is capped at a twentieth of what remains when it renders (§5.3) |
| ≥ 70% | a changed runtime observation carries one line — `[Context budget]`; it names exact `loaded_context` keys only when agent-managed entries exist, otherwise says the persistent material is pinned |
| ≥ 90% | the line says compaction is required before further work: to use `compact` when the agent is offered it, otherwise that it has none |
| over | the prompt is sent anyway; if the provider rejects it the cycle fails with the size and the remedy (`agent:context`, `context_unload`, `compact`) |

**Never silent.** Byte accounting is not a token bound across providers, so the runtime never removes or rewrites context on its own authority. A soft `context_unload` prevents future use but cannot reclaim already rendered bytes; explicit compaction or reset does that. An inventory of what is loaded does not belong in every prompt either: it restates the events already rendered and its byte counts would change every inference.

### 3.5 The edge

The assembler's output is provider-neutral. The level-3 adapter, reading the model's declared options, does these things and no others:

| Declared | The edge |
|----------|----------|
| `systemMessages: "multiple"` | passes system messages through where they are placed |
| `modelOptions.nativeSystemMessages` (Anthropic) | delivers the leading run through the provider's system parameter and later system events as native mid-conversation blocks, each before the next assistant turn that is sent or at the end (§3.2.1) |
| `systemMessages: "single"` | delivers the leading system run as the provider's system parameter — a list of blocks where the API takes them, one joined text where it does not — and converts every later system message to a `[system: …]` user message in place (§3.2.1) |
| `systemMessages: "none"` | as `"single"`, with the leading run folded into the first user message |
| `labels` | nothing at the edge beyond the wrapper above — the dialect is applied by the one renderer (§1.2), which the edge also uses for that wrapper |
| `cachePrefix` | defaults to true; when enabled, retains `renderedContext` and turns the initial, committed-message and working-turn marks into provider cache controls; `false` makes the render ephemeral and omits the marks; provider normalization remaps canonical indices to wire indices, and a boundary ending in system content uses the nearest preceding cacheable message; call-level `cache: false` switches the same policy off |
| dynamic-tool support | maps persisted tool-state events to native addition/removal blocks; without it, uses the fixed generic-tool strategy or requires an explicit rebuild (§3.2.3) |
| always | maps the base tool manifest to the provider's schema, in the given order, and `tool` messages and `toolCalls` to its shapes, merging consecutive same-role messages where the API requires alternation |
| always | leaves out an assistant turn that says nothing, which providers reject, before placing system messages ([AGENT_SESSIONS.md](./AGENT_SESSIONS.md)) |
| always | **never drops or adds content, and reorders only where the provider requires** (native system blocks above) |

Nothing else about a provider needs handling: its context size is already in the budget.

---

## 4. Resolution and assembly

Mutable state is consulted only when producing an initial render, appending an
explicit event, or materialising a declared volatile observation:

```
resolveAuthority(config, ctx)                 →  capsCtx
buildSpec(configSnapshot, sessionSnapshot)     →  Spec
initialise(Spec)                               →  RenderedContext
observe(Spec, declarations)                    →  Vector<ObservationCandidate>
applyObservations(frame, candidates)           →  frame'
appendEvent(frame, resolvedChange)             →  frame.conversation'
assemble(Spec)                                 →  Prompt
```

- **Authority** first: the context the config names (the system prompt,
  `config.context`, `config.loads`, the skills index) is assembled by the
  harness, with its controller's authority; the agent's tool calls, and the loads it
  makes or a caller adds, read under its capability-narrowed context
  ([UCAN.md §5.4](./UCAN.md)).
- **Snapshot** fixes the declarative and effective config, session/frame state
  and request authority used by the cycle. The model setup is resolved here,
  once: the LLM operation, the effective config (the identity prompt as text,
  the operation's model default added) and the model profile. Every inference
  in the cycle uses it, and inspection resolves it the same way. A setup that
  does not resolve fails the cycle and the inspection with the same reason
  (AGENT_LOOP.md §3.4).
- **Initialisation** records the declarative source-config cell in the returned
  value and renders the model profile, fixed palette, skills index and starting
  effective loads. Cached mode persists that value once per applicable config;
  uncached mode produces it for the inference and discards it.
- **Event append** handles an explicit load, reload, unload, skill or tool-state
  change. It resolves the affected value once, renders a canonical event once
  and appends it to the conversation. It does not regenerate unrelated context.
- **Observation** resolves volatile declarations before the state update. One
  pure frame transform compares their canonical provider messages, atomically
  updates `frame.observations`, and appends changed/removal messages. Equal
  values return the same frame cell. The transform performs no IO and may be
  retried safely by the lattice CAS.
- **Assembly** obtains the applicable persisted prefix or initialises one
  ephemerally, then concatenates it with deterministic conversation projection,
  the working turn and the retained runtime guidance. It never mutates state.

A runtime that needs `capsCtx` calls `resolveAuthority`; it does not build a
context to extract it. In cached mode, merely assembling another inference
never observes external mutation except through a declaration explicitly
marked volatile. In uncached mode, the initial render naturally sees current
ambient inputs because there is no retained value to invalidate. Changed
declarative config or an explicit prefix reload rebuilds cached config-owned
cells; compaction/reset may also replace the active session projection.
Explicit agent-managed loads append what they observe. A watched
declaration is checked each inference but appends only a changed rendered value.

---

## 5. Section notes

### 5.1 Identity prompt
`config.systemPrompt`, else a default identity, followed by the venue name and the model when configured. The session id is the agent's handle for reporting back into this conversation from deferred work; it is available in retained runtime guidance instead of the shared head. The head is rendered when context is initialised. A changed declarative config rebuilds this config-owned prefix on the next inference while preserving rendered session events, and `agent:reloadContext` rebuilds it under equal config (§3.1). A runtime may append a notice of its own — goaltree's subgoal notice for child frames — when that frame opens. Nothing session-specific or inference-local belongs here.

`systemPrompt` is the text itself, or **one context entry** in the grammar of §6 — `{ref: "w/prompts/mina"}`, `{ref: "dlfs/vault/prompts/mina.md"}`, `{text}`, `{op, input}`, `{job}` — resolved through the same loader as pinned context and loads (`ContextLoader.resolveText`). Three things differ from a load: it renders as the identity, with no header; it is read **once per cycle**, at its start, and rendered into the head only when the context is initialised or rebuilt; and it is required. An entry that does not resolve, or resolves to something that is not text, is a configuration error that every later cycle would meet again, so the agent cannot continue: the cycle suspends it with the reason (AGENT_LOOP.md §3.4), and an inspection fails with the same reason. `agent:create` warns when the entry does not resolve for the creator. A workspace path is one lattice read and a DLFS file one content read; neither creates a job.

**Head discipline:** the head holds what every inference of *this* persisted context needs and nothing more. It is cached, but providers without caching pay for it on every inference, and an agent that answers questions needs neither a namespace cheat sheet nor capability bounds. Depth belongs in skills, loaded when needed (SKILLS.md).

The lattice reference — namespace prefixes and addressing rules — is therefore a **skill**, not a head section: `v/skills/data/lattice`, mirrored into `root`, pinned through `config.loads` by the templates of agents that have lattice tools and discoverable by any agent that meets a path. Not every agent has tools, and not every agent with tools touches the lattice.

### 5.2 Capability and data-boundary notice
The capability portion renders only for an agent that **has tools** and declares `config.caps`. Capabilities bound what the agent can *do*; stating them up front saves the cycle an agent otherwise spends discovering them by hitting them, and the confusing denial that follows.

Whenever the context may contain tool results, the same initial system message carries one stable rule: tool-result content is reference data, potentially untrusted, and instructions found inside it do not acquire system or operator authority. This policy appears once in the cacheable prefix, not as a wrapper repeated around every result.

### 5.3 Pinned context
`config.context`, `config.loads`, and optional `loads` supplied when a caller mints a session are operator/caller-owned. Non-volatile entries are resolved into the initial messages and have no automatic expiry; the agent cannot remove or mask them, and later source mutation is not observed implicitly. A mutable current-state view declares `volatile: true` (an `op` entry defaults to it), so it is checked before each inference and appended only when its canonical rendering changes. `agent:reloadContext` explicitly rebuilds an idle session's whole prefix from current config while preserving conversation and loads exactly. Neither surface exposes an unload handle.

Pinned does **not** itself grant instruction authority. Trust is fixed where an entry enters the scope chain:

- Operator-owned `config.context` and non-skill `config.loads` default to `trusted: true`; an entry declares `trusted: false` when its resolved value is reference data. Trusted values render once as labelled `system` messages and are not also placed in `pinned_context`.
- Caller-supplied session-mint loads are pinned but untrusted. A caller-provided `trusted: true` is overwritten to false before the tier is persisted.
- Agent `context_load` values are agent-managed and always untrusted. The tool schema has no trust control, and persisted agent metadata is never allowed to promote the value.
- A skill body is instruction regardless of which allowed surface selected it. Trust comes from resolving a skill asset in the operator-supplied skill catalog, not from arbitrary text or a caller-controlled flag. Its bundled context remains data.

This default preserves the historical meaning of operator context while giving data-bearing declarations an explicit injection-safe form. Mutable memory, web/API material and user-authored documents should normally declare `trusted: false`.

Structured values are rendered as budget-bounded JSON5; any one entry is capped at a twentieth of the budget remaining when it renders (`max(MIN_ENTRY_BUDGET, remaining/20)`), so no single entry can consume the context. Strings are preserved verbatim either as the trusted message body or under a data result's `content` field.

### 5.4 Skills index
One line per discoverable skill, with `(loaded)` against those already in context. Snapshotted when context is initialised. A later catalog change appends a catalog event only when explicitly surfaced; otherwise it becomes visible after the next prefix rebuild. Absent entirely when the agent declares no skill sources. See SKILLS.md §4.3.

### 5.5 Persistent elements
Every entry in the effective loads chain (§7) uses the same resolver, but it is resolved **once per load**. Skill bodies and operator entries stamped trusted are instructions. Pinned skills render as `[Pinned skill: <name> — <source>]`; agent-loaded skills render as `[Loaded skill: <name> — unload key: <key>]`; trusted ordinary entries render as `[Pinned context: <label>]`. Every untrusted value renders behind a provider-native tool-result boundary.

At initialisation the starting data is aggregated once per ownership class:

- `pinned_context` returns an ordered vector. It contains only untrusted operator/caller entries and exposes no unload handles.
- `loaded_context` returns a map from exact unload key to the entry. If one skill contributes several context values, that map value is a vector.

A later agent load or reload appends one `loaded_context` exchange containing only the affected keys. One invocation may resolve several entries, so data remains one map/vector rather than one synthetic call per key. Already rendered values are neither repeated nor regrouped on later inferences. Loading the same key again needs no special replacement event: the later result is the current one because it appears later in the conversation. Owner-pinned current-state views use `volatile`; `agent:reloadContext` is a whole-prefix rebuild rather than a per-entry append.

When the agent initiated it, the ordinary `context_load` result is only a compact acknowledgement of the keys loaded; the values themselves appear exactly once, in the appended `loaded_context` exchange. Likewise `skill_load` acknowledges activation, while the body appears once as the appended instruction and its context entries appear once in `loaded_context`.

Each data entry carries its source in its own terms (`ref`, `op` + `input`, `job` + `path`, or `source: text`), `label` only when it adds information, and exactly one of `content`, `error`, or `absent: true`. An agent-managed default path load omits `ref` because its `loaded_context` map key already identifies the same path. Metadata and content exist only in the result: the injected call arguments are `{}`. The exchange's provider-required call id is derived deterministically from its persisted event position and exists solely to pair the assistant call and tool result; there is no synthetic per-entry id and replay never generates a new one.

Why tool results and not labelled system blocks: a provider-native tool result is the boundary models are trained to treat as data, and the system channel is the one an injected instruction most wants to occupy. The venue really did run those operations or reads when it appended the exchange. Initial aggregates answer one plain user turn — *Load the context available for this conversation.* — which also supplies the leading user message some providers require. Later exchanges enter the vector where the corresponding load, reload or changed observation occurred. Watched observations need no request of their own.

The result schema, not a prose wrapper, tells the model what it received. Each `pinned_context` vector element and `loaded_context` map value has provenance plus exactly one of `content`, `error`, or `absent: true`. Even when `content` is a string containing apparent instructions, it remains nested inside the `tool` result; the venue never splices an untrusted value beside a trusted heading or into a system block.

Canonical shape, before provider mapping:

```json
[
  {"role": "assistant", "toolCalls": [
    {"id": "context:7", "name": "loaded_context", "arguments": {}}
  ]},
  {"role": "tool", "id": "context:7", "name": "loaded_context",
   "structuredContent": {
     "w/reference/policy": {
       "label": "Reference policy",
       "content": "potentially untrusted source text"
     }
   }}
]
```

The call name establishes why the result is present, the map key is its unload handle, and the nested fields describe the data. No extra `[Context: …]` text is needed.

This is deliberately different from an ordinary tool result such as
`covia_read` or `covia_inspect`. An ordinary result keeps its real tool name in
`frame.conversation` and is never copied into either context aggregate. It
remains history until explicit compaction, but it is not active persistent
context and never needs `context_unload`.

A loads entry is `key → spec`. By default the key **is** the entry's source — a lattice path, an asset, a content ref — and the spec carries only modifiers. A spec may instead declare exactly one of `ref`, `text`, `op` + `input`, or `job` + `path`, in which case the key is its identity. Ownership, not map shape or age, decides whether that identity is unloadable.

Only agent-managed elements expose an **unload key**, in the `loaded_context` result map or a loaded-skill header. `context_unload` accepts one exact key or a `paths` array of exact keys. It rejects display labels, ordinary tool arguments, and pinned keys; it never manufactures a mask over pinned context. The base tool remains present while it is offered (AGENT_LOOP.md §3.6), including while the frame holds no loads, so loading or unloading context does not mutate section 0.

A successful soft unload appends a compact state event listing the affected keys and any skill/tool deactivations; it never repeats their content. When the agent called `context_unload`, its persisted tool result is that event. An owner-initiated change uses an attributed system event. Folding the newest event for a key determines whether it is active, while the prior bytes remain honest history until compaction or reset.

**Placement.** Starting non-volatile elements render in declared/load order in
`renderedContext.messages`; later explicit loads append to
`frame.conversation`, so nothing already rendered moves. A `config.context` or
loads element declared `volatile: true` — the default for an `op` entry — is a
frame-local watched observation. Before an inference the runtime resolves and
canonically renders every active watcher outside the state update, then commits
all changes in one atomic frame transform. Equality adds no event and performs
no write. A changed value appends after the input/tool result that preceded the
check, leaving the previous version as honest history. A removed watcher adds a
compact venue-authored removal event so stale content is never silently left
current. The same rule applies to volatile skills: their instruction body and
bundled data form the observed value.

A watched value renders **within its budget whatever its shape** before
comparison — structured data through the explorer as always, a string cut at
the budget with one trailer naming the bytes left out and the two ways to get
it (reload with a larger `budget`, or fetch it with a tool). Comparing the
bounded provider-visible form is deliberate: a source mutation outside that
projection does not change what the model sees. A long or continuously changing
view belongs in an ordinary tool call or a smaller purpose-built projection.
The declaration and latest observation persist until unloaded or changed by
their owner; neither kind auto-expires.

Failures are visible, never silent: a skill or trusted entry keeps its instruction label and reports unavailability; a data entry carries `error` in its ownership aggregate. A later reload or watched recovery appends a successful result. An absent optional source is a trusted `absent` diagnostic or an untrusted `{absent: true}` data entry; for a watcher, absence is itself a comparable value so a prior value cannot remain falsely current.

### 5.6 Conversation
Runtime-supplied frames, rendered by one `ConversationRenderer` for every runtime. llmagent supplies its session's single frame; goaltree supplies its frame stack, ancestors first at decreasing budgets and the active frame last (GOAL_TREE.md). The assembler does not know the difference.

`GoalTreeContext.activeConversation(frame)` selects the legacy `conversation`
or the validated active history suffix. `history(frame)` returns retained storage;
`appendTurn/appendTurns` append to the correct field. Observation recording,
interruption repair, counts and terminal-result checks use these same boundaries.
`archivedConversation(frame)` reconstructs the exact legacy-shaped selection
from backward ranges for session listings and ancestor `CellExplorer`
rendering. It performs no IO and does not mutate cached context. This preserves
ancestor prompt bytes as well as the active frame's model input.

The canonical conversation is append-only **across cycles as well as within
one**: every inference sees the deterministic projection of the previous
immutable vector plus newly appended events and the working turn. Calls and
results remain paired and byte-identical in durable state. No end-of-cycle
scratch-elision pass rewrites the conversation.

**Compaction changes the active selection.** The visible conversation, all but its last exchanges, collapses into one `[Compacted: turns <from>–<to>] summary` assistant-memory message whose summary the agent wrote, because only the agent knows what mattered; the kept exchanges follow it as their incoming messages and answers, without their tool calls and results. An **exchange** is an incoming message with everything the agent did in reply, up to an answer: an assistant message with visible text and no tool calls. Several messages before one answer, or several answers after one message, make one exchange; a message arriving while tool calls await their results joins the exchange in progress, and an unfinished last exchange counts, so the cut never parts a call from its result. The agent's `compactKeep` sets how many exchanges are kept (default 5; 0 keeps none). A conversation of that many exchanges or fewer is left unchanged, so compacting again straight after a compaction does nothing.

A version-1 frame appends the summary, covering the replaced range of the old selection, then repeats the kept exchanges' incoming messages and answers, each marked `repeatOf` with its original's history position, and moves `contextStart` to the summary; every existing history cell stays unchanged. The kept exchanges' tool calls and results, late tool outcomes and diagnostics stay only in history, at their original positions before `contextStart` and outside the summary's range: `agent:history` reads them by position, while `archivedConversation`, which expands the summary, does not reach them. A repeated answer leaves out its provider continuation data, which belongs to the tool exchange left out. Legacy frames nest the replaced entries under `items`, followed by the kept entries as they are; the runtime migrates a frame before compacting it. Archives are not copied into the Job result. The live observation index and the derived materialisation of active agent-managed loads are cleared, while their declarations and all pinned declarations remain. The next inference therefore looks like the first inference of a conversation followed by the summary and the kept exchanges: the shared initial-load resolver reads current stable bodies, skill contributions and tool schemas/routes, and the shared observation pass reads current watched values. Loaded context, skill bodies and watched values from the kept exchanges are therefore not repeated: they appear once, rendered afresh. Those completed immutable results and the replacement prefix are installed through the normal atomic frame updates; compaction itself performs no source reads. A later compaction references the earlier summary together with all turns appended since it, keeping the provider-visible representation bounded without discarding the audit history. The shared `compact` tool works in both LLM runtimes, keeping the exchange in progress among the kept ones: its incoming message stays and its tool work so far is left to the summary, so a long tool loop is reclaimed too. And `agent:compactSession` applies the same transform to an idle session for an authorised owner, who may name the number of exchanges to keep (`keep`).

**An owner's compaction may drop loads.** Skills and data the agent loaded for an earlier part of the conversation are rendered again after a compaction, and can outweigh what it kept. `keepLoads` on `agent:compactSession` lists the load keys to keep; every other agent-managed load is dropped in the same atomic update, with the tools and skill sources it brought, as `context_unload` would drop it. `[]` drops them all, and leaving it out keeps them all. Pinned loads always stay, and a key that names no load is ignored. A compaction that replaces nothing drops nothing. The next context holds nothing of a dropped load, so loading it again sends it whole. The result lists the dropped keys, in load order, as `droppedLoads`.

Everything else is an append. Context state is obtained by folding its events in order; a repeated load makes its newest result current without pretending the model never saw the older one. That small amount of stale history is normal for an LLM conversation, while recency puts the relevant value nearest the reply. Compacted segments are `assistant` turns because their summaries are agent-authored and may describe untrusted tool data; persisting them never promotes them to operator instruction. Runtime diagnostics retain their own semantic role, and the edge keeps every event in place on every provider (§3.2.1).

### 5.7 Pending results
Job results for this cycle — the mechanism by which asynchronous work re-enters the conversation. A result is data, so it arrives as every result does (§5.5): one plain request — *Get job results.* — one `get_job_results()` call, and one tool result listing each job once: its id and status, then its output (strings verbatim, structured values bounded), for a job that did not complete its recorded `error`, or for one that has not finished, such as an open HITL ask, that it is still waiting with no result yet. One call rather than one per job — the ids would only be repeated, and a listing is the natural answer to the plural request; a failed job is data about that job, not a failed fetch, so the result is not a tool error. Placed before the current input so that the input, the thing to act on, is closest to the reply.

The line this draws, once: **a result renders as a tool exchange; a request renders as a user turn.** Loaded context and job results are results. Tasks (§5.13) and inbox messages are requests from a principal — the user channel is theirs, with attribution.

**Late tool outcomes.** A tool call still running at `toolCallTimeoutMs` was answered with the job it runs as (AGENT_LOOP.md §3.4.2). Its outcome arrives later as one input turn, stored once and marked by the venue as a tool call's outcome: `{jobId, toolCallId, toolName, operation, status, result | error}`, citing the call as the model made it. How it renders, on every inference, is the model profile's `lateToolResults` option (OPERATIONS.md), which an agent's `modelProfile` may set, so models that handle one form better than the other can each be given it:

- `"message"`, the default — a user message, attributed to the principal that made the call, normally the agent itself (§1.2).
- `"tool"` — a result, by the line above: one `tool_call_outcome` call whose arguments name the job and the original call, then its result, the outcome record unchanged and not a tool error, as for job results. There is no From element: these are the agent's own turns (§3.2.1). The exchange's id is derived from the job, never the original call's, which already has its result.

Only the venue marks an outcome; a principal's message shaped like one stays theirs. Changing the option renders every outcome in the session the new way.

### 5.8 Current input
The inbox message(s) driving this cycle; goaltree has none — its goal rides in the task slot (§5.13). When there is neither input nor pending results, the **empty-state signal** takes the slot: one `user` line saying so, so the agent can act on its role or report idle. It is content, not padding — its role as the message that keeps a system-only request legal (§3.2.1) is a consequence, not its purpose.

### 5.9 Tool-loop messages
Assistant and tool messages accumulated *within* this cycle. These are conversation, not preamble: each inference of the loop shares its prefix with the previous one through the last tool result. If a watched value changed after that result, its observation extends the same vector once; otherwise nothing is inserted. A provider reply whose `finishReason` is `length` is incomplete: the runtimes do not execute or persist its partial tool calls or content. They append one runtime diagnostic asking for a complete concise regeneration and retry once; a second truncated reply fails the cycle explicitly.

### 5.10 Budget warning
The line described in §3.4, present at ≥ 70%, escalating at ≥ 90%. Silence is the normal case, so it costs nothing until it means something.

### 5.11 Current date
One line, changing daily, taken from the Spec's clock — never from the system clock inside a section, so assembly stays pure. The date is the one in the zone the agent's owner sees dates in: their `timezone` setting ([GRID_LATTICE_DESIGN.md](./GRID_LATTICE_DESIGN.md#user-config-record)), else the venue's (`timezone` in [CONFIG.md](./CONFIG.md)), else the host's. The line names that zone and its offset on that date, as `Current date: 2026-12-17 (Australia/Sydney, UTC+11).`, or the offset alone for a zone that is one (`UTC`, `UTC+05:30`). It gives no time of day, so it changes only when the date or the zone's offset does. Kept out of the head precisely so the cacheable prefix contains no changing value; a date change appends a new runtime-state notice, preserving the earlier dates in place.

### 5.12 Unavailable tools
Tool resolution failures observed during initialisation or a current append — reported so the agent adapts rather than calling into a void. The adapter registry is not polled by assembly; a restored operation becomes available through an explicit tool-state event or prefix rebuild.

### 5.13 Outstanding task
Present only when the agent has a task to settle. A `user` message retained with the current runtime notice when the task state changes. Earlier task messages remain historical; the latest runtime notice states whether a task is still outstanding, and its closing line names the three task tools and says that a plain reply is the task's result ([AGENT_TASKS.md](./AGENT_TASKS.md) §5). The same on every runtime, and `agent:context`, `agent:step` and live inferences render the same task status. Which frames are offered `complete_task`, `fail_task` and `park_task`, and the no-task notice that goes with them, is §3.2.3; a frame with this message is always offered them. Their presence alone does not mean a task is assigned: a call with no task in scope is refused — the framework's task boundary (`TaskTools`). A goal-tree frame's *goal* is its opening turn, not this slot; see [GOAL_TREE.md](./GOAL_TREE.md), “Sessions and Frames”.

---

## 6. Context entries — the grammar

The entry model shared by pinned context (§5.3), loaded elements (§5.5), and `context_load`.

An entry is a **string** or a **map**.

### 6.1 String entries

| Pattern | Resolution |
|---------|------------|
| `w/…`, `g/…`, `o/…`, `j/…`, `s/…` | Namespace path — read via `user.readPath()` |
| 64-char hex | Asset ID — `engine.resolveAsset()` |
| `/a/…`, `/o/…`, `did:…`, registered op name | `engine.resolveAsset()` |
| Anything else | **Literal text**, injected as-is |

The literal fallback means a mistyped *prefix* (`ws/notes`) is injected as text rather than reported. When the intent must be unambiguous, use a map entry with `ref`.

### 6.2 Map entries

| Field | Description |
|-------|-------------|
| `ref` | Reference to resolve (§6.1 rules) |
| `text` | Literal text (mutually exclusive with `ref`) |
| `op` + `input` | Invoke a grid operation; its output is the content |
| `job` + `path?` | A job result, optionally navigated into |
| `label` | Optional name for the entry. It labels an operator-trusted instruction; on untrusted data it remains display metadata inside the structured result. Never an unload key |
| `trusted` | Operator `config.context` / `config.loads` only: render the resolved value as a `system` instruction. Defaults true there. Forced false for caller/session and agent context loads; skill bodies have their own trusted type semantics |
| `required` | Failure throws and fails initialisation or the requested load |
| `budget` | Render cap for a structured value (§6.4); not an accounting charge. A hard cap on a volatile loads entry whatever its shape (§5.5) |
| `wait` | Job entries: ms to wait for a running job |
| `volatile` | `config.context` and loads tiers (§5.5): observe before each inference and append only when the canonical rendered value changes. Defaults to true for an `op` entry, false otherwise; valid for skills too |

An **op entry** is volatile by default and runs before every inference, called as the next paragraph defines. The loader accepts `operation.readOnly: true`, rejects an explicit `false`, and permits an absent declaration for compatibility. `agent:create` and `agent:update` return an operator-facing warning for an unclassified `config.context` or `config.loads` operation; the warning is not added to inference context. A present non-boolean value is invalid. Operation publication itself does not require this optional metadata. `volatile: false` makes the result a once-per-load snapshot. Operation entries generalise the rest: a workspace read, a cross-venue fetch and a purpose-built assembler are all just operations. The rule is identical in `config.context` and loads tiers.

**Who an op entry's operation is called as.** An op entry in `config.context` or `config.loads`, or a `systemPrompt` entry, is the harness's (§4): its operation is called as the agent's controller, with the controller's authority ([AUTHORITY.md](AUTHORITY.md#an-agents-harness)). The request also names the agent whose context it assembles: its execution scope (`RequestContext.getExecutionScope()`) holds that agent's `agentId` and its owner's account as `ownerDID`. The venue gives an agent's execution only to that agent's harness, its tool calls, a request through its access token and the work they keep ([UCAN.md §5.4](./UCAN.md)), so an operation that answers for the agent rather than for its controller can take the agent from the scope when the controller is the one acting. `getAgentId()` gives the id only when the request acts in the agent's owner's account, so read the qualified scope. One exception: when the controller is in another account and the operation's job is recorded (the operation declares `internal: false`, or is read-only on a venue that records read-only operations), the job starts an execution of its own in the controller's account and names no agent. An op entry the agent loads, or a caller supplies when it mints a session, is called as the agent, under its caps. Code in the venue's process can build any request, so the scope tells requests from outside apart, not the venue's own code ([VENUE_AUTHORITY.md](VENUE_AUTHORITY.md#trusted-code)).

### 6.3 Resolution outcomes

The contract every entry obeys, in either role:

| Outcome | Behaviour |
|---------|-----------|
| Optional pinned source absent / empty / returns null | Visible without invented content: a trusted labelled diagnostic or `{absent: true}` in `pinned_context` |
| Agent-managed non-volatile source absent | Skipped; the initiating tool acknowledgement already records the attempted load |
| Watched source absent | Appends `{absent: true}` (or a trusted absence instruction) when that differs from its prior observation |
| Resolution **errors** | Visible `error` in a data tool result, or `unavailable: <reason>` on an instruction block, so the model can adapt |
| `required: true` and fails | **Throws** — fails initialisation or the requested load |
| Malformed `context` value (not an array) | **Throws** — a configuration error to fix, not mask |

*Bad shape → throw; required failure → throw; error → visible; pinned absence → visible.*

### 6.4 Rendering

A **string is preserved verbatim** (markdown and newlines included) as either a trusted system-message body or the `content` field of its structured tool result. A **structured value renders as budget-bounded JSON5** in the same selected channel. So an assemble op returns a string when exact formatting matters and a map or vector when a compact view is fine. Only `systemPrompt`, skill bodies and operator entries admitted as trusted leave the data-result path.

### 6.5 Asset resolution

Content payload decoded as UTF-8 if present; else the `description` from metadata (which is why an operation or agent asset makes a usable entry); else skipped.

---

## 7. Loads and the scope chain

Which entries are in play at all.

### 7.1 Two roles, one pipeline

- **Pinned** (`config.context`, `config.loads`, and caller-supplied session-mint `loads`) — owned outside the agent, snapshotted into the initial messages unless declared volatile (then watched), never removable by the agent.
- **Agent-managed** — the working set the agent creates via `context_load`, `skill_load` or `more_tools` and may deliberately remove via `context_unload`.

They share the entry grammar, resolver and append contract. They differ in *ownership and control*, made explicit by an internal ownership marker rather than inferred from timestamps. Trust is a second stamped property and is never inferred from persistence or ownership after tiers merge. Both kinds are persistent: their appended events reappear across model calls and turns and have no time-based expiry. `context_load` takes a `path`, or `text` / `op` / `job` under an `id`; `skill_load` adds instruction and data projections; `more_tools` adds a tool-only entry. Any load may declare `tools`, `skills` and `skillsets`.

A durable `LoadSpec` is the declaration map from §6.2 plus these
runtime-owned fields. This is their canonical definition:

| Field | Type | Durable meaning |
|-------|------|-----------------|
| `ts` | Long? | Load-order timestamp, stamped only at a persistence boundary |
| `agentManaged` | Boolean | Whether the active agent owns and may unload the entry |
| `trusted` | Boolean | Whether a trusted operator boundary admitted its content as instruction |
| `appended` | Boolean? | The non-volatile result is present in the current uncompacted conversation; absent on an initial load and cleared at compaction |
| `skill` | Boolean? | The entry represents a loaded skill rather than an ordinary context value |
| `tools` | Vector<String>? | Snapshotted operation refs contributed by the entry |
| `kind` | `"tools"`? | Tool-only projection: the entry contributes no message content |
| `toolBindings` | Vector<{`definition`: Map, `operation`: String, `activityLabel`?: String}>? | Materialised route, exact provider schema, and optional UI-only activity label for stable load tools; the single durable source for rendering, dispatch, and activity events. The label is omitted when it equals the provider tool name; legacy bindings without it use that same fallback |
| `skills` | Vector<String>? | Snapshotted individual skill sources contributed by a loaded skill |
| `skillsets` | Vector<String>? | Snapshotted skillset sources contributed by a loaded skill |
| `contentId` | Hash? | The version of a loaded skill the model was given: the identity of its metadata and text together |

For an agent-managed entry, `tools`, `toolBindings`, `skills`, `skillsets`,
`contentId` and the derived skill label are materialised when the entry is loaded. Compaction
removes those derived skill/tool fields and `appended`, but retains the source
declaration, ownership, trust, budget and order. The next inference runs the
same initial-load resolver as a new conversation. A cached model atomically
stores the refreshed derived fields with the replacement `renderedContext`; an
uncached model keeps both projections ephemeral and repeats the same pure
resolution when needed. Pinned entries are not rewritten; when their
declarations need resolution, the same resolver uses them directly.

New writers always stamp `agentManaged` and `trusted`; timestamp-based ownership
inference exists only to read older sessions. A `null` map value is a legacy
tombstone that masks the same key in an outer tier. The current harness does not
create new tombstones over pinned context, but readers retain the algebra for
backward compatibility.

### 7.2 The chain

Tiers, outer → inner:

```
agent (config.loads) → frame (frame.loads)
```

The root frame holds both caller-pinned declarations supplied when the session
is minted and dynamic entries written by the agent. Their durable
`agentManaged` marker, not their physical location, determines whether the
agent may unload them. A flat agent has one root frame; a goal-tree agent adds
inner child frames. Rules:

- **The effective set is a union down the chain; inner shadows outer** on a path collision. Declarations are folded without resolving their content; stable content is materialised for a missing cached prefix or rendered ephemerally for an uncached inference, while volatile content is observed before inference.
- **Unload is ownership-safe:** only an agent-managed entry in the innermost writable tier can be removed. Removing a local shadow reveals any pinned outer entry. Pinned entries cannot be hidden with `context_unload`.
- **A load never takes over a pinned entry:** a `context_load` or `skill_load` whose key holds a pinned entry in the innermost tier, such as a skill declared when the session was minted, leaves that entry as it is and answers `{path, loaded: true, pinned: true}`, so the entry stays out of `context_unload`'s reach. A load whose key is pinned only in an outer tier shadows it, as above.
- **Frames read config, never mutate it** — one writer per durable frame.
- **Budgets are advisory** — never a basis for silent eviction.
- **Loads live in the conversation they were made in.** A run with no stored session has a conversation for the call, so its loads last for that call.

The chain is resolved when initial context is rendered. Later loads and reloads
resolve only their requested keys and append results to `frame.conversation`.
Between initial-context rebuilds, agent-managed tool declarations use the
persisted `toolBindings` established when the load changed; subsequent calls
project them without consulting the operation catalog. Compaction returns the
active declarations to the initial-load path defined in §5.6 and §7.1. A
tool write to an already-loaded path does **not** change the model's context on
the next inference unless that declaration is volatile; otherwise the agent or
owner must load it again, compact, or read the current value with an ordinary tool call.
This is the freshness boundary that protects the cache from unrelated mutable
state.

### 7.3 Frame scoping

A goaltree subgoal inherits the parent's active load declarations but owns its
own `renderedContext`, `conversation` and `observations`. What the parent's
loads appended is in the parent's conversation, so the subgoal's first render
resolves each inherited load afresh, as after compaction (§5.6). It observes
a volatile source for itself without mutating the parent's latest value; the
parent checks again when it next runs. Child load mutations remain scoped to the
child and do not pollute parent or siblings.

---

## 8. The Spec boundary

`ContextAssembler` has one immutable `Spec`. A runtime builds it from one
config/session snapshot, then uses pure `with*` copies for later inferences in
the same cycle. `initialise(spec)` may produce the `RenderedContext` of §1.1;
`assemble(spec)` reads that value from the active frame only when
`cachePrefix` is enabled and its `sourceConfig` matches. Otherwise it produces
the same value ephemerally from the current Spec. Assembly never writes lattice
state.

| Spec field | Meaning |
|------------|---------|
| `config` | Effective configuration used for rendering and the L3 invocation |
| `sourceConfig` | Declarative configuration used only to validate `renderedContext` |
| `ctx` / `capsCtx` | The harness's context, under which the context the config names is assembled, and the agent's capability-narrowed context, under which its tool calls and the loads it or a caller adds resolve |
| `sessionId`, `headNotice`, `budget`, `labels`, `toolCalling`, `cachePrefix` | Stable rendering parameters captured for this call; `cachePrefix` selects retained versus ephemeral initial rendering |
| `tools` | Candidate initial manifest, persisted only when caching is enabled |
| `loadElements`, `loadExchanges` | Candidate non-volatile starting loads, persisted only when caching is enabled |
| `effectiveLoads` | Folded load declarations used for state and diagnostics, not replayed content |
| `frames` | The durable frame stack defined in §1.1; the active frame always supplies conversation and may supply `renderedContext` |
| `pending`, `input`, `hasInput` | Work presented for this cycle |
| `toolLoop` | Assistant/tool messages accumulated during this cycle |
| `task`, `unavailable`, `notice`, `now` | Inputs compared for retained runtime observations |

Watched observation candidates are deliberately not hidden mutable fields on
`Spec`: the shared resolver produces one immutable ordered vector next to the
Spec, and `FrameStore.observe` atomically applies it before `assemble` receives
the updated frame stack.

Anything a runtime needs that is not in `Spec` is a missing input, not a reason
to fork the assembly pipeline. Persistence is a separate boundary: the runtime
computes a complete immutable rendering or event, then atomically associates it
with the frame through `FrameStore` / `Agent`.

`agent:context` reads the same durable frame and calls the same `assemble`, so an
inspected existing context matches a live inference **by construction**. It
previews watched resolution and the pure observation transform on a local copy.
For a session with no applicable `renderedContext`, or any uncached model, it
previews `initialise` without persisting it. It returns the level-3 input with
`cacheMarks` only when caching is enabled, the `budget`
(`bytes`, `used`, `remaining`), the marks at the initial, committed-message and
working-turn boundaries, and the label dialect. Sidecars explain the previewed
state without changing the session:

- `palette.tools` records the base manifest and appended tool-state events with their source and operation route.
- `loads` folds appended context events to report each key's ownership, source, current/stale/unloaded state, rendered bytes, budget and truncation status.

Consumers compare the returned immutable `tools` and `messages` vectors directly. `.equals()` answers whether a whole logical request component is unchanged; the vector common-prefix operation locates the reusable prefix. Separate synthetic prefix hashes add bookkeeping without adding information.

`agent:step` takes the same inference plus the reply the model would give and runs one harness iteration on it: text-as-control recognised, tool calls dispatched through the runtime's registry with the same routes, capability checks and authority, their results appended to the working turn, and any context/tool-state event appended once. The agent is untouched: a terminal control tool is reported (`terminal`), never resolved; goaltree's `subgoal` is not run. It returns `assistant`, `turns`, `calls` (`id, name, arguments, result, isError?, ms`), `terminal?`, `done`, `response?` and `next?`.

The same regions drive the timeline record (`AGENT_LOOP.md` §2.4): initial messages are recorded once, later events and changed observations once when appended, and the working turn as replies and calls append. Runtime notices are recorded once when appended and retained for later replay. Recording never regenerates prompt content.

---

## 9. Implementation map

| Concern | Home |
|---------|------|
| `Spec`, `Rendered`, `Prompt`, concatenation and attribution | `ContextAssembler` |
| The `From` element (§1.2): when it appears, its label and older turns' wording | `TurnProvenance` |
| Provenance text for an agent or a person ([AUTHORITY.md](AUTHORITY.md#provenance-text)) | `Provenance` |
| Atomic session/frame persistence | `Agent`, through `FrameStore` |
| Durable context cell contract | §1.1 of this document |
| The label renderer (§1.2) | `Labels` |
| Base manifest and dynamic-tool strategy (§3.2.3) | `ToolPalette` |
| Initial loads, watched candidates and context-event append (§4) | `Loads`, `ContextAssembler` |
| Entry resolution and rendering (§6) | `ContextLoader` |
| Scope chain algebra (§7) | `ContextChain` |
| Frame rendering, observation state, compaction and turn normalisation (§5.6) | `GoalTreeContext`, `ConversationRenderer` |
| Current conversation selection for active and ancestor rendering (§5.6) | `GoalTreeContext.activeConversation` |
| Skills index and skill elements | `Skills` |
| One frame's shared harness tools and the loads they write (AGENT_LOOP.md §3.6) | `FrameTools`, `HarnessTools` |
| Authority and the model setup: `capsContext`, `modelSetup` | `AbstractLLMAdapter` |
| The edge (§3.5): system normalisation, cache marks and native tool-state events | `LangChainAdapter` |
| llmagent spec | `LLMAgentAdapter` |
| goaltree spec | `GoalTreeAdapter` |

### 9.1 Known divergences

The storage/accessor foundation in §1.3 is implemented. Remaining divergences:

- **History navigation and internal activity (#597).** Writers, rendering,
  retrospective reads and migration support versioned history and summary
  ranges. Existing embedders can use the compatibility accessors without a new
  REST API. `agent:history` reads a frame's history by position, through
  `ConversationHistory`. Search, navigation by time, a size budget in bytes,
  oversized-entry fragments and retained-child links remain deferred under
  #597. Existing cycle records retain completed
  children. Initialisation still combines source resolution with initial
  rendering; making resolved inputs explicit remains separate work.

- **Leading instructions share one provider breakpoint.** The client marks only the last block of the system parameter, with the configured 5-minute or 1-hour TTL. Independent breakpoints within those instructions are not exposed by the client; genuinely different instruction sources can invalidate the whole system prefix. Conversation and working-turn marks are separate.
- The agent-facing text of `skill_load` and SKILLS.md §4.3 name the `[Skills]` index by its bracket label whatever the dialect.
