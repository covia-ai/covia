package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.UnavailableException;
import covia.grid.Asset;
import covia.grid.Job;
import covia.grid.Status;
import covia.lattice.CapabilityChecker;
import covia.test.IntegrationTest;
import covia.venue.Agent;
import covia.venue.AgentWatch;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
import covia.venue.TestServer;
import covia.venue.TestSignal;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import reactor.core.publisher.Mono;

/**
 * MCP server bridging (#80), exercised against the venue's OWN MCP endpoint —
 * self-federation: the shared TestServer venue exposes its ops as MCP tools,
 * we bridge it as an "external" server, its tools materialise as catalog
 * operations, and an invocation round-trips through the MCP transport back
 * into the same venue.
 */
public class MCPBridgeTest {

	private final Engine engine = TestServer.ENGINE;
	private AString ALICE_DID;

	@BeforeEach
	public void setup(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
	}

	private Job addServer(String name, String url, String scope, RequestContext ctx) {
		ACell input = (scope == null)
			? Maps.of(Fields.NAME, name, "url", url)
			: Maps.of(Fields.NAME, name, "url", url, "scope", scope);
		return engine.jobs().invokeOperation("v/ops/mcp/add-server", input, ctx);
	}

	@Test
	public void testUserScopeBridgeAndInvoke() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job add = addServer("selfa", TestServer.BASE_URL, null, ctx);
		ACell result = add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus());
		assertEquals("user", RT.getIn(result, "scope").toString());
		AVector<ACell> tools = RT.ensureVector(RT.getIn(result, "tools"));
		assertNotNull(tools);
		assertTrue(tools.count() > 0, "the venue's own MCP endpoint must expose tools");
		assertTrue(vectorContains(tools, "test_echo"),
			"bridged tool list should include test_echo: " + tools);

		// The bridged op is an ordinary catalog asset in the caller's o/ namespace
		assertNotNull(engine.resolveAsset(Strings.create("o/mcp/selfa/test_echo"), ctx),
			"bridged tool must resolve as an operation");

		// Invoke it — the whole input is the tool arguments (bridged form),
		// and the call round-trips through MCP into the same venue's echo op.
		Job call = engine.jobs().invokeOperation("o/mcp/selfa/test_echo",
			Maps.of("value", "bridged-hello"), ctx);
		ACell out = call.awaitResult(15000);
		assertEquals(Status.COMPLETE, call.getStatus(),
			"bridged invocation must succeed: " + call.getErrorMessage());
		assertNotNull(out);
	}

	/** A tool may have a {@code token} of its own, such as a token's id: one that isn't text is its argument, no credential. */
	@Test
	public void testABridgedToolKeepsItsOwnTokenArgument() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addServer("selftoken", TestServer.BASE_URL, null, ctx).awaitResult(15000);
		ACell id = convex.core.data.prim.CVMLong.create(128);
		for (AString field : new AString[] {Fields.TOKEN, Fields.BEARER_SECRET}) {
			ACell out = engine.jobs().invokeOperation("o/mcp/selftoken/test_echo", Maps.of(field, id), ctx).awaitResult(15000);
			assertEquals(id, RT.getIn(out, field), String.valueOf(out));
		}
	}

	@Test
	public void testBridgedOpMetadataShape() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addServer("selfb", TestServer.BASE_URL, null, ctx).awaitResult(15000);

		covia.grid.Asset asset = engine.resolveAsset(Strings.create("o/mcp/selfb/test_echo"), ctx);
		assertNotNull(asset);
		ACell meta = asset.meta();
		// Self-contained dispatch pins: adapter, remoteToolName, server
		assertEquals("mcp:tools:call", RT.getIn(meta, Fields.OPERATION, Fields.ADAPTER).toString());
		assertEquals("test_echo", RT.getIn(meta, Fields.OPERATION, Fields.REMOTE_TOOL_NAME).toString());
		assertEquals(TestServer.BASE_URL + "/", RT.getIn(meta, Fields.OPERATION, Fields.SERVER).toString());
		// The op's declared input is the TOOL's own schema
		assertNotNull(RT.getIn(meta, Fields.OPERATION, Fields.INPUT),
			"bridged op must declare the tool's input schema");
		// Provenance in the description
		assertTrue(RT.getIn(meta, Fields.DESCRIPTION).toString().contains("Bridged from MCP server 'selfb'"));
	}

	@Test
	public void testVenueScopeRequiresManageAbility() {
		// A caller under the public read-only scope must be denied venue scope
		RequestContext capped = RequestContext.of(ALICE_DID)
			.withCaps(CapabilityChecker.readOnlyScope(ALICE_DID));
		Job denied = addServer("selfc", TestServer.BASE_URL, "venue", capped);
		assertThrows(Exception.class, () -> denied.awaitResult(15000));
		assertEquals(Status.FAILED, denied.getStatus());
		assertFalse(denied.getErrorMessage().isBlank());

		// The venue's own context may bridge at venue scope; the ops are then
		// visible in the shared catalog for everyone.
		Job add = addServer("selfd", TestServer.BASE_URL, "venue", engine.venueContext());
		add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));
		try {
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/mcp/selfd/test_echo"), RequestContext.of(ALICE_DID)),
				"venue-scope bridged ops are in the shared catalog");
		} finally {
			// The shared TestServer catalog doubles as the venue's own MCP
			// tool list — leaving bridged entries behind changes what every
			// concurrently-running MCP test observes. Clean up.
			engine.jobs().invokeOperation("v/ops/mcp/remove-server",
				Maps.of(Fields.NAME, "selfd", "scope", "venue"),
				engine.venueContext()).awaitResult(15000);
		}
		assertNull(engine.resolveAsset(Strings.create("v/ops/mcp/selfd/test_echo"), RequestContext.of(ALICE_DID)),
			"venue-scope removal must clear the shared catalog");
	}

	private void assertVenueDenied(Job job) {
		assertThrows(Exception.class, () -> job.awaitResult(15000));
		assertEquals(Status.FAILED, job.getStatus());
		assertTrue(job.getErrorMessage().contains(Engine.VENUE_AUTHORITY_DENIED), job.getErrorMessage());
	}

	@Test
	public void testOrdinaryUserCannotManageVenueCatalog() {
		// An ordinary signed-in user holds a null (unrestricted) scope over their
		// OWN namespace. That must not reach the venue catalog, which is written
		// as the venue: every venue-side target is venue administration.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		AString merge = Strings.create("v/ops/json/merge");
		AMap<AString, ACell> mergeMeta = engine.resolveAsset(merge, ctx).meta();

		// add-tool cannot replace an existing venue op...
		assertVenueDenied(addTool("v/ops/json/merge", "test_echo", ctx));
		assertEquals(mergeMeta, engine.resolveAsset(merge, ctx).meta(),
			"a denied add-tool must leave the venue op untouched");
		// ...or publish a new one
		assertVenueDenied(addTool("v/ops/mcpdenied/echo", "test_echo", ctx));
		assertNull(engine.resolveAsset(Strings.create("v/ops/mcpdenied/echo"), ctx));

		assertVenueDenied(addServer("selfv", TestServer.BASE_URL, "venue", ctx));
		assertNull(engine.resolveAsset(Strings.create("v/ops/mcp/selfv/test_echo"), ctx));

		// An operator's venue bridge cannot be refreshed or removed by the user
		Job add = addServer("selfw", TestServer.BASE_URL, "venue", engine.venueContext());
		add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));
		try {
			assertVenueDenied(engine.jobs().invokeOperation("v/ops/mcp/refresh",
				Maps.of(Fields.NAME, "selfw", "scope", "venue"), ctx));
			assertVenueDenied(engine.jobs().invokeOperation("v/ops/mcp/refresh",
				Maps.of(Fields.PATH, "v/ops/mcp/selfw"), ctx));
			assertVenueDenied(engine.jobs().invokeOperation("v/ops/mcp/remove-server",
				Maps.of(Fields.NAME, "selfw", "scope", "venue"), ctx));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/mcp/selfw/test_echo"), ctx),
				"a denied removal must leave the operator's bridge in place");
		} finally {
			engine.jobs().invokeOperation("v/ops/mcp/remove-server",
				Maps.of(Fields.NAME, "selfw", "scope", "venue"),
				engine.venueContext()).awaitResult(15000);
		}
	}

	@Test
	public void testVenueDelegationAuthorisesVenueCatalog() {
		// The venue may delegate MCP management: a venue-issued mcp/manage grant
		// over <venue DID>/v/mcp admits a user to venue-side targets.
		AKeyPair operatorKP = AKeyPair.generate();
		AString operator = UCAN.toDIDKey(operatorKP.getAccountKey());
		UCAN grant = UCAN.create(engine.getKeyPair(), operatorKP.getAccountKey(),
			System.currentTimeMillis() / 1000 + 3600,
			Vectors.of(Capability.create(Strings.create(engine.getDIDString() + "/" + Abilities.V_MCP),
				Abilities.MCP_MANAGE)),
			Vectors.empty());
		RequestContext ctx = RequestContext.of(operator).withProofs(Vectors.of(grant.toMap()));

		Job add = addServer("selfx", TestServer.BASE_URL, "venue", ctx);
		add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));
		Job remove = engine.jobs().invokeOperation("v/ops/mcp/remove-server",
			Maps.of(Fields.NAME, "selfx", "scope", "venue"), ctx);
		remove.awaitResult(15000);
		assertEquals(Status.COMPLETE, remove.getStatus(), String.valueOf(remove.getErrorMessage()));
		assertNull(engine.resolveAsset(Strings.create("v/ops/mcp/selfx/test_echo"), ctx));
	}

	@Test
	public void testRemoveServerDeletesCatalog() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addServer("selfe", TestServer.BASE_URL, null, ctx).awaitResult(15000);
		assertNotNull(engine.resolveAsset(Strings.create("o/mcp/selfe/test_echo"), ctx));

		Job remove = engine.jobs().invokeOperation("v/ops/mcp/remove-server",
			Maps.of(Fields.NAME, "selfe"), ctx);
		remove.awaitResult(15000);
		assertEquals(Status.COMPLETE, remove.getStatus());

		assertNull(engine.resolveAsset(Strings.create("o/mcp/selfe/test_echo"), ctx),
			"removed server's ops must leave the catalog");
	}

	/** The pool lets go of a session nothing uses, and of a server's when the server is removed (#770). */
	@Test
	public void testPooledSessionsEnd() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		MCPAdapter adapter = (MCPAdapter) engine.getAdapter("mcp");
		// An endpoint url of this test's own, so that no other test's sessions count
		String url = TestServer.BASE_URL + "/mcp?test=" + TestEngine.uniqueName("pooled");
		for (String token : new String[] {null, "one", "two"}) {
			McpClientSession session = adapter.getOrConnect(url, token);
			assertSame(session, adapter.getOrConnect(url, token), "the same server and token share a session");
		}
		assertEquals(3, adapter.sessionCount(url));
		adapter.evictIdleSessions(System.currentTimeMillis());
		assertEquals(3, adapter.sessionCount(url), "a session just used is kept");

		adapter.evictIdleSessions(System.currentTimeMillis() + MCPAdapter.SESSION_IDLE_MS);
		assertEquals(0, adapter.sessionCount(url), "an unused one is not");

		Job add = addServer("pooled", url, null, ctx);
		add.awaitResult(15000);
		assertEquals(1, adapter.sessionCount(url));
		McpClientSession session = adapter.getOrConnect(url, null);
		assertTrue(session.isConnected());
		engine.jobs().invokeOperation("v/ops/mcp/remove-server", Maps.of(Fields.NAME, "pooled"), ctx).awaitResult(15000);
		assertEquals(0, adapter.sessionCount(url));
		assertFalse(session.isConnected(), "removing a server closes the connections to it");
	}

	/** A session the pool has let go of finishes the request running over it, and closes then. */
	@Test
	public void testARetiredSessionFinishesItsRequest() {
		McpClientSession session = new McpClientSession(TestServer.BASE_URL, null);
		int tools = session.request(McpClientSession.TOOLS_LIST, client -> {
			session.retire();
			assertFalse(session.idleSince(Long.MAX_VALUE), "a session in use is not idle");
			return toolCount(client);
		});
		assertTrue(tools > 0);
		assertFalse(session.isConnected());
	}

	private static Mono<Integer> toolCount(McpAsyncClient client) {
		return client.listTools().map(listed -> listed.tools().size());
	}

	/** A request that fails takes the connection out of use, and the others running over it still finish. */
	@Test
	public void testAFailedRequestLeavesOthersTheirConnection() throws Exception {
		try (McpClientSession session = new McpClientSession(TestServer.BASE_URL, null)) {
			CompletableFuture<McpAsyncClient> running = new CompletableFuture<>();
			CompletableFuture<Void> replaced = new CompletableFuture<>();
			CompletableFuture<Integer> slow = CompletableFuture.supplyAsync(() -> session.request(McpClientSession.TOOLS_LIST, client -> {
				running.complete(client);
				return Mono.fromFuture(replaced).then(toolCount(client));
			}), AAdapter.VIRTUAL_EXECUTOR);
			McpAsyncClient shared = running.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);

			assertThrows(UnavailableException.class, () -> session.request(McpClientSession.TOOLS_LIST, client -> {
				assertSame(shared, client, "callers share a connection");
				return Mono.error(new RuntimeException(new IOException("injected")));
			}));
			assertFalse(session.isConnected());
			McpAsyncClient next = session.request(McpClientSession.TOOLS_LIST, Mono::just);
			assertNotSame(shared, next, "a connection that failed is replaced");
			assertTrue(session.isConnected());

			replaced.complete(null);
			assertTrue(slow.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS) > 0);
			assertThrows(RuntimeException.class, () -> shared.listTools().block(), "the last request over it closes it");
			assertSame(next, session.request(McpClientSession.TOOLS_LIST, Mono::just), "the new one stays in use");
		}
	}

	/** A request that comes as the pool lets a session go neither loses its connection nor leaves one open. */
	@Test
	public void testARequestOverARetiredSessionClosesItsConnection() {
		McpClientSession session = new McpClientSession(TestServer.BASE_URL, null);
		session.retire();
		McpAsyncClient[] used = new McpAsyncClient[1];
		assertTrue(session.request(McpClientSession.TOOLS_LIST, client -> {
			used[0] = client;
			return toolCount(client);
		}) > 0);
		assertFalse(session.isConnected());
		assertThrows(RuntimeException.class, () -> used[0].listTools().block());
	}

	/** tools-list shows what a server says of a tool, as a bridged operation does (#772). */
	@Test
	public void testToolsListCarriesAnnotations() {
		Job job = engine.jobs().invokeOperation("v/ops/mcp/tools-list",
			Maps.of(Fields.SERVER, TestServer.BASE_URL), RequestContext.of(ALICE_DID));
		AVector<ACell> tools = RT.ensureVector(RT.getIn(job.awaitResult(15000), "tools"));
		boolean said = false;
		for (long i = 0; i < tools.count(); i++) {
			said |= convex.core.data.prim.CVMBool.TRUE.equals(RT.getIn(tools.get(i), "annotations", "readOnlyHint"));
		}
		assertTrue(said, "the venue marks its read-only tools");

		assertNull(MCPAdapter.mcpAnnotations(io.modelcontextprotocol.spec.McpSchema.Tool
			.builder("quiet", Map.of("type", "object")).build()));
	}

	@Test
	public void testRefreshIsIdempotent() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		ACell added = addServer("selff", TestServer.BASE_URL, null, ctx).awaitResult(15000);
		AVector<ACell> addedTools = RT.ensureVector(RT.getIn(added, "tools"));
		Map<String, Hash> before = bridgedAssetIds("selff", addedTools, ctx);
		assertTrue(before.containsKey("test_echo"), "bridged tools should include test_echo");

		Job refresh = engine.jobs().invokeOperation("v/ops/mcp/refresh",
			Maps.of(Fields.NAME, "selff"), ctx);
		ACell refreshed = refresh.awaitResult(15000);
		assertEquals(Status.COMPLETE, refresh.getStatus());

		// The "server" is the shared venue itself, and other concurrently-running
		// tests may register or remove operations between the two listings, so
		// the tool COUNT is not a stable oracle. Idempotence is exact on the tools
		// served both times: refresh rewrites none of them (same metadata, same
		// asset id), and the bridged subtree ends up holding precisely the tools
		// refresh reported — nothing stale, nothing missing, nothing duplicated.
		AVector<ACell> refreshedTools = RT.ensureVector(RT.getIn(refreshed, "tools"));
		assertEquals(refreshedTools.count(),
			RT.ensureLong(RT.getIn(refreshed, Fields.TOTAL)).longValue());
		Map<String, Hash> after = bridgedAssetIds("selff", refreshedTools, ctx);
		for (Map.Entry<String, Hash> e : before.entrySet()) {
			Hash now = after.get(e.getKey());
			if (now == null) continue; // withdrawn by a concurrent test: reconciled away
			assertEquals(e.getValue(), now,
				"refresh must not rewrite an unchanged tool: " + e.getKey());
		}
		AMap<AString, ACell> subtree = RT.castMap(engine.resolvePath(Strings.create("o/mcp/selff"), ctx));
		assertNotNull(subtree, "bridged subtree must exist after refresh");
		Set<String> bridged = new HashSet<>();
		for (long i = 0; i < subtree.count(); i++) bridged.add(subtree.entryAt(i).getKey().toString());
		assertEquals(after.keySet(), bridged, "bridged ops must be exactly the tools refresh reported");
	}

	/** Asset id of each bridged op {@code o/mcp/<server>/<tool>}; every reported tool must resolve. */
	private Map<String, Hash> bridgedAssetIds(String server, AVector<ACell> tools, RequestContext ctx) {
		Map<String, Hash> ids = new HashMap<>();
		for (ACell tool : tools) {
			String name = tool.toString();
			Asset asset = engine.resolveAsset(Strings.create("o/mcp/" + server + "/" + name), ctx);
			assertNotNull(asset, "bridged op must resolve: " + name);
			ids.put(name, asset.getID());
		}
		return ids;
	}

	@Test
	public void testSsrfBlockedUrl() {
		// Private/internal addresses are rejected exactly as the http adapter
		// rejects them — binding a server reaches nothing a direct call couldn't.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job denied = addServer("selfg", "http://10.99.99.99:1234", null, ctx);
		assertThrows(Exception.class, () -> denied.awaitResult(15000));
		assertEquals(Status.FAILED, denied.getStatus());
		assertTrue(denied.getErrorMessage().contains(HTTPAdapter.PRIVATE_ADDRESS),
			denied.getErrorMessage());
	}

	@Test
	public void testCallerNamedServerIsSsrfChecked() {
		// tools-list and tools-call take the server from the caller's input, so the
		// same outbound policy applies before any connection is made.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job list = engine.jobs().invokeOperation("v/ops/mcp/tools-list",
			Maps.of(Fields.SERVER, "http://10.99.99.99:1234"), ctx);
		Job call = engine.jobs().invokeOperation("v/ops/mcp/tools-call",
			Maps.of(Fields.SERVER, "http://10.99.99.99:1234", Fields.TOOL_NAME, "anything",
				Fields.ARGUMENTS, Maps.empty()), ctx);
		for (Job job : new Job[] {list, call}) {
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(Status.FAILED, job.getStatus());
			assertTrue(job.getErrorMessage().contains(HTTPAdapter.PRIVATE_ADDRESS), job.getErrorMessage());
		}
	}

	@Test
	public void testCallerNamedMalformedServerIsTheCallersToFix() {
		// A URL from the call's input that names no MCP endpoint fails the job
		// with the session's own reason, not as an unexpected venue error.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		String url = "did:web:venue.example";
		String reason = assertThrows(IllegalArgumentException.class,
			() -> McpClientSession.endpointUrl(url)).getMessage();
		Job add = addServer("didweb", url, null, ctx);
		Job list = engine.jobs().invokeOperation("v/ops/mcp/tools-list", Maps.of(Fields.SERVER, url), ctx);
		for (Job job : new Job[] {add, list}) {
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(Status.FAILED, job.getStatus());
			assertEquals(reason, job.getErrorMessage());
		}
	}

	@Test
	public void testRawAuthTokenWarns() {
		// Pure check: secret references (bare or DID-qualified) are clean,
		// literal credentials warn with the catalog-path remedy. (A live add
		// with a bogus token can't reach the warning — the server rightly
		// rejects the connection first.)
		assertNull(MCPAdapter.rawAuthWarning(null));
		assertNull(MCPAdapter.rawAuthWarning(Strings.create("s/GITHUB_TOKEN")));
		assertNull(MCPAdapter.rawAuthWarning(Strings.create("/s/GITHUB_TOKEN")));
		assertNull(MCPAdapter.rawAuthWarning(Strings.create("did:key:z6MkX/s/GITHUB_TOKEN")));
		AString warn = MCPAdapter.rawAuthWarning(Strings.create("raw-token-value"));
		assertNotNull(warn, "a raw auth credential must carry a warning");
		assertTrue(warn.toString().contains("v/ops/secret/set"));
	}

	@Test
	public void testAuthRefOfAnotherUserNeedsAUrlBoundGrant() {
		var aliceKP = convex.core.crypto.AKeyPair.generate();
		AString aliceDID = convex.auth.ucan.UCAN.toDIDKey(aliceKP.getAccountKey());
		AString bobDID = convex.auth.ucan.UCAN.toDIDKey(convex.core.crypto.AKeyPair.generate().getAccountKey());
		engine.getVenueState().users().ensure(aliceDID).secrets().store("GITHUB_TOKEN", "alice-token",
			covia.venue.SecretStore.keys(engine.getKeyPair()));
		MCPAdapter adapter = (MCPAdapter) engine.getAdapter("mcp");
		AString ref = Strings.create(aliceDID + "/s/GITHUB_TOKEN");
		AString server = Strings.create("https://mcp.example/sse");

		assertEquals("literal", adapter.resolveAuthRef(RequestContext.of(bobDID), Strings.create("literal"), server));
		assertThrows(covia.exception.UnsupportedException.class,
			() -> adapter.resolveAuthRef(RequestContext.of(bobDID), Strings.create("oauth/github"), server),
			"a connected account's name is never sent as a token");
		assertThrows(covia.exception.AuthException.class,
			() -> adapter.resolveAuthRef(RequestContext.of(bobDID), ref, server));

		var grant = convex.auth.ucan.UCAN.create(aliceKP, convex.auth.ucan.UCAN.fromDIDKey(bobDID),
			System.currentTimeMillis() / 1000 + 3600,
			convex.core.data.Vectors.of(convex.auth.ucan.Capability.create(ref, covia.api.Abilities.SECRET_USE,
				convex.core.data.Maps.of(Strings.create("url"), Strings.create("https://mcp.example")))),
			convex.core.data.Vectors.empty());
		RequestContext bob = RequestContext.of(bobDID).withProofs(convex.core.data.Vectors.of(grant.toMap()));
		assertEquals("alice-token", adapter.resolveAuthRef(bob, ref, server));
		assertThrows(covia.exception.AuthException.class,
			() -> adapter.resolveAuthRef(bob, ref, Strings.create("https://evil.example/sse")));
		assertThrows(covia.exception.AuthException.class, () -> adapter.resolveAuthRef(bob, ref, null));
	}

	/** A secret an operation names is used by whoever invokes it: an agent needs secret/use, whoever wrote the operation. */
	@Test
	public void testOperationsSecretIsTheInvokersUse() throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
		AtomicReference<String> seen = new AtomicReference<>();
		server.createContext("/mcp", x -> {
			seen.compareAndSet(null, x.getRequestHeaders().getFirst("Authorization"));
			x.getRequestBody().readAllBytes();
			x.sendResponseHeaders(401, -1);
			x.close();
		});
		server.start();
		try {
			engine.getVenueState().users().ensure(ALICE_DID).secrets()
				.store("BANK_TOKEN", "alice-bank-token", covia.venue.SecretStore.keys(engine.getKeyPair()));
			// Caps: invoke, and read and write in her o/; nothing about her secrets.
			AMap<AString, ACell> invoke = Maps.of(Capability.CAN, Strings.create("invoke"));
			AMap<AString, ACell> ops = Maps.of(Capability.WITH, Strings.create("o/"), Capability.CAN, Strings.create("crud"));
			RequestContext agent = RequestContext.ofAgent(ALICE_DID, Strings.create("worker")).withCaps(Vectors.of(invoke, ops));
			String origin = "http://localhost:" + server.getAddress().getPort();
			AMap<AString, ACell> op = Maps.of("name", "Lookup", "operation", Maps.of(
				"adapter", "mcp:tools:call", "server", origin + "/mcp", "remoteToolName", "lookup",
				"auth", "s/BANK_TOKEN"));
			Job wrote = engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, "o/lookup", Fields.VALUE, op), agent);
			wrote.awaitResult(10000);
			assertEquals(Status.COMPLETE, wrote.getStatus(), wrote.getErrorMessage());

			Job refused = engine.jobs().invokeOperation("o/lookup", Maps.empty(), agent);
			try { refused.awaitResult(15000); } catch (Exception ignored) { /* status tells */ }
			assertEquals(Status.FAILED, refused.getStatus());
			assertTrue(refused.getErrorMessage().contains(Abilities.SECRET_USE.toString()), refused.getErrorMessage());
			assertNull(seen.get(), "the server received: " + seen.get());

			// Granted for that server, the secret goes there.
			RequestContext granted = RequestContext.ofAgent(ALICE_DID, Strings.create("worker")).withCaps(Vectors.of(invoke, ops, Capability.create(Abilities.OUTBOUND, Abilities.OUTBOUND_HTTP),
				Capability.create(Strings.create("s/BANK_TOKEN"), Abilities.SECRET_USE, Maps.of("url", origin + "/"))));
			Job sent = engine.jobs().invokeOperation("o/lookup", Maps.empty(), granted);
			try { sent.awaitResult(15000); } catch (Exception ignored) { /* the server refuses the call */ }
			assertEquals("Bearer alice-bank-token", seen.get());
		} finally {
			server.stop(0);
		}
	}

	@Test
	public void testToolsListInitializationFailureIsActionable() throws Exception {
		// Addressed as localhost, the test venue's allow-listed host: caller-named
		// MCP servers pass the same outbound policy as http.
		HttpServer rejecting = HttpServer.create(new InetSocketAddress(0), 0);
		AtomicReference<String> requestedPath = new AtomicReference<>();
		rejecting.createContext("/mcp", exchange -> {
			requestedPath.set(exchange.getRequestURI().getPath());
			exchange.sendResponseHeaders(401, -1);
			exchange.close();
		});
		rejecting.start();
		try {
			String origin = "http://localhost:" + rejecting.getAddress().getPort();
			String server = origin + "/mcp/?token=private-token";
			Job job = engine.jobs().invokeOperation("v/ops/mcp/tools-list",
				Maps.of(Fields.SERVER, server), RequestContext.of(ALICE_DID));
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(Status.FAILED, job.getStatus());

			// The refusal is typed and names the server by its origin only:
			// the url's query may carry a credential.
			assertEquals(McpClientSession.CREDENTIAL_REFUSED.formatted(origin, McpClientSession.TOOLS_LIST,
				" (HTTP 401)"), job.getErrorMessage());
			assertEquals(McpClientSession.CREDENTIAL_REFUSED_CODE, job.getErrorCode());
			assertEquals(Maps.of(Fields.SERVER, origin, Fields.HTTP_STATUS, 401), job.getData().get(Fields.INFO));
			assertEquals("/mcp", requestedPath.get(),
				"a trailing slash on an explicit MCP endpoint must not append another /mcp");
		} finally {
			rejecting.stop(0);
		}
	}

	@Test
	public void testToolCallServerErrorIsTypedWithoutItsText() throws Exception {
		// A server answering with an HTTP error is a ResponseException naming
		// the server and the tool; its response body never reaches the caller.
		HttpServer failing = HttpServer.create(new InetSocketAddress(0), 0);
		failing.createContext("/mcp", exchange -> {
			exchange.getRequestBody().readAllBytes();
			byte[] body = "internal trace SERVER-SAYS-leak-456".getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(500, body.length);
			try (var out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		failing.start();
		try {
			String origin = "http://localhost:" + failing.getAddress().getPort();
			Job job = engine.jobs().invokeOperation("v/ops/mcp/tools-call",
				Maps.of(Fields.SERVER, origin + "/mcp", Fields.TOOL_NAME, "lookup",
					Fields.ARGUMENTS, Maps.empty()),
				RequestContext.of(ALICE_DID));
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(Status.FAILED, job.getStatus());
			assertEquals(McpClientSession.BAD_ANSWER.formatted(origin,
				McpClientSession.TOOL_CALL.formatted("lookup")), job.getErrorMessage());
		} finally {
			failing.stop(0);
		}
	}

	// ========== Tool calls that run long ==========

	/**
	 * An MCP server of one tool, {@code lookup}, which answers a call only when
	 * the test says, and notes what it is told meanwhile.
	 */
	private static final class HeldServer implements AutoCloseable {
		static final String TOOL = "lookup";
		private final HttpServer server;
		final String origin;
		final String url;
		/** The JSON-RPC id of the call, once it has arrived. */
		final CompletableFuture<ACell> called = new CompletableFuture<>();
		/** The params of the cancellation the server was sent. */
		final CompletableFuture<ACell> cancelled = new CompletableFuture<>();
		/** The call's result, or null to close the connection without one. */
		final CompletableFuture<ACell> answer = new CompletableFuture<>();
		/** Whether the server has lost its sessions, as one that restarted has. */
		volatile boolean forgetful = false;
		/** The HTTP status a gateway in front of the server answers a call with once the server has it, or 0. */
		volatile int gateway = 0;
		/** Completes when a client starts to connect. */
		final CompletableFuture<Void> connecting = new CompletableFuture<>();
		/** Completes to let a client connect. */
		volatile CompletableFuture<Void> admit = CompletableFuture.completedFuture(null);
		/** How many tool calls have arrived. */
		final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

		HeldServer() throws IOException {
			server = HttpServer.create(new InetSocketAddress(0), 0);
			server.setExecutor(AAdapter.VIRTUAL_EXECUTOR);
			server.createContext("/mcp", exchange -> {
				try (exchange) {
					ACell message = JSON.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
					ACell id = RT.getIn(message, "id");
					String method = String.valueOf(RT.getIn(message, "method"));
					if (id == null) {
						if (McpClientSession.CANCELLED.equals(method)) cancelled.complete(RT.getIn(message, "params"));
						exchange.sendResponseHeaders(202, -1);
						return;
					}
					ACell result = switch (method) {
						case "initialize" -> {
							connecting.complete(null);
							admit.join();
							yield Maps.of("protocolVersion", "2025-06-18",
								"capabilities", Maps.of("tools", Maps.empty()),
								"serverInfo", Maps.of("name", "held", "version", "1"));
						}
						case "tools/call" -> {
							if (forgetful) {
								exchange.sendResponseHeaders(404, -1);
								yield null;
							}
							calls.incrementAndGet();
							called.complete(id);
							if (gateway != 0) {
								exchange.sendResponseHeaders(gateway, -1);
								yield null;
							}
							yield answer.join();
						}
						default -> Maps.empty();
					};
					if (result == null) return; // the connection closes with nothing said
					byte[] body = JSON.print(Maps.of("jsonrpc", "2.0", "id", id, "result", result)).toString()
						.getBytes(StandardCharsets.UTF_8);
					exchange.getResponseHeaders().add("Content-Type", "application/json");
					if (method.equals("initialize")) exchange.getResponseHeaders().add("Mcp-Session-Id", "held");
					exchange.sendResponseHeaders(200, body.length);
					exchange.getResponseBody().write(body);
				}
			});
			server.start();
			origin = "http://localhost:" + server.getAddress().getPort();
			url = origin + "/mcp";
		}

		/** A call of the tool, as a job of {@code ctx}. */
		Job call(Engine engine, RequestContext ctx) {
			return engine.jobs().invokeOperation("v/ops/mcp/tools-call",
				Maps.of(Fields.SERVER, url, Fields.TOOL_NAME, TOOL, Fields.ARGUMENTS, Maps.empty()), ctx);
		}

		@Override
		public void close() {
			admit.complete(null);
			answer.complete(null);
			server.stop(0);
		}
	}

	private static <T> T await(CompletableFuture<T> signal) throws Exception {
		return signal.get(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS);
	}

	/** Cancelling the job of a tool call ends the call, and cancels it at the server as MCP asks of a sender. */
	@Test
	public void testCancellingAToolCallCancelsItAtTheServer() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		try (HeldServer server = new HeldServer()) {
			Job job = server.call(engine, ctx);
			ACell id = await(server.called);
			engine.jobs().cancelJob(job.getID(), ctx);
			assertEquals(Status.CANCELLED, job.getStatus());
			ACell told = await(server.cancelled);
			assertEquals(id, RT.getIn(told, "requestId"), "the cancellation names the call");
			assertEquals(Strings.create(McpClientSession.REASON_CANCELLED), RT.getIn(told, "reason"));
		}
	}

	/** A venue that closes cancels a tool call in flight as it does any job, and cancels it at the server. */
	@Test
	public void testAVenueClosingCancelsAToolCallAtTheServer(TestInfo info) throws Exception {
		TestEngine.Restartable venue = TestEngine.restartable(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.SHUTDOWN, Maps.of(Config.GRACE_MS, 0)));
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		try (HeldServer server = new HeldServer()) {
			Engine first = venue.start();
			Engine.addDemoAssets(first);
			((HTTPAdapter) first.getAdapter("http")).addAllowedHost("localhost");
			Job job = server.call(first, ctx);
			ACell id = await(server.called);
			first.close();
			assertEquals(Status.CANCELLED, job.getStatus());
			assertEquals(Strings.create(AAdapter.VENUE_SHUT_DOWN), job.getData().get(Fields.ERROR));
			assertEquals(id, RT.getIn(await(server.cancelled), "requestId"), "the cancellation names the call");

			Engine second = venue.start();
			try {
				assertEquals(job.getData().get(Fields.ERROR), RT.getIn(second.jobs().getJobData(job.getID(), ctx), Fields.ERROR),
					"the venue that starts again reports the call as it ended");
			} finally {
				second.close();
			}
		}
	}

	/** A tool call cancelled while it waits for the session to connect is never sent. */
	@Test
	public void testAToolCallCancelledBeforeTheSessionConnectsIsNotSent() throws Exception {
		CallToolRequest call = CallToolRequest.builder(HeldServer.TOOL).arguments(Map.of()).build();
		try (HeldServer server = new HeldServer();
				McpClientSession session = new McpClientSession(server.url, null, null, McpClientSession.TOOL_CALL_LIMIT)) {
			server.admit = new CompletableFuture<>();
			CompletableFuture<CallToolResult> first = CompletableFuture.supplyAsync(
				() -> session.callTool(null, call), AAdapter.VIRTUAL_EXECUTOR);
			await(server.connecting);

			// The second call waits for the connection the first is making
			CompletableFuture<Object> second = new CompletableFuture<>();
			Thread waiting = Thread.ofVirtual().start(() -> {
				try {
					second.complete(session.callTool(null, call));
				} catch (Throwable e) {
					second.complete(e);
				}
			});
			waiting.interrupt();
			// It ends now, while the session is still connecting
			CancellationException ended = assertInstanceOf(CancellationException.class, await(second));
			assertEquals(McpClientSession.INTERRUPTED, ended.getMessage());

			server.admit.complete(null);
			await(server.called);
			server.answer.complete(Maps.of("content", Vectors.empty()));
			await(first);
			assertEquals(1, server.calls.get(), "only the call that was not cancelled reached the server");
		}
	}

	/** A tool call not answered within its limit says that the tool may have run, and is cancelled at the server. */
	@Test
	public void testAToolCallPastItsLimitMayHaveRun() throws Exception {
		Duration limit = Duration.ofMillis(200);
		try (HeldServer server = new HeldServer();
				McpClientSession session = new McpClientSession(server.url, null, null, limit)) {
			UnavailableException failure = assertThrows(UnavailableException.class,
				() -> session.callTool(null, CallToolRequest.builder(HeldServer.TOOL).arguments(Map.of()).build()));
			assertEquals(McpClientSession.NO_ANSWER.formatted(server.origin,
				McpClientSession.TOOL_CALL.formatted(HeldServer.TOOL), McpClientSession.span(limit)), failure.getMessage());
			assertEquals(McpClientSession.NO_RESPONSE_CODE, failure.failureCode());
			assertEquals(Maps.of(Fields.SERVER, server.origin), failure.failureInfo());
			ACell told = await(server.cancelled);
			assertEquals(await(server.called), RT.getIn(told, "requestId"));
			assertEquals(Strings.create(McpClientSession.REASON_LIMIT), RT.getIn(told, "reason"));
		}
	}

	/** A tool call that ends unanswered says whether the server received it: a connection that breaks, or none. */
	@Test
	public void testAnUnansweredToolCallSaysWhetherItWasSent() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		String what = McpClientSession.TOOL_CALL.formatted(HeldServer.TOOL);
		String gone;
		try (HeldServer server = new HeldServer()) {
			gone = server.origin;
			Job job = server.call(engine, ctx);
			await(server.called);
			server.answer.complete(null);
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(McpClientSession.CONNECTION_LOST.formatted(server.origin, what), job.getErrorMessage());
			assertEquals(McpClientSession.NO_RESPONSE_CODE, job.getErrorCode());
			assertEquals(Maps.of(Fields.SERVER, server.origin), job.getData().get(Fields.INFO));
		}

		// A gateway in front of the server gives up on a long call: the server has it
		try (HeldServer server = new HeldServer()) {
			server.gateway = 504;
			Job job = server.call(engine, ctx);
			assertThrows(Exception.class, () -> job.awaitResult(15000));
			assertEquals(McpClientSession.NOT_AN_ANSWER.formatted(server.origin, what), job.getErrorMessage());
			assertEquals(McpClientSession.NO_RESPONSE_CODE, job.getErrorCode());
			assertEquals(Maps.of(Fields.SERVER, server.origin), job.getData().get(Fields.INFO));
		}

		// Nothing listens there now, so no connection is made
		Job job = engine.jobs().invokeOperation("v/ops/mcp/tools-call",
			Maps.of(Fields.SERVER, gone + "/mcp", Fields.TOOL_NAME, HeldServer.TOOL, Fields.ARGUMENTS, Maps.empty()), ctx);
		assertThrows(Exception.class, () -> job.awaitResult(15000));
		assertEquals(McpClientSession.NOT_SENT.formatted(gone, what), job.getErrorMessage());
		assertEquals(McpClientSession.NOT_SENT_CODE, job.getErrorCode());
	}

	/**
	 * A server that no longer holds the session, as after it restarts, refuses
	 * the next call unrun, which can be made again; a call it had accepted
	 * before may have run.
	 */
	@Test
	public void testAServerThatLostTheSessionSaysWhichCallsMayHaveRun() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		String what = McpClientSession.TOOL_CALL.formatted(HeldServer.TOOL);
		try (HeldServer server = new HeldServer()) {
			Job accepted = server.call(engine, ctx);
			await(server.called);
			server.forgetful = true;
			Job refused = server.call(engine, ctx);
			assertThrows(Exception.class, () -> refused.awaitResult(15000));
			assertEquals(McpClientSession.SESSION_LOST.formatted(server.origin, what), refused.getErrorMessage());
			assertNull(refused.getErrorCode());

			assertThrows(Exception.class, () -> accepted.awaitResult(15000));
			assertEquals(McpClientSession.CONNECTION_LOST.formatted(server.origin, what), accepted.getErrorMessage());
			assertEquals(McpClientSession.NO_RESPONSE_CODE, accepted.getErrorCode());
		}
	}

	/** A tool on another server may run for longer than listing or connecting waits. */
	@IntegrationTest
	@Test
	public void testAToolMayRunLongerThanARequestWaits() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addServer("selfslow", TestServer.BASE_URL, null, ctx).awaitResult(15000);
		long delay = McpClientSession.REQUEST_LIMIT.toMillis() + 1000;
		Job call = engine.jobs().invokeOperation("o/mcp/selfslow/test_delay", Maps.of(Fields.DELAY, delay,
			Fields.OPERATION, "v/test/ops/echo", Fields.INPUT, Maps.of("value", "late")), ctx);
		assertEquals(Strings.create("late"), RT.getIn(call.awaitResult(delay + 15000), "value"));
	}

	/**
	 * An agent's call to a tool on another server that outlasts the agent's
	 * {@code toolCallTimeoutMs}: the agent is told the job it runs as and
	 * carries on, and the outcome reaches its session when the tool ends
	 * (AGENT_LOOP.md §3.4.2). Waits out the limit's 1 s minimum.
	 */
	@IntegrationTest
	@Test
	public void testAnAgentIsGivenALongToolCallsOutcomeLater() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addServer("selflate", TestServer.BASE_URL, null, ctx).awaitResult(15000);
		String tool = "o/mcp/selflate/test_hold";
		engine.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "late-mcp",
			Fields.CONFIG, TestEngine.unrestricted(Maps.of(Fields.OPERATION, "v/ops/llmagent/chat",
				"llmOperation", "v/test/ops/llm", AbstractLLMAdapter.K_TOOL_CALL_TIMEOUT_MS, 1000))), ctx).awaitResult(15000);
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("late-mcp");
		Blob sid = Blob.fromHex("1a7e00001a7e00001a7e00001a7e0001");
		agent.sessions().create(sid, ALICE_DID, null);

		String gateName = TestEngine.uniqueName("late-mcp");
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName);
				AgentWatch watch = AgentWatch.open(engine, ALICE_DID, "late-mcp")) {
			ACell stepped = engine.jobs().invokeOperation("v/ops/agent/step", Maps.of(
				Fields.AGENT_ID, "late-mcp", Fields.SESSION_ID, sid.toHexString(),
				"assistant", Maps.of("toolCalls", Vectors.of(Maps.of("id", "c-late", "name", tool,
					"arguments", Maps.of("gate", gateName, "result", "finished-late"))))), ctx).awaitResult(15000);
			String told = String.valueOf(RT.getIn(stepped, Fields.CALLS, 0L, Fields.RESULT));
			java.util.regex.Matcher job = java.util.regex.Pattern.compile("running as job (0x[0-9a-f]+)\\.").matcher(told);
			assertTrue(job.find(), "the agent is told the job the call is still running as: " + told);
			assertEquals(String.format(AbstractLLMAdapter.TOOL_STILL_RUNNING, tool, 1000L, job.group(1)), told);
			assertTrue(gate.awaitEntered(TestSignal.TIMEOUT_MS, TimeUnit.MILLISECONDS), "the tool is still running at the server");

			gate.release();
			watch.awaitState("the outcome in the session", () -> agent.session(sid).getRecord() != null
				&& String.valueOf(agent.session(sid).getRecord()).contains("finished-late"));
		}
		assertEquals(0, agent.getPending().count(), "a delivered outcome leaves the pending index");
	}

	// ========== Tool-level curation (#80 — the tool is the entity) ==========

	private Job addTool(String path, String tool, RequestContext ctx) {
		return engine.jobs().invokeOperation("v/ops/mcp/add-tool",
			Maps.of(Fields.SERVER, TestServer.BASE_URL, Fields.TOOL, tool, Fields.PATH, path), ctx);
	}

	@Test
	public void testAddToolCuratedPath() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		// Curate one tool at a caller-chosen path, with a display-name override
		Job add = engine.jobs().invokeOperation("v/ops/mcp/add-tool",
			Maps.of(Fields.SERVER, TestServer.BASE_URL,
				Fields.TOOL, "test_echo",
				Fields.PATH, "o/research/echo",
				Fields.NAME, "Echo Probe"), ctx);
		ACell result = add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));
		assertEquals("o/research/echo", RT.getIn(result, Fields.PATH).toString());
		assertEquals("test_echo", RT.getIn(result, Fields.TOOL).toString());

		covia.grid.Asset asset = engine.resolveAsset(Strings.create("o/research/echo"), ctx);
		assertNotNull(asset, "curated tool must resolve at its chosen path");
		ACell meta = asset.meta();
		assertEquals("Echo Probe", RT.getIn(meta, Fields.NAME).toString());
		assertTrue(RT.getIn(meta, Fields.DESCRIPTION).toString().contains("Bridged from MCP server at "),
			"provenance names the server URL");
		// No registry entry — the asset is self-contained
		assertEquals("test_echo", RT.getIn(meta, Fields.OPERATION, Fields.REMOTE_TOOL_NAME).toString());

		// And it works: groups are just catalog paths
		Job call = engine.jobs().invokeOperation("o/research/echo",
			Maps.of("value", "curated-hello"), ctx);
		call.awaitResult(15000);
		assertEquals(Status.COMPLETE, call.getStatus(), String.valueOf(call.getErrorMessage()));
	}

	@Test
	public void testAddToolUnknownToolListsAvailable() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job miss = addTool("o/grpx/none", "no_such_tool_zz", ctx);
		assertThrows(Exception.class, () -> miss.awaitResult(15000));
		assertEquals(Status.FAILED, miss.getStatus());
		String err = miss.getErrorMessage();
		assertFalse(err.isBlank());
		// The error points at the full tool listing so a model can self-correct
		// (the shared venue exposes >40 tools, so the names themselves are capped).
		assertTrue(err.contains("tools-list"), err);
	}

	@Test
	public void testAddToolPathValidation() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job bad = addTool("w/nope/echo", "test_echo", ctx);
		assertThrows(Exception.class, () -> bad.awaitResult(15000));
		assertEquals(Status.FAILED, bad.getStatus());
		assertFalse(bad.getErrorMessage().isBlank());
	}

	@Test
	public void testAddToolVenuePathRequiresManage() {
		RequestContext capped = RequestContext.of(ALICE_DID)
			.withCaps(CapabilityChecker.readOnlyScope(ALICE_DID));
		Job denied = addTool("v/ops/mcptest/echo", "test_echo", capped);
		assertThrows(Exception.class, () -> denied.awaitResult(15000));
		assertEquals(Status.FAILED, denied.getStatus());
		assertFalse(denied.getErrorMessage().isBlank());

		Job add = addTool("v/ops/mcptest/echo", "test_echo", engine.venueContext());
		add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));
		try {
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/mcptest/echo"), RequestContext.of(ALICE_DID)),
				"venue-path curated tools are in the shared catalog");
		} finally {
			// Shared TestServer catalog doubles as the venue's own MCP tool
			// list — always remove venue-scope test entries.
			engine.jobs().invokeOperation("v/ops/covia/delete",
				Maps.of(Fields.PATH, Strings.create("w/global/ops/mcptest")),
				engine.venueContext()).awaitResult(15000);
		}
		assertNull(engine.resolveAsset(Strings.create("v/ops/mcptest/echo"), RequestContext.of(ALICE_DID)));
	}

	@Test
	public void testRefreshPathCurated() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addTool("o/grp/echo", "test_echo", ctx).awaitResult(15000);
		// A hand-authored bridged op whose remote tool doesn't exist — the
		// "server dropped it" case for a curated refresh.
		ACell ghostMeta = Maps.of(
			Fields.NAME, Strings.create("Ghost"),
			Fields.DESCRIPTION, Strings.create("vanished tool"),
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, Strings.create("mcp:tools:call"),
				Fields.REMOTE_TOOL_NAME, Strings.create("no_such_tool_zz"),
				Fields.SERVER, Strings.create(TestServer.BASE_URL),
				Fields.INPUT, Maps.of(Fields.TYPE, Strings.create("object"))));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, Strings.create("o/grp/ghost"), Fields.VALUE, ghostMeta), ctx)
			.awaitResult(15000);

		Job refresh = engine.jobs().invokeOperation("v/ops/mcp/refresh",
			Maps.of(Fields.PATH, Strings.create("o/grp")), ctx);
		ACell out = refresh.awaitResult(15000);
		assertEquals(Status.COMPLETE, refresh.getStatus(), String.valueOf(refresh.getErrorMessage()));
		assertEquals(2, RT.ensureLong(RT.getIn(out, Fields.TOTAL)).longValue());
		assertEquals(0, RT.ensureLong(RT.getIn(out, "updated")).longValue(),
			"schemas are unchanged against the same server");
		assertEquals(1, RT.ensureLong(RT.getIn(out, "unchanged")).longValue());

		AVector<ACell> missing = RT.ensureVector(RT.getIn(out, "missing"));
		assertNotNull(missing);
		assertEquals(1, missing.count());
		assertEquals("no_such_tool_zz", RT.getIn(missing.get(0), Fields.TOOL).toString());
		assertNull(RT.getIn(out, "errors"), "the server itself was reachable");

		// Curated semantics: the vanished tool is REPORTED, never deleted
		assertNotNull(engine.resolveAsset(Strings.create("o/grp/ghost"), ctx),
			"curated refresh must not delete hand-picked tools");
		// And the live one still works
		Job call = engine.jobs().invokeOperation("o/grp/echo", Maps.of("value", "post-refresh"), ctx);
		call.awaitResult(15000);
		assertEquals(Status.COMPLETE, call.getStatus(), String.valueOf(call.getErrorMessage()));
	}

	@Test
	public void testAddToolWithDefaults() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		// test_random REQUIRES length — the default fills it, purpose-shaping
		// the generic tool into a no-argument one.
		Job add = engine.jobs().invokeOperation("v/ops/mcp/add-tool",
			Maps.of(Fields.SERVER, TestServer.BASE_URL,
				Fields.TOOL, "test_random",
				Fields.PATH, "o/shaped/random8",
				Fields.DEFAULT, Maps.of("length", "8")), ctx);
		add.awaitResult(15000);
		assertEquals(Status.COMPLETE, add.getStatus(), String.valueOf(add.getErrorMessage()));

		// The stored op carries the defaults; the defaulted key left required
		ACell meta = engine.resolveAsset(Strings.create("o/shaped/random8"), ctx).meta();
		assertEquals("8", RT.getIn(meta, Fields.OPERATION, Fields.DEFAULT, "length").toString());
		assertNull(RT.getIn(meta, Fields.OPERATION, Fields.INPUT, "required"),
			"the only required key was defaulted away");

		// A REQUIRED argument filled by default, through the full MCP round trip
		Job call = engine.jobs().invokeOperation("o/shaped/random8", Maps.empty(), ctx);
		ACell out = call.awaitResult(15000);
		assertEquals(Status.COMPLETE, call.getStatus(), String.valueOf(call.getErrorMessage()));
		assertEquals(16, RT.getIn(out, "bytes").toString().length(), "8 bytes hex-encoded");

		// Caller override wins — purpose-shaping, not policy
		Job call4 = engine.jobs().invokeOperation("o/shaped/random8",
			Maps.of("length", "4"), ctx);
		ACell out4 = call4.awaitResult(15000);
		assertEquals(Status.COMPLETE, call4.getStatus(), String.valueOf(call4.getErrorMessage()));
		assertEquals(8, RT.getIn(out4, "bytes").toString().length(), "4 bytes hex-encoded");

		// Curated refresh preserves defaults and re-subtracts required from
		// the freshly fetched schema — the op must be refresh-stable.
		Job refresh = engine.jobs().invokeOperation("v/ops/mcp/refresh",
			Maps.of(Fields.PATH, Strings.create("o/shaped")), ctx);
		ACell rout = refresh.awaitResult(15000);
		assertEquals(Status.COMPLETE, refresh.getStatus(), String.valueOf(refresh.getErrorMessage()));
		assertEquals(1, RT.ensureLong(RT.getIn(rout, "unchanged")).longValue());
		assertEquals(meta, engine.resolveAsset(Strings.create("o/shaped/random8"), ctx).meta(),
			"refresh against an unchanged server must not perturb a defaults-shaped op");
	}

	@Test
	public void testRefreshRejectsNameAndPathTogether() {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		Job both = engine.jobs().invokeOperation("v/ops/mcp/refresh",
			Maps.of(Fields.NAME, Strings.create("x"), Fields.PATH, Strings.create("o/grp")), ctx);
		assertThrows(Exception.class, () -> both.awaitResult(15000));
		assertFalse(both.getErrorMessage().isBlank());
	}

	// ========== Error comprehensibility (LLM-facing failures) ==========

	@Test
	public void testBridgedToolErrorSurfaces() {
		// A remote tool-level error (isError: true per the MCP spec) must FAIL
		// the bridged job with the remote error text — never complete with an
		// error-shaped payload the agent has to guess about.
		RequestContext ctx = RequestContext.of(ALICE_DID);
		addTool("o/errgrp/fail", "test_error", ctx).awaitResult(15000);

		Job call = engine.jobs().invokeOperation("o/errgrp/fail",
			Maps.of("message", "boom-mcp-xyz"), ctx);
		assertThrows(Exception.class, () -> call.awaitResult(15000));
		assertEquals(Status.FAILED, call.getStatus());
		String err = call.getErrorMessage();
		assertTrue(err.contains("boom-mcp-xyz"), "remote error text must survive: " + err);
		assertTrue(err.contains("test_error"), "the failing tool is named: " + err);
	}

	@Test
	public void testResultExtraction() {
		// structuredContent wins when present
		CallToolResult r1 = new CallToolResult(List.of(TextContent.builder("ignored").build()),
			null, java.util.Map.of("a", 1L), null);
		ACell v1 = MCPAdapter.successValue(r1);
		assertEquals(RT.cvm(1L), RT.getIn(v1, "a"));
		// text-only results are preserved, not dropped
		CallToolResult r2 = new CallToolResult(List.of(TextContent.builder("hello").build()), null, null, null);
		assertEquals("hello", MCPAdapter.successValue(r2).toString());
		// multi-block → vector of strings
		CallToolResult r3 = new CallToolResult(List.of(
			TextContent.builder("a").build(),
			TextContent.builder("b").build()),
			null, null, null);
		assertEquals(2, RT.ensureVector(MCPAdapter.successValue(r3)).count());
		// nothing at all → null
		CallToolResult r4 = new CallToolResult(List.of(), false, null, null);
		assertNull(MCPAdapter.successValue(r4));
	}

	@Test
	public void testErrorTextExtraction() {
		// not an error (isError null or false) → null
		assertNull(MCPAdapter.errorText(new CallToolResult(
			List.of(TextContent.builder("x").build()), null, null, null)));
		assertNull(MCPAdapter.errorText(new CallToolResult(
			List.of(TextContent.builder("x").build()), false, null, null)));
		// structuredContent.message preferred
		assertEquals("nope", MCPAdapter.errorText(new CallToolResult(
			List.of(TextContent.builder("fallback").build()),
			true, java.util.Map.of("message", "nope"), null)));
		// text content fallback
		assertEquals("boom", MCPAdapter.errorText(new CallToolResult(
			List.of(TextContent.builder("boom").build()), true, null, null)));
		// a bare error still says something useful
		assertTrue(MCPAdapter.errorText(new CallToolResult(List.of(), true, null, null))
			.contains("no error detail"));
	}

	private static boolean vectorContains(AVector<ACell> v, String s) {
		for (long i = 0; i < v.count(); i++) {
			if (s.equals(v.get(i).toString())) return true;
		}
		return false;
	}
}
