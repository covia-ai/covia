package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import covia.adapter.AAdapter;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.server.VenueServer;
import io.javalin.util.JavalinBindException;

/** Startup readiness, including work restored before embedder registration (#553). */
public class VenueStartupTest {

	private static final AString OP = Strings.create("v/ops/startup-test/echo");
	private static final Blob RECOVERED_JOB = Blob.fromHex("0553");
	private static final String START_FAILURE = "injected adapter startup failure";
	private static final String HOOK_FAILURE = "injected startup hook failure";

	private static AMap<AString, ACell> config(AKeyPair key, int port) {
		return Maps.of(Config.PORT, port, Config.BIND_ADDRESS, "127.0.0.1",
			Config.STORE, "temp", Config.SEED, key.getSeed().toHexString());
	}

	private static class StartupAdapter extends AAdapter implements AutoCloseable {
		final AtomicInteger starts = new AtomicInteger();
		final AtomicInteger stops = new AtomicInteger();
		final AtomicInteger calls = new AtomicInteger();
		final CountDownLatch closed = new CountDownLatch(1);
		final CompletableFuture<ACell> fired = new CompletableFuture<>();
		boolean recovered;
		boolean failStart;
		/** Lifecycle calls in order, shared between instances to see how they interleave. */
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		String label = "adapter";

		@Override public String getName() { return "startup-test"; }
		@Override public String getDescription() { return "Startup ordering fixture"; }
		@Override protected void installAssets() {
			installAsset("startup-test/echo", Maps.of(Fields.NAME, "Startup echo",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "startup-test:echo",
					Fields.READ_ONLY, false)));
		}
		@Override public void start() {
			starts.incrementAndGet();
			events.add(label + " start");
			assertNotNull(engine.resolveAsset(OP, engine.venueContext()));
			if (failStart) throw new IllegalStateException(START_FAILURE);
		}
		@Override public void stop() {
			stops.incrementAndGet();
			events.add(label + " stop");
		}
		@Override public void recoverJob(Job job) {
			recovered = true;
			assertEquals(0, starts.get(), "recovery precedes autonomous workers");
			job.completeWith(Strings.create("recovered"));
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
				AMap<AString, ACell> metadata, ACell input) {
			assertTrue(recovered, "embedder recovery must precede the overdue fire");
			assertEquals(1, starts.get());
			calls.incrementAndGet();
			fired.complete(input);
			return CompletableFuture.completedFuture(input);
		}
		@Override public void close() {
			events.add(label + " close");
			closed.countDown();
		}
	}

	/** A job a previous run left STARTED: its record and the venue's entry for it, as admission writes them. */
	private static void leaveStarted(Engine engine) {
		AString owner = engine.getDIDString();
		engine.getVenueState().execute(draft -> {
			draft.users().ensure(owner).jobs().create(RECOVERED_JOB, Maps.of(Fields.ID, RECOVERED_JOB, Fields.OP, OP,
				Fields.STATUS, Status.STARTED, Fields.CALLER, owner, Fields.INPUT, Maps.empty()));
			draft.jobIndex().put(RECOVERED_JOB, Maps.of(JobIndex.OWNER, owner));
		});
	}

	@Test
	public void newStoreHookCanUseConfiguredCoviaAndRegisterOperations() {
		AKeyPair key = AKeyPair.generate();
		AMap<AString, ACell> cfg = config(key, 0)
			.assoc(Config.SECRETS, Maps.of("venue", Maps.of("bootstrap", "configured")))
			.assoc(Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", Vectors.of("localhost"))))
			.assoc(Config.MCP, Maps.of("servers", Maps.of("startup",
				Maps.of("url", TestServer.BASE_URL))));
		StartupAdapter adapter = new StartupAdapter();
		VenueServer server = VenueServer.launch(cfg, List.of(), engine -> {
			assertFalse(engine.isStarted());
			RequestContext ctx = engine.venueContext();
			assertEquals("configured", engine.resolveSecret("s/bootstrap", ctx));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/mcp/startup/test_echo"), ctx),
				"configured MCP discovery must finish before application setup");
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, "w/mina/skills/release", Fields.VALUE, Maps.of("version", "new")), ctx)
				.awaitResult(5000);
			engine.registerAdapter(adapter);
			assertNotNull(engine.resolveAsset(OP, ctx));
			engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
				Fields.AGENT_ID, "mina", Fields.CONFIG, Maps.of(Fields.OPERATION, OP)), ctx).awaitResult(5000);
			engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
				Fields.AGENT_ID, "mina", Fields.CONFIG, Maps.of(Fields.OPERATION, OP, "release", "new")), ctx)
				.awaitResult(5000);
			engine.jobs().invokeOperation("v/ops/secret/set",
				Maps.of("name", "bootstrap", "value", "hook", "overwrite", true), ctx).awaitResult(5000);
			assertEquals(0, adapter.starts.get(), "setup operations must not activate workers");
			assertEquals(0, adapter.calls.get(), "configuring an agent must not run it");
			return CompletableFuture.completedFuture(null);
		});
		try {
			Engine engine = server.getEngine();
			assertEquals("hook", engine.resolveSecret("s/bootstrap", engine.venueContext()),
				"configured secrets must not overwrite application setup afterwards");
			assertEquals(Strings.create("new"), RT.getIn(engine.getVenueState().users()
				.user(engine.getDIDString()).agent("mina").getConfig(), "release"));
		} finally {
			server.close();
		}
	}

	@Test
	public void hookCanReplaceDefaultAndItsLiveJobIsNotRecovered() {
		CompletableFuture<ACell> work = new CompletableFuture<>();
		AtomicReference<Job> submitted = new AtomicReference<>();
		StartupAdapter replacement = new StartupAdapter() {
			@Override public String getName() { return "test"; }
			@Override protected void installAssets() {
				installAsset("startup-test/echo", Maps.of(Fields.NAME, "Replacement",
					Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo")));
			}
			@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
					AMap<AString, ACell> meta, ACell input) {
				calls.incrementAndGet();
				return work;
			}
		};
		VenueServer server = VenueServer.launch(config(AKeyPair.generate(), 0), List.of(), engine -> {
			engine.registerAdapter(replacement);
			assertEquals(Strings.create("Replacement"), engine.resolveAsset(OP, engine.venueContext()).meta().get(Fields.NAME));
			submitted.set(engine.jobs().invokeOperation(OP, Maps.empty(), engine.venueContext()));
			assertEquals(Status.STARTED, submitted.get().getStatus());
			assertEquals(0, replacement.starts.get());
			return CompletableFuture.completedFuture(null);
		});
		try {
			assertSame(replacement, server.getEngine().getAdapter("test"));
			assertFalse(replacement.recovered, "recovery must leave a hook's live job alone");
			assertEquals(1, replacement.calls.get());
			assertEquals(Status.STARTED, submitted.get().getStatus());
			work.complete(Strings.create("done"));
			assertEquals(Strings.create("done"), submitted.get().awaitResult(5000));
		} finally {
			server.close();
		}
	}

	@Test
	public void asyncHookCompletesBeforeRecoveryWorkersSchedulesAndListener() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-order");
		CompletableFuture<Void> release = new CompletableFuture<>();
		CompletableFuture<Engine> prepared = new CompletableFuture<>();
		StartupAdapter adapter = new StartupAdapter();
		CompletableFuture<VenueServer> launch = null;
		VenueServer server = null;
		try {
			int port;
			try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
			AMap<AString, ACell> config = config(key, port);
			Engine seed = TestEngine.application(store).mount(key, config).prepare();
			try {
				seed.registerAdapter(new StartupAdapter());
				seed.materialiseBootstrapState();
				leaveStarted(seed);
				seed.gridScheduler().schedule(OP, Strings.create("due"), seed.venueContext(), 1L);
			} finally {
				seed.close();
			}
			launch = VenueServer.launchAsync(config, store, List.of(), engine -> {
				prepared.complete(engine);
				return release.thenRun(() -> engine.registerAdapter(adapter));
			});
			Engine engine = prepared.get(10, TimeUnit.SECONDS);
			assertFalse(engine.isStarted());
			assertFalse(launch.isDone());
			assertEquals(0, adapter.starts.get());
			assertEquals(0, adapter.calls.get());
			assertEquals(1, engine.gridScheduler().list(engine.venueContext()).count());
			assertEquals(Status.STARTED, engine.getVenueState().users().user(engine.getDIDString())
				.jobs().getRecord(RECOVERED_JOB).get(Fields.STATUS));
			assertThrows(ConnectException.class, () -> new Socket(InetAddress.getLoopbackAddress(), port).close(),
				"nothing listens before the venue is ready");
			release.complete(null);
			server = launch.get(10, TimeUnit.SECONDS);
			assertTrue(server.port() > 0);
			assertTrue(engine.isStarted());
			assertTrue(adapter.recovered);
			assertEquals(Strings.create("due"), adapter.fired.get(5, TimeUnit.SECONDS));
			assertEquals(1, adapter.calls.get());
			assertEquals(0, engine.gridScheduler().list(engine.venueContext()).count());
			assertEquals(Status.COMPLETE, engine.getVenueState().users().user(engine.getDIDString())
				.jobs().getRecord(RECOVERED_JOB).get(Fields.STATUS));
		} finally {
			if (server != null) server.close();
			else if (launch != null) launch.cancel(true);
			else store.close();
		}
	}

	@Test
	public void queuedAgentRunsOnceWithConfigAndSkillsAppliedByAsyncHook() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-agent-config");
		AMap<AString, ACell> cfg = config(key, 0);
		Engine seed = TestEngine.application(store).mount(key, cfg).prepare();
		try {
			AString owner = seed.getDIDString();
			Agent agent = TestAgents.ensure(seed.getVenueState().users().ensure(owner),
				"startup-agent", Maps.of(Fields.OPERATION, OP, "release", "old"), null);
			Blob sid = Blob.fromHex("05640001");
			agent.sessions().create(sid, owner, null);
			agent.session(sid).appendPending(Maps.of(Fields.MESSAGE, Maps.of("content", "queued before update")));
		} finally {
			seed.close();
		}
		CompletableFuture<Void> release = new CompletableFuture<>();
		CompletableFuture<Agent> queued = new CompletableFuture<>();
		StartupAdapter adapter = new StartupAdapter() {
			@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
					AMap<AString, ACell> metadata, ACell input) {
				assertEquals(Strings.create("new"), RT.getIn(input, Fields.CONFIG, Strings.create("release")));
				assertEquals(Strings.create("new skills"), engine.resolvePath(Strings.create("w/mina/skills/release"), ctx));
				calls.incrementAndGet();
				fired.complete(input);
				return CompletableFuture.completedFuture(Maps.empty());
			}
		};
		CompletableFuture<VenueServer> launch = VenueServer.launchAsync(cfg, store,
			List.of(), engine -> {
				AString owner = engine.getDIDString();
				Agent agent = engine.getVenueState().users().user(owner).agent("startup-agent");
				engine.registerAdapter(adapter);
				engine.jobs().invokeOperation("v/ops/covia/write",
					Maps.of(Fields.PATH, "w/mina/skills/release", Fields.VALUE, "new skills"), engine.venueContext())
					.awaitResult(5000);
				engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "startup-agent",
					Fields.CONFIG, Maps.of(Fields.OPERATION, OP, "release", "new")), engine.venueContext())
					.awaitResult(5000);
				queued.complete(agent);
				return release;
			});
		VenueServer server = null;
		try {
			Agent agent = queued.get(10, TimeUnit.SECONDS);
			assertTrue(agent.sessions().hasPending());
			assertFalse(adapter.fired.isDone());
			release.complete(null);
			server = launch.get(10, TimeUnit.SECONDS);
			assertNotNull(adapter.fired.get(5, TimeUnit.SECONDS));
			AgentWatch.awaitIdle(server.getEngine(), server.getEngine().getDIDString(), agent);
			assertNull(agent.getError());
			assertEquals(1, adapter.calls.get(), "queued input must run exactly once after setup");
		} finally {
			if (server != null) server.close();
			else launch.cancel(true);
		}
	}

	@Test
	public void failedHookPreservesCauseAndReleasesOwnedStore() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-failure");
		java.io.File file = store.getFile();
		StartupAdapter adapter = new StartupAdapter();
		AtomicReference<Job> hookJob = new AtomicReference<>();
		IllegalStateException failure = new IllegalStateException(HOOK_FAILURE);
		CompletableFuture<VenueServer> launch = VenueServer.launchAsync(config(key, 0), store,
			List.of(), engine -> {
				engine.registerAdapter(adapter);
				hookJob.set(engine.jobs().invokeOperation("v/test/ops/never", Maps.empty(), engine.venueContext()));
				return CompletableFuture.failedFuture(failure);
			});
		assertSame(failure, assertThrows(ExecutionException.class,
			() -> launch.get(10, TimeUnit.SECONDS)).getCause());
		assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
		assertEquals(0, adapter.starts.get());
		assertEquals(Status.PAUSED, hookJob.get().getStatus(), "failed launch must suspend work started by the hook");
		try (EtchStore reopened = EtchStore.create(file)) {
			assertNotNull(reopened);
		}
	}

	/**
	 * An Error, such as running out of memory in the upgrade, closes the store
	 * like any failure: an embedder in this process can open it again, or put
	 * its copy back. The error reaches the caller as it was thrown.
	 */
	@Test
	public void anErrorWhileStartingReleasesTheStore() throws Exception {
		EtchStore store = TestTemp.etch("startup-error");
		java.io.File file = store.getFile();
		OutOfMemoryError failure = new OutOfMemoryError("injected");
		VenueClock failing = new VenueClock() {
			@Override public CVMLong get() { throw failure; }
			@Override public Future<?> schedule(long delayMillis, Runnable task) { throw failure; }
		};
		assertSame(failure, assertThrows(OutOfMemoryError.class,
			() -> VenueServer.launch(config(AKeyPair.generate(), 0), store, List.of(), null, failing)));
		assertReleased(file);
	}

	@Test
	public void aRefusedSettingReleasesTheStore() throws Exception {
		AMap<AString, ACell> cfg = config(AKeyPair.generate(), 0);
		// The first is refused once the engine is up, the second before anything is.
		List<AMap<AString, ACell>> refused = List.of(
			cfg.assoc(Config.AUTH, Maps.of("oauth", Maps.of("provider", Maps.of("enabled", true)))),
			cfg.assoc(Config.PORT, Strings.create("not a port")));
		for (AMap<AString, ACell> bad : refused) {
			EtchStore store = TestTemp.etch("startup-refused");
			java.io.File file = store.getFile();
			assertThrows(ConfigurationException.class, () -> VenueServer.launch(bad, store));
			assertReleased(file);
		}
	}

	/** An Error from one part of a failed launch's cleanup leaves the rest to be done, and is reported with the failure. */
	@Test
	public void anErrorWhileCleaningUpStillReleasesTheStore() throws Exception {
		EtchStore store = TestTemp.etch("startup-cleanup-error");
		java.io.File file = store.getFile();
		IllegalStateException failure = new IllegalStateException(HOOK_FAILURE);
		LinkageError cleanup = new LinkageError("injected");
		StartupAdapter adapter = new StartupAdapter() {
			@Override public void close() {
				boolean first = closed.getCount() > 0;
				super.close();
				if (first) throw cleanup;
			}
		};
		assertSame(failure, assertThrows(IllegalStateException.class,
			() -> VenueServer.launch(config(AKeyPair.generate(), 0), store, List.of(), engine -> {
				engine.registerAdapter(adapter);
				throw failure;
			})));
		assertTrue(List.of(failure.getSuppressed()).contains(cleanup));
		assertReleased(file);
	}

	/** Refused before the store is upgraded, and before the hook, which precedes recovery. */
	@Test
	public void aTakenPortIsRefusedBeforeTheStoreIsUpgraded() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-port-taken");
		java.io.File file = store.getFile();
		long stored = VenueState.CURRENT_VERSION - 1;
		storeAtVersion(store, key, stored);
		AtomicInteger prepared = new AtomicInteger();
		try (ServerSocket taken = new ServerSocket(0)) {
			assertThrows(JavalinBindException.class, () -> VenueServer.launch(
				config(key, taken.getLocalPort()), store, List.of(), engine -> {
					prepared.incrementAndGet();
					return CompletableFuture.completedFuture(null);
				}));
		}
		assertEquals(0, prepared.get());
		try (EtchStore reopened = EtchStore.create(file)) {
			assertEquals(stored, VenueState.peekVersions(reopened, key.getAccountKey()).orElseThrow().venue());
		}
	}

	/** Each server answers only once both have been asked, so contacting one after the other would fail. */
	@Test
	public void configuredMcpServersAreContactedTogether() throws Exception {
		CountDownLatch asked = new CountDownLatch(2);
		AtomicInteger together = new AtomicInteger();
		HttpServer[] servers = {HttpServer.create(), HttpServer.create()};
		AMap<AString, ACell> specs = Maps.empty();
		try {
			for (int i = 0; i < servers.length; i++) {
				AtomicInteger requests = new AtomicInteger();
				servers[i].bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
				servers[i].createContext("/", exchange -> {
					if (requests.getAndIncrement() == 0) {
						asked.countDown();
						try {
							if (asked.await(5, TimeUnit.SECONDS)) together.incrementAndGet();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}
					exchange.sendResponseHeaders(503, -1);
					exchange.close();
				});
				servers[i].start();
				specs = specs.assoc(Strings.create("server" + i),
					Maps.of("url", "http://localhost:" + servers[i].getAddress().getPort()));
			}
			AMap<AString, ACell> cfg = config(AKeyPair.generate(), 0)
				.assoc(Config.STORE, Strings.create("memory"))
				.assoc(Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", Vectors.of("localhost"))))
				.assoc(Config.MCP, Maps.of("servers", specs));
			VenueServer.launch(cfg).close();
			assertEquals(servers.length, together.get());
		} finally {
			for (HttpServer server : servers) server.stop(0);
		}
	}

	/** Saves a venue with nothing in it but the schema version an older one left. */
	private static void storeAtVersion(EtchStore store, AKeyPair key, long version) throws Exception {
		CoviaApplication application = TestEngine.application(store, key);
		application.venue(key.getAccountKey()).cursor().set(convex.core.data.Index.<convex.core.data.Keyword, ACell>none()
			.assoc(covia.lattice.Covia.VERSION, CVMLong.create(version)));
		application.sync();
		application.host().sync();
		application.host().flush();
	}

	private static void assertReleased(java.io.File file) throws Exception {
		try (EtchStore reopened = EtchStore.create(file)) {
			assertNotNull(reopened);
		}
	}

	/**
	 * Covia's upgrade is saved before the launch hook runs, so a hook that
	 * fails leaves an upgraded store: an embedder going back to an older version
	 * needs its copy from before the launch. The next launch carries on.
	 */
	@Test
	public void aFailedHookLeavesTheStoreUpgraded() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-hook-upgraded");
		java.io.File file = store.getFile();
		storeAtVersion(store, key, VenueState.CURRENT_VERSION - 1);

		IllegalStateException failure = new IllegalStateException(HOOK_FAILURE);
		assertSame(failure, assertThrows(IllegalStateException.class, () -> VenueServer.launch(config(key, 0), store,
			List.of(), engine -> { throw failure; })));
		EtchStore reopened = EtchStore.create(file);
		assertEquals(VenueState.CURRENT_VERSION,
			VenueState.peekVersions(reopened, key.getAccountKey()).orElseThrow().venue());
		VenueServer server = VenueServer.launch(config(key, 0), reopened);
		try {
			assertTrue(server.getEngine().isStarted());
		} finally {
			server.close();
		}
	}

	/**
	 * VenueServer prepares with the start-up adapters, so a built-in adapter's
	 * newer state refuses the start inside the venue's start-up transaction:
	 * the venue's own 0 → 1 step and identity are discarded with it.
	 */
	@Test
	public void launchRefusesNewerAdapterStateWithTheStoreUntouched() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-newer-adapter");
		java.io.File file = store.getFile();
		CoviaApplication application = TestEngine.application(store, key);
		long supported = new covia.adapter.TestAdapter().stateVersion();
		application.venue(key.getAccountKey()).cursor().set(convex.core.data.Index.<convex.core.data.Keyword, ACell>none()
			.assoc(covia.lattice.Covia.ADAPTERS, Maps.of("test", Maps.of("users", Maps.empty())))
			.assoc(covia.lattice.Covia.ADAPTER_VERSIONS, Maps.of("test", supported + 1)));
		application.sync();
		application.host().sync();
		application.host().flush();
		ACell before = store.getRootData();

		RuntimeException failure = assertThrows(RuntimeException.class,
			() -> VenueServer.launch(config(key, 0), store, List.of(), null));
		Throwable cause = failure;
		while (cause != null && !(cause instanceof UnsupportedVersionException)) cause = cause.getCause();
		UnsupportedVersionException refused = assertInstanceOf(UnsupportedVersionException.class, cause);
		assertEquals("test", refused.adapter());
		assertEquals(supported + 1, refused.stored());
		assertEquals(supported, refused.supported());
		try (EtchStore reopened = EtchStore.create(file)) {
			assertEquals(before, reopened.getRootData(), "the refused start wrote nothing");
		}
	}

	@Test
	public void cancellationDuringHookClosesResourcesWithoutStartingWorkers() throws Exception {
		AKeyPair key = AKeyPair.generate();
		EtchStore store = TestTemp.etch("startup-cancel");
		StartupAdapter adapter = new StartupAdapter();
		CompletableFuture<Void> hook = new CompletableFuture<>();
		CompletableFuture<Engine> prepared = new CompletableFuture<>();
		AtomicReference<Job> hookJob = new AtomicReference<>();
		CompletableFuture<VenueServer> launch = VenueServer.launchAsync(config(key, 0), store,
			List.of(), engine -> {
				engine.registerAdapter(adapter);
				hookJob.set(engine.jobs().invokeOperation("v/test/ops/never", Maps.empty(), engine.venueContext()));
				prepared.complete(engine);
				return hook;
			});
		try {
			Engine engine = prepared.get(10, TimeUnit.SECONDS);
			assertTrue(launch.cancel(true));
			assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
			// The engine is marked closing before it closes its adapters.
			assertTrue(engine.isClosing(), "Engine was not closed");
			assertEquals(0, adapter.starts.get());
			assertEquals(Status.PAUSED, hookJob.get().getStatus(), "cancelled launch must suspend hook work");
			assertFalse(hook.isDone(), "the embedder owns the supplied stage");
		} finally {
			launch.cancel(true);
		}
	}

	@Test
	public void embeddedLaunchUsesSharedRecoveryBeforeActivationAndKeepsHostStoreOpen() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-startup")) {
			AMap<AString, ACell> config = config(key, 0);
			CoviaApplication application = TestEngine.application(store);
			Engine seed = application.mount(key, config).prepare();
			seed.registerAdapter(new StartupAdapter());
			seed.materialiseBootstrapState();
			leaveStarted(seed);
			seed.gridScheduler().schedule(OP, Strings.create("embedded due"), seed.venueContext(), 1L);
			seed.close();

			Engine engine = application.mount(key, config);
			StartupAdapter adapter = new StartupAdapter();
			CompletableFuture<Void> release = new CompletableFuture<>();
			CompletableFuture<Void> inHook = new CompletableFuture<>();
			try {
				CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
					assertSame(engine, prepared);
					assertNotNull(prepared.getAdapter("agent"));
					assertFalse(prepared.isStarted());
					inHook.complete(null);
					return release.thenRun(() -> prepared.registerAdapter(adapter));
				});
				inHook.get(10, TimeUnit.SECONDS);
				assertFalse(ready.isDone());
				assertEquals(0, adapter.calls.get());
				assertEquals(Engine.START_DURING_LAUNCH,
					assertThrows(IllegalStateException.class, engine::start).getMessage());
				assertEquals(Engine.LAUNCH_ALREADY_CLAIMED,
					assertThrows(IllegalStateException.class, engine::launchAsync).getMessage());
				release.complete(null);
				assertSame(engine, ready.get(10, TimeUnit.SECONDS));
				assertTrue(adapter.recovered);
				// No update timer runs here: the embedder steps the application.
				application.update().get(10, TimeUnit.SECONDS);
				assertEquals(Strings.create("embedded due"), adapter.fired.get(5, TimeUnit.SECONDS));
				assertEquals(Status.COMPLETE, engine.getVenueState().users().user(engine.getDIDString())
					.jobs().getRecord(RECOVERED_JOB).get(Fields.STATUS));
			} finally {
				engine.close();
			}
			// Engine borrows the application/host/store, unlike VenueServer's adopted store.
			application.host().flush();
			Engine probe = application.mount(key, config).prepare();
			try {
				assertSame(probe, probe.launch());
				assertNotNull(probe.resolveAsset(Strings.create("v/ops/covia/read"), probe.venueContext()));
			} finally {
				probe.close();
			}
		}
	}

	@Test
	public void embeddedLaunchFailureReleasesWorkersButKeepsCallerStore() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-failure")) {
			CoviaApplication application = TestEngine.application(store);
			Engine engine = application.mount(key, config(key, 0));
			StartupAdapter adapter = new StartupAdapter();
			IllegalStateException failure = new IllegalStateException(HOOK_FAILURE);
			try {
				assertSame(failure, assertThrows(IllegalStateException.class, () -> engine.launch(prepared -> {
					prepared.registerAdapter(adapter);
					return CompletableFuture.failedFuture(failure);
				})));
				assertEquals(0, adapter.starts.get());
				assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
				assertThrows(IllegalStateException.class, engine::launch);
			} finally {
				engine.close();
			}
			application.host().flush();
		}
	}

	@Test
	public void launchEndedAfterRecoverySuspendsRecoveredJobsBeforeClosingAdapters() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-recovered-failure")) {
			CoviaApplication application = TestEngine.application(store);
			Engine engine = application.mount(key, config(key, 0));
			AtomicInteger suspended = new AtomicInteger();
			CompletableFuture<CompletableFuture<Engine>> launch = new CompletableFuture<>();
			StartupAdapter adapter = new StartupAdapter() {
				// Ends the launch between recovery and activation.
				@Override public void recoverJob(Job job) {
					recovered = true;
					launch.join().cancel(true);
				}
				@Override public void suspendJob(Job job) {
					assertEquals(1, closed.getCount(), "suspend before adapter resources close");
					suspended.incrementAndGet();
					super.suspendJob(job);
				}
			};
			try {
				CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
					prepared.registerAdapter(adapter);
					leaveStarted(prepared);
					return launch.thenRun(() -> {});
				});
				launch.complete(ready);
				assertThrows(java.util.concurrent.CancellationException.class, () -> ready.get(10, TimeUnit.SECONDS));
				assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
				assertTrue(adapter.recovered);
				assertEquals(1, suspended.get());
				assertEquals(0, adapter.starts.get());
				assertTrue(engine.isClosing());
				assertNotEquals(Status.STARTED, engine.getVenueState().users().user(engine.getDIDString())
					.jobs().getRecord(RECOVERED_JOB).get(Fields.STATUS));
			} finally {
				engine.close();
			}
			application.host().flush();
		}
	}

	@Test
	public void cancellingEmbeddedLaunchReleasesHookWaitWithoutOwningHookOrStore() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-cancel")) {
			CoviaApplication application = TestEngine.application(store);
			Engine engine = application.mount(key, config(key, 0));
			StartupAdapter adapter = new StartupAdapter();
			CompletableFuture<Void> hook = new CompletableFuture<>();
			CompletableFuture<Void> inHook = new CompletableFuture<>();
			CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
				prepared.registerAdapter(adapter);
				inHook.complete(null);
				return hook;
			});
			try {
				inHook.get(10, TimeUnit.SECONDS);
				assertTrue(ready.cancel(true));
				assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
				assertEquals(0, adapter.starts.get());
				assertFalse(hook.isDone());
			} finally {
				engine.close();
			}
			application.host().flush();
		}
	}

	@Test
	public void aCancelledLaunchNeverActivatesWhileTheCallersCallbackRuns() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-cancel-callback")) {
			Engine engine = TestEngine.application(store).mount(key, config(key, 0));
			StartupAdapter adapter = new StartupAdapter();
			CompletableFuture<Void> hook = new CompletableFuture<>();
			CompletableFuture<Void> inHook = new CompletableFuture<>();
			CompletableFuture<Void> inCallback = new CompletableFuture<>();
			CompletableFuture<Void> callbackMayEnd = new CompletableFuture<>();
			CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
				prepared.registerAdapter(adapter);
				inHook.complete(null);
				return hook;
			});
			// The future runs the newest callback first, so this one holds up the engine's own
			ready.whenComplete((launched, failure) -> {
				inCallback.complete(null);
				callbackMayEnd.join();
			});
			try {
				inHook.get(10, TimeUnit.SECONDS);
				Thread.startVirtualThread(() -> ready.cancel(true));
				inCallback.get(10, TimeUnit.SECONDS);
				hook.complete(null);
				assertTrue(adapter.closed.await(5, TimeUnit.SECONDS));
				assertEquals(0, adapter.starts.get(), "the launch was cancelled before it reached activation");
			} finally {
				callbackMayEnd.complete(null);
				engine.close();
			}
		}
	}

	@Test
	public void closingEmbeddedEngineReleasesPendingLaunch() throws Exception {
		AKeyPair key = AKeyPair.generate();
		try (EtchStore store = TestTemp.etch("embedded-close")) {
			Engine engine = TestEngine.application(store).mount(key, config(key, 0));
			CompletableFuture<Void> inHook = new CompletableFuture<>();
			CompletableFuture<Engine> ready = engine.launchAsync(prepared -> {
				inHook.complete(null);
				return new CompletableFuture<>();
			});
			try {
				inHook.get(10, TimeUnit.SECONDS);
			} finally {
				engine.close();
			}
			assertThrows(java.util.concurrent.CancellationException.class,
				() -> ready.get(10, TimeUnit.SECONDS));
			assertFalse(engine.isStarted());
		}
	}

	@Test
	public void failedRuntimeWorkerStartRestoresPreviousAdapter() {
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			StartupAdapter original = new StartupAdapter();
			original.label = "original";
			engine.registerAdapter(original);
			StartupAdapter replacement = new StartupAdapter();
			replacement.label = "replacement";
			replacement.events = original.events;
			replacement.failStart = true;
			assertEquals(START_FAILURE, assertThrows(IllegalStateException.class,
				() -> engine.registerAdapter(replacement)).getMessage());
			assertSame(original, engine.getAdapter(original.getName()));
			assertEquals(0, replacement.closed.getCount());
			assertEquals(1, original.closed.getCount());
			assertNotNull(engine.resolveAsset(OP, engine.venueContext()));
			// The original stops before its replacement starts, and runs again only once that is closed.
			assertEquals(List.of("original start", "original stop", "replacement start", "replacement close", "original start"),
				original.events);
		} finally {
			engine.close();
		}
	}

	@Test
	public void replacedAdapterStopsBeforeItsReplacementStarts() {
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			StartupAdapter original = new StartupAdapter();
			original.label = "original";
			engine.registerAdapter(original);
			StartupAdapter replacement = new StartupAdapter();
			replacement.label = "replacement";
			replacement.events = original.events;
			engine.registerAdapter(replacement);
			assertSame(replacement, engine.getAdapter(original.getName()));
			assertEquals(List.of("original start", "original stop", "replacement start", "original close"), original.events);
		} finally {
			engine.close();
		}
	}

	@Test
	public void adapterWorkersStopAndStartOnlyOnAStartedEngine() throws Exception {
		Engine prepared = TestEngine.application().mount(AKeyPair.generate(), Maps.empty()).prepare();
		try {
			Engine.addDemoAssets(prepared);
			StartupAdapter adapter = new StartupAdapter();
			prepared.registerAdapter(adapter);
			prepared.disableAdapter(adapter.getName());
			prepared.enableAdapter(adapter.getName());
			assertEquals(List.of(), adapter.events, "a prepared engine runs no workers to stop or start");
			prepared.start();
			assertEquals(List.of("adapter start"), adapter.events);
		} finally {
			prepared.close();
		}
	}

	@Test
	public void runtimeRegistrationAndEnableStartWorkers() {
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			StartupAdapter adapter = new StartupAdapter();
			engine.registerAdapter(adapter);
			assertEquals(1, adapter.starts.get());
			engine.disableAdapter(adapter.getName());
			assertEquals(1, adapter.stops.get(), "disabling stops the workers");
			engine.enableAdapter(adapter.getName());
			assertEquals(2, adapter.starts.get());
			assertEquals(List.of("adapter start", "adapter stop", "adapter start"), adapter.events);
			assertEquals(1, adapter.closed.getCount(), "disabling keeps the instance");
		} finally {
			engine.close();
		}
	}
}
