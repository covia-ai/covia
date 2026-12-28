package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Isolated;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.StoreException;
import covia.api.Fields;

/**
 * A failure on the way to starting due events loses, repeats and blocks none of
 * them, wherever it comes: what has left the schedule starts, the rest waits,
 * and the scheduler asks to be woken again (GRID_SCHEDULER.md, Updates).
 *
 * <p>Isolated because a failure is logged at ERROR, which these tests silence.</p>
 */
@Isolated
class SchedulerFailureTest {

	private static final long HOUR = 3_600_000L;
	private static final int EVENTS = 4;
	private static final AString APPEND = Strings.create("v/ops/covia/append");

	/** A clock that fails when it is asked the time at a chosen point of starting events, and keeps what it is asked to run. */
	private static final class FailingClock implements VenueClock {
		final DrivenClock time = DrivenClock.at(Instant.parse("2023-01-01T00:00:00Z"));
		final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
		final Queue<Long> delays = new ConcurrentLinkedQueue<>();
		/** How many more readings while starting events until those that fail, or negative for none. */
		final AtomicInteger until = new AtomicInteger(-1);
		/** How many readings then fail. */
		final AtomicInteger failures = new AtomicInteger();
		final AtomicBoolean failed = new AtomicBoolean();
		final AtomicBoolean onlyNext = new AtomicBoolean();

		/** Fails once, where a change to the schedule has been made and the next due time is worked out. */
		void failWhenLookingForWhatIsNext() {
			failAt(0, 1);
			onlyNext.set(true);
		}

		void failAt(int reading, int times) {
			onlyNext.set(false);
			failed.set(false);
			failures.set(times);
			until.set(reading);
		}

		@Override public CVMLong get() {
			if (until.get() >= 0 && startingEvents() && until.getAndUpdate(n -> (n > 0) ? n - 1 : n) == 0
					&& failures.getAndUpdate(n -> (n > 0) ? n - 1 : n) > 0) {
				failed.set(true);
				throw new StoreException("injected failure");
			}
			return time.get();
		}

		private boolean startingEvents() {
			return StackWalker.getInstance().walk(frames -> frames.anyMatch(f ->
				f.getClassName().equals(Scheduler.class.getName()) && f.getMethodName().equals("claim") && !onlyNext.get()
					|| f.getMethodName().equals("nextUpdateTimeLocked")));
		}

		@Override public Future<?> schedule(long delayMillis, Runnable task) {
			delays.add(delayMillis);
			tasks.add(task);
			return new CompletableFuture<Void>();
		}
	}

	private static AVector<ACell> ran(Engine venue, RequestContext ctx) {
		ACell list = venue.resolvePath(Strings.create("w/ran"), ctx);
		return (list instanceof AVector<?>) ? convex.core.lang.RT.ensureVector(list) : convex.core.data.Vectors.empty();
	}

	/** Schedules the events, fails at the given reading, then does only what the clock is asked to. */
	private static boolean eachRunsOnce(FailingClock clock, Engine venue, String user, boolean tracked,
			int reading, int times) throws Exception {
		String at = "failure " + times + " times from reading " + reading;
		AString did = Strings.create(user + "-" + reading);
		venue.getVenueState().users().ensure(did);
		RequestContext ctx = RequestContext.of(did);
		long due = clock.time.millis() + HOUR;
		for (int i = 0; i < EVENTS; i++) {
			venue.gridScheduler().schedule(APPEND, Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.create(i)), ctx,
				due + i, null, tracked);
		}
		clock.time.advance(HOUR + EVENTS);
		clock.failAt(reading, times);
		long deadline = System.nanoTime() + TestSignal.TIMEOUT_MS * 1_000_000;
		while (ran(venue, ctx).count() < EVENTS || venue.gridScheduler().list(ctx).count() > 0) {
			assertTrue(System.nanoTime() < deadline, () -> at + ": only " + ran(venue, ctx) + " ran, and "
				+ venue.gridScheduler().list(ctx) + " are still scheduled");
			Runnable wake = clock.tasks.poll();
			if (wake != null) wake.run();
			else Thread.sleep(1);
		}
		clock.until.set(-1);
		AVector<ACell> ran = ran(venue, ctx);
		assertEquals(EVENTS, ran.count(), at + ": each event runs once: " + ran);
		for (int i = 0; i < EVENTS; i++) assertTrue(ran.contains(CVMLong.create(i)), at + ": " + ran);
		return clock.failed.get();
	}

	private static void sweep(TestInfo info, boolean tracked, int maxConcurrency, int times) throws Exception {
		FailingClock clock = new FailingClock();
		CoviaApplication application = TestEngine.application(clock);
		try {
			Engine venue = application.mount(AKeyPair.generate(), new Config(Maps.of(
				Config.USERS, Maps.of(Config.AUTO_CREATE, true),
				Config.SCHEDULER, Maps.of(Config.MAX_CONCURRENCY, CVMLong.create(maxConcurrency))))).launch();
			TestLogs.quiet(CoviaApplication.class, () -> TestLogs.quiet(Scheduler.class, () -> {
				int reading = 0;
				while (eachRunsOnce(clock, venue, TestEngine.uniqueDID(info).toString(), tracked, reading, times)) reading++;
				assertTrue(reading > EVENTS, "the clock is read while each event is claimed: " + reading);
			}));
		} finally {
			application.close();
		}
	}

	@Test
	void aFailureWhereverItComesLosesAndRepeatsNoEvent(TestInfo info) throws Exception {
		sweep(info, false, EVENTS, 1);
	}

	@Test
	void norAnyTrackedEvent(TestInfo info) throws Exception {
		sweep(info, true, EVENTS, 1);
	}

	/** Each event but the first is claimed when the one before it has started, with no update waiting on a caller's thread. */
	@Test
	void norAnyEventWaitingForAPlace(TestInfo info) throws Exception {
		sweep(info, true, 1, 1);
	}

	@Test
	void norWhenTheNextAttemptFailsToo(TestInfo info) throws Exception {
		sweep(info, true, EVENTS, StoreAttempts.LIMIT - 1);
	}

	/** An event that cannot be claimed however often it is tried fails, and those behind it run. */
	@Test
	void anEventTheStoreKeepsFailingDoesNotHoldUpTheRest(TestInfo info) throws Exception {
		FailingClock clock = new FailingClock();
		CoviaApplication application = TestEngine.application(clock);
		try {
			Engine venue = application.mount(AKeyPair.generate(),
				new Config(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)))).launch();
			AString did = TestEngine.uniqueDID(info);
			venue.getVenueState().users().ensure(did);
			RequestContext ctx = RequestContext.of(did);
			long due = clock.time.advance(1000) + HOUR;
			for (int i = 0; i < 2; i++) {
				venue.gridScheduler().schedule(APPEND, Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.create(i)),
					ctx, due + i, null, true);
			}
			clock.time.advance(HOUR + 1);
			clock.failAt(0, StoreAttempts.LIMIT);
			TestLogs.quiet(CoviaApplication.class, () -> TestLogs.quiet(covia.exception.FaultException.class, () -> {
				for (int i = 1; i < StoreAttempts.LIMIT; i++) {
					assertTrue(application.update().isCompletedExceptionally());
					assertEquals(2, venue.gridScheduler().list(ctx).count(), "both are still scheduled");
				}
				application.update().get(TestSignal.TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
					.forEach(job -> job.future().handle((result, failure) -> null).join());
			}));
			assertEquals(0, venue.gridScheduler().list(ctx).count());
			assertEquals(convex.core.data.Vectors.of(CVMLong.ONE), ran(venue, ctx));
		} finally {
			application.close();
		}
	}

	@Test
	void afterAFailureTheClockIsAskedToWakeTheApplicationShortly(TestInfo info) throws Exception {
		FailingClock clock = new FailingClock();
		CoviaApplication application = TestEngine.application(clock);
		try {
			Engine venue = application.mount(AKeyPair.generate(),
				new Config(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)))).launch();
			AString did = TestEngine.uniqueDID(info);
			venue.getVenueState().users().ensure(did);
			venue.gridScheduler().schedule(APPEND, Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.ONE),
				RequestContext.of(did), clock.time.millis() + HOUR);
			clock.time.advance(HOUR);
			clock.delays.clear();
			clock.failAt(0, Integer.MAX_VALUE);
			TestLogs.quiet(CoviaApplication.class, () -> clock.tasks.poll().run());
			assertTrue(clock.failed.get());
			assertTrue(clock.delays.stream().allMatch(delay -> delay == Scheduler.RETRY_MS) && !clock.delays.isEmpty(), "not at once, so a failure that lasts does not spin");
			assertEquals(1, venue.gridScheduler().list(RequestContext.of(did)).count(), "the event is still scheduled");
		} finally {
			clock.until.set(-1);
			application.close();
		}
	}

	/** A change that was made is answered as made, though what is due next could not be worked out. */
	@Test
	void aFailureAfterTheScheduleChangedDoesNotFailTheChange(TestInfo info) throws Exception {
		FailingClock clock = new FailingClock();
		CoviaApplication application = TestEngine.application(clock);
		try {
			Engine venue = application.mount(AKeyPair.generate(),
				new Config(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)))).launch();
			AString did = TestEngine.uniqueDID(info);
			venue.getVenueState().users().ensure(did);
			RequestContext ctx = RequestContext.of(did);
			Scheduler scheduler = venue.gridScheduler();
			long due = clock.time.millis() + HOUR;
			scheduler.schedule(APPEND, Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.ZERO), ctx, due);

			clock.failWhenLookingForWhatIsNext();
			Blob handle = scheduler.schedule(APPEND, Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.ONE), ctx, due + 1);
			assertTrue(clock.failed.get());
			assertNotNull(handle);
			assertEquals(2, scheduler.list(ctx).count());
			assertTrue(clock.delays.contains(Scheduler.RETRY_MS), "the application looks again shortly: " + clock.delays);

			for (Boolean tracked : new Boolean[] {false, true}) {
				Blob event = scheduler.schedule(APPEND,
					Maps.of(Fields.PATH, "w/ran", Fields.VALUE, CVMLong.create(tracked ? 3 : 2)), ctx, due + 2, null, tracked);
				clock.failWhenLookingForWhatIsNext();
				scheduler.trigger(event, ctx).get(TestSignal.TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
				assertTrue(clock.failed.get());
			}
			assertEquals(convex.core.data.Vectors.of(CVMLong.create(2), CVMLong.create(3)), ran(venue, ctx));

			clock.failWhenLookingForWhatIsNext();
			assertTrue(scheduler.cancel(handle, ctx));
			assertTrue(clock.failed.get());

			clock.failWhenLookingForWhatIsNext();
			scheduler.scheduleChanged();
			assertTrue(clock.failed.get());
			assertEquals(1, scheduler.list(ctx).count());
		} finally {
			clock.until.set(-1);
			application.close();
		}
	}

	@Test
	void onlyTheStoresFailureIsTriedAgain() {
		AtomicInteger tries = new AtomicInteger();
		assertEquals(StoreAttempts.LIMIT, StoreAttempts.run(() -> {
			if (tries.incrementAndGet() < StoreAttempts.LIMIT) throw new StoreException("injected failure");
			return tries.get();
		}));
		tries.set(0);
		assertThrows(StoreException.class, () -> StoreAttempts.run(() -> {
			tries.incrementAndGet();
			throw new StoreException("injected failure");
		}));
		assertEquals(StoreAttempts.LIMIT, tries.get());
		tries.set(0);
		assertThrows(IllegalStateException.class, () -> StoreAttempts.run(() -> {
			tries.incrementAndGet();
			throw new IllegalStateException();
		}));
		assertEquals(1, tries.get());
	}
}
