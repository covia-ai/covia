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
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.agent.Skills;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.RuleRefusedException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.Cap;
import covia.lattice.Caps;
import covia.lattice.CapabilityChecker;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * Rules (RULES.md): a requirement its owner places on a resource binds every
 * request that uses it but the owner's own, whatever let the request in, and
 * grants nothing.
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
		return viaToken(owner, name, Vectors.of(DELETE, READ, "v/ops/rule/list", "v/ops/rule/delete"), caps);
	}

	/** As {@link #viaToken(AString, String, ACell)}, for a token that offers {@code tools}. */
	private static RequestContext viaToken(AString owner, String name, ACell tools, ACell caps) {
		ACell made = complete(run("v/ops/token/create", Maps.of(Fields.NAME, name,
			"access", Maps.of("mcp", Maps.of("tools", tools)),
			Fields.CAPS, caps), RequestContext.of(owner)));
		return engine.requestContext(owner, engine.tokens().lookup(RT.getIn(made, Fields.TOKEN).toString()));
	}

	private static ACell path(String path) {
		return Maps.of(Fields.PATH, path);
	}

	private static String refusal(AString owner, String with, AString can) {
		return CapabilityChecker.RULE_REFUSES.formatted(can, owner + "/" + with, "").trim();
	}

	@Test void aRuleBindsEveryRequestButItsOwnersOwn(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/keep");
		write(owner, "w/other");
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		String refusal = refusal(owner, "w/keep", Capability.CRUD_DELETE);

		RequestContext inPerson = RequestContext.of(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		RequestContext token = viaToken(owner, "full", Strings.create("unrestricted"));
		RequestContext narrowed = inPerson.withCaps(Vectors.of((ACell) Capability.create(Strings.create(""), Capability.TOP)));
		for (RequestContext ctx : new RequestContext[] {agent, token, narrowed}) {
			String why = refused(DELETE, path("w/keep"), ctx);
			assertTrue(why.startsWith(refusal), why);
		}
		assertFalse(engine.authorityCovers(agent, Strings.create("w/keep"), Capability.CRUD_DELETE));

		assertNotNull(complete(run(READ, path("w/keep"), agent)), "a rule covers its own ability alone");
		complete(run(DELETE, path("w/other"), agent));

		assertTrue(engine.authorityCovers(inPerson, Strings.create("w/keep"), Capability.CRUD_DELETE));
		complete(run(DELETE, path("w/keep"), inPerson));
	}

	@Test void aRuleNeverBindsItsOwnerActingDirectly(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		RequestContext token = viaToken(owner, "full", Strings.create("unrestricted"));
		write(owner, "w/a");
		ACell made = complete(run("v/ops/rule/create", Maps.of(Fields.NAME, "all",
			Capability.CAN, "*", Capability.NB, gate(DENY)), inPerson));
		assertNull(RT.getIn(made, Capability.WITH), "a rule with no resource is on the whole account");

		String refusal = CapabilityChecker.RULE_REFUSES.formatted("*", owner, "").trim();
		for (RequestContext ctx : new RequestContext[] {agent, token}) {
			assertTrue(refused(READ, path("w/a"), ctx).contains(refusal));
			assertTrue(refused("v/ops/rule/list", Maps.empty(), ctx).startsWith(refusal), "the rules themselves included");
		}
		assertNotNull(complete(run(READ, path("w/a"), inPerson)));
		assertEquals(CVMLong.create(engine.startingRules().count() + 1),
			RT.getIn(complete(run("v/ops/rule/list", Maps.empty(), inPerson)), Fields.TOTAL));
		complete(run("v/ops/rule/delete", Maps.of(Fields.NAME, "all"), inPerson));
		assertNotNull(complete(run(READ, path("w/a"), agent)), "so its owner can always remove a rule");
	}

	@Test void aRuleCoversWhatIsBeneathItsResourceAndWhatContainsIt(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		write(owner, "w/ledger/2026/dec");
		rule(owner, "ledger", "w/ledger/2026", Capability.CRUD_DELETE, gate(DENY));
		RequestContext ctx = RequestContext.ofAgent(owner, Strings.create("helper"));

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

	@Test void theOwnerGatePassesTheOwnerInPersonAndCallersItsRuleLists(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		String gate = "v/ops/rule/gates/owner";
		rule(owner, "mine", "w/", Capability.CRUD_DELETE, gate(gate));
		RequestContext inPerson = RequestContext.of(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		RequestContext token = viaToken(owner, "full", Strings.create("unrestricted"));
		AString agentDID = Principals.agentDID(owner, Strings.create("helper"));
		Runnable refill = () -> write(owner, "w/a");

		refill.run();
		complete(run(DELETE, path("w/a"), inPerson));
		refill.run();
		complete(run(DELETE, path("w/a"), token));
		refill.run();
		assertTrue(refused(DELETE, path("w/a"), agent).contains(RuleAdapter.NOT_THE_OWNER.formatted(owner)));

		ACell update = Maps.of(Fields.NAME, "mine", Capability.NB, Maps.of(Cap.GATE, gate,
			Cap.ARGS, Maps.of("present", "direct", Fields.CALLERS, Vectors.of(agentDID))));
		complete(run("v/ops/rule/update", update, inPerson));
		assertTrue(refused(DELETE, path("w/a"), token).contains(RuleAdapter.NOT_DIRECT.formatted(owner)),
			"with present: direct, the owner's own access token is not the owner");
		complete(run(DELETE, path("w/a"), agent));
		refill.run();
		complete(run(DELETE, path("w/a"), inPerson));
	}

	/** An agent's call into its owner's callable has the owner's authority and
	 * origin, and is still not the owner in person, through one callable or two. */
	@Test void theOwnerGateDoesNotTakeAnAgentsCallForItsOwner(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		rule(owner, "mine", "w/", Capability.CRUD_DELETE, gate("v/ops/rule/gates/owner"));
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper", Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Caps.UNRESTRICTED)), inPerson));
		RequestContext step = engine.stepContext(inPerson, Strings.create("helper"));
		for (String[] made : new String[][] {{"remove", DELETE}, {"relay", "v/ops/callable/call"}}) {
			complete(run("v/ops/callable/create", Maps.of(Fields.NAME, made[0], Fields.OPERATION, made[1],
				Fields.CAPS, Caps.UNRESTRICTED, Fields.GATE, "v/ops/callable/gates/anyone"), inPerson));
		}
		ACell remove = Maps.of(Fields.CALLABLE, owner + "/x/callable/remove", Fields.INPUT, path("w/a"));
		ACell relayed = Maps.of(Fields.CALLABLE, owner + "/x/callable/relay", Fields.INPUT, remove);
		String notTheOwner = RuleAdapter.NOT_THE_OWNER.formatted(owner);

		write(owner, "w/a");
		assertTrue(refused(DELETE, path("w/a"), step).contains(notTheOwner));
		assertTrue(refused("v/ops/callable/call", remove, step).contains(notTheOwner),
			"the agent called, whoever's authority the callable has");
		assertTrue(refused("v/ops/callable/call", relayed, step).contains(notTheOwner),
			"and a second callable on the way changes nothing");
		complete(run("v/ops/callable/call", relayed, inPerson));
	}

	/** With present: direct the gate passes whom rules do not bind, and nobody
	 * else: the owner under caps is bound by the rule and refused by its gate. */
	@Test void theOwnerGatesDirectIsTheOwnerRulesDoNotBind(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		String gate = "v/ops/rule/gates/owner";
		rule(owner, "mine", "w/", Capability.CRUD_DELETE, Maps.of(Cap.GATE, gate, Cap.ARGS, Maps.of("present", "direct")));
		RequestContext inPerson = RequestContext.of(owner);
		RequestContext capped = inPerson.withCaps(Vectors.of(Capability.create(Strings.create(""), Capability.TOP)));
		String notDirect = RuleAdapter.NOT_DIRECT.formatted(owner);

		write(owner, "w/a");
		assertFalse(engine.actsDirectlyAs(capped, owner));
		assertTrue(refused(DELETE, path("w/a"), capped).contains(notDirect));
		complete(run(DELETE, path("w/a"), inPerson));
	}

	@Test void aUrlRuleBoundsWhereAValueMayGo(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		rule(owner, "key", "s/KEY", Abilities.SECRET_USE, Maps.of(Cap.URL, "https://api.example.com/v1/"));
		RequestContext ctx = RequestContext.ofAgent(owner, Strings.create("helper"));
		AString key = Strings.create("s/KEY");

		assertTrue(engine.authorityCovers(ctx, key, Abilities.SECRET_USE, Strings.create("https://api.example.com/v1/chat")));
		assertFalse(engine.authorityCovers(ctx, key, Abilities.SECRET_USE, Strings.create("https://elsewhere.example.com/")));
		assertFalse(engine.authorityCovers(ctx, key, Abilities.SECRET_USE), "a use that names no destination does not satisfy it");
		assertTrue(engine.authorityCovers(ctx, Strings.create("s/OTHER"), Abilities.SECRET_USE));
	}

	@Test void aQuestionAskedBeforeTheInputCountsARulesGateAsPassing(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		RequestContext ctx = RequestContext.ofAgent(owner, Strings.create("helper"));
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

	/** Changing rules is itself a rule every account starts with, which its
	 * owner changes to hand it over and gets back by removing the change. */
	@Test void changingRulesIsARuleAnAccountStartsWithAndItsOwnerMayHandOver(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "steward", Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Caps.UNRESTRICTED)), inPerson));
		AString stewardDID = Principals.agentDID(owner, Strings.create("steward"));
		RequestContext steward = engine.context(owner, stewardDID);
		ACell rules = Maps.of(Fields.NAME, RuleAdapter.RULES_RULE);
		AMap<AString, ACell> made = Maps.of(Fields.NAME, "mine", Capability.WITH, "w/", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, gate(DENY));
		String notDirect = RuleAdapter.NOT_DIRECT.formatted(owner);

		ACell started = RT.getIn(complete(run(READ, path("x/rule/" + RuleAdapter.RULES_RULE), inPerson)), Fields.VALUE);
		assertEquals(CVMBool.TRUE, RT.getIn(started, RuleAdapter.STARTING), "a new account is shown the rule it starts with");
		assertEquals(Abilities.RULE_MANAGE, RT.getIn(started, Capability.CAN));
		assertTrue(refused("v/ops/rule/create", made, steward).contains(notDirect), "an agent of any caps is not the owner");
		assertEquals(RuleAdapter.RULE_EXISTS.formatted(RuleAdapter.RULES_RULE),
			refused("v/ops/rule/create", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.WITH, "w/",
				Capability.CAN, Capability.CRUD_DELETE, Capability.NB, gate(DENY)), inPerson), "its name is taken");
		assertEquals(RuleAdapter.STARTING_RULE.formatted(RuleAdapter.RULES_RULE), refused("v/ops/rule/delete", rules, inPerson));

		// The owner lists the agent on the rule: the agent now changes rules
		ACell handed = complete(run("v/ops/rule/update", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.NB,
			Maps.of(Cap.GATE, RuleAdapter.OWNER_GATE, Cap.ARGS, Maps.of("present", "direct", Fields.CALLERS, Vectors.of(stewardDID)))), inPerson));
		assertNull(RT.getIn(handed, RuleAdapter.STARTING), "the account now holds the rule as its own");
		assertEquals(Abilities.RULE_MANAGE, RT.getIn(handed, Capability.CAN), "what the change left out is as the account started");
		assertEquals(RuleAdapter.STARTING_RULE_GUARDS.formatted(RuleAdapter.RULES_RULE),
			refused("v/ops/rule/update", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.WITH, "w/"), inPerson),
			"no change moves it off what it guards");
		complete(run("v/ops/rule/update", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.CAN, Abilities.RULE_MANAGE,
			Fields.DESCRIPTION, "My steward keeps my rules"), inPerson));
		complete(run("v/ops/rule/create", made, steward));
		assertTrue(refused("v/ops/rule/create", made.assoc(Fields.NAME, Strings.create("another")),
			RequestContext.ofAgent(owner, Strings.create("helper"))).contains(notDirect), "nobody the rule does not list");

		// Removing the change gives the account back the rule it started with
		complete(run("v/ops/rule/delete", rules, inPerson));
		assertTrue(refused("v/ops/rule/delete", Maps.of(Fields.NAME, "mine"), steward).contains(notDirect));
		complete(run("v/ops/rule/delete", Maps.of(Fields.NAME, "mine"), inPerson));
	}

	/** Listing an agent on a rule lists that agent alone: nothing else in the
	 * account, of any caps, takes its place by making a token that is it or an
	 * agent it controls, until the owner says so. */
	@Test void listingAnAgentListsNothingThatCouldMakeAWayToActAsIt(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		ACell unrestricted = Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Caps.UNRESTRICTED);
		for (String id : new String[] {"trusted", "steward"}) {
			complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, unrestricted), inPerson));
		}
		AString trustedDID = Principals.agentDID(owner, Strings.create("trusted"));
		AString stewardDID = Principals.agentDID(owner, Strings.create("steward"));
		RequestContext trusted = engine.context(owner, trustedDID), steward = engine.context(owner, stewardDID);
		RequestContext ownToken = viaToken(owner, "full", Caps.UNRESTRICTED);
		ACell listsTrusted = Maps.of(Cap.GATE, RuleAdapter.OWNER_GATE,
			Cap.ARGS, Maps.of("present", "direct", Fields.CALLERS, Vectors.of(trustedDID)));
		complete(run("v/ops/rule/update", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.NB, listsTrusted), inPerson));
		write(owner, "w/keep");
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, listsTrusted);

		String notDirect = RuleAdapter.NOT_DIRECT.formatted(owner);
		String notItsOwn = Engine.NOT_ITS_OWN.formatted(trustedDID, trustedDID);
		AMap<AString, ACell> asTrusted = Maps.of(Fields.NAME, "as-trusted", Fields.ISSUER, trustedDID,
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of(DELETE, "v/ops/rule/delete"))), Fields.CAPS, Caps.UNRESTRICTED);
		ACell rotate = Maps.of(Fields.NAME, "as-trusted", Fields.ROTATE, true);
		complete(run("v/ops/token/create", asTrusted, inPerson));
		ACell reads = Maps.of(Fields.NAME, "reader", Fields.OPERATION, READ, Fields.CAPS, Caps.UNRESTRICTED);
		ACell deletes = Maps.of(Fields.NAME, "reader", Fields.OPERATION, DELETE);
		complete(run("v/ops/callable/create", reads, trusted));
		complete(run("v/ops/token/create", asTrusted.assoc(Fields.NAME, Strings.create("narrow")).assoc(Fields.CAPS, Vectors.empty()), trusted));
		ACell widen = Maps.of(Fields.NAME, "narrow", Fields.CAPS, Caps.UNRESTRICTED);
		int n = 0;
		for (RequestContext other : new RequestContext[] {steward, ownToken}) {
			assertTrue(refused(DELETE, path("w/keep"), other).contains(notDirect));
			assertEquals(notItsOwn, refused("v/ops/token/create", asTrusted.assoc(Fields.NAME, Strings.create("borrowed")), other));
			assertEquals(notItsOwn, refused("v/ops/token/update", rotate, other), "nor takes a bearer the agent's token has");
			assertEquals(notItsOwn, refused("v/ops/token/update", widen, other), "nor widens a token of the agent's that it may hold");
			assertEquals(notItsOwn, refused("v/ops/callable/update", deletes, other), "nor changes what the agent's callable does");
			assertEquals(notItsOwn, refused("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "proxy" + (n++),
				Fields.CONFIG, unrestricted, Fields.CONTROLLER, trustedDID), other));
			assertEquals(notItsOwn, refused("v/ops/agent/update", Maps.of(Fields.AGENT_ID, "steward", Fields.CONTROLLER, trustedDID), other));
		}

		// The agent makes and rotates what is itself, and what it was listed for is still its to do
		complete(run("v/ops/token/create", asTrusted.assoc(Fields.NAME, Strings.create("own")), trusted));
		ACell rotated = complete(run("v/ops/token/update", rotate, trusted));
		RequestContext through = engine.requestContext(owner, engine.tokens().lookup(RT.getIn(rotated, Fields.TOKEN).toString()));
		assertEquals(trustedDID, through.getAuthorityDID());
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper", Fields.CONFIG, unrestricted, Fields.CONTROLLER, trustedDID), trusted));
		complete(run("v/ops/token/update", widen, trusted));
		complete(run("v/ops/callable/update", Maps.of(Fields.NAME, "reader", Fields.DESCRIPTION, "Reads for me"), trusted));

		// Whoever may change the rules could list itself, so it may make such a way too
		complete(run("v/ops/rule/update", Maps.of(Fields.NAME, RuleAdapter.RULES_RULE, Capability.NB, Maps.of(Cap.GATE, RuleAdapter.OWNER_GATE,
			Cap.ARGS, Maps.of("present", "direct", Fields.CALLERS, Vectors.of(trustedDID, stewardDID)))), inPerson));
		complete(run("v/ops/token/create", asTrusted.assoc(Fields.NAME, Strings.create("handed")), steward));
		assertEquals(notItsOwn, refused("v/ops/token/create", asTrusted.assoc(Fields.NAME, Strings.create("borrowed")), ownToken));
		complete(run(DELETE, path("w/keep"), through));
	}

	/** An adapter that declares a starting rule another adapter declares already. */
	static final class Rival extends AAdapter {
		@Override public String getName() { return "rule-rival"; }
		@Override public String getDescription() { return "Declares a starting rule that is taken"; }
		@Override public AMap<AString, ACell> startingRules() {
			return Maps.of(RuleAdapter.RULES_RULE, Maps.of(Capability.WITH, "w/", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, gate(DENY)));
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			return CompletableFuture.completedFuture(input);
		}
	}

	@Test void aStartingRulesNameBelongsToOneAdapter() {
		ConfigurationException refused = assertThrows(ConfigurationException.class, () -> engine.registerAdapter(new Rival()));
		assertEquals(Engine.STARTING_RULE_TAKEN.formatted("rule-rival", RuleAdapter.RULES_RULE, RuleAdapter.NAME), refused.getMessage());
		assertNull(engine.getAdapter("rule-rival"));
		assertEquals(Abilities.RULE_MANAGE, RT.getIn(engine.startingRules(), RuleAdapter.RULES_RULE, Capability.CAN));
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
		String notDirect = RuleAdapter.NOT_DIRECT.formatted(owner);
		assertTrue(refused("v/ops/rule/delete", keep, token).contains(notDirect), "the owner's own token is not the owner acting directly");
		assertTrue(refused("v/ops/rule/delete", keep, agent).contains(notDirect));
		assertTrue(refused("v/ops/rule/update", Maps.of(Fields.NAME, "keep", Capability.NB, gate(ALLOW)), agent).contains(notDirect));
		assertEquals(CVMLong.create(engine.startingRules().count() + 1),
			RT.getIn(complete(run("v/ops/rule/list", Maps.empty(), token)), Fields.TOTAL), "a token that may read x/rule lists them");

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
		assertEquals(RuleAdapter.WITH_NOT_IN_ACCOUNT.formatted("v/ops/covia/read"), refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "venue", Capability.WITH, "v/ops/covia/read", Capability.CAN, Abilities.INVOKE, Capability.NB, nb), ctx));
		assertEquals(RuleAdapter.NAME_INVALID, refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "Not A Name", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, nb), ctx));

		rule(owner, "once", "w/a", Capability.CRUD_DELETE, nb);
		assertEquals(RuleAdapter.RULE_EXISTS.formatted("once"), refused("v/ops/rule/create",
			Maps.of(Fields.NAME, "once", Capability.WITH, "w/a", Capability.CAN, Capability.CRUD_DELETE, Capability.NB, nb), ctx));
		assertEquals(RuleAdapter.RULE_NOT_FOUND.formatted("none"), refused("v/ops/rule/delete", Maps.of(Fields.NAME, "none"), ctx));
	}

	@Test void anAssetIsOneResourceHoweverItIsNamed(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext ctx = RequestContext.of(owner);
		AString id = RT.ensureString(RT.getIn(complete(run("v/ops/asset/store",
			Maps.of(Fields.METADATA, Maps.of(Fields.NAME, "kept")), ctx)), Fields.ID));
		String hash = id.toString().substring(id.toString().lastIndexOf('/') + 1);
		assertEquals(Strings.create(owner + "/a/" + hash), id);
		String[] names = {hash, "a/" + hash, id.toString()};
		for (String name : names) complete(run(READ, path(name), ctx));

		ACell made = rule(owner, "kept", hash, Abilities.ASSET_READ, gate(DENY));
		assertEquals(Strings.create("a/" + hash), RT.getIn(made, Capability.WITH), "a rule is kept under the asset's one name");
		String refusal = refusal(owner, "a/" + hash, Abilities.ASSET_READ);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		for (String name : names) {
			assertTrue(refused("v/ops/asset/get", Maps.of(Fields.REF, name), agent).contains(refusal), name);
			assertTrue(refused(READ, path(name), agent).contains(refusal), name);
		}
	}

	@Test void noOtherAbilityLiftsARuleOnReadingAnAsset(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext ctx = RequestContext.of(owner);
		AString id = RT.ensureString(RT.getIn(complete(run("v/ops/asset/store",
			Maps.of(Fields.METADATA, Maps.of(Fields.NAME, "kept")), ctx)), Fields.ID));
		String asset = id.toString().substring(owner.toString().length() + 1);
		RequestContext reader = viaToken(owner, "reader", Vectors.of(
			Capability.create(Strings.create(""), Abilities.INVOKE),
			Capability.create(Strings.create("a/"), Capability.CRUD_READ)));
		complete(run(READ, path(asset), reader));

		rule(owner, "kept", asset, Abilities.ASSET_READ, gate(DENY));
		String refusal = refusal(owner, asset, Abilities.ASSET_READ);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		assertTrue(refused(READ, path(asset), agent).contains(refusal), "crud/read stands in for a missing grant, never past a rule");
		assertTrue(refused(READ, path(asset), reader).contains(refusal), "a read that crud/read admits is a read of the asset all the same");
	}

	@Test void aRuleOnJobsBindsWhatAnAccessTokenAskedAnAgent(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "worker",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)), inPerson));
		RequestContext asker = viaToken(owner, "asker", Vectors.of("v/ops/agent/request"), Vectors.of(
			Capability.create(Strings.create("v/"), Abilities.INVOKE),
			Capability.create(Strings.create("g/"), Abilities.AGENT_REQUEST)));
		Job ask = run("v/ops/agent/request", Maps.of(Fields.AGENT_ID, "worker", Fields.INPUT, Maps.of("task", "wait")), asker);
		try {
			TestEngine.awaitJob(ask, j -> j.getData().containsKey(Fields.ADDRESS), 10000, () -> "the agent never took it");
			assertNotNull(engine.jobs().getJobData(ask.getID(), asker), "a token reads what it asked");

			rule(owner, "jobs-read", "j/", Abilities.JOB_READ, gate(DENY));
			rule(owner, "jobs-manage", "j/", Abilities.JOB_MANAGE, gate(DENY));
			RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
			assertThrows(AuthException.class, () -> engine.jobs().getJobData(ask.getID(), agent));
			assertThrows(AuthException.class, () -> engine.jobs().getJobData(ask.getID(), asker));
			assertThrows(AuthException.class, () -> engine.jobs().cancelJob(ask.getID(), asker));
			assertFalse(ask.isFinished(), () -> "a refused call changes nothing: " + ask.getData());

			complete(run("v/ops/rule/delete", Maps.of(Fields.NAME, "jobs-manage"), inPerson));
			engine.jobs().cancelJob(ask.getID(), asker);
			assertEquals(Status.CANCELLED, ask.getStatus());
		} finally {
			ask.cancel();
		}
	}

	@Test void whatAnAgentHoldsIsNamedBeneathItsPlaceInItsOwnersAccount(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		AString helper = Strings.create("helper");
		AString agent = Principals.agentDID(owner, helper);
		RequestContext self = RequestContext.ofAgent(owner, helper);
		AString notes = Strings.create("g/helper/n/today");
		AString keys = Strings.create(agent + "/x/crypto/keys");
		assertEquals(Strings.create(owner + "/g/helper/x/crypto/keys"), Engine.ruleResource(keys, owner));
		assertNull(engine.ruleDenial(self, notes, Capability.CRUD_WRITE, null));
		assertNull(engine.ruleDenial(self, keys, Capability.CRUD_WRITE, null));

		ACell made = rule(owner, "notes", agent + "/n", Capability.CRUD_WRITE, gate(DENY));
		assertEquals(Strings.create("g/helper/n"), RT.getIn(made, Capability.WITH), "a rule named by the agent's DID is kept by its place");
		assertTrue(engine.ruleDenial(self, notes, Capability.CRUD_WRITE, null).startsWith(refusal(owner, "g/helper/n", Capability.CRUD_WRITE)));
		assertNull(engine.ruleDenial(self, keys, Capability.CRUD_WRITE, null));

		rule(owner, "agents", "g/", Capability.CRUD_WRITE, gate(DENY));
		assertTrue(engine.ruleDenial(self, keys, Capability.CRUD_WRITE, null).startsWith(refusal(owner, "g/", Capability.CRUD_WRITE)),
			"a rule on an agent covers what it holds under its own DID");
	}

	@Test void aRuleBindsALoadThatNeedsANamedGrant(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		complete(run(WRITE, Maps.of(Fields.PATH, "w/private/arbitrary",
			Fields.VALUE, Maps.of(Fields.DESCRIPTION, "Unadvertised instructions")), RequestContext.of(owner)));
		AString skill = Strings.create("w/private/arbitrary");
		AString tool = Strings.create("o/mine");
		RequestContext granted = RequestContext.of(owner).withCaps(Vectors.of(
			(ACell) Capability.create(skill, Abilities.SKILL_LOAD),
			(ACell) Capability.create(skill, Capability.CRUD_READ),
			(ACell) Capability.create(skill, Abilities.ASSET_READ),
			(ACell) Capability.create(tool, Abilities.TOOL_LOAD)));
		Skills.SkillSources sources = Skills.SkillSources.ofSkillsets(Vectors.of(Strings.create("w/skills")));
		ACell load = Maps.of("ref", skill);
		assertDoesNotThrow(() -> Skills.load(engine, granted, sources, load, Maps.empty()));
		assertDoesNotThrow(() -> engine.requireExplicitAuthority(granted, tool, Abilities.TOOL_LOAD));

		rule(owner, "skill", "w/private/arbitrary", Abilities.SKILL_LOAD, gate(DENY));
		rule(owner, "tool", "o/mine", Abilities.TOOL_LOAD, gate(DENY));
		assertTrue(assertThrows(RuleRefusedException.class, () -> Skills.load(engine, granted, sources, load, Maps.empty()))
			.getMessage().startsWith(refusal(owner, "w/private/arbitrary", Abilities.SKILL_LOAD)));
		assertTrue(assertThrows(RuleRefusedException.class, () -> engine.requireExplicitAuthority(granted, tool, Abilities.TOOL_LOAD))
			.getMessage().startsWith(refusal(owner, "o/mine", Abilities.TOOL_LOAD)));
	}

	@Test void aRuleBindsARequestAnAccessTokenCarriedIntoACallable(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		write(owner, "w/keep");
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		complete(run("v/ops/callable/create", Maps.of(Fields.NAME, "remover", Fields.OPERATION, DELETE,
			Fields.CAPS, "unrestricted", Fields.GATE, "v/ops/callable/gates/anyone"), inPerson));
		ACell call = Maps.of(Fields.CALLABLE, owner + "/x/callable/remover", Fields.INPUT, path("w/keep"));
		RequestContext token = viaToken(owner, "full", Vectors.of("v/ops/callable/call"), Strings.create("unrestricted"));
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		String refusal = refusal(owner, "w/keep", Capability.CRUD_DELETE);

		for (RequestContext ctx : new RequestContext[] {token, agent, inPerson}) {
			assertTrue(refused("v/ops/callable/call", call, ctx).contains(refusal),
				"a callable's call is carried by the callable, whoever makes it");
		}
		assertNotNull(RT.getIn(complete(run(READ, path("w/keep"), inPerson)), Fields.VALUE));
		complete(run(DELETE, path("w/keep"), inPerson));
	}

	@Test void aRuleOnAnAssetBindsTheListingOfAssets(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		RequestContext agent = RequestContext.ofAgent(owner, Strings.create("helper"));
		AString id = RT.ensureString(RT.getIn(complete(run("v/ops/asset/store",
			Maps.of(Fields.METADATA, Maps.of(Fields.NAME, "kept")), inPerson)), Fields.ID));
		String asset = id.toString().substring(owner.toString().length() + 1);
		complete(run("v/ops/asset/list", Maps.empty(), agent));

		for (AString can : new AString[] {Abilities.ASSET_READ, Capability.CRUD_READ}) {
			rule(owner, "kept", asset, can, gate(DENY));
			assertTrue(refused("v/ops/asset/list", Maps.empty(), agent).startsWith(refusal(owner, asset, can)), can.toString());
			complete(run("v/ops/asset/list", Maps.empty(), inPerson));
			complete(run("v/ops/rule/delete", Maps.of(Fields.NAME, "kept"), inPerson));
		}
	}

	@Test void aRuleBindsScheduledWorkWhenItFires(TestInfo info) {
		AString owner = TestEngine.uniqueDID(info);
		RequestContext inPerson = RequestContext.of(owner);
		write(owner, "w/keep");
		rule(owner, "keep", "w/keep", Capability.CRUD_DELETE, gate(DENY));
		RequestContext token = viaToken(owner, "full", Vectors.of("v/ops/scheduler/schedule"), Strings.create("unrestricted"));
		complete(run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper", Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Vectors.of(Capability.create(Strings.create(""), Capability.TOP)))), inPerson));
		RequestContext agent = engine.context(owner, Principals.agentDID(owner, Strings.create("helper")));
		ACell later = Maps.of(Fields.OPERATION, DELETE, Fields.INPUT, path("w/keep"), "after", CVMLong.create(3_600_000));

		for (RequestContext ctx : new RequestContext[] {token, agent, inPerson}) {
			ACell handle = RT.getIn(complete(run("v/ops/scheduler/schedule", later, ctx)), "handle");
			assertNotNull(handle);
			String why = refused("v/ops/scheduler/trigger", Maps.of("handle", handle), inPerson);
			assertTrue(why.contains(refusal(owner, "w/keep", Capability.CRUD_DELETE)), why);
			assertNotNull(RT.getIn(complete(run(READ, path("w/keep"), inPerson)), Fields.VALUE),
				"work a schedule carries is bound when it fires, whoever scheduled it");
		}
	}
}
