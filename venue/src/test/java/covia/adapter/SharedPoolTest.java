package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Isolated;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.messaging.MessagingHttp;
import covia.api.Fields;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestServer;

/**
 * Calls to other servers are answered while other code keeps Java's shared
 * thread pool busy. Isolated, because the pool is the whole JVM's.
 */
@Isolated
public class SharedPoolTest {
	private static final int WAIT_S = 10;
	private static final AString OK = Strings.create("ok");

	private final Engine engine = TestServer.ENGINE;
	private final CountDownLatch release = new CountDownLatch(1);
	private RequestContext ctx;
	private HttpServer server;
	private String base;

	@BeforeEach void start(TestInfo info) throws IOException {
		ctx = RequestContext.of(TestEngine.uniqueDID(info));
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		base = "http://localhost:" + server.getAddress().getPort();
		server.createContext("/plain", x -> answer(x, 200, "application/json", "{\"value\":\"ok\"}"));
		server.createContext("/a2a", x -> answer(x, 200, "application/json", """
			{"name":"ok","description":"d","version":"1","capabilities":{},"defaultInputModes":["text"],"defaultOutputModes":["text"],
			"skills":[],"supportedInterfaces":[{"url":"%s/a2a","protocolBinding":"JSONRPC","protocolVersion":"1.0"}]}""".formatted(base)));
		server.createContext("/mcp", this::mcp);
		server.createContext("/v1", this::model);
		server.start();
		for (int i = 0; i < 2 * ForkJoinPool.getCommonPoolParallelism(); i++) {
			ForkJoinPool.commonPool().execute(() -> {
				try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
			});
		}
	}

	@AfterEach void stop() {
		release.countDown();
		server.stop(0);
	}

	private static void answer(HttpExchange exchange, int status, String type, String body) throws IOException {
		// An answer already there when the client looks for it needs no thread to announce it
		LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", type);
		exchange.sendResponseHeaders(status, (bytes.length == 0) ? -1 : bytes.length);
		if (bytes.length > 0) exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	private void mcp(HttpExchange exchange) throws IOException {
		if (!"POST".equals(exchange.getRequestMethod())) {
			answer(exchange, 405, "text/plain", "");
			return;
		}
		ACell message = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		ACell id = RT.getIn(message, Fields.ID);
		if (id == null) {
			answer(exchange, 202, "application/json", "");
			return;
		}
		String result = switch (RT.getIn(message, "method").toString()) {
			case "initialize" -> "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"s\",\"version\":\"1\"}}";
			case "tools/list" -> "{\"tools\":[{\"name\":\"ok\",\"inputSchema\":{\"type\":\"object\"}}]}";
			default -> "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}";
		};
		answer(exchange, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + JSON.print(id) + ",\"result\":" + result + "}");
	}

	private void model(HttpExchange exchange) throws IOException {
		ACell request = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		if (CVMBool.TRUE.equals(RT.getIn(request, "stream"))) {
			answer(exchange, 200, "text/event-stream", """
				data: {"id":"1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}

				data: {"id":"1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

				data: [DONE]

				""");
		} else {
			answer(exchange, 200, "application/json", """
				{"id":"1","object":"chat.completion","model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
				"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""");
		}
	}

	private ACell run(String operation, ACell input) {
		return engine.jobs().invokeOperation(operation, input, ctx).awaitResult(WAIT_S * 1000);
	}

	@Test void mcp() {
		ACell server = Strings.create(base + "/mcp");
		assertEquals(OK, RT.getIn(run("v/ops/mcp/tools-list", Maps.of(Fields.SERVER, server)), "tools", 0, Fields.NAME));
		assertNotNull(run("v/ops/mcp/tools-call", Maps.of(Fields.SERVER, server, Fields.TOOL_NAME, "ok", Fields.ARGUMENTS, Maps.empty())));
	}

	@Test void http() {
		assertEquals(RT.cvm(200L), RT.getIn(run("v/ops/http/get", Maps.of("url", base + "/plain")), Fields.STATUS));
	}

	@Test void a2a() {
		assertEquals(OK, RT.getIn(run("v/ops/a2a/raw/agent-card", Maps.of("url", base + "/a2a")), Fields.NAME));
	}

	@Test void models() {
		AMap<AString, ACell> call = Maps.of("url", base + "/v1", "apiKey", "made-up", "model", "m", "prompt", "hello");
		assertEquals(OK, RT.getIn(run("v/ops/langchain/openai", call), "response"));
		assertEquals(OK, RT.getIn(run("v/ops/langchain/openai", call.assoc(Strings.create("stream"), CVMBool.TRUE)), "response"));
	}

	@Test void messaging() throws Exception {
		assertEquals(OK, RT.getIn(CompletableFuture.supplyAsync(() -> MessagingHttp.get(base + "/plain", "made-up"),
			AAdapter.VIRTUAL_EXECUTOR).get(WAIT_S, TimeUnit.SECONDS), Fields.VALUE));
	}
}
