package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.venue.server.VenueServer;

/**
 * #148 — the public read-only capability scope, end to end through the HTTP
 * auth layer.
 *
 * <p>Verifies the three properties of the secure-by-default public profile:
 * <ol>
 *   <li>an unauthenticated (public) caller may <b>read</b> but may not
 *       <b>mutate</b> or look up arbitrary operations through <b>invoke</b>;
 *       bound read tools still need only their resource permissions;</li>
 *   <li>authenticating (with no token attenuation) lifts the scope;</li>
 *   <li>an operator can opt out via {@code auth.public.caps = "unrestricted"}.</li>
 * </ol>
 *
 * <p>The shared {@link TestServer} runs unrestricted (its functional tests
 * invoke as the public caller); this class launches its own venues to exercise
 * the scope itself.</p>
 */
@TestInstance(Lifecycle.PER_CLASS)
public class PublicScopeTest {

	private static final AString OP_WRITE = Strings.create("v/ops/covia/write");
	private static final AString OP_READ  = Strings.create("v/ops/covia/read");
	private static final AString OP_SHOW_CONFIG = Strings.create("v/ops/venue/show-config");
	private static final AString OP_ECHO  = Strings.create("v/test/ops/echo");

	/** Venue with the secure read-only public default (auth.public.caps absent). */
	private VenueServer secureServer;
	private String secureBase;
	/** The shared TestServer runs unrestricted public — reuse it for the operator
	 *  opt-out case rather than launching a second venue. */
	private final String openBase = TestServer.BASE_URL;
	/** A custom public scope naming one private target and allowing only asset creation locally. */
	private static final String PRIVATE_TARGET = "did:example:private-owner/w/internal-ledger";
	private VenueServer customServer;
	private String customBase;

	@BeforeAll
	public void setup() {
		secureServer = VenueServer.launch(Maps.of(
			Strings.create("port"), 0, // ephemeral
			Config.STORE, "memory",
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.AUTH, Maps.of(
				Config.PUBLIC, Maps.of(Config.ENABLED, true)))); // default → read-only
		secureBase = "http://localhost:" + secureServer.port();
		customServer = VenueServer.launch(Maps.of(Config.PORT, 0, Config.STORE, "memory",
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, true, "caps",
				Vectors.of(Maps.of("with", PRIVATE_TARGET, "can", "data/read"),
					Maps.of("with", "a/", "can", "asset/store"))))));
		customBase = "http://localhost:" + customServer.port();
	}

	@AfterAll
	public void teardown() {
		if (secureServer != null) try { secureServer.close(); } catch (Exception ignored) {}
		if (customServer != null) try { customServer.close(); } catch (Exception ignored) {}
	}

	private static java.net.http.HttpResponse<String> get(String url) throws Exception {
		return TestHTTP.CLIENT.send(java.net.http.HttpRequest.newBuilder(URI.create(url)).build(),
			java.net.http.HttpResponse.BodyHandlers.ofString());
	}

	private static VenueHTTP anon(String base) {
		VenueHTTP c = VenueHTTP.create(URI.create(base));
		c.setTimeout(5000);
		return c;
	}

	/**
	 * An authenticated client whose caller carries no attenuation scope. The
	 * UCAN is audienced to THIS venue (so it passes audience validation — a real
	 * bearer must be intended for the venue it is presented to). Presented proofs
	 * are additive grants, never a subtractive scope, so the session runs
	 * unrestricted; identity authenticates as the issuer DID.
	 */
	private static VenueHTTP authed(VenueServer server) {
		AKeyPair kp = AKeyPair.generate();
		long exp = (System.currentTimeMillis() / 1000) + 3600;
		// Audience = THIS venue (its account key's DID), so the token passes
		// audience validation; the bearer authenticates identity, not a scope.
		UCAN token = UCAN.create(kp, server.getEngine().getAccountKey(), exp,
			Vectors.empty(), Vectors.empty());
		String jwt = token.toJWT(kp).toString();
		VenueHTTP c = VenueHTTP.create(URI.create("http://localhost:" + server.port()), VenueAuth.bearer(jwt));
		c.setTimeout(5000);
		return c;
	}

	private static String causeChain(Throwable t) {
		StringBuilder sb = new StringBuilder();
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c.getMessage() != null) sb.append(c.getMessage()).append(" | ");
		}
		return sb.toString();
	}

	// ===================== secure read-only default =====================

	/**
	 * The status of the Job an anonymous caller invokes on the secure venue, from
	 * the record the invoke returns once the Job has finished. A denial fails the
	 * Job, and the read-only scope does not let its caller poll it, so the invoke
	 * waits for the outcome.
	 */
	private AString anonymousOutcome(AString op, convex.core.data.ACell input) throws Exception {
		String body = convex.core.util.JSON.toString(Maps.of("operation", op, "input", input, "wait", true));
		var response = TestHTTP.CLIENT.send(java.net.http.HttpRequest.newBuilder(URI.create(secureBase + "/api/v1/invoke"))
				.header("Content-Type", "application/json")
				.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
			java.net.http.HttpResponse.BodyHandlers.ofString());
		return convex.core.lang.RT.ensureString(convex.core.lang.RT.getIn(
			convex.core.util.JSON.parse(response.body()), covia.api.Fields.STATUS));
	}

	@Test
	public void anonymousMutationDeniedByDefault() throws Exception {
		assertEquals(Status.FAILED, anonymousOutcome(OP_WRITE, Maps.of(
			Strings.create("path"), Strings.create("w/x"),
			Strings.create("value"), Strings.create("nope"))));
	}

	@Test
	public void anonymousInvokeDeniedByDefault() throws Exception {
		// The read-only scope does not grant arbitrary-operation invocation,
		// even for an otherwise-harmless echo.
		assertEquals(Status.FAILED, anonymousOutcome(OP_ECHO, Maps.of(Strings.create("hi"), Strings.create("there"))));
	}

	@Test
	public void anonymousReadAllowedByDefault() throws Exception {
		assertEquals(Status.FAILED, anonymousOutcome(OP_READ, Maps.of(Strings.create("path"), Strings.create("w/x"))));
		assertEquals(200, get(secureBase + "/api/v1/values/read?path=w/x").statusCode(),
			"the direct read endpoint needs only resource authority");
	}

	/** Anonymous callers share an account, so each finds its own job by the id it was given. */
	@Test
	public void anonymousJobIsReadByItsIdAndNotListed() throws Exception {
		String id = anonymousJob(secureBase);
		var job = get(secureBase + "/api/v1/jobs/" + id);
		assertEquals(200, job.statusCode(), job.body());
		assertEquals(Status.FAILED, convex.core.lang.RT.getIn(convex.core.util.JSON.parse(job.body()), covia.api.Fields.STATUS));
		assertEquals(200, get(secureBase + "/api/v1/values/read?path=j/" + id).statusCode());

		assertEquals(403, get(secureBase + "/api/v1/jobs").statusCode());
		for (String route : new String[] {"read", "list", "slice", "count", "aggregate", "inspect"}) {
			assertEquals(403, get(secureBase + "/api/v1/values/" + route + "?path=j").statusCode(), route);
		}

		// The operator's own scope decides: one that leaves the jobs out opens none
		assertEquals(403, get(customBase + "/api/v1/jobs/" + anonymousJob(customBase)).statusCode());
	}

	/** The id of a finished job an anonymous caller invoked. */
	private static String anonymousJob(String base) throws Exception {
		String body = convex.core.util.JSON.toString(Maps.of("operation", OP_ECHO, "input", Maps.of("hi", "there"), "wait", true));
		var response = TestHTTP.CLIENT.send(java.net.http.HttpRequest.newBuilder(URI.create(base + "/api/v1/invoke"))
				.header("Content-Type", "application/json")
				.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
			java.net.http.HttpResponse.BodyHandlers.ofString());
		return convex.core.lang.RT.getIn(convex.core.util.JSON.parse(response.body()), covia.api.Fields.ID).toString();
	}

	@Test
	public void anonymousShowConfigAllowedByDefault() throws Exception {
		assertEquals(Status.FAILED, anonymousOutcome(OP_SHOW_CONFIG, Maps.empty()));
		Engine engine = secureServer.getEngine();
		var result = engine.jobs().runToolOperation(OP_SHOW_CONFIG, Maps.empty(),
			engine.context(engine.publicPrincipal())).join();
		assertEquals(engine.getDIDString(), convex.core.lang.RT.getIn(result, "venue", "did"));
		assertNotNull(convex.core.lang.RT.getIn(result, "notice"));
	}

	@Test
	public void anonymousAssetRegistrationDeniedByDefault() throws Exception {
		// covia#360 — POST /api/v1/assets (registerAsset) bypassed the capability
		// check entirely, so an anonymous caller could register asset metadata
		// under the nominally read-only default. It must require asset/store,
		// same as the asset:store operation (AssetAdapter.handleStore).
		VenueHTTP pub = anon(secureBase);
		ExecutionException ex = assertThrows(ExecutionException.class, () ->
			pub.addAsset(Maps.of(Strings.create("name"), Strings.create("probe")))
				.get(5, TimeUnit.SECONDS));
		assertTrue(causeChain(ex).contains("403") || causeChain(ex).contains("Not authorised"),
			"anonymous asset registration must be denied, got: " + causeChain(ex));
	}

	@Test
	public void authenticatedMutationAllowed() throws Exception {
		VenueHTTP client = authed(secureServer);
		Job job = client.invokeAndWait(OP_WRITE, Maps.of(
			Strings.create("path"), Strings.create("w/x"),
			Strings.create("value"), Strings.create("ok")));
		assertEquals(Status.COMPLETE, job.getStatus(),
			"an authenticated caller with no attenuation writes freely");
	}

	// ========================= operator opt-out =========================
	@Test
	public void publicStatusDoesNotDiscloseCustomCapabilityTargets() throws Exception {
		var response = get(customBase + "/api/v1/status");
		assertEquals(200, response.statusCode());
		assertEquals(Strings.create("custom"), convex.core.lang.RT.getIn(
			convex.core.util.JSON.parse(response.body()), "access", "publicCaps"));
		assertTrue(!response.body().contains(PRIVATE_TARGET));
		Engine custom = customServer.getEngine();
		var shown = custom.jobs().invokeInternal(OP_SHOW_CONFIG.toString(), Maps.empty(),
			custom.venueContext()).get(5, TimeUnit.SECONDS);
		assertEquals(Strings.create("custom"), convex.core.lang.RT.getIn(shown, "access", "publicCaps"));
		assertTrue(!shown.toString().contains(PRIVATE_TARGET));
	}

	@Test
	public void publicSecretNamesNeedTheSameReadAsSecretList() throws Exception {
		// The operator provisions a shared key in the public store; this public
		// scope grants no read of s/, so neither job-free read may name it.
		Engine custom = customServer.getEngine();
		custom.getVenueState().users().ensure(custom.publicPrincipal())
			.secrets().store("OPERATOR_SHARED_KEY", "value", SecretStore.keys(custom.getKeyPair()));

		var values = get(customBase + "/api/v1/values/list?path=s");
		assertEquals(403, values.statusCode(), values.body());
		var secrets = get(customBase + "/api/v1/secrets");
		assertEquals(403, secrets.statusCode(), secrets.body());
		assertTrue(!secrets.body().contains("OPERATOR_SHARED_KEY"), secrets.body());

		// Under the read-only default the public store is readable, by both routes alike.
		Engine secure = secureServer.getEngine();
		secure.getVenueState().users().ensure(secure.publicPrincipal())
			.secrets().store("OPERATOR_SHARED_KEY", "value", SecretStore.keys(secure.getKeyPair()));
		var listed = get(secureBase + "/api/v1/secrets");
		assertEquals(200, listed.statusCode(), listed.body());
		assertEquals(Vectors.of(Strings.create("OPERATOR_SHARED_KEY")),
			convex.core.lang.RT.getIn(convex.core.util.JSON.parse(listed.body()), "items"));
	}

	@Test
	public void publicModeReflectsEffectivePolicy() {
		Object[] policies = {null, "unrestricted", Vectors.empty()};
		String[] modes = {"read-only", "unrestricted", "custom"};
		for (int i = 0; i < policies.length; i++) {
			Engine engine = Engine.createTemp(Maps.of(Config.AUTH,
				Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, true, "caps", policies[i]))));
			try { assertEquals(Strings.create(modes[i]), engine.getAuth().getPublicCapsMode()); }
			finally { engine.close(); }
		}
		Engine disabled = Engine.createTemp(Maps.of(Config.AUTH,
			Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, false, "caps", "unrestricted"))));
		try { assertEquals(Strings.create("disabled"), disabled.getAuth().getPublicCapsMode()); }
		finally { disabled.close(); }
	}

	@Test
	public void unrestrictedConfigAllowsAnonymousMutation() throws Exception {
		VenueHTTP pub = anon(openBase);
		Job job = pub.invokeAndWait(OP_WRITE, Maps.of(
			Strings.create("path"), Strings.create("w/x"),
			Strings.create("value"), Strings.create("ok")));
		assertEquals(Status.COMPLETE, job.getStatus(),
			"auth.public.caps=unrestricted re-opens public mutation");
	}

	@Test
	public void unrestrictedConfigAllowsAnonymousAssetRegistration() throws Exception {
		VenueHTTP pub = anon(openBase);
		Hash id = pub.addAsset(Maps.of(Strings.create("name"), Strings.create("probe")))
			.get(5, TimeUnit.SECONDS);
		assertNotNull(id, "auth.public.caps=unrestricted re-opens anonymous asset registration");
	}

	@Test
	public void assetCollectionScopeAllowsRestRegistration() throws Exception {
		Hash id = anon(customBase).addAsset(Maps.of("name", "collection-scoped registration"))
			.get(5, TimeUnit.SECONDS);
		assertNotNull(id, "REST registration accepts the same a/ grant as asset:store and asset:pin");
	}
}
