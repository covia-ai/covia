package covia.adapter.agent;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.JobFailedException;
import covia.venue.AgentEvents;
import covia.venue.Cancellation;

/**
 * The record of one cycle's exchange with the model — what the timeline
 * entry keeps (AGENT_LOOP.md §2.4, #392). Per frame: its standing context and
 * the tools it was offered; per inference: what was newly sent, the reply
 * verbatim (or the failure), and the tool batch it requested; a subgoal call
 * carries its child frame's record in the same shape.
 *
 * <p><b>One rule.</b> A message is recorded once, in the inference that first
 * sends it — except turns of the root conversation, which the session
 * records. The bands the assembler marks make this mechanical: head and live
 * messages are recorded when first seen (a frame's first inference pulls them
 * up as its {@code context}); the conversation band is the session's for the
 * root frame and recorded once, when the frame opens, for a child; the tool
 * loop band is this cycle's replies and results, recorded under their
 * inferences; the tail is recorded as it appears.</p>
 *
 * <p><b>Live tap.</b> The record is also where the cycle's activity is
 * observed as it happens (#394): when the transition runs inside a run
 * loop, the cycle's {@link AgentEvents.Cycle} handle is opened with the
 * record and every inference start and end is emitted through it. Tool
 * calls are emitted by {@link ToolCycleEngine} from the thread that runs
 * them, with the frame depth this record tracks. The record persists; the
 * tap is ephemeral — nothing is emitted that the record does not keep.</p>
 *
 * <p>Thread-confined: a cycle and every inference it makes — tool-loop
 * iterations, subgoal recursion — run on one virtual thread, so nothing is
 * threaded through the loops. Nested agent transitions run on their own
 * threads and never share a record.</p>
 */
public final class CycleRecord {

	private static final ThreadLocal<CycleRecord> CURRENT = new ThreadLocal<>();

	/** What a closed record hands back: the root frame's record and the
	 *  cycle's token totals — the sum over every reply, child frames
	 *  included — or null when no reply reported usage. */
	public record Result(AMap<AString, ACell> cycle, AMap<AString, ACell> tokens) {}

	/**
	 * The generated steps of one query: model replies, tool outcomes and nested
	 * child inferences. Keeps provider-supplied reply fields verbatim, including
	 * any thinking/continuation data. Does not return standing prompt context,
	 * sent input bands, or a copy of the session's prior conversation.
	 * A transition without a cycle record has no captured steps.
	 */
	public static AVector<ACell> steps(ACell cycle) {
		AVector<ACell> inferences = RT.ensureVector(RT.getIn(cycle, Fields.INFERENCES));
		AVector<ACell> result = Vectors.empty();
		for (long i = 0; inferences != null && i < inferences.count(); i++) {
			AMap<AString, ACell> inference = RT.ensureMap(inferences.get(i));
			if (inference == null) continue;
			inference = inference.dissoc(Fields.SENT);
			AVector<ACell> calls = RT.ensureVector(inference.get(Fields.CALLS));
			if (calls != null) {
				for (long j = 0; j < calls.count(); j++) {
					AMap<AString, ACell> call = RT.ensureMap(calls.get(j));
					if (call == null || call.get(Fields.FRAME) == null) continue;
					calls = calls.assoc(j, call.assoc(Fields.FRAME,
						Maps.of(Fields.INFERENCES, steps(call.get(Fields.FRAME)))));
				}
				inference = inference.assoc(Fields.CALLS, calls);
			}
			result = result.conj(inference);
		}
		return result;
	}

	/** One frame's record. */
	private static final class Frame {
		AVector<ACell> context = Vectors.empty();
		AVector<ACell> tools;
		AVector<ACell> inferences = Vectors.empty();
		AVector<ACell> lastTools;
		AMap<AString, ACell> open;
		long openedAt;

		AMap<AString, ACell> toCell() {
			AMap<AString, ACell> m = Maps.of(Fields.CONTEXT, context, Fields.INFERENCES, inferences);
			if (tools != null) m = m.assoc(Fields.TOOLS, tools);
			return m;
		}
	}

	private final Set<ACell> sent = new HashSet<>();
	private final ArrayDeque<Frame> frames = new ArrayDeque<>();
	private final Map<AString, AMap<AString, ACell>> children = new HashMap<>();
	/** input, output, total, measured, cacheRead, cacheWrite, cacheWrite5m, cacheWrite1h */
	private final long[] tally = new long[8];
	private boolean measured5m, measured1h;
	/** The live tap of the run-loop cycle this record belongs to, or null
	 *  outside a run loop (#394). */
	private final AgentEvents.Cycle tap;

	/** The stop signal of the run this record belongs to, or null when nothing stops it. */
	private final Cancellation cancellation;

	private CycleRecord(AgentEvents.Cycle tap, Cancellation cancellation) {
		this.tap = tap;
		this.cancellation = cancellation;
		frames.push(new Frame());
	}

	/** Opens the record for the cycle running on this thread, with no live tap. */
	public static void begin() {
		CURRENT.set(new CycleRecord(null, null));
	}

	/**
	 * Opens the record for the cycle {@code ctx} drives on this thread, with its
	 * live-event handle ({@code RequestContext.getCycle()}) and its stop signal
	 * ({@code RequestContext.getCancellation()}). A transition run outside a run
	 * loop, by a direct invocation or {@code agent:step}, has neither: nothing
	 * is emitted.
	 */
	public static void begin(covia.venue.RequestContext ctx) {
		CURRENT.set(new CycleRecord(ctx.getCycle(), ctx.getCancellation()));
	}

	/** The open record, or null outside a cycle. */
	static CycleRecord current() {
		return CURRENT.get();
	}

	/** Closes the record; null when none is open. */
	public static Result end() {
		CycleRecord r = CURRENT.get();
		if (r == null) return null;
		CURRENT.remove();
		return new Result(r.frames.peekLast().toCell(), r.tokens());
	}

	/**
	 * Closes the record and adds it to a cycle's {@code output}, with its
	 * token totals when the provider measured any (absent means it reported
	 * nothing, never zero). Every way a cycle ends goes through here.
	 */
	public static AMap<AString, ACell> endInto(AMap<AString, ACell> output) {
		Result r = end();
		if (r == null) return output;
		output = output.assoc(Fields.CYCLE, r.cycle());
		return (r.tokens() != null) ? output.assoc(Fields.TOKENS, r.tokens()) : output;
	}

	/** Adds a reply's provider-reported usage to the open record's totals, if any. */
	public static void tally(ACell reply) {
		CycleRecord r = CURRENT.get();
		if (r != null) r.add(reply);
	}

	/** The live tap this record emits through, or null. */
	AgentEvents.Cycle tap() {
		return tap;
	}

	/** The stop signal of the run this record belongs to, or null. */
	Cancellation cancellation() {
		return cancellation;
	}

	/** Frame depth: 0 at the root, 1 in the first child frame, and so on. */
	int depth() {
		return frames.size() - 1;
	}

	// ========== Frames ==========

	/** A child frame starts: its inferences record under it until it closes. */
	void openFrame() {
		frames.push(new Frame());
	}

	/** Closes the innermost child frame and returns its record; the root never closes this way. */
	AMap<AString, ACell> closeFrame() {
		return (frames.size() > 1) ? frames.pop().toCell() : null;
	}

	/** A closed child record waits here for the call that produced it. */
	void attachFrame(AString callId, AMap<AString, ACell> frame) {
		if (callId != null && frame != null) children.put(callId, frame);
	}

	// ========== Inferences ==========

	/** Before a call: what this inference newly sends, by the bands the prompt
	 *  marks, stamped {@code ts} from the venue's clock. */
	void beginInference(ContextAssembler.Prompt prompt, AString op, AString model, CVMLong ts) {
		Frame f = frames.peek();
		boolean first = f.inferences.isEmpty();
		boolean child = frames.size() > 1;
		Map<ContextAssembler.Band, Integer> marks = prompt.marks();
		int liveEnd = end(marks, ContextAssembler.Band.LIVE);
		int conversationEnd = end(marks, ContextAssembler.Band.CONVERSATION);
		int loopEnd = end(marks, ContextAssembler.Band.TOOL_LOOP);
		AVector<ACell> context = Vectors.empty();
		AVector<ACell> newly = Vectors.empty();
		AVector<ACell> messages = prompt.messages();
		for (int i = 0; i < messages.count(); i++) {
			ACell m = messages.get(i);
			if (i < liveEnd) {
				if (!sent.add(m)) continue;
				if (first) context = context.conj(m); else newly = newly.conj(m);
			} else if (i < conversationEnd) {
				// The root conversation is the session's; a child's is recorded
				// once, as the frame opens — its goal and the ancestor rendering.
				if (child && first && sent.add(m)) newly = newly.conj(m);
			} else if (i < loopEnd) {
				// This cycle's replies and tool results: recorded under their inferences.
			} else if (sent.add(m)) {
				newly = newly.conj(m);
			}
		}
		if (first) f.context = context;
		AVector<ACell> tools = toolNames(prompt.tools());
		AMap<AString, ACell> inference = Maps.of(
			Fields.TS, ts,
			Fields.OP, op);
		if (model != null) inference = inference.assoc(AbstractLLMAdapter.K_MODEL, model);
		if (!newly.isEmpty()) inference = inference.assoc(Fields.SENT, newly);
		if (first) {
			f.tools = tools;
		} else if (!tools.equals(f.lastTools)) {
			inference = inference.assoc(Fields.TOOLS, tools);
		}
		f.lastTools = tools;
		f.open = inference;
		f.openedAt = System.nanoTime();
		if (tap != null) {
			tap.inferenceStart(op, model, messages.count(), tools.count(),
				prompt.used(), prompt.budget(), depth());
		}
	}

	/** After the call: the reply verbatim. */
	void endInference(ACell reply) {
		Frame f = frames.peek();
		if (f.open == null) return;
		CVMLong ms = elapsed(f);
		f.inferences = f.inferences.conj(f.open.assoc(Fields.MS, ms).assoc(Fields.REPLY, reply));
		f.open = null;
		add(reply);
		if (tap != null) tap.inferenceEnd(reply, ms.longValue(), depth());
	}

	/** A call that produced no reply, or only the part in {@code content}, which may be null. */
	void failInference(String error, AString content) {
		Frame f = frames.peek();
		if (f.open == null) return;
		CVMLong ms = elapsed(f);
		f.inferences = f.inferences.conj(
			f.open.assoc(Fields.MS, ms).assoc(Fields.ERROR, Strings.create(error)));
		f.open = null;
		if (tap != null) tap.inferenceFailed(error, content, ms.longValue(), depth());
	}

	/** From the tool batch that followed the frame's last inference; {@code operation} is what the call ran, or null. */
	void recordCall(ToolCycleEngine.ToolCall call, AString operation, ToolCycleEngine.ToolOutcome outcome, long ms) {
		Frame f = frames.peek();
		long n = f.inferences.count();
		if (n == 0) return;
		AMap<AString, ACell> rec = Maps.of(
			AbstractLLMAdapter.K_NAME, Strings.create(call.name()),
			Fields.MS, CVMLong.create(ms));
		if (call.id() != null) rec = rec.assoc(AbstractLLMAdapter.K_ID, call.id());
		if (operation != null) rec = rec.assoc(Fields.OPERATION, operation);
		ACell result = outcome.result();
		if (result != null) {
			rec = rec.assoc(Fields.RESULT, result);
			if (isErrorResult(result)) rec = rec.assoc(AbstractLLMAdapter.K_IS_ERROR, CVMBool.TRUE);
		}
		AMap<AString, ACell> frame = (call.id() != null) ? children.remove(call.id()) : null;
		if (frame != null) rec = rec.assoc(Fields.FRAME, frame);
		AMap<AString, ACell> last = RT.ensureMap(f.inferences.get(n - 1));
		AVector<ACell> calls = RT.ensureVector(last.get(Fields.CALLS));
		calls = ((calls != null) ? calls : Vectors.empty()).conj(rec);
		f.inferences = f.inferences.assoc(n - 1, last.assoc(Fields.CALLS, calls));
	}

	/** True when a tool result reports failure — a framework error message
	 *  or an explicit {@code isError} flag. */
	static boolean isErrorResult(ACell result) {
		return result != null && (AbstractLLMAdapter.toolFailureMessage(result) != null
			|| CVMBool.TRUE.equals(RT.getIn(result, AbstractLLMAdapter.K_IS_ERROR)));
	}

	// ========== Tokens (#217) ==========

	/** Adds a reply's {@code tokens} to the tally. Missing counts contribute
	 *  nothing; a missing total is derived from input + output so the
	 *  invariant total ≥ input + output holds across providers that omit it. */
	private void add(ACell reply) {
		ACell tokens = RT.getIn(reply, Fields.TOKENS);
		if (!(tokens instanceof AMap)) return;
		CVMLong in  = RT.ensureLong(RT.getIn(tokens, Fields.INPUT));
		CVMLong out = RT.ensureLong(RT.getIn(tokens, Fields.OUTPUT));
		CVMLong tot = RT.ensureLong(RT.getIn(tokens, Fields.TOTAL));
		if (in == null && out == null && tot == null) return;
		long inV = (in != null) ? in.longValue() : 0;
		long outV = (out != null) ? out.longValue() : 0;
		tally[0] += inV;
		tally[1] += outV;
		tally[2] += (tot != null) ? tot.longValue() : inV + outV;
		tally[3] = 1;
		CVMLong read = RT.ensureLong(RT.getIn(tokens, Fields.CACHE_READ));
		CVMLong write = RT.ensureLong(RT.getIn(tokens, Fields.CACHE_WRITE));
		if (read != null) tally[4] += read.longValue();
		if (write != null) tally[5] += write.longValue();
		CVMLong fiveMinutes = RT.ensureLong(RT.getIn(tokens, Fields.CACHE_WRITE_5M));
		CVMLong oneHour = RT.ensureLong(RT.getIn(tokens, Fields.CACHE_WRITE_1H));
		if (fiveMinutes != null) { tally[6] += fiveMinutes.longValue(); measured5m = true; }
		if (oneHour != null) { tally[7] += oneHour.longValue(); measured1h = true; }
	}

	/** The cycle's totals, or null when no reply reported usage — absent
	 *  means "not measured", never zero. Cache counts only when reported. */
	private AMap<AString, ACell> tokens() {
		if (tally[3] == 0) return null;
		AMap<AString, ACell> totals = Maps.of(
			Fields.INPUT,  CVMLong.create(tally[0]),
			Fields.OUTPUT, CVMLong.create(tally[1]),
			Fields.TOTAL,  CVMLong.create(tally[2]));
		if (tally[4] > 0) totals = totals.assoc(Fields.CACHE_READ, CVMLong.create(tally[4]));
		if (tally[5] > 0) totals = totals.assoc(Fields.CACHE_WRITE, CVMLong.create(tally[5]));
		if (measured5m) totals = totals.assoc(Fields.CACHE_WRITE_5M, CVMLong.create(tally[6]));
		if (measured1h) totals = totals.assoc(Fields.CACHE_WRITE_1H, CVMLong.create(tally[7]));
		return totals;
	}

	// ========== Failure carrier ==========

	/** What failed, when an agent's transition reports a fault in its own code. */
	public static final String TRANSITION = "Transition";

	/**
	 * A transition failure carrying the record of what ran before it, so the
	 * cycle's entry keeps its inferences. The cause is the failure as the
	 * transition reports it ({@link FaultException#within}), and the message
	 * is its message; the run loop unwraps it.
	 */
	public static final class Failure extends JobFailedException {
		private static final long serialVersionUID = 1L;
		private final transient Result result;

		private Failure(CoviaException reported, Result result) {
			super(reported.getMessage());
			initCause(reported);
			this.result = result;
		}

		public Result result() { return result; }

		/** The failure's own code, which the transition's Job records as the failure itself would. */
		@Override
		public String failureCode() { return reported().failureCode(); }

		@Override
		public AMap<AString, ACell> failureInfo() { return reported().failureInfo(); }

		private CoviaException reported() { return (CoviaException) getCause(); }

		/**
		 * Wraps when a record is open on this thread; otherwise the failure
		 * passes through, for the transition's Job to report. A fault is
		 * reported, and logged, here, where the cycle met it.
		 *
		 * @param owner whose code the transition is, such as {@code FaultException.ADAPTER.formatted("llmagent")}
		 */
		public static RuntimeException of(RuntimeException e, String owner) {
			if (e instanceof Failure) return e;
			Result r = end();
			if (r == null) return e;
			return new Failure(FaultException.within(TRANSITION, owner, e), r);
		}

		/** The carrier in a cause chain, or null. */
		public static Failure find(Throwable t) {
			for (; t != null; t = t.getCause()) {
				if (t instanceof Failure f) return f;
			}
			return null;
		}
	}

	// ========== Helpers ==========

	private static int end(Map<ContextAssembler.Band, Integer> marks, ContextAssembler.Band band) {
		Integer v = marks.get(band);
		return (v != null) ? v : 0;
	}

	private static CVMLong elapsed(Frame f) {
		return CVMLong.create((System.nanoTime() - f.openedAt) / 1_000_000);
	}

	private static AVector<ACell> toolNames(AVector<ACell> defs) {
		AVector<ACell> names = Vectors.empty();
		for (long i = 0; defs != null && i < defs.count(); i++) {
			AString name = RT.ensureString(RT.getIn(defs.get(i), AbstractLLMAdapter.K_NAME));
			if (name != null) names = names.conj(name);
		}
		return names;
	}
}
