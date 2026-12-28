package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.adapter.agent.GoalTreeContext;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;

/**
 * Unit tests for the session cycle primitives: the cycle's start
 * ({@link Agent#beginCycle}, {@link Session#beginCycle}), which
 * takes the task's input and the session's messages into the conversation in
 * one transaction; {@link Session#updateFrames} (epoch-fenced); the
 * {@code inCycle} clear inside {@link Agent#mergeRunResult}; and the rule
 * that {@code inCycle} is a write fence rather than durable queued work.
 */
public class AgentSessionCycleTest {

	private static final Engine engine = TestEngine.ENGINE;

	private AString userDid;
	private Agent agent;
	private Blob sid;

	private static final ACell EPOCH_A = Strings.create("epoch-a");
	private static final ACell EPOCH_B = Strings.create("epoch-b");

	@BeforeEach
	public void setup(TestInfo info) {
		userDid = TestEngine.uniqueDID(info);
		User user = engine.getVenueState().users().ensure(userDid);
		agent = TestAgents.ensure(user, "cycle-agent", Maps.empty(), null);
		sid = Blob.fromHex("00112233445566778899aabbccddeeff");
		agent.sessions().create(sid, userDid, null);
	}

	private static AMap<AString, ACell> turn(String content) {
		return Maps.of(
			Strings.create("role"),    Strings.create("user"),
			Strings.create("content"), Strings.create(content));
	}

	private static AMap<AString, ACell> envelope(String content) {
		return Maps.of(Strings.create("message"), Strings.create(content));
	}

	@SuppressWarnings("unchecked")
	private AVector<ACell> rootConversation() {
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		return covia.adapter.agent.GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
	}

	// ========== beginSessionCycle ==========
	private AVector<ACell> seedLegacyHistory() {
		AMap<AString, ACell> old = Maps.of("description", "legacy", "conversation",
			Vectors.of(GoalTreeContext.createSegment("summary", Vectors.of(turn("old"))), turn("live")));
		AVector<ACell> frames = Vectors.of(old);
		AMap<AString, ACell> session = agent.session(sid).getRecord().assoc(Fields.FRAMES, frames);
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS, agent.getSessions().assoc(sid, session)));
		return frames;
	}

	@Test
	public void invalidCompletionRollsBackAgentAndSessionTogether() {
		Blob task = Blob.fromHex("01");
		agent.addTaskInSession(sid, userDid, null, task, Maps.of("input", "work"), true, null);
		agent.session(sid).appendPending(envelope("pending"));
		agent.session(sid).beginCycle(EPOCH_A, null, 0);
		AMap<AString, ACell> damaged = agent.session(sid).getRecord().assoc(Fields.FRAMES, Strings.create("damaged"));
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS, agent.getSessions().assoc(sid, damaged)));
		ACell before = agent.getRecord();
		assertThrows(IllegalArgumentException.class, () -> agent.mergeRunResult(
			null, Maps.of("changed", true), Index.of(task, Strings.create("done")),
			Maps.of("event", "complete"), sid, Vectors.of(turn("response")), Maps.of(Fields.TOTAL, 10)));
		assertEquals(before, agent.getRecord(), "a turn the session cannot take must roll back tasks, state and timeline too");
	}

	@Test
	public void externalCompletionIsClaimedIdempotentAndComposable() {
		Blob job = Blob.fromHex("01");
		Blob other = Blob.fromHex("02");
		AVector<ACell> route = Vectors.of(Maps.of(Fields.PRINCIPAL, Strings.create("did:test:bot")));
		assertTrue(agent.claimExternalTurn(sid, job, userDid, route, Strings.create("request"), false));
		assertTrue(agent.claimExternalTurn(sid, job, userDid, route, Strings.create("repeated"), false));
		assertFalse(agent.claimExternalTurn(sid, other, userDid, route, Strings.create("competing"), false));
		assertEquals(1, Session.sessionTurnCount(agent.session(sid).getRecord()));
		// The turn records who sent it and what carried it, as a native runtime's does
		AVector<ACell> conversation = rootConversation();
		ACell sent = conversation.get(conversation.count() - 1);
		assertEquals(userDid, RT.getIn(sent, Fields.CALLER));
		assertEquals(route, RT.getIn(sent, Fields.ROUTE));
		ACell claimed = agent.getRecord();
		agent.session(sid).finishExternalTurn(other, null, Strings.create("wrong job"));
		assertEquals(claimed, agent.getRecord());
		assertThrows(IllegalStateException.class, () -> agent.execute(draft -> {
			draft.session(sid).finishExternalTurn(job, Strings.create("remote"), Strings.create("response"));
			draft.setStatus(Agent.SUSPENDED);
			throw new IllegalStateException();
		}));
		assertEquals(claimed, agent.getRecord());
		agent.session(sid).finishExternalTurn(job, Strings.create("remote"), Strings.create("response"));
		assertEquals(2, Session.sessionTurnCount(agent.session(sid).getRecord()));
		assertEquals(Strings.create("remote"), RT.getIn(agent.session(sid).getRecord(), Agent.KEY_EXTERNAL, Fields.SESSION_ID));
		ACell finished = agent.getRecord();
		agent.session(sid).finishExternalTurn(job, null, Strings.create("duplicate response"));
		assertEquals(finished, agent.getRecord());
		agent.sessions().remove(sid);
		agent.session(sid).finishExternalTurn(job, null, Strings.create("late response"));
		assertNull(agent.session(sid).getRecord());
	}

	@Test
	public void migrationIsIdempotentAndRequiresIdleMatchingSnapshot() {
		AVector<ACell> legacy = seedLegacyHistory();
		ACell meta = agent.session(sid).getRecord().get(Strings.intern("meta"));
		assertFalse(agent.session(sid).migrateHistory(Vectors.empty()));
		assertTrue(agent.session(sid).migrateHistory(legacy));
		AVector<ACell> current = RT.ensureVector(agent.session(sid).getRecord().get(Fields.FRAMES));
		assertEquals(GoalTreeContext.activeConversation(RT.ensureMap(legacy.get(0))),
			GoalTreeContext.archivedConversation(RT.ensureMap(current.get(0))));
		assertEquals(meta, agent.session(sid).getRecord().get(Strings.intern("meta")));
		assertTrue(agent.session(sid).migrateHistory(current));
		assertFalse(agent.session(sid).migrateHistory(legacy));
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		assertFalse(agent.session(sid).migrateHistory(current));
	}

	@Test
	public void failedMigrationPreservesEveryFramePendingInputAndEpoch() {
		AVector<ACell> legacy = seedLegacyHistory();
		AMap<AString, ACell> unsupported = Maps.of("historyVersion", 2L, "history", Vectors.empty(), "contextStart", 0L);
		AVector<ACell> frames = legacy.conj(unsupported);
		AMap<AString, ACell> before = agent.session(sid).getRecord().assoc(Fields.FRAMES, frames)
			.assoc(Strings.intern("pending"), Vectors.of(envelope("waiting")));
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS, agent.getSessions().assoc(sid, before)));
		assertThrows(InvalidInputException.class, () -> agent.session(sid).migrateHistory(frames));
		assertEquals(before, agent.session(sid).getRecord());
		assertThrows(InvalidInputException.class,
			() -> agent.session(sid).beginCycle(EPOCH_B, Vectors.of(turn("new")), 1));
		assertEquals(before, agent.session(sid).getRecord());
	}

	@Test
	public void cycleMigrationAndCompactionCountOnlyNewTurnsAndRejectStaleReplacement() {
		seedLegacyHistory();
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, Vectors.of(turn("new")), 0));
		assertEquals(CVMLong.ONE, RT.getIn(agent.session(sid).getRecord(), "meta", "turns"));
		AVector<ACell> snapshot = RT.ensureVector(agent.session(sid).getRecord().get(Fields.FRAMES));
		assertTrue(agent.session(sid).updateFrames(EPOCH_A, frames -> frames.assoc(0,
			GoalTreeContext.compactFrame(GoalTreeContext.appendTurn(RT.ensureMap(frames.get(0)), turn("later")), "all"))));
		assertEquals(CVMLong.create(2), RT.getIn(agent.session(sid).getRecord(), "meta", "turns"));
		AMap<AString, ACell> saved = agent.session(sid).getRecord();
		assertEquals(GoalTreeContext.HISTORY_REWRITE, assertThrows(ConflictException.class,
			() -> agent.session(sid).updateFrames(EPOCH_A, frames -> snapshot)).getMessage());
		assertEquals(saved, agent.session(sid).getRecord());
		assertThrows(ConflictException.class,
			() -> agent.session(sid).updateFrames(EPOCH_A, frames -> Vectors.empty()));
	}

	@Test
	public void malformedFramesCannotBeResetByMigrationOrAppend() {
		AMap<AString, ACell> session = agent.session(sid).getRecord().assoc(Fields.FRAMES, Strings.create("damaged"));
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS, agent.getSessions().assoc(sid, session)));
		assertEquals(Agent.INVALID_SESSION_FRAMES, assertThrows(IllegalArgumentException.class,
			() -> agent.session(sid).migrateHistory(Vectors.empty())).getMessage());
		assertThrows(IllegalArgumentException.class, () -> agent.session(sid).appendRootTurn(null, turn("new")));
		assertEquals(session, agent.session(sid).getRecord());
	}

	@Test
	public void cacheTtlMeasurementsAccumulateInSessionWithoutInventingMissingUsage() {
		agent.mergeRunResult(null, null, null, Maps.empty(), sid, null,
			Maps.of(Fields.INPUT, 10, Fields.CACHE_WRITE, 12, Fields.CACHE_WRITE_5M, 0, Fields.CACHE_WRITE_1H, 12));
		assertEquals(CVMLong.ZERO, RT.getIn(agent.session(sid).getRecord(), "meta", "tokens", "cacheWrite5m"));
		assertNull(RT.getIn(agent.session(sid).getRecord(), "meta", "tokens", "cacheRead"));
		agent.mergeRunResult(null, null, null, Maps.empty(), sid, null,
			Maps.of(Fields.INPUT, 5, Fields.CACHE_WRITE, 8, Fields.CACHE_WRITE_5M, 3, Fields.CACHE_WRITE_1H, 5));
		assertEquals(CVMLong.create(20), RT.getIn(agent.session(sid).getRecord(), "meta", "tokens", "cacheWrite"));
		assertEquals(CVMLong.create(3), RT.getIn(agent.session(sid).getRecord(), "meta", "tokens", "cacheWrite5m"));
		assertEquals(CVMLong.create(17), RT.getIn(agent.session(sid).getRecord(), "meta", "tokens", "cacheWrite1h"));
	}

	@Test
	public void testInitialLoadsAreStoredOnRootFrame() {
		Blob loadedSid = Blob.fromHex("11112222333344445555666677778888");
		AMap<AString, ACell> loads = Maps.of("w/rules", Maps.of("budget", 500L));
		agent.sessions().create(loadedSid, userDid, loads);
		AMap<AString, ACell> session = agent.session(loadedSid).getRecord();

		assertNull(session.get(Fields.LOADS), "session has no parallel loads slot");
		assertEquals(loads, RT.getIn(session,
			Agent.KEY_FRAMES, CVMLong.ZERO, Fields.LOADS));
	}

	@Test
	public void testBeginCycleMigratesLegacyLoadsUnderExistingRootLoads() {
		Blob legacySid = Blob.fromHex("9999aaaabbbbccccddddeeeeffff0000");
		AMap<AString, ACell> legacyLoads = Maps.of(
			"w/outer", "legacy",
			"w/shadow", "old",
			"w/masked", "old");
		AMap<AString, ACell> frameLoads = Maps.of(
			"w/shadow", "new",
			"w/frame", "frame");
		frameLoads = frameLoads.assoc(Strings.create("w/masked"), null);
		AMap<AString, ACell> root = Maps.of(
			Agent.KEY_DESCRIPTION, Strings.EMPTY,
			Agent.KEY_CONVERSATION, Vectors.empty(),
			Fields.LOADS, frameLoads);
		AMap<AString, ACell> legacySession = Maps.of(
			"c", Maps.empty(), "pending", Vectors.empty(),
			Fields.FRAMES, Vectors.of(root), Fields.LOADS, legacyLoads);
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS,
			agent.getSessions().assoc(legacySid, legacySession)));

		assertTrue(agent.session(legacySid).beginCycle(EPOCH_A, null, 0));
		AMap<AString, ACell> migrated = agent.session(legacySid).getRecord();
		assertNull(migrated.get(Fields.LOADS));
		AMap<AString, ACell> loads = RT.ensureMap(RT.getIn(migrated,
			Agent.KEY_FRAMES, CVMLong.ZERO, Fields.LOADS));
		assertEquals(Strings.create("legacy"), loads.get(Strings.create("w/outer")));
		assertEquals(Strings.create("new"), loads.get(Strings.create("w/shadow")));
		assertEquals(Strings.create("frame"), loads.get(Strings.create("w/frame")));
		assertFalse(loads.containsKey(Strings.create("w/masked")),
			"the former inner nil mask removes the legacy outer value");
	}

	@Test
	public void testBeginCycleClaimsAppendsAndDrainsAtomically() {
		agent.session(sid).appendPending(envelope("m1"));
		agent.session(sid).appendPending(envelope("m2"));
		agent.session(sid).appendPending(envelope("m3"));

		AVector<ACell> turns = Vectors.of(turn("m1"), turn("m2"));
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, turns, 2));

		// All three effects landed together
		assertEquals(EPOCH_A, agent.session(sid).cycleEpoch(), "epoch claimed");
		assertEquals(2, rootConversation().count(), "input turns appended to frames[0]");
		AVector<ACell> pending = agent.session(sid).pending();
		assertEquals(1, pending.count(), "presented prefix drained, tail preserved");
		assertEquals(Strings.create("m3"), RT.getIn(pending.get(0), "message"));

		// meta.turns bumped by the shared helper (parity with mergeRunResult's path)
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		assertEquals(CVMLong.create(2), RT.getIn(session, "meta", "turns"));
	}

	@Test
	public void testBeginCycleMissingSessionIsNoOp() {
		Blob unknown = Blob.fromHex("ffffffffffffffffffffffffffffffff");
		long tsBefore = agent.getTs();
		assertFalse(agent.session(unknown).beginCycle(EPOCH_A, Vectors.of(turn("x")), 1));
		assertEquals(tsBefore, agent.getTs(), "no-op must not bump the record ts");
	}

	@Test
	public void testStaleEpochOverwrittenByNewCycle() {
		// A stale claim (crash remnant) is the normal resume case — a fresh
		// cycle overwrites it, after which the old epoch's writes are fenced.
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		assertTrue(agent.session(sid).beginCycle(EPOCH_B, null, 0));
		assertEquals(EPOCH_B, agent.session(sid).cycleEpoch());
	}

	@Test
	public void testBeginCycleClosesDanglingToolCallsBeforeItsInput() {
		// An interrupted cycle left a tool call without its result. The next
		// cycle's start answers it first, so the conversation stays valid for
		// the model (a tool result follows its call), and then appends the input.
		AMap<AString, ACell> call = Maps.of("id", "c1", "name", "lookup");
		AMap<AString, ACell> root = GoalTreeContext.appendTurn(GoalTreeContext.appendTurn(
			GoalTreeContext.createFrame(""), turn("question")),
			Maps.of("role", "assistant", "toolCalls", Vectors.of(call)));
		AMap<AString, ACell> session = agent.session(sid).getRecord().assoc(Fields.FRAMES, Vectors.of(root));
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS, agent.getSessions().assoc(sid, session)));

		assertTrue(agent.session(sid).beginCycle(EPOCH_A, Vectors.of(turn("next")), 0));
		AVector<ACell> conversation = rootConversation();
		assertEquals(4, conversation.count(), conversation.toString());
		assertEquals(Strings.create("tool"), RT.getIn(conversation.get(2), "role"));
		assertEquals(Strings.create("c1"), RT.getIn(conversation.get(2), "id"));
		assertEquals(GoalTreeContext.TOOL_CALL_DID_NOT_RETURN, RT.getIn(conversation.get(2), "content"));
		assertEquals(Strings.create("next"), RT.getIn(conversation.get(3), "content"));

		// A later start finds nothing left to close.
		assertTrue(agent.session(sid).beginCycle(EPOCH_B, null, 0));
		assertEquals(4, rootConversation().count());
	}

	// ========== Agent.beginCycle: the task and the session together ==========

	private static final Blob TASK = Blob.fromHex("0a");

	private ACell queueTask(String input) {
		agent.addTaskInSession(sid, userDid, null, TASK, Maps.of(Fields.INPUT, Strings.create(input),
			Fields.SESSION_ID, sid), true, null);
		return agent.getTasks().get(TASK);
	}

	@Test
	public void testCycleStartTakesTheTaskInputAndTheSessionTogether() {
		ACell picked = queueTask("work");
		agent.session(sid).appendPending(envelope("m1"));
		agent.session(sid).appendPending(envelope("m2"));
		assertEquals(Strings.create("work"), Task.nextInput(picked));

		assertEquals(Agent.CycleStart.SESSION, agent.beginCycle(TASK, picked, sid, EPOCH_A,
			Vectors.of(turn("m1"), turn("work")), agent.session(sid).pending().slice(0, 1)));
		assertNull(Task.nextInput(agent.getTasks().get(TASK)), "the task's input is marked shown");
		assertEquals(EPOCH_A, agent.session(sid).cycleEpoch(), "the session is claimed");
		assertEquals(2, rootConversation().count(), "the input is in the conversation");
		AVector<ACell> pending = agent.session(sid).pending();
		assertEquals(1, pending.count(), "only the presented prefix leaves the queue");
		assertEquals(Strings.create("m2"), RT.getIn(pending.get(0), "message"));
	}

	@Test
	public void testCycleStartTakesNothingWhenTheTaskMovedSincePicked() {
		ACell picked = queueTask("work");
		agent.session(sid).appendPending(envelope("m1"));
		assertTrue(agent.appendTaskContinuation(TASK, sid, envelope("more"), null));
		ACell before = agent.getRecord();

		assertEquals(Agent.CycleStart.MOVED, agent.beginCycle(TASK, picked, sid, EPOCH_A,
			Vectors.of(turn("m1"), turn("work")), agent.session(sid).pending().slice(0, 1)));
		assertEquals(before, agent.getRecord(), "neither the task nor the session is touched");
	}

	/** A chat cancelled as it is picked leaves the queue; the message behind it is not taken in its place. */
	@Test
	public void testCycleStartTakesNothingWhenItsMessagesMovedSincePicked() {
		Blob chat = Blob.fromHex("c4a7");
		agent.session(sid).appendPending(envelope("m1").assoc(Fields.JOB_ID, chat));
		agent.session(sid).appendPending(envelope("m2"));
		AVector<ACell> picked = agent.session(sid).pending().slice(0, 1);
		agent.session(sid).removePendingJob(chat);
		ACell before = agent.getRecord();

		assertEquals(Agent.CycleStart.MOVED,
			agent.beginCycle(null, null, sid, EPOCH_A, Vectors.of(turn("m1")), picked));
		assertEquals(before, agent.getRecord());
	}

	@Test
	public void testCycleStartWithoutItsSessionStillTakesTheTaskInput() {
		ACell picked = queueTask("work");
		agent.sessions().remove(sid);

		assertEquals(Agent.CycleStart.NO_SESSION, agent.beginCycle(TASK, picked, sid, EPOCH_A,
			Vectors.of(turn("work")), null));
		assertNull(Task.nextInput(agent.getTasks().get(TASK)), "the task's input is marked shown");
	}

	// ========== updateSessionFrames (epoch fence) ==========

	@Test
	public void testUpdateSessionFramesAppliesUnderOwnEpoch() {
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		assertTrue(agent.session(sid).updateFrames(EPOCH_A,
			frames -> frames.conj(Maps.of(Strings.create("description"), Strings.create("child")))));
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		assertEquals(2, RT.ensureVector(session.get(Agent.KEY_FRAMES)).count(),
			"child frame appended (root + child)");
	}

	@Test
	public void testUpdateSessionFramesFencedByEpoch() {
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		AMap<AString, ACell> before = agent.session(sid).getRecord();

		// A superseded cycle (wrong epoch) must be rejected with no write —
		// this is the zombie-writer fence (I1).
		assertFalse(agent.session(sid).updateFrames(EPOCH_B,
			frames -> frames.conj(Maps.of(Strings.create("description"), Strings.create("zombie")))));
		assertEquals(before, agent.session(sid).getRecord(), "fenced write must leave the session untouched");
	}

	@Test
	public void testUpdateSessionFramesRejectedAfterMergeClearsEpoch() {
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		mergeMinimalCycle();
		assertFalse(agent.session(sid).updateFrames(EPOCH_A, frames -> frames.conj(turn("late"))),
			"a completed cycle's epoch is cleared — its writes must be fenced");
	}

	@Test
	public void testUpdateSessionFramesMissingSessionReturnsFalse() {
		Blob unknown = Blob.fromHex("ffffffffffffffffffffffffffffffff");
		assertFalse(agent.session(unknown).updateFrames(null, frames -> frames.conj(turn("x"))));
	}

	@Test
	public void testUpdateSessionFramesNoChangeSkipsTsBump() {
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		long tsBefore = agent.getTs();
		assertTrue(agent.session(sid).updateFrames(EPOCH_A, frames -> frames),
			"identity update applies (returns true) without writing");
		assertEquals(tsBefore, agent.getTs(), "no-change update must not bump the record ts");
	}

	// ========== mergeRunResult clears inCycle ==========

	@Test
	public void testMergeClearsInCycle() {
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));
		assertEquals(EPOCH_A, agent.session(sid).cycleEpoch());
		mergeMinimalCycle();
		assertNull(agent.session(sid).cycleEpoch(),
			"merge must release the cycle claim in the same CAS");
	}

	// ========== inCycle is not work ==========

	@Test
	public void testInCycleDoesNotCountAsWork() {
		// Drain everything: the epoch remains only as a live write fence. It is
		// not a durable instruction to resume the interrupted execution.
		agent.session(sid).appendPending(envelope("m1"));
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, Vectors.of(turn("m1")), 1));
		assertEquals(0, agent.session(sid).pending().count());

		assertFalse(agent.sessions().hasPending(), "inCycle must not count as queued work");
		assertNull(agent.sessions().oldestWithPending(), "inCycle session must not be pickable");

		mergeMinimalCycle();
		assertFalse(agent.sessions().hasPending(), "merged cycle with empty pending is quiescent");
		assertNull(agent.sessions().oldestWithPending());
	}

	// ========== CAS contention: intake vs frame writes ==========

	@Test
	public void testConcurrentIntakeAndFrameWritesLoseNothing() throws Exception {
		final int MESSAGES = 200;
		final int FRAME_WRITES = 200;
		assertTrue(agent.session(sid).beginCycle(EPOCH_A, null, 0));

		Thread intake = new Thread(() -> {
			for (int i = 0; i < MESSAGES; i++) {
				agent.session(sid).appendPending(envelope("m" + i));
			}
		});
		intake.start();
		List<Boolean> results = new ArrayList<>();
		for (int i = 0; i < FRAME_WRITES; i++) {
			final int n = i;
			results.add(agent.session(sid).updateFrames(EPOCH_A,
				frames -> frames.conj(Maps.of(Strings.create("description"), Strings.create("f" + n)))));
		}
		intake.join(10_000);
		assertFalse(intake.isAlive());

		assertTrue(results.stream().allMatch(Boolean::booleanValue),
			"every fenced frame write under the live epoch must apply");
		assertEquals(MESSAGES, agent.session(sid).pending().count(),
			"no intake envelope lost under contention");
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		assertEquals(1 + FRAME_WRITES,
			RT.ensureVector(session.get(Agent.KEY_FRAMES)).count(),
			"no frame write lost under contention (root + appended)");
	}

	// ========== helper ==========

	/** Minimal end-of-cycle merge for this session: no turns — exercises
	 *  exactly the inCycle clear. */
	private void mergeMinimalCycle() {
		AMap<AString, ACell> timelineEntry = Maps.of(
			Strings.create("op"), Strings.create("test-cycle"));
		agent.mergeRunResult(null, Maps.empty(), null,
			timelineEntry, sid, null, null);
	}

	// ========== The cycle claim (AGENT_LOOP.md §2.5.1) ==========

	private static final AMap<AString, ACell> DONE = Maps.of(Fields.ID, TASK, Fields.STATUS, covia.grid.Status.COMPLETE);

	@Test
	public void testACycleClaimsTheAgentAndItsSession() {
		assertEquals(Agent.CycleStart.SESSION, agent.beginCycle(null, null, sid, EPOCH_A, null, null));
		assertTrue(agent.holdsClaim(EPOCH_A));
		assertFalse(agent.holdsClaim(EPOCH_B));
		assertEquals(EPOCH_A, agent.session(sid).cycleEpoch(), "the session carries the same claim");
	}

	@Test
	public void testACycleWithNeitherTaskNorSessionIsClaimedToo() {
		assertEquals(Agent.CycleStart.NO_SESSION, agent.beginCycle(null, null, null, EPOCH_A, null, null));
		assertTrue(agent.holdsClaim(EPOCH_A));
	}

	@Test
	public void testACycleThatPickedOnlyAGoneSessionTakesNothing() {
		agent.sessions().remove(sid);
		AMap<AString, ACell> before = agent.getRecord();
		assertEquals(Agent.CycleStart.MOVED, agent.beginCycle(null, null, sid, EPOCH_A, null, null));
		assertEquals(before, agent.getRecord(), "no claim is issued");
	}

	@Test
	public void testEveryStopRevokesTheClaimInItsOwnWrite() {
		for (Runnable stop : new Runnable[] {
				() -> agent.suspend(userDid, Strings.create("stop")),
				() -> agent.suspend(Strings.create("fault")),
				() -> agent.setStatus(Agent.TERMINATED),
				() -> agent.terminate(),
				agent::revokeClaim}) {
			agent.setStatus(Agent.SLEEPING);
			assertEquals(Agent.CycleStart.SESSION, agent.beginCycle(null, null, sid, EPOCH_A, null, null));
			stop.run();
			assertFalse(agent.holdsClaim(EPOCH_A), "the claim is revoked");
			assertNull(agent.session(sid).cycleEpoch(), "with its session's copy");
			assertNull(agent.getRecord().get(Agent.KEY_IN_CYCLE));
			agent.tryResume();
		}
	}

	@Test
	public void testAStoppedAgentIsIssuedNoClaim() {
		for (AString stopped : new AString[] {Agent.SUSPENDED, Agent.TERMINATED}) {
			agent.setStatus(stopped);
			AMap<AString, ACell> before = agent.getRecord();
			assertEquals(Agent.CycleStart.STOPPED, agent.beginCycle(null, null, sid, EPOCH_A, null, null));
			assertEquals(before, agent.getRecord(), stopped + ": nothing is taken");
		}
	}

	@Test
	public void testResumeIssuesNoClaim() {
		agent.beginCycle(null, null, sid, EPOCH_A, null, null);
		agent.suspend(userDid, Strings.create("stop"));
		assertTrue(agent.tryResume());
		assertFalse(agent.holdsClaim(EPOCH_A), "the stopped cycle stays stopped");
	}

	@Test
	public void testOnlyTheCycleHoldingTheClaimResolvesItsTask() {
		ACell picked = queueTask("work");
		agent.beginCycle(TASK, picked, sid, EPOCH_A, Vectors.of(turn("work")), null);
		long revision = Task.revision(agent.getTasks().get(TASK));
		agent.suspend(userDid, Strings.create("stop"));
		assertNull(agent.resolveTask(TASK, revision, EPOCH_A, DONE), "a stopped cycle cannot resolve its task");
		assertNotNull(agent.getTasks().get(TASK), "the task stays queued");

		assertTrue(agent.tryResume());
		agent.beginCycle(TASK, agent.getTasks().get(TASK), sid, EPOCH_B, null, null);
		assertNull(agent.resolveTask(TASK, revision, EPOCH_A, DONE), "nor after a later cycle claims the agent");
		assertNotNull(agent.resolveTask(TASK, revision, EPOCH_B, DONE), "the cycle holding the claim does");
	}

	@Test
	public void testTheMergeEndsTheClaim() {
		agent.beginCycle(null, null, sid, EPOCH_A, null, null);
		mergeMinimalCycle();
		assertFalse(agent.holdsClaim(EPOCH_A));
		assertNull(agent.getRecord().get(Agent.KEY_IN_CYCLE));
	}

	@Test
	public void testAStoppedCycleIsRecordedWithItsStop() {
		agent.beginCycle(null, null, sid, EPOCH_A, null, null);
		agent.suspend(userDid, Strings.create("review"));
		agent.recordStoppedCycle(Maps.of(Fields.CANCELLED, convex.core.data.prim.CVMBool.TRUE));
		AVector<ACell> timeline = agent.getTimeline();
		assertEquals(1, timeline.count());
		assertEquals(agent.getRecord().get(Agent.KEY_SUSPENSION),
			RT.getIn(timeline.get(0), Agent.KEY_SUSPENSION), "the entry names the stop");

		agent.setStatus(Agent.TERMINATED);
		agent.recordStoppedCycle(Maps.of(Fields.CANCELLED, convex.core.data.prim.CVMBool.TRUE));
		assertEquals(1, agent.getTimeline().count(), "a terminated agent is written no more");
	}
}
