package covia.venue.socket;

import static covia.venue.socket.TestPeers.take;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import covia.exception.UnavailableException;
import covia.venue.socket.SocketClient.State;
import covia.venue.socket.SocketEnd.Kind;
import covia.venue.socket.TestPeers.Recorder;
import covia.venue.socket.TestPeers.Server;

/** A socket kept open, with its waits at the top of their range and a clock the test moves. */
class SocketClientTest {

	private static final String NO_ADDRESS = "No credential yet";

	private final ManualClock clock = new ManualClock();
	private final SocketSettings settings = SocketSettings.DEFAULT.withClock(clock).withPing(1_000_000).withRetry(1_000, 5_000);
	private final Recorder heard = new Recorder();
	private final AtomicInteger asked = new AtomicInteger();
	private volatile String path = "/link";
	private Server server;
	private SocketClient client;

	@BeforeEach void start() {
		server = new Server();
		client = new SocketClient(() -> {
			asked.incrementAndGet();
			if (path == null) throw new UnavailableException(NO_ADDRESS);
			return server.target(path);
		}, settings, heard, () -> 1);
	}

	@AfterEach void stop() {
		client.close();
		server.close();
	}

	@Test void waitsLongerAfterEachFailureAndReconnects() throws Exception {
		path = "/refused";
		client.start();
		client.start();
		for (long expected : new long[] {1_000, 2_000, 4_000, 5_000, 5_000}) {
			assertEquals(403, take(heard.ends).code());
			assertEquals(expected, clock.awaitTimer());
			assertEquals(State.RETRYING, client.state());
			if (asked.get() == 5) path = "/link";
			clock.advance(expected);
		}
		take(heard.opens);
		assertEquals(State.CONNECTED, client.state());
		client.send("back").get(10, TimeUnit.SECONDS);
		assertEquals("back", take(server.messages));
	}

	@Test void openingAloneDoesNotResetTheWaitButAMessageDoes() throws Exception {
		client.start();
		for (long expected : new long[] {1_000, 2_000}) {
			take(heard.opens);
			Server.closeNormally(take(server.connections));
			assertEquals(Kind.CLOSED, take(heard.ends).kind());
			assertEquals(expected, clock.awaitTimer());
			clock.advance(expected);
		}
		take(heard.opens);
		var peer = take(server.connections);
		peer.send("welcome");
		take(heard.messages);
		Server.closeNormally(peer);
		take(heard.ends);
		assertEquals(1_000, clock.awaitTimer());
	}

	@Test void anAddressThatCannotBeMadeIsTriedAgain() throws Exception {
		path = null;
		client.start();
		assertEquals(new SocketEnd(Kind.FAILED, null, NO_ADDRESS), take(heard.ends));
		path = "/link";
		clock.advance(clock.awaitTimer());
		take(heard.opens);
		assertEquals(2, asked.get());
	}

	@Test void refreshingAsksForANewAddressAndDoesNotWait() throws Exception {
		client.start();
		take(heard.opens);
		take(server.connections).send("welcome");
		take(heard.messages);
		client.refresh(Duration.ofMillis(800));
		client.send("until then").get(10, TimeUnit.SECONDS);
		assertEquals("until then", take(server.messages));
		clock.advance(800);
		assertEquals(Kind.CLOSED_HERE, take(heard.ends).kind());
		take(heard.opens);
		assertEquals(State.CONNECTED, client.state());
		assertEquals(2, asked.get());
	}

	@Test void closingIsFinalAndLeavesNothingWaiting() throws Exception {
		client.start();
		take(heard.opens);
		client.close();
		client.close();
		assertEquals(Kind.CLOSED_HERE, take(heard.ends).kind());
		assertEquals(1000, take(server.closes).code());
		client.start();
		assertEquals(State.CLOSED, client.state());
		assertTrue(clock.waiting().isEmpty());
		assertEquals(1, asked.get());
	}

	@Test void closingWhileItOpensIsFinal() throws Exception {
		path = "/held";
		client.start();
		take(server.holding);
		client.close();
		assertEquals(Kind.CLOSED_HERE, take(heard.ends).kind());
		server.release.complete(null);
		take(server.closes);
		assertEquals(State.CLOSED, client.state());
		assertTrue(heard.opens.isEmpty());
		assertTrue(clock.waiting().isEmpty());
		assertEquals(1, asked.get());
	}

	@Test void closingWhileWaitingToRetryStopsIt() throws Exception {
		path = "/refused";
		client.start();
		take(heard.ends);
		clock.awaitTimer();
		client.close();
		assertTrue(clock.waiting().isEmpty());
	}

	@Test void nothingIsHeldForALaterConnection() {
		Throwable failure = assertThrows(ExecutionException.class,
			() -> client.send("early").get(10, TimeUnit.SECONDS)).getCause();
		assertInstanceOf(UnavailableException.class, failure);
	}
}
