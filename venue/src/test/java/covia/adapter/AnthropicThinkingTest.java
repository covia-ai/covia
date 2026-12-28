package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.TestEngine;

/**
 * Claude's thinking on its way back to Anthropic, against a local server: what
 * the next request holds is what the reply held, block for block.
 */
class AnthropicThinkingTest {

	private static final String MODEL = "claude-sonnet-5-6";
	private static final ACell QUESTION = Maps.of("role", "user", "content", "question");

	private static final String FIRST = "{\"type\":\"thinking\",\"thinking\":\"one\\nline \\\"two\\\"\",\"signature\":\"sig+1/=\"}";
	private static final String EMPTY = "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sig2\"}";
	private static final String SEALED = "{\"type\":\"redacted_thinking\",\"data\":\"sealed\"}";
	private static final String TEXT = "{\"type\":\"text\",\"text\":\"Hello\"}";
	private static final String CALL = "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"lookup\",\"input\":{\"q\":\"tea\"}}";

	private final Engine engine = TestEngine.ENGINE;
	private HttpServer server;
	private volatile String type;
	private volatile String answer;
	private volatile ACell asked;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			asked = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			byte[] body = answer.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", type);
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		server.start();
	}

	@AfterEach
	void stop() { server.stop(0); }

	@Test
	void severalBlocksGoBackAsTheyCame() {
		for (boolean streamed : new boolean[] {true, false}) {
			for (String[] reply : new String[][] {
					{FIRST, EMPTY, TEXT, CALL}, {SEALED, FIRST, TEXT}, {FIRST, SEALED, EMPTY, CALL},
					// What LangChain4j can carry itself
					{FIRST, SEALED, TEXT}, {EMPTY, CALL}, {TEXT}}) {
				ACell stored = ask(streamed, reply, QUESTION);
				ask(streamed, new String[] {TEXT}, QUESTION, stored, next(reply));
				assertEquals(content(reply), blocks(1), streamed + " " + String.join(",", reply));
			}
		}
	}

	/** The request holds the whole file, which is one string to whoever edits it. */
	@Test
	void severalBlocksGoBackBesideALargePdf() {
		ACell stored = ask(false, new String[] {FIRST, EMPTY, TEXT}, QUESTION);
		ACell pdf = Maps.of("role", "user", "content", Vectors.of(Maps.of("type", "document", "source",
			Maps.of("type", "base64", "mediaType", "application/pdf", "data", "A".repeat(21_000_000)))));
		ask(false, new String[] {TEXT}, QUESTION, stored, pdf);
		assertEquals(content(FIRST, EMPTY, TEXT), blocks(1));
	}

	/** Thinking after the result of a tool that ran at Anthropic has lost what came before it. */
	@Test
	void onlyTheThinkingAReplyOpensWithGoesBack() {
		String ran = "{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_1\",\"name\":\"web_search\",\"input\":{}}";
		ACell stored = ask(false, new String[] {FIRST, ran, EMPTY, TEXT}, QUESTION);
		ask(false, new String[] {TEXT}, QUESTION, stored, QUESTION);
		assertEquals(content(FIRST, TEXT), blocks(1));
	}

	/** A message that holds two signatures joined, as versions before kept them, would be refused every time. */
	@Test
	void aJoinedSignatureIsLeftOut() {
		ACell stored = Maps.of("role", "assistant", "content", "Hello", Fields.PROVIDER_STATE, Maps.of(
			Fields.PROVIDER, "anthropic", Fields.MODEL, MODEL,
			"blocks", Vectors.of(Maps.of("type", "thinking", "thinking", "one", "signature", "sig1\nsig2"))));
		ask(false, new String[] {TEXT}, QUESTION, stored, QUESTION);
		assertEquals(content(TEXT), blocks(1));
	}

	/** Another model's thinking isn't sent, however many blocks it is. */
	@Test
	void itGoesBackOnlyToItsModel() {
		ACell stored = ask(false, new String[] {FIRST, EMPTY, TEXT}, QUESTION);
		run("claude-opus-5-6", QUESTION, stored, QUESTION);
		assertEquals(content(TEXT), blocks(1));
		assertNull(RT.getIn(asked, "messages", 3L));
	}

	// ========== Helpers ==========

	private ACell next(String[] reply) {
		return CALL.equals(reply[reply.length - 1])
			? Maps.of("role", "tool", "id", "toolu_1", "name", "lookup", "content", "found") : QUESTION;
	}

	private static AVector<ACell> content(String... blocks) {
		return RT.ensureVector(JSON.parse("[" + String.join(",", blocks) + "]"));
	}

	/** What was asked with, in message {@code index}, without the cache marks. */
	private AVector<ACell> blocks(long index) {
		AVector<ACell> blocks = Vectors.empty();
		AVector<ACell> sent = RT.ensureVector(RT.getIn(asked, "messages", index, "content"));
		for (ACell block : sent) {
			AMap<AString, ACell> map = RT.ensureMap(block);
			blocks = blocks.conj(map.dissoc(Strings.create("cache_control")));
		}
		return blocks;
	}

	private ACell ask(boolean streamed, String[] reply, ACell... messages) {
		String message = "{\"id\":\"msg\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + MODEL + "\",\"content\":[%s],"
			+ "\"stop_reason\":%s,\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";
		type = streamed ? "text/event-stream" : "application/json";
		answer = streamed ? events(message.formatted("", "null"), reply) : message.formatted(String.join(",", reply), "\"end_turn\"");
		return run(MODEL, messages);
	}

	private ACell run(String model, ACell... messages) {
		Job job = engine.jobs().invokeOperation("v/ops/langchain/anthropic", Maps.of(
			"apiKey", "scripted", Fields.MODEL, model, "maxTokens", 1000,
			Fields.URL, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/",
			"messages", Vectors.of(messages)), engine.venueContext());
		ACell output = job.awaitResult(10_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		return output;
	}

	private static String events(String opening, String... blocks) {
		StringBuilder out = new StringBuilder(event("message_start", "\"message\":" + opening));
		for (int i = 0; i < blocks.length; i++) {
			AMap<AString, ACell> block = RT.ensureMap(JSON.parse(blocks[i]));
			String at = "\"index\":" + i + ",";
			String kind = block.get(Fields.TYPE).toString();
			AString text = RT.ensureString(block.get(Strings.create("thinking".equals(kind) ? "thinking" : "text")));
			switch (kind) {
				case "thinking" -> {
					out.append(event("content_block_start", at + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}"));
					int half = (int) text.count() / 2;
					for (String piece : new String[] {text.toString().substring(0, half), text.toString().substring(half)}) {
						out.append(delta(at, "thinking_delta", "thinking", Strings.create(piece)));
					}
					out.append(delta(at, "signature_delta", "signature", block.get(Strings.create("signature"))));
				}
				case "text" -> {
					out.append(event("content_block_start", at + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}"));
					out.append(delta(at, "text_delta", "text", text));
				}
				case "tool_use" -> {
					AString input = Strings.create("input");
					out.append(event("content_block_start", at + "\"content_block\":" + JSON.print(block.assoc(input, Maps.empty()))));
					out.append(delta(at, "input_json_delta", "partial_json", JSON.print(block.get(input))));
				}
				default -> out.append(event("content_block_start", at + "\"content_block\":" + blocks[i]));
			}
			out.append(event("content_block_stop", "\"index\":" + i));
		}
		return out.append(event("message_delta", "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}"))
			.append(event("message_stop", "\"x\":0")).toString();
	}

	private static String delta(String at, String type, String member, ACell value) {
		return event("content_block_delta", at + "\"delta\":" + JSON.print(Maps.of("type", type, member, value)));
	}

	private static String event(String type, String fields) {
		return "event: " + type + "\ndata: {\"type\":\"" + type + "\"," + fields + "}\n\n";
	}
}
