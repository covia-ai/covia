# Embedding a Venue

For applications that run a Covia venue inside their own process. For a complete
one to read, see [Tau](https://github.com/covia-ai/tau), an open-source personal
agent for the desktop; GetMine embeds a venue too. This is the supported embedder surface;
`EmbedderContractTest` and `RelayedMcpTest` exercise it, so a change that breaks
it fails Covia's own build. Raw lattice paths and other internals can change between minor
versions; use these entry points instead. An embedder calls these venue
objects directly; the venue's operations are another route, suited to
out-of-process clients and agents, and never required of an embedder.

## Starting and stopping

**A standalone venue.** `VenueServer.launch(config)` opens the store named in
the configuration. `VenueServer.launch(config, store)` adopts a store you have
already opened: the venue closes it when it closes, or if launch fails.
On Java 21 to 23, call `launch` from a platform thread, or use `launchAsync`,
which starts one: several venues starting on virtual threads can stall there.

The venue opens a `LatticeHost` over the store and registers its application on
the system clock, or one you pass (see Time). Once the venue is running, it
starts the host's sync and flush workers
([PERSISTENCE.md](PERSISTENCE.md#snapshot-implementation-contract)). It closes
in this order:
1. the application, which stops the timer and unmounts the venue: its engine
   stops intake, gives work in flight the shutdown grace window
   ([JOBS.md](JOBS.md#shutdown)) and makes its final flush;
2. the node;
3. the host, whose `close()` stops its workers and makes the final checkpoint;
4. the store.

`getHost()` returns that host. You may checkpoint it, for example before
acknowledging work that must be durable. Never close it yourself.

**A venue on your own host.** Your main class assembles the stack, as for any
Convex lattice service:

```java
var host = LatticeHost.open(store);
var application = host.addApplication(new CoviaApplication(host)); // or (host, clock), see Time
Engine engine = application.mount(keyPair, config).start();
host.autoSync(VenueServer.SYNC_INTERVAL, application::publish);
host.autoFlush(VenueServer.FLUSH_INTERVAL);
```

The application holds Covia's lattice regions and runs the venues mounted in
it, each with its own key pair. A host has one application, and so one clock
and one timer however many venues it runs. `application.mount(keyPair, config)`
mounts a venue and returns its engine, inert until you `launch()` or `start()`
it; mounting a venue that is already mounted is refused
(`CoviaApplication.ALREADY_MOUNTED`). `application.engine(venueKey)` returns a
mounted venue's engine.

The first venue to start in a process logs a warning if the JDK is older than
Java 25, which Covia recommends and is tested on, or has a known fault that
matters to a venue, such as CVE-2026-114938
([deploy/README.md](../../deploy/README.md#install-java)); it starts all the
same. Java 21 to 24 runs a venue but is not maintained. Ship Java 25 with the
fix, or pass the option the warning names. If the JDK is not yours to choose,
`JdkCheck.skip()`, called before the first venue starts, turns these warnings
off for the process.

Whoever opens a host runs its workers and closes it. Use the intervals above or
your own; without the workers the venue publishes and saves only when it
flushes or closes. The application fires scheduled events itself (see Time).

A publisher or root watch you attach to a host runs while the host publishes.
Do not sync, flush, checkpoint or close that host from one: since Convex 0.8.21
it throws `IllegalStateException`.

`application.unmount(venueKey)` closes the venue's engine, which makes its
final flush, signs the venue's copy into its record and forgets it; closing
the engine does the same, and the venue can then be mounted again.
`application.close()` stops the update timer and unmounts every venue. Neither
closes the host or the store. So close the application, then the host, which
stops the workers, then the store.

**The venue's state.** The application holds one working copy of each mounted
venue: `application.venue(venueKey)` returns it, and the venue's engine works
on the same copy. Edits to it sign nothing until `application.sync()` signs the
venue's record; `application.host().sync()` then publishes the root. A running
engine does both. Code that edits the venue with no engine running calls them
itself.

The mounted venue owns its record. Venue state merged into the application
from outside reaches the copy only while the copy has not changed since its
last sync. If both changed, the venue writes its own version over the other,
logs the fork at ERROR and closes its engine, as a second writer it cannot
identify is a fault in the deployment
([GRID_LATTICE_DESIGN.md](GRID_LATTICE_DESIGN.md#a4-signing)). To bring in
state from outside without that, unmount the venue, merge the state, then
mount it again; the merge keeps the newer snapshot.

**JVM shutdown.** Register your shutdown work with
`Shutdown.addHook(Shutdown.SERVICE, task)` (`convex.core.util.Shutdown`). It
runs before Convex closes its servers and Etch files. `MainVenue` registers
there.

A `VenueServer` on an Etch store that outlives the process (a file path, or a
store it adopted) registers its own `close()` there too, and withdraws it once
it has closed. `close()` runs once and a later caller waits for it, so a JVM
shutdown that begins while your own thread is closing the venue waits for the
venue's final save before Etch closes the file. A venue on a `temp` or
`memory` store registers nothing: it has nothing to keep.

**Before starting.** `VenueState.peekVenueKeys(store)` reads the venue keys
recorded in an open store, and `VenueState.peekVersions(store, venueKey)` its
schema versions, Covia's and each adapter's, without starting a venue.

**Migrating.** Migration is a call, not only a start-up event:
- `engine.migrate()` migrates the venue and every installed adapter's state,
  enabled or disabled, in one transaction, at any time.
- Before launch, build the application on a host over the store, mount the
  venue and call
  `application.venue(venueKey).migrate(SecretStore.keys(venueKeyPair), adapters)`
  with your adapters' `stateMigration()`, then `application.sync()` and
  `application.host().sync()`. The venue's secret store keys let a step read
  what it carries over from the venue's secrets. Launch then finds the state
  current.
- Launch itself migrates the venue with the built-in and configured-module
  adapters before it calls the launch hook, and an adapter you register later,
  in the hook or after, migrates as it registers.
- Stored state newer than the build fails with `UnsupportedVersionException`,
  with nothing written. From `VenueServer.launch` it is the cause of the
  exception thrown: walk `getCause()`.

Covia never runs your own migration steps: run them after Covia's, in your
own code. The launch hook is one place: the stored state is current there, and
recovered work starts only after the hook returns. See [MIGRATE.md](MIGRATE.md).

**Going back.** Only a copy of the store and its keys from before the launch
takes a venue back to an older version. Covia saves its migration before the
hook runs, so a hook that fails, or an adapter registered in it that cannot
migrate, leaves an upgraded store: keep the copy until the launch and your own
steps have succeeded. A failed launch closes the store, so the copy can go back,
or the store be opened again, in the same process.

## Time

The venue's clock belongs to the application, and every venue mounted in it
shares that clock. Your main class chooses it: `new CoviaApplication(host, clock)`,
or `VenueServer.launch(config, store, routes, beforeStart, clock)`, where a null
store opens the one the configuration names. Left out, it is the system clock,
`VenueClock.SYSTEM`.

A `VenueClock` says what time it is and runs a task after a delay, which the
application uses to wake when the earliest event across its venues falls due.
`DrivenClock` is one you move yourself. Implement the interface to run the venue
on a scheduler of your own.

Every timestamp the venue and its adapters write comes from that clock: jobs,
agents, scheduled events, HITL requests, user records, DLFS file times and
message receipts. So does every check against such a timestamp, such as an
agent's wake time, a request's expiry or a connected account's token expiry.
`engine.currentTimestamp()` reads it, for your own code writing to the same
lattice. Elapsed time stays on the system timer: sync and flush intervals,
shutdown grace, timeouts, retries, rate limits and in-memory caches.

Tokens follow the same clock. The venue judges the times in every token and
proof presented to it by its clock, and issues its own tokens at its time, so
a venue on a driven clock accepts only tokens minted on that clock. A client
minting for it passes the clock to `VenueAuth.namedKeyPair(keyPair, did,
clock)`.

The clock may stand still. It may give several writes the same time, and a
test may hold it or step it by zero: a local write overwrites the venue's own
state, and a merge on an equal timestamp keeps the local value, so no write is
lost to a tie.

The clock may step back, as a host's clock can. New writes are stamped with
the earlier time, except that a stamp a later write has to beat in a merge
(`updated`, and the venue's and an agent's timestamp) stays at its latest
value, so no write is lost. Job IDs keep increasing, jobs already running
carry on, and a scheduled event waits until the clock reads its time.

Scheduled events fire when the application is updated.
`application.update()` reads the clock once and starts, in each mounted venue,
the events due by then: scheduled operations, agent wakes and HITL timeouts.
Its future completes when each has started (its operation's invocation has
returned) and gives their Jobs; how each resolves is its own, so wait on the
Job for that. A step that leaves the time unchanged still starts what is due,
such as an event added since with a past time.
The application's clock wakes it to update whenever a venue has something due,
until the application closes, and the application logs the first failure of an
update. You may still call `update()` yourself. How many events a venue
starts at once is `scheduler.maxConcurrency` ([CONFIG.md](CONFIG.md)).

`DrivenClock.at(instant)` creates a driven clock, and `set(millis)` and
`advance(ms)` move it, in either direction.
It only holds the time and wakes nothing, so update the
application after each step. To mint tokens on the same time, pass
`clock::millis` as the clock above.

```java
DrivenClock clock = DrivenClock.at(Instant.parse("2026-01-01T00:00:00Z"));
var host = LatticeHost.create(new MemoryStore());
var application = host.addApplication(new CoviaApplication(host, clock));
Engine engine = application.mount(AKeyPair.generate(), config).launch();
// ... act, then check what the venue wrote at that time
clock.advance(60_000);              // one minute later
List<Job> started = application.update().get(); // start what is due by then
for (Job job : started) job.awaitResult();      // when the test needs them finished
```

`application.nextDue()` returns the earliest queued scheduled timestamp as a
`CVMLong`, in epoch milliseconds on the application's clock, or `null` when
none is queued. It considers every started, non-closing mounted venue and
includes scheduled operations, agent wakes and HITL timeouts. Dispatch capacity
does not hide queued events. An overdue event retains its original timestamp;
a claimed event is excluded, while a recurring event's next queued occurrence
is included. The query only reads: it neither moves the clock nor starts work.

The answer is an observation, not a reservation or an atomic snapshot across
venues: concurrent scheduling, cancellation, dispatch and venue lifecycle
changes can alter it. Re-query after each step. `null` does not establish that
running jobs or agents are idle, and this query does not cover system-timer
timeouts, retries or other elapsed-time activity.

For a host driving time forward, the next step can jump straight to an event:

```java
CVMLong due = application.nextDue();
if (due != null) {
    clock.set(Math.max(clock.millis(), due.longValue())); // overdue: keep the current time
    List<Job> started = application.update().get();
    // Observe or await these Jobs as the simulation requires.
}
```

Await an outstanding update before choosing the next step: it already waits
for dispatch capacity to start the events due by its time. Its completion does
not mean the returned Jobs have finished. Waiting for a Job's result is a
separate choice; a Job may itself need a later scheduled event to finish.

`Engine.createTemp(clock, config)` does this setup in one call: an in-memory
venue on `clock`, updated with `engine.application().update()`.
`Engine.createTemp(config)` is the same on a clock held at the current time, so
nothing fires unless you update it. `Engine.createRealTime(config)` uses the
system clock, so events fire by themselves, for integration and smoke tests.

## Routes

Routes you add with `VenueServer.launch(config, extraRoutes)` share the
venue's server; its javadoc says how they opt into the venue's policy.

A filter of yours that admits or refuses requests keys on the route a request
matched, never on `ctx.path()`. Routing ignores a trailing slash, so
`/app/admin/` reaches a route registered as `/app/admin`, while `ctx.path()` is
the path as sent. Register the filter with `beforeMatched` and read the matched
route's roles, `ctx.routeRoles()`, as the venue's own admission does, or the
path it was registered with, `ctx.endpoints().matchedHttpEndpoint().path`.

A response that fails after it has started can no longer change its status, and
one that ended normally would pass for whole. When a handler of yours throws by
then, the venue closes the connection instead, so the caller sees a response cut
short; before then, it drops what the handler had written and answers with the
error alone. `ctx.result(stream)` is read after the handler has returned, where
the venue doesn't see it fail: give a stream that may fail to
`StreamedBody.send(ctx, stream)` instead. It reads the first block before it
returns, so a source that is down gets the caller an error, and one that fails
later cuts the response off. That suits files, not a live stream such as a
model's reply as it is written: up to 8 KB would be held back. Write a live
stream to `ctx.res().getOutputStream()`, flushing each part; `ctx.outputStream()`
holds a short response back until the handler returns, flushed or not. A handler
that finds its response wrong without throwing cuts it off with
`StreamedBody.abort(ctx)`.

### WebSocket routes

A route added with `routes.ws(path, handler, roles…)` opts into the venue's
policy with the same `VenueRouteFeature` marks as an HTTP one, and each applies
to the request that opens the socket:

```java
routes.ws("/api/product/live", ws -> ws.onMessage(message -> {
    RequestContext caller = AuthMiddleware.callerContext(message);
    // act as caller
}), ADMITTED_USER, RATE_LIMITED);
```

- `AUTHENTICATED_IDENTITY` and `ADMITTED_USER` refuse an opening without a
  credential the venue accepts; `RATE_LIMITED` counts openings, not messages. A
  refusal is an HTTP answer with the status and body an HTTP route would give,
  and no socket opens.
- `LATTICE_SYNC` does nothing on a socket, since no handler completes a request:
  one that writes lattice state calls `engine.syncState()` itself.
- Every WebSocket route, marked or not, refuses a page from a browser origin the
  venue does not allow ([CONFIG.md](CONFIG.md#browser-origins-cors)). If you sign
  people in by cookie on one, list your origins in `corsOrigins`: with `"*"`, any
  page can open it as whoever is signed in.
- The venue's checks run before a `wsBeforeUpgrade` handler of yours, which can
  then refuse what they accept.

Inside a handler, `AuthMiddleware.callerContext(message)` is who opened the
socket, as `VenueAuthenticator.authenticatedIdentity(message)` and
`authenticatedUser(message)` name them. The credential is checked once, when the
socket opens, so a socket stays open after it expires. What the caller may do
is worked out each time you call `callerContext`: ask for it for each message,
and don't keep it. To end sockets sooner, close them yourself.

When the venue closes, it closes the sockets still open with code 1001 before
the server stops. One still opening at that moment may be dropped without a code,
so a client treats a lost connection as it does a 1001.

### Your own sockets

`covia.venue.socket` is what the venue keeps its own WebSockets with, for an
application to use too. `SocketConnection.serve(ws, settings, listeners)` inside
a `routes.ws` handler gives a served socket what `SocketClient` gives an opened
one: pings, an end to one gone silent, a limit on message size and on what waits
to be sent, and one message at a time in order.

[RELAY.md](RELAY.md) builds on it, so that a venue nothing can connect to, such
as one on a person's computer, answers requests from outside through a public
server of yours.

## MCP

A venue whose config has an `mcp` block serves `/mcp`. An application changes
what is offered there in one of two ways:

- **Operations.** Register an adapter whose operations name a `toolName`, and add
  it to `mcp.includeAdapters`. Each call is then a job like any other.
- **A server of its own.** Pass `VenueServer.launch` (or `launchAsync`) a function
  that makes one, a subclass of `covia.venue.api.MCP`:

```java
class AppMcp extends MCP {
    AppMcp(Engine engine) { super(engine); }

    @Override protected AVector<AMap<AString, ACell>> tools(Context ctx) {
        return super.tools(ctx).conj(LOOKUP); // or only your own, to replace the venue's
    }

    @Override protected AMap<AString, ACell> callTool(ToolCall call) throws Exception {
        return LOOKUP_NAME.equals(call.name()) ? lookup(call.arguments(), call.caller()) : super.callTool(call);
    }
}

VenueServer.launch(config, store, routes, beforeStart, VenueClock.SYSTEM, AppMcp::new);
```

Either way sign-in, the DID allow-list, rate limits and sessions stay the
venue's. A request with an access token is offered, and reaches, only the
operations its token lists, so neither method above is asked about one. A tool
answered in `callTool` runs as your own code: it checks what `call.caller()` may
do, and leaves no job unless it starts one.

## Adapters

Register your own adapters with `engine.registerAdapter(adapter)` on a
prepared engine, in the launch hook or later. An adapter keeps its private
state in `engine.adapterState(name)`, and owns that state's schema
([ADAPTERS.md](ADAPTERS.md)): registering migrates it through the adapter's
`stateSteps()`.

**An adapter that cannot start does not stop the venue.** One registered
before launch that refuses its configuration or whose `start()` fails is left
failed and the launch goes on: `engine.adapterFailure(name)` says why,
`engine.getAdapter(name)` returns null as for a disabled adapter, and
`engine.restartAdapter(name)` tries again
([ADAPTERS.md](ADAPTERS.md#an-adapter-that-is-not-running)). One registered on
a started engine that refuses its configuration or fails to start is rolled
back, and `registerAdapter` throws.

**To switch an adapter off, disable it; don't remove it.**
- `engine.disableAdapter(name)` stops dispatch, but the adapter still runs its
  user-deletion hooks. Messaging bindings stop handling messages, and
  Telegram's bots make no calls out.
- A removed adapter cannot clean up after a deleted user. `user:delete` then
  revokes the user, fails with `Engine.USER_DELETION_PENDING`, and leaves the
  adapter's data until an adapter of that name is active again.

For [Lattice P2P](CONFIG.md#p2p-responsibilities), use the venue's peer
snapshot and change events. Match peers to locally saved entries by
`did:key`. A discovered node can remain visible after its connection
closes, and a saved peer can be absent from the snapshot.

**The venue jar sets the JVM's name resolver.** It registers
`covia.adapter.GuardedResolver` as an `InetAddressResolverProvider`, the
outbound guard's connect-time half. It answers every lookup as the JDK's own
resolver does, except for hosts the guard has passed, which it holds to the
guard's address rule. If your application ships its own provider, or sets
`jdk.net.hosts.file`, the guard passes only allow-listed hosts and the `http`
adapter logs `HTTPAdapter.RESOLVER_INACTIVE` when installed. Keep the service
file when you repackage the jar.

### Watching P2P peers

An embedded venue such as [Tau](https://github.com/covia-ai/tau) can use the
same [P2P settings](CONFIG.md#p2p-network-adaptersp2p) as a headless venue.
Joining publishes the venue's name and any declared DID under its node key
before it dials its configured peers. Two outbound-only venues can learn
each other's keys and names through a listening hub without a direct route.

1. Look up `engine.findAdapter(P2PAdapter.class)`. It returns null if the
   adapter is disabled or failed. Subscribe with `adapter.subscribe(listener)`
   before the first read. There is no replay.
2. Read `v/ops/p2p/peers` through `engine.jobs().invokeInternal` with an
   empty map and a context with `p2p/read` on `<venue DID>/p2p`. The result
   contains `joined`, `self` when joined, and a `peers` array of at most
   200 nodes, with the number known in `total`. An active
   adapter with joining off returns `joined: false` and an empty list.
3. Have the listener schedule a refresh and return promptly. Serialize
   reads off the UI thread and repeat a read if a change arrived during it.
   A `PeerEvent` reports `appeared`, `updated`, `connected`, `disconnected`
   or `removed` and carries the peer entry (the last entry on removal).
   The name can arrive after the node record. A disconnected node can
   remain listed. Refresh after configuration changes too, since joining
   or leaving with no peers need not produce a peer event.
4. Close the subscription when the view closes. If the adapter is replaced,
   close the old subscription and repeat the lookup, subscription and read.

Use the node's `did:key` to match entries. `connected` reports a live
authenticated route (`reach` is `inbound` or `outbound`). Without one,
`reach` is `relay` if the node declares a point of presence, otherwise
`none`. The separate boolean `relay` says the node offers to forward
Convex point messages for others. Joining enables forwarding by default.
Set `adapters.p2p.relay` to `false` to opt out. Neither field guarantees
delivery.

Two outbound-only nodes connected to a willing relay can exchange encrypted
point messages even without an advertised return path. The sender's success
means a first hop accepted the message. Only the recipient can confirm
delivery. [P2PAdapterTest](../src/test/java/covia/adapter/P2PAdapterTest.java)
exercises this through the underlying Convex nodes on loopback. The adapter
exposes no message operation. Point messages are separate from the
[venue request relay](RELAY.md). Forwarding through a hub does not open
a direct connection between the two nodes.

A name or `alsoKnownAs` is a claim by the signer. Discovery alone
establishes neither a Covia venue nor a hosted agent, and grants no
access. Keep privately saved links separate from bootstrap peers, which
the venue actively dials. An explicit
`v/ops/p2p/connect` needs `p2p/manage` on the same resource and lasts
only until the node stops.

### Private saved peers

Use the same [private directory](CONFIG.md#private-saved-peers) as the
adapter operations without creating jobs. Obtain a fresh handle when
the acting principal changes. Pass the caller's actual context for
caller-directed work.

```java
var adapter = engine.findAdapter(P2PAdapter.class);
if (adapter != null) {
    SavedPeers directory = adapter.savedPeers(ctx);
    directory.save(nodeDID, "Desk");
    Map<String, String> labels = directory.list();
    directory.save(nodeDID, null); // keep the key, follow its advertised name
    directory.forget(nodeDID);
}
```

`list()` returns an immutable snapshot keyed by node DID with an empty
string for each unnamed entry. Watch `value()` for changes by equality.
This opaque value can be null. Only the calling principal's slot is read.
The handle checks access on each use and retains its account generation.

During trusted startup, after registration and before workers resume,
use `engine.context(ownerDID)` or `engine.venueContext()` for that
principal's own data. In `engine.getVenueState().execute(draft -> ...)`,
use `directory.inVenue(draft)` alongside the application adapter's draft.
Copy only missing entries, remove migrated fields in the same commit,
and keep app-specific settings such as hidden nodes in the application.
Keep effects such as `engine.flush()` outside the retryable callback.
If the adapter is disabled or failed, lookup returns null. Defer migration
and leave the source intact.

## User data

Find a user with `engine.getVenueState().users().ensure(did)`, or with
`user(did)`, which is null for a user who is unknown or deleted.
These components give trusted application code direct access to the lattice.

**Authorise caller-directed work first.** The context in `engine.transact`
selects a registered user. The callback can change that user's workspace
and open or create drives. Neither the transaction nor a drive opened with
`engine.getDLFSDrives` checks the caller's grants on each path. For an
operation requested by a user or agent, use the venue adapters or enforce
the same [authority checks](DLFS_ADAPTER.md#authority-boundary) before
accessing the data. Keep raw drive handles within trusted code.

- **Workspace.** `user.workspace()` is the user's workspace (`w`). Its
  `read`, `write`, `append`, `update` and `delete` take a path (a Convex
  `Path`) inside the workspace, such as `CoviaPath.parse("app/record")`. A change creates no
  missing level: `createPath` makes them, and a write below a missing level is
  refused (`NotFoundException`). When several changes must land together, wrap
  them in a transaction, which applies all or nothing and is retried on a
  conflict (`transact` in place of `execute` returns what the body returned in
  the run that committed):
  ```java
  user.execute(draft -> {
      Workspace workspace = draft.workspace();
      workspace.createPath(CoviaPath.parse("app"));
      workspace.write(CoviaPath.parse("app/record"), record);
      workspace.write(CoviaPath.parse("app/stamp"), stamp);
  });
  ```
  Keep I/O out of the body: it may run more than once.
- **Your own components in a workspace.** `workspace.component(path, factory)`
  puts a lattice component of the application's on the value at a path: a map,
  an `Index`, or a further `Workspace`. It works the same on a live workspace
  and in a transaction's draft, and the component's own transactions conflict
  only with changes at its path:
  ```java
  Path path = CoviaPath.parse("app/notes");
  Notes notes = user.workspace().component(path, Notes::new);
  if (!notes.exists()) user.workspace().createPath(path);
  notes.execute(draft -> draft.put(id, note));
  ```
  Nothing has to be at the path when the component is made, and making or
  reading it writes nothing. Until something is there it reads as absent
  (`exists()` is false and `get()` null, while `value()` throws
  `MissingValueException`), a write is refused with `PathWriteException` and
  a transaction with `MissingValueException`. Create the value with
  `createPath` for a map, or for an index `createPath` for the levels above it
  and `write(path, Index.none())`. A component made earlier then sees it, and
  one held after its value is deleted never brings it back. The path's keys are fixed when the component is made,
  and a level that does not exist yet is taken for a map, so make a component
  for an item inside a list or a Blob-keyed `Index` once that container exists.
- **Components on a whole record.** `user.cursor()`, `venueState.cursor()` and,
  for an adapter's state, `AdapterState.cursor()`
  ([ADAPTERS.md](ADAPTERS.md)) are public, and a component made on one may
  commit transactions through it: each change is stamped as the record's own
  changes are. The keys and layout beneath a user's or the venue's cursor are
  internals. Reach a workspace through `user.workspace()`, never through
  `user.cursor()`, which would skip the workspace's `updated` stamp. The
  cursors of `Agent`, `JobRecord` and `Schedule` are not part of this surface.
  `Agent.cursor()` stays public until an operation can shorten an agent's
  `timeline` ([#612](https://github.com/covia-ai/covia/issues/612)); change it
  inside one `agent.transact`, or with one `updateAndGet`.
- **Workspace and drives together.** `engine.transact(ctx, work)` changes the
  context's user's workspace at the venue and their DLFS drives in one
  transaction: everything the body changes through its `UserTransaction`
  commits together, or none of it does, and no save of the venue's state holds
  part of it. `tx.workspace()` is the user's workspace, `tx.drive(name)` the
  drive (created if absent) and `tx.existingDrive(name)` the drive or null.
  Resolve each entry on the transaction's drive. You can also use Java NIO
  on the entry's `path()` or the drive's `fileSystem()`.
  ```java
  engine.transact(RequestContext.of(userDID), tx -> {
      var letter = tx.drive("documents").resolve("letter.pdf");
      letter.write(inputStream);
      letter.setMetadata(metadata);
      tx.workspace().write(CoviaPath.parse("letter"), record);
      return null;
  });
  engine.flush();
  ```
  The body runs once, while every other write to the application waits, so
  keep it short: an import is one transaction per file. It uses only the
  transaction, does no other I/O and does not wait for other threads; a
  transaction started inside it is refused. A change the body makes other
  than through the transaction, such as a write to a drive from
  `engine.getDLFSDrives`, is not part of it: that change stays, and the
  transaction fails with none of its own changes applied. An exception from
  the body, `IOException` included, propagates and nothing applies. The
  transaction and its drives cannot be used after the body returns. A user
  with no DLFS key is given one first, and a context with no user or a user
  the venue does not know is refused. If the account is deleted or replaced
  during preparation, the request fails with `AuthException` before the body
  runs. The workspace and drive key come from the same account in the draft.
  A commit is in memory until the host's next sync saves it. Call
  `engine.flush()` before acknowledging it elsewhere. `CoviaApplication.transact`
  is the same transaction over every mounted venue and any owner's drives
  ([PERSISTENCE.md](PERSISTENCE.md#the-venues-working-copy-and-transactions)).
- **Using separate drive handles.** Two `engine.getDLFSDrives(owner)`
  lookups on the same application can open separate NIO handles on the
  same live drive. Use `fs.isSameDrive(other)` to compare working drives
  and `fs.localPath(path)` to compare a path on another handle with paths
  on this one. It returns null for a different working drive. Pass the
  original paths to `Files.move` or `Files.copy`. A transaction draft, fork
  or snapshot has its own identity.
- **Reading a stable version.** `drive.snapshot()` fixes a component and
  its descendants at one point in time. `drive.resolve(path).entry()` returns
  an immutable filesystem entry or null if absent. Use `toNode()` only to
  export an existing entry as a native node. A fork of a fixed drive accepts
  temporary edits. Its `sync()` throws `ReadOnlyCursorException` and keeps
  the edits. To publish, fork a writable live drive and sync that fork.
- **Secrets.** Use `user.secrets().store(name, value, keys)` and
  `decrypt(name, keys)`, with `keys = SecretStore.keys(engine.getKeyPair())`.
- **Agent conversations.** Read a session frame through
  `GoalTreeContext.archivedConversation(frame)`, never a frame field directly.
  It returns the same nested shape for legacy and versioned frames
  ([AGENT_SESSIONS.md §5.2.1](AGENT_SESSIONS.md#521-embedded-callers-and-storage-compatibility)).
  To write the summary for `agent:compactSession` before calling it,
  `GoalTreeContext.compactedPart(conversation, keep)` returns the entries a
  compaction keeping `keep` exchanges would replace, counted as the venue
  counts them, so the summary covers exactly those; an empty result means the
  call would change nothing. Pass the same `keep` to the operation.

## Identity

`engine.context(did)` is the venue acting for a principal: the request has no
`origin` ([AUTHORITY.md](AUTHORITY.md#the-fields)), so that principal is never
present. Acts only a user may do in person (answering approval
requests, `secret:extract`, `user:export`, minting the user's identity token
or an access token, and the user's own account and sign-in keys) refuse it. For a user the application has authenticated itself,
use `engine.requestContext(did, null)` or `RequestContext.of(did)`
([VENUE_AUTHORITY.md](VENUE_AUTHORITY.md#how-it-works-today), "In person").

A `did:key` installation can sign for identities nested below it, such as
`<did:key>:u:<name>`. To keep its private key inside the venue, store the seed
as one of the installation's secrets, run `crypto:add-key {"seed":"s/<name>"}`
as the installation, then delete the secret. The venue then signs identity
tokens for the installation and every identity nested below it. To get a
user's token, invoke `auth:identity-token` as that user in person, once the
application has authenticated them (`engine.requestContext(userDID, null)`,
not `engine.context(userDID)`, which it refuses): the token names that user
and is stored in their
secret store, where `secrets().decrypt` reads it (see Secrets above). An
application that keeps the key itself signs with `VenueAuth.namedKeyPair`. See
AUTH.md, "Nested installation identities below a did:key" and "Minting an
identity token through an operation", and HELD_KEYS.md.

## Upgrading from 0.12.x

The first launch on a store from 0.12.x migrates it to venue version 5, before
your launch hook runs. It is one-way: 0.12.x refuses the store afterwards with
`UnsupportedVersionException` and writes nothing to it, so an application that
may go back to 0.12.x keeps a copy of the store, with its keys, from before the
upgrade. `VenueState.peekVersions` tells you beforehand whether a store is still
to be migrated (see Migrating, above).

| 0.12.x | Current |
|--------|---------|
| Convex 0.8.20 | Recompile modules against the Convex version in the root POM. For component reads use `value()` or a domain getter. Components bind their own entries with `entry(key)` and supply editing defaults with `DefaultCursor.create`. |
| `workspace.cursor().path(key)` under an application's own component | `workspace.component(path, factory)`: a component's `cursor()` is now protected (see User data) |
| `user.storage()` or `venueState.storage()` passed to a component | `user.cursor()` or `venueState.cursor()`: `storage()` is now protected, and it skipped the record's timestamp (see User data) |
| A subclass of `covia.venue.api.MCP` overriding `listTools()` or `toolCall(params)` | Override `tools(ctx)` and `callTool(call)`, which are asked about every call, single or in a batch ([MCP](#mcp)) |
| `engine.jobs().deleteJob` on an unfinished job removing its record while its work ran on | The job is cancelled first, with the reason `JobManager.JOB_DELETED`, so its adapter's `cancelIn` and `stop` run before the record goes ([JOBS.md](JOBS.md#deletion)) |
| `Job.resume()` restarting a job in `INPUT_REQUIRED` or `AUTH_REQUIRED` whose adapter answered `canResume` | Refused with `InvalidStateException`: resume is for a `PAUSED` job, and a job waiting for input or authorisation is carried on by a message (COG-8) |
| A mirror's record naming its call as `mirrorOf` (`JobManager.MIRROR_OF`) | The record does not say that it is a mirror. The venue keeps the call's id in the mirror's entry while the mirror is unfinished (`JobIndex.MIRROR_OF`) |
| A job's `t/` scratch kept on its record as `temp`, for as long as the record, and reached in Java through `Jobs.scratch(id)` and `JobRecord.workspace()` | Scratch lasts until its job finishes, and no read of the job shows it: the venue keeps it with its entry for the job, reached as `VenueState.jobIndex().scratch(owner, id)`. Stored records lose `temp`, and only an unfinished job's is kept (venue version 5, [MIGRATE.md](MIGRATE.md)). An `agent:request` whose `outputPath` is in its own scratch is refused ([JOBS.md](JOBS.md#scratch)) |
| `remoteAgent` on a `remoteagent` job's record, and `project` and `kind` on a Claude Code job's | Gone, from stored records too (venue version 5, [MIGRATE.md](MIGRATE.md)): a record holds what its caller is told, and an adapter keeps what recovers a job in the job's adapter data ([ADAPTERS.md](ADAPTERS.md#ending-a-job)). A Claude Code job's `session` stays |

## Upgrading from 0.11.0

Audit application-owned agent context when upgrading: `config.context` and
non-skill `config.loads` default to `trusted: true`, so their resolved values
become system instructions. Set `trusted: false` on mutable memory and other
reference data; keep application-authored instructions trusted. This is an
existing default, not a change in this release. The standard templates already
mark memory as data; custom agent configurations need the same explicit choice.
See [AGENT_CONTEXT.md §5.3](AGENT_CONTEXT.md#53-pinned-context) for the trust contract.

HTTP requests, including browser chat and signed owner logins over MCP, now
carry transport provenance in agent input. Use `AuthMiddleware.callerContext`
in HTTP handlers to retain it. Custom agent instructions should distinguish
an authenticated principal from evidence of personal owner approval: a
sibling agent belongs to the owner but is not the owner, and an access token
names its issuer, not its unknown holder. Updated standard templates explain
these distinctions; existing agents keep the prompts they were created with.
See [AGENT_CONTEXT.md §1.2](AGENT_CONTEXT.md#12-instruction-labels-and-data-boundaries).

| 0.11.0 | 0.12.0 |
|--------|--------|
| `User`'s `agentAt`, `createAgent`, `forkAgent`, `removeAgent`, `getAgents` and `ensureAgent` | The user's agents, `user.agents()`: `at`, `create`, `createFork`, `remove` and `all` (empty, not null, when there are none); for `ensureAgent`, `create` then `agent`. `user.agent(id)` stays, and still finds a deleted agent: `agent.isTerminated()` says whether it is one |
| `Agent`'s `initialise`, `initialiseFromFork` and `putRecord` | `user.agents().create` and `createFork`; a test seeding a raw record writes it through `agent.cursor()` |
| `agent.updateConfigAndState(config, state)` and the static `Agent.applyStateChange` | `agent.update(null, null, config, state)`; `mergeRunResult` applies a transition's state change |
| `agent.setError` and `clearError` | `agent.suspend(error)`, which records a fault and suspends the agent; `tryResume` clears it |
| `agent.getSession(sid)` and `Agent`'s other session shortcuts (`getSessionPending`, `getSessionCycleEpoch`, `ensureSession`, `removeSession`, `hasSessionPending`, `oldestSessionWithPending`) | The session itself, `agent.session(sid)` (`getRecord()`, `pending()`, `cycleEpoch()`), and the agent's sessions, `agent.sessions()` (`create`, `remove`, `hasPending`, `oldestWithPending`). `agent.session(sid)` is never null, even for a missing session, so `getSession(sid) != null` becomes `agent.session(sid).getRecord() != null` |
| A job, task or session id read as hex text (`RT.ensureString`): in an agent's records (a task's or timeline entry's `sessionId`, a turn's or queued envelope's `jobId`, a timeline entry's `taskResults` keys), in a job's record (`sessionId`, `mirrorOf`), in an operation's result (`sessionId`, a task operation's `taskId`, an `agent:request` snapshot's `id`, a `job:message` delivery's `id`, a run's `taskResults` keys) or in a live event (`sessionId`, `jobId`, `cycle:start`'s `jobs`) | A Blob: `HexId.parse(cell)` reads one given as a Blob or as text, so it works with an older venue too. Pass it an `ACell` variable, not a generic call: given `RT.getIn(...)` directly, Java picks `parse(AString)`, which throws `ClassCastException` on a Blob. In the venue, `Task.sessionId(row)`, `Session.chatJob(envelope)` or `Ids.stored(cell)` |
| `engine.agentEvents().subscribe(owner, agent, sessionId, listener)` and `Event.concerns(sessionId)` taking the session as text | The session as a Blob |
| A messaging adapter's `ConversationSessions.get` and `put`, `RequestContext.SessionDelivery.accept` and `WebhookInbox.deliver` with sessions and job ids as text | Blobs; a `ConversationSessions` legacy reader gives a Blob |
| `user.inbox()` keyed by request id in hex (`request`, `get`, `getAll`), `HitlRequest.getID()` and `record` with the id as text, and a record's `id` and `sessionId` as text | Keyed and named by the request's job id as a Blob; `getAll()` is an `Index` |
| `AgentAdapter.deliverSessionMessage` and `appendSessionMessage` taking the chat's job id as text | The job id as a Blob |
| `boolean AAdapter.configure(config, strict)`, returning `false` to decline, an `IllegalArgumentException` from it answering as invalid input | `void configure(config, strict)`: return to accept, throw `ConfigurationException` to refuse; anything else it throws that is not a Covia exception, `IllegalArgumentException` included, is the adapter's fault ([ADAPTERS.md](ADAPTERS.md)) |
| `AAdapter.configureModule` and a module's `modules[].config` | Removed: a module adapter takes `adapters.<name>` through `configure`, and one that cannot run on the host fails its `start()` with `UnavailableException` |
| `Modules.load(engine, path, sha256, config)` | `Modules.load(engine, path, sha256)` |
| `RequestContext.getCallerDID()` | `getAuthorityDID()`, the one principal a request acts as |
| `RequestContext.hasSeparateAuthority()` and `authorityContext()` | Removed: a request names one principal, and `engine.authorityFrame(ctx)` gives the frame an agent whose controller is in another account acts with |
| `RequestContext.onBehalfOf` and `Authority.onBehalfOf` | Removed: acting for another user is `admin/sudo`, a call into that user (`engine.sudoContext`) |
| `RequestContext.of(callerDID, userDID, caps)` and `Authority.of(did, userDID, grants)`, naming a namespace apart from the principal | Removed: a principal acts in its own namespace, and an agent in its owner's (`RequestContext.ofAgent`). For a principal's own, `RequestContext.of(did).withCaps(caps)` and `Authority.of(did, grants)`; for what a principal may do now, `engine.context(did)` |
| `Job.getOwner()`, `Attribution.owner(record)` and `Attribution.caller(record)`, and a record's `owner` | A record names one `caller` and is kept in its caller's account, leaving out a caller that is that account: `Attribution.caller(record, account)` reads it, `Attribution.inFull(record, account)` names it in full, and `JobManager.accountOf(job)` gives a job's account. `AccessControl.canAccessJob`, `Schedule.schedule` and `HitlRequest.record` take the account in place of reading or writing an owner |
| `AAdapter.latticeView(ctx)` and `latticeWriteDenial(ctx, path)` | `latticeView(owner, ctx)` and `latticeWriteDenial(owner, ctx, path)`: the view is `owner`'s, and `ctx` is the request's own ([ADAPTERS.md](ADAPTERS.md)) |
| Convex 0.8.19 | Convex 0.8.20: recompile adapters and modules |
| A raw `cursor().path(key).set(...)` creating a missing `key`, including after `withDefault` | Refused: write through a component's operations, or an entry view that creates the key (`Covia.entry`, a `MapComponent`'s or `IndexComponent`'s `path`) |
| A transaction on a missing record starting from null | It throws `MissingValueException` before the callback runs, and when a concurrent deletion makes it run again; the domain operations (an agent's, session's, task's, job's or HITL request's) still answer "absent" |
| `adapterState().transact` or `execute` on state with nothing stored, starting from null | It throws `MissingValueException`: give the adapter's empty value first, `adapterState().withDefault(Maps.empty())`. `get()` is still null while nothing is stored |
| `Users.getAll()` null when there are no users | An empty map |
| An override of `withCursor` or `mergePublication` on a component | `rebind`, and `reconcile(own, other)`, which serves transaction commits as well as sync |
| `NotSupportedException` | Removed. By meaning: `UnsupportedException` (never possible here), `InvalidStateException` (the target's state does not allow it; `ConflictException` now extends it), `ForbiddenException` (an `AuthException`: a rule forbids it whatever the caller holds), `NotFoundException`, or `IntegrityException` ([ERRORS.md](ERRORS.md#types)) |
| A secret or connected account that does not open refused with `NotSupportedException`, and `SecretStore.decrypt` throwing `IllegalStateException` or a decryption exception | `IntegrityException`, the venue's own failure, which `AAdapter.isExpectedFailure` no longer counts as expected. `SecretStore` throws it unlogged; report one with `IntegrityException.found(message, owner, cause)`, which logs it once at ERROR. The refusal constants are renamed: `Engine.SECRET_INTEGRITY`, `SecretAdapter.SECRET_INTEGRITY`, `UserExports.SECRET_INTEGRITY`, `OAuthAdapter.CONNECTION_INTEGRITY` and `LEGACY_GRANT_INTEGRITY`; `A2AAdapter.SECRET_UNREADABLE`, an authority or absence failure, is `SECRET_NOT_USABLE` |
| Every native agent taking `agent:request` tasks and offering the task tools, whatever its config | Only an agent whose config sets `acceptTasks: true`, as the standard templates except `minimal` do; a request to any other is refused with `UnsupportedException` (`AgentAdapter.TASKS_NOT_ACCEPTED`), so an agent created with an inline config that receives requests adds the key ([AGENT_TASKS.md](AGENT_TASKS.md) §2) |

## Upgrading from 0.10.0

| 0.10.0 | 0.11.0 |
|--------|--------|
| `user.workspaceRoot()` with keys from `WorkspaceRoot.parseStringPath("w/...")` | `user.workspace()` with a path inside `w` from `CoviaPath.parse` (see User data) |
| `workspaceRoot().write` creating missing levels | `createPath` for them first, in the same transaction |
| `VenueState.migrate(adapters)`, `migrate()` | `migrate(SecretStore.keys(venueKeyPair), adapters)`, `migrate(keys)` |
| The engine publishing and flushing its host in the background | Whoever opens the host starts `host.autoSync` and `host.autoFlush` (see "A venue on your own host"); `VenueServer` does |
| `new Engine(config, application, keyPair)` | `application.mount(keyPair, config)`; `Engine`'s constructors are no longer public |
| `CoviaApplication.open`, `create` or `connect` | Open or create the `LatticeHost` yourself, then `host.addApplication(new CoviaApplication(host))`, or `(host, clock)` (see Time); each venue brings its key to `mount(keyPair, config)` |
| `CoviaApplication.CANNOT_SIGN` | `CoviaApplication.NOT_MOUNTED`, for a venue that is not mounted |
| Several engines in turn over one application | Close (or `unmount`) the venue's engine, then mount it again |
| Closing the engine, then the host | Close the application (or the engine), then the host |
| `AuthMiddleware.withTransportGrants(ctx, ucans[, verifier])` | `engine.withTransportGrants(ctx, ucans)`, which verifies with the venue's DID verifier and clock |
| An operation refusing with a JDK exception (`IllegalArgumentException`, `IllegalStateException`, `UnsupportedOperationException` or a plain `RuntimeException`), whose message reached the caller | Only a `CoviaException`'s message reaches the caller: anything else escaping an adapter is that adapter's fault, reported by its type without its text. Refuse with a `CoviaException` subtype, such as `InvalidInputException` ([ERRORS.md](ERRORS.md)) |

## Upgrading from 0.9.x

0.10.0 moves stored values to a new schema that 0.9.x cannot read. Keep the
state from before the upgrade if you may need to go back; see
[MIGRATE.md](MIGRATE.md). Recompile against 0.10.0. Some changes compile
unchanged but fail at runtime against jars built for 0.9.x.

| 0.9.x | 0.10.0 |
|-------|--------|
| `Engine` constructors taking a cursor | `new Engine(config, CoviaApplication, keyPair)`, with `CoviaApplication.open(store, keyPair)` or `connect(host, keyPair)` |
| `getRootCursor()` and `User.cursor()` returning `ALatticeCursor` | They return `AForkableCursor`. Source-compatible, but binary-incompatible: recompile |
| `VenueState.fromRoot(cursor, ownerKey)` | `application.venue(ownerKey)`, or `fromRoot(AForkableCursor, AccountKey, signer, VenueContext)` for a standalone copy that reaches the root when you `sync()` it |
| `CoviaAdapter.writePathToCursor`, `CoviaAdapter.parseStringPath` | `user.workspace()` inside `user.transact` (see User data) |
| `WrapperLattice`, `Covia.child`, `Engine.connectDLFSDrive` | Removed |
| A job record's `prev` chain, `Job.getPreviousState` | Gone: a job record is its current state |
| A frame's `conversation` field | `GoalTreeContext.archivedConversation(frame)` |
| `SecretStore.deriveKey`, the `byte[]` `store` and `storeIfAbsent` | `SecretStore.keys(keyPair)` |
| `NodeServer` saving on close | It saves nothing; follow the close order above |
| `engine.removeAdapter` to switch an adapter off | `engine.disableAdapter` |
| Convex 0.8.17, Javalin 7.2.3, MCP Java SDK 2.0.1, Logback 1.6.5 | Convex 0.8.18, Javalin 7.2.4, MCP Java SDK 2.1.0, Logback 1.6.6 |

Javalin 7.2.4's `filename()` for an uploaded file drops any folder part of the
name.
