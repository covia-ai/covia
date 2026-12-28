package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import convex.lattice.IndexComponent;
import convex.lattice.LatticeHost;
import convex.lattice.MapComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import covia.adapter.AAdapter;
import covia.adapter.agent.GoalTreeContext;
import covia.lattice.CoviaPath;
import covia.lattice.Workspace;
import covia.test.DurabilityTest;
import covia.venue.server.VenueServer;

/**
 * The surface an embedding application uses, exercised the way GetMine and
 * Tau use it (venue/docs/EMBEDDING.md). A change that breaks one of
 * these calls fails here before it reaches an embedder.
 */
@DurabilityTest
class EmbedderContractTest {
	/** The venue's secret store keys: these venues keep no secret a migration step carries over. */
	private static final SecretStore.Keys NO_SECRETS = SecretStore.keys(AKeyPair.generate());

	static final AString ALICE = Strings.create("did:key:z6MkEmbedderContractAlice");
	static final AString BOB = Strings.create("did:key:z6MkEmbedderContractBob");
	static final String SEED = "7a".repeat(32);
	static final String ADAPTER = "embedder";
	static final Path AREA = CoviaPath.parse("embedder");
	static final Path RECORD_PATH = CoviaPath.parse("embedder/record");
	static final ACell RECORD = Maps.of("name", "embedded", "count", 3);

	/** An embedder's own adapter, keeping per-user state as GetMine's and Tau's do. */
	static final class EmbedderAdapter extends AAdapter {
		@Override public String getName() { return ADAPTER; }
		@Override public String getDescription() { return "Embedder contract test"; }
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			return CompletableFuture.completedFuture(input);
		}
		@Override public void deleteUserState(AString did, AdapterState state) {
			state.delete(state.userPath(did, ""));
		}
	}

	static AMap<AString, ACell> config() {
		return Maps.of(Config.PORT, 0, Config.BIND_ADDRESS, "127.0.0.1", Config.SEED, SEED,
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.AUTH, Maps.of(Config.PUBLIC, Maps.of(Config.ENABLED, false)));
	}

	static ACell run(Engine engine, AString caller, String op, ACell input) {
		return engine.jobs().invokeOperation("v/ops/" + op, input, RequestContext.of(caller)).awaitResult(20_000);
	}

	@Test void embedderRunsAVenueOnItsOwnStoreAndReopensIt() throws Exception {
		EtchStore store = TestTemp.etch("embedder");
		File file = store.getFile();
		assertTrue(VenueState.peekVenueKeys(store).isEmpty(), "a fresh store holds no venue");
		AccountKey venueKey;

		// The venue adopts the caller-opened store and closes it with itself.
		VenueServer server = VenueServer.launch(config(), store);
		try {
			Engine engine = server.getEngine();
			venueKey = engine.getAccountKey();
			engine.registerAdapter(new EmbedderAdapter());
			// Migration is a call, at any time: the venue and every installed adapter.
			engine.migrate();

			// Writes that must land together go in one user transaction; a
			// workspace write creates no missing levels, so they are made first.
			User alice = engine.getVenueState().users().ensure(ALICE);
			alice.execute(draft -> {
				Workspace workspace = draft.workspace();
				workspace.createPath(AREA);
				workspace.write(RECORD_PATH, RECORD);
				workspace.write(CoviaPath.parse("embedder/stamp"), CVMLong.ONE);
			});
			assertEquals(RECORD, alice.workspace().read(RECORD_PATH));

			// Secrets under the venue's current keys.
			SecretStore.Keys keys = SecretStore.keys(engine.getKeyPair());
			alice.secrets().store("EMBEDDER_TOKEN", "test-only", keys);
			assertEquals("test-only", alice.secrets().decrypt("EMBEDDER_TOKEN", keys).toString());

			// An agent conversation, read through the format-independent accessor.
			run(engine, ALICE, "agent/create", Maps.of("agentId", "helper", "config", Maps.of(
				"operation", "v/ops/llmagent/chat", "llmOperation", "v/test/ops/llm",
				"systemPrompt", "Embedder contract test")));
			ACell chat = run(engine, ALICE, "agent/chat", Maps.of("agentId", "helper", "message", "hello from the embedder"));
			Blob sid = Ids.stored(RT.getIn(chat, "sessionId"));
			AMap<AString, ACell> session = alice.agent("helper").session(sid).getRecord();
			AMap<AString, ACell> frame = RT.ensureMap(RT.ensureVector(session.get(Agent.KEY_FRAMES)).get(0));
			AVector<ACell> conversation = GoalTreeContext.archivedConversation(frame);
			assertTrue(conversation.toString().contains("hello from the embedder"), conversation.toString());

			// A switched-off adapter still deletes its state for a deleted user.
			AdapterState state = engine.adapterState(ADAPTER);
			engine.getVenueState().users().ensure(BOB);
			state.write(state.userPath(BOB, "bots/one"), CVMLong.ONE);
			assertTrue(engine.disableAdapter(ADAPTER));
			engine.deleteUser(engine.venueContext(), BOB);
			assertTrue(engine.getVenueState().users().isDeleted(BOB));
			assertNull(state.read(state.userPath(BOB, "bots/one")));

			server.getHost().checkpoint();
		} finally {
			server.close();
		}

		// A stopped store names its venue and its versions without starting it,
		// can be migrated with the embedder's adapters before launch, and reopens
		// with its data.
		EtchStore reopened = EtchStore.create(file);
		assertEquals(java.util.Set.of(venueKey), VenueState.peekVenueKeys(reopened));
		VenueState.StoredVersions versions = VenueState.peekVersions(reopened, venueKey).orElseThrow();
		assertEquals(VenueState.CURRENT_VERSION, versions.venue());
		assertEquals(new covia.adapter.TestAdapter().stateVersion(), versions.adapters().get("test"));
		LatticeHost<Index<Keyword, ACell>> offlineHost = LatticeHost.open(reopened);
		CoviaApplication beforeLaunch = offlineHost.addApplication(new CoviaApplication(offlineHost));
		beforeLaunch.mount(AKeyPair.create(Blob.fromHex(SEED)), Maps.empty());
		VenueState offline = beforeLaunch.venue(venueKey);
		ACell current = offline.get();
		offline.migrate(NO_SECRETS, java.util.List.of(new EmbedderAdapter().stateMigration()));
		assertSame(current, offline.get(), "migrating a current store writes nothing");
		offlineHost.close(); // whoever opens a host closes it; the store stays open
		VenueServer again = VenueServer.launch(config(), reopened);
		try {
			Engine engine = again.getEngine();
			assertEquals(venueKey, engine.getAccountKey());
			assertEquals(RECORD, engine.getVenueState().users().user(ALICE).workspace().read(RECORD_PATH));
			assertTrue(engine.getVenueState().users().isDeleted(BOB));
		} finally {
			again.close();
		}
	}

	@Test void embedderLaunchesAVenueOnAClockOfItsOwn() throws Exception {
		DrivenClock clock = DrivenClock.at(Instant.parse("2025-03-01T00:00:00Z"));
		VenueServer venue = VenueServer.launch(config(), TestTemp.etch("embedder-clock"), List.of(), null, clock);
		try {
			clock.advance(1_000);
			assertEquals(clock.get(), venue.getEngine().currentTimestamp(), "the venue reads the embedder's clock");
		} finally {
			venue.close();
		}
	}

	@Test void anEngineOnAnEmbeddersHostLeavesClosingItToTheEmbedder() throws Exception {
		try (EtchStore store = TestTemp.etch("own-host")) {
			AKeyPair key = AKeyPair.create(Blob.fromHex(SEED));
			var host = LatticeHost.open(store);
			CoviaApplication application = host.addApplication(new CoviaApplication(host));
			Engine engine = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
			Workspace workspace = engine.getVenueState().users().ensure(ALICE).workspace();
			workspace.createPath(AREA);
			workspace.write(RECORD_PATH, RECORD);
			engine.close(); // its final flush is the engine's last save

			host.checkpoint(); // still open: whoever opened the host closes it
			host.close();
			assertThrows(IllegalStateException.class, host::sync);
			host.close(); // closing again changes nothing
		}
	}

	/** Components of an embedder's own, one over a map and one over an Index. */
	static final class Notes extends MapComponent<AString, ACell>
			implements TransactionalComponent<AHashMap<AString, ACell>, Notes> {
		Notes(AForkableCursor<AHashMap<AString, ACell>> cursor) { super(cursor); }
		@Override public Notes rebind(AForkableCursor<AHashMap<AString, ACell>> cursor) { return new Notes(cursor); }
	}

	static final class Items extends IndexComponent<Blob, ACell>
			implements TransactionalComponent<Index<Blob, ACell>, Items> {
		Items(AForkableCursor<Index<Blob, ACell>> cursor) { super(cursor); }
		@Override public Items rebind(AForkableCursor<Index<Blob, ACell>> cursor) { return new Items(cursor); }
	}

	@Test void embedderKeepsItsOwnComponentsInAWorkspace() throws Exception {
		Path notesPath = CoviaPath.parse("embedder/notes");
		Path itemsPath = CoviaPath.parse("embedder/items");
		AString key = Strings.create("k");
		Blob id = Blob.fromHex("0a0b");
		Engine engine = Engine.createTemp(Maps.empty());
		try {
			User alice = engine.getVenueState().users().ensure(ALICE);

			// Made before its value, a component reads as absent and changes nothing.
			ACell before = alice.get();
			Notes notes = alice.workspace().component(notesPath, Notes::new);
			assertFalse(notes.exists());
			assertNull(notes.get(key));
			assertSame(before, alice.get());

			alice.workspace().createPath(notesPath);
			alice.workspace().write(itemsPath, Index.none());
			notes.execute(draft -> draft.put(key, CVMLong.ONE));
			assertEquals(CVMLong.ONE, alice.workspace().read(CoviaPath.parse("embedder/notes/k")));

			// In a user transaction the components' changes land together, or not at all.
			assertThrows(IllegalStateException.class, () -> alice.execute(draft -> {
				draft.workspace().component(notesPath, Notes::new).put(key, CVMLong.create(2));
				draft.workspace().component(itemsPath, Items::new).put(id, RECORD);
				throw new IllegalStateException("test");
			}));
			assertEquals(CVMLong.ONE, notes.get(key));
			alice.execute(draft -> {
				draft.workspace().component(notesPath, Notes::new).put(key, CVMLong.create(2));
				draft.workspace().component(itemsPath, Items::new).put(id, RECORD);
			});
			assertEquals(CVMLong.create(2), notes.get(key));
			assertEquals(RECORD, alice.workspace().component(itemsPath, Items::new).get(id));

			// Components on the user's and the venue's own cursors commit through them.
			new Workspace(alice.cursor()).execute(draft -> draft.write(AREA, RECORD));
			assertEquals(RECORD, RT.getIn(alice.get(), ADAPTER));
			assertEquals(engine.getVenueState().get(),
				new Workspace(engine.getVenueState().cursor()).transact(draft -> draft.read(CoviaPath.EMPTY)));
		} finally {
			engine.close();
		}
	}
}
