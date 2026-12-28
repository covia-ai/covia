package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.etch.EtchStore;
import covia.adapter.AAdapter;
import covia.adapter.agent.GoalTreeContext;
import covia.grid.HexId;
import covia.lattice.Covia;
import covia.lattice.CoviaPath;

/**
 * The upgrade path in process: every release-written store in
 * {@code src/test/resources/migrations} opens with this build through the
 * launch path, and comes out at the current schema with its data readable.
 * One engine per fixture, no HTTP and no restart; {@link VenueStoreMigrationIT}
 * adds those. A new fixture is picked up by adding its archive, with its
 * release's adapter versions in {@link #RELEASE_ADAPTER_VERSIONS}. Fixtures are
 * big, so both are failsafe integration tests.
 */
class VenueUpgradeIT {
	private static final AString K_CONVERSATION = Strings.create("conversation");
	private static final AString K_HISTORY_VERSION = Strings.create("historyVersion");
	private static final AString K_KEY_VERSION = Strings.create("keyVersion");
	private static final AString K_PREV = Strings.create("prev");
	private static final AString K_ACTOR = Strings.create("actor");

	/** Every release fixture, oldest release first: covia-0.9.11.zip before covia-0.10.0.zip. */
	static List<String> fixtures() throws Exception {
		return fixtures("");
	}

	/** The fixtures in a directory below {@code migrations}, named by its path with a trailing slash. */
	static List<String> fixtures(String directory) throws Exception {
		Path dir = Path.of(VenueUpgradeIT.class.getResource("/migrations/" + directory).toURI());
		try (Stream<Path> files = Files.list(dir)) {
			List<String> names = files.map(p -> p.getFileName().toString())
				.filter(n -> n.endsWith(".zip")).sorted(BY_RELEASE).toList();
			assertFalse(names.isEmpty(), "no release fixtures found");
			return names;
		}
	}

	/** The release that wrote a fixture, from its name: covia-0.10.0.zip is 0.10.0's. */
	static String release(String fixture) {
		return fixture.substring("covia-".length(), fixture.length() - ".zip".length());
	}

	/** The adapter state versions each release recorded, so the migrations each fixture starts from are known. */
	private static final Map<String, Map<String, Long>> RELEASE_ADAPTER_VERSIONS = Map.of(
		"0.9.11", Map.of(),
		"0.10.0", Map.of("test", 1L),
		"0.11.0", Map.of("test", 3L, "crypto", 1L),
		"0.12.0", Map.of("test", 3L, "crypto", 1L));

	private static final Comparator<String> BY_RELEASE = Comparator.comparing(
		fixture -> Arrays.stream(release(fixture).split("\\.")).mapToInt(Integer::parseInt).toArray(), Arrays::compare);

	@TestFactory Stream<DynamicTest> releaseStoresUpgradeToTheCurrentSchema() throws Exception {
		return fixtures().stream().map(fixture -> DynamicTest.dynamicTest(fixture,
			() -> upgrade(fixture, TestTemp.dir("upgrade-" + fixture.replace(".zip", "")))));
	}

	private static void upgrade(String fixture, Path dir) throws Exception {
		AMap<AString, ACell> manifest = unpack(fixture, dir);
		AKeyPair key = AKeyPair.create(Blob.fromHex(text(manifest, "venueSeed")));
		Path file = dir.resolve("venue.etch");
		try (EtchStore store = EtchStore.create(file.toFile())) {
			// Before a start: the release's schema, read without writing.
			ACell released = store.getRootData();
			VenueState.StoredVersions stored = VenueState.peekVersions(store, key.getAccountKey()).orElseThrow();
			assertTrue(stored.venue() <= VenueState.CURRENT_VERSION, "a release fixture is never newer than this build");
			assertEquals(RELEASE_ADAPTER_VERSIONS.get(text(manifest, "coviaVersion")), stored.adapters());
			assertEquals(released, store.getRootData(), "peeking writes nothing");

			// An embedder runs its own data steps in the launch hook: Covia's
			// migration has finished by then, every release record converted.
			AtomicBoolean hookRan = new AtomicBoolean();
			AVector<ACell> releaseUsers = RT.ensureVector(manifest.get(Strings.create("users")));
			Engine engine = TestEngine.application(store).mount(key, VenueStoreFixture.config(file)).launch(prepared -> {
				assertEquals(VenueState.CURRENT_VERSION, prepared.getVenueState().version(),
					"the venue is migrated before the embedder's hook runs");
				for (ACell user : releaseUsers) {
					AMap<AString, ACell> job = prepared.getVenueState().users().user(Strings.create(text(user, "did")))
						.jobs().getRecord(id(user, "jobId"));
					assertFalse(job.containsKey(K_PREV) || job.containsKey(K_ACTOR),
						"a release job record is in the current shape when the hook runs: " + job.keySet());
				}
				hookRan.set(true);
				return CompletableFuture.completedFuture(null);
			});
			assertTrue(hookRan.get(), "launch ran the hook");
			try {
				VenueState venue = engine.getVenueState();
				assertEquals(VenueState.CURRENT_VERSION, venue.version());
				for (AAdapter adapter : Engine.builtInAdapters()) {
					if (adapter.stateVersion() > 0) {
						assertEquals(adapter.stateVersion(), venue.adapterVersion(adapter.getName()), adapter.getName());
					}
				}

				// The release's private test adapter value moved, exactly, in the start-up transaction.
				User host = venue.users().user(engine.getDIDString());
				assertNull(host.readInternalPath(CoviaPath.parse("w/adapters/test")));
				AVector<ACell> users = RT.ensureVector(manifest.get(Strings.create("users")));
				String alice = text(users.get(0), "did");
				assertEquals(Maps.of("origin", text(manifest, "coviaVersion")),
					engine.adapterState("test").read("users/" + alice + "/scratch"));
				// The test adapter's synthetic steps past the release's version ran in
				// order; state a release wrote at the current version has no log.
				long releasedTest = RELEASE_ADAPTER_VERSIONS.get(text(manifest, "coviaVersion")).getOrDefault("test", 0L);
				AVector<ACell> ran = convex.core.data.Vectors.empty();
				for (long v = Math.max(2, releasedTest + 1); v <= new covia.adapter.TestAdapter().stateVersion(); v++) {
					ran = ran.conj(CVMLong.create(v));
				}
				assertEquals(ran.isEmpty() ? null : ran,
					engine.adapterState("test").read(covia.adapter.TestAdapter.K_MIGRATIONS.toString()));

				for (ACell user : users) verifyUser(engine, user);

				// Migrating again changes nothing migration owns. The live venue's
				// other regions may move meanwhile (agent write-back, timeline).
				ACell current = venue.get();
				engine.migrate();
				for (var region : List.of(Covia.VERSION, Covia.ADAPTERS, Covia.ADAPTER_VERSIONS, Covia.USER_DELETIONS)) {
					assertSame(RT.getIn(current, region), RT.getIn(venue.get(), region), region.toString());
				}
			} finally {
				engine.close();
			}
		}
	}

	/** One release user's data, through the accessors, with each lazy form converting on use. */
	private static void verifyUser(Engine engine, ACell entry) {
		String name = text(entry, "name");
		AString did = Strings.create(text(entry, "did"));
		RequestContext ctx = RequestContext.of(did);
		User user = engine.getVenueState().users().user(did);
		assertEquals(Strings.create(name), RT.getIn(user.readInternalPath(CoviaPath.parse("w/profile")), "name"));

		// A job written with its prev chain reads as its current state.
		AMap<AString, ACell> job = engine.jobs().getJobData(id(entry, "jobId"), ctx);
		assertEquals(Strings.create("COMPLETE"), job.get(Strings.create("status")));
		assertNull(job.get(Strings.create("prev")), name);

		// A secret at the release's key version decrypts, and its next write
		// takes the current key version.
		SecretStore.Keys keys = SecretStore.keys(engine.getKeyPair());
		SecretStore secrets = user.secrets();
		assertEquals("test-only-" + name, secrets.decrypt(VenueStoreFixture.SECRET, keys).toString());
		secrets.store(VenueStoreFixture.SECRET, "rewritten", keys);
		assertEquals(CVMLong.create(SecretStore.CURRENT_KEY_VERSION),
			RT.getIn(user.get(), "s", VenueStoreFixture.SECRET, K_KEY_VERSION));
		assertEquals("rewritten", secrets.decrypt(VenueStoreFixture.SECRET, keys).toString());

		// A conversation reads through the format-independent accessor, and the
		// next cycle turns a legacy frame into versioned history.
		Blob sid = id(entry, "sessionId");
		String baseline = "baseline message for " + name;
		assertTrue(conversation(user, sid).toString().contains(baseline), name);
		ACell reply = engine.jobs().invokeOperation("v/ops/agent/chat", Maps.of("agentId", VenueStoreFixture.AGENT,
			"sessionId", sid.toHexString(), "message", "upgraded message for " + name), ctx).awaitResult(20_000);
		assertTrue(text(reply, "response").contains("upgraded message for " + name));
		AMap<AString, ACell> frame = rootFrame(user, sid);
		assertEquals(CVMLong.ONE, frame.get(K_HISTORY_VERSION));
		assertFalse(frame.containsKey(K_CONVERSATION));
		String history = conversation(user, sid).toString();
		assertTrue(history.contains(baseline) && history.contains("upgraded message for " + name), history);
	}

	private static AMap<AString, ACell> rootFrame(User user, Blob sid) {
		AMap<AString, ACell> session = user.agent(VenueStoreFixture.AGENT).session(sid).getRecord();
		return RT.ensureMap(RT.ensureVector(session.get(Agent.KEY_FRAMES)).get(0));
	}

	private static AVector<ACell> conversation(User user, Blob sid) {
		return GoalTreeContext.archivedConversation(rootFrame(user, sid));
	}

	static AMap<AString, ACell> unpack(String fixture, Path dir) throws Exception {
		try (var input = VenueUpgradeIT.class.getResourceAsStream("/migrations/" + fixture);
				var archive = new ZipInputStream(input)) {
			for (var entry = archive.getNextEntry(); entry != null; entry = archive.getNextEntry()) {
				assertTrue(entry.getName().equals("venue.etch") || entry.getName().equals("manifest.json"), entry.getName());
				Files.copy(archive, dir.resolve(entry.getName()));
			}
		}
		AMap<AString, ACell> manifest = RT.ensureMap(JSON.parse(Files.readString(dir.resolve("manifest.json"))));
		assertEquals(text(manifest, "storeSha256"), VenueStoreFixture.sha256(dir.resolve("venue.etch")),
			"the fixture's store is the one its release wrote");
		return manifest;
	}

	private static String text(ACell record, String field) {
		return VenueStoreFixture.text(RT.getIn(record, field));
	}

	/** An id a release recorded, as the venue returned it: 0.12.0 writes ids as {@code 0x…}, earlier releases as bare hex. */
	private static Blob id(ACell record, String field) {
		return HexId.parse(Strings.create(text(record, field)));
	}
}
