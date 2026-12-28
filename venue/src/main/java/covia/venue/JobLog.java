package covia.venue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.grid.Job;

/**
 * The venue's job lifecycle log (covia#754): one INFO line per status
 * transition of a recorded Job, on the logger named {@value #LOGGER}, so an
 * operator's log pipeline can see what ran, for whom, and how it ended.
 *
 * <p>Off unless the venue's config sets {@code logging.jobs: true}; with it off
 * the call sites cost a boolean check. Events are key-value pairs, as the
 * audit trail's are ({@link Audit}): the text pattern renders them through
 * {@code %kvp}, the JSON profile as fields.</p>
 *
 * <p>A line names the Job, its operation, who called it and whose account it
 * is in, and its status. Never its input, output or error text, which can
 * carry content. The Job's own record stays the source of truth.</p>
 */
public final class JobLog {

	/** The logger name operators route on. */
	public static final String LOGGER = "JOBS";

	// Event names. Tests assert against these.
	/** A Job was admitted and recorded. */
	public static final String CREATED = "job.created";
	/** A Job moved between non-terminal statuses. */
	public static final String STATUS = "job.status";
	/** A Job reached a terminal status. */
	public static final String FINISHED = "job.finished";

	// Keys events carry.
	public static final String K_EVENT = "event";
	public static final String K_VENUE = "venue";
	public static final String K_JOB = "job";
	public static final String K_OPERATION = "operation";
	public static final String K_NAME = "name";
	public static final String K_ADAPTER = "adapter";
	public static final String K_PARENT = "parent";
	public static final String K_CALLER = "caller";
	public static final String K_OWNER = "owner";
	public static final String K_STATUS = "status";
	public static final String K_FROM = "from";
	public static final String K_DURATION_MS = "durationMs";
	public static final String K_ERROR_CODE = "errorCode";

	private static final Logger log = LoggerFactory.getLogger(LOGGER);

	/** A job log that records nothing. */
	public static final JobLog OFF = new JobLog(false, null);

	private final boolean enabled;
	private final String venue;

	JobLog(boolean enabled, String venue) {
		this.enabled = enabled;
		this.venue = venue;
	}

	/** Whether this venue logs job transitions. */
	public boolean enabled() {
		return enabled;
	}

	/** Log that {@code job} was admitted and recorded. */
	void created(VenueJob job) {
		if (!enabled) return;
		AMap<AString, ACell> data = job.getData();
		emit(CREATED, job, data, null);
	}

	/**
	 * Log a committed status transition of {@code job} from {@code from} (null
	 * when unknown) to the status in {@code data}.
	 */
	void transition(VenueJob job, AMap<AString, ACell> data, AString from) {
		if (!enabled) return;
		emit(Job.isFinished(data) ? FINISHED : STATUS, job, data, from);
	}

	private void emit(String event, VenueJob job, AMap<AString, ACell> data, AString from) {
		LoggingEventBuilder b = log.atInfo()
			.addKeyValue(K_EVENT, event)
			.addKeyValue(K_VENUE, venue);
		String requestId = MDC.get(Audit.K_REQUEST_ID);
		if (requestId != null) b = b.addKeyValue(Audit.K_REQUEST_ID, requestId);
		b = add(b, K_JOB, job.getID());
		b = add(b, K_OPERATION, data.get(Fields.OP));
		b = add(b, K_NAME, data.get(Fields.NAME));
		b = add(b, K_ADAPTER, data.get(Fields.ADAPTER));
		b = add(b, K_PARENT, data.get(Fields.PARENT));
		b = add(b, K_CALLER, job.getCaller());
		b = add(b, K_OWNER, job.accountDID());
		b = add(b, K_STATUS, data.get(Fields.STATUS));
		b = add(b, K_FROM, from);
		if (FINISHED.equals(event)) {
			if (data.get(Fields.CREATED) instanceof CVMLong created
					&& data.get(Fields.UPDATED) instanceof CVMLong updated) {
				b = b.addKeyValue(K_DURATION_MS, String.valueOf(Math.max(0, updated.longValue() - created.longValue())));
			}
			b = add(b, K_ERROR_CODE, data.get(Fields.ERROR_CODE));
		}
		b.log(event);
	}

	/** A null value is omitted, so optional fields need no branch. */
	private static LoggingEventBuilder add(LoggingEventBuilder b, String key, Object value) {
		return (value == null) ? b : b.addKeyValue(key, String.valueOf(value));
	}
}
