package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.Hashing;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.test.IntegrationTest;
import covia.exception.ConfigurationException;
import io.javalin.util.JavalinBindException;
import covia.api.Fields;
import covia.exception.ResponseException;
import covia.grid.AContent;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.grid.impl.BlobContent;
import covia.venue.server.SecurityHeaders;
import covia.venue.server.VenueServer;

@TestInstance(Lifecycle.PER_CLASS)
public class VenueServerTest {
	
	static final int PORT=TestServer.PORT;
	static final String BASE_URL=TestServer.BASE_URL;
	
	VenueServer venueServer;
	Engine venue;
	VenueHTTP covia;

	@TempDir
	Path tempDir;
	
	@BeforeAll
	public void setupServer() throws Exception {
		venueServer=TestServer.SERVER;
		venue=TestServer.ENGINE;
		covia = TestServer.COVIA;
	}

	@Test
	public void adapterOperationDiscoveryIsAdditiveToTheLegacyApi() throws Exception {
		HttpResponse<String> all = TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI(BASE_URL + "/api/v1/operations")).GET().build(), HttpResponse.BodyHandlers.ofString());
		assertEquals(200, all.statusCode());
		AVector<?> legacy = RT.ensureVector(JSON.parse(all.body()));
		assertNotNull(legacy, "existing SDKs still receive an array of named summaries");
		assertTrue(legacy.count() > 0);
		for (ACell entry : legacy) {
			assertTrue(RT.getIn(entry, "name") instanceof AString);
			assertTrue(RT.getIn(entry, "asset") instanceof AString);
		}
		for (String name : new String[] {"skills", "agent", "project"}) {
			HttpResponse<String> scoped = TestHTTP.CLIENT.send(HttpRequest.newBuilder()
				.uri(new URI(BASE_URL + "/api/v1/adapters/" + name + "/operations")).GET().build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, scoped.statusCode());
			AMap<AString, ACell> operations = RT.ensureMap(JSON.parse(scoped.body()));
			assertEquals(venue.getAdapter(name).getOperations(), operations);
			for (ACell metadata : operations.values()) {
				assertTrue(RT.getIn(metadata, Fields.OPERATION) instanceof AMap);
			}
		}
		HttpResponse<String> absent = TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI(BASE_URL + "/api/v1/adapters/nonexistent-discovery-adapter/operations")).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(404, absent.statusCode());
	}

	@Test
	public void adapterOperationDiscoveryTracksLiveAdapterLifecycle() throws Exception {
		class DiscoveryAdapter extends covia.adapter.AAdapter {
			private final String operationName;
			DiscoveryAdapter(String operationName) { this.operationName = operationName; }
			@Override public String getName() { return "discovery-http"; }
			@Override public String getDescription() { return "HTTP discovery probe"; }
			@Override protected void installAssets() {
				installOperation(operationName, Maps.of("operation", Maps.of("adapter", "discovery-http:echo")));
			}
			@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
					AMap<AString, ACell> metadata, ACell input) {
				return CompletableFuture.completedFuture(input);
			}
		}
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1"));
		try {
			Engine engine = server.getEngine();
			engine.registerAdapter(new DiscoveryAdapter("before"));
			HttpRequest request = HttpRequest.newBuilder()
				.uri(new URI("http://127.0.0.1:" + server.port() + "/api/v1/adapters/discovery-http/operations"))
				.GET().timeout(Duration.ofSeconds(5)).build();
			HttpResponse<String> initial = TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, initial.statusCode());
			assertNotNull(RT.getIn(JSON.parse(initial.body()), "before", "operation"));
			engine.disableAdapter("discovery-http");
			assertEquals(404, TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
			engine.enableAdapter("discovery-http");
			HttpResponse<String> enabled = TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, enabled.statusCode());
			assertEquals(JSON.parse(initial.body()), JSON.parse(enabled.body()));
			engine.registerAdapter(new DiscoveryAdapter("after"));
			HttpResponse<String> replaced = TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, replaced.statusCode());
			ACell metadata = JSON.parse(replaced.body());
			assertNull(RT.getIn(metadata, "before"));
			assertNotNull(RT.getIn(metadata, "after", "operation"));
			engine.removeAdapter("discovery-http");
			assertEquals(404, TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
		} finally { server.close(); }
	}

	@Test
	public void aVenueShuttingDownAnswers503() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1"));
		try {
			// Admission closes first in a shutdown, while the listener may still answer.
			server.getEngine().jobs().beginShutdown();
			for (String route : new String[] { "invoke", "run" }) {
				HttpRequest request = HttpRequest.newBuilder()
					.uri(new URI("http://127.0.0.1:" + server.port() + "/api/v1/" + route))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(
						"{\"operation\":\"v/ops/covia/read\",\"input\":{\"path\":\"w/x\"}}"))
					.timeout(Duration.ofSeconds(5)).build();
				HttpResponse<String> resp = TestHTTP.CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
				assertEquals(503, resp.statusCode(), route + ": " + resp.body());
			}
		} finally { server.close(); }
	}

	@Test
	public void closingAVenueClosesTheHostItOpened() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1",
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, false))));
		var host = server.getHost();
		try {
			assertNotNull(host);
			host.checkpoint(); // an embedder may checkpoint the venue's host while it runs
		} finally { server.close(); }
		assertThrows(IllegalStateException.class, host::sync, "the venue closes the host it opened");
		assertNull(server.getHost());
		server.close(); // closing again changes nothing
	}

	@Test
	public void adapterOperationDiscoveryRequiresAuthenticationOnPrivateVenues() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1",
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, false))));
		try {
			for (String path : new String[] {"operations", "adapters/skills/operations"}) {
				HttpResponse<String> response = TestHTTP.CLIENT.send(HttpRequest.newBuilder()
					.uri(new URI("http://127.0.0.1:" + server.port() + "/api/v1/" + path))
					.GET().timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
				assertEquals(401, response.statusCode(), path);
			}
		} finally { server.close(); }
	}

	@Test
	public void testOperatorRootPageRedirectKeepsBuiltInIndex() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.ROOT_PAGE, Maps.of(
				Config.REDIRECT, Strings.create("https://operator.example/"))));
		try {
			HttpClient client = TestHTTP.CLIENT;
			HttpResponse<String> root = client.send(HttpRequest.newBuilder()
				.uri(new URI("http://127.0.0.1:" + server.port() + "/"))
				.GET().timeout(Duration.ofSeconds(5)).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(302, root.statusCode());
			assertEquals("https://operator.example/",
				root.headers().firstValue("location").orElse(null));

			HttpResponse<String> builtIn = client.send(HttpRequest.newBuilder()
				.uri(new URI("http://127.0.0.1:" + server.port() + "/index.html"))
				.GET().timeout(Duration.ofSeconds(5)).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, builtIn.statusCode());
			assertTrue(builtIn.body().contains("Covia AI"));
		} finally {
			server.close();
		}
	}

	@Test
	public void testOperatorRootPageFile() throws Exception {
		Path page = tempDir.resolve("operator-index.html");
		Files.writeString(page, "<!doctype html><title>Operator</title><h1>Mine</h1>");
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.ROOT_PAGE, Maps.of(
				Config.FILE, Strings.create(page.toString()))));
		try {
			HttpResponse<String> root = TestHTTP.CLIENT.send(
				HttpRequest.newBuilder()
					.uri(new URI("http://127.0.0.1:" + server.port() + "/"))
					.GET().timeout(Duration.ofSeconds(5)).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, root.statusCode());
			assertTrue(root.headers().firstValue("content-type").orElse("")
				.startsWith("text/html"));
			assertTrue(root.body().contains("<h1>Mine</h1>"));
		} finally {
			server.close();
		}
	}

	/** Waits for the venue's Job to reach {@code expected}, then has the client read it. */
	private void awaitClientStatus(Job job, AString expected) throws Exception {
		Job served = venue.jobs().getJob(job.getID());
		assertNotNull(served, "the venue holds the started Job");
		TestEngine.awaitJob(served, j -> expected.equals(j.getStatus()), 10_000,
			() -> "venue job did not reach " + expected);
		covia.updateJobStatus(job);
		assertEquals(expected, job.getStatus());
	}

	@Test
	public void testConfigPageExposesOnlyPublicSummary() throws Exception {
		String clientId = "oauth-client-id-marker";
		String clientSecret = "oauth-client-secret-marker";
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESS, "127.0.0.1",
			Config.NAME, "redaction-test-venue",
			Config.AUTH, Maps.of(
				Config.OAUTH, Maps.of(
					"github", Maps.of(
						Config.CLIENT_ID, clientId,
						Config.CLIENT_SECRET, clientSecret)))));
		try {
			HttpResponse<String> response = TestHTTP.CLIENT.send(
				HttpRequest.newBuilder()
					.uri(new URI("http://127.0.0.1:" + server.port() + "/config"))
					.GET().timeout(Duration.ofSeconds(5)).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, response.statusCode());
			assertTrue(response.body().contains("redaction-test-venue"),
				"the public venue name should remain useful");
			assertFalse(response.body().contains(clientId),
				"the page must not dump OAuth configuration");
			assertFalse(response.body().contains(clientSecret),
				"the page must never expose OAuth secrets");
		} finally {
			server.close();
		}
	}
	
	/**
	 * Private Network Access default follows the bind (covia#286, refining
	 * covia#130). A non-loopback venue keeps it OFF — emitting it would let a
	 * public web origin reach a private-network venue from the browser. A
	 * loopback-bound venue answers PNA preflights so the "hosted page → your own
	 * localhost venue" flow works; an explicit setting overrides either way.
	 */
	@Test public void testPrivateNetworkHeaderFollowsBind() throws Exception {
		// The shared TestServer sets no bindAddress → all-interfaces → PNA off.
		HttpClient client = TestHTTP.CLIENT;
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/status"))
			.GET().timeout(Duration.ofSeconds(10)).build();
		HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
		assertTrue(resp.headers().firstValue("access-control-allow-private-network").isEmpty(),
			"PNA header must not be emitted on a non-loopback bind");

		// Default OFF for a non-loopback bind (empty config = all interfaces).
		assertFalse(new Config(Maps.empty()).isAllowPrivateNetwork(),
			"default off when not loopback-bound");
		// Default ON for a loopback bind — the localhost first-touch flow.
		assertTrue(new Config(Maps.of(Config.BIND_ADDRESS, Strings.create("127.0.0.1")))
			.isAllowPrivateNetwork(), "loopback bind answers PNA by default");
		// Explicit setting overrides the bind default in both directions.
		assertTrue(new Config(Maps.of(Config.ALLOW_PRIVATE_NETWORK, CVMBool.TRUE))
			.isAllowPrivateNetwork(), "explicit true overrides a non-loopback bind");
		assertFalse(new Config(Maps.of(
				Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
				Config.ALLOW_PRIVATE_NETWORK, CVMBool.FALSE))
			.isAllowPrivateNetwork(), "explicit false overrides a loopback bind");
	}

	/**
	 * End-to-end #286: a loopback-bound venue answers PNA preflights with
	 * Access-Control-Allow-Private-Network: true, so a hosted https page can
	 * reach the user's own localhost venue instead of failing with TypeError.
	 * The hosted page must be a listed origin: a loopback venue's CORS default
	 * is loopback only (security#60).
	 */
	@Test public void testLoopbackVenueAnswersPnaPreflight() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.CORS_ORIGINS, Vectors.of(Strings.create("loopback"),
				Strings.create("https://demo.example"))));
		try {
			HttpResponse<String> preflight = corsPreflight(server, "https://demo.example");
			assertEquals(204, preflight.statusCode());
			assertEquals("true", preflight.headers()
				.firstValue("access-control-allow-private-network").orElse(null),
				"a loopback venue must answer PNA preflights by default (#286)");
		} finally {
			server.close();
		}
	}

	@Test public void testCorsOriginListAndPreflight() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.CORS_ORIGINS, Vectors.of(
				Strings.create("https://app.example"),
				Strings.create("https://admin.example"))));
		try {
			for (String origin : new String[] {"https://app.example", "https://admin.example"}) {
				HttpResponse<String> response = corsGet(server, origin);
				assertEquals(200, response.statusCode(), response.body());
				assertEquals(origin, response.headers()
					.firstValue("access-control-allow-origin").orElse(null));
			}

			for (String origin : new String[] {"https://evil.example", "null"}) {
				HttpResponse<String> denied = corsGet(server, origin);
				assertEquals(403, denied.statusCode(), origin);
				assertEquals(VenueServer.CORS_ORIGIN_DENIED,
					RT.ensureString(RT.getIn(JSON.parse(denied.body()), "detail")).toString());
				assertTrue(denied.headers().firstValue("access-control-allow-origin").isEmpty());
			}

			HttpResponse<String> preflight = corsPreflight(server, "https://app.example");
			assertEquals(204, preflight.statusCode());
			assertEquals("https://app.example", preflight.headers()
				.firstValue("access-control-allow-origin").orElse(null));
			assertTrue(preflight.headers().firstValue("vary").orElse("").contains("Origin"));

			// Preflight is global, not REST-only: browser MCP clients need the
			// same policy and headers before their JSON-RPC POST.
			HttpResponse<String> mcpPreflight = corsPreflight(
				server, "https://app.example", "/mcp");
			assertEquals(204, mcpPreflight.statusCode());
			assertEquals("https://app.example", mcpPreflight.headers()
				.firstValue("access-control-allow-origin").orElse(null));
		} finally {
			server.close();
		}
	}

	@Test public void testCorsLoopbackIsLiteralAndAllowsAnyPort() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.CORS_ORIGINS, Strings.create("loopback")));
		try {
			for (String origin : new String[] {
					"http://localhost:3000", "https://127.0.0.1:9443", "http://[::1]:8080"}) {
				HttpResponse<String> response = corsGet(server, origin);
				assertEquals(200, response.statusCode(), origin);
				assertEquals(origin, response.headers()
					.firstValue("access-control-allow-origin").orElse(null));
			}
			for (String origin : new String[] {
					"http://localhost.evil:3000", "http://127.0.0.2:3000"}) {
				HttpResponse<String> response = corsGet(server, origin);
				assertEquals(403, response.statusCode(), origin);
				assertTrue(response.headers().firstValue("access-control-allow-origin").isEmpty());
			}
		} finally {
			server.close();
		}
	}

	/**
	 * The browser hardening headers are defaults on the venue's own sign-in
	 * page and content endpoints, and on nothing else: an embedder's routes
	 * keep their own policy, or none (#537, #569).
	 */
	@Test public void testSecurityHeadersAreVenueDefaultsOnly() throws Exception {
		AMap<AString, ACell> login = Maps.of(Config.OAUTH, Maps.of("google",
			Maps.of(Config.CLIENT_ID, "cid", Config.CLIENT_SECRET, "secret")));
		java.util.function.Consumer<io.javalin.config.RoutesConfig> embedder = routes -> {
			// An embedder page with its own policy, and one that states none.
			routes.get("/embedder/strict", ctx -> {
				ctx.header("Content-Security-Policy", "default-src 'none'; script-src 'self'");
				ctx.header("X-Frame-Options", "SAMEORIGIN");
				ctx.html("<p>strict</p>");
			});
			routes.get("/embedder/plain", ctx -> ctx.html("<p>plain</p>"));
			// An embedder that wants the floor on its own responses applies it itself.
			routes.get("/embedder/floor", ctx -> {
				ctx.header("Referrer-Policy", "same-origin");
				SecurityHeaders.response(ctx, new Config(Maps.empty()));
				ctx.result("ok");
			});
		};
		VenueServer server = VenueServer.launch(
			Maps.of(Config.PORT, CVMLong.create(0), Config.STORE, "memory", Config.AUTH, login), List.of(embedder));
		try {
			// The venue's sign-in page carries the defaults.
			HttpResponse<String> page = plainGet(server, "/login");
			assertEquals(200, page.statusCode(), page.body());
			assertEquals("DENY", page.headers().firstValue("x-frame-options").orElse(null));
			assertEquals("frame-ancestors 'none'", page.headers().firstValue("content-security-policy").orElse(null));
			assertEquals("no-referrer", page.headers().firstValue("referrer-policy").orElse(null));

			// Stored bytes leave with nosniff (an anonymous read names the public user's own a/).
			Engine engine = server.getEngine();
			convex.core.data.Hash stored = engine.storeUserAsset(
				Strings.create("{\"name\":\"sniff\",\"content\":{\"contentType\":\"text/plain\"}}"),
				Blob.wrap("<html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
				RequestContext.of(engine.publicPrincipal()));
			HttpResponse<String> content = plainGet(server, "/api/v1/content/" + stored.toHexString());
			assertEquals(200, content.statusCode(), content.body());
			assertEquals("nosniff", content.headers().firstValue("x-content-type-options").orElse(null));

			// Everything else is left alone: the API, the venue's root page, an embedder's page.
			for (String path : new String[] {"/api/v1/status", "/index.html", "/embedder/plain"}) {
				HttpResponse<String> other = plainGet(server, path);
				assertEquals(200, other.statusCode(), path);
				assertTrue(other.headers().firstValue("x-frame-options").isEmpty(), path);
				assertTrue(other.headers().firstValue("content-security-policy").isEmpty(), path);
				assertTrue(other.headers().firstValue("x-content-type-options").isEmpty(), path);
				assertTrue(other.headers().firstValue("referrer-policy").isEmpty(), path);
			}
			HttpResponse<String> strict = plainGet(server, "/embedder/strict");
			assertEquals(200, strict.statusCode());
			assertEquals("default-src 'none'; script-src 'self'",
				strict.headers().firstValue("content-security-policy").orElse(null));
			assertEquals("SAMEORIGIN", strict.headers().firstValue("x-frame-options").orElse(null));
			HttpResponse<String> floor = plainGet(server, "/embedder/floor");
			assertEquals("nosniff", floor.headers().firstValue("x-content-type-options").orElse(null));
			assertEquals("same-origin", floor.headers().firstValue("referrer-policy").orElse(null),
				"the embedder's own value is kept");
		} finally {
			server.close();
		}

		VenueServer off = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.AUTH, login,
			Config.SECURITY_HEADERS, CVMBool.FALSE));
		try {
			HttpResponse<String> page = plainGet(off, "/login");
			assertEquals(200, page.statusCode(), page.body());
			assertTrue(page.headers().firstValue("x-frame-options").isEmpty(),
				"securityHeaders: false turns the defaults off");
		} finally {
			off.close();
		}
	}

	private static HttpResponse<String> plainGet(VenueServer server, String path) throws Exception {
		return TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + server.port() + path))
			.GET().timeout(Duration.ofSeconds(10)).build(),
			HttpResponse.BodyHandlers.ofString());
	}

	@Test public void testCorsCanBeDisabledEntirely() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.CORS_ORIGINS, CVMBool.FALSE));
		try {
			HttpResponse<String> response = corsGet(server, "https://app.example");
			assertEquals(200, response.statusCode(), response.body());
			assertTrue(response.headers().firstValue("access-control-allow-origin").isEmpty());
		} finally {
			server.close();
		}
	}

	/**
	 * security#60: with no corsOrigins, a loopback venue lets only loopback
	 * pages read its responses, so any website the person visits cannot read
	 * their local venue's status. A LAN/public bind keeps the historical "*",
	 * and an explicit "*" still answers any origin on loopback.
	 */
	@Test public void testLoopbackVenueCorsDefaultsToLoopback() throws Exception {
		assertTrue(new Config(Maps.empty()).getCorsPolicy().anyOrigin(),
			"a non-loopback bind keeps the * default");
		Config.CorsPolicy loopback = new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"))).getCorsPolicy();
		assertFalse(loopback.anyOrigin());
		assertTrue(loopback.loopback());
		assertTrue(new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.TRUSTED_PROXIES, Vectors.of(Strings.create("loopback")))).getCorsPolicy().anyOrigin(),
			"a loopback venue behind a proxy is a public venue and keeps *");

		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1")));
		try {
			HttpResponse<String> evil = corsGet(server, "https://evil.example");
			assertEquals(403, evil.statusCode());
			assertTrue(evil.headers().firstValue("access-control-allow-origin").isEmpty(),
				"a foreign page must not be able to read a loopback venue");
			HttpResponse<String> evilPreflight = corsPreflight(server, "https://evil.example");
			assertTrue(evilPreflight.headers().firstValue("access-control-allow-origin").isEmpty());
			assertTrue(evilPreflight.headers().firstValue("access-control-allow-private-network").isEmpty(),
				"PNA consent only follows an allowed origin");

			HttpResponse<String> local = corsGet(server, "http://localhost:3000");
			assertEquals(200, local.statusCode());
			assertEquals("http://localhost:3000", local.headers()
				.firstValue("access-control-allow-origin").orElse(null));

			// Covia's own apps can use the person's local venue...
			for (String app : Config.COVIA_APP_ORIGINS) {
				HttpResponse<String> appPreflight = corsPreflight(server, app);
				assertEquals(app, appPreflight.headers()
					.firstValue("access-control-allow-origin").orElse(null), app);
				assertEquals("true", appPreflight.headers()
					.firstValue("access-control-allow-private-network").orElse(null), app);
			}
			// ...but no other covia.ai host, since venues there serve uploaded pages.
			for (String other : new String[] {"https://venue-1.covia.ai", "http://app.covia.ai", "https://covia.ai"}) {
				assertTrue(corsGet(server, other).headers()
					.firstValue("access-control-allow-origin").isEmpty(), other);
			}

			HttpResponse<String> noOrigin = TestHTTP.CLIENT.send(HttpRequest.newBuilder()
				.uri(new URI("http://localhost:" + server.port() + "/api/v1/status"))
				.GET().timeout(Duration.ofSeconds(10)).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, noOrigin.statusCode());
			assertTrue(noOrigin.headers().firstValue("access-control-allow-origin").isEmpty(),
				"no blanket * on a loopback venue");
		} finally {
			server.close();
		}

		VenueServer open = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.CORS_ORIGINS, Strings.create("*")));
		try {
			assertEquals("*", corsGet(open, "https://evil.example").headers()
				.firstValue("access-control-allow-origin").orElse(null),
				"an explicit * is still honoured");
		} finally {
			open.close();
		}
	}

	/** A local venue reached through a tunnel answers the pages it serves there, which send their Origin on a POST. */
	@Test public void testLocalVenueAllowsItsOwnPagesByDefault() {
		Config.CorsPolicy policy = new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.BASE_URL, Strings.create("https://My.Tunnel.example/venue"))).getCorsPolicy();
		assertEquals("https://my.tunnel.example", policy.allowedOriginHeader("https://my.tunnel.example"));
		assertNull(policy.allowedOriginHeader("http://my.tunnel.example"));
		assertNull(policy.allowedOriginHeader("https://other.tunnel.example"));
	}

	/** Host-name rules of the policy, without a server (security#60). */
	@Test public void testHostPolicy() {
		assertFalse(new Config(Maps.empty()).getHostPolicy().enforced(),
			"not checked on a LAN/public bind unless configured");
		Config.HostPolicy p = new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.HOSTNAME, Strings.create("venue.example.com"),
			Config.BASE_URL, Strings.create("https://Public.Example.org/venue"))).getHostPolicy();
		assertTrue(p.enforced());
		assertFalse(new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.TRUSTED_PROXIES, Vectors.of(Strings.create("loopback")))).getHostPolicy().enforced(),
			"not checked by default behind a proxy");
		for (String ok : new String[] {"localhost:8080", "LOCALHOST", "127.0.0.1:9", "[::1]:8080",
				"10.1.2.3", "app.localhost:3000", "venue.example.com", "public.example.org:443",
				"venue.example.com.", null, ""}) {
			assertTrue(p.allows(ok), String.valueOf(ok));
		}
		for (String bad : new String[] {"attacker.example", "attacker.example:8080",
				"localhost.attacker.example", "venue.example.com.attacker.example",
				"localhost:80x", "[::1", "a b", "127.0.0.1.nip.io"}) {
			assertFalse(p.allows(bad), bad);
		}

		Config.HostPolicy listed = new Config(Maps.of(
			Config.ALLOWED_HOSTS, Vectors.of(Strings.create("lan-box.internal")))).getHostPolicy();
		assertTrue(listed.enforced(), "a list turns the check on for any bind");
		assertTrue(listed.allows("lan-box.internal:8080"));
		assertFalse(listed.allows("attacker.example"));

		assertFalse(new Config(Maps.of(
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.ALLOWED_HOSTS, Strings.create("*"))).getHostPolicy().enforced(),
			"* turns the check off");
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.ALLOWED_HOSTS, Strings.create("lan-box.internal"))).getHostPolicy());
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.ALLOWED_HOSTS, Vectors.of(Strings.create("http://x.example")))).getHostPolicy());
	}

	/**
	 * security#60: a DNS-rebinding page's same-origin requests reach a loopback
	 * venue under the attacker's name. The venue refuses them on every route
	 * with 421. A raw socket sets the Host header, which HttpClient won't.
	 */
	@Test public void testLoopbackVenueRefusesForeignHost() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1")));
		try {
			int port = server.port();
			for (String path : new String[] {"/api/v1/status", "/mcp", "/.well-known/did.json", "/"}) {
				String refused = rawGet(port, path, "attacker.example:" + port, null);
				assertTrue(refused.startsWith("HTTP/1.1 421"), path + ": " + refused);
				assertFalse(refused.toLowerCase().contains("access-control-allow-origin"));
			}
			assertTrue(rawGet(port, "/api/v1/status", "attacker.example", null)
				.contains(VenueServer.HOST_DENIED));
			for (String host : new String[] {"localhost:" + port, "127.0.0.1:" + port}) {
				assertTrue(rawGet(port, "/api/v1/status", host, null).startsWith("HTTP/1.1 200"), host);
			}
			// X-Forwarded-Host is ignored from a client that is not a trusted proxy.
			assertTrue(rawGet(port, "/api/v1/status", "localhost", "attacker.example")
				.startsWith("HTTP/1.1 200"));
		} finally {
			server.close();
		}

		// Behind a trusted proxy, with allowedHosts set, the forwarded name is checked too.
		VenueServer proxied = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.HOSTNAME, Strings.create("venue.example.com"),
			Config.ALLOWED_HOSTS, Vectors.empty(),
			Config.TRUSTED_PROXIES, Vectors.of(Strings.create("loopback"))));
		try {
			int port = proxied.port();
			assertTrue(rawGet(port, "/api/v1/status", "127.0.0.1", "venue.example.com")
				.startsWith("HTTP/1.1 200"));
			assertTrue(rawGet(port, "/api/v1/status", "venue.example.com", null)
				.startsWith("HTTP/1.1 200"));
			assertTrue(rawGet(port, "/api/v1/status", "127.0.0.1", "attacker.example")
				.startsWith("HTTP/1.1 421"));
		} finally {
			proxied.close();
		}

		// An explicit "*" answers any name.
		VenueServer any = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.BIND_ADDRESS, Strings.create("127.0.0.1"),
			Config.ALLOWED_HOSTS, Strings.create("*")));
		try {
			assertTrue(rawGet(any.port(), "/api/v1/status", "attacker.example", null)
				.startsWith("HTTP/1.1 200"));
		} finally {
			any.close();
		}
	}

	/** One HTTP/1.1 GET over a raw socket, so the test controls Host; returns the whole response. */
	private static String rawGet(int port, String path, String host, String forwardedHost) throws Exception {
		try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
			socket.setSoTimeout(10000);
			StringBuilder req = new StringBuilder()
				.append("GET ").append(path).append(" HTTP/1.1\r\n")
				.append("Host: ").append(host).append("\r\n");
			if (forwardedHost != null) req.append("X-Forwarded-Host: ").append(forwardedHost).append("\r\n");
			req.append("Connection: close\r\n\r\n");
			socket.getOutputStream().write(req.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
			socket.getOutputStream().flush();
			return new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		}
	}

	private static HttpResponse<String> corsGet(VenueServer server, String origin) throws Exception {
		return TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + server.port() + "/api/v1/status"))
			.header("Origin", origin)
			.GET().timeout(Duration.ofSeconds(10)).build(),
			HttpResponse.BodyHandlers.ofString());
	}

	/** What the MCP and A2A specifications have a client send and read, a page's client included. */
	@Test public void testBrowserMcpAndA2aClientsMayUseTheirHeaders() throws Exception {
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, CVMLong.create(0), Config.STORE, "memory",
			Config.CORS_ORIGINS, Vectors.of(Strings.create("https://app.example"))));
		try {
			String origin = "https://app.example";
			assertHeadersListed(corsPreflight(server, origin, "/mcp"), "access-control-allow-headers",
				"content-type", "authorization", "mcp-session-id", "mcp-protocol-version", "last-event-id",
				"mcp-method", "mcp-name");
			assertHeadersListed(corsPreflight(server, origin, "/a2a/did:web:example/g/agent"), "access-control-allow-headers",
				"content-type", "authorization", "a2a-version", "a2a-extensions");
			assertHeadersListed(corsGet(server, origin), "access-control-expose-headers",
				"mcp-session-id", "www-authenticate");
		} finally {
			server.close();
		}
	}

	private static void assertHeadersListed(HttpResponse<String> response, String list, String... names) {
		List<String> listed = List.of(response.headers().firstValue(list).orElse("").toLowerCase().split(", *"));
		for (String name : names) assertTrue(listed.contains(name), () -> name + " missing from " + list + ": " + listed);
	}

	private static HttpResponse<String> corsPreflight(VenueServer server, String origin) throws Exception {
		return corsPreflight(server, origin, "/api/v1/status");
	}

	private static HttpResponse<String> corsPreflight(
			VenueServer server, String origin, String path) throws Exception {
		return TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + server.port() + path))
			.header("Origin", origin)
			.header("Access-Control-Request-Method", "GET")
			.header("Access-Control-Request-Headers", "authorization")
			.method("OPTIONS", HttpRequest.BodyPublishers.noBody())
			.timeout(Duration.ofSeconds(10)).build(),
			HttpResponse.BodyHandlers.ofString());
	}

	/**
	 * Test for presence of Covia API docs: the OpenAPI document and both UIs.
	 * Pins that info.version tracks the venue build (not a hand-maintained
	 * constant that goes stale) and that the values routes document their
	 * required {@code path} parameter (they were once parameterless stubs).
	 */
	@Test public void testAPIDoc() throws URISyntaxException, InterruptedException, ExecutionException, TimeoutException {
		HttpClient client = TestHTTP.CLIENT;
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:"+PORT+"/openapi"))
			.GET()
			.timeout(Duration.ofSeconds(10))
			.build();

		CompletableFuture<HttpResponse<String>> future = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
		HttpResponse<String> resp = future.get(10000, TimeUnit.MILLISECONDS);
		assertEquals(200, resp.statusCode(), ()->"Got error response: "+resp);

		ACell spec = convex.core.util.JSON.parse(resp.body());
		assertEquals(Strings.create(convex.core.util.Utils.getVersion()),
			RT.getIn(spec, "info", "version"), "info.version must track the venue build");
		// values/list documents its parameters, path required (regression: stub annotations).
		ACell params = RT.getIn(spec, "paths", "/api/v1/values/list", "get", "parameters");
		assertTrue(params instanceof convex.core.data.AVector<?> v && v.count() >= 4,
			"values/list should document its query params, got: " + params);

		// Both documentation UIs are served.
		for (String page : new String[] {"/swagger", "/redoc"}) {
			HttpRequest pageReq = HttpRequest.newBuilder()
				.uri(new URI("http://localhost:"+PORT+page))
				.GET().timeout(Duration.ofSeconds(10)).build();
			HttpResponse<String> pageResp = client.sendAsync(pageReq,
				HttpResponse.BodyHandlers.ofString()).get(10000, TimeUnit.MILLISECONDS);
			assertEquals(200, pageResp.statusCode(), ()->page+" should be served: "+pageResp);
		}
	}

		/**
	 * Test for presence of MCP interface
	 */
	@Test public void testMCPWellKnown() throws URISyntaxException, InterruptedException, ExecutionException, TimeoutException {
		HttpClient client = TestHTTP.CLIENT;
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:"+PORT+"/.well-known/mcp"))
			.GET()
			.timeout(Duration.ofSeconds(10))
			.build();
		
		CompletableFuture<HttpResponse<String>> future = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
		HttpResponse<String> resp = future.get(10000, TimeUnit.MILLISECONDS);
		assertEquals(200, resp.statusCode(), ()->"Got error response: "+resp);
	}
	
	@Test
	public void testRandomOperation() throws Exception {		
		// Create input for random operation
		ACell input = Maps.of(
			"length", 32L
		);
		
		// Invoke the operation via the client
		String opID = TestOps.RANDOM.toHexString();
		assertEquals(64,opID.length());
		// System.out.println(opID);
		// assertNotNull(covia.getMeta(opID).get());
		Job job = covia.startJob(Strings.create(opID), input);
		boolean success=covia.waitForFinish(job);
		assertTrue(success);
		
		// Wait for job completion with timeout
		AMap<AString, ACell> jobStatus = job.getData();
		assertNotNull(jobStatus, "Should get a job status");
		
		// Get the result value from the job status
		ACell value = jobStatus.get(Fields.OUTPUT);
		assertNotNull(value, "Job should have an output value");
		
		// Verify the result
		ACell bytes = RT.getIn(value, "bytes");
		assertNotNull(bytes, "Result should contain bytes");
		String hexString = RT.ensureString(bytes).toString();
		
		// Verify hex string length (32 bytes = 64 hex chars)
		assertEquals(64, hexString.length(), "Hex string should be 64 characters long");
		
		// Verify hex string format
		assertTrue(hexString.matches("[0-9a-f]{64}"), "Result should be a valid hex string");
	}
	
	@Test
	public void testOrchOperation() throws Exception {
		// Create input for the error operation
		ACell input = Maps.of(
			"length","10"
		);
		assertNotNull(input);
		
		// Invoke the operation via the client
		Job job=covia.invokeAndWait(TestOps.ORCH,input);
		AString ps=JSON.printPretty(job.getData());
		assertEquals(job.getData(),JSON.parse(ps.toString()));
		// System.out.println("testOrchOperation:"+JSONUtils.toJSONPretty(job.getData()));
		assertEquals(Status.COMPLETE,job.getStatus());
		assertEquals(input,RT.getIn(job.getOutput(),"original-input"));
	
	}
	
	@Test
	public void testFailureOperation() throws Exception {
		// Create input for the error operation
		ACell input = Maps.of(
			Fields.MESSAGE, "Test error message"
		);
		
		// Invoke the operation via the client
		Job job=covia.invokeAndWait(TestOps.ERROR,input);
		assertEquals(Status.FAILED,job.getStatus());
	}
	
	@Test
	public void testFictitiousOp() throws Exception {
		// Create input for the error operation
		ACell input = Maps.of(
			Fields.MESSAGE, "Test error message"
		);
		
		// Invoke the operation via the client
		CompletionException error = assertThrows(CompletionException.class,
				() -> covia.invokeAndWait(Hash.get(CVMLong.ONE), input));
		assertTrue(error.getCause() instanceof ResponseException);

	}
	
	@Test public void testGetAllAssets() throws InterruptedException, ExecutionException {
		// Server should return the test assets
		CompletableFuture<List<Hash>> result = covia.getAssets();
		assertTrue(result.get().contains(TestOps.ECHO));
	}
	
	@Test
	public void testStatus() throws InterruptedException, ExecutionException {
		AMap<AString, ACell> status = covia.getStatus().get();
		assertTrue(status.get(Fields.TS) instanceof CVMLong);
		// #139: the status response must report a non-null build version so
		// operators can detect version drift across venues. Running from classes
		// this is "dev"; from the shaded jar it is the Implementation-Version.
		ACell version = status.get(Fields.VERSION);
		assertNotNull(version, "status must include a non-null version");
		assertFalse(version.toString().isEmpty(), "version must not be empty");
		assertEquals(UCAN.VERSION, status.get(Fields.UCAN_PROFILE),
			"status must advertise the UCAN JWT profile emitted by the venue");
		assertEquals(CVMLong.create(VenueState.CURRENT_VERSION), status.get(Fields.VENUE_VERSION),
			"status must report the venue schema version");
	}
	
	@Test
	public void testNeverOperation() throws Exception {
		// Create input for the error operation
		ACell input = Maps.of(
			Fields.MESSAGE, "Test error message"
		);
		
		// Start the operation via the client. Should start but not complete.
		// The 201 record is whatever had committed when it was serialised, so
		// the run is observed on the venue's Job rather than off that first snapshot.
		Job job = covia.startJob(TestOps.NEVER, input);
		awaitClientStatus(job, Status.STARTED);
		assertFalse(job.isFinished());
	}
	
	@Test
	public void testJobLifecycleWithNeverOp() throws Exception {
		// Create input for the never operation
		ACell input = Maps.of(
			Fields.MESSAGE,"Test message for never operation"
		); 
		
		// Step 1: Invoke the operation using Covia client
		Job job=covia.startJob(TestOps.NEVER, input);

		// Step 2: Read the durable status without relying on timing.
		awaitClientStatus(job, Status.STARTED);

		Blob jobId = job.getID();
		assertNotNull(jobId, "Job ID should be returned");
		String jobIdStr = jobId.toHexString();
		
		// Step 3: Confirm that the status of the job is STARTED using Covia.getJobStatus
		AMap<AString, ACell> statusMap = covia.getJobData(jobIdStr).get(5, TimeUnit.SECONDS); 
		assertNotNull(statusMap, "Job status map should not be null");
		AString status = RT.ensureString(statusMap.get(Fields.STATUS));
		assertEquals("STARTED", status.toString(), "Job status should be STARTED");
		
		// Step 4: Cancel the job using the Covia client
		AMap<AString, ACell> cancelledMap=covia.cancelJob(jobIdStr).get(5, TimeUnit.SECONDS);
		
		// Step 5: Confirm that the status is CANCELLED using Covia.getJobStatus
		assertNotNull(cancelledMap, "Cancelled job status map should not be null");
		AString cancelledStatus = RT.ensureString(covia.getJobData(jobIdStr).get(5, TimeUnit.SECONDS).get(Fields.STATUS));
		assertEquals("CANCELLED", cancelledStatus.toString(), "Job status should be CANCELLED");
		
		// Step 6: Delete the job using the Covia client
		covia.deleteJob(jobIdStr).get(5, TimeUnit.SECONDS);

		// Step 7: Deletion is permanent — the durable record leaves the
		// owner's job index too (privacy contract: a deleted job must not
		// remain readable). Callers wanting an audit trail simply don't
		// delete; deletion is itself an explicit, user-initiated act.
		AMap<AString, ACell> deletedMap = covia.getJobData(jobIdStr).get(5, TimeUnit.SECONDS);
		assertNull(deletedMap, "Deleted job record should be gone (404)");
	}
	
	@Test
	public void testPauseAndResumeNeverOp() throws Exception {
		// Start a never-completing job
		Job job = covia.startJob(TestOps.NEVER, Maps.of(Fields.MESSAGE, "pause test"));
		awaitClientStatus(job, Status.STARTED);
		String jobId = job.getID().toHexString();

		// Pause the running job via API
		AMap<AString, ACell> pausedStatus = covia.pauseJob(jobId).get(5, TimeUnit.SECONDS);
		assertNotNull(pausedStatus);
		assertEquals("PAUSED", RT.ensureString(covia.getJobData(jobId).get(5, TimeUnit.SECONDS).get(Fields.STATUS)).toString());

		// Verify job is paused via status check
		AMap<AString, ACell> check = covia.getJobData(jobId).get(5, TimeUnit.SECONDS);
		assertEquals("PAUSED", RT.ensureString(check.get(Fields.STATUS)).toString());

		// Resume the job via API
		AMap<AString, ACell> resumedStatus = covia.resumeJob(jobId).get(5, TimeUnit.SECONDS);
		assertNotNull(resumedStatus);
		assertEquals("STARTED", RT.ensureString(covia.getJobData(jobId).get(5, TimeUnit.SECONDS).get(Fields.STATUS)).toString());

		// Cancel to clean up
		covia.cancelJob(jobId).get(5, TimeUnit.SECONDS);
	}

	@Test
	public void testPauseOpResumeViaAPI() throws Exception {
		// Start the auto-pausing operation
		Job job = covia.startJob(TestOps.PAUSE, Maps.of(Fields.MESSAGE, "pause op test"));
		awaitClientStatus(job, Status.PAUSED);
		assertEquals(Status.PAUSED, job.getStatus(), "Pause op should auto-pause");
		String jobId = job.getID().toHexString();

		// Generic resume must not re-invoke an operation from persisted input:
		// that could duplicate effects. This adapter exposes message-based resume
		// for the pause op instead, so the generic endpoint rejects it.
		assertThrows(ExecutionException.class,
				() -> covia.resumeJob(jobId).get(5, TimeUnit.SECONDS));

		// Cancel to clean up
		covia.cancelJob(jobId).get(5, TimeUnit.SECONDS);
	}

	@Test
	public void testAssetWithContent() throws Exception {
		// Create test content
		String testContent = "Hello, this is test content for the asset!";
		Blob contentBlob = Blob.wrap(testContent.getBytes());
		Hash contentHash = Hashing.sha256(contentBlob.getBytes());
		
		// Create metadata containing the content hash
		ACell metadata = Maps.of(
			Fields.NAME, "test-asset-with-content",
			Keyword.intern("description"), "Test asset with content",
			Fields.CONTENT, Maps.of(
				Fields.SHA256, contentHash.toHexString()
			)
		);
		
		// Add the asset with metadata
		Future<Hash> addAssetFuture = covia.addAsset(metadata);

		// Get the asset ID from the result
		Hash assetId = addAssetFuture.get(5, TimeUnit.SECONDS);
		assertNotNull(assetId, "Asset ID should be returned");
		String assetIdString = assetId.toString();
		assertNotNull(assetIdString, "Asset ID should be a string");
		
		// Create content object for upload
		BlobContent content =  BlobContent.of(contentBlob);
		
		// Add the content to the asset
		Future<Hash> addContentFuture = covia.addContent(assetIdString, content);
	
		Hash returnedHash=addContentFuture.get(5, TimeUnit.SECONDS);
		assertEquals(contentHash,returnedHash);
		
		// Verify the content can be downloaded again
		Future<AContent> getContentFuture = covia.getContent(assetIdString);
		AContent retrievedContent = getContentFuture.get(5, TimeUnit.SECONDS);
		
		assertNotNull(retrievedContent, "Retrieved content should not be null");

		// Verify the content matches
		convex.core.data.ABlob retrievedBlob = retrievedContent.getBlob();
		assertNotNull(retrievedBlob, "Retrieved blob should not be null");
		
		String retrievedContentString = new String(retrievedBlob.getBytes());
		assertEquals(testContent, retrievedContentString, "Retrieved content should match original content");
	}

	@Test
	public void testInlineContentOverHTTP() throws Exception {
		// covia#289: an asset whose content is declared inline (content.inline, no
		// blob upload) must be fetchable through GET /assets/{id}/content — the
		// same endpoint the SDK's getContent() uses. This 500'd before the content
		// paths were unified, because the REST handler took the blob-only route.
		String body = "# Hello\nThis body lives in metadata.";
		ACell metadata = Maps.of(
			Fields.NAME, "inline-demo",
			Fields.CONTENT, Maps.of(
				Fields.CONTENT_TYPE, "text/markdown",
				Fields.INLINE, body));

		Hash assetId = covia.addAsset(metadata).get(5, TimeUnit.SECONDS);
		assertNotNull(assetId);

		// No addContent step — the bytes are in the metadata itself.
		AContent retrieved = covia.getContent(assetId.toString()).get(5, TimeUnit.SECONDS);
		assertNotNull(retrieved, "inline content must be retrievable over HTTP (#289)");
		assertEquals(body, new String(retrieved.getBlob().getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));
	}

	@Test
	public void testHTTPInvokeAgentCreate() throws Exception {
		// Reproduce: POST /invoke with agent:create — should not hang
		HttpClient client = TestHTTP.CLIENT;
		String body = "{\"operation\": \"v/ops/agent/create\", \"input\": {\"agentId\": \"" + TestEngine.uniqueName("HttpTestAgent") + "\"}}";
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/invoke"))
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.header("Content-Type", "application/json")
			.timeout(Duration.ofSeconds(10))
			.build();

		CompletableFuture<HttpResponse<String>> future = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
		HttpResponse<String> resp = future.get(10000, TimeUnit.MILLISECONDS);
		assertTrue(resp.statusCode() == 200 || resp.statusCode() == 201,
			"Should return 200 or 201, got " + resp.statusCode() + ": " + resp.body());
		assertTrue(resp.body().contains("COMPLETE") || resp.body().contains("PENDING"),
			"Should contain job status: " + resp.body());
	}

	@Test
	public void testHTTPInvokeSecretSet() throws Exception {
		// Reproduce: POST /invoke with secret:set ��� should not hang
		HttpClient client = TestHTTP.CLIENT;
		String body = "{\"operation\": \"v/ops/secret/set\", \"input\": {\"name\": \"TEST_SECRET\", \"value\": \"test123\"}}";
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/invoke"))
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.header("Content-Type", "application/json")
			.timeout(Duration.ofSeconds(10))
			.build();

		CompletableFuture<HttpResponse<String>> future = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
		HttpResponse<String> resp = future.get(10000, TimeUnit.MILLISECONDS);
		assertTrue(resp.statusCode() == 200 || resp.statusCode() == 201,
			"Should return 200 or 201, got " + resp.statusCode() + ": " + resp.body());
	}

	/**
	 * GET /jobs returns the paged {items, total, offset, limit} envelope
	 * (#229) — same contract as GET /assets — honouring limit.
	 */
	@Test
	public void testJobsListingEnvelope() throws Exception {
		// At least one job for the (anonymous → public) caller.
		covia.invokeAndWait(Strings.create("v/test/ops/echo"),
			Maps.of(Strings.create("x"), CVMLong.create(1)));

		HttpClient client = TestHTTP.CLIENT;
		HttpResponse<String> r = client.send(HttpRequest.newBuilder()
			.uri(new URI(BASE_URL + "/api/v1/jobs?limit=1"))
			.GET().timeout(Duration.ofSeconds(10)).build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, r.statusCode(), r.body());
		ACell body = JSON.parse(r.body());
		assertEquals(1L, RT.ensureLong(RT.getIn(body, "limit")).longValue());
		assertTrue(RT.ensureLong(RT.getIn(body, "total")).longValue() >= 1, r.body());
		assertEquals(0L, RT.ensureLong(RT.getIn(body, "offset")).longValue());
		AVector<?> items = (AVector<?>) RT.getIn(body, "items");
		assertEquals(1, items.count(), "limit=1 returns exactly one id");
		assertTrue(items.get(0) instanceof AString, "items are job id strings");
	}

	/** /status stats carry venue-wide and caller job counts (#229). */
	@Test
	public void testStatusStatsIncludeJobCounts() throws Exception {
		covia.invokeAndWait(Strings.create("v/test/ops/echo"),
			Maps.of(Strings.create("x"), CVMLong.create(2)));
		HttpClient client = TestHTTP.CLIENT;
		HttpResponse<String> r = client.send(HttpRequest.newBuilder()
			.uri(new URI(BASE_URL + "/api/v1/status"))
			.GET().timeout(Duration.ofSeconds(10)).build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, r.statusCode(), r.body());
		ACell stats = RT.getIn(JSON.parse(r.body()), "stats");
		assertTrue(RT.ensureLong(RT.getIn(stats, "jobs")).longValue() >= 1,
			"stats.jobs counts venue-wide jobs");
		assertTrue(RT.ensureLong(RT.getIn(stats, "userJobs")).longValue() >= 1,
			"stats.userJobs counts the caller's jobs");
	}

	/**
	 * A loopback bind answers on BOTH loopback protocols (#231): browsers
	 * resolving localhost to ::1 must not hang against a 127.0.0.1 venue.
	 */
	@Test
	public void testLoopbackBindServesBothProtocols() throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(ipv6LoopbackAvailable(),
			"no IPv6 loopback on this machine");
		VenueServer server = VenueServer.launch(Maps.of(
			Strings.create("port"), CVMLong.create(0), Config.STORE, "memory",
			Strings.create("bindAddress"), Strings.create("127.0.0.1")));
		try {
			int port = server.port();
			HttpClient client = TestHTTP.CLIENT;
			for (String host : new String[] {"127.0.0.1", "[::1]"}) {
				HttpResponse<String> r = client.send(HttpRequest.newBuilder()
					.uri(new URI("http://" + host + ":" + port + "/api/v1/status"))
					.GET().timeout(Duration.ofSeconds(5)).build(),
					HttpResponse.BodyHandlers.ofString());
				assertEquals(200, r.statusCode(), "status via " + host);
			}
		} finally {
			server.close();
		}
	}

	@Test @IntegrationTest
	public void explicitListenersShareOnePortAndReleaseItOnClose() throws Exception {
		// Two IPv4 addresses exercise the list independently of the legacy IPv6 mirror.
		String other = loopbackAvailable("127.0.0.2") ? "127.0.0.2" : "::1";
		org.junit.jupiter.api.Assumptions.assumeTrue(loopbackAvailable(other));
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.HOSTNAME, "venue.example", Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ENABLE_PRIVATE_JOBS, true, Config.BIND_ADDRESSES, Vectors.of("127.0.0.1", other)));
		int port = server.port();
		try {
			assertTrue(port > 0);
			// Both addresses serve the same named venue. A client given that DID
			// can sign for it over either address and see the same workspace.
			VenueAuth auth = VenueAuth.keyPair(AKeyPair.generate(), 30);
			String did = "did:web:venue.example";
			VenueHTTP first = VenueHTTP.create(new URI("http", null, "127.0.0.1", port, "/", null, null), did, auth);
			VenueHTTP second = VenueHTTP.create(new URI("http", null, other, port, "/", null, null), did, auth);
			String path = "w/listener-test";
			first.run("v/ops/covia/write", Maps.of(Fields.PATH, path, Fields.VALUE, "shared")).get(5, TimeUnit.SECONDS);
			ACell read = second.runPrivate("v/ops/covia/read", Maps.of(Fields.PATH, path)).get(5, TimeUnit.SECONDS);
			assertEquals(Strings.create("shared"), RT.getIn(read, Fields.VALUE));
		} finally {
			server.close();
		}
		try (ServerSocket first = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
				ServerSocket second = new ServerSocket(port, 1, InetAddress.getByName(other))) {
			assertTrue(first.isBound() && second.isBound());
		}
	}

	@Test @IntegrationTest
	public void aSingleExplicitAddressLeavesTheOtherLoopbackFamilyFree() throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(ipv6LoopbackAvailable());
		VenueServer server = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.BIND_ADDRESSES, Vectors.of("127.0.0.1")));
		try (ServerSocket other = new ServerSocket(server.port(), 1, InetAddress.getByName("::1"))) {
			assertTrue(other.isBound());
		} finally {
			server.close();
		}
	}

	@Test @IntegrationTest
	public void aPortTakenDuringBootstrapReleasesTheOtherListener() throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(ipv6LoopbackAvailable());
		try (ServerSocket second = new ServerSocket()) {
			int port;
			try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
				port = free.getLocalPort();
			}
			var failure = assertThrows(JavalinBindException.class, () -> VenueServer.launch(
				Maps.of(Config.PORT, port, Config.STORE, "memory", Config.BIND_ADDRESSES, Vectors.of("127.0.0.1", "::1")),
				List.of(), engine -> {
					try {
						second.bind(new java.net.InetSocketAddress("::1", port));
					} catch (java.io.IOException e) {
						throw new java.io.UncheckedIOException(e);
					}
					return CompletableFuture.completedFuture(null);
				}));
			assertTrue(second.isBound());
			assertTrue(failure.getMessage().contains("::1"));
			try (ServerSocket first = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
				assertTrue(first.isBound());
			}
		}
	}

	@Test @IntegrationTest
	public void anExplicitListRequiresEveryListenerBeforeBootstrap() throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(ipv6LoopbackAvailable());
		try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("::1"))) {
			int port = taken.getLocalPort();
			var failure = assertThrows(JavalinBindException.class, () -> VenueServer.launch(
				Maps.of(Config.PORT, port, Config.STORE, "memory",
					Config.BIND_ADDRESSES, Vectors.of("127.0.0.1", "::1")),
				List.of(), engine -> fail("the second listener is already taken")));
			assertTrue(failure.getMessage().contains("::1"));
		}
	}

	private static boolean ipv6LoopbackAvailable() {
		return loopbackAvailable("::1");
	}

	private static boolean loopbackAvailable(String host) {
		try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName(host))) {
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	@Test
	public void testBindAddressConfig() {
		// Unset bindAddress → null, so the connector binds all interfaces
		// (0.0.0.0). Preserves the historical default (issue #129).
		assertNull(new Config(Maps.empty()).getBindAddress(),
			"bindAddress should default to null (wildcard bind)");

		// Explicit bindAddress is returned verbatim for connector.setHost(...)
		Config loopback = new Config(Maps.of(Config.BIND_ADDRESS, Strings.create("127.0.0.1")));
		assertEquals("127.0.0.1", loopback.getBindAddress(),
			"Configured bindAddress should be returned for the connector");
	}

	@Test
	public void testAnonymousInvokeGetsPublicDID() throws Exception {
		// Invoke via HTTP client without auth — should get public DID as caller
		ACell input = Maps.of("message", "anonymous test");
		Job job = covia.invokeAndWait(TestOps.ECHO, input);
		assertEquals(Status.COMPLETE, job.getStatus());

		// Job record should have a :caller field with the venue's public DID
		AString caller = RT.ensureString(job.getData().get(Fields.CALLER));
		assertNotNull(caller, "Anonymous invoke should have a caller DID");
		assertTrue(caller.toString().endsWith(":public"),
			"Anonymous caller DID should end with :public, got: " + caller);
	}

	/**
	 * Catalog operation names contain slashes (e.g. "v/ops/jvm/string-concat")
	 * and are percent-encoded into a single path segment by the client
	 * ({@link VenueHTTP#getOperationId}): GET /api/v1/operations/v%2Fops%2F…
	 * Jetty 12's default UriCompliance rejects %2F as an "ambiguous path
	 * separator" (400) — Jetty 11 / Javalin's own connector allowed it. The
	 * venue connector opts back in ({@code VenueServer.setupJettyServer}); this
	 * test guards that config, so named catalog lookups — and the cross-venue
	 * named references built on them — keep working after the Javalin 7 / Jetty
	 * 12 upgrade. Regression guard for the upgrade; see RemoteAssetFetchTest /
	 * RemoteOperationTest for the end-to-end cross-venue coverage.
	 */
	@Test
	public void testEncodedSlashInCatalogNamePath() throws Exception {
		String name = "v/ops/jvm/string-concat";
		String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8);
		HttpClient client = TestHTTP.CLIENT;
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/operations/" + encoded))
			.GET().timeout(Duration.ofSeconds(10)).build();
		HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, resp.statusCode(),
			() -> "Encoded-slash catalog path must not be rejected as ambiguous: "
				+ resp.statusCode() + " " + resp.body());
		// The handler resolves the percent-decoded name to a content-addressed id.
		ACell body = JSON.parse(resp.body());
		assertNotNull(RT.getIn(body, "asset"),
			"operations/{name} must return the resolved asset id for a slashed catalog name");
	}

	/**
	 * An encoded name is any lattice path, so operations/{name} resolves it as
	 * the caller, exactly like assets/{ref}: the caller's own o/ entry is found,
	 * and another user's private entry is a denial rather than a server error.
	 */
	@Test
	public void testOperationNameResolvesAsCaller() throws Exception {
		VenueAuth alice = VenueAuth.keyPair(AKeyPair.generate());
		AString aliceDID = Strings.create(alice.getDID());
		venue.jobs().invokeOperation("v/ops/covia/write", Maps.of(Fields.PATH, "o/private-op",
			Fields.VALUE, Maps.of("name", "Private op", "operation", Maps.of("adapter", "test:echo"))),
			RequestContext.of(aliceDID)).awaitResult(5000);
		VenueAuth bob = VenueAuth.keyPair(AKeyPair.generate());

		HttpResponse<String> own = getOperation("o/private-op", alice);
		assertEquals(200, own.statusCode(), own.body());
		assertNotNull(RT.getIn(JSON.parse(own.body()), "asset"), own.body());

		HttpResponse<String> foreign = getOperation(aliceDID + "/o/private-op", bob);
		assertEquals(403, foreign.statusCode(), foreign.body());
		assertFalse(foreign.body().contains("test:echo"), foreign.body());
	}

	private HttpResponse<String> getOperation(String name, VenueAuth auth) throws Exception {
		String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8);
		return TestHTTP.CLIENT.send(HttpRequest.newBuilder()
			.uri(new URI(BASE_URL + "/api/v1/operations/" + encoded))
			.header("Authorization", "Bearer " + auth.mintToken(venue.getDIDString().toString()))
			.GET().timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
	}

	/**
	 * #153: the connector allows ONLY the encoded-slash relaxation
	 * (AMBIGUOUS_PATH_SEPARATOR), not AMBIGUOUS_PATH_ENCODING. An encoded dot
	 * (%2e — the `../` traversal surface) must still be rejected as ambiguous,
	 * pinning that the compliance scope is not silently re-widened.
	 */
	@Test public void testEncodedDotPathRejected() throws Exception {
		HttpClient client = TestHTTP.CLIENT;
		HttpRequest req = HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/%2e%2e/status"))
			.GET().timeout(Duration.ofSeconds(10)).build();
		HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
		assertEquals(400, resp.statusCode(),
			() -> "Encoded-dot (%2e) path must be rejected — AMBIGUOUS_PATH_ENCODING is not enabled: "
				+ resp.statusCode() + " " + resp.body());
	}

	/**
	 * X-Forwarded-* headers describe the venue's external URL only when they
	 * come from a trusted proxy. The shared TestServer trusts none, so a direct
	 * client cannot make the venue publish an attacker-chosen host in its own
	 * status URL or DID document.
	 */
	@Test public void testForwardedHeadersIgnoredFromUntrustedClient() throws Exception {
		HttpClient client = TestHTTP.CLIENT;
		for (String path : new String[] { "/api/v1/status", "/.well-known/did.json" }) {
			HttpRequest req = HttpRequest.newBuilder()
				.uri(new URI("http://localhost:" + PORT + path))
				.header("X-Forwarded-Proto", "https")
				.header("X-Forwarded-Host", "evil.example")
				.header("X-Forwarded-Port", "443")
				.header("X-Forwarded-Prefix", "/pwned")
				.GET().timeout(Duration.ofSeconds(10)).build();
			HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, resp.statusCode(), path);
			assertFalse(resp.body().contains("evil.example"), path + " echoed a forwarded host: " + resp.body());
			assertFalse(resp.body().contains("/pwned"), path + " echoed a forwarded prefix");
		}
		ACell status = JSON.parse(client.send(HttpRequest.newBuilder()
			.uri(new URI("http://localhost:" + PORT + "/api/v1/status")).GET().build(),
			HttpResponse.BodyHandlers.ofString()).body());
		assertTrue(RT.getIn(status, "url").toString().startsWith("http://localhost:" + PORT),
			"the venue's own address stands: " + RT.getIn(status, "url"));
	}
}
