package covia.adapter;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import convex.auth.ucan.Capability;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.util.JSON;
import convex.core.data.AHashMap;
import convex.core.data.SignedData;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.fs.DLFSCondition;
import convex.lattice.fs.DLFSNode;
import convex.lattice.fs.impl.DLFSLocal;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.grid.Job;
import covia.lattice.Covia;
import covia.venue.CoviaApplication;
import covia.venue.Engine;
import covia.venue.Config;
import covia.venue.DrivenClock;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

public class DLFSAdapterTest {

	private static final Engine engine = TestEngine.ENGINE;
	private AString ALICE_DID;

	@BeforeEach
	public void setupDID(TestInfo info) {
		ALICE_DID = TestEngine.uniqueDID(info);
	}

	private ACell run(String op, ACell input) {
		return engine.jobs().callOperation(
			op, input, RequestContext.of(ALICE_DID)
		).awaitResult(5000);
	}

	/** The error message of an operation that must fail. */
	private String failure(String op, ACell input, RequestContext ctx) {
		return failed(op, input, ctx).getErrorMessage();
	}

	private Job failed(String op, ACell input, RequestContext ctx) {
		Job job = engine.jobs().callOperation(op, input, ctx);
		assertThrows(Exception.class, () -> job.awaitResult(5000), op + " " + input);
		return job;
	}

	private AVector<?> driveNames() {
		return RT.ensureVector(RT.getIn(run("v/ops/dlfs/list-drives", Maps.empty()), "drives"));
	}

	/** A drive view to write into, creating the drive if needed. */
	private DLFSLocal writableDrive(DLFSAdapter adapter, String name) {
		RequestContext alice = RequestContext.of(ALICE_DID);
		adapter.ensureDrive(alice, "dlfs/" + name);
		return adapter.getDrive(alice, name);
	}

	@Test
	public void testCreateAndListDrives() {
		// No drives initially
		ACell result = run("v/ops/dlfs/list-drives", Maps.empty());
		AVector<?> drives = RT.ensureVector(RT.getIn(result, "drives"));
		assertNotNull(drives);
		long initialCount = drives.count();

		// Create test-drive drive
		result = run("v/ops/dlfs/create-drive", Maps.of("name", "test-drive"));
		assertEquals(true, RT.bool(RT.getIn(result, "created")));

		// List should show it
		result = run("v/ops/dlfs/list-drives", Maps.empty());
		drives = RT.ensureVector(RT.getIn(result, "drives"));
		assertEquals(initialCount + 1, drives.count());
		assertTrue(drives.toString().contains("test-drive"));

		// Creating same drive again is idempotent (lattice-backed)
		result = run("v/ops/dlfs/create-drive", Maps.of("name", "test-drive"));
		assertTrue(RT.bool(RT.getIn(result, "created")));
	}

	@Test
	public void testWriteAndReadFile() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-rw"));

		// Write a file
		ACell result = run("v/ops/dlfs/write", Maps.of(
			"drive", "test-rw",
			"path", "profile.json",
			"content", "{\"name\": \"Sarah Smith\"}"
		));
		assertTrue(RT.bool(RT.getIn(result, "created")));
		long written = RT.ensureLong(RT.getIn(result, "written")).longValue();
		assertTrue(written > 0);

		// Read it back
		result = run("v/ops/dlfs/read", Maps.of("drive", "test-rw", "path", "profile.json"));
		String content = RT.ensureString(RT.getIn(result, "content")).toString();
		assertEquals("{\"name\": \"Sarah Smith\"}", content);
		assertEquals("utf-8", RT.ensureString(RT.getIn(result, "encoding")).toString());
	}

	@Test
	public void jobFreeReadsMatchOperationForm() throws Exception {
		// #253: CoviaAPI bypasses invokeFuture's Job dispatch, so these narrow
		// read methods must enforce identical authority and return identical shapes.
		DLFSAdapter dlfs = (DLFSAdapter) engine.getAdapter("dlfs");
		RequestContext ctx = RequestContext.of(ALICE_DID);

		run("v/ops/dlfs/create-drive", Maps.of("name", "widened-check"));
		run("v/ops/dlfs/write", Maps.of(
			"drive", "widened-check", "path", "note.txt", "content", "hi"));

		ACell viaDispatch = dlfs.listDirectory(ctx, Maps.of("drive", "widened-check"));
		ACell viaOp = run("v/ops/dlfs/list", Maps.of("drive", "widened-check"));
		AVector<?> entriesViaDispatch = RT.ensureVector(RT.getIn(viaDispatch, "entries"));
		AVector<?> entriesViaOp = RT.ensureVector(RT.getIn(viaOp, "entries"));
		assertEquals(entriesViaOp.toString(), entriesViaDispatch.toString());

		AVector<?> drivesViaDispatch = RT.ensureVector(
			RT.getIn(dlfs.listDrives(ctx), "drives"));
		assertTrue(drivesViaDispatch.toString().contains("widened-check"));
	}

	@Test
	public void testCreateFromStandardContentDescriptor() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "descriptor-create"));
		ACell created = run("v/ops/dlfs/create", Maps.of(
			"drive", "descriptor-create",
			"content", Maps.of(
				"inline", "new dlfs content",
				"contentType", "text/plain",
				"fileName", "created.txt")));
		assertTrue(RT.bool(RT.getIn(created, "created")));
		assertEquals("dlfs/descriptor-create/created.txt",
			RT.ensureString(RT.getIn(created, "ref")).toString());

		ACell read = run("v/ops/dlfs/read", Maps.of(
			"drive", "descriptor-create", "path", "created.txt"));
		assertEquals("new dlfs content", RT.getIn(read, "content").toString());

		assertThrows(Exception.class, () -> run("v/ops/dlfs/create", Maps.of(
			"drive", "descriptor-create",
			"path", "created.txt",
			"content", Maps.of("inline", "replacement"))));
		read = run("v/ops/dlfs/read", Maps.of(
			"drive", "descriptor-create", "path", "created.txt"));
		assertEquals("new dlfs content", RT.getIn(read, "content").toString());
	}

	@Test
	public void testCreateEmptyFileWithoutContent() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "empty-create"));
		ACell created = run("v/ops/dlfs/create", Maps.of(
			"drive", "empty-create", "path", "empty.bin"));
		assertEquals(0L, RT.ensureLong(RT.getIn(created, "written")).longValue());
		ACell stat = run("v/ops/dlfs/stat", Maps.of(
			"drive", "empty-create", "path", "empty.bin"));
		assertEquals(0L, RT.ensureLong(RT.getIn(stat, "size")).longValue());
	}

	/** Regression for covia#342 / Convex 0.8.12: directory entries must use the
	 * complete sibling name, not only its first 32 characters. */
	@Test
	public void testSiblingNamesSharingThirtyTwoCharacterPrefixRemainDistinct() {
		String drive = "prefix-collision";
		String first = "x".repeat(32) + ".txt";
		String second = "x".repeat(32) + " (2).txt";
		run("v/ops/dlfs/create-drive", Maps.of("name", drive));

		// Use the exact NIO shape from #342/GetMine rather than two adapter
		// invocations. The old Convex provider truncated the directory-entry
		// lookup key on this long-lived filesystem view, so a fresh cursor per
		// adapter call could accidentally miss the original reproducer.
		DLFSAdapter adapter = (DLFSAdapter) engine.getAdapter("dlfs");
		Path dir = adapter.getDriveForIdentity(ALICE_DID.toString(), drive).getPath("/");
		assertDoesNotThrow(() -> {
			Files.writeString(dir.resolve(first), "one");
			Files.writeString(dir.resolve(second), "two");
		});
		assertDoesNotThrow(() -> assertEquals("one", Files.readString(dir.resolve(first))));
		assertDoesNotThrow(() -> assertEquals("two", Files.readString(dir.resolve(second))));

		// A separate adapter/cursor view must observe both values as well.
		ACell firstRead = run("v/ops/dlfs/read", Maps.of("drive", drive, "path", first));
		ACell secondRead = run("v/ops/dlfs/read", Maps.of("drive", drive, "path", second));
		assertEquals("one", RT.ensureString(RT.getIn(firstRead, "content")).toString());
		assertEquals("two", RT.ensureString(RT.getIn(secondRead, "content")).toString());

		AVector<?> entries = RT.ensureVector(RT.getIn(
			run("v/ops/dlfs/list", Maps.of("drive", drive)), "entries"));
		assertEquals(2, entries.count());
		Set<String> names = new HashSet<>();
		for (ACell entry : entries) names.add(RT.getIn(entry, "name").toString());
		assertEquals(Set.of(first, second), names);
	}

	@Test
	public void testMkdirAndList() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-dir"));

		// Create directory
		ACell result = run("v/ops/dlfs/mkdir", Maps.of("drive", "test-dir", "path", "documents"));
		assertTrue(RT.bool(RT.getIn(result, "created")));

		// Write file inside
		run("v/ops/dlfs/write", Maps.of(
			"drive", "test-dir",
			"path", "documents/report.json",
			"content", "{\"status\": \"complete\"}"
		));

		// List root
		result = run("v/ops/dlfs/list", Maps.of("drive", "test-dir"));
		AVector<?> entries = RT.ensureVector(RT.getIn(result, "entries"));
		assertNotNull(entries);
		assertEquals(1, entries.count());
		assertEquals("documents", RT.getIn(entries.get(0), "name").toString());
		assertEquals("directory", RT.getIn(entries.get(0), "type").toString());

		// List documents dir
		result = run("v/ops/dlfs/list", Maps.of("drive", "test-dir", "path", "documents"));
		entries = RT.ensureVector(RT.getIn(result, "entries"));
		assertEquals(1, entries.count());
		assertEquals("report.json", RT.getIn(entries.get(0), "name").toString());
		assertEquals("file", RT.getIn(entries.get(0), "type").toString());
	}

	@Test
	public void testDeleteFile() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-del"));
		run("v/ops/dlfs/write", Maps.of("drive", "test-del", "path", "temp.txt", "content", "delete me"));

		// Delete
		ACell result = run("v/ops/dlfs/delete", Maps.of("drive", "test-del", "path", "temp.txt"));
		assertTrue(RT.bool(RT.getIn(result, "deleted")));

		// Read should fail
		assertThrows(Exception.class, () ->
			run("v/ops/dlfs/read", Maps.of("drive", "test-del", "path", "temp.txt"))
		);
	}

	/** #589: the root save must not restore a drive deleted after it took its snapshot. */
	@Test
	public void testDriveDeleteSurvivesSaveInFlight() throws Exception {
		var key = AKeyPair.generate();
		var application = TestEngine.application();
		Engine isolated = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			DLFSAdapter adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			var drive = writableDrive(adapter, "deleted");
			Files.writeString(drive.getPath("/old.txt"), "must stay deleted");
			var kept = writableDrive(adapter, "kept");
			Files.writeString(kept.getPath("/keep.txt"), "keep");
			var root = isolated.getRootCursor();
			CountDownLatch saving = new CountDownLatch(1);
			CountDownLatch release = new CountDownLatch(1);
			var save = java.util.concurrent.CompletableFuture.runAsync(() -> application.host().sync(snapshot -> {
				saving.countDown();
				try {
					assertTrue(release.await(5, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError(e);
				}
				return snapshot;
			}));
			try {
				assertTrue(saving.await(5, TimeUnit.SECONDS));
				isolated.jobs().callOperation("v/ops/dlfs/delete-drive", Maps.of("name", "deleted"),
					RequestContext.of(ALICE_DID)).awaitResult(5000);
				assertFalse(convex.lattice.fs.DLFSNode.isDirectory(drive.getCursor().get()));
			} finally {
				release.countDown();
				save.get(5, TimeUnit.SECONDS);
			}
			assertFalse(convex.lattice.fs.DLFSNode.isDirectory(drive.getCursor().get()),
				"stale root save must not resurrect the tree");
			assertEquals("keep", Files.readString(kept.getPath("/keep.txt")));
			assertEquals(convex.core.data.Vectors.of("kept"), RT.getIn(
				adapter.listDrives(RequestContext.of(ALICE_DID)), "drives"));
			var deleted = root.get();
			var recreated = writableDrive(adapter, "deleted");
			Files.writeString(recreated.getPath("/new.txt"), "new");
			application.merge(deleted);
			assertEquals("new", Files.readString(recreated.getPath("/new.txt")));
			assertFalse(Files.exists(recreated.getPath("/old.txt")));
		} finally {
			isolated.close();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testDriveDeletionWinsOlderSnapshot() throws Exception {
		var key = AKeyPair.generate();
		var time = DrivenClock.at(Instant.now());
		var application = TestEngine.application(time);
		Engine isolated = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			DLFSAdapter adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			var drive = writableDrive(adapter, "legacy");
			Files.writeString(drive.getPath("/old.txt"), "legacy content");
			var root = isolated.getRootCursor();
			var legacy = root.get();
			assertEquals("legacy content", Files.readString(drive.getPath("/old.txt")));
			// A strictly newer deletion wins in either merge direction; equal times
			// deliberately keep the local operand in Convex (covered by the save race).
			time.advance(1);
			isolated.jobs().callOperation("v/ops/dlfs/delete-drive", Maps.of("name", "legacy"),
				RequestContext.of(ALICE_DID)).awaitResult(5000);
			var deleted = root.get();
			assertEquals(deleted.get(Covia.DLFS), application.dlfs().getLattice().merge(
				(AHashMap<ACell, SignedData<AHashMap<AString, AVector<ACell>>>>) legacy.get(Covia.DLFS),
				(AHashMap<ACell, SignedData<AHashMap<AString, AVector<ACell>>>>) deleted.get(Covia.DLFS)));
			application.merge(legacy);
			assertFalse(convex.lattice.fs.DLFSNode.isDirectory(drive.getCursor().get()));
		} finally {
			isolated.close();
		}
	}

	@Test
	public void testIndependentFileEditsStillMerge() throws Exception {
		var key = AKeyPair.generate();
		var application = TestEngine.application();
		Engine isolated = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			DLFSAdapter adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			var drive = writableDrive(adapter, "shared");
			var root = isolated.getRootCursor();
			var base = root.get();
			Files.writeString(drive.getPath("/left.txt"), "left");
			var left = root.get();
			root.set(base);
			Files.writeString(drive.getPath("/right.txt"), "right");
			// The owner signs the merged map, retaining both independently edited files.
			AKeyPair dlfsKey = AKeyPair.create(convex.core.data.Blob.fromHex(isolated.getVenueState().users().user(ALICE_DID).secrets()
				.decrypt("DLFS_KEY", covia.venue.SecretStore.keys(isolated.getKeyPair())).toString()));
			convex.dlfs.DLFSRegion.connect(root.path(Covia.DLFS), null,
				dlfsKey::signData, isolated.getVenueState().getContext()::currentTimestamp)
				.merge(convex.core.lang.RT.getIn(left, Covia.DLFS));
			assertEquals("left", Files.readString(drive.getPath("/left.txt")));
			assertEquals("right", Files.readString(drive.getPath("/right.txt")));
		} finally {
			isolated.close();
		}
	}

	@Test
	public void testUpstreamRejectedDriveNamesAreNotCreated() throws Exception {
		DLFSAdapter adapter = (DLFSAdapter) engine.getAdapter("dlfs");
		for (String name : new String[] {".", "..", " padded ", "x".repeat(129)}) {
			var error = assertThrows(InvalidInputException.class,
				() -> adapter.getDriveForIdentity(ALICE_DID.toString(), name));
			assertEquals(DLFSAdapter.INVALID_DRIVE_NAME, error.getMessage());
		}
		assertEquals(0, RT.ensureVector(RT.getIn(adapter.listDrives(RequestContext.of(ALICE_DID)),
			"drives")).count());
	}

	@Test
	public void testDeleteDrive() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-remove"));
		run("v/ops/dlfs/write", Maps.of("drive", "test-remove", "path", "data.txt", "content", "hello"));

		ACell result = run("v/ops/dlfs/delete-drive", Maps.of("name", "test-remove"));
		assertTrue(RT.bool(RT.getIn(result, "deleted")));
		assertEquals(0, driveNames().count());

		// Reading the deleted drive does not bring it back.
		assertTrue(failure("v/ops/dlfs/list", Maps.of("drive", "test-remove"),
			RequestContext.of(ALICE_DID)).contains(DLFSAdapter.DRIVE_NOT_FOUND));
		assertEquals(0, driveNames().count());

		// Creating it again gives a fresh empty drive.
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-remove"));
		result = run("v/ops/dlfs/list", Maps.of("drive", "test-remove"));
		AVector<?> entries = RT.ensureVector(RT.getIn(result, "entries"));
		assertEquals(0, entries.count(), "Recreated drive should be empty");
	}

	@Test
	public void testOperationsNeedALiveDrive() throws Exception {
		// Only createDrive creates a drive the caller names. Every other operation,
		// writes included, fails on a drive that is absent or deleted, and leaves it so.
		RequestContext alice = RequestContext.of(ALICE_DID);
		run("v/ops/dlfs/create-drive", Maps.of("name", "kept"));
		run("v/ops/dlfs/create-drive", Maps.of("name", "gone"));
		run("v/ops/dlfs/write", Maps.of("drive", "gone", "path", "a.txt", "content", "old"));
		run("v/ops/dlfs/delete-drive", Maps.of("name", "gone"));

		for (String drive : new String[] {"missing", "gone"}) {
			for (String op : new String[] {"list", "tree", "stat", "read", "delete", "create", "mkdir"}) {
				assertTrue(failure("v/ops/dlfs/" + op, Maps.of("drive", drive, "path", "a.txt"), alice)
					.contains(DLFSAdapter.DRIVE_NOT_FOUND), op + " on " + drive);
			}
			for (String op : new String[] {"write", "append"}) {
				assertTrue(failure("v/ops/dlfs/" + op,
					Maps.of("drive", drive, "path", "a.txt", "content", "new"), alice)
					.contains(DLFSAdapter.DRIVE_NOT_FOUND), op + " on " + drive);
			}
			assertTrue(failure("v/ops/dlfs/set-metadata",
				Maps.of("drive", drive, "path", "a.txt", "metadata", "x"), alice)
				.contains(DLFSAdapter.DRIVE_NOT_FOUND), "set-metadata on " + drive);
			String ref = "dlfs/" + drive + "/a.txt";
			assertTrue(failure("v/ops/file/read", Maps.of("path", ref), alice)
				.contains(DLFSAdapter.DRIVE_NOT_FOUND), "file:read on " + drive);
			assertTrue(failure("v/ops/file/write", Maps.of("path", ref, "content", "new"), alice)
				.contains(DLFSAdapter.DRIVE_NOT_FOUND), "file:write on " + drive);
			var put = assertThrows(NotFoundException.class, () -> engine.putContent(
				Strings.create(ref), new java.io.ByteArrayInputStream(new byte[] {1}), null, alice));
			assertTrue(put.getMessage().contains(DLFSAdapter.DRIVE_NOT_FOUND), "content write on " + drive);
		}
		assertEquals(Vectors.of("kept"), driveNames());
	}

	@Test
	public void testCreatingADriveNeedsWriteOnTheDrives() {
		// Creating a drive adds it to its owner's drives, so dlfs:createDrive needs
		// crud/write over dlfs. A grant over the drive itself, over a file inside
		// it, or crud/read over every drive creates none.
		RequestContext driveOnly = RequestContext.ofAgent(ALICE_DID, Strings.create("drive-only"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/reports"), Capability.CRUD_WRITE)));
		failure("v/ops/dlfs/create-drive", Maps.of("name", "reports"), driveOnly);

		RequestContext fileWriter = RequestContext.ofAgent(ALICE_DID, Strings.create("logger"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/logs/today.txt"), Capability.CRUD_WRITE)));
		failure("v/ops/dlfs/create-drive", Maps.of("name", "logs"), fileWriter);

		RequestContext reader = RequestContext.ofAgent(ALICE_DID, Strings.create("reader"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/"), Capability.CRUD_READ)));
		failure("v/ops/dlfs/create-drive", Maps.of("name", "notes"), reader);
		assertEquals(0, driveNames().count());

		RequestContext maker = RequestContext.ofAgent(ALICE_DID, Strings.create("maker"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs"), Capability.CRUD_WRITE)));
		engine.jobs().callOperation("v/ops/dlfs/create-drive",
			Maps.of("name", "reports"), maker).awaitResult(5000);
		assertEquals(Vectors.of("reports"), driveNames());
	}

	@Test
	public void testEnsureDriveCreatesOnlyForAnAuthorisedWrite() {
		// A component's drive counts as present, like a user's namespaces: it is
		// created, as its owner, for a write its caller may make there. Writing a
		// new file at the drive's root needs crud/write over the drive, so a grant
		// over one file creates nothing until that file exists.
		DLFSAdapter adapter = (DLFSAdapter) engine.getAdapter("dlfs");
		RequestContext reader = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/"), Capability.CRUD_READ)));
		RequestContext fileWriter = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/owned/a.txt"), Capability.CRUD_WRITE)));
		RequestContext driveWriter = RequestContext.of(ALICE_DID).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/owned/"), Capability.CRUD_WRITE)));
		assertThrows(Exception.class, () -> adapter.ensureDrive(reader, "dlfs/owned"));
		assertThrows(Exception.class, () -> adapter.ensureDrive(fileWriter, "dlfs/owned/a.txt"));
		assertEquals(0, driveNames().count());

		adapter.ensureDrive(driveWriter, "dlfs/owned/a.txt");
		adapter.ensureDrive(RequestContext.of(ALICE_DID), "dlfs/owned");
		assertEquals(Vectors.of("owned"), driveNames());
		assertThrows(Exception.class, () -> adapter.ensureDrive(fileWriter, "dlfs/owned/a.txt"));

		run("v/ops/dlfs/write", Maps.of("drive", "owned", "path", "a.txt", "content", "a"));
		adapter.ensureDrive(fileWriter, "dlfs/owned/a.txt");
	}

	@Test
	public void testCreatingAnEntryNeedsWriteOnItsDirectory() {
		// Creating an entry changes the directory that holds it. A grant over a
		// file changes it while it exists; creating a file or directory needs
		// crud/write on the directory, or the nearest one that exists.
		run("v/ops/dlfs/create-drive", Maps.of("drive", "docs"));
		run("v/ops/dlfs/write", Maps.of("drive", "docs", "path", "old.txt", "content", "old"));
		RequestContext leaf = RequestContext.ofAgent(ALICE_DID, Strings.create("leaf")).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/docs/old.txt"), Capability.CRUD_WRITE),
			Capability.create(Strings.create("dlfs/docs/new.txt"), Capability.CRUD_WRITE),
			Capability.create(Strings.create("dlfs/docs/sub"), Capability.CRUD_WRITE)));
		engine.jobs().callOperation("v/ops/dlfs/write",
			Maps.of("drive", "docs", "path", "old.txt", "content", "changed"), leaf).awaitResult(5000);
		failure("v/ops/dlfs/write", Maps.of("drive", "docs", "path", "new.txt", "content", "x"), leaf);
		failure("v/ops/dlfs/append", Maps.of("drive", "docs", "path", "new.txt", "content", "x"), leaf);
		failure("v/ops/dlfs/create", Maps.of("drive", "docs", "path", "new.txt"), leaf);
		failure("v/ops/dlfs/mkdir", Maps.of("drive", "docs", "path", "sub"), leaf);
		failure("v/ops/file/write", Maps.of("path", "dlfs/docs/new.txt", "content", "x"), leaf);

		RequestContext dir = RequestContext.ofAgent(ALICE_DID, Strings.create("dir")).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/docs/"), Capability.CRUD_WRITE)));
		engine.jobs().callOperation("v/ops/dlfs/mkdir",
			Maps.of("drive", "docs", "path", "a/b", "parents", true), dir).awaitResult(5000);
		engine.jobs().callOperation("v/ops/dlfs/write",
			Maps.of("drive", "docs", "path", "a/b/new.txt", "content", "new"), dir).awaitResult(5000);

		AVector<?> entries = RT.ensureVector(RT.getIn(
			run("v/ops/dlfs/list", Maps.of("drive", "docs")), "entries"));
		assertEquals(2, entries.count(), "only old.txt and a: " + entries);
		assertEquals("changed", RT.getIn(
			run("v/ops/dlfs/read", Maps.of("drive", "docs", "path", "old.txt")), "content").toString());
		assertEquals("new", RT.getIn(
			run("v/ops/dlfs/read", Maps.of("drive", "docs", "path", "a/b/new.txt")), "content").toString());
	}

	@Test
	public void testDriveOperationsNameTheDriveInDrive() {
		// createDrive and deleteDrive take the drive in `drive`, as every other
		// operation does; `name` is an alias for a bare name.
		run("v/ops/dlfs/create-drive", Maps.of("drive", "by-drive"));
		run("v/ops/dlfs/create-drive", Maps.of("name", "by-name"));
		assertEquals(Vectors.of("by-drive", "by-name"), driveNames());

		assertTrue(failure("v/ops/dlfs/create-drive", Maps.of("drive", "one", "name", "two"),
			RequestContext.of(ALICE_DID)).contains(DLFSAdapter.DRIVE_NAME_CONFLICT));

		run("v/ops/dlfs/delete-drive", Maps.of("drive", "by-drive"));
		run("v/ops/dlfs/delete-drive", Maps.of("name", "by-name"));
		assertEquals(0, driveNames().count());
	}

	@Test
	public void testDriveOperationsCheckTheDrivesTheyActOn() {
		// deleteDrive acts on the drive and listDrives on every drive, so each
		// checks that, whatever path or drive its input names: a grant over part
		// of a drive deletes no drive and lists none.
		run("v/ops/dlfs/create-drive", Maps.of("name", "shared"));
		run("v/ops/dlfs/mkdir", Maps.of("drive", "shared", "path", "tmp"));
		run("v/ops/dlfs/write", Maps.of("drive", "shared", "path", "tmp/a.txt", "content", "a"));
		RequestContext tmpCleaner = RequestContext.ofAgent(ALICE_DID, Strings.create("cleaner"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/shared/tmp"), Capability.CRUD_DELETE)));
		failure("v/ops/dlfs/delete-drive", Maps.of("drive", "shared", "path", "tmp"), tmpCleaner);
		assertEquals(Vectors.of("shared"), driveNames());

		RequestContext oneDrive = RequestContext.ofAgent(ALICE_DID, Strings.create("one-drive"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/shared"), Capability.CRUD_READ)));
		failure("v/ops/dlfs/list-drives", Maps.of("drive", "shared"), oneDrive);
		failure("v/ops/dlfs/list-drives", Maps.of("path", "shared"), oneDrive);
		RequestContext allDrives = RequestContext.ofAgent(ALICE_DID, Strings.create("all-drives"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs"), Capability.CRUD_READ)));
		assertEquals(Vectors.of("shared"), RT.getIn(engine.jobs().callOperation("v/ops/dlfs/list-drives",
			Maps.of("drive", "shared"), allDrives).awaitResult(5000), "drives"));

		RequestContext dropper = RequestContext.ofAgent(ALICE_DID, Strings.create("dropper"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/shared"), Capability.CRUD_DELETE)));
		engine.jobs().callOperation("v/ops/dlfs/delete-drive",
			Maps.of("drive", "shared", "path", "tmp"), dropper).awaitResult(5000);
		assertEquals(0, driveNames().count());
	}

	@Test
	public void testRenameDriveKeepsItsFiles() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		AMap<AString, ACell> file = Maps.of("path", "a/note.txt");
		run("v/ops/dlfs/create-drive", Maps.of("drive", "old"));
		run("v/ops/dlfs/mkdir", Maps.of("drive", "old", "path", "a"));
		run("v/ops/dlfs/write", Maps.of("drive", "old", "path", "a/note.txt", "content", "kept"));
		run("v/ops/dlfs/set-metadata", Maps.of("drive", "old", "path", "a/note.txt", "metadata", "m"));
		ACell before = run("v/ops/dlfs/stat", file.assoc(Strings.create("drive"), Strings.create("old")));

		assertEquals(Maps.of("renamed", true, "name", "new"),
			run("v/ops/dlfs/rename-drive", Maps.of("drive", "old", "to", "new")));
		assertEquals(Vectors.of("new"), driveNames());
		assertEquals(before, run("v/ops/dlfs/stat", file.assoc(Strings.create("drive"), Strings.create("new"))));
		assertEquals("kept", RT.getIn(run("v/ops/file/read", Maps.of("path", "dlfs/new/a/note.txt")), "content").toString());
		assertTrue(failure("v/ops/dlfs/list", Maps.of("drive", "old"), alice).contains(DLFSAdapter.DRIVE_NOT_FOUND));

		// The old name is free for a new drive, and a deleted drive's name can be taken
		run("v/ops/dlfs/create-drive", Maps.of("drive", "old"));
		assertEquals(0, RT.ensureVector(RT.getIn(run("v/ops/dlfs/list", Maps.of("drive", "old")), "entries")).count());
		run("v/ops/dlfs/delete-drive", Maps.of("drive", "old"));
		run("v/ops/dlfs/rename-drive", Maps.of("drive", ALICE_DID + "/new", "to", "old"));
		assertEquals("kept", RT.getIn(run("v/ops/dlfs/read",
			file.assoc(Strings.create("drive"), Strings.create("old"))), "content").toString());
		assertEquals(Vectors.of("old"), driveNames());
	}

	/** A copy takes no contents, so a folder that has some is refused rather than copied empty. */
	@Test
	public void testCopyOfAFolderWithContentsIsRefused() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		run("v/ops/dlfs/create-drive", Maps.of("name", "folders"));
		run("v/ops/dlfs/mkdir", Maps.of("drive", "folders", "path", "full"));
		run("v/ops/dlfs/mkdir", Maps.of("drive", "folders", "path", "empty"));
		run("v/ops/dlfs/write", Maps.of("drive", "folders", "path", "full/a.txt", "content", "kept"));
		assertEquals(FileAdapter.COPY_FOLDER_NOT_EMPTY.formatted("dlfs/folders/full"),
			failure("v/ops/file/copy", Maps.of("from", "dlfs/folders/full", "to", "dlfs/folders/copy"), alice));
		assertFalse(RT.bool(RT.getIn(run("v/ops/dlfs/stat", Maps.of("drive", "folders", "path", "copy")), "exists")));
		run("v/ops/file/copy", Maps.of("from", "dlfs/folders/empty", "to", "dlfs/folders/copy"));
		assertTrue(RT.bool(RT.getIn(run("v/ops/dlfs/stat", Maps.of("drive", "folders", "path", "copy")), "exists")));
	}

	@Test
	public void testRenameDriveRefusals() {
		RequestContext alice = RequestContext.of(ALICE_DID);
		String rename = "v/ops/dlfs/rename-drive";
		// Finding no drive gives its user no key
		assertTrue(failure(rename, Maps.of("drive", "one", "to", "two"), alice).contains(DLFSAdapter.DRIVE_NOT_FOUND));
		assertNull(((DLFSAdapter) engine.getAdapter("dlfs")).drives(alice));

		run("v/ops/dlfs/create-drive", Maps.of("drive", "one"));
		run("v/ops/dlfs/create-drive", Maps.of("drive", "two"));
		assertTrue(failure(rename, Maps.of("drive", "one", "to", "two"), alice).contains(DLFSAdapter.DRIVE_EXISTS));
		assertTrue(failure(rename, Maps.of("drive", "one", "to", "one"), alice).contains(DLFSAdapter.DRIVE_EXISTS));
		assertEquals(DLFSAdapter.DRIVE_EXISTS_CODE, failed(rename, Maps.of("drive", "one", "to", "two"), alice).getErrorCode());
		assertTrue(failure(rename, Maps.of("drive", "gone", "to", "gone"), alice).contains(DLFSAdapter.DRIVE_NOT_FOUND));
		assertTrue(failure(rename, Maps.of("drive", "one"), alice).contains(DLFSAdapter.NEW_NAME_REQUIRED));
		for (String to : new String[] {"", "a/b", ALICE_DID + "/three"}) {
			assertTrue(failure(rename, Maps.of("drive", "one", "to", to), alice)
				.contains(DLFSAdapter.INVALID_DRIVE_NAME), "to '" + to + "'");
		}

		// Vault finds its drive by name
		run("v/ops/vault/write", Maps.of("path", "a.txt", "content", "x"));
		assertTrue(failure(rename, Maps.of("drive", "vault", "to", "mine"), alice)
			.contains(DLFSAdapter.DRIVE_NAME_CONFIGURED));
		assertEquals(DLFSAdapter.DRIVE_CONFIGURED_CODE, failed(rename, Maps.of("drive", "vault", "to", "mine"), alice).getErrorCode());
		assertEquals(java.util.List.of("one", "two", "vault"),
			((DLFSAdapter) engine.getAdapter("dlfs")).drives(alice).driveNames());
	}

	@Test
	public void testRenameDriveNeedsWhatMovingAndCreatingDo() {
		run("v/ops/dlfs/create-drive", Maps.of("drive", "from"));
		AMap<AString, ACell> rename = Maps.of("drive", "from", "to", "to");
		AMap<AString, ACell> read = Capability.create(Strings.create("dlfs/from"), Capability.CRUD_READ);
		AMap<AString, ACell> delete = Capability.create(Strings.create("dlfs/from"), Capability.CRUD_DELETE);
		AMap<AString, ACell> write = Capability.create(Strings.create("dlfs"), Capability.CRUD_WRITE);
		AMap<AString, ACell> writeNewOnly = Capability.create(Strings.create("dlfs/to"), Capability.CRUD_WRITE);
		for (AVector<ACell> caps : java.util.List.<AVector<ACell>>of(Vectors.of(delete, write), Vectors.of(read, write),
				Vectors.of(read, delete), Vectors.of(read, delete, writeNewOnly))) {
			failure("v/ops/dlfs/rename-drive", rename,
				RequestContext.ofAgent(ALICE_DID, Strings.create("mover")).withCaps(caps));
			assertEquals(Vectors.of("from"), driveNames(), () -> "with " + caps);
		}
		engine.jobs().callOperation("v/ops/dlfs/rename-drive", rename,
			RequestContext.ofAgent(ALICE_DID, Strings.create("mover"))
				.withCaps(Vectors.of(read, delete, write))).awaitResult(5000);
		assertEquals(Vectors.of("to"), driveNames());
	}

	@Test
	public void testReadOnlyAgentCannotCreateDrives() {
		// An agent whose caps allow only crud/read on its owner's drives reads
		// them, but brings no drive into being, new or deleted.
		run("v/ops/dlfs/create-drive", Maps.of("name", "notes"));
		run("v/ops/dlfs/write", Maps.of("drive", "notes", "path", "a.txt", "content", "hello"));
		run("v/ops/dlfs/create-drive", Maps.of("name", "gone"));
		run("v/ops/dlfs/delete-drive", Maps.of("name", "gone"));
		RequestContext reader = RequestContext.ofAgent(ALICE_DID, Strings.create("reader"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/"), Capability.CRUD_READ)));

		ACell read = engine.jobs().callOperation("v/ops/dlfs/read",
			Maps.of("drive", "notes", "path", "a.txt"), reader).awaitResult(5000);
		assertEquals("hello", RT.getIn(read, "content").toString());
		for (String drive : new String[] {"missing", "gone"}) {
			assertTrue(failure("v/ops/dlfs/stat", Maps.of("drive", drive, "path", "a.txt"), reader)
				.contains(DLFSAdapter.DRIVE_NOT_FOUND), "stat on " + drive);
			assertTrue(failure("v/ops/dlfs/list", Maps.of("drive", drive), reader)
				.contains(DLFSAdapter.DRIVE_NOT_FOUND), "list on " + drive);
		}
		assertEquals(Vectors.of("notes"), driveNames());
	}

	@Test
	public void testReadsMintNoDriveKey() {
		// A user who has never created a drive has none. Listing, reading, writing
		// and deleting a drive find none, and none of them generates the user's DLFS key.
		RequestContext alice = RequestContext.of(ALICE_DID);
		assertEquals(0, driveNames().count());
		assertTrue(failure("v/ops/dlfs/list", Maps.of("drive", "docs"), alice)
			.contains(DLFSAdapter.DRIVE_NOT_FOUND));
		assertTrue(failure("v/ops/dlfs/write", Maps.of("drive", "docs", "path", "a.txt", "content", "x"), alice)
			.contains(DLFSAdapter.DRIVE_NOT_FOUND));
		run("v/ops/dlfs/delete-drive", Maps.of("name", "docs"));
		var user = engine.getVenueState().users().user(ALICE_DID);
		assertTrue(user == null || user.secrets().list().longIndexOf(
			Strings.create(DLFSAdapter.DLFS_KEY_SECRET)) < 0, "no DLFS key");
	}

	@Test
	public void testWriteReachesRootCursor() {
		// Write a file via DLFS adapter
		run("v/ops/dlfs/create-drive", Maps.of("name", "sync-test"));
		run("v/ops/dlfs/write", Maps.of("drive", "sync-test", "path", "hello.txt", "content", "sync check"));

		// Verify the root cursor has DLFS data
		AForkableCursor<Index<Keyword, ACell>> root = engine.getRootCursor();
		ACell dlfsRegion = root.get().get(Covia.DLFS);
		assertNotNull(dlfsRegion, "Root cursor should have :dlfs region after DLFS write");
	}

	@Test
	public void testDLFSWritesPublishThroughHost() throws Exception {
		var key = AKeyPair.generate();
		var application = TestEngine.application();
		Engine isolated = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			DLFSAdapter dlfs = (DLFSAdapter) isolated.getAdapter("dlfs");
			var drive = writableDrive(dlfs, "publish");
			Files.writeString(drive.getPath("/test.txt"), "host publication");
			isolated.flush();
			assertEquals(application.value(), application.host().store().getRootData());
		} finally { isolated.close(); }
	}

	/** Regression for covia#387 / convex#703: a stale sync callback carrying a
	 * tombstone must not erase a same-timestamp recreation from a long-lived
	 * drive view. */
	@Test
	public void testRecreateSurvivesConcurrentStaleSync() throws Exception {
		var key = AKeyPair.generate();
		var application = TestEngine.application();
		Engine isolated = application.mount(key, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		CountDownLatch syncEntered = new CountDownLatch(1);
		CountDownLatch releaseSync = new CountDownLatch(1);
		AtomicBoolean blockNextSync = new AtomicBoolean();
		AtomicReference<Throwable> syncFailure = new AtomicReference<>();
		Thread syncThread = null;
		try {
			Engine.addDemoAssets(isolated);
			DLFSAdapter adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			Path file = writableDrive(adapter, "recreate-under-sync").getPath("/entry.txt");

			Files.writeString(file, "first");
			Files.delete(file);

			application.host().attachPublisher(value -> {
				if (blockNextSync.compareAndSet(true, false)) {
					syncEntered.countDown();
					try {
						if (!releaseSync.await(5, TimeUnit.SECONDS)) {
							throw new IllegalStateException("Timed out waiting to release stale sync");
						}
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
				}
				return value;
			});

			blockNextSync.set(true);
			syncThread = Thread.startVirtualThread(() -> {
				try {
					isolated.syncState();
				} catch (Throwable t) {
					syncFailure.set(t);
				}
			});
			assertTrue(syncEntered.await(5, TimeUnit.SECONDS), "sync callback did not start");

			Files.writeString(file, "second");
			releaseSync.countDown();
			syncThread.join(5000);
			assertFalse(syncThread.isAlive(), "sync thread did not finish");
			assertNull(syncFailure.get(), "sync failed");
			assertEquals("second", Files.readString(file));
		} finally {
			releaseSync.countDown();
			if (syncThread != null) syncThread.join(5000);
			isolated.close();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testLongLivedDriveUsesCurrentVenueClockAndOwnerKey() throws Exception {
		AKeyPair venueKey = AKeyPair.generate();
		var time = DrivenClock.at(Instant.now());
		CoviaApplication application = TestEngine.application(time);
		Engine isolated = application.mount(venueKey, Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			var adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			var drive = writableDrive(adapter, "clock");
			Files.writeString(drive.getPath("/first"), "first");
			long before = Files.getLastModifiedTime(drive.getPath("/first")).toMillis();
			time.advance(100);
			Files.writeString(drive.getPath("/second"), "second");
			assertEquals(before + 100, Files.getLastModifiedTime(drive.getPath("/second")).toMillis());
			var owners = (AMap<ACell, ACell>) application.value().get(Covia.DLFS);
			var entry = owners.entryAt(0);
			var signed = (convex.core.data.SignedData<?>) entry.getValue();
			assertEquals(entry.getKey(), signed.getAccountKey());
			assertNotEquals(venueKey.getAccountKey(), signed.getAccountKey());
			assertTrue(signed.checkSignature());
		} finally { isolated.close(); }
	}

	@Test
	public void testDriveNotFound() {
		assertTrue(failure("v/ops/dlfs/read", Maps.of("drive", "nonexistent", "path", "foo.txt"),
			RequestContext.of(ALICE_DID)).contains(DLFSAdapter.DRIVE_NOT_FOUND));
	}

	@Test
	public void testOverwriteFile() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-overwrite"));
		run("v/ops/dlfs/write", Maps.of("drive", "test-overwrite", "path", "data.txt", "content", "v1"));

		// Overwrite
		ACell result = run("v/ops/dlfs/write", Maps.of(
			"drive", "test-overwrite", "path", "data.txt", "content", "v2"
		));
		assertEquals(false, RT.bool(RT.getIn(result, "created")));

		// Read should return v2
		result = run("v/ops/dlfs/read", Maps.of("drive", "test-overwrite", "path", "data.txt"));
		assertEquals("v2", RT.ensureString(RT.getIn(result, "content")).toString());
	}

	// ===== Operations harmonised with FileAdapter =====

	@Test
	public void testAppend() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-append"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-append", "path", "log.txt", "content", "line1\n"));

		ACell result = run("v/ops/dlfs/append",
			Maps.of("drive", "test-append", "path", "log.txt", "content", "line2\n"));
		assertEquals(6L, RT.ensureLong(RT.getIn(result, "appended")).longValue());
		assertFalse(RT.bool(RT.getIn(result, "created")));

		ACell read = run("v/ops/dlfs/read",
			Maps.of("drive", "test-append", "path", "log.txt"));
		assertEquals("line1\nline2\n", RT.ensureString(RT.getIn(read, "content")).toString());
	}

	@Test
	public void testAppendCreatesIfMissing() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-append-new"));
		ACell result = run("v/ops/dlfs/append",
			Maps.of("drive", "test-append-new", "path", "fresh.txt", "content", "first"));
		assertTrue(RT.bool(RT.getIn(result, "created")));
	}

	@Test
	public void testWriteBytes() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-bytes"));
		String b64 = java.util.Base64.getEncoder().encodeToString(new byte[]{0x00, 0x01, 0x02});
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-bytes", "path", "bin.dat", "bytes", b64));
		ACell read = run("v/ops/dlfs/read",
			Maps.of("drive", "test-bytes", "path", "bin.dat", "mode", "bytes"));
		assertEquals(b64, RT.ensureString(RT.getIn(read, "content")).toString());
	}

	@Test
	public void testAutoReadOfABinaryFileNamesItsContent() throws Exception {
		// Names a URL would encode, one with an escape that must stay literal
		String name = "Lab report+日本語(1)%20.bin";
		byte[] bytes = new byte[] {(byte) 0x89, 0x00, (byte) 0xFF};
		String b64 = java.util.Base64.getEncoder().encodeToString(bytes);
		run("v/ops/dlfs/create-drive", Maps.of("drive", "binary"));
		run("v/ops/dlfs/write", Maps.of("drive", "binary", "path", name, "bytes", b64));
		run("v/ops/vault/write", Maps.of("path", name, "bytes", b64));

		AString inDrive = Strings.create("dlfs/binary/" + name);
		assertBinaryAnswer(inDrive, bytes, run("v/ops/dlfs/read", Maps.of("drive", "binary", "path", name)));
		assertBinaryAnswer(inDrive, bytes, run("v/ops/dlfs/read", Maps.of(
			"drive", ALICE_DID + "/binary", "path", "/" + name)));
		assertBinaryAnswer(inDrive, bytes, run("v/ops/file/read", Maps.of("path", inDrive)));
		assertBinaryAnswer(Strings.create("dlfs/vault/" + name), bytes,
			run("v/ops/vault/read", Maps.of("path", name)));
	}

	/** An answer that names the file, which its reader can resolve, and no URL: this venue has no WebDAV. */
	private void assertBinaryAnswer(AString ref, byte[] bytes, ACell read) throws Exception {
		assertEquals("binary", RT.getIn(read, "encoding").toString());
		assertEquals(bytes.length, RT.ensureLong(RT.getIn(read, "size")).longValue());
		assertEquals(ref, RT.getIn(read, "ref"));
		assertNull(RT.getIn(read, "url"));
		assertNull(RT.getIn(read, "content"));
		assertArrayEquals(bytes, engine.resolveContent(ref, RequestContext.of(ALICE_DID)).content().getBlob().getBytes());
	}

	@Test
	public void testStat() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-stat"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-stat", "path", "thing.txt", "content", "hi"));

		ACell stat = run("v/ops/dlfs/stat",
			Maps.of("drive", "test-stat", "path", "thing.txt"));
		assertTrue(RT.bool(RT.getIn(stat, "exists")));
		assertEquals("file", RT.ensureString(RT.getIn(stat, "type")).toString());
		assertEquals(2L, RT.ensureLong(RT.getIn(stat, "size")).longValue());
		assertNotNull(RT.getIn(stat, "modified"));

		ACell missing = run("v/ops/dlfs/stat",
			Maps.of("drive", "test-stat", "path", "nope.txt"));
		assertFalse(RT.bool(RT.getIn(missing, "exists")));
	}

	/** The metadata dlfs:stat reports for an entry, null when it has none. */
	private ACell metadataOf(String drive, String path) {
		ACell stat = run("v/ops/dlfs/stat", Maps.of("drive", drive, "path", path));
		assertTrue(RT.bool(RT.getIn(stat, "exists")), path);
		return RT.getIn(stat, "metadata");
	}

	@Test
	public void testMetadataTravelsWithTheEntry() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "meta"));
		run("v/ops/dlfs/write", Maps.of("drive", "meta", "path", "photo.jpg", "content", "v1"));
		assertNull(metadataOf("meta", "photo.jpg"));

		AMap<AString, ACell> facts = Maps.of("type", "image/jpeg", "sha256", "0xabcd");
		ACell set = run("v/ops/dlfs/set-metadata",
			Maps.of("drive", "meta", "path", "photo.jpg", "metadata", facts));
		assertEquals(facts, RT.getIn(set, "metadata"));
		assertEquals(facts, metadataOf("meta", "photo.jpg"));
		assertEquals("v1", RT.getIn(run("v/ops/dlfs/read",
			Maps.of("drive", "meta", "path", "photo.jpg")), "content").toString());

		// Replacing the content in place keeps it, and a move takes it along
		run("v/ops/dlfs/write", Maps.of("drive", "meta", "path", "photo.jpg", "content", "v2"));
		assertEquals(facts, metadataOf("meta", "photo.jpg"));
		run("v/ops/file/move", Maps.of("from", "dlfs/meta/photo.jpg", "to", "dlfs/meta/renamed.jpg"));
		assertEquals(facts, metadataOf("meta", "renamed.jpg"));
		assertEquals(facts, RT.getIn(run("v/ops/file/stat",
			Maps.of("path", "dlfs/meta/renamed.jpg")), "metadata"));

		// A move to another drive takes it along too, and back again
		run("v/ops/dlfs/create-drive", Maps.of("name", "meta-away"));
		run("v/ops/file/move", Maps.of("from", "dlfs/meta/renamed.jpg", "to", "dlfs/meta-away/away.jpg"));
		assertEquals(facts, metadataOf("meta-away", "away.jpg"));
		assertFalse(RT.bool(RT.getIn(run("v/ops/dlfs/stat",
			Maps.of("drive", "meta", "path", "renamed.jpg")), "exists")));
		run("v/ops/file/move", Maps.of("from", "dlfs/meta-away/away.jpg", "to", "dlfs/meta/renamed.jpg"));
		assertEquals(facts, metadataOf("meta", "renamed.jpg"));

		// Null clears it, as it arrives in a JSON request
		run("v/ops/dlfs/set-metadata", JSON.parseJSON5(
			"{\"drive\": \"meta\", \"path\": \"renamed.jpg\", \"metadata\": null}"));
		assertNull(metadataOf("meta", "renamed.jpg"));

		// Deleting the file removes it: a file created again at the path has none
		run("v/ops/file/set-metadata", Maps.of("path", "dlfs/meta/renamed.jpg", "metadata", facts));
		assertEquals(facts, metadataOf("meta", "renamed.jpg"));
		run("v/ops/dlfs/delete", Maps.of("drive", "meta", "path", "renamed.jpg"));
		run("v/ops/dlfs/write", Maps.of("drive", "meta", "path", "renamed.jpg", "content", "v3"));
		assertNull(metadataOf("meta", "renamed.jpg"));

		// A directory carries metadata too, the drive's root included
		run("v/ops/dlfs/mkdir", Maps.of("drive", "meta", "path", "album"));
		run("v/ops/dlfs/set-metadata", Maps.of("drive", "meta", "path", "album", "metadata", "holiday"));
		assertEquals(Strings.create("holiday"), metadataOf("meta", "album"));
		run("v/ops/dlfs/set-metadata", Maps.of("drive", "meta", "path", "", "metadata", "root"));
		assertEquals(Strings.create("root"), metadataOf("meta", ""));
		assertEquals(Strings.create("holiday"), metadataOf("meta", "album"));
		assertTrue(driveNames().toString().contains("meta"));
	}

	@Test
	public void testSettingMetadataLeavesContentAndModifiedTime() throws Exception {
		// On a clock that moves, so an unchanged time shows something
		var time = DrivenClock.at(Instant.now());
		CoviaApplication application = TestEngine.application(time);
		Engine isolated = application.mount(AKeyPair.generate(),
			Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true))).start();
		try {
			Engine.addDemoAssets(isolated);
			var adapter = (DLFSAdapter) isolated.getAdapter("dlfs");
			RequestContext alice = RequestContext.of(ALICE_DID);
			var drive = writableDrive(adapter, "times");
			Files.writeString(drive.getPath("/photo.jpg"), "bytes");
			long written = Files.getLastModifiedTime(drive.getPath("/photo.jpg")).toMillis();
			time.advance(1000);

			isolated.jobs().callOperation("v/ops/dlfs/set-metadata",
				Maps.of("drive", "times", "path", "photo.jpg", "metadata", "facts"), alice).awaitResult(5000);
			assertEquals(Strings.create("facts"),
				DLFSNode.getMetadata(drive.getNode(drive.getPath("/photo.jpg"))));
			assertEquals(written, Files.getLastModifiedTime(drive.getPath("/photo.jpg")).toMillis());
			assertEquals("bytes", Files.readString(drive.getPath("/photo.jpg")));

			// The drive transaction signs the owner's drives as any write does
			@SuppressWarnings("unchecked")
			var owners = (AMap<ACell, ACell>) application.value().get(Covia.DLFS);
			var signed = (SignedData<?>) owners.entryAt(0).getValue();
			assertTrue(signed.checkSignature());
		} finally { isolated.close(); }
	}

	@Test
	public void testSettingMetadataIsAWriteToAnExistingEntry() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "meta-checks"));
		run("v/ops/dlfs/write", Maps.of("drive", "meta-checks", "path", "a.txt", "content", "a"));

		// A reader sees metadata but cannot set it
		RequestContext reader = RequestContext.ofAgent(ALICE_DID, Strings.create("reader"))
			.withCaps(Vectors.of(Capability.create(Strings.create("dlfs/"), Capability.CRUD_READ)));
		assertFalse(failure("v/ops/dlfs/set-metadata",
			Maps.of("drive", "meta-checks", "path", "a.txt", "metadata", "x"), reader).isBlank());
		assertNull(metadataOf("meta-checks", "a.txt"));

		// It sets metadata on an entry that exists, and creates none
		RequestContext alice = RequestContext.of(ALICE_DID);
		assertFalse(failure("v/ops/dlfs/set-metadata",
			Maps.of("drive", "meta-checks", "path", "nope.txt", "metadata", "x"), alice).isBlank());
		assertFalse(RT.bool(RT.getIn(run("v/ops/dlfs/stat",
			Maps.of("drive", "meta-checks", "path", "nope.txt")), "exists")));

		// The input names the value, null included
		assertTrue(failure("v/ops/dlfs/set-metadata",
			Maps.of("drive", "meta-checks", "path", "a.txt"), alice)
			.contains(DLFSAdapter.METADATA_REQUIRED));

		// A host file keeps no metadata
		TestEngine.writeTempFile("meta-checks/host.txt", "host");
		assertTrue(failure("v/ops/file/set-metadata",
			Maps.of("root", "tmp", "path", "meta-checks/host.txt", "metadata", "x"), engine.venueContext())
			.contains(DLFSAdapter.NO_METADATA));
	}

	@Test
	public void testMkdirParents() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-mkdir-p"));

		// Without parents, intermediate must exist — direct creation fails.
		assertThrows(Exception.class, () -> run("v/ops/dlfs/mkdir",
			Maps.of("drive", "test-mkdir-p", "path", "a/b/c")));

		// With parents=true, builds the chain.
		ACell result = run("v/ops/dlfs/mkdir",
			Maps.of("drive", "test-mkdir-p", "path", "a/b/c", "parents", true));
		assertTrue(RT.bool(RT.getIn(result, "created")));

		// Idempotent: calling again on existing directory is harmless.
		ACell again = run("v/ops/dlfs/mkdir",
			Maps.of("drive", "test-mkdir-p", "path", "a/b/c", "parents", true));
		assertFalse(RT.bool(RT.getIn(again, "created")));
	}

	@Test
	public void testDeleteRecursive() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-rmrf"));
		run("v/ops/dlfs/mkdir",
			Maps.of("drive", "test-rmrf", "path", "tree", "parents", true));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-rmrf", "path", "tree/a.txt", "content", "A"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-rmrf", "path", "tree/b.txt", "content", "B"));

		// Recursive delete removes the populated directory.
		ACell result = run("v/ops/dlfs/delete",
			Maps.of("drive", "test-rmrf", "path", "tree", "recursive", true));
		assertTrue(RT.bool(RT.getIn(result, "deleted")));
		assertTrue(RT.bool(RT.getIn(result, "existed")));

		// And the tree is gone.
		ACell stat = run("v/ops/dlfs/stat",
			Maps.of("drive", "test-rmrf", "path", "tree"));
		assertFalse(RT.bool(RT.getIn(stat, "exists")));
	}

	@Test
	public void testDeleteMissingIsIdempotent() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-del-missing"));
		ACell result = run("v/ops/dlfs/delete",
			Maps.of("drive", "test-del-missing", "path", "nope.txt"));
		assertFalse(RT.bool(RT.getIn(result, "deleted")));
		assertFalse(RT.bool(RT.getIn(result, "existed")));
	}

	@Test
	public void testTreeBasic() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-tree"));
		run("v/ops/dlfs/mkdir",
			Maps.of("drive", "test-tree", "path", "/area/sub", "parents", true));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-tree", "path", "/area/a.txt", "content", "A"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-tree", "path", "/area/sub/inner.txt", "content", "BB"));

		ACell out = run("v/ops/dlfs/tree",
			Maps.of("drive", "test-tree", "path", "/area"));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();
		// Names only, sorted, dirs end with /
		assertEquals("a.txt\nsub/\n\tinner.txt\n", tree);
		assertFalse(RT.bool(RT.getIn(out, "truncated")));
	}

	@Test
	public void testTreeWithSizeInfo() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-tree-info"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-tree-info", "path", "/short.txt", "content", "hi"));

		ACell out = run("v/ops/dlfs/tree",
			Maps.of("drive", "test-tree-info", "info", "size"));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();
		assertTrue(tree.contains("short.txt (2 B)"), "expected size: " + tree);
	}

	@Test
	public void testListIncludesModified() {
		run("v/ops/dlfs/create-drive", Maps.of("name", "test-mtime"));
		run("v/ops/dlfs/write",
			Maps.of("drive", "test-mtime", "path", "a.txt", "content", "x"));
		ACell list = run("v/ops/dlfs/list", Maps.of("drive", "test-mtime"));
		AVector<?> entries = RT.ensureVector(RT.getIn(list, "entries"));
		assertEquals(1, entries.count());
		assertNotNull(RT.getIn(entries.get(0), "modified"));
	}

	// ========== DLFS as reference-addressed content storage (ContentProvider) ==========

	@Test
	public void testAssetContentServesDlfsPath() {
		// asset:content resolves a DID-scoped DLFS path — DLFS is an alternative
		// content storage mechanism behind the same op, not a special case.
		byte[] bytes = new byte[] {(byte)0x89, 0x50, 0x4E, 0x47, 42};
		run("v/ops/dlfs/create-drive", Maps.of("name", "cp"));
		run("v/ops/dlfs/write", Maps.of("drive", "cp", "path", "pic.png",
			"bytes", java.util.Base64.getEncoder().encodeToString(bytes)));

		ACell r = run("v/ops/asset/content", Maps.of("ref", "dlfs/cp/pic.png"));
		assertEquals(convex.core.data.prim.CVMBool.TRUE, RT.getIn(r, "exists"));
		assertEquals("dlfs/cp/pic.png", RT.getIn(r, "ref").toString());
		assertEquals("image/png", RT.getIn(r, "contentType").toString());
		var value = RT.getIn(r, "value");
		assertTrue(value instanceof convex.core.data.ABlob, "content should be a Blob");
		assertArrayEquals(bytes, ((convex.core.data.ABlob) value).getBytes());
	}

	@Test
	public void testDlfsWriteFromPlainContentAsset() {
		// Regression: dlfs:write asset: refs previously resolved via resolveAsset,
		// which only recognises operation-shaped assets — a PLAIN content asset
		// failed "Asset not found". The unified Engine.resolveContent fixes it.
		byte[] bytes = "plain content asset".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		ACell stored = run("v/ops/asset/store", Maps.of(
			"metadata", Maps.of("name", "doc", "contentType", "text/plain"),
			"content", convex.core.data.Strings.create(
				"0x" + convex.core.data.Blob.wrap(bytes).toHexString())));
		String id = RT.ensureString(RT.getIn(stored, "id")).toString();

		run("v/ops/dlfs/create-drive", Maps.of("name", "docs2"));
		run("v/ops/dlfs/write", Maps.of("drive", "docs2", "path", "copy.txt", "asset", id));

		ACell read = run("v/ops/dlfs/read", Maps.of("drive", "docs2", "path", "copy.txt"));
		assertEquals("plain content asset", RT.getIn(read, "content").toString());
	}

	@Test
	public void testDlfsWriteFromAnotherDlfsPath() {
		// dlfs-to-dlfs copy: the asset: ref accepts a DLFS path too.
		run("v/ops/dlfs/create-drive", Maps.of("name", "src"));
		run("v/ops/dlfs/create-drive", Maps.of("name", "dst"));
		run("v/ops/dlfs/write", Maps.of("drive", "src", "path", "a.txt", "content", "across drives"));
		run("v/ops/dlfs/write", Maps.of(
			"drive", "dst", "path", "b.txt", "contentRef", "dlfs/src/a.txt"));
		ACell read = run("v/ops/dlfs/read", Maps.of("drive", "dst", "path", "b.txt"));
		assertEquals("across drives", RT.getIn(read, "content").toString());
	}

	@Test
	public void testAWriteThatFailsPartWayChangesNothing() throws Exception {
		run("v/ops/dlfs/create-drive", Maps.of("name", "whole"));
		run("v/ops/dlfs/write", Maps.of("drive", "whole", "path", "a.txt", "content", "old"));
		RequestContext alice = RequestContext.of(ALICE_DID);
		AString drive = ALICE_DID.append("/dlfs/whole/");

		// The source fails after part of the new content has arrived
		assertThrows(java.io.IOException.class, () ->
			engine.putContent(drive.append("a.txt"), failingAfter("new"), null, alice));
		assertEquals("old", RT.getIn(run("v/ops/dlfs/read",
			Maps.of("drive", "whole", "path", "a.txt")), "content").toString());
		assertThrows(java.io.IOException.class, () ->
			engine.createContent(drive.append("b.txt"), failingAfter("new"), null, alice));
		assertFalse(RT.bool(RT.getIn(run("v/ops/dlfs/stat",
			Maps.of("drive", "whole", "path", "b.txt")), "exists")));

		// A write where a directory is leaves the directory as it is
		run("v/ops/dlfs/mkdir", Maps.of("drive", "whole", "path", "dir"));
		assertFalse(failure("v/ops/dlfs/write",
			Maps.of("drive", "whole", "path", "dir", "content", "x"), alice).isBlank());
		assertEquals("directory", RT.getIn(run("v/ops/dlfs/stat",
			Maps.of("drive", "whole", "path", "dir")), "type").toString());
	}

	/** Content that fails after {@code text}, as an upload cut off part-way does. */
	private static java.io.InputStream failingAfter(String text) {
		return new java.io.SequenceInputStream(
			new java.io.ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
			new java.io.InputStream() {
				@Override public int read() throws java.io.IOException {
					throw new java.io.IOException("The source failed");
				}
			});
	}

	@Test
	public void didContentReferencesDecodeNamesBeforeAccessChecks() throws Exception {
		var ctx = covia.venue.RequestContext.of(ALICE_DID);
		run("v/ops/dlfs/create-drive", Maps.of("name", "names"));
		String name = "Lab report+日本語(1).txt";
		String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
		var ref = convex.core.data.Strings.create(ALICE_DID + "/dlfs/names/" + encoded);
		assertTrue(engine.createContent(ref, new java.io.ByteArrayInputStream(new byte[] {42}), null, ctx));
		assertArrayEquals(new byte[] {42}, engine.resolveContent(ref, ctx).content().getBlob().getBytes());
		// A path operation must see the original name, not its percent-encoded URL spelling.
		ACell read = run("v/ops/dlfs/read", Maps.of("drive", "names", "path", name));
		assertEquals("*", RT.getIn(read, "content").toString());
		assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> engine.createContent(ref,
			new java.io.ByteArrayInputStream(new byte[] {9}), null, ctx));
		assertThrows(InvalidInputException.class, () -> engine.resolveContent(
			convex.core.data.Strings.create(ALICE_DID + "/dlfs/names/%2e%2e/escape"), ctx));
		var scoped = ctx.withCaps(convex.core.data.Vectors.of(convex.auth.ucan.Capability.create(
			convex.core.data.Strings.create("dlfs/names/" + name), convex.auth.ucan.Capability.CRUD_READ)));
		assertArrayEquals(new byte[] {42}, engine.resolveContent(ref, scoped).content().getBlob().getBytes());
		assertThrows(RuntimeException.class, () -> engine.resolveContent(
			convex.core.data.Strings.create(ALICE_DID + "/dlfs/names/allowed/%2e%2e/other.txt"), scoped));
	}

	@Test
	public void testEnginePutContentToDlfsPath() throws Exception {
		// The write half of reference-addressed content: Engine.putContent routes
		// to the DLFS provider for drive paths.
		run("v/ops/dlfs/create-drive", Maps.of("name", "put"));
		byte[] bytes = "put via engine".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		boolean handled = engine.putContent(
			convex.core.data.Strings.create("dlfs/put/x.txt"),
			new java.io.ByteArrayInputStream(bytes), "text/plain",
			covia.venue.RequestContext.of(ALICE_DID));
		assertTrue(handled, "DLFS provider should handle a drive path");
		ACell read = run("v/ops/dlfs/read", Maps.of("drive", "put", "path", "x.txt"));
		assertEquals("put via engine", RT.getIn(read, "content").toString());

		// Non-provider refs are not handled (CAS put stays hash-keyed).
		assertFalse(engine.putContent(convex.core.data.Strings.create("w/not/dlfs"),
			new java.io.ByteArrayInputStream(bytes), null,
			covia.venue.RequestContext.of(ALICE_DID)));
	}

	@Test
	public void streamedDraftPersistsBeforeCommitAndResolvedContentKeepsItsVersion() throws Exception {
		RequestContext ctx = RequestContext.of(ALICE_DID);
		engine.getVenueState().users().ensure(ALICE_DID);
		AString ref = Strings.create("dlfs/large/upload.bin");
		byte[] chunk = new byte[4096];
		java.util.concurrent.ThreadLocalRandom.current().nextBytes(chunk);
		var hash = Blob.wrap(chunk).getHash();
		assertNull(engine.application().host().store().refForHash(hash));
		engine.transact(ctx, tx -> {
			var upload = tx.drive("large").resolve("upload.bin");
			try (var out = upload.newWriter(DLFSCondition.ABSENT)) {
				for (int i = 0; i < 512; i++) out.write(chunk);
				assertNotNull(engine.application().host().store().refForHash(hash),
					"complete chunks have reached Etch while the file is still private");
				assertNull(upload.entry());
				out.write(42);
				out.commit();
			}
			assertEquals(2_097_153, tx.existingDrive("large").resolve("upload.bin").size());
			return null;
		});
		var previous = engine.resolveContent(ref, ctx).content();
		assertTrue(engine.putContent(ref, new java.io.ByteArrayInputStream(new byte[] {7}), null, ctx));
		assertEquals(1, engine.resolveContent(ref, ctx).content().getSize());
		assertEquals(2_097_153, previous.getSize());
		assertFalse(previous.getBlob().getRef(0).isDirect());
		try (var in = previous.getInputStream()) {
			for (int i = 0; i < 512; i++) assertArrayEquals(chunk, in.readNBytes(chunk.length));
			assertEquals(42, in.read());
			assertEquals(-1, in.read());
		}
	}

	@Test
	public void testAssetWithLiveDlfsContent() {
		// An asset whose metadata declares content: {dlfs: <path>} WITHOUT a
		// sha256 is a LIVE binding — content is whatever the file currently
		// holds. The asset identity covers the pointer, not the bytes.
		run("v/ops/dlfs/create-drive", Maps.of("name", "live"));
		run("v/ops/dlfs/write", Maps.of("drive", "live", "path", "doc.txt", "content", "version one"));
		ACell stored = run("v/ops/asset/store", Maps.of("metadata", Maps.of(
			"name", "current doc", "contentType", "text/plain",
			"content", Maps.of("dlfs", "dlfs/live/doc.txt"))));
		String id = RT.ensureString(RT.getIn(stored, "id")).toString();

		ACell r1 = run("v/ops/asset/content", Maps.of("id", id));
		assertEquals("version one", new String(
			((convex.core.data.ABlob) RT.getIn(r1, "value")).getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));

		// The file changes — the SAME asset serves the new content.
		run("v/ops/dlfs/write", Maps.of("drive", "live", "path", "doc.txt", "content", "version two"));
		ACell r2 = run("v/ops/asset/content", Maps.of("id", id));
		assertEquals("version two", new String(
			((convex.core.data.ABlob) RT.getIn(r2, "value")).getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));
	}

	@Test
	public void testAssetWithPinnedDlfsContentDetectsDrift() {
		// With content: {dlfs, sha256} the asset is PINNED: bytes are verified on
		// fetch, and drift after minting fails loudly — never silently-different
		// content.
		byte[] original = "pinned bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		String sha = convex.core.crypto.Hashing.sha256(original).toHexString();
		run("v/ops/dlfs/create-drive", Maps.of("name", "pin2"));
		run("v/ops/dlfs/write", Maps.of("drive", "pin2", "path", "doc.txt", "content", "pinned bytes"));
		ACell stored = run("v/ops/asset/store", Maps.of("metadata", Maps.of(
			"name", "pinned doc", "contentType", "text/plain",
			"content", Maps.of("dlfs", "dlfs/pin2/doc.txt", "sha256", sha))));
		String id = RT.ensureString(RT.getIn(stored, "id")).toString();

		// Matching content serves fine.
		ACell ok = run("v/ops/asset/content", Maps.of("id", id));
		assertEquals("pinned bytes", new String(
			((convex.core.data.ABlob) RT.getIn(ok, "value")).getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));

		// The file drifts — fetching through the asset now fails loudly.
		run("v/ops/dlfs/write", Maps.of("drive", "pin2", "path", "doc.txt", "content", "tampered"));
		Exception e = assertThrows(Exception.class,
			() -> run("v/ops/asset/content", Maps.of("id", id)));
		StringBuilder chain = new StringBuilder();
		for (Throwable c = e; c != null; c = c.getCause()) chain.append(c.getMessage()).append(" | ");
		assertTrue(chain.toString().contains("hash mismatch"),
			"drift must be a loud hash-mismatch error, got: " + chain);
	}
}
