package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.management.HotSpotDiagnosticMXBean;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.venue.Engine;
import covia.venue.TestEngine;

/**
 * A model call leaves nothing running once it is over, however it ended
 * (MODELS.md §5.3). A JDK client is known by its thread, which lives as long as
 * the client does and has a name no other client's has. That thread is virtual
 * by default on Java 27, so it is looked for in a thread dump, which lists every
 * thread. Isolated, since a client that another test makes meanwhile would count
 * as this one's.
 */
@Isolated
public class ModelConnectionsTest {
	private static final Engine ENGINE = TestEngine.ENGINE;
	private static final int WAIT_MS = 20_000;

	private static final String DOCUMENT = """
		{"id":"x","object":"chat.completion","model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}""";
	private static final String STREAM = """
		data: {"id":"x","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}

		data: [DONE]

		""";
	/** Anthropic's format marks the end of a reply, so its model waits for no more. */
	private static final String MARKED_STREAM = """
		event: message_start
		data: {"type":"message_start","message":{"id":"x","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"usage":{"input_tokens":1,"output_tokens":1}}}

		event: content_block_start
		data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

		event: content_block_delta
		data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}

		event: content_block_stop
		data: {"type":"content_block_stop","index":0}

		event: message_delta
		data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}

		event: message_stop
		data: {"type":"message_stop"}

		""";
	private static final String NO_STREAMING = """
		{"error":{"message":"streaming is not available","param":"stream"}}""";

	private static final Pattern CLIENT_THREAD = Pattern.compile("HttpClient-\\d+-SelectorManager");
	private static final HotSpotDiagnosticMXBean DIAGNOSTICS = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
	private static final AtomicInteger DUMPS = new AtomicInteger();

	@TempDir
	static Path dumps;

	/** The names of the threads of the JDK clients that are alive, platform and virtual. */
	private static Set<String> clientThreads() throws IOException {
		// The JVM writes a dump only to a file that is not there yet
		Path dump = dumps.resolve("threads-" + DUMPS.incrementAndGet() + ".txt").toAbsolutePath();
		DIAGNOSTICS.dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
		Set<String> names = CLIENT_THREAD.matcher(Files.readString(dump)).results()
			.map(MatchResult::group).collect(Collectors.toSet());
		Files.delete(dump);
		return names;
	}

	/** A provider that notes which clients are alive as it is asked. */
	private static final class Provider implements AutoCloseable {
		final Set<String> clients = ConcurrentHashMap.newKeySet();
		final CountDownLatch asked = new CountDownLatch(1);
		private final Set<String> before = clientThreads();
		private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);

		Provider(HttpHandler answer) throws IOException {
			server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
			server.createContext("/", exchange -> {
				Set<String> now = clientThreads();
				now.removeAll(before);
				clients.addAll(now);
				asked.countDown();
				try (exchange) {
					answer.handle(exchange);
				}
			});
			server.start();
		}

		Job ask(String provider) {
			return ENGINE.jobs().invokeOperation("v/ops/langchain/" + provider, Maps.of(Fields.MODEL, "m", "prompt", "hi",
				"apiKey", "test-key", Fields.URL, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"), ENGINE.venueContext());
		}

		void assertNothingLeft() throws Exception {
			assertFalse(clients.isEmpty(), "the provider was asked, so a client was running");
			Set<String> left = clientThreads();
			left.retainAll(clients);
			// Checked ever more rarely: garbage collection also ends a client nobody closed, and dumps make garbage
			for (long pause = 10; !left.isEmpty() && pause < WAIT_MS; pause *= 2) {
				Thread.sleep(pause);
				left.retainAll(clientThreads());
			}
			assertEquals(Set.of(), left, "clients still running");
		}

		@Override public void close() {
			server.stop(0);
		}
	}

	private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", type);
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}

	private static void assertAnswers(String name, HttpHandler answer) throws Exception {
		try (Provider provider = new Provider(answer)) {
			assertHello(provider.ask(name));
			provider.assertNothingLeft();
		}
	}

	private static void assertHello(Job job) {
		ACell reply = job.awaitResult(WAIT_MS);
		assertEquals("hello", String.valueOf((Object) RT.getIn(reply, "response")));
	}

	@Test
	public void aStreamedReplyLeavesNothing() throws Exception {
		assertAnswers("openai", exchange -> send(exchange, 200, "text/event-stream", STREAM));
	}

	/** The reply is complete once the provider says so, whether or not it closes the stream. */
	@Test
	public void aStreamHeldOpenAfterTheReplyLeavesNothing() throws Exception {
		CountDownLatch over = new CountDownLatch(1);
		try {
			assertAnswers("anthropic", exchange -> {
				exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
				exchange.sendResponseHeaders(200, 0);
				exchange.getResponseBody().write(MARKED_STREAM.getBytes(StandardCharsets.UTF_8));
				exchange.getResponseBody().flush();
				hold(over);
			});
		} finally {
			over.countDown();
		}
	}

	@Test
	public void aDocumentForAStreamLeavesNothing() throws Exception {
		assertAnswers("openai", exchange -> send(exchange, 200, "application/json", DOCUMENT));
	}

	@Test
	public void aReplyAskedForUnstreamedLeavesNothing() throws Exception {
		assertAnswers("openai", exchange -> {
			boolean streamed = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
				.matches("(?s).*\"stream\"\\s*:\\s*true.*");
			send(exchange, streamed ? 400 : 200, "application/json", streamed ? NO_STREAMING : DOCUMENT);
		});
	}

	@Test
	public void aFailedCallLeavesNothing() throws Exception {
		try (Provider provider = new Provider(exchange -> send(exchange, 500, "application/json", "{\"error\":{\"message\":\"broken\"}}"))) {
			Job job = provider.ask("openai");
			assertThrows(JobFailedException.class, () -> job.awaitResult(WAIT_MS));
			provider.assertNothingLeft();
		}
	}

	@Test
	public void aCancelledCallLeavesNothing() throws Exception {
		CountDownLatch over = new CountDownLatch(1);
		try (Provider provider = new Provider(exchange -> hold(over))) {
			Job job = provider.ask("openai");
			assertTrue(provider.asked.await(WAIT_MS, TimeUnit.MILLISECONDS));
			job.cancel();
			provider.assertNothingLeft();
		} finally {
			over.countDown();
		}
	}

	private static void hold(CountDownLatch over) {
		try {
			over.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
