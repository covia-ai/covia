# Persistence and Lattice Component Layering

## Venue versions and migrations

Each signed venue value has an integer `:version`, alongside `:did` and
`:timestamp`, at `:grid/:venues/<owner-key>/:value/:version`. This identifies
the persisted format contract, independently of the software release published
at `v/info/version`. Each venue owns its version; the application root and the
upstream signing envelope do not.

`VenueState.initialise(did, keys, adapters)` runs `VenueState`'s ordered migrations,
then the state migrations of every adapter starting with the venue, before any
Engine bootstrap writes, adapter activation or recovered work. On launch those
adapters are the built-ins and every configured module's adapters, collected by
`Engine.launch` on a new engine, or by `Engine.prepareLaunch` when a host such
as `VenueServer` prepares first. It is one venue transaction: a refusal or a
failing step discards all of it, so a start that fails leaves the store exactly
as it was. An engine prepared with plain `prepare()` migrates each adapter as it
registers instead.

Start-up is only one caller: migration is a call, at any time.
`VenueState.migrate(keys, adapters)` runs the venue's steps and the given
adapters' in one transaction, on a running venue or on a store before launch.
`keys` are the venue's secret store keys (`SecretStore.keys(venueKeyPair)`),
which a step that carries secrets over reads them with. `Engine.migrate()`
runs it with every installed adapter, and an adapter installed afterwards
migrates as it registers. `VenueState.migrate(keys)` alone migrates the venue
without adapters.

A missing version means
legacy `0`; explicit `0` follows the same path. Nil, negative and non-integer
versions are invalid. A version above `VenueState.CURRENT_VERSION` refuses local
startup with an `UnsupportedVersionException`, which carries the stored and
supported versions, without modifying the venue or its store. Opaque
replication is not permission to execute a newer format.

`:version` is the gate every build checks. It advances whenever Covia's own
schema, or the schema of a component Covia ships, changes in a way an older
build cannot read, so every older build refuses the result. That includes
formats Covia adopts from Convex anywhere in the store, such as the DLFS drive
nodes in the root `:dlfs` region, outside the venue value: the Etch header does
not show a change in them, so `:version` is the only thing a later build can
check.

A user export (`user:export`) carries its own format version,
`UserExports.VERSION`. It advances whenever the shape of a user's stored state
changes in a way an older build cannot read, as `:version` does, so an older
venue refuses the export rather than importing shapes it cannot read.

An adapter versions its own state instead, in the venue's `:adapter-versions`
region, and migrates it through `AAdapter.stateSteps`:
in the start-up transaction above, or, for an adapter registered later, in its
own transaction as it registers
([ADAPTERS.md](ADAPTERS.md#versioned-state-and-migration)). That
version is the adapter's own gate: raising it does not change `:version`, and
it covers adapters Covia does not ship, such as modules an operator or
embedder adds. A change to a built-in adapter's state that the adapter does
not version still advances `:version`. Version 1 includes the optional
`:adapter-versions` region; a venue without it holds no versioned adapter
state.

`VenueState.peekVersions(store, ownerKey)` reads the stored versions from an
open store without an Engine and without writing. An embedder calls it before
starting a venue on that store, to learn whether the start will migrate or
refuse the store, and to take any copy it wants first.

The `0 → 1` migration (`UserDeletionsRegion`) moves the small legacy `w/user-deletions` index to the
venue's `:user-deletions` region and advances `:version` in the same transaction.
Conflicting copies fail without changing either copy or the version. Identity
initialization is part of that transaction too. Exceptions roll everything back;
concurrent edits retry against the latest state. Reopening a current venue does
not rewrite or re-stamp it just to check its version.

**Version 1 permits transitional records.** Adapter values at legacy
`w/adapters/<name>` move exactly and atomically on first access. Existing lazy
job/session/secret migrations remain owned by their components. No venue-wide
user, job or adapter scan is added. The version identifies the formats readers
and writers must understand, not completion of a bulk rewrite. Adapters retain
ownership of their private schemas.

For a venue format change, add a step class at the end of
`VenueMigrations.steps` (`covia.venue.migration`), with its own tests, and
raise `VenueMigrations.VERSION`, the number of steps. A step is a pure function of the
venue value, with no I/O, and may run again on a retried transaction; the
version advances only after the step succeeds. Keep expensive per-record conversion lazy and explicitly include the
supported transitional forms in that version's contract. Test rollback,
compatibility rejection and reopen behaviour. Do not bump this integer for an
ordinary software release. Binaries predating version checks must still be
excluded operationally from upgraded stores.

[MIGRATE.md](MIGRATE.md) covers venue migration as a whole: its requirements,
who owns each part of the schema, and each migration in this build with its
code. The transitional records this section permits are the shapes it lists
as converted on use.

## Snapshot implementation contract

With Convex's lattice applications, `LatticeHost` owns publication
and persistence. Covia registers its live `CoviaApplication` on that host;
`NodeServer` attaches the host's publisher. Components explicitly bind their
clock and signing policy and share storage; there is no component-parent policy
inheritance. `application.sync()` only reconciles application working state.
`application.host().sync()` publishes the current root, and
`application.host().flush()` supplies the durability barrier.
`application.publish()` runs the first two and then persists each venue's copy
through the host (`ALatticeComponent.persist`). The copy then reaches all it
holds, a write made during the host's save included, through soft references,
and holds strongly only writes made since. Engine calls `publish()` and then
the barrier for an explicit `flush()` and on close. A concurrent write remains pending
when the host finishes publishing an older snapshot; the host does not merge
that stale snapshot back into current state.

Whoever opens the host decides when state is published and saved, and runs the
host's workers for it: `host.autoSync(interval, application::publish)` publishes the
application on an interval, and `host.autoFlush(interval)` forces the store to
disk on another. `VenueServer` starts both once its venue is running, every
`VenueServer.SYNC_INTERVAL` (100 ms) and `VenueServer.FLUSH_INTERVAL` (10 s). On
an Etch v2 store, the default, a process crash loses at most the last sync
interval's writes and a machine crash the last flush interval's. An Etch v3 store
(`etch.version: 3`, which encryption uses) recovers nothing written after its last
completed flush. A flush marks it clean and its next write marks it open, so one
that crashes with writes since its last flush refuses a normal open until it is
repaired (`etch repair`) or restored from a backup (Convex `ETCHv3.md`). The
engine runs no worker of its own. Each worker reports
its first failure, which the venue logs at ERROR. Closing the host stops them,
then syncs the application and checkpoints once more.

The application runs the venues mounted in it: `application.mount(keyPair,
config)` builds a venue's engine, and nothing else does. Embedders build the
application on their own `LatticeHost` and mount their venue; restart tests unmount a venue and mount it again, or open a
new application over the same store, as production does
([EMBEDDING.md](EMBEDDING.md#starting-and-stopping)).

`VenueState`, `Users`, `User`, `Agent`, `Sessions`, `Session`, `Jobs`, `JobRecord`, `ManagedUsers`, `Schedule`, `AdapterState`, `AssetStore`, `SecretStore` and
`Workspace` implement upstream `TransactionalComponent`. Ordinary domain
mutations are atomic; `transact(draft -> ...)` groups several operations into one
local commit. Choose the component containing all data the operation reads or
writes, obtain its children from the supplied draft, and keep external I/O out
of the callback. Conflicts rerun the callback; exceptions discard the attempt.
Retained draft objects remain isolated after completion. Nested transactions
commit into their enclosing draft, not into live state.

The normal operation shape is **event → atomic domain update → external outputs**.
Validate invariants against the same snapshot being changed. Obtain child views
from the transaction's draft, then perform timers, notifications and network/job
execution after the outer commit. A commit is not an exactly-once external effect:
crash-sensitive dispatch still needs its existing durable claim/recovery protocol.
Do not introduce I/O or runtime service calls inside retryable callbacks.

A recorded venue job's `JobRecord` (`user.jobs().job(id)`, null when there is no
such job) is its primary record. Admission creates it explicitly; updates only
edit an existing row, and a job removed while a caller holds its `JobRecord` reads
as null. `VenueJob` reads and mutates
that component directly, then runs runtime hooks after commit. History edits and
late cancellation diagnostics share this record, including after runtime-cache
eviction. There is no persistence callback copying an in-memory record back to
the lattice. Transient/client handles use local records; a handle whose backing
row/account was erased may finish locally but cannot recreate storage. See
[JOBS.md](JOBS.md) for redaction, result and recovery semantics.

`agent.session(id)` is a composable component for an existing session. It owns
frame history, pending input, summaries, external-turn claims and cycle completion.
Session creation and admission checks stay at the agent boundary. Agent operations
compose session edits with status checks, task removal and timeline updates in one
transaction, using children obtained from its draft. Failed frame validation rolls
back the entire completion. Session updates never recreate a missing session;
retained account guards also apply through the child view. Stored record formats
are unchanged, including legacy history/load migration on cycle admission.

```java
agent.execute(draft -> {
    if (!draft.session(sessionId).beginCycle(epoch, turns, pendingCount)) {
        throw new IllegalStateException("Session is no longer available");
    }
    draft.setStatus(Agent.RUNNING);
});
// Dispatch runtime work only after this outer transaction returns successfully.
```

```java
venue.execute(draft -> {
    var user = draft.users().ensure(did);
    user.agents().create(Strings.create("assistant"), config, null, null, null);
    user.workspace().write(CoviaPath.parse("ready"), CVMBool.TRUE);
});
```

Components bind their editing policies once. Rebinding reconstructs timestamped
views over draft storage; commit targets bound storage, avoiding double stamping.
User storage retains the account-generation guard at the destination, so a
transaction cannot commit into a deleted or recreated account. A venue
transaction updates the unsigned working copy. Sync signs the copy into its
record. Committing does not publish the host or flush the store.

Adapter components live directly at `:adapters/<name>` within that same venue
value. They have no user-workspace envelope and no independent publication
boundary. Each adapter owns its schema. A user-owned worker receives an
account-generation-guarded view; its transactions cannot commit after account
deletion or recreation. Legacy venue-workspace state moves lazily and atomically
on access, with conflicts reported rather than merged. User cleanup tracking
belongs to the framework's `:user-deletions` region. See [ADAPTERS.md](ADAPTERS.md).

Login provisioning commits the account and login directory row in one venue
transaction. Named user creation includes the initial authentication keys in
that transaction. A key conflict leaves the account and directory unchanged.
The venue also validates and installs its configured named users in one
transaction at startup.

Agent wake changes likewise commit the thread's intent, schedule
event and stored handle together. `Agent` only changes lattice data;
`Scheduler` serialises runtime wake requests with firing under its lock and,
once the venue transaction commits, tells the application when the venue's
next event is due. It preserves the caller's account lifecycle guard inside
that same transaction. Code composing wake changes inside a larger venue
transaction uses `draft.setAgentThreadWakeTime(...)` and must tell the runtime
scheduler after the outer commit (for example via `rescheduleAgentWake`). No
runtime scheduler, job dispatch or other external effect belongs in a draft.

The agent editing cursor is the sole owner of the record's `ts` version stamp.
Domain methods retain event timestamps where they describe actual events, but
do not independently re-stamp the containing record. No-op edits retain their
version; whole-record replacement preserves the prior timestamp floor.

`venue.auth()` owns directory records, authenticator uniqueness/revocation and
their timestamps. Runtime `Auth` owns providers and admission policy; its writes
check the account in the transaction that writes. `venue.schedule()` owns
event records, handles, recurrence and schedule timestamps; runtime `Scheduler`
owns the schedule's lock, the updates that claim due events, job preparation
and dispatch. Both domain components rebind to
draft storage and have no engine or runtime-service reference. Venue operations
coordinate changes across these children without constructing their records.

A venue is one atomically updated running lattice application instance.
`VenueState.fork()` creates an independent snapshot. Its `sync()` reconciles
one-sided edits and reports a conflict if both sides changed. A mounted copy
that detects a second writer publishes its own version and stops the venue.
Failover must fence the previous writer. Timestamps cannot elect a leader.
Live concurrent work uses atomic updates and retrying transactions. Interior
components share the venue's publication boundary. Incoming venue merges
preserve remote stamps and local edits pass through `StampedCursor`.

A path into a workspace resolves to an `Entry`, whose operations change it;
operations such as `covia:write` handle request routing and authority checks,
and create missing levels in the same transaction as the change. Raw cursor access
remains an internal integration primitive, not an authorised public endpoint.
Bootstrap catalog changes use `Workspace.transact` over the narrow
venue-owned workspace. The materialiser is ordinary code operating on that draft,
with no component/storage/rebinding wrapper of its own. DLFS writes normally
edit the live owner's registry. In an application transaction,
`DLFSRegion.draftDrives` collects unsigned edits for each owner. Its wrapper
signs the changed registry into the private root before the atomic commit.
Large uploads save completed blob branches incrementally through
`host::persist`. These saves alone publish no file and retain no root.
Publication belongs to the host's sync worker or an explicit flush.

## Layers

| Layer | Does | Does not |
|---|---|---|
| Transport: HTTP routes, MCP, A2A, DLFS WebDAV | Turns a request into a call with a `RequestContext` | Hold domain state |
| Dispatch: `JobManager`, `Engine` | Settles identity and capabilities, and runs the job | Write an adapter's state |
| Adapters | Domain logic: take the context, metadata and input, call named operations on components, return a result | Write through raw cursors, or arrange their own persistence |
| Components: `VenueState`, `User`, `Agent`, `Workspace` and others | Own a part of the state and the operations that change it | Publish or save |
| `CoviaApplication` on its `LatticeHost` | Signs, publishes and saves | Change a venue's state |
| Store | Keeps the published root | |

A change is persisted wherever it came from, a route, the agent run loop, a
scheduled wake or a callback, because the host's workers publish the state
itself rather than the requests that changed it. A new route or source of
changes needs no persistence code.

## The venue's working copy and transactions

`engine.lattice` is the application root cursor and `engine.venueState` is the
application's one working copy of the venue. A successful component mutation
updates the copy at once and signs nothing. Signing, publication and
durability are separate operations:

| Call | Meaning |
|---|---|
| component mutation | atomically updates the venue's working copy |
| `application.sync()` | signs each venue's copy into its record, then publishes Covia's regions |
| `application.host().sync()` | publishes the hosted root through the host policy |
| `application.publish()` | runs both of the above, then persists each copy through the host, so it holds what is saved softly |
| `application.host().flush()` | invokes the store's physical durability barrier |
| `application.transact(work)` | commits changes to mounted venues and DLFS drives in one update of the hosted root |

`CoviaApplication.transact` and `execute` change the whole application in one
transaction: the callback works on a `CoviaApplication.Draft` of the hosted
root, reaching each mounted venue's state and any owner's DLFS drives, and the
commit installs all of it in one update, so a save holds all of it or none.
The callback runs once, under the root's claim, while every other write to the
application waits. The application first claims each venue's working copy in
mount order and reconciles its pending edits into the record. The draft signs
each changed venue once before committing the root. While still claimed, all
copies adopt their committed records in memory. Neither reconciliation writes
to the store. If a later publication fails, the commit remains visible in
every copy and the caller can retry publication without rerunning the work.

A callback that starts another transaction is refused. One that changes
a copy or a DLFS drive other than through the draft fails with nothing from
the draft applied, and the change it made outside the draft stays.
`Engine.transact` is the same transaction for one user at one venue, claiming
only that venue ([EMBEDDING.md](EMBEDDING.md#user-data)). A commit is in
memory, as any other change is: the host's next sync saves it and `flush()`
makes it durable.

Local mutations do not compete through the LWW merge. The atomic update order
of the copy decides the current value, including writes sharing a millisecond
stamp. The wall-clock timestamp is only evidence for external snapshot
reconciliation; it is not a logical local sequence number.

Request lifetime, how often state is saved, and batching signatures are not
reasons for a transaction: use one when several writes must become visible
together, over the narrowest component that holds them.

## Publication and durability

**In the background.** The host's workers publish the application, signing a
venue's record when it changed, and force the store to disk. An edit is visible
at once; its signed record and publication wait at most one sync interval, and
physical durability at most one flush interval. An unchanged venue signs
nothing.

**At the end of a request.** Covia's native protocol routes, and embedder
routes whose role carries `VenueRouteFeature.LATTICE_SYNC`, call
`engine.syncState()` after handling, so a request's changes are signed and
published without waiting for the next sync; `DLFSAdapter` does the same once
it has generated a user's DLFS key. This only makes publication sooner: a
change is committed once it is in the copy.

**On demand.** `engine.flush()` publishes the application and then forces the
store to disk before it returns. Most changes do not need it. Call it where
Covia promises durability to someone outside: before acknowledging an accepted
job, a webhook or a login, and before an external effect that must not be
repeated after a crash.

**On close.** `Engine.close()` ends its jobs, releases its adapters and modules
and stops its timers, so that nothing writes any more, and then flushes. The
node, the host and the store close after it, in that order. `NodeServer.close()`
saves nothing; `LatticeHost.close()` makes a final checkpoint. Whoever opened
the host closes it: a standalone `VenueServer` closes its own, and an engine on
an embedder's host leaves that host open, so its final flush is its last save.

On JVM shutdown, a venue on an Etch store that outlives the process runs its
full `VenueServer.close()` from a hook at `Shutdown.SERVICE`, before Convex
closes its servers and Etch files; `MainVenue` registers the same for each
venue. The close runs once: a caller that finds it under way waits for it,
the hook included, so the store stays open until the final save
([EMBEDDING.md](EMBEDDING.md), "JVM shutdown").

**Reclaiming space.** Etch never reclaims space on its own. A store is collected
at boot, before anything refers to it
([`etch.gc.onStart`](CONFIG.md#garbage-collection-at-startup-etchgconstart)):
`StartupCollection` exports the root to a new file, checks it and renames it
over the store, since Etch v3 refuses the target of Convex's online cycle after
a crash (covia#614). It is also collected while the venue runs
([`v/ops/venue/gc`](CONFIG.md#store-garbage-collection-online)), where the old
`EtchStore` handle stays a working view after cutover, so no live reference is
rebound.

## Testing

Persistence keeps the venue's whole state, so it is tested once, for the
whole state, not once per feature or write path:

- `VenuePersistenceTest` fills one venue with every kind of state, closes it
  without an explicit flush, reopens the store and reads every cell back, then
  launches the venue again on the same key, configuration and held clock. The
  venue state must be exactly what it closed with: start-up on a held clock
  changes nothing. A second cycle appends to the reopened store. A new kind of
  state is added to this test.
- `EngineFlushTest` covers the barrier and close's final flush,
  `SoftKillPersistenceTest` a venue server's close, and
  `HardKillPersistenceTest` (durability suite) a halted process and a JVM exit.
- What a venue does at start with work pending (recovered jobs, waking
  agents, re-armed expiries) is recovery, tested with the behaviour it belongs to.
