package covia.venue.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.etch.EtchConfig;
import convex.etch.EtchStore;
import covia.venue.Config;
import covia.venue.TestTemp;
import covia.venue.server.StartupCollection.Step;

/**
 * What a start-up collection does to the files (covia#614): stopped after any
 * step, it leaves a store that opens with everything in it and nothing beside
 * it once the next start has cleared up. {@link StartupCollectionCrashTest}
 * does the same with processes that die.
 */
public class StartupCollectionTest {

	/** Stops a collection where it is; an Error, so the collection doesn't handle it. */
	@SuppressWarnings("serial")
	private static final class Stopped extends Error {
	}

	/** Between the size of {@link #writeStore}'s store and what is left of it once collected. */
	private static final long COLLECTED_BELOW = 1_000_000;

	/** Writes a store holding some garbage and a root, and returns the root. */
	static ACell writeStore(File file, EtchConfig config) throws Exception {
		try (EtchStore store = (config != null) ? EtchStore.create(file, config) : EtchStore.create(file)) {
			store.setRootData(tree("superseded", 5000));
			store.flush();
			ACell root = tree("kept", 200);
			store.setRootData(root);
			return root;
		}
	}

	/** Entries too long to be embedded, so that each is one of its own. */
	static ACell tree(String tag, int size) {
		AVector<ACell> entries = Vectors.empty();
		for (int i = 0; i < size; i++) entries = entries.conj(Strings.create(tag + "-" + i + "-" + "x".repeat(200)));
		return entries;
	}

	static File workingDirectory(File store) {
		return new File(store.getPath() + StartupCollection.DIRECTORY);
	}

	static File[] checkpoints(File store) {
		return store.getParentFile().listFiles((dir, name) -> name.startsWith(store.getName() + ".checkpoint-"));
	}

	/** Opens the store as the next start does, and checks that it is whole with nothing left over. */
	static void assertNextStartOpens(File file, ACell root, Step last, boolean retained) throws Exception {
		boolean replaced = last == Step.REPLACED;
		try (EtchStore store = EtchStore.create(file)) {
			StartupCollection.clearInterrupted(file);
			assertEquals(root, store.getRootData(), "after " + last);
			long length = store.getEtch().getDataLength();
			assertEquals(replaced, length < COLLECTED_BELOW, "after " + last + ": " + length + " bytes");
		}
		assertFalse(workingDirectory(file).exists(), "after " + last);
		File[] kept = checkpoints(file);
		assertEquals(retained && replaced ? 1 : 0, kept.length, "after " + last);
		if (kept.length > 0) try (EtchStore checkpoint = EtchStore.create(kept[0])) {
			assertEquals(root, checkpoint.getRootData());
			assertTrue(checkpoint.getEtch().getDataLength() > COLLECTED_BELOW, "the checkpoint is the old file");
		}
	}

	@Test
	public void stoppedAfterAnyStepTheNextStartOpensTheStore() throws Exception {
		for (boolean retain : new boolean[] {false, true}) for (Step last : Step.values()) {
			if (last == Step.LINKED && !retain) continue;
			File file = TestTemp.etchFile("collection-stopped");
			ACell root = writeStore(file, null);
			EtchStore store = EtchStore.create(file);
			try {
				StartupCollection collection = new StartupCollection(store, file, null, retain, step -> {
					if (step == last) throw new Stopped();
				});
				assertThrows(Stopped.class, collection::run);
			} finally {
				store.close();
			}
			assertTrue(workingDirectory(file).isDirectory(), "it stopped before clearing up");
			assertNextStartOpens(file, root, last, retain);
		}
	}

	@Test
	public void whatAnInterruptedCollectionLeftDoesNotStopTheNextOne() throws Exception {
		File file = TestTemp.etchFile("collection-again");
		ACell root = writeStore(file, null);
		Files.createDirectory(workingDirectory(file).toPath());
		Files.write(workingDirectory(file).toPath().resolve(".etch-checkpoint-1.partial"), new byte[100]);
		try (EtchStore store = EtchStore.create(file);
				EtchStore collected = VenueServer.collectAtStartup(store, file, null)) {
			assertNotSame(store, collected);
			assertEquals(root, collected.getRootData());
		}
		assertNextStartOpens(file, root, Step.REPLACED, false);
	}

	@Test
	public void theCollectedStoreKeepsItsAccessItsLinkAndItsKey() throws Exception {
		assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		EtchConfig config = new Config(Maps.of(Config.ETCH, Maps.of(
			"version", 3, "cipher", "aes-256-ctr", "key", "5b".repeat(32)))).getEtchConfig();
		File file = TestTemp.etchFile("collection-access");
		ACell root = writeStore(file, config);
		Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r-----"));
		Path link = Files.createSymbolicLink(TestTemp.dir("collection-link").resolve("venue.etch"), file.toPath());
		EtchStore store = EtchStore.create(link.toFile(), config);
		try (EtchStore collected = VenueServer.collectAtStartup(store, link.toFile(), config)) {
			assertNotSame(store, collected);
			assertEquals(root, collected.getRootData());
		}
		assertTrue(Files.isSymbolicLink(link), "the store is replaced where it is, not its link");
		assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())));
		assertThrows(java.io.IOException.class, () -> EtchStore.create(file).close(), "still encrypted");
	}

	/**
	 * A file an online collection made, still waiting to take the store's name,
	 * is left alone: replacing the store's own name would lose it.
	 */
	@Test
	public void aStoreRunningUnderAnotherNameIsNotCollected() throws Exception {
		File file = TestTemp.etchFile("collection-deferred");
		writeStore(file, null);
		File current = new File(file.getParentFile(), "elsewhere.etch");
		writeStore(current, null);
		try (EtchStore store = EtchStore.create(current)) {
			assertSame(store, VenueServer.collectAtStartup(store, file, null));
		}
	}
}
