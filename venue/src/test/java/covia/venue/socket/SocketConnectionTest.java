package covia.venue.socket;

import static covia.venue.socket.TestPeers.take;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.venue.socket.SocketEnd.Kind;
import covia.venue.socket.TestPeers.DeafServer;
import covia.venue.socket.TestPeers.Recorder;
import covia.venue.socket.TestPeers.Server;

/** One outbound WebSocket against a real server on loopback, on a clock the test moves. */
class SocketConnectionTest {

	private static final long PING = 1_000;

	private final ManualClock clock = new ManualClock();
	private final SocketSettings settings = SocketSettings.DEFAULT.withClock(clock).withPing(PING);
	private final Recorder heard = new Recorder();
	private Server server;

	@BeforeEach void start() { server = new Server(); }

	@AfterEach void stop() { server.close(); }

	private SocketConnection open(SocketSettings settings) throws Exception {
		return opened(SocketConnection.open(server.target("/link"), settings, heard));
	}

	private static SocketConnection opened(SocketConnection connection) throws Exception {
		connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
		return connection;
	}

	private static SocketEnd end(SocketConnection connection) throws Exception {
		return connection.ended().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	private static Throwable failure(CompletableFuture<?> future) {
		return assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS)).getCause();
	}

	@Test void carriesMessagesBothWaysWithItsHeaders() throws Exception {
		try (SocketConnection connection = open(settings)) {
			var peer = take(server.connections);
			assertEquals("t1", peer.header("X-Token"));
			assertTrue(connection.isOpen());
			connection.send("hello").get(10, TimeUnit.SECONDS);
			assertEquals("hello", take(server.messages));
			peer.send("world");
			assertEquals("world", take(heard.messages));
		}
	}

	@Test void targetsDoNotPrintTheirHeadersOrQuery() {
		String shown = new SocketTarget(URI.create("wss://peer.example/link?ticket=secret"),
			Map.of("Authorization", "secret")).toString();
		assertFalse(shown.contains("secret"), shown);
	}

	@Test void manySendsArriveWholeAndInOrder() throws Exception {
		try (SocketConnection connection = open(settings)) {
			List<CompletableFuture<Void>> sent = new ArrayList<>();
			for (int i = 0; i < 200; i++) sent.add(connection.send("message " + i));
			CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
			for (int i = 0; i < 200; i++) assertEquals("message " + i, take(server.messages));
		}
	}

	@Test void aRefusalGivesItsHttpStatus() throws Exception {
		SocketConnection connection = SocketConnection.open(server.target("/refused"), settings, heard);
		SocketEnd end = end(connection);
		assertEquals(Kind.REFUSED, end.kind());
		assertEquals(403, end.code());
		assertInstanceOf(UnavailableException.class, failure(connection.opened().toCompletableFuture()));
		assertEquals(end, take(heard.ends));
		assertEquals(0, clock.waiting().size());
	}

	/** The new address would be one nobody had checked. */
	@Test void aRedirectIsARefusalAndIsNotFollowed() throws Exception {
		SocketEnd end = end(SocketConnection.open(server.target("/moved"), settings, heard));
		assertEquals(Kind.REFUSED, end.kind(), end::reason);
		assertEquals(302, end.code());
		assertTrue(server.connections.isEmpty());
	}

	@Test void anAddressThatCannotBeOpenedFailsWithoutThrowing() throws Exception {
		SocketConnection connection = SocketConnection.open(
			new SocketTarget(URI.create("http://127.0.0.1/"), Map.of()), settings, heard);
		assertEquals(Kind.FAILED, end(connection).kind());
	}

	@Test void theOtherSideClosingGivesItsCodeAndReason() throws Exception {
		SocketConnection connection = open(settings);
		Server.close(take(server.connections), 4001, "moved");
		assertEquals(new SocketEnd(Kind.CLOSED, 4001, "moved"), end(connection));
		assertFalse(connection.isOpen());
		assertEquals(0, clock.waiting().size(), "no ping is left waiting");
	}

	@Test void closingTellsTheOtherSideAndHappensOnce() throws Exception {
		SocketConnection connection = open(settings);
		assertThrows(IllegalArgumentException.class, () -> connection.close(1001, ""));
		assertThrows(IllegalArgumentException.class, () -> connection.close(4000, "x".repeat(124)));
		assertTrue(connection.isOpen(), "a close that cannot be sent changes nothing");
		connection.close(4002, "done");
		connection.close();
		assertEquals(Kind.CLOSED_HERE, end(connection).kind());
		assertEquals(new Server.Close(4002, "done"), take(server.closes));
		assertInstanceOf(UnavailableException.class, failure(connection.send("late")));
		assertEquals(1, heard.ends.size());
		assertEquals(0, clock.waiting().size());
	}

	@Test void closingWhileItOpensEndsItAndLeavesNothingOpen() throws Exception {
		SocketConnection connection = SocketConnection.open(server.target("/held"), settings, heard);
		take(server.holding);
		connection.close();
		assertEquals(Kind.CLOSED_HERE, end(connection).kind());
		assertInstanceOf(UnavailableException.class, failure(connection.opened().toCompletableFuture()));
		server.release.complete(null);
		take(server.closes); // the server let it in, and it was dropped at once
		assertFalse(connection.isOpen());
		assertTrue(heard.opens.isEmpty());
		assertEquals(1, heard.ends.size());
		assertTrue(clock.waiting().isEmpty());
	}

	@Test void messagesUpToTheLimitAreTakenAndLongerOnesEndIt() throws Exception {
		SocketConnection connection = open(settings.withLimits(50_000, 1 << 20));
		var peer = take(server.connections);
		peer.send("x".repeat(50_000));
		assertEquals(50_000, take(heard.messages).length());
		peer.send("x".repeat(50_001));
		assertEquals(Kind.OVERSIZED, end(connection).kind());
		assertNull(heard.messages.poll());
	}

	@Test void binaryMessagesEndIt() throws Exception {
		SocketConnection connection = open(settings);
		take(server.connections).send(ByteBuffer.wrap(new byte[] {1}));
		assertEquals(new SocketEnd(Kind.FAILED, null, SocketConnection.BINARY), end(connection));
	}

	/** Reading stops while a message is handled, so no ping is answered and silence means nothing. */
	@Test void aSlowHandlerHoldsTheNextMessageAndIsNotSilence() throws Exception {
		CompletableFuture<Void> handled = new CompletableFuture<>();
		heard.handler = text -> handled;
		try (SocketConnection connection = open(settings)) {
			var peer = take(server.connections);
			peer.send("first");
			peer.send("second");
			assertEquals("first", take(heard.messages));
			for (int i = 0; i < 10; i++) clock.advance(PING);
			assertTrue(connection.isOpen());
			assertNull(heard.messages.poll());
			connection.send("still sending").get(10, TimeUnit.SECONDS);
			handled.complete(null);
			assertEquals("second", take(heard.messages));
		}
	}

	@Test void silenceEndsIt() throws Exception {
		try (DeafServer deaf = new DeafServer()) {
			SocketConnection connection = opened(SocketConnection.open(deaf.target(), settings, heard));
			clock.awaitTimer();
			int pings = 0;
			while (connection.isOpen()) {
				clock.advance(100 * PING); // late, as after the computer slept: pings count, not time
				pings++;
			}
			assertTrue(pings > 2, "ended at ping " + pings);
			assertEquals(Kind.SILENT, end(connection).kind());
			assertEquals(0, clock.waiting().size());
		}
	}

	@Test void tooMuchWaitingIsRefusedAndEndingFailsTheRest() throws Exception {
		try (DeafServer deaf = new DeafServer()) {
			SocketConnection connection = opened(SocketConnection.open(deaf.target(), settings.withLimits(1 << 20, 1_000), heard));
			// Far more than the operating system buffers, so it is never written
			CompletableFuture<Void> stuck = connection.send("x".repeat(64 << 20));
			Throwable refused = failure(connection.send("one more"));
			assertEquals(SocketConnection.QUEUE_FULL, assertInstanceOf(UnavailableException.class, refused).getMessage());
			assertFalse(stuck.isDone());
			connection.close();
			assertInstanceOf(UnavailableException.class, failure(stuck));
		}
	}

	@Test void aListenerFailureEndsItWithItsReason() throws Exception {
		heard.handler = text -> { throw new ResponseException("Not understood"); };
		SocketConnection connection = open(settings);
		take(server.connections).send("?");
		assertEquals(new SocketEnd(Kind.FAILED, null, "Not understood"), end(connection));
	}
}
