package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.ModelDeclinedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.TestEngine;

/** OpenAI's Responses API: which models use it, what is sent, and how each end of its stream is read (MODELS.md §5.3). */
class OpenAiResponsesTest {

	private static final String CHAT = "/v1/chat/completions";
	private static final String RESPONSES = "/v1/responses";
	private static final String GPT_6 = "gpt-6-astra";

	private static final String CREATED = """
		{"type":"response.created","response":{"id":"resp_1","status":"in_progress","model":"gpt-6-astra","error":null,"output":[]}}""";
	private static final String TEXT_ITEM = """
		{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","content":[]}}""";
	private static final String TEXT_DELTA = """
		{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"Hello"}""";
	private static final String TEXT_OUTPUT = """
		[{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello","annotations":[]}]}]""";
	private static final String CALL = """
		{"type":"function_call","id":"fc_1","call_id":"call_2","name":"lookup","arguments":"{\\"q\\":\\"tea\\"}","status":"completed"}""";

	private HttpServer server;
	private volatile int status;
	private volatile String type;
	private volatile String answer;
	private volatile String askedPath;
	private volatile ACell asked;
	private volatile boolean refusesStreams;
	private final AtomicInteger requests = new AtomicInteger();

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			askedPath = exchange.getRequestURI().getPath();
			asked = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			requests.incrementAndGet();
			boolean refused = refusesStreams && CVMBool.TRUE.equals(RT.getIn(asked, "stream"));
			byte[] body = (refused ? "{\"error\":{\"message\":\"no streams\",\"param\":\"stream\"}}" : answer).getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", type);
			exchange.sendResponseHeaders(refused ? 400 : status, body.length);
			try (var out = exchange.getResponseBody()) { out.write(body); }
		});
		server.start();
		answers(TEXT_ITEM, TEXT_DELTA, ended("completed", TEXT_OUTPUT, ""));
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	/** The server answers with these events, after the one that opens a response. */
	private void answers(String... events) {
		StringBuilder stream = new StringBuilder();
		for (String event : events) append(stream, event);
		answersWith(200, "text/event-stream", append(new StringBuilder(), CREATED).append(stream).toString());
	}

	private static StringBuilder append(StringBuilder stream, String event) {
		return stream.append("event: ").append(RT.getIn(JSON.parse(event), "type").toString()).append("\ndata: ").append(event).append("\n\n");
	}

	private void answersWith(int status, String type, String body) {
		this.status = status;
		this.type = type;
		this.answer = body;
	}

	/** The event that ends a response, which holds all of it. */
	private static String ended(String status, String output, String extra) {
		return "{\"type\":\"response." + status + "\",\"response\":" + response(status, output, extra) + "}";
	}

	private static String response(String status, String output, String extra) {
		return """
			{"id":"resp_1","object":"response","status":"%s","model":"gpt-6-astra","output":%s%s,"usage":{"input_tokens":10,"input_tokens_details":{"cached_tokens":4},"output_tokens":5,"output_tokens_details":{"reasoning_tokens":2},"total_tokens":15}}"""
			.formatted(status, output, extra);
	}

	/** Runs the OpenAI operation on {@code model} with these other inputs, a JSON object. */
	private Job run(String model, String input) {
		AMap<AString, ACell> base = RT.ensureMap(JSON.parse("""
			{"apiKey":"scripted","messages":[{"role":"user","content":"question"}]}"""));
		AMap<AString, ACell> own = RT.ensureMap(JSON.parse(input));
		Job job = TestEngine.ENGINE.jobs().invokeOperation("v/ops/langchain/openai", base.merge(own)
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

	private ACell reply(String model, String input) {
		Job job = run(model, input);
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		return job.getOutput();
	}

	private Job failure() {
		Job job = run(GPT_6, "{}");
		assertEquals(Status.FAILED, job.getStatus(), "not a reply");
		return job;
	}

	private static final String TOOLS = """
		"tools":[{"name":"lookup","description":"Looks up","parameters":{"type":"object","properties":{"q":{"type":"string"},"n":{"type":"integer"}},"required":["q"]}}]""";

	/** The first item of the request's input of this type or role, or null. */
	private AMap<AString, ACell> sent(String member, String value) {
		AVector<ACell> items = RT.ensureVector(RT.getIn(asked, "input"));
		for (long i = 0; i < items.count(); i++) {
			if (value.equals(String.valueOf(RT.getIn(items.get(i), member)))) return RT.ensureMap(items.get(i));
		}
		return null;
	}

	@Test
	void theApiFollowsTheModelsFamilyUnlessTheCallSays() {
		for (String model : new String[] {"gpt-6-astra", "gpt-6-luna", "gpt-6.3-astra"}) {
			reply(model, "{}");
			assertEquals(RESPONSES, askedPath, model);
		}
		reply("gpt-5.6-terra", "{\"modelOptions\":{\"api\":\"responses\"}," + TOOLS + "}");
		assertEquals(RESPONSES, askedPath, "a call may ask for it");
		assertNull(RT.getIn(asked, "reasoning"), "tools need no reasoning effort of none there");

		answersWith(200, "application/json", """
			{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""");
		for (String model : new String[] {"gpt-5.6-terra", "gpt-4.1"}) {
			reply(model, "{" + TOOLS + "}");
			assertEquals(CHAT, askedPath, model);
		}
		reply(GPT_6, "{\"modelOptions\":{\"api\":\"chat\"}}");
		assertEquals(CHAT, askedPath, "or for the other");
		assertThrows(InvalidInputException.class, () -> run(GPT_6, "{\"modelOptions\":{\"api\":\"assistants\"}}"));
	}

	@Test
	void aToolCallGoesOutAndComesBack() {
		answers("{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":" + CALL.replace("{\\\"q\\\":\\\"tea\\\"}", "") + "}",
			"{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\",\"output_index\":0,\"delta\":\"{\\\"q\\\":\\\"tea\\\"}\"}",
			"{\"type\":\"response.function_call_arguments.done\",\"item_id\":\"fc_1\",\"output_index\":0,\"arguments\":\"{\\\"q\\\":\\\"tea\\\"}\"}",
			"{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":" + CALL + "}",
			ended("completed", "[" + CALL + "]", ""));
		ACell reply = reply(GPT_6, "{" + TOOLS + """
			,"messages":[{"role":"system","content":"Be brief"},{"role":"user","content":"find it"},
			 {"role":"assistant","toolCalls":[{"id":"call_1","name":"lookup","arguments":{"q":"coffee"}}]},
			 {"role":"tool","id":"call_1","name":"lookup","content":"no coffee"},
			 {"role":"system","content":"Late notice"}]}""");

		assertEquals("call_2", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "id")));
		assertEquals("lookup", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "name")));
		assertEquals("tea", String.valueOf(RT.getIn(reply, "toolCalls", 0L, "arguments", "q")));
		assertEquals(ProviderStop.TOOL_CALL, RT.getIn(reply, Fields.FINISH_REASON));

		assertEquals(CVMBool.TRUE, RT.getIn(asked, "stream"));
		assertEquals(CVMBool.FALSE, RT.getIn(asked, "store"), "OpenAI keeps no copy");
		assertEquals("lookup", String.valueOf(RT.getIn(asked, "tools", 0L, "name")));
		assertNotEquals(CVMBool.TRUE, RT.getIn(asked, "tools", 0L, "strict"), "optional parameters stay optional");
		assertEquals("call_1", String.valueOf(RT.getIn(sent("type", "function_call"), "call_id")));
		assertNull(RT.getIn(sent("type", "function_call"), "id"), "an item id would need the stored response it came from");
		assertEquals("call_1", String.valueOf(RT.getIn(sent("type", "function_call_output"), "call_id")));
		assertEquals("no coffee", String.valueOf(RT.getIn(sent("type", "function_call_output"), "output")));
		String input = String.valueOf(asked);
		assertTrue(input.contains("Be brief"), input);
		assertTrue(input.indexOf("Late notice") > input.indexOf("no coffee"), "a late instruction keeps its place: " + input);
	}

	@Test
	void aReplyCarriesItsTextCountsAndReason() {
		ACell reply = reply(GPT_6, """
			{"providerOptions":{"text":{"verbosity":"low"},"reasoning":{"effort":"low"}},
			 "responseFormat":{"name":"Answer","schema":{"type":"object","properties":{"a":{"type":"string"}},"required":["a"]}}}""");
		assertEquals("Hello", String.valueOf(RT.getIn(reply, "content")));
		assertEquals(ProviderStop.STOP, RT.getIn(reply, Fields.FINISH_REASON));
		assertEquals(CVMLong.create(10), RT.getIn(reply, "tokens", "input"));
		assertEquals(CVMLong.create(5), RT.getIn(reply, "tokens", "output"));
		assertEquals(CVMLong.create(15), RT.getIn(reply, "tokens", "total"));

		assertEquals("low", String.valueOf(RT.getIn(asked, "reasoning", "effort")));
		assertEquals("low", String.valueOf(RT.getIn(asked, "text", "verbosity")), "beside the format");
		assertEquals("json_schema", String.valueOf(RT.getIn(asked, "text", "format", "type")));
		assertEquals(CVMBool.TRUE, RT.getIn(asked, "text", "format", "strict"));
		assertNull(RT.getIn(asked, "temperature"), "a sampling setting is sent only when given");
		reply(GPT_6, "{\"temperature\":0.5,\"topP\":0.9}");
		assertEquals("0.5", String.valueOf(RT.getIn(asked, "temperature")));
		assertEquals("0.9", String.valueOf(RT.getIn(asked, "top_p")));
	}

	@Test
	void anAnswerThatIsNoStreamIsRead() {
		answersWith(200, "application/json", response("completed", TEXT_OUTPUT, ""));
		assertEquals("Hello", String.valueOf(RT.getIn(reply(GPT_6, "{}"), "content")));
	}

	/** Refusing a stream runs nothing, so the request goes once more, unstreamed; no other failure is sent again. */
	@Test
	void aProviderThatRefusesToStreamIsAskedOnceMore() {
		refusesStreams = true;
		answersWith(200, "application/json", response("completed", TEXT_OUTPUT, ""));
		assertEquals("Hello", String.valueOf(RT.getIn(reply(GPT_6, "{}"), "content")));
		assertEquals(2, requests.get());

		requests.set(0);
		answersWith(500, "application/json", "{\"error\":{\"code\":\"server_error\"}}");
		assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(failure().getErrorCode()));
		assertEquals(2, requests.get(), "the provider may have run the second");
	}

	@Test
	void aReplyCutOffByALimitSaysSo() {
		answers(TEXT_ITEM, TEXT_DELTA, ended("incomplete", TEXT_OUTPUT, ",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}"));
		assertEquals(ProviderStop.LENGTH, RT.getIn(reply(GPT_6, "{}"), Fields.FINISH_REASON));
	}

	@Test
	void aFilteredReplyIsDeclined() {
		answers(TEXT_ITEM, TEXT_DELTA, ended("incomplete", TEXT_OUTPUT, ",\"incomplete_details\":{\"reason\":\"content_filter\"}"));
		assertEquals(ModelDeclinedException.CODE, failure().getErrorCode());
	}

	@Test
	void aFailureInsideTheStreamCarriesTheProvidersCode() {
		answers(ended("failed", "[]", ",\"error\":{\"code\":\"server_error\",\"message\":\"PROVIDER_TEXT\"}"));
		Job failed = failure();
		assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(failed.getErrorCode()));
		assertEquals("server_error", String.valueOf(RT.getIn(failed.getInfo(), Fields.PROVIDER_CODE)));

		answers("{\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"slow down\",\"param\":null}");
		assertEquals("rate_limit_exceeded", String.valueOf(RT.getIn(failure().getInfo(), Fields.PROVIDER_CODE)));
	}

	@Test
	void aStreamThatStopsEarlyIsNoReply() {
		answers(TEXT_ITEM, TEXT_DELTA);
		Job cut = failure();
		assertEquals(LangChainAdapter.NO_RESPONSE, String.valueOf(cut.getErrorCode()));
		assertFalse(cut.getErrorMessage().isBlank());
	}

	@Test
	void aRefusedRequestSaysWhy() {
		answersWith(401, "application/json", "{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"no\"}}");
		Job refused = failure();
		assertEquals(LangChainAdapter.PROVIDER_ERROR, String.valueOf(refused.getErrorCode()));
		assertEquals(CVMLong.create(401), RT.getIn(refused.getInfo(), Fields.HTTP_STATUS));
		assertEquals("invalid_api_key", String.valueOf(RT.getIn(refused.getInfo(), Fields.PROVIDER_CODE)));
	}
}
