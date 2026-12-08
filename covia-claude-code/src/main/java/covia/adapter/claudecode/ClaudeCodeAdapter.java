package covia.adapter.claudecode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.remote.ARemoteAgentAdapter;
import covia.adapter.remote.RemoteInteraction;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ConfigurationException;
import covia.exception.ConflictException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnsupportedException;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Claude Code adapter: lets agents and jobs drive the Claude Code CLI in
 * venue-authorised project directories.
 *
 * <p><b>Projects</b> are the unit of authorisation: a directory Claude Code
 * may run in, owned by a {@code user} (that user and their agents may run
 * there; anyone else needs a delegation from them — the gate is
 * {@code <owner>/claudecode/<project>} × {@code claudecode/run}). They are
 * declared by the operator ({@code adapters.claudecode.projects}) or created
 * at runtime with {@code claudecode:create} by a caller holding venue
 * authority ({@code <venue>/claudecode/projects} × {@code claudecode/manage}),
 * in which case they are recorded at {@code w/claudecode/projects/<name>} in
 * the venue's workspace and re-armed at boot. Naming a directory the venue's
 * OS user may execute code in is always an operator-level decision; a caller
 * never chooses a directory.</p>
 *
 * <p><b>Sessions</b> are Claude Code conversations. Their transcripts live
 * on disk (Claude Code's own), so a session outlives its process and is
 * continued with {@code --resume}. Live processes are a bounded pool
 * ({@code maxSessions}, ~400 MB each): a process stays warm between turns
 * while {@code keepAlive} is on, is reaped after {@code idleSeconds} of
 * inactivity or to make room for a new one (least recently used first), and
 * is respawned transparently on the session's next turn.</p>
 *
 * <p><b>Operations</b>:</p>
 * <ul>
 *   <li>{@code claudecode:run {project?, prompt, session?, …options}} — one
 *       turn as one Job: completes with the turn's result (text, structured
 *       output, session id, cost…). Pass {@code session} to continue a
 *       conversation. Progress ({@code progress}: tool calls, latest text) is
 *       published on the job while it runs.</li>
 *   <li>{@code claudecode:session {project?, prompt?, session?, …options}} —
 *       a long-lived Job holding a conversation: after each turn it waits in
 *       {@code INPUT_REQUIRED} with the reply as output; each job message
 *       ({@code {content}} / {@code {prompt}}) is the next turn; {@code {end:
 *       true}} finishes it.</li>
 *   <li>{@code claudecode:sessions {project?}} — the sessions the caller may
 *       see (live and recently stopped), {@code claudecode:stop {session}} —
 *       stop a live process (the session stays resumable),
 *       {@code claudecode:projects} — the projects the caller may run in,
 *       {@code claudecode:create} / {@code claudecode:delete} — the runtime
 *       project registry (venue authority).</li>
 * </ul>
 */
public class ClaudeCodeAdapter extends ARemoteAgentAdapter<RemoteInteraction> implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(ClaudeCodeAdapter.class);

	public static final String NAME = "claudecode";
	public static final String MESSAGE_REQUIRED = "Claude Code message requires text";
	/** Refusal to resume a session in a project other than its own, after the session id. */
	static final String SESSION_OF_ANOTHER_PROJECT = "belongs to another project, and resumes only there";

	static final AString K_COMMAND = Strings.intern("command");
	static final AString K_ENV = RunOptions.ENV;
	static final AString K_DEFAULTS = Strings.intern("defaults");
	static final AString K_PROJECTS = Strings.intern("projects");
	static final AString K_MAX_SESSIONS = Strings.intern("maxSessions");
	static final AString K_IDLE_SECONDS = Strings.intern("idleSeconds");
	private static final AString K_ENABLED = Strings.intern("enabled");
	private static final Set<AString> KNOWN_KEYS = Set.of(
		K_COMMAND, K_ENV, K_DEFAULTS, K_PROJECTS, K_MAX_SESSIONS, K_IDLE_SECONDS, K_ENABLED);

	/** Refusals of the {@code adapters.claudecode} settings. */
	public static final String UNKNOWN_SETTING =
		"adapters.claudecode: unknown setting %s (known: command, env, defaults, projects, maxSessions, idleSeconds, enabled)";
	public static final String PROJECTS_NOT_OBJECT = "adapters.claudecode.projects must be an object of project name -> settings";
	public static final String COMMAND_EMPTY = "adapters.claudecode.command must not be empty";
	public static final String COMMAND_NOT_ARGV = "adapters.claudecode.command must be the claude executable (a string) or an argv array";
	public static final String COMMAND_ENTRY_NOT_STRING = "adapters.claudecode.command entries must be strings";
	/** A count below its minimum; the setting and the minimum follow. */
	public static final String BAD_COUNT = "%s must be an integer >= %d";

	static final AString K_PROJECT = ClaudeSession.K_PROJECT;
	static final AString K_SESSION = ClaudeSession.K_SESSION;
	static final AString K_PROMPT = Strings.intern("prompt");
	static final AString K_OPTIONS = ProjectSpec.K_OPTIONS;
	static final AString K_PROGRESS = Fields.PROGRESS;
	static final AString K_END = Strings.intern("end");
	static final AString K_ENDED = Strings.intern("ended");
	static final AString K_STOPPED = Strings.intern("stopped");
	static final AString K_SESSIONS = Strings.intern("sessions");
	static final AString K_LIVE_SESSIONS = Strings.intern("liveSessions");
	static final AString K_DELETED = Strings.intern("deleted");
	static final AString K_KIND = Strings.intern("kind");
	static final AString KIND_SESSION = Strings.intern("session");
	private static final AString[] MESSAGE_TEXT_KEYS = { K_PROMPT, Fields.CONTENT, Fields.TEXT, Fields.MESSAGE };

	/** Ability to run Claude Code in a project; resource {@code <owner>/claudecode/<project>}. */
	public static final AString ABILITY_RUN = Strings.intern("claudecode/run");
	/** Ability to create/delete runtime projects; venue resource {@code claudecode/projects}. */
	public static final AString ABILITY_MANAGE = Strings.intern("claudecode/manage");
	/** The venue-relative resource guarding the runtime project registry. */
	static final String VENUE_RESOURCE = "claudecode/projects";
	/** Registry of runtime-created projects, in the venue's workspace. */
	static final String REGISTRY_PATH = "w/claudecode/projects";

	static final int DEFAULT_MAX_SESSIONS = 4;
	static final long DEFAULT_IDLE_SECONDS = 900;
	/** How many stopped sessions to remember (for {@code sessions} and project-less resume). */
	private static final int REMEMBERED_SESSIONS = 200;

	private volatile List<String> command = List.of("claude");
	private volatile Map<String, String> envRefs = Map.of();
	private volatile RunOptions defaults = RunOptions.EMPTY;
	private volatile Map<String, ProjectSpec> configProjects = Map.of();
	private volatile int maxSessions = DEFAULT_MAX_SESSIONS;
	private volatile long idleSeconds = DEFAULT_IDLE_SECONDS;

	/** Runtime-created projects. Guarded by {@code this}. */
	private final Map<String, ProjectSpec> runtimeProjects = new LinkedHashMap<>();

	/** The pool: every known session (live or stopped), oldest first. Guarded by {@code pool}. */
	private final Set<ClaudeSession> pool = new LinkedHashSet<>();
	/** Sessions by Claude Code session id, once known. Guarded by {@code pool}. */
	private final Map<String, ClaudeSession> byId = new LinkedHashMap<>();

	private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "claudecode-reaper");
		t.setDaemon(true);
		return t;
	});
	/** Reaper period. Package-private so tests can shorten it. */
	volatile long reapPeriodMillis = 30_000;
	private volatile java.util.concurrent.ScheduledFuture<?> reapTask;

	@Override
	public String getName() {
		return NAME;
	}

	@Override
	public String getDescription() {
		return "Drives the Claude Code CLI in venue-authorised project directories: one-shot runs and "
			+ "long-lived resumable sessions (claudecode:run / claudecode:session), a bounded pool of live "
			+ "processes, and a venue-managed project registry.";
	}

	@Override
	public AMap<AString, ACell> publicConfig() {
		return Maps.of(K_MAX_SESSIONS, CVMLong.create(maxSessions), K_IDLE_SECONDS, CVMLong.create(idleSeconds));
	}

	@Override
	protected void installAssets() {
		installAsset("claudecode/run", "/adapters/claudecode/run.json");
		installAsset("claudecode/session", "/adapters/claudecode/session.json");
		installAsset("claudecode/sessions", "/adapters/claudecode/sessions.json");
		installAsset("claudecode/stop", "/adapters/claudecode/stop.json");
		installAsset("claudecode/projects", "/adapters/claudecode/projects.json");
		installAsset("claudecode/create", "/adapters/claudecode/create.json");
		installAsset("claudecode/delete", "/adapters/claudecode/delete.json");
		installSkill("adapters/claudecode", "/adapters/claudecode/skill.json");
	}

	// ------------------------------------------------------------ configuration

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		if (config == null) config = Maps.empty();
		if (strict) {
			for (long i = 0; i < config.count(); i++) {
				ACell k = config.entryAt(i).getKey();
				if (!(k instanceof AString ks) || !KNOWN_KEYS.contains(ks)) {
					throw new ConfigurationException(UNKNOWN_SETTING.formatted(k));
				}
			}
		}
		List<String> cmd = parseCommand(config.get(K_COMMAND));
		int max = positiveInt(config.get(K_MAX_SESSIONS), DEFAULT_MAX_SESSIONS, "adapters.claudecode.maxSessions", 1);
		long idle = positiveInt(config.get(K_IDLE_SECONDS), (int) DEFAULT_IDLE_SECONDS, "adapters.claudecode.idleSeconds", 0);
		AMap<AString, ACell> projects = null;
		ACell projectsCell = config.get(K_PROJECTS);
		if (projectsCell != null) {
			projects = RT.castMap(projectsCell);
			if (projects == null) throw new ConfigurationException(PROJECTS_NOT_OBJECT);
		}
		Map<String, String> env;
		RunOptions dflt;
		Map<String, ProjectSpec> parsed = new LinkedHashMap<>();
		try {
			env = RunOptions.parse(
				config.get(K_ENV) == null ? null : Maps.of(K_ENV, config.get(K_ENV)),
				Set.of(K_ENV), "adapters.claudecode", true).env();
			dflt = RunOptions.parse(config.get(K_DEFAULTS), RunOptions.ALL_KEYS, "adapters.claudecode.defaults", strict);
			if (projects != null) for (long i = 0; i < projects.count(); i++) {
				var e = projects.entryAt(i);
				String name = String.valueOf(e.getKey());
				parsed.put(name, ProjectSpec.parse(name, e.getValue(), strict, ProjectSpec.Managed.CONFIG, ProjectSpec.VENUE_USER));
			}
		} catch (IllegalArgumentException e) {
			// The options and project parsers also read a call's input; here they read the settings
			throw new ConfigurationException(e.getMessage(), e);
		}
		this.command = cmd;
		this.envRefs = env;
		this.defaults = dflt;
		this.maxSessions = max;
		this.idleSeconds = idle;
		this.configProjects = Map.copyOf(parsed);
		if (engine != null) reconcile();
	}

	private static List<String> parseCommand(ACell cell) {
		if (cell == null) return List.of("claude");
		if (cell instanceof AString s) {
			if (s.isEmpty()) throw new ConfigurationException(COMMAND_EMPTY);
			return List.of(s.toString());
		}
		AVector<ACell> v = RT.ensureVector(cell);
		if (v == null || v.isEmpty()) throw new ConfigurationException(COMMAND_NOT_ARGV);
		List<String> out = new ArrayList<>();
		for (long i = 0; i < v.count(); i++) {
			if (!(v.get(i) instanceof AString s)) throw new ConfigurationException(COMMAND_ENTRY_NOT_STRING);
			out.add(s.toString());
		}
		return List.copyOf(out);
	}

	private static int positiveInt(ACell cell, int dflt, String where, int min) {
		if (cell == null) return dflt;
		CVMLong n = RT.ensureLong(cell);
		if (n == null || n.longValue() < min || n.longValue() > Integer.MAX_VALUE) {
			throw new ConfigurationException(BAD_COUNT.formatted(where, min));
		}
		return (int) n.longValue();
	}

	@Override
	public void install(Engine engine) {
		super.install(engine);
		rearmRuntimeProjects();
	}

	/**
	 * Starts the reaper, once: installed but never started, the adapter runs
	 * no thread. It reaps the idle sessions this adapter spawned, so it keeps
	 * running after {@code stop()}, while sessions started before it may still
	 * be warm, and ends with {@link #close}.
	 */
	@Override
	public void start() {
		if (reapTask == null) {
			reapTask = reaper.scheduleWithFixedDelay(this::reapIdle, reapPeriodMillis, reapPeriodMillis, TimeUnit.MILLISECONDS);
		}
	}

	/** After a (re)configuration: sessions whose project spec changed or vanished are stopped (they respawn against the current spec). */
	private void reconcile() {
		List<ClaudeSession> stale = new ArrayList<>();
		synchronized (pool) {
			for (ClaudeSession s : pool) {
				if (!s.isLive()) continue;
				ProjectSpec now = project(s.project.name());
				if (now == null || !now.equals(s.project)) stale.add(s);
			}
		}
		for (ClaudeSession s : stale) s.stop("project reconfigured");
	}

	/**
	 * Load the runtime project registry ({@code w/claudecode/projects} in the
	 * venue workspace). Read straight from the lattice: at boot a module
	 * installs before the ops catalog is materialised. A record that no longer
	 * parses (directory gone…) is logged and skipped.
	 */
	private synchronized void rearmRuntimeProjects() {
		AMap<AString, ACell> registry;
		try {
			registry = RT.castMap(engine.resolvePath(Strings.create(REGISTRY_PATH), engine.venueContext()));
		} catch (RuntimeException e) {
			log.warn("Claude Code: could not read the project registry: {}", e.getMessage());
			return;
		}
		if (registry == null || registry.isEmpty()) return;
		int count = 0;
		for (var e : registry.entrySet()) {
			String name = String.valueOf(e.getKey());
			try {
				runtimeProjects.put(name, ProjectSpec.parse(name, e.getValue(), false, ProjectSpec.Managed.RUNTIME, ProjectSpec.VENUE_USER));
				count++;
			} catch (RuntimeException ex) {
				log.warn("Claude Code: skipping project '{}': {}", name, ex.getMessage());
			}
		}
		if (count > 0) log.info("Claude Code: re-armed {} runtime project(s) from the lattice", count);
	}

	@Override
	public void close() {
		java.util.concurrent.ScheduledFuture<?> t = reapTask;
		if (t != null) t.cancel(false);
		reaper.shutdownNow();
		List<ClaudeSession> all;
		synchronized (pool) {
			all = new ArrayList<>(pool);
			pool.clear();
			byId.clear();
		}
		for (ClaudeSession s : all) s.stop("adapter closed");
		clearInteractions();
	}

	// ----------------------------------------------------------- session support

	/** The argv prefix that runs the CLI. */
	List<String> command() {
		return command;
	}

	/**
	 * The extra environment for a process in a project: the adapter's
	 * {@code env} then the project's, {@code s/NAME} values resolved as
	 * secrets — the project's in its owner's store then the venue's, the
	 * adapter's in the venue's. A missing secret is an error, not an empty
	 * variable.
	 */
	Map<String, String> environment(ProjectSpec project) {
		Map<String, String> out = new LinkedHashMap<>();
		RequestContext venue = engine.venueContext();
		for (var e : envRefs.entrySet()) out.put(e.getKey(), resolveEnv(e.getKey(), e.getValue(), venue, null));
		RequestContext owner = RequestContext.of(project.userDID(engine));
		for (var e : project.options().env().entrySet()) {
			out.put(e.getKey(), resolveEnv(e.getKey(), e.getValue(), owner, venue));
		}
		return out;
	}

	private String resolveEnv(String name, String value, RequestContext first, RequestContext second) {
		if (!(value.startsWith("s/") || value.startsWith("/s/"))) return value;
		String resolved = engine.resolveSecret(value, first);
		if (resolved == null && second != null) resolved = engine.resolveSecret(value, second);
		if (resolved == null) {
			throw new ConfigurationException("Claude Code environment variable " + name + " refers to secret "
				+ value + ", which is not set (store it with v/ops/secret/set)");
		}
		return resolved;
	}

	/** Called by a session once Claude Code has announced its id. */
	void onSessionAnnounced(ClaudeSession s) {
		String id = s.sessionId();
		if (id == null) return;
		synchronized (pool) {
			// A forgotten resume that its session job runs again rejoins the pool
			pool.add(s);
			ClaudeSession prev = byId.put(id, s);
			if (prev != null && prev != s) pool.remove(prev);
		}
	}

	/**
	 * Called by a session whenever it frees or might free a slot (turn done,
	 * idle, process ended, stopped). A resume that stopped before Claude Code
	 * announced the session is forgotten: it never ran, so its project must
	 * not keep the id from the project the session belongs to.
	 */
	void onSlotFreed(ClaudeSession s) {
		synchronized (pool) {
			if (s.state() == ClaudeSession.State.STOPPED && !s.announced() && s.sessionId() != null) {
				byId.remove(s.sessionId(), s);
				pool.remove(s);
			}
			pool.notifyAll();
		}
	}

	private void register(ClaudeSession s) {
		synchronized (pool) {
			pool.add(s);
			if (s.sessionId() != null) byId.put(s.sessionId(), s);
			// Forget the oldest stopped sessions beyond the memory.
			if (pool.size() > REMEMBERED_SESSIONS) {
				var it = pool.iterator();
				while (it.hasNext() && pool.size() > REMEMBERED_SESSIONS) {
					ClaudeSession old = it.next();
					if (old.isLive() || old == s) continue;
					it.remove();
					if (old.sessionId() != null) byId.remove(old.sessionId(), old);
				}
			}
		}
	}

	/** Sessions holding (or about to hold) a process — everything not STOPPED, excluding {@code self}. */
	private int slotsInUse(ClaudeSession self) {
		int n = 0;
		for (ClaudeSession s : pool) if (s != self && s.state() != ClaudeSession.State.STOPPED) n++;
		return n;
	}

	/**
	 * Wait until a live-process slot is free for {@code session}, reaping
	 * idle sessions (least recently used first) to make room. Returns when the
	 * session may spawn; throws {@link CancellationException} if the job is
	 * cancelled while waiting.
	 */
	private void acquireSlot(Job job, ClaudeSession session) throws InterruptedException {
		while (true) {
			ClaudeSession victim = null;
			synchronized (pool) {
				if (job.isFinished()) throw new CancellationException();
				if (session.isLive() || slotsInUse(session) < maxSessions) return;
				long oldest = Long.MAX_VALUE;
				for (ClaudeSession s : pool) {
					if (s == session || !s.isIdle()) continue;
					if (s.lastUsed() < oldest) { oldest = s.lastUsed(); victim = s; }
				}
				if (victim == null) {
					pool.wait(500);
					continue;
				}
			}
			victim.stop("making room (maxSessions=" + maxSessions + ")");
		}
	}

	private void reapIdle() {
		long idle = idleSeconds;
		if (idle <= 0) return;
		long cutoff = System.currentTimeMillis() - idle * 1000;
		List<ClaudeSession> victims = new ArrayList<>();
		synchronized (pool) {
			for (ClaudeSession s : pool) {
				if (s.isIdle() && s.lastUsed() < cutoff) victims.add(s);
			}
		}
		for (ClaudeSession s : victims) s.stop("idle for " + idle + "s");
	}

	/** Test hook: the idle reap pass. */
	void reapForTest() {
		reapIdle();
	}

	/** Test hook: the boot re-arm of runtime projects. */
	void rearmForTest() {
		rearmRuntimeProjects();
	}

	/** Test hook: drop a session job's live state (simulates a venue restart). */
	void forgetSessionJobForTest(Blob jobId) {
		forgetInteraction(jobId);
	}

	/** The known sessions (live and stopped), oldest first. */
	List<ClaudeSession> knownSessions() {
		synchronized (pool) {
			return new ArrayList<>(pool);
		}
	}

	// ------------------------------------------------------------------ projects

	/** A project by name: config-declared first, then runtime-created. */
	ProjectSpec project(String name) {
		if (name == null) return null;
		ProjectSpec p = configProjects.get(name);
		if (p != null) return p;
		synchronized (this) {
			return runtimeProjects.get(name);
		}
	}

	private List<ProjectSpec> allProjects() {
		List<ProjectSpec> out = new ArrayList<>(configProjects.values());
		synchronized (this) {
			for (ProjectSpec p : runtimeProjects.values()) {
				if (!configProjects.containsKey(p.name())) out.add(p);
			}
		}
		return out;
	}

	/** Gate: may this caller run Claude Code in the project? */
	private void requireProjectAccess(RequestContext ctx, ProjectSpec project) {
		engine.requireLocalAccess(ctx, Strings.create(project.userDID(engine) + "/claudecode/" + project.name()), ABILITY_RUN);
	}

	private boolean canAccess(RequestContext ctx, ProjectSpec project) {
		try {
			requireProjectAccess(ctx, project);
			return true;
		} catch (RuntimeException e) {
			return false;
		}
	}

	private static String optString(ACell input, AString key) {
		ACell v = RT.getIn(input, key);
		if (v == null) return null;
		if (!(v instanceof AString s)) throw new InvalidInputException(key + " must be a string");
		return s.isEmpty() ? null : s.toString();
	}

	// ---------------------------------------------------------------- operations

	@Override
	protected boolean isInteractionOperation(String operation) {
		return "run".equals(operation) || "session".equals(operation);
	}

	@Override public void validateAgent(AMap<AString, ACell> definition) {
		AString project = RT.ensureString(definition.get(K_PROJECT));
		if (project == null || project.toString().isBlank())
			throw new InvalidInputException(INVALID_AGENT_DEFINITION + "Claude Code requires project");
	}

	/** Between the venue's line naming who sent an agent's turn and the turn's own text, in the prompt. */
	public static final String FROM_SEPARATOR = "\n\n";

	/**
	 * An agent's turn is one {@code run}: its prompt is the turn's text, after
	 * the venue's line naming who sent it and what carried it when there is
	 * one, as a native agent sees that line before the turn.
	 */
	@Override public AgentInvocation agentInvocation(String operation, AMap<AString, ACell> definition,
			ACell content, String from, ACell session) {
		if (!"chat".equals(operation) && !"request".equals(operation))
			return super.agentInvocation(operation, definition, content, from, session);
		AString text = (content instanceof AString s) ? s : Strings.create(convex.core.util.JSON.toString(content));
		AMap<AString, ACell> input = definition.dissoc(Fields.ADAPTER).dissoc(K_SESSION)
			.assoc(K_PROMPT, (from == null) ? text : Strings.create(from + FROM_SEPARATOR + text));
		if (session != null) input = input.assoc(K_SESSION, session);
		return new AgentInvocation("run", input);
	}

	@Override public ACell agentSession(Job job) {
		ACell session = RT.getIn(job.getData(), Fields.OUTPUT, K_SESSION);
		return session == null ? job.getData().get(K_SESSION) : session;
	}

	@Override public ACell agentOutput(Job job) { return RT.getIn(job.getOutput(), Fields.RESULT); }

	@Override
	protected void startInteraction(Job job, RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		startTurnJob(job, ctx, input, "session".equals(getSubOperation(meta)));
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);
		if (subOp == null) throw new InvalidDefinitionException("Insufficient specification for claudecode operation");
		return switch (subOp) {
			case "run", "session" -> throw new UnsupportedOperationException(subOp + " runs through the job-aware invoke path");
			case "sessions" -> CompletableFuture.supplyAsync(() -> handleSessions(ctx, input), VIRTUAL_EXECUTOR);
			case "stop" -> CompletableFuture.supplyAsync(() -> handleStop(ctx, input), VIRTUAL_EXECUTOR);
			case "projects" -> CompletableFuture.supplyAsync(() -> handleProjects(ctx), VIRTUAL_EXECUTOR);
			case "create" -> CompletableFuture.supplyAsync(() -> handleCreate(ctx, input), VIRTUAL_EXECUTOR);
			case "delete" -> CompletableFuture.supplyAsync(() -> handleDelete(ctx, input), VIRTUAL_EXECUTOR);
			default -> throw new UnsupportedException("Unsupported claudecode operation: " + subOp);
		};
	}

	/**
	 * For {@code session}, the operation's result is the first reply (or the
	 * open session's handle when started without a prompt) — the job itself
	 * stays alive for further turns. {@code run} exposes the job's output.
	 */
	@Override
	protected boolean returnsFirstReply(String operation) {
		return "session".equals(operation);
	}

	// ---- run / session

	/** The resolved intent of a run/session call. */
	private record Plan(ProjectSpec project, RunOptions options, String resumeId, String prompt) {}

	/** Resolve project, options and session for a call, and gate it. */
	private Plan plan(RequestContext ctx, ACell input, boolean promptRequired) {
		if (input != null && RT.castMap(input) == null) throw new InvalidInputException("input must be an object");
		String prompt = optString(input, K_PROMPT);
		if (promptRequired && prompt == null) throw new InvalidInputException("prompt is required: what Claude Code should do");
		String resumeId = optString(input, K_SESSION);
		if (resumeId != null && !resumeId.matches("[A-Za-z0-9-]{8,64}")) {
			throw new InvalidInputException("session must be a Claude Code session id");
		}
		String projectName = optString(input, K_PROJECT);
		ProjectSpec project = null;
		if (projectName != null) {
			project = project(projectName);
			if (project == null) throw new NotFoundException("Unknown project: " + projectName
				+ " — claudecode:projects lists the projects you can use", projectName);
		} else if (resumeId != null) {
			ClaudeSession known;
			synchronized (pool) { known = byId.get(resumeId); }
			if (known != null) project = project(known.project.name());
			if (project == null) throw new NotFoundException("Session " + resumeId
				+ " is not known to this venue (it may predate a restart) — name its project too", resumeId);
		} else {
			List<ProjectSpec> mine = new ArrayList<>();
			for (ProjectSpec p : allProjects()) if (canAccess(ctx, p)) mine.add(p);
			if (mine.size() == 1) {
				project = mine.get(0);
			} else if (mine.isEmpty()) {
				throw new NotFoundException("No Claude Code project is available to you — the venue "
					+ "operator declares projects under adapters.claudecode.projects (or claudecode:create with venue authority)", null);
			} else {
				List<String> names = new ArrayList<>();
				for (ProjectSpec p : mine) names.add(p.name());
				throw new InvalidInputException("Several projects are available; specify 'project': " + names);
			}
		}
		requireProjectAccess(ctx, project);
		return new Plan(project, options(project, input), resumeId, prompt);
	}

	/**
	 * The options a call runs with: adapter defaults, then the project's, then
	 * the call's own (call keys only; read from the input's top level for
	 * convenience, or from an {@code options} object). A session restored after
	 * a restart rebuilds them the same way from the input its job records.
	 */
	private RunOptions options(ProjectSpec project, ACell input) {
		RunOptions base = defaults.overlay(project.options());
		AMap<AString, ACell> in = RT.castMap(input);
		AMap<AString, ACell> callOpts = Maps.empty();
		if (in != null) {
			for (long i = 0; i < in.count(); i++) {
				var e = in.entryAt(i);
				if (RunOptions.CALL_KEYS.contains(e.getKey())) callOpts = callOpts.assoc(e.getKey(), e.getValue());
			}
			ACell nested = in.get(K_OPTIONS);
			if (nested != null) {
				AMap<AString, ACell> nm = RT.castMap(nested);
				if (nm == null) throw new InvalidInputException("options must be an object");
				for (long i = 0; i < nm.count(); i++) {
					var e = nm.entryAt(i);
					callOpts = callOpts.assoc(e.getKey(), e.getValue());
				}
			}
		}
		RunOptions call;
		try {
			call = RunOptions.parse(callOpts.isEmpty() ? null : callOpts, RunOptions.CALL_KEYS, "input", true);
		} catch (IllegalArgumentException e) {
			// The options parser also reads operator config; here it read the call's input
			throw new InvalidInputException(e.getMessage(), e);
		}
		String requestedMode = call.permissionMode();
		if (RunOptions.BYPASS_PERMISSIONS.equals(requestedMode)
				&& !RunOptions.BYPASS_PERMISSIONS.equals(base.permissionMode())) {
			throw new AuthException("permissionMode " + RunOptions.BYPASS_PERMISSIONS
				+ " is only available in a project configured with it (project '" + project.name() + "' is not)");
		}
		return base.overlay(call);
	}

	/**
	 * The session for a plan: the known session when resuming with the same
	 * settings; a fresh session object (resuming on disk if an id was given)
	 * otherwise. A session known in another project is refused, untouched:
	 * the plan was gated on its own project, not the session's. Does not wait
	 * for a pool slot — see {@link #acquireSlot}.
	 */
	private ClaudeSession resolveSession(RequestContext ctx, Plan plan) {
		ClaudeSession s = null;
		ClaudeSession restart = null;
		synchronized (pool) {
			if (plan.resumeId() != null) s = byId.get(plan.resumeId());
			if (s != null && !s.project.name().equals(plan.project().name())) {
				throw new InvalidInputException("Session " + plan.resumeId() + " " + SESSION_OF_ANOTHER_PROJECT);
			}
			if (s != null && (!s.project.equals(plan.project()) || !s.options.equals(plan.options()))) {
				restart = s;
				s = null;
			}
			if (s == null) {
				s = new ClaudeSession(this, plan.project(), plan.options(), plan.resumeId(), ctx.getAuthorityDID());
				register(s);
			}
		}
		// Different settings: the process is restarted with the new flags; the conversation resumes.
		// Stopped outside the pool lock, as a session calls into the pool under its own.
		if (restart != null) restart.stop("settings changed");
		return s;
	}

	private void startTurnJob(Job job, RequestContext ctx, ACell input, boolean multiTurn) {
		Plan plan = plan(ctx, input, !multiTurn);
		SessionJob sj = multiTurn ? new SessionJob(job, ctx, plan) : null;
		TurnInteraction turnBinding = sj != null ? sj : new TurnInteraction();
		bindInteraction(job, turnBinding);

		// What restores a conversation after a restart is the adapter's own, kept with the
		// unfinished job and not on its record: that it is a session, and its project.
		if (multiTurn) {
			engine.jobs().updateAdapterData(job, d -> d
				.assoc(K_KIND, KIND_SESSION).assoc(K_PROJECT, Strings.create(plan.project().name())));
		}
		// The session a job continues stays on its record: an agent's next turn
		// reads it there once the job has finished (agentSession).
		if (plan.resumeId() != null) job.update(d -> d.assoc(K_SESSION, Strings.create(plan.resumeId())));
		if (job.isFinished()) return;
		if (plan.prompt() == null) {
			// A session opened without a first prompt waits for input. It claims
			// no session, and no slot, until its first turn resolves one.
			VIRTUAL_EXECUTOR.execute(() -> sj.awaitInput(Maps.of(K_PROJECT, Strings.create(plan.project().name()))));
			return;
		}
		ClaudeSession session = resolveSession(ctx, plan);
		turnBinding.session = session;
		VIRTUAL_EXECUTOR.execute(() -> {
			try {
				ClaudeSession s = session;
				acquireSlot(job, s);
				if (job.isFinished()) return;
				CompletableFuture<AMap<AString, ACell>> turn = s.submit(plan.prompt(),
					progress -> publishProgress(job, progress.message(), progress.data()));
				turnBinding.turn = turn;
				if (job.isFinished()) { s.cancel(turn); return; }
				turn.whenComplete((res, err) -> {
					if (sj != null) sj.turnDone(res, err);
					else settleTurn(job, res, err);
				});
			} catch (Throwable e) {
				if (unwrap(e) instanceof CancellationException || unwrap(e) instanceof InterruptedException) {
					job.cancel();
				} else {
					job.fail(unwrap(e));
				}
			}
		});
	}

	/** Complete or fail a {@code run} job from a turn's outcome. */
	private static void settleTurn(Job job, AMap<AString, ACell> res, Throwable err) {
		if (job.isFinished()) return;
		if (err != null) {
			settleJob(job, null, err);
			return;
		}
		String failure = failureOf(res);
		if (failure != null) {
			job.fail(failure);
			return;
		}
		// The turn's last progress stays in the finished record (JOBS.md).
		job.completeWith(res);
	}

	/**
	 * A turn Claude Code reports as an error ({@code is_error}: max turns,
	 * budget exhausted, execution error…) fails the job with the reason and
	 * the session id, so the caller can resume where it stopped.
	 */
	static String failureOf(AMap<AString, ACell> res) {
		if (res == null) return "Claude Code returned no result";
		if (!RT.bool(res.get(ClaudeSession.K_IS_ERROR))) return null;
		ACell subtype = res.get(ClaudeSession.K_SUBTYPE);
		ACell text = res.get(ClaudeSession.K_RESULT);
		ACell session = res.get(ClaudeSession.K_SESSION);
		StringBuilder sb = new StringBuilder("Claude Code stopped");
		if (subtype != null) sb.append(": ").append(subtype);
		if (text != null) sb.append(" — ").append(conciseDetail(text, 600));
		if (session != null) sb.append(" [session ").append(session).append(" — pass it as 'session' to continue]");
		return sb.toString();
	}

	// ---- long-lived session jobs

	/** Cancellation covers the currently running turn, including later session turns. */
	private class TurnInteraction implements RemoteInteraction {
		volatile ClaudeSession session;
		volatile CompletableFuture<AMap<AString, ACell>> turn;
		@Override public void cancel() {
			ClaudeSession s = session;
			CompletableFuture<?> t = turn;
			if (s != null && t != null) s.cancel(t);
			// A session that never ran holds a slot, and a resume its id: release both
			if (s != null && (this instanceof SessionJob || s.state() == ClaudeSession.State.NEW)) s.stop("session job cancelled");
			synchronized (pool) { pool.notifyAll(); }
		}
	}

	/** The live state of one {@code claudecode:session} job. */
	private final class SessionJob extends TurnInteraction {
		final Job job;
		final RequestContext ctx;
		final Plan plan;
		final AtomicInteger pending = new AtomicInteger();
		int turns;

		SessionJob(Job job, RequestContext ctx, Plan plan) {
			this.job = job;
			this.ctx = ctx;
			this.plan = plan;
		}

		@Override public void deliver(AMap<AString, ACell> record) {
			ACell body = record.get(Fields.MESSAGE);
			if (RT.bool(RT.getIn(body, K_END))) { end(); return; }
			String prompt = messageText(body);
			if (prompt == null) throw new InvalidInputException(MESSAGE_REQUIRED);
			requireTurnAccess();
			message(prompt);
		}

		/**
		 * Every turn acts in the project as the session's caller may now, so its
		 * access is checked again for each one; a turn it may no longer take is
		 * refused and the session waits.
		 */
		private void requireTurnAccess() {
			ProjectSpec project = project(plan.project().name());
			if (project == null) throw new NotFoundException("Project '" + plan.project().name() + "' no longer exists", plan.project().name());
			requireProjectAccess(ctx, project);
		}

		/** Sit in INPUT_REQUIRED with {@code output} as the visible reply. */
		void awaitInput(AMap<AString, ACell> output) {
			if (job.isFinished()) return;
			job.update(d -> {
				d = d.dissoc(K_PROGRESS);
				d = d.assoc(Fields.OUTPUT, output);
				if (session != null && session.sessionId() != null) d = d.assoc(K_SESSION, Strings.create(session.sessionId()));
				return d.assoc(Fields.STATUS, Status.INPUT_REQUIRED);
			});
		}

		void turnDone(AMap<AString, ACell> res, Throwable err) {
			if (job.isFinished()) return;
			if (err != null) {
				forgetInteraction(job.getID());
				settleJob(job, null, err);
				return;
			}
			turns++;
			String failure = failureOf(res);
			AMap<AString, ACell> out = (failure == null) ? res : res.assoc(Fields.ERROR, Strings.create(failure));
			if (pending.get() > 0) {
				// More turns already queued: publish this reply but stay STARTED.
				job.update(d -> d.assoc(Fields.OUTPUT, out).dissoc(K_PROGRESS));
			} else {
				awaitInput(out);
			}
		}

		/** Next turn from a job message. */
		void message(String prompt) {
			pending.incrementAndGet();
			if (!Status.STARTED.equals(job.getStatus())) job.setStatus(Status.STARTED);
			VIRTUAL_EXECUTOR.execute(() -> {
				try {
					ClaudeSession s;
					synchronized (this) {
						s = session;
						if (s == null) {
							// Opened without a prompt, or restored after a venue restart: the first
							// turn resolves the session, resuming the recorded one on a fresh process.
							ProjectSpec project = project(plan.project().name());
							if (project == null) throw new NotFoundException("Project '" + plan.project().name() + "' no longer exists", plan.project().name());
							s = resolveSession(ctx, new Plan(project, plan.options(), storedSession(), prompt));
							session = s;
						}
					}
					acquireSlot(job, s);        // immediate when the process is still warm
					if (job.isFinished()) return;
					CompletableFuture<AMap<AString, ACell>> turn = s.submit(prompt,
						progress -> publishProgress(job, progress.message(), progress.data()));
					this.turn = turn;
					if (job.isFinished()) { s.cancel(turn); return; }
					turn.whenComplete((res, err) -> { pending.decrementAndGet(); turnDone(res, err); });
				} catch (Throwable e) {
					pending.decrementAndGet();
					forgetInteraction(job.getID());
					if (unwrap(e) instanceof CancellationException) job.cancel();
					else job.fail(unwrap(e));
				}
			});
		}

		private String storedSession() {
			ACell v = job.getData().get(K_SESSION);
			return (v instanceof AString s) ? s.toString() : null;
		}

		void end() {
			forgetInteraction(job.getID());
			ClaudeSession s = session;
			AMap<AString, ACell> summary = Maps.of(
				K_PROJECT, Strings.create(plan.project().name()),
				K_ENDED, CVMBool.TRUE,
				Fields.TURNS, CVMLong.create(turns));
			if (s != null && s.sessionId() != null) summary = summary.assoc(K_SESSION, Strings.create(s.sessionId()));
			job.completeWith(summary);
		}
	}

	/** Rebuild the live state of a session job restored from the lattice (INPUT_REQUIRED at boot). */
	@Override
	protected RemoteInteraction restoreInteraction(Job job) {
		AMap<AString, ACell> kept = engine.jobs().adapterData(job);
		if (kept == null || !KIND_SESSION.equals(kept.get(K_KIND))) return null;
		AMap<AString, ACell> data = job.getData();
		ACell projectName = kept.get(K_PROJECT);
		ProjectSpec project = project(projectName == null ? null : projectName.toString());
		if (project == null) {
			job.fail("Claude Code project " + projectName + " no longer exists on this venue");
			return null;
		}
		// The session resumes as its caller would act now, in the context the
		// job keeps, and only while that caller may still use the project. It
		// keeps the options its call asked for, which the job's input records,
		// and a mode the project no longer allows ends the job.
		RequestContext ctx;
		RunOptions options;
		try {
			ctx = engine.jobs().callerContext(job);
			requireProjectAccess(ctx, project);
			options = options(project, data.get(Fields.INPUT));
		} catch (RuntimeException e) {
			job.fail(e.getMessage());
			return null;
		}
		ACell sid = data.get(K_SESSION);
		Plan plan = new Plan(project, options, sid == null ? null : sid.toString(), null);
		return new SessionJob(job, ctx, plan);
	}

	/** The text of a job message: its {@code prompt}/{@code content}/{@code text}/{@code message} string, or a bare string. */
	static String messageText(ACell message) {
		if (message instanceof AString s) return s.isEmpty() ? null : s.toString();
		for (AString key : MESSAGE_TEXT_KEYS) {
			ACell v = RT.getIn(message, key);
			if (v instanceof AString s && !s.isEmpty()) return s.toString();
		}
		return null;
	}

	// ---- sessions / stop / projects

	ACell handleSessions(RequestContext ctx, ACell input) {
		String projectName = optString(input, K_PROJECT);
		if (projectName != null && project(projectName) == null) throw new NotFoundException("Unknown project: " + projectName, projectName);
		Map<String, Boolean> access = new LinkedHashMap<>();
		AVector<ACell> out = Vectors.empty();
		for (ClaudeSession s : knownSessions()) {
			if (projectName != null && !projectName.equals(s.project.name())) continue;
			if (s.sessionId() == null && !s.isLive()) continue;
			ProjectSpec p = project(s.project.name());
			if (p == null) continue;
			Boolean ok = access.computeIfAbsent(p.name(), n -> canAccess(ctx, p));
			if (ok) out = out.conj(s.status());
		}
		return Maps.of(K_SESSIONS, out);
	}

	ACell handleStop(RequestContext ctx, ACell input) {
		String id = optString(input, K_SESSION);
		if (id == null) throw new InvalidInputException("session is required");
		ClaudeSession s;
		synchronized (pool) { s = byId.get(id); }
		if (s == null) throw new NotFoundException("Unknown session: " + id, id);
		ProjectSpec p = project(s.project.name());
		if (p == null) throw new NotFoundException("Unknown session: " + id, id);
		requireProjectAccess(ctx, p);
		boolean wasLive = s.isLive();
		s.stop("requested by " + ctx.getAuthorityDID());
		return s.status().assoc(K_STOPPED, CVMBool.create(wasLive));
	}

	ACell handleProjects(RequestContext ctx) {
		AVector<ACell> out = Vectors.empty();
		for (ProjectSpec p : allProjects()) {
			if (!canAccess(ctx, p)) continue;
			int live = 0;
			synchronized (pool) {
				for (ClaudeSession s : pool) if (s.isLive() && s.project.name().equals(p.name())) live++;
			}
			out = out.conj(p.describe(engine).assoc(K_LIVE_SESSIONS, CVMLong.create(live)));
		}
		return Maps.of(K_PROJECTS, out);
	}

	/**
	 * {@code claudecode:create}: a runtime project. Venue authority
	 * ({@code <venue>/claudecode/projects} × {@code claudecode/manage}) — a
	 * directory the venue's OS user may execute code in is an operator
	 * decision. {@code user} defaults to the caller's identity (the venue's
	 * when called as the venue). Persisted at {@code w/claudecode/projects/<name>}
	 * in the venue workspace and re-armed at boot.
	 */
	ACell handleCreate(RequestContext ctx, ACell input) {
		engine.requireVenueAuthority(ctx, VENUE_RESOURCE, ABILITY_MANAGE);
		AMap<AString, ACell> in = RT.castMap(input);
		if (in == null) throw new InvalidInputException("create expects an object: {name, path, user?, description?, options?}");
		AString nameCell = RT.ensureString(in.get(Fields.NAME));
		if (nameCell == null || nameCell.isEmpty()) throw new InvalidInputException("name is required");
		String name = nameCell.toString();
		AString callerUser = ctx.getUserDID();
		String defaultUser = (callerUser == null || engine.getDIDString().equals(callerUser))
			? ProjectSpec.VENUE_USER : callerUser.toString();
		ProjectSpec spec;
		try {
			spec = ProjectSpec.parse(name, in.dissoc(Fields.NAME), true, ProjectSpec.Managed.RUNTIME, defaultUser);
		} catch (IllegalArgumentException e) {
			// The project parser also reads operator config; here it read the call's input
			throw new InvalidInputException(e.getMessage(), e);
		}
		synchronized (this) {
			if (configProjects.containsKey(name)) {
				throw new ConflictException("Project '" + name + "' is declared in the venue config; "
					+ "change it there (or with v/ops/venue/adapter/configure), not with create");
			}
			if (runtimeProjects.containsKey(name)) {
				throw new ConflictException("Project '" + name + "' already exists — delete it first to replace it");
			}
			writePath(REGISTRY_PATH + "/" + name, spec.record());
			runtimeProjects.put(name, spec);
		}
		log.info("Claude Code project '{}' created by {} at {}", name, ctx.getAuthorityDID(), spec.path());
		return spec.describe(engine);
	}

	/** {@code claudecode:delete}: remove a runtime project (its live sessions are stopped). Config projects are the operator's. */
	ACell handleDelete(RequestContext ctx, ACell input) {
		engine.requireVenueAuthority(ctx, VENUE_RESOURCE, ABILITY_MANAGE);
		AString nameCell = RT.ensureString(RT.getIn(input, Fields.NAME));
		if (nameCell == null || nameCell.isEmpty()) throw new InvalidInputException("name is required");
		String name = nameCell.toString();
		synchronized (this) {
			if (configProjects.containsKey(name)) {
				throw new ForbiddenException("Project '" + name + "' is declared in the venue config; "
					+ "remove it there (or with v/ops/venue/adapter/configure), not with delete");
			}
			if (runtimeProjects.remove(name) == null) throw new NotFoundException("Unknown project: " + name, name);
			deletePath(REGISTRY_PATH + "/" + name);
		}
		List<ClaudeSession> victims = new ArrayList<>();
		synchronized (pool) {
			for (ClaudeSession s : pool) if (s.project.name().equals(name)) victims.add(s);
			pool.removeAll(victims);
			byId.values().removeAll(victims);
		}
		for (ClaudeSession s : victims) s.stop("project deleted");
		log.info("Claude Code project '{}' deleted by {}", name, ctx.getAuthorityDID());
		return Maps.of(Fields.NAME, Strings.create(name), K_DELETED, CVMBool.TRUE);
	}

	private void writePath(String path, ACell value) {
		try {
			engine.jobs().invokeInternal("v/ops/covia/write",
				Maps.of(Fields.PATH, Strings.create(path), Fields.VALUE, value), engine.venueContext()).get(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new covia.exception.JobFailedException("Could not persist " + path + ": " + describeFailure(e));
		}
	}

	private void deletePath(String path) {
		try {
			engine.jobs().invokeInternal("v/ops/covia/delete",
				Maps.of(Fields.PATH, Strings.create(path)), engine.venueContext()).get(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			log.warn("Claude Code: could not delete {}: {}", path, covia.exception.FaultException.describe(faultOwner(), e));
		}
	}
}
