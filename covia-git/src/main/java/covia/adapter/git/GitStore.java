package covia.adapter.git;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.MapEntry;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.lattice.Covia;
import covia.venue.AdapterState;

/**
 * One user's lattice repositories: {@code users/<did>/<repo>} in the adapter's
 * own state. A repository is a map of its {@code objects} by Git id, its
 * {@code refs} by full name, the default {@code branch}, the default
 * {@code author}, the stored {@code size} of its objects, and {@code changes},
 * which counts its updates.
 *
 * <p>Every update of a branch or tag commits in one transaction with the
 * objects it needs, so a refused one leaves nothing behind.</p>
 */
final class GitStore {

	static final AString K_USERS = Strings.intern("users");
	private static final AString K_OBJECTS = Strings.intern("objects");
	private static final AString K_REFS = Strings.intern("refs");
	private static final AString K_BRANCH = Strings.intern("branch");
	private static final AString K_AUTHOR = Strings.intern("author");
	private static final AString K_SIZE = Strings.intern("size");
	private static final AString K_CHANGES = Strings.intern("changes");

	/** Refusal of a repository that does not exist, before its name. */
	static final String NO_REPOSITORY = "No such Git repository: ";

	/** Refusal of a new repository whose name is taken, before it. */
	static final String REPOSITORY_EXISTS = "A Git repository already has this name: ";

	/** Refusal of a change to a branch that is no longer at the commit the caller named, before its name. */
	static final String MOVED = "The branch is no longer at the commit given in 'expected', so nothing was changed. "
		+ "Read it again and repeat the change from its latest commit: ";

	/** Refusal of a new branch or tag whose name is taken, before it. */
	static final String NAME_TAKEN = "This name is already in use: ";

	/** Refusal of a new branch or tag {@code a/b} beside {@code a}, before the existing name. */
	static final String NAME_CLASH = "Git cannot keep one name inside another, and this one is already in use: ";

	/** Refusal of a change that builds on something deleted meanwhile. */
	static final String START_GONE = "A branch this change builds on has just been deleted, so nothing was changed. "
		+ "Read the repository again";

	/** Refusal of a change that would make a repository too large, before the limit in bytes. */
	static final String REPOSITORY_FULL = "The repository would pass the size limit for one Git repository, in bytes: ";

	/** Refusal of a change that would take a user over their total, before the limit in bytes. */
	static final String USER_FULL = "This user's Git repositories would together pass their size limit, in bytes: ";

	private final AdapterState state;
	private final AString owner;
	private final GitLimits limits;

	GitStore(AdapterState state, AString owner, GitLimits limits) {
		this.state = state.withDefault(Maps.empty());
		this.owner = owner;
		this.limits = limits;
	}

	AString owner() {
		return owner;
	}

	/** Removes everything the user has here, in the transaction that deletes them. */
	static void deleteUser(AString did, AdapterState draft) {
		draft.delete(draft.userPath(did, ""));
	}

	/** One version of a repository. Reads from it agree with each other. */
	record Version(AMap<AString, ACell> value) {

		AVector<ACell> object(ObjectId id) {
			return RT.ensureVector(objects().get(GitObject.key(id)));
		}

		/** The id a branch or tag is at by its full name, or null if there is none. */
		ObjectId ref(String name) {
			ACell id = refs().get(Strings.create(name));
			return (id == null) ? null : ObjectId.fromString(id.toString());
		}

		/** Refuses a change to a branch that is not at the commit its caller started from. */
		void requireAt(String ref, ObjectId expected) {
			ObjectId at = ref(ref);
			if (at == null) throw new NotFoundException(GitReader.NO_VERSION + shortName(ref), shortName(ref));
			if (!at.equals(expected)) throw new ConflictException(MOVED + shortName(ref));
		}

		@SuppressWarnings("unchecked")
		Index<Blob, ACell> objects() {
			return (Index<Blob, ACell>) value.get(K_OBJECTS);
		}

		@SuppressWarnings("unchecked")
		Index<AString, ACell> refs() {
			return (Index<AString, ACell>) value.get(K_REFS);
		}

		String branch() {
			return value.get(K_BRANCH).toString();
		}

		ACell author() {
			return value.get(K_AUTHOR);
		}

		long size() {
			return RT.ensureLong(value.get(K_SIZE)).longValue();
		}

		private long changes() {
			return RT.ensureLong(value.get(K_CHANGES)).longValue();
		}

		private Version with(Index<Blob, ACell> objects, Index<AString, ACell> refs, long size) {
			return new Version(value.assoc(K_OBJECTS, objects).assoc(K_REFS, refs)
				.assoc(K_SIZE, CVMLong.create(size)).assoc(K_CHANGES, CVMLong.create(changes() + 1)));
		}
	}

	/** The user's repositories by name. */
	Map<String, Version> list() {
		Map<String, Version> found = new java.util.TreeMap<>();
		AMap<AString, ACell> all = RT.ensureMap(repositories(state).getOrDefault(null));
		if (all == null) return found;
		for (long i = 0; i < all.count(); i++) {
			MapEntry<AString, ACell> entry = all.entryAt(i);
			found.put(entry.getKey().toString(), new Version(RT.ensureMap(entry.getValue())));
		}
		return found;
	}

	/** A repository as it is now. */
	Version get(String name) {
		return version(state, name);
	}

	/** A repository with nothing in it, whose default branch is still to be made. */
	static Version empty(String branch, ACell author) {
		AMap<AString, ACell> empty = Maps.of(K_OBJECTS, Index.none(), K_REFS, Index.none(),
			K_BRANCH, Strings.create(branch), K_SIZE, CVMLong.ZERO, K_CHANGES, CVMLong.ZERO);
		return new Version((author == null) ? empty : empty.assoc(K_AUTHOR, author));
	}

	/** Creates a repository whose default branch is at {@code first}, a commit among {@code objects}. */
	void create(String name, String branch, ACell author, ObjectId first, Map<ObjectId, AVector<ACell>> objects) {
		Version next = add(empty(branch, author), Constants.R_HEADS + branch, first, objects);
		state.execute(draft -> {
			AForkableCursor<ACell> at = repository(draft, name);
			if (at.getOrDefault(null) != null) throw new ConflictException(REPOSITORY_EXISTS + name);
			at.set(next.value());
			requireRoom(draft, next);
		});
	}

	/** Deletes a repository, answering whether there was one. */
	boolean delete(String name) {
		return state.transact(draft -> {
			ACell all = repositories(draft).getOrDefault(null);
			AMap<AString, ACell> map = RT.ensureMap(all);
			AString key = Strings.create(name);
			if (map == null || !map.containsKey(key)) return false;
			repositories(draft).set(map.dissoc(key));
			return true;
		});
	}

	/**
	 * Moves a branch from {@code expected} to {@code next}, or creates a branch
	 * or tag where {@code expected} is null, together with the objects it needs.
	 *
	 * @param ref the full name, {@code refs/heads/…} or {@code refs/tags/…}
	 * @param objects new objects, of which only those {@code next} leads to are kept
	 */
	void publish(String name, String ref, ObjectId expected, ObjectId next, Map<ObjectId, AVector<ACell>> objects)
			throws IOException {
		Set<ObjectId> needed = GitObject.reachable(List.of(next), objects::get);
		// What the new objects build on is outside them, and must still be there
		Set<ObjectId> starts = new java.util.HashSet<>();
		if (needed.isEmpty()) starts.add(next);
		for (ObjectId id : needed) {
			for (ObjectId from : GitObject.references(objects.get(id))) if (!needed.contains(from)) starts.add(from);
		}
		Map<ObjectId, AVector<ACell>> kept = new java.util.HashMap<>(objects);
		kept.keySet().retainAll(needed);
		state.execute(draft -> {
			Version current = version(draft, name);
			if (expected == null) requireFree(current, ref);
			else current.requireAt(ref, expected);
			for (ObjectId start : starts) if (current.object(start) == null) throw new ConflictException(START_GONE);
			Version result = add(current, ref, next, kept);
			repository(draft, name).set(result.value());
			requireRoom(draft, result);
		});
	}

	/** Deletes a branch at {@code expected}, then the objects nothing else leads to. */
	void deleteBranch(String name, String ref, ObjectId expected) throws IOException {
		state.execute(draft -> {
			Version current = version(draft, name);
			current.requireAt(ref, expected);
			repository(draft, name).set(current.with(current.objects(),
				current.refs().dissoc(Strings.create(ref)), current.size()).value());
		});
		// Found outside the transaction, which a busy repository would make repeat it: if the
		// repository changes meanwhile, the next deletion finds them
		Version current = get(name);
		List<ObjectId> roots = new java.util.ArrayList<>();
		for (long i = 0; i < current.refs().count(); i++) {
			roots.add(ObjectId.fromString(current.refs().entryAt(i).getValue().toString()));
		}
		Set<ObjectId> used = GitObject.reachable(roots, current::object);
		if (used.size() == current.objects().count()) return;
		Index<Blob, ACell> objects = Index.none();
		long size = 0;
		for (ObjectId id : used) {
			AVector<ACell> object = current.object(id);
			objects = objects.assoc(GitObject.key(id), object);
			size += GitObject.stored(object);
		}
		Version tidied = current.with(objects, current.refs(), size);
		state.execute(draft -> {
			ACell now = repository(draft, name).getOrDefault(null);
			if (now != null && new Version(RT.ensureMap(now)).changes() == current.changes()) {
				repository(draft, name).set(tidied.value());
			}
		});
	}

	private static Version add(Version current, String ref, ObjectId next, Map<ObjectId, AVector<ACell>> objects) {
		Index<Blob, ACell> all = current.objects();
		long size = current.size();
		for (Map.Entry<ObjectId, AVector<ACell>> entry : objects.entrySet()) {
			Blob key = GitObject.key(entry.getKey());
			if (all.containsKey(key)) continue;
			all = all.assoc(key, entry.getValue());
			size += GitObject.stored(entry.getValue());
		}
		return current.with(all, current.refs().assoc(Strings.create(ref), Strings.create(next.name())), size);
	}

	/** Refuses a name in use, or one that holds or is held in another. */
	private static void requireFree(Version current, String ref) {
		if (current.ref(ref) != null) throw new ConflictException(NAME_TAKEN + shortName(ref));
		Index<AString, ACell> refs = current.refs();
		for (long i = 0; i < refs.count(); i++) {
			String other = refs.entryAt(i).getKey().toString();
			if (other.startsWith(ref + "/") || ref.startsWith(other + "/")) {
				throw new ConflictException(NAME_CLASH + shortName(other));
			}
		}
	}

	private void requireRoom(AdapterState draft, Version result) {
		if (result.size() > limits.repositoryBytes()) {
			throw new InvalidInputException(REPOSITORY_FULL + limits.repositoryBytes());
		}
		long total = 0;
		AMap<AString, ACell> all = RT.ensureMap(repositories(draft).getOrDefault(null));
		for (long i = 0; i < all.count(); i++) {
			total += new Version(RT.ensureMap(all.entryAt(i).getValue())).size();
		}
		if (total > limits.userBytes()) throw new InvalidInputException(USER_FULL + limits.userBytes());
	}

	/** A branch or tag as callers name it. */
	static String shortName(String ref) {
		return ref.startsWith(Constants.R_HEADS) ? ref.substring(Constants.R_HEADS.length())
			: ref.substring(Constants.R_REFS.length());
	}

	private Version version(AdapterState from, String name) {
		AMap<AString, ACell> value = RT.ensureMap(repository(from, name).getOrDefault(null));
		if (value == null) throw new NotFoundException(NO_REPOSITORY + name, name);
		return new Version(value);
	}

	private AForkableCursor<ACell> repositories(AdapterState from) {
		return Covia.entry(Covia.entry(from.cursor(), K_USERS), owner);
	}

	private AForkableCursor<ACell> repository(AdapterState from, String name) {
		return Covia.entry(repositories(from), Strings.create(name));
	}
}
