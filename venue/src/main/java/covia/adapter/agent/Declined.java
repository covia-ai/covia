package covia.adapter.agent;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.ModelDeclinedException;
import covia.venue.Agent;

/**
 * The entries of a conversation that a model provider declined
 * (AGENT_CONTEXT.md §1.4). When a provider declines a call, the cause is among
 * what the call added since the last one it answered. Sent again, those
 * entries would be declined again, so they are marked: every rendering for a
 * model shows {@link #NOTICE} in their place, and a person's own view still
 * shows what was sent.
 *
 * <p>History is append-only, so a mark is not written into its entries: the
 * frame's {@code declined} vector holds
 * {@code {entries: [position, …], provider?, model?, category?, ts}}, each
 * position being an entry's in the frame's history. A compaction that repeats
 * a marked entry repeats its mark.</p>
 */
public final class Declined {

	private Declined() {}

	/** What a model is shown in place of an entry a provider declined. */
	public static final String NOTICE = "A message here was declined by the model provider and is not shown.";

	private static final AString K_ENTRIES = Strings.intern("entries");
	/** The tools whose result names a load they made. */
	private static final Set<String> LOAD_TOOLS =
		Set.of(HarnessTools.SKILL_LOAD, HarnessTools.CONTEXT_LOAD, HarnessTools.MORE_TOOLS);

	// ========== Marking ==========

	/**
	 * Marks what {@code frame} gained since the last model call that was
	 * answered: new messages, tool results, context the venue added and a
	 * compaction's summary. Entries marked already keep their mark.
	 *
	 * <p>The venue's own runtime notices and the operator's watched context are
	 * marked with the rest and shown afresh by the next call, so one declined
	 * message does not cost the agent its instructions. A load the agent made
	 * among them is undone, so nothing loads its content again but the agent;
	 * a value it was watching already stays hidden until it changes.</p>
	 */
	@SuppressWarnings("unchecked")
	static AMap<AString, ACell> mark(AMap<AString, ACell> frame, ModelDeclinedException declined, CVMLong ts) {
		AMap<AString, ACell> migrated = GoalTreeContext.migrateFrame(frame);
		AVector<ACell> history = GoalTreeContext.history(migrated);
		if (history == null) return frame;
		Map<Long, AMap<AString, ACell>> marks = marks(migrated);
		long answered = lastAnswered(history);
		AVector<ACell> positions = Vectors.empty();
		Set<ACell> marked = new HashSet<>();
		for (long i = answered + 1; i < history.count(); i++) {
			ACell entry = history.get(i);
			if (!markable(entry)) continue;
			marked.add(entry);
			// A repeat of something answered before stands as its original does
			if (original(history, i) <= answered || marks.containsKey(i)) continue;
			positions = positions.conj(CVMLong.create(i));
		}
		if (positions.isEmpty()) return frame;

		AMap<AString, ACell> mark = declined.failureInfo().assoc(K_ENTRIES, positions).assoc(Fields.TS, ts);
		AVector<ACell> all = RT.ensureVector(migrated.get(Fields.DECLINED));
		migrated = migrated.assoc(Fields.DECLINED, (all == null) ? Vectors.of(mark) : all.conj(mark));
		return GoalTreeContext.forgetObservations(undoLoads(migrated, marked), marked);
	}

	/**
	 * The frame without the loads the agent made in the {@code marked} entries.
	 * Their content was declined with the rest, and a load that stayed would be
	 * rendered again by the next compaction, or answered as loaded already.
	 */
	private static AMap<AString, ACell> undoLoads(AMap<AString, ACell> frame, Set<ACell> marked) {
		AMap<AString, ACell> loads = GoalTreeContext.getLoads(frame);
		AMap<AString, ACell> kept = loads;
		for (ACell entry : marked) {
			AString tool = RT.ensureString(RT.getIn(entry, AbstractLLMAdapter.K_NAME));
			if (tool == null || !LOAD_TOOLS.contains(tool.toString())) continue;
			ACell result = RT.getIn(entry, Fields.STRUCTURED_CONTENT);
			// A load that found its content loaded already made none
			if (RT.getIn(result, Skills.K_EXISTING) != null) continue;
			AString key = RT.ensureString(RT.getIn(result, AbstractLLMAdapter.K_PATH));
			if (key != null && Loads.isAgentManaged(kept.get(key))) kept = kept.dissoc(key);
		}
		return (kept == loads) ? frame : GoalTreeContext.withLoads(frame, kept);
	}

	/** Position of the last reply a model gave in this history, or -1. */
	private static long lastAnswered(AVector<ACell> history) {
		for (long i = history.count() - 1; i >= 0; i--) {
			ACell entry = history.get(i);
			if (!GoalTreeContext.ROLE_ASSISTANT.equals(RT.getIn(entry, GoalTreeContext.K_ROLE))) continue;
			if (RT.getIn(entry, GoalTreeContext.K_REPEAT_OF) != null) continue;
			if (RT.getIn(entry, Fields.INTERRUPTED) != null) continue;
			if (!ToolCallIds.allSynthetic(RT.getIn(entry, GoalTreeContext.K_TOOL_CALLS))) return i;
		}
		return -1;
	}

	/** A message, a tool result or a summary; a call the venue wrote keeps its place before its result. */
	private static boolean markable(ACell entry) {
		return GoalTreeContext.isSegment(entry) || (GoalTreeContext.isLiveTurn(entry)
			&& !GoalTreeContext.ROLE_ASSISTANT.equals(RT.getIn(entry, GoalTreeContext.K_ROLE)));
	}

	/** Position of the entry that the one at {@code position} repeats, itself when it repeats none. */
	private static long original(AVector<ACell> history, long position) {
		long at = position;
		while (RT.getIn(history.get(at), GoalTreeContext.K_REPEAT_OF) instanceof CVMLong of
				&& of.longValue() >= 0 && of.longValue() < at) at = of.longValue();
		return at;
	}

	// ========== Reading ==========

	/**
	 * The frame as a model may see it: {@link #NOTICE} in place of every marked
	 * entry. Positions, summaries and tool-call pairing are unchanged. The same
	 * frame when nothing in it is marked.
	 */
	static AMap<AString, ACell> withNotices(AMap<AString, ACell> frame, AString dialect) {
		return apply(frame, (entry, mark) -> notice(entry, dialect).assoc(Fields.DECLINED, mark));
	}

	/**
	 * The frame as the agent or a person reads it back. A person gets every
	 * entry as it was sent, with {@code declined} on each marked one; an agent,
	 * whose reading goes to a model, gets the notice.
	 *
	 * @param forModel whether an agent is reading
	 */
	public static AMap<AString, ACell> forReading(AMap<AString, ACell> frame, boolean forModel) {
		return forModel ? withNotices(frame, Labels.BRACKET)
			: apply(frame, (entry, mark) -> entry.assoc(Fields.DECLINED, mark));
	}

	private static AMap<AString, ACell> apply(AMap<AString, ACell> frame,
			java.util.function.BiFunction<AMap<AString, ACell>, AMap<AString, ACell>, AMap<AString, ACell>> change) {
		Map<Long, AMap<AString, ACell>> marks = marks(frame);
		if (marks.isEmpty()) return frame;
		AVector<ACell> history = GoalTreeContext.history(frame);
		AVector<ACell> shown = history;
		for (long i = 0; i < history.count(); i++) {
			AMap<AString, ACell> mark = marks.get(original(history, i));
			if (mark == null) mark = marks.get(i);
			if (mark != null) shown = shown.assoc(i, change.apply(RT.ensureMap(history.get(i)), mark));
		}
		return frame.assoc(GoalTreeContext.K_HISTORY, shown);
	}

	/** An entry with the notice for its content: a message keeps its sender, a
	 *  tool result its call, and a summary the turns it stands for. Tools it
	 *  added came with a load that was undone ({@link #undoLoads}). */
	private static AMap<AString, ACell> notice(AMap<AString, ACell> entry, AString dialect) {
		if (GoalTreeContext.isSegment(entry)) return entry.assoc(GoalTreeContext.K_SUMMARY, Strings.create(NOTICE));
		AMap<AString, ACell> shown = entry.dissoc(Fields.MESSAGE).dissoc(Fields.STRUCTURED_CONTENT)
			.dissoc(AbstractLLMAdapter.K_IS_ERROR).dissoc(HarnessTools.K_TOOL_ADDITION);
		if (GoalTreeContext.ROLE_TOOL.equals(entry.get(GoalTreeContext.K_ROLE))) {
			return shown.assoc(GoalTreeContext.K_CONTENT, Strings.create(NOTICE));
		}
		// A late tool outcome is no longer one to show as a tool exchange
		if (Agent.SOURCE_TOOL_OUTCOME.equals(shown.get(Agent.K_SOURCE))) shown = shown.dissoc(Agent.K_SOURCE);
		return shown.assoc(GoalTreeContext.K_CONTENT,
			Strings.create(Labels.render(dialect, Labels.Kind.DECLINED, NOTICE)));
	}

	/** Each marked position with its mark, less the positions. */
	private static Map<Long, AMap<AString, ACell>> marks(AMap<AString, ACell> frame) {
		AVector<ACell> all = (frame == null) ? null : RT.ensureVector(frame.get(Fields.DECLINED));
		if (all == null || all.isEmpty()) return Map.of();
		Map<Long, AMap<AString, ACell>> marks = new HashMap<>();
		for (ACell cell : all) {
			AMap<AString, ACell> mark = RT.ensureMap(cell);
			AVector<ACell> entries = (mark == null) ? null : RT.ensureVector(mark.get(K_ENTRIES));
			if (entries == null) continue;
			AMap<AString, ACell> shown = mark.dissoc(K_ENTRIES);
			for (ACell position : entries) {
				if (position instanceof CVMLong at) marks.putIfAbsent(at.longValue(), shown);
			}
		}
		return marks;
	}
}
