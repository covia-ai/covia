package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.NoSuchPathException;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.DefaultCursor;
import covia.api.Fields;
import covia.adapter.agent.ContextLoader;
import covia.exception.AuthException;
import covia.lattice.AdapterView;
import covia.lattice.CoviaPath;
import covia.lattice.Entry;
import covia.lattice.Workspace;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * One venue for the class. Tests take turns, since they compare the whole venue
 * state and load and unload adapters; each has users of its own and starts
 * with only the covia adapter and its own probe registered.
 */
@Execution(ExecutionMode.SAME_THREAD)
class ExtensionRouteTest {
	private static Engine engine;
	private static CoviaAdapter covia;
	private Probe probe;
	private AKeyPair aliceKey;
	private AString aliceDID, bobDID;
	private RequestContext alice, bob;

	private static class Probe extends AAdapter {
		boolean writable = true;
		boolean projection;
		int resolutions;
		AString owner;
		RequestContext received;
		@Override public String getName() { return "extension-test"; }
		@Override public String getDescription() { return "Extension route test"; }
		@Override public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
			return CompletableFuture.completedFuture(input);
		}
		@Override public AForkableCursor<ACell> latticeView(AString owner, RequestContext ctx) {
			resolutions++;
			this.owner = owner;
			received = ctx;
			if (projection) return Cursors.root(Vectors.of(owner, "projected"));
			return DefaultCursor.create(adapterState(owner).withDefault(Maps.empty()).cursor()
				.path(Strings.create("accounts")), Maps.empty()).path(owner);
		}
		@Override public String latticeWriteDenial(AString owner, RequestContext ctx, Path path) {
			return writable && !projection && (path.isEmpty() || !Strings.create("fixed").equals(path.get(0))) ? null : LATTICE_READ_ONLY;
		}
	}

	@BeforeAll static void start() {
		engine = Engine.createTemp(Maps.empty());
		covia = new CoviaAdapter();
		engine.registerAdapter(covia);
	}

	@AfterAll static void stop() { engine.close(); }

	@BeforeEach void setup() {
		probe = new Probe();
		engine.registerAdapter(probe);
		aliceKey = AKeyPair.generate();
		aliceDID = UCAN.toDIDKey(aliceKey.getAccountKey());
		bobDID = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		alice = RequestContext.of(aliceDID);
		bob = RequestContext.of(bobDID);
		engine.getVenueState().users().ensure(aliceDID);
		engine.getVenueState().users().ensure(bobDID);
		engine.adapterState(probe.getName()).set(Maps.of("private", "never exposed", "accounts",
			Maps.of(aliceDID, Maps.of("label", "alice", "items", Vectors.of(1L, 2L), "fixed", "read only"),
				bobDID, Maps.of("label", "bob"))));
	}

	@AfterEach void unload() {
		engine.removeAdapter(probe.getName());
		engine.removeAdapter("test");
	}

	private ACell run(String op, ACell input, RequestContext ctx) {
		return covia.invokeFuture(ctx, Maps.of(Fields.OPERATION, Maps.of(Fields.ADAPTER, "covia:" + op)), input).join();
	}
	private ACell read(String path, RequestContext ctx) {
		return RT.getIn(run("read", Maps.of(Fields.PATH, path), ctx), Fields.VALUE);
	}
	private static String path(String suffix) { return "x/extension-test" + suffix; }

	/** The entry an x/ path names in alice's view, held for writing as alice. */
	private Entry viewEntry(String path) {
		Path full = CoviaPath.parse(path);
		return Entry.of(AdapterView.view(alice, covia, aliceDID, full, Capability.CRUD_WRITE).resolve(AdapterView.inView(full)));
	}
	private void write(String path, ACell value, RequestContext ctx) {
		run("write", Maps.of(Fields.PATH, path, Fields.VALUE, value), ctx);
	}

	@Test void viewsArePerUserAndNeverExposeThePrivateAdapterRoot() {
		ACell before = engine.getVenueState().get();
		assertEquals(Strings.create("alice"), read(path("/label"), alice));
		assertEquals(Strings.create("bob"), read(path("/label"), bob));
		assertNull(read(path("/private"), alice));
		assertNull(read(path("/accounts/" + bobDID), alice));
		assertEquals(Strings.create("alice"), engine.resolvePath(Strings.create("/" + path("/label")), alice));
		assertEquals(Strings.create("alice"), read(aliceDID + "/" + path("/label"), alice));
		assertEquals("alice", new ContextLoader(engine).resolveValue(Strings.create(path("/label")), alice).content());
		assertThrows(NoSuchPathException.class,
			() -> engine.getVenueState().users().user(aliceDID).resolve(CoviaPath.parse(path(""))),
			"a user's own data has no x: only the adapter's view does");
		assertEquals(before, engine.getVenueState().get(), "reading a view does not materialise user storage");
	}

	@Test void normalAccessorsUseTheConnectedViewAndPathArrays() {
		write(path("/note"), Strings.create("hello"), alice);
		run("append", Maps.of(Fields.PATH, path("/items"), Fields.VALUE, 3L), alice);
		assertEquals(CVMLong.create(3), read(path("/items/2"), alice));
		assertEquals(CVMLong.create(3), RT.getIn(run("read", Maps.of(Fields.PATH,
			Vectors.of("x", "extension-test", "items", "2")), alice), Fields.VALUE));
		assertEquals(CVMLong.create(4), RT.getIn(run("list", Maps.of(Fields.PATH, path("")), alice), "count"));
		assertNotNull(run("slice", Maps.of(Fields.PATH, path("/items"), "limit", 2L), alice));
		assertNotNull(run("inspect", Maps.of("paths", Vectors.of(path("/note"))), alice));
		run("copy", Maps.of("from", path("/note"), "to", "w/copied"), alice);
		assertEquals(Strings.create("hello"), read("w/copied", alice));
		assertEquals(CVMBool.TRUE, RT.getIn(run("delete", Maps.of(Fields.PATH, path("/note")), alice), "deleted"));
		assertNull(read(path("/note"), alice));
		assertEquals(Vectors.of(1L, 2L, 3L), engine.adapterState(probe.getName()).read("accounts/" + aliceDID + "/items"));
	}

	@Test void writesNeedBothAdapterPermissionAndExactCrudAuthority() {
		RequestContext onlyItems = alice.withCaps(Vectors.of(Capability.create(Strings.create(path("/items")), Capability.CRUD_WRITE)));
		run("append", Maps.of(Fields.PATH, Vectors.of("x", "extension-test", "items"), Fields.VALUE, 3L), onlyItems);
		int before = probe.resolutions;
		assertThrows(CompletionException.class, () -> write(path("/label"), Strings.create("no"), onlyItems));
		assertEquals(before, probe.resolutions, "denied scope must not enter the provider hook");
		assertThrows(AuthException.class, () -> engine.resolvePath(Strings.create(path("/items")), onlyItems));
		assertThrows(CompletionException.class, () -> write(path("/fixed"), Strings.create("no"), alice));
		probe.writable = false;
		assertEquals(Strings.create("alice"), read(path("/label"), alice));
		for (String op : new String[] {"write", "append", "delete"}) {
			assertThrows(CompletionException.class, () -> run(op, Maps.of(Fields.PATH, path("/label"), Fields.VALUE, "no"), alice));
		}
	}

	@Test void didQualifiedDelegationRetainsActorAndSelectsTheOwnersView() {
		String resource = aliceDID + "/" + path("");
		assertThrows(CompletionException.class, () -> read(resource + "/label", bob));
		assertThrows(AuthException.class, () -> engine.resolvePath(Strings.create(resource + "/label"), bob));
		UCAN grant = UCAN.create(aliceKey, UCAN.fromDIDKey(bobDID), System.currentTimeMillis() / 1000 + 300,
			Vectors.of(Capability.create(Strings.create(resource), Strings.create("crud"))), Vectors.empty());
		RequestContext delegated = bob.withAgentId(Strings.create("demo"))
			.withSessionId(Blob.fromHex("1234")).withProofs(Vectors.of(grant.toMap()));
		assertEquals(Strings.create("alice"), read(resource + "/label", delegated));
		assertEquals(aliceDID, probe.owner, "the view is the owner's its path names");
		assertEquals(bobDID, probe.received.getAuthorityDID(), "for the request as it is");
		assertEquals(bobDID, probe.received.getUserDID(), "whose namespace stays its own");
		assertSame(delegated.getExecutionScope(), probe.received.getExecutionScope());
		write("/" + resource + "/label", Strings.create("slashed"), delegated);
		assertEquals(Strings.create("slashed"), read(resource + "/label", delegated), "a leading slash changes nothing");
		write(resource + "/label", Strings.create("delegated"), delegated);
		run("append", Maps.of(Fields.PATH, resource + "/items", Fields.VALUE, 3L), delegated);
		assertEquals(Strings.create("delegated"), read(path("/label"), alice));
		assertEquals(Strings.create("bob"), read(path("/label"), bob));
		run("delete", Maps.of(Fields.PATH, resource + "/label"), delegated);
		assertNull(read(path("/label"), alice));
		assertNotNull(run("inspect", Maps.of("paths", Vectors.of(resource + "/items")), delegated));
	}

	/** A frame driving another account's execution, as a controller's harness drives its agent's, does not resolve that execution's names in its own namespace. */
	@Test void anotherAccountsExecutionCannotAliasItsAgentSessionOrJob() {
		RequestContext delegated = alice.inExecution(new RequestContext.ExecutionScope(bobDID,
			Strings.create("demo"), Blob.fromHex("5678"), Blob.fromHex("1234"), Blob.fromHex("9abc"), -1L, null));
		// Resolve directly: authority checks are separate, and even an authorised
		// caller must not resolve these IDs under the other user.
		assertThrows(covia.exception.WrongScopeException.class, () -> covia.resolve(
			delegated, Strings.create("n/note")));
		assertThrows(covia.exception.WrongScopeException.class, () -> covia.resolve(
			delegated, Strings.create("c/note")));
		assertThrows(RuntimeException.class, () -> covia.resolve(
			delegated, Strings.create("t/note")));
	}

	@Test void absentDisabledAndUnloadedRoutesNeverFallThroughToUserStorage() {
		Path shadow = CoviaPath.parse(path("/label"));
		Workspace record = new Workspace(engine.getVenueState().users().user(aliceDID).cursor());
		record.createPath(CoviaPath.parent(shadow));
		record.write(shadow, Strings.create("shadow"));
		var retained = viewEntry(path("/label"));
		engine.disableAdapter(probe.getName());
		assertNull(read(path("/label"), alice));
		assertThrows(CompletionException.class, () -> write(path("/label"), Strings.create("no"), alice));
		assertThrows(AuthException.class,
			() -> retained.write(Strings.create("late")));
		engine.enableAdapter(probe.getName());
		assertEquals(Strings.create("alice"), read(path("/label"), alice));
		engine.removeAdapter(probe.getName());
		assertNull(read(path("/label"), alice));
		assertNull(read("x/covia", alice), "default adapters expose nothing");
		assertNull(read("x", alice));
	}

	@Test void projectedValuesAreReadableButNotImplicitlyWritable() {
		probe.projection = true;
		assertEquals(Vectors.of(aliceDID, "projected"), read(path(""), alice));
		assertEquals(Strings.create("projected"), read(path("/1"), alice));
		assertThrows(CompletionException.class, () -> write(path("/1"), Strings.create("no"), alice));
		var view = covia.locate(alice, Strings.create(path("")));
		assertThrows(AuthException.class, () -> Entry.of(view).write(Maps.empty()));
	}

	@Test void arbitraryRootValuesAndConcurrentUpdatesUseTheVenueAtomicState() {
		write(path(""), Vectors.empty(), alice);
		CompletableFuture<?>[] writes = new CompletableFuture<?>[20];
		for (int i = 0; i < writes.length; i++) {
			long value = i;
			writes[i] = CompletableFuture.runAsync(() -> run("append", Maps.of(
				Fields.PATH, path(""), Fields.VALUE, value), alice));
		}
		CompletableFuture.allOf(writes).join();
		var result = (convex.core.data.AVector<?>) read(path(""), alice);
		assertEquals(20, result.count());
		write(path("/0"), CVMLong.create(99), alice);
		assertEquals(CVMLong.create(99), read(path("/0"), alice));
		var target = viewEntry(path("/0"));
		ACell before = engine.getVenueState().get();
		assertThrows(IllegalArgumentException.class, () -> target.execute(draft -> {
			draft.write(CVMLong.ZERO);
			throw new IllegalArgumentException("test rollback");
		}));
		assertEquals(before, engine.getVenueState().get());
	}

	@Test void malformedPathsAreRejectedBeforeAdapterResolution() {
		for (ACell path : new ACell[] { Strings.create(path("/../private")),
				Vectors.of("x", "extension-test", "items/0"), Vectors.of("x", "extension-test", -1L) }) {
			int before = probe.resolutions;
			assertThrows(CompletionException.class, () -> run("read", Maps.of(Fields.PATH, path), alice));
			assertEquals(before, probe.resolutions);
		}
	}

	@Test void testAdapterExposesDiscoverableDiagnosticsAndSampleValuesWithoutWrites() {
		engine.registerAdapter(new TestAdapter());
		engine.materialiseBootstrapState();
		ACell before = engine.getVenueState().get();
		RequestContext scoped = alice.withAgentId(Strings.create("demo"))
			.withSessionId(Blob.fromHex("1234")).withJobId(Blob.fromHex("5678"));
		ACell context = read("x/test/context", scoped);
		assertEquals(aliceDID, RT.getIn(context, "caller"));
		assertEquals(aliceDID, RT.getIn(context, "user"));
		assertEquals(aliceDID, RT.getIn(RT.getIn(context, "execution"), "owner"));
		assertEquals(Strings.create("demo"), RT.getIn(RT.getIn(context, "execution"), Fields.AGENT_ID));
		assertEquals(scoped.getSessionId(), RT.getIn(RT.getIn(context, "execution"), Fields.SESSION_ID));
		assertEquals(scoped.getJobId(), RT.getIn(RT.getIn(context, "execution"), Fields.JOB_ID));
		assertEquals(engine.getDIDString(), RT.getIn(read("x/test/context", engine.venueContext()), "user"));
		assertEquals(Strings.create("x/test"), read("v/info/adapters/test/lattice/path", alice));
		assertEquals(CVMLong.create(8), read("x/test/samples/numbers/5", alice));
		assertEquals(CVMBool.TRUE, RT.getIn(run("read", Maps.of(Fields.PATH, "x/test/samples/null"), alice), "exists"));
		assertNotNull(run("slice", Maps.of(Fields.PATH, "x/test/samples/numbers", "limit", 3L), alice));
		assertEquals(before, engine.getVenueState().get());
		for (String path : new String[] {"x/test", "x/test/context", "x/test/samples/text"}) {
			for (String op : new String[] {"write", "delete", "append"}) {
				CompletionException refusal = assertThrows(CompletionException.class,
					() -> run(op, Maps.of(Fields.PATH, path, Fields.VALUE, "no"), alice));
				assertInstanceOf(AuthException.class, refusal.getCause());
				assertEquals(TestAdapter.SCRATCH_ONLY, refusal.getCause().getMessage());
			}
		}
	}

	@Test void testScratchSupportsConcurrentUpdatesNullsAndAdapterReload() {
		engine.registerAdapter(new TestAdapter());
		run("copy", Maps.of("from", "x/test/samples/record", "to", "x/test/scratch/record"), alice);
		assertEquals(read("x/test/samples/record", alice), read("x/test/scratch/record", alice));
		CompletableFuture<?>[] writes = new CompletableFuture<?>[20];
		for (int i = 0; i < writes.length; i++) {
			long value = i;
			writes[i] = CompletableFuture.runAsync(() -> run("append", Maps.of(
				Fields.PATH, "x/test/scratch/events", Fields.VALUE, value), alice));
		}
		CompletableFuture.allOf(writes).join();
		assertEquals(20, ((convex.core.data.AVector<?>) read("x/test/scratch/events", alice)).count());
		assertNull(read("x/test/scratch", bob));
		engine.removeAdapter("test");
		engine.registerAdapter(new TestAdapter());
		assertEquals(20, ((convex.core.data.AVector<?>) read("x/test/scratch/events", alice)).count());
		write("x/test/scratch", null, alice);
		assertEquals(CVMBool.TRUE, RT.getIn(run("read", Maps.of(Fields.PATH, "x/test/scratch"), alice), "exists"));
		run("delete", Maps.of(Fields.PATH, "x/test/scratch"), alice);
		assertEquals(CVMBool.FALSE, RT.getIn(run("read", Maps.of(Fields.PATH, "x/test/scratch"), alice), "exists"));
		assertNotNull(read("x/test/samples", alice));
	}

	@Test void testScratchDelegationKeepsActorAndDeletionFencesOldViews() {
		engine.registerAdapter(new TestAdapter());
		String resource = aliceDID + "/x/test";
		UCAN grant = UCAN.create(aliceKey, UCAN.fromDIDKey(bobDID), System.currentTimeMillis() / 1000 + 300,
			Vectors.of(Capability.create(Strings.create(resource), Strings.create("crud"))), Vectors.empty());
		RequestContext delegated = bob.withAgentId(Strings.create("demo"))
			.withSessionId(Blob.fromHex("1234")).withProofs(Vectors.of(grant.toMap()));
		assertThrows(CompletionException.class, () -> read(resource + "/scratch", bob));
		ACell context = read(resource + "/context", delegated);
		assertEquals(aliceDID, RT.getIn(context, "user"));
		assertEquals(bobDID, RT.getIn(context, "caller"));
		assertEquals(bobDID, RT.getIn(RT.getIn(context, "execution"), "owner"));
		assertEquals(Strings.create("demo"), RT.getIn(RT.getIn(context, "execution"), Fields.AGENT_ID));
		assertEquals(delegated.getSessionId(), RT.getIn(RT.getIn(context, "execution"), Fields.SESSION_ID));
		write(resource + "/scratch", Strings.create("alice scratch"), delegated);
		write("x/test/scratch", Strings.create("bob scratch"), bob);
		var retained = viewEntry("x/test/scratch");
		engine.disableAdapter("test");
		engine.deleteUser(engine.venueContext(), aliceDID);
		assertNull(engine.adapterState("test").read("users/" + aliceDID));
		engine.getVenueState().users().create(aliceDID);
		engine.enableAdapter("test");
		assertNull(read("x/test/scratch", alice));
		assertEquals(Strings.create("bob scratch"), read("x/test/scratch", bob));
		assertThrows(AuthException.class,
			() -> retained.write(Strings.create("late")));
	}
}
