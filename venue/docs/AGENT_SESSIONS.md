# Agent Sessions

Sessions are the primitive that sits between *agent* (long-lived identity) and *transition* (single compute step). A session is a **scoped interaction between parties with its own history and context, jointly owned by the participants** — a communication channel. Whatever the parties build together (documents, deliverables, long-lived work state) lives elsewhere — see [PROJECT.md](./PROJECT.md) for that layer.

Both native and external agents expose Covia session IDs. External agents map
that ID to a provider conversation and retain the exchanges observed by Covia;
see [§2.2](#22-external-agent-sessions). The transition, context, pending-message
and session-mutation contracts elsewhere in this document describe native agents.

Sessions carry:

- **Conversation continuity** — turn N+1 is linked to turn N by shared session id
- **Logical work units** — a multi-step exchange is one session, not N unrelated snapshots
- **Multiple parallel contexts** — an agent can hold independent conversations concurrently
- **Memory for the conversation** — the session is the store; the framework manages it

---

## 2. Core Abstraction: Session

A **session** is a scoped interaction between parties with its own history and context, jointly owned by the participants.

- **Identifier** — opaque, venue-minted, MCP/A2A-compatible (matches `Mcp-Session-Id` semantics and A2A `contextId`)
- **Parties** — the DIDs participating. Typically one agent + one counterparty; multi-party is a future question (§9.3)
- **Metadata** — parties, title, status, timestamps, optional counterparty-facing subject
- **Own history / context** — turns, tool calls, tool results, pinned context entries
- **Jointly owned** — every listed party holds read/append capability; neither is subordinate

`meta.parties` records *who is present*. Each user turn records *who sent it*: `caller`, the principal that asked: the `authority` of the request that asked, which the venue verified (the owner, another agent, a stranger, or the venue's public principal). That need not be who signed in, the request's `origin` ([AUTHORITY.md](./AUTHORITY.md#the-fields)): for a request a callable's call makes it is the callable's issuer, whose work the call is ([CALLABLES.md](./CALLABLES.md)), and under `admin/sudo` it is the user. It is identity, not namespace: an agent asking is recorded as itself, not as its owner. The turn also records its route, where the request started and each handover that brought it (a direct start, a sign-in, an access token, a binding, the scheduler, a callable, `admin/sudo`), venue-internal and never a bearer ([AUTHORITY.md](./AUTHORITY.md#provenance)); a turn stored before routes may carry its channel's `authentication` record instead (AUTH.md §5.3). The envelope and task record a turn is built from carry the same fields, from the request context only. Assistant turns carry none of these (they are the agent's own output). The LLM runtimes' context assembly renders them as a `From` element (AGENT_CONTEXT.md §1.2, COG-20 §4) before every incoming turn except the owner's when where it came from has not changed.

Sessions live at `g/<agent>/sessions/<sid>/` in the agent's lattice namespace. The hosting venue mints the id; counterparties echo it on subsequent requests, exactly as in MCP.

A session is *just data* — the framework doesn't enforce a particular shape for state or history beyond the standard fields. Different adapter configurations can use sessions differently.

### 2.1 What a session is NOT

- Not a job (jobs are per-request execution units; sessions span many jobs)
- Not a task (tasks are discrete actionable items, often within a session)
- Not a transition (transitions are ephemeral compute steps within a session)
- Not a project (projects are domain state — a tree of briefs, plans and deliverables — that sessions may reference but don't own; see [PROJECT.md](./PROJECT.md))
- Not a memory store (cross-session facts/decisions belong in a separate memory layer — §9.2)

---

### 2.2 External agent sessions

An agent with an explicit implementation facet uses the same `agent:chat` and
`agent:request` operations as a native agent. See
[AGENT_LOOP.md §2.2.1](./AGENT_LOOP.md#221-agent-definitions-and-external-implementations)
for its definition and creation.

Omit `sessionId` on the first call to create a Covia session. Reuse the returned
Covia `sessionId` on later calls to continue that conversation. A supplied unknown
ID is rejected; omitting it starts a separate conversation. Provider IDs never
replace this public Covia ID.

Each turn sent to an external agent is recorded in its Covia session with its
`caller` and the request's `route`, from the request context only, as a native
agent's user turn is. Claude Code is also told who sent the turn: its prompt is
the `From` line a native agent would see before the turn
([AGENT_CONTEXT.md §1.2](./AGENT_CONTEXT.md#12-instruction-labels-and-data-boundaries),
in the `bracket` dialect), a blank line, then the turn's content. Where a
native agent would see no line, the prompt is the content alone. Continuity is
measured against what the backend has answered: a backend conversation not yet
begun is the start of the conversation, and the previous turn counts only when
the backend replied to it, so the owner's turn after one it did not answer is
named. The session keeps the content as sent. A2A endpoints and Covia venue
proxies receive the content alone: the line names the venue's users and
routes, which are not for a service outside the venue.

| Implementation | Provider conversation identity |
|---|---|
| Claude Code | Claude session ID, passed to subsequent run turns for resumption |
| A2A | Remote `contextId`; a task ID identifies work within that context |
| Covia venue proxy | Destination agent's Covia session ID |

The hosting venue persists the mapping under
`g/<agent>/sessions/<sid>/external/sessionId`. While a turn is active,
`external/jobId` holds its local parent Job ID. The parent checkpoints a separate
backend Job before starting provider work. Each new chat or request therefore
creates new Jobs while retaining the conversation identity. A task ID and a
session ID have different lifetimes.

The local session records the initial input and returned reply in its frames.
`agent:sessions` and `agent:history` expose those local records, not the
provider's complete internal history or every continuation message. The provider
owns its working context; subsequent calls use its saved conversation ID rather
than replaying the local transcript.

**Turn and message rules.** One turn may be active per external session; a second
chat or request for that session is rejected until it finishes. Different sessions
remain independent. `agent:message` can continue an active task or session turn
where the backend supports delivery (A2A; a Covia task proxy only when the far
job takes messages, which a native agent's does not). Claude run turns
reject delivery, and idle notifications are unsupported. Once a turn finishes,
continue with another chat or request using the same Covia `sessionId`.

**When the agent can't be reached.** A turn whose backend never learns whether
the agent took it fails with the code `a2a:no-response` or
`remoteagent:no-response`: the agent may have the message, and the venue does not
send it again. An A2A agent that no connection could be made to has not received
it, and the turn fails with `a2a:not-sent`. The session takes the next turn either
way. Once the agent has accepted a turn, the venue follows it however long that
takes, and an outage does not fail it.

**When an A2A agent asks.** A Task in `TASK_STATE_INPUT_REQUIRED` ends an
`agent:chat` with the question as `response`, and the session's next chat or
request answers it, on the same Task. An answer the agent refuses fails that turn
and lets the Task go: the next turn starts a new one in the same A2A context. An
`agent:request` stays open, since a question is not its result: its job is
`INPUT_REQUIRED` with the question as its progress, and `agent:message` with its
`taskId` answers. A Task in `TASK_STATE_AUTH_REQUIRED` leaves either open in the
same way, as the agent may go on by itself once it is authorised.

**Cancellation and recovery.** Ordinary Job cancellation requests cancellation of
the backend task; it does not erase the conversation or prove remote cessation.
On restart, the parent reattaches to its recorded backend Job, and the provider
adapter determines whether that Job can be recovered. Missing handles and
uncertain submissions are not replayed. A remote Covia proxy reconnects as it
first connected, unless it signed in as its caller, whose credential the venue
does not keep: its recovery fails, naming the remote task and its venue. A local
proxy follows its task again as the agent it acts for, in the context its job
kept (ADAPTERS.md, External agent interactions).
Resuming a provider conversation on a later turn does not recover an interrupted
turn. Any provider session identity extractable on failure or cancellation is
retained for later calls.

**Current limits.** Native session mutations, including compaction, deletion,
renaming, context reload and task cancellation through native agent operations,
are rejected for external agents. Stop active external work by cancelling its Job,
or with `agent:cancelTurn`, which cancels the one its session is running.
The native session behaviour documented below remains unchanged.

---

## 3. Patterns Supported

All variations of the same primitive:

| Pattern | Session shape | Example |
|---------|---------------|---------|
| **Chatbot** | One session per (agent, user); long-lived dialogue | Personal assistant |
| **Customer support** | Session per ticket; counterparty = customer DID | Helpdesk agent |
| **Investigation** | Session per topic; agent accumulates findings in-channel | Audit agent |
| **Pipeline worker** | Session per pipeline run; ephemeral, completes | AP demo (Bob, Carol) |
| **One-shot** | Single-turn session that completes immediately; effectively stateless from caller's POV | Pure extraction (Alice) |

The same agent can run many sessions concurrently — a counterparty may hold several concurrent sessions with the same agent, distinguished by id and title.

Long-lived work (projects, plans, deliverables) that persists beyond any one conversation is not modelled as a session — see [PROJECT.md](./PROJECT.md).

---

## 4. Storage Layout

Each scope has **one** state bucket accessed via a single shorthand. No parallel `state` fields — the shorthand IS the scope's state.

```
g/<agent>/
  config              — agent-level config (identity, default tools, caps, model, transitionOp)
  timeline            — audit log of session/task events
  tasks/              — Index of tasks (jobs assigned to this agent), keyed by
                        taskId. **Task ID == caller's request Job ID** — the
                        request Job is the system of record; the task entry is
                        the in-flight instruction keyed by that same ID.
  sessions/           — Index of sessions, keyed by sid
    <sid>/
      meta            — {parties, title?, created, updated, turns, tokens?}
      frames/0/
        historyVersion — storage version (1)
        history        — append-only turns and summary references
        contextStart   — first position selected for model context
        declined       — entries a model provider declined, by position
      pending         — messages queued for next transition (§5.5.2)
      c/              — session-scoped user scratch (the `c/` shorthand)
      summaries       — instruction → latest timestamped summary result (§5.1.2)
```

This diagram defines the session container, not the encoding of model context.
The exact context-bearing cells under `frames` and the session/frame load tiers
are defined only by [AGENT_CONTEXT.md §1.1](./AGENT_CONTEXT.md#11-durable-context-state-contract);
this document does not repeat them.

Other framework-managed fields on the agent record (status, scheduling, error, caps, timeline entries) are documented where they are authoritative — see [GRID_LATTICE_DESIGN.md §4.3](./GRID_LATTICE_DESIGN.md) for the top-level shape, and [AGENT_LOOP.md](./AGENT_LOOP.md) for wake state (§4.6) and timeline entry structure.

**User scratch space** for the agent, session, and task lives in the virtual namespaces `n/`, `c/`, and `t/` respectively — see [GRID_LATTICE_DESIGN.md §4.5](./GRID_LATTICE_DESIGN.md). Task scratch is the task Job's own, kept once with that Job while the task is open ([JOBS.md](./JOBS.md#scratch)); it is not duplicated on the transient `g/<agent>/tasks` queue row. These are for arbitrary user data; framework-managed state (status, `wakeTime`, task input/result, etc.) is accessed through dedicated APIs, not via these shortcuts.

Tasks and sessions are **orthogonal**. A task is a Covia job assigned to the agent; a session is a conversational scope. A task MAY reference a session it was spawned from (via `sessionId` inside its taskdata) but does not live under it. A session MAY reference the tasks it spawned, but its history doesn't require one.

**Agent and session scratch persist** (subject to user deletion). For `n/` and `c/` the scope lifecycle only governs *where writes are directed based on the current context*, not when data is removed: session archive and agent termination do not wipe the corresponding scratch, which remains at the full lattice path as audit data. **Task scratch does not**: `t/` is the working state of the task's Job and goes when the task ends, so whatever is to outlast the task belongs in its result or in `c/`, `n/` or `w/`.

### 4.1 User-scratch shorthands

Three virtual namespaces expose user-writable scratch scoped to the agent, session, and job/task:

| Shorthand | Scope | Typical use |
|-----------|-------|-------------|
| `t/` | Job (= task when task is focused) | Working notes for this unit of work |
| `c/` | Session | Conversational context, topic notes |
| `n/` | Agent | Long-term memory, persona, cross-session state |

`w/` and `o/` are the user-level workspace and operation-registry namespaces (see [GRID_LATTICE_DESIGN.md §4](./GRID_LATTICE_DESIGN.md)).

Resolution rules, lifetimes, scoping inheritance, and the split between user scratch and framework-managed state are defined in [GRID_LATTICE_DESIGN.md §4.5](./GRID_LATTICE_DESIGN.md).

### 4.3 Session metadata shape

```json
{
  "parties": ["did:key:z6MkAgent...", "did:key:z6MkUser..."],
  "title": "AP demo improvements",
  "created": 1776079053991,
  "updated": 1776082534100,
  "turns": 47
}
```

The id is the enclosing Index key: an opaque, venue-minted 16-byte value rendered as hex at API boundaries. `parties` records participants, title is optional and human-facing, and `updated` ratchets from persisted turn timestamps. `parties` grants nothing beyond the session itself: it decides who may add to the session, not what anyone may do elsewhere.

**Who may add to a session** (security#52). Admission (`config.accepts`) decides who may ask the agent at all. A caller that names an existing session — `sessionId` on `agent_request`, `agent_chat` or `agent_message`, or A2A `contextId` — must also act for one of these, as admission means acting for ([AUTHORITY.md](./AUTHORITY.md): a principal itself, or an agent whose controller chain leads to it):

- the agent's owner, or its controller;
- the agent itself;
- whoever the session's own `accepts` (§4.4) admits, when it has one; otherwise one of the session's `parties` (its starter). A session's `accepts` replaces its parties, so it may leave out the one who started it.

Anyone else gets `agent:unknown-session`, worded as for a session that does not exist, so the refusal says nothing about whose sessions exist. A session the venue chose rather than the caller takes any sender: a channel binding's conversation (the binding keeps the conversation's session and authenticates its members), and the venue's own deliveries into the session that asked (a HITL answer, a tracked call's outcome). A message continuing a task is gated by access to the task's Job instead.

### 4.4 Session settings

A session may carry its own settings, `config` on its record: agent config keys whose values apply in that session in place of the agent's, composed over the agent's config as `agent:update` composes a change, so a map-valued setting states only the keys it changes. Every setting is optional; one the session does not carry is the agent's, so a session without settings runs on the agent's config exactly. The settable keys are a fixed list (`Session.SETTINGS`), so a setting the venue reads only from the agent's record, such as `caps`, cannot be given a session value it would not enforce.

| Setting | In the session |
|---------|----------------|
| `accepts` | Who may talk to the agent in this session and add to it, in the grammar of the agent's `config.accepts` (`"owner"`, `"venue"`, `"anyone"`, or an array of principal DIDs). It stands for the agent's `accepts` there, wider or narrower: talking within a named session is checked against the session's resource `<owner>/g/<id>/sessions/<sid>`, which a grant or caps over the agent also cover ([UCAN.md](./UCAN.md) §3.1). It replaces the session's parties too, so it can close a session to the one who started it. `"owner"` closes the session to all but the agent's owner, the owner's other agents included, as it does on an agent, and only the owner in person, which a request through an access token of their own is, replaces or clears it, or widens a session of an agent whose own `accepts` is `"owner"` ([RULES.md](./RULES.md#an-agents-accepts)). Without it, the agent's `accepts` admits callers and only those §4.3 lists may add to the session. |
| `llmOperation`, `model`, `url`, `apiKey`, `modelOptions`, `modelProfile`, `providerOptions` | The model the session runs on: its cycles, queries, summaries and `agent:context` use it, and the agent's other sessions keep the agent's. A session naming another `llmOperation` does not inherit the agent's model, endpoint, key, provider options or profile ([MODELS.md](./MODELS.md) §3). A model that cannot be used fails only that session's work, not the agent ([AGENT_LOOP.md](./AGENT_LOOP.md) §3.4). A session of an external agent cannot set them: its backend chooses its model. |

Settings are given when a session is created, as `sessionConfig` on `agent_request` or `agent_chat`, and changed later with `agent:updateSession {agentId, sessionId, set?, remove?}`: each setting `set` gives replaces the session's, each `remove` names is cleared, so the agent's applies again, and the rest are kept. A setting's value is never null, and a setting cannot be both set and removed. Either needs what changing the agent's config needs: `agent/write` on the agent and its controller's authority, checked against the controller the record holds as the change is made. Whoever may reconfigure the agent could change its own `accepts` anyway, so letting them open or close one session gives them nothing new; where the `accepts` in force is `"owner"`, only the owner in person, their own access tokens included, opens either ([RULES.md](./RULES.md#an-agents-accepts)). The config a session would run with is validated, and warned about, as `agent:update` validates the agent's. An external agent's sessions (§2.2) take `agent:updateSession` too: the venue, not the backend, decides who may talk in them.

---

## 5. API Surface

### 5.1 Three intake operations

The boundary surface has three distinct ops that encode the caller's intent. The agent's transition contract is uniform — the framework dispatches the agent's response based on which op queued the work (§6.3).

```
agent_request   agentId=X  sessionId=Y?  input=...      — submit a tracked task. Caller awaits result.
agent_chat      agentId=X  sessionId=Y?  message=...    — synchronous request for a response. Caller awaits next response.
agent_message   agentId=X  sessionId=Y   content=...    — fire-and-forget notification. No response expected.
agent_trigger   agentId=X  sessionId=Y?                 — wake the agent. No payload, no response.
```

| Op | Queue | Caller waits? | Completion semantics |
|----|-------|---------------|----------------------|
| `agent_request` | `tasks` Index | yes (Job) | Agent completes, fails or parks the task (`complete_task` / `fail_task` / `park_task`); a task left open waits while a wake time, a HITL ask or a late tool call will bring it back, and otherwise the cycle's reply is its result (§6.3) |
| `agent_chat` | session `pending` (as an awaiting waiter) | yes (Job) | Agent's next `response` on this session completes every chat whose message a cycle has taken (§5.5.2). Not serialised — several may await one session. Typically continues an existing session (`sessionId` supplied); mints a new one on first contact |
| `agent_message` | session `pending` | no | Agent processes whenever; any `response` lands in session history |
| `agent_trigger` | none | block on cycle quiesce/yield | **Fallback kick** — nudges the run loop, no payload, no result-await. Callers wanting output should wait on a task/chat Job from `agent_request` / `agent_chat`. |

An agent may end a turn without a reply: a final message with nothing in it. That is an outcome, not a failure — the chat completes with an empty `response`, and the turn stays in the conversation as the agent's, so a later reader can see a message went unanswered. It is never sent back to a model as an empty message, which providers reject; the next inference simply sees the messages either side of it.

A caller may name the id of a session it creates (`agent_request`, `agent_message`), or let the venue mint one. Per-op rules are detailed in §5.5; summary:

Session-id inputs take the form every id does ([OPERATIONS.md](OPERATIONS.md)). Operation responses use canonical hexadecimal.

- `sessionId` supplied + session known → continue that session (caller echoes the id, A2A/MCP-style)
- `sessionId` supplied + session unknown → `agent_request` and `agent_message` create the session under that id; `agent_chat` refuses it
- `sessionId` supplied + a session the caller may not add to → `agent:unknown-session`, worded as for one that does not exist (see *Who may add to a session*)
- `sessionId` omitted on `agent_request` / `agent_chat` → venue mints a new session, returns the id
- `sessionId` omitted on `agent_message` → **error** (messages require a session)
- `sessionConfig={...}` on `agent_request` / `agent_chat` → the created session's own settings (§4.4). Creation-time only, like `loads`; change them later with `agent:updateSession`
- `loads={...}` on `agent_request` / `agent_chat` → declared loads on the minted session's root frame ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §7.2): skills to pre-load, notes, re-run operations, job results, extra tools and skill sources. Mint-time only; the A2A front door and `agent_message` cannot pass it — pre-mint a session with `agent_request`/`agent_chat` and hand out its id

**Why three ops, not flags on one op.** Each op encodes a distinct caller intent (long-running task vs. wait-for-reply vs. notify). The agent doesn't have to declare its mode — the framework already knows what to do with the agent's response based on which queue picked the work. This eliminates the "is this response a task completion or a chat reply or both?" ambiguity that comes from a single intake op + per-call flags.

### 5.1.1 One-off queries

`agent_query` (`v/ops/agent/query`) takes `{agentId, message, sessionId?, includeSteps?}`
and returns the agent's answer value directly (text or structured output).
For example, `{agentId: "assistant", message: "Summarise the discussion",
sessionId: "<existing-session-id>"}` reads that conversation without adding
the question or summary to it. Omitting `sessionId` uses fresh conversation
context and creates no session; an unknown supplied id is an error.

Set `includeSteps: true` to receive `{response, steps, tokens?}` instead of the
answer alone. `steps` contains this query's model-call records in order,
including the final reply: `{ts, ms, op, model?, reply | error, calls?}`.
Replies retain any thinking data actually supplied by the provider; tool
arguments are in `reply.toolCalls`, and executed results in
`calls: [{id?, name, ms, result?, isError?, frame?}]`. A child goal's `frame`
contains its own `inferences` array in the same step shape, even after that
child frame was popped from the local conversation. Standing prompt context,
input bands and the prior session conversation are not copied into steps.
This is recorded output, not reconstructed reasoning. Custom transitions
without a cycle record return `steps: []`. `tokens` is included only when
usage was measured. Session history and the agent timeline remain untouched.

A query snapshots the agent's configuration, state and optional session root
conversation, including loaded context. It invokes the configured transition
under the agent's identity with the same `agent/message` authorization and
admission as chat. It does not enqueue work, drain pending messages, execute
unfinished child goals, claim a session cycle, or merge the transition result
into the agent's state, sessions or timeline. It can run independently while
the normal run loop is active. Suspended and terminated agents are rejected.

The configured tool loop still runs: tools may have real side effects.
Context/skill/tool loads and compaction during the query affect only its local
conversation. Failures fail the query Job without suspending the agent;
cancellation signals that independent transition. Normal Job recording and
token accounting still apply. Use chat for a durable conversational turn,
request for tracked task delegation, and query for an answer that should not
become part of the conversation.

### 5.1.2 Saved summaries

`agent_summarise` (`v/ops/agent/summarise`, British spelling) takes
`{agentId, sessionId, includeSteps?}` and returns `{response, ts, turns, steps?, tokens?}`.
The session must already exist. It uses the same local-conversation runtime
as query, then saves the result in `sessions/<sid>/summaries`, keyed by the
exact effective instruction string:

```text
{
  "Summarise the agreed actions.": {response, ts, turns, steps?, tokens?},
  "What questions remain unresolved?": {response, ts, turns, steps?, tokens?}
}
```

`ts` is the publication time in epoch milliseconds. `turns` is the session's
`meta.turns` count captured before generation: how far through the recorded
root conversation this result covers. This count survives compaction. Repeating
the instruction without new recorded turns returns the saved result and timestamp
without inference or a state write, including when turns share a timestamp.
New turns make a later call refresh that instruction's entry; existing results
remain readable in the meantime. Each instruction retains its latest result.

There is no source hash or source-snapshot lookup. Queued messages, agent
config/state changes, scheduling, other sessions and other summaries do not
expire a result. Refresh is driven by new recorded conversation, not all
mutable context or external tool data. The summaries are separate from the
conversation: neither the instruction nor answer is appended as a turn, and
saving a summary does not compact history or add it to future model prompts.

The default instruction asks for a concise summary of key facts, decisions,
outstanding questions and next actions. A custom operation definition can
set a non-blank `operation.instruction`, for example:

```json
{
  "name": "Action summary",
  "operation": {
    "adapter": "agent:summarise",
    "instruction": "Summarise the decisions and agreed next actions."
  }
}
```

Conversation can continue during generation: publication preserves that newer
activity and saves the result with its original covered turn count. The next
call can refresh it. Concurrent different instructions both persist. For the
same instruction, a saved result covering as many or more turns wins, preventing
a late older generation from overwriting newer work. Equivalent generations
keep the first published result and timestamp. Provider failures, cancellation
before publication, a deleted/replaced session or a stopped agent leave saved
results untouched; a late completion never recreates a deleted session.

The stored summary is exactly the Job result. Steps are omitted by default;
`includeSteps: true` includes them in both memory and the result when generating
a summary. A cache hit returns the saved result unchanged: it neither reconstructs
steps that were not retained nor strips explicitly saved steps. Changing this
flag alone does not invoke the model or rewrite memory. A later refresh uses
that invocation's requested detail level. Concurrent equivalent generations
return the first published result, including its chosen detail level.

Returned `tokens`, when present, describe the original generation;
the cached invocation makes no model call. As with query, tools may have real
side effects and pending messages are not consumed. Because this operation
writes session metadata, it requires `agent/write` authority, including when
the saved result is already current.

### 5.2 Session listing and history

This section describes the current operations. The common history foundation
for [#597](https://github.com/covia-ai/covia/issues/597) is specified in
[AGENT_CONTEXT.md §1.3](./AGENT_CONTEXT.md#13-append-only-history-and-active-context-597):
append-only retained history, a separate active context selection, pure
rendering and the remaining design for complete policy-aware navigation. Full execution replay and
historical execution checkpoints are not required.

| Op | Purpose |
|----|---------|
| `agent:sessions` | List bounded session metadata, newest first; owners pass `agentId`, the running agent may omit it |
| `agent:history` | Read a session's history as stored, by position |
| `agent:sessionRead` | Legacy, for existing callers: a bounded transcript of completed turns |
| `agent:renameSession` | Set or clear a session's human-facing title (owner management surface) |
| `agent:compactSession` | Select owner-supplied assistant memory for an idle session while retaining the covered history |
| `agent:reloadContext` | Clear an idle session's materialised provider prefix so the next inference rebuilds current prompt/tools/pinned context; conversation and loads stay exact |
| `agent:deleteSession` | Permanently remove a session (owner management surface; audit-sensitive) |

The listing and history operations have two explicit modes. From an agent execution context, omitting `agentId` self-scopes the call and requires only invocation capability for the exact operation asset. An owner or other authorised caller supplies `agentId`; normal `crud/read` resolution for `g/<agentId>` then applies. Neither mode confers generic `g/` read access. `agent:sessions` leaves out the caller's own session. Missing and policy-vetoed sessions both produce exactly `{"found":false}` from `agent:history`, avoiding an existence oracle; venue policy applies to the session the caller is in as to any other.

`agent:history` returns a session's root-frame history as stored, by position, 0 being the oldest entry: user and assistant turns, tool calls and results in full, unanswered turns, diagnostics, compaction summaries and opaque provider continuation data. Each entry is whole except for a turn's route, which is venue-internal and shown only by the agent's `From` element (AGENT_CONTEXT.md §1.2). The incoming messages and answers of the exchanges a compaction kept are stored again after its summary, each marked `repeatOf` with its original's position; their originals, with the exchanges' tool calls and results, stay where they were. A reader showing the conversation once skips either the marked repeats or the originals they name. `start` and `end` select a range, `end` not included, and `limit` (default 20, at most 100) bounds the entries returned; it counts entries, not bytes, and each entry comes back whole. With no range it returns the newest entries, with `end` alone the newest `limit` before it, and with `start` alone it reads forward. A position past the end of the history reads as the end. Omitting `sessionId` reads the session the caller is in or, outside one, the newest visible session.

The result is `{found, sessionId, start?, next?, entries}`. `start` is present only when the input had none, and is the position of the first entry returned. `entries[i]` is at position `start + i`, and `next`, present when the range was longer than `limit`, is the position to continue from. To go further back, pass the position the last read began at as `end`.

A compaction summary stands for the range in its `historyRange`. In an agent's context it reads `[Compacted: turns a–b] …`, and `start=a, end=b+1` reads those entries back; a summary among them names its own range, read the same way.

`agent:sessionRead` is the legacy read for existing callers; new callers use `agent:history`. It returns `{found, sessionId, title?, created, updated, turnCount, messages, truncated, older}`, holding completed user and final-assistant turns and compaction summaries, each summary marked `compacted` with the `turns` it stands for and their `from` and `to`. Tool calls, tool results, diagnostics, unanswered turns and provider continuation data are left out. `maxTurns` (default 20, at most 100) and `maxChars` (default 8000, at most 100000) bound the result, keeping the newest; `skip` passes over that many of the newest messages and `older` says whether earlier ones remain; `archiveDepth` (at most 8) opens nested compaction records. The caller's current session and unfinished sessions return exactly `{"found":false}`. With `current: true`, an agent instead reads the session it is in, only what is no longer in its context, with `from` and `to` naming the turns of a summary, both included.

`agent:compactSession` is the explicit owner management surface and requires agent-write authority. It only mutates a quiescent session. It keeps the session's last `keep` exchanges (default: the agent's `compactKeep`, 5 if unset) as their incoming messages and answers, without their tool calls and results, so the summary should cover what comes before them; a session of that many exchanges or fewer is left unchanged ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §5.6 defines an exchange). Versioned frames append a summary with `historyRange` coverage of the replaced entries, repeat the kept messages and answers after it and advance `contextStart` to the summary; legacy frames retain the replaced vector under `items`. Provenance is stamped on the summary, and the Job returns only bounded metadata rather than a second copy of the transcript: `compacted`, `archivedTurns` (the entries replaced), `keptExchanges` and `turnCount`. What the agent loaded stays loaded, unless `keepLoads` lists the keys to keep: the same update then drops its other loads, and the result names them in `droppedLoads` ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §5.6). Future turns append after the kept exchanges normally. The in-band `compact` harness tool applies the same transform from either built-in LLM runtime, with the agent's `compactKeep`.

`agent:reloadContext` is the explicit same-config refresh operation. It requires
agent-write authority and a quiescent session, and delegates entirely to the
cache-projection rules in [AGENT_CONTEXT.md §1.1](./AGENT_CONTEXT.md#11-durable-context-state-contract).
It never changes durable conversation or loads. Declarative config changes are
handled automatically on the next inference; uncached models have no retained
projection to refresh.

Trusted venue modules may register an `AgentAdapter.SessionVisibilityPolicy`. Policies compose by intersection: any veto hides the session, and policy failure hides it as well. This gives applications a narrow private-conversation rule without duplicating transcript rendering or granting agents raw session-tree access.

#### 5.2.1 Embedded callers and storage compatibility

Storage migration must preserve existing caller behaviour. Embedded Java hosts
can call these existing functions directly; no new REST endpoint is required.

| Existing need | Supported accessor / replacement |
|---------------|----------------------------------|
| Read `frame.conversation`, including nested summary `items`, for an existing inspector, export or archive walker | `GoalTreeContext.archivedConversation(frame)` |
| Read the selected entries for current model context, leaving summaries unexpanded | `GoalTreeContext.activeConversation(frame)` |
| Render selected entries as native messages and summary memory | `ConversationRenderer.renderFull(frame, dialect)` |
| Preserve the current bounded, completed-cycle retrospective projection | `ConversationRenderer.historical(frame, maxTurns, maxChars, archiveDepth)` |
| Read a frame's history by position, unchanged | `ConversationHistory.open(frame).read(start, end, limit)` |
| Append stored turns without knowing the frame format | `GoalTreeContext.appendTurn(frame, turn)` / `appendTurns(frame, turns)` |
| Read a session transcript through the TypeScript SDK | `(await agent.getSession(id)).conversation`, or `await agent.transcript(id)` |

For example, replace a direct `frame.get(Agent.KEY_CONVERSATION)` read with:

```java
AVector<ACell> conversation = GoalTreeContext.archivedConversation(frame);
```

For a legacy frame this returns its original vector. For a versioned frame it
reconstructs the equivalent nested shape from backward summary ranges. Existing
walkers of `{summary, turns, items}` can continue unchanged, including callers
that select only archived turns or inspect summaries separately. Both formats
retain entry order, provenance, structured content, tool exchanges and the
unfinished tail. Missing conversations return null; an existing empty
conversation returns an empty vector. Invalid formats throw instead of silently
selecting a different history. Child frames remain separate: choose the frame
whose conversation the caller needs.

`history(frame)` is a storage accessor, **not** a drop-in transcript replacement:
legacy frames still contain nested archives, while versioned histories include
both original entries and their summaries. `activeConversation(frame)` likewise
does not recreate `items` for an existing archive walker. Use
`archivedConversation(frame)` for that compatibility contract. It performs no
writes, source refresh or cached-prefix changes and imposes no archive-depth cap.

These raw accessors do not authorise reads or filter content for a recipient.
Existing hosts retain their access checks, private-session exclusions, audience
rules and output budgets. Do not replace a filtered agent-facing view with a
raw accessor. `Agent.KEY_CONVERSATION` remains available for legacy data,
but new frames no longer store that field. Clients reading raw lattice paths
must update before venue migration; the TypeScript SDK's transcript accessor
already handles both formats. General history navigation remains tracked in
[#597](https://github.com/covia-ai/covia/issues/597), and the broader owner view
in [#461](https://github.com/covia-ai/covia/issues/461).

`ConversationHistory` is also available as a **preview Java API** for explicit
frame-history range reads; see [AGENT_CONTEXT.md §1.3](./AGENT_CONTEXT.md#13-append-only-history-and-active-context-597).
Its API is not yet stable, and adopting it is not required for existing caller
compatibility. It adds no REST surface and does not change the operations above.

### 5.3 Discovery via standard lattice ops

```
covia_list  path=g/Assistant/sessions                       — all sessions
covia_read  path=g/Assistant/sessions/<sid>/meta            — one session's metadata
covia_read  path=g/Assistant/sessions/<sid>/frames/0        — frame record (check its storage format)
```

These generic operations remain the owner/operator inspection surface and require the corresponding lattice capabilities. Agent configurations should receive the exact `agent:sessions` / `agent:history` invoke capabilities instead of broad `g/<agent>/sessions` read access.

### 5.4 Default session rule

**Every interaction belongs to a session.** Missing `sessionId` → venue mints a new one, returns it in the response, caller echoes it on subsequent requests to continue.

| Request | Behaviour |
|---------|-----------|
| `sessionId` absent | Venue mints new session, creates it, returns id in response alongside the result |
| `sessionId` present and known | Continue that session |
| `sessionId` present and unknown | Error (caller should retry without id to get a fresh session) |

This matches both A2A `contextId` and MCP `Mcp-Session-Id`:

> **A2A** — "Agents **MAY** generate a new `contextId` when processing a Message that does not include a `contextId` field. If an agent generates a new `contextId`, it **MUST** be included in the response... A `contextId` logically groups multiple related Task and Message objects, providing continuity across a series of interactions."
> — [a2a-protocol.org/latest/specification/](https://a2a-protocol.org/latest/specification/)
>
> **MCP** — server mints `Mcp-Session-Id` at initialisation, client echoes on every subsequent request; stale id returns 404 and forces re-initialisation.
> — [modelcontextprotocol.io/specification/2025-06-18/basic/transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)

**Properties:**

- **Protocol-compliant** — matches A2A and MCP without translation layers
- **No implicit continuity** — a fresh request always gets a fresh session; caller opts into continuity by echoing the id, not by any per-caller default
- **Uniform audit** — every interaction has a `{sessionId, parties, started}` record, whether one-shot or long-lived
- **Session-local history** — conversation lives in the session; the agent-level timeline is a thin audit log of session events
- **One transition path** — adapters always see a session; no two contracts to maintain (§6.1/6.2)

**Pipeline agents (Alice, Bob, Carol).** Each invocation gets a short-lived session that completes in one or two turns. The orchestration supplies `sessionId` if it wants Bob's enrichment and Carol's decision grouped under the invoice's pipeline session; otherwise each agent gets its own per-invocation session. Mild overhead (one session record per invocation) buys uniform provenance.

**Per-caller continuity.** Not a framework default — it's a caller pattern. A chatbot client that wants "one ongoing conversation per user" stores the minted `sessionId` alongside the user profile and echoes it. The framework doesn't need to know.

### 5.5 Messages and session routing

The four intake ops play different roles, so they have different rules for missing `sessionId`:

| Op | `sessionId` absent | `sessionId` present and known | `sessionId` present and unknown |
|----|--------------------|-------------------------------|---------------------------------|
| `agent_request` | Mint new session, return id with task result | Continue that session | Create the session under that id |
| `agent_chat` | Mint new session, return id with response | Continue that session | Error |
| `agent_message` | **Error** — messages require a session | Append to session history, wake agent if sleeping | Create the session under that id |
| `agent_trigger` | Wake agent (no session scope) | Wake agent scoped to that session | Error |

**Why the asymmetry.** `agent_request` and `agent_chat` can both mint on missing — but for `agent_chat` that's the *first turn* case, not the typical one. The normal case for `agent_chat` is **continuing an existing session** (sessionId supplied) — that's what conversational interaction looks like once it's underway. Mint-on-missing exists so first contact doesn't require a separate "start session" call. By contrast, `agent_message` is inherently conversational and a message without a conversation doesn't make sense, so it errors on missing.

This matches A2A: their `message/send` is effectively our `agent_chat` — synchronous, returns a response, normally continues a context (and may create one on first contact). Our `agent_request` is the heavier "submit a task" cousin (Job tracked, may take long, completion is explicit). Pure conversational continuation (our `agent_message`) requires an existing context.

**Conversational flow:**

```
client → agent_request {agentId, input: "hello"}            ← no sessionId
         ← {sessionId: "s-01HX...", result: "hi there!"}

client → agent_message {agentId, sessionId: "s-01HX...",     ← echoes id
                        content: "what's the weather?"}
         ← {queued: true}

client → agent_message {agentId, sessionId: "s-01HX...",
                        content: "thanks"}
```

#### 5.5.1 Where messages live

All conversational traffic is session-scoped. Messages land in `sessions/<sid>/pending`, and the next cycle on that session takes them into `sessions/<sid>/frames/0/conversation` as it starts. There is no agent-level inbox — conversation lives with the conversation.

#### 5.5.2 Multiple messages before the agent transitions

If a caller sends several messages on the same session while the agent is still sleeping or mid-transition, they queue at session level, not agent level:

```
g/<agent>/sessions/<sid>/
  frames/0/conversation — appended turns (processed)
  pending    — messages received but not yet taken by a cycle
```

`pending` holds two kinds of envelope: a **chat**, from `agent_chat`, which names its chat Job and waits for a reply, and a **message**, from `agent_message` or a venue delivery such as a HITL answer, which waits for none. A cycle takes the head of the queue, in order, into the root-frame conversation in one transaction, before the transition runs ([AGENT_LOOP.md §4.4](./AGENT_LOOP.md)):

| Cycle | Takes from `pending` |
|-------|----------------------|
| The session's own | The messages ahead of the first chat, and that chat |
| A task's, in the session | The messages ahead of the first chat; a chat waits for a cycle of its own, since the task's cycle replies to the task |

The rest waits for later cycles, so the messages before a chat are read with it, and every later chat sees them in the conversation. This preserves ordering per-session and prevents interleaving across sessions — conversation A can't disrupt conversation B's turn assembly.

**The agent's queue.** Each cycle takes the oldest work the agent has: a ready task, or a session's queued envelopes, whichever arrived first, a task winning a tie. A task stands in the queue by its request Job id, a chat by its chat Job id, and a message by the `queued` value stamped on it at intake; all three come from the venue's one increasing sequence, so the queue is in order of arrival across tasks and sessions. A task that parks ([AGENT_TASKS.md](./AGENT_TASKS.md) §6) goes to the back of the queue: `queued` on its row records where it stood when it parked, and it is taken from there when it is ready again, so a task that keeps coming back cannot hold up the rest.

**Chats are not serialised.** A session may hold several `agent_chat` calls awaiting at once — a caller sending three messages before a reply arrives is never rejected. Each is a waiter: an envelope in `pending` carrying its chat Job id, and the Job, PENDING while the envelope is queued. Taking a chat's message makes its Job STARTED, and the reply of the cycle that took it completes it: one reply per chat, each to its own message. A cycle that ends without a reply has said nothing, which is an outcome, not a failure: its chat completes with no `response`. Only a failed cycle fails its chat, with the reason. Cancelling a chat Job withdraws its message while it is still queued, and stops the turn answering it once a cycle has taken it; the message then stays in the conversation ([AGENT_LOOP.md §2.5.2](./AGENT_LOOP.md)). `deleteSession` fails every waiter on the session. The in-memory waiter set is a convenience: the durable record is the envelope and the chat Job, and a chat whose envelope is still queued is registered again at boot ([AGENT_LOOP.md §6.1](./AGENT_LOOP.md)).

#### 5.5.3 Agent-to-agent messages (pipelines)

When one agent messages another as part of a shared pipeline run, the orchestration mints a single "pipeline session" up front and passes the `sessionId` to every agent it invokes. Each agent appends its turn to the shared session's history, and Carol can see that Bob has already recorded his enrichment in the same session without cross-agent lookups.

When agents correspond outside an orchestration (Bob asks Carol a question on his own initiative), each participant's `agent_message` / `agent_request` still follows the mint-on-missing rule: the first outbound call mints a session, subsequent calls echo the id. The two agents share one session because they share the id, not because of any special "agent-to-agent" machinery.

Across users, the target decides. An agent may talk to another user's agent when the target's owner has admitted it — `config.accepts` on the target record: `"venue"` for the venue operator and what acts for it, `"anyone"` for every caller, or a list of principal DIDs, each admitting that principal and the agents acting for it, such as `<userDID>` or `<userDID>:g:<agentId>`, each as far as the asking agent's caps cover asking — or when the caller presents a delegation for `agent/request` / `agent/message` on `<ownerDID>/g/<id>` (UCAN.md §5.3, #447). Either way the request stays the caller's own Job and the target agent runs as itself; the target sees who asked in its turn's `From` element, such as `agent <ownerDID>/g/<id> via agent` ([AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §1.2), never as a claim inside the message.

Shared pipeline sessions already have >2 parties in practice; formalising multi-party semantics is a future question (§9.3).

---

## 6. Transition Contract

Every transition runs inside a session — there is one contract.

### 6.1 Unified contract

Transitions see each scope's state by its shorthand name. The output is a single **response value** — what the agent wants to emit this turn (chat reply, task progress note, or task result). State writes happen during the transition via lattice ops; task completion/failure happens via dedicated venue ops invoked by the adapter (or by the LLM via the tool loop).

```
input: {
  agentId,
  n,                   — agent state snapshot (from g/<agent>/n/). Rare updates.
  session: {
    sessionId, parties, meta,
    c,                 — session state snapshot (from sessions/<sid>/c/). Common updates.
    frames,            — root conversation plus any goal-tree child frames
    pending,           — the messages this cycle took, already user turns in frames (§5.5.2)
    inCycle            — this cycle's claim on the session
  },
  task?: {             — present only when this transition is servicing a task
    taskId,
    sessionId?,
    t,                 — task state snapshot (the `t` field of the taskdata map
                         at g/<agent>/tasks/<taskId>)
    input              — the task's input payload
  },
  newInput             — the task's input this cycle shows, already a user turn in frames
}

output: ACell           — the response value (or null), appended to frames[0].conversation
```

If the return value is non-null, the framework appends it as the terminal turn in `frames[0].conversation`. A transition may also return `turns`: non-terminal assistant tool-call and tool-result messages that the framework inserts immediately before that terminal turn. This keeps one chronologically ordered audit transcript without making the framework understand provider-specific tool execution. For chat work, the return value also completes the chat Job. For task work, the agent (or LLM tool loop) invokes `agent:complete-task`, `agent:fail-task` or `agent:park-task`; a task left open with nothing to bring it back takes the return value as its result (§6.3).

**Stored history and model context.** The session retains and replays the complete transcript: user input, assistant tool calls, tool results, durable failure diagnostics, and the final assistant response. Existing history turns remain byte-identical and in order; compaction appends a summary and changes the active context selection. Tool calls therefore stay paired with their results, and a later inference extends the previous provider-shaped prefix instead of rebuilding a shorter projection of it.

**State updates during a transition.** All routed by RequestContext scoped to `(agent, session, task?)`:

| Intent | Action |
|---|---|
| Update agent state | `covia_write n/...` → `g/<agent>/n/...` |
| Update session state | `covia_write c/...` → `sessions/<sid>/c/...` |
| Update task WIP | `covia_write t/...` → current task's `t` |

**Completion ops invoked during the transition.** These are venue operations, not return-value flags. They read `(agentId, taskId)` from the transition's request context — since **task ID == caller's request Job ID**, no separate jobId is needed:

| Op | Effect |
|---|---|
| `agent:complete-task` (input: `result`) | Job → COMPLETE with `result`, task entry removed |
| `agent:fail-task` (input: `error`) | Job → FAILED with `error`, task entry removed |
| `agent:park-task` (input: `delay`, `reason?`) | Task stays open and comes back after `delay` ms, or sooner on new input ([AGENT_TASKS.md](./AGENT_TASKS.md) §6) |

All three are refused once the cycle's claim is revoked ([AGENT_LOOP.md §2.5.1](./AGENT_LOOP.md)): a suspended agent's task stays queued, and a stopped turn's is cancelled.

There is no `agent:complete_chat` op — chat completes via the return value.

**Framework-populated scope.** The transition runs under a request context scoped to `(agent, session?, task?)`. Any venue op invoked from inside the transition — directly or via the LLM tool loop — sees the correct scope without having to pass IDs explicitly.

**Session-field ownership.** Each session field has exactly one writer class, and cross-field consistency is per-CAS:

| Field | Writer | When |
|-------|--------|------|
| `pending` | intake (`appendSessionPending`) appends; the run loop takes | at cycle start, in the same CAS that lands the taken envelopes' user turns, for every runtime |
| `frames` | the run loop and the owning cycle | the run loop writes the cycle's input at its start and, for a runtime that does not write frames itself, its turns at the merge; both built-in LLM runtimes write live, fenced by the claim. Nothing replaces the frames wholesale. Context-bearing frame fields are defined only in [AGENT_CONTEXT.md](./AGENT_CONTEXT.md) §1.1 |
| `inCycle` | the cycle's claim ([AGENT_LOOP.md §2.5.1](./AGENT_LOOP.md)): issued as the cycle starts, ended by its merge, revoked by a stop and at startup | write fence only; it is never a wake signal or resume checkpoint |
| `meta.turns` | the common frame store / framework append | bumped in the same CAS as a root-conversation append |
| `meta.updated` | the common frame store / framework append | ratcheted to the newest persisted root-turn timestamp in the same CAS |

**Completion ordering.** `agent:complete-task` / `agent:fail-task` do not finish the caller's pending Job inline. The completion envelope is parked and drained after the transition's timeline + state writes commit. Only then is the pending Job completed. This ordering is load-bearing: any caller awaiting its task observes the timeline and lattice writes for its task before its await returns. Without the deferral, the venue op would race the framework's timeline write and callers could see an empty `taskResults` immediately after unblocking.

The framework around the transition:

1. Resolves or mints the session before invoking (§5.4)
2. Reads `n/`, `c/`, `frames`, `pending` (and `t` if a task is focused) from the lattice
3. Takes the cycle's input in one transaction: claims the session, and moves the head of `pending` (§5.5.2) and the task's next input into `frames[0].conversation` as user turns ([AGENT_LOOP.md §4.4](./AGENT_LOOP.md)). The chat it took, if any, becomes STARTED
4. Scopes the request context to `(agent, session, task?)` so writes and completion ops route correctly
5. Provides the snapshots as transition input under their shorthand names
6. Invokes the transition adapter
7. On adapter return:
   - Append adapter-emitted non-terminal `turns`, if any, to `frames[0].conversation`
   - If return value non-null → append one terminal turn to `frames[0].conversation`
   - Complete the chat the cycle took, if any, with the return value, or with no `response` when it is null (§5.5.2)
   - If task picked and neither resolved nor parked: parked if something will bring it back, otherwise settled with the return value (§6.3)
   - If message picked: no completion concept (return value already emitted to history)
8. On adapter throw → the picked task's Job or the chat the cycle took → FAILED with *technical* error (distinct from `fail_task` semantic failure), unless the agent cannot continue (§6.3)
9. Returns the sessionId in the response envelope (always)

Stateless adapters (pure extraction, one-shot classifiers) just invoke `agent:complete-task(result)` and return. Their session becomes a one-turn audit record.

### 6.3 Settling a task, and timeouts

Queue state is authoritative — the Job is the system of record (set by the completion op), the task entry is the in-flight instruction (removed by the completion op). For chat work, the return value completes the chat the cycle took; null completes it with no `response`.

A task cycle that exits with its task neither completed nor failed leaves it open. The task stays in the `tasks` Index, parked, while something will bring it back — a wake time (`agent:park-task`, or one the transition returns), an open HITL ask from its cycle, or a tool call from its cycle still running past its time limit — and runs again when that arrives. With none of these, the return value is the task's result, and a cycle without one fails it ([AGENT_TASKS.md](./AGENT_TASKS.md) §5–§6, [AGENT_LOOP.md §4.6](./AGENT_LOOP.md)).

**Iteration budget.** A task presented for a run's whole iteration budget without resolving is failed ([AGENT_LOOP.md §4.4](./AGENT_LOOP.md)).

**Technical errors.** If the transition adapter throws or returns an `error` (e.g., a request the provider refused, a provider that did not answer, a model silent for `llmTimeoutMs`), the framework catches it. If a task or chat was picked, the Job is failed with a *technical* error (distinct from `agent:fail-task`'s semantic failure), and the agent carries on with its other work. The difference is recorded in the Job's failure reason. A request the model's provider declined fails with the code `model:declined`, and the session stays usable: its declined content is kept for the people who read it and replaced by a notice for models ([AGENT_CONTEXT.md §1.4](./AGENT_CONTEXT.md#14-entries-a-model-provider-declined)). When the agent cannot continue (its model setup is wrong, or the venue fails), the agent is suspended instead and the picked task stays queued for after resume ([AGENT_LOOP.md §3.4](./AGENT_LOOP.md)).

**Layering: framework vs tool loop.** The framework only sees venue ops being invoked (`agent:complete-task`, `agent:fail-task`, `agent:park-task`) and the adapter's return value. There is no LLM-specific concept at the framework layer. Inside an LLM adapter, the tool loop wraps these as named tools the LLM can call:

- `complete_task` tool → invokes `agent:complete-task`, exits loop with the result as the return value
- `fail_task` tool → invokes `agent:fail-task`, exits loop
- `park_task` tool → invokes `agent:park-task`; the loop carries on
- Plain text response from the LLM (no tool calls) → exits loop with the text as the return value

A plain text response completes a chat Job, and completes a task the LLM neither resolved nor parked.

Non-LLM adapters call the venue ops directly with no tool-loop layer.

### 6.2 Adapter selection

All transition adapters receive the same unified input shape. There are no "session-aware" ops distinct from "sessionless" ops.

### 6.4 Chat adapter shape

The chat adapter is parameterised by two flags:

| Flag | Effect |
|------|--------|
| `framed` | Multi-frame mode. `subgoal` allowed; child frames summarise on return. When false, the session has a single flat frame and `subgoal` is disallowed. |
| `persistent` | Persist the frame stack across transitions. When false, a fresh root is built each transition. |

Flat + persistent is a chatbot. Framed + persistent is a durable goal history across completed attempts. Framed + non-persistent is a one-shot decomposition.

Harness tools are defined in [AGENT_LOOP.md §3.6](./AGENT_LOOP.md#36-tool-palette). Both runtimes share their implementation and the conversation representation; only goaltree's frame controls (`subgoal`, `complete`, `fail`) depend on multi-frame mode.

---

## 7. Lifecycle

```
Created → Active → Idle → Archived
                 ↓
              Suspended (on error)
```

- **Created** — new session, no turns yet
- **Active** — recent activity (configurable window, default 24h)
- **Idle** — no recent activity but not archived; can resume
- **Archived** — explicitly closed; read-only; counts toward audit but not active list
- **Suspended** — error state; needs manual resume (mirrors agent suspension)

Sessions are **never deleted by the framework** (audit). Archived sessions can be pruned by external tooling if storage demands it. Users may explicitly delete their own sessions via `agent:deleteSession` (§7.2).

### 7.1 Session vs agent lifecycle

- Agent SLEEPING ↔ runnable stable state (sessions persist)
- Agent RUNNING ↔ persisted execution marker, validated by the hosting venue's live attempt
- Agent SUSPENDED ↔ all sessions paused
- Agent TERMINATED ↔ sessions still readable (audit) but no new transitions

### 7.2 User-initiated deletion — `agent:deleteSession`

A user can hold a private conversation and delete it afterwards.
`agent:deleteSession {agentId, sessionId}` removes the **session record** —
`g/<agent>/sessions/<sid>` (pending, frames, meta, and `c/` scratch). Removal is
durable: the venue merge is whole-value LWW, so the deleted session is not
resurrected on sync, and a concurrent `mergeRunResult` on the same session
safely skips its write (`instanceof AMap` guard).

**Job records are deliberately NOT touched.** Each intake job
(`agent:chat` / `agent:message` / `agent:request`) belongs to the caller
who minted it; the caller holds the Job ID from the invocation and can
delete those records via the jobs API (`JobManager.deleteJob` /
`PUT /jobs/{id}/delete` — which deletes permanently). The framework does
not maintain session→job back-references: callers wanting full content
erasure keep their own job records, or better, use job variants that never
persist inputs/outputs (#192).

Semantics and caveats:

- **In-flight chat** — an awaiting `agent:chat` Job on the session is failed
  (`"Session deleted"`) and its slot cleared, so the blocked caller gets a
  clean error rather than waiting forever. The session goes first, so a chat
  arriving during the deletion is either failed with the others or finds no
  session and fails as an unknown one.
- **Audit** — the deleteSession job itself persists only
  `{agentId, sessionId}`: a content-free record that a deletion happened.
- **Operator kill-switch** — enabled by default; disable venue-wide with
  `{"adapters": {"agent": {"sessionDelete": false}}}` in venue config
  (the op then fails with "disabled on this venue").
- **Strict resolution** — an unknown `sessionId` fails (`Session not found`);
  nothing is minted.
- **Known benign race** — a concurrent `agent:message` carrying the deleted
  sid can re-mint the session (lenient `resolveOrMintSession`); the new
  session starts empty.
- **What deletion does not cover** — job records (see above) and content
  persisted elsewhere by the agent (workspace writes, timeline snapshots
  referencing the response). A private run keeps no job record in the first
  place ([CONFIG.md](CONFIG.md#explicit-private-runs)).

---

## 8. Timeline Entries Are Cycle Records

A timeline entry is the complete record of one cycle's exchange with the model — what the cycle was given, the standing context it was told, every inference (what was newly sent, the reply verbatim, the tool batch it requested, a subgoal's child frame under its call) and the result. The shape is defined in [AGENT_LOOP.md §2.4](./AGENT_LOOP.md).

Entries are not state snapshots: the agent's config and sessions are not copied into them. The two records have different lifecycles, and that is the point — the session is mutable conversational state (compaction rewrites it, `context_unload` changes what renders, a completed child frame is popped, `agent:deleteSession` removes it) while the timeline is append-only. Replies and tool results therefore appear in both; an audit record cannot depend on state that later mutates. `deleteSession` removes the conversation, not the cycle records.

To follow one conversation, read the session; to see what happened in a cycle — including inside subgoals, which the session does not keep — read its entry.

## 9. Cross-Session Concerns

### 9.1 Lookups (rare but real)

- "Did this user mention X in any prior session?" — query across sessions filtered by counterparty
- "Across all my support tickets, what are common issues?" — analytics over sessions
- "Resume the conversation titled Alpha" — find session by title

Done via standard lattice ops (`covia_list`, filter, read). No special API.

### 9.2 Cross-session memory (future epic)

Sessions hold conversation history. **Memory** — facts, decisions, learnings — should be a separate layer:

- Episodic (what happened)
- Semantic (what's true)
- Procedural (how to do things)

Memory can be summarised from old sessions, accumulated across sessions, and queried independently. Separate layer, designed separately.

### 9.3 Multi-party sessions (open question)

A single session with multiple counterparties (e.g. a group chat). If supported, `meta.counterparty` becomes a vector and routing rules need defining.

---

## 10. Open Questions

1. **Session creation authority** — can callers, the framework, and the agent all create sessions? Who owns the id namespace?
2. **Caps scope** — does each session have its own caps scope, or inherit from agent? Sessions inherit the agent's caps; `caps` is not a session setting (§4.4).
3. **Sub-sessions** — can a session spawn sub-sessions (e.g. a support session branching to a specialist)? Or is the relationship flat with `meta.parent` references?
4. **Multi-party** — one session, multiple counterparties? See §9.3.
5. **Storage limits** — per-session size cap? Per-agent total cap? Auto-archive on overflow?
6. **Session merge/fork** — should sessions support merge (combine two contexts) or fork (branch from a point)?
7. **Visibility** — can other users/agents read sessions (with caps)? Default: only the agent and its owner.

---

## 11. Related

- [AGENT_LOOP.md](./AGENT_LOOP.md) — agent transition model
- [GOAL_TREE.md](./GOAL_TREE.md) — frame stack abstraction; session-scoped when `persistent: true`
- [LATTICE_CONTEXT.md](./LATTICE_CONTEXT.md) — context loading
- [PROJECT.md](./PROJECT.md) — long-lived work state that sessions reference but don't own
- [GRID_SCHEDULER.md](./GRID_SCHEDULER.md) — scheduled events, including a session's or task's `wakeTime` (§8)
