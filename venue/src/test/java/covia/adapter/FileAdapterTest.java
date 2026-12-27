package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.exception.ConfigurationException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.Config;
import covia.venue.RequestContext;
import covia.venue.TestEngine;

public class FileAdapterTest {

	@TempDir static Path workspace;
	@TempDir static Path readonly;
	@TempDir static Path other;

	private static Engine engine;
	/** A root over DLFS for each test that does not depend on the list of roots. */
	private static Engine dlfsRoots;
	private static final String DID = "did:key:z6Mk-test-FileAdapterTest";

	@BeforeAll
	static void setup() {
		engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of(
				"roots", Maps.of(
					"work", workspace.toAbsolutePath().toString(),
					"other", other.toAbsolutePath().toString(),
					"ro", Maps.of(
						"path", readonly.toAbsolutePath().toString(),
						"readOnly", true
					)
				)
			)
		));
		Engine.addDemoAssets(engine);
		dlfsRoots = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
				"docs", Maps.of("dlfs", "docs-drive"),
				"reports", Maps.of("dlfs", "work", "subpath", "out/reports"),
				"filed", Maps.of("dlfs", "work", "subpath", "filed"),
				"private", Maps.of("dlfs", "private-drive"),
				"shared", Maps.of("dlfs", "ro-drive", "subpath", "docs", "readOnly", true)
			))
		));
		Engine.addDemoAssets(dlfsRoots);
	}

	@AfterAll
	static void teardown() throws IOException {
		dlfsRoots.close();
		try {
			engine.close();
		} finally {
			// TempDir cleans the directories themselves, but files inside the
			// readonly root may have been left behind (it's only logically RO).
			try (Stream<Path> walk = Files.walk(workspace)) {
				walk.sorted(Comparator.reverseOrder())
					.filter(p -> !p.equals(workspace))
					.forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
			}
		}
	}

	private ACell run(String op, ACell input) {
		Job job = engine.jobs().callOperation(op, input, RequestContext.of(convex.core.data.Strings.create(DID)));
		ACell result = job.awaitResult(5000);
		if (job.getStatus() == Status.FAILED) {
			throw new AssertionError("Job failed: " + job.getErrorMessage());
		}
		return result;
	}

	private Job runRaw(String op, ACell input) {
		Job job = engine.jobs().callOperation(op, input, RequestContext.of(convex.core.data.Strings.create(DID)));
		try {
			job.awaitResult(5000);
		} catch (RuntimeException ignored) {
			// Negative tests inspect job.getStatus()/getErrorMessage() directly.
		}
		return job;
	}

	// =========================================================

	@Test
	public void testADriveBehindARootKeepsItsName() {
		// The root finds the drive by its configured name, in every user's space
		RequestContext user = RequestContext.of(TestEngine.uniqueDID("rename-root-drive"));
		dlfsRoots.jobs().callOperation("v/ops/dlfs/create-drive",
			Maps.of("drive", "private-drive"), user).awaitResult(5000);
		Job rename = dlfsRoots.jobs().callOperation("v/ops/dlfs/rename-drive",
			Maps.of("drive", "private-drive", "to", "mine"), user);
		assertThrows(RuntimeException.class, () -> rename.awaitResult(5000));
		assertTrue(rename.getErrorMessage().contains(DLFSAdapter.DRIVE_NAME_CONFIGURED), rename.getErrorMessage());
	}

	@Test
	public void testRootDescriptionInRoots() {
		// Build an isolated engine with description on one root.
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
				"docs", Maps.of(
					"path", workspace.toAbsolutePath().toString(),
					"description", "Project documentation root")
			))
		));
		Engine.addDemoAssets(eng);
		try {
			Job rootsJob = eng.jobs().callOperation(
				"v/ops/file/roots", Maps.empty(),
				RequestContext.of(convex.core.data.Strings.create(DID)));
			rootsJob.awaitResult(2000);
			assertEquals(Status.COMPLETE, rootsJob.getStatus());

			AVector<?> rootsList = RT.ensureVector(RT.getIn(rootsJob.getOutput(), "roots"));
			assertEquals(1, rootsList.count());
			assertEquals("Project documentation root",
				RT.ensureString(RT.getIn(rootsList.get(0), "description")).toString());
		} finally {
			eng.close();
		}
	}

	@Test
	public void testRootDescriptionAbsentWhenNotConfigured() {
		// The 'work' root in the shared engine has no description.
		ACell result = run("v/ops/file/roots", Maps.empty());
		AVector<?> rs = RT.ensureVector(RT.getIn(result, "roots"));
		for (long i = 0; i < rs.count(); i++) {
			assertNull((Object) RT.getIn(rs.get(i), "description"),
				"description should be absent when not configured");
		}
	}

	@Test
	public void testRoots() {
		ACell result = run("v/ops/file/roots", Maps.empty());
		AVector<?> roots = RT.ensureVector(RT.getIn(result, "roots"));
		assertNotNull(roots);
		assertEquals(3, roots.count());
		String dump = roots.toString();
		assertTrue(dump.contains("work"));
		assertTrue(dump.contains("other"));
		assertTrue(dump.contains("ro"));
	}

	@Test
	public void testWriteAndRead() throws IOException {
		ACell write = run("v/ops/file/write", Maps.of(
			"root", "work",
			"path", "hello.txt",
			"content", "hello world"
		));
		assertEquals(11L, RT.ensureLong(RT.getIn(write, "written")).longValue());
		assertTrue(RT.bool(RT.getIn(write, "created")));

		// File is on disk
		Path file = workspace.resolve("hello.txt");
		assertTrue(Files.exists(file));
		assertEquals("hello world", Files.readString(file));

		// Read it back through the adapter
		ACell read = run("v/ops/file/read", Maps.of(
			"root", "work",
			"path", "hello.txt"
		));
		assertEquals("hello world", RT.ensureString(RT.getIn(read, "content")).toString());
		assertEquals("utf-8", RT.ensureString(RT.getIn(read, "encoding")).toString());
		assertEquals(11L, RT.ensureLong(RT.getIn(read, "size")).longValue());
	}

	@Test
	public void testCreateUsesAssetContentDescriptorAndNeverReplaces() throws IOException {
		byte[] bytes = "descriptor bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		String sha = convex.core.crypto.Hashing.sha256(bytes).toHexString();
		AMap<AString, ACell> descriptor = Maps.of(
			"inline", "descriptor bytes",
			"sha256", sha,
			"contentType", "text/plain",
			"fileName", "descriptor-create.txt");

		ACell created = run("v/ops/file/create", Maps.of(
			"root", "work", "content", descriptor));
		assertTrue(RT.bool(RT.getIn(created, "created")));
		assertEquals("file://work/descriptor-create.txt",
			RT.ensureString(RT.getIn(created, "ref")).toString());
		assertEquals("text/plain", RT.getIn(created, "contentType").toString());
		assertEquals("descriptor bytes",
			Files.readString(workspace.resolve("descriptor-create.txt")));

		Job duplicate = runRaw("v/ops/file/create", Maps.of(
			"root", "work",
			"path", "descriptor-create.txt",
			"content", Maps.of("inline", "replacement")));
		assertEquals(Status.FAILED, duplicate.getStatus());
		assertEquals("descriptor bytes",
			Files.readString(workspace.resolve("descriptor-create.txt")));
	}

	@Test
	public void testCreateEmptyFileWithoutContent() throws IOException {
		ACell created = run("v/ops/file/create", Maps.of(
			"root", "work", "path", "empty-create.bin"));
		assertTrue(RT.bool(RT.getIn(created, "created")));
		assertEquals(0L, RT.ensureLong(RT.getIn(created, "written")).longValue());
		assertEquals(0L, Files.size(workspace.resolve("empty-create.bin")));
	}

	@Test
	public void testAssetMetadataAndCreateShareGenericContentRef() throws IOException {
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "descriptor-ref-source.txt", "content", "from ref"));
		ACell asset = run("v/ops/asset/store", Maps.of(
			"metadata", Maps.of(
				"name", "referenced file",
				"content", Maps.of(
					"ref", "file://work/descriptor-ref-source.txt",
					"contentType", "text/plain"))));
		AString assetRef = RT.ensureString(RT.getIn(asset, "ref"));

		ACell served = run("v/ops/asset/content", Maps.of("ref", assetRef));
		assertEquals("from ref", new String(
			((convex.core.data.ABlob) RT.getIn(served, "value")).getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));

		run("v/ops/file/create", Maps.of(
			"root", "work",
			"path", "descriptor-ref-copy.txt",
			"content", Maps.of("ref", assetRef)));
		assertEquals("from ref",
			Files.readString(workspace.resolve("descriptor-ref-copy.txt")));
	}

	@Test
	public void testFileReferenceWorksAcrossResolverAndOperations() throws Exception {
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "content-ref-source.txt", "content", "shared bytes"));
		AString ref = Strings.create("file://work/content-ref-source.txt");
		RequestContext ctx = RequestContext.of(Strings.create(DID));

		var resolved = engine.resolveContent(ref, ctx);
		assertNotNull(resolved);
		assertEquals("shared bytes", new String(resolved.content().getBlob().getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));
		assertEquals("text/plain", resolved.contentType());

		ACell content = run("v/ops/asset/content", Maps.of("ref", ref));
		assertTrue(RT.bool(RT.getIn(content, "exists")));
		assertEquals(ref, RT.getIn(content, "ref"));
		assertEquals("text/plain", RT.getIn(content, "contentType").toString());
		assertEquals("shared bytes", new String(
			((convex.core.data.ABlob) RT.getIn(content, "value")).getBytes(),
			java.nio.charset.StandardCharsets.UTF_8));

		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "content-ref-copy.txt", "contentRef", ref));
		assertEquals("shared bytes", Files.readString(workspace.resolve("content-ref-copy.txt")));
	}

	@Test
	public void testEnginePutContentToFileReference() throws Exception {
		byte[] bytes = "provider write".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		boolean handled = engine.putContent(
			Strings.create("file://work/provider-write.txt"),
			new java.io.ByteArrayInputStream(bytes), "text/plain",
			RequestContext.of(Strings.create(DID)));
		assertTrue(handled);
		assertEquals("provider write", Files.readString(workspace.resolve("provider-write.txt")));
	}

	@Test
	public void testAppend() throws IOException {
		run("v/ops/file/write", Maps.of("root", "work", "path", "log.txt", "content", "line1\n"));
		ACell appended = run("v/ops/file/append", Maps.of(
			"root", "work", "path", "log.txt", "content", "line2\n"
		));
		assertEquals(6L, RT.ensureLong(RT.getIn(appended, "appended")).longValue());
		assertFalse(RT.bool(RT.getIn(appended, "created")));
		assertEquals("line1\nline2\n", Files.readString(workspace.resolve("log.txt")));
	}

	@Test
	public void testBytesRoundTrip() {
		// Bytes that contain a NUL — auto mode should pick base64
		String b64 = java.util.Base64.getEncoder().encodeToString(new byte[]{0x00, 0x01, 0x02, 0x03});
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "bin.dat", "bytes", b64
		));
		ACell read = run("v/ops/file/read", Maps.of(
			"root", "work", "path", "bin.dat"
		));
		assertEquals("base64", RT.ensureString(RT.getIn(read, "encoding")).toString());
		assertEquals(b64, RT.ensureString(RT.getIn(read, "content")).toString());
	}

	@Test
	public void testMkdirAndList() throws IOException {
		run("v/ops/file/mkdir", Maps.of("root", "work", "path", "sub/nested", "parents", true));
		assertTrue(Files.isDirectory(workspace.resolve("sub/nested")));

		run("v/ops/file/write", Maps.of("root", "work", "path", "sub/a.txt", "content", "A"));
		run("v/ops/file/write", Maps.of("root", "work", "path", "sub/b.txt", "content", "BB"));

		ACell list = run("v/ops/file/list", Maps.of("root", "work", "path", "sub"));
		AVector<?> entries = RT.ensureVector(RT.getIn(list, "entries"));
		assertNotNull(entries);
		// 3 entries: a.txt, b.txt, nested/
		assertEquals(3, entries.count());
	}

	@Test
	public void testTreeBasic() throws IOException {
		// Build a small tree under work/, then walk it.
		run("v/ops/file/mkdir", Maps.of("root", "work", "path", "tree-basic/sub", "parents", true));
		run("v/ops/file/write", Maps.of("root", "work", "path", "tree-basic/a.txt", "content", "A"));
		run("v/ops/file/write", Maps.of("root", "work", "path", "tree-basic/sub/inner.txt", "content", "BB"));

		ACell out = run("v/ops/file/tree",
			Maps.of("root", "work", "path", "tree-basic"));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();

		// Names only (no info), sorted alphabetically, dirs end with /,
		// files plain, sub-dir contents tab-indented.
		assertEquals("a.txt\nsub/\n\tinner.txt\n", tree);
		assertFalse(RT.bool(RT.getIn(out, "truncated")));
	}

	@Test
	public void testTreeWithSizeInfo() throws IOException {
		run("v/ops/file/mkdir", Maps.of("root", "work", "path", "tree-info", "parents", true));
		run("v/ops/file/write", Maps.of("root", "work", "path", "tree-info/short.txt", "content", "hi"));

		ACell out = run("v/ops/file/tree",
			Maps.of("root", "work", "path", "tree-info", "info", "size"));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();
		assertTrue(tree.contains("short.txt (2 B)"),
			"expected size annotation, got: " + tree);
	}

	@Test
	public void testTreeMaxDepthStopsDescent() throws IOException {
		run("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "tree-deep/a/b/c", "parents", true));
		run("v/ops/file/write",
			Maps.of("root", "work", "path", "tree-deep/a/b/c/buried.txt", "content", "x"));

		// maxDepth=2 → see a/, a/b/ — but not a/b/c/buried.txt
		ACell out = run("v/ops/file/tree",
			Maps.of("root", "work", "path", "tree-deep", "maxDepth", 2L));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();
		assertTrue(tree.contains("a/"));
		assertTrue(tree.contains("\tb/"));
		assertFalse(tree.contains("buried.txt"),
			"depth=2 should stop before buried.txt: " + tree);
	}

	@Test
	public void testTreeMaxEntriesTruncates() throws IOException {
		run("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "tree-trunc", "parents", true));
		// Create more files than the cap allows
		for (int i = 0; i < 6; i++) {
			run("v/ops/file/write",
				Maps.of("root", "work", "path", "tree-trunc/f" + i + ".txt", "content", "x"));
		}

		ACell out = run("v/ops/file/tree",
			Maps.of("root", "work", "path", "tree-trunc", "maxEntries", 3L));
		assertTrue(RT.bool(RT.getIn(out, "truncated")));
		String tree = RT.ensureString(RT.getIn(out, "tree")).toString();
		// Exactly 3 entries should appear (the first 3 alphabetically)
		long lines = tree.lines().count();
		assertEquals(3, lines, "expected 3 entries, got: " + tree);
	}

	@Test
	public void testTreeRejectsNonDirectory() {
		// Write a file then try to tree it
		run("v/ops/file/write",
			Maps.of("root", "work", "path", "not-a-dir.txt", "content", "x"));
		Job job = runRaw("v/ops/file/tree",
			Maps.of("root", "work", "path", "not-a-dir.txt"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testStatAndDelete() throws IOException {
		run("v/ops/file/write", Maps.of("root", "work", "path", "doomed.txt", "content", "x"));

		ACell stat = run("v/ops/file/stat", Maps.of("root", "work", "path", "doomed.txt"));
		assertTrue(RT.bool(RT.getIn(stat, "exists")));
		assertEquals("file", RT.ensureString(RT.getIn(stat, "type")).toString());

		ACell del = run("v/ops/file/delete", Maps.of("root", "work", "path", "doomed.txt"));
		assertTrue(RT.bool(RT.getIn(del, "deleted")));
		assertTrue(RT.bool(RT.getIn(del, "existed")));

		ACell stat2 = run("v/ops/file/stat", Maps.of("root", "work", "path", "doomed.txt"));
		assertFalse(RT.bool(RT.getIn(stat2, "exists")));
	}

	@Test
	public void testMoveUsesNativeFilesystemOperation() throws IOException {
		Files.createDirectories(workspace.resolve("move/from"));
		Files.createDirectories(workspace.resolve("move/to"));
		byte[] content = new byte[] {0, 1, 2, 3, 4};
		Files.write(workspace.resolve("move/from/report.bin"), content);

		ACell result = run("v/ops/file/move", Maps.of(
			"root", "work",
			"from", "move/from/report.bin",
			"to", "move/to/renamed.bin"));

		assertTrue(RT.bool(RT.getIn(result, "moved")));
		assertFalse(Files.exists(workspace.resolve("move/from/report.bin")));
		assertTrue(java.util.Arrays.equals(content,
			Files.readAllBytes(workspace.resolve("move/to/renamed.bin"))));
	}

	@Test
	public void testCopyUsesNativeFilesystemOperation() throws IOException {
		Files.createDirectories(workspace.resolve("copy/from"));
		Files.createDirectories(workspace.resolve("copy/to"));
		byte[] content = new byte[] {5, 6, 7, 8};
		Files.write(workspace.resolve("copy/from/scan.bin"), content);

		ACell result = run("v/ops/file/copy", Maps.of(
			"root", "work",
			"from", "copy/from/scan.bin",
			"to", "copy/to/scan-copy.bin"));

		assertTrue(RT.bool(RT.getIn(result, "copied")));
		assertTrue(java.util.Arrays.equals(content,
			Files.readAllBytes(workspace.resolve("copy/from/scan.bin"))));
		assertTrue(java.util.Arrays.equals(content,
			Files.readAllBytes(workspace.resolve("copy/to/scan-copy.bin"))));
	}

	@Test
	public void testMoveAcrossConfiguredRoots() throws IOException {
		Files.writeString(workspace.resolve("cross-root-source.txt"), "cross-root");

		ACell result = run("v/ops/file/move", Maps.of(
			"root", "work",
			"toRoot", "other",
			"from", "cross-root-source.txt",
			"to", "cross-root-target.txt"));

		assertTrue(RT.bool(RT.getIn(result, "moved")));
		assertEquals("file://work/cross-root-source.txt",
			RT.ensureString(RT.getIn(result, "from")).toString());
		assertEquals("file://other/cross-root-target.txt",
			RT.ensureString(RT.getIn(result, "to")).toString());
		assertFalse(Files.exists(workspace.resolve("cross-root-source.txt")));
		assertEquals("cross-root", Files.readString(other.resolve("cross-root-target.txt")));
	}

	@Test
	public void testQualifiedEndpointsAllowRootOmission() throws IOException {
		Files.writeString(workspace.resolve("qualified-source.txt"), "qualified");

		ACell result = run("v/ops/file/copy", Maps.of(
			"from", "file://work/qualified-source.txt",
			"to", "file://other/qualified-target.txt"));

		assertTrue(RT.bool(RT.getIn(result, "copied")));
		assertEquals("file://work/qualified-source.txt",
			RT.ensureString(RT.getIn(result, "from")).toString());
		assertEquals("file://other/qualified-target.txt",
			RT.ensureString(RT.getIn(result, "to")).toString());
		assertEquals("qualified", Files.readString(workspace.resolve("qualified-source.txt")));
		assertEquals("qualified", Files.readString(other.resolve("qualified-target.txt")));
	}

	@Test
	public void testQualifiedSourceDefaultsRelativeDestinationToSourceRoot() throws IOException {
		Files.writeString(workspace.resolve("qualified-default-source.txt"), "defaulted");

		run("v/ops/file/copy", Maps.of(
			"from", "file://work/qualified-default-source.txt",
			"to", "qualified-default-target.txt"));

		assertEquals("defaulted",
			Files.readString(workspace.resolve("qualified-default-target.txt")));
	}

	@Test
	public void testQualifiedEndpointRejectsConflictingExplicitRoot() throws IOException {
		Files.writeString(workspace.resolve("qualified-conflict.txt"), "conflict");
		Job job = runRaw("v/ops/file/copy", Maps.of(
			"root", "other",
			"from", "file://work/qualified-conflict.txt",
			"to", "target.txt"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
		assertFalse(Files.exists(other.resolve("target.txt")));
	}

	@Test
	public void testMoveAndCopyRefuseReplacement() throws IOException {
		Files.createDirectories(workspace.resolve("no-replace"));
		Path source = workspace.resolve("no-replace/source.txt");
		Path target = workspace.resolve("no-replace/target.txt");
		Files.writeString(source, "source");
		Files.writeString(target, "target");

		for (String operation : new String[] {"move", "copy"}) {
			Job job = runRaw("v/ops/file/" + operation, Maps.of(
				"root", "work",
				"from", "no-replace/source.txt",
				"to", "no-replace/target.txt"));
			assertEquals(Status.FAILED, job.getStatus(), operation);
			assertEquals("source", Files.readString(source), operation);
			assertEquals("target", Files.readString(target), operation);
		}
	}

	@Test
	public void testMoveAndCopyRejectReadOnlyRoot() throws IOException {
		Files.writeString(readonly.resolve("source.txt"), "source");
		for (String operation : new String[] {"move", "copy"}) {
			Job job = runRaw("v/ops/file/" + operation, Maps.of(
				"root", "ro", "from", "source.txt", "to", operation + ".txt"));
			assertEquals(Status.FAILED, job.getStatus(), operation);
			assertFalse(job.getErrorMessage().isBlank(), operation);
		}
	}

	@Test
	public void testCopyAllowsReadOnlySourceWithWritableDestination() throws IOException {
		Files.writeString(readonly.resolve("copy-source.txt"), "read-only source");
		ACell result = run("v/ops/file/copy", Maps.of(
			"root", "ro",
			"toRoot", "work",
			"from", "copy-source.txt",
			"to", "copy-from-read-only.txt"));
		assertTrue(RT.bool(RT.getIn(result, "copied")));
		assertEquals("read-only source", Files.readString(readonly.resolve("copy-source.txt")));
		assertEquals("read-only source", Files.readString(workspace.resolve("copy-from-read-only.txt")));
	}

	@Test
	public void testReadIncludesMime() throws IOException {
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "page.html", "content", "<h1>hi</h1>"));
		ACell read = run("v/ops/file/read",
			Maps.of("root", "work", "path", "page.html"));
		assertEquals("text/html", RT.ensureString(RT.getIn(read, "mime")).toString());
	}

	@Test
	public void testJsonMode() {
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "obj.json",
			"value", Maps.of("a", 1L, "b", "two")
		));
		ACell read = run("v/ops/file/read", Maps.of(
			"root", "work", "path", "obj.json", "mode", "json"
		));
		ACell value = RT.getIn(read, "value");
		assertNotNull(value);
		assertEquals(1L, RT.ensureLong(RT.getIn(value, "a")).longValue());
		assertEquals("two", RT.ensureString(RT.getIn(value, "b")).toString());
	}

	// =========================================================
	// Security

	@Test
	public void testRejectsUnknownRoot() {
		Job job = runRaw("v/ops/file/read", Maps.of("root", "nope", "path", "x"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testRejectsTraversal() {
		Job job = runRaw("v/ops/file/read", Maps.of("root", "work", "path", "../etc/passwd"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testRejectsAbsolutePath() {
		// On Windows this is C:/something; on POSIX it's /something. Both are
		// invalid as relative paths.
		String absolute = Path.of("/", "etc", "passwd").toAbsolutePath().toString();
		Job job = runRaw("v/ops/file/read", Maps.of("root", "work", "path", absolute));
		assertEquals(Status.FAILED, job.getStatus());
	}

	@Test
	public void testReadOnlyRoot() {
		Job job = runRaw("v/ops/file/write", Maps.of(
			"root", "ro", "path", "x.txt", "content", "nope"
		));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testRejectsDeepTraversal() {
		Job job = runRaw("v/ops/file/read",
			Maps.of("root", "work", "path", "a/b/../../../etc/passwd"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testRejectsBareParent() {
		Job job = runRaw("v/ops/file/list", Maps.of("root", "work", "path", ".."));
		assertEquals(Status.FAILED, job.getStatus());
	}

	@Test
	public void testAcceptsInternalTraversal() throws IOException {
		// "sub/../inside.txt" normalises to "inside.txt" inside the root —
		// should succeed, not be misclassified as escape.
		run("v/ops/file/mkdir", Maps.of("root", "work", "path", "subdir"));
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "subdir/../inside.txt", "content", "ok"));
		assertEquals("ok", Files.readString(workspace.resolve("inside.txt")));
	}

	@Test
	public void testRejectsNullByte() {
		Job job = runRaw("v/ops/file/read",
			Maps.of("root", "work", "path", "legit.txt ../etc/passwd"));
		assertEquals(Status.FAILED, job.getStatus());
		assertFalse(job.getErrorMessage().isBlank());
	}

	@Test
	public void testAcceptsLeadingSlash() throws IOException {
		// DLFS-compatible: "/foo.txt" is equivalent to "foo.txt" — leading
		// slashes are stripped and the path is treated as relative-to-root.
		run("v/ops/file/write", Maps.of(
			"root", "work", "path", "/leading.txt", "content", "ok"));
		assertEquals("ok", Files.readString(workspace.resolve("leading.txt")));

		ACell read = run("v/ops/file/read",
			Maps.of("root", "work", "path", "/leading.txt"));
		assertEquals("ok", RT.ensureString(RT.getIn(read, "content")).toString());
	}

	@Test
	public void testLeadingSlashStillRejectsTraversal() {
		// "/" prefix doesn't grant escape — "/../etc/passwd" still escapes after
		// the leading slash is stripped.
		Job job = runRaw("v/ops/file/read",
			Maps.of("root", "work", "path", "/../etc/passwd"));
		assertEquals(Status.FAILED, job.getStatus());
	}

	@Test
	public void testRejectsSymlinkEscape() throws IOException {
		// Plant a symlink inside the root pointing outside, then try to read it.
		// Skip on platforms where unprivileged symlink creation isn't allowed.
		Path outside = Files.createTempFile("file-adapter-outside-", ".txt");
		Files.writeString(outside, "secrets");
		Path link = workspace.resolve("escape-link");
		try {
			Files.createSymbolicLink(link, outside);
		} catch (Exception e) {
			// e.g. Windows without dev mode / admin
			Files.deleteIfExists(outside);
			return;
		}
		try {
			Job job = runRaw("v/ops/file/read", Maps.of("root", "work", "path", "escape-link"));
			assertEquals(Status.FAILED, job.getStatus());
			assertFalse(job.getErrorMessage().isBlank());
		} finally {
			Files.deleteIfExists(link);
			Files.deleteIfExists(outside);
		}
	}

	@Test
	public void testWritesDoNotFollowALink() throws IOException {
		// A link inside the root, at the path a write names
		Path real = Files.writeString(workspace.resolve("link-target.txt"), "kept");
		Path alias = workspace.resolve("link-alias.txt");
		try {
			link(alias, real);
			for (String op : new String[] {"v/ops/file/write", "v/ops/file/append"}) {
				Job job = runRaw(op, Maps.of("root", "work", "path", "link-alias.txt", "content", "x"));
				assertEquals(Status.FAILED, job.getStatus(), op);
				assertTrue(job.getErrorMessage().contains(FileOperations.WRITE_TO_LINK), job.getErrorMessage());
			}
			assertEquals("kept", Files.readString(real));
		} finally {
			Files.deleteIfExists(alias);
			Files.deleteIfExists(real);
		}
	}

	/** Makes a symbolic link, or skips the test where the platform will not. */
	static void link(Path link, Path target) throws IOException {
		try {
			Files.createSymbolicLink(link, target);
		} catch (IOException | UnsupportedOperationException e) {
			Assumptions.abort("Symbolic links are not available here: " + e.getMessage());
		}
	}

	@Test
	public void testReadOnlyAllowsReads() throws IOException {
		// Drop a file directly into the read-only root, then verify we can read it.
		Files.writeString(readonly.resolve("ok.txt"), "hi");
		ACell read = run("v/ops/file/read", Maps.of("root", "ro", "path", "ok.txt"));
		assertEquals("hi", RT.ensureString(RT.getIn(read, "content")).toString());
	}

	// =========================================================
	// Capability gating

	private static String capDenialOf(java.util.function.Supplier<Job> op) {
		Job j;
		try {
			j = op.get();
		} catch (RuntimeException e) {
			return e.getMessage(); // pre-Job (auth) failures still surface synchronously
		}
		// Capability denials now fail the Job at the adapter's enforcement point.
		try { j.awaitResult(5000); } catch (Exception ignored) {}
		return (j.getStatus() == Status.FAILED) ? String.valueOf(j.getErrorMessage()) : null;
	}

	@Test
	public void testCapsGateFileWrites() {
		// Caller has a UCAN-style cap restricting writes to file/work/cap-write/.
		// Writing inside that subtree succeeds; outside fails before the
		// adapter is even dispatched. JobManager throws synchronously on
		// cap denial (no Job is created).
		convex.core.data.AVector<convex.core.data.ACell> caps = convex.core.data.Vectors.of(
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/cap-write/"),
				convex.auth.ucan.Capability.CRUD_WRITE),
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/"),
				convex.auth.ucan.Capability.CRUD_READ)
		);
		RequestContext gated = RequestContext.of(
			convex.core.data.Strings.create(DID)).withCaps(caps);

		// Creating cap-write itself changes the root, outside the grant; the
		// uncapped owner creates it
		assertCapDenied("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "cap-write", "parents", true), gated);
		Job mkdirJob = engine.jobs().callOperation("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "cap-write", "parents", true),
			RequestContext.of(convex.core.data.Strings.create(DID)));
		mkdirJob.awaitResult(5000);
		assertEquals(Status.COMPLETE, mkdirJob.getStatus());

		// Write within scope — allowed
		Job okWrite = engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-write/ok.txt", "content", "ok"),
			gated);
		okWrite.awaitResult(5000);
		assertEquals(Status.COMPLETE, okWrite.getStatus());

		// Read anywhere in work — allowed (read cap covers all of file/work/)
		Job okRead = engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-write/ok.txt"),
			gated);
		okRead.awaitResult(5000);
		assertEquals(Status.COMPLETE, okRead.getStatus());

		// Write outside scope — denied (only have read on broader file/work/)
		String denied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-outside.txt", "content", "nope"),
			gated));
		assertNotNull(denied, "should have been denied");
		assertTrue(denied.contains("crud/write"),
			"expected capability denial, got: " + denied);

		// Different root entirely — denied
		String otherDenied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "ro", "path", "ok.txt"), gated));
		assertNotNull(otherDenied, "cross-root should have been denied");
		assertTrue(otherDenied.contains("crud/read"),
			"expected capability denial for cross-root, got: " + otherDenied);
	}

	@Test
	public void testCapsGateFileReads() {
		// Set up a file the test will try to read.
		RequestContext free = RequestContext.of(convex.core.data.Strings.create(DID));
		engine.jobs().callOperation("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "cap-read-area", "parents", true),
			free).awaitResult(5000);
		engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-read-area/secret.txt", "content", "shhh"),
			free).awaitResult(5000);
		engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-read-other.txt", "content", "off-limits"),
			free).awaitResult(5000);

		// (1) Caller with NO caps at all — every op denied, including reads.
		RequestContext noCaps = RequestContext.of(
			convex.core.data.Strings.create(DID))
			.withCaps(convex.core.data.Vectors.empty());
		String denied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-read-area/secret.txt"), noCaps));
		assertNotNull(denied, "read with empty caps must be denied");
		assertTrue(denied.contains("crud/read"),
			"denial should name the required ability: " + denied);

		// (2) Caller with caps for a different sub-path can't read the secret.
		convex.core.data.AVector<convex.core.data.ACell> wrongPathCaps = convex.core.data.Vectors.of(
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/elsewhere/"),
				convex.auth.ucan.Capability.CRUD_READ)
		);
		RequestContext wrongPath = RequestContext.of(
			convex.core.data.Strings.create(DID)).withCaps(wrongPathCaps);
		String wrongDenied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-read-area/secret.txt"), wrongPath));
		assertNotNull(wrongDenied, "read outside cap subtree must be denied");
		assertTrue(wrongDenied.contains("crud/read"));

		// (3) Caller with write-but-not-read caps can't read.
		convex.core.data.AVector<convex.core.data.ACell> writeOnly = convex.core.data.Vectors.of(
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/"),
				convex.auth.ucan.Capability.CRUD_WRITE)
		);
		RequestContext writeOnlyCtx = RequestContext.of(
			convex.core.data.Strings.create(DID)).withCaps(writeOnly);
		String writeOnlyDenied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-read-area/secret.txt"), writeOnlyCtx));
		assertNotNull(writeOnlyDenied, "write-only caps must NOT permit read");
		assertTrue(writeOnlyDenied.contains("crud/read"));

		// (4) Caller with the right read cap CAN read.
		convex.core.data.AVector<convex.core.data.ACell> readScoped = convex.core.data.Vectors.of(
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/cap-read-area/"),
				convex.auth.ucan.Capability.CRUD_READ)
		);
		RequestContext reader = RequestContext.of(
			convex.core.data.Strings.create(DID)).withCaps(readScoped);
		Job okRead = engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-read-area/secret.txt"), reader);
		okRead.awaitResult(5000);
		assertEquals(Status.COMPLETE, okRead.getStatus());
		assertEquals("shhh", RT.ensureString(RT.getIn(okRead.getOutput(), "content")).toString());

		// And the same reader can't escape its scope into the sibling file.
		String escapeDenied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "work", "path", "cap-read-other.txt"), reader));
		assertNotNull(escapeDenied, "scoped read cap must not cover siblings outside the granted subtree");
	}

	@Test
	public void testCapsGateFileDelete() {
		// crud (no /verb) covers read+write+delete. Verify delete works
		// inside scope and is denied outside.
		convex.core.data.AVector<convex.core.data.ACell> caps = convex.core.data.Vectors.of(
			convex.auth.ucan.Capability.create(
				convex.core.data.Strings.create("file://work/cap-del/"),
				convex.core.data.Strings.create("crud"))
		);
		RequestContext gated = RequestContext.of(
			convex.core.data.Strings.create(DID)).withCaps(caps);
		RequestContext free = RequestContext.of(convex.core.data.Strings.create(DID));

		// Set up files using an unconstrained ctx.
		engine.jobs().callOperation("v/ops/file/mkdir",
			Maps.of("root", "work", "path", "cap-del", "parents", true), free).awaitResult(5000);
		engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-del/doomed.txt", "content", "x"),
			free).awaitResult(5000);
		engine.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "work", "path", "cap-del-outside.txt", "content", "x"),
			free).awaitResult(5000);

		// Delete inside scope — allowed via crud
		Job okDelete = engine.jobs().callOperation("v/ops/file/delete",
			Maps.of("root", "work", "path", "cap-del/doomed.txt"), gated);
		okDelete.awaitResult(5000);
		assertEquals(Status.COMPLETE, okDelete.getStatus());

		// Delete outside scope — denied
		String denied = capDenialOf(() -> engine.jobs().callOperation("v/ops/file/delete",
			Maps.of("root", "work", "path", "cap-del-outside.txt"), gated));
		assertNotNull(denied, "delete outside scope should be denied");
		assertTrue(denied.contains("crud/delete"),
			"expected capability denial, got: " + denied);
	}

	@Test
	public void testMoveRequiresReadAndDeleteOnSourceAndWriteOnDestination() throws IOException {
		Files.createDirectories(workspace.resolve("cap-move/source"));
		Files.createDirectories(workspace.resolve("cap-move/target"));
		Files.writeString(workspace.resolve("cap-move/source/item.txt"), "item");

		RequestContext allowed = RequestContext.of(Strings.create(DID))
			.withCaps(Vectors.of(
				fileCap("cap-move/source/item.txt", Capability.CRUD_READ),
				fileCap("cap-move/source/item.txt", Capability.CRUD_DELETE),
				fileCap("cap-move/target/", Capability.CRUD_WRITE)));

		Job moved = engine.jobs().callOperation("v/ops/file/move", Maps.of(
			"root", "work",
			"from", "cap-move/source/item.txt",
			"to", "cap-move/target/item.txt"), allowed);
		moved.awaitResult(5000);
		assertEquals(Status.COMPLETE, moved.getStatus());
		assertEquals("item", Files.readString(workspace.resolve("cap-move/target/item.txt")));
		assertFalse(Files.exists(workspace.resolve("cap-move/source/item.txt")));

		// Writing both ends is not enough: a move reads its source and removes it
		Files.writeString(workspace.resolve("cap-move/source/denied.txt"), "denied");
		assertMoveDenied("cap-move/source/denied.txt", "cap-move/target/denied.txt",
			fileCap("cap-move/source/denied.txt", Capability.CRUD_WRITE),
			fileCap("cap-move/target/", Capability.CRUD_WRITE));
		assertMoveDenied("cap-move/source/denied.txt", "cap-move/target/denied.txt",
			fileCap("cap-move/source/denied.txt", Capability.CRUD_DELETE),
			fileCap("cap-move/target/", Capability.CRUD_WRITE));
		assertMoveDenied("cap-move/source/denied.txt", "cap-move/target/denied.txt",
			fileCap("cap-move/source/denied.txt", Capability.CRUD_READ),
			fileCap("cap-move/target/", Capability.CRUD_WRITE));
		// Creating the destination needs write on the directory that holds it
		assertMoveDenied("cap-move/source/denied.txt", "cap-move/target/denied.txt",
			fileCap("cap-move/source/denied.txt", Capability.CRUD_READ),
			fileCap("cap-move/source/denied.txt", Capability.CRUD_DELETE),
			fileCap("cap-move/target/denied.txt", Capability.CRUD_WRITE));
		assertMoveDenied("cap-move/source/denied.txt", "cap-move/target/denied.txt",
			fileCap("cap-move/source/denied.txt", Capability.CRUD_READ),
			fileCap("cap-move/source/denied.txt", Capability.CRUD_DELETE));
		assertEquals("denied", Files.readString(workspace.resolve("cap-move/source/denied.txt")));
		assertFalse(Files.exists(workspace.resolve("cap-move/target/denied.txt")));
	}

	private static AMap<AString, ACell> fileCap(String path, AString ability) {
		return Capability.create(Strings.create("file://work/" + path), ability);
	}

	@SafeVarargs
	private void assertMoveDenied(String from, String to, AMap<AString, ACell>... caps) {
		RequestContext capped = RequestContext.of(Strings.create(DID))
			.withCaps(Vectors.of((Object[]) caps));
		String denied = capDenialOf(() -> engine.jobs().callOperation(
			"v/ops/file/move", Maps.of("root", "work", "from", from, "to", to), capped));
		assertNotNull(denied, "move should be denied");
		assertTrue(denied.contains("crud/"),
			"expected capability denial, got: " + denied);
	}

	@Test
	public void testCopyRequiresReadSourceAndWriteDestination() throws IOException {
		Files.createDirectories(workspace.resolve("cap-copy/source"));
		Files.createDirectories(workspace.resolve("cap-copy/target"));
		Files.writeString(workspace.resolve("cap-copy/source/item.txt"), "item");

		var sourceRead = convex.auth.ucan.Capability.create(
			convex.core.data.Strings.create("file://work/cap-copy/source/item.txt"),
			convex.auth.ucan.Capability.CRUD_READ);
		var targetWrite = convex.auth.ucan.Capability.create(
			convex.core.data.Strings.create("file://work/cap-copy/target/"),
			convex.auth.ucan.Capability.CRUD_WRITE);
		RequestContext allowed = RequestContext.of(convex.core.data.Strings.create(DID))
			.withCaps(convex.core.data.Vectors.of(sourceRead, targetWrite));

		Job copied = engine.jobs().callOperation("v/ops/file/copy", Maps.of(
			"root", "work",
			"from", "cap-copy/source/item.txt",
			"to", "cap-copy/target/item.txt"), allowed);
		copied.awaitResult(5000);
		assertEquals(Status.COMPLETE, copied.getStatus());
		assertEquals("item", Files.readString(workspace.resolve("cap-copy/source/item.txt")));
		assertEquals("item", Files.readString(workspace.resolve("cap-copy/target/item.txt")));

		Files.writeString(workspace.resolve("cap-copy/source/no-read.txt"), "secret");
		RequestContext writeOnly = RequestContext.of(convex.core.data.Strings.create(DID))
			.withCaps(convex.core.data.Vectors.of(
				convex.auth.ucan.Capability.create(
					convex.core.data.Strings.create("file://work/cap-copy/"),
					convex.auth.ucan.Capability.CRUD_WRITE)));
		String denied = capDenialOf(() -> engine.jobs().callOperation(
			"v/ops/file/copy", Maps.of(
				"root", "work",
				"from", "cap-copy/source/no-read.txt",
				"to", "cap-copy/target/no-read.txt"), writeOnly));
		assertNotNull(denied);
		assertTrue(denied.contains("crud/read"), denied);
		assertFalse(Files.exists(workspace.resolve("cap-copy/target/no-read.txt")));
	}

	@Test
	public void testCreatingAnEntryNeedsWriteOnItsDirectory() throws IOException {
		Files.createDirectories(workspace.resolve("cap-entry/dir"));
		Files.writeString(workspace.resolve("cap-entry/dir/old.txt"), "old");

		// A grant on a file changes it while it exists, but creates nothing
		RequestContext leaf = RequestContext.of(Strings.create(DID)).withCaps(Vectors.of(
			fileCap("cap-entry/dir/old.txt", Capability.CRUD_WRITE),
			fileCap("cap-entry/dir/new.txt", Capability.CRUD_WRITE),
			fileCap("cap-entry/dir/sub", Capability.CRUD_WRITE)));
		Job changed = engine.jobs().callOperation("v/ops/file/write", Maps.of(
			"root", "work", "path", "cap-entry/dir/old.txt", "content", "changed"), leaf);
		changed.awaitResult(5000);
		assertEquals(Status.COMPLETE, changed.getStatus());
		assertEquals("changed", Files.readString(workspace.resolve("cap-entry/dir/old.txt")));
		assertCapDenied("v/ops/file/write", Maps.of(
			"root", "work", "path", "cap-entry/dir/new.txt", "content", "x"), leaf);
		assertCapDenied("v/ops/file/append", Maps.of(
			"root", "work", "path", "cap-entry/dir/new.txt", "content", "x"), leaf);
		assertCapDenied("v/ops/file/create", Maps.of(
			"root", "work", "path", "cap-entry/dir/new.txt"), leaf);
		assertCapDenied("v/ops/file/mkdir", Maps.of(
			"root", "work", "path", "cap-entry/dir/sub"), leaf);
		assertFalse(Files.exists(workspace.resolve("cap-entry/dir/new.txt")));
		assertFalse(Files.exists(workspace.resolve("cap-entry/dir/sub")));

		// A grant on the directory creates in it, missing levels included
		RequestContext dir = RequestContext.of(Strings.create(DID)).withCaps(Vectors.of(
			fileCap("cap-entry/dir/", Capability.CRUD_WRITE)));
		Job created = engine.jobs().callOperation("v/ops/file/write", Maps.of(
			"root", "work", "path", "cap-entry/dir/new.txt", "content", "new"), dir);
		created.awaitResult(5000);
		assertEquals(Status.COMPLETE, created.getStatus());
		Job nested = engine.jobs().callOperation("v/ops/file/mkdir", Maps.of(
			"root", "work", "path", "cap-entry/dir/a/b/c", "parents", true), dir);
		nested.awaitResult(5000);
		assertEquals(Status.COMPLETE, nested.getStatus());
		assertTrue(Files.isDirectory(workspace.resolve("cap-entry/dir/a/b/c")));

		// ...but not the directory itself, which is an entry of its parent
		RequestContext below = RequestContext.of(Strings.create(DID)).withCaps(Vectors.of(
			fileCap("cap-entry/missing/", Capability.CRUD_WRITE)));
		assertCapDenied("v/ops/file/mkdir", Maps.of(
			"root", "work", "path", "cap-entry/missing/x", "parents", true), below);
		assertFalse(Files.exists(workspace.resolve("cap-entry/missing")));
	}

	private void assertCapDenied(String op, ACell input, RequestContext ctx) {
		String denied = capDenialOf(() -> engine.jobs().callOperation(op, input, ctx));
		assertNotNull(denied, op + " should be denied: " + input);
		assertTrue(denied.contains("crud/write"), "expected capability denial, got: " + denied);
	}

	// =========================================================
	// Default (no config) inertness

	@Test
	public void testDLFSBackedRoot() throws Exception {
		// Configure a file: root that points at a DLFS drive. Operations should
		// route through DLFS but use the same file: surface as host roots.
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
				"shared", Maps.of("dlfs", "shared-drive")
			))
		));
		Engine.addDemoAssets(eng);
		try {
			convex.core.data.AString did = convex.core.data.Strings.create(
				"did:key:z6Mk-test-FileAdapterTest-dlfs");

			// roots reports the dlfs-backed root with kind=dlfs.
			Job rootsJob = eng.jobs().callOperation(
				"v/ops/file/roots", Maps.empty(), RequestContext.of(did));
			rootsJob.awaitResult(2000);
			AVector<?> rootsList = RT.ensureVector(RT.getIn(rootsJob.getOutput(), "roots"));
			assertEquals(1, rootsList.count());
			assertEquals("dlfs", RT.ensureString(RT.getIn(rootsList.get(0), "kind")).toString());
			assertEquals("shared", RT.ensureString(RT.getIn(rootsList.get(0), "name")).toString());

			// Reads of the root before its drive exists find no drive, and do not
			// create it — through file:, and through archive: on the same root.
			for (String op : new String[] {"v/ops/file/list", "v/ops/archive/list"}) {
				Job read = eng.jobs().callOperation(op,
					Maps.of("root", "shared", "path", "bundle.zip"), RequestContext.of(did));
				assertThrows(Exception.class, () -> read.awaitResult(2000), op);
				assertTrue(read.getErrorMessage().contains(DLFSAdapter.DRIVE_NOT_FOUND),
					op + ": " + read.getErrorMessage());
			}
			DLFSAdapter dlfs = (DLFSAdapter) eng.getAdapter("dlfs");
			assertEquals(0, RT.ensureVector(RT.getIn(
				dlfs.listDrives(RequestContext.of(did)), "drives")).count());

			// Write through file: surface
			Job writeJob = eng.jobs().callOperation(
				"v/ops/file/write",
				Maps.of("root", "shared", "path", "hello.txt", "content", "via file"),
				RequestContext.of(did));
			writeJob.awaitResult(2000);
			assertEquals(Status.COMPLETE, writeJob.getStatus());
			assertTrue(RT.bool(RT.getIn(writeJob.getOutput(), "created")));

			// Read it back through file:
			Job readJob = eng.jobs().callOperation(
				"v/ops/file/read",
				Maps.of("root", "shared", "path", "hello.txt"),
				RequestContext.of(did));
			readJob.awaitResult(2000);
			assertEquals("via file", RT.ensureString(RT.getIn(readJob.getOutput(), "content")).toString());

			// And confirm the same data is visible via dlfs: surface
			Job dlfsRead = eng.jobs().callOperation(
				"v/ops/dlfs/read",
				Maps.of("drive", "shared-drive", "path", "/hello.txt"),
				RequestContext.of(did));
			dlfsRead.awaitResult(2000);
			assertEquals("via file", RT.ensureString(RT.getIn(dlfsRead.getOutput(), "content")).toString());
		} finally {
			eng.close();
		}
	}

	@Test
	public void testCanonicalDLFSPathsThroughFileSurface() {
		Engine eng = TestEngine.ENGINE;
		AString did = TestEngine.uniqueDID("FileAdapterTest-direct-dlfs");
		RequestContext free = RequestContext.of(did);
		eng.jobs().callOperation("v/ops/dlfs/create-drive",
			Maps.of("name", "direct"), free).awaitResult(5000);
		eng.jobs().callOperation("v/ops/file/mkdir",
			Maps.of("path", "dlfs/direct/docs"), free).awaitResult(5000);
		eng.jobs().callOperation("v/ops/file/write", Maps.of(
			"path", "dlfs/direct/docs/note.txt", "content", "canonical"), free)
			.awaitResult(5000);

		ACell read = eng.jobs().callOperation("v/ops/file/read",
			Maps.of("path", "dlfs/direct/docs/note.txt"), free).awaitResult(5000);
		assertEquals("canonical", RT.getIn(read, "content").toString());
		ACell list = eng.jobs().callOperation("v/ops/file/list",
			Maps.of("path", "dlfs/direct/docs"), free).awaitResult(5000);
		assertEquals(1, RT.ensureVector(RT.getIn(list, "entries")).count());

		ACell moved = eng.jobs().callOperation("v/ops/file/move", Maps.of(
			"from", "dlfs/direct/docs/note.txt",
			"to", "dlfs/direct/docs/moved.txt"), free).awaitResult(5000);
		assertEquals("dlfs/direct/docs/moved.txt", RT.getIn(moved, "to").toString());
		eng.jobs().callOperation("v/ops/file/copy", Maps.of(
			"from", "dlfs/direct/docs/moved.txt",
			"to", "dlfs/direct/docs/copy.txt"), free).awaitResult(5000);

		RequestContext scoped = RequestContext.of(did).withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/direct/docs/"), Capability.CRUD_READ)));
		ACell scopedRead = eng.jobs().callOperation("v/ops/file/read",
			Maps.of("path", "dlfs/direct/docs/copy.txt"), scoped).awaitResult(5000);
		assertEquals("canonical", RT.getIn(scopedRead, "content").toString());

		Job escaped = eng.jobs().callOperation("v/ops/file/read",
			Maps.of("path", "dlfs/direct/../other.txt"), free);
		assertThrows(Exception.class, () -> escaped.awaitResult(5000));
		assertFalse(escaped.getErrorMessage().isBlank());
	}

	@Test
	public void testDLFSBackedRootSetsMetadata() {
		Engine eng = dlfsRoots;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("FileAdapterTest-dlfs-metadata"));

		// Setting metadata changes an entry that exists, so it brings no root into being
		Job refused = eng.jobs().callOperation("v/ops/file/set-metadata",
			Maps.of("root", "docs", "path", "a.txt", "metadata", "x"), ctx);
		assertThrows(Exception.class, () -> refused.awaitResult(2000));
		assertTrue(refused.getErrorMessage().contains(DLFSAdapter.DRIVE_NOT_FOUND), refused.getErrorMessage());
		Job drives = eng.jobs().callOperation("v/ops/dlfs/list-drives", Maps.empty(), ctx);
		assertEquals(0, RT.ensureVector(RT.getIn(drives.awaitResult(2000), "drives")).count());

		eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "docs", "path", "a.txt", "content", "text"), ctx).awaitResult(2000);
		Job set = eng.jobs().callOperation("v/ops/file/set-metadata",
			Maps.of("root", "docs", "path", "a.txt", "metadata", Maps.of("kind", "note")), ctx);
		set.awaitResult(2000);
		assertEquals(Status.COMPLETE, set.getStatus());
		Job stat = eng.jobs().callOperation("v/ops/file/stat",
			Maps.of("root", "docs", "path", "a.txt"), ctx);
		assertEquals(Maps.of("kind", "note"), RT.getIn(stat.awaitResult(2000), "metadata"));
	}

	@Test
	public void testDLFSBackedRootMoveAndCopyAreNative() {
		// Convex 0.8.11 (#675/#677) implements DLFSProvider.move/copy, so the
		// file: surface's direct NIO dispatch works natively on a DLFS root — a
		// rename is a drive metadata operation, never a byte round-trip through
		// the caller (covia#321).
		Engine eng = dlfsRoots;
		RequestContext ctx = RequestContext.of(convex.core.data.Strings.create(
			"did:key:z6Mk-test-FileAdapterTest-dlfs-move"));

		Job write = eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "docs", "path", "draft.txt", "content", "final text"), ctx);
		write.awaitResult(2000);
		assertEquals(Status.COMPLETE, write.getStatus());
		eng.jobs().callOperation("v/ops/file/mkdir",
			Maps.of("root", "docs", "path", "filed"), ctx).awaitResult(2000);

		// Native move: source gone, destination carries the content.
		Job move = eng.jobs().callOperation("v/ops/file/move",
			Maps.of("root", "docs", "from", "draft.txt", "to", "filed/letter.txt"), ctx);
		move.awaitResult(2000);
		assertEquals(Status.COMPLETE, move.getStatus());
		assertTrue(RT.bool(RT.getIn(move.getOutput(), "moved")));

		Job readMoved = eng.jobs().callOperation("v/ops/file/read",
			Maps.of("root", "docs", "path", "filed/letter.txt"), ctx);
		readMoved.awaitResult(2000);
		assertEquals("final text",
			RT.ensureString(RT.getIn(readMoved.getOutput(), "content")).toString());

		Job listRoot = eng.jobs().callOperation("v/ops/file/list",
			Maps.of("root", "docs", "path", ""), ctx);
		listRoot.awaitResult(2000);
		AVector<?> entries = RT.ensureVector(RT.getIn(listRoot.getOutput(), "entries"));
		assertEquals(1, entries.count(), "the moved source must be gone: " + entries);

		// Native copy: both endpoints carry the content afterwards.
		Job copy = eng.jobs().callOperation("v/ops/file/copy",
			Maps.of("root", "docs", "from", "filed/letter.txt",
				"to", "filed/letter-backup.txt"), ctx);
		copy.awaitResult(2000);
		assertEquals(Status.COMPLETE, copy.getStatus());
		assertTrue(RT.bool(RT.getIn(copy.getOutput(), "copied")));
		for (String p : new String[] {"filed/letter.txt", "filed/letter-backup.txt"}) {
			Job read = eng.jobs().callOperation("v/ops/file/read",
				Maps.of("root", "docs", "path", p), ctx);
			read.awaitResult(2000);
			assertEquals("final text",
				RT.ensureString(RT.getIn(read.getOutput(), "content")).toString());
		}
	}

	@Test
	public void copyRejectsADescendantAcrossAliasAndCanonicalHandles() throws IOException {
		Engine eng = dlfsRoots;
		RequestContext ctx = RequestContext.of(TestEngine.uniqueDID("file-alias-containment"));
		eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
			"root", "reports", "path", "quarter"), ctx).awaitResult(5000);
		Job copy = eng.jobs().callOperation("v/ops/file/copy", Maps.of(
			"root", "reports", "from", "quarter", "to", "dlfs/work/out/reports/quarter/child"), ctx);
		assertThrows(Exception.class, () -> copy.awaitResult(5000));
		assertEquals(Status.FAILED, copy.getStatus());
		var drive = ((DLFSAdapter) eng.getAdapter("dlfs")).getDrive(ctx, "work");
		assertFalse(Files.exists(drive.getPath("/out/reports/quarter/child")));
	}

	@Test
	public void transfersBetweenAliasesUseTheAuthorisedDestination() throws Exception {
		Engine eng = dlfsRoots;
		RequestContext owner = RequestContext.of(TestEngine.uniqueDID("file-alias-transfer"));
		eng.jobs().callOperation("v/ops/file/write", Maps.of(
			"root", "reports", "path", "draft.txt", "content", "report"), owner).awaitResult(5000);
		// Both possible parents exist. Only the destination at the drive root is writable.
		eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
			"root", "reports", "path", "filed"), owner).awaitResult(5000);
		eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
			"path", "dlfs/work/filed"), owner).awaitResult(5000);
		RequestContext scoped = owner.withCaps(Vectors.of(
			Capability.create(Strings.create("dlfs/work/out/reports/draft.txt"), Capability.CRUD_READ),
			Capability.create(Strings.create("dlfs/work/out/reports/draft.txt"), Capability.CRUD_DELETE),
			Capability.create(Strings.create("dlfs/work/filed/"), Capability.CRUD_WRITE)));
		var drive = ((DLFSAdapter) eng.getAdapter("dlfs")).getDrive(owner, "work");
		for (String op : new String[] { "copy", "move" }) {
			String name = op + ".txt";
			eng.jobs().callOperation("v/ops/file/" + op, Maps.of(
				"root", "reports", "from", "draft.txt", "toRoot", "filed", "to", name), scoped)
				.awaitResult(5000);
			assertFalse(Files.exists(drive.getPath("/out/reports/filed/" + name)));
			assertEquals("report", Files.readString(drive.getPath("/filed/" + name)));
		}
		assertFalse(Files.exists(drive.getPath("/out/reports/draft.txt")));
	}

	@Test
	public void testDLFSSubpathRootConfinesPathsAndUsesCanonicalCapabilities() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
			"documents", Maps.of(
					"dlfs", "vault-drive",
					"subpath", "agent-output")
			))
		));
		Engine.addDemoAssets(eng);

		AString did = Strings.create("did:key:z6Mk-test-FileAdapterTest-subpath");
		RequestContext free = RequestContext.of(did);
		try {
			Job rootsJob = eng.jobs().callOperation(
				"v/ops/file/roots", Maps.empty(), free);
			rootsJob.awaitResult(2000);
			AVector<?> roots = RT.ensureVector(RT.getIn(rootsJob.getOutput(), "roots"));
			assertEquals(1, roots.count());
			assertEquals("dlfs:vault-drive/agent-output",
				RT.ensureString(RT.getIn(roots.get(0), "path")).toString());

			// Logical paths are resolved underneath the configured physical subtree.
			eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
				"root", "documents", "path", "notes", "parents", true), free)
				.awaitResult(2000);
			eng.jobs().callOperation("v/ops/file/write", Maps.of(
				"root", "documents", "path", "notes/hello.txt", "content", "scoped"), free)
				.awaitResult(2000);
			Job physicalRead = eng.jobs().callOperation("v/ops/dlfs/read", Maps.of(
				"drive", "vault-drive",
				"path", "/agent-output/notes/hello.txt"), free);
			physicalRead.awaitResult(2000);
			assertEquals("scoped",
				RT.ensureString(RT.getIn(physicalRead.getOutput(), "content")).toString());

			// The logical jail is applied before capability construction and dispatch.
			Job escaped = eng.jobs().callOperation("v/ops/file/read", Maps.of(
				"root", "documents", "path", "../outside.txt"), free);
			try { escaped.awaitResult(2000); } catch (RuntimeException ignored) {}
			assertEquals(Status.FAILED, escaped.getStatus());
			assertFalse(escaped.getErrorMessage().isBlank());

			AVector<ACell> logicalCaps = Vectors.of(Capability.create(
				Strings.create("dlfs/vault-drive/agent-output/allowed/"), Capability.CRUD_WRITE));
			RequestContext logical = RequestContext.of(did).withCaps(logicalCaps);
			// Creating allowed changes the root's directory, outside the grant
			Job deniedDir = eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
				"root", "documents", "path", "allowed", "parents", true), logical);
			try { deniedDir.awaitResult(2000); } catch (RuntimeException ignored) {}
			assertEquals(Status.FAILED, deniedDir.getStatus());
			Job allowedDir = eng.jobs().callOperation("v/ops/file/mkdir", Maps.of(
				"root", "documents", "path", "allowed", "parents", true), free);
			allowedDir.awaitResult(2000);
			assertEquals(Status.COMPLETE, allowedDir.getStatus());
			Job allowedWrite = eng.jobs().callOperation("v/ops/file/write", Maps.of(
				"root", "documents", "path", "allowed/ok.txt", "content", "ok"), logical);
			allowedWrite.awaitResult(2000);
			assertEquals(Status.COMPLETE, allowedWrite.getStatus());

			// The old logical file:// alias must not authorise the underlying DLFS
			// data. A capability always names the actual DID-scoped resource.
			RequestContext physicalCap = RequestContext.of(did).withCaps(Vectors.of(
				Capability.create(Strings.create("file://documents/"),
					Capability.CRUD_WRITE)));
			String denied = capDenialOf(() -> eng.jobs().callOperation(
				"v/ops/file/write", Maps.of(
					"root", "documents", "path", "physical.txt", "content", "denied"),
				physicalCap));
			assertNotNull(denied);
			assertTrue(denied.contains("dlfs/vault-drive/agent-output/physical.txt"), denied);
		} finally {
			eng.close();
		}
	}

	@Test
	public void testInvalidDLFSSubpathRootsAreSkipped() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
				"safe", Maps.of("dlfs", "drive", "subpath", "safe/nested"),
				"escape", Maps.of("dlfs", "drive", "subpath", "../outside"),
				"absolute", Maps.of("dlfs", "drive", "subpath", "/outside"),
				"host", Maps.of(
					"path", workspace.toAbsolutePath().toString(),
					"subpath", "misleading")
			))
		));
		Engine.addDemoAssets(eng);
		try {
			Job rootsJob = eng.jobs().callOperation("v/ops/file/roots", Maps.empty(),
				RequestContext.of(Strings.create(DID)));
			rootsJob.awaitResult(2000);
			AVector<?> roots = RT.ensureVector(RT.getIn(rootsJob.getOutput(), "roots"));
			assertEquals(1, roots.count());
			assertEquals("safe",
				RT.ensureString(RT.getIn(roots.get(0), "name")).toString());
		} finally {
			eng.close();
		}
	}

	@Test
	public void testDLFSSubpathRootReadsCreateNothing() {
		// Reads under a DLFS root's configured subtree find nothing until a write
		// creates it, through file: and archive: alike.
		Engine eng = dlfsRoots;
		RequestContext ctx = RequestContext.of(
			Strings.create("did:key:z6Mk-test-FileAdapterTest-dlfs-subpath"));
		eng.jobs().callOperation("v/ops/dlfs/create-drive",
			Maps.of("name", "work"), ctx).awaitResult(2000);
		for (String op : new String[] {"v/ops/file/read", "v/ops/archive/list"}) {
			Job read = eng.jobs().callOperation(op,
				Maps.of("root", "reports", "path", "bundle.zip"), ctx);
			assertThrows(Exception.class, () -> read.awaitResult(2000), op);
		}
		ACell out = eng.jobs().callOperation("v/ops/dlfs/stat",
			Maps.of("drive", "work", "path", "out"), ctx).awaitResult(2000);
		assertFalse(RT.bool(RT.getIn(out, "exists")), "a read must not create the subtree");

		eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "reports", "path", "q4.txt", "content", "done"), ctx).awaitResult(2000);
		ACell written = eng.jobs().callOperation("v/ops/dlfs/stat",
			Maps.of("drive", "work", "path", "out/reports/q4.txt"), ctx).awaitResult(2000);
		assertTrue(RT.bool(RT.getIn(written, "exists")), "a write creates the subtree");
	}

	@Test
	public void testDLFSRootIsolatesPerCaller() {
		// Each caller's drive view is signed with their own key — writes by
		// one DID must not be visible to another.
		Engine eng = dlfsRoots;
		convex.core.data.AString alice = convex.core.data.Strings.create(
			"did:key:z6Mk-test-FileAdapterTest-alice");
		convex.core.data.AString bob = convex.core.data.Strings.create(
			"did:key:z6Mk-test-FileAdapterTest-bob");

		eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "private", "path", "secret.txt", "content", "alice's note"),
			RequestContext.of(alice)).awaitResult(2000);

		// Bob has no drive of that name: his list finds none, not Alice's.
		Job bobList = eng.jobs().callOperation(
			"v/ops/file/list", Maps.of("root", "private"),
			RequestContext.of(bob));
		assertThrows(Exception.class, () -> bobList.awaitResult(2000));
		assertTrue(bobList.getErrorMessage().contains(DLFSAdapter.DRIVE_NOT_FOUND),
			bobList.getErrorMessage());

		// Once Bob writes, his view of the drive holds only his own file.
		eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "private", "path", "bob.txt", "content", "bob's note"),
			RequestContext.of(bob)).awaitResult(2000);
		AVector<?> entries = RT.ensureVector(RT.getIn(eng.jobs().callOperation(
			"v/ops/file/list", Maps.of("root", "private"),
			RequestContext.of(bob)).awaitResult(2000), "entries"));
		assertEquals(1, entries.count(), "Bob should not see Alice's drive contents");
		assertEquals("bob.txt", RT.getIn(entries.get(0), "name").toString());
	}

	@Test
	public void testReadOnlyDLFSRootCreatesNoDrive() {
		// A refused write creates nothing, the root's own drive included.
		Engine eng = dlfsRoots;
		RequestContext alice = RequestContext.of(Strings.create("did:key:z6Mk-test-FileAdapterTest-ro"));
		Job write = eng.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "shared", "path", "note.txt", "content", "x"), alice);
		assertThrows(Exception.class, () -> write.awaitResult(2000));
		AVector<?> drives = RT.ensureVector(RT.getIn(eng.jobs().callOperation(
			"v/ops/dlfs/list-drives", Maps.empty(), alice).awaitResult(2000), "drives"));
		assertEquals(0, drives.count(), "a refused write must not create the drive: " + drives);
	}

	@Test
	public void aVenueWithNoConfiguredRootsHasNone() throws Exception {
		Engine bare = Engine.createTemp(Maps.empty());
		Engine.addDemoAssets(bare);
		try {
			ACell result = bare.jobs().callOperation("v/ops/file/roots", Maps.empty(), bare.venueContext()).awaitResult(2000);
			assertEquals(0, RT.ensureVector(RT.getIn(result, "roots")).count());
		} finally {
			bare.close();
		}
	}

	/** A temp root's directory goes with the root: when configuration removes it, and when the adapter closes. */
	@Test
	public void aTempRootIsDeletedWhenRemovedAndWhenTheAdapterCloses() throws Exception {
		AMap<AString, ACell> kept = Maps.of("temp", true);
		Engine eng = Engine.createTemp(Maps.of(Config.FILE, Maps.of(Config.ROOTS,
			Maps.of("removed", Maps.of("temp", true, "prefix", "removed-"), "kept", kept))));
		Engine.addDemoAssets(eng);
		Path removed;
		Path stays;
		try {
			removed = tempRootPath(eng, "removed");
			stays = tempRootPath(eng, "kept");
			assertTrue(Files.isDirectory(removed) && Files.isDirectory(stays));
			eng.jobs().callOperation("v/ops/file/write",
				Maps.of("root", "removed", "path", "f.txt", "content", "x"), eng.venueContext()).awaitResult(2000);

			((FileAdapter) eng.getAdapter("file")).configure(Maps.of(Config.ROOTS, Maps.of("kept", kept)), false);
			assertFalse(Files.exists(removed), "a removed temp root's directory is deleted with its files");
			assertTrue(Files.isDirectory(stays), "an unchanged temp root keeps its directory");
		} finally {
			eng.close();
		}
		assertFalse(Files.exists(stays), "closing the adapter deletes its temp roots");
	}

	private static Path tempRootPath(Engine eng, String name) {
		AVector<?> roots = RT.ensureVector(RT.getIn(eng.jobs().callOperation(
			"v/ops/file/roots", Maps.empty(), eng.venueContext()).awaitResult(2000), "roots"));
		for (ACell root : roots) {
			if (name.equals(RT.getIn(root, "name").toString())) return Path.of(RT.getIn(root, "path").toString());
		}
		throw new AssertionError("no root " + name + " in " + roots);
	}

	@Test
	public void testExplicitTempRoot() throws IOException {
		// Configure an engine with an explicit temp root and verify it lands
		// in the system tmp dir, is writable, and is cleaned up on demand.
		Engine tempEng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of(
				"scratch", Maps.of("temp", true, "prefix", "fa-test-")
			))
		));
		Engine.addDemoAssets(tempEng);
		try {
			Job rootsJob = tempEng.jobs().callOperation(
				"v/ops/file/roots", Maps.empty(),
				RequestContext.of(convex.core.data.Strings.create(DID)));
			rootsJob.awaitResult(2000);
			assertEquals(Status.COMPLETE, rootsJob.getStatus());

			AVector<?> rootsList = RT.ensureVector(RT.getIn(rootsJob.getOutput(), "roots"));
			assertEquals(1, rootsList.count());
			String tempRootPath = RT.ensureString(RT.getIn(rootsList.get(0), "path")).toString();

			// Should be a real directory under the system tmp.
			Path tempPath = Path.of(tempRootPath);
			assertTrue(Files.isDirectory(tempPath));
			assertTrue(tempPath.getFileName().toString().startsWith("fa-test-"),
				"unexpected temp dir name: " + tempPath.getFileName());

			// And it's writable.
			Job writeJob = tempEng.jobs().callOperation(
				"v/ops/file/write",
				Maps.of("root", "scratch", "path", "hi.txt", "content", "hello"),
				RequestContext.of(convex.core.data.Strings.create(DID)));
			writeJob.awaitResult(2000);
			assertEquals(Status.COMPLETE, writeJob.getStatus());
			assertEquals("hello", Files.readString(tempPath.resolve("hi.txt")));
		} finally {
			tempEng.close();
		}
	}

	// ==================== Reconfiguring roots ====================

	@Test
	public void testReconfigureChangesRootsWithoutRestart() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of("work", workspace.toAbsolutePath().toString()))
		));
		Engine.addDemoAssets(eng);
		try {
			eng.configureAdapter("file", Maps.of("roots", Maps.of(
				"work", workspace.toAbsolutePath().toString(),
				"extra", Maps.of("path", other.toAbsolutePath().toString(), "readOnly", true))));
			AMap<AString, ACell> extra = listedRoot(eng, "extra");
			assertNotNull(extra, "an added root is listed at once");
			assertTrue(RT.bool(extra.get(Strings.create("readOnly"))));

			eng.configureAdapter("file", Maps.of("roots", Maps.of(
				"extra", other.toAbsolutePath().toString())));
			assertNull(listedRoot(eng, "work"), "a removed root is gone at once");
			assertFalse(RT.bool(listedRoot(eng, "extra").get(Strings.create("readOnly"))),
				"a changed root takes its new settings");

			Job write = eng.jobs().callOperation("v/ops/file/write",
				Maps.of("root", "work", "path", "gone.txt", "content", "x"),
				RequestContext.of(Strings.create(DID)));
			try { write.awaitResult(2000); } catch (RuntimeException expected) { }
			assertEquals(Status.FAILED, write.getStatus(), "a removed root can no longer be used");
		} finally {
			eng.close();
		}
	}

	@Test
	public void testReconfigureKeepsUnchangedTempRoot() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of("scratch", Maps.of("temp", true)))
		));
		Engine.addDemoAssets(eng);
		try {
			ACell before = listedRoot(eng, "scratch").get(Strings.create("path"));
			eng.configureAdapter("file", Maps.of("roots", Maps.of(
				"scratch", Maps.of("temp", true),
				"work", workspace.toAbsolutePath().toString())));
			assertEquals(before, listedRoot(eng, "scratch").get(Strings.create("path")),
				"an unchanged temp root keeps its directory and so its files");
			assertNotNull(listedRoot(eng, "work"));
		} finally {
			eng.close();
		}
	}

	@Test
	public void testReconfigureRefusesRootsThatAreNotAnObject() {
		Engine eng = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			"file", Maps.of("roots", Maps.of("work", workspace.toAbsolutePath().toString()))
		));
		Engine.addDemoAssets(eng);
		try {
			ConfigurationException refused = assertThrows(ConfigurationException.class,
				() -> eng.configureAdapter("file", Maps.of("roots", "not an object")));
			assertEquals(FileAdapter.ROOTS_NOT_A_MAP, refused.getMessage());
			assertNotNull(listedRoot(eng, "work"), "a refused change leaves the roots as they were");
		} finally {
			eng.close();
		}
	}

	@Test
	public void testHostFolder() throws IOException {
		FileAdapter files = (FileAdapter) engine.getAdapter("file");
		RequestContext user = RequestContext.of(Strings.create(DID));
		Path folder = Files.createDirectories(readonly.resolve("host/folder"));
		Files.writeString(folder.resolve("f.txt"), "x");

		FileAdapter.HostFolder found = files.hostFolder(user, Strings.create("file://ro/host/folder"));
		assertEquals(folder.toRealPath(), found.path().toRealPath());
		assertTrue(found.readOnly());
		assertFalse(files.hostFolder(user, Strings.create("file://work/")).readOnly());

		for (String ref : new String[] {"file://ro/host/folder/f.txt", "file://ro/host/missing"}) {
			covia.exception.NotFoundException refused = assertThrows(covia.exception.NotFoundException.class,
				() -> files.hostFolder(user, Strings.create(ref)));
			assertEquals(FileAdapter.NOT_A_HOST_FOLDER + ref, refused.getMessage());
		}
		assertThrows(covia.exception.CoviaException.class, () -> files.hostFolder(user, Strings.create("file://ro/../x")));

		RequestContext limited = user.withCaps(Vectors.of(Capability.create(Strings.create("file://ro/host/folder"), Capability.CRUD_READ)));
		assertEquals(found, files.hostFolder(limited, Strings.create("file://ro/host/folder")));
		assertThrows(covia.exception.AuthException.class, () -> files.hostFolder(limited, Strings.create("file://ro/host")));
	}

	@Test
	public void testHostFolderIsNeverADrive() {
		RequestContext user = RequestContext.of(TestEngine.uniqueDID("host-folder-drive"));
		dlfsRoots.jobs().callOperation("v/ops/file/write",
			Maps.of("root", "docs", "path", "f.txt", "content", "x"), user).awaitResult(5000);
		FileAdapter files = (FileAdapter) dlfsRoots.getAdapter("file");
		assertThrows(covia.exception.NotFoundException.class, () -> files.hostFolder(user, Strings.create("file://docs/")));
	}

	/** The named root as {@code file:roots} lists it, or null when it is not listed. */
	private static AMap<AString, ACell> listedRoot(Engine eng, String name) {
		Job job = eng.jobs().callOperation("v/ops/file/roots", Maps.empty(),
			RequestContext.of(Strings.create(DID)));
		AVector<?> listed = RT.ensureVector(RT.getIn(job.awaitResult(2000), "roots"));
		for (long i = 0; i < listed.count(); i++) {
			AMap<AString, ACell> root = RT.ensureMap(listed.get(i));
			if (name.equals(RT.getIn(root, "name").toString())) return root;
		}
		return null;
	}
}
