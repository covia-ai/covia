package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.Maps;
import covia.adapter.webhook.WebhookInbox;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;

/**
 * A virtual thread that waits for a flush gives its carrier thread back
 * ({@link Engine#flush}). On Java 21 to 23 it keeps the carrier if it holds a
 * monitor, and enough of those stop a venue. Later versions never keep it, so
 * these tests can fail only on the older ones.
 */
class FlushWaitTest {
	private static final int WAIT_S = 10;

	private static CoviaApplication application;
	private static Engine venue;
	/** Set on a thread, and so on those it starts: a flush there reports its thread and waits to be let go. */
	private static final InheritableThreadLocal<Hold> HOLD = new InheritableThreadLocal<>();

	private static final class Hold {
		final CompletableFuture<Thread> waiting = new CompletableFuture<>();
		final CountDownLatch release = new CountDownLatch(1);
	}

	@BeforeAll static void start() throws Exception {
		application = TestEngine.application();
		venue = application.mount(AKeyPair.generate(), new Config(Maps.empty()), (config, app, key) -> new Engine(config, app, key) {
			@Override public void flush() {
				Hold held = HOLD.get();
				if (held != null && held.waiting.complete(Thread.currentThread())) {
					try {
						held.release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				super.flush();
			}
		}).launch();
	}

	@AfterAll static void stop() { application.close(); }

	private static void assertGivesCarrierBack(Runnable flushes) throws Exception {
		Hold held = new Hold();
		Thread worker = Thread.ofVirtual().start(() -> {
			HOLD.set(held);
			flushes.run();
		});
		try {
			Thread waiting = held.waiting.get(WAIT_S, TimeUnit.SECONDS);
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S);
			while (waiting.getState() != Thread.State.WAITING) {
				assertTrue(System.nanoTime() < deadline, "the flush never waited");
				Thread.onSpinWait();
			}
			// A virtual thread is named with its carrier for as long as it has one
			assertFalse(waiting.toString().contains("@"), waiting.toString());
		} finally {
			held.release.countDown();
			worker.join();
		}
	}

	private static Job recorded() {
		return venue.jobs().invokeOperation(Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:never")),
			Maps.empty(), venue.venueContext());
	}

	/** Refused on every Java version, so any test that flushes this way finds it. */
	@Test void aFlushInsideTheEnginesMonitorIsRefused() {
		AssertionError refused;
		synchronized (venue) { refused = assertThrows(AssertionError.class, venue::flush); }
		assertEquals(Engine.FLUSH_IN_MONITOR, refused.getMessage());
	}

	@Test void whenARemoteVenueAcceptsAJob() throws Exception {
		Job job = recorded();
		RemoteJobs remote = venue.remoteJobs();
		remote.prepare(job, "test", "test://peer", Maps.empty());
		assertGivesCarrierBack(() -> remote.received(job, () -> remote.accepted(job, "remote")));
	}

	@Test void whenARemoteCancellationIsRecorded() throws Exception {
		Job job = recorded();
		assertGivesCarrierBack(() -> venue.remoteJobs().attemptCancellation(job, "remote",
			() -> RemoteJobs.cancellationResult(Status.CANCELLED)).join());
	}

	@Test void whenAWebhookIsReceivedAndHandled() throws Exception {
		WebhookInbox inbox = new WebhookInbox(venue, venue.adapterState("test"), "flushes");
		assertGivesCarrierBack(() -> inbox.accept("event", Maps.of("text", "hello")));
		assertGivesCarrierBack(() -> inbox.claim("event"));
		assertGivesCarrierBack(() -> inbox.complete("event"));
		assertGivesCarrierBack(() -> inbox.pruneCompleted(Long.MAX_VALUE));
		inbox.accept("bad", Maps.empty());
		assertGivesCarrierBack(() -> inbox.fail("bad", "refused", null, 0));
	}
}
