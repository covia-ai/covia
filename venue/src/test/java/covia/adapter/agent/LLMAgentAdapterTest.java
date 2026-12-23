package covia.adapter.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;


import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.TestAdapter;
import covia.adapter.agent.LLMAgentAdapter;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.venue.Agent;
import covia.venue.AgentWatch;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestAgents;
import covia.venue.TestEngine;
import covia.venue.User;

/**
 * Tests for the LLMAgentAdapter transition function.
 *
 * <p>Uses {@code test:llm} as the level 3 operation, which echoes the last
 * user message as the response — no real LLM needed.</p>
 *
 * <p>Uses the shared {@link TestEngine#ENGINE} with per-test ALICE_DID for
 * isolation.</p>
 */
public class LLMAgentAdapterTest {

	private final Engine engine = TestEngine.ENGINE;

	/** Runs a step directly, as its agent's owner: a step runs only for an agent that exists. */
	private ACell step(LLMAgentAdapter a, RequestContext ctx, ACell input) {
		ensureAgent(engine, ctx, input);
		return a.processChat(ctx, input);
	}

	/** The agent the step's input names, created under its input config when absent. */
	static void ensureAgent(Engine engine, RequestContext ctx, ACell input) {
		AString agentId = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));
		if (agentId == null || ctx.getUserDID() == null) return;
		TestAgents.ensure(engine.getVenueState().users().ensure(ctx.getUserDID()),
			agentId, RT.ensureMap(RT.getIn(input, Agent.KEY_CONFIG)), null);
	}
	// ALICE_DID is per-test (not static) so each test sees a fresh user
	// namespace within the shared engine.
	private AString ALICE_DID;

	/** Record config pointing at test:llm for level 3 — passed to transitions
	 *  via KEY_CONFIG, the single config slot (#144). State carries no config. */
	private static final ACell TEST_CONFIG = Maps.of("llmOperation", "v/test/ops/llm");

	@BeforeEach
	public void setup(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
	}

	// ========== L3 LLM timeout ==========

	/**
	 * A model call that never answers (test:never) fails its cycle once
	 * {@code llmTimeoutMs} runs out, rather than stall the run loop, and the
	 * timeout counts as a failure of the work, not an unusable model: the
	 * chat fails and the agent sleeps, not suspended. Waits out the real 1 s
	 * limit, the smallest the agent accepts.
	 */
	@IntegrationTest
	@Test
	public void testLlmTimeoutFailsTheWorkNotTheAgent() throws Exception {
		RequestContext owner = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "llm-timeout-agent",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/never",
				"llmTimeoutMs", 1000)),
			owner).awaitResult(5000);

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("llm-timeout-agent");
		try (AgentWatch watch = AgentWatch.open(engine, ALICE_DID, "llm-timeout-agent")) {
			Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, "llm-timeout-agent", Fields.MESSAGE, "hang forever"), owner);
			assertThrows(covia.exception.JobFailedException.class, () -> chat.awaitResult(10_000));
			assertTrue(chat.getErrorMessage().contains(AbstractLLMAdapter.LLM_TIMEOUT_PREFIX),
				"expected a timeout failure, got: " + chat.getErrorMessage());
			assertEquals(covia.adapter.LangChainAdapter.NO_RESPONSE, chat.getErrorCode(), "the provider may have run it");
			watch.awaitRest(1);
		}
		assertEquals(Agent.SLEEPING, agent.getStatus(), "a timeout does not suspend the agent");
		assertNull(agent.getError(), "a timeout is not a fault in the agent");
	}

	@Test
	public void testResolveLlmTimeoutMs() {
		assertEquals(AbstractLLMAdapter.DEFAULT_LLM_TIMEOUT_MS,
			AbstractLLMAdapter.resolveLlmTimeoutMs(null));
		// Below the 1s minimum → default
		assertEquals(AbstractLLMAdapter.DEFAULT_LLM_TIMEOUT_MS,
			AbstractLLMAdapter.resolveLlmTimeoutMs(Maps.of("llmTimeoutMs", 10)));
		assertEquals(5000L,
			AbstractLLMAdapter.resolveLlmTimeoutMs(Maps.of("llmTimeoutMs", 5000)));
	}

	// ========== Direct invocation with test:llm ==========

	@Test
	public void testFirstRunWithConfig() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		assertNotNull(adapter);

		ACell input = Maps.of(
			Fields.AGENT_ID, "first-run-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "Hello world"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		ACell newState = RT.getIn(output, Agent.KEY_STATE);
		assertNotNull(newState, "Output should contain state");

		// test:llm echoes last user message
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response, "Output should contain response");
		assertEquals("Hello world", response.toString());

		// Response verified above — session.history is now the sole
		// conversation record (extractTranscript removed).
	}

	@Test
	public void testLengthLimitedResponseRetriesWithoutUsingPartialOutput() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "length-retry-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/llm",
				"model", "length-then-answer-test"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "answer fully")));

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertEquals("complete after truncation retry", RT.getIn(output, Fields.RESPONSE).toString());
		AVector<ACell> turns = RT.ensureVector(RT.getIn(output, Fields.TURNS));
		assertNotNull(turns);
		assertEquals(1, turns.count(), "only the retry diagnostic precedes the final answer");
		assertEquals("system", RT.getIn(turns.get(0), "role").toString());
		assertNull(RT.getIn(turns.get(0), "toolCalls"), "partial tool calls must not execute or persist");
		assertEquals(2, RT.ensureVector(RT.getIn(output, Fields.CYCLE, Fields.INFERENCES)).count());
	}

	@Test
	public void testRepeatedLengthLimitedResponseFailsClearly() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "length-failure-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/llm",
				"model", "always-length-test"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "answer fully")));

		covia.exception.JobFailedException failure = assertThrows(
			covia.exception.JobFailedException.class,
			() -> step(adapter,RequestContext.of(ALICE_DID), input));
		assertTrue(failure.getMessage().contains(AbstractLLMAdapter.TRUNCATION_FAILURE_MESSAGE),
			failure.getMessage());
	}

	@Test
	public void testContextTooLargeTellsTheAgentWhatToDo() {
		// A level-3 operation's context-size refusal is recognised by its
		// reason, and the agent is told how to shrink its context.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "context-too-large-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/llm",
				"model", "context-too-large-test"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "too much")));

		covia.exception.JobFailedException failure = assertThrows(
			covia.exception.JobFailedException.class,
			() -> step(adapter, RequestContext.of(ALICE_DID), input));
		String advice = AbstractLLMAdapter.CONTEXT_TOO_LARGE_ADVICE;
		String expected = java.util.regex.Pattern.quote(advice)
			.replace("%s", "\\E.+\\Q").replace("%d", "\\E\\d+\\Q");
		assertTrue(failure.getMessage().matches(expected), failure.getMessage());
		assertTrue(failure.getMessage().contains("v/test/ops/llm"), failure.getMessage());
	}

	@Test
	public void testLevel3FailureFailsTransition() {
		// Regression: a level-3 op that completes with a failure VALUE
		// ({status: FAILED} from Status.failure — here an unresolvable API
		// key) must fail the transition with the provider's message, NOT be
		// mistaken for an empty assistant message and silently produce
		// response:"". Without the guard in AbstractLLMAdapter.invokeLevel3
		// the missing-key failure was swallowed into an empty response.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		// apiKey points at a secret that does not exist → resolves to null →
		// the langchain op returns Status.failure rather than calling out.
		ACell config = Maps.of(
			"llmOperation", "v/ops/langchain/anthropic",
			"apiKey", "s/NONEXISTENT_TEST_KEY");
		ACell input = Maps.of(
			Fields.AGENT_ID, "no-key-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "Hello"))
		);

		covia.exception.JobFailedException ex = assertThrows(
			covia.exception.JobFailedException.class,
			() -> step(adapter,RequestContext.of(ALICE_DID), input));
		assertFalse(ex.getMessage() == null || ex.getMessage().isBlank());
	}

	@Test
	public void testMultiTurnConversation() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		// First turn
		ACell input1 = Maps.of(
			Fields.AGENT_ID, "multi-turn-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "first message"))
		);
		ACell output1 = step(adapter,RequestContext.of(ALICE_DID), input1);
		ACell state1 = RT.getIn(output1, Agent.KEY_STATE);

		// Second turn — pass state from first turn; config rides on the input
		// every turn (the framework always passes record.config, #144)
		ACell input2 = Maps.of(
			Fields.AGENT_ID, "multi-turn-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Agent.KEY_STATE, state1,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "second message"))
		);
		ACell output2 = step(adapter,RequestContext.of(ALICE_DID), input2);
		ACell state2 = RT.getIn(output2, Agent.KEY_STATE);

		AString response = RT.ensureString(RT.getIn(output2, Fields.RESPONSE));
		assertEquals("second message", response.toString());
	}

	@Test
	public void testMultiTurnDoesNotAccumulateEphemeralContext() {
		// Verify that three successive processChat turns complete cleanly
		// and each echoes the correct user message (test:llm echoes last
		// user message). Session.history is now the sole conversation
		// record — no transcript assertions needed.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell state = Maps.empty();
		for (int i = 1; i <= 3; i++) {
			ACell input = Maps.of(
				Fields.AGENT_ID, "no-bloat-agent",
				Agent.KEY_CONFIG, TEST_CONFIG,
				Agent.KEY_STATE, state,
				Fields.MESSAGES, Vectors.of(Maps.of("content", "turn " + i))
			);
			ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
			state = RT.getIn(output, Agent.KEY_STATE);

			AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
			assertNotNull(response, "Each turn should produce a response");
			assertEquals("turn " + i, response.toString());
		}
	}

	@Test
	public void testSystemPromptUpdatesAcrossTurnsAreNotFrozen() {
		// System prompt freeze bug (fixed). After
		// turn 1 the agent's stored state must NOT contain a system
		// message. The next turn rebuilds the system message fresh from
		// current config, so updates apply immediately.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		// First turn
		ACell input1 = Maps.of(
			Fields.AGENT_ID, "fresh-prompt-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hi"))
		);
		ACell output1 = step(adapter,RequestContext.of(ALICE_DID), input1);
		ACell state1 = RT.getIn(output1, Agent.KEY_STATE);

		// Verify processChat completed and produced a response
		AString response = RT.ensureString(RT.getIn(output1, Fields.RESPONSE));
		assertNotNull(response, "First turn should produce a response");
		assertEquals("hi", response.toString());

		// State carries no config (#144) and no frozen system message —
		// the next turn rebuilds the system prompt fresh from record.config.
		assertNull(RT.getIn(state1, Agent.KEY_CONFIG),
			"state must not carry config");
	}

	@Test
	public void testMultipleInboxMessages() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell input = Maps.of(
			Fields.AGENT_ID, "batch-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(
				Maps.of("content", "message one"),
				Maps.of("content", "message two"),
				Maps.of("content", "message three")
			)
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);

		// test:llm echoes last user message
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertEquals("message three", response.toString());
	}

	@Test
	public void testCustomSystemPrompt() {
		// processChat should accept and apply a custom systemPrompt without
		// error. The system message itself is rebuilt fresh per turn and
		// not persisted to the transcript — see ContextAssemblerTest
		// .testSystemPromptIncludesLatticeReference for the assertion that
		// the prompt actually reaches the LLM context.
		ACell initialConfig = Maps.of(
			"llmOperation", "v/test/ops/llm", "systemPrompt", "You are a pirate");

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "pirate-agent",
			Agent.KEY_CONFIG, initialConfig,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "ahoy"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		// Custom system prompt applied — verify response is still produced
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response, "Should produce a response with custom system prompt");
		assertEquals("ahoy", response.toString());
	}

	// ========== Integration: full agent pipeline ==========

	@Test
	public void testEndToEndWithAgentTrigger() {
		createTestAgent("e2e-agent");

		// Deliver directly to avoid auto-wake race
		User e2eUser = engine.getVenueState().users().user(ALICE_DID);
		Agent e2eAgent = e2eUser.agent("e2e-agent");
		Blob e2eSid = Blob.fromHex("e2e10001e2e10001e2e10001e2e10001");
		e2eAgent.sessions().create(e2eSid, ALICE_DID, null);
		e2eAgent.session(e2eSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("Hello from e2e")));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "e2e-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, e2eAgent, 1);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("e2e-agent");
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertFalse(agent.sessions().hasPending());
		assertEquals(1, agent.getTimeline().count());

		ACell timelineEntry = agent.getTimeline().get(0);
		// Timeline `result` is the bare lean response (Sub-stage 2.4) — the
		// framework no longer wraps it in {response: ...}.
		AString response = RT.ensureString(RT.getIn(timelineEntry, Fields.RESULT));
		assertNotNull(response, "Timeline result should contain response");
		assertEquals("Hello from e2e", response.toString());
	}

	@Test
	public void testEndToEndMultiTrigger() {
		createTestAgent("multi-run-agent");
		User multiUser = engine.getVenueState().users().user(ALICE_DID);
		Agent multiAgent = multiUser.agent("multi-run-agent");
		Blob multiSid = Blob.fromHex("11110001111100011111000111110001");
		multiAgent.sessions().create(multiSid, ALICE_DID, null);
		AString multiSidHex = Strings.create(multiSid.toHexString());

		// First run — deliver directly to avoid auto-wake race
		multiAgent.session(multiSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("Turn 1")));

		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "multi-run-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, multiAgent, 1);

		// Second run
		multiAgent.session(multiSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("Turn 2")));

		// Not forced: the first run, still exiting, may take this message itself
		// (AgentWorkspaceTest), and a forced trigger would ask for a cycle more.
		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "multi-run-agent", Fields.FORCE, CVMBool.FALSE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, multiAgent, 2);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("multi-run-agent");

		assertEquals(2, agent.getTimeline().count());
	}

	@Test
	public void testEchoStillWorks() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "echo-regression",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver directly to avoid auto-wake
		User echoUser = engine.getVenueState().users().user(ALICE_DID);
		Agent echoRegAgent = echoUser.agent("echo-regression");
		Blob echoRegSid = Blob.fromHex("22220001222200012222000122220001");
		echoRegAgent.sessions().create(echoRegSid, ALICE_DID, null);
		echoRegAgent.session(echoRegSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("hello")));

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "echo-regression"),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));
	}

	// ========== Config ==========

	/** Config has a single home (#144): agent:create rejects state.config loudly. */
	@Test
	public void testCreateRejectsStateConfig() {
		ACell initialState = Maps.of(
			"config", Maps.of("llmOperation", "v/test/ops/llm", "systemPrompt", "Custom prompt")
		);
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "config-agent", Agent.KEY_STATE, initialState),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("agent:create must reject state.config");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("state.config"),
				job.getErrorMessage());
		}
	}

	@Test
	public void testDefaultConfigFallbacks() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "minimal-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		// Verify processChat completes and produces a response
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response, "Should produce a response with default config");
		assertEquals("test", response.toString());
	}

	// ========== Tool call loop ==========

	@Test
	public void testToolCallLoop() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tool-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/toolllm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver directly to avoid auto-wake
		User toolUser = engine.getVenueState().users().user(ALICE_DID);
		Agent toolAgent = toolUser.agent("tool-agent");
		Blob toolSid = Blob.fromHex("33330001333300013333000133330001");
		toolAgent.sessions().create(toolSid, ALICE_DID, null);
		toolAgent.session(toolSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("use a tool")));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "tool-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, toolAgent, 1);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("tool-agent");

		AVector<ACell> timeline = agent.getTimeline();
		assertEquals(1, timeline.count());
		AString response = RT.ensureString(RT.getIn(timeline.get(0), Fields.RESULT));
		assertNotNull(response);
		assertTrue(response.toString().contains("Tool returned:"));
	}

	@Test
	public void testMalformedToolArgumentsProduceVisibleError() {
		// #89 acceptance: an LLM emitting broken tool arguments gets a
		// structured tool error it can react to on the next turn — the tool is
		// NEVER silently invoked with an empty map. test:badargsllm emits
		// garbage arguments, then echoes the tool result it receives.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "bad-args-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat"),
				Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/badargsllm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("bad-args-agent");
		Blob sid = Blob.fromHex("44440001444400014444000144440001");
		agent.sessions().create(sid, ALICE_DID, null);
		agent.session(sid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("go")));

		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "bad-args-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		AString response = RT.ensureString(
			RT.getIn(user.agent("bad-args-agent").getTimeline().get(0), Fields.RESULT));
		assertNotNull(response);
		assertTrue(response.toString().contains("Error:"),
			"the LLM must see a visible tool error for its malformed arguments, got: " + response);
		assertTrue(response.toString().contains("not valid JSON"),
			"the error must say WHY the arguments were rejected, got: " + response);
	}

	@Test
	public void testToolCallLoopDirect() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell input = Maps.of(
			Fields.AGENT_ID, "direct-tool-agent",
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/toolllm"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "do something"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response);
		assertTrue(response.toString().contains("Tool returned:"));

		AVector<ACell> turns = RT.ensureVector(
			RT.getIn(output, Fields.TURNS));
		assertNotNull(turns, "tool exchanges must be emitted for session audit");
		assertEquals(2, turns.count(),
			"terminal assistant stays in response; only tool-call + result are emitted");
		assertEquals("assistant", RT.getIn(turns.get(0), "role").toString());
		assertNotNull(RT.getIn(turns.get(0), "toolCalls"));
		assertEquals("tool", RT.getIn(turns.get(1), "role").toString());
	}

	@Test
	public void testProviderStatePersistsAndReachesNextInferenceWithinCycle() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell output = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "provider-state-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/toolllm",
				Fields.MODEL, "provider-state-test"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "continue signed state"))));

		assertEquals("Provider state retained", RT.getIn(output, Fields.RESPONSE).toString(),
			"the next inference must receive the opaque state with its assistant tool turn");
		AVector<ACell> conversation = GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(output, Fields.FRAMES, CVMLong.ZERO)));
		ACell signed = conversation.stream().filter(t -> RT.getIn(t, Fields.PROVIDER_STATE) != null)
			.findFirst().orElseThrow();
		assertNotNull(RT.getIn(signed, Fields.PROVIDER_STATE),
			"the session frame is the durable source of continuation state");
		assertNotNull(RT.getIn(signed, "toolCalls"));
		assertTrue(conversation.stream().anyMatch(t -> "tool".equals(String.valueOf(RT.getIn(t, "role")))));
	}

	@Test
	public void testCompactUsesSharedFrameRepresentation() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell output = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "flat-compact-agent",
			// Keep no exchange, so this one-exchange conversation compacts.
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/compactllm", "compactKeep", 0L,
				Fields.TOOLS, Vectors.of(Strings.create(HarnessTools.COMPACT))),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "compact this"))));

		assertTrue(RT.getIn(output, Fields.RESPONSE).toString().contains("Compact verified"));
		AVector<ACell> frames = RT.ensureVector(RT.getIn(output, Fields.FRAMES));
		AVector<ACell> conversation = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		assertEquals(3, conversation.count(), "compacted prefix + retained guidance + later assistant reply");
		assertTrue(GoalTreeContext.isSegment(conversation.get(0)));
		assertEquals("system", RT.getIn(conversation.get(1), "role").toString());
		assertEquals("assistant", RT.getIn(conversation.get(2), "role").toString());
	}

	@Test
	public void testNestedCoviaCollectionsReturnThroughToolLoop() throws Exception {
		// #334: direct covia reads were fast, but the same tiny nested values
		// stayed RUNNING indefinitely when returned as an agent tool result.
		// Exercise the real read/list operations and the complete two-call L3
		// loop with a deterministic provider. A wall-clock bound makes the
		// original failure mode an explicit regression, not a suite hang.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AVector<ACell> signals = Vectors.of(
			Maps.of("kind", "kyc", "score", 8L),
			Maps.of("kind", "sanctions", "score", 3L));
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/issue-334/signals",
			Fields.VALUE, signals), ctx).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/issue-334/sources",
			Fields.VALUE, Maps.of(
				"kyc", Maps.of("status", "clear", "provider", "acme"),
				"sanctions", Maps.of("status", "review", "provider", "globex"))),
			ctx).awaitResult(5000);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AMap<AString, ACell> config = Maps.of(
			"llmOperation", "v/test/ops/toolllm",
			"defaultTools", false,
			"tools", Vectors.of("v/ops/covia/read", "v/ops/covia/list"));

		for (String prompt : new String[] {"issue-334-read", "issue-334-list"}) {
			ACell output = java.util.concurrent.CompletableFuture.supplyAsync(() ->
				step(adapter,ctx, Maps.of(
					Fields.AGENT_ID, "issue-334-agent",
					Agent.KEY_CONFIG, config,
					Fields.MESSAGES, Vectors.of(Maps.of("content", prompt)))))
				.get(10, java.util.concurrent.TimeUnit.SECONDS);

			AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
			assertNotNull(response);
			assertTrue(response.toString().startsWith("Tool returned: {"),
				"the provider must be able to consume the nested tool result: "
					+ response);
			AVector<ACell> turns = RT.ensureVector(RT.getIn(output, Fields.TURNS));
			assertNotNull(turns);
			ACell durableToolTurn = turns.get(1);
			assertEquals("tool", RT.getIn(durableToolTurn, "role").toString());
			assertNotNull(RT.getIn(durableToolTurn, "structuredContent"),
				"the emitted session turn must retain the typed operation result");
			assertNull(RT.getIn(durableToolTurn, "content"),
				"provider text rendering must not leak back into the durable turn");
			if (prompt.endsWith("read")) {
				assertTrue(response.toString().contains("\"score\":8"),
					"covia/read must preserve the vector's nested maps: " + response);
			} else {
				assertTrue(response.toString().contains("\"values\""),
					"covia/list field projection must preserve its nested values map: " + response);
				assertTrue(response.toString().contains("\"review\""),
					"covia/list projected values must reach the provider intact: " + response);
			}
		}

		// Exercise the framework persistence path too: Fields.TURNS is appended
		// to frames[0].conversation under g/... and must remain typed there.
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "issue-334-persist-agent",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/toolllm",
				"defaultTools", false,
				"tools", Vectors.of("v/ops/covia/read"),
				"caps", "unrestricted")), ctx).awaitResult(5000);
		ACell chatResult = engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(
			Fields.AGENT_ID, "issue-334-persist-agent",
			Fields.MESSAGE, "issue-334-read"), ctx).awaitResult(10000);
		Blob sid = (Blob) RT.getIn(chatResult, Fields.SESSION_ID);
		assertNotNull(sid);
		Agent persistedAgent = engine.getVenueState().users().user(ALICE_DID)
			.agent("issue-334-persist-agent");
		AMap<AString, ACell> session = persistedAgent.session(sid).getRecord();
		AVector<ACell> frames = RT.ensureVector(RT.getIn(session, Fields.FRAMES));
		AVector<ACell> conversation = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		ACell persistedToolTurn = conversation.stream()
			.filter(t -> "tool".equals(String.valueOf(RT.getIn(t, "role")))).findFirst().orElseThrow();
		assertEquals("tool", RT.getIn(persistedToolTurn, "role").toString());
		assertEquals(signals,
			RT.getIn(persistedToolTurn, "structuredContent", Fields.VALUE));
		assertNull(RT.getIn(persistedToolTurn, "content"));
	}

	@Test
	public void testATurnMayEndWithoutAReply() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "no-reply-agent",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm",
				"model", "no-reply-test")), ctx).awaitResult(5000);
		ACell chatResult = engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(
			Fields.AGENT_ID, "no-reply-agent",
			Fields.MESSAGE, "So I was thinking we could"), ctx).awaitResult(10000);

		assertEquals("", RT.getIn(chatResult, Fields.RESPONSE).toString(), "a turn that said nothing, not a failure");
		Blob sid = (Blob) RT.getIn(chatResult, Fields.SESSION_ID);
		AMap<AString, ACell> session = engine.getVenueState().users().user(ALICE_DID)
			.agent("no-reply-agent").session(sid).getRecord();
		AVector<ACell> conversation = GoalTreeContext.activeConversation(
			RT.ensureMap(RT.ensureVector(RT.getIn(session, Fields.FRAMES)).get(0)));
		ACell last = conversation.get(conversation.count() - 1);
		assertEquals("assistant", RT.getIn(last, "role").toString(), "the turn is recorded, as the agent ending it");
		assertNull(RT.getIn(last, "content"));
		assertNull(RT.getIn(last, "toolCalls"));
	}

	// ========== Skills index (config.skills — SKILLS.md §4) ==========

	@Test
	public void testSkillsIndexInContext() {
		// Fixture skill in the caller's workspace
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/alpha",
				"value", Maps.of("description", "Alpha skill")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AMap<AString, ACell> config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"skillsets", Vectors.of(Strings.create("w/skills")));

		// Inspection uses the same builder chain as processChat — the index
		// must appear as a system message in the assembled L3 input.
		AMap<AString, ACell> l3 = adapter.inspectContext(
			new ContextInspectable.Inspection(config, null, null, null, null, null), RequestContext.of(ALICE_DID));
		AVector<ACell> messages = RT.ensureVector(RT.getIn(l3, Fields.MESSAGES));
		assertNotNull(messages);
		boolean found = false;
		for (long i = 0; i < messages.count(); i++) {
			AString c = RT.ensureString(RT.getIn(messages.get(i), "content"));
			if (c != null && c.toString().contains("[Skills]")
					&& c.toString().contains("- alpha — Alpha skill")) {
				found = true;
				break;
			}
		}
		assertTrue(found, "skills index should be injected as a system message");
	}

	@Test
	public void testACycleIsToldItsSession() {
		// The report-back handle: a sessioned cycle's tail names its
		// session id, so the agent can schedule agent:request {sessionId}
		// back into this conversation. A live cycle and an inspection of the
		// session's context both take it from the context they run under.
		RequestContext alice = RequestContext.of(ALICE_DID);
		for (String runtime : new String[] {"llmagent", "goaltree"}) {
			AString agentId = Strings.create("session-line-" + runtime);
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/" + runtime + "/chat", "llmOperation", "v/test/ops/llm")),
				alice).awaitResult(5000);
			TestAdapter.CAPTURED_LLM_INPUT.remove(agentId);
			ACell chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.MESSAGE, "hello"), alice).awaitResult(15000);
			String line = "Session: " + RT.getIn(chat, Fields.SESSION_ID);
			assertFalse(String.valueOf(RT.getIn(TestAdapter.CAPTURED_LLM_INPUT.get(agentId),
				Fields.MESSAGES, 0L, Fields.CONTENT)).contains(line),
				runtime + ": the session handle must not enter the shared head");

			assertTrue(String.valueOf(TestAdapter.CAPTURED_LLM_INPUT.get(agentId)).contains(line),
				runtime + ": a live cycle is told its session");
			ACell context = engine.jobs().invokeOperation("v/ops/agent/context",
				Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, RT.getIn(chat, Fields.SESSION_ID)), alice)
				.awaitResult(5000);
			assertTrue(String.valueOf(RT.getIn(context, Fields.MESSAGES)).contains(line),
				runtime + ": an inspection of the session shows it");
		}
	}

	@Test
	public void testInspectionMirrorsLoadedContextAndRuntimeTools() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/inspection-probe", "value", "probe-visible"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AMap<AString, ACell> load = Maps.of(
			"budget", CVMLong.create(500),
			"ts", CVMLong.create(1),
			"label", Strings.create("Probe"));
		AMap<AString, ACell> session = Maps.of(
			Fields.ID, Blob.fromHex("22bb22bb22bb22bb22bb22bb22bb22bb"),
			Fields.LOADS, Maps.of("w/inspection-probe", load),
			Fields.FRAMES, Vectors.of((ACell) Maps.of(
				Agent.KEY_CONVERSATION, Vectors.empty())));

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AMap<AString, ACell> l3 = adapter.inspectContext(new ContextInspectable.Inspection(
			Maps.of("llmOperation", "v/test/ops/llm",
				Fields.TOOLS, Vectors.of(Strings.create("context_load"), Strings.create("context_unload"))),
			null, session, null, null, null),
			RequestContext.of(ALICE_DID));

		String renderedMessages = convex.core.util.JSON.print(
			RT.getIn(l3, Fields.MESSAGES)).toString();
		assertTrue(renderedMessages.contains("probe-visible"), renderedMessages);
		// Loads render with their own headers; there is no separate inventory.
		assertFalse(renderedMessages.contains("[Context Map]"), renderedMessages);
		assertTrue(renderedMessages.contains("w/inspection-probe"), renderedMessages);

		AVector<ACell> tools = RT.ensureVector(RT.getIn(l3, Fields.TOOLS));
		java.util.Set<String> names = new java.util.HashSet<>();
		for (long i = 0; i < tools.count(); i++) {
			AString name = RT.ensureString(RT.getIn(tools.get(i), Fields.NAME));
			if (name != null) names.add(name.toString());
		}
		assertTrue(names.contains("context_load"), names.toString());
		assertTrue(names.contains("context_unload"), names.toString());

		AMap<AString, ACell> palette = RT.ensureMap(l3.get(Strings.intern("palette")));
		AVector<ACell> paletteEntries = RT.ensureVector(palette.get(Fields.TOOLS));
		assertEquals(2, paletteEntries.count(),
			"the two declared context tools, and no task tools for an agent that takes no tasks");
		for (long i = 0; i < paletteEntries.count(); i++) {
			assertEquals("harness", RT.getIn(paletteEntries.get(i), Fields.SOURCE).toString());
		}
		assertEquals(0, RT.ensureVector(palette.get(Strings.intern("unavailable"))).count());

		AVector<ACell> loadEntries = RT.ensureVector(l3.get(Fields.LOADS));
		assertEquals(1, loadEntries.count());
		assertEquals("w/inspection-probe", RT.getIn(loadEntries.get(0), Fields.REF).toString());
		assertEquals("load", RT.getIn(loadEntries.get(0), "kind").toString());
		assertEquals("resolved", RT.getIn(loadEntries.get(0), "status").toString());
		assertTrue(((CVMLong) RT.getIn(loadEntries.get(0), Fields.BYTES)).longValue() > 0);
		assertNull(l3.get(Strings.intern("prefixHashes")),
			"Convex vector equality is the cache identity; no parallel hash map is emitted");
	}

	@Test
	public void testInspectionReportsUnavailableConfiguredTools() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AMap<AString, ACell> report = adapter.inspectContext(new ContextInspectable.Inspection(
			Maps.of("llmOperation", "v/test/ops/llm",
				Fields.TOOLS, Vectors.of(Strings.create("v/ops/no/such/tool"))),
			null, null, null, null, null), RequestContext.of(ALICE_DID));
		AMap<AString, ACell> palette = RT.ensureMap(report.get(Strings.intern("palette")));
		AVector<ACell> unavailable = RT.ensureVector(palette.get(Strings.intern("unavailable")));
		assertEquals(1, unavailable.count());
		assertEquals("v/ops/no/such/tool", RT.getIn(unavailable.get(0), Fields.OPERATION).toString());
		assertNotNull(RT.getIn(unavailable.get(0), Fields.REASON));
	}

	@Test
	public void testMalformedConfigSkillsFailsTransition() {
		// A malformed config.skills is a configuration error — the transition
		// fails loudly rather than silently dropping the skills feature.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "bad-skills-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/llm",
				"skillsets", "w/skills"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hello")));

		RuntimeException e = assertThrows(RuntimeException.class,
			() -> step(adapter,RequestContext.of(ALICE_DID), input));
		assertTrue(e.getMessage().contains("config.skills"), e.getMessage());
	}

	// ========== skill_load (SKILLS.md §5) ==========

	/** Fixture: the 'alpha' skill (body + one tool) and the probe value its
	 *  tool reads. */
	private void writeAlphaSkill() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/alpha",
				"value", Maps.of(
					"description", "Alpha skill",
					"content", Maps.of("inline", TestAdapter.SKILL_LLM_BODY),
					"skill", Maps.of("tools", Vectors.of(Strings.create("v/ops/covia/read"))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/probe", "value", "probe-value"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
	}

	/** A runtime's root frame harness tools, as a cycle of an agent with this
	 *  config and these outer loads has them, every harness tool offered. */
	private FrameTools frameTools(String runtime, RequestContext ctx, AMap<AString, ACell> config,
			AMap<AString, ACell> outerLoads) {
		AbstractLLMAdapter adapter = (AbstractLLMAdapter) engine.getAdapter(runtime);
		ContextAssembler.Spec spec = new ContextAssembler.Spec(engine, ctx, ctx, config,
			null, null, 0, null, null, null, null, null, null, null, false, null, null, null, null, null);
		FrameTools tools = new FrameTools(adapter, spec,
			previewTasks(ctx, null), null, outerLoads, AbstractLLMAdapter.DEFAULT_TOOL_CALL_TIMEOUT_MS,
			new FrameStore.LocalFrameStore(Vectors.of((ACell) GoalTreeContext.createFrame(""))), 0);
		tools.offered = adapter.harnessToolNames();
		return tools;
	}

	private FrameTools frameTools(RequestContext ctx) {
		return frameTools("llmagent", ctx, Maps.empty(), null);
	}

	/** Tools of an agent whose skills are the skillset at {@code w/skills}. */
	private FrameTools skillFrameTools() {
		return frameTools("llmagent", RequestContext.of(ALICE_DID),
			Maps.of("skillsets", Vectors.of((ACell) Strings.create("w/skills"))), null);
	}

	/** A tool called on the frame, as the tool loop calls it. */
	private static ACell call(FrameTools tools, String name, ACell input) throws Exception {
		return tools.registry().dispatch(
			new ToolCycleEngine.ToolCall(Strings.create("call_1"), name, input, 0), tools).result();
	}

	/** Tasks as a preview holds them: resolved and recorded, never reaching a job. */
	private static TaskTools.Tasks previewTasks(RequestContext ctx, AVector<ACell> tasks) {
		return new TaskTools.Tasks(null, ctx, tasks, AbstractLLMAdapter.DEFAULT_TOOL_CALL_TIMEOUT_MS, true);
	}

	@Test public void testSkillLoadHandler() throws Exception {
		writeAlphaSkill();
		FrameTools tools = skillFrameTools();

		ACell result = call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha"));
		assertTrue(RT.getIn(result, "loaded") != null, result.toString());
		assertNull(RT.getIn(result, "body"),
			"skill_load is a compact acknowledgement; the body is appended as an event");
		AVector<ACell> toolNames = RT.ensureVector(RT.getIn(result, "tools"));
		assertEquals(1, toolNames.count());
		assertEquals("covia_read", toolNames.get(0).toString());

		// The loads entry: skill-flagged, budgeted, denormalised tool refs.
		AMap<AString, ACell> meta = (AMap<AString, ACell>) tools.loads().get(Strings.create("w/skills/alpha"));
		assertNotNull(meta);
		assertTrue(Skills.isSkillEntry(meta));
		assertEquals(2000L, ((CVMLong) meta.get(Strings.create("budget"))).longValue());
		assertEquals("alpha", meta.get(Strings.create("label")).toString());
		assertEquals("v/ops/covia/read",
			RT.ensureVector(meta.get(Strings.create("tools"))).get(0).toString());
	}

	@Test public void testSkillLoadValidation() throws Exception {
		writeAlphaSkill();

		// Neither name nor ref → refusal
		assertTrue(call(skillFrameTools(), HarnessTools.SKILL_LOAD, Maps.empty())
			.toString().contains("exactly one"));

		// Both name and ref agreeing on the same skill → accepted (#786)
		ACell sameName = call(skillFrameTools(), HarnessTools.SKILL_LOAD,
			Maps.of("name", "alpha", "ref", "alpha"));
		assertNotNull(RT.getIn(sameName, "loaded"), sameName.toString());
		ACell samePath = call(skillFrameTools(), HarnessTools.SKILL_LOAD,
			Maps.of("name", "alpha", "ref", "w/skills/alpha"));
		assertNotNull(RT.getIn(samePath, "loaded"), samePath.toString());

		// Both name and ref disagreeing → corrective error naming the form to send (#786)
		String conflict = call(skillFrameTools(), HarnessTools.SKILL_LOAD,
			Maps.of("name", "alpha", "ref", "w/skills/beta")).toString();
		assertTrue(conflict.contains("{\"name\": \"alpha\"}"), conflict);

		// Unknown skill → diagnosable error naming it
		assertTrue(call(skillFrameTools(), HarnessTools.SKILL_LOAD, Maps.of("name", "ghost"))
			.toString().contains("ghost"));
	}

	@Test public void testSkillLoadUnchangedRepeatSkipsBodyReappend() throws Exception {
		writeAlphaSkill();
		FrameTools tools = skillFrameTools();

		// First load writes the entry and appends the skill body.
		ToolCycleEngine.ToolOutcome first = tools.registry().dispatch(
			new ToolCycleEngine.ToolCall(Strings.create("call_1"), HarnessTools.SKILL_LOAD,
				Maps.of("name", "alpha"), 0), tools);
		assertTrue(first.events().count() > 0, "first load appends the skill body");

		// Second load of the same unchanged skill returns a short notice and appends nothing (#760).
		ToolCycleEngine.ToolOutcome second = tools.registry().dispatch(
			new ToolCycleEngine.ToolCall(Strings.create("call_2"), HarnessTools.SKILL_LOAD,
				Maps.of("name", "alpha"), 1), tools);
		assertEquals(0L, second.events().count(),
			"unchanged repeat load must not re-append the skill body");
		assertNotNull(RT.getIn(second.result(), "loaded"), second.result().toString());
		assertEquals("w/skills/alpha", RT.getIn(second.result(), "existing").toString());
		assertEquals(Strings.create(Skills.ALREADY_LOADED.formatted("alpha")),
			RT.getIn(second.result(), Fields.MESSAGE));

		// After the stored skill changes, reloading appends the updated body.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/alpha",
				"value", Maps.of(
					"description", "Alpha skill updated",
					"content", Maps.of("inline", "Updated alpha body"),
					"skill", Maps.of("tools", Vectors.of(Strings.create("v/ops/covia/read"))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		ToolCycleEngine.ToolOutcome third = tools.registry().dispatch(
			new ToolCycleEngine.ToolCall(Strings.create("call_3"), HarnessTools.SKILL_LOAD,
				Maps.of("name", "alpha"), 2), tools);
		assertTrue(third.events().count() > 0,
			"reload after skill content changes must append the updated body");
	}

	@Test public void testSkillLoadBudgetPrecedence() throws Exception {
		writeAlphaSkill();

		// Caller budget wins (clamped)
		FrameTools c1 = skillFrameTools();
		call(c1, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha", "budget", 50L));
		assertEquals(256L, ((CVMLong) RT.getIn(
			c1.loads().get(Strings.create("w/skills/alpha")), "budget")).longValue());

		// skill.budget facet beats the default
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/budgeted",
				"value", Maps.of(
					"description", "Budgeted skill",
					"skill", Maps.of("budget", 5000L))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		FrameTools c2 = skillFrameTools();
		call(c2, HarnessTools.SKILL_LOAD, Maps.of("name", "budgeted"));
		assertEquals(5000L, ((CVMLong) RT.getIn(
			c2.loads().get(Strings.create("w/skills/budgeted")), "budget")).longValue());
	}

	@Test public void testSkillToolsFollowLoads() throws Exception {
		// The generic rule for genuinely late tools: a load introduces their
		// bindings and an unload retracts them, mid-transition.
		writeAlphaSkill();
		FrameTools tools = skillFrameTools();

		assertEquals(0, tools.refreshLoadSnapshot().tools().count());
		call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha"));
		AVector<ACell> active = tools.refreshLoadSnapshot().tools();
		assertEquals(1, active.count());
		assertEquals("covia_read", RT.getIn(active.get(0), Fields.NAME).toString());
		assertEquals("v/ops/covia/read", tools.operation("covia_read").toString());

		call(tools, HarnessTools.CONTEXT_UNLOAD, Maps.of("path", "w/skills/alpha"));
		assertEquals(0, tools.refreshLoadSnapshot().tools().count());
		assertNull(tools.operation("covia_read"),
			"unload must retract the dispatch route as well as the visible tool");
		ACell hallucinated = call(tools, "covia_read", Maps.of("path", "w/probe"));
		assertTrue(String.valueOf(hallucinated).startsWith("Error:"),
			"a manually supplied call after unload must not use the former route: "
				+ hallucinated);
	}

	@Test public void testSkillToolDedupAgainstFixedPalette() throws Exception {
		// A skill declaring a tool the agent already offers (config/harness)
		// contributes nothing — and must not clobber the existing dispatch route.
		writeAlphaSkill();
		FrameTools tools = skillFrameTools();
		tools.toolIndex = Maps.of("covia_read",
			Maps.of(Fields.OPERATION, "v/ops/covia/list"));
		call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha"));
		assertEquals(0, tools.refreshLoadSnapshot().tools().count());
		assertEquals("v/ops/covia/list", tools.operation("covia_read").toString(),
			"an excluded def must not replace the fixed dispatch route");
	}

	@Test public void testSkillLoadDedupsByContentIdentity() throws Exception {
		// The same skill content under two addresses loads ONCE — skills are
		// content-addressed, so identity is the metadata hash, not the path.
		writeAlphaSkill();
		AMap<AString, ACell> sameSkill = Maps.of(
			"description", "Alpha skill",
			"content", Maps.of("inline", "Use covia_read on w/probe."),
			"skill", Maps.of("tools", Vectors.of(Strings.create("v/ops/covia/read"))));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/beta", "value", sameSkill),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		FrameTools tools = skillFrameTools();
		call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha"));
		ACell second = call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "beta"));

		assertEquals(1, tools.loads().count(), "identical content must not load twice");
		assertEquals(1, tools.refreshLoadSnapshot().tools().count());
		assertEquals(Strings.create("w/skills/alpha"), RT.getIn(second, "existing"),
			"structural result: existing names the path the identical content is already loaded under (#504)");
		assertEquals(Strings.create(Skills.ALREADY_LOADED.formatted("alpha")), RT.getIn(second, Fields.MESSAGE));
	}

	@Test public void testRepeatedSkillLoadKeepsSingleEntry() throws Exception {
		// Loads are keyed by canonical path — reloading the same skill
		// overwrites, never duplicates entry or tool def.
		writeAlphaSkill();
		FrameTools tools = skillFrameTools();
		call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha"));
		call(tools, HarnessTools.SKILL_LOAD, Maps.of("name", "alpha", "budget", 3000L));
		assertEquals(1, tools.loads().count());
		assertEquals(1, tools.refreshLoadSnapshot().tools().count());
		assertEquals(3000L, ((CVMLong) RT.getIn(
			tools.loads().get(Strings.create("w/skills/alpha")), "budget")).longValue());
	}

	@Test
	public void testSkillAdoptionDuringChat() {
		// The operative-loop proof: within ONE chat transition the mock loads
		// the skill, its body becomes visible and the palette gains covia_read
		// on the next iteration, and the tool actually dispatches — load →
		// context + palette → dispatch, one turn.
		writeAlphaSkill();
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell input = Maps.of(
			Fields.AGENT_ID, "skill-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/skillllm",
				"skillsets", Vectors.of(Strings.create("w/skills"))),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "use the alpha skill")),
			Fields.SESSION, Maps.of(Fields.ID, Strings.create("s1")));

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response);
		assertTrue(response.toString().contains("SKILL_TOOL_RESULT"), response.toString());
		assertTrue(response.toString().contains("probe-value"), response.toString());

		// Direct invocation returns the shared frame shape; the skill entry is
		// durable alongside the conversation it changed.
		AMap<AString, ACell> loads = (AMap<AString, ACell>) RT.getIn(
			output, Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertNotNull(loads);
		assertTrue(Skills.isSkillEntry(loads.get(Strings.create("w/skills/alpha"))));
	}

	/** An agent whose scripted model loads a context entry, then unloads it. */
	private static final AMap<AString, ACell> CONTEXT_LIFECYCLE_CONFIG = Maps.of(
		"llmOperation", "v/test/ops/skillllm",
		Fields.TOOLS, Vectors.of(Strings.create(HarnessTools.CONTEXT_LOAD),
			Strings.create(HarnessTools.CONTEXT_UNLOAD)));

	@Test
	public void testContextLoadAndUnloadAreVisibleWithinCurrentTransition() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/context-immediate",
				"value", "IMMEDIATE_CONTEXT_MARKER"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "context-immediate-agent",
			Agent.KEY_CONFIG, CONTEXT_LIFECYCLE_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of(
				"content", "run generic context lifecycle")),
			Fields.SESSION, Maps.of(Fields.ID, Strings.create("context-session")));

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertEquals("CONTEXT_LOAD_AND_UNLOAD_IMMEDIATE",
			RT.ensureString(RT.getIn(output, Fields.RESPONSE)).toString());
		AVector<ACell> turns = RT.ensureVector(RT.getIn(output, Fields.TURNS));
		String renderedTurns = convex.core.util.JSON.toString(turns);
		assertTrue(renderedTurns.contains("\"name\":\"loaded_context\""), renderedTurns);
		assertEquals(1, renderedTurns.split("IMMEDIATE_CONTEXT_MARKER", -1).length - 1,
			"the value appears once in the appended loaded_context result, not in its acknowledgement");

		@SuppressWarnings("unchecked")
		AMap<AString, ACell> loads = (AMap<AString, ACell>) RT.getIn(
			output, Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertNull(loads, "an empty optional loads field is omitted");
	}

	/** A call with no session has a conversation for as long as the call
	 *  lasts, and its loads live in it as any conversation's do. */
	@Test
	public void testContextToolsWorkInACallWithNoSession() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/context-immediate",
				"value", "IMMEDIATE_CONTEXT_MARKER"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell output = step(adapter, RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "context-no-session-agent",
			Agent.KEY_CONFIG, CONTEXT_LIFECYCLE_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "run generic context lifecycle"))));
		assertEquals("CONTEXT_LOAD_AND_UNLOAD_IMMEDIATE",
			RT.ensureString(RT.getIn(output, Fields.RESPONSE)).toString());
	}

	@Test
	public void testSkillPersistsAcrossTurns() {
		// e2e through the run loop: turn 1 adopts the skill; turn 2 sees the
		// re-rendered [Skill: alpha] body and the persisted tool palette
		// WITHOUT reloading.
		writeAlphaSkill();
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "skill-e2e-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/skillllm",
					"caps", "unrestricted",
					"skillsets", Vectors.of(Strings.create("w/skills")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("skill-e2e-agent");
		Blob sid = Blob.fromHex("44440001444400014444000144440001");
		agent.sessions().create(sid, ALICE_DID, null);
		agent.session(sid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("use the alpha skill")));

		engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "skill-e2e-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		agent = user.agent("skill-e2e-agent");
		AString turn1 = RT.ensureString(RT.getIn(agent.getTimeline().get(0), Fields.RESULT));
		assertTrue(turn1.toString().contains("SKILL_TOOL_RESULT"), turn1.toString());

		// The skill entry landed on the session's root frame.
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AMap<AString, ACell> loads = (AMap<AString, ACell>) RT.getIn(
			session, Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertNotNull(loads);
		assertTrue(Skills.isSkillEntry(loads.get(Strings.create("w/skills/alpha"))));

		// Turn 2 reuses the appended skill body and tool-state event — no reload
		// and no rewrite of the initial tools vector.
		agent.session(sid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("carry on")));
		engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "skill-e2e-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 2);

		agent = user.agent("skill-e2e-agent");
		AString turn2 = RT.ensureString(RT.getIn(agent.getTimeline().get(1), Fields.RESULT));
		assertTrue(turn2.toString().contains("SKILL_BODY_PRESENT"), turn2.toString());
		assertTrue(turn2.toString().contains("SKILL_TOOLS_ACTIVE"), turn2.toString());

		// A source behind unchanged declarative config is ambient: reseeding the
		// directory and reapplying the same config neither rewrites nor appends to
		// this session's already-materialised context.
		session = agent.session(sid).getRecord();
		ACell initialMessages = RT.getIn(session, Fields.FRAMES, CVMLong.ZERO,
			GoalTreeContext.K_RENDERED_CONTEXT, Strings.intern("messages"));
		ContextAssembler.Rendered initialRendering = ContextAssembler.Rendered.fromCell(
			RT.getIn(session, Fields.FRAMES, CVMLong.ZERO,
				GoalTreeContext.K_RENDERED_CONTEXT));
		assertNotNull(initialRendering);
		AVector<ACell> initialTools = initialRendering.tools();
		assertFalse(ToolPalette.names(initialTools).contains("covia_write"));
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/skills/beta",
			Fields.VALUE, Maps.of(
				"description", "Beta catalog refresh",
				"content", Maps.of("inline", "Use covia_write when asked."),
				"skill", Maps.of("tools",
					Vectors.of(Strings.create("v/ops/covia/write"))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "skill-e2e-agent",
			Fields.CONFIG, Maps.of("skillsets", Vectors.of(Strings.create("w/skills")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		session = agent.session(sid).getRecord();
		assertEquals(initialMessages, RT.getIn(session, Fields.FRAMES, CVMLong.ZERO,
			GoalTreeContext.K_RENDERED_CONTEXT, Strings.intern("messages")));
		assertFalse(GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(session, Fields.FRAMES, CVMLong.ZERO))).toString().contains("Beta catalog refresh"));

		// Beta was not in this session's immutable initial manifest. Loading it
		// therefore appends a genuine tool addition; it must not rewrite tools.
		AMap<AString, ACell> betaLoad = RT.ensureMap(engine.jobs().invokeOperation(
			"v/ops/agent/step", Maps.of(
				Fields.AGENT_ID, "skill-e2e-agent",
				Fields.SESSION_ID, sid.toHexString(),
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of(
					"id", "load-beta", "name", HarnessTools.SKILL_LOAD,
					"arguments", Maps.of("name", "beta"))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		AMap<AString, ACell> next = RT.ensureMap(betaLoad.get(AbstractLLMAdapter.K_NEXT));
		assertEquals(initialTools, RT.ensureVector(next.get(Fields.TOOLS)),
			"a later catalog load must preserve the exact fixed manifest");
		String nextMessages = RT.ensureVector(next.get(Fields.MESSAGES)).toString();
		assertTrue(nextMessages.contains("toolAddition") && nextMessages.contains("covia_write"),
			"a later catalog tool must be appended as tool state: " + nextMessages);
		long turnsAfterAmbientUpdate = GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(session, Fields.FRAMES, CVMLong.ZERO))).count();
		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "skill-e2e-agent",
			Fields.CONFIG, Maps.of("skillsets", Vectors.of(Strings.create("w/skills")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(turnsAfterAmbientUpdate, GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO))).count(),
			"an equal config must not append ambient catalog state");
	}

	/** A config change the prompt does not read rebuilds the cached prefix as it
	 *  was: a skill loaded since stays in the conversation rather than moving
	 *  into the fixed tools and the skills index. */
	@Test
	public void testConfigChangeOutsideThePromptRebuildsTheSamePrefix() {
		writeAlphaSkill();
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "skill-rebuild-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/skillllm",
					"caps", "unrestricted",
					"skillsets", Vectors.of(Strings.create("w/skills")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("skill-rebuild-agent");
		Blob sid = Blob.fromHex("44440002444400024444000244440002");
		agent.sessions().create(sid, ALICE_DID, null);
		agent.session(sid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("use the alpha skill")));
		engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "skill-rebuild-agent"), RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);
		ContextAssembler.Rendered before = ContextAssembler.Rendered.fromCell(RT.getIn(
			agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO, GoalTreeContext.K_RENDERED_CONTEXT));
		assertNotNull(before);

		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "skill-rebuild-agent",
			Fields.CONFIG, Maps.of("temperature", null)), RequestContext.of(ALICE_DID)).awaitResult(5000);
		AMap<AString, ACell> inspected = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "skill-rebuild-agent", Fields.SESSION_ID, sid.toHexString()),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals(before.tools(), inspected.get(Fields.TOOLS),
			"inspection before the next turn shows the tools that turn sends");
		agent.session(sid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("carry on")));
		engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "skill-rebuild-agent"), RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 2);

		agent = user.agent("skill-rebuild-agent");
		ContextAssembler.Rendered after = ContextAssembler.Rendered.fromCell(RT.getIn(
			agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO, GoalTreeContext.K_RENDERED_CONTEXT));
		assertEquals(agent.getConfig(), after.sourceConfig(), "the prefix was rebuilt for the changed config");
		assertNotEquals(before.sourceConfig(), after.sourceConfig());
		assertEquals(before.tools(), after.tools(), "the fixed tools are as they were");
		assertEquals(before.messages(), after.messages(), "the initial messages are as they were");
		AString turn2 = RT.ensureString(RT.getIn(agent.getTimeline().get(1), Fields.RESULT));
		assertTrue(turn2.toString().contains("SKILL_BODY_PRESENT") && turn2.toString().contains("SKILL_TOOLS_ACTIVE"),
			"the skill stays in use from the conversation: " + turn2);
	}

	// ========== Response format ==========

	@Test
	public void testResponseFormatInConfig() {
		ACell responseFormat = Maps.of(
			"name", "Summary",
			"schema", Maps.of(
				"type", "object",
				"properties", Maps.of(
					"title", Maps.of("type", "string"),
					"points", Maps.of("type", "array")
				),
				"required", Vectors.of("title")
			)
		);
		ACell initialConfig = Maps.of(
			"llmOperation", "v/test/ops/llm", "responseFormat", responseFormat);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "format-agent",
			Agent.KEY_CONFIG, initialConfig,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "summarise this"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		// Config is not carried in state (#144) — the responseFormat reaching
		// the L3 call is exercised by the transition completing cleanly.
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response, "Should produce a response with a responseFormat config");
	}

	@Test
	public void testResponseFormatJsonString() {
		ACell initialConfig = Maps.of(
			"llmOperation", "v/test/ops/llm", "responseFormat", "json");

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "json-format-agent",
			Agent.KEY_CONFIG, initialConfig,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "give me json"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response);
		assertEquals("give me json", response.toString());
	}

	// ========== Built-in tools: complete_task ==========

	@Test
	public void testCompleteTaskEndToEnd() {
		// Create agent with test:taskllm — a mock LLM that calls complete_task
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "task-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Add task directly and trigger — avoid agent:request's async wake
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("task-agent");

		// Tasks are pure lattice data — use a generated Blob ID, not a Job
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("question", "What is 2+2?"));

		// Trigger the agent — level 2 (test:taskllm) will call complete_task
		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "task-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		// Verify agent state — task should be removed after completion
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertEquals(0, agent.getTasks().count(), "Tasks should be empty after completion");
		assertEquals(1, agent.getTimeline().count());

		// Verify timeline has taskResults
		ACell timelineEntry = agent.getTimeline().get(0);
		assertNotNull(RT.getIn(timelineEntry, Fields.TASK_RESULTS),
			"Timeline should record task completions");
	}

	@Test
	public void testEmptyCompleteTaskFallsBackToTurnText() {
		// The LadyByron failure shape: the model writes its answer as message
		// text and calls complete_task with no result. The harness honours the
		// text as the result (the dual of #215) instead of rejecting the call.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "text-complete-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"model", "empty-complete-with-text-test")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("text-complete-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("task", "review the poems"));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "text-complete-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		assertEquals(0, agent.getTasks().count(), "empty complete_task with turn text must complete the task");
		ACell timelineEntry = agent.getTimeline().get(0);
		ACell taskResults = RT.getIn(timelineEntry, Fields.TASK_RESULTS);
		assertNotNull(taskResults, "timeline should record the completion");
		assertTrue(taskResults.toString().contains("The full review: a triumph of form over feeling."),
			"the turn's text must be delivered as the task result, got: " + taskResults);
	}

	// ========== Per-task response schema (#376) ==========

	private static AMap<AString, ACell> answerSchema() {
		return Maps.of(
			"type", "object",
			"properties", Maps.of("answer", Maps.of("type", "number")),
			"required", Vectors.of(Strings.create("answer")));
	}

	@Test
	public void testStrictSchemaRejectsThenAccepts() {
		// strict=true: a non-conforming completion is rejected back to the
		// agent with diagnostics; the corrected completion lands. The mock
		// also verifies the enforced schema was rendered into task context
		// (it fails the task if not).
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "strict-schema-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"model", "strict-schema-test")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("strict-schema-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of(
			Fields.INPUT, Maps.of("task", "compute the answer"),
			Fields.RESPONSE_SCHEMA, answerSchema(),
			Fields.STRICT, CVMBool.TRUE));

		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "strict-schema-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		assertEquals(0, agent.getTasks().count(), "conforming retry must complete the task");
		ACell taskResults = RT.getIn(agent.getTimeline().get(0), Fields.TASK_RESULTS);
		assertNotNull(taskResults, "timeline entry: " + agent.getTimeline().get(0));
		assertTrue(taskResults.toString().contains("42"),
			"the conforming structured result must land, got: " + taskResults);
		assertFalse(taskResults.toString().contains("freestyle"),
			"the non-conforming first attempt must not land, got: " + taskResults);
	}

	@Test
	public void testNonStrictSchemaFreestyles() {
		// Default (strict absent): the schema is guidance — a mismatching
		// completion lands without interference.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "advisory-schema-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"model", "strict-schema-test")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("advisory-schema-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of(
			Fields.INPUT, Maps.of("task", "compute the answer"),
			Fields.RESPONSE_SCHEMA, answerSchema()));

		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "advisory-schema-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		// The advisory schema renders as guidance, so the mock's schema guard
		// (which looks for the enforced marker) fails the task — UNLESS the
		// mock's first freestyle attempt landed. Assert the freestyle result.
		assertEquals(0, agent.getTasks().count());
		ACell taskResults = RT.getIn(agent.getTimeline().get(0), Fields.TASK_RESULTS);
		assertNotNull(taskResults);
		assertTrue(taskResults.toString().contains("schema not rendered into task context")
				|| taskResults.toString().contains("freestyle"),
			"got: " + taskResults);
	}

	@Test
	public void testRequestStoresSchemaAndStrictOnTask() throws Exception {
		// The transition holds at a test gate, so the task stays queued and
		// inspectable while its cycle runs.
		String gateName = "schema-request-" + ALICE_DID;
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
			engine.jobs().invokeOperation(
				"v/ops/agent/create",
				Maps.of(
					Fields.AGENT_ID, "schema-request-agent",
					Fields.CONFIG, Maps.of(
						Fields.OPERATION, "v/test/ops/taskcomplete",
						"testGate", gateName,
						"acceptTasks", true)
				),
				RequestContext.of(ALICE_DID)).awaitResult(5000);

			engine.jobs().invokeOperation(
				"v/ops/agent/request",
				Maps.of(
					Fields.AGENT_ID, "schema-request-agent",
					Fields.INPUT, Maps.of("task", "typed work"),
					Fields.RESPONSE_SCHEMA, answerSchema(),
					Fields.STRICT, CVMBool.TRUE,
					"timeout", CVMLong.create(0)),
				RequestContext.of(ALICE_DID));
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), "the task's cycle runs");

			User user = engine.getVenueState().users().user(ALICE_DID);
			Agent agent = user.agent("schema-request-agent");
			assertEquals(1, agent.getTasks().count(), "task must be queued");
			ACell record = agent.getTasks().entryAt(0).getValue();
			assertNotNull(RT.getIn(record, Fields.RESPONSE_SCHEMA), "schema must persist on the task record");
			assertEquals(CVMBool.TRUE, RT.getIn(record, Fields.STRICT), "strict must persist on the task record");
		}
	}

	@Test
	public void testStrictWithoutSchemaFails() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "strict-no-schema-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"model", "no-complete-test",
					"acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "strict-no-schema-agent",
				Fields.INPUT, Maps.of("task", "typed work"),
				Fields.STRICT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		Exception e = assertThrows(Exception.class, () -> job.awaitResult(5000));
		assertFalse(e.getMessage().isBlank());
	}

	@Test
	public void testPersistentLoadedValueStaysStableAfterToolWriteWithinSameTransition() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/live-load", "value", "LOAD_VALUE_OLD"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "live-load-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/skillllm",
				"model", "load-refresh-test",
				"tools", Vectors.of(Strings.create("v/ops/covia/write")),
				Fields.LOADS, Maps.of("w/live-load", Maps.of("budget", 500L))),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "refresh the loaded value")),
			Fields.SESSION, Maps.of(Fields.ID, Strings.create("live-load-session")));

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertEquals("LIVE_LOAD_STABLE",
			RT.ensureString(RT.getIn(output, Fields.RESPONSE)).toString());
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testParallelCompleteTaskPairsAllResultsAndSkipsLaterSideEffects() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "parallel-task-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"model", "parallel-task-complete-test",
					"tools", Vectors.of(Strings.create("v/ops/covia/write")),
					"acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job taskJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "parallel-task-agent",
				Fields.INPUT, Maps.of("task", "complete without the later write")),
			RequestContext.of(ALICE_DID));
		ACell taskResult = taskJob.awaitResult(10000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("parallel-task-agent");
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);
		assertEquals(Status.COMPLETE, taskJob.getStatus());

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read",
			Maps.of("path", "w/parallel-task-should-not-write"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"),
			"a call after complete_task in the same batch must not execute");

		Blob sid = Blob.parse(RT.getIn(taskResult, Fields.SESSION_ID));
		assertNotNull(sid);
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AVector<ACell> frames = RT.ensureVector(session.get(Fields.FRAMES));
		AVector<ACell> conversation = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));

		long callTurn = -1;
		for (long i = 0; i < conversation.count(); i++) {
			ACell calls = RT.getIn(conversation.get(i), "toolCalls");
			if (calls instanceof AVector<?> v && v.count() == 2) {
				callTurn = i;
				break;
			}
		}
		assertTrue(callTurn >= 0, "the parallel provider batch must be retained for audit");
		AVector<ACell> retainedCalls = RT.ensureVector(
			RT.getIn(conversation.get(callTurn), "toolCalls"));
		assertInstanceOf(AMap.class, RT.getIn(retainedCalls.get(0), "arguments"));
		assertInstanceOf(AMap.class, RT.getIn(retainedCalls.get(1), "arguments"),
			"custom Level 3 JSON strings must be canonicalised before persistence");
		ACell firstResult = conversation.get(callTurn + 1);
		ACell secondResult = conversation.get(callTurn + 2);
		assertEquals("tool", RT.getIn(firstResult, "role").toString());
		assertEquals("call_complete_task", RT.getIn(firstResult, "id").toString());
		assertEquals("tool", RT.getIn(secondResult, "role").toString());
		assertEquals("call_after_complete_task", RT.getIn(secondResult, "id").toString());
		assertEquals(CVMBool.TRUE, RT.getIn(secondResult, "isError"));

		ACell followup = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID, "parallel-task-agent",
				Fields.MESSAGE, "same session followup",
				Fields.SESSION_ID, sid),
			RequestContext.of(ALICE_DID)).awaitResult(10000);
		assertEquals("NEXT_TURN_OK", RT.getIn(followup, Fields.RESPONSE).toString(),
			"a fully paired terminal batch must leave the session reusable");
	}

	@Test
	public void testParallelFailTaskPairsAllResultsAndSkipsLaterSideEffects() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AString agentId = Strings.create("parallel-fail-task-agent");
		AMap<AString, ACell> config = Maps.of(
			"llmOperation", "v/test/ops/taskllm",
			"model", "parallel-task-fail-test",
			"tools", Vectors.of(Strings.create("v/ops/covia/write")));
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, agentId,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Agent agent = engine.getVenueState().users().user(ALICE_DID)
			.agent(agentId.toString());
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("task", "fail deliberately"));
		ACell output = step(adapter,
			RequestContext.of(ALICE_DID).withAgentId(agentId).withTaskId(taskId),
			Maps.of(
				Fields.AGENT_ID, agentId,
				Agent.KEY_CONFIG, config,
				Fields.TASKS, Vectors.of(Maps.of(
					Fields.JOB_ID, taskId.toHexString(),
					Fields.INPUT, Maps.of("task", "fail deliberately"))),
				Fields.MESSAGES, Vectors.empty()));

		assertEquals("failed deliberately", RT.getIn(output, Fields.ERROR).toString());
		assertNull(agent.getTasks().get(taskId));
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of("path", "w/parallel-fail-task-should-not-write"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"));

		AVector<ACell> turns = RT.ensureVector(RT.getIn(output, Fields.TURNS));
		assertEquals("call_fail_task", RT.getIn(turns.get(1), "id").toString());
		assertEquals("call_after_fail_task", RT.getIn(turns.get(2), "id").toString());
		assertEquals(CVMBool.TRUE, RT.getIn(turns.get(2), "isError"));
	}

	@Test
	public void testFailedTerminalLookingTaskCallDoesNotSuppressSibling() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell output = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "failed-terminal-looking-agent",
			Agent.KEY_CONFIG, Maps.of(
				"llmOperation", "v/test/ops/taskllm",
				"model", "failed-terminal-looking-test",
				"tools", Vectors.of(Strings.create("v/test/ops/echo"))),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "continue after failure"))));

		assertNotNull(RT.getIn(output, Fields.RESPONSE));
		AVector<ACell> turns = RT.ensureVector(RT.getIn(output, Fields.TURNS));
		assertEquals("call_invalid_complete_task", RT.getIn(turns.get(1), "id").toString());
		assertEquals(CVMBool.TRUE, RT.getIn(turns.get(1), "isError"));
		assertEquals("call_after_invalid_complete_task", RT.getIn(turns.get(2), "id").toString());
		assertNull(RT.getIn(turns.get(2), "isError"),
			"a failed complete_task must not suppress later calls in the batch");
	}

	@Test
	public void testFlatAgentContextKeepsSharedConversationAppendOnly() {
		AMap<AString, ACell> frame = GoalTreeContext.createFrame("flat session");
		frame = GoalTreeContext.appendTurn(frame, Maps.of("role", "user", "content", "first"));
		frame = GoalTreeContext.appendTurn(frame, Maps.of(
			"role", "assistant", "toolCalls", Vectors.of(
				Maps.of("id", "old-call", "name", "covia_read", "arguments", "{}"))));
		frame = GoalTreeContext.appendTurn(frame, Maps.of(
			"role", "tool", "id", "old-call", "name", "covia_read", "content", "old"));
		frame = GoalTreeContext.appendTurn(frame, Maps.of("role", "assistant", "content", "first done"));
		frame = GoalTreeContext.appendTurn(frame, Maps.of("role", "user", "content", "second"));
		frame = GoalTreeContext.appendTurn(frame, Maps.of(
			"role", "assistant", "toolCalls", Vectors.of(
				Maps.of("id", "live-call", "name", "covia_read", "arguments", "{}"))));

		AVector<ACell> history = ContextAssembler.conversation(new ContextAssembler.Spec(
			engine, RequestContext.of(ALICE_DID), null, Maps.empty(), null, null, 0, null,
			null, null, null, Vectors.of((ACell) frame), null, null, true, null, null, null, null, null));

		assertEquals(6, history.count());
		assertEquals("first", RT.getIn(history.get(0), "content").toString());
		assertNotNull(RT.getIn(history.get(1), "toolCalls"));
		assertEquals("tool", RT.getIn(history.get(2), "role").toString());
		assertEquals("first done", RT.getIn(history.get(3), "content").toString());
		assertEquals("second", RT.getIn(history.get(4), "content").toString());
		assertNotNull(RT.getIn(history.get(5), "toolCalls"),
			"the current tool cycle also remains intact for the provider");
	}

	@Test
	public void testCappedAgentCanCompleteTask() {
		// Regression (covia#71 live testing): the task-lifecycle ops are
		// self-scoped (agentId/taskId from the RequestContext) and must stay
		// callable under a restricted config scope. A blanket invoke gate on
		// AgentAdapter.invokeFuture once denied complete_task to any capped
		// agent, trapping every capped worker in the tool loop until the
		// iteration limit — a capped pipeline could never finish a task.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "capped-task-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					// Restricted scope: one read grant, no invoke ability.
					"caps", Vectors.of(Maps.of(
						"with", Strings.create("w/allowed/"),
						"can", Strings.create("crud/read"))))
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("capped-task-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("question", "What is 2+2?"));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "capped-task-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertEquals(0, agent.getTasks().count(),
			"a capped agent must be able to complete its own task");
		assertNotNull(RT.getIn(agent.getTimeline().get(0), Fields.TASK_RESULTS),
			"the completion must be recorded, not the iteration-limit failure");
	}

	// ========== #217 — token usage accounting ==========

	@Test
	@SuppressWarnings("unchecked")
	public void testProcessChatOutputCarriesTokens() {
		// Mock L3 ops report UTF-8-length usage; the cycle total must ride
		// the transition output with the total == input + output invariant.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell input = Maps.of(
			Fields.AGENT_ID, "tokens-direct-agent",
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/llm"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hello tokens")));
		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		AMap<AString, ACell> tokens = (AMap<AString, ACell>) RT.getIn(output, Fields.TOKENS);
		assertNotNull(tokens, "measured usage must ride the transition output");
		long in = RT.ensureLong(RT.getIn(tokens, Fields.INPUT)).longValue();
		long out = RT.ensureLong(RT.getIn(tokens, Fields.OUTPUT)).longValue();
		long total = RT.ensureLong(RT.getIn(tokens, Fields.TOTAL)).longValue();
		assertTrue(in > 0, "prompt side must be measured");
		assertTrue(out > 0, "completion side must be measured");
		assertEquals(in + out, total);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testTokensOnTimelineSessionJobAndContext() throws Exception {
		// The full accounting pipeline over two chat cycles: timeline entries
		// carry per-cycle usage, session meta.tokens accumulates across
		// cycles, the chat job record is stamped, and agent:context renders
		// the measured session totals.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tokens-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chat1 = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "tokens-agent",
				Fields.MESSAGE, Strings.create("first message")),
			RequestContext.of(ALICE_DID));
		ACell r1 = chat1.awaitResult(10000);
		Blob sid = (Blob) RT.getIn(r1, Fields.SESSION_ID);
		assertNotNull(sid);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("tokens-agent");
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		AMap<AString, ACell> t1 = entryTokens(agent.getTimeline().get(0));
		assertNotNull(t1, "the entry's inferences must carry the cycle's tokens");
		long total1 = RT.ensureLong(RT.getIn(t1, Fields.TOTAL)).longValue();
		assertTrue(total1 > 0);
		assertEquals(RT.ensureLong(RT.getIn(t1, Fields.INPUT)).longValue()
			+ RT.ensureLong(RT.getIn(t1, Fields.OUTPUT)).longValue(), total1);

		assertEquals(t1, RT.getIn(chat1.getData(), Fields.TOKENS),
			"chat job record must carry the cycle's tokens");

		Blob sidBlob = sid;
		long sessTotal1 = RT.ensureLong(RT.getIn(
			agent.session(sidBlob).getRecord(), "meta", "tokens", "total")).longValue();
		assertEquals(total1, sessTotal1, "session meta mirrors the first cycle");

		// Second cycle on the SAME session — totals must accumulate
		engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "tokens-agent",
				Fields.MESSAGE, Strings.create("second, longer message"),
				Fields.SESSION_ID, sid),
			RequestContext.of(ALICE_DID)).awaitResult(10000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 2);

		AMap<AString, ACell> t2 = entryTokens(agent.getTimeline().get(1));
		assertNotNull(t2, "second cycle must also be measured");
		long total2 = RT.ensureLong(RT.getIn(t2, Fields.TOTAL)).longValue();
		long sessTotal = RT.ensureLong(RT.getIn(
			agent.session(sidBlob).getRecord(), "meta", "tokens", "total")).longValue();
		assertEquals(total1 + total2, sessTotal,
			"session totals accumulate across cycles");

		// agent:context surfaces the measured session usage
		ACell rendered = engine.jobs().invokeOperation(
			"v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "tokens-agent", Fields.SESSION_ID, sid),
			RequestContext.of(ALICE_DID)).awaitResult(10000);
		assertNotNull(RT.getIn(rendered, "sessionTokens"),
			"context report must include the measured session totals");
	}

	@Test
	public void testTaskJobRecordCarriesTokens() throws Exception {
		// A caller polling a task job must see what the work cost — the
		// tokens field rides the persisted job record (#217).
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tokens-task-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/taskllm",
					"acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job reqJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "tokens-task-agent",
				Fields.INPUT, Maps.of("task", "answer the question"),
				Strings.intern("timeout"), CVMLong.create(0)),
			RequestContext.of(ALICE_DID));
		ACell snapshot = reqJob.awaitResult(5000);
		Blob taskJobId = Job.parseID(RT.getIn(snapshot, Fields.ID));
		assertNotNull(taskJobId, "async request snapshot must carry the task job id");

		// Wait on the live task Job; once finished it is evicted from the cache
		// and lives on as its lattice record, which is what is checked.
		Job taskJob = engine.jobs().getJob(taskJobId, RequestContext.of(ALICE_DID));
		if (taskJob != null) {
			TestEngine.awaitJob(taskJob, Job::isFinished, 15000, () -> "task job did not finish");
		}
		AMap<AString, ACell> record = engine.jobs().getJobData(taskJobId, RequestContext.of(ALICE_DID));
		assertNotNull(record, "task job record must exist");
		assertEquals(Status.COMPLETE, RT.getIn(record, Fields.STATUS));
		ACell jobTokens = RT.getIn(record, Fields.TOKENS);
		assertNotNull(jobTokens, "task job record must carry the cycle's token usage");
		assertTrue(RT.ensureLong(RT.getIn(jobTokens, Fields.TOTAL)).longValue() > 0);
	}

	/** The cycle's token totals as the entry records them: the sum over its
	 *  inferences' replies (#392) — the entry stores nothing derivable. */
	private static AMap<AString, ACell> entryTokens(ACell entry) {
		AVector<ACell> inferences = RT.ensureVector(RT.getIn(entry, Fields.INFERENCES));
		if (inferences == null) return null;
		long in = 0, out = 0, total = 0;
		boolean measured = false;
		for (long i = 0; i < inferences.count(); i++) {
			ACell t = RT.getIn(inferences.get(i), Fields.REPLY, Fields.TOKENS);
			if (t == null) continue;
			measured = true;
			in += RT.ensureLong(RT.getIn(t, Fields.INPUT)).longValue();
			out += RT.ensureLong(RT.getIn(t, Fields.OUTPUT)).longValue();
			total += RT.ensureLong(RT.getIn(t, Fields.TOTAL)).longValue();
		}
		return measured ? Maps.of(Fields.INPUT, in, Fields.OUTPUT, out, Fields.TOTAL, total) : null;
	}

	// ========== #215 — textual control tools, task rendering, terminal cap ==========

	@Test
	@SuppressWarnings("unchecked")
	public void testRecogniseTextualControlCall() {
		// The reported small-model pattern: control tool as plain text + JSON args
		AMap<AString, ACell> msg = Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("fail_task {\"error\": \"Task details not provided for resolution.\"}"));
		AMap<AString, ACell> rewritten = LLMAgentAdapter.recogniseTextualControlCall(msg, 3);
		assertNotNull(rewritten, "textual fail_task with JSON args must be recognised");
		AVector<ACell> calls = (AVector<ACell>) RT.getIn(rewritten, "toolCalls");
		assertEquals(1, calls.count());
		assertEquals("fail_task", RT.getIn(calls.get(0), "name").toString());
		assertEquals("Task details not provided for resolution.",
			RT.getIn(calls.get(0), "arguments", "error").toString());
		// Original text preserved as content — the transcript stays honest
		assertEquals(RT.getIn(msg, "content"), RT.getIn(rewritten, "content"));

		// complete_task with nested JSON result
		AMap<AString, ACell> ct = Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("complete_task {\"result\": {\"answer\": 42}}"));
		AMap<AString, ACell> ctRe = LLMAgentAdapter.recogniseTextualControlCall(ct, 0);
		assertNotNull(ctRe);
		AVector<ACell> ctCalls = (AVector<ACell>) RT.getIn(ctRe, "toolCalls");
		assertEquals("complete_task", RT.getIn(ctCalls.get(0), "name").toString());

		// Colon form
		assertNotNull(LLMAgentAdapter.recogniseTextualControlCall(Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("fail_task: {\"error\": \"nope\"}")), 0));

		// Bare tool name → empty args (the tool's own validation responds)
		AMap<AString, ACell> bare = LLMAgentAdapter.recogniseTextualControlCall(Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("complete_task")), 0);
		assertNotNull(bare);

		// Prose mentioning a tool name is NOT a call
		assertNull(LLMAgentAdapter.recogniseTextualControlCall(Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("complete_task is unavailable to me right now")), 0));
		// Ordinary text is untouched
		assertNull(LLMAgentAdapter.recogniseTextualControlCall(Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("The answer is 4.")), 0));
		// Malformed JSON after the tool name is left alone
		assertNull(LLMAgentAdapter.recogniseTextualControlCall(Maps.of(
			"role", Strings.create("assistant"),
			"content", Strings.create("fail_task {not json")), 0));
	}

	@Test
	public void testRenderTaskTextNeverEDN() {
		// Strings pass through verbatim
		assertEquals("Pay invoice AR-2214",
			LLMAgentAdapter.renderTaskText(Strings.create("Pay invoice AR-2214")));
		// Structured input renders as JSON that round-trips — never the EDN
		// {"k" "v"} form models misread (#215)
		ACell input = Maps.of("message", Strings.create("Pay invoice AR-2214"));
		String rendered = LLMAgentAdapter.renderTaskText(input);
		assertEquals(input, convex.core.util.JSON.parse(rendered),
			"rendered task text must be valid JSON preserving the input");
		assertTrue(rendered.contains("\"message\":"),
			"JSON key-colon form expected, got: " + rendered);
		assertEquals("", LLMAgentAdapter.renderTaskText(null));
	}

	@Test
	public void testTextualCompleteTaskEndToEnd() {
		// test:textctlllm emits complete_task as plain TEXT (the #215 qwen2.5
		// behaviour). The fallback must honour it and resolve the task.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "textctl-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/textctlllm")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("textctl-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("task", "Pay invoice AR-2214"));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "textctl-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);

		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertEquals(0, agent.getTasks().count(),
			"textually-emitted complete_task must resolve the task");
		assertNotNull(RT.getIn(agent.getTimeline().get(0), Fields.TASK_RESULTS),
			"the completion must be recorded on the timeline");
	}

	@Test
	public void testTaskReplyWithNothingOutstandingIsItsResult() throws Exception {
		// test:stubbornllm never calls a task tool: its one cycle is a
		// plain-text reply that leaves nothing to resume the task (no ask, no
		// running call, no wake time). That reply is the task's result after
		// one cycle, rather than the task being picked straight back up with
		// nothing new until the loop cap (#215).
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "stubborn-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/stubbornllm",
					"acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Real task job via agent:request — the pinned-STARTED symptom needs an
		// actual caller job to observe. The awaiting caller sees the reply,
		// never an eternal STARTED.
		Job reqJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "stubborn-agent",
				Fields.INPUT, Maps.of("task", "impossible request")),
			RequestContext.of(ALICE_DID));
		assertEquals(Strings.create("Working on it."), RT.getIn(reqJob.awaitResult(30000), Fields.OUTPUT));
		assertEquals(Status.COMPLETE, reqJob.getStatus());

		// One cycle ran; the task is gone; the agent is not poisoned
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("stubborn-agent");
		assertEquals(0, agent.getTasks().count(), "the settled task must be removed");
		AgentWatch.awaitIdle(engine, ALICE_DID, agent);
		assertEquals(1, agent.getTimeline().count(), "the task ran exactly once");
	}

	@Test
	public void testScopedInvokeAllowsInScopeTool() {
		// #211: an invoke grant scoped to an op-path prefix admits tool calls
		// under it. toolllm makes one call to v/test/ops/echo, then reports
		// the tool result as its text response.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "scoped-ok-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/toolllm",
					"caps", Vectors.of(Maps.of(
						"with", Strings.create("v/test/ops"),
						"can", Strings.create("invoke"))))
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "scoped-ok-agent",
				Fields.MESSAGE, Strings.create("use your tool")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(10000);
		String response = RT.getIn(result, Fields.RESPONSE).toString();
		assertTrue(response.contains("Tool returned"),
			"in-scope tool call must execute: " + response);
		assertFalse(response.contains("Error:"),
			"in-scope tool call must execute cleanly, not be denied: " + response);
	}

	@Test
	public void testBoundPureToolNeedsNoMatchingInvokeGrant() {
		// Bound tools do not exercise an arbitrary-lookup grant.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "scoped-deny-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					Fields.TOOLS, Vectors.of(Maps.of("name", "v/test/ops/echo",
						"operation", "v/test/ops/echo")),
					"llmOperation", "v/test/ops/toolllm",
					"caps", Vectors.of(Maps.of(
						"with", Strings.create("v/ops/schema"),
						"can", Strings.create("invoke"))))
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "scoped-deny-agent",
				Fields.MESSAGE, Strings.create("use your tool")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(10000);
		String response = RT.getIn(result, Fields.RESPONSE).toString();
		assertTrue(response.contains("Tool returned"),
			"the bound pure tool must run: " + response);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("scoped-deny-agent");
		AgentWatch.awaitStatus(engine, ALICE_DID, agent, Agent.SLEEPING);
		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"the successful tool call leaves the agent sleeping");
	}

	@Test
	public void testUnboundReferenceRequiresMatchingInvokeGrant() {
		// A raw operation reference outside the palette exercises invoke.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "unbound-deny-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/toolllm",
					"caps", Vectors.of(Maps.of(
						"with", Strings.create("v/ops/schema"),
						"can", Strings.create("invoke"))))
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "unbound-deny-agent",
				Fields.MESSAGE, Strings.create("use your tool")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(10000);
		String response = RT.getIn(result, Fields.RESPONSE).toString();
		assertTrue(response.contains("invoke") && response.contains("v/test/ops/echo"),
			"the raw reference must be refused: " + response);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("unbound-deny-agent");
		AgentWatch.awaitStatus(engine, ALICE_DID, agent, Agent.SLEEPING);
		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"the successful tool call leaves the agent sleeping");
	}

	@Test
	public void testMaxToolIterationsPerAgentOverride() {
		// The iteration limit is config-driven: venue default 30, overridable
		// per agent via config.maxToolIterations. A tight limit of 3 fails a
		// loopllm agent fast, with the effective limit named in the error.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "tight-loop-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/loopllm",
					"maxToolIterations", CVMLong.create(3),
					"acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job taskJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "tight-loop-agent",
				Fields.INPUT, Maps.of("task", "loop")),
			RequestContext.of(ALICE_DID));

		assertThrows(Exception.class, () -> taskJob.awaitResult(15000));
		assertEquals(Status.FAILED, taskJob.getStatus());
		String err = taskJob.getErrorMessage();
		assertTrue(err.contains("3"),
			"the error must name the agent's configured limit: " + err);
	}

	@Test
	public void testToolLoopLimitFailsTask() {
		// Agent whose LLM (loopllm) ALWAYS tool-calls and never completes the
		// task — the tool loop runs to MAX_TOOL_ITERATIONS. The task Job must
		// transition to FAILED (the agent gave up) rather than hang STARTED
		// forever behind a fake-success apology (covia-ai/covia#138). The
		// iteration cap bounds CPU/IO; this asserts the give-up is terminal.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "loop-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/loopllm",
					"acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// agent:request — the request Job IS the task Job (taskId == job id).
		Job taskJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "loop-agent",
				Fields.INPUT, Maps.of("task", "do something")),
			RequestContext.of(ALICE_DID));

		// The agent runs, hits the iteration limit, fails the transition →
		// the task fails (awaitResult throws on a FAILED Job).
		assertThrows(Exception.class, () -> taskJob.awaitResult(15000),
			"a task the agent gives up on (iteration limit) must fail, not hang STARTED");
		assertEquals(Status.FAILED, taskJob.getStatus(),
			"task Job must transition to FAILED on agent give-up");

		// The limit bounds this task's cost and fails this task: the agent can
		// still take its next one, so it is not suspended (AGENT_LOOP.md §3.4).
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("loop-agent");
		AgentWatch.awaitIdle(engine, ALICE_DID, agent);
		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"giving up on a task leaves the agent running");
		assertNull(agent.getError());
	}

	@Test
	public void testOnlyAConversationalTurnIsToldItsReplyIsItsFinalMessage() {
		// A task is answered through complete_task, and its message says so;
		// telling it a final message is its reply would contradict that.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AString agentId = Strings.create("reply-notice-agent");
		AMap<AString, ACell> config = Maps.of("llmOperation", "v/test/ops/llm",
			Fields.TOOLS, Vectors.of(Strings.create("v/test/ops/echo")));
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId, Agent.KEY_CONFIG, config,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("question", "test?"));
		RequestContext ctx = RequestContext.of(ALICE_DID).withAgentId(agentId);

		TestAdapter.CAPTURED_LLM_INPUT.remove(agentId);
		step(adapter,ctx.withTaskId(taskId), Maps.of(
			Fields.AGENT_ID, agentId, Agent.KEY_CONFIG, config,
			Fields.TASKS, Vectors.of(Maps.of(
				Fields.JOB_ID, Strings.create(taskId.toHexString()),
				Fields.INPUT, Maps.of("question", "test?"))),
			Fields.MESSAGES, Vectors.empty()));
		assertFalse(TestAdapter.CAPTURED_LLM_INPUT.get(agentId).toString()
			.contains(ContextAssembler.REPLY_NOTICE), "a task turn is not told it");

		TestAdapter.CAPTURED_LLM_INPUT.remove(agentId);
		step(adapter,ctx, Maps.of(
			Fields.AGENT_ID, agentId, Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of((ACell) Maps.of(Fields.MESSAGE, Strings.create("hello")))));
		assertTrue(TestAdapter.CAPTURED_LLM_INPUT.get(agentId).toString()
			.contains(ContextAssembler.REPLY_NOTICE), "a conversational turn is");
	}

	@Test
	public void testCompleteTaskDirect() {
		// Test complete_task via processChat directly (no agent:request pipeline).
		// Since the venue op `agent:completeTask` reads (agentId, taskId) from
		// RequestContext and requires the agent + task to exist in the lattice,
		// we set those up first and scope the ctx accordingly.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		AString agentId = Strings.create("direct-task-agent");
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, agentId,
				Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/taskllm"),
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("direct-task-agent");
		Blob taskId = Blob.createRandom(new java.util.Random(), 16);
		agent.tasks().add(taskId, Maps.of("question", "test?"));

		ACell input = Maps.of(
			Fields.AGENT_ID, agentId,
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/taskllm"),
			Fields.TASKS, Vectors.of(Maps.of(
				Fields.JOB_ID, Strings.create(taskId.toHexString()),
				Fields.INPUT, Maps.of("question", "test?")
			)),
			Fields.MESSAGES, Vectors.empty()
		);

		// Scope the ctx like the framework does per-cycle so the venue op can
		// read agentId + taskId from the RequestContext.
		RequestContext ctx = RequestContext.of(ALICE_DID)
			.withAgentId(agentId)
			.withTaskId(taskId);

		ACell output = step(adapter,ctx, input);
		assertNotNull(output);

		// New contract: the LLM tool wrapper invokes the venue op (which
		// removes the task entry and parks a deferred completion). The
		// transition output carries {state, response} only — no
		// taskComplete flag. The framework drains deferred completions
		// after the cycle's mergeRunResult.
		assertNull(RT.getIn(output, Fields.TASK_COMPLETE),
			"taskComplete flag must no longer appear on transition output");
		assertNotNull(RT.getIn(output, Fields.RESPONSE),
			"Output should carry the task's structured response");
		// Venue op should have removed the task entry from the agent's Index
		assertNull(agent.getTasks().get(taskId),
			"Task entry should be removed by the venue op");
	}

	// ========== Built-in tools: invoke ==========

	@Test
	public void testInvokeToolCallLoop() {
		// test:toolllm calls test:echo via tool call — this exercises the invoke path
		// since test:echo is not a built-in tool, it falls through to grid dispatch
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell input = Maps.of(
			Fields.AGENT_ID, "invoke-agent",
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/toolllm"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "call a tool"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertNotNull(response);
		assertTrue(response.toString().contains("Tool returned:"));
	}

	// ========== Built-in tools: message_agent ==========

	@Test
	public void testMessageAgentBuiltIn() {
		// Create two agents
		createTestAgent("sender-agent");
		createTestAgent("receiver-agent");

		// Manually call the built-in via processChat
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		// Use test:toolllm-style mock that calls message_agent — but we can test
		// the built-in directly by checking the tool dispatch
		// For now, verify the agent exists and can receive messages
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent receiver = user.agent("receiver-agent");
		assertFalse(receiver.sessions().hasPending());

		// Deliver via agent:message (existing path) to verify receiver works.
		// Delivery is verified through the op's result envelope — the receiver's
		// run loop wakes on delivery and may drain session.pending before this
		// test could read it, so internal pending state is not assertable here.
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "receiver-agent", Fields.MESSAGE, Strings.create("hello")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.DELIVERED));
	}

	// ========== Default tools are merged ==========

	@Test
	public void testDefaultToolsPresent() {
		// Verify that processChat passes default tools to level 3
		// Use test:llm which echoes — we just verify it doesn't crash with tools
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell input = Maps.of(
			Fields.AGENT_ID, "tools-check",
			Agent.KEY_CONFIG, Maps.of("llmOperation", "v/test/ops/llm"),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hello"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);

		// The LLM should still respond normally with default tools present
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertEquals("hello", response.toString());
	}

	// extractConfig removed with the config/state.config collapse (#144) —
	// config has a single home (record.config) and is never read from state.

	// ========== Pure function: getConfigValue ==========

	@Test
	public void testGetConfigValuePresent() {
		AMap<AString, ACell> config = Maps.of("model", "gpt-4");
		AString result = LLMAgentAdapter.getConfigValue(config, Strings.intern("model"), null);
		assertEquals("gpt-4", result.toString());
	}

	@Test
	public void testGetConfigValueMissing() {
		AMap<AString, ACell> config = Maps.of("model", "gpt-4");
		AString def = Strings.create("default-val");
		AString result = LLMAgentAdapter.getConfigValue(config, Strings.intern("nonexistent"), def);
		assertSame(def, result);
	}

	@Test
	public void testGetConfigValueNullConfig() {
		AString def = Strings.create("fallback");
		AString result = LLMAgentAdapter.getConfigValue(null, Strings.intern("key"), def);
		assertSame(def, result);
	}

	@Test
	public void testGetConfigValueNonString() {
		// Value is a long, not a string — should return default
		AMap<AString, ACell> config = Maps.of("count", CVMLong.create(42));
		AString result = LLMAgentAdapter.getConfigValue(config, Strings.intern("count"), Strings.create("def"));
		assertEquals("def", result.toString());
	}

	// ========== Dispatch consistency — no internal coercion (#89) ==========
	// parseToolArguments (the wire-boundary parse) is covered in
	// AbstractLLMAdapterTest; these lock in that INTERNAL dispatch preserves
	// types exactly and behaves identically on both tool-dispatch paths.

	@Test
	public void testConfigAndGridDispatchPreserveInputIdentically() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AMap<AString, ACell> input = Maps.of("agentId", "Charlie", "n", CVMLong.create(7));

		// Mapped path: LLM tool name resolves through the persisted direct lookup.
		ACell viaConfig = adapter.dispatchTool("my_echo", input,
			Strings.create("v/test/ops/echo"), ctx, 5000, false);

		// Grid-dispatch path: tool name IS the op reference.
		ACell viaGrid = frameTools(ctx).dispatch("v/test/ops/echo", input);

		// Same op, same input, both paths: identical result — the
		// Bob/Charlie divergence (#89) cannot recur.
		assertEquals(input, viaConfig, "config path must pass the input through exactly");
		assertEquals(viaConfig, viaGrid, "both dispatch paths must behave identically");
	}

	@Test
	public void testInternalDispatchDoesNotReparseStrings() {
		// A string input to internal dispatch STAYS a string — even when it
		// looks like JSON. Normalisation happens once at the LLM wire
		// boundary, never inside the dispatch chain.
		AString jsonish = Strings.create("{\"key\":\"value\"}");

		ACell result = frameTools(RequestContext.of(ALICE_DID)).dispatch("v/test/ops/echo", jsonish);
		assertEquals(jsonish, result, "internal dispatch must not silently parse string inputs");
	}

	// ========== Pure function: parseConfigToolEntry ==========

	@Test
	public void testParseConfigToolEntryString() {
		AString[] parsed = ToolPalette.parseConfigToolEntry(Strings.create("v/ops/agent/create"));
		assertNotNull(parsed);
		assertEquals("v/ops/agent/create", parsed[0].toString());
		assertNull(parsed[1]); // no name override
		assertNull(parsed[2]); // no description override
	}

	@Test
	public void testParseConfigToolEntryMapFull() {
		ACell entry = Maps.of(
			"operation", "v/ops/http/get",
			"name", "fetch_url",
			"description", "Fetch a URL"
		);
		AString[] parsed = ToolPalette.parseConfigToolEntry(entry);
		assertNotNull(parsed);
		assertEquals("v/ops/http/get", parsed[0].toString());
		assertEquals("fetch_url", parsed[1].toString());
		assertEquals("Fetch a URL", parsed[2].toString());
	}

	@Test
	public void testParseConfigToolEntryMapMinimal() {
		ACell entry = Maps.of("operation", "v/ops/agent/list");
		AString[] parsed = ToolPalette.parseConfigToolEntry(entry);
		assertNotNull(parsed);
		assertEquals("v/ops/agent/list", parsed[0].toString());
		assertNull(parsed[1]);
		assertNull(parsed[2]);
	}

	@Test
	public void testParseConfigToolEntryMapMissingOperation() {
		ACell entry = Maps.of("name", "orphan_tool");
		assertNull(ToolPalette.parseConfigToolEntry(entry));
	}

	@Test
	public void testParseConfigToolEntryInvalidType() {
		assertNull(ToolPalette.parseConfigToolEntry(CVMLong.create(42)));
		assertNull(ToolPalette.parseConfigToolEntry(CVMBool.TRUE));
	}

	@Test
	public void testParseConfigToolEntryNull() {
		assertNull(ToolPalette.parseConfigToolEntry(null));
	}

	// ========== Pure function: deriveToolName ==========

	@Test
	public void testDeriveToolNameOverrideWins() {
		String name = ToolPalette.deriveToolName(
			Strings.create("my_tool"),
			Strings.create("asset_tool"),
			Strings.create("adapter:op"));
		assertEquals("my_tool", name);
	}

	@Test
	public void testDeriveToolNameAssetToolNameWins() {
		String name = ToolPalette.deriveToolName(
			null,
			Strings.create("asset_tool"),
			Strings.create("adapter:op"));
		assertEquals("asset_tool", name);
	}

	@Test
	public void testDeriveToolNameFallbackColonToUnderscore() {
		String name = ToolPalette.deriveToolName(
			null, null, Strings.create("agent:create"));
		assertEquals("agent_create", name);
	}

	@Test
	public void testDeriveToolNameFallbackSlashToUnderscore() {
		String name = ToolPalette.deriveToolName(
			null, null, Strings.create("did:venue:user/o/my-tool"));
		assertEquals("did_venue_user_o_my-tool", name);
	}

	@Test
	public void testDeriveToolNameNoSpecialChars() {
		String name = ToolPalette.deriveToolName(
			null, null, Strings.create("simple"));
		assertEquals("simple", name);
	}

	@Test
	public void testActivityLabelResolutionAndProviderProjection() {
		AMap<AString, ACell> explicit = Maps.of(
			Fields.NAME, "Asset name",
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, "test:echo",
				Fields.ACTIVITY_LABEL, "Checking status",
				Fields.INPUT, Maps.empty()));
		assertEquals(Strings.create("Checking status"),
			ToolPalette.activityLabel(explicit, "test_echo"));

		AMap<AString, ACell> named = explicit.assoc(Fields.OPERATION,
			Maps.of(Fields.ADAPTER, "test:echo", Fields.INPUT, Maps.empty()));
		assertEquals(Strings.create("Asset name"),
			ToolPalette.activityLabel(named, "test_echo"));
		assertEquals(Strings.create("test_echo"), ToolPalette.activityLabel(
			Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo")), "test_echo"));

		AMap<AString, ACell> provider = ToolPalette.operationToolDefinition(
			explicit, Strings.create("test_echo"), null);
		assertNull(provider.get(Fields.ACTIVITY_LABEL),
			"UI metadata must not enter the provider tool schema");
	}

	@Test
	public void testConfiguredAndDurableToolBindingsCarryActivityLabels() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		ToolPalette.Palette palette = ToolPalette.resolve(engine, ctx,
			Maps.of(Fields.TOOLS, Vectors.of("v/test/ops/echo")), java.util.Set.of());
		assertEquals("Echo Operation", palette.activityLabel("test_echo").toString());
		assertNull(RT.getIn(palette.tools().get(0), Fields.ACTIVITY_LABEL));

		AVector<ACell> bindings = ToolPalette.bindingsForOperations(engine, ctx,
			Vectors.of(Strings.create("v/test/ops/echo")));
		assertEquals("Echo Operation",
			RT.getIn(bindings.get(0), Fields.ACTIVITY_LABEL).toString());
		assertNull(RT.getIn(bindings.get(0), Fields.DEFINITION, Fields.ACTIVITY_LABEL));
	}

	@Test
	public void testAToolOnAnotherVenueIsFetchedOnlyWhenCalled() {
		// The other venue cannot be reached: had the palette fetched the tool,
		// it would be left out as unavailable.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AString elsewhere = Strings.create("did:web:tools.invalid/v/ops/json/merge");
		ToolPalette.Palette palette = ToolPalette.resolve(engine, ctx, Maps.of(Fields.TOOLS, Vectors.of(
			elsewhere, Maps.of(Fields.OPERATION, elsewhere, "name", "merge", "description", "Merges maps"))),
			java.util.Set.of());

		assertTrue(palette.unavailable().isEmpty(), palette.unavailable().toString());
		assertEquals(elsewhere, palette.operation("v_ops_json_merge"));
		assertEquals(elsewhere, palette.operation("merge"));
		assertEquals(Strings.create(ToolPalette.REMOTE_TOOL_DESCRIPTION.formatted(elsewhere)),
			RT.getIn(palette.tools().get(0), Fields.DESCRIPTION));
		assertEquals(Strings.create("Merges maps"), RT.getIn(palette.tools().get(1), Fields.DESCRIPTION));

		// The call fetches it, and its failure is the call's result.
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell result = adapter.dispatchTool("merge", Maps.empty(), elsewhere, ctx, 5000, false);
		assertNotNull(AbstractLLMAdapter.toolFailureMessage(result), String.valueOf(result));
	}

	// ========== Pure function: buildToolDefinition ==========

	@Test
	public void testBuildToolDefinitionWithSchema() {
		AMap<AString, ACell> schema = Maps.of(
			"type", "object",
			"properties", Maps.of("url", Maps.of("type", "string")),
			"required", Vectors.of("url")
		);
		AMap<AString, ACell> def = ToolPalette.buildToolDefinition(
			"fetch_url", Strings.create("Fetch a URL"), schema);

		assertEquals(Strings.create("fetch_url"), def.get(Strings.intern("name")));
		assertEquals(Strings.create("Fetch a URL"), def.get(Strings.intern("description")));
		assertSame(schema, def.get(Strings.intern("parameters")));
	}

	@Test
	public void testBuildToolDefinitionNullSchema() {
		AMap<AString, ACell> def = ToolPalette.buildToolDefinition(
			"my_tool", Strings.create("Does stuff"), null);

		assertEquals(Strings.create("my_tool"), def.get(Strings.intern("name")));
		// Should get default schema with type: "object"
		ACell params = def.get(Strings.intern("parameters"));
		assertNotNull(params);
		assertEquals(Strings.create("object"), RT.getIn(params, "type"));
	}

	@Test
	public void testBuildToolDefinitionNullDescription() {
		AMap<AString, ACell> schema = Maps.of("type", "object");
		AMap<AString, ACell> def = ToolPalette.buildToolDefinition("tool", null, schema);

		assertEquals(Strings.create("tool"), def.get(Strings.intern("name")));
		assertNull(def.get(Strings.intern("description")));
	}

	@Test
	public void testBuildToolDefinitionStringSchema() {
		// Non-map schema (e.g. a string) should get default object schema
		AMap<AString, ACell> def = ToolPalette.buildToolDefinition(
			"tool", null, Strings.create("bad-schema"));
		ACell params = def.get(Strings.intern("parameters"));
		assertEquals(Strings.create("object"), RT.getIn(params, "type"));
	}

	// ========== The task boundary: TaskTools ==========

	private static ToolCycleEngine.ToolCall completeCall(String result) {
		return new ToolCycleEngine.ToolCall(Strings.create("c1"), TaskTools.COMPLETE,
			Maps.of(Fields.RESULT, result), 0);
	}

	@Test
	public void testTaskMessageNoTasks() {
		assertNull(previewTasks(RequestContext.of(ALICE_DID), null).message());
		assertNull(previewTasks(null, Vectors.empty()).message());
		TaskTools.Tasks chat = previewTasks(RequestContext.of(ALICE_DID), Vectors.empty());
		var completed = chat.complete(completeCall("Yes, I'm here."), null);
		assertEquals(TaskTools.NO_TASK.formatted(TaskTools.COMPLETE), completed.result().toString());
		assertNull(completed.terminalStatus());
		var failed = chat.fail(new ToolCycleEngine.ToolCall(Strings.create("f1"), TaskTools.FAIL,
			Maps.of(Fields.ERROR, "no task"), 0), null);
		assertEquals(TaskTools.NO_TASK.formatted(TaskTools.FAIL), failed.result().toString());
		assertNull(failed.terminalStatus());
		var parked = chat.park(new ToolCycleEngine.ToolCall(Strings.create("p1"), TaskTools.PARK,
			Maps.of(Fields.DELAY, 1000L), 0));
		assertEquals(TaskTools.NO_TASK.formatted(TaskTools.PARK), parked.result().toString());
		assertFalse(chat.resolved(), "misusing a task control cannot settle unrelated work");
	}

	@Test
	public void testParkTaskNeedsAPositiveDelayAndIsNotTerminal() {
		// A park reads the venue's clock for when the task comes back
		TaskTools.Tasks preview = new TaskTools.Tasks(TestEngine.ENGINE, null,
			Vectors.of(Maps.of(Fields.JOB_ID, "aaa", Fields.INPUT, "later")),
			AbstractLLMAdapter.DEFAULT_TOOL_CALL_TIMEOUT_MS, true);
		for (ACell delay : new ACell[] {null, CVMLong.ZERO, Strings.create("soon")}) {
			var refused = preview.park(new ToolCycleEngine.ToolCall(Strings.create("p0"), TaskTools.PARK,
				(delay == null) ? Maps.empty() : Maps.of(Fields.DELAY, delay), 0));
			assertEquals("Error: " + covia.adapter.AgentAdapter.PARK_DELAY_REQUIRED, refused.result().toString());
		}
		assertTrue(preview.outstanding(), "a refused park leaves the task outstanding");

		var parked = preview.park(new ToolCycleEngine.ToolCall(Strings.create("p1"), TaskTools.PARK,
			Maps.of(Fields.DELAY, 60_000L), 0));
		assertNull(parked.terminalStatus(), "a park is not terminal: the turn carries on to a reply");
		assertTrue(parked.result().toString().startsWith(TaskTools.PARKED.split("%s")[0]));
		assertFalse(preview.resolved(), "a parked task stays open");
		assertFalse(preview.outstanding(), "but it is no longer the agent's to settle this cycle");
		assertNull(preview.message(), "the parked task leaves the outstanding-task message");
	}

	@Test
	public void testTaskMessageOmitsResolvedTasks() {
		AVector<ACell> tasks = Vectors.of(
			Maps.of(Fields.JOB_ID, "aaa", Fields.INPUT, "done-task"),
			Maps.of(Fields.JOB_ID, "bbb", Fields.INPUT, "pending-task"));
		TaskTools.Tasks preview = previewTasks(null, tasks);
		assertTrue(preview.outstanding());
		assertEquals(TaskTools.NAMES.size(), TaskTools.offered(null, tasks).count(),
			"a cycle carrying tasks offers the task tools, even to an agent that takes none");
		String all = RT.ensureString(preview.message().get(Strings.intern("content"))).toString();
		assertTrue(all.contains("aaa") && all.contains("bbb") && all.contains("[Tasks assigned to you]"), all);

		// The first outstanding task resolves (no task id on the context); the message drops it.
		ToolCycleEngine.ToolOutcome outcome = preview.complete(completeCall("done"), null);
		assertEquals("complete", outcome.terminalStatus());
		assertEquals(Strings.create("done"), outcome.terminalValue());
		AMap<AString, ACell> msg = preview.message();
		assertEquals(Strings.create("user"), msg.get(Strings.intern("role")));
		String content = RT.ensureString(msg.get(Strings.intern("content"))).toString();
		assertTrue(content.contains("bbb"), "Should mention outstanding task bbb");
		assertFalse(content.contains("aaa"), "Should not mention resolved task aaa");
		assertTrue(content.contains("complete_task"), "Should instruct to use complete_task");

		// All resolved: no task tail, but the cycle's palette stays as it began.
		preview.complete(completeCall("also done"), null);
		assertNull(preview.message());
		assertEquals(TaskTools.DEFINITIONS, TaskTools.offered(null, tasks));
	}

	@Test
	public void testTaskResolutionPromotesIntoTheOutput() {
		AVector<ACell> tasks = Vectors.of(Maps.of(Fields.JOB_ID, "job1", Fields.INPUT, "task"));
		TaskTools.Tasks preview = previewTasks(RequestContext.of(ALICE_DID), tasks);
		assertFalse(preview.resolved());
		AMap<AString, ACell> chat = Maps.of(Fields.RESPONSE, "Done.");
		assertSame(chat, preview.promote(chat), "nothing resolved: the output stands");

		preview.complete(completeCall("result1"), null);
		assertTrue(preview.resolved());
		assertEquals(Strings.create("result1"), RT.getIn(preview.results(), "job1", Fields.OUTPUT));
		assertEquals(Strings.create("result1"), preview.promote(chat).get(Fields.RESPONSE),
			"the structured result is the authoritative answer");

		// A failure replaces the response with the error.
		TaskTools.Tasks failing = previewTasks(RequestContext.of(ALICE_DID), tasks);
		failing.fail(new ToolCycleEngine.ToolCall(Strings.create("f1"), TaskTools.FAIL,
			Maps.of(Fields.ERROR, "reason"), 0), null);
		AMap<AString, ACell> failed = failing.promote(chat);
		assertEquals(Strings.create("reason"), failed.get(Fields.ERROR));
		assertNull(failed.get(Fields.RESPONSE));
	}

	// ========== Integration: buildConfigTools with engine ==========

	@Test
	public void testBuildConfigToolsStringEntries() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		AVector<ACell> toolsVec = Vectors.of(
			(ACell) Strings.create("v/ops/agent/create"),
			(ACell) Strings.create("v/ops/agent/list")
		);

		// Use reflection-free approach: call processChat with tools in config
		// and verify the tools are present by checking configToolMap
		// Actually, buildConfigTools is private — but we can test via processChat
		// and check output state. However, the refactored pure helpers cover
		// the logic. Let's test the integration path instead.

		// Create agent with custom tools config, call processChat, verify it works
		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"tools", Vectors.of("v/ops/agent/create", "v/ops/agent/list")
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "custom-tools-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
		// Should complete without error — tools resolved successfully
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertEquals("test", response.toString());
	}

	@Test
	public void testBuildConfigToolsMapEntries() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"tools", Vectors.of(
				Maps.of("operation", "v/ops/agent/create",
					"name", "make_agent",
					"description", "Create a new agent")
			)
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "map-tools-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertEquals("test", response.toString());
	}

	@Test
	public void testBuildConfigToolsMixedEntries() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"tools", Vectors.of(
				"v/ops/agent/create",
				Maps.of("operation", "v/ops/covia/read", "name", "read_data"),
				"v/ops/agent/list"
			)
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "mixed-tools-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
	}

	@Test
	public void testDefaultToolsFalse() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"defaultTools", CVMBool.FALSE
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "no-defaults-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
		AString response = RT.ensureString(RT.getIn(output, Fields.RESPONSE));
		assertEquals("test", response.toString());
	}

	@Test
	public void testDefaultToolsFalseWithCustomTools() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"defaultTools", CVMBool.FALSE,
			"tools", Vectors.of("v/ops/agent/create")
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "custom-only-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
	}

	@Test
	public void testToolCallingDisabledPersistsEmptyManifest() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"tools", Vectors.of("v/ops/agent/create"),
			"modelProfile", Maps.of("options",
				Maps.of("toolCalling", CVMBool.FALSE)));

		ACell output = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "no-tool-calling-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))));
		ACell rendered = RT.getIn(output, Fields.FRAMES, CVMLong.ZERO,
			GoalTreeContext.K_RENDERED_CONTEXT);

		assertEquals(0, RT.ensureVector(RT.getIn(rendered, Fields.TOOLS)).count());
		assertEquals(CVMLong.ZERO, RT.getIn(rendered, "baseToolStart"));
		assertEquals(CVMLong.ZERO, RT.getIn(rendered, "baseToolEnd"));
	}

	@Test
	public void testInvalidToolEntrySkipped() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");

		// Include invalid entries (number, bool) — should be skipped gracefully
		ACell config = Maps.of(
			"llmOperation", "v/test/ops/llm",
			"tools", Vectors.of(
				CVMLong.create(42),       // invalid
				"v/ops/agent/create",           // valid
				CVMBool.TRUE,             // invalid
				"nonexistent:operation"   // valid format but won't resolve
			)
		);

		ACell input = Maps.of(
			Fields.AGENT_ID, "invalid-tools-agent",
			Agent.KEY_CONFIG, config,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "test"))
		);

		// Should not throw — invalid entries silently skipped
		ACell output = step(adapter,RequestContext.of(ALICE_DID), input);
		assertNotNull(output);
	}

	// ========== Helper ==========

	private void createTestAgent(String name) {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, name,
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
	}

	// ========== Context load/unload tests ==========

	@Test public void testContextLoadHandler() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID));
		assertEquals(0, tools.loads().count());

		ACell result = call(tools, HarnessTools.CONTEXT_LOAD,
			Maps.of("path", "w/docs/rules", "budget", 1000L, "label", "Policy Rules"));
		assertTrue(result.toString().contains("loaded"));
		assertEquals(1, tools.loads().count());
		assertNotNull(tools.loads().get(Strings.create("w/docs/rules")));
	}

	@Test public void testContextLoadDefaultBudget() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID));
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/test"));

		AMap<AString, ACell> meta = (AMap<AString, ACell>) tools.loads().get(Strings.create("w/test"));
		assertEquals(500L, ((CVMLong) meta.get(Strings.create("budget"))).longValue());
	}

	@Test public void testContextLoadBudgetClamped() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID));

		// Over max
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/big", "budget", 99999L));
		AMap<AString, ACell> meta = (AMap<AString, ACell>) tools.loads().get(Strings.create("w/big"));
		assertEquals(10_000L, ((CVMLong) meta.get(Strings.create("budget"))).longValue());

		// Under min
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/tiny", "budget", 10L));
		AMap<AString, ACell> meta2 = (AMap<AString, ACell>) tools.loads().get(Strings.create("w/tiny"));
		assertEquals(256L, ((CVMLong) meta2.get(Strings.create("budget"))).longValue());
	}

	@Test public void testContextLoadOverwritesSamePath() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID));
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/data", "budget", 500L, "label", "first"));
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/data", "budget", 1000L, "label", "second"));

		assertEquals(1, tools.loads().count());
		AMap<AString, ACell> meta = (AMap<AString, ACell>) tools.loads().get(Strings.create("w/data"));
		assertEquals(1000L, ((CVMLong) meta.get(Strings.create("budget"))).longValue());
		assertEquals("second", meta.get(Strings.create("label")).toString());
	}

	@Test public void testContextUnloadHandler() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID));
		call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/data"));
		assertEquals(1, tools.loads().count());

		ACell result = call(tools, HarnessTools.CONTEXT_UNLOAD, Maps.of("path", "w/data"));
		assertTrue(result.toString().contains("unloaded"));
		assertEquals(0, tools.loads().count());
	}

	@Test public void testContextLoadRejectsPathOutsideAgentScope() throws Exception {
		FrameTools tools = frameTools(RequestContext.of(ALICE_DID).withCaps(Vectors.empty()));

		ACell result = call(tools, HarnessTools.CONTEXT_LOAD, Maps.of("path", "w/private"));

		assertTrue(result.toString().contains("crud/read"), result.toString());
		assertEquals(0, tools.loads().count(),
			"a denied path must not be persisted for a later unscoped render");
	}

	@Test public void testContextUnloadNotFound() throws Exception {
		ACell result = call(frameTools(null), HarnessTools.CONTEXT_UNLOAD, Maps.of("path", "w/missing"));
		assertTrue(result.toString().contains("Error"));
	}

	// ========== Context scope chain (#142) ==========

	/** context_unload cannot hide operator-pinned context. */
	@Test public void testUnloadRejectsConfigLoad() throws Exception {
		FrameTools tools = frameTools("llmagent", RequestContext.of(ALICE_DID), Maps.empty(),
			Maps.of(Strings.create("w/pinned"), Maps.of(Strings.create("budget"), CVMLong.create(400))));

		ACell result = call(tools, HarnessTools.CONTEXT_UNLOAD, Maps.of("path", "w/pinned"));
		assertTrue(result.toString().contains("w/pinned"), "result: " + result);
		assertEquals(0, tools.loads().count(), "no masking tombstone is written");
		assertNotNull(ContextChain.effective(tools.outerLoads, tools.loads())
			.get(Strings.create("w/pinned")), "the pinned value remains visible");
	}

	/** Direct invocation carries dynamic loads in the returned root frame. */
	@Test public void testProcessChatReturnsFrameLoads() {
		LLMAgentAdapter adapter = (LLMAgentAdapter) engine.getAdapter("llmagent");
		AMap<AString, ACell> tier = Maps.of(Strings.create("w/notes"),
			Maps.of(Strings.create("budget"), CVMLong.create(300)));

		ACell withSession = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "loads-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.SESSION, Maps.of(Fields.SESSION_ID, Strings.create("aa00"), Fields.LOADS, tier),
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hi"))));
		assertEquals(tier, RT.getIn(withSession,
			Fields.FRAMES, CVMLong.ZERO, Fields.LOADS));
		assertNull(RT.getIn(withSession, Fields.LOADS),
			"the obsolete session-level projection is not emitted");

		ACell withoutSession = step(adapter,RequestContext.of(ALICE_DID), Maps.of(
			Fields.AGENT_ID, "loads-agent",
			Agent.KEY_CONFIG, TEST_CONFIG,
			Fields.MESSAGES, Vectors.of(Maps.of("content", "hi"))));
		assertNull(RT.getIn(withoutSession, Fields.LOADS));
	}

	// ========== Wrong-runtime harness tool calls fail diagnosably (#143) ==========

	/**
	 * A call to another runtime's harness tool is a normal runtime tool failure —
	 * but the error must name the actual reason ("goaltree harness tool"), not the
	 * generic "cannot resolve operation" a catalog miss produces. The tool result
	 * is the agent-visible surface; venue logs are not.
	 */
	@Test
	public void testWrongRuntimeHarnessToolFailsDiagnosably() throws Exception {
		FrameTools llmagent = frameTools(RequestContext.of(ALICE_DID));

		String msg = RT.ensureString(call(llmagent, "subgoal", Maps.empty())).toString();
		assertTrue(msg.startsWith("Error:"), msg);
		assertTrue(msg.contains("goaltree"), msg);
		assertTrue(msg.contains("llmagent"), msg);

		// A runtime's own harness tool, offered, is told to be called directly
		// when it comes through invoke_tool. Every llmagent harness name is
		// also goaltree's: the shared tools and the task tools.
		assertEquals(Strings.create("Error: "
				+ String.format(AbstractLLMAdapter.CALL_HARNESS_DIRECTLY, HarnessTools.CONTEXT_LOAD)),
			call(llmagent, HarnessTools.INVOKE_TOOL, Maps.of("name", HarnessTools.CONTEXT_LOAD)));
		FrameTools goaltree = frameTools("goaltree", RequestContext.of(ALICE_DID), Maps.empty(), null);
		assertEquals(Strings.create("Error: "
				+ String.format(AbstractLLMAdapter.CALL_HARNESS_DIRECTLY, TaskTools.COMPLETE)),
			call(goaltree, HarnessTools.INVOKE_TOOL, Maps.of("name", TaskTools.COMPLETE)));

		// A genuinely unknown name is neither a tool nor an operation reference.
		assertEquals(Strings.create("Error: " + HarnessTools.noSuchTool("no_such_tool_xyz", llmagent.offered)),
			call(llmagent, "no_such_tool_xyz", Maps.empty()));
	}

	/**
	 * A tool refused by a rule, whatever the caller holds (a
	 * {@code ForbiddenException}, which is an {@code AuthException}), is an
	 * ordinary tool failure: the model is given the refusal's reason, as for
	 * any other refusal (ERRORS.md, AGENT_LOOP.md).
	 */
	@Test
	public void testToolRefusedByARuleGivesTheModelItsReason() throws Exception {
		FrameTools llmagent = frameTools(RequestContext.of(ALICE_DID));
		assertEquals(Strings.create("Error: " + String.format(covia.adapter.CoviaAdapter.NOT_WRITABLE, "g")),
			call(llmagent, "v/ops/covia/write", Maps.of("path", "g/probe", "value", 1)));
	}

	// ========== agent:context includes loads-derived exchanges (#418) ==========

	@Test
	public void testContextIncludesVolatileLoadExchanges() {
		// A watched config.loads op entry appends its first observation to the
		// local preview frame; agent:context must show the exchange too (#418) —
		// not merely report the entry resolved.
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "loads-context-agent",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm",
				"loads", Maps.of("now", Maps.of(
					"op", "v/test/ops/echo",
					"input", Maps.of("ping", "pong-418"),
					"budget", 2000,
					"label", "now")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AMap<AString, ACell> context = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "loads-context-agent", Fields.MESSAGE, "what is the time?"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		AVector<ACell> messages = RT.ensureVector(context.get(Fields.MESSAGES));
		assertTrue(messages != null && messages.toString().contains("pong-418"),
			"the watched op load's exchange must be in the inspected messages: " + messages);
	}
}
