package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.TestAdapter;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Status;

/**
 * Stopping one turn of an agent, or one tool call of a turn, without
 * suspending the agent (AGENT_LOOP.md §2.5.2). The agents run the real
 * runtimes over a model that does what the newest user message says.
 */
public class TurnStopTest {

	private static final long T = 10_000;
	private static final AString REASON = Strings.create("the owner pressed Stop");
	private static final String[] RUNTIMES = {"llmagent", "goaltree"};
	private static final String CANCEL_TURN = "v/ops/agent/cancel-turn";

	/** Never answers, so that only a stop ends the call. */
	private static final String HANG = "hang";
	/** Calls the operation after the space, once, with the JSON after the next one, then repeats its result. */
	private static final String CALL = "call ";
	private static final String NEVER = "v/test/ops/never";
	private static final String HOLD = "v/test/ops/hold";
	private static final AString CALL_ID = Strings.create("the-call");

	private static Engine engine;
	/** The model calls left hanging, by whose agent made them: the tests run side by side. */
	private static final ConcurrentHashMap<AString, BlockingQueue<CompletableFuture<ACell>>> HUNG = new ConcurrentHashMap<>();

	private AString owner;
	private RequestContext ctx;

	/** Does what the newest user message says, and otherwise answers it. */
	private static final class ObedientModel extends AAdapter {
		@Override public String getName() { return "obedient"; }
		@Override public String getDescription() { return "A model that does as it is told"; }
		@Override protected void installAssets() {
			installAsset("obedient/model", Maps.of(Fields.NAME, "Obedient model",
				Fields.OPERATION, Maps.of(Fields.ADAPTER, "obedient:model")));
		}
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			AVector<ACell> messages = RT.ensureVector(RT.getIn(input, Fields.MESSAGES));
			String told = "";
			ACell toolResult = null;
			for (long i = messages.count() - 1; i >= 0; i--) {
				String role = String.valueOf(RT.getIn(messages.get(i), "role"));
				String content = String.valueOf(RT.getIn(messages.get(i), "content"));
				if ("tool".equals(role) && toolResult == null) toolResult = RT.getIn(messages.get(i), "content");
				int hang = content.indexOf(HANG);
				int call = content.indexOf(CALL);
				if ("user".equals(role) && (hang >= 0 || call >= 0 || content.contains("hello"))) {
					told = (call >= 0) ? content.substring(call) : (hang >= 0) ? HANG : content;
					break;
				}
			}
			if (told.startsWith(HANG)) {
				CompletableFuture<ACell> never = new CompletableFuture<>();
				hung(ctx.getExecutionScope().ownerDID()).add(never);
				return never;
			}
			if (told.startsWith(CALL) && toolResult == null) {
				String[] call = told.strip().split(" ", 3);
				return CompletableFuture.completedFuture(Maps.of("role", "assistant", "toolCalls", Vectors.of(
					Maps.of("id", CALL_ID, "name", call[1], "arguments", (call.length > 2) ? call[2] : "{}"))));
			}
			return CompletableFuture.completedFuture(Maps.of("role", "assistant",
				"content", (toolResult == null) ? "answered" : toolResult));
		}
	}

	@BeforeAll
	public static void start() {
		engine = Engine.createTemp(Maps.empty());
		Engine.addDemoAssets(engine);
		engine.registerAdapter(new ObedientModel());
	}

	@AfterAll
	public static void stop() { engine.close(); }

	@BeforeEach
	public void setup(TestInfo info) {
		owner = TestEngine.uniqueDID(info);
		engine.getVenueState().users().ensure(owner);
		ctx = RequestContext.of(owner);
	}

	private Agent create(String agentId, String runtime, boolean recordToolCalls) {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/ops/" + runtime + "/chat", "llmOperation", "v/ops/obedient/model",
			"tools", Vectors.of(NEVER, HOLD, "v/ops/agent/request"), "toolCallTimeoutMs", 3_600_000, "recordToolCalls", recordToolCalls,
			"acceptTasks", true, "caps", Config.UNRESTRICTED)), ctx).awaitResult(T);
		return engine.getVenueState().users().user(owner).agent(agentId);
	}

	private Job chat(Agent agent, String message, ACell session) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.MESSAGE, message);
		return engine.jobs().invokeOperation("v/ops/agent/chat",
			(session == null) ? input : input.assoc(Fields.SESSION_ID, session), ctx);
	}

	private Job request(Agent agent, String ask) {
		return engine.jobs().invokeOperation("v/ops/agent/request",
			Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.INPUT, ask), ctx);
	}

	private static ACell session(Job ask) {
		TestEngine.awaitJob(ask, j -> j.getData().get(Fields.SESSION_ID) != null, T, () -> "a session");
		return ask.getData().get(Fields.SESSION_ID);
	}

	private ACell cancelTurn(Agent agent, ACell session, AString toolCallId) {
		AMap<AString, ACell> input = Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.SESSION_ID, session, Fields.REASON, REASON);
		if (toolCallId != null) input = input.assoc(Fields.TOOL_CALL_ID, toolCallId);
		return RT.getIn(engine.jobs().invokeOperation(CANCEL_TURN, input, ctx).awaitResult(T), Fields.CANCELLED);
	}

	private static BlockingQueue<CompletableFuture<ACell>> hung(AString owner) {
		return HUNG.computeIfAbsent(owner, k -> new LinkedBlockingQueue<>());
	}

	private CompletableFuture<ACell> hungModelCall() throws InterruptedException {
		CompletableFuture<ACell> call = hung(owner).poll(T, TimeUnit.MILLISECONDS);
		assertNotNull(call, "the model is called");
		return call;
	}

	private static void assertEnded(CompletableFuture<ACell> modelCall) {
		assertThrows(CancellationException.class, () -> modelCall.get(T, TimeUnit.MILLISECONDS), "the model call is ended");
	}

	private static void assertCancelled(Job job) {
		assertThrows(JobFailedException.class, () -> job.awaitResult(T));
		assertEquals(Status.CANCELLED, job.getStatus(), job.getErrorMessage());
		assertEquals(REASON, job.getData().get(Fields.ERROR));
	}

	/** The owner's jobs of operation {@code op}. */
	private List<AMap<AString, ACell>> jobsOf(String op) {
		List<AMap<AString, ACell>> found = new ArrayList<>();
		for (ACell job : engine.jobs().getJobs(ctx).values()) {
			if (op.equals(String.valueOf(RT.getIn(job, Fields.OP)))) found.add(RT.ensureMap(job));
		}
		return found;
	}

	@Test
	public void cancellingATurnEndsItsModelCallAndTheNextSessionRuns() throws Exception {
		for (String runtime : RUNTIMES) {
			Agent agent = create("model-" + runtime, runtime, false);
			try (AgentWatch watch = AgentWatch.open(engine, owner, agent.getAgentId())) {
				Job a = chat(agent, HANG, null);
				CompletableFuture<ACell> modelCall = hungModelCall();
				Job b = chat(agent, "hello", null);

				assertEquals(CVMBool.TRUE, cancelTurn(agent, session(a), null));
				assertEnded(modelCall);
				assertCancelled(a);
				b.awaitResult(T);

				AgentEvents.Event end = watch.awaitCycles(1);
				assertEquals(CVMBool.TRUE, end.data().get(Fields.CANCELLED));
				assertEquals(REASON, end.data().get(Fields.ERROR));
				ACell entry = agent.getTimeline().get(0);
				assertEquals(REASON, RT.getIn(entry, Fields.RESULT));
				assertEquals(CVMBool.TRUE, RT.getIn(entry, Fields.CANCELLED));

				// The session goes on
				chat(agent, "hello again", session(a)).awaitResult(T);
				assertNull(agent.getError());
				assertFalse(watch.events().stream().anyMatch(e -> Agent.SUSPENDED.equals(e.data().get(Fields.STATUS))));
			}
		}
	}

	/** Over real HTTP, the provider sees its connection close. */
	@Test
	public void cancellingATurnClosesItsConnectionToTheProvider() throws Exception {
		CountDownLatch asked = new CountDownLatch(1);
		CountDownLatch closed = new CountDownLatch(1);
		try (ServerSocket provider = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
			Thread.ofVirtual().start(() -> {
				try (Socket connection = provider.accept()) {
					InputStream in = connection.getInputStream();
					if (in.read() >= 0) asked.countDown();
					in.transferTo(OutputStream.nullOutputStream()); // until the other end closes
				} catch (IOException reset) {
					// Closed all the same
				}
				closed.countDown();
			});
			// The venue may dial any address
			ctx = engine.venueContext();
			owner = ctx.getUserDID();
			engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "over-http", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/ops/langchain/openai", Fields.MODEL, "stub-model",
				"apiKey", "test-key", Fields.URL, "http://127.0.0.1:" + provider.getLocalPort() + "/v1")), ctx).awaitResult(T);
			Agent agent = engine.getVenueState().users().user(owner).agent("over-http");
			Job chat = chat(agent, "hello", null);
			assertTrue(asked.await(T, TimeUnit.MILLISECONDS), "the provider is asked");
			assertEquals(CVMBool.TRUE, cancelTurn(agent, session(chat), null));
			assertTrue(closed.await(T, TimeUnit.MILLISECONDS), "the connection is closed");
			assertCancelled(chat);
		}
	}

	@Test
	public void cancellingATurnEndsItsToolCall() throws Exception {
		Agent agent = create("tool", "llmagent", true);
		try (TestAdapter.TestGate gate = TestAdapter.createGate("turn-stop-tool")) {
			Job chat = chat(agent, CALL + HOLD + " {\"gate\":\"turn-stop-tool\"}", null);
			assertTrue(gate.awaitEntered(T, TimeUnit.MILLISECONDS), "the tool call is running");
			assertEquals(CVMBool.TRUE, cancelTurn(agent, session(chat), null));
			assertCancelled(chat);
			AMap<AString, ACell> call = jobsOf(HOLD).get(0);
			assertEquals(Status.CANCELLED, call.get(Fields.STATUS));
			assertEquals(REASON, call.get(Fields.ERROR));
			// The conversation is whole, so the session goes on
			chat(agent, "hello", session(chat)).awaitResult(T);
		}
	}

	@Test
	public void cancellingARequestsTurnCancelsTheRequest() throws Exception {
		Agent agent = create("request", "goaltree", false);
		Job request = request(agent, HANG);
		CompletableFuture<ACell> modelCall = hungModelCall();
		assertEquals(CVMBool.TRUE, cancelTurn(agent, session(request), null));
		assertEnded(modelCall);
		assertCancelled(request);
		assertEquals(0, agent.getTasks().count(), "the task is not presented again");
		chat(agent, "hello", null).awaitResult(T);
	}

	/** Cancelling the Job of a chat or a request stops the turn answering it, as it does for an external agent. */
	@Test
	public void cancellingTheJobATurnAnswersStopsTheTurn() throws Exception {
		Agent agent = create("job", "llmagent", false);
		for (Job ask : new Job[] {chat(agent, HANG, null), request(agent, HANG)}) {
			CompletableFuture<ACell> modelCall = hungModelCall();
			engine.jobs().cancelJob(ask.getID(), ctx, REASON.toString());
			assertEnded(modelCall);
			assertCancelled(ask);
		}
		chat(agent, "hello", null).awaitResult(T);
	}

	@Test
	public void aCancelledChatStillQueuedIsWithdrawn() throws Exception {
		Agent agent = create("queued", "llmagent", false);
		Job first = chat(agent, HANG, null);
		CompletableFuture<ACell> modelCall = hungModelCall();
		Job second = chat(agent, HANG, session(first));
		Job third = chat(agent, "hello", session(first));
		engine.jobs().cancelJob(second.getID(), ctx, REASON.toString());
		assertCancelled(second);
		assertFalse(modelCall.isDone(), "the running turn is another chat's");
		assertEquals(1, agent.session(Blob.parse(session(first).toString())).pending().count());
		engine.jobs().cancelJob(first.getID(), ctx, REASON.toString());
		third.awaitResult(T);
	}

	/** A turn waiting on another agent stops that agent's turn too. */
	@Test
	public void cancellingATurnStopsTheTurnItIsWaitingOn() throws Exception {
		Agent worker = create("worker", "llmagent", false);
		Agent manager = create("manager", "llmagent", false);
		Job chat = chat(manager, CALL + "v/ops/agent/request {\"agentId\":\"worker\",\"input\":\"" + HANG + "\"}", null);
		CompletableFuture<ACell> workersModelCall = hungModelCall();
		assertEquals(CVMBool.TRUE, cancelTurn(manager, session(chat), null));
		assertCancelled(chat);
		assertEnded(workersModelCall);
		AgentWatch.awaitIdle(engine, owner, worker);
		assertEquals(0, worker.getTasks().count());
		assertNull(worker.getError());
	}

	@Test
	public void stoppingOneToolCallLetsTheTurnCarryOn() throws Exception {
		for (boolean recorded : new boolean[] {false, true}) {
			int before = jobsOf(HOLD).size();
			String gateName = "one-call-" + recorded;
			Agent agent = create(gateName, "llmagent", recorded);
			try (AgentWatch watch = AgentWatch.open(engine, owner, agent.getAgentId());
					TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
				Job chat = chat(agent, CALL + HOLD + " {\"gate\":\"" + gateName + "\"}", null);
				assertTrue(gate.awaitEntered(T, TimeUnit.MILLISECONDS), "the operation is running");
				assertEquals(CVMBool.FALSE, cancelTurn(agent, session(chat), Strings.create("another-call")));
				assertEquals(CVMBool.TRUE, cancelTurn(agent, session(chat), CALL_ID));

				String told = AbstractLLMAdapter.TOOL_STOPPED.formatted(HOLD, ": " + REASON);
				assertEquals(told, String.valueOf(RT.getIn(chat.awaitResult(T), Fields.RESPONSE)), "the model is told");
				AgentEvents.Event result = watch.awaitEvent("the call's result", e -> AgentEvents.TOOL_RESULT.equals(e.type()));
				assertEquals(told, String.valueOf(RT.getIn(result.data(), Fields.DETAIL, Fields.RESULT)));

				List<AMap<AString, ACell>> calls = jobsOf(HOLD);
				assertEquals(before + 1, calls.size(), "the stopped call is recorded, once");
				for (AMap<AString, ACell> call : calls) {
					assertEquals(Status.CANCELLED, call.get(Fields.STATUS));
					assertEquals(REASON, call.get(Fields.ERROR));
				}
				assertEquals(CVMBool.FALSE, cancelTurn(agent, session(chat), CALL_ID), "it has returned");
			}
		}
	}

	/** A call past its time limit runs on for its outcome's sake, which a stopped turn no longer wants. */
	@Test
	public void aCallThatOutlastedItsLimitEndsWithItsTurn() throws Exception {
		Agent agent = create("outlasting", "llmagent", false);
		Job chat = chat(agent, HANG, null);
		hungModelCall();
		AtomicReference<Job> call = new AtomicReference<>();
		engine.jobs().invokeInternal(Strings.create(NEVER), Maps.empty(), ctx, call::set);
		Job mirror = engine.jobs().mirror(call.get());
		ACell claim = RT.getIn(agent.getRecord(), Agent.KEY_IN_CYCLE, Strings.create("epoch"));
		((AgentAdapter) engine.getAdapter("agent")).trackCall(owner, agent.getAgentId(),
			Blob.parse(session(chat).toString()), null, mirror, null, claim);
		assertEquals(1, agent.getPending().count());

		assertEquals(CVMBool.TRUE, cancelTurn(agent, session(chat), null));
		assertCancelled(mirror);
		assertCancelled(chat);
		assertEquals(0, agent.getPending().count(), "nothing is left to deliver");
	}

	/** #728: a chat whose message is in the conversation is never presented again, so it is settled. */
	@Test
	public void aChatASuspensionStopsFailsEvenWhenTheAgentIsResumedAtOnce() throws Exception {
		Agent agent = create("suspended", "llmagent", false);
		for (int i = 0; i < 20; i++) {
			Job chat = chat(agent, HANG, null);
			CompletableFuture<ACell> modelCall = hungModelCall();
			Job suspend = engine.jobs().invokeOperation("v/ops/agent/suspend",
				Maps.of(Fields.AGENT_ID, agent.getAgentId(), Fields.REASON, REASON), ctx);
			suspend.awaitResult(T);
			engine.jobs().invokeOperation("v/ops/agent/resume", Maps.of(Fields.AGENT_ID, agent.getAgentId()), ctx).awaitResult(T);
			assertEnded(modelCall);
			assertThrows(JobFailedException.class, () -> chat.awaitResult(T));
			assertEquals(Status.FAILED, chat.getStatus());
			assertTrue(chat.getErrorMessage().endsWith(REASON.toString()), chat.getErrorMessage());
		}
	}

	/** A run's future completes before the run has quite ended, and the next may start in between. */
	@Test
	public void aRunEndingAsTheNextStartsLeavesItStoppable() throws Exception {
		Agent agent = create("overlapping", "llmagent", false);
		chat(agent, HANG, null);
		CompletableFuture<ACell> first = hungModelCall();
		AtomicReference<Thread> ending = new AtomicReference<>();
		// Runs on the ending run's own thread, before it finishes
		CompletableFuture<Job> next = ((AgentAdapter) engine.getAdapter("agent")).wakeAgent(owner, agent.getAgentId(), true)
			.thenApply(ended -> {
				ending.set(Thread.currentThread());
				return chat(agent, HANG, null);
			});
		CompletableFuture<CompletableFuture<ACell>> second = next.thenApply(chat -> {
			try {
				return hungModelCall();
			} catch (InterruptedException e) {
				throw new IllegalStateException(e);
			}
		});

		first.complete(Maps.of("role", "assistant", "content", "done"));
		CompletableFuture<ACell> running = second.get(T, TimeUnit.MILLISECONDS);
		assertTrue(ending.get().join(java.time.Duration.ofMillis(T)), "the first run has ended");
		assertEquals(CVMBool.TRUE, cancelTurn(agent, session(next.join()), null));
		assertEnded(running);
	}

	@Test
	public void stoppingAnIdleSessionChangesNothing() {
		Agent agent = create("idle", "llmagent", false);
		Job chat = chat(agent, "hello", null);
		chat.awaitResult(T);
		AgentWatch.awaitIdle(engine, owner, agent);
		ACell before = agent.getRecord();
		assertEquals(CVMBool.FALSE, cancelTurn(agent, session(chat), null));
		assertEquals(before, agent.getRecord());
	}

	@Test
	public void onlyWhoMayManageTheAgentStopsItsTurn() throws Exception {
		Agent agent = create("private", "llmagent", false);
		Job chat = chat(agent, HANG, null);
		CompletableFuture<ACell> modelCall = hungModelCall();
		RequestContext stranger = RequestContext.of(TestEngine.uniqueDID("turn-stop-stranger"));
		engine.getVenueState().users().ensure(stranger.getUserDID());
		Job refused = engine.jobs().invokeOperation(CANCEL_TURN,
			Maps.of(Fields.AGENT_ID, owner + "/g/private", Fields.SESSION_ID, session(chat)), stranger);
		assertThrows(JobFailedException.class, () -> refused.awaitResult(T));
		assertEquals(Status.FAILED, refused.getStatus());
		assertFalse(modelCall.isDone());
		assertFalse(chat.isFinished());
		assertEquals(CVMBool.TRUE, cancelTurn(agent, session(chat), null));
		assertCancelled(chat);
	}
}
