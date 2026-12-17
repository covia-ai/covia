package covia.grid.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.Hashing;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.TestAdapter;
import covia.api.Fields;
import covia.exception.ResponseException;
import covia.grid.AContent;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.auth.VenueAuth;
import covia.grid.impl.BlobContent;
import covia.venue.Config;
import covia.venue.TestServer;
import covia.venue.server.VenueServer;

/**
 * Contract tests for {@link VenueHTTP} — the canonical HTTP client used by
 * every grid integration (federation, asset upload/download, job polling,
 * agent-to-agent). Closes issue #97.
 *
 * <p><b>Design decision (real venues, not stubs):</b> these tests drive a
 * real {@link VenueServer} rather than a mock HTTP server. A stub encodes the
 * test author's assumption of the venue's wire contract — it passes while the
 * real integration is broken, which is exactly the client↔venue drift that
 * matters for a federation client. Most contracts are exercised against the
 * shared {@link TestServer}; auth contracts use a dedicated auth-required
 * venue launched here with public access disabled.</p>
 *
 * <p><b>Known residual gap (deliberately not covered):</b> a <em>misbehaving</em>
 * server — non-JSON / truncated body, or a forced HTTP 5xx from an intermediary
 * proxy — cannot be produced by a well-behaved venue. Covering "client survives
 * a garbage response without an NPE" is the one scenario that would require a
 * stub; left as a documented gap rather than reintroducing a fake server.</p>
 */
@TestInstance(Lifecycle.PER_CLASS)
public class VenueHTTPTest {

	private static final AString OP_ECHO  = Strings.create("v/test/ops/echo");
	private static final AString OP_NEVER = Strings.create("v/test/ops/never");
	private static final AString OP_HOLD  = Strings.create("v/test/ops/hold");
	private static final AString OP_ERROR = Strings.create("v/test/ops/error");

	/** Shared client against the shared public test venue. */
	private VenueHTTP client;

	/** Dedicated venue with public access disabled — for auth contracts. */
	private VenueServer authServer;
	private String authBase;

	@BeforeAll
	public void setup() {
		client = TestServer.COVIA;

		authServer = VenueServer.launch(Maps.of(
			Strings.create("port"), 0, // ephemeral
			Config.STORE, "memory",
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.AUTH, Maps.of(
				Config.PUBLIC, Maps.of(Config.ENABLED, false)
			)));
		authBase = "http://localhost:" + authServer.port();
	}

	@Test
	public void testRunReturnsResultWithoutJobPolling() throws Exception {
		ACell input = Maps.of("sdk", Strings.create("run"));
		ACell result = client.run(OP_ECHO.toString(), input)
			.get(5, TimeUnit.SECONDS);
		assertEquals(input, result);
	}

	@AfterAll
	public void teardown() {
		if (authServer != null) {
			try { authServer.close(); } catch (Exception ignored) {}
		}
	}

	// ============================== Sanity ==============================

	@Test
	public void getStatusReturnsVenueInfo() {
		AMap<AString, ACell> status = client.getStatus().join();
		assertNotNull(status, "status must be a non-null map");
		assertFalse(status.isEmpty(), "status map must carry venue info");
	}

	// ====================== Not-found / error codes =====================

	@Test
	public void nonexistentJobDataReturnsNull() {
		// 16-byte (6 ts + 2 counter + 8 random) all-zero id: well-formed, absent.
		Blob bogus = Blob.parse("00000000000000000000000000000000");
		assertNull(client.getJobData(bogus).join(),
			"404 on a well-formed-but-absent job id must surface as null, not an exception");
	}

	@Test
	public void cancelNonexistentJobThrowsResponseException() {
		CompletionException ex = assertThrows(CompletionException.class,
			() -> client.cancelJob("00000000000000000000000000000000").join());
		assertTrue(ex.getCause() instanceof ResponseException,
			"cancel of an absent job must be a typed ResponseException, got: " + ex.getCause());
		assertFalse(ex.getCause().getMessage().isBlank());
	}

	@Test
	public void cancelWithReasonBecomesTheJobsError() throws Exception {
		Job job = client.startJob(OP_NEVER, Maps.empty());
		AMap<AString, ACell> cancelled = client.cancelJob(job.getID().toHexString(), "no longer needed").join();
		assertEquals(convex.core.data.prim.CVMBool.TRUE, cancelled.get(Fields.ACCEPTED));
		assertNull(cancelled.get(Fields.ERROR));
		AMap<AString, ACell> remote = client.getJobData(job.getID()).join();
		assertEquals("no longer needed", RT.getIn(remote, Fields.ERROR).toString());

		// Without a reason, the error names the job as before.
		Job plain = client.startJob(OP_NEVER, Maps.empty());
		AMap<AString, ACell> plainCancelled = client.cancelJob(plain.getID().toHexString()).join();
		assertTrue(RT.getIn(client.getJobData(plain.getID()).join(), Fields.ERROR).toString().startsWith(Job.CANCELLED + ": "));
	}

	@Test
	public void operationFailureSurfacesAsFailedJobWithError() throws Exception {
		Job job = client.invokeAndWait(OP_ERROR, Maps.of(
			Fields.MESSAGE, Strings.create("intentional-failure")));
		assertNotNull(job);
		assertEquals(Status.FAILED, job.getStatus(),
			"a failing operation must surface through the client as FAILED");
		AString err = RT.ensureString(RT.getIn(job.getData(), Fields.ERROR));
		assertNotNull(err, "failure must carry a non-null error message");
		assertFalse(err.toString().isBlank(), "error message must not be blank");
		assertNull(job.getErrorCode(), "unclassified failures have no code");
	}

	@Test
	public void adapterErrorCodeSurvivesHttpAndStoredJobRead() throws Exception {
		String agent = "http-error-code-agent";
		client.invokeAndWait(Strings.create("v/ops/agent/create"), Maps.of(Fields.AGENT_ID, agent));
		Job failed = client.invokeAndWait(Strings.create("v/ops/agent/chat"), Maps.of(
			Fields.AGENT_ID, agent, Fields.SESSION_ID, "00000000000000000000000000000000", Fields.MESSAGE, "hello"));
		assertEquals(covia.adapter.AgentAdapter.UNKNOWN_SESSION_CODE, failed.getErrorCode());
		Job stored = client.getJob(failed.getID()).get(5, TimeUnit.SECONDS);
		assertEquals(failed.getErrorCode(), stored.getErrorCode());
		var failure = assertThrows(covia.exception.JobFailedException.class, stored::getOutput);
		assertEquals(failed.getErrorCode(), failure.getErrorCode());
	}

	// ===================== Polling / timeout / backoff ==================

	@Test
	public void clientPollingTimeoutIsBoundedAndRemoteJobSurvives() throws Exception {
		// v/test/ops/never never completes — submit it, then poll with a
		// client-side timeout on a clock that only the client's sleeps move.
		// The poll gives up once its timeout has passed; the remote job must
		// remain queryable (client timeout is client-side only).
		VenueHTTP polling = VenueHTTP.create(URI.create(TestServer.BASE_URL));
		AtomicLong now = new AtomicLong();
		polling.setClock(now::get);
		polling.setSleeper(now::addAndGet);
		Job job = polling.startJob(OP_NEVER, Maps.empty());
		assertNotNull(job.getID());

		assertThrows(ResponseException.class, () -> polling.waitForFinish(job, 300),
			"polling past the deadline must throw ResponseException");
		assertTrue(now.get() > 300, "the client gives up only once its timeout has passed, at " + now.get() + "ms");

		AMap<AString, ACell> remote = polling.getJobData(job.getID()).join();
		assertNotNull(remote, "remote job must remain queryable by id after a client timeout");
		assertFalse(Job.isFinished(remote),
			"the remote never-op job keeps running — the client timeout did not cancel it");

		// Best-effort cleanup so the never-op vthread does not linger.
		try { polling.cancelJob(job.getID().toHexString()).join(); } catch (Exception ignored) {}
	}

	@Test
	public void backoffPollLoopCompletesDelayedJob() throws Exception {
		// A job held at a gate is unfinished when invoked, so the client enters
		// the exponential-backoff poll loop and must observe COMPLETE once the
		// gate is released. The wait budget is explicit and generous: this test
		// asserts the loop *completes* — boundedness is
		// clientPollingTimeoutIsBoundedAndRemoteJobSurvives's job.
		Job job;
		try (TestAdapter.TestGate gate = TestAdapter.createGate("venue-http-backoff")) {
			CompletableFuture<Job> waited = new CompletableFuture<>();
			Thread.ofVirtual().start(() -> {
				try {
					waited.complete(client.invokeAndWait(OP_HOLD, Maps.of(
						Strings.create("gate"), Strings.create("venue-http-backoff"),
						Fields.RESULT, Maps.of(Strings.create("k"), Strings.create("v"))), 30_000));
				} catch (Throwable t) {
					waited.completeExceptionally(t);
				}
			});
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), "the job reaches its gate");
			gate.release();
			job = waited.get(30, TimeUnit.SECONDS);
		}
		assertEquals(Status.COMPLETE, job.getStatus(),
			"the backoff poll loop must return the completed result for a delayed job");
		assertEquals("v", RT.getIn(job.getOutput(), "k").toString());
	}

	// ========================= Transport failure ========================

	@Test
	public void connectionRefusedFailsWithoutHanging() {
		// Nothing listens on port 1 — connection is refused. The client must
		// fail promptly, not hang until some long socket timeout.
		VenueHTTP dead = VenueHTTP.create(URI.create("http://localhost:1"));
		dead.setTimeout(2000);

		long t0 = System.currentTimeMillis();
		assertThrows(CompletionException.class, () -> dead.getStatus().join(),
			"a refused connection must surface as an exception");
		long elapsed = System.currentTimeMillis() - t0;
		assertTrue(elapsed < 12000, "refused connection must fail fast; took " + elapsed + "ms");
	}

	// ========================== Content streaming =======================

	@Test
	public void largeContentRoundTrips() throws Exception {
		final int size = 5 * 1024 * 1024; // 5 MB — under the 10 MB request cap
		byte[] bytes = new byte[size];
		for (int i = 0; i < size; i++) bytes[i] = (byte) (i * 31 + 7); // deterministic
		Blob original = Blob.wrap(bytes);
		Hash contentHash = Hashing.sha256(bytes);

		// Asset metadata must declare its content descriptor; the venue verifies
		// the uploaded bytes against this sha256 — so this also covers integrity.
		Hash assetId = client.addAsset(Maps.of(
			"name", Strings.create("large-content-roundtrip"),
			"content", Maps.of("sha256", Strings.create(contentHash.toHexString()))))
			.get(10, TimeUnit.SECONDS);
		assertNotNull(assetId);

		client.addContent(assetId.toHexString(), BlobContent.of(original)).get(15, TimeUnit.SECONDS);

		AContent got = client.getContent(assetId.toHexString()).get(15, TimeUnit.SECONDS);
		assertNotNull(got, "uploaded content must be retrievable");
		Blob retrieved = got.getBlob().toFlatBlob();
		assertEquals(size, retrieved.count(), "round-tripped content must not be truncated");
		assertEquals(original, retrieved, "round-tripped bytes must match exactly");
	}

	@Test
	public void oneShotStreamUploadsAndStreamsBack() throws Exception {
		byte[] bytes = "sent as it is read, read as it arrives".getBytes();
		Hash contentHash = Hashing.sha256(bytes);
		Hash assetId = client.addAsset(Maps.of(
			"name", Strings.create("one-shot-stream-content"),
			"content", Maps.of("sha256", Strings.create(contentHash.toHexString()))))
			.get(10, TimeUnit.SECONDS);

		Hash stored = client.putAssetContent(client.getAsset(assetId),
			new java.io.ByteArrayInputStream(bytes));
		assertEquals(contentHash, stored);

		AContent got = client.getContent(assetId.toHexString()).get(15, TimeUnit.SECONDS);
		try (java.io.InputStream in = got.getInputStream()) {
			assertEquals(Blob.wrap(bytes), Blob.wrap(in.readAllBytes()));
		}
	}

	// ============================ Concurrency ===========================

	@Test
	public void concurrentRequestsOnSharedClient() {
		final int n = 16;
		Map<Long, String> results = new ConcurrentHashMap<>();
		IntStream.range(0, n).parallel().forEach(i -> {
			try {
				Job job = client.invokeSync("v/test/ops/echo",
					Maps.of(Strings.create("i"), Strings.create(Integer.toString(i))));
				results.put((long) i, RT.getIn(job.getOutput(), "i").toString());
			} catch (Exception e) {
				throw new RuntimeException("request " + i + " failed", e);
			}
		});
		assertEquals(n, results.size(), "every concurrent request on the shared client must complete");
		for (int i = 0; i < n; i++) {
			assertEquals(Integer.toString(i), results.get((long) i),
				"concurrent responses must not be cross-wired between requests");
		}
	}

	// ============================= Timeout API ==========================

	@Test
	public void setTimeoutGetterRoundTrips() {
		VenueHTTP c = VenueHTTP.create(URI.create(TestServer.BASE_URL));
		c.setTimeout(1234);
		assertEquals(1234, c.getTimeout());
	}

	// =============================== Auth ===============================

	@Test
	public void statusIsPublicButUnauthenticatedOperationIsRejected() {
		// Status is public discovery even when general public access is disabled.
		VenueHTTP none = VenueHTTP.create(URI.create(authBase));
		none.setTimeout(3000);
		assertNotNull(none.getStatus().join());

		// An anonymous request to a genuinely gated operation must still be
		// refused, not silently allowed.
		CompletionException ex = assertThrows(CompletionException.class,
			() -> none.startJobAsync(OP_ECHO, Maps.empty()).join());
		assertTrue(ex.getCause() instanceof ResponseException,
			"401 must surface as a typed ResponseException, got: " + ex.getCause());
	}

	@Test
	public void concurrentBodyRequestsReceiveTypedAuthRejections() {
		VenueHTTP denied = VenueHTTP.create(URI.create(authBase),
			VenueAuth.bearer("not-a-valid-token"));
		denied.setTimeout(5000);

		IntStream.range(0, 32).parallel().forEach(i -> {
			CompletionException ex = assertThrows(CompletionException.class, () ->
				denied.startJobAsync(OP_ECHO,
					Maps.of(Strings.create("request"), Strings.create(Integer.toString(i))))
					.join());
			assertTrue(ex.getCause() instanceof ResponseException responseFailure
					&& responseFailure.response instanceof java.net.http.HttpResponse<?> response
					&& response.statusCode() == 401,
				"request " + i + " must receive the venue's 401, got: " + ex.getCause());
		});
	}

	@Test
	public void validBearerAuthenticates() throws Exception {
		// A self-signed UCAN (issuer == caller) with a declared audience and in
		// date authenticates its issuer as the caller (AuthMiddleware.tryVerifyUCAN
		// returns the issuer DID). The Authorization header must actually carry
		// identity through to a gated venue, not merely be present.
		AKeyPair callerKP = AKeyPair.generate();
		long exp = (System.currentTimeMillis() / 1000) + 3600;

		// Audience = THIS venue (so the bearer passes audience validation); the
		// issuer (caller) is still attributed as the identity.
		UCAN token = UCAN.create(callerKP,
			authServer.getEngine().getAccountKey(), exp,
			Vectors.empty(), Vectors.empty());
		String jwt = token.toJWT(callerKP).toString();

		VenueHTTP authed = VenueHTTP.create(URI.create(authBase), VenueAuth.bearer(jwt));
		authed.setTimeout(5000);

		Job job = authed.invokeAndWait(OP_ECHO,
			Maps.of(Strings.create("hi"), Strings.create("there")));
		assertEquals(Status.COMPLETE, job.getStatus(),
			"a valid bearer must authenticate the caller through to a gated venue");
		assertEquals("there", RT.getIn(job.getOutput(), "hi").toString());
	}
}
