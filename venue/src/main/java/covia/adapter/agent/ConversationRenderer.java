package covia.adapter.agent;

import java.util.ArrayDeque;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.InvalidInputException;

/**
 * Provider-neutral rendering policy for persisted agent conversations.
 *
 * <p>Both flat LLM agents and goal-tree agents persist the active conversation
 * in the same frame shape. This class owns the shared provider-facing view:
 * compacted segments become assistant memory messages and live tool exchanges
 * remain intact. The separate retrospective projection filters tool exchanges
 * and unfinished cycles. The durable frame is never mutated.</p>
 */
public final class ConversationRenderer {

	private static final AString K_TRUNCATED = Strings.intern("truncated");
	private static final AString K_COMPACTED = Strings.intern("compacted");
	private static final AString K_FROM = Strings.intern("from");
	private static final AString K_TO = Strings.intern("to");

	/** The most of a failed tool result's text the model is shown; the history keeps it all. */
	public static final int MAX_TOOL_FAILURE_CHARS = 1024;
	/** Follows a failed tool result cut for the model: how many characters are not shown. */
	public static final String TOOL_FAILURE_CUT = "\n… (%d more characters not shown)";

	private ConversationRenderer() {}

	/**
	 * Safe, bounded projection of a stored conversation for retrospective use.
	 * Only completed conversational cycles are exposed: user turns followed by
	 * a final assistant text turn. Tool calls, tool results, diagnostics and an
	 * unanswered tail are omitted. Compacted segments are already summaries and
	 * remain visible as assistant messages; an agent-authored summary never gains
	 * system authority merely because the venue persisted it.
	 */
	public record HistoricalView(AVector<ACell> messages, AString firstUserContent,
			long updated, long turnCount, boolean truncated, boolean older) {
		public HistoricalView(AVector<ACell> messages, AString firstUserContent,
				long updated, long turnCount, boolean truncated) {
			this(messages, firstUserContent, updated, turnCount, truncated, false);
		}
	}

	/**
	 * Builds the historical projection while retaining at most {@code maxTurns}
	 * turns and {@code maxChars} content characters, always favouring the newest
	 * content. A zero turn limit is useful for metadata-only scans.
	 */
	@SuppressWarnings("unchecked")
	public static HistoricalView historical(AMap<AString, ACell> frame,
			int maxTurns, int maxChars) {
		return historical(frame, maxTurns, maxChars, 0);
	}

	/** Historical projection with bounded recursive expansion of compacted
	 * archives. Depth zero shows summaries; each higher level opens one nested
	 * {@code items} vector before applying the same safe turn projection. */
	public static HistoricalView historical(AMap<AString, ACell> frame,
			int maxTurns, int maxChars, int archiveDepth) {
		return historical(frame, maxTurns, maxChars, archiveDepth, 0);
	}

	/**
	 * As above, a page further back: the newest {@code skip} projected messages
	 * are passed over, and {@link HistoricalView#older} says whether messages
	 * older than the page remain, so a reader can page back to the start. A
	 * compacted summary in the projection is marked {@code compacted} with the
	 * {@code turns} it stands for, so it is never taken for something said.
	 */
	@SuppressWarnings("unchecked")
	public static HistoricalView historical(AMap<AString, ACell> frame,
			int maxTurns, int maxChars, int archiveDepth, int skip) {
		if (skip < 0) throw new IllegalArgumentException("Historical view skip must be non-negative");
		if (maxTurns < 0 || maxChars < 0) {
			throw new IllegalArgumentException("Historical view limits must be non-negative");
		}
		if (archiveDepth < 0) {
			throw new IllegalArgumentException("Archive depth must be non-negative");
		}
		AVector<ACell> conversation = GoalTreeContext.archivedConversation(frame);
		if (conversation == null || conversation.isEmpty()) {
			return new HistoricalView(Vectors.empty(), null, 0, 0, false);
		}

		conversation = expandArchives(conversation, archiveDepth);
		// The page plus everything newer than it; the newer part is dropped below.
		int keep = (maxTurns == 0) ? 0 : (int) Math.min((long) maxTurns + skip, Integer.MAX_VALUE);
		long kept = 0;
		ArrayDeque<AMap<AString, ACell>> tail = new ArrayDeque<>();
		ArrayDeque<AMap<AString, ACell>> pending = new ArrayDeque<>();
		long pendingCount = 0;
		long pendingUpdated = 0;
		AString pendingFirst = null;
		AString firstCompletedUser = null;
		long updated = 0;
		long turnCount = 0;

		for (long i = 0; i < conversation.count(); i++) {
			ACell entry = conversation.get(i);
			if (GoalTreeContext.isSegment(entry)) {
				ACell archivedTurns = RT.getIn(entry, GoalTreeContext.K_TURNS);
				turnCount += (archivedTurns instanceof CVMLong n) ? n.longValue() : 1;
				if (firstCompletedUser == null) firstCompletedUser = firstUser(entry);
				updated = Math.max(updated, latestTimestamp(entry));
				AMap<AString, ACell> marked = renderSegment(entry, Labels.BRACKET)
					.assoc(K_COMPACTED, CVMBool.TRUE)
					.assoc(GoalTreeContext.K_TURNS, (archivedTurns != null) ? archivedTurns : CVMLong.ONE);
				long[] covered = coveredTurns(entry);
				if (covered != null) {
					marked = marked.assoc(K_FROM, CVMLong.create(covered[0])).assoc(K_TO, CVMLong.create(covered[1]));
				}
				retain(tail, marked, keep);
				kept++;
				continue;
			}
			if (!GoalTreeContext.isLiveTurn(entry)) continue;
			AMap<AString, ACell> turn = (AMap<AString, ACell>) entry;
			AString role = RT.ensureString(turn.get(GoalTreeContext.K_ROLE));
			if (GoalTreeContext.ROLE_USER.equals(role)) {
				AMap<AString, ACell> message = toHistoricalMessage(turn);
				if (message == null) continue;
				if (pendingFirst == null) pendingFirst = firstWords(turn, message);
				pendingCount++;
				pendingUpdated = Math.max(pendingUpdated, timestamp(turn));
				retain(pending, message, keep);
				continue;
			}
			if (!GoalTreeContext.ROLE_ASSISTANT.equals(role) || hasToolCalls(turn)
					|| pendingCount == 0) continue;

			if (firstCompletedUser == null) firstCompletedUser = pendingFirst;
			turnCount += pendingCount + 1;
			for (AMap<AString, ACell> message : pending) {
				retain(tail, message, keep);
				kept++;
			}
			retain(tail, toHistoricalMessage(turn), keep);
			kept++;
			updated = Math.max(updated, Math.max(pendingUpdated, timestamp(turn)));
			pending.clear();
			pendingCount = 0;
			pendingUpdated = 0;
			pendingFirst = null;
		}

		boolean older = keep > 0 && kept > keep;
		for (int i = 0; i < skip && !tail.isEmpty(); i++) tail.removeLast();
		boolean truncated = older || (skip == 0 && turnCount > tail.size());
		ArrayDeque<AMap<AString, ACell>> bounded = new ArrayDeque<>();
		int remaining = maxChars;
		Object[] selected = tail.toArray();
		for (int i = selected.length - 1; i >= 0; i--) {
			AMap<AString, ACell> message = (AMap<AString, ACell>) selected[i];
			AString content = RT.ensureString(message.get(GoalTreeContext.K_CONTENT));
			String text = (content != null) ? content.toString() : "";
			if (text.length() <= remaining) {
				bounded.addFirst(message);
				remaining -= text.length();
				continue;
			}
			truncated = true;
			if (remaining > 0) {
				bounded.addFirst(message
					.assoc(GoalTreeContext.K_CONTENT,
						Strings.create(text.substring(text.length() - remaining)))
					.assoc(K_TRUNCATED, CVMBool.TRUE));
			}
			break;
		}
		if (bounded.size() < tail.size()) truncated = true;

		AVector<ACell> messages = Vectors.empty();
		for (AMap<AString, ACell> message : bounded) messages = messages.conj(message);
		return new HistoricalView(messages, firstCompletedUser, updated, turnCount, truncated, older);
	}

	/**
	 * The {@link #historical} projection of what a frame holds outside its
	 * current context: the turns its compaction summaries stand for, at their
	 * positions, earlier summaries among them. The entries in the context are
	 * left out, so a frame never compacted projects nothing.
	 */
	public static HistoricalView historicalBeforeContext(AMap<AString, ACell> frame,
			int maxTurns, int maxChars, int archiveDepth, int skip) {
		AVector<ACell> conversation = GoalTreeContext.archivedConversation(frame);
		AVector<ACell> outside = Vectors.empty();
		for (long i = 0; conversation != null && i < conversation.count(); i++) {
			ACell entry = conversation.get(i);
			if (!GoalTreeContext.isSegment(entry)) continue;
			AVector<ACell> items = RT.ensureVector(RT.getIn(entry, GoalTreeContext.K_ITEMS));
			if (items != null) outside = outside.concat(items);
		}
		return historical(Maps.of(GoalTreeContext.K_CONVERSATION, outside), maxTurns, maxChars, archiveDepth, skip);
	}

	/**
	 * The {@link #historical} projection of turns {@code from} to {@code to} of
	 * a frame's history, both included, numbered as a compaction summary names
	 * them; they must lie before the frame's current context. A summary among
	 * them names its own turns, to be read the same way.
	 */
	public static HistoricalView historicalTurns(AMap<AString, ACell> frame, long from, long to,
			int maxTurns, int maxChars, int skip) {
		ConversationHistory history = ConversationHistory.open(frame);
		if (from < 0 || to < from) throw new InvalidInputException("Turns run from a first to a last, from 0");
		if (to >= history.contextStart()) {
			throw new InvalidInputException("Turns from " + history.contextStart() + " on are in the current context");
		}
		AVector<ACell> entries = history.read(from, to + 1, Integer.MAX_VALUE).entries();
		return historical(Maps.of(GoalTreeContext.K_CONVERSATION, entries), maxTurns, maxChars, 0, skip);
	}

	@SuppressWarnings("unchecked")
	private static AVector<ACell> expandArchives(AVector<ACell> entries, int depth) {
		if (depth <= 0 || entries == null || entries.isEmpty()) return entries;
		AVector<ACell> expanded = Vectors.empty();
		for (long i = 0; i < entries.count(); i++) {
			ACell entry = entries.get(i);
			if (GoalTreeContext.isSegment(entry)) {
				AVector<ACell> items = RT.ensureVector(RT.getIn(entry, GoalTreeContext.K_ITEMS));
				if (items != null) {
					expanded = expanded.concat(expandArchives(items, depth - 1));
					continue;
				}
			}
			expanded = expanded.conj(entry);
		}
		return expanded;
	}

	private static AString firstUser(ACell entry) {
		if (GoalTreeContext.isSegment(entry)) {
			AVector<ACell> items = RT.ensureVector(RT.getIn(entry, GoalTreeContext.K_ITEMS));
			for (long i = 0; items != null && i < items.count(); i++) {
				AString found = firstUser(items.get(i));
				if (found != null) return found;
			}
			return null;
		}
		if (!GoalTreeContext.ROLE_USER.equals(RT.getIn(entry, GoalTreeContext.K_ROLE))) return null;
		return firstWords(entry, null);
	}

	/** A user turn's words where it has them, else its projected content. */
	private static AString firstWords(ACell turn, AMap<AString, ACell> projected) {
		AString words = GoalTreeContext.turnText(RT.getIn(turn, GoalTreeContext.K_CONTENT));
		if (words != null) return words;
		return (projected != null) ? RT.ensureString(projected.get(GoalTreeContext.K_CONTENT)) : null;
	}

	private static long latestTimestamp(ACell entry) {
		if (GoalTreeContext.isSegment(entry)) {
			long latest = 0;
			AVector<ACell> items = RT.ensureVector(RT.getIn(entry, GoalTreeContext.K_ITEMS));
			for (long i = 0; items != null && i < items.count(); i++) {
				latest = Math.max(latest, latestTimestamp(items.get(i)));
			}
			return latest;
		}
		return (entry instanceof AMap<?, ?> raw)
			? timestamp((AMap<AString, ACell>) raw) : 0;
	}

	private static void retain(ArrayDeque<AMap<AString, ACell>> values,
			AMap<AString, ACell> value, int limit) {
		if (value == null || limit == 0) return;
		values.addLast(value);
		while (values.size() > limit) values.removeFirst();
	}

	private static long timestamp(AMap<AString, ACell> turn) {
		ACell value = turn.get(Fields.TS);
		return (value instanceof CVMLong ts) ? ts.longValue() : 0;
	}

	/** What a model is told after a reply of its own that broke off. */
	public static final String INTERRUPTED_NOTICE =
		"The reply above broke off before it was finished. The user may have seen it as it stands.";

	/** Renders every live turn and compacted segment in a frame. */
	public static AVector<ACell> renderFull(AMap<AString, ACell> frame) {
		return renderFull(frame, Labels.BRACKET);
	}

	public static AVector<ACell> renderFull(AMap<AString, ACell> frame, AString dialect) {
		// A legacy frame renders as it will once migrated, so that migration never
		// changes what the model is given: summaries name their turns either way.
		if (frame != null && !frame.containsKey(GoalTreeContext.K_HISTORY)) frame = GoalTreeContext.migrateFrame(frame);
		AVector<ACell> conversation = GoalTreeContext.activeConversation(Declined.withNotices(frame, dialect));
		if (conversation == null || conversation.count() == 0) return Vectors.empty();

		AVector<ACell> messages = Vectors.empty();
		boolean noticed = false; // a run of declined entries has shown its notice as a user message
		for (long i = 0; i < conversation.count(); i++) {
			ACell entry = conversation.get(i);
			if (RT.getIn(entry, Fields.DECLINED) == null) noticed = false;
			else if (noticed && repeatsNotice(entry)) continue;
			else if (GoalTreeContext.ROLE_USER.equals(RT.getIn(entry, GoalTreeContext.K_ROLE))) noticed = true;
			if (GoalTreeContext.isSegment(entry)) {
				messages = messages.conj(renderSegment(entry, dialect));
			} else if (GoalTreeContext.isLiveTurn(entry)) {
				messages = messages.conj(withFailureCut(entry));
				if (RT.getIn(entry, Fields.INTERRUPTED) != null) {
					// A user message, not a system one: a provider may take those only
					// in certain places, and this one has to stay next to the reply
					messages = messages.conj(Labels.message(GoalTreeContext.ROLE_USER, dialect,
						Labels.Kind.INTERRUPTED, INTERRUPTED_NOTICE));
				}
			}
		}
		return messages;
	}

	/** Whether a declined entry adds nothing to the notice before it: venue text
	 *  with no sender to name, no call to answer and no tools to remove. */
	private static boolean repeatsNotice(ACell entry) {
		AMap<AString, ACell> turn = RT.ensureMap(entry);
		return GoalTreeContext.isLiveTurn(turn) && !GoalTreeContext.ROLE_TOOL.equals(turn.get(GoalTreeContext.K_ROLE))
			&& turn.get(Fields.CALLER) == null
			&& turn.get(HarnessTools.K_TOOL_REMOVAL) == null;
	}

	/**
	 * A stored turn as the model sees it: a failed tool result longer than
	 * {@link #MAX_TOOL_FAILURE_CHARS} is cut, saying how much is not shown.
	 * The cut depends only on the turn, so every request renders it alike.
	 */
	private static ACell withFailureCut(ACell turn) {
		if (!GoalTreeContext.ROLE_TOOL.equals(RT.getIn(turn, GoalTreeContext.K_ROLE))
				|| !CVMBool.TRUE.equals(RT.getIn(turn, AbstractLLMAdapter.K_IS_ERROR))) return turn;
		AString content = RT.ensureString(RT.getIn(turn, GoalTreeContext.K_CONTENT));
		if (content == null) return turn;
		String text = content.toString();
		if (text.length() <= MAX_TOOL_FAILURE_CHARS) return turn;
		int cut = MAX_TOOL_FAILURE_CHARS;
		if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
		return RT.ensureMap(turn).assoc(GoalTreeContext.K_CONTENT,
			Strings.create(text.substring(0, cut) + TOOL_FAILURE_CUT.formatted(text.length() - cut)));
	}

	/**
	 * Converts one stored turn or live inbox envelope into the provider-facing
	 * message shape {@code {role, content?, toolCalls?, id?, name?, structuredContent?, isError?, providerState?}}:
	 * content stringified (JSON, never EDN), framework metadata such as
	 * {@code ts}, {@code source} and {@code caller} dropped. A structured-only
	 * tool result keeps content absent so the provider edge can render the
	 * structured value rather than mistake an invented empty string for it.
	 *
	 * @param value stored turn, inbox envelope, or raw message string
	 * @param defaultRole role used when {@code value} has none; null requires one
	 * @return the message, or null when no role can be established
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> toMessage(ACell value, AString defaultRole) {
		AString role = defaultRole;
		ACell content = value;
		AMap<AString, ACell> source = null;
		if (value instanceof AMap<?, ?> raw) {
			source = (AMap<AString, ACell>) raw;
			AString sourceRole = RT.ensureString(source.get(GoalTreeContext.K_ROLE));
			if (sourceRole != null) role = sourceRole;
			content = source.get(covia.api.Fields.MESSAGE);
			if (content == null) content = source.get(GoalTreeContext.K_CONTENT);
			// A malformed envelope with a default role still renders, as itself.
			if (content == null && defaultRole != null) content = source;
		}
		if (role == null) return null;
		boolean structuredOnlyTool = content == null
			&& GoalTreeContext.ROLE_TOOL.equals(role)
			&& source != null
			&& source.get(covia.api.Fields.STRUCTURED_CONTENT) != null;
		AMap<AString, ACell> message = Maps.of(GoalTreeContext.K_ROLE, role);
		if (!structuredOnlyTool) {
			AString text = (content instanceof AString s) ? s
				: (content == null) ? Strings.EMPTY : convex.core.util.JSON.print(content);
			message = message.assoc(GoalTreeContext.K_CONTENT, text);
			// A user message may carry standard text/image blocks alongside its
			// structured provenance and attachment references. Retain that metadata
			// as user text; never promote it to provider/system authority.
			if (GoalTreeContext.ROLE_USER.equals(role) && content instanceof AMap<?, ?> rawContent) {
				AMap<AString, ACell> object = (AMap<AString, ACell>) rawContent;
				AVector<ACell> blocks = RT.ensureVector(object.get(Fields.CONTENT));
				if (blocks != null && !blocks.isEmpty()) {
					AVector<ACell> rendered = Vectors.of(Maps.of("type", "text", "text",
						convex.core.util.JSON.print(object.dissoc(Fields.CONTENT))));
					for (ACell block : blocks) {
						ACell type = RT.getIn(block, "type");
						if (!Strings.create("text").equals(type) && !Strings.create("image").equals(type)) {
							throw new InvalidInputException("User content blocks must have type text or image");
						}
						rendered = rendered.conj(block);
					}
					message = message.assoc(Fields.CONTENT, rendered);
				}
			}
		}
		if (source == null) return message;
		for (AString key : java.util.List.of(
			GoalTreeContext.K_TOOL_CALLS, Strings.intern("id"), Strings.intern("name"),
				covia.api.Fields.STRUCTURED_CONTENT, Strings.intern("isError"),
				HarnessTools.K_TOOL_ADDITION, HarnessTools.K_TOOL_REMOVAL)) {
			ACell fieldValue = source.get(key);
			if (fieldValue != null) message = message.assoc(key, fieldValue);
		}
		// Only a persisted assistant turn may carry provider continuation data.
		// In particular, an inbox envelope rendered with a caller-supplied map
		// must not be able to manufacture a privileged provider message block.
		if (defaultRole == null && GoalTreeContext.ROLE_ASSISTANT.equals(role)) {
			ACell providerState = source.get(Fields.PROVIDER_STATE);
			if (providerState != null) message = message.assoc(Fields.PROVIDER_STATE, providerState);
		}
		return ToolCallIds.normaliseMessage(message);
	}

	/** Provider continuation data is needed by live inference, never by the
	 * bounded human/agent-safe retrospective projection. */
	private static AMap<AString, ACell> toHistoricalMessage(ACell value) {
		AMap<AString, ACell> message = toMessage(value, null);
		if (message != null && message.get(Fields.CONTENT) instanceof AVector<?>) {
			// Historical views are bounded text projections, not model requests.
			message = message.assoc(Fields.CONTENT, convex.core.util.JSON.print(message.get(Fields.CONTENT)));
		}
		if (message == null) return null;
		ACell declined = RT.getIn(value, Fields.DECLINED);
		if (declined != null) message = message.assoc(Fields.DECLINED, declined);
		ACell interrupted = RT.getIn(value, Fields.INTERRUPTED);
		if (interrupted != null) message = message.assoc(Fields.INTERRUPTED, interrupted);
		return message.dissoc(Fields.PROVIDER_STATE);
	}

	@SuppressWarnings("unchecked")
	private static boolean hasToolCalls(AMap<AString, ACell> turn) {
		ACell calls = turn.get(GoalTreeContext.K_TOOL_CALLS);
		return calls instanceof AVector && ((AVector<ACell>) calls).count() > 0;
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> renderSegment(ACell entry, AString dialect) {
		AMap<AString, ACell> segment = (AMap<AString, ACell>) entry;
		AString summary = RT.ensureString(segment.get(GoalTreeContext.K_SUMMARY));
		String body = (summary != null) ? summary.toString() : "";
		long[] turns = coveredTurns(segment);
		if (turns != null) {
			// The turns it stands for, by their numbers in the session's history,
			// so a reader can ask for exactly those turns back.
			return Labels.message(GoalTreeContext.ROLE_ASSISTANT, dialect, Labels.Kind.COMPACTED_TURNS, body,
				Long.toString(turns[0]), Long.toString(turns[1]));
		}
		ACell count = segment.get(GoalTreeContext.K_TURNS);
		return Labels.message(GoalTreeContext.ROLE_ASSISTANT, dialect, Labels.Kind.COMPACTED, body,
			(count != null) ? count.toString() : "?");
	}

	/**
	 * The first and last turn a summary stands for, numbered by position in
	 * its frame's history ({@code historyRange} is half-open), or null for a
	 * legacy segment, which keeps its turns nested instead.
	 */
	public static long[] coveredTurns(ACell entry) {
		AVector<ACell> range = RT.ensureVector(RT.getIn(entry, GoalTreeContext.K_HISTORY_RANGE));
		if (range == null || range.count() != 2 || !(range.get(0) instanceof CVMLong start)
				|| !(range.get(1) instanceof CVMLong end) || end.longValue() <= start.longValue()) return null;
		return new long[] {start.longValue(), end.longValue() - 1};
	}
}
