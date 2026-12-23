package covia.adapter.rule;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.grid.hitl.Hitl;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.Cap;
import covia.lattice.Caps;
import covia.venue.Admission;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * Rules while the rule adapter is stopped, on a venue of the test's own:
 * stopping an adapter is a change to the whole venue.
 */
class StoppedRuleAdapterTest {

	private static final String DENY = "v/test/ops/denygate";
	private static final String UPDATE = "v/ops/agent/update";

	private static Engine engine;

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.of(Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0L)));
		Engine.addDemoAssets(engine);
	}

	@AfterAll static void close() {
		engine.close();
	}

	private static ACell complete(String operation, ACell input, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(operation, input, ctx);
		job.awaitResult(10_000);
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	/** The error of an operation that must fail. */
	private static String refused(String operation, ACell input, RequestContext ctx) {
		Job job;
		try {
			job = engine.jobs().invokeOperation(operation, input, ctx);
		} catch (CoviaException e) {
			return e.getMessage();
		}
		try {
			job.awaitResult(10_000);
		} catch (JobFailedException e) {
			// inspected below
		}
		assertEquals(Status.FAILED, job.getStatus(), () -> "expected a refusal, got " + job.getData());
		return job.getErrorMessage();
	}

	private static ACell agent(String id, ACell config) {
		return Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, config);
	}

	/**
	 * Stopping the rule adapter lifts nothing: the rules an account starts
	 * with and those it stored still bind, and one whose gate the stopped
	 * adapter would run refuses all but the owner acting directly.
	 */
	@Test void stoppingTheRuleAdapterLiftsNoGuard() {
		AString owner = TestEngine.uniqueDID("StoppedRuleAdapterTest-owner");
		engine.getVenueState().users().ensure(owner);
		RequestContext inPerson = RequestContext.of(owner);
		complete("v/ops/agent/create", agent("steward", Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Caps.UNRESTRICTED)), inPerson);
		complete("v/ops/agent/create", agent("closed", Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.ACCEPTS, Admission.OWNER)), inPerson);
		complete("v/ops/covia/write", Maps.of(Fields.PATH, "w/keep", Fields.VALUE, "v"), inPerson);
		complete("v/ops/rule/create", Maps.of(Fields.NAME, "keep", Capability.WITH, "w/keep",
			Capability.CAN, Capability.CRUD_DELETE, Capability.NB, Maps.of(Cap.GATE, DENY)), inPerson);
		RequestContext steward = engine.context(owner, Principals.agentDID(owner, Strings.create("steward")));
		ACell open = agent("closed", Maps.of(Fields.ACCEPTS, Admission.ANYONE));
		String onlyOwner = Admission.ONLY_OWNER_OPENS.formatted(owner);
		assertEquals(onlyOwner, refused(UPDATE, open, steward));

		ACell full = complete("v/ops/token/create", Maps.of(Fields.NAME, "full",
			"access", Maps.of("mcp", Maps.of("tools", Vectors.of("v/ops/hitl/respond"))), Fields.CAPS, Caps.UNRESTRICTED), inPerson);
		RequestContext ownToken = engine.requestContext(owner, engine.tokens().lookup(RT.getIn(full, Fields.TOKEN).toString()));
		Job asked = engine.jobs().invokeOperation("v/ops/hitl/request",
			Hitl.request("Go").ask(Hitl.approval("go", "Go ahead?").required()).build(), inPerson);
		ACell go = Hitl.answer(asked.getID().toHexString()).answer("go", true).build();

		assertTrue(engine.disableAdapter(RuleAdapter.NAME));
		assertTrue(engine.startingRules().containsKey(RuleAdapter.RULES_RULE), "a stopped adapter's starting rules stand");
		assertEquals(onlyOwner, refused(UPDATE, open, steward), "an agent of any caps still cannot open what accepts closed");
		assertNotNull(refused("v/ops/covia/delete", Maps.of(Fields.PATH, "w/keep"), steward), "a stored rule still binds");
		complete(UPDATE, open, inPerson);

		// Answering an approval request is a starting rule whose gate cannot run: only the owner acting directly answers
		assertNotNull(refused("v/ops/hitl/respond", go, steward));
		assertNotNull(refused("v/ops/hitl/respond", go, ownToken), "her own token is not her acting directly");
		assertEquals(Status.INPUT_REQUIRED, asked.getStatus(), "the request stays open");
		complete("v/ops/hitl/respond", go, inPerson);
		assertEquals(Status.COMPLETE, asked.getStatus(), asked::getErrorMessage);
	}
}
