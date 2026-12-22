package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
			createHelper(ctx, operation, provider, WAIT_S * 1000);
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
			createHelper(ctx, "v/ops/llmagent/chat", provider, 1000);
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

	private static void createHelper(RequestContext ctx, String operation, HttpServer provider, long silenceMs) {
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "helper",
			Fields.CONFIG, Maps.of(
				Fields.OPERATION, operation,
				"llmOperation", "v/ops/langchain/openai",
				"url", "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1",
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
