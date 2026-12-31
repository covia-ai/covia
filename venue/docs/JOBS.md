# Jobs — Implementation Semantics

The venue-side contract for Jobs as implemented. The protocol-level
specification is **COG-8: Jobs** (covia-docs); this document is the
implementation companion: what the code guarantees, where, and why.
The REST surface is tabulated in `venue/docs/REFERENCE.md` (API Endpoints) and is
not duplicated here.

## Who relies on what

A job has four kinds of reader, and each may rely on a different part of what
is described here. The first three are contracts; the last is the venue's own
and can change without notice to anyone outside it.

| Reader | May rely on | Sections here |
|---|---|---|
| A remote caller (REST, MCP, A2A, the `job:*` operations) | The job record, its statuses and fields, the six operations and the job abilities, as COG-8 and COG-21 specify them | [Operations and tools](#canonical-operation-and-tool-surface), [capabilities](#job-capabilities), [lifecycle](#lifecycle-and-status-semantics), [ids](#job-ids), [record fields](#record-fields-caller-op-adapter-parent-and-schedule), [progress](#progress--the-work-in-flight-in-the-record), [waiting](#waiting-and-polling--no-framework-timeout), [cancellation](#cancellation), [deletion](#deletion), [pause and resume](#pause-and-resume--job-verbs-adapter-opt-in), [message delivery](#message-delivery--no-per-job-queue), what a record shows of [remote delegation](#remote-delegation) and of [mirrors](#mirrors) |
| A Java client (covia-core) | `covia.grid.Venue` and the `covia.grid.Job` handle it returns | [The Java handle](#the-java-handle) |
| An adapter author | `AAdapter`'s job hooks and the `Job` verbs | [ADAPTERS.md](ADAPTERS.md#ending-a-job); here, [recovery](#recovery-on-restart) and [shutdown](#shutdown) |
| The venue | Everything else: how a job is admitted, kept, updated, recovered and dispatched | [Entries](#the-venues-job-entries), [state](#a-jobs-state), [the update path](#the-update-path--cas-committed-terminal-sticky), [persistence](#persistence-redaction-validation), [admission](#admission), [dispatch paths](#invokeoperation-runoperation-and-invokeinternal) |

A section written for callers names the class that implements a rule where
that helps a maintainer find it. The rule is the contract; the class is not.

## The Java handle

A `Job` (covia-core, `covia.grid.Job`) is a handle to a request for an
operation:

```java
Blob getID();                              // unique identity
AString getStatus();                       // current status (snapshot)
AMap<AString, ACell> getData();            // current record snapshot
String getErrorCode();                     // optional producer-specific code, or null
CompletableFuture<ACell> future();         // lazy result future
ACell awaitResult();                       // block until terminal
ACell awaitResult(long timeoutMs);         // bounded caller-side wait
boolean isFinished();                      // terminal?
boolean isPaused();                        // paused family?
```

A handle a client gets from `VenueHTTP` is a local copy of the record, kept
current by polling. To act on the job at its venue a client calls the
`Venue` (`cancelJob`, `pauseJob`, `resumeJob`, `deleteJob`, `sendMessage`).
The verbs on the handle itself (`cancel()`, `pause()`, `update` and the rest)
are for the venue and the adapter running the job: on a client's copy
`cancel()` marks only that copy cancelled and the job runs on.

## Canonical operation and tool surface

Jobs are a universal Covia abstraction, independent of the adapter performing
the work. The `job` adapter exposes this contract; it does not own execution,
invent a second lifecycle, or acquire authority over the jobs it addresses.
The hosting venue checks access and routes each control to the implementation
responsible for that job. Grid handles operation invocation and federation.

| Operation | MCP tool | Result |
|---|---|---|
| `job:status` (`v/ops/job/status`) | `job_status` | Current Job record, including progress, result/error and any delegation observations |
| `job:result` (`v/ops/job/result`) | `job_result` | Exact output value when the target completes; failure if it fails, is rejected or is cancelled |
| `job:cancel` (`v/ops/job/cancel`) | `job_cancel` | Acceptance acknowledgement; existing terminal outcomes are unchanged |
| `job:pause` (`v/ops/job/pause`) | `job_pause` | Acceptance acknowledgement after an implementation-supported pause |
| `job:resume` (`v/ops/job/resume`) | `job_resume` | Acceptance acknowledgement after an implementation-supported resumption |
| `job:message` (`v/ops/job/message`) | `job_message` | `{id, delivered: true}` after the receiving adapter accepts the message |

All operations require `id`, the exact Job ID returned by its invocation.
IDs are venue-scoped: omit `venue` for a local Job, or supply its hosting
venue's URL or routable DID. An explicit non-string `venue`, including null,
is rejected rather than falling back locally. Custom operation metadata may
set `operation.venue`; an input `venue` takes precedence. Remote
`authenticateAs` uses the same explicit `anonymous` (default), `caller` or
venue-only `venue` connection policy as Grid. Local calls retain the full
caller context. Reads and controls require the Job abilities below;
permission to read a Job does not grant permission to cancel it.

`result` optionally accepts a non-negative integer `timeout` in milliseconds;
omission or zero waits without a deadline. Expiry fails the **wait**, leaving
the target untouched. Cancelling a result-wait Job also leaves the target and
its result future untouched. Remote waits observe an existing job and never
submit it again. The wait remains STARTED while the target needs input; its
`delegation.remoteStatus` reports that state. Send input to the target Job,
not to the result waiter. Unbounded remote waits reattach after restart when
their saved connection permits it; bounded waits end on restart rather than
starting a fresh timeout budget. Local waits are process-bound. A wait on a
job that is recorded as unfinished but is not running on this venue is
refused, as a control of it is: nothing here would finish it.

`message` requires a map `message`, forwarded unchanged in the receiving
operation's format, for example `{content: "continue"}`. An acknowledgement
means accepted delivery, not task completion. Pause/resume and message delivery
are optional implementation features: unsupported controls fail explicitly.
No control replays the target's original operation.

For a local proxy Job, use its local ID with no `venue`. To address its remote
destination directly, use the destination ID and hosting venue. Cancellation
is best-effort and does not undo side effects or prove remote cessation.
The returned record retains any available delegation/cancellation observations;
absence of confirmation must not be treated as confirmation.

The default MCP palette includes all six Job tools. The `jobs` skill supplies
them to agents; agent/task skills and templates use the canonical Job paths.
Existing `grid:jobStatus` and `grid:jobResult` paths, tool names and behavior
remain compatible. Existing configured agents and tokens are not rewritten.

The legacy tools remain discoverable for compatibility and describe themselves
as such; new workflows use the `job` operations. They are not interchangeable
aliases: legacy Grid result waits accept negative timeouts as unbounded and
ignore non-integer timeouts, while `job:result` rejects either. An unbounded
remote Grid waiter mirrors the destination's paused/input/auth-required state;
the canonical result waiter stays STARTED and reports it in
`delegation.remoteStatus`. Bounded legacy remote waits use SDK polling, whereas
canonical remote waits use the venue's shared observation and retry policy.
These differences are retained rather than silently changing existing callers.

Tool descriptions carry each tool's name, purpose, arguments and result
guidance. Skills supply workflow advice rather than restating included tools'
descriptions or relying on fixed callable names. Runtime handoff messages
identify the local Job handle and direct callers to their advertised Job tools;
they do not assume a particular tool name is present in a scoped palette.

## Job capabilities

The standard capability catalog is [UCAN.md section 3.2](UCAN.md#32-standard-capability-catalog-can).
All Job APIs use these domain abilities, independently of raw lattice CRUD:

| Action | Ability on `<owner-DID>/j/<id>` |
|---|---|
| Status, result and SSE updates | `job/read` |
| Cancel, pause, resume and delete | `job/manage` |
| Deliver input or append a caller's message | `job/message` |

The siblings imply none of one another; `job` covers all three. Listing and
counting require `job/read` on the owner's `j/` collection, not merely one Job.
`job/read` discloses the whole externally visible record, including input,
output/error and history; it is not a status-only grant. Private execution
checkpoints and credentials are never part of that record.

An unscoped authenticated owner has these rights by default. An agent, scoped
session or access token must have the required effective authority: creator
attribution supplies no bypass. Creating or invoking work grants no continuing
Job permissions; its direct invocation response is still returned to the caller.
There are two exceptions. A job in the account anonymous callers share is read by
its id ([below](#job-abilities-and-lattice-crud)). The other is what an access
token asks of an agent (`agent:request`,
`agent:chat`): asking is of no use without the answer. While the token stands
and its caps still let it ask that agent, it may read, follow and cancel those
jobs on any route with no Job ability, and send them more if its caps cover
`agent/message` there. Deleting one still needs `job/manage`. Its own are those
the record's `askedWith` names ([What an adapter adds](#what-an-adapter-adds))
and whose `caller` is the token's issuer, so what an agent asks while a token
drives it is not among them (`AccessControl.askedIt`).
A separate principal can present the owner's valid UCAN grant without sudo or
impersonation. Expiry and token restrictions apply at use, and result delivery
and SSE updates recheck read permission.

Job tools accept optional `owner` (a DID); REST Job routes accept `?owner=<DID>`.
This locates retained records after live-cache eviction and never changes the
request's identity or scope. Local omission uses the caller's namespace for
retained records; active Jobs can resolve by ID. Remote tools bind the owner
before the request: explicit `owner`, otherwise the hop's authenticated principal
or destination public principal for anonymous access. A mismatched owner cannot
address a different Job that happens to be live. Supply the owner's DID when
sharing a Job reference.

Lifecycle controls return `{id, accepted: true}`. They do not return input,
output, history or a status snapshot. Acceptance is not proof of remote cessation;
use a separate read if authorized. A2A methods that return a full Task need to be
able to read it in addition to their action right. Task-specific agent cancellation
and continuation also check `job/manage` and `job/message` respectively; agent
administration and an adapter's internal execution remain separate operations.
A message to a Job an agent serves is a message to that agent, so it must
also satisfy the rules on `agent/message` for the agent
([RULES.md](RULES.md#an-agents-accepts)).

### Remote authority and host binding

A direct remote Job action is authorized by its hosting venue using the explicitly
selected authentication mode, credentials and grants. The source authorizes use
of the local operation and enforces its outbound connection and credential-use
policy; it does not additionally require local `job/read`, `job/manage` or
`job/message` grants on the remote Job. Local capability scopes are not exported
as remote execution scopes. A deliberately supplied broad remote credential can
therefore authorize remote actions that the caller could not perform locally.

The same rule applies to Grid run/invoke and remote orchestration steps. The
source still checks `invoke` permission on a dynamically selected operation
reference, including its input-dependent constraints. Being scoped does not
prohibit remote submission. The destination independently checks invocation and
resource permissions under the authenticated remote principal and its grants.
Anonymous mode uses the destination's public policy; it does not borrow an
identity credential. Caller mode needs an explicitly presented, in-date identity
credential for that caller and destination. Venue mode is reserved to the venue
itself. No local scope, grant or tool selection implicitly lends the venue's or
another principal's identity. Credentials stay outside inputs and public Job records.

An owning local proxy binds the destination Job and connection established at
submission. `job/manage` on that local proxy authorizes its supported lifecycle
controls, including the framework's cancellation attempt on that exact remote
execution using the bound connection. The caller needs neither a separate remote
Job grant nor access to the bound credentials. A result waiter only observes an
existing Job: cancelling it ends observation, never the target execution.
Successful submission does not guarantee that a later cancellation is supported
or authorized at the destination. Local cancellation completes independently;
its cancellation evidence reports acceptance, refusal or an unconfirmed outcome.
An asynchronous submission acknowledgement is not a continuing owning proxy:
follow and control the returned destination handle at its hosting venue.

Job IDs are venue-scoped. To grant access to one hosted Job, include the existing
`nb.url` constraint with the hosting venue's canonical base URL:

```json
{"with":"did:example:alice/j/0123456789abcdef", "can":"job/read",
 "nb":{"url":"https://venue.example/"}}
```

The hosting venue enforces this constraint against its configured `baseUrl`
(or its hostname/port-derived base URL). Operators behind a proxy must configure
the canonical base URL; use that address when presenting a host-bound grant.
A grant without this constraint deliberately covers the named resource wherever
hosted. Token audience is the grantee and is not a hosting restriction. A relay
forwards eligible grants to the selected principal; it does not mint a new
credential or grant, or substitute its own base URL for the hosting venue's.

Recovery preserves the bound connection's authentication mode and owner lookup.
Caller identity credentials remain unpersisted, so caller-authenticated proxies
and observations require reattachment after restart. Anonymous observations may
resume under the destination's public policy; the original caller's local scope
is not reconstructed as remote authority. Every remote status request is
independently authorized at the host. Local Job reads and result delivery still
require the caller's current local Job permissions.

### Job abilities and lattice CRUD

The Job API has no CRUD fallback: `crud/read` grants no Job API read, and no
CRUD write ability grants `job/manage` or `job/message`. A raw lattice read of
`j/` needs CRUD, and no raw CRUD write changes framework-managed Job state.
Anonymous callers share one account, so one's job is told from another's only by
its id: whoever may read that account's data (`crud/read`, which the default
public scope gives) reads a job there by naming it, through the Job API or as
data. Listing or counting those jobs needs `job/read` on that account's `j/` by
every route, which the default does not give; an operator who wants them
browsed grants it in `auth.public.caps`. The reader agent template includes Job read
permission; the full and manager templates start with empty caps and need
task-specific grants; the admin template is unrestricted.

## Lifecycle and status semantics

`PENDING → STARTED → COMPLETE | FAILED | CANCELLED | REJECTED` (terminal,
**sticky**), plus the paused family `PAUSED`, `INPUT_REQUIRED`,
`AUTH_REQUIRED` (each returns to `STARTED`). `Status.TIMEOUT` exists as a
constant for protocol interop but is emitted by no code path — there is no
timeout status, by design (see Waiting below).

`INPUT_REQUIRED` and `AUTH_REQUIRED` mean the caller owes the job more input;
`STARTED` means the caller is waiting on the job. So when the far end of a
mirrored interaction asks a question, the job moves to `INPUT_REQUIRED` and
the caller's reply is delivered to it, and an A2A agent's question is the job's
progress. The question is not the job's result, except for `agent:chat`, whose
turn it ends (AGENT_SESSIONS.md §2.2).

What each terminal status means, as the venue actually emits them:

| Status | Meaning |
|--------|---------|
| `COMPLETE` | The op succeeded; `output` carries the result. |
| `FAILED` | The op failed — the `error` message carries the reason. This is the **single failure status** the invoke / agent dispatch path emits: execution errors, schema / invalid-input errors, **and authorisation/capability denials** (`"Capability denied: requires <ability> on <resource>. …"`). An adapter may additionally supply an optional `errorCode` for programmatic handling; the status alone does not classify failures. |
| `CANCELLED` | The job was cancelled before it finished: by a caller (`jobs/{id}/cancel`), by its deletion, or at shutdown when its work cannot pause. `error` says why. |
| `REJECTED` | Reserved for a policy/protocol rejection distinct from an execution failure. Core invoke/agent dispatch **does not emit it today** — it is defined in the lifecycle and used by the A2A protocol mapping (`TASK_STATE_REJECTED` ↔ `REJECTED`). A capability denial is a `FAILED` job with a detailed error string, **not** a `REJECTED` job. |

Denials stay `FAILED` because
nested jobs make a status-level distinction impossible — a child sub-job's
denial surfaces as a `FAILED` parent, so a partial denial status would be wrong
at exactly that boundary. The error message names the withheld resource and
ability for the caller, and the job carries them as a code and `info`
([below](#optional-adapter-specific-error-codes)). `REJECTED` is reserved for
the A2A protocol mapping.

Agent task/chat job records additionally carry `tokens: {input, output,
total}` when the cycle's LLM calls reported usage (#217) — provider-measured
counts, stamped before completion so they ride the persisted record. Absence
means "not measured", never zero.

### Optional adapter-specific error codes

A failure is described by up to three fields, as COG-8 defines them. `error`
is the human-readable explanation, complete on its own. `errorCode` is an optional
string whose meaning is defined by the producing adapter, not a universal
Covia error taxonomy. By default there is no code: `job.fail(message)` and
`job.fail(exception)` leave it absent, and the framework never infers one from
message wording. Adapters opt in with `job.fail(code, message)`, or by failing
with an exception that has one (`CoviaException.failureCode`), from its type or
given as it is raised (`CoviaException.recording`);
use an adapter prefix to avoid collisions. `info` is an optional map of
structured facts, which its producer defines: nothing a caller must know is
only there. Adapters set it with `job.fail(code, message, info)` or an
exception's `CoviaException.failureInfo`, with or without a code.

For example, the agent adapter supplies `agent:unknown-session` when chat,
query or context rejects a supplied session that does not exist. A client that
understands that specific contract can choose to start a fresh conversation.
It also supplies `agent:suspended` for a request or chat to a suspended agent
([AGENT_LOOP.md](./AGENT_LOOP.md)). A model operation supplies
`model:declined`, with `info: {provider, model, category}`, when the
model's provider declined to answer, and `model:not-sent`, `model:no-response`
or `model:provider-error` when the call failed
([MODELS.md §5.3](./MODELS.md#53-inference-options-and-upstream-support)), and
so do the agent task, chat, query or summary that made the call. An MCP
operation, bridged ones included, supplies `mcp:credential-refused`, with
`info: {server, httpStatus}`, when the remote server refused the credential it
was sent; `server` is the server's origin. A tool call that ends without the
server's answer, or with a gateway's HTTP error in its place, supplies `mcp:not-sent` or `mcp:no-response`, with
`info: {server}`, which say whether the tool may have run
([CONFIG.md](./CONFIG.md#mcp-tool-bridging)). A job refused for want of authority
fails with `capability:denied`, or with `capability:refused-by-rule` when a rule
on the resource refused a use its authority covers ([RULES.md](./RULES.md)),
which no wider grant lifts; `info` is `{resource, ability}`, what a grant would
have to cover. A request to a person fails with `hitl:rejected` when they
declined it and `hitl:expired` when nobody answered in time. Other agent
failures carry no code; `agent:message` can create a missing session and does not reject it on that
basis.

The code and info travel with the persisted job record and REST job snapshots,
and a failed `/run` answers with them beside its `detail`.
`getErrorCode()` and `getInfo()`, on `Job` and `JobFailedException`,
return them, or `null` when absent. A record may hold any of the three fields or
none, so a reader never relies on one being there. Consumers must treat absent or unfamiliar codes as generic
failures and must not guess from the message. Codes do not change status,
authorise retries, or automatically propagate through wrapper jobs: a job that
fails because another failed (`JobFailedException`) does not take its code.
A job whose result is another job's takes that job's three fields as they are,
wherever the other ran: `grid:run`, `job:result`, `grid:jobResult`, a remote
agent call and a mirror (`Job.withFailure`, `AAdapter.bridgeResultToJob`).
Recovery remains the application's choice.

## Job ids

A job id is 16 bytes: six bytes of time in milliseconds, a two-byte counter,
and eight random bytes. The first eight bytes are the next value of the
venue's sequence (`JobManager.nextSequence`), which also stamps message ids
and the entries of agents' queues: the venue's clock at the job's creation
shifted left 16 bits, or one more than the sequence's last value when that is
higher. So:

- each id a running venue gives is greater than the one before, and an
  account's `j/` index, keyed by id, lists its jobs oldest first. Across a
  restart this holds only if the venue's clock has not stepped back past the
  last id.
- an id's first six bytes are its job's `created` time (`Job.idTime`). They
  run ahead of it only after a step back of the clock, or when the sequence
  took more than 65,536 values in one millisecond, and are never behind it.
- no job created at or after time `t` has an id below `Job.lowestIDAt(t)`.
  The jobs before `Index.seek(Job.lowestIDAt(t))` on an account's `j/` index
  were all created before `t`, and those from it to the end were created
  since `t`, except rarely an earlier one whose id ran ahead. So a listing can
  take the jobs since a time, or page back from the newest, by position
  without reading every record.

The random half is unpredictable, so one observed id does not reveal the next.
An id is not a credential, except for the jobs anonymous callers share
([Job abilities](#job-abilities-and-lattice-crud)).

## Record fields: `caller`, `op`, `adapter`, `parent` and `schedule`

- **`caller`** is the principal that called the job: the `authority` of the
  frame that made the call, a user or one of a user's agents
  (`<owner>:g:<agent>`) (COG-8). A job made under `admin/sudo` names the
  user. The job is kept in its caller's account, an agent's being its owner's,
  in that account's `j/`, and access control keys on that account. The
  record leaves out a caller that is the account it is kept in, since where
  it is kept says so: a missing caller means that account
  wherever the record is read against it (`covia.grid.Attribution`,
  `VenueJob.getCaller`). A response that hands a client one record on its
  own names the caller in full (`Attribution.inFull`): `POST /invoke`,
  `GET /jobs/{id}` and its SSE updates, and `job:status`. A listing of the
  account's jobs, a lattice read, a copy, an export and a clone carry records
  as stored, so a clone's records are the clone's. A finished record an
  `admin/sudo` delegate left before `admin/sudo` acted as the user names the
  delegate, though it is kept in the user's account. A scoped context needs
  explicit Job authority even for work it created.
- **`calledThrough`** lists the callables' calls the job was made within,
  outermost first, each `{callable, caller}`: the callable's path and who
  called it. The job's own `caller` is then the callable's issuer, so this is
  what tells such a call from the issuer's own
  ([CALLABLES.md](CALLABLES.md#who-called)). Absent on every other job.
- **`op`** is the reference that was invoked, verbatim: `v/ops/json/merge`,
  `o/my-tool`, a DID URL, or a bare hash when the caller pinned a definition
  explicitly (#499). Only an inline definition has no reference, in which
  case the metadata's own hash stands in. An old record may carry the
  resolved hash instead; readers must accept both forms. A path is
  a mutable binding. What a job in flight needs from its definition is kept
  when the job is admitted ([The venue's job entries](#the-venues-job-entries)),
  so a later change to the binding does not reach it. Invoke by hash when the
  record must pin the exact definition that ran.
- **`adapter`** is the name of the adapter the venue dispatched to (`covia`,
  `langchain`, `grid`, …), stamped at submission (#520). It is the job-list
  fact a client cannot derive from a hash-valued `op` without resolving each
  record's definition, and it survives that definition becoming unavailable.
  The venue routes a job's messages, shutdown and recovery to this adapter.
  A record without it is routed to the adapter its operation names.
- **`parent`** is the id of the nearest *recorded* job inside whose execution
  this job was dispatched (#500); absent on top-level jobs. Transient
  wrappers never appear in a record, so a recorded grandchild dispatched
  through a transient layer links straight to its recorded ancestor. Only
  the up-link is stored — there is no `root`, no children list and no
  children query; a client reconstructs a tree by tracing `parent` from each
  job it holds. Links are venue- and user-local: a job run on another venue
  through the grid adapter carries none.
- **`schedule`** is the id of the scheduled event that started the job
  ([GRID_SCHEDULER.md §7](GRID_SCHEDULER.md)); absent on every other job, those
  a scheduled job goes on to start included, which have a `parent`.

### What an adapter adds

A record may hold more than the fields COG-8 defines and the venue's own that
the sections here describe (`calledThrough`, `adapter`, `parent`, `schedule`, `progress`, `history`): an
adapter adds what the callers of its operations are told.
What it keeps only for itself goes in the job's entry
([The venue's job entries](#the-venues-job-entries)). The bundled adapters and
the Claude Code module add these, among others an operation documents as its
own:

| Field | Added by | What it tells the caller |
|---|---|---|
| `delegation`, `cancellation` | An adapter that hands the work to another venue or agent | What the caller can follow of that work ([Remote delegation](#remote-delegation)) |
| `agentId`, `address`, `sessionId` | `agent`, and an external agent's adapter | The agent a request or chat reached, its address, and the session the job belongs to ([AGENT_SESSIONS.md](AGENT_SESSIONS.md)) |
| `askedWith` | `agent`, and an external agent's adapter | The access token a request or chat came through, `{token: <name>, fingerprint}`; absent when it came through none. The fingerprint is a one-way hash of the token's reference, so a token reusing the name is told apart and the token's id is not shown |
| `tokens` | `agent` | The token usage the model reported for the agent's work on the job |
| `steps` | `orchestrator` | Each step's job record as it stands, without that step's own `steps` |
| `session` | `claudecode` | The Claude Code session the job's conversation is in, which a later call or the agent's next turn resumes |
| `a2aAgentAsset` | `a2a` | The asset id of the agent profile a send used, when it named one |

## The venue's job entries

A job's record is what its caller sees: the fields COG-8 defines, and those an
adapter adds for the callers of its operations
([What an adapter adds](#what-an-adapter-adds)). It is not the place for what
the venue or an adapter keeps only for its own use. What the venue needs to carry an
unfinished job to its end is its own, kept in the venue's `:jobs` region by
job id (`JobIndex`). No route reads an entry, except that the job's scratch
in it is reached by path ([Scratch](#scratch)). Each entry holds:

- **`owner`**: the account whose `j/` holds the record.
- **`rules`**: what the job's operation declared about its data when the job
  was admitted (`OutputRules`): its `secretFields`, hidden in the job's input
  and output on every write, and its `secretRefs`, of which only references are
  kept there, with those of any operation it runs for its caller
  ([Persistence, redaction, validation](#persistence-redaction-validation)),
  and its output schema, checked when the job
  completes if the operator turns `outputValidation` on. A catalog change
  while the job runs changes neither. Absent when the operation declares
  neither.
- **`context`**: the state the job runs in ([A job's state](#a-jobs-state)).
- **`adapterData`**: what the job's adapter keeps to carry it to its end
  (`JobManager.adapterData`), read only by that adapter: how a remote job is
  followed and reached again ([Remote delegation](#remote-delegation)),
  which backend job serves an external agent's turn, or what restores a
  conversation after a restart. A job held only in memory keeps it with its
  handle instead.
- **`mirrorOf`**: on a mirror's entry, the id of the transient call it stands
  for ([Mirrors](#mirrors)).
- **`scratch`**: what the job's work has written to `t/`
  ([Scratch](#scratch)).

An entry is written with its record when the job is admitted, in one
transaction, and removed in the same transaction as the update that finishes
the job. Deleting an unfinished job cancels it first ([Deletion](#deletion)),
so its entry goes with that update, and removing a record removes any entry
still there with it; deleting a user removes the entries of that user's jobs
with the account. So an entry exists exactly while its record is unfinished,
and nothing is left to sweep. A job held only in memory has neither.

### Scratch

Work running in a job keeps working data for itself in the job's scratch,
which it reads and writes as `t/<path>`
([GRID_LATTICE_DESIGN.md §4.5](GRID_LATTICE_DESIGN.md)). Scratch is the
working state of the run, not part of the job's record: a read of the job
never shows it, and a write to it changes nothing in the record, its `updated`
stamp included.

It is kept in the job's entry, so it lasts exactly as long as the job is
unfinished: it survives a restart with the job, and it goes in the
transaction that finishes the job, whether the job completes, fails or is
cancelled. Nothing reads a finished job's scratch, and a write to it is
refused (`JobIndex.NO_SCRATCH`); whatever is to outlast the job belongs in
its output or in `w/`, `n/` or `c/`. A job held only in memory has no entry
and so no scratch.

The entry is found by job id alone, so the scratch is the job's only for the
account that holds the job's record: a request of any other account that
carries the id finds none and can make none. Nothing else in the entry is
reached through it.

Work running in the job reaches its scratch of right. Reading it from outside
the job is no part of what a job promises its caller. For now a principal
with CRUD authority over the scratch, which a grant names
`<owner>/j/<id>/temp/<path>`, can read it by that path, and through the task
read of the values routes ([READ_API.md](READ_API.md)); the path may go,
leaving `t/` inside the job and that task read. No path changes it but `t/`.

## A job's state

Every recorded job keeps the state it runs in, from admission until it
finishes, so that work it carries on for its caller after the request, or
after a restart, acts again with the authority it started with and no more
(AUTHORITY.md, A job's state). Among that work: a Claude Code session, an
agent request naming an `outputPath`, which completes by writing there as its
caller (AGENT_TEMPLATES.md), a `remoteagent` call to an agent on this venue,
which follows the agent's task as its caller (ADAPTERS.md, External agent
interactions), an external agent's backend job, which the agent's harness
starts in its controller's frame (UCAN.md §5.4), and an A2A task reading its
saved secret again. The entry keeps, as `context` (`JobManager.jobState`):

```
context: {
  frame:  {authority, caller?},   // the frame the job runs in; authority is the job's caller
  token? | callable?,             // the reference narrowing that authority
  proofs?,                        // grants the request presented, in the form checked on arrival
  route?,                         // where the request started and each handover (AUTHORITY.md, Provenance)
  agentId?, sessionId?, jobId?, taskId?
}
```

The frame is stored whole, so its `caller` means only the frame's caller and
is never read as the record's. A context with no job scope of its own takes
the job's. A mirror ([Mirrors](#mirrors)), which never acts, keeps none.

`JobManager.callerContext` acts in it again with `Engine.contextOf`, working
out the authority from what it names as they stand then, and checking nothing
about how the frame was entered: the principal still exists and acts in the
account the job is kept in (`Engine.NOT_IN_ACCOUNT` otherwise); an agent acts
under its current `config.caps` and its controller as it stands, read from
its record; the access token narrows it as it stands, and to nothing once it
is gone (ACCESS_TOKENS.md); and work a callable's call left running acts in
the call's frame, the issuer's authority as the callable stands, called by the
frame's caller (CALLABLES.md). The rebuilt context carries the kept route,
since the work is the same request carried on, and has no `origin`, since
nobody is present in it (AUTHORITY.md). A job that keeps no state, as one that
has finished, cannot act again (`JobManager.NO_STATE`). The record never
holds the state, and it goes with the entry when the job ends (UCAN.md §4.3).

## The update path — CAS-committed, terminal-sticky

`Job` is concrete and serves as the remote/read-only handle (constructed
from a record snapshot). `VenueJob` is the execution handle for a recorded venue
job; its data comes directly from the job's `JobRecord` lattice component, which
admission (`Jobs.create`) or recovery hands it.
`JobManager` owns execution, recovery and admission. Transient handles and remote
client snapshots retain local backing records.

Lifecycle mutations funnel through `Job.commitUpdate` and its atomic backing-record
update. For recorded venue jobs this edits `JobRecord`, not an in-memory copy:

- The **updater and `processUpdate` are side-effect free** and may be retried.
  `JobRecord` binds the standard `updated` timestamp policy; account guards and
  parent timestamp/signing policies apply through its cursor.
- **Hooks run after the primary record commits**: `onUpdate` sends notifications;
  terminal completion also evicts the runtime handle and settles the result
  future. Hooks perform no persistence copy. A losing
  transition has no external effects.
- **Terminal lifecycle states are sticky**. Completion, failure and cancellation
  race for one winner. History and cancellation diagnostics remain independently
  editable after completion, without replaying terminal hooks.
- Each update replaces the current state. A job never embeds or links earlier
  versions under `prev`. Message `history` remains an ordinary field; version
  retention and audit are separate concerns.
- Original outputs and typed failures are runtime outcomes. The primary record
  is redacted; `awaitResult()` and `getOutput()` on the executing handle retain
  the original result. Reading `getData()` always reads the primary record while
  it exists, including changes made through other component views.

`JobRecord` supports upstream transactions for data edits. Obtain it from the
transaction's user draft; never invoke runtime `Job` verbs inside a retryable
transaction. Runtime dispatch, notifications and future completion belong after
the enclosing commit. A component commit is local; host flush remains the
separate durability barrier.

## Progress — the work in flight, in the record

- An operation reports what its running work is doing with
  `job.progress(message, data)`: `message` is one line a person can read,
  `data` optional detail for a consumer that knows the operation (Claude
  Code's carries `project`, `toolCalls`, `session`, `model`, `lastTool`,
  `text`). The Job's record holds it as `progress: {message, data?}`.
  `Job.progressMessage` and `Job.progressData` read it however a producer
  wrote it: a bare string is the message, a map without `message` is all
  detail.
- **Current state, not history.** Each record replaces the last in place,
  through the same atomic backing-record update as any other change, and
  reaches the Job's listeners and the venue's job observers (`onProgress`).
  The last progress stays in the finished record.
- **Mirrors copy it.** A Job mirroring another — `ExternalAgents` for an
  external agent's child, `RemoteAgentAdapter` for a remote venue's Job,
  `A2AAdapter` for a remote Task — records status changes as updates and
  copies progress with `setProgress`, so a child's progress replaces the
  parent's in place rather than adding to its history.
- **On the wire.** A2A: a working Task's `status.message` is the Job's
  progress — an agent message with the line as a TextPart and the detail as
  a DataPart — so each change is a `TaskStatusUpdateEvent`; inbound, a
  remote working Task's status message becomes the mirror's progress. MCP:
  a long call's `notifications/progress` carry the message. The agent tap
  relays a tool call's as `tool:progress` and a model call's as
  `inference:progress` (AGENT_LOOP.md §2.6).

## Waiting and polling — no framework timeout

Jobs have **no framework-level timeout**; they may legitimately run or wait
for days, weeks, or months (workflows, HITL, agents). Consequences:

- `awaitResult(timeoutMs)` is a **caller-side** bound. On expiry it throws
  `JobPollingFailedException` (carrying the last-known status) and **does not
  mutate the job**. The caller re-attaches later by job ID.
- `JobFailedException` is thrown only when the job itself actually failed.
  `JobPollingFailedException` (a sibling, not a subclass) means "your view
  stopped; the job is unaffected" — also used by the client SDK
  (`Job.pollingFailed`, raised from `VenueHTTP`) on transport loss.
- Adapters SHOULD bound their own IO (socket timeouts, `llmTimeoutMs` for
  agent LLM calls) — bounding real work is the operation's job, never the
  framework's.

## Cancellation

- `cancel()` marks the job `CANCELLED`. The adapter that runs the job, set
  when the job is created, then ends what the job was linked to, in the same
  transaction (`cancelIn`: a request it opened, a task it queued), and stops
  its running work once that commits (`stop`). Work recorded with `runs` is
  cancelled with interruption, so adapters that submit interruptible work
  (e.g. LangChainAdapter) close in-flight HTTP calls. See
  [ADAPTERS.md](ADAPTERS.md#ending-a-job).
- `cancel(reason)` — `PUT /jobs/{id}/cancel` with a `{"reason"}` body,
  `agent:cancelTask reason`, `VenueHTTP.cancelJob(id, reason)` — makes the
  reason the job's `error`, so a cancelled job reads like any other
  non-completion: status says cancelled, `error` says why. Without a reason
  the error names the job. `agent:cancelTurn` gives its reason to the task or
  chat its turn was answering the same way. There is no separate reason field, deliberately:
  one key explains every way a job can end short of completion.
- Best-effort: side effects already produced are not undone.

## Deletion

`PUT /jobs/{id}/delete` removes a job's record for good. It needs
`job/manage` on the job, as cancelling it does, and no other ability.

- **An unfinished job is cancelled first**, exactly as
  [a cancel](#cancellation) with the reason "Job deleted" cancels it: its
  adapter ends what it linked to the job and stops the work, a waiter on its
  result fails with that reason, and its SSE stream ends with the `CANCELLED`
  record. Then the record is removed. So a deleted job never leaves work
  running that no caller can reach.
- The cancellation and the removal are two commits. A reader between them
  sees the job `CANCELLED`; a venue that stops between them keeps the
  cancelled record, and the delete can be asked again.
- Deleting a finished job only removes its record. Nothing the job produced
  elsewhere is touched.
- A job recorded as unfinished that is not running on this venue has no work
  here to stop: its record and entry are removed as they are, without it
  becoming `CANCELLED`.
- Once the record is gone the job reads as not found on every route.

## Pause and resume — Job verbs, adapter opt-in

- Pause/resume are **`Job` verbs**: `job.pause()` / `job.resume()`. The job's
  adapter opts in by answering `canPause(job)` / `canResume(job)`, and after
  the change commits the job calls its `pause(job)` / `resume(job)`, which
  actually suspend or restart the work.
- A job whose adapter **cannot** rejects pause/resume (`UnsupportedException`
  → HTTP 409): changing only the status while work continues underneath is not
  a pause. A job not in a state that allows it is refused with
  `InvalidStateException`, also 409.
- `Job.pause()` is `STARTED`-only and `resume()` is `PAUSED`-only (COG-8).
- While the job's adapter is not running, pause and resume are refused with
  `UnavailableException` (HTTP 503), as messages to the job are, and the job
  is unchanged: a stopped adapter takes no new work for its jobs
  ([ADAPTERS.md](ADAPTERS.md#an-adapter-that-is-not-running)).
- Resume **never re-invokes the operation from its stored input** — that would
  duplicate non-idempotent side effects and lose request authority. Resumption
  continues from the suspended state the adapter holds.
- `INPUT_REQUIRED`/`AUTH_REQUIRED` jobs are advanced by **message delivery**,
  never by resume, whatever their adapter can restart.

## Message delivery — no per-job queue

`POST /jobs/{id}` → `JobManager.deliverMessage` → `adapter.handleMessage`,
dispatched only when the adapter declares `supportsMultiTurn()`. Delivery is
synchronous: 202 means the adapter took the message, and an adapter that
cannot take it throws rather than dropping it. Delivery to a terminal job is
rejected (409). The base `Job` holds **no message queue**;
buffering, when needed, is the receiving operation's concern (agents queue
inbound messages durably in `session.pending` — see AGENT_SESSIONS.md).

The route answers 202 with `{"status": "queued"}` (COG-21), and the
`job:message` operation with `{id, delivered: true}`: both say the job's
adapter took the message, and neither that it has been processed. COG-9
describes delivery as a queue each job keeps; here the keeping is the
operation's, so a job whose operation takes no messages, or none in its
current state, refuses one with 409 (COG-21) where that model would hold it.

## Persistence, redaction, validation

- Admission creates the job record once, in its owner's jobs (`:user-data/<owner>/j/<id>`),
  with its entry ([The venue's job entries](#the-venues-job-entries)).
  Runtime mutations edit the existing record and hide the job's
  `secretFields` inside the same atomic update, before storage. Both `input`
  and `output` are redacted. A field in its `secretRefs` keeps a reference to a
  secret and hides anything else
  ([ADAPTERS.md](ADAPTERS.md#writing-an-adapter)). Only a caller given the
  result directly gets an output as it is: `POST /api/v1/run`, a tool call
  answered within its time limit, or another operation of the same venue.
  Whoever reads the job gets what the record holds: `POST /api/v1/invoke`, with
  `wait` too, and `grid:run` with another venue. So does a caller whose tool
  call outlasts its limit, whether the outcome is delivered to it
  (AGENT_LOOP.md §3.4.2) or it reads the job it was pointed at. `job:result`
  gives the output as it is only to a caller already waiting when the job ends.
  A hidden value cannot be read back: a caller that needs one allows the call
  long enough to finish.
- An operation that runs another its caller names (`grid:run`, `grid:invoke`,
  `user:sudo`, `callable:call`, `scheduler:schedule`, `websocket:connect`)
  hides in its own record what the other declares in `secretFields` and `secretRefs`: in the
  input it passes on, and in its output where that is the other's. Operations
  within operations are followed too. When the other operation is not known
  here when the job is admitted, everything passed on is hidden, and the rest
  of the input is kept. That is so when another venue runs it, or its reference
  does not resolve yet: it doesn't exist, a capability gate has still to admit
  the caller, or its definition is held by another venue. If this venue then
  runs it, its output is hidden whole in the wrapping operation's record, and as
  its declarations say in its own. An output from another venue is recorded as
  it arrives: that venue's record hides what its operation declares.
- An operation that waits for a job and returns its output (`job:result`,
  `grid:job-result`) hides in its own record what that job's record hides.
- An orchestration's steps have jobs of their own, which hide their secret
  fields. The orchestration names its own in its `secretFields` and `secretRefs`.
- A read changes nothing: not the record, its timestamps or the user's
  activity.
- History appends use one component operation for both active and completed
  jobs. Late cancellation evidence edits the latest record and cannot overwrite
  independent history updates.
- Removal cannot be undone by a retained handle. If its row or owning account is
  erased, that handle detaches permanently and settles in local memory. It
  never recreates storage; public job queries do not expose this detached
  record. Account generation guards also prevent writes into a recreated
  account.
- Transient Job wrappers used by result-oriented read-only runs, explicit
  private runs, and ordinary internal composition are never persisted:
  memory-only, no recovery, gone when terminal or on restart. A caller that
  stops waiting on one is pointed at a recorded mirror instead
  ([Mirrors](#mirrors)). Public invoke always persists. Explicit private runs
  require the operator's `enablePrivateJobs` opt-in and omit only the Job
  record, not operation side effects.
- Completing a job (`completeWith`, or `completeIn` and `updateIn` inside a
  venue transaction) first checks the output against the schema the job's
  operation declared when it was admitted; in strict mode a violation fails
  the job instead of completing it. The check is on those verbs, so an
  adapter completes a job through them: a raw record update that sets
  `COMPLETE` is not checked.

## Recovery on restart

A durable Job is a durable record of an invocation, not a guarantee that its
adapter's execution survives restart. Rebuilding the record and observing its
outcome are separate from resuming computation or external effects. Simple
in-process adapters need no execution checkpointing contract.

Recovery **stabilises, never re-executes** — a venue restart leaves every job
in a stable, honest state so callers can resume, cancel, or retry as they wish.
The framework never re-fires an operation: re-execution would double side
effects for non-idempotent ops (`convex:transact`, `http:post`, …).

The decision is the owning adapter's, whether or not that adapter is
started: a job belongs to its adapter from admission to its end, and whether
the adapter runs decides only whether the venue sends it new work
([ADAPTERS.md, An adapter that is not running](ADAPTERS.md#an-adapter-that-is-not-running)).
At boot, before the venue serves requests, `JobManager.recoverJobs()` reads
the venue's job entries ([The venue's job entries](#the-venues-job-entries)),
not every user's records. It rebuilds each job from its record and entry,
binds it to the installed adapter its record names, started or not,
registers it, and calls that adapter's `AAdapter.recoverJob(job)`. The job
carries its record and every verb; whatever state it is in when the hook
returns is the durable truth, and anything still non-terminal is restored
live. Each job is recovered once per venue run: enabling or restarting its
adapter later does not recover it again. For ordinary jobs, the default
also applies when no installed adapter owns the job (its module is not
loaded, or its adapter refused its settings). A job that
delegates its work to a remote venue or agent behaves as described under
[Remote delegation](#remote-delegation).

| State at crash | Default at boot | Caller's move |
|----------------|-----------------|---------------|
| `PENDING` | `FAILED` — "restarted before execution began" | retry |
| `STARTED` | `FAILED` — "effects may or may not have applied; verify before retrying" | verify, then retry |
| `PAUSED` / `INPUT_REQUIRED` / `AUTH_REQUIRED` | restored live | continue as before |

An adapter overrides `recoverJob` to re-attach to work that continued outside
the process (poll a remote job again, re-arm a timer, re-subscribe to an
agent loop) or to retry an operation *it* knows is idempotent, calling
`super` for the cases it does not handle. The agent adapter keeps queued
request and chat Jobs whose intake is still on the agent — a request
*is* its task, a chat is answered from its session's pending envelope — and
the boot wake completes them; only a `trigger` wait takes the default. HITL
restores the expiry event of an open request that has lost it
(GRID_SCHEDULER.md §8).

After generic Job recovery, AgentAdapter reconciles its own queues, whether
or not it is started: intake for terminal Jobs is removed, stale execution
markers/fences are cleared, and only remaining durable queued work can start
a fresh attempt. `inCycle` never causes a wake by itself. A started agent
adapter then wakes the agents with work; a stopped one wakes them when it
starts. Work already under way goes on while it is stopped, as after a
runtime disable: a call an agent tracks that finishes still delivers its
outcome and wakes the agent.

## Shutdown

`Engine.close()` runs the job shutdown sequence first, outside the engine
monitor (`JobManager.shutdown`):

1. **Top-level admission closes** (`beginShutdown()`): `invokeOperation`
   throws. Internal composition — the sub-operations in-flight work runs to
   finish — is still admitted, but sends nothing new to a remote venue
   ([Remote delegation](#remote-delegation)).
2. **Grace**: in-flight work (`PENDING`/`STARTED`) gets up to
   `shutdown.graceMs` (default 2000) to finish on its own. An upper bound:
   shutdown proceeds the moment nothing is in flight. A job that has just
   finished is in flight until its finish effects end, so a cancellation it
   sends to a remote venue starts before remote requests close.
3. **Suspend**: each job still in flight is handed to its adapter,
   `AAdapter.suspendJob(job)`, whether or not that adapter is started. In-process execution is bounded and ends with
   the process; a wait on something outside it is state, not a thread. The
   default pauses a job whose adapter can suspend it and cancels any
   other in-flight job with the reason "Venue shut down"; the paused family
   is left as is. An adapter overrides to record a durable wait and let its
   thread go — whatever it leaves non-terminal comes back through
   `recoverJob` at the next boot.
4. **Admission closes completely** (`closeAdmission()`): `invokeInternal`
   now returns a failed future too, so nothing — including a racing timer —
   submits work after the final persistence barrier.
5. **Release**: a waiter still parked on a surviving job's in-memory future
   gets a `JobPollingFailedException` ("Venue shut down") with no change to
   the record, so no thread outlives the venue on a job's account.

Then requests already sent to remote venues may run until the grace window
ends ([Remote delegation](#remote-delegation)), and the final flush runs,
carrying the suspended states.

## Admission

Admission is three steps. The operation is resolved, its adapter found and its
caller admitted; then one venue transaction takes the job's id and writes its
row and entry; then, once that transaction has committed, the live handle is
registered and the adapter runs. The transaction is the job's own, or a
caller's that commits its own record of the job with it: a scheduled fire
commits with its claim, and a remote agent turn's backend job with the turn's
pointer to it (`JobManager.Prepared`). A transaction that runs again takes a
new id, and only the one that commits becomes the job's. A lookup by id that
arrives between the commit and the handle waits for that job's acceptance
alone, so a job a caller has just listed is always reachable by cancel, pause,
resume and message delivery. The transaction refuses a deleted account and
notes the account's generation; the handle is registered only while the
account is that one, and it is checked again once the handle is registered, so
a job accepted across a deletion is cancelled and refused. Once registered, a
failure to start the job fails it.

- **Shutdown gate**: admission closes first in the [shutdown
  sequence](#shutdown), before anything else is stopped.
- **No limit on jobs**: admission counts no caller's jobs
  ([JOB_EXECUTION.md](JOB_EXECUTION.md)); the request rate limits how fast a
  caller asks ([CONFIG.md § Rate limiting](CONFIG.md#rate-limiting)).

## Remote delegation

Remote `grid:run`, remote `grid:jobResult` without a caller timeout, A2A
sends and `remoteagent` calls delegate their work. The job's record shows its
caller what they can follow of it, under `delegation`:

- **`remoteId`**: the remote job, once the remote side accepted it (for an
  A2A send, the remote Task's id).
- **`remoteStatus`**: the remote job's status as last observed.
- **`notFollowed`**: present only while this venue has stopped following the
  remote job and will not take it up by itself, saying why and what the
  caller can do: it does not know whether the remote side accepted the job
  (`RemoteJobs.ACCEPTANCE_UNKNOWN`), it could not reach the remote job again
  after a restart (`RemoteJobs.UNREACHABLE`), or it restarted without the
  adapter that ran the job (`RemoteJobs.ADAPTER_MISSING`). It goes when the
  venue follows the remote job again.

How the venue follows it is its own, kept with the connection as the
adapter's data in the job's entry
([The venue's job entries](#the-venues-job-entries)): the protocol, the
target, whether the job owns the remote job (`ownsRemote`), and observation
health (`observation`, with the last failure's `observationErrorType` and,
for an expected failure, `observationError`). Local processing stays
`STARTED` while a remote job is queued. Remote interruptions and terminal
outcomes are mirrored; a terminal result and its supporting remote status
are committed atomically before result continuations run.

A `remoteagent:request` job also carries `sessionId`, taken from the
destination's task as it is observed: the destination agent's session, which is
one of this venue's own when the destination is this venue. An agent that
serves its calls through a remote-agent backend is different: its own job names
its Covia session, and the backend job beneath it names the destination's
([AGENT_SESSIONS.md](AGENT_SESSIONS.md#22-external-agent-sessions)).

Transport timeouts, malformed observations, missing remote records, and 5xx
responses do not prove execution failed. They set observation health to
`retrying`; 401/403 observations set `auth-required`, and the venue keeps
trying either way. The failure's type is kept as `observationErrorType` and,
for an expected failure, its reason as `observationError`; both clear when
observation is healthy again. None of this reaches the record. Requests are bounded and
back off with jitter (including HTTP Retry-After), with at most 32 requests
globally and four per target. A `remoteagent` call to an agent on this venue
makes no such requests while its caller can read the agent's task: it follows
the task's updates as they are made. There is no job lifetime deadline. Interrupted
A2A tasks remain observed, including when resumed directly at the remote peer.

An interrupted A2A mirror is waiting on its caller. A message delivered to the
local job is relayed as a continuation `SendMessage` on the same remote task,
and the job takes the state in the remote response before delivery returns. A
remote refusal (4xx, JSON-RPC error) is a 409 to the deliverer; a transport
failure, 5xx or unreadable reply is a 502, since delivery is then unknown.
Either way the local job is unchanged and observation continues.

Submissions do not require a repeatable key. Grid submits once to `/invoke`;
A2A requests `returnImmediately`. If acceptance cannot be established, the
local job stays non-terminal and the venue stops following it
(`acceptance-unknown`, and `delegation.notFollowed` on the record). It is not
automatically resubmitted, including after restart. When the job serves a turn of
an external agent, that turn and the job fail instead, since nobody follows the
job itself (AGENT_SESSIONS.md §2.2). An A2A send that could not connect was not
received, and fails with `a2a:not-sent`. A definite protocol rejection can fail
the local submission, and so does a refusal before anything is sent, such as a
caller without `outbound/http/post` for the target. Optional receiver-side deduplication is a later protocol
extension, described in [REMOTE_JOBS_DESIGN.md](REMOTE_JOBS_DESIGN.md).

Recorded delegations checkpoint intent before submission and the handle before
observation. Recovery attempts to observe that same handle; it does not resume
the remote adapter's execution. If the remote venue reports `FAILED` because
its adapter could not recover after restart, the local mirror fails too. If
the remote job has disappeared, its outcome remains unknown; a saved ID alone
cannot recover it. What recovery needs to reach the remote job again is
kept as the adapter's data in the job's entry
([The venue's job entries](#the-venues-job-entries)), never on the record:
the connection's mode, with the target's DID and the forwarded grants when
the venue authenticated as itself, or the SecretStore reference an A2A bearer
was read from; never a sign-in credential or a secret's value. The grants
are addressed to this venue, so only its key can present them. A hop that signed in with a credential only its request
presented (`authenticateAs: "caller"`, or an A2A `bearerToken`) is therefore
not resumed: its recovered job fails, naming the remote job and its venue
(`RemoteJobs.CREDENTIAL_NOT_KEPT`). A recovered A2A job reads its bearer again from
its caller's secrets, under the context `JobManager.callerContext` rebuilds
from the state the job keeps ([A job's state](#a-jobs-state)): narrowed as its
request was, presenting the grants it presented, and for an external agent's
backend job with its harness's authority, so a rotated secret is sent as it
now stands. When its caller can no longer use the
secret (it was deleted, the caller cannot act now, or it is another user's,
used under a grant the request presented), the job fails, naming the remote
task and the agent's address (`A2AAdapter.SECRET_NOT_USABLE`). Recovery does not resolve a changed catalog binding or
silently elevate the original authority. Missing authority, an unreachable
remote job or an unavailable adapter leave the remote outcome unresolved: the
job stays non-terminal and the venue stops following it
(`delegation.notFollowed`), until a later restart reaches it again. What was
kept goes with the entry when the job ends.

Cancellation commits locally and propagates through owned local child hooks
without waiting for network IO. Grid runs, A2A sends and remote-agent calls
then attempt backend cancellation once, asynchronously, with their captured
transport authority. A handle arriving after local cancellation still triggers
the attempt. The adapter binds the remote job to the local one before the
record shows `delegation.remoteId` (`RemoteJobs.accepted`), so a cancellation
by anyone who can see the remote id is told to the remote venue by the
cancelling job itself, and shutdown waits for it. A `grid:jobResult` observer does not own the remote execution:
cancelling that local wait never cancels the remote job. The job's entry
keeps this distinction (`ownsRemote`) for recovery; a job whose entry does
not say it owns the remote job gains no cancellation authority.

The optional `cancellation` record contains `remoteId`, `outcome`, and available
`remoteStatus`, `httpStatus` or protocol `errorCode` evidence:

- `requested`: the attempt started; no response has established its outcome.
- `acknowledged`: the peer returned a cancelled task/job.
- `finished`: the peer returned another terminal state (for example, completion
  won the race).
- `rejected`: the peer refused the cancellation request.
- `unknown`: a transport failure, unreadable response or nonterminal response
  did not establish cancellation. A failure records its type as `errorType`
  and, for an expected failure, its reason as `error`.

This evidence can be persisted after local termination through the narrow
`Job.recordCancellation` method. It never changes the terminal status, result
or error, and never repeats terminal cleanup or cancellation hooks. Only an
expected failure's reason is recorded, in the venue's own words; other error
text, response bodies and credentials are not. A missing cancellation
record is not confirmation that remote work stopped. If acceptance is lost and
no remote ID arrives, no cancellation can be addressed. There is no confirmation
polling or automatic retry; a process crash can leave an attempt unresolved.
Even an acknowledgement cannot undo effects already performed remotely.

Shutdown suspends observation and fences late callbacks, without claiming
remote cancellation. Once `Engine.close()` begins, the venue sends nothing new
to another venue or remote agent: a new remote job (a Grid run or invoke, an
A2A send, a remote agent request), a message to one, or a write there fails
with `ShuttingDownException` before any contact. Status checks and
cancellations still go out during the shutdown grace window, the jobs' window
counted from the start of close, so a remote job that finishes in it completes
here. A request still running when the window ends is given up on: its answer
is ignored, and a cancellation keeps `requested`. Close does not recall a
request already sent. After the window no request starts: a cancellation then
sends nothing and records `unknown` with the reason. Transient/private jobs
retain their existing recording policy: they can observe remote work while
the process lives, but have no restart recovery guarantee. Use `/invoke` when
a durable local record is needed. Neither `/invoke` nor a saved remote handle
guarantees that the executing adapter can survive its own venue restarting.

## invokeOperation, runOperation, and invokeInternal

All dispatch paths preserve the caller's authority, apply defaults and arm
capability gates. Every operation enforces its resource authority, whether its
Job is durable or transient. Generic reference invocation additionally checks
`invoke` on the requested operation location; a bound tool or framework call
does not need that lookup permission. Job creation alone confers no authority.

The dispatch paths differ in audience, lookup permission, admission and
whether the Job is durable:

- `invokeOperation` — creates and persists a tracked Job (the caller-facing
  accountability unit), even for read-only operations.
  Its `submitOperation` variant, used by HTTP `/invoke`, checkpoints the handle
  and dispatches execution on a virtual thread before returning the handle;
  local `invokeOperation` retains its existing immediate-start behavior.
- `runOperation` — public result-oriented reference invocation, with the same
  location-scoped `invoke` check as `invokeOperation`. Returns the operation
  result rather than a Job handle and applies normal top-level admission.
- `callOperation` — a trusted endpoint or tool binding with a durable Job.
  It retains resource checks without an arbitrary-lookup permission check.
  Metadata-direct dispatch likewise already has a selected definition.
- `runToolOperation` — a call to a tool binding selected by the serving
  registry, not an arbitrary reference chosen in the call's input. No blanket
  `invoke` check; all action-specific checks still apply.
- `invokeReference` — the agent loop's raw-reference fallback, with an
  `invoke` check and internal composition's observation and recording rules.
- `invokeInternal` — trusted in-process framework composition for agent transitions,
  LLM calls, tool calls, and capability gates. Returns the operation result
  future and is exempt from top-level admission.

`runOperation` uses a transient, non-persisted Job when the operation declares
`operation.readOnly: true`, or when the caller explicitly requests a private
run and the venue enables private jobs. `invokeInternal` is transient by
default; its caller can ask for the Job to be recorded, as an agent with
`recordToolCalls` does for its tool calls. `operation.internal: false` forces
an ordinary result-oriented Job to be durable, as does
`recordReadOnlyOperations: true` for classified reads; an explicit
operator-enabled private run overrides those recording hints.

## Mirrors

A caller that stops waiting on a transient call (an agent's tool call past
`toolCallTimeoutMs`, an MCP tool call past its ceiling) is given the id of a
recorded **mirror** of it (`JobManager.mirror`): a job that `grid_job_status`
and `grid_job_result` find, and that outlasts a restart. A call that is
already recorded is its own job and needs none.

- The mirror looks like the call. Its record copies `op`, `input` (secrets
  hidden), `name`, `adapter`, `caller`, `calledThrough`, `parent` and `created`, and is kept
  in the call's account. Which transient call it stands for is the venue's
  to know, in the mirror's entry
  ([The venue's job entries](#the-venues-job-entries)): the record does not
  say that it is a mirror.
- It is `STARTED` until the call ends, then takes the call's `status`,
  `output` and `error`. Cancelling the mirror cancels the call with the same
  reason, and cancelling the call settles the mirror.
- No adapter runs it. It takes no messages, pause or resume. Shutdown
  cancels it, which cancels the call; a restart fails it as interrupted (the
  default in the table above), since the call ran only in memory.
- Direct and private runs are never mirrored: their caller asked for no record.


## Security regression checks

Security checks assert both the refusal and the target state, with a successful
call under the intended authority as a positive control. Remote denials use real
HTTP responses: an unavailable peer, missing operation or SDK timeout must not
pass as an authorization refusal.

| Boundary | Adversarial regression coverage |
|---|---|
| Caller credential selection | `GridForwardingFilterTest`: wrong issuer or destination, expired or forged signature, malformed token, capability-bearing token used as identity, conflicting identity credentials, and separation of identity from grants. |
| Destination identity and outbound policy | `VenueIdentityProofTest`, `FederationTargetPolicyTest`: false identity claims, replayed challenges, redirects, credential disclosure to an unproven venue, forbidden network targets, and revalidation after restart. |
| Independent local Job rights | `JobCapabilityTest`, `JobAccessTest`, `McpTokenAuthorityTest`: read/manage/message separation, sibling resources, CRUD and creator attribution supplying no Job authority, expired grants, retained-owner lookup, and permission rechecks at result delivery. |
| Direct remote Job rights | `RemoteJobSecurityTest`, `JobAdapterRemoteTest`: every control requires its destination right; grants cannot be retargeted to siblings; owner selection does not impersonate; anonymous mode never borrows a supplied login; venue identity cannot be borrowed; host constraints hold; manage-only acknowledgements expose no records. |
| Generic invocation | `RemoteJobSecurityTest`, `InvocationAuthorityTest`, `CrossVenueTest`: direct and nested Grid calls cannot turn a read grant into cancellation; dynamic operation references and input constraints still require source invoke authority. |
| Proxy lifecycle and recovery | `JobAdapterRemoteTest`, `RemoteDelegationTest`, `VenueIdentityProofTest`: one proxy's grant cannot cancel a sibling; result waiters never cancel their targets; late acceptance, refused/unconfirmed cancellation and restart preserve ownership; caller credentials are neither persisted nor invented on recovery. |
| Streaming disclosure | `JobSseSubscriptionTest`, `JobRoutesTest`: completion during subscription cannot be lost; revoked access closes the stream without disclosing subsequent results, and deleting an unfinished job ends its stream with the cancellation. |

The default suite runs with `mvn -pl venue -am test`. Cross-component tests marked
`@IntegrationTest`, including `RemoteJobSecurityTest` and `JobAdapterRemoteTest`,
also require `-Dcovia.tests.integration=true`; include them explicitly in security
validation. They use local fixture venues and need no LLM provider credentials.
