package covia.adapter.rule;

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
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.Cap;
import covia.lattice.CapabilityChecker;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * Rules (RULES.md): a requirement its owner places on a resource binds every
 * request that uses it, whatever let the request in, and grants nothing.
 */
class RuleAdapterTest {

	private static final Engine engine = TestEngine.ENGINE;
	private static final String ALLOW = "v/test/ops/allowgate";
	private static final String DENY = "v/test/ops/denygate";
	private static final String TOLD = "v/ops/rule-test/told";
	private static final String WRITE = "v/ops/covia/write";
	private static final String READ = "v/ops/covia/read";
	private static final String DELETE = "v/ops/covia/delete";

	/** What a gate was told, and whose authority it ran with. */
	record Asked(AMap<AString, ACell> input, AString ranAs) {}

	/** A gate that passes and keeps what it was told and whom it ran as. */
	static final class Recorder extends AAdapter {
		final ConcurrentLinkedQueue<Asked> asked = new ConcurrentLinkedQueue<>();

		@Override public String getName() { return "rule-test"; }
		@Override public String getDescription() { return "Records each gate check of a rule"; }
		@Override protected void installAssets() {
			installAsset("rule-test/told", Maps.of(Fields.NAME, "Recording gate",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "rule-test:told")));
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			asked.add(new Asked(RT.ensureMap(input), ctx.getAuthorityDID()));
			return CompletableFuture.completedFuture(Maps.empty());
		}
	}

	private static synchronized Recorder recorder() {
		if (engine.getAdapter("rule-test") instanceof Recorder r) return r;
		Recorder r = new Recorder();
		engine.registerAdapter(r);
		return r;
	}

	private static Job run(String operation, ACell input, RequestContext ctx) {
		return engine.jobs().invokeOperation(operation, input, ctx);
	}

	private static ACell complete(Job job) {
		job.awaitResult(10_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	/** The error of an operation that must fail. */
	private static String refused(String operation, ACell input, RequestContext ctx) {
		Job job;
		try {
			job = run(operation, input, ctx);
		} catch (CoviaException e) {
			return e.getMessage();
		}
		try {
			job.awaitResult(10_000);
		} catch (RuntimeException e) {
			// its failure is read from the job
		}
		assertEquals(Status.FAILED, job.getStatus(), "the operation should be refused");
		return job.getErrorMessage();
	}

	private static void write(AString owner, String path) {
		complete(run(WRITE, Maps.of(Fields.PATH, path, Fields.VALUE, "v"), RequestContext.of(owner)));
	}

	private static ACell rule(AString owner, String name, String with, AString can, ACell nb) {
		return complete(run("v/ops/rule/create", Maps.of(Fields.NAME, name, Capability.WITH, with,
			Capability.CAN, can, Capability.NB, nb), RequestContext.of(owner)));
	}

	private static ACell gate(String operation) {
		return Maps.of(Cap.GATE, operation);
	}

	/** A request through a new access token of {@code owner}'s with {@code caps}. */
	private static RequestContext viaToken(AString owner, String name, ACell caps) {
		ACell made = complete(run("v/ops/token/create", Maps.of(Fields.NAME, name,
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of(DELETE, "v/ops/rule/list", "v/ops/rule/delete"))),
			Fields.CAPS, caps), RequestContext.of(owner)));
		return engine.requestContext(owner, engine.tokens().lookup(RT.getIn(made, Fields.TOKEN).toString()));
	}

	private static ACell path(String path) {
		return Maps.of(Fields.PATH, path);
	}

	private static String refusal(AString owner, String with, AString can) {
		return CapabilityChecker.RULE_REFUSES.formatted(can, owner + "/" + with, "").trim();
	}

	@Test void aRuleBindsEveryRequestWhateverLetItIn(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/keep");
		write(owner, "w/other");
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		String refusal = refusal(owner, "w/keep", Capability.CRUD_DELETE);

		RequestContext inPerson = RequestContext.of(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		RequestContext token = viaToken(owner, "full", Strings.create("unrestricted"));
		for (RequestContext ctx : new RequestContext[] {inPerson, agent, token}) {
			String why = refused(DELETE, path("w/keep"), ctx);
			assertTrue(why.startsWith(refusal), why);
		}
		assertFalse(engine.authorityCovers(inPerson, Strings.create("w/keep"), Capability.CRUD_DELETE));

		assertNotNull(complete(run(READ, path("w/keep"), agent)), "a rule covers its own ability alone");
		complete(run(DELETE, path("w/other"), agent));
	}

	@Test void aRuleCoversWhatIsBeneathItsResourceAndWhatContainsIt(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/ledger/2026/dec");
		rule(owner, "ledger", "w/ledger/2026", Capability.CRUD_DELETE, gate(DENY));
		RequestContext ctx = RequestContext.of(owner);

		assertTrue(refused(DELETE, path("w/ledger/2026/dec"), ctx).startsWith(refusal(owner, "w/ledger/2026", Capability.CRUD_DELETE)));
		assertTrue(refused(DELETE, path("w/ledger"), ctx).startsWith(refusal(owner, "w/ledger/2026", Capability.CRUD_DELETE)),
			"deleting what contains the resource does not go around its rule");
	}

	@Test void aRuleNeverAuthorises(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/a");
		rule(owner, "open", "w/a", Capability.CRUD_DELETE, gate(ALLOW));
		RequestContext readOnly = viaToken(owner, "reader", Vectors.of(
			Capability.create(Strings.create(""), Abilities.INVOKE),
			Capability.create(Strings.create("w/"), Capability.CRUD_READ)));

		String why = refused(DELETE, path("w/a"), readOnly);
		assertFalse(why.startsWith(refusal(owner, "w/a", Capability.CRUD_DELETE)), "its caps refuse it, not the rule: " + why);
		complete(run(DELETE, path("w/a"), RequestContext.of(owner)));
	}

	@Test void aRulesGateIsToldTheRequestAndRunsAsTheOwner(TestInfo info) {
		Recorder recorder = recorder();
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/a");
		rule(owner, "told", "w/", Capability.CRUD_DELETE, gate(TOLD));
		AString agent = Principals.agentDID(owner, Strings.create("helper"));

		complete(run(DELETE, path("w/a"), viaToken(owner, "tidy", Strings.create("unrestricted"))));
		Asked token = asked(recorder, owner, owner);
		assertEquals(owner, token.ranAs());
		assertEquals(Strings.create(DELETE), token.input().get(Fields.OPERATION));
		assertEquals(Strings.create(owner + "/w/a"), token.input().get(Capability.WITH));
		assertEquals(Capability.CRUD_DELETE, token.input().get(Capability.CAN));
		assertEquals(Fields.TOKEN, RT.getIn(token.input(), Fields.REQUEST, Fields.ENTRY));
		assertEquals(Vectors.of(Strings.create(owner + "/x/token/tidy")), RT.getIn(token.input(), Fields.REQUEST, Fields.TOKENS));

		write(owner, "w/b");
		complete(run(DELETE, path("w/b"), RequestContext.ofAgent(owner, Strings.create("helper"))));
		Asked asked = asked(recorder, owner, agent);
		assertEquals(owner, asked.ranAs(), "the gate runs with the authority of the rule's owner, whoever acts");
		assertEquals(agent, RT.getIn(asked.input(), Fields.REQUEST, Fields.AUTHORITY));
	}

	/** What the gate was told of a use of {@code owner}'s resource by {@code caller}. */
	private static Asked asked(Recorder recorder, AString owner, AString caller) {
		for (Asked asked : recorder.asked) {
			AString with = RT.ensureString(asked.input().get(Capability.WITH));
			if (with != null && with.toString().startsWith(owner + "/") && caller.equals(asked.input().get(Fields.CALLER))) return asked;
		}
		return fail("the gate was not asked about " + caller);
	}

	@Test void aUrlRuleBoundsWhereAValueMayGo(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		rule(owner, "key", "s/KEY", Abilities.SECRET_USE, Maps.of(Cap.URL, "https://api.example.com/v1/"));
		RequestContext ctx = RequestContext.of(owner);
		AString key = Strings.create("s/KEY");

		assertTrue(engine.authorityCovers(ctx, key, Abilities.SECRET_USE, Strings.create("https://api.example.com/v1/chat")));
		assertFalse(engine.authorityCovers(ctx, key, Abilities.SECRET_USE, Strings.create("https://elsewhere.example.com/")));
		assertFalse(engine.authorityCovers(ctx, key, Abilities.SECRET_USE), "a use that names no destination does not satisfy it");
		assertTrue(engine.authorityCovers(ctx, Strings.create("s/OTHER"), Abilities.SECRET_USE));
	}

	@Test void aQuestionAskedBeforeTheInputCountsARulesGateAsPassing(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		RequestContext ctx = RequestContext.of(owner);
		AString keep = Strings.create("w/keep");

		assertTrue(engine.authorityMayCover(ctx, keep, Capability.CRUD_DELETE));
		assertFalse(engine.authorityCovers(ctx, keep, Capability.CRUD_DELETE));
	}

	@Test void aRuleOnACallableBindsACallItsGateAdmits(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID("bob-" + info.getDisplayName());
		write(alice, "w/a");
		complete(run("v/ops/callable/create", Maps.of(Fields.NAME, "reader", Fields.OPERATION, READ,
			Fields.CAPS, Vectors.of(Capability.create(Strings.create("w/"), Capability.CRUD_READ)),
			Fields.GATE, "v/ops/callable/gates/anyone"), RequestContext.of(alice)));
		ACell call = Maps.of(Fields.CALLABLE, alice + "/x/callable/reader", Fields.INPUT, path("w/a"));
		complete(run("v/ops/callable/call", call, RequestContext.of(bob)));

		rule(alice, "closed", "x/callable/reader", Abilities.CALLABLE_CALL, gate(DENY));
		assertTrue(refused("v/ops/callable/call", call, RequestContext.of(bob))
			.startsWith(refusal(alice, "x/callable/reader", Abilities.CALLABLE_CALL)));
	}

	@Test void onlyItsOwnerPresentInPersonSetsARule(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/keep");
		RequestContext inPerson = RequestContext.of(owner);
		ACell made = rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		assertEquals(Strings.create("keep"), RT.getIn(made, Fields.NAME));
		assertNull(RT.getIn(made, Fields.ID), "a rule's id is never shown");

		RequestContext token = viaToken(owner, "full", Strings.create("unrestricted"));
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		ACell keep = Maps.of(Fields.NAME, "keep");
		assertEquals(RuleAdapter.NOT_PRESENT, refused("v/ops/rule/delete", keep, token));
		assertEquals(RuleAdapter.NOT_PRESENT, refused("v/ops/rule/delete", keep, agent));
		assertEquals(RuleAdapter.NOT_PRESENT, refused("v/ops/rule/update", Maps.of(Fields.NAME, "keep", Capability.NB, gate(ALLOW)), agent));
		assertEquals(CVMLong.ONE, RT.getIn(complete(run("v/ops/rule/list", Maps.empty(), token)), Fields.TOTAL),
			"a token that may read x/rule lists them");

		ACell shown = RT.getIn(complete(run(READ, path("x/rule/keep"), inPerson)), Fields.VALUE);
		assertEquals(Strings.create("w/keep"), RT.getIn(shown, Capability.WITH));
		assertEquals(Capability.CRUD_DELETE, RT.getIn(shown, Capability.CAN));

		complete(run("v/ops/rule/update", Maps.of(Fields.NAME, "keep", Capability.NB, gate(ALLOW)), inPerson));
		complete(run(DELETE, path("w/keep"), agent));

		write(owner, "w/keep");
		complete(run("v/ops/rule/update", Maps.of(Fields.NAME, "keep", Capability.NB, gate(DENY)), inPerson));
		assertNotNull(refused(DELETE, path("w/keep"), agent));
		complete(run("v/ops/rule/delete", keep, inPerson));
		complete(run(DELETE, path("w/keep"), agent));
	}

	@Test void aRuleIsACapabilityWithACaveatOnAResourceOfItsOwners(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		AString other = TestEngine.uniqueDID("other-" + info.getDisplayName());
		RequestContext ctx = RequestContext.of(owner);
		ACell nb = gate(ALLOW);

		assertEquals(RuleAdapter.CAVEAT_REQUIRED, refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "bare", Capability.WITH, "w/a", Capability.CAN, Capability.CRUD_DELETE), ctx));
		assertEquals(RuleAdapter.RULE_MALFORMED.formatted(Cap.UNKNOWN_CAVEAT + "limit"), refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "odd", Capability.WITH, "w/a", Capability.CAN, Capability.CRUD_DELETE,
				Capability.NB, Maps.of("limit", "3")), ctx));
		assertEquals(RuleAdapter.WITH_NOT_OWN.formatted(other), refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "theirs", Capability.WITH, other + "/w/a", Capability.CAN, Capability.CRUD_DELETE,
				Capability.NB, nb), ctx));
		assertEquals(RuleAdapter.NAME_INVALID, refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "Not A Name", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, nb), ctx));

		rule(owner, "once", "w/a", Capability.CRUD_DELETE, nb);
		assertEquals(RuleAdapter.RULE_EXISTS.formatted("once"), refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "once", Capability.WITH, "w/a", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, nb), ctx));
		assertEquals(RuleAdapter.RULE_NOT_FOUND.formatted("none"), refused("v/ops/rule/delete", Maps.of(Fields.NAME, "none"), ctx));
	}
}
