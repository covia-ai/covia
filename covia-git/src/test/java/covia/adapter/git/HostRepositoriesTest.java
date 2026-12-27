package covia.adapter.git;

import static covia.adapter.git.GitFixture.text;
import static covia.adapter.git.GitFixture.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.venue.RequestContext;

/** Ordinary repositories in a file root, well-formed and not. */
public class HostRepositoriesTest {

	private static final PersonIdent ADA = new PersonIdent("Ada", "ada@example.com");

	@TempDir static Path temp;
	private static Path root;
	private static Path writable;
	private static GitFixture venue;
	private static RequestContext user;

	@BeforeAll
	static void boot() throws Exception {
		root = Files.createDirectory(temp.resolve("projects"));
		writable = Files.createDirectory(temp.resolve("work"));
		repository(root.resolve("handbook"));
		repository(writable.resolve("handbook"));
		venue = new GitFixture(Maps.of("timeMs", 2000), root, writable);
		user = GitFixture.user().ctx();
	}

	@AfterAll
	static void shutdown() {
		venue.close();
	}

	/** A repository with two commits, a branch and a tag. */
	private static void repository(Path folder) throws Exception {
		try (Git git = Git.init().setDirectory(folder.toFile()).setInitialBranch("main").call()) {
			for (String content : List.of("one\n", "two\n")) {
				Files.writeString(folder.resolve("a.txt"), content);
				git.add().addFilepattern("a.txt").call();
				git.commit().setMessage(content).setAuthor(ADA).setCommitter(ADA).setSign(false).call();
			}
			git.branchCreate().setName("fix").call();
			git.tag().setName("v1").setAnnotated(true).setTagger(ADA).setMessage("First").setSigned(false).call();
		}
	}

	private static String ref(String folder) {
		return "file://projects/" + folder;
	}

	@Test
	public void testReads() {
		String repo = ref("handbook");
		ACell branches = venue.run(user, "branches", "repo", repo);
		assertEquals("main", text(branches, "default"));
		assertEquals("fix", text(branches, "branches", 0, "name"));
		assertEquals("v1", text(branches, "tags", 0, "name"));
		assertEquals(text(branches, "branches", 0, "commit"), text(branches, "tags", 0, "commit"));
		assertEquals("two\n", venue.read(user, repo, "tags/v1", "a.txt"));
		ACell log = venue.run(user, "log", "repo", repo);
		assertEquals(2, RT.count(RT.getIn(log, "commits")));
		assertEquals("ada@example.com", text(log, "commits", 0, "author", "email"));
		ACell diff = venue.run(user, "diff", "repo", repo, "from", text(log, "commits", 1, "commit"));
		assertTrue(text(diff, "diff").contains("-one\n+two\n"));
		// As file:read does, from inside the working folder too
		assertEquals(1, RT.count(RT.getIn(venue.run(user, "list", "repo", repo + "/"), "entries")));
	}

	@Test
	public void testBareRepository() throws Exception {
		try (Git bare = Git.cloneRepository().setBare(true).setURI(root.resolve("handbook").toUri().toString())
				.setDirectory(root.resolve("bare.git").toFile()).call()) {
			assertEquals("two\n", venue.read(user, ref("bare.git"), "main", "a.txt"));
		}
	}

	@Test
	public void testNothingChangesThem() {
		String repo = ref("handbook");
		String tip = text(venue.run(user, "show", "repo", repo), "commit");
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "commit", "repo", repo, "branch", "main", "expected", tip,
			"message", "m", "changes", Vectors.of(write("a.txt", "x")));
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "merge", "repo", repo, "into", "main", "from", "fix", "expected", tip);
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "create-branch", "repo", repo, "branch", "x");
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "delete-branch", "repo", repo, "branch", "fix", "expected", tip);
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "create-tag", "repo", repo, "name", "x");
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "create-repository", "repo", ref("new"));
		venue.refused(GitAdapter.HOST_READ_ONLY, user, "delete-repository", "repo", repo);
	}

	@Test
	public void testRights() {
		RequestContext one = user.withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops"), Abilities.INVOKE),
			Capability.create(Strings.create(ref("handbook")), Capability.CRUD_READ)));
		assertEquals("two\n", venue.read(one, ref("handbook"), "main", "a.txt"));
		venue.refused("requires crud/read", one, "branches", "repo", ref("other"));
		RequestContext none = user.withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops"), Abilities.INVOKE),
			Capability.create(Strings.create("git"), Capability.CRUD)));
		venue.refused("requires crud/read", none, "branches", "repo", ref("handbook"));
	}

	@Test
	public void testOnlyInReadOnlyRoots() {
		venue.refused(GitAdapter.ROOT_WRITABLE, user, "branches", "repo", "file://work/handbook");
		venue.refused(null, user, "branches", "repo", "file://nowhere/handbook");
		venue.refused(null, user, "branches", "repo", ref("../work/handbook"));
		venue.refused(covia.adapter.FileAdapter.NOT_A_HOST_FOLDER, user, "branches", "repo", ref("nothing"));
		venue.refused(covia.adapter.FileAdapter.NOT_A_HOST_FOLDER, user, "branches", "repo", ref("handbook/a.txt"));
	}

	@Test
	public void testAVersionIsNeverAPath() throws Exception {
		Files.copy(root.resolve("handbook/.git/refs/heads/main"), root.resolve("tip"));
		for (String at : List.of("../../../../tip", "../../HEAD", "tags/../heads/main", "/main", "main/", "main~1", "HEAD")) {
			venue.refused(GitReader.NO_VERSION, user, "show", "repo", ref("handbook"), "at", at);
		}
	}

	@Test
	public void testNotARepository() throws Exception {
		Files.createDirectory(root.resolve("plain"));
		venue.refused(HostRepositories.NOT_A_REPOSITORY, user, "branches", "repo", ref("plain"));
	}

	@Test
	public void testWithoutTheFileAdapter() throws Exception {
		try (GitFixture bare = new GitFixture(Maps.empty(), root, null)) {
			bare.engine.disableAdapter("file");
			bare.refused(GitAdapter.NO_FILE_ROOTS, user, "branches", "repo", ref("handbook"));
		}
	}

	// ========== References out of the folder ==========

	/** A repository in {@code name} whose Git folder is changed before it is read. */
	private Path changed(String name) throws Exception {
		Path folder = root.resolve(name);
		repository(folder);
		assertEquals("two\n", venue.read(user, ref(name), "main", "a.txt"));
		return folder.resolve(".git");
	}

	@Test
	public void testRedirectingFilesAreRefused() throws Exception {
		Path git = changed("redirects");
		for (String name : List.of("objects/info/alternates", "objects/info/http-alternates", "commondir", "gitdir")) {
			Path file = git.resolve(name);
			Files.createDirectories(file.getParent());
			Files.writeString(file, writable.resolve("handbook/.git/objects") + "\n");
			venue.refused(HostRepositories.SHARES_ANOTHER, user, "branches", "repo", ref("redirects"));
			Files.delete(file);
		}
		venue.run(user, "branches", "repo", ref("redirects"));
	}

	@Test
	public void testConfigIncludesAreRefused() throws Exception {
		Path config = changed("includes").resolve("config");
		String plain = Files.readString(config);
		for (String include : List.of("[include]\n\tpath = /etc/hosts\n", "[INCLUDE] path=x\n",
				"[ includeIf \"gitdir:/\"]\n\tpath = x\n", "[core] x = y [include] path = x\n")) {
			Files.writeString(config, plain + include);
			venue.refused(HostRepositories.CONFIG_INCLUDES, user, "branches", "repo", ref("includes"));
		}
	}

	@Test
	public void testGitFileElsewhereIsRefused() throws Exception {
		Path folder = Files.createDirectory(root.resolve("pointer"));
		Files.writeString(folder.resolve(".git"), "gitdir: " + writable.resolve("handbook/.git") + "\n");
		venue.refused(HostRepositories.GIT_ELSEWHERE, user, "branches", "repo", ref("pointer"));
	}

	@Test
	public void testLinksAreRefused() throws Exception {
		Path folder = Files.createDirectory(root.resolve("linked"));
		link(folder.resolve(".git"), writable.resolve("handbook/.git"));
		venue.refused(HostRepositories.GIT_ELSEWHERE, user, "branches", "repo", ref("linked"));

		Path git = changed("inner");
		link(git.resolve("refs/heads/stolen"), writable.resolve("handbook/.git/refs/heads/main"));
		venue.refused(HostRepositories.HAS_LINK, user, "branches", "repo", ref("inner"));
	}

	private static void link(Path link, Path target) {
		try {
			Files.createSymbolicLink(link, target);
		} catch (IOException | UnsupportedOperationException e) {
			Assumptions.abort("no symbolic links here: " + e.getMessage());
		}
	}

	@Test
	public void testMachineSettingsStayOut() throws Exception {
		SystemReader system = SystemReader.getInstance();
		// Their own text: both also show what JGit's configuration below holds
		assertEquals("", system.getUserConfig().toText());
		assertEquals("", system.getSystemConfig().toText());
		// JGit keeps its measurements of the file system in this one, which has no file to go to
		assertNull(((org.eclipse.jgit.storage.file.FileBasedConfig) system.getJGitConfig()).getFile());
		assertNull(system.getenv("GIT_DIR"));
	}

	// ========== What a repository can hold ==========

	/** Puts a tree at the tip of the branch {@code name} of the handbook. */
	private static void branch(String name, java.util.function.Function<Repository, ObjectId> tree) throws Exception {
		try (Git git = Git.open(root.resolve("handbook").toFile()); ObjectInserter inserter = git.getRepository().newObjectInserter()) {
			CommitBuilder commit = new CommitBuilder();
			commit.setTreeId(tree.apply(git.getRepository()));
			commit.setAuthor(ADA);
			commit.setCommitter(ADA);
			commit.setMessage(name);
			ObjectId id = inserter.insert(commit);
			inserter.flush();
			RefUpdate update = git.getRepository().updateRef(Constants.R_HEADS + name);
			update.setNewObjectId(id);
			assertEquals(RefUpdate.Result.NEW, update.update());
		}
	}

	private static ObjectId insert(Repository repository, TreeFormatter tree) {
		try (ObjectInserter inserter = repository.newObjectInserter()) {
			ObjectId id = inserter.insert(tree);
			inserter.flush();
			return id;
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	private static ObjectId blob(Repository repository, String content) {
		try (ObjectInserter inserter = repository.newObjectInserter()) {
			ObjectId id = inserter.insert(Constants.OBJ_BLOB, Constants.encode(content));
			inserter.flush();
			return id;
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	@Test
	public void testLinksAndSubmodulesAreNotFollowed() throws Exception {
		branch("kinds", repository -> {
			TreeFormatter tree = new TreeFormatter();
			tree.append("link", FileMode.SYMLINK, blob(repository, "../../work/secret"));
			tree.append("module", FileMode.GITLINK, ObjectId.fromString("1".repeat(40)));
			return insert(repository, tree);
		});
		ACell entries = RT.getIn(venue.run(user, "list", "repo", ref("handbook"), "at", "kinds"), "entries");
		assertEquals("link", text(entries, 0, "type"));
		assertEquals("submodule", text(entries, 1, "type"));
		assertEquals("1".repeat(40), text(entries, 1, "commit"));
		ACell link = venue.run(user, "read", "repo", ref("handbook"), "at", "kinds", "path", "link");
		assertEquals("../../work/secret", text(link, "target"));
		assertNull(text(link, "content"));
		venue.refused(GitReader.IS_SUBMODULE, user, "read", "repo", ref("handbook"), "at", "kinds", "path", "module");
	}

	@Test
	public void testVeryDeepFoldersEndInARefusal() throws Exception {
		branch("deep", repository -> {
			TreeFormatter tree = new TreeFormatter();
			tree.append("f", FileMode.REGULAR_FILE, blob(repository, "x"));
			try (ObjectInserter inserter = repository.newObjectInserter()) {
				ObjectId id = inserter.insert(tree);
				for (int i = 0; i < 5000; i++) {
					tree = new TreeFormatter();
					tree.append("d", FileMode.TREE, id);
					id = inserter.insert(tree);
				}
				inserter.flush();
				return id;
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		});
		venue.refused(Budget.TOO_DEEP, user, "show", "repo", ref("handbook"), "at", "deep");
		venue.refused(Budget.TOO_DEEP, user, "diff", "repo", ref("handbook"), "from", "main", "to", "deep");
		venue.refused(Budget.TOO_DEEP, user, "read", "repo", ref("handbook"), "at", "deep", "path", "d/".repeat(200) + "f");
	}

	@Test
	public void testALongComparisonIsStopped() throws Exception {
		Random random = new Random(3);
		for (String name : List.of("slow1", "slow2")) {
			StringBuilder lines = new StringBuilder();
			for (int i = 0; i < 60_000; i++) lines.append(random.nextInt(50)).append('\n');
			branch(name, repository -> {
				TreeFormatter tree = new TreeFormatter();
				tree.append("f", FileMode.REGULAR_FILE, blob(repository, lines.toString()));
				return insert(repository, tree);
			});
		}
		long start = System.currentTimeMillis();
		venue.refused(GitAdapter.OUT_OF_TIME, user, "diff", "repo", ref("handbook"), "from", "slow1", "to", "slow2");
		assertTrue(System.currentTimeMillis() - start < 10_000);
	}

	@Test
	public void testADamagedRepositoryIsReportedAsSuch() throws Exception {
		Path git = changed("damaged");
		try (Stream<Path> files = Files.walk(git.resolve("objects"))) {
			for (Path file : files.filter(Files::isRegularFile).toList()) {
				// Git marks its objects read-only
				assertTrue(file.toFile().setWritable(true));
				Files.write(file, new byte[] {1, 2, 3});
			}
		}
		venue.refused(GitAdapter.UNREADABLE, user, "log", "repo", ref("damaged"));
	}
}
