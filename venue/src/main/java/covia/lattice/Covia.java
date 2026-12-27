package covia.lattice;

import java.util.function.Predicate;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.data.Index;
import convex.lattice.ALattice;
import convex.lattice.MapComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.ATransformCursor;
import convex.lattice.cursor.PathCursor;
import convex.lattice.generic.LWWLattice;
import covia.api.Fields;


/**
 * Names and stored shapes of Covia's state, and the merge rule of a venue record.
 *
 * <p>{@code covia.venue.CoviaApplication} composes the root from components:
 * {@code :grid/:venues}, signed by each venue owner, shared content-addressed
 * {@code :grid/:meta}, and independently signed {@code :dlfs} owner regions.
 * Each venue payload is a whole-value LWW register: a newer {@code :timestamp}
 * wins, an external tie retains the local value, and deletions survive
 * reconciliation.</p>
 *
 * <p>A venue is an atomically updated running application instance. LWW is
 * snapshot selection for backup, replication and failover, not an algorithm
 * for combining divergent venue executions. Only one instance is authoritative;
 * atomic local updates and transactions preserve its application invariants.</p>
 *
 * <p>Components explicitly bind signing and timestamp functions to their editing
 * cursors. These lattice definitions describe merge and structure only. Generic
 * cursor paths neither install write policy nor invent missing containers.
 * Adapter values live directly under :adapters. DLFS format compatibility is governed
 * by the upstream filesystem and checked separately.</p>
 */
public final class Covia {

	// ========== Root-level keywords ==========

	/** Keyword for the grid state at the root level */
	public static final Keyword GRID = Keyword.intern("grid");

	/** Keyword for the DLFS (Decentralised Lattice File System) region at root level.
	 *  Independent from venue state — per-user drives signed with user's own key. */
	public static final Keyword DLFS = Keyword.intern("dlfs");

	// ========== Grid-level keywords ==========

	/** Keyword for venues map within grid state */
	public static final Keyword VENUES = Keyword.intern("venues");

	/** Keyword for shared metadata at grid level */
	public static final Keyword META = Keyword.intern("meta");

	// ========== Venue-level keywords (children of the venue :value) ==========

	/** Keyword for the content-addressed asset store */
	public static final Keyword ASSETS = Keyword.intern("assets");

	/** Keyword for content-addressed blob storage */
	public static final Keyword STORAGE = Keyword.intern("storage");

	/** Keyword for the venue DID string (set once at venue creation) */
	public static final Keyword DID = Keyword.intern("did");

	/** Users whose name and sign-in keys the venue manages ({@code ManagedUsers}). */
	public static final Keyword USERS = Keyword.intern("users");

	/** Per-DID user state. */
	public static final Keyword USER_DATA = Keyword.intern("user-data");

	/** Per-venue scheduled-event store. */
	public static final Keyword SCHEDULE = Keyword.intern("schedule");

	/** Adapter-owned components; each adapter defines the value at its name. */
	public static final Keyword ADAPTERS = Keyword.intern("adapters");

	/** Framework-owned unfinished user cleanup, indexed by adapter and DID. */
	public static final Keyword USER_DELETIONS = Keyword.intern("user-deletions");

	/** Framework-owned entries of unfinished jobs, by job id ({@code covia.venue.JobIndex}). */
	public static final Keyword JOBS = Keyword.intern("jobs");

	/** Framework-owned state schema version reached by each adapter, by name. */
	public static final Keyword ADAPTER_VERSIONS = Keyword.intern("adapter-versions");

	/** Persisted venue format version; independent of the running software release. */
	public static final Keyword VERSION = Keyword.intern("version");

	// ========== Venue-value whole-value-LWW plumbing ==========

	/** Timestamp keyword re-stamped on every write to the venue value; LWW picks the newest. */
	static final Keyword K_TIMESTAMP = LWWLattice.KEY_TIMESTAMP;   // :timestamp

	/** User-record metadata slot — framework-owned (not a writable namespace).
	 *  See {@code GRID_LATTICE_DESIGN.md} §"User meta record". */
	public static final AString K_META = Strings.intern("meta");
	/** Framework-owned account tombstone, outside every writable namespace. */
	public static final AString K_DELETED = Strings.intern("deleted");
	/** User-record first-write time, minted once by the stamp. */
	public static final AString K_CREATED = Strings.intern("created");
	/** Agent-record last-modified field. */
	private static final AString K_AGENT_TS = Strings.intern("ts");

	/** Extracts the {@code :timestamp} from the venue value for LWW merge, or 0 if it has none. */
	@SuppressWarnings("unchecked")
	public static long venueTimestamp(ACell v) {
		if (v instanceof AMap<?,?>) {
			ACell t = ((AMap<ACell, ACell>) v).get(K_TIMESTAMP);
			if (t instanceof CVMLong l) return l.longValue();
		}
		return 0;
	}

	/**
	 * One-way ratchet for stamp timestamps: never below the stamp the value
	 * already carries. Components supply the application's live context policy,
	 * but fixed test contexts, explicit timestamp overrides or a
	 * backwards host-clock step can still present a timestamp older than the
	 * value already stored. A plain assoc would REGRESS the stamp, and under
	 * whole-value LWW a regressed
	 * {@code :timestamp} makes the merge discard the newer write wholesale
	 * (observed as lost content/appends). The ratchet makes mixed-age
	 * contexts safe by construction.
	 *
	 * <p>Timestamps are never inflated past the write clock (no {@code +1}
	 * Lamport-style bumps): a stamp is real wall-clock time used to reconcile
	 * external snapshots. Connected local writes do not LWW-merge with their
	 * predecessor; atomic cursor update order decides the current value, so a
	 * later local write wins even within the same millisecond. On an external
	 * equal-stamp merge, the directional Convex contract keeps {@code own} (the
	 * venue's current authoritative value). See covia#214.</p>
	 */
	public static CVMLong ratchet(ACell existing, CVMLong ts) {
		if (existing instanceof CVMLong prev && prev.longValue() > ts.longValue()) return prev;
		return ts;
	}

	/**
	 * The entry {@code key} of the string-keyed hash map at {@code map}, as
	 * {@link MapComponent} gives it: a changed write creates the entry, and
	 * the map when it is absent, while a read finds an absent entry absent.
	 */
	@SuppressWarnings("unchecked")
	public static <T extends ACell> AForkableCursor<T> entry(AForkableCursor<? extends ACell> map, AString key) {
		return new MapComponent<AString, ACell>((AForkableCursor<AHashMap<AString, ACell>>) (AForkableCursor<?>) map) {
			AForkableCursor<T> selected() { return entry(key); }
		}.selected();
	}

	/**
	 * The field {@code key} of a record that must exist. A changed write creates
	 * the field in the record; with no record it is refused with {@code missing},
	 * and a record that cannot hold the field is refused as on any path. A write
	 * that changes nothing is never refused, so a transaction that only reads a
	 * missing record's field succeeds.
	 */
	public static <T extends ACell> AForkableCursor<T> field(AForkableCursor<? extends ACell> record, AString key,
			Supplier<? extends RuntimeException> missing) {
		return new Field<>(record, key, any -> true, missing);
	}

	/**
	 * As {@link #field(AForkableCursor, AString, Supplier)}, of a record that
	 * must also be the one meant: a record {@code meant} refuses counts as
	 * missing, so its field reads as absent and takes no change. Both are
	 * decided on the record each read and each write finds.
	 */
	public static <T extends ACell> AForkableCursor<T> field(AForkableCursor<? extends ACell> record, AString key,
			Predicate<ACell> meant, Supplier<? extends RuntimeException> missing) {
		return new Field<>(record, key, meant, missing);
	}

	private static final class Field<T extends ACell> extends ATransformCursor<T, ACell> {
		private final AString key;
		private final Predicate<ACell> meant;
		private final Supplier<? extends RuntimeException> missing;

		@SuppressWarnings("unchecked")
		Field(AForkableCursor<? extends ACell> record, AString key, Predicate<ACell> meant,
				Supplier<? extends RuntimeException> missing) {
			super((AForkableCursor<ACell>) record);
			this.key = key;
			this.meant = meant;
			this.missing = missing;
		}

		/** The record when it exists and is the one meant, else null. */
		private ACell held(ACell record) {
			return (record != null && meant.test(record)) ? record : null;
		}

		@Override
		protected Object viewValue(ACell record) {
			return held(record) instanceof AMap<?, ?> map && map.containsKey(key) ? map.get(key) : MISSING;
		}

		@Override
		@SuppressWarnings("unchecked")
		protected T view(ACell record) {
			return held(record) instanceof AMap<?, ?> map ? (T) map.get(key) : null;
		}

		/** Only a record that cannot hold the field refuses here; a missing one refuses a change in {@link #write}. */
		@Override
		protected T readForUpdate(ACell record) {
			T value = view(record);
			if (held(record) != null) PathCursor.assocExisting(record, value, key);
			return value;
		}

		@Override
		protected ACell write(ACell record, T value) {
			if (held(record) == null) throw missing.get();
			return PathCursor.assocExisting(record, value, key);
		}
	}

	/** Injects the write-clock timestamp (from the VenueContext) into the venue value's {@code :timestamp}. */
	@SuppressWarnings("unchecked")
	public static ACell stampVenue(ACell v, CVMLong ts) {
		if (v instanceof AMap<?,?>) {
			AMap<ACell, ACell> m = (AMap<ACell, ACell>) v;
			return m.assoc(K_TIMESTAMP, ratchet(m.get(K_TIMESTAMP), ts));
		}
		return v;
	}

	/** Injects a last-modified stamp into an extensible string-keyed record. */
	@SuppressWarnings("unchecked")
	public static ACell stampUpdated(ACell v, CVMLong ts) {
		if (v instanceof AMap<?,?>) {
			AMap<ACell, ACell> m = (AMap<ACell, ACell>) v;
			return m.assoc(Fields.UPDATED, ratchet(m.get(Fields.UPDATED), ts));
		}
		return v;
	}

	/** Injects the existing agent record's {@code ts} last-modified stamp. */
	@SuppressWarnings("unchecked")
	public static ACell stampAgent(ACell v, CVMLong ts) {
		if (v instanceof AMap<?,?>) {
			AMap<ACell, ACell> m = (AMap<ACell, ACell>) v;
			return m.assoc(K_AGENT_TS, ratchet(m.get(K_AGENT_TS), ts));
		}
		return v;
	}

	/**
	 * Maintains the user record's {@code meta} slot on every write: bumps
	 * {@code meta.updated} and mints {@code meta.created} on first activity.
	 * The {@code StampedCursor} deep-write re-stamp means ANY write anywhere
	 * in a user's subtree (agents, sessions, frames, jobs, secrets,
	 * workspace) refreshes {@code meta.updated} — the activity signal for
	 * identity-lifecycle policy (TTL/reaping). Idempotent under CAS retry.
	 * See {@code GRID_LATTICE_DESIGN.md} §"User meta record".
	 *
	 * <p><b>Clock source:</b> the context write policy ({@code ts}). Covia
	 * installs one live application context whose runtime clock is resolved once
	 * per logical write. Pure: safe under CAS retry.</p>
	 *
	 * <p><b>Semantics:</b> only writes <em>into</em> the record pass the
	 * boundary — the bare record-init write in {@code Users.ensure} does not,
	 * so {@code created} marks the identity's first <em>activity</em>, not
	 * its first touch. Deliberate: an ensured-but-never-used identity has no
	 * activity to keep alive.</p>
	 */
	@SuppressWarnings("unchecked")
	public static ACell stampUserMeta(ACell v, CVMLong ts) {
		if (!(v instanceof AMap<?,?>)) return v;
		AMap<ACell, ACell> user = (AMap<ACell, ACell>) v;
		// A late job/agent/secret/workspace write through a retained cursor must
		// never resurrect a deleted account. Preserve only its original tombstone.
		if (user.get(K_DELETED) != null) {
			return convex.core.data.Maps.of(K_DELETED, user.get(K_DELETED));
		}
		AMap<ACell, ACell> meta = (user.get(K_META) instanceof AMap<?,?> m)
			? (AMap<ACell, ACell>) m
			: (AMap<ACell, ACell>) (AMap<?, ?>) convex.core.data.Maps.empty();
		if (meta.get(K_CREATED) == null) meta = meta.assoc(K_CREATED, ts);
		meta = meta.assoc(Fields.UPDATED, ratchet(meta.get(Fields.UPDATED), ts));
		return user.assoc(K_META, meta);
	}

	/** Caller-visible value inside a stamped workspace record. */
	public static final AString WORKSPACE_DATA = Strings.intern("data");

	/**
	 * Order of venue records — the whole per-venue {@code :value}, a keyword
	 * {@code Index}, is one whole-value-LWW node: a newer {@code :timestamp} wins and
	 * a tie keeps own, non-recursively, so deletions and asset GC survive the
	 * propagator merge-back. Local edits are stamped by the venue's
	 * {@code Timestamped} record; each component below creates its own containers.
	 *
	 * <p>This requires one authoritative running instance; signatures authenticate
	 * snapshots but do not fence competing writers. Supported reconciliation
	 * compares stale-vs-fresh snapshots of the same lineage — for which "newest
	 * coherent snapshot wins wholesale" is the right CRDT. Content
	 * ({@code :assets}/{@code :storage}) rides the same node (single-writer, so the
	 * newest value already holds all content, making removal/GC durable). Genuinely
	 * shared multi-writer content lives at grid {@code :meta} (a CAS region).
	 */
	public static final ALattice<ACell> VENUE = new ALattice<>() {
		private final LWWLattice<ACell> order = LWWLattice.create(Covia::venueTimestamp);
		@Override public ACell merge(ACell own, ACell other) { return order.merge(own, other); }
		@Override public boolean checkForeign(ACell value) { return value instanceof Index<?, ?>; }
		@Override public ACell zero() { return null; }
		@Override public <T extends ACell> ALattice<T> path(ACell key) { return null; }
	};

	private Covia() {
		// Prevent instantiation
	}
}
