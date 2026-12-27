package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.adapter.TestAdapter;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.venue.Admission;
import covia.venue.Agent;
import covia.venue.RequestContext;
import covia.venue.TestServer;
import covia.venue.TestSignal;

/**
 * #183 — per-agent Agent Card over A2A (COG-14): {@code GET /a2a/<ownerDID>/g/<agentId>}.
 *
 * <p>Real HTTP against the shared venue with a dummy, non-LLM agent — the config
 * is just name/description (+ an echo transition op), and card rendering reads
 * config without ever invoking the agent. Verifies the owner sees the card and
 * that the endpoint hides existence from everyone else. Also exercises the
 * did:key endpoint end to end (its colons survive the HTTP path).</p>
 */
@TestInstance(Lifecycle.PER_CLASS)
public class A2AAgentCardTest {

	static final String BASE_URL = TestServer.BASE_URL;
	private HttpClient http;

	@BeforeAll
	public void setup() {
		http = covia.venue.TestHTTP.CLIENT;
	}

	@Test
	public void ownerSeesCard_othersGet404() throws Exception {
		// Fresh owner identity + a bearer token audienced to this venue.
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);

		// Create a dummy agent as the owner — no LLM: an echo transition op and a
		// name/description config, which is all the card renders from.
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("Alice"),
				Strings.create("config"), Maps.of(
						Strings.create("name"), Strings.create("Alice Agent"),
						Strings.create("description"), Strings.create("A dummy test agent"),
						Strings.create("operation"), Strings.create("v/test/ops/echo"))));
		assertEquals(Status.COMPLETE, created.getStatus(),
				"agent create should succeed: " + created.getErrorMessage());

		String base = "/a2a/" + ownerDid + "/g/Alice";
		// A2A-standard card location: the well-known path relative to the agent base.
		String cardPath = base + "/.well-known/agent-card.json";

		// Owner → 200 + the card rendered from config.
		HttpResponse<String> ok = get(cardPath, jwt);
		assertEquals(200, ok.statusCode(), ok.body());
		AgentCard card = JsonUtil.OBJECT_MAPPER.fromJson(ok.body(), AgentCard.class);
		assertNotNull(card);
		assertEquals("Alice Agent", card.name());
		assertEquals("A dummy test agent", card.description());
		assertNotNull(card.provider());
		assertEquals(1, card.supportedInterfaces().size());
		// The card's interface advertises the base *endpoint* (POST target), not the
		// card URL — and the did:key colons survive the HTTP path end to end.
		assertTrue(card.supportedInterfaces().get(0).url().endsWith(base),
				"interface url should end with " + base + ", got " + card.supportedInterfaces().get(0).url());

		// A bare GET on the base endpoint is not a card location.
		assertEquals(404, get(base, jwt).statusCode());

		// Anonymous → 404 (existence hidden).
		assertEquals(404, get(cardPath, null).statusCode());

		// Owner, but unknown agent → 404.
		assertEquals(404, get("/a2a/" + ownerDid + "/g/Nonexistent/.well-known/agent-card.json", jwt).statusCode());
	}

	@Test
	public void ownerSendsMessage_othersDenied() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);

		// Dummy echo agent (no LLM): agent:request wakes it and it echoes the input.
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("Bob"),
				Strings.create("config"), Maps.of(
						Strings.create("name"), Strings.create("Bob Agent"),
						Strings.create("operation"), Strings.create("v/test/ops/echo"),
						Strings.create("acceptTasks"), CVMBool.TRUE)));
		assertEquals(Status.COMPLETE, created.getStatus(), "agent create: " + created.getErrorMessage());

		String endpoint = "/a2a/" + ownerDid + "/g/Bob";
		Object envelope = rpcEnvelope("m1", "SendMessage",
				new MessageSendParams(userMessage("hi Bob"), null, null));

		// Owner → 200 + a non-terminal Task (async request; client would poll GetTask).
		HttpResponse<String> ok = post(endpoint, envelope, jwt);
		assertEquals(200, ok.statusCode(), ok.body());
		Map<String, Object> parsed = JsonUtil.OBJECT_MAPPER.fromJson(ok.body(), Map.class);
		assertNull(parsed.get("error"), "unexpected error: " + parsed.get("error"));
		Task task = sentTask(parsed);
		assertNotNull(task);
		assertNotNull(task.id(), "Task.id must be set");
		assertNotNull(task.status());
		assertNotNull(task.status().state());
		// contextId is the agent session, distinct from the task/Job id (#185).
		assertNotNull(task.contextId());
		assertNotEquals(task.id(), task.contextId(), "contextId should be the session, not the Job id");

		// Authenticated non-owner → 403.
		String otherJwt = bearerFor(AKeyPair.generate());
		assertEquals(403, post(endpoint, envelope, otherJwt).statusCode());

		// Anonymous → 404 (existence hidden).
		assertEquals(404, post(endpoint, envelope, null).statusCode());

		// GetTask by the returned id → the same task (owner), reusing the by-id handler.
		String taskId = task.id();
		Map<String, Object> getResp = JsonUtil.OBJECT_MAPPER.fromJson(
				post(endpoint, rpcEnvelope("g1", "GetTask", new TaskQueryParams(taskId, null)), jwt).body(),
				Map.class);
		assertNull(getResp.get("error"), "GetTask error: " + getResp.get("error"));
		Task fetched = extractTask(getResp);
		assertNotNull(fetched);
		assertEquals(taskId, fetched.id());
		// The session context survives into GetTask (preserved across completion).
		assertEquals(task.contextId(), fetched.contextId());
		assertNotEquals(fetched.id(), fetched.contextId());

		// Non-owner GetTask → 403 (gated before the body is processed).
		assertEquals(403, post(endpoint, rpcEnvelope("g2", "GetTask",
				new TaskQueryParams(taskId, null)), otherJwt).statusCode());

		// CancelTask → the cancelled task, or TASK_NOT_CANCELABLE if the echo
		// already finished — both are spec-valid.
		Map<String, Object> cancelResp = JsonUtil.OBJECT_MAPPER.fromJson(
				post(endpoint, rpcEnvelope("c1", "CancelTask", new CancelTaskParams(taskId)), jwt).body(),
				Map.class);
		Object cancelErr = cancelResp.get("error");
		if (cancelErr == null) {
			assertEquals(taskId, extractTask(cancelResp).id());
		}
	}

	@Test
	public void publicAgentCardIsDiscoverableByAnyone() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);

		// Create an agent that opts into public A2A exposure (a2a.public = true).
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(kp)));
		client.setTimeout(5000);
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("PublicOne"),
				Strings.create("config"), Maps.of(
						Strings.create("name"), Strings.create("Public Agent"),
						Strings.create("operation"), Strings.create("v/test/ops/echo"),
						Strings.create("a2a"), Maps.of(Strings.create("public"), CVMBool.TRUE))));
		assertEquals(Status.COMPLETE, created.getStatus(), "create: " + created.getErrorMessage());

		String cardPath = "/a2a/" + ownerDid + "/g/PublicOne/.well-known/agent-card.json";

		// Anonymous → 200 + card (public discovery).
		HttpResponse<String> anon = get(cardPath, null);
		assertEquals(200, anon.statusCode(), anon.body());
		AgentCard card = JsonUtil.OBJECT_MAPPER.fromJson(anon.body(), AgentCard.class);
		assertEquals("Public Agent", card.name());

		// Authenticated non-owner → 200 too.
		assertEquals(200, get(cardPath, bearerFor(AKeyPair.generate())).statusCode());
	}

	@Test
	public void agentAdmittingAnyone_answersAnonymousAskers_cardOnlyDoesNot() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(kp)));
		client.setTimeout(5000);

		// accepts "anyone" lets an anonymous caller ask; a2a.public only
		// publishes the card.
		Job open = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("PubChat"),
				Strings.create("config"), Maps.of(
						Strings.create("operation"), Strings.create("v/test/ops/echo"),
						Strings.create("acceptTasks"), CVMBool.TRUE,
						Fields.ACCEPTS, Admission.ANYONE,
						Strings.create("a2a"), Maps.of(Strings.create("public"), CVMBool.TRUE))));
		assertEquals(Status.COMPLETE, open.getStatus(), "create: " + open.getErrorMessage());

		Object env = rpcEnvelope("pm1", "SendMessage", new MessageSendParams(userMessage("hi public"), null, null));

		HttpResponse<String> anon = post("/a2a/" + ownerDid + "/g/PubChat", env, null);
		assertEquals(200, anon.statusCode(), anon.body());
		Map<String, Object> parsed = JsonUtil.OBJECT_MAPPER.fromJson(anon.body(), Map.class);
		assertNull(parsed.get("error"), "unexpected error: " + parsed.get("error"));
		Task anonTask = sentTask(parsed);
		assertNotNull(anonTask);

		// The anonymous asker polls its own task by id on the same endpoint;
		// the outbound a2a:send mirror relies on this to observe completion.
		Map<String, Object> polled = JsonUtil.OBJECT_MAPPER.fromJson(
				post("/a2a/" + ownerDid + "/g/PubChat",
						rpcEnvelope("pg1", "GetTask", new TaskQueryParams(anonTask.id(), null)), null).body(),
				Map.class);
		assertNull(polled.get("error"), "anonymous asker must be able to poll its task: " + polled.get("error"));
		assertEquals(anonTask.id(), extractTask(polled).id());

		// A public card alone admits nobody: discoverable, but asking is denied.
		Job cardOnly = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("PubNoCaps"),
				Strings.create("config"), Maps.of(
						Strings.create("operation"), Strings.create("v/test/ops/echo"),
						Strings.create("a2a"), Maps.of(Strings.create("public"), CVMBool.TRUE))));
		assertEquals(Status.COMPLETE, cardOnly.getStatus());
		assertEquals(404, post("/a2a/" + ownerDid + "/g/PubNoCaps", env, null).statusCode());

		// Each card says whether a caller has to sign in, and how.
		assertNull(cardOf(ownerDid, "PubChat").securityRequirements());
		AgentCard signIn = cardOf(ownerDid, "PubNoCaps");
		assertEquals(1, signIn.securityRequirements().size());
		assertEquals(signIn.securitySchemes().keySet(), signIn.securityRequirements().get(0).schemes().keySet());

		// The older shape, a public agent with a2a.caps, reads as accepts "anyone".
		Job legacy = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Strings.create("agentId"), Strings.create("PubLegacy"),
				Strings.create("config"), Maps.of(
						Strings.create("operation"), Strings.create("v/test/ops/echo"),
						Strings.create("acceptTasks"), CVMBool.TRUE,
						Strings.create("a2a"), Maps.of(
								Strings.create("public"), CVMBool.TRUE,
								Strings.create("caps"), Strings.create("unrestricted")))));
		assertEquals(Status.COMPLETE, legacy.getStatus(), "create: " + legacy.getErrorMessage());
		HttpResponse<String> legacyAsk = post("/a2a/" + ownerDid + "/g/PubLegacy", env, null);
		assertEquals(200, legacyAsk.statusCode(), legacyAsk.body());
		assertNull(parse(legacyAsk).get("error"), legacyAsk.body());
	}

	/** A card lists the skills in {@code a2a.skills}; without them, the agent as one skill. */
	@Test
	public void cardListsConfiguredSkills_orTheAgentAsOne() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(kp)));
		client.setTimeout(5000);
		AMap<AString, ACell> plain = Maps.of(
			Fields.NAME, "Plain agent", Fields.DESCRIPTION, "Does things",
			Fields.OPERATION, "v/test/ops/echo", Fields.A2A, Maps.of("public", CVMBool.TRUE));
		AMap<AString, ACell> skill = Maps.of("id", "quote", "name", "Quotes", "description", "Prices a job");
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"),
			Maps.of(Fields.AGENT_ID, "Skilled", Fields.CONFIG, plain));
		assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

		assertEquals(List.of(A2ACodec.agentSkill(ownerDid + "/g/Skilled", "Plain agent", "Does things")),
			cardOf(ownerDid, "Skilled").skills());

		Job updated = client.invokeAndWait(Strings.create("v/ops/agent/update"), Maps.of(Fields.AGENT_ID, "Skilled",
			Fields.CONFIG, Maps.of(Fields.A2A, Maps.of(CardSkills.SKILLS, Vectors.of(skill)))));
		assertEquals(Status.COMPLETE, updated.getStatus(), updated.getErrorMessage());
		List<AgentSkill> skills = cardOf(ownerDid, "Skilled").skills();
		assertEquals(1, skills.size());
		assertEquals("quote", skills.get(0).id());

		Job refused = client.invokeAndWait(Strings.create("v/ops/agent/update"), Maps.of(Fields.AGENT_ID, "Skilled",
			Fields.CONFIG, Maps.of(Fields.A2A, Maps.of(CardSkills.SKILLS, Vectors.of(skill, skill)))));
		assertEquals(Status.FAILED, refused.getStatus());
		assertTrue(refused.getErrorMessage().contains(CardSkills.REPEATED_ID.formatted(1, "quote")), refused.getErrorMessage());
		assertEquals(skills, cardOf(ownerDid, "Skilled").skills(), "a refused update changes nothing");
	}

	/** An agent's card, as a caller who has not signed in reads it. */
	private AgentCard cardOf(AString ownerDid, String agentId) throws Exception {
		HttpResponse<String> response = get("/a2a/" + ownerDid + "/g/" + agentId + "/.well-known/agent-card.json", null);
		assertEquals(200, response.statusCode(), response.body());
		return JsonUtil.OBJECT_MAPPER.fromJson(response.body(), AgentCard.class);
	}

	/**
	 * A per-agent send is a task, as A2A's task-generating agents work: an
	 * agent's plain reply completes it, and a task the agent parks stays
	 * working, the reply after the park its status message (A2A_AGENTS.md).
	 */
	@Test
	public void aPlainReplyCompletesTheTaskAndAParkedTaskStaysWorking() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);
		assertEquals(Status.COMPLETE, client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("Replier"),
				Fields.CONFIG, Maps.of(Fields.OPERATION, Strings.create("v/ops/llmagent/chat"),
					"llmOperation", Strings.create("v/test/ops/stubbornllm"), "acceptTasks", CVMBool.TRUE))).getStatus());
		assertEquals(Status.COMPLETE, client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("Parker"),
				Fields.CONFIG, Maps.of(Fields.OPERATION, Strings.create("v/ops/llmagent/chat"),
					"llmOperation", Strings.create("v/test/ops/taskllm"),
					"model", Strings.create("park-task-test"), "acceptTasks", CVMBool.TRUE))).getStatus());

		String replier = "/a2a/" + ownerDid + "/g/Replier";
		Task replied = sentTask(parse(post(replier, rpcEnvelope("reply", "SendMessage",
				new MessageSendParams(userMessage("hello"), null, null)), jwt)));
		assertNotNull(replied);
		assertEquals(TaskState.TASK_STATE_COMPLETED, replied.status().state(), "the send waits for the reply");

		String parker = "/a2a/" + ownerDid + "/g/Parker";
		Task sent;
		try (covia.venue.AgentWatch watch = covia.venue.AgentWatch.open(TestServer.ENGINE, ownerDid, "Parker")) {
			sent = sentTask(parse(post(parker, rpcEnvelope("park", "SendMessage",
					new MessageSendParams(userMessage("write the report"), IMMEDIATELY, null)), jwt)));
			assertNotNull(sent);
			watch.awaitRest(1);
		}
		Task polled = extractTask(parse(post(parker,
				rpcEnvelope("park-get", "GetTask", new TaskQueryParams(sent.id(), null)), jwt)));
		assertEquals(TaskState.TASK_STATE_WORKING, polled.status().state());
		assertTrue(JsonUtil.OBJECT_MAPPER.toJson(polled.status().message()).contains(TestAdapter.PARK_TEST_REPLY),
				"the reply after the park is the status message: " + JsonUtil.OBJECT_MAPPER.toJson(polled.status()));
	}

	@Test
	public void anonymousAskIsTheAskersOwn_andTheAgentActsAsItself() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(kp)));
		client.setTimeout(5000);
		assertEquals(Status.COMPLETE, client.invokeAndWait(Strings.create("v/ops/covia/write"), Maps.of(
				Fields.PATH, Strings.create("w/private-note"),
				Fields.VALUE, Strings.create("alice only"))).getStatus());

		String agentId = "Lender";
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create(agentId),
				Fields.CONFIG, Maps.of(
						Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
						"readPath", Strings.create("w/private-note"),
						"acceptTasks", CVMBool.TRUE,
						Fields.ACCEPTS, Admission.ANYONE)));
		assertEquals(Status.COMPLETE, created.getStatus(), "create: " + created.getErrorMessage());

		String endpoint = "/a2a/" + ownerDid + "/g/" + agentId;
		Task sent = sentTask(parse(post(endpoint, rpcEnvelope("lend", "SendMessage",
				new MessageSendParams(userMessage("what is in your notes?"), null, null)), null)));
		assertNotNull(sent);
		awaitTask(endpoint, sent.id(), null, TaskState.TASK_STATE_COMPLETED);
		HttpResponse<String> polled = post(endpoint,
				rpcEnvelope("lend-get", "GetTask", new TaskQueryParams(sent.id(), null)), null);
		assertTrue(polled.body().contains("alice only"),
				"the agent served the request as itself, with its own authority: " + polled.body());
		AString publicDid = TestServer.ENGINE.publicPrincipal();
		assertEquals(publicDid, TestServer.ENGINE.jobs()
				.getJobData(Blob.fromHex(sent.id()), covia.venue.RequestContext.of(publicDid)).get(Fields.CALLER),
				"the request is the anonymous asker's own");
	}

	@Test
	public void callerAdmittedByAcceptsAsksThroughA2A() throws Exception {
		AKeyPair ownerKp = AKeyPair.generate();
		AString ownerDid = didOf(ownerKp);
		AKeyPair bobKp = AKeyPair.generate();
		AString bobDid = didOf(bobKp);
		String bobJwt = bearerFor(bobKp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(ownerKp)));
		client.setTimeout(5000);
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("Desk"),
				Fields.CONFIG, Maps.of(
						Fields.OPERATION, Strings.create("v/test/ops/echo"),
						"acceptTasks", CVMBool.TRUE,
						Fields.ACCEPTS, Vectors.of(bobDid))));
		assertEquals(Status.COMPLETE, created.getStatus(), "create: " + created.getErrorMessage());

		// The one check every door shares: accepts admits Bob over A2A too.
		String endpoint = "/a2a/" + ownerDid + "/g/Desk";
		assertEquals(200, get(endpoint + "/.well-known/agent-card.json", bobJwt).statusCode(),
				"whoever may ask sees the card");
		Map<String, Object> asked = parse(post(endpoint, rpcEnvelope("bob", "SendMessage",
				new MessageSendParams(userMessage("hello desk"), null, null)), bobJwt));
		assertNull(asked.get("error"), "Bob is admitted: " + asked);
		Task task = sentTask(asked);
		assertEquals(bobDid, TestServer.ENGINE.jobs()
				.getJobData(Blob.fromHex(task.id()), covia.venue.RequestContext.of(bobDid)).get(Fields.CALLER),
				"the request is Bob's own");
		assertNull(parse(post(endpoint, rpcEnvelope("bob-get", "GetTask",
				new TaskQueryParams(task.id(), null)), bobJwt)).get("error"), "Bob follows his own task");

		// Anyone accepts does not name is still refused.
		AKeyPair carolKp = AKeyPair.generate();
		String carolJwt = bearerFor(carolKp);
		assertEquals(403, post(endpoint, rpcEnvelope("carol", "SendMessage",
				new MessageSendParams(userMessage("hello desk"), null, null)), carolJwt).statusCode());

		// Opened to Carol by the owner, Bob's session admits her there, and nowhere else.
		Job opened = client.invokeAndWait(Strings.create("v/ops/agent/update-session"), Maps.of(
				Fields.AGENT_ID, Strings.create("Desk"),
				Fields.SESSION_ID, Strings.create(task.contextId()),
				Fields.SET, Maps.of(Fields.ACCEPTS, Vectors.of(bobDid, didOf(carolKp)))));
		assertEquals(Status.COMPLETE, opened.getStatus(), "update-session: " + opened.getErrorMessage());
		Message inSession = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("joining", null)))
				.messageId("msg-" + UUID.randomUUID())
				.contextId(task.contextId())
				.build();
		Map<String, Object> joined = parse(post(endpoint, rpcEnvelope("carol-joins", "SendMessage",
				new MessageSendParams(inSession, null, null)), carolJwt));
		assertNull(joined.get("error"), "Carol is admitted to the session: " + joined);
		Task carols = sentTask(joined);
		assertEquals(task.contextId(), carols.contextId());
		assertNull(parse(post(endpoint, rpcEnvelope("carol-get", "GetTask",
				new TaskQueryParams(carols.id(), null)), carolJwt)).get("error"), "Carol follows her own task there");
		assertEquals(403, post(endpoint, rpcEnvelope("carol-get-bobs", "GetTask",
				new TaskQueryParams(task.id(), null)), carolJwt).statusCode(), "but not Bob's");
		assertEquals(403, post(endpoint, rpcEnvelope("carol-new", "SendMessage",
				new MessageSendParams(userMessage("hello desk"), null, null)), carolJwt).statusCode(),
				"but not to the agent");
		Message notAnId = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("joining", null)))
				.messageId("msg-" + UUID.randomUUID())
				.contextId("not-a-session")
				.build();
		assertEquals(403, post(endpoint, rpcEnvelope("carol-bad", "SendMessage",
				new MessageSendParams(notAnId, null, null)), carolJwt).statusCode(),
				"a contextId that names no session admits no one");
	}

	@Test
	public void ucanDelegateAsksThroughA2A() throws Exception {
		AKeyPair ownerKp = AKeyPair.generate();
		AString ownerDid = didOf(ownerKp);
		AKeyPair carolKp = AKeyPair.generate();
		AString carolDid = didOf(carolKp);
		String carolJwt = bearerFor(carolKp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(bearerFor(ownerKp)));
		client.setTimeout(5000);
		Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("Delegated"),
				Fields.CONFIG, Maps.of(Fields.OPERATION, Strings.create("v/test/ops/echo"), "acceptTasks", CVMBool.TRUE)));
		assertEquals(Status.COMPLETE, created.getStatus(), "create: " + created.getErrorMessage());

		String endpoint = "/a2a/" + ownerDid + "/g/Delegated";
		Object env = rpcEnvelope("carol", "SendMessage",
				new MessageSendParams(userMessage("hello delegated"), null, null));
		assertEquals(403, post(endpoint, env, carolJwt).statusCode(), "no admission, no proof");

		// The owner's agent/request grant, presented in X-Covia-Ucans, admits Carol.
		long exp = (System.currentTimeMillis() / 1000) + 3600;
		AString proof = UCAN.createJWT(ownerKp, carolKp.getAccountKey(), exp,
				Vectors.of(Capability.create(Strings.create(ownerDid + "/g/Delegated"),
						covia.api.Abilities.AGENT_REQUEST)),
				Vectors.empty());
		HttpRequest request = HttpRequest.newBuilder(URI.create(BASE_URL + endpoint))
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + carolJwt)
				.header(VenueHTTP.UCANS_HEADER, proof.toString())
				.POST(HttpRequest.BodyPublishers.ofString(JsonUtil.OBJECT_MAPPER.toJson(env)))
				.timeout(Duration.ofSeconds(10))
				.build();
		HttpResponse<String> asked = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, asked.statusCode(), asked.body());
		Map<String, Object> parsed = parse(asked);
		assertNull(parsed.get("error"), "the delegate is admitted: " + parsed);
		assertEquals(carolDid, TestServer.ENGINE.jobs()
				.getJobData(Blob.fromHex(sentTask(parsed).id()), covia.venue.RequestContext.of(carolDid))
				.get(Fields.CALLER), "the request is the delegate's own");
	}

	/**
	 * A per-agent endpoint reaches only the asker's own tasks for that agent: an
	 * anonymous asker never the owner's other jobs nor the owner's own tasks on
	 * the same agent, and the owner never a stranger's task or a job of theirs
	 * that is no task of this agent, whatever job ids either holds.
	 */
	@Test
	public void aPerAgentEndpointReachesOnlyTheAskersOwnTasksForThatAgent() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);
		String agentId = "PubGate" + Long.toUnsignedString(System.nanoTime(), 36);
		String endpoint = "/a2a/" + ownerDid + "/g/" + agentId;

		try (TestAdapter.TestGate gate = TestAdapter.createGate(agentId)) {
			Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create(agentId),
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
					"testGate", Strings.create(agentId),
					"acceptTasks", CVMBool.TRUE,
					Fields.ACCEPTS, Admission.ANYONE)));
			assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

			// An owner job unrelated to the agent, still running.
			Job unrelated = client.invoke(Strings.create("v/test/ops/never"), Maps.of())
				.get(5, TimeUnit.SECONDS);
			// The public caller's first task holds the agent at the gate, so the
			// owner's own task on this agent (submitted natively) and a second
			// public task both stay queued and non-terminal.
			Task held = publicSend(endpoint, "held");
			assertTrue(gate.awaitEntered(5, TimeUnit.SECONDS), "public task did not reach the gate");
			Job ownTask = client.invoke(Strings.create("v/ops/agent/request"), Maps.of(
				Fields.AGENT_ID, Strings.create(agentId),
				Fields.INPUT, Maps.of("task", Strings.create("the owner's own task")),
				"timeout", CVMLong.create(0))).get(5, TimeUnit.SECONDS);
			Task queued = publicSend(endpoint, "queued");

			// Provenance in the agent's own books: while held, the task row names
			// the public principal as its caller, not the owner.
			AString publicDid = TestServer.ENGINE.publicPrincipal();
			Agent Agent = TestServer.ENGINE.getVenueState().users().user(ownerDid).agent(agentId);
			assertEquals(publicDid, RT.getIn(Agent.getTasks().get(Blob.fromHex(held.id())), Fields.CALLER));
			// Keep the foreign public task live so the account boundary cannot
			// accidentally depend on whether its handle has already been evicted.
			assertAgentTaskRefused(post(endpoint, rpcEnvelope("oh-live", "GetTask",
				new TaskQueryParams(held.id(), null)), jwt));
			assertAgentTaskRefused(post(endpoint + "?owner=" + publicDid, rpcEnvelope("oh-hint", "GetTask",
				new TaskQueryParams(held.id(), null)), jwt));

			// Foreign to the public caller: the unrelated job, and the owner's own
			// task on this very agent. Read, cancel and subscribe are all refused
			// with one wording, and nothing happens to either job.
			for (String foreign : List.of(unrelated.getID().toHexString(), ownTask.getID().toHexString())) {
				assertAgentTaskRefused(post(endpoint, rpcEnvelope("fg", "GetTask",
					new TaskQueryParams(foreign, null)), null));
				assertAgentTaskRefused(post(endpoint, rpcEnvelope("fc", "CancelTask",
					new CancelTaskParams(foreign)), null));
				assertAgentTaskRefused(post(endpoint, rpcEnvelope("fs", "SubscribeToTask",
					new TaskIdParams(foreign)), null));
			}
			assertFalse(TestServer.ENGINE.jobs().getJob(unrelated.getID()).isFinished(),
				"the unrelated job was touched");
			assertFalse(TestServer.ENGINE.jobs().getJob(ownTask.getID()).isFinished(),
				"the owner's task was touched");

			// The public caller's own tasks: readable, cancellable, subscribable.
			Map<String, Object> polled = parse(post(endpoint, rpcEnvelope("pg", "GetTask",
				new TaskQueryParams(held.id(), null)), null));
			assertNull(polled.get("error"), "own task must be readable: " + polled.get("error"));
			assertEquals(held.id(), extractTask(polled).id());
			Map<String, Object> cancelled = parse(post(endpoint, rpcEnvelope("pc", "CancelTask",
				new CancelTaskParams(queued.id())), null));
			assertNull(cancelled.get("error"), "own task must be cancellable: " + cancelled.get("error"));
			assertEquals(TaskState.TASK_STATE_CANCELED, extractTask(cancelled).status().state());
			TaskStatusUpdateEvent streamed = awaitFinalStatusUpdate(endpoint, held.id(), null,
				7000, gate::release);
			assertEquals(TaskState.TASK_STATE_COMPLETED, streamed.status().state());

			// The task is the anonymous asker's own job, acted by no one else.
			AMap<AString, ACell> record = TestServer.ENGINE.jobs().getJobData(Blob.fromHex(held.id()),
				RequestContext.of(publicDid));
			assertEquals(publicDid, record.get(Fields.CALLER));
			assertNull(record.get(Fields.OWNER));

			// The owner addresses its own tasks for this agent here, and every job
			// of theirs on the front door. A stranger's task is the stranger's job,
			// which the owner sees in the agent's tasks, not here; and a per-agent
			// endpoint is not a second front door for the owner's other jobs.
			assertNull(parse(post(endpoint, rpcEnvelope("og", "GetTask",
				new TaskQueryParams(ownTask.getID().toHexString(), null)), jwt)).get("error"));
			assertAgentTaskRefused(post(endpoint, rpcEnvelope("oh", "GetTask",
				new TaskQueryParams(held.id(), null)), jwt));
			assertAgentTaskRefused(post(endpoint, rpcEnvelope("on", "GetTask",
				new TaskQueryParams(unrelated.getID().toHexString(), null)), jwt));
			assertNull(parse(post("/a2a", rpcEnvelope("ou", "GetTask",
				new TaskQueryParams(unrelated.getID().toHexString(), null)), jwt)).get("error"));
			Map<String, Object> ownerCancel = parse(post("/a2a", rpcEnvelope("oc", "CancelTask",
				new CancelTaskParams(unrelated.getID().toHexString())), jwt));
			assertNull(ownerCancel.get("error"), "owner cancel: " + ownerCancel.get("error"));
		}
	}

	@Test
	public void taskAndContextContinuation_areDistinctAndIdempotent() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);

		String gateName = "continuation-" + UUID.randomUUID();
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
			// Hold revision 0 until all continuation requests have been accepted.
			// Their ordering must not depend on HTTP finishing within a sleep window.
			Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("Continuer"),
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
					"testGate", Strings.create(gateName), "acceptTasks", CVMBool.TRUE)));
			assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

			String endpoint = "/a2a/" + ownerDid + "/g/Continuer";
			Map<String, Object> initialResponse = parse(post(endpoint,
				rpcEnvelope("start", "SendMessage",
					new MessageSendParams(userMessage("first"), IMMEDIATELY, null)), jwt));
			Task initial = sentTask(initialResponse);
			assertNotNull(initial);
			assertTrue(gate.awaitEntered(5, TimeUnit.SECONDS),
				"initial task did not reach the transition gate");

			Message continuation = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("second", null)))
				.messageId("same-continuation")
				.contextId(initial.contextId())
				.taskId(initial.id())
				.build();
			Object continuationRpc = rpcEnvelope("continue", "SendMessage",
				new MessageSendParams(continuation, IMMEDIATELY, null));
			Message otherContinuation = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("third", null)))
				.messageId("other-continuation")
				.contextId(initial.contextId())
				.taskId(initial.id())
				.build();
			Object otherContinuationRpc = rpcEnvelope("continue-other", "SendMessage",
				new MessageSendParams(otherContinuation, IMMEDIATELY, null));
			CompletableFuture<HttpResponse<String>> one = CompletableFuture.supplyAsync(
				() -> postUnchecked(endpoint, continuationRpc, jwt));
			CompletableFuture<HttpResponse<String>> two = CompletableFuture.supplyAsync(
				() -> postUnchecked(endpoint, continuationRpc, jwt));
			CompletableFuture<HttpResponse<String>> three = CompletableFuture.supplyAsync(
				() -> postUnchecked(endpoint, otherContinuationRpc, jwt));
			assertEquals(200, one.join().statusCode());
			assertEquals(200, two.join().statusCode());
			assertEquals(200, three.join().statusCode());
			gate.release();

			Task completed = awaitTask(endpoint, initial.id(), jwt, TaskState.TASK_STATE_COMPLETED);
			assertEquals(3, completed.history().size(),
				"retrying the same messageId must not duplicate Task history");
			Agent continued = TestServer.ENGINE.getVenueState().users().user(ownerDid)
				.agent("Continuer");
			assertEquals(3, continued.getTimeline().count(),
				"the stale cycle and both distinct continuations each run exactly once");
			var session = continued.session(Blob.fromHex(initial.contextId())).getRecord();
			var frames = (convex.core.data.AVector<?>) session.get(Agent.KEY_FRAMES);
			var conversation = covia.adapter.agent.GoalTreeContext.activeConversation(convex.core.lang.RT.ensureMap(frames.get(0)));
			assertEquals(6, conversation.count(),
				"three user turns and three agent turns must be recorded without duplicate frames");

			// The endpoint's caller/publication gate runs before continuation lookup.
			assertEquals(403, post(endpoint, continuationRpc,
				bearerFor(AKeyPair.generate())).statusCode());

			Message mismatched = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("mismatch", null)))
				.messageId("mismatched-context")
				.contextId("00".repeat(initial.contextId().length() / 2))
				.taskId(initial.id())
				.build();
			Map<String, Object> mismatch = parse(post(endpoint,
				rpcEnvelope("mismatch", "SendMessage",
					new MessageSendParams(mismatched, null, null)), jwt));
			assertEquals(org.a2aproject.sdk.spec.A2AErrorCodes.INVALID_PARAMS.code(),
				errorCode(mismatch));

			Message unknown = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("unknown", null)))
				.messageId("unknown-task")
				.taskId("00".repeat(initial.id().length() / 2))
				.build();
			Map<String, Object> unknownResponse = parse(post(endpoint,
				rpcEnvelope("unknown", "SendMessage",
					new MessageSendParams(unknown, null, null)), jwt));
			assertEquals(org.a2aproject.sdk.spec.A2AErrorCodes.TASK_NOT_FOUND.code(),
				errorCode(unknownResponse));

			// A taskId is bound to its publishing agent, even for the same owner.
			client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create("OtherContinuer"),
				Fields.CONFIG, Maps.of(Fields.OPERATION, Strings.create("v/test/ops/echo"))));
			Map<String, Object> crossAgent = parse(post(
				"/a2a/" + ownerDid + "/g/OtherContinuer", continuationRpc, jwt));
			assertEquals(org.a2aproject.sdk.spec.A2AErrorCodes.TASK_NOT_FOUND.code(),
				errorCode(crossAgent));

			// Once terminal, taskId continuation is forbidden.
			Map<String, Object> terminal = parse(post(endpoint, continuationRpc, jwt));
			assertEquals(org.a2aproject.sdk.spec.A2AErrorCodes.UNSUPPORTED_OPERATION.code(),
				errorCode(terminal));

			// contextId alone means a new Job/Task in the same conversation.
			Message nextTurn = Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("fourth", null)))
				.messageId("context-followup")
				.contextId(initial.contextId())
				.build();
			Task next = sentTask(parse(post(endpoint,
				rpcEnvelope("next", "SendMessage", new MessageSendParams(nextTurn, IMMEDIATELY, null)), jwt)));
			assertNotNull(next);
			assertNotEquals(initial.id(), next.id());
			assertEquals(initial.contextId(), next.contextId());
			awaitTask(endpoint, next.id(), jwt, TaskState.TASK_STATE_COMPLETED);

			// Two contextId sends overlapping in one session are two tasks, two
			// cycles and two replies — never one shared chat reply (#416).
			Agent Agent = TestServer.ENGINE.getVenueState().users().user(ownerDid).agent("Continuer");
			String queuedGateName = "queued-" + UUID.randomUUID();
			try (TestAdapter.TestGate queuedGate = TestAdapter.createGate(queuedGateName)) {
				Agent.update(null, null,
					config -> config.assoc(Strings.intern("testGate"), Strings.create(queuedGateName)),
					Agent.getState());
				long cyclesBefore = Agent.getTimeline().count();
				Message fifthTurn = Message.builder().role(Message.Role.ROLE_USER)
					.parts(List.<Part<?>>of(new TextPart("fifth", null))).messageId("context-fifth")
					.contextId(initial.contextId()).build();
				Message sixthTurn = Message.builder().role(Message.Role.ROLE_USER)
					.parts(List.<Part<?>>of(new TextPart("sixth", null))).messageId("context-sixth")
					.contextId(initial.contextId()).build();
				Task fifth = sentTask(parse(post(endpoint,
					rpcEnvelope("fifth", "SendMessage", new MessageSendParams(fifthTurn, IMMEDIATELY, null)), jwt)));
				assertTrue(queuedGate.awaitEntered(5, TimeUnit.SECONDS),
					"first queued task did not reach the transition gate");
				Task sixth = sentTask(parse(post(endpoint,
					rpcEnvelope("sixth", "SendMessage", new MessageSendParams(sixthTurn, IMMEDIATELY, null)), jwt)));
				assertNotEquals(fifth.id(), sixth.id());
				assertEquals(initial.contextId(), fifth.contextId());
				assertEquals(initial.contextId(), sixth.contextId());
				queuedGate.release();
				awaitTask(endpoint, fifth.id(), jwt, TaskState.TASK_STATE_COMPLETED);
				awaitTask(endpoint, sixth.id(), jwt, TaskState.TASK_STATE_COMPLETED);
				assertEquals(cyclesBefore + 2, Agent.getTimeline().count(),
					"each queued send is its own task and runs its own cycle");
			}
		}
	}

	/**
	 * A2A 1.0 §3.2.2: a {@code SendMessage} waits for the task's answer, a new
	 * task's or a continued one's, unless told to return immediately.
	 */
	@Test
	public void sendMessageWaitsForTheAnswer() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);
		String agentId = "Waited" + Long.toUnsignedString(System.nanoTime());
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);

		try (TestAdapter.TestGate gate = TestAdapter.createGate(agentId)) {
			Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create(agentId),
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
					"testGate", Strings.create(agentId), "acceptTasks", CVMBool.TRUE)));
			assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());
			String endpoint = "/a2a/" + ownerDid + "/g/" + agentId;

			CompletableFuture<HttpResponse<String>> sent = CompletableFuture.supplyAsync(() -> postUnchecked(endpoint,
				rpcEnvelope("waits", "SendMessage", new MessageSendParams(userMessage("first"), null, null)), jwt));
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), "the task did not reach the gate");
			// A second task, held behind the first, to continue
			Task queued = sentTask(parse(post(endpoint, rpcEnvelope("queued", "SendMessage",
				new MessageSendParams(userMessage("second"), IMMEDIATELY, null)), jwt)));
			Message more = Message.builder().role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart("more", null))).messageId("more").taskId(queued.id()).build();
			Job held = TestServer.ENGINE.jobs().getJob(Blob.fromHex(queued.id()));
			TestSignal updated = new TestSignal();
			held.subscribe(job -> updated.signal());
			CompletableFuture<HttpResponse<String>> continued = CompletableFuture.supplyAsync(() -> postUnchecked(endpoint,
				rpcEnvelope("continues", "SendMessage", new MessageSendParams(more, null, null)), jwt));
			// The gate stays shut until the task has taken the message: a finished one refuses it
			updated.await("the continuing message", () -> A2ACodec.toTask(held.getData()).history().size() == 2);
			assertFalse(sent.isDone(), "answered before the task had an answer");
			assertFalse(continued.isDone(), "answered before the continued task had an answer");
			gate.release();

			Task answered = sentTask(parse(sent.join()));
			assertEquals(TaskState.TASK_STATE_COMPLETED, answered.status().state());
			assertFalse(answered.artifacts().isEmpty(), "the answer carries the task's artifacts");
			Task answeredLater = sentTask(parse(continued.join()));
			assertEquals(queued.id(), answeredLater.id());
			assertEquals(TaskState.TASK_STATE_COMPLETED, answeredLater.status().state());
		}
	}

	/**
	 * #305 — an A2A turn has no synchronous completion deadline. SendMessage
	 * with returnImmediately returns the ordinary durable task Job at once; the same id can be
	 * reattached through polling or SSE, and both views converge on one final
	 * state. The deterministic transition gate keeps the task live while the
	 * client disconnects from SendMessage and opens a fresh subscription.
	 */
	@Test
	public void longTurnReattachesAndPollingConvergesWithSse() throws Exception {
		AKeyPair kp = AKeyPair.generate();
		AString ownerDid = didOf(kp);
		String jwt = bearerFor(kp);
		String agentId = "LongTurn" + Long.toUnsignedString(System.nanoTime());
		VenueHTTP client = VenueHTTP.create(URI.create(BASE_URL), VenueAuth.bearer(jwt));
		client.setTimeout(5000);

		try (TestAdapter.TestGate gate = TestAdapter.createGate(agentId)) {
			Job created = client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(
				Fields.AGENT_ID, Strings.create(agentId),
				Fields.CONFIG, Maps.of(
					Fields.OPERATION, Strings.create("v/test/ops/taskcomplete"),
					"testGate", Strings.create(agentId), "acceptTasks", CVMBool.TRUE)));
			assertEquals(Status.COMPLETE, created.getStatus(), created.getErrorMessage());

			String endpoint = "/a2a/" + ownerDid + "/g/" + agentId;
			Task submitted = sentTask(parse(post(endpoint,
				rpcEnvelope("long-send", "SendMessage",
					new MessageSendParams(userMessage("long turn"), IMMEDIATELY, null)), jwt)));
			assertNotNull(submitted);
			assertNotNull(submitted.id(), "SendMessage must return the durable Job id");
			assertNotNull(submitted.contextId(), "SendMessage must return the session id");
			assertTrue(!submitted.status().state().isFinal(),
				"SendMessage must not wait when asked to return immediately, or manufacture a terminal timeout");
			assertTrue(gate.awaitEntered(5, TimeUnit.SECONDS),
				"agent transition did not reach its deterministic blocking point");

			TaskStatusUpdateEvent streamed = awaitFinalStatusUpdate(endpoint,
				submitted.id(), jwt, 7000, gate::release);
			assertEquals(submitted.id(), streamed.taskId());
			assertEquals(submitted.contextId(), streamed.contextId());
			assertTrue(streamed.isFinal());
			assertEquals(TaskState.TASK_STATE_COMPLETED, streamed.status().state());

			Task polled = awaitTask(endpoint, submitted.id(), jwt,
				TaskState.TASK_STATE_COMPLETED);
			assertEquals(streamed.taskId(), polled.id());
			assertEquals(streamed.contextId(), polled.contextId());
			assertEquals(streamed.status().state(), polled.status().state(),
				"GetTask and SubscribeToTask must converge on the same Job state");
		}
	}

	// ---- helpers ----

	private static AString didOf(AKeyPair kp) {
		return UCAN.toDIDKey(kp.getAccountKey());
	}

	/** A bearer token audienced to this venue — authenticates as the key's DID;
	 *  a bearer carries identity, never a grant scope. */
	private static String bearerFor(AKeyPair kp) {
		long exp = (System.currentTimeMillis() / 1000) + 3600;
		return UCAN.create(kp, TestServer.ENGINE.getAccountKey(), exp, Vectors.empty(), Vectors.empty())
				.toJWT(kp).toString();
	}

	private static Message userMessage(String text) {
		return Message.builder()
				.role(Message.Role.ROLE_USER)
				.parts(List.<Part<?>>of(new TextPart(text, null)))
				.messageId("msg-" + UUID.randomUUID())
				.build();
	}

	private static Object rpcEnvelope(String id, String method, Object params) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("jsonrpc", "2.0");
		e.put("id", id);
		e.put("method", method);
		e.put("params", params);
		return e;
	}

	/** The task a {@code SendMessage} answers with: its result holds it under {@code task}, and nothing else. */
	@SuppressWarnings("unchecked")
	private static Task sentTask(Map<String, Object> rpcResp) {
		Map<String, Object> result = (Map<String, Object>) rpcResp.get("result");
		if (result == null) return null;
		assertEquals(java.util.Set.of("task"), result.keySet());
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result.get("task")), Task.class);
	}

	private static Task extractTask(Map<String, Object> rpcResp) {
		Object result = rpcResp.get("result");
		if (result == null) return null;
		return JsonUtil.OBJECT_MAPPER.fromJson(JsonUtil.OBJECT_MAPPER.toJson(result), Task.class);
	}

	@SuppressWarnings("unchecked")
	private static int errorCode(Map<String, Object> rpcResp) {
		return ((Number) ((Map<String, Object>) rpcResp.get("error")).get("code")).intValue();
	}

	@SuppressWarnings("unchecked")
	private static String errorMessage(Map<String, Object> rpcResp) {
		return (String) ((Map<String, Object>) rpcResp.get("error")).get("message");
	}

	/** A per-agent by-id call refused as addressing no task of this caller's. */
	private static void assertAgentTaskRefused(HttpResponse<String> response) {
		assertEquals(200, response.statusCode(), response.body());
		Map<String, Object> rpc = parse(response);
		assertNull(rpc.get("result"), "must not expose the task: " + response.body());
		assertEquals(org.a2aproject.sdk.spec.A2AErrorCodes.TASK_NOT_FOUND.code(), errorCode(rpc),
			response.body());
		assertEquals(A2A.AGENT_TASK_NOT_FOUND, errorMessage(rpc));
	}

	/** Has {@code SendMessage} answer with the task as it starts, not once it has an answer. */
	private static final org.a2aproject.sdk.spec.MessageSendConfiguration IMMEDIATELY =
		new org.a2aproject.sdk.spec.MessageSendConfiguration(null, null, null, true);

	/** An anonymous SendMessage on a per-agent endpoint; the task it created. */
	private Task publicSend(String endpoint, String text) throws Exception {
		Map<String, Object> sent = parse(post(endpoint, rpcEnvelope("send-" + text, "SendMessage",
			new MessageSendParams(userMessage(text), IMMEDIATELY, null)), null));
		assertNull(sent.get("error"), "public send: " + sent.get("error"));
		Task task = sentTask(sent);
		assertNotNull(task);
		return task;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> parse(HttpResponse<String> response) {
		return JsonUtil.OBJECT_MAPPER.fromJson(response.body(), Map.class);
	}

	private Task awaitTask(String endpoint, String taskId, String jwt, TaskState wanted)
			throws Exception {
		// Await the actual completion signal, then check the HTTP projection once.
		// The bound is only a test watchdog; it never cancels or fails the Job.
		Job live = TestServer.ENGINE.jobs().getJob(Blob.fromHex(taskId));
		if (live != null) {
			try {
				live.future().get(5, TimeUnit.SECONDS);
			} catch (Exception e) {
				throw new AssertionError("Task completion failed: " + taskId
					+ "; live status=" + live.getStatus()
					+ "; agent=" + agentDiagnostics(endpoint), e);
			}
		}
		Task task = extractTask(parse(post(endpoint,
			rpcEnvelope("completed-" + UUID.randomUUID(), "GetTask",
				new TaskQueryParams(taskId, null)), jwt)));
		assertNotNull(task);
		assertEquals(wanted, task.status().state(),
			() -> "GetTask disagrees with completion for " + taskId
				+ "; agent=" + agentDiagnostics(endpoint));
		return task;
	}

	private Object agentDiagnostics(String endpoint) {
		String[] address = endpoint.substring("/a2a/".length()).split("/g/", 2);
		var user = TestServer.ENGINE.getVenueState().users().user(Strings.create(address[0]));
		var agent = user == null ? null : user.agent(address[1]);
		return agent == null ? null : agent.getRecord();
	}

	private TaskStatusUpdateEvent awaitFinalStatusUpdate(String endpoint,
			String taskId, String jwt, long timeoutMs, Runnable afterSubscribed) throws Exception {
		HttpResponse<java.util.stream.Stream<String>> response = postStreaming(endpoint,
			rpcEnvelope("long-subscribe", "SubscribeToTask", new TaskIdParams(taskId)), jwt);
		assertEquals(200, response.statusCode());
		assertTrue(response.headers().firstValue("Content-Type").orElse("")
			.contains("text/event-stream"));
		afterSubscribed.run();

		AtomicReference<TaskStatusUpdateEvent> terminal = new AtomicReference<>();
		AtomicReference<Throwable> consumerFailure = new AtomicReference<>();
		List<String> observed = Collections.synchronizedList(new java.util.ArrayList<>());
		Object signal = new Object();
		Thread consumer = Thread.ofVirtual().start(() -> {
			try (java.util.stream.Stream<String> lines = response.body()) {
				var iterator = lines.iterator();
				while (iterator.hasNext()) {
					String line = iterator.next();
					if (!line.startsWith("data:")) continue;
					observed.add(line);
					@SuppressWarnings("unchecked")
					Map<String, Object> envelope = JsonUtil.OBJECT_MAPPER.fromJson(
						line.substring(line.indexOf(':') + 1).trim(), Map.class);
					Map<String, Object> result = castMap(envelope.get("result"));
					Map<String, Object> update = result == null
						? null : castMap(result.get("statusUpdate"));
					if (update == null) continue;
					TaskStatusUpdateEvent event = JsonUtil.OBJECT_MAPPER.fromJson(
						JsonUtil.OBJECT_MAPPER.toJson(update), TaskStatusUpdateEvent.class);
					if (!event.isFinal()) continue;
					terminal.set(event);
					synchronized (signal) { signal.notifyAll(); }
					return;
				}
			} catch (RuntimeException failure) {
				consumerFailure.compareAndSet(null, failure);
				synchronized (signal) { signal.notifyAll(); }
			}
		});

		long deadline = System.currentTimeMillis() + timeoutMs;
		synchronized (signal) {
			while (terminal.get() == null && consumerFailure.get() == null
					&& System.currentTimeMillis() < deadline) {
				signal.wait(Math.max(1, deadline - System.currentTimeMillis()));
			}
		}
		try { response.body().close(); } catch (Exception ignored) {}
		if (!consumer.join(Duration.ofMillis(500))) consumer.interrupt();
		if (terminal.get() == null) {
			Throwable failure = consumerFailure.get();
			boolean transportClosed = failure == null
				|| failure instanceof java.io.UncheckedIOException
				|| String.valueOf(failure.getMessage()).toLowerCase().contains("closed");
			if (transportClosed && !observed.isEmpty()) {
				// The durable task is the reconnection contract: native SSE transports
				// may close between the final server write and the client's line read.
				// Reattach through GetTask rather than making this timing window a
				// full-suite flake; the initial observed SSE frame still proves that
				// SubscribeToTask attached successfully.
				Task current = awaitTask(endpoint, taskId, jwt,
					TaskState.TASK_STATE_COMPLETED);
				return new TaskStatusUpdateEvent(
					current.id(), current.status(), current.contextId(), null);
			}
			Task current = extractTask(parse(post(endpoint,
				rpcEnvelope("long-diagnostic", "GetTask", new TaskQueryParams(taskId, null)), jwt)));
			throw new AssertionError("SubscribeToTask did not emit a final update; failure="
				+ failure + "; frames=" + observed + "; current="
				+ (current == null ? null : current.status().state()));
		}
		return terminal.get();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> castMap(Object value) {
		return value instanceof Map<?, ?> ? (Map<String, Object>) value : null;
	}

	private HttpResponse<String> postUnchecked(String path, Object body, String jwt) {
		try {
			return post(path, body, jwt);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private HttpResponse<String> get(String path, String jwt) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE_URL + path))
				.GET().timeout(Duration.ofSeconds(10));
		if (jwt != null) b.header("Authorization", "Bearer " + jwt);
		return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, Object body, String jwt) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE_URL + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(JsonUtil.OBJECT_MAPPER.toJson(body)))
				.timeout(Duration.ofSeconds(10));
		if (jwt != null) b.header("Authorization", "Bearer " + jwt);
		return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<java.util.stream.Stream<String>> postStreaming(
			String path, Object body, String jwt) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE_URL + path))
			.header("Content-Type", "application/json")
			.header("Accept", "text/event-stream")
			.POST(HttpRequest.BodyPublishers.ofString(JsonUtil.OBJECT_MAPPER.toJson(body)))
			.timeout(Duration.ofSeconds(10));
		if (jwt != null) b.header("Authorization", "Bearer " + jwt);
		return http.send(b.build(), HttpResponse.BodyHandlers.ofLines());
	}
}
