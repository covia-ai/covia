package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.TestServer;
import covia.venue.TestSignal;

/**
 * End-to-end tests for the A2A server.
 *
 * <p>Drives the Javalin server with real HTTP and parses responses using the
 * official a2a-java-sdk spec POJOs + {@link JsonUtil#OBJECT_MAPPER}. Any drift
 * between our wire format and the spec's expectations surfaces here.</p>
 *
 * <p>Intentionally uses bare HTTP + the SDK's JSON mapper instead of the full
 * {@code Client} + transport stack — smaller test surface for P0. Full Client
 * integration arrives in P1 alongside streaming.</p>
 */
@TestInstance(Lifecycle.PER_CLASS)
public class A2ATest {

	static final String BASE_URL = TestServer.BASE_URL;

	private HttpClient http;

	@BeforeAll
	public void setup() {
		assertNotNull(TestServer.SERVER, "Test server must be running");
		this.http = covia.venue.TestHTTP.CLIENT;
	}

	// ============================================================
	// Agent Card discovery
	// ============================================================

	@Test
	public void agentCard_returns200WithSpecShape() throws Exception {
		HttpResponse<String> resp = get("/.well-known/agent-card.json");
		assertEquals(200, resp.statusCode());
		assertEquals("application/json", resp.headers().firstValue("Content-Type").orElse(null));

		AgentCard card = JsonUtil.OBJECT_MAPPER.fromJson(resp.body(), AgentCard.class);
		assertNotNull(card);
		assertNotNull(card.name());
		assertNotNull(card.description());
		assertNotNull(card.version());
		assertNotNull(card.capabilities());
		assertNotNull(card.supportedInterfaces());
		assertFalse(card.supportedInterfaces().isEmpty(), "Must advertise at least one interface");
		assertEquals("JSONRPC", card.supportedInterfaces().get(0).protocolBinding());
		assertEquals("1.0", card.supportedInterfaces().get(0).protocolVersion());
		assertTrue(card.supportedInterfaces().get(0).url().endsWith("/a2a"));
		assertNotNull(card.defaultInputModes());
		assertNotNull(card.defaultOutputModes());
		assertNotNull(card.skills()); // may be empty
	}

	// ============================================================
	// SendMessage — new task (no taskId)
	// ============================================================

	@Test
	public void sendMessage_newTaskReturnsTaskWithSubmittedOrTerminalState() throws Exception {
		Message msg = userMessage("hello");
		MessageSendParams params = new MessageSendParams(msg, null, null);

		Map<String, Object> envelope = rpcEnvelope("req-1", "SendMessage", params);
		HttpResponse<String> resp = post("/a2a", envelope);

		assertEquals(200, resp.statusCode(), resp.body());
		Map<String, Object> parsed = parseMap(resp.body());
		assertNull(parsed.get("error"), "Unexpected error: " + parsed.get("error"));
		assertEquals("req-1", parsed.get("id"));

		Task task = sentTask(parsed);
		assertNotNull(task);
		assertNotNull(task.id(), "Task.id must be set");
		assertNotNull(task.contextId(), "Task.contextId must be set");
		assertNotNull(task.status());
		assertNotNull(task.status().state());
		// State must be one of the valid lifecycle values — the TestAdapter's
		// `chat` op doesn't immediately complete, so we expect a non-terminal
		// state on first return, but be tolerant of fast adapters.
		TaskState state = task.status().state();
		assertTrue(
			state == TaskState.TASK_STATE_SUBMITTED
			|| state == TaskState.TASK_STATE_WORKING
			|| state == TaskState.TASK_STATE_COMPLETED
			|| state == TaskState.TASK_STATE_FAILED
			|| state == TaskState.TASK_STATE_INPUT_REQUIRED,
			"Unexpected initial state: " + state);
	}

	@Test
	public void sendMessage_newTaskSeedsHistoryWithFirstMessage() throws Exception {
		Message msg = userMessage("history-seed-check");
		MessageSendParams params = new MessageSendParams(msg, null, null);
		Map<String, Object> resp = rpcCall("req-2", "SendMessage", params);

		Task task = sentTask(resp);
		assertNotNull(task);
		List<Message> history = task.history();
		assertNotNull(history);
		assertEquals(1, history.size(), "First message should appear in history");
		assertEquals(Message.Role.ROLE_USER, history.get(0).role());
		assertTrue(history.get(0).parts().get(0) instanceof TextPart);
		assertEquals("history-seed-check",
				((TextPart) history.get(0).parts().get(0)).text());
	}

	/** The wait for a task's answer ends when it finishes or asks for something, and at its limit. */
	@Test
	public void theWaitForAnAnswerEnds() throws Exception {
		for (AString status : List.of(Status.COMPLETE, Status.FAILED, Status.CANCELLED, Status.REJECTED,
				Status.INPUT_REQUIRED, Status.AUTH_REQUIRED)) {
			Job job = startedJob();
			CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> A2A.awaitAnswer(job, TestSignal.TIMEOUT_MS));
			job.setStatus(status);
			waiting.get(TestSignal.TIMEOUT_MS / 2, TimeUnit.MILLISECONDS);
		}

		Job parked = startedJob();
		A2A.awaitAnswer(parked, 1);
		assertEquals(Status.STARTED, parked.getStatus(), "the limit ends the wait, not the task");
	}

	private static Job startedJob() {
		return Job.create(Maps.of(Fields.ID, Blob.createRandom(new java.util.Random(), 16), Fields.STATUS, Status.STARTED));
	}

	// ============================================================
	// GetTask
	// ============================================================

	@Test
	public void getTask_returnsExistingTask() throws Exception {
		Task created = sentTask(rpcCall("req-3", "SendMessage",
				new MessageSendParams(userMessage("ping"), null, null)));
		assertNotNull(created);

		Map<String, Object> resp = rpcCall("req-4", "GetTask",
				new TaskQueryParams(created.id(), null));
		Task fetched = extractTask(resp);
		assertNotNull(fetched);
		assertEquals(created.id(), fetched.id());
		assertEquals(created.contextId(), fetched.contextId());
	}

	/** A2A 1.0 §3.2.4: a caller says how many of the most recent messages it wants back. */
	@Test
	public void historyLengthLimitsTheMessagesReturned() throws Exception {
		Task sent = sentTask(rpcCall("hl-1", "SendMessage",
			new MessageSendParams(userMessage("first"), keep(0), null)));
		assertEquals(List.of(), sent.history());

		Message more = Message.builder(userMessage("second")).taskId(sent.id()).build();
		assertEquals(List.of("second"), texts(sentTask(rpcCall("hl-2", "SendMessage",
			new MessageSendParams(more, keep(1), null)))));

		assertEquals(List.of("first", "second"), texts(history(sent.id(), null)), "the task keeps them all");
		assertEquals(List.of("first", "second"), texts(history(sent.id(), 5)));
		assertEquals(List.of("second"), texts(history(sent.id(), 1)));
		assertEquals(List.of(), texts(history(sent.id(), 0)));
	}

	@Test
	public void aNegativeHistoryLengthIsRefused() throws Exception {
		Map<String, Object> message = cast(JsonUtil.OBJECT_MAPPER.fromJson(
			JsonUtil.OBJECT_MAPPER.toJson(userMessage("hi")), Map.class));
		for (Map<String, Object> resp : List.of(
				rpcCall("hl-3", "GetTask", Map.of("id", "00000000000000000000000000000001", "historyLength", -1)),
				rpcCall("hl-4", "SendMessage", Map.of("message", message, "configuration", Map.of("historyLength", -1))))) {
			Map<String, Object> err = cast(resp.get("error"));
			assertNotNull(err, "Expected error, got: " + resp);
			assertEquals(-32602.0, toDouble(err.get("code")), 0.001);
		}
	}

	private static MessageSendConfiguration keep(int messages) {
		return new MessageSendConfiguration(null, messages, null, true);
	}

	private Task history(String taskId, Integer length) throws Exception {
		return extractTask(rpcCall("hl-get", "GetTask", new TaskQueryParams(taskId, length)));
	}

	private static List<String> texts(Task task) {
		return task.history().stream().map(m -> ((TextPart) m.parts().get(0)).text()).toList();
	}

	@Test
	public void getTask_unknownIdReturnsTaskNotFoundError() throws Exception {
		Map<String, Object> resp = rpcCall("req-5", "GetTask",
				new TaskQueryParams("00000000000000000000000000000001", null));
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err, "Expected error, got: " + resp);
		assertEquals(-32001.0, toDouble(err.get("code")), 0.001);
	}

	@Test
	public void getTask_invalidIdReturnsInvalidParamsError() throws Exception {
		Map<String, Object> resp = rpcCall("req-6", "GetTask",
				new TaskQueryParams("not-a-hex-blob", null));
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err);
		assertEquals(-32602.0, toDouble(err.get("code")), 0.001);
	}

	// ============================================================
	// SendMessage — continuation (taskId set)
	// ============================================================

	/** A continuation's text reaches the multi-turn adapter in the A2A
	 *  {role, parts} shape, so "done" completes the chat task (#507). */
	@Test
	public void sendMessage_continuationDrivesMultiTurnTaskToCompletion() throws Exception {
		Task created = sentTask(rpcCall("req-5", "SendMessage",
				new MessageSendParams(userMessage("hello"), null, null)));
		assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, created.status().state());

		Task echoed = sentTask(rpcCall("req-5a", "SendMessage",
				new MessageSendParams(continuation(created, "more"), null, null)));
		assertEquals(created.id(), echoed.id());
		assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, echoed.status().state());

		Task finished = sentTask(rpcCall("req-5b", "SendMessage",
				new MessageSendParams(continuation(created, "done"), null, null)));
		assertEquals(created.id(), finished.id());
		assertEquals(TaskState.TASK_STATE_COMPLETED, finished.status().state());
	}

	// ============================================================
	// CancelTask
	// ============================================================

	@Test
	public void cancelTask_movesRunningTaskToCanceled() throws Exception {
		Task created = sentTask(rpcCall("req-7", "SendMessage",
				new MessageSendParams(userMessage("to-be-canceled"), null, null)));
		assertNotNull(created);

		Map<String, Object> cancelResp = rpcCall("req-8", "CancelTask",
				new CancelTaskParams(created.id()));
		// Either we got the cancelled Task back, or the task was already done
		// and we got TASK_NOT_CANCELABLE — both are spec-valid.
		Map<String, Object> err = cast(cancelResp.get("error"));
		if (err != null) {
			assertEquals(-32002.0, toDouble(err.get("code")), 0.001,
					"Expected TaskNotCancelable, got: " + err);
			return;
		}
		Task cancelled = extractTask(cancelResp);
		assertEquals(created.id(), cancelled.id());
		assertEquals(TaskState.TASK_STATE_CANCELED, cancelled.status().state());
	}

	// ============================================================
	// Error handling
	// ============================================================

	@Test
	public void unknownMethod_returnsMethodNotFound() throws Exception {
		Map<String, Object> resp = rpcCall("req-9", "BogusMethod", new LinkedHashMap<>());
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err);
		assertEquals(-32601.0, toDouble(err.get("code")), 0.001);
	}

	@Test
	public void pushNotificationMethodsNotYetImplemented() throws Exception {
		Map<String, Object> resp = rpcCall("req-10", "ListTasks", new LinkedHashMap<>());
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err);
		assertEquals(-32004.0, toDouble(err.get("code")), 0.001,
				"Expected UnsupportedOperationError for not-yet-implemented ListTasks");
	}

	@Test
	public void malformedJson_returnsParseError() throws Exception {
		HttpResponse<String> resp = postRaw("/a2a", "not json");
		Map<String, Object> parsed = parseMap(resp.body());
		Map<String, Object> err = cast(parsed.get("error"));
		assertNotNull(err);
		assertEquals(-32700.0, toDouble(err.get("code")), 0.001);
	}

	/** Params the SDK's record refuses — a message without role or parts —
	 *  are the caller's error, not the venue's. */
	@Test
	public void messageMissingRequiredFields_returnsInvalidParams() throws Exception {
		Map<String, Object> resp = rpcCall("req-12", "SendMessage",
				Map.of("message", Map.of("messageId", "msg-incomplete")));
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err, "Expected error, got: " + resp);
		assertEquals(-32602.0, toDouble(err.get("code")), 0.001);
		assertEquals(A2A.INVALID_PARAMS + "SendMessage", err.get("message"));
	}

	@Test
	public void paramsOfWrongShape_returnInvalidParams() throws Exception {
		Map<String, Object> resp = rpcCall("req-13", "GetTask", "not-an-object");
		Map<String, Object> err = cast(resp.get("error"));
		assertNotNull(err, "Expected error, got: " + resp);
		assertEquals(-32602.0, toDouble(err.get("code")), 0.001);
		assertEquals(A2A.INVALID_PARAMS + "GetTask", err.get("message"));
	}

	@Test
	public void missingMethod_returnsInvalidRequest() throws Exception {
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("jsonrpc", "2.0");
		envelope.put("id", "req-11");
		// method intentionally omitted
		HttpResponse<String> resp = post("/a2a", envelope);
		Map<String, Object> parsed = parseMap(resp.body());
		Map<String, Object> err = cast(parsed.get("error"));
		assertNotNull(err);
		assertEquals(-32600.0, toDouble(err.get("code")), 0.001);
	}

	// ============================================================
	// Helpers
	// ============================================================

	private Message userMessage(String text) {
		return Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart(text, null)))
				.messageId("msg-" + UUID.randomUUID())
				.build();
	}

	private Message continuation(Task task, String text) {
		return Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart(text, null)))
				.messageId("msg-" + UUID.randomUUID())
				.taskId(task.id())
				.contextId(task.contextId())
				.build();
	}

	private Map<String, Object> rpcEnvelope(String id, String method, Object params) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("jsonrpc", "2.0");
		e.put("id", id);
		e.put("method", method);
		e.put("params", params);
		return e;
	}

	private Map<String, Object> rpcCall(String id, String method, Object params) throws Exception {
		HttpResponse<String> resp = post("/a2a", rpcEnvelope(id, method, params));
		assertEquals(200, resp.statusCode(), "HTTP status: " + resp.statusCode() + " body: " + resp.body());
		// Results and errors alike (A2A 1.0 §9.1)
		assertEquals("application/json", resp.headers().firstValue("Content-Type").orElse(null));
		return parseMap(resp.body());
	}

	private HttpResponse<String> get(String path) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path))
				.GET().timeout(Duration.ofSeconds(10)).build();
		return http.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, Object body) throws Exception {
		String json = JsonUtil.OBJECT_MAPPER.toJson(body);
		return postRaw(path, json);
	}

	private HttpResponse<String> postRaw(String path, String raw) throws Exception {
		HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(raw))
				.timeout(Duration.ofSeconds(10)).build();
		return http.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private Map<String, Object> parseMap(String body) {
		return JsonUtil.OBJECT_MAPPER.fromJson(body, Map.class);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> cast(Object o) {
		return o instanceof Map ? (Map<String, Object>) o : null;
	}

	/** The task a {@code SendMessage} answers with: its result holds it under {@code task}, and nothing else. */
	@SuppressWarnings("unchecked")
	private static Task sentTask(Map<String, Object> rpcResp) {
		Map<String, Object> result = (Map<String, Object>) rpcResp.get("result");
		if (result == null) return null;
		assertEquals(java.util.Set.of("task"), result.keySet());
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result.get("task")), Task.class);
	}

	/** Extract a Task record from a JSON-RPC "result" field by re-serialising it. */
	private Task extractTask(Map<String, Object> rpcResp) {
		Object result = rpcResp.get("result");
		if (result == null) return null;
		String json = JsonUtil.OBJECT_MAPPER.toJson(result);
		return JsonUtil.OBJECT_MAPPER.fromJson(json, Task.class);
	}

	private double toDouble(Object o) {
		if (o instanceof Number n) return n.doubleValue();
		if (o instanceof String s) return Double.parseDouble(s);
		throw new AssertionError("not numeric: " + o);
	}
}
