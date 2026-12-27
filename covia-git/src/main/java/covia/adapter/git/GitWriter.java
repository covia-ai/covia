package covia.adapter.git;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TagBuilder;
import org.eclipse.jgit.merge.RecursiveMerger;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;

/**
 * Builds commits, merges and tags in a {@link LatticeRepository}. Nothing here
 * is kept until {@link GitStore#publish} moves a branch or tag to it.
 */
final class GitWriter {

	/** Refusal of a commit with nothing in it. */
	static final String NO_CHANGES = "'changes' must list at least one file to write or delete";

	/** Refusal of a commit that would leave every file as it is. */
	static final String CHANGES_NOTHING = "These changes leave every file as it already is, so there is nothing to commit";

	/** Refusal of a commit with too many changes, before the limit. */
	static final String TOO_MANY_CHANGES = "One commit may not change this many files on this venue. The limit is ";

	/** Refusal of a commit too large in all, before the limit in bytes. */
	static final String COMMIT_TOO_LARGE = "The files of one commit are too large together. The limit, in bytes, is ";

	/** Refusal of a commit that names a path twice, before the path. */
	static final String DUPLICATE_PATH = "'changes' name this path more than once: ";

	/** Refusal of a file name that some computer could not check out, or that Git keeps for itself, before the path. */
	static final String UNSAFE_NAME = "Git, Windows or macOS does not accept a name in this path: ";

	/** Refusal of a file where the repository has a folder, before its path. */
	static final String FOLDER_THERE = "There is a folder at this path; delete it in the same commit to put a file there: ";

	/** Refusal of a file inside another file, before that file's path. */
	static final String FILE_THERE = "There is a file where this path needs a folder; delete it in the same commit: ";

	/** Refusal to write over a link or a submodule, before its path. */
	static final String NOT_WRITABLE = "This path is a link or a submodule, which cannot be written: ";

	/** Refusal of a merge resolution for a file that did not conflict, before its path. */
	static final String NOT_IN_CONFLICT = "'resolutions' may only name files in conflict, and this one is not: ";

	/** Refusal of a merge of branches with no commit in common. */
	static final String UNRELATED = "These have no commit in common, so they cannot be merged";

	/** One file to write, or with null {@code content} one to delete, or a folder with everything in it. Deletions come first. */
	record Change(String path, byte[] content) {}

	private final LatticeRepository repository;
	private final GitLimits limits;

	GitWriter(LatticeRepository repository, GitLimits limits) {
		this.repository = repository;
		this.limits = limits;
	}

	/** Checks the paths and sizes of a commit's changes, or of a merge's resolutions. */
	void requireWithin(List<Change> changes) {
		if (changes.size() > limits.changes()) throw new InvalidInputException(TOO_MANY_CHANGES + limits.changes());
		ObjectChecker checker = new ObjectChecker().setSafeForWindows(true).setSafeForMacOS(true);
		Set<String> written = new HashSet<>();
		Set<String> deleted = new HashSet<>();
		long bytes = 0;
		for (Change change : changes) {
			String path = change.path();
			// A path may be both, which puts a file where a folder was
			if (!(change.content() == null ? deleted : written).add(path)) throw new InvalidInputException(DUPLICATE_PATH + path);
			if (change.content() == null) continue;
			bytes += change.content().length;
			if (bytes > limits.commitBytes()) throw new InvalidInputException(COMMIT_TOO_LARGE + limits.commitBytes());
			try {
				checker.checkPath(path);
			} catch (CorruptObjectException e) {
				throw new InvalidInputException(UNSAFE_NAME + path, e);
			}
		}
	}

	/** The first commit of a new repository, with no files. */
	ObjectId first(PersonIdent author, String message) throws IOException {
		try (ObjectInserter inserter = repository.newObjectInserter()) {
			return commit(inserter, DirCache.newInCore().writeTree(inserter), List.of(), author, message);
		}
	}

	/** A commit on {@code parent} with {@code changes} made to its files. */
	ObjectId commit(ObjectId parent, List<Change> changes, PersonIdent author, String message) throws IOException {
		if (changes.isEmpty()) throw new InvalidInputException(NO_CHANGES);
		requireWithin(changes);
		try (RevWalk walk = new RevWalk(repository); ObjectInserter inserter = repository.newObjectInserter()) {
			RevCommit before = walk.parseCommit(parent);
			DirCache files = files(walk.getObjectReader(), before);
			apply(files, changes, inserter);
			ObjectId tree = files.writeTree(inserter);
			if (tree.equals(before.getTree())) throw new InvalidInputException(CHANGES_NOTHING);
			return commit(inserter, tree, List.of(parent), author, message);
		}
	}

	private static ObjectId commit(ObjectInserter inserter, ObjectId tree, List<ObjectId> parents,
			PersonIdent author, String message) throws IOException {
		CommitBuilder commit = new CommitBuilder();
		commit.setTreeId(tree);
		commit.setParentIds(parents);
		commit.setAuthor(author);
		commit.setCommitter(author);
		commit.setMessage(message);
		return inserter.insert(commit);
	}

	/** Every file of a commit, in memory. */
	private DirCache files(ObjectReader reader, RevCommit commit) throws IOException {
		DirCache files = DirCache.newInCore();
		DirCacheBuilder builder = files.builder();
		try (TreeWalk walk = new TreeWalk(reader)) {
			walk.addTree(commit.getTree());
			walk.setRecursive(true);
			walk.setFilter(new Budget(limits));
			while (walk.next()) {
				DirCacheEntry entry = new DirCacheEntry(walk.getRawPath());
				entry.setFileMode(walk.getFileMode(0));
				entry.setObjectId(walk.getObjectId(0));
				builder.add(entry);
			}
		}
		builder.finish();
		return files;
	}

	private static void apply(DirCache files, List<Change> changes, ObjectInserter inserter) throws IOException {
		DirCacheEditor deletions = files.editor();
		for (Change change : changes) {
			if (change.content() != null) continue;
			if (files.findEntry(change.path()) >= 0) {
				deletions.add(new DirCacheEditor.DeletePath(change.path()));
			} else if (files.getEntriesWithin(change.path()).length > 0) {
				deletions.add(new DirCacheEditor.DeleteTree(change.path()));
			} else {
				throw new NotFoundException(GitReader.NO_PATH + change.path(), change.path());
			}
		}
		deletions.finish();

		DirCacheEditor writes = files.editor();
		for (Change change : changes) {
			if (change.content() == null) continue;
			DirCacheEntry there = files.getEntry(change.path());
			if (there != null && (there.getFileMode() == FileMode.SYMLINK || there.getFileMode() == FileMode.GITLINK)) {
				throw new InvalidInputException(NOT_WRITABLE + change.path());
			}
			ObjectId id = inserter.insert(Constants.OBJ_BLOB, change.content());
			writes.add(new DirCacheEditor.PathEdit(change.path()) {
				@Override public void apply(DirCacheEntry entry) {
					// An existing file keeps its mode, so a script stays executable
					if (entry.getRawMode() == 0) entry.setFileMode(FileMode.REGULAR_FILE);
					entry.setObjectId(id);
				}
			});
		}
		// JGit's own answer to a file and a folder at one path is to drop the older, so ask first
		Set<String> written = new HashSet<>();
		for (Change change : changes) if (change.content() != null) written.add(change.path());
		for (String path : written) requireNoClash(files, written, path);
		writes.finish();
	}

	/** Refuses a file at a folder's path, or beneath another file. */
	private static void requireNoClash(DirCache files, Set<String> written, String path) {
		if (files.getEntriesWithin(path).length > 0) throw new InvalidInputException(FOLDER_THERE + path);
		for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
			String above = path.substring(0, slash);
			if (files.findEntry(above) >= 0 || written.contains(above)) throw new InvalidInputException(FILE_THERE + above);
		}
	}

	// ========== Merge ==========

	/**
	 * What a merge came to: the commit {@code into} should move to, which is
	 * where it is when there is nothing to merge, or null with the files in conflict.
	 */
	record Merged(ObjectId commit, List<String> conflicts) {}

	/**
	 * Merges {@code from} into {@code into}. {@code resolutions} give the whole
	 * content, or the deletion, of files that conflict.
	 */
	Merged merge(ObjectId into, ObjectId from, List<Change> resolutions, PersonIdent author, String message)
			throws IOException {
		requireWithin(resolutions);
		try (RevWalk walk = new RevWalk(repository); ObjectInserter inserter = repository.newObjectInserter()) {
			RevCommit ours = walk.parseCommit(into);
			RevCommit theirs = walk.parseCommit(from);
			if (walk.isMergedInto(theirs, ours)) return new Merged(refuseResolutions(ours, resolutions), List.of());
			if (walk.isMergedInto(ours, theirs)) return new Merged(refuseResolutions(theirs, resolutions), List.of());
			Merger merger = new Merger(repository);
			merger.setObjectInserter(inserter);
			boolean clean = merger.merge(ours, theirs);
			if (merger.getBaseCommitId() == null) throw new InvalidInputException(UNRELATED);

			Set<String> conflicts = new TreeSet<>(merger.getUnmergedPaths());
			for (Change resolution : resolutions) {
				if (!conflicts.remove(resolution.path())) throw new InvalidInputException(NOT_IN_CONFLICT + resolution.path());
			}
			if (!conflicts.isEmpty()) return new Merged(null, new ArrayList<>(conflicts));
			ObjectId tree = clean ? merger.getResultTreeId() : resolve(merger.files(), resolutions, inserter);
			return new Merged(commit(inserter, tree, List.of(into, from), author, message), List.of());
		}
	}

	private static ObjectId refuseResolutions(RevCommit commit, List<Change> resolutions) {
		if (!resolutions.isEmpty()) throw new InvalidInputException(NOT_IN_CONFLICT + resolutions.getFirst().path());
		return commit.getId();
	}

	/** The merged files with each conflict replaced by its resolution. */
	private static ObjectId resolve(DirCache merged, List<Change> resolutions, ObjectInserter inserter) throws IOException {
		Set<String> resolved = new HashSet<>();
		Map<String, FileMode> modes = new java.util.HashMap<>();
		for (Change resolution : resolutions) resolved.add(resolution.path());
		DirCache files = DirCache.newInCore();
		DirCacheBuilder builder = files.builder();
		for (int i = 0; i < merged.getEntryCount(); i++) {
			DirCacheEntry entry = merged.getEntry(i);
			if (!resolved.contains(entry.getPathString())) {
				builder.add(entry);
			} else if (entry.getStage() == DirCacheEntry.STAGE_2) {
				modes.put(entry.getPathString(), entry.getFileMode());
			}
		}
		builder.finish();
		List<Change> writes = new ArrayList<>();
		for (Change resolution : resolutions) {
			if (resolution.content() == null) continue;
			FileMode mode = modes.get(resolution.path());
			if (mode == FileMode.SYMLINK || mode == FileMode.GITLINK) {
				throw new InvalidInputException(NOT_WRITABLE + resolution.path());
			}
			writes.add(resolution);
		}
		apply(files, writes, inserter);
		for (Change write : writes) {
			if (modes.get(write.path()) == FileMode.EXECUTABLE_FILE) {
				files.getEntry(write.path()).setFileMode(FileMode.EXECUTABLE_FILE);
			}
		}
		return files.writeTree(inserter);
	}

	/** JGit's own merge, in memory, whose files stay readable after a conflict. */
	private static final class Merger extends RecursiveMerger {
		Merger(Repository repository) {
			super(repository, true);
		}

		DirCache files() {
			return dircache;
		}
	}

	// ========== Tags ==========

	/** An annotated tag, a Git object of its own with who made it and why. */
	ObjectId tag(String name, ObjectId commit, PersonIdent author, String message) throws IOException {
		TagBuilder tag = new TagBuilder();
		tag.setTag(name);
		tag.setObjectId(commit, Constants.OBJ_COMMIT);
		tag.setTagger(author);
		tag.setMessage(message);
		try (ObjectInserter inserter = repository.newObjectInserter()) {
			return inserter.insert(tag);
		}
	}
}
