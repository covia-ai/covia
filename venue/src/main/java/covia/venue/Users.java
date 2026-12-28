package covia.venue;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.lattice.ALatticeComponent;
import convex.lattice.MapComponent;
import convex.lattice.NoSuchPathException;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.lattice.Covia;
import convex.core.lang.RT;

/**
 * The venue's accounts ({@code :user-data}): each user's record, keyed by DID.
 *
 * <p>{@code get(did)} reads a record as stored, bookkeeping and tombstone
 * included. {@link #user} binds a live account's {@link User} to its entry,
 * and {@link #at} binds one for a path whether or not it is live. Accounts are
 * registered with {@link #ensure} or {@link #create}; a record written with
 * the inherited {@code put} or {@code remove} bypasses the account lifecycle.</p>
 */
public class Users extends MapComponent<AString, ACell> implements TransactionalComponent<AHashMap<AString, ACell>, Users> {
	@Override
	public Users rebind(AForkableCursor<AHashMap<AString, ACell>> cursor) {
		return new Users(context, cursor);
	}

	private final VenueContext context;

	public VenueContext getContext() { return context; }

	public static final String ACCOUNT_DELETED = "User account has been deleted";
	static final AString GENERATION = Strings.intern("generation");
	static final AString DELETING = Strings.intern("deleting");
	static final AString DELETED_AT = Strings.intern("deletedAt");
	static final AString DELETED_BY = Strings.intern("deletedBy");

	public boolean isDeleted(AString did) {
		return tombstone(did) != null;
	}

	boolean isDeleting(AString did) {
		return RT.getIn(get(did), DELETING) != null;
	}

	public ACell tombstone(AString did) {
		return did == null ? null : RT.getIn(get(did), Covia.K_DELETED);
	}

	public void requireNotDeleted(AString did) {
		if (isDeleted(did)) throw new AuthException(ACCOUNT_DELETED);
	}

	/** The same lifecycle fence for account cursors and adapter-owned worker state. */
	static void requireCurrent(ACell record, ACell generation) {
		if (RT.getIn(record, Covia.K_DELETED) != null
				|| !java.util.Objects.equals(generation, RT.getIn(record, GENERATION))) {
			throw new AuthException(ACCOUNT_DELETED);
		}
	}

	private static ACell initialise(ACell current) {
		if (RT.getIn(current, Covia.K_DELETED) != null) throw new AuthException(ACCOUNT_DELETED);
		return current != null ? current : Maps.empty();
	}

	Users(VenueContext context, AForkableCursor<AHashMap<AString, ACell>> cursor) {
		super(cursor);
		this.context = context;
	}

	/**
	 * Gets the User for the given DID, or null if the user
	 * doesn't exist (no data written at that cursor path).
	 *
	 * @param did User DID string
	 * @return User wrapping the per-user cursor, or null
	 */
	public User user(String did) {
		return user(Strings.create(did));
	}

	public User user(AString did) {
		AForkableCursor<ACell> userCursor = entry(did);
		ACell current = userCursor.getOrDefault(null);
		if (current == null || RT.getIn(current, Covia.K_DELETED) != null) return null;
		return new User(context, new AccountCursor(userCursor, current), did);
	}

	/**
	 * Capture the secret store before authorising a write. An absent account
	 * gets no record until the first successful write. Deletion or replacement
	 * invalidates the handle, including during a retry of that write.
	 */
	public SecretStore secrets(AString did) {
		AForkableCursor<ACell> slot = entry(did);
		return new User(context, new AccountCursor(slot, slot.getOrDefault(null)), did).secrets();
	}

	/** Resolve a retained account in this draft, refusing deletion or replacement. */
	User currentUser(AString did, ACell generation) {
		AForkableCursor<ACell> userCursor = entry(did);
		ACell current = userCursor.getOrDefault(null);
		if (current == null) throw new AuthException(ACCOUNT_DELETED);
		requireCurrent(current, generation);
		return new User(context, new AccountCursor(userCursor, current), did);
	}

	/**
	 * Gets or creates the User for the given DID.
	 * If no data exists at the user's cursor path, initialises it
	 * with the USER lattice zero value.
	 *
	 * @param did User DID string
	 * @return User, never null
	 */
	public User ensure(String did) {
		return ensure(Strings.create(did));
	}

	public User ensure(AString did) {
		AForkableCursor<ACell> userCursor = entry(did);
		// Atomic init: read-then-set is racy under concurrent first-touches —
		// a late reader could observe null and set(zero), clobbering an earlier
		// writer's committed user data (jobs, secrets, agents).
		ACell current = userCursor.updateAndGet(Users::initialise);
		return new User(context, new AccountCursor(userCursor, current), did);
	}

	/**
	 * Atomically creates an empty registration for a DID if it is not already
	 * present. Unlike {@link #ensure(AString)}, this reports whether the call
	 * actually created the record, which makes administrative provisioning
	 * idempotent and observable.
	 * A completed deletion may be explicitly reprovisioned; its new generation
	 * invalidates every cursor retained from the previous account lifecycle.
	 *
	 * @param did user DID
	 * @return true when a new registration was created
	 */
	public boolean create(AString did) {
		ACell fresh = Maps.of(GENERATION, Strings.create(java.util.UUID.randomUUID().toString()));
		ACell previous = entry(did).getAndUpdate(
			current -> {
				if (RT.getIn(current, DELETING) != null) throw new AuthException(ACCOUNT_DELETED);
				return RT.getIn(current, Covia.K_DELETED) != null ? fresh : initialise(current);
			});
		return previous == null || RT.getIn(previous, Covia.K_DELETED) != null;
	}

	public static final String NOT_EMPTY = "The target account already holds user state";

	/** Lifecycle and activity bookkeeping of a record, never part of a user's state. */
	private static final AString[] FRAMEWORK_SLOTS = { GENERATION, DELETING, Covia.K_DELETED, Covia.K_META };

	private static AMap<AString, ACell> withoutSlots(AMap<AString, ACell> record) {
		for (AString slot : FRAMEWORK_SLOTS) record = record.dissoc(slot);
		return record;
	}

	/** A record's user state without its framework slots, or null for no live record. */
	static AMap<AString, ACell> content(ACell record) {
		AMap<AString, ACell> map = RT.ensureMap(record);
		if (map == null || map.get(Covia.K_DELETED) != null) return null;
		return withoutSlots(map);
	}

	/** A registered user's state without its framework slots, or null if not registered. */
	public AMap<AString, ACell> content(AString did) {
		return content(get(did));
	}

	/**
	 * Registers {@code did} if needed and fills it with user state. The account
	 * must hold none: its own framework slots are kept, and the write through
	 * {@link User} mints its {@code meta} as the account's first activity.
	 *
	 * @return true when this call registered the account
	 */
	boolean restore(AString did, AMap<AString, ACell> state) {
		AMap<AString, ACell> incoming = withoutSlots(state);
		boolean created = create(did);
		User user = user(did);
		if (user == null) throw new AuthException(ACCOUNT_DELETED);
		user.cursor().updateAndGet(current -> {
			AMap<AString, ACell> record = RT.ensureMap(current);
			if (record == null) record = Maps.empty();
			if (!withoutSlots(record).isEmpty()) throw new ConflictException(NOT_EMPTY);
			for (var entry : incoming.entrySet()) record = record.assoc(entry.getKey(), entry.getValue());
			return record;
		});
		return created;
	}

	/** Opens recreation only after runtime cleanup has completed. */
	void finishDeletion(AString did) {
		entry(did).updateAndGet(current -> {
			AMap<AString, ACell> record = RT.ensureMap(current);
			return record != null ? record.dissoc(DELETING) : current;
		});
	}

	/**
	 * The account a path names by its DID, whether or not it is live, bound to
	 * this cursor or transaction draft. Unlike {@link #user}, it is bound however
	 * the record stands: a record that is not live, never registered or a
	 * deleted account's, reads as absent and takes no change, and an account
	 * created later in the same draft is seen. {@link User#exists} says which.
	 *
	 * @param did User DID
	 * @return The account's user, never null
	 */
	public User at(AString did) {
		return new User(context, new PathAccountCursor(entry(did), did), did);
	}

	/**
	 * A path's first segment names a user by DID, and the rest is resolved by
	 * that user ({@link #at}), so a DID with no live account reads as absent. A
	 * first segment that is not a DID names no user.
	 */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		if (start == end) return this;
		AString did = segments[start];
		if (!did.startsWith(DID_PREFIX)) throw new NoSuchPathException(segments, start, end);
		return at(did).resolve(segments, start + 1, end);
	}

	private static final AString DID_PREFIX = Strings.intern("did:");

	/**
	 * Every live account's record, for iteration (e.g. job recovery); deleted
	 * accounts' tombstones are left out.
	 *
	 * @return Map of DID string to user state, empty when there are none
	 */
	public AMap<AString, ACell> getAll() {
		AMap<AString, ACell> all = get();
		for (var entry : all.entrySet()) {
			if (RT.getIn(entry.getValue(), Covia.K_DELETED) != null) all = all.dissoc(entry.getKey());
		}
		return all;
	}
}
