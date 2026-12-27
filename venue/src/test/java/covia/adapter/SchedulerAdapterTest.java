package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.venue.Engine;
import covia.venue.JobManager;
import covia.venue.RequestContext;
import covia.venue.Scheduler;
import covia.venue.TestEngine;

/**
 * End-to-end tests for the {@code scheduler} adapter ops, invoked through the
 * real resolve → adapter → engine-service path. Firing is exercised
 * deterministically via {@code scheduler:trigger}. See GRID_SCHEDULER.md.
 */
public class SchedulerAdapterTest {

	private final Engine engine = TestEngine.ENGINE;
	private AString did;
	private RequestContext ctx;

	private static final long HOUR = 3_600_000L;

	private static AString s(String x) { return Strings.create(x); }

	@BeforeEach
	public void setup(TestInfo info) {
		did = TestEngine.uniqueDID(info);
		ctx = RequestContext.of(did);
	}

	private ACell invoke(String op, ACell input) throws Exception {
		return engine.jobs().invokeInternal(op, input, ctx).get(5, TimeUnit.SECONDS);
	}

	/** An operation that does not exist is refused when scheduled, with the path it was probably meant to be. */
	@Test
	public void testScheduleRefusesAnOperationThatDoesNotResolve() {
		for (var expected : java.util.Map.of(
				"v/no/such/op", "",
				"no:such", "",
				"agent:request", JobManager.DID_YOU_MEAN.formatted("v/ops/agent/request"),
				"agent:cancelTask", JobManager.DID_YOU_MEAN.formatted("v/ops/agent/cancel-task")).entrySet()) {
			String op = expected.getKey();
			var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> invoke("v/ops/scheduler/schedule",
				Maps.of(s("operation"), s(op), s("after"), CVMLong.create(HOUR))));
			assertEquals(JobManager.CANNOT_RESOLVE_OPERATION + op + expected.getValue(), refused.getCause().getMessage());
		}
		assertTrue(engine.gridScheduler().list(ctx).isEmpty(), "nothing was scheduled");
	}

	@Test
	public void testScheduleThenTrigger() throws Exception {
		ACell echoInput = Maps.of(s("hello"), s("world"));
		ACell scheduled = invoke("v/ops/scheduler/schedule", Maps.of(
			s("operation"), s("v/test/ops/echo"),
			s("input"), echoInput,
			s("after"), CVMLong.create(HOUR)));
		ACell handle = RT.getIn(scheduled, s("handle"));
		assertNotNull(handle, "schedule must return a handle");

		ACell triggered = invoke("v/ops/scheduler/trigger", Maps.of(s("handle"), handle));
		assertEquals(CVMBool.TRUE, RT.getIn(triggered, s("triggered")));
		assertEquals(echoInput, RT.getIn(triggered, s("result")),
			"trigger should return the fired echo op's result");
	}

	@Test
	public void testListThenCancel() throws Exception {
		ACell scheduled = invoke("v/ops/scheduler/schedule", Maps.of(
			s("operation"), s("v/test/ops/echo"),
			s("after"), CVMLong.create(HOUR)));
		ACell handle = RT.getIn(scheduled, s("handle"));

		ACell listed = invoke("v/ops/scheduler/list", Maps.empty());
		AVector<?> events = (AVector<?>) RT.getIn(listed, s("events"));
		assertEquals(1, events.count(), "list should show the one scheduled event");

		ACell cancelled = invoke("v/ops/scheduler/cancel", Maps.of(s("handle"), handle));
		assertEquals(CVMBool.TRUE, RT.getIn(cancelled, s("cancelled")));

		ACell listed2 = invoke("v/ops/scheduler/list", Maps.empty());
		assertEquals(0, ((AVector<?>) RT.getIn(listed2, s("events"))).count());
	}

	/** The handle round-trips as a hex string (the REST/JSON representation). */
	@Test
	public void testHandleAsHexString() throws Exception {
		ACell scheduled = invoke("v/ops/scheduler/schedule", Maps.of(
			s("operation"), s("v/test/ops/echo"),
			s("input"), s("ping"),
			s("after"), CVMLong.create(HOUR)));
		ACell handle = RT.getIn(scheduled, s("handle"));

		AString handleStr = Strings.create(handle.toString());   // "0x..."
		ACell triggered = invoke("v/ops/scheduler/trigger", Maps.of(s("handle"), handleStr));
		assertEquals(CVMBool.TRUE, RT.getIn(triggered, s("triggered")));
		assertEquals(s("ping"), RT.getIn(triggered, s("result")));
	}

	@Test
	public void testScheduleRecurringDefaultsFirstFireOneIntervalOut() throws Exception {
		ACell every = Maps.of(s("every"), CVMLong.create(HOUR));
		long before = engine.currentTimestamp().longValue();
		ACell scheduled = invoke("v/ops/scheduler/schedule", Maps.of(
			s("operation"), s("v/test/ops/echo"),
			s("input"), s("tick"),
			s("repeat"), every));
		long time = ((CVMLong) RT.getIn(scheduled, s("time"))).longValue();
		assertTrue(time >= before + HOUR, "with neither time nor after, the first fire is one interval out");
		assertEquals(every, RT.getIn(scheduled, s("repeat")), "the canonical spec is echoed back");

		ACell listed = invoke("v/ops/scheduler/list", Maps.empty());
		@SuppressWarnings("unchecked")
		AVector<ACell> events = (AVector<ACell>) RT.getIn(listed, s("events"));
		assertEquals(1, events.count());
		assertEquals(every, RT.getIn(events.get(0), s("repeat")));
		assertEquals(CVMBool.FALSE, RT.getIn(events.get(0), s("track")),
			"the shared test venue has no tracking policy, so the default is transient");

		ACell cancelled = invoke("v/ops/scheduler/cancel",
			Maps.of(s("handle"), RT.getIn(scheduled, s("handle"))));
		assertEquals(CVMBool.TRUE, RT.getIn(cancelled, s("cancelled")));
	}

	@Test
	public void testScheduleRejectsMalformedRepeatAndTrack() {
		assertThrows(java.util.concurrent.ExecutionException.class, () -> invoke("v/ops/scheduler/schedule",
			Maps.of(s("operation"), s("v/test/ops/echo"), s("repeat"), CVMLong.create(HOUR))),
			"repeat must be an object, not a bare interval");
		assertThrows(java.util.concurrent.ExecutionException.class, () -> invoke("v/ops/scheduler/schedule",
			Maps.of(s("operation"), s("v/test/ops/echo"), s("repeat"), Maps.of(s("cron"), s("0 9 * * *")))),
			"unknown recurrence forms are rejected");
		assertThrows(java.util.concurrent.ExecutionException.class, () -> invoke("v/ops/scheduler/schedule",
			Maps.of(s("operation"), s("v/test/ops/echo"), s("after"), CVMLong.create(HOUR), s("track"), s("yes"))),
			"track must be a boolean");
	}

	@Test
	public void testListDescribesEachEvent() throws Exception {
		ACell echoInput = Maps.of(s("hello"), s("world"));
		ACell scheduled = invoke("v/ops/scheduler/schedule", Maps.of(
			s("operation"), s("v/test/ops/echo"),
			s("input"), echoInput,
			s("after"), CVMLong.create(HOUR),
			s("description"), s("Say hello every so often")));

		ACell listed = invoke("v/ops/scheduler/list", Maps.empty());
		@SuppressWarnings("unchecked")
		AVector<ACell> events = (AVector<ACell>) RT.getIn(listed, s("events"));
		assertEquals(1, events.count());
		ACell event = events.get(0);
		assertEquals(did, RT.getIn(event, Fields.CALLER));
		assertEquals(echoInput, RT.getIn(event, s("input")));
		assertEquals(s("Say hello every so often"), RT.getIn(event, s("description")));
		assertTrue(RT.getIn(event, s("created")) instanceof CVMLong);

		invoke("v/ops/scheduler/cancel", Maps.of(s("handle"), RT.getIn(scheduled, s("handle"))));
	}

	@Test
	public void testScheduleRejectsMalformedDescription() {
		ExecutionException notString = assertThrows(ExecutionException.class, () -> invoke(
			"v/ops/scheduler/schedule", Maps.of(s("operation"), s("v/test/ops/echo"),
				s("after"), CVMLong.create(HOUR), s("description"), CVMLong.create(7))));
		assertTrue(String.valueOf(notString.getCause().getMessage()).contains(Scheduler.DESCRIPTION_NOT_STRING),
			String.valueOf(notString.getCause()));

		ExecutionException tooLong = assertThrows(ExecutionException.class, () -> invoke(
			"v/ops/scheduler/schedule", Maps.of(s("operation"), s("v/test/ops/echo"),
				s("after"), CVMLong.create(HOUR),
				s("description"), s("d".repeat(Scheduler.MAX_DESCRIPTION_CHARS + 1)))));
		assertTrue(String.valueOf(tooLong.getCause().getMessage()).contains(Scheduler.DESCRIPTION_TOO_LONG),
			String.valueOf(tooLong.getCause()));
	}

	/** The published schema states the same bound the scheduler enforces. */
	@Test
	public void testScheduleSchemaDeclaresDescriptionBound() {
		ACell meta = engine.resolveAsset(s("v/ops/scheduler/schedule")).meta();
		assertEquals(CVMLong.create(Scheduler.MAX_DESCRIPTION_CHARS),
			RT.getIn(meta, s("operation"), s("input"), s("properties"), s("description"), s("maxLength")));
	}

	@Test
	public void testScheduleRequiresOperation() {
		var f = engine.jobs().invokeInternal("v/ops/scheduler/schedule",
			Maps.of(s("after"), CVMLong.create(HOUR)), ctx);
		assertThrows(java.util.concurrent.ExecutionException.class,
			() -> f.get(5, TimeUnit.SECONDS),
			"schedule without an 'operation' must fail");
	}
}
