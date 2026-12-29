package covia.adapter.agent;

import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;
import covia.exception.ModelDeclinedException;
import covia.venue.Agent;
import covia.venue.RequestContext;

/**
 * The harness tools every runtime shares, for one frame, and the state they
 * act on: the frame as this cycle is building it, its loads, the tools it is
 * offered, and a compaction it asked for (AGENT_LOOP.md §3.6). llmagent works
 * its root frame with one; goaltree extends it for each frame with the
 * hierarchy controls. The handlers change {@link #activeFrame}; the runtime's
 * tool loop persists it.
 */
class FrameTools {

	/** The reply to {@code compact} that keeps nothing: how many entries it archived. */
	static final String COMPACTED = "Compacted %d entries into an archived summary. Context freed.";
	/** The reply to {@code compact} that keeps exchanges: entries archived, exchanges kept. */
	static final String COMPACTED_KEEPING = "Compacted %d entries into an archived summary. Context freed;"
		+ " the last %d exchanges, this one included, stay as their messages and answers, without tool calls.";
	/** The reply to {@code compact} when the conversation is no longer than what it keeps. */
	static final String NOT_COMPACTED = "Nothing compacted: the conversation since the last compaction"
		+ " is %d exchanges or fewer, and that many are kept.";

	final AbstractLLMAdapter runtime;
	/** The agent's authority: every tool call, and every load the agent or a
	 *  caller adds, runs under it. */
	final RequestContext ctx;
	/** Who reads the loads: the harness what the config declares, the agent the rest. */
	final Loads.Readers readers;
	final TaskTools.Tasks tasks;
	final long toolCallTimeoutMs;
	/** Whether the agent's tool calls are recorded from the start ({@code recordToolCalls}). */
	final boolean recordToolCalls;
	/** Exchanges compaction keeps after its summary ({@code compactKeep}). */
	final int compactKeep;
	/** Effective loads of the agent tier ({@code config.loads}), read-only here. */
	final AMap<AString, ACell> outerLoads;
	/** The agent's config as stored: what its tools, skills and loads come from. */
	final AMap<AString, ACell> sourceConfig;
	final boolean cachePrefix;
	final AString labels;
	final Skills.SkillSources skillSources;
	final FrameStore store;
	final int frameIndex;

	/** Routes of the fixed tools; the manifest's once a projection is rendered. */
	AMap<AString, ACell> toolIndex;
	/** Names in the tool list this frame is sent. */
	Set<String> offered = Set.of();
	/** The frame as this cycle is building it. */
	AMap<AString, ACell> activeFrame;
	/** A summary {@code compact} asked for, applied before the next inference. */
	String pendingCompactSummary;
	/** Text of the assistant message whose tool batch is running: the payload
	 *  of an empty {@code complete_task} (the dual of #215). */
	AString turnText;
	/** Where the configured operation tools lie in the fixed manifest, which
	 *  holds no task tools ({@link ContextAssembler#fixedManifest}). */
	int baseToolStart;
	int baseToolEnd;
	/** Routes the effective loads contribute, from the latest snapshot. */
	AMap<AString, ACell> loadToolIndex = Maps.empty();
	AMap<AString, ACell> pinnedToolIndex = Maps.empty();

	/**
	 * @param cycleSpec the cycle's Spec: the agent's authority, its labels,
	 *        cache policy and config as stored
	 * @param toolIndex routes of the configured tools
	 * @param outerLoads effective loads of the agent tier
	 */
	FrameTools(AbstractLLMAdapter runtime, ContextAssembler.Spec cycleSpec, TaskTools.Tasks tasks,
			AMap<AString, ACell> toolIndex, AMap<AString, ACell> outerLoads, long toolCallTimeoutMs,
			FrameStore store, int frameIndex) {
		this.runtime = runtime;
		this.ctx = cycleSpec.capsCtx();
		this.readers = new Loads.Readers(cycleSpec.ctx(), cycleSpec.capsCtx());
		this.tasks = tasks;
		this.toolIndex = (toolIndex != null) ? toolIndex : Maps.empty();
		this.outerLoads = (outerLoads != null) ? outerLoads : Maps.empty();
		this.toolCallTimeoutMs = toolCallTimeoutMs;
		this.sourceConfig = cycleSpec.sourceConfig();
		this.recordToolCalls = runtime.resolveRecordToolCalls(sourceConfig);
		this.compactKeep = AbstractLLMAdapter.resolveCompactKeep(sourceConfig);
		this.cachePrefix = cycleSpec.cachePrefix();
		this.labels = cycleSpec.labels();
		this.skillSources = Skills.sourcesOf(sourceConfig);
		this.store = store;
		this.frameIndex = frameIndex;
		reload();
	}

	/** The task tools, the shared harness tools and, for every other name,
	 *  dispatch as an operation. A harness tool runs only when this frame
	 *  offers it; any other is answered as an unbound name. */
	ToolCycleEngine.Registry<FrameTools> registry() {
		return new ToolCycleEngine.Registry<FrameTools>()
			.offered((name, ignored) -> offers(name))
			.activityLabels((name, ignored) -> activityLabel(name))
			.operations((call, ignored) -> operation(call))
			// The framework's task boundary (TaskTools): a task resolved here
			// reaches its job at tool time.
			.register(TaskTools.COMPLETE, (call, ignored) -> tasks.complete(call, turnText))
			.register(TaskTools.FAIL, (call, ignored) -> tasks.fail(call, turnText))
			.register(TaskTools.PARK, (call, ignored) -> tasks.park(call))
			.register(HarnessTools.CONTEXT_LOAD, (call, ignored) -> contextLoad(call))
			.register(HarnessTools.CONTEXT_UNLOAD, (call, ignored) -> contextUnload(call))
			.register(HarnessTools.SKILL_LOAD, (call, ignored) -> skillLoad(call))
			.register(HarnessTools.MORE_TOOLS, (call, ignored) -> moreTools(call))
			.register(HarnessTools.INVOKE_TOOL, (call, ignored) -> invokeTool(call))
			.register(HarnessTools.COMPACT, (call, ignored) -> compact(call))
			.fallback((call, ignored) -> ToolCycleEngine.ToolOutcome.result(
				dispatch(call.name(), call.input())));
	}

	/** Whether this frame's tool list names the tool. */
	boolean offers(String name) {
		return offered.contains(name);
	}

	/**
	 * Reads this frame afresh from the store: null once the store no longer
	 * holds it.
	 *
	 * @return the stack it was read from
	 */
	AVector<ACell> reload() {
		AVector<ACell> frames = store.frames();
		activeFrame = (frameIndex < frames.count()) ? RT.ensureMap(frames.get(frameIndex)) : null;
		return frames;
	}

	/** Marks what this frame gained since its last answered model call as declined ({@link Declined#mark}). */
	void markDeclined(ModelDeclinedException declined) {
		CVMLong now = runtime.engine.currentTimestamp();
		// A cycle that no longer owns the session writes nothing; it ends either way
		store.update(frames -> {
			AMap<AString, ACell> frame = (frameIndex < frames.count()) ? RT.ensureMap(frames.get(frameIndex)) : null;
			if (frame == null) return frames;
			AMap<AString, ACell> marked = Declined.mark(frame, declined, now);
			return (marked == frame) ? frames : frames.assoc(frameIndex, marked);
		});
		reload();
	}

	/**
	 * Keeps what had arrived of a reply that broke off, marked as interrupted:
	 * a person has seen it, so the model should know that it said it.
	 */
	void keepInterrupted(AString content) {
		if (content.toString().isBlank()) return;
		AMap<AString, ACell> turn = GoalTreeContext.interruptedTurn(content, runtime.engine.currentTimestamp());
		// A stopped cycle no longer owns the session and writes nothing: its merge keeps the text
		store.update(frames -> {
			AMap<AString, ACell> frame = (frameIndex < frames.count()) ? RT.ensureMap(frames.get(frameIndex)) : null;
			return (frame == null) ? frames : frames.assoc(frameIndex, GoalTreeContext.appendTurn(frame, turn));
		});
		reload();
	}

	void appendTurn(AMap<AString, ACell> turn) {
		if (activeFrame != null) activeFrame = GoalTreeContext.appendTurn(activeFrame, turn);
	}

	AMap<AString, ACell> loads() {
		return (activeFrame != null) ? GoalTreeContext.getLoads(activeFrame) : Maps.empty();
	}

	void setLoads(AMap<AString, ACell> loads) {
		if (activeFrame != null) activeFrame = GoalTreeContext.withLoads(activeFrame, loads);
	}

	// ========== Tools the loads contribute ==========

	/**
	 * Resolves the effective loads for the next inference and adopts the tools
	 * they contribute. The route set is replaced whole, so unloading a source
	 * retracts both its advertised definition and its dispatch route.
	 */
	Loads.Snapshot refreshLoadSnapshot() {
		Loads.Snapshot snapshot = Loads.resolveForInference(runtime.engine, readers,
			ContextChain.effective(outerLoads, loads()), this::excludesLoadName, labels,
			!renderingCurrent());
		adoptLoadSnapshot(snapshot);
		return snapshot;
	}

	void adoptLoadSnapshot(Loads.Snapshot snapshot) {
		loadToolIndex = snapshot.toolIndex();
		pinnedToolIndex = snapshot.pinnedToolIndex();
	}

	/**
	 * The cached projection of the Spec's initial render, with the manifest's
	 * routes, which dispatch then uses too. Null for an uncached model.
	 */
	ContextAssembler.Rendered rendering(ContextAssembler.Spec spec) {
		if (!spec.cachePrefix()) return null;
		if (activeFrame != null && ContextAssembler.rendered(Vectors.of((ACell) activeFrame)) != null) {
			spec = withoutConversationLoads(spec);
		}
		AMap<AString, ACell> fixedIndex = ToolPalette.mergeIndex(toolIndex, pinnedToolIndex);
		fixedIndex = ToolPalette.mergeIndex(fixedIndex, ToolPalette.loadOwners(loadToolIndex));
		AMap<AString, ACell> manifestIndex = new ToolPalette.Palette(
			null, fixedIndex, null).forManifest(ContextAssembler.fixedManifest(spec.tools())).toolIndex();
		int baseStart = spec.toolCalling() ? baseToolStart : 0;
		int baseEnd = spec.toolCalling() ? baseToolEnd : 0;
		toolIndex = manifestIndex;
		return ContextAssembler.initialise(spec).withToolIndex(manifestIndex, baseStart, baseEnd);
	}

	/**
	 * The Spec a cached render replacing an earlier one is built from. A load
	 * appended to the conversation since stays there — its instructions, its
	 * tool change and its tools reached through {@code invoke_tool} — so the
	 * render leaves out its tools and its effect on the skills index.
	 * Rebuilding for a config change that renders the same then gives the
	 * prefix the conversation was built on (AGENT_CONTEXT.md §3.1). A frame's
	 * first render is built from every load: a subgoal's inherited loads were
	 * appended to its parent's conversation, not its own.
	 */
	private ContextAssembler.Spec withoutConversationLoads(ContextAssembler.Spec spec) {
		AMap<AString, ACell> outside = Loads.outsideConversation(spec.effectiveLoads());
		if (outside.count() == spec.effectiveLoads().count()) return spec;
		AVector<ACell> tools = Vectors.empty();
		for (long i = 0; i < spec.tools().count(); i++) {
			ACell definition = spec.tools().get(i);
			AString owner = RT.ensureString(RT.getIn(
				loadToolIndex.get(RT.ensureString(RT.getIn(definition, Fields.NAME))), Fields.REF));
			if (owner == null || outside.containsKey(owner)) tools = tools.conj(definition);
		}
		return spec.withLoadView(outside, tools);
	}

	/** Whether the frame holds a projection rendered from the agent's current
	 *  config, so pinned context need not be resolved again. */
	private boolean renderingCurrent() {
		return activeFrame != null && ContextAssembler.rendered(
			Vectors.of((ACell) activeFrame), sourceConfig, cachePrefix) != null;
	}

	// ========== Routes ==========

	AString operation(String name) {
		AString operation = ToolPalette.operation(loadToolIndex, name);
		return (operation != null) ? operation : ToolPalette.operation(toolIndex, name);
	}

	/** The operation a call runs, through {@code invoke_tool} too; null for one that runs none. */
	private AString operation(ToolCycleEngine.ToolCall call) {
		boolean routed = HarnessTools.INVOKE_TOOL.equals(call.name()) && offers(call.name());
		return operation(routed ? HarnessTools.invocation(call.input()).name() : call.name());
	}

	String activityLabel(String name) {
		return (ToolPalette.operation(loadToolIndex, name) != null)
			? ToolPalette.labelFor(loadToolIndex, name).toString()
			: ToolPalette.labelFor(toolIndex, name).toString();
	}

	/** Every tool name offered: the fixed tools and those the loads added. */
	private Set<String> callableNames() {
		Set<String> names = ToolPalette.names(loadToolIndex);
		names.addAll(offered);
		return names;
	}

	private boolean excludesLoadName(String name, AString owner) {
		return ToolPalette.excludesLoadName(toolIndex, runtime.harnessToolNames(), name, owner);
	}

	private boolean containsFixedName(String name) {
		return runtime.harnessToolNames().contains(name) || toolIndex.containsKey(Strings.create(name));
	}

	/** Runs a tool the palette routes; any other name is answered by the
	 *  runtime's rules for unbound names. */
	ACell dispatch(String name, ACell input) {
		AString operation = operation(name);
		if (operation != null) return runtime.dispatchTool(name, input, operation, ctx, toolCallTimeoutMs, recordToolCalls);
		return runtime.dispatchUnbound(name, input, ctx,
			new HarnessTools.ToolSurface(loadScope(), callableNames()), toolCallTimeoutMs, recordToolCalls);
	}

	// ========== The shared harness tools ==========

	private HarnessTools.LoadScope loadScope() {
		HarnessTools.LoadScope scope = new HarnessTools.LoadScope(runtime.engine, ctx, loads(), outerLoads,
			skillSources, sourceConfig);
		ContextAssembler.Rendered rendered = (activeFrame == null) ? null
			: ContextAssembler.rendered(Vectors.of((ACell) activeFrame), sourceConfig, cachePrefix);
		if (rendered != null) scope.pinnedSkills = rendered.pinnedSkills();
		return scope;
	}

	private ToolCycleEngine.ToolOutcome contextLoad(ToolCycleEngine.ToolCall call) {
		HarnessTools.LoadScope scope = loadScope();
		AMap<AString, ACell> before = scope.loads;
		ACell result = HarnessTools.contextLoad(call.input(), scope);
		return loadedOutcome(call, scope, before, result);
	}

	/**
	 * {@code skill_load}: {@link Skills#load} owns what a skill is; the entry
	 * it returns is written into the loads as {@code context_load} writes one,
	 * and rendering and tool activation follow from it.
	 */
	private ToolCycleEngine.ToolOutcome skillLoad(ToolCycleEngine.ToolCall call) {
		HarnessTools.LoadScope scope = loadScope();
		AMap<AString, ACell> before = scope.loads;
		ACell result = HarnessTools.skillLoad(call.input(), scope);
		return loadedOutcome(call, scope, before, result);
	}

	/** {@code more_tools}: a durable tool-only load. */
	private ToolCycleEngine.ToolOutcome moreTools(ToolCycleEngine.ToolCall call) {
		HarnessTools.LoadScope scope = loadScope();
		AMap<AString, ACell> before = scope.loads;
		Loads.Snapshot active = loadSnapshot(before);
		ACell result = HarnessTools.moreTools(call.input(), scope,
			name -> containsFixedName(name)
				|| active.toolIndex().containsKey(Strings.create(name)));
		return loadedOutcome(call, scope, before, result);
	}

	/** A load the call changed is appended to the conversation as it reads now,
	 *  with any change to the tools it contributes. One whose content is there
	 *  already ({@code existing}) appends nothing. */
	@SuppressWarnings("unchecked")
	private ToolCycleEngine.ToolOutcome loadedOutcome(ToolCycleEngine.ToolCall call,
			HarnessTools.LoadScope scope, AMap<AString, ACell> before, ACell result) {
		AString key = RT.ensureString(RT.getIn(result, AbstractLLMAdapter.K_PATH));
		if (key == null || before.equals(scope.loads) || RT.getIn(result, Skills.K_EXISTING) != null) {
			setLoads(scope.loads);
			return ToolCycleEngine.ToolOutcome.result(result);
		}
		AString eventId = ContextAssembler.contextEventId(call.id(), call.iteration(), key);
		Loads.Snapshot beforeSnapshot = loadSnapshot(before);
		Loads.Append appended = Loads.append(runtime.engine, ctx, scope.loads, key, labels, eventId);
		setLoads(appended.loads());
		Loads.Snapshot afterSnapshot = loadSnapshot(appended.loads());
		adoptLoadSnapshot(afterSnapshot);
		AVector<ACell> events = (AVector<ACell>) appended.messages().concat(
			HarnessTools.toolStateEvent(beforeSnapshot, afterSnapshot));
		return ToolCycleEngine.ToolOutcome.result(result, events);
	}

	private ToolCycleEngine.ToolOutcome contextUnload(ToolCycleEngine.ToolCall call) {
		HarnessTools.LoadScope scope = loadScope();
		Loads.Snapshot before = loadSnapshot(scope.loads);
		ACell result = HarnessTools.contextUnload(call.input(), scope);
		setLoads(scope.loads);
		Loads.Snapshot after = loadSnapshot(scope.loads);
		adoptLoadSnapshot(after);
		return ToolCycleEngine.ToolOutcome.result(result, HarnessTools.toolStateEvent(before, after));
	}

	/**
	 * Unwraps each {@code invoke_tool} call of a reply that was wrapped once too
	 * often ({@link HarnessTools#unwrapInvocation}). Done as the reply arrives,
	 * so the conversation, its readers and the call that runs all have the same
	 * request.
	 */
	@SuppressWarnings("unchecked")
	ACell repairInvocations(ACell assistant) {
		AVector<ACell> calls = RT.ensureVector(RT.getIn(assistant, AbstractLLMAdapter.K_TOOL_CALLS));
		if (calls == null || !offers(HarnessTools.INVOKE_TOOL)) return assistant;
		AVector<ACell> repaired = calls;
		for (long i = 0; i < calls.count(); i++) {
			AString name = RT.ensureString(RT.getIn(calls.get(i), AbstractLLMAdapter.K_NAME));
			if (name == null || !HarnessTools.INVOKE_TOOL.equals(name.toString())) continue;
			ACell arguments = RT.getIn(calls.get(i), AbstractLLMAdapter.K_ARGUMENTS);
			ACell request = HarnessTools.unwrapInvocation(arguments, tool -> callableNames().contains(tool));
			if (request == arguments) continue;
			repaired = repaired.assoc(i, ((AMap<AString, ACell>) calls.get(i))
				.assoc(AbstractLLMAdapter.K_ARGUMENTS, request));
		}
		return (repaired == calls) ? assistant
			: ((AMap<AString, ACell>) assistant).assoc(AbstractLLMAdapter.K_TOOL_CALLS, repaired);
	}

	private ToolCycleEngine.ToolOutcome invokeTool(ToolCycleEngine.ToolCall call) {
		HarnessTools.Invocation invocation = HarnessTools.invocation(call.input());
		if (invocation.error() != null) return ToolCycleEngine.ToolOutcome.result(invocation.error());
		return ToolCycleEngine.ToolOutcome.result(dispatch(invocation.name(), invocation.input()));
	}

	/** {@code compact}: the runtime applies the summary before the next inference,
	 *  unless the conversation holds no more than the exchanges it keeps. */
	private ToolCycleEngine.ToolOutcome compact(ToolCycleEngine.ToolCall call) {
		HarnessTools.Compaction compact = HarnessTools.compaction(call.input());
		if (compact.error() != null) return ToolCycleEngine.ToolOutcome.result(compact.error());
		GoalTreeContext.Compaction preview = (activeFrame != null)
			? GoalTreeContext.compact(activeFrame, compact.summary(), null, compactKeep) : null;
		if (preview == null || !preview.applied()) {
			return ToolCycleEngine.ToolOutcome.result(Strings.create(NOT_COMPACTED.formatted(compactKeep)));
		}
		pendingCompactSummary = compact.summary();
		String reply = (preview.kept() == 0) ? COMPACTED.formatted(preview.replaced())
			: COMPACTED_KEEPING.formatted(preview.replaced(), preview.kept());
		return ToolCycleEngine.ToolOutcome.result(Strings.create(reply));
	}

	/** Applies a summary {@code compact} asked for to a frame, keeping the agent's
	 *  {@code compactKeep} exchanges. */
	AMap<AString, ACell> applyCompaction(AMap<AString, ACell> frame, String summary) {
		return GoalTreeContext.compact(frame, summary, null, compactKeep).frame();
	}

	private Loads.Snapshot loadSnapshot(AMap<AString, ACell> frameLoads) {
		return Loads.describe(runtime.engine, readers, ContextChain.effective(outerLoads, frameLoads),
			this::excludesLoadName, !renderingCurrent());
	}
}
