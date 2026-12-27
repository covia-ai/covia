package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.adapter.agent.ConversationRenderer;
import covia.adapter.agent.GoalTreeContext;
import covia.api.Fields;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.test.IntegrationTest;
import covia.venue.Agent;
import covia.venue.AgentEvents;
import covia.venue.AgentEvents.Event;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

/**
 * A reply as an agent's followers see it: its text is on the live events while
 * the model writes it, and one that breaks off fails the chat, not the agent,
 * and stays in the conversation as an interrupted turn the model is told of
 * (AGENT_LOOP.md §3.4, AGENT_CONTEXT.md §1.5).
 *
 * <p>The provider is a local stand-in, which the outbound guard allows only on
 * a venue that lists the loopback host, so the class has a venue of its own.</p>
 */
public class StreamedReplyAgentTest {
	private static final int WAIT_S = 10;
	private static Engine engine;

	@BeforeAll
	static void start() {
		engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", Vectors.of("127.0.0.1")))));
		Engine.addDemoAssets(engine);
	}

	@AfterAll
	static void stop() {
		engine.close();
	}

	private static byte[] chunk(String text, String finish) {
		return ("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt\",\"choices\":[{\"index\":0,"
			+ "\"delta\":{\"content\":\"" + text + "\"},\"finish_reason\":" + finish + "}]}\n\n").getBytes(StandardCharsets.UTF_8);
	}

	@Test
	void aReplyIsSeenAsItIsWrittenAndKeptWhenItBreaksOff() throws Exception {
		followsAReplyThatBreaksOff("v/ops/llmagent/chat");
		followsAReplyThatBreaksOff("v/ops/goaltree/chat");
	}

	private void followsAReplyThatBreaksOff(String operation) throws Exception {
		List<ACell> requests = new CopyOnWriteArrayList<>();
		CompletableFuture<Void> seen = new CompletableFuture<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		provider.setExecutor(executor);
		provider.createContext("/v1/chat/completions", exchange -> {
			requests.add(JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
			exchange.getResponseHeaders().set("content-type", "text/event-stream");
			exchange.sendResponseHeaders(200, 0);
			try (var out = exchange.getResponseBody()) {
				if (requests.size() > 1) {
					out.write(chunk("ok", "\"stop\""));
					return;
				}
				out.write(chunk("The answer is", "null"));
				out.flush();
				// The first reply breaks off once its beginning has been seen
				seen.orTimeout(WAIT_S, TimeUnit.SECONDS).exceptionally(e -> null).join();
			}
		});
		provider.start();
		List<Event> events = new CopyOnWriteArrayList<>();
		AString owner = TestEngine.uniqueDID("streamed-reply-" + operation.replace('/', '-'));
		RequestContext ctx = RequestContext.of(owner);
		try {
			createHelper(ctx, operation, provider.getAddress().getPort(), WAIT_S * 1000);
			Agent agent = engine.getVenueState().users().user(owner).agent("helper");
			Blob session = Blob.fromHex("55550003555500035555000355550003");
			agent.sessions().create(session, owner, null);
			try (var tap = engine.agentEvents().subscribe(owner, convex.core.data.Strings.create("helper"), event -> {
				events.add(event);
				if (AgentEvents.INFERENCE_PROGRESS.equals(event.type())
						&& "The answer is".equals(String.valueOf((Object) RT.getIn(event.data(), Fields.CONTENT)))) seen.complete(null);
			})) {
				Job broken = chat(ctx, session, "question");
				assertTrue(seen.isDone() && !seen.isCompletedExceptionally(), "the text was not on the live events: " + events);
				assertEquals(Status.FAILED, broken.getStatus());
				assertTrue(broken.getErrorMessage().contains(LangChainAdapter.REPLY_CUT_SHORT.formatted("openai", "gpt")),
					broken.getErrorMessage());
			}
			List<Event> ends = events.stream().filter(e -> AgentEvents.INFERENCE_END.equals(e.type())).toList();
			assertEquals("The answer is", String.valueOf((Object) RT.getIn(ends.get(0).data(), Fields.CONTENT)));
			assertTrue(events.indexOf(ends.get(0)) > lastProgress(events), "nothing follows the end of the call");
			assertNotEquals(Agent.SUSPENDED, agent.getStatus(), "a dropped connection fails the chat, not the agent");

			AVector<ACell> turns = GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(
				agent.session(session).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
			ACell last = turns.get(turns.count() - 1);
			assertEquals("The answer is", String.valueOf((Object) RT.getIn(last, Fields.CONTENT)), turns.toString());
			assertEquals(CVMBool.TRUE, RT.getIn(last, Fields.INTERRUPTED));

			Job next = chat(ctx, session, "go on");
			assertEquals(Status.COMPLETE, next.getStatus(), next.getErrorMessage());
			String sent = requests.get(1).toString();
			int part = sent.indexOf("The answer is");
			int notice = sent.indexOf(ConversationRenderer.INTERRUPTED_NOTICE);
			assertTrue(part > 0 && notice > part && sent.indexOf("go on") > notice, sent);
		} finally {
			provider.stop(0);
			executor.close();
		}
	}

	/**
	 * Stopping the turn closes the connection to the provider, before it has
	 * answered and while it is writing, and what it wrote is kept as interrupted.
	 */
	@Test
	void stoppingTheTurnClosesTheProvidersConnection() throws Exception {
		for (String operation : new String[] {"v/ops/llmagent/chat", "v/ops/goaltree/chat"}) {
			stopsAReply(operation, false, false);
			stopsAReply(operation, true, false);
			stopsAReply(operation, true, true);
		}
	}

	/** Stops the turn alone, or with its agent, which is resumed at once. */
	private void stopsAReply(String operation, boolean writing, boolean withItsAgent) throws Exception {
		CompletableFuture<Void> underWay = new CompletableFuture<>();
		CompletableFuture<Void> closed = new CompletableFuture<>();
		AString owner = TestEngine.uniqueDID("stopped-reply-" + writing + withItsAgent + operation.replace('/', '-'));
		RequestContext ctx = RequestContext.of(owner);
		// A bare socket sees the connection close, which HttpServer tells no one of
		try (ServerSocket provider = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
			Thread.startVirtualThread(() -> {
				try (Socket connection = provider.accept()) {
					readRequest(connection.getInputStream());
					if (writing) {
						connection.getOutputStream().write("HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\n\r\n"
							.getBytes(StandardCharsets.US_ASCII));
						connection.getOutputStream().write(chunk("The answer is", "null"));
					} else {
						underWay.complete(null);
					}
					while (connection.getInputStream().read() >= 0) { }
					closed.complete(null);
				} catch (SocketException reset) {
					closed.complete(null);
				} catch (IOException e) {
					closed.completeExceptionally(e);
				}
			});
			createHelper(ctx, operation, provider.getLocalPort(), 60_000);
			Agent agent = engine.getVenueState().users().user(owner).agent("helper");
			Blob session = Blob.fromHex("55550005555500055555000555550005");
			agent.sessions().create(session, owner, null);
			try (var tap = engine.agentEvents().subscribe(owner, convex.core.data.Strings.create("helper"), event -> {
				if (writing && AgentEvents.INFERENCE_PROGRESS.equals(event.type())
						&& RT.getIn(event.data(), Fields.CONTENT) != null) underWay.complete(null);
			})) {
				Job asked = engine.jobs().invokeOperation("v/ops/agent/chat",
					Maps.of(Fields.AGENT_ID, "helper", Fields.SESSION_ID, session, Fields.MESSAGE, "question"), ctx);
				underWay.get(WAIT_S, TimeUnit.SECONDS);
				if (withItsAgent) {
					for (String op : new String[] {"v/ops/agent/suspend", "v/ops/agent/resume"}) {
						engine.jobs().invokeOperation(op, Maps.of(Fields.AGENT_ID, "helper"), ctx).awaitResult(WAIT_S * 1000);
					}
				} else {
					engine.jobs().invokeOperation("v/ops/agent/cancel-turn",
						Maps.of(Fields.AGENT_ID, "helper", Fields.SESSION_ID, session), ctx).awaitResult(WAIT_S * 1000);
				}
				closed.get(WAIT_S, TimeUnit.SECONDS);
				assertThrows(JobFailedException.class, () -> asked.awaitResult(WAIT_S * 1000));
				assertEquals(withItsAgent ? Status.FAILED : Status.CANCELLED, asked.getStatus());
			}
			assertNotEquals(Agent.SUSPENDED, agent.getStatus());
			AVector<ACell> turns = GoalTreeContext.activeConversation(RT.ensureMap(RT.getIn(
				agent.session(session).getRecord(), Fields.FRAMES, CVMLong.ZERO)));
			assertTrue(turns.toString().contains("question"), turns.toString());
			List<ACell> kept = turns.stream().filter(turn -> RT.getIn(turn, Fields.INTERRUPTED) != null).toList();
			assertEquals(writing ? 1 : 0, kept.size(), turns.toString());
			if (writing) {
				assertEquals("The answer is", String.valueOf((Object) RT.getIn(kept.get(0), Fields.CONTENT)));
				assertEquals(kept.get(0), turns.get(turns.count() - 1));
			}
		}
	}

	/** Reads one HTTP request to the end of its body. */
	private static void readRequest(InputStream in) throws IOException {
		StringBuilder head = new StringBuilder();
		while (head.indexOf("\r\n\r\n") < 0) {
			int next = in.read();
			if (next < 0) throw new EOFException();
			head.append((char) next);
		}
		int length = head.toString().lines().filter(line -> line.toLowerCase(Locale.ROOT).startsWith("content-length:"))
			.mapToInt(line -> Integer.parseInt(line.substring(line.indexOf(':') + 1).strip())).findFirst().orElseThrow();
		in.readNBytes(length);
	}

	/** A provider that takes the request and says nothing is given up on after {@code llmTimeoutMs}, 1 s
	 *  being the least an agent accepts, and is asked once; one that only keeps the connection alive is not. */
	@IntegrationTest
	@Test
	void silenceEndsACallAndASignOfLifeDoesNot() throws Exception {
		AtomicInteger asked = new AtomicInteger();
		CompletableFuture<Void> finished = new CompletableFuture<>();
		HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		provider.setExecutor(executor);
		provider.createContext("/v1/chat/completions", exchange -> {
			exchange.getRequestBody().readAllBytes();
			boolean silent = asked.incrementAndGet() == 2;
			exchange.getResponseHeaders().set("content-type", "text/event-stream");
			exchange.sendResponseHeaders(200, 0);
			try (var out = exchange.getResponseBody()) {
				if (silent) finished.orTimeout(WAIT_S, TimeUnit.SECONDS).exceptionally(e -> null).join();
				for (int i = 0; i < 6; i++) {
					out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
					out.flush();
					Thread.sleep(400);
				}
				out.write(chunk("ok", "\"stop\""));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		provider.start();
		AString owner = TestEngine.uniqueDID("silent-reply");
		RequestContext ctx = RequestContext.of(owner);
		try {
			createHelper(ctx, "v/ops/llmagent/chat", provider.getAddress().getPort(), 1000);
			Agent agent = engine.getVenueState().users().user(owner).agent("helper");
			Blob session = Blob.fromHex("55550004555500045555000455550004");
			agent.sessions().create(session, owner, null);
			Job alive = chat(ctx, session, "take your time");
			assertEquals(Status.COMPLETE, alive.getStatus(), alive.getErrorMessage());

			Job silent = chat(ctx, session, "anyone there?");
			assertEquals(Status.FAILED, silent.getStatus());
			assertTrue(silent.getErrorMessage().contains(AbstractLLMAdapter.LLM_TIMEOUT_PREFIX), silent.getErrorMessage());
			assertEquals(LangChainAdapter.NO_RESPONSE,
				String.valueOf((Object) RT.getIn(silent.getData(), Fields.ERROR_CODE)), silent.getData().toString());
			assertEquals(2, asked.get(), "a call is sent once");
			assertNotEquals(Agent.SUSPENDED, agent.getStatus());
		} finally {
			finished.complete(null);
			provider.stop(0);
			executor.close();
		}
	}

	/** A relay's own probes, sent so that it notices when Covia hangs up, don't hide a provider gone quiet
	 *  behind it, while the keep-alives it passes on from the provider still count (MODELS.md §5.3). */
	@IntegrationTest
	@Test
	void aRelaysProbesDoNotHideASilentProvider() throws Exception {
		AtomicInteger asked = new AtomicInteger();
		CompletableFuture<Void> hungUp = new CompletableFuture<>();
		HttpServer relay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		var executor = Executors.newVirtualThreadPerTaskExecutor();
		relay.setExecutor(executor);
		relay.createContext("/v1/chat/completions", exchange -> {
			exchange.getRequestBody().readAllBytes();
			boolean stalled = asked.incrementAndGet() == 2;
			exchange.getResponseHeaders().set("content-type", "text/event-stream");
			exchange.getResponseHeaders().set(ModelStream.PROBE_HEADER, ModelStream.PROBE_VERSION);
			exchange.sendResponseHeaders(200, 0);
			try (var out = exchange.getResponseBody()) {
				if (stalled) out.write(chunk("The answer is", "null"));
				for (int i = 0; i < (stalled ? WAIT_S * 5 : 12); i++) {
					out.write(ModelStream.PROBE_LINE.getBytes(StandardCharsets.UTF_8));
					if (!stalled && i % 2 == 0) out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
					out.flush();
					Thread.sleep(200);
				}
				out.write(chunk("ok", "\"stop\""));
			} catch (IOException e) {
				hungUp.complete(null);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		relay.start();
		AString owner = TestEngine.uniqueDID("relayed-reply");
		RequestContext ctx = RequestContext.of(owner);
		try {
			createHelper(ctx, "v/ops/llmagent/chat", relay.getAddress().getPort(), 1000);
			Agent agent = engine.getVenueState().users().user(owner).agent("helper");
			Blob session = Blob.fromHex("55550006555500065555000655550006");
			agent.sessions().create(session, owner, null);
			Job alive = chat(ctx, session, "take your time");
			assertEquals(Status.COMPLETE, alive.getStatus(), alive.getErrorMessage());

			Job stalled = chat(ctx, session, "anyone there?");
			assertEquals(Status.FAILED, stalled.getStatus(), "the probes passed for a provider at work");
			assertTrue(stalled.getErrorMessage().contains(AbstractLLMAdapter.LLM_TIMEOUT_PREFIX), stalled.getErrorMessage());
			hungUp.get(WAIT_S, TimeUnit.SECONDS);
			assertEquals(2, asked.get(), "a call is sent once");
		} finally {
			relay.stop(0);
			executor.close();
		}
	}

	private static void createHelper(RequestContext ctx, String operation, int port, long silenceMs) {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, operation,
				"llmOperation", "v/ops/langchain/openai",
				"url", "http://127.0.0.1:" + port + "/v1",
				"apiKey", "scripted",
				"model", "gpt",
				"llmTimeoutMs", silenceMs,
				"defaultTools", false)), ctx).awaitResult(5000);
	}

	private static int lastProgress(List<Event> events) {
		int last = -1;
		for (int i = 0; i < events.size(); i++) if (AgentEvents.INFERENCE_PROGRESS.equals(events.get(i).type())) last = i;
		return last;
	}

	private static Job chat(RequestContext ctx, Blob session, String message) {
		Job job = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "helper", Fields.SESSION_ID, session, Fields.MESSAGE, message), ctx);
		try {
			job.awaitResult(WAIT_S * 1000);
		} catch (JobFailedException failed) {
			// The caller reads the outcome from the job's status.
		}
		return job;
	}
}
