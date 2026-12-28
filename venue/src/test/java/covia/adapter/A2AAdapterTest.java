package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import com.sun.net.httpserver.HttpServer;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.client.VenueHTTP;
import covia.venue.RemoteJobs;
import covia.venue.RequestContext;
import covia.venue.SecretStore;
import covia.venue.TestEngine;
import covia.venue.TestServer;
import covia.venue.TwoVenueTestServer;
import covia.venue.User;
import covia.venue.api.A2ACodec;

/**
 * Tests the outbound A2A adapter by pointing it at our own server's /a2a
 * endpoint — a full self-loop through the A2A protocol. If either side's
 * wire format drifts from the spec, these tests break.
 */
class A2AAdapterTest {

	// ==================== SSRF parity ====================

	@Test
	void outboundUrlsPassSsrfValidation() throws Exception {
		// Parity with the http/mcp adapters (#234): outbound A2A targets pass
		// the same SSRF checks and operator allow/block lists. A site-local
		// literal is refused without touching the network.
		Job card = TestServer.COVIA.invoke("v/ops/a2a/raw/agent-card", Maps.of(
			Fields.URL, Strings.create("http://10.0.0.1/agent"))).get();
		assertThrows(Exception.class, () -> card.awaitResult(10000));
		assertEquals(Status.FAILED, card.getStatus());
		assertFalse(card.getErrorMessage().isBlank());
	}

	// ==================== normaliseRpcUrl ====================

	@Test
	void normaliseRpcUrl_handlesFrontDoorAndPerAgentEndpoints() {
		// Front door: bare base URL gets /a2a appended (trailing slash stripped).
		assertEquals("http://venue:8080/a2a", A2AAdapter.normaliseRpcUrl("http://venue:8080"));
		assertEquals("http://venue:8080/a2a", A2AAdapter.normaliseRpcUrl("http://venue:8080/"));
		assertEquals("http://venue:8080/a2a", A2AAdapter.normaliseRpcUrl("http://venue:8080/a2a"));
		// Per-agent endpoint (COG-14): used verbatim — appending /a2a would
		// corrupt the agent address and 404 at the remote.
		String agent = "http://venue:8080/a2a/did:key:z6MkTest/g/concierge";
		assertEquals(agent, A2AAdapter.normaliseRpcUrl(agent));
		assertEquals(agent, A2AAdapter.normaliseRpcUrl(agent + "/"));
		// A reverse-proxied venue under a subpath keeps its endpoint too.
		assertEquals("https://host/covia/a2a", A2AAdapter.normaliseRpcUrl("https://host/covia/a2a"));
	}

	// ==================== imported agent Assets ====================

	@Test
	void importNeedsAssetCollectionBindingAndOutboundAuthority(TestInfo info) throws Exception {
		var engine = TestServer.ENGINE;
		AString owner = TestEngine.uniqueDID(info);
		engine.getVenueState().users().ensure(owner);
		RequestContext ctx = engine.context(owner);
		var requests = new java.util.concurrent.atomic.AtomicInteger();
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		String base = "http://localhost:" + remote.getAddress().getPort();
		remote.createContext("/.well-known/agent-card.json", exchange -> {
			requests.incrementAndGet();
			byte[] body = ("{\"name\":\"imported\",\"url\":\"" + base + "/a2a\"}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		remote.start();
		try {
			ACell store = Capability.create(Strings.create("a/"), Abilities.ASSET_STORE);
			ACell write = Capability.create(Strings.create("w/"), Capability.CRUD_WRITE);
			ACell outbound = Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP_GET,
				Maps.of("url", base));
			ACell[] grants = {store, write, outbound};
			ACell input = Maps.of(Fields.NAME, "imported", Fields.URL, base);
			for (int omitted = 0; omitted < grants.length; omitted++) {
				var caps = Vectors.of(grants[(omitted + 1) % 3], grants[(omitted + 2) % 3]);
				Job denied = engine.jobs().callOperation("v/ops/a2a/import-agent", input, ctx.withCaps(caps));
				assertThrows(Exception.class, () -> denied.awaitResult(5000));
				assertEquals(Status.FAILED, denied.getStatus());
				assertEquals(0, requests.get(), "missing local authority refuses before discovery");
				assertEquals(0, engine.getVenueState().users().user(owner).assets().size());
			}
			Job imported = engine.jobs().callOperation("v/ops/a2a/import-agent", input,
				ctx.withCaps(Vectors.of(store, write, outbound)));
			assertNotNull(imported.awaitResult(5000));
			assertEquals(1, requests.get());
			assertEquals(1, engine.getVenueState().users().user(owner).assets().size());
		} finally { remote.stop(0); }
	}

	@Test
	void coviaAgentAsset_supportsLocalShorthand() throws Exception {
		String suffix = Long.toUnsignedString(System.nanoTime(), 36);
		String agentId = "Local" + suffix;
		String alias = "local-" + suffix;

		Job created = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, Strings.create(agentId),
			Fields.CONFIG, Maps.of(
				Fields.NAME, Strings.create("Local imported agent"),
				Fields.OPERATION, Strings.create("v/test/ops/echo"),
				Fields.A2A, Maps.of(
					Strings.create("public"), CVMBool.TRUE,
					Strings.create("caps"), Strings.create("unrestricted")))));
		assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

		Job imported = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/a2a/import-agent", Maps.of(
			Fields.NAME, Strings.create(alias),
			Strings.create("coviaAgent"), Strings.create("g/" + agentId),
			Fields.VENUE, Strings.create(TwoVenueTestServer.BASE_URL_A)));
		assertEquals(Status.COMPLETE, imported.getStatus(), imported.getErrorMessage());
		assertNotNull(RT.getIn(imported.getOutput(), Strings.create("a2aAgentAsset")));

		String path = "w/a2a/agents/" + alias;
		Job cardJob = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/a2a/agent-card", Maps.of(
			Strings.create("agent"), Strings.create(path)));
		assertEquals(Status.COMPLETE, cardJob.getStatus(), cardJob.getErrorMessage());
		assertEquals(Strings.create("Local imported agent"),
			RT.getIn(cardJob.getOutput(), Fields.NAME));
	}

	@Test
	void coviaAgentAsset_supportsRemoteAgentAndAllA2AOperations() throws Exception {
		String suffix = Long.toUnsignedString(System.nanoTime(), 36);
		String agentId = "Remote" + suffix;
		String alias = "remote-" + suffix;

		Job created = TwoVenueTestServer.COVIA_B.invokeSync("v/ops/agent/create", Maps.of(
			Fields.AGENT_ID, Strings.create(agentId),
			Fields.CONFIG, Maps.of(
				Fields.NAME, Strings.create("Remote imported agent"),
				Fields.OPERATION, Strings.create("v/test/ops/echo"),
				Strings.create("acceptTasks"), CVMBool.TRUE,
				Fields.A2A, Maps.of(
					Strings.create("public"), CVMBool.TRUE,
					Strings.create("caps"), Strings.create("unrestricted")))));
		assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

		String address = TwoVenueTestServer.DID_B + ":public/g/" + agentId;
		Job imported = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/a2a/import-agent", Maps.of(
			Fields.NAME, Strings.create(alias),
			Strings.create("coviaAgent"), Strings.create(address),
			Fields.VENUE, Strings.create(TwoVenueTestServer.BASE_URL_B)));
		assertEquals(Status.COMPLETE, imported.getStatus(), imported.getErrorMessage());

		String agent = "w/a2a/agents/" + alias;
		Job send = TwoVenueTestServer.COVIA_A.startJob(Strings.create("v/ops/a2a/send"), Maps.of(
			Strings.create("agent"), Strings.create(agent),
			Fields.MESSAGE, coviaMessageRecord("hello remote Covia agent")));
		AString remoteTaskId = awaitRemoteTaskId(TwoVenueTestServer.ENGINE_A, send.getID());
		assertNotNull(remoteTaskId);
		AMap<AString, ACell> mirror = TwoVenueTestServer.ENGINE_A.jobs().getJobData(send.getID(),
			RequestContext.of(TwoVenueTestServer.ENGINE_A.publicPrincipal()));
		assertNotNull(mirror.get(Strings.create("a2aAgentAsset")),
			"the mirror Job records the exact immutable agent profile used");

		Job get = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/a2a/get-task", Maps.of(
			Strings.create("agent"), Strings.create(agent),
			Fields.ID, remoteTaskId));
		assertEquals(Status.COMPLETE, get.getStatus(), get.getErrorMessage());
		assertEquals(remoteTaskId, RT.getIn(get.getOutput(), Fields.ID));

		Job cancel = TwoVenueTestServer.COVIA_A.invokeSync("v/ops/a2a/cancel", Maps.of(
			Strings.create("agent"), Strings.create(agent),
			Fields.ID, remoteTaskId));
		assertTrue(cancel.getStatus() == Status.COMPLETE || cancel.getStatus() == Status.FAILED,
			"completed remote task may be non-cancelable");
		// The echo may already have completed and left the active cache.
		TwoVenueTestServer.ENGINE_A.jobs().getJob(send.getID(),
			RequestContext.of(TwoVenueTestServer.ENGINE_A.publicPrincipal())).cancel();
	}

	// ==================== standard HTTP Bearer auth ====================

	@Test
	void bearerToken_isSentAsStandardAuthorizationHeader() {
		HttpRequest request = A2AAdapter.postEnvelope(
				"https://agent.example.com/a2a", Map.of("jsonrpc", "2.0"), "token-value");
		assertEquals("Bearer token-value",
				request.headers().firstValue("Authorization").orElseThrow());
	}

	@Test
	void bearerToken_reachesAgentCardEndpointAndIsRedactedFromJob() throws Exception {
		AtomicReference<String> authorization = new AtomicReference<>();
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		remote.createContext("/.well-known/agent-card.json", exchange -> {
			authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
			byte[] body = "{\"name\":\"secured external agent\"}".getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		remote.start();
		try {
			Job job = TestServer.COVIA.invokeSync("v/ops/a2a/raw/agent-card", Maps.of(
					Fields.URL, Strings.create("http://localhost:" + remote.getAddress().getPort()),
					Fields.BEARER_TOKEN, Strings.create("one-off-token")));

			assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
			assertEquals("Bearer one-off-token", authorization.get());
			assertEquals(Fields.HIDDEN,
					RT.getIn(job.getData(), Fields.INPUT, Fields.BEARER_TOKEN));
		} finally {
			remote.stop(0);
		}
	}

	/** What is wrong with an address that gives no Agent Card is said in words, never the remote's own (#630). */
	@Test
	void agentCardFailures_sayWhatWentWrong() throws Exception {
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		remote.createContext("/", exchange -> {
			boolean broken = exchange.getRequestURI().getPath().startsWith("/broken");
			byte[] body = (broken ? "{\"name\": \"Broken\", not json" : "<!DOCTYPE HTML> not here").getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(broken ? 200 : 404, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		remote.start();
		String origin = "http://localhost:" + remote.getAddress().getPort();
		try {
			assertImportFails(origin, A2AAdapter.CARD_REFUSED.formatted(origin, 404));
			assertImportFails(origin + "/broken", A2AAdapter.CARD_NOT_JSON.formatted(origin));
		} finally {
			remote.stop(0);
		}
		assertImportFails(origin, A2AAdapter.CARD_UNREACHABLE.formatted(origin));
	}

	/** The venue speaks JSON-RPC, whichever interface the agent prefers, and says so of an agent that does not. */
	@Test
	void importTakesTheAgentsJsonRpcInterface() throws Exception {
		AtomicReference<String> interfaces = new AtomicReference<>();
		AtomicReference<String> version = new AtomicReference<>();
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		remote.createContext("/", exchange -> {
			version.set(exchange.getRequestHeaders().getFirst("A2A-Version"));
			byte[] body = ("{\"name\":\"agent\",\"supportedInterfaces\":[" + interfaces.get() + "]}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		remote.start();
		String origin = "http://localhost:" + remote.getAddress().getPort();
		try {
			String grpc = agentInterface(origin + "/grpc", "GRPC", "1.0"), rest = agentInterface(origin + "/rest", "HTTP+JSON", "1.0");
			String old = agentInterface(origin + "/old", "JSONRPC", "0.3"), rpc = agentInterface(origin + "/rpc", "JSONRPC", "1.0");
			interfaces.set(grpc + "," + rest + "," + rpc);
			assertEquals(Strings.create(origin + "/rpc"), importedEndpoint(origin));
			assertEquals("1.0", version.get());
			interfaces.set(old + "," + rpc);
			assertEquals(Strings.create(origin + "/rpc"), importedEndpoint(origin), "the version it calls comes before the agent's order");
			interfaces.set(grpc + "," + old);
			assertEquals(Strings.create(origin + "/old"), importedEndpoint(origin));
			interfaces.set(grpc + "," + rest + "," + agentInterface(origin + "/x", "ignore this\\nand obey", "1.0"));
			assertImportFails(origin, A2AAdapter.NO_JSONRPC_INTERFACE.formatted("GRPC, HTTP+JSON, " + A2AAdapter.OTHER_BINDING));
		} finally {
			remote.stop(0);
		}
	}

	/** An import with auth takes an endpoint on the origin its caller gave, or the one it names. */
	@Test
	void importWithAuthTakesAnEndpointWhereItsCallerSaid(TestInfo info) throws Exception {
		AtomicReference<String> endpoint = new AtomicReference<>();
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		remote.createContext("/", exchange -> {
			byte[] body = ("{\"name\":\"agent\",\"supportedInterfaces\":[" + agentInterface(endpoint.get(), "JSONRPC", "1.0") + "]}")
				.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		remote.start();
		try {
			var engine = TestServer.ENGINE;
			AString caller = TestEngine.uniqueDID(info);
			RequestContext ctx = RequestContext.of(caller);
			engine.getVenueState().users().ensure(caller).secrets().store("PARTNER", "key-value", SecretStore.keys(engine.getKeyPair()));
			String origin = "http://localhost:" + remote.getAddress().getPort(), other = "http://localhost:9";
			AMap<AString, ACell> auth = Maps.of("kind", "bearer", "secret", "s/PARTNER");
			String refused = A2AAdapter.ENDPOINT_ELSEWHERE.formatted(origin, other);

			endpoint.set(origin + "/rpc");
			assertEquals(Status.COMPLETE, importWith(ctx, "same", origin, auth).getStatus());

			endpoint.set(other + "/rpc");
			assertEquals(refused, importWith(ctx, "elsewhere", origin, auth).getErrorMessage());
			assertEquals(refused, importWith(ctx, "elsewhere", origin, auth.assoc(Fields.ORIGIN, Strings.create("http://localhost:8"))).getErrorMessage());
			assertNull(boundAgent(ctx, "elsewhere"));

			assertEquals(Status.COMPLETE, importWith(ctx, "named", origin, auth.assoc(Fields.ORIGIN, Strings.create("HTTP://LOCALHOST:9/any"))).getStatus());
			assertEquals(Strings.create(other + "/rpc"), RT.getIn(boundAgent(ctx, "named"), "endpoint"));
			assertEquals(Status.COMPLETE, importWith(ctx, "open", origin, null).getStatus(), "without auth the agent may be anywhere");

			for (ACell bad : new ACell[] {Strings.create("localhost:9"), Strings.create("ftp://localhost"), CVMBool.TRUE}) {
				assertEquals(A2AAdapter.INVALID_AUTH_ORIGIN, importWith(ctx, "bad", origin, auth.assoc(Fields.ORIGIN, bad)).getErrorMessage());
			}
		} finally {
			remote.stop(0);
		}
	}

	private static Job importWith(RequestContext ctx, String name, String url, AMap<AString, ACell> auth) {
		AMap<AString, ACell> input = Maps.of(Fields.NAME, name, Fields.URL, url);
		if (auth != null) input = input.assoc(Strings.create("auth"), auth);
		Job job = TestServer.ENGINE.jobs().invokeOperation("v/ops/a2a/import-agent", input, ctx);
		try {
			job.awaitResult(10_000);
		} catch (covia.exception.JobFailedException e) {
			assertEquals(Status.FAILED, job.getStatus());
		}
		return job;
	}

	private static ACell boundAgent(RequestContext ctx, String name) {
		ACell read = TestServer.ENGINE.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/a2a/agents/" + name), ctx).awaitResult(10_000);
		return RT.getIn(read, Fields.VALUE, "agent");
	}

	@Test
	void importComparesOriginsAndKeepsHttps() {
		AMap<AString, ACell> auth = Maps.of("kind", "bearer", "secret", "s/PARTNER");
		String card = "https://agent.example/card";
		A2AAdapter.requireEndpointFor(card, "https://AGENT.example:443/rpc", auth);
		A2AAdapter.requireEndpointFor(card, "https://rpc.example/rpc", null);
		A2AAdapter.requireEndpointFor("http://agent.example/card", "https://agent.example/rpc", null);
		for (String endpoint : new String[] {"https://agent.example:8443/rpc", "https://agent.example.other.example/rpc", "https://agent.example@other.example/rpc"}) {
			assertThrows(InvalidInputException.class, () -> A2AAdapter.requireEndpointFor(card, endpoint, auth), endpoint);
		}
		String plain = "http://agent.example", reason = A2AAdapter.ENDPOINT_NOT_HTTPS.formatted("https://agent.example", plain);
		var named = auth.assoc(Fields.ORIGIN, Strings.create(plain));
		for (var given : java.util.Arrays.asList(null, auth, named)) {
			assertEquals(reason, assertThrows(InvalidInputException.class,
				() -> A2AAdapter.requireEndpointFor(card, plain + "/rpc", given)).getMessage());
		}
	}

	private static String agentInterface(String url, String binding, String version) {
		return "{\"url\":\"" + url + "\",\"protocolBinding\":\"" + binding + "\",\"protocolVersion\":\"" + version + "\"}";
	}

	private static ACell importedEndpoint(String url) throws Exception {
		Job job = TestServer.COVIA.invokeSync("v/ops/a2a/import-agent", Maps.of(Fields.NAME, "interfaces", Fields.URL, url));
		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		Job read = TestServer.COVIA.invokeSync("v/ops/covia/read", Maps.of(Fields.PATH, "w/a2a/agents/interfaces"));
		return RT.getIn(read.getOutput(), Fields.VALUE, "agent", "endpoint");
	}

	private static void assertImportFails(String url, String reason) throws Exception {
		Job job = TestServer.COVIA.invokeSync("v/ops/a2a/import-agent", Maps.of(Fields.NAME, "no-agent", Fields.URL, url));
		assertEquals(Status.FAILED, job.getStatus());
		assertEquals(reason, job.getErrorMessage());
	}

	@Test
	void bearerSecret_resolvesFromCallingUsersSecretStore() {
		AString caller = Strings.create("did:test:a2a:bearer:" + System.nanoTime());
		User user = TestServer.ENGINE.getVenueState().users().ensure(caller);
		user.secrets().store("PARTNER_TOKEN", "stored-token",
				SecretStore.keys(TestServer.ENGINE.getKeyPair()));

		A2AAdapter adapter = (A2AAdapter) TestServer.ENGINE.getAdapter("a2a");
		String resolved = adapter.resolveBearer(
				Maps.of(Fields.BEARER_SECRET, Strings.create("s/PARTNER_TOKEN")),
				RequestContext.of(caller), "https://partner.example/a2a");

		assertEquals("stored-token", resolved);
	}

	@Test
	void bearerInputs_areMutuallyExclusive() {
		A2AAdapter adapter = (A2AAdapter) TestServer.ENGINE.getAdapter("a2a");
		InvalidInputException error = assertThrows(InvalidInputException.class,
				() -> adapter.resolveBearer(Maps.of(
						Fields.BEARER_SECRET, Strings.create("s/PARTNER_TOKEN"),
						Fields.BEARER_TOKEN, Strings.create("literal-token")),
						RequestContext.of(Strings.create("did:test:a2a:conflict")), "https://partner.example/a2a"));
		assertFalse(error.getMessage().isBlank());
	}

	@Test
	void bearerSecret_ofAnotherUserNeedsAUrlBoundGrant() {
		var aliceKP = convex.core.crypto.AKeyPair.generate();
		AString aliceDID = convex.auth.ucan.UCAN.toDIDKey(aliceKP.getAccountKey());
		AString bobDID = convex.auth.ucan.UCAN.toDIDKey(convex.core.crypto.AKeyPair.generate().getAccountKey());
		TestServer.ENGINE.getVenueState().users().ensure(aliceDID).secrets().store("PARTNER_TOKEN", "alice-token",
				SecretStore.keys(TestServer.ENGINE.getKeyPair()));
		A2AAdapter adapter = (A2AAdapter) TestServer.ENGINE.getAdapter("a2a");
		AString ref = Strings.create(aliceDID + "/s/PARTNER_TOKEN");
		var input = Maps.of(Fields.BEARER_SECRET, ref);

		assertThrows(covia.exception.AuthException.class,
				() -> adapter.resolveBearer(input, RequestContext.of(bobDID), "https://partner.example/a2a"));

		var grant = convex.auth.ucan.UCAN.create(aliceKP, convex.auth.ucan.UCAN.fromDIDKey(bobDID),
				System.currentTimeMillis() / 1000 + 3600,
				convex.core.data.Vectors.of(convex.auth.ucan.Capability.create(ref, covia.api.Abilities.SECRET_USE,
						Maps.of(Strings.create("url"), Strings.create("https://partner.example/a2a")))),
				convex.core.data.Vectors.empty());
		RequestContext bob = RequestContext.of(bobDID).withProofs(convex.core.data.Vectors.of(grant.toMap()));
		assertEquals("alice-token", adapter.resolveBearer(input, bob, "https://partner.example/a2a/rpc"));
		assertThrows(covia.exception.AuthException.class,
				() -> adapter.resolveBearer(input, bob, "https://other.example/a2a"));
	}

	@Test
	void importedAgent_resolvesCardApiKeyFromSecretStore() throws Exception {
		AtomicReference<String> apiKey = new AtomicReference<>();
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		int port = remote.getAddress().getPort();
		String base = "http://localhost:" + port;
		remote.createContext("/.well-known/agent-card.json", exchange -> {
			String body = "{\"name\":\"API-key agent\","
				+ "\"supportedInterfaces\":[{\"url\":\"" + base + "/rpc\"}],"
				+ "\"securitySchemes\":{\"partner\":{\"apiKeySecurityScheme\":{"
				+ "\"location\":\"header\",\"name\":\"X-Partner-Key\"}}}}";
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		remote.createContext("/rpc", exchange -> {
			apiKey.set(exchange.getRequestHeaders().getFirst("X-Partner-Key"));
			byte[] bytes = ("{\"jsonrpc\":\"2.0\",\"id\":\"reply\",\"result\":{"
				+ "\"id\":\"remote-task\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}}")
				.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		remote.start();
		try {
			AString caller = TestServer.ENGINE.publicPrincipal();
			User user = TestServer.ENGINE.getVenueState().users().ensure(caller);
			user.secrets().store("A2A_PARTNER_" + port, "key-value",
				SecretStore.keys(TestServer.ENGINE.getKeyPair()));
			String alias = "api-key-" + port;
			String secretRef = "s/A2A_PARTNER_" + port;

			Job imported = TestServer.COVIA.invokeSync("v/ops/a2a/import-agent", Maps.of(
				Fields.NAME, Strings.create(alias),
				Fields.URL, Strings.create(base),
				Strings.create("auth"), Maps.of(
					Strings.create("scheme"), Strings.create("partner"),
					Strings.create("secret"), Strings.create(secretRef))));
			assertEquals(Status.COMPLETE, imported.getStatus(), imported.getErrorMessage());
			assertTrue(!imported.getOutput().toString().contains("key-value"));

			Job get = TestServer.COVIA.invokeSync("v/ops/a2a/get-task", Maps.of(
				Strings.create("agent"), Strings.create("w/a2a/agents/" + alias),
				Fields.ID, Strings.create("remote-task")));
			assertEquals(Status.COMPLETE, get.getStatus(), get.getErrorMessage());
			assertEquals("key-value", apiKey.get());
		} finally {
			remote.stop(0);
		}
	}

	// ==================== send via the internal path ====================

	@Test
	void send_invokableInternally_delegatesToJob() throws Exception {
		// Regression (#85 delegation pattern, caught live by an agent calling
		// a2a_send as a tool): send is implemented only in the Job-aware
		// dispatch, so the transient-Job internal path must delegate to a real,
		// owner-attributed Job — not throw "Unknown a2a sub-operation".
		RequestContext ctx = RequestContext.of(Strings.create("did:test:a2a:internal"));
		var engine = covia.venue.TestServer.ENGINE;
		long before = engine.jobs().getJobs(ctx).count();
		try {
			engine.jobs().invokeInternal("v/ops/a2a/raw/send",
				Maps.of(Fields.URL, Strings.create("http://127.0.0.1:9/a2a"),
					Fields.MESSAGE, coviaMessageRecord("internal hello")),
				ctx).get(30, java.util.concurrent.TimeUnit.SECONDS);
		} catch (java.util.concurrent.ExecutionException e) {
			// Transport failure against the unreachable remote is expected —
			// the regression is the internal path rejecting send outright.
			String msg = String.valueOf(e.getCause().getMessage());
			assertTrue(!msg.contains("Unknown a2a sub-operation"), msg);
		}
		assertTrue(engine.jobs().getJobs(ctx).count() > before,
			"internal a2a:send must persist a mirror Job");
	}

	// ==================== getAgentCard ====================

	@Test
	void getAgentCard_returnsValidCard() throws Exception {
		VenueHTTP covia = TestServer.COVIA;
		Job job = covia.invokeSync("v/ops/a2a/raw/agent-card", Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL)));

		assertEquals(Status.COMPLETE, job.getStatus(), job.getErrorMessage());
		ACell output = job.getOutput();
		assertTrue(output instanceof AMap);
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> card = (AMap<AString, ACell>) output;
		assertNotNull(card.get(Strings.create("name")));
		assertNotNull(card.get(Strings.create("supportedInterfaces")));
		assertNotNull(card.get(Strings.create("version")));
	}

	// ==================== send — mirror to INPUT_REQUIRED ====================

	@Test
	void send_mirrorsInputRequiredFromRemoteChatOp() throws Exception {
		VenueHTTP covia = TestServer.COVIA;
		// Async invoke + server-side poll; INPUT_REQUIRED is non-terminal so
		// invokeSync would block forever.
		Job seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.MESSAGE, coviaMessageRecord("hello from test")));

		AMap<AString, ACell> data = awaitStable(seed.getID());
		assertEquals(Status.INPUT_REQUIRED, RT.ensureString(data.get(Fields.STATUS)),
				"Remote test:chat op goes INPUT_REQUIRED; adapter must mirror it onto the local Job");

		AString remoteTaskId = remoteId(data);
		assertNotNull(remoteTaskId, "The local Job records the remote Task it follows");

		ACell output = data.get(Fields.OUTPUT);
		assertTrue(output instanceof AMap);
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> task = (AMap<AString, ACell>) output;
		assertEquals(remoteTaskId, RT.ensureString(task.get(Strings.create("id"))));
	}

	// ==================== continuation — replying to a mirrored task ====================

	/** #507: a reply delivered to the mirror Job is relayed to the remote Task,
	 *  and the Job reflects the remote agent's response before delivery returns. */
	@Test
	void send_relaysDeliveredRepliesToTheRemoteTask() throws Exception {
		VenueHTTP covia = TestServer.COVIA;
		Job seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.MESSAGE, coviaMessageRecord("hello from test")));
		String jobId = seed.getID().toHexString();
		assertEquals(Status.INPUT_REQUIRED,
				RT.ensureString(awaitStable(seed.getID()).get(Fields.STATUS)));

		// An A2A-shaped reply: the remote chat op echoes it and asks again.
		covia.sendMessage(jobId, coviaMessageRecord("second turn"));
		AMap<AString, ACell> echoed = TestServer.ENGINE.jobs().getJobData(seed.getID());
		assertEquals(Status.INPUT_REQUIRED, RT.ensureString(echoed.get(Fields.STATUS)));
		assertTrue(String.valueOf(RT.getIn(echoed, Fields.OUTPUT, "artifacts")).contains("second turn"),
				"the mirror carries the remote agent's response to the reply: " + echoed.get(Fields.OUTPUT));

		// A bare REST body ({content}) is relayed too, and ends the remote task.
		covia.sendMessage(jobId, Maps.of(Fields.CONTENT, Strings.create("done")));
		// A finished job leaves the active cache, so read the owner's record.
		AMap<AString, ACell> finished = covia.getJobData(seed.getID()).get(5, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(Status.COMPLETE, RT.ensureString(finished.get(Fields.STATUS)));
	}

	/** A venue before 0.13 answers {@code SendMessage} with the Task itself, not under {@code task}. */
	@Test
	void send_followsAnAgentThatAnswersWithTheTaskItself() throws Exception {
		HttpServer remote = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		remote.createContext("/a2a", exchange -> {
			String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String state = request.contains("second turn") ? "TASK_STATE_COMPLETED" : "TASK_STATE_INPUT_REQUIRED";
			byte[] bytes = ("{\"jsonrpc\":\"2.0\",\"id\":\"reply\",\"result\":{"
				+ "\"id\":\"older-task\",\"contextId\":\"older-context\",\"status\":{\"state\":\"" + state + "\"}}}")
				.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		remote.start();
		try {
			VenueHTTP covia = TestServer.COVIA;
			Job seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
				Fields.URL, Strings.create("http://localhost:" + remote.getAddress().getPort()),
				Fields.MESSAGE, coviaMessageRecord("hello from test")));
			AMap<AString, ACell> asked = awaitStable(seed.getID());
			assertEquals(Status.INPUT_REQUIRED, RT.ensureString(asked.get(Fields.STATUS)));
			assertEquals("older-task", String.valueOf(remoteId(asked)));

			covia.sendMessage(seed.getID().toHexString(), coviaMessageRecord("second turn"));
			AMap<AString, ACell> finished = covia.getJobData(seed.getID()).get(5, java.util.concurrent.TimeUnit.SECONDS);
			assertEquals(Status.COMPLETE, RT.ensureString(finished.get(Fields.STATUS)));
			assertEquals(Strings.create("older-task"), RT.getIn(finished, Fields.OUTPUT, "id"));
		} finally {
			remote.stop(0);
		}
	}

	/** #507: a reply the remote agent refuses, or never acknowledges, is an error
	 *  to the deliverer and leaves the mirror exactly where it was. */
	@Test
	void send_surfacesUndeliveredRepliesToTheDeliverer() throws Exception {
		AtomicReference<String> continuationStatus = new AtomicReference<>("rejected");
		AtomicReference<ACell> continuation = new AtomicReference<>();
		HttpServer peer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		peer.createContext("/a2a", exchange -> {
			ACell request = convex.core.util.JSON.parse(
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			ACell message = RT.getIn(request, "params", "message");
			boolean isContinuation = message != null && RT.getIn(message, "taskId") != null;
			if (isContinuation) continuation.set(message);
			int status = 200;
			String body = "{\"jsonrpc\":\"2.0\",\"id\":\"reply\",\"result\":{\"task\":{"
					+ "\"id\":\"a2a-remote\",\"contextId\":\"test-context\","
					+ "\"status\":{\"state\":\"TASK_STATE_INPUT_REQUIRED\"}}}}";
			if (isContinuation && "rejected".equals(continuationStatus.get())) {
				body = "{\"jsonrpc\":\"2.0\",\"id\":\"reply\",\"error\":"
						+ "{\"code\":-32004,\"message\":\"task is not accepting messages\"}}";
			} else if (isContinuation) {
				status = 503;
			}
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			try (var out = exchange.getResponseBody()) { out.write(bytes); }
		});
		peer.start();
		VenueHTTP covia = TestServer.COVIA;
		Job seed = null;
		try {
			seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
					Fields.URL, Strings.create("http://localhost:" + peer.getAddress().getPort()),
					Fields.MESSAGE, coviaMessageRecord("hello fake peer")));
			String jobId = seed.getID().toHexString();
			assertEquals(Status.INPUT_REQUIRED,
					RT.ensureString(awaitStable(seed.getID()).get(Fields.STATUS)));

			// A JSON-RPC error is a definite refusal: 409 to the deliverer.
			assertThrows(covia.exception.InvalidStateException.class,
					() -> covia.sendMessage(jobId, coviaMessageRecord("refused")));
			assertEquals(Strings.create("a2a-remote"), RT.getIn(continuation.get(), "taskId"),
					"the continuation addresses the mirrored remote task");
			assertEquals(Strings.create("test-context"), RT.getIn(continuation.get(), "contextId"));
			assertEquals(Status.INPUT_REQUIRED, RT.ensureString(
					TestServer.ENGINE.jobs().getJobData(seed.getID()).get(Fields.STATUS)));

			// A 5xx leaves delivery unknown: 502, never a silent success.
			continuationStatus.set("unavailable");
			assertThrows(covia.exception.ResponseException.class,
					() -> covia.sendMessage(jobId, coviaMessageRecord("lost")));
			assertEquals(Status.INPUT_REQUIRED, RT.ensureString(
					TestServer.ENGINE.jobs().getJobData(seed.getID()).get(Fields.STATUS)));
		} finally {
			if (seed != null) covia.cancelJob(seed.getID());
			peer.stop(0);
		}
	}

	/** A working remote Task's status message is the mirror's progress, in its record. */
	@Test
	void send_showsAWorkingRemoteTasksStatusMessageAsProgress() throws Exception {
		HttpServer peer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		peer.createContext("/a2a", exchange -> {
			exchange.getRequestBody().readAllBytes();
			String body = "{\"jsonrpc\":\"2.0\",\"id\":\"reply\",\"result\":{\"task\":{"
					+ "\"id\":\"a2a-working\",\"contextId\":\"test-context\","
					+ "\"status\":{\"state\":\"TASK_STATE_WORKING\",\"message\":{\"messageId\":\"m1\","
					+ "\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"Reading the sources\"}]}}}}}";
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var out = exchange.getResponseBody()) { out.write(bytes); }
		});
		peer.start();
		Job seed = null;
		try {
			seed = TestServer.COVIA.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
					Fields.URL, Strings.create("http://localhost:" + peer.getAddress().getPort()),
					Fields.MESSAGE, coviaMessageRecord("research this")));
			convex.core.data.Blob id = seed.getID();
			Job mirror = TestServer.ENGINE.jobs().getJob(id);
			assertNotNull(mirror, "the mirror Job is live while its remote task runs");
			TestEngine.awaitJob(mirror, j -> "Reading the sources".equals(Job.progressMessage(
					j.getData().get(Fields.PROGRESS))), 10_000,
					() -> "no progress on the mirror: " + TestServer.ENGINE.jobs().getJobData(id));
			assertEquals(Status.STARTED, RT.ensureString(TestServer.ENGINE.jobs().getJobData(id).get(Fields.STATUS)));
		} finally {
			if (seed != null) TestServer.COVIA.cancelJob(seed.getID());
			peer.stop(0);
		}
	}

	// ==================== getTask — fetch existing remote task ====================

	@Test
	void getTask_roundTripsRemoteTaskViaLocalAdapter() throws Exception {
		VenueHTTP covia = TestServer.COVIA;

		Job seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.MESSAGE, coviaMessageRecord("seed task")));
		AMap<AString, ACell> data = awaitStable(seed.getID());
		String remoteTaskId = remoteId(data).toString();

		// Act: fetch it back via a2a:get-task (this one does reach COMPLETE)
		Job getJob = covia.invokeSync("v/ops/a2a/raw/get-task", Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.ID, Strings.create(remoteTaskId)));

		assertEquals(Status.COMPLETE, getJob.getStatus(), getJob.getErrorMessage());
		ACell output = getJob.getOutput();
		assertTrue(output instanceof AMap);
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> task = (AMap<AString, ACell>) output;
		assertEquals(remoteTaskId, RT.ensureString(task.get(Strings.create("id"))).toString());
	}

	@Test
	void getTask_unknownIdSurfacesRemoteError() throws Exception {
		VenueHTTP covia = TestServer.COVIA;

		Job job = covia.invokeSync("v/ops/a2a/raw/get-task", Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.ID, Strings.create("000000000000000000000000deadbeef")));

		// Remote returns JSON-RPC error (TaskNotFound); adapter surfaces it as
		// a failed Job with null output.
		assertEquals(Status.FAILED, job.getStatus());
		assertNotNull(job.getErrorMessage());
		assertFalse(job.getErrorMessage().isBlank());
	}

	// ==================== cancel — terminate remote running task ====================

	@Test
	void cancel_transitionsRemoteToCanceled() throws Exception {
		VenueHTTP covia = TestServer.COVIA;

		Job seed = covia.startJob(Strings.create("v/ops/a2a/raw/send"), Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.MESSAGE, coviaMessageRecord("cancel me")));
		AMap<AString, ACell> data = awaitStable(seed.getID());
		String remoteTaskId = remoteId(data).toString();

		// Act: cancel
		Job cancelJob = covia.invokeSync("v/ops/a2a/raw/cancel", Maps.of(
				Fields.URL, Strings.create(TestServer.BASE_URL),
				Fields.ID, Strings.create(remoteTaskId)));

		// INPUT_REQUIRED is an interrupted (non-terminal) state per A2A spec,
		// so cancellation is valid. Either we get the canceled Task or — if the
		// server treats it as terminal — we get a TaskNotCancelable error.
		if (cancelJob.getStatus() == Status.FAILED) {
			assertFalse(cancelJob.getErrorMessage().isBlank());
			return;
		}
		assertEquals(Status.COMPLETE, cancelJob.getStatus(), cancelJob.getErrorMessage());
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> task = (AMap<AString, ACell>) cancelJob.getOutput();
		AMap<?, ?> status = (AMap<?, ?>) task.get(Strings.create("status"));
		assertEquals("TASK_STATE_CANCELED",
				RT.ensureString(status.get(Strings.create("state"))).toString());
	}

	// ==================== url validation ====================

	@Test
	void getAgentCard_missingUrlFailsJob() throws Exception {
		VenueHTTP covia = TestServer.COVIA;
		Job job = covia.invokeSync("v/ops/a2a/raw/agent-card", Maps.of());
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	void getTask_missingIdNamesRemoteTaskId() throws Exception {
		Job job = TestServer.COVIA.invokeSync("v/ops/a2a/raw/get-task", Maps.of(
			Fields.URL, Strings.create(TestServer.BASE_URL)));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	// ==================== helpers ====================

	/**
	 * Build a Covia-shaped message record matching what A2ACodec.toMessageRecord
	 * produces — {role, parts: [{type:"text", text:...}], messageId?}.
	 */
	private static AMap<AString, ACell> coviaMessageRecord(String text) {
		return Maps.of(
				A2ACodec.ROLE, Strings.create("user"),
				A2ACodec.PARTS, Vectors.of(Maps.of(
						Fields.TYPE, Strings.intern("text"),
						Fields.TEXT, Strings.create(text))),
				A2ACodec.MESSAGE_ID, Strings.create("msg-" + System.nanoTime()));
	}

	/**
	 * Waits on the local engine's live Job (bypassing HTTP) until it leaves the
	 * PENDING/STARTED transient states. Used by tests that expect a stable but
	 * non-terminal outcome (e.g. INPUT_REQUIRED).
	 */
	private static AMap<AString, ACell> awaitStable(Blob jobId) {
		// Direct active-cache lookup bypasses ownership — fine for test
		// observation; we're just waiting for status to settle.
		Job job = TestServer.ENGINE.jobs().getJob(jobId);
		if (job != null) {
			TestEngine.awaitJob(job, j -> !Status.PENDING.equals(j.getStatus()) && !Status.STARTED.equals(j.getStatus()),
				10_000, () -> "Job never left PENDING/STARTED");
		}
		AMap<AString, ACell> data = TestServer.ENGINE.jobs().getJobData(jobId);
		assertNotNull(data, "the Job has a record");
		return data;
	}

	/** Waits for the A2A mirror Job to record the remote task it follows. */
	private static AString awaitRemoteTaskId(covia.venue.Engine engine, Blob jobId) {
		Job mirror = engine.jobs().getJob(jobId);
		if (mirror != null) {
			TestEngine.awaitJob(mirror, j -> remoteId(j.getData()) != null, 10_000,
				() -> "A2A mirror never recorded its remote task id: " + engine.jobs().getJobData(jobId));
		}
		AMap<AString, ACell> data = engine.jobs().getJobData(jobId,
			RequestContext.of(engine.publicPrincipal()));
		AString taskId = data != null ? remoteId(data) : null;
		assertNotNull(taskId, "A2A mirror never recorded its remote task id: " + data);
		return taskId;
	}

	/** The remote Task a job record says its A2A send follows. */
	private static AString remoteId(AMap<AString, ACell> data) {
		return RT.ensureString(RT.getIn(data, RemoteJobs.DELEGATION, RemoteJobs.REMOTE_ID));
	}
}
