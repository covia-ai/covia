package covia.adapter.notify;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Principals;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class NotificationAdapterTest {
	private static final AString AGENT = Strings.create("reader");
	private static final AMap<AString, ACell> CONFIG = Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true));
	private static Engine roomVenue;
	private AString owner;
	private RequestContext alice;
	private RequestContext bob;
	private ACell feed;
	private Engine engine;

	// The custom transition and room source are local to this venue.
	@BeforeAll static void install() {
		roomVenue = Engine.createTemp(CONFIG);
		Engine.addDemoAssets(roomVenue);
	}

	@AfterAll static void stop() { roomVenue.close(); }

	@BeforeEach void start(TestInfo info) {
		engine = TestEngine.ENGINE;
		owner = TestEngine.uniqueDID(info);
		alice = RequestContext.of(owner);
		bob = RequestContext.of(TestEngine.uniqueDID(owner + "-bob"));
		feed = Maps.of("principal", owner);
	}

	@AfterEach void close() {
		if (engine != TestEngine.ENGINE && engine != roomVenue) engine.close();
	}

	private ACell run(RequestContext ctx, String op, Object... args) {
		return engine.jobs().invokeOperation("v/ops/" + op, Maps.of(args), ctx).awaitResult(5000);
	}

	private ACell call(String op, Object... args) { return run(alice, "notify/" + op, args); }

	private static AVector<ACell> items(ACell result) { return RT.ensureVector(RT.getIn(result, "items")); }

	private ACell post(String key) {
		return RT.getIn(call("publish", "key", key, "name", key, "type", "post", "data", Vectors.of(1, 2)), "id");
	}

	@Test void activeOnlyAndOriginalAudienceSurviveRestartAndRetry() throws Exception {
		TestEngine.Restartable venue = TestEngine.restartable(CONFIG);
		engine = venue.start();
		Engine.addDemoAssets(engine);
		ACell before = post("before");
		call("subscribe", "source", feed, "types", Vectors.of("post"));
		assertEquals(1, items(call("subscriptions")).count());
		ACell first = post("first");
		call("publish", "name", "filtered", "type", "other");
		ACell last = post("last");
		assertEquals(2, items(call("poll")).count());
		assertEquals(first, RT.getIn(call("poll", "limit", 1), "next"));
		assertNull(RT.getIn(call("poll"), "items", 0, "data"));
		assertEquals(Vectors.of(1, 2), RT.getIn(call("get", "id", first), "data"));
		assertThrows(JobFailedException.class, () -> call("get", "id", before));
		assertEquals(2, items(call("poll", "view", "unread")).count());
		call("mark-read", "ids", Vectors.of(first));
		assertEquals(2, items(call("poll")).count());
		assertEquals(last, RT.getIn(call("poll", "view", "unread"), "items", 0, "id"));
		assertEquals(last, RT.getIn(call("digest"), "items", 0, "id"));
		call("archive", "ids", Vectors.of(first));
		call("unsubscribe", "source", feed);
		engine.syncState();
		engine.close();
		engine = venue.start();
		Engine.addDemoAssets(engine);
		assertEquals(first, post("first"));
		assertEquals(Vectors.of(1, 2), RT.getIn(call("get", "id", before, "source", feed), "data"));
		call("mark-read", "ids", Vectors.of(first));
		assertEquals(last, RT.getIn(call("poll", "after", first), "items", 0, "id"));
		assertEquals(1, items(call("poll")).count());
		assertEquals(CVMBool.FALSE, RT.getIn(call("get", "id", first), "delivery", "active"));
		assertNull(RT.getIn(call("get", "id", first), "delivery", "readAt"));
		assertEquals(Vectors.of(feed), RT.getIn(call("history", "source", feed), "items", 1, "recipients"));
		assertThrows(JobFailedException.class, () -> call("publish", "name", "changed", "type", "post", "key", "first"));
	}

	@Test void accessAndInputChecks() {
		call("subscribe", "source", feed);
		ACell id = post("private");
		assertThrows(JobFailedException.class, () -> run(bob, "notify/subscribe", "source", feed));
		assertThrows(JobFailedException.class, () -> run(bob, "notify/history", "source", feed));
		assertThrows(JobFailedException.class, () -> run(bob, "notify/get", "id", id));
		assertThrows(JobFailedException.class, () -> call("publish", "source", feed, "name", "spoof", "type", "post"));
		assertThrows(JobFailedException.class, () -> call("poll", "after", "zz"));
		assertThrows(JobFailedException.class, () -> call("poll", "limit", -1L));
		assertThrows(JobFailedException.class, () -> call("archive", "ids", Vectors.of(id, "bad")));
		assertEquals(1, items(call("poll")).count());
		assertThrows(JobFailedException.class, () -> call("prune", "before", Long.MAX_VALUE));
	}

	@Test void simultaneousPublicationsAndRetries() {
		call("subscribe", "source", feed);
		try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
			var calls = java.util.stream.IntStream.range(0, 16)
				.mapToObj(i -> CompletableFuture.supplyAsync(() -> post("race-" + (i % 8)), pool)).toList();
			assertEquals(8, calls.stream().map(CompletableFuture::join).distinct().count());
		}
		var rows = items(call("poll"));
		assertEquals(8, rows.count());
		for (int i = 1; i < rows.count(); i++) {
			assertTrue(RT.getIn(rows, i - 1, "id").toString().compareTo(RT.getIn(rows, i, "id").toString()) < 0);
		}
	}

	private RequestContext client(ACell caps) {
		ACell issued = run(alice, "mcp/create-token", "name", "reader", "tools", Vectors.of("v/ops/notify/poll",
			"v/ops/notify/subscribe", "v/ops/notify/archive"), "caps", caps);
		return engine.tokenContext(engine.tokens().lookup(RT.getIn(issued, "token").toString()));
	}

	@Test void scopedClientCannotUseIssuerInboxOrArchiveWithReadOnlyRights() {
		RequestContext client = client(Vectors.of(
			Capability.create(Strings.create("x/notify/feed"), Abilities.NOTIFY_READ),
			Capability.create(Strings.create("x/notify/client"), Abilities.NOTIFY_READ),
			Capability.create(Strings.create("x/notify/client"), Abilities.NOTIFY_SUBSCRIBE),
			Capability.create(Strings.create("v/ops/notify/"), Abilities.INVOKE)));
		run(client, "notify/subscribe", "source", feed, "target", "token");
		ACell id = post("scoped");
		assertEquals(1, items(run(client, "notify/poll", "target", "token")).count());
		assertThrows(JobFailedException.class, () -> run(client, "notify/poll", "target", "self"));
		assertThrows(JobFailedException.class, () -> run(client, "notify/archive", "target", "token", "ids", Vectors.of(id)));
	}

	@Test void clientIdentityIsIndependentAndCannotBeReclaimedByName() {
		RequestContext token = client(Config.UNRESTRICTED);
		call("subscribe", "source", feed);
		run(token, "notify/subscribe", "source", feed, "target", "token");
		ACell id = post("both");
		assertThrows(JobFailedException.class, () -> run(token, "notify/poll"));
		run(token, "notify/archive", "target", "token", "ids", Vectors.of(id));
		assertTrue(items(run(token, "notify/poll", "target", "token")).isEmpty());
		assertEquals(1, items(call("poll")).count());
		post("old");
		run(alice, "mcp/delete-token", "name", "reader");
		assertTrue(items(run(client(Config.UNRESTRICTED), "notify/poll", "target", "token")).isEmpty());
	}

	@Test void clockRollbackAndBoundedPruning() {
		Blob a = NotificationStore.nextId(null, 500);
		Blob b = NotificationStore.nextId(a, 499);
		assertTrue(a.compareTo(b) < 0);
		assertTrue(b.compareTo(NotificationStore.nextId(b, 500)) < 0);
		// Global pruning must not touch any other test's venue.
		engine = Engine.createTemp(CONFIG);
		Engine.addDemoAssets(engine);
		post("unused");
		call("subscribe", "source", feed);
		ACell live = post("live");
		ACell closed = post("done");
		call("archive", "ids", Vectors.of(closed));
		ACell page = run(engine.venueContext(), "notify/prune", "before", Long.MAX_VALUE, "limit", 1L);
		assertEquals(CVMLong.ONE, RT.getIn(page, "removed"));
		page = run(engine.venueContext(), "notify/prune", "before", Long.MAX_VALUE, "after", RT.getIn(page, "next"));
		assertEquals(CVMLong.ONE, RT.getIn(page, "removed"));
		assertEquals(1, items(call("history", "source", feed)).count());
		assertEquals(live, RT.getIn(call("poll"), "items", 0, "id"));
		assertTrue(post("done").toString().compareTo(closed.toString()) > 0);
	}

	/** Synthetic room and transition. The latter uses the same tool context as an LLM. */
	private class Rooms extends AAdapter implements NotificationSource {
		boolean readable = true;
		volatile boolean fail;
		ACell notification;
		volatile ACell staged;
		@Override public String getName() { return "rooms"; }
		@Override public String getDescription() { return "Notification test"; }
		@Override protected void installAssets() {
			installAsset("rooms/step", Maps.of("name", "Notification test transition", "operation", Maps.of("adapter", "rooms:step")));
		}
		@Override public boolean mayReadNotifications(RequestContext ctx, AMap<AString, ACell> source) {
			return readable && principal("design").equals(source.get(Fields.PRINCIPAL))
				&& Strings.create("r1").equals(source.get(Strings.create("instance")));
		}
		@Override public boolean mayInspectRecipients(RequestContext reader, AMap<AString, ACell> source) {
			return owner.equals(reader.getAuthorityDID());
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			RequestContext step = engine.stepContext(ctx, AGENT);
			return engine.jobs().invokeInternal(Strings.create("v/ops/notify/archive"), Maps.of("ids", Vectors.of(notification)), step)
				.thenApply(result -> {
					staged = result;
					return fail ? Maps.of("error", "failed turn") : Maps.of("response", "done");
				});
		}
	}

	@Test void twoReadersAtomicPublisherAndFailedTurn() {
		engine = roomVenue;
		AString agentDID = Principals.agentDID(owner, AGENT);
		Rooms rooms = new Rooms();
		engine.registerAdapter(rooms);
		run(alice, "agent/create", "agentId", AGENT, "config", TestEngine.unrestricted(Maps.of(
			"operation", "v/ops/rooms/step", "acceptTasks", true)));
		RequestContext reader = engine.context(owner, agentDID);
		ACell src = Maps.of("principal", rooms.principal("design"), "instance", "r1");
		RequestContext session = reader.withSessionId(Blob.fromHex("0102"));
		run(session, "notify/subscribe", "source", src, "digest", true);
		call("subscribe", "source", src);
		NotificationAdapter adapter = (NotificationAdapter) engine.getAdapter("notify");
		AMap<AString, ACell> event = Maps.of("type", "room.post", "name", "post 42", "key", "42");
		assertThrows(IllegalStateException.class, () -> engine.getVenueState().execute(draft -> {
			adapter.publish(draft, rooms, "design", Strings.create("r1"), event, Set.of(owner));
			throw new IllegalStateException("abort");
		}));
		assertTrue(items(call("poll")).isEmpty());
		Blob key = engine.getVenueState().transact(draft ->
			adapter.publish(draft, rooms, "design", Strings.create("r1"), event, Set.of(owner)));
		rooms.notification = NotificationStore.hex(key);
		assertEquals(1, items(call("poll")).count());
		assertEquals(1, items(run(session, "notify/digest")).count());
		assertTrue(items(run(reader.withSessionId(Blob.fromHex("0304")), "notify/digest")).isEmpty());
		assertEquals(2, RT.ensureVector(RT.getIn(call("history", "source", src), "items", 0, "recipients")).count());
		call("archive", "ids", Vectors.of(rooms.notification));
		assertTrue(items(call("poll")).isEmpty());
		rooms.readable = false;
		assertTrue(items(run(reader, "notify/poll")).isEmpty());
		rooms.readable = true;
		rooms.fail = true;
		assertThrows(JobFailedException.class, () -> run(alice, "agent/request", "agentId", AGENT, "input", "fail"));
		assertEquals(CVMBool.TRUE, RT.getIn(rooms.staged, "staged"));
		assertEquals(1, items(run(reader, "notify/poll")).count());
		rooms.fail = false;
		run(alice, "agent/request", "agentId", AGENT, "input", "succeed");
		assertTrue(items(run(reader, "notify/poll")).isEmpty());
	}
}
