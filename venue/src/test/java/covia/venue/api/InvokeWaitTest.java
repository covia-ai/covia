package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.TestAdapter;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.TestServer;

/**
 * The {@code /invoke} transport {@code wait} parameter (#140 follow-up):
 * boolean or integer milliseconds, following the same convention as the
 * op-level {@code wait} on {@code agent:request}/{@code agent:trigger} —
 * absent/false = asynchronous (201 + job record to poll), {@code true} = the
 * full 120s window, integer = that many ms clamped to the cap. On completion
 * within the window the finished record returns with 200.
 */
public class InvokeWaitTest {

	// ========== parseWaitMs — parameter convention ==========

	@Test
	public void testQueryParamForms() {
		assertEquals(CoviaAPI.MAX_WAIT_MS, CoviaAPI.parseWaitMs("true", null));
		assertEquals(0L, CoviaAPI.parseWaitMs("false", null));
		assertEquals(5000L, CoviaAPI.parseWaitMs("5000", null));
		assertEquals(0L, CoviaAPI.parseWaitMs("0", null), "explicit zero = asynchronous");
		assertEquals(CoviaAPI.MAX_WAIT_MS, CoviaAPI.parseWaitMs("999999999", null), "clamped to the cap");
		assertEquals(0L, CoviaAPI.parseWaitMs(null, null));
	}

	@Test
	public void testPaddedFormsAreRefused() {
		assertThrows(covia.exception.InvalidInputException.class, () -> CoviaAPI.parseWaitMs(" true", null));
		assertThrows(covia.exception.InvalidInputException.class, () -> CoviaAPI.parseWaitMs("5000 ", null));
		assertThrows(covia.exception.InvalidInputException.class, () -> CoviaAPI.parseWaitMs(null, Strings.create(" 2500")));
	}

	@Test
	public void testBodyFieldForms() {
		assertEquals(CoviaAPI.MAX_WAIT_MS, CoviaAPI.parseWaitMs(null, CVMBool.TRUE));
		assertEquals(0L, CoviaAPI.parseWaitMs(null, CVMBool.FALSE));
		assertEquals(3000L, CoviaAPI.parseWaitMs(null, CVMLong.create(3000)));
		assertEquals(CoviaAPI.MAX_WAIT_MS, CoviaAPI.parseWaitMs(null, CVMLong.create(Long.MAX_VALUE)), "clamped");
		// Boolean/number arriving as strings (JSON-over-HTTP clients)
		assertEquals(CoviaAPI.MAX_WAIT_MS, CoviaAPI.parseWaitMs(null, Strings.create("true")));
		assertEquals(2500L, CoviaAPI.parseWaitMs(null, Strings.create("2500")));
	}

	@Test
	public void testMalformedWaitRejected() {
		// Bad inputs are rejected, never silently treated as absent.
		assertThrows(InvalidInputException.class, () -> CoviaAPI.parseWaitMs("soon", null));
		assertThrows(InvalidInputException.class, () -> CoviaAPI.parseWaitMs("-5", null));
		assertThrows(InvalidInputException.class, () -> CoviaAPI.parseWaitMs(null, Strings.create("whenever")));
		assertThrows(InvalidInputException.class, () -> CoviaAPI.parseWaitMs(null, CVMLong.create(-1)));
		assertThrows(InvalidInputException.class, () -> CoviaAPI.parseWaitMs(null, convex.core.data.Maps.of("ms", CVMLong.create(5))));
	}

	@Test
	public void testCompletionAfterExpiredWaitStaysAsynchronous() {
		Job job = Job.create(Maps.of(Fields.STATUS, Status.STARTED));

		boolean completedWithinWait = CoviaAPI.awaitCompletion(job, 1);
		job.completeWith(Maps.of("late", true));

		assertTrue(job.isComplete(), "the job may complete after the wait expires");
		assertFalse(completedWithinWait,
			"a late completion must not retroactively turn an expired wait into HTTP 200");
	}

	// ========== End-to-end over the real transport ==========

	private static HttpResponse<String> invoke(String query, String body) throws Exception {
		HttpRequest req = HttpRequest.newBuilder()
			.uri(URI.create(TestServer.BASE_URL + "/api/v1/invoke" + query))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		return covia.venue.TestHTTP.CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
	}

	private static HttpResponse<String> run(String body) throws Exception {
		HttpRequest req = HttpRequest.newBuilder()
			.uri(URI.create(TestServer.BASE_URL + "/api/v1/run"))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		return covia.venue.TestHTTP.CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
	}

	@Test
	public void testRunReturnsRawOperationResult() throws Exception {
		HttpResponse<String> resp = run(
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"answer\":42}}");
		assertEquals(200, resp.statusCode());
		ACell body = JSON.parse(resp.body());
		assertEquals(CVMLong.create(42), RT.getIn(body, "answer"));
		assertEquals(null, RT.getIn(body, "status"),
			"run returns the operation output, not a Job record");
	}

	@Test
	public void testRunOperationFailureIsBadRequestWithItsReason() throws Exception {
		// The operation ran and failed for its own stated reason: the request
		// gets 400 with that reason, as documented, not a server error.
		HttpResponse<String> resp = run(
			"{\"operation\":\"v/test/ops/error\",\"input\":{\"message\":\"deliberate failure\"}}");
		assertEquals(400, resp.statusCode(), resp.body());
		assertTrue(resp.body().contains("deliberate failure"), resp.body());
	}

	@Test
	public void testRunRefusedInsideTheOperationIsAJobFailure() throws Exception {
		// The venue accepted the run; the operation's own authority check then
		// refused it. That is the job's failure, answered like any other, not 403.
		String path = TestServer.ENGINE.getDIDString() + "/w/run-refused";
		HttpResponse<String> resp = run(
			"{\"operation\":\"v/ops/covia/write\",\"input\":{\"path\":\"" + path + "\",\"value\":1}}");
		assertEquals(400, resp.statusCode(), resp.body());
		assertTrue(resp.body().contains("Error running operation"), resp.body());
	}

	@Test
	public void testInvokeOfUnresolvableOperationIsBadRequest() throws Exception {
		HttpResponse<String> resp = invoke("", "{\"operation\":\"v/does/not/exist\",\"input\":{}}");
		assertEquals(400, resp.statusCode(), resp.body());
		assertFalse(resp.body().contains("Exception"), "no exception class in the message: " + resp.body());
	}

	@Test
	public void testMessageStatusesNameTheJobResource() throws Exception {
		// No such job → 404; a finished job refuses messages → 409.
		assertEquals(404, message("0x00112233445566778899aabbccddeeff").statusCode());

		HttpResponse<String> done = invoke("?wait=5000",
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"m\":1}}");
		assertEquals(200, done.statusCode(), done.body());
		String id = RT.getIn(JSON.parse(done.body()), "id").toString();
		HttpResponse<String> late = message(id);
		assertEquals(409, late.statusCode(), late.body());
	}

	private static HttpResponse<String> message(String jobId) throws Exception {
		HttpRequest req = HttpRequest.newBuilder()
			.uri(URI.create(TestServer.BASE_URL + "/api/v1/jobs/" + jobId))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{\"content\":\"more\"}"))
			.build();
		return covia.venue.TestHTTP.CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
	}

	@Test
	public void testIntegerWaitReturnsFinishedRecord() throws Exception {
		HttpResponse<String> resp = invoke("?wait=5000",
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"m\":1}}");
		assertEquals(200, resp.statusCode(), "completed within the window → finished record");
		assertEquals("COMPLETE", RT.getIn(JSON.parse(resp.body()), "status").toString());
	}

	@Test
	public void testBodyIntegerWaitReturnsFinishedRecord() throws Exception {
		HttpResponse<String> resp = invoke("",
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"m\":2},\"wait\":5000}");
		assertEquals(200, resp.statusCode());
		assertEquals("COMPLETE", RT.getIn(JSON.parse(resp.body()), "status").toString());
	}

	@Test
	public void testNoWaitStaysAsynchronous() throws Exception {
		HttpResponse<String> resp = invoke("",
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"m\":3}}");
		assertEquals(201, resp.statusCode(), "default contract: job record to poll");
	}

	@Test
	public void testShortWaitOnSlowJobReturnsCurrentRecord() throws Exception {
		// A wait window shorter than the job: graceful degradation to the
		// asynchronous contract — current record, 201, caller keeps polling.
		// The job is held at a gate until after the window has closed.
		try (TestAdapter.TestGate gate = TestAdapter.createGate("invoke-wait-short")) {
			HttpResponse<String> resp = invoke("?wait=100",
				"{\"operation\":\"v/test/ops/hold\",\"input\":{\"gate\":\"invoke-wait-short\"}}");
			assertEquals(201, resp.statusCode(), "timeout inside the window degrades to poll");
			// On a busy machine the job may not have started yet: without its gate it would log an ERROR
			assertTrue(gate.awaitEntered(30, TimeUnit.SECONDS), "the job reaches its gate");
		}
	}

	@Test
	public void testGarbageWaitRejectedBeforeInvocation() throws Exception {
		// A malformed wait is a 400 — and rejected BEFORE the operation is
		// invoked, so no orphaned job is created for a bad request.
		HttpResponse<String> resp = invoke("?wait=soon",
			"{\"operation\":\"v/test/ops/echo\",\"input\":{\"m\":5}}");
		assertEquals(400, resp.statusCode(), "malformed wait must reject, not silently ignore");
	}

	@Test
	public void testMalformedBodyRejected400() throws Exception {
		// A body that is not valid JSON is the caller's error: 400 with the
		// parse cause — never the generic 500 (#89 sweep).
		HttpResponse<String> resp = invoke("", "{not json!!");
		assertEquals(400, resp.statusCode(), "malformed request body must be a 400, got: " + resp.body());
		assertTrue(resp.body().contains("not valid JSON"),
			"the error must say the body failed to parse, got: " + resp.body());
	}
}
