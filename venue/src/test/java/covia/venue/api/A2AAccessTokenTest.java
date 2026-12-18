package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.ucan.Capability;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.A2AAdapter;
import covia.adapter.MCPAdapter;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestServer;

/**
 * Scoped access tokens on A2A routes: {@link A2AAdapter} as a
 * {@link covia.adapter.token.TokenAccessPoint}.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class A2AAccessTokenTest {

	private static final String BASE_URL = TestServer.BASE_URL;
	private HttpClient http;
	private Engine engine;

	@BeforeAll
	public void setup() {
		http = covia.venue.TestHTTP.CLIENT;
		engine = TestServer.ENGINE;
	}

	@Test
	public void scopedA2AToken_reachesAllowedAgentOnly_andReadsItsFinishedTask() throws Exception {
		AString ownerDid = Strings.create(engine.getDIDString() + ":u:a2atok-" + UUID.randomUUID());
		RequestContext ownerCtx = RequestContext.of(ownerDid);

		createEchoAgent(ownerCtx, "envoy-a");
		createEchoAgent(ownerCtx, "private-b");

		TokenAdapter tokens = (TokenAdapter) engine.getAdapter(TokenAdapter.NAME);
		AString allowedResource = Strings.create("g/envoy-a");
		ACell caps = Vectors.of(
			Capability.create(allowedResource, Abilities.AGENT_REQUEST),
			Capability.create(allowedResource, Abilities.AGENT_MESSAGE),
			Capability.create(allowedResource, Capability.CRUD_READ));

		// Rejects non-empty access.a2a
		assertThrows(InvalidInputException.class, () -> tokens.create(ownerCtx, Strings.create("bad-a2a"),
			Maps.of(A2AAdapter.ACCESS_POINT, Maps.of("extra", CVMBool.TRUE)), caps, null, tokens.administration()));

		// Token accepted at both MCP and A2A, scoped strictly to g/envoy-a (no job/read on j)
		TokenAdapter.Issued both = tokens.create(ownerCtx, Strings.create("envoy-a-tok"),
			Maps.of(
				A2AAdapter.ACCESS_POINT, Maps.empty(),
				MCPAdapter.ACCESS_POINT, Maps.of(Fields.TOOLS, Vectors.of(Strings.create("v/ops/agent/request")))),
			caps, null, tokens.administration());
		String bearer = both.bearer();

		// Allowed agent card: 200
		HttpResponse<String> cardOk = get(A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), "envoy-a")
			+ A2A.WELL_KNOWN_CARD_PATH, bearer);
		assertEquals(200, cardOk.statusCode(), cardOk.body());

		// Other agent card: 403
		HttpResponse<String> cardDenied = get(A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), "private-b")
			+ A2A.WELL_KNOWN_CARD_PATH, bearer);
		assertEquals(403, cardDenied.statusCode(), cardDenied.body());

		// SendMessage to allowed agent: 200 + task id
		String endpointA = A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), "envoy-a");
		Message msg = Message.builder()
			.role(Message.Role.ROLE_USER)
			.parts(List.of(new TextPart("hello over scoped a2a", null)))
			.messageId(UUID.randomUUID().toString())
			.build();
		HttpResponse<String> sendResp = rpc(endpointA, bearer, "SendMessage", new MessageSendParams(msg, null, null, ""));
		assertEquals(200, sendResp.statusCode(), sendResp.body());
		Task created = parseTaskResult(sendResp.body());
		assertNotNull(created.id());

		// Once the task has finished, GetTask on the allowed agent answers with it, without job/read
		engine.jobs().awaitResult(Blob.fromHex(created.id()), ownerCtx, ownerDid).get(10, TimeUnit.SECONDS);
		HttpResponse<String> getResp = rpc(endpointA, bearer, "GetTask", new TaskQueryParams(created.id(), null, ""));
		assertEquals(200, getResp.statusCode(), getResp.body());
		Task finished = parseTaskResult(getResp.body());
		assertEquals(TaskState.TASK_STATE_COMPLETED, finished.status().state());
		assertFalse(finished.artifacts().isEmpty());
		// Artifact carries TextPart first and DataPart second for standard A2A client interop
		var parts = finished.artifacts().get(0).parts();
		assertEquals(2, parts.size());
		assertTrue(parts.get(0) instanceof TextPart, "expected TextPart first");
		assertTrue(parts.get(1) instanceof DataPart, "expected DataPart second");

		// SendMessage to other agent: 403
		String endpointB = A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), "private-b");
		HttpResponse<String> sendDenied = rpc(endpointB, bearer, "SendMessage", new MessageSendParams(msg, null, null, ""));
		assertEquals(403, sendDenied.statusCode(), sendDenied.body());

		// MCP-only token is rejected on A2A with 401
		TokenAdapter.Issued mcpOnly = tokens.create(ownerCtx, Strings.create("mcp-only-tok"),
			Maps.of(MCPAdapter.ACCESS_POINT, Maps.of(Fields.TOOLS, Vectors.of(Strings.create("v/ops/agent/request")))),
			caps, null, tokens.administration());
		HttpResponse<String> wrongAccess = get(endpointA + A2A.WELL_KNOWN_CARD_PATH, mcpOnly.bearer());
		assertEquals(401, wrongAccess.statusCode(), wrongAccess.body());
	}

	private void createEchoAgent(RequestContext ownerCtx, String id) {
		AMap<AString, ACell> cfg = Maps.of(
			Fields.OPERATION, Strings.create("v/ops/llmagent/chat"),
			Strings.create("llmOperation"), Strings.create("v/test/ops/llm"),
			Strings.create("name"), Strings.create(id),
			Strings.create("acceptTasks"), CVMBool.TRUE);
		engine.jobs().invokeInternal("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, Strings.create(id), Fields.CONFIG, cfg), ownerCtx).join();
	}

	private HttpResponse<String> get(String url, String bearer) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(url))
			.timeout(Duration.ofSeconds(10))
			.header("Authorization", "Bearer " + bearer)
			.GET().build();
		return http.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> rpc(String url, String bearer, String method, Object params) throws Exception {
		String body = JsonUtil.OBJECT_MAPPER.toJson(Map.of(
			"jsonrpc", "2.0",
			"id", UUID.randomUUID().toString(),
			"method", method,
			"params", params));
		HttpRequest req = HttpRequest.newBuilder(URI.create(url))
			.timeout(Duration.ofSeconds(10))
			.header("Authorization", "Bearer " + bearer)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body)).build();
		return http.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private Task parseTaskResult(String body) {
		Map<?, ?> env = JsonUtil.OBJECT_MAPPER.fromJson(body, Map.class);
		Object result = env.get("result");
		assertNotNull(result, "Expected JSON-RPC result, got: " + body);
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result), Task.class);
	}
}
