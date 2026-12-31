package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import convex.net.PeerResolver;
import convex.net.Transports;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestSignal;
import covia.venue.TestTemp;

class SocialPeerTest {
	private static AMap<AString, ACell> config(boolean listen) {
		var settings = listen ? Maps.of("join", true, "port", 0, "url", "tcp://localhost:0", "allowPrivateURL", true)
			: Maps.of("join", true);
		return Maps.of(Config.ADAPTERS, Maps.of("p2p", settings), Config.USERS, Maps.of(Config.AUTO_CREATE, true));
	}

	private static RequestContext user(Engine engine) {
		AString did = DID.forKey(engine.getAccountKey()).append(":u:desktop");
		engine.admitUser(did);
		return RequestContext.of(did);
	}

	@Test void requiresDirectHostedAccountAndJoinedNode() {
		var engine = TestEngine.ENGINE;
		var social = engine.findAdapter(SocialAdapter.class);
		var ctx = user(engine);
		assertThrows(UnavailableException.class, () -> social.publicPeer(ctx));
		assertThrows(AuthException.class, () -> social.publicPeer(engine.venueContext()));
		assertThrows(AuthException.class, () -> social.publicPeer(ctx.withCaps(Vectors.empty())));
		assertThrows(AuthException.class, () -> social.publicPeer(RequestContext.ofAgent(ctx.getUserDID(), Strings.create("writer"))));
		var external = DID.forKey(AKeyPair.generate().getAccountKey()).append(":u:other");
		engine.admitUser(external);
		assertThrows(AuthException.class, () -> social.publicPeer(RequestContext.of(external)));
	}

	@Test void publicRoomsAndFollowsSurviveEtchReopenWithoutLocalRooms() throws Exception {
		var file = TestTemp.etchFile("social-peer");
		var key = AKeyPair.generate();
		Blob room, first, feed, local;
		var pending = Blob.fromHex("ab".repeat(22) + "0000");
		var other = DID.forKey(AKeyPair.generate().getAccountKey());
		try (var store = EtchStore.create(file)) {
			var engine = TestEngine.application(store).mount(key, config(false)).start();
			try {
				Engine.addDemoAssets(engine);
				var ctx = user(engine);
				var social = engine.findAdapter(SocialAdapter.class);
				var made = engine.jobs().invokeInternal("v/ops/social/room/create", Maps.of(Fields.NAME, "Local"), ctx).join();
				local = Blob.fromHex(RT.getIn(made, Fields.ROOM).toString());
				var peer = social.publicPeer(ctx);
				assertSame(engine.findAdapter(P2PAdapter.class).node(), peer.node());
				assertEquals(ctx.getUserDID(), peer.did());
				assertEquals(peer.did(), peer.self().getOwnerDID());
				assertEquals(-1, peer.node().getPort());
				peer.self().profile().setName("Alice");
				peer.self().follows().follow(other);
				feed = peer.self().feed().post("News");
				room = peer.createRoom("Public");
				peer.post(room, "one", null);
				first = peer.node().rooms().room(room).history(null, 1).get(0).id();
				peer.post(room, "two", first);
				peer.node().joinRoom(pending);
				peer.sync();
				assertThrows(InvalidInputException.class, () -> peer.post(local, "private", null));
				assertThrows(InvalidInputException.class, () -> peer.post(room, "bad reply", feed));
				assertTrue(engine.disableAdapter("p2p"));
				assertThrows(UnavailableException.class, peer::sync);
				assertTrue(engine.enableAdapter("p2p"));
				assertEquals(2, social.publicPeer(ctx).node().rooms().room(room).count());
			} finally {
				engine.close();
			}
		}
		try (var store = EtchStore.create(file)) {
			var engine = TestEngine.application(store).mount(key, config(false)).start();
			try {
				Engine.addDemoAssets(engine);
				var peer = engine.findAdapter(SocialAdapter.class).publicPeer(user(engine));
				assertEquals(java.util.Set.of(room, pending), java.util.Set.copyOf(peer.node().joinedRooms()));
				assertNull(peer.node().rooms().room(pending));
				assertNull(peer.node().rooms().room(local));
				assertEquals("Alice", peer.self().profile().name().toString());
				assertTrue(peer.self().follows().isFollowing(other));
				assertNotNull(peer.self().feed().getPost(feed));
				var restored = peer.node().rooms().room(room);
				assertEquals(peer.did(), restored.creatorDID());
				assertEquals(peer.did(), restored.get(first).actor());
				assertEquals(2, restored.count());
				assertTrue(restored.history(null, 2).stream().anyMatch(post -> first.equals(post.replyTo())));
				peer.post(room, "three", first);
				peer.sync();
				assertEquals(3, restored.count());
				peer.node().leaveRoom(room);
				peer.sync();
				assertTrue(engine.disableAdapter("p2p"));
				assertTrue(engine.enableAdapter("p2p"));
				var rejoined = engine.findAdapter(SocialAdapter.class).publicPeer(user(engine));
				assertEquals(java.util.List.of(pending), rejoined.node().joinedRooms());
				assertNull(rejoined.node().rooms().room(room));
				engine.deleteUser(engine.venueContext(), rejoined.did());
				assertThrows(AuthException.class, rejoined::self);
			} finally {
				engine.close();
			}
		}
	}

	@Test void exchangesPublicPostsAndRepliesWithAnIndependentPeer() throws Exception {
		var home = Engine.createTemp(config(false));
		var restarted = TestEngine.restartable(config(true));
		var desktop = restarted.start();
		Blob room;
		Blob original;
		try {
			Engine.addDemoAssets(home);
			Engine.addDemoAssets(desktop);
			var alice = home.findAdapter(SocialAdapter.class).publicPeer(user(home));
			var bob = desktop.findAdapter(SocialAdapter.class).publicPeer(user(desktop));
			room = bob.createRoom("On the network");
			bob.post(room, "hello", null);
			original = bob.node().rooms().room(room).history(null, 1).get(0).id();
			bob.self().profile().setName("Bob");
			bob.sync();
			alice.self().follows().follow(bob.did());
			alice.node().joinRoom(room);
			alice.sync();
			var signal = new TestSignal();
			try (var left = alice.node().getCursor().watch((a, b) -> signal.signal());
					var right = bob.node().getCursor().watch((a, b) -> signal.signal())) {
				var address = Transports.endpoint(bob.node().getHostAddress()).toString();
				alice.node().connect(PeerResolver.parse(address)).get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);
				bob.node().whenInboundConnectionUpgraded(home.getAccountKey()).get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);
				bob.node().getNodeServer().getPropagators().get(0).announceRoot();
				signal.await("Bob's public post and profile", () -> alice.node().rooms().room(room) != null
					&& alice.node().rooms().room(room).get(original) != null
					&& alice.node().social().user(bob.did()).profile().name() != null);
				assertEquals(bob.did(), alice.node().rooms().room(room).get(original).actor());
				alice.post(room, "hi", original);
				alice.sync();
				signal.await("Alice's reply", () -> bob.node().rooms().room(room).count() == 2);
				assertTrue(bob.node().rooms().room(room).history(null, 2).stream()
					.anyMatch(post -> original.equals(post.replyTo()) && alice.did().equals(post.actor())));
			}
		} finally {
			home.close();
			desktop.close();
		}
		// The receiver never called sync after the reply arrived.
		var next = restarted.start(config(false));
		try {
			Engine.addDemoAssets(next);
			var bob = next.findAdapter(SocialAdapter.class).publicPeer(user(next));
			assertTrue(bob.node().rooms().room(room).history(null, 2).stream()
				.anyMatch(post -> original.equals(post.replyTo())));
		} finally {
			next.close();
		}
	}
}
