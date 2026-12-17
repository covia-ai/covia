package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.core.cvm.Keywords;
import convex.core.crypto.AKeyPair;
import convex.core.crypto.Hashing;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.util.Utils;
import convex.lattice.cursor.Cursors;
import convex.lattice.cursor.Root;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.ShuttingDownException;
import covia.grid.Asset;
import covia.grid.Assets;
import covia.grid.Job;
import covia.grid.Status;
import covia.grid.impl.BlobContent;
import covia.lattice.Covia;
import covia.venue.storage.ContentStorage;
import covia.venue.storage.MemoryStorage;

public class EngineTest {
	final Engine venue = TestEngine.ENGINE;
	Hash randomOpID;
	AString EMPTY_META = Strings.create("{}");

	Hash randomOpId;
	Hash echoOpId;
	Hash qwenOpId;

	private static final class TrackingStorage extends MemoryStorage {
		boolean initialised;
		boolean closed;

		@Override
		public void initialise() {
			initialised = true;
		}

		@Override
		public void close() {
			closed = true;
			super.close();
		}
	}

	private static final class LifecycleTestEngine extends Engine {
		final TrackingStorage storage = new TrackingStorage();
		final boolean failAfterSchedulerStart;

		private LifecycleTestEngine(Config config, CoviaApplication application, AKeyPair key,
				boolean failAfterSchedulerStart) {
			super(config, application, key);
			this.failAfterSchedulerStart = failAfterSchedulerStart;
		}

		/** Mounts a new venue on a host over {@code cursor}, with this engine as its runtime. */
		static LifecycleTestEngine mount(Root<Index<Keyword, ACell>> cursor, boolean failAfterSchedulerStart) {
			return mount(TestEngine.application(new convex.lattice.LatticeHost<>(cursor, null)),
				AKeyPair.generate(), failAfterSchedulerStart);
		}

		/** Mounts the venue {@code key} in {@code application}, with this engine as its runtime. */
		static LifecycleTestEngine mount(CoviaApplication application, AKeyPair key,
				boolean failAfterSchedulerStart) {
			return (LifecycleTestEngine) application.mount(key, new Config(null),
				(config, app, keyPair) -> new LifecycleTestEngine(config, app, keyPair, failAfterSchedulerStart));
		}

		@Override
		protected ContentStorage createStorage() {
			return storage;
		}

		@Override
		void rebuildSchedulerFromLattice() {
			if (failAfterSchedulerStart) {
				throw new IllegalStateException("injected scheduler-rebuild failure");
			}
			super.rebuildSchedulerFromLattice();
		}
	}

	@BeforeEach
	public void setup() throws IOException {
		// Asset stores are content-addressed and idempotent — repeated calls
		// with the same metadata return the same hash, so it's safe to share
		// TestEngine.ENGINE across tests.
		randomOpID=venue.storeAsset(Utils.readResourceAsAString("/asset-examples/randomop.json"), null);
		echoOpId=venue.storeAsset(Utils.readResourceAsAString("/asset-examples/echoop.json"), null);
		qwenOpId=venue.storeAsset(Utils.readResourceAsAString("/asset-examples/qwen.json"), null);
	}

	/** A venue's identity is its key's did:key, or the configured did, and its public principal is that DID with :public. */
	@Test
	public void aVenuesIdentityAndPublicPrincipal() throws Exception {
		AKeyPair key = AKeyPair.generate();
		Engine keyed = TestEngine.application().mount(key, Maps.empty()).start();
		Engine web = TestEngine.application().mount(AKeyPair.generate(),
			Maps.of(Config.HOSTNAME, "venue.example.com", Config.DID, "did:web:venue.example.com")).start();
		try {
			AString did = Strings.create("did:key:" + convex.core.crypto.util.Multikey.encodePublicKey(key.getAccountKey()));
			assertEquals(did, keyed.getDIDString());
			assertEquals(did.toString(), keyed.getDID().toString());
			assertEquals(Strings.create(did + ":public"), keyed.publicPrincipal());
			assertTrue(keyed.isPublicPrincipal(Strings.create(did + ":public")));
			assertFalse(keyed.isPublicPrincipal(did));

			AString webDID = Strings.create("did:web:venue.example.com");
			assertEquals(webDID, web.getDIDString());
			assertTrue(web.isPublicPrincipal(Strings.create("did:web:venue.example.com:public")));
			assertTrue(web.isLocalDIDResource(Strings.create("did:web:venue.example.com:u:alice/w/notes")));
			assertFalse(web.isLocalDIDResource(Strings.create("did:web:elsewhere.example.com:u:alice/w/notes")));
		} finally {
			keyed.close();
			web.close();
		}
	}

	@Test
	public void testResolveContentServesEveryForm() throws IOException {
		// One resolver, every content form (covia#289). Before unification the
		// metadata-only path served content-store blobs but threw on inline, while
		// resolveContent served inline/POS_CONTENT but silently missed content-store
		// blobs — disjoint halves. resolveContent must now serve all of them.
		var ctx = venue.venueContext();

		// (a) content.inline — bytes embedded in metadata, no blob anywhere.
		String inlineBody = "# Inline\nlives in metadata";
		String inlineMeta = "{\"name\":\"inline-form\",\"content\":"
			+ "{\"contentType\":\"text/markdown\",\"inline\":\"# Inline\\nlives in metadata\"}}";
		Hash inlineId = venue.storeAsset(Strings.create(inlineMeta), null);
		var inlineResolved = venue.resolveContent(Strings.create(inlineId.toHexString()), ctx);
		assertNotNull(inlineResolved, "inline content must resolve");
		assertEquals(inlineBody, new String(inlineResolved.content().getBlob().getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));

		// (b) POS_CONTENT — a content blob stored in the asset record (asset:store
		// with content), no content.sha256 in the metadata.
		Blob posBytes = Blob.wrap("record-slot bytes".getBytes());
		Hash posId = venue.storeAsset(EMPTY_META, posBytes);
		var posResolved = venue.resolveContent(Strings.create(posId.toHexString()), ctx);
		assertNotNull(posResolved, "POS_CONTENT must resolve");
		assertEquals(posBytes, posResolved.content().getBlob());

		// (c) content.sha256 — a blob in the global content store (PUT /content).
		Blob blob = Blob.wrap("uploaded blob bytes".getBytes());
		Hash sha = Hashing.sha256(blob.getBytes());
		String shaMeta = "{\"name\":\"sha-form\",\"content\":{\"sha256\":\"" + sha.toHexString() + "\"}}";
		Hash shaId = venue.storeAsset(Strings.create(shaMeta), null);
		venue.putContent(shaId, new java.io.ByteArrayInputStream(blob.getBytes()));
		var shaResolved = venue.resolveContent(Strings.create(shaId.toHexString()), ctx);
		assertNotNull(shaResolved, "content-store blob must resolve");
		assertEquals(blob, shaResolved.content().getBlob());

		// The metadata-only path agrees with the universal one for the forms it
		// can serve (inline, sha256) — no divergence.
		assertNotNull(venue.getContent(venue.getMetaValue(inlineId)), "getContent(meta) serves inline");
		assertNotNull(venue.getContent(venue.getMetaValue(shaId)), "getContent(meta) serves sha256");
	}

	@Test
	public void testTempVenue() throws IOException {
		Blob content=Blob.EMPTY;
		Hash id=venue.storeAsset(EMPTY_META,content);
		assertEquals(EMPTY_META,venue.getMetadata(id));
		assertEquals(id,Assets.calcID(EMPTY_META));
		ACell md=venue.getMetadata(id);
		assertEquals(EMPTY_META,md);
	}

	@Test
	public void testConstructionIsInertAndCloseMirrorsStart() throws Exception {
		Root<Index<Keyword, ACell>> cursor = Cursors.root(convex.core.data.Index.<convex.core.data.Keyword, ACell>none());
		LifecycleTestEngine engine = LifecycleTestEngine.mount(cursor, false);

		assertFalse(engine.isStarted());
		assertNull(engine.venueState, "constructor must not initialise lattice state");
		assertNull(engine.contentStorage, "constructor must not create content storage");

		assertEquals(engine, engine.start(), "start returns the engine for explicit create/start composition");
		assertTrue(engine.isStarted());
		assertTrue(engine.storage.initialised);
		assertEquals(engine, engine.start(), "start is idempotent after success");

		engine.close();
		engine.close();
		assertFalse(engine.isStarted());
		assertTrue(engine.storage.closed, "close must release storage acquired by start");
		assertThrows(IllegalStateException.class, engine::start,
			"a closed engine cannot be restarted with already-closed resources");
	}

	@Test
	public void testConnectedVenueStateUsesAtomicLocalWriteOrderAtSameTimestamp() throws Exception {
		Root<Index<Keyword, ACell>> cursor = Cursors.root(convex.core.data.Index.<convex.core.data.Keyword, ACell>none());

		AKeyPair key = AKeyPair.generate();
		var application = TestEngine.application(new convex.lattice.LatticeHost<>(cursor, null),
			DrivenClock.at(java.time.Instant.ofEpochMilli(1_000L)));
		LifecycleTestEngine engine = LifecycleTestEngine.mount(application, key, false);
		AString did = Strings.create("did:test:connected-engine-state");
		Blob jobId = Blob.parse("0x0001");

		try {
			engine.start();
			User user = engine.getVenueState().users().ensure(did);
			user.jobs().create(jobId, Maps.of(
				Fields.STATUS, Status.PENDING, Fields.UPDATED, CVMLong.create(1_000L)));
			user.jobs().job(jobId).update(job -> job.assoc(Fields.STATUS, Status.STARTED));

			engine.syncState();
			assertNotNull(RT.getIn(cursor.get(),
				Covia.GRID, Covia.VENUES, engine.getAccountKey(), Keywords.VALUE,
				Covia.USER_DATA, did),
				"publication signs component writes into the Engine's root");
			assertEquals(Status.STARTED, RT.getIn(user.jobs().getRecord(jobId), Fields.STATUS),
				"local write order, not wall-clock resolution, decides the current value");
		} finally {
			engine.close();
		}
	}

	@Test
	public void testFailedStartRollsBackAcquiredResources() throws Exception {
		Root<Index<Keyword, ACell>> cursor = Cursors.root(convex.core.data.Index.<convex.core.data.Keyword, ACell>none());
		LifecycleTestEngine engine = LifecycleTestEngine.mount(cursor, true);

		IllegalStateException failure = assertThrows(IllegalStateException.class, engine::start);
		assertTrue(failure.getMessage().contains("injected scheduler-rebuild failure"));
		assertFalse(engine.isStarted());
		assertTrue(engine.storage.initialised);
		assertTrue(engine.storage.closed,
			"failed start must close storage after shutting down the scheduler");
		assertThrows(IllegalStateException.class, engine.gridScheduler()::start,
			"failed start must shut down the scheduler it started");
		assertThrows(ShuttingDownException.class,
			() -> engine.gridScheduler().cancel(Blob.fromHex("00"), RequestContext.of(Strings.create("did:test:late"))),
			"a request reaching the shut-down scheduler is refused as shutting down");

		// The caller retains the Engine reference and close remains safe after
		// automatic rollback, including repeated cleanup by an outer owner.
		engine.close();
		engine.close();
	}

	@Test public void testAddAsset() throws InterruptedException, ExecutionException {
		AMap<AString, ACell> meta = Maps.of(
			Keyword.intern("name"), "Test Asset",
			Keyword.intern("description"), "A test asset"
		);

		Hash id=venue.storeAsset(JSON.printPretty(meta), null);
		assertNotNull(id);

		AString metaString=venue.getMetadata(id);
		assertNotNull(metaString);
		assertTrue(metaString.toString().contains("Test Asset"));
	}

	@Test public void testDemoAssets() throws IOException {
		AString emptyMeta=venue.getMetadata(Assets.calcID(EMPTY_META));
		assertEquals(EMPTY_META,emptyMeta);
	}

	@Test public void testOp() throws IOException {
		String ms=Utils.readResourceAsString("/asset-examples/randomop.json");
		assertNotNull(ms);

		ACell md=JSON.parseJSON5(ms);
		assertEquals("Random Data Generator",RT.getIn(md, "name").toString());
	}

	@Test
	public void testAdapterOperation() {
		ACell input=Maps.of("message", "Hello World");
		Job job=venue.jobs().invokeOperation("v/test/ops/echo", input, venue.venueContext());
		AMap<AString, ACell> status = job.getData();

		ACell jobID = RT.getIn(status, "id");
		assertNotNull(jobID, "Job ID should be present in status");

		waitForJobCompletion(job);

		ACell finalStatus = venue.jobs().getJobData((Blob)jobID, venue.venueContext());
		assertEquals(Status.COMPLETE, RT.getIn(finalStatus, "status"));

		ACell result = RT.getIn(finalStatus, "output");
		assertEquals("Hello World", RT.getIn(result, "message").toString());
	}

	@Test
	public void testAdapterError() {
		ACell input=Maps.of("message", "Test Error");
		Job job=venue.jobs().invokeOperation("v/test/ops/random", input, venue.venueContext());
		AMap<AString, ACell> status = job.getData();

		ACell jobID = RT.getIn(status, "id");
		assertNotNull(jobID, "Job ID should be present in status");

		waitForJobCompletion(job);

		ACell finalStatus = venue.jobs().getJobData((Blob)jobID, venue.venueContext());
		assertEquals("FAILED", RT.getIn(finalStatus, "status").toString());
	}

	@Test
	public void testRandomOperation() {
		ACell input = Maps.of("length", "32");
		Job job= venue.jobs().invokeOperation(randomOpID.toCVMHexString(), input, venue.venueContext());
		ACell status =job.getData();

		ACell jobID = RT.getIn(status, "id");
		assertNotNull(jobID, "Job ID should be present in status");

		ACell finalStatus = waitForJobCompletion(job);

		assertEquals(Status.COMPLETE, RT.getIn(finalStatus, "status"));

		ACell result = RT.getIn(finalStatus, "output");
		String bytes = RT.getIn(result, "bytes").toString();

		assertEquals(64, bytes.length(), "Hex string should be twice the byte length");
		assertTrue(bytes.matches("[0-9a-f]{64}"), "Output should be a valid hex string");
	}


	// @Test
	public void testQwen() {
		ACell input = Maps.of("prompt", "What is the capital of France?");
		ACell result = waitForJobCompletion(venue.jobs().invokeOperation(qwenOpId.toCVMHexString(), input, venue.venueContext()));
		if (Status.COMPLETE.equals(RT.getIn(result, "status"))) {
			// OK
		} else {
			// probably ignore?
		}
	}

	/** Waits for {@code job} to finish and returns its record. */
	private ACell waitForJobCompletion(Job job) {
		TestEngine.awaitJob(job, Job::isFinished, 10_000, () -> "job did not finish");
		return venue.jobs().getJobData(job.getID(), venue.venueContext());
	}

	@Test
	public void testAssetWithContentLocal() throws IOException {
		String testContent = "Hello, this is test content for the local venue!";
		Blob contentBlob = Blob.wrap(testContent.getBytes());
		Hash contentHash = Hashing.sha256(contentBlob.getBytes());

		AMap<AString,ACell> metadata = Maps.of(
			Fields.NAME, "test-asset-with-content-local",
			Keyword.intern("description"), "Test asset with content using local venue API",
			Fields.CONTENT, Maps.of(Fields.SHA256, contentHash.toHexString())
		);

		Hash assetId = venue.storeAsset(JSON.printPretty(metadata), null);
		assertNotNull(assetId, "Asset ID should be returned");

		BlobContent content =  BlobContent.of(contentBlob);

		try (InputStream source = content.getInputStream()) {
			venue.putContent(venue.getMetaValue(assetId), source);
		}

		byte[] retrievedBytes;
		try (InputStream retrievedStream = venue.getContentStream(venue.getMetaValue(assetId))) {
			assertNotNull(retrievedStream, "Retrieved content stream should not be null");
			retrievedBytes = retrievedStream.readAllBytes();
		}
		String retrievedContent = new String(retrievedBytes);

		assertEquals(testContent, retrievedContent, "Retrieved content should match original content");

		Blob retrievedBlob = Blob.wrap(retrievedBytes);
		Hash retrievedHash = Hashing.sha256(retrievedBlob.getBytes());
		assertEquals(contentHash, retrievedHash, "Retrieved content hash should match original hash");
	}

	@Test
	public void testAwaitResultSuccess() {
		ACell input = Maps.of("message", "Hello");
		Job job = venue.jobs().invokeOperation("v/test/ops/echo", input, venue.venueContext());

		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		assertEquals("Hello", RT.getIn(result, "message").toString());
	}

	@Test
	public void testAwaitResultFailure() {
		ACell input = Maps.of("message", "This should fail");
		Job job = venue.jobs().invokeOperation("v/test/ops/error", input, venue.venueContext());

		assertThrows(JobFailedException.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testAwaitResultAfterCompletion() throws Exception {
		ACell input = Maps.of("message", "Fail fast");
		Job job = venue.jobs().invokeOperation("v/test/ops/error", input, venue.venueContext());

		TestEngine.awaitJob(job, Job::isFinished, 10_000,
			() -> "error job did not reach a terminal state");
		assertTrue(job.isFinished(), "Job should be finished");

		assertThrows(JobFailedException.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testResolveAssetHashHex() {
		Hash resolved = venue.resolveHash(echoOpId.toCVMHexString());
		assertEquals(echoOpId, resolved);
	}

	@Test
	public void testResolveAssetHashNamespaceForms() {
		assertEquals(echoOpId, venue.resolveHash("a/" + echoOpId.toHexString()));
		assertEquals(echoOpId, venue.resolveHash("/a/" + echoOpId.toHexString()));
	}

	@Test
	public void testClosedEngineRejectsNewDispatch() {
		Engine closedEngine = Engine.createTemp(null);
		Engine.addDemoAssets(closedEngine);
		closedEngine.close();
		assertThrows(covia.exception.ShuttingDownException.class, () -> closedEngine.jobs().invokeOperation(
			"v/test/ops/echo", Maps.empty(), closedEngine.venueContext()));
		assertTrue(closedEngine.jobs().invokeInternal(
			"v/test/ops/echo", Maps.empty(), closedEngine.venueContext())
			.isCompletedExceptionally());
	}

	@Test
	public void testResolveAssetHashDIDKeyURL() {
		String didUrl = "did:key:z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK/a/" + echoOpId.toHexString();
		Hash resolved = venue.resolveHash(didUrl);
		assertEquals(echoOpId, resolved);
	}

	@Test
	public void testResolveAssetHashDIDWebURL() {
		String didUrl = "did:web:venue.example.com/a/" + echoOpId.toHexString();
		Hash resolved = venue.resolveHash(didUrl);
		assertEquals(echoOpId, resolved);
	}

	@Test
	public void testResolveLocalAssetNeverFetches() {
		RequestContext ctx = venue.venueContext();
		// A definition held here resolves by its DID URL; one another venue
		// publishes is absent rather than fetched.
		assertNotNull(venue.resolveLocalAsset(
			Strings.create(venue.getDIDString() + "/a/" + echoOpId.toHexString()), ctx));
		Hash elsewhere = Hashing.sha3("held by no venue".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		assertNull(venue.resolveLocalAsset(
			Strings.create("did:web:venue.example.com/a/" + elsewhere.toHexString()), ctx));
		assertNull(venue.resolveLocalAsset(
			Strings.create("did:web:venue.example.com/v/ops/elsewhere"), ctx));
	}

	@Test
	public void testReferencesThisVenueHostsResolveHereAlone() {
		// The shared engine's public hostname resolves to no venue, so any of
		// these that went over the network would throw rather than answer.
		RequestContext ctx = venue.venueContext();
		AString web = venue.config().getWebDID();
		Hash elsewhere = Hashing.sha3("held by no venue".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		AString ownName = Strings.create(web + "/v/test/ops/echo");
		AString ownHash = Strings.create(web + "/a/" + echoOpId.toHexString());
		AString ownMiss = Strings.create(web + "/a/" + elsewhere.toHexString());
		AString user = TestEngine.uniqueManagedDID("hosted-ref-owner");
		AString userMiss = Strings.create(user + "/a/" + elsewhere.toHexString());

		assertEquals(echoOpId, venue.resolveAsset(ownName, ctx).getID());
		assertEquals(echoOpId, venue.resolveAsset(ownHash, ctx).getID());
		assertNull(venue.resolveAsset(ownMiss, ctx));
		assertNull(venue.resolveAsset(userMiss, RequestContext.of(user)));
		assertNull(venue.fetchRemoteContent(ctx, ownHash));
		for (AString hosted : java.util.List.of(ownName, ownHash, ownMiss, userMiss)) {
			assertFalse(venue.isRemoteDefinition(hosted), hosted.toString());
		}
		assertTrue(venue.isRemoteDefinition(Strings.create("did:web:venue.example.com/v/ops/elsewhere")));
		assertFalse(venue.isRemoteDefinition(Strings.create("did:key:z6MkUnhosted/a/" + elsewhere.toHexString())),
			"a did:key has no address to fetch from");
	}

	@Test
	public void testMalformedUserPathsAreInvalidInput() {
		RequestContext ctx = venue.venueContext();
		InvalidInputException empty = assertThrows(InvalidInputException.class,
			() -> venue.resolveUserPath(ctx, Strings.EMPTY, false));
		assertFalse(empty.getMessage().isBlank(), "a refusal says why");
		InvalidInputException bare = assertThrows(InvalidInputException.class,
			() -> venue.resolveUserPath(ctx, Strings.create(venue.getDIDString()), false));
		assertFalse(bare.getMessage().isBlank(), "a refusal says why");
		InvalidInputException malformed = assertThrows(InvalidInputException.class,
			() -> venue.resolveUserPath(ctx, Strings.create("did:"), false));
		assertTrue(malformed.getMessage().startsWith(Engine.INVALID_DID_URL), malformed.getMessage());
	}

	@Test
	public void testUnauthenticatedCallersAreRefusedAsAuthFailures() {
		AuthException path = assertThrows(AuthException.class,
			() -> venue.resolveUserPath(RequestContext.ANONYMOUS, Strings.create("w/notes"), false));
		assertEquals(Engine.USER_PATH_UNAUTHENTICATED, path.getMessage());
		AuthException store = assertThrows(AuthException.class,
			() -> venue.storeUserAsset(Strings.create("{\"name\":\"anon\"}"), null, RequestContext.ANONYMOUS));
		assertEquals(Engine.STORE_UNAUTHENTICATED, store.getMessage());
	}

	@Test
	public void testResolveAssetHashOperationName() {
		Hash resolved = venue.resolveHash("v/test/ops/echo");
		assertNotNull(resolved, "test:echo should resolve to an asset hash");
		assertNotNull(venue.getMetaValue(resolved));
	}

	@Test
	public void testResolveAssetHashUnknown() {
		assertNull(venue.resolveHash("nonexistent:op"));
		assertNull(venue.resolveHash("did:key:z6Mk...no-asset-path"));
		assertNull(venue.resolveHash((AString) null));
	}

	@Test
	public void testInvokeViaDIDURL() {
		String didUrl = venue.getDIDString() + "/a/" + echoOpId.toHexString();
		ACell input = Maps.of("message", "Hello via DID");
		Job job = venue.jobs().invokeOperation(didUrl, input, venue.venueContext());

		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		assertEquals("Hello via DID", RT.getIn(result, "message").toString());
	}

	@Test
	public void testInvokeViaOperationName() {
		ACell input = Maps.of("message", "Hello via name");
		Job job = venue.jobs().invokeOperation("v/test/ops/echo", input, venue.venueContext());

		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		assertEquals("Hello via name", RT.getIn(result, "message").toString());
	}

	@Test
	public void testCatalogResolution() {
		// Venue catalog ops resolve via universal lattice navigation.
		Asset echo = venue.resolveAsset(Strings.create("v/test/ops/echo"));
		assertNotNull(echo, "v/test/ops/echo should resolve");

		Asset error = venue.resolveAsset(Strings.create("v/test/ops/error"));
		assertNotNull(error, "v/test/ops/error should resolve");

		// Distinct assets get distinct hashes
		assertNotEquals(echo.getID(), error.getID());
	}

	// ========== Secret resolution ==========
	//
	// Per-test unique DIDs so secret writes from different tests don't
	// collide on the shared TestEngine.ENGINE.
	private final AString ALICE_DID = Strings.create("did:key:z6MkAlice-EngineTest-" + System.nanoTime());
	private final AString BOB_DID = Strings.create("did:key:z6MkBob-EngineTest-" + System.nanoTime());

	@Test
	public void testResolveSecret() {
		User alice = venue.getVenueState().users().ensure(ALICE_DID);
		SecretStore.Keys encKey = SecretStore.keys(venue.getKeyPair());
		alice.secrets().store("OPENAI_API_KEY", "sk-test-123", encKey);

		RequestContext ctx = RequestContext.of(ALICE_DID);
		String resolved = venue.resolveSecret("OPENAI_API_KEY", ctx);
		assertEquals("sk-test-123", resolved);
	}

	@Test
	public void testResolveSecretWithPrefix() {
		User alice = venue.getVenueState().users().ensure(ALICE_DID);
		SecretStore.Keys encKey = SecretStore.keys(venue.getKeyPair());
		alice.secrets().store("MY_KEY", "secret-value", encKey);

		RequestContext ctx = RequestContext.of(ALICE_DID);
		String resolved = venue.resolveSecret("/s/MY_KEY", ctx);
		assertEquals("secret-value", resolved);
	}

	@Test
	public void testResolveSecretMissing() {
		venue.getVenueState().users().ensure(ALICE_DID);

		RequestContext ctx = RequestContext.of(ALICE_DID);
		assertNull(venue.resolveSecret("NONEXISTENT", ctx));
		assertNull(venue.resolveSecret("/s/NONEXISTENT", ctx));
	}

	@Test
	public void testResolveSecretAnonymous() {
		assertNull(venue.resolveSecret("OPENAI_API_KEY", RequestContext.ANONYMOUS));
	}

	@Test
	public void testResolveSecretUserIsolation() {
		SecretStore.Keys encKey = SecretStore.keys(venue.getKeyPair());

		User alice = venue.getVenueState().users().ensure(ALICE_DID);
		alice.secrets().store("MY_KEY", "alice-secret", encKey);

		venue.getVenueState().users().ensure(BOB_DID);
		RequestContext bobCtx = RequestContext.of(BOB_DID);
		assertNull(venue.resolveSecret("MY_KEY", bobCtx));

		RequestContext aliceCtx = RequestContext.of(ALICE_DID);
		assertEquals("alice-secret", venue.resolveSecret("MY_KEY", aliceCtx));
	}

	@Test
	public void testResolveSecretNullInputs() {
		assertNull(venue.resolveSecret(null, RequestContext.of(ALICE_DID)));
		assertNull(venue.resolveSecret("SOME_KEY", null));
		assertNull(venue.resolveSecret("/s/", RequestContext.of(ALICE_DID)));
	}

	// ========== Configured-secret bootstrap ==========

	@Test
	public void testProvisionConfiguredSecrets() {
		AString externalDID = Strings.create("did:key:z6MkExternal-" + System.nanoTime());
		AMap<AString, ACell> cfg = Maps.of(
			Config.SECRETS, Maps.of(
				Strings.create("venue"), Maps.of(
					Strings.create("OPENAI_API_KEY"), Strings.create("sk-venue"),
					Strings.create("ANTHROPIC_API_KEY"), Strings.create("sk-anth")),
				Strings.create("public"), Maps.of(
					Strings.create("OPENAI_API_KEY"), Strings.create("sk-public")),
				externalDID, Maps.of(
					Strings.create("FOO"), Strings.create("bar"))));

		Engine e = Engine.createTemp(cfg);
		try {
			int provisioned = e.provisionConfiguredSecrets();
			assertEquals(4, provisioned, "All four secrets should be provisioned");

			AString venueDID = e.getDIDString();
			AString publicDID = Strings.create(venueDID.toString() + ":public");

			// Each user keeps its own value — no cross-user leakage
			assertEquals("sk-venue",
				e.resolveSecret("OPENAI_API_KEY", RequestContext.of(venueDID)));
			assertEquals("sk-anth",
				e.resolveSecret("ANTHROPIC_API_KEY", RequestContext.of(venueDID)));
			assertEquals("sk-public",
				e.resolveSecret("OPENAI_API_KEY", RequestContext.of(publicDID)));
			assertEquals("bar",
				e.resolveSecret("FOO", RequestContext.of(externalDID)));

			// Names not configured for a user remain unset
			assertNull(e.resolveSecret("ANTHROPIC_API_KEY", RequestContext.of(publicDID)));
			assertNull(e.resolveSecret("FOO", RequestContext.of(venueDID)));
		} finally {
			e.close();
		}
	}

	@Test
	public void testProvisionConfiguredSecretsOverwrites() {
		AMap<AString, ACell> cfg = Maps.of(
			Config.SECRETS, Maps.of(
				Strings.create("public"), Maps.of(
					Strings.create("KEY1"), Strings.create("from-config"))));
		Engine e = Engine.createTemp(cfg);
		try {
			AString publicDID = Strings.create(e.publicPrincipal().toString());

			// Pre-existing user-set value is overwritten by config
			User pub = e.getVenueState().users().ensure(publicDID);
			SecretStore.Keys encKey = SecretStore.keys(e.getKeyPair());
			pub.secrets().store("KEY1", "from-runtime", encKey);
			assertEquals("from-runtime", e.resolveSecret("KEY1", RequestContext.of(publicDID)));

			assertEquals(1, e.provisionConfiguredSecrets());
			assertEquals("from-config", e.resolveSecret("KEY1", RequestContext.of(publicDID)));
		} finally {
			e.close();
		}
	}

	@Test
	public void testProvisionConfiguredSecretsForAUserInShortForm() {
		AMap<AString, ACell> cfg = Maps.of(Config.SECRETS, Maps.of(
			Strings.create("u:alice"), Maps.of(Strings.create("FOO"), Strings.create("bar"))));
		Engine e = Engine.createTemp(cfg.assoc(Config.HOSTNAME, Strings.create("secrets.test.covia.example")));
		try {
			assertEquals(1, e.provisionConfiguredSecrets());
			assertEquals("bar", e.resolveSecret("FOO", RequestContext.of(e.managedUserDID(Strings.create("alice")))));
		} finally {
			e.close();
		}
		// A venue with no public hostname names no such user, and skips the entry
		Engine plain = Engine.createTemp(cfg);
		try {
			assertEquals(0, plain.provisionConfiguredSecrets());
		} finally {
			plain.close();
		}
	}

	@Test
	public void testProvisionConfiguredSecretsAbsent() {
		assertEquals(0, venue.provisionConfiguredSecrets(),
			"No secrets configured → returns 0, no error");
	}

	// ========== Secret field redaction ==========

	private AMap<AString, ACell> echoMetaWithSecretFields(String... secrets) {
		AVector<ACell> sf = Vectors.empty();
		for (String s : secrets) sf = sf.append(Strings.create(s));
		return Maps.of(
			Fields.OPERATION, Maps.of(
				Fields.ADAPTER, "test:echo",
				Strings.intern("secretFields"), sf
			)
		);
	}

	@Test
	public void testSecretFieldRedactedInJobRecord() {
		AMap<AString, ACell> meta = echoMetaWithSecretFields("apiKey");
		ACell input = Maps.of("prompt", "hello", "apiKey", "sk-secret-123");

		Job job = venue.jobs().invokeOperation(meta, input, venue.venueContext());
		ACell result = job.awaitResult(5000);
		assertNotNull(result);

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), venue.venueContext());
		ACell storedInput = record.get(Fields.INPUT);
		assertEquals(Fields.HIDDEN, RT.getIn(storedInput, "apiKey"));

		assertEquals("hello", RT.getIn(storedInput, "prompt").toString());
	}

	@Test
	public void testAdapterReceivesUnredactedInput() {
		AMap<AString, ACell> meta = echoMetaWithSecretFields("apiKey");
		ACell input = Maps.of("prompt", "hello", "apiKey", "sk-secret-123");

		Job job = venue.jobs().invokeOperation(meta, input, venue.venueContext());
		ACell result = job.awaitResult(5000);

		assertEquals("sk-secret-123", RT.getIn(result, "apiKey").toString());
	}

	@Test
	public void testNoSecretFieldsPassesInputUnchanged() {
		AMap<AString, ACell> meta = Maps.of(
			Fields.OPERATION, Maps.of(Fields.ADAPTER, "test:echo")
		);
		ACell input = Maps.of("apiKey", "sk-visible-key");

		Job job = venue.jobs().invokeOperation(meta, input, venue.venueContext());
		job.awaitResult(5000);

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), venue.venueContext());
		ACell storedInput = record.get(Fields.INPUT);
		assertEquals("sk-visible-key", RT.getIn(storedInput, "apiKey").toString());
	}

	@Test
	public void testSecretFieldMissingFromInputIsIgnored() {
		AMap<AString, ACell> meta = echoMetaWithSecretFields("apiKey");
		ACell input = Maps.of("prompt", "hello");

		Job job = venue.jobs().invokeOperation(meta, input, venue.venueContext());
		ACell result = job.awaitResult(5000);
		assertNotNull(result);

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), venue.venueContext());
		ACell storedInput = record.get(Fields.INPUT);
		assertEquals("hello", RT.getIn(storedInput, "prompt").toString());
		assertNull(RT.getIn(storedInput, "apiKey"));
	}

	// ========== Secret operations ==========

	@Test
	public void testSecretSetOperation() {
		RequestContext aliceCtx = RequestContext.of(ALICE_DID);
		ACell input = Maps.of("name", "MY_KEY", "value", "my-secret-value");
		Job job = venue.jobs().invokeOperation("v/ops/secret/set", input, aliceCtx);
		ACell result = job.awaitResult(5000);
		assertNotNull(result);
		assertEquals(Strings.create("MY_KEY"), RT.getIn(result, "name"));

		User alice = venue.getVenueState().users().user(ALICE_DID);
		SecretStore.Keys encKey = SecretStore.keys(venue.getKeyPair());
		assertEquals("my-secret-value", alice.secrets().decrypt("MY_KEY", encKey).toString());

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), aliceCtx);
		assertEquals(Fields.HIDDEN, RT.getIn(record.get(Fields.INPUT), "value"));
	}

	@Test
	public void testSecretExtractAlwaysDenied() {
		User alice = venue.getVenueState().users().ensure(ALICE_DID);
		SecretStore.Keys encKey = SecretStore.keys(venue.getKeyPair());
		alice.secrets().store("STOLEN_KEY", "do-not-leak", encKey);

		RequestContext aliceCtx = RequestContext.of(ALICE_DID);
		Job job = venue.jobs().invokeOperation(
			"v/ops/secret/extract", Maps.of("name", "STOLEN_KEY"), aliceCtx);

		assertThrows(Exception.class, () -> job.awaitResult(5000));

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), aliceCtx);
		assertNotNull(record);
		assertNull(record.get(Fields.OUTPUT), "Failed job should have no output");
	}

	@Test
	public void testSecretOutputRedactionViaEcho() {
		AMap<AString, ACell> meta = echoMetaWithSecretFields("value");
		ACell input = Maps.of("value", "secret-output-test");

		Job job = venue.jobs().invokeOperation(meta, input, venue.venueContext());
		ACell result = job.awaitResult(5000);

		assertEquals("secret-output-test", RT.getIn(result, "value").toString());

		AMap<AString, ACell> record = venue.jobs().getJobData(job.getID(), venue.venueContext());
		ACell storedOutput = record.get(Fields.OUTPUT);
		assertEquals(Fields.HIDDEN, RT.getIn(storedOutput, "value"));
	}

	@Test
	public void testDLFSStorageConfig() throws IOException {
		AMap<AString, ACell> config = Maps.of(
			Config.STORAGE, Maps.of(Config.CONTENT, Config.STORAGE_TYPE_DLFS),
			Config.MAX_CONTENT_SIZE, 64
		);

		Engine dlfsVenue = Engine.createTemp(config);
		try {
			assertNotNull(dlfsVenue);

			String testContent = "DLFS storage test content";
			Blob contentBlob = Blob.wrap(testContent.getBytes());
			Hash contentHash = Hashing.sha256(contentBlob.getBytes());

			AMap<AString, ACell> metadata = Maps.of(
				Fields.NAME, "dlfs-test-asset",
				Fields.CONTENT, Maps.of(Fields.SHA256, contentHash.toHexString())
			);

			Hash assetId = dlfsVenue.storeAsset(JSON.printPretty(metadata), null);
			assertNotNull(assetId);

			dlfsVenue.putContent(dlfsVenue.getMetaValue(assetId),
				new ByteArrayInputStream(testContent.getBytes()));

			try (InputStream retrievedStream =
					dlfsVenue.getContentStream(dlfsVenue.getMetaValue(assetId))) {
				assertNotNull(retrievedStream);
				String retrievedContent = new String(retrievedStream.readAllBytes());
				assertEquals(testContent, retrievedContent);
			}

			// Uploads stream into the store: the size limit and the hash are
			// checked as the bytes arrive, and refused content is never stored.
			byte[] tooLarge = new byte[65];
			Hash tooLargeAsset = dlfsVenue.storeAsset(JSON.printPretty(Maps.of(
				Fields.NAME, "too-large",
				Fields.CONTENT, Maps.of(Fields.SHA256, Hashing.sha256(tooLarge).toHexString()))), null);
			covia.exception.InvalidInputException large = assertThrows(covia.exception.InvalidInputException.class, () ->
				dlfsVenue.putContent(dlfsVenue.getMetaValue(tooLargeAsset), new ByteArrayInputStream(tooLarge)));
			assertTrue(large.getMessage().startsWith(Engine.CONTENT_TOO_LARGE), large.getMessage());
			assertNull(dlfsVenue.getContentStream(dlfsVenue.getMetaValue(tooLargeAsset)));

			Hash mismatchAsset = dlfsVenue.storeAsset(JSON.printPretty(Maps.of(
				Fields.NAME, "mismatched",
				Fields.CONTENT, Maps.of(Fields.SHA256, Hashing.sha256("declared".getBytes()).toHexString()))), null);
			covia.exception.InvalidInputException mismatch = assertThrows(covia.exception.InvalidInputException.class, () ->
				dlfsVenue.putContent(dlfsVenue.getMetaValue(mismatchAsset), new ByteArrayInputStream("sent".getBytes())));
			assertTrue(mismatch.getMessage().startsWith(ContentStorage.HASH_MISMATCH), mismatch.getMessage());
			assertNull(dlfsVenue.getContentStream(dlfsVenue.getMetaValue(mismatchAsset)));
		} finally {
			dlfsVenue.close();
		}
	}

	// ========== DID document — did:web alias presentation (covia#167) ==========

	@Test
	public void testDIDDocumentDefaultsToDIDKey() {
		// No public hostname (the default, localhost):
		// the document id IS the canonical did:key and there is no alias.
		Engine plain = Engine.createTemp(null);
		try {
			AMap<AString, ACell> ddo = plain.getDIDDocument("https://localhost:8080/api/v1");
			assertEquals(plain.getDIDString(), ddo.get(Strings.create("id")));
			assertNull(ddo.get(Strings.create("alsoKnownAs")));
		} finally {
			plain.close();
		}
	}

	@Test
	public void testDIDDocumentServesWebAliasForPublicHostname() {
		Engine webVenue = Engine.createTemp(Maps.of(
			Config.HOSTNAME, Strings.create("venue-x.example.com")));
		try {
			AMap<AString, ACell> ddo = webVenue.getDIDDocument("https://venue-x.example.com/api/v1");

			// Strict did:web resolution: document id equals the DID being resolved.
			assertEquals(Strings.create("did:web:venue-x.example.com"),
				ddo.get(Strings.create("id")));

			// The canonical did:key identity is bound via alsoKnownAs.
			AVector<?> aka = (AVector<?>) ddo.get(Strings.create("alsoKnownAs"));
			assertNotNull(aka, "alias document must carry alsoKnownAs");
			assertEquals(webVenue.getDIDString(), aka.get(0));
			assertTrue(webVenue.getDIDString().toString().startsWith("did:key:"),
				"canonical venue identity stays did:key");

			// Same ed25519 root of trust: the verification method carries the
			// venue keypair's multikey, anchored on the did:web document id.
			ACell vm = ((AVector<?>) ddo.get(Strings.create("verificationMethod"))).get(0);
			AString mk = RT.ensureString(RT.getIn(vm, "publicKeyMultibase"));
			assertEquals(convex.core.crypto.util.Multikey.encodePublicKey(webVenue.getAccountKey()), mk);
			assertEquals(Strings.create("did:web:venue-x.example.com"),
				RT.getIn(vm, "controller"));
		} finally {
			webVenue.close();
		}
	}

	@Test
	public void testJarVersionPrefersMavenDescriptor() {
		// Embedded in a host's fat jar, the single manifest names the host;
		// the venue's Maven descriptor names the venue (#420).
		java.util.Properties descriptor = new java.util.Properties();
		descriptor.setProperty("version", "0.9.6");
		assertEquals("0.9.6", Engine.versionFrom(descriptor, Engine.class.getPackage()));
		assertEquals("0.9.6", Engine.versionFrom(descriptor, null));

		// No descriptor: the manifest, else "dev" — the behaviour before #420.
		String manifest = Engine.class.getPackage().getImplementationVersion();
		assertEquals((manifest != null) ? manifest : "dev",
			Engine.versionFrom(null, Engine.class.getPackage()));
		assertEquals("dev", Engine.versionFrom(new java.util.Properties(), null));

		// Whatever this build carries, the venue never reports a blank version.
		assertFalse(Engine.jarVersion().isBlank());
	}

	@Test
	public void contextDecidesWhatAPrincipalMayDoNow() {
		AString owner = TestEngine.uniqueDID("context-owner");
		venue.getVenueState().users().ensure(owner);
		AVector<ACell> caps = Vectors.of(Maps.of(convex.auth.ucan.Capability.CAN, Strings.create("invoke")));
		venue.jobs().invokeOperation("v/ops/agent/create", Maps.of(Fields.AGENT_ID, "worker",
			Fields.CONFIG, Maps.of(Config.CAPS, caps)), RequestContext.of(owner)).awaitResult(5000);
		AString worker = covia.grid.Principals.agentDID(owner, Strings.create("worker"));

		// In its own namespace a user is unrestricted, and an agent-shaped name holds nothing.
		assertEquals(owner, venue.context(owner).getUserDID());
		assertNull(venue.context(owner).getCaps());
		assertEquals(worker, venue.context(worker).getUserDID());
		assertEquals(Vectors.empty(), venue.context(worker).getCaps());

		// For its owner, the owner's agent acts as itself in the owner's namespace, under its own caps.
		RequestContext agent = venue.context(owner, worker);
		assertEquals(worker, agent.getAuthorityDID());
		assertEquals(owner, agent.getUserDID());
		assertEquals(caps, agent.getCaps());
		assertNull(venue.context(owner, owner).getCaps());
		assertEquals(Vectors.empty(), venue.context(owner,
			covia.grid.Principals.agentDID(owner, Strings.create("gone"))).getCaps(), "an agent that is gone holds nothing");

		// The owner comes from the record: anyone else's agent, or any other user, is refused.
		AString other = TestEngine.uniqueDID("context-other");
		assertThrows(covia.exception.AuthException.class, () -> venue.context(other, worker));
		assertThrows(covia.exception.AuthException.class, () -> venue.context(owner, other));

		// The public principal acts only as itself, under the public scope.
		AString publicDID = venue.publicPrincipal();
		RequestContext anonymous = venue.context(owner, publicDID);
		assertEquals(publicDID, anonymous.getUserDID());
		assertEquals(venue.getAuth().getPublicScope(publicDID), anonymous.getCaps());
	}
}
