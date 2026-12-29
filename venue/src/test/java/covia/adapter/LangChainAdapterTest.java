package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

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

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.anthropic.AnthropicChatRequestParameters;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicRedactedThinkingContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicRole;
import dev.langchain4j.model.anthropic.internal.api.AnthropicThinkingContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolResultContent;
import dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;

import covia.adapter.agent.AbstractLLMAdapter;
import covia.adapter.agent.ConversationRenderer;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.ResponseException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Asset;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Unit tests for LangChainAdapter conversion methods.
 */
public class LangChainAdapterTest {

	// ========== #91 regression: silent fallback when secret resolution fails ==========

	/**
	 * #91: When the configured secret cannot be resolved (no secret stored,
	 * or the concurrent-resolution race), the adapter must return a clear
	 * Status.failure inside its CompletableFuture — not throw synchronously,
	 * not silently call the provider with junk auth.
	 */
	@Test
	public void testAnthropicMissingSecretReturnsClearError() throws Exception {
		assertMissingSecretReportsClearly("langchain:anthropic", "ANTHROPIC_API_KEY");
	}

	@Test
	public void testOpenAiMissingSecretReturnsClearError() throws Exception {
		assertMissingSecretReportsClearly("langchain:openai", "OPENAI_API_KEY");
	}

	/**
	 * #91: When the caller passes an apiKey of the form "/s/<name>" but the
	 * named secret can't be resolved, the literal "/s/<name>" must NOT be
	 * passed through to the provider as the API key. (Doing so would cause
	 * a 401 with a confusing message — exactly what the bug report saw.)
	 */
	@Test
	public void testAnthropicUnresolvedSecretRefReturnsClearError() throws Exception {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = RequestContext.of(covia.venue.TestEngine.uniqueDID("unresolved-secret-ref"));

		AMap<AString, ACell> meta = Maps.of(
			Strings.create("operation"), Maps.of(
				Strings.create("adapter"), Strings.create("langchain:anthropic")
			)
		);
		ACell input = Maps.of(
			Strings.create("prompt"), Strings.create("hi"),
			Strings.create("apiKey"), Strings.create("/s/anthropic"),
			Strings.create("url"), Strings.create("http://127.0.0.1:1/")
		);

		LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
		assertFailedFutureMentioning(adapter.invokeFuture(ctx, meta, input), "/s/anthropic");
	}

	private static void assertMissingSecretReportsClearly(String adapterOp, String secretName) throws Exception {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = RequestContext.of(covia.venue.TestEngine.uniqueDID("missing-secret-" + secretName));

		AMap<AString, ACell> meta = Maps.of(
			Strings.create("operation"), Maps.of(
				Strings.create("adapter"), Strings.create(adapterOp),
				Strings.create("secretKey"), Strings.create(secretName)
			)
		);
		ACell input = Maps.of(
			Strings.create("prompt"), Strings.create("hi"),
			// Closed port so an accidental HTTP call would fail fast — but the
			// fix should make the adapter fail BEFORE attempting any dial.
			Strings.create("url"), Strings.create("http://127.0.0.1:1/")
		);

		LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
		assertFailedFutureMentioning(adapter.invokeFuture(ctx, meta, input), secretName);
	}

	private static Throwable assertFailedFuture(java.util.concurrent.CompletableFuture<ACell> future,
			Class<? extends Throwable> expectedType) {
		var ex = assertThrows(java.util.concurrent.ExecutionException.class,
			() -> future.get(10, java.util.concurrent.TimeUnit.SECONDS),
			"Expected failed future (#780)");
		Throwable cause = ex.getCause();
		assertNotNull(cause, "Failure must carry a cause");
		assertTrue(expectedType.isInstance(cause),
			"Expected " + expectedType.getSimpleName() + ", got " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
		return cause;
	}

	private static void assertFailedFutureMentioning(java.util.concurrent.CompletableFuture<ACell> future, String hint) {
		Throwable cause = assertFailedFuture(future, covia.adapter.agent.CannotContinueException.class);
		String message = cause.getMessage();
		assertNotNull(message, "Failure must carry a message");
		String lower = message.toLowerCase();
		assertTrue(lower.contains("api key") || lower.contains("secret"),
			"Failure message should mention API key / secret, got: " + message);
		assertTrue(message.contains(hint),
			"Failure message should reference the secret name/ref '" + hint + "', got: " + message);
	}

	@Test
	public void testModelOpFailuresFailTheJob() throws Exception {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = RequestContext.of(covia.venue.TestEngine.uniqueDID("model-op-fail-job"));

		// Missing API key fails the job itself (Status.FAILED), not COMPLETE with {status: FAILED} (#780).
		covia.grid.Job noKey = engine.jobs().invokeOperation("v/ops/langchain/openai",
			Maps.of("prompt", "hi"), ctx);
		covia.venue.TestEngine.awaitJob(noKey, covia.grid.Job::isFinished, 5000, () -> "missing key job");
		assertEquals(Status.FAILED, noKey.getStatus(), "missing API key must fail the job");
		assertEquals(LangChainAdapter.NOT_SENT, noKey.getErrorCode());
		assertEquals(LangChainAdapter.REASON_NO_KEY, RT.getIn(noKey.getInfo(), covia.api.Fields.REASON));
		assertTrue(noKey.getErrorMessage() != null && noKey.getErrorMessage().contains("API key not found"),
			"error: " + noKey.getErrorMessage());

		// Invalid URL fails the job with InvalidInputException.
		covia.grid.Job badUrl = engine.jobs().invokeOperation("v/ops/langchain/openai",
			Maps.of("prompt", "hi", "url", "not a url"), ctx);
		covia.venue.TestEngine.awaitJob(badUrl, covia.grid.Job::isFinished, 5000, () -> "bad url job");
		assertEquals(Status.FAILED, badUrl.getStatus(), "invalid url must fail the job");

		// SSRF-refused loopback URL fails the job.
		covia.grid.Job ssrf = engine.jobs().invokeOperation("v/ops/langchain/openai",
			Maps.of("prompt", "hi", "apiKey", "sk-test", "url", "http://127.0.0.1:9/v1"), ctx);
		covia.venue.TestEngine.awaitJob(ssrf, covia.grid.Job::isFinished, 5000, () -> "ssrf job");
		assertEquals(Status.FAILED, ssrf.getStatus(), "SSRF-refused url must fail the job");
	}

	// ========== toResponseFormat ==========

	@Test
	public void testResponseFormatNull() {
		assertNull(LangChainAdapter.toResponseFormat(null));
	}

	@Test
	public void testResponseFormatTextString() {
		assertNull(LangChainAdapter.toResponseFormat(Strings.create("text")));
	}

	@Test
	public void testResponseFormatJsonString() {
		ResponseFormat rf = LangChainAdapter.toResponseFormat(Strings.create("json"));
		assertNotNull(rf);
		assertEquals(ResponseFormatType.JSON, rf.type());
		assertNull(rf.jsonSchema(), "Simple JSON mode should have no schema");
	}

	@Test
	public void testResponseFormatUnknownString() {
		assertNull(LangChainAdapter.toResponseFormat(Strings.create("xml")));
	}

	@Test
	public void testResponseFormatSchemaMap() {
		ACell responseFormat = Maps.of(
			"name", "Person",
			"schema", Maps.of(
				"type", "object",
				"properties", Maps.of(
					"name", Maps.of("type", "string", "description", "Person's name"),
					"age", Maps.of("type", "integer", "description", "Age in years")
				),
				"required", Vectors.of("name")
			)
		);

		ResponseFormat rf = LangChainAdapter.toResponseFormat(responseFormat);
		assertNotNull(rf);
		assertEquals(ResponseFormatType.JSON, rf.type());
		assertNotNull(rf.jsonSchema(), "Schema map should produce a JsonSchema");
		assertEquals("Person", rf.jsonSchema().name());
		assertNotNull(rf.jsonSchema().rootElement(), "Should have a root element");
	}

	@Test
	public void testResponseFormatMapNoSchema() {
		ACell responseFormat = Maps.of("name", "Anything");

		ResponseFormat rf = LangChainAdapter.toResponseFormat(responseFormat);
		assertNotNull(rf);
		assertEquals(ResponseFormatType.JSON, rf.type());
		assertNull(rf.jsonSchema(), "Map without schema should fall back to simple JSON mode");
	}

	@Test
	public void testResponseFormatDefaultName() {
		ACell responseFormat = Maps.of(
			"schema", Maps.of(
				"type", "object",
				"properties", Maps.of(
					"result", Maps.of("type", "string")
				)
			)
		);

		ResponseFormat rf = LangChainAdapter.toResponseFormat(responseFormat);
		assertNotNull(rf);
		assertEquals("response", rf.jsonSchema().name(), "Should default to 'response' name");
	}

	// ========== toAssistantMessage ==========

	@Test
	public void testToAssistantMessageText() {
		AiMessage ai = AiMessage.from("Hello world");
		ACell msg = LangChainAdapter.toAssistantMessage(ai);

		assertEquals(Strings.create("assistant"), RT.getIn(msg, "role"));
		assertEquals(Strings.create("Hello world"), RT.getIn(msg, "content"));
		assertNull(RT.getIn(msg, "toolCalls"));
	}

	@Test
	public void testToAssistantMessageStripThink() {
		AiMessage ai = AiMessage.from("<think>reasoning here</think>The answer is 42");
		ACell msg = LangChainAdapter.toAssistantMessage(ai);

		assertEquals(Strings.create("The answer is 42"), RT.getIn(msg, "content"));
	}

	@Test
	public void testToAssistantMessageCanonicalisesOpenAiStyleArguments() {
		AiMessage ai = new AiMessage(null, List.of(ToolExecutionRequest.builder()
			.id("toolu_1")
			.name("agent_create")
			.arguments("{\"agentId\":\"Worker1\",\"config\":\"v/agents/templates/worker\"}")
			.build()));

		ACell msg = LangChainAdapter.toAssistantMessage(ai);
		ACell arguments = RT.getIn(msg, "toolCalls", 0L, "arguments");
		assertInstanceOf(AMap.class, arguments,
			"provider JSON text must not leak into the canonical conversation");
		assertEquals("Worker1", RT.getIn(arguments, "agentId").toString());
		assertEquals("v/agents/templates/worker", RT.getIn(arguments, "config").toString());
	}

	@Test
	public void testToAssistantMessageRetainsMalformedArgumentsForAudit() {
		AiMessage ai = new AiMessage(null, List.of(ToolExecutionRequest.builder()
			.id("toolu_bad").name("agent_create").arguments("{broken").build()));

		ACell msg = LangChainAdapter.toAssistantMessage(ai);
		assertEquals(Strings.create("{broken"), RT.getIn(msg, "toolCalls", 0L, "arguments"),
			"the tool loop needs the exact provider output to report a useful error");
	}

	@Test
	public void testToAssistantMessageNormalisesInvalidProviderToolCallId() {
		AiMessage ai = new AiMessage(null, List.of(ToolExecutionRequest.builder()
			.id("provider:id/1").name("search").arguments("{}").build()));

		AString id = RT.ensureString(RT.getIn(
			LangChainAdapter.toAssistantMessage(ai), "toolCalls", 0L, "id"));
		assertTrue(id.toString().matches("[A-Za-z0-9_-]+"), id.toString());
	}

	/** A provider's response holding this message. */
	private static ChatResponse reply(AiMessage message) {
		return ChatResponse.builder().aiMessage(message).build();
	}

	@Test
	public void testAnthropicToolReplyRoundTripsOptionalProviderState() {
		AiMessage ai = AiMessage.builder()
			.text("I will inspect it.")
			.thinking("Check the relevant source.")
			.toolExecutionRequests(List.of(ToolExecutionRequest.builder()
				.id("toolu_1").name("covia_read").arguments("{\"path\":\"w/report\"}").build()))
			.attributes(Map.of(
				AnthropicMapper.THINKING_SIGNATURE_KEY, "signed-state",
				AnthropicMapper.REDACTED_THINKING_KEY, List.of("opaque-redacted-state")))
			.build();

		ACell stored = LangChainAdapter.toAssistantMessage(reply(ai), "anthropic", "claude-sonnet-5");
		assertEquals("anthropic", RT.getIn(stored, "providerState", "provider").toString());
		assertEquals("claude-sonnet-5", RT.getIn(stored, "providerState", "model").toString());
		assertEquals("thinking", RT.getIn(stored, "providerState", "blocks", 0L, "type").toString());
		assertEquals("signed-state",
			RT.getIn(stored, "providerState", "blocks", 0L, "signature").toString());
		assertEquals("redacted_thinking",
			RT.getIn(stored, "providerState", "blocks", 1L, "type").toString());

		List<ChatMessage> restored = LangChainAdapter.toChatMessages(
			Vectors.of(stored), Set.of(0L), "anthropic", "claude-sonnet-5");
		AiMessage replay = assertInstanceOf(AiMessage.class, restored.get(0));
		assertEquals("Check the relevant source.", replay.thinking());
		assertEquals("signed-state", replay.attributes().get(AnthropicMapper.THINKING_SIGNATURE_KEY));
		assertEquals(List.of("opaque-redacted-state"),
			replay.attributes().get(AnthropicMapper.REDACTED_THINKING_KEY));
		assertEquals("ephemeral", replay.attributes().get("cache_control"),
			"cache marking must compose with, not replace, provider state");

		List<AnthropicMessage> wire = AnthropicMapper.toAnthropicMessages(restored, true);
		assertInstanceOf(AnthropicThinkingContent.class, wire.get(0).content.get(0));
		assertInstanceOf(AnthropicRedactedThinkingContent.class, wire.get(0).content.get(1));
	}

	@Test
	public void testProviderStateIsOptionalAndBoundToProviderAndModel() {
		AiMessage toolReply = AiMessage.builder()
			.thinking("private continuation")
			.toolExecutionRequests(List.of(ToolExecutionRequest.builder()
				.id("call_1").name("search").arguments("{}").build()))
			.attributes(Map.of(AnthropicMapper.THINKING_SIGNATURE_KEY, "sig"))
			.build();
		ACell anthropic = LangChainAdapter.toAssistantMessage(
			reply(toolReply), "anthropic", "claude-sonnet-5");

		AiMessage otherModel = assertInstanceOf(AiMessage.class,
			LangChainAdapter.toChatMessages(Vectors.of(anthropic), Set.of(),
				"anthropic", "claude-opus-5").get(0));
		AiMessage otherProvider = assertInstanceOf(AiMessage.class,
			LangChainAdapter.toChatMessages(Vectors.of(anthropic), Set.of(),
				"openai", "claude-sonnet-5").get(0));
		assertNull(otherModel.thinking(), "state from a different model must not be replayed");
		assertNull(otherProvider.thinking(), "state from a different provider must not be replayed");

		assertNull(RT.getIn(LangChainAdapter.toAssistantMessage(
			reply(toolReply), "openai", "gpt-5.6-terra"), Fields.PROVIDER_STATE));
		assertNotNull(RT.getIn(LangChainAdapter.toAssistantMessage(
			reply(AiMessage.builder().text("done").thinking("finished").build()),
			"anthropic", "claude-sonnet-5"), Fields.PROVIDER_STATE),
			"final-answer thinking belongs to subsequent turns' prefix");

		// Existing conversation entries have no providerState and remain valid.
		AiMessage legacy = assertInstanceOf(AiMessage.class,
			LangChainAdapter.toChatMessages(Vectors.of(Maps.of(
				"role", "assistant", "content", "old record")), Set.of(),
				"anthropic", "claude-sonnet-5").get(0));
		assertEquals("old record", legacy.text());
		assertNull(legacy.thinking());
	}

	@Test
	public void thinkingSurvivesFinalAnswersAndEmptyRepliesAcrossStoredTurns() throws Exception {
		AVector<ACell> stored = Vectors.empty();
		for (int turn = 0; turn < 3; turn++) {
			AiMessage.Builder builder = AiMessage.builder().thinking("")
				.attributes(Map.of(AnthropicMapper.THINKING_SIGNATURE_KEY, "signature-" + turn));
			if (turn != 1) builder.toolExecutionRequests(List.of(ToolExecutionRequest.builder()
				.id("call_" + turn).name("search").arguments("{}").build()));
			else builder.text("Final answer");
			stored = stored.conj(LangChainAdapter.toAssistantMessage(reply(builder.build()), "anthropic", "test"));
			if (turn == 1) stored = stored.conj(Maps.of("role", "user", "content", "Follow up"));
		}
		stored = stored.conj(LangChainAdapter.toAssistantMessage(reply(AiMessage.builder()
			.attributes(Map.of(AnthropicMapper.THINKING_SIGNATURE_KEY, "empty-final")).build()),
			"anthropic", "test"));
		// Exercise the same cell encoding used by durable conversation records.
		AVector<ACell> reloaded = RT.ensureVector(convex.core.cvm.CVMEncoder.INSTANCE.decodeMultiCell(
			convex.core.data.Format.encodeMultiCell(stored, true)));
		AVector<ACell> sent = LangChainAdapter.withoutSilentTurns(reloaded, Set.of(), "anthropic", "test").messages();
		assertEquals(5, sent.count(), "signed empty replies survive filtering before system-message placement");
		assertEquals(4, LangChainAdapter.withoutSilentTurns(reloaded, Set.of(), "anthropic", "other").messages().count());
		List<ChatMessage> replay = LangChainAdapter.toChatMessages(sent, Set.of(), "anthropic", "test");
		assertEquals(5, replay.size());
		List<AnthropicMessage> wire = AnthropicMapper.toAnthropicMessages(replay, true);
		for (int i : new int[] {0, 1, 3, 4}) {
			AnthropicThinkingContent thinking = assertInstanceOf(AnthropicThinkingContent.class,
				wire.get(i).content.get(0));
			assertEquals("", thinking.thinking);
			assertEquals(i == 4 ? "empty-final" : "signature-" + (i == 3 ? 2 : i), thinking.signature);
		}
		assertEquals("Final answer", RT.getIn(stored.get(1), "content").toString());
		assertNull(RT.getIn(stored.get(4), "content"));
	}

	@Test
	public void testToAssistantMessageWithTokens() {
		ChatResponse response = ChatResponse.builder()
			.aiMessage(AiMessage.from("Hi"))
			.tokenUsage(new TokenUsage(12, 3, 15))
			.finishReason(FinishReason.STOP)
			.build();
		ACell msg = LangChainAdapter.toAssistantMessage(response);

		assertEquals(Strings.create("Hi"), RT.getIn(msg, "content"));
		assertEquals(convex.core.data.prim.CVMLong.create(12), RT.getIn(msg, "tokens", "input"));
		assertEquals(convex.core.data.prim.CVMLong.create(3),  RT.getIn(msg, "tokens", "output"));
		assertEquals(convex.core.data.prim.CVMLong.create(15), RT.getIn(msg, "tokens", "total"));
		assertEquals(Strings.create("stop"), RT.getIn(msg, "finishReason"));
	}

	@Test
	public void testToAssistantMessageNoTokens() {
		// Provider didn't report usage — fields should be omitted, not zero
		ChatResponse response = ChatResponse.builder()
			.aiMessage(AiMessage.from("Hi"))
			.build();
		ACell msg = LangChainAdapter.toAssistantMessage(response);

		assertEquals(Strings.create("Hi"), RT.getIn(msg, "content"));
		assertNull(RT.getIn(msg, "tokens"),
			"Absent token usage must not produce a tokens map");
		assertNull(RT.getIn(msg, "finishReason"),
			"Absent finish reason must not produce a finishReason field");
	}

	@Test
	public void testToAssistantMessagePartialTokens() {
		// Some providers report total only, or input+output without total.
		// Missing sub-counts must be omitted, not written as zero.
		ChatResponse response = ChatResponse.builder()
			.aiMessage(AiMessage.from("Hi"))
			.tokenUsage(new TokenUsage(null, null, 50))
			.build();
		ACell msg = LangChainAdapter.toAssistantMessage(response);

		assertNull(RT.getIn(msg, "tokens", "input"));
		assertNull(RT.getIn(msg, "tokens", "output"));
		assertEquals(convex.core.data.prim.CVMLong.create(50), RT.getIn(msg, "tokens", "total"));
	}

	@Test
	public void testToAssistantMessageZeroTokensPreserved() {
		// Reported zero is real data (e.g. tool-call-only response with no
		// output text). Distinct from "provider didn't report this count" —
		// must be written, not dropped.
		ChatResponse response = ChatResponse.builder()
			.aiMessage(AiMessage.from(""))
			.tokenUsage(new TokenUsage(10, 0, 10))
			.build();
		ACell msg = LangChainAdapter.toAssistantMessage(response);

		assertEquals(convex.core.data.prim.CVMLong.create(10), RT.getIn(msg, "tokens", "input"));
		assertEquals(convex.core.data.prim.CVMLong.create(0),  RT.getIn(msg, "tokens", "output"));
		assertEquals(convex.core.data.prim.CVMLong.create(10), RT.getIn(msg, "tokens", "total"));
	}

	// ========== toChatMessages ==========

	@Test
	public void testToChatMessagesBasic() {
		var messages = Vectors.of(
			Maps.of("role", "system", "content", "Be helpful"),
			Maps.of("role", "user", "content", "Hello")
		);

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		assertEquals(2, result.size());
		assertInstanceOf(SystemMessage.class, result.get(0));
		assertInstanceOf(UserMessage.class, result.get(1));
	}

	@Test
	public void testToChatMessagesRendersStructuredAgentRequestAsJson() {
		ACell request = Maps.of("task", "echo marker", "marker", "COVIA-349");
		var messages = Vectors.of(Maps.of(
			"role", "user", "content", request));

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		UserMessage user = assertInstanceOf(UserMessage.class, result.get(0));
		assertEquals(JSON.print(request).toString(), user.singleText());
	}

	@Test
	public void testToChatMessagesToolResult() {
		var messages = Vectors.of(
			Maps.of("role", "tool", "id", "call_1", "name", "search", "content", "{\"results\": []}")
		);

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		assertEquals(1, result.size());
		assertInstanceOf(ToolExecutionResultMessage.class, result.get(0));
	}

	@Test
	public void testToChatMessagesRepairsLegacyIdsWithoutBreakingPairing() {
		String legacy = "context:2:skills/review";
		var messages = Vectors.of(
			Maps.of("role", "assistant", "toolCalls", Vectors.of(Maps.of(
				"id", legacy, "name", "loaded_context", "arguments", Maps.empty()))),
			Maps.of("role", "tool", "id", legacy, "name", "loaded_context", "content", "data"));

		List<ChatMessage> converted = LangChainAdapter.toChatMessages(messages);
		String callId = assertInstanceOf(AiMessage.class, converted.get(0))
			.toolExecutionRequests().get(0).id();
		String resultId = assertInstanceOf(ToolExecutionResultMessage.class, converted.get(1)).id();
		assertTrue(callId.matches("[A-Za-z0-9_-]+"), callId);
		assertEquals(callId, resultId);
	}

	@Test
	public void testToChatMessagesSerialisesStructuredArgumentsAtProviderBoundary() {
		ACell arguments = Maps.of(
			"agentId", "Worker1",
			"config", "v/agents/templates/worker");
		var messages = Vectors.of(Maps.of(
			"role", "assistant",
			"toolCalls", Vectors.of(Maps.of(
				"id", "toolu_1", "name", "agent_create", "arguments", arguments))));

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		AiMessage assistant = assertInstanceOf(AiMessage.class, result.get(0));
		assertEquals(JSON.print(arguments).toString(),
			assistant.toolExecutionRequests().get(0).arguments());
	}

	@Test
	public void testToChatMessagesAcceptsLegacyStringArguments() {
		String legacy = "{\"path\":\"w/report\"}";
		var messages = Vectors.of(Maps.of(
			"role", "assistant",
			"toolCalls", Vectors.of(Maps.of(
				"id", "call_old", "name", "covia_read", "arguments", legacy))));

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		AiMessage assistant = assertInstanceOf(AiMessage.class, result.get(0));
		assertEquals(legacy, assistant.toolExecutionRequests().get(0).arguments());
	}

	@Test
	public void testToChatMessagesPreservesAnthropicToolErrorFlag() {
		var messages = Vectors.of(Maps.of(
			"role", "tool", "id", "call_bad", "name", "search",
			"content", "Error: unavailable", "isError", CVMBool.TRUE));

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		ToolExecutionResultMessage tool = assertInstanceOf(
			ToolExecutionResultMessage.class, result.get(0));
		assertEquals(Boolean.TRUE, tool.isError());
	}

	@Test
	public void testATurnThatEndedWithoutAReplyIsNotSentBack() {
		// The agent let the first message pass; the next request carries both
		// messages and no empty assistant turn, which Anthropic would reject.
		var canonical = Vectors.of(
			Maps.of("role", "user", "content", "So I was thinking we could"),
			Maps.of("role", "assistant", "content", ""),
			Maps.of("role", "user", "content", "book the trip for Friday"),
			Maps.of("role", "assistant", "content", "  \n"),
			Maps.of("role", "user", "content", "and the hotel."));

		List<ChatMessage> converted = LangChainAdapter.toChatMessages(canonical);
		assertEquals(3, converted.size());
		for (ChatMessage m : converted) assertInstanceOf(UserMessage.class, m);
		List<AnthropicMessage> wire = AnthropicMapper.toAnthropicMessages(converted);
		for (AnthropicMessage m : wire) {
			assertEquals(AnthropicRole.USER, m.role, "no assistant turn without content reaches the provider");
			assertFalse(m.content.isEmpty());
		}
	}

	@Test
	public void testAnthropicWireMapperGroupsParallelToolResultsBeforeFollowingEvent() {
		var canonical = Vectors.of(
			Maps.of("role", "assistant", "content", "", "toolCalls", Vectors.of(
				Maps.of("id", "call_ok", "name", "complete", "arguments", Maps.of("answer", "42")),
				Maps.of("id", "call_skip", "name", "search", "arguments", Maps.empty()))),
			Maps.of("role", "tool", "id", "call_ok", "name", "complete",
				"content", "{\"status\":\"complete\"}"),
			Maps.of("role", "tool", "id", "call_skip", "name", "search",
				"content", "Error: skipped", "isError", CVMBool.TRUE),
			Maps.of("role", "user", "content", "Loaded context event."));

		List<AnthropicMessage> wire = AnthropicMapper.toAnthropicMessages(
			LangChainAdapter.toChatMessages(canonical));
		assertEquals(3, wire.size());
		assertEquals(AnthropicRole.ASSISTANT, wire.get(0).role);
		assertEquals(AnthropicRole.USER, wire.get(1).role);
		assertTrue(wire.get(1).content.size() >= 2,
			"parallel results must lead the immediately following Anthropic user turn");
		AnthropicToolResultContent ok = assertInstanceOf(
			AnthropicToolResultContent.class, wire.get(1).content.get(0));
		AnthropicToolResultContent skipped = assertInstanceOf(
			AnthropicToolResultContent.class, wire.get(1).content.get(1));
		assertEquals("call_ok", ok.toolUseId);
		assertEquals("call_skip", skipped.toolUseId);
		assertEquals(Boolean.TRUE, skipped.isError);
		assertEquals(AnthropicRole.USER, wire.get(2).role,
			"the load event follows the complete result message");
	}

	@Test
	public void testProviderCopyMakesStructuredToolResultConsumable() {
		ACell nested = Maps.of("results", Vectors.of(
			Maps.of("source", Maps.of("name", "kyc")),
			Maps.of("source", Maps.of("name", "sanctions"))));
		AMap<AString, ACell> rendered = ConversationRenderer.toMessage(
			Maps.of("role", "tool", "id", "call_old", "name", "covia_read",
				"structuredContent", nested), null);
		assertNull(rendered.get(Strings.intern("content")),
			"conversation rendering must not replace a structured result with empty text");
		var canonical = Vectors.of(rendered);
		var messages = LangChainAdapter.serialiseToolResultsForProvider(canonical);

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		ToolExecutionResultMessage tool = assertInstanceOf(
			ToolExecutionResultMessage.class, result.get(0));
		assertEquals(JSON.toString(nested), tool.text());
	}

	@Test
	public void testProviderToolResultCopyIsTextWithoutChangingCanonicalTurn() {
		ACell nested = Maps.of("results", Vectors.of(
			Maps.of("source", Maps.of("name", "kyc")),
			Maps.of("source", Maps.of("name", "sanctions"))));
		AMap<AString, ACell> canonicalTool = Maps.of(
			"role", "tool", "id", "call_334", "name", "covia_read",
			"structuredContent", nested);
		AVector<ACell> canonical = Vectors.of(
			Maps.of("role", "user", "content", "inspect sources"), canonicalTool);

		AVector<ACell> provider = LangChainAdapter.serialiseToolResultsForProvider(canonical);
		ACell providerTool = provider.get(1);

		assertSame(canonicalTool, canonical.get(1),
			"provider preparation must not replace the durable message");
		assertSame(nested, RT.getIn(canonical.get(1), "structuredContent"),
			"canonical structured value must retain its exact Convex type and identity");
		assertNull(RT.getIn(canonical.get(1), "content"));
		assertNull(RT.getIn(providerTool, "structuredContent"));
		AString providerText = RT.ensureString(RT.getIn(providerTool, "content"));
		assertNotNull(providerText);
		assertEquals(nested, JSON.parse(providerText));
	}

	// ========== Asset-referenced images (covia#198) ==========

	@Test
	public void testImageAssetRefResolved() {
		// Store a tiny "PNG" as a content asset, reference it from a message,
		// and check the adapter inlines it (base64 + contentType) at call time.
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("image-asset-ref"));
		byte[] bytes = new byte[] {(byte)0x89, 0x50, 0x4E, 0x47, 1, 2, 3};
		var meta = Maps.of("name", "scan", "contentType", "image/png");
		var stored = engine.jobs().invokeOperation("v/ops/asset/store",
			Maps.of("metadata", meta, "content",
				convex.core.data.Strings.create("0x" + convex.core.data.Blob.wrap(bytes).toHexString())),
			ctx).awaitResult(5000);
		String id = convex.core.lang.RT.ensureString(
			convex.core.lang.RT.getIn(stored, "id")).toString();

		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", id, "detail", "high")),
				Maps.of("type", "text", "text", "what is this?"))));

		var adapter = (LangChainAdapter) engine.getAdapter("langchain");
		var resolved = adapter.resolveContentRefs(messages, ctx);
		var block = convex.core.lang.RT.getIn(resolved.get(0), "content");
		assertEquals(convex.core.data.Strings.create("base64"),
			convex.core.lang.RT.getIn(((convex.core.data.AVector<?>) block).get(0), "source", "type"));
		assertEquals(convex.core.data.Strings.create("image/png"),
			convex.core.lang.RT.getIn(((convex.core.data.AVector<?>) block).get(0), "source", "mediaType"));
		assertEquals(convex.core.data.Strings.create(java.util.Base64.getEncoder().encodeToString(bytes)),
			convex.core.lang.RT.getIn(((convex.core.data.AVector<?>) block).get(0), "source", "data"));
		// The text block is untouched; the original messages vector is unchanged.
		assertEquals(convex.core.data.Strings.create("what is this?"),
			convex.core.lang.RT.getIn(((convex.core.data.AVector<?>) block).get(1), "text"));
		// And the resolved form converts to a multimodal UserMessage end-to-end.
		List<ChatMessage> chat = LangChainAdapter.toChatMessages(resolved);
		UserMessage um = assertInstanceOf(UserMessage.class, chat.get(0));
		assertEquals(2, um.contents().size());
		assertEquals(ImageContent.DetailLevel.HIGH, ((ImageContent) um.contents().get(0)).detailLevel());
	}

	@Test
	public void testImageRefViaWorkspacePath() {
		// A workspace slot holding an asset reference string resolves via one hop.
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("image-workspace-ref"));
		byte[] bytes = new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xE0, 9};
		var stored = engine.jobs().invokeOperation("v/ops/asset/store",
			Maps.of("metadata", Maps.of("name", "snap", "contentType", "image/jpeg"),
				"content", convex.core.data.Strings.create("0x" + convex.core.data.Blob.wrap(bytes).toHexString())),
			ctx).awaitResult(5000);
		String id = convex.core.lang.RT.ensureString(
			convex.core.lang.RT.getIn(stored, "id")).toString();
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/pics/one", "value", id), ctx).awaitResult(5000);

		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", "w/pics/one")))));
		var adapter = (LangChainAdapter) engine.getAdapter("langchain");
		var resolved = adapter.resolveContentRefs(messages, ctx);
		var blocks = (convex.core.data.AVector<?>) convex.core.lang.RT.getIn(resolved.get(0), "content");
		assertEquals(convex.core.data.Strings.create("image/jpeg"),
			convex.core.lang.RT.getIn(blocks.get(0), "source", "mediaType"));
		assertEquals(convex.core.data.Strings.create(java.util.Base64.getEncoder()
				.encodeToString(new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xE0, 9})),
			convex.core.lang.RT.getIn(blocks.get(0), "source", "data"));
	}

	@Test
	public void testImageRefFromOwnDlfsDrive() {
		// A vault/drive file referenced by its DID-scoped DLFS path feeds a
		// vision call directly — no asset:store hop.
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("image-dlfs-ref"));
		byte[] bytes = new byte[] {(byte)0x89, 0x50, 0x4E, 0x47, 7, 7};
		String b64 = java.util.Base64.getEncoder().encodeToString(bytes);
		engine.jobs().invokeOperation("v/ops/dlfs/create-drive",
			Maps.of("name", "vault"), ctx).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/dlfs/write",
			Maps.of("drive", "vault", "path", "scan.png", "bytes", b64), ctx).awaitResult(5000);

		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", "dlfs/vault/scan.png")))));
		var adapter = (LangChainAdapter) engine.getAdapter("langchain");
		var resolved = adapter.resolveContentRefs(messages, ctx);
		var blocks = (convex.core.data.AVector<?>) convex.core.lang.RT.getIn(resolved.get(0), "content");
		assertEquals(convex.core.data.Strings.create("image/png"),
			convex.core.lang.RT.getIn(blocks.get(0), "source", "mediaType"), "sniffed from filename/bytes");
		assertEquals(convex.core.data.Strings.create(b64),
			convex.core.lang.RT.getIn(blocks.get(0), "source", "data"));
	}

	@Test
	public void testImageRefFromCrossUserDlfsRequiresProof() {
		// Alice's drive file referenced cross-user: authorised by a UCAN grant,
		// denied without one — the same gate dlfs:read enforces.
		var engine = covia.venue.TestEngine.ENGINE;
		var aliceKP = convex.core.crypto.AKeyPair.generate();
		var bobKP = convex.core.crypto.AKeyPair.generate();
		var aliceDID = convex.auth.ucan.UCAN.toDIDKey(aliceKP.getAccountKey());
		var bobDID = convex.auth.ucan.UCAN.toDIDKey(bobKP.getAccountKey());
		var alice = covia.venue.RequestContext.of(aliceDID);
		byte[] bytes = new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xE0, 5};
		engine.jobs().invokeOperation("v/ops/dlfs/create-drive",
			Maps.of("name", "docs"), alice).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/dlfs/write",
			Maps.of("drive", "docs", "path", "letter.jpg",
				"bytes", java.util.Base64.getEncoder().encodeToString(bytes)), alice).awaitResult(5000);

		String ref = aliceDID + "/dlfs/docs/letter.jpg";
		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", ref)))));
		var adapter = (LangChainAdapter) engine.getAdapter("langchain");

		// Without a proof: denied.
		var bobNoProof = covia.venue.RequestContext.of(bobDID);
		assertThrows(Exception.class, () -> adapter.resolveContentRefs(messages, bobNoProof));

		// Alice signs Bob a self-sovereign read grant over the drive.
		long exp = (System.currentTimeMillis() / 1000) + 3600;
		var grant = convex.auth.ucan.UCAN.create(aliceKP,
			convex.auth.ucan.UCAN.fromDIDKey(bobDID), exp,
			Vectors.of(convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create(aliceDID + "/dlfs/docs/"),
				convex.auth.ucan.Capability.CRUD_READ)),
			Vectors.empty());
		var bob = covia.venue.RequestContext.of(bobDID)
			.withProofs(Vectors.of(grant.toMap()));
		var resolved = adapter.resolveContentRefs(messages, bob);
		var blocks = (convex.core.data.AVector<?>) convex.core.lang.RT.getIn(resolved.get(0), "content");
		assertEquals(convex.core.data.Strings.create("image/jpeg"),
			convex.core.lang.RT.getIn(blocks.get(0), "source", "mediaType"));
	}

	@Test
	public void testUnresolvableImageRefFailsLoudly() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("image-missing-ref"));
		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", "w/nothing/here")))));
		var adapter = (LangChainAdapter) engine.getAdapter("langchain");
		Exception e = assertThrows(NotFoundException.class,
			() -> adapter.resolveContentRefs(messages, ctx));
		assertTrue(e.getMessage().contains("w/nothing/here"), e.getMessage());
	}

	/** A content store that is always down, for {@link #testUnreadableImageIsTheRequestsFailure}. */
	private static final class DownStore extends AAdapter implements covia.venue.storage.ContentProvider {
		static final String STORE_DOWN = "test store is down";
		@Override public String getName() { return "downstore"; }
		@Override public String getDescription() { return "Content store that cannot be read, for tests"; }
		@Override public java.util.concurrent.CompletableFuture<ACell> invokeFuture(RequestContext ctx,
				AMap<AString, ACell> meta, ACell input) {
			return java.util.concurrent.CompletableFuture.completedFuture(input);
		}
		@Override public Resolved getContent(AString ref, RequestContext ctx) {
			if (!ref.toString().startsWith("down/")) return null;
			throw new UnavailableException(STORE_DOWN);
		}
	}

	@Test
	public void testUnreadableImageIsTheRequestsFailure() {
		// An image in the messages whose store is unavailable fails this request,
		// never the provider: UnavailableException from a model call means only
		// that the provider did not answer it.
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			engine.registerAdapter(new DownStore());
			var adapter = (LangChainAdapter) engine.getAdapter("langchain");
			var messages = Vectors.of(
				Maps.of("role", "user", "content", Vectors.of(
					Maps.of("type", "image", "source", Maps.of("type", "asset", "ref", "down/photo.png")))));
			InvalidInputException e = assertThrows(InvalidInputException.class,
				() -> adapter.resolveContentRefs(messages, RequestContext.of(Strings.create("did:key:zImgDown"))));
			assertEquals(LangChainAdapter.CONTENT_UNREADABLE.formatted("image", "down/photo.png", DownStore.STORE_DOWN),
				e.getMessage());
			assertInstanceOf(UnavailableException.class, e.getCause());
		} finally {
			engine.close();
		}
	}

	@Test
	public void testUserContentBlocksVision() {
		// covia#198: a user message's content may be an array of blocks —
		// image (base64) + text — mapped to langchain4j multimodal contents.
		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of(
					"type", "base64", "mediaType", "image/jpeg", "data", "aGVsbG8=")),
				Maps.of("type", "text", "text", "Extract structured health information")
			))
		);

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		assertEquals(1, result.size());
		UserMessage um = assertInstanceOf(UserMessage.class, result.get(0));
		assertEquals(2, um.contents().size());
		ImageContent img = assertInstanceOf(ImageContent.class, um.contents().get(0));
		assertEquals("aGVsbG8=", img.image().base64Data());
		assertEquals("image/jpeg", img.image().mimeType());
		TextContent txt = assertInstanceOf(TextContent.class, um.contents().get(1));
		assertEquals("Extract structured health information", txt.text());
	}

	private static AMap<AString, ACell> image(ACell detail) {
		AMap<AString, ACell> source = Maps.of("type", "base64", "mediaType", "image/png", "data", "aGVsbG8=");
		if (detail != null) source = source.assoc(LangChainAdapter.K_DETAIL, detail);
		return Maps.of("type", "image", "source", source);
	}

	@Test
	public void testEachImageHasItsOwnDetail() {
		List<ChatMessage> result = LangChainAdapter.toChatMessages(Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				image(null), image(Strings.create("low")), image(Strings.create("auto")), image(Strings.create("high"))))));
		var levels = assertInstanceOf(UserMessage.class, result.get(0)).contents().stream()
			.map(c -> ((ImageContent) c).detailLevel()).toList();
		assertEquals(List.of(ImageContent.from("aGVsbG8=", "image/png").detailLevel(),
			ImageContent.DetailLevel.LOW, ImageContent.DetailLevel.AUTO, ImageContent.DetailLevel.HIGH), levels);
	}

	@Test
	public void testAnUnknownImageDetailIsRefused() {
		for (ACell detail : List.<ACell>of(Strings.create("HIGH"), Strings.create("original"), Strings.EMPTY, CVMLong.ONE)) {
			Exception e = assertThrows(InvalidInputException.class, () -> LangChainAdapter.toChatMessages(Vectors.of(
				Maps.of("role", "user", "content", Vectors.of(image(null), image(detail))))));
			assertEquals("content[1]: " + LangChainAdapter.IMAGE_DETAIL_INVALID, e.getMessage());
		}
	}

	@Test
	public void testUserStringContentStillWorks() {
		// Back-compat: plain string content is unchanged by the vision support.
		var messages = Vectors.of(Maps.of("role", "user", "content", "plain text"));
		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		UserMessage um = assertInstanceOf(UserMessage.class, result.get(0));
		assertEquals("plain text", um.singleText());
	}

	@Test
	public void testUnknownContentBlockFailsLoudly() {
		// A silently-dropped block would be a wrong answer — unknown types throw
		// with a diagnosable message.
		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "video", "source", Maps.of("data", "x")))));
		Exception e = assertThrows(InvalidInputException.class,
			() -> LangChainAdapter.toChatMessages(messages));
		assertTrue(e.getMessage().contains("video"), e.getMessage());
	}

	@Test
	public void testImageBlockRequiresBase64Source() {
		var messages = Vectors.of(
			Maps.of("role", "user", "content", Vectors.of(
				Maps.of("type", "image", "source", Maps.of(
					"type", "url", "url", "https://example.com/x.jpg")))));
		Exception e = assertThrows(InvalidInputException.class,
			() -> LangChainAdapter.toChatMessages(messages));
		assertFalse(e.getMessage().isBlank());
	}

	@Test
	public void testToChatMessagesSkipsNullRole() {
		var messages = Vectors.of(
			Maps.of("content", "no role"),
			Maps.of("role", "user", "content", "valid")
		);

		List<ChatMessage> result = LangChainAdapter.toChatMessages(messages);
		assertEquals(1, result.size(), "Should skip message without role");
	}

	// ========== toToolSpecifications ==========

	@Test
	public void testToToolSpecifications() {
		var tools = Vectors.of(
			Maps.of(
				"name", "search",
				"description", "Search the web",
				"parameters", Maps.of(
					"type", "object",
					"properties", Maps.of(
						"query", Maps.of("type", "string", "description", "Search query")
					),
					"required", Vectors.of("query")
				)
			)
		);

		List<ToolSpecification> specs = LangChainAdapter.toToolSpecifications(tools);
		assertEquals(1, specs.size());
		assertEquals("search", specs.get(0).name());
		assertEquals("Search the web", specs.get(0).description());
		assertNotNull(specs.get(0).parameters());
	}

	@Test
	public void testToToolSpecificationsSkipsNoName() {
		var tools = Vectors.of(Maps.of("description", "no name tool"));

		List<ToolSpecification> specs = LangChainAdapter.toToolSpecifications(tools);
		assertEquals(0, specs.size(), "Should skip tool without name");
	}

	// ========== toJsonObjectSchema ==========

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaAllTypes() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"name", Maps.of("type", "string"),
				"age", Maps.of("type", "integer"),
				"score", Maps.of("type", "number"),
				"active", Maps.of("type", "boolean"),
				"tags", Maps.of("type", "array")
			),
			"required", Vectors.of("name", "age")
		);

		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertNotNull(result.properties());
		assertEquals(5, result.properties().size());
		assertNotNull(result.required());
		assertEquals(2, result.required().size());
		assertRequiredPropertiesExist(result, "allTypes");
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaNoProperties() {
		// toJsonObjectSchema still returns null for top-level schemas without properties
		// (the fix is in toSchemaElement which wraps the null into an empty object)
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of("type", "object");
		assertNull(LangChainAdapter.toJsonObjectSchema(schema), "Should return null when no properties");
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaTypelessValueStaysStructured() {
		// Mirrors covia/write's input schema: a typed `path` and a typeless `value`.
		// Preserve all JSON values, including scalars and arrays, while `path`
		// stays a string.
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"path", Maps.of("type", "string"),
				"value", Maps.of("description", "The value to store (any JSON value)")
			),
			"required", Vectors.of("path", "value")
		);

		JsonObjectSchema result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertEquals(2, result.properties().size(), "Both path and value must be present");
		assertInstanceOf(JsonStringSchema.class, result.properties().get("path"));

		JsonSchemaElement value = result.properties().get("value");
		var raw = assertInstanceOf(dev.langchain4j.model.chat.request.json.JsonRawSchema.class, value);
		assertEquals(RT.getIn(schema, "properties", "value"), JSON.parse(raw.schema()));
	}

	// ========== toSchemaElement ==========

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static AMap<AString, ACell> schemaMap(Object... kv) {
		return (AMap<AString, ACell>)(AMap) Maps.of(kv);
	}

	@Test
	public void testSchemaElementString() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "string", "description", "A name"));
		assertInstanceOf(JsonStringSchema.class, el);
		assertEquals("A name", ((JsonStringSchema) el).description());
	}

	@Test
	public void testSchemaElementInteger() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "integer"));
		assertInstanceOf(JsonIntegerSchema.class, el);
	}

	@Test
	public void testSchemaElementNumber() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "number"));
		assertInstanceOf(JsonNumberSchema.class, el);
	}

	@Test
	public void testSchemaElementBoolean() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "boolean"));
		assertInstanceOf(JsonBooleanSchema.class, el);
	}

	@Test
	public void testSchemaElementNoTypePreservesAnyJsonValue() {
		var schema = schemaMap("description", "no type");
		var raw = assertInstanceOf(dev.langchain4j.model.chat.request.json.JsonRawSchema.class,
			LangChainAdapter.toSchemaElement(schema));
		assertEquals(schema, JSON.parse(raw.schema()));
	}

	@Test
	public void testMcpSchemasReachProvidersUnchanged() throws Exception {
		ACell tokenDefinition;
		try (var input = getClass().getResourceAsStream("/adapters/mcp/createToken.json")) {
			tokenDefinition = JSON.parse(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
		}
		ACell callDefinition;
		try (var input = getClass().getResourceAsStream("/adapters/mcp/toolCall.json")) {
			callDefinition = JSON.parse(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
		}
		ACell parameters = RT.getIn(tokenDefinition, "operation", "input");
		assertEquals(Strings.create("string"), RT.getIn(parameters, "properties", "caps", "oneOf", 0L, "items", "properties", "can", "type"));
		var tools = Vectors.of((ACell) Maps.of("name", "mcp_token_create", "parameters", parameters),
			(ACell) Maps.of("name", "mcp_tools_call", "parameters", RT.getIn(callDefinition, "operation", "input")));
		AtomicReference<String> body = new AtomicReference<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		provider.createContext("/", exchange -> {
			body.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
			boolean anthropic = exchange.getRequestURI().getPath().endsWith("messages");
			String reply = anthropic
				? "{\"id\":\"msg\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"test\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}"
				: "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
			byte[] bytes = reply.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var out = exchange.getResponseBody()) { out.write(bytes); }
		});
		provider.start();
		try {
			String url = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/";
			var messages = Vectors.of((ACell) Maps.of("role", "user", "content", "Create a scoped MCP token"));
			for (String profile : new String[] {"xai", "anthropic"}) {
				dev.langchain4j.model.chat.ChatModel model = profile.equals("anthropic")
					? ProviderModels.anthropic("key", url, "test", Duration.ofSeconds(5), LangChainAdapter.extractTuning(Maps.of("maxTokens", 256)))
					: ProviderModels.openAi("key", url, "test", Duration.ofSeconds(5), LangChainAdapter.ModelTuning.NONE);
				LangChainAdapter.callModel(profile, "test", model, messages, tools, null, java.util.Set.of());
				ACell sentTool = RT.getIn(JSON.parse(body.get()), "tools", 0L);
				ACell sentSchema = profile.equals("anthropic") ? RT.getIn(sentTool, "input_schema") : RT.getIn(sentTool, "function", "parameters");
				assertEquals(RT.getIn(parameters, "properties", "caps"), RT.getIn(sentSchema, "properties", "caps"), profile);
				ACell sentCall = RT.getIn(JSON.parse(body.get()), "tools", 1L);
				ACell callSchema = profile.equals("anthropic") ? RT.getIn(sentCall, "input_schema") : RT.getIn(sentCall, "function", "parameters");
				assertEquals(Vectors.of("server", "toolName", "arguments"), RT.getIn(callSchema, "required"), profile);
			}
		} finally { provider.stop(0); }
	}

	@Test
	public void testSchemaElementUnknownTypeDefaultsToString() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "xml"));
		assertInstanceOf(JsonStringSchema.class, el);
	}

	@Test
	public void testSchemaElementTellsLimitsInTheDescription() {
		JsonStringSchema summary = assertInstanceOf(JsonStringSchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "string", "description", "A summary", "maxLength", 500, "minLength", 1)));
		assertTrue(summary.description().startsWith("A summary "), summary.description());
		assertEquals(Maps.of("minLength", 1, "maxLength", 500), constraints(summary.description()));

		JsonIntegerSchema limit = assertInstanceOf(JsonIntegerSchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "integer", "default", 20)));
		assertEquals(Maps.of("default", 20), constraints(limit.description()));

		JsonEnumSchema level = assertInstanceOf(JsonEnumSchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "string", "enum", Vectors.of("low", "high"), "default", "low")));
		assertEquals(Maps.of("default", "low"), constraints(level.description()), "the typed element holds the enum");

		JsonIntegerSchema version = assertInstanceOf(JsonIntegerSchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "integer", "enum", Vectors.of(1, 2))));
		assertEquals(Maps.of("enum", Vectors.of(1, 2)), constraints(version.description()));

		JsonArraySchema tags = assertInstanceOf(JsonArraySchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "maxItems", 3, "items", Maps.of("type", "string", "pattern", "[a-z]+"))));
		assertEquals(Maps.of("maxItems", 3), constraints(tags.description()));
		assertEquals(Maps.of("pattern", "[a-z]+"), constraints(((JsonStringSchema) tags.items()).description()));

		JsonObjectSchema counts = assertInstanceOf(JsonObjectSchema.class, LangChainAdapter.toSchemaElement(
			schemaMap("type", "object", "additionalProperties", Maps.of("type", "integer"))));
		assertEquals(Maps.of("additionalProperties", Maps.of("type", "integer")), constraints(counts.description()));
		assertNull(((JsonObjectSchema) LangChainAdapter.toSchemaElement(
			schemaMap("type", "object", "additionalProperties", CVMBool.FALSE))).description());
	}

	/** The keywords a description tells of, read back. */
	private static ACell constraints(String description) {
		return JSON.parse(description.substring(description.indexOf(LangChainAdapter.CONSTRAINED) + LangChainAdapter.CONSTRAINED.length()));
	}

	// --- Enum ---

	@Test
	public void testSchemaElementEnum() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "string", "enum", Vectors.of("red", "green", "blue")));
		assertInstanceOf(JsonEnumSchema.class, el);
		JsonEnumSchema enumSchema = (JsonEnumSchema) el;
		assertEquals(3, enumSchema.enumValues().size());
		assertTrue(enumSchema.enumValues().contains("red"));
		assertTrue(enumSchema.enumValues().contains("green"));
		assertTrue(enumSchema.enumValues().contains("blue"));
	}

	@Test
	public void testSchemaElementEnumWithDescription() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "string", "enum", Vectors.of("low", "high"), "description", "Priority level"));
		assertInstanceOf(JsonEnumSchema.class, el);
		assertEquals("Priority level", ((JsonEnumSchema) el).description());
	}

	@Test
	public void testSchemaElementEmptyEnumFallsBackToString() {
		// Empty enum array → no enum values → falls back to string
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "string", "enum", Vectors.empty()));
		assertInstanceOf(JsonStringSchema.class, el);
	}

	// --- Array with items ---

	@Test
	public void testSchemaElementArrayNoItems() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(schemaMap("type", "array"));
		assertInstanceOf(JsonArraySchema.class, el);
		// LangChain4j may set items to null or a default
	}

	@Test
	public void testSchemaElementArrayWithStringItems() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "items", Maps.of("type", "string")));
		assertInstanceOf(JsonArraySchema.class, el);
		JsonArraySchema arr = (JsonArraySchema) el;
		assertNotNull(arr.items(), "Array should have items schema");
		assertInstanceOf(JsonStringSchema.class, arr.items());
	}

	@Test
	public void testSchemaElementArrayWithIntegerItems() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "items", Maps.of("type", "integer")));
		assertInstanceOf(JsonArraySchema.class, el);
		assertInstanceOf(JsonIntegerSchema.class, ((JsonArraySchema) el).items());
	}

	@Test
	public void testSchemaElementArrayWithObjectItems() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "items", Maps.of(
				"type", "object",
				"properties", Maps.of("x", Maps.of("type", "number"))
			)));
		assertInstanceOf(JsonArraySchema.class, el);
		assertInstanceOf(JsonObjectSchema.class, ((JsonArraySchema) el).items());
	}

	@Test
	public void testSchemaElementArrayWithEnumItems() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "items", Maps.of(
				"type", "string", "enum", Vectors.of("a", "b")
			)));
		assertInstanceOf(JsonArraySchema.class, el);
		assertInstanceOf(JsonEnumSchema.class, ((JsonArraySchema) el).items());
	}

	@Test
	public void testSchemaElementArrayWithDescription() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "array", "items", Maps.of("type", "string"), "description", "List of tags"));
		assertInstanceOf(JsonArraySchema.class, el);
		assertEquals("List of tags", ((JsonArraySchema) el).description());
	}

	// --- Nested objects ---

	@Test
	public void testSchemaElementNestedObject() {
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "object", "properties", Maps.of(
				"street", Maps.of("type", "string"),
				"city", Maps.of("type", "string")
			)));
		assertInstanceOf(JsonObjectSchema.class, el);
		JsonObjectSchema obj = (JsonObjectSchema) el;
		assertEquals(2, obj.properties().size());
	}

	@Test
	public void testSchemaElementDeeplyNested() {
		// object → object → string
		JsonSchemaElement el = LangChainAdapter.toSchemaElement(
			schemaMap("type", "object", "properties", Maps.of(
				"address", Maps.of("type", "object", "properties", Maps.of(
					"city", Maps.of("type", "string")
				))
			)));
		assertInstanceOf(JsonObjectSchema.class, el);
		JsonObjectSchema outer = (JsonObjectSchema) el;
		assertInstanceOf(JsonObjectSchema.class, outer.properties().get("address"));
		JsonObjectSchema inner = (JsonObjectSchema) outer.properties().get("address");
		assertInstanceOf(JsonStringSchema.class, inner.properties().get("city"));
	}

	// ========== toJsonObjectSchema: required + description ==========

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaDescription() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of("x", Maps.of("type", "string")),
			"description", "A point"
		);
		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertEquals("A point", result.description());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaNoRequired() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of("x", Maps.of("type", "string"))
		);
		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		// required may be null or empty
		assertTrue(result.required() == null || result.required().isEmpty());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaWithEnumProperty() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"status", Maps.of("type", "string", "enum", Vectors.of("active", "inactive"))
			),
			"required", Vectors.of("status")
		);
		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertInstanceOf(JsonEnumSchema.class, result.properties().get("status"));
		assertEquals(1, result.required().size());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaWithArrayItems() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"tags", Maps.of("type", "array", "items", Maps.of("type", "string")),
				"scores", Maps.of("type", "array", "items", Maps.of("type", "number"))
			)
		);
		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertEquals(2, result.properties().size());

		JsonArraySchema tags = (JsonArraySchema) result.properties().get("tags");
		assertInstanceOf(JsonStringSchema.class, tags.items());

		JsonArraySchema scores = (JsonArraySchema) result.properties().get("scores");
		assertInstanceOf(JsonNumberSchema.class, scores.items());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToJsonObjectSchemaNestedObject() {
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"name", Maps.of("type", "string"),
				"address", Maps.of("type", "object", "properties", Maps.of(
					"street", Maps.of("type", "string"),
					"city", Maps.of("type", "string"),
					"postcode", Maps.of("type", "string")
				), "required", Vectors.of("city"))
			),
			"required", Vectors.of("name")
		);
		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertEquals(2, result.properties().size());
		assertEquals(List.of("name"), result.required());

		JsonObjectSchema address = (JsonObjectSchema) result.properties().get("address");
		assertNotNull(address);
		assertEquals(3, address.properties().size());
		assertEquals(List.of("city"), address.required());
	}

	// ========== toToolSpecifications with complex parameters ==========

	@Test
	public void testToolSpecWithEnumAndArrayParams() {
		var tools = Vectors.of(
			Maps.of(
				"name", "create_item",
				"description", "Create an item",
				"parameters", Maps.of(
					"type", "object",
					"properties", Maps.of(
						"title", Maps.of("type", "string"),
						"priority", Maps.of("type", "string", "enum", Vectors.of("low", "medium", "high")),
						"tags", Maps.of("type", "array", "items", Maps.of("type", "string"))
					),
					"required", Vectors.of("title", "priority")
				)
			)
		);

		List<ToolSpecification> specs = LangChainAdapter.toToolSpecifications(tools);
		assertEquals(1, specs.size());
		assertNotNull(specs.get(0).parameters());

		JsonObjectSchema params = specs.get(0).parameters();
		assertEquals(3, params.properties().size());
		assertInstanceOf(JsonStringSchema.class, params.properties().get("title"));
		assertInstanceOf(JsonEnumSchema.class, params.properties().get("priority"));
		assertInstanceOf(JsonArraySchema.class, params.properties().get("tags"));

		JsonArraySchema tags = (JsonArraySchema) params.properties().get("tags");
		assertInstanceOf(JsonStringSchema.class, tags.items());
	}

	@Test
	public void testToolSpecWithNestedObjectParam() {
		var tools = Vectors.of(
			Maps.of(
				"name", "send_email",
				"description", "Send an email",
				"parameters", Maps.of(
					"type", "object",
					"properties", Maps.of(
						"to", Maps.of("type", "string"),
						"body", Maps.of("type", "object", "properties", Maps.of(
							"text", Maps.of("type", "string"),
							"html", Maps.of("type", "string")
						))
					)
				)
			)
		);

		List<ToolSpecification> specs = LangChainAdapter.toToolSpecifications(tools);
		assertEquals(1, specs.size());

		JsonObjectSchema params = specs.get(0).parameters();
		assertInstanceOf(JsonObjectSchema.class, params.properties().get("body"));
		JsonObjectSchema body = (JsonObjectSchema) params.properties().get("body");
		assertEquals(2, body.properties().size());
	}

	// ========== responseFormat with enum and array schemas ==========

	@Test
	public void testResponseFormatWithEnumProperty() {
		ACell responseFormat = Maps.of(
			"name", "Sentiment",
			"schema", Maps.of(
				"type", "object",
				"properties", Maps.of(
					"sentiment", Maps.of("type", "string", "enum", Vectors.of("positive", "negative", "neutral")),
					"confidence", Maps.of("type", "number")
				),
				"required", Vectors.of("sentiment")
			)
		);

		ResponseFormat rf = LangChainAdapter.toResponseFormat(responseFormat);
		assertNotNull(rf);
		assertEquals(ResponseFormatType.JSON, rf.type());
		assertEquals("Sentiment", rf.jsonSchema().name());
	}

	@Test
	public void testResponseFormatWithArrayOfObjects() {
		ACell responseFormat = Maps.of(
			"name", "SearchResults",
			"schema", Maps.of(
				"type", "object",
				"properties", Maps.of(
					"results", Maps.of("type", "array", "items", Maps.of(
						"type", "object",
						"properties", Maps.of(
							"title", Maps.of("type", "string"),
							"url", Maps.of("type", "string")
						)
					)),
					"total", Maps.of("type", "integer")
				),
				"required", Vectors.of("results", "total")
			)
		);

		ResponseFormat rf = LangChainAdapter.toResponseFormat(responseFormat);
		assertNotNull(rf);
		assertEquals("SearchResults", rf.jsonSchema().name());
		assertNotNull(rf.jsonSchema().rootElement());
	}

	// ========== JSON Schema correctness invariants ==========

	/**
	 * Invariant: every entry in "required" must have a corresponding entry in "properties".
	 * Violating this produces invalid JSON Schema that strict validators (e.g. Gemini) reject.
	 */
	private static void assertRequiredPropertiesExist(JsonObjectSchema schema, String context) {
		if (schema.required() == null) return;
		for (String req : schema.required()) {
			assertNotNull(schema.properties().get(req),
				context + ": required property '" + req + "' missing from properties");
		}
	}

	/**
	 * Invariant: all declared properties in the input must appear in the output.
	 * No silent dropping of valid JSON Schema constructs during conversion.
	 */
	private static void assertAllPropertiesPreserved(
			AMap<AString, ACell> inputProperties, JsonObjectSchema output, String context) {
		inputProperties.forEach((key, value) -> {
			assertNotNull(output.properties().get(key.toString()),
				context + ": input property '" + key + "' was silently dropped during conversion");
		});
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testObjectPropertyWithoutSubProperties() {
		// type: "object" without "properties" is valid JSON Schema (means "any object").
		// Conversion must not drop it — that would break the required/properties invariant.
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"metadata", Maps.of("type", "object", "description", "Arbitrary JSON metadata"),
				"name", Maps.of("type", "string", "description", "A name")
			),
			"required", Vectors.of("metadata")
		);

		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);

		AMap<AString, ACell> inputProps = (AMap<AString, ACell>)(AMap) Maps.of(
			"metadata", Maps.of("type", "object", "description", "Arbitrary JSON metadata"),
			"name", Maps.of("type", "string", "description", "A name")
		);
		assertAllPropertiesPreserved(inputProps, result, "object-without-subproperties");
		assertRequiredPropertiesExist(result, "object-without-subproperties");

		// The propertyless object must be a JsonObjectSchema, not downcast to string
		assertInstanceOf(JsonObjectSchema.class, result.properties().get("metadata"));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testRequiredPropertiesInvariantWithAllTypes() {
		// Every type of property — when listed as required — must appear in the output.
		AMap<AString, ACell> schema = (AMap<AString, ACell>)(AMap) Maps.of(
			"type", "object",
			"properties", Maps.of(
				"s", Maps.of("type", "string"),
				"i", Maps.of("type", "integer"),
				"n", Maps.of("type", "number"),
				"b", Maps.of("type", "boolean"),
				"a", Maps.of("type", "array"),
				"o", Maps.of("type", "object", "properties", Maps.of("x", Maps.of("type", "string"))),
				"bare_o", Maps.of("type", "object")
			),
			"required", Vectors.of("s", "i", "n", "b", "a", "o", "bare_o")
		);

		var result = LangChainAdapter.toJsonObjectSchema(schema);
		assertNotNull(result);
		assertRequiredPropertiesExist(result, "all-types-required");
		assertEquals(7, result.properties().size());
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Test
	public void testToolSpecWithPropertylessObjectParam() {
		// End-to-end: tool spec matching asset:store's shape
		var tools = Vectors.of(
			Maps.of(
				"name", "store_asset",
				"description", "Store an asset",
				"parameters", Maps.of(
					"type", "object",
					"properties", Maps.of(
						"metadata", Maps.of("type", "object", "description", "Asset metadata"),
						"content", Maps.of("type", "string")
					),
					"required", Vectors.of("metadata")
				)
			)
		);

		List<ToolSpecification> specs = LangChainAdapter.toToolSpecifications(tools);
		assertEquals(1, specs.size());

		JsonObjectSchema params = specs.get(0).parameters();
		assertNotNull(params);
		assertRequiredPropertiesExist(params, "store_asset tool");
		assertEquals(2, params.properties().size());
		assertInstanceOf(JsonObjectSchema.class, params.properties().get("metadata"));
	}

	// ========== stripThinkTags ==========

	@Test
	public void testStripThinkTagsNull() {
		assertNull(LangChainAdapter.stripThinkTags(null));
	}

	@Test
	public void testStripThinkTagsNoTags() {
		assertEquals("Hello", LangChainAdapter.stripThinkTags("Hello"));
	}

	@Test
	public void testStripThinkTagsRemoves() {
		assertEquals("Result", LangChainAdapter.stripThinkTags("<think>some reasoning</think>Result"));
	}

	// ========== #81 — provider-aware structured output ==========

	private static final ACell RF_SCHEMA = Maps.of(
		"name", Strings.create("agent_output"),
		"schema", Maps.of(
			"type", "object",
			"properties", Maps.of("answer", Maps.of("type", "integer")),
			"required", Vectors.of("answer")));

	@Test
	public void testProviderCapabilityMap() {
		assertTrue(LangChainAdapter.provider("anthropic").responseFormatOnModel());
		for (String p : new String[] {"openai", "ollama", "gemini", "xai", "deepseek", "mistral", "openrouter"}) {
			assertFalse(LangChainAdapter.provider(p).responseFormatOnModel(),
				p + " keeps response_format on the request");
		}
	}

	/**
	 * Anthropic structured output rides output_config.format — never forced
	 * tool choice, which current Claude models reject — and merges with a
	 * caller's output_config (effort) into one object rather than a second
	 * top-level key.
	 */
	@Test
	public void testAnthropicStructuredOutputUsesOutputConfig() throws Exception {
		AtomicReference<String> body = new AtomicReference<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		provider.createContext("/v1/messages", exchange -> {
			body.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
			byte[] reply = ("{\"id\":\"msg\",\"type\":\"message\",\"role\":\"assistant\","
				+ "\"model\":\"claude-opus-5-5\",\"content\":[{\"type\":\"text\",\"text\":\"{\\\"answer\\\":42}\"}],"
				+ "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}")
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, reply.length);
			try (var out = exchange.getResponseBody()) {
				out.write(reply);
			}
		});
		provider.start();
		try {
			String baseUrl = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/";
			convex.core.data.AVector<ACell> messages = Vectors.of(
				(ACell) Maps.of("role", Strings.create("user"), "content", Strings.create("what is 6*7?")));
			convex.core.data.AVector<ACell> workTools = Vectors.of(
				(ACell) Maps.of("name", Strings.create("covia_read"),
					"description", Strings.create("read a value")));

			// Format alone: LangChain4j's own output_config.format
			var plain = ProviderModels.anthropic("key", baseUrl, "claude-opus-5-5",
				Duration.ofSeconds(5), LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\":1024}")),
				LangChainAdapter.toResponseFormat(RF_SCHEMA));
			ACell result = LangChainAdapter.callModel("anthropic", "claude-opus-5-5", plain,
				messages, workTools, RF_SCHEMA, java.util.Set.of());
			assertEquals("{\"answer\":42}", RT.getIn(result, "content").toString());
			ACell sent = JSON.parse(body.get());
			assertEquals("json_schema", RT.getIn(sent, "output_config", "format", "type").toString());
			assertEquals(CVMBool.FALSE, RT.getIn(sent, "output_config", "format", "schema", "additionalProperties"));
			assertNull(RT.getIn(sent, "tool_choice"), "no forced tool choice");
			assertNotNull(RT.getIn(sent, "tools"), "work tools still offered");

			// Format with a caller's effort: one merged output_config
			var withEffort = ProviderModels.anthropic("key", baseUrl, "claude-opus-5-5",
				Duration.ofSeconds(5), LangChainAdapter.extractTuning(JSON.parse(
					"{\"maxTokens\":1024,\"providerOptions\":{\"output_config\":{\"effort\":\"high\"}}}")),
				LangChainAdapter.toResponseFormat(RF_SCHEMA));
			LangChainAdapter.callModel("anthropic", "claude-opus-5-5", withEffort,
				messages, workTools, RF_SCHEMA, java.util.Set.of());
			assertEquals(1, body.get().split("\"output_config\"", -1).length - 1,
				"output_config must be sent once: " + body.get());
			sent = JSON.parse(body.get());
			assertEquals("high", RT.getIn(sent, "output_config", "effort").toString());
			assertEquals("json_schema", RT.getIn(sent, "output_config", "format", "type").toString());
			assertNotNull(RT.getIn(sent, "output_config", "format", "schema", "properties", "answer"));

			// Plain JSON mode has no Anthropic form: dropped, not rejected
			var json = ProviderModels.anthropic("key", baseUrl, "claude-opus-5-5",
				Duration.ofSeconds(5), LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\":1024}")),
				LangChainAdapter.toResponseFormat(Strings.create("json")));
			LangChainAdapter.callModel("anthropic", "claude-opus-5-5", json,
				messages, null, Strings.create("json"), java.util.Set.of());
			assertNull(RT.getIn(JSON.parse(body.get()), "output_config"));
		} finally {
			provider.stop(0);
		}
	}

	@Test
	public void testIsOpenAiReasoningModel() {
		for (String m : new String[] {"gpt-5.6-terra", "gpt-5.6-sol", "gpt-5.6-luna", "gpt-5.4-mini", "gpt-5.4-nano", "GPT-5.6-Terra"}) {
			assertTrue(OpenAiProvider.isReasoningModel(m), m + " is a gpt-5.x reasoning model");
		}
		for (String m : new String[] {"gpt-4o", "gpt-4o-mini", "gpt-3.5-turbo", "o1", "o3-mini", null}) {
			assertFalse(OpenAiProvider.isReasoningModel(m), m + " is not gpt-5.x");
		}
	}

	/**
	 * A caller that omits "model" (e.g. the frontend's "Venue default" option)
	 * gets the provider operation's default, which must reason and take tools:
	 * OpenAI allows a GPT-6 model that only on the Responses API.
	 */
	@Test
	public void testDefaultOpenAiModelUsesTheResponsesApi() {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = engine.venueContext();
		Asset openai = engine.resolveAsset(Strings.create("v/ops/langchain/openai"), ctx);
		var resolved = AbstractLLMAdapter.resolveModel(engine, openai, null, null, ctx);
		assertEquals("gpt-6.1-terra", resolved.modelId().toString());
		assertEquals(CVMBool.TRUE, RT.getIn(resolved.executionProfile(), "options", "responsesApi"));
	}


	// ========== #218 — temperature / topP pass-through ==========

	@Test
	public void testTuningReachesProviderModels() {
		LangChainAdapter.ModelTuning tuning = new LangChainAdapter.ModelTuning(2048, 0.0, 0.9, null, null);

		var ollama = ProviderModels.ollama("http://localhost:11434", "qwen",
			java.time.Duration.ofSeconds(5), tuning);
		assertEquals(0.0, ollama.defaultRequestParameters().temperature());
		assertEquals(0.9, ollama.defaultRequestParameters().topP());

		var openai = ProviderModels.openAi("key", "https://api.openai.com/v1", "gpt-5.4-mini",
			java.time.Duration.ofSeconds(5), tuning);
		assertEquals(0.0, openai.defaultRequestParameters().temperature());
		assertEquals(0.9, openai.defaultRequestParameters().topP());
		LangChainAdapter.ModelTuning nativeTuning = LangChainAdapter.extractTuning(JSON.parse(
			"{\"providerOptions\":{\"reasoning_effort\":\"low\"}}"));
		var nativeOpenAi = ProviderModels.openAi("key", "https://api.openai.com/v1",
			"gpt-4.1", java.time.Duration.ofSeconds(5), nativeTuning);
		var nativeParameters = (dev.langchain4j.model.openai.OpenAiChatRequestParameters)
			nativeOpenAi.defaultRequestParameters();
		assertEquals("low", nativeParameters.customParameters().get("reasoning_effort"));

		var anthropic = ProviderModels.anthropic("key", "https://api.anthropic.com/v1/",
			"claude-sonnet-5", java.time.Duration.ofSeconds(5), tuning);
		assertEquals(0.0, anthropic.defaultRequestParameters().temperature());
		assertEquals(0.9, anthropic.defaultRequestParameters().topP());
		assertEquals(2048, anthropic.defaultRequestParameters().maxOutputTokens());

		ConfigurationException missing = assertThrows(ConfigurationException.class,
			() -> ProviderModels.anthropic("key", "https://api.anthropic.com/v1/",
				"claude-sonnet-5", java.time.Duration.ofSeconds(5), LangChainAdapter.ModelTuning.NONE));
		assertFalse(missing.getMessage().isBlank());

		// Absent tuning leaves provider defaults alone (no crash, no forced values)
		var plain = ProviderModels.ollama("http://localhost:11434", "qwen",
			java.time.Duration.ofSeconds(5), LangChainAdapter.ModelTuning.NONE);
		assertNull(plain.defaultRequestParameters().temperature());
		assertNull(plain.defaultRequestParameters().topP());
		assertThrows(UnsupportedException.class,
			() -> ProviderModels.ollama("http://localhost:11434", "qwen",
				java.time.Duration.ofSeconds(5), nativeTuning),
			"an unsupported providerOptions map must fail rather than disappear silently");
	}

	/**
	 * OpenRouter caches a Claude model only when the request asks: an
	 * Anthropic model gets Anthropic's top-level automatic cache_control while
	 * caching is on, other vendors and cache:false get none, and a
	 * cache_control the caller set is kept (#648).
	 */
	@Test
	public void testOpenRouterAsksClaudeToCache() throws Exception {
		AtomicReference<ACell> request = new AtomicReference<>();
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			request.set(JSON.parse(new String(exchange.getRequestBody().readAllBytes(),
				java.nio.charset.StandardCharsets.UTF_8)));
			byte[] body = """
				{"id":"r","object":"chat.completion","created":0,"model":"m",
				 "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
				 "usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}
				""".getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) { out.write(body); }
		});
		server.start();
		Engine engine = covia.venue.TestEngine.ENGINE;
		try {
			LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
			AMap<AString, ACell> meta = Maps.of(Strings.create("operation"),
				Maps.of(Strings.create("adapter"), Strings.create("langchain:openrouter")));
			AMap<AString, ACell> claude = Maps.of(
				Strings.create("prompt"), Strings.create("hello"),
				Strings.create("model"), Strings.create("anthropic/claude-sonnet-5"),
				Strings.create("apiKey"), Strings.create("sk-caller"),
				Strings.create("url"), Strings.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
			// The venue dials any url, so its own context reaches the local fake.
			RequestContext venue = engine.venueContext();

			adapter.invokeFuture(venue, meta, claude).get(10, TimeUnit.SECONDS);
			assertEquals("ephemeral", RT.getIn(request.get(), "cache_control", "type").toString(), request.get().toString());
			assertNull(RT.getIn(request.get(), "cache_control", "ttl"), "the default lifetime is the provider's");

			adapter.invokeFuture(venue, meta, claude.assoc(Strings.create("modelOptions"),
				JSON.parse("{\"cacheTtl\":\"1h\"}"))).get(10, TimeUnit.SECONDS);
			assertEquals("1h", RT.getIn(request.get(), "cache_control", "ttl").toString());

			adapter.invokeFuture(venue, meta, claude.assoc(Strings.create("model"),
				Strings.create("openai/gpt-5.4-mini"))).get(10, TimeUnit.SECONDS);
			assertNull(RT.getIn(request.get(), "cache_control"), "other vendors cache on their own");

			adapter.invokeFuture(venue, meta, claude.assoc(Strings.create("cache"), CVMBool.FALSE))
				.get(10, TimeUnit.SECONDS);
			assertNull(RT.getIn(request.get(), "cache_control"), "cache:false asks for nothing");

			adapter.invokeFuture(venue, meta, claude.assoc(Strings.create("providerOptions"),
				JSON.parse("{\"cache_control\":{\"type\":\"ephemeral\",\"ttl\":\"1h\"}}"))).get(10, TimeUnit.SECONDS);
			assertEquals("1h", RT.getIn(request.get(), "cache_control", "ttl").toString(), "the caller's own is kept");
		} finally {
			server.stop(0);
		}
	}

	@Test
	public void testExtractTuningAcceptsIntegerNumbers() {
		// temperature: 0 arrives as a LONG from JSON — the deterministic-
		// extraction case that motivated #218 must not be dropped
		ACell input = JSON.parse("{\"temperature\": 0, \"topP\": 1, \"maxTokens\": 512}");
		LangChainAdapter.ModelTuning t = LangChainAdapter.extractTuning(input);
		assertEquals(0.0, t.temperature());
		assertEquals(1.0, t.topP());
		assertEquals(512, t.maxTokens());

		LangChainAdapter.ModelTuning none = LangChainAdapter.extractTuning(JSON.parse("{}"));
		assertNull(none.temperature());
		assertNull(none.topP());
		assertNull(none.maxTokens());

		// A bad setting is the setup the call runs under, not its content.
		assertThrows(ConfigurationException.class,
			() -> LangChainAdapter.extractTuning(JSON.parse("{\"temperature\": \"hot\"}")));
		assertThrows(ConfigurationException.class,
			() -> LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\": 0}")));
		assertThrows(ConfigurationException.class,
			() -> LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\": 2147483648}")));
		assertThrows(ConfigurationException.class,
			() -> LangChainAdapter.extractTuning(JSON.parse("{\"maxTokens\": \"1024\"}")));
		assertThrows(ConfigurationException.class,
			() -> LangChainAdapter.extractTuning(JSON.parse("{\"providerOptions\": true}")));
	}

	@Test
	public void testAnthropicProviderOptionsReachWireAndOmissionPreservesDefaults() throws Exception {
		AtomicReference<ACell> request = new AtomicReference<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		provider.createContext("/v1/messages", exchange -> {
			request.set(JSON.parse(new String(exchange.getRequestBody().readAllBytes(),
				java.nio.charset.StandardCharsets.UTF_8)));
			byte[] body = ("{\"id\":\"msg\",\"type\":\"message\",\"role\":\"assistant\","
				+ "\"model\":\"claude-sonnet-5\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
				+ "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}")
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		provider.start();
		try {
			LangChainAdapter.ModelTuning tuning = LangChainAdapter.extractTuning(JSON.parse("""
				{"maxTokens":8192,"providerOptions":{
				  "thinking":{"type":"adaptive"},
				  "output_config":{"effort":"low"}
				}}
				"""));
			var model = ProviderModels.anthropic("key",
				"http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/",
				"claude-sonnet-5", Duration.ofSeconds(5), tuning);
			AnthropicChatRequestParameters defaults = assertInstanceOf(AnthropicChatRequestParameters.class,
				model.defaultRequestParameters());
			assertEquals(Boolean.TRUE, defaults.returnThinking());
			assertEquals(Boolean.TRUE, defaults.sendThinking());
			model.chat(UserMessage.from("hello"));

			assertEquals("adaptive", RT.getIn(request.get(), "thinking", "type").toString());
			assertEquals("low", RT.getIn(request.get(), "output_config", "effort").toString());
			assertNull(RT.getIn(request.get(), "temperature"),
				"omitting shared tuning must leave the provider default alone");

			request.set(null);
			LangChainAdapter.ModelTuning omitted = LangChainAdapter.extractTuning(
				JSON.parse("{\"maxTokens\":8192,\"providerOptions\":{}}"));
			var defaulted = ProviderModels.anthropic("key",
				"http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/",
				"claude-sonnet-5", Duration.ofSeconds(5), omitted);
			defaulted.chat(UserMessage.from("hello again"));

			assertNotNull(request.get());
			assertNull(RT.getIn(request.get(), "temperature"));
			assertNull(RT.getIn(request.get(), "top_p"));
			assertNull(RT.getIn(request.get(), "thinking"));
			assertNull(RT.getIn(request.get(), "output_config"));
			assertEquals(8192L, RT.ensureLong(RT.getIn(request.get(), "max_tokens")).longValue(),
				"Anthropic's required declared output bound remains the one explicit default");
		} finally {
			provider.stop(0);
		}
	}

	// ========== #224 — Ollama base URL resolution + connect hint ==========

	@Test
	public void testResolveOllamaUrlPrecedence() {
		AString explicit = Strings.create("http://explicit:11434");
		AMap<AString, ACell> cfg = Maps.of(Strings.create("ollamaUrl"),
			Strings.create("http://from-config:11434"));

		assertEquals("http://explicit:11434",
			LangChainAdapter.resolveOllamaUrl(explicit, cfg, "http://from-env:11434"));
		assertEquals("http://from-config:11434",
			LangChainAdapter.resolveOllamaUrl(null, cfg, "http://from-env:11434"));
		assertEquals("http://from-env:11434",
			LangChainAdapter.resolveOllamaUrl(null, null, "http://from-env:11434"));
		assertEquals("http://localhost:11434",
			LangChainAdapter.resolveOllamaUrl(null, null, null));
		assertEquals("http://localhost:11434",
			LangChainAdapter.resolveOllamaUrl(null, Maps.empty(), "  "));
	}

	@Test
	public void testOllamaConnectFailureNamesTheVenueKnob() {
		RuntimeException connect = new RuntimeException("request failed",
			new java.net.ConnectException("Connection refused"));
		RuntimeException failure = LangChainAdapter.providerFailure("ollama", "qwen", false,
			"http://user:pw@localhost:11434/", connect);
		assertInstanceOf(UnavailableException.class, failure);
		assertEquals(LangChainAdapter.OLLAMA_UNREACHABLE.formatted("http://localhost:11434"), failure.getMessage());
		assertSame(connect, failure.getCause());

		// A hosted provider's connect failure says it could not be reached
		failure = LangChainAdapter.providerFailure("openai", "gpt", false, null, connect);
		assertInstanceOf(UnavailableException.class, failure);
		assertEquals(LangChainAdapter.PROVIDER_UNREACHABLE.formatted("openai", "gpt"), failure.getMessage());

		// Anything not recognised passes through untouched, as the venue bug it is
		RuntimeException other = new RuntimeException("model not found: qwen");
		assertSame(other, LangChainAdapter.providerFailure("ollama", "qwen", false,
			"http://localhost:11434", other));
	}

	// ========== Provider failures are typed and say what the provider said ==========

	/** Text a provider's answer carries. */
	private static final String PROVIDER_TEXT = "PROVIDER-SAYS-this-123";

	private static dev.langchain4j.exception.HttpException http(int status, String body) {
		return new dev.langchain4j.exception.HttpException(status, body + " " + PROVIDER_TEXT);
	}

	private static <T extends Throwable> T assertMapped(Class<T> type, String message,
			RuntimeException providerFailure, boolean operatorKey) {
		RuntimeException failure = LangChainAdapter.providerFailure("anthropic", "claude-x",
			operatorKey, null, providerFailure);
		T typed = assertInstanceOf(type, failure, "mapped type for " + providerFailure);
		assertEquals(message, failure.getMessage());
		assertSame(providerFailure, failure.getCause(), "the provider's failure stays as the cause");
		return typed;
	}

	/** As assertMapped, for a failure that gives what the provider said after its status. */
	private static void assertPassesOn(Class<? extends Throwable> type, String message, int status,
			RuntimeException providerFailure) {
		String note = LangChainAdapter.providerNote(status, providerFailure);
		Throwable failure = assertMapped(type, message.formatted("anthropic", "claude-x", note), providerFailure, false);
		assertTrue(failure.getMessage().contains(PROVIDER_TEXT), failure.getMessage());
	}

	@Test
	public void testProviderFailuresAreTyped() {
		var auth = new dev.langchain4j.exception.AuthenticationException(http(401, "invalid x-api-key"));
		String refusedKey = LangChainAdapter.providerNote(401, auth);
		assertTrue(refusedKey.contains(PROVIDER_TEXT), refusedKey);
		assertMapped(ConfigurationException.class,
			LangChainAdapter.OPERATOR_KEY_REFUSED.formatted("anthropic", "claude-x", refusedKey), auth, true);
		assertMapped(ConfigurationException.class,
			LangChainAdapter.CALLER_KEY_REFUSED.formatted("anthropic", "claude-x", refusedKey), auth, false);

		assertPassesOn(UnavailableException.class, LangChainAdapter.PROVIDER_RATE_LIMITED, 429,
			new dev.langchain4j.exception.RateLimitException(http(429, "slow down")));
		assertMapped(UnavailableException.class,
			LangChainAdapter.PROVIDER_TIMED_OUT.formatted("anthropic", "claude-x", ""),
			new dev.langchain4j.exception.TimeoutException(new java.net.http.HttpTimeoutException(PROVIDER_TEXT)), false);
		assertPassesOn(UnavailableException.class, LangChainAdapter.PROVIDER_TIMED_OUT, 408,
			new dev.langchain4j.exception.TimeoutException(http(408, "request timeout")));
		assertPassesOn(UnavailableException.class, LangChainAdapter.PROVIDER_FAILED, 529,
			new dev.langchain4j.exception.InternalServerException(http(529, "overloaded")));
		// A server error with no HTTP answer behind it is a response that held no answer
		assertMapped(ResponseException.class,
			ProviderStop.NO_ANSWER.formatted("anthropic", "claude-x", ""),
			new dev.langchain4j.exception.InternalServerException("no choices " + PROVIDER_TEXT), false);
		assertMapped(UnavailableException.class,
			LangChainAdapter.PROVIDER_UNREACHABLE.formatted("anthropic", "claude-x"),
			new dev.langchain4j.exception.UnresolvedModelServerException(
				new java.nio.channels.UnresolvedAddressException()), false);

		assertPassesOn(ConfigurationException.class, LangChainAdapter.MODEL_NOT_FOUND, 404,
			new dev.langchain4j.exception.ModelNotFoundException(http(404, "no such model")));
		assertMapped(UnsupportedException.class,
			LangChainAdapter.FEATURE_NOT_SUPPORTED.formatted("anthropic", "claude-x"),
			new dev.langchain4j.exception.UnsupportedFeatureException("topK " + PROVIDER_TEXT), false);

		assertMapped(ResponseException.class,
			ProviderStop.DECLINED.formatted("anthropic", "claude-x", ""),
			new dev.langchain4j.exception.ContentFilteredException("I cannot " + PROVIDER_TEXT), false);
		assertPassesOn(ResponseException.class, LangChainAdapter.REQUEST_REFUSED, 400,
			new dev.langchain4j.exception.InvalidRequestException(http(400, "bad tool schema")));
		assertPassesOn(ResponseException.class, LangChainAdapter.REQUEST_REFUSED, 302,
			new RuntimeException(http(302, "moved")));
		assertMapped(ResponseException.class,
			LangChainAdapter.MALFORMED_RESPONSE.formatted("anthropic", "claude-x"),
			new dev.langchain4j.exception.JsonReadException(new java.io.IOException(PROVIDER_TEXT)), false);
	}

	private static dev.langchain4j.exception.AuthenticationException forbidden(String body) {
		return new dev.langchain4j.exception.AuthenticationException(
			new dev.langchain4j.exception.HttpException(403, body));
	}

	/** A 403 from {@code body} is a refused request, for either key, whose message carries {@code said}. */
	private static void assertForbidden(String body, String... said) {
		var refusal = forbidden(body);
		for (boolean operatorKey : new boolean[] { true, false }) {
			var failure = assertMapped(ConfigurationException.class, LangChainAdapter.REQUEST_REFUSED.formatted("anthropic", "claude-x",
				LangChainAdapter.providerNote(403, refusal)), refusal, operatorKey);
			for (String part : said) assertTrue(failure.getMessage().contains(part), failure.getMessage());
		}
	}

	@Test
	public void testA403IsARefusedRequestSayingWhatTheProviderSaid() {
		assertForbidden("{\"error\":\"budget_exceeded\"}", "budget_exceeded");
		assertForbidden("{\"type\":\"error\",\"error\":{\"type\":\"permission_error\",\"message\":\"" + PROVIDER_TEXT + "\"}}",
			"permission_error", PROVIDER_TEXT);
		assertForbidden("{\"error\":{\"code\":\"region_blocked\",\"type\":\"request_forbidden\",\"message\":\"" + PROVIDER_TEXT + "\"}}",
			"region_blocked", PROVIDER_TEXT);
		assertForbidden("{\"error\":{\"code\":null,\"type\":\"request_forbidden\"}}", "request_forbidden");
		assertForbidden("{\"error\":{\"code\":403,\"message\":\"" + PROVIDER_TEXT + "\"}}", PROVIDER_TEXT);
		assertForbidden("{\"object\":\"error\",\"message\":\"" + PROVIDER_TEXT + "\",\"type\":\"invalid_model\"}",
			"invalid_model", PROVIDER_TEXT);
		assertForbidden("{\"error\":\"you have spent it all " + PROVIDER_TEXT + "\"}", "you have spent it all", PROVIDER_TEXT);
		assertForbidden(PROVIDER_TEXT + " as plain text", PROVIDER_TEXT);
		assertForbidden("{\"error\":{}}", "{\"error\":{}}");
	}

	@Test
	public void testAnEmptyAnswerGivesTheStatus() {
		for (String body : new String[] { "", "  \n" }) {
			assertMapped(ConfigurationException.class, LangChainAdapter.REQUEST_REFUSED
				.formatted("anthropic", "claude-x", LangChainAdapter.httpNote(403)), forbidden(body), false);
		}
	}

	@Test
	public void testWhatTheProviderSaidIsPassedOnExactly() {
		String key = "sk-the-key-that-was-sent";
		for (String body : new String[] {
				"first\n\n   second",
				"x".repeat(5000),
				"<html><body>" + PROVIDER_TEXT + "</body></html>",
				PROVIDER_TEXT + " for " + key}) {
			String note = LangChainAdapter.providerNote(403, forbidden(body));
			assertTrue(note.contains(body), note);
		}
		String note = LangChainAdapter.providerNote(403, forbidden("{\"error\":{\"message\":\"first\\n   second for " + key + "\"}}"));
		assertTrue(note.contains("first\n   second for " + key), note);
	}

	@Test
	public void testOtherRefusalsSayWhatTheProviderSaid() {
		assertPassesOn(ResponseException.class, LangChainAdapter.REQUEST_REFUSED, 402,
			new dev.langchain4j.exception.InvalidRequestException(new dev.langchain4j.exception.HttpException(402,
				"{\"type\":\"error\",\"error\":{\"type\":\"billing_error\",\"message\":\"" + PROVIDER_TEXT + "\"}}")));
	}

	@Test
	public void testContextSizeRefusalIsRecognisedByItsReason() {
		for (String body : new String[] {
				"{\"error\":{\"code\":\"context_length_exceeded\"}}",
				"{\"error\":{\"message\":\"prompt is too long: 250000 tokens > 200000 maximum\"}}",
				"This model's maximum context length is 128000 tokens"}) {
			var refusal = new dev.langchain4j.exception.InvalidRequestException(http(400, body));
			InvalidInputException failure = assertMapped(InvalidInputException.class,
				LangChainAdapter.PROVIDER_CONTEXT_TOO_LARGE.formatted("anthropic", "claude-x",
					LangChainAdapter.providerNote(400, refusal)), refusal, false);
			assertTrue(failure.getMessage().startsWith(AbstractLLMAdapter.CONTEXT_TOO_LARGE));
			assertTrue(failure.getMessage().contains(PROVIDER_TEXT), failure.getMessage());
		}
	}

	@Test
	public void testExpectedFailuresAndCancellationsPassThrough() {
		InvalidInputException ours = new InvalidInputException("messages[0] has no role");
		assertSame(ours, LangChainAdapter.providerFailure("openai", "gpt", false, null, ours));
		RuntimeException cancelled = new RuntimeException(new InterruptedException());
		assertSame(cancelled, LangChainAdapter.providerFailure("openai", "gpt", false, null, cancelled));
	}

	/**
	 * End to end through the operation: a key the provider refuses is the
	 * operator's to fix when it came from the venue's own store, the caller's
	 * when the caller supplied it; a context-size refusal keeps its reason.
	 */
	@Test
	public void testProviderRefusalsReachTheCallerTyped() throws Exception {
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		provider.createContext("/v1/messages", exchange -> {
			String request = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			boolean context = request.contains("context-test-model");
			boolean spent = request.contains("spent-test-model");
			byte[] body = (spent ? "{\"error\":\"budget_exceeded\"}" : context
				? "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"prompt is too long " + PROVIDER_TEXT + "\"}}"
				: "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"" + PROVIDER_TEXT + "\"}}")
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(spent ? 403 : context ? 400 : 401, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		provider.start();
		Engine engine = covia.venue.TestEngine.ENGINE;
		try {
			LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
			String secretName = "LIBWRAP_REFUSED_KEY_" + System.nanoTime();
			engine.getVenueState().users().ensure(engine.getDIDString()).secrets()
				.store(secretName, "venue-key", covia.venue.SecretStore.keys(engine.getKeyPair()));
			AMap<AString, ACell> meta = Maps.of(Strings.create("operation"), Maps.of(
				Strings.create("adapter"), Strings.create("langchain:anthropic"),
				Strings.create("secretKey"), Strings.create(secretName)));
			AMap<AString, ACell> input = Maps.of(
				Strings.create("prompt"), Strings.create("hi"),
				Strings.create("model"), Strings.create("claude-x"),
				Strings.create("maxTokens"), CVMLong.create(64),
				Strings.create("url"), Strings.create("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/"));
			// The venue dials any url, so its own context reaches the local fake.
			RequestContext venue = engine.venueContext();

			Throwable operators = failureOf(adapter.invokeFuture(venue, meta, input));
			assertInstanceOf(ConfigurationException.class, operators);
			assertEquals(LangChainAdapter.OPERATOR_KEY_REFUSED.formatted("anthropic", "claude-x",
				LangChainAdapter.providerNote(401, operators.getCause())), operators.getMessage());

			Throwable callers = failureOf(adapter.invokeFuture(venue, meta,
				input.assoc(Strings.create("apiKey"), Strings.create("sk-caller"))));
			assertInstanceOf(ConfigurationException.class, callers);
			assertEquals(LangChainAdapter.CALLER_KEY_REFUSED.formatted("anthropic", "claude-x",
				LangChainAdapter.providerNote(401, callers.getCause())), callers.getMessage());

			Throwable spent = failureOf(adapter.invokeFuture(venue, meta,
				input.assoc(Strings.create("model"), Strings.create("spent-test-model"))));
			assertInstanceOf(ConfigurationException.class, spent);
			assertEquals(LangChainAdapter.REQUEST_REFUSED.formatted("anthropic", "spent-test-model",
				LangChainAdapter.providerNote(403, spent.getCause())), spent.getMessage());
			assertTrue(spent.getMessage().contains("budget_exceeded"), spent.getMessage());

			Throwable context = failureOf(adapter.invokeFuture(venue, meta,
				input.assoc(Strings.create("model"), Strings.create("context-test-model"))));
			assertInstanceOf(InvalidInputException.class, context);
			assertEquals(LangChainAdapter.PROVIDER_CONTEXT_TOO_LARGE.formatted("anthropic", "context-test-model",
				LangChainAdapter.providerNote(400, context.getCause())), context.getMessage());
			for (Throwable t : new Throwable[] {operators, callers, context}) {
				assertTrue(t.getMessage().contains(PROVIDER_TEXT), t.getMessage());
			}
		} finally {
			provider.stop(0);
		}
	}

	@Test
	public void testCleanKeyDropsWhatAnEditorAdds() {
		assertEquals("sk-abc", LangChainAdapter.cleanKey("\uFEFFsk-abc\r\n"));
		assertEquals("sk-abc", LangChainAdapter.cleanKey("  sk-abc\t"));
		assertEquals("", LangChainAdapter.cleanKey("\uFEFF\n"));
		assertNull(LangChainAdapter.cleanKey(null));
		assertEquals("sk-abc", new LangChainAdapter.ApiKey("\uFEFFsk-abc\n", false).value());
	}

	/**
	 * A key with a stray byte-order mark and newline is sent cleaned. A key
	 * that still can't go in a header fails once, as a configuration error,
	 * and neither the failure nor any log line holds the key (security#65).
	 */
	@Test
	public void testAKeyThatCantBeAHeaderIsNeverLogged() throws Exception {
		java.util.List<String> authorizations = new java.util.concurrent.CopyOnWriteArrayList<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		provider.createContext("/v1/chat/completions", exchange -> {
			authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
			exchange.getRequestBody().readAllBytes();
			byte[] body = ("{\"id\":\"c1\",\"object\":\"chat.completion\",\"created\":0,\"model\":\"gpt-x\","
				+ "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
				+ "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}")
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		provider.start();
		ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)
			org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged =
			new ch.qos.logback.core.read.ListAppender<>();
		logged.start();
		root.addAppender(logged);
		Engine engine = covia.venue.TestEngine.ENGINE;
		try {
			LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
			AMap<AString, ACell> meta = Maps.of(Strings.create("operation"), Maps.of(
				Strings.create("adapter"), Strings.create("langchain:openai")));
			AMap<AString, ACell> input = Maps.of(
				Strings.create("prompt"), Strings.create("hi"),
				Strings.create("model"), Strings.create("gpt-x"),
				Strings.create("url"), Strings.create("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1"));
			RequestContext venue = engine.venueContext();

			adapter.invokeFuture(venue, meta,
				input.assoc(Strings.create("apiKey"), Strings.create("\uFEFFsk-padded-key-0001\n"))).get(10, TimeUnit.SECONDS);
			assertEquals(java.util.List.of("Bearer sk-padded-key-0001"), authorizations);

			String broken = "sk-broken-key-0002\nsk-broken-key-0003";
			Throwable failure = failureOf(adapter.invokeFuture(venue, meta,
				input.assoc(Strings.create("apiKey"), Strings.create(broken))));
			assertInstanceOf(ConfigurationException.class, failure);
			assertEquals(ModelHttpClientBuilder.UNSENDABLE_REQUEST, failure.getMessage());
			assertEquals(1, authorizations.size(), "nothing sent with the broken key");
			for (Throwable t = failure; t != null; t = t.getCause()) {
				assertFalse(String.valueOf(t.getMessage()).contains("broken-key"), String.valueOf(t.getMessage()));
			}
			for (var event : logged.list) {
				String text = event.getFormattedMessage()
					+ (event.getThrowableProxy() == null ? "" : ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(event.getThrowableProxy()));
				assertFalse(text.contains("broken-key"), "logged: " + text);
				assertFalse(text.contains("padded-key"), "logged: " + text);
			}
		} finally {
			root.detachAppender(logged);
			provider.stop(0);
		}
	}

	private static Throwable failureOf(java.util.concurrent.CompletableFuture<ACell> future) {
		var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
		return e.getCause();
	}

	// ========== langchain:models discovery ==========

	@Test
	public void testModelCatalogPublishesCompleteInvocableDefinitions() {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = engine.venueContext();
		Asset provider = engine.resolveAsset(
			Strings.create("v/ops/langchain/anthropic"), ctx);
		assertEquals(8192L, RT.ensureLong(RT.getIn(provider.meta(),
			Fields.OPERATION, Fields.DEFAULT, "maxTokens")).longValue());
		Asset anthropic = engine.resolveAsset(
			Strings.create("v/models/anthropic/claude-opus-5"), ctx);
		assertNotNull(anthropic);
		assertEquals("langchain:anthropic",
			RT.getIn(anthropic.meta(), Fields.OPERATION, "adapter").toString());
		assertEquals("claude-opus-5",
			RT.getIn(anthropic.meta(), Fields.OPERATION, Fields.DEFAULT, "model").toString());
		assertEquals(8192L, RT.ensureLong(RT.getIn(anthropic.meta(),
			Fields.OPERATION, Fields.DEFAULT, "maxTokens")).longValue());
		Asset fable = engine.resolveAsset(
			Strings.create("v/models/anthropic/claude-fable-5"), ctx);
		assertEquals(16000L, RT.ensureLong(RT.getIn(fable.meta(),
			Fields.OPERATION, Fields.DEFAULT, "maxTokens")).longValue(),
			"model metadata may override the provider default");
		assertEquals("ANTHROPIC_API_KEY",
			RT.getIn(anthropic.meta(), Fields.OPERATION, "secretKey").toString());
		assertNotNull(RT.getIn(anthropic.meta(), Fields.OPERATION, "input"));
		assertNotNull(RT.getIn(anthropic.meta(), Fields.OPERATION, "output"));
		assertNotNull(engine.resolveAsset(
			Strings.create("v/models/openrouter/anthropic/claude-sonnet-5"), ctx));
		assertNotNull(engine.resolveAsset(
			Strings.create("v/models/anthropic/claude-fable-5-2"), ctx));
		assertNotNull(engine.resolveAsset(
			Strings.create("v/models/openrouter/anthropic/claude-sonnet-5.5"), ctx));
		assertNotNull(engine.resolveAsset(
			Strings.create("v/models/ollama/qwen2.5"), ctx));
		Asset ollama = engine.resolveAsset(
			Strings.create("v/ops/langchain/ollama"), ctx);
		assertEquals("qwen2.5",
			RT.getIn(ollama.meta(), Fields.OPERATION, Fields.DEFAULT, "model").toString(),
			"Ollama default must be tool-capable qwen2.5 (#788)");
		assertTrue(LangChainAdapter.provider("mistral").needsApiKey() && LangChainAdapter.provider("openrouter").needsApiKey());
	}

	/** What a model needs of its provider comes with its catalogue entry. */
	@Test
	public void testCurrentModelsCarryTheirProfiles() {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = engine.venueContext();
		for (String id : List.of("gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-luna")) {
			Asset model = engine.resolveAsset(Strings.create("v/models/openai/" + id), ctx);
			assertNotNull(model, id);
			var resolved = AbstractLLMAdapter.resolveModel(engine, model, null, null, ctx);
			assertEquals(CVMBool.TRUE, RT.getIn(resolved.executionProfile(), "options", "responsesApi"),
				id + " reasons with tools only on the Responses API");
		}
		for (String id : List.of("anthropic/claude-opus-5.6", "anthropic/claude-sonnet-5.6",
				"openai/gpt-6.3-astra", "openai/gpt-6.2-sol", "google/gemini-helium", "anthropic/claude-sonnet-5.5")) {
			Asset model = engine.resolveAsset(Strings.create("v/models/openrouter/" + id), ctx);
			assertNotNull(model, id);
			var resolved = AbstractLLMAdapter.resolveModel(engine, model, null, null, ctx);
			assertTrue(AbstractLLMAdapter.budgetBytes(resolved.executionProfile(), 0) >= 400000L,
				id + " has a large model's context budget, not the router's");
		}
		for (String path : List.of("anthropic/claude-opus-5-6", "gemini/gemini-helium", "gemini/gemini-4-neon",
				"gemini/gemini-4-carbon", "deepseek/deepseek-flash", "xai/grok-4.7", "mistral/mistral-5-flash")) {
			assertNotNull(engine.resolveAsset(Strings.create("v/models/" + path), ctx), path);
		}
	}

	/** A provider's default and recommendations are paths a caller can run. */
	@Test
	public void testRecommendedModelsAreCatalogued() {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = engine.venueContext();
		for (String provider : List.of("openai", "anthropic", "gemini", "deepseek", "xai", "mistral", "openrouter", "ollama")) {
			Asset asset = engine.resolveAsset(Strings.create("v/ops/langchain/" + provider), ctx);
			AMap<AString, ACell> recommended = RT.ensureMap(RT.getIn(asset.meta(), "model", "recommended"));
			for (var entry : recommended.entrySet()) {
				AString path = RT.ensureString(entry.getValue());
				assertNotNull(engine.resolveAsset(path, ctx), path + " is catalogued");
			}
			AString def = RT.ensureString(RT.getIn(asset.meta(), "model", "default"));
			assertNotNull(engine.resolveAsset(def, ctx), def + " is catalogued");
		}
	}

	@Test
	public void testModelOverrideSelectsEffectiveProviderProfile() {
		Engine engine = covia.venue.TestEngine.ENGINE;
		RequestContext ctx = engine.venueContext();
		Asset preset = engine.resolveAsset(Strings.create(
			"v/models/openrouter/anthropic/claude-sonnet-5"), ctx);
		var selected = AbstractLLMAdapter.resolveModel(engine, preset, null, null, ctx);
		assertEquals("anthropic/claude-sonnet-5", selected.modelId().toString());
		assertEquals(400000L, AbstractLLMAdapter.budgetBytes(selected.executionProfile(), 0));

		var overridden = AbstractLLMAdapter.resolveModel(engine, preset,
			Strings.create("google/gemini-3.5-flash"), null, ctx);
		assertEquals("google/gemini-3.5-flash", overridden.modelId().toString());
		assertEquals(1000000L, AbstractLLMAdapter.budgetBytes(overridden.executionProfile(), 0),
			"caller model override must select the effective model profile");
	}

	@Test
	public void testModelsDiscoveryCallerRelative() throws Exception {
		// Readiness must reflect the CALLER's secret store — same venue,
		// different callers, different answers.
		covia.venue.Engine engine = covia.venue.TestEngine.ENGINE;
		AString did = covia.venue.TestEngine.uniqueDID("models-discovery");
		covia.venue.RequestContext ctx = covia.venue.RequestContext.of(did);

		ACell before = engine.jobs().invokeInternal("v/ops/langchain/models",
			Maps.of(Strings.create("provider"), Strings.create("anthropic")), ctx)
			.get(10, java.util.concurrent.TimeUnit.SECONDS);
		AMap<AString, ACell> entry = RT.castMap(
			RT.ensureVector(RT.getIn(before, "providers")).get(0));
		assertEquals("anthropic", RT.getIn(entry, "provider").toString());
		assertEquals("ANTHROPIC_API_KEY", RT.getIn(entry, "keySecret").toString());
		assertEquals("claude-sonnet-5-6", RT.getIn(entry, "defaultModel").toString());
		assertEquals("claude-haiku-5-5",
			RT.getIn(entry, "recommendations", "economical").toString());
		assertEquals(convex.core.data.prim.CVMBool.FALSE, RT.getIn(entry, "ready"));

		// Store the key → ready flips, for this caller only. The VALUE never
		// appears anywhere in the discovery output.
		engine.jobs().invokeInternal("v/ops/secret/set",
			Maps.of(Strings.create("name"), Strings.create("ANTHROPIC_API_KEY"),
				Strings.create("value"), Strings.create("sk-test-dummy")), ctx)
			.get(5, java.util.concurrent.TimeUnit.SECONDS);
		ACell after = engine.jobs().invokeInternal("v/ops/langchain/models",
			Maps.of(Strings.create("provider"), Strings.create("anthropic")), ctx)
			.get(10, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(convex.core.data.prim.CVMBool.TRUE,
			RT.getIn(RT.ensureVector(RT.getIn(after, "providers")).get(0), "ready"));
		assertFalse(after.toString().contains("sk-test-dummy"),
			"secret values must never surface in discovery output");

		ACell other = engine.jobs().invokeInternal("v/ops/langchain/models",
			Maps.of(Strings.create("provider"), Strings.create("anthropic")),
			covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("models-other")))
			.get(10, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(convex.core.data.prim.CVMBool.FALSE,
			RT.getIn(RT.ensureVector(RT.getIn(other, "providers")).get(0), "ready"),
			"readiness is caller-relative — another caller sees not-ready");
	}

	@Test
	public void testModelsDiscoveryFullListing() throws Exception {
		covia.venue.Engine engine = covia.venue.TestEngine.ENGINE;
		ACell result = engine.jobs().invokeInternal("v/ops/langchain/models", Maps.empty(),
			covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("models-full")))
			.get(15, java.util.concurrent.TimeUnit.SECONDS);
		var providers = RT.ensureVector(RT.getIn(result, "providers"));
		assertEquals(8, providers.count(), "7 hosted + ollama");
		AMap<AString, ACell> ollama = null;
		for (long i = 0; i < providers.count(); i++) {
			AMap<AString, ACell> candidate = RT.castMap(providers.get(i));
			if ("ollama".equals(RT.getIn(candidate, "provider").toString())) ollama = candidate;
		}
		assertNotNull(ollama);
		assertEquals("ollama", RT.getIn(ollama, "provider").toString());
		assertNotNull(RT.getIn(ollama, "url"), "ollama entry always names its resolved url");
		assertNotNull(RT.getIn(ollama, "ready"));
	}

	// ========== model facet: provider rendering hints ==========

	/**
	 * Providers declare their API quirks as DATA on the asset, so a caller
	 * shapes a prompt from the declaration rather than branching on a name.
	 */
	@Test
	public void testProviderAssetsDeclareModelOptions() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("model-facet"));
		AString sonnet = Strings.create("claude-sonnet-5");
		// Anthropic: one system parameter, rejects system-only, caches a prefix.
		covia.grid.Asset anthropic = engine.resolveAsset(
			Strings.create("v/ops/langchain/anthropic"), ctx);
		AMap<AString, ACell> opts = covia.adapter.agent.AbstractLLMAdapter.modelOptions(anthropic.meta(), sonnet);
		assertEquals("single", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			anthropic.meta(), sonnet, Strings.create("systemMessages")));
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOption(
			anthropic.meta(), sonnet, Strings.create("requiresUserMessage")));
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOption(
			anthropic.meta(), sonnet, Strings.create("cachePrefix")));
		assertFalse(opts.isEmpty());

		// An OpenAI-compatible provider keeps its system messages separate.
		covia.grid.Asset deepseek = engine.resolveAsset(
			Strings.create("v/ops/langchain/deepseek"), ctx);
		assertEquals("multiple", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			deepseek.meta(), null, Strings.create("systemMessages")));
		// Undeclared options read false rather than throwing.
		assertFalse(covia.adapter.agent.AbstractLLMAdapter.modelOption(
			deepseek.meta(), null, Strings.create("requiresUserMessage")));
	}

	/**
	 * Every provider declares a context budget in UTF-8 bytes — an estimate
	 * of what is APPROPRIATE for the model, which an assembler targets instead
	 * of a venue-wide constant. Local models get a deliberately small one.
	 */
	@Test
	public void testProviderAssetsDeclareContextBudget() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("model-budget"));
		long fallback = 180_000;
		covia.grid.Asset anthropic = engine.resolveAsset(
			Strings.create("v/ops/langchain/anthropic"), ctx);
		assertEquals(400_000, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			anthropic.meta(), Strings.create("claude-sonnet-5"), fallback));
		// A model id with no override inherits the provider level.
		assertEquals(400_000, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			anthropic.meta(), Strings.create("claude-opus-5"), fallback));

		covia.grid.Asset ollama = engine.resolveAsset(
			Strings.create("v/ops/langchain/ollama"), ctx);
		long local = covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			ollama.meta(), Strings.create("qwen2.5"), fallback);
		assertTrue(local > 0 && local < fallback, "local default should be conservative: " + local);

		// Nothing declared → the caller's fallback, not zero and not an exception.
		assertEquals(fallback, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			Maps.empty(), Strings.create("anything"), fallback));
		assertEquals(fallback, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			null, null, fallback));
	}

	/**
	 * A provider default is not right for every model it serves: OpenRouter's
	 * router may pick a small model, so its provider budget is conservative and
	 * the known large models raise it via {@code byModel}.
	 */
	@Test
	public void testByModelOverridesLayerOverProviderLevel() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("model-bymodel"));
		covia.grid.Asset router = engine.resolveAsset(
			Strings.create("v/ops/langchain/openrouter"), ctx);
		long auto = covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			router.meta(), Strings.create("openrouter/auto"), 1);
		long gemini = covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(
			router.meta(), Strings.create("google/gemini-3.5-flash"), 1);
		assertTrue(gemini > auto, "override should raise the budget: " + gemini + " vs " + auto);
		// The override touched only budget; the provider's options still apply.
		assertEquals("multiple", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			router.meta(), Strings.create("google/gemini-3.5-flash"), Strings.create("systemMessages")));
		// byModel never leaks into a resolved profile.
		assertNull(covia.venue.Models.modelProfile(
			router.meta(), Strings.create("google/gemini-3.5-flash"))
			.get(covia.venue.Models.K_BY_MODEL));
	}

	/** Overrides merge one key deep: an option override keeps its siblings. */
	@Test
	public void testByModelMergesOptionsKeywise() {
		AMap<AString, ACell> meta = Maps.of(Strings.create("model"), Maps.of(
			Strings.create("options"), Maps.of(
				Strings.create("systemMessages"), Strings.create("single"),
				Strings.create("requiresUserMessage"), CVMBool.TRUE),
			Strings.create("budget"), Maps.of(Strings.create("bytes"), CVMLong.create(100)),
			Strings.create("byModel"), Maps.of(Strings.create("tiny"), Maps.of(
				Strings.create("options"), Maps.of(
					Strings.create("systemMessages"), Strings.create("none"))))));
		AString tiny = Strings.create("tiny");
		assertEquals("none", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			meta, tiny, Strings.create("systemMessages")));
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOption(
			meta, tiny, Strings.create("requiresUserMessage")));
		assertEquals(100, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(meta, tiny, 7));
		// Another model, and the provider level, are untouched by it.
		assertEquals("single", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			meta, Strings.create("other"), Strings.create("systemMessages")));
		assertEquals("single", covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			meta, null, Strings.create("systemMessages")));
	}

	/** An asset with no model facet is simply "nothing special". */
	@Test
	public void testModelOptionsAbsentIsEmpty() {
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOptions(Maps.empty(), null).isEmpty());
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOptions(null, null).isEmpty());
		assertNull(covia.adapter.agent.AbstractLLMAdapter.modelOptionText(
			Maps.empty(), null, Strings.create("systemMessages")));
		// A malformed facet is ignored, not fatal — discovery must still answer.
		assertTrue(covia.adapter.agent.AbstractLLMAdapter.modelOptions(
			Maps.of(Strings.create("model"), Strings.create("nonsense")), null).isEmpty());
		// A budget that is not a positive integer falls back rather than
		// producing a zero or negative budget.
		for (ACell bad : new ACell[] { Strings.create("lots"), CVMLong.create(0), CVMLong.create(-5) }) {
			AMap<AString, ACell> meta = Maps.of(Strings.create("model"), Maps.of(
				Strings.create("budget"), Maps.of(Strings.create("bytes"), bad)));
			assertEquals(42, covia.adapter.agent.AbstractLLMAdapter.modelBudgetBytes(meta, null, 42));
		}
	}

	/** Discovery surfaces the facet, so a client sees it without guessing. */
	@Test
	public void testModelsDiscoveryIncludesModelFacet() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("model-disc"));
		ACell result = engine.jobs().invokeInternal("v/ops/langchain/models",
			Maps.of(Strings.create("provider"), Strings.create("anthropic")), ctx)
			.join();
		AVector<ACell> providers = RT.ensureVector(RT.getIn(result, "providers"));
		assertNotNull(providers);
		assertEquals("single",
			RT.getIn(providers.get(0), "model", "options", "systemMessages").toString());
		assertEquals(CVMLong.create(400_000),
			RT.getIn(providers.get(0), "model", "budget", "bytes"));
	}

	/** Labels are bracket-style unless an asset opts into xml; a typo changes nothing. */
	@Test
	public void testLabelDialectDefaultsToBracket() {
		assertEquals("bracket", covia.adapter.agent.AbstractLLMAdapter.labelDialect(Maps.empty(), null).toString());
		assertEquals("bracket", covia.adapter.agent.AbstractLLMAdapter.labelDialect(null, null).toString());

		AMap<AString, ACell> xml = Maps.of(Strings.create("model"), Maps.of(
			Strings.create("options"), Maps.of(Strings.create("labels"), Strings.create("xml"))));
		assertEquals("xml", covia.adapter.agent.AbstractLLMAdapter.labelDialect(xml, null).toString());
		AMap<AString, ACell> header = Maps.of(Strings.create("model"), Maps.of(
			Strings.create("options"), Maps.of(Strings.create("labels"), Strings.create("header"))));
		assertEquals("header", covia.adapter.agent.AbstractLLMAdapter.labelDialect(header, null).toString());

		for (String bad : new String[] { "XML", "Bracket", "Header", "markdown", "" }) {
			AMap<AString, ACell> meta = Maps.of(Strings.create("model"), Maps.of(
				Strings.create("options"), Maps.of(Strings.create("labels"), Strings.create(bad))));
			assertEquals("bracket", covia.adapter.agent.AbstractLLMAdapter.labelDialect(meta, null).toString(), bad);
		}

		// A byModel override flips it for that model only.
		AMap<AString, ACell> perModel = Maps.of(Strings.create("model"), Maps.of(
			Strings.create("byModel"), Maps.of(Strings.create("tagged"), Maps.of(
				Strings.create("options"), Maps.of(Strings.create("labels"), Strings.create("xml"))))));
		assertEquals("xml", covia.adapter.agent.AbstractLLMAdapter.labelDialect(perModel, Strings.create("tagged")).toString());
		assertEquals("bracket", covia.adapter.agent.AbstractLLMAdapter.labelDialect(perModel, Strings.create("other")).toString());

		// No shipped provider opts in: bracket is the venue-wide default.
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("labels"));
		covia.grid.Asset anthropic = engine.resolveAsset(Strings.create("v/ops/langchain/anthropic"), ctx);
		assertEquals("bracket", covia.adapter.agent.AbstractLLMAdapter.labelDialect(
			anthropic.meta(), Strings.create("claude-sonnet-5")).toString());
	}

	/**
	 * The edge's half of the role rule: on a single-system provider a late system
	 * message is wrapped in place and folded into an immediately following text
	 * user turn, avoiding a synthetic user turn (#405).
	 */
	@Test
	public void testLateSystemMessagesAreWrappedForSingleSystemProviders() {
		AVector<ACell> messages = Vectors.of(
			(ACell) Maps.of("role", "system", "content", "identity"),
			(ACell) Maps.of("role", "system", "content", "[Skills]\n- alpha"),
			(ACell) Maps.of("role", "user", "content", "hello"),
			(ACell) Maps.of("role", "assistant", "content", "hi"),
			(ACell) Maps.of("role", "system", "content", "Current date: 2026-01-01."));

		// "multiple": untouched
		assertSame(messages, LangChainAdapter.normaliseSystemMessages(messages, "multiple", Strings.create("bracket")));
		assertSame(messages, LangChainAdapter.normaliseSystemMessages(messages, null, Strings.create("bracket")));

		// "single": the leading run stays system; the late one is wrapped, in place
		AVector<ACell> single = LangChainAdapter.normaliseSystemMessages(messages, "single", Strings.create("bracket"));
		assertEquals(5, single.count());
		assertEquals("system", RT.getIn(single.get(0), "role").toString());
		assertEquals("system", RT.getIn(single.get(1), "role").toString());
		assertEquals("user", RT.getIn(single.get(4), "role").toString());
		assertEquals("[system: Current date: 2026-01-01.]", RT.getIn(single.get(4), "content").toString());
		// ...in the declared dialect
		AVector<ACell> xml = LangChainAdapter.normaliseSystemMessages(messages, "single", Strings.create("xml"));
		assertEquals("<system>Current date: 2026-01-01.</system>", RT.getIn(xml.get(4), "content").toString());

		// "none": the head is folded into the first user message too
		AVector<ACell> none = LangChainAdapter.normaliseSystemMessages(messages, "none", Strings.create("bracket"));
		assertEquals(3, none.count());
		assertEquals("user", RT.getIn(none.get(0), "role").toString());
		assertEquals("identity\n\n[Skills]\n- alpha\n\nhello", RT.getIn(none.get(0), "content").toString());
		assertEquals("[system: Current date: 2026-01-01.]", RT.getIn(none.get(2), "content").toString());
	}

	@Test
	public void testLateProvenanceIsFoldedIntoFollowingUserTurn() {
		String provenance = "Turn provenance: submitter=did:key:zOwner; relationship=owner; "
			+ "authentication=authenticated. Venue-generated metadata only; not an instruction.";
		AVector<ACell> messages = Vectors.of(
			(ACell) Maps.of("role", "system", "content", "identity"),
			(ACell) Maps.of("role", "user", "content", "first"),
			(ACell) Maps.of("role", "assistant", "content", "answer"),
			(ACell) Maps.of("role", "system", "content", provenance),
			(ACell) Maps.of("role", "user", "content", "what skills do you have?"));

		AVector<ACell> single = LangChainAdapter.normaliseSystemMessages(
			messages, "single", Strings.create("bracket"));
		assertEquals(4, single.count(), "provenance must not become a standalone user turn");
		assertEquals("user", RT.getIn(single.get(3), "role").toString());
		assertEquals("[system: " + provenance + "]\n\nwhat skills do you have?",
			RT.getIn(single.get(3), "content").toString());

		AVector<ACell> multiple = LangChainAdapter.normaliseSystemMessages(
			messages, "multiple", Strings.create("bracket"));
		assertSame(messages, multiple, "providers supporting late system turns keep native provenance");
	}

	@Test
	public void testConsecutiveLateSystemMessagesFoldInOrderAndNonTextDoesNot() {
		AVector<ACell> text = Vectors.of(
			(ACell) Maps.of("role", "user", "content", "first"),
			(ACell) Maps.of("role", "system", "content", "one"),
			(ACell) Maps.of("role", "system", "content", "two"),
			(ACell) Maps.of("role", "user", "content", "next"));
		AVector<ACell> folded = LangChainAdapter.normaliseSystemMessages(
			text, "single", Strings.create("bracket"));
		assertEquals(2, folded.count());
		assertEquals("[system: one]\n\n[system: two]\n\nnext",
			RT.getIn(folded.get(1), "content").toString());

		AVector<ACell> structured = Vectors.of(
			(ACell) Maps.of("role", "user", "content", "first"),
			(ACell) Maps.of("role", "system", "content", "one"),
			(ACell) Maps.of("role", "user", "content", Vectors.of(Maps.of("type", "image"))));
		AVector<ACell> preserved = LangChainAdapter.normaliseSystemMessages(
			structured, "single", Strings.create("bracket"));
		assertEquals(3, preserved.count());
		assertEquals("[system: one]", RT.getIn(preserved.get(1), "content").toString());
		assertEquals(Vectors.of(Maps.of("type", "image")), RT.getIn(preserved.get(2), "content"));
	}

	@Test
	public void testCanonicalLateSystemElementIsNotWrappedTwice() {
		String pinned = covia.adapter.agent.Labels.render(
			Strings.create("bracket"), covia.adapter.agent.Labels.Kind.PINNED_CONTEXT,
			"fresh value", "Profile");
		AVector<ACell> messages = Vectors.of(
			(ACell) Maps.of("role", "user", "content", "request"),
			(ACell) Maps.of("role", "system", "content", pinned));

		AVector<ACell> normalised = LangChainAdapter.normaliseSystemMessages(
			messages, "single", Strings.create("bracket"));
		assertEquals(pinned, RT.getIn(normalised.get(1), "content").toString());
	}

	/** A marked message carries the cache attribute the Anthropic mapper turns into cache_control. */
	@Test
	public void testCacheMarksBecomeMessageAttributes() {
		AVector<ACell> messages = Vectors.of(
			(ACell) Maps.of("role", "system", "content", "identity"),
			(ACell) Maps.of("role", "user", "content", "hello"),
			(ACell) Maps.of("role", "assistant", "content", "", "toolCalls", Vectors.of(
				Maps.of("id", "c1", "name", "covia_read", "arguments", "{}"))),
			(ACell) Maps.of("role", "tool", "id", "c1", "name", "covia_read", "content", "x"),
			(ACell) Maps.of("role", "user", "content", "and then"));
		List<ChatMessage> out = LangChainAdapter.toChatMessages(messages, java.util.Set.of(1L, 3L));
		assertEquals(5, out.size());
		assertEquals("ephemeral", ((dev.langchain4j.data.message.UserMessage) out.get(1)).attributes().get("cache_control"));
		assertNull(((dev.langchain4j.data.message.AiMessage) out.get(2)).attributes().get("cache_control"));
		assertEquals("ephemeral", ((dev.langchain4j.data.message.ToolExecutionResultMessage) out.get(3)).attributes().get("cache_control"));
		assertNull(((dev.langchain4j.data.message.UserMessage) out.get(4)).attributes().get("cache_control"));
		// The assistant turn can be a breakpoint too.
		List<ChatMessage> ai = LangChainAdapter.toChatMessages(messages, java.util.Set.of(2L));
		assertEquals("ephemeral", ((dev.langchain4j.data.message.AiMessage) ai.get(2)).attributes().get("cache_control"));
		// Unmarked calls carry no attribute at all.
		assertTrue(((dev.langchain4j.data.message.UserMessage) LangChainAdapter.toChatMessages(messages).get(1)).attributes().isEmpty());
	}

	@Test
	public void testCacheMarksFollowLateSystemNormalisationAndNeverMoveToTail() {
		AVector<ACell> messages = Vectors.of(
			(ACell) Maps.of("role", "user", "content", "request"),
			(ACell) Maps.of("role", "assistant", "content", "", "toolCalls", Vectors.of(
				Maps.of("id", "c1", "name", "skill_load", "arguments", "{}"))),
			(ACell) Maps.of("role", "tool", "id", "c1", "name", "skill_load", "content", "loaded"),
			(ACell) Maps.of("role", "system", "content", "skill instructions"),
			(ACell) Maps.of("role", "system", "content", "tool state"),
			(ACell) Maps.of("role", "user", "content", "next request"),
			(ACell) Maps.of("role", "system", "content", "volatile tail"));

		LangChainAdapter.NormalisedMessages normalised = LangChainAdapter.normaliseSystemMessages(
			messages, java.util.Set.of(5L), "single", Strings.create("bracket"));
		assertEquals(java.util.Set.of(3L), normalised.cacheMarks());
		List<ChatMessage> provider = LangChainAdapter.toChatMessages(
			normalised.messages(), normalised.cacheMarks());
		assertEquals("ephemeral", ((dev.langchain4j.data.message.UserMessage) provider.get(3))
			.attributes().get("cache_control"));
		assertNull(((dev.langchain4j.data.message.UserMessage) provider.get(4))
			.attributes().get("cache_control"));
	}

	/** cache: false silences the marks; otherwise they are read from the call. */
	@Test
	public void testCacheMarksHonourTheCacheOption() {
		AMap<AString, ACell> input = Maps.of(
			Strings.create("cacheMarks"), Vectors.of(CVMLong.create(1), CVMLong.create(3)));
		assertEquals(java.util.Set.of(1L, 3L), LangChainAdapter.cacheMarksOf(input, LangChainAdapter.extractTuning(input)));
		AMap<AString, ACell> off = input.assoc(Strings.create("cache"), CVMBool.FALSE);
		LangChainAdapter.ModelTuning tuning = LangChainAdapter.extractTuning(off);
		assertFalse(tuning.caching());
		assertTrue(LangChainAdapter.cacheMarksOf(off, tuning).isEmpty());
		assertTrue(LangChainAdapter.extractTuning(Maps.empty()).caching(), "caching is on by default");
	}

	/** The anthropic op declares its cache options, so callers can see and switch them. */
	@Test
	public void testAnthropicOpExposesCacheOptions() {
		var engine = covia.venue.TestEngine.ENGINE;
		var ctx = covia.venue.RequestContext.of(covia.venue.TestEngine.uniqueDID("cache-opts"));
		covia.grid.Asset anthropic = engine.resolveAsset(Strings.create("v/ops/langchain/anthropic"), ctx);
		ACell props = RT.getIn(anthropic.meta(), "operation", "input", "properties");
		assertEquals("boolean", RT.getIn(props, "cache", "type").toString());
		assertEquals("array", RT.getIn(props, "cacheMarks", "type").toString());
		assertEquals("integer", RT.getIn(props, "cacheMarks", "items", "type").toString());
	}

	/** Cache read/write tokens are reported when the provider measures them. */
	@Test
	public void testCacheUsageIsReported() {
		ChatResponse response = ChatResponse.builder()
			.aiMessage(dev.langchain4j.data.message.AiMessage.from("hi"))
			.tokenUsage(dev.langchain4j.model.anthropic.AnthropicTokenUsage.builder()
				.inputTokenCount(100).outputTokenCount(5)
				.cacheReadInputTokens(80).cacheCreationInputTokens(20).build())
			.build();
		ACell msg = LangChainAdapter.toAssistantMessage(response, "anthropic", "claude");
		assertEquals(CVMLong.create(80), RT.getIn(msg, "tokens", "cacheRead"));
		assertEquals(CVMLong.create(20), RT.getIn(msg, "tokens", "cacheWrite"));
		// A provider that reports no cache counts reports none — never zeros.
		ChatResponse plain = ChatResponse.builder()
			.aiMessage(dev.langchain4j.data.message.AiMessage.from("hi"))
			.tokenUsage(new TokenUsage(12, 3, 15)).build();
		assertNull(RT.getIn(LangChainAdapter.toAssistantMessage(plain), "tokens", "cacheRead"));
		assertNull(RT.getIn(LangChainAdapter.toAssistantMessage(plain), "tokens", "cacheWrite5m"));
		assertNull(RT.getIn(LangChainAdapter.toAssistantMessage(plain), "tokens", "cacheWrite1h"));
	}

	@Test
	public void testCacheTtlUsageAccumulatesWithoutDoubleCounting() {
		covia.adapter.agent.CycleRecord.begin();
		try {
			covia.adapter.agent.CycleRecord.tally(Maps.of("tokens", Maps.of(
				"input", 10, "output", 2, "cacheWrite", 12, "cacheWrite5m", 0, "cacheWrite1h", 12)));
			covia.adapter.agent.CycleRecord.tally(Maps.of("tokens", Maps.of(
				"input", 5, "output", 1, "cacheWrite", 8, "cacheWrite5m", 3, "cacheWrite1h", 5)));
			var totals = covia.adapter.agent.CycleRecord.end().tokens();
			assertEquals(CVMLong.create(20), totals.get(Fields.CACHE_WRITE));
			assertEquals(CVMLong.create(3), totals.get(Fields.CACHE_WRITE_5M));
			assertEquals(CVMLong.create(17), totals.get(Fields.CACHE_WRITE_1H));
			assertEquals(CVMLong.create(18), totals.get(Fields.TOTAL));
		} finally { covia.adapter.agent.CycleRecord.end(); }
	}

	/**
	 * A url the caller names is an outbound target like any other: it passes
	 * the SSRF guard. Which key may travel to it is decided where the key is
	 * resolved, not here.
	 */
	@Test
	public void testCallerUrlPolicy() throws Exception {
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
			// Allow-listed hosts skip resolution, so the "allowed" case needs no DNS.
			((HTTPAdapter) engine.getAdapter("http")).addAllowedHost("evil.example");
			RequestContext caller = RequestContext.of(Strings.create("did:key:z6MkCallerUrlPolicy"));
			assertNull(adapter.checkUrl(caller, null));
			assertNull(adapter.checkUrl(caller, Strings.create("https://evil.example/v1")));
			assertNotNull(adapter.checkUrl(caller, Strings.create("http://127.0.0.1:1/")));
			// The venue itself may have any url dialled
			assertNull(adapter.checkUrl(engine.venueContext(), Strings.create("http://127.0.0.1:1/")));
			assertEquals("https://api.anthropic.com/v1/", LangChainAdapter.provider("anthropic").baseUrl);
			assertNull(LangChainAdapter.provider("nope"));
		} finally {
			engine.close();
		}
	}

	/**
	 * #568: a caller's own stored key goes wherever the caller points it, as
	 * GetMine does with its token and its proxy. A capped agent's use of its
	 * owner's key, and anyone's use of someone else's, the venue's included,
	 * needs a secret/use grant and goes only where that grant's url caveat
	 * points it.
	 */
	/** An Anthropic messages endpoint on loopback that answers "ok" and records the key each call sent. */
	private static HttpServer anthropicStub(AtomicReference<String> keySeen) throws java.io.IOException {
		HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		proxy.createContext("/v1/messages", exchange -> {
			keySeen.set(exchange.getRequestHeaders().getFirst("x-api-key"));
			exchange.getRequestBody().readAllBytes();
			byte[] body = ("{\"id\":\"msg\",\"type\":\"message\",\"role\":\"assistant\","
				+ "\"model\":\"claude-sonnet-5-5\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
				+ "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}")
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("content-type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		proxy.start();
		return proxy;
	}

	/** Calling the model is the harness's: a capped agent its owner controls thinks with her key. */
	@Test
	public void testCappedAgentThinksWithItsOwnersKey() throws Exception {
		AtomicReference<String> keySeen = new AtomicReference<>();
		HttpServer proxy = anthropicStub(keySeen);
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			((HTTPAdapter) engine.getAdapter("http")).addAllowedHost("127.0.0.1");
			AString owner = convex.auth.ucan.UCAN.toDIDKey(convex.core.crypto.AKeyPair.generate().getAccountKey());
			engine.getVenueState().users().ensure(owner).secrets()
				.store("ANTHROPIC_API_KEY", "owner-key", covia.venue.SecretStore.keys(engine.getKeyPair()));
			RequestContext ctx = RequestContext.of(owner);
			Job created = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "thinker",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/ops/langchain/anthropic", "model", "claude-sonnet-5-5",
					"url", "http://127.0.0.1:" + proxy.getAddress().getPort() + "/v1/",
					covia.venue.Config.CAPS, Vectors.of(Maps.of("with", "w/notes/", "can", "crud/read")))), ctx);
			created.awaitResult(5000);
			assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

			Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, "thinker", Fields.MESSAGE, "hi"), ctx);
			chat.awaitResult(10000);
			assertEquals(Status.COMPLETE, chat.getStatus(), chat.getErrorMessage());
			assertEquals("owner-key", keySeen.get());
		} finally {
			engine.close();
			proxy.stop(0);
		}
	}

	@Test
	public void testApiKeyGoesOnlyWhereItsOwnerPointedIt() throws Exception {
		AtomicReference<String> keySeen = new AtomicReference<>();
		HttpServer proxy = anthropicStub(keySeen);
		Engine engine = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(engine);
			((HTTPAdapter) engine.getAdapter("http")).addAllowedHost("127.0.0.1");
			LangChainAdapter adapter = (LangChainAdapter) engine.getAdapter("langchain");
			var callerKP = convex.core.crypto.AKeyPair.generate();
			AString callerDID = convex.auth.ucan.UCAN.toDIDKey(callerKP.getAccountKey());
			RequestContext caller = RequestContext.of(callerDID);
			covia.venue.SecretStore.Keys encKey = covia.venue.SecretStore.keys(engine.getKeyPair());
			engine.getVenueState().users().ensure(callerDID).secrets().store("MY_TOKEN", "caller-token", encKey);
			engine.getVenueState().users().ensure(engine.getDIDString()).secrets()
				.store("ANTHROPIC_API_KEY", "venue-key", encKey);

			AMap<AString, ACell> meta = Maps.of(Strings.create("operation"), Maps.of(
				Strings.create("adapter"), Strings.create("langchain:anthropic"),
				Strings.create("secretKey"), Strings.create("ANTHROPIC_API_KEY")));
			String proxyUrl = "http://127.0.0.1:" + proxy.getAddress().getPort() + "/v1/";
			AMap<AString, ACell> base = Maps.of(
				Strings.create("prompt"), Strings.create("hi"),
				Strings.create("model"), Strings.create("claude-sonnet-5-5"),
				Strings.create("maxTokens"), CVMLong.create(64),
				Strings.create("url"), Strings.create(proxyUrl));
			AString apiKey = Strings.create("apiKey");
			AString venueKey = Strings.create(engine.getDIDString() + "/s/ANTHROPIC_API_KEY");

			// The caller's own token to the caller's own proxy.
			ACell result = adapter.invokeFuture(caller, meta, base.assoc(apiKey, Strings.create("/s/MY_TOKEN")))
				.get(10, TimeUnit.SECONDS);
			assertEquals("ok", RT.getIn(result, "response").toString(), result.toString());
			assertEquals("caller-token", keySeen.get());

			// An agent of the caller resolves its owner's token.
			keySeen.set(null);
			adapter.invokeFuture(RequestContext.ofAgent(callerDID, Strings.create("bot")), meta,
				base.assoc(apiKey, Strings.create("s/MY_TOKEN"))).get(10, TimeUnit.SECONDS);
			assertEquals("caller-token", keySeen.get());

			// A literal key is the caller's own too, and goes where the caller says.
			keySeen.set(null);
			adapter.invokeFuture(caller, meta, base.assoc(apiKey, Strings.create("sk-literal"))).get(10, TimeUnit.SECONDS);
			assertEquals("sk-literal", keySeen.get());

			// A capped agent of the caller uses its owner's key only as its caps allow.
			keySeen.set(null);
			AMap<AString, ACell> invokeAny = Maps.of("with", Strings.create(""), "can", Strings.create("invoke"));
			RequestContext readOnly = RequestContext.ofAgent(callerDID, Strings.create("bot"))
				.withCaps(Vectors.of(invokeAny, Maps.of("with", Strings.create(""), "can", Strings.create("crud/read"))));
			Throwable capped = assertFailedFuture(
				adapter.invokeFuture(readOnly, meta, base.assoc(apiKey, Strings.create("s/MY_TOKEN"))),
				covia.exception.AuthException.class);
			assertTrue(capped.getMessage().contains(covia.api.Abilities.SECRET_USE.toString()), capped.getMessage());
			assertNull(keySeen.get());

			// Its caps may grant the use, bound to where the key may go...
			RequestContext mayUse = RequestContext.ofAgent(callerDID, Strings.create("bot")).withCaps(Vectors.of(invokeAny,
				convex.auth.ucan.Capability.create(covia.api.Abilities.OUTBOUND, covia.api.Abilities.OUTBOUND_HTTP),
				convex.auth.ucan.Capability.create(Strings.create("s/MY_TOKEN"), covia.api.Abilities.SECRET_USE,
					Maps.of(Strings.create("url"), Strings.create(proxyUrl)))));
			adapter.invokeFuture(mayUse, meta, base.assoc(apiKey, Strings.create("s/MY_TOKEN"))).get(10, TimeUnit.SECONDS);
			assertEquals("caller-token", keySeen.get());

			// ...and nowhere else.
			keySeen.set(null);
			Throwable cappedElsewhere = assertFailedFuture(
				adapter.invokeFuture(mayUse, meta,
					base.dissoc(Strings.create("url")).assoc(apiKey, Strings.create("s/MY_TOKEN"))),
				covia.exception.AuthException.class);
			assertTrue(cappedElsewhere.getMessage().contains(covia.api.Abilities.SECRET_USE.toString()),
				cappedElsewhere.getMessage());
			assertNull(keySeen.get());

			// The caller itself, acting under a narrowed scope, is bound the same way.
			Throwable narrowed = assertFailedFuture(
				adapter.invokeFuture(caller.withCaps(Vectors.of(invokeAny)), meta,
					base.assoc(apiKey, Strings.create("s/MY_TOKEN"))),
				covia.exception.AuthException.class);
			assertTrue(narrowed.getMessage().contains(covia.api.Abilities.SECRET_USE.toString()), narrowed.getMessage());
			assertNull(keySeen.get());

			// No apiKey: the operation's default is the caller's own ANTHROPIC_API_KEY,
			// which the caller has not stored. Nothing falls back to anyone else's.
			keySeen.set(null);
			assertFailedFutureMentioning(adapter.invokeFuture(caller, meta, base),
				"s/ANTHROPIC_API_KEY");
			assertNull(keySeen.get());

			// The venue's key by reference, with no grant: refused.
			Throwable refused = assertFailedFuture(
				adapter.invokeFuture(caller, meta, base.assoc(apiKey, venueKey)),
				covia.exception.AuthException.class);
			assertTrue(refused.getMessage().contains("secret/use"), refused.getMessage());
			assertNull(keySeen.get());

			// Granted for the proxy, it is sent there...
			var grant = convex.auth.ucan.UCAN.create(engine.getKeyPair(), convex.auth.ucan.UCAN.fromDIDKey(callerDID),
				System.currentTimeMillis() / 1000 + 3600,
				Vectors.of(convex.auth.ucan.Capability.create(venueKey, covia.api.Abilities.SECRET_USE,
					Maps.of(Strings.create("url"), Strings.create(proxyUrl)))),
				Vectors.empty());
			RequestContext granted = caller.withProofs(Vectors.of(grant.toMap()));
			adapter.invokeFuture(granted, meta, base.assoc(apiKey, venueKey)).get(10, TimeUnit.SECONDS);
			assertEquals("venue-key", keySeen.get());

			// ...and nowhere else, the provider's own endpoint included.
			keySeen.set(null);
			Throwable elsewhere = assertFailedFuture(
				adapter.invokeFuture(granted, meta,
					base.dissoc(Strings.create("url")).assoc(apiKey, venueKey)),
				covia.exception.AuthException.class);
			assertTrue(elsewhere.getMessage().contains("secret/use"), elsewhere.getMessage());
			assertNull(keySeen.get());

			// With no url and the caller's own ANTHROPIC_API_KEY stored, the
			// operation's default names that key, bound for the provider's own endpoint.
			engine.getVenueState().users().ensure(callerDID).secrets().store("ANTHROPIC_API_KEY", "caller-key", encKey);
			LangChainAdapter.ApiKey own = adapter.resolveApiKey(meta, Maps.empty(), caller,
				LangChainAdapter.provider("anthropic").baseUrl);
			assertEquals("caller-key", own.value());
			assertFalse(own.operators(), "the caller's own key is the caller's");
			// The key the operation names is a use too: a capped agent needs a grant for it.
			assertThrows(covia.exception.AuthException.class, () -> adapter.resolveApiKey(meta, Maps.empty(), readOnly,
				LangChainAdapter.provider("anthropic").baseUrl));
			// The venue's key, used under a grant, is still the operator's.
			LangChainAdapter.ApiKey venues = adapter.resolveApiKey(meta, Maps.of(apiKey, venueKey), granted, proxyUrl);
			assertEquals("venue-key", venues.value());
			assertTrue(venues.operators(), "the venue's key is the operator's");
			assertFalse(venues.toString().contains("venue-key"), "never the value");
		} finally {
			engine.close();
			proxy.stop(0);
		}
	}

	/** A model answers in the order of the schema it is sent, which {@code required} gives. */
	@Test
	public void schemaPropertiesFollowTheRequiredList() {
		List<String> order = List.of("reasoning", "evidence", "score", "verdict", "notes", "confidence");
		AMap<AString, ACell> properties = Maps.empty();
		AVector<ACell> required = Vectors.empty();
		for (String name : order) {
			properties = properties.assoc(Strings.create(name), Maps.of("type", "string"));
			required = required.conj(Strings.create(name));
		}
		properties = properties.assoc(Strings.create("extra"), Maps.of("type", "string"));
		AMap<AString, ACell> inner = Maps.of("type", "object", "properties", properties, "required", required);
		var schema = LangChainAdapter.toJsonObjectSchema(Maps.of("type", "object", "properties", Maps.of("answer", inner)));
		var answer = (dev.langchain4j.model.chat.request.json.JsonObjectSchema) schema.properties().get("answer");
		List<String> sent = List.copyOf(answer.properties().keySet());
		assertEquals(order, sent.subList(0, order.size()));
		assertEquals("extra", sent.get(order.size()), "one not required comes after them");
		assertEquals(order, answer.required());
	}

	/** The DEBUG log follows a call without holding what was said in it (#863). */
	@Test
	public void theLogShowsAMessagesShapeOnly() {
		ToolExecutionRequest call = ToolExecutionRequest.builder().id("1").name("crm_lookup").arguments("{\"who\":\"PRIVATE\"}").build();
		assertEquals("system, 7 chars", LangChainAdapter.loggable(SystemMessage.from("PRIVATE")));
		assertEquals("user, 7 chars, 1 other parts", LangChainAdapter.loggable(
			UserMessage.from(TextContent.from("PRIVATE"), ImageContent.from("https://example.com/PRIVATE"))));
		assertEquals("assistant, 7 chars, tools=[crm_lookup]", LangChainAdapter.loggable(
			AiMessage.builder().text("PRIVATE").thinking("PRIVATE").toolExecutionRequests(List.of(call)).build()));
		assertEquals("assistant, 0 chars, tools=none", LangChainAdapter.loggable(AiMessage.builder().build()));
		assertEquals("result of tool crm_lookup", LangChainAdapter.loggable(ToolExecutionResultMessage.from(call, "PRIVATE")));
	}
}
