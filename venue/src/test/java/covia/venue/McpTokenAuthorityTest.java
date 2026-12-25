package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.DLFSAdapter;
import covia.adapter.HITLAdapter;
import covia.adapter.token.AccessToken;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.grid.Job;
import covia.grid.Operation;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.Caps;

/**
 * What a request through an MCP token may do (ACCESS_TOKENS.md): its issuer's
 * authority as it stands at each point of action, narrowed by the caps of the
 * token and of every token whose request created it; never the issuer's whole
 * authority while any of those is restricted; and nothing once one is gone.
 * Tools are called as the venue's MCP endpoint calls them: resolved as the
 * issuer, run as the token's request.
 */
public class McpTokenAuthorityTest {

	private final Engine engine = TestEngine.ENGINE;

	/** A token as its holder has it: the bearer, and the reference the venue resolves it to. */
	private record Issued(String bearer, AMap<AString, ACell> ref) {}

	private Job run(String op, ACell input, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(op, input, ctx);
		TestEngine.awaitJob(job, Job::isFinished, 10000, () -> op + " never finished");
		return job;
	}

	private static ACell complete(Job job) {
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	private static ACell cap(String with, AString can) {
		return Capability.create(Strings.create(with), can);
	}

	private Issued issue(RequestContext issuer, String name, AVector<ACell> tools, ACell caps) {
		String bearer = RT.getIn(complete(run("v/ops/mcp/create-token",
			Maps.of(Fields.NAME, name, Fields.TOOLS, tools, Fields.CAPS, caps), issuer)), Fields.TOKEN).toString();
		return new Issued(bearer, engine.tokens().lookup(bearer));
	}

	/** The token's request calls tool {@code ref}, as the MCP endpoint would. */
	private CompletableFuture<ACell> tool(Issued token, String ref, ACell input) {
		AccessToken standing = engine.resolveToken(token.ref());
		Operation operation = engine.jobs().resolveOperation(Strings.create(ref),
			engine.context(standing.owner(), standing.issuer()));
		return engine.jobs().startToolOperation(Strings.create(ref), operation, input,
			engine.requestContext(standing.issuer(), token.ref())).result();
	}

	private static ACell done(CompletableFuture<ACell> result) {
		try {
			return result.get(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			return fail("expected the call to succeed", e);
		}
	}

	private static void refused(CompletableFuture<ACell> result) {
		assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS), "expected a refusal");
	}

	private boolean mayWrite(RequestContext ctx, AString owner, String path) {
		return engine.authorityCovers(ctx, Strings.create(owner + "/" + path), Capability.CRUD_WRITE);
	}

	private RequestContext agent(AString owner, String id, ACell caps) {
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id,
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, caps)), RequestContext.of(owner)));
		return engine.context(owner, Principals.agentDID(owner, Strings.create(id)));
	}

	private void deleteToken(AString owner, String name) {
		complete(run("v/ops/mcp/delete-token", Maps.of(Fields.NAME, name), RequestContext.of(owner)));
	}

	@Test
	public void whatATokenMadeOutlivesItButWorkThroughItDoesNot(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		Issued maker = issue(RequestContext.of(alice), "maker", Vectors.of("v/ops/agent/create"), Caps.UNRESTRICTED);

		// An agent an unrestricted token's request creates is its issuer's, as one she made herself
		done(tool(maker, "v/ops/agent/create", Maps.of(Fields.AGENT_ID, "made",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo"))));
		assertEquals(alice, engine.getAgent(alice, Strings.create("made")).getController());
		RequestContext harness = engine.harnessContext(alice, Strings.create("made"));
		assertTrue(mayWrite(harness, alice, "w/private/x"), "an unrestricted token carries its issuer's authority");

		// A job or schedule keeps the token, and acts with it again
		AMap<AString, ACell> kept = Engine.stateOf(engine.tokenContext(maker.ref()));
		assertEquals(maker.ref(), kept.get(Fields.TOKEN));
		RequestContext resumed = engine.contextOf(alice, kept);
		assertTrue(mayWrite(resumed, alice, "w/private/x"));

		deleteToken(alice, "maker");
		assertTrue(mayWrite(harness, alice, "w/private/x"), "what the token made stands without it");
		assertTrue(mayWrite(engine.harnessContext(alice, Strings.create("made")), alice, "w/private/x"));
		assertFalse(mayWrite(resumed, alice, "w/private/x"), "a context already built reads the token at each check");
		assertFalse(mayWrite(engine.contextOf(alice, kept), alice, "w/private/x"));
		assertThrows(AuthException.class, () -> engine.tokenContext(maker.ref()));

		// A new token of the same name is another token
		issue(RequestContext.of(alice), "maker", Vectors.of("v/ops/agent/create"), Caps.UNRESTRICTED);
		assertFalse(mayWrite(engine.contextOf(alice, kept), alice, "w/private/x"));
		assertThrows(AuthException.class, () -> engine.tokenContext(maker.ref()));
	}

	@Test
	public void aTokenItsCapsNarrowMakesNoAgent(TestInfo info) {
		// The agent's harness would act with all of its controller's authority, which no caps bound
		AString alice = TestEngine.uniqueDID(info);
		Issued narrow = issue(RequestContext.of(alice), "narrow", Vectors.of("v/ops/agent/create"),
			Vectors.of(cap("v/ops/", Abilities.INVOKE), cap("g/", Abilities.AGENT_CREATE), cap("w/", Capability.CRUD)));
		assertEquals(Engine.CONTROLLER_NOT_HELD.formatted(alice), refusal(tool(narrow, "v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "made", Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo")))));
		assertNull(engine.getAgent(alice, Strings.create("made")));
	}

	@Test
	public void aTokenFollowsItsIssuersAuthority(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		ACell invoke = cap("v/ops/", Abilities.INVOKE);
		ACell tokens = cap("x/token/", Abilities.MCP_TOKEN);
		RequestContext builder = agent(alice, "builder", Vectors.of(invoke, tokens,
			cap("w/shared/", Capability.CRUD), cap("w/other/", Capability.CRUD)));
		Issued wide = issue(builder, "wide", Vectors.of("v/ops/covia/write"),
			Vectors.of(cap("w/shared/", Capability.CRUD), cap("w/other/", Capability.CRUD)));

		RequestContext through = engine.tokenContext(wide.ref());
		assertEquals(builder.getAuthorityDID(), through.getAuthorityDID(), "a token's request is its issuer's");
		assertTrue(mayWrite(through, alice, "w/shared/x"));
		assertTrue(mayWrite(through, alice, "w/other/x"));
		assertFalse(mayWrite(through, alice, "w/private/x"), "it reaches no further than its issuer");

		// The issuer's authority changes underneath, and the token's with it
		complete(run("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "builder",
			Fields.CONFIG, Maps.of(Fields.CAPS, Vectors.of(invoke, tokens, cap("w/other/", Capability.CRUD)))), RequestContext.of(alice)));
		assertFalse(mayWrite(through, alice, "w/shared/x"));
		assertTrue(mayWrite(through, alice, "w/other/x"));

		// An issuer deleted takes its tokens with it, and one recreated in its place has none of them
		complete(run("v/ops/agent/delete", Maps.of(Fields.AGENT_ID, "builder", Fields.REMOVE, true), RequestContext.of(alice)));
		assertNull(engine.tokens().lookup(wide.bearer()));
		assertFalse(mayWrite(through, alice, "w/other/x"));
		agent(alice, "builder", Caps.UNRESTRICTED);
		assertNull(engine.tokens().lookup(wide.bearer()));
		assertFalse(mayWrite(through, alice, "w/other/x"));
	}

	@Test
	public void presentedGrantingRightCannotEscapeTokenCaps(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(alice);
		AString grantor = TestEngine.uniqueDID("token-granting-owner");
		String operation = "v/ops/ucan/issue";
		String resource = grantor + "/w/private/";
		AString granting = Strings.create("grant/crud/read");
		AString jwt = RT.ensureString(RT.getIn(complete(run(operation,
			Maps.of("aud", alice, "att", Vectors.of(cap(resource, granting))),
			RequestContext.of(grantor))), Fields.TOKEN));
		AVector<ACell> proofs = Vectors.of(convex.auth.ucan.UCAN.fromJWT(jwt).toMap());
		ACell input = Maps.of("aud", TestEngine.uniqueDID("grant-recipient"),
			"att", Vectors.of(cap(resource, Capability.CRUD_READ)));

		// The presented proof adds a granting right to the issuer, but cannot
		// let an empty-scoped bearer mint authority outside that bearer's caps.
		Issued narrow = issue(owner, "no-grants", Vectors.of(operation), Vectors.empty());
		RequestContext narrowed = engine.tokenContext(narrow.ref()).withProofs(proofs);
		refused(engine.jobs().runToolOperation(Strings.create(operation), input, narrowed));

		// Explicitly permitting that granting right in the token restores it.
		Issued allowed = issue(owner, "allow-grants", Vectors.of(operation),
			Vectors.of(cap(resource, granting)));
		assertNotNull(done(engine.jobs().runToolOperation(Strings.create(operation), input,
			engine.tokenContext(allowed.ref()).withProofs(proofs))));
	}

	@Test
	public void presentedGrantReachesOnlyAsFarAsTokenCaps(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString other = TestEngine.uniqueDID("token-sharing-owner");
		complete(run("v/ops/covia/write", Maps.of(Fields.PATH, "w/shared", Fields.VALUE, "x"), RequestContext.of(other)));
		AString shared = Strings.create(other + "/w/shared");
		AString jwt = RT.ensureString(RT.getIn(complete(run("v/ops/ucan/issue",
			Maps.of("aud", alice, "att", Vectors.of(cap(shared.toString(), Capability.CRUD_READ))),
			RequestContext.of(other))), Fields.TOKEN));
		AVector<ACell> proofs = Vectors.of(convex.auth.ucan.UCAN.fromJWT(jwt).toMap());
		String read = "v/ops/covia/read";
		ACell input = Maps.of(Fields.PATH, shared);

		Issued narrow = issue(RequestContext.of(alice), "own-data", Vectors.of(read), Vectors.of(cap("w/", Capability.CRUD_READ)));
		RequestContext narrowed = engine.tokenContext(narrow.ref()).withProofs(proofs);
		assertThrows(AuthException.class, () -> engine.requireLocalAccess(narrowed, shared, Capability.CRUD_READ));
		refused(engine.jobs().runToolOperation(Strings.create(read), input, narrowed));

		Issued allowed = issue(RequestContext.of(alice), "shared-data", Vectors.of(read),
			Vectors.of(cap(shared.toString(), Capability.CRUD_READ)));
		done(engine.jobs().runToolOperation(Strings.create(read), input, engine.tokenContext(allowed.ref()).withProofs(proofs)));
	}

	@Test
	public void publicDataIsReadOnlyAsFarAsTokenCaps(TestInfo info) throws java.io.IOException {
		// The public scope opens this data to everyone, but a token was made to reach less
		AString alice = TestEngine.uniqueDID(info);
		RequestContext anyone = engine.context(engine.publicPrincipal());
		String name = "token-caps-" + alice.toString().substring(alice.toString().length() - 8);
		DLFSAdapter dlfs = (DLFSAdapter) engine.getAdapter("dlfs");
		assertTrue(dlfs.createDriveForIdentity(engine.publicPrincipal().toString(), name));
		try {
			java.nio.file.Files.writeString(dlfs.getDrive(anyone, name).getPath("/a.txt"), "open");
			String drive = engine.publicPrincipal() + "/" + name;
			String file = engine.publicPrincipal() + "/dlfs/" + name + "/a.txt";
			var reads = java.util.Map.<String, ACell>of(
				"v/ops/dlfs/read", Maps.of("drive", drive, Fields.PATH, "a.txt"),
				"v/ops/file/read", Maps.of(Fields.PATH, file),
				"v/ops/covia/read", Maps.of(Fields.PATH, engine.publicPrincipal() + "/w/" + name));
			AVector<ACell> tools = Vectors.of("v/ops/dlfs/read", "v/ops/file/read", "v/ops/covia/read");
			Issued narrow = issue(RequestContext.of(alice), "own-data", tools, Vectors.of(cap("w/", Capability.CRUD_READ)));
			Issued allowed = issue(RequestContext.of(alice), "public-data", tools,
				Vectors.of(cap(engine.publicPrincipal() + "/", Capability.CRUD_READ)));
			for (var read : reads.entrySet()) {
				complete(run(read.getKey(), read.getValue(), RequestContext.of(alice)));
				refused(tool(narrow, read.getKey(), read.getValue()));
				done(tool(allowed, read.getKey(), read.getValue()));
			}
		} finally {
			run("v/ops/dlfs/delete-drive", Maps.of("drive", name), RequestContext.of(engine.publicPrincipal()));
		}
	}

	@Test
	public void aTokenNeitherWidensItselfNorMakesAWiderOne(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AVector<ACell> manage = Vectors.of("v/ops/mcp/create-token", "v/ops/mcp/update-token");
		Issued narrow = issue(RequestContext.of(alice), "narrow", manage,
			Vectors.of(cap("x/token/", Abilities.MCP_TOKEN), cap("w/shared/", Capability.CRUD)));

		assertTrue(refusal(tool(narrow, "v/ops/mcp/update-token", Maps.of(Fields.NAME, "narrow", Fields.CAPS, Caps.UNRESTRICTED)))
			.startsWith(Engine.CAPS_BEYOND_GIVER));

		// A token it makes has caps within its own
		assertTrue(refusal(tool(narrow, "v/ops/mcp/create-token", Maps.of(Fields.NAME, "wide",
			Fields.TOOLS, Vectors.of("v/ops/covia/write"), Fields.CAPS, Caps.UNRESTRICTED))).startsWith(Engine.CAPS_BEYOND_GIVER));
		String bearer = RT.getIn(done(tool(narrow, "v/ops/mcp/create-token", Maps.of(Fields.NAME, "child",
			Fields.TOOLS, Vectors.of("v/ops/covia/write"), Fields.CAPS, Vectors.of(cap("w/shared/", Capability.CRUD))))),
			Fields.TOKEN).toString();
		Issued child = new Issued(bearer, engine.tokens().lookup(bearer));
		RequestContext throughChild = engine.tokenContext(child.ref());
		assertTrue(mayWrite(throughChild, alice, "w/shared/x"));
		assertFalse(mayWrite(throughChild, alice, "w/private/x"));

		// It may change a token within itself, itself included, never beyond it
		assertTrue(refusal(tool(narrow, "v/ops/mcp/update-token", Maps.of(Fields.NAME, "child",
			Fields.CAPS, Vectors.of(cap("w/", Capability.CRUD))))).startsWith(Engine.CAPS_BEYOND_GIVER));
		done(tool(narrow, "v/ops/mcp/update-token", Maps.of(Fields.NAME, "child",
			Fields.CAPS, Vectors.of(cap("w/shared/notes", Capability.CRUD)))));
		assertFalse(mayWrite(engine.tokenContext(child.ref()), alice, "w/shared/x"));
		assertTrue(mayWrite(engine.tokenContext(child.ref()), alice, "w/shared/notes"));
		issue(RequestContext.of(alice), "whole", Vectors.of("v/ops/covia/write"), Caps.UNRESTRICTED);
		assertEquals(TokenAdapter.TOKEN_NOT_COVERED.formatted("whole"), refusal(tool(narrow, "v/ops/mcp/update-token",
			Maps.of(Fields.NAME, "whole", Fields.ROTATE, true))));
		done(tool(narrow, "v/ops/mcp/update-token", Maps.of(Fields.NAME, "narrow", Fields.ROTATE, true)));

		// What it made keeps its own caps once it is gone
		deleteToken(alice, "narrow");
		assertTrue(mayWrite(throughChild, alice, "w/shared/notes"));
		assertFalse(mayWrite(throughChild, alice, "w/private/x"));
	}

	@Test
	public void aRestrictedTokenNeverActsWithItsIssuersWholeAuthority(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID("bob-" + info.getDisplayName());
		engine.getVenueState().users().ensure(bob);
		AVector<ACell> tools = Vectors.of("v/ops/user/info", "v/ops/user/authentication-list", "v/ops/hitl/respond");
		Issued restricted = issue(RequestContext.of(alice), "restricted", tools, Vectors.of(cap("w/", Capability.CRUD)));
		Issued unrestricted = issue(RequestContext.of(alice), "unrestricted", tools, Caps.UNRESTRICTED);
		RequestContext narrowed = engine.tokenContext(restricted.ref());
		RequestContext whole = engine.tokenContext(unrestricted.ref());

		assertFalse(engine.holdsAuthorityOf(narrowed, alice));
		assertTrue(engine.holdsAuthorityOf(whole, alice), "an unrestricted token is its issuer's authority");
		assertEquals(alice, narrowed.getAuthorityDID(), "a token's request has its issuer's authority");
		assertEquals(alice, whole.getAuthorityDID());

		// Reading or managing the user itself needs all of the user's authority
		for (String op : new String[] {"v/ops/user/info", "v/ops/user/authentication-list"}) {
			refused(tool(restricted, op, Maps.of(Fields.DID, alice)));
			done(tool(unrestricted, op, Maps.of(Fields.DID, alice)));
		}

		// Answering an ask mints a grant as the inbox owner: checked before the ask is looked up
		assertEquals(HITLAdapter.ANSWER_NEEDS_WHOLE_AUTHORITY, refusal(tool(restricted, "v/ops/hitl/respond", Maps.empty())));
		assertNotEquals(HITLAdapter.ANSWER_NEEDS_WHOLE_AUTHORITY, refusal(tool(unrestricted, "v/ops/hitl/respond", Maps.empty())),
			"an unrestricted token gets as far as the missing id");

		// Acting for another user, or as an agent, starts from the user's own authority
		assertEquals(Engine.SUDO_NARROWED, assertThrows(AuthException.class, () -> engine.sudoContext(whole, bob)).getMessage());
		agent(alice, "helper", Caps.UNRESTRICTED);
		assertEquals(Engine.STEP_NARROWED.formatted(alice, "helper"),
			assertThrows(AuthException.class, () -> engine.stepContext(narrowed, Strings.create("helper"))).getMessage());
		assertNotNull(engine.stepContext(whole, Strings.create("helper")), "all of the owner's authority makes it act");
	}

	@Test
	public void aTokenAnAgentIssuedMakesItActOnlyWithItsWholeAuthority(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID("bob-" + info.getDisplayName());
		engine.getVenueState().users().ensure(bob);
		AString helperId = Strings.create("helper");
		RequestContext helper = agent(alice, "helper", Caps.UNRESTRICTED);
		AVector<ACell> tools = Vectors.of("v/ops/llmagent/chat");
		Issued restricted = issue(helper, "restricted", tools,
			Vectors.of(cap("v/ops/", Abilities.INVOKE), cap("w/shared/", Capability.CRUD)));
		Issued unrestricted = issue(helper, "unrestricted", tools, Caps.UNRESTRICTED);

		// A request through the agent's token drives the agent's execution, as its own run does
		RequestContext narrowed = engine.tokenContext(restricted.ref());
		assertEquals(helperId, narrowed.getAgentId());
		assertEquals(Engine.STEP_NARROWED.formatted(helper.getAuthorityDID(), "helper"),
			assertThrows(AuthException.class, () -> engine.stepContext(narrowed, helperId)).getMessage(),
			"a restricted token does not make its agent act");

		// An unrestricted one does, and the step goes on carrying it
		RequestContext step = engine.stepContext(engine.tokenContext(unrestricted.ref()), helperId);
		assertEquals(Vectors.of(unrestricted.ref()), step.getTokens());
		assertEquals(Engine.SUDO_NARROWED, assertThrows(AuthException.class, () -> engine.sudoContext(step, bob)).getMessage());
		assertTrue(mayWrite(step, alice, "w/private/x"));
		complete(run("v/ops/mcp/delete-token", Maps.of(Fields.NAME, "unrestricted"), helper));
		assertFalse(mayWrite(step, alice, "w/private/x"), "a step stops with the token that started it");
	}

	@Test
	public void aTokenReachesWhatItsIssuerMadeOnlyByItsCaps(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		complete(run("v/ops/covia/write", Maps.of(Fields.PATH, "w/seed", Fields.VALUE, 0), RequestContext.of(alice)));
		RequestContext helper = agent(alice, "helper", Vectors.of(cap("v/ops/", Abilities.INVOKE),
			cap("x/token/", Abilities.MCP_TOKEN), cap("w/", Capability.CRUD), cap("j/", Abilities.JOB_READ)));
		Job made = run("v/ops/covia/write", Maps.of(Fields.PATH, "w/made", Fields.VALUE, 1), helper);
		complete(made);
		AVector<ACell> tools = Vectors.of("v/ops/covia/read");
		RequestContext workspaceOnly = engine.tokenContext(issue(helper, "workspace", tools, Vectors.of(cap("w/", Capability.CRUD))).ref());
		RequestContext jobReader = engine.tokenContext(issue(helper, "jobs", tools, Vectors.of(cap("j/", Abilities.JOB_READ))).ref());

		assertNotNull(engine.jobs().getJobData(made.getID(), helper), "the agent reads the job it made");
		assertThrows(AuthException.class, () -> engine.jobs().getJobData(made.getID(), workspaceOnly),
			"its token reaches it only as its caps allow");
		assertNotNull(engine.jobs().getJobData(made.getID(), jobReader));
	}

	/**
	 * What a token asks an agent is its to read and cancel by any route, with
	 * no job ability, whichever way the agent runs; no other token's, and not
	 * its to delete. Any other job it starts it reaches only by its caps.
	 */
	@Test
	public void aTokenFollowsWhatItAskedAnAgent(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		RequestContext owner = RequestContext.of(alice);
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "worker",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)), owner));
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "proxy",
			"agent", Maps.of(Fields.ADAPTER, "remoteagent", Fields.AGENT_ID, "worker")), owner));
		AVector<ACell> tools = Vectors.of("v/ops/agent/request");
		AVector<ACell> caps = Vectors.of(cap("v/", Abilities.INVOKE), cap("g/", Abilities.AGENT_REQUEST));
		RequestContext asker = engine.tokenContext(issue(owner, "asker", tools, caps).ref());
		RequestContext other = engine.tokenContext(issue(owner, "other", tools, caps).ref());

		for (String agentId : new String[] {"worker", "proxy"}) {
			Job ask = engine.jobs().invokeOperation("v/ops/agent/request",
				Maps.of(Fields.AGENT_ID, agentId, Fields.INPUT, Maps.of("task", "wait")), asker);
			try {
				TestEngine.awaitJob(ask, j -> j.getData().containsKey(Fields.ADDRESS), 10000, () -> agentId + " never took it");
				AMap<AString, ACell> record = engine.jobs().getJobData(ask.getID(), asker);
				assertNotNull(record, agentId);
				assertTrue(AccessControl.askedIt(asker, alice, record));
				assertFalse(AccessControl.askedIt(asker, alice, record.assoc(Fields.CALLER,
					Principals.agentDID(alice, Strings.create("worker")))), "what an agent asks while a token drives it is the agent's");
				assertThrows(AuthException.class, () -> engine.jobs().getJobData(ask.getID(), other), agentId);
				assertThrows(AuthException.class, () -> engine.jobs().cancelJob(ask.getID(), other), agentId);
				assertThrows(AuthException.class, () -> engine.jobs().deliverMessage(ask.getID(), Maps.empty(), asker),
					"to send it more needs agent/message");
				assertThrows(AuthException.class, () -> engine.jobs().deleteJob(ask.getID(), asker), agentId);
				assertFalse(ask.isFinished(), () -> "a refused call changes nothing: " + ask.getData());
				engine.jobs().cancelJob(ask.getID(), asker);
				assertEquals(Status.CANCELLED, ask.getStatus());
			} finally { ask.cancel(); }
		}

		Job echo = run("v/test/ops/echo", Maps.of("echo", "mine"), asker);
		assertEquals(Status.COMPLETE, echo.getStatus(), echo::getErrorMessage);
		assertThrows(AuthException.class, () -> engine.jobs().getJobData(echo.getID(), asker));
	}

	@Test
	public void aTokensReachIntoAnotherUserIsWithinItsCaps(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID("bob-" + info.getDisplayName());
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "desk",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.ACCEPTS, Vectors.of(alice))), RequestContext.of(bob)));
		AString desk = Strings.create(bob + "/g/desk");
		AVector<ACell> tools = Vectors.of("v/ops/agent/request");

		assertTrue(engine.authorityCovers(RequestContext.of(alice), desk, Abilities.AGENT_REQUEST), "Bob's agent admits Alice");
		assertTrue(engine.authorityCovers(engine.tokenContext(issue(RequestContext.of(alice), "whole", tools, Caps.UNRESTRICTED).ref()),
			desk, Abilities.AGENT_REQUEST));
		assertFalse(engine.authorityCovers(engine.tokenContext(issue(RequestContext.of(alice), "workspace", tools,
			Vectors.of(cap("w/", Capability.CRUD))).ref()), desk, Abilities.AGENT_REQUEST),
			"an admission reaches a token's request only as far as its caps");
	}

	/** Why the call was refused, as its caller is told. */
	private static String refusal(CompletableFuture<ACell> result) {
		ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
		return e.getCause().getMessage();
	}
}
