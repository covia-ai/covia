package covia.adapter.agent;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.data.util.CellExplorer;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.ConflictException;
import covia.exception.InvalidInputException;
import covia.venue.Agent;

/**
 * Renders a goal tree frame stack into LLM context messages.
 *
 * <p>This is a pure function with no side effects — takes a frame stack and
 * configuration, returns assembled messages. All rendering is testable without
 * an LLM, engine, or lattice.</p>
 *
 * <h3>Context layout (follows attention research: reference at top, recency at bottom)</h3>
 * <ol>
 *   <li>Ancestor context — parent/grandparent conversations at decreasing budgets</li>
 *   <li>Loaded data — inherited + own scoped load events</li>
 *   <li>Conversation — compacted segments + live turns, current frame only</li>
 *   <li>Goal — the subgoal description for the current frame</li>
 * </ol>
 *
 * <p>System prompt and tool schemas are handled separately by ContextAssembler.
 * This class focuses on the goal-tree-specific sections.</p>
 *
 * <h3>Why the layout matters</h3>
 *
 * <p>The progressive-budget ancestor rendering in {@link #renderAncestors}
 * is the central value of the goal-tree design — it's what lets a deep
 * decomposition stay within a fixed context budget while the active frame
 * still gets full fidelity. Removing or flattening it collapses goal-tree
 * to a flat agent. See class-level docs on
 * {@link covia.adapter.agent.GoalTreeAdapter} and
 * {@code venue/docs/GOAL_TREE.md} §"Context Assembly".</p>
 */
public class GoalTreeContext {

	// ========== CVM keys for frame structure ==========

	/** Frame description (the subgoal text that created this frame) */
	static final AString K_DESCRIPTION = Strings.intern("description");

	/** Legacy frame conversation (vector of segments + live turns) */
	static final AString K_CONVERSATION = Strings.intern("conversation");

	/** Append-only frame history, selected by contextStart. */
	static final AString K_HISTORY = Strings.intern("history");

	/** First history position selected for model-context rendering. */
	static final AString K_CONTEXT_START = Strings.intern("contextStart");
	static final AString K_HISTORY_VERSION = Strings.intern("historyVersion");
	static final AString K_HISTORY_RANGE = Strings.intern("historyRange");
	static final CVMLong HISTORY_VERSION = CVMLong.ONE;
	static final String INVALID_HISTORY_VERSION = "Unsupported frame history version";
	static final String INVALID_HISTORY_RANGE = "Summary historyRange must reference an earlier range in the same frame";
	static final String INVALID_CONVERSATION = "conversation must be a vector";
	static final String INVALID_FRAME = "Session frames must be maps";
	public static final String HISTORY_REWRITE = "A frame update cannot replace retained history or downgrade its format";

	static final String INVALID_HISTORY = "history must be a vector and cannot coexist with conversation";
	static final String INVALID_CONTEXT_START = "contextStart must be an integer between zero and history length";
	static final String CONTEXT_START_WITHOUT_HISTORY = "contextStart requires history";

	/** Frame-scoped loads (map of path → load metadata) */
	static final AString K_LOADS = Strings.intern("loads");

	/** Optional initial provider-facing cache projection for this frame.
	 * Semantic session state never depends on its presence. */
	static final AString K_RENDERED_CONTEXT = Strings.intern("renderedContext");

	/** Latest canonical value and exact appended messages for each watched
	 * context declaration. This is durable frame state, not a runtime cache. */
	static final AString K_OBSERVATIONS = Strings.intern("observations");

	/** Frame lifecycle status: absent while live; {@link #STATUS_COMPLETE} /
	 *  {@link #STATUS_FAILED} written in the same CAS as the terminal turn,
	 *  {@link #STATUS_INTERRUPTED} by an operator-suspend settle. Explicit
	 *  markers, not structural inference — interruption cleanup must distinguish
	 *  a committed terminal child from abandoned execution. */
	static final AString K_STATUS = Strings.intern("status");

	/** The toolCall id of the subgoal call that spawned this (child) frame —
	 *  stamped at push so interruption cleanup can match a child back to its
	 *  parent's dangling toolCall unambiguously (identical descriptions are
	 *  legal in one batch). */
	static final AString K_CALL_ID = Strings.intern("callId");

	static final AString STATUS_COMPLETE    = Strings.intern("complete");
	static final AString STATUS_FAILED      = Strings.intern("failed");
	static final AString STATUS_INTERRUPTED = Strings.intern("interrupted");

	/** Returns the frame with its lifecycle status set. */
	public static AMap<AString, ACell> withStatus(AMap<AString, ACell> frame, AString status) {
		return frame.assoc(K_STATUS, status);
	}

	/** The frame's lifecycle status, or null while live. */
	public static AString getStatus(AMap<AString, ACell> frame) {
		return (frame.get(K_STATUS) instanceof AString s) ? s : null;
	}

	/** The frame's spawning toolCall id (child frames), or null. */
	public static AString getCallId(AMap<AString, ACell> frame) {
		return (frame.get(K_CALL_ID) instanceof AString s) ? s : null;
	}

	// ========== Interrupted-conversation repair (pure) ==========

	/** The tool result a cycle start gives each call an interrupted cycle left without one. */
	public static final AString TOOL_CALL_DID_NOT_RETURN = Strings.intern(
		"Error: this tool call did not return — its effects may or may not "
		+ "have applied; verify before retrying.");

	/**
	 * Repairs an interrupted frame stack: every dangling toolCall — an
	 * entry of an assistant turn's {@code toolCalls} with no later tool-result
	 * turn for its id — gets a synthetic tool-result turn appended, so the
	 * conversation is provider-valid again (tool results must follow their
	 * assistant message) and the model learns what happened. Never
	 * re-executes anything: the note tells the agent the call's effects may
	 * or may not have applied, and the agent decides (autonomy principle).
	 *
	 * <p>A dangling call whose id matches a deeper frame's {@code callId} is
	 * an unfinished subgoal — skipped here; the interruption cleanup pops it with the
	 * child's own outcome. Null-id calls are matched positionally within
	 * their batch. At most one synthetic result per call, ever.</p>
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> repairDanglingToolCalls(AVector<ACell> frames, AString note) {
		// ids handled by live child frames (any depth)
		java.util.Set<String> childCallIds = new java.util.HashSet<>();
		for (long i = 0; i < frames.count(); i++) {
			AString cid = getCallId((AMap<AString, ACell>) frames.get(i));
			if (cid != null) childCallIds.add(cid.toString());
		}

		AVector<ACell> repaired = frames;
		for (long fi = 0; fi < frames.count(); fi++) {
			AMap<AString, ACell> frame = (AMap<AString, ACell>) repaired.get(fi);
			AVector<ACell> conv = activeConversation(frame);
			if (conv == null) conv = Vectors.empty();
			AVector<ACell> fixed = conv;
			for (long t = 0; t < conv.count(); t++) {
				ACell turn = conv.get(t);
				if (!ROLE_ASSISTANT.equals(RT.getIn(turn, K_ROLE))) continue;
				ACell tcs = RT.getIn(turn, K_TOOL_CALLS);
				if (!(tcs instanceof AVector<?> calls) || calls.count() == 0) continue;
				for (long c = 0; c < calls.count(); c++) {
					ACell tc = calls.get(c);
					AString id = RT.ensureString(RT.getIn(tc, Strings.intern("id")));
					AString name = RT.ensureString(RT.getIn(tc, Strings.intern("name")));
					if (id != null && childCallIds.contains(id.toString())) continue;
					if (hasToolResultAfter(fixed, t, id, c)) continue;
					AMap<AString, ACell> synthetic = Maps.of(
						K_ROLE, ROLE_TOOL,
						Strings.intern("id"), (id != null) ? id : Strings.intern("unknown"),
						Strings.intern("name"), (name != null) ? name : Strings.intern("unknown"),
						K_CONTENT, note);
					fixed = fixed.conj(synthetic);
				}
			}
			if (fixed != conv) {
				repaired = repaired.assoc(fi, appendTurns(frame, fixed.slice(conv.count(), fixed.count())));
			}
		}
		return repaired;
	}

	/**
	 * True if the frame's conversation contains a tool-result turn with the
	 * given id — the frame-settling pop-dedupe: never synthesise a second
	 * result for a call the parent already has one for.
	 */
	@SuppressWarnings("unchecked")
	public static boolean hasToolResultFor(AMap<AString, ACell> frame, AString id) {
		if (id == null) return false;
		AVector<ACell> conv = activeConversation(frame);
		if (conv == null) conv = Vectors.empty();
		for (long i = 0; i < conv.count(); i++) {
			ACell turn = conv.get(i);
			if (ROLE_TOOL.equals(RT.getIn(turn, K_ROLE))
					&& id.equals(RT.getIn(turn, Strings.intern("id")))) return true;
		}
		return false;
	}

	/**
	 * True if a tool-result turn answering the given call exists after
	 * position {@code assistantIdx}. Id-matched when the call has an id;
	 * positional fallback (the {@code callIdx}-th tool turn following the
	 * assistant turn) for providers that omit ids.
	 */
	private static boolean hasToolResultAfter(AVector<ACell> conv, long assistantIdx,
			AString id, long callIdx) {
		long toolTurnsSeen = 0;
		for (long i = assistantIdx + 1; i < conv.count(); i++) {
			ACell turn = conv.get(i);
			if (!ROLE_TOOL.equals(RT.getIn(turn, K_ROLE))) continue;
			if (id != null) {
				if (id.equals(RT.getIn(turn, Strings.intern("id")))) return true;
			} else {
				if (toolTurnsSeen == callIdx) return true;
			}
			toolTurnsSeen++;
		}
		return false;
	}

	/**
	 * Best-effort result value of a terminal frame, for a pop that must be
	 * synthesised while settling an interrupted stack: a text-completed frame's value is its final
	 * assistant turn's content. Returns null when unrecoverable (e.g. the
	 * complete() tool's input was the value and is not stored) — the caller
	 * substitutes an honest "result may be lost" note.
	 */
	@SuppressWarnings("unchecked")
	public static ACell terminalValue(AMap<AString, ACell> frame) {
		AVector<ACell> conv = activeConversation(frame);
		if (conv == null) conv = Vectors.empty();
		if (conv.count() == 0) return null;
		ACell last = conv.get(conv.count() - 1);
		if (ROLE_ASSISTANT.equals(RT.getIn(last, K_ROLE))
				&& RT.getIn(last, K_TOOL_CALLS) == null) {
			return RT.getIn(last, K_CONTENT);
		}
		return null;
	}

	// ========== CVM keys for compacted segments ==========

	/** Segment summary (LLM-provided) */
	static final AString K_SUMMARY = Strings.intern("summary");

	/** Segment turn count */
	static final AString K_TURNS = Strings.intern("turns");

	/** Segment items (full conversation turns) */
	static final AString K_ITEMS = Strings.intern("items");

	// ========== Message keys ==========

	static final AString K_ROLE = Strings.intern("role");
	static final AString K_CONTENT = Strings.intern("content");
	static final AString K_TOOL_CALLS = Strings.intern("toolCalls");
	static final AString ROLE_SYSTEM = Strings.intern("system");
	static final AString ROLE_USER = Strings.intern("user");
	static final AString ROLE_ASSISTANT = Strings.intern("assistant");
	static final AString ROLE_TOOL = Strings.intern("tool");

	// ========== Budget defaults ==========

	/** Budget for parent frame's ancestor rendering */
	static final int PARENT_BUDGET = 300;

	/** Budget decay factor per ancestor level */
	static final double ANCESTOR_DECAY = 0.5;

	/** Minimum budget for any ancestor level */
	static final int MIN_ANCESTOR_BUDGET = 50;

	// ========== Frame construction ==========

	/**
	 * Creates a new frame with the given description and empty conversation.
	 */
	public static AMap<AString, ACell> createFrame(String description) {
		return Maps.of(
			K_DESCRIPTION, Strings.create(description),
			K_HISTORY_VERSION, HISTORY_VERSION,
			K_HISTORY, Vectors.empty(), K_CONTEXT_START, CVMLong.ZERO);
	}

	/**
	 * Creates a new frame with description and initial loads (inherited from parent).
	 */
	public static AMap<AString, ACell> createFrame(String description, AMap<AString, ACell> loads) {
		return withLoads(createFrame(description), loads);
	}

	/**
	 * The words of a turn's content, for a person to read: a string as it is,
	 * a structured message's {@code text} (as a channel or voice delivers it),
	 * or an agent request's {@code task}, the field
	 * {@code agent:request} names for free-form instructions. Null for
	 * anything else.
	 */
	public static AString turnText(ACell content) {
		if (content instanceof AString s) return s;
		AString text = RT.ensureString(RT.getIn(content, K_MESSAGE_TEXT));
		return (text != null) ? text : RT.ensureString(RT.getIn(content, K_TASK_TEXT));
	}

	private static final AString K_MESSAGE_TEXT = Strings.intern("text");
	private static final AString K_TASK_TEXT = Strings.intern("task");

	// ========== Root goal description generators ==========

	/**
	 * Generates a root goal description from an inbox message.
	 * Inbox messages have {content, caller?} structure.
	 */
	public static String describeMessage(ACell message) {
		AString content = RT.ensureString(RT.getIn(message, K_CONTENT));
		if (content == null) {
			// Chat/message envelopes use "message" not "content"
			content = RT.ensureString(RT.getIn(message, Strings.intern("message")));
		}
		AString caller = RT.ensureString(RT.getIn(message, Strings.intern("caller")));
		String text = (content != null) ? truncate(content.toString(), 200) : "(empty message)";
		if (caller != null) {
			return "Message from " + caller + ": " + text;
		}
		return text;
	}

	/**
	 * Generates a root goal description from a combination of pending work.
	 * Summarises multiple messages and tasks into a single description.
	 */
	@SuppressWarnings("unchecked")
	public static String describeTransitionInput(
			AVector<ACell> messages, AVector<ACell> tasks, AVector<ACell> pending) {
		int msgCount = (messages != null) ? (int) messages.count() : 0;
		int taskCount = (tasks != null) ? (int) tasks.count() : 0;
		int pendingCount = (pending != null) ? (int) pending.count() : 0;

		// Single message — use its content directly
		if (msgCount == 1 && taskCount == 0 && pendingCount == 0) {
			return describeMessage(messages.get(0));
		}

		// Single task — use its input directly (the task IS the user's request)
		if (taskCount == 1 && msgCount == 0 && pendingCount == 0) {
			ACell inputCell = RT.getIn(tasks.get(0), Strings.intern("input"));
			if (inputCell == null) return "Task: (no input)";
			if (inputCell instanceof AString s) return s.toString();
			// Structured input — check for message field, else render as JSON
			AString msgField = RT.ensureString(RT.getIn(inputCell, Strings.intern("message")));
			if (msgField != null) return msgField.toString();
			return convex.core.util.JSON.toString(inputCell);
		}

		// Mixed or multiple — summarise counts
		StringBuilder sb = new StringBuilder("Process");
		boolean first = true;
		if (msgCount > 0) {
			sb.append(" ").append(msgCount).append(" message").append(msgCount > 1 ? "s" : "");
			first = false;
		}
		if (taskCount > 0) {
			if (!first) sb.append(",");
			sb.append(" ").append(taskCount).append(" task").append(taskCount > 1 ? "s" : "");
			first = false;
		}
		if (pendingCount > 0) {
			if (!first) sb.append(",");
			sb.append(" ").append(pendingCount).append(" pending result").append(pendingCount > 1 ? "s" : "");
			first = false;
		}
		if (first) {
			sb.append(" incoming work");
		}
		return sb.toString();
	}

	private static String truncate(String s, int maxLen) {
		if (s.length() <= maxLen) return s;
		return s.substring(0, maxLen - 3) + "...";
	}

	// ========== Segment construction ==========

	/**
	 * Creates a compacted segment from the exact conversation prefix it replaces.
	 * Items may themselves be compacted segments; {@code turns} is therefore the
	 * recursive leaf-turn count, not merely {@code items.count()}. Keeping the
	 * original vector under the segment gives the lattice an auditable,
	 * structurally-shared archive without a second transcript store.
	 */
	public static AMap<AString, ACell> createSegment(String summary, AVector<ACell> items) {
		return Maps.of(
			K_SUMMARY, Strings.create(summary),
			K_TURNS, CVMLong.create(turnCount(items)),
			K_ITEMS, items);
	}

	/** Recursive number of ordinary conversation turns archived by entries. */
	static long turnCount(AVector<ACell> entries) {
		long count = 0;
		for (long i = 0; entries != null && i < entries.count(); i++) {
			ACell entry = entries.get(i);
			if (isSegment(entry)) {
				ACell turns = RT.getIn(entry, K_TURNS);
				if (turns instanceof CVMLong n) count += n.longValue();
			} else if (isLiveTurn(entry)) {
				count++;
			}
		}
		return count;
	}

	/** Total ordinary turns represented by a frame, including nested archives. */
	public static long countTurns(AMap<AString, ACell> frame) {
		return turnCount(activeConversation(frame));
	}

	/**
	 * Returns true if a conversation entry is a compacted segment (has summary plus items or a history range).
	 */
	public static boolean isSegment(ACell entry) {
		if (!(entry instanceof AMap)) return false;
		AMap<?, ?> map = (AMap<?, ?>) entry;
		return map.get(K_SUMMARY) != null && (map.get(K_ITEMS) != null || map.get(K_HISTORY_RANGE) != null);
	}

	/**
	 * Returns true if a conversation entry is a live turn (has role field).
	 */
	public static boolean isLiveTurn(ACell entry) {
		if (!(entry instanceof AMap)) return false;
		return ((AMap<?, ?>) entry).get(K_ROLE) != null;
	}

	// ========== Context rendering ==========

	/**
	 * Selects a frame's current conversation for model-context rendering.
	 *
	 * <p>Legacy frames store that selection directly in {@code conversation}.
	 * History frames select {@code [contextStart, history.count())}. Return the
	 * immutable selection, including unexpanded compacted segments:
	 * selection must not resolve sources, open archives or invalidate a rendered
	 * prefix. Ancestor rendering uses {@link #archivedConversation} to preserve the
	 * exact legacy archive shape exposed by CellExplorer.</p>
	 *
	 * @return the selected vector, or null when the frame/conversation is absent;
	 *         absence is distinct from an empty vector in ancestor rendering
	 * @throws InvalidInputException for an incomplete, mixed or invalid history selection
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> activeConversation(AMap<AString, ACell> frame) {
		if (frame == null) return null;
		if (!frame.containsKey(K_HISTORY)) {
			if (frame.containsKey(K_CONTEXT_START)) {
				throw new InvalidInputException(CONTEXT_START_WITHOUT_HISTORY);
			}
			if (frame.containsKey(K_HISTORY_VERSION)) throw new InvalidInputException(INVALID_HISTORY_VERSION);
			ACell legacy = frame.get(K_CONVERSATION);
			if (legacy != null && !(legacy instanceof AVector<?>)) throw new InvalidInputException(INVALID_CONVERSATION);
			return (AVector<ACell>) legacy;
		}
		ACell version = frame.get(K_HISTORY_VERSION);
		if (frame.containsKey(K_HISTORY_VERSION) && !HISTORY_VERSION.equals(version)) throw new InvalidInputException(INVALID_HISTORY_VERSION);
		if (!(frame.get(K_HISTORY) instanceof AVector<?> history)
				|| frame.containsKey(K_CONVERSATION)) {
			throw new InvalidInputException(INVALID_HISTORY);
		}
		if (!(frame.get(K_CONTEXT_START) instanceof CVMLong start)
				|| start.longValue() < 0 || start.longValue() > history.count()) {
			throw new InvalidInputException(INVALID_CONTEXT_START);
		}
		return (AVector<ACell>) history.slice(start.longValue(), history.count());
	}

	/** The retained sequence, distinct from the active model-context selection. */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> history(AMap<AString, ACell> frame) {
		AVector<ACell> active = activeConversation(frame); // validate format and selection
		return frame != null && frame.containsKey(K_HISTORY)
			? (AVector<ACell>) frame.get(K_HISTORY) : active;
	}

	/** Exact legacy-shaped view for archive readers and ancestor rendering.
	 * Drop-in replacement for a direct {@code frame.conversation} read by an
	 * embedder that walks nested {@code items}: keeps original entry order,
	 * metadata, internal tool activity and unfinished turns. Returns null for an
	 * absent conversation, distinct from an existing empty vector. This is a raw
	 * accessor; the caller remains responsible for authorisation and projection.
	 * Range expansion uses immutable vector slices; it performs no IO and does
	 * not change stored entries, summaries, provenance or cached prompt inputs. */
	public static AVector<ACell> archivedConversation(AMap<AString, ACell> frame) {
		AVector<ACell> active = activeConversation(frame);
		if (frame == null || !frame.containsKey(K_HISTORY)) return active;
		AVector<ACell> entries = history(frame), expanded = Vectors.empty();
		for (long i = 0; i < entries.count(); i++) {
			ACell entry = entries.get(i);
			if (entry instanceof AMap<?, ?> raw && raw.containsKey(K_HISTORY_RANGE)) {
				@SuppressWarnings("unchecked") AMap<AString, ACell> summary = (AMap<AString, ACell>) raw;
				AVector<ACell> range = summaryRange(summary, i);
				entry = summary.dissoc(K_HISTORY_RANGE).assoc(K_ITEMS,
					expanded.slice(((CVMLong) range.get(0)).longValue(), ((CVMLong) range.get(1)).longValue()));
			}
			expanded = expanded.conj(entry);
		}
		return expanded.slice(((CVMLong) frame.get(K_CONTEXT_START)).longValue(), expanded.count());
	}

	private static AVector<ACell> summaryRange(AMap<AString, ACell> entry, long position) {
		AVector<ACell> range = RT.ensureVector(entry.get(K_HISTORY_RANGE));
		if (range == null || range.count() != 2 || entry.containsKey(K_ITEMS)
				|| !(entry.get(K_SUMMARY) instanceof AString) || !(entry.get(K_TURNS) instanceof CVMLong turns)
				|| turns.longValue() < 0 || !(range.get(0) instanceof CVMLong start)
				|| !(range.get(1) instanceof CVMLong end) || start.longValue() < 0
				|| end.longValue() < start.longValue() || end.longValue() > position) {
			throw new InvalidInputException(INVALID_HISTORY_RANGE);
		}
		return range;
	}

	/** Atomic/idempotent storage-only conversion. The caller publishes this pure
	 * transform under its existing session CAS/epoch fence. Absent legacy
	 * conversations remain absent because ancestor rendering distinguishes them. */
	public static AMap<AString, ACell> migrateFrame(AMap<AString, ACell> frame) {
		AVector<ACell> active = activeConversation(frame);
		if (active == null) return frame;
		if (frame.containsKey(K_HISTORY)) {
			validateFrameUpdate(null, frame); // validate references without expanding archives
			return HISTORY_VERSION.equals(frame.get(K_HISTORY_VERSION)) ? frame : frame.assoc(K_HISTORY_VERSION, HISTORY_VERSION);
		}
		HistoryBuilder builder = new HistoryBuilder();
		long start = builder.append(active);
		AMap<AString, ACell> migrated = frame.dissoc(K_CONVERSATION)
			.assoc(K_HISTORY_VERSION, HISTORY_VERSION).assoc(K_HISTORY, builder.entries)
			.assoc(K_CONTEXT_START, CVMLong.create(start));
		if (!active.equals(archivedConversation(migrated))) throw new InvalidInputException(INVALID_HISTORY_RANGE);
		return migrated;
	}

	/** Archives are emitted first, then their referencing entries as one contiguous
	 * range. Even multiple legacy segments retain exactly the same active selection. */
	private static final class HistoryBuilder {
		AVector<ACell> entries = Vectors.empty();
		long append(AVector<ACell> original) {
			AVector<ACell> selected = Vectors.empty();
			for (ACell entry : original) {
				if (entry instanceof AMap<?, ?> raw && raw.containsKey(K_HISTORY_RANGE)) {
					throw new InvalidInputException(INVALID_HISTORY_RANGE); // never reinterpret legacy metadata
				}
				if (isSegment(entry)) {
					@SuppressWarnings("unchecked") AMap<AString, ACell> segment = (AMap<AString, ACell>) entry;
					AVector<ACell> items = RT.ensureVector(segment.get(K_ITEMS));
					if (items == null) throw new InvalidInputException(INVALID_HISTORY_RANGE);
					long start = append(items);
					entry = segment.dissoc(K_ITEMS).assoc(K_HISTORY_RANGE, Vectors.of(start, entries.count()));
				}
				selected = selected.conj(entry);
			}
			long start = entries.count();
			entries = entries.concat(selected);
			return start;
		}
	}

	public static AVector<ACell> migrateFrames(AVector<ACell> frames) {
		AVector<ACell> result = frames;
		for (long i = 0; i < frames.count(); i++) {
			AMap<AString, ACell> frame = RT.ensureMap(frames.get(i));
			if (frame == null) throw new InvalidInputException(INVALID_FRAME);
			AMap<AString, ACell> migrated = migrateFrame(frame);
			if (migrated != frame) result = result.assoc(i, migrated);
		}
		return result;
	}

	/** Validate a publication against the current retained prefix, not the
	 * caller's earlier snapshot. A stale writer must never discard later appends. */
	public static void validateFramesUpdate(AVector<ACell> before, AVector<ACell> after) {
		if (after.isEmpty() && before != null && !before.isEmpty()) {
			AMap<AString, ACell> root = RT.ensureMap(before.get(0));
			if (root != null && root.containsKey(K_HISTORY)) throw new ConflictException(HISTORY_REWRITE);
		}
		for (long i = 0; i < after.count(); i++) {
			validateFrameUpdate(before != null && i < before.count() ? RT.ensureMap(before.get(i)) : null,
				RT.ensureMap(after.get(i)));
		}
	}

	/** Validates one retained frame; child-frame retirement is owned by the runtime. */
	public static void validateFrameUpdate(AMap<AString, ACell> before, AMap<AString, ACell> after) {
		if (after == null) throw new InvalidInputException(INVALID_FRAME);
		if (before == after) return;
		AVector<ACell> next = history(after);
		long retained = 0;
		if (before != null && before.containsKey(K_HISTORY)) {
			AVector<ACell> previous = history(before);
			if (!after.containsKey(K_HISTORY) || next.count() < previous.count()
					|| !previous.equals(next.slice(0, previous.count()))) {
				throw new ConflictException(HISTORY_REWRITE);
			}
			retained = previous.count();
		}
		if (after.containsKey(K_HISTORY)) {
			for (long i = retained; i < next.count(); i++) {
				AMap<AString, ACell> entry = RT.ensureMap(next.get(i));
				if (entry != null && entry.containsKey(K_HISTORY_RANGE)) summaryRange(entry, i);
			}
		}
	}

	/** Append only; no general setter can accidentally replace retained history. */
	public static AMap<AString, ACell> appendTurns(AMap<AString, ACell> frame, AVector<ACell> turns) {
		AVector<ACell> retained = history(frame);
		if (turns.isEmpty()) return frame;
		if (retained == null) retained = Vectors.empty();
		return frame.assoc(frame.containsKey(K_HISTORY) ? K_HISTORY : K_CONVERSATION, retained.concat(turns));
	}

	/** Keep observation metadata on an inspection-only copy without publishing
	 * its appended messages. The source frame supplies its complete storage shape. */
	static AMap<AString, ACell> observationState(AMap<AString, ACell> source, AMap<AString, ACell> observed) {
		ACell observations = observed.get(K_OBSERVATIONS);
		return observations == null ? source.dissoc(K_OBSERVATIONS) : source.assoc(K_OBSERVATIONS, observations);
	}

	/**
	 * Renders ancestor frames as a single system message. Each ancestor's
	 * conversation is rendered by CellExplorer at a decreasing byte budget
	 * (parent ~300B, grandparent ~150B, great-grandparent ~80B, floor at
	 * {@link #MIN_ANCESTOR_BUDGET}).
	 *
	 * <p><b>This is the core of the goal-tree value proposition.</b> Without
	 * progressive ancestor compaction, every level of decomposition would
	 * push the conversation transcript verbatim into descendants — a 50-turn
	 * child of a 50-turn parent of a 50-turn grandparent would inherit ~150
	 * turns of context, defeating the purpose of decomposition. With it, the
	 * cost of being deep in the stack is bounded regardless of ancestor
	 * conversation length.</p>
	 *
	 * <p><b>Don't be tempted to drop this</b> as a "redundant" pass — the
	 * subgoal description is an explicit handoff but does <i>not</i> capture
	 * the parent's tool calls, intermediate findings, or reasoning. The
	 * ancestor summary surfaces the live state of the parent's work to the
	 * child, lossily but bounded. See class-level javadoc and
	 * {@code venue/docs/GOAL_TREE.md} §"Context Assembly" (lines 147–187).</p>
	 *
	 * @param frames the full frame stack (last element is active frame)
	 * @return system message with rendered ancestor context, or null if root frame
	 */
	public static AMap<AString, ACell> renderAncestors(AVector<ACell> frames) {
		return renderAncestors(frames, Labels.BRACKET);
	}

	public static AMap<AString, ACell> renderAncestors(AVector<ACell> frames, AString dialect) {
		if (frames == null || frames.count() <= 1) return null;

		StringBuilder sb = new StringBuilder();
		long activeIndex = frames.count() - 1;

		// Render from outermost to innermost (excluding active frame)
		for (long i = 0; i < activeIndex; i++) {
			AMap<AString, ACell> frame = ensureMap(frames.get(i));
			if (frame == null) continue;

			int budget = budgetForDepth(activeIndex - 1 - i);
			AString desc = RT.ensureString(frame.get(K_DESCRIPTION));
			AVector<ACell> conversation = archivedConversation(Declined.withNotices(frame, dialect));

			sb.append("\n");
			if (desc != null) sb.append("Goal: ").append(desc).append("\n");

			if (conversation != null) {
				String rendered = new CellExplorer(budget).explore(conversation).toString();
				sb.append(rendered).append("\n");
			}
		}

		return Labels.message(ROLE_SYSTEM, dialect, Labels.Kind.ANCESTORS, sb.toString());
	}

	/**
	 * Renders the active frame's goal description as a user message.
	 *
	 * @param frame the active frame
	 * @return user message with the goal, or null if no description
	 */
	public static AMap<AString, ACell> renderGoal(AMap<AString, ACell> frame) {
		AString desc = RT.ensureString(frame.get(K_DESCRIPTION));
		if (desc == null) return null;
		return Maps.of(K_ROLE, ROLE_USER, K_CONTENT,
			Strings.create(desc));
	}

	// ========== Compaction ==========

	/** Exchanges a compaction keeps after its summary when the agent's config
	 *  sets no {@code compactKeep}. */
	public static final int DEFAULT_COMPACT_KEEP = 5;

	/** On an entry a compaction repeats after its summary: the history position
	 *  of the original. */
	public static final AString K_REPEAT_OF = Strings.intern("repeatOf");

	/**
	 * What a compaction did.
	 *
	 * @param frame the frame after it, the same frame when nothing was replaced
	 * @param replaced live entries the summary replaced; 0 when nothing was
	 * @param kept exchanges kept after the summary
	 * @param dropped keys of the loads dropped with what was replaced, in load order
	 */
	public record Compaction(AMap<AString, ACell> frame, long replaced, long kept, AVector<ACell> dropped) {
		public boolean applied() { return replaced > 0; }
	}

	/**
	 * Compacts the frame's whole visible conversation into one new segment,
	 * keeping no exchange.
	 *
	 * @param frame the frame to compact
	 * @param summary LLM-provided summary of the compacted turns
	 * @return new frame with compacted conversation
	 */
	public static AMap<AString, ACell> compactFrame(AMap<AString, ACell> frame, String summary) {
		return compact(frame, summary, null, 0).frame();
	}

	/**
	 * Replaces the frame's visible conversation, all but its last {@code keep}
	 * exchanges ({@link #compactionCut}), with one summary segment. A
	 * conversation of {@code keep} exchanges or fewer is left as it is, so
	 * compacting again straight after a compaction changes nothing.
	 *
	 * <p>History frames append a summary referencing the replaced range, then
	 * repeat the kept exchanges' messages and answers ({@link #K_REPEAT_OF}),
	 * and start the context at the summary; the kept originals, tool activity
	 * included, stay in history before it. Legacy frames, which the runtime
	 * migrates before compacting, nest the replaced vector under items followed
	 * by the kept entries as they are. Both retain every original cell.</p>
	 *
	 * @param provenance optional non-rendered fields for the summary
	 */
	public static Compaction compact(AMap<AString, ACell> frame, String summary,
			AMap<AString, ACell> provenance, int keep) {
		return compact(frame, summary, provenance, keep, null);
	}

	/**
	 * {@link #compact(AMap, String, AMap, int)}, which also drops every
	 * agent-managed load whose key is not in {@code keepLoads}. Pinned loads
	 * stay, and a compaction that replaces nothing drops nothing.
	 *
	 * @param keepLoads keys of the loads to keep, or null to keep them all
	 */
	@SuppressWarnings("unchecked")
	public static Compaction compact(AMap<AString, ACell> frame, String summary,
			AMap<AString, ACell> provenance, int keep, java.util.Set<AString> keepLoads) {
		Compaction none = new Compaction(frame, 0, 0, Vectors.empty());
		AVector<ACell> conversation = activeConversation(frame);
		AVector<ACell> replaced = compactedPart(conversation, keep);
		if (replaced.isEmpty()) return none;
		long cut = replaced.count();
		long live = 0;
		for (ACell entry : replaced) if (!isSegment(entry)) live++;

		// The replaced vector itself is the archive. Convex cells are immutable,
		// so this retains exact history through structural sharing, not copy.
		AMap<AString, ACell> segment = createSegment(summary, replaced);
		if (provenance != null) {
			for (var entry : provenance.entrySet()) {
				if (segment.get(entry.getKey()) == null) {
					segment = segment.assoc(entry.getKey(), entry.getValue());
				}
			}
		}
		// Compaction starts a fresh provider-visible context around the summary.
		// Keep the active load declarations the caller did not drop, but invalidate their materialised
		// bodies, contributions and tool schemas; watched values likewise get a
		// fresh baseline. The next inference resolves all of that outside the
		// atomic state update and installs the replacement prefix in one shot.
		AMap<AString, ACell> compacted;
		if (frame.containsKey(K_HISTORY)) {
			AVector<ACell> retained = history(frame);
			long start = ((CVMLong) frame.get(K_CONTEXT_START)).longValue();
			segment = segment.dissoc(K_ITEMS).assoc(K_HISTORY_RANGE,
				Vectors.of(CVMLong.create(start), CVMLong.create(start + cut)));
			compacted = frame.assoc(K_HISTORY, retained.conj(segment)
					.concat(repeats(frame, conversation, cut, start)))
				.assoc(K_CONTEXT_START, CVMLong.create(retained.count()));
		} else {
			compacted = frame.assoc(K_CONVERSATION, Vectors.of((ACell) segment)
				.concat(conversation.slice(cut, conversation.count())));
		}
		compacted = compacted.dissoc(K_RENDERED_CONTEXT)
			.dissoc(K_OBSERVATIONS);
		AMap<AString, ACell> loads = getLoads(compacted);
		AVector<ACell> dropped = Loads.agentManagedExcept(loads, keepLoads);
		AMap<AString, ACell> reloads = loads;
		for (ACell key : dropped) reloads = reloads.dissoc((AString) key);
		reloads = Loads.invalidateAgentMaterialisation(reloads);
		if (reloads != loads) compacted = withLoads(compacted, reloads);
		return new Compaction(compacted, live, keep, dropped);
	}

	/**
	 * What a compaction keeping the last {@code keep} exchanges would replace in
	 * a conversation: the entries before those exchanges, which its summary
	 * should cover. Empty when the conversation holds {@code keep} exchanges or
	 * fewer, or nothing but summaries before them; compaction then changes
	 * nothing. Exchanges are counted as {@link #compactionCut} does. The
	 * conversation may be a frame's {@link #activeConversation} or its
	 * {@link #archivedConversation}: they line up entry for entry, and summaries
	 * count as no exchange in either form.
	 *
	 * @param keep exchanges to keep, as {@code agent:compactSession}'s {@code keep}
	 * @return the replaced entries, never null
	 */
	public static AVector<ACell> compactedPart(AVector<ACell> conversation, int keep) {
		if (conversation == null || conversation.isEmpty()) return Vectors.empty();
		long cut = compactionCut(conversation, keep);
		if (cut <= 0) return Vectors.empty();
		AVector<ACell> replaced = conversation.slice(0, cut);
		for (ACell entry : replaced) if (!isSegment(entry)) return replaced;
		return Vectors.empty();
	}

	/**
	 * Where a compaction keeping the last {@code keep} exchanges cuts a
	 * conversation. An exchange is an incoming message with everything done in
	 * reply, up to an answer: an assistant message with visible text and no
	 * tool calls. Several messages before one answer, or several answers after
	 * one message, are one exchange, and a message arriving while tool calls
	 * await their results joins the exchange in progress. An unfinished last
	 * exchange counts, so the cut never parts a tool call from its result.
	 *
	 * @return index of the first kept entry, the conversation's length when
	 *         {@code keep} is 0, or -1 when the conversation holds {@code keep}
	 *         exchanges or fewer
	 */
	static long compactionCut(AVector<ACell> conversation, int keep) {
		if (keep < 0) throw new IllegalArgumentException("Compaction keeps a non-negative number of exchanges");
		if (keep == 0) return conversation.count();
		java.util.List<Long> starts = new java.util.ArrayList<>();
		boolean open = false;
		long awaiting = 0;
		for (long i = 0; i < conversation.count(); i++) {
			if (!(conversation.get(i) instanceof AMap<?, ?> raw) || isSegment(raw)) continue;
			@SuppressWarnings("unchecked") AMap<AString, ACell> turn = (AMap<AString, ACell>) raw;
			AString role = RT.ensureString(turn.get(K_ROLE));
			if (ROLE_USER.equals(role)) {
				if (!open && awaiting == 0) starts.add(i);
				open = true;
			} else if (ROLE_ASSISTANT.equals(role)) {
				AVector<ACell> calls = RT.ensureVector(turn.get(K_TOOL_CALLS));
				if (calls != null && !calls.isEmpty()) {
					awaiting = calls.count();
				} else if (visibleText(turn.get(K_CONTENT))) {
					awaiting = 0;
					open = false;
				}
			} else if (ROLE_TOOL.equals(role) && awaiting > 0) {
				awaiting--;
			}
		}
		return (starts.size() <= keep) ? -1 : starts.get(starts.size() - keep);
	}

	private static boolean visibleText(ACell content) {
		if (content instanceof AString text) return !text.toString().isBlank();
		return content instanceof AVector<?> blocks && !blocks.isEmpty();
	}

	/**
	 * The kept exchanges as a compaction repeats them after its summary: their
	 * incoming messages and their answers, each marked with the history position
	 * of its original. Their tool calls and results, late tool outcomes,
	 * diagnostics, loaded context and watched values stay only in history; the
	 * next context renders loads and watched values afresh. An answer is
	 * repeated without its provider continuation data, which belongs to the
	 * tool exchange left out.
	 */
	@SuppressWarnings("unchecked")
	private static AVector<ACell> repeats(AMap<AString, ACell> frame,
			AVector<ACell> conversation, long cut, long start) {
		java.util.Set<ACell> observed = new java.util.HashSet<>();
		if (frame.get(K_OBSERVATIONS) instanceof AMap<?, ?> observations) {
			for (var entry : ((AMap<AString, ACell>) observations).entrySet()) {
				AVector<ACell> messages = RT.ensureVector(
					RT.getIn(entry.getValue(), ContextAssembler.K_OBSERVATION_MESSAGES));
				if (messages != null) for (ACell message : messages) observed.add(message);
			}
		}
		AVector<ACell> out = Vectors.empty();
		for (long i = cut; i < conversation.count(); i++) {
			ACell entry = conversation.get(i);
			if (observed.contains(entry) || !(entry instanceof AMap<?, ?> raw) || isSegment(raw)) continue;
			AMap<AString, ACell> turn = (AMap<AString, ACell>) raw;
			AString role = RT.ensureString(turn.get(K_ROLE));
			boolean message = ROLE_USER.equals(role)
				&& !Agent.SOURCE_TOOL_OUTCOME.equals(turn.get(Agent.K_SOURCE));
			AVector<ACell> calls = RT.ensureVector(turn.get(K_TOOL_CALLS));
			boolean answer = ROLE_ASSISTANT.equals(role) && (calls == null || calls.isEmpty())
				&& visibleText(turn.get(K_CONTENT));
			if (answer) turn = turn.dissoc(covia.api.Fields.PROVIDER_STATE);
			if (message || answer) out = out.conj(turn.assoc(K_REPEAT_OF, CVMLong.create(start + i)));
		}
		return out;
	}

	/** Persists the exact initial vectors on a frame. */
	static AMap<AString, ACell> withRenderedContext(AMap<AString, ACell> frame,
			ContextAssembler.Rendered rendered) {
		return frame.assoc(K_RENDERED_CONTEXT, rendered.toCell());
	}

	/** Clears only the materialised provider prefix. Conversation, loads and
	 * frame state remain byte-identical; the next inference rebuilds the prefix
	 * from current agent configuration. */
	public static AMap<AString, ACell> reloadContext(AMap<AString, ACell> frame) {
		return frame.dissoc(K_RENDERED_CONTEXT);
	}

	/** What had arrived of a reply that broke off, as the conversation keeps it (AGENT_CONTEXT.md §1.5). */
	public static AMap<AString, ACell> interruptedTurn(AString content, CVMLong ts) {
		return Maps.of(
			K_ROLE, ROLE_ASSISTANT,
			K_CONTENT, content,
			Fields.INTERRUPTED, CVMBool.TRUE,
			Agent.K_SOURCE, Agent.SOURCE_TRANSITION,
			Fields.TS, ts);
	}

	/**
	 * Appends a turn to the active frame's conversation.
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> appendTurn(AMap<AString, ACell> frame, ACell turn) {
		return appendTurns(frame, Vectors.of(turn));
	}

	// ========== Watched context observations ==========

	/**
	 * Atomically-applicable pure frame transform for watched context. Candidate
	 * values were materialised before this call. Equal canonical values retain
	 * the exact prior messages and append nothing; changes append the new
	 * provider messages and removals append one venue-authored state event.
	 */
	@SuppressWarnings("unchecked")
	static AMap<AString, ACell> applyObservations(AMap<AString, ACell> frame,
			AVector<ACell> candidates, long timestamp) {
		if (frame == null) return null;
		AMap<AString, ACell> previous = (frame.get(K_OBSERVATIONS) instanceof AMap<?, ?> raw)
			? (AMap<AString, ACell>) raw : Maps.empty();
		AMap<AString, ACell> next = previous;
		AVector<ACell> conversation = activeConversation(frame);
		if (conversation == null) conversation = Vectors.empty();
		long originalCount = conversation.count();
		java.util.Set<AString> active = new java.util.HashSet<>();

		for (long i = 0; candidates != null && i < candidates.count(); i++) {
			AMap<AString, ACell> candidate = RT.ensureMap(candidates.get(i));
			if (candidate == null) continue;
			AString id = RT.ensureString(candidate.get(ContextAssembler.K_OBSERVATION_ID));
			AVector<ACell> value = RT.ensureVector(
				candidate.get(ContextAssembler.K_OBSERVATION_VALUE));
			if (id == null || value == null || !active.add(id)) continue;
			ACell order = candidate.get(ContextAssembler.K_OBSERVATION_ORDER);
			AMap<AString, ACell> old = RT.ensureMap(previous.get(id));
			if (old != null && value.equals(old.get(ContextAssembler.K_OBSERVATION_VALUE))) {
				AMap<AString, ACell> retained = old;
				if (order != null && !order.equals(old.get(ContextAssembler.K_OBSERVATION_ORDER))) {
					retained = retained.assoc(ContextAssembler.K_OBSERVATION_ORDER, order);
				}
				if (retained != old) next = next.assoc(id, retained);
				continue;
			}

			AVector<ACell> messages = stampObservationMessages(value, timestamp);
			conversation = (AVector<ACell>) conversation.concat(messages);
			AMap<AString, ACell> observation = Maps.of(
				ContextAssembler.K_OBSERVATION_VALUE, value,
				ContextAssembler.K_OBSERVATION_MESSAGES, messages,
				ContextAssembler.K_OBSERVATION_ORDER,
				(order != null) ? order : CVMLong.create(i));
			next = next.assoc(id, observation);
		}

		java.util.List<java.util.Map.Entry<AString, ACell>> removed = new java.util.ArrayList<>();
		for (var entry : previous.entrySet()) {
			if (!active.contains(entry.getKey())) removed.add(entry);
		}
		removed.sort(java.util.Comparator
			.comparingLong((java.util.Map.Entry<AString, ACell> e) -> observationOrder(e.getValue()))
			.thenComparing(e -> e.getKey().toString()));
		for (var entry : removed) {
			AVector<ACell> event = stampObservationMessages(Vectors.of(
				ContextAssembler.observationRemoved(entry.getKey())), timestamp);
			conversation = (AVector<ACell>) conversation.concat(event);
			next = next.dissoc(entry.getKey());
		}

		AMap<AString, ACell> updated = frame;
		if (conversation.count() > originalCount) {
			updated = appendTurns(frame, conversation.slice(originalCount, conversation.count()));
		}
		if (next.isEmpty()) {
			if (updated.get(K_OBSERVATIONS) != null) updated = updated.dissoc(K_OBSERVATIONS);
		} else if (!next.equals(previous)) {
			updated = updated.assoc(K_OBSERVATIONS, next);
		}
		return updated;
	}

	/**
	 * Forgets the observations whose messages are among {@code declined}, so the
	 * next call observes their values afresh: all but the job results and the
	 * values the agent loaded itself, which stay as they were last shown.
	 */
	static AMap<AString, ACell> forgetObservations(AMap<AString, ACell> frame, java.util.Set<ACell> declined) {
		AMap<AString, ACell> observations = RT.ensureMap(frame.get(K_OBSERVATIONS));
		if (observations == null) return frame;
		AMap<AString, ACell> own = getLoads(frame);
		AMap<AString, ACell> kept = observations;
		for (var entry : observations.entrySet()) {
			AString id = entry.getKey();
			if (ContextAssembler.PENDING_OBSERVATION.equals(id) || Loads.agentObserves(own, id)) continue;
			AVector<ACell> messages = RT.ensureVector(RT.getIn(entry.getValue(), ContextAssembler.K_OBSERVATION_MESSAGES));
			if (messages == null) continue;
			for (ACell message : messages) {
				if (!declined.contains(message)) continue;
				kept = kept.dissoc(id);
				break;
			}
		}
		if (kept == observations) return frame;
		return kept.isEmpty() ? frame.dissoc(K_OBSERVATIONS) : frame.assoc(K_OBSERVATIONS, kept);
	}

	private static long observationOrder(ACell value) {
		ACell order = RT.getIn(value, ContextAssembler.K_OBSERVATION_ORDER);
		return (order instanceof CVMLong n) ? n.longValue() : Long.MAX_VALUE;
	}

	/** Adds audit metadata after canonical comparison; it never participates in
	 * change detection and therefore cannot create clock-driven observations. */
	@SuppressWarnings("unchecked")
	private static AVector<ACell> stampObservationMessages(
			AVector<ACell> messages, long timestamp) {
		AVector<ACell> stamped = Vectors.empty();
		for (long i = 0; messages != null && i < messages.count(); i++) {
			ACell value = messages.get(i);
			if (!(value instanceof AMap<?, ?> raw)) {
				stamped = stamped.conj(value);
				continue;
			}
			AMap<AString, ACell> message = (AMap<AString, ACell>) raw;
			AString role = RT.ensureString(message.get(K_ROLE));
			AString source = ROLE_TOOL.equals(role)
				? Agent.SOURCE_TOOL
				: Agent.SOURCE_TRANSITION;
			stamped = stamped.conj(message
				.assoc(Agent.K_TURN_TS, CVMLong.create(timestamp))
				.assoc(Agent.K_SOURCE, source));
		}
		return stamped;
	}

	/**
	 * Counts live (non-segment) turns in a frame's conversation.
	 */
	public static long countLiveTurns(AMap<AString, ACell> frame) {
		@SuppressWarnings("unchecked")
		AVector<ACell> conversation = activeConversation(frame);
		if (conversation == null) return 0;
		long count = 0;
		for (long i = 0; i < conversation.count(); i++) {
			if (!isSegment(conversation.get(i))) count++;
		}
		return count;
	}

	// ========== Scoped loads ==========

	/**
	 * Returns the loads map for a frame, or empty if none.
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> getLoads(AMap<AString, ACell> frame) {
		ACell loads = frame.get(K_LOADS);
		return (loads instanceof AMap) ? (AMap<AString, ACell>) loads : Maps.empty();
	}

	/** Returns the root frame's loads, or empty for an absent/malformed root. */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> rootLoads(AVector<ACell> frames) {
		if (frames == null || frames.isEmpty() || !(frames.get(0) instanceof AMap root)) {
			return Maps.empty();
		}
		return getLoads((AMap<AString, ACell>) root);
	}

	/** Replaces the root frame's loads, preserving every other frame field. */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> withRootLoads(AVector<ACell> frames,
			AMap<AString, ACell> loads) {
		if (frames == null || frames.isEmpty() || !(frames.get(0) instanceof AMap root)) {
			return frames;
		}
		return frames.assoc(0, withLoads((AMap<AString, ACell>) root, loads));
	}

	/** Replaces a frame's loads, omitting the optional field when empty. */
	public static AMap<AString, ACell> withLoads(AMap<AString, ACell> frame,
			AMap<AString, ACell> loads) {
		return (loads == null || loads.isEmpty())
			? frame.dissoc(K_LOADS) : frame.assoc(K_LOADS, loads);
	}

	/**
	 * Adds or replaces a load entry in a frame's loads map.
	 *
	 * @param frame the frame to modify
	 * @param path the lattice path being loaded
	 * @param meta load metadata (budget, ts, label)
	 * @return updated frame
	 */
	public static AMap<AString, ACell> addLoad(AMap<AString, ACell> frame,
			AString path, AMap<AString, ACell> meta) {
		AMap<AString, ACell> loads = getLoads(frame);
		return withLoads(frame, loads.assoc(path, meta));
	}

	/**
	 * Removes a load entry from a frame's loads map.
	 *
	 * @param frame the frame to modify
	 * @param path the lattice path to unload
	 * @return updated frame
	 */
	public static AMap<AString, ACell> removeLoad(AMap<AString, ACell> frame, AString path) {
		AMap<AString, ACell> loads = getLoads(frame);
		AMap<AString, ACell> updated = loads.dissoc(path);
		return withLoads(frame, updated);
	}

	// ========== Internal helpers ==========

	/**
	 * Computes the CellExplorer budget for an ancestor at a given depth
	 * (0 = immediate parent, 1 = grandparent, etc.).
	 */
	static int budgetForDepth(long depth) {
		int budget = (int) (PARENT_BUDGET * Math.pow(ANCESTOR_DECAY, depth));
		return Math.max(MIN_ANCESTOR_BUDGET, budget);
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> ensureMap(ACell cell) {
		return (cell instanceof AMap) ? (AMap<AString, ACell>) cell : null;
	}
}
