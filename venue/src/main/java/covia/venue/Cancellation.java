package covia.venue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.AString;

/**
 * The stop signal of one agent turn (AGENT_LOOP.md §2.5.1), carried by the
 * {@link RequestContext} of everything the turn does. What the turn waits on, a
 * model call or a tool call, registers how to end it ({@link #onCancel}), so a
 * stop ends the work in hand rather than only the wait for it. A step's thread
 * is never interrupted: an interrupt can close the store's files under it.
 *
 * <p>A turn is cancelled once, for good. One running tool call can be stopped
 * alone ({@link #cancelCall}), and the turn carries on with its result.</p>
 */
public final class Cancellation {

	private static final Logger log = LoggerFactory.getLogger(Cancellation.class);

	/** Work in hand: how to end it, and the tool call it runs for, or null. */
	private record Work(AString callId, Predicate<Stop> end) {}

	/**
	 * A stop as the work it ends is told of it.
	 *
	 * @param reason why, or null when none was given
	 * @param callOnly whether only this tool call is stopped, its turn carrying on
	 */
	public record Stop(String reason, boolean callOnly) {}

	/** Work no longer in hand is closed, and a later stop leaves it alone. */
	@FunctionalInterface
	public interface Registration extends AutoCloseable {
		@Override void close();
	}

	private final List<Work> inHand = new ArrayList<>();
	private volatile Stop stopped;

	/** Whether the turn was cancelled. */
	public boolean isCancelled() {
		return stopped != null;
	}

	/** Why the turn was cancelled, or null when it was not or no reason was given. */
	public String reason() {
		Stop stop = stopped;
		return (stop == null) ? null : stop.reason();
	}

	/** Cancels the turn, ending the work it has in hand. Only the first cancel counts. */
	public void cancel(String reason) {
		Stop stop = new Stop(reason, false);
		List<Work> ending;
		synchronized (this) {
			if (stopped != null) return;
			stopped = stop;
			ending = List.copyOf(inHand);
			inHand.clear();
		}
		for (Work work : ending) end(work, stop);
	}

	/**
	 * Stops the running tool call {@code callId} alone.
	 *
	 * @return false when no such call is running, or it had already finished
	 */
	public boolean cancelCall(AString callId, String reason) {
		Objects.requireNonNull(callId);
		Work running = null;
		synchronized (this) {
			for (Work work : inHand) {
				if (callId.equals(work.callId())) { running = work; break; }
			}
		}
		return running != null && end(running, new Stop(reason, true));
	}

	/**
	 * Registers work in hand and how to end it. When the turn is already
	 * cancelled the work is ended at once.
	 *
	 * @param callId the tool call the work runs for, by which it can be stopped alone, or null
	 * @param end ends the work without waiting for it, returning whether there was anything to end
	 */
	public Registration onCancel(AString callId, Predicate<Stop> end) {
		Work work = new Work(callId, end);
		Stop stop;
		synchronized (this) {
			stop = stopped;
			if (stop == null) inHand.add(work);
		}
		if (stop != null) end(work, stop);
		return () -> {
			synchronized (this) { inHand.removeIf(held -> held == work); }
		};
	}

	/** Work that cannot be ended must not keep the rest from ending. */
	private static boolean end(Work work, Stop stop) {
		try {
			return work.end().test(stop);
		} catch (RuntimeException e) {
			log.error("Work in hand not ended by a stop", e);
			return false;
		}
	}
}
