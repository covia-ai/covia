package covia.adapter.webhook;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.venue.AdapterState;
import covia.venue.Engine;

/**
 * Durable receipt/deduplication primitive for authenticated provider events.
 * Scope one root to a provider installation/binding. Use the provider event ID,
 * not a delivery attempt/envelope ID. Works for HTTP and socket transports.
 *
 * <p>Accept and claim flush before returning. Pending receipts can be scheduled
 * after restart; STARTED receipts require provider-specific reconciliation and
 * are never automatically replayed. Completing an external send and recording
 * completion cannot be atomic: this does not promise exactly-once effects.
 * Local session delivery can instead use {@link #deliver} on the same venue
 * transaction as input admission; its COMPLETE means delivered, not replied.
 * Processing is claimed once before preprocessing or external work. A known
 * failure becomes FAILED; an interrupted STARTED receipt requires inspection.
 * Durability is that of the venue's configured store (memory/temp are ephemeral).
 * Claims coordinate a single Engine, not independent replicated venue processes.</p>
 */
public final class WebhookInbox {
	public static final AString PENDING = Strings.intern("PENDING");
	public static final AString STARTED = Strings.intern("STARTED");
	public static final AString COMPLETE = Strings.intern("COMPLETE");
	public static final AString FAILED = Strings.intern("FAILED");
	public static final AString RECEIVED_AT = Strings.intern("receivedAt");
	public static final AString COMPLETED_AT = Strings.intern("completedAt");
	public static final AString LAST_ERROR = Strings.intern("lastError");
	public static final AString FAILED_AT = Strings.intern("failedAt");
	public static final String EVENT_REQUIRED = "Webhook event ID is required";
	public static final String NOT_PENDING = "Session delivery receipt must be pending or started";
	public static final String NOT_STARTED = "Webhook receipt must be started before completion";
	public static final String UNKNOWN_EVENT = "Unknown webhook receipt";
	public static final String INVALID_RECEIPT = "Invalid webhook receipt";
	private final Engine engine;
	private final AdapterState workspace;
	private final String root;
	private final Object guard;
	private final BooleanSupplier open;

	public WebhookInbox(Engine engine, AdapterState workspace, String root) {
		this(engine, workspace, root, new Object(), () -> true);
	}

	private WebhookInbox(Engine engine, AdapterState workspace, String root, Object guard, BooleanSupplier open) {
		this.engine = Objects.requireNonNull(engine);
		this.guard = Objects.requireNonNull(guard);
		this.open = Objects.requireNonNull(open);
		this.workspace = Objects.requireNonNull(workspace);
		workspace.path(root + "/check");
		this.root = root;
	}

	/**
	 * This inbox, writing only while {@code open} says so, which it asks holding
	 * the monitor of {@code guard}: once a binding has stopped under that
	 * monitor, no receipt can recreate state it deletes. Call it without holding
	 * the engine's monitor or the guard's, since a write waits for its flush.
	 */
	public WebhookInbox guardedBy(Object guard, BooleanSupplier open) {
		return new WebhookInbox(engine, workspace, root, guard, open);
	}

	/** Persist before acknowledging. Duplicate deliveries return the original receipt; null once the guard has closed. */
	public AMap<AString, ACell> accept(String eventId, ACell input) {
		Objects.requireNonNull(input);
		// Flush duplicates too: the original write may have survived in memory
		// after a failed durability barrier, before the provider retried.
		return flushed(() -> {
			AMap<AString, ACell> record = get(eventId);
			if (record == null) {
				record = Maps.of(Fields.ID, Strings.create(eventId), Fields.INPUT, input,
					Fields.STATUS, PENDING, RECEIVED_AT, engine.currentTimestamp());
				workspace.write(path(eventId), record);
			}
			return record;
		});
	}

	/** Claim once before starting any Job or send. False means already claimed/completed, or that the guard has closed. */
	public boolean claim(String eventId) {
		return flushed(() -> {
			AMap<AString, ACell> record = require(eventId);
			if (!PENDING.equals(record.get(Fields.STATUS))) return null;
			record = record.assoc(Fields.STATUS, STARTED);
			workspace.write(path(eventId), record);
			return record;
		}) != null;
	}

	/** Mark complete only after processing and any required outbound response. */
	public void complete(String eventId) {
		flushed(() -> {
			AMap<AString, ACell> record = require(eventId);
			if (COMPLETE.equals(record.get(Fields.STATUS))) return record;
			if (!STARTED.equals(record.get(Fields.STATUS))) throw new IllegalStateException(NOT_STARTED);
			record = record.assoc(Fields.STATUS, COMPLETE).assoc(COMPLETED_AT, engine.currentTimestamp());
			workspace.write(path(eventId), record);
			return record;
		});
	}

	/** Complete a local session handoff inside its venue transaction. The input
	 * and this receipt commit together; replies do not participate. No flush here. */
	public boolean deliver(covia.venue.VenueState draft, String eventId, Blob sessionId, Blob jobId) {
		AdapterState state = workspace.inVenue(draft);
		AMap<AString, ACell> record = RT.ensureMap(state.read(path(eventId)));
		if (record == null) throw new IllegalArgumentException(UNKNOWN_EVENT);
		if (COMPLETE.equals(record.get(Fields.STATUS))) return false;
		if (!PENDING.equals(record.get(Fields.STATUS)) && !STARTED.equals(record.get(Fields.STATUS))) throw new IllegalStateException(NOT_PENDING);
		state.write(path(eventId), record.assoc(Fields.STATUS, COMPLETE)
			.assoc(Fields.SESSION_ID, sessionId).assoc(Fields.JOB_ID, jobId)
			.assoc(COMPLETED_AT, engine.currentTimestamp()));
		return true;
	}

	/** End a pending or started receipt as FAILED. A completed local admission
	 * remains COMPLETE even if a later flush or reply fails; the caller must
	 * report that failure without claiming the input was rolled back. */
	public AMap<AString, ACell> fail(String eventId, String reason, String error, long now) {
		return flushed(() -> {
			AMap<AString, ACell> record = require(eventId);
			if (!PENDING.equals(record.get(Fields.STATUS)) && !STARTED.equals(record.get(Fields.STATUS))) return null;
			record = record.assoc(Fields.STATUS, FAILED).assoc(Fields.REASON, Strings.create(Objects.requireNonNull(reason)))
				.assoc(FAILED_AT, CVMLong.create(now));
			if (error != null) record = record.assoc(LAST_ERROR, Strings.create(error));
			workspace.write(path(eventId), record);
			return record;
		});
	}

	public AMap<AString, ACell> get(String eventId) {
		ACell value = workspace.read(path(eventId));
		// CVM castMap(nil) is an empty map, not Java null. Absence must remain
		// distinct from a receipt, otherwise a first delivery looks deduplicated.
		if (value == null) return null;
		if (!(value instanceof AMap<?, ?>)) throw new IllegalStateException(INVALID_RECEIPT);
		AMap<AString, ACell> record = RT.castMap(value);
		ACell status = record.get(Fields.STATUS);
		if (!Strings.create(eventId).equals(record.get(Fields.ID)) || record.get(Fields.INPUT) == null
				|| !(PENDING.equals(status) || STARTED.equals(status) || COMPLETE.equals(status) || FAILED.equals(status))) {
			throw new IllegalStateException(INVALID_RECEIPT);
		}
		return record;
	}

	/** Stable snapshot for startup recovery or reconciliation; no execution occurs here. */
	public List<AMap<AString, ACell>> records(AString status) {
		List<AMap<AString, ACell>> result = new ArrayList<>();
		AMap<AString, ACell> entries = RT.castMap(workspace.read(root));
		if (entries != null) for (var entry : entries.entrySet()) {
			AMap<AString, ACell> record = RT.castMap(entry.getValue());
			if (record != null && status.equals(record.get(Fields.STATUS))) result.add(record);
		}
		return List.copyOf(result);
	}

	/** Provider chooses a retention horizon longer than its retry/replay window. */
	public int pruneCompleted(long beforeMillis) {
		Integer pruned = flushed(() -> workspace.withDefault(Maps.empty()).transact(draft -> {
			AMap<AString, ACell> entries = RT.ensureMap(draft.read(root));
			if (entries == null) return null;
			AMap<AString, ACell> kept = entries;
			for (var entry : entries.entrySet()) {
				AMap<AString, ACell> record = RT.ensureMap(entry.getValue());
				if (record != null && COMPLETE.equals(record.get(Fields.STATUS))
						&& record.get(COMPLETED_AT) instanceof CVMLong time && time.longValue() < beforeMillis
						&& record.get(Fields.ID) instanceof AString) {
					kept = kept.dissoc(entry.getKey());
				}
			}
			if (kept == entries) return null;
			draft.write(root, kept);
			return Math.toIntExact(entries.count() - kept.count());
		}));
		return pruned != null ? pruned : 0;
	}

	/**
	 * Runs a change under the engine's monitor and then the guard's, and flushes
	 * it once both are released ({@link Engine#flush}). A change that returns
	 * null wrote nothing, so there is nothing to flush.
	 */
	private <T> T flushed(Supplier<T> change) {
		T result;
		synchronized (engine) {
			synchronized (guard) { result = open.getAsBoolean() ? change.get() : null; }
		}
		if (result != null) engine.flush();
		return result;
	}

	private AMap<AString, ACell> require(String eventId) {
		AMap<AString, ACell> record = get(eventId);
		if (record == null) throw new IllegalArgumentException(UNKNOWN_EVENT);
		return record;
	}

	private String path(String id) {
		if (id == null || id.isEmpty()) throw new IllegalArgumentException(EVENT_REQUIRED);
		return root + "/" + Strings.create(id).getHash().toHexString();
	}
}
