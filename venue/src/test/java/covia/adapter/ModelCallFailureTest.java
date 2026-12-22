package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.exception.UnavailableException;
import covia.grid.Job;
import covia.venue.Engine;
import covia.venue.TestEngine;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.model.chat.ChatModel;

/**
 * What a failed model call tells its caller (MODELS.md §5.3): it is sent once,
 * its {@code errorCode} says whether the provider got it, and {@code info}
 * holds what the provider answered. Each case calls a model operation against
 * a loopback stand-in for the provider.
 */
public class ModelCallFailureTest {

	private static final Engine ENGINE = TestEngine.ENGINE;
	private static final String MODEL = "stub-model";

	/** A failed call of {@code provider}'s operation, sent to {@code url}. The venue may dial any address. */
	private static Job fail(String provider, String url) {
		AMap<AString, ACell> input = Maps.of(Fields.MODEL, MODEL, "prompt", "hi", "maxTokens", 64, Fields.URL, url);
		if (!"ollama".equals(provider)) input = input.assoc(Strings.create("apiKey"), Strings.create("test-key"));
		Job job = ENGINE.jobs().invokeOperation("v/ops/langchain/" + provider, input, ENGINE.venueContext());
		assertThrows(JobFailedException.class, () -> job.awaitResult(20_000));
		return job;
	}

	private static void assertFailure(String code, AMap<AString, ACell> answered, String provider, Job job) {
		assertEquals(code, job.getErrorCode(), job.getErrorMessage());
		AMap<AString, ACell> info = Maps.of(Fields.PROVIDER, provider, Fields.MODEL, MODEL);
		assertEquals(info.merge(answered), job.getInfo(), job.getErrorMessage());
	}

	/** A provider that gives every request the same answer, and counts them. */
	private static final class Provider implements AutoCloseable {
		final HttpServer server;
		final AtomicInteger requests = new AtomicInteger();

		Provider(int status, String retryAfter, String body) throws IOException {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			server.createContext("/", exchange -> {
				requests.incrementAndGet();
				exchange.getRequestBody().readAllBytes();
				if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
				byte[] answer = body.getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(status, answer.length);
				try (exchange; var out = exchange.getResponseBody()) {
					out.write(answer);
				}
			});
			server.start();
		}

		String url() {
			return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
		}

		@Override public void close() {
			server.stop(0);
		}
	}

	/** What a {@link Listener} does with a connection it has accepted. */
	@FunctionalInterface
	private interface Handler {
		void handle(Socket connection) throws IOException;
	}

	/** A listener below HTTP, for connections that break. Counts the connections made. */
	private static final class Listener implements AutoCloseable {
		final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		final AtomicInteger connections = new AtomicInteger();

		Listener(Handler handler) throws IOException {
			Thread.ofVirtual().start(() -> {
				while (!socket.isClosed()) {
					try (Socket connection = socket.accept()) {
						connections.incrementAndGet();
						handler.handle(connection);
					} catch (IOException closed) {
						// The test closed the listener, or the client went first
					}
				}
			});
		}

		String url(String scheme) {
			return scheme + "://127.0.0.1:" + socket.getLocalPort() + "/v1";
		}

		@Override public void close() throws IOException {
			socket.close();
		}
	}

	/** Reads the head of a request and whatever of its body came with it. */
	private static void readRequest(Socket connection) throws IOException {
		InputStream in = connection.getInputStream();
		StringBuilder head = new StringBuilder();
		int b;
		while (head.indexOf("\r\n\r\n") < 0 && (b = in.read()) >= 0) head.append((char) b);
		in.read(new byte[8192]);
	}

	@Test
	public void aServerErrorIsSentOnce() throws Exception {
		for (String provider : new String[] {"openai", "openrouter", "anthropic", "ollama"}) {
			try (Provider stub = new Provider(500, null, "{\"error\":{\"message\":\"broken\"}}")) {
				Job job = fail(provider, stub.url());
				assertFailure(LangChainAdapter.PROVIDER_ERROR, Maps.of(Fields.HTTP_STATUS, 500), provider, job);
				assertEquals(1, stub.requests.get(), "requests the provider got");
			}
		}
	}

	@Test
	public void aConnectionDroppedAfterTheRequestIsSentOnceAndSaysItMayHaveRun() throws Exception {
		for (String provider : new String[] {"openai", "anthropic", "ollama"}) {
			try (Listener stub = new Listener(ModelCallFailureTest::readRequest)) {
				Job job = fail(provider, stub.url("http"));
				assertFailure(LangChainAdapter.NO_RESPONSE, Maps.empty(), provider, job);
				assertEquals(LangChainAdapter.PROVIDER_CONNECTION_LOST.formatted(provider, MODEL), job.getErrorMessage());
				assertEquals(1, stub.connections.get(), "connections the provider got");
			}
		}
	}

	@Test
	public void aCallThatNeverConnectsSaysNothingWasSent() throws Exception {
		for (String provider : new String[] {"openai", "anthropic", "ollama"}) {
			int closed;
			try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
				closed = socket.getLocalPort();
			}
			assertFailure(LangChainAdapter.NOT_SENT, Maps.empty(), provider, fail(provider, "http://127.0.0.1:" + closed + "/v1"));
		}
	}

	@Test
	public void aFailedTlsHandshakeSaysNothingWasSent() throws Exception {
		// One that answers in plain text, and one that closes at once
		Handler plain = connection -> {
			connection.getInputStream().read(new byte[8192]);
			connection.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
		};
		Handler closes = connection -> connection.getInputStream().read(new byte[8192]);
		for (Handler handler : new Handler[] {plain, closes}) {
			try (Listener stub = new Listener(handler)) {
				Job job = fail("openai", stub.url("https"));
				assertFailure(LangChainAdapter.NOT_SENT, Maps.empty(), "openai", job);
				assertEquals(LangChainAdapter.PROVIDER_UNREACHABLE.formatted("openai", MODEL), job.getErrorMessage());
			}
		}
	}

	/** Both arrive as langchain4j's timeout, and only one may have run. */
	@Test
	public void aTimeoutToConnectIsNotATimeoutToAnswer() {
		var connecting = LangChainAdapter.providerFailure("openai", MODEL, false, null,
			new TimeoutException(new HttpConnectTimeoutException("connect")));
		var answering = LangChainAdapter.providerFailure("openai", MODEL, false, null,
			new TimeoutException(new HttpTimeoutException("read")));
		assertEquals(LangChainAdapter.NOT_SENT, assertInstanceOf(UnavailableException.class, connecting).failureCode());
		assertEquals(LangChainAdapter.PROVIDER_UNREACHABLE.formatted("openai", MODEL), connecting.getMessage());
		assertEquals(LangChainAdapter.NO_RESPONSE, assertInstanceOf(UnavailableException.class, answering).failureCode());
	}

	@Test
	public void aProviderThatNeverAnswersGetsOneRequest() throws Exception {
		Duration timeout = Duration.ofMillis(200);
		try (Listener stub = new Listener(connection -> connection.getInputStream().transferTo(java.io.OutputStream.nullOutputStream()))) {
			String url = stub.url("http");
			var none = LangChainAdapter.ModelTuning.NONE;
			var bounded = LangChainAdapter.extractTuning(Maps.of("maxTokens", 64), Maps.empty());
			ChatModel[] models = {
				LangChainAdapter.buildOpenAiModel("test-key", url, MODEL, timeout, none),
				LangChainAdapter.buildAnthropicModel("test-key", url, MODEL, timeout, bounded),
				LangChainAdapter.buildOllamaModel(url, MODEL, timeout, none)};
			for (int i = 0; i < models.length; i++) {
				ChatModel model = models[i];
				assertThrows(TimeoutException.class, () -> model.chat("hi"));
				assertEquals(i + 1, stub.connections.get(), "one connection for each call");
			}
		}
	}

	@Test
	public void whatTheProviderAnsweredIsInInfo() throws Exception {
		for (String provider : new String[] {"openai", "openrouter", "anthropic"}) {
			try (Provider stub = new Provider(402, null, "{\"error\":{\"code\":\"example_code\",\"message\":\"no credit\"}}")) {
				assertFailure(LangChainAdapter.PROVIDER_ERROR,
					Maps.of(Fields.HTTP_STATUS, 402, Fields.PROVIDER_CODE, "example_code"), provider, fail(provider, stub.url()));
			}
			// A number for a code, and detail beside the message
			String metadata = "{\"resetsAt\":\"2026-12-23T00:00:00Z\",\"limits\":[1,2.5]}";
			try (Provider stub = new Provider(402, null,
					"{\"error\":{\"code\":402,\"message\":\"no credit\",\"metadata\":" + metadata + "}}")) {
				assertFailure(LangChainAdapter.PROVIDER_ERROR, Maps.of(Fields.HTTP_STATUS, 402, Fields.PROVIDER_CODE, 402,
					Fields.PROVIDER_METADATA, convex.core.util.JSON.parse(metadata)), provider, fail(provider, stub.url()));
			}
			// Anthropic's form names the error by its type
			try (Provider stub = new Provider(429, "30",
					"{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}")) {
				assertFailure(LangChainAdapter.PROVIDER_ERROR, Maps.of(Fields.HTTP_STATUS, 429,
					Fields.PROVIDER_CODE, "rate_limit_error", Fields.RETRY_AFTER, 30), provider, fail(provider, stub.url()));
			}
		}
	}

	@Test
	public void anAnswerThatIsNotJsonGivesItsStatus() throws Exception {
		try (Provider stub = new Provider(502, "soon", "<html>Bad gateway</html>")) {
			assertFailure(LangChainAdapter.PROVIDER_ERROR, Maps.of(Fields.HTTP_STATUS, 502), "openai", fail("openai", stub.url()));
		}
	}

	/** The provider answered, so its connection was not lost: the answer is what is wrong. */
	@Test
	public void anAnswerThatCannotBeReadIsNotALostConnection() throws Exception {
		for (String provider : new String[] {"openai", "anthropic", "ollama"}) {
			for (String body : new String[] {"<html>Welcome</html>", "", "{\"choices\":[{\"mess", "[1]"}) {
				try (Provider stub = new Provider(200, null, body)) {
					Job job = fail(provider, stub.url());
					assertEquals(LangChainAdapter.MALFORMED_RESPONSE.formatted(provider, MODEL), job.getErrorMessage(), body);
					assertNull(job.getErrorCode(), provider + " " + body);
				}
			}
		}
	}

	@Test
	public void anAnswerHoldingOnlyAnErrorIsNoAnswer() throws Exception {
		for (String provider : new String[] {"openai", "anthropic", "ollama"}) {
			for (String body : new String[] {"{\"error\":\"overloaded\"}", "{\"error\":{\"message\":\"overloaded\"}}", "{}"}) {
				try (Provider stub = new Provider(200, null, body)) {
					Job job = fail(provider, stub.url());
					// Ollama's own errors are strings, and langchain4j reads nothing else there
					String expected = "ollama".equals(provider) && body.contains("message")
						? LangChainAdapter.MALFORMED_RESPONSE.formatted(provider, MODEL)
						: ProviderStop.NO_ANSWER.formatted(provider, MODEL, "");
					assertEquals(expected, job.getErrorMessage(), provider + " " + body);
					assertNull(job.getErrorCode(), provider + " " + body);
				}
			}
		}
	}

	@Test
	public void aFailureBeforeTheCallHasNoCode() {
		Job job = ENGINE.jobs().invokeOperation("v/ops/langchain/openai",
			Maps.of(Fields.MODEL, MODEL, "prompt", "hi", "temperature", "warm"), ENGINE.venueContext());
		assertThrows(JobFailedException.class, () -> job.awaitResult(5_000));
		assertNull(job.getErrorCode());
	}
}
