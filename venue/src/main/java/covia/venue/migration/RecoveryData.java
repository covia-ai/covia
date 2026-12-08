package covia.venue.migration;

import static covia.venue.migration.Records.vectorValues;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.lattice.Covia;
import covia.lattice.Namespace;
import covia.venue.JobIndex;

/**
 * Venue version 4 to 5: a job's record holds what its caller is told. What the
 * venue or the job's adapter kept there only to recover the job is theirs, in
 * the job's entry, and so is the scratch its work wrote through {@code t/}.
 *
 * <p>Every job record loses its {@code mirrorOf}, {@code remoteAgent} and
 * {@code temp}, and a record of the Claude Code adapter's its {@code project}
 * and {@code kind}. So do the copies of its children's records an
 * orchestration's record shows as {@code steps}.</p>
 *
 * <p>An unfinished job still needs them, so its entry takes them: a mirror's
 * entry names its call as {@code mirrorOf}, the entry's adapter data takes
 * {@code remoteAgent}, and the {@code kind} and {@code project} of a Claude
 * Code session, and the entry keeps {@code temp} as its {@code scratch}. A
 * finished job has no entry: nothing recovers it, and its scratch ended with
 * it.</p>
 */
public final class RecoveryData implements MigrationStep {

	/** On a mirror's record, the call it stood for. */
	static final AString MIRROR_OF = Strings.intern("mirrorOf");

	/** On a record of the remoteagent adapter's, the agent it asked. */
	static final AString REMOTE_AGENT = Strings.intern("remoteAgent");

	/** The adapter a job record names when the Claude Code adapter ran it. */
	static final AString CLAUDE_CODE = Strings.intern("claudecode");

	/** On a Claude Code record, the project it ran in. */
	static final AString PROJECT = Strings.intern("project");

	/** On a Claude Code record, {@link #SESSION} for a conversation a restart restores. */
	static final AString KIND = Strings.intern("kind");
	static final AString SESSION = Strings.intern("session");

	/** On a record, the scratch the job's work wrote through {@code t/}. */
	static final AString TEMP = Strings.intern("temp");

	@Override
	public ACell apply(ACell venue) {
		if (!(venue instanceof AMap<?, ?> value)) return venue;
		@SuppressWarnings("unchecked")
		AMap<ACell, ACell> root = (AMap<ACell, ACell>) value;
		if (!(root.get(Covia.USER_DATA) instanceof AMap<?, ?> found)) return venue;
		@SuppressWarnings("unchecked")
		AMap<ACell, ACell> users = (AMap<ACell, ACell>) found;
		Index<Blob, ACell> entries = index(root.get(Covia.JOBS));
		Index<Blob, ACell> before = entries;
		for (var user : found.entrySet()) {
			if (!(user.getValue() instanceof AMap<?, ?> state)) continue;
			if (!(state.get(Namespace.J) instanceof Index<?, ?> stored)) continue;
			Index<Blob, ACell> jobs = index(stored);
			Index<Blob, ACell> converted = jobs;
			for (long i = 0, n = jobs.count(); i < n; i++) {
				var job = jobs.entryAt(i);
				AMap<AString, ACell> record = RT.ensureMap(job.getValue());
				if (record == null) continue;
				AMap<AString, ACell> shown = shown(record);
				if (shown == record) continue;
				converted = converted.assoc(job.getKey(), shown);
				AMap<AString, ACell> entry = RT.ensureMap(entries.get(job.getKey()));
				if (entry == null) continue;
				AMap<AString, ACell> keeping = keeping(entry, record);
				if (!keeping.equals(entry)) entries = entries.assoc(job.getKey(), keeping);
			}
			if (converted != jobs) users = users.assoc(user.getKey(), Records.assoc(state, Namespace.J, converted));
		}
		if (entries == before && users == found) return venue;
		AMap<ACell, ACell> result = root.assoc(Covia.USER_DATA, users);
		return (entries == before) ? result : result.assoc(Covia.JOBS, entries);
	}

	/**
	 * A job record without what was kept on it for its recovery or as its
	 * scratch, in itself and in the copies of its children's records; the same
	 * cell when it holds none.
	 */
	static AMap<AString, ACell> shown(AMap<AString, ACell> record) {
		AMap<AString, ACell> result = without(record, MIRROR_OF, REMOTE_AGENT, TEMP);
		if (CLAUDE_CODE.equals(record.get(Fields.ADAPTER))) result = without(result, PROJECT, KIND);
		if (result.get(Fields.STEPS) instanceof AVector<?> steps) {
			ACell converted = vectorValues(steps, step -> {
				AMap<AString, ACell> child = RT.ensureMap(step);
				return (child == null) ? step : shown(child);
			});
			if (converted != steps) result = result.assoc(Fields.STEPS, converted);
		}
		return result;
	}

	/** An unfinished job's entry with what {@code record} kept for its recovery, and its scratch. */
	static AMap<AString, ACell> keeping(AMap<AString, ACell> entry, AMap<AString, ACell> record) {
		AMap<AString, ACell> result = entry;
		ACell call = record.get(MIRROR_OF);
		if (call != null) result = result.assoc(JobIndex.MIRROR_OF, call);
		ACell scratch = record.get(TEMP);
		if (scratch != null) result = result.assoc(JobIndex.SCRATCH, scratch);

		AMap<AString, ACell> kept = RT.ensureMap(entry.get(JobIndex.ADAPTER_DATA));
		AMap<AString, ACell> data = (kept == null) ? Maps.empty() : kept;
		ACell agent = record.get(REMOTE_AGENT);
		if (agent != null) data = data.assoc(REMOTE_AGENT, agent);
		if (CLAUDE_CODE.equals(record.get(Fields.ADAPTER)) && SESSION.equals(record.get(KIND))) {
			data = data.assoc(KIND, SESSION);
			ACell project = record.get(PROJECT);
			if (project != null) data = data.assoc(PROJECT, project);
		}
		return data.isEmpty() ? result : result.assoc(JobIndex.ADAPTER_DATA, data);
	}

	/** {@code map} without {@code keys}; the same cell when it holds none of them. */
	private static AMap<AString, ACell> without(AMap<AString, ACell> map, AString... keys) {
		AMap<AString, ACell> result = map;
		for (AString key : keys) {
			if (result.containsKey(key)) result = result.dissoc(key);
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static Index<Blob, ACell> index(ACell jobs) {
		return (jobs instanceof Index<?, ?> index) ? (Index<Blob, ACell>) index : Index.none();
	}
}
