package covia.adapter;

import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.DefaultCursor;
import covia.adapter.agent.ContextAssembler;
import covia.api.Fields;
import covia.lattice.Covia;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.RequestContext;
import covia.venue.AdapterState;
import covia.venue.api.A2ACodec;
import covia.venue.migration.MigrationStep;

public class TestAdapter extends AAdapter implements covia.adapter.token.TokenAccessPoint {

	public static final Logger log=LoggerFactory.getLogger(TestAdapter.class);

	/** Why a token's {@code access.test} entry is refused: it is not an object. */
	public static final String TOKEN_ENTRY_INVALID = "access.test must be an object";

	/**
	 * An access point for testing access tokens beside MCP: a token's
	 * {@code access.test} entry is any object, kept as it is. No route accepts
	 * tokens here, so it only shows how the token rules treat a second access point.
	 */
	@Override
	public AMap<AString, ACell> tokenEntry(RequestContext ctx, ACell requested) {
		AMap<AString, ACell> entry = RT.ensureMap(requested);
		if (entry == null) throw new covia.exception.InvalidInputException(TOKEN_ENTRY_INVALID);
		return entry;
	}

	/** Shared body used by the skill-adoption test fixture and its mock LLM. */
	public static final String SKILL_LLM_BODY = "Use covia_read on w/probe.";

	public static final String SCRATCH_ONLY = "Only x/test/scratch accepts writes";
	private static final AString K_EXECUTION = Strings.intern("execution");
	private static final AString K_CONTEXT = Strings.intern("context");
	private static final AString K_SAMPLES = Strings.intern("samples");
	private static final AString K_SCRATCH = Strings.intern("scratch");
	private static final AString K_USERS = Strings.intern("users");
	private static final AString K_USER = Strings.intern("user");
	private static final AString K_VENUE = Strings.intern("venue");
	private static final AString K_LATTICE = Strings.intern("lattice");
	private static final AMap<AString, ACell> LATTICE_INFO = Maps.of(
		"path", "x/test",
		"context", "Read-only caller, user, venue and execution scope; no credentials or proofs",
		"samples", "Read-only nested maps, vectors, Unicode text and stored nulls",
		"scratch", "Per-user persistent scratch; write, append, copy and delete are allowed here only");
	private static final AMap<AString, ACell> SAMPLES = Maps.of(
		"text", "Hello, lattice!\nUnicode: café 🌍",
		"numbers", Vectors.of(0L, 1L, 2L, 3L, 5L, 8L),
		"record", Maps.of("name", "sample", "enabled", true, "tags", Vectors.of("demo", "lattice")),
		"null", null, "emptyMap", Maps.empty(), "emptyVector", Vectors.empty());

	@Override public AMap<AString, ACell> info() {
		return Maps.of(K_LATTICE, LATTICE_INFO);
	}

	/** The versions the synthetic steps reached, in the order they ran. */
	public static final AString K_MIGRATIONS = Strings.intern("migrations");
	public static final String UNRECOGNISED_STATE = "Test adapter state is not in version %d's shape";

	/**
	 * Version 1 is version 0's shape, {@code users/<did>/scratch}, unchanged.
	 * Versions 2 and 3 are synthetic, so venues and the release-written
	 * fixtures from before version 3 run real steps in order at start-up.
	 * State first written at version 3 has no log.
	 */
	private static final List<MigrationStep> STATE_STEPS = List.of(
		state -> state,		// 0 → 1
		new LogStep(2),		// 1 → 2
		new LogStep(3));	// 2 → 3

	@Override public List<MigrationStep> stateSteps() {
		return STATE_STEPS;
	}

	/**
	 * A synthetic step to version {@code reached}: appends it to
	 * {@link #K_MIGRATIONS}, and refuses state whose log does not hold exactly
	 * the versions from 2 to the one before it.
	 */
	private record LogStep(long reached) implements MigrationStep {
		@Override public ACell apply(ACell state) {
			AVector<ACell> before = Vectors.empty();
			for (long v = 2; v < reached; v++) before = before.conj(CVMLong.create(v));
			AMap<AString, ACell> record = RT.ensureMap(state);
			ACell log = (record == null) ? null : record.get(K_MIGRATIONS);
			if (record == null || !before.equals(log == null ? Vectors.empty() : log)) {
				throw new IllegalStateException(UNRECOGNISED_STATE.formatted(reached - 1));
			}
			return record.assoc(K_MIGRATIONS, before.conj(CVMLong.create(reached)));
		}
	}

	/** A small connected view: diagnostics are computed, only scratch is persisted. */
	@Override public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
		RequestContext.ExecutionScope scope = ctx.getExecutionScope();
		AMap<AString, ACell> context = Maps.of(
			Fields.CALLER, ctx.getAuthorityDID(), K_USER, owner, K_VENUE, engine.getDIDString(),
			K_EXECUTION, Maps.of("owner", scope.ownerDID(), Fields.AGENT_ID, scope.agentId(),
				Fields.SESSION_ID, scope.sessionId(), Fields.JOB_ID, scope.jobId(), Fields.TASK_ID, scope.taskId()));
		// The diagnostics are computed, so the view has a value before any scratch is stored.
		AForkableCursor<ACell> scratch = DefaultCursor.create(
			Covia.<ACell>entry(Covia.entry(adapterState(owner).cursor(), K_USERS), owner), Maps.empty());
		return new ATransformCursor<ACell, ACell>(scratch) {
			@Override protected ACell view(ACell stored) {
				AMap<AString, ACell> result = Maps.of(K_CONTEXT, context, K_SAMPLES, SAMPLES);
				AMap<AString, ACell> record = RT.ensureMap(stored);
				return record != null && record.containsKey(K_SCRATCH)
					? result.assoc(K_SCRATCH, record.get(K_SCRATCH)) : result;
			}
			@Override protected ACell write(ACell current, ACell value) {
				AMap<AString, ACell> record = RT.ensureMap(value);
				return record != null && record.containsKey(K_SCRATCH)
					? Maps.of(K_SCRATCH, record.get(K_SCRATCH)) : null;
			}
		};
	}

	@Override public String latticeWriteDenial(AString owner, RequestContext ctx, convex.core.data.Path path) {
		// Replacing/deleting the view root could otherwise bypass read-only children.
		return !path.isEmpty() && K_SCRATCH.equals(path.get(0)) ? null : SCRATCH_ONLY;
	}

	@Override public void deleteUserState(AString did, AdapterState state) {
		state.delete(state.userPath(did, ""));
	}

    /**
     * Test-only sink: the {@code capturectx} op records the {@link RequestContext}
     * it was invoked under, keyed by the <b>user</b> DID whose namespace it ran in
     * ({@code ctx.getUserDID()}) — for an agent transition, its owner. Lets tests
     * assert deterministically which identity / namespace / proofs / caps a
     * transition actually ran with — including that two same-named agents owned
     * by different users run under their own identities (see #91). The
     * {@code capturectxread} op records the same way and is read-only, so a
     * context load may call it.
     */
    public static final java.util.concurrent.ConcurrentHashMap<AString, RequestContext> CAPTURED_CTX
        = new java.util.concurrent.ConcurrentHashMap<>();

    /** Test-only capture of the latest mock-LLM input per agent. This makes
     * context-assembly assertions deterministic without changing production
     * provider adapters. */
    public static final java.util.concurrent.ConcurrentHashMap<AString, ACell> CAPTURED_LLM_INPUT
        = new java.util.concurrent.ConcurrentHashMap<>();

	/** A deterministic blocking point for tests that need work to remain live
	 * without encoding correctness as a multi-second sleep. */
	public static final class TestGate implements AutoCloseable {
		private final String name;
		private final CountDownLatch entered = new CountDownLatch(1);
		private final CountDownLatch released = new CountDownLatch(1);

		private TestGate(String name) {
			this.name = name;
		}

		public boolean awaitEntered(long timeout, TimeUnit unit) throws InterruptedException {
			return entered.await(timeout, unit);
		}

		public void release() {
			released.countDown();
		}

		private void pass() {
			entered.countDown();
			try {
				released.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("test gate interrupted: " + name, e);
			}
		}

		@Override
		public void close() {
			release();
			TEST_GATES.remove(name, this);
		}
	}

	private static final java.util.concurrent.ConcurrentHashMap<String, TestGate> TEST_GATES
		= new java.util.concurrent.ConcurrentHashMap<>();

	public static TestGate createGate(String name) {
		TestGate gate = new TestGate(name);
		if (TEST_GATES.putIfAbsent(name, gate) != null) {
			throw new IllegalArgumentException("Test gate already exists: " + name);
		}
		return gate;
	}

    private final SecureRandom random = new SecureRandom();
    
    @Override
    public String getName() {
        return "test";
    }
    
    @Override
    public String getDescription() {
        return "Provides various test operations for development and debugging. " +
               "Supports echo operations, random data generation, error simulation, delay operations, and never-completing tasks. " +
               "Perfect for testing async behavior, error handling, and orchestration workflows in the Covia platform.";
    }

    @Override
    public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
        String testOp = getSubOperation(meta);

        // Handle different test operations
        try {
            switch (testOp) {
                case "echo":
                    return CompletableFuture.completedFuture(handleEcho(input));
                case "capturectx":
                case "capturectxread":
                    return CompletableFuture.completedFuture(handleCaptureCtx(ctx, input));
                case "taskcomplete":
                    return CompletableFuture.completedFuture(handleTaskComplete(ctx, input));
                case "wakeresponse":
                    return CompletableFuture.completedFuture(handleWakeResponse(input));
                case "askhuman":
                    return CompletableFuture.completedFuture(handleAskHuman(ctx, input));
                case "llm":
					if (ctx.getAgentId() != null) CAPTURED_LLM_INPUT.put(ctx.getAgentId(), input);
                    return CompletableFuture.completedFuture(withMockTokens(handleLlm(input), input));
                case "skillllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleSkillLlm(input), input));
                case "moretoolsllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleMoreToolsLlm(input), input));
                case "toolllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleToolLlm(input), input));
                case "badargsllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleBadArgsLlm(input), input));
                case "loopllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleLoopLlm(input), input));
                case "nevertoolllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleNeverToolLlm(input, false), input));
                case "neverfailllm": {
                    ACell r = handleNeverToolLlm(input, true);
                    return (r == null)
                        ? CompletableFuture.failedFuture(new covia.exception.ConfigurationException("scripted L3 failure"))
                        : CompletableFuture.completedFuture(withMockTokens(r, input));
                }
                case "subgoalllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleSubgoalLlm(input), input));
                case "subgoalechollm":
                    if (SUBGOAL_CHILD_FAILS.equals(RT.getIn(input, Fields.MODEL)) && inSubgoalChild(input)) {
                        return CompletableFuture.failedFuture(new InvalidInputException(SUBGOAL_CHILD_FAILED));
                    }
                    return CompletableFuture.completedFuture(withMockTokens(handleSubgoalEchoLlm(input), input));
                case "taskllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleTaskLlm(input), input));
                case "textctlllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleTextCtlLlm(input), input));
                case "stubbornllm":
                    return CompletableFuture.completedFuture(withMockTokens(Maps.of(
                        "role", Strings.create("assistant"),
                        "content", Strings.create("Working on it.")), input));
                case "workspacellm":
                    return CompletableFuture.completedFuture(withMockTokens(handleWorkspaceLlm(input), input));
                case "compactllm":
                    return CompletableFuture.completedFuture(withMockTokens(handleCompactLlm(input), input));
                case "selfchat":
                    return CompletableFuture.completedFuture(withMockTokens(handleSelfChatLlm(ctx, input), input));
                case "allowgate":
                    // Capability gate that always passes (#216) — for wiring tests
                    // and as the do-nothing gate reference example.
                    return CompletableFuture.completedFuture(Maps.of(
                        "allowed", convex.core.data.prim.CVMBool.TRUE));
                case "denygate":
                    // Capability gate that always fails — the capability it gates
                    // never applies. Useful for verifying deny paths end-to-end.
                    return CompletableFuture.failedFuture(
                        new AuthException("denied by test policy gate"));
                case "amountgate":
                    return handleAmountGate(input);
                case "never":
                    return new CompletableFuture<>();
                case "hold":
                    return CompletableFuture.supplyAsync(() -> handleHold(input), VIRTUAL_EXECUTOR);
                case "holdstart":
                    // Holds in the invocation itself, so whoever starts it waits too.
                    return CompletableFuture.completedFuture(handleHold(input));
                case "failllm":
                    return handleFailLlm(input);
                case "step":
                    return CompletableFuture.supplyAsync(() -> handleStep(ctx, input), VIRTUAL_EXECUTOR);
                case "delay":
                    // Handled via invoke() override for caller DID propagation
                    return CompletableFuture.failedFuture(
                        new UnsupportedOperationException("delay operation uses invoke path for caller DID propagation")
                    );
                case "error":
                    return CompletableFuture.failedFuture(handleError(input));
                case "random":
                    return CompletableFuture.completedFuture(handleRandom(input));
                case "chat":
                    // Multi-turn: handled via invoke() override, not invokeFuture()
                    return CompletableFuture.failedFuture(
                        new UnsupportedOperationException("chat operation uses multi-turn invoke path")
                    );
                default:
                    return CompletableFuture.failedFuture(
                        new UnsupportedException("Unknown test operation: " + testOp)
                    );
            }
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override public void installAssets() {
		String BASE="/asset-examples/";

		try {
			// Test primitives — registered under /v/test/ops/<name>, not /v/ops/.
			installTestAsset("random",       BASE+"randomop.json");
			installTestAsset("echo",         BASE+"echoop.json");
			installTestAsset("capturectx",   BASE+"capturectxop.json");
			installTestAsset("capturectxread", BASE+"capturectxreadop.json");
			installTestAsset("llm",          BASE+"testllm.json");
			AMap<AString, ACell> llm = RT.ensureMap(convex.core.util.JSON.parse(readResource(BASE+"testllm.json")));
			for (String id : new String[] {TEST_DEFAULT_MODEL, TEST_OTHER_MODEL}) installTestModel(id, testModel(llm, id));
			installTestAsset("toolllm",      BASE+"testtoolllm.json");
			installTestAsset("skillllm",     BASE+"testskillllm.json");
			installTestAsset("moretoolsllm", BASE+"testmoretoolsllm.json");
			installTestAsset("badargsllm",   BASE+"testbadargsllm.json");
			installTestAsset("loopllm",      BASE+"testloopllm.json");
			installTestAsset("nevertoolllm", BASE+"testnevertoolllm.json");
			installTestAsset("neverfailllm", BASE+"testneverfailllm.json");
			installTestAsset("failllm",      BASE+"testfailllm.json");
			installTestAsset("step",         BASE+"teststep.json");
			installTestAsset("subgoalllm",   BASE+"testsubgoalllm.json");
			installTestAsset("subgoalechollm", BASE+"testsubgoalechollm.json");
			installTestAsset("taskllm",      BASE+"testtaskllm.json");
			installTestAsset("textctlllm",   BASE+"testtextctlllm.json");
			installTestAsset("stubbornllm",  BASE+"teststubbornllm.json");
			installTestAsset("workspacellm", BASE+"testworkspacellm.json");
			installTestAsset("compactllm",   BASE+"testcompactllm.json");
			installTestAsset("selfchat",     BASE+"testselfchat.json");
			installTestAsset("allowgate",    BASE+"testallowgate.json");
			installTestAsset("denygate",     BASE+"testdenygate.json");
			installTestAsset("amountgate",   BASE+"testamountgate.json");
			installTestAsset("never",        BASE+"neverop.json");
			installTestAsset("hold",         BASE+"holdop.json");
			installTestAsset("holdstart",    BASE+"holdstartop.json");
			installTestAsset("holdread",     BASE+"holdreadop.json");
			installTestAsset("delay",        BASE+"delayop.json");
			installTestAsset("progress",     BASE+"progressop.json");
			installTestAsset("error",        BASE+"failop.json");
			installTestAsset("chat",         BASE+"chatop.json");
			installTestAsset("pause",        BASE+"pauseop.json");
			installTestAsset("taskcomplete", BASE+"taskcomplete.json");
			installTestAsset("wakeresponse", BASE+"wakeresponse.json");
			installTestAsset("askhuman",     BASE+"askhuman.json");

			// Demos and content fixtures — stored in CAS only, not in any catalog.
			installExampleAsset(BASE+"empty.json");
			installExampleAsset(BASE+"orch.json");
			// The fixtures' metadata is written with the registration; their
			// content goes to the content store, addressed by its own hash
			Hash iris=installExampleAsset(BASE+"iris.json");
			engine.putContent(installedMetadata(iris),this.getClass().getResourceAsStream(BASE+"iris.csv"));
			Hash shake=installExampleAsset(BASE+"shakespeare.json");
			engine.putContent(installedMetadata(shake),this.getClass().getResourceAsStream(BASE+"hamlet.txt"));
		} catch(Exception e) {
			log.warn("Failed to install test assets",e);
		}
    }
    
    @Override
    public void invoke(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
        String subOp = getSubOperation(meta);
        if ("chat".equals(subOp)) {
            // Multi-turn: set INPUT_REQUIRED and wait for messages
            job.setStatus(Status.INPUT_REQUIRED);
        } else if ("pause".equals(subOp)) {
            // Auto-pause: immediately pauses, stores input for later completion
            job.update(data -> data.assoc(Fields.INPUT, input));
            job.setStatus(Status.PAUSED);
        } else if ("delay".equals(subOp)) {
            // Delay: needs Job for caller DID propagation to sub-invocation
			job.setStatus(Status.STARTED);
            handleDelay(job, ctx, input);
        } else if ("progress".equals(subOp)) {
            // Reports progress from its own thread as a long-running operation
            // does — two steps, the second published twice — then completes,
            // or with {hold: true} keeps running until it is sent "done".
            job.setStatus(Status.STARTED);
            boolean hold = RT.bool(RT.getIn(input, "hold"));
            VIRTUAL_EXECUTOR.submit(() -> {
                for (String step : new String[] {"step 1", "step 2", "step 2"}) {
                    job.progress(step, Maps.of("step", step));
                }
                if (!hold) job.completeWith(Maps.of("done", Strings.create("all steps")));
            });
        } else if ("never".equals(subOp)) {
            // Never completes. Marked suspendable so the generic pause and resume
            // endpoints work; there is no real work to suspend. Marked before the
            // default one-shot path starts it, so it is pausable once STARTED.
            Blob id = job.getID();
            suspendable.add(id);
            job.future().whenComplete((result, error) -> suspendable.remove(id));
            super.invoke(job, ctx, meta, input);
        } else {
            // Default one-shot path
            super.invoke(job, ctx, meta, input);
        }
    }

    /** The running {@code never} jobs, which can pause and resume. Lost on restart. */
    private final Set<Blob> suspendable = ConcurrentHashMap.newKeySet();

    @Override
    public boolean canPause(Job job) {
        return suspendable.contains(job.getID());
    }

    @Override
    public boolean canResume(Job job) {
        return suspendable.contains(job.getID());
    }

    @Override
    public void handleMessage(Job job, AMap<AString, ACell> messageRecord) {
        // If job was paused, resume and complete with original input
        if (Status.PAUSED.equals(job.getStatus())) {
            ACell originalInput = job.getData().get(Fields.INPUT);
            job.completeWith(originalInput);
            return;
        }

        ACell content = messageText(messageRecord.get(Fields.MESSAGE));

        // If message content is "done", complete the job with a summary
        if (content != null && "done".equals(content.toString())) {
            job.completeWith(Maps.of("status", Strings.create("conversation complete")));
        } else {
            // Echo the message back and stay in INPUT_REQUIRED
            job.update(data -> {
                data = data.assoc(Fields.STATUS, Status.INPUT_REQUIRED);
                data = data.assoc(Fields.OUTPUT, Maps.of(
                    "echo", content,
                    "message", Strings.create("Send more messages or 'done' to finish")
                ));
                return data;
            });
        }
    }

    /**
     * Text of a delivered message. A REST caller sends {@code {content}}; an A2A
     * SendMessage arrives as {@code {role, parts: [{type: "text", text}]}} and
     * carries no {@code content} field at all (#507).
     */
    private static ACell messageText(ACell message) {
        ACell content = RT.getIn(message, "content");
        if (content != null) return content;
        AVector<ACell> parts = RT.ensureVector(RT.getIn(message, A2ACodec.PARTS));
        if (parts == null) return null;
        for (long i = 0; i < parts.count(); i++) {
            ACell text = RT.getIn(parts.get(i), Fields.TEXT);
            if (text != null) return text;
        }
        return null;
    }

    @Override
    public boolean supportsMultiTurn() {
		return true;
    }

    private void handleDelay(Job job, RequestContext ctx, ACell input) {
    	// Use submit() (not CompletableFuture.runAsync) so the returned Future
    	// is interruptible — cancelling the Job calls f.cancel(true), which
    	// interrupts Thread.sleep. CompletableFuture from runAsync ignores
    	// mayInterruptIfRunning and would leave the sleep running.
    	java.util.concurrent.Future<?> f = VIRTUAL_EXECUTOR.submit(() -> {
    		try {
				ACell op = RT.getIn(input, Fields.OPERATION);
				ACell opInput = RT.getIn(input, Fields.INPUT);
				CVMLong delay = CVMLong.parse(RT.getIn(input, Fields.DELAY));
				// On JDK 25 before 25.0.3 (JDK-8370887) this virtual-thread sleep
				// can overrun by tens of seconds.
				Thread.sleep(delay.longValue());
				ACell result = engine.jobs().runOperation(RT.ensureString(op), opInput, ctx, false).join();
				job.completeWith(result);
    		} catch (InterruptedException e) {
    			// cancelled — Job.cancel already updated lattice status
    			Thread.currentThread().interrupt();
    		} catch (Exception e) {
    			job.fail(e);
    		}
    	});
    	runs(job, f);
	}

	private ACell handleEcho(ACell input) {
        // Simply return the input
        return input;
    }

    /**
     * Records the invoking {@link RequestContext} keyed by agentId, then behaves
     * like echo so the run loop merges cleanly and sleeps. Used by tests to
     * assert the identity / proofs / caps a transition ran under.
     */
    private ACell handleCaptureCtx(RequestContext ctx, ACell input) {
        if (ctx.getUserDID() != null) CAPTURED_CTX.put(ctx.getUserDID(), ctx);
        return input;
    }

    /**
     * Test transition that completes the picked task via the
     * {@code agent:complete-task} venue op. The framework dispatches with a
     * cycle ctx scoped to the agent + task, so the venue op can identify
     * which task to complete from the RequestContext alone.
     *
     * <p>Returns {@code {response}} so the framework still records a
     * non-null timeline result for the cycle.</p>
     */
    private ACell handleTaskComplete(RequestContext ctx, ACell input) {
        ACell newInput = RT.getIn(input, Fields.NEW_INPUT);
		AString gateName = RT.ensureString(RT.getIn(input, Agent.KEY_CONFIG, "testGate"));
		if (gateName != null) {
			TestGate gate = TEST_GATES.get(gateName.toString());
			if (gate == null) throw new IllegalStateException("Unknown test gate: " + gateName);
			gate.pass();
		}
        ACell delayCell = RT.getIn(newInput, Fields.DELAY);
		// Agent/A2A integration tests can hold a transition open without shaping
		// the user message around this test adapter's private delay control.
		if (delayCell == null) delayCell = RT.getIn(input, Agent.KEY_CONFIG, Fields.DELAY);
        if (delayCell instanceof CVMLong delay && delay.longValue() > 0) {
            try {
                Thread.sleep(delay.longValue());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("taskcomplete interrupted");
            }
        }
        AString readPath = RT.ensureString(RT.getIn(newInput, "readPath"));
        if (readPath == null) readPath = RT.ensureString(RT.getIn(input, Agent.KEY_CONFIG, "readPath"));
        if (readPath != null) {
            ACell read = ((CoviaAdapter) engine.getAdapter("covia"))
                .handleRead(ctx, Maps.of(Fields.PATH, readPath));
            if (!convex.core.data.prim.CVMBool.TRUE.equals(RT.getIn(read, "exists"))) {
                throw new NotFoundException("taskcomplete input path not found: " + readPath, readPath.toString());
            }
            newInput = RT.getIn(read, Fields.VALUE);
        }
        ACell response = Maps.of(Strings.create("completed"), newInput);

        if (ctx.getTaskId() != null) {
            engine.jobs().invokeInternal(
                "v/ops/agent/complete-task",
                Maps.of(Fields.RESULT, response),
                ctx).join();
        }

        return Maps.of(Fields.RESPONSE, response);
    }

    /**
     * Test transition that returns a {@code wakeTime} in the transition
     * result (B8.8 per-thread scheduled wake). Reads the requested wake
     * value from {@code state.wakeTime} in the transition input, echoes
     * it back in the result alongside a fixed {@code response}. Does not
     * complete any task — the session survives post-merge so the
     * framework's per-thread wake wire-up can install a SESSION ref in
     * the scheduler.
     */
    private ACell handleWakeResponse(ACell input) {
        ACell wt = RT.getIn(input, "state", Fields.WAKE_TIME);
        AMap<AString, ACell> out = Maps.of(
            Fields.RESPONSE, Strings.create("ack"));
        if (wt instanceof CVMLong) {
            out = out.assoc(Fields.WAKE_TIME, wt);
        }
        return out;
    }

    /**
     * Test task transition that asks its owner a question and yields. On its
     * task's first input it calls {@code hitl:request} under the cycle's
     * context and leaves the task queued; once the answer arrives (as the
     * task's next input, or for a chat as a message in its session), it
     * completes the task with that answer.
     */
    private ACell handleAskHuman(RequestContext ctx, ACell input) {
        // The agent asks and completes its task itself, as a model's tool calls
        // do: the harness is its controller's frame (Engine.stepContext)
        RequestContext agent = engine.stepContext(ctx, RT.ensureString(RT.getIn(input, Fields.AGENT_ID)));
        AVector<ACell> inbox = RT.ensureVector(RT.getIn(input, Fields.SESSION, Agent.KEY_PENDING));
        ACell answer = (agent.getTaskRevision() > 0) ? RT.getIn(input, Fields.NEW_INPUT)
            : (inbox != null && inbox.count() > 0) ? RT.getIn(inbox.get(inbox.count() - 1), Fields.MESSAGE) : null;
        if (answer != null) {
            if (agent.getTaskId() != null) {
                engine.jobs().invokeInternal("v/ops/agent/complete-task",
                    Maps.of(Fields.RESULT, answer), agent).join();
            }
            return Maps.of(Fields.RESPONSE, Strings.create("answered"));
        }
        engine.jobs().invokeOperation("v/ops/hitl/request", Maps.of(
            "title", "Need a decision",
            "asks", Vectors.of(Maps.of("id", "next", "type", "text", "prompt", "What next?"))), agent);
        return Maps.of(Fields.RESPONSE, Strings.create("asked"));
    }

    /** The test LLM's default model, a test model asset at {@code v/test/models/test-default}. */
    public static final String TEST_DEFAULT_MODEL = "test-default";
    /** Another model of the test LLM, a test model asset at {@code v/test/models/test-other}. */
    public static final String TEST_OTHER_MODEL = "test-other";

    /**
     * The test model {@code id}, built from the test LLM's definition as a
     * provider's model assets are from the provider's operation: the
     * operation calls that model by default, and its {@code model} facet
     * names the model and the provider operation.
     */
    private static AMap<AString, ACell> testModel(AMap<AString, ACell> llm, String id) {
        AMap<AString, ACell> operation = RT.ensureMap(llm.get(Fields.OPERATION));
        AMap<AString, ACell> defaults = RT.ensureMap(operation.get(Fields.DEFAULT));
        if (defaults == null) defaults = Maps.empty();
        operation = operation.assoc(Fields.DEFAULT, defaults.assoc(covia.venue.Models.K_MODEL, Strings.create(id)));
        return llm.assoc(Fields.OPERATION, operation)
            .assoc(Fields.NAME, Strings.create("Test LLM / " + id))
            .assoc(Fields.DESCRIPTION, Strings.create("Test model " + id + " through the test LLM operation."))
            .assoc(covia.venue.Models.K_MODEL_FACET, Maps.of(
                covia.venue.Models.K_MODEL_ID, Strings.create(id),
                covia.venue.Models.K_MODEL_PROVIDER, Strings.create("v/test/ops/llm")));
    }

    /**
     * A user message containing this makes the test LLM reply with a report of
     * the call it received: its input as JSON, without the messages and tools.
     * The model, with the operation's default when the caller names none, and
     * any endpoint, key or options the caller passed are in it.
     */
    public static final String LLM_REPORT = "report the call you received";

    /**
     * Test LLM operation: reads the messages array, echoes the last user message
     * as a response. Returns an assistant message map matching the level 3 contract.
     */
    @SuppressWarnings("unchecked")
    private ACell handleLlm(ACell input) {
		AString model = RT.ensureString(RT.getIn(input, "model"));
		AVector<ACell> modelMessages = (RT.getIn(input, "messages") instanceof AVector<?> v)
			? (AVector<ACell>) v : Vectors.empty();
		String lastUser = lastUserText(modelMessages);
		if (lastUser != null && lastUser.contains(LLM_REPORT)) {
			AMap<AString, ACell> call = RT.ensureMap(input);
			call = call.dissoc(Strings.create("messages")).dissoc(Strings.create("tools"));
			return Maps.of("role", Strings.create("assistant"),
				"content", convex.core.util.JSON.print(call));
		}
		boolean hasToolResult = false;
		boolean sameSessionFollowup = false;
		for (long i = 0; i < modelMessages.count(); i++) {
			AString role = RT.ensureString(RT.getIn(modelMessages.get(i), "role"));
			AString content = RT.ensureString(RT.getIn(modelMessages.get(i), "content"));
			hasToolResult |= role != null && "tool".equals(role.toString());
			sameSessionFollowup |= role != null && "user".equals(role.toString())
				&& content != null && content.toString().contains("same session followup");
		}
		if (model != null && "context-too-large-test".equals(model.toString())) {
			// As a provider refuses a context larger than its model's window.
			throw new covia.exception.InvalidInputException(
				LangChainAdapter.PROVIDER_CONTEXT_TOO_LARGE.formatted("test", model, ""));
		}
		if (model != null && ("length-then-answer-test".equals(model.toString())
				|| "always-length-test".equals(model.toString()))) {
			boolean sawRetry = false;
			for (long i = 0; i < modelMessages.count(); i++) {
				AString content = RT.ensureString(RT.getIn(modelMessages.get(i), "content"));
				sawRetry |= content != null && content.toString().contains("output token limit");
			}
			if (sawRetry && "length-then-answer-test".equals(model.toString())) {
				return Maps.of(
					"role", Strings.create("assistant"),
					"content", Strings.create("complete after truncation retry"),
					"finishReason", Strings.create("stop"));
			}
			// Deliberately include a partial tool call: the harness must neither
			// execute nor persist it when finishReason says the response is incomplete.
			return Maps.of(
				"role", Strings.create("assistant"),
				"content", Strings.create("partial response"),
				"finishReason", Strings.create("length"),
				"toolCalls", Vectors.of(Maps.of(
					"id", "partial_call", "name", "v/test/ops/echo",
					"arguments", "{\"partial\":true}")));
		}
		if (sameSessionFollowup) {
			return Maps.of("role", Strings.create("assistant"),
				"content", Strings.create("NEXT_TURN_OK"));
		}
		if (model != null && ("malformed-complete-test".equals(model.toString())
				|| "parallel-nonterminal-test".equals(model.toString())) && hasToolResult) {
			return Maps.of("role", Strings.create("assistant"),
				"content", Strings.create("BATCH_RECOVERED"));
		}
		if (model != null && "textual-goal-complete-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"content", Strings.create("complete {\"answer\":\"done-via-text\"}"));
		}
		if (model != null && "empty-goal-complete-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"content", Strings.create("answer carried by the assistant turn"),
				"toolCalls", Vectors.of(Maps.of(
					"id", "call_empty_complete", "name", "complete", "arguments", "{}")));
		}
		if (model != null && "goal-tool-failure-test".equals(model.toString())) {
			if (hasToolResult) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create("recovered from tool failure"));
			}
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(Maps.of(
					"id", "call_bad_load", "name", "context_load", "arguments", "{}")));
		}
		if (model != null && "strict-goal-schema-test".equals(model.toString())) {
			boolean sawRejection = false;
			for (long i = 0; i < modelMessages.count(); i++) {
				AString content = RT.ensureString(RT.getIn(modelMessages.get(i), "content"));
				sawRejection |= content != null && content.toString().contains("does not conform");
			}
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(Maps.of(
					"id", sawRejection ? "call_valid_complete" : "call_invalid_complete",
					"name", "complete_task",
					"arguments", sawRejection
						? "{\"result\":{\"answer\":\"corrected\"}}"
						: "{\"result\":{\"answer\":42}}")));
		}
		if (model != null && "parallel-complete-test".equals(model.toString())) {
			// Anthropic-compatibility fixture: a terminal harness call can arrive
			// in a parallel tool_use batch. The harness must return one result per
			// id before terminating, even though calls after complete are skipped.
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of(
						"id", Strings.create("call_complete"),
						"name", Strings.create("complete"),
						"arguments", Strings.create("{\"answer\":\"42\"}")),
					Maps.of(
						"id", Strings.create("call_after_complete"),
						"name", Strings.create("test_echo"),
						"arguments", Strings.create("{\"echo\":\"must not execute\"}"))));
		}
		if (model != null && "parallel-fail-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of(
						"id", Strings.create("call_fail"),
						"name", Strings.create("fail"),
						"arguments", Strings.create("{\"error\":\"failed deliberately\"}")),
					Maps.of(
						"id", Strings.create("call_after_fail"),
						"name", Strings.create("covia_write"),
						"arguments", Strings.create(
							"{\"path\":\"w/parallel-fail-should-not-write\",\"value\":true}"))));
		}
		if (model != null && "malformed-complete-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_bad_complete", "name", "complete",
						"arguments", "{broken"),
					Maps.of("id", "call_after_bad_complete", "name", "test_echo",
						"arguments", "{\"echo\":\"still executes\"}")));
		}
		if (model != null && "parallel-nonterminal-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_echo_one", "name", "test_echo",
						"arguments", "{\"echo\":\"one\"}"),
					Maps.of("id", "call_echo_two", "name", "test_echo",
						"arguments", "{\"echo\":\"two\"}")));
		}
		if (model != null && "no-reply-test".equals(model.toString())) {
			// Ends the turn having said nothing, as a model may.
			return Maps.of("role", Strings.create("assistant"));
		}
        return Maps.of(
            "role", Strings.create("assistant"),
            "content", Strings.create(lastUser != null ? lastUser : "(no user message)")
        );
    }

    /** The text of the last user message, {@code "(empty)"} if it has none, or null if there is none. */
    private static String lastUserText(AVector<ACell> messages) {
        for (long i = messages.count() - 1; i >= 0; i--) {
            ACell entry = messages.get(i);
            AString role = RT.ensureString(RT.getIn(entry, "role"));
            if (role != null && "user".equals(role.toString())) {
                AString content = RT.ensureString(RT.getIn(entry, "content"));
                return (content != null) ? content.toString() : "(empty)";
            }
        }
        return null;
    }

    /**
     * Test LLM with tool calls: if no tool result messages are present, returns
     * a tool call request for "v/test/ops/echo". Once tool results appear, returns a
     * text response summarising them. Used for testing the tool call loop.
     */
    @SuppressWarnings("unchecked")
    private ACell handleToolLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
		AString model = RT.ensureString(RT.getIn(input, Fields.MODEL));
		boolean providerStateTest = model != null && "provider-state-test".equals(model.toString());
        if (messagesCell instanceof AVector) {
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            // Check if any tool result messages exist
            for (long i = 0; i < messages.count(); i++) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                if (role != null && "tool".equals(role.toString())) {
                    // Tool results present — return a text response
                    AString toolContent = RT.ensureString(RT.getIn(messages.get(i), "content"));
					if (toolContent == null) {
						ACell structured = RT.getIn(messages.get(i), "structuredContent");
						if (structured != null) toolContent = convex.core.util.JSON.print(structured);
					}
					boolean statePresent = false;
					if (providerStateTest) {
						for (long j = 0; j < messages.count(); j++) {
							statePresent |= RT.getIn(messages.get(j), Fields.PROVIDER_STATE) != null;
						}
					}
					return Maps.of(
                        "role", Strings.create("assistant"),
						"content", Strings.create(providerStateTest
							? (statePresent ? "Provider state retained" : "Provider state missing")
							: "Tool returned: " + toolContent)
                    );
                }
            }
            // No tool results — request a tool call
            String lastUserMsg = "(none)";
            for (long i = messages.count() - 1; i >= 0; i--) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                if (role != null && "user".equals(role.toString())) {
                    AString c = RT.ensureString(RT.getIn(messages.get(i), "content"));
                    if (c != null) lastUserMsg = c.toString();
                    break;
                }
            }
            // JSON-escape the interpolated message — session-rendered messages
            // can contain quotes and newlines, which would otherwise break
            // the arguments
            String escaped = lastUserMsg.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
            String toolName = "v/test/ops/echo";
            String arguments = "{\"echo\":\"" + escaped + "\"}";
            // #334 regression fixture: exercise real covia collection reads
            // through the agent tool loop while keeping the L3 provider fully
            // deterministic. LangChain's provider boundary has separate tests
            // for its provider-only JSON rendering.
            int hold = lastUserMsg.indexOf("hold:");
            if (lastUserMsg.contains("progress-relay")) {
                toolName = "v/test/ops/progress";
                arguments = "{}";
            } else if (hold >= 0) {
                // A call the test finishes by releasing the named gate.
                String gate = lastUserMsg.substring(hold + 5).split("[\\s\"]", 2)[0];
                toolName = "v/test/ops/hold";
                arguments = "{\"gate\":\"" + gate + "\",\"result\":\"late\"}";
            } else if (lastUserMsg.contains("ask-human")) {
                toolName = "v/ops/hitl/request";
                arguments = "{\"title\":\"Need a decision\",\"asks\":[{\"id\":\"next\",\"type\":\"text\",\"prompt\":\"What next?\"}]}";
            } else if (lastUserMsg.contains("issue-334-read")) {
                toolName = "covia_read";
                arguments = "{\"path\":\"w/issue-334/signals\"}";
            } else if (lastUserMsg.contains("issue-334-list")) {
                toolName = "covia_list";
                arguments = "{\"path\":\"w/issue-334/sources\",\"fields\":[\"status\"]}";
            }
			AMap<AString, ACell> reply = Maps.of(
                "role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_1"),
                    "name", Strings.create(toolName),
                    "arguments", Strings.create(arguments)
				)));
			if (providerStateTest) {
				reply = reply.assoc(Fields.PROVIDER_STATE, Maps.of(
					Fields.PROVIDER, "anthropic",
					Fields.MODEL, "claude-sonnet-5",
					"blocks", Vectors.of(Maps.of(
						"type", "thinking", "thinking", "private", "signature", "sig"))));
			}
			return reply;
        }
        return Maps.of("role", Strings.create("assistant"), "content", Strings.create("(no messages)"));
    }
    
    /**
     * Test LLM driving skill adoption DURING a chat (SKILLS.md §5): loads a
     * skill mid-transition and honestly verifies same-transition adoption —
     * the skill's tool must be OFFERED on the next loop iteration and must
     * actually DISPATCH. State machine over the input messages/tools:
     * <ol>
     *   <li>fresh → call {@code skill_load {name: "alpha"}}</li>
     *   <li>skill_load result seen → if a tool-state event now offers
     *       {@code covia_read}, CALL it through {@code invoke_tool} on {@code w/probe};
     *       else respond {@code SKILL_TOOLS_MISSING}</li>
     *   <li>covia_read result seen → respond
     *       {@code SKILL_TOOL_RESULT: <content>} — proves load → palette →
     *       dispatch all worked inside one chat transition</li>
     *   <li>later turns (the shared skill body is present as a system message) →
     *       respond {@code SKILL_BODY_PRESENT} plus
     *       {@code SKILL_TOOLS_ACTIVE}/{@code SKILL_TOOLS_MISSING} for the
     *       persisted palette</li>
     * </ol>
     */
    @SuppressWarnings("unchecked")
    private ACell handleSkillLlm(ACell input) {
        AVector<ACell> messages = (RT.getIn(input, "messages") instanceof AVector<?> v)
            ? (AVector<ACell>) v : Vectors.empty();
        AVector<ACell> tools = (RT.getIn(input, "tools") instanceof AVector<?> v)
            ? (AVector<ACell>) v : Vectors.empty();

		AString model = RT.ensureString(RT.getIn(input, "model"));
		if (model != null && "load-refresh-test".equals(model.toString())) {
			boolean oldValue = false;
			boolean newValue = false;
			boolean writeResult = false;
			for (long i = 0; i < messages.count(); i++) {
				String visible = messagePayloadText(messages.get(i));
				oldValue |= visible.contains("LOAD_VALUE_OLD");
				newValue |= visible.contains("LOAD_VALUE_NEW");
				writeResult |= "covia_write".equals(String.valueOf(RT.getIn(messages.get(i), "name")));
			}
			if (newValue) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create("LIVE_LOAD_CHANGED_WITHOUT_RELOAD"));
			}
			if (oldValue && writeResult) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create("LIVE_LOAD_STABLE"));
			}
			if (oldValue) {
				return Maps.of("role", Strings.create("assistant"),
					"toolCalls", Vectors.of(Maps.of(
						"id", Strings.create("call_refresh_write"),
						"name", Strings.create("covia_write"),
						"arguments", Strings.create(
							"{\"path\":\"w/live-load\",\"value\":\"LOAD_VALUE_NEW\"}"))));
			}
			return Maps.of("role", Strings.create("assistant"),
				"content", Strings.create("LIVE_LOAD_MISSING"));
		}

		long currentCycleStart = 0;
		for (long i = 0; i < messages.count(); i++) {
			if ("user".equals(String.valueOf(RT.getIn(messages.get(i), "role")))) currentCycleStart = i;
		}
		boolean skillBodyPresent = false, skillLoadResult = false, coviaReadResult = false;
		boolean coviaReadAdded = false;
        String coviaReadContent = "";
        for (long i = 0; i < messages.count(); i++) {
            ACell msg = messages.get(i);
            AString role = RT.ensureString(RT.getIn(msg, "role"));
            AString content = RT.ensureString(RT.getIn(msg, "content"));
            if (role == null) continue;
			if ("system".equals(role.toString()) && content != null
					&& content.toString().contains(SKILL_LLM_BODY)) {
				skillBodyPresent = true;
			}
			AVector<ACell> additions = RT.ensureVector(RT.getIn(msg, "toolAddition"));
			for (long j = 0; additions != null && j < additions.count(); j++) {
				coviaReadAdded |= "covia_read".equals(
					String.valueOf(RT.getIn(additions.get(j), "name")));
			}
			if (i > currentCycleStart && "tool".equals(role.toString())) {
				AString name = RT.ensureString(RT.getIn(msg, "name"));
				if (name != null && "skill_load".equals(name.toString())) skillLoadResult = true;
				if (name != null && ("covia_read".equals(name.toString())
						|| "invoke_tool".equals(name.toString()))) {
                    coviaReadResult = true;
                    ACell structured = RT.getIn(msg, "structuredContent");
                    coviaReadContent = (structured != null)
                        ? convex.core.util.JSON.print(structured).toString()
                        : ((content != null) ? content.toString() : "");
                }
            }
        }

        boolean genericContextLifecycle = false;
		boolean contextLoadResult = false, contextUnloadResult = false, contextUnloadSucceeded = false;
        boolean immediateContextMarker = false;
        for (long i = 0; i < messages.count(); i++) {
            ACell msg = messages.get(i);
            AString role = RT.ensureString(RT.getIn(msg, "role"));
            AString content = RT.ensureString(RT.getIn(msg, "content"));
            if (role != null && "user".equals(role.toString()) && content != null
                    && content.toString().contains("generic context lifecycle")) {
                genericContextLifecycle = true;
            }
            // Loaded content arrives as a loaded_context tool result (AGENT_CONTEXT.md §5.5).
            AString msgName = RT.ensureString(RT.getIn(msg, "name"));
            boolean loadedResult = role != null && "tool".equals(role.toString())
                    && msgName != null && ContextAssembler.LOADED_CONTEXT_TOOL.equals(msgName.toString());
            if ((loadedResult || (role != null && "system".equals(role.toString())))
                    && messagePayloadText(msg).contains("IMMEDIATE_CONTEXT_MARKER")) {
                immediateContextMarker = true;
            }
            if (role != null && "tool".equals(role.toString())) {
                AString name = RT.ensureString(RT.getIn(msg, "name"));
                if (name != null && "context_load".equals(name.toString())) contextLoadResult = true;
				if (name != null && "context_unload".equals(name.toString())) {
					contextUnloadResult = true;
					String payload = messagePayloadText(msg);
					contextUnloadSucceeded = payload.contains("\"unloaded\":true")
						|| payload.contains("unloaded: true");
				}
            }
        }

        // Generic context lifecycle mode proves both directions in one
		// transition: load content appears on the next inference, then unload
		// deactivates it on the following inference. Append-only history still
		// contains the earlier value, so the newest state event is authoritative.
		if (genericContextLifecycle) {
			if (contextUnloadResult) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create(contextUnloadSucceeded
						? "CONTEXT_LOAD_AND_UNLOAD_IMMEDIATE"
						: "CONTEXT_UNLOAD_FAILED"));
            }
            if (contextLoadResult) {
                if (!immediateContextMarker) {
                    return Maps.of("role", Strings.create("assistant"),
                        "content", Strings.create("CONTEXT_LOAD_MISSING"));
                }
                return Maps.of("role", Strings.create("assistant"),
                    "toolCalls", Vectors.of(Maps.of(
                        "id", Strings.create("call_context_unload"),
                        "name", Strings.create("context_unload"),
                        "arguments", Strings.create("{\"path\":\"w/context-immediate\"}"))));
            }
            return Maps.of("role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_context_load"),
                    "name", Strings.create("context_load"),
                    "arguments", Strings.create(
                        "{\"path\":\"w/context-immediate\",\"budget\":500}"))));
        }

        // In-conversation tool evidence wins over body presence: both agent
        // runtimes now re-render a newly loaded skill before the next inference.
        if (coviaReadResult) {
            return Maps.of("role", Strings.create("assistant"),
                "content", Strings.create("SKILL_TOOL_RESULT: " + coviaReadContent));
        }
        if (skillLoadResult) {
            if (!skillBodyPresent) {
                return Maps.of("role", Strings.create("assistant"),
                    "content", Strings.create("SKILL_BODY_MISSING"));
            }
			if (!coviaReadAdded || !hasTool(tools, "invoke_tool")) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create("SKILL_TOOLS_MISSING"));
			}
			return Maps.of("role", Strings.create("assistant"),
				"toolCalls", Vectors.of(Maps.of(
					"id", Strings.create("call_read"),
					"name", Strings.create("invoke_tool"),
					"arguments", Strings.create(
						"{\"name\":\"covia_read\",\"input\":{\"path\":\"w/probe\"}}"))));
        }
        if (skillBodyPresent) {
            // A later turn: the persisted loads entry re-rendered the body and
            // re-contributed the tools.
			return Maps.of("role", Strings.create("assistant"),
				"content", Strings.create("SKILL_BODY_PRESENT "
					+ (coviaReadAdded && hasTool(tools, "invoke_tool")
						? "SKILL_TOOLS_ACTIVE" : "SKILL_TOOLS_MISSING")));
        }
        return Maps.of("role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_skill"),
                "name", Strings.create("skill_load"),
                "arguments", Strings.create("{\"name\":\"alpha\"}"))));
    }

	/** Provider-visible result text, including canonical structured tool payloads. */
	private static String messagePayloadText(ACell message) {
		AString content = RT.ensureString(RT.getIn(message, "content"));
		ACell structured = RT.getIn(message, "structuredContent");
		if (structured == null) return (content != null) ? content.toString() : "";
		return convex.core.util.JSON.print(structured).toString();
	}

    /**
     * Test LLM driving more_tools mid-run adoption: adds {@code v/test/ops/echo}
     * to its tool set, verifies the derived {@code test_echo} tool is OFFERED
     * on the next iteration, calls it, and reports the result. The goaltree
     * analogue of {@link #handleSkillLlm} for the raw op-path mechanism.
     */
    @SuppressWarnings("unchecked")
    private ACell handleMoreToolsLlm(ACell input) {
        AVector<ACell> messages = (RT.getIn(input, "messages") instanceof AVector<?> v)
            ? (AVector<ACell>) v : Vectors.empty();
        AVector<ACell> tools = (RT.getIn(input, "tools") instanceof AVector<?> v)
            ? (AVector<ACell>) v : Vectors.empty();

		boolean echoAdded = false;

        boolean moreToolsResult = false, echoResult = false;
        String echoContent = "";
        for (long i = 0; i < messages.count(); i++) {
            ACell msg = messages.get(i);
			AString role = RT.ensureString(RT.getIn(msg, "role"));
			AVector<ACell> additions = RT.ensureVector(RT.getIn(msg, "toolAddition"));
			for (long j = 0; additions != null && j < additions.count(); j++) {
				echoAdded |= "test_echo".equals(String.valueOf(RT.getIn(additions.get(j), "name")));
			}
			if (role == null || !"tool".equals(role.toString())) continue;
            AString name = RT.ensureString(RT.getIn(msg, "name"));
            if (name != null && "more_tools".equals(name.toString())) moreToolsResult = true;
			if (name != null && "invoke_tool".equals(name.toString())) {
                echoResult = true;
                ACell structured = RT.getIn(msg, "structuredContent");
                AString content = RT.ensureString(RT.getIn(msg, "content"));
                echoContent = (structured != null)
                    ? convex.core.util.JSON.print(structured).toString()
                    : ((content != null) ? content.toString() : "");
            }
        }

        if (echoResult) {
            return Maps.of("role", Strings.create("assistant"),
                "content", Strings.create("MORE_TOOLS_RESULT: " + echoContent));
        }
        if (moreToolsResult) {
			if (!echoAdded || !hasTool(tools, "invoke_tool")) {
                return Maps.of("role", Strings.create("assistant"),
                    "content", Strings.create("MORE_TOOLS_MISSING"));
            }
			return Maps.of("role", Strings.create("assistant"),
				"toolCalls", Vectors.of(Maps.of(
					"id", Strings.create("call_echo"),
					"name", Strings.create("invoke_tool"),
					"arguments", Strings.create(
						"{\"name\":\"test_echo\",\"input\":{\"echo\":\"mid-loop\"}}"))));
        }
        return Maps.of("role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_more"),
                "name", Strings.create("more_tools"),
				"arguments", Strings.create("{\"operations\":[\"v/test/ops/echo\"]}"))));
	}

	private static boolean hasTool(AVector<ACell> tools, String name) {
		for (long i = 0; tools != null && i < tools.count(); i++) {
			if (name.equals(String.valueOf(RT.getIn(tools.get(i), "name")))) return true;
		}
		return false;
	}

    /**
     * Test LLM that emits a tool call with MALFORMED (non-JSON) arguments on
     * its first turn, then echoes the tool result content. Exercises the wire
     * boundary rule (#89): broken tool arguments must produce a visible tool
     * error the LLM can react to, never a silent empty-map invocation.
     */
    private ACell handleBadArgsLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (messagesCell instanceof AVector) {
            @SuppressWarnings("unchecked")
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            for (long i = 0; i < messages.count(); i++) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                if (role != null && "tool".equals(role.toString())) {
                    AString toolContent = RT.ensureString(RT.getIn(messages.get(i), "content"));
                    return Maps.of(
                        "role", Strings.create("assistant"),
                        "content", Strings.create("Tool said: " + toolContent));
                }
            }
        }
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_bad"),
                "name", Strings.create("v/test/ops/echo"),
                "arguments", Strings.create("not json {{{")
            )));
    }

    /** True if any message in the L3 input has the "tool" role. */
    @SuppressWarnings("unchecked")
    private static boolean hasToolResultMessage(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (!(messagesCell instanceof AVector)) return false;
        AVector<ACell> messages = (AVector<ACell>) messagesCell;
        for (long i = 0; i < messages.count(); i++) {
            AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
            if (role != null && "tool".equals(role.toString())) return true;
        }
        return false;
    }

    /**
     * The blocking tool call the {@code nevertoolllm}, {@code neverfailllm}
     * and {@code subgoalllm} test LLMs make, keeping the frame loop inside
     * the tool dispatch so tests can observe mid-run lattice state. With a
     * {@code hold:<gate>} model it calls {@code v/test/ops/hold}, which
     * finishes when the test releases that {@link TestGate}; otherwise
     * {@code v/test/ops/never}, which only the agent's
     * {@code toolCallTimeoutMs} ends.
     */
    private static AMap<AString, ACell> blockingToolCall(String id, ACell input) {
        AString model = RT.ensureString(RT.getIn(input, Fields.MODEL));
        String name = "v/test/ops/never";
        ACell arguments = Strings.create("{}");
        if (model != null && model.toString().startsWith("hold:")) {
            name = "v/test/ops/hold";
            arguments = Maps.of("gate", model.toString().substring(5), Fields.RESULT, "released");
        }
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create(id),
                "name", Strings.create(name),
                "arguments", arguments
            )));
    }

    /**
     * Test LLM whose first turn makes the {@link #blockingToolCall}. After the
     * tool result arrives: returns text, or — {@code failAfterTool} — signals
     * the caller to fail the L3 call (scripted mid-cycle failure). Returns
     * null in the fail case.
     */
    private ACell handleNeverToolLlm(ACell input, boolean failAfterTool) {
        if (hasToolResultMessage(input)) {
            if (failAfterTool) return null;
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create("gave up on the slow tool"));
        }
        return blockingToolCall("call_never", input);
    }

    /**
     * Test LLM for subgoal recursion with an observable mid-run window: the
     * ROOT frame's first turn issues a subgoal; the CHILD frame (recognised
     * by its goal text) makes the {@link #blockingToolCall}, then completes
     * with text; the root then completes on seeing the subgoal's tool
     * result. Drives push → live child frame (with callId) → atomic pop,
     * all observable on the lattice during the block.
     */
    @SuppressWarnings("unchecked")
    private ACell handleSubgoalLlm(ACell input) {
        boolean inChild = false;
        ACell messagesCell = RT.getIn(input, "messages");
        if (messagesCell instanceof AVector) {
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            for (long i = 0; i < messages.count(); i++) {
                AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
                if (content != null && content.toString().contains("run the sub-task")) {
                    inChild = true;
                    break;
                }
            }
        }
        if (hasToolResultMessage(input)) {
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create(inChild ? "sub done" : "root done"));
        }
        if (inChild) return blockingToolCall("call_child_never", input);
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_subgoal"),
                "name", Strings.create("subgoal"),
                "arguments", Strings.create("{\"description\":\"run the sub-task\"}")
            )));
    }

    /** The model that makes {@code subgoalechollm}'s child fail its model call. */
    public static final AString SUBGOAL_CHILD_FAILS = Strings.intern("child-fails");
    /** The reason the child's model call gives when it fails. */
    public static final String SUBGOAL_CHILD_FAILED = "subgoalechollm scripted child failure";
    /** The model that makes every {@code subgoalechollm} frame issue a subgoal. */
    public static final AString SUBGOAL_DEEPEN = Strings.intern("deepen");
    /** The model that makes {@code subgoalechollm}'s child return with {@code complete}. */
    public static final AString SUBGOAL_CHILD_COMPLETES = Strings.intern("child-completes");
    /** The model that makes {@code subgoalechollm}'s child call {@code complete_task}. */
    public static final AString SUBGOAL_CHILD_RESOLVES_TASK = Strings.intern("child-resolves-task");
    /** What the child's {@code complete} or {@code complete_task} returns. */
    public static final String SUBGOAL_CHILD_RESULT = "from the child";

    /** Whether a {@code subgoalechollm} call is the child's, recognised by its goal text. */
    @SuppressWarnings("unchecked")
    private static boolean inSubgoalChild(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (!(messagesCell instanceof AVector)) return false;
        AVector<ACell> messages = (AVector<ACell>) messagesCell;
        for (long i = 0; i < messages.count(); i++) {
            AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
            if (content != null && content.toString().contains("run the sub-task")) return true;
        }
        return false;
    }

    /**
     * Test LLM for a subgoal that completes: the ROOT issues a subgoal; the
     * CHILD (recognised by its goal text) calls echo once, then answers
     * "sub done"; the root answers "root done" on seeing the subgoal's
     * result. Push, run, pop — the child's exchange survives only in the
     * cycle record (#392). With model {@link #SUBGOAL_CHILD_FAILS} the
     * child's model call fails instead, as a refusal of its content; with
     * {@link #SUBGOAL_CHILD_COMPLETES} the child returns
     * {@code {answer: SUBGOAL_CHILD_RESULT}} with {@code complete}; with
     * {@link #SUBGOAL_CHILD_RESOLVES_TASK} it calls {@code complete_task};
     * with {@link #SUBGOAL_DEEPEN} every frame issues a subgoal of its own
     * until one is not offered it.
     */
    private ACell handleSubgoalEchoLlm(ACell input) {
        boolean inChild = inSubgoalChild(input);
        if (hasToolResultMessage(input)) {
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create(inChild ? "sub done" : "root done"));
        }
        ACell model = RT.getIn(input, Fields.MODEL);
        if (inChild && !SUBGOAL_DEEPEN.equals(model)) {
            String name = "v/test/ops/echo";
            String arguments = "{\"echo\":\"" + SUBGOAL_CHILD_RESULT + "\"}";
            if (SUBGOAL_CHILD_COMPLETES.equals(model)) {
                name = "complete";
                arguments = "{\"answer\":\"" + SUBGOAL_CHILD_RESULT + "\"}";
            } else if (SUBGOAL_CHILD_RESOLVES_TASK.equals(model)) {
                name = "complete_task";
                arguments = "{\"result\":\"" + SUBGOAL_CHILD_RESULT + "\"}";
            }
            return Maps.of(
                "role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_child"),
                    "name", Strings.create(name),
                    "arguments", Strings.create(arguments)
                )));
        }
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_subgoal"),
                "name", Strings.create("subgoal"),
                "arguments", Strings.create("{\"description\":\"run the sub-task\"}")
            )));
    }

    /**
     * Test LLM that ALWAYS requests a tool call — never returns text and never
     * completes a task — so the agent tool-call loop runs to MAX_TOOL_ITERATIONS.
     * Used to verify the agent fails the Job on give-up (covia-ai/covia#138)
     * instead of leaving a task STARTED.
     */
    private ACell handleLoopLlm(ACell input) {
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(Maps.of(
                "id", Strings.create("call_loop"),
                "name", Strings.create("v/test/ops/echo"),
                "arguments", Strings.create("{\"echo\":\"loop\"}")
            ))
        );
    }

    /**
     * The #216 canonical example as a capability gate: passes iff the gated
     * invocation's input carries {@code amount <= 2000}. In a gate's input
     * (UCAN.md, "The gate's input") the invocation's own input is under
     * {@code input}. Fail-closed on a missing or non-numeric amount: a gate
     * that can't see what it rules on must deny.
     */
    private CompletableFuture<ACell> handleAmountGate(ACell input) {
        ACell amountCell = RT.getIn(input, Fields.INPUT, "amount");
        CVMLong amount = RT.ensureLong(amountCell);
        if (amount == null) {
            return CompletableFuture.failedFuture(new AuthException(
                "amount gate: no numeric 'amount' in the invocation input — denying by default"));
        }
        if (amount.longValue() > 2000) {
            return CompletableFuture.failedFuture(new AuthException(
                "amount gate: " + amount + " exceeds the limit of 2000"));
        }
        return CompletableFuture.completedFuture(Maps.of(
            "allowed", convex.core.data.prim.CVMBool.TRUE,
            "amount", amount));
    }

    /**
     * Deterministic mock token accounting (#217): UTF-8 byte lengths stand in
     * for provider token counts — {@code input} = the request's message
     * contents, {@code output} = the reply's content plus tool-call
     * arguments, {@code total} = their sum. Real plumbing, fake units: lets
     * tests assert the accounting pipeline end-to-end (timeline entries,
     * session meta.tokens, job records) without a live LLM. A mock that set
     * its own {@code tokens} keeps it.
     */
    @SuppressWarnings("unchecked")
    static ACell withMockTokens(ACell msg, ACell input) {
        if (!(msg instanceof AMap)) return msg;
        AMap<AString, ACell> m = (AMap<AString, ACell>) msg;
        if (m.get(Fields.TOKENS) != null) return msg;
        long in = 0;
        ACell messagesCell = RT.getIn(input, "messages");
        if (messagesCell instanceof AVector<?> mv) {
            for (long i = 0; i < mv.count(); i++) {
                in += utf8Count(RT.getIn(mv.get(i), "content"));
            }
        }
        long out = utf8Count(RT.getIn(m, "content"));
        ACell tcs = RT.getIn(m, "toolCalls");
        if (tcs instanceof AVector<?> tv) {
            for (long i = 0; i < tv.count(); i++) {
                out += utf8Count(RT.getIn(tv.get(i), "arguments"));
            }
        }
        return m.assoc(Fields.TOKENS, Maps.of(
            Fields.INPUT,  CVMLong.create(in),
            Fields.OUTPUT, CVMLong.create(out),
            Fields.TOTAL,  CVMLong.create(in + out)));
    }

    /** UTF-8 byte length of a cell's textual form (0 for null). */
    static long utf8Count(ACell c) {
        if (c == null) return 0;
        if (c instanceof AString s) return s.count();
        return convex.core.util.JSON.print(c).count();
    }

    /**
     * Scripted small-model behaviour for #215: emits {@code complete_task}
     * as plain assistant TEXT (no structural toolCalls) when a task is in
     * scope. Exercises the harness's textual control-tool fallback — without
     * it, this reply is unrecognised and the task never resolves.
     */
    @SuppressWarnings("unchecked")
    private ACell handleTextCtlLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (messagesCell instanceof AVector) {
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            // Tool result already present → the fallback fired; wind down.
            for (long i = 0; i < messages.count(); i++) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                if (role != null && "tool".equals(role.toString())) {
                    return Maps.of(
                        "role", Strings.create("assistant"),
                        "content", Strings.create("All done."));
                }
            }
            for (long i = 0; i < messages.count(); i++) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
                if (role != null && "user".equals(role.toString()) && content != null
                        && content.toString().contains("[Tasks assigned to you]")) {
                    return Maps.of(
                        "role", Strings.create("assistant"),
                        "content", Strings.create(
                            "complete_task {\"result\": {\"answer\": \"done-via-text\"}}"));
                }
            }
        }
        return Maps.of("role", Strings.create("assistant"),
            "content", Strings.create("(no task)"));
    }

    /** The reason the {@code taskllm} model {@code park-task-test} parks its task with. */
    public static final String PARK_TEST_REASON = "waiting for the report";
    /** What the {@code taskllm} model {@code park-task-test} replies after parking its task. */
    public static final String PARK_TEST_REPLY = "I have parked this and will come back to it.";

    /**
     * Test LLM for task completion: looks for "[Tasks assigned to you]" in user
     * messages, extracts the first job ID, and calls complete_task. After seeing
     * a tool result, returns a text summary. Used for testing the full
     * agent:request → agent:trigger → complete_task pipeline.
     */
    @SuppressWarnings("unchecked")
    private ACell handleTaskLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (!(messagesCell instanceof AVector)) {
            return Maps.of("role", Strings.create("assistant"), "content", Strings.create("(no messages)"));
        }
        AVector<ACell> messages = (AVector<ACell>) messagesCell;
		for (long i = messages.count() - 1; i >= 0; i--) {
			AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
			AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
			if (role != null && "user".equals(role.toString()) && content != null
					&& content.toString().contains("same session followup")) {
				return Maps.of("role", Strings.create("assistant"),
					"content", Strings.create("NEXT_TURN_OK"));
			}
		}

		AString model = RT.ensureString(RT.getIn(input, "model"));

		if (model != null && "strict-schema-test".equals(model.toString())) {
			// Guard: the enforced schema must have been rendered into the task
			// message. First attempt: a non-conforming prose result. After the
			// harness rejects it with schema diagnostics, a conforming object.
			boolean sawSchema = false, sawRejection = false;
			for (long i = 0; i < messages.count(); i++) {
				AString c = RT.ensureString(RT.getIn(messages.get(i), "content"));
				if (c == null) continue;
				if (c.toString().contains("Response schema (enforced")) sawSchema = true;
				if (c.toString().contains("does not conform")) sawRejection = true;
			}
			if (!sawSchema) {
				return Maps.of(
					"role", Strings.create("assistant"),
					"toolCalls", Vectors.of(
						Maps.of("id", "call_no_schema_rendered", "name", "fail_task",
							"arguments", "{\"error\":\"schema not rendered into task context\"}")));
			}
			if (sawRejection) {
				return Maps.of(
					"role", Strings.create("assistant"),
					"toolCalls", Vectors.of(
						Maps.of("id", "call_conforming_complete", "name", "complete_task",
							"arguments", "{\"result\":{\"answer\":42}}")));
			}
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_freestyle_complete", "name", "complete_task",
						"arguments", "{\"result\":\"a freestyle prose answer\"}")));
		}
		if (model != null && "park-task-test".equals(model.toString())) {
			// Parks the task for an hour with a reason, then replies to the
			// conversation once the park's result is in
			for (long i = 0; i < messages.count(); i++) {
				if ("tool".equals(String.valueOf(RT.getIn(messages.get(i), "role")))) {
					return Maps.of("role", Strings.create("assistant"),
						"content", Strings.create(PARK_TEST_REPLY));
				}
			}
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_park_task", "name", "park_task",
						"arguments", "{\"delay\":3600000,\"reason\":\"" + PARK_TEST_REASON + "\"}")));
		}
        // Check if tool results already present — return text summary
        for (long i = 0; i < messages.count(); i++) {
            AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
            if (role != null && "tool".equals(role.toString())) {
                AString toolName = RT.ensureString(RT.getIn(messages.get(i), "name"));
                AString toolContent = RT.ensureString(RT.getIn(messages.get(i), "content"));
                return Maps.of(
                    "role", Strings.create("assistant"),
                    "content", Strings.create("Task completed via " + toolName + ": " + toolContent)
                );
            }
        }

		if (model != null && "parallel-task-complete-test".equals(model.toString())) {
			// Standard llmagent parity fixture: completion and a later write arrive
			// in one provider batch. The write must be paired but never executed.
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of(
						"id", Strings.create("call_complete_task"),
						"name", Strings.create("complete_task"),
						"arguments", Strings.create("{\"result\":{\"answer\":\"done\"}}")),
					Maps.of(
						"id", Strings.create("call_after_complete_task"),
						"name", Strings.create("covia_write"),
						"arguments", Strings.create(
							"{\"path\":\"w/parallel-task-should-not-write\",\"value\":true}"))));
		}
		if (model != null && "parallel-task-fail-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of(
						"id", Strings.create("call_fail_task"),
						"name", Strings.create("fail_task"),
						"arguments", Strings.create("{\"error\":\"failed deliberately\"}")),
					Maps.of(
						"id", Strings.create("call_after_fail_task"),
						"name", Strings.create("covia_write"),
						"arguments", Strings.create(
							"{\"path\":\"w/parallel-fail-task-should-not-write\",\"value\":true}"))));
		}
		if (model != null && "failed-terminal-looking-test".equals(model.toString())) {
			return Maps.of(
				"role", Strings.create("assistant"),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_invalid_complete_task", "name", "complete_task",
						"arguments", "{}"),
					Maps.of("id", "call_after_invalid_complete_task", "name", "test_echo",
						"arguments", "{\"echo\":\"still executes\"}")));
		}
		if (model != null && "no-complete-test".equals(model.toString())) {
			// Text-only reply: never resolves tasks, leaving the queue
			// inspectable by tests.
			return Maps.of(
				"role", Strings.create("assistant"),
				"content", Strings.create("thinking..."));
		}
		if (model != null && "empty-complete-with-text-test".equals(model.toString())) {
			// The LadyByron shape: the answer written as message text, the
			// control call issued empty — the harness honours the text.
			return Maps.of(
				"role", Strings.create("assistant"),
				"content", Strings.create("The full review: a triumph of form over feeling."),
				"toolCalls", Vectors.of(
					Maps.of("id", "call_empty_complete_task", "name", "complete_task",
						"arguments", "{}")));
		}

        // If a task context is present, call complete_task. The in-scope task
        // is read from the framework-populated RequestContext — no jobId arg.
        for (long i = 0; i < messages.count(); i++) {
            AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
            AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
            if (role != null && "user".equals(role.toString()) && content != null) {
                String text = content.toString();
                if (text.contains("[Tasks assigned to you]")) {
                    return Maps.of(
                        "role", Strings.create("assistant"),
                        "toolCalls", Vectors.of(Maps.of(
                            "id", Strings.create("call_ct"),
                            "name", Strings.create("complete_task"),
                            "arguments", Strings.create("{\"result\":{\"answer\":\"done\"}}")
                        ))
                    );
                }
            }
        }

        // No tasks found — return text
        return Maps.of("role", Strings.create("assistant"),
            "content", Strings.create("No tasks to complete"));
    }

    /**
     * Test LLM that exercises workspace tools across multiple tool call rounds
     * within a single agent run:
     * <ol>
     *   <li>Write knowledge to workspace via covia_write</li>
     *   <li>Append to a log via covia_append</li>
     *   <li>Read back the knowledge via covia_read</li>
     *   <li>Return text summary after all tool results received</li>
     * </ol>
     * Tracks progress by counting tool result messages in the conversation.
     */
    @SuppressWarnings("unchecked")
    private ACell handleWorkspaceLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (!(messagesCell instanceof AVector)) {
            return Maps.of("role", Strings.create("assistant"),
                "content", Strings.create("(no messages)"));
        }
        AVector<ACell> messages = (AVector<ACell>) messagesCell;

        // Count tool results after the last user message (current run only)
        int toolResults = 0;
        int lastUserIdx = -1;
        for (long i = messages.count() - 1; i >= 0; i--) {
            AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
            if (role != null && "user".equals(role.toString())) {
                lastUserIdx = (int) i;
                break;
            }
        }
        for (long i = Math.max(0, lastUserIdx); i < messages.count(); i++) {
            AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
            if (role != null && "tool".equals(role.toString())) toolResults++;
        }

        if (toolResults == 0) {
            // Round 1: Write knowledge to workspace
            return Maps.of("role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_w1"),
                    "name", Strings.create("covia_write"),
                    "arguments", Strings.create(
                        "{\"path\":\"w/knowledge/topic\",\"value\":\"lattice technology\"}")
                )));
        } else if (toolResults == 1) {
            // Round 2: Append to event log
            return Maps.of("role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_w2"),
                    "name", Strings.create("covia_append"),
                    "arguments", Strings.create(
                        "{\"path\":\"w/log\",\"value\":\"Learned about lattice technology\"}")
                )));
        } else if (toolResults == 2) {
            // Round 3: Read back the knowledge
            return Maps.of("role", Strings.create("assistant"),
                "toolCalls", Vectors.of(Maps.of(
                    "id", Strings.create("call_w3"),
                    "name", Strings.create("covia_read"),
                    "arguments", Strings.create("{\"path\":\"w/knowledge/topic\"}")
                )));
        } else {
            // Round 4: All tool results received — return text summary
            return Maps.of("role", Strings.create("assistant"),
                "content", Strings.create(
                    "Done. Wrote knowledge, appended to log, and verified by reading back."));
        }
    }

    /**
     * Test LLM that exercises the compact harness tool. First call returns
     * tool calls [test:echo, compact]. After deferred compaction the second
     * call sees a compacted segment and returns text confirming it.
     */
    @SuppressWarnings("unchecked")
    private ACell handleCompactLlm(ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        if (messagesCell instanceof AVector) {
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            // Check for compacted segment marker
            for (long i = 0; i < messages.count(); i++) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
                if (role != null && "assistant".equals(role.toString())
                        && content != null && content.toString().contains("[Compacted:")) {
                    return Maps.of(
                        "role", Strings.create("assistant"),
                        "content", Strings.create("Compact verified. Segment found.")
                    );
                }
            }
        }
        // No segments — first round: call test:echo + compact
        return Maps.of(
            "role", Strings.create("assistant"),
            "toolCalls", Vectors.of(
                Maps.of(
                    "id", Strings.create("call_e1"),
                    "name", Strings.create("test_echo"),
                    "arguments", Strings.create("{\"input\":\"hello\"}")),
                Maps.of(
                    "id", Strings.create("call_c1"),
                    "name", Strings.create("compact"),
                    "arguments", Strings.create("{\"summary\":\"Made an echo call.\"}")))
        );
    }

    /**
     * Test LLM that issues a self-message during its transition. First cycle:
     * sends {@code agent:message} to itself with a fresh session carrying
     * "FOLLOWUP", then returns a plain-text response. Second cycle (triggered
     * by the self-message landing on {@code session.pending}): sees FOLLOWUP
     * in its inbound messages and returns "handled followup".
     *
     * <p>Regression for the virtual-thread run loop — proves that a nested
     * invocation writing to the agent's own lattice during a transition is
     * picked up by the same loop's next iteration without a race.</p>
     */
    @SuppressWarnings("unchecked")
    private ACell handleSelfChatLlm(RequestContext ctx, ACell input) {
        ACell messagesCell = RT.getIn(input, "messages");
        String lastUser = "";
        if (messagesCell instanceof AVector) {
            AVector<ACell> messages = (AVector<ACell>) messagesCell;
            for (long i = messages.count() - 1; i >= 0; i--) {
                AString role = RT.ensureString(RT.getIn(messages.get(i), "role"));
                if (role != null && "user".equals(role.toString())) {
                    AString content = RT.ensureString(RT.getIn(messages.get(i), "content"));
                    if (content != null) lastUser = content.toString();
                    break;
                }
            }
        }

        if (lastUser.contains("FOLLOWUP")) {
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create("handled followup"));
        }

        AString agentId = ctx.getAgentId();
        if (agentId == null) {
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create("no agent in context — cannot self-message"));
        }

        // Mint a fresh session id for the self-message so it doesn't collide
        // with the current session we're transitioning on.
        byte[] sidBytes = new byte[16];
        random.nextBytes(sidBytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : sidBytes) hex.append(String.format("%02x", b));

        AMap<AString, ACell> msgInput = Maps.of(
            Fields.AGENT_ID,   agentId,
            Fields.SESSION_ID, Strings.create(hex.toString()),
            Fields.MESSAGE,    Maps.of(Strings.create("content"), Strings.create("FOLLOWUP")));

        try {
            // agent:message is Job-aware; use invokeOperation, not invokeInternal.
            Job msgJob = engine.jobs().invokeOperation(
                "v/ops/agent/message", msgInput, ctx);
            msgJob.awaitResult(5000);
        } catch (Exception e) {
            return Maps.of(
                "role", Strings.create("assistant"),
                "content", Strings.create("self-message failed: " + e.getMessage()));
        }

        return Maps.of(
            "role", Strings.create("assistant"),
            "content", Strings.create("kicked self-message"));
    }

    /**
     * Holds until the test releases the named {@link TestGate}, then returns
     * {@code result}, or fails with {@code error} when one is given. The test
     * decides exactly when the call finishes, so nothing waits on a clock.
     */
    private ACell handleHold(ACell input) {
        AString gateName = RT.ensureString(RT.getIn(input, "gate"));
        if (gateName == null) throw new InvalidInputException("hold requires a 'gate' name");
        TestGate gate = TEST_GATES.get(gateName.toString());
        if (gate == null) throw new IllegalStateException("Unknown test gate: " + gateName);
        gate.pass();
        AString error = RT.ensureString(RT.getIn(input, Fields.ERROR));
        if (error != null) throw new JobFailedException(error.toString());
        return RT.getIn(input, Fields.RESULT);
    }

    /** The reason {@code failllm} gives for each failure it scripts. */
    public static final String FAILLLM_REASON = "failllm scripted failure: %s";
    /** What {@code failllm}'s {@code long-setup} says: longer than any summary, over several lines. */
    public static final String FAILLLM_LONG = "first line\n\n   " + "x".repeat(5000);

    /**
     * A level-3 LLM that fails the way its {@code model} names, for the
     * agent run loop's failure rules (AGENT_LOOP.md §3.4): {@code setup}
     * ({@code ConfigurationException}), {@code unavailable}, {@code value} (a
     * failure value), {@code content} ({@code InvalidInputException}),
     * {@code context} (as a provider refusing too long a context),
     * {@code bug} ({@code IllegalStateException}), {@code integrity} (an
     * {@code IntegrityException} not yet logged), {@code declined} (a
     * {@code ModelDeclinedException}) or {@code long-setup} (as
     * {@code setup}, saying {@link #FAILLLM_LONG}). A {@code :<gate>} suffix
     * waits at that {@link TestGate} first, so a test can queue more work
     * while the cycle is held. Any other model replies with text.
     */
    private CompletableFuture<ACell> handleFailLlm(ACell input) {
        AString modelCell = RT.ensureString(RT.getIn(input, Fields.MODEL));
        String[] model = (modelCell != null) ? modelCell.toString().split(":", 2) : new String[] {""};
        return CompletableFuture.supplyAsync(() -> {
            if (model.length > 1) {
                TestGate gate = TEST_GATES.get(model[1]);
                if (gate == null) throw new IllegalStateException("Unknown test gate: " + model[1]);
                gate.pass();
            }
            String reason = FAILLLM_REASON.formatted(model[0]);
            return switch (model[0]) {
                case "setup" -> throw new covia.exception.ConfigurationException(reason).recording(LangChainAdapter.PROVIDER_ERROR, null);
                case "unavailable" -> throw new UnavailableException(reason).recording(LangChainAdapter.NO_RESPONSE, null);
                case "value" -> Status.failure(reason);
                case "content" -> throw new InvalidInputException(reason);
                case "context" -> throw new InvalidInputException(covia.adapter.agent.AbstractLLMAdapter.CONTEXT_TOO_LARGE
                    + ": " + reason).recording(LangChainAdapter.PROVIDER_ERROR, Maps.of(Fields.HTTP_STATUS, 400));
                case "bug" -> throw new IllegalStateException(reason);
                case "store" -> throw new convex.core.exceptions.StoreException(reason);
                case "integrity" -> throw new covia.exception.IntegrityException(reason);
                case "declined" -> throw new covia.exception.ModelDeclinedException(reason, "test", model[0], null);
                case "long-setup" -> throw new covia.exception.ConfigurationException(FAILLLM_LONG);
                default -> Maps.of("role", Strings.create("assistant"), "content", Strings.create("ok"));
            };
        }, VIRTUAL_EXECUTOR);
    }

    /** The reason the {@code step} transition gives when its script fails the cycle. */
    public static final String STEP_FAILED = "step scripted failure";

    /**
     * An agent transition for run-loop tests that leaves the conversation to
     * the run loop (it is not {@code FramesOwning}). Its script is the text of
     * the cycle's newest input: the task's input, else the last message the
     * cycle took, else (a task run again after an interruption, its input
     * already shown) the conversation's last user turn. It is read as words in
     * order: {@code hold:<gate>} waits at that
     * {@link TestGate}, then stops if the cycle was cancelled meanwhile;
     * {@code complete} and {@code failtask} resolve the task;
     * {@code park:<ms>} parks it for that many milliseconds when the script is
     * new input (a task brought back with nothing new replies instead); {@code fail},
     * {@code cannot} and {@code bug} fail the cycle as a failure of the work,
     * as one the agent cannot continue from, and as a venue fault; and
     * {@code yield} ends the cycle without a reply. Otherwise it replies with
     * what it saw: {@code {saw: [message text...], input?: task input}}.
     */
    private ACell handleStep(RequestContext ctx, ACell input) {
        AVector<ACell> messages = AgentAdapter.effectiveMessages(input);
        AVector<ACell> saw = Vectors.empty();
        for (long i = 0; i < messages.count(); i++) saw = saw.conj(RT.getIn(messages.get(i), Fields.MESSAGE));
        ACell taskInput = RT.getIn(input, Fields.NEW_INPUT);
        AMap<AString, ACell> seen = Maps.of("saw", saw);
        if (taskInput != null) seen = seen.assoc(Fields.INPUT, taskInput);
        ACell script = (taskInput != null) ? taskInput : (saw.isEmpty() ? null : saw.get(saw.count() - 1));
        if (script == null) {
            AMap<AString, ACell> root = RT.ensureMap(RT.getIn(input, Fields.SESSION, Agent.KEY_FRAMES, CVMLong.ZERO));
            AVector<ACell> turns = (root == null) ? null : covia.adapter.agent.GoalTreeContext.activeConversation(root);
            for (long i = (turns == null) ? -1 : turns.count() - 1; i >= 0 && script == null; i--) {
                if (Agent.ROLE_USER.equals(RT.getIn(turns.get(i), Agent.K_ROLE))) {
                    script = RT.getIn(turns.get(i), Agent.K_CONTENT);
                }
            }
        }
        boolean reply = true;
        boolean fresh = taskInput != null || !saw.isEmpty();
        for (String word : String.valueOf(script).split("\\s+")) {
            if (word.startsWith("hold:")) {
                TestGate gate = TEST_GATES.get(word.substring(5));
                if (gate == null) throw new IllegalStateException("Unknown test gate: " + word.substring(5));
                gate.pass();
                covia.venue.Cancellation cancelled = ctx.getCancellation();
                if (cancelled != null && cancelled.isCancelled()) throw new CancellationException("step cancelled");
                continue;
            }
            if (word.startsWith("park:")) {
                if (fresh) engine.jobs().invokeInternal("v/ops/agent/park-task",
                    Maps.of(Fields.DELAY, CVMLong.create(Long.parseLong(word.substring(5)))), ctx).join();
                continue;
            }
            switch (word) {
                case "complete" -> engine.jobs().invokeInternal("v/ops/agent/complete-task",
                    Maps.of(Fields.RESULT, seen), ctx).join();
                case "failtask" -> engine.jobs().invokeInternal("v/ops/agent/fail-task",
                    Maps.of(Fields.ERROR, Strings.create(STEP_FAILED)), ctx).join();
                case "fail" -> throw new InvalidInputException(STEP_FAILED);
                case "cannot" -> throw new covia.adapter.agent.CannotContinueException(STEP_FAILED, null);
                case "bug" -> throw new IllegalStateException(STEP_FAILED);
                case "yield" -> reply = false;
                default -> {}
            }
        }
        return reply ? Maps.of(Fields.RESPONSE, seen) : Maps.empty();
    }

    private JobFailedException handleError(ACell input) {
        // Always throw an error with the input message
        ACell message = RT.getIn(input, "message");
        if (message == null) {
            throw new InvalidInputException("Error operation requires a 'message' parameter");
        }
        return new JobFailedException(RT.ensureString(message).toString());
    }
    
    private ACell handleRandom(ACell input) {
        // Get length parameter
        ACell lengthCell = RT.getIn(input, "length");
        if (lengthCell == null) {
            throw new InvalidInputException("Random operation requires a 'length' parameter");
        }

        // Parse length
        int length;
        try {
            length = (int)CVMLong.parse(lengthCell).longValue();
            if (length <= 0 || length > 1024) {
                throw new InvalidInputException("Length must be between 1 and 1024");
            }
        } catch (NumberFormatException | NullPointerException e) {
            throw new InvalidInputException("Length must be a valid number");
        }
        
        // Generate random bytes
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        
        // Convert to hex string
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        
        return Maps.of(
            "bytes", Strings.create(hex.toString())
        );
    }
}
