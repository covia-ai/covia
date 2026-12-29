package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.store.MemoryStore;
import convex.lattice.cursor.Cursors;
import covia.adapter.HITLAdapter;
import covia.adapter.TestAdapter;
import covia.adapter.notify.NotificationAdapter;
import covia.api.Fields;
import covia.exception.ShuttingDownException;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.hitl.Hitl;

/**
 * The scheduler on a clock the test drives (GRID_SCHEDULER.md, Updates):
 * nothing fires until the application is updated, and an update starts what
 * is due by its time, in index order and at most {@code scheduler.maxConcurrency}
 * at once. HITL timeouts expire through the same schedule. The last tests run
 * the update timer, on the system clock and on a clock of an embedder's own.
 */
@Execution(ExecutionMode.SAME_THREAD) // the tests share the venue's clock and move it
class SteppedSchedulerTest {

	private static final long HOUR = 3_600_000L;
	private static final AString HOLD_START = Strings.create("v/test/ops/holdstart");
	private static final AString ECHO = Strings.create("v/test/ops/echo");

	/** The venues' clock, at a time no system clock reads while this test runs. Tests may share it. */
	private static final DrivenClock CLOCK = DrivenClock.at(Instant.parse("2021-01-01T00:00:00Z"));

	/** A venue with the default {@code scheduler.maxConcurrency}, 2, updated only by the test. */
	private static CoviaApplication application;
	private static Engine engine;

	@BeforeAll
	static void launch() throws IOException {
		application = TestEngine.application(CLOCK);
		engine = application.mount(AKeyPair.generate(), config(null)).launch();
	}

	@AfterAll
	static void close() {
		application.close();
	}

	/** Auto-created users, and {@code scheduler.maxConcurrency} when not null. */
	private static Config config(Integer maxConcurrency) {
		AMap<AString, ACell> config = Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true));
		if (maxConcurrency != null) {
			config = config.assoc(Config.SCHEDULER, Maps.of(Config.MAX_CONCURRENCY, CVMLong.create(maxConcurrency)));
		}
		return new Config(config);
	}

	private static RequestContext user(Engine venue, TestInfo info) {
		AString did = TestEngine.uniqueDID(info);
		venue.getVenueState().users().ensure(did);
		return RequestContext.of(did);
	}

	private static AMap<AString, ACell> gate(String name) {
		return Maps.of("gate", name);
	}

	@Test
	void deletingTheEarliestSessionReschedulesTheNextAndDeletingTheLastCancelsIt(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString owner = ctx.getUserDID();
		VenueState venue = engine.getVenueState();
		Agent agent = TestAgents.ensure(venue.users().user(owner), "wake-test", Maps.of("operation", "v/ops/json/merge"), null);
		Blob first = Blob.fromHex("aa");
		Blob second = Blob.fromHex("bb");
		agent.sessions().create(first, owner, null);
		agent.sessions().create(second, owner, null);
		engine.gridScheduler().setThreadWakeTime(owner, agent, Agent.ThreadKind.SESSION, first, CLOCK.millis() + 1000);
		engine.gridScheduler().setThreadWakeTime(owner, agent, Agent.ThreadKind.SESSION, second, CLOCK.millis() + 2000);

		Blob old = agent.wakeHandle();
		deleteSession(ctx, agent, first);
		assertNull(venue.schedule().find(old));
		Blob remaining = agent.wakeHandle();
		assertEquals(CLOCK.millis() + 2000, Schedule.timeOf(venue.schedule().find(remaining).rec()));
		deleteSession(ctx, agent, second);
		assertNull(agent.wakeHandle());
		assertNull(venue.schedule().find(remaining));
	}

	/** No cycle follows a session's wake, so its event itself makes the one for the wake after it. */
	@Test
	void aSessionWakeThatHasComeIsFollowedByTheNext(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString owner = ctx.getUserDID();
		VenueState venue = engine.getVenueState();
		Agent agent = TestAgents.ensure(venue.users().user(owner), "wake-next", Maps.of("operation", "v/ops/json/merge"), null);
		Blob first = Blob.fromHex("aa");
		Blob second = Blob.fromHex("bb");
		agent.sessions().create(first, owner, null);
		agent.sessions().create(second, owner, null);
		long due = CLOCK.millis() + 1000;
		engine.gridScheduler().setThreadWakeTime(owner, agent, Agent.ThreadKind.SESSION, first, due);
		engine.gridScheduler().setThreadWakeTime(owner, agent, Agent.ThreadKind.SESSION, second, due + 1000);

		CLOCK.advance(1000);
		application.update().get(10, TimeUnit.SECONDS);
		assertEquals(0, agent.session(first).wakeTime());
		assertEquals(due + 1000, agent.session(second).wakeTime());
		assertEquals(due + 1000, Schedule.timeOf(venue.schedule().find(agent.wakeHandle()).rec()));

		CLOCK.advance(1000);
		application.update().get(10, TimeUnit.SECONDS);
		assertEquals(0, agent.session(second).wakeTime());
		assertNull(agent.wakeHandle());
	}

	/** A transition may ask for its session to wake with the reply; a task parked after that wake still comes back. */
	@Test
	void aSessionWakeThatHasComeDoesNotHideATaskWake(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString owner = ctx.getUserDID();
		AString id = Strings.create(TestEngine.uniqueName("wake-hidden"));
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, TestEngine.unrestricted(Maps.of(Fields.OPERATION, "v/test/ops/wakeresponse", "acceptTasks", true)),
			Agent.KEY_STATE, Maps.of(Fields.WAKE_TIME, CVMLong.create(CLOCK.millis() + 1000))), ctx).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(owner).agent(id);
		try (var loop = AgentWatch.open(engine, owner, id)) {
			engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, id, Fields.MESSAGE, "hello"), ctx).awaitResult(5000);
			loop.awaitRest(1);
			CLOCK.advance(1000);
			application.update().get(10, TimeUnit.SECONDS);

			engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, id,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/step")), ctx).awaitResult(5000);
			Job task = engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, id, Fields.INPUT, "park:5000"), ctx);
			loop.awaitRest(2);
			assertTrue(Task.isParked(agent.getTasks().get(task.getID())));
			for (long step : new long[] {1000, 4000}) { // the first is before the task's time
				CLOCK.advance(step);
				application.update().get(10, TimeUnit.SECONDS);
			}
			task.awaitResult(5000);
		}
	}

	/** Triggering an agent's wake early uses its event up, not the wake: the parked task still comes back in its time. */
	@Test
	void anAgentWakeTriggeredEarlyIsStillToCome(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString owner = ctx.getUserDID();
		AString id = Strings.create(TestEngine.uniqueName("wake-early"));
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id, Fields.CONFIG,
			TestEngine.unrestricted(Maps.of(Fields.OPERATION, "v/test/ops/step", "acceptTasks", true))), ctx).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(owner).agent(id);
		try (var loop = AgentWatch.open(engine, owner, id)) {
			long due = CLOCK.millis() + 5000;
			Job task = engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, id, Fields.INPUT, "park:5000"), ctx);
			loop.awaitRest(1);
			Blob event = agent.wakeHandle();
			engine.jobs().invokeOperation("v/ops/scheduler/trigger",
				Maps.of("handle", event.toHexString()), ctx).awaitResult(5000);
			assertNotEquals(event, agent.wakeHandle());
			assertEquals(due, Schedule.timeOf(engine.getVenueState().schedule().find(agent.wakeHandle()).rec()));
			CLOCK.advance(5000);
			application.update().get(10, TimeUnit.SECONDS);
			task.awaitResult(5000);
		}
	}

	private static void deleteSession(RequestContext ctx, Agent agent, Blob sid) {
		engine.jobs().invokeOperation("v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.SESSION_ID, sid.toHexString()), ctx).awaitResult(5000);
		assertNull(agent.session(sid).getRecord());
	}

	@Test
	void theCommitThatParksATaskAlreadyHasItsWake(TestInfo info) {
		checkCycleWake(user(engine, info), true);
	}

	@Test
	void theCommitThatAnswersAChatAlreadyHasItsWake(TestInfo info) {
		checkCycleWake(user(engine, info), false);
	}

	/** Inspect the first committed cycle, even if a later edit has already reached the live venue. */
	private static void checkCycleWake(RequestContext ctx, boolean task) {
		AString id = Strings.create(TestEngine.uniqueName("cycle-wake"));
		AString owner = ctx.getUserDID();
		long due = CLOCK.millis() + HOUR;
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/wakeresponse", "acceptTasks", true),
			Agent.KEY_STATE, Maps.of(Fields.WAKE_TIME, CVMLong.create(due))), ctx).awaitResult(5000);
		VenueState venue = engine.getVenueState();
		AtomicReference<VenueState> first = new AtomicReference<>();
		try (var loop = AgentWatch.open(engine, owner, id);
				var commits = venue.watch((before, after) -> {
					var previous = venue.rebind(Cursors.root(before.value())).users().user(owner).agent(id).getTimeline();
					if (previous != null && !previous.isEmpty()) return;
					VenueState snapshot = venue.rebind(Cursors.root(after.value()));
					var timeline = snapshot.users().user(owner).agent(id).getTimeline();
					if (timeline != null && !timeline.isEmpty()) first.set(snapshot);
				})) {
			Job job = engine.jobs().invokeOperation(task ? "v/ops/agent/request" : "v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, id, task ? Fields.INPUT : Fields.MESSAGE, "hello"), ctx);
			loop.awaitRest(1);
			VenueState committed = first.get();
			assertNotNull(committed);
			Agent agent = committed.users().user(owner).agent(id);
			assertNotNull(agent.wakeHandle());
			assertEquals(due, Schedule.timeOf(committed.schedule().find(agent.wakeHandle()).rec()));
			if (task) {
				ACell row = agent.getTasks().get(job.getID());
				assertTrue(Task.isParked(row));
				assertEquals(due, Task.wakeTime(row));
				job.cancel();
			} else {
				Blob sid = (Blob) RT.getIn(job.awaitResult(5000), Fields.SESSION_ID);
				assertEquals(due, agent.session(sid).wakeTime());
				deleteSession(ctx, venue.users().user(owner).agent(id), sid);
			}
		}
	}

	@Test
	void aCycleDoesNotClearASessionWakeSetWhileItRan(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString owner = ctx.getUserDID();
		String name = TestEngine.uniqueName("session-wake-during-cycle");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().user(owner), name,
			TestEngine.unrestricted(Maps.of(Fields.OPERATION, "v/test/ops/step")), null);
		try (var gate = TestAdapter.createGate(name); var loop = AgentWatch.open(engine, owner, name)) {
			Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, name, Fields.MESSAGE, "hold:" + name), ctx);
			entered(gate, "the transition did not start");
			Blob sid = agent.getSessions().entryAt(0).getKey();
			long due = CLOCK.millis() + HOUR;
			engine.gridScheduler().setThreadWakeTime(owner, agent, Agent.ThreadKind.SESSION, sid, due);
			Blob handle = agent.wakeHandle();
			gate.release();
			chat.awaitResult(5000);
			loop.awaitRest(1);
			assertEquals(due, agent.session(sid).wakeTime());
			assertEquals(handle, agent.wakeHandle());
			deleteSession(ctx, agent, sid);
		}
	}

	private static void entered(TestAdapter.TestGate gate, String what) throws InterruptedException {
		assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), what);
	}

	/** Moves the clock on by {@code ms} and updates the application. */
	private static CompletableFuture<List<Job>> step(CoviaApplication app, long ms) {
		CLOCK.advance(ms);
		return app.update();
	}

	@Test
	void nextDueReportsQueuedTimestampsAcrossStartedVenues(TestInfo info) throws Exception {
		DrivenClock clock = DrivenClock.at(Instant.parse("2026-01-01T00:00:00Z"));
		long now = clock.millis();
		try (CoviaApplication app = TestEngine.application(clock)) {
			assertNull(app.nextDue(), "no mounted venues");
			Engine first = app.mount(AKeyPair.generate(), config(null)).launch();
			assertNull(app.nextDue(), "a started venue with no queued events");
			Engine second = app.mount(AKeyPair.generate(), config(null)).launch(venue -> {
				venue.gridScheduler().schedule(ECHO, Strings.create("second"), user(venue, info), now + 20);
				assertNull(app.nextDue(), "a venue's events take part only after it starts");
				return CompletableFuture.completedFuture(null);
			});
			assertEquals(CVMLong.create(now + 20), app.nextDue());
			RequestContext ctx = user(first, info);
			Blob early = first.gridScheduler().schedule(ECHO, Strings.create("cancelled"), ctx, now + 10);
			Blob last = first.gridScheduler().schedule(ECHO, Strings.create("last"), ctx, Long.MAX_VALUE);
			assertEquals(CVMLong.create(now + 10), app.nextDue(), "the earliest event across both venues");
			assertTrue(first.gridScheduler().cancel(early, ctx));
			assertEquals(CVMLong.create(now + 20), app.nextDue(), "cancellation is visible immediately");

			clock.advance(100);
			assertEquals(CVMLong.create(now + 20), app.nextDue(), "overdue work retains its original timestamp");
			assertEquals(now + 100, clock.millis(), "the query does not move the clock");
			assertEquals(1, second.gridScheduler().list(user(second, info)).count(), "the query does not claim work");
			List<Job> jobs = app.update().get(10, TimeUnit.SECONDS);
			assertEquals(1, jobs.size());
			assertEquals(Strings.create("second"), jobs.get(0).awaitResult(10_000));
			assertEquals(CVMLong.MAX_VALUE, app.nextDue(), "the maximum timestamp is a value, not absence");
			assertTrue(first.gridScheduler().cancel(last, ctx));
			assertNull(app.nextDue());

			first.gridScheduler().schedule(ECHO, Strings.create("unmounted"), ctx, now + 200);
			app.unmount(first.getAccountKey());
			assertNull(app.nextDue(), "an unmounted venue's queued work is excluded");
		}
	}

	@Test
	void nothingStartsUntilTheApplicationIsUpdated(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		String name = "stepped-due-" + ctx.getUserDID();
		try (TestAdapter.TestGate gate = TestAdapter.createGate(name)) {
			scheduler.schedule(HOLD_START, gate(name), ctx, CLOCK.millis());
			assertFalse(gate.awaitEntered(0, TimeUnit.SECONDS), "no update has run, so nothing has started");
			assertEquals(1, scheduler.list(ctx).count(), "a due event waits in the schedule until an update");

			CompletableFuture<List<Job>> update = application.update();
			entered(gate, "the update starts the due event");
			assertTrue(scheduler.list(ctx).isEmpty(), "a started one-shot event has left the schedule");
			assertNull(application.nextDue(), "no queued event does not mean the invocation has finished");
			assertFalse(update.isDone(), "the update completes once its events' invocations have returned");
			gate.release();
			update.get(10, TimeUnit.SECONDS);
		}
	}

	@Test
	void movingTheClockStartsNothingByItself(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		scheduler.schedule(ECHO, Strings.create("later"), ctx, CLOCK.millis() + HOUR);

		CLOCK.advance(HOUR);
		assertEquals(1, scheduler.list(ctx).count(), "the clock only holds the time: the event waits for an update");

		application.update().get(10, TimeUnit.SECONDS);
		assertTrue(scheduler.list(ctx).isEmpty(), "the update reads the moved clock and starts the event");
	}

	@Test
	void aStepBackStartsOnlyWhatIsDueByTheEarlierTime(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		step(application, 2 * HOUR).get(10, TimeUnit.SECONDS);
		CLOCK.advance(-HOUR);
		scheduler.schedule(ECHO, Strings.create("between"), ctx, CLOCK.millis() + HOUR / 2);

		application.update().get(10, TimeUnit.SECONDS);
		assertEquals(1, scheduler.list(ctx).count(), "not yet due by the clock, however late an earlier update ran");

		step(application, HOUR / 2).get(10, TimeUnit.SECONDS);
		assertTrue(scheduler.list(ctx).isEmpty(), "it starts when the clock reaches its time again");
	}

	@Test
	void dueEventsStartInIndexOrderTwoAtOnce(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		String prefix = "stepped-two-" + ctx.getUserDID() + "-";
		long t = CLOCK.millis();
		try (TestAdapter.TestGate a = TestAdapter.createGate(prefix + "a");
				TestAdapter.TestGate b = TestAdapter.createGate(prefix + "b");
				TestAdapter.TestGate c = TestAdapter.createGate(prefix + "c")) {
			// Scheduled out of order: the index orders them by time.
			scheduler.schedule(HOLD_START, gate(prefix + "c"), ctx, t + 3);
			scheduler.schedule(HOLD_START, gate(prefix + "a"), ctx, t + 1);
			scheduler.schedule(HOLD_START, gate(prefix + "b"), ctx, t + 2);
			Blob later = scheduler.schedule(ECHO, Strings.create("later"), ctx, t + 100);

			CompletableFuture<List<Job>> update = step(application, 10);
			entered(a, "the first due event starts");
			entered(b, "the second due event starts alongside it");
			assertEquals(2, scheduler.list(ctx).count(),
				"the third waits in the schedule, with the event not yet due, while two are starting");
			assertEquals(CVMLong.create(t + 3), application.nextDue(), "full dispatch capacity does not hide queued work");
			assertEquals(Long.MAX_VALUE, application.nextUpdateTime(), "the timer waits for capacity rather than waking repeatedly");
			a.release();
			entered(c, "a place frees when an invocation returns, and the third starts");
			assertFalse(update.isDone());
			b.release();
			c.release();
			update.get(10, TimeUnit.SECONDS);
			AVector<ACell> left = scheduler.list(ctx);
			assertEquals(1, left.count(), "the event not yet due is untouched: " + left);
			assertTrue(scheduler.cancel(later, ctx));
		}
	}

	@Test
	void aLimitOfOneStartsDueEventsOneAfterAnother(TestInfo info) throws Exception {
		CoviaApplication single = TestEngine.application(CLOCK);
		try {
			Engine venue = single.mount(AKeyPair.generate(), config(1)).launch();
			RequestContext ctx = user(venue, info);
			Scheduler scheduler = venue.gridScheduler();
			String prefix = "stepped-one-" + ctx.getUserDID() + "-";
			long t = CLOCK.millis();
			try (TestAdapter.TestGate a = TestAdapter.createGate(prefix + "a");
					TestAdapter.TestGate b = TestAdapter.createGate(prefix + "b")) {
				scheduler.schedule(HOLD_START, gate(prefix + "b"), ctx, t + 2);
				scheduler.schedule(HOLD_START, gate(prefix + "a"), ctx, t + 1);

				CompletableFuture<List<Job>> update = step(single, 10);
				entered(a, "the earlier event starts first");
				assertEquals(1, scheduler.list(ctx).count(), "the later one waits for the only place");
				a.release();
				entered(b, "then the later one");
				b.release();
				update.get(10, TimeUnit.SECONDS);
				assertTrue(scheduler.list(ctx).isEmpty());

				// Overlapping updates each get the Jobs started that were due by their own time.
				try (TestAdapter.TestGate first = TestAdapter.createGate(prefix + "first")) {
					long at = CLOCK.millis();
					scheduler.schedule(HOLD_START, gate(prefix + "first"), ctx, at + 1);
					scheduler.schedule(ECHO, Strings.create("later"), ctx, at + 20);
					CompletableFuture<List<Job>> earlier = step(single, 10);
					entered(first, "the first event takes the only place");
					scheduler.schedule(ECHO, Strings.create("both"), ctx, at + 5);
					CompletableFuture<List<Job>> overlapping = step(single, 20);
					first.release();
					List<Job> toEarlier = earlier.get(10, TimeUnit.SECONDS);
					List<Job> toOverlapping = overlapping.get(10, TimeUnit.SECONDS);
					assertEquals(2, toEarlier.size(), "the event due by the earlier time and the one added since");
					assertEquals(2, toOverlapping.size(), "the events claimed once it was waiting");
					assertSame(toEarlier.get(1), toOverlapping.get(0), "a Job due by both times goes to both");
					assertEquals(Strings.create("both"), toEarlier.get(1).awaitResult(10_000));
					assertEquals(Strings.create("later"), toOverlapping.get(1).awaitResult(10_000));
				}

				// A closing venue starts nothing more: an update waiting on it fails.
				try (TestAdapter.TestGate held = TestAdapter.createGate(prefix + "held")) {
					scheduler.schedule(HOLD_START, gate(prefix + "held"), ctx, CLOCK.millis());
					scheduler.schedule(ECHO, Strings.create("never started"), ctx, CLOCK.millis());
					CompletableFuture<List<Job>> waiting = single.update();
					entered(held, "the first event takes the only place");
					scheduler.shutdown();
					assertNull(single.nextDue(), "a shut-down scheduler's queued work is excluded");
					ExecutionException failed = assertThrows(ExecutionException.class,
						() -> waiting.get(10, TimeUnit.SECONDS));
					assertInstanceOf(ShuttingDownException.class, failed.getCause());
				}
			}
		} finally {
			single.close();
		}
	}

	@Test
	void aStepAtTheSameTimeStartsAnEventAddedSinceWithAPastTime(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		application.update().get(10, TimeUnit.SECONDS);
		String name = "stepped-past-" + ctx.getUserDID();
		try (TestAdapter.TestGate gate = TestAdapter.createGate(name)) {
			scheduler.schedule(HOLD_START, gate(name), ctx, CLOCK.millis() - 1_000);
			CompletableFuture<List<Job>> update = step(application, 0);
			entered(gate, "a step that leaves the time unchanged still starts what is due");
			gate.release();
			update.get(10, TimeUnit.SECONDS);
			assertTrue(scheduler.list(ctx).isEmpty());
		}
	}

	@Test
	void anUpdateGivesTheJobsItStarted(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		application.update().get(10, TimeUnit.SECONDS);
		long t = CLOCK.millis();
		scheduler.schedule(ECHO, Strings.create("untracked"), ctx, t + 2, null, false);
		scheduler.schedule(ECHO, Strings.create("tracked"), ctx, t + 1, null, true);
		scheduler.schedule(Strings.create("v/test/ops/no-such-operation"), Maps.empty(), ctx, t + 3);
		Blob later = scheduler.schedule(ECHO, Strings.create("later"), ctx, t + 100);

		List<Job> started = step(application, 10).get(10, TimeUnit.SECONDS);

		assertEquals(2, started.size(), "one Job for each due event that could have one: " + started);
		assertEquals(Strings.create("tracked"), started.get(0).awaitResult(10_000), "in the order claimed");
		assertEquals(Strings.create("untracked"), started.get(1).awaitResult(10_000), "an untracked fire is reachable too");
		assertTrue(step(application, 0).get(10, TimeUnit.SECONDS).isEmpty(), "nothing due starts no Jobs");
		assertTrue(scheduler.cancel(later, ctx));
	}

	@Test
	void aRecurringEventMovesToItsNextSlotSkippingMissedOnes(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		Scheduler scheduler = engine.gridScheduler();
		long t = CLOCK.millis();
		AMap<AString, ACell> everySecond = Maps.of(Schedule.K_EVERY, CVMLong.create(1_000));
		Blob handle = scheduler.schedule(ECHO, Strings.create("tick"), ctx, t + 1_000, everySecond, true);

		step(application, 3_500).get(10, TimeUnit.SECONDS);
		AVector<ACell> listed = scheduler.list(ctx);
		assertEquals(1, listed.count());
		ACell rec = listed.get(0);
		assertEquals(CVMLong.create(t + 4_000), RT.getIn(rec, Schedule.K_TIME),
			"the next slot after the update's time, on the event's phase");
		assertEquals(CVMLong.create(t + 4_000), application.nextDue(), "a recurrence reports its next queued occurrence");
		assertEquals(CVMLong.create(t + 3_500), RT.getIn(rec, Schedule.K_LAST_FIRED),
			"fired at the update's time");
		assertEquals(1, engine.getVenueState().users().user(ctx.getUserDID()).jobs().getAll().count(),
			"the slots it missed were skipped, not replayed");
		assertTrue(scheduler.cancel(handle, ctx));
	}

	@Test
	void anEventDueWhileTheVenueIsClosingStaysForItsNextStart(TestInfo info) throws Exception {
		AtomicBoolean closing = new AtomicBoolean();
		CoviaApplication closable = TestEngine.application(CLOCK);
		try {
			Engine venue = closable.mount(AKeyPair.generate(), config(null), (cfg, app, key) -> new Engine(cfg, app, key) {
				@Override public boolean isClosing() { return closing.get() || super.isClosing(); }
			}).launch();
			RequestContext ctx = user(venue, info);
			Scheduler scheduler = venue.gridScheduler();
			scheduler.schedule(ECHO, Strings.create("due"), ctx, CLOCK.millis());
			closing.set(true);
			closable.update().get(10, TimeUnit.SECONDS);
			assertEquals(1, scheduler.list(ctx).count(), "a closing venue neither starts nor consumes it");
			assertNull(closable.nextDue(), "and reports nothing due");
			closing.set(false);
			closable.update().get(10, TimeUnit.SECONDS);
			assertTrue(scheduler.list(ctx).isEmpty());
		} finally {
			closable.close();
		}
	}

	/** The handles of the venue's scheduled events that expire {@code request}. */
	private static List<Blob> expiries(Engine venue, Job request) {
		List<Blob> handles = new ArrayList<>();
		for (ACell item : venue.gridScheduler().list(venue.venueContext())) {
			if (java.util.Objects.equals(request.getID(), RT.getIn(item, Schedule.K_INPUT, Hitl.ID))) {
				handles.add((Blob) RT.getIn(item, Schedule.K_HANDLE));
			}
		}
		return handles;
	}

	@Test
	void aHitlTimeoutExpiresTheRequestAtTheDrivenTime(TestInfo info) throws Exception {
		RequestContext ctx = user(engine, info);
		AString agentId = Strings.create("asker");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().user(ctx.getUserDID()), agentId, Maps.empty(), null);
		Job expiring = engine.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Expires")
			.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), RequestContext.ofAgent(ctx.getUserDID(), agentId));
		Job answered = engine.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Answered")
			.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), ctx);
		Job cancelled = engine.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Cancelled")
			.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), ctx);
		assertEquals(Status.INPUT_REQUIRED, expiring.getStatus());
		assertTrue(agent.getPending().containsKey(expiring.getID()));
		assertEquals(1, expiries(engine, expiring).size(), "asking schedules its expiry");
		String answeredId = answered.getID().toHexString();
		engine.jobs().invokeOperation("v/ops/hitl/respond", Hitl.answer(answeredId).answer("ok", true).build(), ctx)
			.awaitResult(10_000);
		assertEquals(Status.COMPLETE, answered.getStatus());
		assertEquals(0, expiries(engine, answered).size(), "answering takes the expiry with it");
		engine.jobs().cancelJob(cancelled.getID(), ctx);
		assertEquals(0, expiries(engine, cancelled).size(), "cancelling takes the expiry with it");

		step(application, 59_999).get(10, TimeUnit.SECONDS);
		assertEquals(Status.INPUT_REQUIRED, expiring.getStatus(), "still open a moment before its time");

		step(application, 1).get(10, TimeUnit.SECONDS);
		TestEngine.awaitJob(expiring, Job::isFinished, 10_000, () -> "the request expires at its time");
		assertEquals(Status.FAILED, expiring.getStatus());
		assertEquals(Strings.create(HITLAdapter.REQUEST_EXPIRED), expiring.getData().get(Fields.ERROR));
		assertEquals(HITLAdapter.EXPIRED_CODE, expiring.getErrorCode());
		User owner = engine.getVenueState().users().user(ctx.getUserDID());
		assertEquals(Hitl.EXPIRED, owner.inbox().get(expiring.getID()).get(Hitl.STATUS));
		assertFalse(agent.getPending().containsKey(expiring.getID()));
		AVector<ACell> told = ((NotificationAdapter) engine.getAdapter(NotificationAdapter.ADAPTER)).outstanding(ctx.getUserDID());
		assertEquals(1, told.count(), "the owner is told what they missed, and of nothing still to answer");
		assertEquals(HITLAdapter.NOTIFY_EXPIRED, RT.getIn(told, 0, Fields.TYPE));
		assertEquals(Strings.create(expiring.getID().toHexString()), RT.getIn(told, 0, Fields.DATA, Hitl.ID));
		assertEquals(Hitl.ANSWERED, owner.inbox().get(Blob.fromHex(answeredId)).get(Hitl.STATUS),
			"the expiry of an answered request leaves it as it is");
		assertEquals(Status.COMPLETE, answered.getStatus());
		assertThrows(Exception.class, () -> engine.jobs().invokeOperation("v/ops/hitl/respond",
			Hitl.answer(expiring.getID().toHexString()).answer("ok", true).build(), ctx).awaitResult(10_000),
			"an expired request cannot be answered");

		// Only the venue expires requests.
		Job asked = engine.jobs().invokeOperation(HITLAdapter.EXPIRE_OP.toString(),
			HITLAdapter.expiryInput(ctx.getUserDID(), Blob.fromHex(answeredId)), ctx);
		TestEngine.awaitJob(asked, Job::isFinished, 10_000, () -> "a user's expiry is refused");
		assertEquals(Status.FAILED, asked.getStatus());
		assertTrue(asked.getErrorMessage().contains(HITLAdapter.EXPIRE_VENUE_ONLY), asked.getErrorMessage());
	}

	/** Neither the name of the person asked nor that of the agent asking has a limit, so telling the person never stops a request. */
	@Test
	void aHitlRequestOpensAndEndsHoweverLongTheNames(TestInfo info) throws Exception {
		AString did = Strings.create(TestEngine.uniqueDID(info) + "-" + "x".repeat(1_000));
		engine.getVenueState().users().ensure(did);
		RequestContext ctx = RequestContext.of(did);
		AString agentId = Strings.create("a".repeat(70_000));
		TestAgents.ensure(engine.getVenueState().users().user(did), agentId, Maps.empty(), null);
		RequestContext asker = RequestContext.ofAgent(did, agentId);
		NotificationAdapter notifications = (NotificationAdapter) engine.getAdapter(NotificationAdapter.ADAPTER);
		List<Job> asked = new ArrayList<>();
		for (String title : List.of("Answered", "Rejected", "Cancelled", "Expires")) {
			Job job = engine.jobs().invokeOperation("v/ops/hitl/request", Hitl.request(title)
				.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), asker);
			assertEquals(Status.INPUT_REQUIRED, job.getStatus(), job.getErrorMessage());
			asked.add(job);
		}
		AVector<ACell> told = notifications.outstanding(did);
		assertEquals(4, told.count());
		assertEquals(asker.getAuthorityDID(), RT.getIn(told, 0, NotificationAdapter.ACTOR));

		engine.jobs().invokeOperation("v/ops/hitl/respond",
			Hitl.answer(asked.get(0).getID().toHexString()).answer("ok", true).build(), ctx).awaitResult(10_000);
		assertEquals(Status.COMPLETE, asked.get(0).getStatus());
		engine.jobs().invokeOperation("v/ops/hitl/respond",
			Hitl.reject(asked.get(1).getID().toHexString(), "No"), ctx).awaitResult(10_000);
		assertTrue(asked.get(1).isFinished());
		engine.jobs().cancelJob(asked.get(2).getID(), ctx);
		assertEquals(Status.CANCELLED, asked.get(2).getStatus());
		assertEquals(1, notifications.outstanding(did).count());

		step(application, 60_000).get(10, TimeUnit.SECONDS);
		TestEngine.awaitJob(asked.get(3), Job::isFinished, 10_000, () -> "the request expires at its time");
		assertEquals(Hitl.EXPIRED, engine.getVenueState().users().user(did).inbox().get(asked.get(3).getID()).get(Hitl.STATUS));
		told = notifications.outstanding(did);
		assertEquals(1, told.count());
		assertEquals(HITLAdapter.NOTIFY_EXPIRED, RT.getIn(told, 0, Fields.TYPE));
	}

	@Test
	void aHitlTimeoutSurvivesARestart(TestInfo info) throws Exception {
		MemoryStore store = new MemoryStore();
		AKeyPair key = AKeyPair.generate();
		AString did = TestEngine.uniqueDID(info);
		Blob kept;
		Blob lost;
		CoviaApplication first = TestEngine.application(store, CLOCK);
		try {
			Engine venue = first.mount(key, config(null)).launch();
			venue.getVenueState().users().ensure(did);
			RequestContext ctx = RequestContext.of(did);
			kept = venue.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Outlives a restart")
				.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), ctx).getID();
			Job gone = venue.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Loses its alarm")
				.ask(Hitl.approval("ok", "OK?")).timeout(60).build(), ctx);
			lost = gone.getID();
			// As when an event fired but the venue stopped before the request expired
			assertTrue(venue.gridScheduler().cancel(expiries(venue, gone).get(0), venue.venueContext()));
		} finally {
			first.close();
		}
		CLOCK.advance(60_000); // both fall due while the venue is down
		CoviaApplication second = TestEngine.application(store, CLOCK);
		try {
			Engine venue = second.mount(key, config(null)).launch();
			Job keptJob = venue.jobs().getJob(kept);
			Job lostJob = venue.jobs().getJob(lost);
			assertEquals(Status.INPUT_REQUIRED, keptJob.getStatus(), "recovered, still waiting");
			assertEquals(1, expiries(venue, keptJob).size(), "recovery leaves an expiry it finds");
			assertEquals(1, expiries(venue, lostJob).size(), "recovery restores a lost expiry from the request");
			second.update().get(10, TimeUnit.SECONDS);
			for (Job job : List.of(keptJob, lostJob)) {
				TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> "an overdue request expires at the first update");
				assertEquals(Status.FAILED, job.getStatus());
				assertEquals(Hitl.EXPIRED, venue.getVenueState().users().user(did).inbox()
					.get(job.getID()).get(Hitl.STATUS));
			}
		} finally {
			second.close();
		}
	}

	@Test
	void theTimerStartsADueEventAndWakesForAnEarlierOne(TestInfo info) throws Exception {
		CoviaApplication timed = TestEngine.application(VenueClock.SYSTEM);
		try {
			Engine venue = timed.mount(AKeyPair.generate(), config(null)).launch();
			RequestContext ctx = user(venue, info);
			Scheduler scheduler = venue.gridScheduler();
			String name = "timer-due-" + ctx.getUserDID();
			try (TestAdapter.TestGate gate = TestAdapter.createGate(name)) {
				// The timer waits an hour for this one...
				Blob later = scheduler.schedule(ECHO, Strings.create("later"), ctx, System.currentTimeMillis() + HOUR);
				// ...and is woken for one due now.
				scheduler.schedule(HOLD_START, gate(name), ctx, System.currentTimeMillis());
				entered(gate, "the timer starts the event due now");
				gate.release();
				assertTrue(scheduler.cancel(later, ctx));
			}
			assertFalse(timed.timer().failure().toCompletableFuture().isDone(), "the timer reported no failure");
		} finally {
			timed.close();
		}
	}

	@Test
	void theTimerStartsWhatWasAlreadyDueWhenAVenueStarts(TestInfo info) throws Exception {
		MemoryStore store = new MemoryStore();
		AKeyPair key = AKeyPair.generate();
		String name = "timer-at-start-" + TestEngine.uniqueDID(info);
		try (TestAdapter.TestGate gate = TestAdapter.createGate(name)) {
			CoviaApplication first = TestEngine.application(store, CLOCK);
			try {
				Engine venue = first.mount(key, config(null)).launch();
				// Long past by the system clock the venue runs on next
				venue.gridScheduler().schedule(HOLD_START, gate(name), user(venue, info), CLOCK.millis() + HOUR);
			} finally {
				first.close();
			}
			CoviaApplication second = TestEngine.application(store, VenueClock.SYSTEM);
			try {
				second.mount(key, config(null)).launch();
				entered(gate, "the timer starts the event the venue already had due");
				gate.release();
			} finally {
				second.close();
			}
		}
	}

	/** A clock an embedder might bring: it keeps what it is asked to run until the test runs it. */
	private static final class QueueingClock implements VenueClock {
		final DrivenClock time = DrivenClock.at(Instant.parse("2023-01-01T00:00:00Z"));
		final Queue<Long> delays = new ConcurrentLinkedQueue<>();
		final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();

		@Override public CVMLong get() {
			return time.get();
		}

		@Override public Future<?> schedule(long delayMillis, Runnable task) {
			delays.add(delayMillis);
			tasks.add(task);
			return new CompletableFuture<Void>();
		}
	}

	@Test
	void aClockOfAnEmbeddersOwnIsAskedToWakeTheApplication(TestInfo info) throws Exception {
		QueueingClock own = new QueueingClock();
		CoviaApplication waking = TestEngine.application(own);
		try {
			Engine venue = waking.mount(AKeyPair.generate(), config(null)).launch();
			RequestContext ctx = user(venue, info);
			String name = "own-clock-" + ctx.getUserDID();
			try (TestAdapter.TestGate gate = TestAdapter.createGate(name)) {
				venue.gridScheduler().schedule(HOLD_START, gate(name), ctx, own.time.millis() + HOUR);
				assertEquals(HOUR, own.delays.poll(), "the clock is told how long until the event is due");

				own.time.advance(HOUR);
				own.tasks.poll().run();
				entered(gate, "waking the application starts the due event");
				gate.release();
			}
			assertFalse(waking.timer().failure().toCompletableFuture().isDone(), "the timer reported no failure");
		} finally {
			waking.close();
		}
	}
}
