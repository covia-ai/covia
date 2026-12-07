package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import covia.adapter.TestAdapter;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;

/**
 * The job lifecycle log (covia#754): with {@code logging.jobs} on, a recorded
 * Job logs one line when it is created and one per status it moves to, naming
 * its operation, caller and outcome but never its input, output or error
 * text; with it off, nothing.
 */
@Isolated("captures the JOBS logger process-wide")
public class JobLogTest {

	private static final AString HOLD = Strings.create("v/test/ops/hold");
	private static final AString ERROR = Strings.create("v/test/ops/error");
	private static final AString ECHO = Strings.create("v/test/ops/echo");

	private static Engine engine;

	private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
	private Level savedLevel;
	private boolean savedAdditivity;

	@BeforeAll
	static void start() {
		engine = Engine.createTemp(Maps.of(
			Config.HOSTNAME, Strings.create("jobs.example.com"),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.LOGGING, Maps.of(Config.JOB_LOGGING, true)));
		Engine.addDemoAssets(engine);
	}

	@AfterAll
	static void close() {
		engine.close();
	}

	@BeforeEach
	void capture() {
		captured.start();
		Logger l = (Logger) LoggerFactory.getLogger(JobLog.LOGGER);
		savedLevel = l.getLevel();
		savedAdditivity = l.isAdditive();
		l.setLevel(Level.INFO);
		l.setAdditive(false);
		l.addAppender(captured);
	}

	@AfterEach
	void release() {
		Logger l = (Logger) LoggerFactory.getLogger(JobLog.LOGGER);
		l.detachAppender(captured);
		l.setLevel(savedLevel);
		l.setAdditive(savedAdditivity);
		captured.stop();
	}

	/** The captured events of one Job, in order, each as its key-value pairs. */
	private List<Map<String, String>> eventsOf(Job job) {
		String id = String.valueOf(job.getID());
		return captured.list.stream()
			.map(JobLogTest::fields)
			.filter(f -> id.equals(f.get(JobLog.K_JOB)))
			.toList();
	}

	private static Map<String, String> fields(ILoggingEvent e) {
		Map<String, String> f = new HashMap<>();
		List<KeyValuePair> kvps = e.getKeyValuePairs();
		if (kvps != null) for (KeyValuePair kv : kvps) f.put(kv.key, String.valueOf(kv.value));
		return f;
	}

	private static void awaitFinished(Job job) {
		TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> "job did not finish");
	}

	@Test
	public void eachTransitionLogsOnceWithoutContent(TestInfo info) throws Exception {
		AString alice = TestEngine.uniqueDID(info);
		RequestContext ctx = RequestContext.of(alice);
		String gateName = "joblog-" + alice;
		String secretInput = "input-content-" + alice;
		String secretOutput = "output-content-" + alice;
		Job job;
		try (TestAdapter.TestGate gate = TestAdapter.createGate(gateName)) {
			job = engine.jobs().invokeOperation(HOLD,
				Maps.of("gate", gateName, "note", secretInput, Fields.RESULT, secretOutput), ctx);
			assertTrue(gate.awaitEntered(10, TimeUnit.SECONDS), "the job is running");
			gate.release();
			awaitFinished(job);
		}
		assertEquals(Status.COMPLETE, job.getStatus());

		List<Map<String, String>> events = eventsOf(job);
		assertEquals(List.of(JobLog.CREATED, JobLog.STATUS, JobLog.FINISHED),
			events.stream().map(e -> e.get(JobLog.K_EVENT)).toList(), "one line per transition: " + events);
		assertEquals(List.of(Status.PENDING.toString(), Status.STARTED.toString(), Status.COMPLETE.toString()),
			events.stream().map(e -> e.get(JobLog.K_STATUS)).toList());
		assertNull(events.get(0).get(JobLog.K_FROM));
		assertEquals(Status.PENDING.toString(), events.get(1).get(JobLog.K_FROM));
		assertEquals(Status.STARTED.toString(), events.get(2).get(JobLog.K_FROM));

		for (Map<String, String> e : events) {
			assertEquals("jobs.example.com", e.get(JobLog.K_VENUE));
			assertEquals(HOLD.toString(), e.get(JobLog.K_OPERATION));
			assertEquals(alice.toString(), e.get(JobLog.K_CALLER));
			assertEquals(alice.toString(), e.get(JobLog.K_OWNER));
			for (String value : e.values()) {
				assertFalse(value.contains(secretInput), "no input in " + e);
				assertFalse(value.contains(secretOutput), "no output in " + e);
			}
		}
		Map<String, String> finished = events.get(2);
		assertNotNull(finished.get(JobLog.K_DURATION_MS), "a finished job says how long it took");
		assertTrue(Long.parseLong(finished.get(JobLog.K_DURATION_MS)) >= 0);
		assertNull(events.get(1).get(JobLog.K_DURATION_MS), "only a finished job has a duration");
	}

	@Test
	public void aFailureLogsItsStatusButNotItsMessage(TestInfo info) {
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		String message = "failure-text-" + ctx.getUserDID();
		Job job = engine.jobs().invokeOperation(ERROR, Maps.of("message", message), ctx);
		awaitFinished(job);
		assertEquals(Status.FAILED, job.getStatus());

		List<Map<String, String>> events = eventsOf(job);
		Map<String, String> last = events.get(events.size() - 1);
		assertEquals(JobLog.FINISHED, last.get(JobLog.K_EVENT));
		assertEquals(Status.FAILED.toString(), last.get(JobLog.K_STATUS));
		assertEquals(1, events.stream().filter(e -> JobLog.FINISHED.equals(e.get(JobLog.K_EVENT))).count(),
			"a job finishes once: " + events);
		for (Map<String, String> e : events) {
			for (String value : e.values()) assertFalse(value.contains(message), "no error text in " + e);
		}
	}

	@Test
	public void offByDefault(TestInfo info) {
		assertFalse(TestEngine.ENGINE.jobLog().enabled());
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID(info));
		Job job = TestEngine.ENGINE.jobs().invokeOperation(ECHO, Maps.of("x", 1), ctx);
		awaitFinished(job);
		assertTrue(eventsOf(job).isEmpty(), "a venue without logging.jobs logs no job lines");
	}
}
