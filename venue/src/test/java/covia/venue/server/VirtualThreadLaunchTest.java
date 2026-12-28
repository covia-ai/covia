package covia.venue.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import covia.api.Fields;
import covia.test.IntegrationTest;
import covia.venue.Config;

/**
 * A venue launched from a virtual thread starts and stops with one processor.
 * On Java 21 to 23 a monitor held while Jetty starts keeps the only carrier
 * thread, and the start never ends; so this runs in a JVM given one processor.
 */
@IntegrationTest
public class VirtualThreadLaunchTest {

	@Test
	void startsOnVirtualThreadsWithOneProcessor() throws Exception {
		Process child = new ProcessBuilder(
				Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-XX:ActiveProcessorCount=1", "-cp", System.getProperty("java.class.path"),
				Child.class.getName())
			.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
		try {
			assertTrue(child.waitFor(60, TimeUnit.SECONDS), "the venue did not start and stop");
			assertEquals(0, child.exitValue());
		} finally {
			child.destroyForcibly();
		}
	}

	/** Launches one venue with {@code launchAsync}, then one from a virtual thread. */
	public static final class Child {
		public static void main(String[] args) {
			AMap<AString, ACell> config = Maps.of(
				Config.STORE, "temp",
				Fields.PORT, 0);
			VenueServer.launchAsync(config).join().close();
			CompletableFuture.runAsync(() -> VenueServer.launch(config).close(),
				Thread.ofVirtual()::start).join();
			System.exit(0);
		}
	}
}
