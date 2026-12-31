# Venue Migration

Migration brings a venue's stored state to the schema of the running build.
The version fields are defined in
[PERSISTENCE.md](PERSISTENCE.md#venue-versions-and-migrations), adapter state
versions in [ADAPTERS.md](ADAPTERS.md#versioned-state-and-migration), and the
calls an embedder makes in [EMBEDDING.md](EMBEDDING.md).

## Requirements

- A build reads a store written by any older release and brings it to its own
  schema.
- Migration supports stores written by a release. A store a snapshot took
  to a version still receives a later change to that version's schema, as a
  new step (below), so an embedder that runs a snapshot can upgrade; nothing
  else of a snapshot's is supported. The QA venues, which CI deploys from
  `qa` ([AGENTS.md](../../AGENTS.md#branches-and-deploys)), are wiped and
  refreshed instead (#670, not built).
- A build refuses stored state newer than it supports, Covia's or an
  adapter's, and writes nothing.
- A failed migration leaves the store as it was. Start-up saves Covia's
  migration before an embedder's launch hook runs, so a launch that fails in
  the hook, or in the steps of an adapter registered there, leaves a store that
  is already upgraded.
- Migrating state that is already current writes nothing.
- Migration only goes forward. An older build cannot read upgraded state, so
  going back needs a copy of the store, with its keys, from before the upgrade.
- Migration can run at any time: at start-up, on a store before launch, or on
  a running venue. The stored versions can be read without writing.
- One call converts every older shape, and a read-only check reports any that
  remain (#624, not built). Until then, a shape that converts on use can stay
  in a store indefinitely, and the code that reads it cannot be removed.

## Ownership

Each part of the schema has one owner, which defines its migrations.

- **Covia** owns the venue value and each user's jobs, agents, sessions and
  secrets.
- **Each adapter** owns its state at `:adapters/<name>` and any older paths it
  wrote. Its versioned steps, whether it is built in, a module or an
  embedder's, are its `AAdapter.stateSteps()`.
- **An embedder** migrates any other data of its own after Covia's migration
  returns. Covia does not change it.

## Design

- **Versions.** The venue value's `:version`, against
  `VenueState.CURRENT_VERSION`, covers Covia's schema. Each adapter's version
  is recorded in `:adapter-versions`, against its `stateVersion()`. A user
  export carries its own version, `UserExports.VERSION`.
- **Migrations are pure functions.** Each takes one part of the state to a
  newer shape, with no I/O and no clock; anything else it needs, such as the
  venue's keys, is passed in. A part already current comes back as the same
  cell. An unrecognised shape is refused with a reason.
- **Steps are never changed once run.** A step is a `MigrationStep`
  (`covia.venue.migration`). Covia's are listed in order in
  `VenueMigrations.steps(keys)` and an adapter's in its `stateSteps()`; step `i`
  takes version `i` to `i + 1`, so a version is the number of steps. A step is
  made of a release's changes, each a part with its own tests, applied in
  order (`MigrationStep.of`). A change before the release adds a part to the
  last step while no store has run it; once a snapshot store may have, the
  change starts a new step, so a release can move a schema more than one
  version. A part leaves a record already in its new shape as it is. A
  released step never changes, except to accept a shape a release wrote that it
  refused: no store has run the step on it. `VenueState` only runs them.
- **A full scan is a versioned step.** Converting every stored record of a
  kind visits the whole store, so it happens once, in a venue or adapter step,
  never on a routine start-up. Readers keep no fallback for a shape a step has
  converted.
- **Start-up is one transaction.** `VenueState.initialise(did, keys, adapters)` runs
  the venue's steps, then those of the built-in and configured module
  adapters, before any other write. A refusal or a failing step discards the
  whole transaction. An adapter registered later migrates in its own
  transaction as it registers (`VenueState.migrateAdapter`). Once a migration
  commits, the engine logs at INFO each version it moved an existing store
  from and to, the venue's and each adapter's; a new store logs none.
- **Migration is also a call.** `Engine.migrate()` migrates the venue and
  every installed adapter. `VenueState.migrate(keys, adapters)` does the same on a
  store before launch. `VenueState.peekVersions` reads the stored versions
  without writing.
- **Some shapes convert on use.** A venue version may read an older shape and
  convert it when the part is next used, instead of at start-up. The reader
  normalises it, so code beyond the reader sees only the current shape. A
  build that stops reading such a shape first converts every part still in it.
- **Import migrates.** `user:import` applies the venue steps' conversions of a
  user's records to an export older than `UserExports.VERSION` (version 2
  names callers and owners as step 1 → 2 does, version 3 stores ids as
  Blobs as step 2 → 3 does) and re-encrypts secrets under
  the current key; other shapes convert on use. It leaves out the export's
  jobs, which the account it fills has not made, and refuses an export newer
  than `UserExports.VERSION`.

Open questions for #624:

- Whether the check finds older shapes by scanning, or from a record kept as
  they change, and so whether versions are also recorded for each user.
- How long an older shape stays readable once it can be converted on request.

## Migrations in this build

The venue is at version 5.

### Venue steps

A step's parts apply in the order listed.

| Step | Change | Code |
|------|--------|------|
| 0 → 1 | `w/user-deletions` in the venue user's workspace moves to the `:user-deletions` region | `UserDeletionsRegion` |
| 1 → 2 | A job record holds only its current state: the `prev` chain of earlier states that a venue before 0.10.0 wrote goes from every job of every account, without walking the chain | `CurrentJobRecords` |
| 1 → 2 | Records of calls name `caller` and `owner` (COG-8): a job's `actor` becomes its `caller` and its old `caller` its `owner`; a scheduled event's `actor` (else `owner`) becomes its `caller` and `by` goes; a HITL request's `from` and `requesterUser` become `caller` and `owner`; an agent output snapshot's `user` becomes `owner` and its `caps` copy goes. A HITL request or snapshot naming only its caller takes its owner's namespace when the caller is an existing agent of this venue, else its own | `CallerAndOwner` |
| 1 → 2 | Each unfinished job of a live account gets an entry in `:jobs` naming its owner. Proofs its record kept move to the entry's caller context. A remote job's connection, kept encrypted in the venue's `remote-job-<id>` secret that `delegation.authRef` named, moves to the entry's adapter data without any sign-in credential (only the mode of a caller-signed hop), and its pinned definition gives the entry's output rules; `authRef` and every `remote-job-*` secret go. An external agent's job moves `agentOwner`, `agentInteraction` and `agentBackendJob` to the entry's adapter data. A pending agent `outputPath` write's context moves from the worker's task (`outputContext`) to the request job's entry, and the task keeps neither `outputContext` nor `outputPath`. Any other job's entry has no output rules: a step cannot resolve an operation. Built with the venue's secret keys | `JobEntries` |
| 1 → 2 | A remote job's record keeps only what its caller can follow: every record's `delegation` keeps its `remoteId` and `remoteStatus`, and goes when it holds neither. An unfinished job's `protocol`, `target` and `ownsRemote` are copied into its entry's adapter data; anything else, observation health among it, is left behind | `DelegationEntries` |
| 2 → 3 | Job, task and session ids an agent's records hold as hex text become Blobs: a task's, a cycle claim's, an outbound wait's and a resolved task's session; an outbound wait's task; in the timeline, each entry's session, the jobs of its tasks, pending jobs and messages, and its `taskResults`, which become an index by task; in each session, the jobs its queued envelopes, turns and compacted segments name. A message envelope drops the session and task it repeated. In each job record, a mirror's `mirrorOf` and the `sessionId` of a job the agent adapter ran; a finished job's `output` is what its caller was given and stays as it was. A HITL inbox's requests become an index keyed by job id, from a map keyed by its hex, each request naming its `id` and `sessionId` as Blobs; so do the `sessionId` a request keeps in its job's entry in `:jobs` and the `id` a scheduled expiry (`v/ops/hitl/expire`) is given. What the model was shown, and an id another system gave (another adapter's `sessionId`), are left as written. An empty text id, a session id venues before 0.12.0 accepted, becomes the empty Blob; one that is not hex is refused | `BlobIds` |
| 3 → 4 | A record of a call names one `caller` and no `owner`: a job, mirror and HITL request leave out a caller that is the account keeping it, and a scheduled event, kept venue-wide, names its caller alone. A record that named an `owner` beside a caller that is not one of the owner's agents is work an `admin/sudo` delegate left before `admin/sudo` acted as the user: an unfinished job fails with `OneCaller.DELEGATE_WORK_ENDED`, its `:jobs` entry and any agent's task row for it go, an open HITL request is cancelled in the inbox that keeps it, and a scheduled event goes with its `byActor` entry; finished records keep naming the delegate. An imported export converts as the account it lands in | `OneCaller` |
| 3 → 4 | Work the venue carries on keeps one state, its frame whole and the grants presented ([JOBS.md](JOBS.md#a-jobs-state)). An unfinished job's `:jobs` context becomes its state, whose frame's authority is the job's caller, with the proofs and execution scopes the context kept; a job whose adapter kept no context keeps none, so it is not carried on as its caller. A scheduled event's `proofs` and `authority` become its `context`, whose frame's authority is its caller. An access token or callable the older `authority` names stays on the state as `token` or `callable`, a callable's frame naming its caller. A controller kept there as an agent's work's authority is not carried, nor a token on it: the work acts as its recorded caller. Runs after `OneCaller` | `JobStates` |
| 4 → 5 | A job's record holds what its caller is told. What was kept there only to recover the job, and the scratch its work wrote through `t/`, are in its entry ([JOBS.md](JOBS.md#the-venues-job-entries)). Every job record loses `mirrorOf`, `remoteAgent` and `temp`, and a Claude Code job's record its `project` and `kind`; so do the copies of its children's records that an orchestration's record shows as `steps`. An unfinished job's entry takes them: a mirror's entry names its call as `mirrorOf`, the entry's adapter data takes `remoteAgent` and, for a Claude Code session, its `kind` and `project`, and the entry keeps `temp` as its `scratch`. A finished job has no entry, so its scratch is not kept: scratch ends with its job ([JOBS.md](JOBS.md#scratch)). The `session` a Claude Code job continues stays on its record | `RecoveryData` |

### Adapter steps

| Adapter | Step | Change | Code |
|---------|------|--------|------|
| `social` | 0 → 1 | Keeps the earlier rooms and local policies together under private `legacy`. New [rooms](adapters/SOCIAL.md#upgrading-an-existing-venue) use signed event IDs and start empty. | `SocialAdapter.ArchiveLegacyRooms` |
| `test` | 0 → 1 | None: version 1 has version 0's shape | `TestAdapter.STATE_STEPS` |
| `test` | 1 → 2, 2 → 3 | Synthetic, for tests: each appends the version it reaches to `migrations` | `TestAdapter.LogStep` |
| `telegram`, `discord`, `whatsapp`, `slack` | 0 → 1 | A bot one of its user's agents created names that agent `caller`, not `principal` | `BotCaller` |
| `telegram`, `discord`, `whatsapp`, `slack` | 1 → 2 | Session and job ids held as hex text become Blobs: the session each conversation continues, under `sessions` at any depth, and a delivery receipt's `sessionId` and `jobId`, under `inbox`. A session mapping that is not an id names no session and goes, so the conversation starts a new one: a Telegram bot's were copied from its owner's `w/telegram/sessions`, which held whatever the owner wrote. A receipt's empty id becomes the empty Blob; one that is not hex is refused | `BlobSessionIds` |

### Shapes converted on use

| Older shape | Owner | Converted | Code |
|-------------|-------|-----------|------|
| Adapter state at `w/adapters/<name>` → `:adapters/<name>` | Covia | Before a versioned adapter's steps; otherwise when the adapter's state is first read | `VenueState.moveLegacyAdapterState` |
| Agent frame with `conversation` or `items` → `history` | Covia | When a session cycle begins | `GoalTreeContext.migrateFrames` |
| Session `loads` → the root frame's `loads` | Covia | When a session cycle begins | `Session.migrateLegacySessionLoads` |
| Secret at key version 1 | Covia | Read with the version 1 key; re-encrypted under the current key on its next write | `SecretStore` |
| Public agent with `a2a.caps` | Covia | Read as `accepts: "anyone"`; the stored config is unchanged | `Admission.policy` |
| OAuth grant as a user secret `oauth/<provider>` → `:adapters/oauth` connection | OAuth adapter | On the user's next use of their connections | `OAuthAdapter.moveLegacyGrants` |
| Telegram session mapping at `w/telegram/sessions/<bot>/<chat>`, in hex | Telegram adapter | When the chat's mapping is first read, as a Blob | `ConversationSessions`, `BotRunner.legacySession` |
| Telegram bot registry at `w/telegram/bots` | Telegram adapter | At adapter start, for each bot with no current binding | `TelegramAdapter.rearmLegacyBots` |

## Testing

- **Migration functions.** Tests build the older state in code: a current part
  comes back as the same cell, an older part converts and converting it again
  changes nothing, and an unrecognised shape is refused. A module tests its own
  shapes, as `TelegramMigrationTest` does.
- **End to end.** `VenueMigrationEndToEndTest` builds a venue at version 0
  holding every shape above that Covia and the bundled adapters convert, which
  leaves out the one read as it is (a public agent's `a2a.caps`) and the
  messaging adapters' shapes. Each
  versioned bundled adapter starts at its oldest state. The test migrates the
  venue in process. A new venue step or older shape is seeded there; raising
  `CURRENT_VERSION` fails the test until the new step's shapes are. It also
  seeds agents configured as releases configured them
  (`src/test/resources/migrations/released-agents.json`, which says what each
  may do): the upgrade leaves their records as they were and each acts as
  configured (`ReleasedAgents`). A form of configuration an upgrade must keep
  working is added there.
- **Release-line fixtures.** Each release line (0.9, 0.10, …) has one store,
  written by a published jar of that line and never regenerated
  ([README](../src/test/resources/migrations/README.md)). The failsafe
  integration tests `VenueUpgradeIT` and `VenueStoreMigrationIT` open them.
- **Unfinished work.** Stores some releases closed in the middle of their work,
  most of them encrypted, are beside those. `VenueUnfinishedWorkIT` opens them
  and follows each piece of work to its end.

## Out of scope

- The Etch store format, which does not change.
- DLFS node shapes, which are Convex's schema; Convex 0.8.18 reads both forms.
- Backups: whoever runs the venue makes them.
