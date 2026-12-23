package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;

/**
 * What a gate is told (UCAN.md, "The gate's input"): the use it rules on, with
 * the resource and ability the check is on, and the request making it.
 */
class GateInputTest {

	private static final Engine engine = TestEngine.ENGINE;
	private static final String GATE = "v/ops/gate-input/record";
	private static final String ECHO = "v/test/ops/echo";
	private static final String DELETE = "v/ops/covia/delete";

	/** A gate that passes and keeps every input it was given. */
	static final class Recorder extends AAdapter {
		final ConcurrentLinkedQueue<ACell> inputs = new ConcurrentLinkedQueue<>();

		@Override public String getName() { return "gate-input"; }
		@Override public String getDescription() { return "Records the input of each gate check"; }
		@Override protected void installAssets() {
			installAsset("gate-input/record", Maps.of(Fields.NAME, "Recording gate",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "gate-input:record")));
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			inputs.add(input);
			return CompletableFuture.completedFuture(Maps.empty());
		}
	}

	private static synchronized Recorder recorder() {
		if (engine.getAdapter("gate-input") instanceof Recorder r) return r;
		Recorder r = new Recorder();
		engine.registerAdapter(r);
		return r;
	}

	/** What the gate was told of {@code caller}, whom one test alone uses. */
	private static AMap<AString, ACell> told(Recorder recorder, AString caller) {
		for (ACell input : recorder.inputs) {
			if (caller.equals(RT.getIn(input, Fields.CALLER))) return RT.ensureMap(input);
		}
		return fail("the gate was not asked about " + caller);
	}

	private static AMap<AString, ACell> request(AMap<AString, ACell> told) {
		AMap<AString, ACell> request = RT.ensureMap(told.get(Fields.REQUEST));
		assertNotNull(request, "a gate is always told of the request");
		return request;
	}

	private static ACell complete(Job job) {
		job.awaitResult(10_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	private static Job run(String operation, ACell input, RequestContext ctx) {
		return engine.jobs().invokeOperation(operation, input, ctx);
	}

	private static ACell cap(String with, AString can) {
		return Capability.create(Strings.create(with), can);
	}

	private static ACell gated(String with, AString can) {
		return Capability.create(Strings.create(with), can, Maps.of(Fields.GATE, GATE));
	}

	private static void note(AString owner, String path) {
		complete(run("v/ops/covia/write", Maps.of(Fields.PATH, path, Fields.VALUE, "v"), RequestContext.of(owner)));
	}

	@Test void aUserIsTheCaller(TestInfo info) {
		Recorder recorder = recorder();
		AString user = TestEngine.uniqueDID(info);
		ACell input = Maps.of(Fields.MESSAGE, "hello");
		complete(run(ECHO, input, RequestContext.of(user).withCaps(Vectors.of(gated(ECHO, Abilities.INVOKE)))));

		AMap<AString, ACell> told = told(recorder, user);
		assertEquals(Strings.create(ECHO), told.get(Fields.OPERATION));
		assertEquals(input, told.get(Fields.INPUT));
		assertEquals(user, told.get(Fields.CALLER));
		assertEquals(Abilities.INVOKE, told.get(Capability.CAN));
		AMap<AString, ACell> request = request(told);
		assertEquals(user, request.get(Fields.AUTHORITY));
		assertEquals(user, request.get(Fields.ORIGIN));
		assertEquals(RequestContext.ROUTE_DIRECT, request.get(Fields.ENTRY));
		assertFalse(request.containsKey(Fields.NARROWED), "nothing narrows a user's own request");
		assertEquals(CVMBool.TRUE, request.get(Fields.IN_PERSON), "the user is present in person");
		assertFalse(request.containsKey(Fields.DIRECT), "under caps, the user does not act directly");
		assertEquals(CVMBool.TRUE, engine.requestFacts(RequestContext.of(user), null).get(Fields.DIRECT),
			"with nothing narrowing or carrying the request, the user does");
	}

	@Test void aGateIsGivenItsCapabilitysSettingsBeneathWhatTheVenueTells(TestInfo info) {
		Recorder recorder = recorder();
		AString user = TestEngine.uniqueDID(info);
		ACell grant = Capability.create(Strings.create(ECHO), Abilities.INVOKE, Maps.of(Fields.GATE, GATE,
			covia.lattice.Cap.ARGS, Maps.of("limit", 5, Fields.CALLER, "did:test:someone-else")));
		complete(run(ECHO, Maps.of(Fields.MESSAGE, "hello"), RequestContext.of(user).withCaps(Vectors.of(grant))));

		AMap<AString, ACell> told = told(recorder, user);
		assertEquals(convex.core.data.prim.CVMLong.create(5), told.get(Strings.create("limit")));
		assertEquals(user, told.get(Fields.CALLER), "a setting never stands in for what the venue tells");
	}

	@Test void anAgentIsTheCaller(TestInfo info) {
		Recorder recorder = recorder();
		AString owner = TestEngine.uniqueDID(info);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("gated"))
			.withCaps(Vectors.of(gated(ECHO, Abilities.INVOKE)));
		complete(run(ECHO, Maps.of(Fields.MESSAGE, "hello"), agent));

		AMap<AString, ACell> told = told(recorder, agent.getAuthorityDID());
		assertEquals(agent.getAuthorityDID(), told.get(Fields.CALLER), "the gate is told who acted");
		assertFalse(told.containsKey(Fields.OWNER), "whose agent it is, the DID says");
		assertEquals(agent.getAuthorityDID(), request(told).get(Fields.AUTHORITY));
	}

	@Test void aGateIsToldTheRightCheckedAndTheTokenTheRequestCameThrough(TestInfo info) {
		Recorder recorder = recorder();
		AString owner = TestEngine.uniqueDID(info);
		note(owner, "w/a");
		ACell made = complete(run("v/ops/token/create", Maps.of(Fields.NAME, "tidy",
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of(DELETE))),
			Fields.CAPS, Vectors.of(cap("", Abilities.INVOKE), gated("w/", Capability.CRUD_DELETE))),
			RequestContext.of(owner)));
		RequestContext viaToken = engine.requestContext(owner,
			engine.tokens().lookup(RT.getIn(made, Fields.TOKEN).toString()));

		ACell input = Maps.of(Fields.PATH, "w/a");
		complete(run(DELETE, input, viaToken));

		AMap<AString, ACell> told = told(recorder, owner);
		assertEquals(Strings.create(DELETE), told.get(Fields.OPERATION));
		assertEquals(input, told.get(Fields.INPUT));
		assertEquals(owner, told.get(Fields.CALLER));
		assertEquals(Strings.create(owner + "/w/a"), told.get(Capability.WITH));
		assertEquals(Capability.CRUD_DELETE, told.get(Capability.CAN));
		assertFalse(told.containsKey(Fields.DESTINATION), "a use that sends nothing names no destination");

		AMap<AString, ACell> request = request(told);
		assertEquals(owner, request.get(Fields.AUTHORITY));
		assertEquals(owner, request.get(Fields.ORIGIN));
		assertEquals(Fields.TOKEN, request.get(Fields.ENTRY), "the request entered through an access token");
		assertEquals(CVMBool.TRUE, request.get(Fields.NARROWED));
		assertEquals(Vectors.of(Strings.create(owner + "/x/token/tidy")), request.get(Fields.TOKENS));
		assertEquals(CVMBool.TRUE, request.get(Fields.IN_PERSON), "a request through a user's token is that user in person");
		assertFalse(request.containsKey(Fields.DIRECT), "and through a token is not direct");
		assertFalse(request.containsKey(Fields.CALLER), "nothing called into this request's authority");
		assertFalse(request.containsKey(Fields.CALLABLE));
	}

	@Test void anAgentsOwnRunHasNoOriginAndNothingNarrowingIt(TestInfo info) {
		Recorder recorder = recorder();
		AString owner = TestEngine.uniqueDID(info);
		note(owner, "w/a");
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "tidier",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo",
				Fields.CAPS, Vectors.of(cap("", Abilities.INVOKE), gated("w/", Capability.CRUD_DELETE)))),
			RequestContext.of(owner)));
		AString agent = Principals.agentDID(owner, Strings.create("tidier"));

		complete(run(DELETE, Maps.of(Fields.PATH, "w/a"), engine.context(owner, agent)));

		AMap<AString, ACell> told = told(recorder, agent);
		assertEquals(Strings.create(owner + "/w/a"), told.get(Capability.WITH));
		AMap<AString, ACell> request = request(told);
		assertEquals(agent, request.get(Fields.AUTHORITY));
		assertNull(request.get(Fields.ORIGIN), "work the venue starts for an agent authenticated as no one");
		assertNull(request.get(Fields.ENTRY));
		assertFalse(request.containsKey(Fields.NARROWED));
		assertFalse(request.containsKey(Fields.TOKENS));
	}

	@Test void aGateInsideACallIsToldWhoCalledAndWhichCallable(TestInfo info) {
		Recorder recorder = recorder();
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID(info.getDisplayName() + "-bob");
		note(alice, "w/a");
		complete(run("v/ops/callable/create", Maps.of(Fields.NAME, "tidy", Fields.OPERATION, DELETE,
			Fields.CAPS, Vectors.of(gated("w/", Capability.CRUD_DELETE)),
			Fields.GATE, "v/ops/callable/gates/anyone"), RequestContext.of(alice)));

		complete(run("v/ops/callable/call", Maps.of(Fields.CALLABLE, alice + "/x/callable/tidy",
			Fields.INPUT, Maps.of(Fields.PATH, "w/a")), RequestContext.of(bob)));

		AMap<AString, ACell> told = told(recorder, alice);
		assertEquals(Strings.create(alice + "/w/a"), told.get(Capability.WITH));
		AMap<AString, ACell> request = request(told);
		assertEquals(alice, request.get(Fields.AUTHORITY), "the call acts with its issuer's authority");
		assertEquals(bob, request.get(Fields.CALLER), "and is told who called into it");
		assertEquals(bob, request.get(Fields.ORIGIN));
		assertEquals(RequestContext.ROUTE_DIRECT, request.get(Fields.ENTRY));
		assertEquals(CVMBool.TRUE, request.get(Fields.NARROWED));
		assertEquals(Strings.create(alice + "/x/callable/tidy"), request.get(Fields.CALLABLE));
		assertFalse(request.containsKey(Fields.IN_PERSON), "another principal's call is not the issuer in person");
		assertFalse(request.containsKey(Fields.DIRECT));
	}

	@Test void aCallablesGateIsToldTheCallerNarrowedButNotItsTokensNames(TestInfo info) {
		Recorder recorder = recorder();
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID(info.getDisplayName() + "-bob");
		note(alice, "w/a");
		complete(run("v/ops/callable/create", Maps.of(Fields.NAME, "tidy", Fields.OPERATION, DELETE,
			Fields.CAPS, Vectors.of(cap("w/", Capability.CRUD_DELETE)),
			Fields.GATE, GATE), RequestContext.of(alice)));
		String callable = alice + "/x/callable/tidy";
		ACell made = complete(run("v/ops/token/create", Maps.of(Fields.NAME, "bobs",
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of("v/ops/callable/call"))),
			Fields.CAPS, Vectors.of(cap("", Abilities.INVOKE), cap(callable, Abilities.CALLABLE_CALL))),
			RequestContext.of(bob)));
		RequestContext viaToken = engine.requestContext(bob,
			engine.tokens().lookup(RT.getIn(made, Fields.TOKEN).toString()));

		ACell input = Maps.of(Fields.PATH, "w/a");
		complete(run("v/ops/callable/call", Maps.of(Fields.CALLABLE, callable, Fields.INPUT, input), viaToken));

		AMap<AString, ACell> told = told(recorder, bob);
		assertEquals(Strings.create(callable), told.get(Fields.OPERATION));
		assertEquals(input, told.get(Fields.INPUT));
		assertEquals(Strings.create(callable), told.get(Capability.WITH));
		assertEquals(Abilities.CALLABLE_CALL, told.get(Capability.CAN));
		AMap<AString, ACell> request = request(told);
		assertEquals(bob, request.get(Fields.AUTHORITY));
		assertEquals(Fields.TOKEN, request.get(Fields.ENTRY));
		assertEquals(CVMBool.TRUE, request.get(Fields.NARROWED));
		assertFalse(request.containsKey(Fields.TOKENS), "a token that is not the callable's owner's is not named");
	}
}
