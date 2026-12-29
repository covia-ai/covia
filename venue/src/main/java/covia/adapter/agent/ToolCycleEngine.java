package covia.adapter.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import org.slf4j.Logger;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.venue.AgentEvents;
import covia.venue.Cancellation;

/**
 * Shared mechanics for one LLM tool-call cycle.
 *
 * <p>The flat and goal-tree harnesses deliberately keep different conversation
 * stores and completion policies. The provider-facing batch protocol is not a
 * policy, however: arguments are decoded once, every call id is paired with a
 * result, failures are made observable, and a successful terminal call fences
 * later side effects. Keeping those rules here prevents fixes from landing in
 * only one harness.</p>
 *
 * <p><b>Concurrency.</b> A batch runs as ordered <i>waves</i>. Ordinary
 * operation calls — everything the registry sends to its fallback — that sit
 * next to each other in the batch run concurrently, one virtual thread each,
 * so the parallel reads and writes a model emits in one reply overlap instead
 * of queueing. A harness tool (anything registered by name: complete, fail,
 * subgoal, compact, context and skill loads, more_tools) is a barrier: it runs
 * alone, on the calling thread, after the wave before it has finished and
 * before the wave after it starts, because it mutates the harness context or
	 * ends the cycle and its position in the batch is its meaning. Results are
	 * appended in call order whatever order they finish in. Venue-authored events
	 * produced by a call are held until every result in the assistant's batch has
	 * been appended, because provider protocols require the complete result set
	 * in the immediately following message. A successful terminal call still
	 * fences every later call; cycle recording stays on the calling thread, whose
	 * {@link CycleRecord} is thread-local.</p>
 *
 * <p><b>Live tap.</b> Each call that reaches its handler is announced on the
 * cycle's {@link AgentEvents.Cycle} — {@code tool:start} as it is dispatched,
 * {@code tool:progress} as the operation it invoked publishes progress on its
 * Job, {@code tool:result} as it finishes — from whichever thread runs it, so
 * a parallel wave shows its calls in flight independently (#394). The handle
 * and frame depth come from this thread's record; calls fenced after a
 * terminal request never ran and are not announced.</p>
 *
 * <p>This class intentionally does not own the outer loop. {@code AgentAdapter}
 * already runs each agent on one virtual thread, while the flat harness returns
 * turns for the framework to merge and the goal-tree harness persists each frame
 * turn immediately. Both loops stay as ordinary control flow and call these
 * helpers; hiding that persistence difference behind callbacks makes the code
 * harder to follow without removing any real policy.</p>
 */
final class ToolCycleEngine {

	/** The result of a call after a terminal one in the same batch: the terminal status. */
	static final String NOT_EXECUTED = "Error: not executed — an earlier call in this tool batch was terminal (%s).";

	private ToolCycleEngine() {}

	/** A decoded provider tool call. */
	record ToolCall(AString id, String name, ACell input, int iteration) {}

	/**
	 * The tool call dispatching on this thread, with the live tap to report it
	 * on if the cycle has one — set by {@link #execute} around the handler, so
	 * an operation the call invokes can relay what it publishes as it runs, and
	 * a call still running at its limit can say which call it was. Null outside
	 * a call.
	 */
	private static final ThreadLocal<Running> RUNNING = new ThreadLocal<>();

	/** A running tool call, where its activity is announced, if anywhere, and the operation it runs, null for a harness tool. */
	private record Running(AgentEvents.Cycle tap, AString id, String name, int depth, RunningOperation operation) {}

	/** The operation of the tool call dispatching on this thread, by which a stop ends it, or null outside such a call. */
	static RunningOperation runningOperation() {
		Running call = RUNNING.get();
		return (call == null) ? null : call.operation();
	}

	/**
	 * A relay for an operation the tool call dispatching on this thread is
	 * about to invoke, or null outside a call or a tap. Everything it needs is
	 * captured now: the Job's updates arrive on the operation's own thread.
	 */
	static ProgressRelay relayForRunningCall() {
		Running call = RUNNING.get();
		if (call == null || call.tap() == null) return null;
		return new ProgressRelay(progress -> call.tap().toolProgress(call.id(), call.name(), progress, call.depth()));
	}

	/**
	 * The tool call dispatching on this thread as the model made it:
	 * {@code {toolCallId, toolName}}, or null outside a call.
	 */
	static AMap<AString, ACell> runningCall() {
		Running call = RUNNING.get();
		if (call == null) return null;
		AMap<AString, ACell> out = Maps.of(Fields.TOOL_NAME, Strings.create(call.name()));
		return (call.id() != null) ? out.assoc(Fields.TOOL_CALL_ID, call.id()) : out;
	}

	/**
	 * Announces each change to the {@code progress} an invoked operation
	 * publishes on its Job, from {@link #watch} until {@link #close}: a tool
	 * call's as {@code tool:progress}, a model call's as
	 * {@code inference:progress}.
	 */
	static final class ProgressRelay implements java.util.function.Consumer<covia.grid.Job> {
		private final java.util.function.Consumer<ACell> announce;
		private covia.grid.Job job;
		private ACell last;
		private boolean closed;

		ProgressRelay(java.util.function.Consumer<ACell> announce) {
			this.announce = announce;
		}

		/** Starts relaying {@code job}'s progress; the Job exists but its adapter has not yet started. */
		synchronized void watch(covia.grid.Job job) {
			if (closed) return;
			this.job = job;
			job.subscribe(this);
			accept(job);
		}

		@Override
		public synchronized void accept(covia.grid.Job j) {
			if (closed) return;
			AMap<AString, ACell> data = j.getData();
			ACell progress = (data != null) ? data.get(covia.api.Fields.PROGRESS) : null;
			if (progress == null || progress.equals(last)) return;
			last = progress;
			announce.accept(progress);
		}

		/**
		 * The call has its result: nothing more is relayed. An announcement
		 * under way finishes first, so none follows the event that ends the call.
		 */
		synchronized void close() {
			closed = true;
			if (job != null) job.unsubscribe(this);
		}
	}

	/**
	 * Result returned by a registered harness handler.
	 *
	 * @param result provider-visible result (ignored when appendResult is false)
	 * @param terminalStatus non-null only after a terminal request succeeded
	 * @param terminalValue harness result carried by that terminal request
	 * @param appendResult false when a handler persisted its result atomically
	 * @param aborted true when the surrounding cycle must stop immediately
	 * @param events venue-authored messages appended after all results in this
	 *        assistant batch, for example a resolved context/skill load
	 */
	record ToolOutcome(ACell result, String terminalStatus, ACell terminalValue,
			boolean appendResult, boolean aborted, AVector<ACell> events) {

		ToolOutcome {
			events = (events != null) ? events : Vectors.empty();
		}

		static ToolOutcome result(ACell result) {
			return new ToolOutcome(result, null, null, true, false, null);
		}

		static ToolOutcome result(ACell result, AVector<ACell> events) {
			return new ToolOutcome(result, null, null, true, false, events);
		}

		/** A handler that persisted its result itself; {@code result} is what
		 *  it recorded, kept for the cycle record. */
		static ToolOutcome recorded(ACell result) {
			return new ToolOutcome(result, null, null, false, false, null);
		}

		static ToolOutcome terminal(ACell result, String status, ACell value) {
			return new ToolOutcome(result, status, value, true, false, null);
		}

		static ToolOutcome abort() {
			return new ToolOutcome(null, null, null, false, true, null);
		}
	}

	/** Outcome of a complete provider batch. */
	record BatchResult(String terminalStatus, ACell terminalValue, boolean aborted) {
		boolean isTerminal() { return terminalStatus != null; }
	}

	@FunctionalInterface
	interface ToolHandler<C> {
		ToolOutcome handle(ToolCall call, C context) throws Exception;
	}

	/**
	 * Name-to-handler registry with one fallback for ordinary operation tools.
	 * A name with its own handler is a harness tool — a barrier in a batch —
	 * when the context offers it; everything else goes to the fallback and
	 * may run alongside its neighbours.
	 */
	static final class Registry<C> {
		private final Map<String, ToolHandler<C>> handlers = new HashMap<>();
		private ToolHandler<C> fallback;
		private java.util.function.BiFunction<String, C, String> activityLabels;
		private java.util.function.BiFunction<ToolCall, C, AString> operations;
		private java.util.function.BiPredicate<String, C> offered = (name, context) -> true;

		Registry<C> register(String name, ToolHandler<C> handler) {
			handlers.put(name, handler);
			return this;
		}

		Registry<C> fallback(ToolHandler<C> handler) {
			fallback = handler;
			return this;
		}

		/** Which harness tools the context offers; without it, every one. */
		Registry<C> offered(java.util.function.BiPredicate<String, C> offered) {
			this.offered = offered;
			return this;
		}

		Registry<C> activityLabels(java.util.function.BiFunction<String, C, String> resolver) {
			activityLabels = resolver;
			return this;
		}

		/** Which operation a call runs, null for one that runs none. */
		Registry<C> operations(java.util.function.BiFunction<ToolCall, C, AString> resolver) {
			operations = resolver;
			return this;
		}

		AString operation(ToolCall call, C context) {
			return (operations != null) ? operations.apply(call, context) : null;
		}

		String activityLabel(String name, C context) {
			String label = (activityLabels != null) ? activityLabels.apply(name, context) : null;
			return (label != null && !label.isBlank()) ? label : name;
		}

		/** True for a tool the harness handles itself and the context offers. */
		boolean isHarnessTool(String name, C context) {
			return handlers.containsKey(name) && offered.test(name, context);
		}

		ToolOutcome dispatch(ToolCall call, C context) throws Exception {
			ToolHandler<C> handler = isHarnessTool(call.name(), context) ? handlers.get(call.name()) : fallback;
			if (handler == null) {
				return ToolOutcome.result(Strings.create("Error: unknown tool: " + call.name()));
			}
			return handler.handle(call, context);
		}
	}

	/** Adapter-specific turn persistence and cycle diagnostics. */
	interface BatchSink {
		void append(AMap<AString, ACell> message);
		/** Every call that reached a handler, with its outcome and wall-clock
		 *  milliseconds. Calls fenced after a terminal request never get here. */
		default void recordCall(ToolCall call, ToolOutcome outcome, long millis) {}
	}

	/** A decoded call, with an argument-parse failure (if any) as its outcome. */
	private record Decoded(ToolCall call, ToolOutcome early) {}

	/** A call that reached its handler: the operation it ran, null for none, the outcome and wall-clock millis. */
	private record Executed(ToolCall call, AString operation, ToolOutcome outcome, long millis) {}

	/**
	 * Executes one provider tool-call batch with the shared wire invariants —
	 * see the class comment for the wave model. Every call is decoded first,
	 * so a malformed argument string costs its own call an error result and
	 * nothing else.
	 *
	 * @param clock the venue's clock, which stamps each tool result and event
	 *        the batch produces
	 */
	static <C> BatchResult executeBatch(AVector<ACell> toolCalls, int iteration,
			Registry<C> registry, C context, BatchSink sink, Supplier<CVMLong> clock, Logger log) {
		List<Decoded> decoded = new ArrayList<>();
		for (long i = 0; i < toolCalls.count(); i++) {
			decoded.add(decode(toolCalls.get(i), iteration, log));
		}

		// The live tap (#394): captured here, on the record's thread, and
		// handed to each call — a parallel wave emits from its own threads.
		CycleRecord record = CycleRecord.current();
		AgentEvents.Cycle tap = (record != null) ? record.tap() : null;
		Cancellation cancellation = (record != null) ? record.cancellation() : null;
		int depth = (record != null) ? record.depth() : 0;

		String terminalStatus = null;
		ACell terminalValue = null;
		List<AMap<AString, ACell>> deferredEvents = new ArrayList<>();
		int i = 0;
		while (i < decoded.size()) {
			// The next wave: one harness tool alone, or every adjacent operation call.
			int end = i + 1;
			if (!registry.isHarnessTool(decoded.get(i).call().name(), context)) {
				while (end < decoded.size()
					&& !registry.isHarnessTool(decoded.get(end).call().name(), context)) end++;
			}
			List<Decoded> wave = decoded.subList(i, end);
			i = end;

			// Provider protocols require a result for every call in a parallel
			// batch, even though later side effects must be fenced after terminal.
			if (terminalStatus != null) {
				for (Decoded d : wave) {
					sink.append(stamped(AbstractLLMAdapter.toolResultMessage(d.call().id(), d.call().name(),
						Strings.create(NOT_EXECUTED.formatted(terminalStatus))), clock));
				}
				continue;
			}

			// The common case — one call — stays on this thread: no hop, and a
			// nested harness sees the same thread-locals it always did.
			List<Executed> results = (wave.size() == 1)
				? List.of(execute(wave.get(0), registry, context, tap, cancellation, depth, log))
				: executeConcurrently(wave, registry, context, tap, cancellation, depth, log);

			for (Executed e : results) {
				sink.recordCall(e.call(), e.outcome(), e.millis());
				if (record != null) record.recordCall(e.call(), e.operation(), e.outcome(), e.millis());

				if (e.outcome().aborted()) {
					appendEvents(sink, deferredEvents);
					return new BatchResult(null, null, true);
				}

				if (e.outcome().appendResult()) {
					ACell result = (e.outcome().result() != null) ? e.outcome().result() : Maps.empty();
					sink.append(stamped(AbstractLLMAdapter.toolResultMessage(e.call().id(), e.call().name(), result), clock));
				}
				for (long eventIndex = 0; eventIndex < e.outcome().events().count(); eventIndex++) {
					AMap<AString, ACell> event = RT.ensureMap(e.outcome().events().get(eventIndex));
					if (event != null) deferredEvents.add(stamped(event, clock));
				}

				if (e.outcome().terminalStatus() != null) {
					terminalStatus = e.outcome().terminalStatus();
					terminalValue = e.outcome().terminalValue();
				}
			}
		}
		appendEvents(sink, deferredEvents);

		return new BatchResult(terminalStatus, terminalValue, false);
	}

	private static void appendEvents(BatchSink sink, List<AMap<AString, ACell>> events) {
		for (AMap<AString, ACell> event : events) sink.append(event);
	}

	private static Decoded decode(ACell rawCall, int iteration, Logger log) {
		AString id = RT.ensureString(RT.getIn(rawCall, AbstractLLMAdapter.K_ID));
		AString nameCell = RT.ensureString(RT.getIn(rawCall, AbstractLLMAdapter.K_NAME));
		String name = (nameCell != null) ? nameCell.toString() : "unknown";
		ACell toolInput = null;
		ToolOutcome early = null;
		try {
			toolInput = AbstractLLMAdapter.parseToolArguments(
				RT.getIn(rawCall, AbstractLLMAdapter.K_ARGUMENTS));
		} catch (InvalidInputException e) {
			String detail = AbstractLLMAdapter.toolFailure(e, name, FaultException.VENUE);
			early = ToolOutcome.result(Strings.create("Error: " + detail));
			// The arguments may be private, so only the model is shown them
			log.warn("Tool call {} not run: its arguments are not a JSON object", name);
		}
		return new Decoded(new ToolCall(id, name, toolInput, iteration), early);
	}

	/** One call through its handler; every failure becomes an error outcome.
	 *  Announced on the tap as it starts and as it finishes. */
	private static <C> Executed execute(Decoded d, Registry<C> registry, C context,
			AgentEvents.Cycle tap, Cancellation cancellation, int depth, Logger log) {
		ToolCall call = d.call();
		// Stoppable by its id from before it is announced. A harness tool is the
		// turn's own work, and ends only with it.
		if (cancellation == null || call.id() == null || registry.isHarnessTool(call.name(), context)) {
			return run(d, registry, context, tap, null, depth, log);
		}
		RunningOperation operation = new RunningOperation();
		try (Cancellation.Registration stoppable = cancellation.onCancel(call.id(), operation::stop)) {
			return run(d, registry, context, tap, operation, depth, log);
		}
	}

	/** @param running what a stop of the call alone ends, or null when only its turn is stopped */
	private static <C> Executed run(Decoded d, Registry<C> registry, C context,
			AgentEvents.Cycle tap, RunningOperation running, int depth, Logger log) {
		ToolCall call = d.call();
		AString operation = registry.operation(call, context); // before the call, which may change the tools
		if (tap != null) tap.toolStart(call.id(), call.name(),
			registry.activityLabel(call.name(), context), operation, call.input(), depth);
		long started = System.nanoTime();
		ToolOutcome outcome = d.early();
		if (outcome == null) {
			// The call is this thread's running call while it dispatches, so the
			// operation it invokes can report progress against it. A subgoal's
			// calls run nested on this same thread; each restores the one it found.
			Running outer = RUNNING.get();
			RUNNING.set(new Running(tap, call.id(), call.name(), depth, running));
			try {
				outcome = registry.dispatch(call, context);
				if (outcome == null) {
					outcome = ToolOutcome.result(Strings.create(
						"Error: tool handler returned no outcome: " + call.name()));
				}
			} catch (Exception e) {
				String detail = AbstractLLMAdapter.toolFailure(e, call.name(), FaultException.VENUE);
				outcome = ToolOutcome.result(Strings.create("Error: " + detail));
				log.warn("Tool execution failed: {} — {}", call.name(), detail);
			} finally {
				RUNNING.set(outer);
			}
		}
		long millis = (System.nanoTime() - started) / 1_000_000;
		if (tap != null) {
			tap.toolResult(call.id(), call.name(), millis,
				CycleRecord.isErrorResult(outcome.result()), outcome.result(), depth);
		}
		return new Executed(call, operation, outcome, millis);
	}

	/**
	 * A wave of operation calls, one virtual thread each, joined in call order.
	 * Each call bounds its own wall clock (the dispatch timeout), so the wave
	 * takes as long as its slowest member rather than the sum.
	 */
	private static <C> List<Executed> executeConcurrently(List<Decoded> wave,
			Registry<C> registry, C context, AgentEvents.Cycle tap, Cancellation cancellation, int depth, Logger log) {
		List<CompletableFuture<Executed>> futures = new ArrayList<>(wave.size());
		for (Decoded d : wave) {
			CompletableFuture<Executed> future = new CompletableFuture<>();
			Thread.ofVirtual().name("tool-call-" + d.call().name()).start(() -> {
				try {
					future.complete(execute(d, registry, context, tap, cancellation, depth, log));
				} catch (Throwable t) {
					future.completeExceptionally(t);
				}
			});
			futures.add(future);
		}
		List<Executed> out = new ArrayList<>(wave.size());
		for (int k = 0; k < wave.size(); k++) {
			ToolCall call = wave.get(k).call();
			try {
				out.add(futures.get(k).get());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				out.add(failed(call, registry.operation(call, context), "Error: interrupted while waiting for " + call.name(), tap, depth));
			} catch (ExecutionException e) {
				// execute() turns handler exceptions into outcomes; only an Error
				// escapes to here. Report it like any other failed call.
				String detail = AbstractLLMAdapter.toolFailure(e, call.name(), FaultException.VENUE);
				log.warn("Tool call {} failed outside its handler: {}", call.name(), detail);
				out.add(failed(call, registry.operation(call, context), "Error: " + detail, tap, depth));
			}
		}
		return out;
	}

	/** A call that failed outside its handler: the error as its outcome, and
	 *  its {@code tool:result} on the tap so every announced start is paired. */
	private static Executed failed(ToolCall call, AString operation, String message, AgentEvents.Cycle tap, int depth) {
		AString result = Strings.create(message);
		if (tap != null) tap.toolResult(call.id(), call.name(), 0, true, result, depth);
		return new Executed(call, operation, ToolOutcome.result(result), 0);
	}

	/**
	 * Recognises a control tool emitted as assistant text rather than a native
	 * tool call. The accepted names are supplied by the active harness palette,
	 * so the fallback cannot accidentally turn ordinary prose into control flow.
	 */
	static AMap<AString, ACell> recogniseTextualControlCall(ACell assistantMessage,
			int iteration, Set<String> controlNames) {
		AString content = RT.ensureString(RT.getIn(assistantMessage, AbstractLLMAdapter.K_CONTENT));
		if (content == null || controlNames == null || controlNames.isEmpty()) return null;
		String text = content.toString().strip();

		String matched = null;
		for (String name : controlNames) {
			if (!text.startsWith(name)) continue;
			if (text.length() > name.length()) {
				char boundary = text.charAt(name.length());
				if (!(Character.isWhitespace(boundary) || boundary == ':' || boundary == '{')) continue;
			}
			matched = name;
			break;
		}
		if (matched == null) return null;

		String rest = text.substring(matched.length()).strip();
		if (rest.startsWith(":")) rest = rest.substring(1).strip();
		ACell arguments;
		if (rest.isEmpty()) {
			arguments = Maps.empty();
		} else if (rest.startsWith("{")) {
			try {
				arguments = convex.core.util.JSON.parse(rest);
			} catch (Exception e) {
				return null;
			}
		} else {
			return null;
		}

		AMap<AString, ACell> toolCall = Maps.of(
			AbstractLLMAdapter.K_ID, Strings.create("text-fallback-" + iteration),
			AbstractLLMAdapter.K_NAME, Strings.create(matched),
			AbstractLLMAdapter.K_ARGUMENTS, arguments);
		return Maps.of(
			AbstractLLMAdapter.K_ROLE, AbstractLLMAdapter.ROLE_ASSISTANT,
			AbstractLLMAdapter.K_CONTENT, content,
			AbstractLLMAdapter.K_TOOL_CALLS, Vectors.of(toolCall));
	}

	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> stamped(AMap<AString, ACell> message, Supplier<CVMLong> clock) {
		return (AMap<AString, ACell>) AbstractLLMAdapter.stampTs(message, clock.get());
	}
}
