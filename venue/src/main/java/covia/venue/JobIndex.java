package covia.venue;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.IndexComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.DefaultCursor;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.lattice.Covia;
import covia.lattice.Workspace;

/**
 * The venue's entries for its unfinished jobs ({@code :jobs}), by job id: what
 * the venue needs to carry each job to its end. A job's record is what its
 * caller sees; its entry is the venue's own, and no route reads it, except
 * that the job's scratch is reached by path ({@link #scratch}).
 *
 * <p>An entry is written with its job's record when the job is admitted and
 * removed in the same transaction as the update that finishes the job, or with
 * the record or its owner's account. So an entry exists exactly while its
 * job's record is unfinished, and a restart recovers jobs from these entries
 * alone (JOBS.md, Recovery on restart). A job held only in memory has
 * none.</p>
 *
 * <p>The admission writes an entry with {@link #put}, in the same transaction
 * as the job's record, and the finishing update removes it with
 * {@link #remove}.</p>
 */
public final class JobIndex extends ALatticeComponent<Index<Blob, ACell>>
		implements TransactionalComponent<Index<Blob, ACell>, JobIndex> {

	/** The DID of the user whose {@code j/} holds the job's record. */
	public static final AString OWNER = Fields.OWNER;

	/** The job's {@link OutputRules}, as its operation declared them when it was admitted. */
	public static final AString RULES = Strings.intern("rules");

	/**
	 * The state the job runs in, kept from admission until it finishes so that
	 * work it carries on acts with the same authority
	 * ({@link JobManager#jobState}): its frame, what narrows it, the grants
	 * presented, its route and its execution scopes. A mirror, which never
	 * acts, keeps none.
	 */
	public static final AString CONTEXT = Strings.intern("context");

	/**
	 * What the job's adapter keeps to carry it to its end, such as how to reach
	 * a remote job again ({@link JobManager#adapterData}). Only that adapter
	 * reads it.
	 */
	public static final AString ADAPTER_DATA = Strings.intern("adapterData");

	/**
	 * On a mirror's entry, the id of the unrecorded call it stands for
	 * ({@link JobManager#mirror}). No adapter runs a mirror, whichever adapter
	 * its record copies from the call.
	 */
	public static final AString MIRROR_OF = Strings.intern("mirrorOf");

	/**
	 * The job's scratch: what work running in the job writes to {@code t/} for
	 * its own use ({@link #scratch}). It is the one part of an entry a path
	 * reaches, and it goes with the entry when the job finishes.
	 */
	public static final AString SCRATCH = Strings.intern("scratch");

	/** Refusal for a change to the scratch of a job with no entry in the account asked for; names the job. */
	public static final String NO_SCRATCH =
		"A job's scratch (t/) lasts until the job finishes: job %s has finished, or is not a job of this account";

	// Keep the public entry(id) record lookup distinct from IndexComponent's protected cursor lookup.
	private static final class Entries extends IndexComponent<Blob, ACell> {
		Entries(AForkableCursor<Index<Blob, ACell>> cursor) { super(cursor); }
		AForkableCursor<ACell> slot(Blob id) { return entry(id); }
	}

	private final Entries jobs;

	public Index<Blob, ACell> get() { return jobs.get(); }
	public ACell get(Blob id) { return jobs.get(id); }
	public boolean containsKey(Blob id) { return jobs.containsKey(id); }
	public long size() { return jobs.size(); }
	public boolean isEmpty() { return jobs.isEmpty(); }
	public void clear() { jobs.clear(); }
	public ACell put(Blob id, ACell value) { return jobs.put(id, value); }
	public ACell remove(Blob id) { return jobs.remove(id); }

	JobIndex(AForkableCursor<Index<Blob, ACell>> cursor) {
		super(cursor);
		jobs = new Entries(cursor);
	}

	@Override
	public JobIndex rebind(AForkableCursor<Index<Blob, ACell>> cursor) {
		return new JobIndex(cursor);
	}

	/** Every entry, by job id; empty when no job is unfinished. */
	public Index<Blob, ACell> all() {
		Index<Blob, ACell> entries = jobs.get();
		return (entries == null) ? Index.none() : entries;
	}

	/**
	 * One job's entry.
	 *
	 * @param id Job id
	 * @return The entry, or null when the job has none: it is finished, held
	 *         only in memory, or unknown
	 */
	public AMap<AString, ACell> entry(Blob id) {
		return RT.ensureMap(jobs.get(id));
	}

	/**
	 * Changes a job's entry, if it has one.
	 *
	 * @param id Job id
	 * @param change Pure edit of the entry; it may run again on a retried transaction
	 */
	void update(Blob id, UnaryOperator<AMap<AString, ACell>> change) {
		jobs.slot(id).updateAndGet(current -> {
			AMap<AString, ACell> entry = RT.ensureMap(current);
			return (entry == null) ? current : change.apply(entry);
		});
	}

	/**
	 * What a job's adapter keeps to carry it to its end ({@link #ADAPTER_DATA}).
	 *
	 * @return the data, or null when the adapter keeps none or the job has no entry
	 */
	public AMap<AString, ACell> adapterData(Blob id) {
		return RT.ensureMap(RT.getIn(entry(id), ADAPTER_DATA));
	}

	/**
	 * Changes what a job's adapter keeps, if the job has an entry.
	 *
	 * @param change Pure edit of the data, empty when there is none; null removes it
	 */
	public void updateAdapterData(Blob id, UnaryOperator<AMap<AString, ACell>> change) {
		update(id, entry -> {
			AMap<AString, ACell> kept = RT.ensureMap(entry.get(ADAPTER_DATA));
			AMap<AString, ACell> next = change.apply((kept == null) ? Maps.empty() : kept);
			if (next != null && next == kept) return entry;
			return (next == null) ? entry.dissoc(ADAPTER_DATA) : entry.assoc(ADAPTER_DATA, next);
		});
	}

	/**
	 * The scratch of a job kept in {@code owner}'s account ({@link #SCRATCH}),
	 * rooted there, so nothing else in the entry is reached through it. The
	 * index is keyed by job id alone, so the entry is the job's only while
	 * {@code owner} is its owner. With no such entry (the job has finished, is
	 * held only in memory, is unknown or is another account's) the scratch
	 * reads as empty and a change is refused ({@link #NO_SCRATCH}), which the
	 * write itself decides: a write never makes an entry.
	 *
	 * @param owner DID of the user whose {@code j/} holds the job's record
	 * @param id Job id
	 * @return The job's scratch
	 */
	public Workspace scratch(AString owner, Blob id) {
		var scratch = Covia.<ACell>field(jobs.slot(id), SCRATCH,
			entry -> owner.equals(RT.getIn(entry, OWNER)),
			() -> new InvalidInputException(String.format(NO_SCRATCH, id.toHexString())));
		return new Workspace(DefaultCursor.create(scratch, Maps.empty()));
	}

	/** Removes the entries of every job whose record {@code did} holds. */
	void removeOwner(AString did) {
		cursor().updateAndGet(entries -> {
			if (entries == null) return null;
			Index<Blob, ACell> kept = entries;
			for (var e : entries.entrySet()) {
				if (did.equals(RT.getIn(e.getValue(), OWNER))) kept = kept.dissoc(e.getKey());
			}
			return kept;
		});
	}
}
