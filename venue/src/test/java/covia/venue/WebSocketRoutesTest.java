package covia.venue;

import static covia.venue.server.VenueRouteFeature.ADMITTED_USER;
import static covia.venue.server.VenueRouteFeature.AUTHENTICATED_IDENTITY;
import static covia.venue.server.VenueRouteFeature.COVIA_A2A;
import static covia.venue.server.VenueRouteFeature.COVIA_MCP;
import static covia.venue.server.VenueRouteFeature.RATE_LIMITED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.grid.auth.VenueAuth;
import covia.venue.server.AuthMiddleware;
import covia.venue.server.RequestLog;
import covia.venue.server.VenueServer;
import covia.venue.socket.SocketConnection;
import covia.venue.socket.SocketEnd;
import covia.venue.socket.SocketListener;
import covia.venue.socket.SocketSettings;
import covia.venue.socket.SocketTarget;
import io.javalin.config.RoutesConfig;
import io.javalin.websocket.WsContext;

/** The venue policy a WebSocket route gets, over one venue with routes as an embedder adds them. */
@TestInstance(Lifecycle.PER_CLASS)
class WebSocketRoutesTest {

	private static final String OPEN = "/ws/open", IDENTITY = "/ws/identity", USER = "/ws/user",
		LIMITED = "/ws/limited", OWN_CHECK = "/ws/own-check", TOKENS = "/ws/tokens", A2A_TOKENS = "/ws/a2a";
	private static final String APP = "https://app.example", BASE = "https://venue.example/base";
	private static final String ANONYMOUS = "anonymous";
	private static final AString DOCUMENT = Strings.create("w/document");
	private static final ACell MCP_ACCESS = Maps.of("mcp", Maps.of(Fields.TOOLS, Vectors.empty())), A2A_ACCESS = Maps.of("a2a", Maps.empty());

	private final AtomicInteger ownChecks = new AtomicInteger();
	private VenueServer server;

	private static final class Heard implements SocketListener {
		final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

		@Override public CompletionStage<?> message(SocketConnection connection, String text) {
			messages.add(text);
			return null;
		}
	}

	@BeforeAll void launch() {
		server = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory",
			Config.BASE_URL, BASE,
			Config.CORS_ORIGINS, Vectors.of(APP),
			Config.USERS, Maps.of(Config.AUTO_CREATE, false),
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, true, "rps", 1L, "burst", 1L),
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, true))),
			List.of(this::routes));
	}

	@AfterAll void close() { if (server != null) server.close(); }

	/** Each route answers any message with who the venue takes the caller for. */
	private void routes(RoutesConfig routes) {
		routes.wsBeforeUpgrade(OWN_CHECK, ctx -> {
			ownChecks.incrementAndGet();
			if (!"yes".equals(ctx.header("X-Pass"))) {
				ctx.status(409);
				ctx.skipRemainingHandlers();
			}
		});
		routes.ws(OPEN, ws -> ws.onMessage(ctx -> ctx.send(caller(AuthMiddleware.callerContext(ctx)))));
		routes.ws(IDENTITY, ws -> ws.onMessage(ctx -> ctx.send(caller(AuthMiddleware.callerContext(ctx))
			+ "|" + server.authenticator().authenticatedIdentity(ctx) + "|" + server.authenticator().authenticatedUser(ctx))),
			AUTHENTICATED_IDENTITY);
		routes.ws(USER, ws -> ws.onMessage(ctx -> ctx.send(caller(AuthMiddleware.callerContext(ctx)))), ADMITTED_USER);
		routes.ws(LIMITED, ws -> {}, RATE_LIMITED);
		routes.ws(TOKENS, ws -> ws.onMessage(ctx -> ctx.send(mayRead(ctx))), COVIA_MCP);
		routes.ws(A2A_TOKENS, ws -> ws.onMessage(ctx -> ctx.send(mayRead(ctx))), COVIA_A2A);
		routes.ws(OWN_CHECK, ws -> {}, AUTHENTICATED_IDENTITY);
	}

	private static String caller(RequestContext context) {
		AString user = context.getUserDID();
		return (user == null) ? ANONYMOUS : user.toString();
	}

	/** Whether the caller may read the document now, or why it can no longer act. */
	private String mayRead(WsContext ctx) {
		try {
			return String.valueOf(server.getEngine().authorityCovers(AuthMiddleware.callerContext(ctx), DOCUMENT, Capability.CRUD_READ));
		} catch (AuthException refused) {
			return "refused";
		}
	}

	private static SocketConnection connect(VenueServer venue, String path, Map<String, String> headers, SocketListener listener) {
		return SocketConnection.open(new SocketTarget(URI.create("ws://127.0.0.1:" + venue.port() + path), headers),
			SocketSettings.DEFAULT, listener);
	}

	/** Opens a route, asks who is calling, and closes it. */
	private String ask(String path, Map<String, String> headers) throws Exception {
		Heard heard = new Heard();
		try (SocketConnection connection = connect(server, path, headers, heard)) {
			connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
			return ask(connection, heard);
		}
	}

	private static String ask(SocketConnection connection, Heard heard) throws Exception {
		connection.send("who?");
		String answer = heard.messages.poll(10, TimeUnit.SECONDS);
		assertNotNull(answer, "no answer");
		return answer;
	}

	private static SocketEnd end(SocketConnection connection) throws Exception {
		return connection.ended().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	private int refused(String path, Map<String, String> headers) throws Exception { return refused(server, path, headers); }

	private static int refused(VenueServer venue, String path, Map<String, String> headers) throws Exception {
		SocketEnd end = end(connect(venue, path, headers, new Heard()));
		assertEquals(SocketEnd.Kind.REFUSED, end.kind(), end::reason);
		return end.code();
	}

	private static Map<String, String> bearer(String token) { return Map.of("Authorization", "Bearer " + token); }

	private String token(AKeyPair key) { return token(server, key); }

	private static String token(VenueServer server, AKeyPair key) {
		return VenueAuth.keyPair(key, 300).mintToken(server.getEngine().getDIDString().toString());
	}

	@Test void anUnmarkedRouteTakesAnyCallerAsAnonymous() throws Exception {
		assertEquals(ANONYMOUS, ask(OPEN, Map.of()));
		assertEquals(ANONYMOUS, ask(OPEN, bearer(token(AKeyPair.generate()))));
	}

	@Test void anIdentityRouteNeedsAValidCredentialAndKeepsWhoItProved() throws Exception {
		AKeyPair key = AKeyPair.generate();
		AString did = UCAN.toDIDKey(key.getAccountKey());
		assertEquals(401, refused(IDENTITY, Map.of()));
		assertEquals(401, refused(IDENTITY, bearer("not-a-jwt")));
		assertEquals(did + "|" + did + "|" + did, ask(IDENTITY, bearer(token(key))));
	}

	@Test void aUserRouteNeedsAnAdmittedUser() throws Exception {
		AKeyPair key = AKeyPair.generate();
		AString did = UCAN.toDIDKey(key.getAccountKey());
		assertEquals(403, refused(USER, bearer(token(key))));
		server.getEngine().getVenueState().users().create(did);
		assertEquals(did.toString(), ask(USER, bearer(token(key))));
	}

	/** One token a second with a burst of one, so of several at once some are refused however slow they are. */
	@Test void aLimitedRouteRefusesOpeningsBeyondTheRate() throws Exception {
		List<SocketConnection> connections = new ArrayList<>();
		for (int i = 0; i < 5; i++) connections.add(connect(server, LIMITED, Map.of(), new Heard()));
		int limited = 0;
		for (SocketConnection connection : connections) {
			try {
				connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
				connection.close();
			} catch (ExecutionException refused) {
				assertEquals(429, end(connection).code());
				limited++;
			}
		}
		assertTrue(limited > 0 && limited < connections.size(), "refused " + limited);
	}

	@Test void aBrowserPageNeedsAnAllowedOrigin() throws Exception {
		for (String allowed : List.of(APP, "https://venue.example", "https://venue.example:443")) {
			assertEquals(ANONYMOUS, ask(OPEN, Map.of("Origin", allowed)), allowed);
		}
		// The address it was reached at says nothing: a page can have its own name resolve here
		for (String denied : List.of("https://elsewhere.example", "http://venue.example", "null",
				"http://127.0.0.1:" + server.port())) {
			assertEquals(403, refused(OPEN, Map.of("Origin", denied)), denied);
		}
	}

	@Test void aLocalVenueOpensNoSocketUnderAnotherName() throws Exception {
		VenueServer local = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1",
			Config.CORS_ORIGINS, "*"),
			List.of(routes -> routes.ws(OPEN, ws -> {})));
		try {
			assertEquals(101, upgradeStatus(local, "localhost:" + local.port()));
			assertEquals(421, upgradeStatus(local, "elsewhere.example:" + local.port()));
		} finally {
			local.close();
		}
	}

	/** The status an upgrade gets when it names {@code host}, over a plain socket since a client sets that itself. */
	private static int upgradeStatus(VenueServer venue, String host) throws Exception {
		try (Socket socket = new Socket("127.0.0.1", venue.port())) {
			socket.setSoTimeout(10_000);
			socket.getOutputStream().write(String.join("\r\n",
				"GET " + OPEN + " HTTP/1.1",
				"Host: " + host,
				"Origin: http://" + host,
				"Connection: Upgrade",
				"Upgrade: websocket",
				"Sec-WebSocket-Version: 13",
				"Sec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==",
				"", "").getBytes(StandardCharsets.US_ASCII));
			String status = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
			return Integer.parseInt(status.split(" ")[1]);
		}
	}

	/** The client for sockets shows only a refusal's status, so this asks as one would and reads the rest. */
	@Test void aRefusalSaysWhyAsAnHttpRouteDoes() throws Exception {
		HttpResponse<String> refusal = TestHTTP.CLIENT.send(HttpRequest.newBuilder(
				URI.create("http://127.0.0.1:" + server.port() + IDENTITY))
			.header("Sec-WebSocket-Version", "13").timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
		assertEquals(401, refusal.statusCode());
		assertTrue(refusal.headers().firstValue("WWW-Authenticate").isPresent());
		assertTrue(refusal.headers().firstValue(RequestLog.HEADER).isPresent());
		assertTrue(refusal.headers().firstValue("Content-Type").orElse("").contains("json"), refusal.headers()::toString);
		assertTrue(refusal.body().contains("401"), refusal.body());
	}

	@Test void aRoutesOwnCheckRunsAfterTheVenues() throws Exception {
		assertEquals(401, refused(OWN_CHECK, Map.of("X-Pass", "yes")));
		assertEquals(0, ownChecks.get(), "nobody signed in, so the route is not asked");
		Map<String, String> headers = new HashMap<>(bearer(token(AKeyPair.generate())));
		assertEquals(409, refused(OWN_CHECK, headers));
		headers.put("X-Pass", "yes");
		try (SocketConnection connection = connect(server, OWN_CHECK, headers, new Heard())) {
			connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
		}
		assertEquals(2, ownChecks.get());
	}

	/** What the caller may do is read for each message, so a socket does not keep what it opened with. */
	@Test void anOpenSocketFollowsItsCallersAuthority() throws Exception {
		RequestContext owner = RequestContext.of(UCAN.toDIDKey(AKeyPair.generate().getAccountKey()));
		server.getEngine().getVenueState().users().create(owner.getUserDID());
		AString name = Strings.create("socket-caller");
		Heard heard = new Heard();
		try (SocketConnection connection = connect(server, TOKENS, reader(owner, name, MCP_ACCESS), heard)) {
			connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
			assertEquals("true", ask(connection, heard));
			run("v/ops/token/update", Maps.of(Fields.NAME, name,
				Fields.CAPS, Vectors.of(Capability.create(Strings.create("w/other"), Capability.CRUD_READ))), owner);
			assertEquals("false", ask(connection, heard));
			run("v/ops/token/delete", Maps.of(Fields.NAME, name), owner);
			assertEquals("refused", ask(connection, heard));
		}
	}

	/** Each token has an owner of its own, since the venue lets a caller open one socket a second. */
	@Test void anAccessTokenOpensOnlyTheRoutesItIsFor() throws Exception {
		Map<String, String> mcp = reader(newUser(), Strings.create("for-mcp"), MCP_ACCESS);
		Map<String, String> a2a = reader(newUser(), Strings.create("for-a2a"), A2A_ACCESS);
		assertEquals("true", ask(TOKENS, mcp));
		assertEquals("true", ask(A2A_TOKENS, a2a));
		assertEquals(401, refused(A2A_TOKENS, mcp));
		assertEquals(401, refused(TOKENS, a2a));
	}

	private RequestContext newUser() {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		server.getEngine().getVenueState().users().create(did);
		return RequestContext.of(did);
	}

	/** The header of a new access token of {@code owner}'s, which may read the document. */
	private Map<String, String> reader(RequestContext owner, AString name, ACell access) {
		ACell made = run("v/ops/token/create", Maps.of(Fields.NAME, name, Fields.ACCESS, access,
			Fields.CAPS, Vectors.of(Capability.create(DOCUMENT, Capability.CRUD_READ))), owner);
		return bearer(RT.getIn(made, Fields.TOKEN).toString());
	}

	private ACell run(String operation, ACell input, RequestContext caller) {
		return server.getEngine().jobs().invokeOperation(operation, input, caller).awaitResult(5_000);
	}

	/** A socket is checked at its opening: it outlives its credential, with which no other opens. */
	@Test void anOpenSocketOutlivesItsCredentialAndFailedSignInsAreThrottled() throws Exception {
		DrivenClock clock = DrivenClock.at(Instant.now());
		AKeyPair key = AKeyPair.generate();
		String did = UCAN.toDIDKey(key.getAccountKey()).toString();
		VenueServer venue = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, true, "authFailureBurst", 1L, "authFailuresPerMinute", 1L)),
			null, List.of(routes -> routes.ws(IDENTITY, ws -> ws.onMessage(ctx ->
				ctx.send(caller(AuthMiddleware.callerContext(ctx)))), AUTHENTICATED_IDENTITY)), null, clock);
		try {
			Map<String, String> credential = bearer(token(venue, key));
			Heard heard = new Heard();
			try (SocketConnection connection = connect(venue, IDENTITY, credential, heard)) {
				connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
				assertEquals(did, ask(connection, heard));
				clock.advance(Duration.ofHours(1).toMillis());
				assertEquals(401, refused(venue, IDENTITY, credential));
				assertEquals(did, ask(connection, heard));
				assertEquals(429, refused(venue, IDENTITY, credential), "its one allowed failure is spent");
			}
		} finally {
			venue.close();
		}
	}

	@Test void closingTheVenueTellsItsSockets() throws Exception {
		BlockingQueue<Integer> heardByRoute = new LinkedBlockingQueue<>();
		CountDownLatch open = new CountDownLatch(1);
		VenueServer venue = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory"), List.of(routes ->
			routes.ws(OPEN, ws -> {
				ws.onConnect(ctx -> open.countDown());
				ws.onClose(ctx -> heardByRoute.add(ctx.status()));
			})));
		SocketConnection connection;
		try {
			connection = connect(venue, OPEN, Map.of(), new Heard());
			connection.opened().toCompletableFuture().get(10, TimeUnit.SECONDS);
			assertTrue(open.await(10, TimeUnit.SECONDS), "the client hears first that it is open");
		} finally {
			venue.close();
		}
		SocketEnd end = end(connection);
		assertEquals(SocketEnd.Kind.CLOSED, end.kind(), end::reason);
		assertEquals(1001, end.code());
		assertEquals(1001, heardByRoute.poll(10, TimeUnit.SECONDS));
	}
}
