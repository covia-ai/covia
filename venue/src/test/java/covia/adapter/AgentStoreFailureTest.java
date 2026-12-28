package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.StoreException;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.Config;
import covia.venue.CoviaApplication;
import covia.venue.DrivenClock;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.VenueClock;

/**
 * The venue's store failing once around an agent's cycle, rather than in what
 * the cycle runs: the agent neither stops nor does the cycle's work twice
 * (AGENT_LOOP.md §3.4).
 */
class AgentStoreFailureTest {

	/** A driven clock that fails the next time the named method asks it the time. */
	private static final class FailingClock implements VenueClock {
		final DrivenClock time = DrivenClock.at(Instant.now());
		final AtomicReference<String> failIn = new AtomicReference<>();

		@Override public CVMLong get() {
			String method = failIn.get();
			if (method != null && StackWalker.getInstance().walk(frames ->
					frames.anyMatch(frame -> frame.getMethodName().equals(method))) && failIn.compareAndSet(method, null)) {
				throw new StoreException("injected failure");
			}
			return time.get();
		}

		@Override public Future<?> schedule(long delayMillis, Runnable task) {
			return time.schedule(delayMillis, task);
		}
	}

	private final FailingClock clock = new FailingClock();
	private CoviaApplication application;
	private Engine engine;
	private RequestContext owner;

	@BeforeEach
	void launch() throws Exception {
		application = TestEngine.application(clock);
		engine = application.mount(AKeyPair.generate(),
			new Config(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true)))).launch();
		AString did = TestEngine.uniqueDID("agent-store-failure");
		engine.getVenueState().users().ensure(did);
		owner = RequestContext.of(did);
	}

	@AfterEach
	void close() {
		application.close();
	}

	private ACell run(String operation, ACell input) {
		return engine.jobs().invokeOperation(operation, input, owner).awaitResult(10_000);
	}

	@Test
	void aFailureTakingACyclesInputIsTriedAgain() throws Exception {
		oneRequestRunsOnceDespiteAFailureIn("beginCycle");
	}

	@Test
	void aFailureMergingACyclesResultIsTriedAgain() throws Exception {
		oneRequestRunsOnceDespiteAFailureIn("mergeRunResult");
	}

	@Test
	void aFailureWakingAnAgentIsTriedAgain() throws Exception {
		oneRequestRunsOnceDespiteAFailureIn("launchLoop");
	}

	private void oneRequestRunsOnceDespiteAFailureIn(String step) throws Exception {
		run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "steady", Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/test/ops/taskllm", "model", "complete",
			"acceptTasks", true)));
		clock.failIn.set(step);
		Job job = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "steady", Fields.INPUT, "go"), owner);
		job.awaitResult(10_000);
		assertNull(clock.failIn.get(), step + " met the failure");
		assertEquals(Status.COMPLETE, job.getStatus());

		Agent agent = engine.getAgent(owner.getUserDID(), convex.core.data.Strings.create("steady"));
		assertEquals(Agent.SLEEPING, ((AgentAdapter) engine.getAdapter("agent"))
			.awaitRunFinished(agent.getAgentId(), owner, 10_000));
		assertEquals(0, agent.getTasks().count());
		assertEquals(1, agent.getTimeline().count(), "the cycle ran once");
	}
}
