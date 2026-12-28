package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.jwt.JWT;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.ResponseException;
import covia.grid.Job;
import covia.grid.auth.VenueAuth;
import covia.grid.client.VenueHTTP;
import covia.venue.auth.VenueAuthenticator;
import covia.venue.server.VenueServer;

/** End-to-end authentication and rotation for venue-managed named users (#296). */
@TestInstance(Lifecycle.PER_CLASS)
public class NamedUserAuthTest {

	private static final AString OP_ECHO = Strings.create("v/test/ops/echo");

	private VenueServer server;
	private AKeyPair aliceKey;
	private AKeyPair bobKey;
	private AKeyPair rotationKey;
	private AString aliceKeyDID;
	private AString bobKeyDID;
	private AString rotationKeyDID;
	private AString aliceDID;
	private AString bobDID;
	private AString rotationDID;
	/** Two of the keys of {@code managed}, an account an administrator looks after. */
	private AString managedKeyA;
	private AString managedKeyB;
	private AString managedDID;

	@BeforeAll
	void setup() {
		aliceKey = AKeyPair.generate();
		bobKey = AKeyPair.generate();
		rotationKey = AKeyPair.generate();
		aliceKeyDID = UCAN.toDIDKey(aliceKey.getAccountKey());
		bobKeyDID = UCAN.toDIDKey(bobKey.getAccountKey());
		rotationKeyDID = UCAN.toDIDKey(rotationKey.getAccountKey());
		managedKeyA = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		managedKeyB = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		server = VenueServer.launch(Maps.of(
			Config.PORT, 0, Config.STORE, "memory",
			Config.HOSTNAME, "named-auth.example",
			Config.AUTH, Maps.of(
				Config.PUBLIC, Maps.of(Config.ENABLED, false)),
			Config.USERS, Maps.of(
				Config.AUTO_CREATE, false,
				Config.BOOTSTRAP, Maps.of(
					"alice", Maps.of(Fields.AUTHENTICATION_KEYS, Vectors.of(aliceKeyDID)),
					"bob", Maps.of(Fields.AUTHENTICATION_KEYS, Vectors.of(bobKeyDID)),
					"rotation", Maps.of(
						Fields.AUTHENTICATION_KEYS, Vectors.of(rotationKeyDID)),
					"managed", Maps.of(
						Fields.AUTHENTICATION_KEYS, Vectors.of(managedKeyA, managedKeyB))))));
		aliceDID = server.getEngine().managedUserDID(Strings.create("alice"));
		bobDID = server.getEngine().managedUserDID(Strings.create("bob"));
		rotationDID = server.getEngine().managedUserDID(Strings.create("rotation"));
		managedDID = server.getEngine().managedUserDID(Strings.create("managed"));
	}

	/** An administrator holding a venue-issued grant of {@code ability} on the venue's users. */
	private RequestContext administrator(String ability) {
		Engine engine = server.getEngine();
		AKeyPair key = AKeyPair.generate();
		AString did = UCAN.toDIDKey(key.getAccountKey());
		engine.getVenueState().users().create(did);
		AString proof = UCAN.create(engine.getKeyPair(), key.getAccountKey(),
			engine.currentTimestamp().longValue() / 1000 + 3600,
			Vectors.of(convex.auth.ucan.Capability.create(
				Strings.create(engine.getDIDString() + "/users"), Strings.create(ability))),
			Vectors.empty()).toJWT(engine.getKeyPair());
		return engine.withTransportGrants(RequestContext.of(did), Vectors.of(proof));
	}

	private void keyOp(String op, AString key, RequestContext ctx) throws Exception {
		server.getEngine().jobs().invokeInternal(op, Maps.of(Fields.DID, managedDID, Fields.KEY, key), ctx)
			.get(5, TimeUnit.SECONDS);
	}

	private void refused(String op, AString key, RequestContext ctx) {
		ExecutionException denied = assertThrows(ExecutionException.class, () -> keyOp(op, key, ctx));
		assertInstanceOf(AuthException.class, denied.getCause(), op);
	}

	/**
	 * Revoking another account's sign-in key and adding one are separate rights:
	 * revoking protects the account, while adding a key lets its holder sign in
	 * as the account.
	 */
	@Test
	void revokingAnotherAccountsKeyIsApartFromAddingOne() throws Exception {
		Engine engine = server.getEngine();
		AString added = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		RequestContext adder = administrator("admin/user/authentication-add");
		refused("v/ops/user/authentication-revoke", managedKeyA, adder);
		keyOp("v/ops/user/authentication-add", added, adder);
		assertTrue(engine.getAuth().isAuthenticationKeyActive(Strings.create("managed"), added));

		RequestContext revoker = administrator("admin/user/authentication-revoke");
		refused("v/ops/user/authentication-add", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), revoker);
		keyOp("v/ops/user/authentication-revoke", managedKeyA, revoker);
		assertFalse(engine.getAuth().isAuthenticationKeyActive(Strings.create("managed"), managedKeyA));

		// The former combined ability grants neither
		RequestContext former = administrator("admin/user/authentication-manage");
		refused("v/ops/user/authentication-add", UCAN.toDIDKey(AKeyPair.generate().getAccountKey()), former);
		refused("v/ops/user/authentication-revoke", managedKeyB, former);
	}

	@AfterAll
	void close() {
		if (server != null) server.close();
	}

	@Test
	void aDuplicateBootstrapKeyRollsBackAllNamedAccounts() {
		try (var application = TestEngine.application()) {
			var spec = Maps.of(Fields.AUTHENTICATION_KEYS, Vectors.of(aliceKeyDID));
			Engine venue = application.mount(AKeyPair.generate(), Maps.of(
				Config.HOSTNAME, "named-auth.example",
				Config.USERS, Maps.of(Config.BOOTSTRAP, Maps.of("first", spec, "second", spec))));
			assertThrows(ConfigurationException.class, venue::prepare);
			for (String name : new String[] {"first", "second"}) {
				AString id = Strings.create(name);
				assertNull(venue.getVenueState().users().user(venue.managedUserDID(id)));
				assertNull(venue.getVenueState().managedUsers().get(id));
			}
		}
	}

	@Test
	void bootstrapCreatesNamedAccountsAndAuthenticatorRecords() {
		Engine engine = server.getEngine();
		assertNotNull(engine.getVenueState().users().user(aliceDID));
		assertEquals(aliceDID, engine.getAuth().getUser(Strings.create("alice")).get(Fields.DID));
		assertTrue(engine.getAuth().isAuthenticationKeyActive(
			Strings.create("alice"), aliceKeyDID));
	}

	@Test
	void concurrentUserFieldUpdatesDoNotReplaceEachOther() throws Exception {
		Auth auth = server.getEngine().getAuth();
		AString id = Strings.create("concurrent_" + System.nanoTime());
		AString did = server.getEngine().managedUserDID(id);
		AString retainedField = Strings.create("retainedField");
		auth.putUser(id, Maps.of(
			Fields.DID, did,
			retainedField, Strings.create("keep")));
		AString firstField = Strings.create("firstField");
		AString secondField = Strings.create("secondField");
		java.util.function.BiFunction<AString, AString, Void> update = (field, value) -> {
			auth.updateUser(id, current -> current.assoc(field, value));
			return null;
		};
		covia.test.Rendezvous.all(
			() -> update.apply(firstField, Strings.create("first")),
			() -> update.apply(secondField, Strings.create("second")));

		AMap<AString, ACell> record = auth.getUser(id);
		assertEquals(did, record.get(Fields.DID));
		assertEquals(Strings.create("keep"), record.get(retainedField),
			"field updates must preserve existing account/authentication data");
		assertEquals(Strings.create("first"), record.get(firstField));
		assertEquals(Strings.create("second"), record.get(secondField));
	}

	@Test
	void registeredKeyAuthenticatesAsStableNamedDid() throws Exception {
		AString value = Strings.create("registered-key-access");
		server.getEngine().jobs().invokeInternal("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/auth-subject-private", Fields.VALUE, value),
			RequestContext.of(aliceDID)).get(5, TimeUnit.SECONDS);
		VenueAuth auth = VenueAuth.namedKeyPair(aliceKey, aliceDID.toString());
		assertEquals(aliceDID.toString(), auth.getDID());
		Job read = client(auth).invokeAndWait(Strings.create("v/ops/covia/read"),
			Maps.of(Fields.PATH, "w/auth-subject-private"));
		assertEquals(value, RT.getIn(read.awaitResult(5000), Fields.VALUE),
			"a registered authentication key may access its mapped subject's workspace");
	}

	@Test
	void wrongKeySubjectIssuerAndAudienceAreRejected() {
		AString venueDID = server.getEngine().getDIDString();
		AKeyPair attacker = AKeyPair.generate();
		assertRejected(namedToken(attacker, aliceDID, aliceDID, venueDID));
		assertRejected(namedToken(aliceKey, bobDID, bobDID, venueDID));
		assertRejected(namedToken(aliceKey, aliceDID, bobDID, venueDID));
		assertRejected(namedToken(aliceKey, aliceDID, aliceDID,
			UCAN.toDIDKey(AKeyPair.generate().getAccountKey())));
		// Exercise the remote-DID verification boundary without making this unit
		// test depend on DNS, HTTPS, or the production did:web timeout.
		AString foreign = Strings.create("did:exampletest:foreign-user");
		server.getEngine().didVerifier().registerMethod("exampletest",
			(did, message, signature) -> false);
		assertRejected(namedToken(aliceKey, foreign, foreign, venueDID));

		// …and each refusal says why (covia#548) without saying whether the
		// named account exists: a stranger's key on a real user and on an
		// unknown one read the same, because the signature only proved
		// possession of the kid key, which anyone can mint (AUTH.md §11).
		String strangerKey = reason(namedToken(attacker, aliceDID, aliceDID, venueDID));
		assertTrue(strangerKey.startsWith(VenueAuthenticator.SELF_ISSUED_REJECTED_PREFIX), strangerKey);
		assertTrue(strangerKey.contains(VenueAuthenticator.Reason.KEY_NOT_ACTIVE + aliceDID), strangerKey);
		AString nobody = server.getEngine().managedUserDID(Strings.create("nobody"));
		assertEquals(strangerKey.replace(aliceDID.toString(), nobody.toString()),
			reason(namedToken(attacker, nobody, nobody, venueDID)),
			"an unknown user reads exactly like an unregistered key");
		String wrongSubject = reason(namedToken(aliceKey, bobDID, bobDID, venueDID));
		assertTrue(wrongSubject.contains(VenueAuthenticator.Reason.KEY_NOT_ACTIVE + bobDID), wrongSubject);
		String issuerMismatch = reason(namedToken(aliceKey, aliceDID, bobDID, venueDID));
		assertTrue(issuerMismatch.contains(VenueAuthenticator.Reason.ISSUER_MISMATCH + aliceDID), issuerMismatch);
		String wrongAudience = reason(namedToken(aliceKey, aliceDID, aliceDID,
			UCAN.toDIDKey(AKeyPair.generate().getAccountKey())));
		assertTrue(wrongAudience.contains(VenueAuthenticator.Reason.AUDIENCE_NOT_THIS_VENUE), wrongAudience);
		String foreignSignature = reason(namedToken(aliceKey, foreign, foreign, venueDID));
		assertTrue(foreignSignature.contains(VenueAuthenticator.Reason.SIGNATURE_FAILS + foreign), foreignSignature);
	}

	/** The venue's stated reason for refusing a token, straight from the authenticator. */
	private String reason(String token) {
		AuthException e = assertThrows(AuthException.class,
			() -> server.authenticator().authenticate(Strings.create(token)));
		return e.getMessage();
	}

	@Test
	void installationMembershipDoesNotAdmitItsUsers() throws Exception {
		Engine engine = server.getEngine();
		AKeyPair installKey = AKeyPair.generate();
		AString installDID = UCAN.toDIDKey(installKey.getAccountKey());
		AString userDID = Strings.create(installDID + ":u:alice");
		engine.getVenueState().users().create(installDID);
		String audience = engine.getDIDString().toString();
		VenueAuth installAuth = VenueAuth.keyPair(installKey);
		VenueAuth userAuth = VenueAuth.namedKeyPair(installKey, userDID.toString(), 300);
		assertEquals(userDID, server.authenticator().authenticate(Strings.create(userAuth.mintToken(audience))));
		assertTrue(reason(namedToken(installKey, userDID, userDID, null))
			.contains(VenueAuthenticator.Reason.AUDIENCE_REQUIRED));
		try (HttpClient http = HttpClient.newHttpClient()) {
			URI status = URI.create("http://localhost:" + server.port() + "/api/v1/status");
			HttpRequest.Builder root = HttpRequest.newBuilder(status);
			installAuth.apply(root, () -> audience);
			assertEquals(200, http.send(root.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
			HttpRequest.Builder child = HttpRequest.newBuilder(status);
			userAuth.apply(child, () -> audience);
			assertEquals(403, http.send(child.build(), HttpResponse.BodyHandlers.ofString()).statusCode(),
				"valid child authentication must not borrow the installation's membership");
			engine.getVenueState().users().create(userDID);
			assertEquals(200, http.send(child.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
		}
		// Once independently admitted, bare paths use the child's own namespace.
		AString path = Strings.create("w/installation-user");
		client(installAuth).invokeAndWait(Strings.create("v/ops/covia/write"),
			Maps.of(Fields.PATH, path, Fields.VALUE, "installation")).awaitResult(5000);
		client(userAuth).invokeAndWait(Strings.create("v/ops/covia/write"),
			Maps.of(Fields.PATH, path, Fields.VALUE, "child")).awaitResult(5000);
		assertEquals(Strings.create("installation"), RT.getIn(client(installAuth)
			.invokeAndWait(Strings.create("v/ops/covia/read"), Maps.of(Fields.PATH, path)).awaitResult(5000), Fields.VALUE));
		assertEquals(Strings.create("child"), RT.getIn(client(userAuth)
			.invokeAndWait(Strings.create("v/ops/covia/read"), Maps.of(Fields.PATH, path)).awaitResult(5000), Fields.VALUE));
	}

	@Test
	void rotationAddsNewKeyAndRevocationTakesEffectImmediately() throws Exception {
		Engine engine = server.getEngine();
		AKeyPair replacement = AKeyPair.generate();
		AString replacementDID = UCAN.toDIDKey(replacement.getAccountKey());

		engine.jobs().invokeInternal("v/ops/user/authentication-add",
			Maps.of(Fields.KEY, replacementDID, Fields.LABEL, "replacement"),
			RequestContext.of(rotationDID)).get(5, TimeUnit.SECONDS);
		assertAccepted(namedToken(replacement, rotationDID, rotationDID, engine.getDIDString()));

		engine.jobs().invokeInternal("v/ops/user/authentication-revoke",
			Maps.of(Fields.KEY, rotationKeyDID),
			RequestContext.of(rotationDID)).get(5, TimeUnit.SECONDS);
		assertRejected(namedToken(rotationKey, rotationDID, rotationDID, engine.getDIDString()));
		assertAccepted(namedToken(replacement, rotationDID, rotationDID, engine.getDIDString()));
		// The revoked key's holder is told so: they own the key, so it discloses
		// nothing to anyone else.
		String revoked = reason(namedToken(rotationKey, rotationDID, rotationDID, engine.getDIDString()));
		assertTrue(revoked.contains(VenueAuthenticator.Reason.KEY_REVOKED + rotationDID), revoked);

		AMap<AString, ACell> tombstone = convex.core.lang.RT.ensureMap(
			engine.getAuth().getAuthenticationKeys(Strings.create("rotation")).get(rotationKeyDID));
		assertEquals(Auth.REVOKED, tombstone.get(Fields.STATUS));
		assertEquals(rotationDID, tombstone.get(Fields.REVOKED_BY));

		ExecutionException last = assertThrows(ExecutionException.class, () ->
			engine.jobs().invokeInternal("v/ops/user/authentication-revoke",
				Maps.of(Fields.KEY, replacementDID), RequestContext.of(rotationDID))
				.get(5, TimeUnit.SECONDS));
		assertTrue(last.getCause().getMessage().contains(Auth.CANNOT_REVOKE_FINAL_KEY));
	}

	@Test
	void namedUserCannotManageAnotherUsersKeys() {
		AString extra = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		ExecutionException denied = assertThrows(ExecutionException.class, () ->
			server.getEngine().jobs().invokeInternal("v/ops/user/authentication-add",
				Maps.of(Fields.DID, bobDID, Fields.KEY, extra),
				RequestContext.of(aliceDID)).get(5, TimeUnit.SECONDS));
		assertTrue(denied.getCause() instanceof AuthException);
	}

	@Test
	void oneKeyCannotBindTwoNamedUsers() {
		ExecutionException duplicate = assertThrows(ExecutionException.class, () ->
			server.getEngine().jobs().invokeInternal("v/ops/user/authentication-add",
				Maps.of(Fields.DID, bobDID, Fields.KEY, aliceKeyDID),
				server.getEngine().venueContext()).get(5, TimeUnit.SECONDS));
		assertTrue(duplicate.getCause().getMessage().contains(Auth.KEY_ALREADY_BOUND));
	}

	@Test
	void expiredAndNotYetValidTokensAreRejected() {
		AString venueDID = server.getEngine().getDIDString();
		long now = System.currentTimeMillis() / 1000;
		// Expired, beyond the clock-skew leeway.
		assertRejected(JWT.signPublic(Maps.of(
			JWT.SUB, aliceDID, JWT.ISS, aliceDID, JWT.AUD, venueDID,
			JWT.IAT, CVMLong.create(now - 900),
			JWT.EXP, CVMLong.create(now - 300)), aliceKey).toString());
		// Not yet valid: nbf in the future.
		assertRejected(JWT.signPublic(Maps.of(
			JWT.SUB, aliceDID, JWT.ISS, aliceDID, JWT.AUD, venueDID,
			JWT.NBF, CVMLong.create(now + 300),
			JWT.IAT, CVMLong.create(now),
			JWT.EXP, CVMLong.create(now + 600)), aliceKey).toString());
	}

	@Test
	void namedTokenWithoutIssuerIsRejected() {
		// A named-user self-issued token REQUIRES iss == sub (#296); iss is
		// optional only for did:key subjects.
		long now = System.currentTimeMillis() / 1000;
		assertRejected(JWT.signPublic(Maps.of(
			JWT.SUB, aliceDID,
			JWT.AUD, server.getEngine().getDIDString(),
			JWT.IAT, CVMLong.create(now),
			JWT.EXP, CVMLong.create(now + 300)), aliceKey).toString());
	}

	private String namedToken(AKeyPair key, AString sub, AString iss, AString audience) {
		long now = System.currentTimeMillis() / 1000;
		return JWT.signPublic(Maps.of(
			JWT.SUB, sub,
			JWT.ISS, iss,
			JWT.AUD, audience,
			JWT.IAT, CVMLong.create(now),
			JWT.EXP, CVMLong.create(now + 300)), key).toString();
	}

	@Test
	void deletedAccountKeysStayRevokedAfterExplicitRecreation() throws Exception {
		Engine engine = server.getEngine();
		AKeyPair key = AKeyPair.generate();
		AString id = Strings.create("delete-auth");
		AString did = engine.managedUserDID(id);
		engine.jobs().invokeInternal("v/ops/user/create", Maps.of("username", id,
			Fields.AUTHENTICATION_KEYS, Vectors.of(UCAN.toDIDKey(key.getAccountKey()))),
			engine.venueContext()).get(5, TimeUnit.SECONDS);
		String token = namedToken(key, did, did, engine.getDIDString());
		assertAccepted(token);
		engine.deleteUser(engine.venueContext(), did);
		assertRejected(token);
		assertThrows(AuthException.class, () -> engine.getAuth().ensureManagedUser(id, did));
		engine.jobs().invokeInternal("v/ops/user/create", Maps.of("username", id),
			engine.venueContext()).get(5, TimeUnit.SECONDS);
		assertRejected(token);
	}

	private void assertAccepted(String token) throws Exception {
		Job job = client(token).invokeAndWait(OP_ECHO, Maps.of(Fields.VALUE, "ok"));
		assertNotNull(job);
	}

	/**
	 * Asserts the venue refused the token. The refusal is a {@link
	 * ResponseException} — the type the client already raises for any non-2xx
	 * answer — so that is what we assert. Matching text in the cause chain
	 * instead would accept any failure whose message happened to contain the
	 * digits, including a transport error that never reached the venue.
	 */
	private void assertRejected(String token) {
		CompletionException failure = assertThrows(CompletionException.class,
			() -> client(token).startJobAsync(OP_ECHO, Maps.of(Fields.VALUE, "denied")).join());
		assertInstanceOf(ResponseException.class, failure.getCause());
	}

	private VenueHTTP client(String token) {
		return client(VenueAuth.bearer(token));
	}

	private VenueHTTP client(VenueAuth auth) {
		VenueHTTP client = VenueHTTP.create(
			URI.create("http://localhost:" + server.port()), auth);
		client.setTimeout(5000);
		return client;
	}
}
