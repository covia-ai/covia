package covia.venue.relay;

import static covia.venue.server.VenueRouteFeature.AUTHENTICATED_IDENTITY;
import static covia.venue.server.VenueRouteFeature.RATE_LIMITED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import convex.auth.jwt.JWT;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.restapi.mcp.McpProtocol;
import covia.api.Fields;
import covia.grid.Job;
import covia.lattice.Caps;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestHTTP;
import covia.venue.TestSignal;
import covia.venue.VenueClock;
import covia.venue.api.MCP;
import covia.venue.server.RelayedRequests;
import covia.venue.server.VenueServer;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;
import io.javalin.http.Context;

/**
 * An application's own MCP server on its venue (EMBEDDING.md), reached on this
 * machine and, through a relay, from outside. One venue, with public access and
 * rate limiting on.
 */
class RelayedMcpTest {

	/** Adds a tool of the application's to the venue's. */
	private static final class AppMcp extends MCP {
		AppMcp(Engine engine) { super(engine); }

		@Override protected AVector<AMap<AString, ACell>> tools(Context ctx) {
			return super.tools(ctx).conj(Maps.of(Fields.NAME, "whoami", Fields.DESCRIPTION, "Says who is calling",
				"inputSchema", Maps.of(Fields.TYPE, "object")));
		}

		@Override protected AMap<AString, ACell> callTool(ToolCall call) throws Exception {
			if (!Strings.create("whoami").equals(call.name())) return super.callTool(call);
			return McpProtocol.toolSuccess(Maps.of(
				"caller", call.caller().getAuthorityDID(),
				"transport", RT.getIn(call.caller().getRoute(), 0, Fields.TRANSPORT),
				"relayed", RelayedRequests.isRelayed(call.request())));
		}
	}

	private static final AKeyPair KEY = AKeyPair.generate();
	private static final AString CALLER = did(KEY);
	private static final int FAILURES = 3;
	private static final RelaySettings SETTINGS = RelaySettings.DEFAULT;

	private static VenueServer venue;
	private static Function<RelayRequest, RelayAnswer> relayed;

	@BeforeAll static void launch() {
		venue = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory", Config.BIND_ADDRESS, "127.0.0.1",
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, true, "authFailureBurst", FAILURES, "authFailuresPerMinute", 1),
			Fields.MCP, Maps.of("includePathPrefixes", Vectors.of("v/ops/", "v/test/ops/"), "includeAdapters", Vectors.of("*")),
			Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0),
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, true))),
			null, List.of(), null, VenueClock.SYSTEM, AppMcp::new);
		relayed = venue.relayedMcp(SETTINGS);
	}

	@AfterAll static void close() { venue.close(); }

	private static AString did(AKeyPair key) { return convex.auth.did.DID.forKey(key.getAccountKey()); }

	private static String token() { return token(KEY, venue); }

	private static String token(AKeyPair key, VenueServer server) {
		long now = System.currentTimeMillis() / 1000;
		return JWT.signPublic(Maps.of(JWT.SUB, did(key), JWT.ISS, did(key), JWT.AUD, server.getEngine().getDIDString(),
			JWT.IAT, now, JWT.EXP, now + 300), key).toString();
	}

	private static String request(String method, String params) {
		return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
	}

	private static final String WHOAMI = request("tools/call", "{\"name\":\"whoami\",\"arguments\":{}}");

	private static RelayRequest post(String bearer, String body) {
		Map<String, String> headers = new HashMap<>(Map.of("Content-Type", "application/json"));
		if (bearer != null) headers.put("Authorization", "Bearer " + bearer);
		return new RelayRequest("mcp", "POST", headers, body);
	}

	/** A request made on this machine. */
	private static HttpResponse<String> local(RelayRequest request, String... more) throws Exception {
		HttpRequest.Builder http = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + venue.port() + "/mcp"))
			.POST(HttpRequest.BodyPublishers.ofString(request.body()));
		request.headers().forEach(http::header);
		if (more.length > 0) http.headers(more);
		return TestHTTP.CLIENT.send(http.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static ACell result(String body, Object... path) {
		ACell result = RT.getIn(JSON.parse(body), "result");
		assertNotNull(result, body);
		return RT.getIn(result, path);
	}

	private static ACell told(String body) { return result(body, "structuredContent"); }

	private static boolean offers(String body, String tool) {
		return RT.ensureVector(result(body, "tools")).stream()
			.anyMatch(entry -> Strings.create(tool).equals(RT.getIn(entry, Fields.NAME)));
	}

	@Test void anAppsToolsStandBesideTheVenues() throws Exception {
		String listed = local(post(token(), request("tools/list", "{}"))).body();
		assertTrue(offers(listed, "whoami"));
		assertTrue(offers(listed, "covia_read"), listed);

		ACell told = told(local(post(token(), WHOAMI)).body());
		assertEquals(CALLER, RT.getIn(told, "caller"));
		assertEquals(Strings.create("http"), RT.getIn(told, "transport"));
		String batch = local(post(token(), "[" + WHOAMI + "]")).body();
		assertEquals(CALLER, RT.getIn(JSON.parse(batch), 0, "result", "structuredContent", "caller"), "in a batch too");
		String venues = local(post(token(), request("tools/call", "{\"name\":\"covia_read\",\"arguments\":{\"path\":\"w\"}}"))).body();
		assertNotNull(result(venues, "content"));
	}

	@Test void anAccessTokenReachesOnlyTheToolsItLists() throws Exception {
		Job made = venue.getEngine().jobs().invokeOperation("v/ops/mcp/create-token", Maps.of(Fields.NAME, "narrow",
			Fields.TOOLS, Vectors.of("v/ops/covia/read"), Fields.CAPS, Caps.UNRESTRICTED), RequestContext.of(CALLER));
		String bearer = RT.getIn(made.awaitResult(10_000), Fields.TOKEN).toString();
		assertFalse(offers(local(post(bearer, request("tools/list", "{}"))).body(), "whoami"));
		for (String body : List.of(local(post(bearer, WHOAMI)).body(), relayed.apply(post(bearer, WHOAMI)).body())) {
			assertNull(RT.getIn(JSON.parse(body), "result"), body);
		}
	}

	@Test void aRelayedCallReachesTheSameServerAsItself() {
		RelayAnswer answer = relayed.apply(post(token(), WHOAMI));
		assertEquals(200, answer.status(), answer.body());
		ACell told = told(answer.body());
		assertEquals(CALLER, RT.getIn(told, "caller"));
		assertEquals(Strings.create("relay"), RT.getIn(told, "transport"));
		assertEquals(convex.core.data.prim.CVMBool.TRUE, RT.getIn(told, "relayed"));

		RelayAnswer opened = relayed.apply(post(token(), request("initialize", "{}")));
		String session = opened.header("Mcp-Session-Id");
		assertNotNull(session);
		RelayRequest end = new RelayRequest("mcp", "DELETE", Map.of("Authorization", "Bearer " + token(), "Mcp-Session-Id", session), "");
		assertTrue(relayed.apply(end).status() < 300);
	}

	@Test void aRelayedCallerAlwaysSignsIn() throws Exception {
		assertEquals(200, local(post(null, WHOAMI)).statusCode(), "public access is on");
		RelayAnswer refused = relayed.apply(post(null, WHOAMI));
		assertEquals(401, refused.status());
		assertFalse(refused.header("WWW-Authenticate").contains("127.0.0.1"), "this machine's address is no use to it");
	}

	@Test void nothingElseCanMakeARelaysMark() throws Exception {
		ACell told = told(local(post(token(), WHOAMI), "Covia-Relayed", "guess 1000").body());
		assertEquals(Strings.create("http"), RT.getIn(told, "transport"));
		Map<String, String> headers = new HashMap<>(post(token(), WHOAMI).headers());
		headers.put("Covia-Relayed", "guess 1000");
		headers.put("X-Forwarded-For", "203.0.113.9");
		told = told(relayed.apply(new RelayRequest("mcp", "POST", headers, WHOAMI)).body());
		assertEquals(Strings.create("relay"), RT.getIn(told, "transport"));
	}

	@Test void badCredentialsThroughARelayDoNotLockOutThisMachine() throws Exception {
		VenueServer own = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory", Config.BIND_ADDRESS, "127.0.0.1",
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, true, "authFailureBurst", FAILURES, "authFailuresPerMinute", 1),
			Fields.MCP, Maps.empty(), Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0)));
		try {
			Function<RelayRequest, RelayAnswer> through = own.relayedMcp(SETTINGS);
			for (int i = 0; i < FAILURES; i++) assertEquals(401, through.apply(post("wrong", WHOAMI)).status());
			assertEquals(429, through.apply(post("wrong", WHOAMI)).status());
			HttpRequest local = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + own.port() + "/mcp"))
				.header("Authorization", "Bearer wrong").POST(HttpRequest.BodyPublishers.ofString(WHOAMI)).build();
			assertEquals(401, TestHTTP.CLIENT.send(local, HttpResponse.BodyHandlers.ofString()).statusCode());
		} finally {
			own.close();
		}
	}

	@Test void aRelayOffersNoStream() {
		assertEquals(405, relayed.apply(new RelayRequest("mcp", "GET", post(token(), "").headers(), "")).status());
	}

	/** Its caller is given the job while it still waits, rather than a timeout that says nothing of it. */
	@Test void aCallThatOutlastsItsRelayLeavesTheJobToCollect() {
		RelaySettings brief = SETTINGS.withCalls(8, 1 << 20, 400);
		RelayAnswer answer = venue.relayedMcp(brief).apply(post(token(), request("tools/call", "{\"name\":\"test_never\",\"arguments\":{}}")));
		assertEquals(200, answer.status(), answer.body());
		assertTrue(answer.body().contains("Job ID"), answer.body());
	}

	/** A public venue with the relay on routes of its own, which a private one links to, signing in as itself. */
	@Test void aCallCrossesTheWholeWayEitherWay() throws Exception {
		TestSignal changes = new TestSignal();
		RelayServer relay = new RelayServer(SETTINGS, peer -> CALLER.equals(peer) ? null : "Not a member");
		relay.changed = changes::signal;
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory", Config.BIND_ADDRESS, "127.0.0.1",
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, true), Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0)), List.of(routes -> {
				relay.register(routes, "/app/link", AUTHENTICATED_IDENTITY, RATE_LIMITED);
				// As behind a proxy that passes no WebSocket
				routes.wsBeforeUpgrade("/app/polled", ctx -> {
					ctx.status(502);
					ctx.skipRemainingHandlers();
				});
				relay.register(routes, "/app/polled", AUTHENTICATED_IDENTITY, RATE_LIMITED);
			}));
		try (relay) {
			for (String path : List.of("/app/link", "/app/polled")) {
				try (RelayClient client = link(server, path, KEY)) {
					changes.await("the link", () -> relay.process(CALLER) != null);
					RelayAnswer answer = relay.call(CALLER, post(token(), WHOAMI)).get(10, TimeUnit.SECONDS);
					assertEquals(CALLER, RT.getIn(told(answer.body()), "caller"));
					assertEquals(path.endsWith("polled"), client.polling());
				}
				changes.await("leaving", () -> !relay.connected(CALLER));
			}

			AKeyPair stranger = AKeyPair.generate();
			TestSignal refused = new TestSignal();
			try (RelayClient client = link(server, "/app/link", stranger)) {
				client.changed = refused::signal;
				refused.await("the refusal", () -> client.state() == RelayClient.State.FAILING);
				assertFalse(relay.connected(did(stranger)));
			}
		} finally {
			server.close();
		}
	}

	private static RelayClient link(VenueServer server, String path, AKeyPair key) {
		RelayClient client = new RelayClient(() -> new SocketTarget(URI.create("ws://127.0.0.1:" + server.port() + path),
				Map.of("Authorization", "Bearer " + token(key, server))),
			SETTINGS.withSocket(SocketSettings.DEFAULT.withRetry(10, 10)), Map.of("mcp", relayed));
		client.start();
		return client;
	}
}
