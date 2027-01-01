package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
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
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.lattice.LocalLattice;
import convex.node.LatticeGroupPolicy;
import convex.node.LatticePropagator;
import convex.p2p.P2PLattice;
import convex.p2p.P2PNode;
import convex.social.PublicRooms;
import covia.utils.SettingPaths;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.UnavailableException;
import covia.exception.JobFailedException;
import covia.grid.Job;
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
	private static final long WAIT_MS = TestSignal.TIMEOUT_MS;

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

	private static boolean named(Engine engine, AString did, String name) {
		return Strings.create(name).equals(RT.getIn(entry(engine, did), Fields.NAME));
	}

	/**
	 * Waits until {@code listener} has checked the key of {@code dialler}, a venue that connected to it.
	 * Until then it takes only complete values from that venue and sends it nothing, and either venue's next
	 * announcement can be 30 seconds away: a test that waits for a record has its holder announce after this.
	 */
	private static void trusted(Engine listener, Engine dialler) throws Exception {
		listener.findAdapter(P2PAdapter.class).node().whenInboundConnectionUpgraded(dialler.getAccountKey())
			.get(WAIT_MS, TimeUnit.MILLISECONDS);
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
	}

	@Test
	public void testConfiguration() {
		P2PAdapter.Settings off = P2PAdapter.parse(null, true);
		assertFalse(off.join());
		assertFalse(off.listens(), "no port means no listener");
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

		assertEquals("adapters.p2p: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", "", "allowPrivateURL, enabled, join, peers, pollMs, port, relay, url"), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("listen", true), true)).getMessage(), "strict mode rejects unknown settings");
		assertEquals("adapters.p2p: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", NearestNames.DID_YOU_MEAN.formatted("peers"), "allowPrivateURL, enabled, join, peers, pollMs, port, relay, url"),
			assertThrows(ConfigurationException.class,
				() -> P2PAdapter.parse(Maps.of("peer", Vectors.empty()), true)).getMessage(), "a near miss names the setting meant");
		P2PAdapter.parse(Maps.of("listen", true), false);
		assertEquals(P2PAdapter.NOT_BOOLEAN.formatted("join"), assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("join", "yes"), false)).getMessage());
		assertEquals(P2PAdapter.BAD_PORT, assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("port", 70000), false)).getMessage());
		assertEquals(P2PAdapter.URL_WITHOUT_PORT, assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("url", "tcp://peer.example:1"), false)).getMessage(),
			"a URL advertises a listener, so it needs a port");
		assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("port", 0, "url", "tcp://localhost:0"), false),
			"loopback URLs need allowPrivateURL");
		assertEquals(P2PAdapter.BAD_POLL, assertThrows(ConfigurationException.class,
			() -> P2PAdapter.parse(Maps.of("pollMs", 1), false)).getMessage());
		// The peer parser also reads a connect call's input, so its refusal is rethrown here as configuration
		ConfigurationException notDidKey = assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("peers", Vectors.of(
			Maps.of("did", "did:web:example.com", "address", "peer.example:1"))), false));
		assertInstanceOf(IllegalArgumentException.class, notDidKey.getCause());
		assertThrows(ConfigurationException.class, () -> P2PAdapter.parse(Maps.of("peers", Vectors.of(
			Maps.of("did", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), "address", "peer.example"))), false));

		// One node twice, at another address or the same, however many nodes lie between
		AString twice = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AString other = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		for (String again : new String[] {"peer.example:2", "peer.example:1"}) {
			assertEquals(P2PAdapter.PEER_TWICE.formatted(0, 2), assertThrows(ConfigurationException.class,
				() -> P2PAdapter.parse(Maps.of("peers", Vectors.of(
					Maps.of("did", twice, "address", "peer.example:1"),
					Maps.of("did", other, "address", "peer.example:1"),
					Maps.of("did", twice, "address", again))), false)).getMessage());
		}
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
			assertEquals(UCAN.toDIDKey(engine.getAccountKey()), RT.getIn(joined, P2PAdapter.K_SELF, Fields.DID));
			assertEquals(0, RT.ensureVector(RT.getIn(joined, P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS)).count(),
				"without a port the node only dials out");

			P2PAdapter adapter = engine.findAdapter(P2PAdapter.class);
			// With no peers connected, check what the node actually serves.
			var host = adapter.node().getNodeServer().getHost();
			var group = propagator(engine);
			var serving = group.getStore();
			assertNotSame(host.store(), serving);
			var secret = Strings.create("private local record ".repeat(50));
			var local = adapter.node().getApplication().addLocal(Keywords.APP);
			local.<AString>field(Keywords.NAME, Strings.EMPTY).set(secret);
			adapter.node().getApplication().sync();
			host.sync();
			assertNotNull(host.store().refForHash(secret.getHash()));
			// Host sync submits the snapshot. The serving store can still be
			// announcing the earlier snapshot from before identity publication.
			var self = engine.getAccountKey();
			ACell published = group.whenAnnounced(root -> RT.getIn(root, P2PLattice.KEY_ID, self) != null)
				.get(WAIT_MS, TimeUnit.MILLISECONDS);
			assertNull(RT.getIn(published, LocalLattice.KEY_LOCAL));
			assertNull(serving.refForHash(secret.getHash()));
			var publicHash = RT.getIn(published, P2PLattice.KEY_ID, self).getHash();
			assertNotNull(serving.refForHash(publicHash));
			BlockingQueue<P2PAdapter.PeerEvent> events = new LinkedBlockingQueue<>();
			adapter.subscribe(events::add);
			// A saved key has no signed entry and creates no route. Observe a
			// different signed node below as a barrier for the subscription.
			AKeyPair privateKey = AKeyPair.generate();
			AString savedDid = UCAN.toDIDKey(privateKey.getAccountKey());
			var directory = adapter.savedPeers(venue);
			directory.save(savedDid.toString(), "Private label");
			host.sync();
			assertEquals(joined, peers(engine));
			assertNull(RT.getIn(host.store().getRootData(), P2PLattice.KEY_P2P, P2PLattice.KEY_NODES, privateKey.getAccountKey()));
			assertNull(dials(engine, savedDid));
			AKeyPair other = AKeyPair.generate();
			AString otherDid = UCAN.toDIDKey(other.getAccountKey());
			adapter.node().getApplication().mergeAt(P2PLattice.createSignedEntry(other,
				P2PLattice.createNodeInfo(Vectors.empty(), Strings.create("test"), Strings.create("1"),
					Vectors.empty(), false, convex.core.util.Utils.getCurrentTimestamp())), P2PLattice.KEY_P2P, P2PLattice.KEY_NODES);
			adapter.node().getNodeServer().getHost().sync();
			var appeared = await(events, e -> true, "the merged record");
			assertEquals(otherDid, appeared.did());
			assertEquals(P2PAdapter.APPEARED, appeared.type());

			engine.configureAdapter("p2p", Maps.empty());
			assertThrows(IllegalStateException.class, host::sync, "leaving closes the private host");
			assertNull(host.store().getRootData(), "leaving clears the private memory store");
			assertNull(serving.refForHash(publicHash), "leaving clears the serving store");
			assertEquals("Private label", adapter.savedPeers(venue).list().get(savedDid.toString()));
			assertEquals(CVMBool.FALSE, RT.getIn(peers(engine), P2PAdapter.K_JOINED));
			await(events, e -> P2PAdapter.REMOVED.equals(e.type()) && otherDid.equals(e.did()), "leaving lists it removed");
		} finally {
			engine.close();
		}
	}

	@Test
	public void listenerJoinsQuietRoomOverExistingInboundConnection() throws Exception {
		Engine listener = joined("Listener", true);
		Engine publisher = joined("Publisher", false);
		try {
			var receiver = listener.findAdapter(P2PAdapter.class).node();
			var source = publisher.findAdapter(P2PAdapter.class).node();
			var link = source.connect(listener.getAccountKey(), receiver.getHostAddress()).get(WAIT_MS, TimeUnit.MILLISECONDS);
			trusted(listener, publisher);
			var group = propagator(publisher);
			// No broadcasts after joining. Only a fetch over the inbound route can deliver the post.
			group.setPolicy(LatticeGroupPolicy.DEFAULT.withUpdates(key -> false));
			var room = source.createRoom(publisher.getKeyPair(), "Quiet room");
			var id = room.roomID();
			var post = room.post(publisher.getKeyPair(), "Earlier history ".repeat(500));
			source.getNodeServer().getHost().sync();
			var history = room.value();
			group.whenAnnounced(root -> history.equals(RT.getIn(root, Keywords.APP, PublicRooms.KEY, id)))
				.get(WAIT_MS, TimeUnit.MILLISECONDS);
			assertFalse(source.getNodeServer().push(group, link).get(WAIT_MS, TimeUnit.MILLISECONDS).isError());
			assertNull(receiver.rooms().room(id));
			var received = new TestSignal();
			try (var watch = receiver.getCursor().watch((a, b) -> received.signal())) {
				assertTrue(receiver.joinRoom(id));
				received.await("quiet public history", () -> receiver.rooms().room(id) != null
					&& receiver.rooms().room(id).get(post) != null);
			}
			assertEquals(room.get(post), receiver.rooms().room(id).get(post));
			assertNull(propagator(listener).getConnectionManager().getConnection(publisher.getAccountKey()));
		} finally {
			publisher.close();
			listener.close();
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

	/** What a node says of itself is listed only in the form expected, and a long list keeps the best reached. */
	@Test
	public void peersAreListedInPlainTextAndUpToALimit() throws Exception {
		Engine engine = joined("Venue", false);
		try {
			String did = "did:web:venue.example.com%3A8080:u:bob";
			String url = "wss://[2001:db8::1]:18888/p2p";
			AMap<AString, ACell> good = published(engine, "Zoë's venue \uD83D\uDE80", did, "0.13.0", Vectors.of(url));
			assertEquals(Strings.create("Zoë's venue \uD83D\uDE80"), good.get(Fields.NAME));
			assertEquals(Vectors.of(did), good.get(P2PAdapter.K_ALSO_KNOWN_AS));
			assertEquals(Strings.create("0.13.0"), good.get(Fields.VERSION));
			assertEquals(Vectors.of(url), good.get(P2PAdapter.K_TRANSPORTS));

			for (String text : new String[] {"two\nlines", "two\u2028lines", "hidden\u202E", "<html><b>x", "x".repeat(65)}) {
				AMap<AString, ACell> bad = published(engine, text, "did:web:" + text, text, Vectors.of("tcp://" + text + " y", url));
				assertNull(bad.get(Fields.NAME), text);
				assertNull(bad.get(Fields.VERSION), text);
				assertEquals(Vectors.of(url), bad.get(P2PAdapter.K_TRANSPORTS), text);
			}
			AMap<AString, ACell> words = published(engine, "Venue", "did:web:x and some words", "1", Vectors.of("some words", "tcp://" + "x".repeat(300)));
			assertNull(words.get(P2PAdapter.K_ALSO_KNOWN_AS));
			assertEquals(Vectors.empty(), words.get(P2PAdapter.K_TRANSPORTS));
			AVector<ACell> many = Vectors.empty();
			for (int i = 0; i < 20; i++) many = many.conj(Strings.create("tcp://node.example.com:" + (1000 + i)));
			assertEquals(P2PAdapter.MAX_TRANSPORTS,
				RT.ensureVector(published(engine, "Venue", did, "1", many).get(P2PAdapter.K_TRANSPORTS)).count());
			assertEquals(8L, RT.ensureLong(RT.getIn(peers(engine), P2PAdapter.K_TOTAL)).longValue());
		} finally {
			engine.close();
		}

		AMap<AString, ACell> inbound = peer("a", P2PAdapter.INBOUND, 1), old = peer("b", P2PAdapter.NONE, 1),
			recent = peer("c", P2PAdapter.NONE, 2), relayed = peer("d", P2PAdapter.VIA_RELAY, 1), outbound = peer("e", P2PAdapter.OUTBOUND, 1);
		var known = java.util.List.of(inbound, old, recent, relayed, outbound);
		assertEquals(known, P2PAdapter.listed(known, 5));
		assertEquals(java.util.List.of(inbound, recent, relayed, outbound), P2PAdapter.listed(known, 4));
		assertEquals(java.util.List.of(inbound, outbound), P2PAdapter.listed(known, 2));
	}

	private static AMap<AString, ACell> peer(String did, AString reach, long updated) {
		return Maps.of(Fields.DID, did, P2PAdapter.K_REACH, reach, P2PAdapter.K_UPDATED, updated);
	}

	/** The entry listed for a new node that publishes this about itself. */
	private static AMap<AString, ACell> published(Engine engine, String name, String did, String version, AVector<?> transports) {
		AKeyPair key = AKeyPair.generate();
		long now = convex.core.util.Utils.getCurrentTimestamp();
		var application = engine.findAdapter(P2PAdapter.class).node().getApplication();
		AVector<AString> urls = Vectors.empty();
		for (long i = 0; i < transports.count(); i++) urls = urls.conj(Strings.create(transports.get(i).toString()));
		application.mergeAt(P2PLattice.createSignedEntry(key,
			P2PLattice.createNodeInfo(urls, Strings.create("test"), Strings.create(version), Vectors.empty(), false, now)),
			P2PLattice.KEY_P2P, P2PLattice.KEY_NODES);
		application.mergeAt(P2PLattice.createSignedIdentity(key, P2PLattice.createIdentity(Strings.create(name),
			Vectors.of(key.getAccountKey()), Maps.of(convex.core.data.Keyword.intern("did"), Strings.create(did)), now)), P2PLattice.KEY_ID);
		engine.findAdapter(P2PAdapter.class).node().getNodeServer().getHost().sync();
		return entry(engine, UCAN.toDIDKey(key.getAccountKey()));
	}

	/** Two outbound-only venues know just the hub. The name and node record can arrive separately. */
	@Test
	@IntegrationTest
	public void discoverThroughHubWithoutDirectRoute() throws Exception {
		Engine hub = joined("Hub", listeningOn(0).assoc(P2PAdapter.K_RELAY, CVMBool.FALSE));
		Engine first = null;
		Engine second = null;
		try {
			AString hubDid = UCAN.toDIDKey(hub.getAccountKey());
			ACell address = RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS, 0);
			AMap<AString, ACell> viaHub = Maps.of("join", true, "peers", Vectors.of(Maps.of("did", hubDid, "address", address)));
			first = joined("First", viaHub);
			second = joined("Second", viaHub);
			Engine observer = first;
			AString other = UCAN.toDIDKey(second.getAccountKey());
			TestSignal changed = new TestSignal();
			try (var subscription = observer.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal());
					var atHub = hub.findAdapter(P2PAdapter.class).subscribe(e -> changed.signal())) {
				trusted(hub, first);
				trusted(hub, second);
				propagator(second).announceRoot();
				changed.await("the hub to learn the other venue's name",
					() -> named(hub, other, "Second"));
				propagator(hub).announceRoot();
				changed.await("the hub route and the other venue's name", () -> connected(observer, hubDid)
					&& named(observer, other, "Second"));
				assertEquals(P2PAdapter.OUTBOUND, entry(observer, hubDid).get(P2PAdapter.K_REACH));
				assertEquals(CVMBool.FALSE, RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_RELAY));
				AMap<AString, ACell> discovered = entry(observer, other);
				assertEquals(CVMBool.FALSE, discovered.get(P2PAdapter.K_CONNECTED));
				assertEquals(P2PAdapter.NONE, discovered.get(P2PAdapter.K_REACH));
				assertEquals(Vectors.empty(), discovered.get(P2PAdapter.K_TRANSPORTS));
				assertFalse(observer.findAdapter(P2PAdapter.class).node()
					.sendPrivateMessage(second.getAccountKey(), Strings.create("no relay")));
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
			var relay = hub.findAdapter(P2PAdapter.class).node();
			AString hubDid = UCAN.toDIDKey(hub.getAccountKey());
			ACell address = RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS, 0);
			ACell target = Maps.of("did", hubDid, "address", address);
			sender = joined("Sender", false);
			recipient = joined("Recipient", false);
			for (Engine venue : java.util.List.of(sender, recipient)) {
				venue.jobs().invokeInternal(CONNECT, target, venue.venueContext()).get(WAIT_MS, TimeUnit.MILLISECONDS);
				relay.whenInboundConnectionUpgraded(venue.getAccountKey()).get(WAIT_MS, TimeUnit.MILLISECONDS);
				assertEquals(CVMBool.TRUE, entry(venue, hubDid).get(P2PAdapter.K_RELAY));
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
			assertEquals(jobs, hub.jobs().getJobs(hub.venueContext()).count());
			hub.configureAdapter("p2p", Maps.of("join", true, "relay", false));
			assertEquals(CVMBool.FALSE, RT.getIn(peers(hub), P2PAdapter.K_SELF, P2PAdapter.K_RELAY));
		} finally {
			if (recipient != null) recipient.close();
			if (sender != null) sender.close();
			hub.close();
		}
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
			trusted(a, b);
			propagator(b).announceRoot();
			changed.await("the venues to learn each other's names",
				() -> named(venueB, didA, "Venue A") && named(a, didB, "Venue B"));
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

	/** What sends the venue's records to other nodes. */
	private static LatticePropagator propagator(Engine engine) {
		return engine.findAdapter(P2PAdapter.class).node().getNodeServer().getPropagators().get(0);
	}

	/** Where the venue's node means to reach {@code did}, or null if it doesn't. */
	private static AVector<AString> dials(Engine engine, AString did) {
		var peer = propagator(engine).getConnectionManager().getDesiredPeers().get(UCAN.fromDIDKey(did));
		return (peer == null) ? null : peer.transports;
	}

	/** Takes the call and never says anything, as a server that is no node would. */
	private static ServerSocket silent() throws Exception {
		ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		socket.setSoTimeout((int) WAIT_MS);
		return socket;
	}

	private static AMap<AString, ACell> at(AString did, ServerSocket socket) {
		return Maps.of("did", did, "address", "localhost:" + socket.getLocalPort());
	}

	/** A connect cancelled before the node answered leaves nothing behind that dials it. */
	@Test
	public void aCancelledConnectStopsDialling() throws Exception {
		Engine engine = joined("Venue", false);
		try (ServerSocket silent = silent()) {
			AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
			Job first = engine.jobs().invokeOperation(CONNECT, at(did, silent), engine.venueContext());
			silent.accept().close();
			assertNotNull(dials(engine, did));
			// May be cancelled before it dials at all
			Job second = engine.jobs().invokeOperation(CONNECT, at(did, silent), engine.venueContext());
			first.cancel();
			second.cancel();
			// A cancel that overtakes the dial releases the peer just after it returns
			long deadline = System.currentTimeMillis() + WAIT_MS;
			while (dials(engine, did) != null && System.currentTimeMillis() < deadline) Thread.sleep(1);
			assertNull(dials(engine, did), "nobody wants the node any more");
		} finally {
			engine.close();
		}
	}

	/** Cancelling a connect to a bootstrap peer at another address leaves it dialled where the settings say. */
	@Test
	public void aCancelledConnectLeavesABootstrapPeer() throws Exception {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		try (ServerSocket configured = silent(); ServerSocket other = silent()) {
			Engine engine = joined("Venue", Maps.of("join", true, "peers", Vectors.of(at(did, configured))));
			try {
				configured.accept().close();
				AVector<AString> before = dials(engine, did);
				Job job = engine.jobs().invokeOperation(CONNECT, at(did, other), engine.venueContext());
				other.accept().close();
				assertNotEquals(before, dials(engine, did));
				job.cancel();
				assertEquals(before, dials(engine, did));
			} finally {
				engine.close();
			}
		}
	}

	/** A venue whose node proves its key to whoever dials it, then refuses to exchange anything. */
	private static Engine refusing() {
		Engine engine = joined("Refusing", true);
		propagator(engine).setPolicy(LatticeGroupPolicy.CLOSED);
		return engine;
	}

	/** The address {@code engine}'s node listens at, as input for a connect. */
	private static AMap<AString, ACell> at(Engine engine) throws Exception {
		return Maps.of("did", UCAN.toDIDKey(engine.getAccountKey()),
			"address", RT.getIn(peers(engine), P2PAdapter.K_SELF, P2PAdapter.K_TRANSPORTS, 0));
	}

	/** Connects to a node that refuses the exchange, and waits for that to fail. */
	private static void failsToConnect(Engine engine, Engine refusing) throws Exception {
		Job job = engine.jobs().invokeOperation(CONNECT, at(refusing), engine.venueContext());
		assertThrows(JobFailedException.class, () -> job.awaitResult(WAIT_MS));
		assertEquals(P2PAdapter.CONNECT_FAILED.formatted(UCAN.toDIDKey(refusing.getAccountKey())), job.getErrorMessage());
	}

	/** Waits for the venue's node to mean to reach {@code did} at {@code expected}; null for nowhere. */
	private static void awaitDials(AVector<AString> expected, Engine engine, AString did) throws Exception {
		AVector<AString> wanted = (expected == null) ? Vectors.empty() : expected;
		long deadline = System.currentTimeMillis() + WAIT_MS;
		AVector<AString> now;
		// The job can end just before the peer is handed back
		do {
			now = dials(engine, did);
			if (now == null) now = Vectors.empty();
			if (now.equals(wanted)) return;
			Thread.sleep(1);
		} while (System.currentTimeMillis() < deadline);
		assertEquals(wanted, now);
	}

	/** A connect that fails after the node proved its key leaves nothing behind that dials it. */
	@Test
	public void aFailedConnectStopsDialling() throws Exception {
		Engine refusing = refusing();
		Engine engine = joined("Venue", false);
		try {
			failsToConnect(engine, refusing);
			awaitDials(null, engine, UCAN.toDIDKey(refusing.getAccountKey()));
		} finally {
			engine.close();
			refusing.close();
		}
	}

	/** A failed connect to a bootstrap peer at another address leaves it dialled where the settings say. */
	@Test
	public void aFailedConnectLeavesABootstrapPeer() throws Exception {
		Engine refusing = refusing();
		AString did = UCAN.toDIDKey(refusing.getAccountKey());
		try (ServerSocket configured = silent()) {
			Engine engine = joined("Venue", Maps.of("join", true, "peers", Vectors.of(at(did, configured))));
			try {
				configured.accept().close();
				AVector<AString> before = dials(engine, did);
				failsToConnect(engine, refusing);
				awaitDials(before, engine, did);
			} finally {
				engine.close();
			}
		} finally {
			refusing.close();
		}
	}
}
