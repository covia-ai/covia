package covia.venue.socket;

import static covia.venue.socket.TestPeers.take;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import covia.exception.ResponseException;
import covia.venue.socket.SocketEnd.Kind;
import covia.venue.socket.TestPeers.Recorder;
import io.javalin.Javalin;

/** A WebSocket served to another side, kept as one opened from here is. */
class ServedSocketTest {

	private static final long PING = 1_000;

	private final ManualClock clock = new ManualClock();
	private final Recorder served = new Recorder();
	private final Recorder client = new Recorder();
	private final BlockingQueue<String> tokens = new LinkedBlockingQueue<>();
	private final HttpClient deaf = HttpClient.newHttpClient();
	private Javalin app;

	@BeforeEach void start() {
		SocketSettings settings = SocketSettings.DEFAULT.withClock(clock).withPing(PING).withLimits(100, 1_000);
		app = TestPeers.serve(config -> {
			config.routes.ws("/link", ws -> SocketConnection.serve(ws, settings, opening -> {
				tokens.add(String.valueOf(opening.header("X-Token")));
				return served;
			}));
		});
	}

	@AfterEach void stop() {
		deaf.shutdownNow();
		app.stop();
	}

	private URI address() { return URI.create("ws://127.0.0.1:" + app.port() + "/link"); }

	private SocketConnection open() throws Exception {
		SocketConnection connection = SocketConnection.open(
			new SocketTarget(address(), Map.of("X-Token", "t1"), List.of("test.v1")),
			SocketSettings.DEFAULT.withPing(1_000_000), client);
		connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
		return connection;
	}

	/** Opens a socket that says it is open and then reads nothing, so it answers no ping. */
	private WebSocket openDeaf() throws Exception {
		return deaf.newWebSocketBuilder().buildAsync(address(), new WebSocket.Listener() {
			@Override public void onOpen(WebSocket ws) {}
		}).get(10, TimeUnit.SECONDS);
	}

	@Test void carriesMessagesBothWays() throws Exception {
		try (SocketConnection connection = open()) {
			SocketConnection peer = take(served.opens);
			assertEquals("t1", take(tokens));
			assertEquals("test.v1", connection.protocol());
			assertEquals("test.v1", peer.protocol());
			connection.send("hello").get(10, TimeUnit.SECONDS);
			assertEquals("hello", take(served.messages));
			peer.send("world").get(10, TimeUnit.SECONDS);
			assertEquals("world", take(client.messages));
		}
		assertEquals(Kind.CLOSED, take(served.ends).kind());
	}

	@Test void manyMessagesArriveInOrderBothWays() throws Exception {
		try (SocketConnection connection = open()) {
			SocketConnection peer = take(served.opens);
			List<String> sent = new ArrayList<>();
			for (int i = 0; i < 200; i++) {
				sent.add("m" + i);
				connection.send("m" + i).get(10, TimeUnit.SECONDS);
				peer.send("m" + i).get(10, TimeUnit.SECONDS);
			}
			for (String message : sent) {
				assertEquals(message, take(served.messages));
				assertEquals(message, take(client.messages));
			}
		}
	}

	@Test void aSlowHandlerHoldsTheNextMessageAndIsNotSilence() throws Exception {
		CompletableFuture<Void> first = new CompletableFuture<>();
		served.handler = text -> text.equals("one") ? first : CompletableFuture.completedFuture(null);
		try (SocketConnection connection = open()) {
			SocketConnection peer = take(served.opens);
			connection.send("one").get(10, TimeUnit.SECONDS);
			connection.send("two").get(10, TimeUnit.SECONDS);
			assertEquals("one", take(served.messages));
			for (int i = 0; i < 5; i++) clock.advance(PING);
			assertTrue(peer.isOpen());
			assertTrue(served.messages.isEmpty());
			first.complete(null);
			assertEquals("two", take(served.messages));
		}
	}

	@Test void closingGivesTheOtherSideItsCodeAndReason() throws Exception {
		open();
		take(served.opens).close(4001, "Enough");
		assertEquals(Kind.CLOSED_HERE, take(served.ends).kind());
		assertEquals(new SocketEnd(Kind.CLOSED, 4001, "Enough"), take(client.ends));
	}

	@Test void aMessageOverTheLimitEndsIt() throws Exception {
		SocketConnection connection = open();
		connection.send("x".repeat(100));
		assertEquals(100, take(served.messages).length());
		connection.send("x".repeat(101));
		assertEquals(Kind.OVERSIZED, take(served.ends).kind());
		take(client.ends);

		// Past the server's own limit, which counts bytes
		open().send("x".repeat(1_000));
		assertEquals(Kind.OVERSIZED, take(served.ends).kind());
	}

	@Test void aBinaryMessageEndsIt() throws Exception {
		openDeaf().sendBinary(ByteBuffer.wrap(new byte[] {1}), true);
		assertEquals(Kind.FAILED, take(served.ends).kind());
	}

	@Test void silenceEndsIt() throws Exception {
		openDeaf();
		take(served.opens).opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
		clock.advance(PING);
		clock.advance(PING);
		assertTrue(served.ends.isEmpty());
		clock.advance(PING);
		assertEquals(Kind.SILENT, take(served.ends).kind());
	}

	@Test void aConnectionThatBreaksEndsIt() throws Exception {
		WebSocket ws = openDeaf();
		take(served.opens);
		ws.abort();
		assertEquals(Kind.FAILED, take(served.ends).kind());
	}

	@Test void aListenerFailureEndsItWithItsReason() throws Exception {
		served.handler = text -> { throw new ResponseException("Not understood"); };
		open().send("odd");
		assertEquals(new SocketEnd(Kind.FAILED, null, "Not understood"), take(served.ends));
		take(client.ends);
	}
}
