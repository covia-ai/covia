package covia.venue.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import convex.auth.jwt.JWT;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.util.Multikey;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.venue.Engine;

/**
 * Remote DID resolution is the one step of authentication that reaches out of
 * the venue, so it must not be repeatable at will by whoever sends tokens
 * (covia#539).
 */
public class VenueDIDVerifierTest {

	private static Engine engine;

	/** Allow-listed, so its resolution reaches the fetch; a reserved TLD, so the fetch fails locally. */
	private static final String UNRESOLVABLE = "nonexistent.invalid";
	private static final String BLOCKED = "blocked.invalid";

	@BeforeAll
	static void setUp() {
		engine = Engine.createTemp(Maps.of("adapters", Maps.of("http", Maps.of(
			"allowedHosts", Vectors.of(UNRESOLVABLE),
			"blockedHosts", Vectors.of(BLOCKED)))));
		// The http adapter holds the outbound guard every document fetch passes
		Engine.addDemoAssets(engine);
	}

	@AfterAll
	static void tearDown() {
		if (engine != null) engine.close();
	}

	// Each test counts on a verifier of its own: tests run concurrently

	@Test
	public void failedRemoteResolutionIsRememberedSoRepeatsCostNoFetch() {
		VenueDIDVerifier verifier = new VenueDIDVerifier(engine);
		AString did = Strings.create("did:web:" + UNRESOLVABLE);
		Blob message = Blob.fromHex("00");
		Blob signature = Blob.wrap(new byte[64]);

		assertFalse(verifier.verifies(did, message, signature));
		assertEquals(1, verifier.remoteFetches.get(), "the first verification resolves the document");
		assertFalse(verifier.verifies(did, message, signature));
		assertFalse(verifier.verifies(did, message, signature));
		assertEquals(1, verifier.remoteFetches.get(),
			"a failed resolution is remembered: a stream of bad tokens for one DID costs one fetch");
	}

	@Test
	public void unresolvableShapesCostNoFetchAtAll() {
		VenueDIDVerifier verifier = new VenueDIDVerifier(engine);
		// Loopback, bare names and IP literals never resolve (SSRF containment).
		for (String did : new String[] {"did:web:localhost", "did:web:127.0.0.1", "did:web:venue"}) {
			assertFalse(verifier.verifies(Strings.create(did), Blob.fromHex("00"), Blob.wrap(new byte[64])));
		}
		assertEquals(0, verifier.remoteFetches.get());
	}

	@Test
	public void documentHostTheOutboundGuardRefusesIsNeverFetched() {
		// The host is the token's choice, so it passes the same guard as any outbound target
		VenueDIDVerifier verifier = new VenueDIDVerifier(engine);
		AString did = Strings.create("did:web:" + BLOCKED + ":u:alice");
		assertFalse(verifier.verifies(did, Blob.fromHex("00"), Blob.wrap(new byte[64])));
		assertFalse(verifier.verifies(did, Blob.fromHex("00"), Blob.wrap(new byte[64])));
		assertEquals(0, verifier.remoteFetches.get());
	}

	/** The host may answer with anything: neither an endless document nor a stalled one holds the venue. */
	@Test
	public void aDocumentIsReadOnlyUpToItsLimits() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		HttpServer host = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		host.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		host.createContext("/", exchange -> {
			int size = Integer.parseInt(exchange.getRequestURI().getQuery());
			exchange.sendResponseHeaders(200, 0);   // chunked: no length to go by
			exchange.getResponseBody().write(new byte[Math.abs(size)]);
			exchange.getResponseBody().flush();
			try {
				if (size < 0) release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		host.start();
		try {
			String url = "http://127.0.0.1:" + host.getAddress().getPort() + "/?";
			Duration ample = Duration.ofSeconds(20);
			assertEquals(VenueDIDVerifier.MAX_DOCUMENT,
				VenueDIDVerifier.fetch(URI.create(url + VenueDIDVerifier.MAX_DOCUMENT), ample).body().length());
			assertThrows(ExecutionException.class,
				() -> VenueDIDVerifier.fetch(URI.create(url + (VenueDIDVerifier.MAX_DOCUMENT + 1)), ample));
			ExecutionException stalled = assertThrows(ExecutionException.class,
				() -> VenueDIDVerifier.fetch(URI.create(url + "-10"), Duration.ofMillis(300)));
			assertInstanceOf(HttpTimeoutException.class, stalled.getCause());
		} finally {
			release.countDown();
			host.stop(0);
		}
	}

	/** A token refused for its times or audience is refused before the host it names is asked anything. */
	@Test
	public void aTokenOfNoUseHereCostsNoFetch() {
		VenueAuthenticator authenticator = new VenueAuthenticator(engine);
		AtomicLong fetches = ((VenueDIDVerifier) engine.didVerifier()).remoteFetches;
		AString did = Strings.create("did:web:" + UNRESOLVABLE + ":u:tokens");
		long now = System.currentTimeMillis() / 1000;
		AMap<AString, ACell> claims = Maps.of(Fields.SUB, did, UCAN.ISS, did, UCAN.AUD, engine.getDIDString(),
			UCAN.EXP, CVMLong.create(now + 600));
		for (AMap<AString, ACell> useless : List.of(claims.assoc(UCAN.EXP, CVMLong.create(now - 600)),
				claims.assoc(UCAN.NBF, CVMLong.create(now + 600)), claims.assoc(UCAN.AUD, Strings.create("did:web:elsewhere.example")),
				claims.dissoc(Fields.SUB).assoc(UCAN.ATT, Vectors.empty()).assoc(UCAN.EXP, CVMLong.create(now - 600)))) {
			assertThrows(AuthException.class, () -> authenticator.verify(token(useless)));
		}
		assertEquals(0, fetches.get());
		AuthException e = assertThrows(AuthException.class, () -> authenticator.verify(token(claims)));
		assertTrue(e.getMessage().contains(VenueAuthenticator.Reason.SIGNATURE_FAILS), e.getMessage());
		assertEquals(1, fetches.get(), "only a token meant for this venue has its DID resolved");
	}

	private static AString token(AMap<AString, ACell> claims) {
		return JWT.signPublic(claims, AKeyPair.generate());
	}

	@Test
	public void resolutionsRememberedAreLimited() {
		VenueDIDVerifier verifier = new VenueDIDVerifier(engine);
		for (int i = 0; i <= VenueDIDVerifier.MAX_REMEMBERED; i++) {
			assertFalse(verifier.verifies(Strings.create("did:web:" + BLOCKED + ":u:" + i), Blob.fromHex("00"), Blob.wrap(new byte[64])));
		}
		assertTrue(verifier.remoteCache.size() <= VenueDIDVerifier.MAX_REMEMBERED);
		assertEquals(0, verifier.remoteFetches.get());
	}

	@Test
	public void aDocumentsKeysAreLimited() {
		AVector<ACell> methods = Vectors.empty();
		AVector<ACell> authentication = Vectors.empty();
		List<AccountKey> keys = new ArrayList<>();
		for (int i = 0; i <= VenueDIDVerifier.MAX_KEYS; i++) {
			AccountKey key = AKeyPair.generate().getAccountKey();
			AString id = Strings.create("did:web:example.com#" + i);
			keys.add(key);
			authentication = authentication.conj(id);
			methods = methods.conj(Maps.of("id", id, "publicKeyMultibase", Multikey.encodePublicKey(key)));
		}
		assertEquals(keys.subList(0, VenueDIDVerifier.MAX_KEYS), VenueDIDVerifier.authorisedVerificationKeys(
			Maps.of("verificationMethod", methods, "authentication", authentication)));
	}

	@Test
	public void aDidLongerThanTheLimitIsNeitherResolvedNorRemembered() {
		VenueDIDVerifier verifier = new VenueDIDVerifier(engine);
		String did = "did:web:" + BLOCKED + ":u:";
		String longest = did + "x".repeat(VenueDIDVerifier.MAX_DID - did.length());
		for (String subject : List.of(longest, longest + "x")) {
			assertFalse(verifier.verifies(Strings.create(subject), Blob.fromHex("00"), Blob.wrap(new byte[64])));
		}
		assertEquals(Set.of(longest), verifier.remoteCache.keySet());
	}
}
