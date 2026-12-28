package covia.adapter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.util.JSON;
import covia.grid.Asset;
import covia.grid.Attribution;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Cells;
import convex.core.data.Index;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.json.schema.JsonSchema;
import convex.core.util.Utils;
import covia.adapter.agent.AbstractLLMAdapter;
import covia.adapter.agent.CannotContinueException;
import covia.adapter.agent.ConversationHistory;
import covia.adapter.agent.ConversationRenderer;
import covia.adapter.agent.GoalTreeContext;
import covia.adapter.agent.ModelUnusableException;
import covia.adapter.agent.ToolPalette;
import covia.adapter.agent.ContextInspectable;
import covia.adapter.agent.CycleRecord;
import covia.adapter.agent.Declined;
import covia.adapter.agent.Skills;
import covia.adapter.agent.ContextLoader;
import covia.adapter.agent.Loads;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConflictException;
import covia.exception.CoviaException;
import covia.exception.InvalidInputException;
import covia.exception.InvalidStateException;
import covia.exception.JobFailedException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.adapter.agent.ExternalAgents;
import covia.grid.HexId;
import covia.grid.Job;
import covia.grid.Principals;
import covia.grid.Status;
import covia.lattice.CapabilityChecker;
import covia.venue.AccessControl;
import covia.venue.Admission;
import covia.venue.Agent;
import covia.venue.AgentAddress;
import covia.venue.Session;
import covia.venue.SettingsChange;
import covia.venue.StoreAttempts;
import covia.venue.Task;
import covia.venue.AgentEvents;
import covia.venue.Cancellation;
import covia.api.Abilities;
import covia.venue.Engine;
import covia.venue.Ids;
import covia.venue.JobManager;
import covia.venue.Models;
import covia.venue.RequestContext;
import covia.venue.Scheduler;
import covia.venue.User;
import covia.venue.VenueJob;
import covia.venue.VenueState;
import covia.venue.Users;
import covia.venue.api.CardSkills;

/**
 * Adapter for agent lifecycle management.
 *
 * <p><b>Run-loop concurrency model.</b> One virtual thread per agent at any
 * time. Launch is serialised by an atomic CAS on {@link #runningLoops}: the
 * first {@code wakeAgent} caller that finds an empty slot installs a
 * completion future and starts the loop; subsequent concurrent wakes see the
 * live slot and return that future unchanged. The running loop drains work
 * from the lattice ({@code session.pending}, {@code tasks}) on each
 * iteration — wakes that arrive during a cycle write to the lattice and are
 * picked up by {@code hasWork()} at the top of the next iteration, not via
 * thread signalling.</p>
 *
 * <p>Transitions are invoked with a blocking {@code .join()} on the virtual
 * thread — cheap (vthreads park without consuming an OS thread), no yield
 * plumbing needed. Long-running ordinary ops (HTTP, slow LLM) simply park the
 * vthread until the future completes; sessioned HITL returns a durable handle
 * and later re-enters through the inbox. Self-chat and async resume
 * work without races because work arrives on the lattice and is naturally
 * drained by the same loop.</p>
 *
 * <p>{@code RUNNING} is persisted for lattice/remote observability, but the
 * live launcher slot remains authoritative for concurrency and mutation
 * safety. Startup clears stale RUNNING markers before scheduling work.</p>
 */
public class AgentAdapter extends AAdapter {
	private ExternalAgents externalAgents() {
		return new ExternalAgents(engine, externalChildren);
	}

	/** The backend job serving each running external turn, by the job asking. */
	private final ConcurrentHashMap<Blob, Job> externalChildren = new ConcurrentHashMap<>();

	/** The stop signal of each running query or summary transition, by its job. */
	private final ConcurrentHashMap<Blob, Cancellation> queryCancellations
		= new ConcurrentHashMap<>();

	private void requireNative(Agent agent, String operation) {
		if (externalAgents().isExternal(agent))
			throw new UnsupportedException(ExternalAgents.UNSUPPORTED + operation);
	}

	private boolean externalTurn(Job job, RequestContext ctx, AgentTarget target,
			Agent agent, String operation, ACell input) {
		if (!externalAgents().isExternal(agent)) return false;
		SessionSpec session = resolveSessionForChat(job, input, ctx, target);
		if (session != null) job.start(() -> externalAgents().start(job, ctx,
			target.ownerDID(), target.agentId(), target.address(), agent, operation,
			input, session.id(), session.supplied()));
		return true;
	}


	private static final Logger log = LoggerFactory.getLogger(AgentAdapter.class);

	/** Input on agent_request and agent_chat: the settings a session is created with ({@link Session#SETTINGS}). */
	public static final AString K_SESSION_CONFIG = Strings.intern("sessionConfig");
	/** Refusal of what only a new session takes, given for one that exists. */
	public static final String MINT_ON_EXISTING =
		"loads and sessionConfig can only be passed when a session is created — this session already exists; change its settings with agent:updateSession";
	public static final String QUERY_MESSAGE_REQUIRED = "message is required";
	public static final String QUERY_INVALID_SESSION = "Invalid sessionId format";
	public static final String QUERY_UNKNOWN_SESSION = "Unknown sessionId";
	/** Optional agent-adapter code: a supplied session does not exist. */
	public static final String UNKNOWN_SESSION_CODE = "agent:unknown-session";
	/** Refusal of a model setting on a session of an external agent, whose backend chooses its own model. */
	public static final String EXTERNAL_MODEL_SETTING =
		"Agent %s is external: its backend chooses its model, so a session of it cannot set one";
	public static final String SUSPENDED_CODE = "agent:suspended";
	public static final String SUSPEND_REASON_INVALID = "Suspension reason must be a string";
	public static final String SUSPEND_AGENT_GONE = "Agent was removed or terminated before suspension";
	/** A session with this many messages waiting takes no more from an adapter until its agent has read some. */
	public static final int MAX_SESSION_WAITING = 50;
	public static final String SESSION_FULL = "The session has %d messages waiting, so this one was not added";
	public static final String TRANSITION_CANCELLED = "Transition cancelled";
	/** Why an agent operation refused input missing a field it needs: the field named. */
	public static final String REQUIRED_FIELD = "%s is required";
	/** Why {@code agent:request} refused an agent that takes no tasks ({@link #acceptsTasks}): the agent named. */
	public static final String TASKS_NOT_ACCEPTED = "Agent %s does not take tasks: its config does not set acceptTasks";
	/** Refusal of a request whose {@code outputPath} is in the request's own scratch, which goes when the request ends. */
	public static final String OUTPUT_PATH_OWN_SCRATCH =
		"outputPath names this request's own scratch (t/), which ends with the request, so nothing could read the result there";
	/** Why an agent config refused its limit on rounds of tool calls: the value's type. */
	public static final String MAX_TOOL_ITERATIONS_INVALID = "config.maxToolIterations must be a whole number, 1 or more; got %s";
	/** Why an agent config or a compaction refused its number of exchanges to keep: the field, the value's type. */
	public static final String COMPACT_KEEP_INVALID = "%s must be a whole number of exchanges, 0 or more; got %s";
	/** Why {@code agent:compactSession} refuses a {@code keepLoads}; what it was given goes in. */
	public static final String COMPACT_KEEP_LOADS_INVALID = "keepLoads must be an array of load keys, each a string; got %s";
	/** Why a task failed after a cycle that neither resolved it nor left anything to resume it. */
	public static final String TASK_YIELDED_IDLE = "The agent ended its turn with no reply, without completing, "
		+ "failing or parking the task, and nothing it waits on (a person's answer, a running call or a wake time) "
		+ "would resume it; inspect the agent timeline for what it did, and re-submit if appropriate";
	/** Why a parked task failed at startup: what it waited on ran only in memory. */
	public static final String TASK_WAIT_LOST = "The venue restarted while the task waited on a call that "
		+ "had passed its time limit, so its result was lost; re-submit if appropriate";
	/** Why a parked task failed: the outcome of the call it waited on had no session to go to. */
	public static final String TASK_OUTCOME_UNDELIVERED = "The task waited on a call whose outcome could not "
		+ "be delivered, because its session no longer exists; re-submit if appropriate";
	public static final String SUSPENDED_REFUSAL = "Agent '%s' is suspended%s; %s";
	public static final String SUSPENDED_RESUME_ADVICE = "fix the cause, then use agent:resume";
	public static final String SUSPENDED_ASK_ADVICE = "ask whoever stopped the agent before using agent:resume";
	/** The progress of a Job waiting on a suspended agent: its id, then {@code ": <cause>"} or nothing. */
	public static final String SUSPENDED_WAITING = "Agent '%s' is suspended%s; this waits until the agent is resumed";
	/** How a cycle's error begins when its transition failed; the reason follows. */
	public static final String TRANSITION_FAILED = "Transition failed: ";
	/** A task id that is not hex: the id follows. */
	public static final String INVALID_TASK_ID = "Invalid taskId format: ";
	/** A stopped cycle tried to resolve its task (AGENT_LOOP.md §2.5.1): the task id. */
	public static final String CYCLE_STOPPED = "Task %s was not resolved: the cycle working on it was stopped";
	public static final String CHAT_UNKNOWN_SESSION = "Unknown sessionId: %s — omit sessionId to start a new session";
	public static final String CONTEXT_UNKNOWN_SESSION = "Unknown session: %s";
	/** A task the agent does not hold: the task id follows. */
	public static final String TASK_NOT_FOUND = "Task not found: ";
	/** A message to a task that has gone or takes no more messages: the task id follows. */
	public static final String TASK_CLOSED = "Task not found or no longer accepts messages: ";
	/** A session id that is not hex: the id follows. */
	public static final String INVALID_SESSION_ID = "Invalid sessionId format: ";
	/** An optional field that is not text; names the field. */
	public static final String NOT_TEXT = "%s must be a string";
	/** A session the agent does not hold: the session id follows. */
	public static final String SESSION_NOT_FOUND = "Session not found: ";
	/** A strict task with no schema to check its result against: the task id follows. */
	public static final String STRICT_NO_SCHEMA = "Strict task has no response schema: ";
	public static final String QUERY_NO_OPERATION = "Agent has no transition operation configured";
	public static final String QUERY_NO_RESPONSE = "Agent query produced no response";
	public static final String QUERY_PENDING_TOOL =
		"Error: this tool call had no result when the query snapshot was taken; its effects may still be in progress.";
	public static final String SUMMARISE_SESSION_REQUIRED = "sessionId is required for summarise";
	public static final String SUMMARISE_INVALID_INSTRUCTION = "operation.instruction must be a non-blank string";
	public static final String SUMMARISE_UNAVAILABLE =
		"Session was deleted or replaced, or the agent stopped before the summary could be saved";
	public static final String DEFAULT_SUMMARISE_INSTRUCTION =
		"Summarise this conversation concisely, preserving the key facts, decisions, outstanding questions and next actions. "
		+ "Use only the conversation and context already provided; return the summary itself.";

	/** Refuses a session listing or history read that names no agent, outside an agent. */
	static final String SESSION_TARGET_REQUIRED = "agentId is required outside an agent execution context";
	/** Refuses a history position that is not a whole number from 0; names the field. */
	static final String HISTORY_POSITION_INVALID = "%s must be a position in the history: a whole number from 0";
	/** Refuses a history range running backwards. */
	static final String HISTORY_RANGE_INVALID = "end must not be before start";

	private static final AString K_START = Strings.intern("start");
	private static final AString K_END   = Strings.intern("end");
	private static final AString K_SOURCE_ID        = Strings.intern("sourceId");
	private static final AString K_INCLUDE_TIMELINE = Strings.intern("includeTimeline");
	private static final AString K_INCLUDE_STEPS = Strings.intern("includeSteps");
	private static final AString K_INSTRUCTION = Strings.intern("instruction");
	private static final AString K_FORKED_FROM      = Strings.intern("forkedFrom");
	private static final AString K_AGENT_IDS        = Strings.intern("agentIds");
	private static final AString K_AGENTS           = Strings.intern("agents");
	/** The collection {@code agent:list} reads: the caller's agents. */
	private static final AString AGENT_RECORDS      = Strings.intern("g/");
	private static final AString K_SYSTEM_PROMPT    = Strings.intern("systemPrompt");
	private static final AString K_LLM_OPERATION    = Models.K_LLM_OPERATION;
	private static final AString K_MODEL            = Models.K_MODEL;
	private static final AString K_SKILLS           = Skills.K_SKILLS;
	private static final AString K_SKILLSETS        = Skills.K_SKILLSETS;
	private static final AString K_SKILLSET         = Strings.intern("skillset");
	private static final AString K_IMPORTED_SKILLS  = Strings.intern("importedSkills");
	private static final AString DEFAULT_SKILLSET   = Strings.intern("w/skills");
	private static final AString K_TOOLS            = Strings.intern("tools");
	private static final AString K_DEFAULT_TOOLS    = Strings.intern("defaultTools");
	private static final AString K_ACCEPT_TASKS     = Strings.intern("acceptTasks");
	private static final AString K_CAPS             = Strings.intern("caps");
	private static final AString K_CONTEXT          = Strings.intern("context");
	private static final AString K_OUTPUTS          = Strings.intern("outputs");
	private static final AString K_RESPONSE_FORMAT  = Strings.intern("responseFormat");
	private static final AString K_API_KEY          = Strings.intern("apiKey");
	private static final AString K_AGENT_FACET      = Strings.intern("agent");
	private static final AString K_SESSIONS         = Strings.intern("sessions");
	private static final AString K_FOUND            = Strings.intern("found");
	private static final AString K_COUNT            = Strings.intern("count");
	private static final AString K_TURN_COUNT       = Strings.intern("turnCount");
	private static final AString K_KEEP             = Strings.intern("keep");
	private static final AString K_KEEP_LOADS       = Strings.intern("keepLoads");
	private static final AString K_DROPPED_LOADS    = Strings.intern("droppedLoads");
	private static final AString K_KEPT_EXCHANGES   = Strings.intern("keptExchanges");
	private static final AString K_MAX_TURNS        = Strings.intern("maxTurns");
	private static final AString K_MAX_CHARS        = Strings.intern("maxChars");
	private static final AString K_ARCHIVE_DEPTH    = Strings.intern("archiveDepth");
	private static final AString K_TRUNCATED        = Strings.intern("truncated");
	private static final AString K_CURRENT          = Strings.intern("current");
	private static final AString K_SKIP             = Strings.intern("skip");
	private static final AString K_OLDER            = Strings.intern("older");
	private static final AString K_FROM_TURN        = Strings.intern("from");
	private static final AString K_TO_TURN          = Strings.intern("to");
	private static final AString K_NEXT             = Strings.intern("next");
	private static final AString K_ENTRIES          = Strings.intern("entries");
	private static final AString K_META            = Strings.intern("meta");
	private static final AString K_TITLE            = Strings.intern("title");
	private static final AString K_CREATED          = Strings.intern("created");
	private static final AString K_RUNNING          = Strings.intern("running");
	private static final int MAX_CONFIG_LAYER_DEPTH = 32;
	private static final AString DEFAULT_AGENT_TEMPLATE = Strings.intern("v/agents/templates/skilled");

	/** Maximum run loop iterations before forced exit (safety net) */
	private static final int MAX_LOOP_ITERATIONS = 20;
	/** Administrative shutdown must never wait forever on a wedged run loop. */
	static final long HALT_TIMEOUT_MS = 5_000;

	/**
	 * Per-agent launcher slot. Presence of a non-done entry means a virtual
	 * thread is currently running the agent's loop; the value is that
	 * thread's completion future (callers of {@code wakeAgent} that are
	 * waiting can join on it). {@link ConcurrentHashMap#compute} provides the
	 * atomic "install if absent or done" primitive that serialises launch
	 * without any lock.
	 */
	private final ConcurrentHashMap<AgentKey, CompletableFuture<ACell>> runningLoops
		= new ConcurrentHashMap<>();

	/**
	 * Why a running cycle is stopped.
	 *
	 * @param reason what its timeline entry and the callers it was answering
	 *        are told, or null when no reason was given
	 * @param turnOnly whether the turn alone is stopped, so that whoever asked
	 *        for it is told it was cancelled; false when its agent is stopped
	 */
	private record CycleStop(String reason, boolean turnOnly) {}

	/**
	 * The cycle an agent is running, registered before it begins, so a stop can
	 * end what it is doing (AGENT_LOOP.md §2.5.1). A stop is first requested,
	 * then the cycle's claim revoked, which is what stops its writes, then the
	 * work in hand ended ({@link #endWork}). The run loop asks for the stop as
	 * the cycle ends ({@link #finish}) and settles the cycle by it, so a stop
	 * is either in time for that or refused.
	 */
	private static final class ActiveStep {
		/** The cycle's claim. */
		final ACell claim;
		/** The session the cycle works in, or null. */
		final Blob sessionId;
		/** The task the cycle works on, or null. */
		final Blob taskId;
		/** The Job of the request or chat the cycle answers, or null when it only takes messages. */
		final Blob ask;
		final Cancellation cancellation = new Cancellation();

		private CompletableFuture<ACell> future;
		private CycleStop stop;
		private boolean finished;
		/** Calls of this cycle still running past their time limit ({@link #trackCall}). */
		private final List<Job> outlasting = new ArrayList<>();

		ActiveStep(ACell claim, Blob sessionId, Blob taskId, Blob ask) {
			this.claim = claim;
			this.sessionId = sessionId;
			this.taskId = taskId;
			this.ask = ask;
		}

		/** Asks for the cycle to stop. The first stop stands. Returns false when the cycle has already finished. */
		synchronized boolean request(CycleStop requested) {
			if (finished) return false;
			if (stop == null) stop = requested;
			return true;
		}

		synchronized boolean isStopping() { return stop != null; }

		/** The transition the cycle runs. */
		synchronized void runs(CompletableFuture<ACell> transition) { future = transition; }

		/** The cycle's transition is over: the stop to settle it by, or null, and no other is taken. */
		synchronized CycleStop finish() {
			finished = true;
			return stop;
		}

		/** Notes a call that outlasts its time limit; false when the turn is stopped, so the call must be too. */
		synchronized boolean outlasts(Job call) {
			if (stop != null && stop.turnOnly()) return false;
			outlasting.add(call);
			return true;
		}

		synchronized List<Job> outlasting() { return List.copyOf(outlasting); }

		/** Ends the model or tool call the cycle is waiting on, then frees the run loop's wait for the transition. */
		void endWork() {
			String reason;
			CompletableFuture<ACell> transition;
			synchronized (this) {
				reason = (stop == null) ? null : stop.reason();
				transition = future;
			}
			cancellation.cancel(reason);
			if (transition != null) transition.cancel(true);
		}
	}

	/** The running cycle of each agent ({@link ActiveStep}). */
	private final ConcurrentHashMap<AgentKey, ActiveStep> activeSteps = new ConcurrentHashMap<>();

	/**
	 * Resolved tasks whose request is settled after its handback commits,
	 * because the write to its {@code outputPath} cannot join the transaction:
	 * the path is another venue's, or a view's ({@link Handback}). A merge
	 * passes them over while the write is in flight. Empty after a restart,
	 * when reconciliation hands them back again.
	 */
	private final java.util.Set<Blob> handbacksInFlight = ConcurrentHashMap.newKeySet();

	/**
	 * The live contexts of requests that name an {@code outputPath}, keyed by
	 * the request Job (= task) ID: the request completes by writing there as it
	 * arrived, with its raw UCANs, including one held only in memory. After a
	 * restart the write takes the caller context the request Job keeps instead
	 * ({@link covia.venue.JobManager#callerContext}); nothing of it is on the
	 * worker's task.
	 */
	private final ConcurrentHashMap<Blob, RequestContext> outputContexts
		= new ConcurrentHashMap<>();

	/** Trusted host policies may only remove sessions from the self-history
	 * projection. Policies compose by intersection and exceptions fail closed. */
	private final CopyOnWriteArrayList<SessionVisibilityPolicy> sessionVisibilityPolicies
		= new CopyOnWriteArrayList<>();

	@FunctionalInterface
	public interface SessionVisibilityPolicy {
		boolean isVisible(SessionVisibilityContext session);
	}

	public record SessionVisibilityContext(RequestContext request, AString ownerDID,
			AString agentId, Blob sessionId, AMap<AString, ACell> session) {}

	@FunctionalInterface
	public interface SessionVisibilityRegistration extends AutoCloseable {
		@Override void close();
	}

	/** Registers a venue-host policy veto for agent-facing past-session reads. */
	public SessionVisibilityRegistration registerSessionVisibilityPolicy(
			SessionVisibilityPolicy policy) {
		Objects.requireNonNull(policy, "policy");
		sessionVisibilityPolicies.add(policy);
		return () -> sessionVisibilityPolicies.remove(policy);
	}

	/**
	 * Per-agent in-flight chat Jobs keyed by session ID. An entry reserves
	 * a chat awaiting a reply on a session, keyed by the chat's own Job id, so a
	 * session may hold several at once — chats are not serialised. A cycle takes
	 * at most one (its Job STARTED) and its reply completes that one; one still
	 * queued stays PENDING until a cycle of its own takes it (§5.5.2). The
	 * map is released per waiter when the run loop completes or fails its Job,
	 * when the caller cancels it (a cancel hook in {@link #handleChat}), on
	 * {@code deleteSession}, or when {@link #failAllPendingForAgent} sweeps a
	 * deleted agent. Keeping it in memory (not on the lattice) lets
	 * {@code Job.isFinished()} be the truth — the durable record of an awaiting
	 * chat is its envelope in {@code session.pending} and its Job, registered
	 * again on restart by {@link #recoverJob}, not this map.
	 */
	private final ConcurrentHashMap<AgentKey, ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>>> activeChats = new ConcurrentHashMap<>();

	/**
	 * Identity of an agent on this venue: its owner's DID plus the local agent
	 * id. The in-memory run-loop registries above key on this — never the bare
	 * {@code agentId} — because agents are per-user (stored at
	 * {@code <ownerDID>/g/<id>}), so two users' agents that share a name must
	 * not collide on a single venue (see {@code AgentAdapterTest.testUserIsolation}).
	 */
	private record AgentKey(AString owner, AString id) {}

	/** A {@code g/<id>} path after ordinary local grid-path resolution. */
	private record AgentTarget(AString ownerDID, User user, AString agentId, AString address) {
		AgentKey key() {
			return new AgentKey(ownerDID, agentId);
		}
	}

	/** The context {@code target}'s harness runs under ({@link Engine#harnessContext}). */
	private RequestContext harnessContext(AgentTarget target) {
		return engine.harnessContext(target.ownerDID(), target.agentId());
	}

	/** Refusal for a {@code controller} input that is not a DID. */
	public static final String CONTROLLER_NOT_DID = "controller must be a DID";

	/**
	 * The {@code controller} an input names, which the request must hold the
	 * authority of ({@link Engine#holdsAuthorityOf}), or null when it names
	 * none. An agent acts for its controller wherever a rule lists that
	 * controller, so naming an agent the request is not itself needs what
	 * making any other way to act as it does ({@link Engine#standInDenial}).
	 */
	private AString namedController(RequestContext ctx, ACell input) {
		ACell named = RT.getIn(input, Fields.CONTROLLER);
		if (named == null) return null;
		AString controller = engine.expandPrincipal(RT.ensureString(named));
		if (controller == null || !controller.toString().startsWith("did:")) {
			throw new InvalidInputException(CONTROLLER_NOT_DID);
		}
		if (!engine.holdsAuthorityOf(ctx, controller)) {
			throw new AuthException(Engine.CONTROLLER_NOT_HELD.formatted(controller));
		}
		String denial = engine.standInDenial(ctx, controller);
		if (denial != null) throw new AuthException(denial);
		return controller;
	}

	/**
	 * The controller of an agent {@code ctx} creates or forks: the one the input
	 * names, else the principal whose authority the request acts with
	 * ({@link Engine#actingPrincipal}). The agent's harness acts with all of
	 * its controller's authority, which no caps bound, so a request an access
	 * token or a callable narrows may make one only when it holds all of that
	 * authority ({@link Engine#holdsAuthorityOf}).
	 */
	private AString newController(RequestContext ctx, ACell input) {
		AString named = namedController(ctx, input);
		if (named != null) return named;
		AString acting = Engine.actingPrincipal(ctx);
		boolean narrowed = ctx.getCallable() != null || !ctx.getTokens().isEmpty();
		if (narrowed && !engine.holdsAuthorityOf(ctx, acting)) {
			throw new AuthException(Engine.CONTROLLER_NOT_HELD.formatted(acting));
		}
		return acting;
	}

	/**
	 * Refuses a change to {@code target} by a request that does not hold the
	 * authority of its {@code controller} ({@link Engine#holdsAuthorityOf}).
	 * Configuring an agent, or handing it on, chooses how that authority is
	 * used, so needs it whoever controls the agent. Changing only the state of
	 * an agent its owner controls needs just the {@code agent/write} its target
	 * was resolved with.
	 *
	 * @param configuring whether the change sets the agent's config or controller
	 */
	private void requireController(RequestContext ctx, AgentTarget target, AString controller, boolean configuring) {
		if (!configuring && (controller == null || controller.equals(target.ownerDID()))) return;
		AString held = (controller != null) ? controller : target.ownerDID();
		if (!engine.holdsAuthorityOf(ctx, held)) {
			throw new AuthException(Engine.NOT_CONTROLLERS.formatted(target.address(), held));
		}
	}

	/**
	 * Refuses a change of who may talk to {@code owner}'s agent, or in one of
	 * its sessions, that would lift an {@code accepts} of {@code "owner"}
	 * ({@link Admission#opens}), unless {@code ctx} is that owner in person
	 * ({@link Engine#inPersonDenial}), which a request through an access token
	 * of their own is. The policy closes the agent to all but its owner
	 * (RULES.md, "An agent's accepts"), so only its owner opens it: an agent
	 * that may reconfigure a closed agent may still not open it.
	 */
	private void requireOwnerToOpen(RequestContext ctx, AString owner, ACell before, ACell after) {
		if (!Admission.opens(before, after)) return;
		if (owner.equals(ctx.getAuthorityDID()) && engine.inPersonDenial(ctx) == null) return;
		throw new AuthException(Admission.ONLY_OWNER_OPENS.formatted(owner));
	}

	/** What a change of a session's own settings needs of {@code ctx}: what changing the agent's config does, and its owner to open what was closed. */
	private Agent.SettingsCheck settingsCheck(RequestContext ctx, AgentTarget target) {
		return (controller, before, after) -> {
			requireController(ctx, target, controller, true);
			requireOwnerToOpen(ctx, target.ownerDID(), before, after);
		};
	}

	/**
	 * Resolves an agent reference ({@link AgentAddress#parse}), relative to the
	 * user {@code ctx} acts for, and requires {@code ability} over the agent it
	 * names before creating its owner's namespace when {@code createOwner}.
	 */
	private AgentTarget resolveAgentTarget(RequestContext ctx, AString ref,
			AString ability, boolean createOwner) {
		return resolveAgentTarget(ctx, ref, ability, createOwner, null);
	}

	/**
	 * As {@link #resolveAgentTarget(RequestContext, AString, AString, boolean)},
	 * talking within {@code session} when it is not null: {@code ability} is
	 * required over the session's resource ({@link Engine#sessionResource}),
	 * which a grant or caps over the agent cover, and where the session's own
	 * {@code accepts}, when it has one, decides admission.
	 */
	private AgentTarget resolveAgentTarget(RequestContext ctx, AString ref,
			AString ability, boolean createOwner, Blob session) {
		if (ref == null || ref.isEmpty()) {
			throw new InvalidInputException("agentId is required");
		}
		if (ctx.getUserDID() == null) throw new AuthException(Engine.USER_PATH_UNAUTHENTICATED);
		AgentAddress agent = AgentAddress.parse(ctx.getUserDID(), engine.expandPath(ref));
		AString address = agent.address();
		engine.requireLocalAccess(ctx, (session != null) ? Engine.sessionResource(address, session) : address, ability);
		User user = createOwner ? engine.admitOwner(agent.owner()) : engine.getVenueState().users().user(agent.owner());
		return new AgentTarget(agent.owner(), user, agent.agentId(), address);
	}

	/** Whether this recipient can join an atomic local session handoff. */
	public boolean supportsSessionDelivery(RequestContext ctx, AString ref) {
		AgentTarget target = resolveAgentTarget(ctx, ref, Abilities.AGENT_MESSAGE, false);
		Agent agent = engine.getAgent(target.ownerDID(), target.agentId());
		return agent != null && !externalAgents().isExternal(agent);
	}

	public static final String DELIVERY_AGENT_MISSING = "Agent '%s' was not found or is terminated";
	public static final String DELIVERY_AGENT_SUSPENDED = "Agent '%s' is suspended; resume it with agent:resume";

	/** Null when the agent can take a delivered message now; otherwise why it cannot
	 * (missing, terminated, suspended, or not admitting this caller). Checking first
	 * keeps a refused delivery from minting a failed chat Job per attempt. */
	public String sessionDeliveryRefusal(RequestContext ctx, AString ref) {
		AgentTarget target;
		try {
			target = resolveAgentTarget(ctx, ref, Abilities.AGENT_MESSAGE, false);
		} catch (covia.exception.AuthException | covia.exception.InvalidInputException refused) {
			return describeFailure(refused);
		}
		Agent agent = engine.getAgent(target.ownerDID(), target.agentId());
		if (agent == null) return DELIVERY_AGENT_MISSING.formatted(target.agentId());
		if (Agent.SUSPENDED.equals(agent.getStatus())) return DELIVERY_AGENT_SUSPENDED.formatted(target.agentId());
		return null;
	}

	/**
	 * Hands a message to a local agent's session in one transaction with the
	 * caller's participant ({@link RequestContext#getSessionDelivery}), then
	 * flushes before waking the agent. Storage failures propagate to the caller;
	 * the committed state remains available for inspection.
	 *
	 * @return the chat Job when the agent took the message, whatever has become
	 *         of the Job since; null when the participant had taken it already
	 * @throws JobFailedException when the agent refused the message
	 */
	public Job deliverSession(ACell input, RequestContext ctx) {
		return finishDelivery(admitToSession(input, ctx));
	}

	/**
	 * A message committed to an agent's session, still to be flushed.
	 *
	 * @param job the chat Job, or null when the participant had taken the message already
	 */
	public record SessionAdmission(Job job, AString ownerDID, AString agentId) { }

	/**
	 * The first half of {@link #deliverSession}, for a caller that commits under
	 * a lock of its own: the transaction alone. {@link #finishDelivery} follows
	 * once the lock is released, since it waits for a flush ({@link Engine#flush}).
	 *
	 * @throws JobFailedException when the agent refused the message
	 */
	public SessionAdmission admitToSession(ACell input, RequestContext ctx) {
		Delivery delivery = new Delivery(java.util.Objects.requireNonNull(ctx.getSessionDelivery()));
		Job job = engine.jobs().callOperation("v/ops/agent/chat", input, ctx.withSessionDelivery(delivery));
		if (!delivery.taken && !delivery.duplicate) throw new JobFailedException(job);
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID, Abilities.AGENT_MESSAGE, false);
		return new SessionAdmission(delivery.taken ? job : null, target.ownerDID(), target.agentId());
	}

	/** The second half of {@link #deliverSession}: flushes, then wakes the agent. Returns the chat Job, or null for a duplicate. */
	public Job finishDelivery(SessionAdmission admission) {
		engine.flush();
		if (engine.getAgent(admission.ownerDID(), admission.agentId()) != null) wakeAgent(admission.ownerDID(), admission.agentId());
		return admission.job();
	}

	/**
	 * One session delivery's participant, which learns what became of the
	 * message. The chat handler runs within {@code invokeOperation}, on the
	 * delivering thread, and marks it once the intake transaction has committed:
	 * the participant's own yes proves nothing, since the draft it answered may
	 * be retried or discarded. Neither mark means the agent refused the message.
	 */
	private static final class Delivery implements RequestContext.SessionDelivery {
		private final RequestContext.SessionDelivery participant;
		/** The agent took the message. */
		private boolean taken;
		/** The participant had taken the message already, so the agent was not given it again. */
		private boolean duplicate;

		Delivery(RequestContext.SessionDelivery participant) { this.participant = participant; }

		@Override public boolean accept(covia.venue.VenueState draft, Blob sessionId, Blob jobId) {
			return participant.accept(draft, sessionId, jobId);
		}
	}

	private AgentTarget resolveAgentTarget(RequestContext ctx, ACell input,
			AString field, AString ability, boolean createOwner) {
		AString ref = RT.ensureString(RT.getIn(input, field));
		if (ref == null) throw new InvalidInputException(REQUIRED_FIELD.formatted(field));
		return resolveAgentTarget(ctx, ref, ability, createOwner, talkSession(ability, input));
	}

	/**
	 * The session a request to talk to an agent names, whose resource the
	 * request needs its ability over; null for any other ability, or when no
	 * well-formed {@code sessionId} is given (the operation refuses a
	 * malformed one itself).
	 */
	private static Blob talkSession(AString ability, ACell input) {
		if (!Abilities.AGENT_REQUEST.equals(ability) && !Abilities.AGENT_MESSAGE.equals(ability)) return null;
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		return (given != null) ? parseId(given) : null;
	}

	private static AMap<AString, ACell> identify(AgentTarget target, AMap<AString, ACell> result) {
		return result
			.assoc(Fields.AGENT_ID, target.agentId())
			.assoc(Fields.ADDRESS, target.address());
	}

	/** True only while this venue process owns a live run-loop attempt. */

	/** The in-memory waiter map for one session, or null when none is held. */
	private ConcurrentHashMap<Blob, Job> sessionChats(AgentKey key, Blob sid) {
		ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>> agentChats = activeChats.get(key);
		return (agentChats != null) ? agentChats.get(sid) : null;
	}

	/**
	 * Marks the chats whose messages a cycle took as STARTED. A chat's Job
	 * status is the one record of whether the agent has taken it: a reply, a
	 * failed cycle and a suspension settle exactly the chats that are STARTED,
	 * and a chat whose message is still queued stays PENDING.
	 */
	private void startTakenChats(AgentKey key, Blob sid, AVector<ACell> taken) {
		ConcurrentHashMap<Blob, Job> waiters = sessionChats(key, sid);
		if (waiters == null) return;
		for (long i = 0; i < taken.count(); i++) {
			Blob jobId = Session.chatJob(taken.get(i));
			Job chat = (jobId != null) ? waiters.get(jobId) : null;
			if (chat != null && Status.PENDING.equals(chat.getStatus())) chat.setStatus(Status.STARTED);
		}
	}

	/**
	 * Removes and returns a session's waiting chats that the agent has taken
	 * (STARTED), and drops finished ones. A chat still PENDING stays: its
	 * message has not been taken yet.
	 */
	private static java.util.Map<Blob, Job> removeTakenChats(ConcurrentHashMap<Blob, Job> waiters) {
		java.util.LinkedHashMap<Blob, Job> taken = new java.util.LinkedHashMap<>();
		for (Job chat : new java.util.ArrayList<>(waiters.values())) {
			if (chat.isFinished()) {
				waiters.remove(chat.getID(), chat);
			} else if (Status.STARTED.equals(chat.getStatus()) && waiters.remove(chat.getID(), chat)) {
				taken.put(chat.getID(), chat);
			}
		}
		return taken;
	}

	/** Fails the session's chats the agent has taken; chats still queued keep waiting. */
	private void failTakenChats(AgentKey key, Blob sid, String error, AString code,
			AMap<AString, ACell> info, AMap<AString, ACell> cycleTokens) {
		if (sid == null) return;
		ConcurrentHashMap<Blob, Job> waiters = sessionChats(key, sid);
		if (waiters == null) return;
		for (Job chat : removeTakenChats(waiters).values()) {
			if (cycleTokens != null) attachTokens(chat, cycleTokens);
			chat.fail((code == null) ? null : code.toString(), error, info);
		}
	}

	private boolean isRunning(AgentKey key) {
		CompletableFuture<ACell> loop = runningLoops.get(key);
		return loop != null && !loop.isDone();
	}

	/**
	 * Observable status: administrative terminal/stop states take precedence.
	 * A live slot reports RUNNING; a persisted RUNNING without one is stale and
	 * observed as SLEEPING until startup cleanup lands in the lattice.
	 */
	private AString observableStatus(AString ownerDID, AString agentId, Agent agent) {
		if (agent == null) return Agent.TERMINATED;
		AMap<AString, ACell> record = agent.getRecord();
		if (Agent.isStopped(record)) return Agent.status(record);
		return isRunning(new AgentKey(ownerDID, agentId))
			? Agent.RUNNING : Agent.SLEEPING;
	}


	/**
	 * Test-only: returns a live chat Job awaiting on the given session, or
	 * {@code null} when none is — matches the run loop's finished-is-released
	 * semantics.
	 */
	public Job getActiveChatForTest(AString ownerDID, AString agentId, Blob sid) {
		ConcurrentHashMap<Blob, Job> sessionChats = sessionChats(new AgentKey(ownerDID, agentId), sid);
		if (sessionChats == null) return null;
		for (Job j : sessionChats.values()) {
			if (j != null && !j.isFinished()) return j;
		}
		return null;
	}

	/** Counter for session ID generation */
	private long sessionIdCounter = 0;

	/** The adapter's name, which also names the route record of an agent's step ({@link covia.venue.Engine#stepContext}). */
	public static final String NAME = "agent";
	private static final AString ADAPTER_NAME = Strings.intern(NAME);

	@Override public String getName() { return NAME; }

	/** Public settings: sessionDelete — plain operating parameters, nothing an operator would keep private. */
	@Override
	public AMap<AString, ACell> publicConfig() {
		return publicConfig("sessionDelete");
	}

	@Override
	public String getDescription() {
		return "Manages agent lifecycle: create agents, submit requests, deliver messages, "
			+ "and run their transition loop. Agents are per-user, identified by "
			+ "human-readable names, with persistent state in the lattice.";
	}

	@Override
	protected void installAssets() {
		// The adapter's own skill: v/skills/tasks lives and dies with this adapter.
		installSkill("agents/tasks", "/skills/tasks.json");
		// The adapter's own skill: v/skills/agents lives and dies with this adapter.
		installSkill("agents/agents", "/skills/agents.json");
		installSkill("root/agents", "/skills/agents.json");
		String BASE = "/adapters/agent/";
		installAsset("agent/create",      BASE + "create.json");
		installAsset("agent/from-skills", BASE + "from-skills.json");
		installAsset("agent/fork",        BASE + "fork.json");
		installAsset("agent/request",     BASE + "request.json");
		installAsset("agent/chat",        BASE + "chat.json");
		installAsset("agent/query",       BASE + "query.json");
		installAsset("agent/summarise",   BASE + "summarise.json");
		installAsset("agent/message",     BASE + "message.json");
		installAsset("agent/trigger",     BASE + "trigger.json");
		installAsset("agent/info",        BASE + "info.json");
		installAsset("agent/context",     BASE + "context.json");
		installAsset("agent/step",        BASE + "step.json");
		installAsset("agent/list",        BASE + "list.json");
		installAsset("agent/delete",      BASE + "delete.json");
		installAsset("agent/suspend",     BASE + "suspend.json");
		installAsset("agent/resume",      BASE + "resume.json");
		installAsset("agent/update",      BASE + "update.json");
		installAsset("agent/cancel-task",   BASE + "cancelTask.json");
		installAsset("agent/cancel-turn",   BASE + "cancelTurn.json");
		installAsset("agent/complete-task", BASE + "completeTask.json");
		installAsset("agent/fail-task",     BASE + "failTask.json");
		installAsset("agent/park-task",     BASE + "parkTask.json");
		installAsset("agent/delete-session", BASE + "deleteSession.json");
		installAsset("agent/rename-session", BASE + "renameSession.json");
		installAsset("agent/update-session", BASE + "updateSession.json");
		installAsset("agent/compact-session", BASE + "compactSession.json");
		installAsset("agent/reload-context", BASE + "reloadContext.json");
		installAsset("agent/sessions",       BASE + "sessions.json");
		installAsset("agent/history",        BASE + "history.json");
		installAsset("agent/session-read",   BASE + "sessionRead.json");

		// Install standard agent templates at v/agents/templates/<name>.
		// Discoverable via covia_list path=v/agents/templates and usable in
		// agent:create via config="v/agents/templates/<name>".
		installAgentTemplate("minimal",  "/agent-templates/minimal.json");
		installAgentTemplate("skilled",  "/agent-templates/skilled.json");
		installAgentTemplate("reader",   "/agent-templates/reader.json");
		installAgentTemplate("worker",   "/agent-templates/worker.json");
		installAgentTemplate("manager",  "/agent-templates/manager.json");
		installAgentTemplate("analyst",  "/agent-templates/analyst.json");
		installAgentTemplate("full",     "/agent-templates/full.json");
		installAgentTemplate("goaltree", "/agent-templates/goaltree.json");
		installAgentTemplate("admin",    "/agent-templates/admin.json");
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		// completeTask/failTask use transient Jobs (framework invokes from transitions).
		// request is reachable here from the LLM tool loop — delegates to the
		// Job-aware path to create a task Job, then races completion against
		// an optional timeout.
		String subOp = getSubOperation(meta);
		// The task-lifecycle ops are self-scoped — agentId/taskId come from the
		// RequestContext, never the input — and must stay callable under a
		// restricted transition scope: these context-bound lifecycle actions do
		// not resolve a user-supplied target or require an additional agent cap. A
		// scoped agent that cannot complete/fail its own task is trapped in the tool
		// loop until the iteration limit. Other actions check their target resources.

		try {
			switch (subOp) {
				case "completeTask" -> {
					return CompletableFuture.completedFuture(doCompleteTask(input, ctx));
				}
				case "failTask" -> {
					return CompletableFuture.completedFuture(doFailTask(input, ctx));
				}
				case "parkTask" -> {
					return CompletableFuture.completedFuture(doParkTask(input, ctx));
				}
				case "request" -> {
					return invokeRequestInternal(ctx, meta, input);
				}
				case "trigger" -> {
					// Zero-Job kick (the scheduler's deferred-wake path and the
					// LLM tool loop). Fire-and-forget: start the loop per `force`
					// and return a status snapshot immediately — `wait` does not
					// apply here. Mints no session.
					return CompletableFuture.completedFuture(StoreAttempts.run(() -> doKick(ctx, input)));
				}
				case "list" -> {
					// Job-free read (#180): shares the /agents route accessor.
					boolean includeTerminated = CVMBool.TRUE.equals(RT.getIn(input, Fields.INCLUDE_TERMINATED));
					return CompletableFuture.completedFuture(listAgents(ctx, includeTerminated, true));
				}
				case "info" -> {
					// Job-free read (#180): shares the /agents/{id} route accessor.
					AString agentId = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));
					if (agentId == null) {
						return CompletableFuture.failedFuture(
							new InvalidInputException("agentId is required"));
					}
					AMap<AString, ACell> summary = agentInfo(ctx, agentId);
					if (summary == null) {
						return CompletableFuture.failedFuture(
							new NotFoundException(AGENT_NOT_FOUND.formatted(agentId), agentId.toString()));
					}
					return CompletableFuture.completedFuture(summary);
				}
				case "sessions" -> {
					return CompletableFuture.completedFuture(doSessions(ctx, input));
				}
				case "history" -> {
					return CompletableFuture.completedFuture(doHistory(ctx, input));
				}
				case "sessionRead" -> {
					return CompletableFuture.completedFuture(doSessionRead(ctx, input));
				}
				default -> {
					// Everything else — create, update, fork, chat, message,
					// delete, suspend, resume, cancelTask, deleteSession, compactSession, reloadContext,
					// context — is JOB-WORTHY by design: an agent creating,
					// reconfiguring or conversing with another agent is a
					// system-of-record action, so the internal path (LLM tool
					// loop, context assemble ops) delegates to the Job-aware
					// dispatch and gets a real, owner-attributed Job — same
					// RequestContext, same grant scope. This is the
					// delegation pattern `request` established above; the
					// internal path previously rejected these outright (#85
					// fall-out), breaking agent ops as LLM tools.
					Job job = engine.jobs().invokeOperation(meta, input, ctx);
					return job.future().thenApply(x -> x);
				}
			}
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	/**
	 * Invokes {@code agent:request} from a transient-Job context (LLM tool loop).
	 *
	 * <p>Creates a task Job via {@link #invoke(Job, RequestContext, AMap, ACell)}
	 * and races its completion against {@code input.timeout} (ms). If the task
	 * completes within the timeout, its result is returned. If not, a snapshot
	 * {@code {id, status, agentId, sessionId}} is returned — this is a success
	 * path, enabling the caller to poll via {@code grid:jobResult}. The task
	 * continues to run in the background.</p>
	 *
	 * <p>Default timeout is 5000ms — short best-effort wait so fast helpers
	 * return inline while long work falls through to the async-poll pattern.
	 * Timeout {@code <= 0} returns the snapshot immediately (pure async).</p>
	 */
	private CompletableFuture<ACell> invokeRequestInternal(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		Job taskJob = engine.jobs().invokeOperation(meta, input, ctx);
		return requestResultFuture(taskJob, input);
	}

	/** Preserve agent:request's best-effort wait/snapshot result contract when
	 * JobManager supplies the Job wrapper for run/invokeInternal. */
	@Override
	public CompletableFuture<ACell> resultFuture(Job job,
			AMap<AString, ACell> meta, ACell input) {
		if ("request".equals(getSubOperation(meta))) {
			return requestResultFuture(job, input);
		}
		return super.resultFuture(job, meta, input);
	}

	private CompletableFuture<ACell> requestResultFuture(Job taskJob, ACell input) {
		long timeoutMs = parseRequestTimeoutMs(input);
		Blob sessionId = parseId(RT.getIn(input, Fields.SESSION_ID));
		AString agentId = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));

		if (timeoutMs <= 0 || requestedOfItself(taskJob)) {
			return CompletableFuture.completedFuture(buildRequestSnapshot(taskJob, agentId, sessionId));
		}

		// Derive a view future so orTimeout only affects this returned future,
		// not the task Job's internal completion.
		return taskJob.future().thenApply(x -> x)
				.orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
				.exceptionally(ex -> {
					Throwable cause = (ex instanceof java.util.concurrent.CompletionException) ? ex.getCause() : ex;
					if (cause instanceof TimeoutException) {
						return buildRequestSnapshot(taskJob, agentId, sessionId);
					}
					throw (ex instanceof RuntimeException re) ? re : new java.util.concurrent.CompletionException(cause);
				});
	}

	/**
	 * Whether a request's task was asked of its agent by that agent itself while
	 * its loop runs. The task can start only after the cycle in progress, which
	 * may be the one waiting, so the request returns its task at once.
	 */
	private boolean requestedOfItself(Job taskJob) {
		AMap<AString, ACell> kept = engine.jobs().adapterData(taskJob);
		return (kept != null) && isOwnLiveLoop(RT.ensureString(kept.get(Fields.OWNER)),
			RT.ensureString(kept.get(Fields.AGENT_ID)), taskJob.getCaller());
	}

	/**
	 * Whether {@code principal} is {@code owner}'s agent {@code agentId} while
	 * that agent's run loop is live. What it does then may be done from its own
	 * cycle, which holds the loop until it returns, so nothing waiting on the
	 * loop, or on work only a later cycle takes, can finish before it does.
	 */
	private boolean isOwnLiveLoop(AString owner, AString agentId, AString principal) {
		if (agentId == null || !agentId.equals(Engine.agentIdIn(owner, principal))) return false;
		CompletableFuture<ACell> loop = runningLoops.get(new AgentKey(owner, agentId));
		return loop != null && !loop.isDone();
	}

	private static final long DEFAULT_REQUEST_TIMEOUT_MS = 5000L;

	private static long parseRequestTimeoutMs(ACell input) {
		ACell v = RT.getIn(input, Fields.TIMEOUT);
		if (v instanceof CVMLong l) return l.longValue();
		return DEFAULT_REQUEST_TIMEOUT_MS;
	}

	private static AMap<AString, ACell> buildRequestSnapshot(Job taskJob, AString agentId, Blob sessionId) {
		AString resolvedId = RT.ensureString(RT.getIn(taskJob.getData(), Fields.AGENT_ID));
		if (resolvedId != null) agentId = resolvedId;
		AMap<AString, ACell> snap = Maps.of(
			Fields.ID,       taskJob.getID(),
			Fields.STATUS,   taskJob.getStatus(),
			Fields.AGENT_ID, agentId);
		AString address = RT.ensureString(RT.getIn(taskJob.getData(), Fields.ADDRESS));
		if (address != null) snap = snap.assoc(Fields.ADDRESS, address);
		Blob resolvedSession = Ids.stored(RT.getIn(taskJob.getData(), Fields.SESSION_ID));
		if (resolvedSession != null) sessionId = resolvedSession;
		if (sessionId != null) snap = snap.assoc(Fields.SESSION_ID, sessionId);
		return snap;
	}

	/**
	 * {@code force} policy for {@code agent:trigger}: {@code true} (default)
	 * runs a cycle even when the agent is idle — the historical trigger
	 * behaviour; {@code false} runs only if there is work (the scheduler's
	 * deferred-wake path). The flag is additive — absent means {@code true},
	 * so existing callers are unchanged.
	 */
	private static boolean parseForce(ACell input) {
		ACell v = RT.getIn(input, Fields.FORCE);
		return (v instanceof CVMBool b) ? b.booleanValue() : true;
	}

	/**
	 * Zero-Job trigger kick: start the agent's run loop per {@code force} and
	 * return a status snapshot immediately. Mints no session; ignores
	 * {@code wait}. Shared by the scheduler's deferred wake and the LLM tool
	 * loop. The loop, if started, runs on its own virtual thread.
	 */
	private ACell doKick(RequestContext ctx, ACell input) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_REQUEST, false);
		Agent agent = engine.getAgent(target.ownerDID(), target.agentId());
		requireNative(agent, "trigger");
		boolean force = parseForce(input);
		if (force && agent != null) recordTriggerWake(target, agent, ctx);
		wakeAgent(target.ownerDID(), target.agentId());
		agent = engine.getAgent(target.ownerDID(), target.agentId());
		return identify(target, Maps.of(
			Fields.STATUS, observableStatus(target.ownerDID(), target.agentId(), agent)));
	}

	@Override
	public void invoke(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		if (ctx.getAuthorityDID() == null) {
			job.fail("Agent operations require an authenticated caller");
			return;
		}
		try {
			String subOp = getSubOperation(meta);
			switch (subOp) {
				case "create"  -> handleCreate(job, input, ctx);
				case "fromSkills" -> handleFromSkills(job, input, ctx);
				case "fork"    -> handleFork(job, input, ctx);
				case "request" -> handleRequest(job, input, ctx);
				case "chat"    -> handleChat(job, input, ctx);
				case "query"   -> handleQuery(job, input, ctx);
				case "summarise" -> handleSummarise(job, input, ctx, meta);
				case "message" -> handleMessage(job, input, ctx);
				case "trigger" -> handleTrigger(job, input, ctx);
				case "info"    -> handleInfo(job, input, ctx);
				case "context" -> handleContext(job, input, ctx);
				case "step"    -> handleStep(job, input, ctx);
				case "list"    -> handleList(job, input, ctx);
				case "delete"  -> handleDelete(job, input, ctx);
				case "suspend" -> handleSuspend(job, input, ctx);
				case "resume"  -> handleResume(job, input, ctx);
				case "update"       -> handleUpdate(job, input, ctx);
				case "cancelTask"   -> handleCancelTask(job, input, ctx);
				case "cancelTurn"   -> handleCancelTurn(job, input, ctx);
				case "deleteSession" -> handleDeleteSession(job, input, ctx);
				case "renameSession" -> handleRenameSession(job, input, ctx);
				case "updateSession" -> handleUpdateSession(job, input, ctx);
				case "compactSession" -> handleCompactSession(job, input, ctx);
				case "reloadContext" -> handleReloadContext(job, input, ctx);
				case "sessions"      -> handleSessions(job, input, ctx);
				case "history"       -> handleHistory(job, input, ctx);
				case "sessionRead"   -> handleSessionRead(job, input, ctx);
				case "completeTask" -> handleCompleteTask(job, input, ctx);
				case "failTask"     -> handleFailTask(job, input, ctx);
				case "parkTask"     -> handleParkTask(job, input, ctx);
				default             -> job.fail("Unknown agent operation: " + getSubOperation(meta));
			}
		} catch (Exception e) {
			job.fail(e);
		}
	}

	// ========== Operation handlers ==========

	/** Refusal of an id for a new agent; the id follows. */
	public static final String BAD_NEW_ID = "A new agent's id may have only the letters a-z and A-Z, digits, '.', '-' and '_', "
		+ "so that its DID is valid. Choose another id, not: ";

	private static final java.util.regex.Pattern NEW_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._-]+");

	/**
	 * Requires the id of an agent about to be made to be one that its DID can
	 * carry as written (AGENT_LOOP.md, "Agent references"). Agents that already
	 * have another id stay reachable by it, so only making one checks this.
	 */
	private static void requireNewId(AString agentId) {
		if (!NEW_ID.matcher(agentId.toString()).matches()) throw new InvalidInputException(BAD_NEW_ID + agentId);
	}

	private void handleCreate(Job job, ACell input, RequestContext ctx) {
		if (RT.getIn(input, Fields.OVERWRITE) != null) {
			job.fail("agent:create no longer supports overwrite; delete the existing agent "
				+ "with remove=true, then create it again");
			return;
		}
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_CREATE, true);
		AString agentId = target.agentId();
		User user = target.user();
		Agent existing = user.agent(agentId);
		if (existing != null && existing.exists()) {
			job.fail("Agent already exists: " + agentId
				+ "; update it, or delete it with remove=true before creating it again");
			return;
		}
		requireNewId(agentId);
		AString controller = newController(ctx, input);

		AMap<AString, ACell> supplied = RT.ensureMap(input);
		ACell facet = supplied == null ? null : supplied.get(Agent.KEY_AGENT);
		boolean explicitFacet = supplied != null && supplied.containsKey(Agent.KEY_AGENT);
		if (!explicitFacet) {
			AString reference = RT.ensureString(RT.getIn(input, Fields.DEFINITION));
			if (reference != null) {
				Asset definition = engine.resolveAsset(reference, ctx);
				ACell metadata = definition == null ? engine.resolvePath(reference, ctx) : definition.meta();
				AMap<AString, ACell> candidate = RT.ensureMap(RT.getIn(metadata, Agent.KEY_AGENT));
				if (candidate != null && candidate.containsKey(Fields.ADAPTER)) {
					facet = candidate;
					explicitFacet = true;
				}
			}
		}
		if (explicitFacet) {
			AMap<AString, ACell> definition = externalAgents().validate(facet);
			AMap<AString, ACell> config = storedCaps(parseConfigArg(RT.getIn(input, Fields.CONFIG), ctx), true);
			validateComposedConfig(config);
			Agent created = user.agents().create(agentId, config,
				RT.getIn(input, Agent.KEY_STATE), definition, controller);
			if (created == null) throw new ConflictException("Agent already exists: " + agentId);
			job.setStatus(Status.STARTED);
			job.completeWith(identify(target, Maps.of(Fields.STATUS, created.getStatus(), Agent.KEY_AGENT, definition)));
			return;
		}

		ACell configArg = RT.getIn(input, Fields.CONFIG);
		AMap<AString, ACell> config;
		try {
			config = parseConfigArg(configArg, ctx);
		} catch (InvalidInputException e) {
			job.fail(e); return;
		}
		// A genuinely omitted config means "give me the useful platform
		// default", not a tool-less shell. Reuse the provider-neutral installed
		// skilled template for its prompt/read-list/skills policy, then apply this
		// venue's transition and LLM provider defaults explicitly.
		if (configArg == null) {
			config = resolveConfigRef(DEFAULT_AGENT_TEMPLATE, ctx);
			if (config == null) {
				job.fail("Default agent template is unavailable: " + DEFAULT_AGENT_TEMPLATE);
				return;
			}
			config = config
				.assoc(Fields.OPERATION, engine.config().getDefaultTransitionOp())
				.dissoc(K_LLM_OPERATION)
				.dissoc(K_MODEL);
		}

		ACell initialState = RT.getIn(input, Agent.KEY_STATE);

		// Resolve agent definition asset if provided
		AString definitionRef = RT.ensureString(RT.getIn(input, Fields.DEFINITION));
		if (definitionRef != null) {
			Asset defAsset = engine.resolveAsset(definitionRef, ctx);
			// resolveAsset is intentionally operation-oriented for local catalog
			// paths. An agent definition is a non-operation functional asset, so
			// accept its literal metadata through the general path/CAS resolver.
			if (defAsset == null) {
				ACell definitionValue = engine.resolvePath(definitionRef, ctx);
				if (definitionValue instanceof AMap<?,?> dm) {
					@SuppressWarnings("unchecked")
					AMap<AString, ACell> definitionMeta = (AMap<AString, ACell>) dm;
					defAsset = Asset.fromMeta(definitionMeta);
				}
			}
			if (defAsset == null) { job.fail("Definition asset not found: " + definitionRef); return; }

			AMap<AString, ACell> defMeta = defAsset.meta();

			// Agent definitions and templates use the same functional asset facet.
			// Resolve its config through the ordinary ordered-layer machinery so a
			// definition may itself compose reusable config assets.
			AMap<AString, ACell> defConfig;
			try {
				defConfig = resolveConfigValue(defMeta, ctx, new ArrayList<>(), 0,
					"definition '" + definitionRef + "'");
			} catch (InvalidInputException e) {
				job.fail("Invalid agent definition " + definitionRef + ": " + e.getMessage());
				return;
			}

			// Definition provides defaults; explicit params override. Everything
			// goes into record.config — the single canonical config slot (#144).
			if (defConfig != null) {
				config = (config == null) ? defConfig : Agent.mergeConfig(defConfig, config);
			}

			// Store resolved asset ID in config for provenance (full DID URL)
			if (config != null) {
				// The asset lives in the user's /a/, so the DID URL must name the
				// user — an agent-scoped URL would not resolve.
				AString defID = ctx.getUserDID().append("/a/" + defAsset.getID().toHexString());
				config = config.assoc(Fields.DEFINITION, defID);
			}
		}

		// Config assets may embed initial state. Explicit operation input wins,
		// but the construction-only field is never retained in runtime config.
		// This runs after the compatibility definition layer has been composed.
		if (config != null && config.containsKey(Agent.KEY_STATE)) {
			ACell embeddedState = config.get(Agent.KEY_STATE);
			if (initialState == null) initialState = embeddedState;
			config = config.dissoc(Agent.KEY_STATE);
		}

		// Config has exactly one home: record.config, written by the principal;
		// state is written by the runtime (#144). A config map smuggled inside
		// state would be silently inert — reject loudly. Likewise loads (#142):
		// they live on the context scope chain (config.loads / frame loads),
		// never in agent-level state.
		if (RT.getIn(initialState, Agent.KEY_CONFIG) != null) {
			job.fail("state.config is not supported — pass agent configuration via the 'config' parameter");
			return;
		}
		if (RT.getIn(initialState, Fields.LOADS) != null) {
			job.fail("state.loads is not supported — loads are per-session (config.loads for operator pins, #142)");
			return;
		}

		// Apply sensible defaults for LLM agents — record.config is the single
		// config slot, read by all runtimes at transition time.
		if (config == null) config = Maps.empty();
		if (!config.containsKey(Fields.OPERATION)) {
			config = config.assoc(Fields.OPERATION, engine.config().getDefaultTransitionOp());
		}
		// systemPrompt present implies an LLM agent — ensure llmOperation is set. One
		// an agent makes is left without: it follows its maker's model (configIn).
		if (config.containsKey(K_SYSTEM_PROMPT) && !config.containsKey(K_LLM_OPERATION)
				&& !covia.grid.Principals.isAgentDID(controller)) {
			config = config.assoc(K_LLM_OPERATION, engine.config().getDefaultLlmOperation());
		}
		config = storedCaps(config, true);
		try {
			validateComposedConfig(config);
		} catch (InvalidInputException e) {
			job.fail(e);
			return;
		}

		Agent agent = user.agents().create(agentId, config, initialState, null, controller);
		if (agent == null) {
			job.fail("Agent already exists: " + agentId
				+ "; update it, or delete it with remove=true before creating it again");
			return;
		}

		AMap<AString, ACell> result = identify(target, Maps.of(
			Fields.STATUS, agent.getStatus()));

		// Advisory only: surface anything that looks misconfigured but doesn't
		// warrant failing create (#205). Emitted as a vector so several checks can
		// contribute; omitted entirely when clean.
		AVector<ACell> warnings = collectConfigWarnings(config, ctx);
		if (!warnings.isEmpty()) {
			result = result.assoc(Fields.WARNINGS, warnings);
			for (long i = 0; i < warnings.count(); i++) {
				log.info("agent:create {} — {}", agentId, warnings.get(i));
			}
		}

		job.setStatus(Status.STARTED);
		job.completeWith(result);
	}

	/**
	 * Collects non-fatal create/update advisories for a resolved config. Each entry
	 * is a human-readable message string; the vector is empty when nothing is
	 * flagged. New sanity checks append here — the result field ({@code warnings})
	 * is already a list, so adding one is additive.
	 *
	 * <p>The order below is the order callers see. The operation's schema
	 * describes the field generically rather than listing these, so a new check
	 * needs no schema change — and cannot silently fall out of step with one.</p>
	 */
	private AVector<ACell> collectConfigWarnings(AMap<AString, ACell> config, RequestContext ctx) {
		AVector<ACell> warnings = Vectors.empty();
		AString toolWarn = toolCapabilityWarning(config, ctx);
		if (toolWarn != null) warnings = warnings.conj(toolWarn);
		warnings = warnings.concat(modelInputWarnings(config, ctx));
		java.util.List<String> remote = remoteTools(config);
		if (!remote.isEmpty()) warnings = warnings.conj(Strings.create(REMOTE_TOOLS.formatted(String.join(", ", remote))));
		AString unavailableWarn = unavailableToolsWarning(config, ctx, remote);
		if (unavailableWarn != null) warnings = warnings.conj(unavailableWarn);
		warnings = warnings.concat(skillSourceWarnings(ctx, config));
		AString keyWarn = rawApiKeyWarning(config);
		if (keyWarn != null) warnings = warnings.conj(keyWarn);
		AString promptWarn = systemPromptWarning(config, ctx);
		if (promptWarn != null) warnings = warnings.conj(promptWarn);
		AString contextOpWarn = unclassifiedContextOperationsWarning(config, ctx);
		if (contextOpWarn != null) warnings = warnings.conj(contextOpWarn);
		return warnings;
	}

	/**
	 * Operator-facing compatibility advisory for context operations supplied by
	 * older or external assets. Runtime accepts an absent classification, but
	 * authoring diagnostics belong on create/update results rather than in every
	 * inference context.
	 */
	private AString unclassifiedContextOperationsWarning(
			AMap<AString, ACell> config, RequestContext ctx) {
		if (config == null) return null;
		java.util.Set<String> refs = new java.util.LinkedHashSet<>();
		AVector<ACell> context = RT.ensureVector(config.get(K_CONTEXT));
		if (context != null) {
			for (long i = 0; i < context.count(); i++) {
				collectContextOperation(context.get(i), refs);
			}
		}
		ACell loadsCell = config.get(Fields.LOADS);
		if (loadsCell instanceof AMap<?, ?> loads) {
			for (var entry : loads.entrySet()) collectContextOperation(entry.getValue(), refs);
		}
		if (refs.isEmpty()) return null;

		java.util.List<String> unclassified = new java.util.ArrayList<>();
		for (String ref : refs) {
			try {
				Asset asset = engine.resolveAsset(Strings.create(ref), ctx);
				if (asset != null && RT.getIn(asset.meta(), Fields.OPERATION, Fields.READ_ONLY) == null) {
					unclassified.add(ref);
				}
			} catch (RuntimeException e) {
				// Resolution failures are reported by the normal context machinery;
				// this advisory is only about metadata we can inspect now.
			}
		}
		if (unclassified.isEmpty()) return null;
		return Strings.create("config context operation(s) have no operation.readOnly classification: "
			+ String.join(", ", unclassified)
			+ ". They will run for compatibility; classify externally supplied operation metadata"
			+ " as true or false.");
	}

	private static void collectContextOperation(ACell entry, java.util.Set<String> refs) {
		if (!(entry instanceof AMap<?, ?> map)) return;
		AString op = RT.ensureString(map.get(Fields.OP));
		if (op != null) refs.add(op.toString());
	}

	/**
	 * A {@code systemPrompt} entry that does not resolve for the creator now
	 * will suspend the agent at its first cycle: say so at create time. Resolution
	 * uses the creator's own access, as the skill-source advisories do.
	 */
	private AString systemPromptWarning(AMap<AString, ACell> config, RequestContext ctx) {
		if (config == null || !(config.get(K_SYSTEM_PROMPT) instanceof AMap<?, ?> pm)) return null;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> entry = (AMap<AString, ACell>) pm;
		try {
			new ContextLoader(engine).resolveText(entry, ctx);
			return null;
		} catch (RuntimeException e) {
			return Strings.create("systemPrompt does not resolve: " + ContextLoader.rootMessage(e));
		}
	}


	/**
	 * Advisories for {@code config.skills} / {@code config.skillsets}, one
	 * terse line per category (see venue/docs/SKILLS.md).
	 *
	 * <p>Each line states a fact and nothing more: {@code <category>: <refs>}.
	 * No guidance, because guidance costs context on every create for a reader
	 * that mostly does not need it — what these words MEAN, and what to do about
	 * them, belongs in the tool descriptions and in the {@code skills} and
	 * {@code capabilities} skills, which name these exact phrases. The
	 * vocabulary is the link: {@code skill} and {@code skillset} are distinct
	 * kinds, and "access capability" is what the capabilities skill calls the
	 * thing that is missing. Refs are listed together rather than one per
	 * attempt.</p>
	 *
	 * <p>A malformed shape THROWS at transition time, so it is flagged first
	 * and on its own. An empty {@code w/skills} is not a fault: it is the
	 * agent's own space, shipped by every standard template, and saying so is a
	 * prompt to use it.</p>
	 */
	private AVector<ACell> skillSourceWarnings(RequestContext ctx, AMap<AString, ACell> config) {
		AVector<ACell> out = Vectors.empty();
		if (config == null) return out;
		Skills.SkillSources sources;
		try {
			sources = Skills.sourcesOf(config);
		} catch (RuntimeException e) {
			return out.conj(Strings.create("skills config invalid: " + describeFailure(e)));
		}
		AString misdirectedSkill = Skills.misdirectedSkill(engine, ctx, sources.skills());
		if (misdirectedSkill != null) {
			out = out.conj(Strings.create("skill is a skillset, not a skill: " + misdirectedSkill));
		}
		AString misdirected = Skills.misdirectedSkillset(engine, ctx, sources.skillsets());
		if (misdirected != null) {
			out = out.conj(Strings.create("skillset holds skillsets, not skills: " + misdirected));
		}
		Skills.SourceReport report = Skills.inspectSources(engine, ctx, sources);
		if (!report.missingSkills().isEmpty()) {
			out = out.conj(Strings.create("skill missing: " + refs(report.missingSkills())));
		}
		if (!report.missingSkillsets().isEmpty()) {
			out = out.conj(Strings.create("skillset missing: " + refs(report.missingSkillsets())));
		}
		if (!report.emptySkillsets().isEmpty()) {
			out = out.conj(Strings.create("skillset empty: " + refs(report.emptySkillsets())));
		}
		if (!report.denied().isEmpty()) {
			out = out.conj(Strings.create("no access capability: " + refs(report.denied())));
		}
		AString shared = sharedSkillNamesWarning(ctx, config, sources);
		if (shared != null) out = out.conj(shared);
		return out;
	}

	/** Warning for skills the agent starts with that share a name (#806); each name follows, with its paths. */
	static final String SHARED_SKILL_NAMES = "skill name shared, first one used: ";

	/** {@link #SHARED_SKILL_NAMES} for the configured sources and those that pinned loads add, or null when no name is shared. */
	private AString sharedSkillNamesWarning(RequestContext ctx, AMap<AString, ACell> config, Skills.SkillSources sources) {
		try {
			Skills.SkillSources all = Skills.effectiveSources(engine, ctx, sources, RT.ensureMap(config.get(Fields.LOADS)));
			java.util.List<String> names = new java.util.ArrayList<>();
			for (Skills.SharedName shared : Skills.sharedNames(engine, ctx, all)) {
				names.add(shared.name() + " (" + refs(Vectors.create(shared.paths())) + ")");
			}
			return names.isEmpty() ? null : Strings.create(SHARED_SKILL_NAMES + String.join(", ", names));
		} catch (RuntimeException e) {
			return null; // malformed loads are refused by the config check, or flagged when the agent runs
		}
	}

	/** Comma-separated refs for a one-line advisory. */
	private static String refs(AVector<ACell> values) {
		StringBuilder sb = new StringBuilder();
		for (long i = 0; i < values.count(); i++) {
			if (i > 0) sb.append(", ");
			sb.append(values.get(i));
		}
		return sb.toString();
	}

	/**
	 * Advisory for a raw credential in agent config. Job records redact
	 * {@code apiKey} inputs, but an agent CONFIG persists on the lattice
	 * verbatim — a raw key in {@code config.apiKey} is durably stored
	 * unredacted and visible to anything that can read the agent record.
	 * The supported pattern is the secret store: store the key via
	 * {@code v/ops/secret/set}, then reference it as {@code s/<name>}
	 * (resolved at invocation time, never persisted in the record). Warning
	 * only — inlined keys on a throwaway dev venue are legitimate.
	 */
	static AString rawApiKeyWarning(AMap<AString, ACell> config) {
		if (config == null) return null;
		AString apiKey = RT.ensureString(config.get(K_API_KEY));
		if (apiKey == null) return null;
		String v = apiKey.toString();
		if (Engine.isSecretRef(v)) return null; // secret reference
		return Strings.intern("config.apiKey holds a raw credential — agent config"
			+ " persists unredacted on the lattice. Store the key with the"
			+ " v/ops/secret/set operation and reference it as s/<name> instead;"
			+ " secret references are resolved at invocation time and never"
			+ " persisted in the agent record.");
	}

	/** Warning for configured tools naming operations this venue does not host; the references follow. */
	public static final String REMOTE_TOOLS = "agent declares tool operation(s) on another venue: %s."
		+ " The agent fetches such a tool's definition from that venue only when it calls the tool, so"
		+ " the call fails while that venue cannot be reached, and the model knows only the name and"
		+ " description the entry gives it. Prefer an operation on this venue; this is only a warning.";

	/**
	 * The operations {@code config}'s tools name on another venue
	 * ({@link Engine#isRemoteDefinition}), as written. They are never fetched
	 * to check them.
	 */
	private java.util.List<String> remoteTools(AMap<AString, ACell> config) {
		java.util.List<String> remote = new java.util.ArrayList<>();
		AVector<ACell> tools = (config == null) ? null : RT.ensureVector(config.get(Fields.TOOLS));
		if (tools == null) return remote;
		for (long i = 0; i < tools.count(); i++) {
			AString[] parsed = ToolPalette.parseConfigToolEntry(tools.get(i));
			AString operation = (parsed == null) ? null : parsed[0];
			if (operation != null && engine.isRemoteDefinition(operation)) {
				remote.add(operation.toString());
			}
		}
		return remote;
	}

	/**
	 * Advisory for configured operation tools whose metadata is missing or
	 * unreadable under the agent's own {@code config.caps} (#317). Resolution
	 * is live every turn, so fixing the path or read grant makes the tool
	 * available without recreating the agent. Harness pseudo-tools
	 * ({@code subgoal}, {@code complete}, …) are not operations and are never
	 * flagged, and tools on another venue ({@code remote}), which have a
	 * warning of their own, are not fetched to check them.
	 */
	private AString unavailableToolsWarning(AMap<AString, ACell> config, RequestContext ctx, java.util.List<String> remote) {
		if (config == null) return null;
		java.util.Set<String> skipped = new java.util.HashSet<>(AbstractLLMAdapter.allHarnessToolNames());
		skipped.addAll(remote);
		AVector<ACell> unavailable = ToolPalette.unavailableConfigTools(engine, ctx, config, skipped);
		if (unavailable.isEmpty()) return null;
		java.util.List<String> details = new java.util.ArrayList<>();
		for (long i = 0; i < unavailable.count(); i++) {
			ACell entry = unavailable.get(i);
			details.add(RT.getIn(entry, Fields.OPERATION) + " ("
				+ RT.getIn(entry, Fields.REASON) + ")");
		}
		return Strings.create("agent declares unavailable tool operation(s): "
			+ String.join(", ", details) + ". Tools must be resolvable operation paths"
			+ " (e.g. 'v/ops/covia/read'), not adapter shorthand (e.g. 'covia:read')."
			+ " Private/user-scoped definitions also require metadata read authority in"
			+ " addition to invoke authority. Until each resolves it is left out of the"
			+ " agent's toolset; install it, fix the path, or grant metadata read access"
			+ " and it becomes available on the next cycle — this is only a warning.");
	}

	/** How many makers a config's model is looked for through, so records that control each other end. */
	private static final int MAX_MAKERS = 8;

	/**
	 * The config that applies in {@code session} of the agent {@code record}
	 * holds ({@link Session#effectiveConfig}). An agent another agent controls
	 * thinks with that agent's authority, so where neither it nor the session
	 * names a model it runs on the controller's ({@link Models#passedOn}).
	 *
	 * @param record  an agent's record, on this venue
	 * @param session the stored session, or null for none of its own settings
	 */
	public AMap<AString, ACell> configIn(AMap<AString, ACell> record, ACell session) {
		AMap<AString, ACell> config = RT.ensureMap(RT.getIn(record, Agent.KEY_CONFIG));
		if (!Models.namesRoute(Session.config(session))) config = withMakersModel(record, config, MAX_MAKERS);
		return Session.effectiveConfig(config, session, engine.config().getDefaultLlmOperation());
	}

	/** {@code config}, {@code record}'s own, over the model settings its controller passes on when it names no route itself. */
	private AMap<AString, ACell> withMakersModel(AMap<AString, ACell> record, AMap<AString, ACell> config, int makers) {
		if (makers == 0 || Models.namesRoute(config)) return config;
		Agent maker = engine.getAgent(RT.ensureString(RT.getIn(record, Agent.KEY_CONTROLLER)));
		AMap<AString, ACell> makersRecord = (maker == null) ? null : maker.getRecord();
		if (makersRecord == null) return config;
		AMap<AString, ACell> passed = Models.passedOn(withMakersModel(makersRecord, maker.getConfig(), makers - 1));
		if (passed.isEmpty() || config == null) return passed.isEmpty() ? config : passed;
		// A setting cleared with null is one the agent does not name, so the controller's stands.
		for (AString key : Models.MODEL_KEYS) if (config.get(key) == null) config = config.dissoc(key);
		return Agent.mergeConfig(passed, config);
	}

	/**
	 * Tool-capability advisory for a freshly-configured agent (#205). An agent
	 * uses tools when it declares {@code tools} or skill sources (which imply
	 * {@code skill_load}). Declared data first: a model profile that says
	 * {@code toolCalling: false} warns outright. Then, where the facet says
	 * tool support varies by model ({@code toolCallingByModel}) and a probe
	 * exists — Ollama advertises model capabilities — the probe decides.
	 * Otherwise silence beats a guess. Warning only: create never fails on
	 * this, since the model can be switched or installed later.
	 */
	private AString toolCapabilityWarning(AMap<AString, ACell> config, RequestContext ctx) {
		if (config == null) return null;
		AVector<ACell> tools = RT.ensureVector(config.get(Fields.TOOLS));
		boolean usesTools = tools != null && !tools.isEmpty();
		if (!usesTools) {
			try { usesTools = !Skills.sourcesOf(config).isEmpty(); }
			catch (RuntimeException e) { /* flagged by skillSourceWarnings */ }
		}
		if (!usesTools) return null;
		AString llmOp = RT.ensureString(config.get(K_LLM_OPERATION));
		if (llmOp == null) return null;
		Asset opAsset;
		try { opAsset = engine.resolveAsset(llmOp, ctx); }
		catch (RuntimeException e) { return null; }
		if (opAsset == null) return null;
		AString model = RT.ensureString(config.get(K_MODEL));
		AString declared = declaredNoToolCalling(Models.modelProfile(opAsset.meta(), model, config), model, llmOp);
		if (declared != null) return declared;
		if (!AbstractLLMAdapter.modelOption(opAsset.meta(), model, AbstractLLMAdapter.OPT_TOOL_CALLING_BY_MODEL)) return null;
		// The one probe there is: Ollama advertises each model's capabilities.
		String adapterOp = getAdapterOperation(opAsset.meta());
		if (adapterOp == null || !adapterOp.startsWith("langchain:ollama")) return null;
		String modelName = (model != null) ? model.toString() : "qwen";  // langchain Ollama default
		AString urlCell = RT.ensureString(config.get(AbstractLLMAdapter.K_URL));
		String baseUrl;
		if (urlCell != null) {
			baseUrl = urlCell.toString();
		} else if (engine.getAdapter("langchain") instanceof LangChainAdapter langchain) {
			baseUrl = langchain.resolveOllamaUrl(null);  // the venue's Ollama, which its operator chose
		} else {
			return null;
		}
		return toolWarningFor(modelName, baseUrl,
			LangChainAdapter.ollamaModelCapabilities(engine, ctx, baseUrl, urlCell == null, modelName));
	}

	/** Warning for a model setting that every model call will be refused for: the reason. */
	public static final String MODEL_SETTING_REFUSED = "every model call of this agent will fail: %s"
		+ " (correct or remove the setting in its config, or choose another model)";

	/** Warning for a model setting the provider may refuse: its name and the reason. */
	public static final String MODEL_SETTING_DOUBTED = "config.%s may fail this agent's model calls: %s";

	/**
	 * The model settings in a config that its calls would be refused for, found
	 * by the checks a call itself makes, so that they are known before there is
	 * one. Silent when the config names no operation or it does not resolve.
	 */
	private AVector<ACell> modelInputWarnings(AMap<AString, ACell> config, RequestContext ctx) {
		AVector<ACell> warnings = Vectors.empty();
		AString llmOp = (config == null) ? null : RT.ensureString(config.get(K_LLM_OPERATION));
		if (llmOp == null) return warnings;
		AMap<AString, ACell> profile;
		String adapterOp;
		try {
			Asset operation = engine.resolveAsset(llmOp, ctx);
			if (operation == null) return warnings;
			adapterOp = getAdapterOperation(operation.meta());
			profile = AbstractLLMAdapter.resolveModel(engine, operation, RT.ensureString(config.get(K_MODEL)), config, ctx)
				.executionProfile();
		} catch (RuntimeException e) {
			return warnings;
		}
		String refused = (adapterOp == null) ? null : LangChainAdapter.refusedSettings(adapterOp, profile, config);
		if (refused != null) warnings = warnings.conj(Strings.create(MODEL_SETTING_REFUSED.formatted(refused)));
		for (var doubted : Models.mayRefuse(profile, config).entrySet()) {
			warnings = warnings.conj(Strings.create(MODEL_SETTING_DOUBTED.formatted(doubted.getKey(), doubted.getValue())));
		}
		return warnings;
	}

	/** The declared-data half of {@link #toolCapabilityWarning}: a resolved
	 *  profile — provider, model or the agent's own override — that says
	 *  {@code toolCalling: false}. Null when tool calling is on. */
	static AString declaredNoToolCalling(AMap<AString, ACell> profile, AString model, AString llmOp) {
		if (Models.toolCalling(profile)) return null;
		return Strings.create("agent declares tools but tool calling is off for its model"
			+ ((model != null) ? " '" + model + "'" : "") + " (" + llmOp
			+ ") — no tool is presented to it; its reply still completes a task (AGENT_TASKS.md §5.2)."
			+ " This is only a warning.");
	}

	/**
	 * Pure decision half of {@link #toolCapabilityWarning} — given a model, its
	 * base URL, and the capabilities the probe resolved ({@code null} = couldn't
	 * determine), returns the advisory string or {@code null} for "no warning".
	 * Split out so the wording is unit-testable without a live Ollama server.
	 */
	static AString toolWarningFor(String model, String baseUrl, java.util.List<String> caps) {
		if (caps == null) {
			return Strings.create("agent declares tools but its Ollama model '" + model
				+ "' could not be confirmed to support tool-calling at " + baseUrl
				+ " (it may not be installed yet). Install or switch to a tool-capable model"
				+ " such as qwen2.5 before running — this is only a warning.");
		}
		if (!caps.contains("tools")) {
			return Strings.create("agent declares tools but its Ollama model '" + model
				+ "' does not advertise tool-calling (capabilities: " + caps
				+ ") — the model will likely ignore tool calls. Use a tool-capable model"
				+ " such as qwen2.5, or switch the model later — this is only a warning.");
		}
		return null;
	}

	/** Stops an agent and waits for its run loop before its record may be reused. */
	private boolean haltAgent(Job job, User user, Agent agent, AString agentId,
			RequestContext ctx, String pendingError, String action) {
		AString ownerDID = user.getDID();
		AgentKey key = new AgentKey(ownerDID, agentId);
		CompletableFuture<ACell> oldLoop = runningLoops.get(key);
		if (ownerDID.equals(ctx.getUserDID()) && agentId.equals(ctx.getAgentId())
				&& oldLoop != null && !oldLoop.isDone()) {
			job.fail("Agent cannot " + action + " itself while RUNNING: " + agentId);
			return false;
		}

		// Terminate first: intake then refuses the agent, so the work its record
		// held at that moment is all there is to give back
		failHeldWork(key, agent.terminate(), pendingError);
		engine.agentEvents().status(ownerDID, agentId, Agent.TERMINATED, null);
		stopActiveStep(key, pendingError);
		if (oldLoop != null && !oldLoop.isDone()) {
			try {
				awaitLoopExit(oldLoop, HALT_TIMEOUT_MS);
			} catch (TimeoutException e) {
				job.fail("Agent " + agentId + " did not stop within "
					+ HALT_TIMEOUT_MS + " ms");
				return false;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				job.fail("Interrupted while waiting for agent " + agentId + " to stop");
				return false;
			} catch (java.util.concurrent.CancellationException ignored) {
				// The requested terminal state is already set; only loop exit matters.
			}
		}
		return true;
	}

	/** Bounded wait seam kept package-visible for deterministic regression tests. */
	static void awaitLoopExit(CompletableFuture<?> loop, long timeoutMs)
			throws TimeoutException, InterruptedException {
		try {
			loop.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (java.util.concurrent.ExecutionException ignored) {
			// Exceptional completion still means the run loop exited.
		}
	}

	/**
	 * The migration wedge (covia#484): import an existing agent's SKILL.md
	 * skills and stand up a native agent from them plus a system prompt, in one
	 * call. It composes the canonical {@code skills:import} and
	 * {@code agent:create} operations unchanged, so their parsing, naming and
	 * capability checks all apply — import needs write on the skillset, create
	 * needs agent-create authority. Tools and memory are out of scope here.
	 */
	@SuppressWarnings("unchecked")
	private void handleFromSkills(Job job, ACell input, RequestContext ctx) {
		AString agentId = RT.ensureString(RT.getIn(input, Fields.AGENT_ID));
		if (agentId == null || agentId.isEmpty()) {
			job.fail("agent:from-skills requires an agentId"); return;
		}
		AString skillsetArg = RT.ensureString(RT.getIn(input, K_SKILLSET));
		AString skillset = (skillsetArg != null && !skillsetArg.isEmpty()) ? skillsetArg : DEFAULT_SKILLSET;

		// 1. Import each SKILL.md through the canonical op, collecting where each
		//    landed. A failed import fails the whole call before any agent exists.
		AVector<ACell> importedPaths = Vectors.empty();
		ACell skillsArg = RT.getIn(input, K_SKILLS);
		if (skillsArg != null) {
			AVector<ACell> skills = RT.ensureVector(skillsArg);
			if (skills == null) { job.fail("'skills' must be an array of SKILL.md sources"); return; }
			for (long i = 0; i < skills.count(); i++) {
				ACell entry = skills.get(i);
				AMap<AString, ACell> importInput;
				if (entry instanceof AString s) {
					importInput = Maps.of(Fields.SOURCE, s, K_SKILLSET, skillset);
				} else if (entry instanceof AMap<?, ?> m) {
					AMap<AString, ACell> em = (AMap<AString, ACell>) m;
					importInput = (em.get(K_SKILLSET) == null) ? em.assoc(K_SKILLSET, skillset) : em;
				} else {
					job.fail("Each 'skills' entry must be a source string or a map with 'source' or 'text'");
					return;
				}
				ACell res;
				try {
					res = engine.jobs().invokeInternal("v/ops/skills/import", importInput, ctx)
						.get(60, java.util.concurrent.TimeUnit.SECONDS);
				} catch (Exception e) {
					job.fail("Skill import failed for entry " + (i + 1) + ": " + describeFailure(e));
					return;
				}
				AString path = RT.ensureString(RT.getIn(res, Fields.PATH));
				if (path != null) importedPaths = importedPaths.conj(path);
			}
		}

		// 2. Build the create config: an optional caller-supplied base, plus the
		//    migrated system prompt, optional transition/model overrides, and a
		//    skillsets declaration that includes the directory the skills landed in
		//    (a directory under config.skills would be one broken skill, never walked).
		ACell configArg = RT.getIn(input, Fields.CONFIG);
		AMap<AString, ACell> config;
		if (configArg == null) config = Maps.empty();
		else if (configArg instanceof AMap<?, ?> cm) config = (AMap<AString, ACell>) cm;
		else { job.fail("'config' must be a map of agent configuration"); return; }

		AString systemPrompt = RT.ensureString(RT.getIn(input, K_SYSTEM_PROMPT));
		if (systemPrompt != null && !config.containsKey(K_SYSTEM_PROMPT)) {
			config = config.assoc(K_SYSTEM_PROMPT, systemPrompt);
		}
		AString[] passthrough = { Fields.OPERATION, K_LLM_OPERATION, K_MODEL };
		for (AString k : passthrough) {
			AString v = RT.ensureString(RT.getIn(input, k));
			if (v != null && !config.containsKey(k)) config = config.assoc(k, v);
		}
		AVector<ACell> skillsets = RT.ensureVector(config.get(K_SKILLSETS));
		if (skillsets == null) skillsets = Vectors.empty();
		if (!skillsets.contains(skillset)) skillsets = skillsets.conj(skillset);
		config = config.assoc(K_SKILLSETS, skillsets);

		// 3. Create the native agent through the canonical op (unused-name and
		//    config validation are enforced there, once).
		ACell created;
		try {
			created = engine.jobs().invokeInternal("v/ops/agent/create",
				Maps.of(Fields.AGENT_ID, agentId, Fields.CONFIG, config), ctx)
				.get(60, java.util.concurrent.TimeUnit.SECONDS);
		} catch (Exception e) {
			job.fail("Agent create failed: " + describeFailure(e)); return;
		}

		// 4. Return the created agent plus what was migrated into it.
		AMap<AString, ACell> result = (created instanceof AMap<?, ?> cr)
			? (AMap<AString, ACell>) cr : Maps.empty();
		result = result.assoc(K_IMPORTED_SKILLS, importedPaths).assoc(K_SKILLSET, skillset);
		job.setStatus(Status.STARTED);
		job.completeWith(result);
	}

	/**
	 * agent:fork — create a new agent from an existing agent's config + state.
	 *
	 * <p>Copies config and state; timeline is copied only if {@code includeTimeline}
	 * is true. Tasks, pending, and inbox are fresh; status is SLEEPING. Optional
	 * inline or reference config is merged on top of the source config.</p>
	 */
	private void handleFork(Job job, ACell input, RequestContext ctx) {
		if (RT.getIn(input, Fields.OVERWRITE) != null) {
			job.fail("agent:fork no longer supports overwrite; delete the target agent "
				+ "with remove=true, then fork it again");
			return;
		}
		AgentTarget sourceTarget = resolveAgentTarget(ctx, input, K_SOURCE_ID,
			Abilities.AGENT_FORK, false);
		AString sourceId = sourceTarget.agentId();
		requireNative(engine.getAgent(sourceTarget.ownerDID(), sourceId), "fork");

		// Resolve source agent
		User sourceUser = sourceTarget.user();
		Agent source = (sourceUser != null) ? sourceUser.agent(sourceId) : null;
		AMap<AString, ACell> sourceRecord = (source != null) ? source.getRecord() : null;
		if (sourceRecord == null) {
			job.fail("Source agent not found: " + sourceId); return;
		}
		if (Agent.TERMINATED.equals(Agent.status(sourceRecord))) {
			job.fail("Cannot fork TERMINATED agent: " + sourceId); return;
		}
		AgentTarget targetTarget = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_CREATE, true);
		AString agentId = targetTarget.agentId();

		// Resolve optional config override and merge on top of source config
		AMap<AString, ACell> overrideConfig;
		try {
			overrideConfig = parseConfigArg(RT.getIn(input, Fields.CONFIG), ctx);
		} catch (InvalidInputException e) {
			job.fail(e); return;
		}
		AMap<AString, ACell> sourceConfig = RT.ensureMap(
			sourceRecord.get(Agent.KEY_CONFIG));
		// A fork copies its source's caps, unrestricted included, unless the
		// override names others.
		AMap<AString, ACell> forkConfig = storedCaps((overrideConfig == null) ? sourceConfig
			: (sourceConfig != null ? Agent.mergeConfig(sourceConfig, overrideConfig) : overrideConfig), false);
		try {
			validateComposedConfig(forkConfig);
		} catch (InvalidInputException e) {
			job.fail(e);
			return;
		}
		// A fork holds its source's state, so one more open than a closed source is an opening of it
		requireOwnerToOpen(ctx, sourceTarget.ownerDID(), Admission.policy(sourceConfig), Admission.policy(forkConfig));

		ACell sourceState = sourceRecord.get(Agent.KEY_STATE);
		AVector<ACell> sourceTimeline = null;
		if (CVMBool.TRUE.equals(RT.getIn(input, K_INCLUDE_TIMELINE))) {
			sourceTimeline = RT.ensureVector(sourceRecord.get(Agent.KEY_TIMELINE));
		}

		// Fork is an exclusive create: replacement is delete(remove=true) + fork.
		User targetUser = targetTarget.user();
		Agent existing = targetUser.agent(agentId);
		if (existing != null && existing.exists()) {
			job.fail("Target agent already exists: " + agentId
				+ "; delete it with remove=true before forking into this name");
			return;
		}
		requireNewId(agentId);

		Agent target = targetUser.agents().createFork(agentId, forkConfig, sourceState, sourceTimeline,
			newController(ctx, input));
		if (target == null) {
			job.fail("Target agent already exists: " + agentId
				+ "; delete it with remove=true before forking into this name");
			return;
		}

		AMap<AString, ACell> result = identify(targetTarget, Maps.of(
			Fields.STATUS, target.getStatus(),
			K_FORKED_FROM, sourceId));

		job.setStatus(Status.STARTED);
		job.completeWith(result);
	}

	/**
	 * A pending envelope or task record with the request's provenance beside its
	 * content (COG-20 §4): the caller, and the request's route when something
	 * carried it ({@link RequestContext#getRoute}) — both from the request
	 * context only. The content is never read for provenance or rewritten with
	 * it.
	 */
	static AMap<AString, ACell> withProvenance(AMap<AString, ACell> record, RequestContext ctx) {
		return withRoute(record.assoc(Fields.CALLER, ctx.getAuthorityDID()), ctx);
	}

	/**
	 * {@code record} with {@code ctx}'s route. Every record written now carries
	 * one, so a record without a route is one recorded before routes named
	 * where their request started; a context no adapter stamped gives an empty
	 * route, which shows as unreadable, never as direct.
	 */
	private static AMap<AString, ACell> withRoute(AMap<AString, ACell> record, RequestContext ctx) {
		AVector<ACell> route = (ctx == null) ? null : ctx.getRoute();
		return record.assoc(Fields.ROUTE, (route == null) ? Vectors.empty() : route);
	}

	/**
	 * {@code records} as a view outside the agent's own runtime shows them: each
	 * without its route, which only the agent's {@code From} element shows
	 * (AGENT_CONTEXT.md §1.2).
	 */
	static AVector<ACell> withoutRoutes(AVector<ACell> records) {
		if (records == null) return null;
		AVector<ACell> out = records;
		for (long i = 0; i < records.count(); i++) {
			if (records.get(i) instanceof AMap<?, ?> m && m.containsKey(Fields.ROUTE)) {
				out = out.assoc(i, RT.ensureMap(m).dissoc(Fields.ROUTE));
			}
		}
		return out;
	}

	/**
	 * Whether an agent with this config takes tasks: only when it sets
	 * {@code acceptTasks: true} (AGENT_TASKS.md §2). An agent that does not is
	 * refused {@code agent:request}, and its cycles offer no task tools unless
	 * they carry a task it had queued before.
	 */
	public static boolean acceptsTasks(AMap<AString, ACell> config) {
		return config != null && CVMBool.TRUE.equals(config.get(K_ACCEPT_TASKS));
	}

	/**
	 * agent:request — submit a task to an agent.
	 *
	 * <p>The task is purely lattice data — no Job in JobManager. If {@code wait}
	 * is set, the virtual thread blocks on the run cycle's completion future
	 * and extracts the task result.</p>
	 */
	private void handleRequest(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_REQUEST, false);
		AString agentId = target.agentId();
		ACell outputPathCell = RT.getIn(input, Fields.OUTPUT_PATH);
		AString outputPath = RT.ensureString(outputPathCell);
		if (outputPathCell != null
				&& (outputPath == null || outputPath.toString().trim().isEmpty())) {
			job.fail("outputPath must be a non-empty string");
			return;
		}
		// A request made in no other job's scope has only its own scratch for t/
		if (outputPath != null && java.util.Objects.equals(job.getID(), CoviaAdapter.scratchJob(ctx, outputPath))) {
			job.fail(OUTPUT_PATH_OWN_SCRATCH);
			return;
		}

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		if (failIfSuspended(job, agent, agentId)) return;
		if (externalTurn(job, ctx, target, agent, "request", input)) return;
		// Refused before any session, task or adapter data exists for it.
		if (!acceptsTasks(agent.getConfig())) {
			throw new UnsupportedException(TASKS_NOT_ACCEPTED.formatted(agentId));
		}

		// Mint or reuse a session for this request. Stage 1 scaffold — the
		// sid is recorded on the task row and returned in the response
		// envelope, but the transition function does not yet consume it.
		// Build canonical taskdata map: {input, caller, created, sessionId, responseSchema?}
		// Task rows are transient — status/result/error live on the Job record
		// and in the agent timeline's taskResults snapshot. Per-task t/ scratch
		// is that Job's, kept with its entry while the task is open, not on this
		// queue row.
		//
		// Task ID == caller's Job ID. There is no separate task identifier:
		// the request Job is the system of record, and the task entry in the
		// agent's tasks Index is the in-flight instruction keyed by that same
		// ID. The run loop completes the task by completing the Job retrieved
		// via {@code engine.jobs().getJob(taskId)} — no parallel pending-Jobs
		// map is maintained.
		Blob taskId = job.getID();
		ACell taskInput = RT.getIn(input, Fields.INPUT);
		// A task without instructions is refused here, before it is queued
		if (taskInput == null) throw new InvalidInputException(REQUIRED_FIELD.formatted(Fields.INPUT));
		ACell responseSchema = RT.getIn(input, Fields.RESPONSE_SCHEMA);
		// strict is the requester's opt-in to completion-time schema
		// enforcement (#376). Default (absent/false) keeps the schema
		// advisory so agents can freestyle.
		ACell strictCell = RT.getIn(input, Fields.STRICT);
		boolean strict = CVMBool.TRUE.equals(strictCell);
		if (strict && !(responseSchema instanceof AMap)) {
			job.fail("strict requires a responseSchema to enforce");
			return;
		}
		SessionSpec session = resolveOrMintSession(job, input, ctx, target);
		if (session == null) return;
		Blob sid = session.id();
		AMap<AString, ACell> taskData = withProvenance(Maps.of(
			Fields.INPUT,      taskInput,
			Fields.CREATED,    engine.currentTimestamp(),
			Fields.SESSION_ID, sid), ctx);
		if (responseSchema instanceof AMap) {
			taskData = taskData.assoc(Fields.RESPONSE_SCHEMA, responseSchema);
			if (strict) taskData = taskData.assoc(Fields.STRICT, CVMBool.TRUE);
		}
		// What the request leaves for its task is kept before the task is queued: a
		// loop already running may take the task, and finish the job, at once.
		// Where the task is queued, for cancelIn: no cancel can find a queued task
		// and not know where it is
		engine.jobs().updateAdapterData(job, kept -> kept
			.assoc(Fields.OWNER, target.ownerDID())
			.assoc(Fields.AGENT_ID, agentId));
		// The session, on the task Job so consumers can recover it for the task's
		// whole lifecycle (the A2A layer maps A2A contextId = session). As for a
		// chat, a request then refused names the session it asked for.
		job.update(data -> AccessControl.recordAsk(data, ctx, agentId, target.address(), sid));
		// The request completes by writing to its outputPath as its caller, in the
		// state the request Job keeps (JobManager.callerContext), not the worker's task
		if (outputPath != null) outputContexts.put(taskId, ctx);

		boolean queued = false;
		try {
			Agent.SessionIntake intake = agent.addTaskInSession(sid,
				ctx.getAuthorityDID(), session.mint(), taskId, taskData,
				true, namer(ctx));
			if (intake == Agent.SessionIntake.MINT_ON_EXISTING) {
				job.fail(MINT_ON_EXISTING);
				return;
			}
			if (unknownSession(job, session, intake)) return;
			if (intake != Agent.SessionIntake.APPLIED) {
				job.fail("Agent no longer exists: " + agentId);
				return;
			}
			queued = true;
		} finally {
			if (!queued) outputContexts.remove(taskId);
		}
		if (job.isFinished()) {
			// Answered already, or cancelled before the task was queued: then
			// nothing else will take it out
			discardFinishedTask(agent, taskId);
			outputContexts.remove(taskId);
			return;
		}

		// Each accepted request guarantees a processing attempt, so bypass the
		// optional-work launch gate.
		wakeAgent(target.ownerDID(), agentId);
	}

	/**
	 * Takes a request's task out of the queue in the transaction that cancels
	 * its Job, so the agent never runs work nobody is waiting for. A request Job
	 * that finishes any other way does so through the run loop, which removes
	 * the task itself; {@code agent:cancelTask} takes the task first, so this
	 * finds nothing.
	 */
	@Override
	public void cancelIn(VenueState draft, Job job, AMap<AString, ACell> adapterData) {
		if (adapterData == null) return;
		AString owner = RT.ensureString(adapterData.get(Fields.OWNER));
		AString agentId = RT.ensureString(adapterData.get(Fields.AGENT_ID));
		if (owner == null || agentId == null) return;
		User user = draft.users().user(owner);
		Agent agent = (user == null) ? null : user.agent(agentId);
		if (agent != null) draft.discardFinishedTask(agent, job.getID());
	}

	/** Cancelling a job ends everything this adapter is doing for it, a turn that is answering it included. */
	@Override
	public void stop(Job job) {
		Blob id = job.getID();
		outputContexts.remove(id);
		// A request cancelled directly may have lost its wake in cancelIn.
		if (!engine.isClosing()) engine.gridScheduler().scheduleChanged();
		AString error = RT.ensureString(job.getData().get(Fields.ERROR));
		String reason = (error == null) ? null : error.toString();
		Cancellation query = queryCancellations.remove(id);
		if (query != null) query.cancel(reason);
		activeChats.forEach((key, sessions) -> sessions.forEach((sid, chats) -> {
			if (chats.remove(id, job)) withdrawChat(key, sid, id);
		}));
		// Shutdown cancels what it cannot keep; a cycle it interrupts is not one
		// a caller stopped, and the restart settles it
		if (!engine.isClosing()) activeSteps.forEach((key, step) -> {
			if (step.ask != null && id.equals(step.ask)) stopTurn(key, step, reason);
		});
		try {
			externalAgents().stop(job);
		} finally {
			super.stop(job);
		}
	}

	/** Takes a cancelled chat's message out of its session's queue, when no cycle has taken it yet. */
	private void withdrawChat(AgentKey key, Blob sid, Blob chatId) {
		Agent agent = engine.getAgent(key.owner(), key.id());
		if (agent != null && agent.session(sid).getRecord() != null) agent.session(sid).removePendingJob(chatId);
	}

	/** Stops one running turn, leaving its agent to carry on. Returns false when it had already finished. */
	private boolean stopTurn(AgentKey key, ActiveStep step, String reason) {
		if (!step.request(new CycleStop(reason, true))) return false;
		Agent agent = engine.getAgent(key.owner(), key.id());
		if (agent != null) agent.revokeClaim(step.claim);
		endTurn(key, step, reason);
		return true;
	}

	/** Ends the work of a turn whose claim is revoked, calls that outlasted their time limit included. */
	private void endTurn(AgentKey key, ActiveStep step, String reason) {
		step.endWork();
		for (Job call : step.outlasting()) dropCall(key.owner(), key.id(), call, reason);
	}

	private void handleMessage(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_MESSAGE, false);
		AString agentId = target.agentId();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;

		ACell messageContent = RT.getIn(input, Fields.MESSAGE);
		if (messageContent == null) { job.fail(REQUIRED_FIELD.formatted(Fields.MESSAGE)); return; }
		ACell taskValue = RT.getIn(input, Fields.TASK_ID);
		Blob taskId = null;
		if (taskValue != null) {
			taskId = parseId(taskValue);
			if (taskId == null) throw new InvalidInputException(INVALID_TASK_ID + taskValue);
			engine.jobs().requireAccess(taskId, ctx, null, Abilities.JOB_MESSAGE);
		}

		if (externalAgents().isExternal(agent)) {
			if (failIfSuspended(job, agent, agentId)) return;
			Blob sid = parseId(RT.getIn(input, Fields.SESSION_ID));
			if (sid == null && taskId != null) {
				Job parent = engine.jobs().getJob(taskId);
				if (parent != null) sid = Ids.stored(parent.getData().get(Fields.SESSION_ID));
			}
			if (sid == null) throw new InvalidStateException(ExternalAgents.NO_ACTIVE_TURN);
			if (taskId == null && namer(ctx) != null && !agent.mayAddTo(sid, namer(ctx))) {
				job.fail(UNKNOWN_SESSION_CODE, QUERY_UNKNOWN_SESSION);
				return;
			}
			externalAgents().deliver(agent, taskId, sid, messageContent);
			job.setStatus(Status.STARTED);
			job.completeWith(identify(target, Maps.of(Fields.SESSION_ID, sid,
				Strings.intern("delivered"), CVMBool.TRUE)));
			return;
		}

		SessionSpec session = null;
		Blob sid;
		if (taskId != null) {
			sid = Task.sessionId(agent.getTasks().get(taskId));
			if (sid == null) { job.fail(TASK_NOT_FOUND + taskId); return; }
			ACell suppliedSid = RT.getIn(input, Fields.SESSION_ID);
			if (suppliedSid != null) {
				Blob supplied = parseId(suppliedSid);
				if (supplied == null) { job.fail("Invalid sessionId format: " + suppliedSid); return; }
				if (!sid.equals(supplied)) {
					job.fail("contextId does not match task session");
					return;
				}
			}
		} else {
			session = resolveOrMintSession(job, input, ctx, target);
			if (session == null) return;
			sid = session.id();
		}

		// Wrap message with caller provenance; the task or session it queues on says where it belongs
		AMap<AString, ACell> envelope = withProvenance(Maps.of(Fields.MESSAGE, messageContent), ctx);
		if (taskId != null) {
			AString messageId = RT.ensureString(RT.getIn(messageContent, Fields.MESSAGE_ID));
			if (!agent.appendTaskContinuation(taskId, sid, envelope, messageId)) {
				job.fail(TASK_CLOSED + taskId);
				return;
			}
		} else {
			Agent.SessionIntake intake = agent.appendSessionPending(sid,
				ctx.getAuthorityDID(), session.mint(), queued(envelope), true,
				namer(ctx));
			if (intake == Agent.SessionIntake.MINT_ON_EXISTING) {
				job.fail(MINT_ON_EXISTING);
				return;
			}
			if (unknownSession(job, session, intake)) return;
			if (intake != Agent.SessionIntake.APPLIED) {
				job.fail("Agent no longer exists: " + agentId);
				return;
			}
		}
		wakeAgent(target.ownerDID(), agentId);

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(
			Fields.SESSION_ID, sid,
			Fields.DELIVERED,  CVMBool.TRUE)));
	}

	public static final String DELIVERY_JOB_UNAVAILABLE = "Session delivery Job is no longer active";
	public static final String LOCAL_DELIVERY_REQUIRED = "Atomic session delivery requires a local agent";

	/**
	 * agent:chat — synchronous request for the agent's next response on a
	 * session. Registers a response waiter, appends the message to the
	 * session's pending vector and wakes the agent. The Job stays PENDING
	 * until a cycle takes the message, and is STARTED from then until the run
	 * loop completes it from a transition's {@code response} (see
	 * {@link #executeRunLoop}).
	 *
	 * <p>A2A {@code message/send} analogue. Unlike {@code agent:request},
	 * which puts work in the {@code tasks} Index and requires explicit
	 * {@code agent:complete-task}, the chat path is naturally completed by
	 * whatever the agent next emits as its response on the session.</p>
	 *
	 * <p>Session resolution rules (chat-strict, §5.5):</p>
	 * <ul>
	 *   <li>{@code sessionId} omitted → mint a new session</li>
	 *   <li>{@code sessionId} present + known → continue that session</li>
	 *   <li>{@code sessionId} present + unknown → fail</li>
	 * </ul>
	 *
	 * <p>Several chats may await the same session. Each is taken by a cycle of
	 * its own, whose reply completes it. A trusted SessionDelivery participant
	 * can commit delivery bookkeeping with intake, before the agent wakes.</p>
	 */
	private void handleChat(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_MESSAGE, false);
		AString agentId = target.agentId();

		ACell messageContent = RT.getIn(input, Fields.MESSAGE);
		if (messageContent == null) { job.fail(REQUIRED_FIELD.formatted(Fields.MESSAGE)); return; }

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		if (failIfSuspended(job, agent, agentId)) return;
		if (ctx.getSessionDelivery() != null && externalAgents().isExternal(agent)) {
			job.fail(LOCAL_DELIVERY_REQUIRED);
			return;
		}
		if (externalTurn(job, ctx, target, agent, "chat", input)) return;

		SessionSpec session = resolveSessionForChat(job, input, ctx, target);
		if (session == null) return;
		Blob sid = session.id();

		// Chats are not serialised: register this one as a waiter on the session
		// keyed by its own Job id, alongside any already awaiting. Its message
		// queues below like any other; the cycle that takes it marks the Job
		// STARTED, and a response (in the run loop) resolves every waiter that
		// is STARTED, so registering before queuing never lets an earlier reply
		// answer this chat. Cancelling drops the waiter (stop), so a caller
		// cancelling their own Job stops awaiting at once.
		AgentKey chatKey = target.key();
		ConcurrentHashMap<Blob, Job> agentChats = activeChats
			.computeIfAbsent(chatKey, k -> new ConcurrentHashMap<>())
			.computeIfAbsent(sid, k -> new ConcurrentHashMap<>());
		agentChats.put(job.getID(), job);
		if (job.isFinished()) agentChats.remove(job.getID(), job);

		// The envelope carries the chat Job id for provenance — turns minted
		// from it keep the id, tying conversation content back to the job.
		ACell envelope = withProvenance(Maps.of(
			Fields.MESSAGE,    messageContent,
			Fields.JOB_ID,     job.getID()), ctx);
		// Local delivery includes provenance in the admission transaction below.
		if (ctx.getSessionDelivery() == null) job.update(data ->
			AccessControl.recordAsk(data, ctx, agentId, target.address(), sid));
		Agent.SessionIntake intake;
		try {
			intake = appendChatInput(job, agent, target, session, envelope, ctx);
		} catch (Throwable failure) {
			agentChats.remove(job.getID(), job);
			throw failure;
		}
		if (intake == null) {
			// A duplicate delivery must neither append a second input nor await a reply.
			agentChats.remove(job.getID(), job);
			job.completeWith(Maps.of(Fields.SESSION_ID, sid));
			return;
		}
		if (intake != Agent.SessionIntake.APPLIED) {
			agentChats.remove(job.getID(), job);
			if (intake == Agent.SessionIntake.MINT_ON_EXISTING) {
				job.fail(MINT_ON_EXISTING);
			} else if (session.supplied()) {
				job.fail(UNKNOWN_SESSION_CODE, CHAT_UNKNOWN_SESSION.formatted(sid));
			} else {
				job.fail("Agent no longer exists: " + agentId);
			}
			return;
		}

		if (ctx.getSessionDelivery() != null) {
			return; // deliverSession owns the durability barrier and wake outside Job dispatch.
		}
		if (job.isFinished()) {
			// Cancelled before its message was queued: nothing else will take it out
			withdrawChat(chatKey, sid, job.getID());
			return;
		}

		// Each accepted chat guarantees a processing attempt, so bypass the
		// optional-work launch gate.
		wakeAgent(target.ownerDID(), agentId);
	}

	/** The common VenueState root contains the agent and adapter-owned receipts.
	 * Native transactions publish the input, receipt and session mapping together. */
	private Agent.SessionIntake appendChatInput(Job job, Agent agent, AgentTarget target,
			SessionSpec session, ACell envelope, RequestContext ctx) {
		if (ctx.getSessionDelivery() == null) return agent.appendSessionPending(session.id(),
			ctx.getAuthorityDID(), session.mint(), envelope, !session.supplied(), namer(ctx));
		ChatIntake taken;
		try {
			taken = engine.getVenueState().transact(draft -> {
				var owner = draft.users().user(target.ownerDID());
				var current = owner == null ? null : owner.agent(target.agentId());
				if (current == null || current.isStopped()) {
					return new ChatIntake(Agent.SessionIntake.MISSING, null);
				}
				var intake = current.appendSessionPending(session.id(), ctx.getAuthorityDID(),
					session.mint(), envelope, !session.supplied(), namer(ctx));
				if (intake != Agent.SessionIntake.APPLIED) return new ChatIntake(intake, null);
				if (!ctx.getSessionDelivery().accept(draft, session.id(), job.getID())) throw new DuplicateSessionDelivery();
				Runnable changed = ((covia.venue.VenueJob) job).updateIn(draft, data ->
					AccessControl.recordAsk(data, ctx, target.agentId(), target.address(), session.id()));
				if (changed == null) throw new InvalidStateException(DELIVERY_JOB_UNAVAILABLE);
				return new ChatIntake(intake, changed);
			});
		} catch (DuplicateSessionDelivery duplicate) {
			// Discard the private draft, including its speculative session append.
			if (ctx.getSessionDelivery() instanceof Delivery delivery) delivery.duplicate = true;
			return null;
		}
		if (taken.notification() != null) taken.notification().run();
		if (taken.intake() == Agent.SessionIntake.APPLIED
				&& ctx.getSessionDelivery() instanceof Delivery delivery) delivery.taken = true;
		return taken.intake();
	}

	/** A delivered chat's intake, and the notification its job's update runs after commit, or null. */
	private record ChatIntake(Agent.SessionIntake intake, Runnable notification) {}

	@SuppressWarnings("serial")
	private static final class DuplicateSessionDelivery extends RuntimeException { }

	/**
	 * Runs an independent transition against a conversation snapshot. The query
	 * owns no durable session, task, or run-loop slot, and never merges its
	 * transition output back into the agent. Configured tools still execute
	 * normally under the agent's identity and capability scope.
	 */
	private void handleQuery(Job job, ACell input, RequestContext ctx) {
		QuerySnapshot snapshot = querySnapshot(job, input, ctx, Abilities.AGENT_MESSAGE, false);
		if (snapshot == null) return;
		ACell message = RT.getIn(input, Fields.MESSAGE);
		if (message == null) { job.fail(QUERY_MESSAGE_REQUIRED); return; }
		boolean includeSteps = CVMBool.TRUE.equals(RT.getIn(input, K_INCLUDE_STEPS));
		job.start(() -> completeFromJobFuture(job,
			queryTransition(job, snapshot, message, ctx).thenApply(output -> {
				if (!includeSteps) return output.get(Fields.RESPONSE);
				return queryDetails(output, true);
			})));
	}

	/** Summaries are session metadata: no summary turn is appended to the conversation. */
	private void handleSummarise(Job job, ACell input, RequestContext ctx, AMap<AString, ACell> meta) {
		QuerySnapshot snapshot = querySnapshot(job, input, ctx, Abilities.AGENT_WRITE, true);
		if (snapshot == null) return;
		ACell instructionValue = RT.getIn(meta, Fields.OPERATION, K_INSTRUCTION);
		AString instruction = (instructionValue == null) ? Strings.create(DEFAULT_SUMMARISE_INSTRUCTION)
			: RT.ensureString(instructionValue);
		if (instruction == null || instruction.toString().isBlank()) {
			job.fail(SUMMARISE_INVALID_INSTRUCTION);
			return;
		}
		AMap<AString, ACell> cached = Session.sessionSummary(snapshot.session(), instruction);
		boolean includeSteps = CVMBool.TRUE.equals(RT.getIn(input, K_INCLUDE_STEPS));
		if (Session.summaryCovers(cached, Session.sessionTurnCount(snapshot.session()))) {
			job.start(() -> job.completeWith(cached));
			return;
		}
		job.start(() -> completeFromJobFuture(job,
			queryTransition(job, snapshot, instruction, ctx).thenApply(output -> {
				if (job.isFinished()) throw new java.util.concurrent.CancellationException();
				AMap<AString, ACell> saved = snapshot.agent().saveSessionSummary(
					snapshot.sessionId(), snapshot.session(), instruction, queryDetails(output, includeSteps));
				if (saved == null) throw new ConflictException(SUMMARISE_UNAVAILABLE);
				return saved;
			})));
	}

	private static AMap<AString, ACell> queryDetails(AMap<AString, ACell> output, boolean includeSteps) {
		AMap<AString, ACell> result = Maps.of(Fields.RESPONSE, output.get(Fields.RESPONSE));
		if (includeSteps) result = result.assoc(Fields.STEPS, CycleRecord.steps(output.get(Fields.CYCLE)));
		ACell tokens = output.get(Fields.TOKENS);
		return (tokens != null) ? result.assoc(Fields.TOKENS, tokens) : result;
	}

	private record QuerySnapshot(AgentTarget target, Agent agent, AMap<AString, ACell> record,
			AString operation, Blob sessionId, AMap<AString, ACell> session) {}

	private QuerySnapshot querySnapshot(Job job, ACell input, RequestContext ctx,
			AString ability, boolean sessionRequired) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID, ability, false);
		Agent agent = lookupAgent(job, target);
		if (agent == null || failIfSuspended(job, agent, target.agentId())) return null;
		requireNative(agent, "query/summarise");

		// One immutable record supplies config, state and session, even if the
		// live agent is concurrently accepting work or advancing a conversation.
		AMap<AString, ACell> record = agent.getRecord();
		AString operation = Agent.transitionOperation(record);
		if (operation == null) { job.fail(QUERY_NO_OPERATION); return null; }
		AMap<AString, ACell> session = Maps.empty();
		ACell sessionId = RT.getIn(input, Fields.SESSION_ID);
		Blob sid = null;
		if (sessionRequired && sessionId == null) { job.fail(SUMMARISE_SESSION_REQUIRED); return null; }
		if (sessionId != null) {
			sid = parseId(sessionId);
			if (sid == null) { job.fail(QUERY_INVALID_SESSION); return null; }
			session = RT.ensureMap(RT.getIn(record, Agent.KEY_SESSIONS, sid));
			if (session == null) { job.fail(UNKNOWN_SESSION_CODE, QUERY_UNKNOWN_SESSION); return null; }
		}
		return new QuerySnapshot(target, agent, record, operation, sid, session);
	}

	/** The shared local-conversation invocation used by query and summarise. */
	private CompletableFuture<AMap<AString, ACell>> queryTransition(Job job, QuerySnapshot query,
			ACell message, RequestContext ctx) {
		AMap<AString, ACell> session = query.session();
		AVector<ACell> frames = RT.ensureVector(session.get(Fields.FRAMES));
		if (frames != null && !frames.isEmpty()) {
			// A running goal-tree may have child frames or an unanswered tool
			// call. Read only its root conversation and repair the local copy;
			// never resume its child work or claim its session epoch.
			frames = GoalTreeContext.repairDanglingToolCalls(frames.slice(0, 1),
				Strings.create(QUERY_PENDING_TOOL));
		}
		AVector<ACell> messages = Vectors.of(withProvenance(Maps.of(Fields.MESSAGE, message), ctx));
		// An ephemeral conversation tier lets tools load context locally even
		// without a supplied session. Do not copy its id, pending inbox or tasks.
		AMap<AString, ACell> snapshot = Maps.of(
			Fields.FRAMES, frames, Fields.LOADS, session.get(Fields.LOADS),
			Agent.KEY_PENDING, messages);
		AMap<AString, ACell> transitionInput = Maps.of(
			Fields.AGENT_ID, query.target().agentId(),
			Agent.KEY_CONFIG, configIn(query.record(), session),
			Agent.KEY_STATE, query.record().get(Agent.KEY_STATE),
			Fields.MESSAGES, messages, Fields.SESSION, snapshot);

		Cancellation cancelled = new Cancellation();
		Blob jobId = job.getID();
		queryCancellations.put(jobId, cancelled);
		if (job.isFinished()) {
			queryCancellations.remove(jobId, cancelled);
			cancelled.cancel(null);
		} else {
			job.future().whenComplete((r, e) -> queryCancellations.remove(jobId, cancelled));
		}
		// The harness's own context, as in the run loop: caller proofs and
		// session/task/cycle scopes must not leak into this independent run.
		RequestContext queryCtx = harnessContext(query.target()).withCancellation(cancelled);
		CompletableFuture<ACell> transition = engine.jobs().invokeInternal(
			query.operation(), transitionInput, queryCtx);
		runs(job, transition);
		return transition.thenApply(result -> {
			AMap<AString, ACell> tokens = RT.ensureMap(RT.getIn(result, Fields.TOKENS));
			if (tokens != null) attachTokens(job, tokens);
			ACell error = RT.getIn(result, Fields.ERROR);
			if (error != null) throw new JobFailedException(error.toString());
			AMap<AString, ACell> output = RT.ensureMap(result);
			if (output == null || !output.containsKey(Fields.RESPONSE)) {
				throw new JobFailedException(QUERY_NO_RESPONSE);
			}
			return output;
		});
	}

	/**
	 * Fallback kick to nudge the agent's run loop. <b>Not a result-getter.</b>
	 *
	 * <p>Trigger carries no payload and makes no guarantee about what the
	 * agent produces — it only guarantees the run loop gets a cycle (subject
	 * to the usual gates). Callers who want a response should submit work
	 * via {@code agent:request} / {@code agent:chat} and wait on the
	 * returned Job. Use trigger only when normal intake isn't enough — e.g.
	 * after a manual state edit, for diagnostics, or to resume a stuck agent.
	 *
	 * <p>The {@code wait} param controls how long this call blocks, not what
	 * is awaited. With the non-blocking run loop, a "completed" wait means
	 * the current cycle has either quiesced (SLEEPING) or yielded on an
	 * async transition op (still RUNNING). It does not mean the agent's
	 * task/chat work is done.
	 */
	private void handleTrigger(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_REQUEST, false);
		AString agentId = target.agentId();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "trigger");
		if (failIfSuspended(job, agent, agentId)) return;

		// Trigger never creates a session. A supplied sessionId is resolved
		// and echoed back; if none is supplied the trigger runs unsessioned.
		Blob sid = null;
		ACell sidCell = RT.getIn(input, Fields.SESSION_ID);
		if (sidCell != null) {
			sid = parseId(sidCell);
			if (sid == null) { job.fail("Invalid sessionId format: " + sidCell); return; }
		}

		boolean force = parseForce(input);
		boolean woken = force && recordTriggerWake(target, agent, ctx);
		CompletableFuture<ACell> completion = wakeAgent(target.ownerDID(), agentId);
		if (completion == null) {
			// force=true (the default) keeps the historical "must start" contract,
			// met when a run took the wake and ended before this could join it.
			boolean ran = woken && !agent.isStopped() && !agent.hasDueWake(engine.currentTimestamp().longValue());
			if (force && !ran) {
				AString transitionOp = resolveTransitionOp(target.ownerDID(), agentId);
				if (transitionOp == null) {
					job.fail("Cannot start agent '" + agentId
						+ "': config.operation is missing or invalid; fix it with agent:update");
				} else {
					job.fail("Cannot start agent '" + agentId + "': status is " + agent.getStatus()
						+ "; inspect with agent:info");
				}
				return;
			}
			// An idle agent is not an error: return a snapshot.
			AMap<AString, ACell> snap = identify(target, Maps.of(
				Fields.STATUS, observableStatus(target.ownerDID(), agentId, agent)));
			job.completeWith((sid != null) ? snap.assoc(Fields.SESSION_ID, sid) : snap);
			return;
		}

		// Default wait=true: block until the loop drains all work and the
		// completion future resolves. This is a blocking wait on the run
		// loop, NOT a result-await — the caller gets a status snapshot,
		// not agent output. For output, wait on the task/chat Job returned
		// by agent:request / agent:chat.
		long waitMs = parseWaitMs(input);
		if (waitMs == 0 && RT.getIn(input, Fields.WAIT) == null) waitMs = -1;
		// The agent triggering itself while its loop runs returns at once:
		// its cycle may be the caller, and no wait on the loop ends before it does
		if (isOwnLiveLoop(target.ownerDID(), agentId, ctx.getAuthorityDID())) waitMs = 0;

		AMap<AString, ACell> running = identify(target, Maps.of(
			Fields.STATUS, Agent.RUNNING));
		if (sid != null) running = running.assoc(Fields.SESSION_ID, sid);
		final Blob session = sid;
		if (waitMs != 0) completion = untilWakeTaken(target.ownerDID(), agentId, completion);
		awaitRunCompletion(job, completion, waitMs, running,
			result -> (session != null) ? annotateWithSession(result, session) : result);
	}

	/**
	 * Adds a {@code sessionId} entry to a map-typed run result; returns the
	 * cell unchanged if it is not a map (e.g. null or unexpected shape).
	 */
	@SuppressWarnings("unchecked")
	private static ACell annotateWithSession(ACell result, Blob sessionId) {
		if (!(result instanceof AMap)) return result;
		AMap<AString, ACell> m = (AMap<AString, ACell>) result;
		if (m.containsKey(Fields.SESSION_ID)) return m;
		return m.assoc(Fields.SESSION_ID, sessionId);
	}

	private void handleInfo(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Capability.CRUD_READ, false);
		Agent agent = (target.user() != null) ? target.user().agent(target.agentId()) : null;
		if (agent == null || agent.getRecord() == null) {
			job.fail("Agent not found: " + target.address()); return;
		}

		job.setStatus(Status.STARTED);
		job.completeWith(buildAgentSummary(target, agent));
	}

	/**
	 * Job-free read: the caller's agent summary (the {@code agent:info} payload),
	 * or {@code null} if the caller has no such agent. Shared by {@code agent:info}
	 * and the job-free {@code GET /api/v1/agents/{id}} route (#180).
	 */
	public AMap<AString, ACell> agentInfo(RequestContext ctx, AString agentId) {
		AgentTarget target = resolveAgentTarget(ctx, agentId, Capability.CRUD_READ, false);
		User user = target.user();
		if (user == null) return null;
		Agent agent = user.agent(target.agentId());
		if (agent == null || agent.getRecord() == null) return null;
		return buildAgentSummary(target, agent);
	}

	/**
	 * Builds the {@code agent:info} summary from a resolved agent — a lightweight
	 * view of what is stored, worked out without resolving or running anything;
	 * full state, history, and timeline are read via
	 * {@code covia:read path=g/<agentId>/state} etc.
	 */
	private AMap<AString, ACell> buildAgentSummary(AgentTarget target, Agent agent) {
		AString agentId = target.agentId();
		AMap<AString, ACell> record = agent.getRecord();
		AVector<?> timeline = agent.getTimeline();
		Index<Blob, ACell> tasks = agent.getTasks();

		AMap<AString, ACell> summary = identify(target, Maps.of(
			Fields.STATUS, observableStatus(target.ownerDID(), agentId, agent),
			Fields.AWAITING, awaitingSummary(record),
			Fields.CONTROLLER, agent.getController(),
			Fields.CONFIG, shownConfig(record.get(Agent.KEY_CONFIG))));

		ACell definition = Agent.definition(record);
		if (definition != null) summary = summary.assoc(Agent.KEY_AGENT, definition);
		if (timeline != null) summary = summary.assoc(Strings.intern("timelineLength"), CVMLong.create(timeline.count()));
		if (tasks != null) summary = summary.assoc(Strings.intern("tasks"), CVMLong.create(tasks.count()));
		AString error = Agent.error(record);
		if (error != null) summary = summary.assoc(Agent.KEY_ERROR, error);
		AMap<AString, ACell> suspension = Agent.suspension(record);
		if (suspension != null) summary = summary.assoc(Agent.KEY_SUSPENSION, suspension);
		return summary;
	}

	/** Only visits this agent's pending job IDs; never scans venue jobs or history. */
	private AMap<AString, ACell> awaitingSummary(AMap<AString, ACell> record) {
		long input = 0, auth = 0;
		if (record.get(Agent.KEY_PENDING) instanceof Index<?, ?> pending) {
			for (var entry : pending.entrySet()) {
				if (!(entry.getKey() instanceof Blob id)) continue;
				Job job = engine.jobs().getJob(id);
				if (job == null) continue;
				AString status = job.getStatus();
				if (Status.INPUT_REQUIRED.equals(status)) input++;
				else if (Status.AUTH_REQUIRED.equals(status)) auth++;
			}
		}
		return Maps.of(Fields.INPUT, CVMLong.create(input), Fields.AUTH, CVMLong.create(auth));
	}

	/**
	 * Dispatches {@code agent:context} to the configured transition adapter.
	 *
	 * <p>Looks up the agent's transition operation, resolves its adapter, and
	 * if the adapter implements {@link ContextInspectable}, asks it to assemble
	 * the context for the hypothetical call described by the input. Adapters
	 * that do not declare context inspection support cause the call to fail
	 * with a clear message — AgentAdapter holds no opinion on what a context
	 * "looks like".</p>
	 */
	private void handleContext(Job job, ACell input, RequestContext ctx) {
		Inspectable target = inspectable(job, input, ctx, Capability.CRUD_READ);
		if (target == null) return;
		AMap<AString, ACell> report = target.adapter().inspectContext(target.inspection(), target.ctx());

		// Session token totals (#217): measured usage accumulated on
		// meta.tokens, so an inspector sees real counts instead of estimating.
		ACell sessionTokens = RT.getIn(target.inspection().session(), Strings.intern("meta"), Fields.TOKENS);
		if (sessionTokens != null) report = report.assoc(K_SESSION_TOKENS, sessionTokens);

		job.setStatus(Status.STARTED);
		job.completeWith(report);
	}

	/**
	 * {@code agent:step}: the same hypothetical call, stepped one harness
	 * iteration forward on the supplied model reply. The reply's tool calls
	 * run for real under the agent's authority — the point: routes, capability
	 * checks and timeouts exactly as live; the agent's own state is untouched.
	 */
	private void handleStep(Job job, ACell input, RequestContext ctx) {
		// Stepping runs the agent's tools as the caller chooses, with no model
		// between: administering the agent, which no admission to talk covers.
		Inspectable target = inspectable(job, input, ctx, Abilities.ADMIN_AGENT);
		if (target == null) return;
		AMap<AString, ACell> assistant;
		try {
			assistant = AbstractLLMAdapter.stepAssistant(RT.getIn(input, K_ASSISTANT));
		} catch (InvalidInputException e) {
			job.fail(e.getMessage());
			return;
		}
		if (assistant == null) { job.fail("assistant is required — the model reply to step through"); return; }
		job.setStatus(Status.STARTED);
		job.completeWith(target.adapter().stepContext(target.inspection(), assistant, target.ctx()));
	}

	/** The resolved target of an inspection op: the adapter, the call, and the context it runs under. */
	private record Inspectable(ContextInspectable adapter, ContextInspectable.Inspection inspection,
			RequestContext ctx) {}

	/**
	 * Resolves the agent named by the input and the hypothetical call it
	 * describes — inbox message(s), pending results, a task, a session — for
	 * the agent's transition adapter, which must be {@link ContextInspectable}.
	 * Fails the job and returns null when any part does not resolve.
	 */
	@SuppressWarnings("unchecked")
	private Inspectable inspectable(Job job, ACell input, RequestContext ctx, AString ability) {
		AgentTarget agentTarget = resolveAgentTarget(ctx, input, Fields.AGENT_ID, ability, false);
		// A deleted agent is not there to inspect or step, as for every other operation.
		Agent agent = lookupAgent(job, agentTarget);
		if (agent == null) return null;

		requireNative(agent, "context/step");
		AMap<AString, ACell> record = agent.getRecord();
		AMap<AString, ACell> recordConfig = (record.get(Agent.KEY_CONFIG) instanceof AMap m)
			? (AMap<AString, ACell>) m : null;
		ACell state = record.get(Agent.KEY_STATE);

		AString operation = Agent.transitionOperation(record);
		if (operation == null) { job.fail("Agent has no transition operation configured"); return null; }

		// Resolve the adapter that handles the agent's transition operation.
		RequestContext agentCtx = harnessContext(agentTarget);
		covia.grid.Asset asset = engine.resolveAsset(operation, agentCtx);
		if (asset == null) { job.fail("Could not resolve agent's operation: " + operation); return null; }
		AString adapterRef = RT.ensureString(RT.getIn(asset.meta(), Fields.OPERATION, Fields.ADAPTER));
		if (adapterRef == null) { job.fail("Agent's operation has no adapter: " + operation); return null; }
		String adapterName = adapterRef.toString();
		int colon = adapterName.indexOf(':');
		if (colon >= 0) adapterName = adapterName.substring(0, colon);
		AAdapter target = engine.getAdapter(adapterName);
		if (!(target instanceof ContextInspectable inspectable)) {
			job.fail("Adapter '" + adapterName + "' does not support context inspection");
			return null;
		}

		// Optional session scope (#211): with a sessionId the rendered context
		// includes that session's conversation — prior turns and tool-failure
		// diagnostics — exactly as a live transition would see it. Without one
		// the render is the synthetic fresh-transition context, as before.
		AMap<AString, ACell> session = null;
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given != null) {
			Blob sid = parseId(given);
			if (sid == null) { job.fail("Invalid sessionId format: " + given); return null; }
			session = agent.session(sid).getRecord();
			if (session == null) { job.fail(UNKNOWN_SESSION_CODE, CONTEXT_UNKNOWN_SESSION.formatted(sid)); return null; }
			agentCtx = agentCtx.inExecution(new RequestContext.ExecutionScope(agentTarget.ownerDID(),
				agentTarget.agentId(), null, sid, null, -1L, null));
		}

		// The hypothetical call: inbox message(s), pending results, a task.
		// Inspection must resolve n/ paths and capability-scoped loads exactly as
		// the live transition does: in the harness's context, the controller's
		// frame driving the agent's execution, as a cycle's is.
		ContextInspectable.Inspection inspection = new ContextInspectable.Inspection(
			configIn(record, session), state, session, inboxOf(input),
			RT.ensureVector(RT.getIn(input, Fields.PENDING)),
			RT.getIn(input, K_TASK));
		return new Inspectable(inspectable, inspection, agentCtx);
	}

	private static final AString K_TASK           = Strings.intern("task");
	private static final AString K_ASSISTANT      = Strings.intern("assistant");
	private static final AString K_SESSION_TOKENS = Strings.intern("sessionTokens");

	/** The inbox of a hypothetical call: {@code message} (a string or an
	 *  envelope) and/or {@code messages}; null when the call carries none. */
	private static AVector<ACell> inboxOf(ACell input) {
		AVector<ACell> inbox = Vectors.empty();
		ACell one = RT.getIn(input, Fields.MESSAGE);
		if (one != null) inbox = inbox.conj(one);
		AVector<ACell> many = RT.ensureVector(RT.getIn(input, Fields.MESSAGES));
		if (many != null) inbox = inbox.concat(many);
		return inbox.isEmpty() ? null : inbox;
	}

	private void handleList(Job job, ACell input, RequestContext ctx) {
		boolean includeTerminated = CVMBool.TRUE.equals(RT.getIn(input, Fields.INCLUDE_TERMINATED));
		job.setStatus(Status.STARTED);
		job.completeWith(listAgents(ctx, includeTerminated, true));
	}

	/**
	 * Job-free read: the caller's agents. Shared by {@code agent:list} and the
	 * job-free {@code GET /api/v1/agents} route (#180). {@code annotated} controls
	 * the entry shape: {@code true} → the status-annotated summary maps
	 * {@code agent:list} returns ({@code {agentId, status, tasks, error?}});
	 * {@code false} → bare agent ids. Listing the agents reads their collection,
	 * so the caller needs {@code crud/read} on {@code g/}.
	 *
	 * @throws covia.exception.AuthException when the caller may not read {@code g/}
	 */
	@SuppressWarnings("unchecked")
	public AMap<AString, ACell> listAgents(RequestContext ctx, boolean includeTerminated, boolean annotated) {
		engine.requireResourceAccess(ctx, AGENT_RECORDS, Capability.CRUD_READ);
		User user = engine.getVenueState().users().user(ctx.getUserDID());

		AVector<ACell> agents = Vectors.empty();
		if (user != null) {
			AMap<AString, ACell> agentMap = user.agents().all();
			if (!agentMap.isEmpty()) {
				for (var entry : agentMap.entrySet()) {
					AString agentId = entry.getKey();
					ACell value = entry.getValue();
					if (!(value instanceof AMap)) continue;
					AMap<AString, ACell> record = (AMap<AString, ACell>) value;

					AString stableStatus = Agent.status(record);
					if (!includeTerminated && Agent.TERMINATED.equals(stableStatus)) continue;

					if (!annotated) {
						agents = agents.conj(agentId);
						continue;
					}

					long taskCount = 0;
					ACell tasksCell = record.get(Agent.KEY_TASKS);
					if (tasksCell instanceof Index) taskCount = ((Index<?, ?>) tasksCell).count();

					Agent listed = user.agent(agentId);
					AString status = observableStatus(ctx.getUserDID(), agentId, listed);
					AMap<AString, ACell> summary = Maps.of(
						Fields.AGENT_ID, agentId,
						Fields.ADDRESS, Strings.create(ctx.getUserDID() + "/g/" + agentId),
						Fields.STATUS, status,
						Fields.CONTROLLER, listed.getController(),
						Fields.AWAITING, awaitingSummary(record),
						Fields.TASKS, CVMLong.create(taskCount));
					AString error = Agent.error(record);
					if (error != null) summary = summary.assoc(Fields.ERROR, error);
					AMap<AString, ACell> suspension = Agent.suspension(record);
					if (suspension != null) summary = summary.assoc(Agent.KEY_SUSPENSION, suspension);
					agents = agents.conj(summary);
				}
			}
		}

		return Maps.of(Strings.intern("agents"), agents);
	}

	// ========== Session listing and history (#403, #597) ==========

	private static final int DEFAULT_SESSION_LIMIT = 20;
	private static final int MAX_SESSION_LIMIT = 100;
	private static final int DEFAULT_HISTORY_ENTRIES = 20;
	private static final int MAX_HISTORY_ENTRIES = 100;
	private static final int DEFAULT_HISTORY_TURNS = 20;
	private static final int MAX_HISTORY_TURNS = 100;
	private static final int DEFAULT_HISTORY_CHARS = 8_000;
	private static final int MAX_HISTORY_CHARS = 100_000;
	private static final int MAX_ARCHIVE_DEPTH = 8;
	private static final int MAX_SESSION_TITLE_CHARS = 120;

	private record SessionSummary(Blob id, AMap<AString, ACell> session,
			AString title, long created, long updated, long turnCount) {}
	private record SessionAccess(AgentTarget target, Agent agent,
			Blob excludedSession) {}

	private void handleSessions(Job job, ACell input, RequestContext ctx) {
		job.setStatus(Status.STARTED);
		job.completeWith(doSessions(ctx, input));
	}

	private void handleSessionRead(Job job, ACell input, RequestContext ctx) {
		job.setStatus(Status.STARTED);
		job.completeWith(doSessionRead(ctx, input));
	}

	private void handleHistory(Job job, ACell input, RequestContext ctx) {
		job.setStatus(Status.STARTED);
		job.completeWith(doHistory(ctx, input));
	}

	/** Lists completed sessions for the self agent or an explicitly readable target. */
	private AMap<AString, ACell> doSessions(RequestContext ctx, ACell input) {
		SessionAccess access = resolveSessionAccess(ctx, input);
		int limit = boundedInt(input, Fields.LIMIT, DEFAULT_SESSION_LIMIT, 1, MAX_SESSION_LIMIT);
		int offset = boundedInt(input, Fields.OFFSET, 0, 0, Integer.MAX_VALUE);
		List<SessionSummary> summaries = visibleSessionSummaries(ctx, access);
		int start = Math.min(offset, summaries.size());
		int end = (int) Math.min((long) start + limit, summaries.size());
		AVector<ACell> sessions = Vectors.empty();
		for (int i = start; i < end; i++) {
			SessionSummary summary = summaries.get(i);
			AMap<AString, ACell> item = Maps.of(
				Fields.SESSION_ID, summary.id(),
				K_CREATED, CVMLong.create(summary.created()),
				Fields.UPDATED, CVMLong.create(summary.updated()),
				K_TURN_COUNT, CVMLong.create(summary.turnCount()));
			if (summary.title() != null) item = item.assoc(K_TITLE, summary.title());
			sessions = sessions.conj(item);
		}
		return Maps.of(
			K_SESSIONS, sessions,
			K_COUNT, CVMLong.create(sessions.count()),
			Fields.TOTAL, CVMLong.create(summaries.size()),
			Fields.OFFSET, CVMLong.create(start));
	}

	/**
	 * Reads part of a session's history exactly as stored, by position. Omitting
	 * sessionId reads the session the caller is in, or else the newest visible.
	 */
	private AMap<AString, ACell> doHistory(RequestContext ctx, ACell input) {
		SessionAccess access = resolveSessionAccess(ctx, input);
		Long start = historyPosition(input, K_START);
		Long end = historyPosition(input, K_END);
		if (start != null && end != null && end < start) throw new InvalidInputException(HISTORY_RANGE_INVALID);
		int limit = boundedInt(input, Fields.LIMIT, DEFAULT_HISTORY_ENTRIES, 1, MAX_HISTORY_ENTRIES);

		ACell requested = RT.getIn(input, Fields.SESSION_ID);
		Blob sid;
		AMap<AString, ACell> session;
		if (requested != null) {
			sid = requiredSessionId(requested);
			session = access.agent().session(sid).getRecord();
		} else if (access.excludedSession() != null) {
			sid = access.excludedSession();
			session = access.agent().session(sid).getRecord();
		} else {
			List<SessionSummary> summaries = visibleSessionSummaries(ctx, access);
			if (summaries.isEmpty()) return sessionNotFound();
			sid = summaries.get(0).id();
			session = summaries.get(0).session();
		}
		if (session == null || !isVisibleToPolicies(ctx, access, sid, session)) return sessionNotFound();

		ConversationHistory.Page page = readHistory(ConversationHistory.open(readableFrame(ctx, session)), start, end, limit);
		// Entries as stored, less the route, which only the From element shows
		AMap<AString, ACell> result = Maps.of(
			K_FOUND, CVMBool.TRUE,
			Fields.SESSION_ID, sid,
			K_ENTRIES, withoutRoutes(page.entries()));
		// A caller that passed start knows it; one that did not has no other way to learn it.
		if (start == null) result = result.assoc(K_START, CVMLong.create(page.start()));
		return page.hasMore() ? result.assoc(K_NEXT, CVMLong.create(page.next())) : result;
	}

	/**
	 * One page of a range: from {@code start} when given, otherwise the newest
	 * {@code limit} entries before {@code end} (the end of the history by
	 * default). Positions past the end of the history read as its end.
	 */
	private static ConversationHistory.Page readHistory(ConversationHistory history, Long start, Long end, int limit) {
		long size = history.size();
		long last = (end != null) ? Math.min(end, size) : size;
		long first = (start != null) ? Math.min(start, last) : Math.max(0, last - limit);
		return history.read(first, last, limit);
	}

	/** An optional position in a history, or null when the field is absent. */
	private static Long historyPosition(ACell input, AString field) {
		ACell value = RT.getIn(input, field);
		if (value == null) return null;
		if (!(value instanceof CVMLong number) || number.longValue() < 0) {
			throw new InvalidInputException(HISTORY_POSITION_INVALID.formatted(field));
		}
		return number.longValue();
	}

	/**
	 * Legacy read for existing callers: a bounded projection of one session, or
	 * the newest visible when omitted. New callers use {@link #doHistory}.
	 */
	private AMap<AString, ACell> doSessionRead(RequestContext ctx, ACell input) {
		SessionAccess access = resolveSessionAccess(ctx, input);
		int maxTurns = boundedInt(input, K_MAX_TURNS,
			DEFAULT_HISTORY_TURNS, 1, MAX_HISTORY_TURNS);
		int maxChars = boundedInt(input, K_MAX_CHARS,
			DEFAULT_HISTORY_CHARS, 1, MAX_HISTORY_CHARS);
		int archiveDepth = boundedInt(input, K_ARCHIVE_DEPTH, 0, 0, MAX_ARCHIVE_DEPTH);
		int skip = boundedInt(input, K_SKIP, 0, 0, Integer.MAX_VALUE);
		ACell current = RT.getIn(input, K_CURRENT);
		if (current != null && !(current instanceof CVMBool)) {
			throw new InvalidInputException("current must be a boolean");
		}
		if (CVMBool.TRUE.equals(current)) return doCurrentSessionRead(ctx, access, input, maxTurns, maxChars, archiveDepth, skip);

		ACell requested = RT.getIn(input, Fields.SESSION_ID);
		SessionSummary summary;
		if (requested == null) {
			List<SessionSummary> summaries = visibleSessionSummaries(ctx, access);
			if (summaries.isEmpty()) return sessionNotFound();
			summary = summaries.get(0);
		} else {
			Blob sid = requiredSessionId(requested);
			summary = summarizeSession(ctx, access, sid, access.agent().session(sid).getRecord());
			if (summary == null) return sessionNotFound();
		}

		AMap<AString, ACell> frame = readableFrame(ctx, summary.session());
		ConversationRenderer.HistoricalView view = ConversationRenderer.historical(
			frame, maxTurns, maxChars, archiveDepth, skip);
		AMap<AString, ACell> result = Maps.of(
			K_FOUND, CVMBool.TRUE,
			Fields.SESSION_ID, summary.id(),
			K_CREATED, CVMLong.create(summary.created()),
			Fields.UPDATED, CVMLong.create(summary.updated()),
			K_TURN_COUNT, CVMLong.create(summary.turnCount()),
			Fields.MESSAGES, view.messages(),
			K_TRUNCATED, CVMBool.create(view.truncated()),
			K_OLDER, CVMBool.create(view.older()));
		if (summary.title() != null) result = result.assoc(K_TITLE, summary.title());
		return result;
	}

	/**
	 * The caller's own current session, as far as it is no longer in the
	 * caller's context: the turns its compaction summaries stand for. Live
	 * turns are never served again; a session never compacted has nothing to
	 * read. Same projection, bounds and paging as any other session.
	 */
	private AMap<AString, ACell> doCurrentSessionRead(RequestContext ctx, SessionAccess access, ACell input,
			int maxTurns, int maxChars, int archiveDepth, int skip) {
		Blob sid = ctx.getSessionId();
		if (RT.getIn(input, Fields.SESSION_ID) != null) {
			throw new InvalidInputException("current reads the caller's own session; omit sessionId");
		}
		if (sid == null || access.excludedSession() == null || !sid.equals(access.excludedSession())) {
			throw new InvalidInputException("current is only for an agent reading the session it is in");
		}
		AMap<AString, ACell> session = access.agent().session(sid).getRecord();
		AMap<AString, ACell> frame = readableFrame(ctx, session);
		if (frame == null) return sessionNotFound();
		ACell from = RT.getIn(input, K_FROM_TURN), to = RT.getIn(input, K_TO_TURN);
		if ((from == null) != (to == null)) throw new InvalidInputException("from and to go together");
		if (from != null && (!(from instanceof CVMLong) || !(to instanceof CVMLong))) {
			throw new InvalidInputException("from and to must be turn numbers");
		}
		ConversationRenderer.HistoricalView view = (from != null)
			? ConversationRenderer.historicalTurns(frame, ((CVMLong) from).longValue(), ((CVMLong) to).longValue(),
				maxTurns, maxChars, skip)
			: ConversationRenderer.historicalBeforeContext(frame, maxTurns, maxChars, archiveDepth, skip);
		return Maps.of(
			K_FOUND, CVMBool.TRUE,
			K_CURRENT, CVMBool.TRUE,
			Fields.SESSION_ID, sid,
			K_TURN_COUNT, CVMLong.create(view.turnCount()),
			Fields.MESSAGES, view.messages(),
			K_TRUNCATED, CVMBool.create(view.truncated()),
			K_OLDER, CVMBool.create(view.older()));
	}

	/**
	 * A session's conversation as {@code ctx} reads it back: what an agent reads
	 * goes to its model, so it gets a notice for each entry a model provider
	 * declined; anyone else gets the entry as it was sent, marked
	 * ({@link Declined#forReading}).
	 */
	private AMap<AString, ACell> readableFrame(RequestContext ctx, AMap<AString, ACell> session) {
		return Declined.forReading(Session.rootFrame(session), covia.venue.Provenance.Reader.of(engine, ctx).isAgent());
	}

	/** A session id the caller named, which must be well formed. */
	private static Blob requiredSessionId(ACell requested) {
		Blob sid = parseId(requested);
		if (sid == null || sid.count() != 16) {
			throw new InvalidInputException("sessionId must be a 16-byte hex string");
		}
		return sid;
	}

	private SessionAccess resolveSessionAccess(RequestContext ctx, ACell input) {
		ACell rawTarget = RT.getIn(input, Fields.AGENT_ID);
		AString requested = RT.ensureString(rawTarget);
		if (rawTarget != null && requested == null) {
			throw new InvalidInputException("agentId must be a string");
		}
		if (requested != null) {
			AgentTarget target = resolveAgentTarget(ctx, requested, Capability.CRUD_READ, false);
			Agent agent = (target.user() != null) ? target.user().agent(target.agentId()) : null;
			if (agent == null || !agent.exists()) {
				throw new NotFoundException("Agent not found: " + target.address(), target.address().toString());
			}
			Blob excluded = target.ownerDID().equals(ctx.getUserDID())
					&& target.agentId().equals(ctx.getAgentId()) ? ctx.getSessionId() : null;
			return new SessionAccess(target, agent, excluded);
		}

		AString owner = ctx.getUserDID();
		AString agentId = ctx.getAgentId();
		if (owner == null || agentId == null) {
			throw new InvalidInputException(SESSION_TARGET_REQUIRED);
		}
		User user = engine.getVenueState().users().user(owner);
		Agent agent = (user != null) ? user.agent(agentId) : null;
		if (agent == null || !agent.exists()) {
			throw new NotFoundException("Current agent was not found", agentId.toString());
		}
		AgentTarget target = new AgentTarget(owner, user, agentId,
			Strings.create(owner + "/g/" + agentId));
		return new SessionAccess(target, agent, ctx.getSessionId());
	}

	private List<SessionSummary> visibleSessionSummaries(RequestContext ctx,
			SessionAccess access) {
		List<SessionSummary> result = new ArrayList<>();
		Index<Blob, ACell> sessions = access.agent().getSessions();
		for (long i = 0; i < sessions.count(); i++) {
			var entry = sessions.entryAt(i);
			if (!(entry.getValue() instanceof AMap<?, ?> raw)) continue;
			@SuppressWarnings("unchecked")
			AMap<AString, ACell> session = (AMap<AString, ACell>) raw;
			SessionSummary summary = summarizeSession(ctx, access, entry.getKey(), session);
			if (summary != null) result.add(summary);
		}
		result.sort(Comparator
			.comparingLong(SessionSummary::updated).reversed()
			.thenComparing(s -> s.id().toHexString(), Comparator.reverseOrder()));
		return result;
	}

	private SessionSummary summarizeSession(RequestContext ctx, SessionAccess access, Blob sid,
			AMap<AString, ACell> session) {
		Blob excluded = access.excludedSession();
		if (session == null || (excluded != null && sid.equals(excluded))
				|| !isVisibleToPolicies(ctx, access, sid, session)) return null;
		ConversationRenderer.HistoricalView view = ConversationRenderer.historical(readableFrame(ctx, session), 0, 0);
		if (view.turnCount() == 0) return null;
		AMap<AString, ACell> meta = RT.ensureMap(session.get(K_META));
		long created = longValue((meta != null) ? meta.get(K_CREATED) : null, 0);
		long updated = view.updated();
		if (updated == 0 && meta != null) updated = longValue(meta.get(Fields.UPDATED), created);
		if (updated == 0) updated = created;
		AString title = cleanTitle((meta != null) ? RT.ensureString(meta.get(K_TITLE)) : null);
		if (title == null) title = cleanTitle(view.firstUserContent());
		return new SessionSummary(sid, session, title, created, updated, view.turnCount());
	}

	private boolean isVisibleToPolicies(RequestContext ctx, SessionAccess access, Blob sid,
			AMap<AString, ACell> session) {
		AgentTarget target = access.target();
		SessionVisibilityContext visibility = new SessionVisibilityContext(
			ctx, target.ownerDID(), target.agentId(), sid, session);
		for (SessionVisibilityPolicy policy : sessionVisibilityPolicies) {
			try {
				if (!policy.isVisible(visibility)) return false;
			} catch (RuntimeException e) {
				log.warn("Agent session visibility policy failed closed", e);
				return false;
			}
		}
		return true;
	}


	private static int boundedInt(ACell input, AString field, int defaultValue,
			int min, int max) {
		ACell value = RT.getIn(input, field);
		if (value == null) return defaultValue;
		if (!(value instanceof CVMLong number)) {
			throw new InvalidInputException(field + " must be an integer");
		}
		long n = number.longValue();
		if (n < min || n > max) {
			throw new InvalidInputException(field + " must be between " + min + " and " + max);
		}
		return (int) n;
	}

	private static long longValue(ACell value, long fallback) {
		return (value instanceof CVMLong number) ? number.longValue() : fallback;
	}

	private static AString cleanTitle(AString value) {
		if (value == null) return null;
		String title = value.toString().replaceAll("\\s+", " ").trim();
		if (title.isEmpty()) return null;
		if (title.length() > MAX_SESSION_TITLE_CHARS) {
			title = title.substring(0, MAX_SESSION_TITLE_CHARS - 1) + "…";
		}
		return Strings.create(title);
	}

	private static AMap<AString, ACell> sessionNotFound() {
		return Maps.of(K_FOUND, CVMBool.FALSE);
	}

	private void handleDelete(Job job, ACell input, RequestContext ctx) {
		DeleteRequest request;
		try {
			request = parseDeleteRequest(input);
		} catch (InvalidInputException e) {
			job.fail(e.getMessage());
			return;
		}
		boolean remove = CVMBool.TRUE.equals(RT.getIn(input, Fields.REMOVE));
		List<AgentTarget> targets = new ArrayList<>();
		HashSet<String> seen = new HashSet<>();
		for (long i = 0; i < request.agentIds().count(); i++) {
			AgentTarget target = resolveAgentTarget(ctx, request.agentIds().get(i),
				Abilities.AGENT_WRITE, false);
			if (!seen.add(target.address().toString())) {
				job.fail("agentIds contains duplicate target: " + target.address());
				return;
			}
			targets.add(target);
		}

		// Validate the full exact-ID set before mutating anything. Runtime races
		// can still change a slot after this preflight, but ordinary bad input
		// (including one missing ID in a batch) never causes a partial delete.
		for (AgentTarget target : targets) {
			AString agentId = target.agentId();
			User user = target.user();
			Agent agent = (user != null) ? user.agent(agentId) : null;
			if (agent == null || !agent.exists()) {
				if (remove && emptyEntry(user, agentId)) continue; // nothing to halt; removal clears it
				job.fail("Agent not found: " + target.address() + " (no agents were deleted)");
				return;
			}
			CompletableFuture<ACell> loop = runningLoops.get(target.key());
			if (target.ownerDID().equals(ctx.getUserDID())
					&& agentId.equals(ctx.getAgentId()) && loop != null && !loop.isDone()) {
				job.fail("Agent cannot delete itself while RUNNING: " + agentId
					+ " (no agents were deleted; schedule deletion for after the current run)");
				return;
			}
		}

		AVector<ACell> results = Vectors.empty();
		for (AgentTarget target : targets) {
			AMap<AString, ACell> result = deleteOneAgent(job, target, ctx, remove);
			if (result == null) return;
			results = results.conj(result);
		}

		job.setStatus(Status.STARTED);
		if (request.batch()) {
			job.completeWith(Maps.of(
				K_AGENTS, results,
				Fields.TOTAL, CVMLong.create(results.count())));
		} else {
			job.completeWith(results.get(0));
		}
	}

	private static final int MAX_DELETE_BATCH = 100;

	private record DeleteRequest(AVector<AString> agentIds, boolean batch) {}

	/** Parse the backward-compatible single-id form or the exact-id batch form. */
	private static DeleteRequest parseDeleteRequest(ACell input) {
		ACell singleCell = RT.getIn(input, Fields.AGENT_ID);
		ACell batchCell = RT.getIn(input, K_AGENT_IDS);
		if (singleCell != null && batchCell != null) {
			throw new InvalidInputException("Specify exactly one of agentId or agentIds");
		}
		if (singleCell != null) {
			if (!(singleCell instanceof AString agentId)) {
				throw new InvalidInputException("agentId must be a string");
			}
			return new DeleteRequest(Vectors.of(agentId), false);
		}
		if (!(batchCell instanceof AVector<?> raw)) {
			throw new InvalidInputException("Specify agentId or a non-empty agentIds array");
		}
		if (raw.count() == 0) {
			throw new InvalidInputException("agentIds must not be empty");
		}
		if (raw.count() > MAX_DELETE_BATCH) {
			throw new InvalidInputException("agentIds supports at most " + MAX_DELETE_BATCH + " agents per call");
		}
		AVector<AString> ids = Vectors.empty();
		HashSet<String> seen = new HashSet<>();
		for (long i = 0; i < raw.count(); i++) {
			if (!(raw.get(i) instanceof AString id)) {
				throw new InvalidInputException("agentIds[" + i + "] must be a string");
			}
			if (!seen.add(id.toString())) {
				throw new InvalidInputException("agentIds contains duplicate: " + id);
			}
			ids = ids.conj(id);
		}
		return new DeleteRequest(ids, true);
	}

	/**
	 * Whether {@code g/<id>} is present but holds nothing: what deleting an
	 * agent left behind before deletion removed the key. Only removal can
	 * clear it, there being no agent to halt.
	 */
	private static boolean emptyEntry(User user, AString agentId) {
		AMap<AString, ACell> agents = (user != null) ? user.agents().all() : null;
		return agents != null && agents.containsKey(agentId) && agents.get(agentId) == null;
	}

	/** Shared single-agent deletion semantics used by both wire shapes. */
	private AMap<AString, ACell> deleteOneAgent(Job job, AgentTarget target,
			RequestContext ctx, boolean remove) {
		User user = target.user();
		AString agentId = target.agentId();
		Agent agent = user.agent(agentId);
		if (agent == null || !agent.exists()) {
			if (remove && emptyEntry(user, agentId)) {
				engine.deleteAgentState(Principals.agentDID(target.ownerDID(), agentId));
				user.agents().remove(agentId);
				return identify(target, Maps.of(Fields.REMOVED, CVMBool.TRUE));
			}
			job.fail("Agent disappeared during deletion: " + agentId);
			return null;
		}

		// Logical deletion is idempotent. Physical deletion also accepts an
		// already-TERMINATED record, allowing a later cleanup pass to make its
		// old lattice values unreachable and eligible for Etch collection.
		if (!Agent.TERMINATED.equals(agent.getStatus())) {
			if (!haltAgent(job, user, agent, agentId, ctx,
					"Agent deleted: " + agentId, "delete")) return null;
		}
		if (externalAgents().isExternal(agent)) externalAgents().cancelAll(agent);
		// Nothing the agent scheduled outlives it.
		AString agentDID = Principals.agentDID(target.ownerDID(), agentId);
		Scheduler scheduler = engine.gridScheduler();
		if (scheduler != null) scheduler.cancelCaller(agentDID);
		// Nor anything adapters hold for it, its keyring among them.
		engine.deleteAgentState(agentDID);
		if (remove) {
			user.agents().remove(agentId);
			return identify(target, Maps.of(Fields.REMOVED, CVMBool.TRUE));
		}
		return identify(target, Maps.of(Fields.STATUS, Agent.TERMINATED));
	}

	private void handleSuspend(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		AString agentId = target.agentId();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;

		ACell reason = RT.getIn(input, Fields.REASON);
		if (reason != null && !(reason instanceof AString)) {
			throw new InvalidInputException(SUSPEND_REASON_INVALID);
		}
		AMap<AString, ACell> stopped = agent.suspend(ctx.getAuthorityDID(), (AString) reason);
		if (stopped == null) {
			job.fail(SUSPEND_AGENT_GONE);
			return;
		}
		if (externalAgents().isExternal(agent)) externalAgents().cancelAll(agent);

		// The suspension revoked the running cycle's claim, so that cycle is
		// stopped; end what it is doing too
		AString detail = Agent.suspensionDetail(stopped);
		stopActiveStep(target.key(), detail.toString());
		engine.agentEvents().status(target.ownerDID(), agentId, Agent.SUSPENDED, detail);
		noteSuspended(target.key(), agent);

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(Fields.STATUS, Agent.SUSPENDED,
			Agent.KEY_SUSPENSION, Agent.suspension(stopped))));
	}

	private void handleResume(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		AString agentId = target.agentId();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;

		// Default autoWake to true
		ACell autoWakeCell = RT.getIn(input, Fields.AUTO_WAKE);
		boolean autoWake = !(CVMBool.FALSE.equals(autoWakeCell));

		// Atomic CAS: SUSPENDED → SLEEPING, clear error
		if (!agent.tryResume()) {
			job.fail("Cannot resume agent '" + agentId + "': status is " + agent.getStatus()
				+ "; agent:resume requires SUSPENDED");
			return;
		}

		engine.agentEvents().status(target.ownerDID(), agentId, Agent.SLEEPING, null);
		// The waiting Jobs' suspension notes no longer hold. The run loop writes
		// no other progress on its queued tasks and chats, so each is cleared.
		for (Job waiting : waitingJobs(target.key(), agent)) waiting.progress(null, null);
		if (autoWake) wakeAgent(target.ownerDID(), agentId);

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(Fields.STATUS, Agent.SLEEPING)));
	}

	private void handleUpdate(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		AString agentId = target.agentId();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		if (RT.ensureMap(input).containsKey(Agent.KEY_AGENT))
			throw new InvalidInputException(ExternalAgents.IMMUTABLE_DEFINITION);
		// Config changes apply to future transitions: a transition already
		// running keeps the snapshot it fired with (transitionInput.config) and
		// the next cycle re-reads the record. Caps are the exception: every
		// point of action reads them as they stand (Engine.context), so new
		// caps bound work already running. State is merged by the run loop as
		// the transition's change against its fire-time snapshot
		// (Agent.applyStateChange), so an update landing mid-transition
		// survives on every key the transition does not touch. Nothing here
		// needs the loop to be idle: the result says whether a transition is in
		// flight, and agent:suspend remains the way to halt one now.
		boolean running = isRunning(target.key());

		ACell configInput = RT.getIn(input, Fields.CONFIG);
		AMap<AString, ACell> resolved = null;
		if (configInput != null) {
			try {
				resolved = parseConfigArg(configInput, ctx);
			} catch (InvalidInputException e) {
				job.fail(e);
				return;
			}
		}
		ACell newState = RT.getIn(input, Agent.KEY_STATE);
		if (resolved == null && newState == null && RT.getIn(input, Fields.CONTROLLER) == null) {
			job.fail("At least one of 'config', 'state' or 'controller' must be provided");
			return;
		}
		// Config's single home is record.config (#144), and loads live on the
		// context scope chain (#142) — see handleCreate.
		if (RT.getIn(newState, Agent.KEY_CONFIG) != null) {
			job.fail("state.config is not supported — pass agent configuration via the 'config' parameter");
			return;
		}
		if (RT.getIn(newState, Fields.LOADS) != null) {
			job.fail("state.loads is not supported — loads are per-session (config.loads for operator pins, #142)");
			return;
		}

		// The new config is built from the config it replaces and validated
		// inside the record's own update, checked against the controller the
		// record holds then, so a concurrent change is never overwritten and a
		// change of controller is never bypassed.
		AMap<AString, ACell> changes = resolved;
		AString controller = namedController(ctx, input);
		AMap<AString, ACell> newConfig;
		try {
			boolean configuring = (changes != null) || (controller != null);
			AMap<AString, ACell> committed = agent.update(current -> requireController(ctx, target, current, configuring),
				controller, (changes == null) ? null : current -> {
					AMap<AString, ACell> composed = storedCaps(Agent.mergeConfig(current, changes), false);
					validateComposedConfig(composed);
					requireOwnerToOpen(ctx, target.ownerDID(), Admission.policy(current), Admission.policy(composed));
					return composed;
				}, newState);
			newConfig = (changes == null) ? null : committed;
		} catch (InvalidInputException e) {
			job.fail(e);
			return;
		}

		AMap<AString, ACell> result = Maps.of(
			Fields.STATUS, agent.getStatus(),
			K_RUNNING, CVMBool.create(running));
		AVector<ACell> warnings = Vectors.empty();
		if (newConfig != null) {
			warnings = collectConfigWarnings(newConfig, ctx);
		}
		if (!warnings.isEmpty()) {
			result = result.assoc(Fields.WARNINGS, warnings);
			for (long i = 0; i < warnings.count(); i++) {
				log.info("agent:update {} — {}", agentId, warnings.get(i));
			}
		}
		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, result));
	}

	private void handleCancelTask(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		AString agentId = target.agentId();

		ACell given = RT.getIn(input, Fields.TASK_ID);
		if (given == null) { job.fail("taskId is required"); return; }

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "cancelTask");

		Blob taskId = parseId(given);
		if (taskId == null) {
			job.fail(new InvalidInputException(INVALID_TASK_ID + given));
			return;
		}

		// An optional reason becomes the task job's error, so the requester
		// awaiting it sees why rather than only that it was cancelled. The task
		// is claimed and its job cancelled in one transaction, so cancel cannot
		// race completion or another cancel, and a restart finds both or neither.
		AString reasonCell = RT.ensureString(RT.getIn(input, Fields.REASON));
		String reason = (reasonCell != null) ? reasonCell.toString() : null;
		engine.jobs().requireAccess(taskId, ctx, null, Abilities.JOB_MANAGE);
		Job pending = engine.jobs().getJob(taskId);
		// The work to run after commit, or null when the task was not there to take
		List<Runnable> after = engine.getVenueState().transact(draft -> {
			Agent current = agentIn(draft, target.ownerDID(), agentId);
			List<Runnable> work = new ArrayList<>();
			if (current == null || !takeTaskIn(draft, current, taskId, work)) return null;
			settle(draft, pending, work, recorded -> recorded.cancelIn(draft, reason),
				live -> live.cancel(reason));
			return work;
		});
		if (after == null) {
			job.fail(TASK_NOT_FOUND + taskId);
			return;
		}
		outputContexts.remove(taskId);
		after.forEach(Runnable::run);

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(
			Fields.TASK_ID, taskId,
			Fields.CANCELLED, CVMBool.TRUE)));
	}

	/**
	 * agent:cancelTurn: stops the turn an agent is running in one session, or
	 * with {@code toolCallId} one tool call of it (AGENT_LOOP.md §2.5.2). The
	 * agent is not suspended, and goes on to its other sessions' work. The
	 * request or chat the turn was answering is cancelled with the reason.
	 * Answers whether there was anything to stop.
	 */
	private void handleCancelTurn(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) throw new InvalidInputException(REQUIRED_FIELD.formatted(Fields.SESSION_ID));
		Blob sid = parseId(given);
		if (sid == null) throw new InvalidInputException(INVALID_SESSION_ID + given);
		AString toolCallId = optionalText(input, Fields.TOOL_CALL_ID);
		AString reasonCell = optionalText(input, Fields.REASON);
		String reason = (reasonCell == null) ? null : reasonCell.toString();

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		if (agent.session(sid).getRecord() == null) {
			throw new NotFoundException(SESSION_NOT_FOUND + sid, sid.toHexString());
		}
		boolean cancelled;
		if (externalAgents().isExternal(agent)) {
			if (toolCallId != null) requireNative(agent, "cancelTurn with a toolCallId");
			Blob turn = agent.session(sid).externalJob();
			if (turn != null) engine.jobs().requireAccess(turn, ctx, null, Abilities.JOB_MANAGE);
			cancelled = turn != null && engine.jobs().cancelJob(turn, reason) != null;
		} else {
			ActiveStep step = activeSteps.get(target.key());
			if (step == null || step.sessionId == null || !sid.equals(step.sessionId)) {
				cancelled = false;
			} else {
				if (step.ask != null) engine.jobs().requireAccess(step.ask, ctx, null, Abilities.JOB_MANAGE);
				cancelled = (toolCallId != null) ? step.cancellation.cancelCall(toolCallId, reason)
					: cancelTurn(target.key(), step, reason);
			}
		}
		AMap<AString, ACell> result = Maps.of(Fields.SESSION_ID, sid, Fields.CANCELLED, CVMBool.create(cancelled));
		if (toolCallId != null) result = result.assoc(Fields.TOOL_CALL_ID, toolCallId);
		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, result));
	}

	/**
	 * Stops a turn as {@link #stopTurn} does. A task it was working on leaves the
	 * queue and its request is cancelled in the transaction that stops the turn,
	 * so it is never presented again; a chat is settled as the turn is
	 * ({@link #settleStoppedCycle}).
	 */
	private boolean cancelTurn(AgentKey key, ActiveStep step, String reason) {
		if (!step.request(new CycleStop(reason, true))) return false;
		Job request = (step.taskId == null) ? null : engine.jobs().getJob(step.taskId);
		List<Runnable> after = engine.getVenueState().transact(draft -> {
			List<Runnable> work = new ArrayList<>();
			Agent current = agentIn(draft, key.owner(), key.id());
			if (current == null) return work;
			current.revokeClaim(step.claim);
			if (step.taskId != null && takeTaskIn(draft, current, step.taskId, work)) {
				settle(draft, request, work, recorded -> recorded.cancelIn(draft, reason), live -> live.cancel(reason));
			}
			return work;
		});
		if (step.taskId != null) outputContexts.remove(step.taskId);
		after.forEach(Runnable::run);
		endTurn(key, step, reason);
		return true;
	}

	/** An optional text field of an operation's input, or null when it is not given. */
	private static AString optionalText(ACell input, AString field) {
		ACell given = RT.getIn(input, field);
		if (given != null && !(given instanceof AString)) throw new InvalidInputException(NOT_TEXT.formatted(field));
		return (AString) given;
	}

	/** Adapter config key: set {@code {"adapters": {"agent": {"sessionDelete":
	 *  false}}}} in venue config to disable {@code agent:deleteSession}. */
	private static final AString CONFIG_SESSION_DELETE = Strings.intern("sessionDelete");

	/** Whether agent:deleteSession is enabled on this venue (default true). */
	private boolean isSessionDeleteEnabled() {
		ACell v = engine.adapterConfig(getName()).get(CONFIG_SESSION_DELETE);
		return (v == null) || RT.bool(v);
	}

	/**
	 * agent:deleteSession — deletes a session on an agent, removing the
	 * session record (pending, frames/history, meta). Lets a user hold a
	 * private conversation and delete it afterwards.
	 *
	 * <p>Job records are NOT touched: they belong to their callers, who hold
	 * the Job IDs from intake and can delete them via the jobs API — or avoid
	 * persisting conversation content in the first place (see #192, private
	 * job variants).</p>
	 *
	 * <p>Enabled by default; operators disable via venue config
	 * {@code {"adapters": {"agent": {"sessionDelete": false}}}}.</p>
	 *
	 * <p>An in-flight {@code agent:chat} on the session is failed
	 * ("Session deleted") and its slot cleared, so a blocked caller gets a
	 * clean error.</p>
	 */
	private void handleDeleteSession(Job job, ACell input, RequestContext ctx) {
		if (!isSessionDeleteEnabled()) {
			job.fail("agent:deleteSession is disabled on this venue");
			return;
		}

		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);

		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) { job.fail("sessionId is required"); return; }

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "deleteSession");

		Blob sid = parseId(given);
		if (sid == null) { job.fail(INVALID_SESSION_ID + given); return; }

		// Commit removal and the next wake before notifying waiters. A chat
		// either registered before notification or finds no session.
		if (!engine.gridScheduler().deleteSession(target.user(), target.agentId(), sid)) {
			job.fail(SESSION_NOT_FOUND + sid);
			return;
		}

		// Fail every chat awaiting on this session so each caller unblocks with
		// a clean error (scoped analogue of failAllPendingForAgent).
		ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>> agentChats =
			activeChats.get(target.key());
		if (agentChats != null) {
			ConcurrentHashMap<Blob, Job> sessionChats = agentChats.remove(sid);
			if (sessionChats != null) {
				for (Job chatJob : sessionChats.values()) {
					if (chatJob != null && !chatJob.isFinished()) chatJob.fail("Session deleted");
				}
			}
		}

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(
			Fields.SESSION_ID, sid,
			Fields.DELETED,    CVMBool.TRUE)));
	}

	/**
	 * Changes a session's own settings ({@link Session#SETTINGS}), which apply
	 * in that session in place of the agent's config: {@code set} replaces
	 * each setting it gives and {@code remove} clears those it names. Needs what changing the agent's
	 * config needs ({@link #requireController}), checked against the
	 * controller the record holds as the change is made. The config the
	 * session would then run with is validated, and warned about, as
	 * {@code agent:update} validates the agent's.
	 */
	private void handleUpdateSession(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) { job.fail("sessionId is required"); return; }
		Blob sid = parseId(given);
		if (sid == null) { job.fail("Invalid sessionId format: " + given); return; }
		SettingsChange change;
		try {
			change = SettingsChange.of(input, set -> Session.settingsProblem(set, Fields.SET.toString()),
				Session::settingProblem);
		} catch (InvalidInputException e) {
			job.fail(e);
			return;
		}

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		// Checked again as the change is made; first here, so a refused caller learns nothing of the session.
		requireController(ctx, target, agent.getController(), true);
		if (externalAgents().isExternal(agent) && Models.setsModel(change.set())) {
			job.fail(new InvalidInputException(EXTERNAL_MODEL_SETTING.formatted(target.address())));
			return;
		}

		ACell stored = agent.sessions().get(sid);
		if (stored == null) { job.fail(SESSION_NOT_FOUND + sid); return; }
		AMap<AString, ACell> projected = configIn(agent.getRecord(),
			RT.ensureMap(stored).assoc(Fields.CONFIG, change.applyTo(Session.config(stored))));
		try {
			if (projected != null) validateComposedConfig(projected);
		} catch (InvalidInputException e) {
			job.fail(e);
			return;
		}

		AMap<AString, ACell> settings = agent.updateSessionSettings(sid, settingsCheck(ctx, target), change);
		if (settings == null) { job.fail(SESSION_NOT_FOUND + sid); return; }

		AMap<AString, ACell> result = Maps.of(Fields.SESSION_ID, sid, Fields.CONFIG, settings);
		AVector<ACell> warnings = (projected != null) ? collectConfigWarnings(projected, ctx) : Vectors.empty();
		if (!warnings.isEmpty()) result = result.assoc(Fields.WARNINGS, warnings);
		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, result));
	}

	/**
	 * Sets or clears a session's free-form {@code title} (docs/AGENT_SESSIONS.md
	 * §4.3 — the field the "suggested" session meta shape always documented
	 * but the framework never implemented). An absent or blank {@code title}
	 * clears it back to unset — callers wanting the auto-derived
	 * first-message label (client-side) just don't set one.
	 */
	private void handleRenameSession(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);

		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) { job.fail("sessionId is required"); return; }

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "renameSession");

		Blob sid = parseId(given);
		if (sid == null) { job.fail("Invalid sessionId format: " + given); return; }

		ACell titleValue = RT.getIn(input, Fields.TITLE);
		if (titleValue != null && !(titleValue instanceof AString)) {
			job.fail("title must be a string");
			return;
		}
		AString title = (AString) titleValue;
		if (title != null && title.toString().isBlank()) title = null;

		if (!agent.session(sid).setTitle(title)) {
			job.fail(SESSION_NOT_FOUND + sid);
			return;
		}

		job.setStatus(Status.STARTED);
		AMap<AString, ACell> result = identify(target, Maps.of(
			Fields.SESSION_ID, sid));
		if (title != null) result = result.assoc(Fields.TITLE, title);
		job.completeWith(result);
	}

	/** Explicit owner-side compaction of an idle session, keeping its last
	 * exchanges' messages and answers (AGENT_CONTEXT.md §5.6). The replaced history stays
	 * where it is, covered by the summary; the Job returns bounded metadata
	 * rather than copying that transcript again. */
	private void handleCompactSession(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) { job.fail("sessionId is required"); return; }
		AString summary = RT.ensureString(RT.getIn(input, Strings.intern("summary")));
		if (summary == null || summary.toString().isBlank()) {
			job.fail("summary is required");
			return;
		}
		ACell keepGiven = RT.getIn(input, K_KEEP);
		if (keepGiven != null && !(keepGiven instanceof CVMLong n && n.longValue() >= 0)) {
			job.fail(COMPACT_KEEP_INVALID.formatted("keep", configValueType(keepGiven)));
			return;
		}
		java.util.Set<AString> keepLoads = keepLoads(RT.getIn(input, K_KEEP_LOADS));

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "compactSession");
		Blob sid = parseId(given);
		if (sid == null) { job.fail("Invalid sessionId format: " + given); return; }
		if (agent.session(sid).getRecord() == null) { job.fail(SESSION_NOT_FOUND + sid); return; }
		int keep = (keepGiven instanceof CVMLong n)
			? (int) Math.min(n.longValue(), Integer.MAX_VALUE)
			: AbstractLLMAdapter.resolveCompactKeep(agent.getConfig());

		java.util.concurrent.atomic.AtomicReference<GoalTreeContext.Compaction> done =
			new java.util.concurrent.atomic.AtomicReference<>();
		java.util.concurrent.atomic.AtomicLong total =
			new java.util.concurrent.atomic.AtomicLong(0);
		AMap<AString, ACell> provenance = Maps.of(
			K_CREATED, engine.currentTimestamp(),
			Fields.CALLER, ctx.getAuthorityDID(),
			Fields.JOB_ID, job.getID());
		boolean applied = agent.session(sid).updateQuiescentFrames(frames -> {
			if (frames.isEmpty()) return frames;
			AMap<AString, ACell> root = RT.ensureMap(frames.get(0));
			GoalTreeContext.Compaction compaction = GoalTreeContext.compact(
				root, summary.toString(), provenance, keep, keepLoads);
			done.set(compaction);
			total.set(GoalTreeContext.countTurns(compaction.frame()));
			return compaction.applied() ? frames.assoc(0, compaction.frame()) : frames;
		});
		if (!applied) {
			if (agent.session(sid).cycleEpoch() != null) {
				job.fail("Session is active; retry compaction after the current cycle completes");
			} else {
				job.fail("Session changed or disappeared before compaction");
			}
			return;
		}

		GoalTreeContext.Compaction compaction = done.get();
		long replaced = (compaction != null) ? compaction.replaced() : 0;
		long kept = (compaction != null) ? compaction.kept() : 0;
		AMap<AString, ACell> result = Maps.of(
			Fields.SESSION_ID, sid,
			Strings.intern("compacted"), CVMBool.create(replaced > 0),
			Strings.intern("archivedTurns"), CVMLong.create(replaced),
			K_KEPT_EXCHANGES, CVMLong.create(kept),
			K_TURN_COUNT, CVMLong.create(total.get()));
		if (keepLoads != null) {
			result = result.assoc(K_DROPPED_LOADS, (compaction != null) ? compaction.dropped() : Vectors.empty());
		}
		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, result));
	}

	/** The load keys a compaction's {@code keepLoads} names, or null when it was not given and every load stays. */
	private static java.util.Set<AString> keepLoads(ACell given) {
		if (given == null) return null;
		if (!(given instanceof AVector<?> keys)) {
			throw new InvalidInputException(COMPACT_KEEP_LOADS_INVALID.formatted(configValueType(given)));
		}
		java.util.Set<AString> keep = new java.util.HashSet<>();
		for (ACell key : keys) {
			if (!(key instanceof AString loadKey)) {
				throw new InvalidInputException(COMPACT_KEEP_LOADS_INVALID.formatted(
					"an array holding a " + configValueType(key)));
			}
			keep.add(loadKey);
		}
		return keep;
	}

	/** Explicit owner-side provider-prefix rebuild for one idle session. The
	 * conversation and loads are untouched; only materialised renderedContext
	 * cells are removed, so equal config can be refreshed from current sources. */
	private void handleReloadContext(Job job, ACell input, RequestContext ctx) {
		AgentTarget target = resolveAgentTarget(ctx, input, Fields.AGENT_ID,
			Abilities.AGENT_WRITE, false);
		ACell given = RT.getIn(input, Fields.SESSION_ID);
		if (given == null) { job.fail("sessionId is required"); return; }

		Agent agent = lookupAgent(job, target);
		if (agent == null) return;
		requireNative(agent, "reloadContext");
		Blob sid = parseId(given);
		if (sid == null) { job.fail("Invalid sessionId format: " + given); return; }
		if (agent.session(sid).getRecord() == null) { job.fail(SESSION_NOT_FOUND + sid); return; }

		AVector<ACell> existingFrames = agent.session(sid).frames();
		int clearable = 0;
		for (long i = 0; i < existingFrames.count(); i++) {
			AMap<AString, ACell> frame = RT.ensureMap(existingFrames.get(i));
			if (frame != null && GoalTreeContext.reloadContext(frame) != frame) clearable++;
		}
		boolean applied = agent.session(sid).updateQuiescentFrames(frames -> {
			AVector<ACell> updated = frames;
			for (long i = 0; i < frames.count(); i++) {
				AMap<AString, ACell> frame = RT.ensureMap(frames.get(i));
				if (frame == null) continue;
				AMap<AString, ACell> next = GoalTreeContext.reloadContext(frame);
				if (next != frame) updated = updated.assoc(i, next);
			}
			return updated;
		});
		if (!applied) {
			if (agent.session(sid).cycleEpoch() != null) {
				job.fail("Session is active; retry context reload after the current cycle completes");
			} else {
				job.fail("Session changed or disappeared before context reload");
			}
			return;
		}

		job.setStatus(Status.STARTED);
		job.completeWith(identify(target, Maps.of(
			Fields.SESSION_ID, sid,
			Strings.intern("reloaded"), CVMBool.create(clearable > 0),
			Strings.intern("frames"), CVMLong.create(clearable))));
	}

	/**
	 * Completes the in-scope task with a successful result. Invoked by an
	 * agent transition (typically as an LLM tool call) to explicitly mark
	 * the current task done. Reads {@code agentId} and {@code taskId} from
	 * the {@link RequestContext} — these are populated by the framework
	 * when dispatching a task transition. Without a task in scope the call
	 * fails.
	 *
	 * <p>Side effects: completes the pending task Job with the provided
	 * {@code result} and removes the task entry from the agent's task
	 * Index. Returns {@code {agentId, taskId, status: "COMPLETE"}}.</p>
	 */
	private void handleCompleteTask(Job job, ACell input, RequestContext ctx) {
		try {
			job.setStatus(Status.STARTED);
			job.completeWith(doCompleteTask(input, ctx));
		} catch (Exception e) {
			job.fail(e);
		}
	}

	private ACell doCompleteTask(ACell input, RequestContext ctx) {
		AString agentId = ctx.getAgentId();
		Blob taskId = ctx.getTaskId();
		if (agentId == null || taskId == null) {
			throw new InvalidInputException(
				"agent:completeTask requires task scope (agentId + taskId in RequestContext)");
		}

		return resolveTask(ctx, Status.COMPLETE, RT.getIn(input, Fields.RESULT));
	}

	/**
	 * Fails the in-scope task with an error. Mirror of {@link #handleCompleteTask}
	 * for the failure path: the pending task Job is failed with the supplied
	 * error, the task entry is removed, and the call returns
	 * {@code {agentId, taskId, status: "FAILED"}}.
	 */
	private void handleFailTask(Job job, ACell input, RequestContext ctx) {
		try {
			job.setStatus(Status.STARTED);
			job.completeWith(doFailTask(input, ctx));
		} catch (Exception e) {
			job.fail(e);
		}
	}

	private ACell doFailTask(ACell input, RequestContext ctx) {
		AString agentId = ctx.getAgentId();
		Blob taskId = ctx.getTaskId();
		if (agentId == null || taskId == null) {
			throw new InvalidInputException(
				"agent:failTask requires task scope (agentId + taskId in RequestContext)");
		}

		ACell errorCell = RT.getIn(input, Fields.ERROR);
		AString errorStr = (errorCell == null) ? Strings.create("Task failed") : Strings.create(errorCell.toString());
		return resolveTask(ctx, Status.FAILED, errorStr);
	}

	private static final AString STALE_COMPLETE = Strings.intern(
		"Task received continuation input; process the updated task before completing");
	private static final AString STALE_FAIL = Strings.intern(
		"Task received continuation input; process the updated task before failing");

	/** Validate and resolve the same revision, including any change to the next wake. */
	private ACell resolveTask(RequestContext ctx, AString status, ACell value) {
		AString agentId = ctx.getAgentId();
		Blob taskId = ctx.getTaskId();
		boolean completing = Status.COMPLETE.equals(status);
		ACell removed = engine.getVenueState().transact(draft -> {
			Agent agent = agentIn(draft, ctx.getUserDID(), agentId);
			if (agent == null || agent.isTerminated()) {
				throw new NotFoundException(AGENT_NOT_FOUND.formatted(agentId), agentId.toString());
			}
			ACell row = agent.getTasks().get(taskId);
			long revision = ctx.getTaskRevision();
			refuseIfStopped(agent, taskId, ctx);
			if (row == null) throw new NotFoundException(TASK_NOT_FOUND + taskId, taskId.toHexString());
			if (Task.isStale(row, revision)) return null;
			ACell result = completing ? conformingResult(taskId, row, value) : value;
			ACell task = agent.resolveTask(taskId, revision, ctx.getClaim(),
				completion(taskId, row, status, completing ? Fields.OUTPUT : Fields.ERROR, result));
			if (task == null) throw new NotFoundException(TASK_NOT_FOUND + taskId, taskId.toHexString());
			reconcileTaskWake(draft, agent, task);
			return task;
		});
		if (removed == null) return Maps.of(Fields.AGENT_ID, agentId, Fields.TASK_ID, taskId,
			Fields.STATUS, Status.STARTED, Fields.REASON, completing ? STALE_COMPLETE : STALE_FAIL);
		if (Task.wakeTime(removed) > 0) engine.gridScheduler().scheduleChanged();
		return Maps.of(Fields.AGENT_ID, agentId, Fields.TASK_ID, taskId, Fields.STATUS, status);
	}

	/** Opening of the refusal of a result a strict task's response schema rejects; the schema's reason follows. */
	public static final String RESULT_NONCONFORMING = "Result does not conform to this task's response schema — ";

	/**
	 * The result a task takes for {@code result}. Runtime-independent
	 * completion seam (#380): a strict requester schema is authoritative here,
	 * so every harness, a reply that completes a task, and any non-LLM runtime
	 * get identical enforcement. A JSON string is promoted to its structured
	 * value when that is what the schema describes.
	 *
	 * @throws InvalidInputException when a strict schema rejects it, saying why
	 */
	private static ACell conformingResult(Blob taskId, ACell task, ACell result) {
		if (!CVMBool.TRUE.equals(RT.getIn(task, Fields.STRICT))) return result;
		AMap<AString, ACell> schema = RT.ensureMap(RT.getIn(task, Fields.RESPONSE_SCHEMA));
		if (schema == null) {
			throw new InvalidInputException(STRICT_NO_SCHEMA + taskId);
		}
		ACell candidate = result;
		AString stringResult = RT.ensureString(result);
		if (stringResult != null) {
			try {
				ACell parsed = JSON.parse(stringResult.toString());
				if (JsonSchema.validate(schema, parsed) == null) candidate = parsed;
			} catch (Exception ignored) {
				// The raw string may itself be the schema-conforming value.
			}
		}
		String schemaError = JsonSchema.validate(schema, candidate);
		if (schemaError != null) throw new InvalidInputException(RESULT_NONCONFORMING + schemaError);
		return candidate;
	}

	/** Why a park was refused: no delay, or one that is not a positive number of milliseconds. */
	public static final String PARK_DELAY_REQUIRED = "agent:parkTask requires delay, a positive number of milliseconds";

	/**
	 * Parks the in-scope task: it stays open, and is brought back to the agent
	 * after {@code delay} milliseconds (AGENT_TASKS.md §6). The wake is the
	 * task's own, committed as any thread wake is, so new input brings the
	 * task back sooner, and a task resolved or cancelled first is not brought
	 * back. The {@code reason}, if any, becomes the task Job's progress, which
	 * its requester sees. Returns {@code {agentId, taskId, status: STARTED, wakeTime}}.
	 */
	private void handleParkTask(Job job, ACell input, RequestContext ctx) {
		try {
			job.setStatus(Status.STARTED);
			job.completeWith(doParkTask(input, ctx));
		} catch (Exception e) {
			job.fail(e);
		}
	}

	private ACell doParkTask(ACell input, RequestContext ctx) {
		AString agentId = ctx.getAgentId();
		Blob taskId = ctx.getTaskId();
		if (agentId == null || taskId == null) {
			throw new InvalidInputException(
				"agent:parkTask requires task scope (agentId + taskId in RequestContext)");
		}
		if (!(RT.getIn(input, Fields.DELAY) instanceof CVMLong delay) || delay.longValue() <= 0) {
			throw new InvalidInputException(PARK_DELAY_REQUIRED);
		}
		Agent agent = requireAgent(ctx.getUserDID(), agentId);
		if (agent.getTasks().get(taskId) == null) {
			throw new NotFoundException(TASK_NOT_FOUND + taskId, taskId.toHexString());
		}
		refuseIfStopped(agent, taskId, ctx);
		Scheduler scheduler = engine.gridScheduler();
		if (scheduler == null) throw new UnsupportedException(PARK_UNAVAILABLE);
		long wakeTime = engine.currentTimestamp().longValue() + delay.longValue();
		scheduler.setThreadWakeTime(ctx.getUserDID(), agent, Agent.ThreadKind.TASK, taskId, wakeTime);
		AString reason = RT.ensureString(RT.getIn(input, Fields.REASON));
		Job request = engine.jobs().getJob(taskId);
		if (request != null && reason != null) request.progress(reason.toString(), null);
		return Maps.of(
			Fields.AGENT_ID,  agentId,
			Fields.TASK_ID,   taskId,
			Fields.STATUS,    Status.STARTED,
			Fields.WAKE_TIME, CVMLong.create(wakeTime));
	}

	/** Why a park was refused: this venue runs no scheduler to bring the task back. */
	public static final String PARK_UNAVAILABLE = "Tasks cannot be parked on this venue: it runs no scheduler";

	/** Refuses a task resolution the cycle could not make because it was stopped (AGENT_LOOP.md §2.5.1). */
	private static void refuseIfStopped(Agent agent, Blob taskId, RequestContext ctx) {
		if (ctx.getClaim() != null && !agent.holdsClaim(ctx.getClaim())) {
			throw new InvalidStateException(CYCLE_STOPPED.formatted(taskId));
		}
	}

	/**
	 * What a resolved task's request settles with ({@link Agent#resolveTask}):
	 * the task's ID and outcome, and its session. Shared by
	 * {@link #handleCompleteTask} and {@link #handleFailTask}.
	 */
	private static AMap<AString, ACell> completion(Blob taskId, ACell task,
			AString status, AString valueField, ACell value) {
		AMap<AString, ACell> envelope = Maps.of(
			Fields.ID,     taskId,
			Fields.STATUS, status,
			valueField,    value);
		ACell sid = extractTaskSessionId(task);
		return (sid != null) ? envelope.assoc(Fields.SESSION_ID, sid) : envelope;
	}

	/** {@code record} with the code and info the failed {@code source} carries, if any. */
	private static AMap<AString, ACell> withFailureCode(AMap<AString, ACell> record, ACell source) {
		for (AString key : new AString[] {Fields.ERROR_CODE, Fields.INFO}) {
			ACell value = RT.getIn(source, key);
			if (value != null) record = record.assoc(key, value);
		}
		return record;
	}

	/** A resolved task's outcome as a timeline entry's {@code taskResults} records it. */
	private static AMap<AString, ACell> taskResult(AMap<AString, ACell> completion) {
		return Status.FAILED.equals(RT.ensureString(completion.get(Fields.STATUS)))
			? withFailureCode(Maps.of(Fields.STATUS, Status.FAILED, Fields.ERROR, completion.get(Fields.ERROR)), completion)
			: Maps.of(Fields.STATUS, Status.COMPLETE, Fields.OUTPUT, completion.get(Fields.OUTPUT));
	}

	/** The agent as a venue transaction's draft holds it, or null when it is gone. */
	private static Agent agentIn(VenueState draft, AString ownerDID, AString agentId) {
		User owner = draft.users().user(ownerDID);
		return (owner == null) ? null : owner.agent(agentId);
	}

	/** Taking only queued work lets a concurrent completion win over cancellation. */
	private boolean takeTaskIn(VenueState draft, Agent agent, Blob taskId, List<Runnable> after) {
		ACell removed = agent.takeTask(taskId);
		if (reconcileTaskWake(draft, agent, removed)) after.add(engine.gridScheduler()::scheduleChanged);
		return removed != null;
	}

	/** A task found after its request finished, including during restart. */
	private void discardFinishedTask(Agent agent, Blob taskId) {
		if (engine.getVenueState().discardFinishedTask(agent, taskId)) engine.gridScheduler().scheduleChanged();
	}

	private static boolean reconcileTaskWake(VenueState draft, Agent agent, ACell removed) {
		if (Task.wakeTime(removed) <= 0) return false;
		draft.rescheduleAgentWake(agent.getOwner(), agent.getAgentId());
		return true;
	}

	/**
	 * Settles a request's job: a recorded one in the venue transaction
	 * {@code draft} belongs to, collecting into {@code after} the notification
	 * that releases its callers once that commits; one held only in memory
	 * after the commit, as is one whose record went with its owner's account,
	 * which settling it live finds.
	 */
	private static void settle(VenueState draft, Job job, List<Runnable> after,
			java.util.function.Function<VenueJob, Runnable> inDraft, java.util.function.Consumer<Job> live) {
		if (job == null) return;
		if (job.isRecorded() && job instanceof VenueJob recorded) {
			try {
				Runnable notification = inDraft.apply(recorded);
				if (notification != null) after.add(notification);
				return;
			} catch (covia.exception.AuthException erased) {
				// The owner's account was deleted and made again since the job began
			}
		}
		after.add(() -> { if (!job.isFinished()) live.accept(job); });
	}

	/**
	 * Hands back the tasks an agent resolved in a transaction of their own, as
	 * a merge does with its cycle's: for a cycle that stopped before its merge,
	 * or a restart that came in between.
	 */
	private void handBackResolved(AString ownerDID, AString agentId) {
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent == null || agent.getResolved().isEmpty()) return;
		Map<Blob, WriteContext> writeContexts = new java.util.HashMap<>();
		Handback handback = engine.getVenueState().transact(draft -> {
			Handback run = new Handback(ownerDID, agentId, writeContexts);
			Agent current = agentIn(draft, ownerDID, agentId);
			if (current != null) run.settleAll(draft, current);
			return run;
		});
		handback.afterCommit();
	}

	/** The context a request's output write is made in, or why there is none. */
	private record WriteContext(RequestContext ctx, String unavailable) {}

	/**
	 * The context a request's output write is made in: as the request arrived,
	 * with its raw credentials ({@link #outputContexts}); after a restart, as
	 * its caller acts now ({@link JobManager#callerContext}).
	 */
	private WriteContext writeContext(Job request) {
		RequestContext live = outputContexts.get(request.getID());
		if (live != null) return new WriteContext(live, null);
		try {
			return new WriteContext(engine.jobs().callerContext(request), null);
		} catch (covia.exception.AuthException unavailable) {
			return new WriteContext(null, unavailable.getMessage());
		}
	}

	/** A resolved task's write to another venue or a view, made after its handback commits. */
	private record OutsideWrite(Blob taskId, Job request, AString path, RequestContext ctx,
			ACell output, AMap<AString, ACell> receipt) {}

	/**
	 * A handback's output write: whether it was made in the venue's lattice, and
	 * the notification its request's completion runs after commit, or null.
	 */
	private record LocalWrite(boolean local, Runnable notification) {}

	/** Discards a handback's write: its request finished first, cancelled, so it writes nothing. */
	@SuppressWarnings("serial")
	private static final class RequestFinished extends RuntimeException {
		RequestFinished() { super(null, null, false, false); }
	}

	/**
	 * Hands back an agent's resolved tasks ({@link Agent#resolveTask}) in a
	 * venue transaction, with whatever else that transaction commits: each task
	 * leaves the agent, its request's local {@code outputPath} is written, and
	 * its request job settles. A write to another venue or a view cannot join
	 * the transaction: its task stays resolved, and the write and the settling
	 * follow the commit, the task meanwhile in {@link #handbacksInFlight}. One
	 * per run of the transaction's body, which returns it: the body may run
	 * more than once, and {@link #afterCommit} runs on the one that committed.
	 */
	private final class Handback {
		private final AString ownerDID;
		private final AString agentId;
		/**
		 * Each request's write context, shared by every run of the body: the
		 * caller's standing is read once per handback, as a live request's is
		 * once on arrival, however often a conflict makes the body run again.
		 */
		private final Map<Blob, WriteContext> writeContexts;
		private final List<Runnable> after = new ArrayList<>();
		private final List<Blob> settled = new ArrayList<>();
		private final List<OutsideWrite> outside = new ArrayList<>();
		private Index<Blob, ACell> results;

		/** @param writeContexts the write contexts, one map for every run of the body */
		Handback(AString ownerDID, AString agentId, Map<Blob, WriteContext> writeContexts) {
			this.ownerDID = ownerDID;
			this.agentId = agentId;
			this.writeContexts = writeContexts;
		}

		/**
		 * What the draft's agent resolved, as a timeline entry's
		 * {@code taskResults}, passing over writes in flight; null when nothing.
		 */
		Index<Blob, ACell> taskResults(Agent agent) {
			Index<Blob, ACell> found = Index.none();
			for (var e : agent.getResolved().entrySet()) {
				if (handbacksInFlight.contains(e.getKey())) continue;
				found = found.assoc(e.getKey(), taskResult(RT.ensureMap(e.getValue())));
			}
			results = found.isEmpty() ? null : found;
			return results;
		}

		/** The task results {@link #taskResults} last found, or null. */
		Index<Blob, ACell> results() {
			return results;
		}

		/** Settles every task the draft's agent resolved, passing over writes in flight. */
		void settleAll(VenueState draft, Agent agent) {
			for (var e : agent.getResolved().entrySet()) {
				if (!handbacksInFlight.contains(e.getKey())) settle(draft, agent, e.getKey(), RT.ensureMap(e.getValue()));
			}
		}

		private void settle(VenueState draft, Agent agent, Blob taskId, AMap<AString, ACell> completion) {
			Job request = engine.jobs().getJob(taskId);
			if (Status.FAILED.equals(RT.ensureString(completion.get(Fields.STATUS)))) {
				ACell err = completion.get(Fields.ERROR);
				AString code = RT.ensureString(completion.get(Fields.ERROR_CODE));
				end(draft, agent, taskId, request, (code == null) ? null : code.toString(),
					(err == null) ? "Task failed" : err.toString(), RT.ensureMap(completion.get(Fields.INFO)));
				return;
			}
			AString outputPath = (request == null) ? null
				: RT.ensureString(RT.getIn(request.getData(), Fields.INPUT, Fields.OUTPUT_PATH));
			if (outputPath == null) {
				// Compatibility contract: without outputPath the exact
				// historical envelope (including the full output) survives.
				agent.removeTask(taskId);
				settled.add(taskId);
				AgentAdapter.settle(draft, request, after, recorded -> recorded.completeIn(draft, completion),
					live -> live.completeWith(completion));
				return;
			}
			String handoff = "Output handoff failed for '" + outputPath + "': ";
			WriteContext context = writeContexts.computeIfAbsent(taskId, id -> writeContext(request));
			if (context.ctx() == null) {
				end(draft, agent, taskId, request, handoff + context.unavailable());
				return;
			}
			if (!(engine.getAdapter("covia") instanceof CoviaAdapter covia)) {
				end(draft, agent, taskId, request, handoff + "covia adapter is unavailable");
				return;
			}
			// As handleRequest refuses it, for a request taken before it did: the
			// write would commit with the completion that removes it
			if (java.util.Objects.equals(taskId, CoviaAdapter.scratchJob(context.ctx(), outputPath))) {
				end(draft, agent, taskId, request, handoff + OUTPUT_PATH_OWN_SCRATCH);
				return;
			}
			ACell output = completion.get(Fields.OUTPUT);
			AMap<AString, ACell> receipt = buildOutputReceipt(completion, outputPath, output);
			LocalWrite write;
			try {
				// The write and the request's completion commit together, or neither does
				write = draft.transact(inner -> {
					if (!covia.writeIn(inner, context.ctx(), outputPath, output)) return new LocalWrite(false, null);
					if (!request.isRecorded()) return new LocalWrite(true, null);
					Runnable notification = ((VenueJob) request).completeIn(inner, receipt);
					if (notification == null) throw new RequestFinished();
					return new LocalWrite(true, notification);
				});
			} catch (RequestFinished finished) {
				agent.removeTask(taskId);
				settled.add(taskId);
				return;
			} catch (RuntimeException refused) {
				end(draft, agent, taskId, request, handoff + describeFailure(refused));
				return;
			}
			if (!write.local()) {
				outside.add(new OutsideWrite(taskId, request, outputPath, context.ctx(), output, receipt));
				return;
			}
			agent.removeTask(taskId);
			settled.add(taskId);
			after.add((write.notification() != null) ? write.notification()
				: () -> { if (!request.isFinished()) request.completeWith(receipt); });
		}

		/** The task leaves the agent and its request fails with {@code error}. */
		private void end(VenueState draft, Agent agent, Blob taskId, Job request, String error) {
			end(draft, agent, taskId, request, null, error, null);
		}

		private void end(VenueState draft, Agent agent, Blob taskId, Job request, String code, String error,
				AMap<AString, ACell> details) {
			agent.removeTask(taskId);
			settled.add(taskId);
			AgentAdapter.settle(draft, request, after, recorded -> recorded.failIn(draft, code, error, details),
				live -> live.fail(code, error, details));
		}

		/** Releases the settled requests' callers and starts the writes that could not join the transaction. */
		void afterCommit() {
			for (Blob taskId : settled) outputContexts.remove(taskId);
			for (Runnable notification : after) notification.run();
			for (OutsideWrite write : outside) writeOutside(write);
		}

		/** Makes a write outside the venue's lattice, then settles its request and lets its task go, together. */
		private void writeOutside(OutsideWrite w) {
			handbacksInFlight.add(w.taskId());
			CompletableFuture<ACell> write;
			try {
				write = ((CoviaAdapter) engine.getAdapter("covia")).writeResolvedPath(w.ctx(), w.path(), w.output());
			} catch (Exception ex) {
				write = CompletableFuture.failedFuture(ex);
			}
			write.whenComplete((ignored, failure) -> {
				try {
					String error = (failure == null) ? null
						: "Output handoff failed for '" + w.path() + "': " + describeFailure(failure);
					List<Runnable> released = StoreAttempts.run(() -> engine.getVenueState().transact(draft -> {
						List<Runnable> work = new ArrayList<>();
						Agent agent = agentIn(draft, ownerDID, agentId);
						if (agent != null) agent.removeTask(w.taskId());
						if (error == null) {
							AgentAdapter.settle(draft, w.request(), work,
								recorded -> recorded.completeIn(draft, w.receipt()), live -> live.completeWith(w.receipt()));
						} else {
							AgentAdapter.settle(draft, w.request(), work,
								recorded -> recorded.failIn(draft, error), live -> live.fail(error));
						}
						return work;
					}));
					outputContexts.remove(w.taskId());
					released.forEach(Runnable::run);
				} catch (RuntimeException unsettled) {
					// The task stays resolved: a restart hands it back again
					if (!engine.isClosing()) log.error("Could not settle the output handoff of task {}", w.taskId(), unsettled);
				} finally {
					handbacksInFlight.remove(w.taskId());
				}
			});
		}
	}

	/** Small completion envelope used only when outputPath was requested. */
	private static AMap<AString, ACell> buildOutputReceipt(
			AMap<AString, ACell> envelope, AString outputPath, ACell output) {
		AMap<AString, ACell> receipt = Maps.of(
			Fields.ID, envelope.get(Fields.ID),
			Fields.STATUS, Status.COMPLETE,
			Fields.OUTPUT_PATH, outputPath,
			Fields.BYTES, CVMLong.create(Cells.storageSize(output)));
		Blob sid = Ids.stored(envelope.get(Fields.SESSION_ID));
		return (sid != null) ? receipt.assoc(Fields.SESSION_ID, sid) : receipt;
	}

	// ========== Durability: tasks and chats outlive the process ==========

	@Override public boolean supportsMultiTurn() { return true; }

	/**
	 * A message to an agent's job is a message to the agent, admitted by
	 * {@code job/message} on the job, so it asks the rules on talking to that
	 * agent, in the job's session when it has one ({@link Engine#requireRules}).
	 */
	@Override public void requireMayMessage(Job job, RequestContext ctx) {
		AString address = RT.ensureString(job.getData().get(Fields.ADDRESS));
		if (address == null) return;
		Blob sid = Ids.stored(job.getData().get(Fields.SESSION_ID));
		engine.requireRules(ctx, (sid == null) ? address : Engine.sessionResource(address, sid), Abilities.AGENT_MESSAGE, null);
	}

	@Override public void handleMessage(Job job, AMap<AString, ACell> messageRecord) {
		// A native agent takes messages in its sessions and tasks (agent:message), not through its jobs
		if (!externalAgents().owns(job)) throw new UnsupportedException(JobManager.JOB_NO_MESSAGES + job.getID());
		Job child = externalAgents().child(job);
		if (child == null) throw new InvalidStateException(ExternalAgents.MISSING_CHILD);
		AString owner = externalAgents().owner(job);
		Agent agent = engine.getAgent(owner, RT.ensureString(job.getData().get(Fields.AGENT_ID)));
		externalAgents().backend(externalAgents().stored(agent)).handleMessage(child, messageRecord);
	}

	/**
	 * A request Job is the task itself and a chat Job is answered from the
	 * session's durable pending envelope: neither holds a thread, and both
	 * are queued on the agent record. They therefore survive the process —
	 * left as they are at shutdown, and at boot kept whenever their intake is
	 * still on the agent (a chat re-registers as a waiter so the next cycle
	 * answers it). Anything else — a trigger wait holds a thread for one
	 * cycle — takes the framework default.
	 */
	@Override
	public void suspendJob(Job job) {
		if (externalAgents().owns(job)) return;
		if (intakeStillQueued(job, false)) return;
		super.suspendJob(job);
	}

	@Override
	public void recoverJob(Job job) {
		if (externalAgents().recover(job)) return;
		if (intakeStillQueued(job, true)) return;
		super.recoverJob(job);
	}

	/**
	 * True when {@code job} is a queued (PENDING or STARTED) request whose task
	 * is still in the agent's tasks Index, or a chat whose envelope is still pending
	 * on its session. With {@code reattach}, a chat is re-registered as a
	 * waiter on the session so the next cycle completes it.
	 */
	private boolean intakeStillQueued(Job job, boolean reattach) {
		AString status = job.getStatus();
		if (!Status.PENDING.equals(status) && !Status.STARTED.equals(status)) return false;
		AMap<AString, ACell> data = job.getData();
		AString address = RT.ensureString(data.get(Fields.ADDRESS));
		AString agentId = RT.ensureString(data.get(Fields.AGENT_ID));
		if (address == null || agentId == null) return false;
		int split = address.toString().lastIndexOf("/g/");
		if (split < 0) return false;
		AString ownerDID = Strings.create(address.toString().substring(0, split));
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent == null) return false;
		Blob jobId = job.getID();
		Index<Blob, ACell> tasks = agent.getTasks();
		if ((tasks != null && tasks.containsKey(jobId)) || agent.getResolved().containsKey(jobId)) {
			return true;
		}
		Blob sid = Ids.stored(data.get(Fields.SESSION_ID));
		if (sid == null) return false;
		AVector<ACell> pending = agent.session(sid).pending();
		for (long i = 0; i < pending.count(); i++) {
			if (!java.util.Objects.equals(jobId, Session.chatJob(pending.get(i)))) continue;
			if (reattach) {
				activeChats
					.computeIfAbsent(new AgentKey(ownerDID, agentId), k -> new ConcurrentHashMap<>())
					.computeIfAbsent(sid, k -> new ConcurrentHashMap<>())
					.put(jobId, job);
			}
			return true;
		}
		return false;
	}

	// ========== Wake and run management ==========

	/**
	 * Parses the {@code wait} parameter from tool input.
	 * <ul>
	 *   <li>{@code false} or absent → 0 (async, return immediately)</li>
	 *   <li>{@code true} or {@code "true"} → -1 (block indefinitely)</li>
	 *   <li>positive integer → timeout in milliseconds</li>
	 * </ul>
	 */
	static long parseWaitMs(ACell input) {
		ACell waitCell = RT.getIn(input, Fields.WAIT);
		if (CVMBool.TRUE.equals(waitCell) || Strings.create("true").equals(waitCell)) return -1;
		if (waitCell instanceof CVMLong l && l.longValue() > 0) return l.longValue();
		return 0;
	}

	/**
	 * Awaits a run cycle completion future according to the wait policy, then
	 * completes the job. If {@code waitMs == 0} or {@code completion == null},
	 * completes immediately with the {@code immediateResult}. Otherwise blocks
	 * for the specified duration and calls {@code resultMapper} on the cycle result.
	 *
	 * @param job The job to complete
	 * @param completion Run cycle future (may be null)
	 * @param waitMs Wait policy: 0=async, -1=indefinite, >0=timeout ms
	 * @param immediateResult Result to return when not waiting
	 * @param resultMapper Maps the cycle result to a job result when waiting completes
	 */
	void awaitRunCompletion(Job job, CompletableFuture<ACell> completion, long waitMs,
			ACell immediateResult, java.util.function.Function<ACell, ACell> resultMapper) {
		job.setStatus(Status.STARTED);
		if (waitMs == 0 || completion == null) {
			job.completeWith(immediateResult);
			return;
		}
		if (job.isFinished()) return;
		// Make the blocking wait cancellable: the job's own future races against
		// the shared run-loop future, so a cancel unblocks THIS wait without
		// cancelling the loop. Other waiters attached to `completion` are
		// unaffected, and we never touch `completion` itself.
		CompletableFuture<ACell> finished = new CompletableFuture<>();
		job.future().whenComplete((r, e) -> finished.complete(null));
		CompletableFuture<ACell> raced = completion.applyToEither(finished, x -> x);
		try {
			ACell cycleResult = (waitMs < 0)
				? raced.join()
				: raced.get(waitMs, TimeUnit.MILLISECONDS);
			// A cancel during the wait already set CANCELLED — don't overwrite it
			// with a stale completion result.
			if (!job.isFinished()) job.completeWith(resultMapper.apply(cycleResult));
		} catch (Exception e) {
			// Bounded wait elapsed, or the loop future failed: RUNNING snapshot,
			// unless a cancel already finished the job.
			if (!job.isFinished()) job.completeWith(immediateResult);
		} finally {
			// Detach `raced` from `completion` on the timeout path so a
			// never-draining loop doesn't accumulate dependents.
			finished.complete(null);
		}
	}

	/**
	 * Waits for the agent's in-flight run (if any) to reach a rest state
	 * (SLEEPING, SUSPENDED or TERMINATED) and returns that state.
	 *
	 * <p><b>Pure observer — it never wakes or starts the agent.</b> It reads the
	 * run loop's existing completion future from {@link #runningLoops} (the same
	 * future {@code agent:trigger} awaits): if a run is in flight it attaches and
	 * waits; otherwise the agent is already at rest and the current status is
	 * returned at once. No status polling, no thread to leak, and — unlike a
	 * {@code wakeAgent} call — no side effect on the shared engine. A run that
	 * ends via error (the loop suspends the agent and completes the future
	 * exceptionally) still counts as finished; only a run still RUNNING past
	 * {@code timeoutMs} times out.</p>
	 *
	 * <p>Intended for callers observing a run they already triggered; it does not
	 * wait for a run that has not started yet.</p>
	 *
	 * @return the rest state reached (SLEEPING / SUSPENDED / TERMINATED)
	 * @throws TimeoutException if the run is still RUNNING after {@code timeoutMs}
	 */
	AString awaitRunFinished(AString agentId, RequestContext ctx, long timeoutMs)
			throws TimeoutException {
		CompletableFuture<ACell> f = runningLoops.get(new AgentKey(ctx.getUserDID(), agentId)); // observe only — do NOT wake
		if (f != null && !f.isDone()) {
			try {
				f.get(timeoutMs, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				throw e; // genuinely still running — caller's bound exceeded
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (java.util.concurrent.ExecutionException e) {
				// Run finished via error: the loop suspended the agent and
				// completed the future exceptionally. That is still a finish.
			}
		}
		Agent agent = engine.getAgent(ctx.getUserDID(), agentId);
		return agent == null ? Agent.TERMINATED : agent.getStatus();
	}

	/**
	 * Wakes the agent: launches a fresh run loop if none is currently running.
	 * What the loop runs for is already on the lattice, written before this
	 * call: a message, a task, or a trigger's wake ({@link Agent#wake}).
	 * Returns the live loop's completion
	 * future, or null if the agent doesn't exist or has no work. A caller may
	 * come late, when the running loop has already taken what it wrote, and
	 * then there is nothing to run for.
	 *
	 * <p>All run-loop concurrency flows through this single entry point.
	 * Launch is serialised by {@link ConcurrentHashMap#compute} on
	 * {@link #runningLoops} — at most one virtual thread per agent. Wakes
	 * that arrive during a live attempt write to the lattice (session.pending,
	 * tasks) and are picked up by the running loop's {@code hasWork()} check
	 * at the top of the next iteration; they do not need to be signalled
	 * across threads. RUNNING is persisted for observers, while this map remains
	 * the authoritative concurrency primitive.</p>
	 *
	 * <p>This is a pure mechanism keyed on the agent's address
	 * ({@code ownerDID} + {@code agentId}): it runs the agent as its owner,
	 * regardless of who triggered the wake. Authorization (may this caller
	 * wake this agent?) and provenance (who sent the message) are the
	 * responsibility of the entry handler, which knows the request and
	 * records the caller before calling here. The waking caller's identity
	 * never reaches the run loop. (#91)</p>
	 *
	 * @param ownerDID the DID whose namespace the agent lives in — the identity
	 *              the run loop executes as
	 */
	public CompletableFuture<ACell> wakeAgent(AString ownerDID, AString agentId) {
		// A wake that is lost leaves the agent asleep with its work queued
		return StoreAttempts.run(() -> launchLoop(ownerDID, agentId));
	}

	/** Attaches to the agent's live run loop or launches one, as {@link #wakeAgent(AString, AString)} says. */
	private CompletableFuture<ACell> launchLoop(AString ownerDID, AString agentId) {
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent == null) return null;
		if (externalAgents().isExternal(agent)) return null;
		// Shutdown: no new loop. Queued work waits durably for the next boot.
		if (engine.isClosing()) return null;

		final AgentKey key = new AgentKey(ownerDID, agentId);

		// Fast path: live loop exists, attach to it. A done future in the
		// slot is treated as "no live loop" — the exiting loop removes it
		// in its finally block, but we may observe it briefly.
		CompletableFuture<ACell> existing = runningLoops.get(key);
		if (existing != null && !existing.isDone()) return existing;

		// A stopped agent does not run. RUNNING without a live slot is a stale
		// marker (normally cleared by startup) and must not lock the agent forever.
		if (agent.isStopped()) return null;

		// Gate: only start if there's work.
		if (!hasWork(agent)) return null;

		AString transitionOp = resolveTransitionOp(ownerDID, agentId);
		if (transitionOp == null) return null;

		// Atomic CAS: install our completion only if no other loop is live.
		// compute's function runs atomically under CHM's bucket lock, so the
		// check+install is a single operation — no lost-launch race with
		// concurrent wakeAgent calls.
		CompletableFuture<ACell> mine = new CompletableFuture<>();
		CompletableFuture<ACell> installed = runningLoops.compute(key, (k, cur) -> {
			if (cur != null && !cur.isDone()) return cur;
			return mine;
		});
		if (installed != mine) {
			// Someone else won the launch race — use their future.
			return installed;
		}

		// The run loop executes as the agent's HARNESS — a fresh context
		// carrying none of the waking caller's proofs, caps, job or session.
		// Which caller won the launch CAS above must never leak into the
		// agent's execution (#91). The harness is the agent's controller's frame
		// driving the agent's execution: what it starts, such as model calls,
		// records the controller, and names in the agent's config resolve in the
		// controller's namespace. The transition operation runs under it and
		// switches the agent's acts to the agent itself, under its caps, so what
		// the agent did is attributed to the agent (Engine.harnessContext,
		// Engine.stepContext, UCAN.md §5.4). A controller that could not act now
		// fails the launch.
		try {
			engine.harnessContext(ownerDID, agentId);
			if (!agent.tryRun()) {
				// Suspended or terminated since the status read above: an
				// administrative stop is never overwritten with RUNNING.
				runningLoops.remove(key, mine);
				mine.complete(null);
				return null;
			}
			engine.agentEvents().status(ownerDID, agentId, Agent.RUNNING, null);
			final CompletableFuture<ACell> finalCompletion = mine;
			Thread.ofVirtual().start(
				() -> executeRunLoop(agentId, ownerDID, finalCompletion));
		} catch (RuntimeException | Error t) {
			// Do not leave an authoritative live slot behind when launch itself
			// fails before the run loop can enter its own finally block.
			runningLoops.remove(key, mine);
			agent.sleep();
			mine.completeExceptionally(t);
			throw t;
		}
		return mine;
	}

	/** @deprecated a wake only runs an agent that has work: call {@link #wakeAgent(AString, AString)} */
	@Deprecated(forRemoval = true)
	public final CompletableFuture<ACell> wakeAgent(AString ownerDID, AString agentId, boolean force) {
		return wakeAgent(ownerDID, agentId);
	}

	/** Venue-mediated delivery to an already authorized local session. */
	public boolean deliverSessionMessage(AString ownerDID, AString agentId, Blob sessionId,
			AString caller, Blob jobId, ACell message) {
		if (!appendSessionMessage(engine.getVenueState().users(), ownerDID, agentId, sessionId, caller, jobId, message)) return false;
		engine.flush();
		wakeAgent(ownerDID, agentId);
		return true;
	}

	/**
	 * Venue-mediated delivery to an already authorized local session of a
	 * message from {@code from}: its principal is who the message is from and
	 * its route how it came, such as an adapter's own message
	 * ({@link AAdapter#sourceContext}). The caller owns authorization.
	 *
	 * @return false when there is no such session
	 * @throws UnavailableException when {@link #MAX_SESSION_WAITING} messages already wait there
	 */
	public boolean deliverSessionMessage(RequestContext from, AString ownerDID, AString agentId, Blob sessionId,
			ACell message) {
		Agent agent = engine.getAgent(ownerDID, agentId);
		Session session = (agent == null) ? null : agent.session(sessionId);
		AVector<ACell> waiting = (session == null) ? null : session.pending();
		if (waiting != null && waiting.count() >= MAX_SESSION_WAITING) {
			throw new UnavailableException(SESSION_FULL.formatted(waiting.count()));
		}
		if (!appendSessionMessage(engine.getVenueState().users(), ownerDID, agentId, sessionId,
				from.getAuthorityDID(), null, message, from.getRoute(), null)) return false;
		engine.flush();
		wakeAgent(ownerDID, agentId);
		return true;
	}

	/**
	 * Delivers a message about something an agent waited on (a tracked call's
	 * outcome, a HITL answer) inside a caller-owned users transaction. When the
	 * wait came from a task's cycle and that task is still queued in the
	 * session, the message is the task's next input, so only its cycle is
	 * shown it, however many tasks wait in the session; otherwise it goes to
	 * the session, as any message does. The caller owns authorization, and
	 * flushes and wakes the agent after commit.
	 *
	 * @param taskId the task whose cycle waited, or null
	 * @param caller who the message is from
	 * @param route what carried the request that sent it ({@link RequestContext#getRoute}), or null
	 * @param messageId identifies the message, so delivering it to the task again adds nothing
	 * @return whether the message reached the task or the session
	 */
	public boolean deliverToWaiter(covia.venue.Users users, AString ownerDID, AString agentId, Blob sessionId,
			Blob taskId, AString caller, AVector<ACell> route, AString messageId, ACell message) {
		return deliverToWaiter(users, ownerDID, agentId, sessionId, taskId, caller, route, messageId, message, null);
	}

	/**
	 * As {@link #deliverToWaiter(covia.venue.Users, AString, AString, Blob, Blob, AString, AVector, AString, ACell)},
	 * the envelope marked with the source its turn records when one is given
	 * ({@link Agent#SOURCE_TOOL_OUTCOME}).
	 */
	private boolean deliverToWaiter(covia.venue.Users users, AString ownerDID, AString agentId, Blob sessionId,
			Blob taskId, AString caller, AVector<ACell> route, AString messageId, ACell message, AString source) {
		var owner = users.user(ownerDID);
		Agent agent = (owner == null) ? null : owner.agent(agentId);
		if (agent == null || externalAgents().isExternal(agent)) return false;
		if (taskId != null) {
			AMap<AString, ACell> envelope = carried(Maps.of(Fields.CALLER, caller, Fields.MESSAGE, message), route, source);
			if (agent.appendTaskContinuation(taskId, sessionId, envelope, messageId)) return true;
		}
		return appendSessionMessage(users, ownerDID, agentId, sessionId, caller, null, message, route, source);
	}

	/**
	 * {@code envelope} with the route its message came by, empty when none was
	 * given ({@link #withRoute}), and the source its turn records when there is
	 * one.
	 */
	private static AMap<AString, ACell> carried(AMap<AString, ACell> envelope, AVector<ACell> route, AString source) {
		envelope = envelope.assoc(Fields.ROUTE, (route == null) ? Vectors.empty() : route);
		return (source == null) ? envelope : envelope.assoc(Agent.K_SOURCE, source);
	}

	/** Append to a known local session using the supplied component, including a
	 * transaction draft. The caller owns authorization and flush/wake after commit. */
	public boolean appendSessionMessage(covia.venue.Users users, AString ownerDID, AString agentId, Blob sessionId,
			AString caller, Blob jobId, ACell message) {
		return appendSessionMessage(users, ownerDID, agentId, sessionId, caller, jobId, message, null, null);
	}

	/**
	 * As {@link #appendSessionMessage(covia.venue.Users, AString, AString, Blob, AString, Blob, ACell)},
	 * the envelope carrying the route its message came by, empty when none is
	 * given ({@link #withRoute}), and the source its turn records when there is
	 * one.
	 */
	public boolean appendSessionMessage(covia.venue.Users users, AString ownerDID, AString agentId, Blob sessionId,
			AString caller, Blob jobId, ACell message, AVector<ACell> route, AString source) {
		var owner = users.user(ownerDID);
		Agent agent = owner == null ? null : owner.agent(agentId);
		if (agent == null || externalAgents().isExternal(agent)) return false;
		return appendSessionEnvelope(agent, sessionId, caller, carried(sessionEnvelope(caller, jobId, message), route, source));
	}

	/** The envelope a venue-delivered session message travels in: a chat when it names a {@code jobId}, else a message, stamped where it stands in the queue. */
	private AMap<AString, ACell> sessionEnvelope(AString caller, Blob jobId, ACell message) {
		AMap<AString, ACell> envelope = Maps.of(
			Fields.CALLER, caller,
			Fields.MESSAGE, message);
		return (jobId != null) ? envelope.assoc(Fields.JOB_ID, jobId) : queued(envelope);
	}

	/**
	 * A message's envelope stamped with where it stands in the agent's queue
	 * (AGENT_SESSIONS.md §5.5.2): the venue's next sequence value, which
	 * orders it against tasks and chats, whose Job ids carry their own.
	 */
	private AMap<AString, ACell> queued(AMap<AString, ACell> envelope) {
		return envelope.assoc(Fields.QUEUED, CVMLong.create(engine.jobs().nextSequence()));
	}

	private static boolean appendSessionEnvelope(Agent agent, Blob sessionId, AString caller,
			AMap<AString, ACell> envelope) {
		// The venue chose the session (the one that asked), not the caller: no party check.
		Agent.SessionIntake intake = agent.appendSessionPending(
			sessionId, caller, null, envelope, false, null);
		return intake == Agent.SessionIntake.APPLIED;
	}

	/**
	 * Tracks a tool call still running past its time limit (#607) in the
	 * agent's pending index, so its outcome is delivered exactly once, after a
	 * restart too. The entry names the session and the task whose cycle made
	 * the call, which keeps that task waiting for it, and the call as the
	 * model made it, which its outcome cites. When the job ends,
	 * {@link #deliverCallOutcome} moves its outcome from the index to that
	 * task, else the session; while the venue is closing the entry stays, and
	 * the restart delivers it instead ({@link #reconcileAgentAfterRestart}).
	 *
	 * @param job the call's recorded job: the call itself or its mirror
	 * @param taskId the task whose cycle made the call, or null
	 * @param call the model's call, {@code {toolCallId?, toolName?}}, or null
	 * @param claim the claim of the cycle that made the call, whose stop ends
	 *        the call too while that cycle runs, or null
	 */
	public void trackCall(AString ownerDID, AString agentId, Blob sessionId, Blob taskId, Job job,
			AMap<AString, ACell> call, ACell claim) {
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent == null) return;
		AMap<AString, ACell> entry = Maps.of(Fields.SESSION_ID, sessionId);
		if (taskId != null) entry = entry.assoc(Fields.TASK_ID, taskId);
		for (AString key : List.of(Fields.TOOL_CALL_ID, Fields.TOOL_NAME)) {
			ACell value = RT.getIn(call, key);
			if (value != null) entry = entry.assoc(key, value);
		}
		agent.addPending(job.getID(), entry);
		deliverWhenFinished(ownerDID, agentId, job);
		ActiveStep step = activeSteps.get(new AgentKey(ownerDID, agentId));
		if (step != null && claim != null && step.claim.equals(claim) && !step.outlasts(job)) {
			dropCall(ownerDID, agentId, job, step.cancellation.reason());
		}
	}

	/** Ends a tracked call whose turn was stopped: its outcome is delivered to nobody. */
	private void dropCall(AString ownerDID, AString agentId, Job job, String reason) {
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent != null) agent.removePending(job.getID());
		job.cancel(reason);
	}

	/** Whether a pending entry is a tracked call ({@link #trackCall}), whose outcome is delivered as a new input. */
	private static boolean isTrackedCall(ACell entry) {
		return RT.getIn(entry, Fields.SESSION_ID) != null;
	}

	/**
	 * Delivers a tracked call's outcome once its job ends, unless the venue is
	 * closing then. A delivery that fails is a venue bug: its entry stays, so
	 * the next start delivers it.
	 */
	private void deliverWhenFinished(AString ownerDID, AString agentId, Job job) {
		JobManager.whenFinished(job, () -> {
			if (engine.isClosing()) return;
			try {
				if (StoreAttempts.run(() -> deliverCallOutcome(ownerDID, agentId, job.getID(), job.getData()))) {
					engine.flush();
					wakeAgent(ownerDID, agentId);
				}
			} catch (RuntimeException | Error e) {
				log.error("Outcome of job {} not delivered to agent {}", job.getID(), agentId, e);
			}
		});
	}

	/**
	 * Moves a tracked call's outcome from the agent's pending index to the
	 * waiter its entry names ({@link #deliverToWaiter}: the task whose cycle
	 * made the call, else its session), in one transaction. Nothing happens
	 * when the entry has gone, so the outcome is delivered once. When the
	 * session has gone, the entry goes with nothing delivered, and a task left
	 * parked on it with nothing else to wait on fails. The caller flushes and
	 * wakes the agent. The outcome is attributed to whoever made the call
	 * ({@link #callMadeBy}), normally the agent itself.
	 *
	 * @param record the call's final record
	 * @return whether the outcome reached the task or the session
	 */
	private boolean deliverCallOutcome(AString ownerDID, AString agentId, Blob jobId, AMap<AString, ACell> record) {
		// Null when the call was not tracked, or its entry has gone
		CallDelivery delivery = engine.getVenueState().users().transact(draft -> {
			User owner = draft.user(ownerDID);
			Agent agent = (owner == null) ? null : owner.agent(agentId);
			if (agent == null || agent.getRecord() == null) return null;
			ACell entry = agent.getPending().get(jobId);
			Blob sid = Ids.stored(RT.getIn(entry, Fields.SESSION_ID));
			if (sid == null) return null;
			Blob taskId = Ids.stored(RT.getIn(entry, Fields.TASK_ID));
			agent.removePending(jobId);
			// The call's own outcome: the venue hands it back as the agent step's, vouching for whoever made the call
			AString madeBy = callMadeBy(record, ownerDID);
			AVector<ACell> route = Vectors.of(RequestContext.routeRecord(ADAPTER_NAME, madeBy, Maps.empty(), null));
			boolean delivered = deliverToWaiter(draft, ownerDID, agentId, sid, taskId, madeBy, route,
				Strings.create(jobId.toHexString()), callOutcome(jobId, record, entry),
				Agent.SOURCE_TOOL_OUTCOME);
			return new CallDelivery(delivered, taskId);
		});
		if (delivery == null) return false;
		if (!delivery.delivered()) {
			log.info("Outcome of job {} not delivered: agent {} has no such session", jobId, agentId);
			if (delivery.waitingTask() != null) failIfStranded(ownerDID, agentId, delivery.waitingTask());
		}
		return delivery.delivered();
	}

	/** Whether a tracked call's outcome reached its waiter, and the task that waited on it, or null. */
	private record CallDelivery(boolean delivered, Blob waitingTask) {}

	/**
	 * Fails a parked task with nothing left to wait on or run on
	 * ({@link #yieldIsBacked}), checked in the transaction that fails it: input
	 * arriving meanwhile keeps the task.
	 */
	private void failIfStranded(AString ownerDID, AString agentId, Blob taskId) {
		failTask(ownerDID, agentId, taskId, TASK_OUTCOME_UNDELIVERED, agent -> {
			Index<Blob, ACell> tasks = (agent == null) ? null : agent.getTasks();
			ACell row = (tasks == null) ? null : tasks.get(taskId);
			return Task.isParked(row) && !yieldIsBacked(agent, ownerDID, agentId, taskId, row);
		});
	}

	/** The principal that made a tracked call: its job's {@code caller}, read against {@code account}, which keeps the job. */
	static AString callMadeBy(AMap<AString, ACell> record, AString account) {
		return Attribution.caller(record, account);
	}

	/**
	 * A tracked call's outcome as its session receives it: the job, the call
	 * as the model made it (its id and tool name, when the pending entry has
	 * them), the operation and status, then its result or why it did not
	 * complete.
	 *
	 * @param entry the call's pending entry ({@link #trackCall})
	 */
	static AMap<AString, ACell> callOutcome(Blob jobId, AMap<AString, ACell> record, ACell entry) {
		AString status = RT.ensureString(record.get(Fields.STATUS));
		AMap<AString, ACell> outcome = Maps.of(Fields.JOB_ID, jobId);
		for (AString key : List.of(Fields.TOOL_CALL_ID, Fields.TOOL_NAME)) {
			ACell value = RT.getIn(entry, key);
			if (value != null) outcome = outcome.assoc(key, value);
		}
		outcome = outcome.assoc(Fields.OPERATION, record.get(Fields.OP)).assoc(Fields.STATUS, status);
		return Status.COMPLETE.equals(status)
			? outcome.assoc(Fields.RESULT, record.get(Fields.OUTPUT))
			: outcome.assoc(Fields.ERROR, record.get(Fields.ERROR));
	}

	/** Work is a session message waiting, a task with something to run on
	 *  ({@link Agent#isTaskReady}), or the agent's own wake fallen due
	 *  ({@link Agent#wake}); a parked task is not work. */
	private boolean hasWork(Agent agent) {
		long now = engine.currentTimestamp().longValue();
		return agent.sessions().hasPending() || agent.hasReadyTask(now) || agent.hasDueWake(now);
	}

	/**
	 * Records a forced trigger's wake on the agent, so that the next cycle to
	 * begin runs for it however the trigger and the run loop interleave, as a
	 * message's write does for the message (AGENT_LOOP.md §4.6). An agent
	 * triggering itself from its own cycle asks for no further cycle, and a
	 * trigger the agent cannot run records none: one during shutdown, one to an
	 * agent without a transition operation, or one to a stopped agent
	 * ({@link Agent#wake}).
	 *
	 * @return whether the wake was recorded, or joined one already pending
	 */
	private boolean recordTriggerWake(AgentTarget target, Agent agent, RequestContext ctx) {
		AString ownerDID = target.ownerDID();
		AString agentId = target.agentId();
		if (engine.isClosing() || resolveTransitionOp(ownerDID, agentId) == null) return false;
		if (isOwnLiveLoop(ownerDID, agentId, ctx.getAuthorityDID())) return false;
		return agent.wake();
	}

	/**
	 * The run that takes the agent's due wake: {@code run}, or, when that run
	 * ends with the wake still pending (a trigger that joined a run already
	 * past its last cycle), the run its exit re-check or this call starts.
	 */
	private CompletableFuture<ACell> untilWakeTaken(AString ownerDID, AString agentId,
			CompletableFuture<ACell> run) {
		return run.thenCompose(result -> {
			Agent agent = engine.getAgent(ownerDID, agentId);
			if (agent == null || !agent.hasDueWake(engine.currentTimestamp().longValue())) {
				return CompletableFuture.completedFuture(result);
			}
			CompletableFuture<ACell> next = wakeAgent(ownerDID, agentId);
			return (next == null) ? CompletableFuture.completedFuture(result)
				: untilWakeTaken(ownerDID, agentId, next);
		});
	}

	// ========== Run loop ==========

	/**
	 * Carries per-iteration outputs back to {@link #executeRunLoop}. The
	 * decision "continue looping" lives in the loop itself — it just checks
	 * {@code hasWork()} at the top of the next iteration, same criterion
	 * used at launch time.
	 */
	private record IterResult(ACell lastResult, Index<Blob, ACell> allTaskResults) {}

	/**
	 * Runs an agent's cycle loop on a single virtual thread. Each iteration:
	 * <ol>
	 *   <li>Checks for work on the lattice (session.pending, tasks). No work
	 *       (and no explicit wake) → exit the loop.</li>
	 *   <li>Picks one task / one session and builds transition input.</li>
	 *   <li>Invokes the transition and blocks on its future via
	 *       {@code .join()}. Virtual thread parking is cheap; a slow or
	 *       long-running ordinary op (HTTP, slow LLM) does not consume an OS
	 *       thread. Self-chat and other in-transition ops that enqueue more
	 *       work on the lattice are picked up by the same loop on the next
	 *       iteration — no cross-thread wake needed.</li>
	 *   <li>Merges the transition result (timeline, history, state, task
	 *       cleanup) and drains deferred task-completion envelopes.</li>
	 * </ol>
	 *
	 * <p>Clean exit is a three-step dance that closes the exit/wake race:
	 * loop exits → {@code finally} removes the loop from
	 * {@link #runningLoops} → re-checks {@code hasWork}. Any wake whose
	 * lattice write landed before that re-check is picked up and a fresh
	 * loop is launched via {@link #wakeAgent}. Any wake whose write lands
	 * after the re-check sees the empty launcher slot and launches its own
	 * loop — the CAS in {@code wakeAgent} guarantees at most one survives.</p>
	 */
	private void executeRunLoop(AString agentId, AString ownerDID, CompletableFuture<ACell> completion) {
		// Each cycle runs under the agent's harness context (Engine.harnessContext)
		// — never a waking caller's: its controller's frame, driving the agent's
		// execution in ownerDID's account.
		final AgentKey key = new AgentKey(ownerDID, agentId);
		ACell lastResult = null;
		int iteration = 0;
		Index<Blob, ACell> allTaskResults = Index.none();
		ActiveStep step = null;
		// Stuck-task detection (#215): the oldest task is re-presented every
		// cycle until it resolves, so the same task id recurring for the whole
		// iteration budget means the agent burned every cycle without progress.
		Blob stuckTaskId = null;
		int stuckCount = 0;
		// The live tap (#394): this launch is one run; each cycle below gets a
		// handle of its own, stamped on the cycle ctx for the transition.
		final AgentEvents.Run run = engine.agentEvents().beginRun(ownerDID, agentId);

		try {
			while (true) {
				if (++iteration > MAX_LOOP_ITERATIONS) {
					// The cap must be terminal for a stuck task, not a nap: the
					// task would survive the sleep, the post-exit re-check would
					// relaunch a fresh loop against it, and the wake/cap cycle
					// burns LLM spend forever while the caller's job pins
					// STARTED (#215). A cap hit on genuinely varied work (long
					// task queue, chat traffic) stays a benign sleep as before.
					if (stuckTaskId != null && stuckCount >= MAX_LOOP_ITERATIONS) {
						failStuckTask(ownerDID, agentId, stuckTaskId);
					}
					log.warn("Agent {} hit max loop iterations ({}), forcing sleep",
						agentId, MAX_LOOP_ITERATIONS);
					break;
				}

				Agent agent = engine.getAgent(ownerDID, agentId);
				if (agent == null) {
					run.end(Agent.TERMINATED);
					completion.completeExceptionally(
						new NotFoundException("Agent not found: " + agentId, agentId.toString()));
					return;
				}

				Index<Blob, ACell> tasks = agent.getTasks();
				Index<Blob, ACell> pending = agent.getPending();
				ACell currentState = agent.getState();

				// Honour external SUSPENDED/TERMINATED — if someone (e.g.
				// handleSuspend) flipped our status while we were between
				// iterations, exit promptly. The merge step preserves the
				// status via the same rule, so we won't clobber it here.
				if (agent.isStopped()) break;

				// Shutdown: stop here. Tasks and chats stay queued durably; the
				// next boot restores their Jobs and wakes the agent (recoverJob).
				if (engine.isClosing()) break;

				// Exit cleanly if no work remains, on the first iteration too: the
				// run before this one may have taken it as this one launched.
				// The finally block performs a post-exit re-check that closes
				// the exit/wake race without a lock.
				if (!hasWork(agent)) break;

				// Re-resolve the transition op every cycle: config is read at
				// transition time, and the record under this agentId may have
				// been replaced entirely (delete + recreate, #202) while this
				// loop was blocked — an op captured at launch must not process
				// the replacement agent's work.
				AString transitionOp = resolveTransitionOp(ownerDID, agentId);
				if (transitionOp == null) break;

				long startTs = engine.currentTimestamp().longValue();

				// One unit of work per cycle, the oldest in the agent's queue: a
				// ready task, or a session's queued messages up to and including
				// its first chat. Parked tasks wait for what they are waiting on.
				Pick pick = pickNext(agent, tasks, startTs);
				Map.Entry<Blob, ACell> pickedTask = pick.task();
				if (pickedTask != null) {
					if (stuckTaskId != null && stuckTaskId.equals(pickedTask.getKey())) {
						stuckCount++;
					} else {
						stuckTaskId = pickedTask.getKey();
						stuckCount = 1;
					}
				} else {
					stuckTaskId = null;
					stuckCount = 0;
				}
				if (pickedTask != null) {
					Job taskJob = engine.jobs().getJob(pickedTask.getKey());
					// Tasks are also a public lattice primitive and need not have a
					// corresponding Job. Only a present terminal Job invalidates one.
					if (taskJob != null && taskJob.isFinished()) {
						discardFinishedTask(agent, pickedTask.getKey());
						continue;
					}
				}
				AVector<ACell> formattedTasks = formatPickedTask(pickedTask);
				AVector<ACell> resolvedPending = resolveJobIds(pending, Fields.OUTPUT);

				// The cycle's session: its task's, or the session picked for its
				// queued messages. Read the session record ONCE and derive what
				// the cycle takes from it — a second lattice read would let a
				// message land in between, making the drain count, the adapter's
				// view and the timeline snapshot disagree about what was
				// presented. A session's cycle takes its first chat and the
				// messages ahead of it; a task's cycle takes only those messages,
				// since its reply is the task's (Session.taken).
				Blob pickedSession = pick.session();
				AMap<AString, ACell> pickedSessionRecord = null;
				AVector<ACell> filteredInbox = Vectors.empty();
				if (pickedSession != null) {
					pickedSessionRecord = agent.session(pickedSession).getRecord();
					if (pickedSessionRecord != null) {
						filteredInbox = Session.taken(pickedSessionRecord, pickedTask == null);
						pickedSessionRecord = pickedSessionRecord.assoc(Agent.KEY_PENDING, filteredInbox);
					}
				}

				// The cycle takes its input in one transaction, before its runtime
				// runs (AGENT_LOOP.md §4.4): the task's next input is marked shown,
				// the session is claimed, and the presented messages and the task's
				// input become turns in its conversation. Nothing after this may
				// abandon the cycle, since only its merge settles what it took.
				ACell pickedTaskInput = (pickedTask != null) ? Task.nextInput(pickedTask.getValue()) : null;
				// The cycle's claim (AGENT_LOOP.md §2.5.1): the cycle's own writes
				// take effect only while it is current, and a stop revokes it.
				ACell claim = Blob.createRandom(new java.util.Random(), 8);
				// A continuation keeps its own sender's provenance, not the requester's
				AVector<ACell> inputTurns = cycleInputTurns(filteredInbox, pickedTaskInput,
					(pickedTask != null) ? pickedTask.getKey() : null,
					(pickedTask != null) ? Task.nextInputSource(pickedTask.getValue()) : null, startTs);
				step = new ActiveStep(claim, pickedSession,
					(pickedTask != null) ? pickedTask.getKey() : null,
					(pickedTask != null) ? pickedTask.getKey()
						: filteredInbox.isEmpty() ? null : Session.chatJob(filteredInbox.get(filteredInbox.count() - 1)));
				activeSteps.put(key, step);
				Blob claimedSession = (pickedSessionRecord != null) ? pickedSession : null;
				AVector<ACell> presented = filteredInbox;
				Agent.CycleStart started = StoreAttempts.run(() -> agent.beginCycle(
					(pickedTask != null) ? pickedTask.getKey() : null,
					(pickedTask != null) ? pickedTask.getValue() : null,
					claimedSession, claim, inputTurns, presented));
				// Stopped, the top of the loop exits. Moved, what was picked changed
				// since and nothing was taken, so pick again.
				if (started == Agent.CycleStart.STOPPED || started == Agent.CycleStart.MOVED) {
					activeSteps.remove(key, step);
					continue;
				}
				if (started != Agent.CycleStart.SESSION) {
					// The task's session went before the cycle could claim it:
					// the task runs without one, and took none of its messages.
					pickedSessionRecord = null;
					filteredInbox = Vectors.empty();
				}

				// Per-cycle ctx: the harness as the agent's controller stands now,
				// read each cycle as its config is, driving the agent's execution
				// with the picked task and session and the cycle's claim, so its
				// steps (Engine.stepContext) address the right slot (n/, t/, c/)
				// and agent:completeTask / agent:failTask the right agent and task.
				// The scope is the agent's whatever account the controller's frame
				// is in, so it is set whole (RequestContext.inExecution).
				RequestContext harness = engine.harnessContext(ownerDID, agentId);
				RequestContext cycleCtx = harness.inExecution(new RequestContext.ExecutionScope(ownerDID, agentId, null,
					pickedSession, (pickedTask != null) ? pickedTask.getKey() : null,
					(pickedTask != null) ? Task.revision(pickedTask.getValue()) : -1L, claim));

				// PENDING means accepted and queued. STARTED begins when a cycle
				// takes the work: a request when its task is picked, a chat when
				// its message enters the conversation.
				if (pickedTask != null) {
					Job taskJob = engine.jobs().getJob(pickedTask.getKey());
					if (taskJob != null && Status.PENDING.equals(taskJob.getStatus())) {
						taskJob.setStatus(Status.STARTED);
					}
				}
				if (pickedSessionRecord != null) startTakenChats(key, pickedSession, filteredInbox);

				AMap<AString, ACell> transitionInput = Maps.of(
					Fields.AGENT_ID, agentId,
					Agent.KEY_STATE, currentState,
					Fields.TASKS, formattedTasks,
					Fields.PENDING, resolvedPending);
				if (pickedTaskInput != null) {
					transitionInput = transitionInput.assoc(Fields.NEW_INPUT, pickedTaskInput)
						.assoc(Agent.KEY_INPUT_SOURCE, withRecordedProvenance(Maps.empty(),
							Task.nextInputSource(pickedTask.getValue())));
					// The task is keyed by the delegating agent:request Job id; carry it
					// so a frame-owning harness can tie the request turn back to the
					// calling job, exactly as chat turns record their job id (#378).
					if (pickedTask != null) transitionInput = transitionInput.assoc(Fields.JOB_ID, pickedTask.getKey());
				}
				// The session as picked, its pending listing the messages this cycle
				// took, and the cycle's claim on it: a runtime that keeps its frames
				// live writes under that claim, fenced against any later cycle.
				if (pickedSessionRecord != null) {
					transitionInput = transitionInput.assoc(Fields.SESSION, pickedSessionRecord
						.assoc(Fields.SESSION_ID, pickedSession)
						.assoc(Agent.KEY_IN_CYCLE, claim));
				}
				// The config the cycle runs under: the agent's, with the picked
				// session's own settings, such as its model, in their place.
				AMap<AString, ACell> cycleConfig = configIn(agent.getRecord(), pickedSessionRecord);
				if (cycleConfig != null) {
					transitionInput = transitionInput.assoc(Agent.KEY_CONFIG, cycleConfig);
				}

				// Does the transition adapter write its own turns live
				// (lattice-resident frames)? Resolved from the ADAPTER, not the
				// transition output — an errored/cancelled transition produces no
				// output, and gating on output shape would re-append turns the
				// adapter already wrote live.
				boolean framesOwned = isFramesOwningOp(transitionOp, harness);

				// Invoke transition. Blocks on the vthread — cheap, and any
				// work the transition enqueues on the lattice (e.g. a nested
				// agent:chat that wakes this same agent) is naturally visible
				// to the next iteration via hasWork(). However the step ends, the
				// merge settles the cycle by its claim: a stop that revoked it
				// settles the cycle as stopped. A stop also ends what the step
				// is doing where it can (ActiveStep#endWork), but nothing here
				// depends on that.
				// The live tap (#394): announce the cycle with what it was given
				// and hand the transition the handle it emits through.
				AgentEvents.Cycle cycle = run.beginCycle(pickedSession,
					(pickedTask != null) ? pickedTask.getKey() : null,
					cycleStartData(transitionOp, filteredInbox, formattedTasks, resolvedPending));
				// A stop that came as the cycle began finds nothing to end yet, so
				// the transition does not start; one that comes later ends it.
				CompletableFuture<ACell> transitionFuture = step.isStopping()
					? CompletableFuture.failedFuture(new java.util.concurrent.CancellationException())
					: engine.jobs().invokeInternal(transitionOp, transitionInput,
						cycleCtx.withCancellation(step.cancellation).withCycle(cycle));
				step.runs(transitionFuture);
				if (step.isStopping()) step.endWork();
				else if (!agent.holdsClaim(claim)) {
					// Its agent was stopped just now, and has yet to ask the step to stop
					step.cancellation.cancel(null);
					transitionFuture.cancel(true);
				}

				ACell transitionResult;
				boolean cannotContinue = false;
				try {
					transitionResult = transitionFuture.join();
				} catch (java.util.concurrent.CancellationException ce) {
					transitionResult = Maps.of(Fields.ERROR, Strings.create(TRANSITION_CANCELLED));
				} catch (java.util.concurrent.CompletionException e) {
					Throwable cause = (e.getCause() != null) ? e.getCause() : e;
					// A failure that carries its cycle record (#392) still
					// writes the entry, with the inferences that ran before it.
					CycleRecord.Failure carried = CycleRecord.Failure.find(cause);
					Throwable reason = (carried != null && carried.getCause() != null) ? carried.getCause() : cause;
					cannotContinue = agentCannotContinue(reason, Session.config(pickedSessionRecord));
					transitionResult = failedTransition(reason, carried);
				}
				// The stop the cycle is settled by. A cycle stopped as it began held
				// no claim for the stop to revoke, so it is revoked here.
				CycleStop stop = step.finish();
				activeSteps.remove(key, step);
				if (stop != null) agent.revokeClaim(claim);

				// Engine shutdown is a process boundary, not a transition result.
				// JobManager may settle/cancel the internal transition while close()
				// is in progress; never merge that administrative interruption as an
				// agent error. Leave the durable intake and any live frame checkpoint
				// for startup reconciliation, exactly as if the process had stopped
				// before the transition returned.
				if (engine.isClosing()) break;

				IterResult merged = mergeAndPostProcess(
					agent, agentId, ownerDID, transitionOp, framesOwned, transitionResult, currentState, pickedTask,
					pickedTaskInput, formattedTasks, pickedSession, Session.wakeTime(pickedSessionRecord), filteredInbox, resolvedPending,
					startTs, allTaskResults, cannotContinue, claim, stop, cycle);
				// A stopped cycle merged nothing: the top of the loop exits, or
				// carries on with the work of an agent resumed since
				if (merged != null) {
					lastResult = merged.lastResult();
					allTaskResults = merged.allTaskResults();
				}
			}

			// Clean exit clears the persisted executor marker. The atomic sleep
			// preserves an administrative stop/terminal state set while running.
			Agent agent = engine.getAgent(ownerDID, agentId);
			AString finalStatus = Agent.SLEEPING;
			if (agent != null) {
				agent.sleep();
				AString observed = agent.getStatus();
				if (observed != null) finalStatus = observed;
			}
			// Announce the rest state before releasing waiters, so a consumer
			// that awaits the loop has already seen it (#394). A stop that
			// landed while running announced itself when it did.
			if (Agent.SLEEPING.equals(finalStatus)) {
				engine.agentEvents().status(ownerDID, agentId, Agent.SLEEPING, null);
			}
			run.end(finalStatus);
			completion.complete(Maps.of(
				Fields.AGENT_ID, agentId,
				Fields.ADDRESS, Strings.create(ownerDID + "/g/" + agentId),
				Fields.STATUS, finalStatus,
				Fields.RESULT, lastResult != null ? RT.getIn(lastResult, Fields.RESULT) : null,
				Fields.TASK_RESULTS, allTaskResults));
		} catch (Exception e) {
			if (engine.isClosing()) {
				// Shutdown, typically the store closing under this loop: as at the
				// isClosing breaks above, tasks and chats stay queued durably for the
				// next boot. Suspending the agent or failing its tasks here would be
				// wrong, and would write to a store that may already be closed.
				run.end(Agent.SLEEPING);
				completion.completeExceptionally(e);
				return;
			}
			String failure = describeFailure(e);
			suspendOnError(ownerDID, agentId, failure);
			holdForResume(ownerDID, agentId, failure, null, null);
			run.end(Agent.SUSPENDED);
			completion.completeExceptionally(e);
		} finally {
			// Only this loop's own: once its completion is published another loop may
			// be running the agent, whose cycle a stop must still find
			if (step != null) activeSteps.remove(key, step);
			// Release the launcher slot, then re-check for wakes that may
			// have arrived while this loop was exiting. remove(key, value)
			// only clears the slot if it still holds OUR completion — a
			// concurrent wakeAgent that already took over won't be disturbed.
			runningLoops.remove(key, completion);
			// No re-check during shutdown: wakeAgent refuses new loops, and the
			// store may already be closed.
			if (!engine.isClosing()) {
				// Giving up here would leave queued work waiting for another wake
				boolean wake = StoreAttempts.run(() -> {
					Agent agent = engine.getAgent(ownerDID, agentId);
					return agent != null && Agent.SLEEPING.equals(agent.getStatus()) && hasWork(agent);
				});
				if (wake) wakeAgent(ownerDID, agentId);
			}
		}
	}

	/**
	 * Merges a transition result into the agent record and handles all the
	 * post-transition bookkeeping: timeline entry, history turns, deferred
	 * task-completion envelopes, in-flight chat completion. The merge
	 * transaction first checks the cycle's {@code claim}: a cycle whose claim
	 * was revoked is stopped, and only its timeline entry and what had arrived
	 * of its reply are recorded
	 * (AGENT_LOOP.md §2.5.1).
	 *
	 * @return what the merge settled, or null for a stopped cycle
	 */
	@SuppressWarnings("unchecked")
	private IterResult mergeAndPostProcess(
			Agent agent, AString agentId, AString callerDID,
			AString transitionOp, boolean framesOwned,
			ACell transitionResult, ACell snapshotState, Map.Entry<Blob, ACell> pickedTask,
			ACell pickedTaskInput, AVector<ACell> formattedTasks,
			Blob pickedSession, long sessionWakeAtPick, AVector<ACell> filteredInbox, ACell pending,
			long startTs, Index<Blob, ACell> allTaskResults, boolean cannotContinue,
			ACell claim, CycleStop stop, AgentEvents.Cycle tap) {
		final AgentKey key = new AgentKey(callerDID, agentId);
		long endTs = engine.currentTimestamp().longValue();
		ACell newState = RT.getIn(transitionResult, Agent.KEY_STATE);
		ACell leanResponse = RT.getIn(transitionResult, Fields.RESPONSE);
		ACell leanError = RT.getIn(transitionResult, Fields.ERROR);
		// A null state result is "no change" (Agent.applyStateChange), so a
		// timed-out transition simply leaves the record's state alone. Frames a
		// transition returns serve its direct callers only: a session's
		// conversation is written by the cycle's start, by a runtime that keeps
		// its frames live, and by the turns this merge appends.

		// A failed cycle fails the task it was working on, and nothing else: a
		// failure lands on what failed (AGENT_LOOP.md §3.4). The task is resolved
		// as failed in the merge's transaction below, so it leaves the agent with
		// the timeline write and its caller is released only after that state is
		// visible. A task the agent already resolved (fail_task) keeps its own
		// outcome. An agent that cannot continue leaves the task queued for after
		// resume.
		boolean failsPickedTask = leanError != null && !cannotContinue && pickedTask != null;
		long requestedWake = RT.getIn(transitionResult, Fields.WAKE_TIME) instanceof CVMLong requested
			? Math.max(0, requested.longValue()) : 0;
		ACell result = (leanError != null) ? leanError : leanResponse;

		AMap<AString, ACell> timelineEntry = Maps.of(
			K_START, CVMLong.create(startTs),
			K_END, CVMLong.create(endTs),
			Fields.OP, transitionOp,
			Fields.RESULT, result);
		if (leanError != null) {
			timelineEntry = withFailureCode(timelineEntry.assoc(Fields.FAILED, CVMBool.TRUE), transitionResult);
		}
		// Only include non-empty collections to avoid bloat. The timeline is a
		// view outside the runtime, so routes stay out of it
		if (formattedTasks != null && formattedTasks.count() > 0) {
			timelineEntry = timelineEntry.assoc(Fields.TASKS, withoutRoutes(formattedTasks));
		}
		if (filteredInbox != null && filteredInbox.count() > 0) {
			timelineEntry = timelineEntry.assoc(Fields.MESSAGES, withoutRoutes(filteredInbox));
		}

		// The cycle's exchange with the model (#392): the root frame's standing
		// context and tools, then every inference — what it newly sent, the
		// reply verbatim, the tool batch it requested, a subgoal's child frame
		// under its call. The entry is the complete record of the cycle; the
		// session keeps the conversation the next cycle continues from.
		if (RT.getIn(transitionResult, Fields.CYCLE) instanceof AMap<?, ?> cm) {
			AMap<AString, ACell> cycle = (AMap<AString, ACell>) cm;
			for (AString k : new AString[] {Fields.CONTEXT, Fields.TOOLS, Fields.INFERENCES}) {
				ACell v = cycle.get(k);
				if (v != null) timelineEntry = timelineEntry.assoc(k, v);
			}
		}
		if (pickedSession != null) timelineEntry = timelineEntry.assoc(Fields.SESSION_ID, pickedSession);
		if (pending instanceof AVector<?> pv && pv.count() > 0) {
			timelineEntry = timelineEntry.assoc(Fields.PENDING, pending);
		}
		// Adapter-emitted non-terminal turns for ordinary transition adapters.
		// FramesOwning runtimes already persisted these live; the conventional
		// output remains useful to direct callers but is ignored by the merge.
		AVector<ACell> transitionTurns = RT.ensureVector(
			RT.getIn(transitionResult, Fields.TURNS));

		// Cycle token usage (#217): the sum over the cycle's inferences, as
		// the adapter reports it. Not stored on the entry — derivable from its
		// inferences — but added to the picked session's meta.tokens in the
		// merge CAS and attached to the caller's job. Measured only: absent
		// means the LLM op reported nothing, never zero.
		AMap<AString, ACell> cycleTokens =
			(RT.getIn(transitionResult, Fields.TOKENS) instanceof AMap<?, ?> tm)
				? (AMap<AString, ACell>) tm : null;

		// The turns a runtime that leaves the conversation to the run loop adds
		// to frames[0].conversation: its own turns, then its reply. The cycle's
		// input is already there, written when the cycle began; a runtime that
		// keeps its frames live has written its turns itself.
		AVector<ACell> turnsToAppend = Vectors.empty();
		if (pickedSession != null && leanError == null && !framesOwned) {
			if (transitionTurns != null) {
				for (long i = 0; i < transitionTurns.count(); i++) {
					AMap<AString, ACell> turn = normaliseTransitionTurn(
						transitionTurns.get(i), endTs);
					if (turn != null) turnsToAppend = turnsToAppend.conj(turn);
				}
			}
			if (leanResponse != null) {
				AMap<AString, ACell> assistantTurn = Maps.of(
					Agent.K_ROLE,    Agent.ROLE_ASSISTANT,
					Agent.K_CONTENT, leanResponse,
					Agent.K_TURN_TS, CVMLong.create(endTs),
					Agent.K_SOURCE,  Agent.SOURCE_TRANSITION);
				// Per-turn usage (#217): this turn is the last inference's
				// reply, so it carries that inference's usage — never the cycle
				// total, which would double-count the tool-call turns before it.
				ACell turnTokens = lastInferenceTokens(transitionResult);
				if (turnTokens != null) {
					assistantTurn = assistantTurn.assoc(Fields.TOKENS, turnTokens);
				}
				turnsToAppend = turnsToAppend.conj(assistantTurn);
			}
		}

		// Cost attribution (#217): stamp the cycle's token usage onto the picked
		// task's job before the merge can settle it, so the record it settles
		// with carries the tokens.
		if (cycleTokens != null && pickedTask != null) {
			attachTokens(engine.jobs().getJob(pickedTask.getKey()), cycleTokens);
		}

		// Merge results in one transaction: the timeline, state, the runtime's
		// turns and the end of the cycle's claim, so external readers never see
		// a cycle that wrote one but not the other; and the handback of every
		// task the cycle resolved, which leaves the agent with its request's
		// local outputPath written and its request job settled. A restart finds
		// the cycle wholly done or not done at all. All of it only while the
		// cycle's claim is current: a stopped cycle records its entry and what
		// had arrived of its reply, and changes nothing it took.
		record Merge(AMap<AString, ACell> record, Handback handback, boolean stopped, boolean parked) {}
		Map<Blob, WriteContext> writeContexts = new java.util.HashMap<>();
		AMap<AString, ACell> cycleEntry = timelineEntry;
		// A stopped cycle did not fail, whatever its transition returned as it ended
		AMap<AString, ACell> stoppedEntry = timelineEntry.dissoc(Fields.FAILED).dissoc(Fields.ERROR_CODE).dissoc(Fields.INFO);
		AVector<ACell> cycleTurns = turnsToAppend;
		// Where a task that parks goes in the queue: to the back, as it is now
		long parkedAt = (pickedTask != null && leanError == null) ? engine.jobs().nextSequence() : 0L;
		var notifications = engine.getAdapter(covia.adapter.notify.NotificationAdapter.ADAPTER)
			instanceof covia.adapter.notify.NotificationAdapter adapter ? adapter.finishCycle(tap) : null;
		// What the cycle did is lost if it cannot be merged, and must not be done again
		Merge merge = StoreAttempts.run(() -> engine.getVenueState().transact(draft -> {
			Handback run = new Handback(callerDID, agentId, writeContexts);
			Agent current = draft.users().at(callerDID).agents().at(agentId);
			if (!current.holdsClaim(claim)) {
				AMap<AString, ACell> record = (current.getRecord() == null) ? null : current.recordStoppedCycle(
					stoppedEntry.assoc(Fields.RESULT, stoppedDetail(stop)).assoc(Fields.CANCELLED, CVMBool.TRUE),
					pickedSession, tap.unfinishedReply());
				return new Merge(record, run, true, false);
			}
			boolean parked = false;
			if (failsPickedTask) {
				ACell removed = current.resolveTask(pickedTask.getKey(), -1, withFailureCode(completion(pickedTask.getKey(),
					pickedTask.getValue(), Status.FAILED, Fields.ERROR, leanError), transitionResult));
				if (reconcileTaskWake(draft, current, removed)) run.after.add(engine.gridScheduler()::scheduleChanged);
			} else if (pickedTask != null && leanError == null) {
				parked = settleOpenTask(draft, current, pickedTask, leanResponse, requestedWake, startTs, parkedAt, run.after);
			} else if (pickedTask == null && pickedSession != null && leanError == null
					&& (requestedWake > 0 || sessionWakeAtPick > 0)
					&& (current.session(pickedSession).wakeTime() == sessionWakeAtPick
						|| (current.session(pickedSession).wakeTime() == 0
							&& sessionWakeAtPick <= engine.currentTimestamp().longValue()))) {
				// A session cycle spends the wake it picked, unless that fired and was
				// spent while the transition ran. Leave a later edit alone.
				mergeWake(draft, current, Agent.ThreadKind.SESSION, pickedSession, requestedWake, run.after);
			}
			Index<Blob, ACell> results = run.taskResults(current);
			AMap<AString, ACell> record = current.mergeRunResult(snapshotState, newState, results,
				(results == null) ? cycleEntry : cycleEntry.assoc(Fields.TASK_RESULTS, results),
				pickedSession, cycleTurns, cycleTokens);
			run.settleAll(draft, current);
			if (leanError == null && notifications != null) notifications.accept(draft);
			return new Merge(record, run, false, parked);
		}));
		AMap<AString, ACell> merged = merge.record();
		if (merge.stopped()) {
			AString detail = Agent.suspensionDetail(merged);
			if (detail == null) detail = stoppedDetail(stop);
			settleStoppedCycle(key, pickedSession, merged, stop, detail.toString());
			tap.end(Maps.of(Fields.ERROR, detail, Fields.CANCELLED, CVMBool.TRUE));
			return null;
		}
		Handback handback = merge.handback();
		Index<Blob, ACell> taskResults = handback.results();
		// Accumulate task results across iterations
		if (taskResults != null) {
			for (var entry : taskResults.entrySet()) {
				allTaskResults = allTaskResults.assoc(entry.getKey(), entry.getValue());
			}
		}

		// The live tap's commit event (#394): the entry and turns are
		// persisted; callers are released below, so a consumer awaiting the
		// chat Job has already seen the cycle end.
		tap.end(cycleEndData(merged, leanResponse, leanError, cycleTokens,
			framesOwned ? null : turnsToAppend));

		// Release the callers of the requests the merge settled, and start the
		// writes that could not join it. After the merge, so an awaitResult
		// caller sees the completed cycle's writes.
		handback.afterCommit();

		// A task the cycle parked is still being worked on, and the cycle's
		// reply says where it stands: it becomes the task's progress, which
		// its requester sees as its working state (AGENT_TASKS.md §6).
		if (merge.parked() && leanResponse != null) {
			Job request = engine.jobs().getJob(pickedTask.getKey());
			if (request != null) {
				AString text = RT.ensureString(leanResponse);
				request.progress((text != null) ? text.toString() : JSON.print(leanResponse).toString(),
					(text != null) ? null : leanResponse);
			}
		}

		// Answer the chat this cycle took with its reply: a session's cycle
		// takes at most one, and a task's none (Session.taken), so a chat's
		// reply is its own. Same post-merge ordering as task completion. A
		// cycle that ends without a reply has said nothing, which answers the
		// chat with no response; a failed cycle fails it instead, below.
		if (leanError == null && pickedSession != null) {
			ConcurrentHashMap<Blob, Job> waiters = sessionChats(key, pickedSession);
			if (waiters != null) {
				for (Job chatJob : removeTakenChats(waiters).values()) {
					if (cycleTokens != null) attachTokens(chatJob, cycleTokens);
					AMap<AString, ACell> answer = Maps.of(Fields.AGENT_ID, agentId,
						Fields.SESSION_ID, pickedSession);
					chatJob.completeWith((leanResponse == null) ? answer : answer.assoc(Fields.RESPONSE, leanResponse));
				}
			}
		}

		// A failed cycle fails only the work it took (AGENT_LOOP.md §3.4): its
		// task above, and here the chats it was answering. Work it never took
		// stays queued, and the agent carries on with it.
		if (leanError != null && !cannotContinue) {
			failTakenChats(key, pickedSession, leanError.toString(), RT.ensureString(RT.getIn(transitionResult, Fields.ERROR_CODE)),
				RT.ensureMap(RT.getIn(transitionResult, Fields.INFO)), cycleTokens);
		}

		// An agent that cannot continue — its model setup is wrong, or the
		// venue failed unexpectedly — would fail every unit of work the same way, so it is suspended rather than left
		// to fail them one by one (#88). It keeps its queue: the lattice is
		// suspended first, so a caller released below sees it, and the work
		// waits for the cause to be fixed and the agent resumed. The run loop
		// exits at the top of the next iteration via the SUSPENDED check.
		if (cannotContinue) {
			AString errStr = Strings.create(leanError.toString());
			agent.suspend(errStr);
			engine.agentEvents().status(callerDID, agentId, Agent.SUSPENDED, errStr);
			holdForResume(callerDID, agentId, errStr.toString(), RT.ensureString(RT.getIn(transitionResult, Fields.ERROR_CODE)),
				RT.ensureMap(RT.getIn(transitionResult, Fields.INFO)));
		}

		ACell lastResult = Maps.of(
			Fields.AGENT_ID, agentId,
			Fields.ADDRESS, Strings.create(callerDID + "/g/" + agentId),
			Fields.STATUS, cannotContinue ? Agent.SUSPENDED : Agent.status(merged),
			Fields.RESULT, result,
			Fields.TASK_RESULTS, allTaskResults);

		return new IterResult(lastResult, allTaskResults);
	}

	/** What a stopped cycle's timeline entry says: the reason it was stopped for, when one was given. */
	private static AString stoppedDetail(CycleStop stop) {
		return Strings.create((stop == null || stop.reason() == null) ? TRANSITION_CANCELLED : stop.reason());
	}

	/**
	 * Settles what a stopped cycle took and cannot give back, once its entry is
	 * recorded: the one place a turn that was stopped ends for its session and
	 * its callers. A task it resolved is handed back. A chat it was answering is
	 * cancelled when the turn alone was stopped, and fails with {@code detail}
	 * when its agent was, whether or not that agent has been resumed since: its
	 * message is in the conversation and is never presented again. A deleted
	 * agent's work was given back by its deletion.
	 */
	private void settleStoppedCycle(AgentKey key, Blob sid, AMap<AString, ACell> record, CycleStop stop, String detail) {
		if (record == null || Agent.TERMINATED.equals(Agent.status(record))) return;
		if (stop != null && stop.turnOnly()) {
			ConcurrentHashMap<Blob, Job> waiters = (sid == null) ? null : sessionChats(key, sid);
			if (waiters != null) for (Job chat : removeTakenChats(waiters).values()) chat.cancel(stop.reason());
		}
		if (Agent.SUSPENDED.equals(Agent.status(record))) {
			holdForResume(key.owner(), key.id(), detail, null, null);
		} else {
			handBackResolved(key.owner(), key.id());
			failTakenChats(key, sid, detail, null, null, null);
		}
	}

	/**
	 * Whether a transition's failure means the agent cannot continue, rather
	 * than that the work it took failed: the transition said so
	 * ({@link CannotContinueException}), or the failure is the venue's own (a
	 * fault, or an integrity failure), logged where it happened, which would
	 * meet every unit of work the same way (AGENT_LOOP.md §3.4). A failure of
	 * the venue's store need not, so it fails only the work. A model that
	 * cannot be used ({@link ModelUnusableException}) in a session that sets up
	 * its own ({@code sessionSettings}) meets only that session's work, which
	 * fails as each unit is taken, so the agent carries on with its others.
	 */
	private static boolean agentCannotContinue(Throwable failure, AMap<AString, ACell> sessionSettings) {
		if (StoreAttempts.isStoreFailure(failure)) return false;
		if (!isExpectedFailure(failure)) return true;
		if (ModelUnusableException.find(failure) != null && Models.setsModel(sessionSettings)) return false;
		return CannotContinueException.find(failure) != null;
	}

	/**
	 * A failed transition as the merge records it: why it failed, and, from a
	 * failure that carries its cycle record (#392), the inferences that ran
	 * before it. A failure whose type defines a code or info carries them to
	 * the work the cycle took. A fault's report says itself that
	 * the transition failed and where.
	 */
	private AMap<AString, ACell> failedTransition(Throwable reason, CycleRecord.Failure carried) {
		String said = covia.exception.CoviaException.reasonOf(reason);
		String failure = covia.exception.FaultException.isFault(reason) ? reason.getMessage()
			: TRANSITION_FAILED + ((said != null) ? said : describeFailure(reason));
		AMap<AString, ACell> failed = Maps.of(Fields.ERROR, Strings.create(failure));
		if (reason instanceof covia.exception.CoviaException typed) {
			if (typed.failureCode() != null) failed = failed.assoc(Fields.ERROR_CODE, Strings.create(typed.failureCode()));
			if (typed.failureInfo() != null) failed = failed.assoc(Fields.INFO, typed.failureInfo());
		}
		if (carried == null) return failed;
		failed = failed.assoc(Fields.CYCLE, carried.result().cycle());
		return (carried.result().tokens() == null) ? failed : failed.assoc(Fields.TOKENS, carried.result().tokens());
	}

	/**
	 * Holds a suspended agent's work for its resume: queued tasks and chats
	 * stay, and each waiting Job says the agent is suspended. Only what the
	 * stopped cycle took and cannot give back is settled: a chat whose message
	 * is already in its conversation fails with {@code error} (and its
	 * {@code code} and {@code info}, when it has them), and a task the
	 * stopped cycle resolved is handed back, as its merge would have done.
	 */
	private void holdForResume(AString ownerDID, AString agentId, String error, AString code, AMap<AString, ACell> info) {
		AgentKey key = new AgentKey(ownerDID, agentId);
		Agent agent = engine.getAgent(ownerDID, agentId);
		if (agent == null) return;
		handBackResolved(ownerDID, agentId);
		ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>> agentChats = activeChats.get(key);
		if (agentChats != null) {
			for (Blob sid : agentChats.keySet()) failTakenChats(key, sid, error, code, info, null);
		}
		noteSuspended(key, agent);
	}

	/** Tells every Job waiting on a suspended agent that it is suspended, and why. */
	private void noteSuspended(AgentKey key, Agent agent) {
		String note = SUSPENDED_WAITING.formatted(key.id(), suspendedDetail(agent.getRecord()));
		for (Job waiting : waitingJobs(key, agent)) waiting.progress(note, null);
	}

	/** Every Job waiting on the agent: its queued tasks' and its chat callers'. */
	private java.util.List<Job> waitingJobs(AgentKey key, Agent agent) {
		java.util.List<Job> jobs = new java.util.ArrayList<>();
		for (Blob taskId : agent.getTasks().keySet()) {
			Job task = engine.jobs().getJob(taskId);
			if (task != null && !task.isFinished()) jobs.add(task);
		}
		ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>> agentChats = activeChats.get(key);
		if (agentChats != null) {
			for (ConcurrentHashMap<Blob, Job> chats : agentChats.values()) {
				for (Job chat : chats.values()) {
					if (chat != null && !chat.isFinished()) jobs.add(chat);
				}
			}
		}
		return jobs;
	}

	/**
	 * Stamps a user turn with the provenance its envelope or task record carries
	 * (COG-20 §4): the caller and the route when there are any, and the venue's
	 * mark on a tracked call's outcome ({@link Agent#SOURCE_TOOL_OUTCOME}). A
	 * record stored before routes carries its channel's authentication record
	 * instead, which is copied as it is, so its turn renders as it always has.
	 */
	public static AMap<AString, ACell> withRecordedProvenance(AMap<AString, ACell> turn, ACell source) {
		for (AString key : RECORDED_PROVENANCE) {
			ACell value = RT.getIn(source, key);
			if (value != null) turn = turn.assoc(key, value);
		}
		if (Agent.SOURCE_TOOL_OUTCOME.equals(RT.getIn(source, Agent.K_SOURCE))) {
			turn = turn.assoc(Agent.K_SOURCE, Agent.SOURCE_TOOL_OUTCOME);
		}
		return turn;
	}

	/** What a turn copies from its envelope or task record: who sent it and how it came. */
	private static final AString[] RECORDED_PROVENANCE = {Fields.CALLER, Fields.ROUTE, Fields.AUTHENTICATION};

	/**
	 * The user turns for a cycle's input, in order: one per presented message,
	 * then the task's input. Each records the job it came from ({@code jobId}:
	 * a chat's, or the task's request, #378) and keeps the provenance its
	 * envelope or task recorded: who asked, as the venue authenticated them
	 * (COG-20 §4), and whether it is a tracked call's outcome.
	 *
	 * @param messages the presented message envelopes
	 * @param taskInput the task's input shown this cycle, or null
	 * @param taskJobId the task's request Job id, or null
	 * @param task the record carrying the task input's provenance: the task's
	 *        row or the continuation shown ({@link Agent#nextTaskInputSource})
	 */
	public static AVector<ACell> cycleInputTurns(AVector<ACell> messages, ACell taskInput,
			ACell taskJobId, ACell task, long ts) {
		AVector<ACell> turns = Vectors.empty();
		CVMLong tsCell = CVMLong.create(ts);
		for (long i = 0; messages != null && i < messages.count(); i++) {
			ACell envelope = messages.get(i);
			ACell content = RT.getIn(envelope, Fields.MESSAGE);
			if (content == null) content = RT.getIn(envelope, Agent.K_CONTENT);
			if (content == null && envelope instanceof AString) content = envelope;
			if (content == null) continue;
			AMap<AString, ACell> turn = Maps.of(
				Agent.K_ROLE, Agent.ROLE_USER,
				Agent.K_CONTENT, content,
				Agent.K_TURN_TS, tsCell,
				Agent.K_SOURCE, Agent.SOURCE_CHAT);
			ACell jobId = RT.getIn(envelope, Fields.JOB_ID);
			if (jobId != null) turn = turn.assoc(Fields.JOB_ID, jobId);
			turns = turns.conj(withRecordedProvenance(turn, envelope));
		}
		if (taskInput != null) {
			AMap<AString, ACell> turn = Maps.of(
				Agent.K_ROLE, Agent.ROLE_USER,
				Agent.K_CONTENT, taskInput,
				Agent.K_TURN_TS, tsCell,
				Agent.K_SOURCE, Agent.SOURCE_REQUEST);
			if (taskJobId != null) turn = turn.assoc(Fields.JOB_ID, taskJobId);
			turns = turns.conj(withRecordedProvenance(turn, task));
		}
		return turns;
	}

	/** Adds framework audit metadata to an adapter-emitted LLM/tool message
	 * while preserving provider-significant fields such as toolCalls, id, name,
	 * and structuredContent. Invalid/non-message entries are ignored. */
	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> normaliseTransitionTurn(ACell value, long ts) {
		if (!(value instanceof AMap<?, ?> raw)) return null;
		AMap<AString, ACell> turn = (AMap<AString, ACell>) raw;
		AString role = RT.ensureString(turn.get(Agent.K_ROLE));
		if (role == null) return null;
		if (turn.get(Agent.K_TURN_TS) == null) {
			turn = turn.assoc(Agent.K_TURN_TS, CVMLong.create(ts));
		}
		if (turn.get(Agent.K_SOURCE) == null) {
			turn = turn.assoc(Agent.K_SOURCE,
				AbstractLLMAdapter.ROLE_TOOL.equals(role)
					? Agent.SOURCE_TOOL : Agent.SOURCE_TRANSITION);
		}
		return turn;
	}

	// ========== Live tap payloads (#394) ==========

	/** The {@code cycle:start} payload: the transition op, the job ids of the
	 *  chat envelopes presented, and how much the cycle was given. */
	private static AMap<AString, ACell> cycleStartData(AString op, AVector<ACell> inbox,
			AVector<ACell> tasks, AVector<ACell> pending) {
		AVector<ACell> jobs = Vectors.empty();
		for (long i = 0; inbox != null && i < inbox.count(); i++) {
			Blob jobId = Session.chatJob(inbox.get(i));
			if (jobId != null) jobs = jobs.conj(jobId);
		}
		AMap<AString, ACell> data = Maps.of(
			Fields.OP, op,
			Fields.TASKS, CVMLong.create((tasks != null) ? tasks.count() : 0),
			Fields.MESSAGES, CVMLong.create((inbox != null) ? inbox.count() : 0),
			Fields.PENDING, CVMLong.create((pending != null) ? pending.count() : 0));
		if (!jobs.isEmpty()) data = data.assoc(Fields.JOBS, jobs);
		return data;
	}

	/** The {@code cycle:end} payload: the outcome, the cycle's usage, the index
	 *  of the timeline entry just written and — under {@code detail} — the
	 *  turns the merge appended to the session. */
	private static AMap<AString, ACell> cycleEndData(AMap<AString, ACell> merged,
			ACell response, ACell error, AMap<AString, ACell> tokens, AVector<ACell> turns) {
		AMap<AString, ACell> data = Maps.empty();
		if (error != null) data = data.assoc(Fields.ERROR, error);
		else if (response != null) data = data.assoc(Fields.RESPONSE, response);
		if (tokens != null) data = data.assoc(Fields.TOKENS, tokens);
		AVector<ACell> timeline = (merged != null)
			? RT.ensureVector(merged.get(Agent.KEY_TIMELINE)) : null;
		if (timeline != null && !timeline.isEmpty()) {
			data = data.assoc(Agent.KEY_TIMELINE, CVMLong.create(timeline.count() - 1));
		}
		if (turns != null && !turns.isEmpty()) {
			data = data.assoc(Fields.DETAIL, Maps.of(Fields.TURNS, turns));
		}
		return data;
	}

	// ========== Helpers ==========

	/**
	 * Returns the effective inbox for a transition input.
	 *
	 * <p>Reads {@code input.session.pending} — the session-scoped envelope
	 * vector populated by the framework before each transition. This is the
	 * sole production path; the framework no longer puts messages under
	 * {@code Fields.MESSAGES}.</p>
	 *
	 * <p>A {@code Fields.MESSAGES} fallback is retained for unit tests that
	 * build transition inputs directly without a session map.</p>
	 *
	 * <p>Returns an empty vector (never null) for ergonomic iteration.</p>
	 *
	 * @param input the transition input map
	 * @return effective inbox vector — never null
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> effectiveMessages(ACell input) {
		ACell session = RT.getIn(input, Fields.SESSION);
		if (session != null) {
			ACell pending = RT.getIn(session, Agent.KEY_PENDING);
			if (pending instanceof AVector) {
				return (AVector<ACell>) pending;
			}
		}
		// Fallback for unit tests that construct transition inputs directly.
		ACell messages = RT.getIn(input, Fields.MESSAGES);
		return (messages instanceof AVector) ? (AVector<ACell>) messages : Vectors.empty();
	}

	/**
	 * Returns the full frame stack from the session map.
	 *
	 * <p>Reads {@code input.session.frames} — a vector of frame records. The
	 * first entry is the root frame; subsequent entries are pushed by
	 * {@code subgoal}. Each frame is {@code {description, conversation, …}}.
	 * See {@code venue/docs/GOAL_TREE.md}.</p>
	 *
	 * <p>Returns {@code null} if no session is in scope, or if the session
	 * has no frames. Adapters use the null sentinel to fall back to their
	 * own state-held transcript for unsessioned callers.</p>
	 *
	 * @param input the transition input map
	 * @return frame-stack vector, or null if no session/frames present
	 */
	@SuppressWarnings("unchecked")
	public static AVector<ACell> sessionFrames(ACell input) {
		ACell session = RT.getIn(input, Fields.SESSION);
		if (session == null) return null;
		ACell frames = RT.getIn(session, Agent.KEY_FRAMES);
		if (!(frames instanceof AVector)) return null;
		AVector<ACell> fv = (AVector<ACell>) frames;
		return (fv.count() > 0) ? fv : null;
	}

	/**
	 * Reads the sessionId recorded on a claimed task row, or returns null if
	 * absent or malformed.
	 */
	@SuppressWarnings("unchecked")
	private static ACell extractTaskSessionId(ACell task) {
		if (!(task instanceof AMap)) return null;
		return ((AMap<AString, ACell>) task).get(Fields.SESSION_ID);
	}

	/** What a cycle works on: a task, in its session if it has one, or else a session's queued messages. */
	private record Pick(Map.Entry<Blob, ACell> task, Blob session) {}

	/**
	 * Picks the oldest work in the agent's queue (AGENT_SESSIONS.md §5.5.2):
	 * the oldest ready task ({@link Agent#isTaskReady}) or the session whose
	 * oldest queued envelope is older, a task winning a tie. A task stands in
	 * the queue by its request Job id, or where it went when it last parked
	 * ({@link Task#queueKey}), and an envelope by its stamp
	 * ({@link Session#queueKey}), all from the venue's one sequence, so the
	 * queue is in order of arrival.
	 */
	private static Pick pickNext(Agent agent, Index<Blob, ACell> tasks, long now) {
		Map.Entry<Blob, ACell> task = null;
		long taskKey = Long.MAX_VALUE;
		for (var entry : (tasks == null) ? Index.<Blob, ACell>none().entrySet() : tasks.entrySet()) {
			if (!agent.isTaskReady(entry.getValue(), now)) continue;
			long key = Task.queueKey(entry.getKey(), entry.getValue());
			if (task == null || key < taskKey) {
				task = entry;
				taskKey = key;
			}
		}
		Blob sid = agent.sessions().oldestWithPending();
		if (sid != null && task != null) {
			AVector<ACell> pending = Session.taken(agent.session(sid).getRecord(), true);
			if (pending.count() == 0 || Session.queueKey(pending.get(0)) >= taskKey) sid = null;
		}
		if (task == null || sid != null) {
			return new Pick(null, sid);
		}
		return new Pick(task, Task.sessionId(task.getValue()));
	}

	/**
	 * Formats a single picked task entry as a single-element vector. Empty
	 * vector if no task was picked. Wire shape matches {@link #formatTask}.
	 */
	private static AVector<ACell> formatPickedTask(Map.Entry<Blob, ACell> picked) {
		if (picked == null) return Vectors.empty();
		return Vectors.of(formatTask(picked.getKey(), picked.getValue()));
	}

	/**
	 * Formats one canonical taskdata entry — {input, caller, route?,
	 * created, responseSchema?, strict?, t, sessionId?, goals?} — into the
	 * transition wire shape {jobId, input, caller?, route?,
	 * responseSchema?, strict?}, which the agent's own runtime reads. A task
	 * stored before routes carries {@code authentication} in their place.
	 */
	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> formatTask(Blob jobId, ACell raw) {
		AMap<AString, ACell> taskMap = (raw instanceof AMap) ? (AMap<AString, ACell>) raw : null;
		ACell taskInput = (taskMap != null) ? taskMap.get(Fields.INPUT) : raw;
		ACell responseSchema = (taskMap != null) ? taskMap.get(Fields.RESPONSE_SCHEMA) : null;
		ACell strict = (taskMap != null) ? taskMap.get(Fields.STRICT) : null;
		AMap<AString, ACell> task = withRecordedProvenance(Maps.of(
			Fields.JOB_ID, jobId,
			Fields.INPUT, taskInput), taskMap);
		if (responseSchema != null) task = task.assoc(Fields.RESPONSE_SCHEMA, responseSchema);
		if (strict != null) task = task.assoc(Fields.STRICT, strict);
		return task;
	}

	/**
	 * Resolves pending Job IDs to a vector of maps with status and output.
	 * A tracked call is left out: its outcome is delivered as a new input
	 * ({@link #trackCall}).
	 */
	private AVector<ACell> resolveJobIds(Index<Blob, ACell> ids, AString payloadField) {
		if (ids == null || ids.count() == 0) return Vectors.empty();
		AVector<ACell> resolved = Vectors.empty();
		for (var entry : ids.entrySet()) {
			Blob jobId = entry.getKey();
			ACell snapshot = entry.getValue();
			if (isTrackedCall(snapshot)) continue;
			AMap<AString, ACell> jobData = engine.jobs().getJobData(jobId);
			ACell payload = (jobData != null) ? jobData.get(payloadField) : snapshot;
			AMap<AString, ACell> info = Maps.of(
				Fields.JOB_ID, jobId,
				Fields.STATUS, (jobData != null) ? jobData.get(Fields.STATUS) : null,
				payloadField, payload);
			// A job that did not complete says why: the reason is what the
			// agent needs to react to, not the status alone.
			ACell error = (jobData != null) ? jobData.get(Fields.ERROR) : null;
			if (error != null) info = info.assoc(Fields.ERROR, error);
			if (snapshot != null) info = info.assoc(Fields.SNAPSHOT, snapshot);
			resolved = resolved.conj(info);
		}
		return resolved;
	}

	/**
	 * Terminal settlement for a task that consumed an entire loop's iteration
	 * budget without resolving (#215): fail the caller's job with a structured
	 * error and remove the task, so the loop-cap sleep is an ending rather
	 * than a pause before the next full-budget burn. Younger queued tasks are
	 * untouched — the post-exit re-check gives them their own loop.
	 */
	private void failStuckTask(AString ownerDID, AString agentId, Blob taskId) {
		String err = "Agent exceeded " + MAX_LOOP_ITERATIONS
			+ " loop iterations without resolving the task"
			+ " — inspect the agent timeline/session for what the model did;"
			+ " re-submit if appropriate";
		log.warn("Agent {} stuck on task {} for the whole iteration budget — failing the task job",
			agentId, taskId);
		failTask(ownerDID, agentId, taskId, err);
	}

	/**
	 * Whether a parked task has something that will bring it back: a wake
	 * time, an open HITL ask or a call still running past its time limit from
	 * its cycle, or input or messages waiting for it.
	 */
	private boolean yieldIsBacked(Agent agent, AString ownerDID, AString agentId,
			Blob taskId, ACell row) {
		if (Task.wakeTime(row) > 0) return true;
		if (agent.hasPendingFor(taskId)) return true;
		return agent.hasNewWorkFor(row, engine.currentTimestamp().longValue());
	}

	/**
	 * Settles or parks the task a cycle took and left open, in the merge's
	 * draft (AGENT_TASKS.md §5.2, §6). It parks when something will bring it
	 * back: a wake time the transition asks for or the cycle set, or one from
	 * before the cycle still to come; an open ask or running call from its
	 * cycle; input it has not been shown; or messages waiting in its session.
	 * Otherwise the cycle's reply settles it. A wake already due when the
	 * cycle took the task is what brought it here, so it brings nothing back.
	 * A task that parks goes to the back of the queue, at {@code parkedAt}.
	 * Nothing happens to a task that is gone or resolved already.
	 *
	 * @return whether the task parked
	 */
	private boolean settleOpenTask(VenueState draft, Agent agent, Map.Entry<Blob, ACell> picked, ACell reply,
			long requestedWake, long startTs, long parkedAt, List<Runnable> after) {
		Blob taskId = picked.getKey();
		ACell row = agent.getTasks().get(taskId);
		if (row == null || agent.getResolved().get(taskId) != null) return false;
		long wake = Task.wakeTime(row);
		// A wake installed while the transition ran (for example by park-task)
		// supersedes the one picked. Only a wake already due at pick was spent.
		boolean updateWake = wake == Task.wakeTime(picked.getValue())
			&& (requestedWake > 0 || (wake > 0 && wake <= startTs));
		boolean comesBack = (updateWake ? requestedWake : wake) > 0
			|| agent.hasPendingFor(taskId)
			|| Task.hasUnshownInput(row)
			|| agent.hasSessionWorkFor(row);
		if (comesBack) {
			boolean parked = agent.tasks().task(taskId).park(Task.revision(picked.getValue()), parkedAt);
			if (updateWake) mergeWake(draft, agent, Agent.ThreadKind.TASK, taskId, requestedWake, after);
			return parked;
		}
		ACell removed = agent.resolveTask(taskId, -1, replyCompletion(taskId, row, reply));
		if (reconcileTaskWake(draft, agent, removed)) after.add(engine.gridScheduler()::scheduleChanged);
		return false;
	}

	/** Commit the thread, event and handle with the cycle. Only the committed run reports the due time. */
	private void mergeWake(VenueState draft, Agent agent, Agent.ThreadKind kind, Blob id,
			long wake, List<Runnable> after) {
		draft.setAgentThreadWakeTime(agent.getOwner(), agent.getAgentId(), kind, id, wake);
		after.add(engine.gridScheduler()::scheduleChanged);
	}

	/**
	 * What a task settles with when its cycle ends with it neither resolved
	 * nor parked and nothing to bring it back (AGENT_TASKS.md §5.2): the
	 * cycle's reply is its result, judged as {@code complete_task} judges one,
	 * and it fails when there is no reply or a strict schema rejects it.
	 */
	private static AMap<AString, ACell> replyCompletion(Blob taskId, ACell row, ACell reply) {
		if (reply == null || (reply instanceof AString text && text.toString().isBlank())) {
			return completion(taskId, row, Status.FAILED, Fields.ERROR, Strings.create(TASK_YIELDED_IDLE));
		}
		try {
			return completion(taskId, row, Status.COMPLETE, Fields.OUTPUT, conformingResult(taskId, row, reply));
		} catch (InvalidInputException rejected) {
			return completion(taskId, row, Status.FAILED, Fields.ERROR, Strings.create(rejected.getMessage()));
		}
	}

	/**
	 * Removes a queued task and fails its caller's Job with {@code reason}, in
	 * one transaction, so a restart finds both or neither. The caller is
	 * released after the commit, so it never observes the task still queued.
	 */
	private void failTask(AString ownerDID, AString agentId, Blob taskId, String reason) {
		failTask(ownerDID, agentId, taskId, reason, agent -> true);
	}

	/** As {@link #failTask(AString, AString, Blob, String)}, only if {@code condition} holds of the draft's agent, null when it is gone. */
	private void failTask(AString ownerDID, AString agentId, Blob taskId, String reason,
			java.util.function.Predicate<Agent> condition) {
		Job pending = engine.jobs().getJob(taskId);
		List<Runnable> after = engine.getVenueState().transact(draft -> {
			List<Runnable> work = new ArrayList<>();
			Agent agent = agentIn(draft, ownerDID, agentId);
			if (!condition.test(agent)) return null;
			if (agent != null && draft.discardFinishedTask(agent, taskId)) work.add(engine.gridScheduler()::scheduleChanged);
			settle(draft, pending, work, recorded -> recorded.failIn(draft, reason), live -> live.fail(reason));
			return work;
		});
		if (after == null) return;
		outputContexts.remove(taskId);
		after.forEach(Runnable::run);
	}

	/** Stamps token usage onto a job's record (#217) — best-effort: an
	 *  already-finished or racing job just keeps its record as-is. */
	/** The usage reported on the cycle's last root-frame inference, or null. */
	private static ACell lastInferenceTokens(ACell transitionResult) {
		AVector<ACell> inferences = RT.ensureVector(
			RT.getIn(transitionResult, Fields.CYCLE, Fields.INFERENCES));
		if (inferences == null || inferences.isEmpty()) return null;
		return RT.getIn(inferences.get(inferences.count() - 1), Fields.REPLY, Fields.TOKENS);
	}

	private static void attachTokens(Job job, AMap<AString, ACell> tokens) {
		if (job == null || job.isFinished()) return;
		try {
			job.update(data -> data.assoc(Fields.TOKENS, tokens));
		} catch (Exception e) {
			log.debug("Could not attach token usage to job {}: {}", job.getID(), e.toString());
		}
	}

	/** Fails the caller Jobs for a set of queued tasks. */
	private void failQueuedTasks(Index<Blob, ACell> tasks, String error) {
		if (tasks == null) return;
		for (var entry : tasks.entrySet()) {
			outputContexts.remove(entry.getKey());
			Job pending = engine.jobs().getJob(entry.getKey());
			if (pending != null && !pending.isFinished()) {
				pending.fail(error);
			}
		}
	}

	/**
	 * Fails all pending work for an agent that is being abandoned (deleted,
	 * or its account removed); a suspended agent keeps its work instead
	 * ({@link #holdForResume}). Sweeps three sources:
	 * <ul>
	 *   <li>Tasks still listed in {@code agent.getTasks()} — venue op was
	 *       never called; the caller's Job is still waiting in PENDING/STARTED.</li>
	 *   <li>Tasks the agent resolved whose requests were not settled yet
	 *       ({@code agent.getResolved()}).</li>
	 *   <li>Per-session chat slots — {@code agent:chat} reserved a slot
	 *       awaiting the next response. Any agent error must surface as a
	 *       chat Job failure rather than leaving the caller blocked forever.</li>
	 * </ul>
	 * Each surviving Job is failed with {@code error}.
	 */
	private void failAllPendingForAgent(AString callerDID, AString agentId, String error) {
		Agent agent = engine.getAgent(callerDID, agentId);
		failHeldWork(new AgentKey(callerDID, agentId), (agent == null) ? null : agent.getRecord(), error);
	}

	/**
	 * Fails the tasks an agent's record holds, queued or resolved, and every
	 * chat awaiting the agent, as {@link #failAllPendingForAgent} does.
	 *
	 * @param record The agent's record, or null when there is none
	 */
	@SuppressWarnings("unchecked")
	private void failHeldWork(AgentKey key, AMap<AString, ACell> record, String error) {
		for (AString held : new AString[] {Agent.KEY_TASKS, Agent.KEY_RESOLVED}) {
			if (RT.getIn(record, held) instanceof Index<?, ?> tasks) failQueuedTasks((Index<Blob, ACell>) tasks, error);
		}
		ConcurrentHashMap<Blob, ConcurrentHashMap<Blob, Job>> agentChats = activeChats.remove(key);
		if (agentChats != null) {
			for (ConcurrentHashMap<Blob, Job> sessionChats : agentChats.values()) {
				for (Job chatJob : sessionChats.values()) {
					if (chatJob != null && !chatJob.isFinished()) chatJob.fail(error);
				}
			}
		}
	}

	/** Stop loops after the account tombstone has atomically removed their state. */
	@Override
	@SuppressWarnings("unchecked")
	public void onUserDeleted(AString did, AMap<AString, ACell> previousUser) {
		if (engine == null) return;
		AMap<AString, ACell> removedAgents = RT.ensureMap(RT.getIn(previousUser, covia.lattice.Namespace.G));
		HashSet<AgentKey> keys = new HashSet<>(runningLoops.keySet());
		keys.addAll(activeChats.keySet());
		if (removedAgents != null) for (var entry : removedAgents.entrySet()) {
			keys.add(new AgentKey(did, entry.getKey()));
			for (AString held : new AString[] {Agent.KEY_TASKS, Agent.KEY_RESOLVED}) {
				ACell tasks = RT.getIn(entry.getValue(), held);
				if (tasks instanceof Index<?, ?> index) failQueuedTasks((Index<Blob, ACell>) index, Users.ACCOUNT_DELETED);
			}
		}
		for (AgentKey key : keys) {
			if (!did.equals(key.owner())) continue;
			stopActiveStep(key, Users.ACCOUNT_DELETED);
			failAllPendingForAgent(did, key.id(), Users.ACCOUNT_DELETED);
			engine.agentEvents().status(did, key.id(), Agent.TERMINATED, null);
		}
	}

	private void suspendOnError(AString callerDID, AString agentId, String failure) {
		try {
			Agent agent = engine.getAgent(callerDID, agentId);
			if (agent != null) {
				AString error = Strings.create(failure);
				agent.suspend(error);
				engine.agentEvents().status(callerDID, agentId, Agent.SUSPENDED, error);
			}
		} catch (Exception inner) {
			log.warn("Failed to set agent error state", inner);
		}
	}

	// ========== Agent lookup ==========

	/** Why an operation on an agent fails when it is absent or deleted; the agent's address fills it. */
	public static final String AGENT_NOT_FOUND = "Agent '%s' was not found or is terminated; use agent:list or agent:create";

	private Agent lookupAgent(Job job, AgentTarget target) {
		Agent agent = engine.getAgent(target.ownerDID(), target.agentId());
		if (agent == null) job.fail(AGENT_NOT_FOUND.formatted(target.address()));
		return agent;
	}

	/**
	 * Whether the transition op's adapter writes its turns into the session's
	 * frames itself ({@link covia.adapter.agent.FramesOwning} —
	 * lattice-resident frames). Resolved from the adapter, per cycle, so the
	 * answer survives error/cancel paths where the transition emits no output.
	 */
	private boolean isFramesOwningOp(AString opRef, RequestContext ctx) {
		try {
			covia.grid.Asset asset = engine.resolveAsset(opRef, ctx);
			if (asset == null) return false;
			AString adapterRef = RT.ensureString(RT.getIn(asset.meta(), Fields.OPERATION, Fields.ADAPTER));
			if (adapterRef == null) return false;
			String name = adapterRef.toString();
			int colon = name.indexOf(':');
			if (colon >= 0) name = name.substring(0, colon);
			return engine.getAdapter(name) instanceof covia.adapter.agent.FramesOwning;
		} catch (Exception e) {
			return false;
		}
	}

	/** Whether this instance has recovered its agents ({@link #recoverAgents}) in this process. */
	private volatile boolean agentsRecovered;

	/**
	 * Takes up, when this adapter starts on a running venue (enable or
	 * restart), the agents it left while stopped: each with work that is not
	 * running is woken. Only once its agents are recovered: at launch the venue
	 * recovers them, and wakes a started adapter's, after recovering jobs.
	 */
	@Override
	public void start() {
		if (engine.isStarted() && agentsRecovered) wakeIdleAgentsWithWork();
	}

	/**
	 * Wakes each agent with work ({@link #hasWork}) that is not running, as
	 * {@link #wakeAgent} does for one. Unlike {@link #recoverAgents} it
	 * reconciles nothing: no executor has been lost since that ran.
	 *
	 * @return the number of agents woken
	 */
	private int wakeIdleAgentsWithWork() {
		int woken = 0;
		AMap<AString, ACell> all = engine.getVenueState().users().getAll();
		if (all == null) return 0;
		for (var userEntry : all.entrySet()) {
			AString did = RT.ensureString(userEntry.getKey());
			if (did == null) continue;
			covia.venue.User user = engine.getVenueState().users().user(did);
			if (user == null) continue;
			AMap<AString, ACell> agents = user.agents().all();
			for (AString agentId : agents.keySet()) {
				try {
					Agent agent = engine.getAgent(did, agentId);
					if (agent == null || externalAgents().isExternal(agent)) continue;
					if (isRunning(new AgentKey(did, agentId)) || !hasWork(agent)) continue;
					wakeAgent(did, agentId);
					woken++;
				} catch (RuntimeException failure) {
					reportAgentFailure(WAKING_AGENT, did, agentId, failure);
				}
			}
		}
		return woken;
	}

	/**
	 * Boot scan: recovers every agent, then wakes each with durable queued
	 * work — pending session envelopes or queued tasks. The venue runs it at
	 * launch for a started adapter, once {@code recoverJobs()} has stabilised
	 * job records; {@link #recoverAgents} is the same scan for one that is not
	 * started.
	 *
	 * @return the number of agents woken
	 */
	public int wakeAgentsWithWork() {
		return scanAgents(true);
	}

	/**
	 * Boot scan without the wake, for an adapter that is installed but not
	 * started: agents are recovered as {@link #wakeAgentsWithWork} recovers
	 * them, and their queued work waits until this adapter {@linkplain #start
	 * starts}.
	 */
	public void recoverAgents() {
		scanAgents(false);
	}

	/**
	 * Recovers every agent after a restart and, with {@code wake}, wakes each
	 * with work. A stale {@code inCycle} claim is abandoned executor state,
	 * not work and not a resume checkpoint.
	 *
	 * <p>Every agent's tracked calls are recovered before any agent is woken
	 * ({@link #recoverTrackedCalls}), so a delivered outcome is work this scan
	 * sees, and no agent woken early in the scan can run beneath another's
	 * recovery. Calls still running are watched only once the scan is over.</p>
	 *
	 * <p>Each agent is recovered on its own: one that cannot be is reported and
	 * left as it is ({@link #notRecovered}), and the scan goes on with the
	 * rest, so no agent stops the venue starting.</p>
	 *
	 * @return the number of agents woken
	 */
	private int scanAgents(boolean wake) {
		agentsRecovered = true;
		int woken = 0;
		int staleRuns = 0;
		AMap<AString, ACell> all = engine.getVenueState().users().getAll();
		if (all == null) return 0;
		record BootAgent(AString did, User user, Agent agent) {}
		List<BootAgent> idle = new ArrayList<>();
		for (var userEntry : all.entrySet()) {
			AString did = RT.ensureString(userEntry.getKey());
			if (did == null) continue;
			covia.venue.User user = engine.getVenueState().users().user(did);
			if (user == null) continue;
			AMap<AString, ACell> agents = user.agents().all();
			for (var agentEntry : agents.entrySet()) {
				AString agentId = agentEntry.getKey();
				try {
					Agent agent = engine.getAgent(did, agentId);
					if (agent == null) continue;   // terminated / missing
					if (externalAgents().isExternal(agent)) { externalAgents().reconcile(agent); continue; }
					// This method is a startup hook, but keep it safe if an embedding
					// invokes it after launch: never reconcile beneath a live executor.
					if (isRunning(new AgentKey(did, agentId))) continue;
					idle.add(new BootAgent(did, user, agent));
				} catch (RuntimeException failure) {
					notRecovered(did, agentId, failure);
				}
			}
		}
		List<Runnable> afterScan = new ArrayList<>();
		List<BootAgent> recovered = new ArrayList<>();
		for (BootAgent b : idle) {
			try {
				recoverTrackedCalls(b.did(), b.user(), b.agent(), afterScan);
				recovered.add(b);
			} catch (RuntimeException failure) {
				notRecovered(b.did(), b.agent().getAgentId(), failure);
			}
		}
		for (BootAgent b : recovered) {
			AString did = b.did();
			Agent agent = b.agent();
			AString agentId = agent.getAgentId();
			try {
				// An agent woken earlier in this scan may have started this one.
				if (isRunning(new AgentKey(did, agentId))) continue;
				// No executor survives venue startup. Clear the durable dirty
				// marker before deciding whether remaining queued work merits a
				// fresh attempt; recoverJobs has settled interrupted Jobs and kept
				// queued request/chat Jobs for this wake to complete.
				if (Agent.RUNNING.equals(agent.getStatus())) {
					agent.sleep();
					staleRuns++;
				}
				reconcileAgentAfterRestart(did, b.user(), agent);
				if (wake && hasWork(agent)) {
					log.info("Waking agent {} — durable work found on boot", agentId);
					wakeAgent(did, agentId);
					woken++;
				}
			} catch (RuntimeException failure) {
				notRecovered(did, agentId, failure);
			}
		}
		afterScan.forEach(Runnable::run);
		if (staleRuns > 0) {
			log.info("Agent startup recovery: cleared {} stale RUNNING marker(s)", staleRuns);
		}
		return woken;
	}

	/** What failed when an agent is not recovered at startup; its address follows. */
	public static final String NOT_RECOVERED = "Recovering agent %s at startup";

	/**
	 * Reports that agent {@code agentId} could not be recovered at startup,
	 * which leaves it as it is: its controller could not act, say, or its
	 * record is broken. Its work stays queued for a later wake. An expected
	 * failure is logged with its reason; a fault, once at ERROR with its stack,
	 * as the venue's.
	 */
	private static void notRecovered(AString ownerDID, AString agentId, RuntimeException failure) {
		reportAgentFailure(NOT_RECOVERED, ownerDID, agentId, failure);
	}

	/** What failed when an agent is not woken as this adapter starts; its address follows. */
	public static final String WAKING_AGENT = "Waking agent %s";

	/**
	 * Reports that a step for agent {@code agentId} failed, which leaves the
	 * agent as it is: an expected failure is logged with its reason; a fault,
	 * once at ERROR with its stack, as the venue's.
	 */
	private static void reportAgentFailure(String step, AString ownerDID, AString agentId, RuntimeException failure) {
		String what = step.formatted(ownerDID + "/g/" + agentId);
		String reason = covia.exception.FaultException.describe(covia.exception.FaultException.VENUE, failure);
		if (CoviaException.reasonOf(failure) != null) log.warn("{} failed: {}", what, reason);
		else log.error(what + " failed: " + reason, failure);
	}

	/**
	 * Recovers an agent's tracked calls ({@link #trackCall}) at boot. The live
	 * handle is looked up before the record, so a job that ends between the
	 * two reads is still seen. A call whose job is live is watched once the
	 * boot scan is over ({@code afterScan}); one whose job has ended (a mirror
	 * fails at restart) has its outcome delivered now, which is new work for
	 * the task waiting on it; one whose job is gone, or is not
	 * running here, has nothing to deliver and stops backing its task.
	 */
	private void recoverTrackedCalls(AString ownerDID, User user, Agent agent, List<Runnable> afterScan) {
		AString agentId = agent.getAgentId();
		for (var entry : agent.getPending().entrySet()) {
			if (!isTrackedCall(entry.getValue())) continue;
			Blob jobId = entry.getKey();
			Job live = engine.jobs().getJob(jobId);
			if (live != null) {
				afterScan.add(() -> {
					try {
						deliverWhenFinished(ownerDID, agentId, live);
					} catch (RuntimeException failure) {
						notRecovered(ownerDID, agentId, failure);
					}
				});
				continue;
			}
			AMap<AString, ACell> record = user.jobs().getRecord(jobId);
			if (record != null && Job.isFinished(record)) {
				deliverCallOutcome(ownerDID, agentId, jobId, record);
			} else {
				agent.removePending(jobId);
			}
		}
	}

	/**
	 * Removes agent-owned intake whose external Job was made terminal by the
	 * generic Job recovery pass. Stable waiting Jobs and jobless lattice tasks
	 * remain queued. Runs after {@link #recoverTrackedCalls}, so a parked task
	 * survives only while it has something to wait on or run on: a wake time,
	 * an open HITL ask, a tracked call still running, or a message (a tracked
	 * call's delivered outcome among them). A task left with none fails,
	 * rather than stay parked for ever. Session epochs are executor fences, so
	 * none survives process startup.
	 */
	@SuppressWarnings("unchecked")
	private void reconcileAgentAfterRestart(AString ownerDID, User user, Agent agent) {
		// Tasks resolved by a cycle the restart stopped before its merge
		handBackResolved(ownerDID, agent.getAgentId());
		Index<Blob, ACell> tasks = agent.getTasks();
		if (tasks != null) {
			for (var entry : tasks.entrySet()) {
				Blob taskId = entry.getKey();
				ACell rawJob = user.jobs().getRecord(taskId);
				if (rawJob instanceof AMap<?, ?> map
						&& Job.isFinished((AMap<AString, ACell>) map)) {
					discardFinishedTask(agent, taskId);
				} else if (Task.isParked(entry.getValue())
						&& Task.wakeTime(entry.getValue()) == 0
						&& !agent.hasPendingFor(taskId)
						&& !agent.hasNewWorkFor(entry.getValue(), engine.currentTimestamp().longValue())) {
					failTask(ownerDID, agent.getAgentId(), taskId, TASK_WAIT_LOST);
				}
			}
		}

		// No executor runs a cycle now: every claim is revoked (AGENT_LOOP.md §6.1)
		agent.revokeClaim();
		Index<Blob, ACell> sessions = agent.getSessions();
		if (sessions == null) return;
		for (var entry : sessions.entrySet()) {
			Session session = agent.session(entry.getKey());
			session.clearCycle();
			AVector<ACell> pending = session.pending();
			for (long i = 0; i < pending.count(); i++) {
				Blob jobId = Session.chatJob(pending.get(i));
				if (jobId == null) continue; // fire-and-forget message, not a chat Job
				ACell rawJob = user.jobs().getRecord(jobId);
				if (!(rawJob instanceof AMap<?, ?> map)
						|| Job.isFinished((AMap<AString, ACell>) map)) {
					session.removePendingJob(jobId);
				}
			}
		}
	}

	/** Ends what a stopped agent's cycle is doing, if it is running one ({@link ActiveStep#endWork}). */
	private void stopActiveStep(AgentKey key, String reason) {
		ActiveStep step = activeSteps.get(key);
		if (step != null && step.request(new CycleStop(reason, false))) step.endWork();
	}

	/**
	 * Fails the caller's Job if the agent is SUSPENDED, naming the suspension
	 * cause and the remedy. A suspended agent accepts no new work — without
	 * this gate a request/chat Job would sit STARTED indefinitely with no
	 * signal to the caller (#201). Note {@code agent:message} deliberately
	 * bypasses this: it completes immediately and its envelope queues on the
	 * session for processing after resume.
	 *
	 * @return true if the agent was suspended and the Job has been failed
	 */
	private boolean failIfSuspended(Job job, Agent agent, AString agentId) {
		AMap<AString, ACell> record = agent.getRecord();
		if (!Agent.SUSPENDED.equals(Agent.status(record))) return false;
		job.fail(SUSPENDED_CODE, SUSPENDED_REFUSAL.formatted(agentId, suspendedDetail(record),
			Agent.suspensionDetail(record) != null ? SUSPENDED_ASK_ADVICE : SUSPENDED_RESUME_ADVICE));
		return true;
	}

	/** Why the agent is suspended, as {@code ": <cause>"}: the deliberate stop,
	 *  else the fault, else nothing. */
	private static String suspendedDetail(AMap<AString, ACell> record) {
		if (record == null) return "";
		AString stop = Agent.suspensionDetail(record);
		AString error = Agent.error(record);
		return stop != null ? ": " + stop
			: error != null ? ": " + error : "";
	}

	private Agent requireAgent(AString callerDID, AString agentId) {
		Agent agent = engine.getAgent(callerDID, agentId);
		if (agent == null) throw new NotFoundException(AGENT_NOT_FOUND.formatted(agentId), agentId.toString());
		return agent;
	}

	private AString resolveTransitionOp(AString callerDID, AString agentId) {
		Agent agent = engine.getAgent(callerDID, agentId);
		return (agent == null) ? null : agent.transitionOperation();
	}

	/**
	 * Resolves agent configuration from one layer or an ordered vector of layers.
	 * A layer is an inline config map or any lattice reference resolving to one.
	 * Layers merge left-to-right: maps merge recursively, while every other value
	 * (including vectors and {@code null}) is replaced by the later layer.
	 *
	 * <p>A referenced asset may expose config canonically under
	 * {@code agent.config}; flat config maps remain valid for compatibility.</p>
	 */
	private AMap<AString, ACell> parseConfigArg(ACell configArg, RequestContext ctx) {
		if (configArg == null) return null;
		return expandedConfig(resolveConfigValue(configArg, ctx, new ArrayList<>(), 0, "config"));
	}

	/**
	 * {@code config} with its caps as they are stored. An agent is unrestricted
	 * only when its owner says {@code caps: "unrestricted"}, stored as no caps
	 * entry. Caps that are null, or left out of a new agent's config, give it
	 * no authority of its own: an empty list. An existing agent's caps, left
	 * out of a change, stay as they are.
	 *
	 * @param creating whether {@code config} is a new agent's whole config
	 */
	private static AMap<AString, ACell> storedCaps(AMap<AString, ACell> config, boolean creating) {
		if (config == null) config = Maps.empty();
		ACell caps = config.get(K_CAPS);
		if (covia.venue.Config.UNRESTRICTED.equals(caps)) return config.dissoc(K_CAPS);
		if (caps == null && (creating || config.containsKey(K_CAPS))) return config.assoc(K_CAPS, Vectors.empty());
		return config;
	}

	/** {@code config} as an agent's record is shown: stored with no caps entry, it says {@code caps: "unrestricted"}. */
	private static ACell shownConfig(ACell config) {
		if (!(config instanceof AMap<?, ?> map) || map.containsKey(K_CAPS)) return config;
		@SuppressWarnings("unchecked")
		AMap<AString, ACell> shown = (AMap<AString, ACell>) map;
		return shown.assoc(K_CAPS, covia.venue.Config.UNRESTRICTED);
	}

	/**
	 * {@code config} with the principals it names expanded where it arrives
	 * ({@link Engine#expandPrincipals}, {@link Engine#expandCaps}): its
	 * {@code accepts} entries and each capability's {@code with}, which is
	 * then in the form it is stored in ({@link CapabilityChecker#canonicalResource}).
	 */
	private AMap<AString, ACell> expandedConfig(AMap<AString, ACell> config) {
		if (config == null) return null;
		ACell accepts = config.get(Fields.ACCEPTS);
		ACell expanded = engine.expandPrincipals(accepts);
		if (expanded != accepts) config = config.assoc(Fields.ACCEPTS, expanded);
		AVector<ACell> given = RT.ensureVector(config.get(K_CAPS));
		if (given == null) return config;
		AVector<ACell> caps = engine.expandCaps(given);
		AVector<ACell> canonical = caps;
		for (long i = 0; i < caps.count(); i++) {
			AMap<AString, ACell> grant = RT.castMap(caps.get(i));
			AString with = (grant == null) ? null : RT.ensureString(grant.get(Capability.WITH));
			if (with == null) continue;
			String stored = CapabilityChecker.canonicalResource(with.toString(), null);
			if (!stored.equals(with.toString())) canonical = canonical.assoc(i, grant.assoc(Capability.WITH, Strings.create(stored)));
		}
		return (canonical == given) ? config : config.assoc(K_CAPS, canonical);
	}

	/**
	 * Resolves a string reference to a config map via standard lattice path
	 * resolution. Accepts any resolvable form: venue paths
	 * ({@code v/agents/templates/manager}), workspace paths ({@code w/configs/my}),
	 * pinned operations ({@code o/my-config}), asset hashes, DID URLs, etc.
	 * Returns the resolved value if it's a map, or {@code null} otherwise.
	 */
	private AMap<AString, ACell> resolveConfigRef(AString ref, RequestContext ctx) {
		return resolveConfigReference(ref, ctx, new ArrayList<>(), 0, "default config");
	}

	@SuppressWarnings("unchecked")
	private AMap<AString, ACell> resolveConfigValue(ACell value, RequestContext ctx,
			List<String> resolving, int depth, String location) {
		if (depth > MAX_CONFIG_LAYER_DEPTH) {
			throw new InvalidInputException(
				location + " exceeds the maximum config composition depth of "
					+ MAX_CONFIG_LAYER_DEPTH + "; simplify the layer/reference chain");
		}
		if (value == null) {
			throw new InvalidInputException(location + " is null; remove this layer. "
				+ "To clear an inherited field, set that field to null inside a config map");
		}

		if (value instanceof AVector<?> layers) {
			AMap<AString, ACell> merged = Maps.empty();
			for (long i = 0; i < layers.count(); i++) {
				AMap<AString, ACell> layer = resolveConfigValue(
					(ACell) layers.get(i), ctx, resolving, depth + 1,
					location + "[" + i + "]");
				merged = Agent.mergeConfig(merged, layer);
			}
			return merged;
		}

		if (value instanceof AString ref) {
			String text = ref.toString().trim();
			// MCP transports sometimes stringify an inline map/vector.
			if (text.startsWith("{") || text.startsWith("[")) {
				ACell parsed;
				try {
					parsed = JSON.parse(text);
				} catch (RuntimeException e) {
					// The parser's text is not written for the caller; the cause keeps it
					throw new InvalidInputException(location
						+ " looks like inline JSON but could not be parsed", e);
				}
				return resolveConfigValue(parsed, ctx, resolving, depth + 1, location);
			}
			return resolveConfigReference(ref, ctx, resolving, depth + 1, location);
		}

		if (!(value instanceof AMap<?,?> rawMap)) {
			throw invalidConfigShape(location, value);
		}
		AMap<AString, ACell> map = (AMap<AString, ACell>) rawMap;

		// Canonical functional asset form: ordinary metadata at the top level,
		// with reusable agent construction data under the agent facet.
		ACell facetCell = map.get(K_AGENT_FACET);
		if (map.containsKey(K_AGENT_FACET)) {
			if (!(facetCell instanceof AMap<?,?> rawFacet)) {
				throw new InvalidInputException(location
					+ ".agent must be a map containing config and optionally operation/state; got "
					+ configValueType(facetCell));
			}
			AMap<AString, ACell> facet = (AMap<AString, ACell>) rawFacet;
			if (!facet.containsKey(Fields.CONFIG) && !facet.containsKey(Fields.OPERATION)
					&& !facet.containsKey(Agent.KEY_STATE)) {
				throw new InvalidInputException(location
					+ ".agent must contain at least one of config, operation, or state");
			}
			AMap<AString, ACell> config = facet.containsKey(Fields.CONFIG)
				? resolveConfigValue(facet.get(Fields.CONFIG), ctx, resolving, depth + 1,
					location + ".agent.config")
				: Maps.empty();
			ACell operationCell = facet.get(Fields.OPERATION);
			if (operationCell != null && !(operationCell instanceof AString)) {
				throw new InvalidInputException(location
					+ ".agent.operation must be a string operation path; got "
					+ configValueType(operationCell));
			}
			AString operation = (AString) operationCell;
			if (operation != null && !config.containsKey(Fields.OPERATION)) {
				config = config.assoc(Fields.OPERATION, operation);
			}
			if (facet.containsKey(Agent.KEY_STATE)) {
				ACell incomingState = facet.get(Agent.KEY_STATE);
				ACell existingState = config.get(Agent.KEY_STATE);
				if (existingState instanceof AMap<?,?> em && incomingState instanceof AMap<?,?> im) {
					config = config.assoc(Agent.KEY_STATE,
						Agent.mergeConfig((AMap<AString, ACell>) em, (AMap<AString, ACell>) im));
				} else {
					config = config.assoc(Agent.KEY_STATE, incomingState);
				}
			}
			return config;
		}
		return map;
	}

	private AMap<AString, ACell> resolveConfigReference(AString ref, RequestContext ctx,
			List<String> resolving, int depth, String location) {
		String key = ref.toString();
		int cycleStart = resolving.indexOf(key);
		if (cycleStart >= 0) {
			List<String> cycle = new ArrayList<>(resolving.subList(cycleStart, resolving.size()));
			cycle.add(key);
			throw new InvalidInputException(location + " has a cyclic config reference: "
				+ String.join(" -> ", cycle));
		}
		resolving.add(key);
		try {
			ACell resolved;
			try {
				resolved = engine.resolvePath(ref, ctx);
			} catch (RuntimeException e) {
				if (!isExpectedFailure(e)) throw e;
				throw new InvalidInputException(location + " could not resolve config reference '"
					+ key + "': " + describeFailure(e), e);
			}
			// Pure path resolution intentionally does not fetch remote DID assets.
			// Config assets are definitions, so a remote content-addressed or named
			// DID reference uses the standard verified asset-fetch path.
			if (resolved == null && ref.startsWith(Strings.intern("did:"))) {
				Asset remote;
				try {
					remote = engine.resolveAsset(ref, ctx);
				} catch (RuntimeException e) {
					if (!isExpectedFailure(e)) throw e;
					throw new InvalidInputException(location + " could not fetch remote config asset '"
						+ key + "': " + describeFailure(e), e);
				}
				if (remote != null) resolved = remote.meta();
			}
			if (resolved == null) {
				throw new InvalidInputException(location + " references '" + key
					+ "', but it was not found; check the path and the caller's read capability. "
					+ "String config layers are references; put prompt text inside {systemPrompt: ...}");
			}
			return resolveConfigValue(resolved, ctx, resolving, depth + 1,
				location + " (from '" + key + "')");
		} finally {
			resolving.remove(resolving.size() - 1);
		}
	}

	private static InvalidInputException invalidConfigShape(String location, ACell value) {
		return new InvalidInputException(location
			+ " must be a config map or a string reference (for example "
			+ "'v/agents/templates/worker'); got " + configValueType(value));
	}

	private static String configValueType(ACell value) {
		if (value == null) return "null";
		if (value instanceof AMap<?,?>) return "map";
		if (value instanceof AVector<?>) return "array";
		if (value instanceof AString) return "string";
		if (value instanceof CVMLong) return value.toString();
		return value.getClass().getSimpleName();
	}

	/**
	 * Validates the provider-neutral agent config surface after all layers have
	 * merged. Provider-specific keys remain intentionally open-ended, but common
	 * selector mistakes must fail at author time instead of being silently ignored
	 * on the agent's first turn.
	 */
	@SuppressWarnings("unchecked")
	private static void validateComposedConfig(AMap<AString, ACell> config) {
		if (config == null) return;
		requireConfigType(config, Fields.OPERATION, AString.class, "a string transition operation path");
		requireConfigType(config, K_LLM_OPERATION, AString.class, "a string LLM operation path");
		// A prompt is literal text, or one context entry (ref / text / op / job)
		// resolved once per cycle through the loads machinery.
		ACell prompt = config.get(K_SYSTEM_PROMPT);
		if (prompt instanceof AMap<?, ?> pm) {
			AMap<AString, ACell> entry = (AMap<AString, ACell>) pm;
			Loads.validateSpec(entry, "config", K_SYSTEM_PROMPT);
			if (!Loads.declaresSource(entry)) {
				throw new InvalidInputException("config.systemPrompt must be a string, or an entry"
					+ " declaring one of ref, text, op, job; got a map with none");
			}
		} else {
			requireConfigType(config, K_SYSTEM_PROMPT, AString.class,
				"a string, or an entry {ref | text | op + input | job}");
		}
		requireConfigType(config, K_MODEL, AString.class, "a string model name");
		requireConfigType(config, K_API_KEY, AString.class, "a string secret reference");
		requireConfigType(config, K_DEFAULT_TOOLS, CVMBool.class, "a boolean");
		requireConfigType(config, K_ACCEPT_TASKS, CVMBool.class, "a boolean");
		ACell iterations = config.get(AbstractLLMAdapter.K_MAX_TOOL_ITERATIONS);
		if (iterations != null && !(iterations instanceof CVMLong n && n.longValue() >= 1)) {
			throw new InvalidInputException(MAX_TOOL_ITERATIONS_INVALID.formatted(configValueType(iterations)));
		}
		ACell compactKeep = config.get(AbstractLLMAdapter.K_COMPACT_KEEP);
		if (compactKeep != null && !(compactKeep instanceof CVMLong n && n.longValue() >= 0)) {
			throw new InvalidInputException(COMPACT_KEEP_INVALID.formatted(
				"config.compactKeep", configValueType(compactKeep)));
		}
		requireConfigType(config, AbstractLLMAdapter.K_RECORD_TOOL_CALLS, CVMBool.class, "a boolean");
		requireConfigType(config, K_CAPS, AVector.class, "an array of capability objects, or \"unrestricted\"");
		// Admission is security configuration: a policy that would fail closed at
		// runtime must fail loudly here instead (#447).
		String admissionProblem = Admission.configProblem(config);
		if (admissionProblem != null) {
			throw new InvalidInputException("config." + admissionProblem);
		}
		String skillsProblem = CardSkills.problem(RT.getIn(config, Fields.A2A, CardSkills.SKILLS));
		if (skillsProblem != null) throw new InvalidInputException("config.a2a.skills" + skillsProblem);
		requireConfigType(config, K_CONTEXT, AVector.class, "an array of context entries");
		requireConfigType(config, Fields.LOADS, AMap.class, "a map of path to load options");
		requireConfigType(config, K_OUTPUTS, AMap.class, "a map of output declarations");
		requireConfigType(config, AbstractLLMAdapter.K_PROVIDER_OPTIONS, AMap.class, "a map");

		ACell responseFormat = config.get(K_RESPONSE_FORMAT);
		if (responseFormat != null && !(responseFormat instanceof AString)
				&& !(responseFormat instanceof AMap<?,?>)) {
			throw new InvalidInputException("config.responseFormat must be a string or map; got "
				+ configValueType(responseFormat));
		}

		ACell toolsCell = config.get(K_TOOLS);
		if (toolsCell == null) return;
		if (!(toolsCell instanceof AVector<?> tools)) {
			throw new InvalidInputException("config.tools must be an array of string operation paths "
				+ "or {operation, name?, description?} maps; got " + configValueType(toolsCell));
		}
		for (long i = 0; i < tools.count(); i++) {
			ACell entry = (ACell) tools.get(i);
			if (entry instanceof AString) continue;
			if (!(entry instanceof AMap<?,?> rawTool)) {
				throw new InvalidInputException("config.tools[" + i + "] must be a string operation "
					+ "path/harness tool name or an {operation, name?, description?} map; got "
					+ configValueType(entry));
			}
			AMap<AString, ACell> tool = (AMap<AString, ACell>) rawTool;
			ACell operation = tool.get(Fields.OPERATION);
			if (!(operation instanceof AString)) {
				throw new InvalidInputException("config.tools[" + i
					+ "].operation is required and must be a string operation path; got "
					+ configValueType(operation));
			}
			requireToolText(tool, Strings.intern("name"), i);
			requireToolText(tool, Strings.intern("description"), i);
		}
	}

	private static void requireConfigType(AMap<AString, ACell> config, AString key,
			Class<?> expected, String expectedDescription) {
		ACell value = config.get(key);
		// Null is the merge model's explicit "clear inherited optional value".
		if (value == null || expected.isInstance(value)) return;
		throw new InvalidInputException("config." + key + " must be "
			+ expectedDescription + "; got " + configValueType(value));
	}

	private static void requireToolText(AMap<AString, ACell> tool, AString key, long index) {
		ACell value = tool.get(key);
		if (value != null && !(value instanceof AString)) {
			throw new InvalidInputException("config.tools[" + index + "]." + key
				+ " must be a string when present; got " + configValueType(value));
		}
	}


	// ========== ID generation ==========

	private synchronized Blob generateSessionId() {
		long ts = engine.currentTimestamp().longValue();
		byte[] bs = new byte[16];
		Utils.writeLong(bs, 0, ts);
		Utils.writeLong(bs, 8, sessionIdCounter++);
		return Blob.wrap(bs);
	}

	/**
	 * An id as an operation's input gives it: a Blob, or hex text with or
	 * without {@code 0x}, as an id the venue returned may be echoed back.
	 *
	 * @return The id, or null when the value is none of these
	 */
	private static Blob parseId(ACell value) {
		return HexId.parse(value);
	}

	/**
	 * Resolves the sessionId from input, minting a new one if absent. Session
	 * creation is deferred to the atomic intake mutation. Returns the spec, or
	 * {@code null} if the input's sessionId is malformed (job is failed).
	 *
	 * <p>An optional {@code loads} input seeds the new session's tier of the
	 * context scope chain (#142). It applies only when the session is minted
	 * here; passing it against an existing session is an error, never a
	 * silent ignore.</p>
	 */
	private record SessionSpec(Blob id, Agent.Mint mint, boolean supplied) {}

	/**
	 * Fails {@code job} as naming an unknown session when the session it names
	 * is one the caller may not add to ({@link Agent#mayAddTo}, security#52),
	 * worded as for one that does not exist, so a caller cannot learn whether
	 * someone else's session exists.
	 */
	/**
	 * The caller of {@code ctx} for the check on who may add to a session
	 * ({@link Agent#mayAddTo}); null when the venue chose the session the
	 * request names ({@link RequestContext#isVenueSession}).
	 */
	private Agent.SessionCaller namer(RequestContext ctx) {
		if (ctx.isVenueSession()) return null;
		return engine.sessionCaller(ctx);
	}

	private static boolean unknownSession(Job job, SessionSpec session, Agent.SessionIntake intake) {
		if (intake == Agent.SessionIntake.NOT_A_PARTY) {
			job.fail(UNKNOWN_SESSION_CODE, CHAT_UNKNOWN_SESSION.formatted(session.id()));
			return true;
		}
		return false;
	}

	private SessionSpec resolveOrMintSession(Job job, ACell input, RequestContext ctx, AgentTarget target) {
		Agent.Mint mint;
		try {
			mint = mint(input, ctx, target);
		} catch (InvalidInputException e) {
			job.fail(e);
			return null;
		}
		ACell sidCell = RT.getIn(input, Fields.SESSION_ID);
		Blob sid;
		if (sidCell != null) {
			sid = parseId(sidCell);
			if (sid == null) {
				job.fail("Invalid sessionId format: " + sidCell);
				return null;
			}
		} else {
			sid = generateSessionId();
		}
		return new SessionSpec(sid, mint, sidCell != null);
	}

	/**
	 * What the request creates its session with, if it creates one
	 * ({@link Agent.Mint}): the optional {@code loads} (the session tier's
	 * declared loads, #142) and {@code sessionConfig} (the session's own
	 * settings, {@link Session#SETTINGS}). Settings need what changing the
	 * agent's config needs ({@link #requireController}), checked as the
	 * session is created.
	 *
	 * @throws InvalidInputException on a malformed value
	 */
	private Agent.Mint mint(ACell input, RequestContext ctx, AgentTarget target) {
		AMap<AString, ACell> loads = mintLoads(input);
		ACell settings = RT.getIn(input, K_SESSION_CONFIG);
		if (settings == null) return (loads == null) ? Agent.Mint.NONE : new Agent.Mint(loads, null, null);
		String problem = Session.settingsProblem(settings, K_SESSION_CONFIG.toString());
		if (problem != null) throw new InvalidInputException(problem);
		// The config the session would run with is validated as agent:updateSession validates it.
		Agent agent = engine.getAgent(target.ownerDID(), target.agentId());
		if (agent != null) validateComposedConfig(configIn(agent.getRecord(),
			Maps.of(Fields.CONFIG, settings)));
		return new Agent.Mint(loads, RT.ensureMap(settings), settingsCheck(ctx, target));
	}

	/**
	 * Parses the optional mint-time {@code loads} input ({@code {path: {budget?}}},
	 * the session tier's declared loads, #142). Returns null when absent;
	 * throws {@link InvalidInputException} on a malformed value.
	 */
	private AMap<AString, ACell> mintLoads(ACell input) {
		ACell raw = RT.getIn(input, Fields.LOADS);
		if (raw == null) return null;
		return covia.adapter.agent.ContextChain.declaredLoads(raw, "loads", engine.currentTimestamp());
	}

	/**
	 * Chat-specific session resolution. Whether a supplied id exists is checked
	 * by the subsequent atomic append, avoiding a check-then-mutate race. A
	 * missing supplied id is rejected; mint-on-missing happens only when the
	 * caller supplied no {@code sessionId} at all.
	 */
	private SessionSpec resolveSessionForChat(Job job, ACell input, RequestContext ctx, AgentTarget target) {
		Agent.Mint mint;
		try {
			mint = mint(input, ctx, target);
		} catch (InvalidInputException e) {
			job.fail(e);
			return null;
		}
		ACell sidCell = RT.getIn(input, Fields.SESSION_ID);
		if (sidCell != null) {
			Blob sid = parseId(sidCell);
			if (sid == null) { job.fail("Invalid sessionId format: " + sidCell); return null; }
			return new SessionSpec(sid, mint, true);
		}
		Blob sid = generateSessionId();
		return new SessionSpec(sid, mint, false);
	}
}
