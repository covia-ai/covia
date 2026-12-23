package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.callable.CallableAdapter;
import covia.api.Fields;
import covia.grid.Attribution;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.Caps;

/**
 * What is done through a callable says so, and who called it (CALLABLES.md,
 * "Who called"): it acts as the callable's issuer, so without that an agent's
 * call into its owner's callable would read as its owner.
 */
class CalledThroughTest {

	private static final Engine engine = TestEngine.ENGINE;
	private static final String CALL = "v/ops/callable/call";
	private static final String WHOAMI = "v/ops/auth/whoami";

	private static ACell run(String op, ACell input, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(op, input, ctx);
		TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> op + " never finished: " + job.getData());
		assertEquals(Status.COMPLETE, job.getStatus(), job::getErrorMessage);
		return job.getOutput();
	}

	/** An unrestricted callable of {@code owner}'s for {@code operation}, which anyone may call; its path. */
	private static String callable(AString owner, String name, String operation) {
		run("v/ops/callable/create", Maps.of(Fields.NAME, name, Fields.OPERATION, operation,
			Fields.CAPS, Caps.UNRESTRICTED, Fields.GATE, "v/ops/callable/gates/anyone"), RequestContext.of(owner));
		return owner + "/x/callable/" + name;
	}

	private static ACell call(String callable, ACell input) {
		return Maps.of(Fields.CALLABLE, callable, Fields.INPUT, input);
	}

	private static ACell called(String callable, AString caller) {
		return Maps.of(Fields.CALLABLE, callable, Fields.CALLER, caller);
	}

	/** A step of {@code owner}'s new agent "helper", which the owner in person drives. */
	private static RequestContext helperStep(AString owner) {
		run("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper",
			Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/echo", Fields.CAPS, Caps.UNRESTRICTED)), RequestContext.of(owner));
		return engine.stepContext(RequestContext.of(owner), Strings.create("helper"));
	}

	private static AString helper(AString owner) {
		return Principals.agentDID(owner, Strings.create("helper"));
	}

	/** An operation of {@code owner}'s whose every run is recorded, even within another job. */
	private static String recorded(AString owner) {
		run("v/ops/covia/write", Maps.of(Fields.PATH, "o/recorded", Fields.VALUE, Maps.of(Fields.NAME, "Recorded",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo", Strings.create("internal"), false))), RequestContext.of(owner));
		return "o/recorded";
	}

	/** The records of the jobs in {@code owner}'s account that ran {@code op}. */
	private static AVector<ACell> jobs(AString owner, String op) {
		AVector<ACell> found = Vectors.empty();
		var ids = engine.jobs().getJobs(RequestContext.of(owner));
		for (long i = 0; i < ids.count(); i++) {
			AMap<AString, ACell> record = engine.jobs().getJobData(ids.entryAt(i).getKey(), RequestContext.of(owner));
			if (Strings.create(op).equals(record.get(Fields.OP))) found = found.conj(record);
		}
		return found;
	}

	@Test void aJobAnAgentMakesThroughItsOwnersCallableNamesTheAgent(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		String op = recorded(alice);
		String note = callable(alice, "note", op);
		RequestContext step = helperStep(alice);

		run(CALL, call(note, Maps.of("n", 1)), step);
		run(op, Maps.of("n", 2), RequestContext.of(alice));

		AVector<ACell> jobs = jobs(alice, op);
		assertEquals(2, jobs.count());
		for (ACell job : jobs) {
			AMap<AString, ACell> record = RT.ensureMap(job);
			assertEquals(alice, Attribution.caller(record, alice), "either acts with the owner's authority");
			boolean own = CVMLong.create(2).equals(RT.getIn(record, Fields.INPUT, "n"));
			assertEquals(own ? null : Vectors.of(called(note, helper(alice))), record.get(Fields.CALLED_THROUGH));
		}
	}

	@Test void eachCallOnTheWayIsNamedWithWhoMadeIt(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		AString bob = TestEngine.uniqueDID(info.getDisplayName() + "-bob");
		String who = callable(alice, "who", WHOAMI);
		String relay = callable(alice, "relay", CALL);

		ACell told = run(CALL, call(relay, call(who, Maps.empty())), helperStep(alice));
		assertEquals(alice, RT.getIn(told, Fields.CALLER));
		assertEquals(Vectors.of(called(relay, helper(alice)), called(who, alice)), RT.getIn(told, Fields.CALLED_THROUGH),
			"the second call is the owner's frame's, and the first is still the agent's");

		assertEquals(Vectors.of(called(who, bob)),
			RT.getIn(run(CALL, call(who, Maps.empty()), RequestContext.of(bob)), Fields.CALLED_THROUGH));
		assertNull(RT.getIn(run(WHOAMI, Maps.empty(), RequestContext.of(alice)), Fields.CALLED_THROUGH));
		assertNull(RT.getIn(run(WHOAMI, Maps.empty(), helperStep(bob)), Fields.CALLED_THROUGH),
			"an agent acting as itself came through no callable");
	}

	@Test void aNotificationSentThroughACallableNamesWhoCalled(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		RequestContext own = RequestContext.of(alice);
		String send = callable(alice, "send", "v/ops/notify/send");
		ACell message = Maps.of(Fields.TYPE, "note", Fields.NAME, "Paid");

		ACell id = RT.getIn(run(CALL, call(send, message), helperStep(alice)), Fields.ID);
		ACell got = run("v/ops/notify/get", Maps.of(Fields.ID, id), own);
		assertEquals(alice, RT.getIn(got, Fields.SOURCE, Fields.PRINCIPAL), "it is sent as the owner");
		assertEquals(Vectors.of(called(send, helper(alice))), RT.getIn(got, Fields.CALLED_THROUGH));

		ACell direct = RT.getIn(run("v/ops/notify/send", message, own), Fields.ID);
		assertNull(RT.getIn(run("v/ops/notify/get", Maps.of(Fields.ID, direct), own), Fields.CALLED_THROUGH));
		Job forged = engine.jobs().invokeOperation("v/ops/notify/send", RT.assocIn(message,
			Vectors.of(called(send, alice)), Fields.CALLED_THROUGH), own);
		TestEngine.awaitJob(forged, Job::isFinished, 10_000, () -> "notify never finished");
		assertEquals(Status.FAILED, forged.getStatus(), "no sender says that itself");
	}

	@Test void workOnARouteOfItsOwnNamesTheCallItsFrameKeeps(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		String who = callable(alice, "who", WHOAMI);
		AMap<AString, ACell> reference = ((CallableAdapter) engine.getAdapter(CallableAdapter.NAME)).callables()
			.callable(alice, Strings.create("who")).reference();
		RequestContext call = engine.callContext(helperStep(alice), reference);

		RequestContext later = engine.contextOf(alice, Engine.stateOf(call)).via(Strings.create("scheduler"), Maps.empty());
		assertEquals(Vectors.of(called(who, helper(alice))), CallableAdapter.calledThrough(later));
	}

	@Test void aLongRouteStillNamesWhoCalledFirst(TestInfo info) {
		AString alice = TestEngine.uniqueDID(info);
		String who = callable(alice, "who", WHOAMI);
		String relay = callable(alice, "relay", CALL);
		ACell input = call(who, Maps.empty());
		for (int i = 0; i < 10; i++) input = call(relay, input);

		AVector<ACell> calls = RT.ensureVector(RT.getIn(run(CALL, input, helperStep(alice)), Fields.CALLED_THROUGH));
		assertTrue(calls.count() < 11, "the route folds its middle");
		assertEquals(helper(alice), RT.getIn(calls.get(0), Fields.CALLER));
		assertNotNull(RT.getIn(calls.get(0), RequestContext.ROUTE_ELIDED));
		assertEquals(called(who, alice), calls.get(calls.count() - 1));
	}
}
