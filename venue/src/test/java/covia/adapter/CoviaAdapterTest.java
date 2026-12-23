package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import convex.lattice.ALatticeComponent;
import covia.lattice.CoviaPath;
import covia.lattice.Entry;
import covia.lattice.Namespace;
import covia.lattice.ValuePath;
import covia.lattice.Workspace;
import covia.venue.Agent;
import covia.venue.Engine;
import covia.venue.JobIndex;
import covia.venue.RequestContext;
import covia.venue.User;
import covia.venue.TestEngine;

/**
 * Tests for the CoviaAdapter: lattice read, write, delete, and list operations.
 *
 * <p>Uses the shared {@link TestEngine#ENGINE}; each test gets its own user
 * DID via {@link TestEngine#uniqueDID(TestInfo)} so writes don't collide
 * across tests.</p>
 */
public class CoviaAdapterTest {

	private final Engine engine = TestEngine.ENGINE;
	// ALICE / BOB are per-test (not static) so each test sees a fresh user
	// namespace within the shared engine.
	private AString ALICE_DID;
	private RequestContext ALICE;
	private RequestContext BOB;

	@BeforeEach
	public void setup(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
		ALICE = RequestContext.of(ALICE_DID);
		BOB = RequestContext.of(Strings.create(ALICE_DID.toString() + "-bob"));

		// Create an agent so there's data to read
		Job createJob = engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "test-agent",
				Fields.CONFIG, Maps.of("model", "gpt-4"),
				Agent.KEY_STATE, Maps.of("counter", CVMLong.ZERO)),
			ALICE);
		createJob.awaitResult(5000);
	}

	// ========== writes in a venue transaction ==========

	/** A write in a venue transaction commits with it, or not at all; a path outside this venue's lattice is left to the caller. */
	@Test
	public void testWriteInCommitsWithItsTransaction() {
		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		covia.venue.VenueState venue = engine.getVenueState();
		AString path = Strings.create("w/handoff/out");
		ACell value = Maps.of("ok", "yes");
		assertThrows(IllegalStateException.class, () -> venue.execute(draft -> {
			assertTrue(covia.writeIn(draft, ALICE, path, value));
			throw new IllegalStateException("rollback");
		}));
		assertEquals(CVMBool.FALSE, RT.getIn(read(path), "exists"), "a rolled back transaction writes nothing");

		venue.execute(draft -> assertTrue(covia.writeIn(draft, ALICE, path, value)));
		assertEquals(value, RT.getIn(read(path), Fields.VALUE));

		assertFalse(covia.writeIn(venue, ALICE, Strings.create("did:web:remote.example/w/out"), value),
			"another venue's path is written after the transaction");
		assertFalse(covia.writeIn(venue, ALICE, Strings.create("x/preferences"), value), "so is a view's");
		assertThrows(AuthException.class, () -> venue.execute(draft ->
			covia.writeIn(draft, BOB, Strings.create(ALICE_DID + "/w/handoff/out"), Strings.create("intruder"))),
			"the write's checks are covia:write's");
		assertEquals(value, RT.getIn(read(path), Fields.VALUE));
	}

	private ACell read(AString path) {
		return engine.jobs().invokeOperation("v/ops/covia/read", Maps.of(Fields.PATH, path), ALICE).awaitResult(5000);
	}

	// ========== covia:read ==========

	@Test
	public void testReadAgentRecord() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/test-agent"), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		ACell value = RT.getIn(result, "value");
		assertNotNull(value, "Should read agent record");
		assertEquals(Agent.SLEEPING, RT.getIn(value, Agent.KEY_STATUS));
	}

	@Test
	public void testReadAgentState() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/test-agent/state"), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		ACell value = RT.getIn(result, "value");
		assertNotNull(value);
		assertEquals(CVMLong.ZERO, RT.getIn(value, "counter"));
	}

	@Test
	public void testReadAgentConfig() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/test-agent/config"), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		ACell value = RT.getIn(result, "value");
		assertNotNull(value);
		assertEquals(Strings.create("gpt-4"), RT.getIn(value, "model"));
	}

	@Test
	public void testReadNonExistentPath() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/no-such-agent"), ALICE);
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"));
		assertNull(RT.getIn(result, "value"), "Non-existent path should have no value");
	}

	@Test
	public void testReadWithVectorPath() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, Vectors.of(
				Strings.create("g"), Strings.create("test-agent"), Strings.create("status"))),
			ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Agent.SLEEPING, RT.getIn(result, "value"));
	}

	@Test
	public void testVectorPathSegmentsAreSeparateStrings() {
		// A list position is written as digits, never a number: the component a
		// segment reaches decides what it means. A segment holds no '/', so an
		// array path names the place its segments joined with '/' name.
		Map<AVector<ACell>, String> refused = Map.of(
			Vectors.of("w", "items", CVMLong.ONE),
				String.format(CoviaPath.SEGMENT_NOT_STRING, 2, CVMLong.ONE.getType()),
			Vectors.of("w", "items/0"), String.format(CoviaPath.SEGMENT_HAS_SLASH, 1));
		refused.forEach((path, refusal) -> {
			for (String op : new String[] {"read", "write"}) {
				Job job = engine.jobs().invokeOperation("v/ops/covia/" + op,
					Maps.of(Fields.PATH, path, Fields.VALUE, CVMLong.ONE), ALICE);
				assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(5000), op);
				assertEquals(refusal, job.getErrorMessage(), op);
			}
		});
		assertNull(engine.getVenueState().users().user(ALICE_DID).workspace().read(CoviaPath.parse("items")),
			"a refused path writes nothing");
	}

	/**
	 * Regression: covia:read navigating a Blob-keyed {@code Index} by its hex
	 * key. The sessions Index is a JSON leaf inside the agent record, so typed
	 * lattice navigation stops there — the read falls back to deepGet, whose
	 * Index branch must parse the hex path segment into the Blob key. This path
	 * silently returned {@code exists:false} until fixed (found live over MCP,
	 * not by the map/vector tests above — see CoviaReadIndexNavTest for the
	 * helper-level unit).
	 */
	@Test
	public void testReadSessionByHexIndexKey() {
		// wakeresponse returns {response:"ack"}, so the chat slot completes.
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "sess-agent",
				Fields.CONFIG, Maps.of(Fields.OPERATION, "v/test/ops/wakeresponse")),
			ALICE).awaitResult(5000);

		// A chat creates and persists a session keyed by a Blob sid.
		Job chat = engine.jobs().invokeOperation("v/ops/agent/chat",
			Maps.of(Fields.AGENT_ID, "sess-agent", Fields.MESSAGE, Strings.create("hi")),
			ALICE);
		Blob session = (Blob) RT.getIn(chat.awaitResult(5000), Fields.SESSION_ID);
		assertNotNull(session, "chat should return a sessionId");
		String sid = session.toHexString();

		// Whole session record by its hex key (the failing case).
		Job whole = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/sess-agent/sessions/" + sid), ALICE);
		assertEquals(CVMBool.TRUE, RT.getIn(whole.awaitResult(5000), "exists"),
			"covia:read must resolve a Blob-keyed Index entry by its hex key");

		// Deep field navigation after the Index step.
		Job field = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/sess-agent/sessions/" + sid + "/meta/turns"), ALICE);
		assertEquals(CVMBool.TRUE, RT.getIn(field.awaitResult(5000), "exists"),
			"a deep field after the hex Index key must resolve too");

		// The agent's sessions list as one entry per session (AGENT_SESSIONS.md §5.3).
		ACell list = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g/sess-agent/sessions"), ALICE).awaitResult(5000);
		assertEquals(CVMLong.ONE, RT.getIn(list, "count"));
		assertTrue(String.valueOf(RT.getIn(list, "keys")).contains(sid), String.valueOf(list));
	}

	// ========== covia:read — universal resolution forms ==========
	//
	// Per OPERATIONS.md §4, covia:read accepts every resolvable address form
	// via Engine.resolvePath: bare hex hash, /a/<hash>, /o/<name>, local DID
	// URL, and workspace paths. These tests verify each form works through
	// the covia:read entry point.

	@Test
	public void testReadByBareHexHash() {
		// First find a known asset hash from the venue catalog
		convex.core.data.Hash echoHash = engine.resolveAsset(Strings.create("v/test/ops/echo")).getID();
		assertNotNull(echoHash);

		// Read it via bare hex hash through covia:read
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, Strings.create(echoHash.toHexString())), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		ACell value = RT.getIn(result, "value");
		assertNotNull(value, "should resolve hex hash to asset metadata");
		assertTrue(value instanceof AMap,
			"asset metadata should be a map");
	}

	@Test
	public void testWhitespaceAroundAHashNamesNoAsset() {
		convex.core.data.Hash echoHash = engine.resolveAsset(Strings.create("v/test/ops/echo")).getID();
		String hex = echoHash.toHexString();

		assertEquals(echoHash, AssetAdapter.parseAssetId(Strings.create(hex)));
		assertEquals(echoHash, AssetAdapter.parseAssetId(Strings.create("0x" + hex)));
		assertEquals(echoHash, AssetAdapter.parseAssetId(Strings.create("a/" + hex)));
		assertNull(AssetAdapter.parseAssetId(Strings.create(" " + hex)));
		assertNull(AssetAdapter.parseAssetId(Strings.create(hex + " ")));
		assertNull(AssetAdapter.parseAssetId(Strings.create("a/ " + hex)));

		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, Strings.create(" " + hex)), ALICE);
		assertThrows(RuntimeException.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testReadBySlashAHash() {
		convex.core.data.Hash echoHash = engine.resolveAsset(Strings.create("v/test/ops/echo")).getID();

		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, Strings.create("/a/" + echoHash.toHexString())), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertNotNull(RT.getIn(result, "value"));
	}

	@Test
	public void testReadByLeadingSlashOPath() {
		// Write inline metadata to /o/test-op
		ACell opMeta = Maps.of(
			"name", "Test Custom Op",
			"operation", Maps.of("adapter", "test:echo")
		);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "o/test-op", Fields.VALUE, opMeta), ALICE)
			.awaitResult(5000);

		// Read via /o/test-op (with leading slash) — universal form
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "/o/test-op"), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(opMeta, RT.getIn(result, "value"));
	}

	@Test
	public void testReadByLocalDIDURL() {
		// Construct a local DID URL pointing at an existing asset
		convex.core.data.Hash echoHash = engine.resolveAsset(Strings.create("v/test/ops/echo")).getID();
		String didUrl = engine.getDIDString().toString() + "/a/" + echoHash.toHexString();

		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, Strings.create(didUrl)), ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertNotNull(RT.getIn(result, "value"),
			"local DID URL should resolve through universal resolution");
	}

	@Test
	public void testReadNonExistentHashReturnsExistsFalse() {
		// A well-formed but non-existent hash returns exists=false, not error
		Job job = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH,
				"/a/0000000000000000000000000000000000000000000000000000000000000000"),
			ALICE);
		ACell result = job.awaitResult(5000);

		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"));
	}

	// ========== covia:write — value required ==========

	@Test
	public void testWriteWithoutValueFails() {
		// A write with only a path (no 'value' key) must fail loudly rather than
		// silently creating a null entry — guards against LLM tool calls that omit
		// the required argument.
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/novalue"), ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000),
			"write without a value should fail");

		// The path must not have been created.
		Job read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/novalue"), ALICE);
		assertEquals(CVMBool.FALSE, RT.getIn(read.awaitResult(5000), "exists"),
			"a failed write must not create the path");
	}

	@Test
	public void testWriteAndAppendKeepAJsonLookingStringAsAString() {
		// A Covia operation's input may be any JSON value, and 'value' declares
		// no type, so a string is a valid value even when it looks like JSON.
		// It is stored verbatim: string-to-object parsing is allowed only at
		// tool-call boundaries whose schema admits nothing but an object (#508).
		// Repairing it here would make the same call store different types
		// depending on how the caller happened to encode it (#89).
		AString jsonish = Strings.create("{\"a\": 1, \"b\": [2, 3]}");
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/verbatim/map-like", Fields.VALUE, jsonish), ALICE)
			.awaitResult(5000);
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/verbatim/map-like"), ALICE).awaitResult(5000);
		assertEquals(jsonish, RT.getIn(read, "value"), "a JSON-looking string is stored as the string it is");

		AString arrayish = Strings.create("[1, 2]");
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/verbatim/log", Fields.VALUE, arrayish), ALICE)
			.awaitResult(5000);
		ACell log = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/verbatim/log"), ALICE).awaitResult(5000);
		assertEquals(Vectors.of(arrayish), RT.getIn(log, "value"), "append stores the element verbatim");
	}

	@Test
	public void testWriteExplicitNullStoresPresentNull() {
		// An explicit null is a value, not a delete: it stores a present null,
		// distinct from an absent path. covia:read reports exists:true, value:null.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nullable", Fields.VALUE, Strings.create("x")), ALICE)
			.awaitResult(5000);
		ACell res = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nullable", Fields.VALUE, null), ALICE)
			.awaitResult(5000);
		assertNotNull(res, "explicit null write should complete");

		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/nullable"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "exists"),
			"a stored null is present, not absent");
		assertNull(RT.getIn(read, "value"), "the stored value is null");
	}

	// ========== covia null value semantics — present null vs absent ==========

	@Test
	public void testNullDistinctFromAbsent() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nulls/a", Fields.VALUE, null), ALICE).awaitResult(5000);

		ACell present = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/nulls/a"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(present, "exists"), "a stored null is present");
		assertNull(RT.getIn(present, "value"));

		ACell absent = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/nulls/neverWritten"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(absent, "exists"), "an unwritten sibling is absent");
	}

	@Test
	public void testTopLevelNullIsPresent() {
		// A two-segment path (parent = the namespace root) must resolve presence too.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/topnull", Fields.VALUE, null), ALICE).awaitResult(5000);
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/topnull"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "exists"));
		assertNull(RT.getIn(read, "value"));
	}

	@Test
	public void testListShowsNullValuedKey() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nlist/a", Fields.VALUE, null), ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nlist/b", Fields.VALUE, CVMLong.create(5)), ALICE).awaitResult(5000);

		ACell list = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "w/nlist"), ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(2), RT.getIn(list, "count"), "a null-valued key is still a key");
		String keys = String.valueOf(RT.getIn(list, "keys"));
		assertTrue(keys.contains("a") && keys.contains("b"), "both keys listed, got: " + keys);
	}

	@Test
	public void testDeleteRemovesWhereNullDoesNot() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/ndel/a", Fields.VALUE, null), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/ndel/a"), ALICE).awaitResult(5000), "exists"),
			"null write is present");

		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/ndel/a"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/ndel/a"), ALICE).awaitResult(5000), "exists"),
			"delete removes the entry — now absent");
	}

	@Test
	public void testAggregateCountsNullEntries() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nagg", Fields.VALUE, Maps.of("a", null, "b", CVMLong.create(1))),
			ALICE).awaitResult(5000);
		ACell agg = engine.jobs().invokeOperation("v/ops/covia/aggregate",
			Maps.of(Fields.PATH, "w/nagg"), ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(2), RT.getIn(agg, "count"), "a present null entry is counted");
	}

	@Test
	public void testOverwriteNullWithValue() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nover", Fields.VALUE, null), ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/nover", Fields.VALUE, Strings.create("real")), ALICE).awaitResult(5000);
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/nover"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read, "exists"));
		assertEquals(Strings.create("real"), RT.getIn(read, "value"), "null replaced by a real value");
	}

	// ========== covia:copy — server-side value duplication ==========

	@Test
	public void testCopyWorkspaceValue() {
		// Write a value at one workspace path, copy to another
		ACell original = Maps.of("a", CVMLong.create(1), "b", Strings.create("hello"));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/source", Fields.VALUE, original), ALICE)
			.awaitResult(5000);

		Job copyJob = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "w/source",
				Strings.create("to"), "w/dest"), ALICE);
		ACell copyResult = copyJob.awaitResult(5000);
		assertNull(RT.getIn(copyResult, "pathCreated"));  // top-level copy builds no hierarchy

		// Read both — they should be equal
		Job readSource = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/source"), ALICE);
		Job readDest = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/dest"), ALICE);
		assertEquals(original, RT.getIn(readSource.awaitResult(5000), "value"));
		assertEquals(original, RT.getIn(readDest.awaitResult(5000), "value"));
	}

	@Test
	public void testCopyVenueOpToOwnSlashO() {
		// Snapshot a venue op into the user's /o/
		// (json:merge is installed at v/ops/json/merge by JSONAdapter migration)
		Job copyJob = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "v/ops/json/merge",
				Strings.create("to"), "o/my-merge"), ALICE);
		ACell result = copyJob.awaitResult(5000);
		assertNull(RT.getIn(result, "pathCreated"));  // top-level copy builds no hierarchy

		// Read the destination — it should be the full operation metadata
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/my-merge"), ALICE);
		ACell metadata = RT.getIn(readJob.awaitResult(5000), "value");
		assertNotNull(metadata);
		assertTrue(metadata instanceof AMap);
		assertEquals(Strings.create("JSON Merge"),
			RT.getIn(metadata, "name"));
	}

	@Test
	public void testCopyMissingSourceFails() {
		// Source path doesn't exist — copy should fail
		Job job = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "w/no-such-thing",
				Strings.create("to"), "w/dest"), ALICE);
		// awaitResult throws when the job fails
		assertThrows(Exception.class, () -> job.awaitResult(5000),
			"copy from missing source should fail");
	}

	@Test
	public void testCopyMissingArgsFails() {
		// Missing 'to'
		Job job1 = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "w/anything"), ALICE);
		assertThrows(Exception.class, () -> job1.awaitResult(5000));

		// Missing 'from'
		Job job2 = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("to"), "w/anything"), ALICE);
		assertThrows(Exception.class, () -> job2.awaitResult(5000));
	}

	@Test
	public void testCopyByHashSource() {
		// Copy by hex hash source (universal resolution)
		convex.core.data.Hash echoHash = engine.resolveAsset(Strings.create("v/test/ops/echo")).getID();
		Job copyJob = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), echoHash.toHexString(),
				Strings.create("to"), "o/from-hash"), ALICE);
		ACell result = copyJob.awaitResult(5000);
		assertNull(RT.getIn(result, "pathCreated"));  // top-level copy builds no hierarchy

		// Verify the copy is real metadata
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/from-hash"), ALICE);
		ACell metadata = RT.getIn(readJob.awaitResult(5000), "value");
		assertNotNull(metadata);
		assertTrue(metadata instanceof AMap);
	}

	// ========== covia:list ==========

	@Test
	public void testListAgents() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g"), ALICE);
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("Map"), RT.getIn(result, "type"));
		AVector<ACell> keys = RT.getIn(result, "keys");
		assertNotNull(keys);
		assertEquals(1, keys.count());
		assertEquals(Strings.create("test-agent"), keys.get(0));
	}

	@Test
	public void testListAgentFields() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g/test-agent"), ALICE);
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("Map"), RT.getIn(result, "type"));
		AVector<ACell> keys = RT.getIn(result, "keys");
		assertNotNull(keys);
		assertTrue(keys.count() > 0, "Agent record should have fields");
		CVMLong count = RT.getIn(result, "count");
		assertEquals(keys.count(), count.longValue());
	}

	@Test
	public void testListFieldsAcceptsJsonArrayString() {
		// Two children, each a map with 'status' and 'name' subfields.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/things", Fields.VALUE, Maps.of(
				"a", Maps.of("status", "ok", "name", "Alpha"),
				"b", Maps.of("status", "bad", "name", "Beta"))), ALICE).awaitResult(5000);

		// The documented array form must project correctly whether it arrives as a
		// vector (op form), a comma string (GET form), or a JSON-array string — the
		// last is how some MCP clients serialise it, and it must be parsed, not
		// comma-split into mangled keys that all read exists:false (#379).
		for (ACell fields : new ACell[] {
				Vectors.of("status", "name"),
				Strings.create("status,name"),
				Strings.create("[\"status\", \"name\"]") }) {
			ACell result = engine.jobs().invokeOperation("v/ops/covia/list",
				Maps.of(Fields.PATH, "w/things", Strings.create("fields"), fields), ALICE).awaitResult(5000);
			ACell values = RT.getIn(result, "values");
			assertNotNull(values, "projection present for fields=" + fields);
			assertEquals(CVMBool.TRUE, RT.getIn(values, "a", "status", "exists"), "status read for fields=" + fields);
			assertEquals(Strings.create("ok"), RT.getIn(values, "a", "status", "value"), "status value for fields=" + fields);
			assertEquals(Strings.create("Beta"), RT.getIn(values, "b", "name", "value"), "name value for fields=" + fields);
		}
	}

	@Test
	public void testListLeavesOutLargeFieldValues() {
		AString large = Strings.create("x".repeat(5_000));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/sizes", Fields.VALUE, Maps.of(
				"a", Maps.of("status", "ok", "log", large))), ALICE).awaitResult(5000);
		AMap<AString, ACell> input = Maps.of(Fields.PATH, "w/sizes", "fields", Vectors.of("status", "log"));

		ACell listed = engine.jobs().invokeOperation("v/ops/covia/list", input, ALICE).awaitResult(5000);
		assertEquals(Strings.create("ok"), RT.getIn(listed, "values", "a", "status", "value"));
		assertNull(RT.getIn(listed, "values", "a", "log", "value"));
		assertEquals(CVMBool.TRUE, RT.getIn(listed, "values", "a", "log", "truncated"));
		assertTrue(((CVMLong) RT.getIn(listed, "values", "a", "log", "valueBytes")).longValue() >= 5_000);

		ACell raised = engine.jobs().invokeOperation("v/ops/covia/list",
			input.assoc(Strings.create("maxSize"), CVMLong.create(10_000)), ALICE).awaitResult(5000);
		assertEquals(large, RT.getIn(raised, "values", "a", "log", "value"));

		// The values API reads as much as a read does
		assertEquals(large, RT.getIn(((CoviaAdapter) engine.getAdapter("covia")).handleList(ALICE, input),
			"values", "a", "log", "value"));
	}

	@Test
	public void testListNeedsAPath() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/list", Maps.empty(), ALICE);
		assertThrows(covia.exception.JobFailedException.class, () -> job.awaitResult(5000));
		assertFalse(job.getErrorMessage().isBlank(), "a refusal says why");
	}

	@Test
	public void testListPagination() {
		// Create several agents
		for (int i = 0; i < 5; i++) {
			engine.jobs().invokeOperation("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, "agent-" + i), ALICE).awaitResult(5000);
		}

		// List with limit — should include offset in response
		Job job = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g", Fields.LIMIT, CVMLong.create(3)), ALICE);
		ACell result = job.awaitResult(5000);

		AVector<ACell> keys = RT.getIn(result, "keys");
		CVMLong total = RT.getIn(result, "count");
		assertEquals(3, keys.count(), "Should respect limit");
		assertEquals(6, total.longValue(), "Total should include all agents (5 + test-agent)");
		// offset present because results are truncated
		assertNotNull(RT.getIn(result, "offset"), "Should include offset when truncated");
	}

	@Test
	public void testListNonExistentPath() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g/no-such-agent"), ALICE);
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"));
	}

	@Test
	public void testListVector() {
		// Agent timeline is a vector — should report type and count, no keys
		// First, deliver a message and trigger to create a timeline entry
		Agent agent = engine.getVenueState().users().user(ALICE_DID).agent("test-agent");
		assertNotNull(agent);
		AVector<ACell> timeline = agent.getTimeline();
		assertNotNull(timeline);

		Job job = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g/test-agent/timeline"), ALICE);
		ACell result = job.awaitResult(5000);

		assertNotNull(result);
		assertEquals(Strings.create("Vector"), RT.getIn(result, "type"));
		assertNotNull(RT.getIn(result, "count"));
		assertNull(RT.getIn(result, "keys"), "Vectors should not have keys");
	}

	// ========== Isolation / adversarial ==========

	@Test
	public void testCannotReadOtherUsersData() {
		// Bob should not see Alice's agents
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g/test-agent"), BOB);
		ACell result = readJob.awaitResult(5000);

		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"),
			"Bob should not be able to read Alice's agent");
	}

	@Test
	public void testCannotListOtherUsersAgents() {
		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g"), BOB);
		ACell result = listJob.awaitResult(5000);

		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"),
			"Bob should not see Alice's agent namespace");
	}

	@Test
	public void testNonExistentUserReturnsNotFound() {
		RequestContext NOBODY = RequestContext.of(Strings.create("did:key:z6MkNobody"));

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "g"), NOBODY);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(readResult, "exists"));

		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "g"), NOBODY);
		ACell listResult = listJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(listResult, "exists"));
	}

	@Test
	public void testUnauthenticatedRequestFails() {
		// Anonymous requests should be rejected as an auth failure
		assertThrows(AuthException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/read",
				Maps.of(Fields.PATH, "g"), RequestContext.ANONYMOUS));
	}

	// ========== covia:write ==========

	@Test
	public void testWriteToWorkspace() {
		// Write a string value to /w/
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/notes", Fields.VALUE, Strings.create("hello world")),
			ALICE);
		ACell writeResult = writeJob.awaitResult(5000);
		assertNull(RT.getIn(writeResult, "pathCreated"));  // top-level write builds no hierarchy

		// Read it back
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/notes"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		assertEquals(Strings.create("hello world"), RT.getIn(readResult, "value"));
	}

	@Test
	public void testWriteToOperations() {
		// Write to /o/ namespace
		ACell opDef = Maps.of("type", "custom", "handler", "my-handler");
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "o/my-op", Fields.VALUE, opDef),
			ALICE);
		ACell writeResult = writeJob.awaitResult(5000);
		assertNull(RT.getIn(writeResult, "pathCreated"));  // top-level write builds no hierarchy

		// Read it back
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/my-op"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		assertEquals(Strings.create("custom"), RT.getIn(RT.getIn(readResult, "value"), "type"));
	}

	@Test
	public void testWriteMapValue() {
		ACell mapValue = Maps.of("key1", "val1", "key2", CVMLong.create(42));
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/structured", Fields.VALUE, mapValue),
			ALICE);
		writeJob.awaitResult(5000);

		// Read back and verify structure
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/structured"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		ACell value = RT.getIn(readResult, "value");
		assertEquals(Strings.create("val1"), RT.getIn(value, "key1"));
		assertEquals(CVMLong.create(42), RT.getIn(value, "key2"));
	}

	@Test
	public void testWriteVectorValue() {
		ACell vecValue = Vectors.of(Strings.create("a"), Strings.create("b"), Strings.create("c"));
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/list", Fields.VALUE, vecValue),
			ALICE);
		writeJob.awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/list"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		AVector<ACell> value = RT.getIn(readResult, "value");
		assertNotNull(value);
		assertEquals(3, value.count());
		assertEquals(Strings.create("b"), value.get(1));
	}

	@Test
	public void testWriteNumericValue() {
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/counter", Fields.VALUE, CVMLong.create(99)),
			ALICE);
		writeJob.awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/counter"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMLong.create(99), RT.getIn(readResult, "value"));
	}

	@Test
	public void testWriteOverwritesExistingValue() {
		// Write initial value
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/data", Fields.VALUE, Strings.create("first")),
			ALICE).awaitResult(5000);

		// Overwrite with new value
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/data", Fields.VALUE, Strings.create("second")),
			ALICE).awaitResult(5000);

		// Verify new value
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/data"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(Strings.create("second"), RT.getIn(readResult, "value"));
	}

	// ========== covia:write — JSON-string coercion ==========
	//
	// `value` declares no type, so any JSON value is valid and is stored exactly
	// as supplied. A string that looks like JSON is still a string: the adapter
	// used to parse such strings into structures "for the audit trail", which
	// made the stored type depend on how the caller happened to encode the
	// call (#89). Structure comes from structured input; string-to-object
	// parsing lives only at tool-call boundaries whose schema admits nothing
	// but an object (#508). See testWriteAndAppendKeepAJsonLookingStringAsAString.

	@Test
	public void testWritePlainStringNotCoerced() {
		// Strings that are not JSON delimiters must be stored as-is.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/note", Fields.VALUE, Strings.create("just a note")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/note"), ALICE);
		assertEquals(Strings.create("just a note"),
			RT.getIn(readJob.awaitResult(5000), "value"));
	}

	@Test
	public void testWriteMalformedJsonStringPreserved() {
		// Looks like JSON but isn't — must not throw, must store original string.
		String malformed = "{not really json}";
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/note2", Fields.VALUE, Strings.create(malformed)),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/note2"), ALICE);
		assertEquals(Strings.create(malformed),
			RT.getIn(readJob.awaitResult(5000), "value"));
	}

	@Test
	public void testWriteMultipleKeys() {
		// Write several keys to workspace
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/alpha", Fields.VALUE, Strings.create("A")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/beta", Fields.VALUE, Strings.create("B")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/gamma", Fields.VALUE, Strings.create("C")),
			ALICE).awaitResult(5000);

		// List workspace keys
		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "w"), ALICE);
		ACell listResult = listJob.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(listResult, "exists"));
		assertEquals(Strings.create("Map"), RT.getIn(listResult, "type"));
		CVMLong count = RT.getIn(listResult, "count");
		assertEquals(3, count.longValue());
	}

	@Test
	public void testWriteCreatesUserNamespace() {
		// New user with no prior state can write
		RequestContext CAROL = RequestContext.of(Strings.create("did:key:z6MkCarol"));
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/first-entry", Fields.VALUE, Strings.create("hello")),
			CAROL);
		ACell writeResult = writeJob.awaitResult(5000);
		assertNull(RT.getIn(writeResult, "pathCreated"));  // top-level write builds no hierarchy

		// Read back confirms it persisted
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/first-entry"), CAROL);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		assertEquals(Strings.create("hello"), RT.getIn(readResult, "value"));
	}

	// ========== covia:write — namespace restrictions ==========

	@Test
	public void testCannotWriteToAgentsNamespace() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "g/fake-agent", Fields.VALUE, Strings.create("hack")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testCannotWriteToSecretsNamespace() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "s/my-secret", Fields.VALUE, Strings.create("hack")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testCannotWriteToJobsNamespace() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "j/some-job", Fields.VALUE, Strings.create("hack")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testCannotWriteWithPathTooShort() {
		// Just "w" with no key is invalid
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w", Fields.VALUE, Strings.create("no-key")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testUnauthenticatedWriteFails() {
		assertThrows(AuthException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, "w/test", Fields.VALUE, Strings.create("nope")),
				RequestContext.ANONYMOUS));
	}

	// ========== covia:delete ==========

	@Test
	public void testDeleteFromWorkspace() {
		// Write then delete
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/ephemeral", Fields.VALUE, Strings.create("temporary")),
			ALICE).awaitResult(5000);

		Job deleteJob = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/ephemeral"), ALICE);
		ACell deleteResult = deleteJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(deleteResult, "deleted"), "a value was present and removed");

		// Verify it's gone
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/ephemeral"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(readResult, "exists"));
	}

	@Test
	public void testDeleteFromOperations() {
		// Write then delete in /o/
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "o/temp-op", Fields.VALUE, Maps.of("x", CVMLong.ONE)),
			ALICE).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "o/temp-op"), ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/temp-op"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(readResult, "exists"));
	}

	@Test
	public void testDeleteNonExistentKeyIsIdempotent() {
		// Deleting something that doesn't exist should succeed silently
		Job deleteJob = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/never-existed"), ALICE);
		ACell deleteResult = deleteJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(deleteResult, "deleted"), "no-op: nothing was there");
	}

	@Test
	public void testDeleteDoesNotAffectOtherKeys() {
		// Write two keys
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/keep", Fields.VALUE, Strings.create("kept")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/remove", Fields.VALUE, Strings.create("removed")),
			ALICE).awaitResult(5000);

		// Delete one
		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/remove"), ALICE).awaitResult(5000);

		// Other key still exists
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/keep"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		assertEquals(Strings.create("kept"), RT.getIn(readResult, "value"));
	}

	@Test
	public void testCannotDeleteFromAgentsNamespace() {
		Job job = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "g/test-agent"), ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testUnauthenticatedDeleteFails() {
		assertThrows(AuthException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/delete",
				Maps.of(Fields.PATH, "w/test"), RequestContext.ANONYMOUS));
	}

	// ========== covia:delete — secrets (s/ is delete-only, #166) ==========

	@Test
	public void testDeleteOwnSecret() {
		// Store via secret:set (the only write path into s/) ...
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "doomed-key", Fields.VALUE, Strings.create("sk-123")),
			ALICE).awaitResult(5000);
		assertTrue(engine.getVenueState().users().user(ALICE_DID).secrets().exists("doomed-key"),
			"secret stored before deletion");

		// ... remove via covia:delete s/NAME (whole record)
		ACell deleteResult = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "s/doomed-key"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(deleteResult, "deleted"), "the secret was present and removed");

		assertFalse(engine.getVenueState().users().user(ALICE_DID).secrets().exists("doomed-key"),
			"secret removed from the caller's store");
	}

	@Test
	public void testSecretDeleteRejectsDeepPath() {
		// Partial deletion inside an {encrypted, updated} record is never
		// meaningful — whole records only.
		Job job = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "s/some-key/encrypted"), ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	@Test
	public void testDeleteNonExistentSecretIsIdempotent() {
		ACell deleteResult = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "s/never-stored"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(deleteResult, "deleted"), "no-op: secret not present");
	}

	@Test
	public void testCannotAppendToSecretsNamespace() {
		// s/ is delete-only on the covia CRUD surface — append stays closed
		// just like write (records are created exclusively through secret:set).
		Job job = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "s/my-secret", Fields.VALUE, Strings.create("hack")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
	}

	// ========== #147 mutation outcome fields — existed / index ==========

	@Test
	public void testWriteReportsCreatedVsReplaced() {
		ACell created = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/m147", Fields.VALUE, CVMLong.ONE), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(created, "existed"), "first write creates");

		ACell replaced = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/m147", Fields.VALUE, CVMLong.create(2)), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(replaced, "existed"), "second write replaces");
	}

	@Test
	public void testReplacingAStoredNullReportsExisted() {
		// A stored null counts as present — replacing it reports existed:true.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/m147n", Fields.VALUE, null), ALICE).awaitResult(5000);
		ACell replaced = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/m147n", Fields.VALUE, Strings.create("x")), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(replaced, "existed"), "a stored null is present");
	}

	@Test
	public void testAppendReportsExistedIndexAndSize() {
		ACell first = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/m147a", Fields.VALUE, Strings.create("a")), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(first, "existed"), "first append creates the vector");
		assertEquals(CVMLong.create(0), RT.getIn(first, "index"), "landed at index 0");
		assertEquals(CVMLong.create(1), RT.getIn(first, "newSize"));

		ACell second = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/m147a", Fields.VALUE, Strings.create("b")), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(second, "existed"), "second append extends");
		assertEquals(CVMLong.create(1), RT.getIn(second, "index"), "landed at index 1");
		assertEquals(CVMLong.create(2), RT.getIn(second, "newSize"));
	}

	@Test
	public void testCopyReportsExisted() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/m147src", Fields.VALUE, Strings.create("s")), ALICE).awaitResult(5000);

		ACell created = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "w/m147src", Strings.create("to"), "w/m147dst"),
			ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(created, "existed"), "copy to a new destination creates");

		ACell overwrote = engine.jobs().invokeOperation("v/ops/covia/copy",
			Maps.of(Strings.create("from"), "w/m147src", Strings.create("to"), "w/m147dst"),
			ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(overwrote, "existed"), "copy over an existing destination replaces");
	}

	@Test
	public void testSecretDeleteIsPerUser() {
		// Bare paths address the CALLER's own namespace: Bob deleting s/shared-name
		// touches Bob's store, never Alice's.
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "shared-name", Fields.VALUE, Strings.create("alice-value")),
			ALICE).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "s/shared-name"), BOB).awaitResult(5000);

		assertTrue(engine.getVenueState().users().user(ALICE_DID).secrets().exists("shared-name"),
			"another user's delete must not touch Alice's secret");
	}

	@Test
	public void testSecretCanBeRecreatedAfterDelete() {
		// No tombstone residue: delete then set again yields a normal live record.
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "cycled", Fields.VALUE, Strings.create("v1")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "s/cycled"), ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "cycled", Fields.VALUE, Strings.create("v2")),
			ALICE).awaitResult(5000);

		assertTrue(engine.getVenueState().users().user(ALICE_DID).secrets().exists("cycled"),
			"secret re-created after deletion");
	}

	@Test
	public void testSecretSetRequiresExplicitOverwrite() {
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "protected", Fields.VALUE, Strings.create("original")),
			ALICE).awaitResult(5000);

		Job refused = engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "protected", Fields.VALUE, Strings.create("accidental")),
			ALICE);
		assertThrows(Exception.class, () -> refused.awaitResult(5000));
		assertTrue(refused.getErrorMessage().contains(SecretAdapter.SECRET_EXISTS));
		assertEquals("original", engine.resolveSecret("s/protected", ALICE));

		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "protected", Fields.VALUE, Strings.create("replacement"),
				Fields.OVERWRITE, CVMBool.TRUE),
			ALICE).awaitResult(5000);
		assertEquals("replacement", engine.resolveSecret("s/protected", ALICE));
	}

	@Test
	public void testSecretSetRejectsNonBooleanOverwrite() {
		Job job = engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "typed-overwrite", Fields.VALUE, Strings.create("value"),
				Fields.OVERWRITE, Strings.create("true")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
		assertTrue(job.getErrorMessage().contains(SecretAdapter.INVALID_OVERWRITE));
	}

	@Test
	public void testSecretSetRejectsPathAsName() {
		Job job = engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "nested/key", Fields.VALUE, Strings.create("value")),
			ALICE);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
		assertFalse(engine.getVenueState().users().user(ALICE_DID).secrets().exists("nested/key"));
	}

	// ========== covia:write/read — isolation ==========

	@Test
	public void testWorkspaceIsolationBetweenUsers() {
		// Alice writes to her workspace
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/secret-plans", Fields.VALUE, Strings.create("alice-only")),
			ALICE).awaitResult(5000);

		// Bob cannot read Alice's workspace
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/secret-plans"), BOB);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(readResult, "exists"),
			"Bob should not see Alice's workspace data");

		// Bob can write to his own workspace without affecting Alice
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/secret-plans", Fields.VALUE, Strings.create("bob-only")),
			BOB).awaitResult(5000);

		// Alice still sees her own value
		Job aliceRead = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/secret-plans"), ALICE);
		ACell aliceResult = aliceRead.awaitResult(5000);
		assertEquals(Strings.create("alice-only"), RT.getIn(aliceResult, "value"));

		// Bob sees his own value
		Job bobRead = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/secret-plans"), BOB);
		ACell bobResult = bobRead.awaitResult(5000);
		assertEquals(Strings.create("bob-only"), RT.getIn(bobResult, "value"));
	}

	// ========== Cross-user access — capability grants ==========

	@Test
	public void testCrossUserReadDenied() {
		// Alice writes workspace data
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/public-info", Fields.VALUE, Strings.create("hello from alice")),
			ALICE).awaitResult(5000);

		// Bob tries to read Alice's workspace via DID-prefixed path
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, ALICE_DID + "/w/public-info"),
			BOB);
		// Should fail with a capability error, not silently return null
		assertThrows(Exception.class, () -> readJob.awaitResult(5000));
	}

	@Test
	public void testCrossUserReadSecretsDenied() {
		// Alice stores a secret in her per-user secret store
		engine.jobs().invokeOperation("v/ops/secret/set",
			Maps.of(Fields.NAME, "TEST_SECRET", Fields.VALUE, Strings.create("topsecret")),
			ALICE).awaitResult(5000);

		// Bob must not be able to read Alice's encrypted secret blob via DID-prefixed path
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, ALICE_DID + "/s/TEST_SECRET"),
			BOB);
		assertThrows(Exception.class, () -> readJob.awaitResult(5000));
	}

	@Test
	public void testCrossUserListDenied() {
		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, ALICE_DID + "/w"),
			BOB);
		assertThrows(Exception.class, () -> listJob.awaitResult(5000));
	}

	@Test
	public void testCrossUserSliceDenied() {
		// Create a vector for Alice
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/events", Fields.VALUE, Strings.create("ev1")),
			ALICE).awaitResult(5000);

		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, ALICE_DID + "/w/events"),
			BOB);
		assertThrows(Exception.class, () -> sliceJob.awaitResult(5000));
	}

	@Test
	public void testCrossUserReadNonExistentUser() {
		// Same error as existing user — must not leak user existence
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "did:key:z6MkNobody/w/anything"),
			BOB);
		assertThrows(Exception.class, () -> readJob.awaitResult(5000));
	}

	@Test
	public void testReadOwnNamespaceWithExplicitDid() {
		// Alice reads her own namespace with DID prefix — should work normally
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/mine", Fields.VALUE, Strings.create("my data")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, ALICE_DID + "/w/mine"),
			ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("my data"), RT.getIn(result, "value"));
	}

	// Cross-user grant tests will be added when UCAN proof presentation
	// is implemented in RequestContext (Phase C1).

	// ========== covia:write — deep paths ==========

	@Test
	public void testDeepWriteCreatesIntermediateMaps() {
		// Write at a 3-segment path: w/data/title
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/data/title", Fields.VALUE, Strings.create("My Document")),
			ALICE).awaitResult(5000);

		// Read the nested value directly
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/data"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		ACell dataMap = RT.getIn(readResult, "value");
		assertEquals(Strings.create("My Document"), RT.getIn(dataMap, "title"));
	}

	@Test
	public void testDeepWriteMultiLevel() {
		// Write at a 4-segment path: w/projects/alpha/status
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/projects/alpha/status", Fields.VALUE, Strings.create("active")),
			ALICE).awaitResult(5000);

		// Read the top-level entry
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/projects"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		ACell projects = RT.getIn(readResult, "value");
		assertNotNull(projects);
		assertEquals(Strings.create("active"), RT.getIn(RT.getIn(projects, "alpha"), "status"));
	}

	@Test
	public void testDeepWritePreservesExistingSiblings() {
		// Write two nested fields under the same top-level key
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/config/model", Fields.VALUE, Strings.create("gpt-4")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/config/temperature", Fields.VALUE, CVMLong.create(7)),
			ALICE).awaitResult(5000);

		// Both fields should be present
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/config"), ALICE);
		ACell config = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(Strings.create("gpt-4"), RT.getIn(config, "model"));
		assertEquals(CVMLong.create(7), RT.getIn(config, "temperature"));
	}

	@Test
	public void testDeepWriteOverwritesNestedValue() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/doc/title", Fields.VALUE, Strings.create("Draft")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/doc/title", Fields.VALUE, Strings.create("Final")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/doc"), ALICE);
		ACell doc = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(Strings.create("Final"), RT.getIn(doc, "title"));
	}

	@Test
	public void testDeepWriteInOperationsNamespace() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "o/pipeline/steps/first", Fields.VALUE, Strings.create("extract")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/pipeline"), ALICE);
		ACell pipeline = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(Strings.create("extract"), RT.getIn(RT.getIn(pipeline, "steps"), "first"));
	}

	// ========== covia:delete — deep paths ==========

	@Test
	public void testDeepDeleteRemovesNestedKey() {
		// Set up nested structure
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/doc/title", Fields.VALUE, Strings.create("Title")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/doc/body", Fields.VALUE, Strings.create("Body")),
			ALICE).awaitResult(5000);

		// Delete just the title
		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/doc/title"), ALICE).awaitResult(5000);

		// Body still exists, title is gone
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/doc"), ALICE);
		ACell doc = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(Strings.create("Body"), RT.getIn(doc, "body"));
		assertNull(RT.getIn(doc, "title"));
	}

	@Test
	public void testDeepDeleteNonExistentNestedKey() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/data/x", Fields.VALUE, CVMLong.ONE),
			ALICE).awaitResult(5000);

		// Delete a non-existent sibling — should not error
		Job deleteJob = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/data/y"), ALICE);
		ACell deleteResult = deleteJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(deleteResult, "deleted"), "no-op: sibling did not exist");

		// Original key still intact
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/data"), ALICE);
		ACell data = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(CVMLong.ONE, RT.getIn(data, "x"));
	}

	// ========== covia:append ==========

	@Test
	public void testAppendCreatesVector() {
		// Append to non-existent path creates a single-element vector
		Job appendJob = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/events", Fields.VALUE, Strings.create("event-1")),
			ALICE);
		ACell appendResult = appendJob.awaitResult(5000);
		assertEquals(CVMLong.create(1), RT.getIn(appendResult, "newSize"));

		// Read back — should be a vector
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/events"), ALICE);
		AVector<ACell> events = RT.getIn(readJob.awaitResult(5000), "value");
		assertNotNull(events);
		assertEquals(1, events.count());
		assertEquals(Strings.create("event-1"), events.get(0));
	}

	@Test
	public void testAppendExtendsVector() {
		// Append three elements
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/log", Fields.VALUE, Strings.create("line-1")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/log", Fields.VALUE, Strings.create("line-2")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/log", Fields.VALUE, Strings.create("line-3")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/log"), ALICE);
		AVector<ACell> log = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(3, log.count());
		assertEquals(Strings.create("line-1"), log.get(0));
		assertEquals(Strings.create("line-3"), log.get(2));
	}

	@Test
	public void testAppendAtNestedPath() {
		// Append to w/agent/logs — creates intermediate maps + vector
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/agent/logs", Fields.VALUE, Strings.create("started")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/agent/logs", Fields.VALUE, Strings.create("completed")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/agent"), ALICE);
		ACell agent = RT.getIn(readJob.awaitResult(5000), "value");
		AVector<ACell> logs = RT.getIn(agent, "logs");
		assertNotNull(logs);
		assertEquals(2, logs.count());
		assertEquals(Strings.create("completed"), logs.get(1));
	}

	@Test
	public void testAppendToNonVectorFails() {
		// Write a string value first
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/scalar", Fields.VALUE, Strings.create("not a vector")),
			ALICE).awaitResult(5000);

		// Append to it should fail
		Job appendJob = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/scalar", Fields.VALUE, Strings.create("oops")),
			ALICE);
		assertThrows(Exception.class, () -> appendJob.awaitResult(5000));
	}

	@Test
	public void testAppendInOperationsNamespace() {
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "o/pipeline/steps", Fields.VALUE, Strings.create("step-1")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "o/pipeline/steps", Fields.VALUE, Strings.create("step-2")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "o/pipeline"), ALICE);
		ACell pipeline = RT.getIn(readJob.awaitResult(5000), "value");
		AVector<ACell> steps = RT.getIn(pipeline, "steps");
		assertEquals(2, steps.count());
	}

	@Test
	public void testAppendMapElements() {
		// Append structured elements (maps) to a vector
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/facts", Fields.VALUE,
				Maps.of("topic", "lattice", "summary", "CRDTs are cool")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/facts", Fields.VALUE,
				Maps.of("topic", "agents", "summary", "Agents use tools")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/facts"), ALICE);
		AVector<ACell> facts = RT.getIn(readJob.awaitResult(5000), "value");
		assertEquals(2, facts.count());
		assertEquals(Strings.create("agents"), RT.getIn(facts.get(1), "topic"));
	}

	// ========== Value path helpers — unit tests ==========

	@Test
	public void testDeepDeletePreservesSiblings() {
		ACell root = Maps.of("x", CVMLong.ONE, "y", CVMLong.create(2));
		ACell result = ValuePath.remove(root, CoviaPath.parse("w/entry/x").slice(2));

		// y should remain, x should be gone
		assertNotNull(result);
		assertNull(RT.getIn(result, "x"));
		assertEquals(CVMLong.create(2), RT.getIn(result, "y"));
	}

	@Test
	public void testDeepDeleteMissingBranchIsExactNoOp() {
		ACell root = Maps.of("present", Maps.of("value", CVMLong.ONE));
		ACell result = ValuePath.remove(root, CoviaPath.parse("w/missing/leaf").slice(1));

		assertSame(root, result, "delete must not materialise a missing branch as null");
	}

	@Test
	public void testDeleteMissingWrappedPathDoesNotMaterialiseNamespace() {
		User user = engine.getVenueState().users().user(ALICE_DID);
		assertFalse(((AMap<?, ?>) user.cursor().get()).containsKey(Strings.intern("w")));

		ACell result = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/missing/leaf"), ALICE).awaitResult(5000);

		assertEquals(CVMBool.FALSE, RT.getIn(result, "deleted"));
		assertFalse(((AMap<?, ?>) user.cursor().get()).containsKey(Strings.intern("w")),
			"an idempotent delete must not create a null wrapper branch");
	}

	// ========== covia:read/write — vector index navigation ==========

	@Test
	public void testReadVectorElementByIndex() {
		// Build a vector, then read individual elements by index
		for (int i = 0; i < 3; i++) {
			engine.jobs().invokeOperation("v/ops/covia/append",
				Maps.of(Fields.PATH, "w/events", Fields.VALUE, Strings.create("event-" + i)),
				ALICE).awaitResult(5000);
		}

		// Read element at index 1
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/events/1"), ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("event-1"), RT.getIn(result, "value"));
	}

	@Test
	public void testReadVectorElementOutOfBounds() {
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/items", Fields.VALUE, Strings.create("only-one")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/items/5"), ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"));
	}

	@Test
	public void testReadNestedVectorElement() {
		// Write a map containing a vector, then read into the vector by index
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/data/tags", Fields.VALUE, Strings.create("alpha")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/data/tags", Fields.VALUE, Strings.create("beta")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/data/tags/0"), ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("alpha"), RT.getIn(result, "value"));
	}

	@Test
	public void testReadVectorOfMapsFieldAccess() {
		// Append maps to a vector, then navigate into a specific element's field
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/records", Fields.VALUE,
				Maps.of("name", "Alice", "score", CVMLong.create(100))),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/records", Fields.VALUE,
				Maps.of("name", "Bob", "score", CVMLong.create(200))),
			ALICE).awaitResult(5000);

		// Read records/1/name
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/records/1/name"), ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("Bob"), RT.getIn(result, "value"));
	}

	@Test
	public void testWriteVectorElementByIndex() {
		// Create a vector, then overwrite an element by index
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/list", Fields.VALUE, Strings.create("a")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/list", Fields.VALUE, Strings.create("b")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/list", Fields.VALUE, Strings.create("c")),
			ALICE).awaitResult(5000);

		// Overwrite element 1
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/list/1", Fields.VALUE, Strings.create("B-updated")),
			ALICE).awaitResult(5000);

		// Verify
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/list/1"), ALICE);
		assertEquals(Strings.create("B-updated"), RT.getIn(readJob.awaitResult(5000), "value"));

		// Other elements unchanged
		Job read0 = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/list/0"), ALICE);
		assertEquals(Strings.create("a"), RT.getIn(read0.awaitResult(5000), "value"));
	}

	@Test
	public void testWriteVectorElementOutOfBoundsFails() {
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/tiny", Fields.VALUE, Strings.create("one")),
			ALICE).awaitResult(5000);

		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/tiny/5", Fields.VALUE, Strings.create("oops")),
			ALICE);
		assertThrows(Exception.class, () -> writeJob.awaitResult(5000));
	}

	@Test
	public void testWriteVectorIndexOutOfBoundsMessage() {
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/tiny", Fields.VALUE, Strings.create("one")),
			ALICE).awaitResult(5000);

		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/tiny/5", Fields.VALUE, Strings.create("oops")),
			ALICE);
		String msg = messageChain(assertThrows(Exception.class, () -> writeJob.awaitResult(5000)));
		// A numeric-but-out-of-range index is reported as an index error, naming path + index.
		assertFalse(msg.isBlank());
		assertTrue(msg.contains("w/tiny") && msg.contains("5"),
			"error should name the path and index, got: " + msg);
	}

	@Test
	public void testWriteListWithNonIndexKeyGivesShapeConflict() {
		// A list pre-exists where the caller then writes a named child
		// (GetMine-ai/demo#146 — seed residue: w/health/vaccinations as a list).
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations",
				Fields.VALUE, Vectors.of(Strings.create("a"), Strings.create("b"))),
			ALICE).awaitResult(5000);

		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations/tetanus",
				Fields.VALUE, Maps.of("date", "2008-08-04")),
			ALICE);
		String msg = messageChain(assertThrows(Exception.class, () -> writeJob.awaitResult(5000)));
		// Distinct from an index error — names the conflicting node and the remedy.
		assertFalse(msg.contains("out of bounds"),
			"a shape conflict must not be reported as an index error: " + msg);
		assertTrue(msg.contains("w/health/vaccinations"),
			"error should name the list node, got: " + msg);
	}

	@Test
	public void testAppendIntoListWithNonIndexKeyGivesShapeConflict() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations",
				Fields.VALUE, Vectors.of(Strings.create("a"))),
			ALICE).awaitResult(5000);

		Job appendJob = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/health/vaccinations/tetanus",
				Fields.VALUE, Strings.create("x")),
			ALICE);
		String msg = messageChain(assertThrows(Exception.class, () -> appendJob.awaitResult(5000)));
		assertTrue(msg.contains("w/health/vaccinations"),
			"append into a list with a non-index key should name the list node, got: " + msg);
	}

	@Test
	public void testShapeConflictWorkaroundReplacingWholeNode() {
		// The remedy the error suggests must actually work: replace the whole list
		// node with a map, then named-child writes land.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations",
				Fields.VALUE, Vectors.of(Strings.create("a"), Strings.create("b"))),
			ALICE).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations", Fields.VALUE, Maps.empty()),
			ALICE).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/health/vaccinations/tetanus",
				Fields.VALUE, Maps.of("date", "2008-08-04")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/health/vaccinations/tetanus"), ALICE);
		ACell readResult = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(readResult, "exists"));
		assertEquals(Strings.create("2008-08-04"),
			RT.getIn(RT.getIn(readResult, "value"), "date"));
	}

	@Test
	public void testWriteScalarParentGivesShapeConflict() {
		// A write that navigates INTO a scalar is a shape conflict — it must
		// throw (naming the scalar node), not silently clobber the value.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/scal", Fields.VALUE, Strings.create("just a value")),
			ALICE).awaitResult(5000);

		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/scal/child", Fields.VALUE, Strings.create("x")), ALICE);
		String msg = messageChain(assertThrows(Exception.class, () -> writeJob.awaitResult(5000)));
		assertTrue(msg.contains("w/scal"),
			"error must name the scalar node, got: " + msg);

		// Regression: the scalar must NOT have been silently clobbered.
		ACell read = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/scal"), ALICE).awaitResult(5000);
		assertEquals(Strings.create("just a value"), RT.getIn(read, "value"),
			"the scalar value must survive a rejected child write");
	}

	@Test
	public void testAppendIntoScalarParentGivesShapeConflict() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/scal2", Fields.VALUE, CVMLong.create(42)),
			ALICE).awaitResult(5000);

		Job appendJob = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/scal2/items", Fields.VALUE, Strings.create("x")), ALICE);
		String msg = messageChain(assertThrows(Exception.class, () -> appendJob.awaitResult(5000)));
		assertTrue(msg.contains("w/scal2"),
			"append into a scalar parent must name the scalar node, got: " + msg);
	}

	/** Flattens an exception's cause chain so assertions match wherever the message surfaced. */
	private static String messageChain(Throwable t) {
		StringBuilder sb = new StringBuilder();
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c.getMessage() != null) sb.append(c.getMessage()).append('\n');
		}
		return sb.toString();
	}

	@Test
	public void testListVectorByIndexPath() {
		// List a map nested inside a vector element
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/entries", Fields.VALUE,
				Maps.of("x", CVMLong.ONE, "y", CVMLong.create(2))),
			ALICE).awaitResult(5000);

		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Fields.PATH, "w/entries/0"), ALICE);
		ACell result = listJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("Map"), RT.getIn(result, "type"));
		assertEquals(CVMLong.create(2), RT.getIn(result, "count"));
	}

	@Test
	public void testSliceNestedVector() {
		// Slice a vector that's nested inside a map
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/nested/vec", Fields.VALUE, Strings.create("x")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/nested/vec", Fields.VALUE, Strings.create("y")),
			ALICE).awaitResult(5000);

		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/nested/vec"), ALICE);
		ACell result = sliceJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("Vector"), RT.getIn(result, "type"));
		assertEquals(CVMLong.create(2), RT.getIn(result, "count"));
	}

	// ========== covia:read — maxSize ==========

	@Test
	public void testReadMaxSizeTruncatesLargeValue() {
		// Write a value, then read with a very small maxSize
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/big", Fields.VALUE,
				Maps.of("a", Strings.create("some data"), "b", Strings.create("more data"))),
			ALICE).awaitResult(5000);

		// Read with maxSize=0 should always truncate
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/big", Strings.intern("maxSize"), CVMLong.ZERO),
			ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(CVMBool.TRUE, RT.getIn(result, "truncated"));
		assertNull(RT.getIn(result, "value"), "Truncated response should not include value");
		assertNotNull(RT.getIn(result, "valueBytes"), "Truncated response should include valueBytes");
		assertEquals(Strings.create("Map"), RT.getIn(result, "type"),
			"Truncated response includes type so the caller can list/slice instead of guessing");
	}

	@Test
	public void testReadDefaultMaxSizeAllowsSmallValues() {
		// A small value should be returned without truncation
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/small", Fields.VALUE, Strings.create("tiny")),
			ALICE).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/small"), ALICE);
		ACell result = readJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertNull(RT.getIn(result, "truncated"), "Small value should not be truncated");
		assertEquals(Strings.create("tiny"), RT.getIn(result, "value"));
	}

	// ========== covia:aggregate ==========

	@Test
	public void testAggregateCountAndDepth() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/agg", Fields.VALUE, Maps.of(
				"a", Maps.of("x", CVMLong.ONE, "y", CVMLong.create(2)),
				"b", Maps.of("z", CVMLong.create(3)))),
			ALICE).awaitResult(5000);

		ACell d1 = engine.jobs().invokeOperation("v/ops/covia/aggregate",
			Maps.of(Fields.PATH, "w/agg"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(d1, "exists"));
		assertEquals(CVMLong.create(2), RT.getIn(d1, "count"), "depth 1 = 2 buckets");

		ACell d2 = engine.jobs().invokeOperation("v/ops/covia/aggregate",
			Maps.of(Fields.PATH, "w/agg", Strings.intern("depth"), CVMLong.create(2)),
			ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(3), RT.getIn(d2, "count"), "depth 2 = 3 leaves");
	}

	@Test
	public void testAggregateGroupByField() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/aggG", Fields.VALUE, Maps.of(
				"o1", Maps.of("source", Strings.create("nhs")),
				"o2", Maps.of("source", Strings.create("nhs")),
				"o3", Maps.of("source", Strings.create("gp")))),
			ALICE).awaitResult(5000);

		ACell r = engine.jobs().invokeOperation("v/ops/covia/aggregate",
			Maps.of(Fields.PATH, "w/aggG", Strings.intern("groupBy"), Strings.create("source")),
			ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(3), RT.getIn(r, "count"));
		ACell groups = RT.getIn(r, "groups");
		assertEquals(CVMLong.create(2), RT.getIn(RT.getIn(groups, "nhs"), "count"), "Σ group == count");
		assertEquals(CVMLong.create(1), RT.getIn(RT.getIn(groups, "gp"), "count"));
	}

	@Test
	public void testAggregateScalarIsExistsFalse() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/aggS", Fields.VALUE, Strings.create("scalar")),
			ALICE).awaitResult(5000);
		ACell r = engine.jobs().invokeOperation("v/ops/covia/aggregate",
			Maps.of(Fields.PATH, "w/aggS"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(r, "exists"), "a scalar is not a countable collection");
	}

	// ========== covia:slice — vectors ==========

	@Test
	public void testSliceVector() {
		// Build a vector with 5 elements
		for (int i = 0; i < 5; i++) {
			engine.jobs().invokeOperation("v/ops/covia/append",
				Maps.of(Fields.PATH, "w/items", Fields.VALUE, Strings.create("item-" + i)),
				ALICE).awaitResult(5000);
		}

		// Slice the middle
		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/items", Fields.OFFSET, CVMLong.create(1), Fields.LIMIT, CVMLong.create(2)),
			ALICE);
		ACell result = sliceJob.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("Vector"), RT.getIn(result, "type"));
		assertEquals(CVMLong.create(5), RT.getIn(result, "count"));
		assertEquals(CVMLong.create(1), RT.getIn(result, "offset"));
		AVector<ACell> values = RT.getIn(result, "values");
		assertEquals(2, values.count());
		assertEquals(Strings.create("item-1"), values.get(0));
		assertEquals(Strings.create("item-2"), values.get(1));
	}

	@Test
	public void testSliceVectorDefaults() {
		// Slice with no offset/limit — defaults to offset=0, limit=100
		for (int i = 0; i < 3; i++) {
			engine.jobs().invokeOperation("v/ops/covia/append",
				Maps.of(Fields.PATH, "w/short", Fields.VALUE, CVMLong.create(i)),
				ALICE).awaitResult(5000);
		}

		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/short"), ALICE);
		ACell result = sliceJob.awaitResult(5000);

		AVector<ACell> values = RT.getIn(result, "values");
		assertEquals(3, values.count());
		assertEquals(CVMLong.create(0), RT.getIn(result, "offset"));
	}

	// ========== covia:slice — maps ==========

	@Test
	public void testSliceMap() {
		// Write a map with several keys
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/config",
				Fields.VALUE, Maps.of("a", CVMLong.ONE, "b", CVMLong.create(2), "c", CVMLong.create(3))),
			ALICE).awaitResult(5000);

		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/config", Fields.LIMIT, CVMLong.create(2)),
			ALICE);
		ACell result = sliceJob.awaitResult(5000);

		assertEquals(CVMBool.TRUE, RT.getIn(result, "exists"));
		assertEquals(Strings.create("Map"), RT.getIn(result, "type"));
		assertEquals(CVMLong.create(3), RT.getIn(result, "count"));
		AVector<ACell> values = RT.getIn(result, "values");
		assertEquals(2, values.count());
		// Each entry should have "key" and "value"
		assertNotNull(RT.getIn(values.get(0), "key"));
		assertNotNull(RT.getIn(values.get(0), "value"));
	}

	// ========== covia:slice — errors ==========

	@Test
	public void testSliceNonExistentPath() {
		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/nonexistent"), ALICE);
		ACell result = sliceJob.awaitResult(5000);
		assertEquals(CVMBool.FALSE, RT.getIn(result, "exists"));
	}

	@Test
	public void testSliceScalarFails() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/num", Fields.VALUE, CVMLong.create(42)),
			ALICE).awaitResult(5000);

		Job sliceJob = engine.jobs().invokeOperation("v/ops/covia/slice",
			Maps.of(Fields.PATH, "w/num"), ALICE);
		assertThrows(Exception.class, () -> sliceJob.awaitResult(5000));
	}

	// ========== Agent workspace (n/ prefix) ==========

	@Test
	public void testAgentWorkspaceWrite() {
		// Create agent-scoped context
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write to n/ — should succeed
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/notes/vendor-a"),
				Strings.create("value"), Strings.create("23% share, growth slowing")),
			agentCtx);
		ACell result = writeJob.awaitResult(5000);
		assertNotNull(result);
		assertTrue(result instanceof AMap);  // n/ write returns the contract map
	}

	@Test
	public void testAgentWorkspaceRead() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write then read via n/ shorthand
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/methodology"),
				Strings.create("value"), Strings.create("Compare revenue and margins")),
			agentCtx).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("n/methodology")),
			agentCtx);
		ACell result = readJob.awaitResult(5000);
		assertTrue(CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("exists"))));
		assertEquals("Compare revenue and margins",
			RT.ensureString(RT.getIn(result, Strings.intern("value"))).toString());
	}

	@Test
	public void testAgentWorkspaceReadViaFullPath() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write via n/ shorthand
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/data"),
				Strings.create("value"), Strings.create("agent private")),
			agentCtx).awaitResult(5000);

		// Read via full g/ path (no agent scope needed)
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("g/test-agent/n/data")),
			ALICE);
		ACell result = readJob.awaitResult(5000);
		assertTrue(CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("exists"))));
		assertEquals("agent private",
			RT.ensureString(RT.getIn(result, Strings.intern("value"))).toString());
	}

	@Test
	public void testAgentWorkspaceIsNotChangedViaFullPath() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "n/kept", Fields.VALUE, Strings.create("agent private")),
			agentCtx).awaitResult(5000);

		Job write = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "g/test-agent/n/kept", Fields.VALUE, Strings.create("changed")), ALICE);
		assertThrows(Exception.class, () -> write.awaitResult(5000));
		Job delete = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "g/test-agent/n/kept"), ALICE);
		assertThrows(Exception.class, () -> delete.awaitResult(5000));

		ACell kept = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "n/kept"), agentCtx).awaitResult(5000);
		assertEquals(Strings.create("agent private"), RT.getIn(kept, Fields.VALUE));
	}

	@Test
	public void testAgentWorkspaceWriteRefreshesAgentTimestamp() {
		User user = engine.getVenueState().users().user(ALICE.getUserDID());
		AString agentId = Strings.create("test-agent");
		Agent agent = user.agent(agentId);
		user.cursor().path(Strings.intern("g"), agentId).updateAndGet(current ->
			((AMap<AString, ACell>) current).assoc(Strings.intern("ts"), CVMLong.ZERO));
		assertEquals(0, agent.getTs());

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "n/stamp-probe", Fields.VALUE, Strings.create("written")),
			ALICE.withAgentId(agentId)).awaitResult(5000);

		assertEquals(Strings.create("written"),
			RT.getIn(agent.getRecord(), "n", "stamp-probe"),
			"the stamped component must not add an envelope to the agent record");
		assertTrue(agent.getTs() > 0,
			"a deep n/ write should refresh the enclosing agent record's ts");
	}

	@Test
	public void testAgentWorkspaceDelete() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write then delete
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/temp"),
				Strings.create("value"), Strings.create("ephemeral")),
			agentCtx).awaitResult(5000);

		Job deleteJob = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Strings.create("path"), Strings.create("n/temp")),
			agentCtx);
		ACell result = deleteJob.awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(result, "deleted"), "the agent-scope value was removed");

		// Verify deleted
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("n/temp")),
			agentCtx);
		ACell readResult = readJob.awaitResult(5000);
		assertFalse(CVMBool.TRUE.equals(RT.getIn(readResult, Strings.intern("exists"))));
	}

	@Test
	public void testAgentWorkspaceStructuredData() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write structured map
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/analysis"),
				Strings.create("value"), Maps.of(
					Strings.create("vendor"), Strings.create("Acme"),
					Strings.create("share"), 23)),
			agentCtx).awaitResult(5000);

		// Read back
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("n/analysis")),
			agentCtx);
		ACell result = readJob.awaitResult(5000);
		assertTrue(CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("exists"))));
		ACell value = RT.getIn(result, Strings.intern("value"));
		assertEquals("Acme", RT.ensureString(RT.getIn(value, Strings.create("vendor"))).toString());
	}

	@Test
	public void testAgentWorkspaceRejectsWithoutScope() {
		// No agentId on context — n/ should fail
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/notes/x"),
				Strings.create("value"), Strings.create("should fail")),
			ALICE);
		assertThrows(Exception.class, () -> writeJob.awaitResult(5000),
			"n/ write without agent scope should fail");
	}

	@Test
	public void testAgentWorkspaceList() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		// Write multiple keys
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/a"),
				Strings.create("value"), Strings.create("alpha")),
			agentCtx).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/b"),
				Strings.create("value"), Strings.create("beta")),
			agentCtx).awaitResult(5000);

		// List n/
		Job listJob = engine.jobs().invokeOperation("v/ops/covia/list",
			Maps.of(Strings.create("path"), Strings.create("n")),
			agentCtx);
		ACell result = listJob.awaitResult(5000);
		assertTrue(CVMBool.TRUE.equals(RT.getIn(result, Strings.intern("exists"))));
		long count = ((CVMLong) RT.getIn(result, Strings.intern("count"))).longValue();
		assertTrue(count >= 2, "Should have at least 2 entries");
	}

	@Test
	public void testAgentNamespaceThrowsWithoutScope() {
		// n/ outside agent scope should throw
		assertThrows(RuntimeException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Strings.create("path"), Strings.create("n/notes"),
					Strings.create("value"), Strings.create("test")),
				ALICE).awaitResult(5000));
	}

	// ========== t/ temp namespace ==========

	@Test
	public void testTempWriteAndRead() {
		RequestContext jobCtx = ALICE.withJobId(newJob());

		// Write to t/
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("t/draft"),
				Strings.create("value"), Maps.of(
					Strings.create("interim"), Strings.create("working value"))),
			jobCtx).awaitResult(5000);

		// Read it back
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("t/draft")),
			jobCtx);
		ACell result = readJob.awaitResult(5000);
		assertTrue(RT.bool(RT.getIn(result, "exists")), "Should exist");
		assertEquals("working value",
			RT.ensureString(RT.getIn(result, "value", "interim")).toString());
	}

	@Test
	public void testTempDelete() {
		RequestContext jobCtx = ALICE.withJobId(newJob());

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("t/ephemeral"),
				Strings.create("value"), Strings.create("temp data")),
			jobCtx).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Strings.create("path"), Strings.create("t/ephemeral")),
			jobCtx).awaitResult(5000);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("t/ephemeral")),
			jobCtx);
		ACell result = readJob.awaitResult(5000);
		assertFalse(RT.bool(RT.getIn(result, "exists")), "Should not exist after delete");
	}

	@Test
	public void testTempInspect() {
		RequestContext jobCtx = ALICE.withJobId(newJob());

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("t/analysis"),
				Strings.create("value"), Maps.of(
					Strings.create("step1"), Strings.create("gathered"),
					Strings.create("step2"), Strings.create("processed"))),
			jobCtx).awaitResult(5000);

		Job inspectJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("t/analysis"),
				Strings.create("budget"), CVMLong.create(1000)),
			jobCtx);
		ACell result = inspectJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("gathered"), "Should contain temp data");
	}

	@Test
	public void testTempIsolatedPerJob() {
		// Two different jobs get different t/ spaces
		RequestContext ctx1 = ALICE.withJobId(newJob());
		RequestContext ctx2 = ALICE.withJobId(newJob());

		// Write to job1's t/
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("t/data"),
				Strings.create("value"), Strings.create("job1-only")),
			ctx1).awaitResult(5000);

		// job2 should not see it
		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Strings.create("path"), Strings.create("t/data")),
			ctx2);
		ACell result = readJob.awaitResult(5000);
		assertFalse(RT.bool(RT.getIn(result, "exists")),
			"t/ should be isolated per job");
	}

	@Test
	public void testTempIsTheOperationsOwnJobAndEndsWithIt() {
		// A job with no scope handed down has its own: a bare write to t/ is to
		// that job's scratch, which goes when the job finishes.
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("t/auto"),
				Strings.create("value"), Strings.create("auto-scoped")),
			ALICE);
		assertEquals(CVMBool.FALSE, RT.getIn(writeJob.awaitResult(5000), "existed"), "the write was made");

		RequestContext sameJobCtx = ALICE.withJobId(writeJob.getID());
		assertEquals(CVMBool.FALSE, RT.getIn(read(sameJobCtx, "t/auto"), "exists"),
			"a finished job has no scratch");
		assertNull(RT.getIn(engine.jobs().getJobData(writeJob.getID(), ALICE), Fields.TEMP),
			"and its record never held any");
	}

	@Test
	public void testTempIsKeptWithTheJobsEntryNotItsRecord() {
		Blob jobId = newJob();
		User user = engine.getVenueState().users().user(ALICE.getUserDID());
		AMap<AString, ACell> before = user.jobs().getRecord(jobId);

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/probe", Fields.VALUE, Strings.create("written")),
			ALICE.withJobId(jobId)).awaitResult(5000);

		assertEquals(before, user.jobs().getRecord(jobId),
			"a scratch write changes nothing in the record, its updated stamp included");
		assertNull(engine.jobs().getJobData(jobId, ALICE).get(Fields.TEMP), "so a read of the job shows none");
		assertEquals(Strings.create("written"),
			RT.getIn(engine.getVenueState().jobIndex().entry(jobId), JobIndex.SCRATCH, "probe"));
	}

	@Test
	public void testTempEndsWithItsJobAndAWriteAfterwardsMakesNoEntry() {
		Blob jobId = newJob();
		RequestContext jobCtx = ALICE.withJobId(jobId);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/draft", Fields.VALUE, Strings.create("working")), jobCtx).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(read(jobCtx, "t/draft"), "exists"));

		engine.jobs().cancelJob(jobId);
		assertEquals(CVMBool.FALSE, RT.getIn(read(jobCtx, "t/draft"), "exists"), "the scratch went with the job");

		Job late = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/draft", Fields.VALUE, Strings.create("too late")), jobCtx);
		var refusal = assertThrows(covia.exception.JobFailedException.class, () -> late.awaitResult(5000));
		assertTrue(refusal.getMessage().contains(String.format(JobIndex.NO_SCRATCH, jobId.toHexString())),
			refusal.getMessage());
		assertNull(engine.getVenueState().jobIndex().entry(jobId), "a refused write makes no entry");
	}

	// ========== t/ behaves like w/ — same shape semantics, job lifecycle (#176) ==========

	@Test
	public void testTempDeepWriteBuildsHierarchy() {
		RequestContext jobCtx = ALICE.withJobId(newJob());

		// A deep write auto-vivifies intermediate maps and reports pathCreated,
		// exactly like w/.
		ACell writeResult = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/analysis/vendor/score", Fields.VALUE, CVMLong.create(7)),
			jobCtx).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(writeResult, "pathCreated"),
			"building t/ hierarchy must report pathCreated, like w/");

		assertEquals(CVMLong.create(7), RT.getIn(read(jobCtx, "t/analysis/vendor/score"), "value"));
		// A sibling under the built parent survives.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/analysis/vendor/rank", Fields.VALUE, CVMLong.create(1)),
			jobCtx).awaitResult(5000);
		assertEquals(CVMLong.create(7), RT.getIn(read(jobCtx, "t/analysis/vendor/score"), "value"));
	}

	@Test
	public void testScalarClobberProtectionIsUniformAcrossNamespaces() {
		// The shape-clobber property (#146, #176): writing or appending a key
		// BENEATH an existing scalar is a shape conflict — it throws (naming the
		// node) and leaves the scalar intact, never a silent rebuild. Asserted
		// identically across every user-writable namespace so t/ (job scope),
		// n/ (agent scope) and w/ can never drift apart. Before #176 the t/
		// job-scope branch silently clobbered here.
		assertScalarClobberProtected(ALICE, "w/svc");
		assertScalarClobberProtected(ALICE.withAgentId(Strings.create("test-agent")), "n/svc");
		assertScalarClobberProtected(ALICE.withJobId(newJob()), "t/svc");
	}

	private void assertScalarClobberProtected(RequestContext ctx, String base) {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, base, Fields.VALUE, Strings.create("scalar-val")),
			ctx).awaitResult(5000);

		Job w = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, base + "/sub", Fields.VALUE, CVMLong.ONE), ctx);
		covia.exception.JobFailedException we = assertThrows(
			covia.exception.JobFailedException.class, () -> w.awaitResult(5000));
		assertFalse(we.getMessage().isBlank(),
			base + ": write-through-scalar must throw a shape conflict with a message");

		Job a = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, base + "/sub", Fields.VALUE, CVMLong.ONE), ctx);
		covia.exception.JobFailedException ae = assertThrows(
			covia.exception.JobFailedException.class, () -> a.awaitResult(5000));
		assertFalse(ae.getMessage().isBlank(),
			base + ": append-through-scalar must throw a shape conflict with a message");

		assertEquals(Strings.create("scalar-val"), RT.getIn(read(ctx, base), "value"),
			base + ": a rejected shape-conflicting write must not mutate the value");
	}

	@Test
	public void testDeleteThroughScalarIsLenientNoOp() {
		// Deletion is deliberately lenient where writing is strict: deleting a
		// key BENEATH a scalar is a harmless no-op (nothing to remove), not a
		// shape conflict — a delete cannot lose data the way a clobbering write
		// can. Guards the asymmetry so a future "make it consistent with write"
		// change doesn't wrongly make delete throw. Uniform across w/ and t/.
		RequestContext[] ctxs = { ALICE, ALICE.withJobId(newJob()) };
		String[] bases = { "w/dl", "t/dl" };
		for (int i = 0; i < ctxs.length; i++) {
			RequestContext ctx = ctxs[i];
			String base = bases[i];
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, base, Fields.VALUE, Strings.create("keep-me")),
				ctx).awaitResult(5000);

			ACell del = engine.jobs().invokeOperation("v/ops/covia/delete",
				Maps.of(Fields.PATH, base + "/sub"), ctx).awaitResult(5000);
			assertEquals(CVMBool.FALSE, RT.getIn(del, "deleted"), base + ": delete-through-scalar is a no-op");
			assertEquals(Strings.create("keep-me"), RT.getIn(read(ctx, base), "value"),
				base + ": delete-through-scalar must not disturb the scalar");
		}
	}

	@Test
	public void testTempReplaceScalarThenWriteBeneath() {
		// The documented remedy works in t/: replace the whole node with a map
		// (addressing the node itself, not navigating through it), then keyed
		// writes beneath it succeed.
		RequestContext jobCtx = ALICE.withJobId(newJob());
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/slot", Fields.VALUE, Strings.create("was scalar")),
			jobCtx).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/slot", Fields.VALUE, Maps.empty()),
			jobCtx).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/slot/sub", Fields.VALUE, CVMLong.create(9)),
			jobCtx).awaitResult(5000);
		assertEquals(CVMLong.create(9), RT.getIn(read(jobCtx, "t/slot/sub"), "value"),
			"after replacing the scalar with a map, keyed writes beneath it succeed");
	}

	@Test
	public void testTempAppend() {
		RequestContext jobCtx = ALICE.withJobId(newJob());

		// Append into t/ builds the vector and reports newSize — the job-scope
		// branch that was previously missing entirely (#176).
		ACell r1 = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "t/log", Fields.VALUE, Strings.create("a")),
			jobCtx).awaitResult(5000);
		assertEquals(CVMLong.create(1), RT.getIn(r1, "newSize"));
		ACell r2 = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "t/log", Fields.VALUE, Strings.create("b")),
			jobCtx).awaitResult(5000);
		assertEquals(CVMLong.create(2), RT.getIn(r2, "newSize"));

		// Element read goes through covia's index-aware readPath (core RT.getIn
		// does not string-index a vector).
		assertEquals(Strings.create("a"), RT.getIn(read(jobCtx, "t/log/0"), "value"));
		assertEquals(Strings.create("b"), RT.getIn(read(jobCtx, "t/log/1"), "value"));
	}

	@Test
	public void testTempNestedDeleteLeavesSiblings() {
		RequestContext jobCtx = ALICE.withJobId(newJob());
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/state/keep", Fields.VALUE, CVMLong.create(1)),
			jobCtx).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "t/state/drop", Fields.VALUE, CVMLong.create(2)),
			jobCtx).awaitResult(5000);

		engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "t/state/drop"), jobCtx).awaitResult(5000);

		assertEquals(CVMBool.FALSE, RT.getIn(read(jobCtx, "t/state/drop"), "exists"));
		assertEquals(CVMLong.create(1), RT.getIn(read(jobCtx, "t/state/keep"), "value"));
	}

	/**
	 * A job to scope t/ against, held open because its scratch lasts only while
	 * it is unfinished; cancelled after the test.
	 */
	private Blob newJob() {
		Job job = engine.jobs().invokeOperation("v/test/ops/never", Maps.empty(), ALICE);
		held.add(job);
		return job.getID();
	}

	private final List<Job> held = new ArrayList<>();

	@AfterEach
	public void endHeldJobs() {
		for (Job job : held) job.cancel();
	}

	private ACell read(RequestContext ctx, String path) {
		return engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, path), ctx).awaitResult(5000);
	}

	// ========== covia:inspect ==========

	@Test
	public void testInspectSinglePath() {
		// Write data to explore
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/vendors/acme"),
				Strings.create("value"), Maps.of(
					Strings.create("name"), Strings.create("Acme Corp"),
					Strings.create("share"), 23,
					Strings.create("growth"), Strings.create("8%"))),
			ALICE).awaitResult(5000);

		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("w/vendors/acme"),
				Strings.create("budget"), CVMLong.create(2000)),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		AString rendered = RT.ensureString(RT.getIn(result, Strings.intern("result")));
		assertNotNull(rendered, "Should return rendered result");
		String s = rendered.toString();
		assertTrue(s.contains("Acme Corp"), "Should contain value");
		assertTrue(s.contains("23"), "Should contain numeric value");
	}

	@Test
	public void testInspectMultiplePaths() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/a"),
				Strings.create("value"), Strings.create("alpha")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/b"),
				Strings.create("value"), Strings.create("beta")),
			ALICE).awaitResult(5000);

		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("paths"), Vectors.of(
				(ACell) Strings.create("w/a"), (ACell) Strings.create("w/b")),
				Strings.create("budget"), CVMLong.create(1000)),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		ACell resultMap = RT.getIn(result, Strings.intern("result"));
		assertTrue(resultMap instanceof AMap, "Multiple paths should return a map");
		AString aVal = RT.ensureString(RT.getIn(resultMap, Strings.create("w/a")));
		AString bVal = RT.ensureString(RT.getIn(resultMap, Strings.create("w/b")));
		assertNotNull(aVal);
		assertNotNull(bVal);
		assertTrue(aVal.toString().contains("alpha"));
		assertTrue(bVal.toString().contains("beta"));
	}

	@Test
	public void testInspectMultipleCaseSensitiveAgentPaths() {
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "Brightside",
				Fields.CONFIG, Maps.of("model", "upper-model"),
				Agent.KEY_STATE, Maps.of("marker", "upper-agent")),
			ALICE).awaitResult(5000);
		engine.jobs().invokeOperation("v/ops/agent/create",
			Maps.of(Fields.AGENT_ID, "brightside",
				Fields.CONFIG, Maps.of("model", "lower-model"),
				Agent.KEY_STATE, Maps.of("marker", "lower-agent")),
			ALICE).awaitResult(5000);

		ACell result = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of("paths", Vectors.of(
				(ACell) Strings.create("g/Brightside"),
				(ACell) Strings.create("g/brightside")),
				"budget", 20_000L), ALICE).awaitResult(5000);
		ACell rendered = RT.getIn(result, "result");
		AString upper = RT.ensureString(RT.getIn(rendered, "g/Brightside"));
		AString lower = RT.ensureString(RT.getIn(rendered, "g/brightside"));
		assertNotNull(upper);
		assertNotNull(lower);
		assertFalse(upper.toString().contains("not found"), upper.toString());
		assertFalse(lower.toString().contains("not found"), lower.toString());
		assertTrue(upper.toString().contains("upper-agent"), upper.toString());
		assertTrue(lower.toString().contains("lower-agent"), lower.toString());
	}

	@Test
	public void testInspectBudgetTruncation() {
		// Write a large map
		AMap<AString, ACell> largeMap = Maps.empty();
		for (int i = 0; i < 50; i++) {
			largeMap = largeMap.assoc(Strings.create("key" + i),
				Strings.create("value" + i + " ".repeat(30)));
		}
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/large"),
				Strings.create("value"), largeMap),
			ALICE).awaitResult(5000);

		// Small budget — should truncate
		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("w/large"),
				Strings.create("budget"), CVMLong.create(200)),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("/*"), "Should contain truncation annotation");
		assertTrue(rendered.contains("more"), "Should indicate more entries");
	}

	@Test
	public void testInspectDefaultBudget() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/small"),
				Strings.create("value"), Strings.create("hello")),
			ALICE).awaitResult(5000);

		// No budget param — should use default (500)
		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("w/small")),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("hello"));
	}

	@Test
	public void testInspectMissingPath() {
		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("w/nonexistent")),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("null"), "Missing path should render as null");
		assertTrue(rendered.contains("w/nonexistent"), "Should name the missing path");
	}

	@Test
	public void testInspectAgentWorkspace() {
		RequestContext agentCtx = ALICE.withAgentId(Strings.create("test-agent"));

		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("n/research"),
				Strings.create("value"), Maps.of(
					Strings.create("finding"), Strings.create("23% market share"))),
			agentCtx).awaitResult(5000);

		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("n/research"),
				Strings.create("budget"), CVMLong.create(1000)),
			agentCtx);
		ACell result = exploreJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("23% market share"));
	}

	@Test
	public void testInspectNestedStructure() {
		// Write nested data
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Strings.create("path"), Strings.create("w/deep"),
				Strings.create("value"), Maps.of(
					Strings.create("level1"), Maps.of(
						Strings.create("level2"), Maps.of(
							Strings.create("value"), Strings.create("deep data"))))),
			ALICE).awaitResult(5000);

		Job exploreJob = engine.jobs().invokeOperation("v/ops/covia/inspect",
			Maps.of(Strings.create("path"), Strings.create("w/deep"),
				Strings.create("budget"), CVMLong.create(5000)),
			ALICE);
		ACell result = exploreJob.awaitResult(5000);
		String rendered = RT.ensureString(RT.getIn(result, Strings.intern("result"))).toString();
		assertTrue(rendered.contains("deep data"), "Should render nested values");
	}

	// ========== c/ and t/ scoped storage ==========

	@Test
	public void testSessionRejectsWithoutSessionId() {
		// agentId set but no sessionId — c/ should fail
		RequestContext halfCtx = ALICE.withAgentId(Strings.create("test-agent"));
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "c/x", Fields.VALUE, Strings.create("nope")),
			halfCtx);
		assertThrows(Exception.class, () -> writeJob.awaitResult(5000),
			"c/ write without sessionId should fail");
	}

	@Test
	public void testSessionRejectsWithoutAgentId() {
		// sessionId set but no agentId — c/ should fail
		RequestContext halfCtx = ALICE.withSessionId(Blob.fromHex("aa11bb22"));
		Job writeJob = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "c/x", Fields.VALUE, Strings.create("nope")),
			halfCtx);
		assertThrows(Exception.class, () -> writeJob.awaitResult(5000),
			"c/ write without agentId should fail");
	}

	@Test
	public void testSessionScratchNeverMintsPhantomSession() {
		// c/ addresses state inside a session the framework created. A write
		// must refuse rather than auto-vivify a session with no meta or frames.
		RequestContext ctx = ALICE.withAgentId(Strings.create("no-such-agent"))
			.withSessionId(Blob.fromHex("dead0000beef0000"));
		Job job = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "c/x", Fields.VALUE, Strings.create("nope")), ctx);
		assertThrows(Exception.class, () -> job.awaitResult(5000));
		assertEquals(String.format(Workspace.NO_RECORD, "c"), job.getErrorMessage(), "refused as the session's area, not a fault");

		User user = engine.getVenueState().users().user(ALICE.getUserDID());
		assertNull(user.agent("no-such-agent"), "no phantom agent or session may be created");
	}

	@Test
	public void testSessionScratchRequiresSessionRecordNotExistingScratchSlot() {
		User user = engine.getVenueState().users().user(ALICE.getUserDID());
		Agent agent = user.agent("test-agent");
		Blob sessionId = Blob.fromHex("aa11bb22cc33dd45");
		agent.sessions().create(sessionId, ALICE_DID, Maps.empty());

		// Simulate a valid older/session record whose optional scratch slot has
		// not been materialised. The guard applies to the session, not c itself.
		AMap<AString, ACell> session = agent.session(sessionId).getRecord();
		agent.cursor().set(agent.getRecord().assoc(Agent.KEY_SESSIONS,
			agent.getSessions().assoc(sessionId, session.dissoc(Strings.intern("c")))));

		RequestContext ctx = ALICE.withAgentId(Strings.create("test-agent"))
			.withSessionId(sessionId);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "c/x", Fields.VALUE, Strings.create("written")), ctx)
			.awaitResult(5000);

		assertEquals(Strings.create("written"),
			RT.getIn(agent.session(sessionId).getRecord(), "c", "x"));
	}

	@Test
	public void testSessionScratchWriteRefreshesAgentTimestamp() {
		User user = engine.getVenueState().users().user(ALICE.getUserDID());
		AString agentId = Strings.create("test-agent");
		Agent agent = user.agent(agentId);
		Blob sessionId = Blob.fromHex("aa11bb22cc33dd46");
		agent.sessions().create(sessionId, ALICE_DID, Maps.empty());
		user.cursor().path(Strings.intern("g"), agentId).updateAndGet(current ->
			((AMap<AString, ACell>) current).assoc(Strings.intern("ts"), CVMLong.ZERO));
		assertEquals(0, agent.getTs());

		RequestContext ctx = ALICE.withAgentId(agentId).withSessionId(sessionId);
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "c/stamp-probe", Fields.VALUE, Strings.create("written")), ctx)
			.awaitResult(5000);

		assertEquals(Strings.create("written"),
			RT.getIn(agent.session(sessionId).getRecord(), "c", "stamp-probe"),
			"session scratch must remain in the existing session record shape");
		assertTrue(agent.getTs() > 0,
			"a deep c/ write should refresh the enclosing agent record's ts");
	}

	@Test
	public void testWorkspaceStoredAsUpdatedDataContainer() {
		// w/o/h are a lattice view boundary over {updated, data}: callers address
		// the data, and every write re-stamps `updated`. Pinned here because the
		// stored shape must stay readable by venues persisted before the move.
		RequestContext ctx = ALICE;
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/wrap-probe", Fields.VALUE, Strings.create("one")),
			ctx).awaitResult(5000);

		User user = engine.getVenueState().users().user(ctx.getUserDID());
		ACell container = user.cursor().path(Strings.create("w")).get();
		assertInstanceOf(AMap.class, container, "w must be stored as a container");
		AMap<AString, ACell> m = (AMap<AString, ACell>) container;
		assertNotNull(m.get(Strings.create("data")), "content lives under data");
		ACell first = m.get(Strings.create("updated"));
		assertInstanceOf(CVMLong.class, first, "container carries an updated stamp");
		// Callers never see the container.
		assertEquals(Strings.create("one"), RT.getIn(read(ctx, "w/wrap-probe"), "value"));
		assertNull(RT.getIn(read(ctx, "w/data"), "value"), "data is not addressable");
	}

	@Test
	public void testSessionScratchNeedsItsSession() {
		AString agentId = Strings.create("test-agent");
		Blob sessionId = Blob.fromHex("aa11bb22cc33dd44");
		RequestContext ctx = ALICE.withAgentId(agentId).withSessionId(sessionId);

		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		ALatticeComponent<?> target = covia.locate(ctx, Strings.create("c/draft"));
		assertNull(target.cursor().getOrDefault(null));
		var refused = assertThrows(InvalidInputException.class,
			() -> Entry.of(target).write(CVMLong.ONE));
		assertEquals(String.format(Workspace.NO_RECORD, "c"), refused.getMessage());
		assertNull(engine.getVenueState().users().user(ALICE_DID).agent(agentId).session(sessionId).getRecord(),
			"scoped scratch must never mint a phantom session");
	}

	@Test
	public void testAgentResolverReachesTheAgentWorkspace() {
		AString agentId = Strings.create("test-agent");
		RequestContext ctx = ALICE.withAgentId(agentId);

		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		ALatticeComponent<?> target = covia.locate(ctx, Strings.create("n/draft"));
		Entry.of(target).write(Strings.create("note"));

		assertEquals(Strings.create("note"), RT.getIn(engine.getVenueState().users().user(ALICE_DID)
			.agent(agentId).getRecord(), "n", "draft"));
	}

	@Test
	public void testLocatingChecksNoAuthority() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/private", Fields.VALUE, "alice only"), ALICE).awaitResult(5000);
		AString path = Strings.create(ALICE_DID + "/w/private");

		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		assertEquals(Strings.create("alice only"), covia.locate(BOB, path).cursor().getOrDefault(null),
			"locating finds the place whoever asks");
		assertThrows(AuthException.class, () -> covia.resolve(BOB, path).read(),
			"a request's access asks the owner first");
		assertThrows(RuntimeException.class, () -> engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, path), BOB).awaitResult(5000), "the operation checks the caller's authority");
	}

	@Test
	public void testAgentWorkspaceWriteCannotMintMissingAgent() {
		AString missing = Strings.create("missing-agent");
		RequestContext agentCtx = ALICE.withAgentId(missing);

		assertThrows(RuntimeException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, "n/draft", Fields.VALUE, "no phantom"),
				agentCtx).awaitResult(5000));

		assertNull(engine.getVenueState().users().user(ALICE_DID).agent(missing));
	}

	@Test
	public void testTempResolverUsesTaskJobAsSingleStore() {
		// taskId is the caller-facing Job ID. When the run loop also carries its
		// own infrastructure jobId, t/ must be the task Job's scratch.
		AString agentId = Strings.create("test-agent");
		Blob taskId = newJob();
		RequestContext ctx = ALICE.withAgentId(agentId).withTaskId(taskId)
			.withJobId(Blob.fromHex("ffeeddcc"));
		User user = engine.getVenueState().users().user(ctx.getUserDID());

		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		ALatticeComponent<?> target = covia.locate(ctx, Strings.create("t/draft"));
		Entry.of(target).write(Strings.create("task note"));

		// The scratch must be the FOCUSED TASK's Job's, not the transition Job's.
		assertEquals(Strings.create("task note"),
			engine.getVenueState().jobIndex().scratch(ALICE_DID, taskId).read(CoviaPath.parse("draft")),
			"t/ must resolve to the focused task Job");
		assertNull(user.jobs().job(ctx.getJobId()), "the transition Job is not created");
		assertNull(engine.getVenueState().jobIndex().entry(ctx.getJobId()), "nor an entry for it");
	}

	@Test
	public void testTempResolverFallsBackToJobScope() {
		// jobId set but no agentId/taskId — ordinary job scope: the resolver
		// targets that Job's scratch.
		Blob jobId = newJob();
		RequestContext ctx = ALICE.withJobId(jobId);

		CoviaAdapter covia = (CoviaAdapter) engine.getAdapter("covia");
		ALatticeComponent<?> target = covia.locate(ctx, Strings.create("t/draft"));
		Entry.of(target).write(Strings.create("job note"));

		assertEquals(Strings.create("job note"),
			engine.getVenueState().jobIndex().scratch(ALICE_DID, jobId).read(CoviaPath.parse("draft")),
			"t/ must resolve to the current Job");
	}

	@Test
	public void testTempWriteCannotMintMissingJob() {
		Blob missing = Blob.fromHex("0102030405060708");
		RequestContext jobCtx = ALICE.withJobId(missing);

		assertThrows(RuntimeException.class, () ->
			engine.jobs().invokeOperation("v/ops/covia/write",
				Maps.of(Fields.PATH, "t/draft", Fields.VALUE, "no phantom"),
				jobCtx).awaitResult(5000));

		assertNull(engine.getVenueState().users().user(ALICE_DID).jobs().job(missing));
		assertNull(engine.getVenueState().jobIndex().entry(missing), "nor an entry for a job that does not exist");
	}

	// Regression: concurrent appends to the same vector path used to lose
	// elements because handleAppend did read-then-set on the entry cursor.
	// The fix routes both branches through updateAndGet so each append
	// retries against the latest committed value.
	@Test
	public void testConcurrentAppendsSameVector() throws Exception {
		int writers = 8;
		int perWriter = 25;
		java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(writers);
		java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

		for (int w = 0; w < writers; w++) {
			final int writerId = w;
			new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < perWriter; i++) {
						engine.jobs().invokeOperation("v/ops/covia/append",
							Maps.of(Fields.PATH, "w/log",
								Fields.VALUE, Strings.create("w" + writerId + "-" + i)),
							ALICE).awaitResult(5000);
					}
				} catch (Throwable t) {
					errors.add(t);
				} finally {
					done.countDown();
				}
			}, "covia-appender-" + w).start();
		}
		start.countDown();
		assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS),
			"appenders did not finish in time");
		assertTrue(errors.isEmpty(), "appender errors: " + errors);

		Job readJob = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/log"), ALICE);
		AVector<ACell> log = RT.getIn(readJob.awaitResult(5000), "value");
		assertNotNull(log, "log should exist after concurrent appends");
		assertEquals(writers * perWriter, log.count(),
			"all concurrently appended elements must survive");
	}

	// ========== #132 — meaningful CRUD return values ==========

	@Test
	public void testWritePathCreatedOnlyWhenHierarchyBuilt() {
		// First write into a fresh branch builds w/h132/a → pathCreated.
		ACell r1 = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/h132/a/b", Fields.VALUE, Strings.create("one")),
			ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(r1, "pathCreated"),
			"building a missing parent path must report pathCreated");

		// Sibling write into the now-existing parent builds no hierarchy.
		ACell r2 = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/h132/a/c", Fields.VALUE, Strings.create("two")),
			ALICE).awaitResult(5000);
		assertNull(RT.getIn(r2, "pathCreated"), "write into existing parent: omitted");

		// Overwriting an existing leaf is NOT pathCreated — independent of whether
		// a value already sat at the position.
		ACell r3 = engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/h132/a/b", Fields.VALUE, Strings.create("again")),
			ALICE).awaitResult(5000);
		assertNull(RT.getIn(r3, "pathCreated"), "overwrite is not pathCreated");
	}

	@Test
	public void testAppendReportsNewSizeAndHierarchy() {
		// First append builds w/a132/items → newSize 1 + pathCreated.
		ACell r1 = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/a132/items", Fields.VALUE, Strings.create("x")),
			ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(1), RT.getIn(r1, "newSize"));
		assertEquals(CVMBool.TRUE, RT.getIn(r1, "pathCreated"));

		// Second append into the existing vector: newSize grows, no hierarchy.
		ACell r2 = engine.jobs().invokeOperation("v/ops/covia/append",
			Maps.of(Fields.PATH, "w/a132/items", Fields.VALUE, Strings.create("y")),
			ALICE).awaitResult(5000);
		assertEquals(CVMLong.create(2), RT.getIn(r2, "newSize"));
		assertNull(RT.getIn(r2, "pathCreated"));
	}

	@Test
	public void testDeleteLeavesParentContainer() {
		// Delete must remove only the addressed value, never prune the parent.
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/d132/child", Fields.VALUE, Strings.create("v")),
			ALICE).awaitResult(5000);

		ACell del = engine.jobs().invokeOperation("v/ops/covia/delete",
			Maps.of(Fields.PATH, "w/d132/child"), ALICE).awaitResult(5000);
		assertEquals(CVMBool.TRUE, RT.getIn(del, "deleted"), "the addressed value was removed");

		assertEquals(CVMBool.FALSE, RT.getIn(engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/d132/child"), ALICE).awaitResult(5000), "exists"));
		// Parent container survives (now empty), not pruned.
		assertEquals(CVMBool.TRUE, RT.getIn(engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/d132"), ALICE).awaitResult(5000), "exists"),
			"deleting a child must not remove the parent hierarchy");
	}

	@Test
	public void testReadReportsValueBytes() {
		engine.jobs().invokeOperation("v/ops/covia/write",
			Maps.of(Fields.PATH, "w/vb132", Fields.VALUE, Strings.create("hello")),
			ALICE).awaitResult(5000);

		ACell r = engine.jobs().invokeOperation("v/ops/covia/read",
			Maps.of(Fields.PATH, "w/vb132"), ALICE).awaitResult(5000);
		CVMLong bytes = RT.getIn(r, "valueBytes");
		assertNotNull(bytes, "read must report valueBytes");
		assertTrue(bytes.longValue() > 0, "valueBytes must reflect the stored value");
		assertNull(RT.getIn(r, "truncated"), "truncated omitted when not truncated");
	}

}
