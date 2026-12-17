package covia.adapter.agent;

import static org.junit.jupiter.api.Assertions.*;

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
import convex.core.lang.RT;
import covia.adapter.AgentAdapter;
import covia.adapter.TestAdapter;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.RequestContext;
import covia.venue.Session;
import covia.venue.TestEngine;

/**
 * A session's own model: set as the session is created or later, it is the
 * model that session's cycles, queries and inspection use, while the agent's
 * other sessions keep the agent's; removing it brings back the agent's.
 */
public class SessionModelTest {

	private static final AString AGENT = Strings.create("session-model");
	/** A second level-3 operation: with no model, it replies with text. */
	private static final AString OTHER_LLM = Strings.create("v/test/ops/failllm");

	private final Engine engine = TestEngine.ENGINE;
	private RequestContext owner;

	@BeforeEach
	public void setup(TestInfo info) {
		owner = RequestContext.of(TestEngine.uniqueDID(info));
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat",
				Models.K_LLM_OPERATION, "v/test/ops/llm", Models.K_MODEL, "agent-model")), owner).awaitResult(5000);
	}

	private Agent agent() {
		return engine.getVenueState().users().user(owner.getUserDID()).agent(AGENT);
	}

	/** Chats in a new session, created with {@code settings} when given; returns its id. */
	private Blob newSession(AMap<AString, ACell> settings) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, AGENT, Fields.MESSAGE, "hello");
		if (settings != null) input = input.assoc(AgentAdapter.K_SESSION_CONFIG, settings);
		ACell reply = engine.jobs().invokeOperation("v/ops/agent/chat", input, owner).awaitResult(10_000);
		Blob sid = (Blob) RT.getIn(reply, Fields.SESSION_ID);
		assertNotNull(sid, "the chat named its session: " + reply);
		return sid;
	}

	/** Chats once more in session {@code sid}; returns the inference its cycle made. */
	private AMap<AString, ACell> chatIn(Blob sid) {
		engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.SESSION_ID, sid.toHexString(), Fields.MESSAGE, "again"), owner).awaitResult(10_000);
		return lastInference();
	}

	/** The first inference of the agent's latest cycle. */
	private AMap<AString, ACell> lastInference() {
		AVector<ACell> timeline = agent().getTimeline();
		AVector<ACell> inferences = RT.ensureVector(RT.getIn(timeline.get(timeline.count() - 1), Fields.INFERENCES));
		return RT.ensureMap(inferences.get(0));
	}

	/** Changes session {@code sid}'s own settings by {@code set} and {@code remove}; returns the Job, finished. */
	private Job updateSession(Blob sid, AMap<AString, ACell> change) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/update-session", change.assoc(Fields.AGENT_ID, AGENT)
			.assoc(Fields.SESSION_ID, Strings.create(sid.toHexString())), owner);
		try { job.awaitResult(5000); } catch (covia.exception.JobFailedException e) { /* inspected by the caller */ }
		return job;
	}

	@Test
	public void testEachSessionRunsOnItsOwnModel() {
		Blob plain = newSession(null);
		assertEquals(Strings.create("agent-model"), lastInference().get(Models.K_MODEL));
		Blob own = newSession(Maps.of(Models.K_MODEL, "session-model"));
		assertEquals(Strings.create("session-model"), lastInference().get(Models.K_MODEL), "created with its own model");
		assertEquals(Strings.create("agent-model"), chatIn(plain).get(Models.K_MODEL), "the other session keeps the agent's");

		// Another operation: the agent's model, written for its own, does not follow.
		Job switched = updateSession(own, Maps.of(Fields.SET, Maps.of(Models.K_LLM_OPERATION, OTHER_LLM),
			Fields.REMOVE, Vectors.of(Models.K_MODEL)));
		assertEquals(Status.COMPLETE, switched.getStatus(), switched.getErrorMessage());
		AMap<AString, ACell> inference = chatIn(own);
		assertEquals(OTHER_LLM, inference.get(Fields.OP));
		assertNull(inference.get(Models.K_MODEL), "the agent's model is not the other operation's: " + inference);
		AMap<AString, ACell> rendered = RT.ensureMap(RT.getIn(Session.rootFrame(agent().session(own).getRecord()),
			"renderedContext", "sourceConfig"));
		assertEquals(OTHER_LLM, rendered.get(Models.K_LLM_OPERATION), "the cached prompt was rendered again for it");

		// Removing it brings back the agent's.
		assertEquals(Status.COMPLETE, updateSession(own, Maps.of(Fields.REMOVE, Vectors.of(Models.K_LLM_OPERATION))).getStatus());
		inference = chatIn(own);
		assertEquals(Strings.create("v/test/ops/llm"), inference.get(Fields.OP));
		assertEquals(Strings.create("agent-model"), inference.get(Models.K_MODEL));
	}

	@Test
	public void testQueryAndInspectionUseTheSessionsModel() {
		Blob own = newSession(Maps.of(Models.K_MODEL, "session-model"));
		AMap<AString, ACell> query = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/query", Maps.of(
			Fields.AGENT_ID, AGENT, Fields.SESSION_ID, own.toHexString(), Fields.MESSAGE, "which?",
			"includeSteps", true), owner).awaitResult(10_000));
		assertEquals(Strings.create("session-model"), RT.getIn(query, "steps", 0, Models.K_MODEL), "query: " + query);

		AMap<AString, ACell> context = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context", Maps.of(
			Fields.AGENT_ID, AGENT, Fields.SESSION_ID, own.toHexString(), Fields.MESSAGE, "hello"), owner).awaitResult(5000));
		assertEquals(Strings.create("session-model"), RT.getIn(context, Models.K_MODEL), "context: " + context);
	}

	/** Chats in session {@code sid}; returns the Job, finished. */
	private Job chatJob(Blob sid) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.SESSION_ID, sid.toHexString(), Fields.MESSAGE, "again"), owner);
		try { job.awaitResult(10_000); } catch (covia.exception.JobFailedException e) { /* inspected by the caller */ }
		return job;
	}

	/**
	 * A session's own model that cannot be used, whether its operation does
	 * not resolve or its calls fail with the setup's fault, fails that
	 * session's work as each message is taken, one cycle each, and leaves the
	 * agent running its other sessions on its own model.
	 */
	@Test
	public void testAnUnusableSessionModelFailsOnlyThatSession() {
		Blob plain = newSession(null);
		Blob unresolved = newSession(null);
		Blob unavailable = newSession(null);
		assertEquals(Status.COMPLETE, updateSession(unresolved,
			Maps.of(Fields.SET, Maps.of(Models.K_LLM_OPERATION, "v/test/ops/no-such-llm"))).getStatus());
		assertEquals(Status.COMPLETE, updateSession(unavailable,
			Maps.of(Fields.SET, Maps.of(Models.K_LLM_OPERATION, OTHER_LLM, Models.K_MODEL, "unavailable"))).getStatus());
		for (Blob broken : new Blob[] {unresolved, unavailable}) {
			long cycles = agent().getTimeline().count();
			Job failed = chatJob(broken);
			assertEquals(Status.FAILED, failed.getStatus(), "the session's chat fails: " + failed.getData());
			assertEquals(Status.FAILED, chatJob(broken).getStatus(), "and its next");
			assertEquals(cycles + 2, agent().getTimeline().count(), "one cycle each, no retries");
			assertNotEquals(Agent.SUSPENDED, agent().getStatus(), "the agent is not suspended: " + failed.getErrorMessage());
			assertEquals(Strings.create("agent-model"), chatIn(plain).get(Models.K_MODEL), "its other sessions carry on");
		}
	}

	/** The agent's own model that cannot be used still suspends the agent, from a session that runs on it. */
	@Test
	public void testAnUnusableAgentModelStillSuspendsTheAgent() {
		Blob plain = newSession(null);
		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.CONFIG, Maps.of(Models.K_LLM_OPERATION, "v/test/ops/no-such-llm")), owner).awaitResult(5000);
		assertEquals(Status.FAILED, chatJob(plain).getStatus());
		assertEquals(Agent.SUSPENDED, agent().getStatus(), "the agent is suspended before its caller hears");
	}

	/**
	 * The call the agent's model received for a chat in a new session with
	 * {@code settings}, if any, as the test LLM reports it.
	 */
	private AMap<AString, ACell> reportedCall(AMap<AString, ACell> settings) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, AGENT, Fields.MESSAGE, TestAdapter.LLM_REPORT);
		if (settings != null) input = input.assoc(AgentAdapter.K_SESSION_CONFIG, settings);
		ACell reply = engine.jobs().invokeOperation("v/ops/agent/chat", input, owner).awaitResult(10_000);
		AString content = RT.ensureString(RT.getIn(reply, Fields.RESPONSE));
		assertNotNull(content, "the chat replied: " + reply);
		return RT.ensureMap(convex.core.util.JSON.parse(content.toString()));
	}

	private void updateAgent(AMap<AString, ACell> config) {
		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.CONFIG, config), owner).awaitResult(5000);
	}

	/**
	 * The agent's own config takes what its owner gives, as given: the model
	 * it names is called, a null clears it so the operation's default model is
	 * called, and one update can name the operation and the model together.
	 */
	@Test
	public void testAgentUpdateTakesOperationAndModelAsGiven() {
		assertEquals(Strings.create("agent-model"), reportedCall(null).get(Models.K_MODEL));

		updateAgent(Maps.of(Models.K_MODEL, null));
		assertEquals(Strings.create(TestAdapter.TEST_DEFAULT_MODEL), reportedCall(null).get(Models.K_MODEL),
			"cleared, the operation's default applies");

		updateAgent(Maps.of(Models.K_LLM_OPERATION, "v/test/ops/llm", Models.K_MODEL, "named"));
		assertEquals(Strings.create("named"), reportedCall(null).get(Models.K_MODEL));
	}

	/**
	 * A model asset calls its own model through its provider, for the agent
	 * and for a session that names it, which does not inherit the agent's model.
	 */
	@Test
	public void testAModelAssetCallsItsModel() {
		AString other = Strings.create(TestAdapter.TEST_OTHER_MODEL);
		AString asset = Strings.create("v/test/models/" + TestAdapter.TEST_OTHER_MODEL);
		assertEquals(other, reportedCall(Maps.of(Models.K_LLM_OPERATION, asset)).get(Models.K_MODEL),
			"a session naming the model asset");
		assertEquals(Strings.create("agent-model"), reportedCall(null).get(Models.K_MODEL),
			"the agent's other sessions keep its model");

		updateAgent(Maps.of(Models.K_LLM_OPERATION, asset, Models.K_MODEL, null));
		assertEquals(other, reportedCall(null).get(Models.K_MODEL), "the agent on the model asset");
	}

	@Test
	public void testASessionModelIsValidatedAsTheAgentsIs() {
		Job refused = engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(Fields.AGENT_ID, AGENT,
			Fields.MESSAGE, "hello", AgentAdapter.K_SESSION_CONFIG, Maps.of(Models.K_LLM_OPERATION, 42)), owner);
		assertThrows(covia.exception.JobFailedException.class, () -> refused.awaitResult(5000));
		assertTrue(refused.getErrorMessage().contains("llmOperation"), "refused as the session is created: "
			+ refused.getErrorMessage());

		Blob own = newSession(null);
		Job later = updateSession(own, Maps.of(Fields.SET, Maps.of(Models.K_LLM_OPERATION, 42)));
		assertTrue(later.getErrorMessage().contains("llmOperation"), "and later: " + later.getErrorMessage());
		assertEquals(Session.UNKNOWN_SETTING.formatted("caps", covia.utils.NearestNames.hint("caps", Session.SETTINGS),
			String.join(", ", Session.SETTINGS)), updateSession(own, Maps.of(Fields.SET, Maps.of("caps", "unrestricted"))).getErrorMessage(),
			"a session cannot widen what the agent may do");
	}
}
