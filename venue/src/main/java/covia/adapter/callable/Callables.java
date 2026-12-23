package covia.adapter.callable;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.cursor.AForkableCursor;
import covia.api.Fields;
import covia.lattice.OwnedRecords;

/**
 * The callables a venue holds, as the callable adapter's state
 * (CALLABLES.md):
 *
 * <pre>
 *   callables: { &lt;owner DID&gt;: { &lt;name&gt;: record } }
 * </pre>
 *
 * <p>Each change is one transaction ({@link OwnedRecords}). It knows the
 * records, nothing of who may change or call them.</p>
 */
public final class Callables {

	static final AString CALLABLES = Strings.intern("callables");

	private final OwnedRecords records;

	Callables(AForkableCursor<ACell> cursor) {
		this.records = new OwnedRecords(cursor, CALLABLES);
	}

	/** A new callable id. */
	static AString newId() {
		return OwnedRecords.newId();
	}

	/** The callable {@code name} in {@code owner}'s namespace, which need not exist. */
	public Callable callable(AString owner, AString name) {
		return new Callable(records.at(owner, name), owner, name);
	}

	/** Every callable in {@code owner}'s namespace, by name; empty when there are none. */
	public AMap<AString, ACell> list(AString owner) {
		return records.list(owner);
	}

	/**
	 * Adds a callable's record.
	 *
	 * @return whether it was added: false when the name is taken
	 */
	public boolean create(AString owner, AString name, AMap<AString, ACell> record) {
		return records.create(owner, name, record);
	}

	/**
	 * Changes a callable's record.
	 *
	 * @param change the record as it should be, from the record as it stands
	 * @return the changed record, or null when there is no such callable
	 */
	public AMap<AString, ACell> update(AString owner, AString name, UnaryOperator<AMap<AString, ACell>> change) {
		return records.update(owner, name, change);
	}

	/**
	 * Removes a callable.
	 *
	 * @return the record removed, or null when there was none
	 */
	public AMap<AString, ACell> delete(AString owner, AString name) {
		return records.delete(owner, name);
	}

	/**
	 * Removes every callable in {@code owner}'s namespace, as its account goes.
	 * One cursor update, so it may run on the draft of a larger transaction.
	 */
	public void deleteOwner(AString owner) {
		records.deleteOwner(owner);
	}

	/**
	 * Removes every callable {@code issuer} created in {@code owner}'s
	 * namespace, as that agent goes. One cursor update, as {@link #deleteOwner}.
	 */
	public void deleteIssuer(AString owner, AString issuer) {
		records.deleteWhere(owner, record -> issuer.equals(record.get(Fields.ISSUER)));
	}

	/** The callable a reference names, while that record stands: one of that name and id; otherwise null. */
	public Callable resolve(AMap<AString, ACell> reference) {
		if (reference == null) return null;
		AString owner = RT.ensureString(reference.get(Fields.OWNER));
		AString name = RT.ensureString(reference.get(Fields.NAME));
		AString id = RT.ensureString(reference.get(Fields.ID));
		if (owner == null || name == null || id == null) return null;
		Callable callable = callable(owner, name);
		return id.equals(callable.id()) ? callable : null;
	}
}
