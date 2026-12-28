package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.grid.Status;

/**
 * Unit tests for A2ACodec — pure function tests, no Javalin, no engine.
 * Every conversion path exercised: TaskState mapping both directions,
 * Task construction, Message round-trips, every Part variant.
 */
public class A2ACodecTest {

	// ======== Fixture helpers ========

	private static Blob jobId() {
		return Blob.parse("000000000000000000000000deadbeef");
	}

	private static AMap<AString, ACell> baseJobData(AString status) {
		return Maps.of(
				Fields.ID, jobId(),
				Fields.STATUS, status,
				Fields.UPDATED, CVMLong.create(1700000000000L),
				Fields.CREATED, CVMLong.create(1700000000000L)
		);
	}

	// ======== TaskState mapping ========

	@Test
	public void taskStateMapping_coversAllCoviaStatuses() {
		assertEquals(TaskState.TASK_STATE_SUBMITTED, A2ACodec.toTaskState(Status.PENDING));
		assertEquals(TaskState.TASK_STATE_WORKING, A2ACodec.toTaskState(Status.STARTED));
		assertEquals(TaskState.TASK_STATE_COMPLETED, A2ACodec.toTaskState(Status.COMPLETE));
		assertEquals(TaskState.TASK_STATE_FAILED, A2ACodec.toTaskState(Status.FAILED));
		assertEquals(TaskState.TASK_STATE_FAILED, A2ACodec.toTaskState(Status.TIMEOUT));
		assertEquals(TaskState.TASK_STATE_CANCELED, A2ACodec.toTaskState(Status.CANCELLED));
		assertEquals(TaskState.TASK_STATE_REJECTED, A2ACodec.toTaskState(Status.REJECTED));
		assertEquals(TaskState.TASK_STATE_INPUT_REQUIRED, A2ACodec.toTaskState(Status.INPUT_REQUIRED));
		assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, A2ACodec.toTaskState(Status.AUTH_REQUIRED));
	}

	@Test
	public void taskStateMapping_pausedCollapsesToWorking() {
		// A2A has no PAUSED state; Covia PAUSED should surface as WORKING so
		// clients don't see a missing/unknown state.
		assertEquals(TaskState.TASK_STATE_WORKING, A2ACodec.toTaskState(Status.PAUSED));
	}

	@Test
	public void taskStateMapping_nullDefaultsToSubmitted() {
		assertEquals(TaskState.TASK_STATE_SUBMITTED, A2ACodec.toTaskState(null));
	}

	@Test
	public void taskStateMapping_unknownStatusIsUnspecified() {
		assertEquals(TaskState.TASK_STATE_UNSPECIFIED,
			A2ACodec.toTaskState(Strings.create("BOGUS")));
	}

	@Test
	public void taskStateMapping_unspecifiedInboundFailsSafe() {
		assertEquals(Status.FAILED,
			A2ACodec.fromTaskState(TaskState.TASK_STATE_UNSPECIFIED));
	}

	// ======== Task construction ========

	@Test
	public void toTask_basicComplete() {
		AMap<AString, ACell> jobData = baseJobData(Status.COMPLETE)
				.assoc(Fields.OUTPUT, Strings.create("hello world"));

		Task task = A2ACodec.toTask(jobData);

		assertEquals(jobId().toHexString(), task.id());
		assertEquals(jobId().toHexString(), task.contextId()); // falls back to jobId
		assertEquals(TaskState.TASK_STATE_COMPLETED, task.status().state());
		assertNotNull(task.status().timestamp());
		assertEquals(1, task.artifacts().size());
		assertTrue(task.artifacts().get(0).parts().get(0) instanceof TextPart);
	}

	@Test
	public void toTask_preservesContextIdWhenSet() {
		AMap<AString, ACell> jobData = baseJobData(Status.STARTED)
				.assoc(A2ACodec.CONTEXT_ID, Strings.create("ctx-abc"));

		Task task = A2ACodec.toTask(jobData);

		assertEquals("ctx-abc", task.contextId());
		assertEquals(TaskState.TASK_STATE_WORKING, task.status().state());
	}

	@Test
	public void toTask_pendingHasNoArtifacts() {
		AMap<AString, ACell> jobData = baseJobData(Status.PENDING);
		Task task = A2ACodec.toTask(jobData);
		assertTrue(task.artifacts().isEmpty());
	}

	@Test
	public void toTask_timestampFromUpdatedField() {
		AMap<AString, ACell> jobData = baseJobData(Status.PENDING);
		TaskStatus status = A2ACodec.toTaskStatus(jobData);
		// 1700000000000 ms = 2023-11-14T22:13:20Z
		assertEquals(1700000000000L, status.timestamp().toInstant().toEpochMilli());
	}

	// ======== Progress ========

	@Test
	public void toTaskStatus_workingCarriesProgressAsItsMessage() {
		AMap<AString, ACell> detail = Maps.of(Strings.create("toolCalls"), CVMLong.create(3));
		AMap<AString, ACell> jobData = baseJobData(Status.STARTED)
				.assoc(Fields.PROGRESS, covia.grid.Job.progressRecord("Running the tests", detail));
		TaskStatus status = A2ACodec.toTaskStatus(jobData);
		assertEquals(TaskState.TASK_STATE_WORKING, status.state());
		Message message = status.message();
		assertNotNull(message, "a working Task says what it is doing");
		assertEquals(Message.Role.ROLE_AGENT, message.role());
		assertEquals(jobId().toHexString(), message.taskId());
		assertEquals("Running the tests", ((TextPart) message.parts().get(0)).text());
		assertTrue(message.parts().get(1) instanceof DataPart, "and carries its detail as data");

		// Inbound, the same message is the same progress.
		assertEquals(jobData.get(Fields.PROGRESS), A2ACodec.progressOf(message));
	}

	@Test
	public void toTaskStatus_aTaskThatDidNotCompleteSaysWhy() {
		for (AString status : new AString[] {Status.FAILED, Status.REJECTED, Status.CANCELLED}) {
			Message message = A2ACodec.toTaskStatus(baseJobData(status).assoc(Fields.ERROR, Strings.create("No such file"))).message();
			assertEquals("No such file", ((TextPart) message.parts().get(0)).text());
			assertEquals(Message.Role.ROLE_AGENT, message.role());
			assertEquals(jobId().toHexString(), message.taskId());
			assertNull(A2ACodec.toTaskStatus(baseJobData(status)).message(), "a record that gives no reason has none to say");
		}
	}

	@Test
	public void toTaskStatus_noMessageWithoutProgressOrOnceFinished() {
		assertNull(A2ACodec.toTaskStatus(baseJobData(Status.STARTED)).message());
		AMap<AString, ACell> finished = baseJobData(Status.COMPLETE)
				.assoc(Fields.PROGRESS, covia.grid.Job.progressRecord("stale", null));
		assertNull(A2ACodec.toTaskStatus(finished).message(), "only a working Task has progress");
		AMap<AString, ACell> bare = baseJobData(Status.STARTED).assoc(Fields.PROGRESS, Strings.create("written plainly"));
		assertEquals("written plainly", ((TextPart) A2ACodec.toTaskStatus(bare).message().parts().get(0)).text(),
			"progress however its producer wrote it");
	}

	@Test
	public void progressOf_dataOnlyMessageHasNoLine() {
		Message dataOnly = Message.builder().role(Message.Role.ROLE_AGENT)
				.parts(List.of(new DataPart(Map.of("percent", 40), null)))
				.messageId("m1").build();
		ACell progress = A2ACodec.progressOf(dataOnly);
		assertNull(covia.grid.Job.progressMessage(progress));
		assertEquals(CVMLong.create(40), RT.getIn(covia.grid.Job.progressData(progress), "percent"));
		assertNull(A2ACodec.progressOf(null));
	}

	// ======== Part handling ========

	@Test
	public void toPart_stringYieldsTextPart() {
		Part<?> p = A2ACodec.toPart(Strings.create("hello"));
		assertTrue(p instanceof TextPart);
		assertEquals("hello", ((TextPart) p).text());
	}

	@Test
	public void toPart_mapYieldsDataPart() {
		AMap<AString, ACell> m = Maps.of(Strings.create("key"), Strings.create("value"));
		Part<?> p = A2ACodec.toPart(m);
		assertTrue(p instanceof DataPart);
		DataPart dp = (DataPart) p;
		Object data = dp.data();
		assertTrue(data instanceof Map);
		assertEquals("value", ((Map<?, ?>) data).get("key"));
	}

	@Test
	public void fromPart_textPartYieldsAString() {
		ACell c = A2ACodec.fromPart(new TextPart("roundtrip", null));
		assertTrue(c instanceof AString);
		assertEquals("roundtrip", c.toString());
	}

	@Test
	public void fromPart_dataPartYieldsMatchingCell() {
		Map<String, Object> data = Map.of("n", 42L, "s", "hi");
		ACell c = A2ACodec.fromPart(new DataPart(data, null));
		assertTrue(c instanceof AMap);
		AMap<?, ?> m = (AMap<?, ?>) c;
		assertEquals(Strings.create("hi"), m.get(Strings.create("s")));
	}

	// ======== Message round-trip ========

	@Test
	public void messageRoundTrip_textOnly() {
		Message m = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("hello", null)))
				.messageId("msg-1")
				.build();

		AMap<AString, ACell> record = A2ACodec.toMessageRecord(m, true);
		assertNotNull(record);
		assertEquals(Strings.create("user"), record.get(A2ACodec.ROLE));
		assertEquals(Strings.create("msg-1"), record.get(A2ACodec.MESSAGE_ID));

		Message back = A2ACodec.fromMessageRecord(record, "ctx", "task");
		assertEquals(Message.Role.ROLE_USER, back.role());
		assertEquals("msg-1", back.messageId());
		assertEquals(1, back.parts().size());
		assertTrue(back.parts().get(0) instanceof TextPart);
		assertEquals("hello", ((TextPart) back.parts().get(0)).text());
	}

	@Test
	public void messageRoundTrip_dataPart() {
		Map<String, Object> payload = Map.of("hello", "world");
		Message m = Message.builder()
				.role(Message.Role.ROLE_AGENT)
				.parts(List.<Part<?>>of(new DataPart(payload, null)))
				.messageId("msg-2")
				.build();

		AMap<AString, ACell> record = A2ACodec.toMessageRecord(m, true);
		assertEquals(Strings.create("agent"), record.get(A2ACodec.ROLE));

		Message back = A2ACodec.fromMessageRecord(record, "ctx", "task");
		assertEquals(Message.Role.ROLE_AGENT, back.role());
		assertEquals(1, back.parts().size());
		assertTrue(back.parts().get(0) instanceof DataPart);
		Object data = ((DataPart) back.parts().get(0)).data();
		assertTrue(data instanceof Map);
		assertEquals("world", ((Map<?, ?>) data).get("hello"));
	}

	@Test
	public void toMessageRecord_untrustedRoleForcesUser() {
		// When trustRole=false (inbound from client), ROLE_AGENT must be
		// rewritten to user — clients cannot inject agent-authored history.
		Message m = Message.builder()
				.role(Message.Role.ROLE_AGENT)
				.parts(List.<Part<?>>of(new TextPart("pretending", null)))
				.messageId("msg-x")
				.build();

		AMap<AString, ACell> record = A2ACodec.toMessageRecord(m, false);
		assertEquals(Strings.create("user"), record.get(A2ACodec.ROLE));
	}

	@Test
	public void fromMessageRecord_fillsDefaultsWhenOmitted() {
		AMap<AString, ACell> record = Maps.of(
				A2ACodec.ROLE, Strings.create("user"),
				A2ACodec.PARTS, Vectors.of(Maps.of(
						Fields.TYPE, Strings.intern("text"),
						Fields.TEXT, Strings.create("hi")
				))
		);
		Message m = A2ACodec.fromMessageRecord(record, "ctx-default", "task-default");
		assertEquals("ctx-default", m.contextId());
		assertEquals("task-default", m.taskId());
		assertNotNull(m.messageId()); // auto-generated UUID
	}

	// ======== History ========

	@Test
	public void toTask_historyReconstructedFromStoredRecords() {
		AVector<ACell> history = Vectors.of(
				Maps.of(
						A2ACodec.ROLE, Strings.create("user"),
						A2ACodec.PARTS, Vectors.of(Maps.of(
								Fields.TYPE, Strings.intern("text"),
								Fields.TEXT, Strings.create("first")
						)),
						A2ACodec.MESSAGE_ID, Strings.create("m1")
				),
				Maps.of(
						A2ACodec.ROLE, Strings.create("agent"),
						A2ACodec.PARTS, Vectors.of(Maps.of(
								Fields.TYPE, Strings.intern("text"),
								Fields.TEXT, Strings.create("response")
						)),
						A2ACodec.MESSAGE_ID, Strings.create("m2")
				)
		);
		AMap<AString, ACell> jobData = baseJobData(Status.STARTED)
				.assoc(Fields.HISTORY, history);

		Task task = A2ACodec.toTask(jobData);
		assertEquals(2, task.history().size());
		assertEquals(Message.Role.ROLE_USER, task.history().get(0).role());
		assertEquals(Message.Role.ROLE_AGENT, task.history().get(1).role());
		assertEquals("m1", task.history().get(0).messageId());
	}

	@Test
	public void toTask_emptyHistoryGivesEmptyList() {
		AMap<AString, ACell> jobData = baseJobData(Status.PENDING);
		Task task = A2ACodec.toTask(jobData);
		assertTrue(task.history().isEmpty());
	}

	// ======== Sanity: status check via RT ========

	@Test
	public void sanity_coviaStatusConstantsAreInternedShortStrings() {
		// Guards against someone changing Status constants to something RT
		// can't compare to AString values read from Job data.
		assertNotNull(RT.ensureString(Status.PENDING));
		assertNotNull(RT.ensureString(Status.COMPLETE));
	}

	// ======== Per-agent endpoint addressing (COG-14 / #182) ========

	@Test
	public void agentEndpoint_roundTripsDidKeyOwner() {
		String owner = "did:key:z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK";
		String agentId = "Alice";
		// base "" so the built URL is exactly the path a route handler sees.
		String path = A2ACodec.agentEndpointUrl("", owner, agentId);
		// The path below /a2a/ is the agent's grid address verbatim.
		assertEquals("/a2a/" + owner + "/g/" + agentId, path);

		A2ACodec.AgentRef ref = A2ACodec.parseAgentEndpoint(path);
		assertNotNull(ref);
		assertEquals(owner, ref.ownerDid());
		assertEquals(agentId, ref.agentId());
		assertEquals(owner + "/g/" + agentId, ref.gridAddress());
	}

	@Test
	public void agentEndpoint_pathBelowRootIsTheGridAddress() {
		A2ACodec.AgentRef ref = new A2ACodec.AgentRef("did:key:z6MkX", "Alice");
		assertEquals("/a2a/" + ref.gridAddress(),
				A2ACodec.agentEndpointUrl("", "did:key:z6MkX", "Alice"));
	}

	@Test
	public void agentEndpoint_roundTripsDidWebOwnerWithPort() {
		// did:web carries its path segments as colons and a port as %3A (which is
		// NOT a slash), so the whole DID is a single path segment, preserved verbatim.
		String owner = "did:web:example.com%3A3000:agents:team";
		String agentId = "planner-1";
		String path = A2ACodec.agentEndpointUrl("", owner, agentId);

		A2ACodec.AgentRef ref = A2ACodec.parseAgentEndpoint(path);
		assertNotNull(ref);
		assertEquals(owner, ref.ownerDid());   // %3A port preserved
		assertEquals(agentId, ref.agentId());
	}

	@Test
	public void agentEndpoint_buildUsesExternalBaseUrl() {
		String url = A2ACodec.agentEndpointUrl("https://venue.example.com", "did:key:z6MkX", "Bob");
		assertEquals("https://venue.example.com/a2a/did:key:z6MkX/g/Bob", url);
	}

	@Test
	public void parseAgentEndpoint_rejectsMalformed() {
		assertNull(A2ACodec.parseAgentEndpoint(null));
		assertNull(A2ACodec.parseAgentEndpoint("/a2a"));                           // venue-level front door
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX"));             // no namespace / agent id
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/g"));           // no agent id
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/g/"));          // empty agent id
		assertNull(A2ACodec.parseAgentEndpoint("/a2a//g/Alice"));                  // empty owner
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/not-a-did/g/Alice"));         // owner not a DID
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/o/myop"));      // only the g namespace
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/g/a/b"));       // agent id must be one segment
		assertNull(A2ACodec.parseAgentEndpoint("/other/did:key:z6MkX/g/Alice"));   // wrong root
	}

	@Test
	public void parseAgentEndpoint_rejectsEncodedSlash() {
		// A %2F must never be smuggled into a segment, whatever the decode layer did.
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/g/some%2Fagent"));
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:key:z6MkX/g/some%2fagent")); // lowercase
		assertNull(A2ACodec.parseAgentEndpoint("/a2a/did:web:h%2Fx/g/Alice"));         // in the DID too
	}

	// ======== Agent Card rendering (COG-14 / #183) ========

	@Test
	public void agentCard_buildsFromNameDescriptionProviderAndEndpoint() {
		AgentProvider provider = new AgentProvider("Covia", "https://covia.ai");
		String endpoint = "https://venue.example.com/a2a/did:key:z6MkX/g/Alice";
		AgentCard card = A2ACodec.agentCard("Alice", "A test agent", "0.3.0", provider, endpoint, false, List.of());

		assertEquals("Alice", card.name());
		assertEquals("A test agent", card.description());
		assertEquals("0.3.0", card.version());
		assertEquals("Covia", card.provider().organization());
		assertNotNull(card.capabilities());
		assertNotNull(card.skills());                       // may be empty, never null
		assertNotNull(card.defaultInputModes());
		assertEquals(1, card.supportedInterfaces().size());
		assertEquals("JSONRPC", card.supportedInterfaces().get(0).protocolBinding());
		// The card's interface carries the endpoint URL the client POSTs to.
		assertEquals(endpoint, card.supportedInterfaces().get(0).url());
	}

	@Test
	public void agentCard_describesSignInAndCarriesNoRemovedFields() {
		AgentProvider provider = new AgentProvider("Covia", "https://covia.ai");
		for (boolean signIn : new boolean[] {true, false}) {
			AMap<AString, ACell> card = RT.ensureMap(JSON.parse(JsonUtil.OBJECT_MAPPER.toJson(
				A2ACodec.agentCard("Alice", "A test agent", "0.3.0", provider, "https://venue.example.com/a2a", signIn, List.of()))));
			assertEquals(Strings.create("Bearer"),
				RT.getIn(card, "securitySchemes", "bearer", "httpAuthSecurityScheme", "scheme"), card.toString());
			assertEquals(signIn ? JSON.parse("[{\"schemes\": {\"bearer\": {\"list\": []}}}]") : null,
				RT.getIn(card, "securityRequirements"));
			for (String removed : new String[] {"url", "preferredTransport", "additionalInterfaces"}) {
				assertNull(RT.getIn(card, removed), removed);
			}
		}
	}

	@Test
	public void replyAnswer_isTheTextOfAMessageOrOfATasksResults() {
		assertReplyText("one\ntwo", "{'parts': [{'text': 'one'}, {'data': {'n': 1}}, {'kind': 'text', 'text': 'two'}]}");
		assertReplyText("result\nmore", "{'id': 't', 'status': {'state': 'TASK_STATE_COMPLETED', 'message': {'parts': [{'text': 'done'}]}},"
			+ " 'artifacts': [{'parts': [{'text': 'result'}]}, {'parts': [{'url': 'https://x.example/f'}, {'text': 'more'}]}]}");
		assertReplyText("done", "{'id': 't', 'status': {'state': 'TASK_STATE_COMPLETED', 'message': {'parts': [{'text': 'done'}]}},"
			+ " 'artifacts': [{'parts': [{'url': 'https://x.example/f'}]}]}");
	}

	@Test
	public void replyAnswer_isTheValueOfASingleDataPart() {
		ACell value = Maps.of("n", CVMLong.create(1));
		assertReplyAnswer(value, "{'parts': [{'data': {'n': 1}}]}");
		assertReplyAnswer(value, "{'id': 't', 'status': {'state': 'TASK_STATE_COMPLETED', 'message': {'parts': [{'text': 'done'}]}},"
			+ " 'artifacts': [{'parts': [{'data': {'n': 1}}]}]}");
	}

	@Test
	public void replyAnswer_isNullWithoutOne() {
		assertReplyAnswer(null, "{'parts': [{'data': {'n': 1}}, {'text': ' '}, {'text': 5}, 7]}");
		assertReplyAnswer(null, "{'parts': [{'url': 'https://x.example/f'}]}");
		assertReplyAnswer(null, "{'parts': 'none'}");
		assertReplyAnswer(null, "{'id': 't', 'status': {'state': 'TASK_STATE_COMPLETED'}}");
		assertNull(A2ACodec.replyAnswer(Strings.create("bare")));
		assertNull(A2ACodec.replyAnswer(null));
	}

	private static void assertReplyText(String expected, String reply) {
		assertReplyAnswer(Strings.create(expected), reply);
	}

	private static void assertReplyAnswer(ACell expected, String reply) {
		assertEquals(expected, A2ACodec.replyAnswer(JSON.parse(reply.replace('\'', '"'))), reply);
	}
}
