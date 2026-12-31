package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.ucan.Capability;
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
import convex.social.SignedSocialEvent;
import convex.social.SocialEvent;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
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

	@Test void agentCanPublishOnlyToItsOwnFeedAndHasNoStandingSigner() {
		var engine = Engine.createTemp(config(false));
		try {
			Engine.addDemoAssets(engine);
			var owner = user(engine);
			var social = engine.findAdapter(SocialAdapter.class);
			var desktop = social.publicPeer(owner);
			var id = Strings.create("writer");
			engine.jobs().invokeInternal("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id, Fields.CONFIG,
				Maps.of(Fields.OPERATION, "v/ops/social/room/list")), owner).join();
			var ctx = engine.stepContext(engine.harnessContext(owner.getUserDID(), id), id);
			var actor = owner.getUserDID().append(":g:writer");
			assertEquals(actor, ctx.getAuthorityDID());
			assertThrows(AuthException.class, () -> social.publicPeer(ctx));
			var post = social.postPublicAsAgent(ctx, "signed by writer", null, null);
			assertTrue(SignedSocialEvent.validID(post));
			var feed = desktop.node().social().user(actor).feed();
			assertEquals(actor, feed.getPost(post).get(SocialEvent.AUTHOR));
			assertEquals(engine.getAccountKey(), feed.events().get(post).getAccountKey());
			assertTrue(feed.events().get(post).checkSignature());
			assertEquals(0, desktop.self().feed().count());
			assertThrows(IllegalStateException.class, () -> feed.post("no signer left"));
			var parent = desktop.self().feed().post("question");
			var reply = social.postPublicAsAgent(ctx, "answer", parent, desktop.did());
			assertEquals(parent, feed.getPost(reply).get(SocialEvent.REPLY_TO));
			assertEquals(desktop.did(), feed.getPost(reply).get(SocialEvent.REPLY_DID));
			assertEquals(actor, feed.getPost(reply).get(SocialEvent.AUTHOR));
			assertTrue(desktop.node().joinedRooms().isEmpty());

			var tokens = engine.findAdapter(TokenAdapter.class);
			var issued = tokens.create(owner, Strings.create("writer-token"), actor, Maps.of("test", Maps.empty()),
				Vectors.empty(), null, tokens.administration());
			var token = engine.tokenContext(issued.token().reference());
			assertEquals(actor, token.getAuthorityDID());
			for (var invalid : new RequestContext[] {null, owner, token, owner.withAgentId(id),
					RequestContext.of(actor), ctx.withAgentId(Strings.create("sibling")),
					RequestContext.ofAgent(owner.getUserDID(), Strings.create("missing")),
					RequestContext.ofAgent(DID.forKey(AKeyPair.generate().getAccountKey()).append(":u:other"), id)}) {
				assertThrows(AuthException.class, () -> social.postPublicAsAgent(invalid, "spoof", null, null));
			}
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, " ", null, null));
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, "é".repeat(17000), null, null));
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, "x", parent, null));
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, "x", null, desktop.did()));
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, "x", Blob.EMPTY, desktop.did()));
			assertThrows(InvalidInputException.class, () -> social.postPublicAsAgent(ctx, "x", parent, Strings.create("invalid")));
			engine.jobs().invokeInternal("v/ops/agent/delete", Maps.of(Fields.AGENT_ID, id), owner).join();
			assertThrows(AuthException.class, () -> social.postPublicAsAgent(ctx, "removed", null, null));
			assertEquals(2, feed.count());
		} finally {
			engine.close();
		}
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
				assertTrue(restored.history(null, 2).stream().anyMatch(post -> post.replyTo() != null && first.equals(post.replyTo())));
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
					.anyMatch(post -> post.replyTo() != null && original.equals(post.replyTo()) && alice.did().equals(post.actor())));

				// An incoming merge wakes an agent, whose signed reply crosses the same link.
				var path = Strings.create("x/social/public/room/" + room.toHexString());
				var grants = Vectors.of(Capability.create(path, Abilities.SOCIAL_PUBLIC_ROOM_READ),
					Capability.create(path, Abilities.SOCIAL_PUBLIC_ROOM_POST));
				var owner = user(home);
				var agentId = Strings.create("partner");
				home.jobs().invokeInternal("v/ops/agent/create", Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG,
					Maps.of(Fields.OPERATION, "v/ops/social/room/list", Fields.CAPS, grants)), owner).join();
				var partner = home.stepContext(owner, agentId);
				String ops = "v/ops/social/public/room/";
				AMap<AString, ACell> request = Maps.of(Fields.ROOM, room.toHexString());
				var read = home.jobs().invokeInternal(ops + "read", request, partner).join();
				var waiting = home.jobs().invokeInternal(ops + "wait",
					request.assoc(Fields.OBSERVATION, RT.getIn(read, Fields.OBSERVATION)), partner);
				bob.post(room, "anyone there?", null);
				bob.sync();
				var page = waiting.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);
				assertEquals(bob.did(), RT.getIn(page, Fields.POSTS, 0, Fields.FROM));
				var parent = RT.getIn(page, Fields.POSTS, 0, Fields.ID);
				var reply = home.jobs().invokeInternal(ops + "post", request.assoc(Fields.REPLY_TO, parent)
					.assoc(Fields.TEXT, Strings.create("yes")), partner).join();
				var replyID = Blob.fromHex(RT.getIn(reply, Fields.ID).toString());
				signal.await("agent reply", () -> bob.node().rooms().room(room).get(replyID) != null);
				var received = bob.node().rooms().room(room).get(replyID);
				assertEquals(partner.getAuthorityDID(), received.actor());
				assertEquals(parent, RoomHistory.hex(received.replyTo()));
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
			assertEquals(4, bob.node().rooms().room(room).count());
		} finally {
			next.close();
		}
	}
}
