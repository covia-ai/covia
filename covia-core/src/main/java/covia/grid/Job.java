package covia.grid;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.JobFailedException;
import covia.exception.InvalidStateException;
import covia.exception.JobPollingFailedException;
import covia.exception.UnsupportedException;

/**
 * Class representing a Covia Job.
 *
 * <p>Lifecycle transitions atomically update the backing record before running
 * hooks. Ordinary client/transient handles use local state; recorded venue
 * handles supply a lattice component. Terminal states are sticky. Futures,
 * original results and typed failures are runtime state, never persisted.</p>
 */
public class Job {

	/** Job status data — atomic for lock-free concurrent updates */
	protected record State(AMap<AString, ACell> data, Throwable failureCause) {
		public State {}
	}
	private final AtomicReference<State> state;
	/** Runtime terminal outcome, including original output and typed failure.
	 * It is not a second mutable job record. */
	private final AtomicReference<State> terminalOutcome = new AtomicReference<>();

	protected volatile boolean cancelled = false;

	/** Lazy result future — atomic for safe publication */
	private final AtomicReference<CompletableFuture<ACell>> resultFuture = new AtomicReference<>();

	/** Observation failure retained independently of the lazy future (#513). */
	private final AtomicReference<JobPollingFailedException> observationFailure = new AtomicReference<>();
	/** Whether this Job has a durable venue record. Transient invocation wrappers
	 * still use the complete Job lifecycle, but disappear when execution ends. */
	private final boolean recorded;
	/** Result-oriented callers may request the original typed failure instead of
	 * the transport-safe {@link JobFailedException}. */
	private volatile boolean preserveFailureCause;

	/** Obsolete field, recognised only to discard legacy state chains. */
	private static final AString LEGACY_PREV = Strings.intern("prev");

	/** Current state of a job, including records from older venues. Only the
	 * top-level legacy link is removed; payloads and message history are intact.
	 * Never walks the chain, whose depth and contents are unbounded. */
	public static AMap<AString, ACell> currentState(AMap<AString, ACell> record) {
		return record == null ? null : record.dissoc(LEGACY_PREV);
	}

	/** Normalises an explicitly requested job listing without writing to storage. */
	public static Index<Blob, ACell> currentStates(Index<Blob, ACell> records) {
		Index<Blob, ACell> result = records;
		for (var entry : records.entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
			if (record == null) continue;
			AMap<AString, ACell> current = currentState(record);
			if (current != record) result = result.assoc(entry.getKey(), current);
		}
		return result;
	}

	/**
	 * Per-Job listeners invoked on every successful state update. Consumers
	 * subscribe via {@link #subscribe(Consumer)} and see the Job (not a snapshot)
	 * with {@link #getData()} reflecting the latest committed state, which may
	 * already include a subsequent transition. Cross-cutting listeners (every Job in a
	 * venue) belong on {@code JobManager} instead — this list is for
	 * per-Job consumers like SSE subscriptions.
	 */
	private final CopyOnWriteArrayList<Consumer<Job>> listeners = new CopyOnWriteArrayList<>();

	public Job(AMap<AString, ACell> status) {
		this(status, true);
	}

	/**
	 * Creates a Job with an explicit recording policy. Venue implementations use
	 * this for transient result-oriented invocation wrappers; ordinary client and
	 * server Jobs are recorded by default.
	 * A null status binds no local record: subclasses must supply both
	 * {@link #getData()} and {@link #updateState(UnaryOperator, Throwable)}.
	 */
	protected Job(AMap<AString, ACell> status, boolean recorded) {
		status = currentState(status);
		this.state = new AtomicReference<>(status == null ? null : new State(status, null));
		if (status != null && isFinished(status)) terminalOutcome.set(new State(status, null));
		this.recorded = recorded;
	}

	/**
	 * Whether this Job has a durable record that can be queried after execution.
	 * False means it is an in-memory invocation wrapper only.
	 */
	public boolean isRecorded() {
		return recorded;
	}

	public static boolean isFinished(AMap<AString, ACell> jobData) {
		AString status = RT.ensureString(jobData.get(Fields.STATUS));
		if (status == null) throw new Error("Job status should never be null");
		return status.equals(Status.COMPLETE)
			|| status.equals(Status.FAILED)
			|| status.equals(Status.CANCELLED)
			|| status.equals(Status.REJECTED);
	}

	public static Blob parseID(Object a) {
		if (a instanceof Blob b) return b;
		if (a instanceof ABlob b) return b.toFlatBlob();
		if (a instanceof String s) return Blob.parse(s);
		if (a instanceof AString s) return Blob.parse(s.toString());
		throw new IllegalArgumentException("Unable to convert to Job ID: " + a);
	}

	/** Length in bytes of a job id a Covia venue gives. */
	private static final int ID_LENGTH = 16;
	/** Bytes at the start of a job id holding a time in milliseconds. */
	private static final int ID_TIME_BYTES = 6;
	/** Why {@link #idTime} refuses an id. */
	public static final String NOT_A_VENUE_JOB_ID = "Not a job id a Covia venue gives: %s";

	/**
	 * The lowest id a Covia venue can give a job it creates at or after
	 * {@code timeMillis}, for use as a seek bound on an account's job index
	 * ({@code venue/docs/JOBS.md}, Job ids): the jobs from
	 * {@code Index.seek(lowestIDAt(t))} to the end are the ones created since
	 * {@code t}.
	 *
	 * @param timeMillis a time in milliseconds since the epoch; an earlier one
	 *        bounds every id
	 * @return a 16-byte id, its time {@code timeMillis} and the rest zero
	 */
	public static Blob lowestIDAt(long timeMillis) {
		byte[] bs = new byte[ID_LENGTH];
		long time = Math.max(0, timeMillis);
		for (int i = ID_TIME_BYTES - 1; i >= 0; i--) {
			bs[i] = (byte) time;
			time >>>= 8;
		}
		return Blob.wrap(bs);
	}

	/**
	 * The time in milliseconds at the start of a job id a Covia venue gave
	 * ({@code venue/docs/JOBS.md}, Job ids): the venue's clock when it created
	 * the job, or a little later after a step back of its clock or a burst of
	 * its sequence in one millisecond.
	 *
	 * @param id a job id from a Covia venue
	 * @return its time in milliseconds since the epoch
	 * @throws IllegalArgumentException if {@code id} is not 16 bytes
	 */
	public static long idTime(Blob id) {
		if (id.count() != ID_LENGTH) throw new IllegalArgumentException(NOT_A_VENUE_JOB_ID.formatted(id));
		long time = 0;
		for (int i = 0; i < ID_TIME_BYTES; i++) time = (time << 8) | (id.byteAt(i) & 0xFF);
		return time;
	}

	public static Job create(AMap<AString, ACell> status) {
		return new Job(status);
	}

	/**
	 * Gets the remote ID of the Job. Valid for the venue which is executing it.
	 * On a Covia venue a 16-byte Blob that starts with the time the venue
	 * created the job ({@link #idTime}).
	 * @return Job ID as Blob
	 */
	public Blob getID() {
		ACell id = RT.get(getData(), Fields.ID);
		if (id == null) return null;
		return parseID(id);
	}

	/**
	 * Checks if this job is finished (COMPLETE, FAILED, CANCELLED or REJECTED)
	 * @return true if finished
	 */
	public boolean isFinished() {
		return isFinished(getData());
	}

	/**
	 * Checks if this job is COMPLETE, i.e. has a valid result
	 * @return true if complete
	 */
	public boolean isComplete() {
		return Status.COMPLETE.equals(RT.ensureString(getData().get(Fields.STATUS)));
	}

	/**
	 * Checks if this job is paused (PAUSED, INPUT_REQUIRED, or AUTH_REQUIRED)
	 * @return true if paused
	 */
	public boolean isPaused() {
		AString status = getStatus();
		return Status.PAUSED.equals(status)
			|| Status.INPUT_REQUIRED.equals(status)
			|| Status.AUTH_REQUIRED.equals(status);
	}

	/**
	 * True when this Job is STARTED and its work can be suspended and resumed
	 * later ({@link #supportsPause}). Venue shutdown pauses pausable Jobs rather
	 * than cancelling them.
	 *
	 * @return true if {@link #pause()} would be accepted
	 */
	public boolean isPausable() {
		return supportsPause() && Status.STARTED.equals(getStatus());
	}

	/**
	 * Replaces the job data atomically. No effect if job is already finished.
	 * It replaces the whole record, so a change made since {@code newData} was
	 * read is lost: to change part of the record, use {@link #update}.
	 *
	 * <p>The pure {@link #processUpdate} runs inside the atomic backing-record
	 * update. Hooks and future completion run only if the update took effect.</p>
	 *
	 * @param newData New job status data
	 */
	public void updateData(AMap<AString, ACell> newData) {
		commitUpdate(ignored -> newData);
	}

	/**
	 * Applies an update with a CAS loop and runs side effects only for the
	 * transition that actually commits. The updater may be retried when another
	 * thread wins the race, so it must be side-effect free.
	 */
	private boolean commitUpdate(UnaryOperator<AMap<AString, ACell>> updater) {
		return commitUpdate(updater, null, null);
	}

	/** Atomic backing-record mutation. Venue handles override this to use their
	 * lattice component. Null rejects the mutation; callbacks may be retried. */
	protected State updateState(UnaryOperator<AMap<AString, ACell>> updater, Throwable failure) {
		while (true) {
			State before = state.get();
			AMap<AString, ACell> next = updater.apply(before.data());
			if (next == null) return null;
			State after = new State(currentState(next), failure);
			if (state.compareAndSet(before, after)) return after;
		}
	}

	/** Once backing storage is erased, an outstanding handle may finish locally.
	 * This detached record is never written back into the deleted namespace. */
	protected final void detachRecord(AMap<AString, ACell> lastKnown) {
		State terminal = terminalOutcome.get();
		state.compareAndSet(null, terminal != null ? terminal : new State(currentState(lastKnown), null));
	}

	protected final boolean hasLocalRecord() { return state.get() != null; }

	private boolean commitUpdate(UnaryOperator<AMap<AString, ACell>> updater,
			Throwable failure, Runnable continuation) {
		State committed = updateState(current -> {
			if (isFinished(current)) return null;
			AMap<AString, ACell> next = updater.apply(current);
			if (next == null) return null;
			next = processUpdate(next);
			if (next == null) return null;
			return next;
		}, failure);
		return publishUpdate(committed, continuation);
	}

	/** Publish lifecycle effects after the primary record transaction commits. */
	protected final boolean publishUpdate(State committed, Runnable continuation) {
		if (committed == null) return false;
		AMap<AString, ACell> next = committed.data();
		if (isFinished(next) && !terminalOutcome.compareAndSet(null, committed)) return false;
		// Effects belong after the primary record commits. Always release resources
		// and settle waiters even when a notification or execution hook throws.
		try {
			onUpdate(next);
		} finally {
			try {
				notifyListeners();
			} finally {
				try {
					if (Status.CANCELLED.equals(next.get(Fields.STATUS))) {
						cancelled = true;
						onCancelled();
					}
					if (continuation != null) continuation.run();
				} finally {
					if (isFinished(next)) {
						try { onFinish(next); }
						finally { completeResultFuture(); }
					}
				}
			}
		}
		return true;
	}

	/**
	 * Subscribe a listener that will be notified on every successful state
	 * update to this Job. The listener runs on the thread that called
	 * {@link #updateData}; it must not block or throw.
	 *
	 * @return the supplied listener, for chaining
	 */
	public Consumer<Job> subscribe(Consumer<Job> listener) {
		listeners.add(listener);
		return listener;
	}

	/**
	 * Remove a previously-registered listener. Identity-based; you must pass
	 * the same object that was passed to {@link #subscribe}.
	 *
	 * @return true if the listener was removed
	 */
	public boolean unsubscribe(Consumer<Job> listener) {
		return listeners.remove(listener);
	}

	protected final void notifyListeners() {
		for (Consumer<Job> l : listeners) {
			try {
				l.accept(this);
			} catch (Throwable t) {
				// Don't let a misbehaving listener poison updateData; there's
				// no sensible recovery beyond isolating the failure.
			}
		}
	}

	/**
	 * Completes the result future based on job status.
	 * Idempotent: CompletableFuture.complete() returns false on second call.
	 */
	private void completeResultFuture() {
		CompletableFuture<ACell> f = resultFuture.get();
		if (f == null) return;
		State terminal = terminalOutcome.get();
		if (terminal == null) return;
		if (Status.COMPLETE.equals(terminal.data().get(Fields.STATUS))) {
			f.complete(terminal.data().get(Fields.OUTPUT));
		} else if (preserveFailureCause && terminal.failureCause() != null) {
			f.completeExceptionally(terminal.failureCause());
		} else {
			f.completeExceptionally(new JobFailedException(this));
		}
	}

	/** Controls whether {@link #future()} exposes an original in-process failure
	 * cause. Durable invoke callers retain the stable JobFailedException contract. */
	public void setPreserveFailureCause(boolean preserve) {
		this.preserveFailureCause = preserve;
	}

	/**
	 * Reports that client-side polling stopped tracking this Job before it
	 * reached a terminal state — typically a polling timeout or transport
	 * failure. <b>Does not change the Job's status</b>: the remote work is
	 * not known to have failed; we just lost visibility. Awaiters of
	 * {@link #future()} / {@link #awaitResult()} receive a
	 * {@link JobPollingFailedException} carrying the cause and last-known
	 * status, so they can re-acquire authoritative state via
	 * {@code client.getJobStatus(id)} if they care.
	 *
	 * <p>Idempotent: subsequent calls have no effect (CompletableFuture
	 * completion is one-shot).</p>
	 *
	 * @param cause the underlying polling failure (must not be null)
	 */
	public void pollingFailed(Throwable cause) {
		// Retain the failure whether or not anyone has asked for the future yet:
		// once polling has stopped there is no worker left to complete a future
		// created later, so a late waiter would otherwise hang (#513). First
		// failure wins; the authoritative record is never touched.
		observationFailure.compareAndSet(null, pollingStopped(cause));
		CompletableFuture<ACell> f = resultFuture.get();
		if (f != null) settleObservationFailure(f);
	}

	/** Completes {@code f} with the retained observation failure, if any. */
	private void settleObservationFailure(CompletableFuture<ACell> f) {
		JobPollingFailedException failure = observationFailure.get();
		if (failure != null) f.completeExceptionally(failure);
	}

	/**
	 * Hook called while preparing an atomic data update. Subclasses may override
	 * to add derived fields such as timestamps. This hook must be side-effect
	 * free because it may be retried after a concurrent CAS failure. External
	 * effects belong in {@link #onUpdate(AMap)}, which runs only after commit.
	 *
	 * @param newData new status data of the Job
	 * @return updated version of the data, or null to cancel the update
	 */
	public AMap<AString, ACell> processUpdate(AMap<AString, ACell> newData) {
		return newData;
	}

	/**
	 * Hook called after data is updated. Subclasses may override.
	 * @param newData new status data of the Job
	 */
	public void onUpdate(AMap<AString, ACell> newData) {
	}

	/**
	 * Hook called after job reaches a terminal state. Subclasses may override.
	 * @param finalData final status data of the Job
	 */
	public void onFinish(AMap<AString, ACell> finalData) {
	}

	// ==================== Progress ====================

	/**
	 * Publishes what the work in flight is doing now: {@code message}, one line
	 * a person can read, and optional {@code data} — structured detail for a
	 * consumer that knows the operation. The record is
	 * {@code {message, data?}} under {@link Fields#PROGRESS}.
	 *
	 * <p>Progress is part of the Job's record, as current state: each record
	 * replaces the last in place and reaches listeners and observers.
	 * The last progress stays in the
	 * finished record. A null {@code message} clears it. No effect on a
	 * finished Job.</p>
	 *
	 * @return true if the Job's progress changed
	 */
	public boolean progress(String message, ACell data) {
		return setProgress((message == null) ? null : progressRecord(message, data));
	}

	/** The progress record {@code {message, data?}}, with no data entry when there is none. */
	public static AMap<AString, ACell> progressRecord(String message, ACell data) {
		AMap<AString, ACell> record = Maps.of(Fields.MESSAGE, Strings.create(message));
		return (data != null) ? record.assoc(Fields.DATA, data) : record;
	}

	/**
	 * Sets this Job's progress to {@code progress} as it stands — for mirroring
	 * another Job's, whatever its producer wrote. Null clears it. Otherwise as
	 * {@link #progress(String, ACell)}.
	 *
	 * @return true if the Job's progress changed
	 */
	public boolean setProgress(ACell progress) {
		State committed = updateState(current -> {
			if (current == null || isFinished(current)) return null;
			if (java.util.Objects.equals(current.get(Fields.PROGRESS), progress)) return null;
			return processUpdate((progress == null)
				? current.dissoc(Fields.PROGRESS) : current.assoc(Fields.PROGRESS, progress));
		}, null);
		if (committed == null) return false;
		try { onProgress(committed.data()); }
		finally { notifyListeners(); }
		return true;
	}

	/**
	 * Hook called after this Job's progress changed in its record: subclasses
	 * notify observers here.
	 * @param newData the Job's data with its new progress
	 */
	protected void onProgress(AMap<AString, ACell> newData) {
	}

	/**
	 * The line a person can read from a progress value, however its producer
	 * wrote it: a record's {@code message}; a bare string as it is; else null.
	 */
	public static String progressMessage(ACell progress) {
		if (progress instanceof AString s) return s.toString();
		AString message = RT.ensureString(RT.getIn(progress, Fields.MESSAGE));
		return (message != null) ? message.toString() : null;
	}

	/**
	 * A progress value's structured detail: a record's {@code data}; a map
	 * written without a {@code message} entire, since all of it is detail;
	 * else null.
	 */
	public static ACell progressData(ACell progress) {
		if (!(progress instanceof AMap<?, ?> map)) return null;
		ACell data = RT.getIn(progress, Fields.DATA);
		if (data != null) return data;
		return (RT.getIn(progress, Fields.MESSAGE) == null && map.count() > 0) ? progress : null;
	}

	/**
	 * Sets the future for the Job result. Can only be done once.
	 * @param future future to set
	 */
	public void setFuture(CompletableFuture<ACell> future) {
		if (!resultFuture.compareAndSet(null, future)) {
			throw new IllegalStateException("Result future already set");
		}
		if (terminalOutcome.get() != null) {
			completeResultFuture();
		} else {
			settleObservationFailure(future);
		}
	}

	public AString getStatus() {
		return RT.ensureString(RT.get(getData(), Fields.STATUS));
	}

	/**
	 * Gets the full Job data
	 * @return Job data as a JSON-compatible Map
	 */
	public AMap<AString, ACell> getData() {
		return state.get().data();
	}

	/**
	 * Gets the output of this Job, assuming it is COMPLETE
	 * @return Job output
	 * @throws IllegalStateException if job has not finished
	 * @throws JobFailedException if job finished but is not COMPLETE
	 */
	public ACell getOutput() {
		if (!isFinished()) throw new IllegalStateException("Job has no output, status is " + getStatus());
		if (!isComplete()) throw new JobFailedException(this);
		State outcome = terminalOutcome.get();
		// The primary row can become terminal just before the updating thread
		// publishes its original in-process result. Never substitute a redacted row.
		return outcome != null ? outcome.data().get(Fields.OUTPUT) : awaitResult();
	}

	/**
	 * Gets the error message of this Job, if it has FAILED or REJECTED
	 * @return Error message as a string, or null if no message or job is not failed/rejected
	 */
	public String getErrorMessage() {
		AString status = getStatus();
		if (status != Status.FAILED && status != Status.REJECTED) return null;
		ACell errorField = RT.get(getData(), Fields.ERROR);
		return errorField != null ? errorField.toString() : null;
	}

	/**
	 * Optional adapter-specific code for a failed or rejected job. Codes are
	 * defined by their producer, not a universal Job taxonomy. Callers must
	 * handle absent and unfamiliar codes as unclassified failures.
	 * @return The producer's code, or null when none is supplied
	 */
	public String getErrorCode() {
		AMap<AString, ACell> data = getData();
		ACell status = data.get(Fields.STATUS);
		if (!Status.FAILED.equals(status) && !Status.REJECTED.equals(status)) return null;
		AString code = RT.ensureString(data.get(Fields.ERROR_CODE));
		return code == null ? null : code.toString();
	}

	/**
	 * The structured facts recorded beside this job's outcome, such as those
	 * that go with its {@linkplain #getErrorCode code}, which their producer
	 * defines.
	 * @return The facts, or null when there are none
	 */
	public AMap<AString, ACell> getInfo() {
		return RT.ensureMap(getData().get(Fields.INFO));
	}

	/** What a record says of why its work did not complete, each of them optional. */
	private static final AString[] FAILURE_FIELDS = { Fields.ERROR, Fields.ERROR_CODE, Fields.INFO };

	/**
	 * {@code record} with the {@code error}, {@code errorCode} and {@code info}
	 * of {@code source}, for a record that takes another's outcome. A field the
	 * source does not have is absent from the result.
	 */
	public static AMap<AString, ACell> withFailure(AMap<AString, ACell> record, AMap<AString, ACell> source) {
		for (AString field : FAILURE_FIELDS) {
			ACell value = source.get(field);
			record = (value == null) ? record.dissoc(field) : record.assoc(field, value);
		}
		return record;
	}

	/**
	 * The principal that made this job's call, as a client is handed the job's
	 * record ({@link Attribution#inFull}): a user or one of a user's agents.
	 * @return the caller's DID, or null when the record names none
	 */
	public AString getCaller() {
		return RT.ensureString(getData().get(Fields.CALLER));
	}

	/**
	 * Cancel this Job. No effect if already finished.
	 *
	 * <p>Once the cancellation commits, {@link #onCancelled()} runs, once, so
	 * a venue's handle can stop the Job's work. A plain handle has none to
	 * stop: cancellation only flips its status.</p>
	 */
	public void cancel() {
		cancel(null);
	}

	/**
	 * Cancel this Job with a reason. No effect if already finished.
	 *
	 * <p>A cancellation with a reason looks like any other non-completion:
	 * the status is {@code CANCELLED} and {@code error} is the reason, so
	 * every reader that explains why a job did not complete — status reads,
	 * timelines, an agent waiting on the job — shows it. Without a reason the
	 * error names the job, as before.</p>
	 *
	 * @param reason why the job was cancelled, or null
	 */
	public void cancel(String reason) {
		if (isFinished()) return;
		String message = cancellationMessage(reason);
		update(job -> {
			job = job.assoc(Fields.STATUS, Status.CANCELLED);
			job = job.assoc(Fields.ERROR, Strings.create(message));
			return job;
		});
	}

	/** The error a cancellation records: its reason, or that the Job was cancelled. */
	protected final String cancellationMessage(String reason) {
		return (reason != null && !reason.isBlank())
			? reason.strip()
			: CANCELLED + (getID() == null ? "" : ": " + getID());
	}

	/**
	 * Runs once, after this Job's cancellation commits and before it finishes
	 * ({@link #onFinish}), so a subclass can stop the Job's work. Listeners have
	 * been told of the cancellation by then. The base does nothing.
	 */
	protected void onCancelled() {
		// A plain handle has no work of its own to stop
	}

	/**
	 * Record best-effort backend cancellation evidence after local cancellation.
	 * Only this diagnostic field can change; the terminal result stays fixed and
	 * neither cancellation nor terminal cleanup is run again.
	 * @param details adapter cancellation evidence, without credentials
	 */
	public void recordCancellation(AMap<AString, ACell> details) {
		java.util.Objects.requireNonNull(details);
		State committed = updateState(current -> {
			if (!Status.CANCELLED.equals(current.get(Fields.STATUS))) return null;
			if (details.equals(current.get(Fields.CANCELLATION))) return null;
			return processUpdate(current.assoc(Fields.CANCELLATION, details));
		}, null);
		if (committed == null) return;
		try { onUpdate(committed.data()); }
		finally { notifyListeners(); }
	}

	/**
	 * Whether this Job's work can actually be suspended. Without it the Job
	 * refuses to pause: a status flip while work continues is not a pause.
	 */
	protected boolean supportsPause() { return false; }

	/**
	 * Suspends this Job's work, once its pause has committed. Runs once for each
	 * pause; a throw fails the Job.
	 */
	protected void onPaused() {}

	/**
	 * Whether this Job's paused work can be restarted through {@link #resume()}.
	 * Without it {@link #resume()} is refused.
	 */
	protected boolean supportsResume() { return false; }

	/**
	 * Restarts this Job's suspended work, once its resume has committed. It sees
	 * STARTED and may complete or suspend the Job again at once. Runs once for
	 * each resume; a throw fails the Job.
	 */
	protected void onResumed() {}

	/**
	 * Pause this Job. Commits STARTED &rarr; PAUSED, then suspends its work
	 * ({@link #onPaused}). Failing to suspend it fails the Job.
	 * @throws InvalidStateException if the job is finished or not STARTED
	 * @throws UnsupportedException if its operation cannot suspend its work
	 */
	public void pause() {
		boolean changed = commitUpdate(job -> {
			if (!Status.STARTED.equals(job.get(Fields.STATUS))) {
				throw new InvalidStateException("Cannot pause job: expected STARTED");
			}
			if (!supportsPause()) throw new UnsupportedException(
				"Cannot pause job: its operation does not support pausing; cancel it if appropriate");
			return job.assoc(Fields.STATUS, Status.PAUSED);
		}, null, () -> runContinuation(this::onPaused));
		if (!changed) throw new InvalidStateException("Cannot pause job: status is terminal (" + getStatus() + ")");
	}

	/**
	 * Atomically resumes a paused Job, then restarts its work ({@link #onResumed}).
	 * A Job waiting for input or authorisation is carried on by a message, not
	 * by resuming it (COG-8).
	 * @throws InvalidStateException if the job is not PAUSED
	 * @throws UnsupportedException if its operation cannot restart its work this way
	 */
	public void resume() {
		boolean changed = commitUpdate(job -> {
			if (!Status.PAUSED.equals(job.get(Fields.STATUS))) {
				throw new InvalidStateException("Cannot resume job: expected PAUSED");
			}
			if (!supportsResume()) throw new UnsupportedException(
				"Cannot resume job: its operation does not provide a resume action");
			return job.assoc(Fields.STATUS, Status.STARTED);
		}, null, () -> runContinuation(this::onResumed));
		if (!changed) throw new InvalidStateException("Cannot resume job: status is terminal (" + getStatus() + ")");
	}

	/**
	 * Claims a pending Job and triggers execution only for the winning transition.
	 * A continuation that throws fails the Job with what it {@linkplain #report reports},
	 * and that report is thrown to the caller.
	 * @param continuation action that schedules or starts the operation
	 * @return true if STARTED committed, false if the Job was no longer pending
	 */
	public boolean start(Runnable continuation) {
		java.util.Objects.requireNonNull(continuation);
		return commitUpdate(job -> Status.PENDING.equals(job.get(Fields.STATUS))
			? job.assoc(Fields.STATUS, Status.STARTED) : null,
			null, () -> runContinuation(continuation));
	}

	private void runContinuation(Runnable continuation) {
		// A listener may have cancelled the Job after commit but before dispatch.
		if (isFinished()) return;
		try {
			continuation.run();
		} catch (RuntimeException | Error error) {
			// Reported once here; the caller that started the work receives the report
			CoviaException reported = report(error);
			try { fail(reported); }
			catch (RuntimeException | Error recording) {
				if (recording != reported) reported.addSuppressed(recording);
			}
			throw reported;
		}
	}

	public void setStatus(AString newStatus) {
		if (isFinished()) throw new IllegalStateException("Job already finished");
		update(job -> job.assoc(Fields.STATUS, newStatus));
	}

	public void completeWith(ACell result) {
		completeWith(result, java.util.function.UnaryOperator.identity());
	}

	/** Publish completion and supporting state in one transition. The decorator
	 * must be pure: it can run more than once if another update wins the CAS. */
	public void completeWith(ACell result, java.util.function.UnaryOperator<AMap<AString, ACell>> decorate) {
		update(job -> decorate.apply(job)
			.assoc(Fields.STATUS, Status.COMPLETE)
			.assoc(Fields.OUTPUT, result));
	}

	/**
	 * Waits for the job to complete and returns the result. Blocks indefinitely.
	 * @param <T> Expected type of ACell result, for convenience
	 * @return Result of job
	 * @throws JobFailedException if job failed
	 */
	@SuppressWarnings("unchecked")
	public <T extends ACell> T awaitResult() {
		try {
			return (T) future().join();
		} catch (CompletionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof JobFailedException) {
				throw (JobFailedException) cause;
			}
			if (cause instanceof RuntimeException re) throw re;
			if (cause instanceof Error error) throw error;
			throw pollingStopped(cause);
		}
	}

	/**
	 * Waits for the job to complete and returns the result, with a caller-side
	 * timeout. A wait timeout is purely a client concern: it never mutates the
	 * job, which continues (or keeps waiting) unaffected — re-attach later by
	 * job ID.
	 * @param <T> Expected type of ACell result, for convenience
	 * @param timeoutMillis Maximum time to wait in milliseconds
	 * @return Result of job
	 * @throws JobFailedException if the job itself failed
	 * @throws covia.exception.JobPollingFailedException if the wait timed out
	 *         or was interrupted (carries the last-known status; the job is
	 *         NOT affected)
	 */
	@SuppressWarnings("unchecked")
	public <T extends ACell> T awaitResult(long timeoutMillis) {
		try {
			return (T) future().get(timeoutMillis, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			throw pollingStopped(e);
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof JobFailedException) {
				throw (JobFailedException) cause;
			}
			if (cause instanceof RuntimeException re) throw re;
			if (cause instanceof Error error) throw error;
			throw pollingStopped(cause);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw pollingStopped(e);
		}
	}

	private JobPollingFailedException pollingStopped(Throwable cause) {
		AString status = getStatus();
		String lastKnown = (status != null) ? status.toString() : "UNKNOWN";
		return new JobPollingFailedException(getID(), lastKnown, cause);
	}

	/**
	 * Gets the lazy future for the Job result.
	 * Creates the future on first call. If the Job is already finished,
	 * the future will be immediately completed (or completed exceptionally).
	 *
	 * @return CompletableFuture that completes with the job output on success,
	 *         or completes exceptionally with JobFailedException on failure
	 */
	public CompletableFuture<ACell> future() {
		CompletableFuture<ACell> f = resultFuture.get();
		if (f != null) return f;
		CompletableFuture<ACell> newFuture = new CompletableFuture<>();
		if (resultFuture.compareAndSet(null, newFuture)) {
			if (terminalOutcome.get() != null) completeResultFuture();
			else settleObservationFailure(newFuture);
			return newFuture;
		}
		return resultFuture.get(); // another thread won the race
	}

	/**
	 * Causes the job to fail, if it is not already finished.
	 * @param message Error message
	 */
	public void fail(String message) {
		fail(null, message);
	}

	/**
	 * Fails with an optional adapter-specific code, committed with the message.
	 * Producers should namespace codes (for example {@code agent:unknown-session})
	 * and document their meaning. No code is inferred from error wording.
	 * @param code Optional producer-defined code; null leaves the field absent
	 * @param message Human-readable explanation
	 */
	public void fail(String code, String message) {
		fail(code, message, null);
	}

	/**
	 * Fails with an optional code and structured facts, committed with the message.
	 * @param code Optional producer-defined code; null leaves the field absent
	 * @param message Human-readable explanation, complete without the other two
	 * @param info Optional structured facts, which their producer defines; null leaves the field absent
	 */
	public void fail(String code, String message, AMap<AString, ACell> info) {
		if (isFinished()) return;
		update(job -> failed(job, code, message, info));
	}

	/** Job data as a failure leaves it: the status, the reason, and the code and info when there are any. */
	protected static AMap<AString, ACell> failed(AMap<AString, ACell> job, String code, String message,
			AMap<AString, ACell> info) {
		job = job.assoc(Fields.STATUS, Status.FAILED).assoc(Fields.ERROR, Strings.create(message));
		job = (code == null) ? job.dissoc(Fields.ERROR_CODE) : job.assoc(Fields.ERROR_CODE, Strings.create(code));
		return (info == null) ? job.dissoc(Fields.INFO) : job.assoc(Fields.INFO, info);
	}

	/** Fail this Job with what it {@linkplain #report reports} of {@code cause},
	 * retained, not persisted, for result-oriented in-process callers. The Job
	 * records the code and info the exception's type defines, if any
	 * ({@link CoviaException#failureCode}). */
	public void fail(Throwable cause) {
		fail(cause, UnaryOperator.identity());
	}

	/** Fail with supporting state in the same transition; the decorator must be pure. */
	protected void fail(Throwable cause, UnaryOperator<AMap<AString, ACell>> decorate) {
		CoviaException reported = (cause == null) ? null : report(cause);
		String detail = (reported == null) ? "Operation failed" : reported.getMessage();
		String code = (reported == null) ? null : reported.failureCode();
		AMap<AString, ACell> info = (reported == null) ? null : reported.failureInfo();
		commitUpdate(job -> failed(decorate.apply(job), code, detail, info), reported, null);
	}

	/** The error a cancellation with no reason records; the job's id follows when it has one. */
	public static final String CANCELLED = "Job cancelled";

	/** What failed, when a Job reports a fault in its work: its operation as the caller referred to it follows. */
	public static final String OPERATION = "Operation %s";

	/** What failed, when a Job reports a fault and does not name its operation. */
	public static final String UNNAMED_OPERATION = "Operation";

	/** Whose code it was, when a Job does not name its adapter. */
	public static final String UNNAMED_ADAPTER = "its adapter";

	/**
	 * What this Job reports of a failure in its work: a Covia exception with
	 * its reason as it is, and anything else as a fault of its operation in
	 * the adapter that runs it ({@link FaultException#within}), logged once.
	 */
	public CoviaException report(Throwable failure) {
		AMap<AString, ACell> data = getData();
		AString op = RT.ensureString(data.get(Fields.OP));
		AString adapter = RT.ensureString(data.get(Fields.ADAPTER));
		return FaultException.within(
			(op == null) ? UNNAMED_OPERATION : OPERATION.formatted(op),
			(adapter == null) ? UNNAMED_ADAPTER : FaultException.ADAPTER.formatted(adapter),
			failure);
	}

	/**
	 * Updates the job data atomically using the given update function.
	 * @param updater Function to apply to current data
	 */
	public void update(UnaryOperator<AMap<AString, ACell>> updater) {
		commitUpdate(updater);
	}

	/**
	 * Create a job with a specific failure message
	 * @param message Failure message
	 * @return Failed Job
	 */
	public static Job failure(String message) {
		return Job.create(Maps.of(
			Fields.STATUS, Status.FAILED,
			Fields.ERROR, Strings.create(message)
		));
	}

	/**
	 * Create a job with a specific rejection message
	 * @param message Rejection message
	 * @return Rejected Job
	 */
	public static Job rejected(String message) {
		return Job.create(Maps.of(
			Fields.STATUS, Status.REJECTED,
			Fields.ERROR, Strings.create(message)
		));
	}

	/**
	 * Create a job with PAUSED status
	 * @param message Optional message explaining why the job was paused
	 * @return Paused Job
	 */
	public static Job paused(String message) {
		AMap<AString, ACell> jobData = Maps.of(Fields.STATUS, Status.PAUSED);
		if (message != null && !message.isEmpty()) {
			jobData = jobData.assoc(Fields.MESSAGE, Strings.create(message));
		}
		return Job.create(jobData);
	}
}
