package covia.adapter.websocket;

import static covia.venue.socket.TestPeers.take;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AgentAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.grid.Principals;
import covia.utils.HTTPURLs;
import covia.venue.Agent;
import covia.venue.AgentWatch;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;
import covia.venue.socket.TestPeers;
import io.javalin.websocket.WsConnectContext;

/** Sockets opened, used and answered through the venue's operations, against a real server on this machine. */
class WebSocketAdapterTest {

	/** The adapter, saying what became of each address it made for a connection. */
	private static final class Watched extends WebSocketAdapter {
		final Map<AString, BlockingQueue<Object>> targets = new java.util.concurrent.ConcurrentHashMap<>();

		Watched() { super(SocketSettings.DEFAULT.withRetry(20, 20)); }

		BlockingQueue<Object> targets(AString owner) { return targets.computeIfAbsent(owner, o -> new LinkedBlockingQueue<>()); }

		@Override SocketTarget target(AgentSocket socket) {
			try {
				SocketTarget target = super.target(socket);
				targets(socket.owner).add(target);
				return target;
			} catch (RuntimeException e) {
				targets(socket.owner).add(e);
				throw e;
			}
		}
	}

	private static final AString NAME = Strings.create("feed");
	private static final ACell LIMIT = CVMLong.create(3);

	private static Engine engine;
	private static Watched adapter;

	@BeforeAll static void launch() {
		engine = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true), Config.ADAPTERS, Maps.of(
			"http", Maps.of("allowedHosts", Vectors.of("127.0.0.1")),
			"websocket", Maps.of("maxPerUser", LIMIT))));
		Engine.addDemoAssets(engine);
		adapter = new Watched();
		adapter.configure(Maps.of("maxPerUser", LIMIT), true);
		engine.registerAdapter(adapter);
	}

	@AfterAll static void close() { engine.close(); }

	/** One left retrying would connect to a later test's server, should that be given the same port. */
	@AfterEach void closeSockets(TestInfo info) { adapter.onUserDeleted(TestEngine.uniqueDID(info), null); }

	private static AString did(TestInfo info) {
		AString did = TestEngine.uniqueDID(info);
		engine.getVenueState().users().ensure(did);
		return did;
	}

	private static ACell run(String op, ACell input, RequestContext ctx) {
		return engine.jobs().invokeOperation("v/ops/" + op, input, ctx).awaitResult(10_000);
	}

	private static <T extends Throwable> JobFailedException refused(Class<T> type, String op, ACell input, RequestContext ctx) {
		JobFailedException failure = assertThrows(JobFailedException.class, () -> run("websocket/" + op, input, ctx));
		assertNotNull(failure.getMessage());
		assertThrows(type, () -> {
			try { adapter.invokeFuture(ctx, Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, "websocket:" + op)), input).join(); }
			catch (java.util.concurrent.CompletionException e) { throw e.getCause(); }
		});
		return failure;
	}

	private static String url(TestPeers.Server server) { return server.target("/link").uri().toString(); }

	private static AMap<AString, ACell> connect(String url) { return Maps.of(Fields.NAME, NAME, Fields.URL, url); }

	private static AString state(ACell socket) { return RT.ensureString(RT.getIn(socket, "state")); }

	private static AVector<ACell> listed(RequestContext ctx) {
		return RT.ensureVector(RT.getIn(run("websocket/list", Maps.empty(), ctx), "sockets"));
	}

	private static AMap<AString, ACell> cap(String with, AString can) { return Capability.create(Strings.create(with), can); }

	private static AMap<AString, ACell> egress(String url) {
		return Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_WEBSOCKET, Maps.of("url", url));
	}

	/** An agent of {@code owner} that may invoke the socket operations and has these caps, whose cycles finish at once, acting in a session of its own. */
	private static RequestContext agent(AString owner, String id, AVector<ACell> caps) {
		run("agent/create", Maps.of(Fields.AGENT_ID, id, Fields.CONFIG, Maps.of(
			Fields.OPERATION, "v/test/ops/taskcomplete", Config.CAPS, caps.conj(cap("v/ops/websocket/", Abilities.INVOKE)))), RequestContext.of(owner));
		Blob session = Blob.createRandom(new java.util.Random(id.hashCode()), 16);
		AString agentId = Strings.create(id);
		assertTrue(engine.getAgent(owner, agentId).sessions().create(session, owner, null));
		return engine.context(owner, Principals.agentDID(owner, agentId))
			.inExecution(new RequestContext.ExecutionScope(owner, agentId, null, session, null, -1L, null));
	}

	private static AVector<ACell> socketCaps(String url) {
		return Vectors.of(cap("x/websocket/", Abilities.WEBSOCKET_MANAGE), cap("x/websocket/", Abilities.WEBSOCKET_SEND),
			cap("x/websocket/", Capability.CRUD_READ), egress(url));
	}

	@Test void anOwnerSendsAndReadsTheReply(TestInfo info) throws Exception {
		RequestContext owner = RequestContext.of(did(info));
		try (TestPeers.Server server = new TestPeers.Server()) {
			ACell opened = run("websocket/connect", connect(url(server) + "?topic=a"), owner);
			assertEquals("connected", state(opened).toString());
			assertEquals(url(server), RT.getIn(opened, Fields.URL).toString(), "a query may hold a credential, so it is not shown");
			WsConnectContext peer = take(server.connections);
			peer.send("hello");
			ACell first = run("websocket/receive", Maps.of(Fields.NAME, NAME, "wait", 10_000), owner);
			assertEquals("hello", RT.getIn(first, Fields.MESSAGES, 0, Fields.TEXT).toString());

			ACell sent = run("websocket/send", Maps.of(Fields.NAME, NAME, Fields.MESSAGE, Maps.of("ask", 1)), owner);
			assertEquals("{\"ask\":1}", take(server.messages));
			assertEquals(RT.getIn(first, "last"), RT.getIn(sent, "last"), "what had come before it was sent");
			peer.send("one");
			peer.send("two");
			ACell after = RT.getIn(sent, "last");
			ACell one = run("websocket/receive", Maps.of(Fields.NAME, NAME, "after", after, "limit", 1, "wait", 10_000), owner);
			assertEquals("one", RT.getIn(one, Fields.MESSAGES, 0, Fields.TEXT).toString());
			ACell two = run("websocket/receive", Maps.of(Fields.NAME, NAME, "after", RT.getIn(one, "last"), "wait", 10_000), owner);
			assertEquals("two", RT.getIn(two, Fields.MESSAGES, 0, Fields.TEXT).toString());
			assertEquals(CVMBool.FALSE, RT.getIn(two, "more"));

			ACell viewed = RT.getIn(run("covia/read", Maps.of(Fields.PATH, "x/websocket/feed"), owner), Fields.VALUE);
			assertEquals(listed(owner).get(0), viewed);
			assertFalse(viewed.toString().contains("hello"), "its messages are read with receive");
			refused(ConflictException.class, "connect", connect(url(server)), owner);
			run("websocket/close", Maps.of(Fields.NAME, NAME), owner);
			assertEquals(1000, take(server.closes).code());
			assertEquals(0, listed(owner).count());
			refused(covia.exception.NotFoundException.class, "send", Maps.of(Fields.NAME, NAME, Fields.MESSAGE, "x"), owner);
		}
	}

	@Test void aMessageArrivesInTheSessionThatOpenedTheSocket(TestInfo info) throws Exception {
		AString owner = did(info);
		try (TestPeers.Server server = new TestPeers.Server()) {
			RequestContext agent = agent(owner, "listener", socketCaps(url(server)));
			Agent record = engine.getAgent(owner, Strings.create("listener"));
			try (AgentWatch watch = AgentWatch.open(engine, owner, "listener")) {
				run("websocket/connect", connect(url(server)), agent);
				take(server.connections).send("wake up");
				AgentWatch.awaitTimeline(engine, owner, record, 1);
			}
			ACell turn = covia.adapter.agent.GoalTreeContext.activeConversation(record.session(agent.getSessionId()).rootFrame()).get(0);
			assertEquals(adapter.principal("feed"), RT.getIn(turn, Fields.CALLER), "from the socket, never from the agent's owner");
			assertTrue(turn.toString().contains("wake up"), turn.toString());
		}
	}

	/** From the model's tool call to the message that wakes it, in the session it was made in. */
	@Test void anAgentOpensASocketWithItsOwnToolAndIsWokenByIt(TestInfo info) throws Exception {
		AString did = did(info);
		RequestContext owner = RequestContext.of(did);
		try (TestPeers.Server server = new TestPeers.Server()) {
			run("agent/create", Maps.of(Fields.AGENT_ID, "caller", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm",
				Fields.TOOLS, Vectors.of("v/ops/websocket/connect"), Config.CAPS, socketCaps(url(server)))), owner);
			Agent agent = engine.getAgent(did, Strings.create("caller"));
			Blob session = Blob.fromHex("50c4e700000000000000000000000001");
			agent.sessions().create(session, did, null);
			ACell step = run("agent/step", Maps.of(Fields.AGENT_ID, "caller", Fields.SESSION_ID, session.toHexString(),
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of("id", "c1", "name", "websocket_connect",
					"arguments", connect(url(server)))))), owner);
			ACell socket = listed(owner).get(0);
			assertEquals(Principals.agentDID(did, Strings.create("caller")), RT.getIn(socket, Fields.CALLER), step::toString);
			assertEquals(session, covia.venue.Ids.stored(RT.getIn(socket, Fields.SESSION_ID)), step::toString);
			take(server.connections).send("the price moved");
			AgentWatch.awaitTimeline(engine, did, agent, 1);
			String conversation = covia.adapter.agent.GoalTreeContext.activeConversation(agent.session(session).rootFrame()).toString();
			assertTrue(conversation.contains("the price moved"), conversation);
			assertTrue(conversation.contains(adapter.principal("feed").toString()), conversation);
		}
	}

	@Test void aFloodIsBoundedAndALongMessageIsCutShort(TestInfo info) throws Exception {
		AString owner = did(info);
		try (TestPeers.Server server = new TestPeers.Server()) {
			RequestContext agent = agent(owner, "busy", socketCaps(url(server)));
			run("agent/suspend", Maps.of(Fields.AGENT_ID, "busy"), RequestContext.of(owner));
			run("websocket/connect", connect(url(server)), agent);
			WsConnectContext peer = take(server.connections);
			String text = "x".repeat(WebSocketAdapter.MAX_SESSION_TEXT + 1);
			peer.send(text);
			for (int i = 0; i < AgentSocket.MAX_KEPT; i++) peer.send("m" + i);
			ACell place = CVMLong.ZERO;
			String latest;
			do { // reads on until the last one has come
				ACell read = run("websocket/receive", Maps.of(Fields.NAME, NAME, "after", place, "limit", AgentSocket.MAX_KEPT, "wait", 10_000), agent);
				AVector<ACell> messages = RT.ensureVector(RT.getIn(read, Fields.MESSAGES));
				latest = RT.getIn(messages.get(messages.count() - 1), Fields.TEXT).toString();
				place = RT.getIn(read, "last");
			} while (!latest.equals("m" + (AgentSocket.MAX_KEPT - 1)));
			ACell all = run("websocket/receive", Maps.of(Fields.NAME, NAME, "limit", AgentSocket.MAX_KEPT), agent);
			assertEquals(AgentSocket.MAX_KEPT, RT.ensureVector(RT.getIn(all, Fields.MESSAGES)).count());
			assertEquals(CVMBool.TRUE, RT.getIn(all, "missed"), "the long one is no longer kept");

			AVector<ACell> waiting = engine.getAgent(owner, Strings.create("busy")).session(agent.getSessionId()).pending();
			assertEquals(AgentAdapter.MAX_SESSION_WAITING, waiting.count());
			ACell first = RT.getIn(waiting.get(0), Fields.MESSAGE);
			assertEquals(WebSocketAdapter.MAX_SESSION_TEXT, RT.getIn(first, Fields.TEXT).toString().length());
			assertEquals(CVMBool.TRUE, RT.getIn(first, "truncated"));
			assertNotNull(RT.getIn(listed(agent).get(0), Fields.ERROR), "and it says why the rest were not added");
		}
	}

	/** A reader back at once for the next message is not answered by the arrival of the one it has. */
	@Test void aWaitingReaderIsAnsweredOnlyByANewMessage(TestInfo info) throws Exception {
		int count = 20_000;
		AgentSocket socket = new AgentSocket(adapter, did(info), NAME, Maps.empty(), SocketSettings.DEFAULT);
		java.util.concurrent.CompletableFuture<Void> sent = java.util.concurrent.CompletableFuture.runAsync(() -> {
			for (int i = 1; i <= count; i++) socket.message(null, "m" + i);
		});
		long place = 0;
		String latest;
		do {
			ACell read = socket.receive(place, AgentSocket.MAX_KEPT, 60_000).get(10, java.util.concurrent.TimeUnit.SECONDS);
			AVector<ACell> messages = RT.ensureVector(RT.getIn(read, Fields.MESSAGES));
			assertFalse(messages.isEmpty(), "answered with nothing long before its wait was over");
			latest = RT.getIn(messages.get(messages.count() - 1), Fields.TEXT).toString();
			place = RT.ensureLong(RT.getIn(read, "last")).longValue();
		} while (!latest.equals("m" + count));
		sent.get(10, java.util.concurrent.TimeUnit.SECONDS);
	}

	@Test void anOperationRunsForEachMessageAsWhoeverOpenedTheSocket(TestInfo info) throws Exception {
		RequestContext owner = RequestContext.of(did(info));
		try (TestPeers.Server server = new TestPeers.Server()) {
			run("websocket/connect", connect(url(server)).assoc(Fields.OPERATION, Strings.create("v/ops/covia/write"))
				.assoc(Fields.INPUT, Maps.of(Fields.PATH, "w/seen", Fields.VALUE, "yes")), owner);
			WsConnectContext peer = take(server.connections);
			peer.send("first");
			peer.send("second");
			// The second is read only once the first has been handled
			ACell one = run("websocket/receive", Maps.of(Fields.NAME, NAME, "wait", 10_000), owner);
			run("websocket/receive", Maps.of(Fields.NAME, NAME, "after", RT.getIn(one, Fields.MESSAGES, 0, Fields.ID), "wait", 10_000), owner);
			assertEquals("yes", RT.getIn(run("covia/read", Maps.of(Fields.PATH, "w/seen"), owner), Fields.VALUE).toString());
			assertTrue(engine.jobs().getJobs(owner).values().stream().anyMatch(job ->
				Strings.create("first").equals(RT.getIn(job, Fields.INPUT, Fields.MESSAGE))
					&& NAME.equals(RT.getIn(job, Fields.INPUT, "socket"))), "the operation is given the message and the socket");
		}
	}

	@Test void grantsDecideWhoMayOpenAndSendWhere(TestInfo info) throws Exception {
		AString owner = did(info);
		try (TestPeers.Server server = new TestPeers.Server()) {
			String url = url(server);
			refused(AuthException.class, "connect", connect(url), agent(owner, "none", Vectors.empty()));
			refused(AuthException.class, "connect", connect(url), agent(owner, "nowhere",
				Vectors.of(cap("x/websocket/", Abilities.WEBSOCKET_MANAGE))));
			refused(AuthException.class, "connect", connect(url), agent(owner, "elsewhere", socketCaps("wss://feed.example.com")));
			refused(AuthException.class, "connect", connect(url), agent(owner, "http-only", Vectors.of(
				cap("x/websocket/", Abilities.WEBSOCKET_MANAGE), cap("outbound", Abilities.OUTBOUND_HTTP))));

			RequestContext opener = agent(owner, "opener", socketCaps(url));
			run("websocket/connect", connect(url).assoc(Strings.create("notify"), CVMBool.FALSE), opener);
			refused(AuthException.class, "send", Maps.of(Fields.NAME, NAME, Fields.MESSAGE, "x"),
				agent(owner, "reader", Vectors.of(cap("x/websocket/", Capability.CRUD_READ))));
			refused(AuthException.class, "send", Maps.of(Fields.NAME, NAME, Fields.MESSAGE, "x"),
				agent(owner, "no-egress", Vectors.of(cap("x/websocket/", Abilities.WEBSOCKET_SEND))));
			assertEquals(1, listed(RequestContext.of(owner)).count(), "the owner sees its agents' sockets");
			assertEquals(0, listed(agent(owner, "stranger", Vectors.empty())).count());
			assertTrue(server.messages.isEmpty());
		}
	}

	@Test void aReconnectionIsRefusedOnceItsGrantIsGone(TestInfo info) throws Exception {
		AString owner = did(info);
		try (TestPeers.Server server = new TestPeers.Server()) {
			RequestContext agent = agent(owner, "narrowed", socketCaps(url(server)));
			run("websocket/connect", connect(url(server)), agent);
			BlockingQueue<Object> targets = adapter.targets(owner);
			assertInstanceOf(SocketTarget.class, take(targets));
			run("agent/update", Maps.of(Fields.AGENT_ID, "narrowed", Fields.CONFIG, Maps.of(
				Fields.OPERATION, "v/test/ops/taskcomplete", Config.CAPS, Vectors.empty())), RequestContext.of(owner));
			TestPeers.Server.closeNormally(take(server.connections));
			assertInstanceOf(AuthException.class, take(targets));
			run("agent/delete", Maps.of(Fields.AGENT_ID, "narrowed"), RequestContext.of(owner));
			assertEquals(0, listed(RequestContext.of(owner)).count(), "an agent's sockets go with it");
		}
	}

	@Test void itsConnectionClosesWhenItsAgentOrUserIsDeleted(TestInfo info) throws Exception {
		AString owner = did(info);
		try (TestPeers.Server server = new TestPeers.Server()) {
			run("websocket/connect", connect(url(server)), agent(owner, "deleted", socketCaps(url(server))));
			run("agent/delete", Maps.of(Fields.AGENT_ID, "deleted"), RequestContext.of(owner));
			assertEquals(1000, take(server.closes).code());
			run("websocket/connect", connect(url(server)), RequestContext.of(owner));
			engine.deleteUser(engine.venueContext(), owner);
			assertEquals(1000, take(server.closes).code());
			assertNull(adapter.stored(owner));
		}
	}

	@Test void stoppingClosesConnectionsAndStartingOpensThemAgain(TestInfo info) throws Exception {
		RequestContext owner = RequestContext.of(did(info));
		Watched own = new Watched();
		Engine venue = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true), Config.ADAPTERS,
			Maps.of("http", Maps.of("allowedHosts", Vectors.of("127.0.0.1")))));
		try (TestPeers.Server server = new TestPeers.Server()) {
			Engine.addDemoAssets(venue);
			venue.registerAdapter(own);
			venue.getVenueState().users().ensure(owner.getUserDID());
			venue.jobs().invokeOperation("v/ops/websocket/connect", connect(url(server)), owner).awaitResult(10_000);
			take(server.connections);
			own.stop();
			assertEquals(1000, take(server.closes).code());
			own.start();
			take(server.connections);
		} finally {
			venue.close();
		}
	}

	@Test void credentialsAreReferencesAndAreNeverShown(TestInfo info) throws Exception {
		RequestContext owner = RequestContext.of(did(info));
		run("secret/set", Maps.of(Fields.NAME, "FEED", Fields.VALUE, "t0p-secret"), owner);
		run("secret/set", Maps.of(Fields.NAME, "BROKEN", Fields.VALUE, "bad\nvalue"), owner);
		try (TestPeers.Server server = new TestPeers.Server()) {
			refused(InvalidInputException.class, "connect", connect(url(server)).assoc(Fields.HEADERS,
				Maps.of("Authorization", "Bearer t0p-secret")), owner);
			refused(covia.exception.NotFoundException.class, "connect", connect(url(server)).assoc(Fields.BEARER_SECRET,
				Strings.create("s/ABSENT")), owner);
			ACell opened = run("websocket/connect", connect(url(server)).assoc(Fields.BEARER_SECRET, Strings.create("s/FEED"))
				.assoc(Fields.SECRET_HEADERS, Maps.of("X-Key", "s/FEED")), owner);
			WsConnectContext peer = take(server.connections);
			assertEquals("Bearer t0p-secret", peer.header("Authorization"));
			assertEquals("t0p-secret", peer.header("X-Key"));
			assertFalse(opened.toString().contains("s/FEED"), opened.toString());
			assertFalse(adapter.stored(owner.getUserDID()).toString().contains("t0p-secret"));

			for (AMap<AString, ACell> broken : List.<AMap<AString, ACell>>of(Maps.of(Fields.BEARER_SECRET, "s/BROKEN"),
					Maps.of(Fields.SECRET_HEADERS, Maps.of("X-Key", "s/BROKEN")), Maps.of(Fields.HEADERS, Maps.of("X-Plain", "bad\nvalue")))) {
				String refusal = refused(InvalidInputException.class, "connect", connect(url(server)).merge(broken), owner).getMessage();
				assertFalse(refusal.contains("bad"), refusal);
			}
		}
	}

	@Test void addressesAndInputAreChecked(TestInfo info) {
		RequestContext owner = RequestContext.of(did(info));
		Consumer<AMap<AString, ACell>> bad = input -> refused(InvalidInputException.class, "connect", input, owner);
		for (String url : new String[] {"https://feed.example.com/", "wss://user:pw@feed.example.com/",
				"wss://feed.example.com/#f", "wss://10.0.0.1/", "ws://10.0.0.1/", "wss:///x", "not a url"}) bad.accept(connect(url));
		String ok = "wss://feed.example.com/";
		bad.accept(Maps.of(Fields.NAME, NAME));
		bad.accept(connect(ok).assoc(Fields.NAME, Strings.create("g")));
		bad.accept(connect(ok).assoc(Fields.NAME, Strings.create("a/b")));
		bad.accept(connect(ok).assoc(Fields.HEADERS, Maps.of("a b", "c")));
		bad.accept(connect(ok).assoc(Strings.create("notify"), CVMBool.TRUE));
		assertEquals(0, listed(owner).count());
	}

	@Test void anAccountKeepsOnlySoMany(TestInfo info) {
		RequestContext owner = RequestContext.of(did(info));
		try (TestPeers.Server server = new TestPeers.Server()) {
			for (String name : new String[] {"a", "b", "c"}) {
				run("websocket/connect", connect(url(server)).assoc(Fields.NAME, Strings.create(name)), owner);
			}
			refused(InvalidInputException.class, "connect", connect(url(server)), owner);
		}
	}

	@Test void aRefusedSocketIsKeptAndSaysWhy(TestInfo info) {
		RequestContext owner = RequestContext.of(did(info));
		try (TestPeers.Server server = new TestPeers.Server()) {
			ACell opened = run("websocket/connect", connect(server.target("/refused").uri().toString()), owner);
			assertEquals("retrying", state(opened).toString());
			assertTrue(RT.getIn(opened, Fields.ERROR).toString().contains("403"), opened.toString());
			refused(covia.exception.UnavailableException.class, "send", Maps.of(Fields.NAME, NAME, Fields.MESSAGE, "x"), owner);
		}
	}

	@Test void itsStoredStateIsTheCurrentVersions() {
		ACell state = Maps.of("users", Maps.of("did:key:z6MkExample", Maps.of(NAME, Maps.of(Fields.URL, "wss://feed.example.com/",
			Fields.CREATED, 1, Fields.CONTEXT, Maps.of(Fields.FRAME, Maps.of(Fields.AUTHORITY, "did:key:z6MkExample"))))));
		assertNull(adapter.checkStateMigration(java.util.List.of(state)));
	}

	@Test void configurationIsChecked() {
		WebSocketAdapter fresh = new WebSocketAdapter();
		fresh.configure(null, true);
		fresh.configure(Maps.of("maxPerUser", 5), true);
		fresh.configure(Maps.of("other", 5), false);
		assertThrows(ConfigurationException.class, () -> fresh.configure(Maps.of("maxPerUser", 0), false));
		assertThrows(ConfigurationException.class, () -> fresh.configure(Maps.of("maxPerUsr", 5), true));
	}

	@Test void aSocketsGrantIsForSocketsOnly() {
		assertTrue(covia.lattice.Cap.urlCovers("wss://a.example/v1", "wss://a.example:443/v1/feed?x=1"));
		assertFalse(covia.lattice.Cap.urlCovers("wss://a.example/v1", "wss://a.example/v10"));
		assertFalse(covia.lattice.Cap.urlCovers("https://a.example", "wss://a.example/"));
		assertFalse(covia.lattice.Cap.urlCovers("wss://a.example", "https://a.example/"));
		assertFalse(covia.lattice.Cap.urlCovers("wss://localhost", "ws://localhost/"));
		assertEquals("wss://a.example/b?q=%20", HTTPURLs.normalizeSocket("WSS://a.example/x/../b?q=%20").toString());
		assertEquals("ws://127.0.0.1:81/", HTTPURLs.normalizeSocket("ws://127.0.0.1:81").toString());
		assertEquals("ws://feed.example.com/v1", HTTPURLs.normalizeSocket("WS://feed.example.com/x/../v1").toString());
	}
}
