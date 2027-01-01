package covia.adapter.notify;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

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
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.UnavailableException;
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
			"v/ops/notify/subscribe", "v/ops/notify/wait", "v/ops/notify/archive", "v/ops/notify/get", "v/ops/notify/mark-read"), "caps", caps);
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
		ACell old = post("old");
		run(token, "notify/mark-read", "target", "token", "ids", Vectors.of(old));
		ACell rotated = run(alice, "mcp/update-token", "name", "reader", "rotate", true);
		RequestContext same = engine.tokenContext(engine.tokens().lookup(RT.getIn(rotated, "token").toString()));
		assertEquals(old, RT.getIn(run(same, "notify/poll", "target", "token"), "items", 0, "id"));
		assertTrue(items(run(same, "notify/poll", "target", "token", "view", "unread")).isEmpty());
		assertEquals(CVMBool.FALSE, RT.getIn(run(same, "notify/get", "target", "token", "id", id), "delivery", "active"));
		run(alice, "mcp/delete-token", "name", "reader");
		RequestContext fresh = client(Config.UNRESTRICTED);
		assertTrue(items(run(fresh, "notify/poll", "target", "token")).isEmpty());
		for (RequestContext reader : new RequestContext[] { same, fresh }) {
			refused(() -> run(reader, "notify/get", "target", "token", "id", old));
			refused(() -> run(reader, "notify/get", "target", "token", "id", id));
		}
	}

	private CompletableFuture<ACell> wait(RequestContext ctx, Object... args) {
		return engine.jobs().invokeInternal("v/ops/notify/wait", Maps.of(args), ctx).orTimeout(5, TimeUnit.SECONDS);
	}

	private NotificationAdapter adapter() { return (NotificationAdapter) engine.getAdapter("notify"); }

	@Test void aWaitAnswersAsAPollDoesAndItsPositionNeverRepeats() {
		call("subscribe", "source", feed);
		ACell none = wait(alice, "timeout", 0L).join();
		assertEquals(Maps.of("items", Vectors.empty()), none);
		var waiting = wait(alice);
		ACell first = post("first");
		ACell got = waiting.join();
		assertEquals(items(call("poll")), items(got));
		assertEquals(first, RT.getIn(got, "next"), "the position is there even with nothing more to page through");
		assertEquals(got, wait(alice).join(), "what is outstanding answers at once");

		assertEquals(Maps.of("items", Vectors.empty(), "next", first), wait(alice, "after", first, "timeout", 0L).join());
		var later = wait(alice, "after", first);
		ACell second = post("second");
		ACell third = post("third");
		assertEquals(second, RT.getIn(later.join(), "items", 0, "id"));
		ACell page = wait(alice, "after", first, "limit", 1L).join();
		assertEquals(second, RT.getIn(page, "next"));
		assertEquals(third, RT.getIn(wait(alice, "after", second).join(), "next"));
	}

	@Test void aWaitChecksItsInputAndAccess() {
		for (Object[] bad : new Object[][] { { "timeout", -1L }, { "timeout", "soon" }, { "limit", 0L }, { "after", "zz" }, { "view", "all" } }) {
			assertInstanceOf(InvalidInputException.class, assertThrows(CompletionException.class, () -> wait(alice, bad).join()).getCause());
		}
		RequestContext client = client(Vectors.of(
			Capability.create(Strings.create("x/notify/client"), Abilities.NOTIFY_READ),
			Capability.create(Strings.create("v/ops/notify/"), Abilities.INVOKE)));
		assertInstanceOf(AuthException.class, assertThrows(CompletionException.class, () -> wait(client, "target", "self").join()).getCause());
		assertEquals(0, items(wait(client, "target", "token", "timeout", 0L).join()).count());
		run(alice, "mcp/delete-token", "name", "reader");
		assertInstanceOf(AuthException.class,
			assertThrows(CompletionException.class, () -> wait(client, "target", "token", "timeout", 0L).join()).getCause());
	}

	@Test void stoppingTheAdapterEndsItsWaits() {
		engine = Engine.createTemp(CONFIG);
		Engine.addDemoAssets(engine);
		var waiting = wait(alice);
		assertTrue(engine.disableAdapter("notify"));
		assertInstanceOf(UnavailableException.class, assertThrows(CompletionException.class, waiting::join).getCause());
		assertTrue(engine.enableAdapter("notify"));
		call("subscribe", "source", feed);
		post("again");
		assertEquals(1, items(wait(alice).join()).count());
	}

	@Test void embeddedReadNeedsInboxAccessEvenWhenTheFeedStaysReadable() {
		run(alice, "agent/create", "agentId", AGENT, "config", TestEngine.unrestricted(Maps.of(
			"operation", "v/test/ops/echo")));
		AString did = Principals.agentDID(owner, AGENT);
		RequestContext reader = engine.context(owner, did);
		run(reader, "notify/subscribe", "source", feed);
		post("active");
		NotificationAdapter notify = (NotificationAdapter) engine.getAdapter("notify");
		assertEquals(1, notify.outstanding(did).count());
		run(alice, "agent/update", "agentId", AGENT, "config", Maps.of("caps", Vectors.of(
			Capability.create(Strings.create("v/ops/notify/"), Abilities.INVOKE),
			Capability.create(Strings.create("x/notify/feed"), Abilities.NOTIFY_READ))));
		refused(() -> run(reader, "notify/poll"));
		assertThrows(AuthException.class, () -> notify.outstanding(did));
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

	/** An agent of the test's owner that may call the operations here, and holds no {@code notify} ability. */
	private RequestContext agent(String id) {
		run(alice, "agent/create", "agentId", id, "config", Maps.of("operation", "v/test/ops/echo",
			"caps", Vectors.of(Capability.create(Strings.create("v/ops/notify/"), Abilities.INVOKE))));
		return engine.context(owner, Principals.agentDID(owner, Strings.create(id)));
	}

	private static JobFailedException refused(org.junit.jupiter.api.function.Executable call) {
		return assertThrows(JobFailedException.class, call);
	}

	@Test void anAgentTellsItsOwnerWithNoNotifyAbility() {
		RequestContext helper = agent("helper");
		ACell sent = run(helper, "notify/send", "type", "task.finished", "name", "Report ready", "data", Maps.of("path", "w/report"));
		ACell source = Maps.of("principal", helper.getAuthorityDID());
		assertEquals(source, RT.getIn(sent, "source"));
		ACell got = items(call("poll")).get(0);
		assertEquals(RT.getIn(sent, "id"), RT.getIn(got, "id"));
		assertEquals(source, RT.getIn(got, "source"), "it comes from the agent, which cannot say otherwise");
		assertEquals(Strings.create("w/report"), RT.getIn(call("get", "id", RT.getIn(sent, "id")), "data", "path"));
		assertEquals(1, items(call("history", "source", source)).count());
		refused(() -> run(helper, "notify/poll"));

		// The sender's word for who it is, or who acted, is never taken
		refused(() -> run(helper, "notify/send", "type", "t", "name", "n", "actor", owner));
		refused(() -> run(helper, "notify/send", "type", "t", "name", "n", "source", feed));
		refused(() -> run(helper, "notify/publish", "type", "t", "name", "n"));
		refused(() -> run(bob, "notify/history", "source", source));

		// A person notifies themselves
		ACell own = RT.getIn(call("send", "type", "note", "name", "Mine"), "id");
		assertEquals(own, RT.getIn(call("poll", "view", "unread"), "items", 1, "id"));
		assertEquals(items(call("poll")).map(item -> RT.getIn(item, "id")),
			((NotificationAdapter) engine.getAdapter("notify")).outstanding(owner).map(item -> RT.getIn(item, "id")),
			"code in the venue's process reads the same deliveries");
	}

	@Test void aSenderWithALongNameIsReadLikeAnyOther() {
		RequestContext helper = agent("h".repeat(1_000));
		ACell source = Maps.of("principal", helper.getAuthorityDID());
		call("subscribe", "source", source);
		ACell sent = RT.getIn(run(helper, "notify/send", "type", "t", "name", "Done", "key", "done"), "id");
		assertEquals(sent, RT.getIn(call("poll"), "items", 0, "id"));
		assertEquals(1, items(call("history", "source", source)).count());
		assertEquals(sent, RT.getIn(run(helper, "notify/withdraw", "key", "done"), "id"));
		assertEquals(0, items(call("poll")).count());
	}

	@Test void aSenderReplacesAndWithdrawsItsOwn() {
		RequestContext helper = agent("helper");
		RequestContext other = agent("other");
		ACell first = RT.getIn(run(helper, "notify/send", "type", "sync", "name", "2 files failed", "key", "sync"), "id");
		assertEquals(first, RT.getIn(run(helper, "notify/send", "type", "sync", "name", "2 files failed", "key", "sync", "replace", true), "id"),
			"the same news again is the same notification");
		refused(() -> run(helper, "notify/send", "type", "sync", "name", "3 files failed", "key", "sync"));
		refused(() -> run(helper, "notify/send", "type", "sync", "name", "3 files failed", "replace", true));
		call("mark-read", "ids", Vectors.of(first));

		ACell second = RT.getIn(run(helper, "notify/send", "type", "sync", "name", "3 files failed", "key", "sync", "replace", true), "id");
		assertNotEquals(first, second);
		assertEquals(1, items(call("poll")).count(), "one takes the other's place");
		assertEquals(second, RT.getIn(call("poll", "view", "unread"), "items", 0, "id"), "and is new to its reader");
		assertNotNull(RT.getIn(call("get", "id", first), "withdrawnAt"));
		assertNull(RT.getIn(call("get", "id", second), "withdrawnAt"));

		assertEquals(CVMBool.FALSE, RT.getIn(run(other, "notify/withdraw", "key", "sync"), "withdrawn"), "a key is its sender's own");
		assertEquals(CVMBool.FALSE, RT.getIn(call("withdraw", "key", "sync"), "withdrawn"));
		assertEquals(1, items(call("poll")).count());
		ACell gone = run(helper, "notify/withdraw", "key", "sync");
		assertEquals(second, RT.getIn(gone, "id"));
		assertTrue(items(call("poll")).isEmpty());
		assertEquals(CVMBool.FALSE, RT.getIn(run(helper, "notify/withdraw", "key", "sync"), "withdrawn"));

		assertNotEquals(second, RT.getIn(run(helper, "notify/send", "type", "sync", "name", "3 files failed", "key", "sync"), "id"),
			"the key is free, so the same trouble again is news again");
		assertEquals(1, items(call("poll")).count());
	}

	@Test void unreadNotificationsPerAgentAreLimited() {
		engine = Engine.createTemp(CONFIG.assoc(Config.ADAPTERS, Maps.of("notify", Maps.of("maxUnread", 2L))));
		Engine.addDemoAssets(engine);
		assertEquals(CVMLong.create(2), RT.getIn(engine.getAdapter("notify").publicConfig(), "maxUnread"));
		RequestContext helper = agent("helper");
		RequestContext other = agent("other");
		ACell first = RT.getIn(run(helper, "notify/send", "type", "t", "name", "1", "key", "a"), "id");
		run(helper, "notify/send", "type", "t", "name", "2", "key", "b");
		JobFailedException full = refused(() -> run(helper, "notify/send", "type", "t", "name", "3"));
		assertTrue(full.getMessage().contains(NotificationAdapter.TOO_MANY_UNREAD.formatted(2)), full.getMessage());
		assertEquals(2, items(call("poll")).count(), "a refused one is not kept");
		assertEquals(2, items(call("history", "source", Maps.of("principal", helper.getAuthorityDID()))).count());

		run(helper, "notify/send", "type", "t", "name", "2, later", "key", "b", "replace", true);
		run(other, "notify/send", "type", "t", "name", "another agent's");
		call("mark-read", "ids", Vectors.of(first));
		run(helper, "notify/send", "type", "t", "name", "3");
		run(helper, "notify/withdraw", "key", "b");
		run(helper, "notify/send", "type", "t", "name", "4");
		for (int i = 0; i < 3; i++) call("send", "type", "t", "name", "one's own are not limited");
	}

	@Test void settingsAreChecked() {
		NotificationAdapter adapter = new NotificationAdapter();
		ConfigurationException bad = assertThrows(ConfigurationException.class, () -> adapter.configure(Maps.of("maxUnread", 0L), false));
		assertEquals(NotificationAdapter.BAD_MAX_UNREAD, bad.getMessage());
		assertThrows(ConfigurationException.class, () -> adapter.configure(Maps.of("maxUnraed", 5L), true));
		adapter.configure(Maps.of("maxUnraed", 5L), false);
	}

	@Test void aNameFitsWithinItsLimit() {
		AString exact = Strings.create("é".repeat(NotificationAdapter.MAX_NAME / 2));
		assertSame(exact, NotificationAdapter.fitName(exact));
		AString cut = NotificationAdapter.fitName(Strings.create("a" + exact));
		assertTrue(cut.count() <= NotificationAdapter.MAX_NAME);
		assertTrue(cut.toString().matches("aé+…"), cut.toString());
	}

	@Test void aDeletedAgentFreesItsKeysAndADeletedAccountLeavesNothing() {
		RequestContext helper = agent("helper");
		ACell source = Maps.of("principal", helper.getAuthorityDID());
		ACell first = RT.getIn(run(helper, "notify/send", "type", "t", "name", "from the first", "key", "k"), "id");
		run(alice, "agent/delete", "agentId", "helper", "remove", true);
		assertEquals(first, RT.getIn(call("poll"), "items", 0, "id"), "what it told its owner stays");
		RequestContext again = agent("helper");
		assertNotEquals(first, RT.getIn(run(again, "notify/send", "type", "t", "name", "from the second", "key", "k"), "id"));
		assertEquals(2, items(call("poll")).count());

		run(alice, "notify/publish", "type", "t", "name", "own");
		engine.deleteUser(engine.venueContext(), owner);
		NotificationStore left = new NotificationStore(engine.adapterState("notify").get());
		assertEquals(0, left.active(Maps.of("principal", owner)).count());
		assertEquals(0, left.history(source).count());
		assertEquals(0, left.history(feed).count());
	}

	@Test void pruningAWithdrawnEventLeavesItsKeyToTheOneThatHoldsIt() {
		engine = Engine.createTemp(CONFIG);
		Engine.addDemoAssets(engine);
		call("send", "type", "t", "name", "old", "key", "k");
		ACell held = RT.getIn(call("send", "type", "t", "name", "new", "key", "k", "replace", true), "id");
		assertEquals(CVMLong.ONE, RT.getIn(run(engine.venueContext(), "notify/prune", "before", Long.MAX_VALUE), "removed"));
		assertEquals(held, RT.getIn(call("send", "type", "t", "name", "new", "key", "k"), "id"));
		assertEquals(held, RT.getIn(call("withdraw", "key", "k"), "id"));
	}

	/** Synthetic room and transition. The latter uses the same tool context as an LLM. */
	private class Rooms extends AAdapter implements NotificationSource {
		private final String name;
		/** @param name its own in each test, since they share a venue */
		Rooms(String name) { this.name = name; }
		volatile boolean readable = true;
		volatile boolean fail;
		ACell notification;
		volatile ACell staged;
		@Override public String getName() { return name; }
		@Override public String getDescription() { return "Notification test"; }
		@Override protected void installAssets() {
			installAsset(name + "/step", Maps.of("name", "Notification test transition", "operation", Maps.of("adapter", name + ":step")));
		}
		volatile Runnable asked = () -> {};
		@Override public boolean mayReadNotifications(RequestContext ctx, AMap<AString, ACell> source) {
			asked.run();
			return readable && principal("design").equals(source.get(Fields.PRINCIPAL))
				&& owner.equals(source.get(Strings.create("instance")));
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

	private ACell roomSource(Rooms rooms) { return Maps.of("principal", rooms.principal("design"), "instance", owner); }

	private Blob publish(Rooms rooms, AMap<AString, ACell> event, Set<? extends ACell> direct) {
		return engine.getVenueState().transact(draft -> adapter().publish(draft, rooms, "design", owner, event, direct));
	}

	@Test void newsTheReaderMayNoLongerReadLeavesItsWaitSilent() {
		engine = roomVenue;
		Rooms rooms = new Rooms("closing-room");
		engine.registerAdapter(rooms);
		call("subscribe", "source", roomSource(rooms));
		call("subscribe", "source", feed);
		var checked = new CompletableFuture<Void>();
		publish(rooms, Maps.of("type", "room.post", "name", "secret"), Set.of());
		rooms.readable = false;
		rooms.asked = () -> checked.complete(null);
		var waiting = wait(alice);
		checked.orTimeout(5, TimeUnit.SECONDS).join();
		assertFalse(waiting.isDone(), "an empty answer would tell that there was something");
		ACell own = post("own");
		assertEquals(Vectors.of(own), items(waiting.join()).map(item -> RT.getIn(item, "id")));
	}

	@Test void quietNewsIsListedButEndsNoWait() {
		engine = roomVenue;
		Rooms rooms = new Rooms("quiet-room");
		engine.registerAdapter(rooms);
		call("subscribe", "source", roomSource(rooms));
		ACell quiet = NotificationStore.hex(publish(rooms, Maps.of("type", "room.post", "name", "quiet", "quiet", true), Set.of()));
		assertEquals(quiet, RT.getIn(call("poll"), "items", 0, "id"));
		assertEquals(Maps.of("items", Vectors.empty()), wait(alice, "timeout", 0L).join(), "nor is its position given away unread");
		ACell loud = NotificationStore.hex(publish(rooms, Maps.of("type", "room.post", "name", "loud"), Set.of()));
		assertEquals(Vectors.of(quiet, loud), items(wait(alice).join()).map(item -> RT.getIn(item, "id")));
		assertEquals(quiet, RT.getIn(wait(alice, "limit", 1L).join(), "next"), "news further down a page still counts");
		refused(() -> call("publish", "type", "t", "name", "n", "quiet", true));
		refused(() -> call("send", "type", "t", "name", "n", "quiet", true));
	}

	@Test void oneTokenCanBeToldDirectly() {
		engine = roomVenue;
		Rooms rooms = new Rooms("direct-room");
		engine.registerAdapter(rooms);
		RequestContext token = client(Config.UNRESTRICTED);
		publish(rooms, Maps.of("type", "review", "name", "For one tool"), Set.of(token.getTokens().get(0)));
		assertEquals(1, items(run(token, "notify/poll", "target", "token")).count());
		assertTrue(items(call("poll")).isEmpty(), "its issuer is another recipient");
		run(alice, "mcp/delete-token", "name", "reader");
		assertThrows(AuthException.class, () -> publish(rooms, Maps.of("type", "review", "name", "Too late"), Set.of(token.getTokens().get(0))));
	}

	@Test void twoReadersAtomicPublisherAndFailedTurn() {
		engine = roomVenue;
		AString agentDID = Principals.agentDID(owner, AGENT);
		Rooms rooms = new Rooms("rooms");
		engine.registerAdapter(rooms);
		run(alice, "agent/create", "agentId", AGENT, "config", TestEngine.unrestricted(Maps.of(
			"operation", "v/ops/rooms/step", "acceptTasks", true)));
		RequestContext reader = engine.context(owner, agentDID);
		ACell src = roomSource(rooms);
		RequestContext session = reader.withSessionId(Blob.fromHex("0102"));
		run(session, "notify/subscribe", "source", src, "digest", true);
		call("subscribe", "source", src);
		NotificationAdapter adapter = adapter();
		AMap<AString, ACell> event = Maps.of("type", "room.post", "name", "post 42", "key", "42");
		assertThrows(IllegalStateException.class, () -> engine.getVenueState().execute(draft -> {
			adapter.publish(draft, rooms, "design", owner, event, Set.of(owner));
			throw new IllegalStateException("abort");
		}));
		assertTrue(items(call("poll")).isEmpty());
		Blob key = engine.getVenueState().transact(draft ->
			adapter.publish(draft, rooms, "design", owner, event, Set.of(owner)));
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
