package covia.adapter;

import static covia.api.Fields.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.lattice.cursor.Root;
import convex.social.Room;
import convex.social.RoomLattice;
import convex.social.Rooms;
import convex.social.SignedSocialEvent;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.grid.Principals;
import covia.lattice.Covia;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class SocialAdapterTest {
	private static final String OPS = "v/ops/social/room/";
	private static final AString SELF = Strings.create("self");
	private static final AString TARGET = Strings.create("target");
	private static final AString IDS = Strings.create("ids");
	private final Engine engine = TestEngine.ENGINE;
	private final SocialAdapter social = (SocialAdapter) engine.getAdapter("social");
	private RequestContext owner;
	private AString room;

	@BeforeEach void create(TestInfo info) {
		owner = RequestContext.of(convex.auth.did.DID.forKey(engine.getAccountKey())
			.append(":u:" + TestEngine.uniqueName(info.getTestMethod().orElseThrow().getName())));
		engine.admitUser(owner.getUserDID());
		room = RT.ensureString(RT.getIn(call(owner, "create", NAME, "Planning"), ROOM));
		assertTrue(room.toString().matches("[0-9a-f]{44}0000"));
	}

	private CompletableFuture<ACell> invoke(RequestContext ctx, String op, Object... fields) {
		return engine.jobs().invokeInternal(OPS + op, Maps.of(fields), ctx).orTimeout(5, TimeUnit.SECONDS);
	}

	private ACell call(RequestContext ctx, String op, Object... fields) {
		return invoke(ctx, op, fields).join();
	}

	private void refused(Class<? extends Exception> type, RequestContext ctx, String op, Object... fields) {
		assertInstanceOf(type, assertThrows(CompletionException.class, () -> call(ctx, op, fields)).getCause());
	}

	private ACell position(RequestContext ctx) {
		return RT.getIn(call(ctx, "read", ROOM, room), OBSERVATION);
	}

	private ACell changes(ACell observation, int limit) {
		return call(owner, "wait", ROOM, room, OBSERVATION, observation, LIMIT, limit, TIMEOUT, 0);
	}

	private AString path() { return Strings.create(SocialAdapter.VIEW_PATH + "/" + room); }

	@Test void historyAndWaitPinBothEndsAndRetryWithoutAcknowledging() {
		ACell empty = position(owner);
		ACell first = call(owner, "post", ROOM, room, TEXT, "first", REQUEST_ID, "once");
		assertEquals(first, call(owner, "post", ROOM, room, TEXT, "first", REQUEST_ID, "once"));
		refused(ConflictException.class, owner, "post", ROOM, room, TEXT, "other", REQUEST_ID, "once");
		ACell reply = call(owner, "post", ROOM, room, TEXT, "next", REPLY_TO, RT.getIn(first, ID));
		assertEquals(RT.getIn(first, ID), RT.getIn(reply, REPLY_TO));
		ACell page = call(owner, "read", ROOM, room, LIMIT, 1);
		assertTrue(RT.bool(RT.getIn(page, MORE)));
		ACell start = changes(empty, 1);
		assertEquals(start, changes(empty, 1));
		assertTrue(RT.bool(RT.getIn(start, MORE)));
		ACell third = call(owner, "post", ROOM, room, TEXT, "third");
		ACell finish = changes(RT.getIn(start, OBSERVATION), 10);
		assertFalse(RT.bool(RT.getIn(finish, MORE)));
		assertEquals(RT.getIn(page, POSTS), RT.getIn(finish, POSTS));
		ACell older = call(owner, "read", ROOM, room, OBSERVATION, RT.getIn(page, OBSERVATION),
			BEFORE, RT.getIn(page, POSTS, 0, ID));
		assertEquals(RT.getIn(start, POSTS), RT.getIn(older, POSTS));
		assertFalse(RT.bool(RT.getIn(older, MORE)));
		assertEquals(Vectors.of(third), RT.getIn(changes(RT.getIn(finish, OBSERVATION), 10), POSTS));
		assertEquals(Vectors.empty(), RT.getIn(changes(position(owner), 10), POSTS));
		assertEquals(3, social.posts(owner, room).count());
	}

	@Test void directoryHistoryAndWaitIgnoreReposts() {
		var first = call(owner, "post", ROOM, room, TEXT, "first");
		var read = position(owner);
		var manager = new Rooms(Covia.entry(engine.adapterState("social").cursor(), ROOMS)).get(Blob.fromHex(room.toString()));
		manager.setWriter(engine.getAccountKey(), true);
		var reference = manager.room().repost(engine.getKeyPair(), Blob.fromHex(RT.getIn(first, ID).toString()));
		manager.setWriter(engine.getAccountKey(), false);
		assertEquals(2, manager.room().events().count());
		assertEquals(1, RT.ensureLong(RT.getIn(engine.resolvePath(path(), owner), COUNT)).longValue());
		assertEquals(Vectors.of(first), RT.getIn(call(owner, "read", ROOM, room), POSTS));
		assertEquals(Vectors.empty(), RT.getIn(changes(read, 1), POSTS));
		assertEquals(read, position(owner));
		assertEquals(1, social.posts(owner, room).count());
		refused(InvalidInputException.class, owner, "post", ROOM, room, TEXT, "reply", REPLY_TO, reference.toHexString());
	}

	@Test void aGrantFollowsOnlyItsIDAndTheVenueSignsOnlyForTheCaller() {
		AString did = owner.getUserDID();
		var caps = Vectors.of(Capability.create(path(), Capability.CRUD_READ),
			Capability.create(path(), Abilities.SOCIAL_ROOM_POST));
		callAgentCreate(did, "writer", caps);
		callAgentCreate(did, "sibling", Vectors.empty());
		var writer = engine.context(did, Principals.agentDID(did, Strings.create("writer")));
		var sibling = engine.context(did, Principals.agentDID(did, Strings.create("sibling")));
		ACell question = call(owner, "post", ROOM, room, TEXT, "ready?");
		ACell made = call(writer, "post", ROOM, room, TEXT, "hello", REPLY_TO, RT.getIn(question, ID));
		assertEquals(writer.getAuthorityDID(), RT.getIn(made, FROM));
		assertEquals(convex.auth.did.DID.forKey(engine.getKeyPair().getAccountKey()), RT.getIn(made, SIGNER));
		var state = engine.adapterState("social");
		var manager = new Rooms(Covia.entry(state.cursor(), ROOMS)).get(Blob.fromHex(room.toString()));
		assertTrue(manager.writers().isEmpty());
		Blob key = Blob.fromHex(RT.getIn(made, ID).toString());
		assertTrue(SignedSocialEvent.validID(key));
		assertEquals(12, SignedSocialEvent.shortID(key).length());
		assertTrue(manager.room().envelope(key).checkSignature());
		assertEquals(writer.getAuthorityDID(), manager.room().get(key).actor());
		assertEquals(did, manager.room().get(manager.room().get(key).replyTo()).actor());
		assertFalse(manager.canPost(did, engine.getAccountKey()));
		assertFalse(manager.canPost(writer.getAuthorityDID(), engine.getAccountKey()));
		var replica = new Rooms(new Root<>()).join(manager.genesis());
		replica.setWriter(did, true);
		assertFalse(replica.canPost(writer.getAuthorityDID(), engine.getAccountKey()));
		replica.setWriter(writer.getAuthorityDID(), true);
		assertTrue(replica.canPost(writer.getAuthorityDID(), engine.getAccountKey()));
		assertFalse(replica.canPost(writer.getAuthorityDID(), AKeyPair.generate().getAccountKey()));
		assertFalse(replica.canPost(sibling.getAuthorityDID(), engine.getAccountKey()));
		assertEquals(made, social.posts(owner, room).get(key));
		assertThrows(AuthException.class, () -> social.posts(sibling, room));
		refused(AuthException.class, sibling, "read", ROOM, room);
		refused(AuthException.class, sibling, "post", ROOM, room, TEXT, "no");
		refused(AuthException.class, writer, "delete", ROOM, room);
		refused(AuthException.class, writer, "create", NAME, "other");
		refused(InvalidInputException.class, writer, "wait", ROOM, room, OBSERVATION, position(owner), TIMEOUT, 0);
		var renamed = call(owner, "update", ROOM, room, NAME, "Final", DESCRIPTION, "ready");
		assertEquals(renamed, engine.resolvePath(path(), writer));
		assertNull(RT.getIn(renamed, POSTS));
		ACell other = RT.getIn(call(owner, "create", NAME, "Planning"), ROOM);
		assertNotEquals(room, other);
		assertEquals(Vectors.of(renamed), RT.getIn(call(writer, "list"), ROOMS));
		refused(AuthException.class, writer, "post", ROOM, other, TEXT, "no");
		assertEquals(renamed, RT.getIn(engine.resolvePath(Strings.create(SocialAdapter.VIEW_PATH), owner), room));
	}

	@Test void publicPostingCannotAuthoriseTheVenueToSignForAnExternalKey() {
		var external = RequestContext.of(convex.auth.did.DID.forKey(AKeyPair.generate().getAccountKey()));
		call(owner, "update", ROOM, room, PUBLIC, Vectors.of("read", "post"));
		try {
			assertNotNull(position(external));
			refused(AuthException.class, external, "post", ROOM, room, TEXT, "not hosted");
			assertTrue(social.posts(owner, room).isEmpty());
		} finally {
			call(owner, "delete", ROOM, room);
		}
	}

	private void callAgentCreate(AString did, String id, ACell caps) {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(AGENT_ID, id, CONFIG,
			Maps.of(OPERATION, "v/test/ops/echo", CAPS, caps)), RequestContext.of(did)).awaitResult(5000);
	}

	@Test void aTokenIsAttributedAndCannotUsePublicRightsBeyondItsScope() {
		var tokens = (TokenAdapter) engine.getAdapter("token");
		var name = Strings.create("editor");
		var caps = Vectors.of(Capability.create(path(), Abilities.SOCIAL_ROOM_POST));
		var issued = tokens.create(owner, name, Maps.of("test", Maps.empty()), caps, null, tokens.administration());
		var ctx = engine.tokenContext(issued.token().reference());
		assertThrows(AuthException.class, () -> social.publicPeer(ctx));
		call(owner, "update", ROOM, room, PUBLIC, Vectors.of("read", "post"));
		try {
			refused(AuthException.class, ctx, "read", ROOM, room);
			refused(AuthException.class, ctx, "update", ROOM, room, NAME, "no");
			ACell post = call(ctx, "post", ROOM, room, TEXT, "one", REQUEST_ID, "a");
			assertEquals(name, RT.getIn(post, VIA));
			assertEquals(issued.token().reference().getHash(), RT.getIn(post, FINGERPRINT));
			assertEquals(owner.getAuthorityDID(), RT.getIn(post, FROM));
			assertEquals(post, RT.getIn(call(owner, "read", ROOM, room), POSTS, 0));
			assertNull(RT.getIn(post, TOKEN));
			assertNotEquals(RT.getIn(post, ID), RT.getIn(call(owner, "post", ROOM, room, TEXT, "one", REQUEST_ID, "a"), ID));
		} finally {
			call(owner, "delete", ROOM, room);
		}
	}

	@Test void revokingTheReadersTokenWhileWaitingWithholdsTheNextPost() {
		var tokens = (TokenAdapter) engine.getAdapter("token");
		var name = Strings.create("reader");
		var caps = Vectors.of(Capability.create(path(), Capability.CRUD_READ));
		var issued = tokens.create(owner, name, Maps.of("test", Maps.empty()), caps, null, tokens.administration());
		var reader = engine.tokenContext(issued.token().reference());
		var wait = invoke(reader, "wait", ROOM, room, OBSERVATION, position(reader));
		tokens.delete(owner, name, tokens.administration());
		call(owner, "post", ROOM, room, TEXT, "private");
		assertInstanceOf(AuthException.class, assertThrows(CompletionException.class, wait::join).getCause());
	}

	private ACell notify(RequestContext ctx, String op, Object... fields) {
		return engine.jobs().invokeInternal("v/ops/notify/" + op, Maps.of(fields), ctx).orTimeout(5, TimeUnit.SECONDS).join();
	}

	private ACell source() { return RT.getIn(call(owner, "read", ROOM, room), SOURCE); }

	/** A tool with an access token of the owner's that may read, post in and follow the room. */
	private RequestContext tool(String name) {
		var tokens = (TokenAdapter) engine.getAdapter("token");
		var client = Strings.create("x/notify/client");
		var caps = Vectors.of(Capability.create(path(), Capability.CRUD_READ), Capability.create(path(), Abilities.SOCIAL_ROOM_POST),
			Capability.create(client, Abilities.NOTIFY_READ), Capability.create(client, Abilities.NOTIFY_SUBSCRIBE),
			Capability.create(client, Abilities.NOTIFY_UPDATE));
		var issued = tokens.create(owner, Strings.create(name), Maps.of("test", Maps.empty()), caps, null, tokens.administration());
		var ctx = engine.tokenContext(issued.token().reference());
		notify(ctx, "subscribe", TARGET, TOKEN, SOURCE, source());
		return ctx;
	}

	private static AVector<ACell> keys(ACell page) {
		return RT.ensureVector(RT.getIn(page, ITEMS)).map(item -> RT.getIn(item, KEY));
	}

	private AVector<ACell> told(RequestContext ctx, ACell target) { return keys(notify(ctx, "poll", TARGET, target)); }

	@Test void followersAreToldOfEveryPostButTheirOwn() {
		notify(owner, "subscribe", SOURCE, source());
		RequestContext one = tool("one");
		RequestContext two = tool("two");
		var waiting = engine.jobs().invokeInternal("v/ops/notify/wait", Maps.of(TARGET, TOKEN), two).orTimeout(5, TimeUnit.SECONDS);
		ACell byOne = RT.getIn(call(one, "post", ROOM, room, TEXT, "from one", REQUEST_ID, "a"), ID);
		call(one, "post", ROOM, room, TEXT, "from one", REQUEST_ID, "a");
		ACell got = waiting.join();
		assertEquals(byOne, RT.getIn(got, ITEMS, 0, KEY), "a tool is told of another tool's post, though both act as one principal");
		assertEquals(source(), RT.getIn(got, ITEMS, 0, SOURCE));
		ACell detail = notify(two, "get", TARGET, TOKEN, ID, RT.getIn(got, ITEMS, 0, ID));
		assertEquals(room, RT.getIn(detail, DATA, ROOM));
		assertEquals(Strings.create("one"), RT.getIn(detail, DATA, VIA));
		assertFalse(detail.toString().contains("from one"), "what was said stays in the room");

		assertEquals(Vectors.empty(), told(one, TOKEN), "nobody is told of their own post");
		assertEquals(Vectors.of(byOne), told(owner, SELF), "the person is told what their tool posts, and a retry says it once");
		ACell byOwner = RT.getIn(call(owner, "post", ROOM, room, TEXT, "from the owner"), ID);
		assertEquals(Vectors.of(byOne), told(owner, SELF));
		assertEquals(Vectors.of(byOwner), told(one, TOKEN));
		assertEquals(Vectors.of(byOne, byOwner), told(two, TOKEN));
	}

	@Test void onlyReadersFollowARoomAndItsRemovalForgetsThem(TestInfo info) {
		var visitor = RequestContext.of(Strings.create(TestEngine.uniqueDID(info) + "-visitor"));
		engine.admitUser(visitor.getUserDID());
		ACell source = source();
		assertInstanceOf(AuthException.class,
			assertThrows(CompletionException.class, () -> notify(visitor, "subscribe", SOURCE, source)).getCause());
		call(owner, "update", ROOM, room, PUBLIC, Vectors.of("read"));
		notify(visitor, "subscribe", SOURCE, source);
		ACell first = RT.getIn(call(owner, "post", ROOM, room, TEXT, "open"), ID);
		assertEquals(Vectors.of(first), told(visitor, SELF));
		call(owner, "update", ROOM, room, PUBLIC, Vectors.empty());
		call(owner, "post", ROOM, room, TEXT, "closed");
		assertEquals(Vectors.empty(), told(visitor, SELF));
		call(owner, "update", ROOM, room, PUBLIC, Vectors.of("read"));
		assertEquals(Vectors.of(first), told(visitor, SELF), "a post made while it was closed to them was never sent");
		var notes = engine.adapterState("notify");
		assertNotNull(RT.getIn(notes.get(), "subscriptions", source));
		call(owner, "delete", ROOM, room);
		assertNull(RT.getIn(notes.get(), "subscriptions", source));
		assertNull(RT.getIn(notes.get(), "active", Maps.of(PRINCIPAL, visitor.getUserDID())));
	}

	@Test void postingRunsNoGateThatGuardsAFollowersAccess() {
		RequestContext reader = tool("reader");
		// It passes whenever it runs, so being told would show that the poster's transaction ran it.
		engine.jobs().invokeOperation("v/ops/rule/create", Maps.of(NAME, "ask", Capability.WITH, path(), Capability.CAN, Capability.CRUD_READ,
			Capability.NB, Maps.of("gate", "v/test/ops/allowgate")), owner).awaitResult(5000);
		say(owner, "guarded");
		assertEquals(1, RT.ensureVector(RT.getIn(call(reader, "read", ROOM, room), POSTS)).count(), "a read of the room runs it");
		assertEquals(Vectors.empty(), told(reader, TOKEN));
		engine.jobs().invokeOperation("v/ops/rule/delete", Maps.of(NAME, "ask"), owner).awaitResult(5000);
		assertEquals(Vectors.of(say(owner, "open")), told(reader, TOKEN));
	}

	@Test void aRunOfAutomatedPostsGoesQuietUntilAPersonPosts() {
		RequestContext one = tool("one");
		RequestContext two = tool("two");
		for (int i = 0; i < SocialAdapter.AUTOMATED_WAKES; i++) {
			var from = i % 2 == 0 ? one : two;
			assertEquals(Vectors.of(say(from, "turn " + i)), wakes(from == one ? two : one));
		}
		var open = engine.jobs().invokeInternal("v/ops/notify/wait", Maps.of(TARGET, TOKEN), two).orTimeout(5, TimeUnit.SECONDS);
		ACell quiet = say(one, "still here");
		assertEquals(Vectors.empty(), keys(notify(two, "wait", TARGET, TOKEN, TIMEOUT, 0)));
		assertEquals(Vectors.of(quiet), told(two, TOKEN), "it is listed as ever");
		ACell person = say(owner, "go on");
		assertEquals(Vectors.of(quiet, person), keys(open.join()), "a wait already open holds through it too");
		assertEquals(Vectors.of(quiet, person), wakes(two));
		assertEquals(Vectors.of(say(one, "thanks")), wakes(two));
	}

	private ACell say(RequestContext ctx, String text) { return RT.getIn(call(ctx, "post", ROOM, room, TEXT, text), ID); }

	/** The posts that end a tool's wait, which it then archives. */
	private AVector<ACell> wakes(RequestContext ctx) {
		ACell got = notify(ctx, "wait", TARGET, TOKEN);
		notify(ctx, "archive", TARGET, TOKEN, IDS, RT.ensureVector(RT.getIn(got, ITEMS)).map(item -> RT.getIn(item, ID)));
		return keys(got);
	}

	@Test void concurrentRetriesAdmitOneSignedPostPerRequest() {
		var attempts = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(
			() -> call(owner, "post", ROOM, room, TEXT, "same", REQUEST_ID, "request-" + (i % 2)),
			AAdapter.VIRTUAL_EXECUTOR)).toList();
		assertEquals(2, attempts.stream().map(CompletableFuture::join).distinct().count());
		assertEquals(2, social.posts(owner, room).count());
	}

	@Test void waitWakesOnPostRevocationAndRemoval(TestInfo info) {
		var visitor = RequestContext.of(Strings.create(TestEngine.uniqueDID(info) + "-visitor"));
		assertNull(RT.getIn(engine.resolvePath(Strings.create(SocialAdapter.VIEW_PATH), visitor), room));
		refused(AuthException.class, visitor, "read", ROOM, room);
		call(owner, "update", ROOM, room, PUBLIC, Vectors.of("read"));
		refused(AuthException.class, visitor, "post", ROOM, room, TEXT, "no");
		var wait = invoke(visitor, "wait", ROOM, room, OBSERVATION, position(visitor));
		var made = call(owner, "post", ROOM, room, TEXT, "news");
		assertEquals(Vectors.of(made), RT.getIn(wait.join(), POSTS));
		var revoked = invoke(visitor, "wait", ROOM, room, OBSERVATION, position(visitor));
		call(owner, "update", ROOM, room, PUBLIC, Vectors.empty());
		assertInstanceOf(AuthException.class, assertThrows(CompletionException.class, revoked::join).getCause());
		var gone = invoke(owner, "wait", ROOM, room, OBSERVATION, position(owner));
		call(owner, "delete", ROOM, room);
		assertInstanceOf(NotFoundException.class, assertThrows(CompletionException.class, gone::join).getCause());
	}

	@Test void rejectsMalformedInputAndSpoofedAuthors() {
		refused(InvalidInputException.class, owner, "post", ROOM, room, TEXT, " ");
		refused(InvalidInputException.class, owner, "post", ROOM, room, TEXT, "spoof", FROM, "another");
		refused(InvalidInputException.class, owner, "post", ROOM, room, TEXT, "x", REPLY_TO, "0".repeat(48));
		for (String bad : new String[]{"0".repeat(32), "0".repeat(80), "A".repeat(44) + "0000", "0".repeat(47) + "1"}) {
			refused(InvalidInputException.class, owner, "read", ROOM, bad);
			refused(InvalidInputException.class, owner, "read", ROOM, room, BEFORE, bad);
			refused(InvalidInputException.class, owner, "post", ROOM, room, TEXT, "x", REPLY_TO, bad);
			assertThrows(InvalidInputException.class, () -> social.posts(owner, Strings.create(bad)));
		}
		refused(InvalidInputException.class, owner, "read", ROOM, room, LIMIT, -1);
		refused(InvalidInputException.class, owner, "update", ROOM, room, PUBLIC, Vectors.of("bad"));
		refused(InvalidInputException.class, owner, "wait", ROOM, room, OBSERVATION, "wrong");
		assertTrue(social.posts(owner, room).isEmpty());
	}

	@Test void aLateEntrySortsBeforeTheReadAndAnExpiredObservationReportsAGap() {
		var key = engine.getKeyPair();
		var rule = new RoomLattice(RoomLattice.createGenesis(key), (actor, signer) -> key.getAccountKey().equals(signer));
		var clock = new AtomicLong(1000);
		var history = new Room(new Root<>(), rule, clock::getAndDecrement);
		var read = history.post(key, "read already");
		AMap<AString, ACell> local = Maps.of(HISTORY, Vectors.empty());
		var first = new RoomHistory(room, history.snapshot(), local);
		AString token = RT.ensureString(RT.getIn(first.read(owner, null, null, 1), OBSERVATION));
		var reference = history.repost(key, read);
		var afterRepost = new RoomHistory(room, history.snapshot(), local);
		assertNull(afterRepost.changes(owner, token, 1, false));
		assertEquals(1, afterRepost.posts().count());
		assertFalse(afterRepost.posts().containsKey(reference));
		for (int i = 0; i <= RoomHistory.RETAIN; i++) {
			local = local.assoc(HISTORY, RoomHistory.retaining(local, history.value()));
			var late = history.post(key, "late");
			var now = new RoomHistory(room, history.snapshot(), local);
			if (i == 0) {
				assertEquals(2, now.posts().count());
				assertEquals(2, RT.ensureVector(RT.getIn(now.read(owner, null, null, 3), POSTS)).count());
				assertEquals(RoomHistory.hex(late), RT.getIn(now.changes(owner, token, 1, false), POSTS, 0, ID));
				assertEquals(first.read(owner, null, null, 2), now.read(owner, token, null, 2));
			}
			if (i == RoomHistory.RETAIN) {
				assertTrue(RT.bool(RT.getIn(now.changes(owner, token, 1, false), GAP)));
				assertTrue(RT.bool(RT.getIn(now.read(owner, token, null, 1), GAP)));
			}
		}
	}
}
