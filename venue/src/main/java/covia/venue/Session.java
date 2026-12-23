package covia.venue;

import java.util.Objects;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.lattice.AccessPolicy;
import covia.lattice.CoviaValue;
import covia.lattice.Namespace;
import covia.lattice.Owner;
import convex.lattice.ALatticeComponent;
import convex.lattice.TransactionalComponent;
import convex.lattice.cursor.AForkableCursor;
import covia.api.Fields;
import covia.adapter.agent.GoalTreeContext;
import covia.lattice.Workspace;
import static covia.venue.Agent.*;

/**
 * One agent session: conversation frames, pending input and cycle fences.
 * Updates preserve the owning agent's timestamp/account policies. Missing
 * sessions are never created by this view; {@link Sessions#create} creates them.
 * Transactions compose session changes without runtime services or external I/O.
 */
public final class Session extends ALatticeComponent<ACell>
		implements TransactionalComponent<ACell, Session>, Owner {
	private final VenueContext context;
	private final AString owner;
	private final AString agentId;
	private final Blob id;
	/** Who may use this session's data: see {@link #resolve(AString[], int, int)}. */
	private final AccessPolicy policy;

	/**
	 * @param owner DID of the user whose agent holds the session, or null outside any user
	 * @param agentId The agent that holds the session
	 * @param id The session's id
	 */
	Session(VenueContext context, AForkableCursor<ACell> cursor, AString owner, AString agentId, Blob id) {
		super(cursor);
		this.context = context;
		this.owner = owner;
		this.agentId = agentId;
		this.id = id;
		this.policy = (owner == null) ? null : sessionPolicy(owner, agentId, id);
	}

	@Override public Session rebind(AForkableCursor<ACell> cursor) {
		return new Session(context, cursor, owner, agentId, id);
	}

	/**
	 * The agent serving a session reaches its {@code c} of right; anything else
	 * in the session needs authority over
	 * {@code <owner>/g/<agent>/sessions/<id>/<path>}.
	 */
	private static AccessPolicy sessionPolicy(AString owner, AString agentId, Blob id) {
		String base = owner + "/" + Namespace.G + "/" + agentId + "/" + K_SESSIONS + "/" + id.toHexString();
		return (ctx, ability, path) -> {
			if (!path.isEmpty() && K_C.equals(path.get(0)) && ctx != null
					&& owner.equals(ctx.getUserDID()) && agentId.equals(ctx.getAgentId())
					&& JobRecord.isId(id, ctx.getSessionId())) {
				return AccessPolicy.Need.OF_RIGHT;
			}
			return AccessPolicy.Need.authorityOver(AccessPolicy.address(base, path));
		};
	}

	public Blob getID() { return id; }
	public AMap<AString, ACell> getRecord() { return RT.ensureMap(cursor().getOrDefault(null)); }

	/** The session's workspace ({@code c}); a change to it needs the session. */
	public Workspace workspace() {
		return Workspace.inRecord(cursor(), K_C);
	}

	/**
	 * {@code c} is the session's workspace; the rest of the session is read as
	 * stored. The agent serving the session reaches its {@code c} of right, and
	 * anything else needs authority over
	 * {@code <owner>/g/<agent>/sessions/<id>/<path>}.
	 */
	@Override
	public ALatticeComponent<?> resolve(AString[] segments, int start, int end) {
		return (start < end && K_C.equals(segments[start]))
			? workspace().resolve(segments, start + 1, end) : CoviaValue.within(this, cursor(), segments, start, end);
	}

	/** See {@link #resolve(AString[], int, int)}; none outside any user. */
	@Override
	public AccessPolicy policy() {
		return policy;
	}

	/** Null from the operation means rejection, as does a missing session;
	 * unchanged records still count as accepted. */
	private boolean update(UnaryOperator<AMap<AString, ACell>> action) {
		return Records.ifPresent(this, () -> transact(draft -> {
			AMap<AString, ACell> record = draft.getRecord();
			AMap<AString, ACell> next = record == null ? null : action.apply(record);
			if (next == null) return false;
			draft.cursor().set(next);
			return true;
		}), false);
	}

	/** The epoch of the cycle holding a claim on this session, or null when none does. */
	public ACell cycleEpoch() { return RT.getIn(getRecord(), K_IN_CYCLE); }

	/**
	 * Releases the session's cycle claim without a merge, as startup does for
	 * a cycle no executor runs: any late writes of that cycle are fenced out.
	 */
	public void clearCycle() { update(record -> record.dissoc(K_IN_CYCLE)); }

	/**
	 * Ends the claim of the cycle holding {@code epoch} on this session, as
	 * stopping its agent does; a claim another cycle holds is left alone.
	 */
	void clearCycle(ACell epoch) {
		Objects.requireNonNull(epoch);
		update(record -> epoch.equals(record.get(K_IN_CYCLE)) ? record.dissoc(K_IN_CYCLE) : record);
	}
	/**
	 * The messages waiting for the session's next cycle (AGENT_SESSIONS.md
	 * §5.5.2); empty when there are none or the session does not exist. Not
	 * the agent's {@code pending}, its outbound waits.
	 */
	public AVector<ACell> pending() {
		AVector<ACell> pending = RT.ensureVector(RT.getIn(getRecord(), K_PENDING));
		return pending == null ? Vectors.empty() : pending;
	}
	static final AString K_PENDING = Strings.intern("pending");

	// ========== Reading ==========

	/** The session's frames, root first ({@link #frames(AMap)}). */
	public AVector<ACell> frames() { return frames(getRecord()); }

	/** The session's root frame, or null when it has none. */
	public AMap<AString, ACell> rootFrame() { return rootFrame(getRecord()); }

	/** When the session next wakes its agent; zero when it has no wake time. */
	public long wakeTime() { return wakeTime(getRecord()); }

	/** The job holding an external agent's current turn in this session, or null when none does. */
	public Blob externalJob() { return externalJob(getRecord()); }

	/** The external agent's own id for this conversation, as its backend gave it, or null before it gave one. */
	public ACell remoteSession() { return remoteSession(getRecord()); }

	/** A session record's root frame, or null when it has none. */
	public static AMap<AString, ACell> rootFrame(AMap<AString, ACell> session) {
		AVector<ACell> frames = frames(session);
		return frames.isEmpty() ? null : RT.ensureMap(frames.get(0));
	}

	/** When a session record next wakes its agent; zero when it has no wake time. */
	public static long wakeTime(AMap<AString, ACell> session) {
		return (RT.getIn(session, Fields.WAKE_TIME) instanceof CVMLong time) ? time.longValue() : 0L;
	}

	/** The job holding an external agent's current turn in a session record, or null when none does. */
	public static Blob externalJob(AMap<AString, ACell> session) {
		return Ids.stored(RT.getIn(session, KEY_EXTERNAL, Fields.JOB_ID));
	}

	/** The external agent's own id for a session record's conversation, or null before its backend gave one. */
	public static ACell remoteSession(AMap<AString, ACell> session) {
		return RT.getIn(session, KEY_EXTERNAL, Fields.SESSION_ID);
	}

	static final AString K_C = Strings.intern("c");
	static final AString K_FRAMES   = Strings.intern("frames");
	/** Legacy session loads are migrated into the root frame on cycle admission. */
	static final AString K_LOADS = Strings.intern("loads");
	/** Attempt fence, not a durable executor checkpoint or a wake signal. */
	static final AString K_IN_CYCLE = Strings.intern("inCycle");
	static final AString K_META	 = Strings.intern("meta");
	static final AString K_PARTIES  = Strings.intern("parties");
	static final AString K_CREATED  = Strings.intern("created");
	static final AString K_TURNS	= Strings.intern("turns");
	static final AString K_DESCRIPTION  = Strings.intern("description");
	static final AString K_CONVERSATION = Strings.intern("conversation");

	/**
	 * Claims an attempt and takes its input in one update: migrates frames and
	 * loads, closes the tool calls an interrupted attempt left without a result,
	 * appends the input turns, and drains the presented pending prefix,
	 * preserving messages received since. A later attempt supersedes an
	 * abandoned epoch after restart.
	 */
	public boolean beginCycle(ACell epoch, AVector<ACell> turns, long drainCount) {
		return update(session -> {
			if (session.containsKey(K_FRAMES)) {
				AVector<ACell> frames = GoalTreeContext.migrateFrames(frames(session));
				if (!frames.isEmpty()) {
					frames = GoalTreeContext.repairDanglingToolCalls(frames, GoalTreeContext.TOOL_CALL_DID_NOT_RETURN);
				}
				session = session.assoc(K_FRAMES, frames);
			}
			session = migrateLegacySessionLoads(session);
			session = session.assoc(K_IN_CYCLE, epoch);
			if (turns != null && turns.count() > 0) {
				session = appendTurnsToRoot(session, turns);
			}
			if (drainCount > 0) {
				session = drainPendingPrefix(session, drainCount);
			}
			return session;
		});
	}

	/** Appends a format-aware root turn and its metadata under the attempt fence. */
	public boolean appendRootTurn(ACell expectedEpoch, ACell turn) {
		return update(session -> {
			if (expectedEpoch != null && !expectedEpoch.equals(session.get(K_IN_CYCLE))) return null;
			session = appendTurnsToRoot(session, Vectors.of(turn));
			return session;
		});
	}

	/**
	 * The settings a session may carry in place of its agent's config
	 * ({@link #effectiveConfig}): agent config keys, each optional. Who may
	 * add to the session ({@code accepts}), and the model it runs on: the LLM
	 * operation, the model id, the endpoint and key, and the model's options
	 * and profile.
	 */
	public static final java.util.SortedSet<String> SETTINGS =
		java.util.Collections.unmodifiableSortedSet(new java.util.TreeSet<>(java.util.stream.Stream.concat(
			java.util.stream.Stream.of(Fields.ACCEPTS), Models.MODEL_KEYS.stream())
			.map(AString::toString).toList()));

	/** Refusal of a session setting that is not one of {@link #SETTINGS}. */
	public static final String UNKNOWN_SETTING = "'%s' is not a session setting%s; a session may set: %s";
	/** Refusal of session settings that are not a map. */
	public static final String SETTINGS_NOT_A_MAP = "%s must be a map of session settings";

	/**
	 * The settings stored session {@code session} carries in place of its
	 * agent's config, or null when it carries none.
	 */
	public static AMap<AString, ACell> config(ACell session) {
		AMap<AString, ACell> config = RT.ensureMap(RT.getIn(session, Fields.CONFIG));
		return (config == null || config.isEmpty()) ? null : config;
	}

	/** This session's own settings ({@link #config(ACell)}), or null when it has none. */
	public AMap<AString, ACell> config() {
		return config(getRecord());
	}

	/**
	 * The config that applies in session {@code session}: the session's own
	 * settings composed over the agent's config as {@code agent:update}
	 * composes a change ({@link Agent#mergeConfig}). An agent setting the
	 * session does not carry applies as it is, except that a session naming
	 * another LLM operation does not inherit what set up the agent's
	 * ({@link Models#inheritedBy}).
	 *
	 * @param agentConfig the agent's config (may be null)
	 * @param session the stored session (may be null)
	 * @param defaultLlmOperation the venue's, for an agent whose config names none
	 * @return the config for the session, or {@code agentConfig} when the session carries no settings
	 */
	public static AMap<AString, ACell> effectiveConfig(AMap<AString, ACell> agentConfig, ACell session,
			AString defaultLlmOperation) {
		AMap<AString, ACell> own = config(session);
		if (own == null) return agentConfig;
		return Agent.mergeConfig(Models.inheritedBy(agentConfig, own, defaultLlmOperation), own);
	}

	/**
	 * What is wrong with session settings given as {@code field}, or null when
	 * they are well-formed: a map whose keys are {@link #SETTINGS}, each value
	 * valid for its setting. A setting is cleared by naming it in a
	 * {@link SettingsChange}'s {@code remove}, so null is not a value.
	 */
	public static String settingsProblem(ACell settings, String field) {
		if (!(settings instanceof AMap<?, ?> map)) return SETTINGS_NOT_A_MAP.formatted(field);
		for (var entry : map.entrySet()) {
			AString name = RT.str(entry.getKey());
			String problem = settingProblem(name);
			if (problem != null) return problem;
			String key = name.toString();
			ACell value = entry.getValue();
			if (value == null) return SettingsChange.NULL_SETTING.formatted(key);
			if (Fields.ACCEPTS.toString().equals(key)) {
				problem = Admission.problem(value);
				if (problem != null) return field + "." + key + " " + problem;
			}
		}
		return null;
	}

	/** Null when {@code name} is one of {@link #SETTINGS}, else the reason it is not. */
	public static String settingProblem(AString name) {
		String key = name.toString();
		if (SETTINGS.contains(key)) return null;
		return UNKNOWN_SETTING.formatted(key, covia.utils.NearestNames.hint(key, SETTINGS), String.join(", ", SETTINGS));
	}

	/**
	 * Applies {@code change} to the session's own settings: a setting cleared
	 * leaves the agent's to apply again.
	 *
	 * @return the session's settings after the change, empty when it has none; null when the session does not exist
	 */
	AMap<AString, ACell> updateConfig(SettingsChange change) {
		AMap<AString, ACell>[] after = new AMap[1];
		boolean found = update(session -> {
			AMap<AString, ACell> settings = change.applyTo(config(session));
			after[0] = settings;
			return settings.isEmpty() ? session.dissoc(Fields.CONFIG) : session.assoc(Fields.CONFIG, settings);
		});
		return found ? after[0] : null;
	}

	public boolean setTitle(AString title) {
		return update(session -> {
			AMap<AString, ACell> meta = (session.get(K_META) instanceof AMap m)
				? (AMap<AString, ACell>) m : Maps.empty();
			meta = (title != null) ? meta.assoc(Fields.TITLE, title) : meta.dissoc(Fields.TITLE);
			session = session.assoc(K_META, meta);
			return session;
		});
	}

	/**
	 * Sets when the session next wakes its agent.
	 *
	 * @param time The wake time; zero or less clears it
	 * @return whether the session exists
	 */
	public boolean setWakeTime(long time) {
		return update(session -> (time > 0)
			? session.assoc(Fields.WAKE_TIME, CVMLong.create(time)) : session.dissoc(Fields.WAKE_TIME));
	}

	public void removePendingJob(Blob jobId) {
		update(session -> {
			AVector<ACell> pending = (session.get(K_PENDING) instanceof AVector<?> v)
				? (AVector<ACell>) v : Vectors.empty();
			AVector<ACell> kept = Vectors.empty();
			for (long i = 0; i < pending.count(); i++) {
				ACell envelope = pending.get(i);
				if (!Objects.equals(jobId, chatJob(envelope))) {
					kept = kept.conj(envelope);
				}
			}
			if (kept.count() == pending.count()) return session;
			return session.assoc(K_PENDING, kept);
		});
	}

	/** Atomic frame edit. The function must be pure: conflicts may retry it.
	 * A null epoch skips the fence for coordinated initialisation; owner edits
	 * should use updateQuiescentFrames. Null from fn rejects the edit. */
	public boolean updateFrames(ACell expectedEpoch, UnaryOperator<AVector<ACell>> fn) {
		return updateFrames(expectedEpoch, false, fn);
	}

	/** Owner edits require an idle session in the same atomic update. */
	public boolean updateQuiescentFrames(UnaryOperator<AVector<ACell>> fn) {
		return updateFrames(null, true, fn);
	}

	/** Converts only the idle, unchanged snapshot, without recounting old turns. */
	public boolean migrateHistory(AVector<ACell> expectedFrames) {
		if (expectedFrames == null) return false;
		return updateQuiescentFrames(current ->
			expectedFrames.equals(current) ? GoalTreeContext.migrateFrames(current) : null);
	}

	private boolean updateFrames(ACell expectedEpoch,
			boolean requireQuiescent, UnaryOperator<AVector<ACell>> fn) {
		return update(session -> {
			if (requireQuiescent && session.get(K_IN_CYCLE) != null) return null;
			if (expectedEpoch != null && !expectedEpoch.equals(session.get(K_IN_CYCLE))) {
				return null;   // fence: this cycle no longer owns the session
			}
			AVector<ACell> frames = frames(session);
			AVector<ACell> updatedFrames = fn.apply(frames);
			if (updatedFrames == null || updatedFrames == frames) {
				return updatedFrames == null ? null : session;   // no change — skip the write (and the K_TS bump)
			}
			GoalTreeContext.validateFramesUpdate(frames, updatedFrames);
			session = session.assoc(K_FRAMES, updatedFrames);
			// Compare retained suffixes for history frames. Compaction adds a
			// summary, not a turn; migration must not count flattened archives again.
			AVector<ACell> beforeRoot = rootHistory(frames);
			AVector<ACell> afterRoot = rootHistory(updatedFrames);
			if (afterRoot.count() > beforeRoot.count()) {
				AVector<ACell> appended = Vectors.empty();
				for (long i = beforeRoot.count(); i < afterRoot.count(); i++) {
					ACell entry = afterRoot.get(i);
					if (!GoalTreeContext.isSegment(entry)) appended = appended.conj(entry);
				}
				if (!appended.isEmpty()) session = bumpTurnMeta(session, appended);
			}
			return session;
		});
	}

	/** Number of recorded root conversation turns, retained across compaction. */
	public static long sessionTurnCount(AMap<AString, ACell> session) {
		ACell count = RT.getIn(session, K_META, K_TURNS);
		return (count instanceof CVMLong n) ? n.longValue() : 0;
	}

	/** A saved result remains readable regardless of subsequent conversation. */
	public static AMap<AString, ACell> sessionSummary(AMap<AString, ACell> session, AString instruction) {
		return RT.ensureMap(RT.getIn(session, KEY_SUMMARIES, instruction));
	}

	/** Reuse depends only on the conversation covered, not mutable agent state. */
	public static boolean summaryCovers(AMap<AString, ACell> summary, long turns) {
		return summary != null && summary.get(K_TURNS) instanceof CVMLong covered
			&& covered.longValue() >= turns;
	}

	/**
	 * Whether a session record has durable queued work. {@code inCycle} is an
	 * executor fence, never a wake signal or a resume checkpoint.
	 */
	static boolean sessionHasWork(AMap<AString, ACell> session) {
		ACell pv = session.get(K_PENDING);
		return pv instanceof AVector<?> v && v.count() > 0;
	}

	/**
	 * Whether a queued envelope is a chat, which waits for a reply, rather
	 * than a message, which waits for none: a chat names its chat Job.
	 */
	public static boolean isChat(ACell envelope) {
		return RT.getIn(envelope, Fields.JOB_ID) != null;
	}

	/** The chat Job a queued envelope names, or null for a message. */
	public static Blob chatJob(ACell envelope) {
		return Ids.stored(RT.getIn(envelope, Fields.JOB_ID));
	}

	/**
	 * What a cycle takes from a session's pending queue (AGENT_SESSIONS.md
	 * §5.5.2): the messages ahead of the first chat, and that chat too when
	 * {@code takesChat}. A session's cycle takes one; a task's cycle in the
	 * session takes none, since its reply belongs to the task. The rest waits
	 * for later cycles, so each chat gets the reply of its own cycle.
	 */
	public static AVector<ACell> taken(AMap<AString, ACell> session, boolean takesChat) {
		AVector<ACell> pending = (session != null && session.get(K_PENDING) instanceof AVector<?> pv)
			? (AVector<ACell>) pv : Vectors.empty();
		long n = 0;
		while (n < pending.count()) {
			boolean chat = isChat(pending.get(n));
			if (chat && takesChat) n++;
			if (chat) break;
			n++;
		}
		return (n == pending.count()) ? pending : pending.subVector(0, n);
	}

	/** Whether a task's cycle in this session would take anything from it ({@link #taken}). */
	static boolean hasTaskWork(AMap<AString, ACell> session) {
		return taken(session, false).count() > 0;
	}

	/**
	 * Where a queued envelope stands in the agent's queue: the sequence it was
	 * stamped with at intake ({@link Fields#QUEUED}), else its chat Job's
	 * ({@link #queueKey(Blob)}). One with neither predates both, so it is the oldest.
	 */
	public static long queueKey(ACell envelope) {
		if (RT.getIn(envelope, Fields.QUEUED) instanceof CVMLong queued) return queued.longValue();
		Blob id = chatJob(envelope);
		return (id == null) ? 0L : queueKey(id);
	}

	/**
	 * Where a Job id stands in the agent's queue: its leading eight bytes, the
	 * sequence the venue issues in increasing order (JobManager#nextSequence).
	 */
	public static long queueKey(Blob id) {
		if (id.count() < 8) return 0L;
		long key = 0;
		for (int i = 0; i < 8; i++) key = (key << 8) | (id.byteAt(i) & 0xFF);
		return key;
	}


	/** Publishes against the same session identity; newer coverage wins.
	 * Agent admission checks belong to the enclosing agent transaction. */
	AMap<AString, ACell> saveSummary(AMap<AString, ACell> expected,
			AString instruction, AMap<AString, ACell> summary) {
		if (expected == null) return null;
		long turns = sessionTurnCount(expected);
		ACell created = RT.getIn(expected, K_META, K_CREATED);
		AMap<AString, ACell> saved = summary.assoc(K_TURNS, CVMLong.create(turns))
			.assoc(Fields.TS, context.currentTimestamp());
		ACell committed = cursor().updateAndGet(value -> {
			AMap<AString, ACell> session = RT.ensureMap(value);
			if (session == null || !Objects.equals(created, RT.getIn(session, K_META, K_CREATED))) return value;
			AMap<AString, ACell> existing = sessionSummary(session, instruction);
			if (summaryCovers(existing, turns)) return session;
			AMap<AString, ACell> summaries = RT.ensureMap(session.get(KEY_SUMMARIES));
			if (summaries == null) summaries = Maps.empty();
			return session.assoc(KEY_SUMMARIES, summaries.assoc(instruction, saved));
		});
		AMap<AString, ACell> session = RT.ensureMap(committed);
		if (session == null || !Objects.equals(created, RT.getIn(session, K_META, K_CREATED))) return null;
		AMap<AString, ACell> published = sessionSummary(session, instruction);
		return summaryCovers(published, turns) ? published : null;
	}

	/** Admission is composed with agent status and optional creation by Agent. */
	boolean claimExternalTurn(Blob jobId, AString caller, AVector<ACell> route, ACell content) {
		CVMLong timestamp = context.currentTimestamp();
		return update(session -> {
			AMap<AString, ACell> external = RT.ensureMap(session.get(KEY_EXTERNAL));
			if (external == null) external = Maps.empty();
			ACell claimed = external.get(Fields.JOB_ID);
			if (claimed != null) return jobId.equals(claimed) ? session : null;
			session = appendTurnsToRoot(session, Vectors.of(Maps.of(K_ROLE, ROLE_USER,
				K_CONTENT, content, K_SOURCE, SOURCE_CHAT, K_TURN_TS, timestamp,
				Fields.CALLER, caller, Fields.ROUTE, (route == null) ? Vectors.empty() : route)));
			return session.assoc(KEY_EXTERNAL, external.assoc(Fields.JOB_ID, jobId));
		});
	}

	/** Only the claiming job may release the session and record its response. */
	public void finishExternalTurn(Blob jobId, ACell remoteSession, ACell response) {
		CVMLong timestamp = context.currentTimestamp();
		update(session -> {
			AMap<AString, ACell> external = RT.ensureMap(session.get(KEY_EXTERNAL));
			if (external == null || !jobId.equals(external.get(Fields.JOB_ID))) return null;
			external = external.dissoc(Fields.JOB_ID);
			if (remoteSession != null) external = external.assoc(Fields.SESSION_ID, remoteSession);
			if (response != null) session = appendTurnsToRoot(session, Vectors.of(Maps.of(K_ROLE,
				ROLE_ASSISTANT, K_CONTENT, response, K_SOURCE, SOURCE_CHAT, K_TURN_TS, timestamp)));
			return session.assoc(KEY_EXTERNAL, external);
		});
	}

	public boolean appendPending(ACell envelope) {
		return update(session -> {
			AVector<ACell> pending = RT.ensureVector(session.get(K_PENDING));
			if (pending == null) pending = Vectors.empty();
			return session.assoc(K_PENDING, pending.conj(envelope));
		});
	}

	/** Complete the session part of an agent cycle within its transaction: the
	 * runtime's own turns, the cycle's token usage, and the end of its claim.
	 * The cycle's input entered the conversation when it began. */
	void finishCycle(AVector<ACell> turns, AMap<AString, ACell> tokens) {
		update(session -> {
			if (turns != null && !turns.isEmpty()) session = appendTurnsToRoot(session, turns);
			if (tokens != null) session = bumpMetaTokens(session, tokens);
			return session.dissoc(K_IN_CYCLE);
		});
	}

	/**
	 * Keeps what had arrived of a reply its turn was stopped in, unless the turn
	 * had already kept it. A session deleted meanwhile stays deleted.
	 */
	void keepInterrupted(AString content, CVMLong ts) {
		if (getRecord() == null || content.toString().isBlank()) return;
		update(session -> {
			AVector<ACell> frames = frames(session);
			AVector<ACell> turns = frames.isEmpty() ? Vectors.empty()
				: GoalTreeContext.activeConversation(RT.ensureMap(frames.get(0)));
			ACell last = turns.isEmpty() ? null : turns.get(turns.count() - 1);
			if (RT.getIn(last, Fields.INTERRUPTED) != null && content.equals(RT.getIn(last, Fields.CONTENT))) return session;
			return appendTurnsToRoot(session, Vectors.of(GoalTreeContext.interruptedTurn(content, ts)));
		});
	}

	/** Whether any of stored session {@code session}'s {@code meta.parties} passes {@code test}. */
	static boolean anyParty(ACell session, java.util.function.Predicate<AString> test) {
		AVector<ACell> parties = RT.ensureVector(RT.getIn(session, K_META, K_PARTIES));
		if (parties == null) return false;
		for (long i = 0; i < parties.count(); i++) {
			AString party = RT.ensureString(parties.get(i));
			if (party != null && test.test(party)) return true;
		}
		return false;
	}

	static AMap<AString, ACell> newSession(AString caller,
			AMap<AString, ACell> initialLoads, AMap<AString, ACell> settings, CVMLong created) {
		AMap<AString, ACell> meta = Maps.of(
			K_CREATED, created,
			Fields.UPDATED, created,
			K_TURNS,   CVMLong.create(0),
			K_PARTIES, (caller != null) ? Vectors.of(caller) : Vectors.empty());
		AMap<AString, ACell> rootFrame = GoalTreeContext.createFrame("");
		if (initialLoads != null && initialLoads.count() > 0) {
			rootFrame = rootFrame.assoc(K_LOADS, initialLoads);
		}
		AMap<AString, ACell> session = Maps.of(
			K_C,	   Maps.empty(),
			K_PENDING, Vectors.empty(),
			K_FRAMES,  Vectors.of(rootFrame),
			K_META,	meta);
		return (settings == null || settings.isEmpty()) ? session : session.assoc(Fields.CONFIG, settings);
	}

	/** Preserve inner frame precedence, including nil masks, when flattening loads. */
	static AMap<AString, ACell> migrateLegacySessionLoads(
			AMap<AString, ACell> session) {
		if (!session.containsKey(K_LOADS)) return session;
		AMap<AString, ACell> legacy = (session.get(K_LOADS) instanceof AMap lm)
			? (AMap<AString, ACell>) lm : Maps.empty();
		AVector<ACell> frames = frames(session);
		AMap<AString, ACell> root;
		if (frames.isEmpty() || !(frames.get(0) instanceof AMap)) {
			root = GoalTreeContext.createFrame("");
			frames = Vectors.of(root);
		} else {
			root = (AMap<AString, ACell>) frames.get(0);
		}
		AMap<AString, ACell> frameLoads = (root.get(K_LOADS) instanceof AMap fm)
			? (AMap<AString, ACell>) fm : Maps.empty();
		AMap<AString, ACell> merged = mergeLoadTiers(legacy, frameLoads);
		root = merged.isEmpty() ? root.dissoc(K_LOADS) : root.assoc(K_LOADS, merged);
		return session.assoc(K_FRAMES, frames.assoc(0, root)).dissoc(K_LOADS);
	}

	@SafeVarargs
	static AMap<AString, ACell> mergeLoadTiers(AMap<AString, ACell>... tiers) {
		AMap<AString, ACell> result = Maps.empty();
		for (AMap<AString, ACell> tier : tiers) {
			for (var entry : tier.entrySet()) {
				result = (entry.getValue() == null)
					? result.dissoc(entry.getKey())
					: result.assoc(entry.getKey(), entry.getValue());
			}
		}
		return result;
	}

	/** Appends turns to a session record's root frame and counts them in its metadata. */
	static AMap<AString, ACell> appendTurnsToRoot(AMap<AString, ACell> session,
			AVector<ACell> turnsToAppend) {
		AVector<ACell> frames = frames(session);
		AMap<AString, ACell> rootFrame;
		if (frames.count() == 0) {
			rootFrame = GoalTreeContext.createFrame("");
			frames = Vectors.of(rootFrame);
		} else {
			rootFrame = (AMap<AString, ACell>) frames.get(0);
		}
		rootFrame = GoalTreeContext.appendTurns(rootFrame, turnsToAppend);
		frames = frames.assoc(0, rootFrame);
		session = session.assoc(K_FRAMES, frames);
		return bumpTurnMeta(session, turnsToAppend);
	}

	static AMap<AString, ACell> bumpTurnMeta(AMap<AString, ACell> session,
			AVector<ACell> appended) {
		if (session.get(K_META) instanceof AMap) {
			AMap<AString, ACell> meta = (AMap<AString, ACell>) session.get(K_META);
			long current = (meta.get(K_TURNS) instanceof CVMLong cl) ? cl.longValue() : 0;
			meta = meta.assoc(K_TURNS, CVMLong.create(current + appended.count()));
			long updated = (meta.get(Fields.UPDATED) instanceof CVMLong cl) ? cl.longValue() : 0;
			for (long i = 0; i < appended.count(); i++) {
				ACell ts = RT.getIn(appended.get(i), K_TURN_TS);
				if (ts instanceof CVMLong cl) updated = Math.max(updated, cl.longValue());
			}
			if (updated > 0) meta = meta.assoc(Fields.UPDATED, CVMLong.create(updated));
			session = session.assoc(K_META, meta);
		}
		return session;
	}

	/**
	 * A session record's frames, root first; empty when it has none or there
	 * is no record.
	 *
	 * @throws IllegalArgumentException when its frames are not a vector
	 */
	public static AVector<ACell> frames(AMap<AString, ACell> session) {
		if (session == null || !session.containsKey(K_FRAMES)) return Vectors.empty();
		AVector<ACell> frames = RT.ensureVector(session.get(K_FRAMES));
		if (frames == null) throw new IllegalArgumentException(INVALID_SESSION_FRAMES);
		return frames;
	}

	static AVector<ACell> rootHistory(AVector<ACell> frames) {
		if (frames == null || frames.isEmpty() || !(frames.get(0) instanceof AMap root)) {
			return Vectors.empty();
		}
		AMap<AString, ACell> frame = (AMap<AString, ACell>) root;
		AVector<ACell> conversation = GoalTreeContext.history(frame.containsKey(K_CONVERSATION)
			? GoalTreeContext.migrateFrame(frame) : frame);
		return conversation != null ? conversation : Vectors.empty();
	}

	static AMap<AString, ACell> bumpMetaTokens(AMap<AString, ACell> session,
			AMap<AString, ACell> cycleTokens) {
		if (!(session.get(K_META) instanceof AMap)) return session;
		AMap<AString, ACell> meta = (AMap<AString, ACell>) session.get(K_META);
		AMap<AString, ACell> totals = (meta.get(Fields.TOKENS) instanceof AMap tm)
			? (AMap<AString, ACell>) tm : Maps.empty();
		for (AString k : new AString[] {Fields.INPUT, Fields.OUTPUT, Fields.TOTAL,
				Fields.CACHE_READ, Fields.CACHE_WRITE, Fields.CACHE_WRITE_5M, Fields.CACHE_WRITE_1H}) {
			if (!(cycleTokens.get(k) instanceof CVMLong measured)) continue;
			long add = measured.longValue();
			long current = (totals.get(k) instanceof CVMLong cl) ? cl.longValue() : 0;
			totals = totals.assoc(k, CVMLong.create(current + add));
		}
		if (totals.count() == 0) return session;
		return session.assoc(K_META, meta.assoc(Fields.TOKENS, totals));
	}

	static AMap<AString, ACell> drainPendingPrefix(AMap<AString, ACell> session,
			long drainCount) {
		AVector<ACell> pending = (session.get(K_PENDING) instanceof AVector pv)
			? (AVector<ACell>) pv : Vectors.empty();
		long drop = Math.min(drainCount, pending.count());
		AVector<ACell> remaining = Vectors.empty();
		for (long i = drop; i < pending.count(); i++) {
			remaining = remaining.conj(pending.get(i));
		}
		return session.assoc(K_PENDING, remaining);
	}

}
