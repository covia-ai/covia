package covia.utils;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import covia.adapter.AAdapter;

/**
 * One client's long poll: the request it has waiting for something to happen.
 * A newer request ends the one before it.
 *
 * <p>An offer is taken by a waiting request or it is not, and says which, so
 * what a request gave up on at that moment is still its owner's to keep.</p>
 *
 * @param <T> what a request is answered with
 */
public final class LongPoll<T> {

	private final T nothing;
	private CompletableFuture<T> waiting;

	/** @param nothing what a request is answered with when nothing happened */
	public LongPoll(T nothing) {
		this.nothing = nothing;
	}

	/**
	 * A request that waits, ending the one before it. Whatever follows on the
	 * future runs on a thread of its own, never the one that made the offer.
	 *
	 * @return what is offered to it, or nothing once the time has passed
	 */
	public CompletableFuture<T> await(long millis) {
		CompletableFuture<T> request = new CompletableFuture<>();
		CompletableFuture<T> earlier;
		synchronized (this) {
			earlier = waiting;
			waiting = request;
		}
		if (earlier != null) earlier.complete(nothing);
		request.completeOnTimeout(nothing, millis, TimeUnit.MILLISECONDS);
		return request.thenApplyAsync(answer -> answer, AAdapter.VIRTUAL_EXECUTOR);
	}

	/** Whether a request is waiting. */
	public synchronized boolean isWaiting() {
		return waiting != null && !waiting.isDone();
	}

	/** Answers the waiting request. False when there is none, or it has just given up: nobody has the answer then. */
	public boolean offer(T answer) {
		CompletableFuture<T> request;
		synchronized (this) {
			request = waiting;
			waiting = null;
		}
		return request != null && request.complete(answer);
	}

	/** Ends the waiting request, if there is one, with nothing. */
	public void end() {
		offer(nothing);
	}
}
