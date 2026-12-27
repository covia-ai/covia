package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.LangChainAdapter.ModelTuning;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.exception.ModelDeclinedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.TestEngine;
import dev.langchain4j.model.openai.OpenAiResponsesChatRequestParameters;

/** Models on OpenAI's Responses API, against a local server (MODELS.md §5.5). */
class OpenAiResponsesTest {

	private static final String CALL = """
		{"type":"function_call","id":"fc_1","call_id":"call_2","name":"lookup","arguments":"{\\"q\\":\\"tea\\"}","status":"completed"}""";
	private static final String TEXT = """
		{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello","annotations":[]}]}""";

	private static final String REASONING = """
		{"type":"reasoning","id":"rs_1","encrypted_content":"sealed","summary":[{"type":"summary_text","text":"In short"}]}""";
	private static final String TOOLS = """
		[{"name":"lookup","description":"Looks up","parameters":{"type":"object","properties":{"q":{"type":"string"}}}}]""";
	private static final String OPENAI = "https://api.openai.com/v1";
	private static final String GPT5 = "gpt-5.6-terra";

	private HttpServer server;
	private volatile String answer;
	private volatile String askedPath;
	private volatile ACell asked;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			askedPath = exchange.getRequestURI().getPath();
			asked = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			byte[] body = answer.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "text/event-stream");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) { out.write(body); }
		});
		server.start();
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	private static String event(String type, String fields) {
		return "event: " + type + "\ndata: {\"type\":\"" + type + "\"," + fields + "}\n\n";
	}

	/** The event that ends a response, holding all of it. */
	private static String ended(String status, String output) {
		return event("response." + status, """
			"response":{"id":"resp_1","status":"%s","model":"gpt-6-astra","output":[%s],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}"""
			.formatted(status, output));
	}

	/** A response that makes {@link #CALL}, the last item of its output. */
	private static String called(String output) {
		return event("response.output_item.added", "\"output_index\":0,\"item\":" + CALL)
			+ event("response.output_item.done", "\"output_index\":0,\"item\":" + CALL) + ended("completed", output);
	}

	private Job run(String model, String input) {
		AMap<AString, ACell> own = RT.ensureMap(JSON.parse(input));
		Job job = TestEngine.ENGINE.jobs().invokeOperation("v/ops/langchain/openai", own
			.assoc(Strings.create("apiKey"), Strings.create("scripted"))
			.assoc(Fields.MODEL, Strings.create(model))
			.assoc(Fields.URL, Strings.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")),
			TestEngine.ENGINE.venueContext());
		try {
			job.awaitResult(10_000);
		} catch (JobFailedException failed) {
			// The test reads the outcome from the job
		}
		return job;
	}

	private ACell reply(String input) {
		Job job = run("gpt-6-astra", input);
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		return job.getOutput();
	}

	/** An endpoint a caller names may have only Chat Completions, which GPT-6 can't use and GPT-5 can. */
	@Test
	void onlyGpt6UsesResponsesAtAnotherEndpoint() {
		answer = ended("completed", TEXT);
		run("gpt-6.3-astra", "{}");
		assertEquals("/v1/responses", askedPath);
		run("gpt-5.6-terra", "{\"tools\":" + TOOLS + "}");
		assertEquals("/v1/chat/completions", askedPath);
		assertEquals("none", String.valueOf(RT.getIn(asked, "reasoning_effort")), "it takes tools there only without reasoning");
	}

	@Test
	void gpt5UsesResponsesAtOpenAiUnlessItsDefinitionSaysOtherwise() {
		assertTrue(responses("gpt-5.6-terra", OPENAI, "{}"));
		assertTrue(responses("gpt-5.5-pro", OPENAI, "{}"));
		assertFalse(responses("gpt-5.6-terra", OPENAI, "{\"responsesApi\":false}"));
		assertFalse(responses("gpt-4.1", OPENAI, "{}"));
		assertFalse(responses("gpt-5.4-mini", "https://example.openai.azure.com/openai/v1", "{}"));
		assertTrue(responses("gpt-5.4-mini", "https://example.openai.azure.com/openai/v1", "{\"responsesApi\":true}"));
	}

	private static boolean responses(String model, String url, String options) {
		return ProviderModels.openAi("scripted", url, model, Duration.ofSeconds(5), tuning(options, "{}"))
			.defaultRequestParameters() instanceof OpenAiResponsesChatRequestParameters;
	}

	/** The settings of a call to a model whose definition has these options. */
	private static ModelTuning tuning(String options, String input) {
		return LangChainAdapter.extractTuning(JSON.parse(input), Maps.of("options", JSON.parse(options)));
	}

	/** Asks GPT-5 on the Responses API, as at OpenAI itself. */
	private ACell askGpt5(String input, ACell... messages) {
		StreamedChatModel model = ProviderModels.openAi("scripted", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
			GPT5, Duration.ofSeconds(5), tuning("{\"responsesApi\":true}", input));
		return LangChainAdapter.callModel("openai", GPT5, model, Vectors.of(messages), RT.ensureVector(JSON.parse(TOOLS)), null, Set.of());
	}

	@Test
	void gpt5ReasonsWithToolsUnlessTheCallSetsItsSampling() {
		answer = ended("completed", TEXT);
		ACell question = Maps.of("role", "user", "content", "question");
		askGpt5("{}", question);
		assertEquals("/v1/responses", askedPath);
		assertNull(RT.getIn(asked, "reasoning"), "OpenAI chooses how much");
		assertNull(RT.getIn(asked, "reasoning_effort"));

		askGpt5("{\"temperature\":0}", question);
		assertEquals("none", String.valueOf(RT.getIn(asked, "reasoning", "effort")));

		askGpt5("{\"topP\":0.5,\"providerOptions\":{\"reasoning\":{\"effort\":\"low\"}}}", question);
		assertEquals("low", String.valueOf(RT.getIn(asked, "reasoning", "effort")), "the caller's own choice stands");
	}

	/** The rest refuse an effort of none, so they are sent none of Covia's choosing. */
	@Test
	void gpt6StopsReasoningForSamplingWhereItCan() {
		answer = ended("completed", TEXT);
		for (String model : new String[] {"gpt-6.1-terra", "gpt-6-luna", "gpt-6-sol"}) {
			run(model, "{\"temperature\":0}");
			assertEquals("none", String.valueOf(RT.getIn(asked, "reasoning", "effort")), model);
			run(model, "{}");
			assertNull(RT.getIn(asked, "reasoning", "effort"), model);
		}
		for (String model : new String[] {"gpt-6.3-astra", "gpt-6.2-sol"}) {
			run(model, "{\"temperature\":0}");
			assertNull(RT.getIn(asked, "reasoning", "effort"), model);
		}
	}

	/** An agent saved while its model used Chat Completions holds that API's names. */
	@Test
	void optionsNamedForChatCompletionsGoOutRenamed() {
		answer = ended("completed", TEXT);
		ACell question = Maps.of("role", "user", "content", "question");
		askGpt5("""
			{"providerOptions":{"reasoning_effort":"low","max_completion_tokens":500,"verbosity":"high","service_tier":"flex","seed":7,
			 "tool_choice":{"type":"function","function":{"name":"lookup"}},
			 "response_format":{"type":"json_schema","json_schema":{"name":"Answer","strict":true,"schema":{"type":"object"}}}}}""", question);
		assertEquals(JSON.parse("{\"effort\":\"low\"}"), RT.getIn(asked, "reasoning"));
		assertEquals(CVMLong.create(500), RT.getIn(asked, "max_output_tokens"));
		assertEquals(JSON.parse("""
			{"verbosity":"high","format":{"type":"json_schema","name":"Answer","strict":true,"schema":{"type":"object"}}}"""), RT.getIn(asked, "text"));
		assertEquals(JSON.parse("{\"type\":\"function\",\"name\":\"lookup\"}"), RT.getIn(asked, "tool_choice"));
		assertEquals("flex", String.valueOf(RT.getIn(asked, "service_tier")));
		assertEquals(CVMLong.create(7), RT.getIn(asked, "seed"), "it has no counterpart, so OpenAI says so");
		for (String old : new String[] {"reasoning_effort", "max_completion_tokens", "verbosity", "response_format"}) {
			assertNull(RT.getIn(asked, old), old);
		}

		askGpt5("{\"providerOptions\":{\"reasoning_effort\":\"low\",\"reasoning\":{\"effort\":\"high\",\"summary\":\"auto\"}}}", question);
		assertEquals(JSON.parse("{\"effort\":\"high\",\"summary\":\"auto\"}"), RT.getIn(asked, "reasoning"), "the new form wins");

		askGpt5("{\"temperature\":0,\"providerOptions\":{\"reasoning_effort\":\"low\"}}", question);
		assertEquals("low", String.valueOf(RT.getIn(asked, "reasoning", "effort")), "the caller's own choice stands");
	}

	/** OpenAI wants a reply's reasoning back with the results of its tool calls. */
	@Test
	void reasoningGoesBackBeforeItsToolCall() {
		answer = called(REASONING + "," + CALL);
		ACell question = Maps.of("role", "user", "content", "question");
		ACell reply = askGpt5("{}", question);
		assertNull(RT.getIn(reply, "content"), "reasoning is no part of the answer");

		ACell result = Maps.of("role", "tool", "id", "call_2", "name", "lookup", "content", "found");
		askGpt5("{}", question, reply, result);
		assertEquals("reasoning", String.valueOf(RT.getIn(asked, "input", 1L, "type")));
		assertEquals("sealed", String.valueOf(RT.getIn(asked, "input", 1L, "encrypted_content")));
		assertEquals("In short", String.valueOf(RT.getIn(asked, "input", 1L, "summary", 0L, "text")));
		assertEquals("function_call", String.valueOf(RT.getIn(asked, "input", 2L, "type")));
		assertEquals("found", String.valueOf(RT.getIn(asked, "input", 3L, "output")));

		// Without the call it led to, it stays out
		askGpt5("{}", question, Maps.of("role", "assistant", "content", "", Fields.PROVIDER_STATE, RT.getIn(reply, Fields.PROVIDER_STATE)), question);
		assertEquals(CVMLong.create(2), CVMLong.create(RT.ensureVector(RT.getIn(asked, "input")).count()));
	}

	/** A reply may reason more than once, and say what it is about to do before it does it. */
	@Test
	void everyItemOfAReplyGoesBackInItsPlace() {
		String more = REASONING.replace("sealed", "sealed too").replace("rs_1", "rs_2");
		String about = """
			{"type":"message","id":"msg_2","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"Looking"}]}""";
		String last = REASONING.replace("sealed", "leads nowhere");
		answer = called(String.join(",", REASONING, about, more, CALL, last));
		ACell question = Maps.of("role", "user", "content", "question");
		ACell reply = askGpt5("{}", question);
		assertEquals("Looking", String.valueOf(RT.getIn(reply, "content")));

		ACell result = Maps.of("role", "tool", "id", "call_2", "name", "lookup", "content", "found");
		askGpt5("{}", question, reply, result, Maps.of("role", "assistant", "content", "Done"), question);
		ACell input = RT.getIn(asked, "input");
		assertEquals("[message, reasoning, message, reasoning, function_call, function_call_output, message, message]",
			RT.ensureVector(input).stream().map(item -> String.valueOf(RT.getIn(item, "type"))).toList().toString());
		assertEquals("sealed", String.valueOf(RT.getIn(input, 1L, "encrypted_content")));
		assertNull(RT.getIn(input, 1L, "id"), "OpenAI stores no item to find by its id");
		assertEquals("commentary", String.valueOf(RT.getIn(input, 2L, "phase")));
		assertEquals("Looking", String.valueOf(RT.getIn(input, 2L, "content", 0L, "text")));
		assertEquals("sealed too", String.valueOf(RT.getIn(input, 3L, "encrypted_content")));
		assertEquals("call_2", String.valueOf(RT.getIn(input, 4L, "call_id")));

		// A message that no longer says the same goes back without
		askGpt5("{}", question, RT.ensureMap(reply).assoc(Strings.create("content"), Strings.create("Changed")), result);
		assertFalse(asked.toString().contains("sealed"));
		assertEquals("Changed", String.valueOf(RT.getIn(asked, "input", 1L, "content", 0L, "text")));
	}

	/** GPT-5.6 may say the same in its commentary as in its answer. */
	@Test
	void theAnswerLeavesOutTheCommentaryBeforeIt() {
		String said = """
			{"type":"message","id":"msg_1","role":"assistant","phase":"%s","content":[{"type":"output_text","text":"Paid"}]}""";
		answer = ended("completed", said.formatted("commentary") + "," + said.formatted("final_answer"));
		ACell question = Maps.of("role", "user", "content", "question");
		ACell reply = askGpt5("{}", question);
		assertEquals("Paid", String.valueOf(RT.getIn(reply, "content")));

		askGpt5("{}", question, reply, question);
		assertEquals("commentary", String.valueOf(RT.getIn(asked, "input", 1L, "phase")), "OpenAI gets both back");
		assertEquals("final_answer", String.valueOf(RT.getIn(asked, "input", 2L, "phase")));
		assertEquals(4, RT.ensureVector(RT.getIn(asked, "input")).count());
	}

	@Test
	void aRefusalFailsTheCallWithoutItsText() {
		answer = ended("completed", """
			{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"refusal","refusal":"PROVIDER_FREE_TEXT"}]}""");
		Job refused = run("gpt-6-astra", "{}");
		assertEquals(ModelDeclinedException.CODE, refused.getErrorCode());
		assertEquals(ProviderStop.DECLINED.formatted("openai", "gpt-6-astra", " (refusal)"), refused.getErrorMessage());
		assertFalse(refused.getData().toString().contains("PROVIDER_FREE_TEXT"));
	}

	@Test
	void aReplyCutOffAtItsLimitSaysSo() {
		answer = ended("incomplete", TEXT).replace("\"status\":\"incomplete\"",
			"\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}");
		assertEquals(ProviderStop.LENGTH, RT.getIn(reply("{\"messages\":[{\"role\":\"user\",\"content\":\"question\"}]}"), Fields.FINISH_REASON));
	}

	/** Chat Completions has no place for it. */
	@Test
	void reasoningStaysOutOfChatCompletions() {
		answer = called(REASONING + "," + CALL);
		ACell question = Maps.of("role", "user", "content", "question");
		ACell reply = askGpt5("{}", question);
		run(GPT5, JSON.print(Maps.of("messages", Vectors.of(question, reply))).toString());
		assertEquals("/v1/chat/completions", askedPath);
		assertFalse(asked.toString().contains("sealed"));
	}

	@Test
	void aToolCallGoesOutAndComesBack() {
		answer = called(CALL);
		ACell reply = reply("""
			{"tools":%s,
			 "providerOptions":{"reasoning":{"effort":"low"}},
			 "messages":[{"role":"system","content":"Be brief"},{"role":"user","content":"find it"},
			 {"role":"assistant","toolCalls":[{"id":"call_1","name":"lookup","arguments":{"q":"coffee"}}]},
			 {"role":"tool","id":"call_1","name":"lookup","content":"no coffee"}]}""".formatted(TOOLS));
		assertEquals("call_2", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "id")));
		assertEquals("tea", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "arguments", "q")));
		assertEquals(ProviderStop.TOOL_CALL, RT.getIn(reply, Fields.FINISH_REASON));

		assertEquals("lookup", String.valueOf(RT.getIn(asked, "tools", 0L, "name")));
		assertNotEquals(CVMBool.TRUE, RT.getIn(asked, "tools", 0L, "strict"), "optional parameters stay optional");
		assertEquals("low", String.valueOf(RT.getIn(asked, "reasoning", "effort")));
		assertEquals(CVMBool.FALSE, RT.getIn(asked, "store"));
		assertEquals("system", String.valueOf(RT.getIn(asked, "input", 0L, "role")));
		assertEquals("call_1", String.valueOf(RT.getIn(asked, "input", 2L, "call_id")));
		assertEquals("no coffee", String.valueOf(RT.getIn(asked, "input", 3L, "output")));
	}

	@Test
	void aTextReplyCarriesItsCountsAndReason() {
		answer = event("response.output_text.delta", "\"item_id\":\"msg_1\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hello\"")
			+ ended("completed", TEXT);
		ACell reply = reply("""
			{"messages":[{"role":"user","content":"question"}],
			 "providerOptions":{"text":{"verbosity":"low"}},
			 "responseFormat":{"name":"Answer","schema":{"type":"object","properties":{"a":{"type":"string"}},"required":["a"]}}}""");
		assertEquals("Hello", String.valueOf(RT.getIn(reply, "content")));
		assertEquals(CVMLong.create(15), RT.getIn(reply, "tokens", "total"));
		assertEquals(ProviderStop.STOP, RT.getIn(reply, Fields.FINISH_REASON));
		assertEquals("json_schema", String.valueOf(RT.getIn(asked, "text", "format", "type")));
		assertEquals("low", String.valueOf(RT.getIn(asked, "text", "verbosity")), "a provider option joins what the call sets");
	}

	@Test
	void aFailedOrUnfinishedResponseFailsTheCall() {
		answer = ended("failed", "");
		assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(run("gpt-6-astra", "{}").getErrorCode()));
		answer = event("response.output_text.delta", "\"item_id\":\"msg_1\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hel\"");
		assertEquals(LangChainAdapter.NO_RESPONSE, String.valueOf(run("gpt-6-astra", "{}").getErrorCode()));

		answer = event("response.failed", """
			"response":{"id":"resp_1","status":"failed","instructions":"THE_PROMPT","output":[],"error":{"code":"server_error","message":"Try later"}}""");
		Job failed = run("gpt-6-astra", "{}");
		assertEquals("server_error", String.valueOf(RT.getIn(failed.getInfo(), Fields.PROVIDER_CODE)));
		assertTrue(failed.getErrorMessage().contains("Try later"));
		assertFalse(failed.getErrorMessage().contains("THE_PROMPT"), "only the error, not the response it stands in");
	}
}
