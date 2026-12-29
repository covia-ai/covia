# Adapter System

This is the canonical developer guide and contract for Covia adapters. It
covers how adapters are constructed, configured, published, invoked, given
private state, tested, and packaged. Adapter-specific settings and operations
belong in [CONFIG.md](CONFIG.md); the operation data model is defined in
[OPERATIONS.md](OPERATIONS.md).

## Model

An adapter bridges Covia operations to an execution environment: lattice
state, an LLM, an external protocol, a database, another venue, or any other
backend. An operation asset and its adapter are deliberately separate:

- the catalog path, such as `v/ops/http/get`, is the user-facing reference;
- `operation.adapter`, such as `http:get`, is internal dispatch metadata;
- the engine resolves every operation reference to metadata before dispatch,
  so an adapter never receives null metadata;
- every invocation receives a `RequestContext` and runs through a `Job`.

Adapters extend `AAdapter`. Most implement
`invokeFuture(RequestContext, AMap, ACell)` and return a
`CompletableFuture<ACell>`. Adapters that directly control a multi-turn or
suspendable job override the job-aware `invoke` method instead. Blocking I/O
should run on `AAdapter.VIRTUAL_EXECUTOR`; Covia Jobs have no framework-level
timeout.

Nothing should wait on Java's shared thread pool, which any code in the process
can fill: give `supplyAsync`, `runAsync`, the `*Async` methods and
`delayedExecutor` an executor, and make a client that calls `sendAsync` with
`HttpClients.newBuilder()`, since the JDK's own completes on that pool whatever
executor it is given.

Persisting a Job preserves its record, not its running execution. Adapters are
not required to continue work after restart. `recoverJob` reconciles the saved
record with what that adapter can actually recover; it may report failure
instead of restoring execution. A resumable execution needs an adapter-specific
checkpoint or an external operation that still exists. A submission key only
prevents duplicate acceptance; it supplies neither of those capabilities.

Synchronous adapters may return `CompletableFuture.completedFuture(result)`;
they need no delegation record or repeatable request key. HTTP `/invoke`
dispatches execution separately from acknowledgement, so even a synchronous
adapter cannot hold the job-handle response until execution completes.

Remote Grid runs and A2A sends use the engine's `RemoteJobs` observer. An
accepted remote handle survives individual request failures; a lost submission
acknowledgement records uncertainty and is never blindly replayed. Before it
contacts another venue to hand it new work, a message or a write, an adapter
calls `RemoteJobs.requireNotClosing()`, which refuses once the venue has begun
shutting down. See
[JOBS.md](JOBS.md#remote-delegation) for the implemented lifecycle and
[REMOTE_JOBS_DESIGN.md](REMOTE_JOBS_DESIGN.md) for the further protocol design.

The default invocation path claims `PENDING → STARTED` with `Job.start` before
calling `invokeFuture`. Job transitions commit atomically; only the winning
transition triggers its continuation. Start, pause and resume continuations see
the committed state and may immediately advance it again. They should schedule
their next step promptly. A synchronous exception or JVM error fails the Job
before propagating; late completion cannot replace a terminal state. Typed
failure causes are committed together with the failure record.

Error codes are **optional and adapter-specific**. Ordinary `job.fail(message)`
and `job.fail(exception)` produce no `errorCode`. An adapter may opt in with
`job.fail("adapter:condition", message)`, or an exception type with a code of
its own (`CoviaException.failureCode`), for a condition it explicitly defines
and supports as a stable machine-readable contract, and may add structured
facts as `info`. The human-readable `error`
remains available. There is no mandatory taxonomy or inference from prose;
consumers must handle missing and unfamiliar codes as generic failures. See
[JOBS.md](JOBS.md#optional-adapter-specific-error-codes) for the job surface
and the agent adapter's `agent:unknown-session` example.

Cancellation hooks run after cancellation commits, including when registered
late, and each registration is claimed once. Hooks must signal promptly:
propagate to owned local children directly,
and dispatch network cancellation asynchronously with
`RemoteJobs.attemptCancellation`. The adapter interprets its backend response;
the helper retains sanitised evidence without changing the local terminal result.
See [JOBS.md](JOBS.md#remote-delegation). The default bridge
cancels the returned `CompletableFuture`; this alone does not interrupt blocking
work. Adapters needing interruption must retain the worker's `Future`, register
their own cancellation hook, and use `completeFromJobFuture` for completion.
Terminal cleanup releases job resources before existing result-future
continuations run.

Capability checks belong at the point of action, before any side effect.
A directly bound operation checks the resources its action uses through the
relevant `Engine.require*` methods; it does not require `invoke` merely because
it runs as a Job. A generic invocation surface additionally checks `invoke`
on the operation reference its caller asks it to look up. REST reference
submission is checked by JobManager; a direct grid tool still invokes its
target and must respect the target's invocation scope. Do
not infer authority from an operation name or confuse `ctx.getAuthorityDID()`
(who acts) with `ctx.getUserDID()` (whose namespace the action uses). See
[UCAN.md](UCAN.md) for the authority model.

When adding an action, document its exact resource, ability, any extra
identity restrictions, and which checks apply to generic, bound-tool and
deferred calls. Add standard abilities to `covia.api.Abilities`, UCAN.md §3.2
and COG-13; module extensions belong in the module contract and UCAN.md's
module inventory. Reuse Convex's CRUD constants and slash-boundary matching.
Test that the required leaf works on the intended resource, a sibling or
different resource fails, and direct binding does not skip resource checks.
If a condition is meant to constrain every execution, it must be attached
to an action check every execution crosses, not only to generic `invoke`.

An act only its owner may do, whatever a caller was granted, asks
`Engine.inPersonDenial` beside its authority check, and is listed in
[RULES.md](RULES.md#acts-that-are-the-owners-alone). Test that an
unrestricted agent of the owner's and a delegate under `admin/sudo` are
refused.

`engine.venueContext()` is the operator's authority. Act under it only on what
the operator declared: venue configuration, or a record created under
`requireVenueAuthority`. Never use it on a reference taken from operation
input or from a record a user created, such as a secret reference or a
catalog path. Resolve those under the caller's or record owner's context, so
another principal's resource, the venue's included, needs a grant. A null
capability scope covers the caller's own namespace only: `requireAuthority`
on a resource that is not DID-scoped does not establish venue authority.

Read a reference a caller supplied with `engine.resolvePath` or
`engine.resolveAsset`. Both check that the caller may read it: another user's
path needs a grant, and a capability scope must cover the caller's own.
`resolvePathUnchecked` and `resolveAssetUnchecked` are engine-internal: their
context selects whose namespace a bare path means and confers no authority.
Use them only after applying the check the read needs (for example
`asset/read` before an asset lookup) or for state the adapter owns.

### Filesystem access

Installed adapters run as trusted venue code. Before using a drive or path
on a caller's behalf, authorise the action under the caller's context.
Within `covia.adapter`, use `FileAdapter.target` for configured roots and
check writability before mutation. For caller-supplied content references
use `Engine.resolveContent` with the original request context.
Check every endpoint separately, including the directory affected by
creation. A drive handle gives direct storage access and carries no path
restrictions from the request. See the [filesystem authority boundary](DLFS_ADAPTER.md#authority-boundary)
for the checks on each operation.

## Atomic local session delivery

Messaging adapters can use `ConversationRouter.deliver` with a trusted
`RequestContext.SessionDelivery` participant. Agent intake runs on a native
`VenueState.transact` draft, so the session input, adapter receipt and conversation
mapping and Job admission state publish together. The callback must use only draft-bound components,
perform no I/O, and tolerate retries. Returning false discards the draft as a
duplicate. The engine flushes before waking the agent, and `deliver` returns
without waiting for the agent's reply: the chat Job when the agent took the
message, whatever has become of the Job since; null when the participant had
taken it already; and otherwise a `JobFailedException` saying why the agent
refused it, after one retry on a new session when the conversation's saved
session has gone. A flush failure propagates to the caller; no
background retry is started and already committed input is not rolled back.
`ConversationRouter.onResponse` observes replies
on the shared virtual executor, handles failed Jobs and skips duplicate deliveries.
Adapter writes use `AdapterState.inVenue(draft)`, preserving the original account
generation even across deletion and recreation. The router holds the engine's
monitor and the binding lifecycle lock through admission, so stopped/deleted
bindings cannot recreate private session mappings after cleanup, and releases
both before the flush. Call `deliver` without holding either.

Telegram, Slack and WhatsApp use this contract for local agent receipts. Discord
uses the same admission/reply separation and atomic session mapping, but its Gateway
intake has no durable inbox or duplicate-message guarantee; a failed delivery is
reported once and never retried.

Workers claim each receipt before media downloads, preprocessing or dispatch.
They make one attempt. A known admission failure records FAILED with a reason
and last error; interrupted STARTED work remains for inspection. Neither is
replayed automatically. Local session admission completes the receipt atomically
with the input, mapping and Job admission state. Later flush or reply failures
must be reported without claiming that committed input was rolled back.

HITL uses a native `Users.transact` transaction to resolve the inbox request,
write the requesting Job's final result, and append the session notification.
Competing resolutions cannot overwrite the winner or append another notification.
Signing happens before the transaction; notifications and wake happen after commit.
A flush error reaches the responder directly; live Job waiters still observe the
committed result. There is no prepared-resolution checkpoint or replay step.
Signed tokens stay in the requester's Job/session, never in the responder's `h/`.
An older resolved request without a saved result fails explicitly rather than
remaining INPUT_REQUIRED or reconstructing a missing grant.
A session notification is independent of the completed HITL Job and survives
restart before wake. If the requesting session is gone, the request still resolves
and the adapter reports the unavailable destination.

This is a local handoff contract, not an exactly-once external-effects claim.
Remote agent facades cannot join the transaction. Keep their existing provider
protocol, and keep preprocessing and outbound delivery outside the transaction.

## Reference-addressed content

Storage adapters implement `ContentProvider` so consumers can resolve and write
content through `Engine` using the provider's reference namespace and authority
checks. `getContent` returns null for unrecognised references; optional
`putContent` and `createContent` return false when unsupported. Recognised
references that fail authorization must throw, never degrade to another provider.

`createContent` is the create-only contract: providers must atomically reserve a
new filename and throw `FileAlreadyExistsException` on conflict. Do not implement
it as an existence check followed by an overwriting write, or fall back to
`putContent`. Host files use `CREATE_NEW`. For DLFS, the writer checks that
the entry is absent when committing the upload. Callers such as Telegram
can retry a different filename without risking existing content.
DID-scoped DLFS references use URL-encoded paths, decoded once before path
normalisation and authorization; relative DLFS paths retain their literal spelling.

### Outbound URL handling

Every actual HTTP send also calls `engine.requireOutboundHttp(ctx, method, url)`:
`outbound/http/<method>` on the caller's `outbound` resource, with the transmitted
URL supplied for `nb.url`. This applies inside provider SDKs, on retries and on
redirect hops, not just to the initial adapter invocation. Pooled transports do
not retain the previous caller's authority. Configured model calls use harness
context; model calls made as tools use agent context. The complete contract and
migration from `outbound/any` are in [OUTBOUND.md](OUTBOUND.md).


An adapter that accepts an HTTP destination normalises it before host or
capability checks, then uses exactly that URL for transport and credential
resolution. `.` and `..` path segments, including percent-encoded spellings,
name their resolved destination; ambiguous encoded separators, nested path
encoding, dot parameters and traversal above the root are refused. Normalisation
preserves reserved path escapes and query data. A grant for `/api` therefore
cannot send a credential to `/api/../admin`. The rule applies to redirect targets
as well as initial requests. The HTTP adapter rechecks authority for retained
credential headers on every hop and refuses the redirect before sending when
a grant no longer covers the destination. Requests with URL secret placeholders
remain within those grants for their entire redirect chain. `admin/outbound/bypass` exempts host restrictions, not URL
syntax or normalisation.

Use `engine.outboundUrl(ctx, url)` for caller-selected destinations: its return
value is the normalised URL after the host guard. `HTTPURLs.normalize` is the
shared normaliser for configured endpoints and URL prefixes. Do not merely check
a transformed URL and then pass the original spelling to an HTTP library.


### Outbound WebSockets

An adapter that talks to a provider over a WebSocket uses `covia.venue.socket`
rather than the JDK client directly. `SocketConnection.open(target, settings,
listener)` is one connection: it pings, ends one gone silent or sending too
much, sends in order, and reads the next message only when the listener has
handled the last. `SocketClient` keeps one open, connecting again after a random,
growing wait. It asks its supplier for a `SocketTarget` before each connection,
which is where an adapter checks authority and resolves credentials, so each
connection is checked as things stand then. Check a caller-chosen address with
`Engine.requireOutboundSocket(ctx, url)`. `OutboundCredentials` resolves a
caller's `s/NAME` and `oauth/<provider>` references.

## Lifecycle and configuration

The significant lifecycle is:

1. A built-in adapter is constructed, or a module constructs one its jar
   declares (see [Optional module packaging](#optional-module-packaging)).
   At launch a module's adapters are discovered before the
   venue is prepared, so the venue can migrate their state with its own; the
   constructor may not use the engine.
2. Registration offers the effective `adapters.<name>` configuration through
   `configure(config, strict)`, for a module's adapter as for a built-in,
   whether or not the adapter is enabled. At launch, a configuration an
   enabled adapter refuses leaves it failed (below), and a disabled adapter's
   refusal is logged; the launch goes on.
3. An adapter that accepted its configuration is installed, enabled or not:
   `install(engine)` binds the engine and private `AdapterState`, then
   `installAssets()` declares its assets and catalog. Installing is in
   memory: the venue writes the adapter's assets, and for an enabled one its
   catalog and information, when it publishes the registration. A venue's
   start writes every adapter registered as it starts and the whole catalog
   in one transaction, each adapter's writes a subtransaction of their own,
   so a start that stops writes none of them;
   a registration after that is one transaction, written before
   registration returns. A disabled adapter's assets are written too.
   **Installed and started are
   separate phases**: an installed adapter owns its jobs whether or not it
   is started. **Configuration and installation are inert**: they start no
   thread, process, network activity or operator code, so an adapter that
   never starts does nothing but recover its jobs (step 4). Live work, such
   as loading operator scripts, fetching models or scheduling a sweep,
   belongs in `start()`. A `configure` call may end work its new settings no
   longer allow, but starts work only while the adapter is started, which it
   knows from its own state (set by `start()`, cleared by `stop()`), not from
   having an engine. An adapter that refused its configuration is
   not installed until enable or restart offers it again and it accepts; an
   enabled adapter whose installation fails is failed (below).
4. Before the venue serves requests, `recoverJob(job)` is called once per
   non-terminal durable Job the adapter's operations own, whether or not
   the adapter will start. The default stabilises and never re-executes;
   override to re-attach or retry
   (see [JOBS.md § Recovery](JOBS.md#recovery-on-restart)). An
   adapter's jobs are recovered once per venue run: enable and restart do
   not recover them again.
5. `start()` is the second phase: only an enabled adapter is started, and
   starting makes it live, the venue sending it work and publishing its
   `v/info/adapters/<name>` record. It activates adapter-owned workers after
   assembly, catalogue publication, secret provisioning and recovery, and
   takes up whatever the adapter left until it runs. It must be idempotent:
   runtime registration, enable and restart also call it after publishing
   the adapter on an already-live engine. A prepared engine defers it until
   activation. If it fails, the adapter is left failed (below).
6. Runtime `adapter/configure` calls `configure` again and republishes public
   configuration and information if accepted, whether or not the adapter is
   enabled. `configure` is a notification: the adapter decides what the
   change means for its work, whether to keep it for the next `start()`,
   apply it in place or restart its own work. A change it refuses by throwing
   is reverted: the venue offers it the settings it had. If it refuses those
   too, it is unconfigured: an enabled adapter is stopped and left failed,
   and enabling or restarting it offers it its effective configuration before
   it starts.
7. Disable removes live dispatch and public introspection, then calls
   `stop()`, but retains the instance and durable catalog metadata. Enable
   restores it and calls `start()` again. `stop()` ends the workers `start()`
   started and keeps the instance's resources; nothing, `configure` included,
   starts them again before `start()`. It must be idempotent: the venue stops
   a failed adapter again on restart and disable. The default does nothing; a
   messaging adapter stops every bot, closing its poll or connection.
   Replacing an active instance stops it before the new one starts. If the new
   one fails to start, it is closed and the old one is restored and started
   again, unless it had failed; otherwise the old one is closed.
   Restart (`venue:adapter/restart`) calls `stop()`, offers the adapter its
   effective configuration again and calls `start()`.
   Stopping does nothing to the adapter's jobs: work in flight runs on, on
   the stopped instance, and what it does when it finishes or tries to act
   while the adapter is stopped is the adapter's own policy.
8. Module unload deregisters its live adapters and closes `AutoCloseable`
   resources and the module classloader. In-flight jobs retain their adapter
   instance and may finish. A module's adapters are the instances it
   registered, not their names: one registered in place of a module's under
   the same name, such as an embedder's, is not the module's, so unloading
   or reloading the module leaves it, and `v/info/adapters/<name>` names no
   module for it.
9. At venue shutdown, in-flight Jobs get `shutdown.graceMs` to finish;
   `suspendJob(job)` is then called for each still in flight, whether or not
   its adapter is started. The default pauses a pausable Job and cancels the
   rest; override to record a durable wait and let the thread go
   (see [JOBS.md § Shutdown](JOBS.md#shutdown)).

`start()` and `stop()` are effects on the running venue, so the engine calls
them under its monitor after the registry change they announce, never from a
lattice transaction (which may run its callback again) or on a fork of the
venue's state. An adapter that implements `stop()` never runs workers beside
its predecessor or replacement. When
`stop()` returns, the adapter starts no new autonomous work, and work already
under way neither commits nor acts outside the venue: a messaging bot's writes
and sends check that it is still running.

### An adapter that is not running

An enabled adapter that fails to start is failed: its `start()` failed at
launch, enable or restart, it refused its configuration or failed to install
at launch, enable or restart, its writes failed at launch, or it could not
take back its settings after refusing a change. An adapter whose writes fail
at launch leaves none of them: none of its assets, catalog entries or
information are stored, and the other adapters' writes commit. The engine calls `stop()` to end whatever a failed
`start()` began and reports the failure as the adapter's
([ERRORS.md](ERRORS.md)): a Covia exception with a reason as it is, logged at
WARN, or once at ERROR for an integrity failure; anything else as the
adapter's fault.

A failed adapter is treated as a stopped one, as if disabled, except that it
stays enabled. Its `v/info/adapters/<name>` record is withdrawn (the catalog
metadata remains), and `Engine.getAdapter`, `getAdapterNames` and
`hasAdapter` (and so `findAdapter`) leave it out. Every part of the venue
that uses adapters directly therefore sees it as absent and treats it as it
treats a disabled one: the outbound guard refuses rather than check without
the `http` adapter's settings, and a login method it provides is
unavailable. An adapter that `auth.methods` or `auth.venueProof` names
therefore still stops the launch if it fails, as a disabled one does. The
venue sends a stopped adapter, failed or disabled, no new work: its
operations, internal calls to them, and messages, pause and resume for its
live jobs are refused with `UnavailableException`
(`Engine.ADAPTER_NOT_RUNNING` for a failed one). The venue runs without it:
one adapter that cannot start costs only what it provides.

**A stopped adapter's jobs are its own.** Whether an adapter is started
decides only whether the venue sends it new work; what happens to its jobs
is its policy either way. Stopping or starting it at runtime does nothing to
them, and at launch an installed adapter recovers its jobs whether or not it
will start, so booting with a stopped adapter is the same case as stopping
one with jobs in flight. Cancelling a stopped adapter's job runs its
`cancelIn` and `stop(job)`; at shutdown its jobs go to its `suspendJob`. An
adapter whose policy depends on whether it runs tracks its own `start()` and
`stop()`, as the messaging adapters do, and takes up in `start()` what it
left until then: the agent adapter wakes agents with queued work whenever it
starts. An adapter that refused its configuration or failed to
install is not installed, owns no jobs, and its unfinished jobs are
recovered as a missing adapter's are, not by its own `recoverJob`. One whose
writes failed is installed and recovers its own.

The reason is for operators: `venue:adapters` lists the adapter as enabled
with `status: failed` and the `reason`, and embedders read it from
`Engine.adapterFailure(name)`. `venue:adapter/restart` (or enable) brings it
back once the cause is fixed: it offers the adapter its configuration,
installs it if it never was, writes and publishes it and starts it. Disabling it forgets
the failure.

`start()` therefore throws a Covia exception whose reason an operator can act
on: `UnavailableException` for a port in use or a service out of reach, the
P2P node's launch failure being one. Recovery runs before `start()`, so an
adapter that then fails to start has already recovered its jobs, and a
restart does not call `recoverJob` again.

Two failures still stop the launch: an adapter's stored state recorded at a
newer version than it supports (`UnsupportedVersionException`), and an
adapter that `auth.methods` or `auth.venueProof` names being unavailable. Runtime registration differs
too, because module loading undoes what it registered when a registration
throws: a new instance registered on a started engine (`registerAdapter`,
`venue:module/load`) that refuses its configuration or fails to start is
rolled back and the failure thrown.

The venue config is authoritative again after restart; runtime enable,
disable, configure, load, and unload changes are not persisted. Full operator
semantics and authority requirements are in
[CONFIG.md, “Runtime adapter lifecycle”](CONFIG.md#runtime-adapter-lifecycle).

### Ending a job

Every job is run by one adapter, fixed when the job is created, and that
adapter ends what it started when the job is cancelled. Deleting a job that
has not finished cancels it first, so the same holds then. The job calls it
once:

- `cancelIn(draft, job, adapterData)` runs inside the transaction that cancels
  the job. It ends what the adapter linked to the job (a request it opened, a
  task it queued), so the job and its links change together. It must be a pure
  edit of `draft`, since the transaction may be retried. The default links
  nothing.
- `stop(job)` runs after the cancellation commits and stops the job's running
  work. The default cancels what was recorded with `runs`. An override that
  has other running work stops it and calls `super.stop(job)`. Holding work in
  a map keyed by job id is enough: register the work, then call `stop` if the
  job is already cancelled, so a cancel that came first still stops it.

`runs(job, future)` records a future as the job's running work until the job
ends. `bridgeToJob` calls it, so an adapter on the `invokeFuture` path gets
cancellation for nothing. Pass the `Future` from `ExecutorService.submit` for
work that must be interrupted: cancelling a `CompletableFuture` interrupts
nothing.

What `cancelIn` needs to find its links goes in the job's **adapter data**
(`JobManager.updateAdapterData`), kept with the unfinished job outside its
status record. So does anything else the adapter keeps only to carry the job
on, such as what `recoverJob` needs after a restart. Only the job's adapter
reads it, callers never see it, and it goes when the job finishes. Keep it
before the link exists, or check `job.isFinished()` after making the link, so
a cancel in between leaves nothing behind. Adapters hold work and data this
way, never callbacks: a job has no mutable hooks.

The job's record is for its caller. An adapter writes there only what the
callers of its operations are told, and documents each field it adds
([JOBS.md](JOBS.md#what-an-adapter-adds)); a field a finished job's caller
still reads, such as the session a later call continues, belongs there, and
the adapter's own bookkeeping never does.

An adapter whose work can be suspended answers `canPause(job)` and implements
`pause(job)`, and likewise `canResume(job)` and `resume(job)`. Both default to
refusing, and the job refuses with them. `pause` and `resume` run after the
change commits, so each sees the new status.

`configure` receives the effective adapter configuration: static
`adapters.<name>` overlaid by runtime reconfiguration. It is the one
configuration hook, for a module's adapters as for built-ins. Adapters that
read `engine.adapterConfig(getName())` lazily need not override it. An adapter
that cannot run on this host, such as one whose native runtime is missing,
fails its `start()` with `UnavailableException`, which leaves it failed.

An override of `configure` should validate the whole proposed configuration
before changing live fields, and reject unknown settings when `strict` is
true. It accepts a configuration by returning and refuses it by throwing. A
setting it refuses, whether malformed or unusable on this venue, throws
`ConfigurationException` with an actionable message built from a
constant on the adapter. Work that fails as valid settings are applied, such
as a listener on a port in use, throws `UnavailableException`: the settings may
be right, and a retry may succeed. Either reaches whoever supplied the
settings unchanged: the operator at start-up, enable or module load, or the
caller of `venue:adapter/configure`, whose change is then reverted (Lifecycle,
item 7). A parser that also reads an operation's
input throws `IllegalArgumentException`, and `configure` rethrows it as
`ConfigurationException` with the cause chained; any other exception
escaping `configure` that is not a Covia exception is the adapter's fault
([ERRORS.md](ERRORS.md)).

A refusal names the setting by its path and states the rule it breaks:
`adapters.p2p.port must be 0 (any free port) to 65535`. It never repeats what
was given, neither the value nor a name the operator chose. An array entry is
named by its index, as in `adapters.p2p.peers[1]`, and an entry the operator
named by its place among the names beside it in alphabetical order, as in
`adapters.slack.bots[2 of 3 by name]`. A setting the adapter does not know is
named by its place too, with the settings it does know and the one most likely
meant. `covia.utils.SettingPaths` writes these. An exception whose message
quotes the value, such as a path or URL parser's, is not chained as the cause.

Security boundaries and reserved settings must remain enforced even in lenient mode.
The reserved `enabled` key is owned by the framework.

Never publish an effective config object wholesale. `publicConfig()` is an
explicit allow-list and defaults to publishing nothing; the helper
`publicConfig("key", ...)` selects named top-level fields. Credentials,
private endpoints, allow-lists, and other operator-private values must not
appear there.

Adapters can implement `covia.venue.auth.VenueProofMethods` to contribute named
venue identity proof mechanisms for operators to list in `auth.venueProof`
(CONFIG.md). A mechanism returns null when the venue reached at a target holds
a DID, or the reason it does not, and may let a success be reused for a period.
It dials the target only through the connection it is given, which passes the
outbound guard. Any listed mechanism suffices, so each must be sound on its
own. Declarations are immutable for the installed instance, and a disabled
adapter's mechanisms are withdrawn.

Adapters can implement `covia.venue.auth.AuthenticationMethods` to contribute
named trusted verifiers (`Map<AString, Verifier>`). Each verifier receives the
selected venue method id and transient `ACell` input, returns an `AuthResult`
for that method, or throws `AuthException`. Declarations must be immutable and
stable for the installed adapter instance; use replacement to change them.
Configuration hooks validate before changing verifier behaviour, as for other
adapter settings. See [AUTH.md §3.1](AUTH.md#31-grid-native-data-and-operations).
Their protocol settings belong under the owning adapter's existing configuration,
and their availability follows this lifecycle. `auth.methods` binds venue method
ids to trusted adapter implementations, with a local implementation selector
when needed. A binding cannot load or enable an adapter. Core auth also keeps
shared policy and sessions; implementation lifecycle remains adapter-owned.
Public operation assets alone cannot register a trusted authentication verifier.
Verification runs outside the engine lifecycle monitor. A successful result
is rejected if the adapter registry/configuration revision changed while it
was being verified, including disable/re-enable of the same instance.

## Public catalog and introspection

An active adapter can contribute these public lattice surfaces:

```text
v/ops/<catalog-path>                 canonical operations
v/skills/<name>                     canonical agent skills
v/agents/templates/<name>           canonical agent templates
v/info/adapters/<adapter>            framework and adapter information
v/adapters/<adapter>/
├── info                             adapter information
├── config                           explicitly public configuration only
├── ops/...                          mirror of its operations
├── skills/...                       mirror of its skills
└── templates/...                    mirror of its templates
```

Declare these in `installAssets()`:

```java
@Override
protected void installAssets() {
    installAsset("example/run", "/adapters/example/run.json");
    installSkill("example", "/skills/example.json");
    installAgentTemplate("example", "/agent-templates/example.json");
}
```

Catalog paths are explicit and independent of the dispatch string. Their
segments must match `[a-z][a-z0-9-]*`. Asset resources are loaded through the
adapter's own classloader first, which lets the same helpers work from a
module jar.

### Operation discovery

`AAdapter.getOperations()` returns an immutable
`AMap<AString, AMap<AString, ACell>>`: **adapter-local name → full asset
metadata**. The new `GET /api/v1/adapters/{name}/operations` endpoint returns
this map directly. Schemas, descriptions, defaults and extension fields stay
inside the original metadata; clients need no hash lookup or catalogue tree
traversal. For example, `/api/v1/adapters/skills/operations` returns:

```json
{
  "list": {
    "name": "List skills",
    "operation": {
      "adapter": "skills:list",
      "input": {"type": "object"}
    }
  }
}
```

Declare an operation without a mutable binding with
`installOperation("local-name", metadata)` inside `installAssets()`. Existing
`installAsset(catalogPath, ...)` and `installTestAsset(...)` helpers also
publish operations: the local name is the declared catalogue name with the
adapter's own leading segment removed, if present. For example,
`skills/list` becomes `list` and `venue/adapter/disable` becomes the single
map key `adapter/disable`. These keys are opaque names, not paths to traverse
or invoke. The new `installOperation` helper rejects a conflicting definition
of an existing local name; repeating identical metadata is harmless. Legacy
catalogue helpers retain their existing permissive behavior: if declarations
map to the same local name, the last operation declaration wins in discovery,
matching the adapter-owned mirror's precedence. All original catalogue
bindings remain available. Non-operation assets at legacy catalogue paths
keep their bindings but do not enter the operation metadata map.

Only explicitly published operations enter this map. Skills, agent templates,
model-catalogue entries and example assets keep their separate discovery
surfaces. Mutable operator bindings neither add to nor replace these
declarations. Reading discovery does not rewrite or delete those bindings.
Identical metadata can appear in several lattice locations without creating
independent definitions.

An active adapter with no published operations returns `{}`; an unknown or
disabled adapter returns 404. Publication describes what is offered, not what
a caller is authorised to execute. The Java engine accepts the returned
metadata for invocation; reference-based clients continue to use explicitly
chosen bindings.

This API is additive. `GET /api/v1/operations` still returns its existing
array of named summaries, and `GET /api/v1/operations/{name}` is unchanged.
The `operations` fields in adapter info and the admin listing remain arrays
of catalogue paths from `getOperationPaths()`. `stats.ops` keeps counting
those bindings, so an operation published without a path is discoverable via
the new endpoint but does not increase that legacy count. Existing SDKs do
not need an update; new helpers can opt into the metadata endpoint.

Override `info()` for stable facts a client needs until the next reconfigure,
such as a mount point or enabled protocol feature. Live status, sessions,
connection counts, and mutable health belong behind operations or explicit lattice views, not in
`info()`. Framework-owned fields such as `name`, `description`, `kernel`,
`module`, and `operations` cannot be replaced by adapter information.

Disable and unload retract live dispatch and introspection. Canonical catalog
metadata is durable lattice state and may remain, but it is not invocable
without a live adapter.

## Private state and user-managed storage

There are three separate concerns:

1. **User-managed data.** A user may select any location they can write. An
   operation should accept an ordinary caller-authorised path where this is
   useful, with a sane default such as `w/memory`.
2. **Adapter-owned state.** Each adapter has its own value at
   `:adapters/<name>` within the venue. `adapterState()` returns its lattice
   component; this is not a user workspace or a caller-addressable path.
3. **Secrets.** Credentials a user supplies remain in `s/`, and adapter records
   refer to them only as `s/NAME` references. Resolve secrets against their
   destination (`engine.resolveSecret(ref, ctx, url)`) so URL-bound
   `secret/use` grants apply. Credentials an adapter obtains and rotates on a
   user's behalf, such as OAuth grants, are its own state instead, sealed with
   `SecretStore.seal` under the same keys: no secret operation then reaches
   them, and the adapter gates their use with abilities of its own.

`AdapterState` uses upstream `ALatticeComponent` and `TransactionalComponent`.
The value may be any CAD3 cell: there is no mandatory map, user prefix,
workspace envelope or per-adapter merge rule. An adapter owns its schema and
may wrap the component's cursor in its own typed domain components. For simple
map/vector records, `read`, `write` and `delete` offer type-aware relative paths;
`get`, `set`, `update`, `execute` and `transact` operate on the complete value;
`transact` returns what its callback returned in the run that committed.
Absent state reads as null, and setting null removes it. A transaction needs a
value to start from, so one on state that may be new throws
`MissingValueException` unless the adapter first gives its empty value:
`withDefault(Maps.empty())` reads as that while nothing is stored, and a
transaction that leaves it unchanged stores nothing. `read`, `write`, `delete`,
`set` and `update` need no empty value. `rootPath` and `path` are diagnostic
locations, not workspace API addresses.

```java
AdapterState state = adapterState().withDefault(Maps.empty());
state.execute(draft -> {
    draft.write("settings/theme", Strings.create("dark"));
    draft.write("settings/version", CVMLong.ONE);
});

engine.getVenueState().execute(draft -> {
    draft.adapterState("telegram").write("settings/enabled", CVMBool.TRUE);
    draft.adapterState("slack").write("settings/enabled", CVMBool.FALSE);
    // User, schedule and other domain operations can join this same commit.
});
```

For a user-owned change, capture `adapterState(ownerDID)` before validation,
credential preparation or other work that can overlap account deletion.
Use the same handle through commit, including `state.inVenue(draft)` when
joining a venue transaction. Binding again after validation could pick up
a replacement account. Prepare random values and sealed credentials once
outside the retryable change.

Long-lived user-owned workers must capture `adapterState(ownerDID)` when
created and use that component for their durable state, including configuration
records. Reads, cursor updates and transaction commits are fenced to that
account's generation. Call `requireCurrentUser()` before admitting queued work.
The unbound component is for adapter-wide administration and deletion hooks;
it does not infer ownership from field names. Messaging uses `users/<did>` and
`config/<name>` as its own schema, but neither is a framework requirement.

A venue is one authoritative running application instance. All these components
share its atomic state and transaction boundary. Whole-venue LWW selects complete
snapshots for backup, replication and failover; it does not combine changes from
independently executing forks. Arbitrary workflow invariants and external effects
cannot generally be merged. Failover must fence the previous writer before the
replacement starts producing outputs. No per-adapter publication framework or
independent store is introduced.

Existing `w/adapters/<name>` data in the venue principal is moved on first
access to that adapter component. The exact value is copied and the old key
removed in one venue transaction, including when access happens inside a larger
transaction. No unrelated adapter or user data is scanned on startup. Identical
duplicate values are safe to collapse; conflicting old and new values fail
without changing either copy. There is no generic field merge or dual-write
fallback. Older binaries that write the workspace layout must not be run against
a migrated store. The small legacy `w/user-deletions` queue migrates similarly
to `:user-deletions` in the venue `0 → 1` migration, with an on-access fallback
for transitional records. Venue `:version` describes this compatibility contract;
it does not require an eager rewrite of adapter state. See
[PERSISTENCE.md](PERSISTENCE.md#venue-versions-and-migrations).

### Versioned state and migration

An adapter that changes the shape of its state versions it. A venue holding
older state then has it migrated before the adapter reads it, and state newer
than the adapter understands is refused instead of misread. Built-in adapters,
modules, and adapters an operator or embedder adds all use the same hook.

```java
private static final List<MigrationStep> STATE_STEPS = List.of(
    new BotsUnderKey(),     // 0 → 1
    new LimitsAdded());     // 1 → 2

@Override public List<MigrationStep> stateSteps() { return STATE_STEPS; }

/** Version 1: the bot registry, version 0's whole state, moves under "bots". */
static final class BotsUnderKey implements MigrationStep {
    @Override public ACell apply(ACell state) { return Maps.of("bots", state); }
}
```

- Each step is a `MigrationStep` (`covia.venue.migration`), a class of its
  own with its own tests. Step `i` takes state at version `i` to version
  `i + 1`, so `stateVersion()` is the number of steps. A schema change adds a
  step at the end; a released step never changes.
- The venue records the version each adapter's state has reached in its
  `:adapter-versions` region. An adapter with no steps is at version 0 and
  records nothing.
- Steps run in order from the recorded version, and the new version is
  recorded with them. A legacy `w/adapters/<name>` value moves first. A venue
  with no state for the adapter records the adapter's own version, lower or
  higher, without running a step: with nothing stored, there is nothing to
  misread.
- At launch, the built-in adapters and every configured module's adapters
  migrate together, after the venue's own steps, in the one transaction that
  opens the venue and before any bootstrap write. A refusal or a failing step in
  any of them discards the whole transaction, so the start fails with the store
  exactly as it was. A module adapter with the same name as a built-in replaces
  it, and that built-in never registers, so it cannot refuse the module's
  newer state.
- An adapter registered later (in the `beforeStart` hook, on an engine prepared
  by hand, or by loading a module at runtime) migrates in its own transaction as
  it registers.
- Migration is not only a start-up event. `Engine.migrate()` migrates the
  venue and every installed adapter at any time, in one transaction, and an
  embedder migrating a store itself passes each adapter's `stateMigration()` to
  `VenueState.migrate(keys, adapters)`. An adapter installed after a migration
  migrates as it registers.
- Either way, steps run whether the adapter is enabled or disabled, and before
  `configure`, install or any deletion hook sees the state. A step cannot depend
  on the adapter's configuration.
- Each step is a pure function of its argument: no I/O, no engine calls, no
  clock, no runtime changes. The transaction may run it again, or discard its
  result. It returns the same cell when nothing changes, and throws for a shape
  it does not recognise. The state and version then stay as they were, and the
  start or registration fails.
- The form released in 0.10.0, overriding `stateVersion()` and
  `migrateState(version, state)`, still migrates as before. It is deprecated
  for removal; give `stateSteps()` instead.
- Stored state recorded at a newer version than the adapter supports is
  refused with an `UnsupportedVersionException` naming the adapter, including a
  disabled adapter, so the start or registration fails. To run an older build without
  restoring the state from before the upgrade, remove the adapter from the
  configuration; disabling it is not enough.
- Registration migrates the replacement's state first, while the instance it
  replaces is still live; that one stops only when the replacement starts. When
  loading a module at runtime that raises its state version, disable the old
  instance first.
- The built-in test adapter is at version 3, so every venue, both release
  fixtures and `VenueMigrationEndToEndTest` run this path. Version 1 keeps
  version 0's shape. Versions 2 and 3 are synthetic: each step adds the
  version it reaches to the state's `migrations` log, and refuses state not in
  its version's shape, so a test sees which steps ran, in what order.

### User-visible extension routes

`x/<adapterName>/...` is a virtual route into an active adapter's explicit
view for the addressed user. It does not expose `:adapters/<name>` automatically
or create an `x` field in user storage. Adapters own the shape of the view:
maps, vectors, scalars and pure projections are all supported.

Override `latticeView(owner, ctx)` to return a Convex `AForkableCursor<ACell>`,
or null for no view (the default). `owner` is the account the path addresses,
which the router has checked the request may reach. For example, an adapter
whose private schema stores public account data under `accounts/<did>` can
expose just that subtree:

```java
private static final AString ACCOUNTS = Strings.intern("accounts");

@Override public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
    // Entry views: a write creates the map and the entry, and an absent entry reads as absent
    return Covia.entry(Covia.entry(adapterState(owner).cursor(), ACCOUNTS), owner);
}
```

Select state by `owner`; `ctx` is the request as it is, its namespace and
execution its own. The owner-bound component retains account deletion and
recreation guards. Keep credentials and internal records outside the exposed
subtree: reading a parent returns its entire value, including descendants.

Execution references live together in `ctx.getExecutionScope()`, qualified by
its `ownerDID`, which a frame driving another account's execution, such as a
controller's harness, never changes. The local
`getAgentId()/getSessionId()/getJobId()/getTaskId()` helpers return null when
the execution belongs to a different user, so `n/`, `c/` and `t/` cannot
silently target identically named records in the request's own namespace. Use the
qualified scope for attribution. Explicitly binding a new local execution ID
under a different user starts a fresh scope without inheriting the old IDs.

Views are read-only by default. Override `latticeWriteDenial(owner, ctx, path)` for
write, append, copy-to and delete at selected paths relative to the view root.
Return `null` to allow, or a refusal reason; the router returns that reason
unchanged. Adapters own value validation in their cursor write transformations.
An empty path addresses the whole view. Allowing a parent write allows replacement
of its entire subtree; deny it if descendants must remain protected. Writable
views must connect to authoritative venue state, retaining its atomic update
and transaction semantics. A cursor over a projected snapshot must stay read-only.

The standard `covia:read/list/slice/inspect/write/append/delete/copy` accessors,
`Engine.resolvePath` and agent context references use the same route. Normal
`crud/read`, `crud/write` and `crud/delete` authority applies in addition to the
adapter policy. `<owner-did>/x/<adapter>/...` addresses a local owner's view
under the usual cross-user delegation rules. Bare paths accept strings or vectors;
DID-qualified addresses use strings.

Hooks and cursor transformations must be local and pure, with no network I/O
or external effects. Update callbacks and policy checks may run again on a
transaction retry. External actions remain adapter operations/jobs. Views are
scoped to one operation/transaction: do not cache them across operations or
reconfiguration. Disabling or unloading
an adapter removes its route; absent views never fall through to user storage.
The bare `x` route has no automatic directory listing; use adapter discovery for
available implementations and their documented paths.

This is a routing contract, not a persisted schema change: existing records and
the venue version are unchanged.

#### Try it with the test adapter

When the `test` adapter is enabled, `x/test` provides:

| Path | Purpose | Access |
|------|---------|--------|
| `x/test/context` | Current `caller`, addressed `user`, `venue`, and `execution` (`owner`, `agentId`, `sessionId`, `jobId`, `taskId`); unset IDs are null | Read-only |
| `x/test/samples` | Unicode/multiline text, a number vector, a nested record, null and empty containers | Read-only |
| `x/test/scratch` | Persistent, per-user scratch data of any value shape | Read/write/delete |

The adapter advertises these paths at `v/info/adapters/test/lattice`. Try the
normal accessors (paths are also available as agent context references):

```text
covia:read    {"path":"x/test/context"}
covia:slice   {"path":"x/test/samples/numbers","offset":2,"limit":3}
covia:copy    {"from":"x/test/samples/record","to":"x/test/scratch/example"}
covia:append  {"path":"x/test/scratch/events","value":{"message":"hello"}}
covia:read    {"path":"x/test/scratch"}
covia:delete  {"path":"x/test/scratch"}
```

Reading diagnostics or fixtures writes nothing. Scratch survives adapter reload
and venue persistence; deleting its owner removes it through the normal adapter
deletion hook. The venue principal gets its own view and scratch, with the same
cross-user delegation rules as other callers. Context shows the actor and owner
separately for delegated reads, and never exposes credentials or proofs. Root
replacement is denied so it cannot overwrite the read-only branches. Scratch is
disposable test data, not included in user exports.

### User deletion hooks

`AAdapter` has two narrowly scoped lifecycle hooks:

- `deleteUserState(did, state)` removes the adapter's user-associated durable state through
  the supplied **transaction-bound** `AdapterState`. It runs atomically with
  the user tombstone, namespace and login-alias removal. Use only that component;
  no live engine writes, runtime changes or I/O. It may run again on a transaction
  conflict. The adapter owns all schema-specific cleanup; the default hook is
  for adapters without user-associated state.
- `onUserDeleted(did, previousUser)` runs after the commit is flushed. Stop
  workers and release external resources here. It must be idempotent, including
  when runs overlap, and throw on incomplete cleanup so the venue can retry. The previous user record is
  available only on initial deletion, never retained for recovery. Tolerate null
  on retry and an instance that was never installed, having refused its
  configuration.

An adapter needing durable external cleanup identifiers must maintain its own
cleanup records outside the data it erases and consume them idempotently in the runtime
hook. Recovery cannot depend on the erased namespace or an in-memory snapshot.

Deletions take no lock: they may overlap each other and adapter registration,
and each pending entry is finished against its tombstone.

Both hooks apply to disabled adapters. Incomplete work is indexed privately at
`:user-deletions/<adapter>/<did>` within the venue; `_venue` covers core
job/scheduler cleanup. Entries contain only the deletion tombstone, not deleted
payloads. Unloaded adapters retain their state and a pending entry until their
next activation, when both hooks run before workers start. The framework cannot
interpret an unavailable adapter's private schema. Failures leave the account revoked and bar
recreation. Repeat `user:delete` to retry; loading an unavailable adapter also
reconciles its queue. Normal startup checks only these small pending queues,
with no sweep of user or job records. Repeating deletion repairs adapter data
left by tombstones from older venues as well.

`deleteAgentState(agentDID, state)` is the agent counterpart, for state an
adapter keeps under an agent's own DID (`<owner>:g:<id>`), such as the crypto
adapter's keyrings. `Engine.deleteAgentState` runs it for every registered
adapter, enabled or disabled, in one transaction each time the agent is
deleted, under the same rules as `deleteUserState`. `onAgentDeleted(agentDID)`
follows once that has committed: stop what runs for the agent there. A module adapter not loaded
at the time is not called and keeps what it holds. State kept for an agent
under its owner's DID goes with the owner.

User deletion removes the user's messaging records and stops their bots,
including configured bots. Agent deletion removes only bots **created by**
that agent. A bot that merely routes messages to the agent keeps its own
lifecycle. The registry, sessions and provider records are removed together,
then the runners stop. A replacement agent with the same name starts without
the old bots. Recreating a bot requires an explicit create operation.

A provider passes the creator supplied to `newBot` into the runner's
`ConversationRouter` and returns it from `MessagingBot.router()`. The router
retains the creator for that runner's lifetime and checks the binding is
still active before admitting work. A stopped runner cannot acquire its
replacement's authority. The binding's session guard must close on stop.

Telegram records a retired name under the owner's adapter state in the same
commit as removal. Legacy workspace cleanup is best effort. Rearming skips
retired names in the old registry, and a new bot of that name ignores old
workspace session mappings. External effects already in flight
are not part of the lattice transaction; provider-specific cleanup remains the
adapter's responsibility.

The corresponding public and private roots therefore have different roles:

| Root | Owner and purpose | Visibility |
|------|-------------------|------------|
| `v/adapters/<adapter>/` | Published operations, skills, templates, facts, safe config | Public discovery surface while active |
| `:adapters/<adapter>/` | Durable runtime records, sessions, preferences, recovery state | Venue-private; accessed by adapter code |
| `<user-did>/x/<adapter>/` | Adapter's explicit view for this user; no separate storage | Normal CRUD authority plus adapter policy; read-only by default |
| `<user-did>/w/...` | User-selected content and working data | Governed by that user's workspace capabilities |
| `<user-did>/s/...` | Credentials and secret material | Secret-store rules; adapter state stores references only |

State schemas need explicit tests. Cover the exact canonical paths, venue
ownership, restart recovery, deletion, config/runtime separation, malformed
records, and any migration from an older layout. A new schema should define
which version wins during migration and make repeated migration idempotent.
Version it with `stateSteps`
([Versioned state and migration](#versioned-state-and-migration)), and test each
step: older state converts, a current state comes back as the same cell, and an
unknown shape is refused.

Every adapter that keeps state has its own migration tests, fast and in memory:
- Keep the adapter's state at every version, oldest first, and assert
  `assertNull(adapter.checkStateMigration(states))`. It fails when the adapter
  raises its version without a state for the new one, or when the steps from
  an older version miss the current state.
- Plant the state a release wrote, where that release wrote it, register the
  adapter on a prepared in-memory engine, and read the state back through the
  adapter's own paths, deletion hook included. Each messaging module's
  `<Provider>MigrationTest` does this for 0.9.11's layout. No store, listener
  or bot is needed.

## External agent interactions

`covia.adapter.remote.ARemoteAgentAdapter<I extends RemoteInteraction>` is the
shared Job-facing base for outbound A2A, Claude Code and native Covia agent
proxies. External means execution controlled outside Covia's own agent loop;
the transport may be HTTP, a local CLI, or an SDK.

Subclasses select interaction operations with `isInteractionOperation` and
implement `startInteraction`. The base claims `Job.start` once, routes
messages, binds cancellation and removes live bindings on
terminal completion. Administrative operations retain `invokeFuture` dispatch.
Providers validate their target, credentials, options and resource authority
before effects. Construct a passive `RemoteInteraction` and bind it with
`bindInteraction` before starting work, or on remote acceptance when its handle
first becomes known. Late acceptance after local cancellation still cancels
the interaction. An adapter that records the remote job with `RemoteJobs`
binds through `accepted(job, id, bind)`, which runs the binding before the
record shows the remote id: whoever can see the id can then cancel the remote
work.

An interaction implements `deliver(messageRecord)` and `cancel()`. Delivery
receives the original structured Job message; it must throw on unsupported or
unacknowledged delivery. Returning means accepted, not completed. Local queue
acceptance is not durable external acceptance. A task, turn and conversation
have different completion rules: A2A mirrors the remote task, Claude `run`
completes after one turn, and Claude `session` waits in INPUT_REQUIRED after
each reply. Only conversation operations opt into `returnsFirstReply`.
Progress uses the shared `publishProgress(job, message, data)` helper: one
line a person can read, with the provider's own detail beside it, kept in
the Job's record as its current state (JOBS.md, Progress). Provider-native
results, message parts and session/task identifiers are preserved.

Recovery stays explicit. A2A and `remoteagent` compose `RemoteJobs` for durable
submission intent, what is needed to reach the task again (never a sign-in
credential or a secret's value; JOBS.md) and reattachment to an accepted task.
How a job follows its task is kept in the job's entry (`RemoteJobs.kept`);
its record shows the task's `delegation.remoteId` and `remoteStatus`, and
`delegation.notFollowed` once the venue stops following it. Observation failure cannot manufacture execution failure or
authorize replay. Claude may reconstruct an idle conversation through
`restoreInteraction`, as the job's caller in the state the job keeps
(`JobManager.callerContext`); resuming a transcript does not recover an
interrupted turn. There is no default resubmission, polling loop or lifetime timeout in
the base. Cancellation is a request, not proof of remote cessation.

`VenueRemoteAgent` is a Java proxy over any authenticated `Venue`, including
`LocalVenue`. Its `request` returns a task handle without SDK result polling;
`task`, `deliver` and `cancel` operate on that handle. The built-in
`remoteagent:request` is an internal transport operation; applications use
`agent:request` or `agent:chat` on an [agent definition](./AGENT_LOOP.md#221-agent-definitions-and-external-implementations). It accepts the native
`agent:request` fields plus optional `venue` and `authenticateAs`, and preserves
the destination task's output envelope. A new request with `sessionId` starts
a new task in that conversation; a message to an existing proxy Job continues
that task. The Job records `sessionId` separately from `delegation.remoteId`.

Native remote connections share `VenueConnection` with Grid: anonymous by
default, explicit target-bound caller identity, or an explicitly delegated
venue relay. Omitting `venue` carries the complete current RequestContext to
the local agent, and the job keeps that state in its entry, as every recorded
job does (JOBS.md, A job's state). Such a local proxy follows its task by the
task's own updates as they are made, reading each again as its caller, rather
than by polling; while its caller cannot read the task, it observes the task
as a remote proxy does. After a restart such a local proxy follows
the same task again exactly as it first did, as its caller acts now
(`JobManager.callerContext`): its status, messages and cancellation reach
that task, and it finishes with the task's outcome. It ends instead when it
had not recorded the task (`RemoteAgentAdapter.LOCAL_INTERRUPTED`), or when
its caller cannot act now, as when it keeps no state
(`RemoteAgentAdapter.CALLER_CANNOT_ACT`, naming the task). The task then runs on: the venue never acts on it without its
caller's authority. A remote proxy reconnects as it first connected and
observes the same task, except one that signed in as its caller: the venue
keeps no such credential, so its recovery fails, naming the remote task and
its venue.

### Agent dispatch hooks

Adapters implement `validateAgent`, `agentInvocation`, `agentSession` and,
when needed, `agentOutput` on the shared base. An adapter whose `agentOutput`
gives only part of what the provider answered, as A2A's text, returns the whole
from `agentReply`, which the result carries as `reply`. `agentInvocation` is a pure
translation into a backend operation and input; it must not submit work. The
venue calls the form that is also given the line naming who sent the turn, or
null where a native agent would see none (AGENT_SESSIONS.md §2.2); by default
it drops the line and calls the form without it. An adapter whose backend
shows the line to its model overrides it, as Claude Code does. The
base's existing interaction lifecycle handles that backend Job. `agentSession`
must work for failed and cancelled Jobs too. Parent recovery attaches to the
saved child; child recovery belongs to its provider. Neither path resubmits an
uncertain invocation. Startup restores all job handles before adapter recovery
so parent subscriptions attach to the actual recovered child.

Agent metadata, creation, admission and supported operations are defined in
[AGENT_LOOP.md §2.2.1](./AGENT_LOOP.md#221-agent-definitions-and-external-implementations).
Conversation identity, continuation and recovery behaviour are defined in
[AGENT_SESSIONS.md §2.2](./AGENT_SESSIONS.md#22-external-agent-sessions).

## Messaging adapters and webhook ingress

`covia.adapter.messaging` is the provider-independent support used by the Telegram,
Discord, WhatsApp and Slack modules. These classes live in the venue API; optional modules depend on
them with `provided` scope and do not bundle their own copies.

- `AMessagingAdapter<S, R>` owns config/runtime bot registration, reconciliation,
  restoration, selection, per-owner capability gates, secret lookup, retry
  scheduling and shutdown. Subclasses parse their settings and supply live
  `MessagingBot` instances; workers start through `start()`, never `install()`.
  A spec implements `MessagingBotSpec` for identity and agent/operation routing.
- `ConversationRouter` serializes whole turns and resets per opaque conversation
  key, invokes Jobs as the binding's configured user, restores agent sessions,
  and applies the result/silent/fixed reply policy. It imposes no Job timeout.
  Its queue is in memory and is **not durable acceptance**.
- `ConversationSessions` stores mappings under the existing private
  `config/<bot>/sessions` or `users/<did>/sessions/<bot>` roots, each
  conversation to the id of its agent session, a Blob. Numeric Telegram
  and Discord keys retain their paths. Other keys are encoded as single safe
  path segments; `ConversationRouter.key(installation, channel, thread)` builds
  an unambiguous compound key. Optional legacy callbacks support migration.

Transport, credentials, sender/recipient admission, group visibility, provider
payloads, formatting, limits, and outbound API schemas stay with the provider.
An allow-listed sender does not automatically authorize posting into a channel
visible to others. Operation handlers retain their provider-native payload
contracts; sharing conversation machinery does not introduce a common wire format.
Providers with multiple credentials override `validateRuntimeCredentials` to
require secret references for each one. Public information must not expose
installation credentials or private recipient policies.

### HTTP callbacks

An adapter may implement `covia.adapter.webhook.WebhookHandler` to receive
`GET` and `POST /webhooks/{adapter}/{binding}`. The server registers these routes
once and looks up the active adapter on every request, supporting runtime module
load, disable, enable and unload. Unavailable/non-webhook adapters return 404;
already-dispatched requests follow the normal in-flight module semantics.
There is no retained module handler after a request completes.

The SPI uses JDK types, not Javalin/Servlet classes. `WebhookRequest` preserves
raw body bytes, case-insensitive headers and query parameters. The route limits
bodies to 1 MiB and opts into venue HTTP rate limiting. It does **not** require
a venue bearer, map the caller to a venue user, or assume that a binding name
authenticates a request. The provider must verify its signature and replay
constraints, validate the app/installation/destination and sender, and choose
the `WebhookResponse`. Signature verification must precede parsing that changes
the signed representation or any side effects. Challenges and unsupported
event types also need provider-specific handling.

### Receipt durability and retries

`WebhookInbox` is an optional durable receipt primitive, usable by both HTTP
and socket transports. Give each installation/binding a private root such as
`config/<binding>/inbox` or `users/<did>/inbox/<binding>` and a provider event ID.
IDs are hashed into path segments; the original ID remains in the record.
Records contain `id`, `input`, `status`, `receivedAt` and, on completion,
`completedAt`, with the agent session and chat job (`sessionId`, `jobId`,
Blobs) when a local session delivery completed it; FAILED adds `reason`,
`lastError` and `failedAt`. Input must contain the event needed for processing, **not**
access tokens, signing secrets or credential-bearing HTTP headers.

1. Authenticate/admit the event, then `accept(id, input)`. This writes PENDING
   and flushes the configured store before returning. Duplicate deliveries
   retain the original receipt and also flush, covering an earlier failed
   durability barrier. A failed acceptance must not receive a success ack.
2. Acknowledge promptly, independently of agent execution. Schedule PENDING
   receipts even on duplicate delivery; scan them again on startup. No worker
   is started automatically by the inbox.
3. Within the conversation queue, `claim(id)` changes PENDING to STARTED and
   flushes before work begins. Only the winning claim may execute. A failed
   flush must not proceed to effects.
4. After processing and any required reply, `complete(id)` flushes COMPLETE.
   Duplicate callbacks must not resubmit the Job or send another reply.

A binding whose state is deleted when it stops writes through
`inbox.guardedBy(lock, open)`: `open` is asked holding `lock`, and once it says
no, nothing is written, `accept` and `fail` return null and `claim` returns
false. Take no lock of your own around these calls: each waits for a flush,
which must not happen inside `synchronized` (`Engine.flush`).

Local agent intake also claims before preprocessing, then uses `deliver` to
complete the receipt in the same venue transaction as session input, mapping
and Job admission state. Failed admission becomes FAILED. FAILED receipts are
terminal and excluded from completed-receipt pruning.

STARTED records found after an interruption are uncertain: the provider must
reconcile them with its Job/send checkpoints and external state. The shared
inbox deliberately offers no automatic replay of started work. Persisting a
Job does not recover its execution, and an external send cannot be atomically
committed with the inbox. This is not an exactly-once guarantee. Claims coordinate
one Engine, not multiple independently running replicas. Memory/temp venues
retain their normal ephemeral durability. `pruneCompleted(cutoff)` removes only
completed receipts older than the cutoff in one transaction and flushes once
when the batch changed. The provider chooses retention beyond its retry window and
must clean binding-owned inbox/checkpoint data in `deleteRuntimeState`, which
runs in the transaction that removes the bot's shared records.

### HTTP messaging workers

`AWebhookMessagingAdapter` and `WebhookBot` implement the shared binding
worker, fed by signed HTTP callbacks or a provider connection, used by the optional [WhatsApp](../../covia-whatsapp/README.md) and
[Slack](../../covia-slack/README.md) modules. They require credential references,
keep configuration private, and publish `send`, `create`, `delete` and `bots`.
A module that implements `fetchMedia` may also ship `/adapters/<name>/download.json`,
published as `<name>:download` (`{bot?, media_id, destination?, fileName?}`, gated on
`<name>/download`), which the shared class runs: without the file there is no such
operation. A module may also ship `/adapters/<name>/bot-management-skill.json`, published as
`v/skills/adapters/<name>-bot-management` for its main skill to reveal, and
`/agent-templates/<name>.json`, published as `v/agents/templates/<name>`.
Providers implement validation, signed callback parsing, admission and sends.
`MessagingHttp` uses a bounded response body, request/connection timeouts and
no redirects or automatic send retries; none of these timeouts limits a Job.

Config callback names are `c-<name>`. Runtime names are `u-<hash>`, derived from
owner and bot name, and returned as `webhookPath` by create/bots. Names locate
bindings; provider signatures authenticate them. Runtime records remain at
`users/<did>/bots/<name>`. Inbox roots are
`config/<name>/inbox/<identity>` or `users/<did>/inbox/<name>/<identity>`.
Session roots use `sessions` in place of `inbox`, with a further configuration
version segment before the encoded conversation key. Identity is the CAD3
hash of a compound owner/provider-installation key; version is the settings
map's hash. Resolved credentials are never stored in either record.

A spec declares its ingress. `webhookIngress()` (default true) enables the
callback route; otherwise the route answers 404. `connectionIngress()` makes
the worker hold a provider event connection. The provider opens it through
`AWebhookMessagingAdapter.openConnection`, returning a `MessagingConnection`.
The worker opens it once credentials resolve, on a virtual thread, never on
the shared retry thread. It reconnects at once after a normal end (a provider
refresh) and after the retry interval following a failure. It closes the
connection on stop, and `bots` reports `connection` as `CONNECTED`,
`CONNECTING` or `RETRYING`. The provider authenticates the connection, calls
`WebhookBot.accept` and acknowledges only after it returns. Both ingresses may
be enabled; they share one inbox and router. `MessagingHttp.socket` checks a
provider-issued socket URL (WSS, or WS on loopback).

Some providers balance a credential's events across all of its open
connections. In that case `openConnection` returns a lease from
`SharedConnections`. Bindings whose credential resolves to the same value
share one connection, keyed by the credential's hash in memory only. The
opener receives the current members and routes each event to the bindings it
concerns. A lease ends with the shared connection and leaves the group before
its binding reconnects. The last lease out closes the connection. Possession
of the credential is the sharing test, so bindings with different credentials
never share, whatever installation they claim.

The worker scans PENDING receipts on start and periodically for late secret
provisioning. For local agents, the conversation queue serializes admission:
PENDING is claimed as STARTED before preprocessing, then becomes COMPLETE in the
transaction that appends input and saves the mapping and Job admission state.
Admission failure becomes FAILED without retry. Further inputs can be admitted while
the agent is thinking. Replies
run independently; a turn/send failure cannot reopen or replay a delivered receipt.
Reply callbacks are not a durable outbound queue, so a process interruption can lose
a reply. Operation handlers and remote agents retain claim-before-execution and
complete-after-reply behavior; their STARTED receipts remain uncertain after failure
and are not replayed. Pending records also carry `bindingVersion`;
after a policy/handler change, an older version fails once with the
`WebhookBot.RECONFIGURED` reason rather than executing under the new settings. Completed receipts
continue deduplicating across those changes. Changing owner/installation
isolates both inbox and sessions. No automatic receipt pruning is performed.
`bots` reports `pending`, `started` and `failed` receipt counts.

Stopping a worker prevents queued work, late replies and late session writes.
Deleting a runtime binding removes its registry, sessions and inbox; this
also removes its deduplication history. An already dispatched external request
may finish. Recreating a deleted binding is a new intake lifecycle.

### Provider boundaries

The first modules implement text messaging over HTTP callbacks and, for Slack,
Socket Mode. The remaining provider-specific extension points are:

- **WhatsApp:** bind an app and phone-number ID to the owner/handler. Keep app
  secret, verification token and outbound token separate. Verify the Meta
  webhook, split batches into events, deduplicate message IDs within the phone
  binding, and process delivery status separately from conversation turns.
  Template messages and the customer service window remain provider policy.
- **Slack:** make one binding identify an installation, including the workspace
  and enterprise context where applicable. A signing secret enables the HTTP
  Events API receiver; an app token enables a Socket Mode connection feeding
  the same inbox/router. HTTP ingress requires
  Slack signature and timestamp verification against the raw body; Socket Mode
  authenticates its connection with the app token. Slack balances an app's
  envelopes across all its connections, so bindings resolving to one app token
  share a connection and each event goes to every binding of its installation;
  all bindings of an app should use the same token. A channel conversation
  starts with a mention; an un-mentioned reply continues only a thread the
  agent already holds (`WebhookBot.holdsConversation`), and the `message` copy
  of a mention is skipped in favour of its `app_mention`. Keep bot and app/signing credentials
  distinct. Deduplicate Events API `event_id`; the Socket Mode `envelope_id`
  belongs to acknowledgement. Use installation + channel + thread for channel
  conversations and an explicit per-DM policy. Preserve timestamp IDs as strings,
  filter self/bot echoes, enforce channel visibility/recipient policy, and pass
  `thread_ts` through outgoing replies. OAuth installation management and rich
  Block Kit/interactivity remain in the Slack module.

Slack's [Events API](https://docs.slack.dev/apis/events-api/) requires HTTP
acknowledgement within three seconds. Its [request verification guide](https://docs.slack.dev/authentication/verifying-requests-from-slack/)
defines signed body and replay checks; [Socket Mode](https://docs.slack.dev/apis/events-api/using-socket-mode/)
defines envelope acknowledgements. [chat.postMessage](https://docs.slack.dev/reference/methods/chat.postMessage/)
documents threaded replies. None of these transport details belong in the common
conversation or registry classes.

### Relays: one provider binding, many principals

An adapter may also implement `covia.adapter.relay.RelayHandler` to serve the
principals a hub relays to: `GET` and `POST /relay/{adapter}/{binding}/{action}`.
Every venue registers these routes once and answers 404 while no relay adapter is
live; like `/webhooks`, they look the adapter up on every request and cap bodies at
1 MiB. Unlike `/webhooks`, they require a credential the venue accepts (a self-issued
DID JWT is enough) and pass the caller's DID to the adapter; no venue user is created
or admitted. Authentication says who calls; what that principal may do is the
adapter's decision. The handler answers with a future, so an action such as a long
poll can wait without holding a server thread.

Every webhook messaging provider (`AWebhookMessagingAdapter`) is a relay handler.
A binding whose handler is `relay` (`true`, or `{holdSeconds?, maxParts?, admit?,
charge?, notices?}`), in place of `agent` or `operation`, serves many principals from
one provider binding. The binding authenticates, parses and sends exactly as any other,
then `covia.adapter.messaging.RelayBinding` takes over: nothing reaches the durable
inbox, and no Job records message text. Principals use the binding's own id, as in
`/relay/whatsapp/c-main` or the `relayPath` that `bots` reports. A provider needs only
the hooks it wants to change: `maxText` (replies are split to fit), `sendFollowUp`
(later parts of a split reply), `relayReplyWindowMs`, and `relayContact` and
`relayLink` (an address such as a phone number, and a link that opens a chat with the
linking message typed). A provider that puts `media` on its events and implements
`fetchMedia` relays attachments too, and gives them to agent bindings through
`covia.adapter.messaging.MessagingMedia`, the attachment layer Telegram also uses:
private storage in the owner's drive named for the provider, attachment
descriptors, image blocks and the binding's `mediaOperation`. WhatsApp and Slack
both relay; WhatsApp also relays and delivers media, and offers `download`.

| Action | Request | Answer |
|---|---|---|
| `status` | — | `{enabled, linked, …contact}` |
| `link` | `{}` | `{code, expires_in, link?, …contact}`; the person sends `LINK <code>` to the binding; a code lasts ten minutes and is spent once |
| `unlink` | `POST {}` | `{unlinked}` |
| `poll` | `{wait_ms?}` | `{linked, messages[{id, text, timestamp, via, media?}]}`, waiting up to 20 s; `via` holds the provider's `channel`, `from`, `chat` and `thread`; `media` lists attachments as `{kind, mediaType, fileName?, voice?}`, the caption being the text |
| `reply` | `POST {message_id, text}` | `{sent, parts}`: once per message, through the provider's own reply, so its threading and reply window apply; refused with `too_long` beyond `maxParts` (default 10) |
| `media` | `?message_id=…&index=…`, or the same as a JSON body | The attachment's bytes with its media type, fetched from the provider on each request and never kept; only for the message's own principal, inside its reply window; `no_media`, `media_too_large` or `media_unavailable` otherwise |

Errors are `{error}` with the codes `RelayBinding` defines. A principal counts as open
while it has a poll waiting or polled in the last minute. With `holdSeconds` at 60 or
less (the default), a message for a principal that is not open is refused and its
sender told so; a longer hold keeps it in memory that long. `STOP` from the sender
unlinks; an unlinked sender is told how to link; a linked sender of something the
provider cannot relay (a location, say) is told so. The hub's own replies are `notices` (`linked`,
`unlinked`, `notLinked`, `codeUnknown`, `notOpen`, `held`, `textOnly`,
`notAvailable`), each overridable. A relay binding admits every sender unless
`open: false` narrows it to `allow`, and its owner must be a DID, since both hooks run
for that user without a Job record, with the binding's own authority: its creator's,
as for its credentials (`AMessagingAdapter.bindingContext`), and the user's for an
operator-declared binding. `admit` receives `{principal}` before linking,
polling and each delivery and answers `{allowed: true}` or `{allowed: false, code?,
notice?}`; `charge` receives `{principal, parts, message_id}` after a reply is sent.

`covia.adapter.relay.MessageRelay` is the store beneath: links between a provider
sender and a principal (durable, at `<root>/links` and `<root>/principals`, the root
being `config/<bot>/relay/<identity>` or the owner's `relay/<bot>/<identity>`),
linking codes, per-principal mailboxes with the hold policy, each message's opaque
reply address, de-duplication, and one reply per message. Text, codes and addresses
are bounded and in memory, so a restart loses only messages not yet collected.

## Writing an adapter

1. Create a class extending `AAdapter` in a `covia.<module>.<feature>` package.
2. Implement `getName()` and an LLM-friendly `getDescription()`.
3. Implement `invokeFuture`, or the job-aware `invoke` when the adapter owns
   the job lifecycle. Apply the resource gates its action needs before
   effects, and use `getSubOperation(meta)` for dispatch. If it accepts an
   arbitrary operation reference to execute, use the generic invocation path
   (or use `JobManager.requireRemoteInvoke` with the target and submitted input
   before remote submission);
   do not substitute an invocation check for the target's resource checks. Refuse what
   the caller can fix with the Covia type for it, such as
   `InvalidInputException` for bad input, whose message says what is wrong
   ([ERRORS.md](ERRORS.md#types)). The venue checks input against the
   operation's schema only when the operation sets `operation.strict: true`,
   since many operations take dynamic input; otherwise the operation checks
   each field it needs where it reads it, and refuses a missing one with
   `InvalidInputException` naming the field. A refusal of a name the adapter
   does not know from a short list it does (a field, a choice, a setting) can
   add `NearestNames.hint(given, known)`, which names the known one the caller
   most likely meant, or nothing when none is close. Catch a library's exceptions where they are
   called. Anything else that escapes the operation, `IllegalArgumentException`
   included, is the adapter's fault: its Job fails with `Operation <op> failed:
   unexpected <ClassName> in adapter <name>`, logged at ERROR, and the caller
   is told nothing more ([ERRORS.md](ERRORS.md#scopes)). A job-aware adapter
   fails its Job with the exception itself, `job.fail(e)`, so the report names
   the operation.
4. Override `configure` when settings need validation or cached runtime state.
   Override `info` and `publicConfig` only for intentionally public facts.
5. Override `installAssets()` and create JSON operation definitions under
   `src/main/resources/adapters/<name>/`. Ship relevant skills and templates
   with the adapter rather than registering them centrally.
6. Use `adapterState()` only for adapter-owned state. Keep user-managed
   data in caller-authorised paths and credentials in `s/`.
7. Implement `AutoCloseable` when the adapter owns threads, clients, native
   handles, or other resources.
8. Register a built-in adapter in the engine bootstrap, or package it as an
   optional module.
9. Add unit/functional tests and, for a module, a load/unload integration test
   against the packaged module jar.

An adapter that starts a request or hands one to another principal, as a
binding, an access token or a callable does, records that on the request's
route with `RequestContext.via(name, fields, text)`. The venue stamps the
record with the adapter's name and the principal it vouches for, the
context's own; `fields` is the adapter's record of how it carried the request,
just enough to find its information again, and `text` (`RouteText`) is what an
agent the request reaches is told of it beyond that, built from fixed wording
and parts whose shape the venue checks when it shows them. What to record and
say is the adapter's choice; who the principal is, and whether it is the
agent's owner, is the venue's ([AUTHORITY.md](AUTHORITY.md#provenance)).

An adapter can also be a message's source itself, such as one telling a
session that asked for them about posts in a room. Its principal is
`principal()`, `<venueDID>:x:<name>`, as `x/<name>` is its path, and
`principal(path)` is a sub-principal below it, such as one room, for a path of
segments of letters, digits, `.`, `_` and `-`. Neither holds any authority:
they say who a message is from. `sourceContext(path, fields, text)` is a
context whose principal is the adapter, or its sub-principal at `path`, with a
route of one record by the adapter vouching for it, and
`AgentAdapter.deliverSessionMessage(from, owner, agentId, sessionId, message)`
delivers a message from that context to a session the adapter has made sure
may have it. An agent reads it as `adapter x/rooms/design-review (<text>)`,
never as its owner's message, whoever the text names. A session with 50
messages waiting takes no more this way until its agent has read some: the
call throws an `UnavailableException`, for the adapter to report.

The venue shows a record's text by asking the adapter that wrote it,
`routeText(record, reader)`, each time it shows the record. The default
returns null, which shows the text stored with the record. An adapter
overrides it to word its records for the reader or their context:
`Provenance.Reader` names a principal as the reader would (`name`) and says
whether the reader is an agent (`isAgent`), and values from the record go in
typed parts, whose shape the venue checks. The answer must depend on the
record and the reader alone, so a record reads the same every time. While the
adapter is not loaded, or when its wording throws, the stored text shows, and
the failure is logged as the adapter's fault.

Operation metadata should describe inputs and outputs precisely enough for
schema validation and agent tool use:

```json
{
  "name": "Run example",
  "description": "What the operation does and when to use it.",
  "operation": {
    "adapter": "example:run",
    "readOnly": false,
    "activityLabel": "Running example",
    "input": {
      "type": "object",
      "properties": {},
      "additionalProperties": false
    },
    "output": { "type": "object" }
  }
}
```

`operation.input` may describe any JSON value — an operation is not obliged
to take an object. Tools are: MCP `inputSchema` and provider tool schemas
require `type: object`. An operation whose declared input type excludes
`object` is therefore published and callable as an operation, and advertised
as a tool best-effort, but the adapter logs a warning at install because a
tool client may reject the schema or send an object the operation cannot use.
Declare an object schema for anything meant to be called as a tool. The
converse holds too: a string arriving at an operation is a valid input and is
never parsed into an object; that repair happens only at tool-call boundaries,
whose schema admits nothing else.

`operation.readOnly` is optional. An explicit `true` permits result-oriented
execution without a durable job record. `false` or absence retains the normal
durable-job default, preserving compatibility with existing and external
operation assets. Use `true` only for safe reads; operators can still record
classified reads with `recordReadOnlyOperations: true`.

`operation.activityLabel` is optional UI text for a running tool call. It is
never sent in the model provider's tool definition. The runtime falls back to
the asset's top-level `name`, then to the raw tool name when the metadata omits
it.

`operation.secretFields` names the inputs and outputs that are secret values, for
job-record redaction. A field named for the secret itself, such as `seed` or
`token`, is declared too, but in `secretRefs` when a reference to a stored secret
is what it takes.

`operation.secretRefs` names the inputs and outputs that take a reference to a
secret. The record keeps a reference there, so that it says which secret was
used, and hides anything else, which may be the secret itself given by mistake.
References are `s/NAME`, alone or after an account's DID, `oauth/<provider>`,
and a held phrase as a `did:key` or a path.

- An entry is a field's name, or a path of names to a value inside a map, in
  which `"*"` stands for every name: `["auth", "secret"]`,
  `["secretHeaders", "*"]`.
- Where the value named is itself a map, such as an HTTP request's or
  response's `headers`, the rule applies to each entry whose name suggests a
  credential, whatever its case: `Authorization`, `Proxy-Authorization`,
  `Cookie`, `Set-Cookie`, and any name with `key`, `token`, `secret`, `auth`,
  `session`, `signature` or the like in it. The other entries are kept.
- Anything given where a map belongs, such as text or a list, is hidden whole. So
  is the whole input of an operation that declares either list, when it isn't an
  object.

An operation that runs another its caller names, with input its caller gives,
cannot declare the other's secret fields, so its adapter overrides `passesOn` to
say which field holds that input, which operation it is for, and whether its
output is the other's; the venue then hides in the job record what the other
declares in either list ([JOBS.md](JOBS.md#persistence-redaction-validation)).
The answer comes from the input alone, may be asked of a call that is then
refused. It is `PassedInput.elsewhere(field)` when another venue runs the
operation, and `PassedInput.unknown(field)` when this one would but the adapter
can't tell yet which it is. An adapter whose operation returns the output of a
job it waited for names that job with `returnsOutputOf`.

Reference-only inputs such as HTTP `bearerSecret` and `secretHeaders` are
declared in `secretRefs`: they retain their references, and a literal given
there is hidden. Resolving credentials must not replace those inputs with
plaintext. The recorded operation and inputs identify the credential used
without a separate provenance field. An error quotes what such an input held
only when it is a reference.

An adapter passes a credential through `Credentials.sendable` before it sets it as
a header, unless it got it from `OutboundCredentials`, which does so: an HTTP
client refuses a value no header can hold, such as one with a line break, in
words that repeat it, and those would reach the log.

See [OPERATIONS.md](OPERATIONS.md) for defaults, discovery, reference
resolution, and full metadata rules.

## Optional module packaging

Optional adapters should be separate Maven modules when operators may choose
whether to install their dependency tree. A module:

- depends on `venue` with `provided` scope, and may take the venue's test jar
  (`<type>test-jar</type>`, `test` scope) for shared test support, such as
  `TestTemp` for a store that must survive a restart;
- shades only its own runtime dependencies into a `*-module.jar` written beside the slim jar (not attached, so Maven Central receives only the slim jar);
- excludes Covia, Convex, SLF4J, and Logback platform classes;
- excludes every library `covia.jar` already ships (Kotlin, Jackson, Gson,
  Protobuf and the like) and uses the venue's copy, so no package is in both
  jars and the module jar could load as a Java module layer over the venue;
- sets `covia.module.name` to `covia.<name>`, which the parent POM writes as
  the jar's `Automatic-Module-Name`;
- declares every adapter in `META-INF/services/covia.adapter.AAdapter`, each
  class with a public no-argument constructor. The venue reads only the
  module jar's own file, so a module's adapters are exactly those it declares;
  an adapter declared on the venue's classpath, such as one an embedder
  ships, never belongs to a module;
- uses the services resource transformer when shading;
- includes its operation JSON, skills, and templates in its own resources,
  under classpath paths the venue jar does not use (for example
  `/adapters/<name>/skill.json` rather than `/skills/<name>.json`, which the
  venue's connection skills occupy), so both jars can share one classpath;
- has an integration test that loads the actual shaded jar and verifies its
  catalog appears and retracts correctly, that the jar names its module, and
  that it carries no package `covia.jar` ships.

Boot modules are listed in `modules`, which names only the jar; each adapter
a module declares takes its settings from `adapters.<name>`. Runtime loading is
additionally gated by `dynamicModules` and venue authority. See
[CONFIG.md, “Venue modules”](CONFIG.md#venue-modules) for operator settings and
[BUILD.md](../../BUILD.md) for reactor and release packaging. Existing
`covia-telegram`, `covia-discord`, `covia-sonnylabs`, `covia-speech`, and
`covia-sql` modules are concrete examples.

## Test checklist

At minimum, test the following where applicable:

- configuration accepts valid values and rejects malformed known values;
- strict mode rejects unknown keys, while invariant/security keys cannot be
  used to bypass fixed boundaries in lenient mode;
- no refusal of a setting repeats what was given (`SettingRefusals` in the venue's
  tests checks this);
- operation dispatch receives resolved metadata and applies capability checks
  before effects;
- public info and config contain no tokens, secrets, or private settings;
- catalog operations, skills, templates, and `v/adapters` mirrors materialise;
- disable, enable, reconfigure, unload, and close semantics preserve or release
  state as designed;
- `AdapterState` values and ownership are exact, recover after restart, and
  clean up without exposing adapter-global state as user workspace data;
- external I/O is exercised through a deterministic local fake where possible;
- module service discovery and the shaded artifact work in integration tests.

Run the owning module tests during development and `mvn clean install` before
release so the full reactor, javadocs, shaded jars, and module integration
tests are verified.

The messaging adapters' tests run their bots against a venue and a loopback
fake of the provider, so they are integration tests
(`-Dcovia.tests.integration=true`, `BUILD.md`); the default suite keeps the
helpers they call directly. They need no provider credentials. WhatsApp and
Slack module integration tests boot a private venue with the packaged module,
post signed HTTP callbacks, and capture outgoing requests at a loopback fake API.
They cover verification challenges, rejected signatures, duplicate delivery,
reply context, explicit sends, and disabling/unloading the live HTTP receiver.
Telegram's module test exercises polling and sending against its local fake API.
The shared `MessagingHttpTest` checks malformed and oversized responses,
redirects, provider errors, and deadlines before headers and during body reads.

Run the focused messaging tests and packaged-module checks from the root:

```bash
mvn -pl covia-whatsapp,covia-slack,covia-telegram -am verify -Dcovia.tests.integration=true -Dtest=MessagingHttpTest,WhatsAppAdapterTest,SlackAdapterTest,TelegramAdapterTest,ConversationRouterTest,WebhookInboxTest,WebhookRoutesTest -Dsurefire.failIfNoSpecifiedTests=false
```

These are local contract tests; they do not validate live provider credentials,
subscriptions, permissions, or delivery over the public internet.

## Related references

- [CONFIG.md](CONFIG.md) — operator configuration and runtime administration
- [OPERATIONS.md](OPERATIONS.md) — operation metadata, references, and defaults
- [UCAN.md](UCAN.md) — capabilities and proofs
- [GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md) — lattice namespaces and federation
- [../CLAUDE.md](../CLAUDE.md) — venue architecture and adapter inventory
- [../../BUILD.md](../../BUILD.md) — build, module artifacts, and release flow
