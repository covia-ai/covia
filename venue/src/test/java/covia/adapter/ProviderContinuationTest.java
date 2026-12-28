package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;

/**
 * What a provider wants back with a reply is kept with the stored message and
 * reaches that provider again, in its own form, and no other (MODELS.md §5.4).
 * Each provider is a local server that answers with the bytes the real one is
 * documented to send.
 */
public class ProviderContinuationTest {

	private static final ACell HELLO = Maps.of("role", "user", "content", "hello");
	private static final ACell NEXT = Maps.of("role", "user", "content", "and then?");
	private static final AVector<ACell> TOOLS = Vectors.of((ACell) Maps.of("name", "look", "description", "Look",
		"parameters", Maps.of("type", "object", "properties", Maps.empty())));

	private static ACell result(String id) {
		return Maps.of("role", "tool", "id", id, "name", "look", "content", "seen");
	}

	/** A provider that gives the same answer to every request, and what it was asked. */
	private static final class Provider implements AutoCloseable {
		final String name;
		final List<String> requests = new CopyOnWriteArrayList<>();
		private final HttpServer server;

		Provider(String name, String type, String answer) throws Exception {
			this.name = name;
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/", exchange -> {
				requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("content-type", type);
				exchange.sendResponseHeaders(200, bytes.length);
				try (var out = exchange.getResponseBody()) { out.write(bytes); }
			});
			server.start();
		}

		/** Answers with a whole reply. */
		static Provider whole(String name, String message, String finish) throws Exception {
			return new Provider(name, "application/json", """
				{"id":"r","object":"chat.completion","created":0,"model":"m","choices":[{"index":0,"message":%s,"finish_reason":"%s"}]}"""
				.formatted(message, finish));
		}

		/** Answers with a reply streamed in these pieces. */
		static Provider streamed(String name, String finish, String... deltas) throws Exception {
			StringBuilder events = new StringBuilder();
			for (String delta : deltas) events.append(chunk(delta, "null"));
			return new Provider(name, "text/event-stream", events + chunk("{}", "\"" + finish + "\"") + "data: [DONE]\n\n");
		}

		private static String chunk(String delta, String finish) {
			return "data: {\"id\":\"r\",\"object\":\"chat.completion.chunk\",\"created\":0,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":"
				+ delta + ",\"finish_reason\":" + finish + "}]}\n\n";
		}

		ACell ask(String model, AVector<ACell> tools, ACell... messages) {
			return ask(model, LangChainAdapter.ModelTuning.NONE, tools, messages);
		}

		ACell ask(String model, LangChainAdapter.ModelTuning tuning, AVector<ACell> tools, ACell... messages) {
			StreamedChatModel chat = ProviderModels.model(name, "key", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
				model, Duration.ofSeconds(5), tuning, null);
			return LangChainAdapter.callModel(name, model, chat, Vectors.of(messages), tools, null, Set.of());
		}

		/** The message at {@code index} of the last request. */
		ACell sent(long index) {
			String request = requests.get(requests.size() - 1);
			assertFalse(request.contains("covia_"), "what carries the state inside the venue stays there: " + request);
			return RT.getIn(JSON.parse(request), "messages", index);
		}

		@Override public void close() { server.stop(0); }
	}

	private static ACell json(String text) { return JSON.parse(text); }

	private static ACell state(ACell reply) { return RT.getIn(reply, Fields.PROVIDER_STATE); }

	// ========== DeepSeek ==========

	private static final String CALL = """
		"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"look","arguments":"{}"}}]""";

	@Test
	public void deepSeekGetsItsReasoningBack() throws Exception {
		try (Provider whole = Provider.whole("deepseek", "{\"role\":\"assistant\",\"content\":\"\",\"reasoning_content\":\"look first\"," + CALL + "}", "tool_calls");
				Provider streamed = Provider.streamed("deepseek", "tool_calls", "{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"look \"}",
					"{\"reasoning_content\":\"first\"}", "{" + CALL + "}")) {
			for (Provider provider : List.of(whole, streamed)) {
				ACell reply = provider.ask("m", TOOLS, HELLO);
				assertEquals(1, provider.requests.size());
				assertNull(RT.getIn(reply, "content"), "reasoning is no part of the answer");
				provider.ask("m", TOOLS, HELLO, reply, result("call_1"));
				assertEquals("look first", RT.getIn(provider.sent(1), "reasoning_content").toString());
				assertEquals("call_1", RT.getIn(provider.sent(1), "tool_calls", 0L, "id").toString());
			}
		}
	}

	/** Every assistant message must hold the member once tools are offered, whoever wrote the message. */
	@Test
	public void deepSeekGetsEmptyReasoningWhereItHasNone() throws Exception {
		ACell answer = Maps.of("role", "assistant", "content", "from another model");
		ACell call = json("{\"role\":\"assistant\",\"toolCalls\":[{\"id\":\"context-1\",\"name\":\"look\",\"arguments\":{}}]}");
		try (Provider provider = Provider.whole("deepseek", "{\"role\":\"assistant\",\"content\":\"ok\",\"reasoning_content\":\"mine\"}", "stop")) {
			ACell reply = provider.ask("m", TOOLS, HELLO, answer, NEXT, call, result("context-1"));
			assertEquals("", RT.getIn(provider.sent(1), "reasoning_content").toString());
			assertEquals("", RT.getIn(provider.sent(3), "reasoning_content").toString());
			assertNull(RT.getIn(provider.sent(0), "reasoning_content"), "a user's message has none");

			provider.ask("other", TOOLS, HELLO, reply, NEXT);
			assertEquals("", RT.getIn(provider.sent(1), "reasoning_content").toString(), "one model's reasoning is not given to another");
			provider.ask("m", null, HELLO, answer, NEXT);
			assertNull(RT.getIn(provider.sent(1), "reasoning_content"), "not needed without tools");
			provider.ask("m", LangChainAdapter.extractTuning(json("{\"providerOptions\":{\"thinking\":{\"type\":\"disabled\"}}}")),
				TOOLS, HELLO, answer, NEXT);
			assertNull(RT.getIn(provider.sent(1), "reasoning_content"), "nor with thinking off");
		}
	}

	// ========== Gemini ==========

	private static final String SIGNED = """
		{"index":0,"id":"call/1","type":"function","function":{"name":"look","arguments":"{}"},"extra_content":{"google":{"thought_signature":"c2ln+/="}}}""";
	private static final String SECOND = """
		{"index":1,"id":"call_2","type":"function","function":{"name":"look","arguments":"{}"}}""";

	private static ACell signature(ACell message, long call) {
		return RT.getIn(message, "tool_calls", call, "extra_content", "google", "thought_signature");
	}

	@Test
	public void geminiGetsItsSignatureBackOnTheSameCall() throws Exception {
		String open = "{\"role\":\"assistant\",\"tool_calls\":[";
		try (Provider whole = Provider.whole("gemini", open + SIGNED + "," + SECOND + "]}", "tool_calls");
				Provider streamed = Provider.streamed("gemini", "tool_calls", open + SIGNED + "]}", open + SECOND + "]}")) {
			for (Provider provider : List.of(whole, streamed)) {
				ACell reply = provider.ask("gemini-3.6-flash", TOOLS, HELLO);
				String id = RT.getIn(reply, "toolCalls", 0L, "id").toString();
				provider.ask("gemini-3.6-flash", TOOLS, HELLO, reply, result(id), result("call_2"));
				ACell sent = provider.sent(1);
				assertEquals("c2ln+/=", signature(sent, 0).toString());
				assertEquals(id, RT.getIn(sent, "tool_calls", 0L, "id").toString());
				assertNull(signature(sent, 1), "only the call that was signed");
			}
		}
	}

	@Test
	public void geminiIsToldWhichCallsItNeverSigned() throws Exception {
		ACell call = json("{\"role\":\"assistant\",\"toolCalls\":[{\"id\":\"context-1\",\"name\":\"look\",\"arguments\":{}}]}");
		try (Provider provider = Provider.whole("gemini", "{\"role\":\"assistant\",\"content\":\"ok\"}", "stop")) {
			ACell reply = provider.ask("gemini-3.6-flash", TOOLS, HELLO, call, result("context-1"));
			assertEquals("skip_thought_signature_validator", signature(provider.sent(1), 0).toString());
			assertNull(state(reply), "a reply without a signature leaves nothing to keep");
			provider.ask("gemini-2.5-flash", TOOLS, HELLO, call, result("context-1"));
			assertNull(signature(provider.sent(1), 0), "earlier models know no signatures");
		}
	}

	// ========== Mistral ==========

	@Test
	public void mistralGetsItsContentListBack() throws Exception {
		String list = """
			[{"type":"thinking","thinking":[{"type":"text","text":"one "},{"type":"text","text":"two"}],"closed":true},
			 {"type":"reference","reference_ids":[1,2]},{"type":"text","text":"answer"}]""";
		try (Provider provider = Provider.whole("mistral", "{\"role\":\"assistant\",\"content\":" + list + "}", "stop")) {
			ACell reply = provider.ask("m", null, HELLO);
			assertEquals(1, provider.requests.size());
			assertEquals("answer", RT.getIn(reply, "content").toString());
			provider.ask("m", null, HELLO, reply, NEXT);
			assertEquals(json(list), RT.getIn(provider.sent(1), "content"), "members Covia doesn't know included");

			provider.ask("other", null, HELLO, reply, NEXT);
			assertEquals("answer", RT.getIn(provider.sent(1), "content").toString());
			ACell reworded = RT.assocIn(reply, convex.core.data.Strings.create("reworded"), convex.core.data.Strings.create("content"));
			provider.ask("m", null, HELLO, reworded, NEXT);
			assertEquals("reworded", RT.getIn(provider.sent(1), "content").toString(), "the stored text is what the model is told it said");
		}
	}

	/** Thinking comes as lists, the first of the answer in the list that ends it, and the rest as text. */
	@Test
	public void mistralsStreamedListIsJoined() throws Exception {
		try (Provider provider = Provider.streamed("mistral", "tool_calls",
				"{\"role\":\"assistant\",\"content\":\"\"}",
				"{\"content\":[{\"type\":\"thinking\",\"thinking\":[{\"type\":\"text\",\"text\":\"one \"}]}]}",
				"{\"content\":[{\"type\":\"thinking\",\"thinking\":[{\"type\":\"text\",\"text\":\"two\"}]},{\"type\":\"text\",\"text\":\"I'll \"}]}",
				"{\"content\":\"look\"}", "{\"content\":\"\"," + CALL + "}")) {
			ACell reply = provider.ask("m", TOOLS, HELLO);
			assertEquals("I'll look", RT.getIn(reply, "content").toString());
			provider.ask("m", TOOLS, HELLO, reply, result("call_1"));
			assertEquals(json("""
				[{"type":"thinking","thinking":[{"type":"text","text":"one two"}]},{"type":"text","text":"I'll look"}]"""),
				RT.getIn(provider.sent(1), "content"));
			assertNotNull(RT.getIn(provider.sent(1), "tool_calls"));
		}
	}

	/** Some of its models take only ids of nine letters and digits, and a call must still pair with its result. */
	@Test
	public void mistralGetsCallIdsItTakes() throws Exception {
		try (Provider provider = Provider.whole("mistral", "{\"role\":\"assistant\",\"content\":\"ok\"}", "stop")) {
			for (String id : new String[] {"context-0123456789abcdef0123456789abcdef01234567", "toolu_01AbC", "D681PevKs"}) {
				ACell call = json("{\"role\":\"assistant\",\"toolCalls\":[{\"id\":\"" + id + "\",\"name\":\"lookup\",\"arguments\":{}}]}");
				provider.ask("m", TOOLS, HELLO, call, result(id));
				String sent = RT.getIn(provider.sent(1), "tool_calls", 0L, "id").toString();
				assertTrue(sent.matches("[A-Za-z0-9]{9}"), sent);
				assertEquals(sent, RT.getIn(provider.sent(2), "tool_call_id").toString());
				if (id.length() == 9) assertEquals(id, sent, "its own ids go back as they came");
			}
		}
	}

	@Test
	public void aReplyWithoutReasoningIsAsItWas() throws Exception {
		for (String name : new String[] {"mistral", "deepseek", "gemini", "openai", "xai", "openrouter"}) {
			try (Provider provider = Provider.streamed(name, "stop", "{\"role\":\"assistant\",\"content\":\"ans\"}", "{\"content\":\"wer\"}")) {
				ACell reply = provider.ask("m", null, HELLO);
				assertEquals("answer", RT.getIn(reply, "content").toString(), name);
				assertNull(state(reply), name);
				provider.ask("m", null, HELLO, reply, NEXT);
				assertEquals(json("{\"role\":\"assistant\",\"content\":\"answer\"}"), provider.sent(1), name);
			}
		}
	}

	/** A body that is changed on its way keeps the order and the digits of everything else in it. */
	@Test
	public void theRestOfTheRequestIsUntouched() throws Exception {
		String options = "{\"providerOptions\":{\"zeta\":1.10,\"alpha\":{\"y\":12345678901234567890,\"b\":[]}}}";
		try (Provider edited = Provider.whole("deepseek", "{\"role\":\"assistant\",\"content\":\"ok\"}", "stop");
				Provider plain = Provider.whole("xai", "{\"role\":\"assistant\",\"content\":\"ok\"}", "stop")) {
			for (Provider provider : List.of(edited, plain)) provider.ask("m", LangChainAdapter.extractTuning(json(options)), TOOLS, HELLO);
			assertEquals(plain.requests.get(0).replaceAll("\\s", ""), edited.requests.get(0).replaceAll("\\s", ""));
		}
	}
}
