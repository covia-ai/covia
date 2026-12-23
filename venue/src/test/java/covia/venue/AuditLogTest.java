package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import convex.auth.jwt.JWT;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AESGCM;
import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.IntegrityException;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.venue.auth.VenueAuthenticator;
import covia.venue.server.RequestLog;
import covia.venue.server.VenueServer;

/**
 * Logging of normal operational events is the operator's choice (covia#538):
 * a venue records its audit trail and access log only when its config says
 * so, every request gets an id either way, and nothing it logs ever carries a
 * credential, a secret value or an email.
 */
@Isolated("captures the covia, AUDIT and ACCESS loggers process-wide")
public class AuditLogTest {

	private static final String[] CAPTURED = {Audit.LOGGER, RequestLog.LOGGER, "covia"};

	private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
	private final Map<String, Level> savedLevels = new java.util.HashMap<>();
	private final Map<String, Boolean> savedAdditivity = new java.util.HashMap<>();

	@BeforeEach
	void capture() {
		captured.start();
		for (String name : CAPTURED) {
			Logger l = (Logger) LoggerFactory.getLogger(name);
			savedLevels.put(name, l.getLevel());
			savedAdditivity.put(name, l.isAdditive());
			// Everything, down to DEBUG, into the list only — none of it to the console.
			l.setLevel(Level.DEBUG);
			l.setAdditive(false);
			l.addAppender(captured);
		}
	}

	@AfterEach
	void release() {
		for (String name : CAPTURED) {
			Logger l = (Logger) LoggerFactory.getLogger(name);
			l.detachAppender(captured);
			l.setLevel(savedLevels.get(name));
			l.setAdditive(savedAdditivity.get(name));
		}
		captured.stop();
	}

	private static VenueServer launch(String hostname, boolean logging) {
		return VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory",
			Config.HOSTNAME, Strings.create(hostname),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.RATE_LIMIT, Maps.of(Config.ENABLED, false),
			Config.LOGGING, logging
				? Maps.of(Config.AUDIT, true, Config.ACCESS, true)
				: Maps.empty()));
	}

	private static String token(AKeyPair key, AString venueDID) {
		String did = UCAN.toDIDKey(key.getAccountKey()).toString();
		long now = System.currentTimeMillis() / 1000;
		return JWT.signPublic(Maps.of(
			JWT.SUB, did, JWT.ISS, did, JWT.AUD, venueDID,
			JWT.IAT, CVMLong.create(now), JWT.EXP, CVMLong.create(now + 300)), key).toString();
	}

	private static HttpResponse<String> get(VenueServer server, String pathAndQuery, String bearer,
			String requestId) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(
				URI.create("http://127.0.0.1:" + server.port() + pathAndQuery))
			.timeout(Duration.ofSeconds(10)).GET();
		if (bearer != null) b.header("Authorization", "Bearer " + bearer);
		if (requestId != null) b.header(RequestLog.HEADER, requestId);
		return TestHTTP.CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static Map<String, String> kv(ILoggingEvent e) {
		List<KeyValuePair> pairs = e.getKeyValuePairs();
		if (pairs == null) return Map.of();
		return pairs.stream().collect(Collectors.toMap(p -> p.key, p -> String.valueOf(p.value), (a, b) -> b));
	}

	/** Events on one logger from one venue. */
	private List<Map<String, String>> events(String logger, String venue) {
		List<Map<String, String>> out = new ArrayList<>();
		for (ILoggingEvent e : List.copyOf(captured.list)) {
			if (!logger.equals(e.getLoggerName())) continue;
			Map<String, String> m = kv(e);
			if (venue.equals(m.get(Audit.K_VENUE))) out.add(m);
		}
		return out;
	}

	/** Every character of everything captured: message, key-values, MDC and throwable text. */
	private String allLogText() {
		StringBuilder sb = new StringBuilder();
		for (ILoggingEvent e : List.copyOf(captured.list)) {
			sb.append(e.getFormattedMessage()).append(' ').append(kv(e)).append(' ')
				.append(e.getMDCPropertyMap()).append('\n');
			if (e.getThrowableProxy() != null) sb.append(e.getThrowableProxy().getMessage()).append('\n');
		}
		return sb.toString();
	}

	/** An event of a request under admin/sudo names the user it acts as, and the delegate who is present. */
	@Test
	public void aRequestUnderSudoNamesTheDelegateToo() {
		String venue = "audit-sudo.example";
		Audit audit = new Audit(true, venue);
		AKeyPair aliceKey = AKeyPair.generate(), bobKey = AKeyPair.generate();
		AString alice = UCAN.toDIDKey(aliceKey.getAccountKey()), bob = UCAN.toDIDKey(bobKey.getAccountKey());
		UCAN sudo = UCAN.create(aliceKey, bobKey.getAccountKey(), System.currentTimeMillis() / 1000 + 300,
			convex.core.data.Vectors.of(convex.auth.ucan.Capability.create(alice, covia.api.Abilities.ADMIN_SUDO)),
			convex.core.data.Vectors.empty());
		RequestContext delegate = TestEngine.ENGINE.sudoContext(
			RequestContext.of(bob).withProofs(convex.core.data.Vectors.of(sudo.toMap())), alice);

		audit.event(Audit.SECRET_WRITE, delegate, Audit.K_NAME, "KEY");
		audit.event(Audit.SECRET_WRITE, RequestContext.of(alice), Audit.K_NAME, "KEY");
		List<Map<String, String>> events = events(Audit.LOGGER, venue);
		assertEquals(alice.toString(), events.get(0).get(Audit.K_DID));
		assertEquals(bob.toString(), events.get(0).get(Audit.K_ORIGIN));
		assertEquals(alice.toString(), events.get(1).get(Audit.K_DID));
		assertFalse(events.get(1).containsKey(Audit.K_ORIGIN), "the user in person needs no second name");
	}

	/** A callable's call acts as its issuer, so its events name the callable and who called it. */
	@Test
	public void aCallThroughACallableNamesWhoCalled() {
		String venue = "audit-callable.example";
		Audit audit = new Audit(true, venue);
		Engine engine = TestEngine.ENGINE;
		AString alice = UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), bob = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		Job made = engine.jobs().invokeOperation("v/ops/callable/create", Maps.of(Fields.NAME, "open",
			Fields.OPERATION, "v/ops/secret/set", Fields.CAPS, covia.lattice.Caps.UNRESTRICTED), RequestContext.of(alice));
		made.awaitResult(10_000);
		RequestContext call = engine.callContext(RequestContext.of(bob),
			((covia.adapter.callable.CallableAdapter) engine.getAdapter("callable")).callables()
				.callable(alice, Strings.create("open")).reference());

		audit.event(Audit.SECRET_WRITE, call, Audit.K_NAME, "KEY");
		audit.event(Audit.SECRET_WRITE, RequestContext.of(alice), Audit.K_NAME, "KEY");
		List<Map<String, String>> events = events(Audit.LOGGER, venue);
		assertEquals(alice.toString(), events.get(0).get(Audit.K_DID));
		assertEquals(Vectors.of(Maps.of(Fields.CALLABLE, alice + "/x/callable/open", Fields.CALLER, bob)),
			convex.core.util.JSON.parse(events.get(0).get(Audit.K_CALLED_THROUGH)));
		assertFalse(events.get(1).containsKey(Audit.K_CALLED_THROUGH), "the issuer's own request came through none");
	}

	@Test
	public void offByDefaultButEveryRequestGetsAnId() throws Exception {
		String venue = "audit-off.example";
		VenueServer server = launch(venue, false);
		try {
			HttpResponse<String> r = get(server, "/api/v1/status", "not.a.jwt", null);
			assertEquals(401, r.statusCode());
			assertTrue(r.headers().firstValue(RequestLog.HEADER).isPresent(), "a request id is returned regardless");
			assertTrue(events(Audit.LOGGER, venue).isEmpty(), "no audit trail unless the operator asks for one");
			assertTrue(events(RequestLog.LOGGER, venue).isEmpty(), "no access log unless the operator asks for one");
		} finally {
			server.close();
		}
	}

	@Test
	public void auditAndAccessWhenEnabled() throws Exception {
		String venue = "audit-on.example";
		VenueServer server = launch(venue, true);
		try {
			AString venueDID = server.getEngine().getDIDString();

			// A refused credential: the reason from the authenticator, the client address.
			HttpResponse<String> refused = get(server, "/api/v1/status?secret=querystring-value", "not.a.jwt", null);
			assertEquals(401, refused.statusCode());
			String refusedId = refused.headers().firstValue(RequestLog.HEADER).orElseThrow();
			Map<String, String> failure = events(Audit.LOGGER, venue).stream()
				.filter(m -> Audit.AUTH_FAILURE.equals(m.get(Audit.K_EVENT))).findFirst().orElseThrow();
			assertTrue(failure.get(Audit.K_REASON).startsWith(VenueAuthenticator.TOKEN_REJECTED_PREFIX), failure.toString());
			assertEquals("127.0.0.1", failure.get(Audit.K_IP));
			assertEquals(refusedId, failure.get(Audit.K_REQUEST_ID), "the audit line carries the id the client was given");

			// The access line: path without the query string, status, the same id.
			Map<String, String> line = events(RequestLog.LOGGER, venue).stream()
				.filter(m -> refusedId.equals(m.get(RequestLog.MDC_KEY))).findFirst().orElseThrow();
			assertEquals("/api/v1/status", line.get("path"));
			assertEquals("401", line.get("status"));
			assertNotNull(line.get("ms"));

			// An accepted credential, then a secret written with it.
			AKeyPair key = AKeyPair.generate();
			String jwt = token(key, venueDID);
			String did = UCAN.toDIDKey(key.getAccountKey()).toString();
			VenueHTTP client = VenueHTTP.create(URI.create("http://127.0.0.1:" + server.port()), VenueAuth.bearer(jwt));
			client.setTimeout(5000);
			String secretValue = "sk-audit-test-" + System.nanoTime();
			Job set = client.invokeAndWait(Strings.create("v/ops/secret/set"),
				Maps.of(Fields.NAME, "AUDITED", Strings.create("value"), secretValue));
			assertEquals(Status.COMPLETE, set.getStatus(), String.valueOf(set.getErrorMessage()));

			assertTrue(events(Audit.LOGGER, venue).stream().anyMatch(m -> Audit.AUTH_SUCCESS.equals(m.get(Audit.K_EVENT))
				&& did.equals(m.get(Audit.K_DID))), "the sign-in is recorded with its DID");
			Map<String, String> write = events(Audit.LOGGER, venue).stream()
				.filter(m -> Audit.SECRET_WRITE.equals(m.get(Audit.K_EVENT))).findFirst().orElseThrow();
			assertEquals("AUDITED", write.get(Audit.K_NAME));

			long jobsBefore = server.getEngine().jobs().getJobs(RequestContext.of(Strings.create(did))).count();
			HttpRequest extract = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/v1/run"))
				.header("Authorization", "Bearer " + jwt).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("{\"operation\":\"v/ops/secret/extract\",\"input\":{\"name\":\"AUDITED\"}}"))
				.build();
			HttpResponse<String> extracted = TestHTTP.CLIENT.send(extract, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, extracted.statusCode(), extracted.body());
			assertTrue(extracted.body().contains(secretValue));
			assertEquals("private, no-store", extracted.headers().firstValue("Cache-Control").orElseThrow());
			assertEquals(jobsBefore, server.getEngine().jobs().getJobs(RequestContext.of(Strings.create(did))).count());
			assertTrue(events(Audit.LOGGER, venue).stream().anyMatch(m -> Audit.SECRET_EXTRACT.equals(m.get(Audit.K_EVENT))
				&& Audit.OK.equals(m.get(Audit.K_OUTCOME)) && "AUDITED".equals(m.get(Audit.K_NAME))));
			Job refusedExtract = client.invokeAndWait(Strings.create("v/ops/secret/extract"), Maps.of(Fields.NAME, "AUDITED"));
			assertEquals(Status.FAILED, refusedExtract.getStatus());
			assertTrue(events(Audit.LOGGER, venue).stream().anyMatch(m -> Audit.SECRET_EXTRACT.equals(m.get(Audit.K_EVENT))
				&& Audit.FAILED.equals(m.get(Audit.K_OUTCOME))));
			assertFalse(server.getEngine().jobs().getJobs(RequestContext.of(Strings.create(did))).toString().contains(secretValue));
			client.invokeAndWait(Strings.create("v/ops/secret/delete"), Maps.of(Fields.NAME, "AUDITED"));
			assertTrue(events(Audit.LOGGER, venue).stream().anyMatch(m -> Audit.SECRET_DELETE.equals(m.get(Audit.K_EVENT))));

			// Redaction: nothing the venue logged, at any level, holds a credential,
			// a secret value, or a query string.
			String everything = allLogText();
			assertFalse(everything.contains(jwt), "no bearer token in any log line");
			assertFalse(everything.contains(secretValue), "no secret value in any log line");
			assertFalse(everything.contains("querystring-value"), "no query string in any log line");
		} finally {
			server.close();
		}
	}

	@Test
	public void aRefusedWebSocketIsARequestLikeAnyOther() throws Exception {
		String venue = "audit-socket.example";
		VenueServer server = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory", Config.HOSTNAME, venue,
			Config.LOGGING, Maps.of(Config.ACCESS, true)), List.of(routes ->
				routes.ws("/ws/mine", ws -> {}, covia.venue.server.VenueRouteFeature.AUTHENTICATED_IDENTITY)));
		HttpResponse<String> refused;
		try {
			refused = TestHTTP.CLIENT.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/ws/mine"))
				.header("Sec-WebSocket-Version", "13").build(), HttpResponse.BodyHandlers.ofString());
			assertEquals(401, refused.statusCode());
		} finally {
			server.close(); // after which nothing is still being handled
		}
		String id = refused.headers().firstValue(RequestLog.HEADER).orElseThrow();
		List<Map<String, String>> lines = events(RequestLog.LOGGER, venue).stream()
			.filter(m -> id.equals(m.get(RequestLog.MDC_KEY))).toList();
		assertEquals(1, lines.size(), "one line for the request");
		assertEquals("/ws/mine", lines.get(0).get("path"));
		assertEquals("401", lines.get(0).get("status"));
	}

	@Test
	public void inboundRequestIdOnlyFromATrustedProxyAndOnlyWhenPlain() throws Exception {
		VenueServer direct = launch("rid-direct.example", false);
		try {
			String id = get(direct, "/api/v1/status", null, "client-chosen").headers()
				.firstValue(RequestLog.HEADER).orElseThrow();
			assertNotEquals("client-chosen", id, "a client cannot choose the id without a trusted proxy");
		} finally {
			direct.close();
		}
		VenueServer proxied = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory", Config.HOSTNAME, Strings.create("rid-proxied.example"),
			Config.TRUSTED_PROXIES, Vectors.of(Strings.create(TrustedProxies.LOOPBACK))));
		try {
			assertEquals("edge-1234", get(proxied, "/api/v1/status", null, "edge-1234").headers()
				.firstValue(RequestLog.HEADER).orElseThrow(), "the trusted proxy's id is kept");
			assertNotEquals("bad id\nINFO forged", get(proxied, "/api/v1/status", null, "bad id INFO forged").headers()
				.firstValue(RequestLog.HEADER).orElseThrow(), "an id that is not a plain token is replaced");
		} finally {
			proxied.close();
		}
	}

	/**
	 * A version 1 secret read, migrated by a write and read again, and a secret
	 * no key of the venue opens: nothing logged on the way holds a value or
	 * any key material (#535).
	 */
	@Test
	public void secretKeyVersionsLogNoValueOrKeyMaterial() {
		Engine engine = TestEngine.ENGINE;
		AString did = TestEngine.uniqueDID("secret-key-versions");
		User user = engine.getVenueState().users().ensure(did);
		RequestContext ctx = RequestContext.of(did);
		AKeyPair kp = engine.getKeyPair();
		SecretStore.Keys keys = SecretStore.keys(kp);
		String v1Value = "sk-v1-" + System.nanoTime();
		String v2Value = "sk-v2-" + System.nanoTime();

		// Written as a venue did before key versions existed: no keyVersion.
		user.secrets().path(Strings.create("MIGRATING")).set(Maps.of(
			Strings.create("encrypted"), Blob.wrap(AESGCM.encrypt(keys.forVersion(SecretStore.KEY_VERSION_1),
				v1Value.getBytes(StandardCharsets.UTF_8))),
			Fields.UPDATED, CVMLong.create(1000L)));
		assertEquals(v1Value, engine.resolveSecret("MIGRATING", ctx));
		engine.jobs().invokeOperation("v/ops/secret/set", Maps.of(
			Fields.NAME, "MIGRATING", Fields.VALUE, v2Value, Fields.OVERWRITE, true), ctx).awaitResult(5000);
		assertEquals(v2Value, engine.resolveSecret("MIGRATING", ctx));

		user.secrets().store("FOREIGN", v2Value, SecretStore.keys(AKeyPair.generate()));
		IntegrityException failed = assertThrows(IntegrityException.class, () -> engine.resolveSecret("FOREIGN", ctx));
		assertEquals(Engine.SECRET_INTEGRITY + "FOREIGN", failed.getMessage());
		assertNotNull(failed.getCause(), "the refusal carries what failed the check");
		assertEquals(1, List.copyOf(captured.list).stream().filter(e -> e.getLevel() == Level.ERROR
			&& IntegrityException.class.getName().equals(e.getLoggerName())
			&& e.getFormattedMessage().contains(ctx.getUserDID().toString())).count(),
			"the integrity failure is logged once, naming whose secret it is");

		String everything = allLogText();
		assertFalse(everything.contains(v1Value), "no version 1 value in any log line");
		assertFalse(everything.contains(v2Value), "no version 2 value in any log line");
		for (byte[] material : new byte[][] { kp.getSeed().getBytes(),
				keys.forVersion(SecretStore.KEY_VERSION_1), keys.forVersion(SecretStore.KEY_VERSION_2) }) {
			assertFalse(everything.toLowerCase().contains(Blob.wrap(material).toHexString()),
				"no key material in any log line");
		}
	}

	@Test
	public void loggingConfigIsValidated() {
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.STRICT_CONFIG, true, Config.LOGGING, Maps.of(Strings.create("everything"), true))));
		assertThrows(ConfigurationException.class, () -> new Config(Maps.of(
			Config.LOGGING, Maps.of(Config.AUDIT, Strings.create("yes")))));
		assertThrows(ConfigurationException.class, () -> Config.validateServerConfig(Maps.of(
			Config.OPERATIONS, Maps.of(Config.LOG_FORMAT, Strings.create("xml")),
			Config.VENUES, Vectors.of(Maps.empty()))));
		assertFalse(new Config(Maps.empty()).isAuditLogging());
		assertFalse(new Config(Maps.empty()).isAccessLogging());
	}
}
