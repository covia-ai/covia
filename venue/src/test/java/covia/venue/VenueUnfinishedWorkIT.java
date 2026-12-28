package covia.venue;

import static covia.venue.VenueStoreFixture.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.grid.client.VenueHTTP;
import covia.venue.server.VenueServer;

/**
 * Stores a release closed in the middle of its work
 * ({@code src/test/resources/migrations/unfinished}), most of them encrypted: each opens at the current
 * schema, and the work it held ends, waits or carries on as it would after a
 * restart. {@link VenueUpgradeIT}'s fixtures hold finished work only.
 */
class VenueUnfinishedWorkIT {
	private static final String FIXTURES = "unfinished/";

	@TestFactory Stream<DynamicTest> aReleasesUnfinishedWorkSurvivesTheUpgrade() throws Exception {
		return VenueUpgradeIT.fixtures(FIXTURES).stream()
			.map(fixture -> DynamicTest.dynamicTest(fixture, () -> upgrade(fixture)));
	}

	private static void upgrade(String fixture) throws Exception {
		String release = VenueUpgradeIT.release(fixture);
		Path directory = TestTemp.dir("unfinished-" + release);
		AMap<AString, ACell> manifest = VenueUpgradeIT.unpack(FIXTURES + fixture, directory);
		AMap<AString, ACell> jobs = RT.ensureMap(manifest.get(Strings.create("jobs")));
		assertEquals(release, text(RT.getIn(manifest, "coviaVersion")));
		assertEquals(RELEASES.get(release), text(RT.getIn(manifest, "sourceJarSha256")));
		Path store = directory.resolve("venue.etch");
		AMap<AString, ACell> config = CVMBool.TRUE.equals(RT.getIn(manifest, "encrypted")) ? encrypted(store) : config(store);

		VenueServer server = VenueServer.launch(config);
		try {
			assertEquals(text(RT.getIn(manifest, "venueDID")), server.getEngine().getDIDString().toString());
			assertEquals(VenueState.CURRENT_VERSION, server.getEngine().getVenueState().version());
			VenueHTTP client = client(server, "11");
			assertEquals("test-only-alice", text(RT.getIn(run(client, "secret/extract", Maps.of("name", SECRET)), "value")));
			assertEquals(FILE_TEXT, text(RT.getIn(run(client, "dlfs/read",
				Maps.of("drive", "documents", "path", "/notes.txt", "mode", "text")), "content")));

			// 0.9 left a running job for the next start to fail; later releases pause it as they close.
			assertEquals(release.startsWith("0.9.") ? "FAILED" : "PAUSED", status(client, jobs, "running"));
			assertEquals("PAUSED", status(client, jobs, "paused"));

			assertEquals("INPUT_REQUIRED", status(client, jobs, "question"));
			run(client, "hitl/respond", Maps.of("id", jobs.get(Strings.create("question")),
				"outcome", "answer", "answers", Maps.of("ok", true)));
			awaitComplete(client, jobs, "question");

			ACell fired = run(client, "scheduler/trigger", Maps.of("handle", manifest.get(Strings.create("event"))));
			assertEquals(Maps.of("event", "fired"), RT.getIn(fired, "result"));

			if (jobs.containsKey(Strings.create("emptySession"))) {
				AVector<ACell> sessions = RT.ensureVector(RT.getIn(run(client, "agent/sessions", Maps.of("agentId", QUICK)), "sessions"));
				assertEquals(1, sessions.count());
				assertEquals(Blob.EMPTY, Blob.parse(RT.getIn(sessions.get(0), "sessionId")), "the session keeps its empty id");
			}

			// The agent is on its requests again. Without the delay, its next start answers them.
			assertEquals("RUNNING", text(RT.getIn(run(client, "agent/info", Maps.of("agentId", BUSY)), "status")));
			run(client, "agent/update", Maps.of("agentId", BUSY, "config", Maps.of("delay", 0L)));
			server.getEngine().flush();
		} finally {
			server.close();
		}

		server = VenueServer.launch(config);
		try {
			VenueHTTP client = client(server, "11");
			awaitComplete(client, jobs, "request");
			// The agent was given its input before, so there was nothing new to answer.
			assertEquals(Maps.of("completed", null), read(client, "w/answer"),
				"the result goes where its caller asked the old release to write it");
			for (String optional : new String[] {"emptySession", "followed"}) {
				if (jobs.containsKey(Strings.create(optional))) awaitComplete(client, jobs, optional);
			}
			assertEquals(VenueState.CURRENT_VERSION, server.getEngine().getVenueState().version());
		} finally {
			server.close();
		}
	}

	private static String status(VenueHTTP client, AMap<AString, ACell> jobs, String name) throws Exception {
		return text(RT.getIn(client.getJobData(text(jobs.get(Strings.create(name)))).get(20, TimeUnit.SECONDS), "status"));
	}

	private static void awaitComplete(VenueHTTP client, AMap<AString, ACell> jobs, String name) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		String status = status(client, jobs, name);
		while (!status.equals("COMPLETE") && System.nanoTime() < deadline) {
			Thread.sleep(20);
			status = status(client, jobs, name);
		}
		assertEquals("COMPLETE", status, name);
	}
}
