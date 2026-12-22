package covia.venue.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Ref;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.etch.EtchStore;
import covia.venue.TestLogs;
import covia.venue.TestTemp;
import covia.venue.server.StartupCollection.Step;

/**
 * A startup collection that fails must boot the venue on the untouched
 * original store (covia#451). The product logs that failure at ERROR — right
 * for an operator, noise in a passing build — so this runs alone with the
 * logger silenced (see {@link TestLogs}).
 */
@Isolated
public class StartupCollectionFailureTest {

	@Test
	public void failedCopyBootsOnTheOriginalStore() throws Exception {
		// A root whose children were never written: the copy meets missing
		// data, so it must be dropped and the original store kept.
		File f = TestTemp.etchFile("etch-gc-broken");
		AVector<ACell> tree = Vectors.of(
			Strings.create("left-" + "x".repeat(200)), Strings.create("right-" + "x".repeat(200)));
		EtchStore broken = EtchStore.create(f);
		broken.storeTopRef(tree.getRef(), Ref.STORED, null); // top entry only
		broken.getEtch().setRootHash(tree.getHash());
		broken.flush();
		broken.close();

		EtchStore store = EtchStore.create(f);
		try {
			TestLogs.quiet(StartupCollection.class, () -> {
				assertSame(store, VenueServer.collectAtStartup(store, f, null),
					"a failed copy boots on the original store");
			});
			assertEquals(tree.getHash(), store.getRootHash(), "the original root is untouched");
			assertFalse(StartupCollectionTest.workingDirectory(f).exists(), "and nothing is left beside it");
		} finally {
			store.close();
		}
	}

	@Test
	public void failedReplacementReopensTheOriginalStore() throws Exception {
		File f = TestTemp.etchFile("etch-gc-unreplaced");
		ACell root = StartupCollectionTest.writeStore(f, null);
		long length = f.length();
		EtchStore store = EtchStore.create(f);
		Path copy = StartupCollectionTest.workingDirectory(f).toPath().resolve(StartupCollection.COLLECTED);
		StartupCollection collection = new StartupCollection(store, f, null, true, step -> {
			if (step != Step.LINKED) return;
			try {
				Files.delete(copy);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		});
		TestLogs.quiet(StartupCollection.class, () -> {
			try (EtchStore running = collection.run()) {
				assertEquals(root, running.getRootData());
			}
		});
		assertEquals(length, f.length(), "the store is the file it was");
		assertFalse(StartupCollectionTest.workingDirectory(f).exists());
		assertEquals(0, StartupCollectionTest.checkpoints(f).length, "the store in use is not kept as a checkpoint");
	}
}
