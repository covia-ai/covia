package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.exception.CoviaException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;

/**
 * A provider's stream becomes the reply an unstreamed call would have given,
 * and one that ends early, fails or is abandoned never passes for a whole
 * reply (MODELS.md §5.3). Each provider is a socket that sends the bytes the
 * real one does.
 */
public class StreamedChatModelTest {
	private static final int WAIT_S = 10;

	/** What a provider does with one request once it has read it. */
	@FunctionalInterface
	private interface Script {
		void run(Provider provider) throws Exception;
	}

	/** One connection's worth of a provider, on a socket so that the test controls every byte and sees the close. */
	private static final class Provider implements AutoCloseable {
		private final ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
		final List<String> requests = new CopyOnWriteArrayList<>();
		final CompletableFuture<Void> asked = new CompletableFuture<>();
		/** Completes when the venue has closed its end. */
		final CompletableFuture<Void> closed = new CompletableFuture<>();
		private Socket socket;

		Provider(Script script) throws IOException {
			Thread.ofVirtual().start(() -> {
				while (!server.isClosed()) {
					try (Socket accepted = server.accept()) {
						socket = accepted;
						requests.add(readRequest());
						asked.complete(null);
						script.run(this);
					} catch (IOException e) {
						// The venue closed its end, which is what some tests are about
					} catch (Exception e) {
						throw new AssertionError(e);
					}
				}
			});
		}

		private String readRequest() throws IOException {
			var in = socket.getInputStream();
			StringBuilder head = new StringBuilder();
			while (head.indexOf("\r\n\r\n") < 0) head.append((char) in.read());
			var length = java.util.regex.Pattern.compile("(?i)content-length: (\\d+)").matcher(head);
			assertTrue(length.find(), head.toString());
			return new String(in.readNBytes(Integer.parseInt(length.group(1))), StandardCharsets.UTF_8);
		}

		void send(String bytes) throws IOException {
			socket.getOutputStream().write(bytes.getBytes(StandardCharsets.UTF_8));
			socket.getOutputStream().flush();
		}

		void head(String status, String type) throws IOException {
			send("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nConnection: close\r\n\r\n");
		}

		void events(String events) throws IOException {
			head("200 OK", "text/event-stream");
			send(events);
		}

		/** Holds the connection open until the venue closes it. */
		void awaitClose() {
			try {
				while (socket.getInputStream().read() >= 0) { /* nothing more is asked */ }
			} catch (IOException e) {
				// reset: closed all the same
			}
			closed.complete(null);
		}

		String url(String path) { return "http://127.0.0.1:" + server.getLocalPort() + path; }

		@Override public void close() throws IOException { server.close(); }
	}

	// ========== What each provider sends ==========

	private static String named(String... json) {
		StringBuilder out = new StringBuilder();
		for (String data : json) {
			out.append("event: ").append(String.valueOf((Object) RT.getIn(JSON.parse(data), "type"))).append("\ndata: ").append(data).append("\n\n");
		}
		return out.toString();
	}

	private static String data(String... json) {
		StringBuilder out = new StringBuilder();
		for (String data : json) out.append("data: ").append(data).append("\n\n");
		return out.toString();
	}

	private static final String CLAUDE_START = """
		{"type":"message_start","message":{"id":"msg","type":"message","role":"assistant","model":"claude","content":[],"stop_reason":null,"usage":{"input_tokens":10,"output_tokens":1,"cache_creation_input_tokens":12,"cache_creation":{"ephemeral_5m_input_tokens":0,"ephemeral_1h_input_tokens":12}}}}""";
	private static final String CLAUDE_TEXT_START = """
		{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""";
	private static final String CLAUDE_STOP = "{\"type\":\"message_stop\"}";

	private static String claudeText(String text) {
		return "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"" + text + "\"}}";
	}
	private static String claudeBlockStop(int index) {
		return "{\"type\":\"content_block_stop\",\"index\":" + index + "}";
	}
	private static String claudeEnd(String reason) {
		return "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + reason + "\"},\"usage\":{\"output_tokens\":7}}";
	}
	private static String gpt(String delta, String finish) {
		return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt\",\"choices\":[{\"index\":0,\"delta\":"
			+ delta + ",\"finish_reason\":" + finish + "}]}";
	}
	private static final String GPT_USAGE = """
		{"id":"c","object":"chat.completion.chunk","created":1,"model":"gpt","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}""";

	// ========== Calls ==========

	private static final AVector<ACell> HELLO = Vectors.of(Maps.of("role", "user", "content", "hello"));

	private static StreamedChatModel anthropic(Provider provider) {
		return LangChainAdapter.buildAnthropicModel("key", provider.url("/v1/"), "claude", Duration.ofSeconds(5),
			LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\":100}")));
	}

	private static StreamedChatModel openAi(Provider provider) {
		return LangChainAdapter.buildOpenAiModel("key", provider.url("/v1"), "gpt", Duration.ofSeconds(5),
			LangChainAdapter.ModelTuning.NONE);
	}

	private static ACell call(String provider, String model, StreamedChatModel chat, ACell tools) {
		return LangChainAdapter.callModel(provider, model, chat, HELLO, RT.ensureVector(tools), null, java.util.Set.of());
	}

	private static ACell anthropicReply(Provider provider) {
		return call("anthropic", "claude", anthropic(provider), null);
	}

	private static ACell openAiReply(Provider provider) {
		return call("openai", "gpt", openAi(provider), null);
	}

	private static void assertText(String expected, ACell reply) {
		assertEquals(expected, String.valueOf(RT.getIn(reply, "content")), String.valueOf(reply));
	}

	// ========== Whole replies ==========

	@Test
	void anAnthropicStreamGivesTheReplyWithItsCountsAndReason() throws Exception {
		try (Provider provider = new Provider(p -> p.events(named(CLAUDE_START, CLAUDE_TEXT_START, claudeText("Hel"),
				claudeText("lo"), claudeBlockStop(0), claudeEnd("end_turn"), CLAUDE_STOP)))) {
			ACell reply = anthropicReply(provider);
			assertText("Hello", reply);
			assertEquals(10L, RT.ensureLong(RT.getIn(reply, "tokens", "input")).longValue(), reply.toString());
			assertEquals(7L, RT.ensureLong(RT.getIn(reply, "tokens", "output")).longValue(), reply.toString());
			assertEquals(12L, RT.ensureLong(RT.getIn(reply, "tokens", "cacheWrite1h")).longValue(), reply.toString());
			assertEquals("true", String.valueOf(RT.getIn(JSON.parse(provider.requests.get(0)), "stream")));
		}
	}

	@Test
	void anAnthropicToolCallArrivesWhole() throws Exception {
		try (Provider provider = new Provider(p -> p.events(named(CLAUDE_START,
				"{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\",\"name\":\"lookup\",\"input\":{}}}",
				"{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"a\\\":\"}}",
				"{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"1}\"}}",
				claudeBlockStop(0), claudeEnd("tool_use"), CLAUDE_STOP)))) {
			ACell reply = call("anthropic", "claude", anthropic(provider),
				JSON.parse("[{\"name\":\"lookup\",\"description\":\"Look up data\"}]"));
			assertEquals("lookup", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "name")), reply.toString());
			assertTrue(String.valueOf(RT.getIn(reply, "toolCalls", 0L, "arguments")).contains("1"), reply.toString());
		}
	}

	@Test
	void anOpenAiStreamGivesTheReplyWithItsCounts() throws Exception {
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"role\":\"assistant\",\"content\":\"Hel\"}", "null"),
				gpt("{\"content\":\"lo\"}", "null"), gpt("{}", "\"stop\""), GPT_USAGE, "[DONE]")))) {
			ACell reply = openAiReply(provider);
			assertText("Hello", reply);
			assertEquals(3L, RT.ensureLong(RT.getIn(reply, "tokens", "input")).longValue(), reply.toString());
			assertEquals(4L, RT.ensureLong(RT.getIn(reply, "tokens", "output")).longValue(), reply.toString());
		}
	}

	/** Several endpoints of OpenAI's format end the stream without its last marker, or give no reason. */
	@Test
	void eitherAReasonOrTheMarkerEndsAnOpenAiReply() throws Exception {
		for (String end : List.of(data(gpt("{}", "\"stop\"")), data("[DONE]"))) {
			try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"Hello\"}", "null")) + end))) {
				assertText("Hello", openAiReply(provider));
			}
		}
	}

	@Test
	void anOllamaStreamGivesTheReply() throws Exception {
		try (Provider provider = new Provider(p -> {
			p.head("200 OK", "application/x-ndjson");
			p.send("{\"model\":\"q\",\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n");
			p.send("{\"model\":\"q\",\"message\":{\"role\":\"assistant\",\"content\":\"lo\"},\"done\":false}\n");
			p.send("{\"model\":\"q\",\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":3,\"eval_count\":4}\n");
		})) {
			assertText("Hello", call("ollama", "q", ollama(provider), null));
		}
	}

	private static StreamedChatModel ollama(Provider provider) {
		return LangChainAdapter.buildOllamaModel(provider.url(""), "q", Duration.ofSeconds(5), LangChainAdapter.ModelTuning.NONE);
	}

	/** An endpoint that knows no streaming answers with the whole document, which is read as it is, without asking again. */
	@Test
	void aWholeDocumentIsTheReply() throws Exception {
		try (Provider provider = new Provider(p -> {
			p.head("200 OK", "application/json");
			p.send("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt\",\"choices\":[{\"index\":0,"
				+ "\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}");
		})) {
			assertText("Hello", openAiReply(provider));
			assertEquals(1, provider.requests.size());
		}
	}

	/** Mistral's API has no stream_options and checks what it is sent; the words in a message stay. */
	@Test
	void streamOptionsAreLeftOutWhereTheProviderHasNone() throws Exception {
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"ok\"}", "\"stop\""), "[DONE]")))) {
			String said = "why does \"stream_options\":{\"a\":1} fail?";
			for (boolean strip : List.of(false, true)) {
				ModelHttpClientBuilder http = new ModelHttpClientBuilder(r -> {});
				if (strip) http.withoutStreamOptions();
				dev.langchain4j.model.openai.OpenAiStreamingChatModel streaming =
					dev.langchain4j.model.openai.OpenAiStreamingChatModel.builder().httpClientBuilder(http)
						.apiKey("key").baseUrl(provider.url("/v1")).modelName("m").build();
				new StreamedChatModel(streaming, null, http::newCall).chat(said);
				ACell sent = JSON.parse(provider.requests.getLast());
				assertEquals(strip, RT.getIn(sent, "stream_options") == null, sent.toString());
				assertEquals("true", String.valueOf(RT.getIn(sent, "stream")));
				assertEquals(said, RT.getIn(sent, "messages", 0L, "content").toString());
			}
		}
	}

	/** OpenAI refuses to stream some models for an organisation it has not verified, and answers them unstreamed. */
	@Test
	void aProviderThatRefusesToStreamIsAskedUnstreamed() throws Exception {
		for (String param : List.of("stream", "messages")) {
			List<String> asked;
			try (Provider provider = new Provider(p -> {
				if (JSON.parse(p.requests.getLast()) instanceof ACell sent && String.valueOf(RT.getIn(sent, "stream")).equals("true")) {
					p.head("400 Bad Request", "application/json");
					p.send("{\"error\":{\"message\":\"Your organization must be verified to stream this model.\","
						+ "\"type\":\"invalid_request_error\",\"param\":\"" + param + "\",\"code\":\"unsupported_value\"}}");
				} else {
					p.head("200 OK", "application/json");
					p.send("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt\",\"choices\":[{\"index\":0,"
						+ "\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}");
				}
			})) {
				asked = provider.requests;
				StreamedChatModel chat = LangChainAdapter.buildOpenAiModel("key", provider.url("/v1"), "gpt", Duration.ofSeconds(5),
					LangChainAdapter.extractTuning(JSON.parse("{\"temperature\":0.5,\"providerOptions\":{\"seed\":7}}")));
				if (param.equals("messages")) {
					assertInstanceOf(ResponseException.class, failure("openai", "gpt", chat));
					assertEquals(1, asked.size(), "any other refusal is final");
					continue;
				}
				assertText("Hello", call("openai", "gpt", chat, null));
			}
			assertEquals(2, asked.size());
			ACell second = JSON.parse(asked.get(1));
			assertEquals("0.5", String.valueOf(RT.getIn(second, "temperature")), second.toString());
			assertEquals("7", String.valueOf(RT.getIn(second, "seed")), second.toString());
			assertEquals(RT.getIn(JSON.parse(asked.get(0)), "messages"), RT.getIn(second, "messages"));
		}
	}

	// ========== Replies that never became whole ==========

	/** OpenRouter reports an error beside the last chunk's other fields. */
	@Test
	void anErrorBesideAChunksFieldsIsAnError() throws Exception {
		String chunk = gpt("{\"content\":\"\"}", "\"error\"").replaceFirst("\\{",
			"{\"error\":{\"code\":\"server_error\",\"message\":\"Provider disconnected\"},");
		String last = chunk.replace("{\"error\":{\"code\":\"server_error\",\"message\":\"Provider disconnected\"},", "{")
			.replaceFirst("}$", ",\"error\":{\"code\":\"server_error\",\"message\":\"Provider disconnected\"}}");
		for (String error : List.of(chunk, last)) {
			try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"Hel\"}", "null"), error, "[DONE]")))) {
				Throwable failure = failure("openrouter", "gpt", openAi(provider));
				assertTrue(failure.getMessage().contains("Provider disconnected"), failure.getMessage());
				assertEquals(LangChainAdapter.PROVIDER_ERROR, ((CoviaException) failure).failureCode());
			}
		}
		// A reply may be about errors
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"{\\\"error\\\":1}\"}", "\"stop\""), "[DONE]")))) {
			assertText("{\"error\":1}", openAiReply(provider));
		}
	}

	@Test
	void aStreamWithNoEventsIsNoResponse() throws Exception {
		for (String nothing : List.of("", ": keep-alive\n\n")) {
			try (Provider provider = new Provider(p -> p.events(nothing))) {
				CoviaException failure = (CoviaException) failure("openai", "gpt", openAi(provider));
				assertEquals(LangChainAdapter.NO_RESPONSE, failure.failureCode(), failure.getMessage());
			}
		}
	}

	/** The check of an Ollama model's abilities is not a model call: it gives up by itself. */
	@Test
	void anOllamaThatNeverAnswersIsGivenUpOn() throws Exception {
		try (Provider provider = new Provider(Provider::awaitClose)) {
			assertNull(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(WAIT_S), () ->
				LangChainAdapter.ollamaModelCapabilities(covia.venue.TestEngine.ENGINE,
					covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("ollama-probe")), provider.url(""), true, "q")));
			assertTrue(provider.asked.isDone(), "it was asked");
		}
	}


	private static Throwable failure(String provider, String model, StreamedChatModel chat) {
		RuntimeException thrown = assertThrows(RuntimeException.class, () -> chat.chat("hello"));
		return LangChainAdapter.providerFailure(provider, model, true, null, thrown);
	}

	private static void assertCutShort(String provider, String model, StreamedChatModel chat) {
		Throwable failure = failure(provider, model, chat);
		assertInstanceOf(UnavailableException.class, failure, String.valueOf(failure));
		assertEquals(LangChainAdapter.REPLY_CUT_SHORT.formatted(provider, model), failure.getMessage());
	}

	@Test
	void aStreamThatEndsEarlyIsNoReply() throws Exception {
		try (Provider provider = new Provider(p -> p.events(named(CLAUDE_START, CLAUDE_TEXT_START, claudeText("Hel"))))) {
			assertCutShort("anthropic", "claude", anthropic(provider));
		}
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"Hel\"}", "null"))))) {
			assertCutShort("openai", "gpt", openAi(provider));
		}
		try (Provider provider = new Provider(p -> {
			p.head("200 OK", "application/x-ndjson");
			p.send("{\"model\":\"q\",\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n");
		})) {
			assertCutShort("ollama", "q", ollama(provider));
		}
	}

	/** Half a tool call must never run. */
	@Test
	void aToolCallCutShortIsNoReply() throws Exception {
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
				+ "\"type\":\"function\",\"function\":{\"name\":\"delete\",\"arguments\":\"{\\\"path\\\":\\\"w/a\"}}]}", "null"))))) {
			assertCutShort("openai", "gpt", openAi(provider));
		}
	}

	@Test
	void anErrorInsideAStreamSaysWhatTheProviderSaid() throws Exception {
		String overloaded = "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}";
		try (Provider provider = new Provider(p -> p.events(named(CLAUDE_START, overloaded)))) {
			Throwable failure = failure("anthropic", "claude", anthropic(provider));
			assertInstanceOf(UnavailableException.class, failure);
			assertEquals(LangChainAdapter.PROVIDER_FAILED.formatted("anthropic", "claude", " (overloaded_error: Overloaded)"),
				failure.getMessage());
		}
		String invalid = "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Too long\"}}";
		try (Provider provider = new Provider(p -> p.events(data(gpt("{\"content\":\"Hel\"}", "null"), invalid)))) {
			Throwable failure = failure("openai", "gpt", openAi(provider));
			assertInstanceOf(ResponseException.class, failure);
			assertTrue(failure.getMessage().contains("Too long"), failure.getMessage());
		}
	}

	@Test
	void aRefusedRequestSaysSo() throws Exception {
		try (Provider provider = new Provider(p -> {
			p.head("400 Bad Request", "application/json");
			p.send("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Bad tool\"}}");
		})) {
			Throwable failure = failure("anthropic", "claude", anthropic(provider));
			assertInstanceOf(ResponseException.class, failure);
			assertTrue(failure.getMessage().contains("HTTP 400") && failure.getMessage().contains("Bad tool"), failure.getMessage());
		}
	}

	// ========== Waiting ==========

	/** What arrives is reported as it does, a sign of life with no text included. */
	@Test
	void progressIsReportedWhileTheReplyIsWritten() throws Exception {
		CompletableFuture<Void> alive = new CompletableFuture<>();
		CompletableFuture<Void> text = new CompletableFuture<>();
		try (Provider provider = new Provider(p -> {
			p.events(": keep-alive\n\n");
			alive.get(WAIT_S, TimeUnit.SECONDS);
			p.send(data(gpt("{\"content\":\"Hel\"}", "null")));
			text.get(WAIT_S, TimeUnit.SECONDS);
			p.send(data(gpt("{\"content\":\"lo\"}", "\"stop\""), "[DONE]"));
		})) {
			var reply = openAi(provider).watchedBy((soFar, received) -> {
				assertTrue(received > 0);
				if (soFar.isEmpty()) alive.complete(null);
				if (soFar.equals("Hel")) text.complete(null);
			}).chat("hello");
			assertEquals("Hello", reply);
			assertTrue(alive.isDone() && text.isDone());
		}
	}

	/** Giving up closes the connection, whether or not the provider has begun to answer. */
	@Test
	void interruptingTheCallClosesTheConnection() throws Exception {
		for (boolean begun : List.of(false, true)) {
			CompletableFuture<Void> seen = new CompletableFuture<>();
			try (Provider provider = new Provider(p -> {
				if (begun) p.events(data(gpt("{\"content\":\"Hel\"}", "null")));
				p.awaitClose();
			})) {
				StreamedChatModel model = openAi(provider).watchedBy((soFar, received) -> seen.complete(null));
				CompletableFuture<Throwable> outcome = new CompletableFuture<>();
				Thread caller = Thread.ofVirtual().start(() -> {
					try {
						model.chat("hello");
						outcome.complete(null);
					} catch (RuntimeException e) {
						outcome.complete(e);
					}
				});
				provider.asked.get(WAIT_S, TimeUnit.SECONDS);
				if (begun) seen.get(WAIT_S, TimeUnit.SECONDS);
				assertFalse(outcome.isDone());
				caller.interrupt();
				assertInstanceOf(InterruptedException.class, assertNotNullCause(outcome.get(WAIT_S, TimeUnit.SECONDS)));
				provider.closed.get(WAIT_S, TimeUnit.SECONDS);
			}
		}
	}

	private static Throwable assertNotNullCause(Throwable e) {
		assertNotNull(e, "the call returned a reply");
		return e.getCause();
	}

	@Test
	void reasoningInTheTextIsNotShownWhileItIsWritten() {
		assertEquals("", LangChainAdapter.visibleSoFar(""));
		assertEquals("", LangChainAdapter.visibleSoFar("\n<thi"));
		assertEquals("", LangChainAdapter.visibleSoFar("<think>secret"));
		assertEquals("answer", LangChainAdapter.visibleSoFar("<think>secret</think>answer").strip());
		assertEquals("<b>answer", LangChainAdapter.visibleSoFar("<b>answer"));
		assertNull(RawResponse.of(dev.langchain4j.model.chat.response.ChatResponse.builder()
			.aiMessage(dev.langchain4j.data.message.AiMessage.from("x")).build()));
	}
}
