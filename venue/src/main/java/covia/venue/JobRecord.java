package covia.venue;

import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Path;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import convex.lattice.cursor.StampedCursor;
import covia.api.Fields;
import covia.lattice.AccessPolicy;
import covia.lattice.Covia;
import covia.lattice.CoviaPath;
import covia.lattice.CoviaValue;
import covia.lattice.Namespace;
import covia.lattice.Owner;

/** Primary record of an existing venue job. Updates never create a missing row.
 * Transactions compose data changes only; execution and notifications belong
 * to the runtime after the enclosing transaction commits. */
public final class JobRecord extends ALatticeComponent<ACell>
		implements TransactionalComponent<ACell, JobRecord>, Owner {
	private final VenueContext context;
	private final AForkableCursor<ACell> edits;
	private final AString owner;
	private final Blob id;
	/** Who may use this job's data: see {@link #jobPolicy}. */
	private final AccessPolicy policy;

	/**
	 * @param owner DID of the user whose job this is, or null outside any user
	 * @param id The job's id
	 */
	JobRecord(VenueContext context, AForkableCursor<ACell> storage, AString owner, Blob id) {
		super(storage);
		this.context = context;
		this.owner = owner;
		this.id = id;
		this.policy = (owner == null || id == null) ? null : jobPolicy(owner, id);
		this.edits = StampedCursor.create(storage, context::currentTimestamp, Covia::stampUpdated);
	}

	@Override public AForkableCursor<ACell> cursor() { return edits; }
	@Override public JobRecord rebind(AForkableCursor<ACell> cursor) {
		return new JobRecord(context, cursor, owner, id);
	}

	/**
	 * Work running in a job reaches its scratch, which a grant names
	 * {@code <owner>/j/<id>/temp/<path>}, of right; anything else of the job
	 * needs authority over {@code <owner>/j/<id>/<path>}. The scratch is not in
	 * the record: the venue keeps it with the job's entry
	 * ({@link JobIndex#scratch}), and this policy decides who may use it.
	 */
	private static AccessPolicy jobPolicy(AString owner, Blob id) {
		String base = owner + "/" + Namespace.J + "/" + id.toHexString();
		return (ctx, ability, path) -> {
			if (!path.isEmpty() && Fields.TEMP.equals(path.get(0)) && ctx != null
					&& owner.equals(ctx.getUserDID()) && (isId(id, ctx.getTaskId()) || isId(id, ctx.getJobId()))) {
				return AccessPolicy.Need.OF_RIGHT;
			}
			return AccessPolicy.Need.authorityOver(AccessPolicy.address(base, path));
		};
	}

	/** Whether {@code request}, a request's job or task id, is {@code id}. */
	static boolean isId(Blob id, Blob request) {
		return request != null && id.equals(request);
	}

	/** The job's record, or null when there is no such job. */
	public AMap<AString, ACell> getRecord() { return RT.ensureMap(cursor().getOrDefault(null)); }

	/** A job's data is its record, read-only: only the job's own updates change it. */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		if (start == end) return this;
		return CoviaValue.within(this, cursor(), segments, start, end);
	}

	/** Who may use the job's record and its scratch ({@link #jobPolicy}); none outside any user. */
	@Override
	public AccessPolicy policy() {
		return policy;
	}

	/**
	 * The path below the job that its policy reads for a stretch of its scratch,
	 * as a request's {@code t/} names one: {@code temp/<path>}.
	 */
	public static Path inScratch(Path path) {
		return SCRATCH.concat(path);
	}

	/**
	 * The stretch of the job's scratch that {@code path}, a path below the job,
	 * names: what follows {@code temp}, or null when the path names the record.
	 */
	public static Path scratchIn(Path path) {
		return (!path.isEmpty() && Fields.TEMP.equals(path.get(0))) ? path.slice(1) : null;
	}

	private static final Path SCRATCH = CoviaPath.segments(Fields.TEMP);

	/** Pure record edit; null rejects the edit. Returns the committed record,
	 * or null for a rejected/missing row. */
	AMap<AString, ACell> update(UnaryOperator<AMap<AString, ACell>> action) {
		return Records.ifPresent(this, () -> transact(draft -> {
			AMap<AString, ACell> current = draft.getRecord();
			AMap<AString, ACell> next = current == null ? null : action.apply(current);
			if (next == null) return null;
			return RT.ensureMap(draft.cursor().updateAndGet(value -> next));
		}), null);
	}

	/** History remains appendable after terminal completion. Repeated message IDs
	 * are idempotent, regardless of whether a runtime handle is still cached. */
	public boolean appendHistory(AMap<AString, ACell> message) {
		return update(data -> {
			AVector<ACell> history = RT.ensureVector(data.get(Fields.HISTORY));
			if (history == null) history = Vectors.empty();
			ACell messageId = message.get(Fields.MESSAGE_ID);
			if (messageId != null) {
				for (ACell item : history) {
					if (item instanceof AMap<?, ?> map && messageId.equals(map.get(Fields.MESSAGE_ID))) return null;
				}
			}
			return data.assoc(Fields.HISTORY, history.conj(message));
		}) != null;
	}
}
