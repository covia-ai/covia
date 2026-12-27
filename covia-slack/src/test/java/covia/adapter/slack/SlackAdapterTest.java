package covia.adapter.slack;

import static covia.adapter.SettingRefusals.assertNothingTyped;
import static covia.adapter.SettingRefusals.TYPED;
import static org.junit.jupiter.api.Assertions.*;
import static covia.adapter.slack.TestSupport.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.*;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.data.ACell;
import covia.adapter.AAdapter;
import covia.adapter.messaging.*;
import covia.adapter.webhook.*;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.ResponseException;
import covia.venue.*;
import covia.venue.server.VenueServer;
import covia.test.IntegrationTest;

@IntegrationTest
class SlackAdapterTest {
	static AMap<AString, ACell> spec() {
		return Maps.of("token", "s/TOKEN", "signingSecret", "s/SIGNING", "user", OWNER, "appId", "A123", "teamId", "T123",
			"botUserId", "UBOT", "allow", Vectors.of("UALICE"), "allowChannels", Vectors.of("C123", "D123"),
			"operation", "v/test/ops/echo", "reply", "ack");
	}
	static AMap<AString, ACell> event(String ts) {
		return Maps.of("type", "app_mention", "user", "UALICE", "channel", "C123", "ts", ts, "text", "<@UBOT> hello");
	}
	static AMap<AString, ACell> payload(String id, ACell event) {
		return Maps.of("type", "event_callback", "event_id", id, "api_app_id", "A123", "team_id", "T123", "token", "legacy-do-not-store",
			"authorizations", Vectors.of(Maps.of("team_id", "T123", "user_id", "UBOT", "is_bot", true, "is_enterprise_install", false)), "event", event);
	}
	@Test void aRefusalNeverRepeatsWhatWasTyped() {
		assertNothingTyped(SlackAdapter::new, Maps.of(TYPED, TYPED), Maps.of("apiUrl", "ftp://" + TYPED), Maps.of("bots", TYPED));
		for (ACell bot : new ACell[] {Strings.create(TYPED), Maps.empty(), spec().assoc(Strings.create("user"), Strings.create(TYPED)), spec().assoc(Strings.create(TYPED), Strings.create(TYPED)), spec().assoc(Strings.create("token"), Strings.create(TYPED)), spec().assoc(Strings.create("allow"), Vectors.of(TYPED + " x")), spec().assoc(Strings.create("reply"), Maps.of(TYPED, 1)), spec().dissoc(Strings.create("operation")).assoc(Strings.create("agent"), Strings.create("w/" + TYPED)), spec().dissoc(Strings.create("operation")).assoc(Strings.create("relay"), Maps.of(TYPED, TYPED))}) {
			assertNothingTyped(SlackAdapter::new, Maps.of("bots", Maps.of(TYPED, bot)));
		}
		assertNothingTyped(SlackAdapter::new, Maps.of("bots", Maps.of(TYPED + " x", spec())));
	}

	@Test void rejectsMalformedConfigAndProtectsPrivateFields() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("../bad", spec(), false));
		assertEquals(MessagingSettings.CREDENTIAL.formatted("signingSecret"), assertThrows(IllegalArgumentException.class,
			() -> BotSpec.parse("main", spec().assoc(Strings.intern("signingSecret"), Strings.create(SECRET)), false)).getMessage());
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("main", spec().assoc(Strings.intern("allowChannels"), Vectors.of("C/escape")), true));
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("main", spec().assoc(Strings.intern("open"), Strings.create("true")), false));
		assertThrows(IllegalArgumentException.class, () -> BotSpec.parse("main", spec().assoc(Strings.intern("unknown"), Strings.create("x")), true));
		try (Fixture f = new Fixture(spec())) {
			assertEquals(Maps.empty(), f.adapter.publicConfig());
			String status = f.run("bots", Maps.empty()).toString();
			assertFalse(status.contains(TOKEN)); assertFalse(status.contains("SIGNING")); assertFalse(status.contains("UALICE"));
			assertTrue(status.contains("/webhooks/slack/c-main"));
			assertNotNull(f.engine.resolvePath(Strings.create("v/ops/slack/send"), f.engine.venueContext()));
			assertNull(f.engine.resolvePath(Strings.create("v/ops/slack/download"), f.engine.venueContext()), "Slack ships no download operation");
			assertEquals("adapters.slack." + MessagingSettings.STATE_PATH_FIXED, assertThrows(ConfigurationException.class,
				() -> f.engine.configureAdapter(NAME, Maps.of("statePath", "w/other"))).getMessage());
			assertEquals("adapters.slack: " + MessagingHttp.INVALID_URL, assertThrows(ConfigurationException.class,
				() -> f.engine.configureAdapter(NAME, Maps.of("apiUrl", "http://remote.example"))).getMessage());
		}
	}
	@Test void signedChallengeAndReplayWindowUseExactRawBytes() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var challenge = f.webhook(Maps.of("type", "url_verification", "challenge", "challenge"));
			assertEquals(200, challenge.status()); assertEquals("challenge", new String(challenge.body(), StandardCharsets.UTF_8));
			byte[] body = "{ \"type\": \"url_verification\", \"challenge\": \"unicode ✓\" }".getBytes(StandardCharsets.UTF_8);
			long now = f.engine.currentTimestamp().longValue() / 1000;
			assertEquals(200, f.adapter.handleWebhook("c-main", signed(body, now)).status());
			assertEquals(401, f.adapter.handleWebhook("c-main", signed(body, now - 301)).status());
			assertEquals(401, f.adapter.handleWebhook("c-main", signed(body, now + 301)).status());
			var request = signed(body, now);
			assertEquals(401, f.adapter.handleWebhook("c-main", new WebhookRequest("POST", request.headers(), Map.of(), "{}".getBytes(StandardCharsets.UTF_8))).status());
			assertEquals(400, f.adapter.handleWebhook("c-main", signed("{".getBytes(StandardCharsets.UTF_8), now)).status());
			assertEquals(405, f.adapter.handleWebhook("c-main", new WebhookRequest("GET", Map.of(), Map.of(), new byte[0])).status());
			assertTrue(f.api.sends.isEmpty());
		}
	}
	@Test void bindsTheAppWorkspaceBotAndEnterpriseBeforeAcceptingEvents() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var event = payload("wrong", event("1700000000.000001"));
			assertEquals(403, f.webhook(event.assoc(Strings.intern("team_id"), Strings.create("TOTHER"))).status());
			assertEquals(403, f.webhook(event.assoc(Strings.intern("api_app_id"), Strings.create("AOTHER"))).status());
			assertEquals(403, f.webhook(event.assoc(Strings.intern("authorizations"), Vectors.of(Maps.of("team_id", "TOTHER", "user_id", "UBOT", "is_bot", true)))).status());
			f.configure(spec().assoc(Strings.intern("enterpriseId"), Strings.create("E123")));
			assertEquals(403, f.webhook(event).status());
			assertTrue(f.bot().inbox().records(WebhookInbox.PENDING).isEmpty());
			assertTrue(f.api.sends.isEmpty());
		}
	}
	@Test void acceptsTheUserAuthorizationShapeDocumentedBySlack() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var request = payload("user-authorization", event("1.1")).assoc(Strings.intern("authorizations"),
				Vectors.of(Maps.of("team_id", "T123", "user_id", "UINSTALLER", "is_bot", false, "is_enterprise_install", false)));
			assertEquals(200, f.webhook(request).status()); f.api.take();
			awaitStatus(f.bot(), "user-authorization", WebhookInbox.COMPLETE);
		}
	}
	@Test void admitsDmsAndChannelMentionsWithoutEchoLoopsAndPreservesThreads() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var blocked = List.of(event("1.1").assoc(Strings.intern("user"), Strings.create("UMALLORY")),
				event("1.2").assoc(Strings.intern("channel"), Strings.create("COTHER")),
				event("1.3").assoc(Strings.intern("user"), Strings.create("UBOT")),
				event("1.4").assoc(Strings.intern("bot_id"), Strings.create("B123")),
				event("1.5").assoc(Strings.intern("subtype"), Strings.create("message_changed")),
				event("1.6").assoc(Strings.intern("type"), Strings.create("message")));
			for (int i = 0; i < blocked.size(); i++) assertEquals(200, f.webhook(payload("blocked" + i, blocked.get(i))).status());
			assertTrue(f.api.sends.isEmpty());
			var request = signed(payload("mention", event("1700000000.000001").assoc(Strings.intern("thread_ts"), Strings.create("1699999999.000001"))));
			var deliveries = new java.util.ArrayList<CompletableFuture<Void>>();
			for (int i = 0; i < 10; i++) deliveries.add(CompletableFuture.runAsync(() -> assertEquals(200, f.adapter.handleWebhook("c-main", request).status())));
			CompletableFuture.allOf(deliveries.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
			var sent = f.api.take(); assertEquals("/chat.postMessage", sent.path()); assertEquals("Bearer " + TOKEN, sent.authorization());
			assertEquals(Strings.create("1699999999.000001"), sent.body().get(Strings.intern("thread_ts")));
			awaitStatus(f.bot(), "mention", WebhookInbox.COMPLETE);
			assertFalse(f.bot().inbox().get("mention").toString().contains("legacy-do-not-store"));
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
			var dm = Maps.of("type", "message", "channel_type", "im", "channel", "DOTHER", "user", "UALICE", "ts", "2.1", "text", "private hello");
			assertEquals(200, f.webhook(payload("dm", dm)).status());
			var dmReply = f.api.take(); assertEquals(Strings.create("DOTHER"), dmReply.body().get(Strings.intern("channel")));
			assertNull(dmReply.body().get(Strings.intern("thread_ts")));
		}
	}
	@Test void unmentionedRepliesContinueOnlyThreadsTheAgentHolds() throws Exception {
		var agentSpec = spec().dissoc(Strings.intern("operation")).dissoc(Strings.intern("reply")).assoc(Strings.intern("agent"), Strings.create("test-agent"));
		try (Fixture f = new Fixture(agentSpec)) {
			FakeAgent agent = new FakeAgent(); agent.blocked = new CompletableFuture<>(); f.engine.registerAdapter(agent);
			assertEquals(200, f.webhook(payload("root", event("1.1"))).status());
			assertNotNull(agent.inputs.poll(5, TimeUnit.SECONDS));
			// While the first turn is still running, an un-mentioned reply in its thread is held for that conversation.
			var reply = Maps.of("type", "message", "channel_type", "channel", "channel", "C123", "user", "UALICE", "ts", "1.2", "thread_ts", "1.1", "text", "and then?");
			assertEquals(200, f.webhook(payload("in-flight", reply)).status());
			assertNotNull(f.bot().inbox().get("in-flight"));
			agent.blocked.complete(Maps.of(Fields.SESSION_ID, FakeAgent.session(1), Fields.RESPONSE, "first"));
			f.api.take(); f.api.take();
			awaitStatus(f.bot(), "in-flight", WebhookInbox.COMPLETE);
			var continued = agent.inputs.poll(5, TimeUnit.SECONDS);
			assertEquals(FakeAgent.session(1), continued.get(Fields.SESSION_ID));
			assertEquals(Strings.create("and then?"), continued.get(Fields.MESSAGE));
			// With the session stored, later replies continue too, threaded under the root.
			agent.blocked = null;
			assertEquals(200, f.webhook(payload("later", reply.assoc(Strings.intern("ts"), Strings.create("1.3")))).status());
			assertEquals(Strings.create("1.1"), f.api.take().body().get(Strings.intern("thread_ts")));
			awaitStatus(f.bot(), "later", WebhookInbox.COMPLETE);
			// The message copy of a mention is skipped; its app_mention copy runs it.
			f.webhook(payload("mention-copy", reply.assoc(Strings.intern("ts"), Strings.create("1.4")).assoc(Fields.TEXT, Strings.create("<@UBOT> again"))));
			// Elsewhere an un-mentioned message is ignored: a thread the agent never joined, a root
			// message, a channel the binding does not allow, and a sender it does not admit.
			f.webhook(payload("unjoined", reply.assoc(Strings.intern("thread_ts"), Strings.create("9.9")).assoc(Strings.intern("ts"), Strings.create("9.10"))));
			f.webhook(payload("root-message", reply.dissoc(Strings.intern("thread_ts")).assoc(Strings.intern("ts"), Strings.create("1.5"))));
			f.webhook(payload("other-channel", reply.assoc(Strings.intern("channel"), Strings.create("COTHER"))));
			f.webhook(payload("stranger", reply.assoc(Strings.intern("user"), Strings.create("UMALLORY"))));
			for (String id : new String[] {"mention-copy", "unjoined", "root-message", "other-channel", "stranger"}) assertNull(f.bot().inbox().get(id), id);
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
		}
	}
	@Test void operationHandlersStillNeedAMentionInThreads() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			assertEquals(200, f.webhook(payload("root", event("1.1"))).status());
			f.api.take(); awaitStatus(f.bot(), "root", WebhookInbox.COMPLETE);
			var reply = Maps.of("type", "message", "channel_type", "channel", "channel", "C123", "user", "UALICE", "ts", "1.2", "thread_ts", "1.1", "text", "and then?");
			assertEquals(200, f.webhook(payload("reply", reply)).status());
			assertNull(f.bot().inbox().get("reply"));
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
		}
	}
	@Test void messagingPermissionDoesNotGrantHttpAndPooledBotsDoNotLendAuthority() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var caps = Vectors.<ACell>of(Maps.of("can", "invoke"), Maps.of("with", "slack/main", "can", "slack/send"));
			RequestContext caller = RequestContext.of(OWNER).withCaps(caps);
			var input = Maps.of("bot", "main", "channel", "C123", "text", "test message");
			var denied = f.engine.jobs().invokeOperation("v/ops/slack/send", input, caller);
			assertThrows(Exception.class, () -> denied.awaitResult(5000));
			assertTrue(denied.getErrorMessage().contains("outbound/http/post"), denied.getErrorMessage());
			assertTrue(f.api.sends.isEmpty());
			RequestContext permitted = caller.withCaps(caps.conj(Maps.of("with", "outbound", "can", "outbound/http/post",
				"nb", Maps.of("url", f.api.url() + "/chat.postMessage"))));
			f.engine.jobs().invokeOperation("v/ops/slack/send", input, permitted).awaitResult(5000);
			f.api.take();
			var deniedAgain = f.engine.jobs().invokeOperation("v/ops/slack/send", input, caller);
			assertThrows(Exception.class, () -> deniedAgain.awaitResult(5000));
			assertTrue(f.api.sends.isEmpty());
		}
	}
	@Test void explicitSendsNeedOwnerAndChannelAuthorityAndCannotInjectMentions() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			assertThrows(Exception.class, () -> run(f.engine, OTHER, "v/ops/slack/send", Maps.of("bot", "main", "channel", "C123", "text", "x")));
			assertThrows(Exception.class, () -> f.run("send", Maps.of("channel", "COTHER", "text", "x")));
			assertThrows(Exception.class, () -> f.run("send", Maps.of("channel", "C123", "text", "x", "thread_ts", 1)));
			assertTrue(f.api.sends.isEmpty());
			f.run("send", Maps.of("channel", "C123", "text", "hello <@UALICE> <!channel> &", "thread_ts", "1.000001"));
			var sent = f.api.take(); assertEquals(Strings.create("hello &lt;@UALICE&gt; &lt;!channel&gt; &amp;"), sent.body().get(Fields.TEXT));
			assertEquals(convex.core.data.prim.CVMBool.FALSE, sent.body().get(Strings.intern("mrkdwn")));
			f.api.response = "{\"ok\":false,\"error\":\"invalid_auth\"}";
			assertThrows(Exception.class, () -> f.run("send", Maps.of("channel", "C123", "text", "fail")));
			f.api.take(); assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
		}
	}
	@Test void rejectsSuccessfulHttpResponsesWithoutAMessageTimestamp() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			for (String response : new String[] {"{\"ok\":true}", "{\"ok\":true,\"ts\":null}", "{\"ok\":true,\"ts\":42}"}) {
				f.api.response = response;
				assertEquals(SlackAdapter.INVALID_RESPONSE, assertThrows(ResponseException.class,
					() -> f.adapter.send(f.bot(), Maps.of("channel", "C123", "text", "test receipt"))).getMessage());
				f.api.take();
			}
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
		}
	}
	@Test void persistsRuntimeBindingsAndDeletesTheirPrivateState() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			var create = spec().dissoc(Strings.intern("user")).assoc(Fields.NAME, Strings.create("owned"));
			var status = f.run("create", create);
			String callback = RT.ensureString(RT.getIn(status, Strings.intern("webhookPath"))).toString();
			String binding = callback.substring(callback.lastIndexOf('/') + 1);
			assertEquals(200, f.adapter.handleWebhook(binding, signed(payload("runtime", event("1.1")))).status());
			f.api.take(); awaitStatus(f.adapter.runner(OWNER, "owned"), "runtime", WebhookInbox.COMPLETE);
			SlackAdapter restored = new SlackAdapter(); restored.retryMillis = 25;
			f.adapter.state().write(f.adapter.userStatePath(OWNER, "bots/malformed"), Maps.of("token", "literal"));
			f.engine.registerAdapter(restored);
			assertNotNull(restored.runner(OWNER, "owned"));
			assertNull(restored.runner(OWNER, "malformed"));
			assertEquals(200, restored.handleWebhook(binding, signed(payload("runtime", event("1.1")))).status());
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
			assertThrows(Exception.class, () -> run(f.engine, OTHER, "v/ops/slack/delete", Maps.of("name", "owned")));
			run(f.engine, OWNER, "v/ops/slack/delete", Maps.of("name", "owned"));
			assertNull(restored.state().read(restored.userStatePath(OWNER, "bots/owned")));
			assertNull(restored.state().read(restored.userStatePath(OWNER, "inbox/owned")));
			assertNull(restored.state().read(restored.userStatePath(OWNER, "sessions/owned")));
			assertEquals(404, restored.handleWebhook(binding, signed(payload("deleted", event("2.1")))).status());
		}
	}
	@Test void agentSessionsAreSeparatedByThreadAndSurviveRunnerReplacement() throws Exception {
		var agentSpec = spec().dissoc(Strings.intern("operation")).dissoc(Strings.intern("reply")).assoc(Strings.intern("agent"), Strings.create("test-agent"));
		try (Fixture f = new Fixture(agentSpec)) {
			FakeAgent agent = new FakeAgent(); f.engine.registerAdapter(agent);
			f.webhook(payload("first", event("1.1"))); f.api.take(); awaitStatus(f.bot(), "first", WebhookInbox.COMPLETE);
			var first = agent.inputs.poll(5, TimeUnit.SECONDS); assertNotNull(first); assertNull(first.get(Fields.SESSION_ID));
			assertEquals(Strings.create("hello"), first.get(Fields.MESSAGE), "the message is the sender's own words");
			assertEquals(Strings.create("slack"), RT.getIn(agent.authentication, "authentication", "method"));
			assertEquals(Strings.create("first"), RT.getIn(agent.authentication, "authentication", "details", "slack", "event_id"));
			assertEquals(Strings.create("C123"), RT.getIn(agent.authentication, "authentication", "details", "chat", "id"));
			assertEquals(Strings.create("slack:T123/UALICE"), RT.getIn(agent.authentication, "authenticatedIdentity"),
				"the sender's identity is scoped to its workspace");
			assertEquals(OWNER, agent.owner);
			var parsed = BotSpec.parse("main", agentSpec, true);
			String identity = Strings.create(ConversationRouter.key(OWNER.toString(), parsed.installationKey())).getHash().toHexString();
			String version = parsed.settings().getHash().toHexString();
			String root = "config/main/sessions/" + identity + "/" + version;
			String sessionPath = root + "/" + ConversationSessions.segment(ConversationRouter.key(parsed.installationKey(), "C123", "1.1"));
			assertEquals(FakeAgent.session(1), f.adapter.state().read(sessionPath));
			assertEquals(":adapters/slack/" + sessionPath, f.adapter.state().path(sessionPath));
			assertEquals(FakeAgent.session(1), f.adapter.state().read(sessionPath));
			assertNull(f.engine.resolvePath(Strings.create("w/adapters/slack/" + sessionPath), RequestContext.of(OWNER)));
			assertNotNull(f.adapter.state().read("config/main/inbox/" + identity + "/" + Strings.create("first").getHash().toHexString()));
			SlackAdapter restored = new SlackAdapter(); restored.retryMillis = 25; f.engine.registerAdapter(restored);
			restored.handleWebhook("c-main", signed(payload("same-thread", event("1.2").assoc(Strings.intern("thread_ts"), Strings.create("1.1")))));
			f.api.take(); awaitStatus(restored.runner("main"), "same-thread", WebhookInbox.COMPLETE);
			assertEquals(FakeAgent.session(1), agent.inputs.poll(5, TimeUnit.SECONDS).get(Fields.SESSION_ID));
			restored.handleWebhook("c-main", signed(payload("other-thread", event("2.1")))); f.api.take();
			assertNull(agent.inputs.poll(5, TimeUnit.SECONDS).get(Fields.SESSION_ID));
		}
	}
	@Test void restartRecoversPendingAndDoesNotReplayUncertainSends() throws Exception {
		try (FakeAPI api = new FakeAPI()) {
			AMap<AString, ACell> config = Maps.of(Config.PORT, 0, Config.BIND_ADDRESS, "127.0.0.1", Config.STORE, TestTemp.etchFile("slack-restart").toString(),
				Config.SEED, AKeyPair.createSeeded(9132).getSeed().toHexString(), Config.USERS, Maps.of(Config.AUTO_CREATE, true),
				Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", Vectors.of("127.0.0.1")), NAME, Maps.of("apiUrl", api.url(), "bots", Maps.of("main", spec()))));
			SlackAdapter firstAdapter = new SlackAdapter(); firstAdapter.retryMillis = 25;
			VenueServer first = VenueServer.launch(config, List.of(), engine -> { engine.registerAdapter(firstAdapter); return CompletableFuture.completedFuture(null); });
			try {
				secret(first.getEngine(), "SIGNING", SECRET);
				firstAdapter.handleWebhook("c-main", signed(payload("pending", event("1.1"))));
				firstAdapter.handleWebhook("c-main", signed(payload("uncertain", event("2.1"))));
				assertTrue(firstAdapter.runner("main").inbox().claim("uncertain"));
				awaitStatus(firstAdapter.runner("main"), "pending", WebhookInbox.PENDING);
			} finally { first.close(); }
			SlackAdapter secondAdapter = new SlackAdapter(); secondAdapter.retryMillis = 25;
			VenueServer second = VenueServer.launch(config, List.of(), engine -> { engine.registerAdapter(secondAdapter); return CompletableFuture.completedFuture(null); });
			try {
				secret(second.getEngine(), "TOKEN", TOKEN);
				api.take(); awaitStatus(secondAdapter.runner("main"), "pending", WebhookInbox.COMPLETE);
				assertEquals(WebhookInbox.STARTED, secondAdapter.runner("main").inbox().get("uncertain").get(Fields.STATUS));
				assertEquals(200, secondAdapter.handleWebhook("c-main", signed(payload("uncertain", event("2.1")))).status());
				assertNull(api.sends.poll(150, TimeUnit.MILLISECONDS));
			} finally { second.close(); }
		}
	}
	@Test void reconfigurationDoesNotExecutePendingWorkUnderANewPolicy() throws Exception {
		var waiting = spec().assoc(Strings.intern("token"), Strings.create("s/LATE"));
		try (Fixture f = new Fixture(waiting)) {
			assertEquals(200, f.webhook(payload("old-policy", event("1.1"))).status());
			awaitStatus(f.bot(), "old-policy", WebhookInbox.PENDING);
			f.configure(waiting.assoc(Strings.intern("reply"), Strings.create("new reply")));
			secret(f.engine, "LATE", TOKEN);
			assertEquals(200, f.webhook(payload("old-policy", event("1.1"))).status());
			assertEquals(200, f.webhook(payload("new-policy", event("1.2"))).status());
			assertEquals(Strings.create("new reply"), f.api.take().body().get(Fields.TEXT));
			awaitStatus(f.bot(), "new-policy", WebhookInbox.COMPLETE);
			// Old work fails once, visibly, rather than waiting or running under the new policy.
			awaitStatus(f.bot(), "old-policy", WebhookInbox.FAILED);
			assertEquals(Strings.create(WebhookBot.RECONFIGURED), f.bot().inbox().get("old-policy").get(Fields.REASON));
			assertEquals(CVMLong.ONE, f.bot().status().get(Strings.intern("failed")));
			assertNull(f.api.sends.poll(150, TimeUnit.MILLISECONDS));
		}
	}
	@Test void deletingAnInFlightBindingDoesNotResurrectSessionsOrSendItsReply() throws Exception {
		try (Fixture f = new Fixture(spec())) {
			FakeAgent agent = new FakeAgent(); agent.blocked = new CompletableFuture<>(); f.engine.registerAdapter(agent);
			var create = spec().dissoc(Strings.intern("user")).dissoc(Strings.intern("operation")).dissoc(Strings.intern("reply"))
				.assoc(Fields.NAME, Strings.create("owned")).assoc(Strings.intern("agent"), Strings.create("test-agent"));
			f.run("create", create);
			var bot = f.adapter.runner(OWNER, "owned");
			assertEquals(200, f.adapter.handleWebhook(bot.binding(), signed(payload("in-flight", event("1.1")))).status());
			assertNotNull(agent.inputs.poll(5, TimeUnit.SECONDS));
			f.run("delete", Maps.of("name", "owned"));
			agent.blocked.complete(Maps.of(Fields.SESSION_ID, "late-session", Fields.RESPONSE, "must not send"));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (!convex.core.data.prim.CVMLong.ZERO.equals(bot.status().get(Strings.intern("queued"))) && System.nanoTime() < deadline) Thread.sleep(10);
			assertEquals(convex.core.data.prim.CVMLong.ZERO, bot.status().get(Strings.intern("queued")));
			assertNull(f.adapter.state().read(f.adapter.userStatePath(OWNER, "sessions/owned")));
			assertNull(f.adapter.state().read(f.adapter.userStatePath(OWNER, "inbox/owned")));
			assertTrue(f.api.sends.isEmpty());
		}
	}
	static final class FakeAgent extends AAdapter {
		final LinkedBlockingQueue<AMap<AString, ACell>> inputs = new LinkedBlockingQueue<>();
		final AtomicInteger sessions = new AtomicInteger();
		volatile AString owner;
		volatile AMap<AString, ACell> authentication;
		volatile CompletableFuture<ACell> blocked;
		@Override public String getName() { return "agent"; }
		@Override public String getDescription() { return "Deterministic agent chat fixture"; }
		@Override protected void installAssets() { installAsset("agent/chat", Maps.of("name", "Fixture chat", "operation", Maps.of("adapter", "agent:chat"))); }
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			var in = MessagingSettings.object(input); owner = ctx.getUserDID(); authentication = ctx.getAuthentication(); inputs.add(in);
			if (blocked != null) return blocked;
			ACell sid = in.get(Fields.SESSION_ID);
			if (sid == null) sid = session(sessions.incrementAndGet());
			return CompletableFuture.completedFuture(Maps.of(Fields.SESSION_ID, sid, Fields.RESPONSE, "agent reply"));
		}

		/** The {@code n}th session it mints, an id as an agent's are. */
		static Blob session(int n) {
			return Blob.fromHex(String.format("%032x", n));
		}
	}
}
