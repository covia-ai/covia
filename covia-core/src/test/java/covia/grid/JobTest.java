package covia.grid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import covia.api.Fields;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.JobFailedException;
import covia.exception.JobPollingFailedException;
import covia.exception.ModelDeclinedException;
import covia.exception.UnsupportedException;

/** Isolated because a fault case silences the global fault logger. */
@org.junit.jupiter.api.parallel.Isolated
public class JobTest {
	private static final AString LEGACY_PREV = Strings.intern("prev");

	@Test void repeatedUpdatesKeepOnlyCurrentState() {
		AMap<AString, ACell> initial = Maps.of(Fields.STATUS, Status.STARTED, Fields.OUTPUT, "a");
		Job job = Job.create(initial);
		for (int i = 0; i < 10_000; i++) {
			job.update(d -> d.assoc(Fields.OUTPUT, Strings.create("b")));
			job.updateData(initial);
		}
		assertEquals(initial, job.getData());
		assertEquals(convex.core.util.JSON.toString(initial), convex.core.util.JSON.toString(job.getData()));
		job.cancel();
		job.recordCancellation(Maps.of("outcome", "stopped"));
		assertFalse(job.getData().containsKey(LEGACY_PREV));
	}

	@Test void legacyChainsAreDiscardedWithoutWalkingOrChangingPayloads() {
		AMap<AString, ACell> payload = Maps.of(LEGACY_PREV, "application data");
		AMap<AString, ACell> current = Maps.of(Fields.STATUS, Status.COMPLETE, Fields.OUTPUT, payload);
		AMap<AString, ACell> legacy = current;
		for (int i = 0; i < 10_000; i++) legacy = current.assoc(LEGACY_PREV, legacy);
		Job job = Job.create(legacy);
		assertEquals(current, job.getData());
		assertEquals(payload, job.awaitResult());
		assertSame(current, Job.currentState(current), "normalisation is a no-op for current records");
		assertEquals(current, Job.currentState(current.assoc(LEGACY_PREV, Strings.create("unreadable old data"))));
		Job running = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		running.updateData(legacy);
		assertEquals(current, running.getData());
		assertEquals(payload, running.awaitResult());
	}

	@Test void cancellationEvidenceDoesNotReopenOrFinishTheJobAgain() {
		var finishes = new java.util.concurrent.atomic.AtomicInteger();
		var hooks = new java.util.concurrent.atomic.AtomicInteger();
		var notifications = new java.util.concurrent.atomic.AtomicInteger();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public void onFinish(AMap<AString, ACell> data) { finishes.incrementAndGet(); }
			@Override protected void onCancelled() { hooks.incrementAndGet(); }
		};
		AMap<AString, ACell> evidence = Maps.of("outcome", "acknowledged");
		job.recordCancellation(evidence);
		assertNull(job.getData().get(Fields.CANCELLATION));
		job.subscribe(j -> notifications.incrementAndGet());
		job.cancel("stop");
		var future = job.future();
		Throwable failure = assertThrows(Exception.class, future::join);
		job.recordCancellation(evidence);
		job.recordCancellation(evidence);
		job.completeWith(Strings.create("late result"));
		job.fail("late failure");
		assertEquals(Status.CANCELLED, job.getStatus());
		assertEquals(Strings.create("stop"), job.getData().get(Fields.ERROR));
		assertNull(job.getData().get(Fields.OUTPUT));
		assertEquals(evidence, job.getData().get(Fields.CANCELLATION));
		assertSame(failure.getCause(), assertThrows(Exception.class, future::join).getCause());
		assertEquals(1, finishes.get());
		assertEquals(1, hooks.get());
		assertEquals(2, notifications.get());
	}

	@Test void progressIsTheJobsCurrentStateNotItsHistory() {
		var notifications = new java.util.concurrent.atomic.AtomicInteger();
		var observed = new java.util.concurrent.atomic.AtomicInteger();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override protected void onProgress(AMap<AString, ACell> data) { observed.incrementAndGet(); }
		};
		job.subscribe(j -> notifications.incrementAndGet());

		assertTrue(job.progress("Reading the files", null));
		assertEquals(Maps.of(Fields.MESSAGE, Strings.create("Reading the files")), job.getData().get(Fields.PROGRESS),
			"no data, no data entry");
		assertFalse(job.progress("Reading the files", null), "the same progress again changes nothing");
		ACell detail = Maps.of("lastTool", "Bash: run the tests");
		assertTrue(job.progress("Running the tests", detail));
		assertEquals("Running the tests", Job.progressMessage(job.getData().get(Fields.PROGRESS)));
		assertEquals(detail, Job.progressData(job.getData().get(Fields.PROGRESS)));
		assertNull(job.getData().get(LEGACY_PREV));
		assertEquals(2, notifications.get());
		assertEquals(2, observed.get());

		// Progress is part of the record: a lifecycle change carries it on.
		job.update(d -> d.assoc(Fields.OUTPUT, Strings.create("partial")));
		assertEquals("Running the tests", Job.progressMessage(job.getData().get(Fields.PROGRESS)));

		job.completeWith(Strings.create("done"));
		assertEquals("Running the tests", Job.progressMessage(job.getData().get(Fields.PROGRESS)),
			"the finished record keeps the last progress");
		assertFalse(job.progress("too late", null));
		assertEquals("Running the tests", Job.progressMessage(job.getData().get(Fields.PROGRESS)));
	}

	@Test void progressReadsHoweverItWasWritten() {
		assertEquals("plain", Job.progressMessage(Strings.create("plain")));
		assertNull(Job.progressData(Strings.create("plain")));
		ACell flat = Maps.of("lastTool", "Bash: ls", "toolCalls", 3L);
		assertNull(Job.progressMessage(flat));
		assertEquals(flat, Job.progressData(flat), "a map without a message is all detail");
		assertNull(Job.progressMessage(convex.core.data.prim.CVMLong.create(40)));
		assertNull(Job.progressData(null));
	}

	@Test
	public void optionalProducerCodeSurvivesSnapshotAndExceptionWithoutClassifyingOtherFailures() {
		String code = "example:retry-later";
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		job.fail(code, "An explanation the producer may reword");
		Job restored = Job.create(job.getData());
		JobFailedException failure = assertThrows(JobFailedException.class, restored::getOutput);
		assertEquals(code, failure.getErrorCode());
		job.fail("other:failure", "A late failure must not replace the winning code");
		assertEquals(code, job.getErrorCode());

		Job unclassified = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		unclassified.fail("Unknown session");
		assertFalse(unclassified.getData().containsKey(Fields.ERROR_CODE));
		assertNull(new JobFailedException(unclassified).getErrorCode());
		Job exceptional = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		exceptional.fail(new InvalidInputException("Unknown session"));
		assertFalse(exceptional.getData().containsKey(Fields.ERROR_CODE));
		assertNull(exceptional.getErrorCode());
	}

	@Test
	public void aFailureWhoseTypeHasACodeIsToldApartHoweverItArrives() {
		ModelDeclinedException declined = new ModelDeclinedException("No answer", "provider", "model", "category");
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		job.fail(new java.util.concurrent.CompletionException(declined));
		Job restored = Job.create(job.getData());
		assertEquals(ModelDeclinedException.CODE, restored.getErrorCode());
		assertEquals(declined.failureInfo(), restored.getInfo());

		// As another venue's job gives it: the code and info alone
		ModelDeclinedException found = ModelDeclinedException.find(new JobFailedException(restored));
		assertEquals("No answer", found.getMessage());
		assertEquals(declined.failureInfo(), found.failureInfo());
		// In words of an operation's own
		ModelDeclinedException reworded = ModelDeclinedException.find(new InvalidInputException("Not today", declined));
		assertEquals("Not today", reworded.getMessage());
		assertEquals(declined.failureInfo(), reworded.failureInfo());
		assertNull(ModelDeclinedException.find(new InvalidInputException("No answer")), "never read from the wording");
		assertNull(ModelDeclinedException.find(new FaultException("Broken").initCause(declined)), "a fault is the code's own");

		// A wrapped job's code stays that job's
		Job wrapper = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		wrapper.fail(new JobFailedException(restored));
		assertNull(wrapper.getErrorCode());
		assertNull(wrapper.getInfo());
	}

	@Test
	public void errorCodeAndInfoAreEachOptional() {
		AMap<AString, ACell> info = Maps.of("attempt", 2);
		Job informed = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		informed.fail(null, "Busy", info);
		assertNull(informed.getErrorCode());
		assertEquals(info, informed.getInfo(), "info needs no code");

		// As an older venue records a failure, with some fields or none
		Job plain = Job.create(Maps.of(Fields.STATUS, Status.FAILED, Fields.ERROR, "Broken"));
		Job bare = Job.create(Maps.of(Fields.STATUS, Status.FAILED));
		assertEquals("Broken", plain.getErrorMessage());
		for (Job job : new Job[] {plain, bare}) {
			JobFailedException failure = assertThrows(JobFailedException.class, job::getOutput);
			assertEquals(job.getErrorMessage(), failure.getMessage());
			assertNull(failure.getErrorCode());
			assertNull(failure.getInfo());
			assertNull(ModelDeclinedException.find(failure));
		}
		assertNull(Job.create(Maps.of(Fields.STATUS, Status.FAILED, Fields.INFO, "not a map")).getInfo());
		Job declined = Job.create(Maps.of(Fields.STATUS, Status.FAILED, Fields.ERROR, "No answer",
			Fields.ERROR_CODE, ModelDeclinedException.CODE));
		assertEquals(Maps.empty(), ModelDeclinedException.find(new JobFailedException(declined)).failureInfo(),
			"a decline that says nothing more is still one");

		// A record takes what its source has, and nothing is left of what it had
		AMap<AString, ACell> started = Maps.of(Fields.STATUS, Status.STARTED);
		assertEquals(informed.getData().dissoc(Fields.STATUS), Job.withFailure(Maps.empty(), informed.getData()));
		assertEquals(started, Job.withFailure(Job.withFailure(started, informed.getData()), bare.getData()));
	}

	@Test
	public void testCancellationRunsOnceAndSeesCommittedState() {
		var calls = new java.util.concurrent.atomic.AtomicInteger();
		var holder = new java.util.concurrent.atomic.AtomicReference<Job>();
		Job job = new Job(Maps.of(Fields.STATUS, Status.PENDING)) {
			@Override protected void onCancelled() {
				assertEquals(Status.CANCELLED, holder.get().getStatus());
				calls.incrementAndGet();
			}
		};
		holder.set(job);
		job.cancel();
		job.cancel();
		job.completeWith(Strings.create("too late"));
		assertEquals(1, calls.get());
		assertEquals(Status.CANCELLED, job.getStatus());
	}

	@Test
	public void testTerminalCleanupPrecedesResultContinuation() {
		var released = new java.util.concurrent.atomic.AtomicBoolean();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public void onFinish(AMap<AString, ACell> next) { released.set(true); }
		};
		var next = job.future().thenRun(() -> {
			assertEquals(Status.COMPLETE, job.getStatus());
			assertTrue(released.get(), "the completed job's cleanup runs before the next step");
		});
		job.completeWith(null);
		next.join();
	}

	@Test
	public void testCancellationLosingToCompletionDoesNotRunCancellation() throws Exception {
		var entered = new java.util.concurrent.CountDownLatch(1);
		var release = new java.util.concurrent.CountDownLatch(1);
		var calls = new java.util.concurrent.atomic.AtomicInteger();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public AMap<AString, ACell> processUpdate(AMap<AString, ACell> next) {
				if (Status.CANCELLED.equals(next.get(Fields.STATUS))) {
					entered.countDown();
					awaitLatch(release);
				}
				return next;
			}
			@Override protected void onCancelled() { calls.incrementAndGet(); }
		};
		var cancelling = CompletableFuture.runAsync(job::cancel);
		try {
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			job.completeWith(Strings.create("winner"));
		} finally { release.countDown(); }
		cancelling.get(5, TimeUnit.SECONDS);
		assertEquals(Status.COMPLETE, job.getStatus());
		assertEquals(0, calls.get());
	}

	@Test
	public void testCompetingCancellationsOnlyRunTheWinner() throws Exception {
		var ready = new java.util.concurrent.CountDownLatch(2);
		var calls = new java.util.concurrent.atomic.AtomicInteger();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public AMap<AString, ACell> processUpdate(AMap<AString, ACell> next) {
				ready.countDown();
				awaitLatch(ready);
				return next;
			}
			@Override protected void onCancelled() { calls.incrementAndGet(); }
		};
		var first = CompletableFuture.runAsync(job::cancel);
		var second = CompletableFuture.runAsync(job::cancel);
		CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS);
		assertEquals(1, calls.get());
		assertEquals(Status.CANCELLED, job.getStatus());
	}

	@Test
	public void testLosingFailureCannotReplaceWinningCause() {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		job.setPreserveFailureCause(true);
		var winner = new InvalidInputException("winner");
		job.fail(winner);
		job.fail(new InvalidInputException("loser"));
		assertEquals("winner", job.getErrorMessage());
		var error = assertThrows(java.util.concurrent.CompletionException.class, () -> job.future().join());
		org.junit.jupiter.api.Assertions.assertSame(winner, error.getCause());
	}

	@Test
	public void testFailureCauseIsPublishedWithTerminalState() throws Exception {
		var committed = new java.util.concurrent.CountDownLatch(1);
		var release = new java.util.concurrent.CountDownLatch(1);
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public void onUpdate(AMap<AString, ACell> next) {
				committed.countDown();
				awaitLatch(release);
			}
		};
		job.setPreserveFailureCause(true);
		var winner = new InvalidStateException("winner");
		var update = CompletableFuture.runAsync(() -> job.fail(winner));
		try {
			assertTrue(committed.await(5, TimeUnit.SECONDS));
			job.fail(new InvalidInputException("loser"));
			var error = assertThrows(java.util.concurrent.CompletionException.class, () -> job.future().join());
			org.junit.jupiter.api.Assertions.assertSame(winner, error.getCause());
		} finally { release.countDown(); }
		update.get(5, TimeUnit.SECONDS);
	}

	@Test
	public void testThrowingCancellationStillCompletesAndFinishesJob() {
		var finished = new java.util.concurrent.atomic.AtomicInteger();
		Job job = new Job(Maps.of(Fields.STATUS, Status.STARTED)) {
			@Override public void onFinish(AMap<AString, ACell> next) { finished.incrementAndGet(); }
			@Override protected void onCancelled() { throw new IllegalStateException("cleanup failed"); }
		};
		var future = job.future();
		assertThrows(IllegalStateException.class, job::cancel);
		assertEquals(Status.CANCELLED, job.getStatus());
		assertTrue(future.isCompletedExceptionally());
		assertEquals(1, finished.get());
	}

	@Test
	public void testStartAndResumeCommitBeforeContinuation() {
		Job job = new Job(Maps.of(Fields.STATUS, Status.PENDING)) {
			@Override protected boolean supportsPause() { return true; }
			@Override protected void onPaused() { assertEquals(Status.PAUSED, getStatus()); }
			@Override protected boolean supportsResume() { return true; }
			@Override protected void onResumed() {
				assertEquals(Status.STARTED, getStatus());
				setStatus(Status.INPUT_REQUIRED);
			}
		};
		assertTrue(job.start(() -> assertEquals(Status.STARTED, job.getStatus())));
		assertFalse(job.start(() -> { throw new AssertionError("already started"); }));
		job.pause();
		job.resume();
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(), "continuation's next state must not be overwritten");
		// A job waiting for input is carried on by a message, whatever its operation can resume
		assertThrows(InvalidStateException.class, job::resume);
		assertEquals(Status.INPUT_REQUIRED, job.getStatus());
	}

	@Test
	public void testContinuationErrorFailsJobAndCancelledStartDoesNoWork() throws Exception {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.PENDING,
			Fields.OP, Strings.create("broken:run"), Fields.ADAPTER, Strings.create("broken")));
		var broken = new LinkageError("broken module");
		// The Job reports the fault, logging it at ERROR as it must
		FaultException thrown = quietFaults(() -> assertThrows(FaultException.class,
			() -> job.start(() -> { throw broken; })));
		String report = FaultException.FAILED.formatted(Job.OPERATION.formatted("broken:run"),
			"LinkageError", FaultException.ADAPTER.formatted("broken"));
		assertEquals(report, thrown.getMessage(), "the starter receives the Job's report");
		assertSame(broken, thrown.getCause());
		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(report, job.getErrorMessage());
		assertTrue(job.future().isCompletedExceptionally());
		Job cancelled = Job.create(Maps.of(Fields.STATUS, Status.PENDING));
		cancelled.cancel();
		assertFalse(cancelled.start(() -> { throw new AssertionError("must not execute"); }));
	}

	/** Runs {@code body} with the fault logger silenced: the level is global, so the class is isolated. */
	private static <T> T quietFaults(java.util.concurrent.Callable<T> body) throws Exception {
		var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(FaultException.class);
		var before = logger.getLevel();
		logger.setLevel(ch.qos.logback.classic.Level.OFF);
		try {
			return body.call();
		} finally {
			logger.setLevel(before);
		}
	}

	private static void awaitLatch(java.util.concurrent.CountDownLatch latch) {
		try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
		catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
	}

	@Test
	public void testTimedAwaitDoesNotFailAuthoritativeJob() {
		Job job = Job.create(Maps.of(
			Fields.ID, Blob.parse("0x00112233445566778899aabbccddeeff"),
			Fields.STATUS, Status.STARTED));

		assertThrows(JobPollingFailedException.class, () -> job.awaitResult(10));
		assertEquals(Status.STARTED, job.getStatus(),
			"a caller-side wait timeout must not mutate the authoritative job");

		job.completeWith(Strings.create("eventual result"));
		assertEquals(Strings.create("eventual result"), job.awaitResult(100));
	}

	@Test
	public void testPollingFailureDoesNotChangeLastKnownStatus() {
		Job job = Job.create(Maps.of(
			Fields.ID, Blob.parse("0x00112233445566778899aabbccddee00"),
			Fields.STATUS, Status.STARTED));
		job.future();
		job.pollingFailed(new RuntimeException("transport lost"));

		assertThrows(JobPollingFailedException.class, job::awaitResult);
		assertEquals(Status.STARTED, job.getStatus());
	}

	// ========== Observation failure retained without a future (#513) ==========

	@Test
	public void testPollingFailureBeforeLazyFutureDoesNotHangLateWaiter() {
		Job job = Job.create(Maps.of(
			Fields.ID, Blob.parse("0x00112233445566778899aabbccddee01"),
			Fields.STATUS, Status.STARTED));
		RuntimeException cause = new RuntimeException("transport lost");
		job.pollingFailed(cause);

		CompletableFuture<ACell> f = job.future();
		assertTrue(f.isCompletedExceptionally(), "a late future must settle, not hang");
		JobPollingFailedException ex = assertThrows(JobPollingFailedException.class, job::awaitResult);
		assertSame(cause, ex.getCause());
		assertEquals(job.getID(), ex.getJobId());
		assertEquals(Status.STARTED.toString(), ex.getLastKnownStatus());
		assertEquals(Status.STARTED, job.getStatus(),
			"loss of observation never touches the authoritative record");
	}

	@Test
	public void testPollingFailureIsRetainedForSetFuture() {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		job.pollingFailed(new RuntimeException("transport lost"));
		CompletableFuture<ACell> f = new CompletableFuture<>();
		job.setFuture(f);
		assertTrue(f.isCompletedExceptionally());
	}

	@Test
	public void testFirstObservationFailureWins() {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		RuntimeException first = new RuntimeException("first");
		job.pollingFailed(first);
		job.pollingFailed(new RuntimeException("second"));
		JobPollingFailedException ex = assertThrows(JobPollingFailedException.class, job::awaitResult);
		assertSame(first, ex.getCause());
	}

	@Test
	public void testAuthoritativeCompletionWinsForLateWaiter() throws Exception {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
		job.pollingFailed(new RuntimeException("transport lost"));
		job.completeWith(Strings.create("done"));
		assertEquals(Strings.create("done"), job.future().get(1, TimeUnit.SECONDS),
			"a waiter arriving after the job actually finished gets the result, not a stale observation failure");
	}

	@Test
	public void testConcurrentFutureCreationDuringPollingFailure() throws Exception {
		for (int round = 0; round < 20; round++) {
			Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));
			var start = new java.util.concurrent.CountDownLatch(1);
			var creators = new java.util.ArrayList<CompletableFuture<CompletableFuture<ACell>>>();
			for (int i = 0; i < 4; i++) {
				creators.add(CompletableFuture.supplyAsync(() -> {
					try { start.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
					return job.future();
				}));
			}
			CompletableFuture<Void> failer = CompletableFuture.runAsync(() -> {
				try { start.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
				job.pollingFailed(new RuntimeException("transport lost"));
			});
			start.countDown();
			failer.get(5, TimeUnit.SECONDS);
			CompletableFuture<ACell> shared = job.future();
			for (var c : creators) {
				assertSame(shared, c.get(5, TimeUnit.SECONDS), "one future per job");
			}
			assertThrows(ExecutionException.class, () -> shared.get(5, TimeUnit.SECONDS),
				"every ordering of future creation and polling failure settles the future");
		}
	}

	@Test public void testIDParse() {
		assertEquals(Blob.parse("0x1234"),Job.parseID("0x1234"));
		assertEquals(Blob.parse("0x1234"),Job.parseID(Strings.create("0x1234")));
	}

	/**
	 * A job id starts with a time in milliseconds, and the lowest id at a time
	 * bounds every id with that time or a later one (JOBS.md, Job ids).
	 */
	@Test public void testIDTimeAndSeekBound() {
		long t = 1_763_600_000_123L;
		Blob bound = Job.lowestIDAt(t);
		assertEquals(t, Job.idTime(bound));

		// An id as a venue gives it at t: time, counter, random half
		Blob id = Blob.parse("0x" + String.format("%012x", t) + "ffff" + "ffffffffffffffff");
		assertEquals(t, Job.idTime(id));
		assertTrue(bound.compareTo(id) <= 0, "the bound is at or below every id with its time");
		assertTrue(id.compareTo(Job.lowestIDAt(t + 1)) < 0, "and below the bound of the next millisecond");
		assertTrue(Job.lowestIDAt(t - 1).compareTo(bound) < 0);

		assertTrue(Job.lowestIDAt(-5).compareTo(Job.lowestIDAt(0)) == 0, "a time before the epoch bounds every id");
		assertThrows(IllegalArgumentException.class, () -> Job.idTime(Blob.parse("0x1234")));
	}

	@Test public void testBuild() {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job=Job.create(data);
		assertFalse(job.isComplete());
		assertFalse(job.isFinished());
	}
	
	@Test public void testComplete() {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.COMPLETE,
			Fields.OUTPUT,1
		);
		Job job=Job.create(data);
		assertTrue(job.isComplete());
		assertTrue(job.isFinished());
	}
	
	@Test public void testFailed() {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.FAILED
		);
		Job job=Job.create(data);
		assertFalse(job.isComplete());
		assertTrue(job.isFinished());
	}

	@Test
	public void testPauseAndResumeErrorsExplainExpectedStateOrAction() {
		Job pending = Job.create(Maps.of(Fields.ID, "pending", Fields.STATUS, Status.PENDING));
		InvalidStateException pendingPause = assertThrows(InvalidStateException.class, pending::pause);
		assertFalse(pendingPause.getMessage().isBlank());

		Job running = Job.create(Maps.of(Fields.ID, "running", Fields.STATUS, Status.STARTED));
		UnsupportedException unsupportedPause = assertThrows(UnsupportedException.class, running::pause);
		assertFalse(unsupportedPause.getMessage().isBlank());

		InvalidStateException runningResume = assertThrows(InvalidStateException.class, running::resume);
		assertFalse(runningResume.getMessage().isBlank());
	}

	/**
	 * Test that awaitResult() returns immediately when job completes successfully
	 */
	@Test public void testAwaitResultOnComplete() throws Exception {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Complete the job asynchronously
		CompletableFuture.runAsync(() -> job.completeWith(Strings.create("result")));

		// awaitResult should return the result
		ACell result = job.awaitResult();
		assertEquals(Strings.create("result"), result);
	}

	/**
	 * Test that awaitResult() throws JobFailedException when job fails
	 */
	@Test public void testAwaitResultOnFail() throws Exception {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Fail the job asynchronously
		CompletableFuture.runAsync(() -> job.fail("Test failure"));

		// awaitResult should throw JobFailedException
		assertThrows(JobFailedException.class, () -> job.awaitResult());
	}

	/**
	 * Test that getFuture (via awaitResult) completes exceptionally when job is already failed
	 */
	@Test public void testAwaitResultOnAlreadyFailed() {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Fail the job first
		job.fail("Already failed");
		assertTrue(job.isFinished());

		// Now awaitResult should throw immediately
		assertThrows(JobFailedException.class, () -> job.awaitResult());
	}

	/**
	 * Test the race condition scenario: getFuture called after job already finished
	 * This simulates what happens when gridRun calls awaitResult after the async task has already failed
	 */
	@Test public void testRaceConditionFutureAfterFail() throws Exception {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Fail the job immediately (simulating fast async failure)
		job.fail("Fast failure");

		// A waiter arriving now finds the failure already settled, so cannot hang
		assertTrue(job.future().isCompletedExceptionally());
		assertThrows(JobFailedException.class, job::awaitResult);
	}

	/**
	 * Test cancel() properly completes the future
	 */
	@Test public void testAwaitResultOnCancel() {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Cancel the job
		job.cancel();

		// awaitResult should throw JobFailedException
		assertThrows(JobFailedException.class, () -> job.awaitResult());
	}

	/**
	 * Simulates the exact gridRun scenario:
	 * 1. Outer job is created (grid:run)
	 * 2. Async task starts, creates inner job
	 * 3. Inner job fails
	 * 4. Outer job's async task catches failure and calls outerJob.fail()
	 * 5. MCP calls outerJob.awaitResult()
	 *
	 * The bug was that outerJob.awaitResult() would hang because the future wasn't being completed
	 */
	@Test public void testNestedJobFailurePattern() throws Exception {
		// Create outer job (simulates grid:run job)
		AMap<AString,ACell> outerData = Maps.of(
			Fields.ID,"outer-123",
			Fields.STATUS,Status.PENDING
		);
		Job outerJob = Job.create(outerData);

		// Create inner job (simulates test:error job)
		AMap<AString,ACell> innerData = Maps.of(
			Fields.ID,"inner-456",
			Fields.STATUS,Status.PENDING
		);
		Job innerJob = Job.create(innerData);

		// Simulate async task that:
		// 1. Waits on inner job
		// 2. On inner failure, fails the outer job
		CompletableFuture<Void> asyncTask = CompletableFuture.runAsync(() -> {
			// Fail inner job immediately
			innerJob.fail("Inner operation failed");

			// Now try to await inner result - this should throw
			try {
				innerJob.awaitResult();
			} catch (JobFailedException e) {
				// Expected - now fail the outer job
				outerJob.fail("Inner job failed: " + e.getMessage());
			}
		});

		// Wait for async task to complete
		asyncTask.get(5, TimeUnit.SECONDS);

		// Outer job should be finished
		assertTrue(outerJob.isFinished(), "Outer job should be finished");
		assertEquals(Status.FAILED, outerJob.getStatus());

		// A waiter on the outer job finds its failure already settled, so cannot hang
		assertTrue(outerJob.future().isCompletedExceptionally());
		assertThrows(JobFailedException.class, outerJob::awaitResult);
	}

	/**
	 * Test the specific timing issue: future created AFTER job already failed
	 */
	@Test public void testFutureCreatedAfterFailure() throws Exception {
		AMap<AString,ACell> data = Maps.of(
			Fields.ID,"123456",
			Fields.STATUS,Status.PENDING
		);
		Job job = Job.create(data);

		// Fail the job immediately - before any future is created
		job.fail("Immediate failure");

		// Verify job is failed
		assertTrue(job.isFinished());
		assertFalse(job.isComplete());
		assertEquals(Status.FAILED, job.getStatus());

		// The future, made only now, is already settled, so awaitResult cannot hang
		assertTrue(job.future().isCompletedExceptionally());
		assertThrows(JobFailedException.class, job::awaitResult);
	}
}
