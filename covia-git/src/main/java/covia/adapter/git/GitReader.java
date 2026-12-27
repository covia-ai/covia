package covia.adapter.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.AndTreeFilter;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.PathFilterGroup;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;

/** The read operations over either kind of repository. */
final class GitReader {

	static final AString K_AUTHOR = Strings.intern("author");
	static final AString K_BRANCH = Strings.intern("branch");
	static final AString K_BRANCHES = Strings.intern("branches");
	static final AString K_CHANGES = Strings.intern("changes");
	static final AString K_COMMIT = Strings.intern("commit");
	static final AString K_COMMITS = Strings.intern("commits");
	static final AString K_COMMITTER = Strings.intern("committer");
	static final AString K_DEFAULT = Strings.intern("default");
	static final AString K_DIFF = Strings.intern("diff");
	static final AString K_EMAIL = Strings.intern("email");
	static final AString K_ENTRIES = Strings.intern("entries");
	static final AString K_FROM = Strings.intern("from");
	static final AString K_MESSAGE = Strings.intern("message");
	static final AString K_NEXT = Strings.intern("next");
	static final AString K_PARENTS = Strings.intern("parents");
	static final AString K_SIZE = Strings.intern("size");
	static final AString K_STATUS = Strings.intern("status");
	static final AString K_TAGS = Strings.intern("tags");
	static final AString K_TARGET = Strings.intern("target");
	static final AString K_TIME = Strings.intern("time");
	static final AString K_TO = Strings.intern("to");
	static final AString K_TRUNCATED = Strings.intern("truncated");
	static final AString K_TYPE = Strings.intern("type");

	/** Refusal of a version that is not in the repository, before it. */
	static final String NO_VERSION = "No such branch, tag or commit in this repository: ";

	/** Refusal of a path that is not in the version, before it. */
	static final String NO_PATH = "No such file or folder in this version: ";

	/** Refusal to list a file, before its path. */
	static final String NOT_A_FOLDER = "This is not a folder; use git:read to read a file: ";

	/** Refusal to read a folder, before its path. */
	static final String NOT_A_FILE = "This is a folder; use git:list to see what is in it: ";

	/** Refusal to read a submodule, before its path. */
	static final String IS_SUBMODULE = "This is a submodule, whose files are in another repository: ";

	/** Refusal of a file over the limit, before the limit in bytes. */
	static final String FILE_TOO_LARGE = "The file is larger than Git operations take on this venue. The limit, in bytes, is ";

	/** Refusal of a path not written as Git names one. */
	static final String BAD_PATH = "A path is relative to the repository and uses '/', with no empty, '.' or '..' part: ";

	private static final String TAGS = "tags/";

	private static final Pattern COMMIT_ID = Pattern.compile("[0-9a-f]{40}");

	private final Repository repository;
	private final GitLimits limits;

	GitReader(Repository repository, GitLimits limits) {
		this.repository = repository;
		this.limits = limits;
	}

	// ========== Versions ==========

	static boolean isCommitId(String name) {
		return COMMIT_ID.matcher(name).matches();
	}

	/**
	 * The commit a caller names: a full id, {@code tags/<name>} or a branch; null
	 * means the default branch.
	 */
	RevCommit commit(RevWalk walk, String version) throws IOException {
		ObjectId id = null;
		if (version == null) {
			id = repository.resolve(Constants.HEAD);
		} else if (isCommitId(version)) {
			id = ObjectId.fromString(version);
		} else {
			String name = (version.startsWith(TAGS) ? Constants.R_REFS : Constants.R_HEADS) + version;
			// JGit looks a name up as a file, so one that is no name could reach another file
			Ref ref = Repository.isValidRefName(name) ? repository.exactRef(name) : null;
			if (ref != null) id = ref.getObjectId();
		}
		String named = (version == null) ? Constants.HEAD : version;
		if (id == null) throw new NotFoundException(NO_VERSION + named, named);
		try {
			return walk.parseCommit(id);
		} catch (MissingObjectException | IncorrectObjectTypeException e) {
			throw new NotFoundException(NO_VERSION + named, named);
		}
	}

	ACell branches() throws IOException {
		try (RevWalk walk = new RevWalk(repository)) {
			String full = repository.getFullBranch();
			AMap<AString, ACell> result = Maps.of(
				K_BRANCHES, names(walk, Constants.R_HEADS), K_TAGS, names(walk, Constants.R_TAGS));
			return (full != null && full.startsWith(Constants.R_HEADS))
				? result.assoc(K_DEFAULT, Strings.create(Repository.shortenRefName(full))) : result;
		}
	}

	private AVector<ACell> names(RevWalk walk, String prefix) throws IOException {
		Budget budget = new Budget(limits);
		AVector<ACell> names = Vectors.empty();
		for (Ref ref : repository.getRefDatabase().getRefsByPrefix(prefix)) {
			budget.visit(0);
			if (ref.getObjectId() == null) continue;
			try {
				names = names.conj(Maps.of(Fields.NAME, ref.getName().substring(prefix.length()),
					K_COMMIT, walk.parseCommit(ref.getObjectId()).name()));
			} catch (MissingObjectException | IncorrectObjectTypeException e) {
				// Git also lets a tag name a file or a folder, which is no version
			}
		}
		return names;
	}

	// ========== History ==========

	/** Commits from {@code at} back, those that change {@code path} if given, resuming after the commit {@code after}. */
	ACell log(String at, String path, long limit, String after) throws IOException {
		try (RevWalk walk = new RevWalk(repository)) {
			walk.markStart(commit(walk, at));
			if (path != null) walk.setTreeFilter(AndTreeFilter.create(PathFilter.create(path), TreeFilter.ANY_DIFF));
			walk.setRewriteParents(false);
			if (after != null) {
				RevCommit skipped = walk.next();
				while (skipped != null && !skipped.name().equals(after)) {
					requireTime();
					skipped = walk.next();
				}
				if (skipped == null) throw new NotFoundException(NO_VERSION + after, after);
			}
			AVector<ACell> commits = Vectors.empty();
			String last = null;
			while (commits.count() < limit) {
				requireTime();
				RevCommit commit = walk.next();
				if (commit == null) return Maps.of(K_COMMITS, commits);
				last = commit.name();
				walk.parseBody(commit);
				commits = commits.conj(describe(commit));
			}
			AMap<AString, ACell> result = Maps.of(K_COMMITS, commits);
			return (walk.next() == null) ? result : result.assoc(K_NEXT, Strings.create(last));
		}
	}

	/** Ends this work once its time is up, which its thread is interrupted to say. */
	private static void requireTime() throws java.io.InterruptedIOException {
		if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
	}

	private static AMap<AString, ACell> describe(RevCommit commit) {
		AVector<ACell> parents = Vectors.empty();
		for (RevCommit parent : commit.getParents()) parents = parents.conj(Strings.create(parent.name()));
		PersonIdent author = commit.getAuthorIdent();
		PersonIdent committer = commit.getCommitterIdent();
		AMap<AString, ACell> result = Maps.of(K_COMMIT, commit.name(), K_PARENTS, parents,
			K_AUTHOR, person(author), K_MESSAGE, commit.getFullMessage());
		return committer.equals(author) ? result : result.assoc(K_COMMITTER, person(committer));
	}

	private static AMap<AString, ACell> person(PersonIdent person) {
		AMap<AString, ACell> result = Maps.of(Fields.NAME, person.getName(),
			K_TIME, CVMLong.create(person.getWhenAsInstant().toEpochMilli()));
		return person.getEmailAddress().isEmpty() ? result
			: result.assoc(K_EMAIL, Strings.create(person.getEmailAddress()));
	}

	/** One commit, with the files it changed from its first parent. */
	ACell show(String at) throws IOException {
		try (RevWalk walk = new RevWalk(repository); DiffFormatter diff = formatter(new ByteArrayOutputStream(), List.of())) {
			RevCommit commit = commit(walk, at);
			RevCommit parent = (commit.getParentCount() == 0) ? null : walk.parseCommit(commit.getParent(0));
			return withChanges(describe(commit), scan(diff, walk.getObjectReader(), parent, commit));
		}
	}

	/** What changed between two versions: the files, and the text of the changes as far as it fits. */
	ACell diff(String from, String to, List<String> paths) throws IOException {
		Capped out = new Capped(limits.outputBytes());
		try (RevWalk walk = new RevWalk(repository); DiffFormatter diff = formatter(out, paths)) {
			RevCommit before = commit(walk, from);
			RevCommit after = commit(walk, to);
			List<DiffEntry> entries = scan(diff, walk.getObjectReader(), before, after);
			for (DiffEntry entry : entries) {
				requireTime();
				if (out.full) break;
				diff.format(entry);
			}
			diff.flush();
			AMap<AString, ACell> result = withChanges(
				Maps.of(K_FROM, before.name(), K_TO, after.name(), K_DIFF, out.text()), entries);
			return out.full ? result.assoc(K_TRUNCATED, CVMBool.TRUE) : result;
		}
	}

	private DiffFormatter formatter(ByteArrayOutputStream out, List<String> paths) {
		DiffFormatter diff = new DiffFormatter(out);
		diff.setRepository(repository);
		diff.setDetectRenames(false);
		diff.setBinaryFileThreshold((int) limits.fileBytes());
		TreeFilter budget = new Budget(limits);
		diff.setPathFilter(paths.isEmpty() ? budget
			: AndTreeFilter.create(PathFilterGroup.createFromStrings(paths), budget));
		return diff;
	}

	private static List<DiffEntry> scan(DiffFormatter diff, ObjectReader reader, RevCommit before, RevCommit after)
			throws IOException {
		return diff.scan((before == null) ? new EmptyTreeIterator() : tree(reader, before), tree(reader, after));
	}

	private static CanonicalTreeParser tree(ObjectReader reader, RevCommit commit) throws IOException {
		CanonicalTreeParser tree = new CanonicalTreeParser();
		tree.reset(reader, commit.getTree());
		return tree;
	}

	private AMap<AString, ACell> withChanges(AMap<AString, ACell> result, List<DiffEntry> entries) {
		AVector<ACell> changes = Vectors.empty();
		for (DiffEntry entry : entries.subList(0, (int) Math.min(entries.size(), limits.changes()))) {
			boolean deleted = entry.getChangeType() == DiffEntry.ChangeType.DELETE;
			String status = switch (entry.getChangeType()) {
				case ADD, COPY -> "added";
				case DELETE -> "deleted";
				case MODIFY, RENAME -> "modified";
			};
			changes = changes.conj(Maps.of(Fields.PATH, deleted ? entry.getOldPath() : entry.getNewPath(), K_STATUS, status));
		}
		result = result.assoc(K_CHANGES, changes);
		return (changes.count() < entries.size()) ? result.assoc(K_TRUNCATED, CVMBool.TRUE) : result;
	}

	/** Keeps the first {@code limit} bytes, whole characters only. */
	private static final class Capped extends ByteArrayOutputStream {
		private final long limit;
		boolean full;

		Capped(long limit) {
			this.limit = limit;
		}

		@Override public synchronized void write(int b) {
			if (count < limit) super.write(b);
			else full = true;
		}

		@Override public synchronized void write(byte[] b, int offset, int length) {
			int room = (int) Math.min(length, limit - count);
			super.write(b, offset, room);
			if (room < length) full = true;
		}

		String text() {
			int end = count;
			// A character cut short at the limit is left out
			if (full) while (end > 0 && (buf[end - 1] & 0xC0) == 0x80) end--;
			if (full && end > 0 && (buf[end - 1] & 0xC0) == 0xC0) end--;
			return new String(buf, 0, end, StandardCharsets.UTF_8);
		}
	}

	// ========== Files ==========

	/** A path as Git writes it, with nothing to normalise. */
	static String requirePath(String path, GitLimits limits) {
		String[] parts = path.split("/", -1);
		Budget.requireDepth(parts.length, limits);
		for (String part : parts) {
			if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf('\\') >= 0 || part.indexOf('\0') >= 0) {
				throw new InvalidInputException(BAD_PATH + path);
			}
		}
		return path;
	}

	/** What is in a folder; an empty path is the repository's top folder. */
	ACell list(String at, String path) throws IOException {
		try (RevWalk walk = new RevWalk(repository)) {
			RevCommit commit = commit(walk, at);
			ObjectId folder = commit.getTree();
			if (!path.isEmpty()) {
				try (TreeWalk found = find(walk.getObjectReader(), commit, path)) {
					if (!found.isSubtree()) throw new InvalidInputException(NOT_A_FOLDER + path);
					folder = found.getObjectId(0);
				}
			}
			AVector<ACell> entries = Vectors.empty();
			boolean truncated = false;
			try (TreeWalk entry = new TreeWalk(walk.getObjectReader())) {
				entry.addTree(folder);
				while (entry.next()) {
					if (entries.count() >= limits.changes()) {
						truncated = true;
						break;
					}
					entries = entries.conj(entry(walk.getObjectReader(), entry));
				}
			}
			AMap<AString, ACell> result = Maps.of(K_COMMIT, commit.name(), K_ENTRIES, entries);
			return truncated ? result.assoc(K_TRUNCATED, CVMBool.TRUE) : result;
		}
	}

	private static ACell entry(ObjectReader reader, TreeWalk entry) throws IOException {
		FileMode mode = entry.getFileMode(0);
		String type = type(mode);
		AMap<AString, ACell> result = Maps.of(Fields.NAME, entry.getNameString(), K_TYPE, type);
		AnyObjectId id = entry.getObjectId(0);
		if (mode == FileMode.GITLINK) return result.assoc(K_COMMIT, Strings.create(id.name()));
		if (mode == FileMode.TREE) return result;
		return result.assoc(K_SIZE, CVMLong.create(reader.getObjectSize(id, Constants.OBJ_BLOB)));
	}

	/** An entry's kind as callers see it: {@code file}, {@code directory}, {@code link} or {@code submodule}. */
	private static String type(FileMode mode) {
		if (mode == FileMode.TREE) return "directory";
		if (mode == FileMode.SYMLINK) return "link";
		if (mode == FileMode.GITLINK) return "submodule";
		return "file";
	}

	private static TreeWalk find(ObjectReader reader, RevCommit commit, String path) throws IOException {
		TreeWalk found = TreeWalk.forPath(reader, path, commit.getTree());
		if (found == null) throw new NotFoundException(NO_PATH + path, path);
		return found;
	}

	/** A file in one version: its bytes, the commit, and whether it is a link, whose bytes are its target. */
	record GitFile(String commit, byte[] bytes, boolean link) {}

	GitFile read(String at, String path) throws IOException {
		try (RevWalk walk = new RevWalk(repository)) {
			RevCommit commit = commit(walk, at);
			ObjectReader reader = walk.getObjectReader();
			try (TreeWalk found = find(reader, commit, path)) {
				FileMode mode = found.getFileMode(0);
				if (mode == FileMode.TREE) throw new InvalidInputException(NOT_A_FILE + path);
				if (mode == FileMode.GITLINK) throw new InvalidInputException(IS_SUBMODULE + path);
				ObjectId id = found.getObjectId(0);
				if (reader.getObjectSize(id, Constants.OBJ_BLOB) > limits.fileBytes()) {
					throw new InvalidInputException(FILE_TOO_LARGE + limits.fileBytes());
				}
				return new GitFile(commit.name(), reader.open(id, Constants.OBJ_BLOB).getCachedBytes((int) limits.fileBytes()),
					mode == FileMode.SYMLINK);
			}
		}
	}
}
