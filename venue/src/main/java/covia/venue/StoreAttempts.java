package covia.venue;

import java.util.function.Supplier;

import convex.core.exceptions.StoreException;

/**
 * Tries work again when the venue's store failed under it. An I/O failure is
 * often over by the next attempt, so work whose loss would last, such as
 * starting an event already taken off the schedule, is not given up at the
 * first. Any other failure, and a store that keeps failing, propagates.
 */
public final class StoreAttempts {

	/** How often the work is tried before the store's failure propagates. */
	public static final int LIMIT = 3;

	private StoreAttempts() {}

	/**
	 * Runs {@code work}, at most {@link #LIMIT} times.
	 *
	 * @param <T> The result's type
	 * @param work Work that may run again after failing part-way: it only reads,
	 *        or its writes repeat harmlessly
	 * @return The result of the attempt that succeeded
	 */
	public static <T> T run(Supplier<T> work) {
		for (int attempt = 1; ; attempt++) {
			try {
				return work.get();
			} catch (StoreException e) {
				if (attempt == LIMIT) throw e;
			}
		}
	}

	/** As {@link #run(Supplier)}, for work with no result. */
	public static void run(Runnable work) {
		run(() -> {
			work.run();
			return null;
		});
	}

	/** Whether a failure is the store's, looking through what wrapped it. */
	public static boolean isStoreFailure(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (t instanceof StoreException) return true;
		}
		return false;
	}
}
