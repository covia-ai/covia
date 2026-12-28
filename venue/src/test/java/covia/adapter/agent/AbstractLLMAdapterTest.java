package covia.adapter.agent;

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
import covia.exception.InvalidInputException;

/**
 * Tests for AbstractLLMAdapter — the shared base for LLM-backed agent adapters.
 * Covers the static utility contracts that both LLMAgentAdapter and
 * GoalTreeAdapter depend on.
 */
public class AbstractLLMAdapterTest {

	// ========== hasToolCalls ==========

	@Test
	public void testHasToolCallsTrue() {
		ACell result = Maps.of(
			"role", Strings.create("assistant"),
			"toolCalls", Vectors.of(Maps.of(
				"id", Strings.create("call_1"),
				"name", Strings.create("test"),
				"arguments", Strings.create("{}"))));
		assertTrue(AbstractLLMAdapter.hasToolCalls(result));
	}

	@Test
	public void testHasToolCallsFalseNoField() {
		ACell result = Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("Hello"));
		assertFalse(AbstractLLMAdapter.hasToolCalls(result));
	}

	@Test
	public void testHasToolCallsFalseEmptyVector() {
		ACell result = Maps.of(
			"role", Strings.create("assistant"),
			"toolCalls", Vectors.empty());
		assertFalse(AbstractLLMAdapter.hasToolCalls(result));
	}

	@Test
	public void testHasToolCallsFalseNull() {
		assertFalse(AbstractLLMAdapter.hasToolCalls(null));
	}

	// ========== getToolCalls ==========

	@Test
	public void testGetToolCallsPresent() {
		ACell tc = Maps.of("id", Strings.create("call_1"));
		ACell result = Maps.of("toolCalls", Vectors.of(tc));
		AVector<ACell> calls = AbstractLLMAdapter.getToolCalls(result);
		assertEquals(1, calls.count());
	}

	@Test
	public void testGetToolCallsAbsent() {
		ACell result = Maps.of("content", Strings.create("text"));
		AVector<ACell> calls = AbstractLLMAdapter.getToolCalls(result);
		assertEquals(0, calls.count());
	}

	@Test
	public void testGetToolCallsNull() {
		AVector<ACell> calls = AbstractLLMAdapter.getToolCalls(null);
		assertEquals(0, calls.count());
	}

	@Test
	public void testLengthLimitedFinishReason() {
		assertTrue(AbstractLLMAdapter.isLengthLimited(Maps.of("finishReason", "length")));
		assertTrue(AbstractLLMAdapter.isLengthLimited(Maps.of("finishReason", "LENGTH")));
		assertFalse(AbstractLLMAdapter.isLengthLimited(Maps.of("finishReason", "stop")));
		assertFalse(AbstractLLMAdapter.isLengthLimited(Maps.empty()));

		AMap<AString, ACell> retry = AbstractLLMAdapter.truncationRetryTurn();
		assertEquals(AbstractLLMAdapter.ROLE_SYSTEM, retry.get(AbstractLLMAdapter.K_ROLE));
		assertTrue(RT.getIn(retry, "content").toString().contains("output token limit"));
		assertNull(RT.getIn(retry, "toolCalls"));
	}

	@Test
	public void testStepAssistantNormalisesExplicitToolCallId() {
		AMap<AString, ACell> assistant = AbstractLLMAdapter.stepAssistant(Maps.of(
			"toolCalls", Vectors.of(Maps.of("id", "caller:id/1", "name", "test"))));
		AString id = RT.ensureString(RT.getIn(assistant, "toolCalls", 0, "id"));
		assertTrue(ToolCallIds.valid(id), id.toString());
		assertEquals(Maps.empty(), RT.getIn(assistant, "toolCalls", 0, "arguments"));
	}

	// ========== parseToolArguments — the LLM wire boundary (#89) ==========

	@Test
	public void testParseToolArgumentsAbsent() {
		// Absent arguments = a no-arg tool call: empty map.
		ACell result = AbstractLLMAdapter.parseToolArguments(null);
		assertTrue(result instanceof AMap);
		assertEquals(0, ((AMap<?, ?>) result).count());
		assertEquals(result, AbstractLLMAdapter.parseToolArguments(Strings.create("  ")));
	}

	@Test
	public void testParseToolArgumentsStructuredPassThrough() {
		// Providers that deliver arguments already structured (e.g. Anthropic
		// input objects) pass through untouched — no re-parse.
		AMap<AString, ACell> map = Maps.of(Strings.create("key"), Strings.create("value"));
		assertSame(map, AbstractLLMAdapter.parseToolArguments(map));
	}

	@Test
	public void testParseToolArgumentsRefusesWhatIsNotAnObject() {
		for (ACell value : new ACell[] {Vectors.of(Strings.create("a")), CVMLong.ONE,
				Strings.create("[1]"), Strings.create("7"), Strings.create("\"text\""),
				Strings.create("{\"a\":1} {\"b\":2}")}) {
			assertThrows(InvalidInputException.class,
				() -> AbstractLLMAdapter.parseToolArguments(value), String.valueOf(value));
		}
	}

	@Test
	public void testParseToolArgumentsJsonString() {
		// OpenAI-style and legacy wire format: arguments as JSON text.
		ACell result = AbstractLLMAdapter.parseToolArguments(Strings.create("{\"key\":\"value\"}"));
		assertTrue(result instanceof AMap);
		assertEquals("value", RT.ensureString(RT.getIn(result, "key")).toString());
	}

	@Test
	public void testParseToolArgumentsDoubleEncoded() {
		// LLM generosity: a double-stringified object gets one more pass —
		// the failure shape from the Bob/Charlie repro in #89.
		ACell result = AbstractLLMAdapter.parseToolArguments(
			Strings.create("\"{\\\"agentId\\\":\\\"Charlie\\\"}\""));
		assertTrue(result instanceof AMap, "double-encoded JSON must resolve to the object");
		assertEquals("Charlie", RT.ensureString(RT.getIn(result, "agentId")).toString());
	}

	@Test
	public void testParseToolArgumentsGarbageThrows() {
		// Outright garbage is a visible error the LLM can correct — never a
		// silent Maps.empty() substitution or a pass-through.
		assertThrows(InvalidInputException.class,
			() -> AbstractLLMAdapter.parseToolArguments(Strings.create("not json")));
		assertThrows(InvalidInputException.class,
			() -> AbstractLLMAdapter.parseToolArguments(Strings.create("{broken")));
	}

	@Test
	public void testParseToolArgumentsRefusesAKeyGivenTwice() {
		for (String json : new String[] {
				"{\"a\":1,\"b\":2,\"a\":3}", "{\"x\":[{\"a\":1,\"\\u0061\":1}]}",
				"\"{\\\"a\\\":1,\\\"a\\\":2}\""}) {
			String message = assertThrows(InvalidInputException.class,
				() -> AbstractLLMAdapter.parseToolArguments(Strings.create(json)), json).getMessage();
			assertTrue(message.contains("\"a\""), message);
		}
		// The same key in different objects is ordinary
		AbstractLLMAdapter.parseToolArguments(Strings.create("{\"a\":{\"a\":[{\"a\":1},{\"a\":2}]},\"b\":\"{a a}\"}"));
	}

	// ========== toolResultMessage ==========

	@Test
	public void testToolResultMessageString() {
		AMap<AString, ACell> msg = AbstractLLMAdapter.toolResultMessage(
			Strings.create("call_1"), "test_echo", Strings.create("hello"));

		assertEquals("tool", RT.ensureString(msg.get(AbstractLLMAdapter.K_ROLE)).toString());
		assertEquals("call_1", RT.ensureString(msg.get(AbstractLLMAdapter.K_ID)).toString());
		assertEquals("test_echo", RT.ensureString(msg.get(AbstractLLMAdapter.K_NAME)).toString());
		assertEquals("hello", RT.ensureString(msg.get(AbstractLLMAdapter.K_CONTENT)).toString());
		// String result goes into content, not structuredContent
		assertNull(msg.get(AbstractLLMAdapter.K_STRUCTURED_CONTENT));
	}

	@Test
	public void testToolResultMessageMap() {
		AMap<AString, ACell> data = Maps.of(
			Strings.create("status"), Strings.create("ok"),
			Strings.create("nested"), Maps.of(
				Strings.create("items"), Vectors.of(
					Maps.of(Strings.create("risk"), Strings.create("high")))));
		AMap<AString, ACell> msg = AbstractLLMAdapter.toolResultMessage(
			Strings.create("call_2"), "covia_read", data);

		assertEquals("tool", RT.ensureString(msg.get(AbstractLLMAdapter.K_ROLE)).toString());
		assertSame(data, msg.get(AbstractLLMAdapter.K_STRUCTURED_CONTENT),
			"the canonical agent turn must retain the exact operation result");
		assertNull(msg.get(AbstractLLMAdapter.K_CONTENT));
	}

	@Test
	public void testToolResultMessageVector() {
		AVector<ACell> data = Vectors.of(
			Maps.of(Strings.create("source"), Maps.of(
				Strings.create("name"), Strings.create("kyc"))),
			Maps.of(Strings.create("source"), Maps.of(
				Strings.create("name"), Strings.create("sanctions"))));
		AMap<AString, ACell> msg = AbstractLLMAdapter.toolResultMessage(
			Strings.create("call_3"), "covia_list", data);

		assertSame(data, msg.get(AbstractLLMAdapter.K_STRUCTURED_CONTENT),
			"the canonical agent turn must retain the exact operation result");
		assertNull(msg.get(AbstractLLMAdapter.K_CONTENT));
	}

	// ========== copyIfPresent ==========

	@Test
	public void testCopyIfPresentCopiesExisting() {
		AMap<AString, ACell> source = Maps.of(
			Strings.create("model"), Strings.create("gpt-4o"),
			Strings.create("url"), Strings.create("https://api.example.com"));
		AMap<AString, ACell> target = Maps.of(
			Strings.create("messages"), Strings.create("[]"));

		AMap<AString, ACell> result = AbstractLLMAdapter.copyIfPresent(
			source, target,
			Strings.create("model"), Strings.create("url"), Strings.create("apiKey"));

		assertEquals("gpt-4o", RT.ensureString(result.get(Strings.create("model"))).toString());
		assertEquals("https://api.example.com", RT.ensureString(result.get(Strings.create("url"))).toString());
		// apiKey not in source, should not be in result
		assertNull(result.get(Strings.create("apiKey")));
		// Original target field preserved
		assertNotNull(result.get(Strings.create("messages")));
	}

	@Test
	public void testCopyIfPresentNullSource() {
		AMap<AString, ACell> target = Maps.of(
			Strings.create("key"), Strings.create("val"));
		AMap<AString, ACell> result = AbstractLLMAdapter.copyIfPresent(
			null, target, Strings.create("model"));
		assertSame(target, result); // Should return target unchanged
	}

	@Test
	public void testCopyIfPresentNoMatch() {
		AMap<AString, ACell> source = Maps.of(
			Strings.create("other"), Strings.create("value"));
		AMap<AString, ACell> target = Maps.empty();

		AMap<AString, ACell> result = AbstractLLMAdapter.copyIfPresent(
			source, target, Strings.create("model"));
		assertEquals(0, result.count());
	}

	@Test
	public void testBuildL3InputCarriesCallerTuning() {
		AMap<AString, ACell> config = Maps.of(
			"model", "claude-sonnet-5",
			"maxTokens", 2048,
			"temperature", 0,
			"topP", 1,
			"cache", false,
			"modelOptions", Maps.of("cacheTtl", "1h", "automaticCaching", true),
			"providerOptions", Maps.of(
				"thinking", Maps.of("type", "adaptive"),
				"output_config", Maps.of("effort", "low")));
		AMap<AString, ACell> input = AbstractLLMAdapter.buildL3Input(
			config, Vectors.of(Maps.of("role", "user", "content", "hello")), Vectors.empty());
		assertEquals(2048L, RT.ensureLong(RT.getIn(input, "maxTokens")).longValue());
		assertEquals(0L, RT.ensureLong(RT.getIn(input, "temperature")).longValue());
		assertEquals(1L, RT.ensureLong(RT.getIn(input, "topP")).longValue());
		assertEquals(CVMBool.FALSE, RT.getIn(input, "cache"));
		assertEquals(config.get(AbstractLLMAdapter.K_MODEL_OPTIONS), input.get(AbstractLLMAdapter.K_MODEL_OPTIONS));
		assertEquals(Strings.create("adaptive"),
			RT.getIn(input, "providerOptions", "thinking", "type"));
		assertEquals(Strings.create("low"),
			RT.getIn(input, "providerOptions", "output_config", "effort"));
	}
}
