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
transaction cannot commit into a deleted or recreated account. A changed venue
transaction signs its completed value on commit; a signing failure leaves live
state unchanged. Committing does not publish the host or flush the store.

Adapter components live directly at `:adapters/<name>` within that same venue
value. They have no user-workspace envelope and no independent publication
boundary. Each adapter owns its schema. A user-owned worker receives an
account-generation-guarded view; its transactions cannot commit after account
deletion or recreation. Legacy venue-workspace state moves lazily and atomically
on access, with conflicts reported rather than merged. User cleanup tracking
belongs to the framework's `:user-deletions` region. See [ADAPTERS.md](ADAPTERS.md).

Login provisioning commits the account and login directory row in one venue
transaction. Agent wake changes likewise commit the thread's intent, schedule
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
`VenueState.fork()` creates an independent snapshot. Its `sync()` uses whole-venue
LWW selection for backup, replication and failover. It cannot combine arbitrary
forked executions: application invariants and external effects cannot generally
be merged. Failover must fence the previous writer; timestamps do not provide
leader election. Live concurrent work uses atomic updates and retrying transactions. Interior components expose transactions,
not independent fork/publication policies. Incoming venue merges preserve remote
stamps; local edits pass through `StampedCursor`.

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

The design history below describes the earlier 0.8.17 implementation and deferred
ideas. Its `RootComponent`, cursor callbacks and implicit parent-policy APIs are
superseded by the contract above; they are not APIs available on this branch.

## Design history (Convex 0.8.17)


**Status:** Draft v5 — hosted component model implemented; remaining migration
phases are tracked below.
**Owner:** venue team
**Replaces:** the implicit `app.after("/api/*", ctx -> engine.syncState())` model in `VenueServer.java`.

**Reference docs (upstream):**
- `convex/convex-peer/docs/PERSISTENCE.md` — NodeServer/propagator design, sync flow, the explicit "scheduled sweep + safety net" pattern this draft implements (lines 251-258), and the known open upstream gap around synchronous commit (lines 652-690).
- `convex/convex-core/docs/LATTICE_CURSOR_DESIGN.md` — cursor hierarchy and the fork semantics used by bounded component transactions.
- `convex/convex-core/docs/LATTICE_APPLICATIONS.md` — `RootComponent`,
  `ALatticeApplication`, component-parent policy, publication and durability.

---

## 1. Context

The current model triggers persistence with one line in `VenueServer.java:386`:

```java
app.after("/api/*", ctx -> engine.syncState());
```

This has structural problems on at least three axes:

1. **API layer knows about engine internals.** HTTP routes call into `engine.syncState()`. Pure transport layers should not.
2. **Per-route opt-in.** Any new endpoint (`/mcp`, `/a2a`, `/dlfs/*`, `/auth/*`, future) silently bypasses persistence until someone remembers to add an `after` hook.
3. **Non-HTTP mutations are not covered.** The agent run loop's `mergeRunResult`, `JobManager.persistJobRecord`, scheduled wakes, federated grid sub-jobs, and `Auth.putUser` all mutate lattice state outside an HTTP request and rely on the next request to flush.
(`LatticePropagator.persistInterval` is **not** a relevant bound here, despite the name. Cross-check below; it's a boolean enable flag, not a time throttle, so it doesn't add any latency.)

**The persistence pipeline already exists.** `NodeServer` + `LatticePropagator` is a fully-formed lattice persistence layer:

- `NodeServer.onSync` (`NodeServer.java:138-143`) installed at construction iterates registered propagators and calls `triggerBroadcast(value)` whenever `cursor.sync()` runs.
- `LatticePropagator` owns a background drain thread, a coalescing `LatestUpdateQueue`, and the `Cells.announce` → `EtchStore.setRootData` write path (`LatticePropagator.java:107-148, 383-472`).
- `NodeServer.close()` registers a JVM shutdown hook (`NodeServer.java:230`) and runs `triggerAndClose` (L807-831) for graceful drain.
- `EtchStore.flush()` and `EtchStore.close()` are available for explicit fsync.

**This document does not invent a new persistence layer. It wires up the one that already exists.**

---

## 2. Goals and non-goals

**Goals**

- Adapters never touch persistence and never touch cursors directly.
- Lattice components own all mutation semantics and are the only path to writes.
- All mutations are durable on a bounded schedule regardless of trigger source (HTTP route, virtual thread, callback, scheduler).
- API layer is pure transport — no engine internals.
- Adding a new endpoint or a new mutation source requires zero new persistence wiring.
- **Explicit barriers (`engine.flush()`, `engine.close()`) are rock-solid.** Background propagation latency is secondary.

**Non-goals**

- Per-mutation `fsync` for arbitrary writes. Critical writes use explicit barriers; not the default.
- Cross-venue replication beyond what `LatticePropagator` already provides.
- Backwards compatibility with the existing `app.after("/api/*", …)` hook — it's deleted.
- Inventing a new `PersistenceCoordinator` class or a new propagator. The existing `LatticePropagator` already does this work; we just need to feed it consistently.
- A new public API on `convex-core`. This design works entirely with the existing `cursor.sync()` primitive plus the host's sync and flush workers.

---

## 3. Four-layer contract

```
┌─────────────────────────────────────────────────────────────┐
│  Transport: HTTP routes (Javalin), MCP JSON-RPC, A2A, DLFS  │  pure I/O
│             WebDAV, OAuth callbacks, future protocols       │  no engine knowledge
└──────────────────────────┬──────────────────────────────────┘
                           │ dispatches to
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  Operation dispatch: LocalVenue / JobManager.invokeOperation│  identity, caps,
│                      Engine.invoke                          │  job lifecycle
└──────────────────────────┬──────────────────────────────────┘
                           │ calls
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  Adapters (CoviaAdapter, AgentAdapter, DLFSAdapter, …)      │  domain logic;
│  Receive RequestContext + meta + input; call component      │  no cursor access
│  methods; return result. Never touch cursors. Never sync.   │  no sync calls
└──────────────────────────┬──────────────────────────────────┘
                           │ calls named methods on
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  Lattice components (Agent, UserWorkspace, AssetStore, │  encapsulate
│  SecretStore, Users, User, VenueState, …)                   │  cursor.updateAndGet
│  Each owns a cursor + a vocabulary of named mutations.      │  via update() helper
│  May fork internally for transactional multi-write atomicity│  (component's own concern)
└──────────────────────────┬──────────────────────────────────┘
                           │ cursor.set / updateAndGet
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  Cursor layer — connected Engine state                      │  atomic root
│  Successful component writes update the authoritative root. │  updates
│  Explicit forks exist only for bounded transactions.        │
└──────────────────────────┬──────────────────────────────────┘
                           │ host workers + on-demand barriers
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  Publication and durability (no new class)                  │  • workers belong
│  • Host workers publish and flush on their intervals        │    to the host
│  • engine.flush(): synchronous, blocks until disk           │  • flush is synchronous
│  • engine.close(): final flush, then nodeServer.close()     │  • close ordered
└──────────────────────────┬──────────────────────────────────┘
                           │ application.sync() → NodeServer.onSync
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  NodeServer + LatticePropagator (existing convex-peer)      │  unchanged.
│  Coalescing queue, Cells.announce, setRootData, broadcast.  │  Just needs
│  Shutdown hook + triggerAndClose.                           │  persistInterval
│                                                             │  config.
└──────────────────────────┬──────────────────────────────────┘
                           │
                           ▼
┌─────────────────────────────────────────────────────────────┐
│  EtchStore (Convex)                                         │  persistent
└─────────────────────────────────────────────────────────────┘
```

**Principle**: components update connected state and don't care about persistence. Engine publishes the root on a timer. Adapters that need an immediate durability barrier call `engine.flush()`. A component uses a fork only when a bounded multi-write transaction requires one.

---

## 4. Lattice components

### 4.1 Inventory

**Hosted component tree:**

| Component | File | What it owns |
|---|---|---|
| `CoviaApplication` | `venue/.../CoviaApplication.java` | complete hosted root; publication and store policy |
| `VenueState` | `venue/.../VenueState.java` | connected venue subtree; bounded transaction fork factory |
| `Users` / `User` | `venue/.../Users.java`, `User.java` | per-DID lattice subtrees, child component factories |
| `Agent` | `venue/.../Agent.java` | one agent's record (gold standard for the pattern) |
| `AssetStore` | `venue/.../AssetStore.java` | content-addressed asset index |
| `SecretStore` | `venue/.../SecretStore.java` | encrypted secrets |
| `ManagedUsers` | `venue/.../ManagedUsers.java` | the users whose name and sign-in keys the venue manages (`:users`), by account id; `Users` holds every account by DID |
| `ContentStore` | `venue/.../ContentStore.java` | the venue's content by SHA-256 (`:storage`); refuses content that does not match its hash |

**New components introduced by this design (Phase 4 — deferred):**

| Component | Replaces | Mutations |
|---|---|---|
| `UserDLFS` (returned by `User.dlfs()`) | `DLFSAdapter` direct `driveCursor.set(null)` and ad-hoc cursor navigation | `createDrive`, `deleteDrive`, `listDrives`; file ops delegate to `DLFSLocal` |

The `t/` namespace needs no component of its own: it resolves to the scratch
in the venue's entry for the job (`JobIndex.scratch`), a `Workspace` like any
other, so it takes the same deep read/write as every other namespace.

### 4.2 Component contract

Every lattice component:

1. **Extends `ALatticeComponent<V>`** (existing base class, owns a cursor).
2. **Is constructed with its containing component** using
   `super(parent, cursor)`. Child factories pass `this`; a fork keeps the same
   component parent while its cursor continues to sync to the cursor it forked.
3. **Has a private `update(UnaryOperator<V>)` helper** that wraps `cursor.updateAndGet`. All mutations go through it. Reference: `Agent.update`.
4. **Exposes named, intent-revealing mutation methods.** No `set(path, value)` escape hatch.
5. **Never calls `engine.syncState()` or any persistence API.** Engine handles persistence at a higher level.
6. **May expose CAS / atomic helpers** for concurrent access.
7. **May fork its own cursor for transactional multi-write atomicity** when a single mutation needs several lattice writes that must succeed-or-roll-back together. The component then syncs the fork on success. **Discard on failure is implicit** — there is no explicit `fork.discard()` or `Closeable` API; dropping the fork reference and letting GC reclaim it is the rollback mechanism. This is a component-internal correctness tool, not a persistence mechanism.

### 4.3 Adapter contract

Every adapter:

1. **Receives** `RequestContext`, resolved metadata, input.
2. **Resolves the calling user** via `engine.getVenueState().users().user(ctx.getUserDID())`.
3. **Calls component methods only.** No `cursor.set`, no `cursor.updateAndGet`, no `cursor.path(…).set(…)`, no `engine.syncState()`.
4. **Returns a result.** That's it.

Compliance audit:

| Adapter | Status | Notes |
|---|---|---|
| `AgentAdapter` | ✅ compliant | Reference implementation. |
| `AssetAdapter` | ✅ compliant | Goes through `user.assets().store(…)`. |
| `SecretAdapter` | ✅ compliant | Goes through `user.secrets().store(…)`. |
| `UCANAdapter` | ✅ compliant | No lattice writes. |
| `VaultAdapter` | ✅ compliant | Pure delegation to DLFS adapter. |
| `CoviaAdapter` (write/delete/append) | ❌ direct cursor writes — refactor in Phase 4 | |
| `DLFSAdapter` (handleDeleteDrive, ensureUserKeyPair) | ❌ direct cursor write + explicit `engine.syncState()` — refactor in Phase 4 | |

---

## 5. Persistence — host workers + on-demand barriers

**No new class.** The host's workers publish and flush in the background; the
barrier and the close ordering are in `Engine`. No convex-core change.

### 5.0 The venue's working copy; forks are transactions

`engine.lattice` is the application root cursor and `engine.venueState` is the
application's one working copy of the venue:

```java
this.venueState = application.venue(getAccountKey());
venueState.initialise(getDIDString(), SecretStore.keys(getKeyPair()));
```

A successful component mutation updates the copy at once and signs nothing.
Signing, publication and durability are separate operations:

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
application waits. Each venue's working copy is claimed first, in mount order,
and synced, so the draft starts from everything the copy holds; the venue's
change is made on a draft of its record, which signs once as the transaction
commits; after the commit the copy syncs again while still claimed and takes
the new record, so it remains its record's only writer (GRID_LATTICE_DESIGN.md
A.4). A callback that starts another transaction is refused. One that changes
a copy or a DLFS drive other than through the draft fails with nothing from
the draft applied, and the change it made outside the draft stays.
`Engine.transact` is the same transaction for one user at one venue, claiming
only that venue ([EMBEDDING.md](EMBEDDING.md#user-data)). A commit is in
memory, as any other
change is: the host's next sync saves it and `flush()` makes it durable.

Local mutations do not compete through the LWW merge. The atomic update order
of the copy decides the current value, including writes sharing a millisecond
stamp. The wall-clock timestamp is only evidence for external snapshot
reconciliation; it is not a logical local sequence number.

`Engine.syncState()` runs `application.publish()`. It is a publication hint, not a state commit: a mutation is committed once it is in
the copy.

`VenueState.fork()` remains available for an explicit bounded transaction, but
the narrowest component fork is preferred. A component performs all transaction
writes against the fork, commits on success, and drops the fork on failure.
How it commits depends on where the fork sits: `sync()` merges only at a level
whose lattice defines a merge, and below the venue's whole-value LWW node the
JSON regions define none. A narrow fork there is a staging and validation copy;
the component commits by replaying its staged writes in one atomic
`updateAndGet` on the venue's working copy, which preserves concurrent unrelated
writes. The bootstrap materializer demonstrates this for the venue-owned
`w/global` workspace, so catalog writes become visible together without
copying unrelated venue state. Request lifetime, persistence cadence, and
signature batching alone are not transaction boundaries.

### 5.1 Background publication

The host's workers publish the application, signing the venue's record when it
changed, and force the store to disk, bounding the unclean-shutdown loss window
independently of the source of a mutation. Whoever opens the host starts them
and sets their intervals (see *Snapshot implementation contract*).

**Cost when idle**: one publication hint per sync interval plus one durability
barrier per flush interval. An unchanged venue does not sign, and no venue state
is copied or merged.

**Latency bounds**: an edit is visible in the venue's copy at once; the signed
record and host publication wait at most one sync interval, and physical
durability at most one flush interval unless the caller requests an explicit
`flush()`.

### 5.2 Synchronous barrier — `engine.flush()`

For mutations that need to be durable before continuing (job completion, audit records, secret rotation, agent TERMINATED, OAuth login), there's an opt-in barrier:

```java
// in covia.venue.Engine

/**
 * Publishes the complete hosted root, then asks the host store for its
 * physical durability barrier.
 *
 * Use sparingly — most writes don't need this. Default eventual durability
 * via the host's workers is fine for in-flight job state, conversation
 * history, etc.
 */
public void flush() {
    publishApplicationRoot();      // sign the venue, publish the application and host
    application.host().flush();    // store durability barrier
}
```

Adapters call `engine.flush()` after the rare mutation that needs strong durability. Default mutations don't call it — they get the workers' eventual path.

### 5.3 Engine.close ordering

`Engine.close()` must run a final synchronous flush **before**
`nodeServer.close()` so publication and durability complete while the host is
still available:

```java
public void close() {
    flush();                // final publication + durability barrier
    nodeServer.close();     // saves nothing
    host.close();           // owner only: final checkpoint
    store.close();
}
```

There is no separate venue-state drain: the final flush signs the venue's
copy and publishes it. Since Convex 0.8.18, `NodeServer.close()` neither
publishes nor flushes. Whoever opened the host closes it: a standalone
`VenueServer` closes its host after the node, and `LatticeHost.close()` makes
the final checkpoint before the store closes. An Engine running on an
embedder's host never closes it; its final flush is its last save.

On JVM shutdown, a venue on an Etch store that outlives the process runs its
full `VenueServer.close()` from a hook at `Shutdown.SERVICE`, before Convex
closes its servers and Etch files; `MainVenue` registers the same for each
venue. The close runs once: a caller that finds it under way waits for it,
the hook included, so the store stays open until the final save
([EMBEDDING.md](EMBEDDING.md), "JVM shutdown").

### 5.4 Request-boundary publication

Covia's native protocol routes, and embedder routes whose role carries
`VenueRouteFeature.LATTICE_SYNC`, call `engine.syncState()` after handling, so
a request's changes are signed and published without waiting for the next sync;
`DLFSAdapter` does the same once it has generated a user's DLFS key. A venue
changed by such a request signs once when it ends. `engine.flush()` remains
the barrier for durability.

### 5.5 LatticePropagator.persistInterval — known upstream wart, no action

The convex-peer field `LatticePropagator.persistInterval` looks like a throttle but is actually a **boolean enable flag**. At `LatticePropagator.java:441-443`:

```java
if (persistInterval > 0) {
    store.setRootData(value);
}
```

There is no time comparison. Every `processValue` call (i.e. whenever the propagator's background thread dequeues a value from `triggerQueue`) calls `setRootData` if the flag is positive. The 30_000ms default is a misleading magic number — the field should be a boolean named `persistEnabled`. The setter (`setPersistInterval(long)` at L208-210) and config key (`NodeConfig.getPersistInterval()`) exist but `NodeServer.launch()` doesn't actually thread the value through (it only reads it as `>0` to disable when persistence is off).

**Implications for this design:**
- Lowering the value does nothing functionally — the rate at which `setRootData` is called equals the rate at which `cursor.sync()` triggers the propagator (minus `LatestUpdateQueue` coalescing).
- A 100 ms sync worker produces ≤ 10 `setRootData` calls/sec already, regardless of `persistInterval`.
- **No convex-peer change is needed for Phase 1.** The stock 30_000 default works correctly because the field is a no-op gate.

This is worth filing as a separate convex-peer cleanup issue (rename to `persistEnabled`, fix `NodeServer.launch()` to thread the config), but it's **not a Phase 1 blocker and not on this design's critical path**.

### 5.6 Why this works

| Problem from §1 | How this design fixes it |
|---|---|
| API layer knows about engine internals | The remaining role-selected hook is only a low-latency publication hint; state correctness and eventual publication do not depend on it. |
| Per-route opt-in | New endpoints don't need persistence wiring at all. The host's sync worker covers any cursor write. |
| Non-HTTP mutations | Same: any write to a tracked trunk is picked up by that worker regardless of who made it. |
| Long-lived fork made root state stale | Engine components use connected venue state; bounded transaction forks commit themselves. |
| `persistInterval = 30 000` | Non-issue — it's a boolean gate, not a throttle (see §5.5). Disk writes happen on every sync regardless. |

### 5.7 Future option — observable cursor

If we ever want **proportional cost** (zero work on idle venues, bounded latency on bursts) instead of the periodic sync, the migration path is to add a `NotifyingRootLatticeCursor` subclass to convex-core (NOT a method on `ALatticeCursor` itself). It would extend `RootLatticeCursor` and add an `onWrite(Runnable)` callback that fires after successful writes. Engine would construct its trunk cursors as `NotifyingRootLatticeCursor` instances and switch from the timer to the observer.

This keeps the lattice base classes untouched (no fast-path overhead for non-notifying users), confines the new behaviour to a specific cursor type, and makes the migration a swap of one class for another in `Engine` setup.

We don't need this today. Noting it so we know the door is open if periodic sync ever proves inadequate.

---

### 5.8 Store garbage collection

Etch never reclaims space on its own. `etch.gc.onStart` (CONFIG.md
"Persistence", covia#451) collects the store at boot, in
`VenueServer.createStore` before `NodeServer` launches — the only point where
no `RefSoft` is bound to the old file, which is what makes the cutover
trivially safe. It doesn't run Convex's online cycle, whose target Etch v3
refuses after a crash (covia#614): `StartupCollection` exports the root to a
new file, checks it, and renames it over the store. Online collection of a running venue (`v/ops/venue/gc`,
covia#452; `StoreControl` installed by `VenueServer`) instead relies on the
old `EtchStore` handle remaining a functional view after `completeGC()` —
the venue never rebinds a live ref, retains the successor only to close it
cleanly at shutdown, and allows one cycle per process; see
`convex-core/docs/ETCH_GC.md`.

## 6. Migration plan

Three phases (was four), each independently mergeable, each with tests.

### Phase 1: Background publication + close ordering + barrier API — complete

**Pure Covia-side change.** The current Convex host model supplies publication
through `RootComponent.sync()` and physical durability through
`RootComponent.flush()`.

- `CoviaApplication` runs on the root of the `LatticeHost` the `NodeServer` replicates.
- **Engine** owns the flush and close ordering; the host's workers publish in the background.
- `Engine.flush()` performs application sync → application flush.
- Focused tests cover the explicit barrier and close-time drain.
- The route-selected sync safety net still coexists with the workers.

### Phase 2: Delete the after-hook

- Remove `app.after("/api/*", …)` from `VenueServer`.
- Remove the explicit `engine.syncState()` from `DLFSAdapter.ensureUserKeyPair`.
- Tests: persistence test suite (REST, MCP, DLFS, agent run loop, OAuth callback) all pass under abrupt-kill scenarios.

### Phase 3: Adapter refactor (deferred — independent of persistence correctness)

- Add `UserWorkspace`, `UserDLFS`, `JobTemp` components.
- Refactor `CoviaAdapter.handleWrite/Delete/Append` to call `user.workspace().write(…)` etc.
- Refactor `DLFSAdapter` mutation paths to call `user.dlfs().…`.
- Tests: each new component has full unit tests; refactored adapters have integration tests.
- **Does not affect persistence correctness** — the host's sync worker covers any cursor write regardless of which adapter wrote it. Phase 3 ships when convenient.

Phases 1–2 are the **functional fix**. Phase 3 is the **structural cleanup**.

---

## 7. Testing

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

---

## 8. Decisions made

| Decision | Choice | Reason |
|---|---|---|
| Where notification originates | **Periodic sync by the host's worker, no notification at the cursor level** | Zero fast-path cost, no convex-core API change, equivalent SLA. |
| Future option for proportional cost | **`NotifyingRootLatticeCursor` subclass** if ever needed | Keeps lattice base classes clean. Migration is a class-swap in `Engine`. Not needed today. |
| New persistence class? | **No.** The host's workers, and a barrier on `Engine`. | NodeServer + LatticePropagator already exist. Don't reinvent. |
| `VenueServer` sync interval | **100 ms** | 10 sync calls/sec on idle venues, indistinguishable from zero. Worst-case latency on bursts ≤ 100 ms. |
| `persistInterval` (LatticePropagator) | **No change.** Stock 30 000 default is fine. | Cross-check showed it's a boolean gate, not a throttle — lowering it does nothing. See §5.5. |
| Synchronous durability | **Opt-in `engine.flush()`** | Most writes don't need fsync. Critical writes call `flush()` explicitly. |
| Engine `VenueState` model | **The application's one working copy.** | Edits sign nothing until publication, so an edit does not re-sign the whole venue record. |
| Component-internal forks | **Allowed for bounded transactional multi-write atomicity.** Component is responsible for its own sync. | Forks are appropriate when N writes must become visible together, not as a general request or persistence boundary. |
| `engine.syncState()` visibility | **Package-private.** Public API is `engine.flush()`. |

---

## 9. Resolved questions

All resolved through review:

1. **Trunk cursor enumeration.** ✅ Resolved: each mounted venue has one long-lived working copy, and `application.sync()` signs it into its record. Bounded transaction forks are committed by their owning component, not by the host's workers.

2. **`LatticePropagator.persistInterval` default for venues.** ✅ Resolved: no change. Cross-check found the field is a boolean gate, not a time throttle — lowering it does nothing functional. Filed as a separate convex-peer cleanup task (rename + actually thread NodeConfig through), not a Phase 1 dependency. See §5.5.

3. **Phase 3 (CoviaAdapter / DLFSAdapter refactor) timing.** ✅ Resolved: deferred. Persistence work first, adapter refactor as a separate later PR.

The hosted component and Phase 1 persistence foundations are implemented;
the remaining phases above are independent cleanup work.
