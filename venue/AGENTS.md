# Covia Venue - Development Guide

## Overview

The **venue** module is the core runtime server for Covia. A Venue is a node
in the Covia Grid that hosts and executes operations, manages assets and
agents, and participates in the federated network.

**Main Entry Point:** `covia.venue.MainVenue`
**Core Engine:** `covia.venue.Engine`
**Stack:** Java 25 (source targets 21), Maven, Convex Lattice, Javalin

## Project Structure

```
venue/
├── src/main/java/covia/
│   ├── venue/           # Core runtime
│   │   ├── Engine.java          # Core state: adapters, assets, content, identity
│   │   ├── JobManager.java      # Job lifecycle: submit, query, persist, recover
│   │   ├── VenueState.java      # Lattice state wrapper (assets, jobs, users, managed users)
│   │   ├── Users.java / User.java  # Per-user lattice state (jobs, agents, workspace, h/ inbox)
│   │   ├── AccessControl.java   # Job ownership enforcement
│   │   ├── Auth.java            # Auth config, public capability scope, login providers
│   │   ├── RequestContext.java  # Caller identity, proofs, capability scope
│   │   ├── api/                 # REST (CoviaAPI), MCP, A2A, UserAPI
│   │   ├── server/              # HTTP server, AuthMiddleware, SSE
│   │   └── storage/             # Content storage backends
│   ├── adapter/         # Adapter implementations (AAdapter base and the built-in adapters)
│   └── lattice/         # Lattice definitions (Covia.java), CapabilityChecker
├── src/main/resources/
│   ├── adapters/        # Operation asset definitions (JSON, per adapter)
│   ├── skills/          # Venue skill library (agent-loadable instruction+tool bundles)
│   └── agent-templates/ # Standard agent templates
└── docs/                # Module design docs (see Related Documentation)
```

## Key Abstractions

- **Asset** — immutable, content-addressed resource (CAD3 value hash).
  Operations, artifacts, or references.
- **Operation** — an Asset with an `operation` field; executed by an adapter,
  with JSON Schema input/output. See `docs/OPERATIONS.md`.
- **Job** — execution state for an invocation. No framework-level timeout;
  terminal states sticky; caller-side wait timeouts never mutate the job.
  Full implementation semantics: `docs/JOBS.md`; protocol: COG-8. Standard
  capability catalog: `docs/UCAN.md` section 3.2 (`job/read`, `job/manage`, `job/message`).
- **Adapter** — bridges operations to execution. Extends `AAdapter`; receives
  resolved metadata (never null) and a `RequestContext`; returns
  `CompletableFuture` (or overrides the job-aware `invoke` for direct job
  control — multi-turn, orchestration, HITL).
- **RequestContext** — caller DID, verified UCAN proofs, capability scope,
  execution scopes. `RequestContext.of` builds one; `Engine.context` decides
  what a principal may do now. `Engine.requireAuthority(ctx, resource, ability)` is the
  point-of-action enforcement primitive; `Engine.crossUserAllows` is the
  single cross-user gate (public-user parity + target-side admission
  `config.accepts` for talking to an agent, #447 + delegation proofs).
  **Two identities, never conflated**: `getAuthorityDID()` is *who acts*, the
  one principal a request acts as (attribution, delegation audience, granting
  authority); `getUserDID()` is *whose namespace*, that principal's account
  (bare paths, workspace, secrets, jobs, inbox). They differ only for
  an agent, `<ownerDID>:g:<agentId>`, whose account is its owner's; a delegate
  under `admin/sudo` acts as the user — see `docs/UCAN.md` §5.4.
- **Lattice** — CRDT-based persistent state. Structure defined in
  `covia.lattice.Covia`; design in `docs/GRID_LATTICE_DESIGN.md`.

**Job Lifecycle:**
```
PENDING -> STARTED -> COMPLETE | FAILED | CANCELLED | REJECTED   (terminal, sticky)
STARTED <-> PAUSED | INPUT_REQUIRED | AUTH_REQUIRED              (paused family)
```
Pause is `STARTED`-only and adapter opt-in; the paused family resumes to
`STARTED` via resume (PAUSED) or message delivery (INPUT_REQUIRED /
AUTH_REQUIRED).

## Adapter and API Reference

The full built-in and module adapter tables, REST API endpoints (`/api/v1/*`,
`/mcp`), and A2A surface semantics live in **[`docs/REFERENCE.md`](docs/REFERENCE.md)**:

- [Adapter Reference](docs/REFERENCE.md#adapter-reference) (built-in and module adapters)
- [API Endpoints](docs/REFERENCE.md#api-endpoints) (`/api/v1/*`, `/mcp`, `/oauth`, `/.well-known/*`)
- [A2A Surfaces](docs/REFERENCE.md#a2a-surfaces) (venue front door and per-agent endpoints)

## Development Guidelines

### Adding a New Adapter

See **[`docs/ADAPTERS.md`](docs/ADAPTERS.md)**, the canonical adapter-system
and authoring contract. It covers invocation, configuration, catalog
publication, private state, capabilities, lifecycle, module packaging, and
the required tests.

Operation metadata examples and rules, including `secretFields` and defaults,
are in [`docs/ADAPTERS.md`](docs/ADAPTERS.md#writing-an-adapter) and
[`docs/OPERATIONS.md`](docs/OPERATIONS.md).

### Working with Jobs

```java
// All job operations go through engine.jobs() — never directly on Engine
Job job = engine.jobs().invokeOperation(opRef, input, requestCtx); // RequestContext carries caller
ACell result = job.awaitResult();          // blocks until terminal (no framework timeout)
ACell result = job.awaitResult(60_000);    // bounded caller-side wait — throws
                                           // JobPollingFailedException on timeout WITHOUT
                                           // mutating the job; re-attach by job ID later

// Query jobs (scoped by caller identity)
Index<Blob, ACell> myJobs = engine.jobs().getJobs(requestCtx);
AMap<AString, ACell> data = engine.jobs().getJobData(jobID, requestCtx);

// Lifecycle control
engine.jobs().cancelJob(jobID, requestCtx);
// Pause/resume are opt-in by the job's adapter (AAdapter.canPause / canResume).
// A job whose adapter cannot rejects them (HTTP 409). Pause is STARTED-only;
// resume never re-invokes the operation from stored input.
engine.jobs().pauseJob(jobID, requestCtx);
engine.jobs().resumeJob(jobID, requestCtx);
```

### Working with Lattice State

```java
Hash id = engine.storeAsset(metadataString, contentBlob);

// Per-user access (jobs, agents, secrets, workspace, h/ inbox)
User user = engine.getVenueState().users().ensure(callerDID);
Index<Blob, ACell> userJobs = user.jobs().getAll();
```

Adapter-owned state uses `AdapterState`; see
[`docs/ADAPTERS.md`](docs/ADAPTERS.md#private-state-and-user-managed-storage).

Never wait inside `synchronized` for a lock another thread holds, as
`engine.flush()` does: on Java 21 to 23 a virtual thread doing so keeps its
carrier thread, and a few of them stop the venue. Flush after the block, or use
a `ReentrantLock`.

### Testing

- A test of components working together, or a long-running or
  timing-dependent one, is an `@IntegrationTest`, off unless
  `-Dcovia.tests.integration=true` (`BUILD.md`, Tests); a small
  synchronous test of a helper API stays in the default suite
- Tests downloading large models require a separate explicit opt-in, never
  the general integration flag. Speech model tests use
  `-Dcovia.tests.speech.models=true`; default and QA suites use local fixtures.
- Use the shared `TestEngine.ENGINE` with per-test DIDs (`TestEngine.uniqueDID`,
  `TestEngine.uniqueManagedDID` for a user the venue hosts)
  — never a fresh Engine per test unless persistence/restart is under test. It
  has a fictitious public hostname (`TestEngine.HOSTNAME`) and a temp file root
  (`TestEngine.TEMP_ROOT`), which a class fills with `TestEngine.writeTempFile`
- Every test class can run again in the same JVM, which is how an intermittent
  failure is reproduced: a scratch JUnit `LauncherFactory` harness loops the
  class under CPU load with the suite's parallel settings, calling
  `TestEngine.nextRun()` between runs so `uniqueDID` gives each test an
  identity no earlier run used. A class with an engine of its own starts it in
  `@BeforeAll` and closes it in `@AfterAll`, and venue-global state a class
  writes (the public identity's drives and secrets) must not stop a second
  run: it names that state with `TestEngine.uniqueName`, overwrites it, or
  removes it in `@AfterAll`
- A test of something the venue checks against the time (an expiry, a
  not-before) takes the time from `engine.currentTimestamp()`: the shared
  engine's clock is held where the run started, so the system clock drifts
  ahead of it
- Cross-venue tests use the shared `TwoVenueTestServer` (static venues,
  per-test identities) — never spin venues per test
- That the venue's state survives a restart is tested once, for the whole
  state (`VenuePersistenceTest`, `docs/PERSISTENCE.md`, Testing): a feature's tests
  never re-check it for their own state, and relaunch only to test what start-up does
- Launching a venue is the expensive part: tell a feature's story as one
  scenario on one store, and
  run authority matrices and edge cases on `TestEngine.ENGINE` or a store from
  `TestTemp.etch`. A test class in the default suite takes a second or two at
  most. `TestEngine.ENGINE` is Etch-backed so store machinery such as online
  GC runs on it under the suite's own load (`SharedEngineOnlineGcTest`)
- A test waits on a signal from the code under test, never a sleep or timed
  poll: an agent's run-loop events (`AgentWatch`), a Job's updates
  (`TestEngine.awaitJob`), a `TestAdapter.TestGate` that holds
  `v/test/ops/hold` work in flight, or a `TestSignal` a stub calls
- Unit tests run on a held clock, which wakes nothing: `TestEngine.ENGINE` and
  `Engine.createTemp(config)` hold theirs at the current time, so nothing fires
  in the middle of another test. A test that moves time takes a venue of its
  own, `Engine.createTemp(clock, config)` with a `DrivenClock`, and calls
  `engine.application().update()` after each step (`SteppedSchedulerTest`).
  A test never opens a `CoviaApplication` itself unless that is what it tests:
  `TestEngine.restartable(config)` is a venue it can restart in memory, and
  `TestEngine.application(...)` an application over its own store or host, both
  on a held clock unless given a `VenueClock`. `Engine.createRealTime` is the
  system clock, for integration and smoke tests; `BothClocksTest` runs the engine
  on both. A venue behind HTTP (`VenueServer`, `TestServer`, `TwoVenueTestServer`)
  stays on the system clock
- Size and durability assertions call `engine.flush()` first: otherwise state
  reaches the store only when the host's sync worker next runs, if whoever
  opened the host runs one
- A test that needs an Etch store of its own (restart, recovery, GC, the root,
  identity) gets it from `TestTemp.etch` or `TestTemp.etchFile`, never
  `@TempDir` or `EtchStore.createTemp` (`TestTemp` says why); a test server
  names its store, `"memory"` unless persistence is under test
- Rate-limit wiring tests, which need a venue of their own with limits on,
  are failsafe `*IT`s (`VenueHTTPRateLimitIT`); the limiter itself is
  unit-tested on an injected clock (`RateLimiterTest`)
- A test that opens a release-written store fixture (`src/test/resources/migrations`)
  is a failsafe `*IT`, run by `mvn verify`; migration unit tests build their
  older states in code (`docs/MIGRATE.md`, Testing), and a new venue version or
  older shape is seeded in `VenueMigrationEndToEndTest`
- `mvn test -pl venue` runs the module; asset examples in
  `src/main/resources/asset-examples/`

## Configuration

Full operator reference: **`docs/CONFIG.md`** — persistence & identity
(seed/keystore/venue.key), startup store GC (`etch.gc.onStart`), network binding, rate limiting, public access
(`auth.public.caps`), user admission (`users.autoCreate`), per-adapter config,
private jobs, DLFS WebDAV, MCP tool
bridging, LLM providers, venue modules, A2A, secrets bootstrap.

Quick dev shapes: `java -jar covia.jar` (defaults, port 8080) or
`java -jar covia.jar local-dev.json` (two ephemeral venues, 8080/8081).

## Build & Run

```bash
mvn clean install            # produces venue/target/covia.jar (install phase, not package!)
java -jar target/covia.jar [config.json]
```

## Related Documentation

- `docs/REFERENCE.md` — built-in and module adapter tables, REST API endpoints, and A2A surfaces
- `docs/ADMIN.md` — venue-level privileged operations, admin abilities and resources, exceptions and migration; document responsibility map
- `docs/AUTH.md` — authentication design (#297): method contract, central sessions, assurance policy
- `docs/ADAPTERS.md` — canonical adapter system, state, lifecycle, authoring, and module contract
- `docs/adapters/` — the design of single adapters: `PYTHON.md`, the Python adapter's three jobs and its proposed redesign around callables (#716); `TAILSCALE.md`, reading the host's Tailscale daemon; `WEBSOCKET.md`, the sockets agents and users keep open; `KUBERNETES.md`, the Kubernetes module's authority model, server-side apply and Secrets that never pass through a model
- `docs/CONFIG.md` — operator configuration reference
- `docs/EMBEDDING.md` — running a venue inside another application: lifecycle and close order, adapters, user data, upgrading from earlier releases
- `docs/JOBS.md` — job implementation semantics (COG-8 companion)
- `docs/JOB_EXECUTION.md` — what bounds job execution: scarce resources, not jobs or threads
- `docs/ERRORS.md` — how the venue raises, types and reports failures, and what each surface tells a caller
- `docs/UCAN.md` — capabilities, granting surface, proof channels
- `docs/CAPABILITY_REVIEW.md` — dated capability audit, corrected issuance bypass and remaining policy/documentation decisions; UCAN.md remains the maintained catalog
- `docs/AUTHORITY.md` — whose authority applies to a request: `authority`, `caller` and `origin` as DIDs, names resolving in the authority's namespace, agents, tokens and callables as narrowing whose authority they act with, admission, what a job records and keeps, sudo and an agent's harness (design)
- `docs/VENUE_AUTHORITY.md` — raising authority above a principal's base: allowances, activation, and the venue's power over the users it hosts (design)
- `docs/HELD_KEYS.md` — keyrings of private keys the crypto adapter holds for the identities a venue hosts: store format, use and custody rules
- `docs/HITL_TOKEN_TRANSPORT.md` — COG-19 design (proposal): HITL transport of
  a user-signed, self-sovereign token for cross-venue access (covia#292)
- `docs/SKILLS.md` — agent skill system
- `docs/OPERATIONS.md` — operation model, defaults, discovery
- `docs/AGENT_NOTIFICATIONS.md` — adapter publication, subscriptions, per-target read state, history and cleanup
- `docs/PREFERENCES.md` — per-user preferences: storage, the `x/preferences` view, the edit tool's commands and size limit
- `docs/ACCESS_TOKENS.md` — access tokens: a token request's identity and authority, the capabilities, operations and store, access points, and `/mcp` with a token
- `docs/CALLABLES.md` — callables: functions a principal publishes that run an operation with its issuer's authority narrowed by caps, admitted by a gate operation; the record, abilities, operations, view, gate input, kept authority, and what a call never holds
- `docs/RULES.md` — rules: requirements a principal places on a resource of its own, which every request but the owner's own direct one must satisfy, whatever let it in; the one model of grants, narrowing and rules, the record, abilities, operations and view, the standard gates and their settings, the acts that stay their owner's alone, and what is still a design or an open question
- `docs/MODELS.md` — model definition assets (design): a model is an operation asset at `v/models/<provider>/<id>`
- `docs/PROJECT.md` — projects (design): a work-breakdown tree at `w/projects/<pid>` where every node has a principal, an assignee, targets, tolerances and PRINCE2-style product descriptions, and the assignee of a node is the principal of its children; the `project` adapter builds, executes and rolls up the tree
- `docs/GRID_LATTICE_DESIGN.md` — lattice design
- `docs/MIGRATE.md` — venue migration: requirements, ownership and design,
  each migration in this build with its code, and how migration is tested
- `docs/AGENT_LOOP.md`, `docs/AGENT_SESSIONS.md`, `docs/AGENT_TASKS.md`,
  `docs/AGENT_TEMPLATES.md`, `docs/GOAL_TREE.md` — agent architecture
- `docs/RELAY.md` — the relay: a link a private venue keeps open to a public server, which passes requests down it; how a call ends, MCP through a relay, the wire contract
- `docs/READ_API.md` — job-free read surface
- `../AGENTS.md` — project-level guide; `../BUILD.md` — release flow
