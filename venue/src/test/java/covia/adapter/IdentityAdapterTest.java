package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.token.AccessToken;
import covia.adapter.token.AccessTokens;
import covia.api.Abilities;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

class IdentityAdapterTest {
	private final Engine engine = TestEngine.ENGINE;
	private static final String DESCRIPTION = "Private collaborator description";
	private static final String GUIDANCE = "Ask before disclosing the agenda";
	private static final String GET = "identity/get";
	private static final String SET = "identity/set";
	private AString owner;
	private RequestContext me;

	@BeforeEach void setup(TestInfo info) {
		owner = TestEngine.uniqueDID(info);
		engine.admitUser(owner);
		me = RequestContext.of(owner);
	}

	private Job job(RequestContext ctx, String path, Object... pairs) {
		Job job = engine.jobs().invokeOperation("v/ops/" + path, Maps.of(pairs), ctx);
		TestEngine.awaitJob(job, Job::isFinished, 5000, () -> path);
		return job;
	}

	private ACell complete(Job job) {
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	private ACell run(RequestContext ctx, String op, Object... pairs) {
		return complete(job(ctx, op, pairs));
	}

	private void refused(RequestContext ctx, String op, Object... pairs) {
		Job failed = job(ctx, op, pairs);
		assertEquals(Status.FAILED, failed.getStatus(), () -> failed.getData().toString());
		assertNotNull(failed.getErrorMessage());
	}

	private RequestContext agent(String id, String resource) {
		var invoke = Capability.create(Strings.create("v/ops/identity/"), Abilities.INVOKE);
		run(me, "agent/create", "agentId", id, "config", Maps.of("operation", "v/test/ops/echo",
			"caps", Vectors.of(invoke, Capability.create(Strings.create(resource), Abilities.IDENTITY_READ))));
		return engine.context(owner, Principals.agentDID(owner, Strings.create(id)));
	}

	private RequestContext token() {
		ACell made = run(me, "token/create", "name", "codex",
			"access", Maps.of(MCPAdapter.ACCESS_POINT, Maps.of("tools", Vectors.of("v/ops/identity/get"))));
		return engine.tokenContext(engine.tokens().lookup(RT.getIn(made, "token").toString()));
	}

	private void privateFieldsAbsent(ACell value) {
		assertNotNull(value);
		assertFalse(value.toString().contains(DESCRIPTION));
		assertFalse(value.toString().contains(GUIDANCE));
	}

	@Test void tokenNotesFollowRotationAndRejectStaleReadsAndEdits() {
		RequestContext bearer = token();
		var before = engine.tokens().token(owner, Strings.create("codex")).snapshot();
		ACell initial = run(me, GET, "token", "codex");
		ACell mark = RT.getIn(initial, "fingerprint");
		assertEquals(before.reference().getHash().toHexString(), mark.toString());
		assertEquals(owner, RT.getIn(initial, "issuer"));
		assertNull(RT.getIn(initial, "description"));
		Job edit = job(me, SET, "token", "codex", "fingerprint", mark, "description", DESCRIPTION, "handlingInstructions", GUIDANCE);
		privateFieldsAbsent(complete(edit));
		privateFieldsAbsent(engine.jobs().getJobData(edit.getID(), me));
		privateFieldsAbsent(run(me, "token/list"));
		privateFieldsAbsent(run(me, "covia/read", "path", "x/token/codex"));
		assertEquals(before.record(), engine.tokens().token(owner, before.name()).record().dissoc(Fields.IDENTITY_NOTES));
		refused(bearer, GET, "token", "codex");
		refused(bearer, SET, "token", "codex", "fingerprint", mark);
		run(me, "token/update", "name", "codex", "rotate", true);
		Job get = job(me, GET, "token", "codex", "fingerprint", mark);
		ACell notes = complete(get);
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(notes, "description"));
		assertEquals(Strings.create(GUIDANCE), RT.getIn(notes, "handlingInstructions"));
		privateFieldsAbsent(engine.jobs().getJobData(get.getID(), me));
		run(me, "token/delete", "name", "codex");
		refused(me, GET, "token", "codex");
		token();
		ACell fresh = run(me, GET, "token", "codex");
		assertNotEquals(mark, RT.getIn(fresh, "fingerprint"));
		privateFieldsAbsent(fresh);
		refused(me, GET, "token", "codex", "fingerprint", mark);
		refused(me, SET, "token", "codex", "fingerprint", mark, "description", DESCRIPTION);
		privateFieldsAbsent(run(me, GET, "token", "codex"));
	}

	@Test void agentReadsOnlyGrantedTargetsAndCannotWrite() {
		token();
		RequestContext reader = agent("assistant", "x/identity/token/codex");
		ACell mark = RT.getIn(run(me, GET, "token", "codex"), "fingerprint");
		RequestContext signedIn = engine.requestContext(owner, null, Strings.create("http"), null, null);
		run(signedIn, SET, "token", "codex", "fingerprint", mark, "description", DESCRIPTION);
		// A room or job may supply the public mark as cells or as JSON text.
		var action = AccessToken.mark(engine.tokens().token(owner, Strings.create("codex")).reference());
		ACell fingerprint = action.get(Fields.FINGERPRINT);
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(run(reader, GET, "token", action.get(Fields.TOKEN),
			"fingerprint", fingerprint), "description"));
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(run(reader, GET, "token", "codex",
			"fingerprint", fingerprint.toString()), "description"));
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(run(reader, GET, "token", "codex"), "description"));
		refused(reader, GET, "agentId", "assistant");
		refused(reader, SET, "token", "codex", "fingerprint", mark);
		refused(agent("ordinary", "x/token"), GET, "token", "codex");
		refused(me, GET, "token", "codex", "owner", "did:example:other");
		assertFalse(engine.authorityCovers(reader, Strings.create("w/private"), Capability.CRUD_READ));
	}

	@Test void privateAgentNotesClearAndNeverFollowRecreation() {
		RequestContext reader = agent("reader", "x/identity/agent/helper");
		agent("helper", "x/identity/agent/reader");
		run(me, SET, "agentId", "helper", "description", DESCRIPTION, "handlingInstructions", GUIDANCE);
		assertEquals(Strings.create(GUIDANCE), RT.getIn(run(reader, GET, "agentId", "helper"), "handlingInstructions"));
		privateFieldsAbsent(engine.getAgent(owner, Strings.create("helper")).getRecord());
		privateFieldsAbsent(run(me, "agent/list"));
		run(me, SET, "agentId", "helper", "description", "");
		privateFieldsAbsent(run(reader, GET, "agentId", "helper"));
		run(me, SET, "agentId", "helper", "description", DESCRIPTION);
		run(me, "agent/delete", "agentId", "helper", "remove", true);
		refused(me, GET, "agentId", "helper");
		agent("helper", "x/identity/agent/reader");
		privateFieldsAbsent(run(me, GET, "agentId", "helper"));
		run(me, SET, "agentId", "helper", "handlingInstructions", GUIDANCE);
		engine.deleteUser(engine.venueContext(), owner);
		assertNull(RT.getIn(engine.adapterState("identity").get(), owner));
	}

	@Test void sameNamesInAnotherAccountDoNotReadOrEditTheOwnersNotes() {
		agent("helper", "x/identity");
		run(me, SET, "agentId", "helper", "description", DESCRIPTION);
		AString other = TestEngine.uniqueDID("IdentityAdapterTest-other");
		engine.admitUser(other);
		RequestContext visitor = RequestContext.of(other);
		run(visitor, "agent/create", "agentId", "helper", "config", Maps.of("operation", "v/test/ops/echo"));
		privateFieldsAbsent(run(visitor, GET, "agentId", "helper"));
		run(visitor, SET, "agentId", "helper", "description", "another account");
		refused(visitor, GET, "agentId", "helper", "owner", owner);
		refused(engine.context(owner), GET, "agentId", "helper");
		refused(RequestContext.of(engine.publicPrincipal()), GET, "agentId", "helper");
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(run(me, GET, "agentId", "helper"), "description"));
	}

	@Test void malformedRequestsCannotClearNotes() {
		token();
		String mistakenKey = AccessTokens.newBearer();
		Job bad = job(me, GET, "token", mistakenKey);
		assertEquals(Status.FAILED, bad.getStatus());
		assertFalse(engine.jobs().getJobData(bad.getID(), me).toString().contains(mistakenKey));
		refused(me, GET);
		refused(me, GET, "token", "codex", "agentId", "helper");
		refused(me, GET, "agentId", "../helper");
		refused(me, SET, "token", "codex", "description", DESCRIPTION);
		ACell mark = RT.getIn(run(me, GET, "token", "codex"), "fingerprint");
		run(me, SET, "token", "codex", "fingerprint", mark, "description", DESCRIPTION);
		refused(me, SET, "token", "codex", "fingerprint", mark, "handlingInstructions", "é".repeat(4097));
		refused(me, SET, "token", "codex", "fingerprint", mark, "instructions", GUIDANCE);
		assertEquals(Strings.create(DESCRIPTION), RT.getIn(run(me, GET, "token", "codex"), "description"));
	}

	@Test void customOperationCannotRemoveRedaction() {
		agent("helper", "x/identity");
		run(me, SET, "agentId", "helper", "description", DESCRIPTION);
		var meta = engine.getAdapter("identity").getOperations().get(Strings.create("get"));
		AMap<AString, ACell> op = RT.ensureMap(meta.get(Fields.OPERATION));
		Job job = engine.jobs().invokeOperation(meta.assoc(Fields.OPERATION, op.dissoc(Fields.SECRET_FIELDS)),
			Maps.of("agentId", "helper"), me);
		TestEngine.awaitJob(job, Job::isFinished, 5000, () -> GET);
		assertEquals(Status.FAILED, job.getStatus());
		privateFieldsAbsent(job.getData());
	}
}
