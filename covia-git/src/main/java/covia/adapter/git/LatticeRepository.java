package covia.adapter.git;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.eclipse.jgit.attributes.AttributesNodeProvider;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.AbbreviatedObjectId;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.BaseRepositoryBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectDatabase;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectIdRef;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefDatabase;
import org.eclipse.jgit.lib.RefRename;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.ReflogReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.lib.SymbolicRef;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.transport.PackParser;
import org.eclipse.jgit.util.FS;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Index;

/**
 * One version of a lattice repository as a JGit repository, on JGit's public
 * API alone. It reads that version throughout. Objects written to it stay in
 * {@link #written} until {@link GitStore#publish} keeps them with the branch
 * they belong to, so its branches and tags are read-only here.
 */
final class LatticeRepository extends Repository {

	private static final String READ_ONLY_REFS = "Branches and tags change through GitStore";

	private final GitStore.Version version;

	/** Objects written here, by id. */
	private final Map<ObjectId, AVector<ACell>> written = new LinkedHashMap<>();

	private final StoredConfig config = new StoredConfig() {
		@Override public void load() { }
		@Override public void save() { }
	};

	LatticeRepository(GitStore.Version version) {
		super(new Builder());
		this.version = version;
		// A merged file stays in memory: past this size JGit would write it to the repository's folder
		config.setInt("merge", null, "inCoreLimit", Integer.MAX_VALUE);
	}

	/** A repository on no folder. JGit's base class wants a path, which nothing opens. */
	private static final class Builder extends BaseRepositoryBuilder<Builder, Repository> {
		Builder() {
			setFS(FS.DETECTED);
			setBare();
			setGitDir(new File("lattice"));
		}
	}

	Map<ObjectId, AVector<ACell>> written() {
		return written;
	}

	private AVector<ACell> object(ObjectId id) {
		AVector<ACell> object = written.get(id);
		return (object != null) ? object : version.object(id);
	}

	private final ObjectDatabase objects = new ObjectDatabase() {
		@Override public ObjectInserter newInserter() { return new Inserter(); }
		@Override public ObjectReader newReader() { return new Reader(); }
		@Override public void close() { }
		@Override public long getApproximateObjectCount() { return version.objects().count() + written.size(); }
		@Override public Set<ObjectId> getShallowCommits() { return Set.of(); }
		@Override public void setShallowCommits(Set<ObjectId> commits) { throw new UnsupportedOperationException(); }
	};

	private final class Reader extends ObjectReader {
		@Override public ObjectReader newReader() { return new Reader(); }
		@Override public Set<ObjectId> getShallowCommits() { return Set.of(); }
		@Override public void close() { }

		@Override public Collection<ObjectId> resolve(AbbreviatedObjectId id) {
			return id.isComplete() ? Set.of(id.toObjectId()) : Set.of();
		}

		private AVector<ACell> require(AnyObjectId id, int type) throws IOException {
			AVector<ACell> object = object(id.toObjectId());
			if (object == null) {
				throw new MissingObjectException(id.copy(), type == OBJ_ANY ? "object" : Constants.typeString(type));
			}
			if (type != OBJ_ANY && type != GitObject.type(object)) throw new IncorrectObjectTypeException(id.copy(), type);
			return object;
		}

		@Override public ObjectLoader open(AnyObjectId id, int type) throws IOException {
			AVector<ACell> object = require(id, type);
			return new ObjectLoader.SmallObject(GitObject.type(object), GitObject.content(object));
		}

		@Override public long getObjectSize(AnyObjectId id, int type) throws IOException {
			return GitObject.size(require(id, type));
		}

		@Override public boolean has(AnyObjectId id) {
			return object(id.toObjectId()) != null;
		}
	}

	private final class Inserter extends ObjectInserter {
		@Override public ObjectId insert(int type, long length, InputStream in) throws IOException {
			byte[] content = in.readNBytes(Math.toIntExact(length));
			if (content.length < length) throw new java.io.EOFException();
			return put(type, content);
		}

		@Override public ObjectId insert(int type, byte[] data, int offset, int length) {
			return put(type, Arrays.copyOfRange(data, offset, offset + length));
		}

		private ObjectId put(int type, byte[] content) {
			ObjectId id = idFor(type, content);
			if (object(id) == null) written.put(id, GitObject.encode(type, content));
			return id;
		}

		@Override public PackParser newPackParser(InputStream in) { throw new UnsupportedOperationException(); }
		@Override public ObjectReader newReader() { return new Reader(); }
		@Override public void flush() { }
		@Override public void close() { }
	}

	private final RefDatabase refs = new RefDatabase() {
		@Override public void create() { }
		@Override public void close() { }

		@Override public boolean isNameConflicting(String name) {
			return !getRefs(name + "/").isEmpty();
		}

		@Override public Ref exactRef(String name) {
			if (Constants.HEAD.equals(name)) {
				String branch = Constants.R_HEADS + version.branch();
				Ref target = exactRef(branch);
				return new SymbolicRef(name, target != null ? target
					: new ObjectIdRef.Unpeeled(Ref.Storage.NEW, branch, null));
			}
			ObjectId id = version.ref(name);
			return (id == null) ? null : new ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, name, id);
		}

		@Override public Map<String, Ref> getRefs(String prefix) {
			Map<String, Ref> found = new TreeMap<>();
			Index<AString, ACell> all = version.refs();
			for (long i = 0; i < all.count(); i++) {
				String name = all.entryAt(i).getKey().toString();
				if (name.startsWith(prefix)) found.put(name.substring(prefix.length()), exactRef(name));
			}
			return found;
		}

		@Override public List<Ref> getAdditionalRefs() { return List.of(); }

		@Override public Ref peel(Ref ref) throws IOException {
			Ref leaf = ref.getLeaf();
			ObjectId id = leaf.getObjectId();
			if (leaf.isPeeled() || id == null) return ref;
			AVector<ACell> object = object(id);
			while (object != null && GitObject.type(object) == Constants.OBJ_TAG) {
				id = RevTag.parse(GitObject.content(object)).getObject().getId();
				object = object(id);
			}
			return id.equals(leaf.getObjectId())
				? new ObjectIdRef.PeeledNonTag(leaf.getStorage(), leaf.getName(), id)
				: new ObjectIdRef.PeeledTag(leaf.getStorage(), leaf.getName(), leaf.getObjectId(), id);
		}

		@Override public ReflogReader getReflogReader(Ref ref) { return null; }
		@Override public RefUpdate newUpdate(String name, boolean detach) { throw new UnsupportedOperationException(READ_ONLY_REFS); }
		@Override public RefRename newRename(String from, String to) { throw new UnsupportedOperationException(READ_ONLY_REFS); }
	};

	@Override public void create(boolean bare) { throw new UnsupportedOperationException(READ_ONLY_REFS); }
	@Override public String getIdentifier() { return "lattice"; }
	@Override public ObjectDatabase getObjectDatabase() { return objects; }
	@Override public RefDatabase getRefDatabase() { return refs; }
	@Override public StoredConfig getConfig() { return config; }
	@Override public AttributesNodeProvider createAttributesNodeProvider() { return null; }
	@Override public void scanForRepoChanges() { }
	@Override public void notifyIndexChanged(boolean internal) { }
	@SuppressWarnings("deprecation")
	@Override public ReflogReader getReflogReader(String name) { return null; }
}
