package covia.venue.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.etch.EtchStore;
import covia.test.DurabilityTest;
import covia.venue.TestTemp;
import covia.venue.server.StartupCollection.Step;

/**
 * A process that dies during a start-up collection leaves a store the next
 * start opens (covia#614): while copying, and after each step. The child halts
 * itself, which runs no shutdown hook and closes no file.
 */
@DurabilityTest
public class StartupCollectionCrashTest {

	private static final String COPYING = "COPYING";
	private static final int HALTED = 3;

	/** Collects {@code args[0]}, keeping the old file, and halts at {@code args[1]}. */
	public static void main(String[] args) throws Exception {
		File file = new File(args[0]);
		String last = args[1];
		if (last.equals(COPYING)) {
			Thread watcher = new Thread(() -> {
				while (true) {
					File[] files = StartupCollectionTest.workingDirectory(file).listFiles();
					if (files != null) for (File f : files) {
						if (f.getName().endsWith(".partial") && f.length() > 0) Runtime.getRuntime().halt(HALTED);
					}
				}
			});
			watcher.setDaemon(true);
			watcher.start();
		}
		new StartupCollection(EtchStore.create(file), file, null, true, step -> {
			if (step.name().equals(last)) Runtime.getRuntime().halt(HALTED);
		}).run();
	}

	@Test
	public void theNextStartOpensTheStore() throws Exception {
		Map<String, Process> children = new LinkedHashMap<>();
		Map<String, File> files = new LinkedHashMap<>();
		ACell root = null;
		try {
			for (String last : new String[] {COPYING, "COPIED", "CLOSED", "LINKED", "REPLACED"}) {
				File file = TestTemp.etchFile("collection-crash");
				root = StartupCollectionTest.writeStore(file, null);
				files.put(last, file);
				children.put(last, new ProcessBuilder(
					Path.of(System.getProperty("java.home"), "bin", "java").toString(),
					"-cp", System.getProperty("java.class.path"),
					StartupCollectionCrashTest.class.getName(), file.getPath(), last)
					.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
			}
			for (Map.Entry<String, Process> child : children.entrySet()) {
				String last = child.getKey();
				File file = files.get(last);
				assertTrue(child.getValue().waitFor(60, TimeUnit.SECONDS), last);
				assertEquals(HALTED, child.getValue().exitValue(), last);
				assertTrue(StartupCollectionTest.workingDirectory(file).isDirectory(), last);
				// Dying while copying leaves what dying before the copy is checked does.
				Step step = last.equals(COPYING) ? Step.COPIED : Step.valueOf(last);
				StartupCollectionTest.assertNextStartOpens(file, root, step, true);
			}
		} finally {
			for (Process child : children.values()) child.destroyForcibly();
		}
	}
}
