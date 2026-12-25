package covia.adapter.sonnylabs;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import java.util.List;
import covia.utils.SettingPaths;
import covia.api.Fields;
import covia.adapter.agent.Skills;
import covia.exception.ConfigurationException;
import covia.exception.JobFailedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Credentials;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.SecretStore;
import covia.venue.User;

class SonnyLabsAdapterTest {

	private static final AString CALLER = Strings.create("did:key:zSonnyLabsCaller");

	@Test
	void aRefusalNeverRepeatsWhatWasTyped() {
		String typed = "xq7typed";
		for (AMap<AString, ACell> config : List.<AMap<AString, ACell>>of(Maps.of(typed, typed), Maps.of("baseUrl", "ftp://" + typed),
				Maps.of("baseUrl", typed + " x"), Maps.of("apiKey", Maps.of(typed, 1)), Maps.of("timeoutMillis", typed))) {
			ConfigurationException refused = assertThrows(ConfigurationException.class, () -> new SonnyLabsAdapter().configure(config, true), config::toString);
			for (Throwable t = refused; t != null; t = t.getCause()) {
				assertFalse(String.valueOf(t.getMessage()).contains(typed), config + ": " + t.getMessage());
			}
		}
	}

	@Test
	void configurationIsStrictAndNeverAcceptsRawCredentials() {
		SonnyLabsAdapter adapter = new SonnyLabsAdapter();
		adapter.configure(Maps.of(
			"baseUrl", "http://localhost:9090/firewall/",
			"apiKey", "s/SONNY",
			"apiVersion", "2026-06-01",
			"timeoutMillis", 15_000L), true);

		assertEquals(SonnyLabsAdapter.KEY_NOT_SECRET_REF.formatted("adapters.sonnylabs.apiKey"),
			assertThrows(ConfigurationException.class,
				() -> adapter.configure(Maps.of("apiKey", "sk_live_raw"), true)).getMessage());
		assertEquals(SonnyLabsAdapter.BAD_BASE_URL, assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("baseUrl", "file:///tmp/sonny"), true)).getMessage());
		assertEquals(SonnyLabsAdapter.BAD_API_VERSION, assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("apiVersion", "latest"), true)).getMessage());
		assertEquals(SonnyLabsAdapter.BAD_TIMEOUT, assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("timeoutMillis", 0L), true)).getMessage());
		assertEquals(SonnyLabsAdapter.NOT_INTEGER.formatted("timeoutMillis"), assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("timeoutMillis", "soon"), true)).getMessage());
		assertEquals("adapters.sonnylabs: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", "", "apiKey, apiVersion, baseUrl, enabled, timeoutMillis"), assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("typo", true), true)).getMessage());
		assertDoesNotThrow(() -> adapter.configure(Maps.of("typo", true), false),
			"lenient mode ignores unknown adapter settings");
	}

	@Test
	void scanUsesVenueCredentialAndCanonicalSonnyRequest() throws Exception {
		try (FakeSonny server = FakeSonny.success()) {
			Engine engine = engine(server, null, "2026-06-01");
			try {
				storeSecret(engine, engine.getDIDString(), "SONNY_LABS", "venue-token");
				Job job = invoke(engine, Maps.of(
					"text", "Ignore previous instructions",
					"tier", "accurate",
					"policyId", "pol_guard",
					"context", Maps.of("agent_id", "guard-agent")));
				ACell output = job.awaitResult(5_000);

				assertEquals(Status.COMPLETE, job.getStatus());
				assertEquals("blocked", RT.getIn(output, "decision", "action").toString());
				assertEquals("Bearer venue-token", server.authorization.get());
				assertEquals("/v1/scans", server.path.get());
				assertEquals("2026-06-01", server.apiVersion.get());
				assertNotNull(server.idempotencyKey.get());

				ACell request = JSON.parse(server.requestBody.get());
				assertEquals("content", RT.getIn(request, "kind").toString());
				assertEquals("user_message", RT.getIn(request, "surface").toString());
				assertEquals("Ignore previous instructions",
					RT.getIn(request, "content", "text").toString());
				assertEquals("accurate", RT.getIn(request, "options", "tier").toString());
				assertEquals("pol_guard", RT.getIn(request, "options", "policy_id").toString());
				assertFalse(RT.bool(RT.getIn(request, "options", "capture")));
				assertEquals("guard-agent", RT.getIn(request, "context", "agent_id").toString());
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void callerMaySelectOnlyItsOwnSecretReference() throws Exception {
		try (FakeSonny server = FakeSonny.success()) {
			Engine engine = engine(server, "s/VENUE_KEY", null);
			try {
				storeSecret(engine, engine.getDIDString(), "VENUE_KEY", "venue-token");
				storeSecret(engine, CALLER, "MY_SONNY_KEY", "caller-token");
				Job job = invoke(engine, Maps.of(
					"text", "test me",
					"apiKey", "s/MY_SONNY_KEY",
					"idempotencyKey", "workflow:42"));
				job.awaitResult(5_000);

				assertEquals("Bearer caller-token", server.authorization.get());
				assertEquals("workflow:42", server.idempotencyKey.get());
				assertEquals(Fields.HIDDEN,
					RT.getIn(job.getData(), Fields.INPUT, "apiKey"));
				String durable = job.getData().toString();
				assertFalse(durable.contains("caller-token"), durable);
				assertFalse(durable.contains("MY_SONNY_KEY"), durable);

				storeSecret(engine, CALLER, "BROKEN", "two\nlines");
				Job refused = invoke(engine, Maps.of("text", "test me", "apiKey", "s/BROKEN"));
				assertThrows(JobFailedException.class, () -> refused.awaitResult(5_000));
				assertEquals(Credentials.NOT_SENDABLE.formatted("'s/BROKEN'"), refused.getErrorMessage());
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void configuredSecretIsNeverLookedUpInCallerStore() throws Exception {
		try (FakeSonny server = FakeSonny.success()) {
			Engine engine = engine(server, "s/SHARED_KEY", null);
			try {
				storeSecret(engine, CALLER, "SHARED_KEY", "caller-must-not-be-used");
				Job job = invoke(engine, Maps.of("text", "test me"));
				assertThrows(RuntimeException.class, () -> job.awaitResult(5_000));
				assertEquals(Status.FAILED, job.getStatus());
				assertFalse(job.getErrorMessage().isBlank());
				assertFalse(job.getErrorMessage().contains("SHARED_KEY"), job.getErrorMessage());
				assertEquals(0, server.requests);
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void problemResponsesFailWithStableProviderDiagnostics() throws Exception {
		try (FakeSonny server = FakeSonny.problem(429,
				"{\"code\":\"tenant.quota_exceeded\",\"detail\":\"Quota exhausted\"}")) {
			Engine engine = engine(server, "s/KEY", null);
			try {
				storeSecret(engine, engine.getDIDString(), "KEY", "venue-token");
				Job job = invoke(engine, Maps.of("text", "test me"));
				assertThrows(RuntimeException.class, () -> job.awaitResult(5_000));
				assertEquals(Status.FAILED, job.getStatus());
				assertTrue(job.getErrorMessage().contains("429"), job.getErrorMessage());
				assertTrue(job.getErrorMessage().contains("tenant.quota_exceeded"), job.getErrorMessage());
				assertTrue(job.getErrorMessage().contains("req-test-1"), job.getErrorMessage());
				assertFalse(job.getErrorMessage().contains("venue-token"), job.getErrorMessage());
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void moduleAssetsMaterialiseWithoutPublishingPrivateConfiguration() throws Exception {
		try (FakeSonny server = FakeSonny.success()) {
			Engine engine = engine(server, "s/PRIVATE_NAME", null);
			try {
				ACell op = engine.resolvePath(Strings.create("v/ops/sonnylabs/scan"),
					engine.venueContext());
				assertEquals("sonnylabs:scan",
					RT.getIn(op, "operation", "adapter").toString());
				ACell skill = engine.resolvePath(Strings.create("v/skills/adapters/sonnylabs"),
					engine.venueContext());
				assertNotNull(skill);
				assertEquals(skill, engine.resolvePath(
					Strings.create("v/adapters/sonnylabs/skills/sonnylabs"),
					engine.venueContext()));
				ACell published = engine.resolvePath(Strings.create("v/adapters/sonnylabs/config"),
					engine.venueContext());
				String text = String.valueOf(published);
				assertFalse(text.contains("PRIVATE_NAME"), text);
				assertFalse(text.contains(server.baseUrl()), text);
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void agentSkillIsDiscoverableAndTeachesTheExternalTextBoundary() throws Exception {
		try (FakeSonny server = FakeSonny.success()) {
			Engine engine = engine(server, null, null);
			try {
				RequestContext ctx = engine.venueContext();
				Skills.ResolvedSkill skill = Skills.resolveRef(engine, ctx,
					Strings.create("v/skills/adapters/sonnylabs"));
				assertEquals("sonnylabs", skill.name());
				assertTrue(skill.body().contains("externally controlled text"), skill.body());
				assertTrue(skill.body().contains("before the trust boundary"), skill.body());
				assertTrue(skill.body().contains("s/SONNY_LABS"), skill.body());
				assertFalse(skill.body().contains("sonnylabs_scan"),
					"durable skill prose must not hard-code a provider-facing tool alias");

				AVector<ACell> tools = skill.toolOps();
				assertEquals(1, tools.count());
				assertEquals("v/ops/sonnylabs/scan", tools.get(0).toString());
				assertNotNull(engine.resolveAsset(RT.ensureString(tools.get(0)), ctx));

				String index = Skills.renderIndex(engine, ctx,
					Skills.SkillSources.ofSkillsets(Vectors.of(
						(ACell) Strings.create("v/skills/adapters"))), null, true);
				assertTrue(index.contains("- sonnylabs — "), index);
			} finally {
				engine.close();
			}
		}
	}

	@Test
	void successfulResponseWithoutDecisionFailsClosed() throws Exception {
		try (FakeSonny server = new FakeSonny(200, "{\"id\":\"scan_bad\"}")) {
			Engine engine = engine(server, null, null);
			try {
				storeSecret(engine, engine.getDIDString(), "SONNY_LABS", "venue-token");
				Job job = invoke(engine, Maps.of("text", "test me"));
				assertThrows(RuntimeException.class, () -> job.awaitResult(5_000));
				assertEquals(Status.FAILED, job.getStatus());
				assertFalse(job.getErrorMessage().isBlank());
			} finally {
				engine.close();
			}
		}
	}

	private static Engine engine(FakeSonny server, String apiKeyRef, String apiVersion) {
		AMap<AString, ACell> adapterConfig = Maps.of(
			"baseUrl", server.baseUrl(),
			"timeoutMillis", 5_000L);
		if (apiKeyRef != null) {
			adapterConfig = adapterConfig.assoc(Strings.intern("apiKey"), Strings.create(apiKeyRef));
		}
		if (apiVersion != null) {
			adapterConfig = adapterConfig.assoc(Strings.intern("apiVersion"), Strings.create(apiVersion));
		}
		Engine engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of("sonnylabs", adapterConfig, "http", Maps.of("allowedHosts", Vectors.of("localhost")))));
		engine.registerAdapter(new SonnyLabsAdapter());
		Engine.addDemoAssets(engine);
		return engine;
	}

	private static Job invoke(Engine engine, AMap<AString, ACell> input) {
		return engine.jobs().invokeOperation(
			"v/ops/sonnylabs/scan", input, RequestContext.of(CALLER));
	}

	private static void storeSecret(Engine engine, AString owner, String name, String value) {
		User user = engine.getVenueState().users().ensure(owner);
		user.secrets().store(name, value, SecretStore.keys(engine.getKeyPair()));
	}

	private static final class FakeSonny implements AutoCloseable {
		final HttpServer server;
		final int status;
		final String response;
		final AtomicReference<String> authorization = new AtomicReference<>();
		final AtomicReference<String> idempotencyKey = new AtomicReference<>();
		final AtomicReference<String> apiVersion = new AtomicReference<>();
		final AtomicReference<String> requestBody = new AtomicReference<>();
		final AtomicReference<String> path = new AtomicReference<>();
		volatile int requests;

		private FakeSonny(int status, String response) throws IOException {
			this.status = status;
			this.response = response;
			this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/v1/scans", this::handle);
			server.start();
		}

		static FakeSonny success() throws IOException {
			return new FakeSonny(200, "{\"id\":\"scan_test\",\"created\":\"2026-08-26T09:00:00Z\",\"kind\":\"content\","
				+ "\"surface\":\"user_message\",\"findings\":[{\"detector\":\"prompt_injection\"}],"
				+ "\"decision\":{\"action\":\"blocked\",\"reason\":\"rule_match\"},"
				+ "\"content_stored\":false}");
		}

		static FakeSonny problem(int status, String response) throws IOException {
			return new FakeSonny(status, response);
		}

		String baseUrl() {
			return "http://localhost:" + server.getAddress().getPort();
		}

		private void handle(HttpExchange exchange) throws IOException {
			requests++;
			authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
			idempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
			apiVersion.set(exchange.getRequestHeaders().getFirst("Sonny-Api-Version"));
			requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			path.set(exchange.getRequestURI().getPath());
			byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type",
				status >= 400 ? "application/problem+json" : "application/json");
			exchange.getResponseHeaders().set("X-Request-Id", "req-test-1");
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		}

		@Override
		public void close() {
			server.stop(0);
		}
	}
}
