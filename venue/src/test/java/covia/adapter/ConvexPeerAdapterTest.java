package covia.adapter;

import static covia.adapter.ConvexPeerAdapter.*;
import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.api.Convex;
import convex.api.ConvexLocal;
import convex.auth.ucan.Capability;
import convex.core.Result;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AccountKey;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.init.Init;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.agent.Skills;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.venue.Cancellation;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class ConvexPeerAdapterTest {
	private static final String STATUS = "convex-peer/status";
	private static final String START = "convex-peer/start";
	private static final String STOP = "convex-peer/stop";
	private static final String QUERY = "convex/query";
	private static final String TRANSACT = "convex/transact";
	private static final ACell SUM = Maps.of(Fields.SOURCE, "(+ 20 22)");
	private static final AMap<AString, ACell> LOCAL = Maps.of(Fields.PEER, "local");

	private static RequestContext agent(Engine engine, AString ability) {
		return RequestContext.ofAgent(engine.getDIDString(), Strings.create("operator")).withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops/convex-peer/"), Abilities.INVOKE),
			Capability.create(Strings.create(engine.getDIDString() + "/" + NAME), ability)));
	}

	private static ACell run(Engine engine, String op, ACell input, RequestContext ctx) throws Exception {
		return engine.jobs().invokeInternal("v/ops/" + op, input, ctx).get(15, TimeUnit.SECONDS);
	}

	private static ACell status(Engine engine) throws Exception {
		return run(engine, STATUS, Maps.empty(), agent(engine, Abilities.CONVEX_PEER_READ));
	}

	private static Throwable refused(Engine engine, String op, ACell input, RequestContext ctx) {
		return assertThrows(ExecutionException.class, () -> run(engine, op, input, ctx)).getCause();
	}

	@Test void offByDefaultAndAuthorityIsScoped() throws Exception {
		Engine engine = TestEngine.ENGINE;
		RequestContext reader = agent(engine, Abilities.CONVEX_PEER_READ);
		RequestContext manager = agent(engine, Abilities.CONVEX_PEER_MANAGE);
		var skill = Skills.resolveRef(engine, engine.venueContext(), Strings.create("v/skills/convex/convex-peer"));
		assertNotNull(skill);
		assertEquals(Vectors.of("v/ops/" + STATUS, "v/ops/" + START, "v/ops/" + STOP), skill.toolOps());
		assertEquals(Maps.of(CONFIGURED, false, RUNNING, false), status(engine));
		assertInstanceOf(AuthException.class, refused(engine, STATUS, Maps.empty(), manager));
		assertInstanceOf(AuthException.class, refused(engine, START, Maps.empty(), reader));
		assertInstanceOf(AuthException.class, refused(engine, STATUS, Maps.empty(), agent(engine, Abilities.P2P_READ)));
		assertInstanceOf(UnsupportedException.class, refused(engine, START, Maps.empty(), manager));
		assertEquals(ConvexAdapter.LOCAL_NOT_SELECTED,
			refused(engine, QUERY, Maps.of(Fields.PEER, "local", Fields.SOURCE, "42"), engine.venueContext()).getMessage());
	}

	@Test void settingsAreExplicitAndCheckedBeforeLaunch() {
		var peer = new ConvexPeerAdapter();
		peer.configure(Maps.of(TEST_NETWORK, true), true);
		peer.configure(Maps.of(TEST_NETWORK, true, Fields.PORT, 0L), true);
		peer.configure(Maps.of("typo", true), false);
		assertThrows(ConfigurationException.class, () -> peer.configure(Maps.of("typo", true), true));
		for (Object bad : new Object[] {-1L, 65536L, "18888", 1.5}) {
			assertThrows(ConfigurationException.class, () -> peer.configure(Maps.of(TEST_NETWORK, true, Fields.PORT, bad), false));
		}
		assertThrows(ConfigurationException.class, () -> peer.configure(Maps.of(TEST_NETWORK, "true"), false));
		assertThrows(ConfigurationException.class, () -> peer.configure(Maps.of(Fields.PORT, 0L), false));
		assertThrows(ConfigurationException.class, () -> peer.configure(Maps.of(TEST_NETWORK, true, GENESIS_KEY, "abc"), false));
	}

	/** Cancel the turn while the lifecycle lock is held. Only the worker can settle the
	 * Job, so once it finishes we know it has crossed the lock and checked cancellation. */
	private static void cancelQueuedChange(Engine engine, String operation, ACell input) {
		var turn = new Cancellation();
		var manager = agent(engine, Abilities.CONVEX_PEER_MANAGE).withCancellation(turn);
		Job job;
		synchronized (engine.findAdapter(ConvexPeerAdapter.class)) {
			job = engine.jobs().invokeOperation("v/ops/" + operation, input, manager);
			assertEquals(Status.STARTED, job.getStatus());
			turn.cancel("withdraw peer change");
		}
		assertThrows(JobFailedException.class, () -> job.awaitResult(10000));
		assertEquals(Status.CANCELLED, job.getStatus());
	}

	@IntegrationTest @Test void venueAgentManagesOnlyTheSelectedNetwork() throws Exception {
		AMap<AString, ACell> settings = Maps.of(TEST_NETWORK, true);
		Engine engine = Engine.createTemp(Maps.of(Config.ADAPTERS, Maps.of(NAME, settings, "convex", LOCAL)));
		try {
			Engine.addDemoAssets(engine);
			RequestContext manager = agent(engine, Abilities.CONVEX_PEER_MANAGE);
			RequestContext owner = engine.venueContext();
			ACell initial = status(engine);
			assertEquals(CVMBool.TRUE, RT.getIn(initial, RUNNING));
			assertNull(RT.getIn(initial, Fields.PORT));
			assertEquals(CVMLong.ZERO, RT.getIn(initial, INBOUND));
			assertEquals(64, RT.getIn(initial, PEER_KEY).toString().length());
			ACell network = RT.getIn(initial, NETWORK_ID);
			assertEquals(64, network.toString().length());
			ACell confirm = Maps.of(DISCARD_NETWORK, network);
			convex.peer.Server original;
			try (var client = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
				original = client.getLocalServer();
				assertNull(original.getHostAddress());
				assertNull(original.getTLSPort());
				assertEquals(original.getPeer().getNetworkID().toHexString(), network.toString());
				assertNotEquals(engine.getAccountKey(), original.getPeerKey());
				assertNull(client.getAddress());
				assertNull(client.getKeyPair());
			}
			assertEquals("42", RT.getIn(run(engine, QUERY, SUM, owner), Fields.RESULT).toString());
			assertInstanceOf(InvalidInputException.class, refused(engine, QUERY,
				Maps.of(Fields.PEER, "127.0.0.1:1", Fields.SOURCE, "42"), owner));
			assertEquals(ConvexAdapter.NO_SIGNER, refused(engine, TRANSACT,
				Maps.of(Fields.ADDRESS, "#11", Fields.SOURCE, "42"), owner).getMessage());
			assertInstanceOf(AuthException.class, refused(engine, STOP, confirm, agent(engine, Abilities.CONVEX_PEER_READ)));
			assertInstanceOf(InvalidInputException.class, refused(engine, STOP, Maps.empty(), manager));
			assertThrows(ConfigurationException.class, () -> engine.configureAdapter(NAME, Maps.empty()));
			engine.configureAdapter(NAME, settings);
			run(engine, START, Maps.empty(), manager);
			assertEquals(network, RT.getIn(status(engine), NETWORK_ID));
			cancelQueuedChange(engine, STOP, confirm);
			assertTrue(original.isLive());
			assertEquals(network, RT.getIn(status(engine), NETWORK_ID));
			assertEquals(Maps.of(RUNNING, false), engine.jobs().invokeOperation("v/ops/" + STOP, confirm, manager).awaitResult(15000));
			assertFalse(original.isRunning());
			cancelQueuedChange(engine, START, Maps.empty());
			assertEquals(Maps.of(CONFIGURED, true, RUNNING, false), status(engine));
			assertInstanceOf(UnavailableException.class, refused(engine, QUERY, SUM, owner));
			assertEquals(Maps.of(RUNNING, true), engine.jobs().invokeOperation("v/ops/" + START, Maps.empty(), manager).awaitResult(15000));
			assertNotEquals(network, RT.getIn(status(engine), NETWORK_ID));
			assertInstanceOf(InvalidInputException.class, refused(engine, STOP, confirm, manager));
			ACell replacement = RT.getIn(status(engine), NETWORK_ID);
			assertTrue(engine.disableAdapter(NAME));
			assertInstanceOf(UnavailableException.class, refused(engine, QUERY, SUM, owner));
			assertTrue(engine.enableAdapter(NAME));
			assertNotEquals(replacement, RT.getIn(status(engine), NETWORK_ID));
			run(engine, STOP, Maps.of(DISCARD_NETWORK, RT.getIn(status(engine), NETWORK_ID)), manager);
			engine.configureAdapter(NAME, Maps.empty());
			assertEquals(Maps.of(CONFIGURED, false, RUNNING, false), status(engine));
			assertInstanceOf(UnsupportedException.class, refused(engine, START, Maps.empty(), manager));
		} finally {
			engine.close();
		}
	}

	private static Engine ledger(AKeyPair signer) {
		ACell settings = Maps.of(TEST_NETWORK, true, GENESIS_KEY, signer.getAccountKey().toHexString());
		Engine engine = Engine.createTemp(Maps.of(Config.ADAPTERS, Maps.of(NAME, settings, "convex", LOCAL)));
		Engine.addDemoAssets(engine);
		return engine;
	}

	private static Job submit(Engine engine, AKeyPair signer, String source) {
		return engine.jobs().invokeOperation("v/ops/" + TRANSACT, Maps.of(Fields.ADDRESS, Init.GENESIS_ADDRESS.toString(),
			Fields.SOURCE, source, Fields.SEED, signer.getSeed().toHexString()), engine.venueContext());
	}

	private static ACell lookup(Engine engine, String source) throws Exception {
		return RT.getIn(run(engine, QUERY, Maps.of(Fields.ADDRESS, Init.GENESIS_ADDRESS.toString(),
			Fields.SOURCE, source), engine.venueContext()), Fields.VALUE);
	}

	/** Run the JSON examples as published, including the parent-to-child discovery path. */
	private static ACell example(Engine engine, String path) throws Exception {
		var skill = Skills.resolveRef(engine, engine.venueContext(), Strings.create(path));
		assertTrue(skill.toolOps().contains(Strings.create("v/ops/" + QUERY)), path);
		String json = skill.body().split("```json\n", 2)[1].split("\n```", 2)[0];
		ACell answer = run(engine, QUERY, JSON.parse(json), engine.venueContext());
		assertNull(RT.getIn(answer, Fields.ERROR_CODE), () -> path + " " + answer);
		assertNull(RT.getIn(answer, ConvexAdapter.K_HINT));
		return RT.getIn(answer, Fields.VALUE);
	}

	@IntegrationTest @Test void publishedGuidesWorkOnAnUnmodifiedLedger() throws Exception {
		AKeyPair signer = AKeyPair.generate();
		Engine engine = ledger(signer);
		try {
			String parent = "v/skills/convex/convex";
			var skill = Skills.resolveRef(engine, engine.venueContext(), Strings.create(parent));
			assertEquals(CVMLong.create(42), example(engine, parent));
			assertEquals(Vectors.of("v/skills/convex-guides"), skill.skillsets());
			String guide = skill.skillsets().get(0) + "/convex-";
			assertEquals(CVMLong.create(42), example(engine, guide + "lisp"));
			var sender = RT.ensureVector(example(engine, guide + "accounts"));
			assertEquals(Strings.create(signer.getAccountKey().toString()), sender.get(1));
			var transfer = RT.ensureVector(example(engine, guide + "transfers"));
			assertEquals(sender.get(2), transfer.get(0));
			assertEquals(CVMBool.TRUE, transfer.get(1));
			assertEquals(CVMBool.FALSE, transfer.get(2));
			var cns = RT.ensureVector(example(engine, guide + "cns"));
			assertNotNull(cns.get(0));
			assertEquals(cns.get(0), RT.ensureVector(cns.get(1)).get(0));
			assertEquals(CVMLong.ONE, example(engine, guide + "actors"));
			assertEquals(Vectors.of(0L, 1000L, 1000L), example(engine, guide + "tokens"));
			assertEquals(sender, example(engine, guide + "accounts"));

			ACell missing = run(engine, QUERY, Maps.of(Fields.SOURCE, "(*registry*/read 'missing.name)"), engine.venueContext());
			assertEquals(Strings.create("nil"), RT.getIn(missing, Fields.RESULT));
			assertNull(RT.getIn(missing, ConvexAdapter.K_HINT));
			ACell denied = run(engine, QUERY, Maps.of(Fields.SOURCE, "(*registry*/create 'my.name #11 *address*)"), engine.venueContext());
			assertEquals(Strings.create("TRUST"), RT.getIn(denied, Fields.ERROR_CODE));
			assertNotNull(RT.getIn(denied, ConvexAdapter.K_HINT));
			ACell custom = run(engine, QUERY, Maps.of(Fields.SOURCE, "(fail 404 \"absent\")"), engine.venueContext());
			assertEquals(Strings.create("404"), RT.getIn(custom, Fields.ERROR_CODE));
			assertEquals(Strings.create("absent"), RT.getIn(custom, Fields.VALUE));
			assertEquals(ConvexAdapter.CHECK_FAILURE, RT.getIn(custom, ConvexAdapter.K_HINT).toString());
			Job job = submit(engine, signer, "(inc)");
			ACell failed = job.awaitResult(10000);
			assertEquals(Status.COMPLETE, job.getStatus());
			assertEquals(Strings.create("ARITY"), RT.getIn(failed, Fields.ERROR_CODE));
			assertTrue(RT.getIn(failed, ConvexAdapter.K_HINT).toString().endsWith(ConvexAdapter.CHECK_OUTCOME));
		} finally {
			engine.close();
		}
	}

	@IntegrationTest @Test void overlappingTransactionsShareSequencingUntilTheLastReply() throws Exception {
		AKeyPair signer = AKeyPair.generate();
		Engine engine = ledger(signer);
		CompletableFuture<Void> release = new CompletableFuture<>();
		try (var local = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
			submit(engine, signer, "(def tally 0)").awaitResult(10000);
			int count = 8;
			CountDownLatch ready = new CountDownLatch(count);
			CountDownLatch closed = new CountDownLatch(2);
			var connections = new AtomicInteger();
			engine.registerAdapter(new ConvexAdapter() {
				@Override Convex connect(URI endpoint) {
					connections.incrementAndGet();
					return new ConvexLocal(local.getLocalServer(), null, null) {
						@Override public CompletableFuture<Result> transact(ACell code) {
							// Report the selected signer for the second key without submitting it.
							if (code instanceof CVMLong) {
								return CompletableFuture.completedFuture(Result.value(Strings.create(getAccountKey().toHexString())));
							}
							ready.countDown();
							release.join();
							return super.transact(code);
						}
						@Override public void close() { super.close(); closed.countDown(); }
					};
				}
			});
			var jobs = new ArrayList<Job>();
			for (int i = 0; i < count; i++) jobs.add(submit(engine, signer, "(do (def tally (inc tally)) " + i + ")"));
			assertTrue(ready.await(10, TimeUnit.SECONDS));
			assertEquals(1, connections.get());
			AKeyPair other = AKeyPair.generate();
			ACell selected = submit(engine, other, "0").awaitResult(5000);
			assertEquals(other.getAccountKey().toHexString(), RT.getIn(selected, Fields.VALUE).toString());
			assertEquals(2, connections.get());
			release.complete(null);
			for (int i = 0; i < count; i++) {
				ACell result = jobs.get(i).awaitResult(15000);
				assertEquals(CVMLong.create(i), RT.getIn(result, Fields.VALUE), result::toString);
			}
			assertTrue(closed.await(5, TimeUnit.SECONDS));
			assertEquals(CVMLong.create(count), lookup(engine, "tally"));
		} finally { release.complete(null); engine.close(); }
	}

	@IntegrationTest @Test void cancellationWhileConnectingPreventsSubmissionEvenIfConnectIgnoresInterruption() throws Exception {
		AKeyPair signer = AKeyPair.generate();
		Engine engine = ledger(signer);
		CompletableFuture<Void> release = new CompletableFuture<>();
		try (var local = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
			CountDownLatch opening = new CountDownLatch(1), closed = new CountDownLatch(1);
			var submissions = new AtomicInteger();
			engine.registerAdapter(new ConvexAdapter() {
				@Override Convex connect(URI endpoint) {
					opening.countDown();
					release.join();
					return new ConvexLocal(local.getLocalServer(), null, null) {
						@Override public CompletableFuture<Result> transact(ACell code) {
							submissions.incrementAndGet();
							return super.transact(code);
						}
						@Override public void close() { super.close(); closed.countDown(); }
					};
				}
			});
			Job job = submit(engine, signer, "(def cancelled 1)");
			assertTrue(opening.await(5, TimeUnit.SECONDS));
			job.cancel();
			release.complete(null);
			assertTrue(closed.await(5, TimeUnit.SECONDS));
			assertEquals(Status.CANCELLED, job.getStatus());
			assertEquals(0, submissions.get());
		} finally { release.complete(null); engine.close(); }
	}

	@IntegrationTest @Test void cancellingAfterApplicationStopsWaitingWithoutUndoingTheTransaction() throws Exception {
		AKeyPair signer = AKeyPair.generate();
		Engine engine = ledger(signer);
		try (var local = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
			CompletableFuture<Result> applied = new CompletableFuture<>(), withheld = new CompletableFuture<>();
			CountDownLatch closed = new CountDownLatch(1);
			engine.registerAdapter(new ConvexAdapter() {
				@Override Convex connect(URI endpoint) {
					return new ConvexLocal(local.getLocalServer(), null, null) {
						@Override public CompletableFuture<Result> transact(ACell code) {
							super.transact(code).thenAccept(applied::complete);
							return withheld;
						}
						@Override public void close() { super.close(); closed.countDown(); }
					};
				}
			});
			Job job = submit(engine, signer, "(def committed 42)");
			assertFalse(applied.get(10, TimeUnit.SECONDS).isError());
			job.cancel();
			assertTrue(closed.await(5, TimeUnit.SECONDS));
			assertTrue(withheld.isCancelled());
			assertEquals(Status.CANCELLED, job.getStatus());
			assertEquals(CVMLong.create(42), lookup(engine, "committed"));
		} finally { engine.close(); }
	}

	@IntegrationTest @Test void ordinaryClientUsesTheSameLedgerInProcessAndOverLoopback() throws Exception {
		Engine engine = Engine.createTemp(Maps.of(Config.ADAPTERS, Maps.of("convex", LOCAL)));
		convex.peer.Server listening;
		try {
			Engine.addDemoAssets(engine);
			RequestContext ctx = engine.venueContext();
			ACell signer = run(engine, "crypto/generate-key", Maps.of(Fields.KEYRING, true), ctx);
			AccountKey publicKey = assertInstanceOf(AccountKey.class, RT.getIn(signer, "accountKey"));
			ACell key = RT.getIn(signer, Fields.DID);
			engine.configureAdapter(NAME, Maps.of(TEST_NETWORK, true, Fields.PORT, 0L, GENESIS_KEY, publicKey.toHexString()));
			ACell initial = status(engine);
			long port = RT.ensureLong(RT.getIn(initial, Fields.PORT)).longValue();
			assertTrue(port > 0);
			try (var client = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
				listening = client.getLocalServer();
				assertEquals("127.0.0.1", listening.getHostAddress().getAddress().getHostAddress());
				assertNotEquals(publicKey, listening.getPeerKey());
			}
			String address = Init.GENESIS_ADDRESS.toString();
			ACell account = run(engine, QUERY, Maps.of(Fields.PEER, "local", Fields.ADDRESS, address,
				Fields.SOURCE, "[*key* *balance*]"), ctx);
			var values = RT.ensureVector(RT.getIn(account, Fields.VALUE));
			assertEquals(publicKey.toString(), values.get(0).toString());
			assertTrue(RT.ensureLong(values.get(1)).longValue() > 0);
			ACell lookup = Maps.of(Fields.SOURCE, "answer", Fields.ADDRESS, address);
			ACell write = Maps.of(Fields.ADDRESS, address, Fields.SOURCE, "(do (def answer 42) answer)",
				Fields.KEY, key, Fields.PEER, "local");
			ACell result = run(engine, TRANSACT, write, ctx);
			assertEquals("42", RT.getIn(result, Fields.RESULT).toString(), result::toString);
			assertEquals("42", RT.getIn(run(engine, QUERY, lookup, ctx), Fields.RESULT).toString());
			engine.configureAdapter("convex", Maps.of(Fields.PEER, "127.0.0.1:" + port, "anyPeer", true));
			assertEquals("42", RT.getIn(run(engine, QUERY, lookup, ctx), Fields.RESULT).toString());
			assertInstanceOf(InvalidInputException.class, refused(engine, QUERY,
				Maps.of(Fields.PEER, "local", Fields.SOURCE, "42"), ctx));
			run(engine, TRANSACT, Maps.of(Fields.ADDRESS, address, Fields.SOURCE, "(def answer 43)",
				Fields.KEY, key), ctx);
			engine.configureAdapter("convex", LOCAL);
			assertEquals("43", RT.getIn(run(engine, QUERY, lookup, ctx), Fields.RESULT).toString());
			ACell after = status(engine);
			assertEquals(RT.getIn(initial, NETWORK_ID), RT.getIn(after, NETWORK_ID));
			assertTrue(RT.ensureLong(RT.getIn(after, STATE_POSITION)).longValue() > 0);
			assertNotNull(RT.getIn(after, FINALITY_POINT));
			assertNotNull(RT.getIn(after, STATE_TIME));

			// Simulate the Convex server shutting down without a management stop.
			listening.close();
			assertEquals(Maps.of(CONFIGURED, true, RUNNING, false), status(engine));
			assertInstanceOf(UnavailableException.class, refused(engine, QUERY, SUM, ctx));
			run(engine, START, Maps.empty(), ctx);
			ACell fresh = status(engine);
			assertEquals(CVMBool.TRUE, RT.getIn(fresh, RUNNING));
			assertNotEquals(RT.getIn(initial, NETWORK_ID), RT.getIn(fresh, NETWORK_ID));
			assertNotEquals(RT.getIn(initial, PEER_KEY), RT.getIn(fresh, PEER_KEY));
			assertEquals("UNDECLARED", RT.getIn(run(engine, QUERY, lookup, ctx), Fields.ERROR_CODE).toString());
			assertInstanceOf(InvalidInputException.class, refused(engine, STOP,
				Maps.of(DISCARD_NETWORK, RT.getIn(initial, NETWORK_ID)), ctx));
			try (var client = engine.findAdapter(ConvexPeerAdapter.class).connect()) {
				listening = client.getLocalServer();
				assertTrue(listening.isLive());
			}
		} finally {
			engine.close();
		}
		assertFalse(listening.isRunning());
	}
}
