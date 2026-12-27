package covia.adapter.git;

import static covia.adapter.git.GitFixture.delete;
import static covia.adapter.git.GitFixture.text;
import static covia.adapter.git.GitFixture.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.git.GitFixture.User;
import covia.api.Abilities;
import covia.exception.ConfigurationException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.RequestContext;

/** Lattice repositories through the operations, as a caller sees them. */
public class GitAdapterTest {

	private static final String REPO = "notes";

	private static GitFixture venue;
	private User alice;
	private String first;

	@BeforeAll
	static void boot() throws Exception {
		venue = new GitFixture(Maps.empty(), null, null);
	}

	@AfterAll
	static void shutdown() {
		venue.close();
	}

	@BeforeEach
	void setup() {
		alice = GitFixture.user();
		first = venue.create(alice, REPO);
	}

	private String commit(String branch, String expected, ACell... changes) {
		return venue.commit(alice.ctx(), REPO, branch, expected, changes);
	}

	private void branch(String name) {
		venue.run(alice.ctx(), "create-branch", "repo", REPO, "branch", name);
	}

	private String read(String at, String path) {
		return venue.read(alice.ctx(), REPO, at, path);
	}

	// ========== Files and history ==========

	@Test
	public void testCommitsAndReads() {
		String one = commit("main", first, write("a.txt", "one\n"), write("docs/b.md", "# B\n"));
		String two = commit("main", one, write("a.txt", "two\n"), delete("docs"));

		assertEquals("two\n", read("main", "a.txt"));
		assertEquals("one\n", read(one, "a.txt"), "an earlier commit keeps its files");
		venue.refused(GitReader.NO_PATH, alice.ctx(), "read", "repo", REPO, "path", "docs/b.md");
		venue.refused(GitReader.NOT_A_FILE, alice.ctx(), "read", "repo", REPO, "at", one, "path", "docs");

		ACell top = venue.run(alice.ctx(), "list", "repo", REPO, "at", one);
		assertEquals("[{\"name\":\"a.txt\",\"size\":4,\"type\":\"file\"},{\"name\":\"docs\",\"type\":\"directory\"}]",
			convex.core.util.JSON.toString(sorted(RT.getIn(top, "entries"))));
		assertEquals("b.md", text(venue.run(alice.ctx(), "list", "repo", REPO, "at", one, "path", "/docs/"), "entries", 0, "name"));
		venue.refused(GitReader.NOT_A_FOLDER, alice.ctx(), "list", "repo", REPO, "path", "a.txt");

		ACell shown = venue.run(alice.ctx(), "show", "repo", REPO, "at", two);
		assertEquals(one, text(shown, "parents", 0));
		assertEquals("Change main", text(shown, "message"));
		assertEquals("Covia", text(shown, "author", "name"));
		assertNull(text(shown, "author", "email"));
		assertEquals(List.of("a.txt modified", "docs/b.md deleted"), changes(shown));
		assertEquals(List.of("a.txt added", "docs/b.md added"),
			changes(venue.run(alice.ctx(), "show", "repo", REPO, "at", one)));

		ACell diff = venue.run(alice.ctx(), "diff", "repo", REPO, "from", one, "paths", Vectors.of("a.txt"));
		assertEquals(two, text(diff, "to"));
		assertTrue(text(diff, "diff").contains("-one\n+two\n"), text(diff, "diff"));
		assertEquals(List.of("a.txt modified"), changes(diff));
	}

	private static List<String> changes(ACell result) {
		List<String> changes = new ArrayList<>();
		for (ACell change : (AVector<?>) RT.getIn(result, "changes")) changes.add(text(change, "path") + " " + text(change, "status"));
		return changes;
	}

	/** The entries with their fields in one order, whatever the map's own. */
	private static AVector<ACell> sorted(ACell entries) {
		AVector<ACell> sorted = Vectors.empty();
		for (ACell entry : (AVector<?>) entries) {
			var map = convex.core.data.Index.<convex.core.data.AString, ACell>none();
			for (String field : List.of("name", "type", "size")) {
				ACell value = RT.getIn(entry, field);
				if (value != null) map = map.assoc(Strings.create(field), value);
			}
			sorted = sorted.conj(map);
		}
		return sorted;
	}

	@Test
	public void testHistoryInPages() {
		String at = first;
		List<String> all = new ArrayList<>(List.of(first));
		for (int i = 0; i < 5; i++) {
			at = commit("main", at, write((i % 2 == 0) ? "even" : "odd", "v" + i));
			all.addFirst(at);
		}
		List<String> found = new ArrayList<>();
		String after = null;
		int pages = 0;
		do {
			ACell page = (after == null) ? venue.run(alice.ctx(), "log", "repo", REPO, "limit", 2)
				: venue.run(alice.ctx(), "log", "repo", REPO, "limit", 2, "after", after);
			for (ACell commit : (AVector<?>) RT.getIn(page, "commits")) found.add(text(commit, "commit"));
			after = text(page, "next");
			pages++;
		} while (after != null);
		assertEquals(all, found);
		assertEquals(3, pages);

		ACell even = venue.run(alice.ctx(), "log", "repo", REPO, "path", "even");
		assertEquals(3, RT.count(RT.getIn(even, "commits")));
		assertEquals(all.get(1), text(even, "commits", 0, "parents", 0), "a commit's own parent, in this history or not");
		venue.refused(GitAdapter.BAD_LIMIT, alice.ctx(), "log", "repo", REPO, "limit", 501);
		venue.refused(GitReader.NO_VERSION, alice.ctx(), "log", "repo", REPO, "after", "0".repeat(40));
	}

	@Test
	public void testContentForms() {
		String at = commit("main", first,
			Maps.of("path", "v.json", "value", Maps.of("n", 1)),
			Maps.of("path", "b.bin", "bytes", "AAEC/w=="));
		assertEquals("1", text(venue.run(alice.ctx(), "read", "repo", REPO, "path", "v.json", "mode", "json"), "value", "n"));
		assertEquals("AAEC/w==", text(venue.run(alice.ctx(), "read", "repo", REPO, "path", "b.bin", "mode", "bytes"), "content"));
		ACell auto = venue.run(alice.ctx(), "read", "repo", REPO, "path", "b.bin");
		assertEquals("binary", text(auto, "encoding"));
		assertNull(text(auto, "content"));
		assertEquals(at, text(auto, "commit"));
	}

	@Test
	public void testAuthors() {
		ACell given = Maps.of("name", "Ada", "email", "ada@example.com");
		venue.run(alice.ctx(), "create-repository", "repo", "signed", "branch", "trunk", "author", given);
		ACell log = venue.run(alice.ctx(), "log", "repo", "signed");
		assertEquals("ada@example.com", text(log, "commits", 0, "author", "email"));
		String at = text(log, "commits", 0, "commit");
		String next = venue.commit(alice.ctx(), "signed", "trunk", at, write("a", "a"));
		assertEquals("Ada", text(venue.run(alice.ctx(), "show", "repo", "signed"), "author", "name"));
		venue.run(alice.ctx(), "commit", "repo", "signed", "branch", "trunk", "expected", next, "message", "m",
			"changes", Vectors.of(write("a", "b")), "author", Maps.of("name", "Bob"));
		assertEquals("Bob", text(venue.run(alice.ctx(), "show", "repo", "signed"), "author", "name"));
	}

	@Test
	public void testRefusedCommitsChangeNothing() {
		String at = commit("main", first, write("a.txt", "a"), write("dir/b.txt", "b"));
		record Refusal(String message, ACell... changes) {}
		for (Refusal refusal : List.of(
				new Refusal(GitWriter.NO_CHANGES),
				new Refusal(GitWriter.CHANGES_NOTHING, write("a.txt", "a")),
				new Refusal(GitWriter.DUPLICATE_PATH, write("c", "1"), write("/c", "2")),
				new Refusal(GitWriter.FOLDER_THERE, write("dir", "x")),
				new Refusal(GitWriter.FILE_THERE, write("a.txt/x", "x")),
				new Refusal(GitWriter.FILE_THERE, write("n", "x"), write("n/m", "x")),
				new Refusal(GitReader.NO_PATH, delete("nothing")),
				new Refusal(GitReader.BAD_PATH, write("../x", "x")),
				new Refusal(GitReader.BAD_PATH, write("a//x", "x")),
				new Refusal(GitReader.BAD_PATH, write("a\\x", "x")),
				new Refusal(GitWriter.UNSAFE_NAME, write(".git/config", "x")),
				new Refusal(GitWriter.UNSAFE_NAME, write("sub/.GIT/hooks/x", "x")),
				new Refusal(GitWriter.UNSAFE_NAME, write("GIT~1/config", "x")),
				new Refusal(GitWriter.UNSAFE_NAME, write("aux.txt", "x")),
				new Refusal(GitAdapter.BAD_CHANGE, Maps.of("path", "x")),
				new Refusal(GitAdapter.BAD_CHANGE, Maps.of("path", "x", "content", "x", "delete", true)))) {
			venue.refused(refusal.message(), alice.ctx(), "commit", "repo", REPO, "branch", "main", "expected", at,
				"message", "m", "changes", Vectors.create(refusal.changes()));
		}
		assertEquals(at, tip("main"));
		// A file and a folder can change places in one commit
		commit("main", at, delete("dir"), write("dir", "now a file"), delete("a.txt"), write("a.txt/x", "now a folder"));
		assertEquals("now a file", read("main", "dir"));
		assertEquals("now a folder", read("main", "a.txt/x"));
	}

	private String tip(String branch) {
		for (ACell entry : (AVector<?>) RT.getIn(venue.run(alice.ctx(), "branches", "repo", REPO), "branches")) {
			if (branch.equals(text(entry, "name"))) return text(entry, "commit");
		}
		return null;
	}

	@Test
	public void testOneOfTwoCommitsFromOnePlaceWins() {
		commit("main", first, write("a", "1"));
		venue.refused(GitStore.MOVED, alice.ctx(), "commit", "repo", REPO, "branch", "main", "expected", first,
			"message", "m", "changes", Vectors.of(write("a", "2")));
		assertEquals("1", read("main", "a"));
	}

	@Test
	public void testConcurrentCommitsKeepOneWinnerEachRound() {
		String at = first;
		for (int round = 0; round < 5; round++) {
			String expected = at;
			List<CompletableFuture<Boolean>> tries = new ArrayList<>();
			for (int i = 0; i < 8; i++) {
				String content = round + "-" + i;
				tries.add(CompletableFuture.supplyAsync(() -> {
					Job job = venue.engine.jobs().invokeOperation("v/ops/git/commit", Maps.of("repo", REPO, "branch", "main",
						"expected", expected, "message", "m", "changes", Vectors.of(write("a", content))), alice.ctx());
					try {
						job.awaitResult(30_000);
					} catch (covia.exception.CoviaException e) {
						// Counted by its status
					}
					return job.getStatus() == Status.COMPLETE;
				}, AAdapter.VIRTUAL_EXECUTOR));
			}
			assertEquals(1, tries.stream().filter(CompletableFuture::join).count());
			at = tip("main");
			assertNotEquals(expected, at);
		}
		assertEquals(6, RT.count(RT.getIn(venue.run(alice.ctx(), "log", "repo", REPO), "commits")));
	}

	// ========== Branches, tags and merges ==========

	@Test
	public void testMerge() {
		String base = commit("main", first, write("a", "1\n2\n3\n4\n5\n"), write("b", "b"));
		branch("agent/work");
		String theirs = commit("agent/work", base, write("a", "1\n2\n3\n4\nfive\n"));

		ACell forward = merge("main", "agent/work", base);
		assertEquals(theirs, text(forward, "commit"), "a branch that only has to catch up moves");
		assertEquals(theirs, text(merge("main", "agent/work", theirs), "commit"), "nothing to merge");

		String ours = commit("main", theirs, write("a", "one\n2\n3\n4\nfive\n"));
		theirs = commit("agent/work", theirs, write("b", "bee"));
		ACell merged = merge("main", "agent/work", ours);
		assertEquals("true", text(merged, "merged"));
		assertEquals("one\n2\n3\n4\nfive\n", read("main", "a"));
		assertEquals("bee", read("main", "b"));
		ACell shown = venue.run(alice.ctx(), "show", "repo", REPO);
		assertEquals(ours, text(shown, "parents", 0));
		assertEquals(theirs, text(shown, "parents", 1));
		assertEquals("Merge agent/work into main", text(shown, "message"));
		assertEquals(List.of("b modified"), changes(shown));
	}

	private ACell merge(String into, String from, String expected, ACell... resolutions) {
		return venue.run(alice.ctx(), "merge", "repo", REPO, "into", into, "from", from, "expected", expected,
			"resolutions", Vectors.create(resolutions));
	}

	@Test
	public void testConflicts() {
		String base = commit("main", first, write("a", "base"), write("b", "base"), write("c", "base"), write("d", "same"));
		branch("other");
		commit("other", base, write("a", "theirs"), write("b", "theirs"), delete("c"), write("new", "new"));
		String ours = commit("main", base, write("a", "ours"), delete("b"), write("c", "ours"));

		ACell stopped = merge("main", "other", ours);
		assertEquals("false", text(stopped, "merged"));
		assertEquals(Vectors.of("a", "b", "c"), RT.getIn(stopped, "conflicts"));
		assertEquals(ours, tip("main"), "a merge in conflict changes nothing");
		assertEquals(Vectors.of("b", "c"), RT.getIn(merge("main", "other", ours, write("a", "both")), "conflicts"));
		venue.refused(GitWriter.NOT_IN_CONFLICT, alice.ctx(), "merge", "repo", REPO, "into", "main", "from", "other",
			"expected", ours, "resolutions", Vectors.of(write("d", "x")));
		assertEquals(ours, tip("main"));

		assertEquals("true", text(merge("main", "other", ours, write("a", "both"), delete("b"), write("c", "kept")), "merged"));
		assertEquals("both", read("main", "a"));
		venue.refused(GitReader.NO_PATH, alice.ctx(), "read", "repo", REPO, "path", "b");
		assertEquals("kept", read("main", "c"));
		assertEquals("new", read("main", "new"));
	}

	@Test
	public void testBranchesAndTags() {
		String at = commit("main", first, write("a", "1"));
		branch("fix");
		venue.refused(GitStore.NAME_TAKEN, alice.ctx(), "create-branch", "repo", REPO, "branch", "fix");
		venue.refused(GitStore.NAME_CLASH, alice.ctx(), "create-branch", "repo", REPO, "branch", "fix/one");
		venue.refused(GitReader.NO_VERSION, alice.ctx(), "create-branch", "repo", REPO, "branch", "x", "from", "nothing");
		for (String name : List.of("", "tags/x", "heads/x", "refs/heads/x", "HEAD", "-x", "a..b", "a b", "a%2fb", "a//b",
				"x.lock", "a".repeat(40))) {
			venue.refused(null, alice.ctx(), "create-branch", "repo", REPO, "branch", name);
		}
		String gone = commit("fix", at, write("a", "2"));

		venue.run(alice.ctx(), "create-tag", "repo", REPO, "name", "v1");
		venue.run(alice.ctx(), "create-tag", "repo", REPO, "name", "v2", "at", at, "message", "Second");
		venue.refused(GitStore.NAME_TAKEN, alice.ctx(), "create-tag", "repo", REPO, "name", "v1", "at", "fix");
		ACell all = venue.run(alice.ctx(), "branches", "repo", REPO);
		assertEquals("main", text(all, "default"));
		assertEquals(2, RT.count(RT.getIn(all, "branches")));
		assertEquals(at, text(all, "tags", 1, "commit"), "a tag answers with the commit it names");
		assertEquals("1", read("tags/v2", "a"));

		venue.refused(GitAdapter.DEFAULT_BRANCH_KEPT, alice.ctx(), "delete-branch", "repo", REPO, "branch", "main", "expected", at);
		venue.refused(GitStore.MOVED, alice.ctx(), "delete-branch", "repo", REPO, "branch", "fix", "expected", at);
		long before = size();
		venue.run(alice.ctx(), "delete-branch", "repo", REPO, "branch", "fix", "expected", gone);
		assertTrue(size() < before, "what only the branch led to is gone");
		venue.refused(GitReader.NO_VERSION, alice.ctx(), "read", "repo", REPO, "at", gone, "path", "a");
		assertEquals("1", read("tags/v1", "a"), "what a tag leads to stays");
	}

	private long size() {
		return RT.ensureLong(RT.getIn(venue.run(alice.ctx(), "list-repositories"), "repositories", 0, "size")).longValue();
	}

	// ========== Repositories ==========

	@Test
	public void testRepositories() {
		venue.refused(GitStore.REPOSITORY_EXISTS, alice.ctx(), "create-repository", "repo", REPO);
		for (String name : List.of("", ".hidden", "a/b", "a b", "a%2fb", "x".repeat(101))) {
			venue.refused(GitAdapter.BAD_REPOSITORY, alice.ctx(), "create-repository", "repo", name);
		}
		assertEquals("[\"notes\"]", names(alice.ctx()));
		assertEquals("[]", names(GitFixture.user().ctx()), "nobody sees another's repositories");
		venue.run(alice.ctx(), "delete-repository", "repo", REPO);
		venue.refused(GitStore.NO_REPOSITORY, alice.ctx(), "delete-repository", "repo", REPO);
		venue.refused(GitStore.NO_REPOSITORY, alice.ctx(), "branches", "repo", REPO);
		assertEquals("[]", names(alice.ctx()));
	}

	private static String names(RequestContext ctx) {
		AVector<ACell> names = Vectors.empty();
		for (ACell repo : (AVector<?>) RT.getIn(venue.run(ctx, "list-repositories"), "repositories")) names = names.conj(RT.getIn(repo, "name"));
		return convex.core.util.JSON.toString(names);
	}

	@Test
	public void testDeletedUserLeavesNothing() {
		assertNotNull(venue.engine.adapterState("git").read("users/" + alice.did()));
		venue.engine.deleteUser(venue.engine.venueContext(), alice.did());
		assertNull(venue.engine.adapterState("git").read("users/" + alice.did()));
	}

	// ========== Rights ==========

	@Test
	public void testAnotherUserNeedsAGrant() {
		commit("main", first, write("a", "secret"));
		User bob = GitFixture.user();
		String repo = alice.did() + "/git/" + REPO;
		for (Map.Entry<String, Object[]> op : Map.<String, Object[]>of(
				"branches", new Object[] {}, "log", new Object[] {}, "list", new Object[] {},
				"read", new Object[] {"path", "a"}, "diff", new Object[] {"from", "main"},
				"delete-repository", new Object[] {},
				"create-branch", new Object[] {"branch", "x"},
				"create-tag", new Object[] {"name", "x"}).entrySet()) {
			List<Object> fields = new ArrayList<>(List.of("repo", repo));
			fields.addAll(List.of(op.getValue()));
			venue.refused("Access denied", bob.ctx(), op.getKey(), fields.toArray());
		}
		venue.refused("Access denied", bob.ctx(), "branches", "repo", alice.did() + "/git/nothing");

		RequestContext reader = venue.granted(bob, alice, "git/" + REPO, Capability.CRUD_READ);
		assertEquals("secret", venue.read(reader, repo, "main", "a"));
		venue.refused("Access denied", reader, "commit", "repo", repo, "branch", "main", "expected", tip("main"),
			"message", "m", "changes", Vectors.of(write("a", "x")));
		venue.refused("Access denied", reader, "create-repository", "repo", alice.did() + "/git/more");
	}

	@Test
	public void testAGrantCanNameOneBranch() {
		String at = commit("main", first, write("a", "1"));
		branch("open");
		User bob = GitFixture.user();
		String repo = alice.did() + "/git/" + REPO;
		RequestContext reader = venue.granted(bob, alice, "git/" + REPO + "/heads/open", Capability.CRUD_READ);
		assertEquals("1", venue.read(reader, repo, "open", "a"));
		venue.refused("Access denied", reader, "read", "repo", repo, "at", "main", "path", "a");
		venue.refused("Access denied", reader, "read", "repo", repo, "path", "a");
		venue.refused("Access denied", reader, "read", "repo", repo, "at", at, "path", "a");
		venue.refused("Access denied", reader, "diff", "repo", repo, "from", "open", "to", "main");
	}

	@Test
	public void testAnAgentCanBeLimitedToItsBranches() {
		String at = commit("main", first, write("a", "1"));
		RequestContext agent = alice.ctx().withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops"), Abilities.INVOKE),
			Capability.create(Strings.create("git/" + REPO), Capability.CRUD_READ),
			Capability.create(Strings.create("git/" + REPO + "/heads/agent"), Capability.CRUD_WRITE)));
		venue.run(agent, "create-branch", "repo", REPO, "branch", "agent/one");
		String mine = venue.commit(agent, REPO, "agent/one", at, write("a", "2"));
		venue.refused("requires crud/write", agent, "commit", "repo", REPO, "branch", "main", "expected", at, "message", "m",
			"changes", Vectors.of(write("a", "3")));
		venue.refused("requires crud/write", agent, "merge", "repo", REPO, "into", "main", "from", "agent/one", "expected", at);
		venue.refused("requires crud/write", agent, "create-branch", "repo", REPO, "branch", "other");
		venue.refused("requires crud/write", agent, "create-tag", "repo", REPO, "name", "v1");
		venue.refused("requires crud/delete", agent, "delete-branch", "repo", REPO, "branch", "agent/one", "expected", mine);
		venue.refused("requires crud/delete", agent, "delete-repository", "repo", REPO);
		assertEquals(at, tip("main"));
		RequestContext elsewhere = alice.ctx().withCaps(Vectors.of(
			Capability.create(Strings.create("v/ops"), Abilities.INVOKE), Capability.create(Strings.create("w/"), Capability.CRUD)));
		venue.refused("requires crud/read", elsewhere, "list-repositories");
		venue.refused("requires crud/read", elsewhere, "log", "repo", REPO);
	}

	@Test
	public void testContentReferencesAreReadAsTheCaller() {
		User bob = GitFixture.user();
		Job job = venue.engine.jobs().invokeOperation("v/ops/dlfs/create-drive", Maps.of("drive", "docs"), alice.ctx());
		job.awaitResult(30_000);
		venue.engine.jobs().invokeOperation("v/ops/dlfs/write",
			Maps.of("drive", "docs", "path", "a.txt", "content", "from a drive"), alice.ctx()).awaitResult(30_000);
		String at = commit("main", first, Maps.of("path", "a", "contentRef", "dlfs/docs/a.txt"));
		assertEquals("from a drive", read("main", "a"));

		// A grant to write Alice's branch is no way to read her drive into it
		RequestContext writer = venue.granted(bob, alice, "git/" + REPO, Capability.CRUD);
		venue.refused("Access denied", writer, "commit", "repo", alice.did() + "/git/" + REPO, "branch", "main",
			"expected", at, "message", "m",
			"changes", Vectors.of(Maps.of("path", "b", "contentRef", alice.did() + "/dlfs/docs/a.txt")));
	}

	@Test
	public void testPublicPrincipalHasNone() {
		RequestContext anonymous = RequestContext.of(venue.engine.publicPrincipal());
		venue.refused(GitAdapter.PUBLIC_HAS_NONE, anonymous, "create-repository", "repo", "shared");
	}

	// ========== Limits ==========

	@Test
	public void testLimits() throws Exception {
		try (GitFixture small = new GitFixture(Maps.of("depth", 3, "fileBytes", 1000, "changes", 3, "commitBytes", 1500,
				"entries", 20, "outputBytes", 60, "repositoryBytes", 5000, "userBytes", 6000), null, null)) {
			User user = GitFixture.user();
			String at = small.create(user, "r");
			record Refusal(String message, ACell... changes) {}
			for (Refusal refusal : List.of(
					new Refusal(Budget.TOO_DEEP, write("a/b/c/d", "x")),
					new Refusal(GitReader.FILE_TOO_LARGE, write("a", "x".repeat(1001))),
					new Refusal(GitWriter.TOO_MANY_CHANGES, write("a", "x"), write("b", "x"), write("c", "x"), write("d", "x")),
					new Refusal(GitWriter.COMMIT_TOO_LARGE, write("a", "x".repeat(900)), write("b", "x".repeat(900))))) {
				small.refused(refusal.message(), user.ctx(), "commit", "repo", "r", "branch", "main", "expected", at,
					"message", "m", "changes", Vectors.create(refusal.changes()));
			}
			at = small.commit(user.ctx(), "r", "main", at, write("a", "a line\n".repeat(20)));
			ACell diff = small.run(user.ctx(), "diff", "repo", "r", "from", text(small.run(user.ctx(), "show", "repo", "r"), "parents", 0));
			assertEquals("true", text(diff, "truncated"));
			assertEquals(60, text(diff, "diff").length());

			// Bytes that do not compress fill the repository
			java.util.Random random = new java.util.Random(7);
			int full = 0;
			for (int i = 0; i < 6 && full == 0; i++) {
				byte[] bytes = new byte[900];
				random.nextBytes(bytes);
				ACell change = Maps.of("path", "f" + i, "bytes", java.util.Base64.getEncoder().encodeToString(bytes));
				if (i < 4) at = small.commit(user.ctx(), "r", "main", at, change);
				else {
					small.refused(GitStore.REPOSITORY_FULL, user.ctx(), "commit", "repo", "r", "branch", "main", "expected", at,
						"message", "m", "changes", Vectors.of(change));
					full = i;
				}
			}
			String other = small.create(user, "s");
			byte[] bytes = new byte[1000];
			random.nextBytes(bytes);
			small.refused(GitStore.USER_FULL, user.ctx(), "commit", "repo", "s", "branch", "main", "expected", other,
				"message", "m", "changes", Vectors.of(Maps.of("path", "f", "bytes", java.util.Base64.getEncoder().encodeToString(bytes))));
		}
	}

	@Test
	public void testBadSettings() {
		GitAdapter adapter = new GitAdapter();
		for (ACell limits : List.<ACell>of(Strings.create("x"), Maps.of("depth", 0), Maps.of("depth", GitLimits.MAX_DEPTH + 1),
				Maps.of("fileBytes", "big"))) {
			org.junit.jupiter.api.Assertions.assertThrows(ConfigurationException.class,
				() -> adapter.configure(Maps.of("limits", limits), false));
		}
		org.junit.jupiter.api.Assertions.assertThrows(ConfigurationException.class,
			() -> adapter.configure(Maps.of("limits", Maps.of("dpeth", 1)), true));
		assertFalse(GitLimits.of(Maps.of("depth", 5), true).equals(GitLimits.DEFAULT));
	}
}
