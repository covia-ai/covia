package covia.lattice;

import java.security.SecureRandom;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blobs;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;

/**
 * Records an adapter keeps for the principals a venue hosts, each named
 * within its owner's namespace, under one key of the adapter's state:
 *
 * <pre>
 *   &lt;key&gt;: { &lt;owner DID&gt;: { &lt;name&gt;: record } }
 * </pre>
 *
 * <p>Each change is one transaction. It knows the records, nothing of what
 * they mean or of who may change them: callables and rules are kept in one.</p>
 */
public final class OwnedRecords extends ALatticeComponent<ACell>
		implements TransactionalComponent<ACell, OwnedRecords> {

	private static final SecureRandom RANDOM = new SecureRandom();

	/** The key of the adapter's state the records are under. */
	private final AString key;

	/** The records under {@code key} of the state at {@code cursor}. */
	public OwnedRecords(AForkableCursor<ACell> cursor, AString key) {
		super(cursor);
		this.key = key;
	}

	@Override
	public OwnedRecords rebind(AForkableCursor<ACell> cursor) {
		return new OwnedRecords(cursor, key);
	}

	/** A new record id, fixed when a record is created so that a reused name never revives a reference to it. */
	public static AString newId() {
		return Strings.create(Blobs.createRandom(RANDOM, 16).toHexString());
	}

	private AMap<AString, ACell> root() {
		return map(cursor().getOrDefault(null));
	}

	private static AMap<AString, ACell> map(ACell cell) {
		AMap<AString, ACell> map = RT.ensureMap(cell);
		return (map == null) ? Maps.empty() : map;
	}

	/** Where the record {@code name} in {@code owner}'s namespace is kept; it need not exist. */
	public AForkableCursor<AMap<AString, ACell>> at(AString owner, AString name) {
		return cursor().path(key, owner, name);
	}

	/** Every record in {@code owner}'s namespace, by name; empty when there are none. */
	public AMap<AString, ACell> list(AString owner) {
		return list(root(), owner);
	}

	/**
	 * Adds a record.
	 *
	 * @return whether it was added: false when the name is taken
	 */
	public boolean create(AString owner, AString name, AMap<AString, ACell> record) {
		return transact(draft -> {
			AMap<AString, ACell> root = draft.root();
			AMap<AString, ACell> mine = list(root, owner);
			if (mine.containsKey(name)) return false;
			draft.cursor().set(with(root, owner, mine.assoc(name, record)));
			return true;
		});
	}

	/**
	 * Changes a record.
	 *
	 * @param change the record as it should be, from the record as it stands
	 * @return the changed record, or null when there is none of that name
	 */
	public AMap<AString, ACell> update(AString owner, AString name, UnaryOperator<AMap<AString, ACell>> change) {
		return transact(draft -> {
			AMap<AString, ACell> root = draft.root();
			AMap<AString, ACell> mine = list(root, owner);
			AMap<AString, ACell> record = RT.ensureMap(mine.get(name));
			if (record == null) return null;
			AMap<AString, ACell> changed = change.apply(record);
			draft.cursor().set(with(root, owner, mine.assoc(name, changed)));
			return changed;
		});
	}

	/**
	 * Removes a record.
	 *
	 * @return the record removed, or null when there was none
	 */
	public AMap<AString, ACell> delete(AString owner, AString name) {
		return transact(draft -> {
			AMap<AString, ACell> root = draft.root();
			AMap<AString, ACell> mine = list(root, owner);
			AMap<AString, ACell> record = RT.ensureMap(mine.get(name));
			if (record == null) return null;
			draft.cursor().set(with(root, owner, mine.dissoc(name)));
			return record;
		});
	}

	/**
	 * Removes every record in {@code owner}'s namespace, as its account goes.
	 * One cursor update, so it may run on the draft of a larger transaction.
	 */
	public void deleteOwner(AString owner) {
		cursor().updateAndGet(value -> {
			AMap<AString, ACell> root = map(value);
			return map(root.get(key)).containsKey(owner) ? with(root, owner, Maps.empty()) : value;
		});
	}

	/**
	 * Removes each record in {@code owner}'s namespace that {@code gone}
	 * accepts. One cursor update, as {@link #deleteOwner}.
	 */
	public void deleteWhere(AString owner, Predicate<AMap<AString, ACell>> gone) {
		cursor().updateAndGet(value -> {
			AMap<AString, ACell> root = map(value);
			AMap<AString, ACell> mine = list(root, owner);
			AMap<AString, ACell> kept = mine;
			for (var entry : mine.entrySet()) {
				AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
				if (record != null && gone.test(record)) kept = kept.dissoc(entry.getKey());
			}
			return (kept == mine) ? value : with(root, owner, kept);
		});
	}

	private AMap<AString, ACell> list(AMap<AString, ACell> root, AString owner) {
		return map(map(root.get(key)).get(owner));
	}

	/** {@code root} with {@code mine} as {@code owner}'s records, and no entry for an owner with none. */
	private AMap<AString, ACell> with(AMap<AString, ACell> root, AString owner, AMap<AString, ACell> mine) {
		AMap<AString, ACell> all = map(root.get(key));
		return root.assoc(key, mine.isEmpty() ? all.dissoc(owner) : all.assoc(owner, mine));
	}
}
