package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.auth.VenueAuth;
import covia.venue.api.ApiErrors;
import covia.venue.server.SseServer;
import io.javalin.http.HttpStatus;

/**
 * #200 — the job SSE route must be reachable.
 *
 * <p>The greedy {@code <id>} matcher on {@code GET jobs/<id>} also matched
 * {@code jobs/<id>/sse}, shadowing the SSE route: every subscription returned
 * {@code 400 "Job request requires a job ID as a valid hex string"}. Job ids
 * are single-segment hex strings, so the job routes use the segment matcher
 * {@code {id}}.</p>
 *
 * <p>Uses the shared {@link TestServer} (unrestricted public) rather than its
 * own venue — see {@link CoviaAssetRefTest} for the rationale.</p>
 */
public class JobRoutesTest {
	@Test
	public void invokeAcknowledgesWhileSynchronousAdapterIsStillProcessing() throws Exception {
		var release = new java.util.concurrent.CountDownLatch(1);
		var entered = new java.util.concurrent.CountDownLatch(1);
		TestServer.ENGINE.registerAdapter(new covia.adapter.AAdapter() {
			@Override public String getName() { return "blocking-submission-test"; }
			@Override public String getDescription() { return "Submission acknowledgement regression"; }
			@Override protected void installAssets() {
				installAsset("blocking-submission-test/run", Maps.of(Fields.OPERATION,
					Maps.of(Fields.ADAPTER, "blocking-submission-test:run")));
			}
			@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
					convex.core.data.AMap<convex.core.data.AString, ACell> meta, ACell input) {
				entered.countDown();
				try {
					if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release adapter");
				} catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
				return CompletableFuture.completedFuture(input);
			}
		});
		try {
			Job handle = TestServer.COVIA.startJobAsync(Strings.create("v/ops/blocking-submission-test/run"),
				Strings.create("simple request")).get(5, TimeUnit.SECONDS);
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			assertTrue(!handle.isFinished());
			release.countDown();
			assertEquals(Strings.create("simple request"), TestServer.COVIA.awaitJobResult(handle.getID()).get(5, TimeUnit.SECONDS));
		} finally {
			release.countDown();
			TestServer.ENGINE.removeAdapter("blocking-submission-test");
		}
	}

	private final String base = TestServer.BASE_URL;
	private final HttpClient http = TestHTTP.CLIENT;

	/** Invokes the given test op asynchronously and returns the job id (bare hex). */
	private String invoke(String op) throws Exception {
		String body = "{\"operation\":\"" + op + "\",\"input\":{\"data\":\"sse-test\"}}";
		HttpResponse<String> r = http.send(
			HttpRequest.newBuilder().uri(new URI(base + "/api/v1/invoke"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
			HttpResponse.BodyHandlers.ofString());
		assertTrue(r.statusCode() == 200 || r.statusCode() == 201, r.body());
		ACell record = JSON.parse(r.body());
		String id = RT.ensureString(RT.getIn(record, "id")).toString();
		assertNotNull(id, "invoke response must carry a job id: " + r.body());
		return id.startsWith("0x") ? id.substring(2) : id;
	}

	@Test
	public void jobStatusRouteResolves() throws Exception {
		String id = invoke("v/test/ops/echo");
		HttpResponse<String> status = http.send(
			HttpRequest.newBuilder().uri(new URI(base + "/api/v1/jobs/" + id)).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, status.statusCode(), status.body());
		org.junit.jupiter.api.Assertions.assertFalse(RT.ensureMap(JSON.parse(status.body())).containsKey(Strings.intern("prev")));
	}

	/** Reads SSE data lines from the stream, completing when {@code until}
	 *  matches a line; returns all data lines seen. */
	private CompletableFuture<java.util.List<String>> readUntil(InputStream in, String until) {
		return CompletableFuture.supplyAsync(() -> {
			java.util.List<String> dataLines = new java.util.ArrayList<>();
			try {
				BufferedReader reader = new BufferedReader(new InputStreamReader(in));
				String line;
				while ((line = reader.readLine()) != null) {
					if (line.startsWith("data:")) {
						dataLines.add(line);
						if (line.contains(until)) return dataLines;
					}
				}
			} catch (IOException ignored) {
				// stream closed
			}
			return dataLines;
		});
	}

	/**
	 * #225 — status-change broadcasts must reach subscribers. Subscribes with
	 * the 0x-PREFIXED job id exactly as the REST API renders it (the broken
	 * case: subscriptions were keyed by the raw path parameter while
	 * broadcasts key by bare hex, so real clients only ever saw the initial
	 * frame), then drives a status change and asserts the second frame
	 * arrives — and that the stream closes after the terminal frame.
	 */
	@Test
	public void jobSseBroadcastsStatusTransitions() throws Exception {
		String id = invoke("v/test/ops/never");

		HttpResponse<InputStream> sse = http.send(
			HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/0x" + id + "/sse"))
				.header("Accept", "text/event-stream")
				.GET().build(),
			HttpResponse.BodyHandlers.ofInputStream());
		InputStream in = sse.body();
		try {
			assertEquals(200, sse.statusCode());

			// Wait for the initial frame — registration precedes it, so once
			// it arrives the subscription is live and the cancel broadcast
			// cannot be missed.
			CompletableFuture<java.util.List<String>> initial = readUntil(in, "status");
			var initialFrames = initial.get(10, TimeUnit.SECONDS);
			assertTrue(!initialFrames.isEmpty(),
				"initial job-update frame must arrive on connect");
			assertCurrentStates(initialFrames);

			// Drive a status transition and expect its broadcast frame
			CompletableFuture<java.util.List<String>> terminal = readUntil(in, "CANCELLED");
			HttpResponse<String> cancel = http.send(
				HttpRequest.newBuilder().uri(new URI(base + "/api/v1/jobs/" + id + "/cancel"))
					.PUT(HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, cancel.statusCode(), cancel.body());

			java.util.List<String> frames = terminal.get(10, TimeUnit.SECONDS);
			assertCurrentStates(frames);
			assertTrue(frames.stream().anyMatch(l -> l.contains("CANCELLED")),
				"the status-change broadcast must reach the subscriber (#225): " + frames);
		} finally {
			in.close();
		}
	}

	/**
	 * Deleting a job that has not finished cancels it first, so its stream ends
	 * as a cancelled job's does: the last frame is the record GET would have
	 * shown at that moment, CANCELLED and saying why, and then the job is gone.
	 */
	@Test
	public void deletingAnUnfinishedJobEndsItsStreamWithTheCancellation() throws Exception {
		VenueAuth auth = VenueAuth.keyPair(AKeyPair.generate());
		RequestContext owner = RequestContext.of(Strings.create(auth.getDID()));
		Job job = TestServer.ENGINE.jobs().invokeOperation("v/test/ops/never",
			Maps.of(Fields.MESSAGE, "deleted-while-streaming"), owner);
		String id = job.getID().toHexString();
		String bearer = "Bearer " + auth.mintToken(TestServer.ENGINE.getDIDString().toString());
		try {
			HttpResponse<InputStream> sse = http.send(HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/" + id + "/sse"))
				.header("Accept", "text/event-stream")
				.header("Authorization", bearer)
				.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
			try (InputStream in = sse.body()) {
				assertEquals(200, sse.statusCode());
				assertTrue(!readUntil(in, "status").get(10, TimeUnit.SECONDS).isEmpty(),
					"the stream opens with the job record");

				CompletableFuture<java.util.List<String>> after = readUntil(in, "CANCELLED");
				assertTrue(TestServer.ENGINE.jobs().deleteJob(job.getID(), owner));
				java.util.List<String> frames = after.get(10, TimeUnit.SECONDS);
				assertTrue(frames.stream().anyMatch(l -> l.contains("CANCELLED") && l.contains(JobManager.JOB_DELETED)),
					"the stream must end with the cancellation and its reason: " + frames);
				assertTrue(frames.stream().noneMatch(l -> l.contains(SseServer.JOB_NOT_FOUND)), frames.toString());
			}
			assertEquals(covia.grid.Status.CANCELLED, job.getStatus(), "the job's work was stopped, not left running");
			HttpResponse<String> gone = send(HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/" + id)).header("Authorization", bearer).GET());
			assertEquals(404, gone.statusCode(), gone.body());
		} finally {
			job.cancel();
		}
	}

	/**
	 * Pause and resume need the job's adapter. While it is stopped they are
	 * refused as unavailable, the job unchanged, and the same request succeeds
	 * once the adapter runs again (COG-21).
	 */
	@Test
	public void pauseAndResumeAreUnavailableWhileTheJobsAdapterIsStopped() throws Exception {
		String name = "stopped-adapter-test";
		TestServer.ENGINE.registerAdapter(new covia.adapter.AAdapter() {
			@Override public String getName() { return name; }
			@Override public String getDescription() { return "Controls of a stopped adapter's job"; }
			@Override protected void installAssets() {
				installAsset(name + "/hold", Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, name + ":hold")));
			}
			@Override public boolean canPause(Job job) { return true; }
			@Override public boolean canResume(Job job) { return true; }
			@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx,
					convex.core.data.AMap<convex.core.data.AString, ACell> meta, ACell input) {
				return new CompletableFuture<>();
			}
		});
		Job job = null;
		try {
			String id = invoke("v/ops/" + name + "/hold");
			job = TestServer.ENGINE.jobs().getJob(Job.parseID(id));
			TestEngine.awaitJob(job, j -> covia.grid.Status.STARTED.equals(j.getStatus()), 10_000,
				() -> "the held job did not start");

			assertTrue(TestServer.ENGINE.disableAdapter(name));
			assertEquals(503, control(id, "pause").statusCode());
			assertEquals(covia.grid.Status.STARTED, job.getStatus(), "a refused pause leaves the job as it was");
			assertTrue(TestServer.ENGINE.enableAdapter(name));
			assertEquals(200, control(id, "pause").statusCode());

			assertTrue(TestServer.ENGINE.disableAdapter(name));
			HttpResponse<String> resume = control(id, "resume");
			assertEquals(503, resume.statusCode(), resume.body());
			assertEquals(JobManager.ADAPTER_NOT_AVAILABLE + name, errorOf(resume));
			assertEquals(covia.grid.Status.PAUSED, job.getStatus(), "a refused resume leaves the job as it was");
			assertTrue(TestServer.ENGINE.enableAdapter(name));
			assertEquals(200, control(id, "resume").statusCode());
		} finally {
			if (job != null) job.cancel();
			TestServer.ENGINE.removeAdapter(name);
		}
	}

	/** A lifecycle control of job {@code id}, as the public caller. */
	private HttpResponse<String> control(String id, String action) throws Exception {
		return send(HttpRequest.newBuilder().uri(new URI(base + "/api/v1/jobs/" + id + "/" + action))
			.PUT(HttpRequest.BodyPublishers.noBody()));
	}

	private static void assertCurrentStates(java.util.List<String> frames) {
		for (String frame : frames) {
			var record = RT.ensureMap(JSON.parse(frame.substring("data:".length()).strip()));
			org.junit.jupiter.api.Assertions.assertFalse(record.containsKey(Strings.intern("prev")), frame);
		}
	}

	/** #222 — a missing Accept header must stream (the /sse path is
	 *  unambiguous), never return a silent empty 200. */
	@Test
	public void jobSseStreamsWithoutAcceptHeader() throws Exception {
		String id = invoke("v/test/ops/never");
		HttpResponse<InputStream> sse = http.send(
			HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/0x" + id + "/sse"))
				.GET().build(),
			HttpResponse.BodyHandlers.ofInputStream());
		InputStream in = sse.body();
		try {
			assertEquals(200, sse.statusCode());
			assertTrue(sse.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"),
				"no Accept header must still stream SSE, was: " + sse.headers().firstValue("Content-Type"));
			assertTrue(!readUntil(in, "status").get(10, TimeUnit.SECONDS).isEmpty(),
				"initial frame must arrive without an Accept header");
		} finally {
			in.close();
			http.send(HttpRequest.newBuilder().uri(new URI(base + "/api/v1/jobs/" + id + "/cancel"))
				.PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
		}
	}

	/** Waits for the venue's Job to finish, then checks its status route reports the terminal {@code wanted}. */
	private void awaitHttpStatus(String id, String wanted) throws Exception {
		Job job = TestServer.ENGINE.jobs().getJob(Job.parseID(id));
		if (job != null) TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> "job " + id + " did not finish");
		HttpResponse<String> status = http.send(
			HttpRequest.newBuilder().uri(URI.create(base + "/api/v1/jobs/" + id)).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, status.statusCode(), status.body());
		assertTrue(status.body().contains(wanted), "job " + id + " did not reach " + wanted + ": " + status.body());
	}

	/**
	 * Authenticated browser clients can stream by using fetch/ReadableStream,
	 * which permits the same Authorization header as every other API request.
	 * Native EventSource cannot set that header; that is a client API limitation,
	 * not a separate venue authentication mode.
	 */
	@Test
	public void jobSseAcceptsBearerAuthenticationAndUsesCallerOwnership() throws Exception {
		AKeyPair keyPair = AKeyPair.generate();
		VenueAuth auth = VenueAuth.keyPair(keyPair);
		RequestContext owner = RequestContext.of(Strings.create(auth.getDID()));
		Job job = TestServer.ENGINE.jobs().invokeOperation("v/test/ops/never",
			Maps.of(Fields.MESSAGE, "authenticated-sse"), owner);
		String id = job.getID().toHexString();
		String token = auth.mintToken(TestServer.ENGINE.getDIDString().toString());

		try {
			HttpResponse<String> anonymous = http.send(HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/" + id + "/sse"))
				.header("Accept", "text/event-stream")
				.GET().build(), HttpResponse.BodyHandlers.ofString());
			assertEquals(403, anonymous.statusCode(),
				"the public caller must not see another caller's job");

			HttpResponse<InputStream> sse = http.send(HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/" + id + "/sse"))
				.header("Accept", "text/event-stream")
				.header("Authorization", "Bearer " + token)
				.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
			try (InputStream in = sse.body()) {
				assertEquals(200, sse.statusCode());
				assertTrue(!readUntil(in, "status").get(10, TimeUnit.SECONDS).isEmpty(),
					"authenticated stream must deliver its initial job record");
			}
		} finally {
			job.cancel();
		}
	}

	/** #222 — an explicitly non-SSE Accept fails loudly with 406 and a
	 *  remedy, never a silent empty 200. */
	@Test
	public void jobSseExplicitNonSseAcceptIs406() throws Exception {
		String id = invoke("v/test/ops/echo");
		HttpResponse<String> r = http.send(
			HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/0x" + id + "/sse"))
				.header("Accept", "application/json")
				.GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(406, r.statusCode(), r.body());
		assertTrue(r.body().contains("text/event-stream"), "the 406 must carry the remedy: " + r.body());
	}

	/** Subscribing to an already-terminal job delivers its final record as
	 *  one frame and closes — the subscriber always learns the outcome. */
	@Test
	public void jobSseFinishedJobDeliversTerminalFrame() throws Exception {
		String id = invoke("v/test/ops/echo");
		awaitHttpStatus(id, "COMPLETE");
		var jobId = Job.parseID(id);
		var user = TestServer.ENGINE.getVenueState().users().user(TestServer.ENGINE.getDIDString() + ":public");
		var current = user.jobs().getRecord(jobId);
		HttpResponse<String> status = http.send(
			HttpRequest.newBuilder().uri(URI.create(base + "/api/v1/jobs/" + id)).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(200, status.statusCode());
		assertEquals(JSON.toString(covia.grid.Attribution.inFull(current, user.getDID())), status.body(),
			"a job's status names its caller in full");

		HttpResponse<InputStream> sse = http.send(
			HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/0x" + id + "/sse"))
				.header("Accept", "text/event-stream")
				.GET().build(),
			HttpResponse.BodyHandlers.ofInputStream());
		try (InputStream in = sse.body()) {
			assertEquals(200, sse.statusCode());
			java.util.List<String> frames = readUntil(in, "COMPLETE").get(10, TimeUnit.SECONDS);
			assertCurrentStates(frames);
			assertTrue(frames.stream().anyMatch(l -> l.contains("COMPLETE")),
				"terminal record must be delivered to a late subscriber: " + frames);
		}
		assertEquals(current, user.jobs().getRecord(jobId), "REST and SSE reads must not rewrite the record");
	}

	/** The REST error body (COG-21): RFC 9457 problem details whose {@code detail} is the reason. */
	private static String errorOf(HttpResponse<String> r) {
		assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith(ApiErrors.PROBLEM_JSON),
			"error bodies are problem details: " + r.body());
		ACell body = JSON.parse(r.body());
		assertEquals(CVMLong.create(r.statusCode()), RT.getIn(body, "status"), r.body());
		assertEquals(HttpStatus.forStatus(r.statusCode()).getMessage(), RT.getIn(body, "title").toString());
		AString detail = RT.ensureString(RT.getIn(body, "detail"));
		assertNotNull(detail, "error body carries its reason: " + r.body());
		assertEquals(detail, RT.getIn(body, "error"), "error repeats detail");
		return detail.toString();
	}

	private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	public void refusalsShareTheErrorBody() throws Exception {
		String unknown = "00112233445566778899aabbccddeeff";
		HttpResponse<String> cancel = send(HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs/" + unknown + "/cancel"))
			.PUT(HttpRequest.BodyPublishers.noBody()));
		assertEquals(404, cancel.statusCode(), cancel.body());
		assertTrue(errorOf(cancel).startsWith(JobManager.JOB_NOT_FOUND), cancel.body());

		HttpResponse<String> message = send(HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs/not-a-job-id"))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{\"content\":\"hi\"}")));
		assertEquals(400, message.statusCode(), message.body());
		errorOf(message);

		// A refusal Javalin raises inside a handler gets the same body
		HttpResponse<String> limit = send(HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs?limit=-1")).GET());
		assertEquals(400, limit.statusCode(), limit.body());
		errorOf(limit);
	}

	@Test
	public void nonArrayUcansIs400() throws Exception {
		for (String route : new String[] {"invoke", "run"}) {
			HttpResponse<String> r = send(HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/" + route))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(
					"{\"operation\":\"v/test/ops/echo\",\"input\":{},\"ucans\":\"not-an-array\"}")));
			assertEquals(400, r.statusCode(), route + ": " + r.body());
			assertEquals(covia.venue.server.AuthMiddleware.UCANS_NOT_ARRAY, errorOf(r), route);
		}
	}

	@Test
	public void cancelOfFinishedJobAcknowledgesWithoutDisclosingItsRecord() throws Exception {
		String id = invoke("v/test/ops/echo");
		awaitHttpStatus(id, "COMPLETE");
		TestServer.ENGINE.jobs().evictActive(Blob.parse(id));
		HttpResponse<String> cancel = send(HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs/" + id + "/cancel"))
			.PUT(HttpRequest.BodyPublishers.noBody()));
		assertEquals(200, cancel.statusCode(), cancel.body());
		assertEquals(convex.core.data.prim.CVMBool.TRUE, RT.getIn(JSON.parse(cancel.body()), Fields.ACCEPTED));
		org.junit.jupiter.api.Assertions.assertNull(RT.getIn(JSON.parse(cancel.body()), Fields.OUTPUT));

		HttpResponse<String> pause = send(HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs/" + id + "/pause"))
			.PUT(HttpRequest.BodyPublishers.noBody()));
		assertEquals(409, pause.statusCode(), pause.body());
		assertTrue(errorOf(pause).startsWith(JobManager.JOB_TERMINAL), pause.body());
	}

	/** An unparseable job id is a plain 400, before any stream is committed. */
	@Test
	public void jobSseInvalidIdIs400() throws Exception {
		HttpResponse<String> r = http.send(
			HttpRequest.newBuilder()
				.uri(new URI(base + "/api/v1/jobs/not-a-job-id/sse"))
				.header("Accept", "text/event-stream")
				.GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertEquals(400, r.statusCode(), r.body());
	}

	@Test
	public void jobSseRouteResolvesAndStreams() throws Exception {
		// A never-completing job is guaranteed to still be in the active job
		// set at subscribe time, so the SSE handler's initial job-update
		// event fires deterministically on connect.
		String id = invoke("v/test/ops/never");

		HttpRequest sseReq = HttpRequest.newBuilder()
			.uri(new URI(base + "/api/v1/jobs/" + id + "/sse"))
			.header("Accept", "text/event-stream")
			.GET().build();
		HttpResponse<InputStream> sse = http.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
		InputStream in = sse.body();
		try {
			assertEquals(200, sse.statusCode(),
				"SSE route must resolve — a 400 means the greedy jobs/<id> matcher swallowed it (#200)");
			assertTrue(sse.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"),
				"SSE response must be an event stream");

			// Read in a worker so the main thread can bound the wait and, on
			// timeout, unblock the reader by closing the stream (finally).
			CompletableFuture<Boolean> sawEvent = CompletableFuture.supplyAsync(() -> {
				try {
					BufferedReader reader = new BufferedReader(new InputStreamReader(in));
					String line;
					while ((line = reader.readLine()) != null) {
						if (line.contains("job-update")) return true;
					}
				} catch (IOException ignored) {
					// stream closed by the main thread on timeout
				}
				return false;
			});
			assertTrue(sawEvent.get(10, TimeUnit.SECONDS),
				"the initial job-update event must arrive on connect");
		} finally {
			in.close();
			// Don't leak a forever-running job into the shared venue — and
			// exercise the (also re-matched) cancel route while at it.
			HttpResponse<String> cancel = http.send(
				HttpRequest.newBuilder().uri(new URI(base + "/api/v1/jobs/" + id + "/cancel"))
					.PUT(HttpRequest.BodyPublishers.noBody()).build(),
				HttpResponse.BodyHandlers.ofString());
			assertEquals(200, cancel.statusCode(), cancel.body());
		}
	}
}
