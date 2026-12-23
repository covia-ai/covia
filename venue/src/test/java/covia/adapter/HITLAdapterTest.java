package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Isolated;

import convex.auth.jwt.JWT;
import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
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
import covia.adapter.notify.NotificationAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.lattice.Caps;
import covia.lattice.Cap;
import covia.adapter.rule.RuleAdapter;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.grid.auth.UcanTokens;
import covia.grid.hitl.Hitl;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.Config;
import covia.venue.AgentWatch;
import covia.venue.TestAgents;
import covia.venue.TestEngine;
import covia.venue.TestLogs;
import covia.venue.User;

/**
 * HITL end-to-end (COG-16), driven through the {@link Hitl} builders — the
 * clean flow this adapter exists for:
 *
 * <pre>request (Job parks INPUT_REQUIRED) → respond → Job completion</pre>
 *
 * Includes the adversarial set: delivery without a hitl/request delegation,
 * non-target respond, echo of untriggered/unoffered grants, answer-shape
 * violations, respond-after-expiry, and cancel. Domain-rule edge cases are
 * unit-tested engine-free in {@code HitlValidationTest}.
 *
 * <p>Per-test key pairs isolate user namespaces on the shared engine.
 * Isolated because the tests injecting venue faults silence the logger that
 * reports them.</p>
 */
@Isolated("silences the AAdapter logger")
public class HITLAdapterTest {

	private static final Engine engine = TestEngine.ENGINE;

	private AKeyPair BOB_KP;
	private AString ALICE_DID;
	private AString BOB_DID;
	private RequestContext ALICE;
	private RequestContext BOB;

	private static final long HOUR = 3600;

	@BeforeEach
	public void setup(TestInfo info) {
		BOB_KP = AKeyPair.generate();
		String method = info.getTestMethod().map(m -> m.getName()).orElse("unknown");
		ALICE_DID = TestEngine.uniqueManagedDID("hitl-" + method);
		engine.getVenueState().users().ensure(ALICE_DID);
		BOB_DID = UCAN.toDIDKey(BOB_KP.getAccountKey());
		ALICE = RequestContext.of(ALICE_DID);
		BOB = RequestContext.of(BOB_DID);
	}

	// ========== Helpers ==========

	private Job request(RequestContext ctx, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation("v/ops/hitl/request", input, ctx);
	}

	private ACell respond(RequestContext ctx, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation("v/ops/hitl/respond", input, ctx).awaitResult(5000);
	}

	private AMap<AString, ACell> readRecord(RequestContext ctx, String id) {
		ACell result = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "h/" + id), ctx).awaitResult(5000);
		if (!CVMBool.TRUE.equals(RT.getIn(result, "exists"))) return null;
		return RT.castMap(RT.getIn(result, "value"));
	}

	// ========== The clean drive: request → respond → completion ==========

	/** A delegate acting as the user asks as the user: the request and its job are the user's own. */
	@Test
	public void testADelegatesRequestIsTheUsers() {
		AKeyPair ownerKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		engine.getVenueState().users().ensure(owner);
		AString grant = UCAN.create(ownerKey, BOB_KP.getAccountKey(), System.currentTimeMillis() / 1000 + HOUR,
			Vectors.of(Capability.create(owner, Abilities.ADMIN_SUDO),
				Capability.create(Strings.create(owner + "/v/ops/hitl/request"), Strings.create("invoke"))),
			Vectors.empty()).toJWT(ownerKey);
		RequestContext delegate = engine.sudoContext(engine.withTransportGrants(
			BOB, Vectors.of(grant)), owner);

		Job job = request(delegate, Hitl.request("For the owner").ask(Hitl.approval("ok", "OK?").required()).build());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(), job.getErrorMessage());
		AMap<AString, ACell> record = engine.getVenueState().users().user(owner).inbox()
			.get(job.getID());
		assertNull(record.get(Hitl.CALLER), "the user asked itself, so its own inbox's request names no other caller");
		assertEquals(owner, job.getCaller());
		assertEquals(owner, covia.venue.JobManager.accountOf(job), "and the request's job is the user's");
		job.cancel();
	}

	/**
	 * A request records the route that carried it beside its caller, as an
	 * agent's turn does, so a request through a token or a callable is not taken
	 * for its caller's own. The route is venue-internal (AGENT_LOOP.md §6.3).
	 */
	@Test
	public void testARequestRecordsTheRouteThatCarriedIt() {
		Job direct = request(ALICE, Hitl.request("Direct").ask(Hitl.approval("ok", "OK?").required()).build());
		assertEquals(Status.INPUT_REQUIRED, direct.getStatus(), direct.getErrorMessage());
		assertEquals(ALICE.getRoute(), readRecord(ALICE, direct.getID().toHexString()).get(Fields.ROUTE),
			"a direct request's route says it was direct");

		String bearer = RT.getIn(engine.jobs().invokeOperation("v/ops/token/create", Maps.of(
			Fields.NAME, "outside-bot", Fields.ACCESS, Maps.of("test", Maps.empty()),
			Fields.CAPS, Vectors.of(Capability.create(Strings.create("v/ops/hitl/request"), Abilities.INVOKE))),
			ALICE).awaitResult(5000), Fields.TOKEN).toString();
		RequestContext viaToken = engine.tokenContext(engine.tokens().lookup(bearer));
		assertNotNull(viaToken.getRoute());
		Job carried = request(viaToken, Hitl.request("Through the token").ask(Hitl.approval("ok", "OK?").required()).build());
		assertEquals(Status.INPUT_REQUIRED, carried.getStatus(), carried.getErrorMessage());
		AMap<AString, ACell> record = readRecord(ALICE, carried.getID().toHexString());
		assertEquals(ALICE_DID, covia.grid.Attribution.caller(record, ALICE_DID), "a request through a token is its issuer's");
		assertEquals(viaToken.getRoute(), record.get(Fields.ROUTE), "and its route says the token carried it");
		assertFalse(record.toString().contains(bearer), "the bearer is never recorded");

		// The inbox's listing says, for whoever lists it, where each request came from
		AVector<ACell> items = RT.ensureVector(RT.getIn(engine.jobs().invokeOperation("v/ops/hitl/list",
			Maps.of("status", "open"), ALICE).awaitResult(5000), Hitl.ITEMS));
		covia.venue.Provenance.Reader alice = covia.venue.Provenance.Reader.person(engine, ALICE_DID);
		String fromToken = null, fromDirect = null;
		for (ACell item : items) {
			Object id = RT.getIn(item, Hitl.ID);
			String from = String.valueOf(RT.getIn(item, Hitl.FROM));
			if (String.valueOf(id).equals(String.valueOf(RT.getIn(record, Hitl.ID)))) fromToken = from;
			if (String.valueOf(id).equals(String.valueOf(RT.getIn(readRecord(ALICE, direct.getID().toHexString()), Hitl.ID)))) fromDirect = from;
		}
		assertEquals(covia.venue.Provenance.of(record.assoc(Fields.CALLER, ALICE_DID)).text(alice), fromToken);
		assertTrue(fromToken.startsWith(covia.venue.Provenance.YOU + " via token"), fromToken);
		assertTrue(fromToken.contains("x/token/outside-bot"), "it names the token by a reference Alice can use: " + fromToken);
		assertEquals(covia.venue.Provenance.YOU + " directly", fromDirect);
		direct.cancel();
		carried.cancel();
	}

	@Test
	public void testAnswerLifecycle() {
		// 1. Request — the Job parks awaiting the human.
		Job job = request(ALICE, Hitl.request("Pay invoice")
			.description("Invoice INV-1 for testing")
			.ask(Hitl.approval("pay", "Approve payment?").required())
			.build());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(),
			"a delivered HITL request parks the job awaiting the human");
		String id = job.getID().toHexString();

		AMap<AString, ACell> record = readRecord(ALICE, id);
		assertNotNull(record, "the record must land in the target's h/ inbox");
		assertEquals(Hitl.OPEN, record.get(Hitl.STATUS));
		assertNull(record.get(Hitl.CALLER), "a user asking itself: its inbox's record leaves the caller out");
		assertEquals(ALICE_DID, covia.grid.Attribution.caller(record, ALICE_DID),
			"caller is the VERIFIED caller identity, venue-set");
		assertNull(record.get(Hitl.OWNER), "and names no owner");
		assertEquals(ALICE_DID, RT.getIn(engine.jobs().adapterData(job), HITLAdapter.TARGET),
			"the job keeps whom its request went to, outside its record");

		// The inbox listing shows the open ask.
		ACell list = engine.jobs().invokeOperation("v/ops/hitl/list",
			Maps.of("status", "open"), ALICE).awaitResult(5000);
		assertTrue(RT.ensureLong(RT.getIn(list, "count")).longValue() >= 1);

		// 2. Respond — the inbox owner answers.
		respond(ALICE, Hitl.answer(id)
			.answer("pay", true)
			.comment("approved")
			.build());

		// 3. Completion — the requester's Job resolves with the response.
		assertEquals(Status.COMPLETE, job.getStatus());
		ACell output = job.getOutput();
		assertEquals(CVMBool.TRUE, RT.getIn(output, "answers", "pay"));
		assertEquals(Blob.fromHex(id), RT.getIn(output, "id"), "the result names its request by its id");
		assertEquals(Hitl.ANSWERED, readRecord(ALICE, id).get(Hitl.STATUS));
		assertNull(engine.jobs().adapterData(job), "a finished job keeps no adapter data");
	}

	@Test
	public void testAgentToolReturnsImmediatelyAndAnswerReentersAsSessionMessage() {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, "hitl-agent",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm",
				"caps", "unrestricted",
				Fields.TOOLS, Vectors.of(Strings.create("v/ops/hitl/request")))),
			ALICE).awaitResult(5000);
		User owner = engine.getVenueState().users().user(ALICE_DID);
		Agent agent = owner.agent("hitl-agent");
		Blob sid = Blob.fromHex("a11ce000a11ce000a11ce000a11ce000");
		agent.sessions().create(sid, ALICE_DID, null);

		AMap<AString, ACell> ask = Hitl.request("Choose a path")
			.ask(Hitl.choice("path", "Which path?")
				.option("left", "Left").option("right", "Right").required())
			.build();
		AMap<AString, ACell> stepped = RT.ensureMap(engine.jobs().invokeOperation(
			"v/ops/agent/step", Maps.of(
				Fields.AGENT_ID, "hitl-agent",
				Fields.SESSION_ID, sid.toHexString(),
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of(
					"id", "ask-human", "name", "hitl_request", "arguments", ask)))),
			ALICE).awaitResult(5000));
		ACell call = RT.ensureVector(stepped.get(Fields.CALLS)).get(0);
		AMap<AString, ACell> receipt = RT.ensureMap(RT.getIn(call, Fields.RESULT));
		assertEquals(Status.INPUT_REQUIRED, receipt.get(Fields.STATUS));
		Blob id = assertInstanceOf(Blob.class, receipt.get(Fields.ID), "the agent must receive the durable request handle immediately");
		Job request = engine.jobs().getJob(id);
		assertNotNull(request);
		assertEquals(Status.INPUT_REQUIRED, request.getStatus());
		assertTrue(agent.getPending().containsKey(request.getID()));
		AgentAdapter agents = (AgentAdapter) engine.getAdapter("agent");
		assertEquals(Maps.of(Fields.INPUT, 1, Fields.AUTH, 0),
			agents.agentInfo(ALICE, Strings.create("hitl-agent")).get(Fields.AWAITING),
			"the real agent tool path must expose its parked HITL job");
		AMap<AString, ACell> record = readRecord(ALICE, id.toString());
		assertEquals(Strings.create("hitl-agent"), record.get(Hitl.AGENT));
		assertEquals(sid, record.get(Fields.SESSION_ID));

		// The answer reaches the agent as a message from the responder, carried as
		// the answering request was
		RequestContext carried = ALICE.via(Strings.create("test"), Maps.of(Fields.NAME, Strings.create("phone")));
		try (AgentWatch watch = AgentWatch.open(engine, ALICE_DID, "hitl-agent")) {
			respond(carried, Hitl.answer(id.toString()).answer("path", "left").build());
			assertEquals(Status.COMPLETE, request.getStatus());
			assertFalse(agent.getPending().containsKey(request.getID()));
			assertEquals(Maps.of(Fields.INPUT, 0, Fields.AUTH, 0),
				agents.agentInfo(ALICE, Strings.create("hitl-agent")).get(Fields.AWAITING));
			watch.awaitCycles(1);
		}
		AVector<ACell> turns = covia.adapter.agent.GoalTreeContext.activeConversation(RT.ensureMap(
			RT.getIn(owner.agent("hitl-agent").session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
		String conversation = turns.toString();
		assertTrue(conversation.contains(id.toString()) && conversation.contains("left"),
			"the human answer must arrive in the asking session: " + conversation);
		ACell answer = null;
		for (ACell turn : turns) {
			if ("user".equals(String.valueOf(RT.getIn(turn, "role"))) && turn.toString().contains("left")) answer = turn;
		}
		assertNotNull(answer, conversation);
		assertEquals(ALICE_DID, RT.getIn(answer, Fields.CALLER));
		assertEquals(carried.getRoute(), RT.getIn(answer, Fields.ROUTE), "the answer keeps its request's route");
	}

	@Test
	public void resolutionAndSessionDeliveryRollbackTogetherAndSurviveRestart() throws Exception {
		// The injected delivery failure is a fault, logged at ERROR where it is reported
		TestLogs.quiet(covia.exception.FaultException.class, this::resolutionAndSessionDeliveryRollBackTogether);
	}

	private void resolutionAndSessionDeliveryRollBackTogether() throws Exception {
		AMap<AString, ACell> config = Maps.of(Config.PORT, 0, Config.BIND_ADDRESS, "127.0.0.1",
			Config.STORE, covia.venue.TestTemp.etchFile("hitl-rollback").toString(), Config.SEED, AKeyPair.createSeeded(7481).getSeed().toHexString());
		AString owner = Strings.create("did:test:atomic-hitl");
		Blob sid = Blob.fromHex("a11ce000a11ce000a11ce000a11ce000");
		var failAppend = new java.util.concurrent.atomic.AtomicBoolean(true);
		var requestId = new java.util.concurrent.atomic.AtomicReference<Blob>();
		var wakes = new java.util.concurrent.atomic.AtomicInteger();
		var first = covia.venue.server.VenueServer.launch(config);
		try {
			Engine e = first.getEngine();
			Engine.addDemoAssets(e);
			e.getVenueState().users().ensure(owner);
			e.registerAdapter(new AgentAdapter() {
				@Override public boolean appendSessionMessage(covia.venue.Users draft, AString user, AString agent, Blob session,
						AString caller, Blob job, ACell message, AVector<ACell> route, AString source) {
					assertEquals(Status.COMPLETE, draft.user(owner).jobs().getRecord(requestId.get()).get(Fields.STATUS),
						"the final Job result must be part of the same draft as the inbox and session");
					if (failAppend.get()) {
						assertEquals(Status.INPUT_REQUIRED, e.getVenueState().users().user(owner).jobs().getRecord(requestId.get()).get(Fields.STATUS));
						assertEquals(Hitl.OPEN, e.getVenueState().users().user(owner).inbox().get(requestId.get()).get(Hitl.STATUS));
						assertTrue(e.getVenueState().users().user(owner).agent("asker").session(sid).pending().isEmpty());
					}
					boolean appended = super.appendSessionMessage(draft,user,agent,session,caller,job,message,route,source);
					assertFalse(draft.user(owner).agent("asker").getPending().containsKey(requestId.get()),
						"the draft must clear the completed wait before post-commit notifications");
					if (failAppend.get()) throw new IllegalStateException("injected delivery failure");
					return appended;
				}
				@Override public java.util.concurrent.CompletableFuture<ACell> wakeAgent(AString user, AString agent) {
					wakes.incrementAndGet(); return java.util.concurrent.CompletableFuture.completedFuture(null);
				}
			});
			var ctx = RequestContext.of(owner);
			e.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "asker", Fields.CONFIG,
				Maps.of(Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm")), ctx).awaitResult(5000);
			var agent = e.getVenueState().users().user(owner).agent("asker");
			agent.sessions().create(sid, owner, null);
			Job ask = e.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Atomic answer")
				.ask(Hitl.approval("yes", "Continue?").required()).build(), RequestContext.ofAgent(owner, Strings.create("asker")).withSessionId(sid));
			assertTrue(agent.getPending().containsKey(ask.getID()), "the agent request must own a durable wait");
			requestId.set(ask.getID());
			var answer = Hitl.answer(requestId.get().toString()).answer("yes", true).build();
			assertThrows(JobFailedException.class, () -> e.jobs().invokeOperation("v/ops/hitl/respond", answer, ctx).awaitResult(5000));
			assertEquals(Hitl.OPEN, e.getVenueState().users().user(owner).inbox().get(requestId.get()).get(Hitl.STATUS));
			assertTrue(agent.session(sid).pending().isEmpty());
			assertEquals(Status.INPUT_REQUIRED, ask.getStatus());
			assertTrue(agent.getPending().containsKey(ask.getID()), "a rolled-back resolution must retain its wait");
			failAppend.set(false);
			wakes.set(0);
			var responses = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Boolean>>();
			var failures = new java.util.concurrent.ConcurrentLinkedQueue<String>();
			for (int n=0; n<6; n++) responses.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> {
				try { e.jobs().invokeOperation("v/ops/hitl/respond", answer, ctx).awaitResult(5000); return true; }
				catch (JobFailedException expected) { failures.add(expected.getMessage()); return false; }
			}));
			int accepted = 0;
			for (var response : responses) if (response.get(10, java.util.concurrent.TimeUnit.SECONDS)) accepted++;
			assertEquals(1, accepted, failures.toString());
			assertEquals(1, wakes.get());
			assertEquals(1, agent.session(sid).pending().count());
			assertNull(RT.getIn(agent.session(sid).pending().get(0), Fields.JOB_ID), "a resolved request must not make its independent message disposable");
			assertEquals(Status.COMPLETE, ask.getStatus());
		} finally { first.close(); }
		var second = covia.venue.server.VenueServer.launch(config);
		try {
			var agent = second.getEngine().getVenueState().users().user(owner).agent("asker");
			// The restarted venue wakes the agent as it boots: the cycle may already have run.
			try (AgentWatch watch = AgentWatch.open(second.getEngine(), owner, "asker")) {
				watch.awaitState("a timeline entry", () -> agent.getTimeline() != null && agent.getTimeline().count() >= 1);
			}
			assertTrue(agent.session(sid).getRecord().toString().contains(requestId.get().toString()), "the resolved answer must survive restart before wake");
			assertEquals(Hitl.ANSWERED, second.getEngine().getVenueState().users().user(owner).inbox().get(requestId.get()).get(Hitl.STATUS));
		} finally { second.close(); }
	}

	// ========== Token transport (COG-19): self-sovereign cross-venue tokens ==========

	@Test
	public void resolutionCommitsFinalJobBeforeFlushAndSurvivesRestart() throws Exception {
		// The injected flush failure is a fault, logged at ERROR where it is reported
		TestLogs.quiet(covia.exception.FaultException.class, this::resolutionCommitsFinalJobBeforeFlush);
	}

	private void resolutionCommitsFinalJobBeforeFlush() throws Exception {
		var key = AKeyPair.generate();
		// A store whose durability barrier fails just after it has saved.
		class BarrierStore extends convex.core.store.MemoryStore {
			volatile boolean interruptCompletion;
			@Override public void flush() {
				super.flush();
				// Fail after saving: all domain records must already agree.
				if (interruptCompletion) throw new IllegalStateException("interrupted after persistence");
			}
		}
		Blob answered, rejected, expired;
		String token = UcanTokens.grant(BOB_KP, BOB_DID.toString(), BOB_DID + "/w/invoices/", "crud/read", HOUR);
		var store = new BarrierStore();
		{
			var first = TestEngine.application(store).mount(key, Maps.empty());
			first.start();
			try {
				Engine.addDemoAssets(first);
				first.getVenueState().users().ensure(BOB_DID);
				Job answer = first.jobs().invokeOperation("v/ops/hitl/request", tokenRequest(BOB_DID), BOB);
				Job reject = first.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Reject me")
					.ask(Hitl.approval("yes", "Continue?")).build(), BOB);
				Job expire = first.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Expire me")
					.ask(Hitl.approval("yes", "Continue?")).build(), BOB);
				answered = answer.getID(); rejected = reject.getID(); expired = expire.getID();
				store.interruptCompletion = true;
				Job answering = first.jobs().invokeOperation("v/ops/hitl/respond", tokenAnswer(answered.toHexString(), token), BOB);
				first.jobs().invokeOperation("v/ops/hitl/respond", Hitl.reject(rejected.toHexString(), "No"), BOB);
				User owner = first.getVenueState().users().user(BOB_DID);
				// As the venue does when the request's expiry event fires.
				var expiring = first.jobs().invokeInternal(HITLAdapter.EXPIRE_OP,
					HITLAdapter.expiryInput(BOB_DID, expired), first.venueContext());
				for (Job pending : java.util.List.of(answer, reject, expire)) {
					TestEngine.awaitJob(pending, Job::isFinished, 10_000, () -> "resolution includes the final Job record");
				}
				assertThrows(java.util.concurrent.ExecutionException.class, () -> answering.future().get(5, TimeUnit.SECONDS));
				assertThrows(java.util.concurrent.ExecutionException.class, () -> expiring.get(5, TimeUnit.SECONDS));
				assertEquals(Status.FAILED, answering.getStatus(), "flush failure is reported without indefinite recovery");
				assertEquals(Status.COMPLETE, answer.getStatus());
				assertEquals(Strings.create(token), RT.getIn(answer.getOutput(), Hitl.TOKENS, Strings.create("b-access")));
				assertFalse(owner.inbox().getAll().toString().contains(token), "h/ must never expose the signed token");
			} finally {
				// The final flush on close saves normally.
				store.interruptCompletion = false;
				first.close();
			}
		}
		{
			// A restart: a new application over what the store retained.
			var second = TestEngine.application(store).mount(key, Maps.empty()).start();
			try {
				Engine.addDemoAssets(second);
				second.jobs().recoverJobs();
				Job answer = second.jobs().getJob(answered, BOB);
				assertEquals(Status.COMPLETE, answer.getStatus());
				assertEquals(Strings.create(token), RT.getIn(answer.getOutput(), Hitl.TOKENS, Strings.create("b-access")));
				assertEquals(Status.FAILED, second.jobs().getJob(rejected, BOB).getStatus());
				assertEquals(Strings.create(String.format(HITLAdapter.REQUEST_REJECTED, BOB_DID) + HITLAdapter.THEIR_COMMENT + "No"),
					second.jobs().getJob(rejected, BOB).getData().get(Fields.ERROR));
				assertEquals(Strings.create(HITLAdapter.REQUEST_EXPIRED), second.jobs().getJob(expired, BOB).getData().get(Fields.ERROR));
			} finally { second.close(); }
		}
	}

	/** Builds a self-ask request carrying one token ask audienced to {@code aud}. */
	private AMap<AString, ACell> tokenRequest(AString aud) {
		return Maps.of(
			Hitl.TITLE, Strings.create("Cross-venue access"),
			Hitl.ASKS, Vectors.of(Maps.of(
				Hitl.ID,       Strings.create("b-access"),
				Hitl.TYPE,     Hitl.TOKEN_ASK,
				Hitl.PROMPT,   Strings.create("Grant the agent read on your invoices at venue B?"),
				Hitl.REQUIRED, CVMBool.TRUE,
				Hitl.TOKEN,    Maps.of(
					Hitl.CAPS,     Vectors.of(Maps.of(
						Hitl.WITH, Strings.create("did:web:b.example/w/invoices/"),
						Hitl.CAN,  Strings.create("crud/read"))),
					Hitl.AUDIENCE, aud,
					Hitl.VENUE,    Strings.create("did:web:b.example")))));
	}

	private AMap<AString, ACell> tokenAnswer(String id, String jwt) {
		return Maps.of(
			Hitl.ID, Strings.create(id),
			Hitl.OUTCOME, Hitl.ANSWER,
			Hitl.ANSWERS, Maps.of(Strings.create("b-access"), Strings.create(jwt)));
	}

	@Test
	public void testTokenAskTransportsSignedToken() {
		engine.getVenueState().users().ensure(BOB_DID);   // BOB is the self-sovereign responder
		AString agentDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey()); // requester/session audience

		Job job = request(BOB, tokenRequest(agentDID));
		assertEquals(Status.INPUT_REQUIRED, job.getStatus());
		String id = job.getID().toHexString();

		// BOB signs a self-sovereign UCAN with their OWN key (what the frontend does).
		String jwt = UcanTokens.grant(BOB_KP, agentDID.toString(),
			BOB_DID + "/w/invoices/", "crud/read", HOUR);

		respond(BOB, tokenAnswer(id, jwt));

		assertEquals(Status.COMPLETE, job.getStatus());
		ACell output = job.getOutput();
		// The signed token is delivered on the requester's job output, keyed by ask id.
		assertEquals(Strings.create(jwt), RT.getIn(output, Hitl.TOKENS, Strings.create("b-access")),
			"the transported token must reach the requester");
		// It is a secret: redacted from the job-output answers AND the durable record.
		assertNotEquals(Strings.create(jwt), RT.getIn(output, Hitl.ANSWERS, Strings.create("b-access")),
			"the raw token must not sit in the answers map");
		AMap<AString, ACell> rec = readRecord(BOB, id);
		assertNotEquals(Strings.create(jwt),
			RT.getIn(rec, Hitl.RESPONSE, Hitl.ANSWERS, Strings.create("b-access")),
			"the raw token must not be persisted in the durable inbox record");
	}

	@Test
	public void testTokenAskAcceptsLegacyTokenWithoutVersionOrProofs() {
		engine.getVenueState().users().ensure(BOB_DID);
		AString agentDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		Job job = request(BOB, tokenRequest(agentDID));
		String id = job.getID().toHexString();

		long exp = (System.currentTimeMillis() / 1000) + HOUR;
		AMap<AString, ACell> legacyClaims = Maps.of(
			UCAN.ISS, BOB_DID,
			UCAN.AUD, agentDID,
			UCAN.EXP, CVMLong.create(exp),
			UCAN.ATT, Vectors.of(Capability.create(
				Strings.create(BOB_DID + "/w/invoices/"), Capability.CRUD_READ)));
		AString jwt = JWT.signPublic(legacyClaims, BOB_KP);

		respond(BOB, tokenAnswer(id, jwt.toString()));
		assertEquals(Status.COMPLETE, job.getStatus());
		assertEquals(jwt, RT.getIn(job.getOutput(), Hitl.TOKENS, Strings.create("b-access")));
	}

	@Test
	public void testTokenAskRejectsWrongSigner() {
		engine.getVenueState().users().ensure(BOB_DID);
		AString agentDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		Job job = request(BOB, tokenRequest(agentDID));
		String id = job.getID().toHexString();

		// Signed by someone else's key — iss != the responder.
		String forged = UcanTokens.grant(AKeyPair.generate(), agentDID.toString(),
			BOB_DID + "/w/invoices/", "crud/read", HOUR);
		assertThrows(RuntimeException.class, () -> respond(BOB, tokenAnswer(id, forged)),
			"a token not signed by the responder must be refused");
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(), "the request stays open");
	}

	@Test
	public void testTokenAskRejectsWrongAudience() {
		engine.getVenueState().users().ensure(BOB_DID);
		AString agentDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		AString otherDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		Job job = request(BOB, tokenRequest(agentDID));
		String id = job.getID().toHexString();

		// Correctly signed by BOB, but audienced to the wrong principal.
		String misAud = UcanTokens.grant(BOB_KP, otherDID.toString(),
			BOB_DID + "/w/invoices/", "crud/read", HOUR);
		assertThrows(RuntimeException.class, () -> respond(BOB, tokenAnswer(id, misAud)),
			"a token audienced to someone other than the requester must be refused");
	}

	@Test
	public void testRejectFailsJob() {
		Job job = request(ALICE, Hitl.request("Pay?")
			.ask(Hitl.approval("pay", "Pay?").required()).build());
		String id = job.getID().toHexString();

		respond(ALICE, Hitl.reject(id, "Wrong PO"));

		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(String.format(HITLAdapter.REQUEST_REJECTED, ALICE_DID) + HITLAdapter.THEIR_COMMENT + "Wrong PO",
			job.getErrorMessage());
		assertTrue(job.getErrorMessage().contains("Wrong PO"),
			"the rejection reason must travel in the job error — the requester cannot read the inbox");
		assertEquals(Hitl.REJECTED, readRecord(ALICE, id).get(Hitl.STATUS));
	}

	@Test
	public void testRespondAcceptsPrefixedJobId() {
		// REST renders job ids 0x-prefixed; records key on bare hex. A pasted
		// job id must work for respond (live smoke-test finding).
		Job job = request(ALICE, Hitl.request("x").ask(Hitl.approval("ok", "OK?")).build());
		respond(ALICE, Hitl.answer("0x" + job.getID().toHexString()).answer("ok", true).build());
		assertEquals(Status.COMPLETE, job.getStatus());
	}

	// ========== Validation at the adapter boundary (adversarial) ==========

	@Test
	public void testAnswerValidationAdversarial() {
		Job job = request(ALICE, Hitl.request("Setup")
			.ask(Hitl.approval("pay", "Pay?").required())
			.ask(Hitl.choice("tier", "Tier?").option("fast", "Fast").option("best", "Best"))
			.build());
		String id = job.getID().toHexString();

		// Missing required ask
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("tier", "fast").build()));
		// Unknown option id
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("pay", true).answer("tier", "zzz").build()));
		// Unknown ask id
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("pay", true).answer("bogus", "x").build()));
		// Wrong answer shape for approval
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("pay", "yes").build()));

		// Failed responses left the record open and the job unfinished...
		assertEquals(Hitl.OPEN, readRecord(ALICE, id).get(Hitl.STATUS));
		assertFalse(job.isFinished());
		// ...and a valid response still resolves it.
		respond(ALICE, Hitl.answer(id).answer("pay", true).answer("tier", "fast").build());
		assertEquals(Status.COMPLETE, job.getStatus());
	}

	@Test
	public void testRequestValidationAdversarial() {
		// Empty asks — rejected synchronously, no record, no parked job.
		assertThrows(Exception.class, () -> request(ALICE, Hitl.request("t").build()));
		// Unknown ask type
		assertThrows(Exception.class, () -> request(ALICE,
			Maps.of(Hitl.TITLE, Strings.create("t"), Hitl.ASKS, Vectors.of(
				(ACell) Maps.of(Hitl.ID, Strings.create("a"),
					Hitl.TYPE, Strings.create("essay"), Hitl.PROMPT, Strings.create("p"))))));
		// Grants on a TEXT ask — a grant must ride an explicit choice
		assertThrows(Exception.class, () -> request(ALICE,
			Maps.of(Hitl.TITLE, Strings.create("t"), Hitl.ASKS, Vectors.of(
				(ACell) Hitl.text("a", "p").build().assoc(Hitl.GRANTS,
					Vectors.of((ACell) Hitl.grant("w/x", "crud/read")))))));
	}

	// ========== Echo-consent grants ==========

	@Test
	public void testEchoConsentGrants() {
		// ADVERSARIAL: echoing the grant while DENYING the approval — not triggered.
		Job denied = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build());
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(denied.getID().toHexString())
				.answer("access", false)
				.echo("w/reports/", "crud/read")
				.build()));
		assertFalse(denied.isFinished(), "a failed response must not resolve the job");

		// ADVERSARIAL: echoing a grant that was never offered.
		Job crafted = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build());
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(crafted.getID().toHexString())
				.answer("access", true)
				.echo("w/private/", "crud")
				.build()));

		// Approving WITHOUT echoing confers nothing.
		Job silent = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build());
		respond(ALICE, Hitl.answer(silent.getID().toHexString()).answer("access", true).build());
		assertEquals(Status.COMPLETE, silent.getStatus());
		assertNull(RT.getIn(silent.getOutput(), "token"), "no echo, no token");
		assertNull(RT.getIn(silent.getOutput(), "grants"));

		// Approve + echo → token issued, audienced to the requester, resource
		// canonicalised to the RESPONDER's namespace at issuance.
		Job granted = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build());
		respond(ALICE, Hitl.answer(granted.getID().toHexString())
			.answer("access", true)
			.echo("w/reports/", "crud/read")
			.build());
		assertEquals(Status.COMPLETE, granted.getStatus());
		AString jwt = RT.ensureString(RT.getIn(granted.getOutput(), "token"));
		assertNotNull(jwt, "echoed-and-triggered grants must issue a token");
		UCAN token = UCAN.fromJWT(jwt);
		assertEquals(ALICE_DID, token.getAudience(), "audience is the requester");
		assertEquals(Strings.create(ALICE_DID + "/w/reports/"),
			RT.getIn(token.getCapabilities().get(0), Capability.WITH));
	}

	/** The error of an answer that must be refused. */
	private String refusal(RequestContext ctx, AMap<AString, ACell> input) {
		Job answer = engine.jobs().invokeOperation("v/ops/hitl/respond", input, ctx);
		TestEngine.awaitJob(answer, Job::isFinished, 10000, () -> "hitl:respond never finished");
		assertEquals(Status.FAILED, answer.getStatus(), "the answer should be refused");
		return answer.getErrorMessage();
	}

	private RequestContext agent(String id, ACell caps) {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id, Fields.CONFIG,
			Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, caps)), ALICE).awaitResult(5000);
		return engine.context(ALICE_DID, Principals.agentDID(ALICE_DID, Strings.create(id)));
	}

	/**
	 * Answering is a rule every account starts with (RULES.md): only the owner
	 * in person to begin with. The owner lists an agent, which then answers
	 * and approves no more than it could grant itself; an agent of any caps
	 * that is not listed does not, and nobody answers what it asked itself.
	 */
	@Test
	public void answeringIsARuleTheOwnerHandsOverAndNeverToTheAsker() {
		RequestContext clerk = agent("clerk", Vectors.of(
			Capability.create(Strings.create("v/ops/"), Abilities.INVOKE),
			Capability.create(Strings.create("h/"), Abilities.HITL_RESPOND),
			Capability.create(Strings.create("w/reports/"), Strings.create("grant/crud/read"))));
		RequestContext steward = agent("steward", Caps.UNRESTRICTED);
		RequestContext asker = agent("asker", Caps.UNRESTRICTED);
		String notHer = RuleAdapter.NOT_THE_OWNER.formatted(ALICE_DID);

		Job reports = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build());
		AMap<AString, ACell> approve = Hitl.answer(reports.getID().toHexString())
			.answer("access", true).echo("w/reports/", "crud/read").build();
		assertTrue(refusal(clerk, approve).contains(notHer), "holding the ability is not being listed");
		assertTrue(refusal(steward, approve).contains(notHer), "nor is holding all of her authority");

		engine.jobs().invokeOperation("v/ops/rule/update", Maps.of(Fields.NAME, HITLAdapter.ANSWERS_RULE, Capability.NB,
			Maps.of(Cap.GATE, RuleAdapter.OWNER_GATE, Cap.ARGS, Maps.of(Fields.CALLERS,
				Vectors.of(clerk.getAuthorityDID(), asker.getAuthorityDID())))), ALICE).awaitResult(5000);
		assertTrue(refusal(steward, approve).contains(notHer), "listing one agent lists no other");
		respond(clerk, approve);
		assertEquals(Status.COMPLETE, reports.getStatus(), reports::getErrorMessage);
		assertNotNull(RT.getIn(reports.getOutput(), "token"), "it approves what it could grant itself");

		// It approves nothing it could not grant
		Job everything = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?").grant("w/private/", "crud")).build());
		try {
			assertTrue(refusal(clerk, Hitl.answer(everything.getID().toHexString())
				.answer("access", true).echo("w/private/", "crud").build()).startsWith(Engine.GRANT_BEYOND_SCOPE));
			assertEquals(Status.INPUT_REQUIRED, everything.getStatus(), "the request stays open");
		} finally {
			everything.cancel();
		}

		// A listed agent answers nothing it asked itself: somebody else does
		Job own = request(asker, Hitl.request("Mine").ask(Hitl.approval("go", "Go ahead?").required()).build());
		AMap<AString, ACell> go = Hitl.answer(own.getID().toHexString()).answer("go", true).build();
		assertEquals(HITLAdapter.OWN_REQUEST + asker.getAuthorityDID(), refusal(asker, go));
		assertEquals(Status.INPUT_REQUIRED, own.getStatus(), "the request stays open");
		respond(clerk, go);
		assertEquals(Status.COMPLETE, own.getStatus(), own::getErrorMessage);
	}

	/**
	 * Every concurrent answer approving a grant may mint one, but only the
	 * answer that resolves the request hands its token over, so the audit trail
	 * records exactly that grant.
	 */
	@Test
	public void testOnlyTheAnswerThatResolvesRecordsItsGrant() throws Exception {
		String venue = "hitl-audit.test.covia.example";
		Engine audited = Engine.createTemp(Maps.of(
			Config.HOSTNAME, Strings.create(venue),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.LOGGING, Maps.of(Config.AUDIT, true)));
		ch.qos.logback.classic.Logger auditLog =
			(ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(covia.venue.Audit.LOGGER);
		var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
		ch.qos.logback.classic.Level level = auditLog.getLevel();
		boolean additive = auditLog.isAdditive();
		captured.start();
		auditLog.setLevel(ch.qos.logback.classic.Level.INFO);
		auditLog.setAdditive(false);
		auditLog.addAppender(captured);
		try {
			Engine.addDemoAssets(audited);
			AString user = audited.managedUserDID(Strings.create("hitl-audit"));
			audited.getVenueState().users().ensure(user);
			RequestContext ctx = RequestContext.of(user);
			Job job = audited.jobs().invokeOperation("v/ops/hitl/request", Hitl.request("Grant?")
				.ask(Hitl.approval("access", "Grant?").grant("w/reports/", "crud/read")).build(), ctx);
			var answer = Hitl.answer(job.getID().toHexString())
				.answer("access", true).echo("w/reports/", "crud/read").build();
			var answers = new java.util.ArrayList<java.util.concurrent.Callable<Boolean>>();
			for (int n = 0; n < 6; n++) answers.add(() -> {
				try {
					audited.jobs().invokeOperation("v/ops/hitl/respond", answer, ctx).awaitResult(5000);
					return true;
				} catch (JobFailedException lost) {
					return false;
				}
			});
			long accepted = covia.test.Rendezvous.all(answers).stream().filter(Boolean::booleanValue).count();
			assertEquals(1, accepted, "one answer resolves the request");
			assertEquals(Status.COMPLETE, job.getStatus());
			long recorded = java.util.List.copyOf(captured.list).stream().filter(e -> {
				var pairs = e.getKeyValuePairs();
				return pairs != null
					&& pairs.stream().anyMatch(p -> covia.venue.Audit.K_EVENT.equals(p.key) && covia.venue.Audit.TOKEN_ISSUED.equals(p.value))
					&& pairs.stream().anyMatch(p -> covia.venue.Audit.K_VENUE.equals(p.key) && venue.equals(p.value));
			}).count();
			assertEquals(1, recorded, "the one grant handed over is the one recorded");
		} finally {
			auditLog.detachAppender(captured);
			auditLog.setLevel(level);
			auditLog.setAdditive(additive);
			captured.stop();
			audited.close();
		}
	}

	@Test
	public void testExplicitGrantExpiryIsNotSilentlyCapped() {
		long offeredExp = (System.currentTimeMillis() / 1000) + 14 * 24 * 3600L;
		Job job = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?")
				.grant(Hitl.grant("w/reports/", "crud/read", offeredExp)))
			.build());
		respond(ALICE, Hitl.answer(job.getID().toHexString())
			.answer("access", true)
			.echo("w/reports/", "crud/read")
			.build());

		UCAN token = UCAN.fromJWT(RT.ensureString(RT.getIn(job.getOutput(), Hitl.TOKEN)));
		assertEquals(offeredExp, token.getExpiry(),
			"without an operator ceiling, the venue must honour the offered expiry exactly");
	}

	@Test
	public void testExplicitNullGrantExpiryMintsNonExpiringToken() {
		Job job = request(ALICE, Hitl.request("g")
			.ask(Hitl.approval("access", "Grant?")
				.grant("w/reports/", "crud/read", (Long) null))
			.build());
		respond(ALICE, Hitl.answer(job.getID().toHexString())
			.answer("access", true)
			.echo("w/reports/", "crud/read")
			.build());

		UCAN token = UCAN.fromJWT(RT.ensureString(RT.getIn(job.getOutput(), Hitl.TOKEN)));
		assertNull(token.getExpiry(),
			"an explicit no-expiry grant mints a genuinely non-expiring token (Convex #678)");
		assertNull(RT.getIn(job.getOutput(), Hitl.GRANTS, 0L, Hitl.EXP),
			"the consent record retains the caller's explicit no-expiry intent");
	}

	@Test
	public void testConfiguredGrantCeilingRejectsBeforeDelivery() {
		Engine limited = Engine.createTemp(Maps.of(
			Config.HOSTNAME, Strings.create("hitl-limit.test.covia.example"),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of(Strings.create("hitl"), Maps.of(
				HITLAdapter.CONFIG_MAX_GRANT_LIFETIME_SECS, CVMLong.create(HOUR)))));
		try {
			Engine.addDemoAssets(limited);
			AString user = limited.managedUserDID(Strings.create("hitl-limit-user"));
			limited.getVenueState().users().ensure(user);
			RequestContext ctx = RequestContext.of(user);
			long now = System.currentTimeMillis() / 1000;

			Exception excessive = assertThrows(Exception.class, () -> limited.jobs().invokeOperation(
				"v/ops/hitl/request",
				Hitl.request("too long").ask(Hitl.approval("a", "Approve?")
					.grant(Hitl.grant("w/x", "crud/read", now + 2 * HOUR))).build(),
				ctx));
			assertFalse(excessive.getMessage().isBlank());

			Exception permanent = assertThrows(Exception.class, () -> limited.jobs().invokeOperation(
				"v/ops/hitl/request",
				Hitl.request("permanent").ask(Hitl.approval("a", "Approve?")
					.grant("w/x", "crud/read", (Long) null)).build(),
				ctx));
			assertFalse(permanent.getMessage().isBlank());
			assertEquals(0, limited.getVenueState().users().user(user).inbox().getAll().count(),
				"invalid offers must be rejected before entering the human's inbox");
		} finally {
			limited.close();
		}
	}

	// ========== Cross-user delivery ==========

	@Test
	public void testCrossUserDelivery() {
		// ADVERSARIAL: no delegation → delivery denied, job FAILED, no record.
		Job blocked = request(BOB, Hitl.request("gimme").to(ALICE_DID.toString())
			.ask(Hitl.approval("ok", "OK?")).build());
		assertEquals(Status.FAILED, blocked.getStatus());
		assertTrue(blocked.getErrorMessage().contains("hitl/request"));
		assertNull(readRecord(ALICE, blocked.getID().toHexString()),
			"a denied delivery must leave no record in the target's inbox");

		// With a venue-signed delegation for managed Alice, delivery succeeds.
		long exp = (System.currentTimeMillis() / 1000) + HOUR;
		UCAN delegation = UCAN.create(engine.getKeyPair(), UCAN.fromDIDKey(BOB_DID), exp,
			Vectors.of(Capability.create(
				Strings.create(ALICE_DID + "/h/"), HITLAdapter.ABILITY_HITL_REQUEST)),
			Vectors.empty());
		Job job = request(BOB.withProofs(Vectors.of(delegation.toMap())),
			Hitl.request("Report access").to(ALICE_DID.toString())
				.ask(Hitl.approval("access", "Grant report access?")
					.grant("w/reports/", "crud/read"))
				.build());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus());
		String id = job.getID().toHexString();

		AMap<AString, ACell> record = readRecord(ALICE, id);
		assertEquals(BOB_DID, record.get(Hitl.CALLER),
			"caller is Bob — the verified requester, not the inbox owner");

		// ADVERSARIAL: the requester cannot respond — the record is not in HIS inbox.
		assertThrows(Exception.class, () -> respond(BOB,
			Hitl.answer(id).answer("access", true).build()));
		assertEquals(Hitl.OPEN, readRecord(ALICE, id).get(Hitl.STATUS));

		// Alice answers, approving and echoing the grant: Bob's job completes
		// with a token audienced to BOB over ALICE's resource.
		respond(ALICE, Hitl.answer(id)
			.answer("access", true)
			.echo("w/reports/", "crud/read")
			.build());
		assertEquals(Status.COMPLETE, job.getStatus());
		UCAN token = UCAN.fromJWT(RT.ensureString(RT.getIn(job.getOutput(), "token")));
		assertEquals(BOB_DID, token.getAudience());
		assertEquals(Strings.create(ALICE_DID + "/w/reports/"),
			RT.getIn(token.getCapabilities().get(0), Capability.WITH));
	}

	// ========== The person asked loses their account ==========

	/** A delegation from the venue letting an agent's owner ask {@code target}. */
	private RequestContext asking(AString owner, AString agentId, AString target) {
		return asking(engine, owner, agentId, target);
	}

	private static RequestContext asking(Engine venue, AString owner, AString agentId, AString target) {
		RequestContext caller = (agentId == null) ? RequestContext.of(owner) : RequestContext.ofAgent(owner, agentId);
		String delegation = UcanTokens.grant(venue.getKeyPair(), caller.getAuthorityDID().toString(),
			target + "/h/", HITLAdapter.ABILITY_HITL_REQUEST.toString(), HOUR);
		return caller.withProofs(Vectors.of(UCAN.fromJWT(Strings.create(delegation)).toMap()));
	}

	@Test
	public void testDeletingTheTargetFailsTheRequestUnderstandably() {
		engine.getVenueState().users().ensure(BOB_DID);
		Job job = request(asking(BOB_DID, null, ALICE_DID), Hitl.request("Report access").to(ALICE_DID.toString())
			.ask(Hitl.approval("ok", "OK?")).build());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus());

		engine.deleteUser(engine.venueContext(), ALICE_DID);

		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(String.format(HITLAdapter.TARGET_DELETED, ALICE_DID), job.getErrorMessage());
	}

	@Test
	public void testDeletingTheTargetTellsTheAgentThatAsked() {
		AString owner = BOB_DID;
		AString agentId = Strings.create("deleted-target-agent");
		engine.getVenueState().users().ensure(owner);
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, agentId,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm")),
			BOB).awaitResult(5000);
		Agent agent = engine.getVenueState().users().user(owner).agent(agentId);
		Blob sid = Blob.fromHex("d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0");
		agent.sessions().create(sid, owner, null);
		Job job = request(asking(owner, agentId, ALICE_DID).withSessionId(sid), Hitl.request("May I?").to(ALICE_DID.toString())
			.ask(Hitl.approval("ok", "OK?")).build());
		assertTrue(agent.getPending().containsKey(job.getID()));

		try (AgentWatch watch = AgentWatch.open(engine, owner, agentId)) {
			engine.deleteUser(engine.venueContext(), ALICE_DID);
			assertEquals(Status.FAILED, job.getStatus());
			assertFalse(agent.getPending().containsKey(job.getID()), "the agent must stop waiting");
			watch.awaitCycles(1);
		}
		String conversation = covia.adapter.agent.GoalTreeContext.activeConversation(RT.ensureMap(
			RT.getIn(agent.session(sid).getRecord(), Fields.FRAMES, CVMLong.ZERO))).toString();
		assertTrue(conversation.contains(String.format(HITLAdapter.TARGET_DELETED, ALICE_DID)),
			"the asking session must be told why: " + conversation);
	}

	@Test
	public void testRecoveryFailsARequestWhoseTargetAlreadyWent() {
		Engine isolated = Engine.createTemp(Maps.of(
			Config.HOSTNAME, Strings.create(TestEngine.HOSTNAME),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		try {
			Engine.addDemoAssets(isolated);
			isolated.getVenueState().users().ensure(ALICE_DID);
			isolated.getVenueState().users().ensure(BOB_DID);
			Job original = isolated.jobs().invokeOperation("v/ops/hitl/request",
				Hitl.request("Report access").to(ALICE_DID.toString()).ask(Hitl.approval("ok", "OK?")).build(),
				asking(isolated, BOB_DID, null, ALICE_DID));
			assertEquals(Status.INPUT_REQUIRED, original.getStatus());
			// No live handle, as for a deletion finishing before the job's handle is restored
			isolated.jobs().deleteJob(original.getID());
			isolated.deleteUser(isolated.venueContext(), ALICE_DID);

			isolated.jobs().recoverJobs();

			AMap<AString, ACell> recovered = isolated.jobs().getJobData(original.getID(), RequestContext.of(BOB_DID));
			assertEquals(Status.FAILED, recovered.get(Fields.STATUS));
			assertEquals(Strings.create(String.format(HITLAdapter.TARGET_DELETED, ALICE_DID)), recovered.get(Fields.ERROR));
		} finally {
			isolated.close();
		}
	}

	@Test
	public void testDeletingSomeoneElseLeavesTheRequestWaiting() {
		engine.getVenueState().users().ensure(BOB_DID);
		AString bystander = TestEngine.uniqueManagedDID("hitl-bystander");
		engine.getVenueState().users().ensure(bystander);
		Job job = request(asking(BOB_DID, null, ALICE_DID), Hitl.request("Report access").to(ALICE_DID.toString())
			.ask(Hitl.approval("ok", "OK?")).build());

		engine.deleteUser(engine.venueContext(), bystander);

		assertEquals(Status.INPUT_REQUIRED, job.getStatus());
		job.cancel();
	}

	// ========== Telling the person asked ==========

	/** What {@code did} has outstanding of kind {@code type}. */
	private static AVector<ACell> told(Engine venue, AString did, AString type) {
		AVector<ACell> told = Vectors.empty();
		for (ACell item : ((NotificationAdapter) venue.getAdapter(NotificationAdapter.ADAPTER)).outstanding(did)) {
			if (type.equals(RT.getIn(item, Fields.TYPE))) told = told.conj(item);
		}
		return told;
	}

	@Test
	public void testARequestNotifiesThePersonAskedUntilItEnds() {
		engine.getVenueState().users().ensure(BOB_DID);
		String title = "Report access, ".repeat(40);
		Job job = request(asking(BOB_DID, null, ALICE_DID), Hitl.request(title).to(ALICE_DID.toString())
			.ask(Hitl.approval("ok", "OK?")).build());
		String id = job.getID().toHexString();
		AVector<ACell> told = told(engine, ALICE_DID, HITLAdapter.NOTIFY_REQUEST);
		assertEquals(1, told.count());
		assertEquals(Strings.create(id), RT.getIn(told, 0, Fields.DATA, Hitl.ID));
		assertEquals(readRecord(ALICE, id).get(Hitl.EXPIRES), RT.getIn(told, 0, Fields.DATA, Hitl.EXPIRES));
		assertEquals(BOB_DID, RT.getIn(told, 0, NotificationAdapter.ACTOR), "it says who asks");
		assertEquals(NotificationAdapter.fitName(Strings.create(title)), RT.getIn(told, 0, Fields.NAME));
		assertEquals(0, told(engine, BOB_DID, HITLAdapter.NOTIFY_REQUEST).count(), "the asker is not told");
		ACell source = RT.getIn(told, 0, Fields.SOURCE);
		assertThrows(JobFailedException.class, () -> engine.jobs().invokeOperation("v/ops/notify/subscribe",
			Maps.of(Fields.SOURCE, source), BOB).awaitResult(5000), "nor may they follow what Alice is asked");

		// Clearing the notification is not an answer
		engine.jobs().invokeOperation("v/ops/notify/archive", Maps.of("ids", Vectors.of(RT.getIn(told, 0, Fields.ID))), ALICE).awaitResult(5000);
		assertEquals(0, told(engine, ALICE_DID, HITLAdapter.NOTIFY_REQUEST).count());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus());
		assertEquals(Hitl.OPEN, readRecord(ALICE, id).get(Hitl.STATUS));
		job.cancel();

		// However it ends, nothing is left asking for an answer
		for (String end : new String[] {"answer", "reject", "cancel"}) {
			Job open = request(ALICE, Hitl.request(end).ask(Hitl.approval("ok", "OK?")).build());
			assertEquals(1, told(engine, ALICE_DID, HITLAdapter.NOTIFY_REQUEST).count());
			String openId = open.getID().toHexString();
			switch (end) {
				case "answer" -> respond(ALICE, Hitl.answer(openId).answer("ok", true).build());
				case "reject" -> respond(ALICE, Hitl.reject(openId, "No"));
				default -> engine.jobs().cancelJob(open.getID(), ALICE);
			}
			assertTrue(open.isFinished());
			assertEquals(0, told(engine, ALICE_DID, HITLAdapter.NOTIFY_REQUEST).count(), end);
		}
		assertEquals(0, told(engine, ALICE_DID, HITLAdapter.NOTIFY_EXPIRED).count());
	}

	@Test
	public void testARequestWithABlankTitleIsStillNotified() {
		Job job = request(ALICE, Hitl.request(" ").ask(Hitl.approval("ok", "OK?")).build());
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(), job.getErrorMessage());
		assertEquals(1, told(engine, ALICE_DID, HITLAdapter.NOTIFY_REQUEST).count());
		job.cancel();
	}

	@Test
	public void testRequestsWorkWithoutNotifications() {
		Engine isolated = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of(NotificationAdapter.ADAPTER, Maps.of(Config.ENABLED, false))));
		try {
			Engine.addDemoAssets(isolated);
			Job job = isolated.jobs().invokeOperation("v/ops/hitl/request",
				Hitl.request("Quiet").ask(Hitl.approval("ok", "OK?")).build(), ALICE);
			assertEquals(Status.INPUT_REQUIRED, job.getStatus(), job.getErrorMessage());
			isolated.jobs().invokeOperation("v/ops/hitl/respond",
				Hitl.answer(job.getID().toHexString()).answer("ok", true).build(), ALICE).awaitResult(5000);
			assertEquals(Status.COMPLETE, job.getStatus());
		} finally {
			isolated.close();
		}
	}

	// ========== Expiry and cancellation ==========

	/** The seconds a request naming {@code timeout} (null for none) stays open on a venue with these {@code hitl} settings; null for ever. */
	private Long lifetime(Engine venue, Integer timeout) {
		Hitl.RequestBuilder asked = Hitl.request("How long?").ask(Hitl.approval("ok", "OK?"));
		if (timeout != null) asked = asked.timeout(timeout);
		Job job = venue.jobs().invokeOperation("v/ops/hitl/request", asked.build(), ALICE);
		assertEquals(Status.INPUT_REQUIRED, job.getStatus(), job.getErrorMessage());
		AMap<AString, ACell> record = venue.getVenueState().users().user(ALICE_DID).inbox().get(job.getID());
		job.cancel();
		CVMLong expires = RT.ensureLong(record.get(Hitl.EXPIRES));
		return expires == null ? null : (expires.longValue() - RT.ensureLong(record.get(Hitl.CREATED)).longValue()) / 1000;
	}

	@Test
	public void testARequestNamingNoTimeoutTakesTheVenuesDefault() {
		assertEquals(HITLAdapter.DEFAULT_TIMEOUT_SECS, lifetime(engine, null));
		assertEquals(60, lifetime(engine, 60));
		for (ACell setting : new ACell[] {CVMLong.create(HOUR), null}) {
			Engine isolated = Engine.createTemp(Maps.of(
				Config.USERS, Maps.of(Config.AUTO_CREATE, true),
				Config.ADAPTERS, Maps.of(HITLAdapter.NAME, Maps.of(HITLAdapter.CONFIG_DEFAULT_TIMEOUT_SECS, setting))));
			try {
				Engine.addDemoAssets(isolated);
				assertEquals(setting == null ? null : HOUR, lifetime(isolated, null));
				assertEquals(60, lifetime(isolated, 60));
			} finally {
				isolated.close();
			}
		}
	}

	// Expiry at a request's timeout: SteppedSchedulerTest, on a driven clock.

	@Test
	public void testCancelMarksRecordCancelled() {
		Job job = request(ALICE, Hitl.request("c")
			.ask(Hitl.approval("ok", "OK?")).build());
		String id = job.getID().toHexString();

		engine.jobs().cancelJob(job.getID(), ALICE);
		assertEquals(Status.CANCELLED, job.getStatus());
		assertEquals(Hitl.CANCELLED, readRecord(ALICE, id).get(Hitl.STATUS),
			"cancelling marks the inbox record cancelled");
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("ok", true).build()));
	}

	/** Deleting a request's job cancels it first, so the request is not left open with no job to answer. */
	@Test
	public void testDeletingAnOpenRequestsJobCancelsTheRequest() {
		Job job = request(ALICE, Hitl.request("d")
			.ask(Hitl.approval("ok", "OK?")).build());
		String id = job.getID().toHexString();

		assertTrue(engine.jobs().deleteJob(job.getID(), ALICE));
		assertEquals(Status.CANCELLED, job.getStatus());
		assertNull(engine.jobs().getJobData(job.getID(), ALICE), "the job's record is gone");
		assertEquals(Hitl.CANCELLED, readRecord(ALICE, id).get(Hitl.STATUS),
			"the inbox record is cancelled as a cancelled job's is");
		assertThrows(Exception.class, () -> respond(ALICE,
			Hitl.answer(id).answer("ok", true).build()));
	}

	@Test
	public void testRecoveryRestoresAgentPendingAndCancellationCleanup() {
		Engine isolated = Engine.createTemp(null);
		try {
			Engine.addDemoAssets(isolated);
			AString agentId = Strings.create("recover-hitl");
			Agent agent = TestAgents.ensure(isolated.getVenueState().users().ensure(ALICE_DID),
				agentId, Maps.empty(), null);
			Job original = isolated.jobs().invokeOperation("v/ops/hitl/request",
				Hitl.request("Recover me").ask(Hitl.approval("ok", "OK?")).build(),
				RequestContext.ofAgent(ALICE_DID, agentId));
			assertEquals(Status.INPUT_REQUIRED, original.getStatus());
			assertTrue(agent.getPending().containsKey(original.getID()));
			Job interrupted = isolated.jobs().invokeOperation("v/ops/hitl/request",
				Hitl.request("Interrupted").ask(Hitl.approval("ok", "OK?")).build(),
				RequestContext.ofAgent(ALICE_DID, agentId));
			interrupted.setStatus(Status.STARTED);
			isolated.jobs().deleteJob(interrupted.getID());
			// Restore from the persisted job, including the legacy case with no pending entry.
			isolated.jobs().deleteJob(original.getID());
			agent.removePending(original.getID());
			isolated.jobs().recoverJobs();
			assertFalse(agent.getPending().containsKey(interrupted.getID()),
				"a job failed during recovery must also leave pending");
			Job restored = isolated.jobs().getJob(original.getID());
			assertNotNull(restored);
			assertNotSame(original, restored);
			assertTrue(agent.getPending().containsKey(restored.getID()));
			AgentAdapter agents = (AgentAdapter) isolated.getAdapter("agent");
			assertEquals(Maps.of(Fields.INPUT, 1, Fields.AUTH, 0),
				agents.agentInfo(RequestContext.of(ALICE_DID), agentId).get(Fields.AWAITING));
			restored.cancel();
			assertFalse(agent.getPending().containsKey(restored.getID()));
			assertEquals(Hitl.CANCELLED, isolated.getVenueState().users().user(ALICE_DID)
				.inbox().get(restored.getID()).get(Hitl.STATUS));
		} finally {
			isolated.close();
		}
	}
}
