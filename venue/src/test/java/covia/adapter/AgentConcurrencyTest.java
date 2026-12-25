package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.AgentEvents;
import covia.venue.AgentWatch;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.test.Rendezvous;
import covia.venue.TestAgents;
import covia.venue.TestEngine;
import covia.venue.User;
import covia.venue.Users;

/**
 * Concurrency tests for agent infrastructure.
 *
 * <p>These tests verify correctness under concurrent access patterns that occur
 * in production: multiple triggers, message delivery during run loops,
 * syncState during agent modifications, and CAS contention.</p>
 *
 * <p>All tests are deterministic — no iteration counts, no timing assumptions.
 * Where ordering matters, we use completion futures and direct lattice method
 * calls to control the exact interleaving.</p>
 */
public class AgentConcurrencyTest {

	final Engine engine = TestEngine.ENGINE;
	// Per-test user DID — each test gets its own user namespace, so agent
	// names like "rapid", "conc-trig" don't collide across tests on the
	// shared engine.
	private AString ALICE_DID;

	@BeforeEach
	public void setup(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
	}

	/**
	 * Waits — signal-based, via the run loop's completion future — for the agent
	 * to reach a rest state (SLEEPING/SUSPENDED/TERMINATED) and returns it; fails
	 * the test if it is still RUNNING after 10s.
	 */
	private AString awaitFinished(Agent agent) {
		try {
			return ((AgentAdapter) engine.getAdapter("agent"))
				.awaitRunFinished(agent.getAgentId(), RequestContext.of(ALICE_DID), 10_000);
		} catch (java.util.concurrent.TimeoutException e) {
			throw new AssertionError("Agent '" + agent.getAgentId()
				+ "' did not reach a rest state in 10s", e);
		}
	}

	// ========== Unit: Agent CAS operations ==========

	@Test
	public void testExclusiveCreateHasExactlyOneConcurrentWinner() throws Exception {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		AString id = Strings.create("exclusive-create");
		java.util.function.Function<String, Agent> create = marker ->
			user.agents().create(id, Maps.of("marker", marker), null, null, null);
		List<Agent> raced = Rendezvous.all(
			() -> create.apply("first"),
			() -> create.apply("second"));
		Agent a = raced.get(0);
		Agent b = raced.get(1);
		assertEquals(1, (a != null ? 1 : 0) + (b != null ? 1 : 0));
		assertEquals(a != null ? Strings.create("first") : Strings.create("second"),
			user.agent(id).getConfig().get(Strings.create("marker")));
	}

	@Test
	public void testExclusiveForkHasExactlyOneConcurrentWinner() throws Exception {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		AString id = Strings.create("exclusive-fork");
		java.util.function.Function<String, Agent> fork = marker ->
			user.agents().createFork(id,
				Maps.of("marker", marker),
				Maps.of("stateMarker", marker),
				Vectors.of(Maps.of("timelineMarker", marker)), null);
		List<Agent> raced = Rendezvous.all(
			() -> fork.apply("first"),
			() -> fork.apply("second"));
		Agent a = raced.get(0);
		Agent b = raced.get(1);
		assertEquals(1, (a != null ? 1 : 0) + (b != null ? 1 : 0));
		AString winner = Strings.create(a != null ? "first" : "second");
		Agent persisted = user.agent(id);
		assertEquals(winner, persisted.getConfig().get(Strings.create("marker")));
		assertEquals(winner, RT.getIn(persisted.getState(), "stateMarker"));
		assertEquals(winner, RT.getIn(persisted.getTimeline(), CVMLong.ZERO, "timelineMarker"));
	}

	@Test
	public void testSessionLoadsAndTaskLandInOneExclusiveIntake() throws Exception {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "session-intake", Maps.empty(), null);
		Blob sid = Blob.fromHex("99990001999900019999000199990001");
		Blob firstTask = Blob.fromHex("1001");
		Blob secondTask = Blob.fromHex("1002");
		java.util.function.BiFunction<Blob, String, Agent.SessionIntake> intake = (task, marker) ->
			agent.addTaskInSession(sid, ALICE_DID,
				new Agent.Mint(Maps.of("load", marker), null, null), task, Maps.of("marker", marker), true, null);
		List<Agent.SessionIntake> raced = Rendezvous.all(
			() -> intake.apply(firstTask, "first"),
			() -> intake.apply(secondTask, "second"));
		Agent.SessionIntake a = raced.get(0);
		Agent.SessionIntake b = raced.get(1);
		assertEquals(1, (a == Agent.SessionIntake.APPLIED ? 1 : 0)
			+ (b == Agent.SessionIntake.APPLIED ? 1 : 0));
		assertEquals(1, (a == Agent.SessionIntake.MINT_ON_EXISTING ? 1 : 0)
			+ (b == Agent.SessionIntake.MINT_ON_EXISTING ? 1 : 0));
		assertEquals(1, agent.getTasks().count());
		assertNotNull(agent.session(sid).getRecord());
	}

	@Test
	public void testPendingIntakeExposesMissingCreateAndLoadsOutcomes() {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "pending-intake", Maps.empty(), null);
		Blob sid = Blob.fromHex("99990002999900029999000299990002");
		ACell firstEnvelope = Maps.of("content", "first");

		assertEquals(Agent.SessionIntake.MISSING,
			agent.appendSessionPending(sid, ALICE_DID, null, firstEnvelope, false, null));
		assertNull(agent.session(sid).getRecord(),
			"a supplied/strict session path must not mint a missing session");

		AMap<AString, ACell> loads = Maps.of("seed", Strings.create("initial"));
		assertEquals(Agent.SessionIntake.APPLIED,
			agent.appendSessionPending(sid, ALICE_DID, new Agent.Mint(loads, null, null), firstEnvelope, true, null));
		assertEquals(Strings.create("initial"), RT.getIn(agent.session(sid).getRecord(),
			Agent.KEY_FRAMES, CVMLong.ZERO, Fields.LOADS, "seed"));
		assertEquals(1, agent.session(sid).pending().count());

		assertEquals(Agent.SessionIntake.MINT_ON_EXISTING,
			agent.appendSessionPending(sid, ALICE_DID, new Agent.Mint(Maps.empty(), null, null),
				Maps.of("content", "rejected"), true, null));
		assertEquals(1, agent.session(sid).pending().count(),
			"loads against an existing session reject the whole append");

		assertEquals(Agent.SessionIntake.APPLIED,
			agent.appendSessionPending(sid, ALICE_DID, null,
				Maps.of("content", "second"), false, null));
		assertEquals(2, agent.session(sid).pending().count());
	}

	@Test
	public void testATaskRacingTerminationIsGivenBackOrRefused() throws Exception {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "terminate-intake", Maps.empty(), null);
		Blob sid = Blob.fromHex("99990003999900039999000399990003");
		Blob task = Blob.fromHex("1003");
		List<Object> raced = Rendezvous.all(
			() -> agent.terminate(),
			() -> agent.addTaskInSession(sid, ALICE_DID, null, task, Maps.of("input", "work"), true, null));
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> before = (AMap<AString, ACell>) raced.get(0);
		boolean givenBack = RT.getIn(before, Agent.KEY_TASKS, task) != null;
		boolean refused = raced.get(1) == Agent.SessionIntake.MISSING;
		assertTrue(givenBack != refused, "the task is in the record termination gives back, or intake refused it");
		assertEquals(Agent.SessionIntake.MISSING,
			agent.addTaskInSession(sid, ALICE_DID, null, Blob.fromHex("1004"), Maps.of("input", "late"), true, null),
			"a terminated agent takes no task");
		assertEquals(Agent.SessionIntake.MISSING,
			agent.appendSessionPending(sid, ALICE_DID, null, Maps.of("content", "late"), true, null),
			"nor a message");
	}

	@Test
	public void testMediatedDeliveryUsesStrictAtomicSessionIntake() {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "mediated-intake", Maps.empty(), null);
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		Blob missing = Blob.fromHex("99990003999900039999000399990003");

		assertFalse(adapter.deliverSessionMessage(ALICE_DID, agent.getAgentId(), missing,
			ALICE_DID, Blob.fromHex("77770001"), Strings.create("answer")));
		assertNull(agent.session(missing).getRecord(),
			"venue-mediated delivery must not mint the session it is meant to resume");

		Blob existing = Blob.fromHex("99990004999900049999000499990004");
		agent.sessions().create(existing, ALICE_DID, null);
		agent.suspend(Strings.create("keep the run loop parked for inspection"));
		Blob chat = Blob.fromHex("77770002");
		assertTrue(adapter.deliverSessionMessage(ALICE_DID, agent.getAgentId(), existing,
			ALICE_DID, chat, Strings.create("answer")));
		assertEquals(1, agent.session(existing).pending().count());
		assertEquals(chat, RT.getIn(agent.session(existing).pending(), CVMLong.ZERO, Fields.JOB_ID));
	}

	@Test
	public void testTryResumeIdempotence() {
		Users users = engine.getVenueState().users();
		User user = users.ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "resume-test", Maps.empty(), null);

		agent.suspend(Strings.create("test error"));
		assertEquals(Agent.SUSPENDED, agent.getStatus());

		assertTrue(agent.tryResume(), "Resume should succeed from SUSPENDED");
		assertEquals(Agent.SLEEPING, agent.getStatus());

		assertFalse(agent.tryResume(), "Resume should fail from SLEEPING");
	}

	@Test
	public void testAHandleToADeletedAgentNeitherResumesNorRuns() {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "deleted-under-handle", Maps.empty(), null);
		agent.suspend(Strings.create("test error"));
		user.agents().remove(agent.getAgentId());
		assertFalse(agent.tryResume());
		assertFalse(agent.tryRun());
		assertNull(user.agent(agent.getAgentId()), "neither call recreates the agent");
	}

	@Test
	public void testDeliberateStopSurvivesLateFaultAndAStoppedCycleDoesNotUndoResume() {
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			"stop-race", Maps.empty(), null);
		agent.suspend(ALICE_DID, Strings.create("review"));
		ACell stop = agent.getRecord().get(Agent.KEY_SUSPENSION);
		agent.suspend(Strings.create("late failure"));
		assertEquals(stop, agent.getRecord().get(Agent.KEY_SUSPENSION));
		assertNull(agent.getError());
		assertTrue(agent.tryResume());
		agent.recordStoppedCycle(Maps.of(Fields.CANCELLED, true));
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertEquals(1, agent.getTimeline().count(), "the stopped cycle is recorded");
		agent.suspend(Strings.create("new fault after resume"));
		assertNull(agent.getRecord().get(Agent.KEY_SUSPENSION));
		assertEquals(Strings.create("new fault after resume"), agent.getError());
		agent.setStatus(Agent.TERMINATED);
		assertNull(agent.suspend(ALICE_DID, Strings.create("too late")));
		assertEquals(Agent.TERMINATED, agent.getStatus());
	}

	@Test
	public void testTakeTaskHasExactlyOneConcurrentWinner() throws Exception {
		Users users = engine.getVenueState().users();
		User user = users.ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "take-task-test", Maps.empty(), null);
		Blob taskId = Blob.fromHex("cafe");
		ACell task = Maps.of(Fields.MESSAGE, Strings.create("claim once"));
		agent.tasks().add(taskId, task);

		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		java.util.function.Supplier<ACell> claim = () -> {
			ready.countDown();
			try {
				if (!start.await(5, TimeUnit.SECONDS)) {
					throw new AssertionError("Timed out waiting to start concurrent task claims");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError("Interrupted while waiting to claim task", e);
			}
			return agent.takeTask(taskId);
		};

		CompletableFuture<ACell> first = CompletableFuture.supplyAsync(claim);
		CompletableFuture<ACell> second = CompletableFuture.supplyAsync(claim);
		assertTrue(ready.await(5, TimeUnit.SECONDS), "Both claimants should be ready");
		start.countDown();

		ACell firstResult = first.get(5, TimeUnit.SECONDS);
		ACell secondResult = second.get(5, TimeUnit.SECONDS);
		assertEquals(1, (firstResult != null ? 1 : 0) + (secondResult != null ? 1 : 0),
			"Exactly one concurrent claimant must receive the task");
		assertEquals(task, firstResult != null ? firstResult : secondResult);
		assertNull(agent.getTasks().get(taskId));
	}

	// ========== Unit: mergeRunResult ==========

	@Test
	public void testMergeRunResultDoesNotPersistExecutorStatus() {
		// Work that arrives during a transition is durable, but executor
		// liveness is not part of the merge result.
		Users users = engine.getVenueState().users();
		User user = users.ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "merge-msg", Maps.empty(), null);

		Blob sid = Blob.fromHex("66660001666600016666000166660001");
		agent.sessions().create(sid, ALICE_DID, null);
		agent.session(sid).appendPending(Maps.of("content", "hello"));
		Blob taskId = Blob.fromHex("0001");
		agent.tasks().add(taskId, Strings.create("new work"));

		AMap<AString, ACell> merged = agent.mergeRunResult(
			null, null, null, Maps.of("ts", CVMLong.create(1)),
			sid, null, null);

		assertEquals(Agent.SLEEPING,
			RT.ensureString(merged.get(Agent.KEY_STATUS)));
		assertEquals(1, agent.session(sid).pending().count(),
			"pending work remains available to the live loop");
		assertNotNull(agent.getTasks().get(taskId),
			"new task remains available to the live loop");
	}

	// ========== Integration: concurrent triggers ==========

	@Test
	public void testConcurrentTriggersOnlyOneRunLoop() {
		// Two triggers on the same agent concurrently — only one run loop
		// should execute. Both should complete without error.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "conc-trig",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver message directly to avoid auto-wake
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent concAgent = user.agent("conc-trig");
		Blob concSid = Blob.fromHex("77770001777700017777000177770001");
		concAgent.sessions().create(concSid, ALICE_DID, null);
		concAgent.session(concSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(concSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hello")));

		// Two concurrent triggers
		CompletableFuture<ACell> f1 = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/trigger",
				Maps.of(Fields.AGENT_ID, "conc-trig"),
				RequestContext.of(ALICE_DID)).awaitResult(5000));

		CompletableFuture<ACell> f2 = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/trigger",
				Maps.of(Fields.AGENT_ID, "conc-trig"),
				RequestContext.of(ALICE_DID)).awaitResult(5000));

		ACell r1 = f1.join();
		ACell r2 = f2.join();

		assertNotNull(r1);
		assertNotNull(r2);

		// Agent should be SLEEPING with processed session pending
		Agent agent = user.agent("conc-trig");
		assertEquals(Agent.SLEEPING, awaitFinished(agent));
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertFalse(agent.sessions().hasPending(), "Session pending should be drained");
		// At least 1 timeline entry (possibly 2 if both triggered separate loops)
		assertTrue(agent.getTimeline().count() >= 1, "At least one run should have executed");
	}

	@Test
	public void testRapidTriggerStressNoCannotStartAgent() {
		// Regression for #64: rapid fire of trigger wait:false followed by
		// a blocking trigger, repeated. The pre-refactor code had two
		// sources of truth (in-memory runCompletions map + lattice K_STATUS
		// CAS) that could disagree and produce "Cannot start agent" errors.
		//
		// In the virtual-thread-per-agent model, launch is an atomic CAS on
		// runningLoops via ConcurrentHashMap.compute() — the in-memory slot
		// is the sole source of truth for liveness, so this race class is
		// eliminated.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rapid",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("rapid");
		Blob rapidSid = Blob.fromHex("88880001888800018888000188880001");
		agent.sessions().create(rapidSid, ALICE_DID, null);
		AString rapidSidHex = Strings.create(rapidSid.toHexString());

		for (int i = 0; i < 50; i++) {
			agent.session(rapidSid).appendPending(Maps.of(
				Fields.SESSION_ID, rapidSidHex,
				Fields.MESSAGE, Maps.of("content", "msg-" + i)));

			// Non-blocking trigger
			Job t1 = engine.jobs().invokeOperation("v/ops/agent/trigger",
				Maps.of(Fields.AGENT_ID, "rapid", Fields.WAIT, CVMBool.FALSE),
				RequestContext.of(ALICE_DID));
			ACell r1 = t1.awaitResult(5000);
			assertNotNull(r1, "iteration " + i + ": wait:false trigger must not fail");
			assertEquals(Status.COMPLETE, t1.getStatus(),
				"iteration " + i + ": wait:false trigger job must complete, not fail");

			// Immediate blocking trigger — the bug pattern
			Job t2 = engine.jobs().invokeOperation("v/ops/agent/trigger",
				Maps.of(Fields.AGENT_ID, "rapid"),
				RequestContext.of(ALICE_DID));
			ACell r2 = t2.awaitResult(5000);
			assertNotNull(r2, "iteration " + i + ": blocking trigger must not fail with 'Cannot start agent'");
			assertEquals(Status.COMPLETE, t2.getStatus(),
				"iteration " + i + ": blocking trigger must complete");
		}

		// Eventually quiesce — all messages processed, agent SLEEPING
		assertEquals(Agent.SLEEPING, awaitFinished(agent));
		assertFalse(agent.sessions().hasPending(), "All messages should be processed");
	}

	@Test
	public void testConcurrentTriggerBarrageNoCannotStartAgent() {
		// Concurrent variant of #64: many parallel triggers with and without
		// wait. Regression for the two-structure race: pre-refactor the
		// non-atomic window between runCompletions.put and the K_STATUS CAS
		// could cause a trigger to see "no live future" AND "not SLEEPING",
		// failing with "Cannot start agent".
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "barrage",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("barrage");
		Blob barrageSid = Blob.fromHex("99990001999900019999000199990001");
		agent.sessions().create(barrageSid, ALICE_DID, null);
		AString barrageSidHex = Strings.create(barrageSid.toHexString());

		final int N = 20;
		@SuppressWarnings("unchecked")
		CompletableFuture<Job>[] futures = new CompletableFuture[N];

		for (int i = 0; i < N; i++) {
			final int idx = i;
			agent.session(barrageSid).appendPending(Maps.of(
				Fields.SESSION_ID, barrageSidHex,
				Fields.MESSAGE, Maps.of("content", "barrage-" + idx)));
			final ACell wait = (idx % 2 == 0) ? CVMBool.FALSE : CVMBool.TRUE;
			futures[i] = CompletableFuture.supplyAsync(() ->
				engine.jobs().invokeOperation("v/ops/agent/trigger",
					Maps.of(Fields.AGENT_ID, "barrage", Fields.WAIT, wait),
					RequestContext.of(ALICE_DID)));
		}

		for (int i = 0; i < N; i++) {
			Job j = futures[i].join();
			ACell result = j.awaitResult(5000);
			assertNotNull(result, "trigger " + i + " must not fail");
			assertEquals(Status.COMPLETE, j.getStatus(),
				"trigger " + i + " job must complete, not fail");
		}

		assertEquals(Agent.SLEEPING, awaitFinished(agent));
		assertFalse(agent.sessions().hasPending(), "All messages should be processed");
	}

	/**
	 * A trigger that lands as a run ends, after its last cycle and before the
	 * run lets go of the agent, runs a cycle of its own: its wake is on the
	 * agent, where the run's exit re-check finds it. The run is held inside its
	 * {@code run:end} event, which its listeners receive on the run's thread,
	 * while the trigger lands.
	 */
	@Test
	public void testATriggerAsARunEndsRunsItsCycle() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "late-trigger", Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			ctx).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("late-trigger");
		AMap<AString, ACell> trigger = Maps.of(Fields.AGENT_ID, "late-trigger", Fields.WAIT, CVMBool.FALSE);

		CountDownLatch ending = new CountDownLatch(1);
		CountDownLatch triggered = new CountDownLatch(1);
		AtomicBoolean first = new AtomicBoolean(true);
		try (AgentWatch watch = AgentWatch.open(engine, ALICE_DID, "late-trigger");
				AgentEvents.Subscription hold = engine.agentEvents().subscribe(ALICE_DID, agent.getAgentId(), e -> {
					if (AgentEvents.RUN_END.equals(e.type()) && first.compareAndSet(true, false)) {
						ending.countDown();
						try {
							triggered.await(10, TimeUnit.SECONDS);
						} catch (InterruptedException interrupted) {
							Thread.currentThread().interrupt();
						}
					}
				})) {
			engine.jobs().invokeOperation("v/ops/agent/trigger", trigger, ctx).awaitResult(5000);
			assertTrue(ending.await(10, TimeUnit.SECONDS), "the first run should reach its end");
			engine.jobs().invokeOperation("v/ops/agent/trigger", trigger, ctx).awaitResult(5000);
			triggered.countDown();
			watch.awaitRest(2);
		}
		assertEquals(2, agent.getTimeline().count(), "each trigger ran a cycle");
	}

	@Test
	public void testTriggerWaitFalseThenTriggerOverlapping() {
		// Pattern that surfaced the ForkedLatticeCursor.sync() bug.
		// First trigger with wait:false returns immediately. Second trigger
		// should join the existing future (agent still RUNNING) and complete
		// normally — NOT fail with "Cannot start agent".
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "overlap",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent overlapAgent = user.agent("overlap");
		Blob overlapSid = Blob.fromHex("aabb0001aabb0001aabb0001aabb0001");
		overlapAgent.sessions().create(overlapSid, ALICE_DID, null);
		overlapAgent.session(overlapSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(overlapSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hello")));

		// First trigger: wait=false, returns immediately with RUNNING
		Job t1 = engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "overlap", Fields.WAIT, CVMBool.FALSE),
			RequestContext.of(ALICE_DID));
		ACell r1 = t1.awaitResult(5000);
		assertEquals(Agent.RUNNING, RT.getIn(r1, Fields.STATUS));

		// Second trigger: default wait (blocking). Should either:
		// - join existing future (agent still RUNNING from first trigger's loop), or
		// - start new loop (agent already back to SLEEPING because test:echo is fast)
		// Either way, it must NOT fail.
		Job t2 = engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "overlap"),
			RequestContext.of(ALICE_DID));
		ACell r2 = t2.awaitResult(5000);

		assertNotNull(r2, "Second trigger should succeed, not fail with 'Cannot start agent'");
		assertEquals(Status.COMPLETE, t2.getStatus(), "Second trigger job should complete");
	}

	// ========== Integration: message + trigger race ==========

	@Test
	public void testMessageAndTriggerConcurrent() {
		// Both agent:message and agent:trigger funnel through wakeAgent.
		// The atomic CAS on runningLoops (ConcurrentHashMap.compute)
		// serialises them — one wake wins and starts the loop, the other
		// attaches to the live completion future.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "msg-trig",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit message and trigger concurrently
		CompletableFuture<ACell> fMsg = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/message",
				Maps.of(Fields.AGENT_ID, "msg-trig",
					Fields.MESSAGE, Maps.of("content", "hello")),
				RequestContext.of(ALICE_DID)).awaitResult(5000));

		CompletableFuture<ACell> fTrig = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/trigger",
				Maps.of(Fields.AGENT_ID, "msg-trig"),
				RequestContext.of(ALICE_DID)).awaitResult(5000));

		fMsg.join();
		fTrig.join();

		// Agent should be SLEEPING, message processed
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("msg-trig");
		assertEquals(Agent.SLEEPING, awaitFinished(agent));
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertFalse(agent.sessions().hasPending(), "Session pending should be drained");
	}

	// ========== Integration: syncState during agent operations ==========

	@Test
	public void testSyncStatePreservesAgentCreation() {
		// Create an agent, syncState, verify agent is still intact.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "sync-create",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo",
					Strings.create("systemPrompt"), Strings.create("You are sync test."))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		engine.syncState();

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("sync-create");
		assertNotNull(agent, "Agent should exist after syncState");
		assertEquals(Agent.SLEEPING, agent.getStatus());
		AMap<AString, ACell> config = agent.getConfig();
		assertNotNull(config);
		assertEquals(Strings.create("You are sync test."),
			config.get(Strings.create("systemPrompt")),
			"Config should be preserved through syncState");
	}

	@Test
	public void testSyncStatePreservesRunningAgent() {
		// Trigger with wait:false, immediately syncState, verify agent
		// still completes its run loop and ends up SLEEPING.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "sync-run",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent syncRunAgent = user.agent("sync-run");
		Blob syncSid = Blob.fromHex("bbcc0001bbcc0001bbcc0001bbcc0001");
		syncRunAgent.sessions().create(syncSid, ALICE_DID, null);
		syncRunAgent.session(syncSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(syncSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hello")));

		// Trigger with wait:false
		engine.jobs().invokeOperation("v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "sync-run", Fields.WAIT, CVMBool.FALSE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Immediately sync
		engine.syncState();

		// Wait deterministically for the run loop to reach SLEEPING.
		// The CAS fix ensures syncState doesn't clobber the run loop's
		// SLEEPING write.
		Agent agent = user.agent("sync-run");
		assertEquals(Agent.SLEEPING, awaitFinished(agent));

		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"Agent should reach SLEEPING after run loop completes — syncState must not clobber");
		assertFalse(agent.sessions().hasPending(), "Session pending should be drained");
		assertTrue(agent.getTimeline().count() >= 1, "Run loop should have executed");
	}

	// ========== Integration: concurrent requests ==========

	@Test
	public void testConcurrentRequestsBothCompleted() {
		// Two agent:request calls submitted concurrently — both should complete.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "conc-req",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit two requests concurrently — both block via awaitResult
		CompletableFuture<ACell> f1 = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, "conc-req",
					Fields.INPUT, Maps.of("task", "one")),
				RequestContext.of(ALICE_DID)).awaitResult(10000));

		CompletableFuture<ACell> f2 = CompletableFuture.supplyAsync(() ->
			engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, "conc-req",
					Fields.INPUT, Maps.of("task", "two")),
				RequestContext.of(ALICE_DID)).awaitResult(10000));

		ACell r1 = f1.join();
		ACell r2 = f2.join();

		assertNotNull(r1, "First request should complete");
		assertNotNull(r2, "Second request should complete");

		// Both tasks should have been processed and cleared. The run loop
		// transitions the agent back to SLEEPING asynchronously after the
		// awaited task jobs complete — wait deterministically for that
		// transition via awaitFinished() (the run-loop completion future).
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("conc-req");
		assertEquals(Agent.SLEEPING, awaitFinished(agent));
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertEquals(0, agent.getTasks().count(), "All tasks should be processed");
		assertTrue(agent.getTimeline().count() >= 1, "At least one run loop should have executed");
	}

	/**
	 * A request's record says which agent and session it asked however soon it
	 * is answered: a loop already running may take the task, and finish the
	 * job, the moment the task is queued.
	 */
	@Test
	public void testARequestAnsweredAtOnceStillNamesItsSession() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "at-once",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		List<CompletableFuture<List<Job>>> callers = new ArrayList<>();
		for (int c = 0; c < 4; c++) {
			callers.add(CompletableFuture.supplyAsync(() -> {
				List<Job> asked = new ArrayList<>();
				for (int i = 0; i < 100; i++) {
					Job job = engine.jobs().invokeOperation("v/ops/agent/request",
						Maps.of(Fields.AGENT_ID, "at-once", Fields.INPUT, Maps.of("task", i)), RequestContext.of(ALICE_DID));
					job.awaitResult(10000);
					asked.add(job);
				}
				return asked;
			}));
		}
		for (var caller : callers) for (Job job : caller.join()) {
			assertNotNull(job.getData().get(Fields.SESSION_ID), () -> "no session in " + job.getData());
			assertEquals(Strings.create("at-once"), job.getData().get(Fields.AGENT_ID));
		}
	}

	// ========== Integration: resume auto-wake ==========

	@Test
	public void testResumeAutoWakeProcessesPendingMessages() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "resume-wake",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver messages directly (no auto-wake since agent isn't SLEEPING for wakeAgent)
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("resume-wake");
		Blob resumeSid = Blob.fromHex("ccdd0001ccdd0001ccdd0001ccdd0001");
		agent.sessions().create(resumeSid, ALICE_DID, null);
		AString resumeSidHex = Strings.create(resumeSid.toHexString());
		agent.session(resumeSid).appendPending(Maps.of(
			Fields.SESSION_ID, resumeSidHex,
			Fields.MESSAGE, Maps.of("content", "pending-1")));
		agent.session(resumeSid).appendPending(Maps.of(
			Fields.SESSION_ID, resumeSidHex,
			Fields.MESSAGE, Maps.of("content", "pending-2")));

		// Suspend the agent
		agent.suspend(Strings.create("maintenance"));
		assertEquals(Agent.SUSPENDED, agent.getStatus());
		assertTrue(agent.sessions().hasPending(), "Messages should be pending");

		// Resume with autoWake=true
		engine.jobs().invokeOperation("v/ops/agent/resume",
			Maps.of(Fields.AGENT_ID, "resume-wake"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Wait on the live executor, not the stable lattice status (which stays
		// SLEEPING throughout the attempt).
		assertEquals(Agent.SLEEPING, awaitFinished(agent),
			"Agent should complete run loop after resume auto-wake");
		assertFalse(agent.sessions().hasPending(),
			"Messages should be processed by auto-wake");
	}
}
