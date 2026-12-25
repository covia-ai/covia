package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.Utils;
import convex.lattice.cursor.DefaultCursor;
import covia.adapter.TestAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.grid.Job;
import covia.grid.Status;

/**
 * Tests for the per-venue grid {@link Scheduler}. Firing is exercised
 * deterministically via {@link Scheduler#trigger} (fire-by-handle). Owner
 * isolation makes these safe under the shared parallel engine. Firing by an
 * update is {@link SteppedSchedulerTest} and {@link BothClocksTest}. See
 * {@code venue/docs/GRID_SCHEDULER.md}.
 */
public class SchedulerTest {

	private final Engine engine = TestEngine.ENGINE;
	private Scheduler sched;
	private AString did;
	private RequestContext ctx;

	/** How far ahead {@link #future} schedules: never due on the shared engine's held clock. */
	private static final long HOUR = 3_600_000L;

	private static AString s(String x) { return Strings.create(x); }

	@BeforeEach
	public void setup(TestInfo info) {
		sched = engine.gridScheduler();
		did = TestEngine.uniqueDID(info);
		ctx = RequestContext.of(did);
	}

	private long future() { return System.currentTimeMillis() + HOUR; }

	/** A real agent of the test's user, acting as it does now: nothing fires as an agent that does not exist. */
	private RequestContext agent(String id, AVector<ACell> caps) {
		AMap<AString, ACell> config = (caps == null) ? Maps.empty() : Maps.of(Config.CAPS, caps);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, config), ctx).awaitResult(5000);
		return engine.context(did, covia.grid.Principals.agentDID(did, s(id)));
	}

	private void deleteAgent(String id) {
		engine.jobs().invokeOperation("v/ops/agent/delete", Maps.of(Fields.AGENT_ID, id), ctx).awaitResult(5000);
	}

	private static AMap<AString, ACell> everyHour() {
		return Maps.of(Schedule.K_EVERY, CVMLong.create(HOUR));
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> asMap(ACell c) { return (AMap<AString, ACell>) c; }

	/** The caller's single listed event (these tests keep exactly one). */
	private static AMap<AString, ACell> only(AVector<ACell> list) {
		assertEquals(1, list.count(), "expected exactly one scheduled event: " + list);
		return asMap(list.get(0));
	}

	// ----------------------------------------------------------- fire via trigger

	/** An event belongs to its caller's account, read from its DID, so a principal acting in another account cannot schedule. */
	@Test
	public void testAPrincipalActingOutsideItsDIDsAccountCannotSchedule() {
		AString agentShaped = s(did + ":g:not-an-agent");
		RequestContext bearer = engine.context(agentShaped);
		assertEquals(agentShaped, bearer.getUserDID(), "an agent-shaped DID a bearer names is its own namespace");
		AuthException refused = assertThrows(AuthException.class,
			() -> sched.schedule(s("v/test/ops/echo"), s("x"), bearer, future()));
		assertEquals(Scheduler.NOT_ITS_ACCOUNT.formatted(agentShaped, agentShaped), refused.getMessage());
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testScheduleRetainsExtensibleRecordShape() {
		Blob first = sched.schedule(s("v/test/ops/echo"), s("one"), ctx, future());
		var cursor = engine.getVenueState().schedule().cursor();
		AMap<AString, ACell> record = assertInstanceOf(AMap.class, cursor.get());
		assertInstanceOf(CVMLong.class, record.get(Fields.UPDATED));
		assertInstanceOf(Index.class, record.get(Schedule.K_EVENTS));

		// An events mutation must update the field in place, not rebuild the
		// scheduler record and discard future sibling metadata.
		AString marker = Strings.create("test-marker-" + did);
		cursor.updateAndGet(value -> ((AMap<AString, ACell>) value)
			.assoc(marker, Strings.create("keep")));
		Blob second = sched.schedule(s("v/test/ops/echo"), s("two"), ctx, future() + 1);
		assertEquals(Strings.create("keep"),
			((AMap<AString, ACell>) cursor.get()).get(marker));

		assertTrue(sched.cancel(first, ctx));
		assertTrue(sched.cancel(second, ctx));
		cursor.updateAndGet(value -> ((AMap<AString, ACell>) value).dissoc(marker));
	}

	@Test
	public void testTriggerRunsOperation() throws Exception {
		ACell input = Maps.of(s("hello"), s("world"));
		Blob handle = sched.schedule(s("v/test/ops/echo"), input, ctx, future());

		// trigger fires now, ahead of time, returning the op's result.
		ACell result = sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS);
		assertEquals(input, result, "echo should return its input");

		// Event consumed — gone from the owner's list.
		assertTrue(sched.list(ctx).isEmpty(), "triggered event should be removed");
	}

	/** A fire runs as its actor would invoke the operation now. */
	@Test
	public void testFireRunsAsTheActorNow() {
		AVector<ACell> invoke = Vectors.of(Maps.of(Capability.CAN, s("invoke")));
		RequestContext worker = agent("worker", invoke);
		Blob own = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future());
		Blob agents = sched.schedule(s("v/test/ops/echo"), s("x"), worker, future());
		Schedule state = engine.getVenueState().schedule();

		RequestContext fired = sched.fireContext(state.find(own).rec());
		assertEquals(did, fired.getAuthorityDID());
		assertNull(fired.getCaps());

		fired = sched.fireContext(state.find(agents).rec());
		assertEquals(worker.getAuthorityDID(), fired.getAuthorityDID());
		assertEquals(did, fired.getUserDID());
		assertEquals(invoke, fired.getCaps());

		// Narrowing the agent narrows what its queued work may do.
		AVector<ACell> narrower = Vectors.of(Maps.of(Capability.CAN, s("crud/read")));
		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "worker",
			Fields.CONFIG, Maps.of(Config.CAPS, narrower)), ctx).awaitResult(5000);
		assertEquals(narrower, sched.fireContext(state.find(agents).rec()).getCaps());

		assertTrue(sched.cancel(own, ctx));
		assertTrue(sched.cancel(agents, ctx));
	}

	@Test
	public void testAgentFireRunsInItsOwnersNamespace() throws Exception {
		AVector<ACell> caps = Vectors.of(Maps.of(Capability.CAN, s("invoke")));
		RequestContext agent = agent("worker", caps);
		Blob handle = sched.schedule(s("v/test/ops/capturectx"), Maps.empty(), agent, future());
		TestAdapter.CAPTURED_CTX.remove(did);
		sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS);
		RequestContext fired = TestAdapter.CAPTURED_CTX.get(did);
		assertNotNull(fired, "the fire ran in the owner's namespace");
		assertEquals(agent.getAuthorityDID(), fired.getAuthorityDID());
		assertEquals(caps, fired.getCaps());
	}

	/** An event scheduled under admin/sudo is the user's own, and fires as the user. */
	@Test
	public void testAnEventScheduledUnderSudoIsTheUsers() throws Exception {
		AKeyPair ownerKey = AKeyPair.generate();
		AKeyPair delegateKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		AString delegate = UCAN.toDIDKey(delegateKey.getAccountKey());
		engine.getVenueState().users().create(owner);
		engine.getVenueState().users().create(delegate);
		AString grant = UCAN.create(ownerKey, delegateKey.getAccountKey(),
			(System.currentTimeMillis() / 1000) + 3600,
			Vectors.of(Capability.create(owner, Abilities.ADMIN_SUDO)), Vectors.empty()).toJWT(ownerKey);
		RequestContext delegateCtx = engine.withTransportGrants(RequestContext.of(delegate), Vectors.of(grant));
		Blob asUser = sched.schedule(s("v/test/ops/capturectx"), Maps.empty(), engine.sudoContext(delegateCtx, owner), future());
		TestAdapter.CAPTURED_CTX.remove(owner);
		sched.trigger(asUser, RequestContext.of(owner)).get(5, TimeUnit.SECONDS);
		assertEquals(owner, TestAdapter.CAPTURED_CTX.get(owner).getAuthorityDID(), "scheduled under sudo, it is the user's");
	}

	/**
	 * An event that calls user:sudo enters it when it fires, its grant checked
	 * then as any request's would be: with admin/sudo on the user it runs as
	 * the user, called by the delegate; without one it is refused.
	 */
	@Test
	public void testAnEventEntersSudoWhenItFires() throws Exception {
		AKeyPair ownerKey = AKeyPair.generate();
		AKeyPair delegateKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		AString delegate = UCAN.toDIDKey(delegateKey.getAccountKey());
		engine.getVenueState().users().create(owner);
		engine.getVenueState().users().create(delegate);
		AString grant = UCAN.create(ownerKey, delegateKey.getAccountKey(),
			(System.currentTimeMillis() / 1000) + 3600,
			Vectors.of(Capability.create(owner, Abilities.ADMIN_SUDO)), Vectors.empty()).toJWT(ownerKey);
		RequestContext delegateCtx = engine.withTransportGrants(RequestContext.of(delegate), Vectors.of(grant));
		AMap<AString, ACell> asOwner = Maps.of(Fields.DID, owner, Fields.OPERATION, "v/test/ops/capturectx");

		Blob granted = sched.schedule(s("v/ops/user/sudo"), asOwner, delegateCtx, future());
		TestAdapter.CAPTURED_CTX.remove(owner);
		sched.trigger(granted, delegateCtx).get(5, TimeUnit.SECONDS);
		RequestContext fired = TestAdapter.CAPTURED_CTX.get(owner);
		assertNotNull(fired, "it ran as the user");
		assertEquals(owner, fired.getAuthorityDID());
		assertEquals(delegate, fired.getCaller(), "called by the delegate");

		RequestContext ungrantedCtx = RequestContext.of(delegate);
		Blob ungranted = sched.schedule(s("v/ops/user/sudo"), asOwner, ungrantedCtx, future());
		TestAdapter.CAPTURED_CTX.remove(owner);
		assertThrows(ExecutionException.class, () -> sched.trigger(ungranted, ungrantedCtx).get(5, TimeUnit.SECONDS));
		assertNull(TestAdapter.CAPTURED_CTX.get(owner), "without admin/sudo it never ran as the user");
	}

	/** An agent's step acts as the agent, so what it schedules fires as the agent. */
	@Test
	public void testAStepSchedulesAsItsAgent() {
		AVector<ACell> caps = Vectors.of(Maps.of(Capability.CAN, s("invoke")));
		RequestContext worker = agent("stepper", caps);
		RequestContext step = engine.stepContext(ctx, s("stepper"));
		assertEquals(worker.getAuthorityDID(), step.getAuthorityDID());
		assertEquals(did, step.getUserDID());
		assertEquals(caps, step.getCaps());

		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), step, future());
		RequestContext fired = sched.fireContext(engine.getVenueState().schedule().find(handle).rec());
		assertEquals(worker.getAuthorityDID(), fired.getAuthorityDID());
		assertEquals(caps, fired.getCaps());
		assertTrue(sched.cancel(handle, ctx));
	}

	@Test
	public void testDeletingAnAgentRemovesItsEvents() {
		RequestContext agent = agent("leaver", null);
		Blob once = sched.schedule(s("v/test/ops/echo"), s("once"), agent, future());
		Blob hourly = sched.schedule(s("v/test/ops/echo"), s("hourly"), agent, future(), everyHour(), null);
		Blob mine = sched.schedule(s("v/test/ops/echo"), s("mine"), ctx, future());
		Schedule state = engine.getVenueState().schedule();
		assertEquals(convex.core.data.Sets.of(once, hourly), state.scheduledBy(agent.getAuthorityDID()));

		deleteAgent("leaver");
		assertNull(state.find(once));
		assertNull(state.find(hourly));
		assertTrue(state.scheduledBy(agent.getAuthorityDID()).isEmpty());
		assertNotNull(state.find(mine), "the owner's own events stay");
		assertTrue(sched.cancel(mine, ctx));
	}

	@Test
	public void testTheReverseIndexFollowsARecurringEvent() {
		RequestContext agent = agent("repeater", null);
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("tick"), agent, future(), everyHour(), null);
		Schedule state = engine.getVenueState().schedule();
		state.recordFire(state.find(handle), System.currentTimeMillis(), true, null);
		Blob moved = state.find(handle).key();
		assertNotEquals(handle, moved, "a recurring fire re-keys the event at its next slot");
		assertEquals(convex.core.data.Sets.of(moved), state.scheduledBy(agent.getAuthorityDID()));

		assertTrue(sched.cancel(handle, ctx));
		assertTrue(state.scheduledBy(agent.getAuthorityDID()).isEmpty());
	}

	@Test
	public void testAnEventOutlivingItsAgentIsDroppedWhenItComesDue() {
		// No agent record, as for an event scheduled before the reverse index recorded it.
		RequestContext ghost = RequestContext.ofAgent(did, s("ghost"));
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("boo"), ghost, future(), everyHour(), null);
		ExecutionException ex = assertThrows(ExecutionException.class,
			() -> sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));
		assertInstanceOf(NotFoundException.class, ex.getCause());
		assertEquals(Scheduler.AGENT_GONE.formatted(ghost.getAuthorityDID()), ex.getCause().getMessage());
		Schedule state = engine.getVenueState().schedule();
		assertNull(state.find(handle), "a recurring event is dropped, not rescheduled");
		assertTrue(state.scheduledBy(ghost.getAuthorityDID()).isEmpty());
	}

	@Test
	public void testCancelRemovesEvent() {
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future());
		assertEquals(1, sched.list(ctx).count());

		assertTrue(sched.cancel(handle, ctx), "cancel of a present event returns true");
		assertTrue(sched.list(ctx).isEmpty());
		assertFalse(sched.cancel(handle, ctx), "cancel of a missing event returns false");

		// A cancelled handle can no longer be triggered.
		CompletableFuture<ACell> f = sched.trigger(handle, ctx);
		assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
	}

	// ------------------------------------------------------- listing & ordering

	@Test
	public void testListIsOwnerScopedAndTimeOrdered() {
		long base = future();
		sched.schedule(s("v/test/ops/echo"), s("c"), ctx, base + 2000);
		sched.schedule(s("v/test/ops/echo"), s("a"), ctx, base);
		sched.schedule(s("v/test/ops/echo"), s("b"), ctx, base + 1000);

		// A different owner's event must not appear in this caller's list.
		RequestContext other = RequestContext.of(TestEngine.uniqueDID("SchedulerTest-other"));
		sched.schedule(s("v/test/ops/echo"), s("z"), other, base + 500);

		AVector<ACell> list = sched.list(ctx);
		assertEquals(3, list.count(), "only the caller's own events");

		long prev = Long.MIN_VALUE;
		for (long i = 0; i < list.count(); i++) {
			@SuppressWarnings("unchecked")
			var rec = (convex.core.data.AMap<AString, ACell>) list.get(i);
			long t = ((CVMLong) rec.get(Schedule.K_TIME)).longValue();
			assertTrue(t >= prev, "list must be time-ordered (head = soonest due)");
			prev = t;
		}

		// Cleanup (shared engine).
		for (long i = 0; i < list.count(); i++) {
			@SuppressWarnings("unchecked")
			var rec = (convex.core.data.AMap<AString, ACell>) list.get(i);
			sched.cancel((Blob) rec.get(Schedule.K_HANDLE), ctx);
		}
		sched.cancel((Blob) ((convex.core.data.AMap<?, ?>) sched.list(other).get(0))
			.get(Schedule.K_HANDLE), other);
	}

	// --------------------------------------------- describing events (#583)

	/** The stored record for {@code handle}, read straight from the events index. */
	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> stored(Blob handle) {
		AMap<AString, ACell> record = asMap(engine.getVenueState().schedule().cursor().get());
		return asMap(((Index<Blob, ACell>) record.get(Schedule.K_EVENTS)).get(handle));
	}

	@Test
	public void testListSaysWhoScheduledAndWhen() {
		long before = engine.currentTimestamp().longValue();
		Blob mine = sched.schedule(s("v/test/ops/echo"), s("mine"), ctx, future());
		long after = engine.currentTimestamp().longValue();
		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertEquals(did, rec.get(Schedule.K_CALLER), "a user's own event names the user");
		assertFalse(rec.containsKey(Fields.OWNER), "and no owner");
		long created = ((CVMLong) rec.get(Schedule.K_CREATED)).longValue();
		assertTrue(created >= before && created <= after, "created is the scheduling time");
		assertTrue(sched.cancel(mine, ctx));

		// An agent schedules into its owner's account, and is named as the caller.
		RequestContext agent = RequestContext.ofAgent(did, s("helper"));
		Blob queued = sched.schedule(s("v/test/ops/echo"), s("theirs"), agent, future());
		rec = only(sched.list(ctx));
		assertEquals(agent.getAuthorityDID(), rec.get(Schedule.K_CALLER), "an agent's event names the agent");
		assertFalse(stored(queued).containsKey(Fields.OWNER), "naming no owner");
		assertEquals(did, Schedule.accountOf(stored(queued)), "it belongs to the agent's owner, read from its DID");
		assertTrue(sched.cancel(queued, ctx));
	}

	@Test
	public void testListNeverShowsCapturedAuthority() {
		AVector<ACell> proofs = Vectors.of(s("proof"));
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx.withProofs(proofs), future());
		assertEquals(proofs, RT.getIn(stored(handle), Schedule.K_CONTEXT, Fields.PROOFS), "proofs are presented again when it fires");
		assertFalse(stored(handle).containsKey(s("caps")), "a fire takes its actor's caps as they are then");

		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertFalse(rec.containsKey(Schedule.K_CONTEXT), "its state is authority, not description");
		assertFalse(rec.containsKey(Fields.PROOFS));
		assertTrue(sched.cancel(handle, ctx));
	}

	/** Listed input hides what a job record would hide; the stored input, which firing replays, keeps it. */
	@Test
	public void testListRedactsDeclaredSecretFields() {
		AMap<AString, ACell> input = Maps.of(s("seed"), s("raw-seed-value"), s("source"), s("(+ 1 2)"));
		Blob handle = sched.schedule(s("v/ops/convex/transact"), input, ctx, future());

		ACell listed = only(sched.list(ctx)).get(Schedule.K_INPUT);
		assertEquals(Fields.HIDDEN, asMap(listed).get(s("seed")), "secretFields are hidden");
		assertEquals(s("(+ 1 2)"), asMap(listed).get(s("source")), "other fields are shown");
		assertEquals(input, stored(handle).get(Schedule.K_INPUT), "the stored input is untouched");
		assertTrue(sched.cancel(handle, ctx));

		// An undeclared input is listed as given.
		Blob plain = sched.schedule(s("v/test/ops/echo"), input, ctx, future());
		assertEquals(input, only(sched.list(ctx)).get(Schedule.K_INPUT));
		assertTrue(sched.cancel(plain, ctx));
	}

	/** With no definition, the secret fields are unknown, so the input is withheld. */
	@Test
	public void testListWithholdsInputOfUnresolvableOp() {
		Blob handle = sched.schedule(s("v/no/such/op"), Maps.of(s("token"), s("raw")), ctx, future());
		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertFalse(rec.containsKey(Schedule.K_INPUT), "input withheld: " + rec);
		assertEquals(s("v/no/such/op"), rec.get(Schedule.K_OP), "the event itself still lists");
		assertTrue(sched.cancel(handle, ctx));
	}

	@Test
	public void testDescriptionIsStoredAndListed() {
		AString text = s("Check Moltbook and summarise anything new");
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future(), null, null, text);
		assertEquals(text, only(sched.list(ctx)).get(Schedule.K_DESCRIPTION));
		assertTrue(sched.cancel(handle, ctx));

		Blob bare = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future());
		assertFalse(only(sched.list(ctx)).containsKey(Schedule.K_DESCRIPTION), "optional");
		assertTrue(sched.cancel(bare, ctx));
	}

	@Test
	public void testValidateDescription() {
		assertNull(Scheduler.validateDescription(null));
		AString longest = s("d".repeat(Scheduler.MAX_DESCRIPTION_CHARS));
		assertEquals(longest, Scheduler.validateDescription(longest));

		InvalidInputException notString = assertThrows(InvalidInputException.class,
			() -> Scheduler.validateDescription(CVMLong.create(42)));
		assertEquals(Scheduler.DESCRIPTION_NOT_STRING, notString.getMessage());

		AString tooLong = s("d".repeat(Scheduler.MAX_DESCRIPTION_CHARS + 1));
		InvalidInputException overLong = assertThrows(InvalidInputException.class,
			() -> sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future(), null, null, tooLong));
		assertEquals(Scheduler.DESCRIPTION_TOO_LONG, overLong.getMessage());
		assertTrue(sched.list(ctx).isEmpty(), "a refused event is not scheduled");
	}

	/** An event stored before description and created were recorded still lists, without them. */
	@Test
	public void testLegacyEventListsWithoutNewFields() {
		long time = future();
		byte[] bs = new byte[16];
		Utils.writeLong(bs, 0, time);
		Utils.writeLong(bs, 8, ThreadLocalRandom.current().nextLong());
		Blob key = Blob.wrap(bs);
		AMap<AString, ACell> legacy = Maps.of(
			Schedule.K_OP, s("v/test/ops/echo"),
			Schedule.K_CALLER, did,
			Schedule.K_TIME, CVMLong.create(time),
			Schedule.K_INPUT, s("legacy"));
		DefaultCursor.create(engine.getVenueState().schedule().cursor(), Maps.empty()).path(Schedule.K_EVENTS).updateAndGet(cur -> {
			@SuppressWarnings("unchecked")
			Index<Blob, ACell> events = (cur instanceof Index) ? (Index<Blob, ACell>) cur : Index.none();
			return events.assoc(key, legacy);
		});

		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertEquals(key, rec.get(Schedule.K_HANDLE));
		assertEquals(s("legacy"), rec.get(Schedule.K_INPUT));
		assertFalse(rec.containsKey(Schedule.K_DESCRIPTION), "description: " + rec);
		assertFalse(rec.containsKey(Schedule.K_CREATED), "created: " + rec);
		assertTrue(sched.cancel(key, ctx));
	}

	// ----------------------------------------------------------------- ownership

	@Test
	public void testOwnershipEnforced() {
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future());
		RequestContext intruder = RequestContext.of(TestEngine.uniqueDID("SchedulerTest-intruder"));

		// Cancel by a non-owner is rejected and leaves the event in place.
		assertThrows(AuthException.class, () -> sched.cancel(handle, intruder));
		// Trigger by a non-owner fails the returned future.
		ExecutionException ex = assertThrows(ExecutionException.class,
			() -> sched.trigger(handle, intruder).get(5, TimeUnit.SECONDS));
		assertTrue(ex.getCause() instanceof AuthException);

		// Still present and cancellable by its real owner.
		assertTrue(sched.cancel(handle, ctx));
	}

	// ------------------------------------------- captured-authority (no escalation)

	/**
	 * The owner's caps are captured at schedule time and re-enforced at fire
	 * time: a deferred op the caps do not cover is denied — exactly as it would
	 * be on the immediate {@code invokeOperation} path. Guards against the
	 * scheduler firing under more authority than the owner held. The owner
	 * triggers it, and it fires as the agent that scheduled it.
	 */
	@Test
	public void testCapsReplayDeniesUncoveredOp() {
		AVector<ACell> caps = Vectors.of(Maps.of(
			s("with"), s("w/allowed"),
			s("can"),  s("crud/read")),
			Maps.of("with", "v/ops/covia/read", "can", "invoke"));
		RequestContext capCtx = agent("scoped", caps);

		Blob handle = sched.schedule(s("v/ops/covia/read"),
			Maps.of(s("path"), s("w/forbidden/x")), capCtx, future());

		ExecutionException ex = assertThrows(ExecutionException.class,
			() -> sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));
		assertFalse(ex.getCause().getMessage().isBlank(),
			"captured caps must be enforced at fire time");
	}

	@Test
	public void testCapsReplayAllowsCoveredOp() throws Exception {
		AVector<ACell> caps = Vectors.of(Maps.of(
			s("with"), s("w/allowed"),
			s("can"),  s("crud/read")),
			Maps.of("with", "v/ops/covia/read", "can", "invoke"));
		RequestContext capCtx = agent("scoped", caps);

		Blob handle = sched.schedule(s("v/ops/covia/read"),
			Maps.of(s("path"), s("w/allowed/nothing")), capCtx, future());

		ACell result = sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS);
		assertTrue(result != null, "a caps-covered deferred op must run, not be denied");
	}

	// --------------------------------------------------------------- recurrence

	@Test
	public void testNextTimeKeepsPhaseAndSkipsMissedSlots() {
		AMap<AString, ACell> every = Maps.of(Schedule.K_EVERY, CVMLong.create(10));
		assertEquals(10, Scheduler.nextTime(every, 0, 5), "normal advance: time + every");
		assertEquals(20, Scheduler.nextTime(every, 0, 10), "the slot at now has just fired");
		assertEquals(30, Scheduler.nextTime(every, 0, 25), "missed slots 10 and 20 are skipped, phase kept");
		assertEquals(1010, Scheduler.nextTime(every, 1000, 1004), "phase anchored at the original time");
	}

	@Test
	public void testValidateRepeatAcceptsOnlyEvery() {
		assertEquals(everyHour(), Scheduler.validateRepeat(everyHour()));
		assertThrows(InvalidInputException.class, () ->
			Scheduler.validateRepeat(Maps.of(s("cron"), s("0 9 * * 1-5"))),
			"unknown recurrence forms are rejected, not guessed at");
		assertThrows(InvalidInputException.class, () ->
			Scheduler.validateRepeat(Maps.of(Schedule.K_EVERY, CVMLong.create(HOUR), s("cron"), s("x"))),
			"extra keys are rejected");
		assertThrows(InvalidInputException.class, () ->
			Scheduler.validateRepeat(Maps.of(Schedule.K_EVERY, CVMLong.create(Scheduler.MIN_REPEAT_MS - 1))),
			"below the floor");
		assertThrows(InvalidInputException.class, () ->
			Scheduler.validateRepeat(Maps.of(Schedule.K_EVERY, s("3600000"))),
			"every must be an integer");
	}


	@Test
	public void testTriggerRecurringKeepsSchedule() throws Exception {
		long t = future();
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, t, everyHour(), null);

		assertEquals(s("x"), sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));

		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertEquals(handle, rec.get(Schedule.K_HANDLE), "time unchanged, so the key is unchanged");
		assertEquals(CVMLong.create(t), rec.get(Schedule.K_TIME), "an early trigger does not disturb the schedule");
		assertTrue(rec.get(Schedule.K_LAST_FIRED) instanceof CVMLong);
		assertTrue(sched.cancel(handle, ctx));
	}

	// ----------------------------------------------------------------- tracking

	/**
	 * A tracked fire is a durable Job in the owner's history; the recurring
	 * record carries only its ID. The outcome is read from the Job — the
	 * scheduler stores no status of its own.
	 */
	@Test
	public void testTrackedFireRecordsLastJob() throws Exception {
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("tracked"), ctx, future(), everyHour(), Boolean.TRUE);
		assertEquals(CVMBool.TRUE, only(sched.list(ctx)).get(Schedule.K_TRACK));

		CompletableFuture<ACell> fired = sched.trigger(handle, ctx);

		// The claim and the Job ID are one write: lastJob is visible as soon as
		// trigger returns, before the Job has necessarily finished.
		AMap<AString, ACell> rec = only(sched.list(ctx));
		Blob jobID = (Blob) rec.get(Schedule.K_LAST_JOB);
		assertNotNull(jobID, "lastJob must be committed with the claim, not after: " + rec);
		Job job = engine.jobs().getJob(jobID, ctx);
		assertNotNull(job, "the tracked fire's Job must be in the owner's history");

		assertEquals(s("tracked"), fired.get(5, TimeUnit.SECONDS));
		assertEquals(Status.COMPLETE, job.getStatus());
		assertTrue(sched.cancel(handle, ctx));
	}

	/**
	 * A tracked fire that cannot start (here: its operation does not resolve) is
	 * still claimed, and leaves a failed Job saying why, which lastJob names.
	 */
	@Test
	public void testTrackedFireThatCannotStartLeavesAFailedJob() {
		Blob handle = sched.schedule(s("v/no/such/op"), Maps.of("token", "hidden"), ctx, future(), everyHour(), Boolean.TRUE);
		ACell id = only(sched.list(ctx)).get(Fields.ID);

		ExecutionException ex = assertThrows(ExecutionException.class,
			() -> sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));
		assertInstanceOf(NotFoundException.class, ex.getCause());

		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertTrue(rec.get(Schedule.K_LAST_FIRED) instanceof CVMLong, "the fire was claimed");
		AMap<AString, ACell> job = engine.jobs().getJobData((Blob) rec.get(Schedule.K_LAST_JOB), ctx);
		assertEquals(Status.FAILED, job.get(Fields.STATUS));
		assertEquals(s("v/no/such/op"), job.get(Fields.OP));
		assertEquals(s(JobManager.CANNOT_RESOLVE_OPERATION + "v/no/such/op"), job.get(Fields.ERROR));
		assertEquals(id, job.get(Fields.SCHEDULE));
		assertNull(job.get(Fields.INPUT), "its secret fields are unknown, so none of it is shown");
		assertTrue(sched.cancel(handle, ctx));
	}

	/** A one-shot event goes when it fires, so its failed Job is all its owner has to see. */
	@Test
	public void testOneShotThatCannotStartLeavesAFailedJob() {
		Blob handle = sched.schedule(s("v/no/such/op"), null, ctx, future(), null, Boolean.TRUE);
		assertThrows(ExecutionException.class, () -> sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));
		assertTrue(sched.list(ctx).isEmpty());

		Index<Blob, ACell> jobs = engine.jobs().getJobs(ctx);
		assertEquals(1, jobs.count());
		assertEquals(Status.FAILED, RT.getIn(jobs.entryAt(0).getValue(), Fields.STATUS));
		assertEquals(Schedule.idOf(handle), RT.getIn(jobs.entryAt(0).getValue(), Fields.SCHEDULE));
	}

	/** A job a schedule started names its event, the same for every run; one its owner started names none. */
	@Test
	public void testJobNamesTheEventThatStartedIt() throws Exception {
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("x"), ctx, future(), everyHour(), Boolean.TRUE);
		ACell id = only(sched.list(ctx)).get(Fields.ID);
		for (int run = 0; run < 2; run++) {
			sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS);
			Blob job = (Blob) only(sched.list(ctx)).get(Schedule.K_LAST_JOB);
			assertEquals(id, engine.jobs().getJobData(job, ctx).get(Fields.SCHEDULE));
		}
		Job direct = engine.jobs().invokeOperation("v/test/ops/echo", s("x"), ctx);
		assertNull(direct.getData().get(Fields.SCHEDULE));
		assertTrue(sched.cancel(handle, ctx));
	}

	@Test
	public void testUntrackedFireLeavesNoJob() throws Exception {
		Blob handle = sched.schedule(s("v/test/ops/echo"), s("quiet"), ctx, future(), everyHour(), Boolean.FALSE);
		long before = engine.jobs().getJobs(ctx).count();

		assertEquals(s("quiet"), sched.trigger(handle, ctx).get(5, TimeUnit.SECONDS));

		AMap<AString, ACell> rec = only(sched.list(ctx));
		assertEquals(CVMBool.FALSE, rec.get(Schedule.K_TRACK));
		assertTrue(rec.get(Schedule.K_LAST_FIRED) instanceof CVMLong, "lastFired is always kept — it is cheap");
		assertNull(rec.get(Schedule.K_LAST_JOB), "no durable Job, so nothing to point at");
		assertEquals(before, engine.jobs().getJobs(ctx).count(), "an untracked fire leaves no Job behind");
		assertTrue(sched.cancel(handle, ctx));
	}

	/** Resolution order: operator force → caller's explicit choice → venue default. */
	@Test
	public void testVenueDefaultAppliesOnlyWhenCallerSilent() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.SCHEDULER, Maps.of(Config.TRACK_JOBS, CVMBool.TRUE)));
		try {
			Scheduler ds = eng.gridScheduler();
			RequestContext silent = RequestContext.of(s("did:test:scheduler-silent"));
			RequestContext optOut = RequestContext.of(s("did:test:scheduler-optout"));
			ds.schedule(s("v/test/ops/echo"), s("a"), silent, future(), null, null);
			ds.schedule(s("v/test/ops/echo"), s("b"), optOut, future(), null, Boolean.FALSE);
			assertEquals(CVMBool.TRUE, only(ds.list(silent)).get(Schedule.K_TRACK),
				"no preference stated → venue default (trackJobs: true)");
			assertEquals(CVMBool.FALSE, only(ds.list(optOut)).get(Schedule.K_TRACK),
				"an explicit choice beats the venue default");
		} finally {
			eng.close();
		}
	}

	/** Operator force: an event that asked NOT to be tracked is tracked anyway. */
	@Test
	public void testOperatorForceOverridesCallerChoice() throws Exception {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.SCHEDULER, Maps.of(Config.FORCE_TRACK_JOBS, CVMBool.TRUE)));
		try {
			Engine.addDemoAssets(eng);   // v/test/ops/echo
			Scheduler fs = eng.gridScheduler();
			RequestContext fctx = RequestContext.of(s("did:test:scheduler-forced"));
			Blob handle = fs.schedule(s("v/test/ops/echo"), s("forced"), fctx, future(), everyHour(), Boolean.FALSE);
			assertEquals(CVMBool.TRUE, only(fs.list(fctx)).get(Schedule.K_TRACK),
				"effective tracking reflects the operator force");

			fs.trigger(handle, fctx).get(5, TimeUnit.SECONDS);
			Blob jobID = (Blob) only(fs.list(fctx)).get(Schedule.K_LAST_JOB);
			assertNotNull(jobID, "forced tracking did not record a Job: " + fs.list(fctx));
			assertNotNull(eng.jobs().getJob(jobID, fctx));
		} finally {
			eng.close();
		}
	}
}
