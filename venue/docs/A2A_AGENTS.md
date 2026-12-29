# A2A Agent Exposure

How a venue presents its individual **agents** to external clients over the A2A
(Agent-to-Agent) protocol. This is the implementation-facing companion to the
normative spec, **COG-14: A2A Agent Interoperability**; where they overlap, COG-14
is authoritative. For the agent model itself see [AGENT_SESSIONS.md](./AGENT_SESSIONS.md)
and [AGENT_LOOP.md](./AGENT_LOOP.md); for the capability model see the venue
access-control design and COG-10 / COG-13.

## Front door and per-agent surface

The venue's simplest A2A model treats the **whole venue as one agent**: a single
front-door Agent Card and a single configured chat operation. In that model the
venue's real agents — the `AgentAdapter` agents, each with its own config,
sessions, tasks and tool palette — are reached through separate per-agent
endpoints.

Both surfaces are implemented and additive: each hosted agent can be exposed as
its own A2A agent, while the single front-door agent remains the operator's
venue-level public agent.

## The model

A2A is a **protocol facade over the existing agent operations and the capability
layer** — it introduces no new authority. An inbound A2A interaction resolves a
target agent and then flows through the same agent ops (`agent:chat` /
`agent:request`) under the same `RequestContext` capability check as a native
call. Nothing about arriving over A2A grants access that a native caller
wouldn't have.

The correspondence:

| A2A concept | Covia entity |
| --- | --- |
| Agent | an `AgentAdapter` agent at `<ownerDID>/g/<agentId>` |
| Agent Card | the agent's config (`name`, `description`, `a2a.skills`) |
| Agent endpoint | a per-agent route encoding the agent's address |
| Context | the agent **session** |
| Task | a **task** (unit of work) within a session |
| Registry / catalogue | the caller's own agents, from the agent-list read surface |
| Provider | the venue (its DID) |

The A2A context/task split — a conversation containing units of work — is the
same shape as the Covia session/task split, so the mapping is direct rather than
an impedance layer.

## Addressing and endpoints

An agent's canonical address is its grid address, `<ownerDID>/g/<agentId>` (the
same address used everywhere else in the lattice). A per-agent A2A endpoint puts
that address **verbatim** below the venue's A2A root:

```
/a2a/<ownerDID>/g/<agentId>
```

alongside the venue-level `/a2a` front door. The path below `/a2a/` *is* the grid
address — `g` namespace and all — one addressing vocabulary shared with the rest
of the lattice, not a parallel `/agents/` one. The DID, the `g` namespace, and
the agent id are each a single path segment; standard `did:key` / `did:web` DIDs
carry no path-reserved slashes (a `did:web` port is already `%3A`-encoded, which
is *not* a slash), so they need no escaping.

**Encoded slashes** are handled defensively at both layers: the venue's Jetty
rejects a raw `%2F` in the path by default (covia#153), and the codec rejects a
`%2F` anywhere in the address regardless of the transport's decode behaviour — so
a slash can never be smuggled into a segment. Agent ids are therefore
single-segment identifiers.

The **card** is served at the A2A well-known path *relative to the agent's base
endpoint* — the location a standard `A2ACardResolver` fetches given the base URL
(it treats the base as a tenant path and appends `/.well-known/agent-card.json`):

```
card:      GET  /a2a/<ownerDID>/g/<agentId>/.well-known/agent-card.json
endpoint:  POST /a2a/<ownerDID>/g/<agentId>          (what the card's interface advertises)
```

So a client resolves `A2ACardResolver.baseUrl("<venue>/a2a/<ownerDID>/g/<agentId>")`,
reads the JSON-RPC endpoint from the returned card, and POSTs there. A bare `GET`
on the base endpoint is not a card location. The endpoint ↔ address codec is
`A2ACodec.agentEndpointUrl` / `parseAgentEndpoint`.

Addressing is **universal and independent of access**: a well-formed endpoint
exists for any agent. Whether a caller may act on it is decided at resolution
time (§ resolution and authorisation), not by hiding the address space.

## Resolution and authorisation

An inbound interaction (1) resolves the target agent from the endpoint, then (2)
dispatches to `agent:request` / `agent:message` under the caller's
`RequestContext`. The capability check is the existing one (COG-10 / COG-13):
owner, the agent's admission policy, or a presented capability over
`<ownerDID>/g/<agentId>`. There is no A2A-specific branch in the trust
decision.

Agents are **private by default**. Denials are shaped so as not to leak an
agent's existence to callers with no standing: an **anonymous** caller gets a
*not-found*, an **authenticated** caller without access gets a *forbidden*. (This
mirrors how the current `GetTask` already hides foreign tasks.)

A private agent is opened the same way whichever door is used: the agent's
admission policy `config.accepts` (named principals, the venue operator, or
`"anyone"`), or a **UCAN capability** delegated on the agent's address. The
**public flag** `a2a: { public: true }` only makes the agent's **card
discoverable** by anyone; it admits nobody. An older config with `a2a.caps` on
a public agent reads as `accepts: "anyone"`.

Every per-agent method runs as the asker: a `SendMessage` is the asker's own
`agent:request` Job, and the agent serves it as itself, its tool calls under
its own `config.caps` and an external agent's backend with its controller's
authority (UCAN.md §5.4). Task calls reach only the asker's own tasks for that
agent.

The operator's `defaultChatOp` front-door is the venue-level version of the
public flag.

Who may ask an agent, and what it does then, is in
[A2A_INTERACTION_AUTHORITY.md](./A2A_INTERACTION_AUTHORITY.md).

## Discovery

Three surfaces, each scoped by who is asking:

- **Well-known front door** — the operator's designated public agent, if any. A
  venue with none serves the "A2A not configured" response rather than a bare
  404 (already the behaviour when no `a2a` block is configured).
- **Authenticated catalogue** — the caller's own agents by default. This is A2A's
  authenticated / extended-card discovery path (`GetExtendedAgentCard` in the 1.0
  binding), implemented in #187: the front-door extended card carries, after
  the venue's own skills, one per agent the caller owns, with the skill id = the agent's grid address (which
  is also its endpoint path under `/a2a/`). An anonymous caller gets the plain
  front-door card, no catalogue. Backed by the job-free agent list read (#180)
  — discovery mints no jobs.
- **Direct addressing** — a caller that already holds an agent's base URL fetches
  its card from the well-known path (`<base>/.well-known/agent-card.json`) and
  `POST`s to the base to interact — subject to the same authorisation.

## Interaction and identifiers

Covia identifiers are reused verbatim — no parallel A2A id space. The A2A
`contextId` **is** the session id; the A2A `taskId` **is** the task id (both the
venue's Blob-hex identifiers). `AGENT_SESSIONS.md` already fixes `contextId =
session id`. The A2A status mapping (`A2ACodec`) already translates Covia job /
task status to A2A task-lifecycle states; extending it from Job-backed tasks to
session/task-backed interactions is a mapping change, not a new state machine.

Concretely, a per-agent `SendMessage` (fresh) is submitted to the agent as an
`agent:request` **task**, which mints the session and starts at once — `agent:request`'s own capability check is
the ownership enforcement (facade over the capability layer), so no A2A-specific
trust branch exists. Only an agent whose config sets `acceptTasks: true` takes
the task; any other refuses the request ([AGENT_TASKS.md](AGENT_TASKS.md) §2),
as a suspended agent does. The result of a `SendMessage`, here and on the front
door, is `{"task": {...}}`, A2A's `SendMessageResponse`; that of `GetTask` and
`CancelTask` is the Task itself. The task Job records its session under `SESSION_ID` (which
`Job.completeWith` preserves across completion), so `A2ACodec` surfaces
`contextId = session` for the task's whole lifecycle — the same on `SendMessage`
and on a later `GetTask`. The per-agent by-id methods — `GetTask`,
`CancelTask`, `SubscribeToTask` and a `SendMessage` carrying a `taskId` —
reach only the asker's own Jobs whose recorded agent address is this agent's,
and through an access token those it started and those its caps let it read
([JOBS.md](JOBS.md)); anything else is "not found", in one wording (`A2A.AGENT_TASK_NOT_FOUND`), so
the endpoint discloses nothing about other jobs. This account boundary applies
to live and retained Jobs alike; an `owner` lookup hint cannot widen it, even
when the caller could read the other account's Job through the general Job API.
The owner's other jobs are
addressed on the front door. `SubscribeToTask`
attaches SSE updates directly to that same Job. A `SendMessage` waits for
the Task's answer, or for 120 seconds, unless its `configuration` sets
`returnImmediately` ([CONFIG.md](CONFIG.md#a2a-protocol)); the limit ends the
wait, never the turn. Polling and SSE therefore observe one state machine
and converge on the same final Task.

A `SendMessage` carrying a `contextId` but no `taskId` is likewise an
`agent:request` on that session — a new task, one cycle, its own reply — and
a `taskId` continues that task. A plain reply completes the task
(AGENT_TASKS.md §5.2), as A2A expects of a task-generating agent, and a task
the agent parks stays `TASK_STATE_WORKING`, with the agent's reply after the
park as its status message (AGENT_TASKS.md §6). The per-agent surface never uses
`agent:chat`: a message without `taskId` is a new unit of work in A2A, which
a task represents, with its own lifecycle, cancellation and resubscription,
where a chat has only its reply. The front door is whatever
`a2a.defaultChatOp` names; an operator who points it at an agent chat
inherits chat semantics there.

## Errors

A JSON-RPC request is answered with HTTP 200. A failure is a JSON-RPC `error`
whose `code` names the situation and whose `message` is the reason
([ERRORS.md](ERRORS.md)). The front door and the per-agent endpoints answer
alike:

| Situation | Code |
| --- | --- |
| The body is not JSON | `-32700` parse error |
| The body is empty, or names no method | `-32600` invalid request |
| The method is not an A2A method | `-32601` method not found |
| An A2A method the venue does not implement: the push notification config methods and `ListTasks` | `-32004` unsupported operation |
| The params do not fit the method, a task id is missing or not hex, or a continuation's `contextId` is not its task's session | `-32602` invalid params |
| A task id names none of the caller's tasks (on a per-agent endpoint, none of the caller's tasks for that agent); a task the caller may read but not write is not found either | `-32001` task not found |
| A message the task does not take: it has finished, takes no messages, is not running on this venue, or refuses it; `SubscribeToTask` on a finished task; a fresh `SendMessage` to a front door with no `defaultChatOp` | `-32004` unsupported operation |
| `CancelTask` on a finished task, or one the venue will not cancel | `-32002` task not cancelable |
| The front door's chat operation, or the agent, does not take a fresh message | `-32006` invalid agent response |
| Anything else | `-32603` internal error |

A fault answers `-32603` with the report of the scope it happened in: the
adapter that failed taking the message, or the venue handling the method,
naming the exception's type, never its text ([ERRORS.md](ERRORS.md#scopes)).
An expected failure that no situation above describes, such as an admission
refusal or a venue that is shutting down, also answers `-32603`, with its
reason.

On a stream (`SendStreamingMessage`, `SubscribeToTask`), a refusal before the
stream opens is an ordinary JSON-RPC response. A failure after it opens arrives
as one `-32603` error event, and the stream closes.

A task that ends failed, rejected or cancelled carries the reason, its job's
`error`, as its status message. In the other direction, a job that mirrors a
remote task fails with the task's final state followed by the remote's status
message, when it gives one.

Two answers are HTTP rather than JSON-RPC. Access to a per-agent endpoint is
refused before the body is read: 404 for an anonymous caller, 403 for an
authenticated one (see Resolution and authorisation). An Agent Card request
that fails answers 500 with its reason, or with the venue's report of a fault.

## Relationship to the venue-as-single-agent model

The current single-agent behaviour stays as the **front-door** case: an operator
who configures one public agent keeps exactly today's well-known card. Per-agent
exposure is additive — new endpoints and the authenticated catalogue — and does
not change the front door.

## Outbound agent assets

Outbound A2A treats the remote agent as an entity with several protocol
functions, not as an operation. `v/ops/a2a/import-agent` resolves its Agent
Card and creates one immutable `type: "a2a-agent"` Asset, plus a mutable
caller-owned binding at `w/a2a/agents/<name>`. The normal `agent-card`, `send`,
`get-task`, and `cancel` operations all take that Asset through their `agent`
input. Raw URL/credential-bearing variants remain under `v/ops/a2a/raw/*` for
diagnostics and migration, but are not advertised to agents as normal tools.

`v/ops/a2a/raw/agent-card {url, bearerSecret?}` is also the supported way to read
an agent's card before importing it: it fetches the card from the address
`import-agent` would, and stores nothing. It needs `outbound/http/get` for that
address, and `secret/use` for it with a `bearerSecret`. An import fetches the card again, and
may find that it has changed.

An imported profile may point to either:

- a standard A2A base URL (`url`); or
- a Covia agent (`coviaAgent`) at a specified local or remote `venue`.

An import takes the card's first JSON-RPC interface for A2A 1.0, or else its
first JSON-RPC interface, and fails for an agent that offers neither, naming what
it does offer. Every request says `A2A-Version: 1.0`.

With `auth`, the endpoint must have the origin (scheme, host and port) of the
`url` or `venue` given, or the one named in `auth.origin`; otherwise the import
is refused, naming the endpoint's origin. With or without `auth`, an import from
an `https` address refuses an `http` endpoint. The endpoint is fixed at import:
an agent that moves is imported again, under the same checks.

The Covia form accepts the local shorthand `g/<agentId>` or a complete
`<ownerDID>/g/<agentId>` grid address, and derives the standard per-agent A2A
endpoint described above. A local shorthand defaults to the venue's configured
`baseUrl`; a full/remote address requires an explicit `venue`. This does not
introduce a Covia-specific A2A wire extension. Native Grid calls remain
preferable for Covia-to-Covia work; the profile form allows the same agent Asset
to participate when standard A2A interop is specifically required.

An import is reached in one of two ways, under different authority:

- **As an agent.** `agent:create` with the binding as `definition` makes an agent
  that `agent:chat` and `agent:request` reach like any other. The asker needs
  `agent/message` or `agent/request` on it, or its admission. Reaching the
  endpoint is the agent's harness at work, under its controller's authority, so
  the asker needs no outbound or secret grant.
- **Directly.** The `a2a` operations act as their caller, who needs `crud/read`
  on the binding, `secret/use` on the secret when the import has `auth`, and
  `outbound/http/post` on `outbound`, except for `agent-card`, which reads the
  stored snapshot and sends nothing. Bind the last two to the endpoint with
  `nb.url`.

Importing needs `outbound/http/get` on `outbound` for the card's address,
`asset/store` on `a/` and `crud/write` on the binding. With `auth` it also needs
`secret/use` for the endpoint, and for the card's address when a direct bearer
opens the card.

Authentication is also part of the imported profile. Assets retain only a
caller-owned SecretStore reference (`s/NAME`), never the secret value. The
binding can select a card-declared API-key or HTTP-Bearer security scheme, or
direct Bearer authentication for private-card discovery. The secret is resolved
once for an invocation and reused for send, polling, and cancellation. A send
that outlives a restart keeps only the reference and reads the secret again
under the caller's current authority, so a rotated secret is used as it now
stands. A send whose caller can no longer use the secret ends instead, naming
the remote task and where to follow it (JOBS.md). UCAN proofs are deliberately
not projected onto A2A.

## Implementation status and follow-ups

Shipped:

- Per-agent endpoint routing and card rendering from agent config and offered
  operations.
- Authenticated catalogue discovery over the job-free agent-list read surface.
- Per-agent `SendMessage` dispatch through `agent:request`, with Task = task Job
  and `contextId` = session — for fresh sends and `contextId` follow-ups alike (#416).
- Private-by-default cards, explicit public publication, and the shared
  admission check (`config.accepts`, UCAN delegation) for asking.
- `GetTask` and `CancelTask` on the per-agent endpoint.
- `SubscribeToTask` reattachment on the per-agent endpoint, backed by the same
  durable Job used by polling.
- Incoming `taskId` continuation, idempotent by A2A `messageId` (#306).
- Outbound imported agent Assets, including standard endpoints and local or
  remote Covia agents through their standard A2A facades (#304).

The route, publication and task-mapping contract is covered by
`A2AAgentCardTest`; common JSON-RPC and codec behavior is covered by `A2ATest`,
`A2ACodecTest` and `A2AExtendedCardTest`, and the answer to an unexpected
failure by `A2AFaultTest`.
