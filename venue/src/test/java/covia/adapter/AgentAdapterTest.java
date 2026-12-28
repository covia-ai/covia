package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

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
import convex.core.data.Cells;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.agent.ContextAssembler;
import covia.adapter.agent.ConversationRenderer;
import covia.adapter.agent.GoalTreeContext;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.exception.UnavailableException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.venue.Admission;
import covia.venue.SettingsChange;
import covia.venue.Agent;
import covia.venue.AgentWatch;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.JobManager;
import covia.venue.Session;
import covia.venue.Ids;
import covia.venue.RequestContext;
import covia.venue.Task;
import covia.venue.TestAgents;
import covia.venue.TestEngine;
import covia.venue.User;
import covia.venue.VenueState;
import covia.venue.auth.AuthResult;

/**
 * Tests for the AgentAdapter: create, message, trigger, request, query, and list operations.
 *
 * <p>Uses the shared {@link TestEngine#ENGINE}; each test gets unique
 * ALICE_DID / BOB_DID via {@link TestEngine#uniqueDID(TestInfo)} so agent
 * names and user state don't collide across tests.</p>
 */
public class AgentAdapterTest {

	private final Engine engine = TestEngine.ENGINE;
	// ALICE_DID / BOB_DID are per-test (not static) so each test sees a fresh
	// user namespace within the shared engine.
	private AString ALICE_DID;
	private AString BOB_DID;

	@Test
	public void testAwaitLoopExitIsBoundedAndAcceptsExceptionalExit() throws Exception {
		CompletableFuture<ACell> wedged = new CompletableFuture<>();
		assertThrows(TimeoutException.class,
			() -> AgentAdapter.awaitLoopExit(wedged, 25));

		CompletableFuture<ACell> failed = new CompletableFuture<>();
		failed.completeExceptionally(new IllegalStateException("loop failed"));
		assertDoesNotThrow(() -> AgentAdapter.awaitLoopExit(failed, 25),
			"an exceptional completion is still a completed shutdown");
	}

	@BeforeEach
	public void setup(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
		BOB_DID = Strings.create(ALICE_DID.toString() + "-bob");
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

	/** Current API-visible status, including the live executor overlay. */
	private AString observableStatus(Agent agent) {
		AMap<AString, ACell> info = ((AgentAdapter) engine.getAdapter("agent"))
			.agentInfo(RequestContext.of(ALICE_DID), agent.getAgentId());
		return RT.ensureString(info.get(Fields.STATUS));
	}

	@Test
	public void testQualifiedAgentReferencesUseNormalGridPaths() {
		AString address = Strings.create(ALICE_DID + "/g/qualified-agent");
		ACell created = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, address),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(Strings.create("qualified-agent"), RT.getIn(created, Fields.AGENT_ID));
		assertEquals(address, RT.getIn(created, Fields.ADDRESS));
		assertNotNull(engine.resolvePath(address, RequestContext.of(ALICE_DID)),
			"qualified g/ paths should resolve through the universal grid resolver");

		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		for (AString ref : new AString[] {
			Strings.create("qualified-agent"),
			Strings.create("g/qualified-agent"),
			Strings.create("/g/qualified-agent"),
			address,
			Principals.agentDID(ALICE_DID, Strings.create("qualified-agent"))
		}) {
			AMap<AString, ACell> info = adapter.agentInfo(RequestContext.of(ALICE_DID), ref);
			assertNotNull(info, "reference should resolve: " + ref);
			assertEquals(Strings.create("qualified-agent"), info.get(Fields.AGENT_ID));
			assertEquals(address, info.get(Fields.ADDRESS));
		}

		ACell updated = engine.jobs().invokeOperation(
			"v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, address, Agent.KEY_STATE, Maps.of("qualified", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(address, RT.getIn(updated, Fields.ADDRESS));
		assertEquals(CVMBool.TRUE, RT.getIn(
			engine.getVenueState().users().user(ALICE_DID)
				.agent("qualified-agent").getState(), "qualified"));
	}

	@Test
	public void testCrossUserQualifiedAgentOperationsWithOwnerProof() {
		AKeyPair ownerKP = AKeyPair.generate();
		AKeyPair delegateKP = AKeyPair.generate();
		AString ownerDID = UCAN.toDIDKey(ownerKP.getAccountKey());
		AString delegateDID = UCAN.toDIDKey(delegateKP.getAccountKey());
		AString address = Strings.create(ownerDID + "/g/delegated-agent");

		// Caps last, so the right to grant them must too.
		UCAN grant = UCAN.create(ownerKP, delegateKP.getAccountKey(), (Long) null,
			Vectors.of(
				Capability.create(address, Abilities.AGENT_CREATE),
				Capability.create(address, Capability.CRUD_READ),
				Capability.create(address, Strings.create("grant/" + Capability.CRUD_READ)),
				Capability.create(address, Abilities.AGENT_REQUEST),
				Capability.create(address, Abilities.AGENT_WRITE)),
			Vectors.empty());
		RequestContext delegated = RequestContext.of(delegateDID)
			.withProofs(Vectors.of(grant.toMap()));

		// The delegate names caps it may grant: it may not create an unrestricted
		// agent in the owner's namespace.
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, address,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true,
					"caps", Vectors.of(Capability.create(address, Capability.CRUD_READ)))),
			delegated).awaitResult(5000);
		assertEquals(address, RT.getIn(created, Fields.ADDRESS));

		ACell info = engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, address), delegated).awaitResult(5000);
		assertEquals(address, RT.getIn(info, Fields.ADDRESS));

		ACell result = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("delegated", true)),
			delegated).awaitResult(5000);
		assertNotNull(result);
		ACell suspended = engine.jobs().invokeOperation("v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, address), delegated).awaitResult(5000);
		assertEquals(Agent.SUSPENDED, RT.getIn(suspended, Fields.STATUS));
		assertEquals(delegateDID, RT.getIn(suspended, Agent.KEY_SUSPENSION, Agent.SUSPENSION_BY),
			"the actual caller stopped the agent, not its namespace owner");
		assertNotNull(engine.getVenueState().users().user(ownerDID).agent("delegated-agent"));
		User delegate = engine.getVenueState().users().user(delegateDID);
		assertTrue(delegate == null || delegate.agent("delegated-agent") == null,
			"the delegated request must run the owner's agent, not a same-named delegate agent");
	}

	@Test
	public void testCrossUserQualifiedAgentDeniedWithoutMatchingProof() {
		AKeyPair ownerKP = AKeyPair.generate();
		AKeyPair delegateKP = AKeyPair.generate();
		AString ownerDID = UCAN.toDIDKey(ownerKP.getAccountKey());
		AString delegateDID = UCAN.toDIDKey(delegateKP.getAccountKey());
		AString address = Strings.create(ownerDID + "/g/private-agent");
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "private-agent"), RequestContext.of(ownerDID))
			.awaitResult(5000);

		Job denied = engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, address), RequestContext.of(delegateDID));
		assertThrows(covia.exception.JobFailedException.class, () -> denied.awaitResult(5000));
		assertTrue(denied.getErrorMessage().contains("crud/read"));
	}

	@Test
	public void testCrossUserQualifiedAgentRequiresTheActionAbility() {
		AKeyPair ownerKP = AKeyPair.generate();
		AKeyPair delegateKP = AKeyPair.generate();
		AString ownerDID = UCAN.toDIDKey(ownerKP.getAccountKey());
		AString delegateDID = UCAN.toDIDKey(delegateKP.getAccountKey());
		AString address = Strings.create(ownerDID + "/g/read-only-agent");
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "read-only-agent"), RequestContext.of(ownerDID))
			.awaitResult(5000);

		long exp = (System.currentTimeMillis() / 1000) + 3600;
		UCAN readGrant = UCAN.create(ownerKP, delegateKP.getAccountKey(), exp,
			Vectors.of(Capability.create(address, Capability.CRUD_READ)), Vectors.empty());
		RequestContext delegated = RequestContext.of(delegateDID)
			.withProofs(Vectors.of(readGrant.toMap()));
		assertNotNull(engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, address), delegated).awaitResult(5000));

		Job denied = engine.jobs().invokeOperation("v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, address), delegated);
		assertThrows(covia.exception.JobFailedException.class, () -> denied.awaitResult(5000));
		assertTrue(denied.getErrorMessage().contains("agent/write"));
		assertEquals(Agent.SLEEPING,
			engine.getVenueState().users().user(ownerDID).agent("read-only-agent").getStatus());
	}

	// ========== Target-side admission (#447) ==========

	/** Creates an agent whose transition completes tasks immediately, with an optional accepts policy. */
	private AString createAgentAs(RequestContext creator, String name, ACell accepts) {
		return createAgentAs(creator, name, accepts, false);
	}

	/** As {@link #createAgentAs}, for an agent that takes tasks. */
	private AString createTaskAgentAs(RequestContext creator, String name, ACell accepts) {
		return createAgentAs(creator, name, accepts, true);
	}

	private AString createAgentAs(RequestContext creator, String name, ACell accepts, boolean acceptTasks) {
		AMap<AString, ACell> config = Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete");
		if (accepts != null) config = config.assoc(Fields.ACCEPTS, accepts);
		if (acceptTasks) config = config.assoc(Strings.intern("acceptTasks"), CVMBool.TRUE);
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, name, Fields.CONFIG, config), creator).awaitResult(5000);
		return RT.ensureString(RT.getIn(created, Fields.ADDRESS));
	}

	private ACell requestAs(RequestContext caller, AString address) {
		return engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("ask", "hello")), caller)
			.awaitResult(5000);
	}

	private void assertRequestDenied(RequestContext caller, AString address) {
		Job denied = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("ask", "hello")), caller);
		assertThrows(covia.exception.JobFailedException.class, () -> denied.awaitResult(5000));
		assertTrue(denied.getErrorMessage().contains("agent/request")
			&& denied.getErrorMessage().contains("accepts"), denied.getErrorMessage());
	}

	@Test
	public void testAdmissionDefaultAdmitsNobody() {
		AString address = createAgentAs(RequestContext.of(ALICE_DID), "private-by-default", null);
		assertFalse(engine.crossUserAllows(RequestContext.of(BOB_DID), address, Abilities.AGENT_REQUEST));
		assertFalse(engine.crossUserAllows(engine.venueContext(), address, Abilities.AGENT_REQUEST));
		assertRequestDenied(RequestContext.of(BOB_DID), address);
	}

	@Test
	public void testAdmissionVenueAdmitsTheOperatorAndItsAgentsOnly() {
		AString address = createTaskAgentAs(RequestContext.of(ALICE_DID), "ops-agent", Admission.VENUE);
		RequestContext operator = engine.venueContext();
		AString odin = Strings.create("odin-" + BOB_DID.toString().hashCode());
		engine.getVenueState().users().ensure(engine.getDIDString()).agents().create(odin, null, null, null, engine.getDIDString());
		RequestContext venueAgent = engine.context(engine.getDIDString(), covia.grid.Principals.agentDID(engine.getDIDString(), odin));
		RequestContext bob = RequestContext.of(BOB_DID);
		RequestContext bobAgent = RequestContext.ofAgent(BOB_DID, Strings.create("helper"));

		assertTrue(engine.crossUserAllows(operator, address, Abilities.AGENT_REQUEST));
		assertTrue(engine.crossUserAllows(operator, address, Abilities.AGENT_MESSAGE));
		assertTrue(engine.crossUserAllows(venueAgent, address, Abilities.AGENT_REQUEST));
		assertFalse(engine.crossUserAllows(bob, address, Abilities.AGENT_REQUEST),
			"'venue' is the operator, not every user hosted here");
		assertFalse(engine.crossUserAllows(bobAgent, address, Abilities.AGENT_REQUEST));

		assertNotNull(requestAs(operator, address));
		assertRequestDenied(bob, address);
	}

	/** Starts a request in a new session as {@code caller} and returns the session's id. */
	private Blob sessionStartedBy(RequestContext caller, AString address) {
		Job started = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("ask", "mine")), caller);
		started.awaitResult(5000);
		Blob sid = Ids.stored(started.getData().get(Fields.SESSION_ID));
		assertNotNull(sid, "the request names the session it started");
		return sid;
	}

	/** Runs {@code op} in session {@code sid} as {@code caller}; returns the Job, finished. */
	private Job inSession(String op, RequestContext caller, AString address, Blob sid) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, address,
			Fields.SESSION_ID, Strings.create(sid.toHexString()));
		input = op.equals("request") ? input.assoc(Fields.INPUT, Maps.of("ask", "join"))
			: input.assoc(Fields.MESSAGE, Strings.create("join"));
		Job job = engine.jobs().invokeOperation("v/ops/agent/" + op, input, caller);
		try { job.awaitResult(5000); } catch (covia.exception.JobFailedException e) { /* inspected by the caller */ }
		return job;
	}

	private void assertUnknownSession(Job job, String what) {
		assertEquals(Status.FAILED, job.getStatus(), what);
		assertEquals(AgentAdapter.UNKNOWN_SESSION_CODE, job.getErrorCode(), what + ": " + job.getErrorMessage());
	}

	/** A caller acting for {@code principal}, as session admission sees it, admitted by no policy. */
	private Agent.SessionCaller actingFor(AString principal) {
		return new Agent.SessionCaller() {
			@Override public boolean actsFor(AString named) { return engine.actsFor(principal, named); }
			@Override public boolean admittedBy(ACell accepts) { return false; }
		};
	}

	/**
	 * security#52: admission decides who may ask the agent; a session belongs to
	 * the principal who started it. Another admitted caller who knows the id
	 * cannot add to it by request or message, and is told only that the session
	 * is unknown, as for one that does not exist. Its starter, the agent's owner
	 * and the agent itself may.
	 */
	@Test
	public void testAdmittedCallerCannotJoinAnotherAskersSession() {
		RequestContext bob = RequestContext.of(BOB_DID);
		AString carolDID = Strings.create(ALICE_DID + "-carol");
		RequestContext carol = RequestContext.of(carolDID);
		AString address = createTaskAgentAs(RequestContext.of(ALICE_DID), "two-askers",
			Vectors.of(BOB_DID, carolDID));
		Blob bobs = sessionStartedBy(bob, address);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(Strings.create("two-askers"));
		long turns = RT.ensureLong(RT.getIn(agent.session(bobs).getRecord(), "meta", "turns")).longValue();

		for (String op : new String[] {"request", "message"}) {
			assertUnknownSession(inSession(op, carol, address, bobs), "carol " + op);
		}
		assertFalse(agent.mayAddTo(bobs, actingFor(carolDID)));
		assertEquals(turns, RT.ensureLong(RT.getIn(agent.session(bobs).getRecord(), "meta", "turns")).longValue(),
			"nothing of carol's reached bob's conversation");
		// The refusal reads as chat's for a session that does not exist.
		Blob unknown = Blob.createRandom(new java.util.Random(52), 16);
		assertEquals(inSession("chat", carol, address, unknown).getErrorMessage().replace(unknown.toHexString(), "ID"),
			inSession("request", carol, address, bobs).getErrorMessage().replace(bobs.toHexString(), "ID"));

		assertEquals(Status.COMPLETE, inSession("request", bob, address, bobs).getStatus(), "bob continues his own");
		assertEquals(Status.COMPLETE, inSession("request", RequestContext.of(ALICE_DID), address, bobs).getStatus(),
			"the owner may add to any of its agent's sessions");
		AString itself = covia.grid.Principals.agentDID(ALICE_DID, Strings.create("two-askers"));
		assertTrue(agent.mayAddTo(bobs, actingFor(itself)), "so may the agent itself");

		// What acts for a party may, as admission means it: bob's own agent, not an agent-shaped DID with no record.
		AString helper = Strings.create("session-helper");
		engine.getVenueState().users().ensure(BOB_DID).agents().create(helper, null, null, null, BOB_DID);
		assertEquals(Status.COMPLETE, inSession("request",
			engine.context(BOB_DID, covia.grid.Principals.agentDID(BOB_DID, helper)), address, bobs).getStatus(),
			"bob's agent acts for bob");
		assertFalse(agent.mayAddTo(bobs, actingFor(
			covia.grid.Principals.agentDID(BOB_DID, Strings.create("unrecorded")))),
			"an agent-shaped DID with no record acts for no one");
		assertEquals(Status.COMPLETE, inSession("message", carol, address, sessionStartedBy(carol, address)).getStatus(),
			"carol has sessions of her own");
	}

	/** Changes session {@code sid}'s own settings as {@code caller}, by {@code set} and {@code remove}; returns the Job, finished. */
	private Job updateSession(RequestContext caller, AString address, Blob sid, AMap<AString, ACell> change) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/update-session", change.assoc(Fields.AGENT_ID, address)
			.assoc(Fields.SESSION_ID, Strings.create(sid.toHexString())), caller);
		try { job.awaitResult(5000); } catch (covia.exception.JobFailedException e) { /* inspected by the caller */ }
		return job;
	}

	/**
	 * An accepts of "owner" closes an agent, or one session, to all but its
	 * owner: the owner's other agents are refused there, and where a session
	 * says otherwise the session's own accepts governs it.
	 */
	@Test
	public void testOwnerAcceptsIsTheOwnerAloneInAnAgentOrASession() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString closed = createTaskAgentAs(alice, "only-me", Admission.OWNER);
		AString open = createTaskAgentAs(alice, "any-of-mine", null);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "only-me-helper",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, covia.lattice.Caps.UNRESTRICTED)), alice).awaitResult(5000);
		RequestContext helper = engine.context(ALICE_DID, Principals.agentDID(ALICE_DID, Strings.create("only-me-helper")));
		String notTheOwner = covia.adapter.rule.RuleAdapter.NOT_THE_OWNER.formatted(ALICE_DID);

		Blob mine = sessionStartedBy(alice, closed);
		assertEquals(Status.COMPLETE, inSession("request", alice, closed, mine).getStatus(), "the owner talks to it as before");
		assertEquals(Status.COMPLETE, inSession("message", alice, closed, mine).getStatus());
		Job asked = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, closed, Fields.INPUT, Maps.of("ask", "new")), helper);
		assertThrows(covia.exception.JobFailedException.class, () -> asked.awaitResult(5000));
		assertTrue(asked.getErrorMessage().contains(notTheOwner), asked::getErrorMessage);
		assertEquals(Status.FAILED, inSession("message", helper, closed, mine).getStatus(), "nor in a session of the owner's");

		// A session's own accepts governs that session, wider or narrower.
		assertEquals(Status.COMPLETE, updateSession(alice, closed, mine,
			Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, Vectors.of(ALICE_DID)))).getStatus());
		assertEquals(Status.COMPLETE, inSession("request", helper, closed, mine).getStatus(),
			"the owner opened this session to what acts for them");
		Blob shared = sessionStartedBy(helper, open);
		assertEquals(Status.COMPLETE, inSession("request", helper, open, shared).getStatus());
		assertEquals(Status.COMPLETE, updateSession(alice, open, shared,
			Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, Admission.OWNER))).getStatus());
		Job shut = inSession("request", helper, open, shared);
		assertEquals(Status.FAILED, shut.getStatus(), "the owner closed this session to all but themselves");
		assertTrue(shut.getErrorMessage().contains(notTheOwner), shut::getErrorMessage);
		assertEquals(Status.COMPLETE, inSession("request", alice, open, shared).getStatus());
		assertNotNull(sessionStartedBy(helper, open), "the agent's other sessions are as they were");
	}

	/**
	 * An accepts of "owner" is a rule, and nothing a rule binds lifts it: an
	 * agent that may reconfigure a closed agent may not open it, by an
	 * update, a session's settings or a fork, and a message to one of its
	 * jobs asks the same rule. The owner in person opens it, as a request
	 * through an access token of their own is.
	 */
	@Test
	public void testOnlyTheOwnerOpensWhatOwnerAcceptsClosed() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString closed = createTaskAgentAs(alice, "closed-to-open", Admission.OWNER);
		AString open = createTaskAgentAs(alice, "open-with-closed-session", null);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "would-open",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, covia.lattice.Caps.UNRESTRICTED)), alice).awaitResult(5000);
		RequestContext helper = engine.context(ALICE_DID, Principals.agentDID(ALICE_DID, Strings.create("would-open")));
		String onlyOwner = Admission.ONLY_OWNER_OPENS.formatted(ALICE_DID);
		ACell mine = Vectors.of(ALICE_DID);

		// The agent's own accepts: replaced, or cleared
		for (ACell accepts : new ACell[] {mine, Admission.ANYONE, null}) {
			Job opened = update(helper, closed, Maps.of(Fields.ACCEPTS, accepts));
			assertEquals(Status.FAILED, opened.getStatus(), "accepts " + accepts);
			assertEquals(onlyOwner, opened.getErrorMessage());
		}
		assertEquals(Status.COMPLETE, update(helper, closed, Maps.of("acceptTasks", true)).getStatus(),
			"it may still reconfigure the agent otherwise");
		assertEquals(Status.COMPLETE, update(helper, closed, Maps.of(Fields.ACCEPTS, Admission.OWNER)).getStatus());

		// A session's own accepts, wider than the closed agent's or cleared from a closed session
		Blob session = sessionStartedBy(alice, closed);
		Job widened = updateSession(helper, closed, session, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, mine)));
		assertEquals(Status.FAILED, widened.getStatus());
		assertEquals(onlyOwner, widened.getErrorMessage());
		Blob shut = sessionStartedBy(alice, open);
		assertEquals(Status.COMPLETE, updateSession(helper, open, shut,
			Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, Admission.OWNER))).getStatus(), "closing is no opening");
		Job cleared = updateSession(helper, open, shut, Maps.of(Fields.REMOVE, Vectors.of(Fields.ACCEPTS)));
		assertEquals(Status.FAILED, cleared.getStatus());
		assertEquals(onlyOwner, cleared.getErrorMessage());

		// A fork that says otherwise; one that says nothing stays closed
		Job forked = engine.jobs().invokeOperation("v/ops/agent/fork", Maps.of("sourceId", "closed-to-open",
			Fields.AGENT_ID, "closed-fork-opened", Fields.CONFIG, Maps.of(Fields.ACCEPTS, mine)), helper);
		assertEquals(onlyOwner, assertThrows(JobFailedException.class, () -> forked.awaitResult(5000)).getMessage());
		ACell copy = engine.jobs().invokeOperation("v/ops/agent/fork", Maps.of("sourceId", "closed-to-open",
			Fields.AGENT_ID, "closed-fork"), helper).awaitResult(5000);
		assertEquals(Status.FAILED, engine.jobs().invokeOperation("v/ops/agent/request", Maps.of(
			Fields.AGENT_ID, RT.getIn(copy, Fields.ADDRESS), Fields.INPUT, Maps.of("ask", "copy")), helper).getStatus(),
			"the copy is as closed as its source");

		// The owner's own access token is the owner in person, and opens it where it may configure the agent at all
		RequestContext full = viaToken("opens-full", covia.lattice.Caps.UNRESTRICTED);
		assertEquals(Status.COMPLETE, update(full, closed, Maps.of(Fields.ACCEPTS, mine)).getStatus());
		assertEquals(Status.COMPLETE, update(full, closed, Maps.of(Fields.ACCEPTS, Admission.OWNER)).getStatus());
		RequestContext limited = viaToken("opens-limited", Vectors.of(
			convex.auth.ucan.Capability.create(Strings.create("v/ops/agent/update"), Abilities.INVOKE),
			convex.auth.ucan.Capability.create(closed, Abilities.AGENT_WRITE)));
		assertEquals(Engine.NOT_CONTROLLERS.formatted(closed, ALICE_DID),
			update(limited, closed, Maps.of(Fields.ACCEPTS, mine)).getErrorMessage(),
			"a token under caps configures no agent, so opens none");

		// The owner in person opens it
		assertEquals(Status.COMPLETE, update(alice, closed, Maps.of(Fields.ACCEPTS, mine)).getStatus());
		assertNotNull(sessionStartedBy(helper, closed));
	}

	/** A message to a job of a closed agent is a message to that agent. */
	@Test
	public void testAJobMessageAsksTheRulesOnTalkingToItsAgent() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "closed-waiting", Fields.CONFIG,
			Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true, Fields.ACCEPTS, Admission.OWNER)), alice).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "would-message",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, covia.lattice.Caps.UNRESTRICTED)), alice).awaitResult(5000);
		RequestContext helper = engine.context(ALICE_DID, Principals.agentDID(ALICE_DID, Strings.create("would-message")));
		Job waiting = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "closed-waiting", Fields.INPUT, Maps.of("task", "wait")), alice);
		try {
			AMap<AString, ACell> message = Maps.of(Fields.MESSAGE, Strings.create("let me in"));
			var refused = assertThrows(covia.exception.RuleRefusedException.class,
				() -> engine.jobs().deliverMessage(waiting.getID(), message, helper));
			assertTrue(refused.getMessage().contains(covia.adapter.rule.RuleAdapter.NOT_THE_OWNER.formatted(ALICE_DID)), refused::getMessage);
			// The owner passes the rules, to be told that a native agent's job takes no messages
			assertEquals(JobManager.JOB_NO_MESSAGES + waiting.getID(), assertThrows(covia.exception.UnsupportedException.class,
				() -> engine.jobs().deliverMessage(waiting.getID(), message, alice)).getMessage());
		} finally {
			waiting.cancel();
		}
	}

	/** A request through an access token of Alice's own named {@code name}, which offers agent:update under {@code caps}. */
	private RequestContext viaToken(String name, ACell caps) {
		ACell made = engine.jobs().invokeOperation("v/ops/token/create", Maps.of(Fields.NAME, name,
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of("v/ops/agent/update"))),
			Fields.CAPS, caps), RequestContext.of(ALICE_DID)).awaitResult(5000);
		return engine.requestContext(ALICE_DID, engine.tokens().lookup(RT.getIn(made, Fields.TOKEN).toString()));
	}

	/** {@code caller}'s agent:update of {@code address} with {@code config}; the Job, finished. */
	private Job update(RequestContext caller, AString address, AMap<AString, ACell> config) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, address, Fields.CONFIG, config), caller);
		try { job.awaitResult(5000); } catch (JobFailedException e) { /* inspected by the caller */ }
		return job;
	}

	/**
	 * A session's own accepts stands for the agent's in that session: whoever
	 * it admits may talk to the agent there and add to it, even a caller the
	 * agent does not admit, and nowhere else. Only who may change the agent's
	 * config may set it, when the session is created or later; removing it
	 * brings back the agent's admission and the session's parties.
	 */
	@Test
	public void testSessionAcceptsAdmitsWithinThatSessionOnly() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		RequestContext bob = RequestContext.of(BOB_DID);
		AString daveDID = Strings.create(ALICE_DID + "-dave");
		RequestContext dave = RequestContext.of(daveDID);
		AString address = createTaskAgentAs(alice, "shared-session", Vectors.of(BOB_DID));

		// The owner opens a session to dave as it creates it.
		Job opened = engine.jobs().invokeOperation("v/ops/agent/request", Maps.of(Fields.AGENT_ID, address,
			Fields.INPUT, Maps.of("ask", "open"), AgentAdapter.K_SESSION_CONFIG, Maps.of(Fields.ACCEPTS, Vectors.of(daveDID))), alice);
		opened.awaitResult(5000);
		Blob shared = Ids.stored(opened.getData().get(Fields.SESSION_ID));
		assertEquals(Status.COMPLETE, inSession("request", dave, address, shared).getStatus(), "dave joins the shared session");
		assertEquals(Status.COMPLETE, inSession("message", dave, address, shared).getStatus());
		assertEquals(Status.COMPLETE, inSession("chat", dave, address, shared).getStatus());
		assertEquals(Status.FAILED, engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("ask", "new")), dave).getStatus(),
			"but the agent itself does not admit dave");
		assertEquals(Status.FAILED, inSession("request", dave, address, sessionStartedBy(bob, address)).getStatus(),
			"nor does any other session");

		// Only who may change the agent's config sets a session's accepts.
		Blob bobs = sessionStartedBy(bob, address);
		assertEquals(Status.FAILED, updateSession(bob, address, bobs, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, "anyone"))).getStatus(),
			"a party may not open its session");
		assertEquals(Engine.NOT_CONTROLLERS.formatted(address, ALICE_DID), engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("ask", "x"),
				AgentAdapter.K_SESSION_CONFIG, Maps.of(Fields.ACCEPTS, "anyone")), bob).getErrorMessage(),
			"nor create one open");
		Job set = updateSession(alice, address, bobs, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, Vectors.of(BOB_DID, daveDID))));
		assertEquals(Status.COMPLETE, set.getStatus(), set.getErrorMessage());
		assertEquals(Vectors.of(BOB_DID, daveDID), RT.getIn(set.awaitResult(), Fields.CONFIG, Fields.ACCEPTS));
		assertEquals(Status.COMPLETE, inSession("request", dave, address, bobs).getStatus(), "the owner opened bob's session to dave");

		// It replaces the session's parties, so it may leave out the one who started it.
		Job narrowed = updateSession(alice, address, bobs, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, Vectors.of(daveDID))));
		assertEquals(Status.COMPLETE, narrowed.getStatus(), narrowed.getErrorMessage());
		assertEquals(Status.FAILED, inSession("request", bob, address, bobs).getStatus(), "bob's session is closed to him");
		assertFalse(engine.getVenueState().users().user(ALICE_DID).agent(Strings.create("shared-session"))
			.mayAddTo(bobs, actingFor(BOB_DID)));
		assertEquals(Status.COMPLETE, inSession("request", alice, address, bobs).getStatus(), "never to the owner");

		// Removing it brings back the agent's admission and the session's parties.
		Job cleared = updateSession(alice, address, bobs, Maps.of(Fields.REMOVE, Vectors.of(Fields.ACCEPTS)));
		assertEquals(Status.COMPLETE, cleared.getStatus(), cleared.getErrorMessage());
		assertTrue(((AMap<?, ?>) RT.getIn(cleared.awaitResult(), Fields.CONFIG)).isEmpty());
		assertEquals(Status.FAILED, inSession("request", dave, address, bobs).getStatus());
		assertEquals(Status.COMPLETE, inSession("request", bob, address, bobs).getStatus());

		// Settings are given only when a session is created, and only known ones.
		assertEquals(AgentAdapter.MINT_ON_EXISTING, engine.jobs().invokeOperation("v/ops/agent/request", Maps.of(
			Fields.AGENT_ID, address, Fields.SESSION_ID, Strings.create(bobs.toHexString()), Fields.INPUT, Maps.of("ask", "x"),
			AgentAdapter.K_SESSION_CONFIG, Maps.of(Fields.ACCEPTS, "anyone")), alice).getErrorMessage());
		assertEquals(Session.UNKNOWN_SETTING.formatted("acepts", covia.utils.NearestNames.hint("acepts", Session.SETTINGS),
			String.join(", ", Session.SETTINGS)), updateSession(alice, address, bobs, Maps.of(Fields.SET, Maps.of("acepts", "anyone"))).getErrorMessage());
		assertEquals("set.accepts " + Admission.problem(Strings.create("everyone")),
			updateSession(alice, address, bobs, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, "everyone"))).getErrorMessage());
		assertEquals(SettingsChange.NULL_SETTING.formatted(Fields.ACCEPTS),
			updateSession(alice, address, bobs, Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, null))).getErrorMessage(),
			"a setting is cleared only by naming it in remove");
		assertEquals(Session.UNKNOWN_SETTING.formatted("acepts", covia.utils.NearestNames.hint("acepts", Session.SETTINGS),
			String.join(", ", Session.SETTINGS)),
			updateSession(alice, address, bobs, Maps.of(Fields.REMOVE, Vectors.of("acepts"))).getErrorMessage());
		assertEquals(SettingsChange.SET_AND_REMOVED.formatted(Fields.ACCEPTS), updateSession(alice, address, bobs,
			Maps.of(Fields.SET, Maps.of(Fields.ACCEPTS, "anyone"), Fields.REMOVE, Vectors.of(Fields.ACCEPTS))).getErrorMessage());
		assertEquals(SettingsChange.CHANGE_REQUIRED,
			updateSession(alice, address, bobs, Maps.of(Fields.CONFIG, Maps.of(Fields.ACCEPTS, "anyone"))).getErrorMessage(),
			"config is not a change");
	}

	/**
	 * A channel binding chooses the session from its own conversation map, so
	 * whoever in the conversation sent a message may add to it, not only who
	 * started it (an open binding's unlisted senders are the public principal).
	 */
	@Test
	public void testVenueChosenSessionTakesAnySender() {
		RequestContext bob = RequestContext.of(BOB_DID);
		AString carolDID = Strings.create(ALICE_DID + "-carol");
		AString address = createTaskAgentAs(RequestContext.of(ALICE_DID), "shared-chat",
			Vectors.of(BOB_DID, carolDID));
		Blob bobs = sessionStartedBy(bob, address);
		assertUnknownSession(inSession("request", RequestContext.of(carolDID), address, bobs), "as a caller");
		assertEquals(Status.COMPLETE,
			inSession("request", RequestContext.of(carolDID).withVenueSession(), address, bobs).getStatus(),
			"as the binding's conversation");
	}

	@Test
	public void testAdmissionAllowlistAdmitsWhatActsForEachPrincipal() {
		RequestContext bob = RequestContext.of(BOB_DID);
		AString helper = Strings.create("helper");
		engine.getVenueState().users().ensure(BOB_DID).agents().create(helper, null, null, null, BOB_DID);
		RequestContext bobAgent = engine.context(BOB_DID, covia.grid.Principals.agentDID(BOB_DID, helper));
		RequestContext unrecorded = RequestContext.ofAgent(BOB_DID, Strings.create("unrecorded"));
		RequestContext carol = RequestContext.of(Strings.create(ALICE_DID + "-carol"));

		AString forBob = createTaskAgentAs(RequestContext.of(ALICE_DID), "for-bob", Vectors.of(BOB_DID));
		assertTrue(engine.crossUserAllows(bob, forBob, Abilities.AGENT_REQUEST));
		assertTrue(engine.crossUserAllows(bobAgent, forBob, Abilities.AGENT_REQUEST),
			"a user DID admits that user's agents");
		assertFalse(engine.crossUserAllows(unrecorded, forBob, Abilities.AGENT_REQUEST),
			"an agent-shaped DID with no record acts for no one");
		assertFalse(engine.crossUserAllows(carol, forBob, Abilities.AGENT_REQUEST));
		assertFalse(engine.crossUserAllows(engine.venueContext(), forBob, Abilities.AGENT_REQUEST));
		assertNotNull(requestAs(bob, forBob));
		assertNotNull(requestAs(bobAgent, forBob));

		AString forHelper = createTaskAgentAs(RequestContext.of(ALICE_DID), "for-helper",
			Vectors.of(covia.grid.Principals.agentDID(BOB_DID, Strings.create("helper"))));
		assertTrue(engine.crossUserAllows(bobAgent, forHelper, Abilities.AGENT_REQUEST));
		assertFalse(engine.crossUserAllows(bob, forHelper, Abilities.AGENT_REQUEST),
			"an agent DID does not admit its owner");
		engine.getVenueState().users().ensure(BOB_DID);
		assertNotNull(requestAs(bobAgent, forHelper));
		assertRequestDenied(bob, forHelper);
	}

	@Test
	public void testAdmissionCoversTalkingOnly() {
		AString address = createAgentAs(RequestContext.of(ALICE_DID), "talk-only", Vectors.of(BOB_DID));
		RequestContext bob = RequestContext.of(BOB_DID);
		assertTrue(engine.crossUserAllows(bob, address, Abilities.AGENT_MESSAGE));
		assertFalse(engine.crossUserAllows(bob, address, Capability.CRUD_READ));
		assertFalse(engine.crossUserAllows(bob, address, Abilities.AGENT_WRITE));
		assertFalse(engine.crossUserAllows(bob, address, Abilities.AGENT_FORK));
		// Nor the agent's workspace: admission is one resource shape, the record itself.
		assertFalse(engine.crossUserAllows(bob, Strings.create(address + "/n/notes"), Abilities.AGENT_REQUEST));

		ACell delivered = engine.jobs().invokeOperation("v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, address, Fields.MESSAGE, "hello"), bob).awaitResult(5000);
		assertNotNull(delivered);
		Job info = engine.jobs().invokeOperation("v/ops/agent/info", Maps.of(Fields.AGENT_ID, address), bob);
		assertThrows(covia.exception.JobFailedException.class, () -> info.awaitResult(5000));
		Job suspend = engine.jobs().invokeOperation("v/ops/agent/suspend", Maps.of(Fields.AGENT_ID, address), bob);
		assertThrows(covia.exception.JobFailedException.class, () -> suspend.awaitResult(5000));
		assertEquals(Agent.SLEEPING,
			awaitFinished(engine.getVenueState().users().user(ALICE_DID).agent("talk-only")));
	}

	@Test
	public void testAdmissionNeverAdmitsThePublicPrincipal() {
		AString publicDID = engine.publicPrincipal();
		AString address = createAgentAs(RequestContext.of(ALICE_DID), "listed-public", Vectors.of(publicDID));
		assertFalse(engine.crossUserAllows(RequestContext.of(publicDID), address, Abilities.AGENT_REQUEST),
			"listing the public principal explicitly still admits nobody anonymous");
	}

	@Test
	public void testAdmissionOdinShapeOperatorAgentAcceptsOneAssistant() {
		// A venue-owned administrator that takes requests from exactly one user's
		// assistant — the Tau case in #447, without any bridge.
		AString assistant = covia.grid.Principals.agentDID(ALICE_DID, Strings.create("assistant"));
		AString odin = createTaskAgentAs(engine.venueContext(), "odin-" + System.nanoTime(), Vectors.of(assistant));
		assertTrue(odin.startsWith(engine.getDIDString() + "/g/"), odin.toString());

		RequestContext assistantCtx = RequestContext.ofAgent(ALICE_DID, Strings.create("assistant"));
		assertTrue(engine.crossUserAllows(assistantCtx, odin, Abilities.AGENT_REQUEST));
		assertFalse(engine.crossUserAllows(RequestContext.of(ALICE_DID), odin, Abilities.AGENT_REQUEST),
			"exact: the owner of the listed assistant is not admitted");
		assertFalse(engine.crossUserAllows(RequestContext.ofAgent(BOB_DID, Strings.create("assistant")),
			odin, Abilities.AGENT_REQUEST));

		engine.getVenueState().users().ensure(ALICE_DID);
		assertNotNull(requestAs(assistantCtx, odin));
		assertRequestDenied(RequestContext.of(ALICE_DID), odin);
	}

	@Test
	public void testAdmittedRequestIsTheCallersAndTheAgentActsAsItself() {
		// Admission decides only who may ask. The agent serves the request as
		// itself, under its own config.caps (none here), so it reads its owner's
		// workspace for a caller who cannot read it directly.
		RequestContext alice = RequestContext.of(ALICE_DID);
		RequestContext bob = RequestContext.of(BOB_DID);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/private-note", Fields.VALUE, "alice only"), alice).awaitResult(5000);
		AString address = createTaskAgentAs(alice, "lends-authority", Vectors.of(BOB_DID));

		Job direct = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, ALICE_DID + "/w/private-note"), bob);
		assertThrows(covia.exception.JobFailedException.class, () -> direct.awaitResult(5000));

		Job request = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.INPUT, Maps.of("readPath", "w/private-note")), bob);
		ACell result = request.awaitResult(5000);
		assertEquals(Strings.create("alice only"), RT.getIn(result, Fields.OUTPUT, "completed"),
			"the agent served Bob with its own authority");
		assertEquals(BOB_DID, engine.jobs().getJobData(request.getID(), bob).get(Fields.CALLER),
			"the request is the admitted caller's own");
	}

	@Test
	public void testAnAdaptersOwnMessageComesFromTheAdapter() {
		// A session that asked an adapter for its messages gets them from the
		// adapter, or one of its sub-principals, by the route the adapter wrote.
		createTaskAgentAs(RequestContext.of(ALICE_DID), "adapter-source", null);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("adapter-source");
		Blob sid = Blob.fromHex("55555555555555555555555555555555");
		agent.sessions().create(sid, ALICE_DID, null);
		AAdapter rooms = engine.getAdapter("test");
		RequestContext from = rooms.sourceContext("design-review", Maps.of("room", "design-review"),
			covia.venue.RouteText.of("a post"));
		assertTrue(((AgentAdapter) engine.getAdapter("agent")).deliverSessionMessage(from, ALICE_DID,
			Strings.create("adapter-source"), sid, Strings.create("posted")));
		awaitFinished(agent);
		AMap<AString, ACell> turn = firstTurn(agent, sid);
		assertEquals(rooms.principal("design-review"), turn.get(Fields.CALLER));
		assertEquals(from.getRoute(), turn.get(Fields.ROUTE));
	}

	@Test
	public void testASessionTakesOnlySoManyMessagesFromAnAdapterAtOnce() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		createTaskAgentAs(alice, "adapter-flood", null);
		AgentAdapter agents = (AgentAdapter) engine.getAdapter("agent");
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("adapter-flood");
		agent.suspend(Strings.create("so that the messages wait"));
		Blob sid = Blob.fromHex("55555555555555555555555555555556");
		agent.sessions().create(sid, ALICE_DID, null);
		RequestContext from = engine.getAdapter("test").sourceContext("flood", Maps.empty(), covia.venue.RouteText.of("a post"));
		for (int i = 0; i < AgentAdapter.MAX_SESSION_WAITING; i++) {
			assertTrue(agents.deliverSessionMessage(from, ALICE_DID, agent.getAgentId(), sid, CVMLong.create(i)));
		}
		UnavailableException full = assertThrows(UnavailableException.class,
			() -> agents.deliverSessionMessage(from, ALICE_DID, agent.getAgentId(), sid, Strings.create("one more")));
		assertEquals(AgentAdapter.SESSION_FULL.formatted(AgentAdapter.MAX_SESSION_WAITING), full.getMessage());
		assertEquals(AgentAdapter.MAX_SESSION_WAITING, agent.session(sid).pending().count());
		assertTrue(agents.deliverSessionMessage(ALICE_DID, agent.getAgentId(), sid, ALICE_DID, Blob.fromHex("77770003"),
			Strings.create("a chat")), "a chat is still taken");
	}

	@Test
	public void testProvenanceIsRecordedBesideTheRequestNeverInIt() {
		// Only the venue says who asked and what carried the request: ingress
		// records the caller and the context's route beside the content, which
		// reaches the agent as it was sent (COG-20 §4).
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString address = createTaskAgentAs(alice, "provenance-ingress", null);
		AMap<AString, ACell> input = Maps.of("ask", "hi", Fields.AUTHENTICATION, Maps.of("method", "forged"),
			Fields.ROUTE, Vectors.of(Maps.of(Fields.ADAPTER, "forged")));
		AMap<AString, ACell> details = Maps.of("sender", Maps.of("id", "sender-1"));
		AuthResult result = new AuthResult(ALICE_DID, Strings.create("test:sender-1"),
			new AuthResult.Credential(Strings.create("provider-session"), null, null),
			new AuthResult.Authentication(Strings.create("test"), Strings.create(ALICE_DID + "/test/bot"), null,
				Sets.empty(), details), null, null);
		RequestContext viaChannel = engine.channelContext(ALICE_DID, result);
		assertEquals(ALICE_DID, viaChannel.getAuthorityDID());
		assertEquals(result.toData().dissoc(AuthResult.USER_DID), viaChannel.getAuthentication());
		AVector<ACell> channelRoute = viaChannel.getRoute();
		assertEquals(1, channelRoute.count(), "the request started at the binding: " + channelRoute);
		AMap<AString, ACell> bindingRecord = RT.ensureMap(channelRoute.get(0));
		assertEquals(Strings.create("test"), bindingRecord.get(Fields.VIA));
		assertEquals(ALICE_DID, bindingRecord.get(Fields.PRINCIPAL), "vouching for the principal it identified");
		assertEquals(Strings.create("bot"), bindingRecord.get(Fields.NAME));
		assertEquals(ALICE_DID, bindingRecord.get(Fields.OWNER));
		assertEquals(Maps.of("id", "sender-1"), bindingRecord.get(Strings.create("sender")));
		assertNull(alice.getAuthentication(), "only a channel context carries a record");
		assertEquals(CVMBool.TRUE, RT.getIn(alice.getRoute(), 0, RequestContext.ROUTE_DIRECT), "a request made in process for Alice is hers directly");
		assertEquals(ALICE_DID, RT.getIn(alice.getRoute(), 0, Fields.PRINCIPAL));

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("provenance-ingress");
		Blob plainSid = Blob.fromHex("33333333333333333333333333333333");
		Blob channelSid = Blob.fromHex("44444444444444444444444444444444");
		agent.sessions().create(plainSid, ALICE_DID, null);
		agent.sessions().create(channelSid, ALICE_DID, null);

		assertEquals(input, RT.getIn(requestIn(alice, address, plainSid, input), Fields.OUTPUT, "completed"),
			"content reaches the agent as sent");
		assertEquals(input, RT.getIn(requestIn(viaChannel, address, channelSid, input), Fields.OUTPUT, "completed"));
		awaitFinished(agent);

		AMap<AString, ACell> plainTurn = firstTurn(agent, plainSid);
		assertEquals(ALICE_DID, plainTurn.get(Fields.CALLER));
		assertEquals(alice.getRoute(), plainTurn.get(Fields.ROUTE), "a route inside the content is content: the turn's is the request's");
		assertNull(plainTurn.get(Fields.AUTHENTICATION), "a record inside the content is content");
		AMap<AString, ACell> channelTurn = firstTurn(agent, channelSid);
		assertEquals(ALICE_DID, channelTurn.get(Fields.CALLER));
		assertEquals(viaChannel.getRoute(), channelTurn.get(Fields.ROUTE), "the route travels beside the turn");
		assertNull(channelTurn.get(Fields.AUTHENTICATION), "the route stands in for the record");

		// Views outside the agent's runtime never show the route
		AVector<ACell> entries = RT.ensureVector(RT.getIn(engine.jobs().invokeOperation("v/ops/agent/history",
			Maps.of(Fields.AGENT_ID, "provenance-ingress", Fields.SESSION_ID, Strings.create(channelSid.toHexString())),
			alice).awaitResult(5000), "entries"));
		assertFalse(entries.isEmpty());
		for (ACell entry : entries) assertNull(RT.getIn(entry, Fields.ROUTE), "history leaves the route out: " + entry);
		int seen = 0;
		for (ACell cycle : agent.getTimeline()) {
			for (AString part : List.of(Fields.TASKS, Fields.MESSAGES)) {
				AVector<ACell> records = RT.ensureVector(RT.getIn(cycle, part));
				if (records == null) continue;
				for (ACell r : records) {
					seen++;
					assertNull(RT.getIn(r, Fields.ROUTE), "the timeline leaves it out: " + r);
				}
			}
		}
		assertTrue(seen > 0, "the timeline recorded what the cycles were given");
	}

	@Test
	public void testARequestRecordsTheRouteThatCarriedIt() {
		// An agent is told when a request came through one of its owner's access
		// tokens rather than from the owner, and through which callable: ingress
		// records the request's route beside the caller, from its context alone.
		// The route is the request's own: work rebuilt from what it kept has none
		// of its own (ACCESS_TOKENS.md, CALLABLES.md).
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString address = createTaskAgentAs(alice, "token-provenance", null);
		String bearer = RT.getIn(engine.jobs().invokeOperation("v/ops/token/create", Maps.of(
			Fields.NAME, "outside-bot", Fields.ACCESS, Maps.of("test", Maps.empty()),
			Fields.CAPS, Vectors.of(Capability.create(Strings.create("g/token-provenance"), Abilities.AGENT_REQUEST),
				Capability.create(Strings.create("v/ops/agent/request"), Abilities.INVOKE),
				Capability.create(Strings.create("x/callable/"), Abilities.CALLABLE_MANAGE),
				Capability.create(Strings.create("x/callable/"), Abilities.CALLABLE_CALL),
				Capability.create(Strings.create("v/ops/callable/"), Abilities.INVOKE))),
			alice).awaitResult(5000), Fields.TOKEN).toString();
		AMap<AString, ACell> reference = engine.tokens().lookup(bearer);
		RequestContext viaToken = engine.tokenContext(reference);
		assertEquals(1, viaToken.getRoute().count(), "the request started with the token");
		AMap<AString, ACell> tokenStep = RT.ensureMap(viaToken.getRoute().get(0));
		assertEquals(Strings.create("token"), tokenStep.get(Fields.VIA));
		assertEquals(ALICE_DID, tokenStep.get(Fields.PRINCIPAL), "vouching for its issuer");
		assertEquals(reference, tokenStep.dissoc(Fields.VIA).dissoc(Fields.PRINCIPAL).dissoc(Fields.TEXT), "named by its reference");
		RequestContext keptWork = engine.contextOf(ALICE_DID, Engine.stateOf(viaToken));
		assertNull(keptWork.getRoute(), "work rebuilt from its kept authority alone is not the request");
		assertFalse(keptWork.getTokens().isEmpty(), "but the token still narrows it");

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("token-provenance");
		Blob directSid = Blob.fromHex("55555555555555555555555555555555");
		Blob tokenSid = Blob.fromHex("66666666666666666666666666666666");
		Blob keptSid = Blob.fromHex("77777777777777777777777777777777");
		Blob callSid = Blob.fromHex("99999999999999999999999999999999");
		Blob tokenCallSid = Blob.fromHex("88888888888888888888888888888888");
		for (Blob sid : List.of(directSid, tokenSid, keptSid, callSid, tokenCallSid)) agent.sessions().create(sid, ALICE_DID, null);

		AMap<AString, ACell> forged = Maps.of("ask", "hi", Fields.ROUTE, Vectors.of(tokenStep.assoc(Fields.NAME, Strings.create("forged"))));
		assertEquals(forged, RT.getIn(requestIn(alice, address, directSid, forged), Fields.OUTPUT, "completed"),
			"content reaches the agent as sent");
		requestIn(viaToken, address, tokenSid, Maps.of("ask", "hi"));
		requestIn(keptWork, address, keptSid, Maps.of("ask", "later"));

		// A callable the token made, within its caps, asks the agent for whoever
		// calls it: a call from Bob did not come through the token, while a call
		// through the token keeps the token's step before the callable's
		engine.jobs().invokeOperation("v/ops/callable/create", Maps.of(Fields.NAME, "ask-helper",
			Fields.OPERATION, "v/ops/agent/request", Fields.CAPS, Vectors.of(
				Capability.create(Strings.create("g/token-provenance"), Abilities.AGENT_REQUEST),
				Capability.create(Strings.create("v/ops/agent/request"), Abilities.INVOKE)),
			Fields.GATE, "v/ops/callable/gates/anyone"), viaToken).awaitResult(5000);
		callAskHelper(RequestContext.of(BOB_DID), address, callSid);
		callAskHelper(viaToken, address, tokenCallSid);
		awaitFinished(agent);

		assertEquals(alice.getRoute(), firstTurn(agent, directSid).get(Fields.ROUTE), "a route inside the content is content");
		AMap<AString, ACell> tokenTurn = firstTurn(agent, tokenSid);
		assertEquals(Vectors.of(tokenStep), tokenTurn.get(Fields.ROUTE));
		assertEquals(ALICE_DID, tokenTurn.get(Fields.CALLER), "the request is still its issuer's");
		assertEquals(Vectors.empty(), firstTurn(agent, keptSid).get(Fields.ROUTE),
			"work rebuilt with no route of its own records an empty one, never none");
		AVector<ACell> bobsRoute = RT.ensureVector(firstTurn(agent, callSid).get(Fields.ROUTE));
		assertEquals(2, bobsRoute.count(), "Bob asked directly, then the callable handed his request to Alice: " + bobsRoute);
		assertEquals(CVMBool.TRUE, RT.getIn(bobsRoute, 0, RequestContext.ROUTE_DIRECT));
		assertEquals(BOB_DID, RT.getIn(bobsRoute, 0, Fields.PRINCIPAL), "the request started with Bob");
		AMap<AString, ACell> callableStep = RT.ensureMap(bobsRoute.get(1));
		assertEquals(Strings.create("callable"), callableStep.get(Fields.VIA));
		assertEquals(Strings.create("ask-helper"), callableStep.get(Fields.NAME));
		assertEquals(ALICE_DID, callableStep.get(Fields.PRINCIPAL), "the callable's record vouches for its issuer");
		assertEquals(ALICE_DID, firstTurn(agent, callSid).get(Fields.CALLER),
			"the call is its issuer's work: its route, not its caller, says Bob called it through the callable");
		assertEquals(Vectors.of(tokenStep, callableStep), firstTurn(agent, tokenCallSid).get(Fields.ROUTE),
			"a call keeps the route of the request that made it, and a token's request is its issuer's");
		for (Blob sid : List.of(directSid, tokenSid, keptSid, callSid, tokenCallSid)) {
			assertFalse(agent.session(sid).getRecord().toString().contains(bearer), "the bearer is never recorded");
		}

		// Work a call left, rebuilt from its kept authority, is not the call
		assertNull(engine.contextOf(ALICE_DID, Maps.of(Fields.FRAME, Maps.of(Fields.AUTHORITY, ALICE_DID, Fields.CALLER, BOB_DID),
			Fields.CALLABLE, callableStep.dissoc(Fields.VIA).dissoc(Fields.PRINCIPAL).dissoc(Fields.TEXT))).getRoute());

		// Neither an agent nor its harness is a request through anything
		assertNull(engine.harnessContext(ALICE_DID, Strings.create("token-provenance")).getRoute());
		assertNull(engine.context(ALICE_DID, covia.grid.Principals.agentDID(ALICE_DID, Strings.create("token-provenance"))).getRoute());
	}

	@Test
	public void testANestedCallNamesTheCallerOfEachCallable() {
		// Carol calls Bob's relay, which calls Alice's ask-helper. The request is
		// Alice's work when it reaches her agent, and its route starts with Carol
		// and records each callable vouching for its issuer, so the agent can tell how it came
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString carol = Strings.create(ALICE_DID + "-carol");
		AString address = createTaskAgentAs(alice, "nested-provenance", null);
		engine.jobs().invokeOperation("v/ops/callable/create", Maps.of(Fields.NAME, "ask-helper",
			Fields.OPERATION, "v/ops/agent/request", Fields.CAPS, "unrestricted",
			Fields.GATE, "v/ops/callable/gates/anyone"), alice).awaitResult(5000);
		AString askHelper = Strings.create(ALICE_DID + "/x/callable/ask-helper");
		engine.jobs().invokeOperation("v/ops/callable/create", Maps.of(Fields.NAME, "relay",
			Fields.OPERATION, "v/ops/callable/call",
			Fields.CAPS, Vectors.of(Capability.create(askHelper, Abilities.CALLABLE_CALL)),
			Fields.GATE, "v/ops/callable/gates/anyone"), RequestContext.of(BOB_DID)).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("nested-provenance");
		Blob sid = Blob.fromHex("12121212121212121212121212121212");
		agent.sessions().create(sid, ALICE_DID, null);

		engine.jobs().invokeOperation("v/ops/callable/call", Maps.of(Fields.CALLABLE, BOB_DID + "/x/callable/relay",
			Fields.INPUT, Maps.of(Fields.CALLABLE, askHelper, Fields.INPUT, Maps.of(Fields.AGENT_ID, address,
				Fields.SESSION_ID, Strings.create(sid.toHexString()), Fields.INPUT, Maps.of("ask", "relayed"),
				Fields.WAIT, CVMLong.create(5000)))),
			RequestContext.of(carol)).awaitResult(5000);
		awaitFinished(agent);

		AMap<AString, ACell> turn = firstTurn(agent, sid);
		assertEquals(ALICE_DID, turn.get(Fields.CALLER), "the innermost call is its issuer's work");
		AVector<ACell> route = RT.ensureVector(turn.get(Fields.ROUTE));
		assertEquals(3, route.count(), String.valueOf(route));
		assertEquals(CVMBool.TRUE, RT.getIn(route, 0, RequestContext.ROUTE_DIRECT));
		assertEquals(carol, RT.getIn(route, 0, Fields.PRINCIPAL), "the request started with Carol");
		assertEquals(Strings.create("relay"), RT.getIn(route, 1, Fields.NAME));
		assertEquals(BOB_DID, RT.getIn(route, 1, Fields.OWNER));
		assertEquals(BOB_DID, RT.getIn(route, 1, Fields.PRINCIPAL), "Bob's relay handed Carol's request to Bob");
		assertEquals(Strings.create("ask-helper"), RT.getIn(route, 2, Fields.NAME));
		assertEquals(ALICE_DID, RT.getIn(route, 2, Fields.PRINCIPAL), "and Alice's callable handed it to Alice");
	}

	@Test
	public void testAFireScheduledThroughATokenIsCarriedByTheSchedulerAlone() {
		// A scheduled fire is a request of its own: the scheduler carried it, and
		// how it was scheduled is not part of its route. The token it was
		// scheduled through still narrows it, as it stands at each fire.
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString address = createTaskAgentAs(alice, "scheduled-provenance", null);
		String bearer = RT.getIn(engine.jobs().invokeOperation("v/ops/token/create", Maps.of(
			Fields.NAME, "planner-bot", Fields.ACCESS, Maps.of("test", Maps.empty()),
			Fields.CAPS, Vectors.of(Capability.create(Strings.create("g/scheduled-provenance"), Abilities.AGENT_REQUEST),
				Capability.create(Strings.create("v/ops/agent/request"), Abilities.INVOKE),
				Capability.create(Strings.create("v/ops/scheduler/schedule"), Abilities.INVOKE))),
			alice).awaitResult(5000), Fields.TOKEN).toString();
		RequestContext viaToken = engine.tokenContext(engine.tokens().lookup(bearer));
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("scheduled-provenance");
		Blob firedSid = Blob.fromHex("abababababababababababababababab");
		Blob refusedSid = Blob.fromHex("cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd");
		for (Blob sid : List.of(firedSid, refusedSid)) agent.sessions().create(sid, ALICE_DID, null);
		ACell fired = scheduleRequest(viaToken, address, firedSid);
		ACell refused = scheduleRequest(viaToken, address, refusedSid);

		engine.jobs().invokeOperation("v/ops/scheduler/trigger", Maps.of("handle", fired), alice).awaitResult(5000);
		awaitFinished(agent);
		AMap<AString, ACell> turn = firstTurn(agent, firedSid);
		assertEquals(ALICE_DID, turn.get(Fields.CALLER), "the user who scheduled it asked");
		AVector<ACell> route = RT.ensureVector(turn.get(Fields.ROUTE));
		assertEquals(1, route.count(), "started by the scheduler alone: " + route);
		assertEquals(Strings.create("scheduler"), RT.getIn(route, 0, Fields.VIA));
		assertEquals(ALICE_DID, RT.getIn(route, 0, Fields.PRINCIPAL), "vouching for the event's caller");
		assertNotNull(RT.getIn(route, 0, "handle"), "naming the event it fired");
		assertNotNull(RT.getIn(route, 0, Fields.DUE), "and when it was due");

		engine.jobs().invokeOperation("v/ops/token/delete", Maps.of(Fields.NAME, "planner-bot"), alice).awaitResult(5000);
		Job refusedFire = engine.jobs().invokeOperation("v/ops/scheduler/trigger", Maps.of("handle", refused), alice);
		assertThrows(covia.exception.JobFailedException.class, () -> refusedFire.awaitResult(5000),
			"the deleted token narrows the fire to nothing");
		AVector<ACell> refusedFrames = RT.ensureVector(agent.session(refusedSid).getRecord().get(Agent.KEY_FRAMES));
		AVector<ACell> refusedTurns = (refusedFrames == null || refusedFrames.isEmpty()) ? null
			: GoalTreeContext.activeConversation(RT.ensureMap(refusedFrames.get(0)));
		assertTrue(refusedTurns == null || refusedTurns.isEmpty(), "nothing reached the agent: " + refusedTurns);
	}

	@Test
	public void testAnAgentActingAsItselfStartsWithItsOwnRecord() {
		// Whatever carried the request that set an agent working, the agent's own
		// tool calls are its own requests: a second agent it asks is told who
		// asked, the first agent, and its route starts with the first agent's own
		// record, with nothing of how the first was reached.
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString target = createTaskAgentAs(alice, "route-target", null);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "route-relay",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm",
				"caps", "unrestricted", Fields.TOOLS, Vectors.of(Strings.create("v/ops/agent/request")))),
			alice).awaitResult(5000);
		Agent relay = engine.getVenueState().users().user(ALICE_DID).agent("route-relay");
		Agent targetAgent = engine.getVenueState().users().user(ALICE_DID).agent("route-target");
		Blob relaySid = Blob.fromHex("e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1e1");
		Blob targetSid = Blob.fromHex("e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2e2");
		relay.sessions().create(relaySid, ALICE_DID, null);
		targetAgent.sessions().create(targetSid, ALICE_DID, null);

		RequestContext carried = alice.via(Strings.create("test"), Maps.of(Fields.NAME, Strings.create("phone")));
		engine.jobs().invokeOperation("v/ops/agent/step", Maps.of(Fields.AGENT_ID, "route-relay",
			Fields.SESSION_ID, relaySid.toHexString(), "assistant", Maps.of("toolCalls", Vectors.of(Maps.of(
				"id", "ask-target", "name", "agent_request", "arguments", Maps.of(Fields.AGENT_ID, target,
					Fields.SESSION_ID, targetSid.toHexString(), Fields.INPUT, Maps.of("ask", "relayed"),
					Fields.WAIT, CVMLong.create(5000)))))),
			carried).awaitResult(5000);
		awaitFinished(targetAgent);

		AMap<AString, ACell> turn = firstTurn(targetAgent, targetSid);
		AString relayDID = covia.grid.Principals.agentDID(ALICE_DID, Strings.create("route-relay"));
		assertEquals(relayDID, turn.get(Fields.CALLER), "the relay asked as itself");
		assertEquals(Vectors.of(Maps.of(Fields.VIA, "agent", Fields.PRINCIPAL, relayDID)), turn.get(Fields.ROUTE),
			"its route is the relay's own record alone");
		RequestContext ownRun = engine.stepContext(engine.harnessContext(ALICE_DID, Strings.create("route-relay")),
			Strings.create("route-relay"));
		assertEquals(Vectors.of(Maps.of(Fields.VIA, "agent", Fields.PRINCIPAL, relayDID)), ownRun.getRoute(),
			"as any step of the agent's own run starts");
	}

	private ACell scheduleRequest(RequestContext ctx, AString address, Blob sid) {
		return RT.getIn(engine.jobs().invokeOperation("v/ops/scheduler/schedule", Maps.of(
			"operation", "v/ops/agent/request", "after", CVMLong.create(3_600_000L),
			"input", Maps.of(Fields.AGENT_ID, address, Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.INPUT, Maps.of("ask", "scheduled"), Fields.WAIT, CVMLong.create(5000))), ctx).awaitResult(5000), "handle");
	}

	private void callAskHelper(RequestContext caller, AString address, Blob sid) {
		engine.jobs().invokeOperation("v/ops/callable/call", Maps.of(Fields.CALLABLE, ALICE_DID + "/x/callable/ask-helper",
			Fields.INPUT, Maps.of(Fields.AGENT_ID, address, Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.INPUT, Maps.of("ask", "called"), Fields.WAIT, CVMLong.create(5000))),
			caller).awaitResult(5000);
	}

	private ACell requestIn(RequestContext caller, AString address, Blob sid, ACell input) {
		return engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, address, Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.INPUT, input, Fields.WAIT, CVMLong.create(5000)), caller).awaitResult(5000);
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> firstTurn(Agent agent, Blob sid) {
		AVector<ACell> frames = (AVector<ACell>) agent.session(sid).getRecord().get(Agent.KEY_FRAMES);
		return (AMap<AString, ACell>) GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0))).get(0);
	}

	@Test
	public void testOlderA2ACapsCannotSilentlyOverrideAccepts() {
		// A public agent's a2a.caps reads as accepts "anyone", so an accepts beside
		// it that says otherwise is refused rather than silently overridden.
		AMap<AString, ACell> legacy = Maps.of(Fields.A2A, Maps.of("public", true, "caps", "unrestricted"));
		Job both = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "legacy-both", Fields.CONFIG, legacy.assoc(Fields.ACCEPTS, Vectors.of(BOB_DID))),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> both.awaitResult(5000));
		assertTrue(both.getErrorMessage().contains(Admission.A2A_CAPS_OVERRIDES_ACCEPTS), both.getErrorMessage());

		Job created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "legacy-open", Fields.CONFIG, legacy), RequestContext.of(ALICE_DID));
		created.awaitResult(5000);
		Job narrowed = engine.jobs().invokeOperation("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "legacy-open", Fields.CONFIG, Maps.of(Fields.ACCEPTS, Vectors.of(BOB_DID))),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> narrowed.awaitResult(5000));
		assertTrue(narrowed.getErrorMessage().contains(Admission.A2A_CAPS_OVERRIDES_ACCEPTS),
			narrowed.getErrorMessage());
	}

	@Test
	public void testAdmissionMalformedPolicyIsRejectedAtAuthorTime() {
		for (ACell bad : new ACell[] {Strings.create("everyone"), Vectors.of(Strings.create("bob")), CVMLong.create(42)}) {
			Job create = engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, "bad-accepts", Fields.CONFIG, Maps.of(Fields.ACCEPTS, bad)),
				RequestContext.of(ALICE_DID));
			assertThrows(covia.exception.JobFailedException.class, () -> create.awaitResult(5000));
			assertTrue(create.getErrorMessage().contains("config.accepts"), create.getErrorMessage());
		}
		User alice = engine.getVenueState().users().user(ALICE_DID);
		assertTrue(alice == null || alice.agent("bad-accepts") == null, "a rejected create leaves no agent");

		AString address = createAgentAs(RequestContext.of(ALICE_DID), "later-bad", Admission.VENUE);
		Job update = engine.jobs().invokeOperation("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "later-bad", Fields.CONFIG, Maps.of(Fields.ACCEPTS, Strings.create("everyone"))),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> update.awaitResult(5000));
		assertTrue(engine.crossUserAllows(engine.venueContext(), address, Abilities.AGENT_REQUEST),
			"a rejected update leaves the policy untouched");
	}

	@Test
	public void testAuthenticatedCallerCanReadPublicQualifiedAgent() {
		AString publicDID = engine.publicPrincipal();
		AString id = Strings.create("public-qualified-" + Math.abs(ALICE_DID.hashCode()));
		TestAgents.ensure(engine.getVenueState().users().ensure(publicDID), id, Maps.empty(), null);

		AMap<AString, ACell> info = ((AgentAdapter) engine.getAdapter("agent"))
			.agentInfo(RequestContext.of(BOB_DID), Strings.create(publicDID + "/g/" + id));
		assertNotNull(info);
		assertEquals(Strings.create(publicDID + "/g/" + id), info.get(Fields.ADDRESS));
	}

	// ========== agent:create ==========

	/**
	 * Regression for #67 and #69: timeline entries must not snapshot the
	 * full agent config, and empty collection fields (messages/inbox/etc)
	 * must be elided. Confirms that the Sessions migration's "only include
	 * non-empty collections" rule (AgentAdapter.java:1509) holds.
	 */
	@Test
	public void testTimelineEntryOmitsConfigAndEmptyCollections() {
		// Sizable config that would bloat the timeline if snapshotted per transition
		AMap<AString, ACell> bigConfig = Maps.of(
			Fields.OPERATION, Strings.create("v/test/ops/echo"),
			Strings.create("systemPrompt"), Strings.create(
				"A relatively long system prompt that we want to confirm is NOT "
				+ "duplicated across every timeline entry. Repeat repeat repeat."),
			Strings.create("responseFormat"), Maps.of(
				Strings.create("name"), Strings.create("Report"),
				Strings.create("schema"), Maps.of("type", "object"))
		);

		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "timeline-shape-agent", Fields.CONFIG, bigConfig),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User u = engine.getVenueState().users().user(ALICE_DID);
		Agent a = u.agent("timeline-shape-agent");
		Blob sid = Blob.fromHex("eeee0001eeee0001eeee0001eeee0001");
		a.sessions().create(sid, ALICE_DID, null);
		a.session(sid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(sid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hi")));

		engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "timeline-shape-agent",
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID)).awaitResult(6000);

		AVector<ACell> timeline = u.agent("timeline-shape-agent").getTimeline();
		assertNotNull(timeline, "Timeline should exist after trigger");
		assertTrue(timeline.count() >= 1, "At least one timeline entry expected");

		for (ACell entryCell : timeline) {
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> entry = (AMap<AString, ACell>) entryCell;

			// #67: per-entry config snapshot must not appear
			assertNull(entry.get(Agent.KEY_CONFIG),
				"#67: timeline entry must not snapshot full config; got: " + entry);
			assertNull(entry.get(Agent.KEY_STATE),
				"#67: timeline entry must not snapshot full state; got: " + entry);

			// #69: empty collections must be elided, not stored as empty.
			// RT.ensureVector returns null on a non-vector — guard before
			// reading count so a regression that stored e.g. an empty map
			// fails with a clean assertion, not NPE.
			ACell messages = entry.get(Fields.MESSAGES);
			if (messages != null) {
				AVector<?> messagesVec = RT.ensureVector(messages);
				assertNotNull(messagesVec,
					"Fields.MESSAGES must be a vector when present; got: " + messages);
				assertTrue(messagesVec.count() > 0,
					"#69: empty 'messages' must be omitted, not stored as empty vector");
			}
			ACell tasks = entry.get(Fields.TASKS);
			if (tasks != null) {
				AVector<?> tasksVec = RT.ensureVector(tasks);
				assertNotNull(tasksVec,
					"Fields.TASKS must be a vector when present; got: " + tasks);
				assertTrue(tasksVec.count() > 0,
					"#69: empty 'tasks' must be omitted, not stored as empty vector");
			}
		}
	}

	@Test
	public void testCreateAgent() {
		ACell input = Maps.of(Fields.AGENT_ID, "my-assistant");
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result, "Create should return a result");
		assertEquals(Strings.create("my-assistant"), RT.getIn(result, Fields.AGENT_ID));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		Agent agent = engine.getVenueState().users().user(ALICE_DID)
			.agent("my-assistant");
		AMap<AString, ACell> config = agent.getConfig();
		assertEquals(engine.config().getDefaultTransitionOp(), config.get(Fields.OPERATION));
		assertEquals(engine.config().getDefaultLlmOperation(),
			config.get(Strings.intern("llmOperation")));
		assertEquals(4, RT.ensureVector(config.get(Strings.intern("tools"))).count(),
			"no-config agent should start with skilled inspect/read/list/preferences tools");
		assertEquals(2, RT.ensureVector(config.get(Strings.intern("skillsets"))).count(),
			"no-config agent should discover workspace and venue skills");
		assertNull(config.get(Strings.intern("model")),
			"venue/provider should choose the default model");
		AMap<AString, ACell> context = RT.ensureMap(engine.jobs().invokeOperation(
			"v/ops/agent/context", Maps.of(Fields.AGENT_ID, "my-assistant"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals(Strings.create("claude-sonnet-5-6"), context.get(Strings.intern("model")),
			"inspection should expose the effective model supplied by the model operation");
	}

	/** An agent whose config names no LLM operation, and no prompt to have one written in for, runs on the venue's. */
	@Test
	public void testAnAgentThatNamesNoModelRunsOnTheVenuesDefault() {
		Engine venue = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.DEFAULT_LLM_OPERATION, "v/test/ops/llm"));
		try {
			Engine.addDemoAssets(venue);
			RequestContext alice = RequestContext.of(ALICE_DID);
			venue.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "plain",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat")), alice).awaitResult(5000);
			assertNull(RT.getIn(venue.getVenueState().users().user(ALICE_DID).agent("plain").getConfig(), "llmOperation"));
			Job chat = venue.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, "plain", Fields.MESSAGE, "hello"), alice);
			assertNotNull(RT.getIn(chat.awaitResult(5000), Fields.RESPONSE));
		} finally {
			venue.close();
		}
	}

	@Test
	public void testCreateAgentWithConfig() {
		ACell input = Maps.of(
			Fields.AGENT_ID, "configured-agent",
			Fields.CONFIG, Maps.of("model", "gpt-4", "temperature", "0.7")
		);
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		job.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		assertNotNull(user);
		Agent agent = user.agent("configured-agent");
		assertNotNull(agent);
		AMap<AString, ACell> storedConfig = agent.getConfig();
		assertNotNull(storedConfig, "Config should be stored");
	}

	// ========== #205 — tool-capability advisory on create ==========

	@Test
	public void testToolWarningForDecision() {
		// null caps (couldn't determine — unreachable / not installed) → warn
		AString unknown = AgentAdapter.toolWarningFor("qwen2.5", "http://localhost:11434", null);
		assertNotNull(unknown);
		assertTrue(unknown.toString().contains("qwen2.5"));

		// caps without "tools" → warn
		AString noTools = AgentAdapter.toolWarningFor(
			"gemma3", "http://localhost:11434", java.util.List.of("completion", "vision"));
		assertNotNull(noTools);
		assertTrue(noTools.toString().contains("gemma3"));

		// caps including "tools" → no warning
		// Declared data: a resolved profile that says toolCalling: false warns without a probe.
		assertNull(AgentAdapter.declaredNoToolCalling(Maps.empty(), null, Strings.create("v/ops/x")));
		AString declared = AgentAdapter.declaredNoToolCalling(
			Maps.of("options", Maps.of("toolCalling", CVMBool.FALSE)),
			Strings.create("tiny"), Strings.create("v/ops/langchain/ollama"));
		assertTrue(declared.toString().contains("'tiny'") && declared.toString().contains("tool calling is off"), declared.toString());
		assertNull(AgentAdapter.toolWarningFor(
			"qwen2.5", "http://localhost:11434", java.util.List.of("completion", "tools")));
	}

	@Test
	public void testCreateOllamaWithToolsWarnsWhenUnverifiable() {
		// url points at a dead port → probe fails fast → "couldn't confirm" advisory.
		// Deterministic across environments (nothing serves Ollama on port 1).
		ACell input = Maps.of(
			Fields.AGENT_ID, "ollama-tooler",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/ollama",
				"model", "qwen2.5",
				"url", "http://localhost:1",
				"tools", Vectors.of(Strings.create("v/ops/covia/read"))));
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		assertNotNull(warnings, "Ollama + tools with an unverifiable model should carry a warning");
		assertEquals(1, warnings.count());
		assertTrue(RT.ensureString(warnings.get(0)).toString().contains("qwen2.5"));
	}

	@Test
	public void testCreateOllamaWithoutToolsNoWarning() {
		// No tools declared → nothing to check, even for Ollama.
		ACell input = Maps.of(
			Fields.AGENT_ID, "ollama-plain",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/ollama",
				"model", "qwen2.5",
				"url", "http://localhost:1"));
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNull(RT.getIn(result, Fields.WARNINGS), "No tools → no advisory");
	}

	@Test
	public void testCreateNonOllamaWithToolsNoWarning() {
		// Hosted providers don't expose model capabilities in advance — silence
		// beats a guess, so no probe and no warning.
		ACell input = Maps.of(
			Fields.AGENT_ID, "openai-tooler",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"tools", Vectors.of(Strings.create("v/ops/covia/read"))));
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNull(RT.getIn(result, Fields.WARNINGS), "Non-Ollama provider → no advisory");
	}

	@Test
	public void testCreateWarnsOnRawApiKey() {
		// A raw credential in config persists unredacted on the lattice —
		// the supported pattern is a secret-store reference.
		ACell input = Maps.of(
			Fields.AGENT_ID, "raw-key-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"apiKey", "sk-live-abcdef123456"));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		assertNotNull(warnings, "raw apiKey in config should carry a warning");
		assertEquals(1, warnings.count());
		String w = RT.ensureString(warnings.get(0)).toString();
		assertTrue(w.contains("v/ops/secret/set"),
			"warning should name the remedy as an invocable catalog path: " + w);
		assertTrue(w.contains("s/<name>"), "warning should show the reference form: " + w);
	}

	@Test
	public void testCreateSecretRefApiKeyNoWarning() {
		// Secret references are the supported pattern — both accepted prefixes.
		for (String ref : new String[] {"s/OPENAI_API_KEY", "/s/OPENAI_API_KEY"}) {
			ACell input = Maps.of(
				Fields.AGENT_ID, "ref-key-agent-" + ref.length(),
				Fields.CONFIG, Maps.of(
					"operation", "v/ops/llmagent/chat",
					"llmOperation", "v/ops/langchain/openai",
					"model", "gpt-5.4-mini",
					"apiKey", ref));
			ACell result = engine.jobs().invokeOperation(
				"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);
			assertNull(RT.getIn(result, Fields.WARNINGS),
				"secret reference " + ref + " → no advisory");
		}
	}

	@Test
	public void testCreateAndUpdateWarnOnUnclassifiedContextOperations() {
		Hash contextHash = engine.storeAsset(JSON.printPretty(Maps.of(
			Fields.NAME, Strings.create("Legacy context echo"),
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, Strings.create("test:echo"),
				Fields.INPUT, Maps.empty()))), null);
		Hash loadHash = engine.storeAsset(JSON.printPretty(Maps.of(
			Fields.NAME, Strings.create("Legacy load echo"),
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, Strings.create("test:echo"),
				Fields.INPUT, Maps.empty()))), null);
		String contextOp = "a/" + contextHash.toHexString();
		String loadOp = "a/" + loadHash.toHexString();
		AMap<AString, ACell> config = Maps.of(
			Fields.CONTEXT, Vectors.of(Maps.of(Fields.OP, contextOp)),
			Fields.LOADS, Maps.of("legacy-load", Maps.of(Fields.OP, loadOp)));

		RequestContext alice = RequestContext.of(ALICE_DID);
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "unclassified-context-op-agent",
			Fields.CONFIG, config), alice).awaitResult(5000);
		ACell createWarnings = RT.getIn(created, Fields.WARNINGS);
		assertNotNull(createWarnings, created.toString());
		assertTrue(createWarnings.toString().contains(contextOp), createWarnings.toString());
		assertTrue(createWarnings.toString().contains(loadOp), createWarnings.toString());
		assertTrue(createWarnings.toString().contains("operation.readOnly"), createWarnings.toString());

		ACell updated = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "unclassified-context-op-agent",
			Fields.CONFIG, Maps.of("model", "gpt-5.4-mini")), alice).awaitResult(5000);
		ACell updateWarnings = RT.getIn(updated, Fields.WARNINGS);
		assertNotNull(updateWarnings, updated.toString());
		assertTrue(updateWarnings.toString().contains(contextOp), updateWarnings.toString());
		assertTrue(updateWarnings.toString().contains(loadOp), updateWarnings.toString());
	}

	// ========== Agent ops via the internal path (the LLM tool-loop seam) ==========

	@Test
	public void testAgentLifecycleOpsInvokableInternally() throws Exception {
		// Regression (#85 fall-out, caught live by an agent calling agent_create
		// as a tool): lifecycle ops reached via the transient-Job internal path must
		// delegate to the Job-aware dispatch — a real, owner-attributed Job —
		// not throw UnsupportedOperationException.
		ACell created = engine.jobs().invokeInternal("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tool-made",
				Fields.CONFIG, Maps.of("llmOperation", "v/test/ops/llm")),
			RequestContext.of(ALICE_DID)).get(5, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(Strings.create("tool-made"), RT.getIn(created, Fields.AGENT_ID));
		assertNull(RT.getIn(created, Fields.CREATED),
			"successful create needs no redundant created flag");

		// Job-worthy: the create is on the record as a persisted Job.
		boolean createJobFound = false;
		for (var e : engine.jobs().getJobs(RequestContext.of(ALICE_DID)).entrySet()) {
			ACell in = RT.getIn(e.getValue(), Fields.INPUT);
			if (Strings.create("tool-made").equals(RT.getIn(in, Fields.AGENT_ID))) {
				createJobFound = true;
				break;
			}
		}
		assertTrue(createJobFound, "internal agent:create must persist an audit Job");

		ACell updated = engine.jobs().invokeInternal("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "tool-made",
				Fields.CONFIG, Maps.of("model", "gpt-5.4-mini")),
			RequestContext.of(ALICE_DID)).get(5, java.util.concurrent.TimeUnit.SECONDS);
		assertNotNull(updated);
	}

	@Test
	public void testAgentReadsStayJobFreeInternally() throws Exception {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "readable",
				Fields.CONFIG, Maps.of("llmOperation", "v/test/ops/llm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		long jobsBefore = engine.jobs().getJobs(RequestContext.of(ALICE_DID)).count();

		ACell list = engine.jobs().invokeInternal("v/ops/agent/list", Maps.empty(),
			RequestContext.of(ALICE_DID)).get(5, java.util.concurrent.TimeUnit.SECONDS);
		AVector<ACell> agents = RT.ensureVector(RT.getIn(list, Strings.create("agents")));
		assertNotNull(agents);

		ACell info = engine.jobs().invokeInternal("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "readable"),
			RequestContext.of(ALICE_DID)).get(5, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(Strings.create("readable"), RT.getIn(info, Fields.AGENT_ID));

		// Reads share the #180 job-free accessors: no new Jobs minted.
		assertEquals(jobsBefore, engine.jobs().getJobs(RequestContext.of(ALICE_DID)).count(),
			"agent list/info via the internal path must not create Jobs");
	}

	@Test
	public void testCreateNotesEmptyOwnSkillsSpace() {
		// Not a problem report: w/skills ships in every standard template
		// precisely so an agent has somewhere to author personal skills, and it
		// is empty until one does. The note is a prompt to use it.
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-nothing-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"skillsets", Vectors.of(Strings.create("w/skills"))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell warnings = RT.getIn(result, Fields.WARNINGS);
		assertNotNull(warnings, "expected the empty-own-skills note: " + result);
		assertTrue(warnings.toString().contains("skillset empty: w/skills"), warnings.toString());
		// A fact, nothing more — what to do about it lives in the skills skill.
		assertFalse(warnings.toString().contains("load skill"), warnings.toString());
	}

	/** Skills may share a name; whoever sets the agent up is told, on create and on update (#806). */
	@Test
	public void testCreateAndUpdateWarnOfSkillsSharingAName() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		for (String path : new String[] {"w/shared-a/report", "w/shared-b/report", "w/shared-b/other"}) {
			engine.jobs().invokeInternal("v/ops/covia/write", Maps.of("path", path,
				"value", Maps.of(Fields.DESCRIPTION, "Skill at " + path)), ctx).get(5, java.util.concurrent.TimeUnit.SECONDS);
		}
		String warning = AgentAdapter.SHARED_SKILL_NAMES + "report (w/shared-a/report, w/shared-b/report)";
		AMap<AString, ACell> config = Maps.of(
			"operation", "v/ops/llmagent/chat",
			"llmOperation", "v/ops/langchain/openai",
			"model", "gpt-5.4-mini");

		ACell both = Vectors.of(Strings.create("w/shared-a"), Strings.create("w/shared-b"));
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "shared-names",
			Fields.CONFIG, config.assoc(Strings.create("skillsets"), both)), ctx).awaitResult(5000);
		assertTrue(strings(RT.getIn(created, Fields.WARNINGS)).contains(warning), created.toString());

		ACell one = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "shared-names",
			Fields.CONFIG, Maps.of("skillsets", Vectors.of(Strings.create("w/shared-a")))), ctx).awaitResult(5000);
		assertNull(RT.getIn(one, Fields.WARNINGS), "one skill has the name now: " + one);

		// A pinned load that adds the second skillset counts as part of the setup.
		ACell pinned = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "shared-names",
			Fields.CONFIG, Maps.of("loads", Maps.of("w/shared-note",
				Maps.of("skillsets", Vectors.of(Strings.create("w/shared-b")))))), ctx).awaitResult(5000);
		assertTrue(strings(RT.getIn(pinned, Fields.WARNINGS)).contains(warning), pinned.toString());
	}

	private static java.util.List<String> strings(ACell values) {
		java.util.List<String> out = new java.util.ArrayList<>();
		AVector<ACell> vector = RT.ensureVector(values);
		for (long i = 0; vector != null && i < vector.count(); i++) out.add(vector.get(i).toString());
		return out;
	}

	/**
	 * A venue source that does not resolve IS reported: these advisories are
	 * read by agents, and a v/ path is published at boot or by a module, so one
	 * resolving to nothing is a name that will most likely never resolve.
	 */
	@Test
	public void testCreateWarnsOnMissingVenueSkillsSource() {
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-venue-typo-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"skillsets", Vectors.of(Strings.create("v/skills/definitely-not-real"))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell warnings = RT.getIn(result, Fields.WARNINGS);
		assertNotNull(warnings, "a missing venue skill source should be flagged: " + result);
		assertTrue(warnings.toString().contains(
			"skillset missing: v/skills/definitely-not-real"), warnings.toString());
		assertFalse(warnings.toString().contains("load skill"), warnings.toString());
	}

	@Test
	public void testCreateWarnsWhenSkillRefIsADirectory() {
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-wrong-kind-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"skills", Vectors.of(Strings.create("v/skills"))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell warnings = RT.getIn(result, Fields.WARNINGS);
		assertNotNull(warnings, "a skill ref pointing at a directory should be flagged");
		assertTrue(warnings.toString().contains(
			"skill is a skillset, not a skill: v/skills"), warnings.toString());
	}

	@Test
	public void testCreateWarnsOnMalformedSkills() {
		// A malformed config.skills THROWS at transition time — flag it at
		// create, when it's fixable.
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-malformed-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"skillsets", "w/skills"));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		assertNotNull(warnings, "malformed config.skills should carry a warning");
		String w = RT.ensureString(warnings.get(0)).toString();
		assertTrue(w.contains("config.skills"), w);
	}

	@Test
	public void testCreateResolvableSkillsNoWarning() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of("path", "w/skills/demo",
				"value", Maps.of("description", "A demo skill")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-ok-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"model", "gpt-5.4-mini",
				"skillsets", Vectors.of(Strings.create("w/skills"))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertNull(RT.getIn(result, Fields.WARNINGS), "resolvable skills source → no advisory");
	}

	@Test
	public void testCreateWarnsOnUnresolvableTool() {
		// OpenAI provider (no capability probe) so the only advisory in play is
		// tool resolution. One tool resolves, one doesn't → warn about the latter.
		ACell input = Maps.of(
			Fields.AGENT_ID, "bad-tools",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"tools", Vectors.of(
					Strings.create("v/ops/covia/list"),   // resolves (distinct from the message's example paths)
					Strings.create("v/ops/nope"))));       // does not resolve
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		assertNotNull(warnings, "unresolvable tool should carry a warning");
		assertEquals(1, warnings.count());
		String w = RT.ensureString(warnings.get(0)).toString();
		assertTrue(w.contains("v/ops/nope"), "warning names the unresolved op");
		assertFalse(w.contains("v/ops/covia/list"), "warning omits the op that resolves");
	}

	@Test
	public void testCreateWarnsOfToolsOnAnotherVenueWithoutFetchingThem() {
		// The other venue cannot be reached: had create fetched the tool to check
		// it, the failed fetch would be reported as an unavailable tool too.
		String elsewhere = "did:web:tools.invalid/v/ops/json/merge";
		RequestContext caller = RequestContext.of(ALICE_DID);
		Hash list = engine.resolveAsset(Strings.create("v/ops/covia/list"), caller).getID();
		ACell result = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "remote-tools",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"tools", Vectors.of(engine.assetDIDURL(list), Strings.create(elsewhere)))),
			caller).awaitResult(5000);

		assertEquals(Vectors.of(Strings.create(AgentAdapter.REMOTE_TOOLS.formatted(elsewhere))),
			RT.getIn(result, Fields.WARNINGS),
			"only the tool on another venue is flagged, and it is not fetched");
	}

	@Test
	public void testCreateResolvesAToolNamedByThisVenuesOwnDIDHere() {
		// The shared engine's public hostname resolves to no venue: a fetch
		// would fail and be reported as an unavailable tool.
		ACell result = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "own-did-tool",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"tools", Vectors.of(engine.config().getWebDID() + "/v/ops/covia/list"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertNull(RT.getIn(result, Fields.WARNINGS), "the tool resolves here, unfetched");
	}

	@Test
	public void testCreateReportsAToolOfAnUnhostedDIDKeyAsUnavailable() {
		// A did:key has no address, so its definition is never fetched: the tool
		// works only if this venue holds it, and is reported as any missing tool.
		RequestContext caller = RequestContext.of(ALICE_DID);
		Hash list = engine.resolveAsset(Strings.create("v/ops/covia/list"), caller).getID();
		String unhosted = TestEngine.uniqueDID("unhosted-tool-owner") + "/a/" + list.toHexString();
		ACell result = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "unhosted-key-tool",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai",
				"tools", Vectors.of(unhosted))),
			caller).awaitResult(5000);

		AVector<ACell> warnings = RT.ensureVector(RT.getIn(result, Fields.WARNINGS));
		assertNotNull(warnings, "a tool that cannot resolve is reported: " + result);
		assertEquals(1, warnings.count(), warnings.toString());
		assertNotEquals(Strings.create(AgentAdapter.REMOTE_TOOLS.formatted(unhosted)), warnings.get(0));
		assertTrue(warnings.get(0).toString().contains(unhosted), warnings.toString());
	}

	@Test
	public void testUpdateSharesCreateWarningsForMergedConfig() {
		RequestContext caller = RequestContext.of(ALICE_DID);
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "update-warnings",
			Fields.CONFIG, Maps.of("operation", "v/ops/llmagent/chat",
				"llmOperation", "v/ops/langchain/openai", "tools", Vectors.of("v/ops/nope"))),
			caller).awaitResult(5000);
		ACell expected = RT.getIn(created, Fields.WARNINGS);
		assertNotNull(expected);
		ACell updated = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "update-warnings", Fields.CONFIG, Maps.of("temperature", 0.5)),
			caller).awaitResult(5000);
		assertEquals(expected, RT.getIn(updated, Fields.WARNINGS),
			"updating another field must still report inherited configuration problems");
		ACell repaired = engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "update-warnings", Fields.CONFIG, Maps.of("tools", Vectors.empty())),
			caller).awaitResult(5000);
		assertNull(RT.getIn(repaired, Fields.WARNINGS), "repairing the config clears its advisory");
	}

	@Test
	public void testConfiguredToolWithoutMetadataReadIsVisibleEverywhere() {
		String toolPath = "w/ops/risk/issue-limit";
		AMap<AString, ACell> operation = Maps.of(
			Fields.NAME, Strings.create("Issue risk limit"),
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, Strings.create("test:echo"),
				Fields.INPUT, Maps.of("type", "object")));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, toolPath, Fields.VALUE, operation),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AMap<AString, ACell> config = Maps.of(
			Fields.OPERATION, Strings.create("v/ops/llmagent/chat"),
			"llmOperation", Strings.create("v/ops/langchain/openai"),
			Fields.TOOLS, Vectors.of(Strings.create(toolPath)),
			"caps", Vectors.of(Capability.create(
				Strings.create(toolPath), Strings.create("invoke"))));

		ACell created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "metadata-blind", Fields.CONFIG, config),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AVector<ACell> warnings = RT.ensureVector(RT.getIn(created, Fields.WARNINGS));
		assertNotNull(warnings, "create must warn when configured caps cannot read tool metadata");
		assertTrue(warnings.toString().contains(toolPath), warnings.toString());
		assertTrue(warnings.toString().contains("crud/read"), warnings.toString());

		ACell context = engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "metadata-blind"), RequestContext.of(ALICE_DID))
			.awaitResult(5000);
		String rendered = context.toString();
		assertTrue(rendered.contains("Configured tools unavailable"), rendered);
		assertTrue(rendered.contains(toolPath), rendered);
		assertTrue(rendered.contains("Do not claim"), rendered);
	}

	@Test
	public void testConfiguredToolWithMetadataReadIsOffered() {
		String toolPath = "w/ops/risk/readable-limit";
		AMap<AString, ACell> operation = Maps.of(
			Fields.NAME, Strings.create("Readable risk limit"),
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, Strings.create("test:echo"),
				Fields.INPUT, Maps.of("type", "object")));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, toolPath, Fields.VALUE, operation),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AMap<AString, ACell> config = Maps.of(
			Fields.OPERATION, Strings.create("v/ops/llmagent/chat"),
			"llmOperation", Strings.create("v/ops/langchain/openai"),
			Fields.TOOLS, Vectors.of(Strings.create(toolPath)),
			"caps", Vectors.of(
				Capability.create(Strings.create(toolPath), Strings.create("invoke")),
				Capability.create(Strings.create(toolPath), Strings.create("crud/read"))));

		ACell created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "metadata-reader", Fields.CONFIG, config),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertNull(RT.getIn(created, Fields.WARNINGS));

		String context = engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "metadata-reader"), RequestContext.of(ALICE_DID))
			.awaitResult(5000).toString();
		assertTrue(context.contains(toolPath),
			"the inspection-only palette retains the operation route: " + context);
		assertFalse(context.contains("Operation: " + toolPath),
			"the provider description must not repeat inspection provenance: " + context);
		assertFalse(context.contains("Configured tools unavailable"), context);
	}

	/** A goal-tree agent's inspected context carries the reply notice its live call does. */
	@Test
	public void goalTreeInspectionIncludesTheLiveReplyNotice() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "tree-preview-agent",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/goaltree/chat", "llmOperation", "v/test/ops/llm")),
			alice).awaitResult(5000);
		AMap<AString, ACell> inspected = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "tree-preview-agent", Fields.MESSAGE, "Hello"), alice).awaitResult(5000));
		AVector<ACell> messages = RT.ensureVector(inspected.get(Fields.MESSAGES));
		String tail = RT.getIn(messages.get(messages.count() - 1), "content").toString();
		assertTrue(tail.contains(covia.adapter.agent.ContextAssembler.REPLY_NOTICE), tail);

		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "tree-preview-agent", Fields.MESSAGE, "Hello"), alice).awaitResult(5000);
		assertTrue(String.valueOf(TestAdapter.CAPTURED_LLM_INPUT.get(Strings.create("tree-preview-agent")))
			.contains(covia.adapter.agent.ContextAssembler.REPLY_NOTICE), "as the live call is told");
	}

	/** agent:context simulates one call: the inbox, a task, or nothing at all. */
	@Test
	public void testContextSimulatesASpecificCall() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "sim-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "You simulate.",
					"acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// An inbox message renders as the current input, right before the tail.
		AMap<AString, ACell> withMessage = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "sim-agent", Fields.MESSAGE, "What is 2+2?"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		AVector<ACell> messages = RT.ensureVector(withMessage.get(Fields.MESSAGES));
		assertEquals("user", RT.getIn(messages.get(messages.count() - 2), "role").toString());
		assertEquals("What is 2+2?", RT.getIn(messages.get(messages.count() - 2), "content").toString());
		assertTrue(RT.getIn(messages.get(0), "content").toString().startsWith("You simulate."));
		assertNotNull(RT.getIn(withMessage, "budget", "used"));
		assertEquals(CVMLong.create(1), RT.getIn(withMessage, "marks", "head"));
		assertEquals(Strings.create("bracket"), withMessage.get(Strings.intern("labels")));
		assertNotNull(withMessage.get(Strings.intern("cacheMarks")), "the input is a cache breakpoint");
		assertTrue(RT.getIn(messages.get(messages.count() - 1), "content").toString()
			.contains(covia.adapter.agent.ContextAssembler.NO_TASK_NOTICE));
		assertTrue(RT.getIn(messages.get(messages.count() - 1), "content").toString()
			.contains(covia.adapter.agent.ContextAssembler.REPLY_NOTICE), "inspection includes the live reply notice");

		// A task renders exactly as the tool loop renders it, task tools offered.
		AMap<AString, ACell> withTask = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "sim-agent", "task", "Summarise w/report"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		AVector<ACell> taskMessages = RT.ensureVector(withTask.get(Fields.MESSAGES));
		String last = RT.getIn(taskMessages.get(taskMessages.count() - 1), "content").toString();
		assertTrue(last.startsWith("[Tasks assigned to you]") && last.contains("Summarise w/report"), last);
		// Before it, the request turn a live cycle's start writes for the task.
		boolean requested = false;
		for (long i = 0; i < taskMessages.count() - 1; i++) {
			ACell m = taskMessages.get(i);
			requested |= "user".equals(String.valueOf(RT.getIn(m, "role")))
				&& String.valueOf(RT.getIn(m, "content")).contains("Summarise w/report");
		}
		assertTrue(requested, "the task's request turn: " + taskMessages);
		java.util.Set<String> toolNames = new java.util.HashSet<>();
		AVector<ACell> tools = RT.ensureVector(withTask.get(Fields.TOOLS));
		for (long i = 0; i < tools.count(); i++) toolNames.add(RT.getIn(tools.get(i), "name").toString());
		assertTrue(toolNames.contains("complete_task") && toolNames.contains("fail_task"), toolNames.toString());

		// Nothing to act on: the empty-state signal a wake-up would see.
		AMap<AString, ACell> wakeUp = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "sim-agent"), RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertTrue(wakeUp.toString().contains("[No input]"), wakeUp.toString());
	}

	@Test
	public void testUncachedModelsRenderEphemerallyOnBothRuntimes() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		for (String runtime : new String[] {"llmagent", "goaltree"}) {
			String agentId = "uncached-" + runtime;
			String promptPath = "w/context/" + agentId;
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, promptPath, Fields.VALUE, "FIRST_IDENTITY"), alice)
				.awaitResult(5000);
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/" + runtime + "/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", Maps.of("ref", promptPath),
					"modelProfile", Maps.of("options",
						Maps.of("cachePrefix", CVMBool.FALSE)))), alice)
				.awaitResult(5000);

			AMap<AString, ACell> inspected = RT.ensureMap(engine.jobs().invokeOperation(
				"v/ops/agent/context", Maps.of(Fields.AGENT_ID, agentId,
					Fields.MESSAGE, "inspect"), alice).awaitResult(5000));
			assertNull(inspected.get(Strings.intern("cacheMarks")), runtime);
			assertTrue(inspected.get(Fields.MESSAGES).toString().contains("FIRST_IDENTITY"),
				runtime + ": " + inspected);

			ACell first = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.MESSAGE, "first"), alice)
				.awaitResult(5000);
			Blob sidHex = Ids.stored(RT.getIn(first, Fields.SESSION_ID));
			Blob sid = sidHex;
			Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
			assertNull(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO,
				"renderedContext"), runtime + " persisted an unused cache projection");

			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, promptPath, Fields.VALUE, "SECOND_IDENTITY"), alice)
				.awaitResult(5000);
			AMap<AString, ACell> refreshed = RT.ensureMap(engine.jobs().invokeOperation(
				"v/ops/agent/context", Maps.of(Fields.AGENT_ID, agentId,
					Fields.SESSION_ID, sidHex, Fields.MESSAGE, "inspect again"), alice)
				.awaitResult(5000));
			assertTrue(refreshed.get(Fields.MESSAGES).toString().contains("SECOND_IDENTITY"),
				runtime + " reused stale ambient rendering: " + refreshed);
			assertNull(refreshed.get(Strings.intern("cacheMarks")), runtime);

			engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, sidHex,
					Fields.MESSAGE, "second"), alice).awaitResult(5000);
			assertNull(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO,
				"renderedContext"), runtime + " materialised on the second cycle");
		}
	}

	@Test
	public void testDisablingCachingRemovesExistingProjectionOnBothRuntimes() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		for (String runtime : new String[] {"llmagent", "goaltree"}) {
			String agentId = "disable-cache-" + runtime;
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/" + runtime + "/chat",
					"llmOperation", "v/test/ops/llm")), alice).awaitResult(5000);
			ACell first = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.MESSAGE, "cached"), alice)
				.awaitResult(5000);
			Blob sidHex = Ids.stored(RT.getIn(first, Fields.SESSION_ID));
			Blob sid = sidHex;
			Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
			assertNotNull(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO,
				"renderedContext"), runtime + " did not use the default cached policy");

			engine.jobs().invokeOperation("v/ops/agent/update",
				Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(
					"modelProfile", Maps.of("options",
						Maps.of("cachePrefix", CVMBool.FALSE)))), alice).awaitResult(5000);
			engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, sidHex,
					Fields.MESSAGE, "uncached"), alice).awaitResult(5000);
			assertNull(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO,
				"renderedContext"), runtime + " retained a disabled cache projection");
		}
	}

	/** Configurable harness tools are opt-in on every runtime
	 *  (HarnessTools.offered). The task tools come with acceptTasks; skills
	 *  imply skill_load/context_unload; other controls are named. */
	@Test
	public void testHarnessToolsAreOptInOnLlmagent() {
		java.util.function.Function<AMap<AString, ACell>, java.util.Set<String>> toolsOf = config -> {
			String id = "optin-" + config.getHash().toHexString().substring(0, 16);
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, config.assoc(Fields.OPERATION, Strings.create("v/ops/llmagent/chat"))
					.assoc(Strings.create("llmOperation"), Strings.create("v/test/ops/llm"))),
				RequestContext.of(ALICE_DID)).awaitResult(5000);
			AMap<AString, ACell> context = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
				Maps.of(Fields.AGENT_ID, id), RequestContext.of(ALICE_DID)).awaitResult(5000));
			java.util.Set<String> names = new java.util.HashSet<>();
			AVector<ACell> tools = RT.ensureVector(context.get(Fields.TOOLS));
			for (long i = 0; tools != null && i < tools.count(); i++) names.add(RT.getIn(tools.get(i), "name").toString());
			return names;
		};
		assertEquals(java.util.Set.of(), toolsOf.apply(Maps.of("systemPrompt", "bare")),
			"an agent that declares nothing and takes no tasks has no tools");
		assertEquals(java.util.Set.of("complete_task", "fail_task", "park_task"),
			toolsOf.apply(Maps.of("systemPrompt", "bare", "acceptTasks", CVMBool.TRUE)),
			"the task tools are the only tools of an agent that takes tasks and declares nothing");
		java.util.Set<String> skilled = toolsOf.apply(Maps.of("skillsets", Vectors.of(Strings.create("w/skills"))));
		assertTrue(skilled.contains("skill_load"), skilled.toString());
		assertTrue(skilled.contains("context_unload"), "stable declared manifest: " + skilled);
		assertFalse(skilled.contains("context_load"), "not implied: " + skilled);
		java.util.Set<String> listed = toolsOf.apply(Maps.of(Fields.TOOLS,
			Vectors.of(Strings.create("context_load"), Strings.create("more_tools"), Strings.create("subgoal"))));
		assertTrue(listed.contains("context_load") && listed.contains("more_tools"), listed.toString());
		assertFalse(listed.contains("subgoal"), "a goal-tree frame tool is not this runtime's: " + listed);
	}

	/** toolCalling: false — declared by the provider, the model, or the agent's own
	 *  config.modelProfile — is honoured by the assembler: no tool is presented,
	 *  no capability notice, no skills index; agent:create says so. */
	@Test
	public void testToolCallingOffPresentsNoTools() {
		AMap<AString, ACell> config = Maps.of(
			Fields.OPERATION, "v/ops/llmagent/chat",
			"llmOperation", "v/test/ops/llm",
			"caps", Vectors.of(Maps.of("with", "v/ops/covia", "can", "invoke")),
			"skillsets", Vectors.of(Strings.create("w/skills")),
			Fields.TOOLS, Vectors.of(Strings.create("v/ops/covia/read"), Strings.create("more_tools")),
			"modelProfile", Maps.of("options", Maps.of("toolCalling", CVMBool.FALSE)));
		ACell created = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-tool-calling", Fields.CONFIG, config),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertTrue(RT.getIn(created, Fields.WARNINGS).toString().contains("tool calling is off"),
			"create advises: " + RT.getIn(created, Fields.WARNINGS));

		AMap<AString, ACell> context = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "no-tool-calling", Fields.MESSAGE, "hi"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		AVector<ACell> presented = RT.ensureVector(context.get(Fields.TOOLS));
		assertTrue(presented == null || presented.isEmpty(), "no tool presented: " + presented);
		assertEquals(CVMBool.FALSE, context.get(Strings.intern("toolCalling")));
		String rendered = context.get(Fields.MESSAGES).toString();
		assertFalse(rendered.contains("[Skills]"), "no index the model could not load from");
		assertFalse(rendered.contains("Capabilities"), "no capability notice without tools");

		// The same configuration without the override: tools, index and notice all return.
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tool-calling-on", Fields.CONFIG, config.dissoc(Strings.intern("modelProfile"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AMap<AString, ACell> on = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "tool-calling-on", Fields.MESSAGE, "hi"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertFalse(RT.ensureVector(on.get(Fields.TOOLS)).isEmpty());
		assertNull(on.get(Strings.intern("toolCalling")), "absent means the norm");
	}

	/** Tool-only loads persist and reconstruct dispatch across both runtimes. */
	@Test
	public void testMoreToolsPersistAcrossRuntimes() {
		for (String runtime : new String[] {"llmagent", "goaltree"}) {
			String agentId = "more-tools-" + runtime;
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, agentId,
					Fields.CONFIG, Maps.of(
						Fields.OPERATION, "v/ops/" + runtime + "/chat",
						"llmOperation", "v/test/ops/moretoolsllm",
						Fields.TOOLS, Vectors.of(Strings.create("more_tools")),
						"caps", Vectors.of(
							(ACell) Capability.create(Strings.create("v/test/ops/echo"), Abilities.TOOL_LOAD),
							(ACell) Capability.create(Strings.create("v/test/ops"), Strings.create("invoke"))))),
				RequestContext.of(ALICE_DID)).awaitResult(5000);
			ACell chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, agentId, Fields.MESSAGE, "extend yourself"),
				RequestContext.of(ALICE_DID)).awaitResult(15000);
			String response = RT.getIn(chat, Fields.RESPONSE).toString();
			assertTrue(response.startsWith("MORE_TOOLS_RESULT:"), runtime + ": " + response);

			// The record shows a stable palette and an appended tool-addition event.
			Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
			AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);
			AVector<ACell> inferences = RT.ensureVector(
				RT.getIn(agent.getTimeline().get(0), Fields.INFERENCES));
			assertEquals(3, inferences.count(), runtime + ": " + inferences);
			assertNull(RT.getIn(inferences.get(1), Fields.TOOLS),
				runtime + " emitted a per-inference tools delta");
			assertNull(RT.getIn(inferences.get(0), Fields.CALLS, CVMLong.ZERO, Fields.OPERATION),
				runtime + " named an operation for a tool of the harness");
			assertEquals(Strings.create("v/test/ops/echo"),
				RT.getIn(inferences.get(1), Fields.CALLS, CVMLong.ZERO, Fields.OPERATION),
				runtime + " does not record what the added tool ran: " + inferences.get(1));
			ACell session = agent.getSessions().entrySet().iterator().next().getValue();
			assertTrue(GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(session, Fields.FRAMES, CVMLong.ZERO))).toString().contains("toolAddition"),
				runtime + " did not persist appended tool state");
			AMap<AString, ACell> loads = RT.ensureMap(RT.getIn(session, Fields.LOADS));
			if (loads == null) loads = RT.ensureMap(
				RT.getIn(session, Fields.FRAMES, CVMLong.ZERO, Fields.LOADS));
			assertNotNull(loads, runtime + " did not persist the acquired load");
			ACell toolLoad = loads.entrySet().stream()
				.map(java.util.Map.Entry::getValue)
				.filter(v -> "tools".equals(String.valueOf(RT.getIn(v, "kind"))))
				.findFirst().orElse(null);
			assertNotNull(toolLoad, runtime + " has no tool-only load: " + session);
			assertNotNull(RT.getIn(toolLoad, "toolBindings", CVMLong.ZERO, Fields.DEFINITION),
				runtime + " did not persist the exact tool binding");

			// agent:step is read-only but starts from the durable session. A fresh
			// runtime tool context must reconstruct the operation route.
			ACell assistant = Maps.of("toolCalls", Vectors.of((ACell) Maps.of(
				"id", "call_resumed_echo", "name", "invoke_tool",
				"arguments", Maps.of("name", "test_echo", "input", Maps.of("again", true)))));
			AMap<AString, ACell> resumed = RT.ensureMap(engine.jobs().invokeOperation(
				"v/ops/agent/step", Maps.of(
					Fields.AGENT_ID, agentId,
					Fields.SESSION_ID, RT.getIn(chat, Fields.SESSION_ID),
					"assistant", assistant), RequestContext.of(ALICE_DID)).awaitResult(5000));
			ACell resumedCall = RT.ensureVector(resumed.get(Fields.CALLS)).get(0);
			assertEquals(CVMBool.TRUE, RT.getIn(resumedCall, Fields.RESULT, "again"),
				runtime + ": " + resumed);
		}
	}

	/** agent:step runs one harness iteration on a supplied reply: tools dispatched as live, the agent untouched. */
	@Test
	public void testStepRunsOneHarnessIteration() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "step-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "You step.",
					"caps", "unrestricted",
					Fields.TOOLS, Vectors.of(Strings.create("v/test/ops/echo")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// A tool call: dispatched through the agent's routes, its result
		// rendered, the next prompt carrying this iteration in the tool-loop band.
		AMap<AString, ACell> stepped = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/step",
			Maps.of(Fields.AGENT_ID, "step-agent", Fields.MESSAGE, "Echo this",
				"assistant", Maps.of("content", "Echoing.", "toolCalls", Vectors.of(
					Maps.of("name", "test_echo", "arguments", Maps.of("x", 1L))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals(CVMBool.FALSE, stepped.get(Strings.intern("done")));
		AVector<ACell> calls = RT.ensureVector(stepped.get(Strings.intern("calls")));
		assertEquals(1, calls.count());
		assertEquals("test_echo", RT.getIn(calls.get(0), "name").toString());
		assertEquals(CVMLong.create(1), RT.getIn(calls.get(0), "result", "x"));
		assertEquals(CVMLong.create(1), RT.getIn(calls.get(0), "arguments", "x"));
		assertNotNull(RT.getIn(calls.get(0), "ms"));
		assertNull(RT.getIn(calls.get(0), "isError"));
		AVector<ACell> turns = RT.ensureVector(stepped.get(Fields.TURNS));
		assertEquals(2, turns.count());
		assertEquals("tool", RT.getIn(turns.get(1), "role").toString());
		AMap<AString, ACell> next = RT.ensureMap(stepped.get(Strings.intern("next")));
		AVector<ACell> messages = RT.ensureVector(next.get(Fields.MESSAGES));
		long conv = RT.ensureLong(RT.getIn(next, "marks", "conversation")).longValue();
		assertEquals("assistant", RT.getIn(messages.get(conv), "role").toString());
		assertEquals("tool", RT.getIn(messages.get(conv + 1), "role").toString());
		assertEquals(CVMLong.create(conv + 2), RT.getIn(next, "marks", "toolLoop"));

		// A text reply ends the cycle: the response, no next prompt.
		AMap<AString, ACell> text = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/step",
			Maps.of(Fields.AGENT_ID, "step-agent", Fields.MESSAGE, "hi", "assistant", "Four."),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals(CVMBool.TRUE, text.get(Strings.intern("done")));
		assertEquals(Strings.create("Four."), text.get(Fields.RESPONSE));
		assertNull(text.get(Strings.intern("next")));

		// complete_task on a task: validated and reported as the terminal
		// outcome, the task gone from the next prompt — no task job touched.
		AMap<AString, ACell> completed = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/step",
			Maps.of(Fields.AGENT_ID, "step-agent", "task", "Add 2 and 2",
				"assistant", Maps.of("toolCalls", Vectors.of(
					Maps.of("name", "complete_task", "arguments", Maps.of("result", "4"))))),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals("complete", RT.getIn(completed, "terminal", "status").toString());
		assertEquals(Strings.create("4"), RT.getIn(completed, "terminal", "value"));
		assertTrue(RT.getIn(completed, "next").toString().contains(ContextAssembler.NO_TASK_NOTICE));

		// Text spelling a control tool is honoured exactly as the loop honours it (#215).
		AMap<AString, ACell> textual = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/step",
			Maps.of(Fields.AGENT_ID, "step-agent", "task", "Add 2 and 2",
				"assistant", "complete_task {\"result\": \"4\"}"),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals("complete", RT.getIn(textual, "terminal", "status").toString());

		// An unknown tool fails as live: an Error result, recorded as a tool failure.
		AMap<AString, ACell> unknown = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/step",
			Maps.of(Fields.AGENT_ID, "step-agent", Fields.MESSAGE, "hi",
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of("name", "no_such_tool")))),
			RequestContext.of(ALICE_DID)).awaitResult(5000));
		assertEquals(CVMBool.TRUE,
			RT.getIn(RT.ensureVector(unknown.get(Strings.intern("calls"))).get(0), "isError"));

		// The agent itself is untouched: no cycle ran.
		AMap<AString, ACell> info = RT.ensureMap(engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "step-agent"), RequestContext.of(ALICE_DID)).awaitResult(5000));
		ACell timeline = RT.getIn(info, "timelineLength");
		assertTrue(timeline == null || CVMLong.create(0).equals(timeline), "no cycle ran: " + timeline);
	}

	/** A deleted agent is not there to step or inspect: no tool call runs under its authority. */
	@Test
	public void testStepAndContextRefuseADeletedAgent() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString address = RT.ensureString(RT.getIn(engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "stepped-after-delete",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "You step.",
					"caps", "unrestricted",
					Fields.TOOLS, Vectors.of(Strings.create("v/ops/covia/write")))),
			alice).awaitResult(5000), Fields.ADDRESS));
		java.util.function.Function<String, AMap<AString, ACell>> stepWriting = path -> Maps.of(
			Fields.AGENT_ID, address, Fields.MESSAGE, "Write",
			"assistant", Maps.of("toolCalls", Vectors.of(Maps.of("name", "covia_write",
				"arguments", Maps.of(Fields.PATH, path, Fields.VALUE, 1L)))));
		java.util.function.Function<String, ACell> aliceReads = path -> RT.getIn(engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path), alice).awaitResult(5000), Fields.VALUE);

		// While the agent lives, a step runs its tool call as the agent.
		engine.jobs().invokeOperation("v/ops/agent/step", stepWriting.apply("w/before"), alice).awaitResult(5000);
		assertEquals(CVMLong.create(1), aliceReads.apply("w/before"));

		engine.jobs().invokeOperation("v/ops/agent/delete", Maps.of(Fields.AGENT_ID, "stepped-after-delete"), alice)
			.awaitResult(5000);
		Job step = engine.jobs().invokeOperation("v/ops/agent/step", stepWriting.apply("w/after"), alice);
		assertThrows(covia.exception.JobFailedException.class, () -> step.awaitResult(5000));
		assertEquals(AgentAdapter.AGENT_NOT_FOUND.formatted(address), step.getErrorMessage());
		assertNull(aliceReads.apply("w/after"));
		Job context = engine.jobs().invokeOperation("v/ops/agent/context", Maps.of(Fields.AGENT_ID, address), alice);
		assertThrows(covia.exception.JobFailedException.class, () -> context.awaitResult(5000));
		assertEquals(AgentAdapter.AGENT_NOT_FOUND.formatted(address), context.getErrorMessage());
	}

	/** The timeline entry records every inference of a cycle (#392): the
	 *  standing context once, each call's reply and tool batch, nothing twice. */
	@Test
	public void testTimelineEntryRecordsEveryInference() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "record-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/toolllm",
					"systemPrompt", "You record.",
					"caps", "unrestricted")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		ACell chat = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "record-agent", Fields.MESSAGE, "use your tool"),
			RequestContext.of(ALICE_DID)).awaitResult(10000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("record-agent");
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);
		AMap<AString, ACell> entry = RT.ensureMap(agent.getTimeline().get(0));

		// The cycle's standing context: the head, once, on the entry — not per inference.
		AVector<ACell> context = RT.ensureVector(entry.get(Fields.CONTEXT));
		assertEquals("system", RT.getIn(context.get(0), "role").toString());
		assertTrue(RT.getIn(context.get(0), "content").toString().startsWith("You record."));
		assertNotNull(entry.get(Fields.TOOLS), "tools offered to the first inference");
		assertEquals(Blob.parse(RT.getIn(chat, Fields.SESSION_ID)), entry.get(Fields.SESSION_ID));

		// toolllm: one inference that calls echo, one that answers.
		AVector<ACell> inferences = RT.ensureVector(entry.get(Fields.INFERENCES));
		assertEquals(2, inferences.count(), "one record per model call: " + inferences);
		AMap<AString, ACell> first = RT.ensureMap(inferences.get(0));
		assertEquals(Strings.create("v/test/ops/toolllm"), first.get(Fields.OP));
		assertNotNull(first.get(Fields.MS));
		assertNull(first.get(Fields.SENT), "runtime guidance is already recorded in the conversation");
		assertNotNull(RT.getIn(first, Fields.REPLY, "toolCalls"), "the reply verbatim");
		AVector<ACell> calls = RT.ensureVector(first.get(Fields.CALLS));
		assertEquals(1, calls.count());
		assertEquals("v/test/ops/echo", RT.getIn(calls.get(0), "name").toString());
		assertNotNull(RT.getIn(calls.get(0), Fields.MS));
		assertNotNull(RT.getIn(calls.get(0), Fields.RESULT, "echo"), "the result verbatim");
		AMap<AString, ACell> second = RT.ensureMap(inferences.get(1));
		assertNull(second.get(Fields.SENT), "nothing new was sent: the reply and result are recorded above");
		assertNull(second.get(Fields.TOOLS), "same tools as before");
		assertTrue(RT.getIn(second, Fields.REPLY, "content").toString().startsWith("Tool returned:"));

		// Derivable data is not stored: no cycle tokens, no toolFailures on the entry.
		assertNull(entry.get(Fields.TOKENS));
		assertNull(entry.get(Strings.intern("toolFailures")));

		// The final assistant turn carries its own inference's usage, not the cycle total.
		AMap<AString, ACell> session = agent.session(
			(Blob) RT.getIn(chat, Fields.SESSION_ID)).getRecord();
		AVector<ACell> frames = RT.ensureVector(RT.getIn(session, Fields.FRAMES));
		AVector<ACell> conversation = covia.adapter.agent.GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		ACell last = conversation.get(conversation.count() - 1);
		assertEquals("assistant", RT.getIn(last, "role").toString());
		assertEquals(RT.getIn(second, Fields.REPLY, Fields.TOKENS), RT.getIn(last, Fields.TOKENS));
	}

	/** A cycle whose transition throws still writes its entry, with the error
	 *  and the inferences that ran before it (#392). */
	@Test
	public void testFailedCycleKeepsItsInferences() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "failing-record-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/error")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "failing-record-agent", Fields.MESSAGE, "hello"),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> chat.awaitResult(10000));
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("failing-record-agent");
		AgentWatch.awaitTimeline(engine, ALICE_DID, agent, 1);
		AMap<AString, ACell> entry = RT.ensureMap(agent.getTimeline().get(0));
		assertTrue(entry.get(Fields.RESULT).toString().contains(AgentAdapter.TRANSITION_FAILED),
			entry.get(Fields.RESULT).toString());
		AVector<ACell> inferences = RT.ensureVector(entry.get(Fields.INFERENCES));
		assertEquals(1, inferences.count(), "the call that failed is recorded: " + entry);
		assertNotNull(RT.getIn(inferences.get(0), Fields.ERROR));
		assertNull(RT.getIn(inferences.get(0), Fields.REPLY));
		assertFalse(RT.ensureVector(entry.get(Fields.CONTEXT)).isEmpty(), "the context it was sent");
	}

	@Test
	public void testContextInspectionUsesAgentPrivateNamespace() {
		AString agentId = Strings.create("private-context-inspection");
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					Fields.LOADS, Maps.of("n/inspection-note", Maps.of("budget", 500L)))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		RequestContext agentCtx = RequestContext.of(ALICE_DID).withAgentId(agentId);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "n/inspection-note", Fields.VALUE, "PRIVATE_LOAD_VISIBLE"),
			agentCtx).awaitResult(5000);

		String rendered = engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, agentId), RequestContext.of(ALICE_DID))
			.awaitResult(5000).toString();
		assertTrue(rendered.contains("PRIVATE_LOAD_VISIBLE"), rendered);
	}

	@Test
	public void testCreateHarnessToolsNotFlagged() {
		// Bare harness names (subgoal, complete, …) aren't operation paths — they
		// must not be reported as unresolvable.
		ACell input = Maps.of(
			Fields.AGENT_ID, "harness-tools",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/goaltree/chat",
				"llmOperation", "v/ops/langchain/openai",
				"tools", Vectors.of(
					Strings.create("subgoal"),
					Strings.create("complete"),
					Strings.create("v/ops/covia/read"))));
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNull(RT.getIn(result, Fields.WARNINGS), "harness tools + resolvable op → no advisory");
	}

	@Test
	public void testCreateAgentWithConfigFromWorkspacePath() {
		// Store a template map in the caller's workspace
		AMap<AString, ACell> template = Maps.of(
			Strings.create("systemPrompt"), Strings.create("You read data."),
			Strings.create("model"), Strings.create("gpt-4"));

		engine.jobs().invokeOperation(
			"v/ops/covia/write",
			Maps.of(
				Fields.PATH, Strings.create("w/templates/reader"),
				Fields.VALUE, template),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Create an agent from a workspace-path reference
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "reader-from-template",
				Fields.CONFIG, Strings.create("w/templates/reader")),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("reader-from-template"), RT.getIn(result, Fields.AGENT_ID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("reader-from-template");
		assertNotNull(agent);
		AMap<AString, ACell> storedConfig = agent.getConfig();
		assertNotNull(storedConfig);
		assertEquals(Strings.create("You read data."),
			storedConfig.get(Strings.create("systemPrompt")));
		assertEquals(Strings.create("gpt-4"),
			storedConfig.get(Strings.create("model")));
	}

	@Test
	public void testCreateAgentFromStandardTemplateReader() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "reader-bot",
				Fields.CONFIG, Strings.create("v/agents/templates/reader")),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("reader-bot"), RT.getIn(result, Fields.AGENT_ID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("reader-bot");
		assertNotNull(agent);
		AMap<AString, ACell> config = agent.getConfig();
		assertNotNull(config);
		// Template supplies a systemPrompt and a tools vector
		assertNotNull(config.get(Strings.create("systemPrompt")));
		assertNotNull(config.get(Strings.create("tools")));
		// Reader template has defaultTools=false
		assertEquals(CVMBool.FALSE, config.get(Strings.create("defaultTools")));
	}

	@Test
	public void testCreateAgentFromStandardTemplateWorker() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "data-worker",
				Fields.CONFIG, Strings.create("v/agents/templates/worker")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("data-worker");
		assertNotNull(agent);
		AMap<AString, ACell> config = agent.getConfig();
		// Worker template includes covia:write in tools
		AVector<ACell> tools = RT.ensureVector(config.get(Strings.create("tools")));
		assertNotNull(tools);
		boolean hasWrite = false;
		for (long i = 0; i < tools.count(); i++) {
			if (Strings.create("v/ops/covia/write").equals(tools.get(i))) {
				hasWrite = true;
				break;
			}
		}
		assertTrue(hasWrite, "worker template should include covia:write");
	}

	@Test
	public void testCreateAgentFromOrderedConfigLayers() {
		RequestContext alice = RequestContext.of(ALICE_DID);

		// Flat maps remain valid layers (useful for small workspace selectors).
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/agent-config/providers/anthropic",
			Fields.VALUE, Maps.of(
				"llmOperation", "v/ops/langchain/anthropic",
				"providerOptions", Maps.of(
					"thinking", Maps.of("type", "adaptive", "display", "summarized")))),
			alice).awaitResult(5000);

		// Canonical functional asset shape: metadata + agent.config facet.
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/agent-config/prompts/invoice-review",
			Fields.VALUE, Maps.of(
				"name", "Invoice Review Prompt",
				"description", "Reusable invoice review behaviour",
				"agent", Maps.of("config", Maps.of(
					"systemPrompt", "You review invoices using supplied evidence.")))),
			alice).awaitResult(5000);

		AVector<ACell> layers = Vectors.of(
			Strings.create("v/agents/templates/worker"),
			Strings.create("w/agent-config/providers/anthropic"),
			Strings.create("w/agent-config/prompts/invoice-review"),
			Maps.of(
				"model", "claude-test-model",
				"providerOptions", Maps.of(
					"thinking", Maps.of("display", "omitted"))));

		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "layered-agent",
			Fields.CONFIG, layers), alice).awaitResult(5000);

		AMap<AString, ACell> config = engine.getVenueState().users().user(ALICE_DID)
			.agent("layered-agent").getConfig();
		assertEquals(Strings.create("v/ops/langchain/anthropic"),
			config.get(Strings.create("llmOperation")));
		assertEquals(Strings.create("claude-test-model"), config.get(Strings.create("model")));
		assertEquals(Strings.create("You review invoices using supplied evidence."),
			config.get(Strings.create("systemPrompt")));
		assertEquals(Strings.create("adaptive"),
			RT.getIn(config, Strings.create("providerOptions"), Strings.create("thinking"), Strings.create("type")));
		assertEquals(Strings.create("omitted"),
			RT.getIn(config, Strings.create("providerOptions"), Strings.create("thinking"), Strings.create("display")));

		// Later layers did not mention tools, so the worker selector survives.
		AVector<ACell> tools = RT.ensureVector(config.get(Strings.create("tools")));
		assertTrue(tools.contains(Strings.create("v/ops/covia/write")));
	}

	@Test
	public void testLaterConfigVectorReplacesEarlierVector() {
		AVector<ACell> layers = Vectors.of(
			Strings.create("v/agents/templates/reader"),
			Maps.of("caps", Vectors.empty(), "tools", Vectors.of(
				Strings.create("v/ops/covia/list"))));

		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "layer-vector-override",
			Fields.CONFIG, layers), RequestContext.of(ALICE_DID)).awaitResult(5000);

		AMap<AString, ACell> config = engine.getVenueState().users().user(ALICE_DID)
			.agent("layer-vector-override").getConfig();
		assertTrue(RT.ensureVector(config.get(Strings.create("caps"))).isEmpty());
		assertEquals(Vectors.of(Strings.create("v/ops/covia/list")),
			RT.ensureVector(config.get(Strings.create("tools"))));
	}

	@Test
	public void testCreateAgentWithConfigRefFailsIfMissing() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "ghost-template",
				Fields.CONFIG, Strings.create("w/templates/does-not-exist")),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should fail when config reference cannot be resolved");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("w/templates/does-not-exist"),
				job.getErrorMessage());
			assertFalse(job.getErrorMessage().isBlank());
		}
	}

	@Test
	public void testConfigLayerShapeErrorIdentifiesArrayIndex() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "bad-layer-shape",
				Fields.CONFIG, Vectors.of(Maps.of("model", "test"), CVMLong.ONE)),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should reject a non-map, non-reference config layer");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("config[1]"), job.getErrorMessage());
			assertFalse(job.getErrorMessage().isBlank());
		}
	}

	@Test
	public void testMalformedAgentFacetHasActionableError() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "bad-agent-facet",
				Fields.CONFIG, Maps.of(
					"name", "Broken agent asset",
					"agent", "this should be a map")),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should reject a malformed canonical agent facet");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("config.agent"), job.getErrorMessage());
		}
	}

	@Test
	public void testComposedConfigRejectsMalformedToolSelector() {
		AVector<ACell> layers = Vectors.of(
			Strings.create("v/agents/templates/reader"),
			Maps.of("tools", Vectors.of(
				Maps.of("name", "missing-operation"))));
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "bad-tool-selector", Fields.CONFIG, layers),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should reject a tool selector map without operation");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("config.tools[0].operation"),
				job.getErrorMessage());
		}
	}

	@Test
	public void testComposedConfigRejectsMalformedProviderSelector() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "bad-provider-selector",
				Fields.CONFIG, Maps.of("llmOperation", Maps.of("provider", "anthropic"))),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should reject a non-string LLM operation selector");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("config.llmOperation"),
				job.getErrorMessage());
		}
	}

	@Test
	public void testJsonEncodedLayersKeepResolutionErrorInsteadOfReportingInvalidJson() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "json-layer-missing-ref",
				Fields.CONFIG, Strings.create(
					"[{\"model\":\"test\"},\"w/templates/json-missing\"]")),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should fail on the unresolved reference in parsed JSON layers");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains("config[1]")
				&& job.getErrorMessage().contains("w/templates/json-missing"),
				job.getErrorMessage());
			assertFalse(job.getErrorMessage().contains("could not be parsed"), job.getErrorMessage());
		}
	}

	@Test
	public void testCyclicConfigReferencesReportReferenceChain() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/templates/cycle-a",
			Fields.VALUE, Maps.of("agent", Maps.of("config", Vectors.of(
				Strings.create("w/templates/cycle-b"))))), alice).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/templates/cycle-b",
			Fields.VALUE, Maps.of("agent", Maps.of("config", Vectors.of(
				Strings.create("w/templates/cycle-a"))))), alice).awaitResult(5000);

		Job job = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "cyclic-config",
			Fields.CONFIG, Strings.create("w/templates/cycle-a")), alice);
		try {
			job.awaitResult(5000);
			fail("Should reject cyclic config references");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains(
				"w/templates/cycle-a -> w/templates/cycle-b -> w/templates/cycle-a"),
				job.getErrorMessage());
		}
	}

	@Test
	public void testCreateAgentExtractsEmbeddedState() {
		// Template with embedded state field — should be extracted as initial state
		AMap<AString, ACell> template = Maps.of(
			Strings.create("systemPrompt"), Strings.create("You have memory."),
			Agent.KEY_STATE, Maps.of(Strings.create("memory"), Strings.create("pre-loaded")));

		engine.jobs().invokeOperation(
			"v/ops/covia/write",
			Maps.of(
				Fields.PATH, Strings.create("w/templates/stateful"),
				Fields.VALUE, template),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "stateful-agent",
				Fields.CONFIG, Strings.create("w/templates/stateful")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("stateful-agent");
		assertNotNull(agent);

		// systemPrompt lives in config, embedded state is not in config
		AMap<AString, ACell> storedConfig = agent.getConfig();
		assertEquals(Strings.create("You have memory."),
			storedConfig.get(Strings.create("systemPrompt")));
		assertNull(storedConfig.get(Agent.KEY_STATE),
			"state field should be extracted out of config");

		// Embedded state is used as initial state
		ACell state = agent.getState();
		assertNotNull(state);
		assertEquals(Strings.create("pre-loaded"), RT.getIn(state, Strings.create("memory")));
	}

	@Test
	public void testCreateMissingAgentId() {
		ACell input = Maps.of("foo", "bar");
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should have thrown due to missing agentId");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
		}
	}

	@Test
	public void testCreateRejectsExistingAgent() {
		ACell input = Maps.of(Fields.AGENT_ID, "exclusive-agent");

		Job job1 = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		job1.awaitResult(5000);

		Job job2 = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, RequestContext.of(ALICE_DID));
		try {
			job2.awaitResult(5000);
			fail("agent:create must fail when the name is already occupied");
		} catch (covia.exception.JobFailedException expected) {
			assertFalse(job2.getErrorMessage().isBlank());
		}
	}

	@Test
	public void testCreateRejectsRemovedOverwriteParameter() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "legacy-overwrite",
				Fields.OVERWRITE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("removed overwrite parameter must fail loudly");
		} catch (covia.exception.JobFailedException expected) {
			assertFalse(job.getErrorMessage().isBlank());
		}
		assertNull(engine.getVenueState().users().user(ALICE_DID).agent("legacy-overwrite"));
	}

	// ========== agent:fork ==========

	@Test
	public void testForkAgentBasic() {
		// Create source agent with config and some state
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "source-agent",
				Fields.CONFIG, Maps.of(
					Strings.create("systemPrompt"), Strings.create("You are source."),
					Strings.create("model"), Strings.create("gpt-4")),
				Agent.KEY_STATE, Maps.of(Strings.create("memory"), Strings.create("original"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Fork it
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("source-agent"),
				Fields.AGENT_ID, "fork-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("fork-agent"), RT.getIn(result, Fields.AGENT_ID));
		assertNull(RT.getIn(result, Fields.CREATED));
		assertEquals(Strings.create("source-agent"), RT.getIn(result, Strings.create("forkedFrom")));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		// Fork should have the same config and state as source
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent fork = user.agent("fork-agent");
		assertNotNull(fork);
		AMap<AString, ACell> forkConfig = fork.getConfig();
		assertEquals(Strings.create("You are source."),
			forkConfig.get(Strings.create("systemPrompt")));
		assertEquals(Strings.create("gpt-4"),
			forkConfig.get(Strings.create("model")));
		assertEquals(Strings.create("original"),
			RT.getIn(fork.getState(), Strings.create("memory")));
	}

	@Test
	public void testANewAgentsIdMustSuitItsDID() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "Id.source_1-a"), alice).awaitResult(5000);
		for (String id : List.of("my worker", "a\"b", "50%", "a<b", "a|b", "a\nb", "a?b", "a#b", "a%41", "na\u00efve")) {
			Job create = engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id), alice);
			assertTrue(assertThrows(JobFailedException.class, () -> create.awaitResult(5000))
				.getMessage().contains(AgentAdapter.BAD_NEW_ID), id);
			Job fork = engine.jobs().invokeOperation("v/ops/agent/fork",
				Maps.of("sourceId", "Id.source_1-a", Fields.AGENT_ID, id), alice);
			assertTrue(assertThrows(JobFailedException.class, () -> fork.awaitResult(5000))
				.getMessage().contains(AgentAdapter.BAD_NEW_ID), id);
		}

		// One made before the rule is still found, updated, forked to a valid id and deleted
		User user = engine.getVenueState().users().user(ALICE_DID);
		assertNotNull(user.agents().create(Strings.create("my worker"),
			Maps.of(Fields.OPERATION, "v/test/ops/echo"), null, null, null));
		assertEquals(Strings.create("my worker"), RT.getIn(engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "my worker"), alice).awaitResult(5000), Fields.AGENT_ID));
		engine.jobs().invokeOperation("v/ops/agent/trigger", Maps.of(Fields.AGENT_ID, "my worker"), alice).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/agent/fork",
			Maps.of("sourceId", "my worker", Fields.AGENT_ID, "my-worker"), alice).awaitResult(5000);
		assertNotNull(engine.getAgent(ALICE_DID, Strings.create("my-worker")));
		engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "my worker", "remove", CVMBool.TRUE), alice).awaitResult(5000);
		assertNull(engine.getAgent(ALICE_DID, Strings.create("my worker")));
	}

	@Test
	public void testForkAgentWithConfigOverride() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "base",
				Fields.CONFIG, Maps.of(
					Strings.create("systemPrompt"), Strings.create("Original prompt"),
					Strings.create("model"), Strings.create("gpt-4"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Fork with config override — systemPrompt changes, model stays
		engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("base"),
				Fields.AGENT_ID, "variant",
				Fields.CONFIG, Maps.of(
					Strings.create("systemPrompt"), Strings.create("Override prompt"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent variant = user.agent("variant");
		AMap<AString, ACell> vc = variant.getConfig();
		assertEquals(Strings.create("Override prompt"),
			vc.get(Strings.create("systemPrompt")));
		assertEquals(Strings.create("gpt-4"), vc.get(Strings.create("model")),
			"Non-overridden fields should come from source");
	}

	@Test
	public void testForkAgentFreshCollections() {
		// Create source with messages and tasks
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "busy-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Suspend the source before delivering the message. agent:message
		// auto-wakes the agent (handleMessage -> wakeAgent); a running loop
		// would drain session.pending before the assertion below, which made
		// this test race under parallel load. A suspended agent still queues
		// the message (appendSessionPending runs before wakeAgent) but its loop
		// won't consume it — so the source's pending is deterministically present.
		engine.jobs().invokeOperation(
			"v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, "busy-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver a message to source
		engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(
				Fields.AGENT_ID, "busy-agent",
				Fields.MESSAGE, Maps.of("content", "hello")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Fork
		engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("busy-agent"),
				Fields.AGENT_ID, "busy-fork"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent fork = user.agent("busy-fork");
		assertFalse(fork.sessions().hasPending(), "Fork should have no pending messages");
		assertEquals(0, fork.getTasks().count(), "Fork should have no tasks");

		// Source still has its messages
		Agent source = user.agent("busy-agent");
		assertTrue(source.sessions().hasPending(), "Source session pending is not touched");
	}

	@Test
	public void testForkAgentIncludeTimeline() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "timeline-source"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Fork WITHOUT timeline
		engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("timeline-source"),
				Fields.AGENT_ID, "no-timeline-fork"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Fork WITH timeline
		engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("timeline-source"),
				Fields.AGENT_ID, "with-timeline-fork",
				Strings.create("includeTimeline"), CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		// Both forks exist
		assertNotNull(user.agent("no-timeline-fork"));
		assertNotNull(user.agent("with-timeline-fork"));
		// Both have empty timelines (source had none), and status SLEEPING
		assertEquals(Agent.SLEEPING, user.agent("no-timeline-fork").getStatus());
		assertEquals(Agent.SLEEPING, user.agent("with-timeline-fork").getStatus());
	}

	@Test
	public void testForkMissingSource() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("ghost"),
				Fields.AGENT_ID, "fork"),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("Should fail when source doesn't exist");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
		}
	}

	@Test
	public void testForkTargetAlreadyExists() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "a1"), RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "a2"), RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(
				Strings.create("sourceId"), Strings.create("a1"),
				Fields.AGENT_ID, "a2"),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("Should fail when target already exists");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
		}
	}

	@Test
	public void testForkRejectsRemovedOverwriteParameter() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "fork-source"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/fork",
			Maps.of(Strings.create("sourceId"), "fork-source",
				Fields.AGENT_ID, "fork-target",
				Fields.OVERWRITE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("removed overwrite parameter must fail loudly");
		} catch (covia.exception.JobFailedException expected) {
			assertFalse(job.getErrorMessage().isBlank());
		}
	}

	// ========== agent:message ==========

	@Test
	public void testMessageAgent() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "msg-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell msgInput = Maps.of(
			Fields.AGENT_ID, "msg-agent",
			Fields.MESSAGE, Maps.of("content", "hello")
		);
		Job msgJob = engine.jobs().invokeOperation(
			"v/ops/agent/message", msgInput, RequestContext.of(ALICE_DID));
		ACell result = msgJob.awaitResult(5000);

		// agent:message reports delivery through its result envelope — that is
		// the contract a caller relies on, and the op appends the message to the
		// agent's session before completing. Whether the agent's run loop has
		// since consumed the message is timing-dependent and not part of the
		// delivery contract, so we verify the API result rather than internal state.
		assertNotNull(result);
		assertEquals(Status.COMPLETE, msgJob.getStatus());
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.DELIVERED));
	}

	@Test
	public void testMessageNonExistentAgent() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "other-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell msgInput = Maps.of(
			Fields.AGENT_ID, "ghost-agent",
			Fields.MESSAGE, Maps.of("content", "hello")
		);
		Job msgJob = engine.jobs().invokeOperation(
			"v/ops/agent/message", msgInput, RequestContext.of(ALICE_DID));

		try {
			msgJob.awaitResult(5000);
			fail("Should have thrown for non-existent agent");
		} catch (Exception e) {
			assertEquals(Status.FAILED, msgJob.getStatus());
		}
	}

	@Test
	public void testMessageTerminatedAgent() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "term-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("term-agent");
		agent.setStatus(Agent.TERMINATED);

		ACell msgInput = Maps.of(
			Fields.AGENT_ID, "term-agent",
			Fields.MESSAGE, Maps.of("content", "hello")
		);
		Job msgJob = engine.jobs().invokeOperation(
			"v/ops/agent/message", msgInput, RequestContext.of(ALICE_DID));

		try {
			msgJob.awaitResult(5000);
			fail("Should have thrown for terminated agent");
		} catch (Exception e) {
			assertEquals(Status.FAILED, msgJob.getStatus());
		}
	}

	// ========== agent:chat ==========

	/**
	 * Standard LLM-backed chat agent for chat tests. Uses {@code v/test/ops/llm}
	 * which echoes the last user message as the assistant content; the
	 * {@code llmagent:chat} transition surfaces that as the {@code response}
	 * value the framework completes the chat Job with.
	 */
	private void createChatAgent(String agentId) {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "Echo the user."
				)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
	}

	@Test
	public void testChatMintsSessionAndReturnsResponse() {
		createChatAgent("chat-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-agent", Fields.MESSAGE, Strings.create("hello")),
			RequestContext.of(ALICE_DID));

		ACell result = chatJob.awaitResult(5000);
		assertNotNull(result, "Chat must complete with a response");
		assertEquals(Strings.create("chat-agent"), RT.getIn(result, Fields.AGENT_ID));
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		assertNotNull(sidHex, "Chat response must include the minted sessionId");
		assertNotNull(RT.getIn(result, Fields.RESPONSE), "Chat response must include the agent's response");

		// Chat slot is now in-memory (not on the lattice). The follow-up
		// regression is covered by testChatRejectsConcurrentOnSameSession
		// and testCancelChatReleasesSlot, so no direct slot assertion here.
	}

	/**
	 * Regression guard for issue #85 — internal adapter-to-adapter calls
	 * (transition dispatch, LLM sub-invocation, tool calls) must use
	 * {@code JobManager.invokeInternal} which returns a plain
	 * {@link java.util.concurrent.CompletableFuture} and creates zero Jobs.
	 * Pre-refactor a single {@code agent:chat} spawned 3 Jobs:
	 * the chat Job, a transition Job ({@code llmagent:chat}), and an LLM
	 * sub-invocation Job ({@code test:llm}). Post-refactor only the
	 * caller's chat Job should exist.
	 */
	@Test
	public void testChatProducesExactlyOneJob() {
		createChatAgent("chat-count-agent");
		RequestContext ctx = RequestContext.of(ALICE_DID);

		long before = engine.jobs().getJobs(ctx).count();

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-count-agent", Fields.MESSAGE, Strings.create("hi")),
			ctx);
		chatJob.awaitResult(5000);

		long after = engine.jobs().getJobs(ctx).count();
		assertEquals(1, after - before,
			"agent:chat must produce exactly 1 Job — pre-refactor created 3 "
			+ "(chat + transition + llm sub-invocation)");
	}

	@Test
	public void testChatContinuesKnownSession() {
		createChatAgent("chat-cont-agent");

		// First chat — mint session
		Job first = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-cont-agent", Fields.MESSAGE, Strings.create("first")),
			RequestContext.of(ALICE_DID));
		ACell firstResult = first.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(firstResult, Fields.SESSION_ID));
		assertNotNull(sidHex);

		// Second chat — echo session id
		Job second = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID,   "chat-cont-agent",
				Fields.SESSION_ID, sidHex,
				Fields.MESSAGE,    Strings.create("second")),
			RequestContext.of(ALICE_DID));
		ACell secondResult = second.awaitResult(5000);
		assertNotNull(secondResult);
		assertEquals(sidHex, RT.getIn(secondResult, Fields.SESSION_ID),
			"Second chat must echo the same session id");
	}

	@Test
	public void testChatRejectsUnknownSession() {
		createChatAgent("chat-reject-agent");

		// Random non-existent sid (well-formed hex, never minted)
		String fakeSid = "00000000000000000000000000000000";

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID,   "chat-reject-agent",
				Fields.SESSION_ID, Strings.create(fakeSid),
				Fields.MESSAGE,    Strings.create("hi")),
			RequestContext.of(ALICE_DID));

		try {
			chatJob.awaitResult(5000);
			fail("Chat with unknown sessionId must fail");
		} catch (Exception e) {
			assertEquals(Status.FAILED, chatJob.getStatus());
			assertEquals(AgentAdapter.UNKNOWN_SESSION_CODE, chatJob.getErrorCode());
		}
	}

	@Test
	public void testConcurrentChatsOnOneSessionEachGetTheirOwnReply() throws Exception {
		// Chats are not serialised: several may await one session at once, none
		// is rejected, and the agent takes them one per cycle, oldest first, so
		// each completes with the reply to its own message.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "chat-multi-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "Echo the user.")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// First chat mints the session; recover its id and send more on it. invoke
		// returns the Job before the cycle runs, so the follow-ups queue alongside.
		Job first = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-multi-agent", Fields.MESSAGE, Strings.create("one")),
			RequestContext.of(ALICE_DID));
		ACell firstResult = first.awaitResult(10000);
		assertEquals(Status.COMPLETE, first.getStatus(), String.valueOf(first.getErrorMessage()));
		assertNotNull(RT.getIn(firstResult, Fields.RESPONSE));
		Blob sidHex = Ids.stored(RT.getIn(firstResult, Fields.SESSION_ID));
		assertNotNull(sidHex, "chat returns its session id");

		// Two more on the same session, back to back — neither is rejected.
		Job a = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-multi-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, Strings.create("two")),
			RequestContext.of(ALICE_DID));
		Job b = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-multi-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, Strings.create("three")),
			RequestContext.of(ALICE_DID));
		ACell ra = a.awaitResult(10000);
		ACell rb = b.awaitResult(10000);
		assertEquals(Status.COMPLETE, a.getStatus(), String.valueOf(a.getErrorMessage()));
		assertEquals(Status.COMPLETE, b.getStatus(), String.valueOf(b.getErrorMessage()));
		assertNotNull(RT.getIn(ra, Fields.RESPONSE));
		assertNotNull(RT.getIn(rb, Fields.RESPONSE));
		assertEquals(sidHex, RT.getIn(ra, Fields.SESSION_ID));
		assertEquals(sidHex, RT.getIn(rb, Fields.SESSION_ID));

		// The test model echoes the last message it was shown, so each reply
		// shows whose cycle produced it.
		String replyA = String.valueOf(RT.getIn(ra, Fields.RESPONSE));
		String replyB = String.valueOf(RT.getIn(rb, Fields.RESPONSE));
		assertTrue(replyA.contains("two") && !replyA.contains("three"), "a has its own reply: " + replyA);
		assertTrue(replyB.contains("three"), "b has its own reply: " + replyB);
	}

	@Test
	public void testChatRequiresMessage() {
		createChatAgent("chat-msg-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "chat-msg-agent"),
			RequestContext.of(ALICE_DID));

		try {
			chatJob.awaitResult(5000);
			fail("Chat without message must fail");
		} catch (Exception e) {
			assertEquals(Status.FAILED, chatJob.getStatus());
		}
	}

	// ========== S3a — session.history append ==========

	/**
	 * After a successful chat, the framework must have appended a user turn
	 * (the chat message) and an assistant turn (the response) to the
	 * picked session's history vector. Each turn carries
	 * {role, content, ts, source}; meta.turns increments accordingly.
	 *
	 * <p>Note: S3a only appends turns derived from picked-task input or
	 * leanResponse. Chat messages go via inbox in S3a and are NOT yet
	 * surfaced as user turns from history (that's S3b). So we expect
	 * exactly one assistant turn, sourced from the transition.</p>
	 */
	@Test
	public void testTransitionAppendsResponseToSessionHistory() {
		createChatAgent("hist-resp-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "hist-resp-agent", Fields.MESSAGE, Strings.create("hello")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		assertNotNull(sidHex);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("hist-resp-agent");
		AMap<AString, ACell> session = agent.session(sidHex).getRecord();
		assertNotNull(session, "Session record must exist");

		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		assertNotNull(frames, "Session must have frames");
		AMap<AString, ACell> rootFrame = (AMap<AString, ACell>) frames.get(0);
		AVector<ACell> history = GoalTreeContext.activeConversation(rootFrame);
		assertNotNull(history, "Root frame must have a conversation vector");
		assertEquals(3, history.count(),
			"Chat cycle appends user turn (chat message) + runtime guidance + assistant turn");

		AMap<AString, ACell> userTurn = (AMap<AString, ACell>) history.get(0);
		assertEquals(Agent.ROLE_USER, userTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_CHAT, userTurn.get(Agent.K_SOURCE));
		assertEquals(Strings.create("hello"), userTurn.get(Agent.K_CONTENT));

		AMap<AString, ACell> assistantTurn = (AMap<AString, ACell>) history.get(2);
		assertEquals(Agent.ROLE_ASSISTANT, assistantTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_TRANSITION, assistantTurn.get(Agent.K_SOURCE));
		assertNotNull(assistantTurn.get(Agent.K_CONTENT), "Turn must carry content");
		assertNotNull(assistantTurn.get(Agent.K_TURN_TS), "Turn must carry timestamp");
		assertTrue(assistantTurn.get(Agent.K_TURN_TS) instanceof CVMLong, "ts must be CVMLong");

		// meta.turns should be 2 (user + assistant)
		AMap<AString, ACell> meta = (AMap<AString, ACell>) session.get(Strings.intern("meta"));
		assertEquals(CVMLong.create(3), meta.get(Strings.intern("turns")),
			"meta.turns must reflect appended turn count");
		assertEquals(assistantTurn.get(Agent.K_TURN_TS), meta.get(Fields.UPDATED),
			"meta.updated must ratchet to the newest persisted turn timestamp");

		assertEquals(ALICE_DID, userTurn.get(Fields.CALLER), "the user turn keeps its caller");
	}

	@Test
	public void testLlmToolTrailPersistedOnceInSessionHistory() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "tool-history-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/toolllm")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "tool-history-agent",
				Fields.MESSAGE, "audit this tool"),
			RequestContext.of(ALICE_DID));
		Blob sid = Ids.stored(RT.getIn(chat.awaitResult(5000), Fields.SESSION_ID));

		Agent agent = engine.getVenueState().users().user(ALICE_DID)
			.agent("tool-history-agent");
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AVector<ACell> frames = RT.ensureVector(session.get(Fields.FRAMES));
		AVector<ACell> conversation = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		assertEquals(5, conversation.count(),
			"user + runtime guidance + assistant(tool call) + tool result + final assistant: "
				+ convex.core.util.JSON.toString(conversation));
		assertEquals("user", RT.getIn(conversation.get(0), "role").toString());
		assertEquals("assistant", RT.getIn(conversation.get(2), "role").toString());
		assertNotNull(RT.getIn(conversation.get(2), "toolCalls"));
		assertEquals("tool", RT.getIn(conversation.get(3), "role").toString());
		assertEquals("assistant", RT.getIn(conversation.get(4), "role").toString());
		assertNull(RT.getIn(conversation.get(4), "toolCalls"));
		assertEquals(CVMLong.create(5), RT.getIn(session, "meta", "turns"));
	}

	/** Every user turn in history keeps its caller; the agent's own turns carry none. */
	@Test
	@SuppressWarnings("unchecked")
	public void testHistoryUserTurnsKeepTheirCaller() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "caller-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					Strings.create("llmOperation"), Strings.create("v/test/ops/llm"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "caller-agent", Fields.MESSAGE, Strings.create("hi")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(chatJob.awaitResult(5000), Fields.SESSION_ID));

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("caller-agent");
		AVector<ACell> frames = (AVector<ACell>) agent.session(sidHex).getRecord()
			.get(Agent.KEY_FRAMES);
		AVector<ACell> history = GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));

		AMap<AString, ACell> userTurn = (AMap<AString, ACell>) history.get(0);
		assertEquals(ALICE_DID, userTurn.get(Fields.CALLER), "the user turn keeps its caller");
		// Assistant turns are the agent's own output — never caller-stamped.
		AMap<AString, ACell> assistantTurn = (AMap<AString, ACell>) history.get(1);
		assertNull(assistantTurn.get(Fields.CALLER),
			"assistant turns carry no caller");
	}

	/**
	 * When a task is picked, its input becomes a user/request turn appended
	 * to the picked session's history alongside the assistant response.
	 */
	@Test
	public void testTransitionAppendsTaskInputAsUserTurn() {
		// Use v/test/ops/taskcomplete — it completes the task in a single
		// cycle and returns a `response`, giving us both user and assistant
		// turns deterministically.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "hist-task-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Blob sid = Blob.fromHex("22222222222222222222222222222222");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("hist-task-agent");
		agent.sessions().create(sid, ALICE_DID, null);

		Job reqJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "hist-task-agent",
				Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.INPUT, Strings.create("do thing"),
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID));
		reqJob.awaitResult(5000);

		assertEquals(Agent.SLEEPING, awaitFinished(agent));

		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		AMap<AString, ACell> rootFrame = (AMap<AString, ACell>) frames.get(0);
		AVector<ACell> history = GoalTreeContext.activeConversation(rootFrame);
		assertEquals(2, history.count(),
			"Picked task + response cycle appends two turns (user, assistant)");

		AMap<AString, ACell> userTurn = (AMap<AString, ACell>) history.get(0);
		assertEquals(Agent.ROLE_USER, userTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_REQUEST, userTurn.get(Agent.K_SOURCE));
		assertEquals(Strings.create("do thing"), userTurn.get(Agent.K_CONTENT));
		// The request turn records the delegating agent:request Job id, so the
		// target agent's session ties back to the calling job as chat turns do (#378).
		assertEquals(reqJob.getID(), userTurn.get(Fields.JOB_ID),
			"request turn records the calling agent:request job id");
		assertEquals(ALICE_DID, userTurn.get(Fields.CALLER), "the request turn keeps its caller");

		AMap<AString, ACell> assistantTurn = (AMap<AString, ACell>) history.get(1);
		assertEquals(Agent.ROLE_ASSISTANT, assistantTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_TRANSITION, assistantTurn.get(Agent.K_SOURCE));
		assertNull(assistantTurn.get(Fields.CALLER), "assistant turns carry no caller");
	}

	/**
	 * A failed inference still retains the user input that was durably presented,
	 * but must not invent an assistant response. This is the same live-frame
	 * audit rule used by both LLM runtimes.
	 */
	@Test
	public void testErrorResponseDoesNotAppendTurn() {
		// Use the test echo-llm agent but break the L3 op to force an error path.
		// Simplest: create an agent whose transition op returns an error.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "hist-err-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/error",
					"systemPrompt", "x"
				)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "hist-err-agent", Fields.MESSAGE, Strings.create("x")),
			RequestContext.of(ALICE_DID));
		try { chatJob.awaitResult(5000); } catch (Exception ignored) {}

		// Find the minted session via agent state — chat slot should be cleared
		// either way, and any history contains only the presented user turn.
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("hist-err-agent");
		var sessions = agent.getSessions();
		if (sessions.count() == 0) return; // No session minted — nothing to assert
		for (var entry : sessions.entrySet()) {
			AMap<AString, ACell> session = (AMap<AString, ACell>) entry.getValue();
			AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
			AMap<AString, ACell> rootFrame = (AMap<AString, ACell>) frames.get(0);
			AVector<ACell> history = GoalTreeContext.activeConversation(rootFrame);
			assertEquals(2, history.count(),
				"failed inference retains the presented input and guidance for audit");
			assertEquals(Agent.ROLE_USER,
				RT.getIn(history.get(0), Agent.K_ROLE));
		}
	}

	/**
	 * History must accumulate across multiple chat turns on the same session,
	 * with order preserved (oldest first) and meta.turns reflecting the
	 * cumulative count.
	 */
	@Test
	public void testHistoryCarriesAcrossMultipleCycles() {
		createChatAgent("hist-multi-agent");

		Job first = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "hist-multi-agent", Fields.MESSAGE, Strings.create("one")),
			RequestContext.of(ALICE_DID));
		ACell firstResult = first.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(firstResult, Fields.SESSION_ID));

		Job second = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID,   "hist-multi-agent",
				Fields.SESSION_ID, sidHex,
				Fields.MESSAGE,    Strings.create("two")),
			RequestContext.of(ALICE_DID));
		second.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("hist-multi-agent");
		AMap<AString, ACell> session = agent.session(sidHex).getRecord();
		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		AMap<AString, ACell> rootFrame = (AMap<AString, ACell>) frames.get(0);
		AVector<ACell> history = GoalTreeContext.activeConversation(rootFrame);
		assertEquals(5, history.count(),
			"Two chat cycles: each appends user+assistant = 4 turns plus retained runtime guidance");

		// Turn order: [user1, guidance, assistant1, user2, assistant2]
		assertEquals(Agent.ROLE_USER, RT.getIn(history.get(0), Agent.K_ROLE));
		assertEquals(Strings.create("one"), RT.getIn(history.get(0), Agent.K_CONTENT));
		assertEquals(Agent.ROLE_ASSISTANT, RT.getIn(history.get(2), Agent.K_ROLE));
		assertEquals(Agent.ROLE_USER, RT.getIn(history.get(3), Agent.K_ROLE));
		assertEquals(Strings.create("two"), RT.getIn(history.get(3), Agent.K_CONTENT));
		assertEquals(Agent.ROLE_ASSISTANT, RT.getIn(history.get(4), Agent.K_ROLE));

		AMap<AString, ACell> meta = (AMap<AString, ACell>) session.get(Strings.intern("meta"));
		assertEquals(CVMLong.create(5), meta.get(Strings.intern("turns")));

		// Order preserved: ts of all turns must be non-decreasing
		long prev = 0;
		for (long i = 0; i < history.count(); i++) {
			long ts = ((CVMLong) RT.getIn(history.get(i), Agent.K_TURN_TS)).longValue();
			assertTrue(ts >= prev, "History order must be chronological at index " + i);
			prev = ts;
		}
	}

	// ========== Cutover step 2a — frames[0].conversation dual-write ==========

	/**
	 * {@code sessions().create} creates a session with a {@code frames} vector
	 * holding exactly one root frame ({@code {description: "", conversation: []}}).
	 * This is the shape GoalTreeAdapter relies on post-cutover: a root frame
	 * always exists from session creation onward.
	 */
	@Test
	public void testCreatingASessionMakesItsRootFrame() {
		createChatAgent("frames-init-agent");

		Blob sid = Blob.fromHex("33333333333333333333333333333333");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("frames-init-agent");
		agent.sessions().create(sid, ALICE_DID, null);

		AMap<AString, ACell> session = agent.session(sid).getRecord();
		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		assertNotNull(frames, "Session must carry a frames vector");
		assertEquals(1, frames.count(), "Fresh session has exactly one root frame");

		AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
		assertEquals(Strings.EMPTY, root.get(Agent.KEY_DESCRIPTION),
			"Root frame description starts empty");
		AVector<ACell> conv = GoalTreeContext.activeConversation(root);
		assertNotNull(conv, "Root frame must carry a conversation vector");
		assertEquals(0, conv.count(), "Fresh root frame conversation is empty");
	}

	/**
	 * Writer-path dual-write (cutover step 2a): turns appended by a transition
	 * must land in {@code session.frames[0].conversation} in the same order
	 * and with the same content as {@code session.history}. Once readers swap
	 * to frames (step 2b/3) and history is dropped (step 2c), the history
	 * half of this assertion goes away — the frames-side check stays.
	 */
	@Test
	public void testTransitionAppendsToRootFrameConversation() {
		createChatAgent("frames-write-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "frames-write-agent", Fields.MESSAGE, Strings.create("hi")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("frames-write-agent");
		AMap<AString, ACell> session = agent.session(sidHex).getRecord();

		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		assertEquals(1, frames.count(), "No subgoal — stack depth is 1");
		AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
		AVector<ACell> conv = GoalTreeContext.activeConversation(root);

		assertEquals(3, conv.count(),
			"Chat cycle appends user turn + runtime guidance + assistant turn to root frame conversation");

		AMap<AString, ACell> userTurn = (AMap<AString, ACell>) conv.get(0);
		assertEquals(Agent.ROLE_USER, userTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_CHAT, userTurn.get(Agent.K_SOURCE));
		assertEquals(Strings.create("hi"), userTurn.get(Agent.K_CONTENT));

		AMap<AString, ACell> assistantTurn = (AMap<AString, ACell>) conv.get(2);
		assertEquals(Agent.ROLE_ASSISTANT, assistantTurn.get(Agent.K_ROLE));
		assertEquals(Agent.SOURCE_TRANSITION, assistantTurn.get(Agent.K_SOURCE));
	}

	/**
	 * Turns must accumulate in {@code frames[0].conversation} across multiple
	 * cycles in the same session, preserving order (oldest first).
	 */
	@Test
	public void testRootFrameConversationAccumulatesAcrossCycles() {
		createChatAgent("frames-multi-agent");

		Job first = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "frames-multi-agent", Fields.MESSAGE, Strings.create("one")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(first.awaitResult(5000), Fields.SESSION_ID));

		Job second = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID,   "frames-multi-agent",
				Fields.SESSION_ID, sidHex,
				Fields.MESSAGE,    Strings.create("two")),
			RequestContext.of(ALICE_DID));
		second.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("frames-multi-agent");
		AMap<AString, ACell> session = agent.session(sidHex).getRecord();

		AVector<ACell> frames = (AVector<ACell>) session.get(Agent.KEY_FRAMES);
		AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
		AVector<ACell> conv = GoalTreeContext.activeConversation(root);

		assertEquals(5, conv.count(), "Two chat cycles append 4 turns plus retained runtime guidance");
		assertEquals(Strings.create("one"), RT.getIn(conv.get(0), Agent.K_CONTENT));
		assertEquals(Agent.ROLE_ASSISTANT, RT.getIn(conv.get(2), Agent.K_ROLE));
		assertEquals(Strings.create("two"), RT.getIn(conv.get(3), Agent.K_CONTENT));
		assertEquals(Agent.ROLE_ASSISTANT, RT.getIn(conv.get(4), Agent.K_ROLE));
	}

	// ========== S3b — session map in transition input + dual-write ==========

	/**
	 * S3b dual-write: a chat must land in both {@code agent.inbox} (legacy)
	 * and {@code session.pending} (new). After the cycle runs, both should
	 * be drained for the consumed session.
	 */
	@Test
	public void testChatDualWritesToSessionPending() throws Exception {
		// Create the agent, mint a session manually, then deliver a chat —
		// but block the run loop so we can observe the dual-write before the
		// cycle drains it. Simplest: pre-reserve the chat slot so the actual
		// agent_chat fails fast, leaving the manually-injected message visible.
		// Even simpler: use agent_message (no slot reservation) and observe.
		createChatAgent("s3b-dualwrite-agent");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("s3b-dualwrite-agent");

		// Suspend agent so messages queue without being consumed
		engine.jobs().invokeOperation(
			"v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, "s3b-dualwrite-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Blob sid = Blob.fromHex("33333333333333333333333333333333");
		agent.sessions().create(sid, ALICE_DID, null);

		Job msgJob = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(
				Fields.AGENT_ID,   "s3b-dualwrite-agent",
				Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.MESSAGE,    Strings.create("hi there")),
			RequestContext.of(ALICE_DID));
		msgJob.awaitResult(5000);

		// Session pending should hold the message
		AVector<ACell> sessionPending = agent.session(sid).pending();
		assertEquals(1, sessionPending.count(),
			"session.pending must hold the message");
		// Envelope shape preserved on both sides
		AMap<AString, ACell> envelope = (AMap<AString, ACell>) sessionPending.get(0);
		assertEquals(Strings.create("hi there"), envelope.get(Fields.MESSAGE));
	}

	/**
	 * The session record carried into the transition under
	 * {@code Fields.SESSION} must have the full {parties, meta, c, history,
	 * pending} shape (id is associated by the run loop). We verify by
	 * driving a chat cycle and asserting:
	 *  (a) the session record on the lattice carries every expected key, and
	 *  (b) the cycle observed and drained {@code session.pending} (proves
	 *      the run loop snapshotted the record and passed the count to the
	 *      atomic merge).
	 */
	@Test
	public void testTransitionReceivesSessionMap() throws Exception {
		createChatAgent("s3b-shape-agent");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("s3b-shape-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "s3b-shape-agent",
				Fields.MESSAGE, Strings.create("hi")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		Blob sid = sidHex;

		assertEquals(Agent.SLEEPING, awaitFinished(agent));

		AMap<AString, ACell> session = agent.session(sid).getRecord();
		assertNotNull(session, "Session record must exist on lattice");
		// Keys the run loop assembles into the transition input map
		assertNotNull(session.get(Strings.intern("meta")),    "session must have meta");
		assertNotNull(session.get(Strings.intern("c")),       "session must have c");
		assertNotNull(session.get(Agent.KEY_FRAMES),     "session must have frames");
		assertNotNull(session.get(Strings.intern("pending")), "session must have pending");
		// parties lives under meta
		AMap<AString, ACell> meta = (AMap<AString, ACell>) session.get(Strings.intern("meta"));
		assertNotNull(meta.get(Strings.intern("parties")), "meta.parties must exist");

		// The cycle took the chat's message from session.pending into the
		// conversation when it began.
		assertEquals(0, ((AVector<?>) session.get(Strings.intern("pending"))).count(),
			"session.pending must have been drained by the cycle");
	}

	/**
	 * After a cycle consumes the session's pending messages, the session
	 * pending vector must be drained. Tail messages arriving during the
	 * transition are preserved (tested implicitly via count semantics in
	 * the merge — here we just verify the basic drain).
	 */
	@Test
	public void testSessionPendingDrainsAfterCycle() throws Exception {
		createChatAgent("s3b-drain-agent");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("s3b-drain-agent");

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "s3b-drain-agent",
				Fields.MESSAGE, Strings.create("hello")),
			RequestContext.of(ALICE_DID));
		ACell result = chatJob.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		Blob sid = sidHex;

		assertEquals(Agent.SLEEPING, awaitFinished(agent));

		AVector<ACell> sessionPending = agent.session(sid).pending();
		assertEquals(0, sessionPending.count(),
			"session.pending must be drained after the cycle consumes its messages");
	}

	/**
	 * Symmetric to the chat dual-write test but for {@code agent_message}
	 * — confirms the dual-write happens regardless of which intake op
	 * delivered the message.
	 */
	@Test
	public void testMessageDualWritesToSessionPending() throws Exception {
		createChatAgent("s3b-msg-dualwrite-agent");
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("s3b-msg-dualwrite-agent");

		// Suspend so messages queue
		engine.jobs().invokeOperation(
			"v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, "s3b-msg-dualwrite-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Blob sid = Blob.fromHex("55555555555555555555555555555555");
		agent.sessions().create(sid, ALICE_DID, null);

		engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(
				Fields.AGENT_ID,   "s3b-msg-dualwrite-agent",
				Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.MESSAGE,    Strings.create("a")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(
				Fields.AGENT_ID,   "s3b-msg-dualwrite-agent",
				Fields.SESSION_ID, Strings.create(sid.toHexString()),
				Fields.MESSAGE,    Strings.create("b")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AVector<ACell> pending = agent.session(sid).pending();
		assertEquals(2, pending.count(), "Both messages must appear in session.pending");
		assertEquals(Strings.create("a"),
			((AMap<AString, ACell>) pending.get(0)).get(Fields.MESSAGE));
		assertEquals(Strings.create("b"),
			((AMap<AString, ACell>) pending.get(1)).get(Fields.MESSAGE));
	}

	// ========== S3c — adapters prefer session.history / session.pending ==========

	/**
	 * S3c read priority: when a transition input carries both
	 * {@code session.pending} (S3b dual-write) and the legacy
	 * {@code Fields.MESSAGES}, {@link AgentAdapter#effectiveMessages} must
	 * return {@code session.pending} — reading both would duplicate.
	 */
	@Test
	public void testEffectiveMessagesPrefersSessionPending() {
		AVector<ACell> sessionPending = Vectors.of(
			Maps.of(Fields.MESSAGE, Strings.create("from-session")));
		AVector<ACell> legacyMessages = Vectors.of(
			Maps.of(Fields.MESSAGE, Strings.create("from-legacy")));
		AMap<AString, ACell> rootFrame = Maps.of(
			Agent.KEY_DESCRIPTION,  Strings.EMPTY,
			Agent.KEY_CONVERSATION, Vectors.empty());
		AMap<AString, ACell> session = Maps.of(
			Agent.KEY_PENDING, sessionPending,
			Agent.KEY_FRAMES,  Vectors.of(rootFrame));
		AMap<AString, ACell> input = Maps.of(
			Fields.SESSION,  session,
			Fields.MESSAGES, legacyMessages);

		AVector<ACell> effective = AgentAdapter.effectiveMessages(input);
		assertEquals(1, effective.count(),
			"Must take session.pending only — not concatenate with messages");
		assertEquals(Strings.create("from-session"),
			RT.getIn(effective.get(0), Fields.MESSAGE),
			"Must be the session.pending entry, not the legacy messages entry");
	}

	/**
	 * S3c read priority fallback: with no session in the input,
	 * {@link AgentAdapter#effectiveMessages} returns {@code Fields.MESSAGES}.
	 * Returns empty (never null) when neither source has anything.
	 */
	@Test
	public void testEffectiveMessagesFallsBackToInputMessages() {
		AVector<ACell> legacyMessages = Vectors.of(
			Maps.of(Fields.MESSAGE, Strings.create("legacy-only")));
		AMap<AString, ACell> input = Maps.of(Fields.MESSAGES, legacyMessages);

		AVector<ACell> effective = AgentAdapter.effectiveMessages(input);
		assertEquals(1, effective.count());
		assertEquals(Strings.create("legacy-only"),
			RT.getIn(effective.get(0), Fields.MESSAGE));

		// Empty input → empty (not null)
		AVector<ACell> empty = AgentAdapter.effectiveMessages(Maps.empty());
		assertNotNull(empty, "Must return empty vector, not null");
		assertEquals(0, empty.count());
	}

	/**
	 * Frame-stack read helper: {@link AgentAdapter#sessionFrames} reads
	 * {@code input.session.frames} — the full frame stack. Returns null
	 * when no session is in scope or frames is absent/empty, so callers
	 * can fall back to their own state.
	 */
	@Test
	public void testSessionFramesHelper() {
		AVector<ACell> turns = Vectors.of(
			Maps.of(Agent.K_ROLE, Agent.ROLE_USER,
				Agent.K_CONTENT, Strings.create("hi")));
		AMap<AString, ACell> rootFrame = Maps.of(
			Agent.KEY_DESCRIPTION,  Strings.EMPTY,
			Agent.KEY_CONVERSATION, turns);
		AMap<AString, ACell> session = Maps.of(
			Agent.KEY_FRAMES,  Vectors.of(rootFrame),
			Agent.KEY_PENDING, Vectors.empty());
		AMap<AString, ACell> withSession = Maps.of(Fields.SESSION, session);
		AVector<ACell> got = AgentAdapter.sessionFrames(withSession);
		assertNotNull(got);
		assertEquals(1, got.count(), "Single root frame");

		// No session → null sentinel (caller falls back to state)
		assertNull(AgentAdapter.sessionFrames(Maps.empty()),
			"Null when no session in scope");

		// Session present but frames missing → null
		AMap<AString, ACell> sessionNoFrames = Maps.of(
			Agent.KEY_PENDING, Vectors.empty());
		assertNull(AgentAdapter.sessionFrames(Maps.of(Fields.SESSION, sessionNoFrames)),
			"Null when session has no frames");

		// Session with empty frames vector → null
		AMap<AString, ACell> sessionEmptyFrames = Maps.of(
			Agent.KEY_FRAMES, Vectors.empty());
		assertNull(AgentAdapter.sessionFrames(Maps.of(Fields.SESSION, sessionEmptyFrames)),
			"Null when frames is empty vector");
	}

	/**
	 * The assembler's conversation section must convert the active frame's
	 * conversation turn envelopes {role, content, ts, source} into plain
	 * LLM messages {role, content}. Degenerate single-frame case: no ancestor
	 * summary, just the root's conversation. Tool-call interleaving from
	 * across-turn tool sequences is not preserved (documented contract).
	 */
	@Test
	public void testWithFrameStackConvertsTurnsToLLMMessages() {
		AVector<ACell> turns = Vectors.of(
			(ACell) Maps.of(
				Agent.K_ROLE,    Agent.ROLE_USER,
				Agent.K_CONTENT, Strings.create("what's 2+2?"),
				Agent.K_TURN_TS, CVMLong.create(100L),
				Agent.K_SOURCE,  Agent.SOURCE_REQUEST),
			(ACell) Maps.of(
				Agent.K_ROLE,    Agent.ROLE_ASSISTANT,
				Agent.K_CONTENT, Strings.create("4"),
				Agent.K_TURN_TS, CVMLong.create(200L),
				Agent.K_SOURCE,  Agent.SOURCE_TRANSITION));
		AMap<AString, ACell> rootFrame = Maps.of(
			Agent.KEY_DESCRIPTION,  Strings.EMPTY,
			Agent.KEY_CONVERSATION, turns);
		AVector<ACell> frames = Vectors.of(rootFrame);

		AVector<ACell> all = ContextAssembler.assemble(new ContextAssembler.Spec(
			engine, RequestContext.of(ALICE_DID), null, null, null, null, 0, null,
			null, null, null, frames, null, null, true, null, null, null, null, null)).messages();
		// Between the head and the tail notices lies the conversation.
		AVector<ACell> llmMessages = all.slice(1, all.count() - 1);
		assertEquals(2, llmMessages.count(), "Two turns → two LLM messages");

		AMap<AString, ACell> first = (AMap<AString, ACell>) llmMessages.get(0);
		assertEquals(Agent.ROLE_USER, first.get(Strings.intern("role")));
		assertEquals(Strings.create("what's 2+2?"), first.get(Strings.intern("content")));
		// ts and source are dropped — vendor APIs require {role, content} only
		assertNull(first.get(Agent.K_TURN_TS), "ts must be dropped");
		assertNull(first.get(Agent.K_SOURCE),  "source must be dropped");

		AMap<AString, ACell> second = (AMap<AString, ACell>) llmMessages.get(1);
		assertEquals(Agent.ROLE_ASSISTANT, second.get(Strings.intern("role")));
		assertEquals(Strings.create("4"), second.get(Strings.intern("content")));
	}

	// ========== agent:trigger ==========

	@Test
	public void testTriggerWithEcho() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "echo-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver messages directly to avoid auto-wake race
		User echoUser = engine.getVenueState().users().user(ALICE_DID);
		Agent echoAgent = echoUser.agent("echo-agent");
		Blob echoSid = Blob.fromHex("aaaa0001aaaa0001aaaa0001aaaa0001");
		echoAgent.sessions().create(echoSid, ALICE_DID, null);
		AString echoSidHex = Strings.create(echoSid.toHexString());
		for (int i = 0; i < 2; i++) {
			echoAgent.session(echoSid).appendPending(Maps.of(
				Fields.SESSION_ID, echoSidHex,
				Fields.MESSAGE, Maps.of("content", "msg-" + i)));
		}

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "echo-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = runJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("echo-agent");
		assertEquals(Agent.SLEEPING, agent.getStatus(), "Status should be sleeping after run");

		assertFalse(agent.sessions().hasPending(), "Session pending should be empty after run");

		AVector<ACell> timeline = agent.getTimeline();
		assertNotNull(timeline, "Timeline should not be null");
		assertEquals(1, timeline.count(), "Timeline should have 1 entry");

		assertNull(agent.getError(), "Error should be null after successful run");
	}

	@Test
	public void testTriggerDefaultBlocksUntilComplete() {
		// Backward compat: no `wait` field → block until run loop finishes (status SLEEPING).
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "block-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User u = engine.getVenueState().users().user(ALICE_DID);
		Agent blockAgent = u.agent("block-agent");
		Blob blockSid = Blob.fromHex("bbbb0001bbbb0001bbbb0001bbbb0001");
		blockAgent.sessions().create(blockSid, ALICE_DID, null);
		blockAgent.session(blockSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(blockSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hi")));

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "block-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS),
			"Default wait should block until run loop completes");
	}

	@Test
	public void testTriggerWaitFalseReturnsImmediately() {
		// wait=false → return immediately with status RUNNING. Run loop still
		// executes in the background; caller observes it via agent:info.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "async-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User u2 = engine.getVenueState().users().user(ALICE_DID);
		Agent asyncAgent = u2.agent("async-agent");
		Blob asyncSid = Blob.fromHex("cccc0001cccc0001cccc0001cccc0001");
		asyncAgent.sessions().create(asyncSid, ALICE_DID, null);
		asyncAgent.session(asyncSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(asyncSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hi")));

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "async-agent", Fields.WAIT, CVMBool.FALSE),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.RUNNING, RT.getIn(result, Fields.STATUS),
			"wait=false should return RUNNING without blocking");
		assertEquals(Strings.create("async-agent"), RT.getIn(result, Fields.AGENT_ID));
	}

	@Test
	public void testTriggerWaitIntegerTimeout() {
		// wait=<ms> → block up to that many ms, return running if timed out.
		// Using test:echo which is effectively instant — result should be SLEEPING
		// because the run loop finishes well within the timeout.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "to-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User u3 = engine.getVenueState().users().user(ALICE_DID);
		Agent toAgent = u3.agent("to-agent");
		Blob toSid = Blob.fromHex("dddd0001dddd0001dddd0001dddd0001");
		toAgent.sessions().create(toSid, ALICE_DID, null);
		toAgent.session(toSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(toSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hi")));

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "to-agent", Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(6000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS),
			"wait=5000 should wait for fast run loop to finish");
	}

	@Test
	public void testTriggerNoWork() {
		// Trigger with no messages/tasks — transition still runs (may act proactively)
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "empty-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "empty-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = runJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		// Transition was invoked even with no work
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("empty-agent");
		assertEquals(1, agent.getTimeline().count(), "Transition should have run once");
	}

	@Test
	public void testTriggerWithoutOperationNamesRecovery() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "unconfigured-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		// Simulate a legacy/corrupt record whose config lacks the transition op.
		Agent unconfigured = engine.getVenueState().users().user(ALICE_DID)
			.agent("unconfigured-agent");
		unconfigured.cursor().set(unconfigured.getRecord().assoc(Agent.KEY_CONFIG, Maps.empty()));

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "unconfigured-agent"),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(5000));
		assertTrue(job.getErrorMessage().contains("config.operation"), job.getErrorMessage());
		assertTrue(job.getErrorMessage().contains("agent:update"), job.getErrorMessage());
		assertFalse(unconfigured.hasDueWake(Long.MAX_VALUE), "a refused trigger leaves no wake behind");
	}

	/**
	 * Legacy persisted RUNNING is not liveness. The API reports SLEEPING when
	 * no executor exists, and the next wake performs the one-way data migration
	 * before starting normally.
	 *
	 * <p>Deterministic: force the old record shape while no run is live, observe
	 * it through agent:info, then issue a normal trigger.</p>
	 */
	@Test
	public void testPhantomRunningRecovery() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "phantom-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("phantom-agent");

		// Force the phantom: status=RUNNING with no runningLoops entry
		agent.setStatus(Agent.RUNNING);
		assertEquals(Agent.RUNNING, agent.getStatus()); // raw legacy record
		assertEquals(Agent.SLEEPING, observableStatus(agent),
			"persisted RUNNING without a live executor must not report liveness");

		// Trigger must recover — not fail with "Cannot start agent"
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "phantom-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNotNull(result, "Trigger should tolerate stale persisted RUNNING");
		assertEquals(Status.COMPLETE, job.getStatus(),
			"Job should complete, not fail with 'Cannot start agent'");
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));
		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"Agent should be SLEEPING after the recovered run");
	}

	// ========== User isolation ==========

	@Test
	public void testUserIsolation() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "shared-name"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "shared-name"),
			RequestContext.of(BOB_DID)).awaitResult(5000);

		User alice = engine.getVenueState().users().user(ALICE_DID);
		User bob = engine.getVenueState().users().user(BOB_DID);

		Agent aliceAgent = alice.agent("shared-name");
		Agent bobAgent = bob.agent("shared-name");

		// Deliver directly rather than via agent:message: the op auto-wakes the
		// agent, whose run loop can drain session.pending before the assertion
		// reads it (a no-config agent defaults to llmagent:chat, which fails fast
		// with no LLM and may clear pending first). Direct delivery is the
		// deterministic path used elsewhere in this file.
		Blob aliceSid = Blob.fromHex("a1a1000000000000a1a1000000000000");
		Blob bobSid   = Blob.fromHex("b0b0000000000000b0b0000000000000");
		aliceAgent.sessions().create(aliceSid, ALICE_DID, null);
		aliceAgent.session(aliceSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(aliceSid.toHexString()),
			Fields.MESSAGE, Maps.of("from", "alice")));
		bobAgent.sessions().create(bobSid, BOB_DID, null);
		bobAgent.session(bobSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(bobSid.toHexString()),
			Fields.MESSAGE, Maps.of("from", "bob")));

		assertTrue(aliceAgent.sessions().hasPending(), "Alice's agent should have pending message");
		assertTrue(bobAgent.sessions().hasPending(), "Bob's agent should have pending message");
	}

	// ========== Default transition op from config ==========

	@Test
	public void testTriggerWithDefaultOperation() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "default-op-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver directly to avoid auto-wake race
		User user0 = engine.getVenueState().users().user(ALICE_DID);
		Agent defAgent = user0.agent("default-op-agent");
		Blob defSid = Blob.fromHex("eeee0001eeee0001eeee0001eeee0001");
		defAgent.sessions().create(defSid, ALICE_DID, null);
		defAgent.session(defSid).appendPending(Maps.of(
			Fields.SESSION_ID, Strings.create(defSid.toHexString()),
			Fields.MESSAGE, Maps.of("content", "hello")));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "default-op-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = runJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("default-op-agent");
		assertFalse(agent.sessions().hasPending(), "Session pending should be cleared");
		assertEquals(1, agent.getTimeline().count(), "Timeline should have 1 entry");
	}

	@Test
	public void testInfoOmitsEmptyStateConfig() {
		// New agents (non-definition path) have state=null — info should not
		// include a spurious empty stateConfig field. Regression for RT.ensureMap
		// returning Maps.empty() for null input.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "no-state-agent",
				Fields.CONFIG, Strings.create("v/agents/templates/reader")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell info = engine.jobs().invokeOperation(
			"v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "no-state-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertNotNull(info);
		// stateConfig should be absent entirely (not present as empty map)
		assertNull(RT.getIn(info, Strings.create("stateConfig")),
			"Template-created agent should have no stateConfig field in info output");
	}

	@Test
	public void testCreateAutoDefaults() {
		// Agent created with no config gets sensible defaults
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "auto-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("auto-agent");
		assertNotNull(agent);

		// Should have auto-set operation: llmagent:chat
		AMap<AString, ACell> config = agent.getConfig();
		assertNotNull(config);
		assertEquals(Strings.create("v/ops/llmagent/chat"), config.get(Fields.OPERATION),
			"Auto-default should set operation to llmagent:chat");
	}

	// ========== Result in run output ==========

	@Test
	public void testTriggerOutputIncludesResult() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "result-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/llm",
					"systemPrompt", "You are helpful."
				)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Deliver directly to avoid auto-wake race
		User resultUser = engine.getVenueState().users().user(ALICE_DID);
		Agent resultAgent = resultUser.agent("result-agent");
		Blob resultSid = Blob.fromHex("ffff0001ffff0001ffff0001ffff0001");
		resultAgent.sessions().create(resultSid, ALICE_DID, null);
		resultAgent.session(resultSid).appendPending(Maps.of(
			Strings.intern("content"), Strings.create("hello")));

		Job runJob = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "result-agent"),
			RequestContext.of(ALICE_DID));
		runJob.awaitResult(5000);
		AgentWatch.awaitTimeline(engine, ALICE_DID, resultAgent, 1);

		// Trigger only kicks the cycle — read the response off the
		// timeline entry written by the run loop.
		ACell timelineEntry = resultAgent.getTimeline().get(0);
		AString response = RT.ensureString(RT.getIn(timelineEntry, Fields.RESULT));
		assertNotNull(response, "Timeline result should include the transition response");
		assertTrue(response.toString().length() > 0, "Response should not be empty");
	}

	// ========== agent:request ==========

	@Test
	public void testRequestCreatesTask() {
		// Create agent with default operation
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "task-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit a request with wait — blocks until agent completes the task
		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "task-agent", Fields.INPUT, Maps.of("question", "What is 2+2?"),
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID));

		ACell result = requestJob.awaitResult(5000);
		assertNotNull(result, "Request should be completed by the agent");

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("task-agent");

		// Task should be removed from tasks after completion
		assertEquals(0, agent.getTasks().count(), "Tasks should be empty after completion");
	}

	@Test
	public void testRequestTaskCompletion() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "completing-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit a request with wait=true (indefinite)
		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "completing-agent", Fields.INPUT, Maps.of("data", "hello"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));

		// Wait for completion
		ACell result = requestJob.awaitResult(5000);
		assertNotNull(result);

		// Result is the task job data; its output should contain what test:taskcomplete returns
		ACell completed = RT.getIn(result, Fields.OUTPUT, "completed");
		assertNotNull(completed, "Task output should contain 'completed' from test:taskcomplete");
	}

	@Test
	public void testRequestAsync() {
		// Use v/test/ops/never as the transition so the agent starts but
		// never completes. This makes the async-submit assertion
		// deterministic — the job genuinely cannot finish, so isFinished()
		// is reliably false regardless of timing.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "async-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit request — should return immediately with a non-finished Job.
		// Behavioural guarantee: agent_request is non-blocking; the caller
		// can poll or awaitResult(timeout) on the returned Job.
		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "async-agent", Fields.INPUT, Maps.of("data", "async")),
			RequestContext.of(ALICE_DID));

		// Job must not be finished — the agent's transition is "never"
		assertFalse(requestJob.isFinished(),
			"Job should not be finished when the agent transition never completes");

		// A short caller-side wait should time out without failing the durable job.
		try {
			requestJob.awaitResult(100);
			fail("awaitResult should throw when the job cannot complete within the timeout");
		} catch (covia.exception.JobPollingFailedException e) {
			// Its status may still be PENDING: the agent takes it up in its own time
			assertFalse(requestJob.isFinished(),
				"timing out locally must not fail the long-running request");
		}
	}

	@Test
	public void testRequestToNonExistentAgent() {
		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "ghost-agent", Fields.INPUT, Maps.of("q", "hello")),
			RequestContext.of(ALICE_DID));

		try {
			requestJob.awaitResult(5000);
			fail("Should fail for non-existent agent");
		} catch (Exception e) {
			assertEquals(Status.FAILED, requestJob.getStatus());
		}
	}

	/**
	 * A request without instructions is refused when it is made, naming the
	 * missing field, rather than queued as an empty task for the agent to fail.
	 */
	@Test
	public void requestWithoutInputIsRefused() {
		String agentId = "needs-input";
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/step", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job request = engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, agentId, Fields.MESSAGE, "instructions under the wrong name"),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> request.awaitResult(5000));
		assertEquals(Status.FAILED, request.getStatus());
		assertEquals(AgentAdapter.REQUIRED_FIELD.formatted(Fields.INPUT), request.getErrorMessage());
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
		assertTrue(agent.getTasks().isEmpty(), "no task is queued");
	}

	@Test
	public void testRequestToTerminatedAgent() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "dead-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		user.agent("dead-agent").setStatus(Agent.TERMINATED);

		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "dead-agent", Fields.INPUT, Maps.of("q", "hello")),
			RequestContext.of(ALICE_DID));

		try {
			requestJob.awaitResult(5000);
			fail("Should fail for terminated agent");
		} catch (Exception e) {
			assertEquals(Status.FAILED, requestJob.getStatus());
		}
	}

	// ========== #201 / #202 — suspended / deleted agents must not hang callers ==========

	@Test
	public void testDeliberateSuspensionIsTypedAndClearedOnResume() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AString id = Strings.create("deliberate-stop");
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete")), ctx).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(id);
		String longReason = "r".repeat(600);
		ACell result = engine.jobs().invokeOperation("v/ops/agent/suspend",
			Maps.of(Fields.AGENT_ID, id, Fields.REASON, longReason), ctx).awaitResult(5000);
		ACell stop = RT.getIn(result, Agent.KEY_SUSPENSION);
		assertEquals(ALICE_DID, RT.getIn(stop, Agent.SUSPENSION_BY));
		assertEquals(Strings.create(longReason.substring(0, Agent.MAX_SUSPEND_REASON_LENGTH)),
			RT.getIn(stop, Fields.REASON));
		assertInstanceOf(CVMLong.class, RT.getIn(stop, Fields.TS));
		assertNull(agent.getError());
		assertEquals(stop, RT.getIn(engine.jobs().invokeOperation("v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, id), ctx).awaitResult(5000), Agent.KEY_SUSPENSION));
		ACell listed = engine.jobs().invokeOperation("v/ops/agent/list", Maps.empty(), ctx).awaitResult(5000);
		assertEquals(stop, RT.getIn(listed, "agents", CVMLong.ZERO, Agent.KEY_SUSPENSION));
		for (String op : new String[] {"request", "chat"}) {
			Job refused = engine.jobs().invokeOperation("v/ops/agent/" + op,
				Maps.of(Fields.AGENT_ID, id, Fields.INPUT, Maps.empty(), Fields.MESSAGE, "hello"), ctx);
			assertThrows(covia.exception.JobFailedException.class, () -> refused.awaitResult(5000));
			assertEquals(AgentAdapter.SUSPENDED_CODE, refused.getErrorCode());
			assertEquals(AgentAdapter.SUSPENDED_REFUSAL.formatted(id,
				": " + Agent.suspensionDetail(agent.getRecord()), AgentAdapter.SUSPENDED_ASK_ADVICE),
				refused.getErrorMessage());
		}
		// Latest stop wins, including removal of the previous optional reason.
		engine.jobs().invokeOperation("v/ops/agent/suspend", Maps.of(Fields.AGENT_ID, id), ctx).awaitResult(5000);
		assertNull(RT.getIn(agent.getRecord(), Agent.KEY_SUSPENSION, Fields.REASON));
		engine.jobs().invokeOperation("v/ops/agent/resume",
			Maps.of(Fields.AGENT_ID, id, Fields.AUTO_WAKE, false), ctx).awaitResult(5000);
		assertNull(agent.getRecord().get(Agent.KEY_SUSPENSION));
		assertNull(agent.getError());
		assertEquals(Agent.SLEEPING, agent.getStatus());
	}

	@Test
	public void testDeliberateStopKeepsTheQueue() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AString id = Strings.create("stop-active-chat");
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)), ctx).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(id);
		var started = new CompletableFuture<Void>();
		var events = new java.util.concurrent.CopyOnWriteArrayList<covia.venue.AgentEvents.Event>();
		try (var subscription = engine.agentEvents().subscribe(ALICE_DID, id, event -> {
			events.add(event);
			if (covia.venue.AgentEvents.CYCLE_START.equals(event.type())) started.complete(null);
		})) {
			Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
				Maps.of(Fields.AGENT_ID, id, Fields.MESSAGE, "wait"), ctx);
			started.get(5, java.util.concurrent.TimeUnit.SECONDS);
			Job queued = engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, id, Fields.INPUT, Maps.of("q", "queued")), ctx);
			engine.jobs().invokeOperation("v/ops/agent/suspend",
				Maps.of(Fields.AGENT_ID, id, Fields.REASON, "Owner is reviewing this agent"), ctx).awaitResult(5000);
			assertEquals(Agent.SUSPENDED, awaitFinished(agent));
			AString detail = Agent.suspensionDetail(agent.getRecord());
			// The stopped cycle took the chat's message into its conversation
			// when it began, so it can never be presented again: the chat fails
			// with the stop. The queued task waits for resume and says why.
			assertThrows(covia.exception.JobFailedException.class, () -> chat.awaitResult(5000));
			assertTrue(chat.getErrorMessage().contains(detail.toString()), chat.getErrorMessage());
			assertFalse(queued.isFinished(), "a suspended agent keeps its queue");
			assertEquals(AgentAdapter.SUSPENDED_WAITING.formatted(id, ": " + detail),
				Job.progressMessage(queued.getData().get(Fields.PROGRESS)));
			assertFalse(agent.sessions().hasPending(), "the stopped cycle took the chat's message");
			assertNull(agent.getError(), "a deliberate cancellation is not a fault");
			assertEquals(1, agent.getTasks().count());
			assertEquals(1, agent.getTimeline().count());
			ACell entry = agent.getTimeline().get(0);
			assertEquals(CVMBool.TRUE, RT.getIn(entry, Fields.CANCELLED));
			for (AString key : new AString[] {Fields.FAILED, Fields.ERROR_CODE, Fields.INFO}) {
				assertNull(RT.getIn(entry, key), "a stopped cycle did not fail: " + entry);
			}
			assertEquals(detail, RT.getIn(entry, Fields.RESULT));
			assertEquals(agent.getRecord().get(Agent.KEY_SUSPENSION), RT.getIn(entry, Agent.KEY_SUSPENSION));
			for (var session : agent.getSessions().entrySet()) {
				assertNull(RT.getIn(session.getValue(), Agent.KEY_IN_CYCLE));
			}
			assertTrue(events.stream().anyMatch(e -> covia.venue.AgentEvents.STATUS.equals(e.type())
				&& detail.equals(e.data().get(Fields.ERROR))));
			assertTrue(events.stream().anyMatch(e -> covia.venue.AgentEvents.CYCLE_END.equals(e.type())
				&& detail.equals(e.data().get(Fields.ERROR))));
			queued.cancel();
		}
	}

	/**
	 * A request to a SUSPENDED agent must fail fast with the suspension cause
	 * and the remedy in the message — not sit STARTED indefinitely (#201).
	 */
	@Test
	public void testRequestToSuspendedAgentFailsFast() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "susp-req"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.getVenueState().users().user(ALICE_DID)
			.agent("susp-req").suspend(Strings.create("simulated LLM outage"));

		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "susp-req", Fields.INPUT, Maps.of("q", "hello")),
			RequestContext.of(ALICE_DID));

		try {
			requestJob.awaitResult(5000);
			fail("Request to a suspended agent must fail fast");
		} catch (covia.exception.JobFailedException expected) {}
		assertEquals(Status.FAILED, requestJob.getStatus(),
			"request to a suspended agent must FAIL, not hang STARTED");
		String err = requestJob.getErrorMessage();
		assertFalse(err.isBlank());
		assertTrue(err.contains("simulated LLM outage"),
			"error must carry the suspension cause: " + err);
		assertTrue(err.contains("agent:resume"), "error must name the remedy: " + err);
	}

	/** Chat counterpart of {@link #testRequestToSuspendedAgentFailsFast} (#201). */
	@Test
	public void testChatToSuspendedAgentFailsFast() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "susp-chat"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.getVenueState().users().user(ALICE_DID)
			.agent("susp-chat").suspend(Strings.create("simulated LLM outage"));

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "susp-chat", Fields.MESSAGE, Strings.create("hi")),
			RequestContext.of(ALICE_DID));

		try {
			chatJob.awaitResult(5000);
			fail("Chat to a suspended agent must fail fast");
		} catch (covia.exception.JobFailedException expected) {}
		assertEquals(Status.FAILED, chatJob.getStatus());
		String err = chatJob.getErrorMessage();
		assertTrue(err.contains("simulated LLM outage"),
			"error must carry the suspension cause: " + err);
	}

	/**
	 * agent:update on a SLEEPING agent must leave it runnable — regression
	 * guard for the "silently left SUSPENDED after a config update" report
	 * (#201).
	 */
	@Test
	public void testUpdateKeepsAgentRunnable() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "upd-run",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		engine.jobs().invokeOperation(
			"v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "upd-run",
				Fields.CONFIG, Maps.of(Strings.create("note"), Strings.create("updated"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("upd-run");
		assertEquals(Agent.SLEEPING, agent.getStatus(),
			"a config update must not change a SLEEPING agent's status");

		// And it still processes work after the update
		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "upd-run",
				Fields.INPUT, Maps.of("data", "post-update"),
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID));
		requestJob.awaitResult(5000);
		assertEquals(Status.COMPLETE, requestJob.getStatus());
	}

	/**
	 * agent:delete must cancel an in-flight task and fail its caller's Job —
	 * a slow task must not wedge the agent slot until a venue restart (#202).
	 * The same agentId is then recreated and must process new work.
	 */
	@Test
	public void testDeleteCancelsInFlightTaskAndUnblocksRecreate() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-wedge",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job stuck = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "del-wedge", Fields.INPUT, Maps.of("data", "slow")),
			RequestContext.of(ALICE_DID));

		// Wait until the live executor reports the never-completing transition.
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("del-wedge");
		AgentWatch.awaitAgent(engine, ALICE_DID, agent, "RUNNING", a -> Agent.RUNNING.equals(observableStatus(a)));
		assertEquals(Agent.RUNNING, observableStatus(agent),
			"agent should be blocked in the never-completing transition");
		assertEquals(Agent.RUNNING, agent.getStatus(),
			"RUNNING is persisted for lattice observers while the executor is live");

		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "del-wedge", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// The stuck caller is notified, not left on an indefinitely-STARTED Job
		try {
			stuck.awaitResult(5000);
			fail("The in-flight request must fail when the agent is deleted");
		} catch (covia.exception.JobFailedException expected) {}
		assertEquals(Status.FAILED, stuck.getStatus());
		assertFalse(stuck.getErrorMessage().isBlank());

		// Recreate the same agentId with a completing transition — the slot
		// must be usable without a venue restart
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-wedge",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job fresh = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "del-wedge",
				Fields.INPUT, Maps.of("data", "post-recreate"),
				Fields.WAIT, CVMLong.create(10000)),
			RequestContext.of(ALICE_DID));
		fresh.awaitResult(10000);
		assertEquals(Status.COMPLETE, fresh.getStatus(),
			"recreated agent must process new work after deleting a wedged one");
	}

	// ========== #211 — tool failures recorded + visible in agent:context ==========

	/**
	 * A denied tool call must stay observable after the cycle: in the cycle
	 * record on the timeline entry (the call's {@code isError}), once as the
	 * provider-shaped tool result in the session conversation, and in
	 * {@code agent:context} when inspected with the sessionId. It must not also be copied into a synthetic
	 * system turn (#290).
	 */
	@Test
	public void testToolFailureRecordedAndVisibleInContext() {
		// toolllm calls covia_read once, then reports the tool result as
		// text. The scope grants no read on the target resource.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "tool-fail-agent",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/ops/llmagent/chat",
					Fields.TOOLS, Vectors.of("v/ops/covia/read"),
					Strings.create("llmOperation"), Strings.create("v/test/ops/toolllm"),
					Strings.create("caps"), Vectors.of(Maps.of(
						"with", Strings.create("v/ops/schema"),
						"can", Strings.create("invoke"))))
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "tool-fail-agent",
				Fields.MESSAGE, Strings.create("issue-334-read")),
			RequestContext.of(ALICE_DID));
		ACell chatResult = chatJob.awaitResult(10000);
		Blob sidHex = Ids.stored(RT.getIn(chatResult, Fields.SESSION_ID));
		assertNotNull(sidHex, "chat result must carry the sessionId");

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("tool-fail-agent");

		// 1. The cycle record carries the failed call: isError, the denial as its result
		ACell timelineEntry = agent.getTimeline().get(agent.getTimeline().count() - 1);
		AVector<ACell> inferences = RT.ensureVector(RT.getIn(timelineEntry, Fields.INFERENCES));
		assertNotNull(inferences, "timeline entry must record the cycle's inferences");
		ACell denied = RT.ensureVector(RT.getIn(inferences.get(0), Fields.CALLS)).get(0);
		assertEquals(CVMBool.TRUE, RT.getIn(denied, "isError"), "the call is recorded as failed: " + denied);
		assertTrue(RT.getIn(denied, Fields.RESULT).toString().contains("crud/read"),
			"the recorded failure must carry the denial: " + denied);
		// 2. Session conversation contains exactly one tool failure turn: the
		// provider-shaped result needed to keep the conversation valid.
		AMap<AString, ACell> session = agent.session(sidHex).getRecord();
		AVector<ACell> frames = RT.ensureVector(RT.getIn(session, Fields.FRAMES));
		assertNotNull(frames, "session must carry frames");
		AVector<ACell> conversation = covia.adapter.agent.GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
		int failureTurns = 0;
		for (long i = 0; i < conversation.count(); i++) {
			ACell turn = conversation.get(i);
			if (Agent.SOURCE_TOOL.equals(RT.getIn(turn, "source"))) {
				String content = String.valueOf(RT.getIn(turn, "content"));
				assertTrue(content.contains("crud/read"),
					"the failure turn must carry the denial: " + content);
				assertEquals(Strings.intern("tool"), RT.getIn(turn, "role"),
					"tool failures must not be duplicated as synthetic system turns");
				failureTurns++;
			}
		}
		assertEquals(1, failureTurns,
			"conversation must retain one provider-shaped tool failure result");

		// 3. agent:context with the sessionId renders the provider-shaped failure.
		Job contextJob = engine.jobs().invokeOperation(
			"v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "tool-fail-agent",
				Fields.SESSION_ID, sidHex),
			RequestContext.of(ALICE_DID));
		String rendered = String.valueOf(contextJob.awaitResult(5000));
		assertTrue(rendered.contains("crud/read"),
			"agent:context with sessionId must surface the failure turn: " + rendered);

		// Without a sessionId the synthetic fresh-transition render is
		// unchanged (no session data, no failure turn).
		Job freshContext = engine.jobs().invokeOperation(
			"v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, "tool-fail-agent"),
			RequestContext.of(ALICE_DID));
		String freshRendered = String.valueOf(freshContext.awaitResult(5000));
		assertFalse(freshRendered.contains("Error: Capability denied"),
			"the sessionless render must stay the synthetic fresh context");
	}

	@Test
	public void testRequestTimelineIncludesTaskResults() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "timeline-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "timeline-agent", Fields.INPUT, Maps.of("task", "audit"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		requestJob.awaitResult(5000);

		// Check the timeline
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("timeline-agent");
		AVector<ACell> timeline = agent.getTimeline();
		assertNotNull(timeline, "Timeline should exist");
		assertEquals(1, timeline.count(), "Should have one timeline entry");

		// Timeline entry should contain taskResults
		ACell entry = timeline.get(0);
		ACell taskResults = RT.getIn(entry, Fields.TASK_RESULTS);
		assertNotNull(taskResults, "Timeline entry should include taskResults");
	}

	@Test
	public void testMultipleRequestsProcessed() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "multi-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit two requests with wait
		Job req1 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "multi-agent", Fields.INPUT, Maps.of("n", "1"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));

		Job req2 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "multi-agent", Fields.INPUT, Maps.of("n", "2"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));

		// Both should complete eventually
		req1.awaitResult(5000);
		req2.awaitResult(5000);

		assertTrue(req1.isComplete(), "Request 1 should be complete");
		assertTrue(req2.isComplete(), "Request 2 should be complete");

		// All tasks should be cleared
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("multi-agent");
		assertEquals(0, agent.getTasks().count(), "All tasks should be cleared");
	}

	// ========== run loop — one task per cycle (Sub-stage 2.2) ==========

	/**
	 * Single-task case: the transition should receive a one-element tasks vector,
	 * recorded on the timeline entry.
	 */
	@SuppressWarnings("unchecked")
	@Test
	public void testSingleTaskTimelineHasOneTask() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "single-task-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job req = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "single-task-agent", Fields.INPUT, Maps.of("q", "one"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		req.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("single-task-agent");
		AVector<ACell> timeline = agent.getTimeline();
		assertEquals(1, timeline.count(), "Should produce exactly one cycle");

		AVector<ACell> tasksOnEntry = (AVector<ACell>) RT.getIn(timeline.get(0), Fields.TASKS);
		assertNotNull(tasksOnEntry, "Timeline entry should record the picked task");
		assertEquals(1, tasksOnEntry.count(), "Cycle should pick exactly one task");
	}

	/**
	 * Multi-task case: the run loop should fan tasks out across cycles.
	 * Two queued tasks → two timeline entries, each with a one-element tasks vector.
	 */
	@SuppressWarnings("unchecked")
	@Test
	public void testMultiTaskFansOutAcrossCycles() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "fanout-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job req1 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "fanout-agent", Fields.INPUT, Maps.of("n", "1"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		Job req2 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "fanout-agent", Fields.INPUT, Maps.of("n", "2"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));

		req1.awaitResult(5000);
		req2.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("fanout-agent");
		AVector<ACell> timeline = agent.getTimeline();

		// Each cycle that picks a task records a tasks vector. Cycles with no
		// task picked (e.g., a final inbox-only or wake-only cycle) omit it.
		long cyclesThatPickedATask = 0;
		for (long i = 0; i < timeline.count(); i++) {
			AVector<ACell> picked = (AVector<ACell>) RT.getIn(timeline.get(i), Fields.TASKS);
			if (picked == null || picked.count() == 0) continue;
			assertEquals(1, picked.count(),
				"Each cycle must pick at most one task — cycle " + i + " picked " + picked.count());
			cyclesThatPickedATask++;
		}
		assertEquals(2, cyclesThatPickedATask,
			"Two queued tasks must fan out across exactly two cycles");
		assertEquals(0, agent.getTasks().count(), "All tasks should be cleared");
	}

	// ========== lean transition contract (Sub-stage 3) ==========

	/**
	 * Lean transition returns {response, taskComplete}. Framework must
	 * synthesize a taskResults entry for the picked task so the calling Job
	 * receives the response as its output. Uses the in-suite taskcomplete op
	 * which is now itself written against the lean contract — this test
	 * verifies the full round trip including framework translation.
	 */
	@Test
	public void testLeanTransitionCompletesTask() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "lean-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell userPayload = Maps.of("q", "lean-please");
		Job req = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "lean-agent", Fields.INPUT, userPayload,
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		ACell envelope = req.awaitResult(5000);

		ACell output = RT.getIn(envelope, Fields.OUTPUT);
		assertNotNull(output, "Lean transition must produce output via framework synthesis");
		ACell completed = RT.getIn(output, Strings.create("completed"));
		assertEquals(userPayload, completed,
			"Lean transition's response.completed should echo newInput");
		assertEquals(Status.COMPLETE, RT.ensureString(RT.getIn(envelope, Fields.STATUS)));
	}

	// ========== Sub-stage 2.7c — agent:complete-task / agent:fail-task contract ==========

	/**
	 * Direct invocation of {@code agent:complete-task} without an enclosing
	 * cycle context (no agentId/taskId in RequestContext) must fail —
	 * callers cannot complete arbitrary tasks; the op only accepts the task
	 * the framework currently has in scope.
	 */
	@Test
	public void testCompleteTaskRejectsUnscopedCall() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/complete-task",
			Maps.of(Fields.RESULT, Strings.create("nope")),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(2000),
			"complete-task must reject calls without (agentId, taskId) scope");
		assertEquals(Status.FAILED, job.getStatus());
	}

	@Test
	public void testFailTaskRejectsUnscopedCall() {
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/fail-task",
			Maps.of(Fields.ERROR, Strings.create("oops")),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(2000),
			"fail-task must reject calls without (agentId, taskId) scope");
		assertEquals(Status.FAILED, job.getStatus());
	}

	/**
	 * Ordering invariant: a caller's {@code awaitResult} must observe the
	 * cycle's timeline write before returning. The venue op parks a deferred
	 * completion; the framework drains it after {@code mergeRunResult}, so
	 * the timeline is durable by the time the pending Job completes.
	 *
	 * <p>If this regresses, completion would race with the merge and the
	 * caller could see an empty timeline immediately after a successful
	 * task return — exactly the bug fixed in S2.7c‑2.</p>
	 */
	@Test
	public void testCallerSeesTimelineAfterAwait() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "ordering-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job req = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "ordering-agent",
				Fields.INPUT, Maps.of("q", "ordering"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		req.awaitResult(5000);

		// awaitResult returned — timeline MUST be visible at this point.
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("ordering-agent");
		AVector<ACell> timeline = agent.getTimeline();
		assertNotNull(timeline);
		assertEquals(1, timeline.count(),
			"Timeline entry must be persisted before awaitResult returns");
		ACell taskResults = RT.getIn(timeline.get(0), Fields.TASK_RESULTS);
		assertNotNull(taskResults, "Cycle must record taskResults from the deferred completion");
	}

	/**
	 * Envelope shape: a successful task completion produces a Job envelope
	 * with id/status/output, and the agent's task Index is empty afterward.
	 * Verifies the venue op cleans up state and the framework forwards the
	 * envelope unchanged to the caller.
	 */
	@Test
	public void testCompleteTaskEnvelopeShape() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "envelope-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job req = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "envelope-agent",
				Fields.INPUT, Maps.of("q", "envelope"),
				Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		ACell envelope = req.awaitResult(5000);

		assertEquals(Status.COMPLETE, RT.ensureString(RT.getIn(envelope, Fields.STATUS)));
		assertNotNull(RT.getIn(envelope, Fields.ID), "Envelope must carry the task/job id");
		assertNotNull(RT.getIn(envelope, Fields.OUTPUT), "Envelope must carry the task output");

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("envelope-agent");
		assertEquals(0, agent.getTasks().count(),
			"Venue op must remove the task entry from the agent's Index");
	}

	// ========== issue #71 — structural outputPath handoff ==========

	@Test
	public void testRequestWithoutOutputPathRetainsDirectOutput() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "direct-output-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell payload = Maps.of("chapter", "direct");
		ACell envelope = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "direct-output-agent", Fields.INPUT, payload),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(Maps.of("completed", payload), RT.getIn(envelope, Fields.OUTPUT));
		assertNull(RT.getIn(envelope, Fields.OUTPUT_PATH));
		assertNull(RT.getIn(envelope, Fields.BYTES));
	}

	@Test
	public void testOutputPathWritesResultAndReturnsReceipt() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "handoff-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell payload = Maps.of("chapter", "lossless", "lines", Vectors.of("a", "b"));
		ACell expected = Maps.of("completed", payload);
		AString path = Strings.create("w/pipeline/run-71/stage-1");
		ACell receipt = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "handoff-agent", Fields.INPUT, payload,
				Fields.OUTPUT_PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(Status.COMPLETE, RT.getIn(receipt, Fields.STATUS));
		assertEquals(path, RT.getIn(receipt, Fields.OUTPUT_PATH));
		assertEquals(CVMLong.create(Cells.storageSize(expected)), RT.getIn(receipt, Fields.BYTES));
		assertNull(RT.getIn(receipt, Fields.OUTPUT),
			"Receipt must not put the worker payload back in manager context");

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "exists"));
		assertEquals(expected, RT.getIn(read, Fields.VALUE),
			"Stored handoff must be byte-identical to the worker result");
	}

	@Test
	public void testThreeStageOutputPathPipelinePassesOnlyReceipts() {
		RequestContext owner = RequestContext.of(ALICE_DID);
		for (String id : new String[] {"pipeline-stage-1", "pipeline-stage-2", "pipeline-stage-3"}) {
			engine.jobs().invokeOperation(
				"v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id,
					Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
				owner).awaitResult(5000);
		}

		AString p1 = Strings.create("w/pipeline/run-71/three-stage/1");
		AString p2 = Strings.create("w/pipeline/run-71/three-stage/2");
		AString p3 = Strings.create("w/pipeline/run-71/three-stage/3");
		ACell seed = Maps.of("text", "verbatim \u2603 payload", "items", Vectors.of(1, 2, 3));

		ACell r1 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "pipeline-stage-1", Fields.INPUT, seed,
				Fields.OUTPUT_PATH, p1), owner).awaitResult(5000);
		ACell r2 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "pipeline-stage-2",
				Fields.INPUT, Maps.of("readPath", p1),
				Fields.OUTPUT_PATH, p2), owner).awaitResult(5000);
		ACell r3 = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "pipeline-stage-3",
				Fields.INPUT, Maps.of("readPath", p2),
				Fields.OUTPUT_PATH, p3), owner).awaitResult(5000);

		for (ACell receipt : new ACell[] {r1, r2, r3}) {
			assertNull(RT.getIn(receipt, Fields.OUTPUT),
				"Every manager-visible stage result must be a receipt only");
			assertNotNull(RT.getIn(receipt, Fields.OUTPUT_PATH));
		}

		ACell stage1 = RT.getIn(engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, p1), owner).awaitResult(5000), Fields.VALUE);
		ACell stage2 = RT.getIn(engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, p2), owner).awaitResult(5000), Fields.VALUE);
		ACell stage3 = RT.getIn(engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, p3), owner).awaitResult(5000), Fields.VALUE);
		assertEquals(Maps.of("completed", seed), stage1);
		assertEquals(Maps.of("completed", stage1), stage2,
			"Stage 2 must observe stage 1's exact stored cell");
		assertEquals(Maps.of("completed", stage2), stage3,
			"Stage 3 must observe stage 2's exact stored cell");
	}

	@Test
	public void testOutputPathDeferredCompletionPollsToReceipt() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "deferred-handoff-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell payload = Maps.of("stage", 2, Fields.DELAY, 150);
		AString path = Strings.create("w/pipeline/run-71/deferred");
		ACell snapshot = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "deferred-handoff-agent",
				Fields.INPUT, payload,
				Fields.OUTPUT_PATH, path,
				Fields.TIMEOUT, 0),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);

		AString snapshotStatus = RT.ensureString(RT.getIn(snapshot, Fields.STATUS));
		assertTrue(Status.PENDING.equals(snapshotStatus) || Status.STARTED.equals(snapshotStatus),
			"accepted request is queued or already picked: " + snapshot);
		Blob taskId = Job.parseID(RT.getIn(snapshot, Fields.ID));
		assertNotNull(taskId);
		Job task = engine.jobs().getJob(taskId);
		ACell receipt = task.awaitResult(5000);
		assertEquals(path, RT.getIn(receipt, Fields.OUTPUT_PATH));
		assertNull(RT.getIn(receipt, Fields.OUTPUT));

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(Maps.of("completed", payload), RT.getIn(read, Fields.VALUE));
	}

	@Test
	public void testOutputPathUsesRequestersExecutionScope() {
		Job parent = engine.jobs().invokeOperation(
			"v/test/ops/never", Maps.empty(), RequestContext.of(ALICE_DID));
		RequestContext scoped = RequestContext.of(ALICE_DID).withJobId(parent.getID());
		try {
			engine.jobs().invokeOperation(
				"v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, "scoped-handoff-agent",
					Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
				RequestContext.of(ALICE_DID)).awaitResult(5000);

			ACell payload = Maps.of("scope", "parent-job");
			ACell receipt = engine.jobs().invokeOperation(
				"v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, "scoped-handoff-agent",
					Fields.INPUT, payload,
					Fields.OUTPUT_PATH, "t/handoff"),
				scoped).awaitResult(5000);
			assertEquals(Strings.create("t/handoff"), RT.getIn(receipt, Fields.OUTPUT_PATH));

			ACell read = engine.jobs().invokeOperation(
				"v/ops/covia/read", Maps.of(Fields.PATH, "t/handoff"), scoped)
				.awaitResult(5000);
			assertEquals(Maps.of("completed", payload), RT.getIn(read, Fields.VALUE));
		} finally {
			parent.cancel();
		}
	}

	@Test
	public void testOutputPathInTheRequestsOwnScratchIsRefused() {
		String agentId = "own-scratch-agent";
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Made in no other job's scope, the request has only its own scratch for
		// t/, and that ends with the request: the result could never be read
		Job request = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.INPUT, Maps.of("q", "nowhere"),
				Fields.OUTPUT_PATH, "t/handoff"),
			RequestContext.of(ALICE_DID));

		assertThrows(covia.exception.JobFailedException.class, () -> request.awaitResult(5000));
		assertEquals(AgentAdapter.OUTPUT_PATH_OWN_SCRATCH, request.getErrorMessage());
		var tasks = engine.getVenueState().users().user(ALICE_DID).agent(agentId).getTasks();
		assertTrue(tasks == null || !tasks.containsKey(request.getID()), "the agent was given no task");
	}

	@Test
	public void testOutputPathDeniedByCapturedManagerCapsWritesNothing() {
		String agentId = "capped-handoff-agent";
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		RequestContext capped = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops/agent/request"), Strings.create("invoke")),
			Capability.create(Strings.create("g/" + agentId), Abilities.AGENT_REQUEST)));
		AString path = Strings.create("w/pipeline/run-71/denied");
		Job request = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.INPUT, Maps.of("q", "denied"),
				Fields.OUTPUT_PATH, path),
			capped);

		assertThrows(covia.exception.JobFailedException.class, () -> request.awaitResult(5000));
		assertTrue(request.getErrorMessage().contains("crud/write"),
			"Failure should identify the missing destination authority");

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"));

		// The refusal fails only the request: the cycle that resolved the task
		// committed with it, and the task has left the agent.
		Agent worker = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
		assertNull(worker.getTasks().get(request.getID()));
		assertTrue(worker.getResolved().isEmpty());
		AVector<ACell> timeline = worker.getTimeline();
		assertEquals(Status.COMPLETE, RT.getIn(timeline.get(timeline.count() - 1), Fields.TASK_RESULTS,
			request.getID(), Fields.STATUS), "the agent's own outcome is recorded");
	}

	/** A request cancelled after its task is resolved, before the merge, writes nothing. */
	@Test
	public void testOutputPathCancelledBeforeTheMergeWritesNothing() throws Exception {
		String agentId = "cancelled-before-merge";
		String gateName = "cancel-before-merge-" + System.nanoTime();
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/step", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		AString path = Strings.create("w/pipeline/run-71/cancelled-before-merge");
		Agent worker = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
			Job request = engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, agentId,
					Fields.INPUT, Strings.create("complete hold:" + gateName),
					Fields.OUTPUT_PATH, path),
				RequestContext.of(ALICE_DID));
			assertTrue(gate.awaitEntered(10, java.util.concurrent.TimeUnit.SECONDS));
			assertNotNull(worker.getResolved().get(request.getID()), "resolved, not yet merged");
			// Watching first: the cancel stops the turn, which may end before the gate opens
			try (AgentWatch watch = AgentWatch.open(engine, ALICE_DID, agentId)) {
				request.cancel();
				gate.release();
				watch.awaitCycles(1);
			}
			assertEquals(Status.CANCELLED, request.getStatus());
			assertTrue(worker.getResolved().isEmpty());
		}
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"));
	}

	@Test
	public void testHandoffConsumerNeedsReadAuthority() {
		AString path = Strings.create("w/pipeline/run-71/consumer-cap");
		ACell value = Maps.of("exact", Vectors.of("one", "two"));
		engine.jobs().invokeOperation(
			"v/ops/covia/write", Maps.of(Fields.PATH, path, Fields.VALUE, value),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell invokeRead = Capability.create(
			Strings.create("v/ops/covia/read"), Strings.create("invoke"));
		RequestContext denied = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			invokeRead,
			Capability.create(Strings.create("w/elsewhere"), Strings.create("crud/read"))));
		Job deniedRead = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path), denied);
		assertThrows(covia.exception.JobFailedException.class, () -> deniedRead.awaitResult(5000));

		RequestContext allowed = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			invokeRead,
			Capability.create(path, Strings.create("crud/read"))));
		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path), allowed).awaitResult(5000);
		assertEquals(value, RT.getIn(read, Fields.VALUE));
	}

	@Test
	public void testOutputPathFailureWritesNothing() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "failed-handoff-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/error", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AString path = Strings.create("w/pipeline/run-71/failed");
		Job request = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "failed-handoff-agent",
				Fields.INPUT, Maps.of("q", "fail"),
				Fields.OUTPUT_PATH, path),
			RequestContext.of(ALICE_DID));
		assertThrows(covia.exception.JobFailedException.class, () -> request.awaitResult(5000));

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"));
	}

	@Test
	public void testOutputPathCancellationWritesNothing() {
		String agentId = "cancelled-handoff-agent";
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		AString path = Strings.create("w/pipeline/run-71/cancelled");
		Job request = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.INPUT, Maps.of("q", "cancel"),
				Fields.OUTPUT_PATH, path),
			RequestContext.of(ALICE_DID));

		engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, agentId,
				Fields.TASK_ID, request.getID().toHexString()),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(Status.CANCELLED, request.getStatus());

		ACell read = engine.jobs().invokeOperation(
			"v/ops/covia/read", Maps.of(Fields.PATH, path),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(read, "exists"));

		engine.jobs().invokeOperation(
			"v/ops/agent/suspend", Maps.of(Fields.AGENT_ID, agentId),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
	}

	// ========== agent:request — sync/async consistency ==========

	@Test
	public void testRequestSyncViaAwaitResult() {
		// The standard sync pattern: invokeOperation + awaitResult.
		// No 'wait' param needed — the Job lifecycle handles blocking.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "sync-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "sync-agent", Fields.INPUT, Maps.of("q", "test")),
			RequestContext.of(ALICE_DID));

		// The sync pattern: await the task Job and use its result. The request
		// returns a Job the agent completes asynchronously, so awaitResult is the
		// synchronisation point — it returns only once the job is COMPLETE,
		// regardless of how quickly the agent ran. Asserting an intermediate
		// "not finished" state here would be a timing assumption.
		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		assertTrue(job.isComplete());

		// Output is the task result
		ACell output = RT.getIn(result, Fields.OUTPUT);
		assertNotNull(output, "Sync result should contain task output");
	}

	@Test
	public void testRequestAsyncViaPoll() {
		// The standard async pattern: invokeOperation, return immediately, poll later.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "poll-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "poll-agent", Fields.INPUT, Maps.of("q", "poll")),
			RequestContext.of(ALICE_DID));

		// The async pattern: the request returns immediately with a pollable task
		// Job. The agent runs asynchronously, so the job is legitimately either
		// PENDING (queued), STARTED (picked), or already COMPLETE — a caller must
		// handle all three rather than assume one. Assert only that we got a pollable
		// job in a valid state.
		AString status = job.getStatus();
		assertTrue(Status.PENDING.equals(status) || Status.STARTED.equals(status)
				|| Status.COMPLETE.equals(status),
			"Async request should return a queued, started or complete job, was: " + status);

		// Poll to completion, then read the output — the normal async retrieval path.
		job.awaitResult(5000);
		assertTrue(job.isComplete(), "Job should be complete after agent processes the task");

		// Can retrieve the result via getOutput after polling
		ACell output = job.getOutput();
		assertNotNull(output, "Polling should retrieve the output");
	}

	// ========== issue #57: async + poll delegation (tool-loop path) ==========

	/**
	 * agent:request via invokeInternal (LLM tool-loop path) — helper completes
	 * fast, result returned inline before the 5s default timeout elapses.
	 */
	@Test
	public void testRequestViaToolLoopReturnsResultWhenFast() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "fast-helper",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell result = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "fast-helper", Fields.INPUT, Maps.of("q", "fast")),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);

		assertNotNull(result, "Fast helper should return a full result inline");
		// Full result is the taskcomplete adapter's echoed task output — not a STARTED snapshot
		assertNotEquals(Status.STARTED, RT.getIn(result, Fields.STATUS),
			"Fast completion should not surface as a STARTED snapshot");
	}

	/**
	 * agent:request via invokeInternal with short timeout against a helper that
	 * never completes — returns an unfinished snapshot (not error) so the LLM can
	 * poll via grid:jobResult.
	 */
	@Test
	public void testRequestViaToolLoopReturnsSnapshotOnTimeout() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "slow-helper",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell result = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "slow-helper",
				Fields.INPUT, Maps.of("q", "slow"),
				Fields.TIMEOUT, CVMLong.create(100)),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);

		assertNotNull(result, "Should return a snapshot on timeout, not error");
		assertInstanceOf(Blob.class, RT.getIn(result, Fields.ID), "Snapshot should carry the task Job id for polling");
		assertEquals(Strings.create("slow-helper"), RT.getIn(result, Fields.AGENT_ID));
		assertNotNull(RT.getIn(result, Fields.STATUS), "Snapshot should carry a status for polling");
		assertFalse(Job.isFinished(RT.ensureMap(result)), "the helper has not answered, so its status is one to poll on");
	}

	/**
	 * agent:request with timeout=0 — pure async: snapshot returned immediately
	 * without waiting on the task.
	 */
	@Test
	public void testRequestViaToolLoopAsyncZeroTimeout() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "async-helper",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		long start = System.nanoTime();
		ACell result = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "async-helper",
				Fields.INPUT, Maps.of("q", "async"),
				Fields.TIMEOUT, CVMLong.create(0)),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
		long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

		assertTrue(elapsedMs < 500, "timeout=0 should return immediately, took " + elapsedMs + "ms");
		AString status = RT.ensureString(RT.getIn(result, Fields.STATUS));
		assertTrue(Status.PENDING.equals(status) || Status.STARTED.equals(status),
			"accepted request is queued or already picked: " + result);
		assertNotNull(RT.getIn(result, Fields.ID), "Async response must carry Job id");
	}

	/**
	 * grid:jobResult with timeout on a never-completing task — the tool errors
	 * rather than returning a STARTED snapshot. Distinct semantics from
	 * agent:request: callers of grid:jobResult want a result.
	 */
	@Test
	public void testGridJobResultTimesOutWithError() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "grid-helper",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit async via agent:request (timeout=0 → snapshot immediately)
		ACell snap = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "grid-helper",
				Fields.INPUT, Maps.of("q", "x"),
				Fields.TIMEOUT, CVMLong.create(0)),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
		Blob taskId = assertInstanceOf(Blob.class, RT.getIn(snap, Fields.ID));

		// Poll via grid:jobResult with a short timeout — must error, not return snapshot
		java.util.concurrent.CompletableFuture<ACell> f = engine.jobs().invokeInternal(
			"v/ops/grid/job-result",
			Maps.of(Fields.ID, taskId, Fields.TIMEOUT, CVMLong.create(100)),
			RequestContext.of(ALICE_DID));

		try {
			f.get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
			fail("grid:jobResult should error on timeout when caller wanted a result");
		} catch (java.util.concurrent.ExecutionException e) {
			Throwable cause = e.getCause();
			assertTrue(cause instanceof covia.exception.UnavailableException,
				"a caller's wait that runs out is an expected failure, got: " + cause);
		}
	}

	/**
	 * Full async+poll delegation pattern (issue #57 fix). Caller submits a
	 * request with a short timeout, gets a STARTED snapshot, then waits on
	 * the task via grid:jobResult and receives the agent's final result.
	 */
	@Test
	public void testAsyncDelegationPattern() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "delegate-helper",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Step 1: submit with timeout=0 to force async return
		ACell snap = engine.jobs().invokeInternal(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "delegate-helper",
				Fields.INPUT, Maps.of("task", "delegate"),
				Fields.TIMEOUT, CVMLong.create(0)),
			RequestContext.of(ALICE_DID)).get(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
		Blob taskId = assertInstanceOf(Blob.class, RT.getIn(snap, Fields.ID), "Async submit returns a task id");

		// Step 2: poll via grid:jobResult with generous timeout
		ACell result = engine.jobs().invokeInternal(
			"v/ops/grid/job-result",
			Maps.of(Fields.ID, taskId, Fields.TIMEOUT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID)).get(10_000, java.util.concurrent.TimeUnit.MILLISECONDS);

		assertNotNull(result, "Poll should retrieve the delegated task's result");
	}

	// ========== session minting (Stage 1) ==========

	@Test
	public void testMessageMintsSession() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "session-msg"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "session-msg", Fields.MESSAGE, "hi"),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		Blob sid = assertInstanceOf(Blob.class, RT.getIn(result, Fields.SESSION_ID),
			"Message response should carry the minted session's id");
		assertEquals(16, sid.count(), "a session id is 16 bytes");

		// Session record created lazily
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("session-msg");
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		assertNotNull(session, "Session record should be created");
		assertNotNull(session.get(Strings.intern("c")));
		assertNotNull(session.get(Agent.KEY_FRAMES));
		assertNotNull(session.get(Strings.intern("pending")));
		assertNotNull(session.get(Strings.intern("meta")));
	}

	@Test
	public void testMessageReusesProvidedSession() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "session-reuse"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// First call mints a sid
		Job first = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "session-reuse", Fields.MESSAGE, "one"),
			RequestContext.of(ALICE_DID));
		Blob sid = Ids.stored(RT.getIn(first.awaitResult(5000), Fields.SESSION_ID));
		assertNotNull(sid);

		// Second call with same sid — echoed back, no new session created
		Job second = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "session-reuse", Fields.MESSAGE, "two",
				Fields.SESSION_ID, sid),
			RequestContext.of(ALICE_DID));
		ACell result2 = second.awaitResult(5000);
		assertEquals(sid, RT.getIn(result2, Fields.SESSION_ID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("session-reuse");
		assertEquals(1, agent.getSessions().count(),
			"Reusing an existing sid must not create a second session");
	}

	@Test
	public void testRequestMintsSessionAndAttachesToTaskRow() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "session-req",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Submit async so we can inspect the task row while it's still pending
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "session-req", Fields.INPUT, Maps.of("q", "hello")),
			RequestContext.of(ALICE_DID));

		// Job is still pending (never completes) — inspect the task row
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("session-req");
		assertEquals(1, agent.getTasks().count(), "Task should be queued");
		// Take the only task row and assert it carries a sessionId
		var entry = agent.getTasks().entrySet().iterator().next();
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> row = (AMap<AString, ACell>) entry.getValue();
		Blob taskSid = Task.sessionId(row);
		assertNotNull(taskSid, "Task row should record the session it belongs to");

		// And the session itself exists
		assertNotNull(agent.session(taskSid).getRecord(), "Session record should be created");

		// Clean up: cancel the task so the test doesn't leave a running loop
		job.cancel();
	}

	@Test
	public void testRequestResponseEnvelopeCarriesSessionId() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "session-env",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "session-env", Fields.INPUT, Maps.of("q", "ping")),
			RequestContext.of(ALICE_DID));

		ACell result = job.awaitResult(5000);
		assertNotNull(RT.getIn(result, Fields.SESSION_ID));
		assertEquals(job.getData().get(Fields.SESSION_ID), RT.getIn(result, Fields.SESSION_ID),
			"Completed request envelope must include its sessionId");
	}

	/** Trigger never creates a session: with no sessionId supplied, none is
	 *  minted and the response carries no sessionId. */
	@Test
	public void testTriggerDoesNotMintSession() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "session-trig",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/trigger",
			Maps.of(Fields.AGENT_ID, "session-trig", Fields.WAIT, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		Blob sid = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		assertNull(sid, "Trigger must not mint or return a session when none was supplied");

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("session-trig");
		assertEquals(0, agent.getSessions().count(), "Trigger must create no session");
	}

	@Test
	public void testInvalidSessionIdFails() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "session-bad"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "session-bad", Fields.MESSAGE, "hi",
				Fields.SESSION_ID, "not-hex-zz"),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("Should fail for malformed sessionId");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
		}
	}

	// ========== agent:query ==========

	@Test
	public void testQueryAgent() {
		// Create an agent with config and state
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "query-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo"),
				Agent.KEY_STATE, Maps.of("counter", 0)
			),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Query it
		Job queryJob = engine.jobs().invokeOperation(
			"v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "query-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = queryJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("query-agent"), RT.getIn(result, Fields.AGENT_ID));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));
		assertNotNull(RT.getIn(result, Agent.KEY_CONFIG));
		// Summary returns timelineLength and tasks count, not full state
		assertNotNull(RT.getIn(result, Strings.intern("timelineLength")));
	}

	@Test
	public void testQueryNonExistentAgent() {
		Job queryJob = engine.jobs().invokeOperation(
			"v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "ghost"),
			RequestContext.of(ALICE_DID));
		try {
			queryJob.awaitResult(5000);
			fail("Should fail for non-existent agent");
		} catch (Exception e) {
			assertEquals(Status.FAILED, queryJob.getStatus());
		}
	}

	@Test
	public void testQueryTerminatedAgent() {
		// Create and terminate an agent
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "term-query"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		user.agent("term-query").setStatus(Agent.TERMINATED);

		// Query should still work — you can read terminated agents
		Job queryJob = engine.jobs().invokeOperation(
			"v/ops/agent/info",
			Maps.of(Fields.AGENT_ID, "term-query"),
			RequestContext.of(ALICE_DID));
		ACell result = queryJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.TERMINATED, RT.getIn(result, Fields.STATUS));
	}

	// ========== agent:list ==========

	@Test
	public void testAwaitingSummaryTracksPendingJobStatusesWithoutChangingAgentState() {
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		AString id = Strings.create("awaiting");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			id, Maps.empty(), null);
		TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			Strings.create("idle"), Maps.empty(), null);
		TestAgents.ensure(engine.getVenueState().users().ensure(BOB_DID), id, Maps.empty(), null);
		RequestContext ctx = RequestContext.ofAgent(ALICE_DID, id);
		Job input = engine.jobs().invokeOperation("v/test/ops/chat", Maps.empty(), ctx);
		Job auth = engine.jobs().invokeOperation("v/test/ops/never", Maps.empty(), ctx);
		Job otherUser = engine.jobs().invokeOperation("v/test/ops/chat", Maps.empty(),
			RequestContext.ofAgent(BOB_DID, id));
		Job owner = engine.jobs().invokeOperation("v/test/ops/chat", Maps.empty(),
			RequestContext.of(ALICE_DID));
		try {
			agent.addPending(input.getID(), Maps.empty());
			agent.addPending(auth.getID(), Maps.empty());
			engine.getVenueState().users().user(BOB_DID).agent(id)
				.addPending(otherUser.getID(), Maps.empty());
			AMap<AString, ACell> before = agent.getRecord();
			assertAwaiting(id, 1, 0);
			auth.setStatus(Status.AUTH_REQUIRED);
			assertAwaiting(id, 1, 1);
			assertAwaiting(Strings.create("idle"), 0, 0);
			assertEquals(Maps.of(Fields.INPUT, 1, Fields.AUTH, 0),
				adapter.agentInfo(RequestContext.of(BOB_DID), id).get(Fields.AWAITING));

			input.setStatus(Status.STARTED);
			assertAwaiting(id, 0, 1);
			input.setStatus(Status.INPUT_REQUIRED);
			assertAwaiting(id, 1, 1);
			input.completeWith(Maps.empty());
			assertAwaiting(id, 0, 1);
			auth.cancel();
			assertAwaiting(id, 0, 0);
			assertEquals(before, agent.getRecord(), "summaries must not persist derived state");
		} finally {
			input.cancel();
			auth.cancel();
			otherUser.cancel();
			owner.cancel();
		}
	}

	private void assertAwaiting(AString id, long input, long auth) {
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AMap<AString, ACell> expected = Maps.of(Fields.INPUT, input, Fields.AUTH, auth);
		assertEquals(expected, adapter.agentInfo(ctx, id).get(Fields.AWAITING));
		AVector<ACell> roster = RT.ensureVector(RT.getIn(adapter.listAgents(ctx, false, true), "agents"));
		ACell entry = null;
		for (ACell candidate : roster) {
			if (id.equals(RT.getIn(candidate, Fields.AGENT_ID))) entry = candidate;
		}
		assertNotNull(entry);
		assertEquals(expected, RT.getIn(entry, Fields.AWAITING));
		assertEquals(Agent.SLEEPING, RT.getIn(entry, Fields.STATUS),
			"attention counts are independent of lifecycle status");
	}

	@Test
	public void testListAgentsEmpty() {
		// New user with no agents
		Job listJob = engine.jobs().invokeOperation(
			"v/ops/agent/list", Maps.empty(), RequestContext.of(BOB_DID));
		ACell result = listJob.awaitResult(5000);

		assertNotNull(result);
		ACell agents = RT.getIn(result, "agents");
		assertNotNull(agents);
		assertTrue(agents instanceof AVector);
		assertEquals(0, ((AVector<?>) agents).count());
	}

	@Test
	public void testListAgents() {
		// Create two agents
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "agent-a"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "agent-b"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job listJob = engine.jobs().invokeOperation(
			"v/ops/agent/list", Maps.empty(), RequestContext.of(ALICE_DID));
		ACell result = listJob.awaitResult(5000);

		ACell agents = RT.getIn(result, "agents");
		assertTrue(agents instanceof AVector);
		assertEquals(2, ((AVector<?>) agents).count());

		// Each entry should have agentId, status, tasks count
		@SuppressWarnings("unchecked")
		AVector<ACell> agentList = (AVector<ACell>) agents;
		for (long i = 0; i < agentList.count(); i++) {
			ACell entry = agentList.get(i);
			assertNotNull(RT.getIn(entry, Fields.AGENT_ID));
			assertEquals(Agent.SLEEPING, RT.getIn(entry, Fields.STATUS));
			assertNotNull(RT.getIn(entry, Fields.TASKS));
		}
	}

	@Test
	public void testListAgentsIsolation() {
		// Alice's agents should not appear in Bob's list
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "alice-only"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job bobList = engine.jobs().invokeOperation(
			"v/ops/agent/list", Maps.empty(), RequestContext.of(BOB_DID));
		ACell result = bobList.awaitResult(5000);

		ACell agents = RT.getIn(result, "agents");
		assertEquals(0, ((AVector<?>) agents).count());
	}

	// ========== agent:delete ==========

	@Test
	public void testDeleteAgent() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job delJob = engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "del-agent"),
			RequestContext.of(ALICE_DID));
		ACell result = delJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Agent.TERMINATED, RT.getIn(result, Fields.STATUS));

		// Record still exists with TERMINATED status
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("del-agent");
		assertNotNull(agent, "Agent record should still exist");
		assertEquals(Agent.TERMINATED, agent.getStatus());
	}

	@Test
	public void testDeleteAgentWithRemove() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rem-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job delJob = engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "rem-agent", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		ACell result = delJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.REMOVED));

		// Record should be gone
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("rem-agent");
		assertNull(agent, "Agent record should be removed");
		// Gone, not a key left holding null: a raw listing of g/ no longer names it.
		assertFalse(user.agents().containsKey(Strings.create("rem-agent")), "no key left behind in g/");
		ACell listed = engine.jobs().invokeOperation("v/ops/covia/list", Maps.of(Fields.PATH, "g"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertFalse(String.valueOf(RT.getIn(listed, "keys")).contains("rem-agent"), "covia:list of g/: " + listed);
	}

	@Test
	public void testRemoveClearsAnEntryAnOlderDeleteLeftHoldingNothing() {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "stale-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		User user = engine.getVenueState().users().user(ALICE_DID);
		// What deleting did before it removed the key: null written at g/<id>.
		user.cursor().path(covia.lattice.Namespace.G, Strings.create("stale-agent")).set(null);
		assertTrue(user.agents().containsKey(Strings.create("stale-agent")));

		assertThrows(Exception.class, () -> engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "stale-agent"), RequestContext.of(ALICE_DID)).awaitResult(5000),
			"without remove there is no agent to terminate");
		assertTrue(user.agents().containsKey(Strings.create("stale-agent")), "so nothing changes");

		ACell removed = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "stale-agent", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(removed, Fields.REMOVED));
		assertFalse(user.agents().containsKey(Strings.create("stale-agent")), "the empty entry is gone");
	}

	@Test
	public void testDeleteExactAgentListInOneJob() {
		for (String id : new String[] {"batch-a", "batch-b", "batch-c"}) {
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id), RequestContext.of(ALICE_DID)).awaitResult(5000);
		}

		ACell result = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("batch-a", "batch-b", "batch-c")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(3L, RT.ensureLong(RT.getIn(result, Fields.TOTAL)).longValue());
		AVector<?> deleted = RT.ensureVector(RT.getIn(result, "agents"));
		assertEquals(3L, deleted.count());
		User user = engine.getVenueState().users().user(ALICE_DID);
		for (String id : new String[] {"batch-a", "batch-b", "batch-c"}) {
			assertEquals(Agent.TERMINATED, user.agent(id).getStatus());
		}
	}

	@Test
	public void testBatchRemoveCleansAlreadyTerminatedAgentForEtchGc() {
		for (String id : new String[] {"batch-old", "batch-live"}) {
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id), RequestContext.of(ALICE_DID)).awaitResult(5000);
		}
		engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "batch-old"), RequestContext.of(ALICE_DID)).awaitResult(5000);

		ACell result = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("batch-old", "batch-live"),
				Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(2L, RT.ensureLong(RT.getIn(result, Fields.TOTAL)).longValue());
		User user = engine.getVenueState().users().user(ALICE_DID);
		assertNull(user.agent("batch-old"));
		assertNull(user.agent("batch-live"));
	}

	@Test
	public void testBatchDeletePreflightPreventsPartialMutation() {
		for (String id : new String[] {"preflight-a", "preflight-b"}) {
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id), RequestContext.of(ALICE_DID)).awaitResult(5000);
		}

		Job delete = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("preflight-a", "missing", "preflight-b"),
				Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> delete.awaitResult(5000));

		User user = engine.getVenueState().users().user(ALICE_DID);
		assertEquals(Agent.SLEEPING, user.agent("preflight-a").getStatus());
		assertEquals(Agent.SLEEPING, user.agent("preflight-b").getStatus());
	}

	@Test
	public void testBatchDeleteRejectsAmbiguousAndDuplicateInputs() {
		Job both = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "one", "agentIds", Vectors.of("two")),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> both.awaitResult(5000));

		Job duplicate = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("same", "same")),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> duplicate.awaitResult(5000));

		// An id and the agent's DID name one target, so the list is refused and nothing is deleted
		TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID), "forms-same", Maps.empty(), null);
		Job sameAgent = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of(Strings.create("forms-same"),
				Principals.agentDID(ALICE_DID, Strings.create("forms-same")))),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> sameAgent.awaitResult(5000));
		assertEquals(Agent.SLEEPING, engine.getVenueState().users().user(ALICE_DID).agent("forms-same").getStatus());

		Job empty = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.empty()), RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> empty.awaitResult(5000));

		Job nonString = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("valid", CVMLong.ONE)),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> nonString.awaitResult(5000));
	}

	@Test
	public void testBatchDeleteRequiresAuthorityForEveryAgent() {
		for (String id : new String[] {"cap-batch-a", "cap-batch-b"}) {
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, id), RequestContext.of(ALICE_DID)).awaitResult(5000);
		}
		RequestContext onlyA = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Capability.create(Strings.create("g/cap-batch-a"), Abilities.AGENT_WRITE)));

		Job denied = engine.jobs().invokeOperation("v/ops/agent/delete",
			Maps.of("agentIds", Vectors.of("cap-batch-a", "cap-batch-b"),
				Fields.REMOVE, CVMBool.TRUE), onlyA);
		assertThrows(Exception.class, () -> denied.awaitResult(5000));

		User user = engine.getVenueState().users().user(ALICE_DID);
		assertNotNull(user.agent("cap-batch-a"), "capability preflight must prevent partial deletion");
		assertNotNull(user.agent("cap-batch-b"), "ungranted agent must remain untouched");
	}

	@Test
	public void testDeleteThenRecreate() {
		// Delete without remove — name is blocked
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "reuse-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "reuse-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Logical deletion preserves the record and therefore reserves the name.
		Job job2 = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "reuse-agent"),
			RequestContext.of(ALICE_DID));
		try {
			job2.awaitResult(5000);
			fail("a TERMINATED record must still block exclusive create");
		} catch (covia.exception.JobFailedException expected) {
			assertFalse(job2.getErrorMessage().isBlank());
		}
	}

	@Test
	public void testDeleteWithRemoveThenRecreate() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "clean-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Delete with remove
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "clean-agent", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Physical removal frees the name for a new create.
		Job job2 = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "clean-agent"),
			RequestContext.of(ALICE_DID));
		ACell result2 = job2.awaitResult(5000);
		assertNull(RT.getIn(result2, Fields.CREATED));
		assertEquals(Agent.SLEEPING, RT.getIn(result2, Fields.STATUS));
	}

	// ========== explicit delete + recreate ==========

	@Test
	public void testRemoveTerminatedThenRecreate() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "ow-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Terminate it
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "ow-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// A logical delete reserves the name; remove it explicitly before reuse.
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "ow-agent", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "ow-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete")),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNull(RT.getIn(result, Fields.CREATED));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		// Config should be the new one
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("ow-agent");
		AMap<AString, ACell> config = agent.getConfig();
		assertEquals(Strings.create("v/test/ops/taskcomplete"), config.get(Fields.OPERATION));
	}

	@Test
	public void testRemoveSleepingThenRecreateClearsRecord() {
		// Create a SLEEPING agent with old-only config and runtime state. Explicit
		// removal must discard all of it; agent:update owns merge semantics.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "live-ow",
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, "v/test/ops/echo",
					"oldOnly", "must disappear")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Seed session state so replacement-vs-update is observable.
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent pre = user.agent("live-ow");
		Blob owSid = Blob.fromHex("abab0001abab0001abab0001abab0001");
		pre.sessions().create(owSid, ALICE_DID, null);
		pre.session(owSid).appendPending(Strings.create("hello"));

		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "live-ow", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Create a fresh agent in the now-empty slot.
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "live-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete")),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);

		assertNull(RT.getIn(result, Fields.CREATED));
		assertNull(RT.getIn(result, Fields.UPDATED));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		// Config and runtime record are replacements, not shallow merges.
		Agent post = user.agent("live-ow");
		assertEquals(Strings.create("v/test/ops/taskcomplete"), post.getConfig().get(Fields.OPERATION));
		assertNull(post.getConfig().get(Strings.create("oldOnly")));
		assertFalse(post.sessions().hasPending(), "replacement must discard old session work");
		assertNull(post.session(owSid).getRecord(), "replacement must discard old sessions");
		assertEquals(0, post.getTimeline().count());
	}

	@Test
	public void testRemoveSuspendedThenRecreateWithNewConfig() {
		// Reproduce #237: the old provider setup is broken, so the agent cannot
		// continue and is suspended, its request still waiting.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "susp-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat",
					"llmOperation", "v/test/ops/failllm", "model", "setup", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job waitingRequest = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "susp-ow",
				Fields.INPUT, Maps.of("q", "fail on old provider")),
			RequestContext.of(ALICE_DID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent suspended = user.agent("susp-ow");
		AgentWatch.awaitTimeline(engine, ALICE_DID, suspended, 1);
		assertEquals(Agent.SUSPENDED, awaitFinished(suspended));
		assertNotNull(suspended.getError());
		assertFalse(waitingRequest.isFinished(), "a suspended agent keeps its queue");
		assertEquals(1, suspended.getTimeline().count(), "failed transition should remain in history");

		// Remove the failed record, which fails the work it held, then create a
		// clean replacement.
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "susp-ow", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertThrows(covia.exception.JobFailedException.class, () -> waitingRequest.awaitResult(5000));

		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "susp-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertNull(RT.getIn(result, Fields.CREATED));
		assertNull(RT.getIn(result, Fields.UPDATED));
		assertEquals(Agent.SLEEPING, RT.getIn(result, Fields.STATUS));

		Agent post = user.agent("susp-ow");
		assertEquals(Strings.create("v/test/ops/taskcomplete"), post.getConfig().get(Fields.OPERATION));
		assertEquals(Agent.SLEEPING, post.getStatus());
		assertNull(post.getError(), "replacement must clear the stale provider error");
		assertEquals(0, post.getTimeline().count(),
			"delete + create must replace the old runtime record and timeline");

		// A new request must execute the replacement operation. Replaying the old
		// error transition here is the original #237 failure mode.
		ACell recovered = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "susp-ow",
				Fields.INPUT, Maps.of("q", "use new provider"),
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertNotNull(RT.getIn(recovered, Fields.OUTPUT, "completed"),
			"request must run through the replacement taskcomplete operation");
		awaitFinished(post);
		assertEquals(Agent.SLEEPING, post.getStatus());
		assertEquals(1, post.getTimeline().count());
	}

	@Test
	public void testRemoveRunningThenRecreate() throws Exception {
		// A never-completing transition makes halt-before-replace observable.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "run-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job stuck = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "run-ow", Fields.INPUT, Maps.of("q", "never")),
			RequestContext.of(ALICE_DID));

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent old = user.agent("run-ow");
		AgentWatch.awaitAgent(engine, ALICE_DID, old, "RUNNING", a -> Agent.RUNNING.equals(observableStatus(a)));
		assertEquals(Agent.RUNNING, observableStatus(old));
		assertEquals(Agent.RUNNING, old.getStatus());
		TestEngine.awaitJob(stuck, j -> Status.STARTED.equals(j.getStatus()), 10_000,
			() -> "request job did not enter STARTED");

		// Config and state changes land on the record now and apply to future
		// transitions; the never-completing transition keeps the snapshot it
		// fired with, and the result says a run is in flight.
		ACell updated = engine.jobs().invokeOperation(
			"v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "run-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete"),
				Agent.KEY_STATE, Maps.of("external", CVMLong.ONE)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(updated, "running"));
		assertEquals(Strings.create("v/test/ops/taskcomplete"),
			old.getConfig().get(Fields.OPERATION));
		assertEquals(CVMLong.ONE, RT.getIn(old.getState(), "external"));
		assertEquals(Agent.RUNNING, observableStatus(old), "the started transition is unaffected");

		// Delete halts and settles the old loop before a replacement is created.
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "run-ow", Fields.REMOVE, CVMBool.TRUE),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "run-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)),
			RequestContext.of(ALICE_DID));
		ACell replaced = job.awaitResult(5000);
		assertNull(RT.getIn(replaced, Fields.CREATED));
		assertNull(RT.getIn(replaced, Fields.UPDATED));
		assertEquals(Agent.SLEEPING, RT.getIn(replaced, Fields.STATUS));
		try {
			stuck.awaitResult(5000);
			fail("overwritten agent's active request must fail");
		} catch (covia.exception.JobFailedException expected) {
			// expected
		}
		assertFalse(stuck.getErrorMessage().isBlank());

		Agent fresh = user.agent("run-ow");
		assertEquals(Strings.create("v/test/ops/taskcomplete"),
			fresh.getConfig().get(Fields.OPERATION));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, "run-ow", Fields.INPUT, Maps.of("q", "fresh"),
				Fields.WAIT, CVMLong.create(5000)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertNotNull(RT.getIn(result, Fields.OUTPUT, "completed"));
	}

	@Test
	public void testCreateExistingDoesNotChangeConfig() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Exclusive create fails and leaves the original untouched.
		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-ow",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete")),
			RequestContext.of(ALICE_DID));
		try {
			job.awaitResult(5000);
			fail("duplicate create must fail");
		} catch (covia.exception.JobFailedException expected) {
			assertFalse(job.getErrorMessage().isBlank());
		}

		// Config should still be original
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("no-ow");
		assertEquals(Strings.create("v/test/ops/echo"), agent.getConfig().get(Fields.OPERATION));
	}

	// ========== agent:list — filter TERMINATED ==========

	@Test
	public void testListAgentsHidesTerminated() {
		// Create two agents, delete one
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "alive"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "dead"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "dead"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Default list should hide terminated
		Job listJob = engine.jobs().invokeOperation(
			"v/ops/agent/list", Maps.empty(), RequestContext.of(ALICE_DID));
		ACell result = listJob.awaitResult(5000);

		@SuppressWarnings("unchecked")
		AVector<ACell> agents = (AVector<ACell>) RT.getIn(result, "agents");
		assertEquals(1, agents.count(), "Terminated agent should be hidden");
		assertEquals(Strings.create("alive"), RT.getIn(agents.get(0), Fields.AGENT_ID));
	}

	@Test
	public void testListAgentsIncludeTerminated() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "alive2"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "dead2"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "dead2"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// With includeTerminated=true
		Job listJob = engine.jobs().invokeOperation(
			"v/ops/agent/list",
			Maps.of(Fields.INCLUDE_TERMINATED, CVMBool.TRUE),
			RequestContext.of(ALICE_DID));
		ACell result = listJob.awaitResult(5000);

		@SuppressWarnings("unchecked")
		AVector<ACell> agents = (AVector<ACell>) RT.getIn(result, "agents");
		assertEquals(2, agents.count(), "Should include both agents when includeTerminated=true");
	}

	@Test
	public void testListAgentsAllTerminated() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "doomed"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		engine.jobs().invokeOperation(
			"v/ops/agent/delete",
			Maps.of(Fields.AGENT_ID, "doomed"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job listJob = engine.jobs().invokeOperation(
			"v/ops/agent/list", Maps.empty(), RequestContext.of(ALICE_DID));
		ACell result = listJob.awaitResult(5000);

		@SuppressWarnings("unchecked")
		AVector<ACell> agents = (AVector<ACell>) RT.getIn(result, "agents");
		assertEquals(0, agents.count(), "All terminated — list should be empty");
	}

	// ========== agent:cancelTask ==========

	@Test
	public void testCancelTask() {
		// Create agent and add a task
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "task-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("task-agent");

		Blob taskId = engine.jobs().invokeOperation("v/test/ops/echo", Maps.empty(), RequestContext.of(ALICE_DID)).getID();
		agent.tasks().add(taskId, Maps.of("question", "What is 2+2?"));
		assertEquals(1, agent.getTasks().count());

		// Cancel the task
		Job cancelJob = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "task-agent",
				Fields.TASK_ID, taskId.toHexString()),
			RequestContext.of(ALICE_DID));
		ACell result = cancelJob.awaitResult(5000);

		assertNotNull(result);
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.CANCELLED));
		assertEquals(Strings.create("task-agent"), RT.getIn(result, Fields.AGENT_ID));

		// Task should be gone
		assertEquals(0, agent.getTasks().count());
	}

	@Test
	public void testCancelTaskWithReasonBecomesTheJobsError() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "task-reason-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("task-reason-agent");

		// Task ID == the requester's job ID: a live job stands in for the request.
		Job request = engine.jobs().invokeOperation("v/test/ops/never", Maps.empty(), RequestContext.of(ALICE_DID));
		agent.tasks().add(request.getID(), Maps.of("question", "Still needed?"));

		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "task-reason-agent",
				Fields.TASK_ID, request.getID().toHexString(),
				Fields.REASON, "requester withdrew the question"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.CANCELLED));
		assertEquals(0, agent.getTasks().count());
		// The requester's job reads like any non-completion: CANCELLED, with the reason as its error.
		assertEquals(Status.CANCELLED, request.getStatus());
		assertEquals("requester withdrew the question", RT.getIn(request.getData(), Fields.ERROR).toString());
	}

	@Test
	public void testCancelTaskNotFound() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "cancel-nf",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job cancelJob = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "cancel-nf",
				Fields.TASK_ID, "0000000000000000deadbeefdeadbeef"),
			RequestContext.of(ALICE_DID));

		try {
			cancelJob.awaitResult(5000);
			fail("Should fail — task does not exist");
		} catch (Exception e) {
			assertEquals(Status.FAILED, cancelJob.getStatus());
		}
	}

	@Test
	public void testCancelTaskMissingParams() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "cancel-mp",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Missing taskId
		Job job1 = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "cancel-mp"),
			RequestContext.of(ALICE_DID));
		try {
			job1.awaitResult(5000);
			fail("Should fail — taskId missing");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job1.getStatus());
		}

		// Missing agentId
		Job job2 = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.TASK_ID, "abcd"),
			RequestContext.of(ALICE_DID));
		try {
			job2.awaitResult(5000);
			fail("Should fail — agentId missing");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job2.getStatus());
		}
	}

	@Test
	public void testCancelTaskMultiple() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "multi-task",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("multi-task");

		Blob task1 = engine.jobs().invokeOperation("v/test/ops/echo", Maps.empty(), RequestContext.of(ALICE_DID)).getID();
		Blob task2 = engine.jobs().invokeOperation("v/test/ops/echo", Maps.empty(), RequestContext.of(ALICE_DID)).getID();
		Blob task3 = engine.jobs().invokeOperation("v/test/ops/echo", Maps.empty(), RequestContext.of(ALICE_DID)).getID();
		agent.tasks().add(task1, Maps.of("q", "one"));
		agent.tasks().add(task2, Maps.of("q", "two"));
		agent.tasks().add(task3, Maps.of("q", "three"));
		assertEquals(3, agent.getTasks().count());

		// Cancel the middle one
		engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "multi-task",
				Fields.TASK_ID, task2.toHexString()),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(2, agent.getTasks().count());
		assertNull(agent.getTasks().get(task2), "Cancelled task should be gone");
		assertNotNull(agent.getTasks().get(task1), "Other tasks should remain");
		assertNotNull(agent.getTasks().get(task3), "Other tasks should remain");
	}

	@Test
	public void testCancelTaskInvalidHex() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "cancel-hex",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "cancel-hex",
				Fields.TASK_ID, "not-valid-hex!!!"),
			RequestContext.of(ALICE_DID));

		try {
			job.awaitResult(5000);
			fail("Should fail — invalid hex");
		} catch (Exception e) {
			assertEquals(Status.FAILED, job.getStatus());
			assertEquals(AgentAdapter.INVALID_TASK_ID + "not-valid-hex!!!", job.getErrorMessage(),
				"the caller's malformed id is the caller's to fix");
		}
	}

	@Test
	public void testCancelTaskTakesAnIdWithThePrefix() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "cancel-prefixed",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("cancel-prefixed");
		Blob taskId = engine.jobs().invokeOperation("v/test/ops/echo", Maps.empty(), RequestContext.of(ALICE_DID)).getID();
		agent.tasks().add(taskId, Maps.of("question", "What is 2+2?"));

		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "cancel-prefixed",
				Fields.TASK_ID, "0x" + taskId.toHexString()),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.CANCELLED));
		assertEquals(0, agent.getTasks().count());
	}

	@Test
	public void testCancelTaskRefusesAnIdWithWhitespace() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "cancel-spaced",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("cancel-spaced");
		Blob taskId = Blob.createRandom(new java.util.Random(8), 16);
		agent.tasks().add(taskId, Maps.of("question", "What is 2+2?"));
		String spaced = taskId.toHexString() + " ";

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/cancel-task",
			Maps.of(Fields.AGENT_ID, "cancel-spaced", Fields.TASK_ID, spaced),
			RequestContext.of(ALICE_DID));

		assertThrows(RuntimeException.class, () -> job.awaitResult(5000));
		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(AgentAdapter.INVALID_TASK_ID + spaced, job.getErrorMessage());
		assertEquals(1, agent.getTasks().count());
	}

	@Test
	public void testMessageRefusesATaskIdThatIsNotHex() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "message-spaced",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job job = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "message-spaced",
				Fields.TASK_ID, " abcd",
				Fields.MESSAGE, "hello"),
			RequestContext.of(ALICE_DID));

		assertThrows(RuntimeException.class, () -> job.awaitResult(5000));
		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(AgentAdapter.INVALID_TASK_ID + " abcd", job.getErrorMessage());
	}

	// ========== Agent.removeTask ==========

	@Test
	public void testAgentStateRemoveTask() {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "rm-task-agent", null, null);

		Blob taskId = Blob.createRandom(new java.util.Random(0), 16);
		agent.tasks().add(taskId, Maps.of("data", "test"));
		assertEquals(1, agent.getTasks().count());

		agent.removeTask(taskId);
		assertEquals(0, agent.getTasks().count());
	}

	@Test
	public void testAgentStateRemoveNonexistentTask() {
		User user = engine.getVenueState().users().ensure(ALICE_DID);
		Agent agent = TestAgents.ensure(user, "rm-noop-agent", null, null);

		Blob taskId = Blob.createRandom(new java.util.Random(1), 16);
		// Removing a task that doesn't exist should be a no-op
		agent.removeTask(taskId);
		assertEquals(0, agent.getTasks().count());
	}

	// ========== Agent lifecycle ==========

	@Test
	public void testAgentStateLifecycle() {
		AKeyPair kp = AKeyPair.generate();
		VenueState vs = VenueState.create(kp);
		User user = vs.users().ensure("did:key:zTest");

		Agent agent = TestAgents.ensure(user, "lifecycle-agent", null, null);
		assertTrue(agent.exists());
		assertEquals(Agent.SLEEPING, agent.getStatus());
		assertTrue(agent.getTs() > 0, "Agent should have a ts after creation");
		assertEquals(0, agent.getTasks().count(), "New agent should have empty tasks");
		assertEquals(0, agent.getPending().count(), "New agent should have empty pending");

		agent.setStatus(Agent.SUSPENDED);
		assertEquals(Agent.SUSPENDED, agent.getStatus());

		agent.setStatus(Agent.SLEEPING);
		assertEquals(Agent.SLEEPING, agent.getStatus());

		assertNull(agent.getError());
		agent.suspend(Strings.create("something went wrong"));
		assertEquals(Strings.create("something went wrong"), agent.getError());
		assertTrue(agent.tryResume());
		assertNull(agent.getError());

		Blob mutSid = Blob.fromHex("cdcd0001cdcd0001cdcd0001cdcd0001");
		agent.sessions().create(mutSid, ALICE_DID, null);
		agent.session(mutSid).appendPending(Maps.of("content", "hello"));
		AVector<ACell> pending = agent.session(mutSid).pending();
		assertNotNull(pending);
		assertEquals(1, pending.count());
		agent.session(mutSid).appendPending(Maps.of("content", "world"));
		pending = agent.session(mutSid).pending();
		assertEquals(2, pending.count());
	}

	// ========== agent:update merge semantics ==========

	@Test
	public void testUpdateMergesConfig() {
		// Create agent with full config — record.config is the single slot (#144)
		ACell createInput = Maps.of(
			Fields.AGENT_ID, "merge-test",
			Fields.CONFIG, Maps.of(
				Strings.create("model"), Strings.create("gpt-4.1-mini"),
				Strings.create("systemPrompt"), Strings.create("You are a test agent"),
				Strings.create("tools"), Vectors.of(
					(ACell) Strings.create("v/ops/covia/read"),
					(ACell) Strings.create("v/ops/covia/write")),
				Strings.create("caps"), Vectors.of(
					(ACell) Maps.of(Strings.create("with"), Strings.create("w/"), Strings.create("can"), Strings.create("crud")))));
		engine.jobs().invokeOperation("v/ops/agent/create", createInput, RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Update just the model — other fields should survive
		ACell updateInput = Maps.of(
			Fields.AGENT_ID, "merge-test",
			Fields.CONFIG, Maps.of(
				Strings.create("model"), Strings.create("gpt-5.4-mini")));
		engine.jobs().invokeOperation("v/ops/agent/update", updateInput, RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Verify: model changed, everything else preserved
		ACell config = engine.resolvePath(Strings.create("g/merge-test/config"), RequestContext.of(ALICE_DID));
		assertEquals(Strings.create("gpt-5.4-mini"), RT.getIn(config, Strings.create("model")));
		assertEquals(Strings.create("You are a test agent"), RT.getIn(config, Strings.create("systemPrompt")));
		assertNotNull(RT.getIn(config, Strings.create("tools")), "tools should survive model update");
		assertNotNull(RT.getIn(config, Strings.create("caps")), "caps should survive model update");
	}

	@Test
	public void testUpdateAcceptsOrderedConfigLayersAndDeepMerges() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "layer-update",
			Fields.CONFIG, Maps.of(
				"systemPrompt", "Original",
				"providerOptions", Maps.of(
					"thinking", Maps.of("type", "adaptive", "display", "summarized")))),
			alice).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(
			Fields.PATH, "w/agent-config/update-provider",
			Fields.VALUE, Maps.of("llmOperation", "v/ops/langchain/anthropic")),
			alice).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/agent/update", Maps.of(
			Fields.AGENT_ID, "layer-update",
			Fields.CONFIG, Vectors.of(
				Strings.create("w/agent-config/update-provider"),
				Maps.of(
					"systemPrompt", "Updated",
					"providerOptions", Maps.of(
						"thinking", Maps.of("display", "omitted"))))),
			alice).awaitResult(5000);

		AMap<AString, ACell> config = engine.getVenueState().users().user(ALICE_DID)
			.agent("layer-update").getConfig();
		assertEquals(Strings.create("Updated"), config.get(Strings.create("systemPrompt")));
		assertEquals(Strings.create("v/ops/langchain/anthropic"),
			config.get(Strings.create("llmOperation")));
		assertEquals(Strings.create("adaptive"),
			RT.getIn(config, Strings.create("providerOptions"), Strings.create("thinking"), Strings.create("type")));
		assertEquals(Strings.create("omitted"),
			RT.getIn(config, Strings.create("providerOptions"), Strings.create("thinking"), Strings.create("display")));
	}

	/** Config has a single home (#144): agent:update rejects state.config loudly. */
	@Test
	public void testUpdateRejectsStateConfig() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-state-config",
				Fields.CONFIG, Maps.of(Strings.create("model"), Strings.create("gpt-4o"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job update = engine.jobs().invokeOperation("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "no-state-config",
				Agent.KEY_STATE, Maps.of(Agent.KEY_CONFIG,
					Maps.of(Strings.create("model"), Strings.create("gpt-5.4-mini")))),
			RequestContext.of(ALICE_DID));
		try {
			update.awaitResult(5000);
			fail("agent:update must reject state.config");
		} catch (Exception e) {
			assertTrue(update.getErrorMessage().contains("state.config"),
				update.getErrorMessage());
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testUpdateNullValueDocumentsCurrentBehaviour() {
		// Document current behaviour: setting a config field to null via update
		// stores null at that key — it does NOT remove the key. To remove a field,
		// explicitly delete the agent with remove=true and create it again. This
		// test pins down the behaviour so any change shows up in the diff.
		ACell createInput = Maps.of(
			Fields.AGENT_ID, "null-test",
			Fields.CONFIG, Maps.of(
				Strings.create("model"), Strings.create("gpt-4o"),
				Strings.create("systemPrompt"), Strings.create("Original prompt")));
		engine.jobs().invokeOperation("v/ops/agent/create", createInput, RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Update systemPrompt to null
		ACell updateInput = Maps.of(
			Fields.AGENT_ID, "null-test",
			Fields.CONFIG, Maps.of(
				Strings.create("systemPrompt"), null));
		engine.jobs().invokeOperation("v/ops/agent/update", updateInput, RequestContext.of(ALICE_DID)).awaitResult(5000);

		// Verify: model preserved, systemPrompt key still exists with null value
		ACell config = engine.resolvePath(Strings.create("g/null-test/config"), RequestContext.of(ALICE_DID));
		assertEquals(Strings.create("gpt-4o"), RT.getIn(config, Strings.create("model")));
		AMap<AString, ACell> configMap = (AMap<AString, ACell>) config;
		assertTrue(configMap.containsKey(Strings.create("systemPrompt")),
			"key should still exist after setting to null (current behaviour)");
		assertNull(configMap.get(Strings.create("systemPrompt")),
			"value should be null (current behaviour — delete + create to remove the key)");
	}

	// ========== Templates as lattice data (v/agents/templates/) ==========

	@Test
	public void testTemplatesDiscoverableInLattice() {
		// covia_list path=v/agents/templates returns the 8 standard templates
		Job job = engine.jobs().invokeOperation(
			"v/ops/covia/list",
			Maps.of(Strings.create("path"), Strings.create("v/agents/templates")),
			RequestContext.of(ALICE_DID));
		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		AVector<ACell> keys = RT.ensureVector(RT.getIn(result, Strings.create("keys")));
		assertEquals(CVMLong.create(keys.count()), RT.getIn(result, Strings.create("count")));
		java.util.Set<String> names = new java.util.HashSet<>();
		for (long i = 0; i < keys.count(); i++) names.add(keys.get(i).toString());
		assertTrue(names.containsAll(java.util.List.of(
			"minimal", "skilled", "reader", "worker", "manager", "analyst", "full", "goaltree", "admin")));

		// The catalog pin exposes ordinary metadata with a functional agent facet;
		// it is not merely a flat anonymous config map.
		ACell reader = engine.resolvePath(Strings.create("v/agents/templates/reader"),
			RequestContext.of(ALICE_DID));
		assertNotNull(RT.getIn(reader, Strings.create("agent"), Fields.CONFIG));
		assertTrue(reader instanceof AMap);
		var templateId = ((AMap<?,?>) reader).getHash();
		assertNotNull(engine.getAsset(templateId, RequestContext.of(ALICE_DID)),
			"catalog metadata hash should resolve to the installed Covia asset");
	}

	@Test
	public void testManagerTemplateRuntimeToolPalette() {
		// Create from v/agents/templates/manager and verify the runtime tool palette
		// includes both operation tools and harness tools (subgoal/compact/more_tools).
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "mgr-runtime",
					Fields.CONFIG, Strings.create("v/agents/templates/manager")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		java.util.Set<String> names = runtimeToolNames("mgr-runtime");

		// Operation tools resolved from paths
		assertTrue(names.contains("agent_create"), "manager should have agent_create");
		assertTrue(names.contains("agent_request"), "manager should have agent_request");
		assertTrue(names.contains("grid_run"), "manager should have grid_run");
		assertTrue(names.contains("job_status"), "manager should inspect existing work");
		assertTrue(names.contains("job_result"), "manager should retrieve async results");
		assertTrue(names.contains("job_cancel"), "manager should cancel work regardless of its agent implementation");
		assertTrue(names.contains("covia_read"), "manager should have covia_read");
		// Harness tools resolved by name
		assertTrue(names.contains("subgoal"), "manager should have subgoal");
		assertTrue(names.contains("compact"), "manager should have compact");
		assertTrue(names.contains("more_tools"), "manager should have more_tools");
		// No leakage of operation paths as tool names
		assertFalse(names.contains("v/ops/agent/create"), "operation path should not appear as tool name");
	}

	@Test
	public void testGoaltreeTemplateKeepsContextUnloadStable() {
		// The template declares all seven. context_unload remains present before
		// and after loads so a context transition does not rewrite the tool vector.
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "gt-runtime",
					Fields.CONFIG, Strings.create("v/agents/templates/goaltree")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		java.util.Set<String> names = runtimeToolNames("gt-runtime");
		for (String harness : new String[]{"subgoal", "complete", "fail", "compact",
		                                    "context_load", "context_unload", "more_tools"}) {
			assertTrue(names.contains(harness), "goaltree should have " + harness);
		}
	}

	@Test
	public void testReaderTemplateHasNoHarnessTools() {
		// template:reader is read-only data analysis — operations only, no harness tools
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rdr-runtime",
					Fields.CONFIG, Strings.create("v/agents/templates/reader")),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		java.util.Set<String> names = runtimeToolNames("rdr-runtime");
		// Operations: yes
		assertTrue(names.contains("covia_read"), "reader should have covia_read");
		assertTrue(names.contains("covia_list"), "reader should have covia_list");
		// Harness: no
		assertFalse(names.contains("subgoal"), "reader should NOT have subgoal");
		assertFalse(names.contains("compact"), "reader should NOT have compact");
		assertFalse(names.contains("more_tools"), "reader should NOT have more_tools");
	}

	// ========== B8.8 — transition-returned wakeTime wires into scheduler ==========

	/**
	 * When a transition returns a {@code wakeTime} in its result, the
	 * framework installs it on the picked thread via {@code setThreadWakeTime}:
	 * the lattice session record carries {@code wakeTime}, and the venue grid
	 * scheduler holds a single {@code agent:trigger} wake event armed at that time.
	 */
	@Test
	public void testTransitionWakeTimeSchedulesSessionWake() {
		long farFuture = System.currentTimeMillis() + 60_000;

		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "wake-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/wakeresponse"),
				Agent.KEY_STATE, Maps.of(
					Fields.WAKE_TIME, CVMLong.create(farFuture))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chatJob = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(
				Fields.AGENT_ID, "wake-agent",
				Fields.MESSAGE, Strings.create("hello")),
			RequestContext.of(ALICE_DID));
		chatJob.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("wake-agent");
		assertEquals(Agent.SLEEPING, awaitFinished(agent));

		// Session id: the chat response carries it back.
		Blob sid = assertInstanceOf(Blob.class, RT.getIn(chatJob.getOutput(), Fields.SESSION_ID),
			"chat should return a sessionId");

		// Lattice: session record carries the wakeTime.
		AMap<AString, ACell> session = agent.session(sid).getRecord();
		ACell lattWake = session.get(Fields.WAKE_TIME);
		assertTrue(lattWake instanceof CVMLong,
			"session record should carry wakeTime after transition");
		assertEquals(farFuture, ((CVMLong) lattWake).longValue());

		// Scheduler: a single agent:trigger wake event armed at the transition's wakeTime.
		convex.core.data.AVector<ACell> events =
			engine.gridScheduler().list(RequestContext.of(ALICE_DID));
		ACell wakeHandle = null;
		for (long i = 0; i < events.count(); i++) {
			AMap<AString, ACell> ev = (AMap<AString, ACell>) events.get(i);
			if (Strings.intern("v/ops/agent/trigger").equals(ev.get(Strings.intern("op")))
					&& ev.get(Strings.intern("time")) instanceof CVMLong t
					&& t.longValue() == farFuture) {
				wakeHandle = ev.get(Strings.intern("handle"));
				break;
			}
		}
		assertNotNull(wakeHandle,
			"scheduler should hold an agent:trigger wake event at the transition's wakeTime");

		// Cleanup — cancel so we don't leak a pending fire into later tests.
		engine.gridScheduler().cancel((Blob) wakeHandle, RequestContext.of(ALICE_DID));
	}

	// ========== Issue #88: transition errors ==========

	/**
	 * A transition that fails for its work surfaces as a FAILED request Job,
	 * once, and the agent carries on: a failure lands on what failed
	 * (AGENT_LOOP.md §3.4). Regression for the tight retry loop reported in
	 * issue #88 (~280 timeline entries in seconds): the failed task is not
	 * retried. An agent that cannot continue is AgentSuspensionTest's.
	 */
	@Test
	public void testTransitionFailureFailsItsTaskOnceAndTheAgentSleeps() {
		// v/test/ops/error reads input.message; the framework's transition input
		// has no message field, so every invoke fails with InvalidInputException.
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(
				Fields.AGENT_ID, "fail-fast-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/error", "acceptTasks", true)),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job requestJob = engine.jobs().invokeOperation(
			"v/ops/agent/request",
			Maps.of(
				Fields.AGENT_ID, "fail-fast-agent",
				Fields.INPUT,    Maps.of("q", "hello"),
				Fields.WAIT,     CVMLong.create(5000)),
			RequestContext.of(ALICE_DID));

		try {
			requestJob.awaitResult(5000);
			fail("Request must FAIL when the transition errors");
		} catch (covia.exception.JobFailedException expected) {
			// expected — caller sees the failure
		}
		assertEquals(Status.FAILED, requestJob.getStatus(),
			"caller's Job must be FAILED, not stuck PENDING");
		String err = requestJob.getErrorMessage();
		assertNotNull(err, "FAILED Job must carry an error message");
		assertTrue(err.contains(AgentAdapter.TRANSITION_FAILED),
			"error should describe the transition failure: " + err);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("fail-fast-agent");

		assertEquals(Agent.SLEEPING, awaitFinished(agent),
			"a failure of the work does not suspend the agent");
		assertNull(agent.getError());
		assertEquals(0, agent.getTasks().count(), "the failed task leaves the queue");

		// Tight-loop guard: a single failed cycle must produce a single timeline
		// entry, not the ~20 that the pre-fix code emitted per run.
		AVector<ACell> timeline = (AVector<ACell>) agent.getRecord()
			.get(Agent.KEY_TIMELINE);
		assertEquals(1, timeline.count(),
			"the failed task must run exactly one cycle");
	}

	// ========== agent:deleteSession ==========

	/**
	 * Happy path: deleting a session removes the session record and nothing
	 * else. Job records are the callers' own — they survive the session
	 * delete and are deletable separately via the jobs API.
	 */
	@Test
	public void testDeleteSessionErasesSession() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job msg1 = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "del-agent",
				Fields.MESSAGE, Maps.of("content", "private hello")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(msg1.awaitResult(5000), Fields.SESSION_ID));
		assertNotNull(sidHex, "message result should carry the sessionId");

		Job msg2 = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "del-agent",
				Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, Maps.of("content", "more private stuff")),
			RequestContext.of(ALICE_DID));
		msg2.awaitResult(5000);

		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("del-agent");
		Blob sid = sidHex;
		assertNotNull(agent.session(sid).getRecord(), "session should exist after messages");

		Job del = engine.jobs().invokeOperation(
			"v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, "del-agent", Fields.SESSION_ID, sidHex),
			RequestContext.of(ALICE_DID));
		ACell result = del.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.DELETED));

		assertNull(agent.session(sid).getRecord(), "session record should be gone");
		// Job records belong to their callers and are NOT touched — the
		// caller holds the IDs and may delete them via the jobs API (which
		// deletes permanently), or use content-free job variants (#192).
		assertNotNull(user.jobs().getRecord(msg1.getID()), "job records survive a session delete");
		assertNotNull(user.jobs().getRecord(msg2.getID()), "job records survive a session delete");
		assertTrue(engine.jobs().deleteJob(msg1.getID(), RequestContext.of(ALICE_DID)),
			"caller can still delete their own job separately");
		assertNull(user.jobs().getRecord(msg1.getID()));
	}

	@Test
	public void testDeleteSessionUnknownSessionFails() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-unknown-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job del = engine.jobs().invokeOperation(
			"v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, "del-unknown-agent",
				Fields.SESSION_ID, Strings.create("eeee0002eeee0002eeee0002eeee0002")),
			RequestContext.of(ALICE_DID));
		try {
			del.awaitResult(5000);
			fail("deleteSession should fail for an unknown session");
		} catch (Exception e) {
			assertEquals(Status.FAILED, del.getStatus());
			assertTrue(String.valueOf(RT.getIn(del.getData(), Fields.ERROR)).contains("eeee0002eeee0002eeee0002eeee0002"));
		}
	}

	@Test
	public void testDeleteSessionRequiresSessionId() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-noarg-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job del = engine.jobs().invokeOperation(
			"v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, "del-noarg-agent"),
			RequestContext.of(ALICE_DID));
		try {
			del.awaitResult(5000);
			fail("deleteSession should fail without a sessionId");
		} catch (Exception e) {
			assertEquals(Status.FAILED, del.getStatus());
		}
	}

	/**
	 * Deleting a session with a chat in flight fails the awaiting chat Job
	 * ("Session deleted") so the blocked caller unblocks with a clean error,
	 * and the deletion proceeds. The agent's transition op is
	 * {@code v/test/ops/never}, so the chat can only end via the delete.
	 */
	@Test
	public void testDeleteSessionFailsInFlightChat() throws Exception {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-chat-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, Strings.create("v/test/ops/never"))),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job chat = engine.jobs().invokeOperation(
			"v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "del-chat-agent",
				Fields.MESSAGE, Maps.of("content", "secret")),
			RequestContext.of(ALICE_DID));

		// Chat mints its session at intake, then wakes the agent; recover the
		// sid from the agent record
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent("del-chat-agent");
		AgentWatch.awaitAgent(engine, ALICE_DID, agent, "a session", a -> a.getSessions().count() > 0);
		assertEquals(1, agent.getSessions().count(), "chat should have minted a session");
		Blob sid = agent.getSessions().entrySet().iterator().next().getKey();

		Job del = engine.jobs().invokeOperation(
			"v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, "del-chat-agent",
				Fields.SESSION_ID, Strings.create(sid.toHexString())),
			RequestContext.of(ALICE_DID));
		ACell result = del.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, Fields.DELETED));

		try {
			chat.awaitResult(5000);
			fail("in-flight chat should have been failed by deleteSession");
		} catch (Exception e) {
			assertEquals(Status.FAILED, chat.getStatus());
			assertTrue(String.valueOf(RT.getIn(chat.getData(), Fields.ERROR)).contains("Session deleted"),
				"chat failure should name the session deletion, got: "
					+ RT.getIn(chat.getData(), Fields.ERROR));
		}
		assertNull(agent.session(sid).getRecord(), "session record should be gone");
	}

	/** The read-only public scope denies deleteSession (agent/write). */
	@Test
	public void testDeleteSessionDeniedUnderReadOnlyScope() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "del-cap-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job msg = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "del-cap-agent",
				Fields.MESSAGE, Maps.of("content", "hi")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(msg.awaitResult(5000), Fields.SESSION_ID));

		RequestContext readOnly = RequestContext.of(ALICE_DID)
			.withCaps(covia.lattice.CapabilityChecker.readOnlyScope(ALICE_DID));
		Job del = engine.jobs().invokeOperation(
			"v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, "del-cap-agent", Fields.SESSION_ID, sidHex),
			readOnly);
		try {
			del.awaitResult(5000);
			fail("read-only scope should deny deleteSession");
		} catch (Exception e) {
			assertEquals(Status.FAILED, del.getStatus());
		}
		// Session survives the denied attempt
		User user = engine.getVenueState().users().user(ALICE_DID);
		assertNotNull(user.agent("del-cap-agent").session(sidHex).getRecord());
	}

	/**
	 * Operator kill-switch: {@code adapters.agent.sessionDelete: false}
	 * disables the op venue-wide; sessions are untouched by the failed call.
	 */
	@Test
	public void testDeleteSessionDisabledByConfig() {
		Engine disabled = Engine.createTemp(Maps.of(
			covia.venue.Config.USERS, Maps.of(covia.venue.Config.AUTO_CREATE, true),
			covia.venue.Config.ADAPTERS, Maps.of(
				Strings.create("agent"), Maps.of(
					Strings.create("sessionDelete"), CVMBool.FALSE)),
			covia.venue.Config.NAME, Strings.create("no-session-delete")));
		try {
			Engine.addDemoAssets(disabled);
			RequestContext ctx = RequestContext.of(ALICE_DID);
			disabled.jobs().invokeOperation(
				"v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, "cfg-agent"), ctx).awaitResult(5000);
			Job msg = disabled.jobs().invokeOperation(
				"v/ops/agent/message",
				Maps.of(Fields.AGENT_ID, "cfg-agent",
					Fields.MESSAGE, Maps.of("content", "hi")), ctx);
			Blob sidHex = Ids.stored(RT.getIn(msg.awaitResult(5000), Fields.SESSION_ID));

			Job del = disabled.jobs().invokeOperation(
				"v/ops/agent/delete-session",
				Maps.of(Fields.AGENT_ID, "cfg-agent", Fields.SESSION_ID, sidHex), ctx);
			try {
				del.awaitResult(5000);
				fail("deleteSession should be disabled by config");
			} catch (Exception e) {
				assertEquals(Status.FAILED, del.getStatus());
				assertTrue(String.valueOf(RT.getIn(del.getData(), Fields.ERROR)).contains("disabled"),
					"failure should say the op is disabled, got: "
						+ RT.getIn(del.getData(), Fields.ERROR));
			}
			assertNotNull(disabled.getVenueState().users().user(ALICE_DID)
				.agent("cfg-agent").session(sidHex).getRecord(),
				"session must survive a disabled deleteSession call");
		} finally {
			disabled.close();
		}
	}

	// ========== agent:renameSession ==========

	/**
	 * Happy path: renaming a session sets {@code meta.title}; renaming again
	 * with a blank title clears it back to unset.
	 */
	@Test
	public void testRenameSessionSetsAndClearsTitle() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rename-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job msg = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "rename-agent",
				Fields.MESSAGE, Maps.of("content", "hello")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(msg.awaitResult(5000), Fields.SESSION_ID));

		Job rename = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-agent", Fields.SESSION_ID, sidHex,
				Fields.TITLE, "Planning the launch"),
			RequestContext.of(ALICE_DID));
		ACell result = rename.awaitResult(5000);
		assertEquals(Strings.create("Planning the launch"), RT.getIn(result, Fields.TITLE));

		User user = engine.getVenueState().users().user(ALICE_DID);
		AMap<AString, ACell> session = user.agent("rename-agent").session(sidHex).getRecord();
		assertEquals(Strings.create("Planning the launch"), RT.getIn(session, "meta", "title"));

		Job clear = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-agent", Fields.SESSION_ID, sidHex, Fields.TITLE, ""),
			RequestContext.of(ALICE_DID));
		ACell clearResult = clear.awaitResult(5000);
		assertNull(RT.getIn(clearResult, Fields.TITLE), "blank title should not round-trip in the result");

		session = user.agent("rename-agent").session(sidHex).getRecord();
		assertNull(RT.getIn(session, "meta", "title"), "title should be cleared, not left blank");
	}

	@Test
	public void testRenameSessionRejectsNonStringWithoutClearingTitle() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rename-type-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job msg = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "rename-type-agent",
				Fields.MESSAGE, Maps.of("content", "hello")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(msg.awaitResult(5000), Fields.SESSION_ID));

		engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-type-agent", Fields.SESSION_ID, sidHex,
				Fields.TITLE, "Keep me"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job invalid = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-type-agent", Fields.SESSION_ID, sidHex,
				Fields.TITLE, CVMLong.create(42)),
			RequestContext.of(ALICE_DID));
		assertThrows(Exception.class, () -> invalid.awaitResult(5000));
		assertEquals(Status.FAILED, invalid.getStatus());
		assertFalse(String.valueOf(RT.getIn(invalid.getData(), Fields.ERROR)).isBlank());

		User user = engine.getVenueState().users().user(ALICE_DID);
		AMap<AString, ACell> session = user.agent("rename-type-agent")
			.session(sidHex).getRecord();
		assertEquals(Strings.create("Keep me"), RT.getIn(session, "meta", "title"),
			"invalid input must not clear an existing title");
	}

	@Test
	public void testRenameSessionUnknownSessionFails() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rename-unknown-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job rename = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-unknown-agent",
				Fields.SESSION_ID, Strings.create("eeee0003eeee0003eeee0003eeee0003"),
				Fields.TITLE, "x"),
			RequestContext.of(ALICE_DID));
		try {
			rename.awaitResult(5000);
			fail("renameSession should fail for an unknown session");
		} catch (Exception e) {
			assertEquals(Status.FAILED, rename.getStatus());
			assertTrue(String.valueOf(RT.getIn(rename.getData(), Fields.ERROR)).contains("eeee0003eeee0003eeee0003eeee0003"));
		}
	}

	@Test
	public void testRenameSessionRequiresSessionId() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rename-noarg-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);

		Job rename = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-noarg-agent", Fields.TITLE, "x"),
			RequestContext.of(ALICE_DID));
		try {
			rename.awaitResult(5000);
			fail("renameSession should fail without a sessionId");
		} catch (Exception e) {
			assertEquals(Status.FAILED, rename.getStatus());
		}
	}

	/** The read-only public scope denies renameSession (agent/write). */
	@Test
	public void testRenameSessionDeniedUnderReadOnlyScope() {
		engine.jobs().invokeOperation(
			"v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "rename-cap-agent"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job msg = engine.jobs().invokeOperation(
			"v/ops/agent/message",
			Maps.of(Fields.AGENT_ID, "rename-cap-agent",
				Fields.MESSAGE, Maps.of("content", "hi")),
			RequestContext.of(ALICE_DID));
		Blob sidHex = Ids.stored(RT.getIn(msg.awaitResult(5000), Fields.SESSION_ID));

		RequestContext readOnly = RequestContext.of(ALICE_DID)
			.withCaps(covia.lattice.CapabilityChecker.readOnlyScope(ALICE_DID));
		Job rename = engine.jobs().invokeOperation(
			"v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, "rename-cap-agent", Fields.SESSION_ID, sidHex, Fields.TITLE, "nope"),
			readOnly);
		try {
			rename.awaitResult(5000);
			fail("read-only scope should deny renameSession");
		} catch (Exception e) {
			assertEquals(Status.FAILED, rename.getStatus());
		}
		User user = engine.getVenueState().users().user(ALICE_DID);
		AMap<AString, ACell> session = user.agent("rename-cap-agent").session(sidHex).getRecord();
		assertNull(RT.getIn(session, "meta", "title"), "title must not be set by a denied attempt");
	}

	// ========== agent:compactSession ==========

	@Test
	public void testCompactSessionArchivesExactHistoryAndFutureTurnsAppend() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm")), alice).awaitResult(5000);

		ACell first = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.MESSAGE, "first"),
			alice).awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(first, Fields.SESSION_ID));
		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, "second"), alice).awaitResult(5000);

		Agent agent = engine.getVenueState().users().user(ALICE_DID)
			.agent("compact-session-agent");
		Blob sid = sidHex;
		AMap<AString, ACell> beforeRoot = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		AVector<ACell> before = GoalTreeContext.activeConversation(beforeRoot);
		assertEquals(5, before.count());
		assertNotNull(beforeRoot.get(Strings.intern("renderedContext")));

		Job compact = engine.jobs().invokeOperation("v/ops/agent/compact-session",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.SESSION_ID, sidHex,
				"summary", "Remember both completed exchanges.", "keep", 0), alice);
		ACell result = compact.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "compacted"));
		assertEquals(CVMLong.create(5), RT.getIn(result, "archivedTurns"));
		assertEquals(CVMLong.ZERO, RT.getIn(result, "keptExchanges"));

		AMap<AString, ACell> compactedRoot = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		AVector<ACell> compacted = GoalTreeContext.activeConversation(compactedRoot);
		assertEquals(1, compacted.count());
		AMap<AString, ACell> archive = RT.ensureMap(compacted.get(0));
		assertTrue(GoalTreeContext.isSegment(archive));
		assertEquals(before, RT.getIn(GoalTreeContext.archivedConversation(compactedRoot).get(0), "items"),
			"the archive retains the exact replaced vector");
		assertEquals(compact.getID(), archive.get(Fields.JOB_ID));
		assertEquals(ALICE_DID, archive.get(Fields.CALLER));
		assertNull(compactedRoot.get(Strings.intern("renderedContext")),
			"compaction is one explicit rendered-prefix rebuild boundary");

		ACell afterCompaction = engine.jobs().invokeOperation("v/ops/agent/history",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.SESSION_ID, sidHex),
			alice).awaitResult(5000);
		AVector<ACell> kept = entries(afterCompaction);
		assertEquals(AgentAdapter.withoutRoutes(before), kept.slice(0, 5),
			"the replaced turns stay readable, exactly, less the routes only the agent is shown");
		assertEquals(archive, kept.get(5), "followed by their summary");

		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-session-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, "third"), alice).awaitResult(5000);
		AVector<ACell> appended = GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
		assertEquals(4, appended.count(), "archive + new user + retained guidance + new assistant");
		assertEquals(archive, appended.get(0), "future turns append after the sealed archive");
	}

	@Test
	public void compactSessionKeepsTheAgentsLastExchanges() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "compact-keep-agent", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm",
				"compactKeep", 1)), alice).awaitResult(5000);
		ACell first = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-keep-agent", Fields.MESSAGE, "REPLACED_EXCHANGE"), alice).awaitResult(5000);
		Blob sid = Ids.stored(RT.getIn(first, Fields.SESSION_ID));
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("compact-keep-agent");
		java.util.function.Supplier<AMap<AString, ACell>> root = () -> RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		AMap<AString, ACell> compactSession = Maps.of(Fields.AGENT_ID, "compact-keep-agent",
			Fields.SESSION_ID, sid, "summary", "Notes on the first exchange.");

		ACell untouched = engine.jobs().invokeOperation("v/ops/agent/compact-session", compactSession, alice)
			.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(untouched, "compacted"), "one exchange is no more than the agent keeps");

		// The second exchange starts with its message, appended at the history's end.
		long second = GoalTreeContext.history(root.get()).count();
		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-keep-agent", Fields.SESSION_ID, sid, Fields.MESSAGE, "KEPT_EXCHANGE"),
			alice).awaitResult(5000);
		AVector<ACell> before = GoalTreeContext.history(root.get());
		assertEquals(Strings.create("user"), RT.getIn(before.get(second), "role"));

		ACell result = engine.jobs().invokeOperation("v/ops/agent/compact-session", compactSession, alice)
			.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "compacted"));
		assertEquals(CVMLong.create(second), RT.getIn(result, "archivedTurns"), "the first exchange is replaced");
		assertEquals(CVMLong.ONE, RT.getIn(result, "keptExchanges"));
		AVector<ACell> active = GoalTreeContext.activeConversation(root.get());
		assertEquals(Vectors.of(CVMLong.ZERO, CVMLong.create(second)),
			RT.getIn(active.get(0), "historyRange"));
		AMap<AString, ACell> repeat = RT.ensureMap(active.get(1));
		assertEquals(CVMLong.create(second), repeat.get(GoalTreeContext.K_REPEAT_OF));
		assertEquals(before.get(second), repeat.dissoc(GoalTreeContext.K_REPEAT_OF),
			"the kept exchange's message follows the summary as it was");

		AMap<AString, ACell> compacted = root.get();
		ACell again = engine.jobs().invokeOperation("v/ops/agent/compact-session", compactSession, alice)
			.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(again, "compacted"));
		assertEquals(compacted, root.get(), "compacting again changes nothing");

		// The next inference sees the summary, then the kept exchange once, then the new message.
		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "compact-keep-agent", Fields.SESSION_ID, sid, Fields.MESSAGE, "NEXT_EXCHANGE"),
			alice).awaitResult(5000);
		String sent = String.valueOf(RT.getIn(TestAdapter.CAPTURED_LLM_INPUT.get(Strings.create("compact-keep-agent")),
			"messages"));
		assertTrue(sent.contains("Notes on the first exchange."), sent);
		assertFalse(sent.contains("REPLACED_EXCHANGE"), sent);
		int kept = sent.split("KEPT_EXCHANGE", -1).length - 1;
		assertEquals(before.slice(second, before.count()).toString().split("KEPT_EXCHANGE", -1).length - 1, kept,
			"the kept exchange appears as often as it did before, not twice over: " + sent);
		assertTrue(sent.indexOf("Notes on the first exchange.") < sent.indexOf("KEPT_EXCHANGE")
			&& sent.indexOf("KEPT_EXCHANGE") < sent.indexOf("NEXT_EXCHANGE"), sent);

		Job refused = engine.jobs().invokeOperation("v/ops/agent/compact-session",
			compactSession.assoc(Strings.intern("keep"), CVMLong.create(-1)), alice);
		assertThrows(Exception.class, () -> refused.awaitResult(5000));
		assertEquals(Status.FAILED, refused.getStatus());
	}

	@Test
	public void agentLimitsMustBeWholeNumbers() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		for (AMap<AString, ACell> bad : List.<AMap<AString, ACell>>of(
				Maps.of("compactKeep", CVMLong.create(-1)), Maps.of("compactKeep", "five"),
				Maps.of("maxToolIterations", CVMLong.ZERO), Maps.of("maxToolIterations", "50"))) {
			Job create = engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, "bad-limit-agent", Fields.CONFIG,
					bad.assoc(Fields.OPERATION, Strings.create("v/ops/llmagent/chat"))), alice);
			assertThrows(Exception.class, () -> create.awaitResult(5000));
			assertEquals(Status.FAILED, create.getStatus(), bad + " is refused");
		}
	}

	@Test
	public void testConfigChangeRebuildsPrefixAndExplicitReloadPreservesConversation() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "reload-context-agent", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm",
				"systemPrompt", "OLD_IDENTITY")), alice).awaitResult(5000);

		ACell first = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "reload-context-agent", Fields.MESSAGE, "first"),
			alice).awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(first, Fields.SESSION_ID));
		Blob sid = sidHex;
		Agent agent = engine.getVenueState().users().user(ALICE_DID)
			.agent("reload-context-agent");
		AMap<AString, ACell> beforeRoot = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		AVector<ACell> conversation = GoalTreeContext.activeConversation(beforeRoot);
		assertTrue(RT.getIn(beforeRoot, "renderedContext", "messages", 0, "content")
			.toString().contains("OLD_IDENTITY"));

		// Straight after the reply, with no wait for the loop's rest state:
		// config changes apply to future transitions, so a live loop is no
		// reason to refuse (this sequence used to be timing-dependent).
		engine.jobs().invokeOperation("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "reload-context-agent",
				Fields.CONFIG, Maps.of("systemPrompt", "NEW_IDENTITY")), alice)
			.awaitResult(5000);
		AMap<AString, ACell> stillOld = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		assertTrue(RT.getIn(stillOld, "renderedContext", "messages", 0, "content")
			.toString().contains("OLD_IDENTITY"),
			"update records config atomically; the next inference replaces the stale rendering");

		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "reload-context-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, "second"), alice).awaitResult(5000);
		AMap<AString, ACell> rebuilt = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		assertTrue(RT.getIn(rebuilt, "renderedContext", "messages", 0, "content")
			.toString().contains("NEW_IDENTITY"));
		assertEquals("NEW_IDENTITY",
			RT.getIn(rebuilt, "renderedContext", "sourceConfig", "systemPrompt").toString());
		AVector<ACell> rebuiltConversation = GoalTreeContext.activeConversation(rebuilt);
		assertEquals(conversation, rebuiltConversation.slice(0, conversation.count()),
			"config re-render keeps all prior session turns verbatim");

		ACell reload = engine.jobs().invokeOperation("v/ops/agent/reload-context",
			Maps.of(Fields.AGENT_ID, "reload-context-agent", Fields.SESSION_ID, sidHex), alice)
			.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(reload, "reloaded"));
		assertEquals(CVMLong.ONE, RT.getIn(reload, "frames"));
		AMap<AString, ACell> cleared = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		assertNull(RT.getIn(cleared, "renderedContext"));
		assertEquals(rebuiltConversation, GoalTreeContext.activeConversation(cleared),
			"reload changes only the materialised prefix");

		engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "reload-context-agent", Fields.SESSION_ID, sidHex,
				Fields.MESSAGE, "third"), alice).awaitResult(5000);
		AMap<AString, ACell> rebuiltAgain = RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		assertTrue(RT.getIn(rebuiltAgain, "renderedContext", "messages", 0, "content")
			.toString().contains("NEW_IDENTITY"));
	}

	/** Builds the L3 input via the same code path as agent:context and returns tool names. */
	@SuppressWarnings("unchecked")
	private java.util.Set<String> runtimeToolNames(String agentId) {
		User user = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = user.agent(agentId);
		assertNotNull(agent, "agent " + agentId + " should exist");
		covia.adapter.agent.GoalTreeAdapter adapter =
			(covia.adapter.agent.GoalTreeAdapter) engine.getAdapter("goaltree");
		AMap<AString, ACell> l3 = adapter.buildFirstIterationL3Input(
			agent.getConfig(), agent.getState(), null, RequestContext.of(ALICE_DID));
		AVector<ACell> tools = RT.ensureVector(l3.get(Strings.create("tools")));
		assertNotNull(tools, "L3 input should have a tools array");
		java.util.Set<String> names = new java.util.HashSet<>();
		for (long i = 0; i < tools.count(); i++) {
			ACell name = ((AMap<AString, ACell>) tools.get(i)).get(Strings.create("name"));
			if (name != null) names.add(name.toString());
		}
		return names;
	}

	// ========== Context scope chain (#142) ==========

	/** Mint-time loads seed the root frame; passing loads against an
	 *  existing session is an error, never a silent ignore. */
	@Test
	public void testChatMintLoadsSeedRootFrame() {
		createChatAgent("mint-loads-agent");
		AMap<AString, ACell> loads = Maps.of(
			Strings.create("w/brief"), Maps.of(Strings.create("budget"), CVMLong.create(400)));

		Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "mint-loads-agent",
				Fields.MESSAGE, Strings.create("hello"),
				Fields.LOADS, loads),
			RequestContext.of(ALICE_DID));
		ACell result = chat.awaitResult(5000);
		Blob sidHex = Ids.stored(RT.getIn(result, Fields.SESSION_ID));
		Blob sid = sidHex;

		User u = engine.getVenueState().users().user(ALICE_DID);
		ACell sessionLoads = RT.getIn(u.agent("mint-loads-agent").session(sid).getRecord(),
			Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertEquals(400L, ((CVMLong) RT.getIn(sessionLoads, "w/brief", "budget")).longValue());
		assertNotNull(RT.getIn(sessionLoads, "w/brief", "ts"),
			"mint loads are normalised and timestamped once at persistence");

		// Same session again WITH loads → error (mint-only).
		Job again = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "mint-loads-agent",
				Fields.MESSAGE, Strings.create("more"),
				Fields.SESSION_ID, sidHex,
				Fields.LOADS, loads),
			RequestContext.of(ALICE_DID));
		try {
			again.awaitResult(5000);
			fail("loads against an existing session must be rejected");
		} catch (Exception e) {
			assertEquals(Status.FAILED, again.getStatus());
			assertFalse(again.getErrorMessage().isBlank());
		}
	}

	/** The motivating #142 bug: one session's loads must not leak into another. */
	@Test
	public void testSessionLoadsAreIsolated() {
		createChatAgent("iso-agent");
		AMap<AString, ACell> loads = Maps.of(
			Strings.create("w/acme"), Maps.of(Strings.create("budget"), CVMLong.create(400)));

		// Session A: minted with loads.
		Job chatA = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "iso-agent",
				Fields.MESSAGE, Strings.create("A"), Fields.LOADS, loads),
			RequestContext.of(ALICE_DID));
		Blob sidA = (Blob) RT.getIn(chatA.awaitResult(5000), Fields.SESSION_ID);

		// Session B: fresh, no loads.
		Job chatB = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "iso-agent", Fields.MESSAGE, Strings.create("B")),
			RequestContext.of(ALICE_DID));
		Blob sidB = (Blob) RT.getIn(chatB.awaitResult(5000), Fields.SESSION_ID);

		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("iso-agent");
		ACell loadsA = RT.getIn(agent.session(sidA).getRecord(),
			Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertEquals(400L, ((CVMLong) RT.getIn(loadsA, "w/acme", "budget")).longValue(),
			"session A keeps its loads");
		assertNotNull(RT.getIn(loadsA, "w/acme", "ts"));
		ACell loadsB = RT.getIn(agent.session(sidB).getRecord(),
			Fields.FRAMES, CVMLong.ZERO, Fields.LOADS);
		assertTrue(loadsB == null || ((AMap<?, ?>) loadsB).count() == 0,
			"session B must not see session A's loads, got: " + loadsB);
		// And nothing leaks to agent-level state.
		assertNull(RT.getIn(agent.getState(), Fields.LOADS),
			"agent-level state carries no loads");
	}

	/** Loads have no home in agent-level state (#142) — reject loudly, same
	 *  rule as state.config (#144). */
	@Test
	public void testCreateAndUpdateRejectStateLoads() {
		Job create = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-state-loads",
				Agent.KEY_STATE, Maps.of(Fields.LOADS, Maps.of(
					Strings.create("w/x"), Maps.of(Strings.create("budget"), CVMLong.create(100))))),
			RequestContext.of(ALICE_DID));
		try {
			create.awaitResult(5000);
			fail("agent:create must reject state.loads");
		} catch (Exception e) {
			assertTrue(create.getErrorMessage().contains("state.loads"),
				create.getErrorMessage());
		}

		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "no-state-loads"),
			RequestContext.of(ALICE_DID)).awaitResult(5000);
		Job update = engine.jobs().invokeOperation("v/ops/agent/update",
			Maps.of(Fields.AGENT_ID, "no-state-loads",
				Agent.KEY_STATE, Maps.of(Fields.LOADS, Maps.empty())),
			RequestContext.of(ALICE_DID));
		try {
			update.awaitResult(5000);
			fail("agent:update must reject state.loads");
		} catch (Exception e) {
			assertTrue(update.getErrorMessage().contains("state.loads"),
				update.getErrorMessage());
		}
	}

	/**
	 * A skill source the creator cannot read is warned about at create time:
	 * at runtime it contributes nothing and renders no diagnostic anywhere the
	 * operator would see, so it is indistinguishable from an empty source.
	 *
	 * <p>The check is the CREATOR's own access. An ordinary user is null-scope
	 * — unrestricted over their own namespace — so this fires for a
	 * capability-scoped creator (an agent creating an agent, or a UCAN-narrowed
	 * caller), which is also the case where the mistake is easiest to make.</p>
	 */
	@Test
	public void testCreateWarnsOnUnreadableSkillSource() {
		RequestContext scoped = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/v/ops/agent/create"),
				Strings.create("can"), Strings.create("invoke")),
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/g/"),
				Strings.create("can"), Strings.create("agent/create")),
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/w/skills"),
				Strings.create("can"), convex.auth.ucan.Capability.CRUD_READ),
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/w/skills"),
				Strings.create("can"), Strings.create("grant/crud/read"))));
		// A scoped creator confers only caps it may grant.
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-unreadable-source-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"skillsets", Vectors.of(Strings.create("w/other-place")),
				"caps", Vectors.of(convex.auth.ucan.Capability.create(
					Strings.create("w/skills"), convex.auth.ucan.Capability.CRUD_READ))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, scoped).awaitResult(5000);

		ACell warnings = RT.getIn(result, Fields.WARNINGS);
		assertNotNull(warnings, "expected a warning about the unreadable source: " + result);
		assertTrue(warnings.toString().contains("no access capability: w/other-place"),
			warnings.toString());
		assertFalse(warnings.toString().contains("load skill"), warnings.toString());
	}

	/** A source that exists and is readable raises nothing at all. */
	@Test
	public void testCreateSilentOnReadableSkillSource() {
		RequestContext scoped = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/v/ops/agent/create"),
				Strings.create("can"), Strings.create("invoke")),
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/g/"),
				Strings.create("can"), Strings.create("agent/create")),
			Maps.of(Strings.create("with"), Strings.create(ALICE_DID + "/w/skills"),
				Strings.create("can"), convex.auth.ucan.Capability.CRUD_READ),
			Maps.of(Strings.create("with"), Strings.create("v/skills"),
				Strings.create("can"), convex.auth.ucan.Capability.CRUD_READ),
			Maps.of(Strings.create("with"), Strings.create("v/skills"),
				Strings.create("can"), Strings.create("grant/crud/read"))));
		ACell input = Maps.of(
			Fields.AGENT_ID, "skills-readable-source-agent",
			Fields.CONFIG, Maps.of(
				"operation", "v/ops/llmagent/chat",
				"skillsets", Vectors.of(Strings.create("v/skills/root")),
				"caps", Vectors.of(convex.auth.ucan.Capability.create(
					Strings.create("v/skills"), convex.auth.ucan.Capability.CRUD_READ))));
		ACell result = engine.jobs().invokeOperation(
			"v/ops/agent/create", input, scoped).awaitResult(5000);
		assertNull(RT.getIn(result, Fields.WARNINGS), String.valueOf(result));
	}

	// ========== session listing and history (#403, #597) ==========

	@Test
	public void testOwnerReadsASessionHistoryAndOthersAreRefused() {
		AString agentId = Strings.create("owner-session-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob sid = Blob.fromHex("0a000000000000000000000000000001");
		setConversation(agent, sid,
			turn("user", "Owner-visible question", 100),
			turn("assistant", "Owner-visible answer", 110));

		RequestContext owner = RequestContext.of(ALICE_DID);
		ACell listed = engine.jobs().invokeOperation("v/ops/agent/sessions",
			Maps.of(Fields.AGENT_ID, agentId), owner).awaitResult(5000);
		AVector<ACell> sessions = RT.ensureVector(RT.getIn(listed, "sessions"));
		assertEquals(1, sessions.count());
		assertEquals(sid, RT.getIn(sessions.get(0), Fields.SESSION_ID));

		ACell read = engine.jobs().invokeOperation("v/ops/agent/history",
			Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, sid.toHexString()), owner)
			.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "found"));
		assertEquals(2, entries(read).count());

		// Another user is refused alike whichever form names the agent
		for (AString ref : new AString[] {
				Strings.create(ALICE_DID + "/g/" + agentId),
				Principals.agentDID(ALICE_DID, Strings.create(agentId))}) {
			Job denied = engine.jobs().invokeOperation("v/ops/agent/history",
				Maps.of(Fields.AGENT_ID, ref, Fields.SESSION_ID, sid.toHexString()), RequestContext.of(BOB_DID));
			assertThrows(covia.exception.JobFailedException.class, () -> denied.awaitResult(5000));
			assertTrue(denied.getErrorMessage().contains("crud/read"), ref + ": " + denied.getErrorMessage());
		}
	}

	@Test
	public void testAgentSessionOperationsAcceptCvmPrefixedHexIds() {
		String agentId = "prefixed-session-agent";
		createChatAgent(agentId);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent(agentId);
		Blob sid = Blob.fromHex("0b000000000000000000000000000001");
		setConversation(agent, sid,
			turn("user", "Prefixed id question", 100),
			turn("assistant", "Prefixed id answer", 110));
		String prefixed = "0x" + sid.toHexString();
		RequestContext owner = RequestContext.of(ALICE_DID);

		ACell context = engine.jobs().invokeOperation("v/ops/agent/context",
			Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, prefixed), owner)
			.awaitResult(5000);
		assertNotNull(RT.getIn(context, Fields.MESSAGES));

		ACell renamed = engine.jobs().invokeOperation("v/ops/agent/rename-session",
			Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, prefixed,
				Fields.TITLE, "Prefixed session"), owner).awaitResult(5000);
		assertEquals(sid, RT.getIn(renamed, Fields.SESSION_ID));

		ACell read = engine.jobs().invokeOperation("v/ops/agent/history",
			Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, prefixed), owner)
			.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "found"));
		assertEquals("Prefixed session", RT.getIn(agent.session(sid).getRecord(), "meta", "title").toString());

		ACell deleted = engine.jobs().invokeOperation("v/ops/agent/delete-session",
			Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, prefixed), owner)
			.awaitResult(5000);
		assertEquals(sid, RT.getIn(deleted, Fields.SESSION_ID));
		assertNull(agent.session(sid).getRecord());
	}

	@Test
	public void testAnAgentReadsItsOwnHistoryWithoutRawReadCap() {
		AString agentId = Strings.create("past-session-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob older = Blob.fromHex("10000000000000000000000000000001");
		Blob newer = Blob.fromHex("10000000000000000000000000000002");
		Blob current = Blob.fromHex("10000000000000000000000000000003");
		setConversation(agent, older,
			turn("user", "  Older\n topic  ", 100),
			turn("assistant", "older answer", 110));
		setConversation(agent, newer,
			turn("user", "Newest topic", 200),
			turn("assistant", "newest answer", 210));
		setConversation(agent, current,
			turn("user", "current topic", 300),
			turn("assistant", "current answer", 310));

		AVector<ACell> caps = Vectors.of(
			Capability.create(Strings.create("v/ops/agent/sessions"), Strings.create("invoke")),
			Capability.create(Strings.create("v/ops/agent/history"), Strings.create("invoke")));
		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(caps);
		ACell listed = engine.jobs().invokeOperation(
			"v/ops/agent/sessions", Maps.empty(), scoped).awaitResult(5000);
		AVector<ACell> sessions = RT.ensureVector(RT.getIn(listed, "sessions"));
		assertEquals(2, sessions.count(), "the listing is of the other sessions");
		assertEquals(newer, RT.getIn(sessions.get(0), Fields.SESSION_ID));
		assertEquals("Newest topic", RT.getIn(sessions.get(0), "title").toString());
		assertEquals("Older topic", RT.getIn(sessions.get(1), "title").toString());
		assertEquals(2L, ((CVMLong) RT.getIn(sessions.get(0), "turnCount")).longValue());

		RequestContext inOlder = RequestContext.ofAgent(ALICE_DID, agentId).withSessionId(older).withCaps(caps);
		ACell here = readHistory(inOlder, Maps.empty());
		assertEquals(older, RT.getIn(here, Fields.SESSION_ID), "the session it is in, newest or not");
		assertEquals(List.of("  Older\n topic  ", "older answer"), contents(entries(here)), "as stored");

		RequestContext noSession = RequestContext.ofAgent(ALICE_DID, agentId).withCaps(caps);
		ACell newest = readHistory(noSession, Maps.empty());
		assertEquals(current, RT.getIn(newest, Fields.SESSION_ID), "outside a session, the newest");
		assertEquals(List.of("current topic", "current answer"), contents(entries(newest)));
	}

	@Test
	public void testMissingAndPolicyHiddenHistoriesAreIndistinguishable() {
		AString agentId = Strings.create("private-past-session-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob visible = Blob.fromHex("20000000000000000000000000000001");
		Blob hidden = Blob.fromHex("20000000000000000000000000000002");
		Blob current = Blob.fromHex("20000000000000000000000000000003");
		Blob missing = Blob.fromHex("20000000000000000000000000000004");
		for (Blob sid : new Blob[] {visible, hidden, current}) {
			setConversation(agent, sid,
				turn("user", "question " + sid.toHexString(), 100),
				turn("assistant", "answer", 110));
		}

		AVector<ACell> caps = Vectors.of(
			Capability.create(Strings.create("v/ops/agent/history"), Strings.create("invoke")),
			Capability.create(Strings.create("v/ops/agent/sessions"), Strings.create("invoke")));
		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(caps);
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		try (AgentAdapter.SessionVisibilityRegistration ignored =
				adapter.registerSessionVisibilityPolicy(candidate -> {
					if (!ALICE_DID.equals(candidate.ownerDID())
							|| !agentId.equals(candidate.agentId())) return true;
					if (hidden.equals(candidate.sessionId())) {
						throw new IllegalStateException("policy unavailable");
					}
					return true;
				})) {
			ACell absent = readHistory(scoped, Maps.of(Fields.SESSION_ID, missing.toHexString()));
			ACell vetoed = readHistory(scoped, Maps.of(Fields.SESSION_ID, hidden.toHexString()));
			assertEquals(Maps.of("found", false), absent);
			assertEquals(absent, vetoed);
			assertEquals(CVMBool.TRUE, RT.getIn(readHistory(scoped, Maps.of(Fields.SESSION_ID, visible.toHexString())), "found"));
			assertEquals(CVMBool.TRUE, RT.getIn(readHistory(scoped, Maps.of(Fields.SESSION_ID, current.toHexString())), "found"),
				"an agent may name the session it is in");

			RequestContext insideHidden = RequestContext.ofAgent(ALICE_DID, agentId).withSessionId(hidden).withCaps(caps);
			assertEquals(absent, readHistory(insideHidden, Maps.empty()), "policy applies to the session it is in too");

			ACell listed = engine.jobs().invokeOperation(
				"v/ops/agent/sessions", Maps.empty(), scoped).awaitResult(5000);
			AVector<ACell> sessions = RT.ensureVector(RT.getIn(listed, "sessions"));
			assertEquals(1, sessions.count(), "current and policy-hidden sessions are not listed");
			assertEquals(visible, RT.getIn(sessions.get(0), Fields.SESSION_ID));
		}
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testHistoryNavigatesPositionsAcrossCompaction() {
		AString agentId = Strings.create("own-history-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob current = Blob.fromHex("30000000000000000000000000000001");
		agent.sessions().create(current, Strings.create("test-caller"), null);
		assertTrue(agent.session(current).updateFrames(null, frames -> {
			AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "first question", 100),
				turn("assistant", "first answer", 110), turn("user", "second question", 120),
				turn("assistant", "second answer", 130)));
			root = GoalTreeContext.compactFrame(root, "First summary.");
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "third question", 140),
				turn("assistant", "third answer", 150)));
			root = GoalTreeContext.compactFrame(root, "Second summary.");
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "live question", 160),
				turn("assistant", "live answer", 170)));
			return frames.assoc(0, root);
		}));

		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(Vectors.of(
				Capability.create(Strings.create("v/ops/agent/history"), Strings.create("invoke"))));
		AMap<AString, ACell> before = agent.getRecord();
		AMap<AString, ACell> root = RT.ensureMap(RT.getIn(agent.session(current).getRecord(), Fields.FRAMES, CVMLong.ZERO));
		AVector<ACell> stored = GoalTreeContext.history(root);

		ACell whole = readHistory(scoped, Maps.empty());
		assertEquals(stored, entries(whole), "every entry, in the context or not, as stored");
		assertEquals(CVMLong.ZERO, RT.getIn(whole, "start"));
		assertNull(RT.getIn(whole, "next"));

		ACell newest = readHistory(scoped, Maps.of(Fields.LIMIT, 3L));
		assertEquals(stored.slice(7, 10), entries(newest), "no range is the newest entries");
		assertEquals(CVMLong.create(7), RT.getIn(newest, "start"));
		assertNull(RT.getIn(newest, "next"), "nothing newer remains");

		ACell back = readHistory(scoped, Maps.of("end", RT.getIn(newest, "start"), Fields.LIMIT, 3L));
		assertEquals(stored.slice(4, 7), entries(back), "going back: the returned start as end");
		assertEquals(CVMLong.create(4), RT.getIn(back, "start"));

		ACell forward = readHistory(scoped, Maps.of("start", 0L, "end", 7L, Fields.LIMIT, 3L));
		assertEquals(stored.slice(0, 3), entries(forward));
		assertNull(RT.getIn(forward, "start"), "the caller already knows it");
		assertEquals(CVMLong.create(3), RT.getIn(forward, "next"), "the range was longer than limit");
		ACell rest = readHistory(scoped, Maps.of("start", 3L, "end", 7L, Fields.LIMIT, 4L));
		assertEquals(stored.slice(3, 7), entries(rest));
		assertNull(RT.getIn(rest, "next"));

		ACell fromHere = readHistory(scoped, Maps.of("start", 8L));
		assertEquals(stored.slice(8, 10), entries(fromHere), "start alone reads forward");

		// What the agent sees names the positions its summary stands for, and those read them back.
		String marker = String.valueOf(RT.getIn(ConversationRenderer.renderFull(root).get(0), "content"));
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\[Compacted: turns (\\d+)–(\\d+)\\] Second summary\\.$").matcher(marker);
		assertTrue(m.matches(), "the marker names its turns: " + marker);
		AVector<ACell> named = entries(readHistory(scoped,
			Maps.of("start", Long.parseLong(m.group(1)), "end", Long.parseLong(m.group(2)) + 1)));
		assertEquals(stored.slice(4, 7), named, "the first summary and the turns after it");
		assertEquals(List.of(CVMLong.ZERO, CVMLong.create(4)), RT.getIn(named.get(0), "historyRange"),
			"the summary among them names its own range");

		assertEquals(before, agent.getRecord(), "reading changes nothing");
	}

	@Test
	public void testHistoryReturnsEveryEntryWhole() {
		AString agentId = Strings.create("whole-history-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob sid = Blob.fromHex("31000000000000000000000000000001");
		String longFailure = "Error: " + "x".repeat(ConversationRenderer.MAX_TOOL_FAILURE_CHARS * 10);
		AVector<ACell> turns = Vectors.of(
			turn("user", "question", 100),
			Maps.of("role", "assistant", "toolCalls", Vectors.of(Maps.of("id", "c1", "name", "lookup")),
				Fields.PROVIDER_STATE, Maps.of("opaque", "kept")),
			Maps.of("role", "tool", "id", "c1", "name", "lookup", "content", longFailure, "isError", true),
			Maps.of("role", "tool", "id", "c2", "name", "fetch", "structuredContent", Maps.of("value", 1L)),
			turn("system", "a diagnostic", 120),
			turn("user", "no answer yet", 130));
		setConversation(agent, sid, turns.toArray(new ACell[0]));

		ACell read = readHistory(RequestContext.of(ALICE_DID), Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, sid.toHexString()));
		assertEquals(turns, entries(read), "tool activity, diagnostics and the unanswered turn, all unchanged");
	}

	@Test
	public void testHistoryRangesClampToTheEndAndRefuseNonsense() {
		AString agentId = Strings.create("range-history-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob sid = Blob.fromHex("32000000000000000000000000000001");
		Blob empty = Blob.fromHex("32000000000000000000000000000002");
		setConversation(agent, sid, turn("user", "one", 100), turn("assistant", "two", 110));
		agent.sessions().create(empty, Strings.create("test-caller"), null);
		RequestContext owner = RequestContext.of(ALICE_DID);
		AMap<AString, ACell> target = Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, sid.toHexString());

		ACell past = readHistory(owner, target.assoc(Strings.create("start"), CVMLong.create(50)));
		assertEquals(0, entries(past).count());
		ACell overlong = readHistory(owner, target.assoc(Strings.create("end"), CVMLong.create(50)));
		assertEquals(2, entries(overlong).count());
		assertEquals(CVMLong.ZERO, RT.getIn(overlong, "start"), "a clamped end leaves the caller no other way to know");

		ACell nothing = readHistory(owner, Maps.of(Fields.AGENT_ID, agentId, Fields.SESSION_ID, empty.toHexString()));
		assertEquals(CVMBool.TRUE, RT.getIn(nothing, "found"));
		assertEquals(0, entries(nothing).count());

		assertHistoryRefused(owner, target.assoc(Strings.create("start"), CVMLong.create(-1)),
			AgentAdapter.HISTORY_POSITION_INVALID.formatted("start"));
		assertHistoryRefused(owner, target.assoc(Strings.create("end"), Strings.create("soon")),
			AgentAdapter.HISTORY_POSITION_INVALID.formatted("end"));
		assertHistoryRefused(owner, target.assoc(Strings.create("start"), CVMLong.create(2)).assoc(Strings.create("end"), CVMLong.create(1)),
			AgentAdapter.HISTORY_RANGE_INVALID);
	}

	private void assertHistoryRefused(RequestContext ctx, AMap<AString, ACell> input, String reason) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/history", input, ctx);
		assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(5000));
		assertTrue(job.getErrorMessage().contains(reason), job.getErrorMessage());
	}

	private ACell readHistory(RequestContext ctx, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation("v/ops/agent/history", input, ctx).awaitResult(5000);
	}

	private static AVector<ACell> entries(ACell read) {
		return RT.ensureVector(RT.getIn(read, "entries"));
	}

	private static List<String> contents(AVector<ACell> messages) {
		List<String> out = new ArrayList<>();
		for (ACell m : messages) out.add(String.valueOf(RT.getIn(m, "content")));
		return out;
	}

	// ========== legacy agent:sessionRead ==========

	@Test
	public void testSessionReadIsSelfScopedExcludesCurrentAndNeedsNoRawReadCap() {
		AString agentId = Strings.create("legacy-read-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob older = Blob.fromHex("40000000000000000000000000000001");
		Blob newer = Blob.fromHex("40000000000000000000000000000002");
		Blob current = Blob.fromHex("40000000000000000000000000000003");
		setConversation(agent, older,
			turn("user", "Older topic", 100),
			turn("assistant", "older answer", 110));
		setConversation(agent, newer,
			turn("user", "Newest topic", 200),
			turn("assistant", "newest answer", 210));
		setConversation(agent, current,
			turn("user", "current topic", 300),
			turn("assistant", "current answer", 310));

		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(Vectors.of(
				Capability.create(Strings.create("v/ops/agent/session-read"), Strings.create("invoke"))));
		ACell read = engine.jobs().invokeOperation(
			"v/ops/agent/session-read", Maps.empty(), scoped).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "found"));
		assertEquals(newer, RT.getIn(read, Fields.SESSION_ID));
		assertEquals("Newest topic", RT.getIn(read, "title").toString());
		assertEquals(CVMLong.create(2), RT.getIn(read, "turnCount"));
		assertEquals(List.of("Newest topic", "newest answer"), contents(RT.ensureVector(RT.getIn(read, Fields.MESSAGES))));
	}

	@Test
	public void testSessionReadMissingCurrentAndPolicyVetoAreIndistinguishable() {
		AString agentId = Strings.create("legacy-private-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob visible = Blob.fromHex("41000000000000000000000000000001");
		Blob hidden = Blob.fromHex("41000000000000000000000000000002");
		Blob current = Blob.fromHex("41000000000000000000000000000003");
		Blob missing = Blob.fromHex("41000000000000000000000000000004");
		for (Blob sid : new Blob[] {visible, hidden, current}) {
			setConversation(agent, sid,
				turn("user", "question " + sid.toHexString(), 100),
				turn("assistant", "answer", 110));
		}

		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(Vectors.of(
				Capability.create(Strings.create("v/ops/agent/session-read"), Strings.create("invoke"))));
		AgentAdapter adapter = (AgentAdapter) engine.getAdapter("agent");
		try (AgentAdapter.SessionVisibilityRegistration ignored =
				adapter.registerSessionVisibilityPolicy(candidate -> {
					if (!ALICE_DID.equals(candidate.ownerDID())
							|| !agentId.equals(candidate.agentId())) return true;
					if (hidden.equals(candidate.sessionId())) {
						throw new IllegalStateException("policy unavailable");
					}
					return true;
				})) {
			ACell absent = readPastSession(scoped, missing);
			assertEquals(Maps.of("found", false), absent);
			assertEquals(absent, readPastSession(scoped, current));
			assertEquals(absent, readPastSession(scoped, hidden));
			assertEquals(CVMBool.TRUE, RT.getIn(readPastSession(scoped, visible), "found"));
		}
	}

	@SuppressWarnings("unchecked")
	@Test
	public void testSessionReadReadsBackTheCompactedPartOfTheSessionItIsIn() {
		AString agentId = Strings.create("legacy-own-history-agent");
		Agent agent = TestAgents.ensure(engine.getVenueState().users().ensure(ALICE_DID),
			agentId, Maps.empty(), null);
		Blob current = Blob.fromHex("42000000000000000000000000000001");
		Blob plain = Blob.fromHex("42000000000000000000000000000002");
		agent.sessions().create(current, Strings.create("test-caller"), null);
		assertTrue(agent.session(current).updateFrames(null, frames -> {
			AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "first question", 100),
				turn("assistant", "first answer", 110), turn("user", "second question", 120),
				turn("assistant", "second answer", 130)));
			root = GoalTreeContext.compactFrame(root, "First summary.");
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "third question", 140),
				turn("assistant", "third answer", 150)));
			root = GoalTreeContext.compactFrame(root, "Second summary.");
			root = GoalTreeContext.appendTurns(root, Vectors.of(turn("user", "live question", 160),
				turn("assistant", "live answer", 170)));
			return frames.assoc(0, root);
		}));
		setConversation(agent, plain, turn("user", "never compacted", 100), turn("assistant", "fine", 110));

		RequestContext scoped = RequestContext.ofAgent(ALICE_DID, agentId)
			.withSessionId(current)
			.withCaps(Vectors.of(
				Capability.create(Strings.create("v/ops/agent/session-read"), Strings.create("invoke"))));
		AMap<AString, ACell> before = agent.getRecord();

		ACell read = readCurrent(scoped, Maps.empty());
		assertEquals(CVMBool.TRUE, RT.getIn(read, "current"));
		AVector<ACell> messages = RT.ensureVector(RT.getIn(read, Fields.MESSAGES));
		assertEquals(3, messages.count(), "the second summary's turns, the live ones left out: " + messages);
		assertEquals(CVMBool.TRUE, RT.getIn(messages.get(0), "compacted"), "a summary is never taken for something said");
		assertEquals(CVMLong.create(4), RT.getIn(messages.get(0), "turns"));
		assertEquals(List.of("third question", "third answer"), contents(messages.slice(1, 3)));

		AVector<ACell> opened = RT.ensureVector(RT.getIn(readCurrent(scoped, Maps.of("archiveDepth", 1L)), Fields.MESSAGES));
		assertEquals(List.of("first question", "first answer", "second question", "second answer",
			"third question", "third answer"), contents(opened), "every turn behind both summaries");

		ACell newest = readCurrent(scoped, Maps.of("archiveDepth", 1L, "maxTurns", 2L));
		assertEquals(List.of("third question", "third answer"), contents(RT.ensureVector(RT.getIn(newest, Fields.MESSAGES))));
		assertEquals(CVMBool.TRUE, RT.getIn(newest, "older"));
		ACell oldest = readCurrent(scoped, Maps.of("archiveDepth", 1L, "maxTurns", 2L, "skip", 4L));
		assertEquals(List.of("first question", "first answer"), contents(RT.ensureVector(RT.getIn(oldest, Fields.MESSAGES))));
		assertEquals(CVMBool.FALSE, RT.getIn(oldest, "older"), "paged back to the start");

		AVector<ACell> named = RT.ensureVector(RT.getIn(readCurrent(scoped, Maps.of("from", 4L, "to", 6L)), Fields.MESSAGES));
		assertEquals(3, named.count(), "the first summary and the turns after it: " + named);
		AVector<ACell> first = RT.ensureVector(RT.getIn(readCurrent(scoped,
			Maps.of("from", RT.getIn(named.get(0), "from"), "to", RT.getIn(named.get(0), "to"))), Fields.MESSAGES));
		assertEquals(List.of("first question", "first answer", "second question", "second answer"), contents(first),
			"the summary inside names its own turns, read the same way");
		Job inContext = engine.jobs().invokeOperation("v/ops/agent/session-read",
			Maps.of("current", true, "from", 0L, "to", 1000L), scoped);
		assertThrows(Exception.class, () -> inContext.awaitResult(5000), "turns in the context are not served again");

		assertEquals(before, agent.getRecord(), "reading back changes nothing");

		RequestContext inPlain = RequestContext.ofAgent(ALICE_DID, agentId).withSessionId(plain)
			.withCaps(Vectors.of(Capability.create(Strings.create("v/ops/agent/session-read"), Strings.create("invoke"))));
		assertEquals(0, RT.ensureVector(RT.getIn(readCurrent(inPlain, Maps.empty()), Fields.MESSAGES)).count(),
			"a session never compacted has nothing outside its context");
	}

	private ACell readCurrent(RequestContext ctx, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation("v/ops/agent/session-read",
			input.assoc(Strings.create("current"), CVMBool.TRUE), ctx).awaitResult(5000);
	}

	private ACell readPastSession(RequestContext ctx, Blob sid) {
		return engine.jobs().invokeOperation("v/ops/agent/session-read",
			Maps.of(Fields.SESSION_ID, sid.toHexString()), ctx).awaitResult(5000);
	}

	private static ACell turn(String role, String content, long ts) {
		return Maps.of("role", role, "content", content, "ts", ts);
	}

	@SuppressWarnings("unchecked")
	private static void setConversation(Agent agent, Blob sid, ACell... turns) {
		agent.sessions().create(sid, Strings.create("test-caller"), null);
		AVector<ACell> conversation = Vectors.empty();
		for (ACell turn : turns) conversation = conversation.conj(turn);
		final AVector<ACell> stored = conversation;
		assertTrue(agent.session(sid).updateFrames(null, frames -> {
			AMap<AString, ACell> root = (AMap<AString, ACell>) frames.get(0);
			return frames.assoc(0, GoalTreeContext.appendTurns(root, stored));
		}));
	}
}
