package covia.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class LongPollTest {

	private static final String NOTHING = "nothing";
	private final LongPoll<String> poll = new LongPoll<>(NOTHING);

	private static String get(CompletableFuture<String> request) throws Exception { return request.get(10, TimeUnit.SECONDS); }

	@Test void aWaitingRequestTakesAnOffer() throws Exception {
		assertFalse(poll.offer("early"));
		CompletableFuture<String> request = poll.await(60_000);
		assertTrue(poll.isWaiting());
		assertTrue(poll.offer("answer"));
		assertEquals("answer", get(request));
		assertFalse(poll.offer("late"));
	}

	@Test void aRequestThatGaveUpTakesNothing() throws Exception {
		assertEquals(NOTHING, get(poll.await(1)));
		assertFalse(poll.isWaiting());
		assertFalse(poll.offer("answer"), "so whoever offers it still has it");
	}

	@Test void aNewerRequestEndsTheOneBefore() throws Exception {
		CompletableFuture<String> first = poll.await(60_000);
		CompletableFuture<String> second = poll.await(60_000);
		assertEquals(NOTHING, get(first));
		assertTrue(poll.offer("answer"));
		assertEquals("answer", get(second));
	}

	@Test void endingItAnswersTheRequest() throws Exception {
		CompletableFuture<String> request = poll.await(60_000);
		poll.end();
		assertEquals(NOTHING, get(request));
		assertFalse(poll.isWaiting());
	}
}
