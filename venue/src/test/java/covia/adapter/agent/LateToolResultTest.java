package covia.adapter.agent;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.TestAdapter;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.venue.Agent;
import covia.venue.Task;
import covia.venue.AgentWatch;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.User;

/**
 * A tool call that outlives its agent's {@code toolCallTimeoutMs} (#607): the
 * model is told the recorded job it runs as, and when it ends its outcome
 * reaches the task whose cycle made the call as its next input, or else the
 * asking session as a message, after a restart too.
 * {@code v/test/ops/hold} finishes only when the test releases its gate. The
 * default tests answer a call as one past its limit directly
 * ({@link AbstractLLMAdapter#stillRunning}) or track it by hand, so none
 * waits; the one test that the limit itself reaches {@code stillRunning}
 * waits out its 1 s minimum and is an integration test.
 */
public class LateToolResultTest {

	private static final String HOLD = "v/test/ops/hold";
	private static final long LIMIT_MS = 1000;
	private static final Pattern JOB_NAMED = Pattern.compile("running as job (0x[0-9a-f]+)\\.");
	/** The call a test tracks by hand, as a model would have made it. */
	private static final String PARKED_CALL_ID = "call-parked";
	private static final String PARKED_TOOL = "slow_tool";

	private final Engine engine = TestEngine.ENGINE;

	private static AMap<AString, ACell> holdCall(String id, String gate, String key, String value) {
		return Maps.of("id", id, "name", HOLD, "arguments", Maps.of("gate", gate, key, value));
	}

	/** The job a still-running result names. */
	private static String jobNamed(ACell result) {
		Matcher m = JOB_NAMED.matcher(String.valueOf(result));
		assertTrue(m.find(), "the result names a job: " + result);
		return m.group(1);
	}

	private static void createAgent(Engine e, RequestContext owner, String agentId, String llm, ACell... extra) {
		AMap<AString, ACell> config = Maps.of(
			Fields.OPERATION, "v/ops/llmagent/chat",
			"llmOperation", llm,
			AbstractLLMAdapter.K_TOOL_CALL_TIMEOUT_MS, LIMIT_MS);
		for (int i = 0; i < extra.length; i += 2) config = config.assoc((AString) extra[i], extra[i + 1]);
		e.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, agentId,
			Fields.CONFIG, TestEngine.unrestricted(config)), owner).awaitResult(5000);
	}

	private static String conversation(Agent agent, Blob sid) {
		return GoalTreeContext.activeConversation(RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO))).toString();
	}

	/**
	 * Calls that outlive the limit, end to end: the timer answers each with
	 * the job it is still running as, and when they end each outcome reaches
	 * the asking session, as the tool result exchange the agent's profile asks
	 * for. Waits out the real 1 s limit.
	 */
	@IntegrationTest
	@Test
	public void aCallPastItsLimitDeliversItsOutcomeToTheSession(TestInfo info) {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createAgent(engine, owner, "late-step", "v/test/ops/llm", Models.K_MODEL_PROFILE,
			Maps.of(Models.K_OPTIONS, Maps.of(AbstractLLMAdapter.OPT_LATE_TOOL_RESULTS,
				AbstractLLMAdapter.LATE_RESULTS_TOOL)));
		User user = engine.getVenueState().users().user(did);
		Agent agent = user.agent("late-step");
		Blob sid = Blob.fromHex("1a7e00001a7e00001a7e00001a7e0000");
		agent.sessions().create(sid, did, null);

		String okGate = "late-ok-" + did;
		String badGate = "late-bad-" + did;
		String okJob;
		String badJob;
		try (TestAdapter.TestGate ok = TestAdapter.createGate(okGate);
				TestAdapter.TestGate bad = TestAdapter.createGate(badGate);
				AgentWatch watch = AgentWatch.open(engine, did, "late-step")) {
			// Both calls run together, so the step pays the limit once.
			AMap<AString, ACell> stepped = RT.ensureMap(engine.jobs().invokeOperation(
				"v/ops/agent/step", Maps.of(
					Fields.AGENT_ID, "late-step",
					Fields.SESSION_ID, sid.toHexString(),
					"assistant", Maps.of("toolCalls", Vectors.of(
						holdCall("c-ok", okGate, "result", "finished-late"),
						holdCall("c-bad", badGate, "error", "broke-late")))),
				owner).awaitResult(10_000));
			AVector<ACell> calls = RT.ensureVector(stepped.get(Fields.CALLS));
			okJob = jobNamed(RT.getIn(calls.get(0), Fields.RESULT));
			badJob = jobNamed(RT.getIn(calls.get(1), Fields.RESULT));
			assertEquals(Strings.create(String.format(AbstractLLMAdapter.TOOL_STILL_RUNNING, HOLD, LIMIT_MS, okJob)),
				RT.getIn(calls.get(0), Fields.RESULT), "a call past its limit names the job it is still running as");
			assertNotNull(engine.jobs().getJobData(Blob.parse(okJob), owner), "a job the owner can look up");
			assertEquals(0, agent.getTimeline() == null ? 0 : agent.getTimeline().count(),
				"nothing reaches the session while the calls are still running");

			ok.release();
			bad.release();

			// Each outcome is a message in the asking session, which wakes the agent.
			watch.awaitState("both late outcomes in the session", () -> {
				if (agent.session(sid).getRecord() == null) return false;
				String c = conversation(agent, sid);
				return c.contains("finished-late") && c.contains("broke-late");
			});
		}
		String c = conversation(agent, sid);
		assertTrue(c.contains("COMPLETE") && c.contains("FAILED"),
			"each outcome carries its status: " + c);
		assertTrue(c.contains(HOLD), "each outcome names its operation: " + c);
		assertTrue(c.contains(okJob) && c.contains(badJob), "each outcome names its job: " + c);
		assertTrue(c.contains("c-ok") && c.contains("c-bad"), "each outcome cites the model's call: " + c);
		assertEquals(0, agent.getPending().count(), "a delivered outcome leaves the pending index");
		AVector<ACell> stored = GoalTreeContext.activeConversation(RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
		int outcomes = 0;
		for (long i = 0; i < stored.count(); i++) {
			if (!Agent.SOURCE_TOOL_OUTCOME.equals(RT.getIn(stored.get(i), Agent.K_SOURCE))) continue;
			assertEquals(Principals.agentDID(did, Strings.create("late-step")), RT.getIn(stored.get(i), Fields.CALLER),
				"an outcome comes from the agent that made the call");
			outcomes++;
		}
		assertEquals(2, outcomes);

		// The agent's profile asks for late outcomes as tool results: each is
		// its own tool_call_outcome exchange, answering a call that names its job.
		AVector<ACell> messages = RT.ensureVector(RT.getIn(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "late-step", Fields.SESSION_ID, sid.toHexString()), owner).awaitResult(10_000),
			Fields.MESSAGES));
		java.util.Set<ACell> jobs = new java.util.HashSet<>();
		for (long i = 0; i + 1 < messages.count(); i++) {
			ACell call = RT.getIn(messages.get(i), Fields.TOOL_CALLS, CVMLong.ZERO);
			if (!Strings.create(ContextAssembler.TOOL_CALL_OUTCOME_TOOL).equals(RT.getIn(call, Fields.NAME))) continue;
			ACell result = messages.get(i + 1);
			assertEquals(RT.getIn(call, Fields.ID), RT.getIn(result, Fields.ID), "the result answers its call");
			assertEquals(RT.getIn(call, Fields.ARGUMENTS, Fields.JOB_ID), RT.getIn(result, Fields.STRUCTURED_CONTENT, Fields.JOB_ID));
			jobs.add(RT.getIn(call, Fields.ARGUMENTS, Fields.JOB_ID));
		}
		assertEquals(java.util.Set.of(Blob.parse(okJob), Blob.parse(badJob)), jobs, "one exchange per outcome: " + messages);
		for (long i = 0; i < messages.count(); i++) {
			assertFalse(Agent.ROLE_USER.equals(RT.getIn(messages.get(i), Agent.K_ROLE))
				&& String.valueOf(RT.getIn(messages.get(i), Agent.K_CONTENT)).contains("finished-late"),
				"an outcome is not also a message");
		}
	}

	/** A cycle without a session builds its turns from its input: an outcome keeps its own provenance, not the requester's. */
	@Test
	public void aCycleWithNoSessionKeepsTheOutcomesOwnProvenance() {
		AString agentDID = Strings.create("did:key:z6MkOwner:g:worker");
		AMap<AString, ACell> input = Maps.of(
			Fields.NEW_INPUT, Maps.of(Fields.JOB_ID, "0a1b", Fields.STATUS, Status.COMPLETE),
			Fields.TASKS, Vectors.of(Maps.of(Fields.CALLER, "did:key:z6MkRequester")),
			Agent.KEY_INPUT_SOURCE, Maps.of(Fields.CALLER, agentDID,
				Agent.K_SOURCE, Agent.SOURCE_TOOL_OUTCOME));
		AVector<ACell> frames = FrameStore.appendCycleInputTurns(
			Vectors.of((ACell) GoalTreeContext.createFrame("")), null, input, 1L);
		AVector<ACell> turns = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		ACell turn = turns.get(turns.count() - 1);
		assertEquals(agentDID, RT.getIn(turn, Fields.CALLER));
		assertEquals(Agent.SOURCE_TOOL_OUTCOME, RT.getIn(turn, Agent.K_SOURCE));
	}

	@Test
	public void aCallWithNoSessionIsToldItsJobAndNothingFollows(TestInfo info) throws Exception {
		AString did = TestEngine.uniqueDID(info);
		RequestContext ctx = RequestContext.of(did).withAgentId(Strings.create("sessionless"));
		AbstractLLMAdapter adapter = (AbstractLLMAdapter) engine.getAdapter("llmagent");
		String gateName = "late-sessionless-" + did;
		Job mirror;
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
			AtomicReference<Job> call = new AtomicReference<>();
			engine.jobs().invokeInternal(Strings.create(HOLD), Maps.of("gate", gateName, Fields.RESULT, "out"), ctx, call::set);
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS));
			AString said = adapter.stillRunning(Strings.create(HOLD), call.get(), ctx, LIMIT_MS);
			String id = jobNamed(said);
			assertEquals(String.format(AbstractLLMAdapter.TOOL_STILL_RUNNING_UNTRACKED, HOLD, LIMIT_MS, id), said.toString());
			mirror = engine.jobs().getJob(Blob.parse(id));
			assertNotNull(mirror, "the named job is live");
			gate.release();
			TestEngine.awaitJob(mirror, Job::isFinished, 10_000, () -> "the job did not finish");
		}
		AMap<AString, ACell> record = engine.jobs().getJobData(mirror.getID(), RequestContext.of(did));
		assertEquals(Status.COMPLETE, record.get(Fields.STATUS));
		assertEquals(Strings.create("out"), record.get(Fields.OUTPUT), "the outcome waits in the job");
	}

	@Test
	public void recordToolCallsRecordsEachCallFromTheStart(TestInfo info) {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createAgent(engine, owner, "recording", "v/test/ops/llm", AbstractLLMAdapter.K_RECORD_TOOL_CALLS, CVMBool.TRUE);
		createAgent(engine, owner, "unrecorded", "v/test/ops/llm");
		Blob sid = Blob.fromHex("5e55000000000000000000000000beef");
		for (String agentId : new String[] {"recording", "unrecorded"}) {
			engine.getVenueState().users().user(did).agent(agentId).sessions().create(sid, did, null);
			engine.jobs().invokeOperation("v/ops/agent/step", Maps.of(
				Fields.AGENT_ID, agentId,
				Fields.SESSION_ID, sid.toHexString(),
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of("id", "c-" + agentId,
					"name", "v/test/ops/echo", "arguments", Maps.of("said", agentId))))),
				owner).awaitResult(10_000);
		}
		long recorded = 0, unrecorded = 0;
		for (var entry : engine.jobs().getJobs(owner).entrySet()) {
			AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
			if (!Strings.create("v/test/ops/echo").equals(record.get(Fields.OP))) continue;
			String said = String.valueOf(RT.getIn(record, Fields.INPUT, "said"));
			if (said.equals("recording")) recorded++;
			if (said.equals("unrecorded")) unrecorded++;
		}
		assertEquals(1, recorded, "the recording agent's call is a recorded job");
		assertEquals(0, unrecorded, "another agent's call is not");
	}

	private static final AMap<AString, ACell> RESTART_CONFIG = Maps.of(
		Config.USERS, Maps.of(Config.AUTO_CREATE, true),
		Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0));
	private static final AString RESTART_OWNER = Strings.create("did:key:zLateCallRestart");

	/** A venue as a crash leaves it: a task parked on a late call that is still running. */
	private record Crashed(TestEngine.Restartable venue, Blob taskId, Blob mirrorId) {}

	private Crashed crashWhileACallRuns(String agentId) throws Exception {
		TestEngine.Restartable venue = TestEngine.restartable(RESTART_CONFIG);
		RequestContext owner = RequestContext.of(RESTART_OWNER);
		Engine first = venue.start();
		Engine.addDemoAssets(first);
		createStepAgent(first, owner, agentId);
		Agent agent = first.getVenueState().users().user(RESTART_OWNER).agent(agentId);
		String gateName = agentId + "-" + System.identityHashCode(first);
		AtomicReference<Blob> mirror = new AtomicReference<>();
		try (TestAdapter.TestGate cycle = TestAdapter.createGate(gateName);
				TestAdapter.TestGate callGate = TestAdapter.createGate(gateName + "-call");
				AgentWatch watch = AgentWatch.open(first, RESTART_OWNER, agentId)) {
			Job task = parkOnACall(first, owner, agent, watch, 1, null, cycle, "hold:" + gateName,
				pastItsLimit(first, owner, agent, callGate, gateName + "-call", "late", mirror));
			assertEquals(1, agent.getPending().count(), "the late call waits in the pending index");
			first.syncState();
			Crashed crashed = new Crashed(venue.crashed(), task.getID(), mirror.get());
			first.close();
			return crashed;
		}
	}

	private static Engine restart(Crashed crashed) throws Exception {
		Engine e = crashed.venue().start();
		Engine.addDemoAssets(e);
		return e;
	}

	/**
	 * A task parked on a late call when the venue stopped: the call's mirror
	 * fails at the restart, and that failure is the task's next input, so the
	 * task runs again on it rather than failing as lost.
	 */
	@Test
	public void aRestartDeliversALateCallsFailureToTheTaskWaitingOnIt() throws Exception {
		Crashed crashed = crashWhileACallRuns("late-restart");
		Engine second = restart(crashed);
		try {
			Agent agent = second.getVenueState().users().user(RESTART_OWNER).agent("late-restart");
			try (AgentWatch watch = AgentWatch.open(second, RESTART_OWNER, "late-restart")) {
				second.jobs().recoverJobs();
				((AgentAdapter) second.getAdapter("agent")).wakeAgentsWithWork();
				watch.awaitRest(1);
			}
			assertEquals(0, agent.getPending().count(), "the outcome left the pending index");
			AMap<AString, ACell> task = second.jobs().getJobData(crashed.taskId(), RequestContext.of(RESTART_OWNER));
			assertEquals(Status.COMPLETE, task.get(Fields.STATUS),
				"the task ran again on the outcome, and its reply is its result, rather than failing as lost");
			String shown = conversation(agent, sessionOf(task));
			assertTrue(shown.contains(crashed.mirrorId().toHexString()) && shown.contains(AAdapter.RESTARTED_DURING_EXECUTION),
				"the task's cycle was shown the call's failure: " + shown);
		} finally {
			second.close();
		}
	}

	/** A task parked on a late call whose job is gone at the restart has nothing to wait on, and fails. */
	@Test
	public void aTaskWaitingOnADeletedLateCallFailsAtRestart() throws Exception {
		Crashed crashed = crashWhileACallRuns("late-deleted");
		Engine second = restart(crashed);
		try {
			User user = second.getVenueState().users().user(RESTART_OWNER);
			assertNotNull(user.jobs().remove(crashed.mirrorId()), "the late call's job is deleted before the restart");
			second.jobs().recoverJobs();
			((AgentAdapter) second.getAdapter("agent")).wakeAgentsWithWork();
			Agent agent = user.agent("late-deleted");
			assertEquals(0, agent.getPending().count(), "a deleted job leaves nothing to deliver");
			AMap<AString, ACell> task = second.jobs().getJobData(crashed.taskId(), RequestContext.of(RESTART_OWNER));
			assertEquals(Status.FAILED, task.get(Fields.STATUS),
				"with nothing left to wait on, the task fails rather than stay parked");
			assertEquals(AgentAdapter.TASK_WAIT_LOST, String.valueOf(task.get(Fields.ERROR)));
		} finally {
			second.close();
		}
	}

	/** A task whose late call ends after its session has gone has nowhere to take the outcome, and fails. */
	@Test
	public void aTaskWaitingOnACallWhoseSessionHasGoneFails(TestInfo info) throws Exception {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createStepAgent(engine, owner, "late-orphan");
		Agent agent = engine.getVenueState().users().user(did).agent("late-orphan");
		String gateName = "late-orphan-" + did;
		Job job;
		try (TestAdapter.TestGate cycle = TestAdapter.createGate(gateName);
				TestAdapter.TestGate callGate = TestAdapter.createGate(gateName + "-call");
				AgentWatch watch = AgentWatch.open(engine, did, "late-orphan")) {
			job = parkOnACall(engine, owner, agent, watch, 1, null, cycle, "hold:" + gateName,
				pastItsLimit(engine, owner, agent, callGate, gateName + "-call", "late", new AtomicReference<>()));
			agent.sessions().remove(Task.sessionId(agent.getTasks().get(job.getID())));
			callGate.release();
			TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> "the stranded task did not fail");
		}
		assertEquals(AgentAdapter.TASK_OUTCOME_UNDELIVERED, job.getErrorMessage(),
			"a task whose call's outcome has nowhere to go fails rather than stay parked");
		assertEquals(0, agent.getPending().count());
	}

	/**
	 * A task whose cycle replies while its call is still running past its
	 * limit is not settled by that reply: it parks, and the agent sleeps. The
	 * call's outcome is then the task's next input, not a session message,
	 * and with nothing left outstanding the reply to it is the task's result.
	 */
	@Test
	public void aTaskWaitsForItsLateCallAndRunsAgainOnItsOutcome(TestInfo info) throws Exception {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createStepAgent(engine, owner, "late-task");
		Agent agent = engine.getVenueState().users().user(did).agent("late-task");

		String gateName = "late-task-" + did;
		Job job;
		try (TestAdapter.TestGate cycle = TestAdapter.createGate(gateName);
				TestAdapter.TestGate callGate = TestAdapter.createGate(gateName + "-call");
				AgentWatch watch = AgentWatch.open(engine, did, "late-task")) {
			job = parkOnACall(engine, owner, agent, watch, 1, null, cycle, "hold:" + gateName,
				pastItsLimit(engine, owner, agent, callGate, gateName + "-call", "late-outcome", new AtomicReference<>()));
			assertEquals(Agent.SLEEPING, agent.getStatus());
			assertFalse(job.isFinished(), "a task waiting on a late call is parked, not settled by its reply");
			callGate.release();
			watch.awaitRest(2);
		}
		assertEquals(Status.COMPLETE, job.getStatus());
		assertEquals(2, agent.getTimeline().count());
		assertNull(RT.getIn(agent.getTimeline().get(1), Fields.MESSAGES), "the outcome is not a session message");
		String shown = conversation(agent, sessionOf(job.getData()));
		assertTrue(shown.contains("late-outcome") && shown.contains("COMPLETE"),
			"the task's second cycle was shown the late outcome: " + shown);
	}

	/**
	 * A late outcome is read from the job's record, so what the operation
	 * declares secret arrives hidden (JOBS.md, "Persistence, redaction,
	 * validation"). Only a caller already waiting on the job when it ends
	 * gets the output itself.
	 */
	@Test
	public void aLateOutcomeHoldsWhatTheJobsRecordDoes(TestInfo info) throws Exception {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createStepAgent(engine, owner, "late-secret");
		Agent agent = engine.getVenueState().users().user(did).agent("late-secret");

		String gateName = "late-secret-" + did;
		AtomicReference<Blob> mirror = new AtomicReference<>();
		Job task;
		Job waiting;
		try (TestAdapter.TestGate cycle = TestAdapter.createGate(gateName);
				TestAdapter.TestGate callGate = TestAdapter.createGate(gateName + "-call");
				AgentWatch watch = AgentWatch.open(engine, did, "late-secret")) {
			task = parkOnACall(engine, owner, agent, watch, 1, null, cycle, "hold:" + gateName,
				pastItsLimit(engine, owner, agent, callGate, gateName + "-call", issuingOp(), ISSUED, mirror));
			waiting = jobResult(mirror.get(), owner);
			callGate.release();
			watch.awaitRest(2);
		}
		assertEquals(ISSUED, waiting.awaitResult(10_000), "a job:result already waiting gets the output itself");
		assertEquals(RECORDED, jobResult(mirror.get(), owner).awaitResult(10_000), "one asked for later gets the record's");
		String shown = conversation(agent, sessionOf(task.getData()));
		assertTrue(shown.contains("issued-late"), "the outcome reached the task: " + shown);
		assertFalse(shown.contains("made-up-token"), "what is secret in it did not: " + shown);
	}

	/** What {@link #issuingOp} is made to return, and what its job's record holds of it. */
	private static final AMap<AString, ACell> ISSUED = Maps.of("token", "made-up-token", "kind", "issued-late");
	private static final AMap<AString, ACell> RECORDED = ISSUED.assoc(Strings.create("token"), Fields.HIDDEN);

	/** A {@code hold} operation that declares its {@code token} secret. */
	private String issuingOp() {
		return engine.storeAsset(JSON.printPretty(Maps.of(Fields.OPERATION, Maps.of(
			Fields.ADAPTER, "test:hold", Fields.INPUT, Maps.empty(), "secretFields", Vectors.of("token")))), null).toHexString();
	}

	private Job jobResult(Blob job, RequestContext ctx) {
		return engine.jobs().invokeOperation("v/ops/job/result", Maps.of(Fields.ID, job.toHexString()), ctx);
	}

	private static Blob sessionOf(AMap<AString, ACell> taskJob) {
		return Blob.parse(taskJob.get(Fields.SESSION_ID));
	}

	/** Creates {@code agentId} on the {@code step} transition, taking tasks. */
	private static void createStepAgent(Engine e, RequestContext owner, String agentId) {
		e.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, agentId,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/step", "acceptTasks", true)), owner).awaitResult(5000);
	}

	/** What tracks a call for a task while its cycle holds, given the task's session and id. */
	@FunctionalInterface
	private interface Tracking {
		void track(Blob session, Blob taskId) throws Exception;
	}

	/** Tracks {@code call} by hand, as the model's {@link #PARKED_CALL_ID} to {@link #PARKED_TOOL}. */
	private static Tracking byHand(Engine e, RequestContext owner, Agent agent, Job call) {
		return (session, taskId) -> ((AgentAdapter) e.getAdapter("agent")).trackCall(owner.getUserDID(),
			agent.getAgentId(), session, taskId, call,
			Maps.of(Fields.TOOL_CALL_ID, PARKED_CALL_ID, Fields.TOOL_NAME, PARKED_TOOL), null);
	}

	/**
	 * Starts an unrecorded {@code hold} call at {@code callGate} that finishes
	 * with {@code result}, and answers it as the task's cycle does a call past
	 * its limit ({@link AbstractLLMAdapter#stillRunning}), without waiting the
	 * limit out: the call is mirrored and the mirror tracked for the task. The
	 * mirror's id goes to {@code mirror}.
	 */
	private static Tracking pastItsLimit(Engine e, RequestContext owner, Agent agent, TestAdapter.TestGate callGate,
			String callGateName, String result, AtomicReference<Blob> mirror) {
		return pastItsLimit(e, owner, agent, callGate, callGateName, HOLD, Strings.create(result), mirror);
	}

	/** {@link #pastItsLimit} for {@code operation}, which runs as {@code hold} does. */
	private static Tracking pastItsLimit(Engine e, RequestContext owner, Agent agent, TestAdapter.TestGate callGate,
			String callGateName, String operation, ACell result, AtomicReference<Blob> mirror) {
		return (session, taskId) -> {
			AtomicReference<Job> call = new AtomicReference<>();
			e.jobs().invokeInternal(Strings.create(operation), Maps.of("gate", callGateName, Fields.RESULT, result),
				owner, call::set);
			assertTrue(callGate.awaitEntered(10, TimeUnit.SECONDS), "the call did not start");
			RequestContext cycle = owner.withAgentId(agent.getAgentId()).withSessionId(session).withTaskId(taskId);
			AString said = ((AbstractLLMAdapter) e.getAdapter("llmagent"))
				.stillRunning(Strings.create(operation), call.get(), cycle, LIMIT_MS);
			String id = jobNamed(said);
			assertEquals(String.format(AbstractLLMAdapter.TOOL_STILL_RUNNING, operation, LIMIT_MS, id), said.toString(),
				"the call is tracked for the task's session");
			assertNotEquals(call.get().getID(), Blob.parse(id), "an unrecorded call is named by its mirror");
			mirror.set(Blob.parse(id));
		};
	}

	/**
	 * Requests a task of a {@code step} agent, in session {@code sid} or a new
	 * one, with {@code script} as its input, which holds the cycle at
	 * {@code cycle}; while it holds, {@code tracking} tracks a call for the
	 * task. The cycle then ends, and the task parks on the call.
	 */
	private static Job parkOnACall(Engine e, RequestContext owner, Agent agent, AgentWatch watch, int rest, Blob sid,
			TestAdapter.TestGate cycle, String script, Tracking tracking) throws Exception {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.INPUT, script);
		if (sid != null) input = input.assoc(Fields.SESSION_ID, Strings.create(sid.toHexString()));
		Job task = e.jobs().invokeOperation("v/ops/agent/request", input, owner);
		assertTrue(cycle.awaitEntered(10, TimeUnit.SECONDS), "the task's cycle did not start");
		tracking.track(sessionOf(RT.ensureMap(agent.getTasks().get(task.getID()))), task.getID());
		cycle.release();
		watch.awaitRest(rest);
		assertTrue(Task.isParked(agent.getTasks().get(task.getID())), "the task parks on its call");
		return task;
	}

	@Test
	public void anOutcomeRunsTheTaskWaitingOnItNotAnotherInItsSession(TestInfo info) throws Exception {
		AString did = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(did);
		createStepAgent(engine, owner, "late-pair");
		Agent agent = engine.getVenueState().users().user(did).agent("late-pair");
		String older = "late-older-" + did;
		String newer = "late-newer-" + did;
		try (TestAdapter.TestGate olderCycle = TestAdapter.createGate(older);
				TestAdapter.TestGate olderGate = TestAdapter.createGate(older + "-call");
				TestAdapter.TestGate newerCycle = TestAdapter.createGate(newer);
				TestAdapter.TestGate newerGate = TestAdapter.createGate(newer + "-call");
				AgentWatch watch = AgentWatch.open(engine, did, "late-pair")) {
			Job olderCall = engine.jobs().invokeOperation(HOLD,
				Maps.of("gate", older + "-call", Fields.RESULT, "older-outcome"), owner);
			Job newerCall = engine.jobs().invokeOperation(HOLD,
				Maps.of("gate", newer + "-call", Fields.RESULT, "newer-outcome"), owner);
			Job olderTask = parkOnACall(engine, owner, agent, watch, 1, null, olderCycle, "hold:" + older + " yield",
				byHand(engine, owner, agent, olderCall));
			Blob sid = sessionOf(RT.ensureMap(agent.getTasks().get(olderTask.getID())));
			Job newerTask = parkOnACall(engine, owner, agent, watch, 2, sid, newerCycle, "hold:" + newer + " yield",
				byHand(engine, owner, agent, newerCall));

			// The newer task's call ends first. Its outcome runs that task, though
			// the older one waits in the same session and would be picked first.
			newerGate.release();
			watch.awaitRest(3);
			assertEquals(Status.COMPLETE, newerTask.getStatus(),
				"the newer task ran on its outcome, and with nothing left to wait on its reply is its result");
			assertFalse(olderTask.isFinished());
			assertTrue(Task.isParked(agent.getTasks().get(olderTask.getID())),
				"the older task still waits on its own call");
			assertEquals(1, agent.getPending().count());
			assertNotNull(agent.getPending().get(olderCall.getID()));
			String shown = String.valueOf(RT.getIn(agent.getTimeline().get(2), Fields.RESULT));
			assertTrue(shown.contains("newer-outcome"), "the newer task's cycle was shown its outcome: " + shown);

			// Shown in the conversation as from whoever made the call: here the owner, by hand
			AVector<ACell> turns = GoalTreeContext.activeConversation(RT.ensureMap(
				RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
			ACell outcomeTurn = null;
			for (long i = turns.count() - 1; i >= 0 && outcomeTurn == null; i--) {
				ACell turn = turns.get(i);
				if (Agent.ROLE_USER.equals(RT.getIn(turn, Agent.K_ROLE))
						&& String.valueOf(RT.getIn(turn, Agent.K_CONTENT)).contains("newer-outcome")) {
					outcomeTurn = turn;
				}
			}
			assertNotNull(outcomeTurn, "the outcome is a turn in the session's conversation");
			assertEquals(did, RT.getIn(outcomeTurn, Fields.CALLER));
			assertEquals(Agent.SOURCE_TOOL_OUTCOME, RT.getIn(outcomeTurn, Agent.K_SOURCE),
				"the venue marks it a tool call's outcome");
			assertEquals(Strings.create(PARKED_CALL_ID), RT.getIn(outcomeTurn, Agent.K_CONTENT, Fields.TOOL_CALL_ID),
				"it cites the call as the model made it");
			assertEquals(Strings.create(PARKED_TOOL), RT.getIn(outcomeTurn, Agent.K_CONTENT, Fields.TOOL_NAME));

			olderGate.release();
			watch.awaitRest(4);
			assertEquals(Status.COMPLETE, olderTask.getStatus());
			assertTrue(String.valueOf(RT.getIn(agent.getTimeline().get(3), Fields.RESULT)).contains("older-outcome"),
				"the older task's cycle was shown its own outcome");
			assertEquals(0, agent.getPending().count());
		}
	}
}
