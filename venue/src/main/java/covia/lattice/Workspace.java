package covia.lattice;

import java.util.Arrays;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Path;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import covia.exception.InvalidInputException;

/**
 * A data area that holds any value at any depth, reached by path: a user's
 * {@code w} and {@code o}, an agent's {@code n}, a session's {@code c}, a job's
 * scratch. Its owner binds the cursor at the area's root, with the owner's
 * stamping, and decides whether the root may be created.
 *
 * <p>A path resolves to the {@link Entry} it names, whose keys are fixed then
 * ({@link #resolve(AString[], int, int)}),
 * and every change is an entry's. The area's own operations, for its owner's
 * code, take the stretch of a path that is the area's own and act through the
 * entry it resolves to. An absent root counts as empty. No operation but
 * {@link #createPath} creates a level: a change below a level that does not
 * exist is refused.</p>
 */
public final class Workspace extends ALatticeComponent<ACell>
		implements TransactionalComponent<ACell, Workspace> {

	/** Refusal for a change to an area whose record does not exist; names the area. */
	public static final String NO_RECORD = "Scoped path is not available: %s has no parent record";

	/**
	 * @param cursor Cursor at the area's root
	 */
	public Workspace(AForkableCursor<ACell> cursor) {
		super(cursor);
	}

	/**
	 * The area at {@code key} in a record. It reads as empty while it is absent,
	 * so a transaction on it starts from an empty map. A change creates it in the
	 * record, and is refused rather than creating the record.
	 *
	 * @param record Cursor at the record
	 * @param key The area's key in the record
	 * @return The area
	 */
	public static Workspace inRecord(AForkableCursor<ACell> record, AString key) {
		var field = Covia.<ACell>field(record, key, () -> new InvalidInputException(String.format(NO_RECORD, key)));
		return new Workspace(DefaultCursor.create(field, Maps.empty()));
	}

	/** The editing view shared with entries in this workspace. */
	@Override protected AForkableCursor<ACell> cursor() { return super.cursor(); }

	@Override
	public Workspace rebind(AForkableCursor<ACell> cursor) {
		return new Workspace(cursor);
	}

	/**
	 * The {@link Entry} segments {@code [start, end)} name in this area; the
	 * area itself for none ({@link Entry#of} gives its root entry). The entry
	 * keeps a copy of the request up to {@code end}, so its refusals name the
	 * path as the caller wrote it.
	 */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		if (start == end) return this;
		return entry(Path.of(Arrays.copyOf(segments, end)).slice(start));
	}

	/** The entry at {@code path} in this area, its keys fixed now by the values the path meets. */
	public Entry entry(Path path) {
		return new Entry(this, path, ValuePath.keys(cursor().getOrDefault(null), path));
	}

	/**
	 * An application's own component on the value at {@code path}, such as a map
	 * or an {@code Index}, in this area live or in a transaction's draft. The
	 * component's transactions conflict only with changes at its path.
	 *
	 * <p>Making it changes nothing and needs nothing at the path. While no value
	 * is there the component reads as absent, a write is refused with
	 * {@link convex.lattice.PathWriteException} and a transaction with
	 * {@link convex.lattice.cursor.MissingValueException}. {@link #createPath} or
	 * {@link #write} creates the value, which a component made earlier then sees;
	 * one held after its value is deleted never brings it back.</p>
	 *
	 * <p>The path's keys are fixed now, as an {@link Entry}'s are, and a level
	 * that does not exist yet is taken for a map. So a component for an item
	 * inside a list, or inside an {@code Index} with Blob keys, is made once that
	 * container exists.</p>
	 *
	 * @param <V> Type of the value the component holds, which is not checked
	 * @param <C> Component type
	 * @param path The value's path in this area
	 * @param factory Makes the component on its cursor, such as {@code Notes::new}
	 * @return The component the factory made
	 */
	public <V extends ACell, C extends ALatticeComponent<V>> C component(Path path,
			Function<AForkableCursor<V>, C> factory) {
		return factory.apply(cursor().path(ValuePath.keys(cursor().getOrDefault(null), path).keys()));
	}

	/** The value at {@code path} in this area, or null when absent, as its {@link Entry}'s cursor holds it. */
	public ACell read(Path path) {
		return entry(path).read();
	}

	/** Whether a value is at {@code path} in this area, a stored null counting, as {@link Entry#exists}. */
	public boolean contains(Path path) {
		return entry(path).exists();
	}

	/**
	 * Puts {@code value} at {@code path}, as {@link Entry#write}.
	 *
	 * @return Whether a value was there already
	 */
	public boolean write(Path path, ACell value) {
		return entry(path).write(value);
	}

	/**
	 * Adds {@code element} to the list at {@code path}, starting one when
	 * nothing is there, as {@link Entry#append}.
	 *
	 * @return The list's size afterwards
	 */
	public long append(Path path, ACell element) {
		return entry(path).append(element);
	}

	/**
	 * Removes the value at {@code path}, as {@link Entry#delete}. Nothing is
	 * written when it is absent, and the levels above a removed value stay.
	 *
	 * @return Whether a value was removed
	 */
	public boolean delete(Path path) {
		return entry(path).delete();
	}

	/**
	 * Replaces the value at {@code path} with {@code change} applied to it, null
	 * when absent, as {@link Entry#update}. {@code change} may run again on a
	 * retry, so it must be pure.
	 *
	 * @return The new value
	 */
	public ACell update(Path path, UnaryOperator<ACell> change) {
		return entry(path).update(change);
	}

	/**
	 * Creates a map at every level of {@code path} that holds nothing, so that a
	 * change below them can follow. Existing levels are kept.
	 *
	 * @return How many levels were created
	 */
	public int createPath(Path path) {
		return entry(path).createLevels(Math.toIntExact(path.count()));
	}
}
