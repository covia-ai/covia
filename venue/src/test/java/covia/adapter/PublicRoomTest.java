package covia.adapter;

import static covia.api.Abilities.SOCIAL_PUBLIC_ROOM_POST;
import static covia.api.Abilities.SOCIAL_PUBLIC_ROOM_READ;
import static covia.api.Fields.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.token.TokenAdapter;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

class PublicRoomTest {
	private static final String OPS = "v/ops/social/public/room/";
	private Engine engine;
	private RequestContext owner;
	private SocialAdapter social;
	private SocialPeer peer;
	private Blob key;
	private AString id;
	private AString path;
	private ACell read;
	private ACell post;

	@BeforeEach void setup() {
		engine = Engine.createTemp(Maps.of(Config.ADAPTERS, Maps.of("p2p", Maps.of("join", true)),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		Engine.addDemoAssets(engine);
		owner = RequestContext.of(convex.auth.did.DID.forKey(engine.getAccountKey()).append(":u:alice"));
		engine.admitUser(owner.getUserDID());
		social = engine.findAdapter(SocialAdapter.class);
		peer = social.publicPeer(owner);
		key = peer.createRoom("Public");
		id = RoomHistory.hex(key);
		path = Strings.create("x/social/public/room/" + id);
		read = Capability.create(path, SOCIAL_PUBLIC_ROOM_READ);
		post = Capability.create(path, SOCIAL_PUBLIC_ROOM_POST);
	}

	@AfterEach void stop() { engine.close(); }

	private RequestContext agent(String name, ACell... grants) {
		engine.jobs().invokeInternal("v/ops/agent/create", Maps.of(AGENT_ID, name, CONFIG,
			Maps.of(OPERATION, "v/ops/social/room/list", CAPS, Vectors.create(grants).conj(
				Capability.create(Strings.create(OPS), covia.api.Abilities.INVOKE)))), owner).join();
		return engine.stepContext(owner, Strings.create(name));
	}

	private CompletableFuture<ACell> invoke(RequestContext ctx, String op, Object... fields) {
		return engine.jobs().invokeInternal(OPS + op, Maps.of(fields), ctx).orTimeout(5, TimeUnit.SECONDS);
	}

	private void refused(Class<? extends Exception> type, CompletableFuture<ACell> result) {
		assertInstanceOf(type, assertThrows(CompletionException.class, result::join).getCause());
	}

	private ACell position(RequestContext ctx) {
		return RT.getIn(invoke(ctx, "read", ROOM, id).join(), OBSERVATION);
	}

	@Test void exactActionAndRoomAreMandatoryEvenForPrivilegedActors() {
		var reader = agent("reader", read);
		var writer = agent("writer", post);
		var broad = agent("broad", Capability.create(Strings.create("x/social/public/room"), SOCIAL_PUBLIC_ROOM_READ),
			Capability.create(path, Strings.create("*")));
		engine.jobs().invokeInternal("v/ops/agent/create", Maps.of(AGENT_ID, "unlimited", CONFIG,
			Maps.of(OPERATION, "v/ops/social/room/list", CAPS, "unrestricted")), owner).join();
		var unrestricted = engine.stepContext(owner, Strings.create("unlimited"));
		var other = RoomHistory.hex(peer.createRoom("Other"));
		refused(AuthException.class, invoke(reader, "post", ROOM, id, TEXT, "no"));
		refused(AuthException.class, invoke(writer, "read", ROOM, id));
		refused(AuthException.class, invoke(reader, "read", ROOM, other));
		refused(AuthException.class, invoke(writer, "post", ROOM, other, TEXT, "no"));
		refused(AuthException.class, invoke(broad, "read", ROOM, id));
		refused(AuthException.class, invoke(broad, "post", ROOM, id, TEXT, "no"));
		refused(AuthException.class, invoke(unrestricted, "post", ROOM, id, TEXT, "no"));
		refused(AuthException.class, invoke(unrestricted, "read", ROOM, id));
		refused(AuthException.class, invoke(owner, "read", ROOM, id));
		refused(AuthException.class, invoke(owner.withAgentId(writer.getAgentId()), "post", ROOM, id, TEXT, "no"));
		refused(AuthException.class, invoke(writer.withAgentId(reader.getAgentId()), "post", ROOM, id, TEXT, "no"));
		var tokens = engine.findAdapter(TokenAdapter.class);
		var issued = tokens.create(owner, Strings.create("writer-token"), writer.getAuthorityDID(),
			Maps.of("test", Maps.empty()), Vectors.of(post), null, tokens.administration());
		var token = engine.tokenContext(issued.token().reference());
		refused(AuthException.class, invoke(token, "post", ROOM, id, TEXT, "no"));
		refused(InvalidInputException.class, invoke(writer, "post", ROOM, id, TEXT, "no", FROM, owner.getUserDID()));
		refused(InvalidInputException.class, invoke(writer, "post", ROOM, id, TEXT, "no", REPLY_TO, other));
		assertEquals(0, peer.node().rooms().room(key).count());
		assertThrows(AuthException.class, () -> social.publicPeer(writer));
		assertThrows(AuthException.class, () -> engine.resolvePath(path, reader));
		assertNull(RT.getIn(engine.resolvePath(Strings.create("x/social"), owner), "public"));
	}

	@Test void waitWakesOnSignedReplyAndChecksReaderAgain() {
		var reader = agent("reader", read);
		var writer = agent("writer", post);
		peer.post(key, "question", null);
		var question = peer.node().rooms().room(key).history(null, 1).get(0);
		var before = position(reader);
		var wait = invoke(reader, "wait", ROOM, id, OBSERVATION, before);
		assertEquals(1, social.pendingWaits());
		var made = invoke(writer, "post", ROOM, id, TEXT, "answer", REPLY_TO, RoomHistory.hex(question.id())).join();
		assertEquals(writer.getAuthorityDID(), RT.getIn(made, FROM));
		assertEquals(convex.auth.did.DID.forKey(engine.getAccountKey()), RT.getIn(made, SIGNER));
		var signed = Blob.fromHex(RT.getIn(made, ID).toString());
		var room = peer.node().rooms().room(key);
		assertTrue(room.envelope(signed).checkSignature());
		assertEquals(question.id(), room.get(signed).replyTo());
		assertEquals(Vectors.of(made), RT.getIn(wait.join(), POSTS));
		var revoked = invoke(reader, "wait", ROOM, id, OBSERVATION, position(reader));
		engine.jobs().invokeInternal("v/ops/agent/update", Maps.of(AGENT_ID, reader.getAgentId(),
			CONFIG, Maps.of(CAPS, Vectors.empty())), owner).join();
		refused(AuthException.class, revoked);
		refused(AuthException.class, invoke(reader, "read", ROOM, id));
		assertEquals(0, social.pendingWaits());
	}

	@Test void waitAndHistoryPageAcrossFixedSnapshots() {
		var reader = agent("reader", read);
		var empty = position(reader);
		peer.post(key, "one", null);
		peer.post(key, "two", null);
		var history = invoke(reader, "read", ROOM, id, LIMIT, 1).join();
		var first = invoke(reader, "wait", ROOM, id, OBSERVATION, empty, LIMIT, 1).join();
		assertTrue(RT.bool(RT.getIn(first, MORE)));
		var older = invoke(reader, "read", ROOM, id, OBSERVATION, RT.getIn(history, OBSERVATION),
			BEFORE, RT.getIn(history, POSTS, 0, ID)).join();
		assertEquals(RT.getIn(older, POSTS), RT.getIn(first, POSTS));
		peer.post(key, "three", null);
		var next = invoke(reader, "wait", ROOM, id, OBSERVATION, RT.getIn(first, OBSERVATION)).join();
		assertEquals(RT.getIn(history, POSTS), RT.getIn(next, POSTS));
		assertFalse(RT.bool(RT.getIn(next, MORE)));
		var last = invoke(reader, "wait", ROOM, id, OBSERVATION, RT.getIn(next, OBSERVATION)).join();
		assertEquals("three", RT.getIn(last, POSTS, 0, TEXT).toString());
		var now = RT.getIn(last, OBSERVATION);
		var timed = invoke(reader, "wait", ROOM, id, OBSERVATION, now, TIMEOUT, 0).join();
		assertEquals(Vectors.empty(), RT.getIn(timed, POSTS));
		assertEquals(now, RT.getIn(timed, OBSERVATION));
		refused(InvalidInputException.class, invoke(agent("other", read), "wait", ROOM, id, OBSERVATION, now));
		var wait = invoke(reader, "wait", ROOM, id, OBSERVATION, now);
		var borrowed = SocialPeer.joined(peer.node(), key);
		peer.node().leaveRoom(key);
		assertThrows(UnavailableException.class, () -> SocialPeer.post(borrowed, peer.did(), engine.getKeyPair(), "stale", null));
		assertNull(peer.node().rooms().room(key));
		refused(InvalidInputException.class, wait);
		refused(InvalidInputException.class, invoke(reader, "read", ROOM, id));
		assertTrue(peer.node().joinedRooms().isEmpty());
	}

	@Test void eachObservationCoversTheFullSetIncludingLatePosts() {
		var signer = engine.getKeyPair();
		var rule = new convex.social.RoomLattice(convex.social.RoomLattice.createGenesis(signer),
			(did, signedBy) -> signer.getAccountKey().equals(signedBy));
		var time = new java.util.concurrent.atomic.AtomicLong(1000);
		var room = new convex.social.Room(new convex.lattice.cursor.Root<>(), rule, time::getAndDecrement);
		var history = new PublicRoomHistory();
		var actor = owner.getUserDID();
		var original = room.post(signer, "latest");
		var before = RT.ensureString(RT.getIn(history.read(actor, id, room.snapshot(), null, null, 5), OBSERVATION));
		room.repost(signer, original);
		assertNull(history.changes(actor, id, room.snapshot(), before, 1, false));
		var late = room.post(signer, "older");
		assertEquals(RoomHistory.hex(late), RT.getIn(history.changes(actor, id, room.snapshot(), before, 1, false), POSTS, 0, ID));
		for (int i = 0; i < RoomHistory.RETAIN; i++) {
			history.read(Strings.create("reader" + i), id, room.snapshot(), null, null, 1);
		}
		assertTrue(RT.bool(RT.getIn(history.changes(actor, id, room.snapshot(), before, 1, false), GAP)));
	}

	@Test void cancellationAndNodeReplacementReleaseWatches() {
		var reader = agent("reader", read);
		var before = position(reader);
		var request = Maps.of(ROOM, id, OBSERVATION, before);
		var cancel = engine.jobs().invokeOperation(OPS + "wait", request, reader);
		assertEquals(1, social.pendingWaits());
		cancel.cancel();
		assertEquals(0, social.pendingWaits());
		var wait = invoke(reader, "wait", ROOM, id, OBSERVATION, before);
		assertTrue(engine.disableAdapter("p2p"));
		refused(UnavailableException.class, wait);
		assertEquals(0, social.pendingWaits());
		assertTrue(engine.enableAdapter("p2p"));
		assertTrue(RT.bool(RT.getIn(invoke(reader, "wait", ROOM, id, OBSERVATION, before).join(), GAP)));
	}
}
