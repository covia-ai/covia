package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Maps;
import convex.core.data.Refs;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.exceptions.MissingDataException;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import convex.lattice.cursor.Cursors;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.lattice.CoviaPath;
import covia.venue.server.VenueServer;

/**
 * Startup garbage collection of the venue's Etch store (covia#451): with
 * {@code etch.gc.onStart} the venue collects the store before it serves —
 * unreachable data goes, root state stays, both handles close cleanly so a
 * plain relaunch opens the collected file. The failed-cycle path lives in
 * {@link covia.venue.server.StartupCollectionFailureTest}, which must run
 * alone, and the crashes in {@link covia.venue.server.StartupCollectionTest}.
 *
 * <p>Venue launches are the expensive part, so each story runs as one
 * scenario on one store and launches only the start-ups it checks; state is
 * laid down or read back on a bare {@link EtchStore} where no start-up is
 * under test, and the edge cases use no venue at all.</p>
 */
public class EtchGcOnStartTest {

	private static final String SEED_HEX =
		"6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a";
	private static final AString USER = Strings.create("did:key:z6Mk-test-etch-gc");
	private static final AString GC = Strings.intern("gc");
	private static final AString ON_START = Strings.intern("onStart");

	private static AMap<AString, ACell> config(String storePath, boolean gcOnStart) {
		AMap<AString, ACell> cfg = Maps.of(
			Config.PORT, 0,
			Config.STORE, Strings.create(storePath),
			Config.SEED, Strings.create(SEED_HEX),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true));
		if (gcOnStart) cfg = cfg.assoc(Config.ETCH, Maps.of(GC, Maps.of(ON_START, true)));
		return cfg;
	}

	private static void write(VenueServer v, String path, ACell value) throws Exception {
		write(v.getEngine(), path, value);
	}

	private static void write(Engine engine, String path, ACell value) throws Exception {
		engine.jobs().invokeInternal("v/ops/covia/write",
			Maps.of(Fields.PATH, path, Fields.VALUE, value), RequestContext.of(USER))
			.get(5, TimeUnit.SECONDS);
	}

	/** The venue's key pair, from {@link #SEED_HEX}. */
	private static AKeyPair venueKey() {
		return AKeyPair.create(Blob.fromHex(SEED_HEX));
	}

	/** A value in {@link #USER}'s workspace as a store holds it, read with no venue running. */
	private static ACell stored(EtchStore store, String key) throws Exception {
		AKeyPair venue = venueKey();
		VenueState state = VenueState.fromRoot(Cursors.root(store.getRootData()), venue.getAccountKey(),
			venue::signData, VenueContext.SYSTEM);
		return state.users().user(USER).workspace().read(CoviaPath.parse(key));
	}

	private static ACell read(VenueServer v, String path) throws Exception {
		ACell read = v.getEngine().jobs().invokeInternal("v/ops/covia/read",
			Maps.of(Fields.PATH, path), RequestContext.of(USER)).get(5, TimeUnit.SECONDS);
		return RT.getIn(read, Fields.VALUE);
	}

	/** A non-embedded string: longer than the embedding limit, so it is its own entry. */
	private static AString big(String tag) {
		return Strings.create(tag + "-" + "x".repeat(200));
	}

	/**
	 * Persists trees nothing references into a store — garbage by the
	 * retention contract — and returns the file's data length.
	 */
	static long addGarbage(File file) throws Exception {
		EtchStore store = EtchStore.create(file);
		try {
			for (int i = 0; i < 40; i++) {
				AVector<ACell> junk = Vectors.empty();
				for (int j = 0; j < 50; j++) junk = junk.conj(big("garbage-" + i + "-" + j));
				Cells.persist(junk, store);
			}
			store.flush();
			return store.getEtch().getDataLength();
		} finally {
			store.close();
		}
	}

	/**
	 * With the flag, a venue collects its store before it serves: the garbage
	 * goes, the root state stays, and the venue writes and flushes on the
	 * collected store. Both handles of the cycle close cleanly, so the store
	 * opens again; a relaunch without the flag sees everything and collects
	 * nothing.
	 *
	 * <p>The root beside the garbage is laid down by the venue's engine on the
	 * bare store, with no server: only the two start-ups whose behaviour is
	 * checked launch one.</p>
	 */
	@Test
	public void collectsAtStartupAndKeepsState() throws Exception {
		File file = TestTemp.etchFile("etch-gc-onstart");
		String storePath = file.getAbsolutePath().replace('\\', '/');
		long garbage = addGarbage(file);
		AString value = Strings.create("survives collection");

		// 1. The venue's root beside the garbage.
		long before;
		EtchStore seeded = EtchStore.create(file);
		try {
			CoviaApplication application = TestEngine.application(seeded);
			Engine engine = application.mount(venueKey(), config(storePath, false)).launch();
			try {
				write(engine, "w/gc-proof", value);
			} finally {
				engine.close();
				application.host().close();
			}
			before = seeded.getEtch().getDataLength();
		} finally {
			seeded.close();
		}

		// 2. Flag on: collected before serving; root state intact; the venue
		// writes and flushes normally on the collected store.
		VenueServer collected = VenueServer.launch(config(storePath, true));
		try {
			assertEquals(value, read(collected, "w/gc-proof"), "root state must survive collection");
			EtchStore store = (EtchStore) collected.getStore();
			assertFalse(store.isGCInProgress());
			collected.getEngine().flush();
			long after = store.getEtch().getDataLength();
			assertTrue(after < before, "collected store must be smaller: " + after + " vs " + before);
			assertTrue(before - after > garbage / 2,
				"the garbage must be what went: reclaimed " + (before - after) + " of " + garbage);
			write(collected, "w/after-gc", Strings.create("ok"));
			collected.getEngine().flush();
		} finally {
			collected.close();
		}

		// 3. Both handles were closed cleanly: the store opens again (adopted
		// under the base name, or the collected file directly while mappings
		// pin the old one) to take fresh garbage, and a relaunch without the
		// flag sees everything and leaves that garbage where it is.
		long withGarbage = addGarbage(file);
		VenueServer again = VenueServer.launch(config(storePath, false));
		try {
			assertEquals(value, read(again, "w/gc-proof"));
			assertEquals(Strings.create("ok"), read(again, "w/after-gc"));
			assertTrue(((EtchStore) again.getStore()).getEtch().getDataLength() >= withGarbage,
				"without the flag the store must not shrink");
		} finally {
			again.close();
		}
	}

	@Test
	public void storeWithoutARootIsSkipped() throws Exception {
		File f = TestTemp.etchFile("etch-gc-fresh");
		EtchStore store = EtchStore.create(f);
		try {
			assertSame(store, VenueServer.collectAtStartup(store, f, null),
				"nothing to collect: the same handle boots");
			assertFalse(store.isGCInProgress());
		} finally {
			store.close();
		}
	}

	/**
	 * With {@code retainSuperseded}, start-up collection keeps the store as it
	 * was as one checkpoint file beside it: a copy of the checkpoint holds the
	 * state from before the collection, and the live store, written after it,
	 * starts again beside the checkpoint with the newer state and without
	 * changing a byte of it. The copy is read as a bare store; the relaunch is
	 * the start-up beside a checkpoint, so it stays.
	 */
	@Test
	public void startupRetentionKeepsIndependentRecoveryName() throws Exception {
		File file = TestTemp.etchFile("etch-gc-retained");
		AMap<AString, ACell> cfg = config(file.getAbsolutePath(), false);
		VenueServer original = VenueServer.launch(cfg);
		try { write(original, "w/checkpoint", Strings.create("before")); }
		finally { original.close(); }
		AMap<AString, ACell> retained = cfg.assoc(Config.ETCH,
			Maps.of(GC, Maps.of(ON_START, true, "retainSuperseded", true)));
		VenueServer live = VenueServer.launch(retained);
		File[] backups;
		try {
			backups = file.getParentFile().listFiles((dir, name) -> name.contains(".checkpoint-"));
			assertNotNull(backups);
			assertEquals(1, backups.length);
			write(live, "w/checkpoint", Strings.create("after"));
		} finally { live.close(); }
		byte[] bytes = java.nio.file.Files.readAllBytes(backups[0].toPath());
		File restore = new File(file.getParentFile(), "restore.etch");
		java.nio.file.Files.copy(backups[0].toPath(), restore.toPath());
		try (EtchStore restored = EtchStore.create(restore)) {
			ACell root = restored.getRootData();
			try {
				Refs.visitAllRefs(root.getRef(), r -> { });
			} catch (MissingDataException e) {
				fail("the checkpoint copy lacks part of its state: " + Refs.printMissingTree(root));
			}
			assertEquals(Strings.create("before"), stored(restored, "checkpoint"));
		}
		VenueServer reopened = VenueServer.launch(cfg);
		try { assertEquals(Strings.create("after"), read(reopened, "w/checkpoint")); }
		finally { reopened.close(); }
		assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(backups[0].toPath()));
	}

	@Test
	public void gcBlockIsValidatedFailClosed() {
		assertTrue(new Config(Maps.of(Config.ETCH, Maps.of(GC, Maps.of(ON_START, true)))).isEtchGcOnStart());
		assertFalse(new Config(Maps.of(Config.ETCH, Maps.of(GC, Maps.of(ON_START, false)))).isEtchGcOnStart());
		assertFalse(new Config(Maps.empty()).isEtchGcOnStart());
		assertThrows(ConfigurationException.class, () -> new Config(
			Maps.of(Config.ETCH, Maps.of(GC, Maps.of(ON_START, Strings.create("yes"))))));
		assertThrows(ConfigurationException.class, () -> new Config(
			Maps.of(Config.ETCH, Maps.of(GC, Maps.of(Strings.intern("onstart"), true)))));
		assertThrows(ConfigurationException.class, () -> new Config(
			Maps.of(Config.ETCH, Maps.of(GC, true))));
	}

	/**
	 * A deleted profile's data is gone from the store once start-up collection
	 * has run: the collecting start-up does not bring the account back from its
	 * bootstrap declaration, and no byte of the profile is left in the collected
	 * file. An account made again under the same name is not given the erased
	 * account's bootstrap key at the next start-up, which is why that start-up
	 * stays; the profile is made and deleted in one run, and made again in the
	 * collecting one.
	 */
	@Test
	public void deletedProfileLeavesCollectedStoreAndStaysDeletedOnRestart() throws Exception {
		File file = TestTemp.etchFile("user-erasure-gc");
		String marker = "erased-" + java.util.UUID.randomUUID() + "@example.test";
		AString id = Strings.create("erasure");
		var key = convex.auth.ucan.UCAN.toDIDKey(convex.core.crypto.AKeyPair.generate().getAccountKey());
		AMap<AString, ACell> cfg = config(file.getAbsolutePath(), false)
			.assoc(Config.HOSTNAME, Strings.create("erasure.example"))
			.assoc(Config.USERS, Maps.of(Config.AUTO_CREATE, false, Config.BOOTSTRAP,
				Maps.of(id, Maps.of(Fields.AUTHENTICATION_KEYS, Vectors.of(key)))));
		AString did;
		VenueServer venue = VenueServer.launch(cfg);
		try {
			Engine engine = venue.getEngine();
			did = engine.managedUserDID(id);
			engine.getAuth().updateUser(id, row -> row.assoc(Fields.EMAIL, Strings.create(marker)));
			engine.flush();
			engine.deleteUser(engine.venueContext(), did);
		} finally { venue.close(); }
		// Deleting the profile leaves its bytes in the file until a collection.
		assertTrue(new String(java.nio.file.Files.readAllBytes(file.toPath()),
			java.nio.charset.StandardCharsets.ISO_8859_1).contains(marker));
		AMap<AString, ACell> gcConfig = cfg.assoc(Config.ETCH, Maps.of(GC, Maps.of(ON_START, true)));
		VenueServer collected = VenueServer.launch(gcConfig);
		File live;
		try {
			Engine engine = collected.getEngine();
			assertNull(engine.getVenueState().users().user(did));
			assertNull(engine.getAuth().getUser(id));
			assertThrows(covia.exception.AuthException.class, () -> engine.admitUser(did));
			live = ((EtchStore) collected.getStore()).getFile();
			engine.jobs().invokeInternal("v/ops/user/create", Maps.of("username", id),
				engine.venueContext()).get(5, TimeUnit.SECONDS);
		} finally { collected.close(); }
		assertFalse(new String(java.nio.file.Files.readAllBytes(live.toPath()),
			java.nio.charset.StandardCharsets.ISO_8859_1).contains(marker));
		VenueServer restarted = VenueServer.launch(cfg);
		try {
			assertNotNull(restarted.getEngine().getVenueState().users().user(did));
			assertFalse(restarted.getEngine().getAuth().isAuthenticationKeyActive(id, key),
				"an old bootstrap declaration cannot reinstall the erased account's key");
		} finally { restarted.close(); }
	}
}
