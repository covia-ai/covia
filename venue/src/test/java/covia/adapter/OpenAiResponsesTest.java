package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.TestEngine;

/** GPT-6 models on OpenAI's Responses API, against a local server (MODELS.md §5.3). */
class OpenAiResponsesTest {

	private static final String CALL = """
		{"type":"function_call","id":"fc_1","call_id":"call_2","name":"lookup","arguments":"{\\"q\\":\\"tea\\"}","status":"completed"}""";
	private static final String TEXT = """
		{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello","annotations":[]}]}""";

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

	@Test
	void onlyGpt6UsesResponses() {
		answer = ended("completed", TEXT);
		run("gpt-6.3-astra", "{}");
		assertEquals("/v1/responses", askedPath);
		run("gpt-5.6-terra", "{}");
		assertEquals("/v1/chat/completions", askedPath);
	}

	@Test
	void aToolCallGoesOutAndComesBack() {
		answer = event("response.output_item.added", "\"output_index\":0,\"item\":" + CALL)
			+ event("response.output_item.done", "\"output_index\":0,\"item\":" + CALL) + ended("completed", CALL);
		ACell reply = reply("""
			{"tools":[{"name":"lookup","description":"Looks up","parameters":{"type":"object","properties":{"q":{"type":"string"}}}}],
			 "providerOptions":{"reasoning":{"effort":"low"}},
			 "messages":[{"role":"system","content":"Be brief"},{"role":"user","content":"find it"},
			 {"role":"assistant","toolCalls":[{"id":"call_1","name":"lookup","arguments":{"q":"coffee"}}]},
			 {"role":"tool","id":"call_1","name":"lookup","content":"no coffee"}]}""");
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
			 "responseFormat":{"name":"Answer","schema":{"type":"object","properties":{"a":{"type":"string"}},"required":["a"]}}}""");
		assertEquals("Hello", String.valueOf(RT.getIn(reply, "content")));
		assertEquals(CVMLong.create(15), RT.getIn(reply, "tokens", "total"));
		assertEquals(ProviderStop.STOP, RT.getIn(reply, Fields.FINISH_REASON));
		assertEquals("json_schema", String.valueOf(RT.getIn(asked, "text", "format", "type")));
	}

	@Test
	void aFailedOrUnfinishedResponseFailsTheCall() {
		answer = ended("failed", "");
		assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(run("gpt-6-astra", "{}").getErrorCode()));
		answer = event("response.output_text.delta", "\"item_id\":\"msg_1\",\"output_index\":0,\"content_index\":0,\"delta\":\"Hel\"");
		assertEquals(LangChainAdapter.NO_RESPONSE, String.valueOf(run("gpt-6-astra", "{}").getErrorCode()));
	}
}
