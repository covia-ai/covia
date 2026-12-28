package covia.venue;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;

import convex.core.crypto.AKeyPair;
import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Hash;
import convex.core.data.Maps;
import convex.core.data.AccountKey;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.MapEntry;
import convex.core.data.SignedData;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.exceptions.StoreException;
import convex.core.lang.RT;
import convex.core.store.AStore;
import convex.core.store.MemoryStore;
import convex.core.store.Persister;
import convex.core.util.Utils;
import convex.lattice.LatticeHost;
import convex.lattice.ALatticeComponent;
import convex.lattice.IndexComponent;
import convex.lattice.MapComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.DefaultCursor;
import convex.lattice.cursor.StampedCursor;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.Cursors;
import covia.lattice.Covia;
import covia.lattice.CoviaPath;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.NotFoundException;
import covia.venue.CoviaApplication.VenueRecords;
import covia.venue.migration.MigrationStep;
import covia.venue.migration.VenueMigrations;

/**
 * Authoritative state of a running venue application and its domain components.
 *
 * <p>A VenueState is a working copy of the venue's signed record. Its edits are
 * unsigned: {@link #sync()} signs the reconciled venue into the record once, and
 * publishing the record further belongs to the application and host. Within an
 * application, {@link CoviaApplication#venue} gives the venue's one copy.</p>
 *
 * <p>Ordinary domain mutations are atomic and immediately visible locally.
 * Use {@link #execute} for compound changes, or {@link #transact} when the
 * change returns a result: the callback receives an isolated venue with the
 * same domain API, including children bound to that draft. Success commits the
 * whole change; exceptions discard it and conflicts retry the callback, so
 * {@code transact} returns what the committed run returned. Use only the
 * supplied draft and keep external I/O outside it. Local commit does not imply
 * host publication or physical durability.</p>
 *
 * <pre>{@code
 * venue.execute(draft -> {
 *     var user = draft.users().ensure(did);
 *     user.agents().create(Strings.create("assistant"), config, null, null, null);
 *     user.workspace().write(CoviaPath.parse("assistant/ready"), value);
 * });
 * }</pre>
 *
 * <p>A mounted venue is a working copy of its signed record. Live work is
 * transactions on the copy, which sign and persist nothing: one that meets a
 * concurrent change runs again under its claim. {@link #sync()} publishes the
 * copy into the record, signed once, by the default reconcile: the record takes
 * the copy where only the copy changed, and the copy takes the record where
 * only the record did, which only a snapshot signed with the venue's key and
 * newer than the copy's last publication can change. Where both changed, two
 * writers' versions exist, and forked executions' state invariants and
 * external effects cannot in general be merged: one authoritative running
 * instance owns a venue, so its copy's version replaces the other, and the
 * venue stops for its operator to find the other writer. Any other copy, such
 * as a {@link #fork()}, fails that sync with a merge conflict instead.
 * {@link #merge} selects one complete snapshot by whole-venue LWW, for backup,
 * replication and recovery. Children have no independent publication or merge
 * boundary.</p>
 */
public class VenueState extends ALatticeComponent<ACell> implements TransactionalComponent<ACell, VenueState> {
	/** The venue schema version: the number of {@link VenueMigrations#steps}. */
	public static final long CURRENT_VERSION = VenueMigrations.VERSION;
	public static final String INVALID_STATE = "Venue state must be a keyword-keyed Index";
	public static final String INVALID_VERSION = "Venue :version must be a non-negative integer";
	public static final String UNSUPPORTED_VERSION = "Venue version %d is newer than supported version %d";
	public static final String UNSUPPORTED_ADAPTER_VERSION = "Adapter '%s' state version %d is newer than supported version %d";
	public static final String INVALID_ADAPTER_VERSION = "Adapter state version must be a non-negative integer: ";
	public static final String INVALID_STATE_VERSION = "Adapter state version must not be negative: ";
	@Override
	public VenueState rebind(AForkableCursor<ACell> cursor) {
		return new VenueState(cursor, ownerKey, context);
	}

	private final AccountKey ownerKey;
	private final VenueContext context;
	/** The venue value as one timestamped record: local edits stamp it, merges keep the newest. */
	private final StampedCursor<ACell> edits;
	private final Persister persister;
	/** Told when a mounted venue's copy publishes over another writer's version; null for any other copy. */
	private final Consumer<Fork> forked;

	public VenueContext getContext() { return context; }

	@Override
	public AForkableCursor<ACell> cursor() { return edits; }

	/** Merges an incoming snapshot by whole-venue LWW: the newer {@code :timestamp} wins, and a tie keeps this copy. */
	@Override
	public ACell merge(ACell incoming) {
		return storage.updateAndGet(own -> Covia.VENUE.merge(own, incoming));
	}

	/**
	 * Another writer's version of the venue, which the mounted copy's publication
	 * replaced because the copy had changed too.
	 *
	 * @param stamp The copy's {@code :timestamp}, which the record now carries
	 * @param replacedStamp The replaced version's {@code :timestamp}
	 * @param replaced The replaced version's hash, or null if there was none
	 */
	public record Fork(long stamp, long replacedStamp, Hash replaced) {
		/** Whether the replaced version is the newer, so a whole-venue LWW elsewhere may still prefer it. */
		public boolean replacedNewer() {
			return replacedStamp > stamp;
		}
	}

	/**
	 * Logged when a mounted venue publishes over another writer's version: the
	 * venue's key, the replaced version's stamp and hash, then the venue's own stamp.
	 */
	public static final String FORKED = "Venue %s was changed by another writer while it ran: its record held a "
		+ "version stamped %d (%s) that this venue had not written. The venue has written its own version, stamped %d, "
		+ "over it and is stopping. Find what else writes this venue, such as a second instance with its key or state "
		+ "delivered from outside, before restarting it.";

	/** Added to {@link #FORKED} when the replaced version is the newer. */
	public static final String REPLACED_NEWER = " The replaced version is the newer, so a replica, or that version "
		+ "delivered again, may still prefer it.";

	/** Why publishing failed after the record took the copy: its working state could not be persisted. */
	public static final String PERSIST_FAILED = "Unable to persist the venue's working state after publishing it";

	/**
	 * Publishes this copy into its record. A side that alone changed wins, by
	 * Convex's default reconcile: the record takes the copy's changes, and an
	 * unchanged copy takes the record's, which only a newer snapshot signed with
	 * the venue's key can have changed. Where both changed, a mounted venue's copy
	 * owns its record: its version, with its own {@code :timestamp}, replaces the
	 * other writer's, and the venue is told of the {@link Fork}. Any other copy
	 * keeps the default, and fails with a merge conflict. Transactions on the
	 * copy are unaffected: one that meets a concurrent change runs again under
	 * its claim.
	 *
	 * @return The published value
	 */
	@Override
	public ACell sync() {
		if (forked == null) return super.sync();
		ACell published = reconcileRecord();
		try {
			persist(persister);
		} catch (IOException e) {
			throw new StoreException(PERSIST_FAILED, e);
		}
		return published;
	}

	/** Reconcile a mounted copy in memory. Store I/O belongs to publication. */
	ACell reconcileRecord() {
		syncChildren();
		Fork[] found = new Fork[1];
		ACell published = storage().reconcile((base, own, other) -> {
			// Run again whenever the record moves under it; only the last run counts
			found[0] = null;
			if (Utils.equals(own, base)) return other;
			if (Utils.equals(other, base)) return own;
			found[0] = new Fork(Covia.venueTimestamp(own), Covia.venueTimestamp(other),
				(other == null) ? null : other.getHash());
			return own;
		});
		if (found[0] != null) forked.accept(found[0]);
		return published;
	}

	/** Binds working storage and the policy its components share. */
	private VenueState(AForkableCursor<ACell> cursor, AccountKey ownerKey, VenueContext context) {
		this(cursor, ownerKey, context, null, null);
	}

	/**
	 * Binds working storage of its own, persisted through {@code persister}
	 * ({@link #persist(Persister)}), or with its parent when {@code persister} is null.
	 * {@code forked} is given for a mounted venue's copy alone ({@link #sync()}).
	 */
	private VenueState(AForkableCursor<ACell> cursor, AccountKey ownerKey, VenueContext context,
			Persister persister, Consumer<Fork> forked) {
		super(cursor);
		this.persister = persister;
		this.ownerKey = ownerKey;
		this.context = context;
		this.forked = forked;
		// Covia keeps a later stored stamp when the clock moves backwards.
		this.edits = StampedCursor.create(cursor, context::currentTimestamp, Covia::stampVenue);
	}

	/**
	 * Creates a standalone VenueState with its own root cursor.
	 * Suitable for tests and demos.
	 *
	 * @param kp Key pair for signing updates
	 * @return New VenueState instance
	 */
	public static VenueState create(AKeyPair kp) {
		var host = LatticeHost.create(new MemoryStore());
		var application = host.addApplication(new CoviaApplication(host));
		application.mount(kp, new Config(null));
		return application.venue(kp.getAccountKey());
	}

	/**
	 * The application's copy of a mounted venue, signing with the context's
	 * signer and persisted through {@code persister}, the host's, so that once
	 * saved it holds its cells softly. It owns its record: {@code forked} is told
	 * when it publishes over another writer's version ({@link #sync()}).
	 */
	static VenueState draft(VenueRecords venues, AccountKey ownerKey, VenueContext context,
			Persister persister, Consumer<Fork> forked) {
		return new VenueState(venues.workingCopy(ownerKey, context::sign), ownerKey, context,
			Objects.requireNonNull(persister, "persister"), Objects.requireNonNull(forked, "forked"));
	}

	/**
	 * A standalone working copy of a venue under a Covia container, such as a
	 * root cursor held by a test or a store snapshot. Its edits reach the root
	 * only when the caller syncs it. Two copies of one venue do not share
	 * edits, so a venue in an application is reached through
	 * {@link CoviaApplication#venue} instead.
	 *
	 * @param root Cursor at the container holding {@code :grid}
	 * @param ownerKey Venue owner's account key
	 * @param signer Signs a venue value as the owner, or returns null when it
	 *        cannot; the owner's signing rule checks each result
	 * @param context Policy shared by the venue's components
	 * @return Working copy of the venue in the root
	 */
	@SuppressWarnings("unchecked")
	public static VenueState fromRoot(AForkableCursor<?> root, AccountKey ownerKey,
			Function<ACell, SignedData<ACell>> signer, VenueContext context) {
		var venues = CoviaApplication.venueRecords((AForkableCursor<Index<Keyword, ACell>>) root);
		return draft(venues, ownerKey, signer, context);
	}

	/** An unsigned copy of the venue's record that signs into it on sync. */
	private static VenueState draft(VenueRecords venues, AccountKey ownerKey,
			Function<ACell, SignedData<ACell>> signer, VenueContext context) {
		return new VenueState(venues.workingCopy(ownerKey, signer), ownerKey, context);
	}

	/**
	 * Reads the venue owner keys recorded in an already-open store without
	 * constructing a {@link Engine} or binding a venue identity.
	 *
	 * <p>This method neither mutates nor closes the store; ownership remains with
	 * the caller. A fresh store has no venue keys and returns an empty set.</p>
	 *
	 * @param store Open Covia lattice store.
	 * @return Immutable set of persisted venue owner keys.
	 * @throws IOException if the persisted root cannot be read.
	 */
	@SuppressWarnings("unchecked")
	public static Set<AccountKey> peekVenueKeys(AStore store) throws IOException {
		ACell root = Objects.requireNonNull(store, "store").getRootData();
		if (!(root instanceof Index<?, ?> index)) return Set.of();

		ACell value = CoviaApplication.venueRecords(Cursors.root((Index<Keyword, ACell>) index)).records();
		if (!(value instanceof AMap<?, ?> venues) || venues.isEmpty()) return Set.of();

		LinkedHashSet<AccountKey> keys = new LinkedHashSet<>();
		AMap<ACell, ACell> entries = (AMap<ACell, ACell>) venues;
		for (long i = 0; i < entries.count(); i++) {
			MapEntry<ACell, ACell> entry = entries.entryAt(i);
			ACell rawKey = entry.getKey();
			if (rawKey instanceof AccountKey key) {
				keys.add(key);
			} else if (rawKey instanceof ABlob blob && blob.count() == AccountKey.LENGTH) {
				// Map-key canonicalisation may decode AccountKey as its equivalent
				// 32-byte blob; restore the domain type for callers.
				keys.add(AccountKey.create(blob));
			}
		}
		return Collections.unmodifiableSet(keys);
	}

	/**
	 * Schema versions held in a store for one venue.
	 *
	 * @param venue the venue's own {@code :version}, 0 for a legacy venue
	 * @param adapters the state version each versioned adapter has reached
	 */
	public record StoredVersions(long venue, Map<String, Long> adapters) {}

	/**
	 * Reads the schema versions an already-open store holds for one venue,
	 * without constructing an {@link Engine} and without writing. A caller
	 * compares them with {@link #CURRENT_VERSION} and each adapter's
	 * {@code stateVersion()} to learn whether starting a venue on the store will
	 * migrate it, or refuse it with an {@link UnsupportedVersionException}.
	 *
	 * <p>The store stays open and owned by the caller.</p>
	 *
	 * @param store Open Covia lattice store
	 * @param ownerKey The venue's account key
	 * @return the versions, or empty when the store holds no state for this venue
	 * @throws IOException if the persisted root cannot be read
	 */
	public static Optional<StoredVersions> peekVersions(AStore store, AccountKey ownerKey) throws IOException {
		ACell root = Objects.requireNonNull(store, "store").getRootData();
		if (!(root instanceof Index<?, ?>)) return Optional.empty();
		VenueState venue = fromRoot(Cursors.root(root), Objects.requireNonNull(ownerKey, "ownerKey"),
			value -> null, VenueContext.SYSTEM);
		if (venue.get() == null) return Optional.empty();
		return Optional.of(new StoredVersions(venue.version(), venue.adapterVersions()));
	}

	/**
	 * Gets the venue's asset store.
	 *
	 * @return AssetStore cursor wrapper
	 */
	public AssetStore assets() {
		return new AssetStore(collection(Covia.ASSETS, Index.none()));
	}

	/** One level of the venue record; a change creates the level, and the record, when absent. */
	private <T extends ACell> AForkableCursor<T> level(Keyword key) {
		return level(cursor(), key);
	}

	/** Level {@code key} of the venue record at {@code venue}, as {@link #level(Keyword)}. */
	@SuppressWarnings("unchecked")
	static <T extends ACell> AForkableCursor<T> level(AForkableCursor<ACell> venue, Keyword key) {
		return new IndexComponent<Keyword, ACell>((AForkableCursor<Index<Keyword, ACell>>) (AForkableCursor<?>) venue) {
			AForkableCursor<T> selected() { return entry(key); }
		}.selected();
	}

	/** A level that holds a collection: absent, it reads as {@code empty}, so a transaction on it starts from that. */
	private <T extends ACell> AForkableCursor<T> collection(Keyword key, T empty) {
		return DefaultCursor.create(this.<T>level(key), empty);
	}

	/** A string-keyed level of the venue record; a put creates the level when absent. */
	private MapComponent<AString, ACell> mapLevel(Keyword key) {
		return new MapComponent<>(level(key));
	}

	/**
	 * Gets the venue's per-user data store.
	 *
	 * @return Users cursor wrapper
	 */
	public Users users() {
		return new Users(context, collection(Covia.USER_DATA, Maps.empty()));
	}

	/**
	 * A path from the venue starts with its owner's DID, as an address does
	 * ({@code <DID>/<namespace>/<path>}), and {@link Users} resolves it.
	 */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		return (start == end) ? this : users().resolve(segments, start, end);
	}

	/** Atomically provisions account state and its login directory row. */
	public AMap<AString, ACell> provisionLogin(AString id, AString defaultDID,
			AMap<AString, ACell> profile) {
		Objects.requireNonNull(id);
		Objects.requireNonNull(defaultDID);
		Objects.requireNonNull(profile);
		return transact(draft -> {
			AMap<AString, ACell> previous = draft.managedUsers().get(id);
			AString did = previous == null ? null : RT.ensureString(previous.get(Fields.DID));
			if (did == null) did = defaultDID;
			draft.users().create(did);
			AMap<AString, ACell> updated = previous == null ? Maps.empty() : previous;
			for (var entry : profile.entrySet()) updated = updated.assoc(entry.getKey(), entry.getValue());
			draft.managedUsers().putUser(id, updated.assoc(Fields.DID, did));
			return draft.managedUsers().get(id);
		});
	}

	/**
	 * Commits wake intent and its scheduled event together. No timer or job is
	 * touched, including when called inside an enclosing venue transaction.
	 */
	public void setAgentThreadWakeTime(AString owner, AString agentId,
			Agent.ThreadKind kind, Blob threadId, long wakeTime) {
		User user = users().user(owner);
		if (user == null) return;
		setAgentThreadWakeTime(owner, agentId, kind, threadId, wakeTime, RT.getIn(user.get(), Users.GENERATION));
	}

	/** Runtime calls retain the generation observed before handing work to the timer. */
	void setAgentThreadWakeTime(AString owner, AString agentId,
			Agent.ThreadKind kind, Blob threadId, long wakeTime, ACell generation) {
		execute(draft -> {
			Agent agent = draft.users().currentUser(owner, generation).agent(agentId);
			if (agent != null && agent.setThreadWakeTime(kind, threadId, wakeTime)) {
				draft.reconcileAgentWake(owner, agent);
			}
		});
	}

	/** Remove a session and its contribution to the agent's earliest wake together. */
	boolean deleteSession(AString owner, AString agentId, Blob sid, ACell generation) {
		return transact(draft -> {
			Agent agent = draft.users().currentUser(owner, generation).agent(agentId);
			if (agent == null) return false;
			ACell removed = agent.sessions().remove(sid);
			if (removed == null) return false;
			if (Session.wakeTime(RT.ensureMap(removed)) > 0) draft.reconcileAgentWake(owner, agent);
			return true;
		});
	}

	/**
	 * Discards a finished request's queued task or pending result. The retained
	 * agent must still belong to this account when the transaction commits.
	 * @return whether the caller should report a changed schedule after commit
	 */
	public boolean discardFinishedTask(Agent retained, Blob taskId) {
		AString owner = retained.getOwner();
		User user = users().user(owner);
		if (user == null) return false;
		ACell generation = RT.getIn(user.get(), Users.GENERATION);
		if (!retained.exists()) return false;
		return transact(draft -> {
			Agent agent = draft.users().currentUser(owner, generation).agent(retained.getAgentId());
			if (agent == null) return false;
			ACell row = agent.getTasks().get(taskId);
			agent.removeTask(taskId);
			if (Task.wakeTime(row) <= 0) return false;
			draft.reconcileAgentWake(owner, agent);
			return true;
		});
	}

	/** Rebuilds the event from existing wake intent, atomically with its handle. */
	public boolean rescheduleAgentWake(AString owner, AString agentId) {
		return transact(draft -> {
			User user = draft.users().user(owner);
			Agent agent = user == null ? null : user.agent(agentId);
			return agent != null && draft.reconcileAgentWake(owner, agent);
		});
	}

	/**
	 * On the draft that fires the agent's wake event {@code fired}: spends the
	 * session wakes due by {@code now}, and makes the event for the next wake. A
	 * session wake makes no work, so no cycle need follow to spend it, and one
	 * left in the past would hide every wake after it. A due task's wake stands,
	 * and its cycle makes the next event. An event triggered early finds the
	 * wake it was for still to come, and is made again.
	 */
	void agentWakeFired(AString owner, AString agentId, Blob fired, long now) {
		User user = users().user(owner);
		Agent agent = (user == null || agentId == null) ? null : user.agent(agentId);
		Blob handle = (agent == null) ? null : agent.wakeHandle();
		if (handle == null || !handle.equals(fired)) return; // a trigger someone scheduled is not the agent's wake
		agent.spendSessionWakes(now);
		long next = agent.earliestWake();
		if (next == 0 || next > now) reconcileAgentWake(owner, agent);
	}

	/** Agent intent and event replacement share this private venue draft. */
	private boolean reconcileAgentWake(AString owner, Agent agent) {
		Blob handle = schedule().replaceAgentWake(owner, agent.getAgentId(), agent.wakeHandle(), agent.earliestWake());
		agent.setWakeHandle(handle);
		return handle != null;
	}

	/** Atomically erases the namespace and login aliases, retaining revocation evidence. */
	@SuppressWarnings("unchecked")
	DeletedUser deleteUser(AString did, AString actor) {
		var now = getContext().currentTimestamp();
		ACell tombstone = Maps.of(Fields.DID, did, Users.DELETED_AT, now, Users.DELETED_BY, actor);
		ACell before = cursor().getAndUpdate(value -> {
			AMap<ACell, ACell> venue = (AMap<ACell, ACell>) value;
			AMap<AString, ACell> users = RT.ensureMap(venue.get(Covia.USER_DATA));
			ACell previous = users == null ? null : users.get(did);
			if (previous == null) throw new NotFoundException(UNKNOWN_USER, did.toString());
			if (RT.getIn(previous, Covia.K_DELETED) != null) {
				AMap<AString, ACell> record = RT.ensureMap(previous);
				return venue.assoc(Covia.USER_DATA, users.assoc(did,
					record.assoc(Users.DELETING, convex.core.data.prim.CVMBool.TRUE)));
			}
			venue = venue.assoc(Covia.USER_DATA, users.assoc(did, Maps.of(Covia.K_DELETED, tombstone,
				Users.DELETING, convex.core.data.prim.CVMBool.TRUE)));
			AMap<AString, ACell> directory = RT.ensureMap(venue.get(Covia.USERS));
			if (directory != null) venue = venue.assoc(Covia.USERS, ManagedUsers.eraseUser(directory, did, actor, now));
			return venue;
		});
		ACell previous = RT.getIn(before, Covia.USER_DATA, did);
		ACell existing = RT.getIn(previous, Covia.K_DELETED);
		return new DeletedUser(existing != null ? existing : tombstone,
			existing == null ? RT.ensureMap(previous) : null);
	}

	record DeletedUser(ACell tombstone, AMap<AString, ACell> previousUser) {}

	/** Adapter storage obtained from a transaction draft stays in that draft. */
	public AdapterState adapterState(String name) {
		return adapterState(name, null);
	}

	/** A worker view guarded against deletion or recreation of its owner. */
	public AdapterState adapterState(String name, AString owner) {
		AdapterState.validateName(name);
		moveLegacyAdapterState(name);
		return AdapterState.bind(this, name, owner);
	}

	private User venueUser() {
		AString did = RT.ensureString(RT.getIn(get(), Covia.DID));
		return did == null ? null : users().user(did);
	}

	private ACell legacyState(String path) {
		User host = venueUser();
		return host == null ? null : host.readInternalPath(CoviaPath.parse(path));
	}

	public static final String LEGACY_STATE_CONFLICT = "Conflicting legacy venue state at ";

	/**
	 * Moves an adapter's value at the legacy {@code w/adapters/<name>} to
	 * {@code :adapters/<name>} exactly, removing the old copy in the same commit.
	 */
	private void moveLegacyAdapterState(String name) {
		String path = "w/adapters/" + name;
		AString key = Strings.create(name);
		requireSupportedVersion();
		if (legacyState(path) == null) return;
		execute(draft -> {
			draft.requireSupportedVersion();
			ACell legacy = draft.legacyState(path);
			if (legacy == null) return;
			AMap<ACell, ACell> adapters = RT.ensureMap(RT.getIn(draft.get(), Covia.ADAPTERS));
			boolean present = adapters != null && adapters.containsKey(key);
			if (present && !Objects.equals(adapters.get(key), legacy)) {
				// There is no generic merge for arbitrary adapter-owned values.
				throw new IllegalStateException(LEGACY_STATE_CONFLICT + path);
			}
			if (!present) draft.mapLevel(Covia.ADAPTERS).put(key, legacy);
			draft.venueUser().deleteInternalPath(CoviaPath.parse(path));
		});
	}

	/** Only unfinished work is indexed here; no user/job scan is needed on startup. */
	AMap<AString, ACell> pendingUserDeletions(String name) {
		AMap<AString, ACell> pending = RT.ensureMap(RT.getIn(get(), Covia.USER_DELETIONS, convex.core.data.Strings.create(name)));
		return pending == null ? Maps.empty() : pending;
	}

	DeletedUser beginUserDeletion(AString did, AString actor,
			java.util.Map<String, java.util.function.Consumer<AdapterState>> cleanups) {
		return transact(draft -> {
			DeletedUser deleted = draft.deleteUser(did, actor);
			// The user's job records go with the account, so their entries do too.
			draft.jobIndex().removeOwner(did);
			Set<String> names = new LinkedHashSet<>(cleanups.keySet());
			AMap<AString, ACell> stored = RT.ensureMap(RT.getIn(draft.get(), Covia.ADAPTERS));
			if (stored != null) for (AString name : stored.keySet()) names.add(name.toString());
			AMap<AString, ACell> legacy = RT.ensureMap(draft.legacyState("w/adapters"));
			if (legacy != null) for (AString name : legacy.keySet()) names.add(name.toString());
			// Repeating deletion also repairs tombstones made before adapter hooks existed.
			for (String name : names) {
				AdapterState state = draft.adapterState(name);
				var cleanup = cleanups.get(name);
				if (cleanup != null) cleanup.accept(state);
				draft.markUserDeletion(name, did, deleted.tombstone());
			}
			draft.markUserDeletion("_venue", did, deleted.tombstone());
			return deleted;
		});
	}

	private void markUserDeletion(String name, AString did, ACell tombstone) {
		AMap<AString, ACell> pending = pendingUserDeletions(name).assoc(did, tombstone);
		mapLevel(Covia.USER_DELETIONS).put(convex.core.data.Strings.create(name), pending);
	}

	/** Acknowledge exactly this deletion, opening recreation only when all work is done. */
	void finishUserDeletion(String name, AString did, ACell tombstone) {
		execute(draft -> {
			AMap<AString, ACell> pending = draft.pendingUserDeletions(name);
			if (!Objects.equals(tombstone, pending.get(did))) return;
			pending = pending.dissoc(did);
			AMap<AString, ACell> all = RT.ensureMap(RT.getIn(draft.get(), Covia.USER_DELETIONS));
			AString adapter = convex.core.data.Strings.create(name);
			all = pending.isEmpty() ? all.dissoc(adapter) : all.assoc(adapter, pending);
			draft.level(Covia.USER_DELETIONS).set(all);
			for (ACell value : all.values()) {
				if (RT.getIn(value, did) != null) return;
			}
			draft.users().finishDeletion(did);
		});
	}

	public static final String UNKNOWN_USER = "User is not registered at this venue";

	/** The users whose name and sign-in keys this venue manages; provider/runtime policy belongs to Auth. */
	public ManagedUsers managedUsers() {
		return new ManagedUsers(context, collection(Covia.USERS, Maps.empty()));
	}

	/** The entries of unfinished jobs; the jobs themselves belong to JobManager. */
	public JobIndex jobIndex() {
		return new JobIndex(collection(Covia.JOBS, Index.none()));
	}

	/** Stored schedule; timer and execution lifecycle belong to Scheduler. */
	public Schedule schedule() {
		return new Schedule(context, collection(Covia.SCHEDULE, Maps.empty()));
	}

	/** The venue's content, by SHA-256 ({@code :storage}). */
	public ContentStore contents() {
		return new ContentStore(collection(Covia.STORAGE, Index.none()));
	}

	/**
	 * Gets the raw venue state value.
	 *
	 * @return Map-shaped venue value, or null if uninitialised
	 */
	public ACell get() {
		return cursor().getOrDefault(null);
	}

	/** Stored format version. An absent field (or a fresh venue) is legacy version 0. */
	public long version() {
		ACell value = get();
		if (value == null) return 0;
		if (!(value instanceof Index<?, ?> record)) throw new IllegalStateException(INVALID_STATE);
		if (!record.containsKey(Covia.VERSION)) return 0;
		ACell version = record.get(Covia.VERSION);
		if (!(version instanceof CVMLong number) || number.longValue() < 0) {
			throw new IllegalStateException(INVALID_VERSION);
		}
		return number.longValue();
	}

	private long requireSupportedVersion() {
		long version = version();
		if (version > CURRENT_VERSION) throw unsupportedVersion(version);
		return version;
	}

	private static UnsupportedVersionException unsupportedVersion(long version) {
		return new UnsupportedVersionException(UNSUPPORTED_VERSION.formatted(version, CURRENT_VERSION),
			null, version, CURRENT_VERSION);
	}

	/** The state version an adapter has reached; 0 when none is recorded. */
	public long adapterVersion(String name) {
		AdapterState.validateName(name);
		ACell version = RT.getIn(get(), Covia.ADAPTER_VERSIONS, Strings.create(name));
		if (version == null) return 0;
		if (!(version instanceof CVMLong number) || number.longValue() < 0) {
			throw new IllegalStateException(INVALID_ADAPTER_VERSION + name);
		}
		return number.longValue();
	}

	/** Every recorded adapter state version, by adapter name. */
	public Map<String, Long> adapterVersions() {
		AMap<AString, ACell> recorded = RT.ensureMap(RT.getIn(get(), Covia.ADAPTER_VERSIONS));
		if (recorded == null) return Map.of();
		Map<String, Long> versions = new TreeMap<>();
		for (AString name : recorded.keySet()) versions.put(name.toString(), adapterVersion(name.toString()));
		return Collections.unmodifiableMap(versions);
	}

	/**
	 * The recorded state version of an adapter that supports {@code supported},
	 * refusing one recorded above it.
	 */
	long requireAdapterVersion(String name, long supported) {
		long version = adapterVersion(name);
		if (version > supported) {
			throw new UnsupportedVersionException(UNSUPPORTED_ADAPTER_VERSION.formatted(name, version, supported),
				name, version, supported);
		}
		return version;
	}

	/** Records the state version an adapter has reached. */
	void setAdapterVersion(String name, long version) {
		AdapterState.validateName(name);
		mapLevel(Covia.ADAPTER_VERSIONS).put(Strings.create(name), CVMLong.create(version));
	}

	/** One pure step of an adapter's state, from {@code version} to {@code version + 1}. */
	@FunctionalInterface
	public interface StateStep {
		ACell apply(long version, ACell state);
	}

	/**
	 * The migration rules of one adapter's state at {@code :adapters/<name>}:
	 * the version it reads and writes, and its step from each earlier version.
	 *
	 * @param name Adapter name
	 * @param supported State version the adapter supports, 0 when unversioned
	 * @param step Pure step from one version to the next
	 */
	public record AdapterMigration(String name, long supported, StateStep step) {
		public AdapterMigration {
			AdapterState.validateName(name);
			if (supported < 0) throw new IllegalStateException(INVALID_STATE_VERSION + name);
			Objects.requireNonNull(step, "step");
		}
	}

	/**
	 * Migrates one adapter's state in its own transaction with its version. For
	 * an adapter registered after start-up; a current state is not rewritten.
	 */
	public void migrateAdapter(AdapterMigration migration) {
		if (adapterVersion(migration.name()) == migration.supported()) return;
		execute(draft -> draft.migrateAdapterInPlace(migration));
	}

	/**
	 * Only called on a transaction draft: steps run in order, then the version is
	 * recorded. With no state stored there is nothing to misread, so the
	 * adapter's own version is recorded, lower or higher; otherwise state at a
	 * newer version is refused.
	 */
	private void migrateAdapterInPlace(AdapterMigration migration) {
		String name = migration.name();
		long supported = migration.supported();
		long version = adapterVersion(name);
		if (version == supported) return;
		AdapterState state = adapterState(name);
		ACell value = state.get();
		if (value != null) {
			requireAdapterVersion(name, supported);
			ACell migrated = value;
			for (long v = version; v < supported; v++) migrated = migration.step().apply(v, migrated);
			if (migrated != value) state.set(migrated);
		}
		setAdapterVersion(name, supported);
	}

	/**
	 * Apply ordered venue migrations and their version changes in one transaction.
	 * Current venues are a no-op. Callbacks are pure and may retry; failures leave
	 * the entire original value intact.
	 * Adapters' state is not migrated: use {@link #migrate(SecretStore.Keys, List)}.
	 *
	 * @param keys The venue's secret store keys ({@link SecretStore#keys}), which
	 *        read what a step carries over from the venue's secrets
	 */
	public void migrate(SecretStore.Keys keys) {
		migrate(keys, List.of());
	}

	/**
	 * Migrates the venue and the given adapters' state in one transaction: the
	 * venue's steps first, then each adapter's in order. Callable at any time,
	 * on a running venue or on venue state no venue holds, such as a store an
	 * embedder opens before launch. A refusal or a failing step leaves the venue
	 * exactly as it was; current state is not rewritten. Where two migrations
	 * name the same adapter, the caller passes only the one that applies.
	 *
	 * @param keys The venue's secret store keys ({@link SecretStore#keys}), which
	 *        read what a step carries over from the venue's secrets
	 * @param adapters Migration rules of the adapters to migrate with the venue,
	 *        from {@code AAdapter.stateMigration()}
	 * @throws UnsupportedVersionException if the venue, or an adapter's stored
	 *         state, is at a newer version than supported
	 */
	public void migrate(SecretStore.Keys keys, List<AdapterMigration> adapters) {
		execute(draft -> draft.migrateInPlace(keys, adapters));
	}

	/** Only called on a transaction draft: the venue's steps, then each adapter's. */
	private void migrateInPlace(SecretStore.Keys keys, List<AdapterMigration> adapters) {
		migrateInPlace(keys);
		for (AdapterMigration migration : adapters) migrateAdapterInPlace(migration);
	}

	/**
	 * Only called on a transaction draft: each venue step from the stored
	 * version, recording each version reached. Steps are in
	 * {@link VenueMigrations#steps}.
	 */
	private void migrateInPlace(SecretStore.Keys keys) {
		long version = requireSupportedVersion();
		if (version == CURRENT_VERSION) return;
		List<MigrationStep> steps = VenueMigrations.steps(keys);
		while (version < CURRENT_VERSION) {
			ACell value = get();
			ACell migrated = steps.get((int) version).apply(value);
			if (migrated != value) cursor().set(migrated);
			level(Covia.VERSION).set(CVMLong.create(++version));
		}
	}

	/**
	 * Validate compatibility, migrate and initialise identity atomically, before
	 * Engine bootstrap or adapter activation. Existing identity is preserved.
	 * @param did The venue's DID string
	 * @param keys The venue's secret store keys ({@link SecretStore#keys})
	 */
	public void initialise(ACell did, SecretStore.Keys keys) {
		initialise(did, keys, List.of());
	}

	/**
	 * As {@link #initialise(ACell, SecretStore.Keys)}, also migrating the given adapters' state.
	 * The venue's steps run first, then each adapter's in order, then identity is
	 * initialised, all in one transaction: a refusal or a failing step leaves the
	 * venue exactly as it was. Where two migrations name the same adapter, the
	 * caller passes only the one that applies.
	 *
	 * @param did The venue's DID string
	 * @param keys The venue's secret store keys ({@link SecretStore#keys})
	 * @param adapters Migration rules of the adapters starting with the venue
	 */
	public void initialise(ACell did, SecretStore.Keys keys, List<AdapterMigration> adapters) {
		execute(draft -> {
			draft.migrateInPlace(keys, adapters);
			@SuppressWarnings("unchecked")
			Index<Keyword, ACell> value = (Index<Keyword, ACell>) draft.get();
			if (!value.containsKey(Covia.DID)) draft.cursor().set(value.assoc(Covia.DID, did));
		});
	}

	/**
	 * Gets this venue's owner account key.
	 *
	 * @return The owner's Ed25519 public key
	 */
	public AccountKey getOwnerKey() {
		return ownerKey;
	}

	/**
	 * Creates independent working state. Its sync publishes it into this copy,
	 * unsigned, and fails with a merge conflict, keeping the fork, when both
	 * changed ({@link #sync()}).
	 * For compound local edits with conflict retry, use {@link #execute} or {@link #transact}.
	 */
	@Override
	public VenueState fork() {
		return rebind(storage.fork());
	}

}
