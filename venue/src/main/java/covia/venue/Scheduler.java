package covia.venue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.NotFoundException;
import covia.exception.ShuttingDownException;
import covia.grid.Asset;
import covia.grid.Job;
import covia.grid.Principals;
import covia.venue.Schedule.Entry;
import static covia.venue.Schedule.*;

/**
 * Per-venue scheduler for deferred grid-operation invocations. Fires any grid
 * operation at a time on the venue's clock, once or on a fixed interval; an
 * agent wake is one consumer (a scheduled {@code agent:trigger}). Design in
 * {@code venue/docs/GRID_SCHEDULER.md}.
 *
 * <p>Authoritative state lives on the lattice in the per-venue {@code :schedule}
 * record, whose {@code events} field is an {@link Index} keyed by
 * {@code wakeTime||id}, so its head is always the next event due. The record
 * retains its stable {@code {updated, events, ...}} shape so scheduler metadata
 * can grow without another storage migration. Deletions are durable because
 * the venue value merges whole-value by its own timestamp. Nothing here keeps
 * time: the application's update fires what is due ({@link #update}), and the
 * scheduler tells the application when its next event is due
 * ({@link #nextUpdateTime}). See {@code venue/docs/GRID_SCHEDULER.md §8}.</p>
 *
 * <p><b>Concurrency.</b> One lock covers every index mutation (schedule,
 * cancel, trigger, claims by an update, agent wakes, user and caller
 * cancellation). Because removals happen only under it, a claim is simply
 * "read the entry, then remove it" — no claim flag. Once a change commits, the
 * application hears when the venue's next event is due. A claimed event's
 * operation is invoked on a fresh virtual thread, off the lock, so its I/O
 * never stalls the schedule.</p>
 *
 * <p><b>Updates.</b> An update at time {@code t} starts every event due by
 * {@code t} in index order (time, then ID), at most
 * {@code scheduler.maxConcurrency} at once. The rest wait in the schedule,
 * cancellable, until a place frees, which happens when the operation's
 * invocation returns, not when its Job finishes. Overlapping updates make one
 * drain whose time is the latest asked for; claims use that time, never the
 * clock's current value, so a stepped run repeats. Only a started scheduler
 * takes part.</p>
 *
 * <p><b>Recurrence.</b> An event carrying a {@code repeat} spec is not removed
 * when it fires: it is re-inserted at its next due slot under the same
 * {@code id}, so the handle a caller holds keeps resolving (by id when the
 * exact key has moved on). Missed slots are skipped, never replayed.</p>
 *
 * <p><b>Tracking.</b> The scheduler records schedules; Jobs record executions.
 * A fire is a transient Job by default (§7); a <i>tracked</i> fire is a durable
 * Job in the owner's history, and the only thing the scheduler keeps of it is
 * its ID ({@code lastJob} on a recurring record). No outcome, status or error
 * is ever stored here — that is what the Job is for. The Job is
 * {@link JobManager#prepareTracked prepared} under the lock, then recorded
 * (PENDING) in the venue transaction that claims the event, which for
 * recurrence also records its ID; only then does the adapter start, off the
 * lock.</p>
 *
 * <p><b>No escalation.</b> An event records its caller, whose account it
 * belongs to, and the state of the scheduling request's frame
 * ({@link Engine#stateOf}). A fire runs as that caller would invoke the
 * operation now ({@link Engine#contextOf}), presenting the kept proofs again
 * and narrowed as the request was, via {@link JobManager#invokeInternal} /
 * {@link JobManager#prepareTracked} (§5 of the design), which enforce that scope
 * on dispatch. The scheduler never invents or keeps authority.</p>
 */
public class Scheduler {

	private static final Logger log = LoggerFactory.getLogger(Scheduler.class);

	/** The scheduler adapter's name, which a fire's route step names. */
	public static final String NAME = "scheduler";
	private static final AString SCHEDULER = convex.core.data.Strings.intern(NAME);

	public static final long MIN_REPEAT_MS = Schedule.MIN_REPEAT_MS;
	public static final int MAX_DESCRIPTION_CHARS = Schedule.MAX_DESCRIPTION_CHARS;
	public static final String DESCRIPTION_NOT_STRING = Schedule.DESCRIPTION_NOT_STRING;
	public static final String DESCRIPTION_TOO_LONG = Schedule.DESCRIPTION_TOO_LONG;
	/** Refusal for a request whose authority does not cover an ability on an event: the ability and the event's resource. */
	public static final String EVENT_ACCESS_DENIED = "Not authorised for %s on scheduled event %s";
	/**
	 * Refusal to schedule for a principal acting in another account than its DID
	 * names, such as an agent-shaped DID a bearer authenticates as, which is its
	 * own namespace: an event belongs to its caller's account, read from the DID.
	 */
	public static final String NOT_ITS_ACCOUNT = "%s acts in %s, not the account its DID names, so it cannot schedule";
	/** Why an event did not fire: the agent that scheduled it has been deleted, so it was dropped. */
	public static final String AGENT_GONE = "%s no longer exists, so its scheduled event was dropped";
	/** Why an event did not fire: it was cancelled or changed while its fire was being prepared. */
	public static final String EVENT_CHANGED = "The scheduled event was cancelled or changed before it could fire";
	/** Logged when looking for more due events failed after one had started: they stay scheduled. */
	public static final String DRAIN_FAILED = "Starting the scheduled events that are due failed; trying again shortly";
	/** How long after a failure the scheduler asks for another update, so what is due is not left waiting for a new event. */
	static final long RETRY_MS = 1000;
	/** Refusal for work reaching a scheduler the venue has shut down. */
	public static final String SHUT_DOWN = "Scheduler is shut down";

	private final Engine engine;
	private final ReentrantLock lock = new ReentrantLock();

	private volatile boolean shutdown = false;
	/** Schedule writes during assembly take part in no update until start. */
	private boolean started = false;
	/** Events claimed whose operation's invocation has not yet returned. */
	private int starting = 0;
	/** After a failure, when to look for due events again; else {@link Long#MIN_VALUE}. */
	private long retryAt = Long.MIN_VALUE;
	/** The event the store failed while it was being claimed, and how often in a row. */
	private Blob failing;
	private int failures = 0;
	/** The times of those events, counted, so an update knows what it still waits for. */
	private final TreeMap<Long, Integer> inFlight = new TreeMap<>();
	/** Updates waiting for every event due by their time to start. Concurrent so shutdown needs no lock. */
	private final Queue<Waiter> waiters = new ConcurrentLinkedQueue<>();

	/** An update waiting for its events to start, and their Jobs so far, guarded by the lock. */
	private record Waiter(long time, List<Job> jobs, CompletableFuture<List<Job>> done) {}

	/**
	 * A claimed fire: the event record as fired, and either its Job, recorded
	 * with the claim and accepted, to start, or the error that prevented
	 * preparing or recording it. The event's own state has already been
	 * committed.
	 */
	private record Claimed(AMap<AString, ACell> rec, JobManager.Prepared job, RuntimeException error) {}

	public Scheduler(Engine engine) {
		this.engine = engine;
	}

	// ---------------------------------------------------------------- public API

	/** Commit wake intent and the event together, then report the next due time. */
	public void setThreadWakeTime(AString owner, Agent agent,
			Agent.ThreadKind kind, Blob threadId, long wakeTime) {
		User user = engine.getVenueState().users().user(owner);
		if (user == null) throw new AuthException(Users.ACCOUNT_DELETED);
		ACell generation = RT.getIn(user.get(), Users.GENERATION);
		// Validate the retained agent after reading the generation. A run loop
		// from an erased account must not schedule work for its replacement.
		if (!agent.exists()) return;
		locked(() -> {
			engine.getVenueState().setAgentThreadWakeTime(owner, agent.getAgentId(), kind, threadId, wakeTime, generation);
			return null;
		});
	}

	/** Delete the session, reporting the new due time only after its wake has been reconciled. */
	public boolean deleteSession(User owner, AString agentId, Blob sid) {
		ACell generation = RT.getIn(owner.get(), Users.GENERATION);
		return locked(() -> engine.getVenueState().deleteSession(owner.getDID(), agentId, sid, generation));
	}

	/** Rebuild an agent's persisted wake, reporting the next due time after the local commit. */
	public boolean rescheduleAgentWake(AString owner, AString agentId) {
		return locked(() -> engine.getVenueState().rescheduleAgentWake(owner, agentId));
	}

	/**
	 * Schedule a one-shot {@code opRef(input)} to fire at absolute {@code wakeTime}
	 * millis, as the caller would invoke it then, presenting again the proofs
	 * {@code ctx} carries, tracked per the venue default. Returns the event
	 * handle (its index key).
	 */
	public Blob schedule(AString opRef, ACell input, RequestContext ctx, long wakeTime) {
		return schedule(opRef, input, ctx, wakeTime, null, null);
	}

	/**
	 * Schedule {@code opRef(input)} to fire at absolute {@code wakeTime} millis,
	 * as the caller would invoke it then, presenting again the proofs {@code ctx}
	 * carries. Returns the event handle (its index key).
	 *
	 * @param repeat recurrence spec (validated by {@link #validateRepeat}), or
	 *        null for a one-shot event
	 * @param track the caller's explicit tracking choice — true for a durable
	 *        Job per fire, false for transient — or null to take the venue
	 *        default at fire time. An operator-level force overrides both.
	 */
	public Blob schedule(AString opRef, ACell input, RequestContext ctx, long wakeTime,
			AMap<AString, ACell> repeat, Boolean track) {
		return schedule(opRef, input, ctx, wakeTime, repeat, track, null);
	}

	/**
	 * As {@link #schedule(AString, ACell, RequestContext, long, AMap, Boolean)},
	 * with a caller-written {@code description} (validated by
	 * {@link #validateDescription}) saying what the event is for, or null for
	 * none. It is display text for {@link #list}; nothing ever interprets it.
	 */
	public Blob schedule(AString opRef, ACell input, RequestContext ctx, long wakeTime,
			AMap<AString, ACell> repeat, Boolean track, AString description) {
		AString caller = ctx.getAuthorityDID();
		if (caller == null || ctx.getUserDID() == null) throw new AuthException("Scheduling requires an authenticated caller");
		AMap<AString, ACell> rep = (repeat == null) ? null : validateRepeat(repeat);
		AString desc = validateDescription(description);
		// Fired as whoever scheduled it, in that principal's account, so an agent's
		// queued work stays visible to the account it runs in.
		AString owner = Principals.userOf(caller);
		if (!owner.equals(ctx.getUserDID())) throw new AuthException(NOT_ITS_ACCOUNT.formatted(caller, ctx.getUserDID()));
		AMap<AString, ACell> state = Engine.stateOf(ctx);
		return locked(() -> {
			engine.getVenueState().users().requireNotDeleted(owner);
			return state().schedule(opRef, input, caller, state, wakeTime, rep, track, desc, now());
		});
	}

	/**
	 * Cancel a scheduled event by handle, which needs
	 * {@link Abilities#SCHEDULE_MANAGE} on it. Returns false if absent.
	 */
	public boolean cancel(Blob handle, RequestContext ctx) {
		return locked(() -> {
			Entry e = state().find(handle);
			// An event keeps its caller and id for life, so this check holds for the cancel.
			if (e != null) requireAccess(e, ctx, Abilities.SCHEDULE_MANAGE);
			return state().cancel(handle);
		});
	}

	/** Remove queued input and recurring work for an erased account. */
	void cancelUser(AString did) {
		locked(() -> {
			state().cancelUser(did);
			return null;
		});
	}

	/** Remove the events a deleted agent scheduled, found through the reverse index. */
	public void cancelCaller(AString agentDID) {
		locked(() -> {
			state().cancelCaller(agentDID);
			return null;
		});
	}

	/**
	 * Fire a scheduled event now, ahead of its time, which needs
	 * {@link Abilities#SCHEDULE_MANAGE} on it. A one-shot
	 * event is consumed; a recurring one stays scheduled at its unchanged next
	 * due time. The operation runs as the event's caller would invoke it now,
	 * and its result is returned as the operation gives it to a caller waiting
	 * on it ({@link JobManager.Prepared#resultFuture}), so a request to an agent
	 * returns its task once the request's own wait is over. It takes no place
	 * under {@code scheduler.maxConcurrency}: the caller asked for this one.
	 */
	public CompletableFuture<ACell> trigger(Blob handle, RequestContext ctx) {
		Claimed c;
		try {
			c = locked(() -> {
				Entry e = state().find(handle);
				if (e == null) return null;
				requireAccess(e, ctx, Abilities.SCHEDULE_MANAGE);
				return claim(e.key(), e.rec(), now(), false);
			});
		} catch (RuntimeException ex) {
			return CompletableFuture.failedFuture(ex);
		}
		if (c == null) {
			return CompletableFuture.failedFuture(new NotFoundException("No scheduled event for handle",
				(handle == null) ? null : handle.toHexString()));
		}
		if (c.error() != null) return CompletableFuture.failedFuture(c.error());
		try {
			c.job().start();
			return c.job().resultFuture();
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/**
	 * The pending events of the request's account that its authority may read
	 * ({@code crud/read} on each event's resource), time-ordered, including those
	 * its agents queued. Each is
	 * {@code {handle, id, op, caller, time, track}} plus, when present,
	 * {@code input}, {@code description}, {@code created},
	 * {@code repeat}, {@code lastFired} and {@code lastJob}. {@code track} is
	 * the effective tracking that the next fire will use; {@code input} is
	 * shown as the owner's job history would show it ({@link #listedInput}).
	 * Captured {@code proofs} and a kept {@code authority} are authority, not
	 * description, and are never listed.
	 */
	public AVector<ACell> list(RequestContext ctx) {
		AccessControl access = engine.getAccessControl();
		AString account = ctx.getUserDID();
		Index<Blob, ACell> idx = index();
		AVector<ACell> out = Vectors.empty();
		long cnt = idx.count();
		for (long i = 0; i < cnt; i++) {
			var e = idx.entryAt(i);
			if (!(e.getValue() instanceof AMap)) continue;
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> rec = (AMap<AString, ACell>) e.getValue();
			if (account == null || !account.equals(accountOf(rec))) continue;
			if (!access.canAccessEvent(ctx, account, resource(account, e.getKey()), Capability.CRUD_READ)) continue;
			AMap<AString, ACell> item = Maps.of(
				K_HANDLE, e.getKey(),
				Fields.ID, Schedule.idOf(e.getKey()),
				K_OP, rec.get(K_OP),
				K_TIME, rec.get(K_TIME),
				K_TRACK, CVMBool.create(isTracked(rec)));
			ACell input = listedInput(rec);
			if (input != null) item = item.assoc(K_INPUT, input);
			out = out.conj(copyIfPresent(rec, item,
				K_CALLER, K_DESCRIPTION, K_CREATED, K_REPEAT, K_LAST_FIRED, K_LAST_JOB));
		}
		return out;
	}

	/**
	 * An event's input as a job record for its operation would hold it: the
	 * fields the operation declares in {@code secretFields}, and those declared
	 * by an operation it passes its input on to, are hidden, by the same code
	 * and the same resolution of the recorded {@code op} that job records use
	 * (#228, #499). The stored input is untouched, since firing replays it.
	 * Null when there is no input, or when the operation does not resolve: its
	 * secret fields are then unknown, so nothing is shown rather than everything.
	 */
	private ACell listedInput(AMap<AString, ACell> rec) {
		ACell input = rec.get(K_INPUT);
		if (input == null) return null;
		AString account = accountOf(rec);
		Asset op = engine.jobs().resolveRecordedOp(RT.ensureString(rec.get(K_OP)), account);
		return (op == null) ? null : OutputRules.of(engine, op.meta(), input, RequestContext.of(account)).redactInput(input);
	}

	/**
	 * Takes part in the application's updates from now on, reporting when the
	 * (already-loaded) schedule's first event is due. Call once, when the
	 * venue has recovered.
	 */
	public void start() {
		// Starting a scheduler the venue already shut down is a lifecycle bug.
		if (shutdown) throw new IllegalStateException(SHUT_DOWN);
		locked(() -> { started = true; return null; });
	}

	/**
	 * Takes part in no further update. Fires already being started continue;
	 * updates still waiting for events to start fail with
	 * {@link ShuttingDownException}, since nothing more will start. Takes no
	 * lock: the engine's close holds its monitor here, which a claim holding
	 * the schedule's lock may be waiting for.
	 */
	public void shutdown() {
		shutdown = true;
		failWaiters();
	}

	private void failWaiters() {
		for (Waiter w = waiters.poll(); w != null; w = waiters.poll()) {
			w.done().completeExceptionally(new ShuttingDownException(SHUT_DOWN));
		}
	}

	// ------------------------------------------------------------- updates

	/**
	 * Starts every event due by {@code now}, in index order and at most
	 * {@code scheduler.maxConcurrency} at once; events already due wait in the
	 * schedule until a place frees. The future completes when each of them
	 * has started, that is when its operation's invocation has returned, with
	 * their Jobs in the order claimed. How each resolves is its own, and a
	 * failure to start is logged; an event whose Job could not be prepared has
	 * none in the list. Overlapping updates each get the Jobs claimed while
	 * they waited that were due by their own time. A time no later than an
	 * earlier update's still starts whatever is due by it, such as an event
	 * added since with a past time. A scheduler not started, or of a venue
	 * closing, starts nothing and completes at once: what is due stays in the
	 * schedule for the venue's next start.
	 */
	CompletableFuture<List<Job>> update(long now) {
		CompletableFuture<List<Job>> done = new CompletableFuture<>();
		lock.lock();
		try {
			if (!takingPart()) return CompletableFuture.completedFuture(List.of());
			waiters.add(new Waiter(now, new ArrayList<>(), done));
		} finally {
			lock.unlock();
		}
		// A shutdown that emptied the queue just before this update joined it.
		if (shutdown) failWaiters();
		drain();
		return done;
	}

	/**
	 * When the venue next needs an update: the first event's time, which may
	 * already have passed, or {@link Long#MAX_VALUE} when nothing is
	 * scheduled, every place is taken (the event that frees one reports the
	 * next time), the scheduler is not started or the venue is closing. After
	 * a failure to start what is due, no earlier than the next attempt.
	 */
	long nextUpdateTime() {
		lock.lock();
		try {
			return nextUpdateTimeLocked();
		} finally {
			lock.unlock();
		}
	}

	/** The next queued timestamp, independent of dispatch capacity; see {@link CoviaApplication#nextDue}. */
	CVMLong nextDue() {
		lock.lock();
		try {
			return nextDueLocked();
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Tells the application when the venue next needs an update. For a caller
	 * whose own venue transaction changed the schedule ({@link VenueState#schedule}),
	 * once it has committed. Does not fail that caller when the time cannot be
	 * worked out: the application looks again shortly.
	 */
	public void scheduleChanged() {
		long due;
		lock.lock();
		try {
			due = dueAfterChange();
		} finally {
			lock.unlock();
		}
		reportDue(due);
	}

	/** Whether this scheduler starts events: from its start until the venue begins closing. */
	private boolean takingPart() {
		return started && !shutdown && !engine.isClosing();
	}

	private long nextUpdateTimeLocked() {
		if (starting >= engine.config().getSchedulerMaxConcurrency()) return Long.MAX_VALUE;
		CVMLong due = nextDueLocked();
		if (due == null) return Long.MAX_VALUE;
		// Never further off than a retry is, should the clock have stepped back
		return Math.max(due.longValue(), Math.min(retryAt, now() + RETRY_MS));
	}

	/**
	 * When the venue next needs an update, for a change already committed. Not
	 * being able to tell does not fail the change, whose caller would take it as
	 * not made: the application looks again {@link #RETRY_MS} from now, and
	 * reports the failure if it is still there.
	 */
	private long dueAfterChange() {
		try {
			return nextUpdateTimeLocked();
		} catch (RuntimeException e) {
			return now() + RETRY_MS;
		}
	}

	private CVMLong nextDueLocked() {
		if (!takingPart()) return null;
		Index<Blob, ACell> idx = index();
		if (idx.isEmpty()) return null;
		ACell head = idx.entryAt(0).getValue();
		// A malformed head is due now, so the drain drops it.
		if (!(head instanceof AMap)) return CVMLong.MIN_VALUE;
		ACell time = asMap(head).get(K_TIME);
		return time instanceof CVMLong due ? due : CVMLong.ZERO;
	}

	/**
	 * Claims due events in index order while places are free and dispatches
	 * each to start off the lock; completes the updates whose events have all
	 * started, and reports the next due time. A failure on the way stops the
	 * claiming, not the events: those claimed before it still start, since they
	 * have left the schedule; the rest stay in it, and the application is asked
	 * for another update {@link #RETRY_MS} from now before the failure is thrown.
	 */
	private void drain() {
		List<Long> times = new ArrayList<>();
		List<Claimed> batch = new ArrayList<>();
		List<Waiter> completed = new ArrayList<>();
		long due;
		Throwable failure = null;
		lock.lock();
		try {
			int max = engine.config().getSchedulerMaxConcurrency();
			long target = latestWaiting();
			while (takingPart() && starting < max) {
				Index<Blob, ACell> idx = index();
				if (idx.isEmpty()) break;
				var e = idx.entryAt(0);
				final Blob key = (Blob) e.getKey();
				ACell recCell = e.getValue();
				if (!(recCell instanceof AMap)) {              // malformed — drop it
					state().remove(key);
					continue;
				}
				AMap<AString, ACell> rec = asMap(recCell);
				long time = timeOf(rec);
				if (time > target) break;                      // earliest is not yet due
				// Claim: a one-shot is removed; a recurring event moves to its next
				// slot (strictly after the target, so this loop always advances).
				Claimed claimed = claim(key, rec, target, true);
				if (claimed.job() != null) addToWaiters(claimed.job().accept(), time);
				batch.add(claimed);
				times.add(time);
				inFlight.merge(time, 1, Integer::sum);
				starting++;
			}
			settleWaiters(completed);
			retryAt = Long.MIN_VALUE;
			due = nextUpdateTimeLocked();
		} catch (RuntimeException | Error e) {
			failure = e;
			due = retryAt = now() + RETRY_MS;
		} finally {
			lock.unlock();
		}
		for (Waiter w : completed) w.done().complete(List.copyOf(w.jobs()));
		for (int i = 0; i < batch.size(); i++) {
			Claimed c = batch.get(i);
			long time = times.get(i);
			Thread.ofVirtual().name("venue-scheduler-fire").start(() -> startClaimed(c, time));
		}
		reportDue(due);
		if (failure instanceof Error error) throw error;
		if (failure instanceof RuntimeException exception) throw exception;
	}

	/**
	 * Starts a claimed event and frees its place once its operation's
	 * invocation has returned, then drains again. Its outcome is only logged.
	 */
	private void startClaimed(Claimed c, long time) {
		try {
			fire(c).whenComplete((r, err) -> {
				if (err != null) log.warn("scheduled fire failed for op {}", c.rec().get(K_OP), err);
			});
		} catch (RuntimeException | Error e) {
			log.warn("scheduled fire failed to start for op {}", c.rec().get(K_OP), e);
		} finally {
			lock.lock();
			try {
				starting--;
				inFlight.computeIfPresent(time, (t, n) -> (n > 1) ? n - 1 : null);
			} finally {
				lock.unlock();
			}
			try {
				drain();
			} catch (RuntimeException | Error e) {
				log.error(DRAIN_FAILED, e);
			}
		}
	}

	/**
	 * The latest time an update still waiting asked for, which is what a drain
	 * starts events due by, or {@link Long#MIN_VALUE} when none is waiting, so
	 * nothing starts without an update and a clock that stepped back is
	 * followed. Under the lock.
	 */
	private long latestWaiting() {
		long latest = Long.MIN_VALUE;
		for (Waiter w : waiters) latest = Math.max(latest, w.time());
		return latest;
	}

	/** Adds a claimed event's Job to each waiting update it was due by. Under the lock. */
	private void addToWaiters(Job job, long time) {
		for (Waiter w : waiters) {
			if (time <= w.time()) w.jobs().add(job);
		}
	}

	/**
	 * Moves the updates whose events have all started into {@code completed}:
	 * every event due by an update's time has started once the schedule's first
	 * event and every event still starting are later than it. Under the lock.
	 */
	private void settleWaiters(List<Waiter> completed) {
		if (waiters.isEmpty()) return;
		long covered = Long.MAX_VALUE;
		Index<Blob, ACell> idx = index();
		if (!idx.isEmpty()) {
			ACell head = idx.entryAt(0).getValue();
			covered = (head instanceof AMap) ? timeOf(asMap(head)) : Long.MIN_VALUE;
		}
		if (!inFlight.isEmpty()) covered = Math.min(covered, inFlight.firstKey());
		for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
			Waiter w = it.next();
			if (w.time() < covered) {
				completed.add(w);
				it.remove();
			}
		}
	}

	/** Tells the application when this venue next needs an update. Off the lock. */
	private void reportDue(long due) {
		if (due != Long.MAX_VALUE) engine.application().dueAt(due);
	}

	// ------------------------------------------------------------- recurrence

	public static AMap<AString, ACell> validateRepeat(AMap<AString, ACell> repeat) { return Schedule.validateRepeat(repeat); }
	public static AString validateDescription(ACell description) { return Schedule.validateDescription(description); }
	public static long everyOf(AMap<AString, ACell> repeat) { return Schedule.everyOf(repeat); }
	static long nextTime(AMap<AString, ACell> repeat, long time, long now) { return Schedule.nextTime(repeat, time, now); }

	// ------------------------------------------------------- bodies under the lock

	/** Refuses unless the request may use {@code ability} on the event at {@code key}. */
	private void requireAccess(Entry e, RequestContext ctx, AString ability) {
		AString account = accountOf(e.rec());
		AString resource = resource(account, e.key());
		if (!engine.getAccessControl().canAccessEvent(ctx, account, resource, ability)) {
			throw new AuthException(EVENT_ACCESS_DENIED.formatted(ability, resource));
		}
	}

	/** The capability resource the event at {@code key} is: {@code <account>/x/schedule/<id>}. */
	public static AString resource(AString account, Blob key) {
		return Strings.create(account + "/" + RESOURCE_PATH + Schedule.idOf(key).toHexString());
	}

	/** Where an account's scheduled events are as capability resources. */
	public static final String RESOURCE_PATH = "x/schedule/";

	/**
	 * Claim {@code rec} (at {@code key}) for a fire at {@code now}. The fire's
	 * Job is prepared first (its operation resolved and its caller checked),
	 * then one venue transaction commits everything the fire changes:
	 * <ul>
	 * <li>the Job, PENDING, in the owner's history when tracked, under an id
	 *     taken in that transaction, and bound to the owner's account as it is
	 *     then;</li>
	 * <li>a one-shot event is removed;</li>
	 * <li>a recurring event is re-inserted with {@code lastFired = now} and,
	 *     when tracked, {@code lastJob} — re-keyed at its next due slot when
	 *     {@code advance} (an update), or left at its current time when not
	 *     (an early {@code trigger} does not disturb the schedule).</li>
	 * <li>an agent's own wake spends the session wakes that have come, and is
	 *     followed by the event for the agent's next
	 *     ({@link VenueState#agentWakeFired}).</li>
	 * </ul>
	 * So an event is never consumed without its Job, nor a Job recorded for an
	 * event left due. The Job's live handle is then published; its adapter
	 * starts later, off the lock ({@link #fire}). An event that cannot run
	 * (unresolvable op, caller refused) is still claimed: tracked, it gets a
	 * Job that fails with the reason when started; untracked, or when its
	 * account is deleted, it gets none, and the error travels with the claim for
	 * the caller to see. An event whose scheduling agent no longer exists is
	 * removed, recurring or not, and fails the same way: nothing fires as a
	 * deleted agent. An event cancelled or changed since {@code rec} was read,
	 * by a venue transaction outside this scheduler, is left as that
	 * transaction made it and does not fire. When the store fails, the event
	 * stays in the schedule as it was, to be claimed again, and the failure
	 * propagates; an event it fails {@link StoreAttempts#LIMIT} times in a row
	 * cannot run, so the events behind it are not held up.
	 */
	private Claimed claim(Blob key, AMap<AString, ACell> rec, long now, boolean advance) {
		AString gone = goneAgent(rec);
		if (gone != null) {
			state().remove(key);
			return new Claimed(rec, null, new NotFoundException(AGENT_GONE.formatted(gone), gone.toString()));
		}
		JobManager.Prepared prepared = null;
		RuntimeException error = null;
		boolean tracked = isTracked(rec);
		AString op = RT.ensureString(rec.get(K_OP));
		Blob id = Schedule.idOf(key);
		try {
			engine.getVenueState().users().requireNotDeleted(accountOf(rec));
		} catch (RuntimeException e) {
			if (claimsLater(key, e)) throw e;
			error = e;
		}
		if (error == null) try {
			// The fire is a request of its own, started by the scheduler for the event's
			// caller: how the event was scheduled is not part of its route
			RequestContext fire = fireContext(rec).via(SCHEDULER, fireRecord(key, rec), fireText(rec));
			prepared = tracked ? engine.jobs().prepareTracked(op, rec.get(K_INPUT), fire, id)
				: engine.jobs().prepareUntracked(op, rec.get(K_INPUT), fire, id);
		} catch (RuntimeException e) {
			if (claimsLater(key, e)) throw e;
			error = e;
			if (tracked && !(e instanceof ShuttingDownException)) {
				prepared = engine.jobs().prepareRefused(op, listedInput(rec), accountOf(rec),
					RT.ensureString(rec.get(K_CALLER)), id, e);
			}
		}
		JobManager.Prepared job = prepared;
		Entry entry = new Entry(key, rec);
		RuntimeException refused;
		try {
			refused = engine.getVenueState().transact(draft -> {
				if (!draft.schedule().holds(entry)) return new ConflictException(EVENT_CHANGED);
				Blob jobId = null;
				RuntimeException failure = null;
				if (job != null) {
					try {
						jobId = job.record(draft);
					} catch (RuntimeException e) {
						if (claimsLater(key, e)) throw e;
						// A deleted account is refused before the Job is written: the claim commits without it
						failure = e;
					}
				}
				draft.schedule().recordFire(entry, now, advance, tracked ? jobId : null);
				if (Agent.TRIGGER_OP.equals(op)) {
					draft.agentWakeFired(accountOf(rec), RT.ensureString(RT.getIn(rec, K_INPUT, Fields.AGENT_ID)), key, now);
				}
				return failure;
			});
		} catch (RuntimeException | Error e) {
			if (job != null) job.abandon();
			throw e;
		}
		if (job == null) return new Claimed(rec, null, (refused != null) ? refused : error);
		if (refused != null) {
			job.abandon();
			return new Claimed(rec, null, refused);
		}
		try {
			StoreAttempts.run(job::accept);
		} catch (RuntimeException e) {
			return new Claimed(rec, null, e);
		}
		return new Claimed(rec, job, null);
	}

	/** Whether an event being claimed met a failure of the store that leaves it in the schedule to be claimed again. */
	private boolean claimsLater(Blob key, RuntimeException failure) {
		if (!StoreAttempts.isStoreFailure(failure)) return false;
		failures = Utils.equals(key, failing) ? failures + 1 : 1;
		failing = key;
		return failures < StoreAttempts.LIMIT;
	}

	// ------------------------------------------------------------------ firing

	/**
	 * Run a claimed fire: start the Job recorded with its claim, durable when
	 * tracked and transient otherwise (design §7). The dispatch runs as its
	 * caller would invoke it now ({@link #fireContext}), which JobManager
	 * enforces — so a fire never has authority its caller has since lost.
	 * Returns once the operation's invocation has returned, with the Job's own
	 * outcome, which a due fire only logs; {@link #trigger} returns the
	 * operation's result instead.
	 */
	private CompletableFuture<ACell> fire(Claimed c) {
		if (c.error() != null) return CompletableFuture.failedFuture(c.error());
		try {
			return c.job().start().future();
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/**
	 * The agent that scheduled {@code rec} when it is one of the owner's agents
	 * and no longer exists, else null. Deleting an agent removes its events
	 * ({@link #cancelCaller}); this catches any that outlived it, such as those
	 * scheduled before the reverse index recorded them.
	 */
	private AString goneAgent(AMap<AString, ACell> rec) {
		AString caller = RT.ensureString(rec.get(K_CALLER));
		AString owner = accountOf(rec);
		AString agentId = Engine.agentIdIn(owner, caller);
		return (agentId != null && engine.getAgent(owner, agentId) == null) ? caller : null;
	}

	/**
	 * The context a fire runs under (design §5): the state the event keeps
	 * ({@link Engine#stateOf}), worked out as it stands now in the event's
	 * account ({@link Engine#contextOf}), so its caller acts as it would now,
	 * presenting again the grants it presented when scheduling, narrowed as
	 * that request was.
	 *
	 * @throws AuthException when the caller could not invoke it now, or the event keeps no state
	 */
	RequestContext fireContext(AMap<AString, ACell> rec) {
		return engine.contextOf(accountOf(rec), RT.ensureMap(rec.get(K_CONTEXT)));
	}

	/** The scheduler's route record for a fire of event {@code key}: its handle, and when it was due. */
	private static AMap<AString, ACell> fireRecord(Blob key, AMap<AString, ACell> rec) {
		AMap<AString, ACell> record = Maps.of(K_HANDLE, key);
		return (rec.get(K_TIME) instanceof CVMLong due) ? record.assoc(Fields.DUE, due) : record;
	}

	/** What the scheduler's record of a fire tells an agent: when the event was due. */
	private static RouteText fireText(AMap<AString, ACell> rec) {
		return (rec.get(K_TIME) instanceof CVMLong due)
			? RouteText.builder().text("event due ").time(due.longValue()).build()
			: RouteText.of("scheduled event");
	}

	/**
	 * Effective tracking for a fire, resolved at fire time so an operator's
	 * policy applies to everything already queued: operator force → the
	 * caller's explicit choice → the venue default.
	 */
	private boolean isTracked(AMap<AString, ACell> rec) {
		Config cfg = engine.config();
		if (cfg.isForceTrackScheduledJobs()) return true;
		ACell t = rec.get(K_TRACK);
		if (t instanceof CVMBool b) return b.booleanValue();
		return cfg.isTrackScheduledJobs();
	}

	// ------------------------------------------------------------------ helpers

	private Schedule state() { return engine.getVenueState().schedule(); }
	private Index<Blob, ACell> index() { return state().events(); }
	private long now() { return engine.currentTimestamp().longValue(); }

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> asMap(ACell c) {
		return (AMap<AString, ACell>) c;
	}

	private static AMap<AString, ACell> copyIfPresent(AMap<AString, ACell> from,
			AMap<AString, ACell> to, AString... keys) {
		for (AString k : keys) {
			ACell v = from.get(k);
			if (v != null) to = to.assoc(k, v);
		}
		return to;
	}

	/**
	 * Runs a schedule change under the lock, then reports the venue's next due
	 * time to the application, off the lock so no other venue's lock is ever
	 * taken while this one is held.
	 */
	private <T> T locked(Supplier<T> body) {
		if (shutdown) throw new ShuttingDownException(SHUT_DOWN);
		T result;
		long due;
		lock.lock();
		try {
			result = body.get();
			due = dueAfterChange();
		} finally {
			lock.unlock();
		}
		reportDue(due);
		return result;
	}
}
