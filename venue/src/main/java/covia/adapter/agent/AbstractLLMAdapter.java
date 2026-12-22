package covia.adapter.agent;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.adapter.AgentAdapter;
import covia.adapter.LangChainAdapter;
import covia.adapter.agent.ContextInspectable.Inspection;
import covia.adapter.ToolCallArguments;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.ModelDeclinedException;
import covia.exception.NotFoundException;
import covia.grid.Asset;
import covia.grid.Job;
import covia.grid.Operation;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.AgentEvents;
import covia.venue.Cancellation;
import covia.venue.Engine;
import covia.venue.Models;
import covia.venue.RequestContext;
import covia.venue.ToolGuards;

/**
 * Common base for LLM-backed agent adapters (Level 2 in the three-level architecture).
 *
 * <p>Provides shared infrastructure for both the flat conversation model
 * ({@code LLMAgentAdapter}) and the goal tree model ({@code GoalTreeAdapter}).
 * Both adapters use the same Level 3 message format and tool dispatch
 * pipeline.</p>
 *
 * <h3>Shared responsibilities</h3>
 * <ul>
 *   <li>Model setup — resolved once per cycle ({@link #modelSetup})</li>
 *   <li>Level 3 invocation — dispatch to LLM via grid operation</li>
 *   <li>Tool dispatch — config tool resolution, the host's tool guards, grid fallthrough</li>
 *   <li>Input parsing — canonical structured tool arguments with provider compatibility</li>
 *   <li>Config constants — field keys shared across both adapters</li>
 * </ul>
 */
public abstract class AbstractLLMAdapter extends AAdapter implements ContextInspectable {

	private static final Logger log = LoggerFactory.getLogger(AbstractLLMAdapter.class);

	// ========== Config field keys ==========

	public static final AString K_CONFIG          = Strings.intern("config");
	public static final AString K_MODEL           = Models.K_MODEL;
	public static final AString K_SYSTEM_PROMPT   = Strings.intern("systemPrompt");
	/** How the failure begins when a model sends nothing for the agent's {@code llmTimeoutMs}. */
	public static final String LLM_TIMEOUT_PREFIX = "LLM call timed out after ";
	/** A model call ended, or never made, because its turn was stopped. */
	public static final String LLM_CALL_STOPPED = "LLM call stopped with its turn";
	/** The failure when a model sends nothing for so long, after {@link #LLM_TIMEOUT_PREFIX}: milliseconds, then the operation. */
	private static final String LLM_TIMEOUT = LLM_TIMEOUT_PREFIX + "%dms with nothing from the model (%s)";
	/** A failed LLM call: the operation, then why. */
	public static final String LLM_CALL_FAILED = "LLM call failed (%s): %s";

	/** What failed, when a model call reports a fault: the model operation follows. */
	public static final String LLM_CALL = "LLM call (%s)";
	/** A {@code config.systemPrompt} entry that did not resolve: the entry, then why. */
	public static final String SYSTEM_PROMPT_UNRESOLVED = "config.systemPrompt did not resolve — %s: %s";
	/** An LLM operation, or the provider its model names, that did not resolve: the operation, then why. */
	public static final String LLM_OPERATION_UNRESOLVED = "LLM operation %s did not resolve: %s";
	/**
	 * How a level-3 operation's reason begins when the provider refused the
	 * context as larger than the model accepts. The reason survives a job
	 * boundary where the exception type does not, so the run loop recognises
	 * the refusal by it.
	 */
	public static final String CONTEXT_TOO_LARGE = "The context is larger than the model accepts";
	/** What the agent is told when its context was refused as too large: operation, encoded bytes, then the refusal. */
	public static final String CONTEXT_TOO_LARGE_ADVICE = "LLM provider rejected the context as too large"
		+ " (%s, approximately %d encoded bytes). Loaded references are not truncated automatically because"
		+ " provider tokenisation varies; inspect agent:context and context_unload unused paths, then retry. %s";
	public static final AString K_URL           = Models.K_URL;
	public static final AString K_API_KEY         = Models.K_API_KEY;
	public static final AString K_CACHE           = Strings.intern("cache");
	public static final AString K_PROVIDER_OPTIONS = Models.K_PROVIDER_OPTIONS;
	public static final AString K_MODEL_OPTIONS = Models.K_MODEL_OPTIONS;
	public static final AString K_TOOLS           = Strings.intern("tools");
	public static final AString K_RESPONSE_FORMAT = Strings.intern("responseFormat");
	/** The JSON Schema in a {@code responseFormat} or an output declaration. */
	protected static final AString K_SCHEMA = Strings.intern("schema");
	public static final AString K_CAPS            = Strings.intern("caps");
	public static final AString K_CONTEXT         = Strings.intern("context");
	public static final AString K_TOOL_CALL_TIMEOUT_MS = Strings.intern("toolCallTimeoutMs");
	public static final AString K_MAX_TOOL_ITERATIONS  = Strings.intern("maxToolIterations");
	/** Agent config: exchanges compaction keeps after its summary. */
	public static final AString K_COMPACT_KEEP         = Strings.intern("compactKeep");
	public static final AString K_LLM_TIMEOUT_MS       = Strings.intern("llmTimeoutMs");
	public static final AString K_RECORD_TOOL_CALLS    = Strings.intern("recordToolCalls");

	/**
	 * Per-tool-call timeout default. Bounds the wait on any single grid op
	 * invoked as a tool so a stuck sub-job cannot hang the parent agent's
	 * run loop indefinitely. See covia-ai/covia#82.
	 */
	public static final long DEFAULT_TOOL_CALL_TIMEOUT_MS = 300_000L;

	/**
	 * How long a model call may be silent by default. An agent takes one turn
	 * at a time, so a connection that died without closing would hold up its
	 * other work for ever. Any progress the model operation publishes on its
	 * Job starts the count again, so a long reply is never cut off for its
	 * length. At the limit the invocation is cancelled, which closes the
	 * connection to the provider, and the transition fails.
	 */
	public static final long DEFAULT_LLM_TIMEOUT_MS = 300_000L;

	// ========== Message field keys ==========

	public static final AString K_ROLE       = Strings.intern("role");
	public static final AString K_CONTENT    = Strings.intern("content");
	public static final AString K_MESSAGES   = Strings.intern("messages");
	/** Message indices the assembler marks as prompt-cache breakpoints (AGENT_CONTEXT.md §3.1). */
	public static final AString K_CACHE_MARKS = Strings.intern("cacheMarks");
	public static final AString K_TOOL_CALLS = Strings.intern("toolCalls");
	public static final AString K_FINISH_REASON = Strings.intern("finishReason");
	public static final AString K_ID         = Strings.intern("id");
	public static final AString K_NAME       = Strings.intern("name");
	public static final AString K_ARGUMENTS  = Strings.intern("arguments");
	public static final AString K_STRUCTURED_CONTENT = Strings.intern("structuredContent");
	public static final AString K_IS_ERROR   = Strings.intern("isError");

	// ========== Tool definition (JSON Schema) keys ==========

	public static final AString K_DESCRIPTION = Strings.intern("description");
	public static final AString K_PARAMETERS  = Strings.intern("parameters");
	public static final AString K_TYPE        = Strings.intern("type");
	public static final AString K_REQUIRED    = Strings.intern("required");

	// ========== context_load / context_unload helpers ==========

	public static final AString K_PATH   = Strings.intern("path");
	public static final AString K_PATHS  = Strings.intern("paths");
	public static final AString K_BUDGET = Strings.intern("budget");
	public static final AString K_LABEL  = Strings.intern("label");

	/** Default render budget per loaded context entry, in bytes. */
	public static final long CONTEXT_LOAD_DEFAULT_BUDGET = 500L;
	public static final long CONTEXT_LOAD_MIN_BUDGET     = 256L;
	public static final long CONTEXT_LOAD_MAX_BUDGET     = 10_000L;

	/**
	 * Clamps a budget value supplied by the LLM. Returns the default
	 * {@link #CONTEXT_LOAD_DEFAULT_BUDGET} when the cell is not a number;
	 * otherwise clamps to [{@link #CONTEXT_LOAD_MIN_BUDGET},
	 * {@link #CONTEXT_LOAD_MAX_BUDGET}].
	 */
	public static long clampLoadBudget(ACell budgetCell) {
		return clampLoadBudget(budgetCell, CONTEXT_LOAD_DEFAULT_BUDGET);
	}

	/** As {@link #clampLoadBudget(ACell)} with a caller-chosen default. */
	public static long clampLoadBudget(ACell budgetCell, long defaultBudget) {
		if (budgetCell instanceof CVMLong l) {
			return Math.max(CONTEXT_LOAD_MIN_BUDGET,
				Math.min(l.longValue(), CONTEXT_LOAD_MAX_BUDGET));
		}
		return Math.max(CONTEXT_LOAD_MIN_BUDGET,
			Math.min(defaultBudget, CONTEXT_LOAD_MAX_BUDGET));
	}

	// ========== skill_load helpers (SKILLS.md §5) ==========

	public static final AString K_REF = Strings.intern("ref");

	/** Default accounting budget for a loaded skill — bodies run bigger than
	 *  data loads (overridable per call, and per skill via {@code skill.budget}). */
	public static final long SKILL_LOAD_DEFAULT_BUDGET = 2_000L;

	/**
	 * Builds the loaded-context entry metadata: {@code {budget, ts, label?}},
	 * where {@code ts} is the load time from the venue's clock. The
	 * {@code label} key is omitted when the input is null.
	 */
	public static AMap<AString, ACell> buildLoadEntryMeta(long budget, AString label, CVMLong ts) {
		AMap<AString, ACell> meta = Maps.of(
			K_BUDGET, CVMLong.create(budget),
			Strings.intern("ts"), ts,
			Loads.K_AGENT_MANAGED, CVMBool.TRUE,
			Loads.K_TRUSTED, CVMBool.FALSE);
		if (label != null) meta = meta.assoc(K_LABEL, label);
		return meta;
	}

	// ========== Role values ==========

	public static final AString ROLE_SYSTEM    = Strings.intern("system");
	public static final AString ROLE_USER      = Strings.intern("user");
	public static final AString ROLE_ASSISTANT = Strings.intern("assistant");
	public static final AString ROLE_TOOL      = Strings.intern("tool");
	private static final AString FINISH_LENGTH = Strings.intern("length");

	static final String TRUNCATION_RETRY_MESSAGE =
		"The previous assistant response reached its output token limit and was incomplete. "
		+ "Regenerate a complete, concise response from the original request. Do not continue "
		+ "or act on any partial tool call from that response.";
	static final String TRUNCATION_FAILURE_MESSAGE =
		"LLM response reached its output token limit twice. Increase maxTokens or request a shorter response.";

	// ========== Authority and model profile (AGENT_CONTEXT.md §4, §8) ==========

	/** {@code ctx} narrowed by {@code config.caps}: for an agent's harness, what the agent itself may do. */
	public static RequestContext capsContext(AMap<AString, ACell> config, RequestContext ctx) {
		return ctx.narrowedTo(RT.ensureVector(config != null ? config.get(K_CAPS) : null));
	}

	/**
	 * The context an inspected cycle's steps act in: the agent itself, as a
	 * live cycle's are ({@link Engine#stepContext}), when {@code ctx} drives an
	 * agent's execution, since its harness is its controller's frame; for a
	 * configuration inspected with no agent, {@code ctx} narrowed by its caps
	 * ({@link #capsContext}).
	 */
	protected RequestContext inspectedStepContext(AMap<AString, ACell> config, RequestContext ctx) {
		AString agentId = ctx.getExecutionScope().agentId();
		return (agentId == null) ? capsContext(config, ctx) : engine.stepContext(ctx, agentId);
	}

	/**
	 * What the model declares that assembly needs: its context budget in
	 * bytes, its label dialect, whether it can call tools at all, whether
	 * its provider should receive a persistent cache prefix, and how a late
	 * tool call outcome is shown to it — with tool calling off, no tool is
	 * presented (OPERATIONS.md, <i>The {@code model} facet</i>).
	 */
	public record ModelProfile(long budget, AString labels, boolean toolCalling,
			boolean cachePrefix, AString lateToolResults) {
		/** The profile a resolved facet map declares; defaults fill what it does not. */
		public static ModelProfile of(AMap<AString, ACell> profile) {
			return new ModelProfile(
				AbstractLLMAdapter.budgetBytes(profile, ContextAssembler.DEFAULT_BUDGET),
				AbstractLLMAdapter.labelDialect(profile),
				Models.toolCalling(profile),
				AbstractLLMAdapter.cachePrefix(profile),
				AbstractLLMAdapter.lateToolResults(profile));
		}
	}

	/** The JSON Schema {@code config.responseFormat} asks for, or null: a
	 *  {@code "json"} or {@code "text"} format names none. */
	protected static AMap<AString, ACell> responseFormatSchema(AMap<AString, ACell> config) {
		return RT.ensureMap(RT.getIn(config, K_RESPONSE_FORMAT, K_SCHEMA));
	}

	/** Whether this invocation should retain and mark a rendered prefix. Models
	 * cache by default; either model metadata or the call config can opt out. */
	protected static boolean promptCaching(ModelProfile profile,
			AMap<AString, ACell> config) {
		return profile.cachePrefix()
			&& !CVMBool.FALSE.equals(config != null ? config.get(K_CACHE) : null);
	}

	/**
	 * What an agent's model calls run under: its LLM operation, the config
	 * each call carries (the identity prompt as text, the operation's model
	 * default added) and the model profile its context is assembled to. A
	 * cycle resolves it once, at its start, and inspection resolves it the
	 * same way, so every call in the cycle and every view of it meet the
	 * same setup.
	 */
	public record ModelSetup(AString operationRef, Operation operation,
			AMap<AString, ACell> config, ModelProfile profile) {
		/** This setup, its calls carrying {@code config}: a goal-tree child frame drops the root's output format. */
		public ModelSetup withConfig(AMap<AString, ACell> config) {
			return new ModelSetup(operationRef, operation, config, profile);
		}
	}

	/**
	 * The agent's model setup for {@code config}. One that does not resolve
	 * (its {@code systemPrompt} entry, its LLM operation, or the provider a
	 * model operation names) means the agent cannot continue: every cycle
	 * resolves it again, so every cycle would fail the same way until it is
	 * fixed.
	 */
	protected ModelSetup modelSetup(AMap<AString, ACell> config, RequestContext ctx) {
		AMap<AString, ACell> effective = resolveSystemPrompt((config != null) ? config : Maps.empty(), ctx);
		AString ref = Models.llmOperation(effective, engine.config().getDefaultLlmOperation());
		Operation operation;
		Models.Resolved model;
		try {
			operation = engine.jobs().resolveOperation(ref, ctx);
			model = resolveModel(engine, operation, RT.ensureString(effective.get(K_MODEL)), effective, ctx);
		} catch (RuntimeException e) {
			if (!isExpectedFailure(e)) throw e;
			throw new ModelUnusableException(LLM_OPERATION_UNRESOLVED.formatted(ref, CoviaException.reasonOf(e)), e);
		}
		if (effective.get(K_MODEL) == null && model.modelId() != null) {
			effective = effective.assoc(K_MODEL, model.modelId());
		}
		return new ModelSetup(ref, operation, effective, ModelProfile.of(model.assemblyProfile()));
	}

	/**
	 * Resolves the data shared by provider-edge rendering and agent assembly
	 * ({@link Models#resolve}), reading each reference as {@code ctx} may.
	 *
	 * @throws NotFoundException when the operation, or the provider it names, does not resolve
	 */
	public static Models.Resolved resolveModel(Engine engine, Asset selected, AString requestedModel,
			AMap<AString, ACell> config, RequestContext ctx) {
		if (selected == null) throw new NotFoundException("LLM operation does not resolve", null);
		Models.Resolved model = Models.resolve(selected.meta(), requestedModel, config, ref -> {
			Asset asset = engine.resolveAsset(ref, ctx);
			return (asset == null) ? null : asset.meta();
		});
		if (model == null) {
			AString providerRef = Models.providerRef(selected.meta());
			throw new NotFoundException("Model provider does not resolve: " + providerRef, providerRef.toString());
		}
		return model;
	}

	/**
	 * {@code config.systemPrompt} as text. A string is the prompt itself. A map
	 * is a context entry (AGENT_CONTEXT.md §6.2 — {@code ref}, {@code text},
	 * {@code op} + {@code input}, {@code job}) resolved through the same
	 * loader as pinned context and loads, once per cycle, under the cycle's
	 * identity: a prompt kept at a workspace path or in a DLFS file, or built
	 * by a read-only operation. A missing identity is a configuration error,
	 * not something to render around, so the agent cannot continue.
	 */
	private AMap<AString, ACell> resolveSystemPrompt(AMap<AString, ACell> config, RequestContext ctx) {
		ACell prompt = config.get(K_SYSTEM_PROMPT);
		if (!(prompt instanceof AMap)) return config;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> entry = (AMap<AString, ACell>) prompt;
		try {
			String text = new ContextLoader(engine).resolveText(entry, ctx);
			return config.assoc(K_SYSTEM_PROMPT, Strings.create(text));
		} catch (RuntimeException e) {
			if (!isExpectedFailure(e)) throw e;
			throw new CannotContinueException(SYSTEM_PROMPT_UNRESOLVED.formatted(entry,
				ContextLoader.rootMessage(e)), e);
		}
	}

	// ========== Inspection (template method) ==========

	/**
	 * The context this runtime would assemble for the hypothetical call —
	 * the same Spec through the same assembler as a live transition, minus
	 * the provider call. Final on the parent: subclasses supply the Spec via
	 * {@link #inspectionContext}.
	 */
	@Override
	public final AMap<AString, ACell> inspectContext(Inspection inspection, RequestContext ctx) {
		InspectionContext inspected = inspectionContext(inspection, ctx);
		return ContextAssembler.report(inspected.spec(), inspected.diagnostics());
	}

	/** The Spec and resolution sidecars a live transition with these inputs would assemble. */
	protected record InspectionContext(ContextAssembler.Spec spec,
			ContextAssembler.Diagnostics diagnostics) {}

	protected abstract InspectionContext inspectionContext(Inspection inspection, RequestContext ctx);

	// ========== Step: one harness iteration on a supplied reply ==========

	public static final AString K_TERMINAL = Strings.intern("terminal");
	public static final AString K_DONE     = Strings.intern("done");
	public static final AString K_NEXT     = Strings.intern("next");

	/** A conversation turn stamped with the moment it was recorded, {@code ts}
	 *  from the venue's clock. */
	static ACell stampTs(ACell message, CVMLong ts) {
		if (!(message instanceof AMap<?, ?>)) return message;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> m = (AMap<AString, ACell>) message;
		return m.assoc(Fields.TS, ts);
	}

	/**
	 * The reply {@code agent:step} steps through, normalised to the shape the
	 * loops see from a provider: a string is text only; a map carries
	 * {@code content} and/or {@code toolCalls}, each call given an id when it
	 * has none and empty arguments when it has none. Null in, null out.
	 *
	 * @throws InvalidInputException when a call has no name, or the value is neither form
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> stepAssistant(ACell raw) {
		if (raw == null) return null;
		if (raw instanceof AString text) return Maps.of(K_ROLE, ROLE_ASSISTANT, K_CONTENT, text);
		if (!(raw instanceof AMap)) throw new InvalidInputException(
			"assistant must be a string or {content?, toolCalls?}");
		AMap<AString, ACell> reply = ((AMap<AString, ACell>) raw).assoc(K_ROLE, ROLE_ASSISTANT);
		AVector<ACell> calls = RT.ensureVector(reply.get(K_TOOL_CALLS));
		if (calls == null || calls.isEmpty()) return reply.dissoc(K_TOOL_CALLS);
		AVector<ACell> normalised = Vectors.empty();
		for (long i = 0; i < calls.count(); i++) {
			AMap<AString, ACell> call = RT.ensureMap(calls.get(i));
			AString name = (call != null) ? RT.ensureString(call.get(K_NAME)) : null;
			if (name == null) throw new InvalidInputException(
				"assistant.toolCalls[" + i + "] needs a name");
			AString id = RT.ensureString(call.get(K_ID));
			call = call.assoc(K_ID, (id != null)
				? ToolCallIds.normalise(id) : Strings.create("step-" + i));
			if (call.get(K_ARGUMENTS) == null) call = call.assoc(K_ARGUMENTS, Maps.empty());
			normalised = normalised.conj(call);
		}
		return reply.assoc(K_TOOL_CALLS, normalised);
	}

	/** Collects what one batch produces — the tool-result turns in order
	 *  and each call's wall-clock — for the step report, and appends each turn
	 *  to the stepped frame as it arrives, as the live loop's sink does, so a
	 *  later call in the batch sees the frame a live one would. */
	protected static final class StepSink implements ToolCycleEngine.BatchSink {
		private final FrameTools frame;
		private AVector<ACell> turns = Vectors.empty();
		private final Map<AString, Long> millis = new java.util.HashMap<>();

		StepSink(FrameTools frame) { this.frame = frame; }

		@Override
		public void append(AMap<AString, ACell> message) {
			turns = turns.conj(message);
			frame.appendTurn(message);
		}

		@Override
		public void recordCall(ToolCycleEngine.ToolCall call, ToolCycleEngine.ToolOutcome outcome, long ms) {
			if (call.id() != null) millis.put(call.id(), ms);
		}

		AVector<ACell> turns() { return turns; }
	}

	/**
	 * One stepped iteration, reported. {@code turns} is everything the
	 * iteration would append to the conversation, the reply first;
	 * {@code next} is null when the cycle would end here.
	 */
	protected record Step(AMap<AString, ACell> assistant, AVector<ACell> turns, StepSink sink,
			String terminalStatus, ACell terminalValue, ACell response, ContextAssembler.Spec next) {

		/** A reply the loop would return as the cycle's response. */
		static Step done(AMap<AString, ACell> assistant, ACell response) {
			return new Step(assistant, Vectors.of((ACell) assistant), null, null, null, response, null);
		}

		AMap<AString, ACell> report() {
			AMap<AString, ACell> r = Maps.of(
				ROLE_ASSISTANT, assistant,
				Fields.TURNS, turns,
				Fields.CALLS, calls(),
				K_DONE, CVMBool.create(next == null));
			if (terminalStatus != null) {
				AMap<AString, ACell> t = Maps.of(Fields.STATUS, Strings.create(terminalStatus));
				if (terminalValue != null) t = t.assoc(Fields.VALUE, terminalValue);
				r = r.assoc(K_TERMINAL, t);
			}
			if (response != null) r = r.assoc(Fields.RESPONSE, response);
			if (next != null) r = r.assoc(K_NEXT, ContextAssembler.report(next));
			return r;
		}

		/** Each dispatched call paired with its result: {@code {id, name, arguments, result, isError?, ms}}. */
		private AVector<ACell> calls() {
			AVector<ACell> out = Vectors.empty();
			if (sink == null) return out;
			Map<AString, ACell> arguments = new java.util.HashMap<>();
			AVector<ACell> requested = RT.ensureVector(assistant.get(K_TOOL_CALLS));
			for (long i = 0; requested != null && i < requested.count(); i++) {
				AString id = RT.ensureString(RT.getIn(requested.get(i), K_ID));
				if (id != null) arguments.put(id, RT.getIn(requested.get(i), K_ARGUMENTS));
			}
			for (long i = 0; i < sink.turns().count(); i++) {
				AMap<AString, ACell> turn = RT.ensureMap(sink.turns().get(i));
				if (turn == null || !ROLE_TOOL.equals(turn.get(K_ROLE))) continue;
				AString id = RT.ensureString(turn.get(K_ID));
				AMap<AString, ACell> call = Maps.of(K_NAME, turn.get(K_NAME));
				if (id != null) call = call.assoc(K_ID, id);
				ACell args = (id != null) ? arguments.get(id) : null;
				if (args != null) call = call.assoc(K_ARGUMENTS, args);
				ACell result = turn.containsKey(K_STRUCTURED_CONTENT)
					? turn.get(K_STRUCTURED_CONTENT) : turn.get(K_CONTENT);
				if (result != null) call = call.assoc(Fields.RESULT, result);
				if (CVMBool.TRUE.equals(turn.get(K_IS_ERROR))) call = call.assoc(K_IS_ERROR, CVMBool.TRUE);
				Long ms = (id != null) ? sink.millis.get(id) : null;
				if (ms != null) call = call.assoc(Fields.MS, CVMLong.create(ms));
				out = out.conj(call);
			}
			return out;
		}
	}

	/** The frames vector of a session record, or null when absent. */
	protected static AVector<ACell> sessionFramesOf(AMap<AString, ACell> session) {
		return (session != null) ? RT.ensureVector(session.get(Fields.FRAMES)) : null;
	}

	// ========== Level 3 invocation ==========

	/**
	 * Invokes the setup's level-3 operation with an assembled prompt. The L3
	 * input carries the setup's config and the prompt's cache marks, so a
	 * caching provider can place its breakpoints at the band boundaries
	 * (AGENT_CONTEXT.md §3.1).
	 *
	 * @return the L3 result (assistant message with content and/or toolCalls)
	 */
	protected ACell invokeLevel3(ModelSetup model, ContextAssembler.Prompt prompt, RequestContext ctx) {
		return invokeLevel3(model, prompt, ctx, new PartialReply());
	}

	/**
	 * A model call's reply while it is written, from the progress its operation
	 * publishes: the text so far, and when the model last gave a sign of life.
	 */
	private static final class PartialReply {
		/** The reply's text so far, or null. */
		private volatile AString content;
		private volatile long lastHeard = System.nanoTime();
		private AgentEvents.Cycle tap;
		private int depth;

		/** Announces each change on a cycle's live events; {@code tap} may be null. */
		void announceTo(AgentEvents.Cycle tap, int depth) {
			this.tap = tap;
			this.depth = depth;
		}

		void progressed(ACell progress) {
			lastHeard = System.nanoTime();
			AString text = RT.ensureString(RT.getIn(Job.progressData(progress), K_CONTENT));
			content = (text != null && text.count() > 0) ? text : null;
			if (tap != null) tap.inferenceProgress(content, depth);
		}

		/** Milliseconds left until the model has been silent for {@code limitMs}; zero or less once it has. */
		long remaining(long limitMs) {
			return limitMs - (System.nanoTime() - lastHeard) / 1_000_000;
		}
	}

	private ACell invokeLevel3(ModelSetup model, ContextAssembler.Prompt prompt, RequestContext ctx,
			PartialReply partial) {
		// The cycle record (#392) sees every call made from an assembled
		// prompt: what it newly sent, then the reply verbatim or the failure.
		CycleRecord record = CycleRecord.current();
		if (record != null) {
			partial.announceTo(record.tap(), record.depth());
			record.beginInference(prompt, model.operationRef(), RT.ensureString(model.config().get(K_MODEL)),
				engine.currentTimestamp());
		}
		try {
			ACell reply = invokeLevel3(model, prompt.toL3Input(model.config()), prompt.messages(), ctx, partial);
			if (record != null) record.endInference(reply);
			return reply;
		} catch (RuntimeException e) {
			// Reported once here, so the record and the transition carry the same report
			CoviaException reported = FaultException.within(LLM_CALL.formatted(model.operationRef()),
				FaultException.ADAPTER.formatted(getName()), e);
			if (record != null) record.failInference(reported.getMessage(), partial.content);
			throw reported;
		}
	}

	/**
	 * A cycle's model call ({@link #invokeLevel3}) on {@code frameTools}' frame.
	 * A call the provider declines fails as any other does, once what it added
	 * to the conversation is marked declined ({@link Declined}), so the next
	 * call in the session is not declined for the same content. A reply that
	 * broke off is kept, marked as interrupted (AGENT_CONTEXT.md §1.5). The reply's
	 * calls are repaired here, before they are stored or run
	 * ({@link FrameTools#repairInvocations}).
	 */
	protected ACell callModel(ModelSetup model, ContextAssembler.Prompt prompt, RequestContext ctx,
			FrameTools frameTools) {
		PartialReply partial = new PartialReply();
		try {
			return frameTools.repairInvocations(invokeLevel3(model, prompt, ctx, partial));
		} catch (ModelDeclinedException declined) {
			frameTools.markDeclined(declined);
			throw declined;
		} catch (RuntimeException e) {
			// A turn that was stopped keeps nothing more
			Cancellation cancellation = ctx.getCancellation();
			boolean stopped = cancellation != null && cancellation.isCancelled();
			if (partial.content != null && !stopped) frameTools.keepInterrupted(partial.content);
			throw e;
		}
	}

	private ACell invokeLevel3(ModelSetup model, AMap<AString, ACell> l3Input,
			AVector<ACell> messages, RequestContext ctx, PartialReply partial) {
		AString llmOperation = model.operationRef();
		// The model call is the harness's, not the agent's: the owner chose the
		// model in the agent's config, and the agent's caps bound what it does
		// in its tool calls (UCAN.md §5.4). Each runtime passes its harness context.
		// Park (cheaply, on a virtual thread) until the LLM op completes,
		// or has been silent for llmTimeoutMs: a hung provider connection must fail
		// the transition, not stall the agent run loop indefinitely. Then the
		// invocation is cancelled — LangChainAdapter bridges cancellation to a
		// worker-thread interrupt, closing the in-flight HTTP call. A stop of the
		// turn cancels it the same way.
		Cancellation cancellation = ctx.getCancellation();
		if (cancellation != null && cancellation.isCancelled()) throw new JobFailedException(LLM_CALL_STOPPED);
		long llmTimeoutMs = resolveLlmTimeoutMs(model.config());
		ToolCycleEngine.ProgressRelay relay = new ToolCycleEngine.ProgressRelay(partial::progressed);
		CompletableFuture<ACell> invocation = engine.jobs().invokeInternal(llmOperation, model.operation(),
			l3Input.assoc(Fields.STREAM, CVMBool.TRUE), ctx, relay::watch);
		ACell result;
		try (Cancellation.Registration stoppable = (cancellation == null) ? null
				: cancellation.onCancel(null, stop -> invocation.cancel(true))) {
			result = awaitReply(invocation, partial, llmTimeoutMs);
		} catch (CancellationException e) {
			throw new JobFailedException(LLM_CALL_STOPPED);
		} catch (TimeoutException e) {
			invocation.cancel(true);
			JobFailedException failure = new JobFailedException(LLM_TIMEOUT.formatted(llmTimeoutMs, llmOperation));
			failure.initCause(e);
			// The provider may be running the request, as when its own time runs out
			AString modelId = RT.ensureString(model.config().get(K_MODEL));
			throw failure.recording(LangChainAdapter.NO_RESPONSE,
				(modelId == null) ? null : Maps.of(Fields.MODEL, modelId));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			invocation.cancel(true);
			throw new JobFailedException("Interrupted while waiting for LLM call (" + llmOperation + ")");
		} catch (ExecutionException e) {
			Throwable cause = unwrap((e.getCause() != null) ? e.getCause() : e);
			String reason = CoviaException.reasonOf(cause);
			if (reason != null && reason.startsWith(CONTEXT_TOO_LARGE)) {
				JobFailedException failure = new JobFailedException(CONTEXT_TOO_LARGE_ADVICE.formatted(
					llmOperation, Cells.storageSize(messages), reason));
				failure.initCause(cause);
				throw (cause instanceof CoviaException typed)
					? failure.recording(typed.failureCode(), typed.failureInfo()) : failure;
			}
			// The setup the call runs under is wrong: the next call on this model
			// would fail the same way, so it cannot be used. Anything else, a
			// provider that did not answer included, is about this request and
			// fails only the work, whose caller decides whether to try again
			// (AGENT_LOOP.md §3.4).
			if (cause instanceof ConfigurationException) {
				throw new ModelUnusableException(LLM_CALL_FAILED.formatted(llmOperation, reason), cause);
			}
			// A decline is typed here however the operation reported it
			ModelDeclinedException declined = ModelDeclinedException.find(cause);
			if (declined != null) throw declined;
			if (cause instanceof RuntimeException re) throw re;
			throw FaultException.within(LLM_CALL.formatted(llmOperation), FaultException.ADAPTER.formatted(getName()), cause);
		} finally {
			relay.close();
		}

		// A level-3 op that completes with a failure VALUE — {status: FAILED,
		// message: ...} from Status.failure (missing or refused API key, unknown
		// provider, unresolved model) — is not an assistant message. Without this
		// guard the tool loop sees no toolCalls and no content and silently emits
		// an empty response, hiding the real failure. A failure value is only
		// ever a setup problem — a provider's refusal arrives as a typed failure
		// above — so the model cannot be used. Its message is the venue's own.
		if (result instanceof AMap && Status.FAILED.equals(RT.getIn(result, Fields.STATUS))) {
			AString message = RT.ensureString(RT.getIn(result, Fields.MESSAGE));
			throw new ModelUnusableException(LLM_CALL_FAILED.formatted(llmOperation,
				(message != null) ? message.toString() : "no message"), null);
		}
		// Keep the persisted agent protocol provider-neutral even when a custom
		// Level 3 operation returns OpenAI-style JSON text. Malformed text remains
		// intact so executeToolCall can produce a visible, correctable error.
		return ToolCallArguments.canonicaliseAssistantMessage(result);
	}

	/** Waits for a reply for as long as the model is heard from within each {@code silenceMs}. */
	private static ACell awaitReply(CompletableFuture<ACell> invocation, PartialReply partial, long silenceMs)
			throws InterruptedException, ExecutionException, TimeoutException {
		while (true) {
			try {
				return invocation.get(Math.max(1, partial.remaining(silenceMs)), TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				if (partial.remaining(silenceMs) <= 0) throw e;
			}
		}
	}

	// ========== The `model` facet: rendering hints and context budget ==========
	// The facet and its layering are Models'; these read what assembly needs from it.

	/** Model option: {@code false} opts out of persistent prompt-prefix caching. */
	public static final AString OPT_CACHE_PREFIX = Strings.intern("cachePrefix");
	/** Model option: tool support varies per model, so it must be probed, never assumed. */
	public static final AString OPT_TOOL_CALLING_BY_MODEL = Strings.intern("toolCallingByModel");
	/** Context budget in bytes of UTF-8, inside {@code model.budget}. */
	public static final AString K_BYTES = Strings.intern("bytes");

	/** Whether a resolved profile wants a persistent prompt prefix. Absent is
	 * true: caching is the model norm, and providers may harmlessly ignore the
	 * canonical cache marks. */
	public static boolean cachePrefix(AMap<AString, ACell> profile) {
		return !CVMBool.FALSE.equals(RT.getIn(profile, Models.K_OPTIONS, OPT_CACHE_PREFIX));
	}

	/**
	 * The declared <b>model options</b> for one model — rendering hints: facts
	 * about the provider's API that change how a prompt should be built for it.
	 *
	 * <p>Known keys:</p>
	 * <ul>
	 * <li>{@code systemMessages}: {@code "multiple"} — separate system messages
	 *     reach the model in the position they are placed; {@code "single"} —
	 *     the API has ONE system parameter and no system role in the message
	 *     list, so every system message is hoisted into it wherever it sits and
	 *     the boundaries between them carry no meaning downstream;
	 *     {@code "none"} — no system role at all, so system content must be
	 *     folded into the first user message.</li>
	 * <li>{@code requiresUserMessage}: the request is rejected without at least
	 *     one non-system message. Anthropic's Messages API does this, which is
	 *     why the empty-state signal is a {@code user} turn.</li>
	 * <li>{@code cachePrefix}: {@code false} declares that retaining and marking
	 *     a rendered prefix has no value for this model. Absent means caching is
	 *     assumed; a provider may harmlessly ignore the canonical marks.</li>
	 * <li>{@code toolCalling}: {@code false} declares that the model cannot call
	 *     tools — {@code agent:create} warns when an agent declares tools or
	 *     skills against it. Absent means tool calling is available.</li>
	 * <li>{@code toolCallingByModel}: tool support varies per model rather than
	 *     per provider, so it cannot be assumed from the provider alone.</li>
	 * <li>{@code labels}: {@code "bracket"} (default), {@code "xml"} or {@code "header"} — the
	 *     dialect in which context elements are labelled, applied by the one
	 *     label renderer (AGENT_CONTEXT.md §1.1). See {@link #labelDialect}.</li>
	 * <li>{@code lateToolResults}: {@code "message"} (default) or {@code "tool"} —
	 *     whether a tool call's outcome that arrives after its time limit is
	 *     shown as a user message or as a {@code tool_call_outcome} tool
	 *     exchange (AGENT_CONTEXT.md §5.7). See {@link #lateToolResults}.</li>
	 * </ul>
	 *
	 * @param meta resolved operation metadata for the LLM operation
	 * @param modelId the model in use, or null for the provider level
	 * @return the options map, or an empty map when nothing is declared
	 */
	@SuppressWarnings("unchecked")
	public static AMap<AString, ACell> modelOptions(AMap<AString, ACell> meta, AString modelId) {
		ACell options = Models.modelProfile(meta, modelId).get(Models.K_OPTIONS);
		return (options instanceof AMap) ? (AMap<AString, ACell>) options : Maps.empty();
	}

	/** One boolean model option, defaulting to false when undeclared. */
	public static boolean modelOption(AMap<AString, ACell> meta, AString modelId, AString key) {
		return CVMBool.TRUE.equals(modelOptions(meta, modelId).get(key));
	}

	/** One string model option, or null when undeclared. */
	public static String modelOptionText(AMap<AString, ACell> meta, AString modelId, AString key) {
		AString v = RT.ensureString(modelOptions(meta, modelId).get(key));
		return (v != null) ? v.toString() : null;
	}

	/** One string option from an already resolved execution profile. */
	public static String modelOptionText(AMap<AString, ACell> profile, AString key) {
		AString v = RT.ensureString(RT.getIn(profile, Models.K_OPTIONS, key));
		return (v != null) ? v.toString() : null;
	}

	/**
	 * The declared <b>context budget</b> for one model, in bytes of UTF-8:
	 * {@code model.budget.bytes}, a {@code byModel} override winning over the
	 * provider level. It is an estimate of the context size <em>appropriate</em>
	 * for the model — what an assembler should target — not the hard window the
	 * provider enforces. Bytes rather than tokens because bytes are what the
	 * venue can count without a provider-specific tokenizer.
	 *
	 * @param defaultBytes returned when nothing is declared, or the declaration
	 *        is not a positive integer
	 */
	public static long modelBudgetBytes(AMap<AString, ACell> meta, AString modelId, long defaultBytes) {
		return budgetBytes(Models.modelProfile(meta, modelId), defaultBytes);
	}

	/** {@code budget.bytes} of a resolved profile, or the default when absent or not a positive integer. */
	public static long budgetBytes(AMap<AString, ACell> profile, long defaultBytes) {
		CVMLong bytes = RT.ensureLong(RT.getIn(profile, K_BUDGET, K_BYTES));
		return (bytes != null && bytes.longValue() > 0) ? bytes.longValue() : defaultBytes;
	}

	/** The {@code labels} option: which dialect context elements are labelled in. */
	public static final AString OPT_LABELS = Strings.intern("labels");
	/** {@code [Label …]} lines — the default dialect. */
	public static final AString LABELS_BRACKET = Strings.intern("bracket");
	/** XML-style elements with explicit closing tags — opt-in. */
	public static final AString LABELS_XML = Strings.intern("xml");
	/** Markdown headings — opt-in. */
	public static final AString LABELS_HEADER = Strings.intern("header");

	/**
	 * The label dialect for one model: {@link #LABELS_BRACKET} unless the
	 * asset declares {@code "xml"} or {@code "header"}. Anything else is the
	 * default — a misspelt option must never change how a prompt is labelled.
	 */
	public static AString labelDialect(AMap<AString, ACell> meta, AString modelId) {
		return labelDialect(Models.modelProfile(meta, modelId));
	}

	/** The label dialect a resolved profile declares, by the same rule. */
	public static AString labelDialect(AMap<AString, ACell> profile) {
		AString declared = RT.ensureString(RT.getIn(profile, Models.K_OPTIONS, OPT_LABELS));
		if (LABELS_XML.equals(declared)) return LABELS_XML;
		if (LABELS_HEADER.equals(declared)) return LABELS_HEADER;
		return LABELS_BRACKET;
	}

	/** The {@code lateToolResults} option: how a tool call's late outcome is shown. */
	public static final AString OPT_LATE_TOOL_RESULTS = Strings.intern("lateToolResults");
	/** A user message from the principal that made the call — the default. */
	public static final AString LATE_RESULTS_MESSAGE = Strings.intern("message");
	/** A {@code tool_call_outcome} tool exchange — opt-in. */
	public static final AString LATE_RESULTS_TOOL = Strings.intern("tool");

	/**
	 * How a resolved profile shows a tool call's late outcome:
	 * {@link #LATE_RESULTS_TOOL} only when declared, else
	 * {@link #LATE_RESULTS_MESSAGE} — a misspelt option keeps the default.
	 */
	public static AString lateToolResults(AMap<AString, ACell> profile) {
		AString declared = RT.ensureString(RT.getIn(profile, Models.K_OPTIONS, OPT_LATE_TOOL_RESULTS));
		return LATE_RESULTS_TOOL.equals(declared) ? LATE_RESULTS_TOOL : LATE_RESULTS_MESSAGE;
	}

	/**
	 * Builds the L3 input map: {@code {messages, tools, model, ...}} — the
	 * exact payload that goes to the LLM provider operation, for a live call
	 * and for inspection alike (through {@code ContextAssembler.Prompt.toL3Input}).
	 */
	public static AMap<AString, ACell> buildL3Input(AMap<AString, ACell> config,
			AVector<ACell> messages, AVector<ACell> tools) {
		AMap<AString, ACell> l3Input = Maps.of(K_MESSAGES, messages);
		l3Input = copyIfPresent(config, l3Input, K_MODEL, K_URL, K_API_KEY, K_RESPONSE_FORMAT,
			Strings.intern("maxTokens"), Strings.intern("temperature"), Strings.intern("topP"),
			K_CACHE, K_PROVIDER_OPTIONS, K_MODEL_OPTIONS);
		if (tools != null && tools.count() > 0) {
			l3Input = l3Input.assoc(K_TOOLS, tools);
		}
		return l3Input;
	}

	/**
	 * Checks if an L3 result contains tool calls.
	 */
	@SuppressWarnings("unchecked")
	protected static boolean hasToolCalls(ACell l3Result) {
		ACell toolCallsCell = RT.getIn(l3Result, K_TOOL_CALLS);
		return (toolCallsCell instanceof AVector) && ((AVector<ACell>) toolCallsCell).count() > 0;
	}

	/**
	 * Extracts the tool calls vector from an L3 result.
	 */
	@SuppressWarnings("unchecked")
	protected static AVector<ACell> getToolCalls(ACell l3Result) {
		ACell tc = RT.getIn(l3Result, K_TOOL_CALLS);
		return (tc instanceof AVector) ? (AVector<ACell>) tc : Vectors.empty();
	}

	/** True when the provider says the assistant response stopped at its output bound. */
	static boolean isLengthLimited(ACell assistant) {
		AString reason = RT.ensureString(RT.getIn(assistant, K_FINISH_REASON));
		return reason != null && FINISH_LENGTH.toString().equalsIgnoreCase(reason.toString());
	}

	/** Persisted diagnostic that changes the retry prompt without retaining partial output. */
	static AMap<AString, ACell> truncationRetryTurn() {
		return Maps.of(
			K_ROLE, ROLE_SYSTEM,
			K_CONTENT, Strings.create(TRUNCATION_RETRY_MESSAGE),
			Agent.K_SOURCE, Agent.SOURCE_TRANSITION);
	}

	// ========== Tool dispatch ==========

	/**
	 * Dispatches a tool call to the operation the palette routes it to, after
	 * the host's tool guards ({@link FrameTools#dispatch}). The operation
	 * enforces capabilities itself, under the agent's grant scope on
	 * {@code ctx}.
	 *
	 * @param toolName the tool name as returned by the LLM
	 * @param input the tool call arguments
	 * @param operation the route the palette binds the name to
	 * @param ctx request context for the tool dispatch — carries the agent's
	 *        grant scope ({@link RequestContext#getCaps()})
	 * @param timeoutMs per-tool-call wall-clock budget; a call that outruns it
	 *        gives a result saying so, naming the job it runs as (a sessioned
	 *        call's outcome reaches the session when it ends), so the agent
	 *        loop can continue
	 * @param record whether the call's job is recorded from the start
	 *        ({@link #resolveRecordToolCalls})
	 * @return tool result (ACell)
	 */
	protected ACell dispatchTool(String toolName, ACell input,
			AString operation, RequestContext ctx, long timeoutMs, boolean record) {
		// Capability enforcement happens at the operation's own enforcement point
		// under the agent's grant scope carried on ctx — no name-keyed gate here.
		// The host's guards come first: a call they refuse never runs.
		String refused = guard(toolName, operation, input, ctx, timeoutMs);
		if (refused != null) return Strings.create("Error: " + refused);
		return invokeOperation(operation, null, input, ctx, timeoutMs, record);
	}

	/** A harness tool of this runtime, offered here, named through {@code invoke_tool}. */
	static final String CALL_HARNESS_DIRECTLY = "'%s' is a harness tool; call it directly, not through invoke_tool";
	/** A harness tool of this runtime that the frame is not offered. */
	static final String HARNESS_NOT_OFFERED = "'%s' is not among the tools offered here";

	/**
	 * Dispatches a tool name the active palette binds to no route (#643). The
	 * name is either an operation reference, dispatched as one, or nothing this
	 * frame can call: then nothing runs, and the model is told why and, when
	 * {@code surface} shows it for certain, how to make the tool callable
	 * ({@link HarnessTools#unboundTool}).
	 *
	 * @param surface what the frame can call and acquire
	 */
	protected ACell dispatchUnbound(String toolName, ACell input, RequestContext ctx,
			HarnessTools.ToolSurface surface, long timeoutMs, boolean record) {
		// This runtime runs its own harness tools by name where they are
		// offered, so an offered one arriving here came through invoke_tool.
		if (harnessToolNames().contains(toolName)) {
			String reason = surface.callable().contains(toolName) ? CALL_HARNESS_DIRECTLY : HARNESS_NOT_OFFERED;
			return Strings.create("Error: " + String.format(reason, toolName));
		}
		// Another runtime's harness tool exists in no catalog: name the actual
		// reason rather than a resolution miss (#143).
		String provider = HarnessNames.PROVIDERS.get(toolName);
		if (provider != null) {
			return Strings.create("Error: '" + toolName + "' is a " + provider
				+ " harness tool — not available under this agent's runtime (" + getName() + ")");
		}

		AString named = Strings.create(toolName);
		Operation op;
		try {
			op = Operation.from(engine.resolveAsset(named, ctx));
		} catch (Exception e) {
			return Strings.create("Error: " + toolFailure(e, toolName, FaultException.VENUE));
		}
		if (op == null) return Strings.create("Error: " + HarnessTools.unboundTool(toolName, surface));
		String refused = guard(toolName, named, input, ctx, timeoutMs);
		if (refused != null) return Strings.create("Error: " + refused);
		return invokeOperation(named, op, input, ctx, timeoutMs, record);
	}

	/** This runtime's own harness tool names, which its cycle intercepts. */
	protected abstract java.util.Set<String> harnessToolNames();

	/** The host's tool guards on this call: null to run it, else why not. */
	private String guard(String toolName, AString operation, ACell input, RequestContext ctx, long timeoutMs) {
		ToolGuards.Call call = new ToolGuards.Call(ctx.getUserDID(), ctx.getAgentId(), ctx.getSessionId(),
			toolName, operation, input);
		return engine.toolGuards().check(call, timeoutMs);
	}

	/**
	 * Every runtime's harness pseudo-tool names → provider label, for diagnosable
	 * wrong-runtime tool failures. Lazy holder: initialised on first dispatch,
	 * avoiding subclass-static references during this class's own initialisation.
	 */
	private static final class HarnessNames {
		static final Map<String, String> PROVIDERS;
		static {
			Map<String, String> m = new java.util.HashMap<>();
			for (String n : GoalTreeAdapter.HARNESS_NAMES) m.put(n, "goaltree");
			for (String n : LLMAgentAdapter.HARNESS_TOOL_NAMES) m.merge(n, "llmagent", (a, b) -> a + ", " + b);
			PROVIDERS = Map.copyOf(m);
		}
	}

	/**
	 * The union of every runtime's harness pseudo-tool names (goaltree +
	 * llmagent, e.g. {@code subgoal}, {@code complete}, {@code context_load}).
	 * These are bare names the adapter resolves itself, not operation paths, so a
	 * config {@code tools} list may legitimately contain them — callers that
	 * validate tool-operation resolution skip these.
	 */
	public static java.util.Set<String> allHarnessToolNames() {
		return HarnessNames.PROVIDERS.keySet();
	}

	/**
	 * The failure text if a tool result is a failure, else null. Every tool
	 * failure shape — capability denial, timeout, op error, malformed
	 * arguments — funnels through the {@code "Error: …"} string convention
	 * (see {@link #invokeOperation} and the loops' argument-parse guards),
	 * so this single predicate identifies them all.
	 */
	protected static String toolFailureMessage(ACell result) {
		if (result instanceof AString s) {
			String str = s.toString();
			if (str.startsWith("Error:")) return str;
		}
		return null;
	}

	/**
	 * Invokes an operation with a per-call timeout, normally via the no-Job
	 * internal dispatch path. Sessioned {@code hitl:request} is the deliberate
	 * exception: it returns its durable Job handle immediately and re-enters the
	 * session on resolution. {@code invokeInternal} enforces the agent's grant
	 * scope carried by {@code ctx}. Times out via
	 * {@link java.util.concurrent.CompletableFuture#get(long, TimeUnit)} so a
	 * stuck downstream op cannot hang the agent loop forever. Inside a cycle
	 * with a live tap, the progress the operation publishes while it runs is
	 * announced against the tool call that invoked it. A stop of the turn, or of
	 * this call alone, cancels the operation ({@link RunningOperation}).
	 *
	 * @param resolved the definition resolved for an unbound, caller-selected
	 *        reference, or null for a bound tool route
	 * @param record whether the call's job is recorded from the start
	 */
	private ACell invokeOperation(AString operation, Operation resolved, ACell input,
			RequestContext ctx, long timeoutMs, boolean record) {
		// Internal dispatch preserves types exactly — no coercion here. Tool
		// arguments were already normalised once at the LLM wire boundary
		// (parseToolArguments); a wrong-shaped input is the caller's error and
		// surfaces from the op's own validation (#89).
		ToolCycleEngine.ProgressRelay relay = ToolCycleEngine.relayForRunningCall();
		// The call being dispatched, which a stop reaches from before it is
		// announced, or a call the harness makes for itself, which ends with its turn
		RunningOperation dispatching = ToolCycleEngine.runningOperation();
		RunningOperation running = (dispatching != null) ? dispatching : new RunningOperation();
		Cancellation cancellation = ctx.getCancellation();
		try (Cancellation.Registration stoppable = (cancellation == null || dispatching != null) ? null
				: cancellation.onCancel(null, running::stop)) {
			if (running.stopped() != null) return toolStopped(operation, running.stopped());
			// HITL is naturally longer-lived than a model turn. Its operation
			// already owns a durable Job, so a sessioned agent receives that handle
			// immediately; HITLAdapter delivers the eventual outcome back to this
			// session. Direct/API callers retain the ordinary parked-Job contract.
			if ("v/ops/hitl/request".equals(operation.toString())
					&& ctx.getAgentId() != null && ctx.getSessionId() != null) {
				Job job = (resolved == null)
					? engine.jobs().callOperation(operation.toString(), input, ctx)
					: engine.jobs().invokeOperation(operation, resolved, input, ctx);
				String error = job.getErrorMessage();
				if (error != null) return Strings.create("Error: " + error);
				AMap<AString, ACell> receipt = Maps.of(
					Fields.ID, job.getID(),
					Fields.STATUS, job.getStatus());
				AString title = RT.ensureString(RT.getIn(input, Fields.TITLE));
				if (title != null) receipt = receipt.assoc(Fields.TITLE, title);
				return receipt;
			}
			java.util.function.Consumer<Job> watch = job -> {
				running.started(job, engine.jobs());
				if (relay != null) relay.watch(job);
			};
			CompletableFuture<ACell> call = (resolved != null)
				? engine.jobs().invokeReference(operation, resolved, input, ctx, watch, record)
				: engine.jobs().invokeInternal(operation, input, ctx, watch, record);
			ACell result = call.get(timeoutMs, TimeUnit.MILLISECONDS);
			return (result != null) ? result : Maps.empty();
		} catch (TimeoutException e) {
			return stillRunning(operation, running.job(), ctx, timeoutMs);
		} catch (InterruptedException e) {
			return toolInterrupted();
		} catch (Exception e) {
			if (running.stopped() != null) return toolStopped(operation, running.stopped());
			return Strings.create("Error: " + toolFailure(e, operation.toString(), FaultException.VENUE));
		} finally {
			if (relay != null) relay.close();
		}
	}

	/** The result of a tool call that was stopped alone: the operation, then the reason if one was given. */
	public static final String TOOL_STOPPED = "Error: %s was stopped on request%s. "
		+ "Do not call it again unless you are asked to.";

	static AString toolStopped(AString operation, Cancellation.Stop stop) {
		String reason = stop.reason();
		return Strings.create(TOOL_STOPPED.formatted(operation,
			(reason == null || reason.isBlank()) ? "" : ": " + reason.strip()));
	}

	/**
	 * Resolves the tool-call iteration limit for a transition: the agent's
	 * {@code config.maxToolIterations} when valid ({@code >= 1}), else the
	 * venue default ({@code maxToolIterations} in venue config, 30 unset).
	 * A backstop against runaway loops, not a work quota — operators size it
	 * to the venue's spend tolerance, agents doing legitimately long tool
	 * sequences raise their own.
	 */
	public int resolveMaxToolIterations(AMap<AString, ACell> config) {
		ACell v = (config != null) ? config.get(K_MAX_TOOL_ITERATIONS) : null;
		if (v instanceof CVMLong l && l.longValue() >= 1) {
			return (int) Math.min(l.longValue(), Integer.MAX_VALUE);
		}
		return engine.config().getMaxToolIterations();
	}

	/**
	 * Exchanges an agent's compaction keeps after its summary: its
	 * {@code config.compactKeep} ({@code >= 0}, validated when the config is
	 * set), else {@link GoalTreeContext#DEFAULT_COMPACT_KEEP}.
	 */
	public static int resolveCompactKeep(AMap<AString, ACell> config) {
		ACell v = (config != null) ? config.get(K_COMPACT_KEEP) : null;
		if (v instanceof CVMLong l && l.longValue() >= 0) {
			return (int) Math.min(l.longValue(), Integer.MAX_VALUE);
		}
		return GoalTreeContext.DEFAULT_COMPACT_KEEP;
	}

	/**
	 * Whether an agent's tool calls are recorded from the start: its
	 * {@code config.recordToolCalls} when a boolean, else the venue's
	 * {@code recordToolCalls} (false unset). An unrecorded call is recorded
	 * only if it outlasts its time limit ({@link covia.venue.JobManager#mirror}).
	 */
	public boolean resolveRecordToolCalls(AMap<AString, ACell> config) {
		ACell v = (config != null) ? config.get(K_RECORD_TOOL_CALLS) : null;
		if (v instanceof CVMBool b) return b.booleanValue();
		return engine.config().isRecordToolCalls();
	}

	/**
	 * Resolves the per-tool-call timeout from the agent's merged config.
	 * Accepts an integer number of milliseconds; falls back to the default
	 * if absent, not an integer, or below the 1s minimum.
	 */
	public static long resolveToolCallTimeoutMs(AMap<AString, ACell> config) {
		ACell v = (config != null) ? config.get(K_TOOL_CALL_TIMEOUT_MS) : null;
		if (v instanceof CVMLong l) {
			long ms = l.longValue();
			if (ms >= 1000) return ms;
		}
		return DEFAULT_TOOL_CALL_TIMEOUT_MS;
	}

	/**
	 * Resolves how long a model call may be silent from the agent's merged config.
	 * Accepts CVMLong (ms) with a 1s minimum; falls back to
	 * {@link #DEFAULT_LLM_TIMEOUT_MS} if absent, non-numeric, or below it.
	 */
	public static long resolveLlmTimeoutMs(AMap<AString, ACell> config) {
		ACell v = (config != null) ? config.get(K_LLM_TIMEOUT_MS) : null;
		if (v instanceof CVMLong l) {
			long ms = l.longValue();
			if (ms >= 1000) return ms;
		}
		return DEFAULT_LLM_TIMEOUT_MS;
	}

	/** What failed, when a tool call reports a fault in the code handling it: the tool's name follows. */
	public static final String TOOL = "Tool %s";

	/**
	 * Explains a failed tool call to the model. A failure already reported
	 * passes as it is: an expected failure's reason, or the fault an operation
	 * reported where it happened. Anything else is a fault in the code handling
	 * the call, reported here as the tool's failure in {@code owner}'s code
	 * ({@link FaultException#within}): logged at ERROR, named only by its type.
	 * The text is whole, as the history stores it; {@link ConversationRenderer}
	 * decides how much of it the model is shown.
	 *
	 * @param owner whose code handled the call: {@link FaultException#VENUE} for
	 *        the venue's tool dispatch, or the adapter running the agent
	 */
	public static String toolFailure(Throwable failure, String toolName, String owner) {
		return FaultException.within(TOOL.formatted(toolName), owner, failure).getMessage();
	}

	/** The result of a tool call whose operation outran its budget. */
	static AString toolTimeout(long timeoutMs) {
		return Strings.create("Error: tool call timed out after " + timeoutMs + "ms");
	}

	/** The result of a sessioned tool call still running at its time limit (#607):
	 *  the operation, the limit in milliseconds, then the job it runs as. */
	public static final String TOOL_STILL_RUNNING = "Error: %s did not complete within %dms and is still running as job %s. "
		+ "Its outcome will arrive later in this session, naming this call and that job. To inspect progress, use an advertised Job-status tool with that local id and omit venue. "
		+ "Do not call it again unless repeating it is safe.";

	/** As {@link #TOOL_STILL_RUNNING}, for a call with no session to deliver its outcome to. */
	public static final String TOOL_STILL_RUNNING_UNTRACKED = "Error: %s did not complete within %dms and is still running as job %s. "
		+ "No message will follow; use an advertised Job-status or Job-result tool with that local id and omit venue to collect its outcome. "
		+ "Do not call it again unless repeating it is safe.";

	/**
	 * Answers a tool call still running at its time limit (#607). The call is
	 * not cancelled, and the model is told the job it runs as: the call's own
	 * when it is recorded, else a mirror ({@link covia.venue.JobManager#mirror}),
	 * so the job can be looked up and outlasts a restart. A sessioned agent's
	 * call is tracked in its pending index ({@link AgentAdapter#trackCall}),
	 * with the id and tool name the model gave it: its outcome reaches the
	 * task whose cycle made the call as its next input, else the asking
	 * session, which wakes the agent, and a task its cycle leaves open
	 * meanwhile waits for it. When no job can be named, the plain timeout stands.
	 *
	 * @param call the call's Job, or null if it never had one
	 */
	AString stillRunning(AString operation, Job call, RequestContext ctx, long timeoutMs) {
		Job job;
		try {
			job = (call != null) ? engine.jobs().mirror(call) : null;
		} catch (RuntimeException e) {
			log.warn("No job recorded for {} still running past its limit: {}", operation, e.toString());
			job = null;
		}
		if (job == null) return toolTimeout(timeoutMs);
		Blob id = job.getID();
		AString agentId = ctx.getAgentId();
		Blob sessionId = ctx.getSessionId();
		AgentAdapter agents = engine.getAdapter("agent") instanceof AgentAdapter a ? a : null;
		if (agentId == null || sessionId == null || agents == null) {
			return Strings.create(String.format(TOOL_STILL_RUNNING_UNTRACKED, operation, timeoutMs, id));
		}
		try {
			agents.trackCall(ctx.getUserDID(), agentId, sessionId, ctx.getTaskId(), job, ToolCycleEngine.runningCall(), ctx.getClaim());
		} catch (RuntimeException e) {
			// Untracked, nothing will follow: say so rather than promise a message
			log.error("Tool call job {} not tracked for agent {}", id, agentId, e);
			return Strings.create(String.format(TOOL_STILL_RUNNING_UNTRACKED, operation, timeoutMs, id));
		}
		return Strings.create(String.format(TOOL_STILL_RUNNING, operation, timeoutMs, id));
	}

	/** The result of a tool call abandoned because its cycle was interrupted;
	 *  the thread's interrupt status is restored for the cycle to observe. */
	static AString toolInterrupted() {
		Thread.currentThread().interrupt();
		return Strings.create("Error: tool call interrupted — the agent cycle is stopping");
	}

	// ========== Tool result message construction ==========

	/**
	 * Creates a tool result message in the Level 3 message format.
	 *
	 * <p>This is the canonical agent turn, and may be persisted under the
	 * session's {@code g/...} state. Keep collection results as their original
	 * Convex value in {@code structuredContent}; provider adapters that require
	 * textual tool results are responsible for rendering a temporary wire copy.
	 * That boundary is deliberately provider-specific so durable agent state
	 * does not silently lose types.</p>
	 */
	protected static AMap<AString, ACell> toolResultMessage(
			AString toolCallId, String toolName, ACell result) {
		AMap<AString, ACell> msg = Maps.of(
			K_ROLE, ROLE_TOOL,
			K_ID, toolCallId,
			K_NAME, Strings.create(toolName));
		// Preserve failure semantics separately from display text. Anthropic maps
		// this to tool_result.is_error; other providers may safely ignore it.
		boolean isError = (result instanceof AString s
				&& s.toString().startsWith("Error:"))
			|| (result instanceof AMap<?, ?>
				&& CVMBool.TRUE.equals(RT.getIn(result, K_IS_ERROR)));
		if (isError) msg = msg.assoc(K_IS_ERROR, CVMBool.TRUE);
		if (result instanceof AMap || result instanceof AVector) {
			return msg.assoc(K_STRUCTURED_CONTENT, result);
		}
		AString content = RT.ensureString(result);
		return msg.assoc(K_CONTENT,
			(content != null) ? content : Strings.create(result.toString()));
	}

	// ========== Tool-call argument parsing ==========

	/**
	 * Accepts canonical structured tool-call {@code arguments}, plus JSON text
	 * from OpenAI-style provider boundaries and legacy conversation history.
	 * Parsing is deliberately generous: absent/empty → empty map; structured
	 * values pass through; a JSON string is parsed; a double-encoded object
	 * gets one more pass. Outright garbage, and any value that is not an object,
	 * <b>throws</b> — callers turn that into a structured tool error the LLM
	 * sees and can correct on its next turn, never a silent
	 * {@code Maps.empty()} substitution.
	 *
	 * <p>This is the ONE place tolerant parsing is allowed. Everything
	 * downstream is internal dispatch and must preserve types exactly — no
	 * re-parsing, no coercion (#89).</p>
	 *
	 * @param rawArguments the {@code arguments} cell from an LLM tool call
	 * @return the parsed arguments value
	 * @throws InvalidInputException if the arguments are not a JSON object
	 */
	public static ACell parseToolArguments(ACell rawArguments) {
		try {
			return ToolCallArguments.parseObject(rawArguments);
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(e.getMessage(), e);
		}
	}

	// ========== Config helpers ==========

	/**
	 * Copies config fields into a target map if they are present in the source.
	 */
	protected static AMap<AString, ACell> copyIfPresent(
			AMap<AString, ACell> source, AMap<AString, ACell> target, AString... keys) {
		if (source == null) return target;
		for (AString key : keys) {
			ACell val = source.get(key);
			if (val != null) target = target.assoc(key, val);
		}
		return target;
	}
}
