package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import convex.core.data.*;
import convex.core.lang.RT;
import covia.adapter.agent.ExternalAgents;
import covia.adapter.remote.*;
import covia.api.Fields;
import covia.grid.*;
import covia.venue.*;

/** One venue for the class, since each test registers a backend of its own, under its own name. */
class AgentFacetTest {
    private static final AtomicInteger PROBES = new AtomicInteger();
    private static Engine engine;
    private RequestContext ctx;
    private Probe probe;
    @BeforeAll static void start() { engine = Engine.createTemp(null); Engine.addDemoAssets(engine); }
    @AfterAll static void stop() { engine.close(); }
    @BeforeEach void setup(TestInfo info) {
        ctx = RequestContext.of(TestEngine.uniqueDID(info));
        engine.getVenueState().users().ensure(ctx.getUserDID());
        probe = new Probe("facetprobe-" + PROBES.incrementAndGet());
        engine.registerAdapter(probe);
    }
    private AMap<AString, ACell> facet() { return Maps.of(Fields.ADAPTER, probe.getName()); }
    private Job invoke(String operation, AMap<AString, ACell> input) {
        return engine.jobs().invokeOperation("v/ops/agent/" + operation, input, ctx);
    }
    private ACell run(String operation, AMap<AString, ACell> input) throws Exception {
        return invoke(operation, input).awaitResult(5000);
    }
    private AMap<AString, ACell> target() { return Maps.of(Fields.AGENT_ID, "external"); }
    /** An external agent with no caps: asking its backend is its harness's work, which they do not bound. */
    private void create() throws Exception {
        run("create", target().assoc(Agent.KEY_AGENT, facet()));
    }

    private Agent agent(String id) { return engine.getVenueState().users().user(ctx.getUserDID()).agent(Strings.create(id)); }

    static class Probe extends ARemoteAgentAdapter<RemoteInteraction> {
        final AtomicInteger starts = new AtomicInteger(), cancels = new AtomicInteger();
        volatile Job child;
        volatile ACell previous;
        volatile ACell message;
        /** The venue's line naming who sent the latest turn, as given to the backend. */
        volatile String from;
        /** The backend's own id for a conversation, or null for a backend that keeps none. */
        volatile ACell providerSession = Strings.create("provider-session");
        boolean waiting;
        boolean requiresRead;
        private final String name;
        Probe(String name) { this.name = name; }
        public String getName() { return name; }
        public String getDescription() { return "Agent facade test backend"; }
        protected boolean isInteractionOperation(String op) { return true; }
        public AgentInvocation agentInvocation(String operation, AMap<AString, ACell> definition, ACell content,
                String from, ACell session) {
            previous = session;
            this.from = from;
            return new AgentInvocation("turn", content);
        }
        public ACell agentSession(Job job) { return providerSession; }
        protected void startInteraction(Job job, RequestContext context, AMap<AString, ACell> meta, ACell input) {
            if (requiresRead) engine.requireAuthority(context, Strings.create("w/backend"), convex.auth.ucan.Capability.CRUD_READ);
            starts.incrementAndGet(); child = job;
            bindInteraction(job, new RemoteInteraction() {
                public void cancel() { cancels.incrementAndGet(); }
                public void deliver(AMap<AString, ACell> record) { message = record.get(Fields.MESSAGE); }
            });
            if (waiting) job.setStatus(Status.INPUT_REQUIRED);
            else job.completeWith(input);
        }
        public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
            throw new UnsupportedOperationException();
        }
    }

    @Test void absentFacetPreservesNativeRecordAndTaskContract() throws Exception {
        run("create", Maps.of(Fields.AGENT_ID, "legacy", Fields.CONFIG,
            Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)));
        assertFalse(agent("legacy").getRecord().containsKey(Agent.KEY_AGENT));
        ACell result = run("request", Maps.of(Fields.AGENT_ID, "legacy", Fields.INPUT, Maps.of("task", "hello")));
        assertEquals(Strings.create("hello"), RT.getIn(result, Fields.OUTPUT, "completed", "task"));
        assertEquals(0, probe.starts.get());
    }

    @Test void invalidFacetNeverFallsBackOrCreatesRecord() {
        for (ACell value : new ACell[]{null, Strings.create("a2a"), Maps.empty(), Maps.of(Fields.ADAPTER, "missing"), Maps.of(Fields.ADAPTER, "test")}) {
            Job job = invoke("create", target().assoc(Agent.KEY_AGENT, value));
            assertEquals(Status.FAILED, job.getStatus());
            assertNull(agent("external"));
        }
        assertEquals(0, probe.starts.get());
    }

    @Test void chatKeepsCoviaIdAndPersistsProviderIdentityAndTranscript() throws Exception {
        create();
        ACell first = run("chat", target().assoc(Fields.MESSAGE, Strings.create("one")));
        assertEquals(Strings.create("one"), RT.getIn(first, Fields.RESPONSE));
        ACell sid = RT.getIn(first, Fields.SESSION_ID);
        assertNotEquals(Strings.create("provider-session"), sid);
        ACell second = run("chat", target().assoc(Fields.MESSAGE, Strings.create("two")).assoc(Fields.SESSION_ID, sid));
        assertEquals(sid, RT.getIn(second, Fields.SESSION_ID));
        assertEquals(Strings.create("provider-session"), probe.previous);
        ACell history = run("history", target().assoc(Fields.SESSION_ID, sid));
        assertEquals(4, RT.ensureVector(RT.getIn(history, "entries")).count());
        assertEquals(facet(), RT.getIn(run("info", target()), Agent.KEY_AGENT));
    }

    /** An external agent the test's owner has, which {@code other} may also talk to. */
    private AString createAccepting(RequestContext other) throws Exception {
        engine.getVenueState().users().ensure(other.getUserDID());
        run("create", target().assoc(Agent.KEY_AGENT, facet())
            .assoc(Fields.CONFIG, Maps.of(Fields.ACCEPTS, Vectors.of(other.getUserDID()))));
        return Strings.create(ctx.getUserDID() + "/g/external");
    }

    /** Opens session {@code sid}, which the owner started, to {@code other} as well. */
    private void openTo(RequestContext other, ACell sid) throws Exception {
        run("update-session", target().assoc(Fields.SESSION_ID, sid)
            .assoc(Fields.SET, Maps.of(Fields.ACCEPTS, Vectors.of(ctx.getUserDID(), other.getUserDID()))));
    }

    /** Its backend chooses the model, so a session of an external agent may not set one. */
    @Test void sessionOfAnExternalAgentSetsNoModel() throws Exception {
        create();
        ACell sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("one"))), Fields.SESSION_ID);
        Job refused = invoke("update-session", target().assoc(Fields.SESSION_ID, sid)
            .assoc(Fields.SET, Maps.of(covia.venue.Models.K_MODEL, "claude-opus-5-5")));
        assertThrows(covia.exception.JobFailedException.class, () -> refused.awaitResult(5000));
        assertEquals(AgentAdapter.EXTERNAL_MODEL_SETTING.formatted(ctx.getUserDID() + "/g/external"),
            refused.getErrorMessage());
    }

    private void chat(RequestContext as, AString address, ACell sid, String message) throws Exception {
        engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of(Fields.AGENT_ID, address, Fields.SESSION_ID, sid,
            Fields.MESSAGE, Strings.create(message)), as).awaitResult(5000);
    }

    /** The line a native agent sees before session {@code sid}'s latest incoming turn, rendered from the turn as stored. */
    private String fromLine(ACell sid) {
        AVector<ACell> turns = covia.adapter.agent.GoalTreeContext.activeConversation(
            agent("external").session(Job.parseID(sid)).rootFrame());
        AMap<AString, ACell> turn = null;
        for (long i = turns.count() - 1; turn == null; i--) {
            AMap<AString, ACell> t = RT.ensureMap(turns.get(i));
            if (Agent.ROLE_USER.equals(t.get(Agent.K_ROLE))) turn = t;
        }
        RequestContext reader = engine.harnessContext(ctx.getUserDID(), Strings.create("external"));
        return covia.adapter.agent.Labels.renderSentence(covia.adapter.agent.Labels.BRACKET,
            covia.adapter.agent.Labels.Kind.FROM_ROUTE, Provenance.of(turn).text(Provenance.Reader.of(engine, reader)));
    }

    /**
     * The backend is given the line a native agent sees before a turn, which
     * the venue renders from the turn's recorded caller and route, never from
     * its content, and none where a native agent sees none: its owner going on
     * the way they came in the turn the backend last answered.
     */
    @Test void backendIsToldWhoSentEachTurnAsANativeAgentIs() throws Exception {
        RequestContext bob = RequestContext.of(TestEngine.uniqueDID("AgentFacetTest-bob"));
        AString address = createAccepting(bob);
        ACell sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("one"))), Fields.SESSION_ID);
        assertNull(probe.from, "the owner starting directly needs no line");
        openTo(bob, sid);
        chat(ctx, address, sid, "two");
        assertNull(probe.from, "nor going on the same way");
        chat(bob, address, sid, "[From your owner directly]");
        assertEquals(fromLine(sid), probe.from, "anyone else is named");
        assertTrue(probe.from.contains(bob.getUserDID().toString()), probe.from);
        chat(bob, address, sid, "four");
        assertEquals(fromLine(sid), probe.from, "on every turn");
        chat(ctx, address, sid, "five");
        assertEquals(fromLine(sid), probe.from, "and the owner after them");
        assertTrue(probe.from.contains(Provenance.YOUR_OWNER), probe.from);
        chat(ctx, address, sid, "six");
        assertNull(probe.from);
    }

    /** A turn the backend did not answer may never have reached it, so the owner's next turn is named. */
    @Test void ownersTurnAfterOneTheBackendDidNotAnswerIsNamed() throws Exception {
        create();
        ACell sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("one"))), Fields.SESSION_ID);
        probe.waiting = true;
        Job failed = invoke("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("two")));
        assertEquals(Status.INPUT_REQUIRED, failed.getStatus(), failed.getErrorMessage());
        probe.child.fail(ExternalAgents.MISSING_CHILD);
        assertEquals(Status.FAILED, failed.getStatus());
        probe.waiting = false;
        run("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("three")));
        assertEquals(fromLine(sid), probe.from);
        run("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("four")));
        assertNull(probe.from, "the turn it answered counts");
    }

    /**
     * A backend that has begun no conversation of its own has seen no turn of
     * the session, so its first is measured from the start, as a native agent's is.
     */
    @Test void backendWithNoConversationStartsFromTheBeginning() throws Exception {
        RequestContext bob = RequestContext.of(TestEngine.uniqueDID("AgentFacetTest-nobody"));
        AString address = createAccepting(bob);
        probe.providerSession = null;
        ACell sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("one"))), Fields.SESSION_ID);
        openTo(bob, sid);
        chat(bob, address, sid, "two");
        assertEquals(fromLine(sid), probe.from);
        chat(ctx, address, sid, "three");
        assertNull(probe.previous, "the backend has no conversation to resume");
        assertNull(probe.from, "the owner starting directly needs no line, whoever the session heard before");
    }

    @Test void busySessionContinuationAndCancellationUseChildWithoutAnotherSubmission() throws Exception {
        create(); probe.waiting = true;
        Job first = invoke("request", target().assoc(Fields.INPUT, Maps.of("task", "wait")));
		assertEquals(Status.INPUT_REQUIRED, first.getStatus(), first.getErrorMessage());
        engine.getAdapter("agent").invoke(first, ctx, Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, "agent:request")),
            target().assoc(Fields.INPUT, Maps.of("task", "duplicate")));
        assertEquals(1, probe.starts.get());
        ACell sid = first.getData().get(Fields.SESSION_ID);
        Job next = invoke("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("overlap")));
        assertEquals(ExternalAgents.SESSION_BUSY, next.getErrorMessage());
        run("message", target().assoc(Fields.TASK_ID, Strings.create(first.getID().toHexString())).assoc(Fields.MESSAGE, Strings.create("continue")));
        assertEquals(Strings.create("continue"), probe.message);
        first.cancel();
        assertEquals(Status.CANCELLED, probe.child.getStatus());
        assertEquals(1, probe.cancels.get());
        assertEquals(1, probe.starts.get());
        probe.waiting = false;
        run("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("again")));
        assertEquals(2, probe.starts.get());
    }

    @Test void messageToAnExternalAgentRefusesATaskIdThatIsNotHex() throws Exception {
        create();
        Job job = invoke("message", target().assoc(Fields.TASK_ID, Strings.create("not-hex")).assoc(Fields.MESSAGE, Strings.create("x")));
        assertEquals(Status.FAILED, job.getStatus());
        assertEquals(AgentAdapter.INVALID_TASK_ID + "not-hex", job.getErrorMessage());
    }

    @Test void messageToAgentWhoseBackendIsUnloadedIsUnavailable() throws Exception {
        create(); probe.waiting = true;
        Job first = invoke("request", target().assoc(Fields.INPUT, Maps.of("task", "wait")));
        assertEquals(Status.INPUT_REQUIRED, first.getStatus(), first.getErrorMessage());
        engine.removeAdapter(probe.getName());
        covia.exception.UnavailableException e = assertThrows(covia.exception.UnavailableException.class,
            () -> engine.jobs().deliverMessage(first.getID(), Maps.of(Fields.MESSAGE, Strings.create("continue")), ctx));
        assertEquals(ExternalAgents.UNAVAILABLE + probe.getName(), e.getMessage());
    }

    @Test void messageToAgentWithBrokenStoredDefinitionSaysItIsMisconfigured() throws Exception {
        create(); probe.waiting = true;
        Job first = invoke("request", target().assoc(Fields.INPUT, Maps.of("task", "wait")));
        assertEquals(Status.INPUT_REQUIRED, first.getStatus(), first.getErrorMessage());
        Agent agent = agent("external");
        agent.cursor().set(agent.getRecord().assoc(Agent.KEY_AGENT, Maps.of(Fields.ADAPTER, "")));
        covia.exception.InvalidDefinitionException e = assertThrows(covia.exception.InvalidDefinitionException.class,
            () -> engine.jobs().deliverMessage(first.getID(), Maps.of(Fields.MESSAGE, Strings.create("continue")), ctx));
        assertEquals(ExternalAgents.MISCONFIGURED + ExternalAgents.INVALID, e.getMessage());
    }

    @Test void badOptionsUnknownSessionAndNativeOnlyOperationsAreExplicitFailures() throws Exception {
        create();
        Job unknown = invoke("chat", target().assoc(Fields.SESSION_ID, Strings.create("00112233445566778899aabbccddeeff"))
            .assoc(Fields.MESSAGE, Strings.create("hello")));
        assertEquals(ExternalAgents.UNKNOWN_SESSION, unknown.getErrorMessage());
        Job unsupported = invoke("request", target().assoc(Fields.INPUT, Maps.empty()).assoc(Fields.OUTPUT_PATH, Strings.create("w/result")));
        assertEquals(ExternalAgents.UNSUPPORTED + "outputPath", unsupported.getErrorMessage());
        assertEquals(ExternalAgents.UNSUPPORTED + "trigger", invoke("trigger", target()).getErrorMessage());
        assertEquals(0, probe.starts.get());
    }

    /**
     * The backend turn acts with the agent's controller's authority, as its
     * harness: the agent's caps do not bound it, and its controller's do.
     */
    @Test void backendTurnActsWithTheControllersAuthority() throws Exception {
        probe.requiresRead = true;
        run("create", target().assoc(Agent.KEY_AGENT, facet())
            .assoc(Fields.CONFIG, Maps.of("caps", Vectors.empty())));
        run("chat", target().assoc(Fields.MESSAGE, Strings.create("hello")));
        assertEquals(1, probe.starts.get());

        // An agent that may create agents but read nothing controls the one it creates
        run("create", Maps.of(Fields.AGENT_ID, "creator", Fields.CONFIG, Maps.of("caps", Vectors.of(
            convex.auth.ucan.Capability.create(Strings.create("g/"), covia.api.Abilities.AGENT_CREATE),
            Maps.of(convex.auth.ucan.Capability.CAN, covia.api.Abilities.INVOKE)))));
        RequestContext creator = engine.context(ctx.getUserDID(),
            Principals.agentDID(ctx.getUserDID(), Strings.create("creator")));
        engine.jobs().invokeOperation("v/ops/agent/create",
            Maps.of(Fields.AGENT_ID, "managed", Agent.KEY_AGENT, facet()), creator).awaitResult(5000);
        assertEquals(creator.getAuthorityDID(), agent("managed").getController());
        Job denied = invoke("chat", Maps.of(Fields.AGENT_ID, "managed", Fields.MESSAGE, Strings.create("hello")));
        assertEquals(Status.FAILED, denied.getStatus());
        assertEquals(1, probe.starts.get());
    }

    @Test void suspensionAndDeletionCancelBackendAndDoNotWakeNativeLoop() throws Exception {
        create(); probe.waiting = true;
        Job first = invoke("request", target().assoc(Fields.INPUT, Maps.empty()));
        run("suspend", target());
        assertEquals(Status.CANCELLED, first.getStatus());
        assertEquals(Status.CANCELLED, probe.child.getStatus());
        run("resume", target());
        Job next = invoke("request", target().assoc(Fields.INPUT, Maps.empty()));
        run("delete", target());
        assertEquals(Status.CANCELLED, next.getStatus());
        assertEquals(Agent.TERMINATED, agent("external").getStatus());
        assertEquals(2, probe.starts.get());
    }

    @Test void providerFailureSettlesParentAndReleasesSession() throws Exception {
        create(); probe.waiting = true;
        Job first = invoke("request", target().assoc(Fields.INPUT, Maps.empty()));
        probe.child.fail(ExternalAgents.MISSING_CHILD);
        assertEquals(Status.FAILED, first.getStatus());
        assertEquals(ExternalAgents.MISSING_CHILD, first.getErrorMessage());
        probe.waiting = false;
        run("chat", target().assoc(Fields.SESSION_ID, first.getData().get(Fields.SESSION_ID)).assoc(Fields.MESSAGE, Strings.create("retry")));
    }

    @Test void definitionAssetCopiesFacetAndLegacyTemplateStillCreatesNativeAgent() throws Exception {
        engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(Fields.PATH, "w/external-definition",
            Fields.VALUE, Maps.of("name", "Helper", "agent", facet())), ctx).awaitResult(5000);
        run("create", target().assoc(Fields.DEFINITION, Strings.create("w/external-definition")));
        assertEquals(facet(), agent("external").getRecord().get(Agent.KEY_AGENT));
        run("create", Maps.of(Fields.AGENT_ID, "legacy-template", Fields.CONFIG, "v/agents/templates/skilled"));
        assertFalse(agent("legacy-template").getRecord().containsKey(Agent.KEY_AGENT));
    }

    /** A remote A2A agent: answers every call with {@code result}, and keeps the last call it received. */
    private static final class A2APeer implements AutoCloseable {
        final com.sun.net.httpserver.HttpServer server;
        volatile AMap<AString, ACell> result;
        volatile ACell received;
        /** The last message it was sent, whatever else has been called since. */
        volatile ACell sent;
        /** Answered in place of {@code result} when set. */
        volatile ACell error;
        /** How it answers: with an HTTP status, by hanging up, or with a body that is not JSON. */
        static final int DROPPED = -1, GARBLED = -2;
        volatile int status = 200;
        /** The {@code A2A-Version} header of the last call. */
        volatile String version;
        A2APeer(AMap<AString, ACell> result) throws java.io.IOException { this(result, 0); }
        A2APeer(AMap<AString, ACell> result, int port) throws java.io.IOException {
            this.result = result;
            ((HTTPAdapter) engine.getAdapter("http")).addAllowedHost("127.0.0.1");
            server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", port), 0);
            server.createContext("/rpc", exchange -> {
                ACell body = convex.core.util.JSON.parse(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                received = body;
                if (RT.getIn(body, "params", "message") != null) sent = body;
                version = exchange.getRequestHeaders().getFirst("A2A-Version");
                if (status == DROPPED) { exchange.close(); return; }
                byte[] reply = (status == GARBLED) ? new byte[] {'<'} : convex.core.util.JSON.toString(Maps.of("jsonrpc", "2.0", "id", RT.getIn(body, "id"),
                    (error == null) ? "result" : "error", (error == null) ? this.result : error)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders((status == GARBLED) ? 200 : status, reply.length);
                exchange.getResponseBody().write(reply); exchange.close();
            });
            server.start();
        }
        String endpoint() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/rpc"; }
        AMap<AString, ACell> facet() {
            return Maps.of(Fields.ADAPTER, "a2a", "endpoint", endpoint(), "card", Maps.empty());
        }
        @Override public void close() { server.stop(0); }
    }

    private static AMap<AString, ACell> a2aMessage(ACell... parts) {
        return Maps.of("messageId", "reply", "contextId", "provider-context", "role", "ROLE_AGENT", "parts", Vectors.create(parts));
    }

    @Test void a2aFacetUsesCommonApiAndRetainsContext() throws Exception {
        ACell message = a2aMessage(Maps.of("text", "hello"), Maps.of("data", Maps.of("n", 1)));
        try (A2APeer peer = new A2APeer(Maps.of("message", message))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            ACell first = run("chat", target().assoc(Fields.MESSAGE, Strings.create("first")));
            ACell sid = RT.getIn(first, Fields.SESSION_ID);
            assertEquals(Strings.create("hello"), RT.getIn(first, Fields.RESPONSE), "the reply's text, as a native agent answers");
            assertEquals(message, RT.getIn(first, Fields.REPLY), "and the whole reply beside it");
            ACell history = run("history", target().assoc(Fields.SESSION_ID, sid));
            assertEquals(Strings.create("hello"), RT.getIn(history, "entries", 1, Fields.CONTENT), String.valueOf(history));
            run("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("second")));
            assertEquals(Strings.create("provider-context"), RT.getIn(peer.received, "params", "message", "contextId"));
        }
    }

    private static AMap<AString, ACell> a2aTask(String state, String says) {
        return Maps.of("task", Maps.of("id", "remote", "contextId", "provider-context", "status", Maps.of("state", state,
            "message", a2aMessage(Maps.of("text", says)))));
    }

    /** A question ends the chat it answers, and the session's next turn answers it. */
    @Test void a2aQuestionEndsTheChatAndTheNextTurnContinuesItsTask() throws Exception {
        try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            ACell asked = run("chat", target().assoc(Fields.MESSAGE, Strings.create("book a hotel")));
            assertEquals(Strings.create("which city?"), RT.getIn(asked, Fields.RESPONSE));
            assertEquals(peer.result.get(Strings.create("task")), RT.getIn(asked, Fields.REPLY));
            var next = target().assoc(Fields.SESSION_ID, RT.getIn(asked, Fields.SESSION_ID));

            run("chat", next.assoc(Fields.MESSAGE, Strings.create("somewhere warm")));
            assertEquals(Strings.create("remote"), RT.getIn(peer.received, "params", "message", "taskId"));
            assertEquals(Strings.create("provider-context"), RT.getIn(peer.received, "params", "message", "contextId"));

            peer.result = a2aTask("TASK_STATE_COMPLETED", "booked");
            assertEquals(Strings.create("booked"), RT.getIn(run("chat", next.assoc(Fields.MESSAGE, Strings.create("Lisbon"))), Fields.RESPONSE));
            assertEquals(Strings.create("remote"), RT.getIn(peer.received, "params", "message", "taskId"));

            run("chat", next.assoc(Fields.MESSAGE, Strings.create("thanks")));
            assertNull(RT.getIn(peer.received, "params", "message", "taskId"), "a finished task is not continued");
            assertEquals(Strings.create("provider-context"), RT.getIn(peer.received, "params", "message", "contextId"));
            ACell history = run("history", next);
            assertEquals(Strings.create("which city?"), RT.getIn(history, "entries", 1, Fields.CONTENT), String.valueOf(history));
        }
    }

    /** A task the remote will not continue fails one turn, not every later one. */
    @Test void a2aRefusedAnswerLetsTheTaskGo() throws Exception {
        try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            var next = target().assoc(Fields.SESSION_ID,
                RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("book a hotel"))), Fields.SESSION_ID));
            peer.error = Maps.of("code", -32001, "message", "Task not found");
            assertThrows(covia.exception.JobFailedException.class, () -> run("chat", next.assoc(Fields.MESSAGE, Strings.create("Lisbon"))));
            peer.error = null;
            peer.result = Maps.of("message", a2aMessage(Maps.of("text", "hello")));
            assertEquals(Strings.create("hello"), RT.getIn(run("chat", next.assoc(Fields.MESSAGE, Strings.create("again"))), Fields.RESPONSE));
            assertNull(RT.getIn(peer.received, "params", "message", "taskId"));
            assertEquals(Strings.create("provider-context"), RT.getIn(peer.received, "params", "message", "contextId"));
        }
    }

    /** An agent that may have the message fails the turn and says so, and the session takes the next one. */
    @Test void a2aTurnFailsWhenTheAgentDoesNotConfirmIt() throws Exception {
        try (A2APeer peer = new A2APeer(Maps.of("message", a2aMessage(Maps.of("text", "hello"))))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            ACell sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("hi"))), Fields.SESSION_ID);
            String origin = AAdapter.origin(peer.endpoint());
            for (int status : new int[] {500, 503, A2APeer.DROPPED, A2APeer.GARBLED}) {
                peer.status = status;
                for (boolean chat : new boolean[] {true, false}) {
                    Job job = invoke(chat ? "chat" : "request", target().assoc(Fields.SESSION_ID, sid).assoc(chat ? Fields.MESSAGE : Fields.INPUT,
                        chat ? Strings.create("again") : Maps.of("task", "again")));
                    TestEngine.awaitJob(job, Job::isFinished, 5000, () -> "the turn stayed open after " + status);
                    assertEquals(ExternalAgents.NO_RESPONSE.formatted(origin), job.getErrorMessage());
                    assertEquals("a2a" + ExternalAgents.NO_RESPONSE_CODE, job.getErrorCode());
                }
            }
            peer.status = 200;
            assertEquals(Strings.create("hello"),
                RT.getIn(run("chat", target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("back?"))), Fields.RESPONSE));
        }
    }

    /** An agent that is down received nothing: the turn says so, and a question it had asked still stands. */
    @Test void a2aTurnFailsAsNotSentWhenTheAgentIsDown() throws Exception {
        A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"));
        String origin = AAdapter.origin(peer.endpoint());
        int port = peer.server.getAddress().getPort();
        ACell sid;
        try (peer) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            sid = RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("book a hotel"))), Fields.SESSION_ID);
        }
        var answer = target().assoc(Fields.SESSION_ID, sid).assoc(Fields.MESSAGE, Strings.create("Lisbon"));
        Job job = invoke("chat", answer);
        TestEngine.awaitJob(job, Job::isFinished, 5000, () -> "the turn stayed open");
        assertEquals(A2AAdapter.NOT_SENT.formatted(origin), job.getErrorMessage());
        assertEquals(A2AAdapter.NOT_SENT_CODE, job.getErrorCode());
        try (A2APeer back = new A2APeer(a2aTask("TASK_STATE_COMPLETED", "booked"), port)) {
            assertEquals(Strings.create("booked"), RT.getIn(run("chat", answer), Fields.RESPONSE));
            assertEquals(Strings.create("remote"), RT.getIn(back.sent, "params", "message", "taskId"));
        }
    }

    /** A native agent's job drops nothing it says it took: it takes no messages. */
    @Test void messageToANativeAgentsJobIsRefused() throws Exception {
        run("create", Maps.of(Fields.AGENT_ID, "native", Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/never", "acceptTasks", true)));
        Job job = invoke("request", Maps.of(Fields.AGENT_ID, "native", Fields.INPUT, Maps.of("task", "wait")));
        assertFalse(job.isFinished(), () -> String.valueOf(job.getData()));
        var e = assertThrows(covia.exception.UnsupportedException.class,
            () -> engine.jobs().deliverMessage(job.getID(), Maps.of(Fields.CONTENT, "more"), ctx));
        assertEquals(JobManager.JOB_NO_MESSAGES + job.getID(), e.getMessage());
        job.cancel();
    }

    /** A request's result is its answer, so a question leaves it open, with the question as its progress. */
    @Test void a2aQuestionLeavesARequestOpenAndShowsOnIt() throws Exception {
        try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            Job job = engine.jobs().invokeOperation("v/ops/agent/request", target().assoc(Fields.INPUT, Maps.of("task", "book")), ctx);
            TestEngine.awaitJob(job, j -> RT.getIn(j.getData(), Fields.PROGRESS, Fields.MESSAGE) != null, 5000, () -> "nothing asked");
            assertEquals(Status.INPUT_REQUIRED, job.getStatus());
            assertEquals(Strings.create("which city?"), RT.getIn(job.getData(), Fields.PROGRESS, Fields.MESSAGE));
            peer.result = a2aTask("TASK_STATE_COMPLETED", "booked");
            run("message", target().assoc(Fields.TASK_ID, job.getID()).assoc(Fields.MESSAGE, Strings.create("Lisbon")));
            assertEquals(Strings.create("booked"), RT.getIn(job.awaitResult(5000), Fields.OUTPUT));
        }
    }

    /** Cancelling a turn that waits for an answer cancels its task, which later turns leave alone. */
    @Test void a2aCancelledQuestionIsNotContinued() throws Exception {
        try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            Job job = engine.jobs().invokeOperation("v/ops/agent/request", target().assoc(Fields.INPUT, Maps.of("task", "book")), ctx);
            TestEngine.awaitJob(job, j -> Status.INPUT_REQUIRED.equals(j.getStatus()), 5000, () -> "nothing asked");
            job.cancel();
            peer.result = Maps.of("message", a2aMessage(Maps.of("text", "hello")));
            run("chat", target().assoc(Fields.SESSION_ID, job.getData().get(Fields.SESSION_ID)).assoc(Fields.MESSAGE, Strings.create("again")));
            // The cancellation may reach the peer last
            ACell sent = peer.sent;
            assertNull(RT.getIn(sent, "params", "message", "taskId"));
            assertEquals(Strings.create("provider-context"), RT.getIn(sent, "params", "message", "contextId"));
        }
    }

    /** A chat cancelled as the question arrives stays cancelled, and so does its backend job. */
    @Test void a2aQuestionArrivingAsTheChatIsCancelled() throws Exception {
        for (int i = 0; i < 20; i++) {
            try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_INPUT_REQUIRED", "which city?"))) {
                run("create", target().assoc(Fields.AGENT_ID, Strings.create("racer-" + i)).assoc(Agent.KEY_AGENT, peer.facet()));
                Job job = engine.jobs().invokeOperation("v/ops/agent/chat",
                    target().assoc(Fields.AGENT_ID, Strings.create("racer-" + i)).assoc(Fields.MESSAGE, Strings.create("go")), ctx);
                ACell child = RT.getIn(engine.jobs().adapterData(job), ExternalAgents.CHILD);
                java.util.concurrent.locks.LockSupport.parkNanos(i * 200_000L);
                job.cancel();
                TestEngine.awaitJob(job, Job::isFinished, 5000, () -> "chat left open");
                // None kept for a chat that ended before it could be cancelled
                Job backend = (child == null) ? null : engine.jobs().getJob(Job.parseID(child));
                if (backend != null) TestEngine.awaitJob(backend, Job::isFinished, 5000, () -> "backend job left open");
                // A cancel that overtakes the start of the turn frees the session just after it returns
                Session session = agent("racer-" + i).session(Ids.stored(job.getData().get(Fields.SESSION_ID)));
                long deadline = System.currentTimeMillis() + 5000;
                while (session.externalJob() != null && System.currentTimeMillis() < deadline) Thread.sleep(1);
                assertNull(session.externalJob(), "the session is free");
            }
        }
    }

    /** A remote that waits for authorisation may go on by itself, so its turn stays open and says what it needs. */
    @Test void a2aAuthorisationLeavesAChatOpen() throws Exception {
        try (A2APeer peer = new A2APeer(a2aTask("TASK_STATE_AUTH_REQUIRED", "sign in at the desk"))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            Job job = engine.jobs().invokeOperation("v/ops/agent/chat", target().assoc(Fields.MESSAGE, Strings.create("go")), ctx);
            TestEngine.awaitJob(job, j -> RT.getIn(j.getData(), Fields.PROGRESS, Fields.MESSAGE) != null, 5000, () -> "nothing asked");
            assertEquals(Status.AUTH_REQUIRED, job.getStatus());
            job.cancel();
        }
    }

    @Test void a2aAnswerIsATasksTextOrDataOrTheWholeReply() throws Exception {
        ACell task = Maps.of("id", "remote", "contextId", "provider-context", "status", Maps.of("state", "TASK_STATE_COMPLETED"),
            "artifacts", Vectors.of(Maps.of("artifactId", "a", "parts", Vectors.of(Maps.of("text", "result")))));
        try (A2APeer peer = new A2APeer(Maps.of("task", task))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            ACell answer = run("request", target().assoc(Fields.INPUT, Maps.of("task", "go")));
            assertEquals(Strings.create("result"), RT.getIn(answer, Fields.OUTPUT));
            assertEquals(task, RT.getIn(answer, Fields.REPLY));
            peer.result = Maps.of("message", a2aMessage(Maps.of("data", Maps.of("n", 1))));
            assertEquals(Maps.of("n", 1), RT.getIn(run("chat", target().assoc(Fields.MESSAGE, Strings.create("data"))), Fields.RESPONSE));
            ACell file = a2aMessage(Maps.of("url", "https://files.example/report.pdf"));
            peer.result = Maps.of("message", file);
            answer = run("chat", target().assoc(Fields.MESSAGE, Strings.create("a file")));
            assertEquals(file, RT.getIn(answer, Fields.RESPONSE));
            assertEquals(file, RT.getIn(answer, Fields.REPLY));
        }
    }

    /** An A2A agent that reads only text gets the instructions of a structured request, and any other gets every field. */
    @Test void a2aAgentIsGivenARequestsInstructionsAsText() throws Exception {
        try (A2APeer peer = new A2APeer(Maps.of("message", a2aMessage(Maps.of("text", "done"))))) {
            run("create", target().assoc(Agent.KEY_AGENT, peer.facet()));
            assertEquals(Vectors.of(Maps.of("text", "summarise it")), sent(peer, Maps.of("task", "summarise it")));
            assertEquals("1.0", peer.version, "A2A 1.0 has a client name its version on every call");
            ACell both = Maps.of("task", "summarise it", "format", "list");
            assertEquals(Vectors.of(Maps.of("text", "summarise it"), Maps.of("data", both)), sent(peer, both));
            ACell document = Maps.of("task", "summarise it", "text", "the document");
            assertEquals(Vectors.of(Maps.of("text", "summarise it"), Maps.of("text", "the document"), Maps.of("data", document)),
                sent(peer, document), "the instructions come first");
            assertEquals(Vectors.of(Maps.of("text", "hello")), sent(peer, Maps.of("text", "hello")));
            for (ACell other : new ACell[] {Maps.of("format", "list"), Maps.of("task", Maps.of("n", 1))}) {
                assertEquals(Vectors.of(Maps.of("data", other)), sent(peer, other));
            }
        }
    }

    /** The parts the peer receives for a request with {@code input}. */
    private ACell sent(A2APeer peer, ACell input) throws Exception {
        run("request", target().assoc(Fields.INPUT, input));
        return RT.getIn(peer.received, "params", "message", "parts");
    }

    /**
     * What the a2a skill tells an agent it needs: asking the agent made from an
     * import takes the ability to message it alone, since reaching the endpoint
     * is that agent's harness's work; the a2a tools on the import take the
     * binding, the secret and the endpoint.
     */
    @Test void anImportedAgentIsReachedWithTheAuthorityTheSkillNames() throws Exception {
        try (A2APeer peer = new A2APeer(Maps.of("message", a2aMessage(Maps.of("text", "hello"))))) {
            engine.getVenueState().users().user(ctx.getUserDID()).secrets()
                .store("PARTNER", "bearer-value", covia.venue.SecretStore.keys(engine.getKeyPair()));
            AMap<AString, ACell> facet = peer.facet().assoc(Strings.create("auth"), Maps.of("kind", "bearer", "secret", "s/PARTNER"));
            engine.jobs().invokeOperation("v/ops/covia/write", Maps.of(Fields.PATH, "w/a2a/agents/partner",
                Fields.VALUE, Maps.of("type", "a2a-agent", "a2a", facet, "agent", facet)), ctx).awaitResult(5000);
            run("create", target().assoc(Fields.DEFINITION, Strings.create("w/a2a/agents/partner")));

            ACell message = convex.auth.ucan.Capability.create(Strings.create("g/external"), covia.api.Abilities.AGENT_MESSAGE);
            ACell chat = engine.jobs().callOperation("v/ops/agent/chat", target().assoc(Fields.MESSAGE, Strings.create("hi")),
                ctx.withCaps(Vectors.of(message))).awaitResult(5000);
            assertEquals(Strings.create("hello"), RT.getIn(chat, Fields.RESPONSE));

            AMap<AString, ACell> bound = Maps.of("url", peer.endpoint());
            ACell[] grants = {
                convex.auth.ucan.Capability.create(Strings.create("w/a2a/agents/partner"), convex.auth.ucan.Capability.CRUD_READ),
                convex.auth.ucan.Capability.create(Strings.create("s/PARTNER"), covia.api.Abilities.SECRET_USE, bound),
                convex.auth.ucan.Capability.create(covia.api.Abilities.OUTBOUND, covia.api.Abilities.OUTBOUND_HTTP_POST, bound)};
            ACell send = Maps.of("agent", "w/a2a/agents/partner", Fields.MESSAGE,
                Maps.of("parts", Vectors.of(Maps.of("type", "text", "text", "hi"))));
            peer.received = null;
            for (int omitted = 0; omitted < grants.length; omitted++) {
                Job denied = engine.jobs().callOperation("v/ops/a2a/send", send,
                    ctx.withCaps(Vectors.of(message, grants[(omitted + 1) % 3], grants[(omitted + 2) % 3])));
                assertThrows(Exception.class, () -> denied.awaitResult(5000));
                assertEquals(Status.FAILED, denied.getStatus());
                assertNull(peer.received, "refused before anything is sent");
            }
            ACell card = Maps.of("agent", "w/a2a/agents/partner");
            assertEquals(Maps.empty(), engine.jobs().callOperation("v/ops/a2a/agent-card", card,
                ctx.withCaps(Vectors.of(grants[0], grants[1]))).awaitResult(5000), "the stored card takes no outbound grant");
            Job noSecret = engine.jobs().callOperation("v/ops/a2a/agent-card", card, ctx.withCaps(Vectors.of(grants[0], grants[2])));
            assertThrows(Exception.class, () -> noSecret.awaitResult(5000));
            assertNull(peer.received);
            engine.jobs().callOperation("v/ops/a2a/send", send, ctx.withCaps(Vectors.create(grants))).awaitResult(5000);
            assertNotNull(peer.received);
        }
    }

    @Test void realNativeProxyUsesExistingAgentRequestSurface() throws Exception {
        run("create", Maps.of(Fields.AGENT_ID, "native", Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/taskcomplete", "acceptTasks", true)));
        run("create", target().assoc(Agent.KEY_AGENT, Maps.of(Fields.ADAPTER, "remoteagent", Fields.AGENT_ID, "native")));
        ACell output = run("request", target().assoc(Fields.INPUT, Maps.of("task", "via proxy")));
        assertEquals(Strings.create("via proxy"), RT.getIn(output, Fields.OUTPUT, "completed", "task"));
    }
}
