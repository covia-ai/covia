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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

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
import convex.core.lang.RT;
import covia.adapter.A2AAdapter;
import covia.adapter.MCPAdapter;
import covia.adapter.TestAdapter;
import covia.adapter.token.TokenAdapter;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.TestEngine;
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
		Task created = sentTask(sendResp.body());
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

	/**
	 * A token's calls on a task by id reach the tasks that token started and
	 * those its caps let it read: without a job ability, one the owner or
	 * another token started on the same agent is as unknown as an id that is no
	 * job. Its own it reads, follows, continues and cancels with no job ability.
	 */
	@Test
	public void aTokenReachesTheTasksItStartedAndThoseItsCapsCover() throws Exception {
		AString ownerDid = Strings.create(engine.getDIDString() + ":u:a2atask-" + UUID.randomUUID());
		RequestContext ownerCtx = RequestContext.of(ownerDid);
		AString agentId = Strings.create("gated-" + UUID.randomUUID());
		String endpoint = A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), agentId.toString());
		AString agentPath = Strings.create("g/" + agentId);
		AVector<ACell> caps = Vectors.of(Capability.create(agentPath, Abilities.AGENT_REQUEST),
			Capability.create(agentPath, Abilities.AGENT_MESSAGE));
		String first = token(ownerCtx, "first", caps);
		String second = token(ownerCtx, "second", caps);
		String jobs = token(ownerCtx, "jobs", caps.conj(Capability.create(Strings.create("j/"), Strings.create("job"))));

		try (TestAdapter.TestGate gate = TestAdapter.createGate(agentId.toString())) {
			engine.jobs().invokeInternal("v/ops/agent/create", Maps.of(
				Fields.AGENT_ID, agentId,
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
					"testGate", agentId,
					"acceptTasks", CVMBool.TRUE)), ownerCtx).join();

			// The first task holds the agent at the gate, so all of them stay unfinished
			String own = send(endpoint, first, null, "the first token's");
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), "the task did not reach the gate");
			Job job = engine.jobs().getJob(Blob.fromHex(own));
			String queued = send(endpoint, first, null, "waiting its turn");
			Job ownersJob = engine.jobs().invokeOperation("v/ops/agent/request", Maps.of(
				Fields.AGENT_ID, agentId, Fields.INPUT, Strings.create("the owner's")), ownerCtx);
			TestEngine.awaitJob(ownersJob, j -> j.getData().containsKey(Fields.ADDRESS), 10_000, () -> "the owner's task was not taken");
			String owners = ownersJob.getID().toHexString();

			assertUnknown(endpoint, second, own);
			assertUnknown(endpoint, second, owners);
			assertUnknown(endpoint, first, owners);
			// A token given the jobs reads them, whoever started them
			assertEquals(own, get(endpoint, jobs, own).id());
			assertEquals(owners, get(endpoint, jobs, owners).id());
			assertUnknown(endpoint, first, Blob.createRandom(new java.util.Random(), 16).toHexString());
			assertFalse(job.isFinished() || ownersJob.isFinished(), "a task another token named was touched");

			// Its own: continued, cancelled before it runs, read and followed to the end
			assertEquals(queued, send(endpoint, first, queued, "and more"));
			assertEquals(TaskState.TASK_STATE_CANCELED, parseTaskResult(
				rpc(endpoint, first, "CancelTask", new CancelTaskParams(queued)).body()).status().state());
			assertEquals(TaskState.TASK_STATE_CANCELED, get(endpoint, first, queued).status().state());
			assertUnknown(endpoint, second, queued);
			assertEquals(own, get(endpoint, first, own).id());
			try (Stream<String> frames = http.send(request(endpoint, first, "SubscribeToTask", new TaskIdParams(own)),
					HttpResponse.BodyHandlers.ofLines()).body()) {
				gate.release();
				String followed = frames.collect(Collectors.joining("\n"));
				assertTrue(followed.contains(TaskState.TASK_STATE_COMPLETED.name()), followed);
			}
			job.awaitResult(10_000);
			ownersJob.awaitResult(10_000);
		}
	}

	/**
	 * A task is its token's while that token stands and may ask the agent: a
	 * new bearer for the token keeps its tasks, a token reusing its name has
	 * none of them, and emptied caps end its access. No record shows the
	 * token's id.
	 */
	@Test
	public void aFinishedTaskStaysItsTokensAndNoOthers() throws Exception {
		AString ownerDid = Strings.create(engine.getDIDString() + ":u:a2atask-" + UUID.randomUUID());
		RequestContext ownerCtx = RequestContext.of(ownerDid);
		createEchoAgent(ownerCtx, "envoy");
		String endpoint = A2ACodec.agentEndpointUrl(BASE_URL, ownerDid.toString(), "envoy");
		AString path = Strings.create("g/envoy");
		AVector<ACell> caps = Vectors.of(Capability.create(path, Abilities.AGENT_REQUEST));
		AString name = Strings.create("caller");
		String bearer = token(ownerCtx, "caller", caps);
		String other = token(ownerCtx, "other", caps);
		AString id = RT.ensureString(engine.tokens().lookup(bearer).get(Fields.ID));

		String task = send(endpoint, bearer, null, "hello");
		engine.jobs().awaitResult(Blob.fromHex(task), ownerCtx, ownerDid).get(10, TimeUnit.SECONDS);
		assertEquals(task, get(endpoint, bearer, task).id());
		assertUnknown(endpoint, other, task);
		AMap<AString, ACell> record = engine.jobs().getJobData(Blob.fromHex(task), ownerCtx, ownerDid);
		assertEquals(name, RT.getIn(record, Fields.ASKED_WITH, Fields.TOKEN));
		assertFalse(record.toString().contains(id.toString()), "a record shows no token's id");

		String rotated = tokens().update(ownerCtx, name, null, null, null, true, tokens().administration()).bearer();
		assertEquals(task, get(endpoint, rotated, task).id(), "a new bearer is the same token");

		tokens().update(ownerCtx, name, null, Vectors.empty(), null, false, tokens().administration());
		assertEquals(403, rpc(endpoint, rotated, "GetTask", new TaskQueryParams(task, null, "")).statusCode());

		engine.jobs().invokeInternal("v/ops/token/delete", Maps.of(Fields.NAME, name), ownerCtx).join();
		assertUnknown(endpoint, token(ownerCtx, "caller", caps), task);
	}

	private TokenAdapter tokens() {
		return (TokenAdapter) engine.getAdapter(TokenAdapter.NAME);
	}

	/** The bearer of a new token accepted at A2A alone. */
	private String token(RequestContext ownerCtx, String name, ACell caps) {
		return tokens().create(ownerCtx, Strings.create(name), Maps.of(A2AAdapter.ACCESS_POINT, Maps.empty()),
			caps, null, tokens().administration()).bearer();
	}

	/** Sends a message, to {@code taskId} or as a new task when null, without waiting for the answer; the task's id. */
	private String send(String endpoint, String bearer, String taskId, String text) throws Exception {
		Message message = Message.builder().role(Message.Role.ROLE_USER).taskId(taskId)
			.parts(List.of(new TextPart(text, null))).messageId(UUID.randomUUID().toString()).build();
		HttpResponse<String> sent = rpc(endpoint, bearer, "SendMessage", new MessageSendParams(message,
			new org.a2aproject.sdk.spec.MessageSendConfiguration(null, null, null, true), null, ""));
		assertEquals(200, sent.statusCode(), sent.body());
		return sentTask(sent.body()).id();
	}

	private Task get(String endpoint, String bearer, String taskId) throws Exception {
		return parseTaskResult(rpc(endpoint, bearer, "GetTask", new TaskQueryParams(taskId, null, "")).body());
	}

	/** Every call on {@code taskId} is refused as one on an id that is no job. */
	private void assertUnknown(String endpoint, String bearer, String taskId) throws Exception {
		Message message = Message.builder().role(Message.Role.ROLE_USER).taskId(taskId)
			.parts(List.of(new TextPart("more", null))).messageId(UUID.randomUUID().toString()).build();
		Map<String, Object> calls = Map.of(
			"GetTask", new TaskQueryParams(taskId, null, ""),
			"CancelTask", new CancelTaskParams(taskId),
			"SubscribeToTask", new TaskIdParams(taskId),
			"SendMessage", new MessageSendParams(message, null, null, ""));
		for (var call : calls.entrySet()) {
			String body;
			// Only the start of the answer: a stream wrongly opened would not end
			try (Stream<String> lines = http.send(request(endpoint, bearer, call.getKey(), call.getValue()),
					HttpResponse.BodyHandlers.ofLines()).body()) {
				body = lines.findFirst().orElse("");
			}
			assertTrue(body.startsWith("{"), call.getKey() + ": " + body);
			Map<?, ?> error = (Map<?, ?>) JsonUtil.OBJECT_MAPPER.fromJson(body, Map.class).get("error");
			assertNotNull(error, call.getKey() + ": " + body);
			assertEquals(A2AErrorCodes.TASK_NOT_FOUND.code(), ((Number) error.get("code")).intValue(), body);
			assertEquals(A2A.AGENT_TASK_NOT_FOUND, error.get("message"), call.getKey());
		}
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
		return http.send(request(url, bearer, method, params), HttpResponse.BodyHandlers.ofString());
	}

	private static HttpRequest request(String url, String bearer, String method, Object params) {
		String body = JsonUtil.OBJECT_MAPPER.toJson(Map.of(
			"jsonrpc", "2.0",
			"id", UUID.randomUUID().toString(),
			"method", method,
			"params", params));
		return HttpRequest.newBuilder(URI.create(url))
			.timeout(Duration.ofSeconds(10))
			.header("Authorization", "Bearer " + bearer)
			.header("Content-Type", "application/json")
			.header("Accept", "application/json, text/event-stream")
			.POST(HttpRequest.BodyPublishers.ofString(body)).build();
	}

	/** The task a {@code SendMessage} answers with, which its result holds under {@code task}. */
	private Task sentTask(String body) {
		Map<?, ?> result = (Map<?, ?>) JsonUtil.OBJECT_MAPPER.fromJson(body, Map.class).get("result");
		assertNotNull(result, "Expected JSON-RPC result, got: " + body);
		assertEquals(java.util.Set.of("task"), result.keySet());
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result.get("task")), Task.class);
	}

	private Task parseTaskResult(String body) {
		Map<?, ?> env = JsonUtil.OBJECT_MAPPER.fromJson(body, Map.class);
		Object result = env.get("result");
		assertNotNull(result, "Expected JSON-RPC result, got: " + body);
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result), Task.class);
	}
}
