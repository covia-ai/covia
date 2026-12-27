package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.hitl.Hitl;
import covia.venue.Agent;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * A wake that comes after a run has already taken what it was for runs nothing
 * (AGENT_LOOP.md §4.6). Every wake here comes that late: the adapter wakes the
 * agent, waits for the run to end, then wakes it for the caller.
 */
public class LateWakeTest {

	private static final long T = 10_000;
	private static final AString OWNER = Strings.create("did:test:late-wake");
	private static final RequestContext ctx = RequestContext.of(OWNER);

	private Engine engine;

	@BeforeEach
	public void start() {
		engine = Engine.createTemp(Maps.empty());
		Engine.addDemoAssets(engine);
		engine.registerAdapter(new AgentAdapter() {
			@Override public CompletableFuture<ACell> wakeAgent(AString owner, AString agentId) {
				CompletableFuture<ACell> run = super.wakeAgent(owner, agentId);
				if (run != null) run.join();
				return super.wakeAgent(owner, agentId);
			}
		});
		engine.getVenueState().users().ensure(OWNER);
	}

	@AfterEach
	public void stop() { engine.close(); }

	private Agent create(String agentId, String transition) {
		run("create", Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(Fields.OPERATION, transition,
			"llmOperation", "v/test/ops/llm", "acceptTasks", true, "caps", Config.UNRESTRICTED)));
		return engine.getVenueState().users().user(OWNER).agent(agentId);
	}

	private ACell run(String op, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation("v/ops/agent/" + op, input, ctx).awaitResult(T);
	}

	@Test
	public void aChatRunsItsAgentOnce() {
		Agent agent = create("chatty", "v/ops/llmagent/chat");
		run("chat", Maps.of(Fields.AGENT_ID, "chatty", Fields.MESSAGE, "hello"));
		assertEquals(1, agent.getTimeline().count());
	}

	@Test
	public void anAnswerRunsTheAgentThatAskedOnce() {
		Agent agent = create("asker", "v/test/ops/askhuman");
		Job job = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "asker", Fields.INPUT, Maps.of("ask", "decide for me")), ctx);
		answer(agent);
		job.awaitResult(T);
		assertEquals(2, agent.getTimeline().count(), "once to ask and once on the answer");
	}

	/** A trigger asks for a run, and is satisfied by one that ended before the trigger could join it. */
	@Test
	public void aTriggerRunsItsAgentOnce() {
		Agent agent = create("triggered", "v/ops/llmagent/chat");
		ACell result = run("trigger", Maps.of(Fields.AGENT_ID, "triggered"));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));
		assertEquals(1, agent.getTimeline().count());
	}

	private void answer(Agent agent) {
		String ask = agent.getPending().entryAt(0).getKey().toHexString();
		engine.jobs().invokeOperation("v/ops/hitl/respond",
			Hitl.answer(ask).answer("next", "carry on").build(), ctx).awaitResult(T);
	}
}
