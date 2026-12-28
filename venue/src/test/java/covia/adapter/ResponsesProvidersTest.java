package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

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
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.exception.ModelDeclinedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.TestEngine;

/**
 * Every provider that has the Responses API, asked for it by a model definition
 * as an agent's model is (MODELS.md §5.5), against a local server that answers
 * with what the provider documents. {@link OpenAiResponsesTest} has the calls
 * that OpenAI's own rules send there.
 */
class ResponsesProvidersTest {

	/**
	 * A provider: its serving operation, the path it is asked on, a reasoning item
	 * as it gives one, and whether its stream names its events.
	 */
	private record Provider(String name, String path, String reasoning, boolean namesEvents) {
		@Override public String toString() { return name; }
	}

	private static final Provider OPENAI = new Provider("openai", "/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"encrypted_content\":\"sealed\"}", true);
	private static final Provider XAI = new Provider("xai", "/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"thought\"}],\"encrypted_content\":\"sealed\",\"status\":\"completed\"}", false);
	private static final Provider DEEPSEEK = new Provider("deepseek", "/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"status\":\"completed\",\"content\":[{\"type\":\"reasoning_text\",\"text\":\"thought\"}]}", true);
	private static final Provider MISTRAL = new Provider("mistral", "/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"content\":[{\"type\":\"reasoning_text\",\"text\":\"thought\"}]}", true);
	private static final Provider OPENROUTER = new Provider("openrouter", "/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"content\":[{\"type\":\"reasoning_text\",\"text\":\"thought\"}],\"signature\":\"signed\",\"format\":\"anthropic-claude-v1\"}", true);
	/** Its url has no path of its own. */
	private static final Provider OLLAMA = new Provider("ollama", "/v1/v1/responses",
		"{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"thought\"}],\"encrypted_content\":\"thought\"}", true);

	private static final List<Provider> ALL = List.of(OPENAI, XAI, DEEPSEEK, MISTRAL, OPENROUTER, OLLAMA);

	private static final String MODEL = "some-model";
	private static final ACell QUESTION = Maps.of("role", "user", "content", "question");
	private static final AVector<ACell> TOOLS = RT.ensureVector(JSON.parse("""
		[{"name":"lookup","description":"Looks up","parameters":{"type":"object","properties":{"q":{"type":"string"}}}}]"""));

	private final Engine engine = TestEngine.ENGINE;
	private HttpServer server;
	private volatile int status = 200;
	private volatile String type = "text/event-stream";
	private volatile String answer;
	/** When set, {@link #rest} of the answer is sent only once this is. */
	private volatile CountDownLatch seen;
	private volatile String rest;
	private volatile String askedPath;
	private volatile String askedKey;
	private volatile ACell asked;
	private volatile String askedText;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			askedPath = exchange.getRequestURI().getPath();
			askedKey = exchange.getRequestHeaders().getFirst("Authorization");
			askedText = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			asked = JSON.parse(askedText);
			byte[] body = answer.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", type);
			CountDownLatch held = seen;
			exchange.sendResponseHeaders(status, (held == null) ? body.length : 0);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
				if (held == null) return;
				out.flush();
				// Without the rest the call fails, and so does the test
				if (held.await(10, TimeUnit.SECONDS)) out.write(rest.getBytes(StandardCharsets.UTF_8));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		server.start();
	}

	@AfterEach
	void stop() { server.stop(0); }

	// ========== What a provider answers ==========

	private static String event(Provider provider, String type, String fields) {
		return (provider.namesEvents() ? "event: " + type + "\n" : "") + "data: {\"type\":\"" + type + "\"," + fields + "}\n\n";
	}

	private static String response(String status, String... output) {
		return """
			{"id":"resp_1","object":"response","status":"%s","model":"some-model","output":[%s],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}"""
			.formatted(status, String.join(",", output));
	}

	/** A streamed reply of these items. */
	private static String streamed(Provider provider, String... output) {
		StringBuilder events = new StringBuilder(event(provider, "response.created", "\"response\":" + response("in_progress")));
		for (int i = 0; i < output.length; i++) {
			ACell item = JSON.parse(output[i]);
			if ("message".equals(member(item, "type"))) {
				events.append(event(provider, "response.output_text.delta",
					"\"item_id\":\"msg_1\",\"output_index\":" + i + ",\"content_index\":0,\"delta\":" + JSON.print(RT.getIn(item, "content", 0L, "text"))));
			}
			events.append(event(provider, "response.output_item.done", "\"output_index\":" + i + ",\"item\":" + output[i]));
		}
		return events + event(provider, "response.completed", "\"response\":" + response("completed", output));
	}

	private static String text(String text) {
		return """
			{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"%s","annotations":[]}]}"""
			.formatted(text);
	}

	private static String call(String id, String query) {
		return """
			{"type":"function_call","call_id":"%s","name":"lookup","arguments":"{\\"q\\":\\"%s\\"}"}"""
			.formatted(id, query);
	}

	// ========== What an agent asks ==========

	/** A user's own definition of a model that {@code provider} serves, with these options. */
	private String definition(Provider provider, String options) {
		String serving = "v/ops/langchain/" + provider.name();
		AMap<AString, ACell> meta = engine.resolveAsset(Strings.create(serving)).meta();
		return "a/" + engine.storeAsset(JSON.printPretty(meta.assoc(Models.K_MODEL_FACET, Maps.of(
			Models.K_MODEL_ID, MODEL, Models.K_MODEL_PROVIDER, serving, "options", JSON.parse(options)))), null).toHexString();
	}

	private Job run(String operation, String model, AMap<AString, ACell> input) {
		Job job = engine.jobs().invokeOperation(operation, input
			.assoc(Strings.create("apiKey"), Strings.create("scripted"))
			.assoc(Fields.MODEL, Strings.create(model))
			.assoc(Fields.URL, Strings.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")),
			engine.venueContext());
		try {
			job.awaitResult(10_000);
		} catch (JobFailedException failed) {
			// The test reads the outcome from the job
		}
		return job;
	}

	private Job run(Provider provider, String input, ACell... messages) {
		AMap<AString, ACell> own = RT.ensureMap(JSON.parse(input));
		return run(definition(provider, "{\"responsesApi\":true}"), MODEL, own.assoc(Strings.create("messages"), Vectors.of(messages)));
	}

	private ACell ask(Provider provider, String input, ACell... messages) {
		return output(run(provider, input, messages));
	}

	private static ACell output(Job job) {
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		return job.getOutput();
	}

	private static String member(ACell of, Object... path) { return String.valueOf((ACell) RT.getIn(of, path)); }

	private static ACell result(String id) {
		return Maps.of("role", "tool", "id", id, "name", "lookup", "content", "found " + id);
	}

	private String askedItems() {
		return RT.ensureVector(RT.getIn(asked, "input")).stream().map(item -> member(item, "type")).collect(Collectors.joining(" "));
	}

	private static final String WITH_TOOLS = "{\"tools\":" + JSON.print(TOOLS) + "}";

	// ========== Which API ==========

	@Test
	void aDefinitionChoosesTheApi() {
		for (Provider provider : ALL) {
			answer = streamed(provider, text("Hello"));
			assertEquals("Hello", member(ask(provider, "{}", QUESTION), "content"), provider.name());
			assertEquals(provider.path(), askedPath, provider.name());
			assertEquals("Bearer scripted", askedKey, provider.name());
			assertEquals(CVMBool.FALSE, RT.getIn(asked, "store"), provider.name());

			// Without it, or with another model, a provider is asked as before
			for (Job other : List.of(run("v/ops/langchain/" + provider.name(), MODEL, Maps.of("messages", Vectors.of(QUESTION))),
					run(definition(provider, "{\"responsesApi\":true}"), "another-model", Maps.of("messages", Vectors.of(QUESTION))))) {
				assertTrue(other.isFinished());
				assertEquals(provider == OLLAMA ? "/v1/api/chat" : "/v1/chat/completions", askedPath, provider.name());
			}
		}
	}

	@Test
	void aProviderWithoutTheApiSaysSo() {
		for (String name : new String[] {"anthropic", "gemini"}) {
			Job refused = run(new Provider(name, null, null, true), "{}", QUESTION);
			assertEquals(LangChainAdapter.NO_RESPONSES_API.formatted(name), refused.getErrorMessage());
			assertNull(asked, name);
		}
	}

	// ========== A tool loop ==========

	@Test
	void aToolLoopGivesTheReasoningBackAsItCame() {
		for (Provider provider : ALL) {
			String more = provider.reasoning().replace("rs_1", "rs_2");
			answer = streamed(provider, provider.reasoning(), text("Looking").replace("\"role\"", "\"phase\":\"commentary\",\"role\""), more,
				call("call_1", "tea"), call("call_2", "coffee"));
			ACell reply = ask(provider, WITH_TOOLS, QUESTION);
			assertEquals("tea", member(reply, "toolCalls", 0L, "arguments", "q"), provider.name());
			assertEquals("coffee", member(reply, "toolCalls", 1L, "arguments", "q"), provider + ": both calls, with no id of their own");
			assertEquals(ProviderStop.TOOL_CALL, RT.getIn(reply, Fields.FINISH_REASON), provider.name());
			assertEquals("lookup", member(asked, "tools", 0L, "name"), provider.name());
			assertNotEquals(CVMBool.TRUE, RT.getIn(asked, "tools", 0L, "strict"), provider.name());

			answer = streamed(provider, text("Done"));
			// Another model's words and a call the venue made come first
			ACell foreign = Maps.of("role", "assistant", "content", "Before", "toolCalls",
				Vectors.of(Maps.of("id", "call_0", "name", "lookup", "arguments", Maps.empty())));
			ask(provider, WITH_TOOLS, QUESTION, foreign, result("call_0"), reply, result("call_1"), result("call_2"));
			assertEquals("message message function_call function_call_output"
				+ " reasoning message reasoning function_call function_call function_call_output function_call_output", askedItems(), provider.name());
			AVector<ACell> input = RT.ensureVector(RT.getIn(asked, "input"));
			ACell first = JSON.parse(provider.reasoning());
			ACell second = JSON.parse(more);
			if (provider == OPENAI) {
				first = RT.ensureMap(first).dissoc(Fields.ID);
				second = RT.ensureMap(second).dissoc(Fields.ID);
			}
			assertEquals(first, input.get(4), provider.name());
			assertEquals(second, input.get(6), provider.name());
			assertEquals("commentary", member(input.get(5), "phase"), provider.name());
			for (long said : new long[] {1, 5}) {
				ACell content = RT.getIn(input.get(said), "content");
				assertEquals(said == 1 ? "Before" : "Looking", (provider == OPENAI) ? member(content, 0L, "text") : String.valueOf(content),
					provider + ": OpenAI's own form, or the one every other schema has");
			}
			assertEquals("call_2", member(input.get(8), "call_id"), provider.name());
			assertEquals("found call_2", member(input.get(10), "output"), provider.name());
		}
	}

	/** A saved conversation meets the other API when its model's definition changes. */
	@Test
	void whatOneApiGaveStaysOutOfTheOther() {
		for (Provider provider : ALL) {
			if (provider == OLLAMA) continue; // its own API hands nothing back
			String serving = "v/ops/langchain/" + provider.name();
			answer = streamed(provider, provider.reasoning(), text("Hello").replace("\"role\"", "\"phase\":\"final_answer\",\"role\""));
			ACell reply = ask(provider, WITH_TOOLS, QUESTION);
			AMap<AString, ACell> withTools = RT.ensureMap(JSON.parse(WITH_TOOLS));
			run(serving, MODEL, withTools.assoc(Strings.create("messages"), Vectors.of(QUESTION, reply, QUESTION)));
			assertEquals("/v1/chat/completions", askedPath);
			AMap<AString, ACell> sent = RT.ensureMap(RT.getIn(asked, "messages", 1L));
			assertEquals("Hello", member(sent, "content"), provider.name());
			for (String member : new String[] {"type", "text", "phase", "covia_kept"}) {
				assertNull(sent.get(Strings.create(member)), provider + " " + member);
			}
			assertFalse(asked.toString().contains("thought") || asked.toString().contains("sealed"), provider.name());
		}

		for (Provider provider : List.of(DEEPSEEK, MISTRAL)) {
			String said = (provider == DEEPSEEK) ? "\"content\":\"Hello\",\"reasoning_content\":\"thought\""
				: "\"content\":[{\"type\":\"thinking\",\"thinking\":[{\"type\":\"text\",\"text\":\"thought\"}]},{\"type\":\"text\",\"text\":\"Hello\"}]";
			type = "application/json";
			answer = "{\"id\":\"r\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\"," + said + "},\"finish_reason\":\"stop\"}]}";
			ACell reply = output(run("v/ops/langchain/" + provider.name(), MODEL, Maps.of("messages", Vectors.of(QUESTION))));
			type = "text/event-stream";
			answer = streamed(provider, text("Hello"));
			ask(provider, "{}", QUESTION, reply, QUESTION);
			assertEquals("message message message", askedItems(), provider.name());
			assertEquals("Hello", member(asked, "input", 1L, "content"), provider.name());
			assertFalse(asked.toString().contains("thought"), provider.name());
		}
	}

	@Test
	void aPictureHasItsDetailOnChatCompletions() {
		type = "application/json";
		answer = "{\"id\":\"r\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}";
		run("v/ops/langchain/openai", MODEL, Maps.of("messages", JSON.parse("""
			[{"role":"user","content":[
				{"type":"image","source":{"type":"base64","mediaType":"image/png","data":"iVBORw0KGgo=","detail":"high"}},
				{"type":"image","source":{"type":"base64","mediaType":"image/png","data":"iVBORw0KGgo="}}]}]""")));
		assertEquals("/v1/chat/completions", askedPath);
		assertEquals("high", member(asked, "messages", 0L, "content", 0L, "image_url", "detail"));
		assertEquals("low", member(asked, "messages", 0L, "content", 1L, "image_url", "detail"));
	}

	/** Mistral refuses a system message after a tool's result, which is where a loaded skill's body goes. */
	@Test
	void mistralGetsNoLateSystemMessage() {
		type = "application/json";
		answer = "{\"id\":\"r\",\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}";
		output(run("v/ops/langchain/mistral", MODEL, Maps.of("messages", JSON.parse("""
			[{"role":"system","content":"Be brief"},{"role":"user","content":"question"},
			 {"role":"assistant","toolCalls":[{"id":"D681PevKs","name":"skill_load","arguments":{}}]},
			 {"role":"tool","id":"D681PevKs","name":"skill_load","content":"loaded"},
			 {"role":"system","content":"The skill's body"}]"""))));
		assertEquals("system user assistant tool user",
			RT.ensureVector(RT.getIn(asked, "messages")).stream().map(message -> member(message, "role")).collect(Collectors.joining(" ")));
		assertTrue(member(asked, "messages", 4L, "content").contains("The skill's body"));
	}

	// ========== A reply ==========

	@Test
	void aReplyHasItsFormatAndPicture() {
		for (Provider provider : ALL) {
			answer = streamed(provider, provider.reasoning(), text("Hello"));
			ACell reply = ask(provider, """
				{"temperature":0.5,
				 "responseFormat":{"name":"Answer","schema":{"type":"object","properties":{"a":{"type":"string"}},"required":["a"]}}}""",
				Maps.of("role", "user", "content", JSON.parse("""
					[{"type":"text","text":"What is it?"},{"type":"image","source":{"type":"base64","mediaType":"image/png","data":"iVBORw0KGgo=","detail":"high"}}]""")));
			assertEquals("Hello", member(reply, "content"), provider.name());
			assertEquals(CVMLong.create(15), RT.getIn(reply, "tokens", "total"), provider.name());
			assertEquals(ProviderStop.STOP, RT.getIn(reply, Fields.FINISH_REASON), provider.name());
			assertEquals(CVMBool.TRUE, RT.getIn(asked, "stream"), provider.name());
			assertEquals("0.5", member(asked, "temperature"), provider.name());
			assertEquals("json_schema", member(asked, "text", "format", "type"), provider.name());
			assertEquals("Answer", member(asked, "text", "format", "name"), provider.name());
			assertEquals("input_image", member(asked, "input", 0L, "content", 1L, "type"), provider.name());
			assertEquals("data:image/png;base64,iVBORw0KGgo=", member(asked, "input", 0L, "content", 1L, "image_url"), provider.name());
			assertEquals("high", member(asked, "input", 0L, "content", 1L, "detail"), provider.name());
		}
	}

	@Test
	void theTextIsSeenWhileItIsWritten() {
		for (Provider provider : ALL) {
			String whole = streamed(provider, provider.reasoning(), text("Hello"));
			int end = whole.indexOf("\n\n", whole.indexOf("output_text.delta\",")) + 2;
			answer = whole.substring(0, end);
			rest = whole.substring(end);
			seen = new CountDownLatch(1);
			StreamedChatModel model = ProviderModels.model(provider.name(), "key", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
				MODEL, Duration.ofSeconds(5), LangChainAdapter.extractTuning(Maps.empty(), RT.ensureMap(JSON.parse("{\"options\":{\"responsesApi\":true}}"))), null)
				.watchedBy((text, received) -> { if ("Hello".equals(text)) seen.countDown(); });
			ACell reply = LangChainAdapter.callModel(provider.name(), MODEL, model, Vectors.of(QUESTION), null, null, Set.of());
			assertEquals("Hello", member(reply, "content"), provider.name());
			assertEquals(0, seen.getCount(), provider + ": before the rest of the reply was sent");
		}
	}

	@Test
	void aPlainDocumentIsAReplyToo() {
		type = "application/json";
		for (Provider provider : ALL) {
			answer = response("completed", provider.reasoning(), text("Hello"));
			ACell reply = ask(provider, "{}", QUESTION);
			assertEquals("Hello", member(reply, "content"), provider.name());
			answer = response("completed", text("Done"));
			ask(provider, "{}", QUESTION, reply, QUESTION);
			assertEquals("message reasoning message message", askedItems(), provider.name());
		}
	}

	/** One that won't stream is asked once more, for the same thing. */
	@Test
	void aRequestThatMayNotStreamKeepsItsSettings() {
		status = 400;
		type = "application/json";
		answer = "{\"error\":{\"message\":\"No streaming\",\"param\":\"stream\",\"code\":\"unsupported_value\"}}";
		for (Provider provider : ALL) {
			run(provider, "{\"temperature\":0.5}", QUESTION);
			assertNotEquals(CVMBool.TRUE, RT.getIn(asked, "stream"), provider.name());
			assertEquals(CVMBool.FALSE, RT.getIn(asked, "store"), provider.name());
			assertEquals("0.5", member(asked, "temperature"), provider.name());
			assertEquals(included(provider), RT.getIn(asked, "include"), provider.name());
		}
	}

	// ========== No reply ==========

	@Test
	void aRefusalOrACutOffReplySaysSo() {
		for (Provider provider : ALL) {
			answer = streamed(provider, """
				{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"refusal","refusal":"FREE_TEXT"}]}""");
			Job refused = run(provider, "{}", QUESTION);
			assertEquals(ModelDeclinedException.CODE, refused.getErrorCode(), provider.name());
			assertFalse(refused.getData().toString().contains("FREE_TEXT"), provider.name());

			if (provider == OLLAMA) continue; // it reports every reply as complete
			answer = event(provider, "response.incomplete", "\"response\":"
				+ response("incomplete", text("Hel")).replace("\"output\"", "\"incomplete_details\":{\"reason\":\"max_output_tokens\"},\"output\""));
			ACell cut = ask(provider, "{}", QUESTION);
			assertEquals("Hel", member(cut, "content"), provider.name());
			assertEquals(ProviderStop.LENGTH, RT.getIn(cut, Fields.FINISH_REASON), provider.name());
		}
	}

	@Test
	void aFailureIsTheProvidersInWhateverFormItComes() {
		for (Provider provider : ALL) {
			for (String failure : new String[] {
					event(provider, "response.failed", "\"response\":" + response("failed").replace("\"output\"",
						"\"instructions\":\"THE_PROMPT\",\"error\":{\"code\":\"overloaded\",\"message\":\"Try later\"},\"output\"")),
					event(provider, "error", "\"code\":\"overloaded\",\"message\":\"Try later\",\"param\":null")}) {
				answer = failure;
				Job failed = run(provider, "{}", QUESTION);
				assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(failed.getErrorCode()), provider + " " + failure);
				assertEquals("overloaded", member(failed.getInfo(), Fields.PROVIDER_CODE), provider.name());
				assertTrue(failed.getErrorMessage().contains("Try later"), failed.getErrorMessage());
				assertFalse(failed.getErrorMessage().contains("THE_PROMPT"), failed.getErrorMessage());
			}

			answer = event(provider, "response.created", "\"response\":" + response("in_progress"));
			assertEquals(LangChainAdapter.NO_RESPONSE, String.valueOf(run(provider, "{}", QUESTION).getErrorCode()), provider.name());

			status = 429;
			answer = "{\"error\":{\"code\":\"slow_down\",\"message\":\"Too many\"}}";
			Job limited = run(provider, "{}", QUESTION);
			assertEquals(CVMLong.create(429), RT.getIn(limited.getInfo(), Fields.HTTP_STATUS), provider.name());
			assertEquals("slow_down", member(limited.getInfo(), Fields.PROVIDER_CODE), provider.name());
			status = 200;
		}
	}

	/** A model writes its answer in the order of the schema as sent, on either API. */
	@Test
	void aSchemaGoesOutInTheOrderOfItsRequiredList() {
		List<String> order = List.of("reasoning", "evidence", "score", "verdict", "notes", "confidence");
		String properties = order.stream().sorted().map(name -> "\"" + name + "\":{\"type\":\"string\"}").collect(Collectors.joining(","));
		String input = """
			{"responseFormat":{"name":"Answer","schema":{"type":"object","properties":{%s},"required":%s}}}"""
			.formatted(properties, JSON.print(Vectors.of(order.stream().map(Strings::create).toArray(ACell[]::new))));
		for (Provider provider : ALL) {
			answer = streamed(provider, text("{}"));
			run(provider, input, QUESTION);
			assertInOrder(order, provider.name());
			// Its other API: this answer is not in that one's form, and what was asked is all that counts
			AMap<AString, ACell> own = RT.ensureMap(JSON.parse(input));
			run("v/ops/langchain/" + provider.name(), MODEL, own.assoc(Strings.create("messages"), Vectors.of(QUESTION)));
			assertNotEquals(provider.path(), askedPath, provider.name());
			assertInOrder(order, provider.name());
		}
	}

	private void assertInOrder(List<String> names, String provider) {
		int last = -1;
		for (String name : names) {
			int at = askedText.indexOf("\"" + name + "\":{\"type\"");
			if (at < 0) at = askedText.indexOf("\"" + name + "\" : {");
			assertTrue(at > last, provider + " " + name + " " + askedText);
			last = at;
		}
	}

	// ========== One provider's own ==========

	private static ACell included(Provider provider) {
		return (provider == XAI || provider == OPENROUTER) ? Vectors.of(OpenAiResponsesItems.ENCRYPTED_REASONING) : null;
	}

	@Test
	void theOldOptionNamesAreTranslatedAndSealedReasoningIsAskedFor() {
		for (Provider provider : ALL) {
			answer = streamed(provider, text("Hello"));
			ask(provider, "{\"providerOptions\":{\"reasoning_effort\":\"low\",\"max_tokens\":500,\"user\":\"u\"}}", QUESTION);
			assertEquals(JSON.parse("{\"effort\":\"low\"}"), RT.getIn(asked, "reasoning"), provider.name());
			assertEquals(CVMLong.create(500), RT.getIn(asked, "max_output_tokens"), provider.name());
			assertNull(RT.getIn(asked, "max_tokens"), provider.name());
			assertEquals("u", member(asked, "user"), provider.name());
			assertEquals(included(provider), RT.getIn(asked, "include"), provider.name());
		}
	}

	@Test
	void deepSeekThinksUnlessItsOldOptionTurnsThatOff() {
		answer = streamed(DEEPSEEK, text("Hello"));
		ask(DEEPSEEK, "{\"providerOptions\":{\"thinking\":{\"type\":\"disabled\"}}}", QUESTION);
		assertEquals("none", member(asked, "reasoning", "effort"));
		assertNull(RT.getIn(asked, "thinking"));
		ask(DEEPSEEK, "{\"providerOptions\":{\"thinking\":{\"type\":\"enabled\"},\"reasoning_effort\":\"high\"}}", QUESTION);
		assertEquals("high", member(asked, "reasoning", "effort"));
		assertNull(RT.getIn(asked, "thinking"));
	}

	/** Its documented address for this API is not the one its Chat Completions are asked on. */
	@Test
	void deepSeekHasItsOwnAddressForTheApi() {
		DeepSeekProvider deepSeek = new DeepSeekProvider();
		assertEquals("https://api.deepseek.com", deepSeek.responsesUrl(at(deepSeek.baseUrl)));
		assertEquals("https://proxy.example/v1", deepSeek.responsesUrl(at("https://proxy.example/v1")));
		assertEquals("http://localhost:11434/v1", new OllamaProvider().responsesUrl(at("http://localhost:11434/")));
	}

	private static ChatProvider.Call at(String url) {
		return new ChatProvider.Call(null, url, MODEL, null, LangChainAdapter.ModelTuning.NONE, null, null);
	}

	@Test
	void claudeThroughOpenRouterIsCachedThereToo() {
		answer = streamed(OPENROUTER, text("Hello"));
		String claude = "anthropic/claude-sonnet-5.6";
		String serving = "v/ops/langchain/openrouter";
		AMap<AString, ACell> meta = engine.resolveAsset(Strings.create(serving)).meta();
		String definition = "a/" + engine.storeAsset(JSON.printPretty(meta.assoc(Models.K_MODEL_FACET, Maps.of(
			Models.K_MODEL_ID, claude, Models.K_MODEL_PROVIDER, serving, "options", Maps.of("responsesApi", true)))), null).toHexString();
		output(run(definition, claude, Maps.of("messages", Vectors.of(QUESTION))));
		assertEquals("/v1/responses", askedPath);
		assertEquals("ephemeral", member(asked, "cache_control", "type"));
	}
}
