package covia.adapter;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.Watch;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;

/**
 * The waits an adapter holds open for its callers. Each answers once its check
 * finds something, or when its time runs out, and fails when the adapter stops.
 * An adapter starts and stops its waits with itself.
 */
public final class Waits {
	static final long DEFAULT_TIMEOUT = 300_000;
	static final long MAX_TIMEOUT = 86_400_000;
	static final String BAD_TIMEOUT = "timeout must be an integer from 0 to " + MAX_TIMEOUT;

	private final Set<CompletableFuture<ACell>> waiting = new HashSet<>();
	private final String stoppedMessage;
	private boolean stopped;

	/** @param stoppedMessage how a wait is refused, or ends, once the adapter has stopped */
	public Waits(String stoppedMessage) {
		this.stoppedMessage = stoppedMessage;
	}

	/** How many milliseconds {@code input} asks to wait. */
	public static long timeout(ACell input) {
		ACell value = RT.getIn(input, Fields.TIMEOUT);
		if (value == null) return DEFAULT_TIMEOUT;
		if (value instanceof CVMLong n && n.longValue() >= 0 && n.longValue() <= MAX_TIMEOUT) return n.longValue();
		throw new InvalidInputException(BAD_TIMEOUT);
	}

	int pending() {
		synchronized (waiting) { return waiting.size(); }
	}

	/**
	 * Waits until {@code check} gives an answer.
	 *
	 * @param subscribe watches what may change the answer, running what it is given on each change
	 * @param check     the answer, or null to go on waiting; told whether time has run out, when it
	 *                  must answer. It runs again on every change, on a thread of the wait's own, so
	 *                  it checks the caller's access each time. What it throws ends the wait
	 */
	public CompletableFuture<ACell> await(long timeoutMs, Function<Runnable, Watch> subscribe, Function<Boolean, ACell> check) {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
		var answer = new CompletableFuture<ACell>();
		var changed = new Semaphore(0);
		// Register before comparing. Never run gates or finish jobs on a committing thread.
		var watch = subscribe.apply(changed::release);
		answer.whenComplete((value, failure) -> {
			watch.close();
			changed.release();
			synchronized (waiting) { waiting.remove(answer); }
		});
		synchronized (waiting) {
			if (stopped) {
				answer.completeExceptionally(new UnavailableException(stoppedMessage));
				return answer;
			}
			waiting.add(answer);
		}
		CompletableFuture.runAsync(() -> {
			try {
				while (true) {
					changed.drainPermits();
					if (answer.isDone()) return;
					long left = deadline - System.nanoTime();
					ACell found = check.apply(left <= 0);
					if (found != null) {
						answer.complete(found);
						return;
					}
					changed.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				answer.cancel(false);
			}
		}, AAdapter.VIRTUAL_EXECUTOR).whenComplete((done, failure) -> {
			if (failure != null) answer.completeExceptionally(AAdapter.unwrap(failure));
		});
		return answer;
	}

	public void start() {
		synchronized (waiting) { stopped = false; }
	}

	/** Fails every wait, and refuses new ones until {@link #start()}. */
	public void stop() {
		List<CompletableFuture<ACell>> pending;
		synchronized (waiting) {
			stopped = true;
			pending = List.copyOf(waiting);
		}
		pending.forEach(f -> f.completeExceptionally(new UnavailableException(stoppedMessage)));
	}
}
