package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.node.NodeConfig;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.test.IntegrationTest;
import covia.utils.NearestNames;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestSignal;

/**
 * The venue's P2P node (covia#587). Off by default on the shared engine;
 * joined venues on loopback for the network behaviour, since that is what is
 * under test.
 */
public class P2PAdapterTest {

	private static final AString PEERS = Strings.create("v/ops/p2p/peers");
	private static final AString CONNECT = Strings.create("v/ops/p2p/connect");
	private static final AString SEND = Strings.create("v/ops/p2p/send");
	private static final long WAIT_MS = 10_000;

	/** A venue that joins on loopback and polls fast, so changes show promptly; it listens only if asked. */
	private static Engine joined(String name, boolean listens) {
		AMap<AString, ACell> p2p = Maps.of("join", true, "pollMs", 50);
		if (listens) p2p = p2p.assoc(Strings.create("port"), RT.cvm(0))
			.assoc(Strings.create("url"), Strings.create("tcp://localhost:0"))
			.assoc(Strings.create("allowPrivateURL"), CVMBool.TRUE);
		return joined(name, p2p);
	}

	private static Engine joined(String name, AMap<AString, ACell> p2p) {
		Engine engine = Engine.createTemp(Maps.of(Config.NAME, name, Config.ADAPTERS, Maps.of("p2p", p2p)));
		Engine.addDemoAssets(engine);
		return engine;
	}

	private static ACell peers(Engine engine) throws Exception {
		return engine.jobs().runOperation(PEERS, Maps.empty(), engine.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS);
	}

	private static AMap<AString, ACell> seed(Engine engine) throws Exception {
		ACell self = RT.getIn(peers(engine), P2PAdapter.K_SELF);
		return Maps.of("did", RT.getIn(self, Fields.DID), "address", RT.getIn(self, P2PAdapter.K_TRANSPORTS, 0));
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> entry(Engine engine, AString did) {
		try {
			AVector<ACell> list = RT.ensureVector(RT.getIn(peers(engine), P2PAdapter.K_PEERS));
			for (long i = 0; i < list.count(); i++) {
				AMap<AString, ACell> peer = (AMap<AString, ACell>) list.get(i);
				if (did.equals(peer.get(Fields.DID))) return peer;
			}
			return null;
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	private static boolean connected(Engine engine, AString did) {
		AMap<AString, ACell> peer = entry(engine, did);
		return peer != null && CVMBool.TRUE.equals(peer.get(P2PAdapter.K_CONNECTED));
	}

	private static P2PAdapter.PeerEvent await(BlockingQueue<P2PAdapter.PeerEvent> events,
			Predicate<P2PAdapter.PeerEvent> wanted, String what) throws InterruptedException {
		long deadline = System.currentTimeMillis() + WAIT_MS;
		long left;
		while ((left = deadline - System.currentTimeMillis()) > 0) {
			P2PAdapter.PeerEvent event = events.poll(left, TimeUnit.MILLISECONDS);
			if (event != null && wanted.test(event)) return event;
		}
		throw new AssertionError("No event: " + what);
	}

	@Test
	public void testOffByDefault() throws Exception {
		ACell result = peers(TestEngine.ENGINE);
		assertEquals(CVMBool.FALSE, RT.getIn(result, P2PAdapter.K_JOINED));
		assertEquals(0, RT.ensureVector(RT.getIn(result, P2PAdapter.K_PEERS)).count());

		ExecutionException refused = assertThrows(ExecutionException.class, () -> TestEngine.ENGINE.jobs()
			.invokeInternal(CONNECT, Maps.of("did", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()),
				"address", "localhost:18888"), TestEngine.ENGINE.venueContext())
			.get(WAIT_MS, TimeUnit.MILLISECONDS));
		assertEquals(P2PAdapter.NOT_JOINED, refused.getCause().getMessage());
	}

	@Test
	public void testRequiresVenueAuthority() throws Exception {
		Engine engine = TestEngine.ENGINE;
		AString user = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		engine.getVenueState().users().create(user);
		AString resource = Strings.create(engine.getDIDString() + "/" + P2PAdapter.RESOURCE);

		ExecutionException read = assertThrows(ExecutionException.class, () -> engine.jobs()
			.invokeInternal(PEERS, Maps.empty(), RequestContext.of(user)).get(WAIT_MS, TimeUnit.MILLISECONDS));
		assertInstanceOf(AuthException.class, read.getCause());
		assertTrue(read.getCause().getMessage().contains(Abilities.P2P_READ.toString()));
		assertTrue(read.getCause().getMessage().contains(resource.toString()));

		ExecutionException connect = assertThrows(ExecutionException.class, () -> engine.jobs()
			.invokeInternal(CONNECT, Maps.of("did", user, "address", "localhost:18888"), RequestContext.of(user))
			.get(WAIT_MS, TimeUnit.MILLISECONDS));
		assertInstanceOf(AuthException.class, connect.getCause());
		assertTrue(connect.getCause().getMessage().contains(Abilities.P2P_MANAGE.toString()));
		Throwable send = refused(engine, Maps.empty(), RequestContext.of(user));
		assertInstanceOf(AuthException.class, send);
		assertTrue(send.getMessage().contains(Abilities.P2P_SEND.toString()));
		assertTrue(send.getMessage().contains(resource.toString()));
	}

	@Test
	public void testConfiguration() {
		P2PAdapter.Settings off = P2PAdapter.parse(null, true);
		assertFalse(off.join());
		assertFalse(off.listens(), "no port means no listener");
		assertTrue(off.agents().isEmpty());
		for (ACell bad : new ACell[] { Strings.create("Desk"), Vectors.of("Desk"), Vectors.of("did:web:venue/g/"),
				Vectors.of("did:web:venue/g/Desk", "did:web:venue/g/Desk"), Vectors.of("did:web:venue/g/Desk?x") }) {
			assertEquals(P2PAgents.BAD_AGENTS, assertThrows(ConfigurationException.class,
				() -> P2PAdapter.parse(Maps.of(Fields.AGENTS, bad), true)).getMessage());
		}
		assertEquals(-1, off.node().getPort());

		P2PAdapter.Settings on = P2PAdapter.parse(Maps.of("join", true, "port", 0,
			"url", "tcp://localhost:0", "allowPrivateURL", true, "pollMs", 20,
			"peers", Vectors.of(Maps.of("did",
				UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), "address", "tcp://peer.example:18888"))), true);
		assertTrue(on.join());
		assertTrue(on.relay());
		assertFalse(P2PAdapter.parse(Maps.of("join", true, "relay", false), true).relay());
		assertEquals(P2PAdapter.NOT_BOOLEAN.formatted("relay"), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("relay", "yes"), false)).getMessage());
		assertTrue(on.listens());
		assertEquals(0, on.node().getPort());
		assertEquals(20, on.pollMs());
		assertEquals("peer.example", on.peers().get(0).host());
		assertEquals(18888, on.peers().get(0).port());

		assertEquals(P2PAdapter.UNKNOWN_SETTING.formatted("listen", ""), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("listen", true), true)).getMessage(), "strict mode rejects unknown settings");
		assertEquals(P2PAdapter.UNKNOWN_SETTING.formatted("peer", NearestNames.DID_YOU_MEAN.formatted("peers")),
			assertThrows(ConfigurationException.class,
				() -> P2PAdapter.parse(Maps.of("peer", Vectors.empty()), true)).getMessage(), "a near miss names the setting meant");
		P2PAdapter.parse(Maps.of("listen", true), false);
		assertEquals(P2PAdapter.NOT_BOOLEAN.formatted("join"), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("join", "yes"), false)).getMessage());
		assertEquals(P2PAdapter.BAD_PORT.formatted(70000), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("port", 70000), false)).getMessage());
		assertEquals(P2PAdapter.URL_WITHOUT_PORT, assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("url", "tcp://peer.example:1"), false)).getMessage(),
			"a URL advertises a listener, so it needs a port");
		assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("port", 0, "url", "tcp://localhost:0"), false),
			"loopback URLs need allowPrivateURL");
		assertEquals(P2PAdapter.BAD_POLL.formatted(1), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("pollMs", 1), false)).getMessage());
		// The peer parser also reads a connect call's input, so its refusal is rethrown here as configuration
		ConfigurationException notDidKey = assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("peers", Vectors.of(
			Maps.of("did", "did:web:example.com", "address", "peer.example:1"))), false));
		assertInstanceOf(IllegalArgumentException.class, notDidKey.getCause());
		assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("peers", Vectors.of(
			Maps.of("did", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), "address", "peer.example"))), false));
	}

	/**
	 * Joining and leaving by reconfiguring the live adapter, as an embedder's
	 * settings screen does. Its own engine, so the venue's job count is this
	 * test's alone: listing peers leaves no job record. The timer is a minute,
	 * so a prompt event for a merged record shows the lattice change woke it.
	 */
	@Test
	public void testJoinAndLeaveAtRuntime() throws Exception {
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			RequestContext venue = engine.venueContext();
			long jobs = engine.jobs().getJobs(venue).count();
			assertEquals(CVMBool.FALSE, RT.getIn(peers(engine), P2PAdapter.K_JOINED));

			engine.configureAdapter("p2p", Maps.of("relay", true, "port", 0));
			assertNull(engine.findAdapter(P2PAdapter.class).node(), "only join opts into the network");
			engine.configureAdapter("p2p", Maps.of("join", true, "pollMs", 60_000));
			ACell joined = peers(engine);
			assertEquals(jobs, engine.jobs().getJobs(venue).count(), "p2p/peers is read-only");
			assertEquals(CVMBool.TRUE, RT.getIn(joined, P2PAdapter.K_JOINED));
			assertEquals(CVMBool.TRUE, RT.getIn(joined, P2PAdapter.K_SELF, P2PAdapter.K_RELAY));
			ACell invalid = Maps.of("did", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), "address", "localhost:65536");
			assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("peers", Vectors.of(invalid)), true));
			ExecutionException refused = assertThrows(ExecutionException.class, () -> engine.jobs()
				.invokeInternal(CONNECT, invalid, venue).get(WAIT_MS, TimeUnit.MILLISECONDS));
			assertInstanceOf(InvalidInputException.class, refused.getCause());
			assertEquals(UCAN.toDIDKey(engine.getAccountKey()), RT.getIn(joined, P2PAdapter.K_SELF, Fields.DID));
			assertEquals(0, RT.ensureVector(RT.getIn(joined, P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS)).count(),
				"without a port the node only dials out");

			P2PAdapter adapter = engine.findAdapter(P2PAdapter.class);
			// No peers or other writes to trigger publication. Check the published root.
			var host = adapter.node().getNodeServer().getHost();
			ACell published = host.store().getRootData();
			assertNotNull(RT.getIn(published, P2PLattice.KEY_ID, engine.getAccountKey()),
				"joining publishes the venue's signed identity");
			BlockingQueue<P2PAdapter.PeerEvent> events = new LinkedBlockingQueue<>();
			adapter.subscribe(events::add);
			AKeyPair other = AKeyPair.generate();
			AString otherDid = UCAN.toDIDKey(other.getAccountKey());
			var cursor = adapter.node().getNodeServer().getCursor();
			adapter.node().getApplication().mergeAt(P2PLattice.createSignedEntry(other,
				P2PLattice.createNodeInfo(Vectors.empty(), Strings.create("test"), Strings.create("1"),
					Vectors.empty(), false, convex.core.util.Utils.getCurrentTimestamp())), P2PLattice.KEY_P2P, P2PLattice.KEY_NODES);
			adapter.node().getNodeServer().getHost().sync();
			assertEquals(P2PAdapter.APPEARED, await(events, e -> otherDid.equals(e.did()), "the merged record").type());

			engine.configureAdapter("p2p", Maps.empty());
			assertThrows(IllegalStateException.class, host::sync, "leaving closes the private host");
			assertNull(host.store().getRootData(), "leaving clears the private memory store");
			assertEquals(CVMBool.FALSE, RT.getIn(peers(engine), P2PAdapter.K_JOINED));
			await(events, e -> P2PAdapter.REMOVED.equals(e.type()) && otherDid.equals(e.did()), "leaving lists it removed");
		} finally {
			engine.close();
		}
	}

	/** Settings that listen on {@code port}, polling rarely: nothing here waits on the timer. */
	private static AMap<AString, ACell> listeningOn(int port) {
		return Maps.of("join", true, "pollMs", 60_000, "port", port,
			"url", "tcp://localhost:" + port, "allowPrivateURL", true);
	}

	/**
	 * A node that cannot launch, here on a port in use, leaves the venue
	 * running: at start-up the adapter fails until restarted, and a runtime
	 * change it cannot launch with is refused, the node carrying on as it was.
	 */
	@Test
	public void testNodeThatCannotLaunchIsUnavailableUntilRestarted() throws Exception {
		String launchFailed = P2PAdapter.LAUNCH_FAILED.formatted("");
		ServerSocket blocker = new ServerSocket(0);
		int port = blocker.getLocalPort();
		Engine engine = TestEngine.application().mount(AKeyPair.generate(),
			Maps.of(Config.ADAPTERS, Maps.of("p2p", listeningOn(port))));
		try {
			engine.launch();
			String reason = engine.adapterFailure("p2p");
			assertNotNull(reason, "the venue launched without its node");
			assertTrue(reason.startsWith(launchFailed), reason);
			ExecutionException refused = assertThrows(ExecutionException.class, () -> engine.jobs()
				.invokeInternal(PEERS, Maps.empty(), engine.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS));
			assertInstanceOf(UnavailableException.class, refused.getCause());

			blocker.close();
			engine.restartAdapter("p2p");
			assertNull(engine.adapterFailure("p2p"));
			assertEquals(CVMBool.TRUE, RT.getIn(peers(engine), P2PAdapter.K_JOINED));

			try (ServerSocket taken = new ServerSocket(0)) {
				UnavailableException change = assertThrows(UnavailableException.class,
					() -> engine.configureAdapter("p2p", listeningOn(taken.getLocalPort())));
				assertTrue(change.getMessage().startsWith(launchFailed), change.getMessage());
			}
			assertNull(engine.adapterFailure("p2p"), "the node relaunched with the settings it had");
			assertEquals(listeningOn(port), engine.adapterConfig("p2p"));
			AString transport = RT.ensureString(RT.ensureVector(
				RT.getIn(peers(engine), P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS)).get(0));
			assertTrue(transport.toString().endsWith(":" + port), transport.toString());
		} finally {
			blocker.close();
			engine.close();
		}
	}

	private static AString create(Engine venue, String id, ACell config) {
		ACell created = venue.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, config), venue.venueContext()).awaitResult(WAIT_MS);
		return RT.ensureString(RT.getIn(created, Fields.ADDRESS));
	}

	private static void admit(Engine venue, ACell accepts) {
		venue.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "Desk",
			Fields.CONFIG, Maps.of(Fields.ACCEPTS, accepts)), venue.venueContext()).awaitResult(WAIT_MS);
	}

	private static Throwable refused(Engine sender, ACell input, RequestContext ctx) {
		return assertThrows(ExecutionException.class,
			() -> sender.jobs().invokeInternal(SEND, input, ctx).get(20, TimeUnit.SECONDS)).getCause();
	}

	/** Both leaves dial only the hub. No access to Convex nodes or message handlers. */
	@Test
	@IntegrationTest
	public void askAdvertisedAgentThroughHub() throws Exception {
		Engine hub = joined("Hub", true);
		Engine sender = joined("Sender", Maps.empty());
		Engine receiver = joined("Receiver", Maps.empty());
		try {
			AMap<AString, ACell> settings = Maps.of("join", true, "pollMs", 50, "peers", Vectors.of(seed(hub)));
			AString from = UCAN.toDIDKey(sender.getAccountKey());
			AString to = UCAN.toDIDKey(receiver.getAccountKey());
			var config = Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true);
			AString address = create(receiver, "Desk", config);
			AString privateAgent = create(receiver, "Private", config);
			var offered = Vectors.of(address);
			create(sender, "Asker", Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", Fields.CAPS, Vectors.of(
				Maps.of("with", sender.getDIDString() + "/p2p", "can", "p2p/send"),
				Maps.of("with", SEND, "can", "invoke"))));
			RequestContext asker = sender.context(sender.getDIDString(), Strings.create(sender.getDIDString() + ":g:Asker"));
			create(sender, "Reader", Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", Fields.CAPS, Vectors.of(
				Maps.of("with", sender.getDIDString() + "/p2p", "can", "p2p/read"),
				Maps.of("with", SEND, "can", "invoke"))));
			RequestContext reader = sender.context(sender.getDIDString(), Strings.create(sender.getDIDString() + ":g:Reader"));
			TestSignal changed = new TestSignal();
			try (var sub = sender.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
				receiver.configureAdapter("p2p", settings.assoc(Fields.AGENTS, offered));
				sender.configureAdapter("p2p", settings);
				changed.await("the receiver's signed offer", () -> offered.equals(RT.getIn(entry(sender, to), Fields.AGENTS)));
			}
			assertFalse(connected(sender, to));
			assertFalse(connected(receiver, from));
			long hubJobs = hub.jobs().getJobs(hub.venueContext()).count();
			var input = Maps.of(Fields.DID, to, Fields.AGENT_ID, address, Fields.TEXT, "hello");
			assertInstanceOf(InvalidInputException.class, refused(sender, input.assoc(Fields.TEXT, Strings.empty()), asker));
			assertInstanceOf(InvalidInputException.class, refused(sender, input.assoc(Fields.DID, from), asker));
			assertEquals(P2PAgents.NOT_OFFERED, refused(sender, input.assoc(Fields.AGENT_ID, privateAgent), asker).getMessage());
			admit(receiver, Vectors.of(from));
			assertEquals(P2PAgents.REFUSED, refused(sender, input, asker).getMessage(), "no user account");
			admit(receiver, Vectors.empty());
			receiver.jobs().invokeOperation("v/ops/user/create", Maps.of(Fields.DID, from), receiver.venueContext()).awaitResult(WAIT_MS);
			assertEquals(P2PAgents.REFUSED, refused(sender, input, asker).getMessage());
			admit(receiver, Vectors.of(from));
			assertInstanceOf(AuthException.class, refused(sender, input, reader), "read and invoke do not allow sending");
			ACell answer = sender.jobs().invokeInternal(SEND, input, asker).get(20, TimeUnit.SECONDS);
			assertEquals(to, RT.getIn(answer, Fields.DID));
			assertEquals(address, RT.getIn(answer, Fields.AGENT_ID));
			Blob id = Blob.fromHex(RT.getIn(answer, Fields.TASK_ID).toString());
			assertEquals(from, receiver.jobs().getJob(id, receiver.context(from)).getCaller());
			ACell completed = RT.getIn(answer, Fields.OUTPUT, "completed");
			assertNotNull(completed, () -> answer.toString());
			assertEquals(RT.getIn(answer, Fields.MESSAGE_ID), RT.getIn(completed, Fields.MESSAGE_ID));
			assertEquals(Strings.create("hello"), RT.getIn(completed, "parts", 0, Fields.TEXT));
			long jobs = receiver.jobs().getJobs(receiver.context(from)).count();
			assertTrue(jobs > 0);
			admit(receiver, Vectors.empty());
			assertEquals(P2PAgents.REFUSED, refused(sender, input, asker).getMessage());
			assertEquals(jobs, receiver.jobs().getJobs(receiver.context(from)).count());
			assertEquals(hubJobs, hub.jobs().getJobs(hub.venueContext()).count());
			try (var sub = sender.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
				receiver.configureAdapter("p2p", settings);
				changed.await("withdrawal of the offer", () -> {
					var current = entry(sender, to);
					return current != null && current.get(Fields.AGENTS) == null;
				});
			}
			assertEquals(P2PAgents.NOT_OFFERED, refused(sender, input, asker).getMessage());
		} finally {
			receiver.close();
			sender.close();
			hub.close();
		}
	}

	/** Only host settings and the venue key survive. One lost seed leaves the other route usable. */
	@Test
	@IntegrationTest
	public void restartAndLoseOneSeed() throws Exception {
		Engine first = joined("First hub", true);
		Engine second = null;
		Engine home = null;
		try {
			second = joined("Second hub", true);
			var one = seed(first);
			var two = seed(second);
			AString did1 = RT.ensureString(one.get(Fields.DID));
			AString did2 = RT.ensureString(two.get(Fields.DID));
			var settings = Maps.of("join", true, "peers", Vectors.of(one, two), "pollMs", 50);
			var venue = TestEngine.restartable(Maps.of(Config.ADAPTERS, Maps.of("p2p", settings)));
			AString self = UCAN.toDIDKey(venue.key().getAccountKey());
			for (int run = 0; run < 3; run++) {
				home = venue.start();
				Engine.addDemoAssets(home);
				Engine current = home;
				TestSignal changed = new TestSignal();
				try (var sub = current.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
					if (run < 2) changed.await("both bootstrap routes", () -> connected(current, did1) && connected(current, did2));
					assertEquals(self, RT.getIn(peers(current), P2PAdapter.K_SELF, Fields.DID));
					if (run == 1) first.disableAdapter("p2p");
					if (run >= 1) {
						changed.await("one surviving route", () -> !connected(current, did1) && connected(current, did2));
					}
				}
				home.close();
				home = null;
			}
			home = venue.start(Maps.of(Config.ADAPTERS, Maps.of("p2p", Maps.of("join", true))));
			Engine.addDemoAssets(home);
			assertEquals(Vectors.empty(), RT.getIn(peers(home), P2PAdapter.K_PEERS));
		} finally {
			if (home != null) home.close();
			if (second != null) second.close();
			first.close();
		}
	}

	/** A plain Convex node publishes a name through a hub, then replaces it with an unnamed identity. */
	@Test
	@IntegrationTest
	public void discoverNonCoviaNodeAndObserveIdentityReplacement() throws Exception {
		Engine hub = joined("Hub", true);
		Engine home = null;
		var key = AKeyPair.generate();
		var store = new MemoryStore();
		var leaf = P2PNode.create(store, NodeConfig.port(-1), key, P2PLattice.ROOT)
			.pointsOfPresence(hub.getAccountKey());
		try (store; var host = leaf.getNodeServer().getHost(); leaf) {
			home = joined("Home", false);
			var target = seed(hub);
			home.jobs().invokeInternal(CONNECT, target, home.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS);
			AString did = UCAN.toDIDKey(key.getAccountKey());
			BlockingQueue<P2PAdapter.PeerEvent> changes = new LinkedBlockingQueue<>();
			try (var sub = home.findAdapter(P2PAdapter.class).subscribe(changes::add)) {
				leaf.launch();
				var address = java.net.URI.create(target.get(P2PAdapter.K_ADDRESS).toString());
				leaf.connect(hub.getAccountKey(), new InetSocketAddress(address.getHost(), address.getPort()))
					.get(WAIT_MS, TimeUnit.MILLISECONDS);
				await(changes, e -> did.equals(e.did()), "transitive discovery");
				var before = entry(home, did);
				assertEquals(Vectors.empty(), before.get(P2PAdapter.K_TRANSPORTS));
				assertNotNull(before.get(P2PAdapter.K_UPDATED));
				assertEquals(CVMBool.FALSE, before.get(P2PAdapter.K_CONNECTED));
				assertEquals(P2PAdapter.VIA_RELAY, before.get(P2PAdapter.K_REACH));
				assertNull(before.get(Fields.NAME));
				var user = leaf.p2p();
				var name = Strings.create("Plain Convex");
				user.setIdentity(name, Vectors.of(key.getAccountKey()), 1);
				user.sync();
				host.sync();
				await(changes, e -> did.equals(e.did()) && name.equals(e.peer().get(Fields.NAME)), "late identity");
				user.setIdentity(null, Vectors.of(key.getAccountKey()), 2);
				user.sync();
				host.sync();
				await(changes, e -> did.equals(e.did()) && P2PAdapter.UPDATED.equals(e.type())
					&& e.peer().get(Fields.NAME) == null, "name withdrawn");
				var after = entry(home, did);
				assertNull(after.get(Fields.NAME));
				assertEquals(before.get(P2PAdapter.K_UPDATED), after.get(P2PAdapter.K_UPDATED));
			}
		} finally {
			if (home != null) home.close();
			hub.close();
		}
	}

	/** Two outbound-only venues know just the hub. The name and node record can arrive separately. */
	@Test
	@IntegrationTest
	public void discoverThroughHubWithoutDirectRoute() throws Exception {
		Engine hub = joined("Hub", listeningOn(0).assoc(P2PAdapter.K_RELAY, CVMBool.FALSE));
		Engine first = null;
		Engine second = null;
		try {
			var target = seed(hub);
			AString hubDid = RT.ensureString(target.get(Fields.DID));
			AMap<AString, ACell> viaHub = Maps.of("join", true, "peers", Vectors.of(target));
			second = joined("Second", Maps.empty());
			AString desk = create(second, "Desk", Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true));
			second.configureAdapter("p2p", viaHub.assoc(Fields.AGENTS, Vectors.of(desk)));
			first = joined("First", viaHub);
			Engine observer = first;
			AString other = UCAN.toDIDKey(second.getAccountKey());
			TestSignal changed = new TestSignal();
			try (var subscription = observer.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
				changed.await("the hub route and the other venue's name", () -> connected(observer, hubDid)
					&& Strings.create("Second").equals(RT.getIn(entry(observer, other), Fields.NAME)));
				assertEquals(P2PAdapter.OUTBOUND, entry(observer, hubDid).get(P2PAdapter.K_REACH));
				assertEquals(CVMBool.FALSE, RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_RELAY));
				AMap<AString, ACell> discovered = entry(observer, other);
				assertEquals(CVMBool.FALSE, discovered.get(P2PAdapter.K_CONNECTED));
				assertEquals(P2PAdapter.NONE, discovered.get(P2PAdapter.K_REACH));
				assertEquals(Vectors.empty(), discovered.get(P2PAdapter.K_TRANSPORTS));
				assertEquals(Vectors.of(desk), discovered.get(Fields.AGENTS));
				assertEquals(P2PAgents.NO_ROUTE, refused(observer, Maps.of(Fields.DID, other, Fields.AGENT_ID, desk,
					Fields.TEXT, "no relay"), observer.venueContext()).getMessage());
			}
		} finally {
			if (second != null) second.close();
			if (first != null) first.close();
			hub.close();
		}
	}

	/** A joined venue relays by default. The recipient confirms delivery and the hub runs no job. */
	@Test
	@IntegrationTest
	public void privateMessageThroughRelay() throws Exception {
		Engine hub = joined("Hub", true);
		Engine sender = null;
		Engine recipient = null;
		try {
			var target = seed(hub);
			AString hubDid = RT.ensureString(target.get(Fields.DID));
			sender = joined("Sender", Maps.empty());
			recipient = joined("Recipient", Maps.empty());
			AString local = offerDesk(sender, recipient);
			AString remote = offerDesk(recipient, sender);
			TestSignal changed = new TestSignal();
			try (var sub = hub.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
				for (Engine venue : java.util.List.of(sender, recipient)) {
					venue.jobs().invokeInternal(CONNECT, target, venue.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS);
					AString did = UCAN.toDIDKey(venue.getAccountKey());
					changed.await("hub's return route", () -> connected(hub, did));
					assertEquals(CVMBool.TRUE, entry(venue, hubDid).get(P2PAdapter.K_RELAY));
				}
			}

			long jobs = hub.jobs().getJobs(hub.venueContext()).count();
			var received = new CompletableFuture<P2PNode.ReceivedMessage>();
			recipient.findAdapter(P2PAdapter.class).node().setMessageHandler(received::complete);
			var source = sender.findAdapter(P2PAdapter.class).node();
			AString body = Strings.create("through the hub");
			assertTrue(source.sendPrivateMessage(recipient.getAccountKey(), body));
			var message = received.get(WAIT_MS, TimeUnit.MILLISECONDS);
			assertEquals(sender.getAccountKey(), message.sender());
			assertEquals(recipient.getAccountKey(), message.destination());
			assertTrue(message.encrypted());
			assertEquals(body, message.value());
			assertFalse(connected(sender, UCAN.toDIDKey(recipient.getAccountKey())));
			checkReplays(sender, recipient, local);
			checkUnconfirmedCall(sender, recipient, hub, remote);
			assertEquals(jobs, hub.jobs().getJobs(hub.venueContext()).count());
			hub.configureAdapter("p2p", Maps.of("join", true, "relay", false));
			assertEquals(CVMBool.FALSE, RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_RELAY));
		} finally {
			if (recipient != null) recipient.close();
			if (sender != null) sender.close();
			hub.close();
		}
	}

	private static AString offerDesk(Engine venue, Engine peer) {
		AString from = UCAN.toDIDKey(peer.getAccountKey());
		venue.jobs().invokeOperation("v/ops/user/create", Maps.of(Fields.DID, from), venue.venueContext()).awaitResult(WAIT_MS);
		AString desk = create(venue, "Desk", Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete",
			"acceptTasks", true, Fields.ACCEPTS, Vectors.of(from)));
		venue.configureAdapter("p2p", Maps.of("join", true, "pollMs", 50, Fields.AGENTS, Vectors.of(desk)));
		return desk;
	}

	/** An independent sender can sign a new Convex envelope around the same application request. */
	private static void checkReplays(Engine venue, Engine peer, AString address) throws Exception {
		var node = peer.findAdapter(P2PAdapter.class).node();
		BlockingQueue<P2PNode.ReceivedMessage> inbox = new LinkedBlockingQueue<>();
		node.setMessageHandler(inbox::add);
		var key = venue.getAccountKey();
		AString did = UCAN.toDIDKey(key);
		TestSignal changed = new TestSignal();
		try (var sub = peer.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
			changed.await("offer", () -> RT.getIn(entry(peer, did), Fields.AGENTS) != null);
		}
		var generation = P2PAdapter.offer(node.getCursor().get(), key).generation();
		var request = Maps.of(Fields.TYPE, P2PAgents.ASK, Fields.MESSAGE_ID, java.util.UUID.randomUUID().toString(),
			Fields.AGENT_ID, address, Fields.TEXT, "once", P2PAgents.GENERATION, generation);
		AString unlisted = create(venue, "Unlisted", Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete",
			"acceptTasks", true, Fields.ACCEPTS, Vectors.of(UCAN.toDIDKey(peer.getAccountKey()))));
		assertTrue(node.sendPrivateMessage(key, request.assoc(Fields.AGENT_ID, unlisted)));
		assertEquals(P2PAgents.DENIED, RT.getIn(inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS).value(), Fields.STATUS));
		assertTrue(node.sendPrivateMessage(key, request.assoc(P2PAgents.GENERATION, Strings.create(java.util.UUID.randomUUID().toString()))));
		assertEquals(P2PAgents.DENIED, RT.getIn(inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS).value(), Fields.STATUS));
		assertTrue(node.sendPrivateMessage(key, request));
		assertEquals(P2PAgents.DONE, RT.getIn(inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS).value(), Fields.STATUS));
		var caller = venue.context(UCAN.toDIDKey(peer.getAccountKey()));
		long jobs = venue.jobs().getJobs(caller).count();
		assertTrue(node.sendPrivateMessage(key, request));
		assertEquals(P2PAgents.UNKNOWN, RT.getIn(inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS).value(), Fields.STATUS));
		assertEquals(jobs, venue.jobs().getJobs(caller).count());
	}

	/** The first hop succeeds but no valid reply arrives. Neither timeout nor closing retries a request. */
	private static void checkUnconfirmedCall(Engine venue, Engine peer, Engine hub, AString address) throws Exception {
		var node = peer.findAdapter(P2PAdapter.class).node();
		BlockingQueue<P2PNode.ReceivedMessage> inbox = new LinkedBlockingQueue<>();
		node.setMessageHandler(inbox::add);
		AString did = UCAN.toDIDKey(peer.getAccountKey());
		TestSignal changed = new TestSignal();
		try (var sub = venue.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
			changed.await("offer", () -> RT.getIn(entry(venue, did), Fields.AGENTS) != null);
		}
		var input = Maps.of(Fields.DID, did, Fields.AGENT_ID, address, Fields.TEXT, "one attempt");
		var call = venue.jobs().invokeInternal(SEND, input, venue.venueContext());
		var request = inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS);
		assertTrue(request.encrypted());
		var reply = Maps.of(Fields.TYPE, P2PAgents.REPLY, Fields.AGENT_ID, address,
			Fields.MESSAGE_ID, RT.getIn(request.value(), Fields.MESSAGE_ID), Fields.STATUS, P2PAgents.DONE,
			Fields.TASK_ID, "1".repeat(32), Fields.OUTPUT, "untrusted");
		var key = venue.getAccountKey();
		assertTrue(hub.findAdapter(P2PAdapter.class).node().sendPrivateMessage(key, reply));
		assertTrue(node.sendMessage(key, reply));
		assertTrue(node.sendPrivateMessage(key, reply.assoc(Fields.AGENT_ID, Strings.create(address + "2"))));
		assertTrue(node.sendPrivateMessage(key, reply.assoc(Fields.TASK_ID, Strings.create("bad"))));
		var timeout = assertThrows(ExecutionException.class, () -> call.get(20, TimeUnit.SECONDS));
		assertEquals(P2PAgents.UNCERTAIN, timeout.getCause().getMessage());
		assertTrue(inbox.isEmpty());
		var next = venue.jobs().invokeInternal(SEND, input, venue.venueContext());
		assertNotNull(inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS));
		assertTrue(node.sendPrivateMessage(key, reply), "late answer to the first request");
		venue.disableAdapter("p2p");
		var closed = assertThrows(ExecutionException.class, () -> next.get(WAIT_MS, TimeUnit.MILLISECONDS));
		assertEquals(P2PAgents.UNCERTAIN, closed.getCause().getMessage());
	}

	/** A listens; B only dials out, as a venue behind NAT does, so A reaches B over B's own connection. */
	@Test
	public void testTwoVenuesSeeEachOtherAndNoticeAStop() throws Exception {
		Engine a = joined("Venue A", true);
		Engine b = null;
		try {
			b = joined("Venue B", false);
			Engine venueB = b;
			AString didA = UCAN.toDIDKey(a.getAccountKey());
			AString didB = UCAN.toDIDKey(b.getAccountKey());
			BlockingQueue<P2PAdapter.PeerEvent> events = new LinkedBlockingQueue<>();
			b.findAdapter(P2PAdapter.class).subscribe(events::add);
			// Each venue reports a change to its peer list as an event: re-check both lists on each
			TestSignal changed = new TestSignal();
			a.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal());
			b.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal());

			ACell selfA = RT.getIn(peers(a), P2PAdapter.K_SELF);
			assertEquals(didA, RT.getIn(selfA, Fields.DID));
			assertEquals(Strings.create("Venue A"), RT.getIn(selfA, Fields.NAME));
			AString address = RT.ensureString(RT.ensureVector(RT.getIn(selfA, P2PAdapter.K_TRANSPORTS)).get(0));

			ACell result = b.jobs().invokeInternal(CONNECT, Maps.of("did", didA, "address", address), b.venueContext())
				.get(WAIT_MS, TimeUnit.MILLISECONDS);
			assertEquals(didA, RT.getIn(result, Fields.DID));

			changed.await("the venues to list each other as connected",
				() -> connected(a, didB) && connected(venueB, didA));
			assertEquals(P2PAdapter.OUTBOUND, entry(b, didA).get(P2PAdapter.K_REACH));
			assertEquals(P2PAdapter.INBOUND, entry(a, didB).get(P2PAdapter.K_REACH));
			assertEquals(0, RT.ensureVector(entry(a, didB).get(P2PAdapter.K_TRANSPORTS)).count(),
				"B advertises no address");
			changed.await("the venues to learn each other's names",
				() -> Strings.create("Venue A").equals(entry(venueB, didA).get(Fields.NAME))
					&& Strings.create("Venue B").equals(entry(a, didB).get(Fields.NAME)));
			await(events, e -> didA.equals(e.did()) && CVMBool.TRUE.equals(e.peer().get(P2PAdapter.K_CONNECTED)),
				"B told that A is connected");

			// Disabling A's adapter takes its node offline; B notices and says so
			a.disableAdapter("p2p");
			await(events, e -> P2PAdapter.DISCONNECTED.equals(e.type()) && didA.equals(e.did()),
				"B told that A disconnected");
			assertFalse(connected(b, didA));
			assertNotNull(entry(b, didA), "a stopped node stays known");
		} finally {
			if (b != null) b.close();
			a.close();
		}
	}
}
