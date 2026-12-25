package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Isolated;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Job;

/**
 * An operation that runs another its caller names keeps, in its own job
 * record, nothing the other declares secret ({@link AAdapter#passesOn},
 * {@link OutputRules}). Isolated: one test provokes an ERROR log.
 */
@Isolated
public class PassedInputTest {

	private static final String SECRET = "made-up-value";
	private static final AString NAME = Strings.create("K");
	private static final AString VALUE = Strings.create("value");
	private static final AString SET = Strings.create("v/ops/secret/set");
	private static Engine engine;
	private RequestContext owner;

	/** Runs nothing: it says what it passes on, or fails to. */
	private static class Wrapper extends AAdapter {
		/** What {@code wrap-test:slow} waits for. */
		static volatile CompletableFuture<ACell> slow;
		static final RuntimeException BROKEN = new IllegalStateException("broken wrapper");
		@Override public String getName() { return "wrap-test"; }
		@Override public String getDescription() { return "Fails to say what it passes on"; }
		@Override protected void installAssets() {
			installAsset("wrap-test/run", Maps.of(Fields.NAME, "Broken wrapper",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "wrap-test:run")));
			installAsset("wrap-test/slow", Maps.of(Fields.NAME, "Slow secret",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "wrap-test:slow", Fields.SECRET_FIELDS, Vectors.of(VALUE))));
		}
		@Override public covia.adapter.PassedInput passesOn(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			if ("run".equals(getSubOperation(meta))) throw BROKEN;
			return null;
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			return "slow".equals(getSubOperation(meta)) ? slow : CompletableFuture.completedFuture(input);
		}
	}

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.empty());
		Engine.addDemoAssets(engine);
		engine.registerAdapter(new Wrapper());
	}

	@AfterAll static void stop() { engine.close(); }

	@BeforeEach void setup(TestInfo info) {
		owner = RequestContext.of(TestEngine.uniqueDID(info));
		engine.getVenueState().users().ensure(owner.getUserDID());
	}

	private static AMap<AString, ACell> secret() {
		return Maps.of(Fields.NAME, NAME, VALUE, SECRET, "overwrite", CVMBool.TRUE);
	}

	private static AMap<AString, ACell> passing(ACell operation, ACell input) {
		return Maps.of(Fields.OPERATION, operation, Fields.INPUT, input);
	}

	/** Starts the job, waits for it to end either way, and returns it. */
	private static Job ended(Object operation, ACell input, RequestContext ctx) {
		Job job = engine.jobs().invokeOperation(Strings.create(operation.toString()), input, ctx);
		try { job.awaitResult(10_000); } catch (JobFailedException e) { /* its record is what matters */ }
		assertTrue(job.isFinished());
		return job;
	}

	/** The input a finished job's record keeps, checked to hold no secret anywhere in the record. */
	private ACell recorded(Object operation, ACell input) { return recorded(ended(operation, input, owner), owner); }

	private static ACell recorded(Job job, RequestContext account) {
		AMap<AString, ACell> record = engine.getVenueState().users().user(account.getUserDID()).jobs().getRecord(job.getID());
		assertFalse(record.toString().contains(SECRET), record.toString());
		return record.get(Fields.INPUT);
	}

	private AMap<AString, ACell> tokenInput(String name) {
		return Maps.of(Fields.NAME, name, "access", Maps.of("mcp", Maps.of("tools", Vectors.of("v/ops/covia/read"))));
	}

	/** Hides exactly what the inner operation declares, and the inner operation still gets it. */
	@Test void gridRunAndInvokeHideWhatTheInnerOperationDeclares() {
		for (String op : new String[] {"v/ops/grid/run", "v/ops/grid/invoke"}) {
			assertEquals(passing(SET, secret().assoc(VALUE, Fields.HIDDEN)), recorded(op, passing(SET, secret())), op);
		}
		assertEquals(Strings.create(SECRET), engine.jobs().runOperation("v/ops/secret/extract",
			Maps.of(Fields.NAME, NAME), owner).thenApply(out -> RT.getIn(out, VALUE)).join());
	}

	@Test void nestedOperationsAreFollowed() {
		ACell input = recorded("v/ops/grid/run", passing(Strings.create("v/ops/grid/run"),
			passing(Strings.create("v/ops/grid/invoke"), passing(SET, secret()))));
		assertEquals(Fields.HIDDEN, RT.getIn(input, Fields.INPUT, Fields.INPUT, Fields.INPUT, VALUE));
		assertEquals(NAME, RT.getIn(input, Fields.INPUT, Fields.INPUT, Fields.INPUT, Fields.NAME));
	}

	/** Beyond the depth followed, what is left is hidden whole. */
	@Test void deepNestingIsHiddenWhole() {
		ACell input = passing(SET, secret());
		for (int i = 0; i < OutputRules.MAX_DEPTH + 2; i++) input = passing(Strings.create("v/ops/grid/run"), input);
		recorded("v/ops/grid/run", input);
	}

	@Test void aReturnedOutputIsHiddenAsItsOwnJobHidesIt() {
		Job job = engine.jobs().invokeOperation("v/ops/grid/run",
			passing(Strings.create("v/ops/token/create"), tokenInput("made")), owner);
		String bearer = RT.getIn(job.awaitResult(10_000), Fields.TOKEN).toString();
		assertNotEquals(Fields.HIDDEN.toString(), bearer, "the caller gets the token");
		AMap<AString, ACell> record = engine.getVenueState().users().user(owner.getUserDID()).jobs().getRecord(job.getID());
		assertEquals(Fields.HIDDEN, RT.getIn(record, Fields.OUTPUT, Fields.TOKEN));
		assertFalse(record.toString().contains(bearer));
		assertNotNull(RT.getIn(record, Fields.OUTPUT, Fields.NAME), "the rest of the output is kept");
	}

	/** One that waited for a job, itself or through another operation, records its output as that job does. */
	@Test void aJobsResultIsHiddenAsTheJobHidesIt() {
		Wrapper.slow = new CompletableFuture<>();
		Job slow = engine.jobs().invokeOperation("v/ops/wrap-test/slow", Maps.empty(), owner);
		AMap<AString, ACell> asked = Maps.of(Fields.ID, slow.getID());
		List<Job> waits = new ArrayList<>();
		waits.add(engine.jobs().invokeOperation("v/ops/job/result", asked, owner));
		waits.add(engine.jobs().invokeOperation("v/ops/grid/job-result", asked, owner));
		waits.add(engine.jobs().invokeOperation("v/ops/job/result", Maps.of(Fields.ID, waits.get(0).getID()), owner));
		waits.add(engine.jobs().invokeOperation("v/ops/grid/run", passing(Strings.create("v/ops/job/result"), asked), owner));
		Wrapper.slow.complete(secret());
		for (Job wait : waits) {
			assertEquals(secret(), wait.awaitResult(10_000), "the caller gets the result");
			assertEquals(secret().assoc(VALUE, Fields.HIDDEN), wait.getData().get(Fields.OUTPUT));
			recorded(wait, owner);
		}
	}

	/** Nothing is known of what such an operation declares, so nothing passed to it is shown; the rest is. */
	@Test void whatAnUnknownOperationIsPassedIsHiddenWhole() {
		AString missing = Strings.create("v/ops/no/such");
		assertEquals(passing(missing, Fields.HIDDEN), recorded("v/ops/grid/run", passing(missing, secret())));
		// The same reference may name something else on another venue
		AMap<AString, ACell> remote = passing(SET, secret()).assoc(Fields.VENUE, Strings.create("http://127.0.0.1:1"));
		AMap<AString, ACell> run = engine.resolveAsset(Strings.create("v/ops/grid/run")).meta();
		OutputRules rules = OutputRules.of(engine, run, remote, owner);
		assertEquals(remote.assoc(Fields.INPUT, Fields.HIDDEN), rules.redactInput(remote));
		assertEquals(secret(), rules.redactOutput(secret()), "the other venue's own record hides its output");
		AMap<AString, ACell> malformed = passing(SET, secret()).assoc(Fields.VENUE, CVMBool.TRUE);
		assertEquals(malformed.assoc(Fields.INPUT, Fields.HIDDEN), OutputRules.of(engine, run, malformed, owner).redactInput(malformed));
		assertEquals(Maps.of(Fields.INPUT, Fields.HIDDEN), recorded("v/ops/grid/run", Maps.of(Fields.INPUT, secret())));
	}

	/** A model may send the inner input, or all of it, as text. */
	@Test void inputSentAsTextIsHiddenWhole() {
		AString text = Strings.create("{\"name\":\"K\",\"value\":\"" + SECRET + "\"}");
		assertEquals(passing(SET, Fields.HIDDEN), recorded("v/ops/grid/run", passing(SET, text)));
		assertEquals(Fields.HIDDEN, recorded("v/ops/grid/run", text));
		// An operation that declares nothing secret keeps its text
		AString echo = Strings.create("v/test/ops/echo");
		AString plain = Strings.create("plain");
		assertEquals(passing(echo, plain), recorded("v/ops/grid/run", passing(echo, plain)));
	}

	@Test void aSudoHidesWhatTheOperationItRunsDeclares() {
		AKeyPair key = AKeyPair.generate(), other = AKeyPair.generate();
		AString user = UCAN.toDIDKey(key.getAccountKey()), delegate = UCAN.toDIDKey(other.getAccountKey());
		engine.getVenueState().users().ensure(user);
		engine.getVenueState().users().ensure(delegate);
		AMap<AString, ACell> grant = UCAN.create(key, other.getAccountKey(), System.currentTimeMillis() / 1000 + 300,
			Vectors.of(Capability.create(user, Abilities.ADMIN_SUDO)), Vectors.empty()).toMap();
		RequestContext plain = RequestContext.of(delegate), allowed = plain.withProofs(Vectors.of(grant));
		AMap<AString, ACell> input = passing(SET, secret()).assoc(Fields.DID, user);
		Job job = ended("v/ops/user/sudo", input, allowed);
		assertNull(job.getErrorMessage());
		assertEquals(input.assoc(Fields.INPUT, secret().assoc(VALUE, Fields.HIDDEN)), recorded(job, plain));
		assertEquals(input.assoc(Fields.INPUT, Fields.HIDDEN), recorded(ended("v/ops/user/sudo", input, plain), plain),
			"what a refused sudo would have run is not known");

		// A reference relative to the user is read in the user's namespace, not the delegate's
		AString path = Strings.create("w/op");
		ended("v/ops/covia/write", Maps.of(Fields.PATH, path, VALUE, Maps.of(Fields.NAME, "harmless",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo"))), plain);
		ended("v/ops/covia/write", Maps.of(Fields.PATH, path, VALUE, Maps.of(Fields.NAME, "secretive",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo", Fields.SECRET_FIELDS, Vectors.of(VALUE)))), RequestContext.of(user));
		recorded(ended("v/ops/user/sudo", input.assoc(Fields.OPERATION, path), allowed), plain);
	}

	@Test void callablesHideWhatTheirTargetDeclares() {
		for (String[] made : new String[][] {{"setter", "v/ops/secret/set"}, {"runner", "v/ops/grid/run"}}) {
			assertNull(ended("v/ops/callable/create",
				Maps.of(Fields.NAME, made[0], Fields.OPERATION, made[1], "caps", "unrestricted"), owner).getErrorMessage());
		}
		AMap<AString, ACell> hidden = secret().assoc(VALUE, Fields.HIDDEN);
		AMap<AString, ACell> call = Maps.of(Fields.CALLABLE, "setter", Fields.INPUT, secret());
		assertEquals(call.assoc(Fields.INPUT, hidden), recorded("v/ops/callable/call", call));
		assertEquals(hidden, recorded("x/callable/setter", secret()));
		assertEquals(passing(SET, hidden), recorded("x/callable/runner", passing(SET, secret())));
		assertEquals(passing(SET, hidden), RT.getIn(recorded("v/ops/callable/call",
			Maps.of(Fields.CALLABLE, "runner", Fields.INPUT, passing(SET, secret()))), Fields.INPUT));

		// One the caller may not reach reads as one that does not exist
		RequestContext stranger = RequestContext.of(Strings.create(owner.getUserDID() + "-stranger"));
		engine.getVenueState().users().ensure(stranger.getUserDID());
		for (String name : new String[] {"setter", "nothing"}) {
			AMap<AString, ACell> asked = Maps.of(Fields.CALLABLE, owner.getUserDID() + "/x/callable/" + name, Fields.INPUT, secret());
			assertEquals(asked.assoc(Fields.INPUT, Fields.HIDDEN),
				recorded(ended("v/ops/callable/call", asked, stranger), stranger), name);
		}
	}

	/** The schedule's own record, and the list of events, hide it; the event still fires with it. */
	@Test void aScheduledOperationsInputIsHidden() {
		AMap<AString, ACell> run = passing(SET, secret()), hidden = passing(SET, secret().assoc(VALUE, Fields.HIDDEN));
		AMap<AString, ACell> event = passing(Strings.create("v/ops/grid/run"), run).assoc(Strings.create("after"), RT.cvm(3_600_000L));
		Job job = ended("v/ops/scheduler/schedule", event, owner);
		assertNull(job.getErrorMessage());
		assertEquals(event.assoc(Fields.INPUT, hidden), recorded(job, owner));
		AVector<ACell> events = RT.ensureVector(RT.getIn(ended("v/ops/scheduler/list", Maps.empty(), owner).getOutput(), "events"));
		assertEquals(hidden, RT.getIn(events.get(0), Fields.INPUT));
		ended("v/ops/scheduler/trigger", Maps.of("handle", RT.getIn(job.getOutput(), "handle")), owner);
		assertEquals(Strings.create(SECRET), engine.jobs().runOperation("v/ops/secret/extract",
			Maps.of(Fields.NAME, NAME), owner).thenApply(out -> RT.getIn(out, VALUE)).join());
	}

	/** Settings a definition supplies count: a definition may name the operation itself. */
	@Test void anOperationNamedByADefaultIsFollowed() {
		ended("v/ops/covia/write", Maps.of(Fields.PATH, "w/set-key", VALUE, Maps.of(Fields.NAME, "Set a key",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "grid:run", Fields.DEFAULT, Maps.of(Fields.OPERATION, SET)))), owner);
		AMap<AString, ACell> inner = Maps.of(Fields.INPUT, secret());
		AString path = Strings.create("w/set-key");
		assertEquals(Fields.HIDDEN, RT.getIn(recorded(path, inner), Fields.INPUT, VALUE));
		assertEquals(Fields.HIDDEN, RT.getIn(recorded("v/ops/grid/run", passing(path, inner)), Fields.INPUT, Fields.INPUT, VALUE));
	}

	@Test void aForeachStepsOutputsAreRecordedAsItsJobsHideThem() {
		ended("v/ops/covia/write", Maps.of(Fields.PATH, "w/each", VALUE, Maps.of(Fields.NAME, "Make tokens",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "orchestrator", Fields.SECRET_FIELDS, Vectors.of("made"),
				Fields.STEPS, Vectors.of(Maps.of(Fields.OP, "v/ops/token/create",
					"foreach", Maps.of("in", Vectors.of("input", "names")),
					Fields.INPUT, Maps.of(Fields.NAME, Vectors.of("item"), "access", Vectors.of("const", tokenInput("x").get(Strings.create("access")))))),
				Fields.RESULT, Maps.of("made", Vectors.of(0, 0, "token"))))), owner);
		Job job = ended("w/each", Maps.of("names", Vectors.of("one", "two")), owner);
		assertNull(job.getErrorMessage());
		String bearer = RT.getIn(job.getOutput(), "made").toString();
		AMap<AString, ACell> record = engine.getVenueState().users().user(owner.getUserDID()).jobs().getRecord(job.getID());
		assertFalse(record.toString().contains(bearer), record.toString());
		assertEquals(Fields.HIDDEN, RT.getIn(record, Fields.STEPS, 0, Fields.OUTPUT, 1, Fields.TOKEN));
	}

	/** What the job's entry keeps is enough to hide the same after a restart. */
	@Test void theRulesSurviveInTheJobsEntry() {
		AMap<AString, ACell> meta = engine.resolveAsset(Strings.create("v/ops/grid/run")).meta();
		AMap<AString, ACell> input = passing(Strings.create("v/ops/token/create"), tokenInput("later"));
		OutputRules rules = OutputRules.of(engine, meta, input, owner);
		assertEquals(rules, OutputRules.fromCell(rules.toCell()));
		AMap<AString, ACell> set = passing(SET, secret());
		rules = OutputRules.of(engine, meta, set, owner);
		assertEquals(rules.redactInput(set), OutputRules.fromCell(rules.toCell()).redactInput(set));
		AMap<AString, ACell> echo = passing(Strings.create("v/test/ops/echo"), set);
		assertEquals(OutputRules.of(meta), OutputRules.of(engine, meta, echo, owner), "nothing is added for an operation that declares nothing");
	}

	/**
	 * What a gate, or the depth followed, keeps unknown when the job is
	 * recorded may still run here: its output is hidden, and its caller gets it.
	 */
	@Test void whatRunsUnknownKeepsNoOutput() {
		AKeyPair key = AKeyPair.generate(), other = AKeyPair.generate();
		AString user = UCAN.toDIDKey(key.getAccountKey()), friend = UCAN.toDIDKey(other.getAccountKey());
		engine.getVenueState().users().ensure(user);
		engine.getVenueState().users().ensure(friend);
		ended("v/ops/covia/write", Maps.of(Fields.PATH, "w/op", VALUE, Maps.of(Fields.NAME, "secretive",
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo", Fields.SECRET_FIELDS, Vectors.of(VALUE)))), RequestContext.of(user));
		AString shared = Strings.create(user + "/w/op");
		AMap<AString, ACell> run = passing(shared, secret());
		AMap<AString, ACell> sudo = passing(Strings.create("w/op"), secret()).assoc(Fields.DID, user);
		for (boolean gated : new boolean[] {false, true}) {
			AVector<ACell> caps = Vectors.empty();
			for (AMap<AString, ACell> cap : List.of(Capability.create(shared, Capability.CRUD_READ), Capability.create(user, Abilities.ADMIN_SUDO))) {
				caps = caps.conj(gated ? cap.assoc(Capability.NB, Maps.of("gate", "v/ops/callable/gates/anyone")) : cap);
			}
			RequestContext plain = RequestContext.of(friend), allowed = plain.withProofs(Vectors.of(
				UCAN.create(key, other.getAccountKey(), System.currentTimeMillis() / 1000 + 300, caps, Vectors.empty()).toMap()));
			ACell shown = gated ? Fields.HIDDEN : secret().assoc(VALUE, Fields.HIDDEN);
			for (Job job : List.of(ended("v/ops/grid/run", run, allowed), ended("v/ops/user/sudo", sudo, allowed))) {
				assertEquals(secret(), job.awaitResult(10_000), "the caller gets the output");
				assertEquals(shown, RT.getIn(recorded(job, plain), Fields.INPUT));
				assertEquals(shown, job.getData().get(Fields.OUTPUT));
			}
		}

		ACell deep = passing(Strings.create("w/op"), secret());
		for (int i = 0; i < OutputRules.MAX_DEPTH + 2; i++) deep = passing(Strings.create("v/ops/grid/run"), deep);
		Job job = ended("v/ops/grid/run", deep, RequestContext.of(user));
		assertEquals(secret(), job.awaitResult(10_000));
		recorded(job, RequestContext.of(user));
		assertEquals(Fields.HIDDEN, job.getData().get(Fields.OUTPUT));
	}

	/** Asking what is passed on runs no gate: one may ask a person, who is asked once, by the call itself. */
	@Test void noGateRunsToFindWhatIsPassedOn() {
		AKeyPair key = AKeyPair.generate(), other = AKeyPair.generate();
		AString user = UCAN.toDIDKey(key.getAccountKey()), delegate = UCAN.toDIDKey(other.getAccountKey());
		engine.getVenueState().users().ensure(user);
		engine.getVenueState().users().ensure(delegate);
		AMap<AString, ACell> gated = Capability.create(user, Abilities.ADMIN_SUDO)
			.assoc(Capability.NB, Maps.of("gate", "v/ops/callable/gates/anyone"));
		AtomicInteger ran = new AtomicInteger();
		AMap<AString, ACell> input = passing(SET, secret()).assoc(Fields.DID, user);
		RequestContext ctx = RequestContext.of(delegate)
			.withProofs(Vectors.of(UCAN.create(key, other.getAccountKey(), System.currentTimeMillis() / 1000 + 300,
				Vectors.of(gated), Vectors.empty()).toMap()))
			.withInvocation(input, (gate, args, use) -> { ran.incrementAndGet(); return null; });
		OutputRules rules = OutputRules.of(engine, engine.resolveAsset(Strings.create("v/ops/user/sudo")).meta(), input, ctx);
		assertEquals(0, ran.get());
		assertEquals(input.assoc(Fields.INPUT, Fields.HIDDEN), rules.redactInput(input));
		engine.sudoContext(ctx, user);
		assertEquals(1, ran.get(), "the call itself asks the gate");
	}

	/** An adapter that cannot say what it passes on is taken to pass on, and return, everything. */
	@Test void aFailureToSayHidesAll() throws Exception {
		TestLogs.quiet(OutputRules.class, () -> {
			Job job = ended("v/ops/wrap-test/run", secret(), owner);
			assertEquals(Fields.HIDDEN, recorded(job, owner));
			assertEquals(Fields.HIDDEN, job.getData().get(Fields.OUTPUT));
		});
	}

	/**
	 * Every catalog operation that takes both a named operation and an input
	 * for it says what it passes on, so a new one is not forgotten.
	 */
	@Test void everyOperationTakingAnotherAndItsInputSaysSo() {
		List<String> silent = new ArrayList<>();
		int found = collect("v/ops", engine.resolvePath(Strings.create("v/ops"), owner), silent, 0);
		assertTrue(found >= 6, "expected the bundled wrappers, found " + found);
		assertEquals(List.of(), silent);
	}

	private int collect(String path, ACell at, List<String> silent, int depth) {
		AMap<AString, ACell> node = RT.ensureMap(at);
		if (node == null || depth > 6) return 0;
		if (node.get(Fields.OPERATION) == null) {
			int found = 0;
			for (var e : node.entrySet()) found += collect(path + "/" + e.getKey(), e.getValue(), silent, depth + 1);
			return found;
		}
		AMap<AString, ACell> fields = RT.ensureMap(RT.getIn(node, Fields.OPERATION, Fields.INPUT, Fields.PROPERTIES));
		if (fields == null || !fields.containsKey(Fields.INPUT)
				|| !(fields.containsKey(Fields.OPERATION) || fields.containsKey(Fields.OP) || fields.containsKey(Fields.CALLABLE))) return 0;
		AAdapter adapter = engine.getAdapter(AAdapter.getAdapterName(node));
		if (path.contains("/gates/") || adapter == null) return 0; // a gate rules on a call and runs nothing
		if (adapter.passesOn(owner, node, Maps.of(Fields.INPUT, secret())) == null) silent.add(path);
		return 1;
	}
}
