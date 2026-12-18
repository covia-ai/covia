package covia.venue.socket;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import convex.core.data.prim.CVMLong;
import covia.venue.TestSignal;
import covia.venue.VenueClock;

/** A clock a test moves, which runs what falls due on the thread that moves it, and what is due at once by itself. */
final class ManualClock implements VenueClock {
	private record Timer(long due, long delay, FutureTask<Void> task) {}

	private final List<Timer> timers = new ArrayList<>();
	private final TestSignal changed = new TestSignal();
	private long now = 1_000_000;

	@Override public synchronized CVMLong get() { return CVMLong.create(now); }

	@Override public Future<?> schedule(long delayMillis, Runnable task) {
		FutureTask<Void> future = new FutureTask<>(task, null);
		if (delayMillis == 0) {
			Thread.ofVirtual().start(future);
			return future;
		}
		synchronized (this) { timers.add(new Timer(now + delayMillis, delayMillis, future)); }
		changed.signal();
		return future;
	}

	/** The delays of the tasks waiting, in the order they were scheduled. */
	synchronized List<Long> waiting() {
		return timers.stream().filter(timer -> !timer.task().isDone()).map(Timer::delay).toList();
	}

	/** Waits until exactly one task is waiting, and returns its delay. */
	long awaitTimer() {
		changed.await("a timer", () -> waiting().size() == 1);
		return waiting().get(0);
	}

	void advance(long millis) throws Exception {
		List<Timer> due;
		synchronized (this) {
			now += millis;
			due = timers.stream().filter(timer -> timer.due() <= now).toList();
			timers.removeAll(due);
		}
		for (Timer timer : due) {
			timer.task().run();
			if (!timer.task().isCancelled()) timer.task().get();
		}
	}
}
